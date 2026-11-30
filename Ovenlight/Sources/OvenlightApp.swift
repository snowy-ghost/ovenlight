import Combine
import StoreKit
import SwiftUI
import TipKit
import WebKit

@main
struct OvenlightApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @StateObject private var registry: AppRegistry
    @StateObject private var lock: LockManager
    @StateObject private var router: Router
    @StateObject private var node = NodeManager.shared

    init() {
        SavedJSON.keepOutOfBackups()
        let registry = AppRegistry()
        _registry = StateObject(wrappedValue: registry)
        // Not in the test host, where the tests' saved data would lock it at launch, and the
        // unlock's Face ID would leave the scene inactive under whichever test is running.
        let lock = LockManager { !NodeManager.isRunningTests && Self.hasSavedData() }
        _lock = StateObject(wrappedValue: lock)
        let router = Router(isLocked: { [weak lock] in lock?.holdsLinks ?? true }, apps: { [weak registry] in registry?.apps ?? [] })
        _router = StateObject(wrappedValue: router)
        NodeManager.shared.onOwnerForgotten = { [weak registry, weak router] in
            // As access ending closes a guest's app: one open as it goes closes first.
            if let open = router?.openApp, open.discovered, !open.isShared { router?.closeForGood() }
            PilotLightStore.shared.ownerForgotten()
            OwnerSharing.shared.forget()
            await registry?.removeDiscovered()
        }
        NodeManager.shared.owner.launcherApps = { [weak registry] in registry?.apps ?? [] }
        // Background work runs without the root view: a wake can launch Ovenlight.
        NodeManager.shared.appsForCopies = { [weak registry] in registry?.apps ?? [] }
        NodeManager.shared.openApp = { [weak router] in router?.openOrOpening }
        MailboxRefresh.apps = { [weak registry] in registry?.apps ?? [] }
        // Purchases made elsewhere, and renewals, arrive on any launch.
        PilotLightStore.shared.start()
        GuestManager.shared.registry = registry
        GuestManager.shared.router = router
        // On every launch, a background one too: a share nobody picked up goes past its time.
        ShareHandoff().sweep()
        #if DEBUG
        // Simulator testing: `-resetTips YES` shows first-run tips again.
        if UserDefaults.standard.bool(forKey: "resetTips") { try? Tips.resetDatastore() }
        #endif
        try? Tips.configure()
        // Read before it's set, so the whole first launch knows it's the first.
        _ = RatingPrompt.firstLaunch
        // Guest nodes get their hooks from the first one on.
        _ = GuestManager.shared
        // Its first report comes a moment after it starts, so it starts with the app.
        _ = NetworkPath.shared
        // Keep Warm's fetches may wait again as Ovenlight comes back. UIKit posts this before
        // the scene's .active, where the look starts and the page on screen brings its own.
        // A share past its time goes on every return too, before the lock: the privacy page
        // says the next time Ovenlight opens.
        _ = NotificationCenter.default.addObserver(forName: UIScene.willEnterForegroundNotification, object: nil,
                                                   queue: .main) { _ in
            MainActor.assumeIsolated { KeepWarmSession.setAway(false) }
            ShareHandoff().sweep()
        }
    }

    /// Whether this iPhone has kept anything: apps, invites or a node. It asks only whether
    /// the files exist and their size, which iOS answers even before the first unlock after
    /// a restart, when a prewarmed launch can't read them.
    static func hasSavedData(in directory: URL? = nil) -> Bool {
        let base = directory ?? SavedJSON.directory
        let files = FileManager.default
        // A failed join, leaving the last network and removing the last app each leave an
        // empty list, `[]`; a file whose size can't be read still counts.
        if ["apps.json", "memberships.json"].contains(where: {
            let file = base.appendingPathComponent($0)
            return files.fileExists(atPath: file.path) && (try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize) != 2
        }) {
            return true
        }
        // Stop Using My Own Computers and leaving the last network leave `tailscale/` empty;
        // a listing that fails still counts it.
        let nodes = base.appendingPathComponent("tailscale").path
        return files.fileExists(atPath: nodes) && (try? files.contentsOfDirectory(atPath: nodes))?.isEmpty != true
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(registry)
                .environmentObject(lock)
                .environmentObject(router)
                .environmentObject(node)
        }
        .backgroundTask(.appRefresh(MailboxRefresh.taskID)) {
            await MailboxRefresh.schedule()
            // First, so the task's expiry can't cut the entitlements read short. The hand-off
            // waits for the front, so a computer that doesn't answer can't hold up the mailbox.
            await PilotLightStore.shared.refresh(handingOff: false)
            _ = await MailboxRefresh.backgroundWork()
        }
    }
}

/// What the root presents: the open app as a full-screen cover, and one sheet at a time.
/// Deep links (`ovenlight://open?app=<name>`, `ovenlight://join?...` and the universal link
/// `https://ovenlight.app/join#...`) land here; they only become visible once
/// Ovenlight is unlocked, because the lock window covers everything. An app a link opens
/// waits for the unlock, so its page can't run under the lock screen.
///
/// A cover and a sheet can't present over each other, so anything that needs the other
/// one closes it first and waits for its `onDismiss`. Setting another sheet while one is up
/// swaps them; SwiftUI does that in turn.
@MainActor
final class Router: ObservableObject {
    @Published var openApp: WebApp?
    @Published var sheet: RootSheet?

    /// The app open, or opening behind a sheet that closes first, whose page brings its own
    /// copy as it loads (see `NodeManager.refreshCopies`).
    var openOrOpening: WebApp? { openApp ?? opening }

    /// A deep-linked app that isn't listed yet (discovery may add it in a moment), or that
    /// waits for Ovenlight to unlock.
    private var pendingName: String?
    /// When `pendingName` could first open, with Ovenlight unlocked: it waits `linkWait` from
    /// then, so a link for an app that never comes doesn't open it whenever it turns up.
    private var pendingSince: ContinuousClock.Instant?
    static let linkWait: Duration = .seconds(60)
    /// A tapped notification's app (by host), page and the app node it's from, waiting as
    /// `pendingName` does, but `linkWait` from the tap, and only while its app stays listed.
    private var pendingPage: (host: String, path: String?, node: String?, tapped: ContinuousClock.Instant)?
    /// A tapped notification's app (by host), page and node while a sheet holds it (`held`).
    private var heldPage: (host: String, path: String?, node: String?)?
    private let isLocked: @MainActor () -> Bool
    /// The apps listed now, read as a link or notification goes: one held behind a sheet
    /// can't open an app removed meanwhile.
    private let apps: @MainActor () -> [WebApp]
    private let now: () -> ContinuousClock.Instant
    /// Opens a page of the app's from the app node a notification's tap names (`openNotification`).
    private let openPage: @MainActor (WebApp, URL, String) -> Void
    /// True from the moment a cover or sheet shows until its `onDismiss`, which comes after
    /// the dismissal animation; `openApp` and `sheet` are already nil by then.
    private var appOnScreen = false
    private var sheetOnScreen = false
    /// Work waiting for the cover and sheet to be gone.
    private var whenClear: [() -> Void] = []
    /// The app `open` has made the page of while a sheet closes before it.
    private var opening: WebApp?
    /// The app the cover last showed.
    private var shownApp: UUID?

    private var isClear: Bool { openApp == nil && sheet == nil && !appOnScreen && !sheetOnScreen }

    init(isLocked: @escaping @MainActor () -> Bool = { false }, apps: @escaping @MainActor () -> [WebApp] = { [] },
         now: @escaping () -> ContinuousClock.Instant = { .now },
         openPage: @escaping @MainActor (WebApp, URL, String) -> Void = { WebViewPool.shared.open($0, at: $1, node: $2) }) {
        self.isLocked = isLocked
        self.apps = apps
        self.now = now
        self.openPage = openPage
    }

    /// Opens an app, closing any sheet first. Its page starts loading meanwhile: the app's
    /// screen picks up the same one from the pool.
    func open(_ app: WebApp) {
        guard sheet != nil || sheetOnScreen else {
            showNext = nil
            openApp = app
            return
        }
        _ = WebViewPool.shared.webView(for: app)
        opening = app
        sheet = nil
        showWhenClear {
            self.opening = nil
            self.openApp = app
        }
    }

    /// Shows a sheet, closing the open app first.
    func present(_ sheet: RootSheet) {
        opening = nil
        guard openApp != nil || appOnScreen else {
            showNext = nil
            self.sheet = sheet
            return
        }
        openApp = nil
        showWhenClear { self.sheet = sheet }
    }

    /// The cover or sheet to show next, once all have closed. The last one asked for wins, and
    /// it goes before anything in `whenClear`: a cover or sheet and an alert released together
    /// both fail to show.
    private var showNext: (() -> Void)?

    private func showWhenClear(_ show: @escaping () -> Void) {
        if isClear {
            showNext = nil
            show()
        } else {
            showNext = show
        }
    }

    /// Runs `action` now if nothing is presented, otherwise once it has all closed.
    func afterClear(_ action: @escaping () -> Void) {
        if isClear { action() } else { whenClear.append(action) }
    }

    func appAppeared(_ app: WebApp) {
        appOnScreen = true
        shownApp = app.id
    }

    /// Closes the open app as it goes (Leave, access ending, the owner's computers
    /// forgotten): no rating prompt follows.
    func closeForGood() {
        shownApp = nil
        openApp = nil
    }

    /// Closes the open app for good once `apps` no longer lists it, and drops one opening
    /// behind a closing sheet: either would show a blank cover with no way out (a starter
    /// whose claim finally failed, an app removed elsewhere).
    func closeIfGone(from apps: [WebApp]) {
        if let app = opening, !apps.contains(where: { $0.id == app.id }) {
            opening = nil
            showNext = nil
        }
        if let app = openApp, !apps.contains(where: { $0.id == app.id }) { closeForGood() }
    }

    /// The app the launcher is back from, for the rating prompt: nil while another app or a
    /// sheet takes its place, or after `closeForGood`.
    var cameBackFrom: UUID? { isClear ? shownApp : nil }
    func sheetAppeared() { sheetOnScreen = true }

    /// Both are also called when one item replaces another; the new one is still up then.
    func appDismissed() {
        if openApp == nil { appOnScreen = false }
        drain()
    }

    func sheetDismissed() {
        if sheet == nil { sheetOnScreen = false }
        drain()
    }

    /// The cover or sheet comes first, and what it covers keeps the rest waiting for the next time
    /// everything's closed.
    private func drain() {
        guard isClear else { return }
        if let show = showNext {
            showNext = nil
            show()
        }
        while isClear, !whenClear.isEmpty { whenClear.removeFirst()() }
    }

    /// A notification's path as a page of the app: on the app's own origin, or nil.
    nonisolated static func page(_ path: String?, of app: WebApp) -> URL? {
        guard let path, path.hasPrefix("/"), !path.hasPrefix("//"), !path.contains("\\"),
              let url = URL(string: path, relativeTo: app.startURL)?.absoluteURL,
              NavigationPolicy.isAppOrigin(url, app.startURL) else { return nil }
        return url
    }

    /// Sheets with work a link or a tapped notification would lose (an invite being made or
    /// not yet sent, a note in Send Feedback) hold them until they close; the last one waits.
    private var holds: Set<UUID> = []
    private var held: (() -> Void)?
    /// A share's picker waiting too, which must not push out a link or notification held there.
    private var shareHeld = false

    func hold(_ id: UUID, _ isHeld: Bool) {
        if isHeld {
            holds.insert(id)
        } else if holds.remove(id) != nil, holds.isEmpty {
            // A link or notification first. A share's file stays, and shows at the next look.
            if let action = held {
                held = nil
                shareHeld = false
                action()
            } else if shareHeld {
                shareHeld = false
                presentSharePicker()
            }
        }
    }

    /// `ovenlight://open?app=NAME` opens the app of that name, for the simulator and UI tests,
    /// in Debug builds only. In Release it does what any other `ovenlight://` link does: nothing.
    #if DEBUG
    static var opensAppsByName = true
    #else
    static let opensAppsByName = false
    #endif

    func handle(_ url: URL) {
        guard holds.isEmpty else {
            held = { [weak self] in self?.handle(url) }
            return
        }
        let scheme = url.scheme?.lowercased() ?? ""
        if InviteLink.isInvite(url) {
            dropWaitingApps()
            present(.join(JoinRequest(url: url)))
            return
        }
        guard Self.opensAppsByName, scheme == InviteLink.scheme, url.host?.lowercased() == "open",
              let name = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                .queryItems?.first(where: { $0.name == "app" })?.value else { return }
        dropWaitingApps()
        pendingName = name
        appsChanged(apps())
    }

    /// The trial reminder's tap, and an Offline Alert's: the Pilot Light screen, once nothing
    /// holds the screen.
    func openPilotLight() {
        guard holds.isEmpty else {
            held = { [weak self] in self?.openPilotLight() }
            return
        }
        dropWaitingApps()
        present(.pilotLight)
    }

    /// A later tap or link takes the place of an app's still waiting, for the unlock or to be
    /// listed, which would open over what the later one shows: the last one asked for wins.
    private func dropWaitingApps() {
        pendingPage = nil
        pendingName = nil
        pendingSince = nil
    }

    /// A share waiting for the person to choose where it goes (see `SharePicker`).
    @Published var shareItem: ShareItem?

    /// The share picker, once nothing holds the screen. Already up, it has the new item.
    func presentSharePicker() {
        guard holds.isEmpty else {
            shareHeld = true
            return
        }
        if case .share = sheet { return }
        present(.share)
    }

    /// A tapped notification: its app, at its page from the app node `node`. One for an app no
    /// longer listed opens nothing, then or if the app comes back.
    func openNotification(host: String, path: String?, node: String?) {
        guard holds.isEmpty else {
            heldPage = (Discovery.normalizedHost(host), path, node)
            held = { [weak self] in
                guard let self, let page = heldPage else { return }
                heldPage = nil
                openNotification(host: page.host, path: page.path, node: page.node)
            }
            return
        }
        let host = Discovery.normalizedHost(host)
        let apps = self.apps()
        guard apps.contains(where: { Discovery.normalizedHost($0.host) == host }) else { return }
        dropWaitingApps()
        pendingPage = (host, path, node, now())
        appsChanged(apps)
    }

    /// The key of `host` was renewed or went: a tapped notification for it, not open yet,
    /// opens at its app's start page.
    func forgetPage(of host: String) {
        let host = Discovery.normalizedHost(host)
        if heldPage?.host == host { heldPage?.path = nil }
        if pendingPage?.host == host { pendingPage?.path = nil }
    }

    /// Also called on unlock, for an app a link or notification asked for while locked.
    /// True when it opens an app other than the one open.
    @discardableResult
    func appsChanged(_ apps: [WebApp]) -> Bool {
        // A tapped notification whose app left the list opens nothing, even when it comes back.
        func listed(_ host: String) -> Bool { apps.contains { Discovery.normalizedHost($0.host) == host } }
        if let page = heldPage, !listed(page.host) { heldPage = nil }
        if let page = pendingPage, !listed(page.host) || page.tapped.duration(to: now()) > Self.linkWait { pendingPage = nil }
        if !isLocked(), let page = pendingPage, let app = apps.first(where: { Discovery.normalizedHost($0.host) == page.host }) {
            pendingPage = nil
            if let url = Self.page(page.path, of: app), let node = page.node { openPage(app, url, node) }
            defer { open(app) }
            return openApp?.id != app.id
        }
        guard !isLocked(), let name = pendingName else { return false }
        let since = pendingSince ?? now()
        pendingSince = since
        guard since.duration(to: now()) <= Self.linkWait else {
            pendingName = nil
            return false
        }
        guard let app = apps.first(where: { $0.name.localizedCaseInsensitiveCompare(name) == .orderedSame }) else { return false }
        pendingName = nil
        defer { open(app) }
        return openApp?.id != app.id
    }
}

extension View {
    /// Once `held`, a deep link waits for this sheet to close (see `Router.hold`).
    func holdingLinks(_ held: Bool) -> some View { modifier(LinkHold(held: held)) }
}

private struct LinkHold: ViewModifier {
    let held: Bool
    @EnvironmentObject private var router: Router
    @State private var id = UUID()

    func body(content: Content) -> some View {
        content
            // Once held, until the sheet closes: one that's still open (a note emptied, a
            // Create that failed with its error showing) would close under a waiting link.
            .onChange(of: held, initial: true) { _, held in if held { router.hold(id, true) } }
            // A turn later: a sheet that replaces this one (the composer's result) takes its
            // hold first, so no link slips through between them.
            .onDisappear { Task { @MainActor in router.hold(id, false) } }
    }
}

/// The sheets the root presents.
enum RootSheet: Identifiable {
    /// An invite link, or the Join with Invite entry.
    case join(JoinRequest)
    /// Tailscale's sign-in page for the owner's node.
    case login(URL)
    /// Tailscale's Machines page, where the owner approves this iPhone.
    case approve
    /// The owner's People & Sharing.
    case sharing
    case addApp
    case settings
    /// Straight to Pilot Light, from its card.
    case pilotLight
    case invite(OwnerSharing.Machine, AdminApp)
    case people(machineID: String, slug: String)
    /// Share for an app that isn't shareable yet: the command that sets it up.
    case shareSetUp(appName: String, slug: String)
    /// Where a share goes (`Router.shareItem`).
    case share
    /// Where the setup starts on a computer, and what the phone sees of it.
    case setUpComputer

    var id: String {
        switch self {
        case .join(let request): "join \(request.id)"
        case .login(let url): "login \(url)"
        case .approve: "approve"
        case .sharing: "sharing"
        case .addApp: "add"
        case .settings: "settings"
        case .pilotLight: "pilot light"
        case .invite(let machine, let app): "invite \(machine.id) \(app.slug)"
        case .people(let machineID, let slug): "people \(machineID) \(slug)"
        case .shareSetUp(_, let slug): "share set up \(slug)"
        case .share: "share"
        case .setUpComputer: "set up computer"
        }
    }
}

/// Whether Ovenlight comes back to the front: its first activation, and the first after each
/// time in the background. Face ID's prompts, Control Center and the like make it inactive
/// and active again without leaving it, and bring no return.
struct FrontReturn {
    private var away = true

    mutating func cameBack(_ phase: ScenePhase) -> Bool {
        switch phase {
        case .background: away = true
        case .active where away:
            away = false
            return true
        default: break
        }
        return false
    }
}

struct RootView: View {
    @EnvironmentObject private var registry: AppRegistry
    @EnvironmentObject private var lock: LockManager
    @EnvironmentObject private var router: Router
    @EnvironmentObject private var node: NodeManager
    @ObservedObject private var guests = GuestManager.shared
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var overlay = OverlayPresenter()
    /// The line before a guest is asked for notifications (`PushRegistration.guestPrompt`).
    @State private var guestPrompt: String?
    /// Pilot Light's question for notifications that interrupt is owed (`PilotLightStore.owesAlertsQuestion`).
    @State private var alertsOwed = false
    @Environment(\.requestReview) private var requestReview
    @Namespace private var launch
    @State private var front = FrontReturn()

    var body: some View {
        ZStack {
            LauncherView()
                .environment(\.launchNamespace, launch)
                // Hidden while locked: at launch the lock window draws a few frames after this
                // one, and the apps' names mustn't show before it does.
                .opacity(lock.isLocked ? 0 : 1)
                .fullScreenCover(item: $router.openApp, onDismiss: appClosed) { app in
                    AppHostView(app: app, onClose: { router.openApp = nil }, onLeave: router.closeForGood)
                        .launchDestination(for: app, in: launch)
                        // The launcher under it leaves VoiceOver's reach.
                        .accessibilityAddTraits(.isModal)
                        // The pull back to the launcher starts only on the app's chrome (`AppChrome`).
                        .onAppear { router.appAppeared(app) }
                }
        }
        .background(WindowCatcher { window in overlay.install(over: window, lock: lock, router: router) })
        // Custom schemes and tapped universal links (https://ovenlight.app/join#...).
        .onOpenURL { url in router.handle(url) }
        .onAppear {
            #if DEBUG
            // Simulator testing: `-joinInvite "ovenlight://join?..."` opens an invite.
            if let link = UserDefaults.standard.string(forKey: "joinInvite"), let url = URL(string: link) {
                router.handle(url)
            }
            // Simulator testing: `-openApp "Interview Coach"` as a launch argument.
            if let name = UserDefaults.standard.string(forKey: "openApp"),
               let encoded = name.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
               let url = URL(string: "ovenlight://open?app=\(encoded)") {
                router.handle(url)
            }
            // Simulator testing: `-setUpComputer YES` opens Set Up My Computer, and
            // `-arriveApp Chores` then finds that app on the owner's computer two seconds in, through
            // the merge discovery uses, so the sheet sees it arrive.
            if UserDefaults.standard.bool(forKey: "setUpComputer") { router.present(.setUpComputer) }
            if let name = UserDefaults.standard.string(forKey: "arriveApp") {
                Task {
                    try? await Task.sleep(for: .seconds(2))
                    let found = DiscoveredApp(host: "\(name.lowercased().filter(\.isLetter)).tail0000.ts.net",
                                              manifest: OvenlightManifest(name: name, version: 1))
                    await registry.mergeDiscovered([found])
                }
            }
            #endif
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            let cameBack = front.cameBack(phase)
            switch phase {
            case .background:
                lock.didEnterBackground()
                MailboxRefresh.schedule()
                KeepWarmSession.setAway(true)
            case .active:
                lock.willBecomeActive()
                // Once per return to the front (`FrontReturn`).
                guard cameBack else { break }
                // The look this return brings registers again, and hears whether Pilot Light
                // started or lapsed.
                PushRegistration.shared.cameToFront()
                Task {
                    await PushRegistration.shared.readAuthorization()
                    if let line = await PushRegistration.shared.guestPrompt(apps: registry.apps) {
                        router.afterClear { guestPrompt = line }
                    }
                }
                // A prewarmed launch before the first unlock couldn't read the saved lists.
                registry.reloadIfFailed()
                node.memberships.reloadIfFailed()
                // Apart, so the networks don't wait on it.
                Task {
                    await MailboxRefresh.finishStaged()
                    #if DEBUG
                    await MailboxRefresh.runIfAsked()
                    #endif
                }
                Task { await LauncherRefresh.shared.run { [registry, node] in await Self.lookAgain(registry: registry, node: node) } }
            default: break
            }
            overlay.update(isLocked: lock.isLocked, isActive: Self.countsAsActive(phase))
            if phase == .active { Task { await lock.didBecomeActive() } }
        }
        // The page Connect My Computer waited for, once nothing is presented or on its way, so it
        // takes its turn after any sheet or app. The setup sheet takes it first, over itself.
        .onChange(of: node.signInIntent.login) { _, url in
            guard url != nil else { return }
            router.afterClear { if let url = node.takeSignInLogin() { router.present(.login(url)) } }
        }
        // Copies the mailbox brought while the iPhone was locked open now.
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
            Task { await MailboxRefresh.finishStaged() }
        }
        .onChange(of: lock.isLocked) { _, locked in
            overlay.update(isLocked: locked, isActive: Self.countsAsActive(scenePhase))
            // Again after the overlay locks: a grant that landed before it knew is stopped here.
            if locked { WebViewPool.shared.stopCapture() }
            WebViewPool.shared.setMediaSuspended(locked)
            // Only the page on top shows its files. One a pending link opens shows them as it
            // appears; the page it replaces is going, and its files wait for it.
            if !locked, !router.appsChanged(registry.apps) { WebViewPool.shared.presentWaitingDownloads() }
        }
        // Opening an app, from anywhere, clears its new dot.
        .onChange(of: router.openApp?.id) { _, id in
            if let id {
                registry.markOpened(id)
            } else if !lock.holdsLinks && scenePhase == .active {
                // A share from a sheet over a page, Ovenlight's own row in it, which iOS keeps
                // there whatever a sheet excludes: Ovenlight never left, so nothing else looks.
                router.shareMayShow()
            }
        }
        .onChange(of: registry.apps) { _, apps in
            router.closeIfGone(from: apps)
            router.appsChanged(apps)
            Task { await guests.collectOrphans() }
            // An app discovered or shared after its computer answered registers now, not at
            // the next look (registrations already sent aren't sent again).
            node.registerForNotifications()
        }
        .onReceive(node.owner.$discovered) { found in
            Task { await registry.mergeDiscovered(found) }
        }
        .task {
            SafariView.forgetLeftoverTailscaleSession(sheet: router.sheet)
            PushRegistration.shared.start(router: router)
            await node.finishSignOut()
            // Leftovers from apps removed while their web view was still closing.
            try? await Task.sleep(for: .seconds(5))
            await registry.sweepUnusedDataStores()
            // Not in the test host, whose sweeps would take the keys the tests make.
            if !NodeManager.isRunningTests {
                CopyCertificate.sweepLeftovers()
                if registry.readInFull, node.memberships.readInFull {
                    PushRegistration.shared.sweep(keeping: registry.apps, memberships: node.memberships.memberships)
                }
            }
        }
        .sheet(item: $router.sheet, onDismiss: router.sheetDismissed) { sheet in
            content(for: sheet)
                .onAppear(perform: router.sheetAppeared)
        }
        .alert(guests.notice?.title ?? "", isPresented: Binding(
            get: { guests.notice != nil }, set: { answered in
                guard !answered else { return }
                guests.notice = nil
                // An alert can't present in the update that dismisses the one before it.
                DispatchQueue.main.async { guests.showWaitingNotice() }
            }), presenting: guests.notice) { notice in
            if let invite = notice.invite {
                Button(ConnectionCopy.chooseName) { router.present(.join(JoinRequest(invite: .success(invite)))) }
                Button("Not Now", role: .cancel) {}
            } else {
                Button("OK", role: .cancel) {}
            }
        } message: { notice in
            Text(notice.message)
        }
        .onReceive(PilotLightStore.shared.$owesAlertsQuestion) { alertsOwed = $0 }
        // On the launcher, in front and unlocked, once nothing is over it.
        // Not in the test host: the system's question over it leaves the scene inactive, and
        // UIKit then keeps every alert a test raises.
        .onChange(of: alertsOwed && !lock.isLocked && scenePhase == .active && !NodeManager.isRunningTests, initial: true) { _, due in
            guard due else { return }
            router.afterClear {
                guard !lock.isLocked else { return }
                Task { await PilotLightStore.shared.askForAlerts() }
            }
        }
        // Only past the lock: nothing about any app shows before it.
        // A sheet asked for under an alert never shows, and the picker, marked as up, couldn't
        // try again: it waits for the alert to close.
        .onChange(of: !lock.holdsLinks && scenePhase == .active && guests.notice == nil && guestPrompt == nil, initial: true) { _, past in
            if past { router.shareMayShow() }
        }
        .alert(guestPrompt ?? "", isPresented: Binding(get: { guestPrompt != nil }, set: { if !$0 { guestPrompt = nil } })) {
            Button("Continue") { Task { await PushRegistration.shared.askGuest() } }
        }
    }

    /// Back at the launcher from an app, unless the lock is up: the rating prompt, at its
    /// moment (see `RatingPrompt` and `Router.cameBackFrom`).
    private func appClosed() {
        router.appDismissed()
        guard let id = router.cameBackFrom, !lock.isLocked else { return }
        if RatingPrompt.cameBack(opened: WebViewPool.shared.hasOpened(id), launcherEmpty: registry.apps.isEmpty) {
            requestReview()
        }
    }

    /// What each return to the front does, and a pull down on the launcher (`pulled`).
    static func lookAgain(registry: AppRegistry, node: NodeManager, pulled: Bool = false) async {
        await node.didBecomeActive(pulled: pulled)
        await GuestManager.shared.resumePending()
        // Ovenlight looks for new apps, and brings new copies of the apps whose computers
        // answer (NodeManager.refreshCopies).
        await node.rediscover(pulled: pulled)
        await registry.refreshAllMissingIcons()
        // A purchase reaches each of the owner's computers that lacks one the next time
        // Ovenlight opens, and a subscription set not to renew in Settings loses its trial
        // reminder.
        await PilotLightStore.shared.refresh()
        await PilotLightStore.shared.computersAnswered(apps: registry.apps)
    }

    /// For the privacy cover: Face ID's prompt for an owner's change makes Ovenlight inactive,
    /// with no app switcher to hide from, so the sheet that asked stays in sight. In the
    /// background the cover is always up.
    private static func countsAsActive(_ phase: ScenePhase) -> Bool {
        phase == .active || phase == .inactive && OwnerAuth.isAsking
    }

    @ViewBuilder
    private func content(for sheet: RootSheet) -> some View {
        switch sheet {
        case .join(let request):
            JoinFlowView(request: request)
        case .login(let url):
            TailscaleSheet(signIn: url, sheet: $router.sheet)
        case .approve:
            TailscaleSheet(signIn: nil, sheet: $router.sheet)
        case .sharing:
            NavigationStack {
                SharingList()
                    .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { router.sheet = nil } } }
            }
        case .addApp:
            AddAppView()
        case .settings:
            SettingsView()
        case .pilotLight:
            NavigationStack {
                PilotLightView()
                    .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { router.sheet = nil } } }
            }
        case .invite(let machine, let app):
            InviteComposer(machine: machine, app: app)
        case .people(let machineID, let slug):
            AppPeopleSheet(machineID: machineID, slug: slug)
        case .shareSetUp(let appName, let slug):
            ShareSetUpSheet(appName: appName, slug: slug)
        case .share:
            if let item = router.shareItem { SharePicker(item: item) }
        case .setUpComputer:
            SetUpComputerSheet()
        }
    }
}

/// The launcher's look for apps and statuses: one at a time, so a pull down while one runs, or
/// a return to the front, waits for it rather than starting another.
@MainActor
final class LauncherRefresh {
    static let shared = LauncherRefresh()
    /// A pull's spinner stays no longer than this, though the look goes on.
    nonisolated static let pullLimit: Duration = .seconds(5)
    private var running: Task<Void, Never>?
    /// Looks started, for tests.
    private(set) var started = 0

    /// Starts `work` unless a look is under way, and waits for the one that is.
    func run(_ work: @escaping @MainActor () async -> Void) async {
        await (running ?? start(work)).value
    }

    /// A pull: as `run`, back by `limit` at the latest.
    func pull(limit: Duration = pullLimit, _ work: @escaping @MainActor () async -> Void) async {
        _ = await FirstResult<Bool>.ended(running ?? start(work)) { try? await Task.sleep(for: limit) }
    }

    private func start(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        started += 1
        let look = Task {
            await work()
            running = nil
        }
        running = look
        return look
    }
}

/// Hosts the lock screen and the app-switcher privacy cover in their own window above
/// everything else, including sheets, alerts and Safari views the apps present.
@MainActor
final class OverlayPresenter: ObservableObject {
    @Published var isLocked = true
    @Published var isActive = true
    /// Unlocked, and the window not yet faded out: the lock screen stays up, still lit, while
    /// it fades.
    @Published private(set) var unlocked = false
    private var window: UIWindow?
    /// Locked since the pages last showed: they show again with an unlock, which may come
    /// before Ovenlight is active again, and not only back in front.
    private var lockedSinceShown = false
    /// Ovenlight's own window, which gets the keyboard back after an unlock.
    private weak var mainWindow: UIWindow?
    /// The field that had the keyboard as the cover or the lock went up, kept only here, in memory.
    private var focusReturn: FocusReturn?
    private var routing: AnyCancellable?
    private(set) static weak var installed: OverlayPresenter?

    /// Whether the person sees the pages: Ovenlight unlocked and in front, with neither the
    /// lock screen nor the privacy cover over them.
    static var showsPages: Bool { installed.map { !$0.isLocked && $0.isActive } ?? false }

    /// Where a page's dialogs and sheets present: Ovenlight's own window, since the lock
    /// window is key while locked. Nil while locked, so nothing a page opens then lands on
    /// the lock screen, or waits under it.
    static var pageWindow: UIWindow? {
        guard let installed, !installed.isLocked else { return nil }
        return installed.mainWindow
    }

    func install(over mainWindow: UIWindow, lock: LockManager, router: Router) {
        guard window == nil, let scene = mainWindow.windowScene else { return }
        Self.installed = self
        self.mainWindow = mainWindow
        // Whatever the router opens or shows from then on (a link's app, a notification's page,
        // a share's picker) is where the unlock leads, and the field stays as it is.
        routing = router.objectWillChange.sink { [weak self] _ in self?.focusReturn?.routed = true }
        // Runs during a view update (didMoveToWindow): publish only a real change.
        if isLocked != lock.isLocked { isLocked = lock.isLocked }
        let window = UIWindow(windowScene: scene)
        window.windowLevel = .alert + 1
        let host = UIHostingController(rootView: OverlayRoot(presenter: self).environmentObject(lock))
        host.view.backgroundColor = .clear
        // VoiceOver stays in the lock screen, not the apps under it.
        host.view.accessibilityViewIsModal = true
        window.rootViewController = host
        self.window = window
        apply()
        // The cover goes up on UIKit's notice too: when the phone locks, SwiftUI's phase
        // change comes after iOS has taken the app switcher's snapshot.
        for name in [UIScene.willDeactivateNotification, UIScene.didEnterBackgroundNotification] {
            NotificationCenter.default.addObserver(forName: name, object: scene, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self, name == UIScene.didEnterBackgroundNotification || !OwnerAuth.isAsking else { return }
                    self.update(isLocked: self.isLocked, isActive: false)
                }
            }
        }
        // And comes down on it: a sheet iOS shows over Tailscale's sign-in page, a passkey's or
        // an Apple Account's, can come and go with no phase change SwiftUI reports, and the
        // cover would then stay over the launcher with nothing to take it away.
        NotificationCenter.default.addObserver(forName: UIScene.didActivateNotification, object: scene, queue: .main) { [weak self, weak lock] _ in
            MainActor.assumeIsolated { self?.didActivate(lock: lock) }
        }
        NotificationCenter.default.addObserver(forName: UIScene.willEnterForegroundNotification, object: scene, queue: .main) { [weak self, weak lock] _ in
            MainActor.assumeIsolated {
                guard let lock else { return }
                self?.willEnterForeground(lock: lock)
            }
        }
    }

    /// Back from the background, a lock that's due comes up at once: iOS gives the page under
    /// the cover its focus back, and hands it the keys typed, before Ovenlight is active and
    /// `RootView` locks.
    func willEnterForeground(lock: LockManager) {
        guard lock.lockIsDue else { return }
        lock.willBecomeActive()
        update(isLocked: lock.isLocked, isActive: false)
    }

    /// A lock that came due on the way back comes up before the page's window is keyed.
    func didActivate(lock: LockManager?) {
        if let lock { willEnterForeground(lock: lock) }
        update(isLocked: isLocked, isActive: true)
    }

    /// Face ID's prompt for an owner's change held the cover back (see `RootView`). One the
    /// person left for the app switcher leaves Ovenlight inactive, with no phase change to
    /// bring the cover: it goes up a moment later, once a prompt that succeeded has had time
    /// to make Ovenlight active again.
    static func ownerAuthEnded() {
        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(500))
            guard let installed, !OwnerAuth.isAsking, UIApplication.shared.applicationState == .inactive else { return }
            installed.update(isLocked: installed.isLocked, isActive: false)
        }
    }

    func update(isLocked: Bool, isActive: Bool) {
        let hid = self.isLocked || !self.isActive
        if isLocked { lockedSinceShown = true }
        // Only an unlock the lock screen showed fades it: at launch, before the window
        // exists, a launch that doesn't lock would otherwise flash it.
        if window != nil, self.isLocked && !isLocked { unlocked = true }
        self.isLocked = isLocked
        self.isActive = isActive
        apply()
        guard hid, !isLocked, isActive else { return }
        WebViewPool.shared.pagesAppeared(cameToFront: !lockedSinceShown)
        lockedSinceShown = false
    }

    /// The cover appears at once, so nothing private reaches the app switcher snapshot.
    /// Once Ovenlight is active again it fades away, and so does the lock screen after an
    /// unlock.
    private func apply() {
        guard let window else { return }
        // Out of VoiceOver's and Voice Control's reach under the lock: the lock screen's modal
        // view holds only its own window, and the launcher's glass controls stay in reach
        // through its opacity and SwiftUI's hiding.
        mainWindow?.accessibilityElementsHidden = isLocked
        if isLocked || !isActive {
            // What has the keyboard as the cover or the lock goes up: when Ovenlight left, a page's
            // field loses its input session in the background, before a return locks.
            if window.isHidden { focusReturn = mainWindow.flatMap(FocusReturn.init) }
            window.layer.removeAllAnimations()
            window.alpha = 1
            window.isHidden = false
            // Typing must not reach a page under the lock, and iOS would bring its keyboard
            // back above this window on return.
            if isLocked, !window.isKeyWindow {
                mainWindow?.endEditing(true)
                window.makeKey()
            }
        } else if !window.isHidden {
            mainWindow?.makeKey()
            let done: (Bool) -> Void = { [weak self] _ in
                guard let self else { return }
                let fromLock = self.unlocked
                // Before the guard: a fade the app switcher cuts short leaves the cover, not
                // the lit lock screen.
                self.unlocked = false
                guard !self.isLocked, self.isActive else { return }
                window.isHidden = true
                window.alpha = 1
                // Only now, with the lock screen gone: the field the lock took the keyboard from has it back.
                let back = self.focusReturn
                self.focusReturn = nil
                if fromLock, let back, let main = self.mainWindow, back.mayReturn(in: main) { back.giveBack() }
                // VoiceOver's focus was on the lock screen: it moves to the launcher, back in reach.
                if fromLock { UIAccessibility.post(notification: .screenChanged, argument: nil) }
            }
            UIView.animate(withDuration: 0.3, delay: 0, options: [.beginFromCurrentState, .curveEaseOut],
                           animations: { window.alpha = 0 }, completion: done)
        }
    }
}

struct OverlayRoot: View {
    @ObservedObject var presenter: OverlayPresenter

    var body: some View {
        if presenter.isLocked || presenter.unlocked {
            LockScreen()
        } else if !presenter.isActive {
            PrivacyCover()
        }
    }
}

/// A field that had the keyboard as Ovenlight's lock came up, which gets it back after the
/// unlock, as it does after the phone's own lock.
@MainActor
final class FocusReturn {
    private(set) weak var field: UIView?
    /// The router opened or showed something since: the unlock leads there instead.
    var routed = false
    /// The field's page loaded since: a navigation, a reload or a Keep Warm copy going live.
    private var reloaded = false
    private weak var page: WKWebView?
    private var loading: NSKeyValueObservation?

    /// The first responder in `window`, when it has an input session. WebKit's `isEditable`
    /// says a page's field has the keyboard, which a field the page focused by script, or one
    /// whose keyboard the person put down, doesn't.
    init?(in window: UIWindow) {
        func firstResponder(in view: UIView) -> UIView? {
            view.isFirstResponder ? view : view.subviews.lazy.compactMap(firstResponder).first
        }
        guard let field = firstResponder(in: window), let input = field as? UITextInput, input.isEditable != false else { return nil }
        self.field = field
        var view = field.superview
        while let next = view, !(next is WKWebView) { view = next.superview }
        page = view as? WKWebView
        loading = page?.observe(\.isLoading) { [weak self] webView, _ in
            MainActor.assumeIsolated { if webView.isLoading { self?.reloaded = true } }
        }
    }

    /// With nothing routed, the page as it was, and nothing over the field: no sheet, and no
    /// node's screen over its page, which takes no keys (`nodeCovered`).
    func mayReturn(in window: UIWindow) -> Bool {
        guard !routed, !reloaded, let field, (page?.navigationDelegate as? WebCoordinator)?.nodeCovered != true else { return false }
        var top = window.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top.map { field.isDescendant(of: $0.view) } ?? false
    }

    /// The field gets the keys back. With no hardware keyboard WebKit brings a page's keyboard
    /// back only for a focus it counts as the person's, which a focus from Ovenlight's own script
    /// is: the page's focused field gets the focus again from one.
    func giveBack() {
        field?.becomeFirstResponder()
        // Seen on iOS 26 and 27. On iOS 18 it is read from WebKit's source, not run there.
        page?.evaluateJavaScript(Self.focusAgain(before: .now + 0.5), in: nil, in: .defaultClient)
    }

    /// Focuses again the field that has the focus in the page, which fires no event there, since
    /// it has it already. The walk goes down through open shadow roots and the page's own frames
    /// to the field itself, as `typedScript` does, and leaves a frame it can't read alone:
    /// focusing the frame would take the focus from the field inside. Not after `deadline`: a
    /// page held up that long might run it under the lock.
    static func focusAgain(before deadline: Date) -> String {
        "Date.now() < \(Int(deadline.timeIntervalSince1970 * 1000)) && (() => { let e = document.activeElement; "
            + "while (e?.shadowRoot?.activeElement || e?.tagName === 'IFRAME') { "
            + "if (e.tagName !== 'IFRAME') { e = e.shadowRoot.activeElement; continue; } "
            + "let inner = null; try { inner = e.contentDocument?.activeElement; } catch {} if (!inner) return; e = inner; } "
            + "if (e && e !== e.ownerDocument.body) e.focus(); })()"
    }
}

/// Reports the window this view lands in.
struct WindowCatcher: UIViewRepresentable {
    let onWindow: (UIWindow) -> Void

    func makeUIView(context: Context) -> CatcherView { CatcherView(onWindow: onWindow) }
    func updateUIView(_ uiView: CatcherView, context: Context) {}

    final class CatcherView: UIView {
        let onWindow: (UIWindow) -> Void
        init(onWindow: @escaping (UIWindow) -> Void) {
            self.onWindow = onWindow
            super.init(frame: .zero)
            isUserInteractionEnabled = false
        }
        required init?(coder: NSCoder) { fatalError() }
        override func didMoveToWindow() {
            super.didMoveToWindow()
            if let window { onWindow(window) }
        }
    }
}

/// Ovenlight's palette, from the asset catalog: an oven light, from its bright core out to
/// ember.
extension Color {
    /// The brand color, the app's accent: controls and surfaces that stay warm in both appearances.
    static let ember = Color.accentColor
    /// The screen behind the lock screen, the privacy cover and the launcher.
    static let ovenInterior = Color("OvenInterior")
    /// The light's warm core, where it leaves the island.
    static let lampCore = Color("LampCore")
    /// The lamp's glow: washes, halos and highlights, never text.
    static let lampGlow = Color("LampGlow")
    /// Behind grouped lists and forms: warm paper in place of the system's cool grey.
    static let groupedBackground = Color("GroupedBackground")
    /// Rows on `groupedBackground`: white in light, a warm step up from it in dark.
    static let groupedRow = Color("GroupedRow")
    /// Labels on ember: white in light, and in dark a deep brown, where white on the brighter
    /// ember is too faint to read.
    static let onEmber = Color("OnEmber")
    /// Secondary content text (details, row values): `.secondary` is about 3.2:1 on the warm
    /// paper, this is 4.5:1 or more on it, its rows and the system backgrounds, light and dark.
    /// Over the lamp's light, `overLight`.
    static let secondaryText = Color("SecondaryText")
    /// Secondary text drawn straight on the lamp's light (the welcome, the tiles' captions),
    /// 4.5:1 or more on its brightest: in light, `secondaryText` as Increase Contrast draws it;
    /// in dark, the primary label, since near the light's core no grey reaches 4.5:1. On glass
    /// over the light, `.primary` (`ovenlightGlass`).
    static let overLight = Color(UIColor { trait in
        trait.userInterfaceStyle == .dark ? .label
            : UIColor(named: "SecondaryText")!.resolvedColor(with: trait.modifyingTraits { $0.accessibilityContrast = .high })
    })
    /// Text links drawn straight on the lamp's light: the brand ember, deepened in light and
    /// lifted in dark to 4.5:1 or more on the light behind the welcome's links.
    static let overLightLink = Color(UIColor { trait in
        trait.userInterfaceStyle == .dark
            ? UIColor(red: 0xFF / 255, green: 0xA6 / 255, blue: 0x6B / 255, alpha: 1)
            : UIColor(red: 0x9A / 255, green: 0x3A / 255, blue: 0x0B / 255, alpha: 1)
    })
    /// The system's secondary label, darker in light mode (left alone in dark and with
    /// Increase Contrast): 3.2:1 on the warm paper, this 4.7:1, in the same hue. For warnings
    /// and form footers, whose words have to stay legible beside the row text.
    static let footerText = Color(UIColor { trait in
        trait.userInterfaceStyle == .dark || trait.accessibilityContrast == .high
            ? .secondaryLabel : UIColor(red: 60 / 255, green: 60 / 255, blue: 67 / 255, alpha: 0.75)
    })
}
