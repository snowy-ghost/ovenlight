import Combine
import Foundation
import Network
import Security
import WebKit

/// Keep Warm: while an app's computer can't be reached, Ovenlight opens a read-only copy
/// of the app at its own address, so the page finds the storage it left there. The copy
/// comes from the app's connector while the app is live (`CopyFetcher`), is kept with the
/// app's data store (`CopyStore`), and is served from this iPhone (`CopyServer`), through
/// the node's front proxy (`FrontProxy`).
enum KeepWarm {
    /// Only apps with a connector, on `ts.net`: App Transport Security lets the copy
    /// server's certificate stand in for the app's own only there (`NSExceptionDomains` in
    /// project.yml).
    static func isAvailable(for app: WebApp) -> Bool {
        app.hasConnector && Discovery.normalizedHost(app.host).hasSuffix(".ts.net")
    }

    /// How long an app waits for its node before showing its copy instead.
    static let nodeWait: TimeInterval = 5
    /// How often a live app brings a new copy from its computer.
    static let refreshInterval: TimeInterval = 10 * 60
    /// How long a page that just loaded gets to fetch what it shows, before the copy is
    /// asked for: the connector records those requests as they pass.
    static let settle: Duration = .seconds(10)
    /// How long Try Again over a copy says it's looking for the computer, and looks for it
    /// when the copy doesn't by itself.
    static let lookAgain: TimeInterval = 15

    /// A page's request target, as a copy names it (see `target(_:)`).
    static func target(of url: URL) -> String {
        target(url.path(percentEncoded: true) + (url.query(percentEncoded: true).map { "?" + $0 } ?? ""))
    }

    /// A request target as the connector records it (Go's `RequestURI`), which a copy names
    /// its answers by: the query as sent, and a path Go would escape again, escaped as Go
    /// does. WebKit sends `|` in a path as it is, and Go escapes it.
    static func target(_ request: String) -> String {
        let parts = request.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let path = goPath(parts[0].isEmpty ? "/" : String(parts[0]))
        return parts.count > 1 ? path + "?" + parts[1] : path
    }

    /// Go's `EscapedPath`: `raw` when Go takes it as it is, else its decoded bytes escaped as
    /// Go escapes a path. One with a bad escape is left as sent: Go refuses the request.
    private static func goPath(_ raw: String) -> String {
        let bytes = Array(raw.utf8)
        if bytes.allSatisfy({ "!$&'()*+,;=:@[]%".utf8.contains($0) || !goEscapes($0) }) { return raw }
        var decoded: [UInt8] = []
        var i = 0
        while i < bytes.count {
            guard bytes[i] == UInt8(ascii: "%") else {
                decoded.append(bytes[i])
                i += 1
                continue
            }
            // Two hex digits, as Go's unhex takes.
            guard i + 2 < bytes.count, let high = hexDigit(bytes[i + 1]), let low = hexDigit(bytes[i + 2]) else { return raw }
            decoded.append(high << 4 | low)
            i += 3
        }
        return decoded.map { goEscapes($0) ? String(format: "%%%02X", $0) : String(UnicodeScalar($0)) }.joined()
    }

    /// Whether Go escapes `byte` in a path (`shouldEscape` for `encodePath`).
    private static func goEscapes(_ byte: UInt8) -> Bool {
        !"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.~$&+,/:;=@".utf8.contains(byte)
    }

    private static func hexDigit(_ byte: UInt8) -> UInt8? {
        Character(UnicodeScalar(byte)).hexDigitValue.map(UInt8.init)
    }
}

/// Which certificate an app's web view takes in place of the app's own: the copy
/// server's, by its exact bytes, for the app's own host on port 443, and only while that
/// view shows the copy.
enum KeepWarmTrust {
    static func credential(for challenge: URLAuthenticationChallenge, appHost: String, certificate: Data) -> URLCredential? {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust, let trust = space.serverTrust,
              accepts(trust, host: space.host, port: space.port, appHost: appHost, certificate: certificate) else { return nil }
        return URLCredential(trust: trust)
    }

    static func accepts(_ trust: SecTrust, host: String, port: Int, appHost: String, certificate: Data) -> Bool {
        guard Discovery.normalizedHost(host) == Discovery.normalizedHost(appHost), port == 443,
              let leaf = (SecTrustCopyCertificateChain(trust) as? [SecCertificate])?.first else { return false }
        return SecCertificateCopyData(leaf) as Data == certificate
    }
}

/// Keep Warm for one app's web view: opening and closing its copy, and bringing a fresh
/// one while the app is live.
@MainActor
final class KeepWarmSession {
    let app: WebApp
    let node: MembershipNode
    private var server: CopyServer?
    /// The open under way (see `open`), and whether a close came during it.
    private var opening: Task<Date?, Never>?
    private var abandoned = false
    /// When each store last asked its computer for a copy, this launch.
    private static var asked: [UUID: Date] = [:]
    /// The fetch under way for each store.
    private(set) static var fetches: [UUID: Task<Void, Never>] = [:]
    /// The stores whose fetch still waits out `KeepWarm.settle`, which a page's own replaces.
    private static var waiting: Set<UUID> = []
    /// How many sessions show or open each store's copy, which no new copy may replace
    /// under them. A view the pool drops and the one that replaces it can both count.
    private(set) static var showing: [UUID: Int] = [:]

    /// Nil for an app Keep Warm can't serve, or one loaded without a node.
    init?(app: WebApp, node: MembershipNode?) {
        guard let node, KeepWarm.isAvailable(for: app) else { return nil }
        self.app = app
        self.node = node
    }

    /// Serves the copy at the app's address, closing the app's open connections, and
    /// returns when the copy was made, or nil when there's none to show: no copy, or one
    /// without the app's start page. `refused` runs for each change the copy turns down. A
    /// call while another opens the copy waits for it and returns nil.
    func open(refused: @escaping @Sendable () -> Void = {}) async -> Date? {
        if let opening {
            _ = await opening.value
            return nil
        }
        guard server == nil else { return nil }
        // From here no new copy may replace the copy's files under the page, and a fetch
        // under way ends first.
        abandoned = false
        Self.showing[app.dataStoreID, default: 0] += 1
        let task = Task { await start(refused: refused) }
        opening = task
        defer { opening = nil }
        return await task.value
    }

    private func start(refused: @escaping @Sendable () -> Void) async -> Date? {
        let id = app.dataStoreID
        await Self.stopFetching(id)
        // Read off the main thread: a manifest can run to megabytes.
        guard node.front.isRunning, let copy = await Task.detached(operation: { CopyStore.shared.copy(for: id) }).value,
              copy.manifest.entry(for: app.copyStartTarget) != nil,
              let server = try? await CopyServer.start(host: app.host, appName: app.name, start: app.copyStartTarget, copy: copy,
                                                       refused: refused) else {
            Self.stopShowing(id)
            return nil
        }
        // Closed meanwhile, as when the pool drops the view: the address stays as it is,
        // perhaps with the copy of the view that replaced this one.
        guard !abandoned else {
            server.stop()
            Self.stopShowing(id)
            return nil
        }
        self.server = server
        node.front.route(app.host, to: server)
        return copy.manifest.made
    }

    /// Sends the app's address back to its computer, or, while the copy opens, keeps the
    /// open from taking it.
    func close() {
        if opening != nil { abandoned = true }
        guard let server else { return }
        self.server = nil
        Self.stopShowing(app.dataStoreID)
        node.front.route(app.host, to: nil)
        server.stop()
    }

    private static func stopShowing(_ id: UUID) {
        showing[id] = showing[id].flatMap { $0 > 1 ? $0 - 1 : nil }
    }

    /// Whether this iPhone has a copy of the app to show. One Ovenlight hasn't read yet this
    /// launch (see `CopyStore.warm`) is read now, off the main thread.
    var hasCopy: Bool {
        get async {
            let id = app.dataStoreID
            return await Task.detached { CopyStore.shared.readStamp(for: id) }.value != nil
        }
    }

    /// What the owner hears of an opening where the copy would step in: none to show, or
    /// one older than a day (section 3 of the counts, `CopyMisses`).
    func miss(now: Date = .now) -> CopyMisses.Kind? {
        guard let copy = CopyStore.shared.copy(for: app.dataStoreID, now: now), copy.manifest.entry(for: app.copyStartTarget) != nil else {
            return .none
        }
        return now.timeIntervalSince(copy.manifest.made) > CopyMisses.oldAfter ? .old : nil
    }

    /// Whether the copy is open, at the app's address.
    var isOpen: Bool { server != nil }

    /// Whether the copy on screen holds `url`'s page, so it can open there.
    func holds(_ url: URL) -> Bool {
        guard let server, Discovery.normalizedHost(url.host ?? "") == Discovery.normalizedHost(app.host) else { return false }
        return server.responder.copy.manifest.entry(for: KeepWarm.target(of: url)) != nil
    }

    func credential(for challenge: URLAuthenticationChallenge) -> URLCredential? {
        guard let server else { return nil }
        return KeepWarmTrust.credential(for: challenge, appHost: app.host, certificate: server.certificate)
    }

    /// Brings a new copy unless the one here, or the last try, is recent, once the page has
    /// had a moment to settle: the connector records the page's own requests as they pass. A
    /// fetch still waiting, such as a look's for an app opened just after it, gives way to
    /// this one: it would ask while this page loads, and count as its try.
    func refreshIfDue(now: Date = .now) {
        let id = app.dataStoreID
        if Self.waiting.remove(id) != nil { Self.fetches.removeValue(forKey: id)?.cancel() }
        Self.refreshIfDue(app: app, node: node, now: now)
    }

    /// As a look finds the app's computer, at launch and each time Ovenlight comes to the
    /// front: a new copy when due, unless the app's page is on screen or opening. That page
    /// brings its own as it loads and comes back on screen, and a fetch now would take its
    /// turn and miss what it loads.
    static func refreshAfterLook(app: WebApp, node: MembershipNode, now: Date = .now) {
        guard !WebViewPool.shared.isOnScreen(app) else { return }
        refreshIfDue(app: app, node: node, now: now)
    }

    /// Brings a new copy of `app` through `node` unless the one here, or the last try, is
    /// recent, after `KeepWarm.settle`: making the copy, the connector asks the app again for
    /// every page the copy holds, and a page loading meanwhile would wait behind them.
    static func refreshIfDue(app: WebApp, node: MembershipNode, now: Date = .now) {
        let id = app.dataStoreID
        guard showing[id] == nil else { return }
        if let last = asked[id], now.timeIntervalSince(last) < KeepWarm.refreshInterval { return }
        if let stamp = CopyStore.shared.stamp(for: id, now: now), now.timeIntervalSince(stamp.fetched) < KeepWarm.refreshInterval { return }
        guard fetches[id] == nil else { return }
        let host = app.host, start = app.copyStartTarget
        waiting.insert(id)
        fetches[id] = Task.detached {
            if (try? await Task.sleep(for: KeepWarm.settle)) != nil, let session = await fetchSession(through: node, for: id) {
                _ = await CopyFetcher.refresh(host: host, start: start, storeID: id, session: session)
                session.invalidateAndCancel()
            }
            // One cancelled was replaced or stopped, which took it out of `fetches` already.
            await MainActor.run { if !Task.isCancelled { _ = fetches.removeValue(forKey: id) } }
        }
    }

    /// A session through the node as it is once the wait is over, so a node that iOS
    /// stopped during a suspension is running again, and the try counts from here. None for
    /// a fetch replaced or stopped during its wait, which never counts as a try.
    private static func fetchSession(through node: MembershipNode, for id: UUID) -> URLSession? {
        guard !Task.isCancelled else { return nil }
        waiting.remove(id)
        // The connector may take half a minute to make the copy.
        guard let session = node.makeSession(timeout: 45, resource: 120) else { return nil }
        asked[id] = .now
        return session
    }

    /// Runs another fetch of a store's copy (the mailbox's) as one of these: never while a
    /// page shows the copy or another fetch is under way (nil then), and ended by the copy
    /// opening, the store going or the caller's cancellation.
    static func fetch<T: Sendable>(for id: UUID, _ work: @escaping @Sendable () async -> T) async -> T? {
        guard showing[id] == nil, fetches[id] == nil else { return nil }
        let task = Task.detached(operation: work)
        let tracked = Task { await withTaskCancellationHandler { _ = await task.value } onCancel: { task.cancel() } }
        fetches[id] = tracked
        let result = await withTaskCancellationHandler { await task.value } onCancel: { task.cancel() }
        if fetches[id] == tracked { fetches[id] = nil }
        return result
    }

    /// Ends the fetch under way for a store whose data is going, and waits for it, so that
    /// no copy comes back after the store's is deleted.
    static func stopFetching(_ storeID: UUID) async {
        waiting.remove(storeID)
        guard let fetch = fetches.removeValue(forKey: storeID) else { return }
        fetch.cancel()
        await fetch.value
    }
}

extension WebApp {
    /// The start page's request target, which a copy must hold to be shown.
    var copyStartTarget: String { KeepWarm.target(of: startURL) }
}

extension ConnectionCopy {
    /// The label over a page that shows a copy, in the chrome's capsule.
    static func copyFrom(_ made: Date, now: Date = .now) -> String {
        "Copy from \(copyTime(made, now: now))"
    }

    /// The same, short enough for the chrome's handle: the time, or the day without its year.
    static func copyTag(_ made: Date, now: Date = .now) -> String {
        let when = Calendar.current.isDate(made, inSameDayAs: now)
            ? made.formatted(date: .omitted, time: .shortened) : made.formatted(.dateTime.month(.abbreviated).day())
        return "Copy \(when)"
    }

    /// Whose computer a copy waits for, as the person reading it says it: nil for their own.
    static func computer(of owner: String?) -> String {
        owner.map { "\($0)’s computer" } ?? "your computer"
    }

    static func lookingFor(owner: String?) -> String { "Looking for \(computer(of: owner))…" }
    static func tryingAgain(_ app: String) -> String { "Trying \(app) again…" }
    static let lookingTag = "Looking…"
    static let notSaved = "Not saved: this is a copy"
    static let notSavedTag = "Not saved"

    static func showingCopy(_ made: Date, now: Date = .now) -> String {
        "Showing a copy from \(copyTime(made, now: now))"
    }

    static func liveAgain(_ app: String) -> String { "\(app) is live again" }

    static func feedbackWhenBack(owner: String?) -> String { "When \(computer(of: owner)) is back" }

    static func copyTime(_ made: Date, now: Date = .now) -> String {
        let calendar = Calendar.current
        if calendar.isDate(made, inSameDayAs: now) { return made.formatted(date: .omitted, time: .shortened) }
        if calendar.isDate(made, equalTo: now, toGranularity: .year) { return made.formatted(.dateTime.month(.abbreviated).day()) }
        return made.formatted(date: .abbreviated, time: .omitted)
    }

    static let copyTitle = "This Is a Copy"

    /// `appDown` when the computer answers and the app on it is what doesn't.
    static func copyDetail(app: String, owner: String?, made: Date, now: Date = .now, offline: Bool = false, appDown: Bool = false) -> String {
        let when = Calendar.current.isDate(made, inSameDayAs: now) ? "at" : "on"
        let copy = "this is \(app) as it was \(when) \(copyTime(made, now: now))"
        if offline {
            return "This \(device) is offline, so \(copy). Changes are off until you’re back online."
        }
        if appDown {
            return "\(app) isn’t responding on \(computer(of: owner)), so \(copy). Changes are off until it’s back."
        }
        let whose = owner == nil ? "Your computer" : computer(of: owner)
        return "\(whose) can’t be reached, so \(copy). Changes are off until the computer is back."
    }
}

/// While a page shows its copy, everything it loads goes to the copy at the app's own
/// address: a request to another host, another port or the internet is blocked, so no
/// change leaves the iPhone and the copy can't pass for live. One list per host.
enum CopyContentRules {
    static func json(host: String) -> String {
        let host = NSRegularExpression.escapedPattern(for: Discovery.normalizedHost(host))
        let rules: [[String: Any]] = [
            ["trigger": ["url-filter": "^[a-z]+://"], "action": ["type": "block"]],
            ["trigger": ["url-filter": "^https://([^/@]*@)?" + host + "\\.?(:443)?/"], "action": ["type": "ignore-previous-rules"]],
        ]
        return String(decoding: try! JSONSerialization.data(withJSONObject: rules), as: UTF8.self)
    }

    static func list(for host: String) async -> WKContentRuleList? {
        try? await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: identifier(for: host),
                                                                         encodedContentRuleList: json(host: host))
    }

    private static func identifier(for host: String) -> String { "copy " + Discovery.normalizedHost(host) }

    /// Removes the lists of hosts not in `hosts`, as for apps removed: WebKit keeps a list on
    /// disk until it's removed, and it names its host.
    static func sweep(keeping hosts: Set<String>) async {
        let store: WKContentRuleListStore = WKContentRuleListStore.default()
        let kept = Set(hosts.map(identifier)).union(["copy leaving", "copy dropped"])
        for identifier in await store.availableIdentifiers() ?? [] where identifier.hasPrefix("copy ") && !kept.contains(identifier) {
            try? await store.removeContentRuleList(forIdentifier: identifier)
        }
    }

    /// Blocks every load, or every load but a top-frame page.
    static func blockingJSON(exceptPages: Bool) -> String {
        var rules: [[String: Any]] = [["trigger": ["url-filter": ".*"], "action": ["type": "block"]]]
        if exceptPages {
            rules.append(["trigger": ["url-filter": ".*", "resource-type": ["document"], "load-context": ["top-frame"]],
                          "action": ["type": "ignore-previous-rules"]])
        }
        return String(decoding: try! JSONSerialization.data(withJSONObject: rules), as: UTF8.self)
    }

    /// While the copy's page gives way to an empty one (see `WebCoordinator.clearCopysPage`),
    /// nothing but a page loads. What the copy's page sends as it unloads, a beacon or a
    /// keepalive fetch, outlives it and could otherwise reach the computer once the
    /// address goes back.
    static let leaving = Task {
        try? await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "copy leaving",
                                                                         encodedContentRuleList: blockingJSON(exceptPages: true))
    }

    /// A view the pool drops while it shows its copy loads nothing more. Its page runs on
    /// until it's gone, and the view that replaces it routes the same data store to the
    /// computer again.
    static let dropped = Task {
        try? await WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "copy dropped",
                                                                         encodedContentRuleList: blockingJSON(exceptPages: false))
    }
}
