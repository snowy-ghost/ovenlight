import Foundation
import Network

/// The plumbing Keep Warm's front proxy and copy server share: async waits on Network
/// connections, byte splicing, and the SOCKS5 wire format (RFC 1928, RFC 1929).
enum KeepWarmNetError: Error, Equatable {
    case closed
    case timedOut
    case socks(UInt8)
    case malformed(String)
}

/// Runs its block the first time only, from any thread.
final class Once: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false

    /// Runs `block` unless something already ran, and reports whether it did.
    @discardableResult
    func run(_ block: () -> Void) -> Bool {
        let first = lock.withLock {
            defer { done = true }
            return !done
        }
        if first { block() }
        return first
    }
}

extension NWListener {
    /// Starts listening and waits until it's ready. One that fails is cancelled: before it was
    /// ready this throws, and after, `failedLater` runs, as when iOS reclaims a suspended
    /// app's listener. One waiting on the network before it was ready fails too, rather than
    /// hold up every start after it.
    func start(on queue: DispatchQueue, failedLater: @escaping @Sendable () -> Void) async throws {
        let once = Once()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready:
                    once.run { continuation.resume() }
                case .failed(let error):
                    let later = !once.run { continuation.resume(throwing: error) }
                    self?.cancel()
                    if later { failedLater() }
                case .waiting(let error):
                    if once.run({ continuation.resume(throwing: error) }) { self?.cancel() }
                case .cancelled:
                    once.run { continuation.resume(throwing: KeepWarmNetError.closed) }
                default:
                    break
                }
            }
            start(queue: queue)
        }
    }
}

extension NWConnection {
    /// Starts the connection and waits until it's ready. A refused or failed connection, a
    /// cancelled one, or one not ready within `timeout`, throws, and the connection is
    /// cancelled.
    func start(on queue: DispatchQueue, timeout: TimeInterval) async throws {
        let once = Once()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready:
                    once.run { continuation.resume() }
                case .failed(let error), .waiting(let error):
                    once.run { continuation.resume(throwing: error) }
                    self?.cancel()
                case .cancelled:
                    once.run { continuation.resume(throwing: KeepWarmNetError.closed) }
                default:
                    break
                }
            }
            start(queue: queue)
            queue.asyncAfter(deadline: .now() + timeout) { [weak self] in
                if once.run({ continuation.resume(throwing: KeepWarmNetError.timedOut) }) { self?.cancel() }
            }
        }
    }

    /// Between 1 and `max` bytes. Throws once the other side has closed.
    func receive(atMost max: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            receive(minimumIncompleteLength: 1, maximumLength: max) { data, _, isComplete, error in
                if let data, !data.isEmpty {
                    continuation.resume(returning: data)
                } else if let error {
                    continuation.resume(throwing: error)
                } else if isComplete {
                    continuation.resume(throwing: KeepWarmNetError.closed)
                } else {
                    continuation.resume(returning: Data())
                }
            }
        }
    }

    func receive(exactly count: Int) async throws -> Data {
        var data = Data()
        while data.count < count {
            data.append(try await receive(atMost: count - data.count))
        }
        return data
    }

    /// Sends `data`. To end the connection after it, cancel it once this returns: a send
    /// that also closes the sending side can wait for the other side before it completes.
    func send(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            send(content: data, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            })
        }
    }

    /// The local port, once ready.
    var localPort: UInt16? {
        if case .hostPort(_, let port) = currentPath?.localEndpoint { return port.rawValue }
        return nil
    }

    /// The other side's port.
    var remotePort: UInt16? {
        if case .hostPort(_, let port) = endpoint { return port.rawValue }
        return nil
    }
}

/// Copies bytes both ways between two ready connections. Each side's end is passed on to
/// the other, and both are cancelled once both directions have ended, or at once on an
/// error. Then `ended` runs, once.
///
/// With `unanswered`, it also runs that when `a` sent and `b` sent nothing back for
/// `answerWait`, once a wait: a computer gone to sleep under a connection the page keeps
/// using, which fails no dial. A send that follows `b`'s own bytes within `replyWindow` answers
/// them (a pong, a flow-control update) and waits for nothing.
final class Splice: @unchecked Sendable {
    /// Shorter in tests.
    nonisolated(unsafe) static var answerWait: TimeInterval = 5
    static let replyWindow: TimeInterval = 1

    private let a: NWConnection
    private let b: NWConnection
    private let ended: @Sendable () -> Void
    private let unanswered: (@Sendable () -> Void)?
    private let lock = NSLock()
    private let once = Once()
    private var open = 2
    /// The wait under way, by number, the time `b` last sent, and whether either side has
    /// closed, after which nothing waits.
    private var waits = 0
    private var waitingFor: Int?
    private var heard = Date.distantPast
    private var over = false

    init(_ a: NWConnection, _ b: NWConnection, unanswered: (@Sendable () -> Void)? = nil, ended: @escaping @Sendable () -> Void = {}) {
        self.a = a
        self.b = b
        self.unanswered = unanswered
        self.ended = ended
    }

    /// `a` has just sent `b` bytes of its own, which wait for an answer too.
    func start() {
        waitForAnswer()
        pump(from: a, to: b)
        pump(from: b, to: a)
    }

    func cancel() {
        stopWaiting()
        a.cancel()
        b.cancel()
        once.run(ended)
    }

    /// `a` sent: the wait for `b` starts, unless one is under way or this answers `b`.
    private func waitForAnswer() {
        guard unanswered != nil else { return }
        let wait: Int? = lock.withLock {
            guard !over, waitingFor == nil, Date.now.timeIntervalSince(heard) >= Self.replyWindow else { return nil }
            waits += 1
            waitingFor = waits
            return waits
        }
        guard let wait else { return }
        DispatchQueue.global().asyncAfter(deadline: .now() + Self.answerWait) { [weak self] in
            guard let self else { return }
            let due = lock.withLock {
                guard self.waitingFor == wait else { return false }
                self.waitingFor = nil
                return true
            }
            if due { unanswered?() }
        }
    }

    /// `b` sent, or the splice is ending: the wait is over.
    private func stopWaiting(answered: Bool = false) {
        lock.withLock {
            if answered { heard = .now } else { over = true }
            waitingFor = nil
        }
    }

    private func pump(from source: NWConnection, to sink: NWConnection) {
        source.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [self] data, _, isComplete, error in
            if let data, !data.isEmpty {
                if source === a { waitForAnswer() } else { stopWaiting(answered: true) }
                sink.send(content: data, completion: .contentProcessed { [self] sendError in
                    if sendError != nil { return cancel() }
                    if isComplete { finish(sink) } else { pump(from: source, to: sink) }
                })
            } else if error != nil {
                cancel()
            } else if isComplete {
                finish(sink)
            } else {
                pump(from: source, to: sink)
            }
        }
    }

    private func finish(_ sink: NWConnection) {
        // Either side closing ends the wait: a close says nothing about the computer.
        stopWaiting()
        sink.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in })
        let both = lock.withLock {
            open -= 1
            return open == 0
        }
        if both { cancel() }
    }
}

/// SOCKS5, as far as a front proxy needs it: username and password auth, and CONNECT.
enum SOCKS5 {
    static let version: UInt8 = 5
    static let methodPassword: UInt8 = 2
    static let methodRefused: UInt8 = 0xFF
    static let commandConnect: UInt8 = 1

    /// Reply codes.
    enum Reply: UInt8 {
        case succeeded = 0
        case generalFailure = 1
        case notAllowed = 2
        case hostUnreachable = 4
        case connectionRefused = 5
        case commandNotSupported = 7
        case addressNotSupported = 8
    }

    /// Where a CONNECT goes: a name or an address, and a port.
    struct Target: Equatable {
        enum Address: Equatable {
            case name(String)
            case ipv4(Data)
            case ipv6(Data)
        }

        var address: Address
        var port: UInt16

        /// The name, lowercased and without a trailing dot, or the address as text.
        var host: String {
            switch address {
            case .name(let name): return Discovery.normalizedHost(name)
            case .ipv4(let bytes): return bytes.map(String.init).joined(separator: ".")
            case .ipv6(let bytes): return stride(from: 0, to: 16, by: 2).map { String(format: "%x", Int(bytes[$0]) << 8 | Int(bytes[$0 + 1])) }.joined(separator: ":")
            }
        }

        /// ATYP, DST.ADDR and DST.PORT, as a request carries them.
        var encoded: Data {
            var data = Data()
            switch address {
            case .name(let name):
                let bytes = Data(name.utf8)
                data.append(3)
                data.append(UInt8(bytes.count))
                data.append(bytes)
            case .ipv4(let bytes):
                data.append(1)
                data.append(bytes)
            case .ipv6(let bytes):
                data.append(4)
                data.append(bytes)
            }
            data.append(UInt8(port >> 8))
            data.append(UInt8(port & 0xFF))
            return data
        }
    }

    /// The reply a server sends, with an unspecified bound address.
    static func reply(_ code: Reply) -> Data {
        Data([version, code.rawValue, 0, 1, 0, 0, 0, 0, 0, 0])
    }

    /// The client's username and password request.
    static func credentials(username: String, password: String) -> Data {
        let user = Data(username.utf8), pass = Data(password.utf8)
        return Data([1, UInt8(user.count)]) + user + Data([UInt8(pass.count)]) + pass
    }

    /// Reads ATYP, DST.ADDR and DST.PORT from `connection`.
    static func readTarget(from connection: NWConnection) async throws -> Target {
        let type = try await connection.receive(exactly: 1)[0]
        let address: Target.Address
        switch type {
        case 1:
            address = .ipv4(try await connection.receive(exactly: 4))
        case 3:
            let length = Int(try await connection.receive(exactly: 1)[0])
            let bytes = try await connection.receive(exactly: length)
            guard length > 0, let name = String(data: bytes, encoding: .utf8) else { throw KeepWarmNetError.malformed("name") }
            address = .name(name)
        case 4:
            address = .ipv6(try await connection.receive(exactly: 16))
        default:
            throw KeepWarmNetError.socks(Reply.addressNotSupported.rawValue)
        }
        let port = try await connection.receive(exactly: 2)
        return Target(address: address, port: UInt16(port[0]) << 8 | UInt16(port[1]))
    }

    /// Opens a tunnel to `target` through the SOCKS5 server `connection` is connected to,
    /// with username and password auth. Throws the server's reply code when it refuses.
    static func connect(through connection: NWConnection, to target: Target, username: String, password: String) async throws {
        try await authenticate(through: connection, username: username, password: password)
        try await connection.send(Data([version, commandConnect, 0]) + target.encoded)
        let head = try await connection.receive(exactly: 3)
        guard head[0] == version else { throw KeepWarmNetError.malformed("reply") }
        _ = try await readTarget(from: connection) // the bound address, unused
        guard head[1] == Reply.succeeded.rawValue else { throw KeepWarmNetError.socks(head[1]) }
    }

    /// Greets the SOCKS5 server `connection` is connected to and signs in, with username and
    /// password auth. Throws when it refuses.
    static func authenticate(through connection: NWConnection, username: String, password: String) async throws {
        try await connection.send(Data([version, 1, methodPassword]))
        let method = try await connection.receive(exactly: 2)
        guard method[0] == version, method[1] == methodPassword else { throw KeepWarmNetError.malformed("method") }
        try await connection.send(credentials(username: username, password: password))
        let auth = try await connection.receive(exactly: 2)
        guard auth[1] == 0 else { throw KeepWarmNetError.socks(Reply.notAllowed.rawValue) }
    }
}

/// Compares secrets without leaking where they differ.
func constantTimeEqual(_ a: Data, _ b: Data) -> Bool {
    guard a.count == b.count else { return false }
    return zip(a, b).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) } == 0
}
