import Combine
import CryptoKit
import UIKit
import UserNotifications
import XCTest
@testable import Ovenlight

/// The connector's sealed test messages (connector/testdata/push/vectors.json, which its
/// own tests open too), so a change on either side that breaks the other fails here.
struct PushVectors: Decodable {
    var privateKey: String
    var publicKey: String
    var vectors: [Vector]

    struct Vector: Decodable {
        var plain: String
        var sealed: String
    }

    static func load() throws -> PushVectors {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/push/vectors.json")
        return try JSONDecoder().decode(PushVectors.self, from: Data(contentsOf: file))
    }

    func key() throws -> Curve25519.KeyAgreement.PrivateKey {
        try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: XCTUnwrap(Data(base64Encoded: privateKey)))
    }
}

final class PushMessageTests: XCTestCase {
    func testOpensWhatTheConnectorSealed() throws {
        let vectors = try PushVectors.load()
        let key = try vectors.key()
        XCTAssertEqual(PushKeys.publicKey(of: key), vectors.publicKey)
        for vector in vectors.vectors {
            let opened = try PushSeal.open(vector.sealed, with: key)
            XCTAssertEqual(opened, try JSONDecoder().decode(PushMessage.self, from: Data(vector.plain.utf8)))
        }
        let app = try PushSeal.open(vectors.vectors[0].sealed, with: key)
        XCTAssertEqual(app.kind, "app")
        XCTAssertEqual(app.host, "chores.tailabc123.ts.net")
        XCTAssertEqual(app.title, "Bins tonight")
        XCTAssertEqual(app.at, Date(timeIntervalSince1970: 1_760_300_000))
        let down = try PushSeal.open(vectors.vectors[1].sealed, with: key)
        XCTAssertEqual(down.computer, "Riley's MacBook Pro")
        XCTAssertEqual(down.apps, ["Chores", "House Guide"])
        XCTAssertNil(down.more)
        let more = try PushSeal.open(vectors.vectors[2].sealed, with: key)
        XCTAssertEqual(more.apps, ["A", "B", "C"])
        XCTAssertEqual(more.more, 2)
        XCTAssertEqual(try XCTUnwrap(PushPresentation.of(more, now: more.at, seenBefore: false)).body,
                       "It may be asleep or offline, or its apps may need signing in to Tailscale again. A, B, C, and 2 more aren’t live until it’s back.")
        let held = try PushSeal.open(vectors.vectors[3].sealed, with: key)
        XCTAssertEqual(held.kind, "down")
        XCTAssertEqual(held.key, "MDEyMzQ1Njc4OTo7PD0-Pw")
        XCTAssertEqual(held.until, Date(timeIntervalSince1970: 1_760_328_000))
        let up = try PushSeal.open(vectors.vectors[4].sealed, with: key)
        XCTAssertEqual(up.kind, "up")
        XCTAssertEqual(up.computer, "Studio Mac")
        XCTAssertEqual(up.key, held.key, "the all-clear names the alert it replaces")
        XCTAssertEqual(up.id, "UFFSU1RVVldYWVpbXF1eXw")
        XCTAssertEqual(up.at, Date(timeIntervalSince1970: 1_760_329_200))
        XCTAssertNil(up.until)
        XCTAssertEqual(try XCTUnwrap(PushPresentation.of(up, now: up.at, seenBefore: false)).title, "Studio Mac is back")

        // Another key opens nothing, and neither does a cut message.
        XCTAssertThrowsError(try PushSeal.open(vectors.vectors[0].sealed, with: Curve25519.KeyAgreement.PrivateKey()))
        XCTAssertThrowsError(try PushSeal.open(String(vectors.vectors[0].sealed.dropLast(8)), with: key))
        XCTAssertThrowsError(try PushSeal.open("AAAA", with: key))
    }

    private func message(_ json: String) throws -> PushMessage {
        try JSONDecoder().decode(PushMessage.self, from: Data(json.utf8))
    }

    func testAppMessagesShowUnderTheAppAndComeQuietlyWhenOld() throws {
        let sealedAt = Date(timeIntervalSince1970: 1_760_300_000)
        let app = try message(#"{"v": 1, "kind": "app", "host": "chores.example.ts.net", "app": "Chores", "title": "Bins", "body": "Tonight", "path": "/today", "id": "a", "at": 1760300000}"#)
        let shown = try XCTUnwrap(PushPresentation.of(app, now: sealedAt.addingTimeInterval(60), seenBefore: false))
        XCTAssertEqual(shown, PushPresentation(title: "Bins", subtitle: "Chores", body: "Tonight", thread: "chores.example.ts.net",
                                               quiet: false))
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(app, now: sealedAt.addingTimeInterval(60), seenBefore: true)).quiet)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(app, now: sealedAt.addingTimeInterval(25 * 3600), seenBefore: false)).quiet)

        XCTAssertNil(PushPresentation.of(try message(#"{"v": 2, "kind": "app", "host": "h", "title": "t", "id": "a", "at": 1}"#), now: .now, seenBefore: false),
                     "a newer version keeps Apple’s generic text")
        XCTAssertNil(PushPresentation.of(try message(#"{"v": 1, "kind": "live", "id": "a", "at": 1}"#), now: .now, seenBefore: false))
        XCTAssertNil(PushPresentation.of(try message(#"{"v": 1, "kind": "app", "host": "h", "title": "", "id": "a", "at": 1}"#), now: .now, seenBefore: false))
    }

    func testTheSleepAlertNamesTheComputerAndItsApps() throws {
        let sealedAt = Date(timeIntervalSince1970: 1_760_300_000)
        func alert(_ apps: [String], more: Int = 0) throws -> PushPresentation {
            let json = try String(decoding: JSONSerialization.data(withJSONObject: ["v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": apps,
                                                                                     "more": more, "id": "d", "at": 1_760_300_000]), as: UTF8.self)
            return try XCTUnwrap(PushPresentation.of(try message(json), now: sealedAt.addingTimeInterval(11 * 60), seenBefore: false))
        }
        let one = try alert(["Chores"])
        XCTAssertEqual(one.title, "Riley’s Mac can’t be reached")
        XCTAssertEqual(one.body, "It may be asleep or offline, or its apps may need signing in to Tailscale again. Chores isn’t live until it’s back.")
        XCTAssertFalse(one.quiet)
        XCTAssertEqual(try alert(["Chores", "House Guide"]).body, "It may be asleep or offline, or its apps may need signing in to Tailscale again. Chores and House Guide aren’t live until it’s back.")
        XCTAssertEqual(try alert(["A", "B", "C", "D", "E"]).body, "It may be asleep or offline, or its apps may need signing in to Tailscale again. A, B, C, and 2 more aren’t live until it’s back.")
        XCTAssertEqual(try alert(["A"], more: 1).body, "It may be asleep or offline, or its apps may need signing in to Tailscale again. A and 1 more aren’t live until it’s back.")
        XCTAssertEqual(try alert([]).body, "It may be asleep or offline, or its apps may need signing in to Tailscale again. Your apps on it aren’t live until it’s back.")
        XCTAssertEqual(try alert(["A"], more: .max).body, "It may be asleep or offline, or its apps may need signing in to Tailscale again. A and 999 more aren’t live until it’s back.",
                       "a count that would overflow")
    }

    /// Notifications arriving together each note what they showed: none is lost to another's
    /// write.
    func testMessagesNotedAtOnceAreAllKept() throws {
        let seen = store()
        let now = Date(timeIntervalSince1970: 1_760_300_060)
        let at = Int(now.timeIntervalSince1970)
        DispatchQueue.concurrentPerform(iterations: 200) { i in
            _ = seen.present(Self.message(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "key": "c\#(i)", "id": "m\#(i)", "at": \#(at)}"#),
                             key: "c\(i)", now: now)
        }
        let records = try JSONSerialization.jsonObject(with: Data(contentsOf: seen.file)) as? [String: Any]
        XCTAssertEqual((records?["seen"] as? [String: Double])?.count, 200)
        for i in 0..<200 {
            let late = Self.message(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "key": "c\#(i)", "id": "l\#(i)", "at": \#(at - 1)}"#)
            guard case .newer = seen.present(late, key: "c\(i)", now: now) else { return XCTFail("c\(i) shows what is newer") }
        }
    }

    /// An alert stamped a day ahead, as a relay lying about its time can have it, that the relay
    /// sends again a day later still comes quietly: it was shown already.
    func testAnAlertReplayedWithItsTimeADayAheadComesQuietly() throws {
        let seen = store()
        let t0 = 1_760_300_000
        let down = Self.message(#"{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "key": "k", "id": "x", "at": \#(t0 + 86400)}"#)
        guard case .shown(let first?) = seen.present(down, key: "k", now: Date(timeIntervalSince1970: TimeInterval(t0))) else { return XCTFail("shown") }
        XCTAssertFalse(first.quiet)
        guard case .shown(let replay?) = seen.present(down, key: "k", now: Date(timeIntervalSince1970: TimeInterval(t0 + 86400 + 60))) else {
            return XCTFail("shown")
        }
        XCTAssertTrue(replay.quiet)
    }

    private static func message(_ json: String) -> PushMessage {
        // A message the tests spell out is well formed.
        try! JSONDecoder().decode(PushMessage.self, from: Data(json.utf8))
    }

    /// The worst case for a real alert, just over 50 minutes, with 2 more for delivery and rounded
    /// up (docs/protocol.md, the sleep alert). Older, it's one the relay sends again, and
    /// interrupts nobody.
    func testAnAlertIsFreshForFiftyThreeMinutes() throws {
        let sealedAt = Date(timeIntervalSince1970: 1_760_300_000)
        let down = try message(#"{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "id": "d", "at": 1760300000}"#)
        XCTAssertFalse(try XCTUnwrap(PushPresentation.of(down, now: sealedAt.addingTimeInterval(51 * 60), seenBefore: false)).quiet)
        XCTAssertFalse(try XCTUnwrap(PushPresentation.of(down, now: sealedAt.addingTimeInterval(52 * 60), seenBefore: false)).quiet)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(down, now: sealedAt.addingTimeInterval(54 * 60), seenBefore: false)).quiet)
    }

    /// An alert that would have landed in the owner's quiet hours is sealed with their end
    /// (`until`), and the relay sends it once they're over: it's fresh from then, not from
    /// the last check-in hours before.
    func testAnAlertHeldToTheEndOfQuietHoursSounds() throws {
        let sealedAt = Date(timeIntervalSince1970: 1_760_300_000), until = sealedAt.addingTimeInterval(8 * 3600)
        let down = try message(#"{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "key": "k", "id": "d", "at": 1760300000, "until": 1760328800}"#)
        XCTAssertEqual(down.until, until)
        XCTAssertEqual(down.key, "k")
        XCTAssertFalse(try XCTUnwrap(PushPresentation.of(down, now: until.addingTimeInterval(22 * 60), seenBefore: false)).quiet)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(down, now: until.addingTimeInterval(54 * 60), seenBefore: false)).quiet)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(down, now: until.addingTimeInterval(60), seenBefore: true)).quiet)
        let early = try message(#"{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "id": "d", "at": 1760300000, "until": 1760290000}"#)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(early, now: sealedAt.addingTimeInterval(54 * 60), seenBefore: false)).quiet,
                      "counted from the later of the two")
    }

    /// The phone keeps quiet hours too: an alert that arrives well before the end of the
    /// quiet hours it was held to comes quietly.
    func testAnAlertBeforeTheEndOfQuietHoursComesQuietly() throws {
        let until = Date(timeIntervalSince1970: 1_760_328_800)
        let down = try message(#"{"v": 1, "kind": "down", "computer": "Mac", "apps": [], "key": "k", "id": "d", "at": 1760300000, "until": 1760328800}"#)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(down, now: until.addingTimeInterval(-3600), seenBefore: false)).quiet)
        XCTAssertTrue(try XCTUnwrap(PushPresentation.of(down, now: until.addingTimeInterval(-6 * 60), seenBefore: false)).quiet)
        XCTAssertFalse(try XCTUnwrap(PushPresentation.of(down, now: until.addingTimeInterval(-4 * 60), seenBefore: false)).quiet,
                       "a relay's clock a little ahead")
        XCTAssertFalse(try XCTUnwrap(PushPresentation.of(down, now: until, seenBefore: false)).quiet)
    }

    /// An all-clear with no `key` can't say which alert it clears, so it isn't laid out: it
    /// comes quietly with the relay's generic text, as a message that can't be opened does.
    func testAnUpWithoutAKeyShowsNothing() throws {
        let up = try message(#"{"v": 1, "kind": "up", "computer": "Mac", "id": "u", "at": 1760300000}"#)
        XCTAssertNil(PushPresentation.of(up, now: up.at, seenBefore: false))
        let blank = try message(#"{"v": 1, "kind": "up", "computer": "Mac", "key": "", "id": "u", "at": 1760300000}"#)
        XCTAssertNil(PushPresentation.of(blank, now: blank.at, seenBefore: false))
    }

    /// The extension out of time shows what Apple delivered, quietly, with the sealed message and
    /// its tap target left off.
    func testWhatArrivedShowsQuietlyAndOpensNothingWhenTheExtensionIsOutOfTime() {
        let arrived = UNMutableNotificationContent()
        arrived.title = "Notification"
        arrived.sound = .default
        arrived.interruptionLevel = .timeSensitive
        arrived.userInfo = ["s": "sealed", "key": "k"]
        let shown = PushRendering.unopened(arrived)
        XCTAssertEqual(shown.title, "Notification")
        XCTAssertNil(shown.sound)
        XCTAssertEqual(shown.interruptionLevel, .passive)
        XCTAssertTrue(shown.userInfo.isEmpty)
    }

    /// Out of time after opening the message, which recorded it as shown, the extension hands
    /// what it opened: a resend would come quietly, so the quiet form would lose it.
    func testOutOfTimeTheExtensionHandsWhatItAlreadyOpened() {
        let arrived = UNMutableNotificationContent()
        arrived.title = "Notification"
        arrived.sound = .default
        var handoff = PushHandoff(arrived: arrived)
        XCTAssertEqual(handoff.onExpiry.title, "Notification")
        XCTAssertNil(handoff.onExpiry.sound, "nothing opened yet: what arrived, quietly")
        let opened = UNMutableNotificationContent()
        opened.title = "Riley’s Mac is asleep"
        opened.sound = .default
        handoff.computed = opened
        XCTAssertEqual(handoff.onExpiry.title, "Riley’s Mac is asleep")
        XCTAssertNotNil(handoff.onExpiry.sound)
    }

    /// The all-clear (`up`) opens only under one of the owner's own apps' keys, as the
    /// alert does.
    func testAnUpOpensOnlyUnderAnOwnersKey() throws {
        let key = Curve25519.KeyAgreement.PrivateKey()
        let up = try PilotLightTest.seal(Data(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k", "id": "u", "at": 1760300000}"#.utf8),
                                         to: key.publicKey)
        func keys(owner: Bool) -> [PushKeys.AppKey] { [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: owner, key: key)] }
        XCTAssertEqual(PushRendering.open(up, keys: keys(owner: true))?.kind, "up")
        XCTAssertNil(PushRendering.open(up, keys: keys(owner: false)), "a shared app’s computer sends no all-clear")
        XCTAssertNil(PushRendering.target(of: ["s": up], keys: keys(owner: true)), "it opens Ovenlight, not an app")
    }

    /// The all-clear says the computer is back, always quietly, in the computers thread,
    /// and takes the place of that computer's alert (by `key`) in Notification Center. APNs
    /// replaces it by the collapse ID too, but a delivery without one, as on the simulator,
    /// relies on this.
    func testAnUpReplacesItsComputersAlert() async throws {
        let key = Curve25519.KeyAgreement.PrivateKey()
        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: key)]
        let seen = store()
        let now = Date(timeIntervalSince1970: 1_760_300_600)
        func delivered(_ json: String) throws -> UNNotificationContent {
            let content = UNMutableNotificationContent()
            content.title = "Ovenlight"
            content.sound = .default
            content.userInfo = ["s": try PilotLightTest.seal(Data(json.utf8), to: key.publicKey)]
            return PushRendering.content(for: content, keys: keys, seen: seen, now: now)
        }
        let down = try delivered(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": [], "key": "k1", "id": "d1", "at": 1760300000}"#)
        let other = try delivered(#"{"v": 1, "kind": "down", "computer": "Den PC", "apps": [], "key": "k2", "id": "d2", "at": 1760300000}"#)
        let up = try delivered(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k1", "id": "u1", "at": 1760300500}"#)
        XCTAssertEqual(down.userInfo["key"] as? String, "k1")
        XCTAssertEqual(up.title, "Riley’s Mac is back")
        XCTAssertEqual(up.body, "Your apps on it are live again.")
        XCTAssertEqual(up.threadIdentifier, "computers")
        XCTAssertEqual(up.interruptionLevel, .passive, "always quiet")
        XCTAssertNil(up.sound)
        XCTAssertEqual(up.userInfo["key"] as? String, "k1")

        let center = UNUserNotificationCenter.current()
        _ = try? await center.requestAuthorization(options: [.alert, .provisional])
        // On a device APNs makes the collapse ID the request's identifier, so the incoming
        // all-clear may share one with what's shown: that one stays.
        let ids = ["\(#function).down", "\(#function).other", "\(#function).incoming"]
        defer { center.removeDeliveredNotifications(withIdentifiers: ids) }
        for (id, content) in zip(ids, [down, other, up]) {
            let shown = content.mutableCopy() as! UNMutableNotificationContent
            shown.interruptionLevel = .passive
            try await center.add(UNNotificationRequest(identifier: id, content: shown, trigger: nil))
        }
        func shown() async -> Set<String> { Set(await center.deliveredNotifications().map(\.request.identifier)).intersection(ids) }
        for _ in 0..<50 where await shown().count < 3 { try await Task.sleep(for: .milliseconds(100)) }
        let before = await shown()
        XCTAssertEqual(before, Set(ids))
        await withCheckedContinuation { done in
            PushRendering.replace(with: up, identifier: "\(#function).incoming", center: center) { done.resume() }
        }
        for _ in 0..<50 where await shown().count > 2 { try await Task.sleep(for: .milliseconds(100)) }
        let after = await shown()
        XCTAssertEqual(after, ["\(#function).other", "\(#function).incoming"], "only the alert for the computer that's back goes")
    }

    func testRenderingOpensReplacesAndRemembers() throws {
        let vectors = try PushVectors.load()
        let key = try vectors.key()
        let seen = store()
        let delivered = UNMutableNotificationContent()
        delivered.title = "Ovenlight"
        delivered.body = "New notification"
        delivered.sound = .default
        // A level the relay set is the relay's choice, which a notification shows none of.
        delivered.interruptionLevel = .timeSensitive
        delivered.userInfo = ["s": vectors.vectors[0].sealed, "aps": ["mutable-content": 1]]
        let now = Date(timeIntervalSince1970: 1_760_300_060)

        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: key)]
        let shown = PushRendering.content(for: delivered, keys: keys, seen: seen, now: now)
        XCTAssertEqual(shown.title, "Bins tonight")
        XCTAssertEqual(shown.subtitle, "Chores")
        XCTAssertEqual(shown.body, "Green bin out by 8. Thanks!")
        XCTAssertEqual(shown.threadIdentifier, "chores.tailabc123.ts.net")
        XCTAssertEqual(shown.userInfo as? [String: String], ["s": vectors.vectors[0].sealed], "only the sealed form stays, for a tap")
        let tap = try XCTUnwrap(PushRendering.target(of: shown.userInfo, keys: keys))
        XCTAssertEqual(tap.host, "chores.tailabc123.ts.net")
        XCTAssertEqual(tap.path, "/today")
        XCTAssertEqual(shown.interruptionLevel, .active)
        XCTAssertNotNil(shown.sound)
        XCTAssertEqual(PushRegistration.presentation(of: shown), [.banner, .list, .sound], "while Ovenlight is open")

        let again = PushRendering.content(for: delivered, keys: keys, seen: seen, now: now.addingTimeInterval(5))
        XCTAssertEqual(again.title, "Bins tonight")
        XCTAssertEqual(again.interruptionLevel, .passive, "the same message again comes quietly")
        XCTAssertNil(again.sound)
        XCTAssertEqual(PushRegistration.presentation(of: again), [.list], "with no banner while Ovenlight is open")

        // Without the key, or with a message it can't open, the relay's generic text stays, and
        // comes quietly: anyone holding the token could send it.
        for (content, keys) in [(delivered, []), (with(delivered, sealed: "AAAA"), keys)] as [(UNNotificationContent, [PushKeys.AppKey])] {
            let kept = PushRendering.content(for: content, keys: keys, seen: seen, now: now)
            XCTAssertEqual(kept.title, "Ovenlight")
            XCTAssertEqual(kept.body, "New notification")
            XCTAssertEqual(kept.interruptionLevel, .passive)
            XCTAssertNil(kept.sound)
            XCTAssertEqual(PushRegistration.presentation(of: kept), [.list])
            XCTAssertTrue(kept.userInfo.isEmpty)
        }
    }

    /// An app muted on this iPhone whose connector sends anyway, or before it hears, never
    /// alerts. The mute rides on the app's key, which the extension reads.
    @MainActor
    func testAnAppTurnedOffInItsMenuNeverAlerts() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let registration = PushRegistration(defaults: defaults, directory: folder)
        registration.setOn(false, for: app)
        XCTAssertNotNil(registration.due(app))
        XCTAssertEqual(PushKeys.all()?.map(\.muted), [true], "the extension can tell")
        registration.setOn(true, for: app)
        XCTAssertEqual(PushKeys.all()?.map(\.muted), [false])
        registration.setOn(false, for: app)
        XCTAssertEqual(PushKeys.all()?.map(\.muted), [true])

        let vectors = try PushVectors.load()
        let seen = store()
        let delivered = UNMutableNotificationContent()
        delivered.sound = .default
        delivered.userInfo = ["s": vectors.vectors[0].sealed]
        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: try vectors.key(), muted: true)]
        let shown = PushRendering.content(for: delivered, keys: keys, seen: seen, now: Date(timeIntervalSince1970: 1_760_300_060))
        XCTAssertEqual(shown.title, "Bins tonight")
        XCTAssertEqual(shown.interruptionLevel, .passive)
        XCTAssertNil(shown.sound)
        XCTAssertEqual(PushRegistration.presentation(of: shown), [.list])
    }

    /// The share notification leads into Ovenlight, so with Ovenlight open it shows nothing:
    /// the picker is already there, or comes up at the next look.
    func testTheShareNotificationStaysQuietInsideOvenlight() {
        let content = UNMutableNotificationContent()
        content.body = "Choose an app to share it with."
        let share = UNNotificationRequest(identifier: ShareHandoff.notification, content: content, trigger: nil)
        XCTAssertEqual(PushRegistration.presentation(of: share), [])
        let other = UNNotificationRequest(identifier: "other", content: content, trigger: nil)
        XCTAssertEqual(PushRegistration.presentation(of: other), [.banner, .list, .sound])
    }

    /// A tap opens only what a key opens: a host and path the relay adds in the clear open
    /// nothing, with or without a sealed message, and the sleep alert opens no app.
    func testATapOpensOnlyWhatAKeyOpens() throws {
        let vectors = try PushVectors.load()
        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: try vectors.key())]
        let plain: [AnyHashable: Any] = ["host": "chores.tailabc123.ts.net", "path": "/delete?id=1"]
        XCTAssertNil(PushRendering.target(of: plain, keys: keys))
        XCTAssertNil(PushRendering.target(of: plain.merging(["s": "AAAA"]) { $1 }, keys: keys))
        XCTAssertNil(PushRendering.target(of: ["s": vectors.vectors[1].sealed], keys: keys), "the sleep alert opens Ovenlight, not an app")
        let sealed = PushRendering.target(of: plain.merging(["s": vectors.vectors[0].sealed]) { $1 }, keys: keys)
        XCTAssertEqual(sealed?.path, "/today", "the sealed page wins over the clear one")

        let delivered = UNMutableNotificationContent()
        delivered.userInfo = plain
        XCTAssertTrue(PushRendering.content(for: delivered, keys: keys, seen: store(), now: .now).userInfo.isEmpty)
    }

    /// A connector holds only its own apps' keys: a message that opens with one app's key
    /// but names another app's host is refused, as is a sleep alert from a shared app's.
    func testAMessageOpensOnlyAsTheAppWhoseKeyOpensIt() throws {
        let vectors = try PushVectors.load()
        let key = try vectors.key()
        let app = vectors.vectors[0].sealed, down = vectors.vectors[1].sealed
        func keys(_ host: String, owner: Bool) -> [PushKeys.AppKey] { [PushKeys.AppKey(account: PushKeys.account(host), owner: owner, key: key)] }
        XCTAssertEqual(PushRendering.open(app, keys: keys("chores.tailabc123.ts.net", owner: false))?.title, "Bins tonight")
        XCTAssertNil(PushRendering.open(app, keys: keys("bank.tailother.ts.net", owner: true)), "another app’s key")
        XCTAssertEqual(PushRendering.open(down, keys: keys("chores.tailabc123.ts.net", owner: true))?.kind, "down")
        XCTAssertNil(PushRendering.open(down, keys: keys("chores.tailabc123.ts.net", owner: false)), "a shared app’s computer sends no sleep alert")
        // Of several keys, the one that opens the message decides.
        let others = [PushKeys.AppKey(account: PushKeys.account("bank.tailother.ts.net"), owner: true, key: Curve25519.KeyAgreement.PrivateKey())]
        XCTAssertEqual(PushRendering.open(app, keys: others + keys("chores.tailabc123.ts.net", owner: false))?.host, "chores.tailabc123.ts.net")
    }

    /// A store in a folder of its own, gone at the test's end.
    private func store() -> PushSeen {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("PushSeen-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
        return PushSeen(file: folder.appendingPathComponent("push-seen.json"))
    }

    private func with(_ content: UNMutableNotificationContent, sealed: String) -> UNMutableNotificationContent {
        let copy = content.mutableCopy() as! UNMutableNotificationContent
        copy.userInfo = ["s": sealed]
        return copy
    }

    private func sleepAlerts() -> (String, Date) throws -> UNNotificationContent {
        let key = Curve25519.KeyAgreement.PrivateKey()
        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: key)]
        let seen = store()
        return { json, now in
            let content = UNMutableNotificationContent()
            content.title = "Ovenlight"
            content.sound = .default
            content.userInfo = ["s": try PilotLightTest.seal(Data(json.utf8), to: key.publicKey)]
            return PushRendering.content(for: content, keys: keys, seen: seen, now: now)
        }
    }

    /// A relay's resend, or an out-of-order delivery, brings an old alert after the all-clear:
    /// it shows the all-clear again, quietly, and the next outage's alert still sounds.
    func testALateAlertDoesntReplaceItsAllClear() throws {
        let render = sleepAlerts()
        let now = Date(timeIntervalSince1970: 1_760_301_300)
        let up = try render(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k1", "id": "u1", "at": 1760301200}"#, now)
        let late = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d1", "at": 1760300000}"#, now)
        XCTAssertEqual(late.title, up.title)
        XCTAssertEqual(late.body, up.body)
        XCTAssertEqual(late.userInfo["key"] as? String, "k1")
        XCTAssertEqual(late.interruptionLevel, .passive)
        XCTAssertNil(late.sound)
        let next = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d2", "at": 1760302000}"#,
                              now.addingTimeInterval(800))
        XCTAssertEqual(next.title, "Riley’s Mac can’t be reached")
        XCTAssertEqual(next.interruptionLevel, .timeSensitive, "the next outage's alert still sounds")
    }

    /// A sleep alert that sounds comes through a Focus, as time sensitive. One that comes
    /// quietly, as well before the end of the quiet hours it was held to, stays passive.
    func testOnlyASleepAlertThatSoundsIsTimeSensitive() throws {
        let render = sleepAlerts()
        let until = Date(timeIntervalSince1970: 1_760_328_800)
        let early = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d1", "at": 1760300000, "until": 1760328800}"#,
                               until.addingTimeInterval(-3600))
        XCTAssertEqual(early.interruptionLevel, .passive)
        let due = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k2", "id": "d2", "at": 1760300000, "until": 1760328800}"#,
                             until)
        XCTAssertEqual(due.interruptionLevel, .timeSensitive)
        XCTAssertEqual(PushRegistration.presentation(of: due), [.banner, .list, .sound], "while Ovenlight is open")
    }

    func testALateAllClearDoesntReplaceANewerAlert() throws {
        let render = sleepAlerts()
        let now = Date(timeIntervalSince1970: 1_760_302_100)
        let down = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d2", "at": 1760302000}"#, now)
        let late = try render(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k1", "id": "u1", "at": 1760301200}"#, now)
        XCTAssertEqual(late.title, down.title)
        XCTAssertEqual(late.body, down.body)
        // A check-in seals its alert and the all-clear it owes with the same time: the alert wins.
        let tied = try render(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k1", "id": "u2", "at": 1760302000}"#, now)
        XCTAssertEqual(tied.title, down.title)
    }

    /// A check-in seals its alert and the all-clear it owes with the same time, and the two can
    /// arrive together: whichever the extension takes second sees the first, so the alert is
    /// what the computer shows in the end, however they interleave.
    func testAnAlertAndItsAllClearArrivingTogetherLeaveTheAlert() throws {
        let key = Curve25519.KeyAgreement.PrivateKey()
        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: key)]
        let seen = store()
        let now = Date(timeIntervalSince1970: 1_760_302_100)
        let pairs = 400
        var arrivals: [UNMutableNotificationContent] = []
        for i in 0..<pairs {
            for kind in ["down", "up"] {
                let content = UNMutableNotificationContent()
                content.userInfo = ["s": try PilotLightTest.seal(
                    Data(#"{"v": 1, "kind": "\#(kind)", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k\#(i)", "id": "\#(kind)\#(i)", "at": 1760302000}"#.utf8),
                    to: key.publicKey)]
                arrivals.append(content)
            }
        }
        let arrived = arrivals
        DispatchQueue.concurrentPerform(iterations: arrived.count) { n in
            _ = PushRendering.content(for: arrived[n], keys: keys, seen: seen, now: now)
        }
        for i in 0..<pairs {
            let late = Self.message(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "key": "k\#(i)", "id": "late\#(i)", "at": \#(1760302000 - 3600)}"#)
            guard case .newer(_, let newest) = seen.present(late, key: "k\(i)", now: now) else { return XCTFail("k\(i) shows what is newer") }
            XCTAssertEqual(newest.title, "Riley’s Mac can’t be reached", "k\(i)")
        }
    }

    /// A computer whose clock ran ahead, then was put right, still alerts: its message from the
    /// future counts as sent when it came.
    func testAClockThatRanAheadDoesntHoldBackLaterAlerts() throws {
        let render = sleepAlerts()
        let now = Date(timeIntervalSince1970: 1_760_301_300)
        _ = try render(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k1", "id": "u1", "at": \#(1_760_301_300 + 3 * 86_400)}"#, now)
        let down = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d1", "at": \#(1_760_301_300 + 600)}"#,
                              now.addingTimeInterval(700))
        XCTAssertEqual(down.title, "Riley’s Mac can’t be reached")
        XCTAssertEqual(down.interruptionLevel, .timeSensitive, "the alert sounds")
    }

    /// A computer whose clock runs a few minutes ahead: an older alert that comes late still
    /// shows what is newer, not itself as news.
    func testALateAlertFromAClockAFewMinutesAheadStillShowsWhatIsNewer() throws {
        let render = sleepAlerts()
        let now = Date(timeIntervalSince1970: 1_760_301_300)
        let up = try render(#"{"v": 1, "kind": "up", "computer": "Riley’s Mac", "key": "k1", "id": "u1", "at": \#(1_760_301_300 + 60)}"#, now)
        let late = try render(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d1", "at": \#(1_760_301_300 + 30)}"#,
                              now.addingTimeInterval(5))
        XCTAssertEqual(late.title, up.title)
        XCTAssertEqual(late.interruptionLevel, .passive)
        XCTAssertNil(late.sound)
    }

    func testSeenForgetsAfterADay() throws {
        let seen = store()
        let now = Date(timeIntervalSince1970: 1_760_300_000)
        // Each arrives as it is sent, so only its ID can make it a repeat.
        func quiet(_ id: String, at when: Date) -> Bool? {
            let json = #"{"v": 1, "kind": "app", "host": "chores.tailabc123.ts.net", "title": "Hi", "id": "\#(id)", "at": \#(Int(when.timeIntervalSince1970))}"#
            guard case .shown(let shown?) = seen.present(Self.message(json), key: nil, now: when) else { return nil }
            return shown.quiet
        }
        XCTAssertEqual(quiet("a", at: now), false)
        XCTAssertEqual(quiet("a", at: now.addingTimeInterval(60)), true)
        XCTAssertEqual(quiet("b", at: now), false)
        XCTAssertEqual(quiet("a", at: now.addingTimeInterval(PushPresentation.appNews + 120)), false, "a day on, its ID is forgotten")
    }

    /// What was shown stays out of preferences, which a backup carries: the IDs, and the words
    /// last shown for a computer, its name and its apps' names, live in a file kept out of
    /// backups.
    func testWhatWasShownStaysOutOfBackedUpPreferences() throws {
        let seen = store()
        let key = Curve25519.KeyAgreement.PrivateKey()
        let keys = [PushKeys.AppKey(account: PushKeys.account("chores.tailabc123.ts.net"), owner: true, key: key)]
        let now = Date(timeIntervalSince1970: 1_760_300_600)
        let content = UNMutableNotificationContent()
        content.userInfo = ["s": try PilotLightTest.seal(
            Data(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "apps": ["Chores"], "key": "k1", "id": "d1", "at": 1760300500}"#.utf8),
            to: key.publicKey)]
        XCTAssertEqual(PushRendering.content(for: content, keys: keys, seen: seen, now: now).title, "Riley’s Mac can’t be reached")
        XCTAssertEqual(try seen.file.deletingLastPathComponent().resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
        let late = Self.message(#"{"v": 1, "kind": "down", "computer": "Riley’s Mac", "key": "k1", "id": "d0", "at": 1760300400}"#)
        guard case .newer(_, let newest) = seen.present(late, key: "k1", now: now) else { return XCTFail("the file still says what is newer") }
        XCTAssertEqual(newest.title, "Riley’s Mac can’t be reached")
    }

    /// A record saved but unreadable, as every file is before the first unlock, is neither
    /// written over nor removed: the launch would read it as nothing and lose it.
    func testAnUnreadableRecordIsNeverReplaced() throws {
        let record = UnbackedRecord(file: URL.throwaway(for: self).appendingPathComponent("record.json"))
        let saved = Data(#"["chores.t.ts.net"]"#.utf8), files = FileManager.default
        record.write(saved)
        try files.setAttributes([.posixPermissions: 0], ofItemAtPath: record.file.path)
        XCTAssertNil(record.read())
        record.write(Data("[]".utf8))
        record.write(nil)
        try files.setAttributes([.posixPermissions: 0o644], ofItemAtPath: record.file.path)
        XCTAssertEqual(record.read(), saved)
    }
}

/// Hands `init(coder:)` its values by key: a notification and its response have no other way
/// to be made outside iOS. The keys are iOS's own archive keys, so a test that breaks after an
/// iOS update points here, not at the app.
private final class Fields: NSCoder {
    let fields: [String: Any]
    init(_ fields: [String: Any]) { self.fields = fields }
    override var allowsKeyedCoding: Bool { true }
    override func containsValue(forKey key: String) -> Bool { fields[key] != nil }
    override func decodeObject(forKey key: String) -> Any? { fields[key] }
    override func __decodeObject(ofClasses classes: Set<AnyHashable>?, forKey key: String) -> Any? { fields[key] }
}

@MainActor
final class PushRegistrationTests: XCTestCase {
    /// No test starts with the requests of the tests before it.
    override func setUp() {
        StubProtocol.seen = []
    }

    /// The trial's reminder says to cancel in Settings: its tap opens the Pilot Light screen,
    /// which manages the subscription. A remote push with its marker opens nothing.
    func testTheTrialRemindersTapOpensPilotLight() {
        XCTAssertEqual(PushRegistration.tap(of: TrialReminder.content(ends: .now, price: "$4.99 a month").userInfo, remote: false, keys: []), .pilotLight)
        XCTAssertNil(PushRegistration.tap(of: TrialReminder.content(ends: .now, price: "$4.99 a month").userInfo, remote: true, keys: []), "a remote push chose the tap")
        XCTAssertNil(PushRegistration.tap(of: [:], remote: false, keys: []))
    }

    /// A sleep alert or its all-clear opens the Pilot Light screen, where the computer's row
    /// leads to the switch that turns the alert off, once an owner's key opens it. Only the
    /// sealed kind counts: nothing in the clear, and nothing a held key doesn't open.
    func testATapOnASleepAlertOpensPilotLight() throws {
        let vectors = try PushVectors.load()
        let down = vectors.vectors[1].sealed, up = vectors.vectors[4].sealed, app = vectors.vectors[0].sealed
        let host = "chores.tailabc123.ts.net"
        func keys(_ key: Curve25519.KeyAgreement.PrivateKey, owner: Bool = true) -> [PushKeys.AppKey] {
            [PushKeys.AppKey(account: PushKeys.account(host), owner: owner, key: key)]
        }
        let held = keys(try vectors.key()), other = keys(Curve25519.KeyAgreement.PrivateKey())
        XCTAssertEqual(PushRegistration.tap(of: ["s": down], remote: true, keys: held), .pilotLight)
        XCTAssertEqual(PushRegistration.tap(of: ["s": up], remote: true, keys: held), .pilotLight)
        XCTAssertNil(PushRegistration.tap(of: ["s": down], remote: true, keys: other), "no held key opens it")
        XCTAssertNil(PushRegistration.tap(of: ["s": up], remote: true, keys: other), "no held key opens it")
        XCTAssertNil(PushRegistration.tap(of: ["s": down], remote: true, keys: keys(try vectors.key(), owner: false)),
                     "a shared app's computer sends no sleep alert")
        XCTAssertNil(PushRegistration.tap(of: ["kind": "down", "key": "k"], remote: true, keys: held), "a kind in the clear")
        XCTAssertNil(PushRegistration.tap(of: ["kind": "down", "s": "AAAA"], remote: true, keys: held), "a kind in the clear")
        XCTAssertNil(PushRegistration.tap(of: ["kind": "down", "s": down], remote: true, keys: other), "a kind in the clear")
        XCTAssertEqual(PushRegistration.tap(of: ["s": app, "kind": "down"], remote: true, keys: held),
                       .app(host: host, path: "/today", sealed: app, node: nil), "an app's message opens its app")
    }

    /// The reminder's tap waits, like an app's, while an unsent invite link or a feedback
    /// draft holds the screen.
    func testTheTrialRemindersTapWaitsForAHold() {
        let router = Router()
        let hold = UUID()
        router.hold(hold, true)
        PushRegistration.shared.open(.pilotLight, with: router)
        XCTAssertNil(router.sheet)
        router.hold(hold, false)
        guard case .pilotLight = router.sheet else { return XCTFail("\(String(describing: router.sheet))") }
    }

    /// iOS hands a tap to the delegate on the main thread, and UIKit stops the app when the
    /// tap launched or resumed it and the answer comes on another thread. The answer comes on
    /// the main thread, once the tap has opened what it opens.
    func testATapIsAnsweredOnTheMainThread() async throws {
        let response = try XCTUnwrap(UNNotificationResponse(coder: Fields(["notification": try trialReminder(),
                                                                           "actionIdentifier": UNNotificationDefaultActionIdentifier])))
        XCTAssertEqual(response.notification.request.identifier, TrialReminder.ids[0])
        XCTAssertEqual(response.actionIdentifier, UNNotificationDefaultActionIdentifier)
        let registration = PushRegistration(defaults: .throwaway(for: self), directory: .throwaway(for: self))
        let router = Router()
        registration.router = router
        let answered = expectation(description: "answered")
        var answer: (onMain: Bool, opened: Bool)?
        let delegate: UNUserNotificationCenterDelegate = registration
        delegate.userNotificationCenter?(.current(), didReceive: response, withCompletionHandler: {
            // The sheet is read only on the main thread, where it lives.
            let onMain = Thread.isMainThread
            let opened = onMain && MainActor.assumeIsolated {
                guard case .pilotLight = router.sheet else { return false }
                return true
            }
            answer = (onMain, opened)
            answered.fulfill()
        })
        await fulfillment(of: [answered], timeout: 10)
        XCTAssertEqual(answer?.onMain, true)
        XCTAssertEqual(answer?.opened, true, "answered before the tap opened the Pilot Light screen")
    }

    /// A notification shown while Ovenlight is in front is answered on the main thread too,
    /// with the options `presentation(of:)` gives it.
    func testAShownNotificationIsAnsweredOnTheMainThread() async throws {
        let notification = try trialReminder()
        let registration = PushRegistration(defaults: .throwaway(for: self), directory: .throwaway(for: self))
        let answered = expectation(description: "answered")
        var answer: (onMain: Bool, options: UNNotificationPresentationOptions)?
        let delegate: UNUserNotificationCenterDelegate = registration
        delegate.userNotificationCenter?(.current(), willPresent: notification, withCompletionHandler: { options in
            answer = (Thread.isMainThread, options)
            answered.fulfill()
        })
        await fulfillment(of: [answered], timeout: 10)
        XCTAssertEqual(answer?.onMain, true)
        XCTAssertEqual(answer?.options, PushRegistration.presentation(of: notification.request))
    }

    /// The trial's reminder as iOS hands it over.
    private func trialReminder() throws -> UNNotification {
        let request = UNNotificationRequest(identifier: TrialReminder.ids[0], content: TrialReminder.content(ends: .now, price: "$4.99 a month"), trigger: nil)
        let notification = try XCTUnwrap(UNNotification(coder: Fields(["date": Date(), "request": request])))
        XCTAssertEqual(notification.request.identifier, TrialReminder.ids[0])
        return notification
    }

    /// Nothing in Ovenlight sets a badge, so it never asks for one: without it, iOS ignores a
    /// number a relay that lies puts in a push.
    func testOvenlightAsksForNoBadge() {
        XCTAssertFalse(PushRegistration.authorizationOptions.contains(.badge))
    }

    /// Only the relay's background pushes are wakes: an app's alert, which iOS also hands
    /// over while Ovenlight is in front, brings no mailbox pass.
    func testOnlyABackgroundPushIsAWake() {
        XCTAssertTrue(AppDelegate.isWake(["aps": ["content-available": 1], "r": "AA=="]))
        XCTAssertFalse(AppDelegate.isWake(["aps": ["alert": ["title": "Chores"], "mutable-content": 1], "s": "sealed"]))
        XCTAssertFalse(AppDelegate.isWake([:]))
    }

    func testTheBody() throws {
        let body = PushRegistration.body(key: "k", to: (token: "ab12", grant: "g"), alerts: false, sleep: true)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? NSDictionary)
        XCTAssertEqual(json, ["key": "k", "to": ["apns": ["token": "ab12", "sandbox": PushRegistration.sandbox]], "grant": "g",
                              "alerts": false, "wakes": true, "sleep": true])
        XCTAssertEqual(body, PushRegistration.body(key: "k", to: (token: "ab12", grant: "g"), alerts: false, sleep: true),
                       "the same registration, byte for byte")
        let noToken = try XCTUnwrap(JSONSerialization.jsonObject(with: PushRegistration.body(key: "k", to: nil, alerts: true, sleep: true)) as? NSDictionary)
        XCTAssertEqual(noToken, ["key": "k", "alerts": true, "wakes": true, "sleep": true], "no address, and copies still sealed to the key")

        let removal = try XCTUnwrap(JSONSerialization.jsonObject(with: PushRegistration.removal(key: "k")) as? NSDictionary)
        XCTAssertEqual(removal, ["key": "k", "remove": true])
    }

    /// The app menu's Notifications switch shows only for an app whose computer has Pilot
    /// Light, as its connector last said, and follows that answer as it comes. The mute a
    /// person set stays as it was while the switch is away.
    func testTheNotificationsSwitchShowsOnlyWithPilotLight() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let typed = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.ts.net/")!)
        let registration = PushRegistration(defaults: defaults, directory: .throwaway(for: self))
        XCTAssertFalse(registration.showsSwitch(for: app), "no answer yet")
        var changes = 0
        let watching = registration.objectWillChange.sink { changes += 1 }
        defer { watching.cancel() }
        registration.answered(.registered(notifies: true), for: app.host, body: Data(), misses: nil)
        XCTAssertTrue(registration.showsSwitch(for: app))
        XCTAssertGreaterThan(changes, 0, "an open menu hears the answer")
        registration.answered(.registered(notifies: true), for: typed.host, body: Data(), misses: nil)
        XCTAssertFalse(registration.showsSwitch(for: typed), "no connector")
        registration.setOn(false, for: app)
        registration.answered(.registered(notifies: false), for: app.host, body: Data(), misses: nil)
        XCTAssertFalse(registration.showsSwitch(for: app), "Pilot Light lapsed")
        registration.answered(.registered(notifies: true), for: app.host, body: Data(), misses: nil)
        XCTAssertTrue(registration.showsSwitch(for: app))
        XCTAssertFalse(registration.isOn(app), "the mute kept")
    }

    /// An iPhone with no token still registers its key, so its connector seals copies for it.
    @MainActor
    func testRegistersWithoutAToken() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let registration = PushRegistration(defaults: defaults, directory: folder)
        XCTAssertNil(registration.token)
        let due = try XCTUnwrap(registration.due(app)?.body)
        let key = try XCTUnwrap(PushKeys.key(for: app.host, owner: true, create: false))
        XCTAssertEqual(due, PushRegistration.body(key: PushKeys.publicKey(of: key), to: nil, alerts: true, sleep: true))
    }

    /// Removing an app takes the notifications it showed out of Notification Center, and
    /// leaves other apps'.
    func testForgettingAnAppClearsItsDeliveredNotifications() async throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let center = UNUserNotificationCenter.current()
        _ = try? await center.requestAuthorization(options: [.alert, .provisional])
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let ids = ["chores.example.ts.net": "\(#function).chores", "guide.example.ts.net": "\(#function).guide"]
        for (thread, id) in ids {
            let content = UNMutableNotificationContent()
            content.title = "Bins tonight"
            content.threadIdentifier = thread
            content.interruptionLevel = .passive
            try await center.add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
        }
        defer { center.removeDeliveredNotifications(withIdentifiers: Array(ids.values)) }
        func delivered() async -> Set<String> {
            Set(await center.deliveredNotifications().map(\.request.identifier)).intersection(ids.values)
        }
        var waited = 0
        while await delivered().count < 2, waited < 50 {
            try await Task.sleep(for: .milliseconds(100))
            waited += 1
        }
        let shown = await delivered()
        XCTAssertEqual(shown, Set(ids.values))
        PushRegistration(defaults: defaults, directory: folder).forget(app)
        waited = 0
        while await delivered().count > 1, waited < 50 {
            try await Task.sleep(for: .milliseconds(100))
            waited += 1
        }
        let left = await delivered()
        XCTAssertEqual(left, ["\(#function).guide"])
    }

    /// An app's key is kept under the SHA-256 of its host, so the keys left in the Keychain once
    /// Ovenlight is deleted name no app. One under a plain host, as a build before kept it, goes
    /// at the launch's sweep, even for an app still here.
    func testPushKeysAreStoredUnderAHashOfTheHost() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        func accounts() -> [String] {
            var lookup: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: PushKeys.service,
                                         kSecMatchLimit as String: kSecMatchLimitAll, kSecReturnAttributes as String: true]
            if let group = PushKeys.accessGroup { lookup[kSecAttrAccessGroup as String] = group }
            var items: CFTypeRef?
            SecItemCopyMatching(lookup as CFDictionary, &items)
            return ((items as? [[String: Any]]) ?? []).compactMap { $0[kSecAttrAccount as String] as? String }
        }
        let chores = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let guide = WebApp(name: "Guide", startURL: URL(string: "https://guide.example.ts.net/")!, discovered: true)
        XCTAssertNotNil(PushKeys.key(for: "Chores.Example.ts.net.", owner: true, create: true))
        let hash = SHA256.hash(data: Data("chores.example.ts.net".utf8)).map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(accounts(), [hash])

        var plain: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: PushKeys.service,
                                    kSecAttrAccount as String: guide.host, kSecValueData as String: Curve25519.KeyAgreement.PrivateKey().rawRepresentation,
                                    kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        if let group = PushKeys.accessGroup { plain[kSecAttrAccessGroup as String] = group }
        XCTAssertEqual(SecItemAdd(plain as CFDictionary, nil), errSecSuccess)
        PushRegistration(defaults: defaults, directory: folder).sweep(keeping: [chores, guide], memberships: [])
        XCTAssertEqual(accounts(), [hash])
    }

    /// The push address goes only to a computer whose last answer said it has Pilot Light: it's
    /// one per install, so owners comparing registrations could otherwise tie this iPhone's
    /// apps together. An answer that turns it on makes the registration due once the relay
    /// holds its grant, and one that turns it off at once.
    func testOnlyAComputerWithPilotLightGetsThePushAddress() async throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let relay = StubRelay()
        relay.start()
        defer {
            StubProtocol.onRequest = nil
            StubProtocol.answers = [:]
            PushKeys.setBinding(nil)
        }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(#function)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        PushKeys.setBinding(nil)
        let registration = PushRegistration(defaults: defaults, directory: folder)
        registration.relaySession = { StubProtocol.session() }
        registration.didRegister(Data([0xab, 0x12]))
        func address(_ body: Data?) throws -> NSDictionary? {
            try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? NSDictionary)["to"] as? NSDictionary
        }
        let first = try XCTUnwrap(registration.due(app)?.body)
        XCTAssertNil(try address(first), "before any answer")
        registration.answered(.registered(notifies: false), for: app.host, body: first, misses: nil)
        XCTAssertNil(registration.due(app), "taken")
        registration.cameToFront()
        await registration.relayWork?.value
        XCTAssertNil(try address(registration.due(app)?.body), "nor at the next look")
        registration.answered(.registered(notifies: true), for: app.host, body: first, misses: nil)
        await registration.relayWork?.value
        await registration.answer("c").value
        let on = try XCTUnwrap(registration.due(app)?.body, "due once the relay holds its grant")
        XCTAssertEqual(try address(on), ["apns": ["token": "ab12", "sandbox": PushRegistration.sandbox]])
        registration.answered(.registered(notifies: true), for: app.host, body: on, misses: nil)
        XCTAssertNil(registration.due(app))
        registration.answered(.registered(notifies: false), for: app.host, body: on, misses: nil)
        XCTAssertNil(try address(registration.due(app)?.body), "due at once, without it, once Pilot Light lapses")
    }

    func testPostingReadsTheConnectorsAnswer() async throws {
        let body = PushRegistration.body(key: "k", to: (token: "ab12", grant: "g"), alerts: true, sleep: true)
        let notFound = try JSONSerialization.data(withJSONObject: ["error": "404 page not found", "code": "not_found"])
        for (answer, want) in [((200, Data("{}".utf8)), PushRegistration.Outcome.registered(notifies: false)),
                               ((200, Data(#"{"notifies":true,"push":false}"#.utf8)), .registered(notifies: true)),
                               ((404, notFound), .unsupported), ((404, Data()), .refused(404)), ((400, Data()), .refused(400))] {
            StubProtocol.answers = ["/__ovenlight/push": (answer.0, ["Content-Type": "application/json"], answer.1)]
            let outcome = await PushRegistration.post(body, to: "chores.example.ts.net", session: StubProtocol.session())
            XCTAssertEqual(outcome, want, "answered \(answer.0)")
        }
    }

    /// A removal its connector answers `unknown_caller`, not knowing this iPhone's node yet,
    /// stays owed, as one the connector failed does: that code is worth another try.
    @MainActor
    func testAnUnknownCallerRemovalStaysOwed() async throws {
        let pending = PushRegistration.shared.record(PushRegistration.pendingFile), saved = pending.read()
        defer { pending.write(saved) }
        let host = "chores.tailabc123.ts.net", membershipID = UUID().uuidString
        let slot = PushRegistration.slot(host, through: membershipID)
        let owed = PushRegistration.Pending(body: Data("{}".utf8), membershipID: membershipID, since: .now)
        pending.write(try JSONEncoder().encode([slot: owed]))
        let unknown = try JSONSerialization.data(withJSONObject: ["error": "unknown caller", "code": "unknown_caller"])
        StubProtocol.answers = ["/__ovenlight/push": (403, ["Content-Type": "application/json"], unknown)]
        defer { StubProtocol.answers = [:] }
        let outcome = await PushRegistration.post(Data("{}".utf8), to: host, session: StubProtocol.session())
        XCTAssertEqual(outcome, .refused(403, .unknownCaller))
        let registration = PushRegistration.shared
        registration.removalAnswered(outcome, at: slot)
        XCTAssertTrue(registration.owes(through: membershipID), "the removal was dropped")
        registration.removalAnswered(.refused(403, .notInvited), at: slot)
        XCTAssertFalse(registration.owes(through: membershipID), "a refusal for good is the last")
    }

    /// The relay's mailbox is asked for an app only while its connector's last answer to a
    /// registration said its computer has Pilot Light, remembered across launches: else the
    /// relay would see, for every app, when its computer is down. Removing the app forgets it.
    func testTheMailboxIsAskedOnlyForAComputerWithPilotLight() async throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("mailbox-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let mailbox = Mailbox(relay: URL(string: "https://relay.test/")!, session: StubProtocol.session(), store: CopyStore(root: root.appendingPathComponent("copies")),
                              ledger: MailboxLedger(file: root.appendingPathComponent("mailbox.json")), staging: root.appendingPathComponent("staged"))
        let app = WebApp(name: "Chores", startURL: URL(string: "https://pilot.tailabc123.ts.net/")!, discovered: true)
        let shared = PushRegistration.shared
        let body = try XCTUnwrap(shared.due(app)?.body)
        defer {
            shared.answered(.unsupported, for: app.host, body: body, misses: nil)
            shared.cameToFront()
        }
        StubProtocol.answers = [:]
        let unheard = await MailboxRefresh.fetch(app, mailbox: mailbox)
        XCTAssertNil(unheard, "its computer not heard from")
        for (outcome, asked) in [(.registered(notifies: true), true), (nil, true), (.refused(500), true), (.registered(notifies: false), false),
                                 (.registered(notifies: true), true), (.unsupported, false)] as [(PushRegistration.Outcome?, Bool)] {
            shared.answered(outcome, for: app.host, body: body, misses: nil)
            let fetched = await MailboxRefresh.fetch(app, mailbox: mailbox)
            XCTAssertEqual(fetched != nil, asked, String(describing: outcome))
        }

        let registration = PushRegistration(defaults: defaults, directory: folder)
        for host in [app.host.uppercased(), "gone.tailabc123.ts.net"] {
            registration.answered(.registered(notifies: true), for: host, body: body, misses: nil)
        }
        XCTAssertEqual(PushRegistration(defaults: defaults, directory: folder).notifies, [app.host, "gone.tailabc123.ts.net"], "across launches")
        registration.sweep(keeping: [app], memberships: [])
        XCTAssertEqual(PushRegistration(defaults: defaults, directory: folder).notifies, [app.host], "an app gone at launch")
        registration.forget(app)
        XCTAssertEqual(PushRegistration(defaults: defaults, directory: folder).notifies, [], "the app removed")

        // A launch prewarmed before the first unlock reads no files: the memory is read when
        // it counts, and an answer goes into what's saved.
        registration.record(PushRegistration.notifiesFile).hosts = ["saved.tailabc123.ts.net"]
        XCTAssertTrue(registration.hasPilotLight("saved.tailabc123.ts.net"))
        registration.answered(.registered(notifies: true), for: app.host, body: body, misses: nil)
        XCTAssertEqual(registration.record(PushRegistration.notifiesFile).hosts, ["saved.tailabc123.ts.net", app.host])
    }

    /// A registration goes again each time Ovenlight comes to the front, so its answer follows
    /// a purchase or a lapse on the computer. The connector rewrites none that hasn't changed.
    func testARegistrationGoesAgainAtEachReturnToTheFront() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let registration = PushRegistration(defaults: defaults, directory: folder)
        let body = try XCTUnwrap(registration.due(app)?.body)
        registration.answered(.registered(notifies: false), for: app.host, body: body, misses: nil)
        XCTAssertNil(registration.due(app), "taken")
        registration.cameToFront()
        XCTAssertEqual(registration.due(app)?.body, body)
        // The apps muted, as saved: a launch prewarmed before the first unlock couldn't read them.
        registration.record(PushRegistration.offFile).hosts = [app.host]
        registration.cameToFront()
        XCTAssertFalse(registration.isOn(app))
    }

    /// Notifications turned off for Ovenlight in iOS Settings show on the Pilot Light screen
    /// and in each app's menu, which redraw as it changes.
    func testNotificationsOffInSettingsIsPublished() throws {
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let registration = PushRegistration(defaults: defaults, directory: folder)
        var changes = 0
        let watching = registration.objectWillChange.sink { changes += 1 }
        defer { watching.cancel() }
        registration.authorizationRead(.denied)
        XCTAssertTrue(registration.denied)
        XCTAssertEqual(changes, 1, "the screens that show it redraw")
        registration.authorizationRead(.denied)
        XCTAssertEqual(changes, 1)
        registration.authorizationRead(.provisional)
        XCTAssertFalse(registration.denied)
    }

    func testEachAppGetsAKeyOfItsOwn() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        XCTAssertNil(PushKeys.key(for: "chores.example.ts.net", owner: true, create: false), "the extension never makes one")
        let chores = try XCTUnwrap(PushKeys.key(for: "Chores.Example.ts.net.", owner: true, create: true))
        XCTAssertEqual(try XCTUnwrap(PushKeys.key(for: "chores.example.ts.net", owner: true, create: true)).rawRepresentation,
                       chores.rawRepresentation, "made once, under the normalized host")
        let guide = try XCTUnwrap(PushKeys.key(for: "guide.other.ts.net", owner: false, create: true))
        XCTAssertNotEqual(guide.rawRepresentation, chores.rawRepresentation)
        XCTAssertEqual(Data(base64Encoded: PushKeys.publicKey(of: chores))?.count, 32)
        let owners = Dictionary(uniqueKeysWithValues: try XCTUnwrap(PushKeys.all()).map { ($0.account, $0.owner) })
        XCTAssertEqual(owners, [PushKeys.account("chores.example.ts.net"): true, PushKeys.account("guide.other.ts.net"): false])
        PushKeys.delete(host: "chores.example.ts.net")
        XCTAssertEqual(PushKeys.all()?.map(\.account), [PushKeys.account("guide.other.ts.net")])
        XCTAssertNotNil(PushKeys.accessGroup, "the group the extension shares")
    }

    /// Keys of apps a build before 1.1 removed go at launch, and the owner's connector is
    /// told to forget this iPhone when its computer is remembered as having Pilot Light: a
    /// key names no host, and only such a computer has anything of this iPhone's to stop.
    func testTheKeysOfAppsGoneAreSwept() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        for (host, owner) in [("chores.example.ts.net", true), ("gone.example.ts.net", true), ("quiet.example.ts.net", true),
                              ("guide.other.ts.net", false), (PushKeys.selfHost, false)] {
            XCTAssertNotNil(PushKeys.key(for: host, owner: owner, create: true))
        }
        let registration = PushRegistration(defaults: defaults, directory: folder)
        registration.record(PushRegistration.notifiesFile).hosts = ["gone.example.ts.net", "guide.other.ts.net"]
        let gone = try XCTUnwrap(PushKeys.key(for: "gone.example.ts.net", owner: true, create: false))
        let kept = WebApp(name: "Chores", startURL: URL(string: "https://Chores.Example.ts.net./")!)
        registration.sweep(keeping: [kept], memberships: [])
        XCTAssertEqual(Set(try XCTUnwrap(PushKeys.all()).map(\.account)), Set(["chores.example.ts.net", PushKeys.selfHost].map(PushKeys.account)))
        let owed = try XCTUnwrap(registration.record(PushRegistration.pendingFile).read().flatMap { try JSONSerialization.jsonObject(with: $0) as? [String: Any] })
        XCTAssertEqual(Array(owed.keys), ["gone.example.ts.net"],
                       "a guest's network that's gone forgot this iPhone with it, and a computer without Pilot Light has nothing to stop")
        let removal = try XCTUnwrap(registration.record(PushRegistration.pendingFile).read()
            .flatMap { try JSONDecoder().decode([String: PushRegistration.Pending].self, from: $0)["gone.example.ts.net"]?.body })
        XCTAssertEqual(removal, PushRegistration.removal(key: PushKeys.publicKey(of: gone)), "by the key the app had")
    }

    /// A Keychain read that fails, as for something other than the lock, is no word of which
    /// keys are gone: the launch sweep drops no ledger record, which would let an older copy
    /// back in for every app.
    func testAKeychainReadThatFailsKeepsTheLedger() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("ledger-\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: file) }
        let ledger = MailboxLedger(file: file)
        XCTAssertNotNil(ledger.read())
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!)
        let slot = MailboxSeal.slot(for: try XCTUnwrap(PushKeys.key(for: app.host, owner: true, create: true)).publicKey)
        for each in [slot, "gone"] { ledger.set(.init(seq: 3, etag: nil, store: nil), for: each) }
        PushKeys.readsFail = true
        defer { PushKeys.readsFail = false }
        PushRegistration(defaults: defaults, directory: folder).sweep(keeping: [app], memberships: [], ledger: ledger)
        XCTAssertEqual(MailboxLedger(file: file).read().map { Set($0.keys) }, [slot, "gone"])
        PushKeys.readsFail = false
        PushRegistration(defaults: defaults, directory: folder).sweep(keeping: [app], memberships: [], ledger: ledger)
        XCTAssertEqual(MailboxLedger(file: file).read().map { Set($0.keys) }, [slot], "once the Keychain reads")
        PushKeys.delete(host: app.host)
        PushRegistration(defaults: defaults, directory: folder).sweep(keeping: [app], memberships: [], ledger: ledger)
        XCTAssertEqual(MailboxLedger(file: file).read()?.isEmpty, true, "a Keychain with no key left")
    }

    /// A sweep while the Keychain can't read the keys leaves each key and the word that its
    /// computer has Pilot Light, and a removal then leaves its removal owed, so the next sweep
    /// once they read tells each connector to forget this iPhone.
    func testAKeychainReadThatFailsLeavesTheRemovalOwed() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let hosts = ["chores.example.ts.net", "gone.example.ts.net"]
        for host in hosts { XCTAssertNotNil(PushKeys.key(for: host, owner: true, create: true)) }
        UnbackedRecord(file: folder.appendingPathComponent(PushRegistration.notifiesFile)).hosts = Set(hosts)
        let chores = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let registration = PushRegistration(defaults: defaults, directory: folder)
        PushKeys.readsFail = true
        defer { PushKeys.readsFail = false }
        registration.sweep(keeping: [chores], memberships: [])
        registration.forget(chores, now: false)
        PushKeys.readsFail = false
        XCTAssertEqual(Set(try XCTUnwrap(PushKeys.all()).map(\.account)), Set(hosts.map(PushKeys.account)), "no key went unread")
        registration.sweep(keeping: [], memberships: [])
        let owed = try XCTUnwrap(registration.record(PushRegistration.pendingFile).read()
            .flatMap { try JSONDecoder().decode([String: PushRegistration.Pending].self, from: $0) })
        XCTAssertEqual(Set(owed.keys), Set(hosts), "each connector is told once the keys read")
        XCTAssertEqual(PushKeys.all()?.isEmpty, true)
    }

    /// A removed app's missed copies go with its registration, and so do those of apps gone
    /// at launch.
    func testARemovedAppsMissesGo() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let misses = CopyMisses(directory: folder)
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let kept = WebApp(name: "Guide", startURL: URL(string: "https://guide.example.ts.net/")!, discovered: true)
        for host in [app.host, kept.host, "gone.example.ts.net"] { misses.note(.none, for: host) }
        PushRegistration(defaults: defaults, directory: folder).forget(app)
        XCTAssertNil(misses.counts(for: app.host))
        XCTAssertNotNil(misses.counts(for: "gone.example.ts.net"))
        PushRegistration(defaults: defaults, directory: folder).sweep(keeping: [kept], memberships: [])
        XCTAssertNil(misses.counts(for: "gone.example.ts.net"), "a host with no key left")
        XCTAssertEqual(misses.counts(for: kept.host), CopyMisses.Counts(none: 1))
    }

    /// A connector without Pilot Light can't take the copies an app missed: they aren't kept
    /// to be booked under one day when the update brings it.
    func testAConnectorWithoutPilotLightKeepsNoMisses() throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let folder = URL.throwaway(for: self)
        let misses = CopyMisses(directory: folder)
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
        let other = WebApp(name: "Guide", startURL: URL(string: "https://guide.example.ts.net/")!, discovered: true)
        for host in [app.host, other.host] { misses.note(.none, for: host) }
        let registration = PushRegistration(defaults: defaults, directory: folder)
        let body = try XCTUnwrap(registration.due(app)?.body)
        registration.answered(.unsupported, for: app.host, body: body, misses: nil)
        XCTAssertNil(misses.counts(for: app.host))
        XCTAssertNotNil(misses.counts(for: other.host), "another computer's misses stay")
    }

    /// A removal through the owner's node stays owed when a computer that took this iPhone's
    /// registration answers without Pilot Light, as one rolled back to 1.1.3 does, until an
    /// update brings Pilot Light back there.
    @MainActor
    func testARemovalAnsweredWithoutPilotLightStaysOwed() async throws {
        try await removalWithoutPilotLight(registeredFirst: true) { owed in
            XCTAssertNotNil(owed(), "a rolled-back computer's answer dropped the removal")
            StubProtocol.answers = ["/__ovenlight/push": (200, [:], Data("{}".utf8))]
            for send in PushRegistration.shared.retryPending() { await send.value }
            XCTAssertNil(owed())
        }
    }

    /// A computer that never took this iPhone's registration, as one on 1.1.3, owes it no
    /// removal past its answer.
    @MainActor
    func testARemovalToAComputerThatNeverTookTheRegistrationEndsAtItsAnswer() async throws {
        try await removalWithoutPilotLight(registeredFirst: false) { owed in
            XCTAssertNil(owed(), "asked again at every look")
            XCTAssertTrue(PushRegistration.shared.retryPending().isEmpty, "something's left to send")
        }
    }

    /// An owner app removed at a computer that answers it without Pilot Light: one that took its
    /// registration first (`registeredFirst`), or one that made its key and was answered so.
    /// `then` gets what's owed at the computer once the removal's answer is in.
    @MainActor
    private func removalWithoutPilotLight(registeredFirst: Bool,
                                          then: @MainActor (_ owed: () -> PushRegistration.Pending?) async throws -> Void) async throws {
        let registration = PushRegistration.shared, nodes = NodeManager.shared
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let records = [PushRegistration.pendingFile, PushRegistration.notifiesFile, PushRegistration.registeredFile].map(registration.record)
        let saved = records.map { $0.read() }
        defer { for (record, value) in zip(records, saved) { record.write(value) } }
        records.forEach { $0.write(nil) }
        StubProtocol.seen = []
        StubProtocol.answers = ["/__ovenlight/push": (200, [:], Data("{}".utf8))]
        defer {
            StubProtocol.answers = [:]
            StubProtocol.seen = []
        }
        nodes.owner.pretend(sessionsThrough: [StubProtocol.self])
        defer { nodes.owner.pretend(sessionsThrough: nil) }
        nodes.owner.pretend(readyWith: StubProtocol.session())
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        await registry.mergeDiscovered([DiscoveredApp(host: Self.coach, manifest: OvenlightManifest(name: "Coach", version: 1))])
        let app = try XCTUnwrap(registry.apps.first)
        if registeredFirst {
            registration.cameToFront()
            registration.registerIfDue(app, node: nodes.owner)
            let deadline = ContinuousClock.now + .seconds(10)
            while registration.record(PushRegistration.registeredFile).hosts != [Self.coach], ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(20))
            }
            XCTAssertEqual(registration.record(PushRegistration.registeredFile).hosts, [Self.coach], "the registration wasn't taken")
        } else {
            _ = PushKeys.key(for: Self.coach, owner: true, create: true)
        }

        StubProtocol.answers = ["/__ovenlight/push": (404, ["Content-Type": "application/json"],
                                                      Data(#"{"error":"404 page not found","code":"not_found"}"#.utf8))]
        let before = StubProtocol.seen.count
        registration.forget(app, now: false)
        for send in registration.retryPending() { await send.value }
        XCTAssertEqual(StubProtocol.seen.count, before + 1, "the removal didn't go")
        try await then {
            registration.record(PushRegistration.pendingFile).read()
                .flatMap { try? JSONDecoder().decode([String: PushRegistration.Pending].self, from: $0) }?[Self.coach]
        }
    }

    /// Sign Out tells the computers of the apps found on them to forget this iPhone before the
    /// owner's node logs out, since a node logged out sends nothing.
    func testSigningOutTellsTheConnectors() async throws {
        let out = try await signOut(answering: 200)
        XCTAssertEqual(out.posted[Self.coach], [out.removals[Self.coach]], "the computer wasn't told")
        XCTAssertNil(out.owed[Self.coach], "the removal is still owed")
    }

    /// A removal owed from before the tap, to a computer whose app is already gone, goes once
    /// before the owner's node logs out too.
    func testSigningOutSendsEveryOwnerRemovalOwed() async throws {
        let gym = "gym.tailabc123.ts.net"
        let out = try await signOut(answering: 200, owing: [gym])
        XCTAssertEqual(out.order.filter { $0 == gym }.count, 1, "the owed removal wasn't sent once")
        XCTAssertNil(out.owed[gym], "the owed removal is still owed")
    }

    /// A Sign Out whose node is still coming up, as one started for a Sign Out finished at launch
    /// is, waits for it within the cap, and the removal goes once it's up.
    func testASignOutWaitsForTheOwnersNodeToComeUp() async throws {
        let out = try await signOut(answering: 200, cap: .seconds(5), comingUp: .milliseconds(500))
        XCTAssertEqual(out.posted[Self.coach], [out.removals[Self.coach]], "the removal didn't wait for the node")
        XCTAssertNil(out.owed[Self.coach], "the removal is still owed")
    }

    /// A removal its computer fails at Sign Out gets one try, and stays owed for a later sign-in.
    func testSigningOutTriesAFailingRemovalOnce() async throws {
        // Held to the cap by an asleep computer, with a look meanwhile.
        let out = try await signOut(answering: 503, hosts: [Self.coach, Self.recipes], asleep: [Self.recipes],
                                    cap: .seconds(2), looking: true)
        XCTAssertEqual(out.posted[Self.coach], [out.removals[Self.coach]], "the removal was tried again")
        XCTAssertNotNil(out.owed[Self.coach], "the removal isn't owed")
    }

    /// A removal on its way as Sign Out starts is its one try: Sign Out waits for it, and one
    /// its computer failed isn't sent again.
    func testSigningOutCountsARemovalUnderWayAsItsTry() async throws {
        let out = try await signOut(answering: 503, removing: [Self.coach], cap: .seconds(5))
        XCTAssertEqual(out.posted[Self.coach], [out.removals[Self.coach]], "the removal was sent again")
        XCTAssertNotNil(out.owed[Self.coach], "the removal isn't owed")
        XCTAssertGreaterThan(out.took, .milliseconds(200), "Sign Out didn't wait for the removal on its way")
    }

    /// A registration on its way as Sign Out starts ends first, and then its removal goes.
    func testSigningOutSendsTheRemovalAfterARegistrationUnderWay() async throws {
        let out = try await signOut(answering: 200, registering: [Self.coach], cap: .seconds(5))
        XCTAssertEqual(out.posted[Self.coach]?.count, 2, "the registration and its removal")
        XCTAssertEqual(out.posted[Self.coach]?.last ?? nil, out.removals[Self.coach], "the removal didn't go last")
        XCTAssertNil(out.owed[Self.coach], "the removal is still owed")
    }

    /// A computer that never answers holds Sign Out only until the cap, and holds no other
    /// back: the awake one's removal goes after its registration, and the asleep one's stays owed.
    func testSigningOutGivesUpOnAnAsleepComputerAtTheCap() async throws {
        // The awake computer answers its registration only once the asleep one's removal reached
        // it, so its removal can't go first, however long Sign Out takes to start.
        StubProtocol.held = [Self.coach: Self.recipes]
        defer { StubProtocol.held = [:] }
        let out = try await signOut(answering: 200, hosts: [Self.coach, Self.recipes], registering: [Self.coach],
                                    asleep: [Self.recipes], cap: .seconds(5))
        XCTAssertEqual(out.posted[Self.coach]?.last ?? nil, out.removals[Self.coach])
        XCTAssertNil(out.owed[Self.coach], "the awake computer's removal is still owed")
        XCTAssertNotNil(out.owed[Self.recipes], "the asleep computer's removal isn't owed")
        // All at once: the asleep computer's went while the awake one's waited for its registration.
        XCTAssertEqual(out.order, [Self.coach, Self.recipes, Self.coach], "the removals went one at a time")
        XCTAssertLessThan(out.took, .seconds(15), "Sign Out waited past the cap")
    }

    /// An owner app removed while a Sign Out waits on an asleep computer gets its removal's try
    /// before the logout, as the apps found before the Sign Out do.
    @MainActor
    func testAnAppRemovedDuringASignOutsWaitGetsItsTry() async throws {
        let gym = "gym.tailabc123.ts.net"
        StubProtocol.seen = []
        let removed = Task { @MainActor () -> Bool in
            func posted(to host: String) -> Bool { StubProtocol.seen.contains { $0.url?.absoluteString == "https://\(host)/__ovenlight/push" } }
            // Once the asleep computer's removal is on its way, the Sign Out waits on it.
            for _ in 0..<250 where !posted(to: Self.recipes) { try? await Task.sleep(for: .milliseconds(20)) }
            _ = PushKeys.key(for: gym, owner: true, create: true)
            PushRegistration.shared.forget(WebApp(name: "Gym", startURL: URL(string: "https://\(gym)/")!, discovered: true))
            for _ in 0..<100 where !posted(to: gym) { try? await Task.sleep(for: .milliseconds(20)) }
            return posted(to: gym)
        }
        let out = try await signOut(answering: 200, hosts: [Self.coach, Self.recipes], asleep: [Self.recipes], cap: .seconds(5))
        let posted = await removed.value
        XCTAssertTrue(posted, "the removed app's removal had no try")
        XCTAssertEqual(out.posted[Self.coach], [out.removals[Self.coach]])
    }

    /// Reconnect tapped while a Sign Out waits on a registration under way leaves the owner's
    /// node to the removal that follows it.
    @MainActor
    func testAReconnectDuringASignOutWaitsForIt() async throws {
        let reconnect = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(100))
            await NodeManager.shared.owner.restart()
        }
        let out = try await signOut(answering: 200, registering: [Self.coach], cap: .seconds(5))
        await reconnect.value
        XCTAssertEqual(out.posted[Self.coach]?.last ?? nil, out.removals[Self.coach], "the removal didn't go")
        XCTAssertNil(out.owed[Self.coach], "the removal is still owed")
    }

    /// A registration answered once its app's removal is owed, as after Sign Out's forget, isn't
    /// taken: its computer isn't counted as having Pilot Light, and the removal goes after it.
    @MainActor
    func testARegistrationAnsweredDuringASignOutIsNotTaken() async throws {
        let registration = PushRegistration.shared, nodes = NodeManager.shared
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let records = [PushRegistration.pendingFile, PushRegistration.notifiesFile].map(registration.record)
        let saved = records.map { $0.read() }
        defer { for (record, value) in zip(records, saved) { record.write(value) } }
        records.forEach { $0.write(nil) }
        StubProtocol.answers = ["/__ovenlight/push": (200, [:], Data(#"{"notifies":true}"#.utf8))]
        StubProtocol.delay = 0.5
        defer {
            StubProtocol.answers = [:]
            StubProtocol.delay = 0
        }
        nodes.owner.pretend(sessionsThrough: [StubProtocol.self])
        defer { nodes.owner.pretend(sessionsThrough: nil) }
        nodes.owner.pretend(readyWith: StubProtocol.session())
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        await registry.mergeDiscovered([DiscoveredApp(host: Self.coach, manifest: OvenlightManifest(name: "Coach", version: 1))])
        let app = try XCTUnwrap(registry.apps.first)
        // Only this app's posts count: a request an earlier test left going could land meanwhile.
        StubProtocol.seen = []
        func posts() -> Int { StubProtocol.seen.filter { $0.url?.absoluteString == "https://\(Self.coach)/__ovenlight/push" }.count }
        registration.cameToFront()
        registration.registerIfDue(app, node: nodes.owner)
        registration.forget(app, now: false)
        // The removal goes only once the registration's answer is in.
        let deadline = ContinuousClock.now + .seconds(10)
        while posts() < 2, ContinuousClock.now < deadline {
            registration.retryPending()
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertEqual(posts(), 2, "the registration and then its removal")
        XCTAssertFalse(registration.hasPilotLight(Self.coach), "the answer was taken")
    }

    /// Use My Own Computers tapped during a Sign Out, once its removals went, registers nothing
    /// through the node about to log out, and nor does a notifications switch: the next node's
    /// removal wouldn't forget it.
    @MainActor
    func testATapDuringASignOutRegistersNothingThroughTheOldNode() async throws {
        let nodes = NodeManager.shared, copies = nodes.appsForCopies
        defer { nodes.appsForCopies = copies }
        let offRecord = PushRegistration.shared.record(PushRegistration.offFile), off = offRecord.read()
        defer {
            offRecord.write(off)
            PushRegistration.shared.cameToFront()
        }
        let out = try await signOut(answering: 200) { registry in
            nodes.enableOwner()
            // As a look would while the logout closes the node.
            nodes.owner.pretend(readyWith: StubProtocol.session(), answering: [Self.coach: true])
            nodes.appsForCopies = { registry.apps }
            guard let app = registry.apps.first else { return XCTFail("no app found") }
            nodes.registerForNotifications()
            // And a notifications switch flipped meanwhile.
            PushRegistration.shared.setOn(false, for: app)
            try? await Task.sleep(for: .milliseconds(500))
        }
        nodes.pretend(ownerEnabled: false)
        await nodes.owner.stop()
        XCTAssertEqual(out.posted[Self.coach], [out.removals[Self.coach]], "it registered through the node signing out")
    }

    private static let coach = "coach.tailabc123.ts.net", recipes = "recipes.tailabc123.ts.net"

    /// Signs out with an app found on the owner's computer at each of `hosts`, whose connectors
    /// answer with `status`, but never for `asleep`, with a registration on its way to each of
    /// `registering` and a removal to each of `removing`, one owed from before to each of `owing`, and the removals given
    /// `cap`, with a look every 50 ms if `looking`, and the node still coming up for `comingUp`.
    /// `meanwhile` runs once the node is forgotten.
    /// What was posted to each host, its removal, what's still owed, how long it took, and the
    /// host of each request in the order they went.
    @MainActor
    private func signOut(answering status: Int, hosts: [String] = [PushRegistrationTests.coach], registering: Set<String> = [],
                         removing: Set<String> = [], owing: Set<String> = [], asleep: Set<String> = [], cap: Duration = .seconds(20),
                         looking: Bool = false, comingUp: Duration? = nil,
                         meanwhile: @escaping @MainActor (AppRegistry) async -> Void = { _ in })
        async throws -> (posted: [String: [Data?]], removals: [String: Data], owed: [String: PushRegistration.Pending], took: Duration,
                         order: [String]) {
        let nodes = NodeManager.shared, registration = PushRegistration.shared
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let defaults = UserDefaults.standard
        let keys = ["ownTailnetEnabled", MembershipNode.ownerSuffixKey, NodeManager.signOutPendingKey,
                    NodeManager.hostNameKey, NodeManager.enableAfterSignOutKey]
        let saved = keys.map { defaults.object(forKey: $0) }
        defer { for (key, value) in zip(keys, saved) { defaults.set(value, forKey: key) } }
        let pending = registration.record(PushRegistration.pendingFile), owedBefore = pending.read()
        defer { pending.write(owedBefore) }
        pending.write(nil)
        if !owing.isEmpty {
            let owed = owing.map { ($0, PushRegistration.Pending(body: Data(#"{"remove":true}"#.utf8), membershipID: nil, since: .now)) }
            pending.write(try JSONEncoder().encode(Dictionary(uniqueKeysWithValues: owed)))
        }
        let wait = registration.removalsWait
        registration.removalsWait = cap
        defer { registration.removalsWait = wait }
        // Signing out deletes the owner's node state: the test host's own waits aside.
        let state = NodeManager.stateDirectory(for: Membership.ownerID)
        let aside = dir.appendingPathComponent("owner")
        try? FileManager.default.moveItem(at: state, to: aside)
        defer { try? FileManager.default.moveItem(at: aside, to: state) }
        let registry = AppRegistry(directory: dir, session: { _ in nil })
        let hook = nodes.onOwnerForgotten, apps = nodes.owner.launcherApps
        nodes.onOwnerForgotten = {
            await meanwhile(registry)
            await registry.removeDiscovered()
        }
        nodes.owner.launcherApps = { registry.apps }
        defer {
            nodes.onOwnerForgotten = hook
            nodes.owner.launcherApps = apps
        }
        StubProtocol.answers = ["/__ovenlight/push": (status, [:], Data("{}".utf8))]
        StubProtocol.asleep = asleep
        StubProtocol.delay = registering.isEmpty && removing.isEmpty ? 0 : 0.3
        defer {
            StubProtocol.answers = [:]
            StubProtocol.asleep = []
            StubProtocol.delay = 0
        }
        nodes.owner.pretend(sessionsThrough: [StubProtocol.self])
        defer { nodes.owner.pretend(sessionsThrough: nil) }
        nodes.owner.pretend(readyWith: StubProtocol.session())

        await registry.mergeDiscovered(hosts.map { DiscoveredApp(host: $0, manifest: OvenlightManifest(name: $0, version: 1)) })
        var removals: [String: Data] = [:]
        for host in hosts {
            removals[host] = PushRegistration.removal(key: PushKeys.publicKey(of: try XCTUnwrap(PushKeys.key(for: host, owner: true, create: true))))
        }
        registration.cameToFront()
        for app in registry.apps where registering.contains(app.host) { registration.registerIfDue(app, node: nodes.owner) }
        for app in registry.apps where removing.contains(app.host) { registration.forget(app) }
        // As each look does first (`NodeManager.registerForNotifications`).
        let looks = Task {
            while looking, !Task.isCancelled {
                registration.retryPending()
                try? await Task.sleep(for: .milliseconds(50))
            }
        }
        if let comingUp {
            nodes.owner.pretend(.start)
            Task {
                try? await Task.sleep(for: comingUp)
                nodes.owner.pretend(readyWith: StubProtocol.session())
            }
        }
        let started = ContinuousClock.now
        await nodes.disableOwner()
        let took = ContinuousClock.now - started
        looks.cancel()
        func body(of request: URLRequest) -> Data? {
            guard let stream = request.httpBodyStream else { return request.httpBody }
            stream.open()
            defer { stream.close() }
            var data = Data(), buffer = [UInt8](repeating: 0, count: 4096)
            while case let read = stream.read(&buffer, maxLength: buffer.count), read > 0 { data.append(buffer, count: read) }
            return data
        }
        var posted: [String: [Data?]] = [:]
        for host in hosts {
            posted[host] = StubProtocol.seen.filter { $0.url?.absoluteString == "https://\(host)/__ovenlight/push" }.map(body)
        }
        let owed = pending.read()
            .flatMap { try? JSONDecoder().decode([String: PushRegistration.Pending].self, from: $0) } ?? [:]
        let order = StubProtocol.seen.compactMap(\.url?.host)
        return (posted, removals, owed, took, order)
    }

    /// Leaving tells the app's connector to forget this iPhone even with its computer
    /// asleep: the membership's node stays, holding nothing and shown nowhere, until a look
    /// delivers the removal or 30 days pass, and then logs out.
    func testALeaveStillTellsTheConnector() async throws {
        let guests = GuestManager.shared, nodes = NodeManager.shared, registration = PushRegistration.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let pending = PushRegistration.shared.record(PushRegistration.pendingFile), saved = pending.read()
        defer { pending.write(saved) }
        let host = "chores.tailabc123.ts.net"
        var left: [String] = []
        func joinAndLeave() async throws -> String {
            let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "chores",
                                    invite: UUID().uuidString, host: host, name: "Chores", to: "Sam")
            await guests.accept(invite)
            let id = try XCTUnwrap(guests.membershipID(for: invite))
            left.append(id)
            XCTAssertNotNil(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: id, sharedBy: "Riley"))
            XCTAssertNotNil(PushKeys.key(for: host, owner: false, create: true), "registered for its notifications")
            await guests.leave(id)
            XCTAssertNotNil(nodes.guestNode(id), "its node logged out before the connector was told")
            XCTAssertTrue(registration.owes(through: id))
            XCTAssertFalse(registry.apps.contains { $0.membershipID == id })
            XCTAssertNil(PushKeys.key(for: host, owner: false, create: false), "the kept node opens nothing")
            XCTAssertFalse(guests.shownMemberships.contains { $0.id == id }, "the owner left still shows")
            return id
        }

        // The computer is asleep as the guest leaves, and at the next look.
        let id = try await joinAndLeave()
        registration.retryPending()
        XCTAssertTrue(registration.owes(through: id), "the removal was dropped")
        XCTAssertNotNil(nodes.guestNode(id))
        // A later look reaches it, and the connector takes the removal: the node logs out.
        registration.removalAnswered(.registered(notifies: false), at: PushRegistration.slot(host, through: id))
        XCTAssertFalse(registration.owes(through: id))
        for _ in 0..<50 where nodes.guestNode(id) != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(nodes.guestNode(id), "the node stayed once the connector took the removal")
        XCTAssertNil(nodes.memberships[id])

        // A computer asleep for 30 days: the removal is given up on, and the node logs out.
        let later = try await joinAndLeave()
        var owed = try XCTUnwrap(pending.read()
            .flatMap { try JSONDecoder().decode([String: PushRegistration.Pending].self, from: $0) })
        owed[PushRegistration.slot(host, through: later)]?.since = .now - PushRegistration.pendingFor - 60
        pending.write(try JSONEncoder().encode(owed))
        registration.retryPending()
        XCTAssertFalse(registration.owes(through: later))
        for _ in 0..<50 where nodes.guestNode(later) != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(nodes.guestNode(later), "the node stayed past 30 days")
        for id in left { await nodes.removeGuest(id) }
    }

    /// Invited again after leaving, while the removal is still owed: the phone joins as a new
    /// one, never through the membership kept to send the removal, which finishes it from its
    /// own node. Nothing of the old one names the new join.
    func testAnInviteAfterLeavingJoinsAsANewPhone() async throws {
        let guests = GuestManager.shared, nodes = NodeManager.shared, registration = PushRegistration.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let pending = PushRegistration.shared.record(PushRegistration.pendingFile), saved = pending.read()
        defer { pending.write(saved) }
        let host = "chores.tailabc123.ts.net"
        func invite(group: Bool = false) -> InviteLink {
            InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "chores",
                       invite: UUID().uuidString, host: host, name: "Chores", to: group ? "" : "Sam", group: group ? true : nil)
        }
        let first = invite()
        await guests.accept(first)
        let left = try XCTUnwrap(guests.membershipID(for: first))
        XCTAssertNotNil(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: left, sharedBy: "Riley"))
        XCTAssertNotNil(PushKeys.key(for: host, owner: false, create: true))
        nodes.memberships.update(left) { $0.guestName = "Sam" }
        await guests.leave(left)
        XCTAssertTrue(registration.owes(through: left))

        let again = invite(group: true)
        XCTAssertNil(guests.knownName(for: again), "the name field starts empty")
        XCTAssertEqual(guests.preflight(again), .ready)
        await guests.accept(again, name: "Sam")
        let joined = try XCTUnwrap(guests.membershipID(for: again))
        XCTAssertNotEqual(joined, left, "it joined through the membership kept to send the removal")
        XCTAssertTrue(registration.owes(through: left), "the removal still goes from its own node")
        XCTAssertNotNil(nodes.guestNode(left))
        await guests.cancel(again)
        await nodes.removeGuest(joined)
        await nodes.removeGuest(left)
    }

    /// The owner removed this iPhone, and their connector forgot it with the device: the
    /// removal its app's going owes is dropped unsent, and the node logs out at once, so a
    /// new invite from that owner doesn't wait on a node that can never run.
    func testADeviceTheOwnerRemovedOwesNothing() async throws {
        let guests = GuestManager.shared, nodes = NodeManager.shared, registration = PushRegistration.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let pending = PushRegistration.shared.record(PushRegistration.pendingFile), saved = pending.read()
        defer { pending.write(saved) }
        let host = "chores.tailabc123.ts.net"
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "chores",
                                invite: UUID().uuidString, host: host, name: "Chores", to: "Sam")
        await guests.accept(invite)
        let id = try XCTUnwrap(guests.membershipID(for: invite))
        addTeardownBlock { @MainActor in await nodes.removeGuest(id) }
        XCTAssertNotNil(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: id, sharedBy: "Riley"))
        XCTAssertNotNil(PushKeys.key(for: host, owner: false, create: true), "registered for its notifications")
        // Joined, with no invite waiting: one would keep the membership (`testALostLoginKeepsTheInvitesWaiting`).
        nodes.memberships.update(id) {
            $0.joined = true
            $0.pendingClaims = []
        }

        try XCTUnwrap(nodes.guestNode(id)).onLoginLost()
        for _ in 0..<50 where nodes.guestNode(id) != nil { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(registry.apps.contains { $0.membershipID == id }, "its app stayed")
        XCTAssertFalse(registration.owes(through: id), "a removal is owed to a connector that forgot this device")
        XCTAssertNil(nodes.guestNode(id), "its node waits to send a removal it never can")
        XCTAssertNil(nodes.memberships[id])
        guests.notice = nil
    }

    /// Each membership's node is a device of its own to the connector: a removal owed
    /// through one, as after Leave with the computer asleep, holds back no registration of
    /// the app the same computer shares through another, nor does that one's removal take
    /// its place. Through the same node, a removal still goes first.
    func testARemovalThroughAnotherMembershipHoldsNoRegistration() async throws {
        let guests = GuestManager.shared, nodes = NodeManager.shared, registration = PushRegistration.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let pending = PushRegistration.shared.record(PushRegistration.pendingFile), saved = pending.read()
        defer { pending.write(saved) }
        let host = "chores.tailabc123.ts.net"
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "chores",
                                invite: UUID().uuidString, host: host, name: "Chores", to: "Sam")
        await guests.accept(invite)
        let left = try XCTUnwrap(guests.membershipID(for: invite))
        let again = Membership(invite: invite)
        addTeardownBlock { @MainActor in
            await nodes.removeGuest(left)
            await nodes.removeGuest(again.id)
        }
        XCTAssertNotNil(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: left, sharedBy: "Riley"))
        XCTAssertNotNil(PushKeys.key(for: host, owner: false, create: true), "registered for its notifications")
        await guests.leave(left)
        XCTAssertTrue(registration.owes(through: left))

        // Invited again, into a membership of its own.
        nodes.memberships.upsert(again)
        let app = try XCTUnwrap(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: again.id, sharedBy: "Riley"))
        XCTAssertNotNil(PushKeys.key(for: host, owner: false, create: true))
        XCTAssertNotNil(registration.due(app), "held back by a removal another device owes")
        await registry.remove([app.id])
        XCTAssertTrue(registration.owes(through: again.id), "its own removal")
        XCTAssertTrue(registration.owes(through: left), "the second removal took the first's place")
        let back = try XCTUnwrap(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: again.id, sharedBy: "Riley"))
        XCTAssertNil(registration.due(back), "a registration the removal still owed through its node would undo")
        await registry.remove([back.id])
    }

    func testANotificationsPageStaysOnItsApp() throws {
        let app = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!)
        XCTAssertEqual(Router.page("/today?x=1#y", of: app)?.absoluteString, "https://chores.example.ts.net/today?x=1#y")
        XCTAssertEqual(Router.page("/", of: app)?.absoluteString, "https://chores.example.ts.net/")
        for path in [nil, "", "today", "//evil.example/", "https://evil.example/", "/\\evil.example"] as [String?] {
            XCTAssertNil(Router.page(path, of: app), path ?? "nil")
        }
    }

    /// A registration that got no answer, through a node whose last look its computer answered,
    /// brings the node's next look a minute on, and the look's answer sends it again: just after a
    /// join or a sign-in the computer's node may not know this iPhone's yet, with no look due.
    func testARegistrationLeftUnansweredBringsTheNextLook() async throws {
        try await registering(answering: nil) { node, posts in
            XCTAssertTrue(node.lastProbeMissed, "no look comes")
            // As the look's answers do (`onAnswers`).
            NodeManager.shared.registerForNotifications()
            try await until { posts() == 2 }
            XCTAssertEqual(posts(), 2, "the look sent nothing")
        }
    }

    /// A registration its connector took brings no look, and the next one, left unanswered, does.
    func testAnAnsweredRegistrationBringsNoLook() async throws {
        try await registering(answering: (200, Data("{}".utf8))) { node, _ in
            XCTAssertFalse(node.lastProbeMissed, "a look for a registration taken")
        }
        try await registering(answering: nil) { node, _ in XCTAssertTrue(node.lastProbeMissed, "no look for one unanswered") }
    }

    /// A registration refused with the connector's own failure (5xx), or with its not knowing
    /// this iPhone's node yet (`unknown_caller`), brings the next look. One refused for good, as by
    /// a connector without Pilot Light, for a bad request or for a caller not invited (a 403 with
    /// `not_invited`), brings none.
    func testOnlyARefusalWorthAnotherTryBringsTheNextLook() async throws {
        let unknown = try JSONSerialization.data(withJSONObject: ["error": "unknown caller", "code": "unknown_caller"])
        let notInvited = try JSONSerialization.data(withJSONObject: ["error": "not invited", "code": "not_invited"])
        let notFound = try JSONSerialization.data(withJSONObject: ["error": "404 page not found", "code": "not_found"])
        for (status, body, looks) in [(503, Data(), true), (403, unknown, true), (403, notInvited, false), (404, notFound, false), (400, Data(), false)] {
            try await registering(answering: (status, body)) { node, _ in
                XCTAssertEqual(node.lastProbeMissed, looks, "answered \(status)")
            }
        }
    }

    /// A removal owed to a computer the node's last look didn't reach (asleep, say, for days)
    /// brings no look, or Ovenlight would look every minute until the removal is given up on. One
    /// owed to a computer that answered does.
    func testARemovalOwedToAComputerThatMissedTheLastLookBringsNoLook() async throws {
        let registration = PushRegistration.shared, nodes = NodeManager.shared
        try await withPushState {
            nodes.owner.pretend(sessionsThrough: [RefusedProtocol.self])
            defer { nodes.owner.pretend(sessionsThrough: nil) }
            nodes.owner.pretend(readyWith: StubProtocol.session(), answering: [Self.recipes: true])
            for (host, looks) in [(Self.coach, false), (Self.recipes, true)] {
                let app = WebApp(name: host, startURL: URL(string: "https://\(host)/")!, discovered: true)
                _ = PushKeys.key(for: host, owner: true, create: true)
                registration.forget(app, now: false)
                for send in registration.retryPending() { await send.value }
                XCTAssertEqual(nodes.owner.lastProbeMissed, looks, host)
            }
        }
    }

    /// A registration cut short, as by Sign Out once its wait is up, brings no look: its want of an
    /// answer says nothing of the computer. The same left unanswered does.
    func testACancelledRegistrationBringsNoLook() async throws {
        let registration = PushRegistration.shared, nodes = NodeManager.shared
        try await withPushState {
            nodes.owner.pretend(sessionsThrough: [StubProtocol.self])
            defer { nodes.owner.pretend(sessionsThrough: nil) }
            nodes.owner.pretend(readyWith: StubProtocol.session(), answering: [Self.coach: true])
            // Coach's answer waits for a request that never comes.
            StubProtocol.held = [Self.coach: "nowhere.invalid"]
            defer { StubProtocol.held = [:] }
            let wait = registration.removalsWait
            registration.removalsWait = .milliseconds(300)
            defer { registration.removalsWait = wait }
            let app = WebApp(name: "Coach", startURL: URL(string: "https://\(Self.coach)/")!, discovered: true)
            registration.cameToFront()
            registration.registerIfDue(app, node: nodes.owner)
            try await until { StubProtocol.seen.contains { $0.url?.host == Self.coach } }
            // Its removal waits out the registration on its way, which the wait's end cuts short.
            registration.forget(app, now: false)
            await registration.forgetOwnersApps(in: [])
            try await Task.sleep(for: .milliseconds(300))
            XCTAssertFalse(nodes.owner.lastProbeMissed, "a look for a registration cut short")
        }
        try await registering(answering: nil) { node, _ in XCTAssertTrue(node.lastProbeMissed, "no look for one unanswered") }
    }

    /// What was sent stands for the node it went through: this iPhone's node back under a new
    /// StableID while Ovenlight stays open (a sign-in in the in-app browser, say) registers again
    /// at that read, with no look or return to the front. The same ID under a new node key, as
    /// after a key expiry's re-auth, keeps what the connector holds, and so does a first read.
    func testANodeBackUnderANewStableIDRegistersAgain() async throws {
        try await registering(answering: (200, Data("{}".utf8))) { node, posts in
            func read(_ id: String, key: String) async throws {
                await node.onStatus(try XCTUnwrap(TailnetStatus.decode(Data(#"""
                    {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
                     "Self":{"ID":"\#(id)","PublicKey":"nodekey:\#(key)","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},
                     "Peer":{"p0":{"DNSName":"\#(Self.coach).","ID":"n1","Online":true}}}
                    """#.utf8))))
            }
            let first = UUID().uuidString
            for (key, what) in [("k1", "a first read"), ("k2", "a new node key")] {
                try await read(first, key: key)
                try await until(within: .milliseconds(300)) { posts() > 1 }
                XCTAssertEqual(posts(), 1, "\(what) sent it again")
            }
            try await read(UUID().uuidString, key: "k2")
            try await until { posts() == 2 }
            XCTAssertEqual(posts(), 2, "a new StableID sent nothing")
        }
    }

    /// A registration on its way as the node comes back under a new StableID stands for the
    /// node it went through: its answer, a 200 that comes after the read, doesn't count it as
    /// sent through the new one, which registers again once it's in, with no return to the front.
    /// Named to run after testANodeBackUnderANewStableIDRegistersAgain, whose first read must be
    /// the first of the run for Coach's node.
    func testARegistrationOnItsWayUnderAnOldStableIDGoesAgain() async throws {
        try await registering(answering: (200, Data("{}".utf8))) { node, posts in
            func read(_ id: String) async throws {
                await node.onStatus(try XCTUnwrap(TailnetStatus.decode(Data(#"""
                    {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
                     "Self":{"ID":"\#(id)","PublicKey":"nodekey:k1","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},
                     "Peer":{"p0":{"DNSName":"\#(Self.coach).","ID":"n1","Online":true}}}
                    """#.utf8))))
            }
            // The ID an earlier test's read left is a move, and its registration is answered at once.
            try await read(UUID().uuidString)
            try await Task.sleep(for: .milliseconds(300))
            let before = posts()
            // The registration through the node's next StableID waits for its answer.
            StubProtocol.held = [Self.coach: "release.invalid"]
            defer { StubProtocol.held = [:] }
            try await read(UUID().uuidString)
            try await until { posts() == before + 1 }
            XCTAssertEqual(posts(), before + 1, "a new StableID sent nothing")
            try await read(UUID().uuidString)
            _ = try? await StubProtocol.session().data(from: URL(string: "https://release.invalid/")!)
            try await until { posts() == before + 2 }
            XCTAssertEqual(posts(), before + 2, "the answer to one sent through the old StableID stood for the new one")
        }
    }

    /// One on its way when its app is forgotten after the read that put it out of date sends
    /// nothing more: the removal owed outranks it.
    func testAnOutOfDateRegistrationOnItsWayGoesNoMoreForAForgottenApp() async throws {
        try await registering(answering: (200, Data("{}".utf8))) { node, posts in
            func read(_ id: String) async throws {
                await node.onStatus(try XCTUnwrap(TailnetStatus.decode(Data(#"""
                    {"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},
                     "Self":{"ID":"\#(id)","PublicKey":"nodekey:k1","DNSName":"phone.tailabc123.ts.net.","Online":true,"UserID":1},
                     "Peer":{"p0":{"DNSName":"\#(Self.coach).","ID":"n1","Online":true}}}
                    """#.utf8))))
            }
            let app = try XCTUnwrap(NodeManager.shared.appsForCopies().first)
            try await read(UUID().uuidString)
            try await Task.sleep(for: .milliseconds(300))
            let before = posts()
            StubProtocol.held = [Self.coach: "release.invalid"]
            defer { StubProtocol.held = [:] }
            try await read(UUID().uuidString)
            try await until { posts() == before + 1 }
            XCTAssertEqual(posts(), before + 1, "a new StableID sent nothing")
            try await read(UUID().uuidString)
            PushRegistration.shared.forget(app, now: false)
            _ = try? await StubProtocol.session().data(from: URL(string: "https://release.invalid/")!)
            try await Task.sleep(for: .milliseconds(500))
            XCTAssertEqual(posts(), before + 1, "a forgotten app registered again")
        }
    }

    /// A switch turned off and on again while its registration is on its way registers again
    /// as it is now once that one is done, its answer lost included: the connector may hold
    /// the one muted, which nothing else would send again before a return to the front.
    func testASwitchTurnedBackOnItsWayIsTaken() async throws {
        let offRecord = PushRegistration.shared.record(PushRegistration.offFile), off = offRecord.read()
        defer { offRecord.write(off) }
        try await registering(answering: (200, Data("{}".utf8))) { _, posts in
            let registration = PushRegistration.shared
            let app = try XCTUnwrap(NodeManager.shared.appsForCopies().first)
            // What the last registration said of the switch.
            func alerts() -> Bool? {
                guard let request = StubProtocol.seen.last(where: { $0.url?.path == "/__ovenlight/push" }) else { return nil }
                var data = request.httpBody ?? Data()
                if let stream = request.httpBodyStream {
                    stream.open()
                    defer { stream.close() }
                    var buffer = [UInt8](repeating: 0, count: 4096)
                    while case let read = stream.read(&buffer, maxLength: buffer.count), read > 0 { data.append(buffer, count: read) }
                }
                return ((try? JSONSerialization.jsonObject(with: data)) as? [String: Any])?["alerts"] as? Bool
            }
            XCTAssertEqual(alerts(), true)
            StubProtocol.held = [Self.coach: "release.invalid"]
            defer {
                StubProtocol.held = [:]
                StubProtocol.lost = []
            }
            registration.setOn(false, for: app)
            try await until { posts() == 2 }
            XCTAssertEqual(alerts(), false, "muted")
            registration.setOn(true, for: app)
            StubProtocol.lost = [Self.coach]
            _ = try? await StubProtocol.session().data(from: URL(string: "https://release.invalid/")!)
            try await until { posts() == 3 }
            XCTAssertEqual(posts(), 3, "the switch as it is now didn't go")
            XCTAssertEqual(alerts(), true, "the switch as it is now")
        }
    }

    /// Whether the test host's first return to the front is behind it (`registering`).
    private static var settled = false

    /// Registers Coach through the owner's node, whose last look its computer answered, with its
    /// connector answering `answer` (nil: nothing answers), and hands `then` the node, once the
    /// answer is in, and a count of the registrations posted.
    private func registering(answering answer: (status: Int, body: Data)?,
                             then: @MainActor (_ node: MembershipNode, _ posts: () -> Int) async throws -> Void) async throws {
        // The test host's first return to the front looks through the owner's node: after the
        // node is pretended ready, the look reads no status, and so Coach's computer as not
        // answering, which stops the registrations that follow.
        if !Self.settled {
            try await until(within: .seconds(30)) { UIApplication.shared.applicationState == .active }
            try await Task.sleep(for: .milliseconds(500))
            Self.settled = true
        }
        let registration = PushRegistration.shared, nodes = NodeManager.shared
        let standard = UserDefaults.standard, suffix = standard.object(forKey: MembershipNode.ownerSuffixKey)
        let (apps, status) = (nodes.appsForCopies, nodes.owner.status)
        defer {
            nodes.appsForCopies = apps
            nodes.owner.pretend(status: status)
            standard.set(suffix, forKey: MembershipNode.ownerSuffixKey)
        }
        try await withPushState {
            standard.set("tailabc123.ts.net", forKey: MembershipNode.ownerSuffixKey)
            nodes.owner.pretend(status: nil)
            let json = ["Content-Type": "application/json"]
            if let answer { StubProtocol.answers = ["/__ovenlight/push": (answer.status, json, answer.body)] }
            nodes.owner.pretend(sessionsThrough: [answer == nil ? RefusedProtocol.self : StubProtocol.self])
            defer { nodes.owner.pretend(sessionsThrough: nil) }
            nodes.owner.pretend(readyWith: StubProtocol.session(), answering: [Self.coach: true])
            let app = WebApp(name: "Coach", startURL: URL(string: "https://\(Self.coach)/")!, discovered: true)
            nodes.appsForCopies = { [app] }
            XCTAssertTrue(nodes.node(for: app) === nodes.owner)
            let posts = { RefusedProtocol.posts + StubProtocol.seen.filter { $0.url?.path == "/__ovenlight/push" }.count }
            registration.cameToFront()
            registration.registerIfDue(app, node: nodes.owner)
            // In once the registration was taken, or once another is due.
            try await until { registration.record(PushRegistration.registeredFile).hosts == [Self.coach] || registration.due(app) != nil }
            XCTAssertEqual(posts(), 1, "the registration didn't go")
            try await then(nodes.owner, posts)
        }
    }

    /// Runs `body` with nothing owed, kept or taken, and the requests seen from it on, putting
    /// back what was there.
    private func withPushState(_ body: @MainActor () async throws -> Void) async throws {
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        let records = [PushRegistration.pendingFile, PushRegistration.notifiesFile, PushRegistration.registeredFile].map(PushRegistration.shared.record)
        let saved = records.map { $0.read() }
        defer {
            for (record, value) in zip(records, saved) { record.write(value) }
            PushRegistration.shared.cameToFront()
        }
        records.forEach { $0.write(nil) }
        StubProtocol.seen = []
        RefusedProtocol.posts = 0
        defer {
            StubProtocol.answers = [:]
            StubProtocol.seen = []
        }
        try await body()
    }

    /// Waits up to `within` for `condition`.
    private func until(within: Duration = .seconds(10), _ condition: @MainActor () -> Bool) async throws {
        let deadline = ContinuousClock.now + within
        while !condition(), ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(20)) }
    }

    /// Fails every request at once, as a node does when the computer can't be reached.
    private final class RefusedProtocol: URLProtocol {
        private static let lock = NSLock()
        private static var _posts = 0
        /// The registrations and removals it failed.
        static var posts: Int {
            get { lock.withLock { _posts } }
            set { lock.withLock { _posts = newValue } }
        }
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            if request.url?.path == "/__ovenlight/push" { Self.posts += 1 }
            client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost))
        }
        override func stopLoading() {}
    }
}

/// The relay's /v1/phone routes, through StubProtocol: what each request carried, in order,
/// and what each is answered, by default as the relay answers a phone that holds its secret.
final class StubRelay: @unchecked Sendable {
    struct Request {
        var method: String
        var path: String
        var body: NSDictionary
    }

    private let lock = NSLock()
    private var _requests: [Request] = []
    private var _answer: (Request) -> (status: Int, body: String) = StubRelay.honest

    var requests: [Request] { lock.withLock { _requests } }
    var answer: (Request) -> (status: Int, body: String) {
        get { lock.withLock { _answer } }
        set { lock.withLock { _answer = newValue } }
    }

    /// A claim's 202, a DELETE's 204, and a PUT's 200 with the seq it carried.
    static func honest(_ request: Request) -> (status: Int, body: String) {
        switch (request.method, request.path) {
        case ("POST", _): (202, "{}")
        case ("DELETE", _): (204, "")
        default: (200, #"{"seq":\#(request.body["seq"] as? Int ?? 0)}"#)
        }
    }

    /// Answers StubProtocol's requests to /v1/phone from here on.
    func start() {
        StubProtocol.onRequest = { [self] request in
            guard let path = request.url?.path, path.hasPrefix("/v1/phone") else { return }
            let recorded = Request(method: request.httpMethod ?? "", path: path, body: Self.body(of: request))
            let answer = lock.withLock {
                _requests.append(recorded)
                return _answer
            }(recorded)
            StubProtocol.answers[path] = (answer.status, ["Content-Type": "application/json"], Data(answer.body.utf8))
        }
    }

    private static func body(of request: URLRequest) -> NSDictionary {
        var data = request.httpBody ?? Data()
        if let stream = request.httpBodyStream {
            stream.open()
            defer { stream.close() }
            var buffer = [UInt8](repeating: 0, count: 4096)
            while case let read = stream.read(&buffer, maxLength: buffer.count), read > 0 { data.append(buffer, count: read) }
        }
        return ((try? JSONSerialization.jsonObject(with: data)) as? NSDictionary) ?? [:]
    }
}

/// Push grants: the relay sends to this iPhone only for a computer it allows, by the hash of
/// each app's grant, in a set bound to this iPhone's address by a claim it answered.
@MainActor
final class PushGrantTests: XCTestCase {
    private var relay = StubRelay()

    override func setUp() {
        StubProtocol.seen = []
        StubProtocol.answers = [:]
        relay = StubRelay()
        relay.start()
        PushKeys.deleteAll()
        PushKeys.setBinding(nil)
    }

    override func tearDown() {
        StubProtocol.onRequest = nil
        StubProtocol.answers = [:]
        StubProtocol.seen = []
        PushKeys.deleteAll()
        PushKeys.setBinding(nil)
    }

    private static let chores = WebApp(name: "Chores", startURL: URL(string: "https://chores.example.ts.net/")!, discovered: true)
    private static let guide = WebApp(name: "Guide", startURL: URL(string: "https://guide.example.ts.net/")!, discovered: true)
    private static let address: NSDictionary = ["apns": ["token": "ab12", "sandbox": PushRegistration.sandbox]]

    /// A registration with defaults and a folder of its own, as a fresh install has, whose
    /// relay is the stub. `folder`: another registration's, as the same install's.
    private func registration(_ name: String = #function, folder: URL? = nil) throws -> PushRegistration {
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defaults.removePersistentDomain(forName: name)
        addTeardownBlock { defaults.removePersistentDomain(forName: name) }
        let directory = folder ?? FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(name)", isDirectory: true)
        if folder == nil {
            try? FileManager.default.removeItem(at: directory)
            addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        }
        let registration = PushRegistration(defaults: defaults, directory: directory)
        registration.relaySession = { StubProtocol.session() }
        return registration
    }

    /// The token ab12 arrives, Chores' computer has Pilot Light, its claim goes, and the
    /// challenge it brought is answered.
    private func bind(_ registration: PushRegistration) async throws {
        registration.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(Self.chores, at: registration)
        await registration.answer("c1").value
        XCTAssertNotNil(registration.binding?.secret, "not bound")
    }

    /// The app's connector answers that its computer has Pilot Light, and whatever that sets
    /// off at the relay ends. As the answer to an earlier registration, so the next one is
    /// still due.
    private func hearPilotLight(_ app: WebApp, at registration: PushRegistration) async throws {
        XCTAssertNotNil(registration.due(app), "its key wasn't made")
        registration.answered(.registered(notifies: true), for: app.host, body: Data(), misses: nil)
        await settle(registration)
    }

    /// Waits for the relay steps under way, and any they set off, without starting one.
    private func settle(_ registration: PushRegistration) async {
        while let work = registration.relayWork {
            await work.value
            if registration.relayWork == work { return }
        }
    }

    /// The removals owed, as saved in the test's folder.
    private func owed(_ name: String = #function) throws -> [String: PushRegistration.Pending] {
        try XCTUnwrap(UnbackedRecord(file: FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(name)", isDirectory: true)
            .appendingPathComponent(PushRegistration.pendingFile)).read()
            .flatMap { try JSONDecoder().decode([String: PushRegistration.Pending].self, from: $0) })
    }

    private func registered(_ app: WebApp, at registration: PushRegistration) throws -> NSDictionary {
        try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(registration.due(app)?.body)) as? NSDictionary)
    }

    /// The grant hash the relay holds for the host's key, under the binding's secret.
    private func grantHash(_ host: String, at registration: PushRegistration) throws -> String {
        try grantHash(XCTUnwrap(PushKeys.key(for: host, owner: host != PushKeys.selfHost, create: false)), at: registration)
    }

    private func grantHash(_ key: Curve25519.KeyAgreement.PrivateKey, at registration: PushRegistration) throws -> String {
        try grantHash(key, secret: XCTUnwrap(registration.binding?.secret))
    }

    private func grantHash(_ key: Curve25519.KeyAgreement.PrivateKey, secret: String) throws -> String {
        PushRegistration.grantHash(of: key, secret: try XCTUnwrap(MailboxSeal.decodeBase64URL(secret)))
    }

    private var puts: [StubRelay.Request] { relay.requests.filter { $0.method == "PUT" } }

    /// A ticket as the relay makes one, 22 base64url characters: one for each seq here.
    nonisolated private static func ticket(_ seq: Int) -> String { "tk" + String(repeating: "A", count: 18) + String(format: "%02d", seq % 100) }

    /// The relay as it answers once it hands out tickets: a PUT's 200 carries `ticket(seq)`.
    private func ticketing() {
        relay.answer = { request in
            let seq = request.body["seq"] as? Int ?? 0
            return request.method == "PUT" ? (200, #"{"seq":\#(seq),"ticket":"\#(Self.ticket(seq))"}"#) : StubRelay.honest(request)
        }
    }

    /// The binding as if the relay last took no grants, holding `ticket`, and the PUT that follows.
    private func putAgain(_ registration: PushRegistration, holding ticket: String?) async throws {
        var held = try XCTUnwrap(registration.binding)
        held.grants = []
        held.ticket = ticket
        registration.binding = held
        await registration.syncRelay().value
    }

    /// The connector gets the address and the grant only once the relay has confirmed a set
    /// that holds the grant: before, a push it sent would only be refused.
    func testDueWithholdsTheAddressAndGrantUntilTheRelayConfirms() async throws {
        let registration = try registration()
        registration.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(Self.chores, at: registration)
        let unbound = try registered(Self.chores, at: registration)
        XCTAssertNil(unbound["to"], "before the claim was answered")
        XCTAssertNil(unbound["grant"])
        XCTAssertTrue(puts.isEmpty, "a PUT with no binding")

        relay.answer = { _ in (500, "") }
        await registration.answer("c1").value
        XCTAssertNil(try registered(Self.chores, at: registration)["to"], "the relay didn't confirm the answer")

        relay.answer = StubRelay.honest
        await registration.answer("c2").value
        let key = try XCTUnwrap(PushKeys.key(for: Self.chores.host, owner: true, create: false))
        let bound = try registered(Self.chores, at: registration)
        XCTAssertEqual(bound["to"] as? NSDictionary, Self.address)
        XCTAssertEqual(bound["grant"] as? String, PushRegistration.grant(of: key))
        let answer = try XCTUnwrap(puts.last?.body)
        XCTAssertEqual(answer["c"] as? String, "c2")
        XCTAssertEqual(answer["grants"] as? [String], [try grantHash(key, secret: XCTUnwrap(answer["newSecret"] as? String))])
        XCTAssertEqual(answer["to"] as? NSDictionary, Self.address)
        XCTAssertNil(answer["secret"])

        // Another app's grant waits for a set that holds it.
        relay.answer = { _ in (503, "") }
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertNil(try registered(Self.guide, at: registration)["to"], "the relay didn't confirm the set with its grant")
        XCTAssertNil(try registered(Self.guide, at: registration)["grant"])
        relay.answer = StubRelay.honest
        await registration.syncRelay().value
        XCTAssertEqual(try registered(Self.guide, at: registration)["to"] as? NSDictionary, Self.address)
    }

    /// Removing an app takes its grant from the relay at once, though its computer is asleep:
    /// it would otherwise go on reaching this iPhone until it hears.
    func testForgetPutsTheSmallerSetWithNoComputerReachable() async throws {
        let registration = try registration()
        try await bind(registration)
        try await hearPilotLight(Self.guide, at: registration)
        let guide = try grantHash(Self.guide.host, at: registration), secret = try XCTUnwrap(registration.binding?.secret)
        let before = puts.count
        registration.forget(Self.chores)
        await settle(registration)
        let sent = Array(puts.dropFirst(before))
        XCTAssertEqual(sent.count, 1)
        XCTAssertEqual(sent.first?.body["grants"] as? [String], [guide])
        XCTAssertEqual(sent.first?.body["secret"] as? String, secret)
        XCTAssertEqual(sent.first?.body["seq"] as? Int, 3)
        XCTAssertNil(sent.first?.body["c"])
        XCTAssertEqual(registration.binding?.grants, [guide])
    }

    /// A computer that answers the registration with the address `notifies: false` and the one
    /// without it `notifies: true` has its first change taken and the next one only after
    /// Ovenlight comes to the front again: one registration more and one PUT, not a registration
    /// and a PUT at each answer. The test asks for the registration again after each answer, as
    /// `registerIfDue` and each relay 200 do. A real change still registers once more and puts
    /// the grants once.
    func testAComputerFlippingItsAnswerRegistersAtMostOnceMore() async throws {
        let registration = try registration(), session = StubProtocol.session()
        // Another grant keeps the address bound while Chores' goes.
        _ = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true)
        try await bind(registration)
        registration.registerAgain()
        await settle(registration)
        /// Registers as often as one is due, up to ten times, with the computer answering
        /// `notifies` by whether the registration has the address; the registrations and PUTs that took.
        func register(answering answer: (_ addressed: Bool) -> Bool) async throws -> (posts: Int, puts: Int) {
            let before = puts.count
            var posts = 0
            while posts < 10, let (body, _) = registration.due(Self.chores) {
                let addressed = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? NSDictionary)["to"] != nil
                StubProtocol.answers["/__ovenlight/push"] = (200, [:], Data(#"{"notifies":\#(answer(addressed))}"#.utf8))
                let outcome = await PushRegistration.post(body, to: Self.chores.host, session: session)
                posts += 1
                registration.answered(outcome, for: Self.chores.host, body: body, misses: nil)
                await settle(registration)
            }
            return (posts, puts.count - before)
        }
        let flipping = try await register { !$0 }
        XCTAssertEqual(flipping.posts, 2, "registrations")
        XCTAssertEqual(flipping.puts, 1, "PUTs")
        XCTAssertFalse(registration.hasPilotLight(Self.chores.host), "the first change stands")

        registration.registerAgain()
        await settle(registration)
        let honest = try await register { _ in true }
        XCTAssertEqual(honest.posts, 2, "the change, then the address")
        XCTAssertEqual(honest.puts, 1, "the grant")
        XCTAssertTrue(registration.hasPilotLight(Self.chores.host))
    }

    /// Sign Out takes the grants of the apps found on the owner's computers from the relay
    /// before it's done, and leaves the rest.
    func testSignOutPutsTheSmallerSet() async throws {
        let registration = try registration()
        registration.removalsWait = .seconds(2)
        _ = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true)
        try await bind(registration)
        let own = try grantHash(PushKeys.selfHost, at: registration)
        XCTAssertEqual(registration.binding?.grants.count, 2)
        await registration.forgetOwnersApps(in: [Self.chores])
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [own], "the Sign Out ended before its PUT")
        XCTAssertEqual(registration.binding?.grants, [own])
    }

    /// Sign Out takes the owner's Offline Alerts, all-clears and Pilot Light's test out of
    /// Notification Center, which name the computer and its apps. It leaves the apps' and the
    /// free month's two reminders, whose subscription outlives Sign Out.
    func testSignOutClearsTheOwnersComputerNotifications() async throws {
        let registration = try registration()
        registration.removalsWait = .seconds(2)
        let center = UNUserNotificationCenter.current()
        _ = try? await center.requestAuthorization(options: [.alert, .provisional])
        let threads = [PushPresentation.computers: "\(#function).down", PushPresentation.pilotLight: "\(#function).test",
                       Self.guide.host: "\(#function).guide"]
        var requests = threads.map { thread, id in
            let content = UNMutableNotificationContent()
            content.title = "Den PC is offline"
            content.threadIdentifier = thread
            content.interruptionLevel = .passive
            return UNNotificationRequest(identifier: id, content: content, trigger: nil)
        }
        requests += TrialReminder.ids.map {
            UNNotificationRequest(identifier: $0, content: TrialReminder.content(ends: .now, price: "$4.99 a month"), trigger: nil)
        }
        for request in requests { try await center.add(request) }
        let ids = Set(requests.map(\.identifier))
        defer { center.removeDeliveredNotifications(withIdentifiers: Array(ids)) }
        func delivered() async -> Set<String> {
            Set(await center.deliveredNotifications().map(\.request.identifier)).intersection(ids)
        }
        for _ in 0..<50 where await delivered().count < ids.count { try await Task.sleep(for: .milliseconds(100)) }
        let shown = await delivered()
        XCTAssertEqual(shown, ids)
        await registration.forgetOwnersApps(in: [])
        let stays = Set(["\(#function).guide"] + TrialReminder.ids)
        for _ in 0..<50 where await delivered().count > stays.count { try await Task.sleep(for: .milliseconds(100)) }
        let left = await delivered()
        XCTAssertEqual(left, stays, "Sign Out left the computer's or took a reminder")
    }

    /// A removal while the keys can't be read is owed at once: its computer drops out of the
    /// set and gets nothing more. Once the keys read, the next look puts the smaller set and
    /// queues its connector's removal by the key the app had, and the key goes.
    func testARemovalDuringAKeyReadFailureGoesOnceReadsRecover() async throws {
        let registration = try registration()
        try await bind(registration)
        try await hearPilotLight(Self.guide, at: registration)
        let guide = try grantHash(Self.guide.host, at: registration)
        let key = try XCTUnwrap(PushKeys.key(for: Self.chores.host, owner: true, create: false))
        let before = puts.count
        PushKeys.readsFail = true
        defer { PushKeys.readsFail = false }
        registration.forget(Self.chores)
        await settle(registration)
        XCTAssertEqual(puts.count, before, "a set put with the keys unread")
        XCTAssertFalse(registration.hasPilotLight(Self.chores.host), "its computer is still sent the address")
        XCTAssertEqual(Array(try owed().keys), [Self.chores.host], "the removal isn't owed")
        XCTAssertNil(try owed()[Self.chores.host]?.body)
        XCTAssertNotNil(PushKeys.key(for: Self.chores.host, owner: true, create: false), "the key went before its removal")

        PushKeys.readsFail = false
        registration.retryPending()
        await settle(registration)
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [guide])
        XCTAssertEqual(try owed()[Self.chores.host]?.body, PushRegistration.removal(key: PushKeys.publicKey(of: key)))
        XCTAssertNil(PushKeys.key(for: Self.chores.host, owner: true, create: false))
    }

    /// Sign Out while the keys can't be read owes each removal as a removal does, and they go
    /// once the keys read.
    func testASignOutDuringAKeyReadFailureGoesOnceReadsRecover() async throws {
        let registration = try registration()
        registration.removalsWait = .seconds(2)
        _ = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true)
        try await bind(registration)
        let own = try grantHash(PushKeys.selfHost, at: registration)
        let key = try XCTUnwrap(PushKeys.key(for: Self.chores.host, owner: true, create: false))
        let before = puts.count
        PushKeys.readsFail = true
        defer { PushKeys.readsFail = false }
        await registration.forgetOwnersApps(in: [Self.chores])
        XCTAssertEqual(puts.count, before, "a set put with the keys unread")
        XCTAssertEqual(Array(try owed().keys), [Self.chores.host], "the removal isn't owed")
        XCTAssertNil(try owed()[Self.chores.host]?.body)

        PushKeys.readsFail = false
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [own])
        XCTAssertEqual(try owed()[Self.chores.host]?.body, PushRegistration.removal(key: PushKeys.publicKey(of: key)))
        XCTAssertNil(PushKeys.key(for: Self.chores.host, owner: true, create: false))
    }

    /// The relay's challenge comes as a background push, which iOS hands over with Ovenlight
    /// in front or not, before any token this launch: it's answered from the pending claim
    /// alone, and never taken for a mailbox wake. Once bound, a challenge puts the grants once
    /// (`testAChallengeWhileBoundPutsOnce`).
    func testAChallengeIsAnsweredWhileUnboundInTheBackgroundToo() async throws {
        let shared = PushRegistration.shared, session = shared.relaySession
        shared.relaySession = { StubProtocol.session() }
        defer {
            shared.relaySession = session
            shared.binding = nil
        }
        // A purchase made the self key, so there's a grant to hold.
        let key = try XCTUnwrap(PushKeys.key(for: PushKeys.selfHost, owner: false, create: true))
        shared.binding = PushRegistration.Binding(token: "ab12")
        let delegate = AppDelegate()
        func deliver(_ challenge: String) async -> UIBackgroundFetchResult {
            await withCheckedContinuation { done in
                delegate.application(.shared, didReceiveRemoteNotification: ["aps": ["content-available": 1], PushRegistration.claimField: challenge]) {
                    done.resume(returning: $0)
                }
            }
        }
        let answered = await deliver("c1")
        XCTAssertEqual(answered, .newData)
        XCTAssertEqual(puts.count, 1)
        let body = try XCTUnwrap(puts.first?.body)
        XCTAssertEqual(body["to"] as? NSDictionary, Self.address)
        XCTAssertEqual(body["c"] as? String, "c1")
        XCTAssertEqual(body["seq"] as? Int, 1)
        let secret = try XCTUnwrap(body["newSecret"] as? String)
        XCTAssertEqual(body["grants"] as? [String], [try grantHash(key, secret: secret)])
        XCTAssertEqual(MailboxSeal.decodeBase64URL(secret)?.count, 32)
        XCTAssertNil(body["secret"])
        XCTAssertEqual(shared.binding?.secret, secret)

        let again = await deliver("c2")
        XCTAssertEqual(again, .newData)
        XCTAssertEqual(relay.requests.count, 2, "a challenge while bound doesn't put once")
        XCTAssertEqual(puts.last?.body["secret"] as? String, secret)
        XCTAssertNil(puts.last?.body["c"], "a challenge answered while bound")
        XCTAssertEqual(shared.binding?.secret, secret)
    }

    /// A PUT the relay finds stale (409) goes again above the seq it answers, with the secret.
    func testA409RetriesAboveTheStoredSeq() async throws {
        let registration = try registration()
        try await bind(registration)
        relay.answer = { request in
            request.method == "PUT" && request.body["secret"] != nil && (request.body["seq"] as? Int ?? 0) <= 7
                ? (409, #"{"seq":7}"#) : StubRelay.honest(request)
        }
        try await hearPilotLight(Self.guide, at: registration)
        let secret = try XCTUnwrap(registration.binding?.secret)
        XCTAssertEqual(puts.dropFirst().map { $0.body["seq"] as? Int }, [2, 8])
        XCTAssertEqual(puts.dropFirst().map { $0.body["secret"] as? String }, [secret, secret])
        XCTAssertEqual(registration.binding?.seq, 8)
        XCTAssertEqual(Set(registration.binding?.grants ?? []), [try grantHash(Self.chores.host, at: registration), try grantHash(Self.guide.host, at: registration)])
    }

    /// A seq the relay answers outside its own rule for one, a whole number from 0 through
    /// 2^53 - 1, is no seq: a 409 with one keeps the seq held, a 200 with one keeps the seq
    /// that went, and the next PUT goes above it. The rule's ends are the line: 2^53 and -1
    /// are none, and 2^53 - 1 is kept.
    func testASeqTheRelayWouldRefuseIsNone() async throws {
        let registration = try registration()
        try await bind(registration)
        let past = #"{"seq":9223372036854775807}"#
        relay.answer = { request in request.method == "PUT" ? (409, past) : StubRelay.honest(request) }
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertEqual(registration.binding?.seq, 1, "the 409's seq was kept")
        relay.answer = { request in request.method == "PUT" ? (200, past) : StubRelay.honest(request) }
        await registration.syncRelay().value
        XCTAssertEqual(registration.binding?.seq, 2, "the 200's seq was kept")
        relay.answer = StubRelay.honest
        registration.forget(Self.guide)
        await settle(registration)
        XCTAssertEqual(puts.dropFirst().map { $0.body["seq"] as? Int }, [2, 2, 3])
        func answer(_ seq: String) {
            relay.answer = { request in request.method == "PUT" ? (200, #"{"seq":\#(seq)}"#) : StubRelay.honest(request) }
        }
        // Apps new to the phone, since a forgotten one's key waits for its removal to be told.
        let lamp = WebApp(name: "Lamp", startURL: URL(string: "https://lamp.example.ts.net/")!, discovered: true)
        let oven = WebApp(name: "Oven", startURL: URL(string: "https://oven.example.ts.net/")!, discovered: true)
        answer("9007199254740992")
        try await hearPilotLight(lamp, at: registration)
        XCTAssertEqual(registration.binding?.seq, 4, "a 200's seq of 2^53 was kept")
        answer("-1")
        registration.forget(lamp)
        await settle(registration)
        XCTAssertEqual(registration.binding?.seq, 5, "a 200's seq of -1 was kept")
        answer("9007199254740991")
        try await hearPilotLight(oven, at: registration)
        XCTAssertEqual(registration.binding?.seq, 9007199254740991, "a 200's seq of 2^53 - 1 wasn't kept")
    }

    /// Each PUT's 200, the claim's answer's and a later one's, carries the relay's ticket for
    /// the secret, and the binding keeps the latest.
    func testTheTicketIsKeptFromEach200() async throws {
        let registration = try registration()
        ticketing()
        try await bind(registration)
        XCTAssertEqual(registration.binding?.ticket, Self.ticket(1), "not kept from the claim's answer")
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertEqual(registration.binding?.ticket, Self.ticket(2), "not kept from the later PUT")
    }

    /// A PUT under the secret sends the ticket the binding holds beside it, and none while it
    /// holds none.
    func testTheTicketGoesBesideTheSecretOnlyWhenHeld() async throws {
        let registration = try registration()
        try await bind(registration)
        try await putAgain(registration, holding: nil)
        XCTAssertEqual(puts.count, 2)
        XCTAssertNil(puts.last?.body["ticket"], "a ticket sent with none held")
        try await putAgain(registration, holding: Self.ticket(7))
        XCTAssertEqual(puts.count, 3)
        XCTAssertEqual(puts.last?.body["ticket"] as? String, Self.ticket(7))
        XCTAssertEqual(puts.last?.body["secret"] as? String, try XCTUnwrap(registration.binding?.secret))
    }

    /// Only a PUT under the secret carries the ticket: a claim, a claim's answer and a DELETE
    /// never do, even from a binding that holds one.
    func testAClaimItsAnswerAndADeleteNeverCarryTheTicket() async throws {
        let registration = try registration()
        registration.binding = PushRegistration.Binding(token: "ab12", retired: [PushRegistration.Retired(token: "cd34", secret: "s")], ticket: Self.ticket(7))
        relay.answer = { request in ["DELETE", "PUT"].contains(request.method) ? (503, "") : StubRelay.honest(request) }
        registration.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(Self.chores, at: registration)
        await registration.answer("c1").value
        XCTAssertEqual(Set(relay.requests.map(\.method)), ["DELETE", "POST", "PUT"])
        XCTAssertEqual(relay.requests.filter { $0.body["ticket"] != nil }.map(\.method), [], "a ticket sent")
        XCTAssertEqual(puts.last?.body["c"] as? String, "c1")
        // Only a 200 sets a ticket, so one still held went with every call.
        XCTAssertEqual(registration.binding?.ticket, Self.ticket(7), "the ticket was gone before the calls")
    }

    /// A 200 with no ticket leaves none held, as from a relay before tickets, and so does one
    /// not in the relay's shape, 22 base64url characters: shorter, longer, with another
    /// character, or not a string.
    func testATicketNotInTheRelaysShapeIsNone() async throws {
        let registration = try registration()
        try await bind(registration)
        let tail = String(repeating: "A", count: 20)
        let answers = [("none", ""), ("too short", #","ticket":"\#(tail)a""#), ("too long", #","ticket":"\#(tail)abc""#),
                       ("a plus", #","ticket":"\#(tail)a+""#), ("padded", #","ticket":"\#(tail)a=""#),
                       ("a number", #","ticket":1234567890123456789012"#)]
        var kept: [String] = []
        for (name, field) in answers {
            relay.answer = { request in
                request.method == "PUT" ? (200, #"{"seq":\#(request.body["seq"] as? Int ?? 0)\#(field)}"#) : StubRelay.honest(request)
            }
            try await putAgain(registration, holding: Self.ticket(7))
            if registration.binding?.ticket != nil { kept.append(name) }
        }
        XCTAssertEqual(puts.count, 1 + answers.count)
        XCTAssertEqual(kept, [], "taken as a ticket")
    }

    /// A 409 keeps the ticket, and each PUT that goes again above the relay's seq carries it.
    func testAConflictKeepsTheTicket() async throws {
        let registration = try registration()
        try await bind(registration)
        relay.answer = { request in request.method == "PUT" ? (409, #"{"seq":\#(request.body["seq"] as? Int ?? 0)}"#) : StubRelay.honest(request) }
        try await putAgain(registration, holding: Self.ticket(7))
        XCTAssertEqual(puts.dropFirst().map { $0.body["ticket"] as? String }, Array(repeating: Self.ticket(7), count: 4))
        XCTAssertEqual(registration.binding?.ticket, Self.ticket(7), "lost at a 409")
    }

    /// A 401 says the relay holds no binding for the secret, and the ticket goes with it.
    func testA401LosesTheTicket() async throws {
        let registration = try registration()
        ticketing()
        try await bind(registration)
        XCTAssertNotNil(registration.binding?.ticket)
        relay.answer = { request in request.method == "PUT" ? (401, "{}") : StubRelay.honest(request) }
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertNil(registration.binding?.secret, "the binding wasn't dropped")
        XCTAssertNil(registration.binding?.ticket, "kept past a 401")
    }

    /// A new address starts a new binding, and the old address's ticket goes with the old one.
    func testANewAddressLosesTheTicket() async throws {
        let registration = try registration()
        ticketing()
        try await bind(registration)
        XCTAssertNotNil(registration.binding?.ticket)
        registration.didRegister(Data([0xcd, 0x34]))
        await settle(registration)
        XCTAssertEqual(registration.binding?.token, "cd34")
        XCTAssertNil(registration.binding?.ticket, "kept for the new address")
    }

    /// A binding saved before tickets, with no ticket in it, still reads, holding none.
    func testABindingSavedWithoutATicketStillReads() throws {
        let registration = try registration()
        // Marks the binding this install's, as a build before tickets did.
        registration.binding = PushRegistration.Binding(token: "ab12")
        XCTAssertTrue(PushKeys.setBinding(Data(#"{"token":"ab12","secret":"s","seq":3,"grants":["g"],"retired":[]}"#.utf8)))
        XCTAssertEqual(registration.binding, PushRegistration.Binding(token: "ab12", secret: "s", seq: 3, grants: ["g"]))
    }

    /// A challenge while bound says the relay found the address unbound, as when it lost the
    /// row: one PUT goes at once under the secret, beside its ticket, though the grants are as
    /// the relay last took them.
    func testAChallengeWhileBoundPutsOnce() async throws {
        let registration = try registration()
        ticketing()
        try await bind(registration)
        let before = relay.requests.count
        await registration.answer("c5").value
        XCTAssertEqual(relay.requests.dropFirst(before).map(\.method), ["PUT"])
        let put = try XCTUnwrap(puts.last?.body)
        XCTAssertEqual(put["secret"] as? String, try XCTUnwrap(registration.binding?.secret))
        XCTAssertEqual(put["ticket"] as? String, Self.ticket(1))
        XCTAssertNil(put["c"], "the challenge sent with no 401")
    }

    /// A 200 to that PUT says the relay holds the binding: it stays as it was, with its ticket,
    /// the challenge kept nowhere, and the next sync puts nothing.
    func testAChallengesPut200KeepsTheBinding() async throws {
        let registration = try registration()
        ticketing()
        try await bind(registration)
        let held = try XCTUnwrap(registration.binding)
        relay.answer = { request in
            request.method == "PUT" ? (200, #"{"seq":\#(request.body["seq"] as? Int ?? 0),"ticket":"\#(Self.ticket(1))"}"#) : StubRelay.honest(request)
        }
        await registration.answer("c5").value
        var after = try XCTUnwrap(registration.binding)
        XCTAssertEqual(after.seq, held.seq + 1)
        after.seq = held.seq
        after.confirmed = held.confirmed
        XCTAssertEqual(after, held, "the binding changed")
        let before = puts.count
        await registration.syncRelay().value
        XCTAssertEqual(puts.count, before, "the challenge still held")
    }

    /// A 401 to that PUT says the relay lost the row: the binding resets, and the challenge held
    /// for it binds the address again with a new secret and the ticket that answer brings, with
    /// no claim of this iPhone's.
    func testA401ToAChallengesPutAnswersTheChallenge() async throws {
        let registration = try registration()
        try await bind(registration)
        let old = try XCTUnwrap(registration.binding?.secret)
        relay.answer = { request in
            guard request.method == "PUT" else { return StubRelay.honest(request) }
            return request.body["secret"] != nil ? (401, "{}") : (200, #"{"seq":\#(request.body["seq"] as? Int ?? 0),"ticket":"\#(Self.ticket(9))"}"#)
        }
        let before = relay.requests.count
        await registration.answer("c5").value
        let sent = relay.requests.dropFirst(before)
        XCTAssertEqual(sent.map(\.path), ["/v1/phone", "/v1/phone"], "a claim of its own")
        let answer = try XCTUnwrap(sent.last?.body)
        XCTAssertEqual(answer["c"] as? String, "c5")
        let secret = try XCTUnwrap(answer["newSecret"] as? String)
        XCTAssertNotEqual(secret, old)
        XCTAssertEqual(registration.binding?.secret, secret, "not bound again")
        XCTAssertEqual(registration.binding?.ticket, Self.ticket(9))
    }

    /// The 401 tells no computer before the held challenge's answer, which the relay takes: the
    /// binding stands until then, and after it each registration is as it was, so none is due.
    func testA401ToAChallengesPutTellsNoComputerWhenItsAnswerIsTaken() async throws {
        final class Seen: @unchecked Sendable { var bound: Bool? }
        let registration = try registration()
        try await bind(registration)
        let body = try XCTUnwrap(registration.due(Self.chores)?.body)
        registration.answered(.registered(notifies: true), for: Self.chores.host, body: body, misses: nil)
        XCTAssertNil(registration.due(Self.chores), "sent already")
        let seen = Seen()
        relay.answer = { request in
            guard request.method == "PUT" else { return StubRelay.honest(request) }
            if request.body["secret"] != nil { return (401, "{}") }
            if case .item(let data) = PushKeys.binding() {
                seen.bound = (try? JSONDecoder().decode(PushRegistration.Binding.self, from: data))?.secret != nil
            }
            return (200, #"{"seq":\#(request.body["seq"] as? Int ?? 0)}"#)
        }
        await registration.answer("c5").value
        XCTAssertEqual(seen.bound, true, "the binding went before the answer")
        XCTAssertNotNil(registration.binding?.secret, "not bound again")
        XCTAssertNil(registration.due(Self.chores), "a registration though the answer was taken")
    }

    /// An answer to the held challenge that fails claims as before, once: the relay no longer
    /// took the challenge (401), or the answer didn't get through.
    func testAFailedAnswerToTheHeldChallengeClaims() async throws {
        for status in [401, 503] {
            PushKeys.deleteAll()
            PushKeys.setBinding(nil)
            relay.answer = StubRelay.honest
            let registration = try registration("\(#function).\(status)")
            try await bind(registration)
            relay.answer = { request in
                guard request.method == "PUT" else { return StubRelay.honest(request) }
                return (request.body["secret"] != nil ? 401 : status, "{}")
            }
            let before = relay.requests.count
            await registration.answer("c5").value
            XCTAssertEqual(relay.requests.dropFirst(before).map(\.path), ["/v1/phone", "/v1/phone", "/v1/phone/claim"], "\(status)")
            XCTAssertNil(registration.binding?.secret, "\(status)")
        }
    }

    /// A phone that allows nothing sends nothing for a challenge while bound, as before.
    func testAChallengeToAPhoneThatAllowsNothingDoesNothing() async throws {
        let registration = try registration()
        try await bind(registration)
        let held = registration.binding
        PushKeys.delete(host: Self.chores.host)
        let before = relay.requests.count
        await registration.answer("c5").value
        XCTAssertEqual(relay.requests.count, before, "a relay step with nothing allowed")
        XCTAssertEqual(registration.binding, held)
    }

    /// A second challenge while the first one's PUT is on its way starts no PUT of its own.
    func testASecondChallengeDuringItsPutMakesNoSecondPut() async throws {
        let registration = try registration()
        try await bind(registration)
        let before = puts.count
        let first = registration.answer("c5"), second = registration.answer("c6")
        await first.value
        await second.value
        XCTAssertEqual(puts.count, before + 1)
    }

    /// The grant is HKDF-SHA256 of the app's push key's raw bytes, as the relay and the
    /// Android app derive it, and the relay keeps the SHA-256 of its 16 bytes' digest and the
    /// secret's 32 bytes' digest. The shared vector in docs/protocol.md.
    func testTheGrantMatchesTheSharedVector() throws {
        let key = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: Data(UInt8(1)...32))
        XCTAssertEqual(key.rawRepresentation, Data(UInt8(1)...32), "the key's raw bytes aren't as given")
        let grant = PushRegistration.grant(of: key), secret = Data(UInt8(0x21)...0x40)
        XCTAssertEqual(grant, "EuthPyuOWDx37c7miVWazQ")
        XCTAssertEqual(MailboxSeal.name(secret), "ISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0-P0A")
        XCTAssertEqual(MailboxSeal.name(Data(SHA256.hash(data: try XCTUnwrap(MailboxSeal.decodeBase64URL(grant))))),
                       "ppvViaEq3gAX69a0dnhvq2snmSIRgJ_23hKYdtCQnN0")
        XCTAssertEqual(MailboxSeal.name(Data(SHA256.hash(data: secret))), "fu5YAN3NOzzJ_QR4Mc2FNuPD9X9E10b1FdqT8EjunpE")
        XCTAssertEqual(PushRegistration.grantHash(of: key, secret: secret), "yFER6D2F8h37TRCO9VCZV46XfixsGqwnzoA2Ev2CdNI")
    }

    /// A guest who only takes the app's Keep Warm copies, with notifications off, still needs
    /// its grant at the relay: the computer's wakes, which bring each new copy, are sent with
    /// it, and come back refused without it. Its connector answers `notifies` from its Pilot
    /// Light alone, whatever the registration's switches.
    func testACopiesOnlyRegistrationsHostIsInTheGrantSet() async throws {
        let registration = try registration()
        registration.didRegister(Data([0xab, 0x12]))
        registration.authorizationRead(.denied)
        var app = Self.chores
        app.membershipID = "m1"
        registration.setOn(false, for: app)
        let first = try registered(app, at: registration)
        XCTAssertEqual(first["alerts"] as? Bool, false)
        XCTAssertEqual(first["sleep"] as? Bool, false)
        XCTAssertEqual(first["wakes"] as? Bool, true)
        try await hearPilotLight(app, at: registration)
        await registration.answer("c1").value
        let key = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: false))
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [try grantHash(key, at: registration)])
        let confirmed = try registered(app, at: registration)
        XCTAssertEqual(confirmed["to"] as? NSDictionary, Self.address)
        XCTAssertEqual(confirmed["grant"] as? String, PushRegistration.grant(of: key))
        XCTAssertEqual(confirmed["alerts"] as? Bool, false)
    }

    /// A 401 says the relay holds no binding for this secret: the grants are withheld from
    /// connectors, and the address is claimed again.
    func testA401ClaimsAgain() async throws {
        let registration = try registration()
        try await bind(registration)
        relay.answer = { request in request.method == "PUT" ? (401, "{}") : StubRelay.honest(request) }
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertEqual(registration.binding, PushRegistration.Binding(token: "ab12", seq: 1), "the binding wasn't dropped")
        XCTAssertEqual(relay.requests.last?.path, "/v1/phone/claim")
        XCTAssertEqual(relay.requests.last?.body["to"] as? NSDictionary, Self.address)
        XCTAssertNil(try registered(Self.chores, at: registration)["to"])
    }

    /// An iPhone restored from a backup knows which computers have Pilot Light, with no key or
    /// binding: the first look makes the key and claims the address, with no return to the front.
    func testARestoredPhoneClaimsAtItsFirstLook() async throws {
        let registration = try registration()
        registration.record(PushRegistration.notifiesFile).hosts = [PushKeys.normalized(Self.chores.host)]
        registration.didRegister(Data([0xab, 0x12]))
        await settle(registration)
        XCTAssertEqual(relay.requests.map(\.path), [], "a claim with no grant to hold")
        XCTAssertNotNil(registration.due(Self.chores))
        await settle(registration)
        XCTAssertEqual(relay.requests.map(\.path), ["/v1/phone/claim"])
        XCTAssertNotNil(registration.due(Self.chores), "the claim's challenge hasn't come")
        await settle(registration)
        XCTAssertEqual(relay.requests.count, 1, "a claim at every look")
    }

    /// A rebind while no computer was heard, as in the background, registers each app again: a
    /// connector may have dropped the address when the relay lost the row, with nothing to see
    /// in the registration, which is the same as before.
    func testARebindRegistersAgain() async throws {
        let registration = try registration()
        try await bind(registration)
        let body = try XCTUnwrap(registration.due(Self.chores)?.body)
        registration.answered(.registered(notifies: true), for: Self.chores.host, body: body, misses: nil)
        XCTAssertNil(registration.due(Self.chores), "sent already")
        // The relay lost the row: the next PUT gets a 401, and the claim's challenge is answered.
        relay.answer = { $0.method == "PUT" && $0.body["c"] == nil ? (401, "{}") : StubRelay.honest($0) }
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertNil(registration.binding?.secret)
        await registration.answer("c2").value
        XCTAssertNotNil(registration.binding?.secret, "not bound again")
        XCTAssertEqual(try XCTUnwrap(registration.due(Self.chores)?.body), body, "the same registration")
    }

    /// A new token unbinds the old address with its secret, and claims the new one.
    func testANewTokenUnbindsTheOldAddressAndClaimsTheNew() async throws {
        let registration = try registration()
        try await bind(registration)
        let secret = try XCTUnwrap(registration.binding?.secret), before = relay.requests.count
        registration.didRegister(Data([0xcd, 0x34]))
        await settle(registration)
        let sent = Array(relay.requests.dropFirst(before))
        XCTAssertEqual(sent.map(\.method), ["DELETE", "POST"])
        XCTAssertEqual(sent.first?.body, ["to": Self.address, "secret": secret])
        XCTAssertEqual(sent.last?.body, ["to": ["apns": ["token": "cd34", "sandbox": PushRegistration.sandbox]]])
        XCTAssertEqual(registration.binding, PushRegistration.Binding(token: "cd34"))
        XCTAssertNil(try registered(Self.chores, at: registration)["to"], "the old address's grant still handed out")
    }

    /// The relay answers a well-formed DELETE 204 whatever it held, so any other answer, as a
    /// 403 from the edge in front of it, keeps the old address and its secret, which go again
    /// at each return to the front until the relay takes them.
    func testARetiredAddressIsDeletedOnceItGetsThrough() async throws {
        let registration = try registration()
        try await bind(registration)
        let secret = try XCTUnwrap(registration.binding?.secret)
        relay.answer = { request in request.method == "DELETE" ? (503, "") : StubRelay.honest(request) }
        registration.didRegister(Data([0xcd, 0x34]))
        await settle(registration)
        XCTAssertEqual(registration.binding?.retired, [PushRegistration.Retired(token: "ab12", secret: secret)])
        XCTAssertEqual(relay.requests.last?.path, "/v1/phone/claim", "the new address waited on the old one")

        relay.answer = { request in request.method == "DELETE" ? (429, "") : StubRelay.honest(request) }
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(registration.binding?.retired.count, 1, "dropped at a 429")

        for status in [400, 403, 404] {
            relay.answer = { request in request.method == "DELETE" ? (status, "") : StubRelay.honest(request) }
            registration.cameToFront()
            await settle(registration)
            XCTAssertEqual(registration.binding?.retired.count, 1, "dropped at a \(status)")
        }

        relay.answer = StubRelay.honest
        var before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.dropFirst(before).filter { $0.method == "DELETE" }.map(\.body), [["to": Self.address, "secret": secret]])
        XCTAssertEqual(registration.binding?.retired, [], "kept past a 204")
        before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertFalse(relay.requests.dropFirst(before).contains { $0.method == "DELETE" }, "deleted again")
    }

    /// Ovenlight ending as the Keychain takes a new binding leaves it this install's: its mark is
    /// already in the folder, so the next read keeps it rather than claim afresh, which would
    /// leave the claim's relay row behind.
    func testABindingKeptAsOvenlightEndsAfterItsKeychainWrite() throws {
        let registration = try registration()
        PushRegistration.endsAfterKeychainWrite = true
        registration.binding = PushRegistration.Binding(token: "ab12")
        PushRegistration.endsAfterKeychainWrite = false
        XCTAssertEqual(registration.binding, PushRegistration.Binding(token: "ab12"), "taken for an earlier install's")
    }

    /// The Keychain keeps the binding past a deletion of Ovenlight: a new install, whose
    /// folder is new, starts without it, and claims afresh.
    func testABindingLeftFromAnEarlierInstallGoes() async throws {
        try await bind(try registration("\(#function).earlier"))
        XCTAssertNotEqual(PushKeys.binding(), .missing)
        let reinstalled = try registration()
        XCTAssertNil(reinstalled.binding)
        XCTAssertEqual(PushKeys.binding(), .missing, "the earlier install's secret is still kept")
        let before = relay.requests.count
        reinstalled.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(Self.chores, at: reinstalled)
        XCTAssertEqual(relay.requests.dropFirst(before).map(\.path), ["/v1/phone/claim"])
    }

    /// The binding's secret stays in the app's own Keychain group: the notification extension,
    /// which holds only the keys' group, never needs it.
    func testTheBindingIsKeptInTheAppsOwnKeychainGroup() throws {
        let group = try XCTUnwrap(PushKeys.bindingItem[kSecAttrAccessGroup as String] as? String)
        XCTAssertEqual(group, try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "AppIdentifierPrefix") as? String) + "com.snowyghost.ovenlight")
        XCTAssertNotEqual(group, PushKeys.accessGroup)
    }

    /// The push keys and the relay binding open only on this iPhone, after its first unlock: no
    /// backup or transfer brings them to another phone.
    func testPushKeysStayOnThisDevice() throws {
        PushKeys.deleteAll()
        defer {
            PushKeys.deleteAll()
            PushKeys.setBinding(nil)
        }
        let host = "chores.example.ts.net"
        XCTAssertNotNil(PushKeys.key(for: host, owner: true, create: true))
        XCTAssertTrue(PushKeys.setBinding(Data([0xab])))
        var key: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: PushKeys.service,
                                  kSecAttrAccount as String: PushKeys.account(host)]
        if let group = PushKeys.accessGroup { key[kSecAttrAccessGroup as String] = group }
        for (name, item) in [("the push key", key), ("the binding", PushKeys.bindingItem)] {
            var lookup = item
            lookup[kSecReturnAttributes as String] = true
            var found: CFTypeRef?
            XCTAssertEqual(SecItemCopyMatching(lookup as CFDictionary, &found), errSecSuccess, name)
            XCTAssertEqual((found as? [String: Any])?[kSecAttrAccessible as String] as? String,
                           kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String, name)
        }
    }

    /// Defaults that read empty, as at a launch prewarmed before the first unlock, are no
    /// sign of a new install: the binding stays, and goes untrusted, and no step reaches the
    /// relay, which would otherwise take a set with no app in it.
    func testABindingReadWithoutItsDefaultsIsKeptAndPutsNothing() async throws {
        // A purchase made the self key, a grant even with no computer read.
        _ = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true)
        let installed = try registration("\(#function).installed")
        try await bind(installed)
        let held = try XCTUnwrap(installed.binding)
        let prewarmed = try registration(folder: FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(#function).installed", isDirectory: true))
        XCTAssertNil(prewarmed.binding, "trusted")
        XCTAssertNotEqual(PushKeys.binding(), .missing, "taken for an earlier install's")
        let before = relay.requests.count
        prewarmed.didRegister(Data([0xab, 0x12]))
        // What a prewarmed launch can reach: it comes to the front only past the first unlock.
        prewarmed.registerAgain()
        await settle(prewarmed)
        await prewarmed.answer("c9").value
        XCTAssertEqual(relay.requests.count, before, "a relay step with defaults unread")
        XCTAssertEqual(installed.binding, held)
    }

    /// A binding gone from the Keychain while defaults say there is one (a move to a new
    /// iPhone carries defaults, never the item) is none: the claim goes afresh, and the
    /// relay's answer replaces the row.
    func testABindingLostFromItsStoreClaimsAgain() async throws {
        let registration = try registration()
        try await bind(registration)
        PushKeys.setBinding(nil)
        let before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.dropFirst(before).map(\.path), ["/v1/phone/claim"])
        await registration.answer("c2").value
        XCTAssertNotNil(registration.binding?.secret, "not bound again")
    }

    /// A PUT the relay refused (as 429 or 400) isn't sent again at each look: the same set
    /// waits for the next return to the front.
    func testARefusedPutWaitsForTheFront() async throws {
        let registration = try registration()
        try await bind(registration)
        relay.answer = { request in request.method == "PUT" ? (429, "") : StubRelay.honest(request) }
        try await hearPilotLight(Self.guide, at: registration)
        var before = puts.count
        for _ in 0..<3 {
            _ = registration.due(Self.guide)
            await settle(registration)
        }
        XCTAssertEqual(puts.count, before, "a refused set sent again at a look")
        relay.answer = StubRelay.honest
        before = puts.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(puts.count, before + 1)
        XCTAssertNotNil(try registered(Self.guide, at: registration)["to"])
    }

    /// A 409 with no seq, or one the relay wouldn't take, is refused as a 429 is: one PUT, and
    /// none again for the same set at a look.
    func testAConflictWithNoSeqIsntPutAgainAtALook() async throws {
        let registration = try registration()
        try await bind(registration)
        relay.answer = { request in request.method == "PUT" ? (409, "") : StubRelay.honest(request) }
        let before = puts.count
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertEqual(puts.count, before + 1, "one PUT")
        for _ in 0..<3 {
            _ = registration.due(Self.guide)
            await settle(registration)
        }
        XCTAssertEqual(puts.count, before + 1, "none again at a look")
    }

    /// The relay holds at most 64 grants for an address: a set past that keeps the self key's,
    /// which the test after a purchase needs, and the hosts that sort first.
    func testTheSelfKeysGrantStaysInAFullSet() async throws {
        let registration = try registration()
        let own = try XCTUnwrap(PushKeys.key(for: PushKeys.selfHost, owner: false, create: true))
        try await bind(registration)
        let hosts = (0..<64).map { String(format: "app%03d.example.ts.net", $0) }
        for host in hosts {
            _ = PushKeys.key(for: host, owner: true, create: true)
            registration.answered(.registered(notifies: true), for: host, body: Data(), misses: nil)
        }
        await settle(registration)
        let sent = try XCTUnwrap(puts.last?.body["grants"] as? [String])
        XCTAssertEqual(sent.count, 64)
        XCTAssertEqual(sent.first, try grantHash(own, at: registration))
        let kept = Array((hosts + [Self.chores.host]).sorted().prefix(63))
        XCTAssertEqual(Array(sent.dropFirst()), try kept.map { try grantHash($0, at: registration) })
        XCTAssertEqual(registration.binding?.grants, sent)
    }

    /// A phone whose last app with Pilot Light went, and that has no self key, holds no row
    /// at the relay: its address is unbound, until the DELETE gets through, rather than kept
    /// alive with an empty set.
    func testAPhoneWithNoGrantsLeftDeletesItsRow() async throws {
        let registration = try registration()
        try await bind(registration)
        let secret = try XCTUnwrap(registration.binding?.secret)
        relay.answer = { request in request.method == "DELETE" ? (503, "") : StubRelay.honest(request) }
        var before = relay.requests.count
        registration.forget(Self.chores)
        await settle(registration)
        XCTAssertEqual(relay.requests.dropFirst(before).map(\.method), ["DELETE"], "an empty set put")
        XCTAssertEqual(registration.binding?.retired, [PushRegistration.Retired(token: "ab12", secret: secret)])
        XCTAssertNil(registration.binding?.secret)

        relay.answer = StubRelay.honest
        before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.dropFirst(before).map(\.body), [["to": Self.address, "secret": secret]])
        XCTAssertNil(registration.binding)
        XCTAssertEqual(PushKeys.binding(), .missing)
    }

    /// A Keychain read that fails now, as at a background launch the Keychain turns away, is
    /// no sign the binding is gone: nothing reaches the relay and nothing is written, and the
    /// binding is as it was once the read works again.
    func testABindingThatWontReadNowIsKeptAndClaimsNothing() async throws {
        let registration = try registration()
        try await bind(registration)
        let held = try XCTUnwrap(registration.binding), stored = PushKeys.binding()
        PushKeys.bindingUnreadable = true
        defer { PushKeys.bindingUnreadable = false }
        let before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertNil(registration.due(Self.guide))
        _ = PushKeys.key(for: Self.guide.host, owner: !Self.guide.isShared, create: true)
        registration.answered(.registered(notifies: true), for: Self.guide.host, body: Data(), misses: nil)
        await settle(registration)
        await registration.answer("c9").value
        XCTAssertEqual(relay.requests.count, before, "a relay step with the binding unread")
        XCTAssertEqual(UserDefaults(suiteName: #function)?.bool(forKey: PushRegistration.bindingKey), true, "its mark cleared")
        PushKeys.bindingUnreadable = false
        XCTAssertEqual(PushKeys.binding(), stored, "the item was written")
        XCTAssertEqual(registration.binding, held)
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [try grantHash(Self.chores.host, at: registration), try grantHash(Self.guide.host, at: registration)],
                       "not caught up once the read works")
    }

    /// A defaults write that was lost leaves the binding's mark there unset, with the item and
    /// the folder's mark both in place. Back in front, past the first unlock, defaults read
    /// what they hold, so the binding is trusted again rather than held for good.
    func testABindingWhoseDefaultsWereLostIsTrustedAgainInFront() async throws {
        let registration = try registration()
        try await bind(registration)
        let held = try XCTUnwrap(registration.binding)
        try XCTUnwrap(UserDefaults(suiteName: #function)).removeObject(forKey: PushRegistration.bindingKey)
        XCTAssertNil(registration.binding, "trusted with its mark lost")
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(registration.binding, held)
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [try grantHash(Self.chores.host, at: registration), try grantHash(Self.guide.host, at: registration)])
    }

    /// A registration sent while the binding can't be read would go without its address and
    /// clear the one the connector holds, so none goes. One read before the token comes back,
    /// at a launch, still carries the address the binding holds.
    func testAnUnreadableBindingSendsNoRegistration() async throws {
        let registration = try registration()
        try await bind(registration)
        XCTAssertNotNil(try registered(Self.chores, at: registration)["to"])
        PushKeys.bindingUnreadable = true
        defer { PushKeys.bindingUnreadable = false }
        XCTAssertNil(registration.due(Self.chores), "sent without its address")
        PushKeys.bindingUnreadable = false
        let launched = PushRegistration(defaults: try XCTUnwrap(UserDefaults(suiteName: #function)),
                                        directory: FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(#function)", isDirectory: true))
        launched.relaySession = { StubProtocol.session() }
        XCTAssertNil(launched.token)
        XCTAssertNotNil(try registered(Self.chores, at: launched)["to"], "the address dropped before the token came")
    }

    /// The test after a purchase waits for the binding, so it goes once a claim binds, as
    /// Android's does at its address.
    func testTheTestGoesOnceTheClaimBinds() async throws {
        let registration = try registration()
        var bound = 0
        registration.onBound = { bound += 1 }
        registration.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(Self.chores, at: registration)
        XCTAssertEqual(bound, 0, "before the relay took the answer")
        await registration.answer("c1").value
        XCTAssertEqual(bound, 1)
        try await hearPilotLight(Self.guide, at: registration)
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(bound, 1, "again at a PUT of a bound address")
    }

    /// A fresh invite to an app already listed makes its key anew: with that app the only
    /// grant, the relay's set still goes from the old grant to the new one in one PUT, never
    /// through an empty set that would unbind the address and claim it again.
    func testARenewedKeyIsPutWithoutClaimingAgain() async throws {
        let registration = try registration()
        var app = Self.chores
        app.membershipID = "m1"
        registration.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(app, at: registration)
        await registration.answer("c1").value
        let old = try grantHash(app.host, at: registration), before = relay.requests.count
        await registration.renewKey(of: app) { $0() }
        registration.cameToFront()
        await settle(registration)
        let sent = Array(relay.requests.dropFirst(before))
        XCTAssertEqual(sent.map(\.method), ["PUT"])
        let renewed = try grantHash(app.host, at: registration)
        XCTAssertNotEqual(renewed, old, "the key wasn't made anew")
        XCTAssertEqual(sent.first?.body["grants"] as? [String], [renewed])
        XCTAssertNotNil(registration.binding?.secret)
        XCTAssertNotNil(try registered(app, at: registration)["to"])
    }

    /// A Keychain read of the keys that fails while the binding reads, as for something other
    /// than the lock, is no word of which keys are left: the address isn't retired as though
    /// none were, and nothing goes to the relay until the keys read.
    func testAKeychainReadThatFailsSendsNothing() async throws {
        let registration = try registration()
        try await bind(registration)
        let held = try XCTUnwrap(registration.binding)
        PushKeys.readsFail = true
        defer { PushKeys.readsFail = false }
        let before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.count, before, "a relay step with the keys unread")
        XCTAssertEqual(registration.binding, held)
    }

    /// The test after a purchase is sealed to the self key, whose grant the relay must hold
    /// before /v1/test sends it. It leads the set, which the relay caps.
    func testTheSelfKeysGrantIsPutBeforeTheTest() async throws {
        let registration = try registration()
        try await bind(registration)
        let key = try XCTUnwrap(PushKeys.key(for: PushKeys.selfHost, owner: false, create: true))
        relay.answer = { _ in (503, "") }
        let refused = await registration.confirmed(key)
        XCTAssertNil(refused, "the relay didn't take the grant")
        relay.answer = StubRelay.honest
        let confirmed = await registration.confirmed(key)
        XCTAssertEqual(confirmed?.token, "ab12")
        XCTAssertEqual(confirmed?.grant, PushRegistration.grant(of: key))
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [try grantHash(key, at: registration), try grantHash(Self.chores.host, at: registration)])
    }

    /// A fresh invite to an app already listed replaces its key (`PushRegistration.renewKey`),
    /// with its host still known to have Pilot Light: the new key's grant goes to the relay.
    func testANewKeyUnderAKnownHostIsPut() async throws {
        let registration = try registration()
        try await bind(registration)
        PushKeys.delete(host: Self.chores.host)
        XCTAssertNil(try registered(Self.chores, at: registration)["to"])
        await settle(registration)
        let key = try XCTUnwrap(PushKeys.key(for: Self.chores.host, owner: true, create: false))
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [try grantHash(key, at: registration)])
        XCTAssertEqual(try registered(Self.chores, at: registration)["grant"] as? String, PushRegistration.grant(of: key))
    }

    /// The relay sends one challenge in each 10-minute window, and takes it in the next one
    /// too: one whose answer didn't get through is kept, and answered again at the next look,
    /// with no new claim.
    func testAChallengeThatDidntGetThroughIsAnsweredAgain() async throws {
        let registration = try registration()
        registration.didRegister(Data([0xab, 0x12]))
        try await hearPilotLight(Self.chores, at: registration)
        relay.answer = { request in request.method == "PUT" ? (503, "") : StubRelay.honest(request) }
        await registration.answer("c1").value
        XCTAssertEqual(registration.binding?.challenge, "c1")
        let before = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        let again = Array(relay.requests.dropFirst(before))
        XCTAssertEqual(again.map(\.method), ["PUT"], "claimed again")
        XCTAssertEqual(again.first?.body["c"] as? String, "c1")

        relay.answer = StubRelay.honest
        try await hearPilotLight(Self.guide, at: registration)
        XCTAssertNotNil(registration.binding?.secret, "the kept challenge wasn't answered")
        XCTAssertEqual(puts.last?.body["c"] as? String, "c1")
        XCTAssertNil(registration.binding?.challenge)

        // Past both windows the relay won't take it, so the claim goes again.
        registration.binding = PushRegistration.Binding(token: "ab12", challenge: "c2", challenged: .now - 21 * 60)
        let stale = relay.requests.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.dropFirst(stale).map(\.path), ["/v1/phone/claim"])
    }

    /// The relay drops a row with no PUT in 400 days: a set it confirmed over 300 days ago
    /// goes again at the next return to the front, unchanged.
    func testAPutOlderThan300DaysGoesAgain() async throws {
        let registration = try registration()
        try await bind(registration)
        let day: TimeInterval = 24 * 3600
        var held = try XCTUnwrap(registration.binding)
        XCTAssertEqual(held.confirmed.map { abs($0.timeIntervalSinceNow) < 60 }, true, "the answer's 200 wasn't timed")
        held.confirmed = .now - 299 * day
        registration.binding = held
        var before = puts.count
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(puts.count, before, "put again before its time")

        held.confirmed = .now - 301 * day
        registration.binding = held
        before = puts.count
        registration.cameToFront()
        await settle(registration)
        let sent = Array(puts.dropFirst(before))
        XCTAssertEqual(sent.map { $0.body["grants"] as? [String] }, [held.grants])
        XCTAssertEqual(sent.first?.body["seq"] as? Int, held.seq + 1)
        XCTAssertEqual(registration.binding?.confirmed.map { abs($0.timeIntervalSinceNow) < 60 }, true)
    }

    /// A phone with no Pilot Light computer and no purchase never sends the relay its address:
    /// it claims only once there's a grant to hold.
    func testAPhoneWithNoPilotLightComputerNeverClaims() async throws {
        let registration = try registration()
        registration.didRegister(Data([0xab, 0x12]))
        let body = try XCTUnwrap(registration.due(Self.chores)?.body)
        registration.answered(.registered(notifies: false), for: Self.chores.host, body: body, misses: nil)
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.map(\.path), [], "the address went to the relay")
        XCTAssertNil(registration.binding)

        // A purchase makes the self key.
        _ = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true)
        registration.cameToFront()
        await settle(registration)
        XCTAssertEqual(relay.requests.map(\.path), ["/v1/phone/claim"])
    }
}

/// The StoreKit configuration Xcode buys from (the scheme's Run): the products the app
/// asks for, at the prices and with the trial the money plan recommends.
final class PilotLightProductsTests: XCTestCase {
    func testTheStoreKitFileOffersWhatTheAppAsksFor() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("PilotLight.storekit")
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        let groups = try XCTUnwrap(json["subscriptionGroups"] as? [[String: Any]])
        XCTAssertEqual(groups.count, 1, "monthly and yearly in one group, so one replaces the other")
        let subscriptions = try XCTUnwrap(groups.first?["subscriptions"] as? [[String: Any]])
        XCTAssertEqual(Set(subscriptions.compactMap { $0["productID"] as? String }), Set(PilotLightStore.productIDs))
        let byID = Dictionary(uniqueKeysWithValues: subscriptions.map { ($0["productID"] as? String ?? "", $0) })
        let yearly = byID[PilotLightStore.yearly], monthly = byID[PilotLightStore.monthly]
        XCTAssertEqual(yearly?["displayPrice"] as? String, "39.99")
        XCTAssertEqual(yearly?["recurringSubscriptionPeriod"] as? String, "P1Y")
        XCTAssertEqual(monthly?["displayPrice"] as? String, "4.99")
        XCTAssertEqual(monthly?["recurringSubscriptionPeriod"] as? String, "P1M")
        // The levels App Store Connect has: yearly at the top, so a switch to it is an upgrade.
        XCTAssertEqual(yearly?["groupNumber"] as? Int, 1)
        XCTAssertEqual(monthly?["groupNumber"] as? Int, 2)
        for subscription in subscriptions {
            XCTAssertEqual(subscription["familyShareable"] as? Bool, false, "off at launch, as the rollout plans")
            let trial = try XCTUnwrap(subscription["introductoryOffer"] as? [String: Any])
            XCTAssertEqual(trial["paymentMode"] as? String, "free")
            XCTAssertEqual(trial["subscriptionPeriod"] as? String, "P1M")
        }
    }
}

/// The privacy manifest says what App Store Connect's App Privacy answers say: the device ID
/// and diagnostics TailscaleKit sends Tailscale, and the purchase Pilot Light's relay checks,
/// each linked to the person, for App Functionality, and none for tracking. Diagnostics also
/// serve Analytics, for the counts we read from Cloudflare's record of the relay's requests.
final class PrivacyManifestTests: XCTestCase {
    func testThePrivacyManifestDeclaresWhatLeavesThePhone() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("Ovenlight/Resources/PrivacyInfo.xcprivacy")
        let manifest = try XCTUnwrap(PropertyListSerialization.propertyList(from: Data(contentsOf: file), format: nil) as? [String: Any])
        XCTAssertEqual(manifest["NSPrivacyTracking"] as? Bool, false)
        let collected = try XCTUnwrap(manifest["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        XCTAssertEqual(Set(collected.compactMap { $0["NSPrivacyCollectedDataType"] as? String }),
                       ["NSPrivacyCollectedDataTypeDeviceID", "NSPrivacyCollectedDataTypeOtherDiagnosticData", "NSPrivacyCollectedDataTypePurchaseHistory"])
        for type in collected {
            XCTAssertEqual(type["NSPrivacyCollectedDataTypeLinked"] as? Bool, true)
            XCTAssertEqual(type["NSPrivacyCollectedDataTypeTracking"] as? Bool, false)
            let purposes = type["NSPrivacyCollectedDataType"] as? String == "NSPrivacyCollectedDataTypeOtherDiagnosticData"
                ? ["NSPrivacyCollectedDataTypePurposeAppFunctionality", "NSPrivacyCollectedDataTypePurposeAnalytics"]
                : ["NSPrivacyCollectedDataTypePurposeAppFunctionality"]
            XCTAssertEqual(type["NSPrivacyCollectedDataTypePurposes"] as? [String], purposes)
        }
    }
}

/// Each key follows the app node it was made for (`NodePins`), read as a ready node polls.
extension PushGrantTests {
    /// A read of a node on `suffix` listing `peers`, each a name and its stable node ID:
    /// loaded unless `backend` or `inPoll` say not.
    private func pinStatus(_ peers: (String, String)..., suffix: String = "example.ts.net", online: Bool = true,
                           backend: String = "Running", inPoll: Bool = true) throws -> TailnetStatus {
        let listed = peers.enumerated().map { i, peer in #""p\#(i)":{"DNSName":"\#(peer.0).\#(suffix).","ID":"\#(peer.1)","Online":\#(online)}"# }
        return try XCTUnwrap(TailnetStatus.decode(Data(#"{"BackendState":"\#(backend)","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"\#(suffix)"},"Self":{"DNSName":"phone.\#(suffix).","Online":\#(inPoll)},"Peer":{\#(listed.joined(separator: ","))}}"#.utf8)))
    }

    /// A clock for the hold, the apps whose copies a renewal or drop wiped, and the pages taps
    /// opened.
    @MainActor private final class PinClock {
        var now = Date(timeIntervalSince1970: 1_760_000_000)
        var wiped: [String] = []
        var opened: [String?] = []
        func wipe(_ app: WebApp, _ rekey: () -> Void) async { wiped.append(app.host); rekey() }
        func pass(_ seconds: TimeInterval) { now += seconds }
    }

    /// The sealed message a tap carries, to `host`'s key now.
    private func sealedTap(_ host: String) throws -> String {
        try XCTUnwrap(sealedApp(host, to: XCTUnwrap(PushKeys.key(for: host, owner: true, create: true)))["s"] as? String)
    }

    @discardableResult
    private func follow(_ registration: PushRegistration, _ status: TailnetStatus, _ apps: [WebApp], _ clock: PinClock) async -> Set<String> {
        await registration.followNodes(status, apps: apps, now: clock.now, wipe: clock.wipe)
    }

    /// Reads `status` every `every` seconds for `seconds`, as a ready node polls, and returns
    /// what the last one trusted.
    @discardableResult
    private func reads(_ registration: PushRegistration, _ status: TailnetStatus, _ apps: [WebApp], _ clock: PinClock,
                       seconds: TimeInterval, every: TimeInterval = 10) async -> Set<String> {
        var trusted = await follow(registration, status, apps, clock)
        for _ in 0..<Int(seconds / every) {
            clock.pass(every)
            trusted = await follow(registration, status, apps, clock)
        }
        return trusted
    }

    private func key(_ host: String, owner: Bool = true) -> Curve25519.KeyAgreement.PrivateKey? {
        PushKeys.key(for: host, owner: owner, create: false)
    }

    /// An app's message for `host`, sealed to `key` as its connector seals it.
    private func sealedApp(_ host: String, to key: Curve25519.KeyAgreement.PrivateKey) throws -> [AnyHashable: Any] {
        let plain = Data(#"{"v":1,"kind":"app","host":"\#(host)","app":"Chores","title":"Bins","body":"Out by 8.","path":"/today","id":"a","at":1760300000}"#.utf8)
        var sender = try HPKE.Sender(recipientKey: key.publicKey, ciphersuite: PushSeal.suite, info: PushSeal.info)
        return ["s": (sender.encapsulatedKey + (try sender.seal(plain))).base64EncodedString()]
    }

    /// An app's host listed under another stable node ID is a node made anew: its key is made
    /// anew once its copies are wiped, the relay's set trades its grant, and no tap opens its
    /// page until the next read.
    func testANewNodeIDRenewsTheKey() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        try await bind(registration)
        let old = try grantHash(chores.host, at: registration)
        let trusted = await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        XCTAssertEqual(trusted, [chores.host])
        let renewing = await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        XCTAssertEqual(renewing, [], "a node made anew")
        await settle(registration)
        let renewed = try grantHash(chores.host, at: registration)
        XCTAssertNotEqual(renewed, old, "the key wasn't made anew")
        XCTAssertEqual(clock.wiped, [chores.host])
        XCTAssertEqual(puts.last?.body["grants"] as? [String], [renewed])
        XCTAssertTrue(registration.hasPilotLight(chores.host), "its copies are still asked for")
        let next = await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        XCTAssertEqual(next, [chores.host], "the next read keeps it")
    }

    /// The same stable node ID, read after read, keeps the key, the copies and the taps.
    func testTheSameNodeIDKeepsEverything() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let made = try XCTUnwrap(PushKeys.key(for: chores.host, owner: true, create: true))
        let trusted = await reads(registration, try pinStatus(("chores", "n1")), [chores], clock, seconds: 7_200)
        XCTAssertEqual(trusted, [chores.host])
        XCTAssertEqual(key(chores.host)?.rawRepresentation, made.rawRepresentation)
        XCTAssertEqual(clock.wiped, [])
    }

    /// A host with a key and no pin is pinned at its first loaded read, with nothing renewed,
    /// and the pin is saved.
    func testAFirstSightPinsWithoutRenewing() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let made = try XCTUnwrap(PushKeys.key(for: chores.host, owner: true, create: true))
        let trusted = await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        XCTAssertEqual(trusted, [chores.host])
        XCTAssertEqual(key(chores.host)?.rawRepresentation, made.rawRepresentation)
        XCTAssertEqual(clock.wiped, [])
        let later = PushRegistration(defaults: try XCTUnwrap(UserDefaults(suiteName: #function)),
                                     directory: FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(#function)", isDirectory: true))
        let renewing = await follow(later, try pinStatus(("chores", "n2")), [chores], clock)
        XCTAssertEqual(renewing, [], "a new process holds the pin")
        XCTAssertEqual(clock.wiped, [chores.host])
    }

    /// An app's node listed offline is still its node: nothing changes, however long.
    func testAnOfflineAppNodeKeepsEverything() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let made = try XCTUnwrap(PushKeys.key(for: chores.host, owner: true, create: true))
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let trusted = await reads(registration, try pinStatus(("chores", "n1"), online: false), [chores], clock, seconds: 3 * 3_600)
        XCTAssertEqual(trusted, [chores.host])
        XCTAssertEqual(key(chores.host)?.rawRepresentation, made.rawRepresentation)
        XCTAssertEqual(clock.wiped, [])
    }

    /// Reads before the netmap loaded list no peers: a node not yet Running, one Running out
    /// of its map poll, and one with no tailnet yet. None starts the hold or drops, however
    /// long they go.
    func testAReadBeforeTheMapLoadedNeverDrops() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        for status in [try pinStatus(backend: "Starting"), try pinStatus(backend: "NoState", inPoll: false), try pinStatus(inPoll: false), try pinStatus(suffix: "")] {
            await reads(registration, status, [chores], clock, seconds: 2 * 3_600)
        }
        XCTAssertNotNil(key(chores.host))
        XCTAssertEqual(clock.wiped, [])
        let trusted = await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        XCTAssertEqual(trusted, [chores.host], "never in the hold")
    }

    /// A tailnet whose one peer was the app's node, deleted: every loaded read lists no peer.
    /// The key stays through the hour's hold, with no tap opening its page, and then goes with
    /// its copies and its mailbox reads.
    func testAOnePeerTailnetDropsAfterTheHold() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        try await bind(registration)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let held = await reads(registration, try pinStatus(), [chores], clock, seconds: 3_590)
        XCTAssertEqual(held, [], "in the hold")
        XCTAssertNotNil(key(chores.host))
        await reads(registration, try pinStatus(), [chores], clock, seconds: 10)
        await settle(registration)
        XCTAssertNil(key(chores.host), "the key outlasted the hold")
        XCTAssertEqual(clock.wiped, [chores.host])
        XCTAssertFalse(registration.hasPilotLight(chores.host), "its copies are still asked for")
        XCTAssertEqual(relay.requests.last?.method, "DELETE", "its grant was the phone's last, so its row goes")
    }

    /// Two short sessions an hour apart, as a phone opened for a minute or two, the first long
    /// after the node was last listed: the hour runs from the first session's first read, and
    /// the second's first loaded read drops the key of a node missing from both.
    func testTwoShortSessionsAnHourApartDrop() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores, gone = try pinStatus()
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        clock.pass(2 * 3_600)
        await reads(registration, gone, [chores], clock, seconds: 170)
        XCTAssertNotNil(key(chores.host), "in the hold")
        clock.pass(3_600 - 170)
        await follow(registration, gone, [chores], clock)
        XCTAssertNil(key(chores.host), "the second session's first read")
        XCTAssertEqual(clock.wiped, [chores.host])
    }

    /// Two hosts dropped at one read, the second's key gone during the first's wipe, as a
    /// `forget` of its app would take it: the second's copies are still wiped before its pin goes.
    func testAHostWhoseKeyWentDuringAnotherDropIsStillWiped() async throws {
        let registration = try registration(), clock = PinClock(), apps = [Self.chores, Self.guide], gone = try pinStatus()
        for app in apps { _ = PushKeys.key(for: app.host, owner: true, create: true) }
        await follow(registration, try pinStatus(("chores", "n1"), ("guide", "n2")), apps, clock)
        await follow(registration, gone, apps, clock)
        clock.pass(3_600)
        var pinned: [String: String] = [:]
        _ = await registration.followNodes(gone, apps: apps, now: clock.now) { app, rekey in
            if pinned.isEmpty, let other = apps.first(where: { $0.host != app.host }) { PushKeys.delete(host: other.host) }
            pinned[app.host] = registration.pinnedNode(of: app.host) ?? "none"
            await clock.wipe(app, rekey)
        }
        XCTAssertEqual(Set(clock.wiped), Set(apps.map(\.host)), "a host whose key went was never wiped")
        XCTAssertEqual(pinned, [Self.chores.host: "n1", Self.guide.host: "n2"], "each wiped before its pin went")
        XCTAssertEqual(apps.compactMap { registration.pinnedNode(of: $0.host) }, [])
    }

    /// Past the hold, a read before the map loaded never drops: only the next loaded read does.
    func testAnUnloadedReadPastTheHoldNeverDrops() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(), [chores], clock)
        clock.pass(3_600)
        for status in [try pinStatus(backend: "Starting"), try pinStatus(inPoll: false)] {
            await follow(registration, status, [chores], clock)
            clock.pass(10)
        }
        XCTAssertNotNil(key(chores.host))
        XCTAssertEqual(clock.wiped, [])
        await follow(registration, try pinStatus(), [chores], clock)
        XCTAssertNil(key(chores.host), "the next loaded read")
    }

    /// An app whose key went comes back with a fresh one, with no word to the person, as a
    /// false drop heals: its node listed again under the pinned ID. The drop takes the pin, the
    /// read that lists the node pins it again, and a tap opens its page from then on. The next
    /// registration, due at once, makes a fresh key and takes it to the connector. Once the
    /// connector answers that its computer has Pilot Light, the relay's set takes the fresh
    /// key's grant and the app's copies are asked for again, sealed to the fresh key. The app's
    /// switch stays as it was.
    func testAFreshKeyComesOnReturn() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        try await bind(registration)
        try await hearPilotLight(Self.guide, at: registration)
        let old = try XCTUnwrap(key(chores.host)), other = try grantHash(Self.guide.host, at: registration)
        func pins() throws -> [String: NodePins.Pin] {
            try JSONDecoder().decode([String: NodePins.Pin].self, from: XCTUnwrap(UnbackedRecord(file: registration.pinsFile).read()))
        }
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(), [chores], clock)
        clock.pass(3_600)
        await follow(registration, try pinStatus(), [chores], clock)
        await settle(registration)
        XCTAssertNil(key(chores.host), "the drop")
        XCTAssertFalse(registration.hasPilotLight(chores.host))
        XCTAssertNil(try pins()[chores.host], "the drop takes its pin")
        let healed = await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        XCTAssertEqual(healed, [chores.host], "a tap opens its page from the read that lists it")
        XCTAssertEqual(try pins()[chores.host], NodePins.Pin(id: "n1"))
        XCTAssertEqual(clock.wiped, [chores.host], "wiped once, by the drop")
        XCTAssertNil(key(chores.host), "no key until its registration")
        try await hearPilotLight(chores, at: registration)
        let fresh = try XCTUnwrap(key(chores.host))
        XCTAssertNotEqual(fresh.rawRepresentation, old.rawRepresentation)
        XCTAssertTrue(registration.hasPilotLight(chores.host), "its copies are asked for again")
        XCTAssertEqual(Set(puts.last?.body["grants"] as? [String] ?? []), [try grantHash(fresh, at: registration), other])
        XCTAssertEqual(registration.off, [], "its switch as it was")
    }

    /// A forgotten app's hold goes with its key: a fresh key at the host days later, as a
    /// guest's re-invite makes, outlasts one miss.
    func testAForgottenAppLeavesNoHoldBehind() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(), [chores], clock)
        registration.forget(chores)
        clock.pass(3 * 24 * 3_600)
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(), [chores], clock)
        XCTAssertNotNil(key(chores.host), "one miss starts a hold of its own")
        XCTAssertEqual(clock.wiped, [])
    }

    /// A key swept with its app gone, as a removal cut short leaves, takes its hold with it, as
    /// `testAForgottenAppLeavesNoHoldBehind`.
    func testASweptAppLeavesNoHoldBehind() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(), [chores], clock)
        registration.sweep(keeping: [], memberships: [])
        clock.pass(3 * 24 * 3_600)
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(), [chores], clock)
        XCTAssertNotNil(key(chores.host), "one miss starts a hold of its own")
    }

    /// A clock set back between two misses starts the hold again from its time, so the drop
    /// comes an hour after it.
    func testAClockSetBackHoldsAnHourFromThen() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(), [chores], clock)
        clock.pass(-24 * 3_600)
        await reads(registration, try pinStatus(), [chores], clock, seconds: 3_590)
        XCTAssertNotNil(key(chores.host), "in the hold")
        clock.pass(10)
        await follow(registration, try pinStatus(), [chores], clock)
        XCTAssertNil(key(chores.host), "an hour after the clock was set back")
    }

    /// A guest's app follows its own network's node, read through its membership: a node made
    /// anew renews the guest's key, still a guest's.
    func testAGuestRenewsThroughItsMembership() async throws {
        let registration = try registration(), clock = PinClock()
        var guide = WebApp(name: "House Guide", startURL: URL(string: "https://guide.other.ts.net/")!)
        guide.membershipID = "m1"
        let old = try XCTUnwrap(PushKeys.key(for: guide.host, owner: false, create: true))
        await follow(registration, try pinStatus(("guide", "n1"), suffix: "other.ts.net"), [guide], clock)
        await reads(registration, try pinStatus(), [guide], clock, seconds: 2 * 3_600)
        XCTAssertNotNil(key(guide.host, owner: false))
        await follow(registration, try pinStatus(("guide", "n2"), suffix: "other.ts.net"), [guide], clock)
        let renewed = try XCTUnwrap(PushKeys.all()?.first { $0.account == PushKeys.account(guide.host) })
        XCTAssertNotEqual(renewed.key.rawRepresentation, old.rawRepresentation)
        XCTAssertFalse(renewed.owner, "still a guest's")
        XCTAssertEqual(clock.wiped, [guide.host])
    }

    /// A tap opens its page at once, with no wait for its node to come up, when its
    /// notification's app node is the host's pin.
    func testAnHonestTapOpensItsPageWithNoWait() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let sealed = try sealedTap(chores.host)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        var opened: [[String?]] = []
        registration.open(host: chores.host, path: "/today", sealed: sealed, node: "n1") { opened.append([$1, $2]) }
        XCTAssertEqual(opened, [["/today", "n1"]], "at once")
    }

    /// A tap opens its page only for the app node its notification was shown for: one shown
    /// for another opens the start page.
    func testATapOpensItsPageOnlyForItsNotificationsNode() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let sealed = try sealedTap(chores.host)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        var opened: [[String?]] = []
        registration.open(host: chores.host, path: "/today", sealed: sealed, node: "n0") { opened.append([$1, $2]) }
        XCTAssertEqual(opened, [[nil, nil]])
    }

    /// A notification that names no app node, as one shown before the host was pinned, opens
    /// its app's start page.
    func testATapWithNoNodeIDOpensTheStartPage() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let sealed = try sealedTap(chores.host)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        var opened: [[String?]] = []
        registration.open(host: chores.host, path: "/today", sealed: sealed, node: nil) { opened.append([$1, $2]) }
        XCTAssertEqual(opened, [[nil, nil]])
        let tap = PushRegistration.tap(of: ["s": sealed], remote: true, keys: try XCTUnwrap(PushKeys.all()))
        XCTAssertEqual(tap, .app(host: chores.host, path: "/today", sealed: sealed, node: nil), "none from a notification that names none")
    }

    /// A notification carries the app node its host was pinned to as its message opened, read
    /// where the extension reads it, and one for a host not pinned carries none.
    func testANotificationCarriesTheNodeOfItsKey() async throws {
        let name = #function, store = try XCTUnwrap(UserDefaults(suiteName: name))
        store.removePersistentDomain(forName: name)
        addTeardownBlock { store.removePersistentDomain(forName: name) }
        let registration = PushRegistration(defaults: store, directory: .throwaway(for: self))
        let clock = PinClock(), chores = Self.chores, guide = "guide.other.ts.net"
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let keys = { try XCTUnwrap(PushKeys.all()) }
        let node = { PushRendering.pinnedNode(of: $0, in: registration.pinsFile) }
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("PushSeen-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
        let seen = PushSeen(file: folder.appendingPathComponent("push-seen.json"))
        for (host, pinned) in [(chores.host, "n1"), (guide, nil)] {
            let delivered = UNMutableNotificationContent()
            delivered.userInfo = ["s": try sealedTap(host)]
            let shown = PushRendering.content(for: delivered, keys: try keys(), seen: seen, now: .now, node: node)
            XCTAssertEqual(shown.userInfo["n"] as? String, pinned, host)
            let tap = PushRegistration.tap(of: shown.userInfo, remote: true, keys: try keys())
            XCTAssertEqual(tap, .app(host: host, path: "/today", sealed: try XCTUnwrap(delivered.userInfo["s"] as? String), node: pinned))
        }
    }

    /// What this iPhone keeps of each app's notifications stays out of preferences, which a
    /// backup carries, and a test build's keys for it go at the launch's sweep.
    func testHostKeyedRecordsStayOutOfBackedUpPreferences() async throws {
        let defaults = UserDefaults.throwaway(for: self), folder = URL.throwaway(for: self)
        let group = try XCTUnwrap(UserDefaults(suiteName: PushRendering.pinsGroup))
        let keys = ["pilotLight.off", "pilotLight.notifies", "pilotLight.registered", "pilotLight.pendingOff", "keepWarm.misses",
                    "ownerComputerListings", "pilotLightOn", "pilotLight.testSent"]
        func left() -> [String] {
            keys.filter { defaults.object(forKey: $0) != nil } + (group.object(forKey: "pilotLight.nodePins") == nil ? [] : ["pilotLight.nodePins"])
        }
        keys.forEach { defaults.set(Data("[]".utf8), forKey: $0) }
        group.set(Data("{}".utf8), forKey: "pilotLight.nodePins")
        let registration = PushRegistration(defaults: defaults, directory: folder), chores = Self.chores
        registration.sweep(keeping: [chores], memberships: [])
        XCTAssertEqual(left(), [], "the sweep")
        await follow(registration, try pinStatus(("chores", "n1")), [chores], PinClock())
        registration.setOn(false, for: chores)
        let body = try XCTUnwrap(registration.due(chores)?.body)
        CopyMisses(directory: folder).note(.none, for: chores.host)
        registration.answered(.registered(notifies: true), for: chores.host, body: body, misses: nil)
        UnbackedRecord(file: folder.appendingPathComponent("owner-listings.json")).ownerComputerListings =
            [OwnerSharing.LastListing(computer: "1111-1111-1111-1111-1111", apps: [.init(slug: "chores", host: chores.host, node: "n1")])]
        XCTAssertNotNil(registration.pinnedNode(of: chores.host))
        registration.forget(chores, now: false)
        XCTAssertEqual(left(), [])
        let saved = try FileManager.default.contentsOfDirectory(atPath: folder.path)
        XCTAssertTrue(Set(saved).isSuperset(of: [PushRegistration.offFile, PushRegistration.notifiesFile, PushRegistration.registeredFile,
                                                 PushRegistration.pendingFile, "owner-listings.json"]), "\(saved)")
        // Pilot Light's coverage and its test keep the purchase's transaction, beside an app's host.
        XCTAssertEqual(Set([PilotLightStore.rememberedFile, PilotLightTest.sentFile].map { $0.file.deletingLastPathComponent() }),
                       [SavedJSON.directory])
    }

    /// A notification delivered under a key that was renewed, or went, opens nothing when
    /// tapped: the tap opens it with the keys of the moment.
    func testDeliveredNotificationsOfAnOldKeyOpenNothing() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let delivered = try sealedApp(chores.host, to: XCTUnwrap(PushKeys.key(for: chores.host, owner: true, create: true)))
        XCTAssertEqual(PushRendering.target(of: delivered, keys: try XCTUnwrap(PushKeys.all()))?.path, "/today")
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        XCTAssertNil(PushRendering.target(of: delivered, keys: try XCTUnwrap(PushKeys.all())), "renewed")
        let again = try sealedApp(chores.host, to: XCTUnwrap(key(chores.host)))
        await reads(registration, try pinStatus(), [chores], clock, seconds: 3_600)
        XCTAssertNil(PushRendering.target(of: again, keys: try XCTUnwrap(PushKeys.all())), "dropped")
    }

    /// An app added by its address follows the same rule on the network's suffix, and one on
    /// another network is never held to this one's peers.
    func testAnAppAddedByAddressFollowsTheSameRule() async throws {
        let registration = try registration(), clock = PinClock()
        let added = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.ts.net/")!)
        let elsewhere = WebApp(name: "Wiki", startURL: URL(string: "https://wiki.elsewhere.ts.net/")!)
        let old = try XCTUnwrap(PushKeys.key(for: added.host, owner: true, create: true))
        _ = PushKeys.key(for: elsewhere.host, owner: true, create: true)
        await follow(registration, try pinStatus(("notes", "n1")), [added, elsewhere], clock)
        await follow(registration, try pinStatus(("notes", "n2")), [added, elsewhere], clock)
        XCTAssertNotEqual(key(added.host)?.rawRepresentation, old.rawRepresentation)
        await reads(registration, try pinStatus(("notes", "n2")), [added, elsewhere], clock, seconds: 2 * 3_600)
        XCTAssertNotNil(key(elsewhere.host), "off the network's suffix")
        XCTAssertEqual(clock.wiped, [added.host])
    }

    /// A tap racing a change of its host's node: one shown for the old node after the change
    /// finished, or tapped while it's under way (the pin not yet the new node's), opens the
    /// app's start page, and the key is made anew once.
    func testATapRacingARenewalOpensItsStartPage() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        registration.open(host: chores.host, path: "/today", sealed: try sealedTap(chores.host), node: "n1") { _, path, _ in clock.opened.append(path) }
        XCTAssertEqual(clock.opened, [nil], "changed before the tap")

        let fresh = try sealedTap(chores.host)
        let again = try pinStatus(("chores", "n3"))
        let poll = Task { await registration.followNodes(again, apps: [chores], now: clock.now) { app, rekey in
            try? await Task.sleep(for: .milliseconds(500))
            await clock.wipe(app, rekey)
        } }
        try await Task.sleep(for: .milliseconds(100))
        registration.open(host: chores.host, path: "/today", sealed: fresh, node: "n2") { _, path, _ in clock.opened.append(path) }
        _ = await poll.value
        XCTAssertEqual(clock.opened, [nil, nil], "changing as it was tapped")
        XCTAssertEqual(clock.wiped, [chores.host, chores.host], "made anew once each time")
    }

    /// Two apps whose nodes are made anew in one read, while a tap's guard reads the node
    /// during the first one's wipe: each host is renewed once, and the tap opens its app's
    /// start page.
    func testTwoRenewalsRacingATapRenewEachHostOnce() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.ts.net/")!, discovered: true)
        let apps = [chores, notes]
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        let sealed = try sealedTap(notes.host)
        await follow(registration, try pinStatus(("chores", "n1"), ("notes", "m1")), apps, clock)
        let renewed = try pinStatus(("chores", "n2"), ("notes", "m2"))
        let poll = Task { await registration.followNodes(renewed, apps: apps, now: clock.now) { app, rekey in
            if clock.wiped.isEmpty { try? await Task.sleep(for: .milliseconds(500)) }
            await clock.wipe(app, rekey)
        } }
        try await Task.sleep(for: .milliseconds(100))
        await follow(registration, renewed, apps, clock)
        registration.open(host: notes.host, path: "/today", sealed: sealed, node: "m1") { _, path, _ in clock.opened.append(path) }
        _ = await poll.value
        XCTAssertEqual(clock.opened, [nil], "renewing as the guard read")
        XCTAssertEqual(clock.wiped.sorted(), [chores.host, notes.host], "each host renewed once")
    }

    /// A tapped page waiting to open, for the unlock or behind a sheet, opens at its app's
    /// start page once its key is renewed or goes: it was trusted under the key that's gone.
    func testATappedPageWaitingToOpenGoesWithItsKey() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        var locked = true, pages: [String] = []
        let router = Router(isLocked: { locked }, apps: { [chores] }, openPage: { pages.append($1.absoluteString); XCTAssertEqual($2, "n1") })
        registration.router = router
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        router.openNotification(host: chores.host, path: "/today", node: "n1")
        locked = false
        router.appsChanged([chores])
        XCTAssertEqual(pages, ["https://chores.example.ts.net/today"], "kept, it opens at its page")
        locked = true
        router.openNotification(host: chores.host, path: "/today", node: "n1")
        await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        locked = false
        router.appsChanged([chores])
        XCTAssertEqual(router.openApp?.id, chores.id)
        XCTAssertEqual(pages.count, 1, "renewed, at its start page after the unlock")
        let sheet = UUID()
        router.hold(sheet, true)
        router.openNotification(host: chores.host, path: "/today", node: "n1")
        await reads(registration, try pinStatus(), [chores], clock, seconds: 2 * 3_600)
        router.hold(sheet, false)
        XCTAssertEqual(pages.count, 1, "dropped, at its start page once the sheet closes")
        XCTAssertEqual(clock.wiped, [chores.host, chores.host])
    }

    /// A renewal cut short, as when iOS ends Ovenlight during its wipe, leaves the old pin
    /// saved, so the next read, in a new process, renews again.
    func testARenewalCutShortComesAgain() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        _ = PushKeys.key(for: chores.host, owner: true, create: true)
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let renewed = try pinStatus(("chores", "n2"))
        let cut = Task { await registration.followNodes(renewed, apps: [chores], now: clock.now) { _, _ in try? await Task.sleep(for: .seconds(30)) } }
        try await Task.sleep(for: .milliseconds(100))
        let later = PushRegistration(defaults: try XCTUnwrap(UserDefaults(suiteName: #function)),
                                     directory: FileManager.default.temporaryDirectory.appendingPathComponent("grants-\(#function)", isDirectory: true))
        await follow(later, renewed, [chores], clock)
        XCTAssertEqual(clock.wiped, [chores.host], "the next read renews")
        cut.cancel()
        _ = await cut.value
    }

    /// A host with no key yet is pinned all the same, so the key it makes later holds to the
    /// node listed before it: a node made anew in between renews it.
    func testAHostIsPinnedBeforeItHasAKey() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let made = try XCTUnwrap(PushKeys.key(for: chores.host, owner: true, create: true))
        await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        XCTAssertNotEqual(key(chores.host)?.rawRepresentation, made.rawRepresentation)
        XCTAssertEqual(clock.wiped, [chores.host])
    }

    /// A host with no key whose node is made anew loses what the phone kept from the old
    /// node, makes no key, and is pinned to the new node, never dropped.
    func testAnUnkeyedHostsNewNodeClosesPagesAndWipesButNeverDrops() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let changing = await follow(registration, try pinStatus(("chores", "n2")), [chores], clock)
        XCTAssertEqual(changing, [])
        XCTAssertEqual(clock.wiped, [chores.host])
        XCTAssertNil(key(chores.host), "no key made")
        XCTAssertEqual(registration.pinnedNode(of: chores.host), "n2")
        await reads(registration, try pinStatus(), [chores], clock, seconds: 2 * 3_600)
        XCTAssertEqual(registration.pinnedNode(of: chores.host), "n2", "never dropped")
        XCTAssertEqual(clock.wiped, [chores.host])
    }

    /// No page loads from a host's new node while what the phone kept from the old one is
    /// still being wiped: from the read on, the host's turn waiting behind another's or not.
    func testAChangeOfNodeHoldsLoadsUntilItsWipeEnds() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.ts.net/")!, discovered: true)
        let apps = [chores, notes]
        await follow(registration, try pinStatus(("chores", "n1"), ("notes", "m1")), apps, clock)
        var released = false
        let change = Task { await registration.followNodes(try! pinStatus(("chores", "n2"), ("notes", "m2")), apps: apps, now: clock.now) { app, rekey in
            while !released { try? await Task.sleep(for: .milliseconds(20)) }
            await clock.wipe(app, rekey)
        } }
        try await Task.sleep(for: .milliseconds(100))
        var loaded: [String: Bool] = [:]
        let loads = apps.map { app in Task { await registration.afterNodeChange(of: app.host); loaded[app.host] = clock.wiped.contains(app.host) } }
        try await Task.sleep(for: .milliseconds(100))
        XCTAssertEqual(loaded, [:], "both held")
        released = true
        for load in loads { await load.value }
        XCTAssertEqual(loaded, [chores.host: true, notes.host: true], "each after its own wipe")
        _ = await change.value
    }

    /// Hosts changing node at one read have their pages closed at the read, every one before
    /// the first wipe: none stays on screen from its old node while it waits its turn.
    func testHostsChangingAtOneReadCloseTheirPagesAtTheRead() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let notes = WebApp(name: "Notes", startURL: URL(string: "https://notes.example.ts.net/")!, discovered: true)
        let apps = [chores, notes]
        await follow(registration, try pinStatus(("chores", "n1"), ("notes", "m1")), apps, clock)
        var closed: Set<String> = [], closedAtFirstWipe: Set<String>?
        _ = await registration.followNodes(try pinStatus(("chores", "n2"), ("notes", "m2")), apps: apps, now: clock.now, wipe: { app, rekey in
            if closedAtFirstWipe == nil { closedAtFirstWipe = closed }
            await clock.wipe(app, rekey)
        }, close: { closed.formUnion($0) })
        XCTAssertEqual(closedAtFirstWipe, [chores.host, notes.host])
        XCTAssertEqual(Set(clock.wiped), [chores.host, notes.host])
    }

    /// A host listed with no stable node ID says nothing of which node it is: no renewal, no
    /// hold and no drop, however long.
    func testANodeWithNoIDChangesNothing() async throws {
        let registration = try registration(), clock = PinClock(), chores = Self.chores
        let made = try XCTUnwrap(PushKeys.key(for: chores.host, owner: true, create: true))
        await follow(registration, try pinStatus(("chores", "n1")), [chores], clock)
        let trusted = await reads(registration, try pinStatus(("chores", "")), [chores], clock, seconds: 2 * 3_600)
        XCTAssertEqual(trusted, [chores.host], "never in the hold")
        XCTAssertEqual(key(chores.host)?.rawRepresentation, made.rawRepresentation)
        XCTAssertEqual(clock.wiped, [])
    }

    /// A read of an app's node reaches the pins, through the status handler NodeManager gives
    /// each node: the host of each app the node serves is pinned, in a file in the app group
    /// kept out of backups, which the extension can read once the phone is first unlocked.
    func testAPollReachesTheNodePins() async throws {
        let nodes = NodeManager.shared, chores = Self.chores
        let standard = UserDefaults.standard, pins = UnbackedRecord(file: PushRendering.pinsFile), suffixKey = MembershipNode.ownerSuffixKey
        let (apps, saved, suffix) = (nodes.appsForCopies, pins.read(), standard.string(forKey: suffixKey))
        defer {
            nodes.appsForCopies = apps
            pins.write(saved)
            standard.set(suffix, forKey: suffixKey)
        }
        nodes.appsForCopies = { [chores] }
        pins.write(nil)
        standard.set("example.ts.net", forKey: suffixKey)
        let node = try XCTUnwrap(nodes.node(for: chores))
        XCTAssertTrue(node === nodes.owner)
        await node.onStatus(try pinStatus(("chores", "n1")))
        XCTAssertEqual(PushRendering.pinnedNode(of: chores.host, in: PushRendering.pinsFile), "n1", "in the app group, where the extension reads it")
        let group = try XCTUnwrap(FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: PushRendering.pinsGroup))
        XCTAssertEqual(PushRendering.pinsFile.deletingLastPathComponent().deletingLastPathComponent().standardizedFileURL, group.standardizedFileURL)
        let folder = try PushRendering.pinsFile.deletingLastPathComponent().resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(folder.isExcludedFromBackup, true)
        XCTAssertTrue(UnbackedRecord.writeOptions.contains(.completeFileProtectionUntilFirstUserAuthentication))
    }
}
