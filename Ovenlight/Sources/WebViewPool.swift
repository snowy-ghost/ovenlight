import AVFoundation
import Combine
import os
import SafariServices
import SwiftUI
import UIKit
import UIKit.UIGestureRecognizerSubclass
import WebKit

/// Waits for the screen's next frame.
@MainActor
private final class NextFrame: NSObject {
    private let done: () -> Void

    private init(_ done: @escaping () -> Void) { self.done = done }

    static func wait() async {
        await withCheckedContinuation { (next: CheckedContinuation<Void, Never>) in
            CADisplayLink(target: NextFrame { next.resume() }, selector: #selector(tick)).add(to: .main, forMode: .common)
        }
    }

    @objc private func tick(_ link: CADisplayLink) {
        link.invalidate()
        done()
    }
}

/// Keeps a live web view per recently used app, so switching apps doesn't reload them.
/// Changes when a view on screen is replaced, so its `AppHostView` fetches the new one.
@MainActor
final class WebViewPool: ObservableObject {
    static let shared = WebViewPool()

    private var views: [UUID: WKWebView] = [:]
    private var coordinators: [UUID: WebCoordinator] = [:]
    /// A failed share's words from a view that went before saying them, for the app's next view.
    private var owedShareFailures: [UUID: String] = [:]
    private var recent: [UUID] = []
    private let maxLive = 4
    /// Files that finished while their app was off screen or locked, oldest first, until
    /// its page shows them. They outlive the app's view, not the app or its data.
    var waitingDownloads: [UUID: [URL]] = [:]

    private init() {
        // Last session's downloads: files shared, cancelled or left waiting, and any a quit
        // left behind.
        try? FileManager.default.removeItem(at: DownloadPolicy.directory)
        NotificationCenter.default.addObserver(forName: UIApplication.didReceiveMemoryWarningNotification,
                                               object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.trim(keeping: 1) }
        }
    }

    /// Each app's renderer ends (`RendererEnds`) and page dialogs, kept as its view is dropped
    /// and made again, so the dialogs the person stopped stay stopped (see `WebCoordinator.opened`).
    var kept: [UUID: (rendererEnds: RendererEnds, dialogs: PageDialogs)] = [:]

    /// Drops the app's waiting files and deletes them, when the app goes or its data does.
    func dropWaitingDownloads(of id: UUID) {
        for file in waitingDownloads.removeValue(forKey: id) ?? [] { DownloadPolicy.removeFolder(of: file) }
    }

    func webView(for app: WebApp) -> (WKWebView, WebCoordinator) {
        if let view = views[app.id], let coordinator = coordinators[app.id] {
            // The app's route changed since its view was made (the owner's tailnet became
            // known, or another one): the view starts over through the right node, on
            // screen or not.
            if Routing.mayLoad(built: coordinator.node, current: NodeManager.shared.node(for: app)) {
                touch(app.id)
                // Its name now, for the page's dialogs, after a rename while it was open.
                coordinator.app = app
                return (view, coordinator)
            }
            discard(app.id)
        }
        touch(app.id)

        let config = WKWebViewConfiguration()
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: app.dataStoreID)
        // The owner's tailnet apps go through the owner's node, shared apps through their
        // owner's guest node, and nothing else loads (see `Routing.route`).
        let node = NodeManager.shared.node(for: app)
        Self.configure(config)

        let view = WKWebView(frame: .zero, configuration: config)
        // Route the store the web view actually holds, now and after every node restart.
        let store = view.configuration.websiteDataStore
        if let node {
            node.attach(store, for: app.id)
        } else {
            let direct = !app.isShared && NodeManager.shared.route(for: app.startURL) == .direct
            store.proxyConfigurations = direct ? [] : [MembershipNode.closedProxy]
        }
        view.allowsBackForwardNavigationGestures = true
        // On (WebKit's default), the delegate's menu is the only one: off, a long press on a link
        // shows nothing, and with no delegate it opens a Safari preview past the proxy.
        view.allowsLinkPreview = true
        // Short pages still rubber-band, so pulling down at the top can bring the chrome back.
        view.scrollView.alwaysBounceVertical = true
        view.scrollView.contentInsetAdjustmentBehavior = .never
        // Opaque, so WebKit reports the page's own background as its under-page color, which
        // colors the band above it where the page names no theme color. A transparent view
        // reports WebKit's default whatever the page paints. Nothing shows through it: the
        // placeholder and covers sit over it.
        view.isOpaque = true
        view.backgroundColor = .systemBackground
        #if DEBUG
        view.isInspectable = true
        #endif

        let coordinator = WebCoordinator(app: app, node: node)
        coordinator.shareFailureOwed = owedShareFailures.removeValue(forKey: app.id)
        view.navigationDelegate = coordinator
        view.uiDelegate = coordinator
        coordinator.webView = view
        // One made while locked missed the lock's pause: it stays quiet until the unlock.
        if OverlayPresenter.pageWindow == nil { Self.setMediaSuspended(true, in: view) }
        // Every app waits for its host to answer before the first navigation, however it's
        // reached (see AppLoadGate).
        coordinator.openGate()

        views[app.id] = view
        coordinators[app.id] = coordinator
        trim(keeping: maxLive)
        return (view, coordinator)
    }

    /// What a node saw of a call from an app's view (see `FrontProxy.calls`). Only calls to
    /// the app's own host count: a page's calls elsewhere say nothing about its computer.
    func called(store: UUID, host: String, reached: Bool) {
        guard let coordinator = coordinators[store], host == Discovery.normalizedHost(coordinator.app.host) else { return }
        coordinator.called(reached: reached)
    }

    /// Opens a page of the app in its view from the app node `node`, a notification's (see
    /// `WebCoordinator.open`).
    func open(_ app: WebApp, at url: URL, node: String?) {
        webView(for: app).1.open(url, node: node)
    }

    /// Sends a share into the app's page, for the picker that just saw its computer answer. A
    /// page standing on its copy, or on an error a copy could take over, gives way to a new one:
    /// the share never waits in a view that could show it a copy.
    func share(_ request: URLRequest, to app: WebApp) {
        if let coordinator = coordinators[app.id], !coordinator.canTakeShare { discard(app.id) }
        webView(for: app).1.share(request)
    }

    /// On unlock and as a share sheet closes: only the page on top can show its files (see
    /// `WebCoordinator.presentWaitingDownloads`); other apps' files wait for their page.
    func presentWaitingDownloads() {
        coordinators.values.forEach { $0.presentWaitingDownloads() }
    }

    /// Unlocked, or back in front: the page on screen carries on as when it appears, and a copy
    /// past its age goes from every view (see `WebCoordinator.pageAppeared`).
    func pagesAppeared(cameToFront: Bool, now: Date = .now) {
        coordinators.values.forEach { $0.pageAppeared(cameToFront: cameToFront, now: now) }
    }

    /// Where opening the app is, while it has a view, for Report a Problem.
    func opening(of id: UUID) -> String? {
        coordinators[id].map { WebCoordinator.opening(gate: $0.gate, failure: $0.loadFailure) }
    }

    /// Whether the app's live page loaded and shows no error, for the rating prompt: its copy
    /// doesn't count, nor a page whose calls can't reach its computer.
    func hasOpened(_ id: UUID) -> Bool {
        coordinators[id].map { $0.hasLoadedOnce && $0.loadError == nil && $0.copyMade == nil && !$0.calls.failing } ?? false
    }

    /// What every app view gets, whichever app it shows.
    static func configure(_ config: WKWebViewConfiguration) {
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        // No fraudulent-website check: an app's page is its owner's own, not one to warn about.
        config.preferences.isFraudulentWebsiteWarningEnabled = false
        config.applicationNameForUserAgent = userAgentName(after: config.applicationNameForUserAgent)
        // In every frame. WebKit also runs it in a frame's first about:blank document, but only
        // for a frame made without an address to load (see docs/security.md).
        config.userContentController.addUserScript(WKUserScript(source: noDirectConnections, injectionTime: .atDocumentStart,
                                                                forMainFrameOnly: false))
        config.userContentController.addUserScript(WKUserScript(source: WebCoordinator.editWatch, injectionTime: .atDocumentStart,
                                                                forMainFrameOnly: false, in: .defaultClient))
    }

    /// Takes WebRTC and WebTransport away from pages. Their traffic goes around the node's
    /// proxy: WebRTC's to any address a page names through a TURN relay, and on iOS 26
    /// WebTransport's straight to it (on iOS 27 it fails at once and sends nothing). Nothing in
    /// Ovenlight uses either. Each interface becomes a fixed undefined that page script can't
    /// delete or set back.
    static let noDirectConnections = """
        for (const target of [window, Window.prototype]) {
            for (const name of Object.getOwnPropertyNames(target)) {
                if (!/^((webkit)?RTC|WebTransport)/.test(name)) continue;
                delete target[name];
                if (target === window) Object.defineProperty(window, name, { value: undefined });
            }
        }
        """

    /// The end of every app view's user agent, so a page can tell it runs in Ovenlight.
    /// WebKit's own name (`Mobile/...`) stays before it, so pages still see mobile Safari.
    /// `OvenlightClaude/1` tells a page that a tap on Claude's links opens Claude's own app
    /// (`NavigationPolicy.opensInClaude`).
    nonisolated static func userAgentName(after webKitName: String?,
                                          version: String? = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) -> String {
        [webKitName, "OvenlightClaude/1", "Ovenlight/\(version ?? "?")"].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " ")
    }

    /// Ends every microphone and camera stream, on screen or not, so none runs under the lock.
    func stopCapture() {
        views.values.forEach(Self.stopCapture)
    }

    /// Pauses every page's sound and keeps pages from starting any, as the lock goes up (`configure`
    /// lets them autoplay). Paused first, so the unlock resumes nothing: only the person starts it again.
    func setMediaSuspended(_ suspended: Bool) {
        views.values.forEach { Self.setMediaSuspended(suspended, in: $0) }
    }

    static func setMediaSuspended(_ suspended: Bool, in view: WKWebView) {
        if suspended { view.pauseAllMediaPlayback() }
        view.setAllMediaPlaybackSuspended(suspended)
    }

    /// Ends one page's microphone and camera streams, as its app closes to the launcher.
    static func stopCapture(in view: WKWebView) {
        view.setMicrophoneCaptureState(.none)
        view.setCameraCaptureState(.none)
    }

    /// Ends a page's streams as its view goes (`discard`). A test swaps it to see which it reached.
    var stopsCapture: @MainActor (WKWebView) -> Void = WebViewPool.stopCapture(in:)

    /// Drops a coordinator whose route is stale, or whose page ended out of its window and is
    /// back in it, unless the pool already replaced it, and tells the app's screen to fetch a
    /// new view.
    func replace(_ coordinator: WebCoordinator) {
        guard coordinators[coordinator.app.id] === coordinator else { return }
        discard(coordinator.app.id)
        objectWillChange.send()
    }

    /// Drops every view routed through `node`, which is logging out: its next start must
    /// not route them again, into whatever network it signs in to. An app on screen fetches
    /// a new view through its route.
    func discard(attachedTo node: MembershipNode) {
        discard { $0.node === node }
    }

    /// Drops every view whose app's route changed since it was made (see `Routing.mayLoad`),
    /// on screen or not, as the owner's tailnet changes.
    func discardStaleRoutes() {
        discard { !Routing.mayLoad(built: $0.node, current: NodeManager.shared.node(for: $0.app)) }
    }

    private func discard(where matches: (WebCoordinator) -> Bool) {
        let ids = coordinators.filter { matches($0.value) }.map(\.key)
        guard !ids.isEmpty else { return }
        ids.forEach(discard)
        objectWillChange.send()
    }

    func discard(_ id: UUID) {
        // No node puts its proxy back on the store at its next start, and nothing the
        // view still runs goes anywhere until a new view routes the store again.
        NodeManager.shared.detach(id)
        views[id]?.configuration.websiteDataStore.proxyConfigurations = [MembershipNode.closedProxy]
        views[id].map(stopsCapture)
        views[id]?.stopLoading()
        coordinators[id]?.stop()
        if let owed = coordinators[id]?.shareFailureOwed { owedShareFailures[id] = owed }
        views[id]?.removeFromSuperview()
        views[id] = nil
        coordinators[id] = nil
        recent.removeAll { $0 == id }
    }

    private func touch(_ id: UUID) {
        recent.removeAll { $0 == id }
        recent.insert(id, at: 0)
    }

    /// Pages off screen go, oldest first, except those with downloads under way, which go
    /// at a later trim.
    private func trim(keeping count: Int) {
        for id in recent.dropFirst(count) where views[id]?.window == nil && coordinators[id]?.isDownloading != true {
            discard(id)
        }
    }
}

/// Navigation and UI delegate for one app's web view.
@MainActor
final class WebCoordinator: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate, WKDownloadDelegate,
                             SFSafariViewControllerDelegate {
    fileprivate(set) var app: WebApp
    /// The node the app loads through, if any; the first navigation then waits for the gate.
    let node: MembershipNode?
    var usesNode: Bool { node != nil }
    weak var webView: WKWebView? {
        didSet {
            if let webView, webView !== oldValue {
                webView.addGestureRecognizer(TouchWatcher { [weak self] in self?.lastTouch = .now })
            }
            colorWatchers = [
                webView?.observe(\.themeColor, options: .initial) { [weak self] view, _ in
                    MainActor.assumeIsolated { self?.themeColor = view.themeColor }
                },
                webView?.observe(\.underPageBackgroundColor, options: .initial) { [weak self] view, _ in
                    MainActor.assumeIsolated {
                        self?.underPageColor = view.underPageBackgroundColor
                        // Its background changed: so may what it paints.
                        self?.readColors()
                    }
                },
            ].compactMap { $0 }
        }
    }

    @Published var loadError: String? { didSet { if loadError == nil { loadFailure = nil } } }
    /// What put `loadError` up, for Report a Problem: what failed and its code, never a URL or
    /// an error's own words.
    private(set) var loadFailure: String?
    /// A page that stops counting as loaded stops watching its calls: its next one starts afresh.
    @Published var hasLoadedOnce = false {
        didSet {
            if !hasLoadedOnce {
                endCalls()
                if drawn { drawn = false }
                if paintedColor != nil { paintedColor = nil }
                paintedBackground = nil
            } else {
                crossing = false
            }
        }
    }
    /// The live page is giving way to its copy: the cover goes up before the empty page
    /// replaces it (see `openCopy`). Ends as a page loads, or when the page doesn't give way.
    @Published private(set) var crossing = false
    /// The page that loaded has drawn, or ran out of time to (see `awaitDrawing`).
    @Published private(set) var drawn = false
    /// Whether the person sees the page, rather than the placeholder over it.
    var pageShows: Bool { hasLoadedOnce && drawn && !crossing }
    /// Counts the times the page on screen stopped counting as loaded, so an answer about an
    /// earlier page can't mark this one loaded (see `didFinish`).
    private var unloads = 0
    /// Counts the waits for a page to draw, and the navigations that void one: a page that
    /// leaves for another before it has drawn, as one that replaces itself as it loads, stays
    /// covered for the next document's own wait, up to `leavingWait` (see
    /// `didStartProvisionalNavigation`).
    private var drawing = 0
    /// The page lays itself out to the bottom and side edges (`viewport-fit=cover`), read as
    /// each page finishes loading and before the first one shows, so it never moves. One that
    /// doesn't stays inside the side safe areas.
    @Published private(set) var fitsCover = true
    @Published private(set) var gate: AppLoadGate = .waiting
    /// While the page shows the app's Keep Warm copy: when the copy was made.
    @Published private(set) var copyMade: Date?
    /// The page is a starter copy: its invite is still being claimed (see `NavigationPolicy.decide`).
    /// A Keep Warm copy of a live app is not.
    private var showsStarter: Bool { copyMade != nil && GuestManager.shared.isClaiming(app) }
    /// While Try Again or Reload looks for the computer under a copy (see `lookAgain`).
    @Published private(set) var lookingForLive = false
    /// Changes the copy on screen has turned down, so its label can say so.
    @Published private(set) var refusedWrites = 0
    /// Times the live app came back, a live page loading after a copy whose page showed or its
    /// calls reaching its computer again after they couldn't (see `wentLive`).
    private(set) var backLive = 0
    /// Whether the live page's own calls reach its computer, for its chrome to say when they
    /// don't (see `called`). Only what the chrome shows of it redraws the page.
    private(set) var calls = CallWatch() {
        willSet { if newValue.failing != calls.failing || newValue.looking != calls.looking { objectWillChange.send() } }
    }
    /// Looks for the computer once a call missed (see `watchCalls`).
    private var callLook: Task<Void, Never>?
    /// Nil for an app Keep Warm can't serve.
    private lazy var keepWarm: KeepWarmSession? = KeepWarmSession(app: app, node: node)
    /// The page's theme color and the color WebKit paints around it (its background), kept
    /// current through a light or dark switch and the page's own changes.
    @Published private(set) var themeColor: UIColor?
    @Published private(set) var underPageColor: UIColor?
    private var colorWatchers: [NSKeyValueObservation] = []
    /// What the page paints at its top (`paintedScript`), read as it draws and a second later,
    /// and again as WebKit's color under it changes, the appearance switches or a later page
    /// loads (`readColors`, `readColorsAgain`): a page that puts its look up by script reports a
    /// white background to WebKit under a dark screen. Nil until then, or where nothing is
    /// painted there. The system background where what is there isn't one color and nothing under
    /// it is, on a page that declares no color scheme, whose canvas would be white under a dark
    /// screen.
    @Published private(set) var paintedColor: UIColor?
    /// What the page paints in the middle of the screen, read with `paintedColor`. Not
    /// published: nothing on screen draws it.
    private(set) var paintedBackground: UIColor?
    /// What the page shows at its top: its theme color, what it paints there, or the color
    /// WebKit paints around it.
    var headerColor: UIColor? { themeColor ?? paintedColor ?? underPageColor }

    /// Publishes only a real change: the gate's waits go round every second, and an equal
    /// assignment would redraw the page's cover each time.
    private func advance(_ event: AppLoadGate.Event) {
        let next = gate.next(event)
        if next != gate { gate = next }
        if !next.headsForLive { failShare() }
    }

    #if DEBUG
    /// For tests: as if the gate had come to `gate`.
    func pretend(gate: AppLoadGate) { self.gate = gate }
    #endif

    private static let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "node")
    /// First navigations that failed at the connection level after the probe answered.
    private var failedLoads = 0
    private static let maxFailedLoads = 2
    /// The page's process ending on screen, counted by `RendererEnds`' rule. The pool's, so a
    /// new coordinator for the app keeps it. Settable for tests.
    var rendererEnds: RendererEnds {
        get { WebViewPool.shared.kept[app.id]?.rendererEnds ?? RendererEnds() }
        set { WebViewPool.shared.kept[app.id, default: (RendererEnds(), PageDialogs())].rendererEnds = newValue }
    }
    /// The page's process ended while the person couldn't see it, and the page loads again
    /// once it shows (see `webViewWebContentProcessDidTerminate`).
    private var endedUnseen = false
    /// First pages the connector answered for because the app itself was down.
    private var appDownLoads = 0
    /// A wait to try the app again is pending, until the load it ends in starts.
    private var appDownWaiting = false
    /// One of them was just cancelled, which WebKit reports as a failed load.
    private var cancelledAppDown = false
    /// The page's latest navigation is a link the person tapped or a form they submitted (see
    /// `isTap`), not one the page started itself.
    private var tapped = false
    /// That navigation is a form the person submitted.
    private var submitted = false
    /// A form the person submitted couldn't reach the computer, and its page stayed with what
    /// they typed: no look for the computer gives it up for the copy until the page goes (a new
    /// document commits), or the person's Reload or Try Again.
    private var keptSubmit = false
    /// The load gate, or a look for the computer behind Can't Reach or the copy. Not
    /// private, for tests.
    var gateTask: Task<Void, Never>?
    /// Each download under way, the file it's written to once WebKit asks where, whether the
    /// person started it (see `isTap`), who then hears if it fails, what watches its size, and
    /// whether it was refused for the phone's free space, which that person hears too.
    private var downloads: [ObjectIdentifier: (download: WKDownload, file: URL?, tapped: Bool, watch: NSKeyValueObservation?, full: Bool)] = [:]
    /// Downloads agreed to that WebKit hasn't made yet, each holding its place under the cap.
    private var agreed = AgreedDownloads()
    /// The newest `<a download>` waiting for the page's script to finish (see `decidePolicyFor`),
    /// and whether a round trip to the page's process is out for it.
    private var newestDownload: DialogAnswer<Bool>?
    private var waitingForPage = false
    private var navigations = PageNavigations()
    /// A brief message over the page, such as a download that failed; it goes by itself.
    @Published private(set) var notice: String?
    private var noticeTask: Task<Void, Never>?
    /// The copy stays for what the person typed in it while its computer answers (see
    /// `retryQuietly`), and its label offers to go live (`CopyLabel.goesLive`).
    @Published private(set) var offersLive = false
    /// The live app just came back: for three seconds the chrome's label says Live again
    /// (`CopyLabel.liveAgain`).
    @Published private(set) var liveAgain = false
    private var liveAgainTask: Task<Void, Never>?
    /// A copy's page just showed: for four seconds the handle spells out when the copy was
    /// saved (`CopyLabel.spelledOut`), then shortens to its tag.
    @Published private(set) var spellsOutCopy = false
    private var spellOutTask: Task<Void, Never>?
    /// The copy just opened and its first page hasn't shown yet.
    private var spellOutDue = false
    /// The share sheet up, whichever page presented it, from presenting until it closes.
    private(set) static weak var sheet: ShareSheet?
    /// A sheet that never showed has had its one retry; the next trigger allows another,
    /// so one UIKit keeps refusing can't come back every turn.
    private static var retriedUnseen = false
    /// Looks again every half second while the page's files wait under something Ovenlight
    /// didn't present, until they show, none wait, or the page leaves the screen.
    private var watcher: Task<Void, Never>?
    private var stopped = false
    /// Checks a live page coming back on screen (see `checkStillLive`). Not private, for tests.
    var liveCheck: Task<Void, Never>?
    /// Ends Try Again's "Looking for" over a copy (see `lookAgain`).
    private var looking: Task<Void, Never>?
    /// Where the live app picks up after a copy (see `leaveCopy`), which `load` keeps loading
    /// until a live page has, and the page the copy opened on. Not private, for tests.
    private(set) var returnTo: URL?
    /// Whether the live page `returnTo` loads says Live again: only after a copy whose label
    /// could have shown, its page on screen as it left (see `leaveCopy`).
    private var liveAgainDue = false
    private var copyLanding: URL?
    /// Whether the copy showing looks for the computer by itself (see `showCopy`). It
    /// doesn't when the computer answers and the app on it is what's down.
    private(set) var copyLooksForLive = true
    /// The rules that keep a page showing its copy to the app's own address, and those that
    /// hold back what it sends as it goes (see `CopyContentRules`).
    private var copyRules: (page: WKContentRuleList, leaving: WKContentRuleList, dropped: WKContentRuleList)?
    /// The copy opening, which every call to show it meanwhile waits for (see `showCopy`).
    /// Not private, for tests.
    private(set) var copyOpening: Task<Bool, Never>?
    /// The history entries from before the page last crossed between its copy and the live
    /// app, which Back and Forward don't reach (see `mayGo(to:)`).
    private var beforeCrossing: [WKBackForwardListItem] = []
    /// A refused step stopped the crossing's first page and loaded it again, which it does
    /// once a crossing (see `decidePolicyFor`).
    private var reloadedAfterStep = false
    /// The empty page that takes the page's place before the app's address goes between its
    /// copy and its computer, and what waits for it to load (see `clearPage`).
    private var clearing: WKNavigation?
    private var cleared: CheckedContinuation<Bool, Never>?
    /// An empty page given up on at `clearingWait`, which may finish all the same, until a
    /// load of Ovenlight's own makes it moot (see `didFinish`).
    private var givenUp: WKNavigation?
    /// When the person last touched the page, for telling their changes from the page's own
    /// requests (see `refused`) and their taps from a script's (`handsToClaude`). Only
    /// `TouchWatcher` sets it, and a test.
    var lastTouch = Date.distantPast
    /// This opening's missing or old copy is counted already (see `CopyMisses`).
    private var missCounted = false
    /// Navigations started and not yet ended, those that were under way when Ovenlight
    /// began a load of its own (see `isCurrent`), and those still going that the page stopped
    /// waiting on (`leavingWait`), whose end counts as ever. Held, not named, so an ended
    /// navigation's identity can't pass to a new one.
    private var underWay: [WKNavigation] = []
    private var superseded: [WKNavigation] = []
    private var outwaited: [WKNavigation] = []
    /// Where the live page moves once it has loaded, when the page to return to differs from
    /// the copy's only by its fragment (see `load`).
    private var fragmentAfterLoad: URL?
    /// A page a notification's tap asked for (see `open`): the first load opens it in place
    /// of the start page, a copy opens there when it holds it, and the live app picks up
    /// there after a copy unless the person moved on in it.
    private var firstPage: URL?
    /// The page a notification's tap asked for and the app node it was shown for: each load of
    /// the page names the node (`nodeHeader`) and skips WebKit's cache, so it comes only from
    /// that node, until one commits (`tapNavigation`).
    private var pinnedTap: (page: URL, node: String)?
    private var tapNavigation: WKNavigation?
    /// Whether the page's latest load named a node (`nodeHeader`): only then is a 409
    /// other_node the connector's, since an app's own answer carries one through an older
    /// connector.
    private var loadNamedNode = false
    /// Opens the start page once the host's node changed, as a tapped page's node answers it's
    /// another (`NodeManager.otherNode`).
    var otherNode: @MainActor (WebApp) async -> Void = { await NodeManager.shared.otherNode(of: $0) }
    static let nodeHeader = "Ovenlight-Node"
    /// That page as its live load starts, so the load counts as the person's own (`tapped`):
    /// one that can't reach the computer says so, or brings the copy.
    private var opening: URL?
    private var observers: [NSObjectProtocol] = []

    init(app: WebApp, node: MembershipNode?) {
        self.app = app
        self.node = node
        super.init()
        // A live check ends as Ovenlight leaves: its clock would count the time away. The
        // return starts a new one, as it does the look after a call that missed.
        observers.append(NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification,
                                                                object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.liveCheck?.cancel()
                self?.pauseCalls()
            }
        })
    }

    /// The view was discarded: stop waiting on the node for it, and end its downloads under
    /// way, whose delegate this is no longer, with their files.
    func stop() {
        if let words = dropShare() { shareFailureOwed = words }
        stopped = true
        gateTask?.cancel()
        gateTask = nil
        watcher?.cancel()
        liveCheck?.cancel()
        looking?.cancel()
        callLook?.cancel()
        endClearing(false)
        if let copyRules { webView?.configuration.userContentController.add(copyRules.dropped) }
        keepWarm?.close()
        for observer in observers { NotificationCenter.default.removeObserver(observer) }
        for (download, file, _, _, _) in downloads.values {
            download.cancel { _ in
                if let file { DownloadPolicy.removeFolder(of: file) }
            }
        }
        downloads = [:]
    }

    /// The app opened from the launcher: its dialogs may show again (see `PageDialogs`), and
    /// this opening counts a missing or old copy anew. Not the page back in its window from a
    /// Safari view, or a new view the pool gave the app's screen.
    func opened() {
        dialogs.stopped = false
        missCounted = false
    }

    /// The page landed in a window: files that finished meanwhile show. One whose process ended
    /// unseen gives the app's screen a new view, which loads now that it shows, at the page a
    /// notification asked for meanwhile. With a download under way, which a new view would
    /// cancel, it loads again in place (see `pageAppeared`).
    func appeared() {
        if endedUnseen, isOnScreen, !isDownloading {
            let share = pendingShare
            // Handed on, not failed.
            pendingShare = nil
            WebViewPool.shared.replace(self)
            if let page = firstPage ?? pinnedTap?.page { WebViewPool.shared.open(app, at: page, node: pinnedTap?.node) }
            if let share { WebViewPool.shared.share(share, to: app) }
            return
        }
        presentWaitingDownloads()
        pageAppeared()
        drawAgain()
    }

    /// A page that loaded out of its window waits to draw again once it is in one (see `drew`),
    /// as does one whose navigation to another ended without one. Not while one is under way,
    /// whose document draws next.
    private func drawAgain() {
        if hasLoadedOnce, !drawn, !stopped, underWay.isEmpty, let webView { awaitDrawing(in: webView) }
    }

    /// Reopening an app that couldn't reach its computer, or couldn't load, tries again.
    /// Not one its renderer ends stopped, which waits for Try Again (`RendererEnds`).
    var retriesOnReopen: Bool {
        !hasLoadedOnce && ([.unreachable, .notConnected].contains(gate) || loadError != nil) && !rendererEnds.stopped
    }

    /// Try Again, and Reload from the app menu. A page that already loaded stays on screen
    /// while the path is checked again, and so does a copy (see `lookAgain`). A ready node its app's
    /// computer hasn't answered since it started starts again (`MembershipNode.restartIfUnheard`):
    /// under a copy at once, since its looks were already missing, and otherwise if the gate's first
    /// look through it misses. Not at a reopen, which would restart it at every open while the
    /// computer sleeps.
    func reload(reopening: Bool = false) {
        keptSubmit = false
        rendererEnds.startOver()
        // The person's own say: a page whose process ends can't turn its stopped dialogs back on.
        dialogs.stopped = false
        restart(tapped: !reopening)
    }

    /// Loads the page again, from Try Again or after its process ended. Not one its renderer
    /// ends stopped (see `start`).
    private func restart(tapped: Bool = false) {
        guard !rendererEnds.stopped else { return }
        failedLoads = 0
        appDownLoads = 0
        loadError = nil
        // The gate checks the path again, and says so if it can't reach the computer.
        endCalls()
        if tapped, copyMade != nil || copyOpening != nil { node?.restartIfUnheard(app.host) }
        if copyMade != nil {
            // A copy's page that hasn't loaded, as one a refused step stopped, loads again.
            if !hasLoadedOnce, clearing == nil { Task { _ = await showCopy() } }
            return lookAgain()
        }
        // A copy opening shows in a moment, and whoever opened it looks for the computer:
        // a new gate meanwhile wouldn't know the copy is there.
        if copyOpening != nil { return }
        advance(.retry)
        openGate(restartingOnMiss: tapped)
    }

    /// Opens the gate. `checkingFront` first checks the front proxy, which the page's loads go
    /// through and the gate's probe doesn't, and replaces one that stopped answering. With
    /// `restartingOnMiss`, a first probe that misses restarts a node its app's computer hasn't
    /// answered since it started (see `reload`).
    func openGate(checkingFront: Bool = false, restartingOnMiss: Bool = false) {
        // A page its renderer ends stopped, in a view the pool made anew, stays stopped.
        guard !rendererEnds.stopped else { return fail(ConnectionCopy.pageFailed, "page process ended") }
        gateTask?.cancel()
        let front = checkingFront ? self.node : nil
        gateTask = Task { [weak self] in
            await front?.ensureFront()
            guard !Task.isCancelled else { return }
            await self?.runGate(restartingOnMiss: restartingOnMiss)
        }
    }

    /// Waits for the node, then probes this app's host until it answers or time runs out.
    private func runGate(restartingOnMiss: Bool) async {
        // Nothing from the host's new node while what the phone kept from the old one is still there.
        await PushRegistration.shared.afterNodeChange(of: app.host)
        guard !Task.isCancelled else { return }
        // Without its rules no page loads in the view, the copy's neither.
        if let webView, !(await ContentRules.install(in: webView)) { return await giveUp(copy: false) }
        // A shared app always goes through its owner's node; without one it has no way in.
        if app.isShared && node == nil { return await GuestManager.shared.collectOrphans() }
        // An app of your own on no tailnet Ovenlight knows, such as one from a tailnet the
        // owner was signed in to before: Can't Reach at once, and nothing goes out, not
        // even a probe.
        if node == nil && NodeManager.shared.route(for: app.startURL) == .refused {
            Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): on no known tailnet, refused")
            return await giveUp()
        }
        // An invite still being claimed opens as its starter copy at once: until the claim
        // lands, its computer answers only that this iPhone isn't invited.
        if GuestManager.shared.isClaiming(app), let node, await showCopy() { return await retryQuietly(through: node) }
        let opened = Date.now
        var busySince: Date? = .now
        var probingSince: Date?
        var restartOnMiss = restartingOnMiss
        while !Task.isCancelled, gate == .waiting || gate == .probing {
            // Not even a probe goes through a node the app's route no longer names.
            guard routeIsCurrent() else { return }
            // With no network at all there is nothing to wait for or probe: You're Offline shows
            // at once, and the app opens once the phone has a network again.
            if !hasLoadedOnce, !NetworkPath.shared.isSatisfied {
                // Its copy at once, when it has one, which goes live once the computer answers.
                if let node, await showCopy() { return await retryQuietly(through: node) }
                guard !Task.isCancelled else { return }
                advance(.offline)
                await NetworkPath.shared.satisfied()
                guard !Task.isCancelled, gate == .offline else { return }
                advance(.online)
                probingSince = nil
                busySince = .now
                continue
            }
            // An app at localhost in a debug build has no node to wait for.
            if node == nil || (node?.state == .ready && node?.restarting == false && nodeMayCarry) {
                advance(.nodeReady)
                // Its computer is listed offline, asleep most likely: its copy or Can't Reach
                // shows at once, and the app opens as soon as the computer answers.
                if !hasLoadedOnce, let node, node.isListedOffline(app.host) {
                    await giveUp()
                    return await retryQuietly(through: node)
                }
                // Its computer missed a moment ago, at a look or a tap: its copy at once, which
                // goes live as soon as the computer answers. An app with no copy probes as ever,
                // and so does one carrying a share, which the copy would drop for good
                // (`dropShare`) on what may be a lost first handshake.
                if !hasLoadedOnce, probingSince == nil, pendingShare == nil, let node, node.missedLately(app.host),
                   await keepWarm?.hasCopy == true, await showCopy(givingUp: .gaveUp) {
                    return await retryQuietly(through: node)
                }
                let first = probingSince == nil, since = probingSince ?? .now
                probingSince = since
                let reach = if let node { await node.canReach(app) } else { await Self.canReachDirectly(app.startURL) ? Reach.reached : .unreachable }
                switch reach {
                case .reached:
                    guard !Task.isCancelled else { return }
                    advance(.reached)
                    load()
                    return
                case .notInvited:
                    // The owner stopped sharing it; Ovenlight takes the app away. One still
                    // being claimed stays, and waits for the claim.
                    GuestManager.shared.accessEnded(for: [app])
                    guard GuestManager.shared.isClaiming(app), let node else { return }
                    await giveUp()
                    return await retryQuietly(through: node)
                case .unreachable:
                    // The node starts again, and the gate waits for it as for any node. Not for a
                    // probe cut short, by a second tap or the page going, which says nothing.
                    if restartOnMiss, !Task.isCancelled, let node, node.restartIfUnheard(app.host) {
                        restartOnMiss = false
                        probingSince = nil
                        continue
                    }
                }
                restartOnMiss = false
                if Date.now.timeIntervalSince(since) >= AppLoadGate.reachTimeout { return await giveUpForCopy() }
                // Its first probe missed: its copy, when it has one. Without one, carrying a share,
                // after a live load failed (which counts to `maxFailedLoads` this way), or if it
                // fails to open, the probes go on to `reachTimeout`. Over a page already loaded
                // too, unlike the checks above: a Reload loses the page either way.
                if first, pendingShare == nil, failedLoads == 0, !Task.isCancelled, let node, await keepWarm?.hasCopy == true,
                   await showCopy(givingUp: .gaveUp) {
                    return await retryQuietly(through: node)
                }
                try? await Task.sleep(for: .seconds(1))
            } else {
                advance(.nodeNotReady)
                probingSince = nil
                // Sign-in and node failures have their own screens and wait for the owner. A node
                // still connecting, or failed, shows the app's copy after a moment.
                guard let node else { return }
                // A node retrying is up, waiting only for a computer to answer: one the network
                // lists offline is asleep, and gets the ready branch's answer at once. An open
                // carrying a share keeps the waits below, which `giveUp` would cut short.
                if node.state.isRetrying, !hasLoadedOnce, pendingShare == nil, node.isListedOffline(app.host) {
                    await giveUp()
                    return await retryQuietly(through: node)
                }
                // A node that failed, short of stuck, won't come back by itself: no wait for it,
                // unless a share waits, which the copy would drop (`failShare`) before its moment.
                // Logged once the copy shows: with none, this runs at each wake of the wait below.
                if nodeIsConnectingOrFailed, (node.state.isOff && pendingShare == nil) || Date.now.timeIntervalSince(opened) >= KeepWarm.nodeWait,
                   await showCopy() {
                    logGivingUp(AppLoadGate.nodeGiveUp(node.state))
                    return await retryQuietly(through: node)
                }
                let deadline = AppLoadGate.nodeDeadline(busySince: &busySince, state: node.state, now: .now)
                if let deadline, Date.now >= deadline { return await giveUpForCopy(AppLoadGate.nodeGiveUp(node.state)) }
                await Self.change(of: node, before: deadline)
            }
        }
    }

    /// Waits for the node to change (its state, or its status, which says what the owner's
    /// node carries), or the phone's network to drop, for a second at most, and never past
    /// `deadline`. The second catches a change made before the waits listened.
    static func change(of node: MembershipNode, before deadline: Date?) async {
        let wait = min(deadline.map { max($0.timeIntervalSinceNow, 0) } ?? 1, 1)
        await withTaskGroup(of: Void.self) { group in
            group.addTask { @MainActor in
                // Only the first: objectWillChange sends unasked, and a second change before this
                // task runs again (a node coming up sets its status, then its state) would trap.
                for await _ in node.objectWillChange.first().values { return }
            }
            group.addTask { @MainActor in
                // Only a drop: the publisher starts with the path as it is now.
                for await satisfied in NetworkPath.shared.$isSatisfied.dropFirst().values where !satisfied { return }
            }
            group.addTask { try? await Task.sleep(for: .seconds(wait)) }
            await group.next()
            group.cancelAll()
        }
    }

    /// Probes the app behind its Can't Reach screen or its copy, from at once (a computer can
    /// be listed offline for a moment while it answers) until it answers, Try Again starts
    /// over, `deadline` passes, or the app closes to the launcher, after which opening it
    /// again tries again. A copy goes live within seconds of the computer answering.
    private func retryQuietly(through node: MembershipNode, until deadline: Date? = nil) async {
        // A copy looks only on screen, where the person sees it go live, and again as the page
        // comes back (see `pageAppeared`).
        while !Task.isCancelled, gate == .unreachable || gate == .copy, copyMade == nil || isOnScreen, routeIsCurrent() {
            if node.state == .ready, !node.restarting, nodeMayCarry {
                switch await node.canReach(app) {
                case .reached:
                    // A copy whose computer answers goes live only once the app does too: the
                    // connector answers the probe itself, the app up or not.
                    if copyMade != nil, !copyLooksForLive, await !Self.appAnswers(app, through: node.session()) {
                        offerLive(false)
                        break
                    }
                    // Not under the person's hands, unless they asked for live (Try Again, Reload
                    // or Go Live): the copy stays while a touch holds, or while what they typed
                    // is still in the page (`typedScript`), and then its label offers to go live.
                    // A page that fills and focuses its own fields holds nothing. Accepted: typed
                    // text that was cleared beside text the page filled holds the copy, which the
                    // label says. Lost: text in a closed shadow root, text an editor keeps
                    // outside the page's fields, and a select picker left open past the touch's
                    // 10 seconds.
                    // A copy whose page hasn't loaded goes live at once: no one has typed into it.
                    if copyMade != nil, hasLoadedOnce, !lookingForLive {
                        let typed = await Self.hasTyped(in: webView)
                        // Never under the lock, where VoiceOver would say the app's name: the
                        // next look on screen offers it.
                        offerLive(typed && isOnScreen)
                        if typed || lastTouch >= Date.now - Self.touchHolds { break }
                    }
                    // The copy may have gone off screen while the probe was out.
                    guard !Task.isCancelled, gate == .unreachable || gate == .copy, copyMade == nil || isOnScreen else { return }
                    if copyMade != nil {
                        Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): its computer is back")
                        // Once the copy's page is gone, the live app loads, whatever started
                        // meanwhile. Until then the copy stays, and the next probe tries again.
                        guard await leaveCopy() else { break }
                    }
                    advance(.woke)
                    return load()
                case .notInvited:
                    GuestManager.shared.accessEnded(for: [app])
                    guard GuestManager.shared.isClaiming(app) else { return }
                case .unreachable:
                    offerLive(false)
                }
            } else {
                offerLive(false)
            }
            // A copy the mailbox brought meanwhile stands in for Can't Reach.
            if gate == .unreachable, copyMade == nil, await keepWarm?.hasCopy == true, await showCopy() { continue }
            if let deadline, Date.now >= deadline { return }
            try? await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval))
            guard webView?.window != nil else { return }
        }
    }

    private static let directProbe: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 4
        config.waitsForConnectivity = false
        return URLSession(configuration: config)
    }()

    /// Whether the app itself answers, not only its computer's connector: a HEAD of its start
    /// page, which the connector passes on, answered with anything but its app-down 502.
    private static func appAnswers(_ app: WebApp, through session: URLSession?) async -> Bool {
        var request = URLRequest(url: app.startURL)
        request.httpMethod = "HEAD"
        guard let (_, response) = try? await session?.cappedData(for: request), let http = response as? HTTPURLResponse else { return false }
        return !AppLoadGate.appIsDown(status: http.statusCode, header: http.value(forHTTPHeaderField: ConnectorError.header))
    }

    /// Any HTTP answer from the host counts; only connection-level failures don't.
    static func canReachDirectly(_ startURL: URL) async -> Bool {
        guard let url = URL(string: OvenlightManifest.path, relativeTo: startURL)?.absoluteURL else { return false }
        return (try? await directProbe.cappedData(from: url)) != nil
    }

    /// Can't Reach, or the copy when there is one, even over a page already on screen, which
    /// could only fail to change anything.
    private func giveUp(_ event: AppLoadGate.Event = .gaveUp, copy: Bool = true) async {
        guard !Task.isCancelled else { return }
        // A copy another call opened meanwhile, such as a tapped link's, stays, and that call
        // looks for the computer.
        guard copyMade == nil else { return }
        logGivingUp(event)
        if copy, await showCopy() { return }
        guard !Task.isCancelled else { return }
        // The mailbox may have a copy its computer left there.
        if copy, keepWarm != nil { MailboxRefresh.fetchIfDue(app) }
        advance(event)
        // A page already on screen keeps it. Once a page has loaded, only the person's Reload
        // checks the path again, so an alert tells them it couldn't reach the computer.
        if hasLoadedOnce {
            gate = .ready
            alertCantReach(event == .nodeGaveUp ? ConnectionCopy.notConnected : nil)
        }
    }

    /// The gate's line in the log as it gives up, which tells its opening from a pooled page's.
    private func logGivingUp(_ event: AppLoadGate.Event) {
        Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): \(event == .gaveUp ? "unreachable" : "not connected", privacy: .public)")
    }

    /// The gate gives way to the copy early, logged as `giveUp` logs it.
    private func showCopy(givingUp event: AppLoadGate.Event) async -> Bool {
        logGivingUp(event)
        return await showCopy()
    }

    /// Gives up, and while the copy stands in, keeps looking for the computer.
    private func giveUpForCopy(_ event: AppLoadGate.Event = .gaveUp) async {
        await giveUp(event)
        if gate == .copy, copyLooksForLive, let node { await retryQuietly(through: node) }
    }

    private func load() {
        appDownWaiting = false
        guard routeIsCurrent(), nodeMayCarry, let webView else { return }
        if shareStarted { pendingShare = nil }
        if let pendingShare {
            guard let navigation = start(.request(pendingShare)) else { return failShare() }
            shareStarted = true
            sharing = navigation
            opening = pendingShare.url
            return
        }
        let current = webView.backForwardList.currentItem?.url
        let shared = sharedItem != nil && webView.backForwardList.currentItem === sharedItem
        if let page = returnTo {
            // A load, never a reload, which would send again whatever the page on screen was
            // asked with. An address with a fragment in the document on screen, the copy's,
            // would only move within it: the document, live, then its fragment.
            var document = URLComponents(url: page, resolvingAgainstBaseURL: false)
            document?.fragment = nil
            if page.fragment != nil, let current, Self.sameDocument(page, current), let url = document?.url {
                if start(.page(url)) != nil { fragmentAfterLoad = page }
            } else {
                start(.page(page))
            }
        } else if let firstPage {
            // A page a notification asked for since, over the one from before.
            start(.page(firstPage))
        } else if current != nil, !shared {
            start(.again)
        } else {
            // WebKit ignores a reload before anything has committed, and Reload never sends a
            // share again.
            start(.page(app.startURL))
        }
    }

    /// Opens a page of the app from the app node `node`, as a notification's tap asks: at once
    /// over a live page, or as the first load when none has loaded. Over a copy, the copy shows
    /// the page when it holds it, and the live app picks up there, unless the person moves on
    /// from there.
    func open(_ url: URL, node: String?) {
        pinnedTap = node.map { (Self.withoutFragment(url), $0) }
        guard let webView, hasLoadedOnce else {
            firstPage = url
            return
        }
        if copyMade != nil {
            firstPage = url
            // Moving on is measured from the tap, not from where the copy first opened.
            if keepWarm?.holds(url) == true {
                copyLanding = nil
                start(.page(url))
            } else {
                copyLanding = webView.backForwardList.currentItem?.url
            }
            return
        }
        // A live load needs no page kept: if it can't reach the computer, the copy that
        // steps in is told where it was going (see `handle`).
        firstPage = nil
        guard routeIsCurrent(), nodeMayCarry, start(.page(url)) != nil else { return }
        opening = url
    }

    // MARK: Share

    /// A share on its way to the live app. It goes when the gate loads, or at once on a live
    /// page, and leaves here when the app answers it or it fails, so nothing loads it twice.
    private(set) var pendingShare: URLRequest?
    /// It's on its way, and goes once: a load after this (Reload, Try Again) is the page's own,
    /// since the app may already have the share and a second POST could add it twice.
    private var shareStarted = false
    /// The share's load, until it commits, and the history entry it landed on, a redirect's
    /// included, which Reload loads the start page over (see `load`). A later page at the same
    /// address is an entry of its own, which Reload loads again.
    private var sharing: WKNavigation?
    private weak var sharedItem: WKBackForwardListItem?
    /// Its failure's words still owed to a page that wasn't on screen to say them.
    fileprivate(set) var shareFailureOwed: String?

    /// A view whose process ended unseen is replaced as it shows, and a share in it would go with
    /// it. One that keeps its view for a download loads again in place, with the share.
    var canTakeShare: Bool {
        gate.headsForLive && copyMade == nil && copyOpening == nil && clearing == nil && (!endedUnseen || isDownloading)
    }

    /// Opens the share's request in the live app, or tells the person it went no further. Every way
    /// a copy could open, or a failed load be tried again, drops it first (`failShare`).
    func share(_ request: URLRequest) {
        pendingShare = request
        shareStarted = false
        // It takes an earlier share's place, and that one's unsaid failure goes with it, even
        // one a dropped view left the pool for this one.
        shareFailureOwed = nil
        guard canTakeShare, !rendererEnds.stopped else { return failShare() }
        // An ended page's process comes back as it shows, and the load then is the share's.
        guard gate == .ready, !endedUnseen else { return }
        guard routeIsCurrent(), nodeMayCarry else { return failShare() }
        // A wait to try the app again would load the start page over the share. The try's own
        // load under way counts, and the share's answer takes the tries left.
        if appDownWaiting { gateTask?.cancel(); appDownLoads = 0 }
        load()
    }

    /// The share goes no further, and the page carries on as it would have: the live app, its
    /// copy, or Can't Reach.
    private func failShare() {
        if let words = dropShare() { sayShareFailed(words) }
    }

    /// What a dropped share's failure says. Once its request left with no answer from the app
    /// (its connector saying the app is down included), the app may have it. Nothing tries it
    /// again either way.
    private func dropShare() -> String? {
        guard pendingShare != nil else { return nil }
        pendingShare = nil
        Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): a share wasn't sent")
        return shareStarted ? ShareCopy.noAnswer(app) : ShareCopy.cantReach(app, offline: !NetworkPath.shared.isSatisfied)
    }

    private func sayShareFailed(_ words: String) {
        shareFailureOwed = topController is UIAlertController ? words : nil
        guard shareFailureOwed == nil else { return }
        let alert = UIAlertController(title: words, message: nil, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        present(alert, orElse: { [weak self] in self?.shareFailureOwed = words })
    }

    /// A load into the page: an address, a request a window the page opened made, the page
    /// again, or an empty page at an address (see `clearPage`).
    private enum Load {
        case page(URL)
        case request(URLRequest)
        case again
        case empty(at: URL)
    }

    /// Every load into the page goes through here, and none goes while its renderer ends
    /// stopped it (`RendererEnds`): only Try Again or Reload starts it over. A load of
    /// Ovenlight's own (`own`) takes the error's place, and supersedes the navigations under
    /// way, a fragment an earlier load was to move to and an empty page given up on. WebKit
    /// can't tell Ovenlight's loads from the page's, so the page's count starts over instead
    /// (see `PageNavigations`), and Reload always loads. One the page asked for (a form sent
    /// again, its fragment, a window it opened) is the page's own.
    @discardableResult
    private func start(_ load: Load, own: Bool = true) -> WKNavigation? {
        guard let webView, !rendererEnds.stopped else { return nil }
        if own {
            loadError = nil
            navigations = PageNavigations()
            superseded = Array((superseded + underWay + outwaited).suffix(20))
            underWay = []
            outwaited = []
            fragmentAfterLoad = nil
            givenUp = nil
        }
        switch load {
        case .page(let url): return loadPage(url, in: webView)
        case .request(let request): return webView.load(request)
        // A reload would go without the node's name.
        case .again:
            if let url = webView.backForwardList.currentItem?.url, Self.withoutFragment(url) == pinnedTap?.page {
                return loadPage(url, in: webView)
            }
            return webView.reload()
        case .empty(let page): return webView.loadSimulatedRequest(URLRequest(url: page), response: Self.emptyPage(at: page), responseData: Self.emptyPageData)
        }
    }

    /// A load of `url`: the tapped page's names its node and skips the cache (`pinnedTap`).
    private func request(for url: URL) -> URLRequest {
        guard let tap = pinnedTap, Self.withoutFragment(url) == tap.page else { return URLRequest(url: url) }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        request.setValue(tap.node, forHTTPHeaderField: Self.nodeHeader)
        return request
    }

    private func loadPage(_ url: URL, in webView: WKWebView) -> WKNavigation? {
        let request = request(for: url)
        let navigation = webView.load(request)
        // Only a live load ends the tap: a copy's leaves the live app to name the node.
        if copyMade == nil, request.value(forHTTPHeaderField: Self.nodeHeader) != nil { tapNavigation = navigation }
        return navigation
    }

    static func withoutFragment(_ url: URL) -> URL {
        var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        components?.fragment = nil
        return components?.url ?? url
    }

    /// Whether a navigation's callback is about the page now loading: not one that
    /// Ovenlight's own later load superseded, whose callbacks can come after that load
    /// began and would otherwise pass for it.
    private func isCurrent(_ navigation: WKNavigation?) -> Bool {
        guard let navigation else { return true }
        underWay.removeAll { $0 === navigation }
        outwaited.removeAll { $0 === navigation }
        guard let index = superseded.firstIndex(where: { $0 === navigation }) else { return true }
        superseded.remove(at: index)
        return false
    }

    /// Whether two addresses name one document: only their fragments may differ.
    static func sameDocument(_ a: URL, _ b: URL) -> Bool {
        var a = URLComponents(url: a, resolvingAgainstBaseURL: false), b = URLComponents(url: b, resolvingAgainstBaseURL: false)
        a?.fragment = nil
        b?.fragment = nil
        return a?.url != nil && a?.url == b?.url
    }

    // MARK: Keep Warm

    private var nodeIsConnectingOrFailed: Bool {
        guard let node else { return false }
        if case .failed = node.state { return true }
        return node.state.isBusy
    }

    /// Shows the app's Keep Warm copy in place of the live page, when it has one, and reports
    /// whether it does. A copy already open whose page is gone shows again where the person
    /// was in it. A copy that opens looks for its computer (see `retryQuietly`), unless told
    /// not to, which the caller starts. One that opens doesn't clear the page once
    /// `stillWanted` says no.
    private func showCopy(lookingForLive: Bool = true, landing: URL? = nil, stillWanted: @escaping () async -> Bool = { true }) async -> Bool {
        // Whether or not there's a copy: a share goes to the live app or nowhere.
        failShare()
        guard let keepWarm, !stopped, !rendererEnds.stopped else { return false }
        if copyMade == nil {
            // One open for every call meanwhile, such as a Reload that cancels the gate
            // opening it: each goes on once the copy shows. A call cancelled meanwhile
            // doesn't close it, since another may be showing it.
            let opening = copyOpening ?? Task { await openCopy(lookingForLive: lookingForLive, landing: landing, stillWanted: stillWanted) }
            copyOpening = opening
            return await opening.value
        }
        advance(.showCopy)
        if !hasLoadedOnce { load(inCopy: [landing ?? firstPage, webView?.backForwardList.currentItem?.url, returnTo], from: keepWarm) }
        return true
    }

    private func openCopy(lookingForLive: Bool, landing: URL?, stillWanted: () async -> Bool) async -> Bool {
        defer { copyOpening = nil }
        guard let keepWarm else { return false }
        let hasCopy = await keepWarm.hasCopy
        if !missCounted, let miss = keepWarm.miss() {
            missCounted = true
            CopyMisses().note(miss, for: app.host)
        }
        // An app with no copy goes on to Can't Reach at once, with no rules to compile.
        guard hasCopy else { return false }
        // Without its rules no copy shows: the page could reach past it.
        guard let rules = await CopyContentRules.list(for: app.host), let leaving = await CopyContentRules.leaving.value,
              let dropped = await CopyContentRules.dropped.value, !stopped,
              let made = await keepWarm.open(appName: app.name, refused: { [weak self] in Task { @MainActor in await self?.refused() } })
        else { return false }
        // The page on screen gives way to an empty one before the address goes to the copy,
        // so it never runs there (see `clearPage`). Until then it's live, and what it does goes
        // to its computer. One that doesn't give way, as when a navigation of its own takes
        // the empty page's place, stays live, and the copy doesn't open this time.
        guard await stillWanted(), !stopped else {
            keepWarm.close()
            return false
        }
        let current = webView?.backForwardList.currentItem?.url
        crossing = true
        // A cover answer from before this point is older than the crossing, and can't end it.
        unloads += 1
        guard !stopped, await clearPage(at: current.map { appsOwn($0) ?? app.startURL }), !stopped, !rendererEnds.stopped else {
            crossing = false
            keepWarm.close()
            // A wait to draw the crossing cut short starts again.
            drawAgain()
            return false
        }
        keepWarm.route()
        hasLoadedOnce = false
        noteCrossing()
        webView?.configuration.userContentController.add(rules)
        copyRules = (rules, leaving, dropped)
        Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): showing its copy")
        copyMade = made
        // Only a page at the app's own address: one of its blob documents, say, is gone once
        // the copy replaces it, and would fail to load at every try.
        returnTo = (returnTo ?? current).flatMap(appsOwn)
        copyLanding = nil
        failedLoads = 0
        appDownLoads = 0
        copyLooksForLive = lookingForLive
        spellOutDue = true
        advance(.showCopy)
        // A link the copy opens for, else a notification's page.
        let landing = landing ?? firstPage
        let page = load(inCopy: [landing, returnTo], from: keepWarm)
        // Opened where a link was going, the live app picks up there too.
        if page == landing { returnTo = landing }
        return true
    }

    /// `url`, when it's an address of the app's own. Not a blob of the app's origin, which
    /// names a page's data rather than a page to go back to.
    private func appsOwn(_ url: URL) -> URL? {
        url.scheme?.lowercased() != "blob" && NavigationPolicy.isAppOrigin(url, app.startURL) ? url : nil
    }

    /// Loads the first of `pages` the copy holds, or the start page, and returns it.
    @discardableResult
    private func load(inCopy pages: [URL?], from keepWarm: KeepWarmSession) -> URL {
        let page = pages.compactMap { $0 }.first { keepWarm.holds($0) } ?? app.startURL
        start(.page(page))
        return page
    }

    /// Back to the live app, once the copy's page is gone (see `clearPage`): its
    /// address goes to its computer again. The next load replaces the empty page with the
    /// page the copy replaced, or where the person moved on to in the copy (see
    /// `pageAfterCopy`). Until it has
    /// loaded, the placeholder covers the page. False, the copy still open, when a
    /// navigation of the page's own took the empty page's place.
    private func leaveCopy() async -> Bool {
        liveAgainDue = pageShows
        hasLoadedOnce = false
        unloads += 1
        guard await clearPage(at: webView?.backForwardList.currentItem?.url), copyMade != nil, !stopped else {
            // A clearing that took this one's place keeps the rules on.
            if let copyRules, clearing == nil { webView?.configuration.userContentController.remove(copyRules.leaving) }
            // The copy's page again, unless a page is already on its way.
            if copyMade != nil, !stopped, !hasLoadedOnce, clearing == nil, underWay.isEmpty { _ = await showCopy() }
            return false
        }
        let current = webView?.backForwardList.currentItem?.url
        // A notification's page comes before the one the copy replaced.
        returnTo = Self.pageAfterCopy(replaced: firstPage ?? returnTo, landing: copyLanding, current: current) { keepWarm?.holds($0) == true }
            ?? app.startURL
        firstPage = nil
        looking?.cancel()
        noteCrossing()
        keepWarm?.close()
        if let copyRules {
            webView?.configuration.userContentController.remove(copyRules.page)
            webView?.configuration.userContentController.remove(copyRules.leaving)
        }
        copyRules = nil
        copyMade = nil
        lookingForLive = false
        offerLive(false)
        copyLanding = nil
        spellOutDue = false
        spellOutTask?.cancel()
        spellsOutCopy = false
        return true
    }

    /// The address goes between the copy and the computer, with only the empty page on screen
    /// (see `clearPage`): every entry in the page's history now is from the other side. Until
    /// the crossing's first page commits, swipes are off, and until it loads, the page takes
    /// no touches (see `hasLoadedOnce`). A swipe begun before still steps as the finger lifts,
    /// as can the page's own `history.back()` as it loads. Either step is refused (see
    /// `mayGo`), and that page loads again (see `decidePolicyFor`).
    private func noteCrossing() {
        guard let webView else { return }
        let list = webView.backForwardList
        beforeCrossing = list.backList + list.forwardList + [list.currentItem].compactMap { $0 }
        reloadedAfterStep = false
        webView.allowsBackForwardNavigationGestures = false
    }

    /// Whether Back or Forward may go to `url`. WebKit brings a page back from its back-forward
    /// cache as it was, scripts running: across the copy, a live page would come into the
    /// copy still sure it's live, and a document the copy's page made, or a page a form asked
    /// the copy for, would reach the live app. So no step goes to an entry from before the
    /// last crossing. WebKit asks with the step's entry already current. If that entry's
    /// address isn't the step's, the step can't be named, and it doesn't go either.
    private func mayGo(to url: URL) -> Bool {
        guard !beforeCrossing.isEmpty, let list = webView?.backForwardList else { return true }
        guard let step = list.currentItem, step.url == url else { return false }
        return !beforeCrossing.contains { $0 === step }
    }

    /// Where the live app picks up after its copy: where the person moved on to in the copy,
    /// when the copy held that page, else the page the copy replaced, or the one it opened
    /// on. A page the copy didn't hold, which a link or a GET form asked for, would carry
    /// to the live app something done in the copy.
    nonisolated static func pageAfterCopy(replaced: URL?, landing: URL?, current: URL?, held: (URL) -> Bool) -> URL? {
        if let landing, let current, current != landing, held(current) { return current }
        return replaced ?? landing
    }

    /// Replaces the page on screen with an empty one at `page` before the app's address goes
    /// between the copy and the computer, and returns whether it took the page's place.
    /// WebKit runs a page's scripts until the next page commits, so the page from before
    /// would otherwise run on the other side: the live page under the copy, keeping what the
    /// copy turns down to send once live, after the copy said "Not saved", or the copy's page
    /// under the live app, landing a change the copy turned down, made from what the copy
    /// showed. Until the page is gone, all it sends reaches its own side, what the copy's page
    /// sends as it unloads goes nowhere (see `CopyContentRules.leaving`), and the empty page
    /// sends nothing. A navigation of the page's own can take the empty page's place, on the
    /// page's side. WebKit drops the empty page without a word when the page moves to a
    /// fragment, stops (`window.stop()`) or posts a form in its place, so the wait ends after
    /// `clearingWait` all the same. A page held meanwhile, by an `alert()` or a long task,
    /// lets the empty page finish later (see `didFinish`). With no page there's nothing to
    /// replace. A page stopped by its renderer ends loads nothing, the empty page neither.
    private func clearPage(at page: URL?) async -> Bool {
        guard let webView, let page else { return true }
        endClearing(false)
        if let copyRules { webView.configuration.userContentController.add(copyRules.leaving) }
        guard let navigation = start(.empty(at: page)) else { return false }
        clearing = navigation
        Task { [weak self] in
            guard (try? await Task.sleep(for: Self.clearingWait)) != nil, let self, clearing === navigation else { return }
            Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): its page didn't give way")
            underWay.removeAll { $0 === navigation }
            superseded.append(navigation)
            givenUp = navigation
            endClearing(false)
        }
        return await withCheckedContinuation { cleared = $0 }
    }

    /// The empty page needs no network, and loads well within it.
    static let clearingWait: Duration = .seconds(2)

    /// The response of an empty page at `page`, in place of the page there. It says no-store,
    /// as the copy's pages do: WebKit would otherwise keep it in its back-forward cache, and
    /// Back to it, once live, would bring back a blank page.
    static func emptyPage(at page: URL) -> HTTPURLResponse {
        HTTPURLResponse(url: page, statusCode: 200, httpVersion: "HTTP/1.1",
                        headerFields: ["Content-Type": "text/html", "Cache-Control": "no-store"])!
    }

    /// The empty page takes the phone's appearance, so it is dark in dark mode, not white.
    static let emptyPageData = Data(#"<meta name="color-scheme" content="light dark">"#.utf8)

    /// The empty page loaded, with nothing else on its way, or it didn't (see `clearPage`).
    private func endClearing(_ loaded: Bool) {
        clearing = nil
        cleared?.resume(returning: loaded)
        cleared = nil
    }

    /// Whether a navigation's callback is about the empty page's load, which only ends the
    /// wait for it.
    private func isClearing(_ navigation: WKNavigation?) -> Bool {
        guard let clearing, navigation === clearing else { return false }
        _ = isCurrent(navigation)
        return true
    }

    /// A copy on screen looks for its computer. One that shows because the computer answers
    /// but its pages don't load looks only for a while, as Try Again over it does, since
    /// looking on would only fail the same way (see `pageAppeared`).
    private func watchForLive() {
        guard copyMade != nil, let node else { return }
        gateTask?.cancel()
        let until = copyLooksForLive ? nil : Date.now.addingTimeInterval(KeepWarm.lookAgain)
        gateTask = Task { [weak self] in await self?.retryQuietly(through: node, until: until) }
    }

    /// Whether the person can see the page: in a window, with Ovenlight unlocked and in front
    /// (see `OverlayPresenter.showsPages`).
    private var isOnScreen: Bool { webView?.window != nil && OverlayPresenter.showsPages }

    /// The page came on screen: reopened, unlocked, or with Ovenlight back in front
    /// (`cameToFront`). One that shows its copy looks for its computer, and a live one brings
    /// a new copy when it's due, and checks that its computer is still there. A copy that
    /// doesn't look by itself looks on reopen and unlock, as the error screen it stands in
    /// for tried again, and at Try Again. Its look can't tell a page that won't load from a
    /// live app, and would hand over to it, so back in front it looks only to carry on a Try
    /// Again the app switcher cut short, while Try Again still says it's looking. A copy past
    /// its age at `now` goes with its view, on screen or kept off it, which the pool replaces:
    /// the new one finds no copy, and shows what an app without one shows, at the page a
    /// notification asked for meanwhile (see `KeepWarmSession.goesForAge`). So does a starter
    /// past its expiry, whose copy the new one doesn't open, except on the page on screen as
    /// Ovenlight comes back to the front, which keeps it until it leaves the screen (see
    /// `KeepWarmSession.starterExpired`).
    func pageAppeared(cameToFront: Bool = false, now: Date = .now) {
        if let words = shareFailureOwed, isOnScreen { sayShareFailed(words) }
        if copyMade != nil, keepWarm?.goesForAge(now: now) == true
            || ((!cameToFront || !isOnScreen) && KeepWarmSession.starterExpired(app)) {
            WebViewPool.shared.replace(self)
            if let page = firstPage ?? pinnedTap?.page { WebViewPool.shared.open(app, at: page, node: pinnedTap?.node) }
            return
        }
        guard isOnScreen, !rendererEnds.stopped else { return }
        if endedUnseen {
            endedUnseen = false
            loadAfterEnd()
            // The end stopped a copy's look, which starts again as on any return.
            guard copyMade != nil else { return }
        }
        if copyMade != nil {
            if copyLooksForLive || !cameToFront || lookingForLive { watchForLive() }
        } else if hasLoadedOnce {
            keepWarm?.refreshIfDue()
            // A check that starts looks for the computer itself, and leaves the calls' look to its
            // end: one started now would say Can't reach over a copy the check could still take.
            if !checkStillLive(), calls.missedSince != nil { watchCalls() }
        }
    }

    /// What the node saw of one of the page's own calls to its computer (see
    /// `WebViewPool.called`). Only a live page that loaded and is on screen counts a miss:
    /// before it loads, the gate says Can't Reach, a copy says it can't reach the computer
    /// itself, and the look on return checks a page that was away.
    func called(reached: Bool) {
        if reached { return callsReached() }
        guard hasLoadedOnce, copyMade == nil, gate == .ready, node != nil, !stopped, isOnScreen else { return }
        if calls.missed(at: .now) { watchCalls() }
    }

    /// Try Again from the chrome's label: looks for the computer at once, through a node started
    /// again if it failed or its app's computer hasn't answered it since it started
    /// (`MembershipNode.restartIfUnheard`). The page stays as it is, with whatever the person entered.
    func tryCallsAgain() {
        guard calls.failing, let node else { return }
        if case .failed = node.state { Task { await node.restart() } }
        node.restartIfUnheard(app.host)
        calls.looking = true
        watchCalls()
    }

    /// Looks for the computer every few seconds while the page is on screen, until a look or
    /// a call reaches it. A node that isn't ready gets `nodeTimeout` before its looks count
    /// (see `AppLoadGate.liveLook`), except that Try Again's look takes a look of the node's that
    /// failed since the tap, once it has asked the computer (`nodeAsked`), as its answer. Off
    /// screen it stops, and the page's return looks again.
    private func watchCalls() {
        guard let node else { return }
        callLook?.cancel()
        let tapped = nodeLook
        callLook = Task { [weak self] in
            let start = Date.now
            while true {
                guard let self, calls.missedSince != nil, !stopped, !Task.isCancelled else { return }
                guard isOnScreen else { return pauseCalls() }
                switch node.restarting ? .wait : AppLoadGate.liveLook(node.state, online: NetworkPath.shared.isSatisfied) {
                case .stop:
                    return endCalls()
                case .probe:
                    let reach = nodeMayCarry ? await node.canReach(app) : .unreachable
                    guard !Task.isCancelled, calls.missedSince != nil else { return }
                    // Off screen since the look went out, under the app switcher's cover say,
                    // where its miss would say nothing to anyone.
                    guard isOnScreen else { return pauseCalls() }
                    switch reach {
                    case .reached:
                        return callsReached()
                    case .notInvited:
                        // The owner stopped sharing it: Ovenlight takes the app away, as the load
                        // gate does. One still being claimed stays, its calls failing until the
                        // claim lands.
                        GuestManager.shared.accessEnded(for: [app])
                        guard GuestManager.shared.isClaiming(app) else { return }
                        calls.lookMissed(at: .now)
                    case .unreachable:
                        calls.lookMissed(at: .now)
                    }
                case .wait:
                    if Date.now.timeIntervalSince(start) >= AppLoadGate.nodeTimeout || calls.looking && nodeAsked && nodeLook > tapped {
                        calls.lookMissed(at: .now)
                    }
                }
                guard (try? await Task.sleep(for: .seconds(AppLoadGate.quietRetryInterval))) != nil else { return }
            }
        }
    }

    private func callsReached() {
        let wasFailing = calls.failing
        callLook?.cancel()
        calls.reached(at: .now)
        if wasFailing { wentLive() }
    }

    /// The live app came back: on screen, Live again takes the label's place for three seconds,
    /// as the copy's label or Can't reach goes, and VoiceOver hears the app is live again.
    private func wentLive() {
        backLive += 1
        guard webView?.window != nil, OverlayPresenter.pageWindow != nil else { return }
        liveAgain = true
        UIAccessibility.post(notification: .announcement, argument: ConnectionCopy.liveAgain(app.name))
        liveAgainTask?.cancel()
        liveAgainTask = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(3))) != nil else { return }
            self?.liveAgain = false
        }
    }

    /// The label offers to go live, or stops. Set only on a change, so it's said once.
    private func offerLive(_ offers: Bool) {
        if offers != offersLive { offersLive = offers }
    }

    /// The copy's first page shows: on screen, the handle says the label in full for four seconds.
    private func spellOutCopy() {
        spellOutDue = false
        guard webView?.window != nil, OverlayPresenter.pageWindow != nil else { return }
        spellsOutCopy = true
        spellOutTask?.cancel()
        spellOutTask = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(4))) != nil else { return }
            self?.spellsOutCopy = false
        }
    }

    /// The look stops as the page leaves the screen or Ovenlight goes away (see
    /// `CallWatch.paused`).
    private func pauseCalls() {
        callLook?.cancel()
        calls.paused()
    }

    private func endCalls() {
        callLook?.cancel()
        calls = CallWatch()
    }

    /// A live page back on screen whose computer no longer answers gives way to its copy,
    /// when there is one: the page could only fail to change anything. The page stays on
    /// screen meanwhile, so the node gets 30 seconds to connect, or the phone to come online.
    /// A computer its network lists offline (`isListedOffline`) or that missed a moment ago
    /// (`missedLately`) gets one probe, and one nothing is known of gets 5 seconds of probes,
    /// from a second in, as Ovenlight checks that the node outlived the time away (see
    /// `NodeManager.didBecomeActive`). A page carrying a share gets the gate's 10 seconds
    /// whatever is known, since the copy would drop the share for good (`dropShare`). A page
    /// the person has touched since it came back, or whose text they typed is still in it
    /// (`typedScript`), stays: they're using it.
    /// Each probe that misses counts as a call that missed (`probeMissed`), so the page says it
    /// can't reach the computer as its calls would, and a page that stays goes on looking as
    /// `watchCalls` does. A page that can still take its copy (it has one, and no touch or held
    /// form since it came back) says nothing before it: its miss counts only once the copy is
    /// turned down, from that probe's own question. A node retrying past its first look has asked
    /// the computer itself, as two probes would: once a look of its fails while the check watches,
    /// the phone online at every step, that decides as the probes do, and otherwise the 30 seconds
    /// do (the gate's 10 at least for a page carrying a share). A probe that reaches the computer
    /// clears the label, with Live again, and a call or a look that reached it since the return
    /// keeps the page live.
    /// The check ends as the page leaves the screen, under the lock screen and the app
    /// switcher too, where its copy would replace a page the person hasn't seen. The page's
    /// next return checks anew. Returns whether it started.
    private func checkStillLive() -> Bool {
        guard let node, gate == .ready, copyMade == nil else { return false }
        liveCheck?.cancel()
        let cameBack = Date.now
        liveCheck = Task { [weak self] in
            let start = ContinuousClock.now
            var probingSince: ContinuousClock.Instant?
            var knownAway = false
            // A miss that counts once the copy is turned down: none shows as a copy takes over.
            var heldMiss: Date?
            // The node's look as the check first waited, and the phone online at every step since.
            var firstLook: Int?
            var online = true
            checking: while true {
                guard (try? await Task.sleep(for: .seconds(1))) != nil, let self, copyMade == nil, gate == .ready, !stopped else { return }
                guard isOnScreen else { return pauseCalls() }
                switch AppLoadGate.liveLook(node.state, online: NetworkPath.shared.isSatisfied) {
                case .stop:
                    // As `watchCalls` stops: the node's own screen says what's wrong.
                    return endCalls()
                case .probe:
                    let since = probingSince ?? .now
                    // Read before the probe, whose own miss would count.
                    if probingSince == nil { knownAway = node.missedLately(app.host) || node.isListedOffline(app.host) }
                    probingSince = since
                    let asked = Date.now
                    let reach = await node.canReach(app)
                    // The page may have left the screen while the probe was out, where its miss
                    // would say nothing to anyone.
                    guard !Task.isCancelled, copyMade == nil, gate == .ready, !stopped else { return }
                    guard isOnScreen else { return pauseCalls() }
                    // A call or Try Again's look reached the computer while the probe was out:
                    // it isn't gone.
                    if let reachedAt = calls.reachedAt, reachedAt > asked { return }
                    switch reach {
                    case .reached: return callsReached()
                    // The share ended: the node's own look takes the app away.
                    case .notInvited: return endCalls()
                    case .unreachable:
                        let hasCopy = await keepWarm?.hasCopy == true
                        guard !Task.isCancelled, copyMade == nil, gate == .ready, !stopped else { return }
                        guard isOnScreen else { return pauseCalls() }
                        if hasCopy, !keptSubmit, lastTouch < cameBack {
                            heldMiss = heldMiss ?? asked
                        } else {
                            probeMissed(asked: heldMiss ?? asked)
                            heldMiss = nil
                        }
                    }
                    // A share on its way waits as long as the gate would for it.
                    let carriesShare = pendingShare != nil
                    let limit = carriesShare ? AppLoadGate.reachTimeout : AppLoadGate.liveReachTimeout
                    if (knownAway && !carriesShare) || ContinuousClock.now - since >= .seconds(limit) { break checking }
                case .wait:
                    probingSince = nil
                    online = online && NetworkPath.shared.isSatisfied
                    let look = nodeLook, first = firstLook ?? look
                    firstLook = first
                    let waited = ContinuousClock.now - start
                    if waited >= .seconds(AppLoadGate.nodeTimeout)
                        || online && look > first && nodeAsked && (pendingShare == nil || waited >= .seconds(AppLoadGate.reachTimeout)) {
                        // A call or Try Again's look reached the computer since the return: it isn't gone.
                        if let reachedAt = calls.reachedAt, reachedAt > cameBack { return }
                        // Said at once, as at 30 seconds: the node's two failed looks are the second
                        // miss a probe's would wait `CallWatch.confirm` for.
                        heldMiss = min(cameBack, .now - CallWatch.confirm)
                        break checking
                    }
                }
            }
            // Asked again as the copy would clear the page, since getting it ready takes a while.
            let untouched: () async -> Bool = { [weak self] in
                guard let self, !keptSubmit else { return false }
                return await !personIsUsing(since: cameBack)
            }
            guard let self, copyMade == nil, gate == .ready, !stopped, !Task.isCancelled else { return }
            guard isOnScreen else { return pauseCalls() }
            if await keepWarm?.hasCopy == true, copyMade == nil, gate == .ready, !stopped, await untouched(), !Task.isCancelled, isOnScreen,
               await showCopy(stillWanted: untouched) {
                // The copy's label says it now.
                endCalls()
                return watchForLive()
            }
            // The page stays live: its looks go on while it's on screen, as after a call that missed.
            if let heldMiss, !Task.isCancelled, isOnScreen, !(calls.reachedAt.map { $0 > cameBack } ?? false) { probeMissed(asked: heldMiss) }
            if calls.missedSince != nil { watchCalls() }
        }
        return true
    }

    /// A probe of the return's check that missed, asked at `asked`, as a call that missed then:
    /// the label comes once nothing has reached the computer for `CallWatch.confirm`, as a
    /// silent computer's probe takes longer than that to miss. One that missed sooner waits
    /// for the next. Only with a node that has asked the computer (`nodeAsked`): an offline phone
    /// is the phone's to say, not the computer's. While Try Again looks, its own look's answer
    /// says it.
    private func probeMissed(asked: Date) {
        guard nodeAsked else { return }
        _ = calls.missed(at: asked)
        if !calls.looking { calls.lookMissed(at: .now) }
    }

    /// Whether the node has asked the computer, which the phone being offline or the node being
    /// down can't: ready, or retrying past its first look (up, with no computer answering it, and
    /// not a first handshake lost), with the phone online.
    private var nodeAsked: Bool {
        guard NetworkPath.shared.isSatisfied, let state = node?.state else { return false }
        switch state {
        case .ready: return true
        case .retrying(let attempt): return attempt >= 2
        default: return false
        }
    }

    /// The node's look that failed last as it comes up (`NodeState.retrying`), or 0.
    private var nodeLook: Int {
        if case .retrying(let attempt) = node?.state { return attempt }
        return 0
    }

    /// A change the copy turned down. Only one the person made says "Not saved": within a
    /// few seconds of their touch on the page, or of a key they pressed or an edit they made in
    /// one of its fields, or while text they typed is still in it. The page's own requests pass
    /// without a word, such as a read an app sends as a POST.
    private func refused() async {
        guard await personIsUsing(since: Date.now - Self.touchHolds, keys: true) else { return }
        refusedWrites += 1
    }

    /// How long after a touch on the page the person still counts as using it.
    static let touchHolds: TimeInterval = 10

    /// Whether the person is using the page, which neither switch between live and copy takes
    /// from them: touching it at `since` or later, or with text they typed still in it, or with
    /// `keys`, having pressed a key or edited in it within `touchHolds` (see `typedScript`).
    /// The touch is read again last, so one that comes while the page answers counts.
    private func personIsUsing(since: Date, keys: Bool = false) async -> Bool {
        if lastTouch >= since { return true }
        let typed = await Self.hasTyped(in: webView, keys: keys ? Self.touchHolds : 0)
        return typed || lastTouch >= since
    }

    /// Whether text the person typed is still in the page, or with `keys`, whether they pressed
    /// a key or edited in it in the last `keys` seconds (see `typedScript`). A page that doesn't
    /// answer within 2 seconds, held by a long task or a dialog, counts as not typed in.
    static func hasTyped(in webView: WKWebView?, keys: TimeInterval = 0) async -> Bool {
        guard let webView else { return false }
        let first = FirstResult<Bool>()
        Task {
            let typed = try? await webView.callAsyncJavaScript(typedScript, arguments: ["keys": keys * 1000], contentWorld: .defaultClient)
            first.offer(typed as? Bool ?? false)
        }
        let timer = Task {
            try? await Task.sleep(for: .seconds(2))
            first.offer(false)
        }
        defer { timer.cancel() }
        return await first.value
    }

    /// Notes the person's own edits, in Ovenlight's content world in every frame, for
    /// `typedScript`: a trusted `beforeinput`, `input` or `paste` aimed at a field that takes
    /// text marks the page edited, and that or a trusted key down in such a field is the
    /// latest key. A page can't forge a trusted event, and setting a field's value or focus
    /// sends none, so a page that fills its own fields marks nothing. Only a page's own
    /// `execCommand` counts as an edit, which can only keep its own copy. Both marks are on
    /// the main frame's window, which a frame from elsewhere can't reach, and end with its
    /// document. Nothing goes to Ovenlight: it reads them when it asks. `document.open()`
    /// erases these listeners. Writing a new `<html>` runs this script again, but building
    /// the page with DOM calls doesn't, and WebKit is ending the second run. The observer
    /// puts them back.
    nonisolated static let editWatch = """
        (() => {
            const takesText = f => !!f && (f.isContentEditable || f.tagName === 'TEXTAREA' ||
                f.tagName === 'INPUT' && !\(takesNoText).includes(f.type));
            const note = edit => e => {
                if (!e.isTrusted || !takesText(e.composedPath()[0])) return;
                try {
                    top.ovenlightKeyAt = Date.now();
                    if (edit) top.ovenlightEdited = true;
                } catch {}
            };
            const edited = note(true), keyed = note(false);
            const listen = () => {
                for (const type of ['beforeinput', 'input', 'paste']) addEventListener(type, edited, true);
                addEventListener('keydown', keyed, true);
            };
            listen();
            new MutationObserver(listen).observe(document, { childList: true });
        })();
        """

    /// Whether the person's typing is at stake in the page (see `editWatch`): they edited it
    /// since it loaded and a field that takes text still holds text, or their latest key came
    /// within `keys` milliseconds. Text is a character besides spaces, or a number field's
    /// partial entry, such as "-", in the page, its open shadow roots and its own frames,
    /// hidden fields included. Fields a picker fills (`pickedTypes`) never count, nor readonly
    /// or disabled ones. A focused frame it can't read may hold text too.
    nonisolated static let typedScript = """
        let e = document.activeElement;
        while (e?.shadowRoot?.activeElement || e?.tagName === 'IFRAME') {
            if (e.tagName !== 'IFRAME') { e = e.shadowRoot.activeElement; continue; }
            let inner = null;
            try { inner = e.contentDocument?.activeElement; } catch {}
            if (!inner) return true;
            e = inner;
        }
        if (Date.now() - (window.ovenlightKeyAt ?? -Infinity) < keys) return true;
        if (!window.ovenlightEdited) return false;
        const text = f => f.tagName === 'INPUT' || f.tagName === 'TEXTAREA'
            ? f.value.trim() !== '' || !!f.validity?.badInput
            : (f.textContent ?? '').trim() !== '';
        const field = f => !f.readOnly && !f.disabled && (f.tagName === 'TEXTAREA' ||
            f.tagName === 'INPUT' && !\(takesNoText).includes(f.type) && !\(pickedTypes).includes(f.type) ||
            f.tagName !== 'INPUT' && f.isContentEditable && !f.parentElement?.isContentEditable);
        const inside = f => { try { return f.contentDocument; } catch { return null; } };
        const holds = root => [...root.querySelectorAll('*')].some(f => field(f) && text(f) ||
            !!f.shadowRoot && holds(f.shadowRoot) || f.tagName === 'IFRAME' && !!inside(f) && holds(inside(f)));
        return holds(document);
        """

    /// Input types that take no text.
    nonisolated private static let takesNoText = "['button', 'checkbox', 'color', 'file', 'hidden', 'image', 'radio', 'range', 'reset', 'submit']"
    /// Date and time types, which a picker fills and a page often sets to today.
    nonisolated private static let pickedTypes = "['date', 'time', 'datetime-local', 'month', 'week']"

    /// Try Again or Reload over a copy: looks for the computer at once and for a while, as the
    /// copy's label says, and goes live once it answers. If it doesn't, the copy stays as it
    /// was, with no alert, since the copy already says the computer can't be reached. A node
    /// that failed starts again from here, since the copy hides the node's own Try Again.
    private func lookAgain() {
        guard let node else { return }
        if case .failed = node.state { Task { await node.restart() } }
        lookingForLive = true
        watchForLive()
        looking?.cancel()
        looking = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(KeepWarm.lookAgain))) != nil else { return }
            self?.lookingForLive = false
        }
    }

    /// The app's own certificate as usual, and while the page shows its copy, also the
    /// copy server's for the app's own host (see `KeepWarmTrust`).
    func webView(_ webView: WKWebView, didReceive challenge: URLAuthenticationChallenge,
                 completionHandler: @escaping @MainActor (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if let credential = keepWarm?.credential(for: challenge) {
            completionHandler(.useCredential, credential)
        } else {
            completionHandler(.performDefaultHandling, nil)
        }
    }

    /// Checked before every probe and load: the node the app's route names now is the one
    /// this view's data store was attached to (see `Routing.mayLoad`). If not, the pool
    /// drops this view and the app's screen makes a new one through the right node.
    private func routeIsCurrent() -> Bool {
        if Routing.mayLoad(built: node, current: NodeManager.shared.node(for: app)) { return true }
        Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): route changed, making a new view")
        WebViewPool.shared.replace(self)
        return false
    }

    /// The owner's node carries only names on the owner's known tailnet (see
    /// `Routing.isOnOwnersTailnet`); guest nodes carry their own apps.
    private var nodeMayCarry: Bool {
        let owner = NodeManager.shared.owner
        return node !== owner || Routing.isOnOwnersTailnet(host: app.startURL.host ?? "", ownerSuffix: owner.magicDNSSuffixSeen)
    }

    // MARK: Navigation

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        // One with no address would skip every check below.
        guard let url = action.request.url else { return decisionHandler(.cancel) }
        let isMainFrame = action.targetFrame?.isMainFrame ?? true
        if isMainFrame, action.navigationType == .backForward, !mayGo(to: url) {
            Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): refused Back or Forward across its copy")
            // The page stays, but WebKit stopped its loads before it asked, as Stop does: a
            // request it had out fails, and a crossing's first page that hasn't loaded yet
            // loads again (see `noteCrossing`). Once a crossing: a page that steps at every
            // load would loop. When the step stops a clearing, leaving loads the copy's page
            // again (see `leaveCopy`).
            decisionHandler(.cancel)
            guard !hasLoadedOnce, !reloadedAfterStep, clearing == nil else { return }
            reloadedAfterStep = true
            if copyMade != nil, let keepWarm { load(inCopy: [returnTo], from: keepWarm) } else { load() }
            return
        }
        // Reload, and Try Again over a page, would send a form's POST again without asking:
        // the page loads again at its address instead, as in Android's WebView.
        if isMainFrame, action.navigationType == .formResubmitted {
            decisionHandler(.cancel)
            start(.page(url), own: false)
            return
        }
        let decision = NavigationPolicy.decide(url: url, appURL: app.startURL, isMainFrame: isMainFrame, tapped: Self.isTap(action),
                                                  inStarter: showsStarter, controlHosts: NodeManager.shared.controlHosts,
                                                  download: action.shouldPerformDownload)
        // A notification's page, as its live load starts, counts as the person's own.
        let notified = isMainFrame && opening != nil && url == opening
        if isMainFrame { opening = nil }
        // The page's own loads, taps included: a script's click counts as one, and the person
        // never comes near the cap. Not a download or Back. Refused, the page stays as it is,
        // as in Chrome.
        if isMainFrame, decision == .allow, !action.shouldPerformDownload,
           action.navigationType != .backForward, !navigations.next() {
            if navigations.count == PageNavigations.limit + 1 {
                Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): over \(PageNavigations.limit) navigations in \(PageNavigations.window), refusing them")
            }
            return decisionHandler(.cancel)
        }
        if isMainFrame {
            tapped = Self.isTap(action, submit: true) || notified
            submitted = tapped && action.navigationType == .formSubmitted
        }
        switch decision {
        case .allow where action.shouldPerformDownload:
            // `<a download>`, of the app's own pages or of a blob or data URL. Answered at once:
            // the page's next navigation (a `#fragment` change too) takes the question back, and
            // the download with it. While one agreed to hasn't become a download yet, the page
            // may be starting several at once, and WebKit keeps only the last: only the newest is
            // answered, once the script that started it has run (a round trip to the page's
            // process). Waiting any longer lost the downloads of pages that change their
            // fragment soon after.
            // A frame whose origin can't be read is no site's (about:blank), which starts nothing.
            let source = (action.sourceFrame as WKFrameInfo?).map { $0.securityOrigin.url ?? URL(string: "about:blank")! }
            let tap = Self.isTap(action)
            guard agreed.count > 0 else { return decisionHandler(mayDownload(url, from: source, tapped: tap) ? .download : .cancel) }
            newestDownload?(false)
            newestDownload = DialogAnswer(fallback: false) { [weak self] go in
                decisionHandler(go && self?.mayDownload(url, from: source, tapped: tap) == true ? .download : .cancel)
            }
            guard !waitingForPage else { return }
            waitingForPage = true
            webView.evaluateJavaScript("0", in: nil, in: .defaultClient) { [weak self] _ in
                guard let self else { return }
                waitingForPage = false
                let newest = newestDownload
                newestDownload = nil
                newest?(true)
            }
        case .allow:
            // Only a load that goes ahead in this view: one refused, or a new window's, leaves
            // the load under way to its answer.
            if action.targetFrame?.isMainFrame == true {
                loadNamedNode = action.request.value(forHTTPHeaderField: Self.nodeHeader) != nil
            }
            decisionHandler(.allow)
        case .openExternally(let external):
            decisionHandler(.cancel)
            openExternally(external, tapped: Self.isTap(action, submit: true))
        case .refuse:
            Self.log.info("\(self.app.host, privacy: .private(mask: .hash)): refused a \(url.scheme ?? "schemeless", privacy: .public) link")
            decisionHandler(.cancel)
        }
    }

    /// A link activated in the app's main frame, or with `submit`, a form submitted there, which
    /// counts as the person's own as a tap does (a script's `submit()` too; a resubmission is
    /// never theirs: it's turned into a load of the page, see `decidePolicyFor`). WebKit has no
    /// public "user gesture" flag, and a script's `a.click()` counts too, so another app still
    /// opens only after `openExternally` asks (or iOS does).
    private static func isTap(_ action: WKNavigationAction, submit: Bool = false) -> Bool {
        // sourceFrame is declared nonnull but can be nil for navigations the app started.
        (action.navigationType == .linkActivated || submit && action.navigationType == .formSubmitted)
            && (action.sourceFrame as WKFrameInfo?)?.isMainFrame == true
    }

    /// A shared app answering 403 may have been unshared: ask its connector once. An
    /// attachment, or a file WebKit can't show, downloads instead. A frame's response loads
    /// as sent: only the page itself downloads, so a frame (the app's own, or another
    /// site's) raises no sheet.
    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                 decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void) {
        guard response.isForMainFrame else { return decisionHandler(.allow) }
        let http = response.response as? HTTPURLResponse
        // The tapped page's node is another: the host's node changed, and its start page opens once
        // the old node's data is gone. Its reload too, which WebKit sends with the tap's header.
        if loadNamedNode, http?.statusCode == 409,
           ConnectorError(header: http?.value(forHTTPHeaderField: ConnectorError.header), body: Data()) == .otherNode {
            decisionHandler(.cancel)
            pinnedTap = nil
            tapNavigation = nil
            firstPage = nil
            let app = app
            Task { await otherNode(app) }
            return
        }
        let down = AppLoadGate.appIsDown(status: http?.statusCode, header: http?.value(forHTTPHeaderField: ConnectorError.header))
        // The app answered a share, in words of its own whatever they are. Its connector saying
        // it's down is no answer, and can come after the app read the share: the share goes no
        // further, and a page already loaded stays. Only a share whose own load started: one
        // still waiting leaves the page's own navigation its answer.
        let answersShare = shareStarted && pendingShare != nil
        let shareFound = down && answersShare
        if down { failShare() } else if shareStarted { pendingShare = nil }
        if down, !hasLoadedOnce || shareFound {
            cancelledAppDown = true
            decisionHandler(.cancel)
            if !hasLoadedOnce { appIsDown() }
            return
        }
        // As the first page, a share answered with no content leaves nothing on screen: the
        // app has it, and its start page comes instead of WebKit's interrupted load. Only the
        // share's own answer: a start page answering 204 would load itself again without end.
        if answersShare, !hasLoadedOnce, let status = http?.statusCode, [204, 205].contains(status) {
            decisionHandler(.cancel)
            start(.page(app.startURL))
            return
        }
        if app.isShared, http?.statusCode == 403 {
            let app = app
            Task { await GuestManager.shared.verifyAccess(to: app) }
        }
        switch DownloadPolicy.action(status: http?.statusCode, disposition: http?.value(forHTTPHeaderField: "Content-Disposition"),
                                     canShow: response.canShowMIMEType) {
        case .show:
            decisionHandler(.allow)
        case .download:
            guard let url = response.response.url else { return decisionHandler(.cancel) }
            decisionHandler(mayDownload(url, from: nil, tapped: tapped) ? .download : .cancel)
        }
    }

    /// The first page's app is down on its computer: the placeholder stays while it's tried
    /// again a few times, then the app's error screen says so.
    private func appIsDown() {
        guard appDownLoads < AppLoadGate.appDownRetries.count else {
            appDownLoads = 0
            // The copy, when there is one, which doesn't look for the computer by itself: the
            // computer answers, and its app is what's down.
            Task { [weak self] in
                guard let self else { return }
                if await showCopy(lookingForLive: false) == false {
                    fail(ConnectionCopy.notResponding(app.name, sharedBy: app.sharedBy), "app not responding (502 unavailable)")
                }
            }
            return
        }
        let delay = AppLoadGate.appDownRetries[appDownLoads]
        appDownLoads += 1
        Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): the app is down, trying again in \(delay) s")
        gateTask?.cancel()
        appDownWaiting = true
        gateTask = Task { [weak self] in
            // Where the load was going: the page a copy gave way to keeps its place.
            guard (try? await Task.sleep(for: .seconds(delay))) != nil, let self else { return }
            load()
        }
    }

    /// A redirect is the app's answer to a share (303, as `share_target` apps are asked to), once
    /// the share went. Before then it's the page's own.
    func webView(_ webView: WKWebView, didReceiveServerRedirectForProvisionalNavigation navigation: WKNavigation!) {
        if shareStarted { pendingShare = nil }
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        keptSubmit = false
        // The page that was sent from is gone: a failure from here on is the new page's.
        submitted = false
        if let tapNavigation, tapNavigation === navigation {
            pinnedTap = nil
            self.tapNavigation = nil
        }
        // A load that replaced the entry at its own address is on this side now, and the
        // crossing's first page, if one was on its way, has come (see `noteCrossing`).
        beforeCrossing.removeAll { $0 === webView.backForwardList.currentItem }
        if let sharing, sharing === navigation {
            sharedItem = webView.backForwardList.currentItem
            self.sharing = nil
        }
        webView.allowsBackForwardNavigationGestures = true
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if isClearing(navigation) { return endClearing(underWay.isEmpty) }
        // A late empty page is one whose finish comes after the wait gave up: the page from
        // before is gone, and no load of Ovenlight's own is on its way to replace the empty
        // one. The page loads again: the copy's, or the gate's, which opens the copy or the
        // live app. The empty page itself never counts as loaded.
        if let navigation, navigation === givenUp, !stopped {
            givenUp = nil
            hasLoadedOnce = false
            unloads += 1
            Task { [weak self] in
                // After the opening that gave up on it, if it hasn't finished (see `restart`).
                // No Try Again: the stopped dialogs and the renderer ends counted stay.
                _ = await self?.copyOpening?.value
                guard let self, !stopped else { return }
                if copyMade != nil { _ = await showCopy() } else { restart() }
            }
        }
        guard isCurrent(navigation) else { return }
        loadError = nil
        failedLoads = 0
        appDownLoads = 0
        if copyMade == nil {
            firstPage = nil
            if returnTo != nil, liveAgainDue { wentLive() }
            returnTo = nil
            if let page = fragmentAfterLoad {
                fragmentAfterLoad = nil
                start(.page(page), own: false)
            }
            keepWarm?.refreshIfDue()
        } else {
            if copyLanding == nil { copyLanding = webView.url }
            if spellOutDue { spellOutCopy() }
        }
        let unloads = unloads
        Self.readCover(of: webView) { [weak self] cover in
            guard let self, self.unloads == unloads else { return }
            fitsCover = cover
            hasLoadedOnce = true
        }
        awaitDrawing(in: webView)
    }

    /// How long past its load a page may take to draw before it shows as it is, counted in the
    /// page's own process (`drawingScript`), which a busy one runs hundreds of milliseconds
    /// after WebKit reports the load, with nothing drawn yet.
    static let drawingWait: TimeInterval = 0.5
    /// How long past its load a page whose process hasn't answered at all shows as it is.
    static let unanswered: TimeInterval = 2
    /// When what the page paints is read again, for a page whose look comes in after it drew.
    static let paintedAgain: Duration = .seconds(1)

    /// The page shows once it has drawn: it has content (`drawingScript`), two of its frames
    /// have gone by since, and then one of the screen's, since the script's answer and WebKit's
    /// frame reach Ovenlight apart. So the placeholder never fades onto WebKit's blank document,
    /// or onto a page whose script hasn't put its screen up yet. One that takes longer than
    /// `drawingWait` shows as it is. One out of its window, where no frame comes, waits until it
    /// is in one (`appeared`). One whose process doesn't answer shows after `unanswered`.
    private func awaitDrawing(in webView: WKWebView) {
        // A page that follows a page on screen shows as it is: only its colors are new.
        if drawn { return readColorsAgain() }
        self.drawing += 1
        let unloads = unloads, drawing = drawing, asked = Self.scheme(of: webView)
        // The background this app's page painted the last time it showed in this appearance,
        // which the placeholder over it is in.
        let background: Any = StatusBarTint.background(for: app, in: asked)?.rgb ?? NSNull()
        Task { [weak self, weak webView] in
            // A script the next document cut short is no answer: that document's own wait shows
            // the page, or the backstop below does.
            guard let painted = try? await webView?.callAsyncJavaScript(Self.drawingScript, arguments: ["wait": Self.drawingWait * 1000, "background": background],
                                                                        contentWorld: .defaultClient)
            else { return }
            await NextFrame.wait()
            self?.drew(drawing, after: unloads, painted: painted, asked: asked)
        }
        Task { [weak self] in
            // Counted from the load, but not before it is marked loaded (`readCover`).
            repeat { try? await Task.sleep(for: .seconds(Self.unanswered)) }
            while self?.hasLoadedOnce == false && self?.unloads == unloads
            self?.drew(drawing, after: unloads, painted: nil, asked: asked)
        }
    }

    /// The page that loaded after `unloads`, in the last wait to start (`drawing`), has drawn,
    /// painting `painted` (`paintedScript`) as it was asked in `asked`, or nil where no answer
    /// came (`unanswered`). The band and the side take its colors as it shows, and again a second
    /// later. Those two readings are what its next launch starts in: later ones, of the pages it
    /// goes on to or as its colors change, are not.
    private func drew(_ drawing: Int, after unloads: Int, painted: Any?, asked: ColorScheme) {
        // Out of its window WebKit hasn't drawn it, whatever the script says.
        guard self.drawing == drawing, self.unloads == unloads, !drawn, webView?.window != nil else { return }
        if let webView, webView.underPageBackgroundColor != underPageColor { underPageColor = webView.underPageBackgroundColor }
        if painted != nil { took(painted, asked: asked) }
        drawn = true
        if painted == nil { readColors(remembering: true) }
        readColors(after: Self.paintedAgain, remembering: true)
    }

    /// The page's appearance, which its colors are remembered under.
    private static func scheme(of webView: WKWebView?) -> ColorScheme {
        webView?.traitCollection.userInterfaceStyle == .dark ? .dark : .light
    }

    /// Takes what the page paints (`paintedScript`). A reading asked for in `asked` is remembered
    /// for the next launch in that appearance, unless the page's appearance changed before it
    /// answered, as iOS changes it for its snapshots as the app goes to the background.
    private func took(_ painted: Any?, asked: ColorScheme?) {
        guard !stopped else { return }
        let colors = ((painted as? [Any]) ?? []).enumerated().map { checked($0.element, top: $0.offset == 0) }
        let top = colors.first.flatMap { $0 as? String == "plain" ? UIColor.systemBackground.resolvedColor(with: webView?.traitCollection ?? .current) : Self.color($0) }
        let middle = colors.dropFirst().first.flatMap(Self.color)
        if top != paintedColor { paintedColor = top }
        paintedBackground = middle
        guard let asked, asked == Self.scheme(of: webView), colors.count == 2 else { return }
        StatusBarTint.remember(header: themeColor ?? startColor(colors[0]), background: startColor(colors[1]), for: app, in: asked)
    }

    /// A claim that the canvas shows at a point (`paintingScript`), checked against the text on it
    /// and the canvas's color as it is about to be taken: where at least half of that text, by
    /// length, barely shows on it (a contrast under 3), something unseen is behind it, a
    /// background drawn where the walk can't see. A pale caption or two among the rest isn't. The
    /// claim is then false, as for what isn't one color: `"unknown"` in the middle, and at the top
    /// the band rule's end for what it passed, plain on a page that declares no color scheme.
    private func checked(_ painted: Any, top: Bool) -> Any {
        guard let claim = painted as? [String: Any] else { return painted }
        let text = (claim["text"] as? [[Any]] ?? []).compactMap { run -> (color: UIColor, length: Double)? in
            guard run.count == 2, let color = Self.color(run[0]), let length = run[1] as? NSNumber else { return nil }
            return (color, length.doubleValue)
        }
        guard let canvas = underPageColor else { return NSNull() }
        let pale = text.filter { Self.contrast($0.color, canvas) < 3 }.reduce(0) { $0 + $1.length }
        guard !text.isEmpty, pale * 2 >= text.reduce(0, { $0 + $1.length }) else { return NSNull() }
        guard top else { return "unknown" }
        return claim["plain"] as? Bool == true ? "plain" : NSNull()
    }

    /// The contrast ratio of two colors, as WCAG has it: 1 to 21.
    static func contrast(_ a: UIColor, _ b: UIColor) -> CGFloat {
        func luminance(_ color: UIColor) -> CGFloat {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
            color.getRed(&r, green: &g, blue: &b, alpha: &a)
            func linear(_ c: CGFloat) -> CGFloat { c <= 0.04045 ? c / 12.92 : pow((min(max(c, 0), 1) + 0.055) / 1.055, 2.4) }
            return 0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)
        }
        let (x, y) = (luminance(a), luminance(b))
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }

    /// What a later open starts in for what the page paints at a point (`paintingScript`): its
    /// color, or where nothing is painted the canvas's, which WebKit reports as the color under
    /// the page. None where what is painted there isn't one color.
    private func startColor(_ painted: Any) -> UIColor? {
        painted is String ? nil : Self.color(painted) ?? underPageColor
    }

    /// Reads the page's colors now and again `paintedAgain` later, for a page whose look comes
    /// in after it drew, or after a light or dark switch.
    func readColorsAgain() {
        readColors()
        readColors(after: Self.paintedAgain)
    }

    private func readColors(after delay: Duration, remembering: Bool = false) {
        let unloads = unloads, item = webView?.backForwardList.currentItem
        Task { [weak self] in
            try? await Task.sleep(for: delay)
            guard let self, self.unloads == unloads else { return }
            // Remembered only for the page it was asked about, not one the person went on to.
            readColors(remembering: remembering && webView?.backForwardList.currentItem === item)
        }
    }

    /// Reads what the page that has drawn paints at its top, and the color WebKit paints around
    /// it, which WebKit doesn't report as it changes with the appearance. Remembered for the
    /// next launch if `remembering` (`took`).
    private func readColors(remembering: Bool = false) {
        guard drawn, !stopped, let webView else { return }
        if webView.underPageBackgroundColor != underPageColor { underPageColor = webView.underPageBackgroundColor }
        let unloads = unloads, asked = Self.scheme(of: webView)
        webView.evaluateJavaScript("(() => { \(Self.paintedScript) })()", in: nil, in: .defaultClient) { [weak self] result in
            guard let self, self.unloads == unloads, drawn else { return }
            took(try? result.get(), asked: remembering ? asked : nil)
        }
    }

    /// An `[r, g, b]` from `paintedScript`, in sRGB.
    static func color(_ result: Any?) -> UIColor? {
        guard let rgb = result as? [NSNumber], rgb.count == 3 else { return nil }
        return UIColor(red: CGFloat(rgb[0].doubleValue) / 255, green: CGFloat(rgb[1].doubleValue) / 255,
                       blue: CGFloat(rgb[2].doubleValue) / 255, alpha: 1)
    }

    /// What the page paints at its top center and in the middle of the screen. Each is one of
    /// three: the first mostly opaque background color in what is stacked at the point, topmost
    /// first, then the root and the body, whose backgrounds reach the canvas wherever their boxes
    /// end, as `[r, g, b]` in sRGB; `"unknown"` where something on the way paints what isn't one
    /// color (a background image or gradient, a canvas, video, image, SVG, frame or embed); or,
    /// where nothing does, so the canvas shows, `{ text, plain }`: the text on the canvas by color,
    /// each with its length (`onCanvas`), which `took` checks the claim against, and whether the
    /// page declares no color scheme, or null when asked without the text (the drawing wait's
    /// `checked` false). What lets taps through (`pointer-events: none`) isn't in the stack, and
    /// what is mostly see-through as drawn (`faint`) or too small to be the background (`large`:
    /// under half the screen in the middle, under 80 percent of its width at the top, measured
    /// on the replaced element for what is in one) is passed over. A canvas turns any CSS color
    /// into sRGB. `painted` is the script's own.
    ///
    /// The top, under the band, has no `"unknown"`: a linear gradient there counts as its first
    /// color, if mostly opaque, and anything else that isn't one color is passed for the color
    /// behind it. Where none is found after passing some, on a page that declares no color
    /// scheme, it answers `"plain"`: the band takes the launch screen's color, not a canvas that
    /// is white under a dark screen. On one that declares one, null: the canvas.
    static let paintedScript = paintingScript + "return [painted(1, true), painted(innerHeight / 2)];"

    static let paintingScript = """
        const probe = new OffscreenCanvas(1, 1).getContext("2d", { willReadFrequently: true });
        const opaque = fill => {
            probe.clearRect(0, 0, 1, 1);
            probe.fillStyle = "transparent";
            probe.fillStyle = fill;
            probe.fillRect(0, 0, 1, 1);
            const [r, g, b, a] = probe.getImageData(0, 0, 1, 1).data;
            return a >= 128 ? [r, g, b] : null;
        };
        const paints = style => style.backgroundImage !== "none" || opaque(style.backgroundColor);
        // What a node is drawn in: its parent element, or the host of the shadow root it is in.
        const up = node => node.parentElement ?? node.parentNode?.host;
        // Mostly see-through as drawn, its ancestors' opacity with its own, as `opaque` passes a color.
        const faint = element => {
            let opacity = 1;
            for (let at = element; at; at = up(at)) opacity *= parseFloat(getComputedStyle(at).opacity);
            return opacity < 0.5;
        };
        // A linear gradient's first color: after its direction or color space, a color function.
        const firstStop = image => {
            const stop = /^linear-gradient\\((?:(?:to [a-z ]+|-?[\\d.]+(?:deg|rad|grad|turn))?\\s*(?:in [a-z0-9- ]+)?,)?\\s*((?:rgba?|hsla?|hwb|lab|lch|oklab|oklch|color)\\([^()]*\\))/.exec(image.slice(0, 300));
            return stop && opaque(stop[1]);
        };
        // The text on the canvas, as [color, length] for each distinct color: in the first 300 text
        // nodes that show, open shadow roots' included, in at most 5000 nodes, those that nothing
        // under them paints, by their trimmed length, in the color it fills with (WebKit resolves
        // currentcolor to the text's color). Read once, for the answers that return together.
        let read;
        const onCanvas = () => read ??= (() => {
            const bare = new Map(), colors = new Map();
            const unpainted = element => {
                if (!element) return true;
                if (!bare.has(element)) bare.set(element, !paints(getComputedStyle(element)) && unpainted(up(element)));
                return bare.get(element);
            };
            let count = 0, visited = 0;
            const walk = root => {
                // What is in a script, style, noscript or SVG isn't visited.
                const nodes = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT,
                    node => node.matches?.("script, style, noscript, svg") ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT);
                for (let node; count < 300 && visited++ < 5000 && (node = nodes.nextNode());) {
                    if (node.nodeType !== Node.TEXT_NODE) {
                        if (node.shadowRoot) walk(node.shadowRoot);
                        continue;
                    }
                    const element = up(node);
                    const length = node.data.trim().length;
                    if (!length || !element) continue;
                    if (!element.getClientRects().length) continue;
                    const style = getComputedStyle(element);
                    if (style.visibility !== "visible" || faint(element)) continue;
                    count++;
                    if (!unpainted(element)) continue;
                    const color = opaque(style.webkitTextFillColor);
                    if (color) colors.set(color.join(), [color, (colors.get(color.join())?.[1] ?? 0) + length]);
                }
            };
            walk(document.documentElement);
            return [...colors.values()];
        })();
        const declared = () => getComputedStyle(document.documentElement).colorScheme !== "normal" || document.querySelector("meta[name=color-scheme i]");
        // Big enough to be the background, by its box clipped to the viewport: at the top, 80
        // percent of the width; in the middle, half the area. The root and the body always are.
        const large = (element, band) => {
            if (element === document.documentElement || element === document.body) return true;
            const width = innerWidth, height = innerHeight;
            const box = element.getBoundingClientRect();
            const across = Math.min(box.right, width) - Math.max(box.left, 0);
            if (band) return across >= 0.8 * width;
            return across > 0 && across * (Math.min(box.bottom, height) - Math.max(box.top, 0)) >= 0.5 * width * height;
        };
        const painted = (y, band, checked = true) => {
            const stack = new Set([...document.elementsFromPoint(innerWidth / 2, y), document.documentElement, document.body]);
            let passed = false;
            for (const element of stack) {
                if (!element || faint(element)) continue;
                const replaced = element.closest("canvas, video, img, svg, iframe, embed, object");
                if (!large(replaced ?? element, band)) continue;
                const style = getComputedStyle(element);
                if (replaced || style.backgroundImage !== "none") {
                    if (!band) return "unknown";
                    const stop = !replaced && firstStop(style.backgroundImage);
                    if (stop) return stop;
                    passed = true;
                }
                const color = opaque(style.backgroundColor);
                if (color) return color;
            }
            if (passed) return declared() ? null : "plain";
            return checked ? { text: onCanvas(), plain: !declared() } : null;
        };

        """

    /// Waits up to `wait` milliseconds for the page to have content, and to paint `background`
    /// in the middle of the screen where it was given one, then two frames, and answers what it
    /// paints (`paintedScript`). Content is text, or an image, canvas, video, SVG, frame, embed or
    /// form control with a size, any of it visible, in open shadow roots too: a blank document
    /// has none. A document that isn't HTML, such as a PDF, has no wait for content. A background
    /// matches within a few steps of each channel. A middle that paints nothing shows the canvas,
    /// which matches where it is dark and reads as white elsewhere. It is dark where the page's
    /// color scheme (the root's, else its meta's) includes dark and leaves out light or the phone
    /// is dark. A middle that isn't one color matches. In Ovenlight's own script world, as
    /// `coverScript`.
    static let drawingScript = paintingScript + """
        const until = Date.now() + wait;
        const frame = () => new Promise(next => {
            requestAnimationFrame(next);
            setTimeout(next, Math.max(0, until - Date.now()));
        });
        const visible = { opacityProperty: true, visibilityProperty: true };
        const sized = element => {
            const box = element.getBoundingClientRect();
            return box.width > 0 && box.height > 0 && element.checkVisibility(visible);
        };
        const hasContent = root => {
            const nodes = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
            for (let node; (node = nodes.nextNode());) {
                if (node.nodeType === Node.TEXT_NODE ? node.data.trim() && (node.parentElement ?? node.parentNode.host)?.checkVisibility(visible)
                    : node.matches("img, canvas, video, svg, iframe, embed, object, input, textarea, select, button") ? sized(node)
                    : node.shadowRoot && hasContent(node.shadowRoot)) return true;
            }
            return false;
        };
        const html = ["text/html", "application/xhtml+xml"].includes(document.contentType);
        const darkCanvas = () => {
            const root = getComputedStyle(document.documentElement).colorScheme;
            const scheme = (root !== "normal" ? root : document.querySelector("meta[name=color-scheme i]")?.content ?? "").toLowerCase().split(/\\s+/);
            return scheme.includes("dark") && (!scheme.includes("light") || matchMedia("(prefers-color-scheme: dark)").matches);
        };
        const near = color => {
            if (color === null) {
                if (darkCanvas()) return true;
                color = [255, 255, 255];
            }
            return !Array.isArray(color) || color.every((channel, i) => Math.abs(channel - background[i]) <= 15);
        };
        while (html && !(document.body && hasContent(document.body)) && Date.now() < until) await frame();
        // The text on the canvas is read for the answer only.
        while (background && !near(painted(innerHeight / 2, false, false)) && Date.now() < until) await frame();
        if (Date.now() < until) {
            await frame();
            await frame();
        }
        return [painted(1, true), painted(innerHeight / 2)];
        """

    /// Whether the page's viewport, its last viewport meta, asks for `viewport-fit=cover`. The
    /// script runs in Ovenlight's own JavaScript world: in the page's, a page that replaced
    /// `RegExp.test` could answer with gigabytes for WebKit to copy into Ovenlight.
    static func readCover(of webView: WKWebView, then done: @escaping @MainActor (Bool) -> Void) {
        webView.evaluateJavaScript(coverScript, in: nil, in: .defaultClient) { done((try? $0.get()) as? Bool == true) }
    }

    static let coverScript = #"/viewport-fit\s*=\s*cover/i.test([...document.querySelectorAll('meta[name="viewport" i]')].pop()?.content ?? "")"#

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        if let navigation { underWay.append(navigation) }
        // The page waiting to draw is leaving: its wait is no answer (`drawing`).
        guard !drawn else { return }
        drawing += 1
        let drawing = drawing, unloads = unloads
        Task { [weak self] in
            guard (try? await Task.sleep(for: Self.leavingWait)) != nil, let self,
                  self.drawing == drawing, self.unloads == unloads, hasLoadedOnce, !drawn else { return }
            Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): its next page didn't come")
            outwaited = Array((outwaited + underWay).suffix(20))
            underWay = []
            drawAgain()
        }
    }

    /// How long a page that leaves for another before it has drawn stays covered with no next
    /// page and no word of one, before the page still there shows: WebKit can drop a navigation
    /// without a word (see `clearPage`), and Ovenlight's own load to a fragment reports no end.
    static var leavingWait: Duration = .seconds(10)

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if isClearing(navigation) { return endClearing(false) }
        guard isCurrent(navigation) else { return }
        handle(error)
        // Ended without a page (cancelled, or a download) and without an error: the page it
        // started from is still there to draw.
        if loadError == nil { drawAgain() }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if isClearing(navigation) { return endClearing(false) }
        guard isCurrent(navigation) else { return }
        handle(error)
        if loadError == nil { drawAgain() }
    }

    /// The page is gone (iOS reclaims the process under memory pressure), so the placeholder
    /// and load errors come back. On screen the path is checked and the page loads again, or
    /// a copy's page shows again at once. One the person can't see (out of its window, closed
    /// to the launcher or under a Safari view it opened, or under the lock screen or the
    /// privacy cover) loads nothing, and its end isn't counted: loading there unseen, it could
    /// end again without limit. It loads again once the page shows (see `pageAppeared`), and
    /// back in its window it gives the app's screen a new view, unless a download is under way:
    /// it runs outside the page, and a new view would cancel it (see `appeared`). A page whose
    /// process keeps ending stops at an error whose Try Again starts over (`RendererEnds`).
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        failShare()
        // The page from before went with its process, all an entry's clearing waits for: the
        // copy's page loads in a new one. Leaving shows the copy's page again, and the next
        // look tries again.
        endClearing(copyMade == nil)
        hasLoadedOnce = false
        unloads += 1
        guard gate == .ready || gate == .copy else { return }
        let seen = isOnScreen
        // In the background iOS ends a page's process as it likes, hours or days apart.
        if !seen || rendererEnds.stopped || rendererEnds.ended() {
            // Nothing looks for the computer or checks on the page meanwhile (see `start`).
            gateTask?.cancel()
            liveCheck?.cancel()
            guard seen || rendererEnds.stopped else {
                // Try Again's look goes on back in front while it still says it's looking
                // (see `pageAppeared`).
                endedUnseen = true
                return
            }
            looking?.cancel()
            lookingForLive = false
            return fail(ConnectionCopy.pageFailed, "page process ended")
        }
        loadAfterEnd()
    }

    /// The page again after its process ended, or the copy's page.
    private func loadAfterEnd() {
        if copyMade != nil { Task { _ = await showCopy() } } else { restart() }
    }

    private func handle(_ error: Error) {
        let ns = error as NSError
        // The page went somewhere else first, and a share waiting for the gate still goes.
        if ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled { return }
        // A share's load failed: never tried again, and never where a link's failure goes. A
        // page already loaded stays, and a first one goes on as the app's own start page.
        if pendingShare != nil {
            failShare()
            if hasLoadedOnce { return }
        }
        // WebKit reports the app-down response it was told to cancel (see `appIsDown`).
        if cancelledAppDown {
            cancelledAppDown = false
            if ns.domain == "WebKitErrorDomain" && ns.code == Self.frameLoadInterrupted { return }
        }
        // Once the app has rendered, a failed load (offline, a file WebKit can't show)
        // leaves the page as it is. A link the person tapped says so when it can't reach the
        // computer, and a form they submitted that it got no answer; what the page loads by
        // itself, a reload on a timer say, never does.
        if hasLoadedOnce {
            if tapped, ns.domain == NSURLErrorDomain,
               Self.unreachable.contains(ns.code) || usesNode && Self.retryableThroughNode.contains(ns.code) {
                if submitted {
                    // A form keeps its page, and what was typed in it, to submit again.
                    keptSubmit = true
                    alertConnection(ConnectionCopy.noAnswer(app.name),
                                    ConnectionCopy.noAnswerDetail(for: app, lockedOut: node?.isLockedOut == true))
                } else if copyMade == nil, keepWarm != nil {
                    // The copy instead, when there is one, opened where the link was going when
                    // it holds that page.
                    let target = ns.userInfo[NSURLErrorFailingURLErrorKey] as? URL
                    Task { [weak self] in
                        guard let self else { return }
                        if await showCopy(landing: target) { watchForLive() } else { alertCantReach() }
                    }
                } else {
                    alertCantReach()
                }
            }
            return
        }
        // A copy that can't load (its server stopped) has nothing to show: Can't Reach, whose
        // Try Again looks for the computer, then the copy, again.
        if copyMade != nil {
            // Not as it leaves: a page the empty one stops fails then, and the clearing decides.
            guard clearing == nil else { return }
            Task { [weak self] in
                guard let self, await leaveCopy() else { return }
                fail(cantReachDetail, Self.failure(ns))
            }
            return
        }
        if usesNode && ns.domain == NSURLErrorDomain && Self.retryableThroughNode.contains(ns.code) {
            // The probe answered, but the navigation itself couldn't connect (a lost
            // handshake looks like NSURLError -1000 through the proxy): check the path again.
            if failedLoads < Self.maxFailedLoads {
                failedLoads += 1
                Self.log.notice("\(self.app.host, privacy: .private(mask: .hash)): error \(ns.code), checking the path again")
                advance(.loadFailed)
                openGate(checkingFront: true)
                return
            }
            failedLoads = 0
            // The computer answers but its pages don't load: the copy, which doesn't look for
            // the computer by itself, since that would only fail the same way, else that the
            // page couldn't load. Not Can't Reach: the gate has just reached the computer.
            Task { [weak self] in
                guard let self else { return }
                if await showCopy(lookingForLive: false) == false {
                    fail(ConnectionCopy.pageFailed, Self.failure(ns))
                }
            }
            return
        }
        if ns.domain == NSURLErrorDomain && Self.unreachable.contains(ns.code) {
            fail(cantReachDetail, Self.failure(ns))
        } else {
            // WebKit's own words ("The URL was blocked by a content blocker") mean nothing here.
            #if DEBUG
            Self.log.debug("\(self.app.host, privacy: .private(mask: .hash)): load failed: \(ns.domain, privacy: .public) \(ns.code): \(ns.localizedDescription, privacy: .public)")
            #endif
            fail(ConnectionCopy.pageFailed, Self.failure(ns))
        }
    }

    private func fail(_ message: String, _ failure: String) {
        loadError = message
        loadFailure = failure
    }

    /// A failed load as Report a Problem gives it: the error's domain and code alone.
    static func failure(_ error: NSError) -> String { "page failed (\(error.domain) \(error.code))" }

    /// Report a Problem's Opening line: where the gate is, and what failed after it opened.
    static func opening(gate: AppLoadGate, failure: String?) -> String {
        [String(describing: gate), failure].compactMap { $0 }.joined(separator: ", ")
    }

    static let unreachable: Set<Int> = [NSURLErrorCannotFindHost, NSURLErrorCannotConnectToHost,
                                        NSURLErrorTimedOut, NSURLErrorNotConnectedToInternet,
                                        NSURLErrorNetworkConnectionLost, NSURLErrorDNSLookupFailed]
    static let retryableThroughNode: Set<Int> = [NSURLErrorBadURL, NSURLErrorTimedOut, NSURLErrorCannotFindHost,
                                                 NSURLErrorCannotConnectToHost, NSURLErrorNetworkConnectionLost]
    /// WebKit's "Frame load interrupted", for a navigation whose response policy cancelled it.
    static let frameLoadInterrupted = 102

    // MARK: UI

    /// `window.open` and `target=_blank`: same-app links from the app's own pages stay here,
    /// others leave the app under the same rules as any navigation.
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        guard let url = action.request.url else { return nil }
        switch NavigationPolicy.decide(url: url, appURL: app.startURL, isMainFrame: true, tapped: Self.isTap(action),
                                      inStarter: showsStarter, controlHosts: NodeManager.shared.controlHosts) {
        case .allow where NavigationPolicy.isAppOrigin(url, app.startURL):
            // sourceFrame is declared nonnull but can be nil for navigations the app started:
            // dropped, as a popup from a frame of another site is.
            let origin = (action.sourceFrame as WKFrameInfo?)?.securityOrigin.url
            if let request = NavigationPolicy.popupRequest(action.request, from: origin, appURL: app.startURL) {
                start(.request(request), own: false)
            }
        case .allow, .refuse:
            break
        case .openExternally(let external):
            openExternally(external, tapped: Self.isTap(action, submit: true))
        }
        return nil
    }

    /// A long press on a link offers Copy Link and nothing else. WebKit's own menu previews the
    /// link in a Safari view, which loads it on the phone's own network past `NavigationPolicy`
    /// and the proxy, and offers to open it, add it to the Reading List and share it.
    func webView(_ webView: WKWebView, contextMenuConfigurationForElement elementInfo: WKContextMenuElementInfo,
                 completionHandler: @escaping @MainActor (UIContextMenuConfiguration?) -> Void) {
        completionHandler(Self.linkMenu(for: elementInfo.linkURL))
    }

    /// The menu of a link: no preview, and a single action. Nil for what isn't a link.
    static func linkMenu(for link: URL?, copy: @escaping (URL) -> Void = { UIPasteboard.general.url = $0 }) -> UIContextMenuConfiguration? {
        guard let link else { return nil }
        let menu = copyMenu(for: link, copy: copy)
        return UIContextMenuConfiguration(identifier: nil, previewProvider: nil) { _ in menu }
    }

    static func copyMenu(for link: URL, copy: @escaping (URL) -> Void) -> UIMenu {
        UIMenu(children: [UIAction(title: "Copy Link", image: UIImage(systemName: "doc.on.doc")) { _ in copy(link) }])
    }

    /// Nothing is left to open: the menu has no preview to tap.
    func webView(_ webView: WKWebView, contextMenuForElement elementInfo: WKContextMenuElementInfo,
                 willCommitWithAnimator animator: UIContextMenuInteractionCommitAnimating) {}

    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping @MainActor (WKPermissionDecision) -> Void) {
        // The frame that asks, which `origin`, the top page's, isn't for an embedded site.
        let asking = frame.securityOrigin.url
        let decision = MediaCapturePolicy.decide(type: type, origin: asking, app: app,
                                                 ownersHosts: NodeManager.shared.ownersHosts,
                                                 locked: OverlayPresenter.pageWindow == nil, onScreen: isOnTop,
                                                 dialogsStopped: dialogs.stopped)
        // Refused in Settings, the request would fail without a word: say where to allow it.
        if decision != .deny, let device = MediaCapturePolicy.refusedDevice(for: type) {
            alertRefused(device)
            return decisionHandler(.deny)
        }
        guard decision == .prompt, let asking else { return decisionHandler(decision) }
        // Ovenlight asks rather than WebKit, so the question counts with the page's dialogs: a
        // page that asked again as it reloaded on each refusal brought WebKit's straight back,
        // since a refusal lasts only for the page's document. One at a time.
        guard raised == nil else { return decisionHandler(.deny) }
        let device = switch type {
        case .camera: "the Camera"
        case .microphone: "the Microphone"
        default: "the Camera and Microphone"
        }
        let asker = MediaCapturePolicy.asker(asking, in: app)
        let answer = pageAnswer(fallback: false) { allow in decisionHandler(allow ? .grant : .deny) }
        let alert = UIAlertController(title: "Allow \(asker) to Use \(device)?", message: nil, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Don’t Allow", style: .cancel) { _ in answer(false) })
        alert.addAction(UIAlertAction(title: "Allow", style: .default) { _ in answer(true) })
        raised = alert
        presentPageDialog(alert, answer: answer)
    }

    /// One dialog for a camera or microphone the person refused Ovenlight in Settings, counted
    /// with the page's dialogs like the question.
    private func alertRefused(_ device: String) {
        guard raised == nil, !(topController is UIAlertController) else { return }
        let answer = pageAnswer(fallback: false) { settings in
            if settings, let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
        }
        let alert = UIAlertController(title: "Ovenlight Can’t Use the \(device)",
                                      message: "Allow access in Settings, then try again in \(app.name).", preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Not Now", style: .cancel) { _ in answer(false) })
        alert.addAction(UIAlertAction(title: "Open Settings", style: .default) { _ in answer(true) })
        raised = alert
        presentPageDialog(alert, answer: answer)
    }

    /// What a panel is titled: the app, or as the camera question names it, the frame in it
    /// that raised the panel.
    private func panelTitle(of frame: WKFrameInfo) -> String {
        MediaCapturePolicy.asker(frame.securityOrigin.url, in: app)
    }

    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor () -> Void) {
        let answer = pageAnswer(fallback: ()) { _ in completionHandler() }
        let alert = UIAlertController(title: panelTitle(of: frame), message: PageDialogs.cut(message), preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in answer(()) })
        presentPageDialog(alert, answer: answer)
    }

    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor (Bool) -> Void) {
        let answer = pageAnswer(fallback: false, completionHandler)
        let alert = UIAlertController(title: panelTitle(of: frame), message: PageDialogs.cut(message), preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer(false) })
        alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in answer(true) })
        presentPageDialog(alert, answer: answer)
    }

    func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String,
                 defaultText: String?, initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping @MainActor (String?) -> Void) {
        let answer = pageAnswer(fallback: nil, completionHandler)
        let alert = UIAlertController(title: panelTitle(of: frame), message: PageDialogs.cut(prompt), preferredStyle: .alert)
        alert.addTextField { field in
            field.text = defaultText.map(PageDialogs.cut)
            // Also what VoiceOver calls the field; the page's question is the alert's message.
            field.placeholder = "Answer"
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer(nil) })
        alert.addAction(UIAlertAction(title: "OK", style: .default) { [weak alert] _ in answer(alert?.textFields?.first?.text) })
        presentPageDialog(alert, answer: answer)
    }

    /// The page's dialogs in a row, and whether the person stopped them. The pool's, so a new
    /// coordinator for the app keeps the stop.
    var dialogs: PageDialogs {
        get { WebViewPool.shared.kept[app.id]?.dialogs ?? PageDialogs() }
        set { WebViewPool.shared.kept[app.id, default: (RendererEnds(), PageDialogs())].dialogs = newValue }
    }

    /// An answer that also marks when the dialog closed, for the run of dialogs.
    private func pageAnswer<Value: Sendable>(fallback: Value, _ handler: @escaping @MainActor (Value) -> Void) -> DialogAnswer<Value> {
        DialogAnswer(fallback: fallback) { [weak self] value in
            self?.dialogs.closed()
            handler(value)
        }
    }

    /// Past a few in a row, a page's dialog also offers to stop the rest (see `PageDialogs`).
    /// `offersStop` is given for one already counted: a sheet's ask (`presentPageSheet`).
    private func presentPageDialog<Value>(_ alert: UIAlertController, answer: DialogAnswer<Value>, offersStop: Bool? = nil) {
        let offersStop = offersStop ?? dialogs.next()
        if dialogs.stopped { return answer.fallBack() }
        if offersStop {
            alert.addAction(UIAlertAction(title: PageDialogs.stopTitle, style: .default) { [weak self] _ in
                if let self {
                    dialogs.stopped = true
                    // Its files waiting for the sheet go too, and it downloads no more.
                    WebViewPool.shared.dropWaitingDownloads(of: app.id)
                }
                answer.fallBack()
            })
        }
        present(alert, pageDialog: true) { answer.fallBack() }
    }

    /// Ovenlight's own sheet for something the page did, which it can do without a tap,
    /// counted with its dialogs: a page could raise one the moment the last one closed. Past a
    /// few in a row, an ask naming the app and what it wants comes first, with the way to stop
    /// the page's dialogs. `show` presents the sheet, and marks its close in the run; `cancel`
    /// runs if the person declines, or the ask goes unanswered.
    private func presentPageSheet(ask title: String, _ message: String, goAhead: String,
                                  show: @escaping () -> Void, cancel: @escaping () -> Void = {}) {
        guard dialogs.next() else { return show() }
        let answer = pageAnswer(fallback: false) { go in go ? show() : cancel() }
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer(false) })
        alert.addAction(UIAlertAction(title: goAhead, style: .default) { _ in answer(true) })
        raised = alert
        presentPageDialog(alert, answer: answer, offersStop: true)
    }

    // MARK: Downloads

    /// Nothing downloads while this page is kept off screen or under a sheet of Ovenlight's or
    /// the node's screen either, or with Ovenlight away or locked (a script's `a.click()` would
    /// start one under another app), or once the person stopped its dialogs. The page's own share sheet and
    /// dialogs are no cover: a burst's later files come, as on Android. Past
    /// `DownloadPolicy.hasRoom` the download is refused here, before WebKit starts it: one
    /// refused later never ends, and each holds a process assertion, so a page downloading
    /// without end got Ovenlight killed. One agreed to counts under way from then on (see
    /// `AgreedDownloads`). One the person started and the policy refused says so.
    private func mayDownload(_ url: URL, from source: URL?, tapped: Bool) -> Bool {
        guard isOnScreen, !nodeCovered, let top = topController, isOnTop || top is ShareSheet || top === pageDialog,
              !dialogs.stopped else { return false }
        if DownloadPolicy.hasRoom(underWay: downloads.count + agreed.count, waiting: WebViewPool.shared.waitingDownloads[app.id]?.count ?? 0),
           DownloadPolicy.allows(url: url, from: source, appURL: app.startURL) {
            agreed.agree()
            return true
        }
        if tapped { downloadFailed(DownloadPolicy.name(in: url)) }
        return false
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        track(download, tapped: Self.isTap(navigationAction))
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        track(download, tapped: tapped)
    }

    private func track(_ download: WKDownload, tapped: Bool) {
        agreed.became()
        download.delegate = self
        downloads[ObjectIdentifier(download)] = (download, nil, tapped, nil, false)
    }

    /// Each download gets a folder of its own, so the file keeps the name the page gave it.
    /// One that asks after `stop()` cancelled it, or whose stated size would take the phone's
    /// free space under the floor, gets nowhere to write. One under way stops at the floor,
    /// checked at each megabyte it writes, and its file goes with it (`cancel`).
    func download(_ download: WKDownload, decideDestinationUsing response: URLResponse, suggestedFilename: String,
                  completionHandler: @escaping @MainActor (URL?) -> Void) {
        guard !stopped else { return completionHandler(nil) }
        guard DownloadPolicy.leavesRoom(expected: response.expectedContentLength) else {
            downloads[ObjectIdentifier(download)]?.full = true
            return completionHandler(nil)
        }
        let folder = DownloadPolicy.directory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        guard (try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)) != nil else {
            return completionHandler(nil)
        }
        let file = folder.appendingPathComponent(DownloadPolicy.fileName(suggestedFilename))
        downloads[ObjectIdentifier(download)]?.file = file
        downloads[ObjectIdentifier(download)]?.watch = download.progress.observe(\.completedUnitCount, options: [.old, .new]) { [weak self, weak download] _, change in
            guard let new = change.newValue, (change.oldValue ?? 0) >> 20 != new >> 20 else { return }
            DispatchQueue.main.async {
                MainActor.assumeIsolated { if let download, !DownloadPolicy.leavesRoom() { self?.cancel(download) } }
            }
        }
        completionHandler(file)
    }

    /// A redirect is followed only on the app's own origin. WebKit turns one to another origin
    /// into a page load before asking (pinned by a test), and this holds if it ever asks.
    func download(_ download: WKDownload, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                  decisionHandler: @escaping @MainActor (WKDownload.RedirectPolicy) -> Void) {
        decisionHandler(request.url.map { DownloadPolicy.allows(url: $0, from: nil, appURL: app.startURL) } == true ? .allow : .cancel)
    }

    /// The share sheet saves the file to Files or sends it on. An empty one isn't worth a
    /// sheet (an `<a download>` the server answered with nothing), and none shows once the
    /// person stopped the page's dialogs. One that ended under the floor, between the checks
    /// at each megabyte, goes as one stopped at the floor does (`cancel(_:)`).
    func downloadDidFinish(_ download: WKDownload) {
        guard let finished = downloads.removeValue(forKey: ObjectIdentifier(download)), let file = finished.file else { return }
        let room = DownloadPolicy.leavesRoom()
        if dialogs.stopped || !room || (try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize) == 0 {
            DownloadPolicy.removeFolder(of: file)
            if !room, finished.tapped { downloadFailed(file.lastPathComponent, full: true) }
            return
        }
        WebViewPool.shared.waitingDownloads[app.id, default: []].append(file)
        presentWaitingDownloads()
    }

    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        // Not the error's words, which can quote the file's name.
        let ns = error as NSError
        Self.log.info("\(self.app.host, privacy: .private(mask: .hash)): download failed: \(ns.domain, privacy: .public) \(ns.code)")
        // None after `stop()`, which cancelled them all.
        guard let failed = downloads.removeValue(forKey: ObjectIdentifier(download)) else { return }
        if let file = failed.file { DownloadPolicy.removeFolder(of: file) }
        if failed.tapped { downloadFailed(failed.file?.lastPathComponent ?? DownloadPolicy.name(in: download.originalRequest?.url), full: failed.full) }
    }

    /// Stops a download under way at the floor, and its file goes: WebKit tells the delegate
    /// nothing more of one it was asked to cancel.
    private func cancel(_ download: WKDownload) {
        guard let cancelled = downloads.removeValue(forKey: ObjectIdentifier(download)) else { return }
        download.cancel { _ in if let file = cancelled.file { DownloadPolicy.removeFolder(of: file) } }
        if cancelled.tapped { downloadFailed(cancelled.file?.lastPathComponent, full: true) }
    }

    /// Says a download the person started didn't make it, and why when it's the phone's free
    /// space, while the page is on screen.
    private func downloadFailed(_ name: String?, full: Bool = false) {
        guard webView?.window != nil, OverlayPresenter.pageWindow != nil else { return }
        show(notice: DownloadPolicy.failedNotice(name, full: full))
    }

    private func show(notice text: String) {
        notice = text
        UIAccessibility.post(notification: .announcement, argument: text)
        noticeTask?.cancel()
        noticeTask = Task { [weak self] in
            guard (try? await Task.sleep(for: .seconds(Self.noticeStays(for: text)))) != nil else { return }
            self?.notice = nil
        }
    }

    /// How long a notice stays, which can't be held: long enough for a slow reader, 6 s and
    /// more for each word.
    nonisolated static func noticeStays(for text: String) -> TimeInterval {
        6 + 0.3 * Double(text.split(whereSeparator: \.isWhitespace).count)
    }

    /// Shows this app's finished files in one share sheet once its page is on screen,
    /// unlocked, and on top: over no dialog, Safari view or other sheet. Until then they
    /// wait in the pool. Called as each finishes, as the page appears, on unlock, and as the
    /// share sheet closes; under anything else, the page looks again (`watcher`).
    func presentWaitingDownloads() {
        Self.retriedUnseen = false
        showWaitingDownloads()
    }

    private func showWaitingDownloads() {
        watcher?.cancel()
        // Under a sheet, up or on its way, the files wait: it retries as it closes (`makeSheet`).
        guard Self.openSheet() == nil, let files = WebViewPool.shared.waitingDownloads[app.id], !files.isEmpty,
              let top = topController, let webView, webView.window != nil else { return }
        if let transition = top.transitionCoordinator,
           transition.animate(alongsideTransition: nil, completion: { [weak self] _ in
               DispatchQueue.main.async { self?.showWaitingDownloads() }
           }) { return }
        if isOnTop, raised == nil {
            // A page that downloaded about once a second brought a new sheet as each closed.
            let id = app.id
            return presentPageSheet(ask: "Download More Files?", "\(app.name) wants to download \(files.count) more \(files.count == 1 ? "file" : "files").",
                                    goAhead: "Download") { [weak self] in
                self?.present(Self.makeSheet(sharing: files, of: id) { self?.dialogs.closed() }, orElse: {})
            } cancel: {
                // Never shared, so they go at once.
                WebViewPool.shared.waitingDownloads[id]?.removeAll(where: files.contains)
                files.forEach(DownloadPolicy.removeFolder)
            }
        }
        watcher = Task { [weak self] in
            guard (try? await Task.sleep(for: .milliseconds(500))) != nil else { return }
            self?.showWaitingDownloads()
        }
    }

    /// Registers a share sheet for `files`. Once it has shown they leave the waiting list,
    /// shared or cancelled, and stay on disk until the next launch (AirDrop may still be
    /// sending); one that never showed leaves them waiting. Then `onClose` runs, what waited
    /// shows, and the page on top shows any files still waiting, after an unseen sheet only
    /// once per trigger. Another sheet may be up, which stays.
    static func makeSheet(sharing files: [URL], of id: UUID, onClose: @escaping @MainActor () -> Void) -> ShareSheet {
        let sheet = ShareSheet(activityItems: files, applicationActivities: nil)
        sheet.closed = { [weak sheet] shown, waiting in
            if Self.sheet === sheet { Self.sheet = nil }
            if shown { WebViewPool.shared.waitingDownloads[id]?.removeAll(where: files.contains) }
            onClose()
            waiting.forEach { $0() }
            guard shown || !retriedUnseen else { return }
            WebViewPool.shared.presentWaitingDownloads()
            retriedUnseen = !shown
        }
        Self.sheet = sheet
        return sheet
    }

    /// The share sheet registered, if any. One seen off the screen closes first, and stays
    /// registered until its `closed` has run.
    private static func openSheet() -> ShareSheet? {
        if let sheet, sheet.isOffScreen { sheet.close() }
        return sheet
    }

    /// Downloads under way, which a trim keeps this page for.
    var isDownloading: Bool { !downloads.isEmpty }

    // MARK: Helpers

    /// The ask, camera alert or Safari view this page raised, on screen or waiting for its turn.
    /// One at a time: a page's script can raise them without end.
    private weak var raised: UIViewController?
    /// The page's dialog last put up (`presentPageDialog`): its alert, confirm or prompt, or an
    /// ask of Ovenlight's for something it did. Only ever over the page itself.
    private weak var pageDialog: UIAlertController?

    /// Claude's own app being asked to open a link (`handsToClaude`): no other website opens
    /// until iOS answers.
    private var openingClaude = false
    /// Opens a link in the app that claims it, by universal link only, and answers whether one
    /// did. A test swaps it to see which way a link went.
    static var openInApp: @MainActor (URL, @escaping @MainActor (Bool) -> Void) -> Void = { url, answer in
        UIApplication.shared.open(url, options: [.universalLinksOnly: true]) { opened in answer(opened) }
    }

    /// Does nothing while Ovenlight is locked, behind its privacy cover, or while this page is
    /// kept off screen: a page's script can fake a link tap, and Safari would open over
    /// another app.
    /// `tapped`: a link tapped or a form submitted in the main frame (`isTap`), or the redirect
    /// that answers one.
    func openExternally(_ url: URL, tapped: Bool = false) {
        guard isOnScreen else { return }
        if ["http", "https"].contains(url.scheme?.lowercased() ?? "") {
            // A page that kept leaving for another site brought a new Safari view the moment
            // the last one closed. None opens once the person stops the page's dialogs. One opens
            // only on browser data cleared since Ovenlight's other Safari views, the sign-in's
            // included (`SafariData`), and waits for it as the page's one raised.
            guard !dialogs.stopped, raised == nil, !openingClaude else { return }
            presentPageSheet(ask: "Open Another Website?", "\(app.name) wants to open \(NavigationPolicy.target(of: url)).",
                             goAhead: "Open") { [weak self] in
                guard let self else { return }
                // Decided as it goes ahead: the ask's Open earns no touch of its own (it never
                // reaches `TouchWatcher`), so the page's touch must still be fresh by then.
                guard NavigationPolicy.handsToClaude(url: url, appHost: app.host, tapped: tapped, lastTouch: lastTouch, now: .now, onTop: isOnTop)
                else { return showSafariView(for: url) }
                // Claude's own app, where it's installed. Without it iOS answers false, and the
                // Safari view opens as for any site, counted once with the page's dialogs.
                openingClaude = true
                Self.openInApp(url) { [weak self] opened in
                    guard let self else { return }
                    openingClaude = false
                    if opened || !isOnScreen { dialogs.closed() } else { showSafariView(for: url) }
                }
            }
        } else if NavigationPolicy.asksBeforeOpening(url) {
            // Counted with the page's dialogs: a script can click such a link without end, and
            // its asks stacked until Ovenlight froze.
            guard raised == nil else { return }
            let answer = pageAnswer(fallback: false) { open in if open { UIApplication.shared.open(url) } }
            let alert = UIAlertController(title: "Open in Another App?",
                                          message: "\(app.name) wants to open \(NavigationPolicy.target(of: url)).", preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in answer(false) })
            alert.addAction(UIAlertAction(title: "Open", style: .default) { _ in answer(true) })
            raised = alert
            presentPageDialog(alert, answer: answer)
        } else {
            // The system asks before a call, but a script can click such a link without end:
            // counted with the page's dialogs too.
            guard !dialogs.stopped, raised == nil else { return }
            presentPageSheet(ask: "Open in Another App?", "\(app.name) wants to open \(NavigationPolicy.target(of: url)).",
                             goAhead: "Open") { [weak self] in
                guard let self else { return }
                if isOnTop { UIApplication.shared.open(url) }
                dialogs.closed()
            }
        }
    }

    /// A Safari view for a site the page leaves for. It forgets a Tailscale sign-in made in it
    /// once it has gone, however it goes (`SafariController`).
    func safariView(for url: URL) -> SafariController {
        let safari = SafariController(url: url)
        safari.delegate = self
        return safari
    }

    /// The person closed a Safari view the page opened.
    func safariViewControllerDidFinish(_ controller: SFSafariViewController) {
        dialogs.closed()
    }

    /// Can't Reach's words for this app, which on a node Tailnet Lock keeps out say how to let it in.
    var cantReachDetail: String { ConnectionCopy.cantReachDetail(for: app, lockedOut: node?.isLockedOut == true) }

    /// Tells the person that their Reload, or a link they tapped, couldn't reach the app's
    /// computer; the page already on screen stays.
    private func alertCantReach(_ message: String? = nil) {
        alertConnection(ConnectionCopy.cantReach(app.name), message ?? cantReachDetail)
    }

    /// Can't Reach, or No Answer for a form the person sent, over the page. Never over another
    /// alert, so they can't stack.
    private func alertConnection(_ title: String, _ message: String) {
        guard !(topController is UIAlertController) else { return }
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        present(alert, orElse: {})
    }

    /// Presents over Ovenlight's own window, never the lock screen's. While locked, or
    /// while this page is kept off screen, where its dialog would show over another app
    /// under this app's name, a page's alert, confirm or prompt is answered at once
    /// (`fallback`), as if dismissed. One UIKit refuses is answered when it's let go. While
    /// a share sheet is up, anything else waits for it to close, and anything waits for a
    /// presentation under way to finish; a page that goes meanwhile lets it go.
    /// `pageDialog`: `controller` is the page's dialog, recorded as it goes up (a dialog that
    /// falls back never does).
    private func present(_ controller: UIViewController, pageDialog dialog: Bool = false, orElse fallback: @escaping () -> Void) {
        guard let top = topController, isOnScreen else { return fallback() }
        if let sheet = Self.openSheet(), controller !== sheet {
            return sheet.waiting.append { [weak self] in self?.present(controller, pageDialog: dialog, orElse: fallback) }
        }
        if let transition = top.transitionCoordinator,
           transition.animate(alongsideTransition: nil, completion: { [weak self] _ in
               DispatchQueue.main.async { self?.present(controller, pageDialog: dialog, orElse: fallback) }
           }) { return }
        // Never over a sheet of Ovenlight's own, such as Tailscale's sign-in, which the page
        // sits under: a Safari view there could be taken for the sign-in's.
        guard controller is ShareSheet || isOnTop else { return fallback() }
        // A page's Safari view, on data still clean since `SafariData` let it through.
        if controller is SafariController, !SafariData.isClean || TailscaleSheet.shown > 0 { return fallback() }
        if dialog { pageDialog = controller as? UIAlertController }
        top.present(controller, animated: true)
        (controller as? ShareSheet)?.wasPresented()
    }

    /// The node's screen (`NodeActionOverlay`) is over this page, Ovenlight's own as its sheets
    /// are: the page raises nothing under it, and as it comes, the page's dialog goes, answered
    /// as if dismissed, and so does its video's full screen.
    var nodeCovered = false {
        didSet {
            guard nodeCovered, !oldValue else { return }
            pageDialog?.dismiss(animated: true)
            webView?.closeAllMediaPresentations(completionHandler: nil)
        }
    }

    /// The Safari view for a link, as the page's one raised, once browser data is cleared
    /// (`SafariData`). Its close is marked in the run of the page's dialogs.
    private func showSafariView(for url: URL) {
        let safari = safariView(for: url)
        raised = safari
        SafariData.whenClean { [weak self] clean in
            guard let self else { return }
            guard clean, !dialogs.stopped else { return dialogs.closed() }
            present(safari) { [weak self] in self?.dialogs.closed() }
        }
    }

    /// This page is the screen's top: on screen, and no sheet of Ovenlight's, dialog or Safari
    /// view, nor the node's screen, covers it.
    var isOnTop: Bool {
        guard !nodeCovered, isOnScreen, let webView, let top = topController else { return false }
        return webView.isDescendant(of: top.view)
    }

    /// The topmost controller on Ovenlight's own window; nil while locked.
    private var topController: UIViewController? {
        var top = OverlayPresenter.pageWindow?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}

/// The share sheet. It has closed once it's off the screen, dismissed or taken away with
/// what it was presented over (the app closing), or let go (covered by an activity that
/// took it away with itself, or refused): then `closed` runs, once, on the next main turn,
/// after UIKit has finished with it, told whether the sheet ever showed.
final class ShareSheet: UIActivityViewController {
    /// Presentations held back while it's up, handed to `closed`.
    var waiting: [@MainActor () -> Void] = []
    var closed: (@MainActor (_ shown: Bool, _ waiting: [@MainActor () -> Void]) -> Void)?
    private(set) var appeared = false

    /// Shown, and since taken off the screen without hearing of it.
    var isOffScreen: Bool { presentingViewController == nil && appeared }

    /// UIKit can drop it without a word (something else went up first), so one it never took
    /// closes after a moment. One it took has a presenting controller by then.
    func wasPresented() {
        Task { @MainActor [weak self] in
            guard (try? await Task.sleep(for: .milliseconds(1500))) != nil, let self,
                  presentingViewController == nil, !appeared else { return }
            close()
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        // Given up on before it showed: it goes, so no sheet stays up untracked.
        guard closed != nil else { return dismiss(animated: false) }
        appeared = true
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        // Not while something it presented covers it.
        if presentedViewController == nil || isBeingDismissed { close() }
    }

    /// Kept until `closed` has run, so it stays the sheet up, and holds what waits, until then.
    func close() {
        guard let closed else { return }
        let shown = appeared
        self.closed = nil
        Task { @MainActor [self] in closed(shown, waiting) }
    }

    deinit {
        guard let closed else { return }
        let shown = appeared, waiting = waiting
        Task { @MainActor in closed(shown, waiting) }
    }
}

/// A page's alert, confirm or prompt waits for its answer, and WebKit crashes the app if the
/// completion handler is let go without being called. Anything can take the dialog away (a
/// sheet the Router presents, access ending, a deep link), so the answer goes through here:
/// the first one counts, and a dialog that goes away unanswered gets `fallback`.
final class DialogAnswer<Value: Sendable>: @unchecked Sendable {
    private var handler: (@MainActor (Value) -> Void)?
    private let fallback: Value

    init(fallback: Value, _ handler: @escaping @MainActor (Value) -> Void) {
        self.fallback = fallback
        self.handler = handler
    }

    @MainActor
    func callAsFunction(_ value: Value) {
        guard let handler else { return }
        self.handler = nil
        handler(value)
    }

    /// Answers as if the dialog was dismissed.
    @MainActor
    func fallBack() {
        self(fallback)
    }

    deinit {
        guard let handler else { return }
        let fallback = fallback
        Task { @MainActor in handler(fallback) }
    }
}

/// A page's dialogs in a row, each within a second of the last one closing: its alerts,
/// confirms and prompts, and what it raises of Ovenlight's own (an ask, a camera or microphone
/// question, a Safari view, the share sheet). Past three in a row, however long each was read,
/// each offers to stop the page's dialogs, as Chrome does, so a page that asks in a loop can't
/// trap the person. Once stopped, each is answered at once with its fallback, and nothing more
/// opens or downloads, until the person reloads the app or opens it again.
struct PageDialogs {
    static let loopCount = 3
    static let gap: Duration = .seconds(1)
    /// A page's text past this many UTF-16 units is cut: a page can pass megabytes.
    static let maxText = 4000
    static let stopTitle = "Don’t Let This App Show More Dialogs"

    var stopped = false
    private var run = 0
    private var lastClosed: ContinuousClock.Instant?
    private let now: () -> ContinuousClock.Instant

    init(now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.now = now
    }

    /// Counts a new dialog; true when it offers the way out.
    mutating func next() -> Bool {
        let at = now()
        run = lastClosed.map { $0.duration(to: at) < Self.gap } == true ? run + 1 : 1
        return run > Self.loopCount
    }

    /// The dialog closed: answered, dismissed or let go.
    mutating func closed() {
        lastClosed = now()
    }

    /// A page's text as its dialog shows it, cut at `maxText` without splitting a character.
    static func cut(_ text: String) -> String {
        guard text.utf16.count > maxText else { return text }
        var room = maxText
        return String(text.prefix { character in
            room -= character.utf16.count
            return room >= 0
        }) + "\u{2026}"
    }
}

/// Downloads Ovenlight agreed to that WebKit hasn't made yet. WebKit takes a process
/// assertion for each as it's agreed to, and never lets go of one the page's next navigation
/// took back, so a page clicking a download link hundreds of times at once got Ovenlight
/// killed. Each holds a place under the cap until it becomes a download, or for `expiry`.
struct AgreedDownloads {
    static let expiry: Duration = .seconds(30)

    private var agreed: [ContinuousClock.Instant] = []
    private let now: () -> ContinuousClock.Instant

    init(now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.now = now
    }

    /// Places held now.
    var count: Int {
        let at = now()
        return agreed.count { $0.duration(to: at) < Self.expiry }
    }

    mutating func agree() {
        dropExpired()
        agreed.append(now())
    }

    /// WebKit made one a download, which counts under way itself from now on.
    mutating func became() {
        dropExpired()
        if !agreed.isEmpty { agreed.removeFirst() }
    }

    private mutating func dropExpired() {
        let at = now()
        agreed.removeAll { $0.duration(to: at) >= Self.expiry }
    }
}

/// The page's own navigations, capped as Chromium caps a page's (its `NavigationRateLimiter`):
/// past `limit`, each is refused until `window` has gone by since the count began, and then the
/// count starts over. WebKit has no cap, and does work on Ovenlight's
/// main thread for each page that loads, so a page that reloaded itself without end (a sign-in
/// redirect between two paths, say) froze the app.
struct PageNavigations {
    static let limit = 200
    static let window: Duration = .seconds(10)

    /// Every navigation counted since the count began, refused ones too.
    private(set) var count = 0
    private var since: ContinuousClock.Instant
    private let now: () -> ContinuousClock.Instant

    init(now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.now = now
        since = now()
    }

    /// Counts a navigation; false when it's refused.
    mutating func next() -> Bool {
        count += 1
        guard count > Self.limit else { return true }
        let at = now()
        guard since.duration(to: at) > Self.window else { return false }
        since = at
        count = 1
        return true
    }
}

/// A page's renderer ends, held by the pool per app. An end counts only while the page is
/// on screen. An end more than `gap` after the previous counted end starts the count over. The
/// third end, each within `gap` of the one before, stops the page on This page couldn't load
/// with no further reload. A finished load doesn't start the count over: only Try Again or
/// Reload does. Dialogs the person stopped stay stopped across a renderer end: only Try Again
/// or Reload turns them back on. Reopening means one thing here: opening the app again from
/// the launcher turns stopped dialogs back on but leaves a stopped page stopped, an unlock or
/// the page back from a Safari view changes neither, and the count and the stop outlive the
/// pool replacing the app's view.
struct RendererEnds {
    static let limit = 3
    static let gap: Duration = .seconds(60)

    private var count = 0
    private var last: ContinuousClock.Instant?
    private let now: () -> ContinuousClock.Instant
    var stopped: Bool { count >= Self.limit }

    init(now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.now = now
    }

    /// Counts an end on screen; true once the page stops.
    mutating func ended() -> Bool {
        guard !stopped else { return true }
        let at = now()
        count = last.map { $0.duration(to: at) <= Self.gap } == true ? count + 1 : 1
        last = at
        return stopped
    }

    /// Try Again or Reload.
    mutating func startOver() {
        count = 0
        last = nil
    }
}

extension WKSecurityOrigin {
    /// The origin as an address for `NavigationPolicy.isAppOrigin` (WebKit's port is 0 for the
    /// scheme's own), or nil for one it can't read, such as a sandboxed frame's opaque origin.
    var url: URL? {
        guard !self.protocol.isEmpty, !host.isEmpty else { return nil }
        return URL(string: "\(self.protocol)://\(host)" + (port == 0 ? "" : ":\(port)"))
    }
}

/// Who gets the microphone without the page asking again (iOS still asks once): the
/// owner's own apps (discovered, or on one of `ownersHosts`), on their own origin. The
/// camera, shared apps, other sites added by address (someone's public Funnel URL among
/// them) and every other origin get WebKit's prompt. Nothing gets either while Ovenlight
/// is locked, while the page is kept off screen, or once the person stopped its dialogs.
enum MediaCapturePolicy {
    /// The devices the person refused Ovenlight in Settings that this request needs, both when
    /// it needs both, so allowing one doesn't leave the other to fail it; nil when iOS would
    /// still ask, or already allows them.
    static func refusedDevice(for type: WKMediaCaptureType,
                              status: (AVMediaType) -> AVAuthorizationStatus = AVCaptureDevice.authorizationStatus(for:)) -> String? {
        let camera = type != .microphone && status(.video) == .denied
        let microphone = type != .camera && status(.audio) == .denied
        switch (camera, microphone) {
        case (true, true): return "Camera and Microphone"
        case (true, false): return "Camera"
        case (false, true): return "Microphone"
        case (false, false): return nil
        }
    }

    /// `origin`: the asking frame's, nil when WebKit's can't be read.
    static func decide(type: WKMediaCaptureType, origin: URL?, app: WebApp,
                       ownersHosts: Set<String>, locked: Bool, onScreen: Bool, dialogsStopped: Bool) -> WKPermissionDecision {
        if locked || !onScreen || dialogsStopped { return .deny }
        guard let origin else { return .deny }
        guard type == .microphone, !app.isShared,
              app.discovered || ownersHosts.contains(Discovery.normalizedHost(app.host)),
              NavigationPolicy.isAppOrigin(origin, app.startURL) else { return .prompt }
        return .grant
    }

    /// Who the question or dialog names: the app, or the frame of another site (another port of
    /// the app's computer too) in it. A frame whose origin can't be read (a `data:` page, a
    /// sandboxed frame) is only a frame of the app: the app's own name would pass it off as the app.
    static func asker(_ origin: URL?, in app: WebApp) -> String {
        guard let origin else { return "A frame in \(app.name)" }
        guard !NavigationPolicy.isAppOrigin(origin, app.startURL) else { return app.name }
        return (origin.host ?? "") + (origin.port.map { ":\($0)" } ?? "") + " in \(app.name)"
    }
}

/// Which downloads go ahead: only the app's own files (its origin, or a blob or data URL its
/// pages made), never started by a frame of another site. A download leaves Ovenlight only
/// through the share sheet.
enum DownloadPolicy {
    static let directory = FileManager.default.temporaryDirectory.appendingPathComponent("Downloads", isDirectory: true)

    static func removeFolder(of file: URL) {
        try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
    }

    /// The free space a download must leave on the phone, as on Android: an app's server decides
    /// how much it sends, and nothing on screen shows a download running.
    static let freeSpaceFloor: Int64 = 256 << 20

    /// The free space where downloads go: what's free now, not what iOS could free by purging
    /// caches, which a download in the temporary folder is. A test swaps it.
    static var freeBytes: () -> Int64 = {
        Int64((try? FileManager.default.temporaryDirectory.resourceValues(forKeys: [.volumeAvailableCapacityKey]))?.volumeAvailableCapacity ?? 0)
    }

    /// Whether `expected` more bytes (unknown when negative) leave the floor free.
    static func leavesRoom(expected: Int64 = 0) -> Bool { freeBytes() - max(expected, 0) >= freeSpaceFloor }

    /// Whether an app's page may start another download: three under way and ten for the
    /// share sheet at most, as on Android. A page that downloaded without end once filled one
    /// sheet with 1,491 files, which froze Ovenlight each time it closed.
    static func hasRoom(underWay: Int, waiting: Int) -> Bool { underWay < 3 && underWay + waiting < 10 }

    /// `source`: the origin of the frame that started it, when WebKit says (a navigation
    /// response doesn't).
    static func allows(url: URL, from source: URL?, appURL: URL) -> Bool {
        if let source, !NavigationPolicy.isAppOrigin(source, appURL) { return false }
        switch url.scheme?.lowercased() {
        case "http", "https", "blob":
            return NavigationPolicy.isAppOrigin(url, appURL)
        case "data":
            // Has no origin of its own: only one the app's own page started.
            return source != nil
        default:
            return false
        }
    }

    enum ResponseAction: Equatable {
        case show, download
    }

    /// A response sent as an attachment, or a successful one WebKit can't show, is a file to
    /// keep (an empty one gets no sheet). `status` is nil for a blob or data URL. 204, 205
    /// and 304 have no body, and WebKit leaves the page as it is itself. An error WebKit
    /// can't show (one with no Content-Type is `application/octet-stream`) isn't a file.
    static func action(status: Int?, disposition: String?, canShow: Bool) -> ResponseAction {
        if let status, [204, 205, 304].contains(status) { return .show }
        let isSuccess = status.map { (200..<300).contains($0) } ?? true
        // The type is the part before any `;`, in any case, with spaces allowed around it.
        let type = disposition?.split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false).first
            .map { $0.trimmingCharacters(in: .whitespaces) } ?? ""
        let isFile = type.caseInsensitiveCompare("attachment") == .orderedSame || !canShow && isSuccess
        return isFile ? .download : .show
    }

    /// The page's name for the file, made safe to write: no folders, no hidden or empty
    /// names, and short enough for the file system, keeping the extension.
    static func fileName(_ suggested: String) -> String {
        let unsafe = CharacterSet(charactersIn: "/\\:").union(.controlCharacters)
        var name = suggested.components(separatedBy: unsafe).joined(separator: "-")
            .trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: ".")))
        let ext = (name as NSString).pathExtension
        let keepsExtension = !ext.isEmpty && ext.utf8.count <= 16
        if name.utf8.count > maxFileNameBytes {
            let suffix = keepsExtension ? "." + ext : ""
            let stem = keepsExtension ? (name as NSString).deletingPathExtension : name
            // Whole characters from the start, as many as fit: one pass, however long the name.
            var room = maxFileNameBytes - suffix.utf8.count
            name = String(stem.prefix { character in
                room -= character.utf8.count
                return room >= 0
            }) + suffix
        }
        return name.isEmpty ? "Download" : name
    }

    /// Well under the 255 bytes APFS allows.
    static let maxFileNameBytes = 200

    /// A file's name from its address, for the notice when it fails: the last part of an
    /// http or https path. A blob or data URL, or one with no path, has none.
    static func name(in url: URL?) -> String? {
        guard let url, ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
              !url.lastPathComponent.isEmpty, url.lastPathComponent != "/" else { return nil }
        return fileName(url.lastPathComponent)
    }

    /// `full`: stopped at `freeSpaceFloor`, so a retry would fail the same way.
    static func failedNotice(_ name: String?, full: Bool = false) -> String {
        let failed = name.map { "Couldn’t download \($0)" } ?? "Couldn’t download the file"
        return full ? failed + ". Your \(ConnectionCopy.device) is almost out of storage." : failed
    }
}

/// What WebKit would send past the node's proxy, blocked in every app view.
///
/// WebKit sends a load to the phone's loopback address or its own network address straight
/// out, past the node's proxy, which would refuse it. These rules block every load to a
/// loopback, private or link-local IP literal, in an app's frames and from its scripts alike,
/// so a page can't reach the phone itself or map what listens there. Tailnet addresses
/// (100.64.0.0/10 and Tailscale's fd7a:115c:a1e0::/48) are left to the proxy, which allows
/// only the node's peers, and names go through it as well. Release builds also block the name
/// localhost, in case WebKit sends it out as it does the loopback literals.
///
/// On iOS 26, WebKit also looks up the name in each `<link rel=dns-prefetch>` with the
/// phone's own DNS. It checks each hint, and each preconnect, against the rules as a ping, so a
/// rule blocking pings drops them, with `<a ping>` reports. Preconnects went through the proxy
/// anyway. Beacons aren't pings and still go.
@MainActor
enum ContentRules {
    /// Hosts as WebKit writes them in a URL: IPv4 in dotted decimal, IPv6 bracketed in
    /// compressed hex, an IPv4-mapped address as `::ffff:7f00:1`. A url-filter has no
    /// alternation, so each range needs its own pattern.
    static let blockedHosts = [
        "127\\.[0-9]+\\.[0-9]+\\.[0-9]+[:/]", "10\\.[0-9]+\\.[0-9]+\\.[0-9]+[:/]",
        "172\\.1[6-9]\\.[0-9]+\\.[0-9]+[:/]", "172\\.2[0-9]\\.[0-9]+\\.[0-9]+[:/]", "172\\.3[01]\\.[0-9]+\\.[0-9]+[:/]",
        "192\\.168\\.[0-9]+\\.[0-9]+[:/]", "169\\.254\\.[0-9]+\\.[0-9]+[:/]", "0\\.[0-9]+\\.[0-9]+\\.[0-9]+[:/]",
        "\\[::1?\\]",
        "\\[::ffff:7f[0-9a-f][0-9a-f]:[0-9a-f]+\\]", "\\[::ffff:a[0-9a-f][0-9a-f]:[0-9a-f]+\\]",
        "\\[::ffff:ac1[0-9a-f]:[0-9a-f]+\\]", "\\[::ffff:c0a8:[0-9a-f]+\\]", "\\[::ffff:a9fe:[0-9a-f]+\\]",
        "\\[::ffff:[0-9a-f]?[0-9a-f]?:[0-9a-f]+\\]",
        "\\[fe[89ab][0-9a-f]:", "\\[f[cd][0-9a-f][0-9a-f]:",
    ]
    /// localhost and its subdomains, blocked in release builds only: a debug build loads a
    /// local demo at localhost (`Routing.Route.direct`).
    static let localhostHosts = ["localhost\\.?[:/]", "[^/@]*\\.localhost\\.?[:/]"]
    #if DEBUG
    static let blocksLocalhost = false
    #else
    static let blocksLocalhost = true
    #endif
    /// Checked after the blocks, so Tailscale's range inside fc00::/7 stays open.
    static let allowedHosts = ["\\[fd7a:115c:a1e0:"]

    /// The host comes right after the scheme and any user info, so the same text in a path
    /// or query doesn't match.
    static func urlFilter(host: String) -> String { "^[a-z]+://([^/@]*@)?" + host }

    static func json(blockingLocalhost: Bool = blocksLocalhost) -> String {
        let blocked = blockedHosts + (blockingLocalhost ? localhostHosts : [])
        let rules: [[String: [String: Any]]] = blocked.map { ["trigger": ["url-filter": urlFilter(host: $0)], "action": ["type": "block"]] }
            + allowedHosts.map { ["trigger": ["url-filter": urlFilter(host: $0)], "action": ["type": "ignore-previous-rules"]] }
            + [["trigger": ["url-filter": ".*", "resource-type": ["ping"]], "action": ["type": "block"]]]
        return String(decoding: try! JSONSerialization.data(withJSONObject: rules), as: UTF8.self)
    }

    /// The list's name in WebKit's store (see `CopyContentRules.sweep`).
    nonisolated static let identifier = "content-rules"

    private static let compiled = Task { () -> WKContentRuleList? in
        do {
            return try await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: identifier,
                                                                                     encodedContentRuleList: json())
        } catch {
            Logger(subsystem: "com.snowyghost.ovenlight", category: "node")
                .error("content rules didn't compile: \(String(describing: error), privacy: .public)")
            return nil
        }
    }
    /// Adds the rules to a view before its first load. False if they couldn't be compiled:
    /// the view then loads nothing. A controller keeps one list per identifier, so adding
    /// it again, as each reload does, changes nothing.
    static func install(in view: WKWebView) async -> Bool {
        guard let list = await compiled.value else { return false }
        view.configuration.userContentController.add(list)
        return true
    }
}

/// Notes each touch on a page as it begins, and leaves the touch to the page.
final class TouchWatcher: UIGestureRecognizer {
    private let touched: () -> Void

    init(_ touched: @escaping () -> Void) {
        self.touched = touched
        super.init(target: nil, action: nil)
        cancelsTouchesInView = false
        delaysTouchesEnded = false
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        touched()
        state = .failed
    }
}
