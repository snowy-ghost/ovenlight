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
    /// Owner mode is off: Sign In, as Connect My Computer on the welcome screen.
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
/// Stop Using My Own Computers at the foot takes back owner mode. A signed-in owner signs out in
/// Settings, which asks first, or uses a different account here. Tailscale's pages open over
/// the sheet, which is still there after them, at its step 2.
struct SetUpComputerSheet: View {
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var lock: LockManager
    @Environment(\.dismiss) private var dismiss
    @State private var stopping = false
    /// Tailscale's sign-in or Machines page, over the sheet.
    @State private var tailscale: RootSheet?
    @ObservedObject private var network = NetworkPath.shared
    @Environment(\.dynamicTypeSize) private var typeSize
    /// The step column: a number's circle and the done check share one width, so a step's
    /// words stay put as it completes.
    @ScaledMetric(relativeTo: .subheadline) private var stepWidth: CGFloat = 24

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
                VStack(alignment: .leading, spacing: 24) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(Self.title)
                            .font(.display(.title2))
                            .accessibilityAddTraits(.isHeader)
                        Text(Self.intro)
                            .foregroundStyle(Color.secondaryText)
                    }
                    ComputerHandoff(text: AppLinks.setUp.absoluteString, prominent: status.arrival == nil)
                    VStack(alignment: .leading, spacing: 24) {
                        row(1, done: status.done(1)) { Text(Self.openStep) }
                        row(2, done: status.done(2)) {
                            Text(Self.signInStep)
                            signInState(status)
                        }
                        row(3, done: status.done(3)) { publishState(status) }
                    }
                    if Self.offersStop(node, status, offline: !network.isSatisfied) {
                        Button(action: stop) { Text("Stop Using My Own Computers").minimumHitArea() }
                            .buttonStyle(.borderless)
                            .frame(maxWidth: .infinity)
                    }
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 12)
            }
            // The one thing left to do stays in sight below the steps, until the largest text
            // sizes, where it ends step 3.
            .safeAreaInset(edge: .bottom) {
                if let app = status.arrival, !typeSize.isAccessibilitySize {
                    openButton(app)
                        .padding(.horizontal, 24)
                        .padding(.top, 12)
                        .padding(.bottom, 8)
                        .background(Color.groupedBackground)
                }
            }
            .opaqueBottomEdge()
            .ovenlightGroupedBackground()
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.large])
        .announcing(status.arrival.map { Self.arrived($0.name) }, shown: !lock.isLocked)
        // As the Connect card's way back asks, in the words of the button tapped.
        .ownerRemovalConfirmation($stopping, signedIn: false) { Task { await node.disableOwner() } }
        // The sheet is up and settled by the time a page comes: it presents over the sheet, which
        // nothing else presents over, so it can't meet another presentation.
        .sheet(item: $tailscale) { page in
            switch page {
            case .login(let url): TailscaleSheet(signIn: url, sheet: $tailscale)
            default: TailscaleSheet(signIn: nil, sheet: $tailscale)
            }
        }
        .onAppear { takeLogin() }
        .onChange(of: node.signInIntent.login) { takeLogin() }
        // Closed while the tap waits for Tailscale: as Cancel.
        .onDisappear { if node.signInPending { node.cancelSignIn() } }
    }

    private func takeLogin() {
        if let url = node.takeSignInLogin() { tailscale = .login(url) }
    }

    /// As Settings and the Connect card's way back offer it: only while no account is signed in,
    /// and not while step 2 offers a sign-in's Cancel, which is the way back then. A login that
    /// landed has no Cancel, so this stays.
    /// Nor once step 2 reads Signed in, before the node has read the account: Settings keeps the
    /// way back.
    static func offersStop(_ node: NodeManager, _ status: SetUpStatus, offline: Bool = false) -> Bool {
        let shown = SignInShown.of(node.signInIntent, offline: offline)
        return node.ownerHasNoAccount && (shown == .idle || shown.isLanding) && !status.signedIn
    }

    /// Settings' Reconnect, by Settings' rule, here under the sheet's cover.
    static func offersReconnect(_ node: NodeManager) -> Bool { node.state.offersReconnect(signedIn: !node.ownerHasNoAccount) }

    /// One step: its number, or a check once the phone sees it done, then its words and what
    /// they lead to, each its own element inside the step, so its buttons can be reached and named.
    private func row(_ number: Int, done: Bool, @ViewBuilder content: () -> some View) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Group {
                if done {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.title3)
                        .foregroundStyle(.white, .green)
                } else {
                    Text(verbatim: "\(number)")
                        .font(.subheadline.weight(.semibold).monospacedDigit())
                        .frame(height: stepWidth)
                        .background(Circle().fill(Color.groupedRow).frame(width: stepWidth, height: stepWidth))
                }
            }
            .frame(width: stepWidth)
            .accessibilityLabel(done ? "Step \(number), done" : "Step \(number)")
            VStack(alignment: .leading, spacing: 12) { content() }
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .contain)
    }

    @ViewBuilder
    private func signInState(_ status: SetUpStatus) -> some View {
        let shown = SignInShown.of(node.signInIntent, offline: !network.isSatisfied)
        if shown.isLanding {
            // Tailscale's page is done with, so nothing is left to cancel: the node connects.
            connecting
        } else if shown != .idle {
            signInButton(shown)
        } else {
            switch status {
            case .useOwnComputers, .signIn:
                signInButton(shown)
            case .approve:
                Text(Self.approve).foregroundStyle(Color.secondaryText)
                rowButton("Open Machines Page") { tailscale = .approve }
            case .connecting:
                connecting
            case .waiting, .arrived:
                Text(Self.signedIn(node.status?.account?.loginName)).foregroundStyle(Color.secondaryText)
                DifferentAccountButton(fullWidth: false)
            }
        }
    }

    /// Settings' words for the node, and its Reconnect where Settings offers one.
    @ViewBuilder
    private var connecting: some View {
        Text(node.summary).foregroundStyle(Color.secondaryText)
        if Self.offersReconnect(node) { rowButton("Reconnect") { Task { await node.owner.restart() } } }
    }

    /// The account once the node has read it; until then, that it's signed in.
    static func signedIn(_ account: String?) -> String { account.map { "Signed in as \($0)" } ?? "Signed in" }

    /// Step 2's Sign In, with Cancel beside it while it works or after it gives up.
    private func signInButton(_ shown: SignInShown) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                SignInButton(title: SignInCopy.signIn, shown: shown, fullWidth: false, action: node.signIn)
                    .fontWeight(.semibold)
                if shown != .idle {
                    Button(SignInCopy.cancel, action: node.cancelSignIn)
                        .buttonStyle(.borderless)
                        .minimumHitArea()
                }
            }
            if let line = shown.line { SignInLine(line: line, shown: shown) }
        }
    }

    @ViewBuilder
    private func publishState(_ status: SetUpStatus) -> some View {
        if let app = status.arrival {
            Text(Self.arrived(app.name))
            if typeSize.isAccessibilitySize { openButton(app) }
        } else {
            Text(Self.publishStep)
            Text(Self.publishWait).font(.footnote).foregroundStyle(Color.secondaryText)
        }
    }

    /// The one thing left to do, so the sheet's prominent button.
    private func openButton(_ app: WebApp) -> some View {
        Button { router.open(app) } label: {
            Text("Open \(app.name)").font(.headline).frame(maxWidth: .infinity)
        }
        .buttonStyle(.ovenlightProminent)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
        .frame(maxWidth: 440)
        .frame(maxWidth: .infinity)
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
            OwnerRemoval.ask($stopping)
        } else {
            Task { await node.disableOwner() }
        }
    }
}

/// The words of the one-tap sign-in, on the welcome screen and at the setup sheet's step 2.
enum SignInCopy {
    static let connect = "Connect My Computer"
    static let signIn = "Sign In"
    static let starting = "Opening Tailscale…"
    static let slow = "This can take a moment on a slow connection."
    static let failed = "Couldn’t reach Tailscale. Check your connection."
    static let tryAgain = "Try Again"
    static let cancel = "Cancel"
}

/// What the sign-in button shows of `SignInIntent`.
enum SignInShown: Equatable {
    case idle, starting, slow, failed
    /// A login that landed (`SignInIntent.landing`): Tailscale's part is done, and the node
    /// connects as any other does, so it reads as connecting.
    case landing(slow: Bool)
    /// The phone offline while the attempt still works: the button keeps working, since a tap
    /// would start nothing, and the failure's line says why. Try Again waits for `.failed`.
    case offline(landing: Bool)

    static func of(_ intent: SignInIntent, offline: Bool) -> SignInShown {
        guard let phase = intent.phase else { return .idle }
        if phase == .failed { return .failed }
        if offline { return .offline(landing: intent.landing) }
        if intent.landing { return .landing(slow: phase == .slow) }
        return phase == .slow ? .slow : .starting
    }

    /// The line under the button.
    var line: String? {
        switch self {
        case .slow, .landing(slow: true): SignInCopy.slow
        case .failed, .offline: SignInCopy.failed
        case .idle, .starting, .landing(slow: false): nil
        }
    }

    var isWorking: Bool { self != .idle && self != .failed }

    var isLanding: Bool {
        if case .landing = self { return true }
        return self == .offline(landing: true)
    }

    /// The failure's line, said as a problem.
    var isProblem: Bool {
        if case .offline = self { return true }
        return self == .failed
    }

    /// The working button's words.
    var working: String { isLanding ? ConnectionCopy.connecting : SignInCopy.starting }
}

/// Short words that break only between them, a line each at most, and shrink before they'd
/// break inside one or leave a word's ellipsis on a line of its own.
struct WholeWords: View {
    let words: String
    init(_ words: String) { self.words = words }

    var body: some View {
        Text(words.replacingOccurrences(of: "…", with: "\u{2060}…"))
            .lineLimit(words.split(separator: " ").count)
            .minimumScaleFactor(0.7)
            .multilineTextAlignment(.center)
            .accessibilityLabel(words)
    }
}

/// Connect My Computer, or Sign In: a light tap, then a spinner and the starting words at the
/// same size until Tailscale's page opens, Connecting… once a login landed, and Try Again once
/// it gives up.
struct SignInButton: View {
    let title: String
    let shown: SignInShown
    var fullWidth = true
    /// Filled in ember, as a card's one action is.
    var prominent = false
    let action: () -> Void
    @State private var taps = 0

    var body: some View {
        styled(Button {
            taps += 1
            action()
        } label: {
            if shown.isWorking {
                // Small, so the button keeps its height. Above the words once they don't fit
                // beside it on one line, which would break them mid-word.
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { spinner; Text(shown.working).fixedSize() }
                    VStack(spacing: 8) { spinner; WholeWords(shown.working) }
                }
                .frame(maxWidth: fullWidth ? .infinity : nil)
            } else {
                Text(shown == .failed ? SignInCopy.tryAgain : title).frame(maxWidth: fullWidth ? .infinity : nil)
            }
        })
        .buttonBorderShape(.capsule)
        // Working, it reads as working, not dimmed: the tap just can't come again.
        .allowsHitTesting(!shown.isWorking)
        .accessibilityAddTraits(shown.isWorking ? .updatesFrequently : [])
        .sensoryFeedback(.impact(weight: .light), trigger: taps)
    }

    /// In the words' color: on the ember fill, the tint's would vanish.
    private var spinner: some View {
        ProgressView().controlSize(.small).tint(prominent ? Color.onEmber : Color.overLightLink)
    }

    @ViewBuilder private func styled(_ button: some View) -> some View {
        if prominent {
            button.buttonStyle(.ovenlightProminent)
        } else {
            button.buttonStyle(.bordered).tint(Color.overLightLink)
        }
    }
}

/// The slow or failure line under the sign-in button, said as it appears.
struct SignInLine: View {
    let line: String
    let shown: SignInShown
    /// The quieter text's color where the line sits.
    var color = Color.secondaryText

    var body: some View {
        Group {
            if shown.isProblem { ProblemLabel(line) } else { Text(line).foregroundStyle(color) }
        }
        .font(.footnote)
        .fixedSize(horizontal: false, vertical: true)
        .announcing(line)
    }
}
