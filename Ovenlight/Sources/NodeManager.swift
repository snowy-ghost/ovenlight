import Combine
import Foundation
import Network
import os
import TailscaleKit
import UIKit
import WebKit

/// Where one of Ovenlight's connections is: the owner's own tailnet, or a guest node in
/// someone else's. Drives the launcher's "connecting" state, the login prompt, and when
/// apps may load.
enum NodeState: Equatable {
    case idle
    case starting
    case needsLogin(URL)
    /// Registered, waiting for the network's owner to approve this iPhone.
    case awaitingApproval
    case connecting
    case ready
    case retrying(attempt: Int)
    case failed(String)

    var isBusy: Bool {
        switch self {
        case .starting, .connecting, .retrying: return true
        default: return false
        }
    }

    /// Up, with no computer answering yet: their side, not the phone's connection.
    var isRetrying: Bool {
        if case .retrying = self { return true }
        return false
    }

    /// Whether the sign-in sheet closes: the iPhone is approved, or the node failed. A tailnet
    /// that approves each new device keeps it open through the start between the sign-in and
    /// the approval, and the wait for approval, so the owner can carry on in Tailscale's pages.
    var endsSignIn: Bool {
        switch self {
        case .ready: return true
        case .failed: return !isStuck
        default: return false
        }
    }

    /// A start or stop is past its limit, which says nothing of the login, and may yet end.
    /// Only reopening Ovenlight is sure to get past it, so nothing offers to try again.
    var isStuck: Bool { self == .failed(ConnectionCopy.stuck) }

    /// Whether Settings offers Reconnect: at Off, and for a signed-in owner's node that's up or
    /// coming up, which can look ready and carry nothing. Not on the way in, where a restart
    /// would only set the sign-in back, and not stuck (see `isStuck`).
    func offersReconnect(signedIn: Bool) -> Bool {
        switch self {
        case .connecting, .retrying, .ready: return signedIn
        default: return isOff
        }
    }

    /// What Settings and a problem report call the state. A node Tailnet Lock keeps out runs and
    /// reaches nothing, so it isn't called connected (`TailnetStatus.isLockedOut`).
    func summary(lockedOut: Bool) -> String {
        switch self {
        case .idle: return "Off"
        case .starting, .connecting, .retrying: return "Connecting"
        case .needsLogin: return "Not Signed In"
        case .awaitingApproval: return "Needs Approval"
        case .ready: return lockedOut ? ConnectionCopy.lockedOut : "Connected"
        case .failed(let message): return message
        }
    }

    /// The node is down and nothing is bringing it up, so Settings offers to.
    var isOff: Bool {
        switch self {
        case .idle: return true
        case .failed: return !isStuck
        default: return false
        }
    }

    /// For the log, which is public: the sign-in link is left out, since whoever opens it
    /// first can sign the node in to their own account. A failure's message is the summary.
    var logDescription: String {
        switch self {
        case .needsLogin: return "needsLogin"
        case .failed: return "failed"
        default: return String(describing: self)
        }
    }
}

/// Inputs to the state machine: lifecycle calls, the node's backend state, and the
/// result of the reachability check that runs once the node is up.
enum NodeEvent: Equatable {
    case start
    case stop
    case backend(state: String, authURL: URL?)
    case reachable
    case unreachable
    case error(String)
}

enum NodeMachine {
    /// Checks after the node is up before Ovenlight stops waiting and lets apps report
    /// their own errors. The first WireGuard handshake after a restart is sometimes lost.
    static let maxRetries = 5

    static func next(_ state: NodeState, _ event: NodeEvent) -> NodeState {
        switch event {
        case .start:
            return .starting
        case .stop:
            return .idle
        case .error(let message):
            return .failed(message)
        case .reachable:
            switch state {
            case .connecting, .retrying, .ready: return .ready
            default: return state
            }
        case .unreachable:
            switch state {
            case .connecting: return .retrying(attempt: 1)
            case .retrying(let attempt): return attempt < maxRetries ? .retrying(attempt: attempt + 1) : .ready
            default: return state
            }
        case .backend(let backend, let authURL):
            switch backend {
            case "NeedsLogin":
                // No page, or one dropped as control took the login: none to offer again.
                if let authURL { return .needsLogin(authURL) }
                return .starting
            case "NeedsMachineAuth":
                return .awaitingApproval
            case "Running":
                switch state {
                case .ready, .retrying, .connecting: return state
                default: return .connecting
                }
            case "Stopped":
                return .failed(ConnectionCopy.stopped)
            default: // NoState, Starting
                switch state {
                case .needsLogin, .failed, .awaitingApproval: return .connecting
                default: return state
                }
            }
        }
    }
}

/// The parts of the node's status (ipnstate.Status JSON) Ovenlight uses.
struct TailnetStatus: Decodable, Equatable {
    struct Peer: Decodable, Equatable {
        var hostName: String
        var dnsName: String
        var os: String
        var online: Bool
        var userID: Int64
        /// ACL tags; a tagged node belongs to the tailnet, not to a user.
        var tags: [String]
        /// Tailscale's stable node ID, which a node made anew under the same name doesn't keep.
        var id: String

        enum CodingKeys: String, CodingKey {
            case hostName = "HostName", dnsName = "DNSName", os = "OS", online = "Online", userID = "UserID", tags = "Tags"
            case id = "ID"
        }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            hostName = try c.decodeIfPresent(String.self, forKey: .hostName) ?? ""
            dnsName = try c.decodeIfPresent(String.self, forKey: .dnsName) ?? ""
            os = try c.decodeIfPresent(String.self, forKey: .os) ?? ""
            online = try c.decodeIfPresent(Bool.self, forKey: .online) ?? false
            userID = try c.decodeIfPresent(Int64.self, forKey: .userID) ?? 0
            tags = try c.decodeIfPresent([String].self, forKey: .tags) ?? []
            id = try c.decodeIfPresent(String.self, forKey: .id) ?? ""
        }
    }

    struct User: Decodable, Equatable {
        var loginName: String
        var displayName: String

        enum CodingKeys: String, CodingKey { case loginName = "LoginName", displayName = "DisplayName" }
    }

    struct Tailnet: Decodable, Equatable {
        var name: String
        var magicDNSSuffix: String

        enum CodingKeys: String, CodingKey { case name = "Name", magicDNSSuffix = "MagicDNSSuffix" }
    }

    var backendState: String
    var authURL: String
    /// The node has a saved node key. Tailscale's core saves one only with the node's first
    /// network map, so a node signing in for the first time has none, even once control took
    /// the login. One that expired or was deleted is kept.
    var haveNodeKey: Bool
    var selfNode: Peer?
    var peers: [Peer]
    var users: [String: User]
    var tailnet: Tailnet?
    /// The node's health warnings, as Tailscale words them, sorted: it lists them in no fixed
    /// order, and a poll that changes nothing must be equal.
    var health: [String]

    enum CodingKeys: String, CodingKey {
        case backendState = "BackendState", authURL = "AuthURL", haveNodeKey = "HaveNodeKey", selfNode = "Self", peers = "Peer"
        case users = "User", tailnet = "CurrentTailnet", health = "Health"
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        backendState = try c.decodeIfPresent(String.self, forKey: .backendState) ?? "NoState"
        authURL = try c.decodeIfPresent(String.self, forKey: .authURL) ?? ""
        haveNodeKey = try c.decodeIfPresent(Bool.self, forKey: .haveNodeKey) ?? false
        selfNode = try c.decodeIfPresent(Peer.self, forKey: .selfNode)
        // In key order: a dictionary's order differs from one decode to the next, and the same
        // status must compare equal, or every poll would redraw.
        peers = try c.decodeIfPresent([String: Peer].self, forKey: .peers).map { $0.sorted { $0.key < $1.key }.map(\.value) } ?? []
        users = try c.decodeIfPresent([String: User].self, forKey: .users) ?? [:]
        tailnet = try c.decodeIfPresent(Tailnet.self, forKey: .tailnet)
        health = (try c.decodeIfPresent([String].self, forKey: .health) ?? []).sorted()
    }

    static func decode(_ data: Data) -> TailnetStatus? {
        try? JSONDecoder().decode(TailnetStatus.self, from: data.shallowJSON())
    }

    /// Tailnet Lock keeps this node out until the network's owner signs it: it runs, and nothing
    /// answers it. Tailscale's warning ends with its own link, which stays as the words before
    /// it change.
    var isLockedOut: Bool { health.contains { $0.hasSuffix("https://tailscale.com/s/locked-out") } }

    /// The signed-in account, for Settings.
    var account: User? {
        guard let id = selfNode?.userID else { return nil }
        return users[String(id)]
    }

    /// Past NoState and NeedsLogin: a sign-in under way is over from here.
    var pastSignIn: Bool { !["NoState", "NeedsLogin"].contains(backendState) }

    /// The node holds a login: past its sign-in, or naming its account, and owner mode is on
    /// (`NodeManager`'s "signedIn" watch). A renewal names the account all through NeedsLogin,
    /// since Tailscale's core keeps the old network map, so a sign-in ends only `pastSignIn`.
    var holdsLogin: Bool { pastSignIn || account != nil }

    /// NeedsLogin with no sign-in page. In Tailscale's core, control accepting a login drops the
    /// page while the state stays at NeedsLogin, with no account, until the node's first network
    /// map, so after a page this is a login that landed (`MembershipNode.loginLanded`). A node
    /// just started reads the same before it offers one.
    var needsLoginWithNoPage: Bool { backendState == "NeedsLogin" && authURL.isEmpty }

    var event: NodeEvent {
        .backend(state: backendState, authURL: authURL.isEmpty ? nil : URL(string: authURL))
    }
}

/// What a probe of one app through a node found.
enum Reach: Equatable {
    case reached
    /// The app's connector answered that this device isn't invited (a guest whose
    /// access ended, or one that hasn't claimed yet).
    case notInvited
    case unreachable
}

/// One embedded node, for one membership: the owner's own tailnet, or a guest device in
/// someone else's, made with TailscaleKit (no VPN). Web views for its apps reach it
/// through the node's loopback SOCKS5 proxy.
///
/// The node stays up across background. iOS can reclaim the loopback listener of a
/// suspended app, so every foreground checks it and starts a fresh node only if it is
/// dead. Login state persists in the membership's own directory in Application Support.
@MainActor
final class MembershipNode: ObservableObject {
    struct Settings {
        var controlURL: String
        /// Registers a node that has no login yet: a debug key for the owner, the invite's
        /// key for a guest that hasn't joined.
        var authKey: String?
        var hostName: String
    }

    let id: String
    var isOwner: Bool { id == Membership.ownerID }

    @Published private(set) var state: NodeState = .idle
    @Published private(set) var status: TailnetStatus? {
        didSet { follow(status) }
    }
    /// The owner's node offered a sign-in page since it last started, stopped or went past its
    /// sign-in (`TailnetStatus.pastSignIn`).
    private(set) var offeredPage = false
    /// A sign-in is in flight: the owner's node offered a page and isn't past its sign-in yet.
    /// Tailscale's core keeps the key it signs in with in memory only until the first network
    /// map, so closing the node now would throw away a login Tailscale took or is about to take.
    var signInInFlight: Bool { offeredPage }
    /// Control took the login on the page: the page went with no login held yet, and the node
    /// waits for its first network map (`TailnetStatus.needsLoginWithNoPage`), whichever
    /// screen opened the page. Its state is `.starting`, busy on every screen, until the map,
    /// or `.failed` past `landedGivesUpAfter`, and a restart then waits again instead
    /// (`restart`). Until the node is past its sign-in, starts or stops: the wait's failure
    /// keeps it, so Try Again waits again.
    private(set) var loginLanded = false
    /// Called as a login lands (`loginLanded`).
    var onLoginLanded: (@MainActor () -> Void)?
    /// How long a login that landed waits for its map before every screen says Couldn't Connect:
    /// the first screen's own limit.
    static var landedGivesUpAfter: Duration = SignInIntent.givesUpAfter
    private var landedWait: Task<Void, Never>?
    /// A foreground found the loopback listener dead during a sign-in in flight: the node is
    /// replaced once it is past its sign-in (`ensureRunning`).
    private var replaceWhenSignedIn = false

    /// Each status the owner's node reads: a page offered, a login that landed, or the node past
    /// its sign-in. A renewal's landed login names the old account, so the landing comes first.
    private func follow(_ status: TailnetStatus?) {
        guard isOwner, let status else { return }
        if !status.authURL.isEmpty {
            offeredPage = true
            endLanding()
        } else if offeredPage, status.needsLoginWithNoPage {
            guard !loginLanded else { return }
            loginLanded = true
            waitForMap()
            onLoginLanded?()
        } else if status.pastSignIn {
            offeredPage = false
            endLanding()
            if replaceWhenSignedIn {
                replaceWhenSignedIn = false
                Task { await ensureRunning() }
            }
        }
    }

    /// A login that landed, short of its wait's failure: a closing page waits it out.
    var isLanding: Bool {
        if case .failed = state { return false }
        return loginLanded
    }

    /// The landed login's wait, busy from now for `landedGivesUpAfter`.
    private func waitForMap() {
        log.notice("\(self.id, privacy: .private(mask: .hash)): login landed, waiting for the network map")
        move(to: .starting)
        landedWait?.cancel()
        landedWait = Task { [weak self] in
            try? await Task.sleep(for: Self.landedGivesUpAfter)
            guard !Task.isCancelled, let self, loginLanded else { return }
            move(to: .failed(ConnectionCopy.couldNotStart))
        }
    }

    private func endLanding() {
        loginLanded = false
        landedWait?.cancel()
        landedWait = nil
    }
    /// Apps found on the tailnet in the last reachability check (owner only).
    @Published private(set) var discovered: [DiscoveredApp] = []
    /// Whether each host answered its last probe; nil until the first one. Hosts whose
    /// machine is offline aren't probed, so they are missing here.
    @Published private(set) var answers: [String: Bool]?
    /// Each host's last word, from a look or a check, and when: kept apart from `answers`, so a
    /// check's miss counts (`missedLately`) while `answers` is nil.
    private var lastWord: [String: (missed: Bool, at: ContinuousClock.Instant)] = [:]
    /// How long a miss stays fresh (`missedLately`).
    nonisolated static let freshMiss: Duration = .seconds(90)
    /// A look came back with the node ready since it last started, whatever it found: one whose
    /// computers never answer (Tailscale, no connector yet) still counts.
    @Published private(set) var hasLooked = false
    /// The hosts that answered since the node last started, at a look, an app's check or a call
    /// from a page. Try Again restarts a ready node its app's host hasn't answered (`restartIfUnheard`),
    /// so a host on the public internet here changes nothing.
    private var heardHosts: Set<String> = []
    /// The auth key the node registered with, this launch of Ovenlight: set as it starts with
    /// no saved login, since tsnet ignores the key once its state holds one.
    private(set) var registeredWith: String?

    /// For a guest: the app hosts to probe, its apps and the invites being claimed.
    var guestHosts: () -> [String] = { [] }
    /// For a guest: the slug of each of its apps that has one, by normalized host (see `PeerAbsence`).
    var guestSlugs: () -> [String: String] = { [:] }
    /// For a guest: hosts whose connector said "not invited" in a probe.
    var onNotInvited: (Set<String>) -> Void = { _ in }
    /// For a guest: the names the app hosts that answered give their apps now.
    var onAppNames: ([String: String]) -> Void = { _ in }
    /// For a guest: the name the app hosts that answered call this phone's person now.
    var onGuestName: (String) -> Void = { _ in }
    /// For a guest: as each whoami answers, at a look or an opening (`canReach`), an app host that
    /// admitted it and the ID of the person it takes this phone for now (see `CopyStore.person(of:)`),
    /// with that person's name when the same answer gives one.
    var onPersonID: (_ host: String, _ id: String, _ name: String?) -> Void = { _, _, _ in }
    /// For a guest: the backend has needed a login for a few polls in a row.
    var onLoginLost: () -> Void = {}
    /// For a guest: app hosts gone from the node's peers for a few minutes (see `PeerAbsence`).
    var onPeersGone: (Set<String>) -> Void = { _ in }
    /// For the owner: the launcher's apps, whose discovered tiles count as found (see
    /// `Discovery.watchedHosts`).
    var launcherApps: () -> [WebApp] = { [] }
    /// Runs each time the node's look at its machines has answers (see `record`), once the
    /// look has made the node ready.
    var onAnswers: () -> Void = {}
    /// Runs after every look, with the hosts that answered it.
    var onLooked: (Set<String>) -> Void = { _ in }
    /// Runs with each status read, before any look the read leads to (see `NodePins`).
    var onStatus: (TailnetStatus) async -> Void = { _ in }

    /// What the node's web views go through (see `FrontProxy`): to the node, or to an
    /// app's Keep Warm copy.
    let front = FrontProxy()

    /// Nil once the membership is gone, so a late start can't bring back a node for it.
    private let settings: () -> Settings?
    private var node: TailscaleNode?
    private var loopback: TailscaleNode.LoopbackConfig?
    private var proxy: ProxyConfiguration?
    private var cachedSession: URLSession?
    private(set) var stores: [UUID: WKWebsiteDataStore] = [:]
    private(set) var pollTask: Task<Void, Never>?
    /// Whether the node's local API answers over the loopback listener (`loopbackIsAlive`);
    /// tests replace it.
    var askLoopback: (URLRequest) async -> Bool = { request in
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        guard let (_, response) = try? await session.data(for: request) else { return false }
        return (response as? HTTPURLResponse)?.statusCode == 200
    }
    /// Sends the logout request of `logOutAndForget`; tests replace it.
    var sendLogout: (URLRequest) async -> Void = { _ = try? await URLSession.shared.data(for: $0) }
    /// Closes a node; tests replace it.
    var closeNode: (TailscaleNode) async throws -> Void = { try await $0.close() }
    /// Brings a node up (`waitUntilUp`); tests replace it.
    var bringUp: (TailscaleNode) async throws -> Void = { try await $0.up() }
    /// The time, for `StaleNode`'s spacing; tests replace it.
    var now: () -> ContinuousClock.Instant = { .now }
    /// Whether Ovenlight is in front, for `StaleNode`: never while testing, unless the test says
    /// so.
    var isInFront: @MainActor () -> Bool = { !NodeManager.isRunningTests && UIApplication.shared.applicationState == .active }
    /// The node's `up()` under way, which every wait for it shares: each call holds a thread
    /// until the node runs, the key is refused or the node closes.
    private var pendingUp: (node: TailscaleNode, task: Task<Void, Error>)?
    /// A restart is under way, from the moment it's decided: a page's looks wait for the new node
    /// meanwhile, since one through the node being closed would only miss.
    private(set) var restarting = false
    /// How long a start or stop holds up its caller, and goes on before the state says it's stuck.
    var stepLimit: Duration = .seconds(20)
    /// The last start or stop. Each one waits for the one before, so two nodes never
    /// share a directory and a stop never races the start it follows.
    private var lifecycle: Task<Void, Never>?
    private var isCheckingHealth = false
    private var probedHosts: [String]?
    /// The last look Ovenlight made on its own. A pull doesn't move it, so pulling again and
    /// again can't put off the looks a guest's silence counts (`GuestSilence`).
    private(set) var lastProbe: Date?
    /// The next look comes a minute after the last: that one had a host that didn't answer, or
    /// something since asked for it (`lookSoon`).
    private(set) var lastProbeMissed = false
    /// Each host's looks in a row that missed it from its first (`Discovery.misses`).
    private var misses: [String: Int] = [:]
    private var loginLostPolls = 0
    private var absence = PeerAbsence()
    private var silence = GuestSilence()
    private var stale = StaleNode()
    /// Bumped on every start and stop so work from an older node can't touch the new one.
    private var generation = 0
    private let log: Logger

    init(id: String, settings: @escaping () -> Settings?) {
        self.id = id
        self.settings = settings
        log = Logger(subsystem: "com.snowyghost.ovenlight", category: id == Membership.ownerID ? "node" : "node.guest")
        front.listenerFailed = { [weak self] in
            Task { @MainActor in
                await self?.ensureFront()
            }
        }
        front.calls = { [weak self] store, host, reached in
            Task { @MainActor in
                if reached { self?.heardHosts.insert(Discovery.normalizedHost(host)) }
                WebViewPool.shared.called(store: store, host: host, reached: reached)
            }
        }
    }

    var isRunning: Bool { node != nil }

    /// See `TailnetStatus.isLockedOut`, as the last poll read it. A stop clears it with the status.
    var isLockedOut: Bool { status?.isLockedOut == true }
    var summary: String { state.summary(lockedOut: isLockedOut) }

    // MARK: Lifecycle

    /// Starts the node unless one is running, and replaces one whose loopback listener
    /// died while Ovenlight was suspended, and the front proxy likewise. Face ID prompts make
    /// the app briefly inactive without backgrounding it; a live node survives those and every
    /// other foreground. Never during a sign-in in flight (`signInInFlight`), which a person
    /// leaving for Mail or an authenticator app is often in: that node is replaced once it is
    /// past its sign-in. Its status reads go on meanwhile, since they don't use the listener.
    func ensureRunning() async {
        // Beside the node's check, so coming to the front waits no longer than that.
        async let front: Void = ensureFront()
        var replace = node == nil
        if node != nil, !isCheckingHealth {
            isCheckingHealth = true
            let alive = await loopbackIsAlive()
            isCheckingHealth = false
            if !alive, signInInFlight {
                log.notice("loopback \(self.loopback?.address ?? "?", privacy: .public) is dead, kept for the sign-in in flight")
                replaceWhenSignedIn = true
            } else if !alive {
                log.notice("loopback \(self.loopback?.address ?? "?", privacy: .public) is dead, restarting the node")
                await stop()
                replace = true
            }
        }
        await front
        if replace { await start() }
    }

    /// Starts the front proxy, or replaces one that stopped answering, and points every store
    /// at it, unless the node logs out or is forgotten: a view made then would go through the
    /// node on its way out. A logout that began while the start was under way stops it again.
    func ensureFront() async {
        guard !forgetting else { return }
        guard await front.ensureRunning() else { return }
        if forgetting { front.stop() } else { routeStores() }
    }

    /// Asks the node's local API over the loopback listener, the same one the web views'
    /// SOCKS5 proxy uses.
    private func loopbackIsAlive() async -> Bool {
        guard let request = localAPIRequest("status?peers=false", method: "GET", timeout: FrontProxy.checkLimit) else { return false }
        return await askLoopback(request)
    }

    private func localAPIRequest(_ path: String, method: String, timeout: TimeInterval) -> URLRequest? {
        guard let loopback, let url = URL(string: "http://\(loopback.address)/localapi/v0/\(path)") else { return nil }
        var request = URLRequest(url: url, timeoutInterval: timeout)
        request.httpMethod = method
        let credential = Data("tsnet:\(loopback.localAPIKey)".utf8).base64EncodedString()
        request.setValue("Basic \(credential)", forHTTPHeaderField: "Authorization")
        request.setValue("localapi", forHTTPHeaderField: "Sec-Tailscale")
        return request
    }

    /// Tries again, after a failure or from Reconnect. One at a time, so a second tap adds
    /// nothing to a restart under way. Never the owner's during a Sign Out, whose removals
    /// and logout go through the node it has. False when it refuses.
    /// A login that landed waits again instead (`loginLanded`).
    @discardableResult
    func restart() async -> Bool {
        guard mayRestart else { return false }
        if loginLanded {
            waitForMap()
            return true
        }
        restarting = true
        await restartNow()
        return true
    }

    private var mayRestart: Bool {
        !state.isStuck && !restarting && !forgetting && !(isOwner && NodeManager.signingOut)
    }

    /// A restart, once `restarting` is set.
    private func restartNow() async {
        defer { restarting = false }
        await stop()
        await start()
    }

    /// Try Again or Reload on a page (`WebCoordinator.reload`, `tryCallsAgain`): restarts a ready
    /// node that `host`, the page's app, hasn't answered since it started, with the phone online.
    /// One that came up while its computer slept can keep a path that stays dead after the
    /// computer wakes, and only a fresh start clears it. Decided at once, so the page's looks wait
    /// for the new node (`restarting`). True if it restarts. A second tap during the restart adds
    /// nothing.
    @discardableResult
    func restartIfUnheard(_ host: String) -> Bool {
        guard state == .ready, NetworkPath.shared.isSatisfied, !hasHeard(host), mayRestart, !loginLanded else { return false }
        restarting = true
        log.notice("\(self.id, privacy: .private(mask: .hash)): Try Again restarted the node, which its app's computer hadn't answered since it started")
        Task { await restartNow() }
        return true
    }

    private func hasHeard(_ host: String) -> Bool {
        #if DEBUG
        if pretendsAllHeard { return true }
        #endif
        return heardHosts.contains(Discovery.normalizedHost(host))
    }

    /// Starts the node unless it is running, after any start or stop under way, waiting for
    /// it for `limit`, or `stepLimit` if none.
    func start(within limit: Duration? = nil) async {
        await inOrder(within: limit ?? stepLimit) { [self] in
            guard !forgetting else { return }
            await ensureFront()
            guard node == nil, let settings = settings() else { return }
            generation += 1
            send(.start)
            await launch(settings, generation: generation)
        }
    }

    /// Stops the node, after any start or stop under way, waiting for it for `stepLimit`.
    func stop() async {
        generation += 1 // a start under way closes the node it opens and returns
        status = nil // so a wait on this node reads the next one's status, not this one's last
        await inOrder(within: stepLimit) { [self] in await close() }
    }

    /// A stop's step: the node closes, however long that takes.
    private func close() async {
        pollTask?.cancel()
        pollTask = nil
        // Cancelled, never invalidated: a fetch or probe holding it across an await can
        // still start a request, which fails with the node gone, where a request on an
        // invalidated session takes Ovenlight down.
        cachedSession?.getAllTasks { $0.forEach { $0.cancel() } }
        cachedSession = nil
        proxy = nil
        loopback = nil
        front.setUpstream(nil)
        routeStores()
        send(.stop)
        guard let node else { return }
        self.node = nil
        // close(), not down(): TailscaleKit's down() calls tailscale_up.
        log.notice("\(self.id, privacy: .private(mask: .hash)): closing the node")
        do { try await closeNode(node) } catch { log.error("close failed: \(String(describing: error), privacy: .private(mask: .hash))") }
        log.notice("\(self.id, privacy: .private(mask: .hash)): node closed")
    }

    /// Runs a start or stop after the one before. tsnet's close has no time limit, and only a
    /// new process can safely replace a node that won't close: while it lingers it can still
    /// hold the login's connection and write over the state, so nothing else opens that
    /// directory. Later steps keep their place behind it, running if it ever ends. Past
    /// `stuckAfter` (`stepLimit` if nil) the state says to reopen Ovenlight until the step ends,
    /// and past `limit` the caller goes on (nil waits however long it takes). Both clocks stop
    /// while the phone sleeps, and the step's while iOS suspends Ovenlight.
    private func inOrder(within limit: Duration?, stuckAfter: Duration? = nil, _ work: @escaping @MainActor () async -> Void) async {
        let previous = lifecycle
        let task = Task { @MainActor in
            await previous?.value
            let watch = Task {
                try await Self.wait(stuckAfter ?? stepLimit)
                // A step that ended as the last sleep did has cancelled this one.
                guard !Task.isCancelled else { return }
                send(.error(ConnectionCopy.stuck))
            }
            await work()
            watch.cancel()
            if state.isStuck { send(node == nil ? .stop : .start) }
        }
        lifecycle = task
        guard let limit else { return await task.value }
        _ = await FirstResult<Bool>.ended(task) { try? await Task.sleep(for: limit, clock: .suspending) }
    }

    /// Starts the node. `forLogout` is for one started only to log out: it takes no traffic, so
    /// it neither routes the front proxy and the web views to itself nor polls and looks, and a
    /// stop meanwhile, which waits for the logout's step, doesn't close it before the logout.
    private func launch(_ settings: Settings, generation current: Int, forLogout: Bool = false) async {
        var started: TailscaleNode?
        do {
            let directory = try NodeManager.makeStateDirectory(for: id)
            if NodeManager.hasNoLogin(in: directory) { registeredWith = settings.authKey }
            let config = Configuration(hostName: settings.hostName, path: directory.path, authKey: settings.authKey,
                                       controlURL: settings.controlURL, ephemeral: false)
            // tailscale_start returns once the node is running; login and connection
            // continue in the background and show up in the status polls.
            let node = try await Task.detached { try TailscaleNode(config: config, logger: GoLogSink()) }.value
            started = node
            guard forLogout || current == generation else { try? await node.close(); return }
            let loopback = try await node.loopback()
            guard forLogout || current == generation else { try? await node.close(); return }
            guard let ip = loopback.ip, let port = loopback.port.flatMap({ NWEndpoint.Port(rawValue: UInt16($0)) }) else {
                throw TailscaleError.invalidProxyAddress
            }
            let proxy = ProxyConfiguration(socksv5Proxy: .hostPort(host: .init(ip), port: port))
            proxy.applyCredential(username: "tsnet", password: loopback.proxyCredential)
            self.node = node
            self.loopback = loopback
            self.proxy = proxy
            cachedSession = nil
            loginLostPolls = 0
            absence = PeerAbsence()
            stale.reset()
            guard !forLogout else { return }
            // The front proxy goes on to the new node, closing what went through the old one,
            // and live data stores pick up the route without recreating their web views.
            front.setUpstream(.init(host: ip, port: port.rawValue, username: "tsnet", password: loopback.proxyCredential))
            routeStores()
            log.notice("\(self.id, privacy: .private(mask: .hash)): node started, loopback \(loopback.address, privacy: .public), proxy applied to \(self.stores.count) stores")
            pollTask = Task { [weak self] in await self?.poll(generation: current) }
        } catch {
            // One that started is closed here, as the guards close theirs, never by its deinit on the main actor.
            try? await started?.close()
            // Its words can name the control server.
            log.error("\(self.id, privacy: .private(mask: .hash)): node start failed: \(String(describing: error), privacy: .private(mask: .hash))")
            send(.error(ConnectionCopy.couldNotStart))
        }
    }

    /// Waits for the node to register and come up, which a guest's first join needs:
    /// `up()` reports an invite key the control server refused (used or expired), which
    /// the status never says.
    func waitUntilUp(timeout: Duration) async -> Result<Void, JoinError> {
        guard let node else { return .failure(.network) }
        let current = generation
        let outcome = FirstResult<Result<Void, JoinError>>()
        // A node closed or replaced meanwhile says nothing of the invite, whatever its wait
        // ended with: closing ends it with an error about the node's handle, already gone.
        let settle: @MainActor @Sendable (Result<Void, JoinError>) -> Void = { [weak self] result in
            outcome.offer(self?.generation == current && self?.node === node ? result : .failure(.canceled))
        }
        // tailscale_up returns once the node runs, the control server refuses the key, or the
        // node is closed.
        let up: Task<Void, Error>
        if let pending = pendingUp, pending.node === node {
            up = pending.task
        } else {
            let bringUp = bringUp
            up = Task { try await bringUp(node) }
            pendingUp = (node, up)
            Task { [weak self] in
                _ = await up.result
                if self?.pendingUp?.task == up { self?.pendingUp = nil }
            }
        }
        Task {
            do {
                try await up.value
                await settle(.success(()))
            } catch {
                await settle(.failure(JoinError(upError: error)))
            }
        }
        Task { [weak self] in
            var waited = Duration.zero
            while waited < timeout, !outcome.isSettled {
                try? await Task.sleep(for: .milliseconds(500))
                guard let self, self.generation == current else { return outcome.offer(.failure(.canceled)) }
                waited += .milliseconds(500)
            }
            outcome.offer(.failure(.network))
        }
        return await outcome.value
    }

    /// The MagicDNS suffix of the owner's tailnet: from the node's status, or as last seen,
    /// so an app opened before the node reports still routes through it. It goes with Sign
    /// Out and Stop Using My Own Computers. Nil for a guest.
    var magicDNSSuffixSeen: String? {
        guard isOwner else { return nil }
        if let suffix = status?.tailnet?.magicDNSSuffix, !suffix.isEmpty { return suffix }
        return UserDefaults.standard.string(forKey: Self.ownerSuffixKey)
    }

    static let ownerSuffixKey = "ownTailnetSuffix"

    /// Remembers the owner's tailnet (nil forgets it). A different one changes routes, so
    /// every view made for the old one goes.
    static func rememberOwnerSuffix(_ suffix: String?) {
        let defaults = UserDefaults.standard
        guard defaults.string(forKey: ownerSuffixKey) != suffix else { return }
        defaults.set(suffix, forKey: ownerSuffixKey)
        WebViewPool.shared.discardStaleRoutes()
    }

    /// The node's status, read from the node now rather than at the last poll.
    func currentStatus() async -> TailnetStatus? {
        #if DEBUG
        if let readNow { return readNow() }
        #endif
        guard let node, let data = try? await node.statusJSON() else { return nil }
        return TailnetStatus.decode(data)
    }

    /// From a `forget` on, or while the node logs out, so a start or restart meanwhile can't
    /// bring the node back over the state being deleted, or for a membership being removed.
    var forgetting: Bool { forgotten || loggingOut != nil }
    /// Set by `forget` until `startAfresh`.
    private var forgotten = false
    /// The logout under way, which another joins.
    private var loggingOut: Task<Void, Never>?

    /// Logs out and forgets for good: the node starts again only after `startAfresh`.
    func forget() async {
        forgotten = true
        await logOutAndForget()
    }

    /// Logs the node out of its network, closes it and deletes its state. The web views it
    /// carried go with it. A node that isn't running, but has a saved login, starts from it
    /// first, after any start under way, so the device doesn't stay listed on the network.
    /// Offline, the logout fails and the state goes anyway. It's one step, so a stop or start
    /// meanwhile waits for it, and it holds `forgetting` throughout. `untilStuck` waits only
    /// until the state says it's stuck, by the step's own clock or one ahead of it, and is
    /// false if it did.
    @discardableResult
    func logOutAndForget(untilStuck: Bool = false) async -> Bool {
        let task = loggingOut ?? startLogout()
        guard untilStuck else {
            await task.value
            return true
        }
        let states = $state.values
        return await FirstResult<Bool>.ended(task) { for await state in states where state.isStuck { return } }
    }

    /// Sleeps for `limit` in short sleeps, so a suspension with the phone awake counts as one of them.
    private static func wait(_ limit: Duration) async throws {
        let tick = min(limit, .milliseconds(500))
        var waited = Duration.zero
        while waited < limit {
            try await Task.sleep(for: tick, clock: .suspending)
            waited += tick
        }
    }

    /// A start and a close, each given a step's time, and the logout its 5 seconds.
    private var logoutStuckAfter: Duration { stepLimit * 2 + .seconds(5) }

    private func startLogout() -> Task<Void, Never> {
        let task = Task { [self] in
            WebViewPool.shared.discard(attachedTo: self)
            front.stop()
            await inOrder(within: nil, stuckAfter: logoutStuckAfter) { [self] in
                // One whose loopback died while Ovenlight was suspended starts again for the
                // logout, as `ensureRunning` replaces it.
                if node != nil, !(await loopbackIsAlive()) {
                    log.notice("\(self.id, privacy: .private(mask: .hash)): loopback is dead, starting the node again to log out")
                    await close()
                }
                if node == nil, !NodeManager.hasNoLogin(in: NodeManager.stateDirectory(for: id)), let settings = settings() {
                    generation += 1
                    await launch(settings, generation: generation, forLogout: true)
                }
                if let request = localAPIRequest("logout", method: "POST", timeout: 5) {
                    await sendLogout(request)
                }
                generation += 1
                status = nil
                await close()
                try? FileManager.default.removeItem(at: NodeManager.stateDirectory(for: id))
            }
            registeredWith = nil
            UserDefaults.standard.removeObject(forKey: onlineReportedKey)
            answers = nil
            lastWord = [:]
            hasLooked = false
            discovered = []
            misses = [:]
            loggingOut = nil
        }
        loggingOut = task
        return task
    }

    /// Ends a `forget`: the node may start again, and does now if `starting`.
    func startAfresh(starting: Bool) async {
        forgotten = false
        if starting { await start() }
    }

    // MARK: Status and reachability

    private func poll(generation current: Int) async {
        while !Task.isCancelled, current == generation, let node {
            if let data = try? await node.statusJSON(),
               let status = await Task.detached(operation: { TailnetStatus.decode(data) }).value, current == generation {
                // Polls repeat while nothing changes; only a change should redraw.
                if status != self.status {
                    self.status = status
                    if isOwner, let suffix = status.tailnet?.magicDNSSuffix, !suffix.isEmpty {
                        Self.rememberOwnerSuffix(suffix)
                    }
                }
                send(status.event)
                await checkStale(status)
                await onStatus(status)
                if isOwner {
                    watchOwnerLogin(status)
                } else {
                    watchLogin(status.backendState)
                    watchPeers(status)
                    if !onlineReported, GuestProbe.reportsOnline(status) { UserDefaults.standard.set(true, forKey: onlineReportedKey) }
                }
                if state == .connecting || state.isRetrying {
                    await checkReachability(generation: current)
                    continue
                }
                if state == .ready, Discovery.lookAgain(hostsChanged: probeHosts != probedHosts, lastLook: lastProbe, missed: lastProbeMissed,
                                                        wait: Discovery.missWait(misses, hosts: probedHosts ?? []), now: .now) {
                    await rediscover()
                }
            }
            // Quick while the node comes up, so an app opened at launch waits no longer than it
            // must, but not while the phone has no network to come up on. A wait for a login keeps
            // its once a second, which the login watches count in.
            let quick = (state == .starting || state == .connecting) && status?.backendState != "NeedsLogin"
                && NetworkPath.shared.isSatisfied
            let interval: Duration = state == .ready ? .seconds(10) : quick ? .milliseconds(250) : .seconds(1)
            try? await Task.sleep(for: interval)
        }
    }

    private func watchLogin(_ backend: String) {
        loginLostPolls = backend == "NeedsLogin" ? loginLostPolls + 1 : 0
        if loginLostPolls == 3 { onLoginLost() }
    }

    /// tsnet asks for a sign-in page only as the node starts, so an owner node whose key
    /// expires while it runs would wait at NeedsLogin with no page. After some polls like
    /// that it asks (`asksForSignInPage`), and the page shows up in the status as at first
    /// sign-in. Asking regenerates the key and starts the login over, so it's only for a node
    /// that has a key (`loginLostPolls`).
    private func watchOwnerLogin(_ status: TailnetStatus) {
        // A phone deleted from the account reads as NeedsLogin, as an expired key does, so it gets Sign In Again and nothing is wiped.
        loginLostPolls = Self.loginLostPolls(after: loginLostPolls, status, offered: offeredPage)
        guard Self.asksForSignInPage(atPoll: loginLostPolls),
              let request = localAPIRequest("login-interactive", method: "POST", timeout: 5) else { return }
        log.notice("owner: needs a login and has no sign-in page, asking for one")
        Task { _ = try? await URLSession.shared.data(for: request) }
    }

    /// Whether an owner node asks for a sign-in page at the `count`th poll in a row that found
    /// none: every ten, so an ask that failed, or whose page never came, goes again. Longer
    /// than a guest's count, since the first sign-in's own page can take a few seconds.
    static func asksForSignInPage(atPoll count: Int) -> Bool { count > 0 && count.isMultiple(of: 10) }

    /// The owner's polls in a row that found its node at NeedsLogin with no page and a key that
    /// expired or was deleted, `count` before this one. A node with no key has its first page
    /// under way, or a first login control took (`TailnetStatus.haveNodeKey`). After a page
    /// since the node started (`offered`), its login landed, an expired key's included, and
    /// asking for another page would drop it.
    static func loginLostPolls(after count: Int, _ status: TailnetStatus, offered: Bool) -> Int {
        status.needsLoginWithNoPage && status.haveNodeKey && !offered ? count + 1 : 0
    }

    /// Counts polls that found an app host missing from the peers of a connected node; any
    /// poll that can't tell starts the count over.
    private func watchPeers(_ status: TailnetStatus) {
        let hosts = Set(guestHosts().map(Discovery.normalizedHost))
        guard state == .ready, let absent = GuestProbe.absentHosts(hosts, in: status) else {
            absence = PeerAbsence()
            return
        }
        let gone = absence.record(absent, slugs: guestSlugs(), in: status)
        if !gone.isEmpty { onPeersGone(gone) }
    }

    private var probeHosts: [String] {
        isOwner ? Discovery.candidateHosts(in: status) : GuestProbe.hostsToProbe(guestHosts(), in: status, onlineReported: onlineReported)
    }

    /// The network lists this app's computer as offline. It may still answer (a peer can be
    /// listed offline for a moment while it works), so this never stops a probe.
    func isListedOffline(_ host: String) -> Bool {
        onlineReported && !Discovery.offlineHosts([host], in: status).isEmpty
    }

    /// Whether `app`'s tile shows its computer offline, by `NodeManager.isOffline`'s rule.
    func isOffline(_ app: WebApp, online: Bool) -> Bool {
        NodeManager.isOffline(host: app.host, hasConnector: app.hasConnector, nodeState: state, answers: answers,
                              listedOffline: isListedOffline(app.host), online: online)
    }

    /// Whether a peer's Online in the status can be believed: always for the owner, whose
    /// discovery has always read it, and for a guest once its network has listed a peer
    /// online (see `GuestProbe.reportsOnline`), remembered across launches.
    private var onlineReported: Bool { isOwner || UserDefaults.standard.bool(forKey: onlineReportedKey) }
    private var onlineReportedKey: String { "onlineReported.\(id)" }

    private func probe(_ hosts: [String], pulled: Bool = false, firstAnswer: @MainActor () -> Void = {}) async -> Discovery.Outcome {
        if !pulled { lastProbe = .now }
        // Read before the look, whose first answer makes a retrying node ready, and before
        // probedHosts takes these hosts.
        let retrying = state.isRetrying
        let arrived = Set(hosts).subtracting(probedHosts ?? [])
        // The hosts count as looked at even when none answers: they come back with a change
        // to the list, or in a minute, not every poll.
        probedHosts = hosts
        let outcome: Discovery.Outcome
        if isOwner {
            outcome = await Discovery.probe(hosts: hosts, session: session(), firstAnswer: firstAnswer)
        } else {
            let guest = await GuestProbe.probe(hosts: hosts, session: session(), firstAnswer: firstAnswer) { [weak self] in
                self?.onPersonID($0, $1, $2)
            }
            if !guest.notInvited.isEmpty { onNotInvited(guest.notInvited) }
            if !guest.appNames.isEmpty { onAppNames(guest.appNames) }
            if let user = guest.user { onGuestName(user) }
            outcome = guest.base
        }
        // An owner's laptop or TV without a connector never answers: only app hosts count.
        let watched = isOwner
            ? Discovery.watchedHosts(hosts, in: status, found: Set(discovered.map(\.host)), apps: launcherApps(), misses: misses)
            : Set(hosts)
        if isOwner {
            misses = Discovery.misses(misses, hosts: hosts, answered: outcome.answered, arrived: arrived, retrying: retrying, pulled: pulled)
        }
        lastProbeMissed = watched.contains { outcome.answered[$0] != true }
        stale.looked(answered: outcome.reachable)
        onLooked(Set(outcome.answered.filter(\.value).keys))
        return outcome
    }

    /// Once the node is up, probe the machines that might serve its apps. Any HTTP answer
    /// proves the path works; only connection-level failures (NSURLError -1000 through
    /// the SOCKS proxy, timeouts) count as "not yet" and are retried with backoff.
    private func checkReachability(generation current: Int) async {
        let hosts = probeHosts
        // The first answer proves the path: apps may load while the rest are still asked.
        let outcome = await probe(hosts) { [self] in if current == generation { send(.reachable) } }
        guard current == generation else { return }
        if !settle(outcome, probed: hosts), case .retrying(let attempt) = state {
            try? await Task.sleep(for: .seconds(min(0.5 * pow(2, Double(attempt - 1)), 4)))
        }
    }

    /// A look as the node comes up, taken in. Whether its path worked.
    private func settle(_ outcome: Discovery.Outcome, probed hosts: [String]) -> Bool {
        record(outcome, probed: hosts)
        if outcome.reachable || hosts.isEmpty {
            if isOwner, discovered != outcome.apps { discovered = outcome.apps }
            send(.reachable)
            onAnswers()
            looked()
            return true
        }
        send(.unreachable)
        // Out of retries with nobody answering: each probed computer counts as away, which dims
        // only the tiles of apps a connector serves (`NodeManager.isOffline`).
        if state == .ready { record(outcome, probed: hosts, noneAnswering: true) }
        if state == .ready, isOwner, discovered != outcome.apps { discovered = outcome.apps }
        looked()
        return false
    }

    private func looked() {
        if state == .ready, !hasLooked { hasLooked = true }
    }

    /// Looks again: newly published apps for the owner (pull to refresh), and for a guest
    /// whether its apps still answer and still admit it. `pulled`: the person pulled down.
    func rediscover(pulled: Bool = false) async {
        guard state == .ready else { return }
        let current = generation
        let hosts = probeHosts
        let outcome = await probe(hosts, pulled: pulled)
        guard current == generation else { return }
        record(outcome, probed: hosts)
        looked()
        if outcome.reachable, isOwner, discovered != outcome.apps { discovered = outcome.apps }
        if outcome.reachable || hosts.isEmpty { onAnswers() }
        // A phone with no network at all hears nothing from anyone: that look says nothing.
        guard !isOwner, NetworkPath.shared.isSatisfied, silence.record(probed: hosts, reachable: outcome.reachable, pulled: pulled) else { return }
        log.notice("\(self.id, privacy: .private(mask: .hash)): no app has answered for a while, restarting the node")
        Task { await restart() }
    }

    private func record(_ outcome: Discovery.Outcome, probed hosts: [String], noneAnswering: Bool = false) {
        // Only a working path, no machine online at all, or a node that settled with nobody
        // answering (`settle`) says anything about them.
        guard outcome.reachable || hosts.isEmpty || noneAnswering else { return }
        let answers = Dictionary(uniqueKeysWithValues: hosts.map { ($0, outcome.answered[$0] ?? false) })
        heard(answers)
        if answers != self.answers { self.answers = answers }
    }

    private func heard(_ answers: [String: Bool]) {
        let at = now()
        for (host, answered) in answers {
            lastWord[host] = (!answered, at)
            if answered { heardHosts.insert(host) }
        }
    }

    /// The host's last word, from a look or a check, was a miss under `freshMiss` ago.
    func missedLately(_ host: String) -> Bool {
        guard let last = lastWord[Discovery.normalizedHost(host)] else { return false }
        return last.missed && now() - last.at < Self.freshMiss
    }

    /// Checks that this app's host answers through the node's current proxy. Any HTTP
    /// response counts; only connection-level failures mean "not yet". A guest asks the
    /// connector who it is, so an ended share shows up as `.notInvited`.
    func canReach(_ app: WebApp) async -> Reach {
        guard state == .ready, let session = session() else { return .unreachable }
        let host = Discovery.normalizedHost(app.host)
        let reach: Reach
        if isOwner {
            guard let url = URL(string: OvenlightManifest.path, relativeTo: app.startURL)?.absoluteURL else { return .unreachable }
            reach = (try? await session.cappedData(from: url)) != nil ? .reached : .unreachable
        } else {
            let answer = await GuestProbe.whoami(host: host, session: session)
            if let id = answer.userID { onPersonID(host, id, answer.user) }
            reach = answer.reach
        }
        // A probe cut short says nothing about the host.
        guard !Task.isCancelled else { return .unreachable }
        // One that outlived its node's readiness records nothing, though its caller still hears it.
        guard state == .ready else { return reach }
        answers?[host] = reach != .unreachable
        heard([host: reach != .unreachable])
        // Look again in a minute, as after any look that missed a host.
        if reach == .unreachable { lookSoon() }
        return reach
    }

    /// Brings the next look a minute after the last, as after a look that missed a host. A check
    /// (`canReach`) whose host didn't answer calls it, and so does a send through the node whose
    /// answer is worth another try (`PushRegistration.mayGoAgain`), which the look sends again.
    func lookSoon() { lastProbeMissed = true }

    /// A ready node's poll: one out of its map poll for a minute, in front with a network, whose
    /// computers stopped answering restarts (see `StaleNode`).
    private func checkStale(_ status: TailnetStatus) async {
        let outOfMapPoll = state == .ready && status.backendState == "Running" && status.selfNode?.online == false
        let canHear = isInFront() && NetworkPath.shared.isSatisfied
        if stale.polled(outOfMapPoll: outOfMapPoll, canHear: canHear, now: now()) { Task { await restartStale() } }
        if stale.needsLook { await rediscover() }
    }

    /// Each time Ovenlight comes back to the front (see `StaleNode`).
    func cameToFront() { stale.reset() }

    /// Restarts a stale node, and logs what its status said as the restart began, so the next one
    /// shows whether the map poll had ended or the path to its computers had broken: each
    /// computer's relay and last handshake, names and relays hashed. A refused restart takes no
    /// turn.
    private func restartStale() async {
        let data = try? await node?.statusJSON(), read = Date.now
        let signs = data.flatMap { try? JSONDecoder().decode(StaleSigns.self, from: $0.shallowJSON()) }
        let hosts = probeHosts
        guard await restart() else { return }
        stale.restarted(now: now())
        log.notice("\(self.id, privacy: .private(mask: .hash)): stale, out of its map poll, restarted the node. In its map poll: \(signs?.me?.online ?? false, privacy: .public), health warnings: \(signs?.health?.count ?? 0, privacy: .public)")
        for host in hosts {
            let peer = signs?.peers?.values.first { Discovery.normalizedHost($0.dnsName ?? "") == host }
            let handshake = StaleSigns.age(of: peer?.lastHandshake, now: read).map { "\($0) s ago" } ?? "none"
            log.notice("\(self.id, privacy: .private(mask: .hash)): computer \(host, privacy: .private(mask: .hash)): relay \(peer?.relay ?? "-", privacy: .private(mask: .hash)), handshake \(handshake, privacy: .public)")
        }
    }

    #if DEBUG
    /// For tests: as if the node were up, checking apps through `session`, with `answers`
    /// from its last look and the next one on its usual schedule. Every host counts as heard since
    /// it started, unless `heardNothing`, when only those that did. Its other sessions go nowhere.
    func pretend(readyWith session: URLSession, answering answers: [String: Bool]? = nil, heardNothing: Bool = false) {
        cachedSession = session
        proxy = Self.closedProxy
        self.answers = answers
        lastWord = [:]
        pretendsAllHeard = !heardNothing
        heard(answers ?? [:])
        lastProbeMissed = false
        state = .ready
    }

    /// For tests: as `event` would move the node.
    func pretend(_ event: NodeEvent) { send(event) }

    /// For tests: the stale clocks (`StaleNode`), set and read.
    func pretend(stale: StaleNode) { self.stale = stale }
    var staleClocks: StaleNode { stale }

    /// For tests: a look as the node comes up came back with `outcome`.
    func pretend(looked outcome: Discovery.Outcome, probed hosts: [String]) { _ = settle(outcome, probed: hosts) }

    /// For tests: the tailnet as `status` lists it.
    func pretend(status: TailnetStatus?) { self.status = status }

    /// For tests: what `currentStatus` reads from the node now, nil for the node itself.
    func pretend(readNow: (() -> TailnetStatus?)?) { self.readNow = readNow }
    private var readNow: (() -> TailnetStatus?)?

    /// For tests: a poll that read `status`, as far as `StaleNode` goes.
    func pretend(polled status: TailnetStatus) async {
        self.status = status
        await checkStale(status)
    }

    /// For tests: a poll that read `status`, as far as `PeerAbsence` goes.
    func pretend(peersPolled status: TailnetStatus) {
        self.status = status
        watchPeers(status)
    }

    /// For tests: sessions made from now on go to `protocols`, and with nil, there are none.
    func pretend(sessionsThrough protocols: [AnyClass]?) {
        pretended = protocols
        proxy = protocols == nil ? nil : Self.closedProxy
    }

    private var pretended: [AnyClass]?
    /// For tests: every host has answered (`pretend(readyWith:)`), until the node next starts or stops.
    private var pretendsAllHeard = false
    #endif

    private func send(_ event: NodeEvent) {
        switch event {
        case .start, .stop:
            hasLooked = false
            heardHosts = []
            #if DEBUG
            pretendsAllHeard = false
            #endif
            // A probe the stop cut off isn't a miss of the next node's.
            lastWord = [:]
            offeredPage = false
            replaceWhenSignedIn = false
            endLanding()
        case .backend(state: "NeedsLogin", authURL: nil) where loginLanded:
            // The landed wait moves the state (`waitForMap`).
            return
        default: break
        }
        let next = NodeMachine.next(state, event)
        if case .failed = next { endLanding() }
        move(to: next)
    }

    private func move(to next: NodeState) {
        if next != state {
            log.notice("\(self.id, privacy: .private(mask: .hash)): state \(self.state.logDescription, privacy: .public) -> \(next.logDescription, privacy: .public)")
            state = next
        }
    }

    // MARK: Routing

    /// Routes this data store through the node, now and after every restart.
    func attach(_ store: WKWebsiteDataStore, for appID: UUID) {
        stores[appID] = store
        store.proxyConfigurations = [route(for: appID)]
    }

    /// The front proxy once it runs, which knows the store by its app's ID, and until then
    /// one that refuses every connection: a web view never reaches the node but through the
    /// front proxy, which passes only TLS.
    private func route(for appID: UUID) -> ProxyConfiguration { front.configuration(for: appID) ?? Self.closedProxy }

    private func routeStores() {
        for (appID, store) in stores { store.proxyConfigurations = [route(for: appID)] }
    }

    func detach(_ appID: UUID) {
        stores[appID] = nil
    }

    /// For a store that must go through a node that has no proxy yet (or is gone): it
    /// refuses every connection, where no proxy at all would load directly. Failover is
    /// off by default, so it never falls back.
    static let closedProxy = ProxyConfiguration(socksv5Proxy: .hostPort(host: .ipv4(.loopback), port: 1))

    /// A short-lived session through the node for quick checks and page metadata; nil
    /// until the node is up.
    func session() -> URLSession? {
        if let cachedSession { return cachedSession }
        guard let session = makeSession(timeout: 4, resource: 8) else { return nil }
        cachedSession = session
        return session
    }

    /// A session through the node with its own timeouts, for claims, admin calls and
    /// feedback uploads. The caller invalidates it.
    func makeSession(timeout: TimeInterval, resource: TimeInterval? = nil) -> URLSession? {
        guard let proxy else { return nil }
        let config = URLSessionConfiguration.ephemeral
        config.proxyConfigurations = [proxy]
        config.timeoutIntervalForRequest = timeout
        config.timeoutIntervalForResource = resource ?? timeout * 2
        config.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        #if DEBUG
        if let pretended { config.protocolClasses = pretended }
        #endif
        return URLSession(configuration: config, delegate: RedirectPolicy.shared, delegateQueue: nil)
    }

    /// A session through the node for Keep Warm's copy downloads: the connector may take half
    /// a minute to make a copy.
    func copySession() -> URLSession? { makeSession(timeout: 45, resource: 120) }
}

extension URLSession {
    /// Above the connector's 5 MiB for a feedback screenshot, the largest answer Ovenlight reads,
    /// as on Android.
    static let maxBody = 6 << 20

    /// `data(for:)` that gives up on a body past `limit`. URLSession inflates a compressed body
    /// as it reads, so a small answer could otherwise grow to gigabytes in Ovenlight.
    func cappedData(for request: URLRequest, limit: Int = maxBody) async throws -> (Data, URLResponse) {
        try await Self.capped(bytes(for: request), limit: limit)
    }

    func cappedData(from url: URL, limit: Int = maxBody) async throws -> (Data, URLResponse) {
        try await Self.capped(bytes(from: url), limit: limit)
    }

    /// The same, given up on after `within` however the bytes come: the session's timeout
    /// counts only the wait for each, so a byte now and then would hold it for hours.
    func cappedData(for request: URLRequest, limit: Int = maxBody, within: Duration) async throws -> (Data, URLResponse) {
        try await withThrowingTaskGroup(of: (Data, URLResponse)?.self) { group in
            group.addTask { try await self.cappedData(for: request, limit: limit) }
            group.addTask {
                try await Task.sleep(for: within)
                return nil
            }
            defer { group.cancelAll() }
            guard let answer = try await group.next() ?? nil else { throw URLError(.timedOut) }
            return answer
        }
    }

    private static func capped(_ answer: (AsyncBytes, URLResponse), limit: Int) async throws -> (Data, URLResponse) {
        var data = Data()
        for try await byte in answer.0 {
            guard data.count < limit else {
                answer.0.task.cancel()
                throw URLError(.dataLengthExceedsMaximum)
            }
            data.append(byte)
        }
        return (data, answer.1)
    }
}

/// iOS dials loopback, link-local and the phone's own addresses itself, past the node's proxy, so
/// a node session follows no redirect to an IP literal or a localhost name, which no app host is:
/// the 3xx is the answer.
final class RedirectPolicy: NSObject, URLSessionTaskDelegate, Sendable {
    static let shared = RedirectPolicy()

    /// A name goes to the proxy, but never in plain HTTP to a tailnet name
    /// (`NavigationPolicy.isPlainHTTPToTailnet`). An address is refused however it's written:
    /// `127.1`, `0x7f000001` and `::ffff:127.0.0.1` are loopback too, and so are localhost names.
    static func follows(_ url: URL?) -> Bool {
        let host = url?.host ?? ""
        return IPv4Address(host) == nil && IPv6Address(host) == nil && !NavigationPolicy.isLocalhostName(Discovery.normalizedHost(host))
            && !NavigationPolicy.isPlainHTTPToTailnet(url)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(Self.follows(request.url) ? request : nil)
    }
}

/// How a guest node checks its apps: `/__ovenlight/whoami` answers 200 for an admitted
/// guest and 403 `not_invited` for anyone else.
enum GuestProbe {
    struct Outcome {
        var base = Discovery.Outcome()
        var notInvited: Set<String> = []
        /// The app's name as each host that admitted the guest gives it now.
        var appNames: [String: String] = [:]
        /// What a host that admitted the guest calls its person now.
        var user: String?
    }

    /// `firstAnswer` as in `Discovery.probe`. `person` hears, as each answer comes in, a host that
    /// admitted the guest and the ID of the person it takes the guest for now, with the name it gives them.
    static func probe(hosts: [String], session: URLSession?, firstAnswer: @MainActor () -> Void,
                      person: @MainActor (_ host: String, _ id: String, _ name: String?) -> Void) async -> Outcome {
        guard let session, !hosts.isEmpty else { return Outcome() }
        return await withTaskGroup(of: (String, Reach, String?, String?, String?).self) { group in
            for host in hosts {
                group.addTask {
                    let answer = await whoami(host: host, session: session)
                    return (host, answer.reach, answer.appName, answer.user, answer.userID)
                }
            }
            var outcome = Outcome()
            for await (host, reach, appName, user, userID) in group {
                let answered = reach != .unreachable
                if answered, !outcome.base.reachable { await firstAnswer() }
                outcome.base.reachable = outcome.base.reachable || answered
                outcome.base.answered[host] = answered
                if reach == .notInvited { outcome.notInvited.insert(host) }
                if let appName { outcome.appNames[host] = appName }
                if let user { outcome.user = user }
                if let userID { await person(host, userID, user) }
            }
            return outcome
        }
    }

    /// The app hosts worth probing: not those whose computer the network lists as offline,
    /// which can't answer, once the network is known to report Online (`onlineReported`).
    /// Like the owner's offline machines, they are then missing from the answers, so their
    /// tiles show Offline at once.
    static func hostsToProbe(_ hosts: [String], in status: TailnetStatus?, onlineReported: Bool) -> [String] {
        let hosts = Set(hosts.map(Discovery.normalizedHost))
        guard onlineReported else { return hosts.sorted() }
        return hosts.subtracting(Discovery.offlineHosts(hosts, in: status)).sorted()
    }

    /// Whether the network tells this node its peers' Online state. A control server leaves
    /// it out for a node it doesn't tell, and the status then says offline for every peer,
    /// so a guest believes it only once it has listed a peer online.
    static func reportsOnline(_ status: TailnetStatus) -> Bool {
        status.peers.contains(where: \.online)
    }

    /// The answer, and the app's name and the person's, with their ID, when the connector
    /// admitted the guest: it says the app's as its claim does, so a tile can follow a rename,
    /// and the person's as it is now, after a move.
    static func whoami(host: String, session: URLSession) async -> (reach: Reach, appName: String?, user: String?, userID: String?) {
        guard let url = URL(string: "https://\(host)/__ovenlight/whoami"),
              let (data, response) = try? await session.cappedData(from: url),
              let http = response as? HTTPURLResponse else { return (.unreachable, nil, nil, nil) }
        let reach = classify(status: http.statusCode, header: http.value(forHTTPHeaderField: ConnectorError.header), body: data)
        guard http.statusCode == 200 else { return (reach, nil, nil, nil) }
        let said = said(data)
        return (reach, said.appName, said.user, said.userID)
    }

    private struct Whoami: Decodable { var role: String?; var appName: String?; var user: String?; var userId: String? }

    /// What whoami says: its `appName`, cleaned like a claim's, and for a guest, `user`, the
    /// person's name, cleaned like a claim's, and `userId`, their ID, which a rename keeps and
    /// a move changes.
    static func said(_ body: Data) -> (appName: String?, user: String?, userID: String?) {
        guard let answer = try? JSONDecoder().decode(Whoami.self, from: body.shallowJSON()) else { return (nil, nil, nil) }
        guard answer.role == "guest" else { return (InviteLink.label(answer.appName), nil, nil) }
        return (InviteLink.label(answer.appName), InviteLink.label(answer.user), answer.userId.flatMap { $0.isEmpty ? nil : $0 })
    }

    /// 403 `not_invited` ends the share for an unclaimed or removed guest; any other answer,
    /// even an error page that says "not invited" without the code, means the path works.
    static func classify(status: Int, header: String? = nil, body: Data) -> Reach {
        status == 403 && ConnectorError(header: header, body: body) == .notInvited ? .notInvited : .reached
    }

    /// The app hosts missing from a running node's peers. A node's peers are the nodes its
    /// network's policy lets it or them reach, offline ones included, so an app node leaves
    /// the list when the owner stops sharing that app with a guest who keeps another (the
    /// connector retags the guest's device), and stays in it while its machine is off. Nil
    /// when the list can't say: the node isn't running, or none of the hosts is in it, which
    /// is likelier a partial peer list than every share ended (that removes the device).
    static func absentHosts(_ hosts: Set<String>, in status: TailnetStatus) -> Set<String>? {
        guard status.backendState == "Running" else { return nil }
        let absent = hosts.subtracting(status.peers.map { Discovery.normalizedHost($0.dnsName) })
        return absent.count < hosts.count ? absent : nil
    }
}

/// Looks in a row at a guest's apps, about a minute apart, in which none answered though the
/// network listed some online. A running node never learns that the owner deleted its device
/// (control's refusals only back it off), but a restarted one finds it needs a login, which
/// ends the share (`onLoginLost`). So after a few silent looks the node restarts, then waits
/// twice as long before the next, up to an hour; any answer starts over.
struct GuestSilence {
    static let firstRestart = 3
    static let maxGap = 60
    private var looks = 0
    private var gap = firstRestart

    /// Records one look; true when the node should restart. A pull that hears nothing doesn't
    /// count: pulling again and again would restart the node sooner.
    mutating func record(probed hosts: [String], reachable: Bool, pulled: Bool = false) -> Bool {
        guard !reachable else {
            self = GuestSilence()
            return false
        }
        // Nothing listed online says nothing: the computers are asleep.
        guard !pulled, !hosts.isEmpty else { return false }
        looks += 1
        guard looks >= gap else { return false }
        looks = 0
        gap = min(gap * 2, Self.maxGap)
        return true
    }
}

/// Polls in a row that found each app host missing from a guest node's peers. A host
/// missing for `pollsToEnd` polls, a few minutes, is taken as no longer shared; one back in
/// the list starts over.
struct PeerAbsence {
    /// Three minutes at the connected node's poll interval.
    static let pollsToEnd = 18
    private var polls: [String: Int] = [:]

    /// Records one poll's missing hosts; returns those missing for `pollsToEnd` polls or
    /// more, every time, so a host skipped once (still being claimed) is caught later.
    mutating func record(_ absent: Set<String>) -> Set<String> {
        polls = Dictionary(uniqueKeysWithValues: absent.map { ($0, (polls[$0] ?? 0) + 1) })
        return Set(polls.filter { $0.value >= Self.pollsToEnd }.keys)
    }

    /// Records one poll as `record(_:)` does, taking as present each host whose app's tag
    /// (`slugs` gives each host's app) a peer in `status` carries. Renaming an app's node in
    /// Tailscale keeps its tag, which the guest's access grant points at, while removing the
    /// guest from the app retags their device, which takes every node with that tag out of its
    /// peers. A host with no slug goes by its name.
    mutating func record(_ absent: Set<String>, slugs: [String: String], in status: TailnetStatus) -> Set<String> {
        let tags = Set(status.peers.flatMap(\.tags))
        return record(absent.filter { host in slugs[host].map { !tags.contains(OvenlightTag.app($0)) } ?? true })
    }
}

/// The app node each push key was made for, by the Tailscale stable node ID its host was
/// listed under, from a loaded read of the node the app goes through. Every listed host is
/// pinned, keyed or not, so a key made later holds to the node listed before it. A pinned host
/// listed under another ID, keyed or not, is a node made anew (`replaced`): the old one's saved
/// state (a stolen computer's, say) may still hold the key's grant, and what the phone kept
/// from the old node may hold what that node served, so both go. A keyed host missing from
/// every loaded read for `hold` loses its key at the next one (`drop`), and a false drop heals
/// as a fresh key: listed again, the host is pinned at first sight and its next registration
/// makes the key. A host with a verdict keeps its pin until the caller has acted on it. Pins
/// are saved.
struct NodePins {
    enum Verdict: Equatable { case replaced(String), drop }
    struct Pin: Codable, Equatable {
        var id: String?
        var absentSince: Date?
    }
    static let hold: TimeInterval = 3600
    var pins: [String: Pin]

    /// The netmap has loaded: Running needs one, Ovenlight saves none (ts_omit_cachenetmap),
    /// each map poll's first is whole, and Online says the node is in its poll.
    static func isLoaded(_ status: TailnetStatus) -> Bool {
        status.backendState == "Running" && status.selfNode?.online == true
    }

    /// One read of the node the apps at `hosts` go through: those of them on its tailnet, and
    /// what each of the `keyed` ones needs.
    mutating func read(_ status: TailnetStatus, hosts: Set<String>, keyed: Set<String>, now: Date) -> (seen: Set<String>, verdicts: [String: Verdict]) {
        guard Self.isLoaded(status), let suffix = status.tailnet?.magicDNSSuffix else { return ([], [:]) }
        let listed = Dictionary(status.peers.map { (Discovery.normalizedHost($0.dnsName), $0.id) }) { _, last in last }
        let seen = hosts.filter { $0.hasSuffix("." + suffix) }
        var verdicts: [String: Verdict] = [:]
        for host in seen {
            if let id = listed[host] {
                // No ID tells nothing of which node it is.
                if id.isEmpty { continue }
                if let pinned = pins[host]?.id, pinned != id { verdicts[host] = .replaced(id) } else { pins[host] = Pin(id: id) }
                continue
            }
            guard keyed.contains(host) else { continue }
            // A clock set back starts the hold again from its time, so it never runs past an hour.
            let since = min(pins[host]?.absentSince ?? now, now)
            pins[host, default: Pin()].absentSince = since
            if now.timeIntervalSince(since) >= Self.hold { verdicts[host] = .drop }
        }
        return (seen, verdicts)
    }
}

/// A ready node out of its map poll whose computers stopped answering, which only a restart
/// cures: one whose poll ended and hasn't come back, leaving its computers listed as they were.
/// One whose computers still answer, as in an outage of Tailscale's coordination servers, keeps
/// working on the map it holds, and a restart would start it with none (Ovenlight saves no map),
/// so it is left alone. Nothing in the node's status tells a stuck node from a slow return, so
/// the restarts are bounded: a minute out of the poll, only while Ovenlight is in front with a
/// network (`canHear`), after a look since it left the poll that heard no computer, and one per
/// node every `spacing`, counted from a restart that ran.
struct StaleNode: Equatable {
    /// Polls in a row out of the map poll, a minute at the ready node's poll of 10 seconds.
    static let outOfPollLimit = 6
    static let spacing: Duration = .seconds(600)
    private var lastRestart: ContinuousClock.Instant?
    private var outOfPoll = 0
    /// Whether the last look since the node left its map poll heard a computer, nil before one.
    private var answered: Bool?

    /// Records a poll of a ready node; true when the node should restart.
    mutating func polled(outOfMapPoll: Bool, canHear: Bool, now: ContinuousClock.Instant) -> Bool {
        outOfPoll = outOfMapPoll && canHear ? outOfPoll + 1 : 0
        if outOfPoll == 0 { answered = nil }
        return outOfPoll >= Self.outOfPollLimit && answered == false && lastRestart.map { now - $0 >= Self.spacing } ?? true
    }

    /// Whether the node looks at its computers now: no look has since it left its map poll, and
    /// the next poll could restart it, so that poll knows whether they answer.
    var needsLook: Bool { outOfPoll >= Self.outOfPollLimit - 1 && answered == nil }

    /// The node looked at its computers, and `answered` says whether any did. Only a look while
    /// the node is out of its map poll counts.
    mutating func looked(answered: Bool) {
        if outOfPoll > 0 { self.answered = answered }
    }

    /// A restart `polled` asked for ran: the next waits `spacing`.
    mutating func restarted(now: ContinuousClock.Instant) { lastRestart = now }

    /// Ovenlight came back to the front, or the node started: the polls out of the map poll
    /// count again from none.
    mutating func reset() {
        outOfPoll = 0
        answered = nil
    }
}

/// The parts of the node's status a stale restart logs (see `StaleNode`).
struct StaleSigns: Decodable {
    struct Peer: Decodable {
        var dnsName: String?
        var online: Bool?
        var relay: String?
        var lastHandshake: String?

        enum CodingKeys: String, CodingKey { case dnsName = "DNSName", online = "Online", relay = "Relay", lastHandshake = "LastHandshake" }
    }

    var me: Peer?
    var health: [String]?
    var peers: [String: Peer]?

    enum CodingKeys: String, CodingKey { case me = "Self", health = "Health", peers = "Peer" }

    /// Whole seconds since a handshake as Go writes its time, nil for none (Go's zero time).
    static func age(of handshake: String?, now: Date) -> Int? {
        let whole = handshake?.replacingOccurrences(of: #"\.\d+"#, with: "", options: .regularExpression)
        guard let date = whole.flatMap(ISO8601DateFormatter().date(from:)), date.timeIntervalSince1970 > 0 else { return nil }
        return Int(now.timeIntervalSince(date))
    }
}

/// One tap from Connect My Computer, or the setup sheet's Sign In, to Tailscale's sign-in page:
/// owner mode on, then the node's first sign-in page opens by itself. Backing out (Cancel, Join
/// with Invite, or the page closed with no account signed in) undoes only what the tap turned
/// on, for this run (`NodeManager.backOut`). What to start is the caller's (`NodeManager.signIn`).
struct SignInIntent: Equatable {
    enum Phase: Equatable {
        case starting
        /// Past `slowAfter` with no page.
        case slow
        /// Past `givesUpAfter`, or the node failed: Try Again.
        case failed
    }

    enum Effect: Equatable { case none, turnOn, restart, turnOff }

    static let slowAfter: Duration = .seconds(8)
    static let givesUpAfter: Duration = .seconds(30)

    /// Set from the tap until the node's first sign-in page.
    private(set) var phase: Phase?
    private(set) var ownerWasEnabled = false
    private(set) var started: ContinuousClock.Instant?
    /// The page the node gave, until a screen takes it.
    private(set) var login: URL?
    /// The page is out, waiting for a screen or on one, until it closes.
    private(set) var pageOut = false
    /// Which page is out: a page that closes counts only while no newer one has opened.
    private(set) var page: UUID?
    /// Since `landed`, or a tap on a node whose login landed. Its failure is the node's wait's
    /// (`MembershipNode.landedGivesUpAfter`), the one clock: the attempt keeps its slow line.
    private(set) var landing = false

    var isPending: Bool { phase != nil }
    /// From the tap until signed in or backed out, for someone who had owner mode off.
    var holdsWelcome: Bool { (isPending || pageOut) && !ownerWasEnabled }

    /// The tap, or Try Again. A node already asking for a sign-in, one backed out of included,
    /// has that page out at once: it never starts over for a fresh one. On a node whose login
    /// `landed` it waits again, busy: the node holds the login in memory only, and a restart
    /// would throw it away. Another tap while it starts does nothing: VoiceOver can activate a
    /// button that ignores touches.
    mutating func start(ownerEnabled: Bool, state: NodeState, now: ContinuousClock.Instant, landed: Bool = false) -> Effect {
        if phase == .starting || phase == .slow { return .none }
        let retry = phase == .failed
        if phase == nil, !pageOut { ownerWasEnabled = ownerEnabled }
        let turnOn: Effect = ownerEnabled ? .none : .turnOn
        if case .needsLogin(let url) = state {
            open(url)
            return turnOn
        }
        phase = .starting
        started = now
        landing = landed
        guard ownerEnabled, !landed else { return turnOn }
        if retry { return .restart }
        if case .failed = state { return .restart }
        return .none
    }

    /// The owner's node moved on: from the tap, and while its page waits for a screen to take
    /// it (a sheet or an app went up first), so a page the node no longer asks for never opens.
    mutating func follow(_ state: NodeState) {
        guard isPending || login != nil else { return }
        switch state {
        case .needsLogin(let url): open(url)
        // Signed in already: nothing to open.
        case .ready, .awaitingApproval: self = SignInIntent()
        case .failed:
            phase = .failed
            // A login that landed, past its wait or failed: owner mode is on as if before the
            // tap, so the welcome lets go to the launcher's Couldn't Connect card.
            if landing { ownerWasEnabled = true }
            if login != nil { (login, pageOut, page) = (nil, false, nil) }
        default: break
        }
    }

    /// The node dropped the page it offered: control took the login, and the node waits for its
    /// first network map (`MembershipNode.loginLanded`). The tap's busy state comes back from
    /// `now`, with its slow line, until the node is past its sign-in (`NodeManager`) or its
    /// wait fails (`follow`). Closing the page meanwhile backs nothing out, and neither does the failure.
    mutating func landed(now: ContinuousClock.Instant) {
        guard pageOut, phase == nil else { return }
        phase = .starting
        started = now
        landing = true
    }

    /// The slow line, then the failure at `givesUpAfter`, except on a login that landed.
    mutating func tick(now: ContinuousClock.Instant) {
        guard let started, isPending, phase != .failed else { return }
        if now - started >= Self.givesUpAfter, !landing {
            phase = .failed
        } else if now - started >= Self.slowAfter {
            phase = .slow
        }
    }

    mutating func cancel(ownerEnabled: Bool) -> Effect {
        guard isPending || pageOut else { return .none }
        let undo = !ownerWasEnabled && ownerEnabled
        self = SignInIntent()
        return undo ? .turnOff : .none
    }

    mutating func take() -> URL? {
        defer { login = nil }
        return login
    }

    /// The page closed. Signed in, the tap's work is done; otherwise it backs out.
    /// `left`, the page that closed: only the latest one counts.
    mutating func pageLeft(_ left: UUID?, signedIn: Bool, ownerEnabled: Bool) -> Effect {
        guard pageOut, !isPending, left != nil, left == page else { return .none }
        if signedIn {
            self = SignInIntent()
            return .none
        }
        return cancel(ownerEnabled: ownerEnabled)
    }

    private mutating func open(_ url: URL) {
        phase = nil
        started = nil
        login = url
        pageOut = true
        page = UUID()
        landing = false
    }
}

/// Every membership's node: the owner's own tailnet (when the owner uses Ovenlight with their
/// own machines) and one guest node per owner whose invite this iPhone accepted.
@MainActor
final class NodeManager: ObservableObject {
    static let shared = NodeManager()

    let owner: MembershipNode
    @Published private(set) var guests: [String: MembershipNode] = [:]
    let memberships: MembershipStore

    /// The hosts a page can't send the Safari view to: Tailscale's, and any other control server
    /// the owner (a debug build) or a guest's network runs.
    var controlHosts: Set<String> {
        let custom = ([URL(string: Self.ownerControlURL)] + memberships.memberships.map { Optional($0.controlURL) }).compactMap { $0?.host }
        return InviteLink.tailscalePagesCantOpenHosts.union(custom.map(Discovery.normalizedHost))
    }

    /// The owner set Ovenlight up for their own machines. Until then no owner node starts and
    /// nothing mentions signing in, so a guest who only opens invites never sees it.
    @Published private(set) var ownerEnabled: Bool

    private var observers: [String: AnyCancellable] = [:]
    /// Gives each guest node its hooks (see `GuestManager`), the ones already made included.
    var configureGuest: (MembershipNode) -> Void = { _ in } {
        didSet { guests.values.forEach(configureGuest) }
    }

    private init() {
        memberships = MembershipStore()
        ownerEnabled = Self.debugAuthKey != nil || Self.savedOwnerMode()
        owner = MembershipNode(id: Membership.ownerID) {
            .init(controlURL: NodeManager.ownerControlURL, authKey: NodeManager.debugAuthKey, hostName: NodeManager.hostName)
        }
        observe(owner)
        observers["signIn"] = owner.$state.sink { [weak self] state in
            MainActor.assumeIsolated { self?.followSignIn(state) }
        }
        // A node that holds a login means owner mode is on, after a back-out too (`backOut`),
        // whose tap saved the switch on, but never during the person's own Sign Out, whose node
        // closes, or from a node that stopped, whose status is gone. A sign-in is over, whatever
        // its phase, only past NeedsLogin: a renewal names the old account all through it.
        observers["signedIn"] = owner.$status.sink { [weak self] status in
            MainActor.assumeIsolated {
                guard let self, let status, status.holdsLogin else { return }
                if self.ownerOffThisRun, !self.signingOut, !self.owner.forgetting {
                    self.ownerOffThisRun = false
                    self.ownerEnabled = true
                }
                if status.pastSignIn, self.signInIntent != SignInIntent() { self.endSignIn() }
            }
        }
        // The first screen's attempt shows the landed wait as its own busy state.
        owner.onLoginLanded = { [weak self] in
            guard let self else { return }
            signInIntent.landed(now: .now)
            if signInIntent.isPending { runSignInClock() }
        }
        observers["memberships"] = memberships.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }
        // Every membership has its node from the moment it's saved, so views only look nodes up.
        observers["guests"] = memberships.$memberships.sink { [weak self] memberships in
            MainActor.assumeIsolated { self?.addGuestNodes(for: memberships) }
        }
    }

    private func observe(_ node: MembershipNode) {
        observers[node.id] = node.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }
        node.onAnswers = { [weak self, weak node] in
            self?.refreshCopies()
            self?.registerForNotifications()
            // The owner's computers answer: a Pilot Light purchase goes to each that lacks one,
            // even when Ovenlight was launched cold.
            if node?.isOwner == true, let apps = self?.appsForCopies() {
                Task { await PilotLightStore.shared.computersAnswered(apps: apps) }
            }
        }
        node.onStatus = { [weak self, weak node] in if let self, let node { await self.followNodes(of: node, $0) } }
        node.onLooked = { [weak node] answered in
            guard let node else { return }
            // Apps whose computer didn't answer may have a newer copy in the mailbox.
            MailboxRefresh.afterLook(of: node, answered: answered)
            // A claim waiting for its computer goes on once the computer answers.
            if !node.isOwner { GuestManager.shared.resumeClaims(in: node.id, answered: answered) }
        }
    }

    /// The apps Ovenlight has, which the app hands over: `refreshCopies` keeps their copies
    /// fresh, and `registerForNotifications` registers for their notifications.
    var appsForCopies: () -> [WebApp] = { [] }
    /// The app open or opening, whose page brings its own copy as it loads (the app sets this).
    var openApp: () -> WebApp? = { nil }

    // MARK: The owner's own tailnet (what the launcher and Settings show)

    var state: NodeState { owner.state }
    var status: TailnetStatus? { owner.status }
    var summary: String { owner.summary }
    /// This iPhone as the tailnet lists it (see `deviceName(in:)`).
    var deviceName: String { Self.deviceName(in: owner.status) }
    var discovered: [DiscoveredApp] { owner.discovered }
    /// The owner's own machines (see `Discovery.ownersHosts`).
    var ownersHosts: Set<String> { Discovery.ownersHosts(in: owner.status) }
    /// The ones online now that could run a connector (see `Discovery.candidateHosts`).
    var ownersOnlineHosts: Set<String> { Set(Discovery.candidateHosts(in: owner.status)) }

    /// The owner can manage sharing: signed in and connected.
    var ownerIsConnected: Bool { ownerEnabled && owner.state == .ready }

    /// Owner mode is on and no account is signed in: the node asks for a login, or it has
    /// never been in a tailnet. A signed-in node has no status while it restarts, but its
    /// tailnet is remembered, so that doesn't count.
    var ownerHasNoAccount: Bool { ownerEnabled && !ownerSignedIn }

    /// Owner mode is on and an account is signed in: Settings' Sign Out and Pilot Light's
    /// page both read it.
    var ownerSignedIn: Bool {
        Self.ownerSignedIn(ownerEnabled: ownerEnabled, state: owner.state, hasAccount: status?.account != nil, tailnetSeen: owner.magicDNSSuffixSeen != nil)
    }

    static func ownerSignedIn(ownerEnabled: Bool, state: NodeState, hasAccount: Bool, tailnetSeen: Bool) -> Bool {
        guard ownerEnabled else { return false }
        if case .needsLogin = state { return false }
        return hasAccount || tailnetSeen
    }

    private static let ownerEnabledKey = "ownTailnetEnabled"

    /// Owner mode went off for this run of Ovenlight only (`backOut`): the saved switch stays on.
    private var ownerOffThisRun = false

    /// Owner mode as saved, read at launch and by a launch before the first unlock once it can
    /// read it. The switch on with no login saved (a tap whose sign-in never landed, or Settings'
    /// switch alone) goes off with the node's state, with no logout: it has nothing to log out.
    /// Before the first unlock the switch reads off, and a state file that can't be read counts
    /// as a login, so nothing goes then. A Sign Out left to finish is `finishSignOut`'s.
    static func savedOwnerMode(_ defaults: UserDefaults = .standard) -> Bool {
        guard defaults.bool(forKey: ownerEnabledKey) else { return false }
        let directory = stateDirectory(for: Membership.ownerID)
        guard !defaults.bool(forKey: signOutPendingKey), hasNoLogin(in: directory) else { return true }
        try? FileManager.default.removeItem(at: directory)
        defaults.removeObject(forKey: ownerEnabledKey)
        // A restored backup's, or a lost state folder's: this phone isn't signed in to it.
        defaults.removeObject(forKey: MembershipNode.ownerSuffixKey)
        return false
    }

    #if DEBUG
    /// For tests: owner mode on or off, saving nothing, with no back-out in this run.
    func pretend(ownerEnabled: Bool) {
        self.ownerEnabled = ownerEnabled
        ownerOffThisRun = false
    }
    #endif

    func enableOwner() {
        ownerOffThisRun = false
        // A fresh start of the owner's node comes up under a fresh name, since a Sign Out
        // before 1.1.0 left the old one behind. Never once its node has a login to start from,
        // or while a node backed out of still runs.
        if !ownerEnabled, !signingOut, !owner.isRunning, Self.hasNoLogin(in: Self.stateDirectory(for: Membership.ownerID)) {
            UserDefaults.standard.removeObject(forKey: Self.hostNameKey)
        }
        ownerEnabled = true
        guard signingOut else {
            UserDefaults.standard.set(true, forKey: Self.ownerEnabledKey)
            Task { await owner.ensureRunning() }
            return
        }
        // Only the Sign Out's end saves this and starts the node, so a force quit till then
        // still finishes it, and turns it on after. One left unfinished (Ovenlight launched
        // before the first unlock) finishes now, rather than the node starting its old login.
        UserDefaults.standard.set(true, forKey: Self.enableAfterSignOutKey)
        if signOut == nil { Task { await finishSignOut() } }
    }

    /// The owner's node is forgotten: the apps found on the owner's computers go too (the
    /// app sets this).
    var onOwnerForgotten: () async -> Void = {}

    /// Undoes `enableOwner`: Sign Out, and Stop Using My Own Computers before a sign-in. The
    /// owner's node logs out and is forgotten with its tailnet, the apps found on the owner's
    /// computers go with their data, and the launcher goes back to its welcome when nothing
    /// else is saved. Guest nodes are untouched.
    func disableOwner() async {
        ownerEnabled = false
        ownerOffThisRun = false
        endSignIn()
        UserDefaults.standard.removeObject(forKey: Self.enableAfterSignOutKey)
        // The mark goes first: a force quit between the two writes leaves it with owner mode
        // on, which the launch's `finishSignOut` ends off. Owner mode gone first would leave the
        // login with neither, which no launch finishes.
        UserDefaults.standard.set(true, forKey: Self.signOutPendingKey)
        UserDefaults.standard.removeObject(forKey: Self.ownerEnabledKey)
        await forgetOwner()
    }

    /// Use a Different Account, from the approval wait: a Sign Out with owner mode kept on, as
    /// Use My Own Computers tapped during one keeps it (`enableOwner`), so the owner's node
    /// starts afresh at the Connect card's sign-in rather than the welcome screen.
    func useDifferentAccount() async {
        // The marks in `disableOwner`'s order, the tap's between them: a force quit after the
        // first ends off, as a Sign Out cut short there does.
        ownerOffThisRun = false
        UserDefaults.standard.set(true, forKey: Self.signOutPendingKey)
        UserDefaults.standard.set(true, forKey: Self.enableAfterSignOutKey)
        UserDefaults.standard.removeObject(forKey: Self.ownerEnabledKey)
        await forgetOwner()
    }

    // MARK: One tap to Tailscale's sign-in

    /// Connect My Computer, or the setup sheet's Sign In, under way (`SignInIntent`).
    @Published private(set) var signInIntent = SignInIntent()
    /// From the tap until the node's first sign-in page: the welcome screen stays up meanwhile.
    var signInPending: Bool { signInIntent.isPending }
    /// Owner mode was on before the tap: backing out leaves it on.
    var ownerWasEnabled: Bool { signInIntent.ownerWasEnabled }
    /// The welcome screen stays, with no status pill or Connect card, from the tap until the
    /// person is signed in or backs out.
    var signInHoldsWelcome: Bool { signInIntent.holdsWelcome && ownerHasNoAccount }
    private var signInClock: Task<Void, Never>?

    /// Turns owner mode on and opens Tailscale's sign-in by itself as soon as the node has its
    /// page (`takeSignInLogin`). Again after a failure, Try Again: it starts a failed or idle
    /// node over, and waits again on one whose login landed. Settings' switch never comes here,
    /// so turning it on there opens nothing.
    func signIn() {
        let landed = owner.loginLanded
        // A tap while the attempt is busy does nothing (`SignInIntent.start`).
        let busy = signInIntent.phase == .starting || signInIntent.phase == .slow
        switch signInIntent.start(ownerEnabled: ownerEnabled, state: state, now: .now, landed: landed) {
        case .turnOn: enableOwner()
        case .restart: Task { await owner.restart() }
        case .none, .turnOff: break
        }
        // The node's wait again, busy for another `MembershipNode.landedGivesUpAfter`.
        if landed, !busy { Task { await owner.restart() } }
        runSignInClock()
    }

    /// The slow line, then the failure, from the attempt's start.
    private func runSignInClock() {
        signInClock?.cancel()
        guard signInPending else { return }
        signInClock = Task { [weak self] in
            for limit in [SignInIntent.slowAfter, SignInIntent.givesUpAfter] {
                guard let started = self?.signInIntent.started else { return }
                try? await Task.sleep(until: started + limit)
                guard !Task.isCancelled else { return }
                self?.signInIntent.tick(now: .now)
            }
        }
    }

    /// Cancel, Join with Invite tapped meanwhile, and the setup sheet going: undoes only what
    /// the tap turned on (`backOut`).
    func cancelSignIn() {
        let effect = signInIntent.cancel(ownerEnabled: ownerEnabled)
        signInClock?.cancel()
        if effect == .turnOff { backOut() }
    }

    /// The sign-in page the tap brought, for the screen that shows it; nil once one has taken it.
    func takeSignInLogin() -> URL? { signInIntent.take() }

    /// The sign-in page closed and its node settled (`TailscaleSheet.signInLeft`): with no
    /// account signed in, what the tap turned on goes, as with Cancel. A node past its sign-in
    /// counts as signed in before its first status names the account.
    func signInPageLeft(_ page: UUID?) {
        let signedIn = switch state {
        case .needsLogin, .idle, .failed: !ownerHasNoAccount
        default: true
        }
        let effect = signInIntent.pageLeft(page, signedIn: signedIn, ownerEnabled: ownerEnabled)
        if effect == .turnOff { backOut() }
    }

    /// Takes back the owner mode a sign-in's tap turned on, for this run only, closing nothing
    /// and saving nothing: the saved switch stays on, and the node runs on as it is. Tailscale's
    /// core keeps a login it took in memory until the node's first network map, so a node
    /// closed now could throw away a sign-in. One it lands turns owner mode back on (the
    /// "signedIn" watch), a new tap opens the same page (`SignInIntent.start`), and the next
    /// launch finds no login saved and turns the switch off (`savedOwnerMode`).
    private func backOut() {
        ownerEnabled = false
        ownerOffThisRun = true
        // A tap during a Sign Out waits for its end (`enableOwner`): backed out, it goes too.
        if signingOut { UserDefaults.standard.removeObject(forKey: Self.enableAfterSignOutKey) }
    }

    private func followSignIn(_ state: NodeState) {
        signInIntent.follow(state)
        if !signInIntent.isPending { signInClock?.cancel() }
    }

    private func endSignIn() {
        signInIntent = SignInIntent()
        signInClock?.cancel()
    }

    #if DEBUG
    /// For tests: a sign-in under way, as `signIn` leaves it, with nothing started.
    func pretend(signIn intent: SignInIntent) { signInIntent = intent }
    #endif

    /// Logs the owner's node out and forgets it, then the apps found on the owner's computers,
    /// and lets it start again: now if Use My Own Computers is on by then, since one tapped
    /// meanwhile couldn't start it during the forget. A later sign-in starts it otherwise. A
    /// call while one runs waits for it, and goes again if it marked a Sign Out after that one
    /// cleared its mark.
    private func forgetOwner() async {
        repeat {
            if signOut == nil {
                signOut = Task {
                    // Gone to the Home Screen meanwhile, Ovenlight has iOS's time to tell the
                    // computers and log out.
                    signOutTime = UIApplication.shared.beginBackgroundTask(withName: "Sign Out") { [weak self] in self?.endSignOutTime() }
                    await forgetOwnerSteps()
                    endSignOutTime()
                    signOut = nil
                }
            }
            await signOut?.value
        } while signingOut
    }

    private var signOut: Task<Void, Never>?
    /// The background time the Sign Out under way holds.
    private var signOutTime = UIBackgroundTaskIdentifier.invalid

    private func endSignOutTime() {
        guard signOutTime != .invalid else { return }
        UIApplication.shared.endBackgroundTask(signOutTime)
        signOutTime = .invalid
    }

    private func forgetOwnerSteps() async {
        // A Sign Out finished at launch finds the node down: it starts from its saved login, as
        // the logout would start it anyway, and the removals wait for it to come up.
        if !Self.hasNoLogin(in: Self.stateDirectory(for: Membership.ownerID)) { await owner.start() }
        // While the node still reaches the computers, which would otherwise go on notifying
        // this iPhone.
        await PushRegistration.shared.forgetOwnersApps(in: owner.launcherApps())
        await owner.forget()
        // Once the node has stopped, so no discovery from before can bring them back.
        MembershipNode.rememberOwnerSuffix(nil)
        // The next sign-in, on this tailnet or another, shows up under a new name.
        UserDefaults.standard.removeObject(forKey: Self.hostNameKey)
        await onOwnerForgotten()
        // Owner mode is on after a Sign Out only if it was tapped on during it, which a force
        // quit may have cut short: one cut short before owner mode went (`disableOwner`) ends off.
        ownerEnabled = UserDefaults.standard.bool(forKey: Self.enableAfterSignOutKey)
        if ownerEnabled {
            UserDefaults.standard.set(true, forKey: Self.ownerEnabledKey)
        } else {
            UserDefaults.standard.removeObject(forKey: Self.ownerEnabledKey)
        }
        // The mark goes first. With the tap gone first, a force quit between the two would leave
        // the mark to a launch that ends off and loses the tap.
        UserDefaults.standard.removeObject(forKey: Self.signOutPendingKey)
        UserDefaults.standard.removeObject(forKey: Self.enableAfterSignOutKey)
        await owner.startAfresh(starting: ownerEnabled)
    }

    /// From a Sign Out's start, before the computers are told to forget this iPhone, until it
    /// starts the node again, or for one left unfinished.
    static var signingOut: Bool { UserDefaults.standard.bool(forKey: signOutPendingKey) }
    var signingOut: Bool { Self.signingOut }

    /// Set from the start of a Sign Out to its end. Apps found before an earlier version's
    /// Sign Out, which kept them, have no such mark and stay.
    static let signOutPendingKey = "ownerSignOutPending"
    /// Use My Own Computers tapped during a Sign Out, for a launch that finishes the Sign Out
    /// after a force quit.
    static let enableAfterSignOutKey = "ownerEnableAfterSignOut"

    /// Finishes a Sign Out that Ovenlight quit during, at launch: the computers are told to
    /// forget this iPhone through the node its saved login brings back, then the owner's node
    /// state and the apps found on the owner's computers go. Before the first unlock the mark
    /// reads as unset, and the next launch finishes it.
    func finishSignOut() async {
        // Use My Own Computers tapped before this ran waits for its end (`enableOwner`).
        guard signingOut else { return }
        // Through the same steps as `disableOwner`: a saved login logs out too, so the device
        // doesn't stay listed.
        await forgetOwner()
    }

    // MARK: Lifecycle

    /// Whether a unit test host runs the app. Tests run Debug builds, so a release build has
    /// no such switch for its environment to turn.
    #if DEBUG
    nonisolated static var isRunningTests: Bool { ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil }
    #else
    nonisolated static var isRunningTests: Bool { false }
    #endif

    /// Brings every node up, checking each live one's listener (see `MembershipNode`), and
    /// reads the copies' stamps.
    /// `pulled`, a pull down on the launcher: the nodes' stale clocks run on, so pulling
    /// again and again doesn't put off the restart a stale node is owed.
    func didBecomeActive(pulled: Bool = false) async {
        if !pulled {
            owner.cameToFront()
            guests.values.forEach { $0.cameToFront() }
        }
        guard !Self.isRunningTests else { return }
        // A prewarmed launch before the first unlock after a restart reads no defaults, so the
        // Sign Out its `finishSignOut` couldn't see ends here, beside the guests' nodes. Its end
        // reads owner mode, and starts the owner's node if it's on. Owner mode a back-out turned
        // off for this run stays off.
        let finishing = signingOut
        if !finishing, !ownerEnabled, !ownerOffThisRun, Self.savedOwnerMode() { ownerEnabled = true }
        await withTaskGroup(of: Void.self) { group in
            // Read as the nodes start, for their first look, and again for a copy a launch
            // before the first unlock couldn't read.
            group.addTask { await self.warmCopies() }
            if finishing {
                if signOut == nil { group.addTask { await self.finishSignOut() } }
            } else if ownerEnabled {
                group.addTask { await self.owner.ensureRunning() }
            }
            for node in guests.values {
                group.addTask { await node.ensureRunning() }
            }
        }
    }

    /// Reads the copies' stamps off the main thread (see `CopyStore.warm`). When they found
    /// one, the tiles draw again, and a look that came back before the read brings its copy.
    private func warmCopies() async {
        guard await Task.detached(operation: { CopyStore.shared.warm() }).value else { return }
        objectWillChange.send()
        refreshCopies()
    }

    func rediscover(pulled: Bool = false) async {
        await withTaskGroup(of: Void.self) { group in
            group.addTask { await self.owner.rediscover(pulled: pulled) }
            for node in guests.values {
                group.addTask { await node.rediscover(pulled: pulled) }
            }
        }
    }

    // MARK: Guest nodes

    /// The node for a guest membership. Nil if there is no such membership (it was removed).
    func guestNode(_ membershipID: String) -> MembershipNode? {
        guests[membershipID]
    }

    /// Makes the node of each membership that has none, as memberships load and are added.
    private func addGuestNodes(for memberships: [Membership]) {
        for membershipID in memberships.map(\.id) where guests[membershipID] == nil {
            let node = MembershipNode(id: membershipID) { [weak self] in
                guard let membership = self?.memberships[membershipID] else { return nil }
                return .init(controlURL: membership.controlURL.absoluteString, authKey: membership.joinKey,
                             hostName: membership.hostName)
            }
            guests[membershipID] = node
            observe(node)
            configureGuest(node)
        }
    }

    /// Removals under way, so a second caller (Leave and the orphan sweep) waits for the first.
    private var removals: [String: Task<Void, Never>] = [:]

    /// Logs a guest node out, deletes its state and forgets the membership.
    func removeGuest(_ membershipID: String) async {
        if let removal = removals[membershipID] { return await removal.value }
        let removal = Task {
            if let node = guests[membershipID] {
                await node.forget()
            } else {
                try? FileManager.default.removeItem(at: Self.stateDirectory(for: membershipID))
            }
            guests[membershipID] = nil
            observers[membershipID] = nil
            memberships.delete(membershipID)
            removals[membershipID] = nil
        }
        removals[membershipID] = removal
        await removal.value
    }

    // MARK: Routing

    /// The node an app goes through: its guest membership's, the owner's for hosts on the
    /// owner's own tailnet, or none (refused, or localhost in a debug build).
    func node(for app: WebApp) -> MembershipNode? {
        Routing.node(for: app, owner: owner, ownerSuffix: owner.magicDNSSuffixSeen, guest: guestNode)
    }

    func route(for url: URL) -> Routing.Route {
        Routing.route(host: url.host ?? "", ownerSuffix: owner.magicDNSSuffixSeen)
    }

    /// A session for fetching the app's pages: through its node (nil until the node is
    /// up), the shared session for localhost in a debug build, and nil for a refused app.
    func session(for app: WebApp) -> URLSession? {
        if app.isShared { return node(for: app)?.session() }
        switch route(for: app.startURL) {
        case .tailnetNode: return owner.session()
        case .direct: return URLSession.shared
        case .refused: return nil
        }
    }

    /// A session for posting to an app (feedback), with its own timeouts, through the
    /// app's node, or directly for localhost in a debug build; nil for a shared app whose
    /// node is gone and for a refused app. The caller invalidates it.
    func uploadSession(for app: WebApp, timeout: TimeInterval) -> URLSession? {
        if let node = node(for: app) { return node.makeSession(timeout: timeout) }
        guard !app.isShared, route(for: app.startURL) == .direct else { return nil }
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeout
        return URLSession(configuration: config)
    }

    func detach(_ appID: UUID) {
        owner.detach(appID)
        for node in guests.values { node.detach(appID) }
    }

    /// Whether an app's tile shows its machine offline.
    func isOffline(_ app: WebApp) -> Bool {
        node(for: app)?.isOffline(app, online: NetworkPath.shared.isSatisfied) ?? false
    }

    /// Tiles only speak up when something is wrong: a machine that didn't answer the last
    /// probe, or wasn't online to be probed, or a phone with no network, which reaches none of
    /// them whatever the node last heard. Otherwise nothing before the node is ready (the
    /// launcher shows that) or before the first probe. A look asks a connector's port, so its
    /// answer, or silence, speaks only for apps a connector serves: one without dims only on a
    /// computer the network lists offline, and a refused tap shows Can't Reach on its own.
    nonisolated static func isOffline(host: String, hasConnector: Bool, nodeState: NodeState, answers: [String: Bool]?,
                                      listedOffline: Bool, online: Bool) -> Bool {
        guard online else { return true }
        guard nodeState == .ready else { return false }
        guard hasConnector else { return listedOffline }
        guard let answers else { return false }
        return answers[Discovery.normalizedHost(host)] != true
    }

    /// When an offline tile's app opens as its Keep Warm copy: when the copy was made. Asked
    /// only for offline tiles.
    func copyMade(of app: WebApp) -> Date? {
        KeepWarm.isAvailable(for: app) ? CopyStore.shared.stamp(for: app.dataStoreID)?.made : nil
    }

    /// Brings new copies of the apps whose computers answered the last look, when due, so a
    /// copy is as fresh as the last time Ovenlight was open, not only as the last time its
    /// app was. Each node's look runs as it starts and whenever Ovenlight comes to the
    /// front. Only apps that have a copy: the first comes from opening one. None for the app
    /// open or opening as the wait ends: its page brings its own as it loads and comes back on
    /// screen, and a fetch then would take its turn and miss what it loads. A copy built for
    /// anyone but the person its computer takes this iPhone for goes first: one whose drop a
    /// page still opening it put off (`dropCopy`).
    func refreshCopies() {
        for app in appsForCopies() where KeepWarm.isAvailable(for: app) {
            guard let stamp = CopyStore.shared.stamp(for: app.dataStoreID), let node = node(for: app), node.state == .ready,
                  node.answers?[Discovery.normalizedHost(app.host)] == true else { continue }
            if let person = CopyStore.shared.person(of: app.dataStoreID), person != stamp.person { dropCopy(of: app); continue }
            KeepWarmSession.refreshIfDue(app: app, makeSession: copySession(for: app, through: node), afterLook: true)
        }
    }

    /// `app`'s computer takes this iPhone for someone else now: `KeepWarmSession.dropCopy`. Whether
    /// that closed the page on screen.
    @discardableResult
    func dropCopy(of app: WebApp) -> Bool {
        guard let makeSession = copySession(for: app) else { return false }
        var closedOnScreen = false
        KeepWarmSession.dropCopy(of: app, close: { closedOnScreen = GuestManager.shared.closePages(of: [app]) },
                                 makeSession: makeSession)
        return closedOnScreen
    }

    /// A session for `app`'s copy through its node, nil for an app Keep Warm can't serve or one with no node.
    func copySession(for app: WebApp) -> (@MainActor () -> URLSession?)? {
        guard KeepWarm.isAvailable(for: app), let node = node(for: app) else { return nil }
        return copySession(for: app, through: node)
    }

    /// A session for `app`'s copy through `node`, none for the app open or opening: its page brings its own.
    private func copySession(for app: WebApp, through node: MembershipNode) -> @MainActor () -> URLSession? {
        { [weak self] in self?.openApp()?.dataStoreID == app.dataStoreID ? nil : node.copySession() }
    }

    /// Holds each app `node` serves to the app node its host was pinned to, at a read of its
    /// `status` (`NodePins`). The hosts a tapped notification may open the page of.
    @discardableResult
    func followNodes(of node: MembershipNode, _ status: TailnetStatus) async -> Set<String> {
        let apps = appsForCopies().filter { !$0.isStarter && self.node(for: $0) === node }
        return await PushRegistration.shared.followNodes(status, apps: apps, wipe: wipeForNode) {
            _ = GuestManager.shared.closePages(of: self.apps(at: $0))
        }
    }

    /// A tapped page's node answered that it's another (`WebCoordinator`): the host's node
    /// changed, and the app opens at its start page once what the phone kept from the old
    /// node is gone.
    func otherNode(of app: WebApp) async {
        await PushRegistration.shared.nodeChanged(app, to: nil, wipe: wipeForNode)
        PushRegistration.shared.router?.openNotification(host: app.host, path: nil, node: nil)
    }

    /// What the phone kept from `app`'s host's old app node goes (`PushRegistration.nodeChanged`):
    /// every page at the host closes, each app's store loses all but the page's own data
    /// (`replayable`), and the copies go, coming back from the new node at the next look, with
    /// the host's key made anew in between (`rekey`).
    private func wipeForNode(_ app: WebApp, rekey: () -> Void) async {
        let sharing = apps(at: [Discovery.normalizedHost(app.host)])
        _ = GuestManager.shared.closePages(of: sharing)
        for each in sharing {
            await WKWebsiteDataStore(forIdentifier: each.dataStoreID).removeData(ofTypes: Self.replayable, modifiedSince: .distantPast)
        }
        await KeepWarmSession.wipe(sharing, in: Mailbox.shared, close: { _ = GuestManager.shared.closePages(of: $0) },
                                   makeSession: copySession(for:), rekey: rekey)
    }

    /// Every app at `hosts`, each with pages of its own.
    private func apps(at hosts: Set<String>) -> [WebApp] {
        appsForCopies().filter { !$0.isStarter && hosts.contains(Discovery.normalizedHost($0.host)) }
    }

    /// What an app's store holds that an old node's pages could replay: everything but the
    /// page's own data, which its new node's pages read as before. A type a later iOS adds goes
    /// too.
    static var replayable: Set<String> {
        WKWebsiteDataStore.allWebsiteDataTypes().subtracting([
            WKWebsiteDataTypeCookies, WKWebsiteDataTypeSessionStorage, WKWebsiteDataTypeLocalStorage,
            WKWebsiteDataTypeIndexedDBDatabases, WKWebsiteDataTypeWebSQLDatabases, WKWebsiteDataTypeFileSystem,
        ])
    }

    /// Registers this iPhone for the notifications of each app whose computer answered the
    /// last look, when due (see PushRegistration).
    func registerForNotifications() {
        PushRegistration.shared.retryPending()
        for app in appsForCopies() where app.hasConnector {
            guard let node = node(for: app), node.state == .ready,
                  node.answers?[Discovery.normalizedHost(app.host)] == true else { continue }
            PushRegistration.shared.registerIfDue(app, node: node)
        }
    }

    // MARK: Configuration

    static func stateDirectory(for membershipID: String) -> URL {
        SavedJSON.directory.appendingPathComponent("tailscale/\(membershipID)", isDirectory: true)
    }

    /// Whether a node's saved state holds no login: no state file, or one with only the
    /// machine key. Anything else may be a login, and a file that can't be read counts too.
    nonisolated static func hasNoLogin(in directory: URL) -> Bool {
        let file = directory.appendingPathComponent("tailscaled.state")
        guard let data = try? Data(contentsOf: file) else { return !FileManager.default.fileExists(atPath: file.path) }
        guard let state = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return false }
        return Set(state.keys).isSubset(of: ["_machinekey"])
    }

    /// Creates the node's state directory, out of backups with the rest of Application Support
    /// (`SavedJSON.keepOutOfBackups`): node keys belong to this iPhone and must not come back on
    /// another. tsnet keeps its
    /// backend log files empty, but builds before 1.0.2 left lines in them, sign-in links
    /// included, so they go before the node starts.
    static func makeStateDirectory(for membershipID: String) throws -> URL {
        let directory = stateDirectory(for: membershipID)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        for name in ["tailscaled.log1.txt", "tailscaled.log2.txt"] {
            try? FileManager.default.removeItem(at: directory.appendingPathComponent(name))
        }
        return directory
    }

    /// The name the tailnet gave this node, which is the one it asked for (`hostName`)
    /// unless another device already has it; then the control server adds a suffix.
    static func deviceName(in status: TailnetStatus?) -> String {
        let assigned = status?.selfNode?.dnsName.split(separator: ".").first.map(String.init)
        return assigned.flatMap { $0.isEmpty ? nil : $0 } ?? hostName
    }

    /// The owner's node's name, chosen once so the device keeps it, until Sign Out. Guest nodes each
    /// have their own (`Membership.hostName`).
    static let hostNameKey = "tailnetHostName"
    static var hostName: String {
        if let name = UserDefaults.standard.string(forKey: hostNameKey) { return name }
        let name = Membership.randomHostName()
        UserDefaults.standard.set(name, forKey: hostNameKey)
        return name
    }

    nonisolated static var ownerControlURL: String {
        #if DEBUG
        // Local testing against Headscale: `-controlURL http://127.0.0.1:8080`.
        if let url = UserDefaults.standard.string(forKey: "controlURL") { return url }
        #endif
        return kDefaultControlURL
    }

    private static var debugAuthKey: String? {
        #if DEBUG
        // Local testing only: `-authKey <preauth key>` skips the interactive login.
        return UserDefaults.standard.string(forKey: "authKey")
        #else
        return nil
        #endif
    }
}

/// Whether the phone has any network path, as NWPathMonitor reports it. Without one an app
/// gives up opening at once (You're Offline) and tries again when one comes back, and a
/// guest's silent looks don't count.
@MainActor
final class NetworkPath: ObservableObject {
    static let shared = NetworkPath()

    /// True until the monitor's first report, which comes a moment after it starts.
    @Published private(set) var isSatisfied = true
    private let monitor = NWPathMonitor()

    private init() {
        monitor.pathUpdateHandler = { path in
            let satisfied = path.status == .satisfied
            MainActor.assumeIsolated {
                if NetworkPath.shared.isSatisfied != satisfied { NetworkPath.shared.isSatisfied = satisfied }
            }
        }
        monitor.start(queue: .main)
    }

    /// Returns once there is a path, or the task is cancelled.
    func satisfied() async {
        for await satisfied in $isSatisfied.values where satisfied { return }
    }

    #if DEBUG
    /// For tests: as if the monitor said so.
    func pretend(satisfied: Bool) { isSatisfied = satisfied }
    #endif
}

/// The first of several racing results; later offers are ignored.
final class FirstResult<Value: Sendable>: @unchecked Sendable {
    /// Whether `work` ends before `wait` does, which is cancelled once the work ends.
    static func ended(_ work: Task<Void, Never>, orAfter wait: @escaping @Sendable () async -> Void) async -> Bool where Value == Bool {
        let first = FirstResult<Bool>()
        Task { await work.value; first.offer(true) }
        let timer = Task {
            await wait()
            first.offer(false)
        }
        let won = await first.value
        timer.cancel()
        return won
    }

    private let lock = NSLock()
    private var result: Value?
    private var waiter: CheckedContinuation<Value, Never>?

    var isSettled: Bool { lock.withLock { result != nil } }

    func offer(_ value: Value) {
        let waiter: CheckedContinuation<Value, Never>? = lock.withLock {
            guard result == nil else { return nil }
            result = value
            defer { self.waiter = nil }
            return self.waiter
        }
        waiter?.resume(returning: value)
    }

    var value: Value {
        get async {
            await withCheckedContinuation { continuation in
                let ready: Value? = lock.withLock {
                    if let result { return result }
                    waiter = continuation
                    return nil
                }
                if let ready { continuation.resume(returning: ready) }
            }
        }
    }
}

/// Sends TailscaleKit's own log lines (its node handle's) to the unified log. With no log file
/// handle set, the Go side's lines aren't carried.
private final class GoLogSink: LogSink, @unchecked Sendable {
    let logFileHandle: Int32? = nil
    private let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "tailscale")

    func log(_ message: String) {
        log.debug("\(message, privacy: .public)")
    }
}
