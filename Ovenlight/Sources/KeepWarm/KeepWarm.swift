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
    /// How long Try Again over a copy says it's looking for the computer, and how long each look
    /// of a copy that doesn't look by itself lasts (see `WebCoordinator.pageAppeared`).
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
    /// The app's address goes to `server` (see `route`).
    private var routed = false
    /// The open under way (see `open`), and whether a close came during it.
    private var opening: Task<Date?, Never>?
    private var abandoned = false
    /// When the copy open was found past its age (see `goesForAge`), which its close deletes.
    private var aged: Date?
    /// When each store last asked its computer for a copy, this launch, and whether a look
    /// asked (see `refreshIfDue`).
    private static var asked: [UUID: (at: Date, byLook: Bool)] = [:]
    /// The fetch under way for each store.
    private(set) static var fetches: [UUID: Task<Void, Never>] = [:]
    /// The stores whose fetch hasn't asked yet, each true when a look started it (see
    /// `refreshIfDue`).
    private static var waits: [UUID: Bool] = [:]
    /// Whether Ovenlight is in the background, where no fetch waits (see `setAway`).
    private static var away = false
    /// How many sessions show or open each store's copy, which no new copy may replace
    /// under them, and which doesn't go for its age meanwhile (counted as a fetch, see
    /// `CopyStore.fetching`). A view the pool drops and the one that replaces it can both count.
    private(set) static var showing: [UUID: Int] = [:]
    /// The stores whose copy `dropCopy` is dropping.
    private static var dropping: Set<UUID> = []
    /// The stores whose revocation `revoking` applies, whose copy no page opens meanwhile.
    private static var revocations: Set<UUID> = []
    /// Stores whose copy is going, with how many removals each: no fetch starts and no copy
    /// opens for them (see `removing`).
    private static var going: [UUID: Int] = [:]

    /// Nil for an app Keep Warm can't serve, or one loaded without a node.
    init?(app: WebApp, node: MembershipNode?) {
        guard let node, KeepWarm.isAvailable(for: app) else { return nil }
        self.app = app
        self.node = node
    }

    /// Starts serving the copy, and returns when the copy was made, or nil when there's none
    /// to show: no copy, one without the app's start page, or one built for someone other than
    /// the person the app's computer takes this iPhone for, as after a move the copy's drop
    /// hasn't caught up with (`CopyStore.copy(for:)`), or a starter past its expiry. The copy's
    /// own words name the app `appName`, as it's named now. The app's address goes to it with
    /// `route`. `refused` runs for each change the copy turns down. Its one caller opens one
    /// copy at a time (see `WebCoordinator.showCopy`).
    func open(appName: String, refused: @escaping @Sendable () -> Void = {}) async -> Date? {
        guard server == nil, !Self.revocations.contains(app.dataStoreID), Self.going[app.dataStoreID] == nil else { return nil }
        guard !Self.starterExpired(app) else { return nil }
        // From here no new copy may replace the copy's files under the page, and a fetch
        // under way ends first.
        abandoned = false
        aged = nil
        Self.showing[app.dataStoreID, default: 0] += 1
        let task = Task { await start(appName: appName, refused: refused) }
        opening = task
        defer { opening = nil }
        return await task.value
    }

    private func start(appName: String, refused: @escaping @Sendable () -> Void) async -> Date? {
        let id = app.dataStoreID
        await Self.stopFetching(id)
        // Read off the main thread: a manifest can run to megabytes. The store's lock, which a
        // delete elsewhere can hold, is taken here for the fetch count, and in `stopShowing`.
        let read = await Task.detached { () -> CopyStore.Copy? in
            CopyStore.shared.fetching(id, true)
            return CopyStore.shared.copy(for: id)
        }.value
        guard node.front.isRunning, let copy = read,
              copy.manifest.entry(for: app.copyStartTarget) != nil,
              let server = try? await CopyServer.start(host: app.host, appName: appName, start: app.copyStartTarget, copy: copy,
                                                       refused: refused) else {
            // An aged copy goes once its last view lets go of it, whichever closes last.
            Self.stopShowing(id, expiring: .now)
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
        return copy.manifest.made
    }

    /// Sends the app's address to the copy `open` started, for this app's view alone, closing
    /// the view's open connections to it.
    func route() {
        guard let server else { return }
        node.front.route(app.host, for: app.id, to: server)
        routed = true
    }

    /// Stops the copy, sending the app's address back to its computer if `route` sent it to
    /// the copy, or, while the copy opens, keeps the open from taking it. A copy never routed
    /// leaves the app's connections alone: they're the live app's.
    func close() {
        if opening != nil { abandoned = true }
        guard let server else { return }
        self.server = nil
        Self.stopShowing(app.dataStoreID, expiring: aged)
        if routed { node.front.route(app.host, for: app.id, to: nil) }
        routed = false
        server.stop()
    }

    /// The copy no longer shows, and if it is past its age at `aged` by the store's own test,
    /// goes once no fetch may be writing to it, as `CopyStore.warm` would take it then.
    private static func stopShowing(_ id: UUID, expiring aged: Date? = nil) {
        showing[id] = showing[id].flatMap { $0 > 1 ? $0 - 1 : nil }
        // Off the main actor: the count's lock can wait on a delete. A count that falls late
        // only delays a deletion.
        Task.detached {
            CopyStore.shared.fetching(id, false)
            if let aged, CopyStore.shared.hasAged(id, now: aged) { CopyStore.shared.expire(id, now: aged) }
        }
        if showing[id] == nil { closed.removeValue(forKey: id)?.values.forEach { $0.resume() } }
    }

    /// Those waiting for a store's copy to stop being shown or opened (see `untilClosed`),
    /// each by its own key.
    private static var closed: [UUID: [UUID: CheckedContinuation<Void, Never>]] = [:]

    /// Returns once no session shows or opens the store's copy. A close during an open only
    /// marks it, and the open counts until it ends, so a fetch that follows a close waits here
    /// for that open's own `start`. Another open could keep the count up for as long as its
    /// page shows, but none begins while the store's revocation runs (`revoking`).
    static func untilClosed(_ id: UUID) async {
        guard showing[id] != nil else { return }
        await withCheckedContinuation { closed[id, default: [:]][UUID()] = $0 }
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
    /// one older than a day (section 3 of the counts, `CopyMisses`). From the copy's stamp,
    /// which `hasCopy` reads first: no copy is kept without the start page. None while the phone
    /// itself is offline, since the owner hears it as their computer out of reach: a later
    /// opening with a network counts instead.
    func miss(now: Date = .now, online: Bool? = nil) -> CopyMisses.Kind? {
        guard online ?? NetworkPath.shared.isSatisfied else { return nil }
        guard let stamp = CopyStore.shared.stamp(for: app.dataStoreID, now: now) else { return CopyMisses.Kind.none }
        return now.timeIntervalSince(stamp.made) > CopyMisses.oldAfter ? .old : nil
    }

    /// Whether the copy open is past its age at `now`, by the store's own test, the one `warm`
    /// expires by (`CopyStore.hasAged`). Once it is, closing it deletes the store's copy too,
    /// unless a fetch may be writing to it: its page closes it first (`WebCoordinator.pageAppeared`),
    /// so no file goes from under a page still showing it.
    func goesForAge(now: Date = .now) -> Bool {
        guard server != nil, CopyStore.shared.hasAged(app.dataStoreID, now: now) else { return false }
        aged = now
        return true
    }

    /// Whether `app` is a starter past the expiry its connector signed into it, at `clock`'s
    /// time, by the test `GuestManager.resumePending` removes its copy by. Such a copy doesn't
    /// open, and a page brought back to it goes (`WebCoordinator.pageAppeared`).
    static func starterExpired(_ app: WebApp) -> Bool {
        guard let expires = app.starterExpires else { return false }
        return expires < clock()
    }

    #if DEBUG
    /// The time `starterExpired` reads, which tests move on.
    static var clock: () -> Date = { .now }
    #else
    /// The time `starterExpired` reads.
    static let clock: () -> Date = { .now }
    #endif

    /// Whether the copy on screen holds `url`'s page, so it can open there.
    func holds(_ url: URL) -> Bool {
        guard let server, Discovery.normalizedHost(url.host ?? "") == Discovery.normalizedHost(app.host) else { return false }
        return server.responder.copy.manifest.entry(for: KeepWarm.target(of: url)) != nil
    }

    func credential(for challenge: URLAuthenticationChallenge) -> URLCredential? {
        guard let server, routed else { return nil }
        return KeepWarmTrust.credential(for: challenge, appHost: app.host, certificate: server.certificate)
    }

    /// Brings a new copy unless the one here, or the last try, is recent, once the page has
    /// had a moment to settle: the connector records the page's own requests as they pass.
    func refreshIfDue(now: Date = .now) {
        Self.refreshIfDue(app: app, makeSession: node.copySession, now: now)
    }

    /// Brings a new copy of `app` through `makeSession` unless the one here, or the last try,
    /// is recent, after `KeepWarm.settle` in front (see `setAway`): making the copy, the
    /// connector asks the app again for every page the copy holds, and a page loading
    /// meanwhile would wait behind them. A page's call replaces a fetch a look started
    /// (`afterLook`) that hasn't asked yet: its app opened meanwhile, and the page's own fetch,
    /// after its load, holds what that load asked for. It never replaces a page's own, so a
    /// page that loads itself again every few seconds still gets its fetch 10 seconds after
    /// its first load. A look's try never stands for a page's: one that found no copy, as for
    /// a guest who hasn't opened the app since Keep Warm covered guests, would otherwise keep
    /// the copy this load makes from the phone for ten minutes. A move makes the new person's
    /// due at once (`dropCopy`).
    static func refreshIfDue(app: WebApp, makeSession: @escaping @MainActor () -> URLSession?, now: Date = .now, afterLook: Bool = false) {
        let id = app.dataStoreID
        guard !away, showing[id] == nil, going[id] == nil else { return }
        if let last = asked[id], isRecent(last.at, now: now), afterLook || !last.byLook { return }
        if let stamp = CopyStore.shared.stamp(for: id, now: now), isRecent(stamp.fetched, now: now) { return }
        if let under = fetches[id] {
            guard !afterLook, waits[id] == true else { return }
            // It hasn't asked, so it hasn't counted as a try.
            under.cancel()
        }
        let host = app.host, start = app.copyStartTarget
        waits[id] = afterLook
        fetches[id] = Task.detached {
            if (try? await Task.sleep(for: KeepWarm.settle)) != nil, let session = await fetchSession(for: id, byLook: afterLook, makeSession) {
                _ = await CopyFetcher.refresh(host: host, start: start, storeID: id, session: session)
                session.invalidateAndCancel()
            }
            // One cancelled was replaced, which took it out of both, or stopped, whose stopper does.
            await MainActor.run {
                guard !Task.isCancelled else { return }
                fetches.removeValue(forKey: id)
                waits.removeValue(forKey: id)
            }
        }
    }

    /// Whether `time` was less than `KeepWarm.refreshInterval` ago. A time ahead of now, from
    /// a clock set back since, wasn't: a new copy would wait for the clock to catch up. The
    /// mailbox's asks go by it too (`MailboxRefresh.fetchIfDue`).
    static func isRecent(_ time: Date, now: Date) -> Bool {
        (0..<KeepWarm.refreshInterval).contains(now.timeIntervalSince(time))
    }

    /// A session through the node as it is once the wait is over, and the try counts from
    /// here. None for a fetch replaced or stopped during its wait, or one `makeSession` has
    /// none for, which never counts as a try. A fetch with none stays in `waits` until it
    /// ends, so a page's call meanwhile still takes a look's place.
    private static func fetchSession(for id: UUID, byLook: Bool, _ makeSession: @MainActor () -> URLSession?) -> URLSession? {
        guard !Task.isCancelled, let session = makeSession() else { return nil }
        waits.removeValue(forKey: id)
        asked[id] = (.now, byLook)
        return session
    }

    /// As the person `app`'s computer takes this iPhone for changes (`CopyStore.person(of:)`), as
    /// after a move: deletes the copy unless it is that person's, and brings theirs through
    /// `makeSession` at once, however recent the last try, copy or not. The pages that show the
    /// copy, on screen or kept by the pool, close first through `close`, as when access to the
    /// app ends (`GuestManager.closePages`). One move drops once: a call while the store's drop
    /// is under way, as the look that found the move makes again before the drop has run, does
    /// nothing, where a second drop would stop the first's fetch only to start another.
    static func dropCopy(of app: WebApp, close: () -> Void, makeSession: @escaping @MainActor () -> URLSession?) {
        let id = app.dataStoreID
        guard dropping.insert(id).inserted else { return }
        if showing[id] != nil { close() }
        Task {
            defer { dropping.remove(id) }
            // A fetch under way could bring the old copy back.
            let dropped = await removing([id]) {
                // A page still opening it as it closed counts until its open ends: `refreshCopies` drops it.
                guard showing[id] == nil else { return false }
                if CopyStore.shared.stamp(for: id)?.person != CopyStore.shared.person(of: id) { CopyStore.shared.remove(id) }
                return true
            }
            guard dropped else { return }
            asked[id] = nil
            refreshIfDue(app: app, makeSession: makeSession, afterLook: true)
        }
    }

    /// Deletes the copies of `apps`, which share their host's push key, and what the mailbox
    /// staged for them, and then runs `rekey`, which makes that key anew, with no fetch under
    /// way and none starting, and no copy opening, until it has run: a read under the old key
    /// would bring back a copy sealed to it, which no revocation reaches once the connector
    /// takes the new key. A page showing one of the copies closes first, through `close`, and
    /// each app then brings a new copy through `makeSession` at once, as after a move
    /// (`dropCopy`). Their data stores, and whom each copy was for, stay.
    static func wipe(_ apps: [WebApp], in mailbox: Mailbox, close: ([WebApp]) -> Void,
                     makeSession: (WebApp) -> (@MainActor () -> URLSession?)?, rekey: () -> Void) async {
        await removing(apps.map(\.dataStoreID)) {
            let shown = apps.filter { showing[$0.dataStoreID] != nil }
            if !shown.isEmpty { close(shown) }
            for app in apps { mailbox.deleteCopy(app.dataStoreID) }
            rekey()
        }
        for app in apps {
            asked[app.dataStoreID] = nil
            if let makeSession = makeSession(app) { refreshIfDue(app: app, makeSession: makeSession, afterLook: true) }
        }
    }

    /// Runs `revocation` with no page opening the store's copy meanwhile: an open then comes to
    /// nothing, so the live app or Can't Reach shows. One begun during a revocation's wait for
    /// the copy to close would keep it showing, and the record waiting, for as long as its page
    /// showed.
    static func revoking<T>(_ id: UUID, _ revocation: () async -> T) async -> T {
        let inserted = revocations.insert(id).inserted
        defer { if inserted { revocations.remove(id) } }
        return await revocation()
    }

    /// Runs another fetch of a store's copy (the mailbox's) as one of these: never while a
    /// page shows the copy, its copy is going or another fetch is under way (nil then), and
    /// ended by the copy opening, the store going or the caller's cancellation.
    static func fetch<T: Sendable>(for id: UUID, _ work: @escaping @Sendable () async -> T) async -> T? {
        guard showing[id] == nil, going[id] == nil, fetches[id] == nil else { return nil }
        let task = Task.detached(operation: work)
        let tracked = Task { await withTaskCancellationHandler { _ = await task.value } onCancel: { task.cancel() } }
        fetches[id] = tracked
        let result = await withTaskCancellationHandler { await task.value } onCancel: { task.cancel() }
        if fetches[id] == tracked { fetches[id] = nil }
        return result
    }

    /// Runs `remove`, which deletes the stores' copies, once the fetches under way for them
    /// have ended, with none starting and no copy opening meanwhile: a fetch could bring a copy
    /// back, and a page would open one going under it.
    static func removing<T>(_ ids: [UUID], _ remove: () async -> T) async -> T {
        for id in ids { going[id, default: 0] += 1 }
        defer { for id in ids { going[id] = going[id].flatMap { $0 > 1 ? $0 - 1 : nil } } }
        for id in ids { await stopFetching(id) }
        return await remove()
    }

    /// Ends the fetch under way for a store whose data is going, and waits for it, so that
    /// no copy comes back after the store's is deleted. It stays under way until it has ended,
    /// so a second removal meanwhile waits for it too: one past its last check for
    /// cancellation still commits.
    static func stopFetching(_ storeID: UUID) async {
        waits.removeValue(forKey: storeID)
        guard let fetch = fetches[storeID] else { return }
        fetch.cancel()
        await fetch.value
        if fetches[storeID] == fetch { fetches[storeID] = nil }
    }

    /// Ovenlight went to the background (true) or is coming back (false). Going ends every
    /// fetch that hasn't asked yet, and none starts until Ovenlight is back: a wait counts
    /// only time in front, and a fetch that hasn't asked never counted as a try. The return's
    /// look and the page back on screen start their own. One that has asked runs on.
    static func setAway(_ away: Bool) {
        self.away = away
        guard away else { return }
        for id in waits.keys { fetches.removeValue(forKey: id)?.cancel() }
        waits = [:]
    }
}

extension WebApp {
    /// The start page's request target, which a copy must hold to be shown.
    var copyStartTarget: String { KeepWarm.target(of: startURL) }
}

extension ConnectionCopy {
    /// The label over a page that shows a copy, in the chrome's capsule.
    static func copyFrom(_ made: Date, now: Date = .now) -> String {
        "Saved copy from \(copyTime(made, now: now))"
    }

    /// The same, short enough for the chrome's handle: the time, or the day without its year.
    static func copyTag(_ made: Date, now: Date = .now) -> String {
        "Saved \(copyTime(made, now: now, year: false))"
    }

    /// Under a tile's preview, when the tile's badge says it opens as its copy.
    static func opensCopy(_ made: Date, now: Date = .now) -> String {
        "Opens a saved copy from \(copyTime(made, now: now))"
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

    /// While a copy stays for what the person typed in it and its computer answers: the
    /// label, its tag, what tapping it does, what VoiceOver hears as it first shows, and the
    /// alert it opens.
    static func canGoLive(_ app: String) -> String { "\(app) can go live" }
    static let canGoLiveTag = "Go live"
    static let aboutGoLive = "Says what going live does, and offers it."
    static func canGoLiveSaid(_ app: String) -> String { "\(app) can go live. What you typed here won’t come along." }
    static let goLiveTitle = "Go Live?"
    static func goLiveDetail(_ app: String) -> String {
        "\(app) can be reached again. Going live loads the page fresh, so what you typed in this saved copy won’t come along. Copy anything you want to keep first."
    }
    static let notNow = "Not Now"
    static let goLive = "Go Live"

    static func showingCopy(_ made: Date, now: Date = .now) -> String {
        "Showing a saved copy from \(copyTime(made, now: now))"
    }

    static func liveAgain(_ app: String) -> String { "\(app) is live again" }
    /// The chrome's label and its handle's tag as the page goes live again, for a moment.
    static let liveAgainTag = "Live again"

    static func feedbackWhenBack(owner: String?) -> String { "When \(computer(of: owner)) is back" }

    /// The time today. Else, in full (`year`), yesterday by name with its time, as it reads mid-sentence
    /// ("yesterday, 9:47 PM"). Else the day, with its year only if `year` and it isn't this one.
    static func copyTime(_ made: Date, now: Date = .now, year: Bool = true) -> String {
        let calendar = Calendar.current
        let time = made.formatted(date: .omitted, time: .shortened)
        if calendar.isDate(made, inSameDayAs: now) { return time }
        if year, let yesterday = calendar.date(byAdding: .day, value: -1, to: now), calendar.isDate(made, inSameDayAs: yesterday) {
            return "yesterday, \(time)"
        }
        if !year || calendar.isDate(made, equalTo: now, toGranularity: .year) { return made.formatted(.dateTime.month(.abbreviated).day()) }
        return made.formatted(date: .abbreviated, time: .omitted)
    }

    static let copyTitle = "This Is a Saved Copy"

    /// `appDown` when the computer answers and the app on it is what doesn't. `ownSlug`, only
    /// for the person's own app, adds the command that stops keeping a copy.
    static func copyDetail(app: String, owner: String?, made: Date, now: Date = .now, offline: Bool = false, appDown: Bool = false,
                           ownSlug: String? = nil) -> String {
        let seeing = "you’re seeing a saved copy of \(app) from \(copyTime(made, now: now)). You can look around, but changes made here aren’t saved. Make them once"
        let detail: String
        if offline {
            detail = "This \(device) is offline, so \(seeing) you’re back online."
        } else if appDown {
            detail = "\(app) isn’t responding on \(computer(of: owner)), so \(seeing) it’s back."
        } else {
            let whose = owner == nil ? "Your computer" : computer(of: owner)
            detail = "\(whose) can’t be reached, so \(seeing) it’s back."
        }
        guard let ownSlug else { return detail }
        return detail + "\n\nTo stop keeping a copy, run ovenlight publish --slug \(ownSlug) --keep-warm off on your computer."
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

    /// Removes every list Ovenlight no longer uses: those of hosts not in `hosts`, as for apps
    /// removed (WebKit keeps a list on disk until it's removed, and it names its host), and
    /// one an earlier version compiled under another name.
    @MainActor
    static func sweep(keeping hosts: Set<String>) async {
        let store: WKContentRuleListStore = WKContentRuleListStore.default()
        let kept = Set(hosts.map(identifier)).union(["copy leaving", "copy dropped", ContentRules.identifier])
        for identifier in await store.availableIdentifiers() ?? [] where !kept.contains(identifier) {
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

    /// While the copy's page gives way to an empty one (see `WebCoordinator.clearPage`),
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
