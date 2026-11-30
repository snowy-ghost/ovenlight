import MessageUI
import SwiftUI

/// Where people reach the team behind Ovenlight.
enum AppLinks {
    static let supportEmail = "team@snowyghost.com"
    static let privacyPolicy = URL(string: "https://ovenlight.app/privacy")!
    static let tailscalePricing = URL(string: "https://tailscale.com/pricing")!
    static let writeReview = URL(string: "https://apps.apple.com/app/id6817561066?action=write-review")!
    /// The page a computer opens to set Ovenlight up, which Set Up My Computer hands across.
    static let setUp = URL(string: "https://ovenlight.app/start")!
}

/// When to ask for a rating: back at the launcher from an app whose live page opened, once
/// this phone has opened apps on three different days, never in Ovenlight's first launch,
/// and at most once a version. The system still decides whether its prompt shows. Only
/// whether Ovenlight has launched, the day count, the last day counted and the version last
/// asked are kept, on this phone.
enum RatingPrompt {
    private static let launchedKey = "ratingLaunched"
    private static let daysKey = "ratingDays"
    private static let lastDayKey = "ratingLastDay"
    private static let askedKey = "ratingAskedVersion"

    /// Whether this launch is Ovenlight's first on this phone, read as it starts
    /// (`OvenlightApp.init`).
    static let firstLaunch: Bool = {
        defer { UserDefaults.standard.set(true, forKey: launchedKey) }
        return !UserDefaults.standard.bool(forKey: launchedKey)
    }()

    /// `opened` is false when the app closed over an error, over its copy or before it
    /// loaded; `launcherEmpty` covers the welcome screen.
    static func isDue(opened: Bool, launcherEmpty: Bool, firstLaunch: Bool, days: Int, lastAsked: String?, version: String) -> Bool {
        opened && !launcherEmpty && !firstLaunch && days >= 3 && lastAsked != version
    }

    /// Back at the launcher from an app: counts today if it opened, and says whether to ask,
    /// remembering this version when it does.
    static func cameBack(opened: Bool, launcherEmpty: Bool, firstLaunch: Bool = RatingPrompt.firstLaunch, now: Date = .now,
                         defaults: UserDefaults = .standard,
                         version: String = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "") -> Bool {
        let today = Calendar.current.ordinality(of: .day, in: .era, for: now) ?? 0
        if opened, defaults.integer(forKey: lastDayKey) != today {
            defaults.set(today, forKey: lastDayKey)
            defaults.set(defaults.integer(forKey: daysKey) + 1, forKey: daysKey)
        }
        guard isDue(opened: opened, launcherEmpty: launcherEmpty, firstLaunch: firstLaunch, days: defaults.integer(forKey: daysKey),
                    lastAsked: defaults.string(forKey: askedKey), version: version) else { return false }
        defaults.set(version, forKey: askedKey)
        return true
    }
}

/// A message to the team, opened in Mail for the person to finish and send.
struct MailDraft: Identifiable, Equatable {
    let id = UUID()
    var to = AppLinks.supportEmail
    var subject: String
    var body: String

    /// For when Mail has no account set up: whatever mail app the person uses.
    var mailtoURL: URL? {
        // URLComponents leaves & and + alone in query values, which would cut an app name short.
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&+=?#")
        func encoded(_ value: String) -> String { value.addingPercentEncoding(withAllowedCharacters: allowed) ?? "" }
        var parts = URLComponents()
        parts.scheme = "mailto"
        parts.path = to
        parts.percentEncodedQuery = "subject=\(encoded(subject))&body=\(encoded(body))"
        return parts.url
    }

    /// Contact Us: room to write, then the lines Report a Problem gives about this phone,
    /// with the owner's computers when they use them.
    static func contactUs(version: String, iOS: String, computers: String?) -> MailDraft {
        var lines = ["", "", "", "Ovenlight: \(version)", "iOS: \(iOS)"]
        if let computers { lines.append("Your Computers: \(computers)") }
        return MailDraft(subject: "Ovenlight", body: lines.joined(separator: "\n"))
    }

    @MainActor
    static func contactUs() -> MailDraft {
        let node = NodeManager.shared
        return contactUs(version: Bundle.main.versionString, iOS: UIDevice.current.systemVersion,
                         computers: node.ownerEnabled ? connection(node.state, lockedOut: node.owner.isLockedOut, listedOffline: false) : nil)
    }

    /// Pilot Light's Tell Us Why: Contact Us, opening on its question.
    static func leaving(_ contactUs: MailDraft) -> MailDraft {
        MailDraft(subject: "Pilot Light", body: "Why I’m leaving:" + contactUs.body)
    }

    /// Report a Problem for one app: what it is and where it comes from, how its connection
    /// is doing (whether it was refused, for an app with no node) and where opening it got,
    /// with room at the top for what went wrong. Nothing else is attached.
    static func problemReport(appName: String, host: String, sharedBy: String?, connection: String?,
                              opening: String? = nil, version: String, iOS: String) -> MailDraft {
        var lines = ["What happened:", "", "", "", "App: \(appName)", "Address: \(host)"]
        if let sharedBy { lines.append("Shared by: \(sharedBy)") }
        if let connection { lines.append("Connection: \(connection)") }
        if let opening { lines.append("Opening: \(opening)") }
        lines += ["Ovenlight: \(version)", "iOS: \(iOS)"]
        return MailDraft(subject: "Ovenlight report: \(appName)", body: lines.joined(separator: "\n"))
    }

    @MainActor
    static func problemReport(for app: WebApp) -> MailDraft {
        let refused = !app.isShared && NodeManager.shared.route(for: app.startURL) == .refused
        return problemReport(appName: app.name, host: app.host, sharedBy: app.sharedBy,
                             connection: refused ? "Refused (on no known tailnet)"
                                 : NodeManager.shared.node(for: app).map { connection($0.state, lockedOut: $0.isLockedOut, listedOffline: $0.isListedOffline(app.host)) },
                             opening: WebViewPool.shared.opening(of: app.id),
                             version: Bundle.main.versionString, iOS: UIDevice.current.systemVersion)
    }

    /// The state as shown, then in detail as the log has it (no sign-in link), and whether
    /// the network lists the app's computer as offline.
    static func connection(_ state: NodeState, lockedOut: Bool, listedOffline: Bool) -> String {
        "\(state.summary(lockedOut: lockedOut)) (\(state.logDescription)\(listedOffline ? ", computer listed offline" : ""))"
    }
}

extension View {
    /// Opens the draft in a mail compose sheet, or through a mailto: link when this iPhone
    /// can't send mail from Mail.
    func mailComposer(_ draft: Binding<MailDraft?>) -> some View {
        modifier(MailComposer(draft: draft))
    }
}

private struct MailComposer: ViewModifier {
    @Binding var draft: MailDraft?
    @Environment(\.openURL) private var openURL
    @State private var composing: MailDraft?

    func body(content: Content) -> some View {
        content
            .onChange(of: draft) { _, new in
                guard let new else { return }
                draft = nil
                if MFMailComposeViewController.canSendMail() {
                    composing = new
                } else if let url = new.mailtoURL {
                    openURL(url)
                }
            }
            .sheet(item: $composing) { MailComposeView(draft: $0).ignoresSafeArea() }
    }
}

private struct MailComposeView: UIViewControllerRepresentable {
    let draft: MailDraft
    @Environment(\.dismiss) private var dismiss

    func makeUIViewController(context: Context) -> MFMailComposeViewController {
        let controller = MFMailComposeViewController()
        controller.mailComposeDelegate = context.coordinator
        controller.setToRecipients([draft.to])
        controller.setSubject(draft.subject)
        controller.setMessageBody(draft.body, isHTML: false)
        return controller
    }

    func updateUIViewController(_ controller: MFMailComposeViewController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(dismiss: { dismiss() }) }

    final class Coordinator: NSObject, MFMailComposeViewControllerDelegate {
        let dismiss: () -> Void

        init(dismiss: @escaping () -> Void) { self.dismiss = dismiss }

        func mailComposeController(_ controller: MFMailComposeViewController, didFinishWith result: MFMailComposeResult, error: Error?) {
            dismiss()
        }
    }
}

/// What Sign Out, or Stop Using My Own Computers before a sign-in, asks first.
enum OwnerRemoval {
    /// Where Pilot Light stays after it (`SettingsView.showsPilotLight`): with Settings'
    /// "Payment Problem" (`PilotLightStore.paymentFailing`, billing retry), the message says the
    /// App Store keeps trying; while this phone's subscription renews, a grace period included,
    /// that it keeps renewing. A canceled one that hasn't ended ends by itself, and gets neither.
    static func words(signedIn: Bool, transaction: String?, willAutoRenew: Bool, paymentFailing: Bool) -> (title: String, message: String) {
        let removes = "This removes the apps found on your computers and everything they stored on this \(ConnectionCopy.device). The apps stay on your computers, and signing in again with this account brings them back, without what they stored here."
        let title = signedIn ? "Sign Out of Your Computers?" : "Stop Using Your Own Computers?"
        if paymentFailing {
            return (title, removes + " Your last Pilot Light payment didn\u{2019}t go through. The App Store keeps trying, and your subscription renews if a try goes through. Pilot Light stays in Settings, so you can fix the payment or cancel there.")
        }
        let renewing = transaction != nil && willAutoRenew
        return (title, renewing ? removes + " Your Pilot Light subscription keeps renewing until you cancel it. Pilot Light stays in Settings, so you can manage it there." : removes)
    }

    /// How long after one of these alerts goes an ask waits before it writes its binding. An ask
    /// written in the moments after can build its alert and never present it, leaving the binding
    /// true and the button dead until its view next updates. Counted on simulators with quick
    /// re-asks: 1 stuck in 597 on iOS 27.0, and 1 in 386 on iOS 26.5. Those still stick at least
    /// half a second after the last close, cause unknown.
    static let reaskGap: Duration = .milliseconds(500)
    /// When the last one went: SwiftUI writes its binding false as the close ends.
    @MainActor static var closed: ContinuousClock.Instant?

    /// Every ask goes through here: at once, in the same turn, unless one of these alerts went
    /// inside `reaskGap`, when it writes once the rest has passed, and only if the screen it was
    /// asked on is still in front. Otherwise it's dropped, and a tap asks again. A second ask in
    /// the wait writes the same true, so one alert shows.
    @MainActor static func ask(_ isPresented: Binding<Bool>) {
        let wait = closed.map { $0 + reaskGap - .now } ?? .zero
        guard wait > .zero else { return isPresented.wrappedValue = true }
        Task { [weak screen = front()] in
            try? await Task.sleep(for: wait)
            if screen === front() { isPresented.wrappedValue = true }
        }
    }

    /// The controller in front on the key window.
    @MainActor private static func front() -> UIViewController? {
        var top = UIApplication.shared.connectedScenes.lazy.compactMap { ($0 as? UIWindowScene)?.keyWindow }.first?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}

/// `ownerRemovalConfirmation`, watching the subscription its message names.
private struct OwnerRemovalConfirmation: ViewModifier {
    @Binding var isPresented: Bool
    let signedIn: Bool
    let confirm: () -> Void
    @ObservedObject private var pilotLight = PilotLightStore.shared

    func body(content: Content) -> some View {
        let words = OwnerRemoval.words(signedIn: signedIn, transaction: pilotLight.transaction, willAutoRenew: pilotLight.willAutoRenew,
                                       paymentFailing: pilotLight.paymentFailing)
        content.alert(words.title, isPresented: Binding(get: { isPresented }, set: { shown in
            if !shown { OwnerRemoval.closed = .now }
            isPresented = shown
        })) {
            Button("Cancel", role: .cancel) {}
            Button(signedIn ? "Sign Out" : "Stop Using My Own Computers", role: .destructive, action: confirm)
        } message: {
            Text(words.message)
        }
    }
}

extension View {
    /// Asks before Sign Out, or Stop Using My Own Computers before a sign-in, takes the apps
    /// found on the owner's computers with their data.
    func ownerRemovalConfirmation(_ isPresented: Binding<Bool>, signedIn: Bool, confirm: @escaping () -> Void) -> some View {
        modifier(OwnerRemovalConfirmation(isPresented: isPresented, signedIn: signedIn, confirm: confirm))
    }

    /// Asks before leaving someone's apps, then leaves: their apps and data go, and the
    /// iPhone leaves their network. `before` runs first, for closing an open app.
    func leaveConfirmation(_ leaving: Binding<Membership?>, before: @escaping () -> Void = {}) -> some View {
        alert(leaving.wrappedValue.map { ConnectionCopy.leaveTitle($0.ownerName) } ?? "",
              isPresented: Binding(get: { leaving.wrappedValue != nil }, set: { if !$0 { leaving.wrappedValue = nil } }),
              presenting: leaving.wrappedValue) { membership in
            Button("Cancel", role: .cancel) {}
            Button("Leave", role: .destructive) {
                before()
                Task { await GuestManager.shared.leave(membership.id) }
            }
        } message: { membership in
            Text(ConnectionCopy.leaveDetail(membership.ownerName))
        }
    }
}

/// The licenses of the open-source software in Ovenlight: TailscaleKit and the Go code it
/// links, which scripts/build-tailscalekit.sh puts in the framework, then the wordmark font's.
struct AcknowledgementsView: View {
    /// All of them in one text, or nil when any is missing.
    static let notices: String? = {
        let files = [Bundle.main.privateFrameworksURL?.appending(path: "TailscaleKit.framework/THIRD_PARTY_NOTICES.txt"),
                     Bundle.main.url(forResource: "OvenlightWordmark-OFL", withExtension: "txt")]
        let texts = files.compactMap { $0.flatMap { try? String(contentsOf: $0, encoding: .utf8) } }
        return texts.count == files.count ? texts.joined(separator: "\n\n") : nil
    }()

    // One Text per paragraph, laid out lazily: the whole text is thousands of lines. Made
    // once, since Settings builds this view with each of its updates.
    static let paragraphs: [(isHeading: Bool, text: String)] = (notices ?? "The licenses are missing from this build.")
        .components(separatedBy: "\n\n")
        .map { $0.trimmingCharacters(in: .newlines) }
        .filter { !$0.isEmpty }
        .map { paragraph in
            AcknowledgementsView.heading(paragraph).map { (true, $0) } ?? (false, AcknowledgementsView.reflow(paragraph))
        }

    /// A title underlined with `=`, the heading of one module's licenses.
    static func heading(_ paragraph: String) -> String? {
        let lines = paragraph.components(separatedBy: "\n")
        guard lines.count == 2, !lines[1].isEmpty, lines[1].allSatisfy({ $0 == "=" }) else { return nil }
        return lines[0]
    }

    /// A paragraph wrapped for 80 columns, rejoined so it wraps to the screen: each line runs
    /// on from the one before, except a list item's first line. A rule of dashes and a line
    /// centered in the 80 columns (20 spaces in or more, as the Apache License's title is)
    /// stand alone, as Android's reflow has them.
    static func reflow(_ paragraph: String) -> String {
        var alone = true
        return paragraph.components(separatedBy: "\n").reduce(into: "") { text, line in
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            let rule = trimmed.allSatisfy { $0 == "-" }, centered = line.prefix { $0 == " " }.count >= 20
            let breaks = alone || rule || centered
                || trimmed.hasPrefix("* ") || trimmed.hasPrefix("- ") || trimmed.range(of: #"^\(?(\d+|[a-z])[.)] "#, options: .regularExpression) != nil
            text += (text.isEmpty ? "" : breaks ? "\n" : " ") + trimmed
            alone = rule || centered
        }
    }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                ForEach(Self.paragraphs.indices, id: \.self) { i in
                    if Self.paragraphs[i].isHeading {
                        Text(verbatim: Self.paragraphs[i].text)
                            .font(.subheadline.weight(.semibold))
                            .accessibilityAddTraits(.isHeader)
                            .padding(.top, 12)
                    } else {
                        Text(verbatim: Self.paragraphs[i].text)
                    }
                }
            }
            .font(.caption)
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
        }
        .ovenlightGroupedBackground()
        .navigationTitle("Acknowledgements")
        .navigationBarTitleDisplayMode(.inline)
    }
}
