import Foundation
import Network
import os

/// The SOCKS5 proxy between a node's web views and the node. Every data store the node
/// carries goes through it instead of straight to TailscaleKit's proxy, so that Keep Warm
/// can send one view's connections to its app's host to that view's copy server and back,
/// and close them as it does: WebKit keeps using a connection after its store's proxy
/// changes, so changing the store's proxy alone would leave the page on the old path.
///
/// It listens on loopback with a credential of its own, so no other program on the iPhone
/// can use it to reach the tailnet, and passes only TLS, so no page reaches a tailnet host
/// in plain HTTP. Each data store presents the credential under a username of its own, so
/// the proxy knows which view a connection comes from: only a copy's own view reaches its
/// copy server, and every other view's connections to that host go to the node. With no
/// node running it refuses everything but copies.
final class FrontProxy: @unchecked Sendable {
    /// The node's own SOCKS5 proxy.
    struct Upstream: Equatable {
        var host: String
        var port: UInt16
        var username: String
        var password: String
    }

    private struct Tunnel {
        var store: UUID?
        var host = ""
        var toCopy = false
        var connections: [NWConnection] = []
    }

    /// Where a copy shows: its view's data store, and its app's host.
    private struct Route: Hashable {
        var store: UUID
        var host: String
    }

    private let queue = DispatchQueue(label: "com.snowyghost.ovenlight.front-proxy")
    private let lock = NSLock()
    private var listener: NWListener?
    private var port: UInt16?
    private var secret = (username: "", password: "")
    private var upstream: Upstream?
    private var copies: [Route: CopyServer] = [:]
    private var tunnels: [UUID: Tunnel] = [:]
    private static let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "keep-warm")

    static let handshakeTimeout: TimeInterval = 10

    /// The proxy for the data store the node keeps under `store`, its app's ID (see
    /// `MembershipNode.attach`), or nil until the proxy runs.
    func configuration(for store: UUID) -> ProxyConfiguration? {
        guard let (port, username, password) = proxy(for: store) else { return nil }
        let configuration = ProxyConfiguration(socksv5Proxy: .hostPort(host: .ipv4(.loopback), port: port))
        configuration.applyCredential(username: username, password: password)
        return configuration
    }

    /// The loopback port it listens on, while it does, and the credential a store's web views
    /// present to it, made anew with each listener: a store still set to the port of one iOS
    /// reclaimed can only hand a spent credential to whoever took that port. The secret is one
    /// for every store, and the username names the store.
    func proxy(for store: UUID) -> (port: NWEndpoint.Port, username: String, password: String)? {
        lock.withLock {
            guard let port = port.flatMap(NWEndpoint.Port.init(rawValue:)) else { return nil }
            return (port, secret.username + "." + store.uuidString, secret.password)
        }
    }

    var isRunning: Bool {
        lock.withLock {
            if case .ready = listener?.state { return true }
            return false
        }
    }

    private var starting: Task<Bool, Never>?
    /// Tests only: runs once the listener is ready, before a start publishes it.
    var afterListenerStart: (@Sendable () async -> Void)?
    /// Tests only: runs as a start begins, before it reads the epoch.
    var beforeStart: (@Sendable () async -> Void)?

    /// Runs when the listener fails after it started, as when iOS reclaims it, for the node
    /// to start it again and hand the stores the new configuration.
    var listenerFailed: (@Sendable () -> Void)? {
        get { lock.withLock { _listenerFailed } }
        set { lock.withLock { _listenerFailed = newValue } }
    }
    private var _listenerFailed: (@Sendable () -> Void)?

    /// What became of a store's call to a host through the node: whether the dial reached
    /// it, or a call on an open connection went unanswered (see `Splice`), for the page to
    /// say when its own calls stop reaching its computer. Calls to a copy say nothing, and
    /// neither do connections a cut closed, which the node changing or a copy closed.
    var calls: (@Sendable (_ store: UUID, _ host: String, _ reached: Bool) -> Void)? {
        get { lock.withLock { _calls } }
        set { lock.withLock { _calls = newValue } }
    }
    private var _calls: (@Sendable (UUID, String, Bool) -> Void)?

    /// Starts listening, unless it already is and answers. iOS can reclaim a suspended app's
    /// listener, and may say nothing of it: one that failed, or that no longer takes its own
    /// credential (see `answers`), is replaced, on a new port with a new credential, and the
    /// result says so, for the caller to hand the stores the new configuration. Callers at the
    /// same time share one start.
    @discardableResult
    func ensureRunning() async -> Bool {
        let task: Task<Bool, Never> = lock.withLock {
            if let starting { return starting }
            let task = Task { await self.start() }
            starting = task
            return task
        }
        let changed = await task.value
        lock.withLock { if starting == task { starting = nil } }
        return changed
    }

    /// Bumped by each `stop()`, for a start under way to see that one overtook it.
    private var epoch = 0

    private func start() async -> Bool {
        await beforeStart?()
        if isRunning {
            let asked = lock.withLock { epoch }
            if await answers() { return false }
            // A stop while it asked stands.
            guard lock.withLock({ epoch == asked }) else { return false }
            Self.log.notice("front proxy didn't answer, starting it again")
        }
        let started: Int = lock.withLock {
            listener?.cancel()
            listener = nil
            port = nil
            return epoch
        }
        cutAll()
        do {
            let parameters = NWParameters.tcp
            parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
            let listener = try NWListener(using: parameters)
            listener.newConnectionHandler = { [weak self] connection in
                Task { await self?.serve(connection) }
            }
            try await listener.start(on: queue) { [weak self] in self?.listenerFailed?() }
            await afterListenerStart?()
            let published = lock.withLock {
                guard epoch == started else { return false }
                self.listener = listener
                port = listener.port?.rawValue
                secret = (UUID().uuidString, UUID().uuidString)
                return true
            }
            if !published { listener.cancel() }
            return published
        } catch {
            Self.log.error("front proxy didn't start: \(String(describing: error), privacy: .public)")
            return false
        }
    }

    /// How long `answers` waits, and the node's own loopback check beside it as Ovenlight
    /// comes to the front (`MembershipNode.ensureRunning`).
    static let checkLimit: TimeInterval = 1.5

    /// Whether the port the stores are given takes a connection and the credential a store's
    /// views present, as a page's request would: a listener whose socket iOS reclaimed can
    /// still read as ready, and another listener may have taken its port since.
    private func answers() async -> Bool {
        guard let (port, username, password) = proxy(for: UUID()) else { return false }
        let connection = NWConnection(to: .hostPort(host: .ipv4(.loopback), port: port), using: .tcp)
        // Cancelling ends a receive still waiting.
        let limit = DispatchWorkItem { connection.cancel() }
        queue.asyncAfter(deadline: .now() + Self.checkLimit, execute: limit)
        defer {
            limit.cancel()
            connection.cancel()
        }
        do {
            try await connection.start(on: queue, timeout: Self.checkLimit)
            try await SOCKS5.authenticate(through: connection, username: username, password: password)
            return true
        } catch {
            return false
        }
    }

    #if DEBUG
    /// For tests: as when iOS reclaims the listener's socket while Ovenlight is suspended and
    /// no failure comes. Nothing listens on the port the stores hold, and the proxy still
    /// reads as running, its listener swapped for one on another port that nothing is given.
    /// With `holding`, that one is given out instead, as when iOS swallows a connection rather
    /// than refusing it: it takes each and never answers, and `holding` hears of each.
    func pretendReclaimed(holding: (@Sendable () -> Void)? = nil) async throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let stand = try NWListener(using: parameters)
        let held = Held()
        stand.newConnectionHandler = { [queue] connection in
            guard let holding else { return connection.cancel() }
            held.connections.append(connection)
            connection.start(queue: queue)
            holding()
        }
        try await stand.start(on: queue) {}
        let (reclaimed, port) = lock.withLock {
            defer {
                self.listener = stand
                if holding != nil { self.port = stand.port?.rawValue }
            }
            return (self.listener, self.port.flatMap(NWEndpoint.Port.init(rawValue:)))
        }
        reclaimed?.stateUpdateHandler = nil
        reclaimed?.cancel()
        // Until the port is closed.
        guard let port else { return }
        for _ in 0..<50 {
            let probe = NWConnection(to: .hostPort(host: .ipv4(.loopback), port: port), using: .tcp)
            defer { probe.cancel() }
            guard (try? await probe.start(on: queue, timeout: 1)) != nil else { return }
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    /// The connections a holding stand-in keeps open, touched only on `queue`.
    private final class Held: @unchecked Sendable {
        var connections: [NWConnection] = []
    }
    #endif

    /// Stops the proxy. A start that read the epoch before this ends with nothing listening; one
    /// that has yet to read it listens, for its caller to stop.
    func stop() {
        lock.withLock {
            epoch += 1
            listener?.cancel()
            listener = nil
            port = nil
        }
        cutAll()
    }

    deinit {
        listener?.cancel()
        tunnels.values.flatMap(\.connections).forEach { $0.cancel() }
    }

    /// Where live connections go: the node's proxy, or nowhere while no node runs. Every
    /// open connection but those to a copy closes.
    func setUpstream(_ upstream: Upstream?) {
        let changed = lock.withLock {
            defer { self.upstream = upstream }
            return self.upstream != upstream
        }
        if changed { cut { !$0.toCopy } }
    }

    /// Sends the connections of `store`'s views to `host` to its copy server, or back to the
    /// node with nil, and closes those open, so the page's next request takes the new path.
    /// Other stores' connections to `host` go to the node throughout.
    func route(_ host: String, for store: UUID, to server: CopyServer?) {
        let host = Discovery.normalizedHost(host)
        lock.withLock { copies[Route(store: store, host: host)] = server }
        cut { $0.store == store && $0.host == host }
    }

    private func cut(where doomed: (Tunnel) -> Bool) {
        let connections: [NWConnection] = lock.withLock {
            let ids = tunnels.filter { doomed($0.value) }.map(\.key)
            return ids.flatMap { tunnels.removeValue(forKey: $0)?.connections ?? [] }
        }
        connections.forEach { $0.cancel() }
    }

    private func cutAll() { cut { _ in true } }

    // MARK: Serving

    /// Holds a tunnel's connections, the client's from the start and the next leg once
    /// made, so that a cut, the watchdog or the tunnel's end closes them all.
    private func track(_ id: UUID, store: UUID? = nil, host: String? = nil, toCopy: Bool = false, _ connections: NWConnection...) -> Bool {
        lock.withLock {
            guard listener != nil else { return false }
            var tunnel = tunnels[id] ?? Tunnel()
            if let store { tunnel.store = store }
            if let host { tunnel.host = host }
            if toCopy { tunnel.toCopy = true }
            tunnel.connections += connections
            tunnels[id] = tunnel
            return true
        }
    }

    /// Closes a tunnel's connections and forgets it.
    private func untrack(_ id: UUID) {
        let connections = lock.withLock { tunnels.removeValue(forKey: id)?.connections ?? [] }
        connections.forEach { $0.cancel() }
    }

    private func serve(_ client: NWConnection) async {
        let id = UUID()
        guard track(id, client) else { return client.cancel() }
        // A tunnel not spliced in time goes whole: the handshake, the next leg's connect and
        // the client's first bytes all wait under this.
        let watchdog = DispatchWorkItem { [weak self] in self?.untrack(id) }
        queue.asyncAfter(deadline: .now() + Self.handshakeTimeout, execute: watchdog)
        defer { watchdog.cancel() }
        do {
            try await client.start(on: queue, timeout: Self.handshakeTimeout)
            let (store, target) = try await handshake(client)
            guard track(id, store: store, host: target.host) else { throw KeepWarmNetError.closed }
            let next: NWConnection
            var unanswered: (@Sendable () -> Void)?
            if let server = lock.withLock({ copies[Route(store: store, host: target.host)] }), target.port == 443 {
                next = try await connectToCopy(server, id: id)
            } else if let upstream = lock.withLock({ self.upstream }) {
                do {
                    next = try await connectThrough(upstream, to: target, id: id)
                } catch {
                    if lock.withLock({ tunnels[id] != nil }) { calls?(store, target.host, false) }
                    throw error
                }
                calls?(store, target.host, true)
                unanswered = { [weak self] in
                    guard let self, lock.withLock({ self.tunnels[id] != nil }) else { return }
                    calls?(store, target.host, false)
                }
            } else {
                calls?(store, target.host, false)
                throw KeepWarmNetError.socks(SOCKS5.Reply.connectionRefused.rawValue)
            }
            try await client.send(SOCKS5.reply(.succeeded))
            // Only TLS goes through, which starts with a handshake record, so no page reaches
            // a tailnet host in plain HTTP, on any port.
            let first = try await client.receive(atMost: 64 * 1024)
            guard first.first == 0x16 else { throw KeepWarmNetError.malformed("not TLS") }
            try await next.send(first)
            // A cut that came meanwhile already closed both, so there's nothing to splice.
            guard lock.withLock({ tunnels[id] != nil }) else { throw KeepWarmNetError.closed }
            watchdog.cancel()
            Splice(client, next, unanswered: unanswered) { [weak self] in self?.untrack(id) }.start()
        } catch {
            if case .socks(let code) = error as? KeepWarmNetError {
                try? await client.send(SOCKS5.reply(SOCKS5.Reply(rawValue: code) ?? .generalFailure))
            }
            untrack(id)
        }
    }

    /// Greeting, credential and CONNECT request, and the store the credential names.
    /// Anything but this proxy's credential and a CONNECT is refused.
    private func handshake(_ client: NWConnection) async throws -> (store: UUID, target: SOCKS5.Target) {
        let greeting = try await client.receive(exactly: 2)
        guard greeting[0] == SOCKS5.version else { throw KeepWarmNetError.malformed("version") }
        let methods = try await client.receive(exactly: Int(greeting[1]))
        guard methods.contains(SOCKS5.methodPassword) else {
            try await client.send(Data([SOCKS5.version, SOCKS5.methodRefused]))
            throw KeepWarmNetError.malformed("no password method")
        }
        try await client.send(Data([SOCKS5.version, SOCKS5.methodPassword]))
        let authVersion = try await client.receive(exactly: 2)
        let user = try await client.receive(exactly: Int(authVersion[1]))
        let passwordLength = try await client.receive(exactly: 1)
        let pass = try await client.receive(exactly: Int(passwordLength[0]))
        let expected = lock.withLock { secret }
        let prefix = Data((expected.username + ".").utf8)
        let store = user.count == prefix.count + 36 ? UUID(uuidString: String(decoding: user.suffix(36), as: UTF8.self)) : nil
        guard authVersion[0] == 1, let store, constantTimeEqual(Data(user.prefix(prefix.count)), prefix),
              constantTimeEqual(pass, Data(expected.password.utf8)) else {
            try await client.send(Data([1, 1]))
            throw KeepWarmNetError.malformed("credential")
        }
        try await client.send(Data([1, 0]))
        let request = try await client.receive(exactly: 3)
        guard request[0] == SOCKS5.version, request[1] == SOCKS5.commandConnect else {
            throw KeepWarmNetError.socks(SOCKS5.Reply.commandNotSupported.rawValue)
        }
        return (store, try await SOCKS5.readTarget(from: client))
    }

    private func connectToCopy(_ server: CopyServer, id: UUID) async throws -> NWConnection {
        let connection = NWConnection(to: server.endpoint, using: .tcp)
        guard track(id, toCopy: true, connection) else { throw KeepWarmNetError.closed }
        try await connection.start(on: queue, timeout: 5)
        guard let port = connection.localPort else { throw KeepWarmNetError.closed }
        server.expect(port: port)
        return connection
    }

    private func connectThrough(_ upstream: Upstream, to target: SOCKS5.Target, id: UUID) async throws -> NWConnection {
        guard let port = NWEndpoint.Port(rawValue: upstream.port) else { throw KeepWarmNetError.closed }
        let connection = NWConnection(to: .hostPort(host: NWEndpoint.Host(upstream.host), port: port), using: .tcp)
        guard track(id, connection) else { throw KeepWarmNetError.closed }
        try await connection.start(on: queue, timeout: 5)
        try await SOCKS5.connect(through: connection, to: target, username: upstream.username, password: upstream.password)
        return connection
    }
}
