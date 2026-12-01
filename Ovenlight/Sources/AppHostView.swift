import SwiftUI
import WebKit

/// Full-screen host for one app: a band at the top in the page's header color, behind the
/// status bar and the chrome's handle, and its web view below, with the tuck-away chrome from
/// `AppChrome` as the only thing Ovenlight draws over it. A page that asks for
/// `viewport-fit=cover` runs to the bottom and side edges; one that doesn't stays inside the
/// side safe areas. A status bar down one side (the iPhone Duo's) has the band's color under
/// it, and no page runs there, whatever it asks for.
struct AppHostView: View {
    let app: WebApp
    let onClose: () -> Void
    /// Closes it as Leave removes it.
    let onLeave: () -> Void

    /// The screen over the page fading once the page shows.
    static let reveal = Animation.easeInOut(duration: 0.3)

    @ObservedObject private var pool = WebViewPool.shared
    // Any change to the nodes can change the app's route, which the pool checks.
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    /// The app's page showed once since the launcher opened it (see `WebCoordinator.opened`).
    @State private var opened = false

    var body: some View {
        // An app removed while its cover closes (Leave, access ended) gets no new web view:
        // the pool would make its data store again, and load it. One renamed while open (a
        // shared app's new name, or a discovered one's) shows its new name.
        if let app = registry.apps.first(where: { $0.id == app.id }) {
            // The same live web view on every call, unless the app's route changed since it
            // was made: then a new one through the right node, and a new page around it.
            let (webView, coordinator) = pool.webView(for: app)
            AppPage(app: app, onClose: onClose, onLeave: onLeave, webView: webView, coordinator: coordinator)
                .id(ObjectIdentifier(coordinator))
                .onAppear {
                    guard !opened else { return }
                    opened = true
                    coordinator.opened()
                }
        } else {
            Color(.systemBackground)
                .ignoresSafeArea()
                .interactiveDismissDisabled()
        }
    }
}

private struct AppPage: View {
    let app: WebApp
    let onClose: () -> Void
    let onLeave: () -> Void

    @EnvironmentObject private var lock: LockManager
    @EnvironmentObject private var node: NodeManager
    @EnvironmentObject private var registry: AppRegistry
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    private let webView: WKWebView
    @ObservedObject private var coordinator: WebCoordinator
    @ObservedObject private var sharing = OwnerSharing.shared
    // The app is itself a full-screen cover, so the root's sheets can't present over it;
    // sign-in and Share present from here.
    @State private var sheet: RootSheet?
    @State private var feedback: FeedbackCapture?
    @State private var mail: MailDraft?
    @State private var leaving: Membership?
    @State private var aboutCopy = false
    @State private var aboutGoLive = false
    @State private var aboutCalls = false
    /// For a moment after the copy turns a change down, its label says so.
    @State private var notSaved = false
    /// Changes the copy turned down while this screen is up, so reopening the app says nothing.
    @State private var refusals = 0
    @ObservedObject private var network = NetworkPath.shared
    @ObservedObject private var push = PushRegistration.shared
    @State private var safeArea = EdgeInsets()
    /// The screen over the page, which leaves as the page shows (`reveal`).
    @StateObject private var cover: LaunchCover

    init(app: WebApp, onClose: @escaping () -> Void, onLeave: @escaping () -> Void, webView: WKWebView, coordinator: WebCoordinator) {
        self.app = app
        self.onClose = onClose
        self.onLeave = onLeave
        self.webView = webView
        self.coordinator = coordinator
        // Made once, as the view first appears. A warm reopen goes straight to the live page.
        _cover = StateObject(wrappedValue: LaunchCover(app: app, pageShows: coordinator.pageShows))
    }

    var body: some View {
        let icon = registry.icon(for: app)
        // The page's own header, which the band switches to under the screen over it, before that
        // screen fades.
        let band = AppChrome.bandColor(page: coordinator.headerColor, pageShows: coordinator.pageShows)
        // The side a status bar runs down, if it does.
        let statusBarEdge = safeArea.statusBarEdge
        let side = statusBarEdge == nil ? AppChrome.bandColor(page: coordinator.underPageColor, pageShows: coordinator.pageShows) : band
        let bandBelowSafeArea = AppChrome.bandBelowSafeArea(safeArea, isCopy: coordinator.copyMade != nil, voiceOver: voiceOver)
        // The screen over the page goes as the page shows, and is back the moment it doesn't, in
        // the same update as the band and the overlay under it.
        let shown = cover.revealed && coordinator.pageShows
        // The placeholder, Can't Reach or Can't Open: drawn below, and what the status bar reads on.
        let opaqueCover = NodeActionOverlay.opaque(nodeAction: nodeAction?.action, pageShows: shown, loadError: coordinator.loadError)
        // The placeholder, the one of them drawn below with no error, starts in the colors the
        // page painted the last time it showed.
        let launchColors = opaqueCover && coordinator.loadError == nil && gateFailure == nil ? cover.colors[colorScheme] : nil
        let underBar = launchColors?.band ?? AppChrome.underBar(band: band, opaqueCover: opaqueCover)
        ZStack {
            // Neither the side nor the band animates on its own: the screen over them fades.
            side
                .ignoresSafeArea()
                .animation(nil, value: side)
            VStack(spacing: 0) {
                // No page runs under the status bar or the handle, which lives in this band.
                band
                    .ignoresSafeArea(edges: [.top, .horizontal])
                    .animation(nil, value: band)
                    .frame(height: bandBelowSafeArea)
                ZStack {
                    // Files that finished while the person was back in the launcher, once the
                    // page is in a window to present over (it isn't yet as the view appears).
                    // And the keys of a hardware keyboard, which scroll it, without a tap first.
                    // The page stays visible under the opaque placeholder, which fades out over
                    // it, and takes no touches until it has loaded.
                    WebViewContainer(webView: webView, covered: NodeActionOverlay.covers(nodeAction: nodeAction?.action, pageShows: coordinator.pageShows,
                                                                                          loadError: coordinator.loadError), onWindow: {
                        coordinator.appeared()
                        if nodeAction == nil { webView.becomeFirstResponder() }
                    })
                        // Until the page shows, the node's card sits on the system background,
                        // not on whatever the web view draws before then, such as a white blank
                        // document in dark mode. An overlay, so WebKit still sees its view.
                        .overlay { if !coordinator.pageShows { Color(.systemBackground) } }
                        .ignoresSafeArea(edges: coordinator.fitsCover
                                         ? Edge.Set([.bottom, .horizontal]).subtracting(statusBarEdge.map(Edge.Set.init) ?? [])
                                         : .bottom)
                        // Moves at once, under the placeholder, rather than with its fade.
                        .transaction { $0.animation = nil }
                        .allowsHitTesting(coordinator.pageShows && nodeAction == nil)
                    // A zIndex keeps this over the page as it fades out: without one, SwiftUI
                    // draws a view leaving a ZStack behind its siblings.
                    if let nodeAction {
                        NodeActionOverlay(appName: app.name, action: nodeAction.action) {
                            if case .needsLogin(let url) = node.state {
                                sheet = .login(url)
                            } else if node.state == .awaitingApproval {
                                sheet = .approve
                            } else if !node.ownerEnabled {
                                node.signIn()
                            }
                        } retry: {
                            Task { await nodeAction.node.restart() }
                        } close: {
                            onClose()
                        }
                        .zIndex(1)
                    }
                }
            }
            // The opaque screens over the page cover the band and the side as well, all of it
            // under the status bar and the handle, and each leaves in one fade.
            if opaqueCover {
                if let error = coordinator.loadError {
                    LoadErrorView(title: ConnectionCopy.cantOpen(app.name), message: error,
                                  retry: { coordinator.reload() }, close: onClose)
                        .coveringBand(bandBelowSafeArea)
                        .transition(.opacity)
                        .zIndex(1)
                } else if let failure = gateFailure {
                    LoadErrorView(failure, refused: coordinator.gate == .unreachable && isRefused,
                                  retry: { coordinator.reload() }, close: onClose)
                        .coveringBand(bandBelowSafeArea)
                        .transition(.opacity)
                        .zIndex(1)
                } else {
                    // Up at once, so nothing under it shows as it changes.
                    LaunchPlaceholder(app: app, icon: icon, inAppsColors: launchColors != nil)
                        .environment(\.colorScheme, launchColors.map { $0.page.isLight ? .light : .dark } ?? colorScheme)
                        .coveringBand(bandBelowSafeArea, page: launchColors?.page.color, band: launchColors?.band,
                                      under: Edge.Set([.bottom, .horizontal]).subtracting(statusBarEdge.map(Edge.Set.init) ?? []))
                        .transition(.asymmetric(insertion: .identity, removal: .opacity))
                        .zIndex(1)
                }
            }
            AppChrome(
                app: app,
                icon: icon,
                webView: webView,
                isLoaded: cover.faded,
                isCovered: coordinator.loadError != nil || nodeAction != nil,
                header: underBar,
                actions: AppChromeActions(
                    home: onClose,
                    reload: { coordinator.reload() },
                    share: shareAction,
                    sendFeedback: app.hasConnector && coordinator.pageShows && canReachComputer
                        ? { Task { await captureFeedback() } } : nil,
                    sendFeedbackUnavailable: app.hasConnector && computerMissing
                        ? ConnectionCopy.feedbackWhenBack(owner: app.sharedBy) : nil,
                    reportProblem: { mail = .problemReport(for: app) },
                    leave: leaveAction,
                    lock: { lock.lock() },
                    aboutLabel: {
                        if copyLabel?.goesLive == true { aboutGoLive = true } else if copyLabel != nil { aboutCopy = true } else if callsLabel != nil { aboutCalls = true }
                    },
                    notifications: push.showsSwitch(for: app) ? (push.isOn(app), push.denied, { push.setOn($0, for: app) }) : nil
                ),
                label: label,
                band: bandBelowSafeArea,
                belowStatusBarTaps: AppChrome.belowStatusBarTaps(safeArea),
                teachesHandle: !app.isTrial
            )
            .zIndex(2)
            .alert(ConnectionCopy.copyTitle, isPresented: $aboutCopy, presenting: coordinator.copyMade) { _ in
                Button("Try Again") { coordinator.reload() }
                Button("OK", role: .cancel) {}
            } message: { made in
                Text(ConnectionCopy.copyDetail(app: app.name, owner: app.sharedBy, made: made, offline: !network.isSatisfied,
                                               appDown: !coordinator.copyLooksForLive, ownSlug: app.isShared ? nil : app.slug))
            }
            // Go Live goes as Try Again does. The alert goes with the copy.
            .alert(ConnectionCopy.goLiveTitle, isPresented: $aboutGoLive, presenting: coordinator.copyMade) { _ in
                Button(ConnectionCopy.notNow, role: .cancel) {}
                Button(ConnectionCopy.goLive) { coordinator.reload() }
            } message: { _ in
                Text(ConnectionCopy.goLiveDetail(app.name))
            }
            .alert(ConnectionCopy.cantReach(app.name), isPresented: $aboutCalls) {
                Button("Try Again") { coordinator.tryCallsAgain() }
                Button("OK", role: .cancel) {}
            } message: {
                Text(ConnectionCopy.callsDetail(app: app.name, owner: app.sharedBy, offline: !network.isSatisfied))
            }
            // VoiceOver reaches the way home first, not after the whole page.
            .accessibilitySortPriority(1)
            if let notice = coordinator.notice {
                VStack {
                    Spacer()
                    Text(notice)
                        .font(.footnote.weight(.medium))
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .frame(minHeight: 34)
                        .ovenlightGlass(in: Capsule())
                        .padding(.horizontal, 24)
                        .padding(.bottom, 12)
                        // Announced as it shows.
                        .accessibilityHidden(true)
                }
                .allowsHitTesting(false)
                .transition(.opacity)
                .zIndex(3)
            }
        }
        .sensoryFeedback(.warning, trigger: coordinator.refusedWrites)
        .onChange(of: coordinator.refusedWrites) { refusals += 1 }
        .task(id: refusals) {
            guard refusals > 0 else { return }
            // VoiceOver hears it once for changes turned down one after another.
            if !notSaved { AccessibilityNotification.Announcement(ConnectionCopy.notSaved).post() }
            notSaved = true
            try? await Task.sleep(for: .seconds(3))
            if !Task.isCancelled { notSaved = false }
        }
        // VoiceOver hears the switch, as a reader sees the label: to the copy as it opens. The
        // way back is the coordinator's Live again.
        .onChange(of: coordinator.copyMade) { old, new in
            if let new, old == nil { AccessibilityNotification.Announcement(ConnectionCopy.showingCopy(new)).post() }
        }
        // As the copy offers to go live. Go Live does nothing once the offer ends.
        .onChange(of: coordinator.offersLive) { _, offers in
            if offers { AccessibilityNotification.Announcement(ConnectionCopy.canGoLiveSaid(app.name)).post() } else { aboutGoLive = false }
        }
        // And as a live page's calls stop reaching its computer, and after each Try Again that
        // still can't, where nothing else would tell them.
        .onChange(of: callsLabel != nil && !coordinator.calls.looking) { _, cantReach in
            if cantReach { AccessibilityNotification.Announcement(ConnectionCopy.cantReachComputer(owner: app.sharedBy)).post() }
        }
        // The page under the node's screen takes no keys, nor keeps its keyboard up, and
        // raises nothing (`nodeCovered`). From the start too: the coordinator outlives the view.
        .onChange(of: nodeAction != nil, initial: true) { _, covered in
            coordinator.nodeCovered = covered
            if covered { webView.endEditing(true) }
        }
        // The alert's Try Again does nothing once the calls recover.
        .onChange(of: coordinator.calls.failing) { _, failing in
            if !failing { aboutCalls = false }
        }
        .animation(.easeOut(duration: 0.25), value: coordinator.notice)
        .animation(.easeOut(duration: 0.25), value: coordinator.liveAgain)
        .animation(.easeOut(duration: 0.25), value: coordinator.spellsOutCopy)
        .animation(.easeOut(duration: 0.25), value: coordinator.copyMade)
        .animation(.easeOut(duration: 0.25), value: coordinator.calls.failing)
        .animation(AppHostView.reveal, value: coordinator.pageShows)
        .animation(.easeOut(duration: 0.25), value: coordinator.loadError)
        .animation(.easeOut(duration: 0.25), value: coordinator.gate)
        // The page's colors are in place under the screen over it before that screen fades, and
        // the tip waits for the fade's end. Back under it, the screen is up at once.
        .onChange(of: coordinator.pageShows) { _, shows in
            guard shows else { return cover.cover() }
            var fade = 0
            withAnimation(AppHostView.reveal) {
                fade = cover.lift()
            } completion: {
                withAnimation(.easeOut(duration: 0.25)) { cover.fadeEnded(fade) }
            }
        }
        .onChange(of: colorScheme) { coordinator.readColorsAgain() }
        // All but the bottom, which the keyboard moves.
        .onGeometryChange(for: EdgeInsets.self) {
            EdgeInsets(top: $0.safeAreaInsets.top, leading: $0.safeAreaInsets.leading, bottom: 0, trailing: $0.safeAreaInsets.trailing)
        } action: { safeArea = $0 }
        .statusBarHidden(false)
        .background(StatusBarTone(over: underBar))
        // One already up as the page opens too, unless the reopen's own try takes it down
        // (`retriesOnReopen`): VoiceOver's first focus is the way home.
        .announcing(coverStatus, initially: !coordinator.retriesOnReopen)
        .sheet(item: $sheet) { sheet in
            switch sheet {
            case .login(let url): TailscaleSheet(signIn: url, sheet: $sheet, over: app)
            case .approve: TailscaleSheet(signIn: nil, sheet: $sheet)
            case .invite(let machine, let app): InviteComposer(machine: machine, app: app)
            default: EmptyView()
            }
        }
        .sheet(item: $feedback) { capture in
            FeedbackSheet(app: app, screenshot: capture.image, pageURL: capture.pageURL)
        }
        // The sign-in page the overlay's Connect waited for: the root can't present over the app.
        .onChange(of: node.signInIntent.login) {
            if sheet == nil, feedback == nil, let url = node.takeSignInLogin() { sheet = .login(url) }
        }
        .mailComposer($mail)
        .leaveConfirmation($leaving, before: onLeave)
        .onAppear {
            // Reopening an app that couldn't reach its computer, or couldn't load, tries again.
            if coordinator.retriesOnReopen { coordinator.reload() }
        }
        // Closed to the launcher, the page keeps running in the pool, but records nothing.
        .onDisappear { WebViewPool.stopCapture(in: webView) }
        .task {
            // Whether Share applies comes from the owner's connector.
            if !app.isShared, app.discovered { await sharing.refreshIfStale(apps: registry.apps) }
        }
        // VoiceOver's two-finger scrub goes back to the launcher, like Back does elsewhere.
        .accessibilityAction(.escape, onClose)
    }

    /// The node's own screen over the page (see `NodeActionOverlay.cover`).
    private var nodeAction: (node: MembershipNode, action: NodeActionOverlay.Action)? {
        guard let appNode = NodeActionOverlay.coverNode(coordinator.node, owner: node.owner, app: app,
                                                        refused: node.route(for: app.startURL) == .refused,
                                                        ownerSuffix: node.owner.magicDNSSuffixSeen),
              let action = NodeActionOverlay.cover(for: appNode.state, app: app, ownerEnabled: node.ownerEnabled,
                                                   loaded: coordinator.hasLoadedOnce, loadError: coordinator.loadError)
        else { return nil }
        return (appNode, action)
    }

    private var gateFailure: LoadErrorView.Failure? {
        LoadErrorView.failure(for: coordinator.gate, app: app, refused: isRefused, cantReachDetail: coordinator.cantReachDetail)
    }

    /// One of the owner's apps on a tailnet the phone doesn't know: Try Again can't help.
    private var isRefused: Bool { !app.isShared && node.route(for: app.startURL) == .refused }

    private var coverStatus: String? {
        NodeActionOverlay.coverStatus(app: app.name, loadError: coordinator.loadError, nodeAction: nodeAction?.action,
                                      gateFailure: gateFailure.map { ($0.title, $0.message) }, pageShows: coordinator.pageShows)
    }

    /// Whether the computer is what a note can't reach: from a copy, under failing calls or a failed
    /// node action. Under sign-in or approval it is the person's step that is missing, not the computer.
    private var computerMissing: Bool {
        if coordinator.copyMade != nil || coordinator.calls.failing { return true }
        if case .failed = nodeAction?.action { return true }
        return false
    }

    /// Whether a note to the computer could get there: not when it is missing, nor under the node's screen.
    private var canReachComputer: Bool { !computerMissing && nodeAction == nil }

    /// What the chrome says of the copy on screen, if one is.
    private var copyLabel: CopyLabel? {
        guard let made = coordinator.copyMade, coordinator.pageShows else { return nil }
        // Offline, the phone is what can't reach the computer, as Try Again's alert just said.
        return CopyLabel(made: made, owner: app.sharedBy, looking: coordinator.lookingForLive && network.isSatisfied, notSaved: notSaved,
                         downApp: coordinator.copyLooksForLive ? nil : app.name, canGoLive: coordinator.offersLive ? app.name : nil,
                         spelledOut: coordinator.spellsOutCopy)
    }

    /// What the chrome says of a live page whose calls can't reach its computer (see `CallWatch`).
    private var callsLabel: CopyLabel? {
        guard coordinator.calls.failing else { return nil }
        return CopyLabel(cantReach: app.sharedBy, looking: coordinator.calls.looking && network.isSatisfied)
    }

    private var label: CopyLabel? { CopyLabel.shown(copy: copyLabel, calls: callsLabel, liveAgain: coordinator.liveAgain) }

    /// Share, for the owner's own apps the connector says are shareable.
    private var shareAction: (() -> Void)? {
        guard let info = sharing.info(for: app), info.app.shareable else { return nil }
        return { sheet = .invite(info.machine, info.app) }
    }

    /// Leave, for apps someone shared: all of that person's apps go, this one included.
    private var leaveAction: (owner: String, action: () -> Void)? {
        guard let id = app.membershipID, let membership = node.memberships.memberships.first(where: { $0.id == id }) else { return nil }
        return (membership.ownerName, { leaving = membership })
    }

    /// Snapshots the page as it is now, then asks for a note.
    private func captureFeedback() async {
        let image = try? await webView.takeSnapshot(configuration: WKSnapshotConfiguration())
        feedback = FeedbackCapture(image: image, pageURL: webView.url)
    }
}

/// The status bar's tone over the band, before iOS 26. iOS 26 reads what is under the bar
/// itself, wherever the bar is (on the iPhone Duo, down a column beside the band, not over
/// it), so there the style stays the default. Earlier versions follow light or dark mode,
/// which would hide it on a dark band in light mode. The app's hosting controller asks this
/// child controller for its style.
private struct StatusBarTone: UIViewControllerRepresentable {
    let over: Color

    func makeUIViewController(context: Context) -> Controller { Controller() }

    func updateUIViewController(_ controller: Controller, context: Context) {
        guard #unavailable(iOS 26.0) else { return }
        controller.style = over.isLight(in: context.environment) ? .darkContent : .lightContent
    }

    final class Controller: UIViewController {
        var style = UIStatusBarStyle.default {
            didSet { if style != oldValue { setNeedsStatusBarAppearanceUpdate() } }
        }
        override var preferredStatusBarStyle: UIStatusBarStyle { style }
    }
}

struct WebViewContainer: UIViewRepresentable {
    let webView: WKWebView
    /// Something of Ovenlight's covers the page. SwiftUI's `accessibilityHidden` doesn't reach a
    /// hosted view's content, so the page's own flag takes it out of VoiceOver's reach.
    let covered: Bool
    /// Runs a turn after the page lands in a window, outside the view update.
    let onWindow: () -> Void

    func makeUIView(context: Context) -> UIView {
        let container = Container()
        container.onWindow = onWindow
        container.backgroundColor = .clear
        webView.removeFromSuperview()
        webView.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(webView)
        NSLayoutConstraint.activate([
            webView.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: container.trailingAnchor),
            webView.topAnchor.constraint(equalTo: container.topAnchor),
            webView.bottomAnchor.constraint(equalTo: container.bottomAnchor),
        ])
        return container
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        // As the cover leaves, once: VoiceOver moves into the page it can now reach.
        if webView.accessibilityElementsHidden, !covered { UIAccessibility.post(notification: .layoutChanged, argument: webView) }
        webView.accessibilityElementsHidden = covered
    }

    final class Container: UIView {
        var onWindow: () -> Void = {}
        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil { DispatchQueue.main.async(execute: onWindow) }
        }
    }
}

private extension View {
    /// Opaque, in the system background, from the top of the screen: over the band `height`
    /// below the top safe area, and the status bar's side and top. Or in `page`, out to the
    /// safe area's edges `under`, and `band` above it and down the status bar's side.
    @ViewBuilder
    func coveringBand(_ height: CGFloat, page: Color? = nil, band: Color? = nil, under: Edge.Set = []) -> some View {
        if let page, let band {
            background(page, ignoresSafeAreaEdges: under).padding(.top, height).background(band)
        } else {
            padding(.top, height).background(Color(.systemBackground))
        }
    }
}

struct FeedbackCapture: Identifiable {
    let id = UUID()
    var image: UIImage?
    var pageURL: URL?
}

/// Shown over an app when its connection needs someone: the owner's sign-in or device
/// approval, or a failure with a retry. Plain waiting is the app's launch placeholder. A
/// guest never sees sign-in, approval or Tailscale.
struct NodeActionOverlay: View {
    enum Action: Equatable {
        case signIn
        case ownerApproval
        case failed(String)
    }

    let appName: String
    let action: Action
    let connect: () -> Void
    let retry: () -> Void
    /// The way home while the app hasn't loaded and its bar is tucked away.
    let close: () -> Void

    /// The node's screen over an app's page: none under a load error, which says its own. Before
    /// the page loads, any action. Over a page that loaded, live or its copy, sign-in, owner
    /// approval and a stuck node, which no looking for the computer gets past.
    static func cover(for state: NodeState, app: WebApp, ownerEnabled: Bool, loaded: Bool, loadError: String?) -> Action? {
        loadError == nil ? action(for: state, app: app, ownerEnabled: ownerEnabled, overPage: loaded) : nil
    }

    /// The node whose screen covers `app`: its own, or for one of the owner's apps `refused` before
    /// the owner's tailnet is known, the owner's, which asks for the sign-in that shows whether the
    /// app is on it. Once it is known, a refused app is on another account.
    static func coverNode<Node>(_ appNode: Node?, owner: Node, app: WebApp, refused: Bool, ownerSuffix: String?) -> Node? {
        appNode == nil && refused && !app.isShared && (ownerSuffix ?? "").isEmpty ? owner : appNode
    }

    /// Whether the page is out of reach, for VoiceOver too: under the node's screen (`cover`),
    /// the placeholder or Can't Reach before it shows, or a load error.
    static func covers(nodeAction: Action?, pageShows: Bool, loadError: String?) -> Bool {
        nodeAction != nil || !pageShows || loadError != nil
    }

    /// Whether what covers the page is opaque: the launch placeholder or Can't Reach before it
    /// shows, or a load error. The node's screen is a card: on the page once it shows, which shows
    /// around it, and on the system background before.
    static func opaque(nodeAction: Action?, pageShows: Bool, loadError: String?) -> Bool {
        loadError != nil || (nodeAction == nil && !pageShows)
    }

    /// What the cover over the page says, for VoiceOver as it appears: the node's screen, in
    /// place of the launch placeholder or over a page, before Can't Reach or Offline.
    static func coverStatus(app: String, loadError: String?, nodeAction: Action?,
                            gateFailure: (title: String, message: String)?, pageShows: Bool) -> String? {
        if let loadError { return "\(ConnectionCopy.cantOpen(app)). \(loadError)" }
        if let nodeAction {
            switch nodeAction {
            case .signIn: return ConnectionCopy.signIn(toOpen: app)
            case .ownerApproval: return ConnectionCopy.approveDevice
            case .failed(let message): return message
            }
        }
        guard !pageShows, let gateFailure else { return nil }
        return "\(gateFailure.title). \(gateFailure.message)"
    }

    /// Over a page, only sign-in, owner approval and a stuck node, which no Try Again restarts:
    /// another failed node starts again from the copy's Try Again (see `WebCoordinator.lookAgain`)
    /// or, under a live page's Can't reach, from its own (`WebCoordinator.tryCallsAgain`).
    static func action(for state: NodeState, app: WebApp, ownerEnabled: Bool, overPage: Bool = false) -> Action? {
        if overPage, case .failed = state, !state.isStuck { return nil }
        if app.isShared {
            switch state {
            case .failed(let message): return .failed(message)
            default: return nil // a lost login means the share ended; Ovenlight removes the app
            }
        }
        switch state {
        case .needsLogin: return .signIn
        case .idle where !ownerEnabled: return .signIn
        case .awaitingApproval: return .ownerApproval
        case .failed(let message): return .failed(message)
        default: return nil
        }
    }

    var body: some View {
        // Scrolls only when the largest text sizes don't fit.
        ViewThatFits(in: .vertical) {
            content
            ScrollView { content }
        }
    }

    private var content: some View {
        VStack(spacing: 16) {
            switch action {
            case .signIn:
                symbol("person.badge.key")
                Text(ConnectionCopy.signIn(toOpen: appName))
                    .font(.headline)
                    .multilineTextAlignment(.center)
                    .accessibilityAddTraits(.isHeader)
                primary("Sign In", action: connect)
            case .ownerApproval:
                OwnerApprovalPrompt(approve: connect, offersDifferentAccount: false)
            case .failed(let message):
                symbol("exclamationmark.triangle")
                Text(message)
                    .font(.subheadline)
                    .multilineTextAlignment(.center)
                if !NodeState.failed(message).isStuck { primary("Try Again", action: retry) }
            }
            Button(action: close) { Text("Back to Apps").minimumHitArea() }
        }
        .padding(24)
        .ovenlightGlass(in: RoundedRectangle(cornerRadius: 24, style: .continuous))
        .padding(24)
    }

    /// As the approval card's button and every other large one.
    private func primary(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) { Text(title).font(.headline).frame(maxWidth: .infinity) }
            .buttonStyle(.ovenlightProminent)
            .buttonBorderShape(.capsule)
            .controlSize(.large)
    }

    private func symbol(_ name: String) -> some View {
        Image(systemName: name)
            .font(.system(size: 36))
            .foregroundStyle(.secondary)
            // The words under it say the same.
            .accessibilityHidden(true)
    }
}

/// Why an app couldn't open, in the join sheet's voice: a glyph, a display title, the detail,
/// and Try Again when it can help. The glyph is Wi-Fi when the phone is offline or its own
/// connection didn't come up; anything else is the computer or its page, as the copy's label
/// shows it.
struct LoadErrorView: View {
    static let cantReachSymbol = "desktopcomputer.trianglebadge.exclamationmark"
    static let offlineSymbol = "wifi.exclamationmark"

    let title: String
    let message: String
    var symbol = LoadErrorView.cantReachSymbol
    let retry: (() -> Void)?
    /// Back to Apps as the one prominent button, as joining's Done is for an invite that ran out.
    var backIsPrimary = false
    let close: () -> Void

    /// A gate's failure: its words and picture, and whether it's an invite that ran out.
    typealias Failure = (title: String, message: String, symbol: String, inviteEnded: Bool)

    /// Can't Reach, Couldn't Connect or You're Offline, from the gate, before the page has
    /// loaded, with its picture: Wi-Fi when it's the phone's own connection, else the computer.
    /// A starter past its expiry, whose copy doesn't open, says what joining says of an invite
    /// that ran out, since trying again can't help (`KeepWarmSession.starterExpired`).
    static func failure(for gate: AppLoadGate, app: WebApp, refused: Bool, cantReachDetail: String) -> Failure? {
        if gate == .unreachable, let owner = app.sharedBy, KeepWarmSession.starterExpired(app) {
            return (JoinError.expired.title(owner: owner, app: app.name), JoinError.expired.message(owner: owner, app: app.name),
                    LoadErrorView.cantReachSymbol, true)
        }
        return switch gate {
        case .unreachable:
            (ConnectionCopy.cantReach(app.name), refused ? ConnectionCopy.notOnThisAccount(app.name) : cantReachDetail,
             LoadErrorView.cantReachSymbol, false)
        case .notConnected: (ConnectionCopy.couldntConnect, ConnectionCopy.couldntConnectDetail, LoadErrorView.offlineSymbol, false)
        case .offline: (ConnectionCopy.offline, ConnectionCopy.offlineDetail, LoadErrorView.offlineSymbol, false)
        default: nil
        }
    }

    /// The message with the command in it, `ovenlight doctor`, set as code, in a monospaced face.
    static func styled(_ message: String) -> AttributedString {
        var text = AttributedString(message)
        var rest = text.startIndex..<text.endIndex
        while let command = text[rest].range(of: "ovenlight doctor") {
            text[command].inlinePresentationIntent = .code
            rest = command.upperBound..<text.endIndex
        }
        return text
    }

    var body: some View {
        // Scrolls only when the largest text sizes don't fit.
        ViewThatFits(in: .vertical) {
            content
            ScrollView { content.padding(.vertical, 24) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var content: some View {
        VStack(spacing: 10) {
            Image(systemName: symbol)
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
                .padding(.bottom, 12)
                .accessibilityHidden(true)
            Text(title)
                .font(.display(.title2))
                .accessibilityAddTraits(.isHeader)
            Text(Self.styled(message))
                .foregroundStyle(Color.secondaryText)
            VStack(spacing: 12) {
                if let retry { primary("Try Again", action: retry) }
                if backIsPrimary {
                    primary("Back to Apps", action: close)
                } else {
                    Button(action: close) { Text("Back to Apps").minimumHitArea() }
                }
            }
            .padding(.top, 22)
        }
        .multilineTextAlignment(.center)
        .padding(.horizontal, 24)
    }

    private func primary(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).font(.headline).frame(maxWidth: .infinity)
        }
        .buttonStyle(.ovenlightProminent)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
    }
}

extension LoadErrorView {
    /// The screen for a gate's failure: Try Again unless the app is refused, or its invite ran
    /// out, which Back to Apps alone answers, as joining does.
    init(_ failure: Failure, refused: Bool, retry: @escaping () -> Void, close: @escaping () -> Void) {
        self.init(title: failure.title, message: failure.message, symbol: failure.symbol,
                  retry: refused || failure.inviteEnded ? nil : retry, backIsPrimary: failure.inviteEnded, close: close)
    }
}
