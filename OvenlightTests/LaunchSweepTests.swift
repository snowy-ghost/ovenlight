import XCTest
@testable import Ovenlight

/// Each store Ovenlight reads as it starts, with hostile values written straight into it: the
/// load returns, the hostile record goes or is reset while the rest stay, the work that reads it
/// at launch runs, and a save heals the store. A trap ends the test process, which fails the run.
/// Each case's work takes under `bound` of its thread's CPU time, which a loaded computer doesn't
/// stretch as it stretches the wall clock. Every store swept is listed in launch-sweep-census.txt,
/// which the seeded-launch script reads too.
@MainActor
final class LaunchSweepTests: XCTestCase {
    private static let bound: TimeInterval = 10
    private var folder: URL!
    private var relay = StubRelay()

    override func setUp() {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("sweep-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        StubProtocol.seen = []
        StubProtocol.answers = [:]
        relay = StubRelay()
        relay.start()
        PushKeys.deleteAll()
        PushKeys.setBinding(nil)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: folder)
        StubProtocol.onRequest = nil
        StubProtocol.answers = [:]
        StubProtocol.seen = []
        PushKeys.deleteAll()
        PushKeys.setBinding(nil)
    }

    private static let chores = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)

    /// One case, named in any failure, whose work ends inside the bound. The work is synchronous,
    /// so the calling thread's CPU time is all of it.
    private func timed<T>(_ label: String, _ work: () throws -> T) rethrows -> T {
        let start = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID)
        defer { XCTAssertLessThan(Double(clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID) - start) / 1e9, Self.bound, "\(label) took too long") }
        return try work()
    }

    func testSavedListsLoadOverHostileFiles() throws {
        ["apps.json", "memberships.json", "dismissed-hosts.json"].forEach { swept("file Library/Application%20Support/Ovenlight/\($0)") }
        var app = Self.chores
        app.isNew = true
        let membership = Membership(invite: InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1", owner: "Riley",
                                                       app: "echo", invite: "inv1", host: "echo.t.ts.net", name: "Echo", to: "Sam"))
        let apps = folder.appendingPathComponent("apps.json"), memberships = folder.appendingPathComponent("memberships.json")
        for value in Self.values {
            let label = String(value.prefix(40))
            try write("[\(String(decoding: JSONEncoder().encode(app), as: UTF8.self)),\(value),{\"kind\":\"future\",\"n\":\(value)}]", to: apps)
            try write("[\(String(decoding: JSONEncoder().encode(membership), as: UTF8.self)),\(value)]", to: memberships)
            try write("[\"guide.t.ts.net\",\(value)]", to: folder.appendingPathComponent("dismissed-hosts.json"))
            let registry = timed("apps holding \(label)") { AppRegistry(directory: folder, session: { _ in nil }) }
            let store = timed("memberships holding \(label)") { MembershipStore(directory: folder) }
            XCTAssertEqual(registry.apps.map(\.id), [app.id], label)
            XCTAssertEqual(store.memberships, [membership], label)
            registry.markOpened(app.id)
            store.upsert(membership)
            XCTAssertEqual(AppRegistry(directory: folder, session: { _ in nil }).apps.map(\.isNew), [false], "apps save over \(label)")
            XCTAssertEqual(MembershipStore(directory: folder).memberships, [membership], "memberships save over \(label)")
        }
        let saved = try String(decoding: JSONEncoder().encode([app, app]), as: UTF8.self)
        for (i, bytes) in (Self.damaged + [Data(saved.prefix(saved.count / 2).utf8), Data("[\(Array(repeating: saved.dropFirst().dropLast(), count: 50_000).joined(separator: ","))]".utf8)]).enumerated() {
            for file in [apps, memberships] { try bytes.write(to: file) }
            _ = timed("damaged \(i)") { (AppRegistry(directory: folder, session: { _ in nil }), MembershipStore(directory: folder)) }
        }
    }

    /// A seq outside the relay's goes back to 0 as the binding loads, and one inside loads as
    /// saved: the next PUT goes one above either.
    func testThePushBindingSeqResetsOnLoad() async throws {
        swept("keychain pilotLight.binding")
        let registration = PushRegistration(defaults: .throwaway(for: self), directory: folder)
        registration.relaySession = { StubProtocol.session() }
        registration.didRegister(Data([0xab, 0x12]))
        XCTAssertNotNil(registration.due(Self.chores))
        registration.answered(.registered(notifies: true), for: Self.chores.host, body: Data(), misses: nil)
        while let work = registration.relayWork {
            await work.value
            if registration.relayWork == work { break }
        }
        await registration.answer("c1").value
        let top = PushRegistration.seqs.upperBound
        for (saved, loads) in [(-1, 0), (Int.min, 0), (Int.max, 0), (top + 1, 0), (0, 0), (41, 41), (top - 1, top - 1)] {
            var held = try XCTUnwrap(registration.binding, "not bound")
            held.seq = saved
            held.grants = []
            registration.binding = held
            XCTAssertEqual(timed("a saved seq of \(saved)") { registration.binding?.seq }, loads, "a saved seq of \(saved)")
            await registration.syncRelay().value
            XCTAssertEqual(relay.requests.last { $0.method == "PUT" }?.body["seq"] as? Int, loads + 1, "the PUT after a saved seq of \(saved)")
        }
    }

    /// Counts a computer answers past any it keeps read as the most, a sum of two among them,
    /// and honest ones as sent.
    func testPilotLightCountsClampOnDecode() throws {
        let max = PilotLightStatus.AppCounts.maxCount
        for (sent, read) in [("9223372036854775807", max), ("-9223372036854775808", 0), ("2147483648", max), ("-1", 0), ("1000001", max), ("3", 3)] {
            let answer = #"{"active":false,"sleepPhoneLimit":\#(sent),"apps":[{"slug":"notes","refused":\#(sent),"phoneLimit":\#(sent),"missing":\#(sent),"old":\#(sent),"copiesOff":\#(sent)}]}"#
            var status = try timed("counts of \(sent)") { try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(answer.utf8)) }
            var counts = try XCTUnwrap(status.apps.first)
            XCTAssertEqual([counts.refused, counts.phoneLimit, counts.missing, counts.old, counts.copiesOff, status.sleepPhoneLimit], Array(repeating: read, count: 6), sent)
            guard read > 0 else { continue }
            counts.refused = 0
            status.apps = [counts]
            let line = timed("the card over \(sent)") { PilotLightTip.line(for: ["mac.t.ts.net": .status(status)], name: { slug, _ in slug }) }
            XCTAssertEqual(line, PilotLightCopy.cardMissed(app: "notes", count: read + read), sent)
        }
    }

    func testTheLockLoadsOverHostileValues() {
        swept("default \(LockManager.backgroundedKey)")
        let setting = LockManager(defaults: .throwaway(for: self)), previous = setting.lockAfterSeconds
        defer { setting.lockAfterSeconds = previous }
        setting.lockAfterSeconds = 60
        let saved = ["[-9223372036854775808,0]", "[-9223372036854775808,18446744073709551615]", "[9223372036854775807,18446744073709551615]",
                     "[-1,0]", "[0,0]", "[1e999,0]", "[0]", "[]", "\"x\"", "null"].map { #"{"boot":"b","at":{"_value":\#($0)}}"# } + ["", "{}", "[]"]
        for value in saved {
            let defaults = UserDefaults.throwaway(for: self)
            defaults.set(Data(value.utf8), forKey: LockManager.backgroundedKey)
            let lock = timed("backgrounded at \(value)") { LockManager(now: { .now }, boot: { "b" }, defaults: defaults) }
            XCTAssertTrue(lock.isLocked, "locked over \(value)")
            timed("the return over \(value)") {
                _ = lock.holdsLinks
                lock.willBecomeActive()
            }
        }
    }

    func testTheMailboxLedgerLoadsOverHostileFiles() throws {
        swept("file Library/Application%20Support/Ovenlight/mailbox.json")
        let file = folder.appendingPathComponent("mailbox.json")
        for value in Self.values {
            try write(#"{"kept":{"seq":5},"hostile":{"seq":\#(value),"etag":\#(value),"store":\#(value)}}"#, to: file)
            let ledger = MailboxLedger(file: file)
            let read = timed("a ledger holding \(value.prefix(40))") { ledger.read() }
            // One that doesn't decode starts over (MailboxLedger.read).
            XCTAssertNotNil(read)
            ledger.set(.init(seq: 6), for: "kept")
            XCTAssertEqual(MailboxLedger(file: file).read()?["kept"]?.seq, 6, "the ledger heals")
        }
        for (i, bytes) in Self.damaged.enumerated() {
            try bytes.write(to: file)
            XCTAssertEqual(timed("damaged ledger \(i)") { MailboxLedger(file: file).read() }, [:], "damaged \(i) starts over")
        }
        // As an honest writer left it, it reads as before.
        let store = UUID()
        try write(#"{"a":{"seq":9007199254740991,"etag":"e","store":"\#(store)"}}"#, to: file)
        XCTAssertEqual(MailboxLedger(file: file).read(), ["a": .init(seq: 9_007_199_254_740_991, etag: "e", store: store)])
    }

    /// Copies whose dates or person record are hostile open as a copy or none, warm runs over
    /// them, the copy beside stays, and an expired one still goes.
    func testCopiesLoadOverHostileFiles() throws {
        ["copies/*/copy.json", "people/*"].forEach { swept("file Library/Application%20Support/Ovenlight/\($0)") }
        let root = folder.appendingPathComponent("Ovenlight/copies", isDirectory: true), store = CopyStore(root: root)
        func manifest(_ made: String) -> String { #"{"version":1,"made":\#(made),"whoami":{"userId":"guest:p-sam"},"entries":[]}"# }
        let now = Date.now, expired = UUID(), good = UUID()
        try store.commit(manifest: Data(manifest("\"2026-10-01T14:02:07Z\"").utf8), fetched: now.addingTimeInterval(-40 * 86_400), for: expired)
        try store.commit(manifest: Data(manifest("\"2026-10-01T14:02:07Z\"").utf8), fetched: now, for: good)
        let dates = [#""0000-01-01T00:00:00Z""#, #""+10000-01-01T00:00:00Z""#, #""-999999999-01-01T00:00:00Z""#, #""""#, "null", "{}"] + Self.numbers
        let plains = dates.map { Data(#"{"fetched":\#($0),"manifest":\#(manifest($0))}"#.utf8) } + Self.damaged
        let people = root.deletingLastPathComponent().appendingPathComponent("people", isDirectory: true)
        try FileManager.default.createDirectory(at: people, withIntermediateDirectories: true)
        let hostile = try plains.enumerated().map { i, plain in
            let id = UUID(), directory = store.directory(for: id)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try plain.write(to: directory.appendingPathComponent("copy.json"))
            try Self.damaged[i % Self.damaged.count].write(to: people.appendingPathComponent(id.uuidString))
            return id
        }
        timed("warm over hostile copies") { _ = store.warm(now: now) }
        for (i, id) in hostile.enumerated() {
            timed("hostile copy \(i)") { _ = (store.copy(for: id, now: now), store.readStamp(for: id, now: now)) }
        }
        XCTAssertFalse(store.exists(expired), "an expired copy goes")
        XCTAssertNotNil(store.copy(for: good, now: now), "the copy beside stays")
    }

    /// Missed copies counted past any opening read as the most, so one more can't overflow, and
    /// honest counts load as saved.
    func testCopyMissesLoadOverHostileValues() throws {
        swept("file Library/Application%20Support/Ovenlight/\(CopyMisses.file)")
        let host = Self.chores.host, most = CopyMisses.most
        for (saved, read) in [(Int.max, most), (Int.min, 0), (-1, 0), (most + 1, most), (most, most), (3, 3), (0, 0)] {
            let folder = URL.throwaway(for: self)
            UnbackedRecord(file: folder.appendingPathComponent(CopyMisses.file))
                .write(Data(#"{"\#(host)":{"none":\#(saved),"old":\#(saved)},"guide.t.ts.net":{"none":2,"old":1}}"#.utf8))
            let misses = CopyMisses(directory: folder)
            XCTAssertEqual(timed("misses of \(saved)") { misses.counts(for: host) }, read == 0 ? nil : CopyMisses.Counts(none: read, old: read), "\(saved)")
            XCTAssertEqual(misses.counts(for: "guide.t.ts.net"), CopyMisses.Counts(none: 2, old: 1), "the one beside \(saved)")
            timed("the next opening over \(saved)") {
                misses.note(.none, for: host)
                misses.note(.old, for: host)
            }
            let sent = try XCTUnwrap(misses.counts(for: host))
            XCTAssertEqual(sent, CopyMisses.Counts(none: min(read + 1, most), old: min(read + 1, most)), "\(saved)")
            _ = PushRegistration.body(Data("{}".utf8), misses: sent)
            misses.clear(sent, for: host)
            XCTAssertNil(misses.counts(for: host), "\(saved) clears")
        }
    }

    private func write(_ text: String, to file: URL) throws {
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(text.utf8).write(to: file)
    }

    private static let census: [String: String] = {
        let url = Bundle(for: LaunchSweepTests.self).url(forResource: "launch-sweep-census", withExtension: "txt")
        let text = url.flatMap { try? String(contentsOf: $0, encoding: .utf8) } ?? ""
        return Dictionary(text.split(separator: "\n").filter { !$0.hasPrefix("#") }.map { line in
            let parts = line.split(separator: " ", maxSplits: 2).map(String.init)
            return ("\(parts[0]) \(parts[1])", parts.count > 2 ? parts[2] : "")
        }, uniquingKeysWith: { first, _ in first })
    }()

    /// A store this sweep writes into, which the census must list as swept.
    private func swept(_ store: String) {
        XCTAssertEqual(Self.census[store], "swept", "\(store) in launch-sweep-census.txt")
    }

    private static let numbers = ["0", "-1", "2147483647", "-2147483648", "9223372036854775807", "-9223372036854775808", "9007199254740993",
                                  "18446744073709551616", "-1e999", "1e999", "-0.0", "1e308"]

    /// Numbers, wrong types and a 4 MB string, for any one value in a JSON store.
    private static let values = numbers + [#""1""#, "{}", "[]", "null", "\"\(String(repeating: "a", count: 4 << 20))\""]

    /// Whole files: empty, invalid UTF-8, a duplicated key, and unknown keys.
    private static let damaged = [Data(), Data([0xC3, 0x28]), Data(#"[{"a":1,"a":2}]"#.utf8), Data(#"{"version":2,"future":[1]}"#.utf8)]
}
