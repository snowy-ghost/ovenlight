import Foundation
import Network
import os

/// An HTTP request's head, as the copy server reads it.
struct HTTPHead: Equatable {
    var method: String
    /// The request target as sent: path and query.
    var target: String
    var version: String
    /// Names lowercased, and repeated fields joined with commas.
    var headers: [String: String]

    static let maxSize = 64 * 1024

    /// Parses everything before the blank line that ends a head.
    static func parse(_ data: Data) -> HTTPHead? {
        guard let text = String(data: data, encoding: .utf8) else { return nil }
        let lines = text.components(separatedBy: "\r\n")
        let parts = lines[0].split(separator: " ", omittingEmptySubsequences: false)
        guard parts.count == 3, !parts[0].isEmpty, parts[1].hasPrefix("/"), parts[2].hasPrefix("HTTP/1.") else { return nil }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() where !line.isEmpty {
            guard let colon = line.firstIndex(of: ":") else { return nil }
            let name = line[..<colon].lowercased()
            let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            headers[name] = headers[name].map { "\($0), \(value)" } ?? value
        }
        return HTTPHead(method: String(parts[0]), target: String(parts[1]), version: String(parts[2]), headers: headers)
    }

    /// The connection ends after this request: HTTP/1.0, or `Connection: close`.
    var closes: Bool {
        version == "HTTP/1.0" || (headers["connection"]?.lowercased().split(separator: ",")
            .contains { $0.trimmingCharacters(in: .whitespaces) == "close" } ?? false)
    }
}

struct HTTPReply {
    var status: Int
    var headers: [(String, String)]
    var body: Data

    func header(_ name: String) -> String? {
        headers.first { $0.0.caseInsensitiveCompare(name) == .orderedSame }?.1
    }

    /// A 204 or 304 has no body, and gives no length: one sent anyway would read as the next answer.
    static func bodiless(_ status: Int) -> Bool { status == 204 || status == 304 }

    /// The status line's reason in HTTP's own words, never `HTTPURLResponse`'s, which are in
    /// the phone's language. A status not listed sends none, as HTTP allows.
    static func reason(_ status: Int) -> String {
        switch status {
        case 200: "OK"
        case 201: "Created"
        case 202: "Accepted"
        case 203: "Non-Authoritative Information"
        case 204: "No Content"
        case 205: "Reset Content"
        case 206: "Partial Content"
        case 300: "Multiple Choices"
        case 301: "Moved Permanently"
        case 302: "Found"
        case 303: "See Other"
        case 304: "Not Modified"
        case 307: "Temporary Redirect"
        case 308: "Permanent Redirect"
        case 404: "Not Found"
        case 421: "Misdirected Request"
        case 503: "Service Unavailable"
        default: ""
        }
    }

    /// The reply as sent: a HEAD's without its body.
    func encoded(head: Bool) -> Data {
        var text = "HTTP/1.1 \(status) \(Self.reason(status))\r\n"
        for (name, value) in headers { text += "\(name): \(value)\r\n" }
        if Self.bodiless(status) { return Data((text + "\r\n").utf8) }
        text += "Content-Length: \(body.count)\r\n"
        return Data((text + "\r\n").utf8) + (head ? Data() : body)
    }
}

/// What a copy answers. Reads come from the copy. A script's write or a WebSocket gets a
/// 503 that says the app is a copy, and a form's write a 204, which leaves the page as it
/// was. `whoami` answers as the connector did, with when the copy was made. Anything not
/// in the copy gets a 404, a short page for a navigation. Every answer says `no-store`, so
/// nothing from a copy stays in WebKit's cache for the live app.
struct CopyResponder {
    let host: String
    let appName: String
    /// The start page's request target, which the copy always holds.
    let start: String
    let copy: CopyStore.Copy

    /// The `Ovenlight-Copy` header on every answer: when the copy was made.
    var made: String { ISO8601DateFormatter().string(from: copy.manifest.made) }

    func reply(to head: HTTPHead) -> HTTPReply {
        let host = Discovery.normalizedHost(head.headers["host"].map { $0.hasSuffix(":443") ? String($0.dropLast(4)) : $0 } ?? "")
        guard host == self.host else {
            return text(421, code: "bad_request", "Use this app’s address.")
        }
        // A navigation, as the browser says, not a script that asks for HTML, as Turbo and
        // Inertia do: a script must see its write fail.
        let navigation = head.headers["sec-fetch-mode"].map { $0 == "navigate" }
            ?? (head.headers["sec-fetch-dest"] == "document" || head.headers["accept"]?.contains("text/html") == true)
        guard head.method == "GET" || head.method == "HEAD" else {
            return navigation ? notSaved()
                : json(503, code: "read_only", "This is a saved copy of \(appName), which doesn’t save changes. Make them once \(appName) is live again.")
        }
        if head.headers["upgrade"] != nil {
            return json(503, code: "unavailable", "This is a copy of \(appName), and a copy can’t keep a connection open.")
        }
        let target = KeepWarm.target(head.target)
        // By its path, as the connector answers it.
        if target.prefix(while: { $0 != "?" }) == "/__ovenlight/whoami" {
            var whoami = copy.whoami
            whoami["copy"] = ["at": made]
            let body = (try? JSONSerialization.data(withJSONObject: whoami, options: [.sortedKeys])) ?? Data("{}".utf8)
            return HTTPReply(status: 200, headers: common(type: "application/json"), body: body)
        }
        // no-store also keeps a copy's pages out of WebKit's back-forward cache, from which
        // one would come back with its scripts running on the live app.
        if !target.hasPrefix("/__ovenlight/"), let entry = copy.manifest.entry(for: target), let body = copy.body(of: entry) {
            var headers = entry.headers.sorted { $0.key < $1.key }.map { ($0.key, $0.value) }
            headers += [("Cache-Control", "no-store"), ("Ovenlight-Copy", made)]
            return HTTPReply(status: entry.status, headers: headers, body: body)
        }
        if target.hasPrefix("/__ovenlight/") {
            return json(404, code: "not_found", "404 page not found")
        }
        return navigation ? notInCopyPage() : json(404, code: "not_in_copy", "This isn’t in the copy of \(appName).")
    }

    private func common(type: String, code: String? = nil) -> [(String, String)] {
        var headers = [("Content-Type", type), ("Cache-Control", "no-store"), ("X-Content-Type-Options", "nosniff"), ("Ovenlight-Copy", made)]
        if let code { headers.append(("Ovenlight-Error", code)) }
        return headers
    }

    private func json(_ status: Int, code: String, _ message: String) -> HTTPReply {
        let body = (try? JSONSerialization.data(withJSONObject: ["error": message, "code": code], options: [.sortedKeys])) ?? Data()
        return HTTPReply(status: status, headers: common(type: "application/json", code: code), body: body)
    }

    private func text(_ status: Int, code: String, _ message: String) -> HTTPReply {
        HTTPReply(status: status, headers: common(type: "text/plain; charset=utf-8", code: code), body: Data((message + "\n").utf8))
    }

    /// A short page in the copy's own words, for a navigation to a page it doesn't hold.
    private func notInCopyPage() -> HTTPReply {
        let text = Self.escaped("This page of \(appName) wasn’t saved on this \(ConnectionCopy.device). It opens once \(appName) is live again.")
        let page = """
        <!doctype html>
        <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
        <meta name="color-scheme" content="light dark"><title>Not in the Copy</title>
        <style>body{font:17px -apple-system,system-ui;margin:0;min-height:100vh;display:grid;place-items:center;text-align:center;padding:0 24px}
        h1{font-size:22px;margin:0 0 8px}p{margin:0 0 20px;color:GrayText}a{color:LinkText}</style></head>
        <body><main><h1>Not in the Copy</h1><p>\(text)</p>
        <a href="\(Self.escaped(start))">Go to the Start Page</a></main></body></html>
        """
        return HTTPReply(status: 404, headers: common(type: "text/html; charset=utf-8", code: "not_in_copy"), body: Data(page.utf8))
    }

    private static func escaped(_ text: String) -> String {
        text.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;").replacingOccurrences(of: "\"", with: "&quot;")
    }

    /// A change sent by a navigation, as a plain form sends one: no page, so the person stays
    /// on theirs with what they typed, nothing waits in history to be sent again, and the
    /// copy's label says it wasn't saved.
    private func notSaved() -> HTTPReply {
        HTTPReply(status: 204, headers: [("Cache-Control", "no-store"), ("Ovenlight-Copy", made), ("Ovenlight-Error", "read_only")], body: Data())
    }
}

/// One app's copy, served over TLS at the app's own address from a loopback port, with a
/// certificate made for that host on this iPhone (see `CopyCertificate`). It accepts only
/// the connections its front proxy announces with `expect(port:)`: any other program on the
/// iPhone that finds the port gets nothing.
final class CopyServer: @unchecked Sendable {
    var host: String { responder.host }
    /// The certificate it presents, which the app's web view accepts while showing the copy.
    let certificate: Data
    let responder: CopyResponder
    /// Runs for each change the copy turns down, so the page's label can say so.
    private let refused: @Sendable () -> Void

    private let queue = DispatchQueue(label: "com.snowyghost.ovenlight.copy-server")
    private let lock = NSLock()
    private var listener: NWListener?
    /// Ports announced by the front proxy that haven't connected yet, and connections from
    /// ports not announced yet. Each waits a moment for the other.
    private var announced: Set<UInt16> = []
    private var unannounced: [UInt16: NWConnection] = [:]
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    private var stopped = false
    private let parameters: NWParameters
    private var _port: UInt16 = 0
    private static let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "keep-warm")

    /// How long a connection or an announcement waits for its other half.
    static let rendezvous: TimeInterval = 2
    /// How long a connection may sit between requests, or between a body's pieces.
    static let idle: TimeInterval = 30
    /// How much of a request's body the server reads and drops: past it, the connection ends.
    static let maxRequestBody = 256 << 20

    private init(responder: CopyResponder, identity: SecIdentity, certificate: Data, refused: @escaping @Sendable () -> Void) throws {
        self.responder = responder
        self.certificate = certificate
        self.refused = refused
        let tls = NWProtocolTLS.Options()
        let options = tls.securityProtocolOptions
        guard let secIdentity = sec_identity_create(identity) else { throw CopyCertificate.Failure.identity }
        sec_protocol_options_set_local_identity(options, secIdentity)
        sec_protocol_options_add_tls_application_protocol(options, "http/1.1")
        sec_protocol_options_set_min_tls_protocol_version(options, .TLSv12)
        parameters = NWParameters(tls: tls, tcp: NWProtocolTCP.Options())
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
    }

    /// Starts serving `copy` for `host`, with a new certificate.
    static func start(host: String, appName: String, start: String, copy: CopyStore.Copy,
                      refused: @escaping @Sendable () -> Void = {}) async throws -> CopyServer {
        let host = Discovery.normalizedHost(host)
        let (identity, certificate) = try CopyCertificate.identity(for: host)
        let server = try CopyServer(responder: CopyResponder(host: host, appName: appName, start: start, copy: copy), identity: identity,
                                    certificate: certificate, refused: refused)
        try await server.listen()
        return server
    }

    /// Where the front proxy connects. It can change (see `listen`).
    var endpoint: NWEndpoint {
        .hostPort(host: .ipv4(.loopback), port: NWEndpoint.Port(rawValue: lock.withLock { _port }) ?? .any)
    }

    /// Listens on a new loopback port. iOS can reclaim a suspended app's listener, so one
    /// that fails after it started listens again on another port, which the front proxy
    /// reads for each connection.
    private func listen() async throws {
        let listener = try NWListener(using: parameters)
        listener.newConnectionHandler = { [weak self] connection in self?.arrived(connection) }
        try await listener.start(on: queue) { [weak self] in self?.listenAgain() }
        let kept: Bool = lock.withLock {
            guard !stopped else { return false }
            self.listener = listener
            _port = listener.port?.rawValue ?? 0
            return true
        }
        if !kept { listener.cancel() }
    }

    private func listenAgain() {
        guard !lock.withLock({ stopped }) else { return }
        Self.log.info("\(self.host, privacy: .private(mask: .hash)): the copy server's listener failed, listening again")
        Task { try? await listen() }
    }

    /// The front proxy's connection from `port` is on its way: serve it.
    func expect(port: UInt16) {
        let waiting: NWConnection? = lock.withLock {
            if let connection = unannounced.removeValue(forKey: port) { return connection }
            announced.insert(port)
            return nil
        }
        if let waiting { serve(waiting) }
        queue.asyncAfter(deadline: .now() + Self.rendezvous) { [weak self] in
            self?.lock.withLock { _ = self?.announced.remove(port) }
        }
    }

    /// A connection from the listener. One arriving as the server stops goes to `serve`, which closes it.
    func arrived(_ connection: NWConnection) {
        guard let port = connection.remotePort else { return connection.cancel() }
        let known: Bool = lock.withLock {
            if stopped || announced.remove(port) != nil { return true }
            unannounced[port] = connection
            return false
        }
        if known { return serve(connection) }
        queue.asyncAfter(deadline: .now() + Self.rendezvous) { [weak self] in
            guard let self else { return }
            let late = lock.withLock { self.unannounced[port] === connection ? self.unannounced.removeValue(forKey: port) : nil }
            if late != nil {
                Self.log.error("\(self.host, privacy: .private(mask: .hash)): refused a connection the front proxy didn't open")
                connection.cancel()
            }
        }
    }

    private func serve(_ connection: NWConnection) {
        let tracked = lock.withLock {
            guard !stopped else { return false }
            connections[ObjectIdentifier(connection)] = connection
            return true
        }
        guard tracked else { return connection.cancel() }
        Task {
            await handle(connection)
            _ = lock.withLock { connections.removeValue(forKey: ObjectIdentifier(connection)) }
            connection.cancel()
        }
    }

    /// Answers requests on one connection until it closes, idles or misbehaves.
    private func handle(_ connection: NWConnection) async {
        do {
            try await connection.start(on: queue, timeout: 10) // the TLS handshake included
            var buffer = Data()
            while true {
                let end = Data("\r\n\r\n".utf8)
                while buffer.range(of: end) == nil {
                    guard buffer.count <= HTTPHead.maxSize else { return }
                    buffer.append(try await receive(on: connection))
                }
                let split = buffer.range(of: end)!
                guard let head = HTTPHead.parse(buffer[..<split.lowerBound]) else { return }
                buffer = Data(buffer[split.upperBound...])
                // A body is read and dropped as it comes, never kept: a copy takes no writes.
                // Closing with one unread resets the connection, which can lose the answer and
                // leave the page with a network error. One with a length is read before the
                // answer, one it can't frame (chunked) after it, until the client closes, and
                // one past `maxRequestBody` not at all.
                let chunked = head.headers["transfer-encoding"] != nil
                let length = chunked ? 0 : Int(head.headers["content-length"] ?? "0").flatMap { (0...Self.maxRequestBody).contains($0) ? $0 : nil }
                if let length { try await drop(length, of: &buffer, on: connection) }
                let mustClose = head.closes || chunked || length == nil
                var reply = responder.reply(to: head)
                if reply.header("Ovenlight-Error") == "read_only" { refused() }
                if mustClose { reply.headers.append(("Connection", "close")) }
                try await connection.send(reply.encoded(head: head.method == "HEAD"))
                if chunked { try await drop(Self.maxRequestBody, of: &buffer, on: connection) }
                if mustClose { return }
            }
        } catch {}
    }

    private func receive(on connection: NWConnection, atMost max: Int = 64 * 1024) async throws -> Data {
        let watchdog = DispatchWorkItem { connection.cancel() }
        queue.asyncAfter(deadline: .now() + Self.idle, execute: watchdog)
        defer { watchdog.cancel() }
        return try await connection.receive(atMost: max)
    }

    /// Reads `count` bytes of a body, those already in `buffer` first, and keeps none.
    private func drop(_ count: Int, of buffer: inout Data, on connection: NWConnection) async throws {
        let held = min(buffer.count, count)
        buffer.removeFirst(held)
        var left = count - held
        while left > 0 { left -= try await receive(on: connection, atMost: min(left, 64 * 1024)).count }
    }

    /// Stops listening and closes every connection.
    func stop() {
        let (listener, open): (NWListener?, [NWConnection]) = lock.withLock {
            stopped = true
            defer { connections = [:]; unannounced = [:] }
            return (self.listener, Array(connections.values) + Array(unannounced.values))
        }
        listener?.cancel()
        open.forEach { $0.cancel() }
    }
}
