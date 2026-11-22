import SwiftUI

/// Something to open or run on a computer, handed across from the phone: the text, large and
/// selectable, then Send to My Computer, which shares it (AirDrop, Messages, Mail), and Copy. An
/// https address shows without its scheme in the title's size and goes as a link. Anything else
/// is a command, in monospace, and goes as text. Once there is nothing left to send, Send steps
/// back for the button that is (`prominent`).
struct ComputerHandoff: View {
    let text: String
    var prominent = true
    @State private var copied = false

    private var address: URL? { Self.address(text) }

    /// The text as a link when it is an https address, else nil: a command.
    static func address(_ text: String) -> URL? { text.hasPrefix("https://") ? URL(string: text) : nil }

    var body: some View {
        VStack(spacing: 12) {
            shown
                .textSelection(.enabled)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
            Group {
                if prominent { send.buttonStyle(.ovenlightProminent) } else { send.buttonStyle(.bordered) }
            }
            .buttonBorderShape(.capsule)
            .controlSize(.large)
            Button(action: copy) {
                Label(copied ? "Copied" : address == nil ? "Copy Command" : "Copy Address",
                      systemImage: copied ? "checkmark" : "doc.on.doc")
                    .minimumHitArea()
            }
            .buttonStyle(.borderless)
            .sensoryFeedback(.success, trigger: copied) { _, new in new }
            // Back to the button after two seconds, as the site's Copy does.
            .task(id: copied) {
                guard copied else { return }
                try? await Task.sleep(for: .seconds(2))
                copied = false
            }
        }
    }

    /// The address on one line, shrinking rather than breaking inside a word. A command wraps.
    @ViewBuilder
    private var shown: some View {
        if address != nil {
            Text(verbatim: String(text.dropFirst("https://".count)))
                .font(.title.weight(.semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.3)
        } else {
            Text(verbatim: text)
                .font(.title3.monospaced())
        }
    }

    @ViewBuilder
    private var send: some View {
        let label = Label("Send to My Computer", systemImage: "square.and.arrow.up")
            .font(.headline)
            .frame(maxWidth: .infinity)
        if let address {
            ShareLink(item: address, subject: Text("Set up Ovenlight")) { label }
        } else {
            ShareLink(item: text) { label }
        }
    }

    private func copy() {
        Self.copy(text)
        copied = true
        AccessibilityNotification.Announcement("Copied").post()
    }

    /// An address goes as a link, which pastes as text too. Anything else goes as text.
    static func copy(_ text: String, to pasteboard: UIPasteboard = .general) {
        if let url = address(text) { pasteboard.url = url } else { pasteboard.string = text }
    }
}

/// What the Set Up My Computer sheet's second and third rows show, from owner mode, the owner's
/// node and the apps, all of which Ovenlight keeps already: the sheet stores nothing of its own.
enum SetUpStatus: Equatable {
    /// Owner mode is off: Use My Own Computers, as on the welcome screen.
    case useOwnComputers
    case signIn(URL)
    case approve
    /// Off, starting, connecting, retrying or failed: the node's summary says which, with
    /// Reconnect where Settings offers it.
    case connecting
    /// Signed in, with no app of the owner's found yet.
    case waiting
    /// An app found on the owner's computers. It counts once found, so a computer that then
    /// stops answering doesn't take the row back while its tile is on the launcher. A sign-in or
    /// approval asked for again comes first, since that is the step to take.
    case arrived(WebApp)

    static func of(ownerEnabled: Bool, state: NodeState, apps: [WebApp]) -> SetUpStatus {
        guard ownerEnabled else { return .useOwnComputers }
        switch state {
        case .needsLogin(let url): return .signIn(url)
        case .awaitingApproval: return .approve
        default: break
        }
        if let app = apps.first(where: { !$0.isShared && $0.discovered }) { return .arrived(app) }
        return state == .ready ? .waiting : .connecting
    }

    var signedIn: Bool {
        switch self {
        case .waiting, .arrived: true
        default: false
        }
    }

    var arrival: WebApp? {
        if case .arrived(let app) = self { return app }
        return nil
    }

    /// Whether the phone sees the sheet's step (1 to 3) done. An app that arrived proves the
    /// computer was set up too.
    func done(_ step: Int) -> Bool { step == 2 ? signedIn : arrival != nil }
}

/// From the welcome screen or the owner's empty launcher: where to start on the computer, then
/// what the phone can see of the rest. Close always goes back, and until an account signs in,
/// Stop Using My Own Computers at the foot takes back a tap on Use My Own Computers. A signed-in
/// owner signs out in Settings, which asks first.
struct SetUpComputerSheet: View {
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var lock: LockManager
    @Environment(\.dismiss) private var dismiss
    @State private var stopping = false

    static let title = "Set Up Your Computer"
    static let intro = "Your apps run on your own computer, and Ovenlight opens them here. On that computer, open:"
    static let openStep = "Open the address on your computer and follow the steps there, with your coding agent or by hand."
    static let signInStep = "Sign in to Tailscale here, with the account your computer uses."
    static let publishStep = "Publish an app on your computer, and it shows up here on its own."
    static let publishWait = "You can close this and leave Ovenlight. If no app shows up, run ovenlight doctor on that computer."
    static let approve = "Approve this \(ConnectionCopy.device) on Tailscale’s Machines page."
    static func arrived(_ name: String) -> String { "\(name) is on your phone" }

    var body: some View {
        let status = SetUpStatus.of(ownerEnabled: node.ownerEnabled, state: node.state, apps: registry.apps)
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 28) {
                    VStack(alignment: .leading, spacing: 10) {
                        Text(Self.title)
                            .font(.display(.title2))
                            .accessibilityAddTraits(.isHeader)
                        Text(Self.intro)
                            .foregroundStyle(Color.secondaryText)
                    }
                    ComputerHandoff(text: AppLinks.setUp.absoluteString, prominent: status.arrival == nil)
                    VStack(alignment: .leading, spacing: 22) {
                        row(1, done: status.done(1)) { Text(Self.openStep) }
                        row(2, done: status.done(2)) {
                            Text(Self.signInStep)
                            signInState(status)
                        }
                        row(3, done: status.done(3)) { publishState(status) }
                    }
                    if Self.offersStop(node) {
                        Button(action: stop) { Text("Stop Using My Own Computers").minimumHitArea() }
                            .buttonStyle(.borderless)
                            .frame(maxWidth: .infinity)
                    }
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 12)
            }
            .ovenlightGroupedBackground()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } }
            }
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.large])
        .announcing(status.arrival.map { Self.arrived($0.name) }, shown: !lock.isLocked)
        // As the Connect card's way back asks, in the words of the button tapped.
        .ownerRemovalConfirmation($stopping, signedIn: false) { Task { await node.disableOwner() } }
    }

    /// As Settings and the Connect card's way back offer it: only while no account is signed in.
    static func offersStop(_ node: NodeManager) -> Bool { node.ownerHasNoAccount }

    /// Settings' Reconnect, by Settings' rule, here under the sheet's cover.
    static func offersReconnect(_ node: NodeManager) -> Bool { node.state.offersReconnect(signedIn: !node.ownerHasNoAccount) }

    /// One step: its number, or a check once the phone sees it done, then its words and what
    /// they lead to, read by VoiceOver as one element.
    private func row(_ number: Int, done: Bool, @ViewBuilder content: () -> some View) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 14) {
            Group {
                if done {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.title3)
                        .foregroundStyle(.white, .green)
                } else {
                    Text(verbatim: "\(number)")
                        .font(.subheadline.weight(.semibold).monospacedDigit())
                        .frame(minWidth: 26, minHeight: 26)
                        .background(Circle().fill(Color.groupedRow))
                }
            }
            .accessibilityLabel(done ? "Step \(number), done" : "Step \(number)")
            VStack(alignment: .leading, spacing: 10) { content() }
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private func signInState(_ status: SetUpStatus) -> some View {
        switch status {
        case .useOwnComputers:
            rowButton("Use My Own Computers") { node.enableOwner() }
        case .signIn(let url):
            rowButton("Sign In") { router.present(.login(url)) }
        case .approve:
            Text(Self.approve).foregroundStyle(Color.secondaryText)
            rowButton("Open Machines Page") { router.present(.approve) }
        case .connecting:
            Text(node.summary).foregroundStyle(Color.secondaryText)
            if Self.offersReconnect(node) { rowButton("Reconnect") { Task { await node.owner.restart() } } }
        case .waiting, .arrived:
            Text("Signed in").foregroundStyle(Color.secondaryText)
        }
    }

    @ViewBuilder
    private func publishState(_ status: SetUpStatus) -> some View {
        if let app = status.arrival {
            Text(Self.arrived(app.name))
            // The one thing left to do, so the sheet's prominent button.
            Button { router.open(app) } label: {
                Text("Open \(app.name)").font(.headline).frame(maxWidth: .infinity)
            }
            .buttonStyle(.ovenlightProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.large)
        } else {
            Text(Self.publishStep)
            Text(Self.publishWait).foregroundStyle(Color.secondaryText)
        }
    }

    private func rowButton(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) { Text(title).fontWeight(.semibold) }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
    }

    /// Asks first when apps found on the computers would go, as Settings does. Join doesn't open:
    /// the sheet stays, back at its first step.
    private func stop() {
        if registry.apps.contains(where: { !$0.isShared && $0.discovered }) {
            stopping = true
        } else {
            Task { await node.disableOwner() }
        }
    }
}
