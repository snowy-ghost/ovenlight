import CryptoKit
import GameplayKit
import Network
import os
import StoreKitTest
import protocol SwiftUI.View
import struct SwiftUI.Form
import struct SwiftUI.NavigationStack
import struct SwiftUI.ObservedObject
import struct SwiftUI.State
import class SwiftUI.UIHostingController
import UserNotifications
import XCTest
@testable import Ovenlight

/// The connector's mailbox vectors (connector/testdata/mailbox/vectors.json, which its own
/// tests seal and open too), so a change on either side that breaks the other fails here.
struct MailboxVectors: Decodable {
    struct Device: Decodable {
        var privateKey: String
        var publicKey: String
        var slot: String
    }

    struct Manifest: Decodable {
        var kind: String
        var plain: String
        var sealed: String
    }

    struct Body: Decodable {
        var plain: String
        var sha256: String
        var key: String
        var sealed: String
    }

    struct Starter: Decodable {
        var authKey: String
        var keyHash: String
        var host: String
        var signingKey: String
        var name: String
        var key: String
        var plain: String
        var object: String
        var forged: String
        var invite: String
        var authKey2: String
        var invite2: String
        var key2: String
        /// The starter sealed again under invite2's key, still naming `invite`.
        var resealed: String
    }

    /// The copy and the starter as the connector pads them past a KiB, the starter's `sealed`
    /// sealed as its `object` is.
    struct Padded: Decodable {
        var copy: Manifest
        var starter: Manifest
    }

    var device: Device
    var manifests: [Manifest]
    var body: Body
    var starter: Starter
    var padded: Padded

    static func load() throws -> MailboxVectors {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/mailbox/vectors.json")
        return try JSONDecoder().decode(MailboxVectors.self, from: Data(contentsOf: file))
    }

    func key() throws -> Curve25519.KeyAgreement.PrivateKey {
        try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: XCTUnwrap(Data(base64Encoded: device.privateKey)))
    }

    func sealed(_ kind: String) throws -> Data {
        try XCTUnwrap(Data(base64Encoded: XCTUnwrap(manifests.first { $0.kind == kind }).sealed))
    }

    /// The ID of the person the copy was built for.
    func person() throws -> String {
        let plain = try JSONSerialization.jsonObject(with: Data(XCTUnwrap(manifests.first { $0.kind == "copy" }).plain.utf8))
        return try XCTUnwrap(((plain as? [String: Any])?["whoami"] as? [String: Any])?["userId"] as? String)
    }
}

private let host = "chores.tailabc123.ts.net"
private let relay = URL(string: "https://relay.test/")!

final class MailboxSealTests: XCTestCase {
    func testOpensWhatTheConnectorSealed() throws {
        let vectors = try MailboxVectors.load()
        let key = try vectors.key()
        XCTAssertEqual(PushKeys.publicKey(of: key), vectors.device.publicKey)
        XCTAssertEqual(MailboxSeal.slot(for: key.publicKey), vectors.device.slot)
        for manifest in vectors.manifests {
            let plain = try MailboxSeal.openManifest(XCTUnwrap(Data(base64Encoded: manifest.sealed)), with: key)
            XCTAssertEqual(String(decoding: plain, as: UTF8.self), manifest.plain)
            XCTAssertEqual(MailboxManifest.decode(plain)?.kind, manifest.kind)
        }
        let body = try MailboxSeal.openBody(XCTUnwrap(Data(base64Encoded: vectors.body.sealed)), key: vectors.body.key)
        XCTAssertEqual(String(decoding: body, as: UTF8.self), vectors.body.plain)
        XCTAssertEqual(SHA256.hash(data: body).map { String(format: "%02x", $0) }.joined(), vectors.body.sha256)
        XCTAssertThrowsError(try MailboxSeal.openManifest(XCTUnwrap(Data(base64Encoded: vectors.body.sealed)), with: key), "a body is no manifest")
        XCTAssertThrowsError(try MailboxSeal.openManifest(vectors.sealed("copy"), with: Curve25519.KeyAgreement.PrivateKey()), "another device's key")
    }

    /// The starter's name and key come from the link's auth key, and only the connector's
    /// signing key, as the link gives it, opens a starter: anyone with the link could seal one.
    func testAStarterOpensOnlyWithTheConnectorsSignature() throws {
        let starter = try MailboxVectors.load().starter
        XCTAssertEqual(SHA256.hash(data: Data(starter.authKey.utf8)).map { String(format: "%02x", $0) }.joined(), starter.keyHash)
        let derived = MailboxSeal.Starter(authKey: starter.authKey, host: starter.host.uppercased())
        XCTAssertEqual(derived.name, starter.name)
        XCTAssertEqual(derived.key.withUnsafeBytes { Data($0) }.base64EncodedString(), starter.key)
        let plain = try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: starter.object)), starter: derived, signedBy: starter.signingKey)
        XCTAssertEqual(String(decoding: plain, as: UTF8.self), starter.plain)
        XCTAssertEqual(MailboxManifest.decode(plain)?.expires, AdminAPI.parseDate("2026-10-30T19:30:00Z"))
        XCTAssertEqual(MailboxManifest.decode(plain)?.invite, starter.invite)
        XCTAssertThrowsError(try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: starter.forged)), starter: derived,
                                                         signedBy: starter.signingKey), "a forged starter")
        let other = MailboxSeal.name(Curve25519.Signing.PrivateKey().publicKey.rawRepresentation)
        XCTAssertThrowsError(try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: starter.object)), starter: derived, signedBy: other),
                             "another connector's key")
    }

    /// The connector pads a copy or a starter that would seal to a KiB or less past it, so the
    /// relay never lets one into the room it keeps for revocations: each opens and reads as the
    /// unpadded one, the starter's signature over its pad included.
    func testAPaddedCopyAndStarterReadAsUnpadded() throws {
        let vectors = try MailboxVectors.load()
        func read(_ plain: Data) throws -> String { try String(describing: XCTUnwrap(MailboxManifest.decode(plain))) }
        let copy = try MailboxSeal.openManifest(XCTUnwrap(Data(base64Encoded: vectors.padded.copy.sealed)), with: vectors.key())
        XCTAssertEqual(String(decoding: copy, as: UTF8.self), vectors.padded.copy.plain)
        XCTAssertTrue(vectors.padded.copy.plain.contains(#""pad":"#))
        XCTAssertEqual(try read(copy), try read(Data(XCTUnwrap(vectors.manifests.first { $0.kind == "copy" }).plain.utf8)))
        let starter = vectors.starter
        let plain = try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: vectors.padded.starter.sealed)),
                                                starter: MailboxSeal.Starter(authKey: starter.authKey, host: starter.host), signedBy: starter.signingKey)
        XCTAssertEqual(String(decoding: plain, as: UTF8.self), vectors.padded.starter.plain)
        XCTAssertTrue(vectors.padded.starter.plain.contains(#""pad":"#))
        XCTAssertEqual(try read(plain), try read(Data(starter.plain.utf8)))
    }

    /// A starter opens only for the invite it names: one sealed again under another invite's
    /// key checks with the signing key, but isn't that invite's.
    func testAStarterIsOnlyTheInviteItNames() throws {
        let starter = try MailboxVectors.load().starter
        func link(_ id: String, key: String, host: String = "chores.tailabc123.ts.net") -> InviteLink {
            InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: key, owner: "Riley", app: "chores",
                       invite: id, host: host, name: "Chores", to: "Sam", sign: starter.signingKey)
        }
        let second = MailboxSeal.Starter(authKey: starter.authKey2, host: starter.host)
        XCTAssertEqual(second.key.withUnsafeBytes { Data($0) }.base64EncodedString(), starter.key2)
        let plain = try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: starter.resealed)), starter: second, signedBy: starter.signingKey)
        let resealed = try XCTUnwrap(MailboxManifest.decode(plain))
        XCTAssertFalse(Mailbox.isStarter(resealed, of: link(starter.invite2, key: starter.authKey2)))
        XCTAssertTrue(Mailbox.isStarter(resealed, of: link(starter.invite, key: starter.authKey)))
        XCTAssertFalse(Mailbox.isStarter(resealed, of: link(starter.invite, key: starter.authKey, host: "notes.tailabc123.ts.net")))
        var fields = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(starter.plain.utf8)) as? [String: Any])
        fields["invite"] = nil
        let unnamed = try XCTUnwrap(MailboxManifest.decode(JSONSerialization.data(withJSONObject: fields)))
        XCTAssertFalse(Mailbox.isStarter(unnamed, of: link(starter.invite, key: starter.authKey)), "one naming no invite")
    }

    /// The invite link carries the signing key. One that isn't a key costs only the starter.
    func testTheInviteLinkCarriesTheSigningKey() throws {
        let signing = try MailboxVectors.load().starter.signingKey
        let link = "ovenlight://join?control=https%3A%2F%2Fcontrolplane.tailscale.com&key=tskey-1&owner=Riley&app=chores&invite=i1&host=\(host)&name=Chores&to=Sam"
        XCTAssertEqual(try InviteLink.parse(URL(string: link + "&sign=\(signing)&v=1")!).sign, signing)
        XCTAssertNil(try InviteLink.parse(URL(string: link + "&v=1")!).sign)
        XCTAssertNil(try InviteLink.parse(URL(string: link + "&sign=short&v=1")!).sign)
    }

    func testRedirectsStayOnTheRelayOverHTTPS() {
        XCTAssertTrue(RelayRedirects.follows(URL(string: "https://relay.test/v1/box/m/x"), relay: relay))
        XCTAssertFalse(RelayRedirects.follows(URL(string: "http://relay.test/v1/box/m/x"), relay: relay), "plain http")
        XCTAssertFalse(RelayRedirects.follows(URL(string: "https://elsewhere.test/v1/box/m/x"), relay: relay))
        XCTAssertFalse(RelayRedirects.follows(URL(string: "https://relay.test:8443/v1/box/m/x"), relay: relay))
    }

    /// Every iPhone's requests to the relay carry the same User-Agent and language, so they
    /// say nothing of the build, iOS or the person's language.
    func testTheRelaySessionSendsAFixedUserAgent() async throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let listener = try NWListener(using: parameters)
        let queue = DispatchQueue(label: "relay-headers")
        let head = OSAllocatedUnfairLock(initialState: "")
        listener.newConnectionHandler = { connection in
            Task {
                defer { connection.cancel() }
                try await connection.start(on: queue, timeout: 5)
                var data = Data()
                while data.range(of: Data("\r\n\r\n".utf8)) == nil { data.append(try await connection.receive(atMost: 4096)) }
                head.withLock { $0 = String(decoding: data, as: UTF8.self) }
                try await connection.send(Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            }
        }
        try await listener.start(on: queue) {}
        defer { listener.cancel() }
        let session = PilotLightRelay.session()
        defer { session.invalidateAndCancel() }
        _ = try? await session.data(from: XCTUnwrap(URL(string: "http://127.0.0.1:\(XCTUnwrap(listener.port).rawValue)/v1/box/m/x")))
        var headers: [String: String] = [:]
        for line in head.withLock({ $0 }).components(separatedBy: "\r\n").dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        XCTAssertEqual(headers["user-agent"], "Ovenlight")
        XCTAssertEqual(headers["accept-language"], "en")
    }

    /// No copy can set a cookie, however it came: only the headers the connector copies stay.
    func testHeadersOutsideTheCopiedOnesAreDropped() throws {
        let entry: [String: Any] = ["path": "/", "status": 200, "body": String(repeating: "a", count: 64), "size": 1,
                                    "headers": ["Content-Type": "text/html", "Set-Cookie": "session=1", "X-Other": "1",
                                                "Content-Security-Policy": "default-src 'self'"]]
        let data = try JSONSerialization.data(withJSONObject: ["version": 1, "made": "2026-10-23T18:30:00Z", "entries": [entry]])
        XCTAssertEqual(CopyManifest.decode(data)?.entries.first?.headers.keys.sorted(), ["Content-Security-Policy", "Content-Type"])
    }
}

final class MailboxFetchTests: XCTestCase {
    private var vectors: MailboxVectors!
    private var store: CopyStore!
    private var mailbox: Mailbox!
    private var target: Mailbox.Target!
    private let storeID = UUID()
    /// A day after the vectors' copy was made.
    private let now = AdminAPI.parseDate("2026-10-24T08:00:00Z")!

    override func setUpWithError() throws {
        // No test starts with the requests of the tests before it.
        StubProtocol.seen = []
        vectors = try MailboxVectors.load()
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("mailbox-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: root) }
        store = CopyStore(root: root.appendingPathComponent("copies"))
        mailbox = Mailbox(relay: relay, session: StubProtocol.session(), store: store,
                          ledger: MailboxLedger(file: root.appendingPathComponent("mailbox.json")), staging: root.appendingPathComponent("staged"))
        target = Mailbox.Target(host: host, storeID: storeID, start: "/", key: try vectors.key())
        StubProtocol.answers = ["/v1/box/c/AAECAwQFBgcICQoLDA0ODw": (200, [:], try XCTUnwrap(Data(base64Encoded: vectors.body.sealed)))]
        try serve("copy")
    }

    private func serve(_ kind: String, etag: String = "\"1\"") throws {
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (200, ["ETag": etag], try vectors.sealed(kind))
    }

    private func bodyText() -> String? {
        store.copy(for: storeID, now: now).flatMap { copy in copy.body(of: copy.manifest.entries[0]) }.map { String(decoding: $0, as: UTF8.self) }
    }

    func testBringsTheCopyAndChecksEachBody() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        XCTAssertEqual(bodyText(), vectors.body.plain)
        XCTAssertEqual(store.copy(for: storeID, now: now)?.whoami["user"] as? String, "Sam")
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (304, [:], Data())
        let again = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(again, .unchanged)
    }

    /// A body is read only up to its manifest's size plus its nonce and tag.
    func testReadsAreCapped() async throws {
        let sealed = try XCTUnwrap(Data(base64Encoded: vectors.body.sealed))
        StubProtocol.answers["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"] = (200, [:], sealed + Data([0]))
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .failed)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A tampered body fails its tag, and the copy isn't taken.
    func testATamperedBodyIsRefused() async throws {
        var sealed = try XCTUnwrap(Data(base64Encoded: vectors.body.sealed))
        sealed[sealed.count - 1] ^= 1
        StubProtocol.answers["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"] = (200, [:], sealed)
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .failed)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A 404 says only that the relay has nothing, and never wipes a copy.
    func testNothingThereWipesNothing() async throws {
        _ = await mailbox.refresh(target, unlocked: true, now: now)
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (404, [:], Data(#"{"error":"Not found.","code":"not_found"}"#.utf8))
        let missing = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(missing, .none)
        XCTAssertNotNil(store.copy(for: storeID, now: now))
    }

    func testBothRevocationsWipeTheCopy() async throws {
        for (kind, outcome) in [("removed", Mailbox.Outcome.removed), ("off", .off)] {
            try setUpWithError()
            _ = await mailbox.refresh(target, unlocked: true, now: now)
            XCTAssertNotNil(store.copy(for: storeID, now: now))
            try serve(kind, etag: "\"2\"")
            let revoked = await mailbox.refresh(target, unlocked: true, now: now)
            XCTAssertEqual(revoked, outcome, kind)
            XCTAssertNil(store.copy(for: storeID, now: now), kind)
        }
    }

    /// A `removed` taken but not acted on, as when Ovenlight was killed after saving the ledger
    /// and before ending access, answers `removed` again at the next fetch, so access ends then
    /// (`MailboxRefresh.handle`, for an app still shared here), and the ask isn't one its ETag
    /// would have the relay answer 304. An `off` taken stays taken.
    func testARemovedTakenBeforeAKillEndsAccessAtTheNextFetch() async throws {
        try serve("removed", etag: "\"2\"")
        let taken = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(taken, .removed)
        StubProtocol.seen = []
        let again = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(again, .removed, "the next fetch left the app shared")
        XCTAssertNil(StubProtocol.seen.last?.value(forHTTPHeaderField: "If-None-Match"), "the relay would answer a conditional ask 304")
        let wake = await mailbox.revoke(try vectors.sealed("removed"), for: target, now: now)
        XCTAssertEqual(wake, .removed, "a wake's record left the app shared")

        try setUpWithError()
        try serve("off", etag: "\"2\"")
        let off = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(off, .off)
        let offAgain = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(offAgain, .unchanged)
    }

    /// An older manifest is refused, even once the copy it would replace is gone: the
    /// highest `seq` is kept outside the copy folder.
    func testRollbackIsRefusedEvenAfterAWipe() async throws {
        try serve("off", etag: "\"3\"")
        let off = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(off, .off)
        try serve("copy", etag: "\"4\"")
        let rolledBack = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(rolledBack, .refused)
        XCTAssertNil(store.copy(for: storeID, now: now))
        store.remove(storeID)
        let afterWipe = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(afterWipe, .refused)
    }

    /// A manifest that names another app's host is refused and changes nothing here, though
    /// it opens with this app's key.
    func testAManifestForAnotherHostIsRefused() async throws {
        let elsewhere = Mailbox.Target(host: "notes.tailabc123.ts.net", storeID: storeID, start: "/", key: try vectors.key())
        let copy = await mailbox.refresh(elsewhere, unlocked: true, now: now)
        XCTAssertEqual(copy, .failed)
        XCTAssertNil(store.copy(for: storeID, now: now))
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated, "the refused copy was written to the ledger")
        let removed = await mailbox.revoke(try vectors.sealed("removed"), for: elsewhere, now: now)
        XCTAssertEqual(removed, .failed)
        XCTAssertNotNil(store.copy(for: storeID, now: now))
    }

    /// A wake's record is taken as a fetched one, with no network: a copy in its place and
    /// one no newer than the highest taken are refused.
    func testAWakesRecordRevokesWithoutTheNetwork() async throws {
        _ = await mailbox.refresh(target, unlocked: true, now: now)
        StubProtocol.answers = [:]
        let copy = await mailbox.revoke(try vectors.sealed("copy"), for: target, now: now)
        XCTAssertEqual(copy, .refused)
        XCTAssertNotNil(store.copy(for: storeID, now: now))
        let removed = await mailbox.revoke(try vectors.sealed("removed"), for: target, now: now)
        XCTAssertEqual(removed, .removed)
        XCTAssertNil(store.copy(for: storeID, now: now))
        let off = await mailbox.revoke(try vectors.sealed("off"), for: target, now: now)
        XCTAssertEqual(off, .off, "newer")
        let stale = await mailbox.revoke(try vectors.sealed("removed"), for: target, now: now)
        XCTAssertEqual(stale, .refused)
    }

    /// A wake's record opens with the key of the app it's for: `removed` ends a guest's
    /// access, as a fetched one does, `off` takes only the copy, by its `seq` whenever it was
    /// made, and one sealed to a key this iPhone doesn't hold does nothing.
    @MainActor
    func testAWakesRecordFindsItsApp() async throws {
        let guests = GuestManager.shared
        let registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
        let host = "wake.tailabc123.ts.net"
        // A membership of its own, or the app goes as an orphan, with no claim waiting, or
        // access ending resumes the claim instead.
        NetworkPath.shared.pretend(satisfied: false)
        defer { NetworkPath.shared.pretend(satisfied: true) }
        let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "chores",
                                invite: UUID().uuidString, host: host, name: "Chores", to: "Sam")
        await guests.accept(invite)
        let membershipID = try XCTUnwrap(guests.membershipID(for: invite))
        let app = try XCTUnwrap(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: membershipID, sharedBy: "Riley"))
        await guests.cancel(invite)
        XCTAssertFalse(guests.isClaiming(app))
        let key = try XCTUnwrap(PushKeys.key(for: host, owner: false, create: true))
        let made = "2026-10-23T18:31:00Z"
        let foreign = await MailboxRefresh.revoke(try sealedRecord("removed", host: host, seq: 1, made: made,
                                                                   to: Curve25519.KeyAgreement.PrivateKey().publicKey), mailbox: mailbox)
        XCTAssertNil(foreign)
        let off = await MailboxRefresh.revoke(try sealedRecord("off", host: host, seq: 1, made: made, to: key.publicKey, person: vectors.person()), mailbox: mailbox)
        XCTAssertEqual(off, .off)
        XCTAssertTrue(registry.apps.contains { $0.id == app.id }, "off takes only the copy")
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID)
        let stale = await MailboxRefresh.revoke(try sealedRecord("off", host: host, seq: 2, made: "2026-10-23T18:35:00Z", to: key.publicKey, person: vectors.person()),
                                                mailbox: mailbox)
        XCTAssertEqual(stale, .off)
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now), "an off made before the copy")
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID)
        let removed = await MailboxRefresh.revoke(try sealedRecord("removed", host: host, seq: 3, made: "2026-10-23T18:45:00Z", to: key.publicKey),
                                                  mailbox: mailbox)
        XCTAssertEqual(removed, .removed)
        for _ in 0..<50 where registry.apps.contains(where: { $0.id == app.id }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(registry.apps.contains { $0.id == app.id }, "access ended")
        XCTAssertNil(PushKeys.key(for: host, owner: false, create: false), "and the app's key went with it")
        guests.notice = nil
        await NodeManager.shared.removeGuest(membershipID)
    }

    /// A wake's `removed` sealed to an app's old key, waiting on a copy still opening while a
    /// fresh invite's claim of the app makes the key anew (`GuestManager.claimed`), lands only
    /// after the claim: it ends nothing, and the app and its new key stay.
    @MainActor
    func testARemovedFetchedUnderTheOldKeyAfterAClaimEndsNothing() async throws {
        let (app, node) = try await guestPhone()
        let guests = GuestManager.shared, registry = try XCTUnwrap(guests.registry), id = app.dataStoreID
        let launcher = MailboxRefresh.apps
        MailboxRefresh.apps = { [app] }
        defer {
            MailboxRefresh.apps = launcher
            guests.notice = nil
        }
        let old = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: id)
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let page = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // The open waits at the store's fetch count, so the copy stays opening through the claim.
        let holding = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        Thread.detachNewThread {
            CopyStore.shared.holdingFetchCount { holding.signal(); _ = release.wait(timeout: .now() + 20) }
        }
        holding.wait()
        let opening = Task { await page.open(appName: app.name) }
        while KeepWarmSession.showing[id] == nil { await Task.yield() }
        let record = try sealedRecord("removed", host: app.host, seq: 7, made: "2026-10-23T18:45:00Z", to: old.publicKey)
        let mailbox: Mailbox = mailbox, closing = FirstResult<Void>()
        let revoking = Task { await MailboxRefresh.revoke(record, mailbox: mailbox) { _ in page.close(); closing.offer(()) } }
        await closing.value
        try await claimAgain(app, through: node)
        release.signal()
        let made = await opening.value, revoked = await revoking.value
        XCTAssertNil(made)
        XCTAssertEqual(revoked, .removed, "the record sealed to the old key wasn't taken")
        for _ in 0..<10 where registry.apps.contains(where: { $0.id == app.id }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertTrue(registry.apps.contains { $0.id == app.id }, "the app just claimed again went")
        XCTAssertNil(guests.notice, "something says access ended")
        let fresh = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: false))
        XCTAssertNotEqual(fresh.publicKey.rawRepresentation, old.publicKey.rawRepresentation, "the claim kept the old key")
    }

    /// A wake's revocation is taken whatever this iPhone remembers of its computer's Pilot
    /// Light: a guest's iPhone that last registered before the owner bought it, and was
    /// removed since, never registers again to hear otherwise, and would keep the copy.
    @MainActor
    func testAWakesRevocationIsTakenWithoutPilotLightRemembered() async throws {
        var app = WebApp(name: "Chores", startURL: URL(string: "https://\(host)/")!)
        app.membershipID = "m1"
        let launcher = MailboxRefresh.apps
        MailboxRefresh.apps = { [app] }
        defer {
            MailboxRefresh.apps = launcher
            PushKeys.delete(host: host)
        }
        let key = try XCTUnwrap(PushKeys.key(for: host, owner: false, create: true))
        PushRegistration.shared.answered(.registered(notifies: false), for: host, body: Data(), misses: nil)
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID)
        let removed = await MailboxRefresh.revoke(try sealedRecord("removed", host: host, seq: 1, made: "2026-10-23T18:45:00Z", to: key.publicKey),
                                                  mailbox: mailbox)
        XCTAssertEqual(removed, .removed)
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now))
    }

    /// A wake's revocation is taken while the copy is open: its pages close first, as when
    /// access ends, rather than the record waiting for a fetch that may never come. A late
    /// one, older than the copy this iPhone took since, leaves it open, and one made before a
    /// copy brought direct closes it, as its `seq` alone orders it.
    @MainActor
    func testAWakesRevocationClosesTheOpenCopy() async throws {
        // Its own, so no other test's ending access deletes its key meanwhile.
        let host = "open-\(UUID().uuidString.prefix(8).lowercased()).tailabc123.ts.net"
        var app = WebApp(name: "Chores", startURL: URL(string: "https://\(host)/")!)
        app.membershipID = "m1"
        let launcher = MailboxRefresh.apps
        MailboxRefresh.apps = { [app] }
        defer {
            MailboxRefresh.apps = launcher
            PushKeys.delete(host: host)
            CopyStore.shared.remove(app.dataStoreID)
        }
        let key = try XCTUnwrap(PushKeys.key(for: host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID)
        // The copy on screen, which the page reads from the shared store.
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID, fetched: .now, in: .shared)
        let node = MembershipNode(id: "mailbox-wake-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let page = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let opened = await page.open(appName: app.name)
        XCTAssertNotNil(opened)
        var closed: [String] = []
        let slot = try XCTUnwrap(MailboxRefresh.target(for: app)).slot
        XCTAssertNotNil(mailbox.ledger.read())
        mailbox.ledger.set(.init(seq: 2, etag: nil, store: app.dataStoreID), for: slot)
        let late = await MailboxRefresh.revoke(try sealedRecord("off", host: host, seq: 1, made: "2026-10-23T18:45:00Z", to: key.publicKey, person: vectors.person()),
                                               mailbox: mailbox) { closed.append($0.name); page.close() }
        XCTAssertNotEqual(late, .off)
        XCTAssertEqual(closed, [], "a late wake leaves the copy open")
        let off = await MailboxRefresh.revoke(try sealedRecord("off", host: host, seq: 3, made: "2026-10-23T18:35:00Z", to: key.publicKey, person: vectors.person()),
                                              mailbox: mailbox) { closed.append($0.name); page.close() }
        XCTAssertEqual(off, .off)
        XCTAssertEqual(closed, ["Chores"], "an off made before the direct copy")
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now), "the copy is gone")
    }

    /// A wake's revocation closes the copy and fetches at once, though a close during an open
    /// only marks it: the fetch waits for the open to end, and isn't dropped as the copy's.
    @MainActor
    func testARevocationWaitsOutAnOpenUnderWay() async throws {
        let host = "opening-\(UUID().uuidString.prefix(8).lowercased()).tailabc123.ts.net"
        var app = WebApp(name: "Chores", startURL: URL(string: "https://\(host)/")!)
        app.membershipID = "m1"
        let launcher = MailboxRefresh.apps
        MailboxRefresh.apps = { [app] }
        defer {
            MailboxRefresh.apps = launcher
            PushKeys.delete(host: host)
            CopyStore.shared.remove(app.dataStoreID)
        }
        let key = try XCTUnwrap(PushKeys.key(for: host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID)
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: app.dataStoreID, fetched: .now, in: .shared)
        let node = MembershipNode(id: "mailbox-wake-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let page = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // The store's lock keeps the open reading the copy until the revocation has closed it.
        var stillShowing = false
        let (opening, off) = try await holdingTheStoresLock { release in
            let opening = Task { await page.open(appName: app.name) }
            await Task.yield()
            let off = await MailboxRefresh.revoke(try sealedRecord("off", host: host, seq: 3, made: "2026-10-23T18:45:00Z", to: key.publicKey, person: vectors.person()),
                                                  mailbox: mailbox) { _ in
                page.close()
                stillShowing = KeepWarmSession.showing[app.dataStoreID] != nil
                release()
            }
            return (opening, off)
        }
        XCTAssertTrue(stillShowing, "the open under way stopped counting as showing")
        XCTAssertEqual(off, .off, "the revocation's fetch was dropped as the copy's")
        let made = await opening.value
        XCTAssertNil(made, "the open closed meanwhile came to nothing")
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now))
    }

    /// A wake ends within its limit, and with the revocation applied: no copy opens while its
    /// store's revocation is under way, so a second open, begun while the one the revocation
    /// closed was still under way, can't keep the copy showing past the limit and keep the
    /// revoked copy for the next open.
    @MainActor
    func testAWakeEndsInItsLimitWithItsRevocationApplied() async throws {
        let host = "reopen-\(UUID().uuidString.prefix(8).lowercased()).tailabc123.ts.net"
        var app = WebApp(name: "Chores", startURL: URL(string: "https://\(host)/")!)
        app.membershipID = "m1"
        let id = app.dataStoreID
        let launcher = MailboxRefresh.apps
        MailboxRefresh.apps = { [app] }
        defer {
            MailboxRefresh.apps = launcher
            PushKeys.delete(host: host)
            CopyStore.shared.remove(id)
        }
        let key = try XCTUnwrap(PushKeys.key(for: host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: id)
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: id, fetched: .now, in: .shared)
        let node = MembershipNode(id: "mailbox-wake-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let first = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let second = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // Both opens wait at the store's fetch count until the second has begun.
        let holding = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        Thread.detachNewThread {
            CopyStore.shared.holdingFetchCount { holding.signal(); _ = release.wait(timeout: .now() + 20) }
        }
        guard holding.wait(timeout: .now() + 10) == .success else { return XCTFail("the fetch count was never held") }
        let opening = Task { await first.open(appName: app.name) }
        let showingBy = Date.now + 10
        while KeepWarmSession.showing[id] == nil, Date.now < showingBy { await Task.yield() }
        guard KeepWarmSession.showing[id] != nil else {
            release.signal()
            return XCTFail("the first open never showed")
        }
        let record = try sealedRecord("off", host: host, seq: 3, made: "2026-10-23T18:45:00Z", to: key.publicKey, person: vectors.person())
        let mailbox: Mailbox = self.mailbox, closedFirst = FirstResult<Void>()
        let wake = Task {
            await MailboxRefresh.wake(record, within: .seconds(5)) {
                await MailboxRefresh.revoke($0, mailbox: mailbox) { _ in first.close(); closedFirst.offer(()) }
            }
        }
        let closed = await FirstResult<Bool>.ended(Task { await closedFirst.value }) { try? await Task.sleep(for: .seconds(10)) }
        guard closed else {
            closedFirst.offer(())
            release.signal()
            return XCTFail("the revocation never closed the copy")
        }
        let reopening = Task { await second.open(appName: app.name) }
        // An open let through would wait at the fetch count with the first.
        let refused = await FirstResult<Bool>.ended(Task { _ = await reopening.value }) { try? await Task.sleep(for: .seconds(2)) }
        release.signal()
        XCTAssertTrue(refused, "a copy opened while its revocation was under way")
        let ended = await FirstResult<Bool>.ended(Task { _ = await wake.value }) { try? await Task.sleep(for: .seconds(10)) }
        XCTAssertTrue(ended, "the wake waited on the copy past its limit")
        if ended {
            let woke = await wake.value
            XCTAssertEqual(woke, .newData, "the revocation was applied")
        }
        let made = await opening.value, shown = await reopening.value
        XCTAssertNil(made, "the open the revocation closed came to nothing")
        XCTAssertNil(shown, "the open begun during the revocation came to nothing")
        second.close()
        XCTAssertNil(KeepWarmSession.showing[id])
        XCTAssertNil(store.copy(for: id, now: now), "the revoked copy is still there to open")
    }

    /// CG-7: a wake's `off` that comes while an older mailbox fetch holds the store, its
    /// manifest read and its body on the way, ends that fetch and is taken: the copy is gone
    /// and the ledger holds the off's `seq`.
    @MainActor
    func testAWakesOffIsTakenThoughAnOlderFetchHoldsTheStore() async throws { try await wakeDuringAnOlderFetch("off") }

    /// CG-7: the same for a `removed`, which also ends access.
    @MainActor
    func testAWakesRemovedIsTakenThoughAnOlderFetchHoldsTheStore() async throws { try await wakeDuringAnOlderFetch("removed") }

    @MainActor
    private func wakeDuringAnOlderFetch(_ kind: String) async throws {
        let (app, key) = try await wakingApp(registered: kind == "removed")
        let fetch = try heldFetch(of: app, unlocked: true)
        let older = fetch.start()
        try await waitFor(fetch.asked, "the older fetch asked for its body")
        let (woke, revoked) = try await wake(revocation(kind, to: key), releasing: fetch.release, for: app)
        let olderOutcome = try await value(of: older, "the older fetch")
        let state = "older fetch: \(String(describing: olderOutcome)), revocation: \(String(describing: revoked))"
        XCTAssertEqual(revoked, kind == "removed" ? .removed : .off, state)
        XCTAssertEqual(woke, .newData, state)
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now), "the copy is gone (\(state))")
        XCTAssertEqual(ledgerSeq(), revocationSeq, "R's seq is in the ledger (\(state))")
        guard kind == "removed", let registry = GuestManager.shared.registry else { return }
        for _ in 0..<50 where registry.apps.contains(where: { $0.id == app.id }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(registry.apps.contains { $0.id == app.id }, "access ended (\(state))")
    }

    /// CG-7: a wake's `off` during a fetch staging a copy while the iPhone is locked takes what
    /// was staged, and its `seq` stays.
    @MainActor
    func testAWakesRevocationEndsALockedStagingFetch() async throws {
        let (app, key) = try await wakingApp()
        let fetch = try heldFetch(of: app, unlocked: false)
        let older = fetch.start()
        try await waitFor(fetch.asked, "the staging fetch asked for its body")
        let (_, revoked) = try await wake(revocation("off", to: key), releasing: fetch.release, for: app)
        let olderOutcome = try await value(of: older, "the older fetch")
        let state = "older fetch: \(String(describing: olderOutcome)), revocation: \(String(describing: revoked))"
        XCTAssertFalse(mailbox.hasStaged(target), "nothing staged is left (\(state))")
        XCTAssertFalse(FileManager.default.fileExists(atPath: mailbox.staging.appendingPathComponent(app.dataStoreID.uuidString).path),
                       "the staging folder is gone (\(state))")
        XCTAssertEqual(ledgerSeq(), revocationSeq, "R's seq is in the ledger (\(state))")
    }

    /// CG-7: a wake's `off` while a copy staged when locked is committed at the unlock ends the
    /// commit, and the copy goes.
    @MainActor
    func testAWakesRevocationEndsFinishStagedAtUnlock() async throws {
        let (app, key) = try await wakingApp()
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", to: key)
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        // Its body comes from the relay, so the commit waits on the way.
        try FileManager.default.removeItem(at: mailbox.staging.appendingPathComponent(app.dataStoreID.uuidString)
            .appendingPathComponent("AAECAwQFBgcICQoLDA0ODw"))
        let held = heldBodies()
        let mailbox: Mailbox = mailbox, target: Mailbox.Target = target, now = now
        // As `MailboxRefresh.finishStaged` runs it at the unlock.
        let older = Task { await KeepWarmSession.fetch(for: app.dataStoreID) { await mailbox.finishStaged(target, now: now) } }
        try await waitFor(held.asked, "the commit asked for its body")
        let (_, revoked) = try await wake(revocation("off", to: key), releasing: held.release, for: app)
        let olderOutcome = try await value(of: older, "the older fetch")
        let state = "older commit: \(String(describing: olderOutcome)), revocation: \(String(describing: revoked))"
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now), "the copy is gone (\(state))")
        XCTAssertFalse(mailbox.hasStaged(target), "nothing staged is left (\(state))")
        XCTAssertEqual(ledgerSeq(), revocationSeq, "R's seq is in the ledger (\(state))")
    }

    /// CG-7: a wake's `off` during a direct fetch's wait to settle ends that fetch, and the
    /// mailbox's copy goes.
    @MainActor
    func testAWakesRevocationEndsADirectFetchsSettleWait() async throws {
        let (app, key) = try await wakingApp()
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", to: key)
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        KeepWarmSession.refreshIfDue(app: app, makeSession: { nil })
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the direct fetch waits to settle")
        let (_, revoked) = try await wake(revocation("off", to: key), releasing: nil, for: app)
        let state = "revocation: \(String(describing: revoked))"
        XCTAssertNil(KeepWarmSession.fetches[app.dataStoreID], "the direct fetch ended (\(state))")
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now), "the copy is gone (\(state))")
        XCTAssertEqual(ledgerSeq(), revocationSeq, "R's seq is in the ledger (\(state))")
    }

    /// CG-7: a wake's record older than one taken cancels no fetch under way, which brings a
    /// newer copy.
    @MainActor
    func testAStaleRecordCancelsNoFetchInFlight() async throws {
        let (app, key) = try await wakingApp()
        // Taken with no copy here, so the fetch below asks for its body.
        let taken = await MailboxRefresh.revoke(try revocation("off", seq: 1761244380000, to: key), mailbox: mailbox)
        XCTAssertEqual(taken, .off)
        try await stillFetchedThroughAWake(of: app, with: revocation("off", to: key))
    }

    /// CG-7: a wake's record already taken, carried again, cancels no fetch under way.
    @MainActor
    func testAReplayedRecordCancelsNoFetchInFlight() async throws {
        let (app, key) = try await wakingApp()
        let off = try revocation("off", to: key)
        let taken = await MailboxRefresh.revoke(off, mailbox: mailbox)
        XCTAssertEqual(taken, .off)
        try await stillFetchedThroughAWake(of: app, with: off)
    }

    /// A fetch of a copy with a later `seq` under way, and a wake with `record` during it,
    /// after which that copy is here.
    @MainActor
    private func stillFetchedThroughAWake(of app: WebApp, with record: Data) async throws {
        let fetch = try heldFetch(of: app, unlocked: true, made: "2026-10-23T18:50:00Z", seq: 1761244440000)
        let older = fetch.start()
        try await waitFor(fetch.asked, "the fetch under way asked for its body")
        let (_, revoked) = try await wake(record, releasing: fetch.release, for: app)
        let outcome = try await value(of: older, "the fetch under way")
        let state = "revocation: \(String(describing: revoked))"
        XCTAssertEqual(outcome, .updated, "the fetch under way ran on (\(state))")
        XCTAssertNotNil(store.copy(for: app.dataStoreID, now: now), "its copy is here (\(state))")
        XCTAssertEqual(ledgerSeq(), 1761244440000, "its seq is in the ledger (\(state))")
    }

    /// CG-7: two revocations of one store at once leave the later `seq`, whichever came first.
    @MainActor
    func testTwoRevocationsAtOnceKeepTheLaterSeq() async throws { try await twoRevocationsAtOnce(higherFirst: false) }

    /// CG-7: the same, the later one arriving first.
    @MainActor
    func testTwoRevocationsAtOnceInTheOtherOrderKeepTheLaterSeq() async throws { try await twoRevocationsAtOnce(higherFirst: true) }

    /// An `off` and a later `removed` for one store at once, each from a task of its own, as
    /// `PushRegistration` starts one for each wake. Nothing here can hold one between its read
    /// of the ledger and its write, so the step the order hangs on, a revocation's write that
    /// meets a later `seq` already there, is then taken on its own (`MailboxLedger.raise`).
    @MainActor
    private func twoRevocationsAtOnce(higherFirst: Bool) async throws {
        let (_, key) = try await wakingApp()
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", to: key)
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        let off = try revocation("off", to: key), removed = try revocation("removed", seq: 1761244380000, to: key)
        let mailbox: Mailbox = mailbox
        let first = Task { await MailboxRefresh.revoke(higherFirst ? removed : off, mailbox: mailbox) }
        let second = Task { await MailboxRefresh.revoke(higherFirst ? off : removed, mailbox: mailbox) }
        let (firstOutcome, secondOutcome) = try await (value(of: first, "the first revocation"), value(of: second, "the second revocation"))
        XCTAssertEqual(higherFirst ? firstOutcome : secondOutcome, .removed)
        XCTAssertNil(store.copy(for: target.storeID, now: now), "the copy is gone")
        XCTAssertEqual(ledgerSeq(), 1761244380000, "the later seq is in the ledger")
        // The order that loses it: the earlier one's write after the later one's.
        mailbox.ledger.raise(.init(seq: revocationSeq, etag: nil, store: nil), for: target.slot)
        XCTAssertEqual(ledgerSeq(), 1761244380000, "a revocation's write went under a later one's")
    }

    /// CG-7: a second removal while the fetch the first ended is still under way waits for it,
    /// as the first does: one past its last check for cancellation still commits. Nothing holds
    /// a commit on the iPhone, so the fetch here runs on through its cancellation instead.
    @MainActor
    func testASecondRemovalWaitsForTheFetchTheFirstEnded() async throws {
        let id = UUID(), release = DispatchSemaphore(value: 0), ended = OSAllocatedUnfairLock(initialState: false)
        let fetch = Task { await KeepWarmSession.fetch(for: id) { _ = release.wait(timeout: .now() + 10); ended.withLock { $0 = true } } }
        for _ in 0..<50 where KeepWarmSession.fetches[id] == nil { try await Task.sleep(for: .milliseconds(20)) }
        let first = Task { await KeepWarmSession.removing([id]) { ended.withLock { $0 } } }
        for _ in 0..<50 where KeepWarmSession.fetches[id]?.isCancelled == false { try await Task.sleep(for: .milliseconds(20)) }
        let second = Task { await KeepWarmSession.removing([id]) { ended.withLock { $0 } } }
        // Time for a second removal that doesn't wait to run.
        try await Task.sleep(for: .milliseconds(300))
        release.signal()
        let (firstRan, secondRan) = try await (value(of: first, "the first removal"), value(of: second, "the second removal"))
        _ = try await value(of: fetch, "the fetch")
        XCTAssertTrue(firstRan, "the first removal ran before the fetch ended")
        XCTAssertTrue(secondRan, "the second removal ran before the fetch ended")
        XCTAssertNil(KeepWarmSession.fetches[id])
    }

    /// CG-7: a wake whose limit passes while it waits for the fetch it ended still takes its
    /// record once that fetch ends: the taking isn't cut, so the fetch can't commit after it.
    @MainActor
    func testAWakesLimitPassingDuringTheJoinStillTakesTheRecord() async throws {
        let (app, key) = try await wakingApp()
        let fetch = try heldFetch(of: app, unlocked: true)
        let older = fetch.start()
        try await waitFor(fetch.asked, "the older fetch asked for its body")
        let mailbox: Mailbox = mailbox, record = try revocation("off", to: key), revoked = FirstResult<Mailbox.Outcome?>()
        let waking = Task {
            await MailboxRefresh.wake(record, within: .milliseconds(300)) {
                let outcome = await MailboxRefresh.revoke($0, mailbox: mailbox)
                revoked.offer(outcome)
                return outcome
            }
        }
        for _ in 0..<50 where KeepWarmSession.fetches[app.dataStoreID]?.isCancelled == false { try await Task.sleep(for: .milliseconds(20)) }
        // Past the wake's limit, the fetch still held.
        try await Task.sleep(for: .milliseconds(600))
        fetch.release.signal()
        _ = try await value(of: waking, "the wake")
        let taken = try await value(of: Task { await revoked.value }, "the record's taking")
        _ = try await value(of: older, "the older fetch")
        XCTAssertEqual(taken, .off, "the record was taken")
        XCTAssertNil(store.copy(for: app.dataStoreID, now: now), "the copy is gone")
        XCTAssertEqual(ledgerSeq(), revocationSeq, "R's seq is in the ledger")
    }

    /// A wake whose limit passes while a copy it closed is still opening returns within its
    /// limit, and its record is taken once that open ends, with no other open let in meanwhile:
    /// the copy is gone, the ledger holds the record's `seq`, and a `removed` ends access.
    @MainActor
    func testAWakesLimitPassingWhileACopyOpensStillTakesTheRecord() async throws {
        let (app, key) = try await wakingApp(registered: true)
        let id = app.dataStoreID
        addTeardownBlock { CopyStore.shared.remove(id) }
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: id)
        try await commitDirect(made: "2026-10-23T18:40:00Z", into: id, fetched: .now, in: .shared)
        let node = MembershipNode(id: "mailbox-wake-limit-test") { nil }
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let first = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let second = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // The first open waits at the store's fetch count past the wake's limit.
        let holding = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        Thread.detachNewThread {
            CopyStore.shared.holdingFetchCount { holding.signal(); _ = release.wait(timeout: .now() + 20) }
        }
        guard holding.wait(timeout: .now() + 10) == .success else { return XCTFail("the fetch count was never held") }
        let opening = Task { await first.open(appName: app.name) }
        for _ in 0..<50 where KeepWarmSession.showing[id] == nil { try await Task.sleep(for: .milliseconds(20)) }
        guard KeepWarmSession.showing[id] != nil else {
            release.signal()
            return XCTFail("the first open never showed")
        }
        let mailbox: Mailbox = mailbox, record = try revocation("removed", to: key), revoked = FirstResult<Mailbox.Outcome?>()
        let limit: Duration = .milliseconds(300)
        let waking = Task {
            await MailboxRefresh.wake(record, within: limit) {
                let outcome = await MailboxRefresh.revoke($0, mailbox: mailbox) { _ in first.close() }
                revoked.offer(outcome)
                return outcome
            }
        }
        let ended = await FirstResult<Bool>.ended(Task { _ = await waking.value }) { try? await Task.sleep(for: limit + .seconds(1)) }
        XCTAssertTrue(ended, "the wake waited past its limit for the copy to close")
        let reopening = Task { await second.open(appName: app.name) }
        // An open let in would wait at the fetch count with the first.
        let refused = await FirstResult<Bool>.ended(Task { _ = await reopening.value }) { try? await Task.sleep(for: .seconds(2)) }
        XCTAssertTrue(refused, "a copy opened while its record was being taken")
        XCTAssertFalse(revoked.isSettled, "the record was taken before the open it waits on ended")
        release.signal()
        let taken = try await value(of: Task { await revoked.value }, "the record's taking")
        _ = try await value(of: waking, "the wake")
        XCTAssertEqual(taken, .removed, "the record was taken")
        XCTAssertNil(store.copy(for: id, now: now), "the copy is gone")
        XCTAssertEqual(ledgerSeq(), revocationSeq, "R's seq is in the ledger")
        let made = await opening.value, shown = await reopening.value
        XCTAssertNil(made, "the open the record closed came to nothing")
        XCTAssertNil(shown, "the open begun during the taking came to nothing")
        second.close()
        XCTAssertNil(KeepWarmSession.showing[id])
        let registry = try XCTUnwrap(GuestManager.shared.registry)
        for _ in 0..<50 where registry.apps.contains(where: { $0.id == app.id }) { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertFalse(registry.apps.contains { $0.id == app.id }, "access ended")
    }

    /// An age expiry while the mailbox brings a newer copy leaves the store to it, as it does
    /// a direct fetch: it would take the bodies brought so far, or the copy just committed.
    func testAnExpiryWaitsForTheMailboxsFetch() async throws {
        let direct = try await commitDirect(made: "2026-10-23T10:00:00Z", into: storeID, fetched: now - CopyStore.maxAge + 60)
        XCTAssertEqual(direct, .updated)
        // The mailbox's copy brings its body, rather than finding it here.
        try FileManager.default.removeItem(at: store.directory(for: storeID).appendingPathComponent(vectors.body.sha256))
        let kept = OSAllocatedUnfairLock<Bool?>(initialState: nil)
        StubProtocol.onRequest = { [store, storeID, now] request in
            guard request.url?.path.hasPrefix("/v1/box/c/") == true, let store else { return }
            store.warm(now: now + 120)
            let there = FileManager.default.fileExists(atPath: store.directory(for: storeID).path)
            kept.withLock { $0 = there }
        }
        defer { StubProtocol.onRequest = nil }
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        XCTAssertEqual(kept.withLock { $0 }, true, "the expiry took the store from under the fetch")
    }

    /// A refresh ages the copy here by the clock it's given, as a replay's is: one young by that
    /// clock stays through a fetch that fails, though the iPhone's own clock has it past its
    /// age, and the bodies neither copy names still go.
    func testARefreshAgesTheCopyHereByItsOwnClock() async throws {
        let fetched = now - 10 * 24 * 60 * 60
        let direct = try await commitDirect(made: "2026-10-14T08:00:00Z", into: storeID, fetched: fetched)
        XCTAssertEqual(direct, .updated)
        XCTAssertGreaterThanOrEqual(Date.now.timeIntervalSince(fetched), CopyStore.maxAge, "past its age by the iPhone's clock")
        let folder = store.directory(for: storeID)
        let stray = folder.appendingPathComponent(String(repeating: "f", count: 64))
        try Data([0]).write(to: stray)
        // The mailbox's copy brings its body, which the relay doesn't have.
        try FileManager.default.removeItem(at: folder.appendingPathComponent(vectors.body.sha256))
        StubProtocol.answers["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"] = nil
        let failed = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(failed, .failed)
        XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-14T08:00:00Z"), "the copy here")
        XCTAssertFalse(FileManager.default.fileExists(atPath: stray.path), "collected")
    }

    /// A ledger that can't be decoded starts over rather than stop the mailbox for good: only
    /// a file that can't be read yet, before the first unlock, holds it back.
    func testAnUndecodableLedgerStartsOver() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("ledger-\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: file) }
        try Data("not json".utf8).write(to: file)
        let ledger = MailboxLedger(file: file)
        XCTAssertEqual(ledger.read()?.isEmpty, true)
        ledger.set(.init(seq: 1, etag: nil, store: nil), for: "slot")
        XCTAssertEqual(MailboxLedger(file: file).read()?["slot"]?.seq, 1)
        // The records of slots no key has any more go.
        ledger.set(.init(seq: 2, etag: nil, store: nil), for: "gone")
        ledger.keep(slots: ["slot"])
        XCTAssertEqual(MailboxLedger(file: file).read().map { Set($0.keys) }, ["slot"])
    }

    /// While the iPhone is locked, the sealed objects wait, and the copy is committed once
    /// it's unlocked, without the network.
    func testStagesWhileLocked() async throws {
        let locked = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(locked, .staged)
        XCTAssertNil(store.copy(for: storeID, now: now))
        XCTAssertTrue(mailbox.hasStaged(target))
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertEqual(unlocked, .updated)
        XCTAssertEqual(bodyText(), vectors.body.plain)
        XCTAssertFalse(mailbox.hasStaged(target))
    }

    /// A revocation, by wake or fetched, takes what was staged for the copy too: it would
    /// otherwise wait as ciphertext for good.
    func testARevocationTakesWhatWasStaged() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        let removed = await mailbox.revoke(try vectors.sealed("removed"), for: target, now: now)
        XCTAssertEqual(removed, .removed)
        XCTAssertFalse(mailbox.hasStaged(target), "by wake")
        try setUpWithError()
        let restaged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(restaged, .staged)
        try serve("off", etag: "\"2\"")
        let off = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(off, .off)
        XCTAssertFalse(mailbox.hasStaged(target), "fetched")
    }

    /// What was staged for a store no app uses goes with the sweep of copies.
    func testStagedCopiesOfStoresGoneAreSwept() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        mailbox.sweepStaged(keeping: [storeID])
        XCTAssertTrue(mailbox.hasStaged(target))
        mailbox.sweepStaged(keeping: [])
        XCTAssertFalse(mailbox.hasStaged(target))
    }

    /// A copy older than a copy may be kept is refused, so the relay can't serve the last
    /// one again once it's deleted here. The same one is taken again while it's young, as
    /// after Clear Data.
    func testAReplayedCopyPastItsAgeIsRefused() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        store.remove(storeID)
        StubProtocol.seen = []
        let again = await mailbox.refresh(target, unlocked: true, now: now + 3600)
        XCTAssertEqual(again, .updated, "the same seq, with the copy gone")
        XCTAssertNil(StubProtocol.seen.first?.value(forHTTPHeaderField: "If-None-Match"), "a 304 would leave nothing here")
        let later = now + 3600 + CopyStore.maxAge
        XCTAssertNil(store.copy(for: storeID, now: later), "deleted at its age")
        let replayed = await mailbox.refresh(target, unlocked: true, now: later)
        XCTAssertEqual(replayed, .refused)
        XCTAssertNil(store.copy(for: storeID, now: later))
    }

    /// A locked wake asks with the staged manifest's ETag, and a staging cut short keeps the
    /// bodies it brought for the next try.
    func testStagedBodiesAndETagOutlastATry() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        StubProtocol.seen = []
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (304, [:], Data())
        let unchanged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(unchanged, .unchanged)
        XCTAssertEqual(StubProtocol.seen.last?.value(forHTTPHeaderField: "If-None-Match"), "\"1\"")
        try serve("copy", etag: "\"2\"")
        StubProtocol.answers["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"] = nil
        let restaged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(restaged, .staged, "its body wasn't fetched again")
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertEqual(unlocked, .updated)
        XCTAssertEqual(bodyText(), vectors.body.plain)
    }

    /// A newer copy's stage cut short by the wake's time leaves the copy staged before it whole:
    /// the iPhone unlocks to that copy, and nothing of the newer one comes in with it.
    func testAStageCutShortKeepsTheCopyStagedBefore() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        let copy = try XCTUnwrap(vectors.manifests.first { $0.kind == "copy" })
        var plain = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(copy.plain.utf8)) as? [String: Any])
        let entry = try XCTUnwrap((plain["entries"] as? [[String: Any]])?.first)
        plain["made"] = "2026-10-23T19:30:00Z"
        plain["seq"] = 1761247800000
        let added: [[String: Any]] = ["a", "b"].map { letter in
            entry.merging(["path": "/\(letter)", "body": String(repeating: letter, count: 64), "size": 4,
                           "chunk": String(repeating: letter.uppercased(), count: 22)]) { $1 }
        }
        plain["entries"] = [entry] + added
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (200, ["ETag": "\"2\""],
                                                                    try seal(JSONSerialization.data(withJSONObject: plain), to: vectors.key().publicKey))
        StubProtocol.answers["/v1/box/c/AAAAAAAAAAAAAAAAAAAAAA"] = (200, [:], Data(count: 4))
        // Answered once released, so only the cancel can fail the stage.
        StubProtocol.answers["/v1/box/c/BBBBBBBBBBBBBBBBBBBBBB"] = (200, [:], Data(count: 4))
        let asked = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        StubProtocol.onRequest = { if $0.url?.path == "/v1/box/c/BBBBBBBBBBBBBBBBBBBBBB" { asked.signal(); _ = release.wait(timeout: .now() + 20) } }
        addTeardownBlock { StubProtocol.onRequest = nil }
        let mailbox: Mailbox = mailbox, target: Mailbox.Target = target, now = now
        let wake = Task { await mailbox.refresh(target, unlocked: false, now: now) }
        try await waitFor(asked, "the newer copy's last body asked for")
        // The wake's time runs out.
        wake.cancel()
        release.signal()
        let cut = await wake.value
        XCTAssertEqual(cut, .failed)
        let folder = mailbox.staging.appendingPathComponent(storeID.uuidString)
        XCTAssertTrue(FileManager.default.fileExists(atPath: folder.appendingPathComponent("AAAAAAAAAAAAAAAAAAAAAA").path), "the newer copy's first body came")
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertEqual(unlocked, .updated)
        let kept = store.copy(for: storeID, now: now)
        XCTAssertEqual(kept?.manifest.made, AdminAPI.parseDate("2026-10-23T18:30:00Z"), "the copy staged before")
        XCTAssertEqual(kept?.manifest.entries.map(\.path), ["/"], "whole")
        XCTAssertEqual(bodyText(), vectors.body.plain)
        XCTAssertFalse(store.hasBody(String(repeating: "a", count: 64), in: storeID), "no body of the newer copy")
        XCTAssertFalse(FileManager.default.fileExists(atPath: folder.path), "nothing left staged")
    }

    /// CG-10: a stage of one version that fails after another's failed leaves none of the
    /// first's bodies that no copy names, and the copy staged before both keeps its own: the
    /// unlock commits it whole.
    func testAReplacementsStageKeepsOnlyWhatItsCopiesName() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        let copy = try XCTUnwrap(vectors.manifests.first { $0.kind == "copy" })
        var plain = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(copy.plain.utf8)) as? [String: Any])
        let entry = try XCTUnwrap((plain["entries"] as? [[String: Any]])?.first)
        let chunk = try XCTUnwrap(entry["chunk"] as? String)
        plain["made"] = "2026-10-23T19:30:00Z"
        plain["seq"] = 1761247800000
        // Each version's start page has a body of its own, which comes, and its second body never does.
        func serveVersion(_ first: String, _ second: String, etag: String) throws {
            var entries: [[String: Any]] = [first, second].map { letter in
                entry.merging(["path": "/\(letter)", "body": String(repeating: letter, count: 64), "size": 4,
                               "chunk": String(repeating: letter.uppercased(), count: 22)]) { $1 }
            }
            entries[0]["path"] = "/"
            plain["entries"] = entries
            StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (200, ["ETag": etag],
                                                                        try seal(JSONSerialization.data(withJSONObject: plain), to: vectors.key().publicKey))
            StubProtocol.answers["/v1/box/c/\(String(repeating: first.uppercased(), count: 22))"] = (200, [:], Data(count: 4))
        }
        let folder = mailbox.staging.appendingPathComponent(storeID.uuidString)
        func has(_ name: String) -> Bool { FileManager.default.fileExists(atPath: folder.appendingPathComponent(name).path) }
        try serveVersion("a", "b", etag: "\"2\"")
        let first = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(first, .failed)
        XCTAssertTrue(has("AAAAAAAAAAAAAAAAAAAAAA"), "version A's first body came")
        try serveVersion("c", "d", etag: "\"3\"")
        let second = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(second, .failed)
        XCTAssertFalse(has("AAAAAAAAAAAAAAAAAAAAAA"), "none of version A's bodies stays")
        XCTAssertTrue(has("CCCCCCCCCCCCCCCCCCCCCC"), "version B's first body stays for its next try")
        XCTAssertTrue(has(chunk), "the copy staged before keeps its body")
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertEqual(unlocked, .updated)
        let kept = store.copy(for: storeID, now: now)
        XCTAssertEqual(kept?.manifest.made, AdminAPI.parseDate("2026-10-23T18:30:00Z"), "the copy staged before")
        XCTAssertEqual(kept?.manifest.entries.map(\.path), ["/"], "whole")
        XCTAssertEqual(bodyText(), vectors.body.plain)
    }

    /// A revocation takes what was staged before it writes anything of its own, so one whose
    /// ledger write fails leaves no copy for the unlock to commit.
    func testARevocationWhoseWriteFailsLeavesNothingStaged() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        // No file can replace a folder that isn't empty.
        let ledger = mailbox.staging.deletingLastPathComponent().appendingPathComponent("mailbox.json")
        try FileManager.default.createDirectory(at: ledger.appendingPathComponent("held"), withIntermediateDirectories: true)
        try serve("off", etag: "\"2\"")
        let off = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(off, .off)
        var isFolder: ObjCBool = false
        XCTAssertTrue(FileManager.default.fileExists(atPath: ledger.path, isDirectory: &isFolder) && isFolder.boolValue, "its write failed")
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertNil(unlocked, "nothing staged")
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A stage that can't take away the staged ETag stops before it writes the newer manifest, so
    /// the ETag left never names a manifest it didn't come with, and the copy staged before stays.
    func testAStageThatCantClearTheETagKeepsTheManifestItHad() async throws {
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        // No delete takes a file marked immutable.
        let etag = mailbox.staging.appendingPathComponent(storeID.uuidString).appendingPathComponent("etag")
        try FileManager.default.setAttributes([.immutable: true], ofItemAtPath: etag.path)
        addTeardownBlock { try? FileManager.default.setAttributes([.immutable: false], ofItemAtPath: etag.path) }
        try serveCopy(made: "2026-10-23T19:30:00Z", seq: 1761247800000, etag: "\"2\"")
        let failed = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(failed, .failed)
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertEqual(unlocked, .updated)
        XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-23T18:30:00Z"), "the copy staged before")
    }

    /// A locked wake counts a body two entries share once against the free space a download
    /// must leave.
    func testStagingCountsASharedBodyOnce() async throws {
        var plain = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(XCTUnwrap(vectors.manifests.first { $0.kind == "copy" }).plain.utf8)) as? [String: Any])
        var entries = try XCTUnwrap(plain["entries"] as? [[String: Any]])
        var again = entries[0]
        again["path"] = "/again"
        entries.append(again)
        plain["entries"] = entries
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (200, ["ETag": "\"1\""], try seal(JSONSerialization.data(withJSONObject: plain), to: vectors.key().publicKey))
        let size = Int64(try XCTUnwrap(again["size"] as? Int)), saved = DownloadPolicy.freeBytes
        // Room for the body once, not twice.
        DownloadPolicy.freeBytes = { DownloadPolicy.freeSpaceFloor + size * 3 / 2 }
        defer { DownloadPolicy.freeBytes = saved }
        let staged = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
    }

    /// The copy kept is whichever of the direct and mailbox copies was made later.
    func testAnOlderCopyDoesntReplaceANewerOne() async throws {
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .unchanged)
        XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-24T08:00:00Z"))
    }

    /// A wake in a launch whose stamps aren't read yet, as before `warm` is done, still leaves the newer
    /// direct copy on disk where it is.
    func testAMailboxCopyDoesntReplaceANewerDirectOneBeforeTheStampsAreRead() async throws {
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("mailbox-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: root) }
        let launched = CopyStore(root: store.root)
        let wake = Mailbox(relay: relay, session: StubProtocol.session(), store: launched,
                           ledger: MailboxLedger(file: root.appendingPathComponent("mailbox.json")), staging: root.appendingPathComponent("staged"))
        let fetched = await wake.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .unchanged)
        XCTAssertEqual(launched.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-24T08:00:00Z"))
    }

    /// A mailbox copy ages from when the computer made it: one a relay serves at 29 days,
    /// while it withholds a revocation, lasts one more day.
    func testAMailboxCopyAgesFromWhenItWasMade() async throws {
        let made = try XCTUnwrap(AdminAPI.parseDate("2026-10-23T18:30:00Z"))
        let late = made + 29 * 24 * 3600
        let fetched = await mailbox.refresh(target, unlocked: true, now: late)
        XCTAssertEqual(fetched, .updated)
        XCTAssertNotNil(store.copy(for: storeID, now: late))
        XCTAssertNil(store.copy(for: storeID, now: late + 24 * 3600))
    }

    /// A mailbox copy shows for its `maxAge` from when it was made, and the relay can't serve it
    /// again once that's past: one served a day short of it lasts one more day.
    func testAMailboxCopyShowsForItsMaxAgeFromWhenItWasMade() async throws {
        let made = try XCTUnwrap(AdminAPI.parseDate("2026-10-23T18:30:00Z"))
        let limit: TimeInterval = 7 * 24 * 3600
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"7\"", maxAge: Int(limit))
        let fetched = await mailbox.refresh(target, unlocked: true, now: made)
        XCTAssertEqual(fetched, .updated)
        XCTAssertEqual(store.stamp(for: storeID, now: made)?.maxAge, limit)
        XCTAssertNotNil(store.copy(for: storeID, now: made + limit - 1))
        XCTAssertNil(store.copy(for: storeID, now: made + limit))

        try setUpWithError()
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"7\"", maxAge: Int(limit))
        let late = await mailbox.refresh(target, unlocked: true, now: made + limit - 24 * 3600)
        XCTAssertEqual(late, .updated)
        XCTAssertNotNil(store.copy(for: storeID, now: made + limit - 1))
        XCTAssertNil(store.copy(for: storeID, now: made + limit), "more than one more day")
        let replayed = await mailbox.refresh(target, unlocked: true, now: made + limit)
        XCTAssertEqual(replayed, .refused)
    }

    /// A newer mailbox copy brings its own limit, longer or shorter than the one it replaces.
    func testANewerMailboxCopyReplacesTheLimit() async throws {
        let made = try XCTUnwrap(AdminAPI.parseDate("2026-10-23T18:30:00Z"))
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", maxAge: 86_400)
        _ = await mailbox.refresh(target, unlocked: true, now: made)
        XCTAssertEqual(store.stamp(for: storeID, now: made)?.maxAge, 86_400)
        try serveCopy(made: "2026-10-23T18:31:00Z", seq: 1761244260000, etag: "\"2\"")
        let longer = await mailbox.refresh(target, unlocked: true, now: made + 60)
        XCTAssertEqual(longer, .updated)
        XCTAssertNotNil(store.copy(for: storeID, now: made + 2 * 86_400))
        try serveCopy(made: "2026-10-23T18:32:00Z", seq: 1761244320000, etag: "\"3\"", maxAge: 86_400)
        let shorter = await mailbox.refresh(target, unlocked: true, now: made + 120)
        XCTAssertEqual(shorter, .updated)
        XCTAssertNil(store.copy(for: storeID, now: made + 120 + 86_400))
    }

    /// A mailbox copy whose `maxAge` can't be read is never shown, and the copy here stays. An
    /// `off` or `removed` naming any wipes the copy as one without it would.
    func testABadMaxAgeRefusesTheCopyAndARevocationIgnoresIt() async throws {
        _ = await mailbox.refresh(target, unlocked: true, now: now)
        for (index, bad) in ([0, -1, 1.5, "604800", true] as [Any]).enumerated() {
            try serveCopy(made: "2026-10-23T18:40:00Z", seq: 1761244800000 + index, etag: "\"b\(index)\"", maxAge: bad)
            let refused = await mailbox.refresh(target, unlocked: true, now: now)
            XCTAssertEqual(refused, .failed, "\(bad)")
            XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-23T18:30:00Z"), "\(bad)")
        }
        for (kind, outcome) in [("removed", Mailbox.Outcome.removed), ("off", .off)] {
            for bad in [0, "604800"] as [Any] {
                try setUpWithError()
                _ = await mailbox.refresh(target, unlocked: true, now: now)
                let record = try XCTUnwrap(vectors.manifests.first { $0.kind == kind })
                var plain = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(record.plain.utf8)) as? [String: Any])
                plain["maxAge"] = bad
                StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (200, ["ETag": "\"2\""],
                                                                            try seal(JSONSerialization.data(withJSONObject: plain), to: vectors.key().publicKey))
                let revoked = await mailbox.refresh(target, unlocked: true, now: now)
                XCTAssertEqual(revoked, outcome, "\(kind) \(bad)")
                XCTAssertNil(store.copy(for: storeID, now: now), "\(kind) \(bad)")
            }
        }
    }

    /// A copy staged while the iPhone is locked takes its limit when it's committed at the unlock.
    func testAStagedCopyTakesItsMaxAgeAtTheUnlock() async throws {
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"7\"", maxAge: 86_400)
        let locked = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(locked, .staged)
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target, now: now)
        XCTAssertEqual(unlocked, .updated)
        XCTAssertEqual(store.stamp(for: storeID, now: now)?.maxAge, 86_400)
    }

    /// A relay that sends a byte now and then, inside the session's timeout, is given up on
    /// at each object's ceiling, so the store's fetch slot comes free.
    func testADribblingRelayIsGivenUpOn() async throws {
        mailbox.objectWithin = .seconds(1)
        mailbox.bodyWithin = .seconds(2)
        defer { StubProtocol.dribbled = [] }
        StubProtocol.dribbled = ["/v1/box/m/\(vectors.device.slot)"]
        var start = ContinuousClock.now
        let manifest = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(manifest, .failed)
        XCTAssertLessThan(ContinuousClock.now - start, .seconds(4))
        StubProtocol.dribbled = ["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"]
        start = .now
        let body = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(body, .failed)
        XCTAssertGreaterThanOrEqual(ContinuousClock.now - start, .seconds(2), "a body gets its own, longer ceiling")
        XCTAssertLessThan(ContinuousClock.now - start, .seconds(5))
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// An `off` for the person this iPhone is, made before the copy here, as by a computer whose
    /// clock was set back since, still wipes it, by fetch and by a wake, which says first that it
    /// would: its `seq` alone orders it.
    func testAnOffMadeBeforeTheCopyHereStillWipesIt() async throws {
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        try serve("off")
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))

        try setUpWithError()
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        let record = try vectors.sealed("off")
        XCTAssertTrue(mailbox.ends(record, for: target), "a wake's closes the copy on screen first")
        let woken = await mailbox.revoke(record, for: target, now: now)
        XCTAssertEqual(woken, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// An `off` already taken, read again or replayed by a wake, leaves a copy that came direct
    /// since: its `seq` is spent.
    func testAnOffTakenAgainLeavesANewerDirectCopy() async throws {
        try serveOff(made: "2026-10-23T18:32:00Z", seq: 1761244320000, person: try vectors.person())
        let taken = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(taken, .off)
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        try serveOff(made: "2026-10-23T18:32:00Z", seq: 1761244320000, person: try vectors.person())
        let again = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(again, .unchanged, "a fetch's read again")
        XCTAssertEqual(bodyText(), vectors.body.plain)
        let record = try offRecord(for: try vectors.person())
        XCTAssertFalse(mailbox.ends(record, for: target), "a wake's leaves the copy on screen")
        let woken = await mailbox.revoke(record, for: target, now: now)
        XCTAssertEqual(woken, .unchanged)
        XCTAssertEqual(bodyText(), vectors.body.plain)
    }

    /// An `off` for someone other than the person this iPhone is at its computer, as after a
    /// move while it was away, wipes the copy here whatever its clock, by fetch and by a locked
    /// iPhone's wake, which says first that it would: the copy is the person's before.
    func testAnOffForSomeoneElseWipesTheCopyWhateverItsClock() async throws {
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        try serveOff(made: "2026-10-23T18:32:00Z", seq: 1761244320000, person: "guest:p-annie")
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))

        try setUpWithError()
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        let record = try offRecord(for: "guest:p-annie")
        XCTAssertTrue(mailbox.ends(record, for: target), "a wake's leaves the copy on screen")
        let woken = await mailbox.revoke(record, for: target, now: now)
        XCTAssertEqual(woken, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// An iPhone moved twice while it was away, from Sam to Annie and on to Riley, takes the
    /// `off` naming each, made before its copy, and holds no copy after: it is Sam's still, until
    /// a look says otherwise.
    func testAPhoneMovedTwiceWhileAwayTakesEachOff() async throws {
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        try serveOff(made: "2026-10-23T18:32:00Z", seq: 1761244320000, person: "guest:p-annie")
        let annie = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(annie, .off)
        try serveOff(made: "2026-10-23T18:20:00Z", seq: 1761244320001, person: "guest:p-riley")
        let riley = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(riley, .off)
        XCTAssertFalse(store.exists(storeID), "the copy outlived the moves")
        XCTAssertEqual(store.person(of: storeID), try vectors.person())
    }

    /// An `off` that names no one, as whoami reads no one, is a manifest this iPhone can't use,
    /// as one it can't decode: by fetch and by wake it fails, the copy and the ledger stay as
    /// they were, and a wake's leaves the copy on screen.
    func testAnOffNamingNoOneIsNotTaken() async throws {
        _ = await mailbox.refresh(target, unlocked: true, now: now)
        let noOne: [(String, Any?)] = [("no whoami", nil), ("a null whoami", NSNull()), ("an empty whoami", [String: Any]()),
                                       ("a userId that isn't a string", ["userId": 7]), ("an empty userId", ["userId": ""])]
        for (says, whoami) in noOne {
            try serveOff(made: "2026-10-23T18:45:00Z", seq: 1761244320000, person: nil, whoami: whoami)
            let fetched = await mailbox.refresh(target, unlocked: true, now: now)
            XCTAssertEqual(fetched, .failed, says)
            let record = try offRecord(for: nil, made: "2026-10-23T18:45:00Z", whoami: whoami)
            XCTAssertFalse(mailbox.ends(record, for: target), says)
            let woken = await mailbox.revoke(record, for: target, now: now)
            XCTAssertEqual(woken, .failed, says)
            XCTAssertEqual(bodyText(), vectors.body.plain, says)
        }
        try serveOff(made: "2026-10-23T18:45:00Z", seq: 1761244320000, person: try vectors.person())
        let named = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(named, .off, "the one naming no one moved the ledger")
    }

    /// A copy held while this iPhone is no one yet, as an invite's starter is (`names: false`),
    /// goes with an `off` made before it: it may be anyone's, so no clock keeps it.
    func testAnOffWipesACopyHeldBeforeThePhoneHasAPerson() async throws {
        try store.writeBody(Data(vectors.body.plain.utf8), hash: vectors.body.sha256, in: storeID)
        try store.commit(manifest: copyManifest(made: "2026-10-24T08:00:00Z"), fetched: now, for: storeID, names: false)
        XCTAssertNil(store.person(of: storeID))
        try serveOff(made: "2026-10-23T18:32:00Z", seq: 1761244320000, person: try vectors.person())
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A `removed` made before the copy here, as by a computer whose clock was set back since,
    /// still ends access, by fetch and by wake: its `seq` alone orders it.
    func testARemovedMadeBeforeTheCopyHereStillEndsAccess() async throws {
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        try serve("removed")
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .removed)
        XCTAssertNil(store.copy(for: storeID, now: now))

        try setUpWithError()
        try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID)
        let woken = await mailbox.revoke(try vectors.sealed("removed"), for: target, now: now)
        XCTAssertEqual(woken, .removed)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A newer copy without this iPhone's start page is never shown, and the copy here goes
    /// as an `off` takes it: the iPhone holds the newest its slot says, or nothing.
    func testANewerCopyWithoutTheStartPageDeletesTheCopyHere() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        try serveCopy(made: "2026-10-23T19:00:00Z", seq: 1761244200001, etag: "\"2\"", path: "/other")
        let startless = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(startless, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A copy without the start page older than the copy here by its `seq` changes nothing.
    func testAnOlderCopyWithoutTheStartPageChangesNothing() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        try serveCopy(made: "2026-10-23T18:00:00Z", seq: 1761244199999, etag: "\"0\"", path: "/other")
        let rolledBack = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(rolledBack, .refused)
        XCTAssertEqual(bodyText(), vectors.body.plain)
    }

    /// A copy without the start page for the person this iPhone is, made before their copy came
    /// direct, takes it as such an `off` does, by its `seq`. That spends the `seq`, so served
    /// again it takes no copy that came direct since.
    func testACopyWithoutTheStartPageMadeBeforeTheCopyHereDeletesTheCopyHere() async throws {
        look("guest:p-annie")
        let annie = try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID, person: "guest:p-annie")
        XCTAssertEqual(annie, .updated)
        try serveCopy(made: "2026-10-23T19:00:00Z", seq: 1761244200001, etag: "\"2\"", person: "guest:p-annie", path: "/other")
        let taken = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(taken, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))
        let again = try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID, person: "guest:p-annie")
        XCTAssertEqual(again, .updated)
        let twice = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(twice, .failed)
        XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-24T08:00:00Z"), "taken twice")
    }

    /// A copy without the start page for the person this iPhone was before a move, made before
    /// the new person's copy came direct at the look, takes it, as such an `off` does.
    func testACopyWithoutTheStartPageForAnotherPersonDeletesTheCopyHere() async throws {
        look("guest:p-annie")
        let annie = try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID, person: "guest:p-annie")
        XCTAssertEqual(annie, .updated)
        try serveCopy(made: "2026-10-23T19:00:00Z", seq: 1761244200001, etag: "\"2\"", path: "/other")
        let sams = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(sams, .off)
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// An iPhone whose start page isn't `/`, as for an app added by an address with a path: a
    /// newer copy with that page replaces the copy here, and one without it deletes it, though
    /// it holds `/`, which the computer counts as the start page. That is the cost when the page
    /// fails for a moment, as during a deploy: the next copy that has it is taken and shown.
    func testAStartPageElsewhereMissingFromANewerCopyDeletesTheCopyHere() async throws {
        target.start = "/recipes"
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", path: "/recipes")
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        try serveCopy(made: "2026-10-23T19:00:00Z", seq: 1761244200001, etag: "\"2\"", path: "/recipes")
        let newer = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(newer, .updated)
        XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-23T19:00:00Z"))
        try serveCopy(made: "2026-10-23T19:30:00Z", seq: 1761244200002, etag: "\"3\"")
        let startless = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(startless, .off)
        XCTAssertNil(store.copy(for: storeID, now: now), "the copy outlived its start page")
        try serveCopy(made: "2026-10-23T20:00:00Z", seq: 1761244200003, etag: "\"4\"", path: "/recipes")
        let back = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(back, .updated)
        let copy = try XCTUnwrap(store.copy(for: storeID, now: now))
        XCTAssertNotNil(copy.manifest.entry(for: "/recipes"))
        XCTAssertEqual(copy.manifest.made, AdminAPI.parseDate("2026-10-23T20:00:00Z"))
    }

    /// A copy made while its computer's clock ran ahead counts as made when it came: a mailbox
    /// copy made after that replaces it, and one made before it came still doesn't.
    func testACopyFromAheadOfThePhonesClockHoldsBackNoLaterCopy() async throws {
        let came = try XCTUnwrap(AdminAPI.parseDate("2026-10-23T18:00:00Z"))
        try await commitDirect(made: "2026-10-31T08:00:00Z", into: storeID, fetched: came)
        try serveCopy(made: "2026-10-23T17:59:00Z", seq: 1761244200001, etag: "\"2\"")
        let before = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(before, .unchanged, "made before it came")

        try setUpWithError()
        try await commitDirect(made: "2026-10-31T08:00:00Z", into: storeID, fetched: came)
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated, "the mailbox's, made at 18:30")
        XCTAssertEqual(store.copy(for: storeID, now: now)?.manifest.made, AdminAPI.parseDate("2026-10-23T18:30:00Z"))
    }

    /// A revocation after a copy from ahead of the phone's clock came is taken by its `seq`, by
    /// fetch and by wake, made before the copy came or after.
    func testARevocationAfterACopyFromAheadOfThePhonesClockApplies() async throws {
        let came = try XCTUnwrap(AdminAPI.parseDate("2026-10-23T18:00:00Z"))
        try await commitDirect(made: "2026-10-31T08:00:00Z", into: storeID, fetched: came)
        try serve("removed")
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .removed, "made at 18:31")
        XCTAssertNil(store.copy(for: storeID, now: now))

        try setUpWithError()
        try await commitDirect(made: "2026-10-31T08:00:00Z", into: storeID, fetched: came)
        let woken = await mailbox.revoke(try vectors.sealed("removed"), for: target, now: now)
        XCTAssertEqual(woken, .removed)

        try setUpWithError()
        try await commitDirect(made: "2026-10-31T08:00:00Z", into: storeID, fetched: came + 3600)
        let before = await mailbox.revoke(try vectors.sealed("off"), for: target, now: now)
        XCTAssertEqual(before, .off, "made before the copy came")
        XCTAssertNil(store.copy(for: storeID, now: now))
    }

    /// A copy made while its computer's clock ran ahead, staged while the iPhone was locked and
    /// taken at the unlock, goes with a newer `off` for the iPhone's own person made before that
    /// unlock, though the copy was made after it: its `seq` alone orders it.
    func testANewerOffWipesACopyFromAheadTakenAtTheUnlock() async throws {
        try serveCopy(made: "2026-10-24T10:00:00Z", seq: 1761244200001, etag: "\"2\"")
        let locked = await mailbox.refresh(target, unlocked: false, now: now)
        XCTAssertEqual(locked, .staged)
        let unlock = now.addingTimeInterval(3600)
        let staged = await mailbox.finishStaged(target, now: unlock)
        XCTAssertEqual(staged, .updated)
        try serveOff(made: "2026-10-24T08:30:00Z", seq: 1761244200002, person: try vectors.person())
        let off = await mailbox.refresh(target, unlocked: true, now: unlock)
        XCTAssertEqual(off, .off)
        XCTAssertNil(store.copy(for: storeID, now: unlock))
    }

    /// A claim of an app already here makes its push key anew, which its next registration
    /// carries, once its copy and what the mailbox staged for it are gone: from then on the
    /// connector's revocations reach only the new key's slot. A record sealed to the old key,
    /// as a wake held back since the owner removed the person brings, opens nowhere.
    @MainActor
    func testAClaimOfAnAppAlreadyHereWipesItsCopyBeforeItsNewKey() async throws {
        let (app, node) = try await guestPhone()
        let id = app.dataStoreID, copies: CopyStore = store, mailbox: Mailbox = mailbox
        let old = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        let oldTarget = try XCTUnwrap(MailboxRefresh.target(for: app))
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", to: old.publicKey)
        let fetched = await mailbox.refresh(oldTarget, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        try serveCopy(made: "2026-10-23T18:40:00Z", seq: 1761244200001, etag: "\"2\"", to: old.publicKey)
        let staged = await mailbox.refresh(oldTarget, unlocked: false, now: now)
        XCTAssertEqual(staged, .staged)
        var left: Bool?
        PushKeys.replacing = { _ in
            left = copies.exists(id) || mailbox.hasStaged(oldTarget)
            return true
        }
        defer { PushKeys.replacing = nil }

        try await claimAgain(app, through: node)
        XCTAssertEqual(left, false, "the copy was still here as its key was made anew")
        let fresh = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: false))
        XCTAssertNotEqual(fresh.rawRepresentation, old.rawRepresentation)
        XCTAssertFalse(store.exists(id))
        XCTAssertFalse(mailbox.hasStaged(oldTarget))
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let body = try XCTUnwrap(PushRegistration(defaults: defaults, directory: .throwaway(for: self)).due(app)?.body)
        XCTAssertEqual((try JSONSerialization.jsonObject(with: body) as? [String: Any])?["key"] as? String, PushKeys.publicKey(of: fresh))
        let record = try sealedRecord("removed", host: app.host, seq: 1761244200002, made: "2026-10-23T18:45:00Z", to: old.publicKey)
        let revoked = await mailbox.revoke(record, for: try XCTUnwrap(MailboxRefresh.target(for: app)), now: now)
        XCTAssertEqual(revoked, .failed, "sealed to the old key")
    }

    /// A mailbox fetch under the old key that would begin while a claim makes the key anew, as
    /// a look's would, never begins: the claim's wipe waits there for the fetch already under
    /// way, and one let in meanwhile would bring the old copy back after it.
    @MainActor
    func testAMailboxFetchUnderTheOldKeyBringsNoCopyBackAfterAClaim() async throws {
        let (app, node) = try await guestPhone()
        let id = app.dataStoreID
        let fetch = try heldFetch(of: app, unlocked: true)
        // A fetch under way that ends only once let go, so the claim waits inside its block.
        let holding = DispatchSemaphore(value: 0)
        let under = Task {
            await KeepWarmSession.fetch(for: id) {
                await withCheckedContinuation { done in DispatchQueue.global().async { _ = holding.wait(timeout: .now() + 20); done.resume() } }
            }
        }
        for _ in 0..<50 where KeepWarmSession.fetches[id] == nil { try await Task.sleep(for: .milliseconds(20)) }
        let claiming = Task { try await self.claimAgain(app, through: node) }
        for _ in 0..<50 where KeepWarmSession.fetches[id] != nil { try await Task.sleep(for: .milliseconds(20)) }
        let late = fetch.start()
        try await Task.sleep(for: .milliseconds(200))
        holding.signal()
        try await claiming.value
        // Its body, had it begun, comes only after the wipe.
        fetch.release.signal()
        let outcome = await late.value
        _ = await under.value
        XCTAssertNil(outcome, "a fetch began while the claim made the key anew")
        XCTAssertFalse(store.exists(id), "the old copy came back")
    }

    /// A mailbox fetch under the old key, already under way when a claim makes the key anew and
    /// past its last check for cancellation, ends before the claim deletes the copies: nothing
    /// it brings, the copy or, while locked, what it stages, comes after the wipe.
    @MainActor
    func testAMailboxFetchStartedBeforeTheBlockWritesNoCopyAfterTheWipe() async throws {
        for unlocked in [true, false] {
            try setUpWithError()
            let (app, node) = try await guestPhone()
            let id = app.dataStoreID, mailbox: Mailbox = mailbox, now = now
            let key = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
            try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"", to: key.publicKey)
            let target = try XCTUnwrap(MailboxRefresh.target(for: app))
            // Once let go it brings its copy, canceled or not.
            let asked = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
            let task = Task {
                await KeepWarmSession.fetch(for: id) {
                    await withCheckedContinuation { done in
                        DispatchQueue.global().async { asked.signal(); _ = release.wait(timeout: .now() + 20); done.resume() }
                    }
                    return await Task.detached { await mailbox.refresh(target, unlocked: unlocked, now: now) }.value
                }
            }
            try await waitFor(asked, "the fetch under way began")
            let claiming = Task { try await self.claimAgain(app, through: node) }
            let ended = await FirstResult<Bool>.ended(Task { _ = try? await claiming.value }) { try? await Task.sleep(for: .seconds(1)) }
            XCTAssertFalse(ended, "unlocked \(unlocked): the claim didn't wait for the fetch under way")
            release.signal()
            try await claiming.value
            let outcome = await task.value
            XCTAssertEqual(outcome, unlocked ? .updated : .staged, "unlocked \(unlocked): the fetch under way brought nothing")
            XCTAssertFalse(store.exists(id), "unlocked \(unlocked): a copy came in after the wipe")
            XCTAssertFalse(FileManager.default.fileExists(atPath: mailbox.staging.appendingPathComponent(id.uuidString).path),
                           "unlocked \(unlocked): something was staged after the wipe")
        }
    }

    /// A copy that would open while a claim's wipe waits for the fetch under way shows nothing:
    /// the copy is about to go under it.
    @MainActor
    func testACopyThatWouldOpenWhileAWipeWaitsShowsNothing() async throws {
        let (app, node) = try await guestPhone()
        let id = app.dataStoreID
        _ = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        // Fetched now: the page below opens the copy by the real clock (`KeepWarmSession.open`).
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: id, fetched: .now)
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let page = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        // A fetch under way that ends only once let go, so the claim's wipe waits for it.
        let asked = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        let under = Task {
            await KeepWarmSession.fetch(for: id) {
                await withCheckedContinuation { done in
                    DispatchQueue.global().async { asked.signal(); _ = release.wait(timeout: .now() + 20); done.resume() }
                }
            }
        }
        try await waitFor(asked, "the fetch under way began")
        let claiming = Task { try await self.claimAgain(app, through: node) }
        for _ in 0..<50 where KeepWarmSession.fetches[id] != nil { try await Task.sleep(for: .milliseconds(20)) }
        let made = await page.open(appName: app.name)
        XCTAssertNil(made, "a copy opened while the wipe waited")
        page.close()
        release.signal()
        try await claiming.value
        _ = await under.value
    }

    /// A copy on screen closes before a key made anew takes it, and only then, so the live
    /// page stays, and the app asks its computer for a new copy at once, as after a move
    /// (`KeepWarmSession.dropCopy`).
    @MainActor
    func testAWipeForANewKeyClosesTheCopyOnScreenAndBringsANewOne() async throws {
        let (app, node) = try await guestPhone()
        let id = app.dataStoreID
        var closed: [[UUID]] = []
        // Fetched now, not at the class's `now`: the page below reads the copy by the real
        // clock (`KeepWarmSession.open`).
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: id, fetched: .now)
        await KeepWarmSession.wipe([app], in: mailbox, close: { closed.append($0.map(\.id)) },
                                   makeSession: NodeManager.shared.copySession(for:)) {}
        XCTAssertEqual(closed, [], "the live page closed")
        XCTAssertFalse(store.exists(id))
        XCTAssertNotNil(KeepWarmSession.fetches[id], "no new copy was asked for")
        await KeepWarmSession.stopFetching(id)

        try await commitDirect(made: "2026-10-23T18:00:00Z", into: id, fetched: .now)
        let started = await node.front.ensureRunning()
        XCTAssertTrue(started)
        defer { node.front.stop() }
        let page = try XCTUnwrap(KeepWarmSession(app: app, node: node))
        let made = await page.open(appName: app.name)
        XCTAssertNotNil(made)
        await KeepWarmSession.wipe([app], in: mailbox, close: { apps in
            closed.append(apps.map(\.id))
            page.close()
        }, makeSession: NodeManager.shared.copySession(for:)) {}
        XCTAssertEqual(closed, [[app.id]], "the copy on screen stayed")
        XCTAssertFalse(store.exists(id))
        XCTAssertNotNil(KeepWarmSession.fetches[id], "no new copy was asked for once the copy closed")
    }

    /// A key made anew takes only the copies: the app keeps its data store, where its page keeps
    /// what it saved, and whom this iPhone was last taken for, which keeps anyone else's copy out.
    @MainActor
    func testANewKeyKeepsTheAppsDataStoreAndPerson() async throws {
        let (app, node) = try await guestPhone()
        let registry = try XCTUnwrap(GuestManager.shared.registry)
        _ = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: app.dataStoreID)
        _ = store.see(try vectors.person(), for: app.dataStoreID)
        try await claimAgain(app, through: node)
        XCTAssertFalse(store.exists(app.dataStoreID))
        XCTAssertEqual(registry.apps.first { $0.id == app.id }?.dataStoreID, app.dataStoreID)
        XCTAssertEqual(store.person(of: app.dataStoreID), try vectors.person())
    }

    /// Every app at a host shares its push key, so a key made anew takes the copy of each, not
    /// only the one claimed.
    @MainActor
    func testEveryAppAtTheHostLosesItsCopyWithTheHostsKey() async throws {
        let (app, node) = try await guestPhone()
        var twin = app
        twin.id = UUID()
        twin.dataStoreID = UUID()
        twin.slug = "pantry-two"
        addTeardownBlock { CopyStore.shared.remove(twin.dataStoreID) }
        addTeardownBlock { @MainActor in await KeepWarmSession.stopFetching(twin.dataStoreID) }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try SavedJSON.encode([app, twin], keeping: []).write(to: dir.appendingPathComponent("apps.json"))
        // The manager holds its registry weakly.
        let guests = GuestManager.shared, launcher = guests.registry, seeded = AppRegistry(directory: dir, session: { _ in nil })
        XCTAssertEqual(seeded.apps.count, 2)
        guests.registry = seeded
        defer { withExtendedLifetime(seeded) { guests.registry = launcher } }
        _ = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        for id in [app.dataStoreID, twin.dataStoreID] { try await commitDirect(made: "2026-10-23T18:00:00Z", into: id) }
        try await claimAgain(app, through: node)
        XCTAssertFalse(store.exists(app.dataStoreID))
        XCTAssertFalse(store.exists(twin.dataStoreID), "the other app's copy outlived the host's key")
    }

    /// A new key the Keychain won't take doesn't leave the old one: it goes with the copies, and
    /// the next registration makes another (`PushRegistration.due`).
    @MainActor
    func testANewKeyThatCantBeKeptLeavesNoCopyUnderAnyKey() async throws {
        let (app, node) = try await guestPhone()
        let old = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: app.dataStoreID)
        PushKeys.replacing = { _ in false }
        defer { PushKeys.replacing = nil }
        try await claimAgain(app, through: node)
        XCTAssertFalse(store.exists(app.dataStoreID))
        let made = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        XCTAssertNotEqual(made.rawRepresentation, old.rawRepresentation, "the old key stayed")
    }

    /// A saved key that won't open as a claim makes it anew still goes with the copies, as a
    /// key that opens does.
    @MainActor
    func testAKeyThatCantBeReadAtTheClaimStillGoesWithTheCopies() async throws {
        let (app, node) = try await guestPhone()
        _ = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: app.dataStoreID)
        var item: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: PushKeys.service,
                                   kSecAttrAccount as String: PushKeys.account(app.host)]
        if let group = PushKeys.accessGroup { item[kSecAttrAccessGroup as String] = group }
        XCTAssertEqual(SecItemUpdate(item as CFDictionary, [kSecValueData as String: Data([1])] as CFDictionary), errSecSuccess)
        XCTAssertNil(PushKeys.key(for: app.host, owner: false, create: false), "the key still opens")
        PushKeys.replacing = { _ in false }
        defer { PushKeys.replacing = nil }
        try await claimAgain(app, through: node)
        XCTAssertFalse(store.exists(app.dataStoreID), "the copy outlived its key")
        // The look after the claim may already have made the next key (`PushRegistration.due`).
        XCTAssertTrue(!PushKeys.saved(host: app.host) || PushKeys.key(for: app.host, owner: false, create: false) != nil,
                      "the key that won't open stayed")
    }

    /// Only a key made anew wipes: none goes as a key is first made, as it's relabeled (muted,
    /// or an owner's), at a registration that finds it, as at each launch, or as a starter's
    /// app registers. iOS's Keychain has no refusal that may pass: a read that fails finds no key.
    @MainActor
    func testARegistrationThatFindsItsKeyMakesNoWipe() async throws {
        let (app, _) = try await guestPhone()
        let registry = try XCTUnwrap(GuestManager.shared.registry)
        // Fetched now, so only a wipe, never the real clock's age, takes these copies.
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: app.dataStoreID, fetched: .now)
        let defaults = try XCTUnwrap(UserDefaults(suiteName: #function))
        defer { defaults.removePersistentDomain(forName: #function) }
        let registration = PushRegistration(defaults: defaults, directory: .throwaway(for: self))
        PushKeys.delete(host: app.host)
        XCTAssertNotNil(registration.due(app), "the key's first registration")
        _ = PushKeys.key(for: app.host, owner: true, muted: true, create: false)
        _ = PushKeys.key(for: app.host, owner: false, muted: false, create: false)
        XCTAssertNotNil(registration.due(app), "a registration that finds the key")
        let starterHost = "starter-\(UUID().uuidString.prefix(8).lowercased()).tailabc123.ts.net"
        addTeardownBlock { PushKeys.delete(host: starterHost) }
        let starter = try XCTUnwrap(registry.addShared(name: "Notes", host: starterHost, slug: "notes", membershipID: try XCTUnwrap(app.membershipID),
                                                       sharedBy: "Riley", dataStoreID: UUID(), starterExpires: .now + 3600, starterInvite: "i1"))
        addTeardownBlock { @MainActor in
            await registry.remove([starter.id])
            CopyStore.shared.remove(starter.dataStoreID)
        }
        try await commitDirect(made: "2026-10-23T18:00:00Z", into: starter.dataStoreID, fetched: .now)
        XCTAssertNotNil(registration.due(starter), "the starter's registration")
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertTrue(store.exists(app.dataStoreID), "a registration took the copy")
        XCTAssertTrue(store.exists(starter.dataStoreID), "a registration took the starter's copy")
    }

    /// A copy from the computer for the phone's person replaces the one here though made
    /// before it, as its current build: after a move, the connector may hand on the copy
    /// another of the new person's phones brought first. One for anyone else is refused until a
    /// whoami takes the phone for them, as one whose manifest answered before a move and lands
    /// after the whoami that told of it.
    func testACopyForAnotherPersonReplacesANewerOne() async throws {
        let annie = try await commitDirect(made: "2026-10-24T08:00:00Z", into: storeID, person: "guest:p-annie")
        XCTAssertEqual(annie, .updated)
        let older = try await commitDirect(made: "2026-10-24T07:00:00Z", into: storeID, person: "guest:p-annie")
        XCTAssertEqual(older, .updated)
        let stale = try await commitDirect(made: "2026-10-24T06:00:00Z", into: storeID)
        XCTAssertEqual(stale, .failed, "Sam's copy came in before a whoami took the phone for him")
        look(try vectors.person())
        let sam = try await commitDirect(made: "2026-10-24T06:00:00Z", into: storeID)
        XCTAssertEqual(sam, .updated)
        XCTAssertEqual(store.stamp(for: storeID, now: now)?.person, try vectors.person())
    }

    /// After a look takes this iPhone for someone else and drops the copy built for the person
    /// before, none of theirs comes in, though the relay still holds the one this iPhone took
    /// and, with the copy gone, neither its ETag nor its seq stops it: not from the mailbox,
    /// after a relaunch too. A look that takes the iPhone for them again lets theirs in.
    func testADroppedPersonsCopiesStayOut() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        look("guest:p-annie")
        _ = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertFalse(store.exists(storeID), "the mailbox brought the copy back")
        relaunch()
        _ = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertFalse(store.exists(storeID), "the mailbox brought the copy back after a relaunch")
        look(try vectors.person())
        let back = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(back, .updated, "taken for them again, the iPhone kept theirs out")
    }

    /// A move by mistake and back while the computer can't be reached: the look that took this
    /// iPhone for Annie dropped Sam's copy and brought hers. The relay can then serve Sam's copy
    /// made before that look, until the connector's next round replaces it, which can't be told
    /// from one made after a move back without the computer's clock: it doesn't come in, and
    /// Annie's goes too, lest it show to Sam. His comes in once a look takes the iPhone for him
    /// again.
    func testADroppedPersonsCopyComesInAtTheNextLook() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(fetched, .updated)
        look("guest:p-annie")
        try await commitDirect(made: "2026-10-23T19:00:00Z", into: storeID, person: "guest:p-annie")
        try serveCopy(made: "2026-10-23T18:45:00Z", seq: 1761244200001, etag: "\"2\"")
        let before = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(before, .refused)
        XCTAssertFalse(store.exists(storeID), "Sam's copy from before the move came in, or Annie's stayed")
        look(try vectors.person())
        let next = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(next, .updated)
        XCTAssertEqual(store.stamp(for: storeID, now: now)?.person, try vectors.person())
    }

    /// A move the mailbox finds first, as while Ovenlight is away: it refuses Annie's copy and
    /// takes Sam's with it. The look that then takes the iPhone for her, with no copy here to
    /// tell of the move, makes her copy's fetch due at once, and the fetch brings it.
    @MainActor
    func testALookAfterTheMailboxWipedTheCopyBringsTheNewPersons() async throws {
        let (app, node) = try await guestPhone()
        let sams = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(sams, .updated)
        try serveCopy(made: "2026-10-23T19:00:00Z", seq: 1761244200001, etag: "\"2\"", person: "guest:p-annie")
        let annies = await mailbox.refresh(target, unlocked: true, now: now)
        XCTAssertEqual(annies, .refused)
        XCTAssertFalse(store.exists(app.dataStoreID))
        answer(as: "guest:p-annie")
        await node.rediscover()
        try await dropRuns(for: app)
        XCTAssertEqual(store.person(of: app.dataStoreID), "guest:p-annie")
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the look asked for no copy of Annie's")
        // The fetch it made due, once its wait is over.
        await KeepWarmSession.stopFetching(app.dataStoreID)
        let fetched = try await commitDirect(made: "2026-10-23T19:05:00Z", into: app.dataStoreID, person: "guest:p-annie")
        XCTAssertEqual(fetched, .updated)
        XCTAssertEqual(store.copy(for: app.dataStoreID, now: now)?.manifest.person, "guest:p-annie")
    }

    /// A move by mistake and back, both whoamis heard before the drop the first started has
    /// run: the drop finds Sam's copy, his again, and keeps it, and still makes his fetch due.
    @MainActor
    func testADropThatFindsItsOwnPersonsCopyKeepsIt() async throws {
        let (app, node) = try await guestPhone()
        let sam = try vectors.person(), host = Discovery.normalizedHost(app.host)
        // Fetched an hour ago by the real clock, as the drop reads it: young, and not so recent that no fetch is due.
        try await commitDirect(made: "2026-10-23T19:00:00Z", into: app.dataStoreID, fetched: .now - 3600)
        node.onPersonID(host, "guest:p-annie", nil)
        node.onPersonID(host, sam, nil)
        try await dropRuns(for: app)
        XCTAssertEqual(store.stamp(for: app.dataStoreID)?.person, sam, "the drop took Sam's own copy")
        XCTAssertNotNil(KeepWarmSession.fetches[app.dataStoreID], "the drop made no fetch due")
    }

    /// Any order of what this iPhone hears of whom it is (the whoamis of looks and openings,
    /// copies from the computer and its 404s, mailbox copies and `off`s) through moves and
    /// moves back keeps the person's promises after every step, through the app's own node and
    /// store: only the person the computer last named, or with none yet the first copy's, has
    /// a copy here that opens (`CopyStore.person(of:)`); a mailbox copy for them comes in, and
    /// one for anyone else not yet taken leaves no copy here; and once the drop a change starts
    /// has run, no one else's copy is here and a fetch is due. An opening's whoami drops
    /// nothing until the main thread is free, as at the next step that waits on anything, so
    /// another person's copy is here meanwhile. Relaunches are the store's (it reads the person
    /// from disk), and a fetch through the node goes nowhere: the fetch steps stand for it.
    @MainActor
    func testAnyOrderOfWhatThePhoneHearsKeepsItsPerson() async throws {
        let people = [try vectors.person(), "guest:p-annie"]
        for seed in [UInt64(1), 2, 3] {
            try setUpWithError()
            let (app, node) = try await guestPhone()
            let id = app.dataStoreID
            let random = GKMersenneTwisterRandomSource(seed: seed)
            var who = people[0], expected: String?, dropping = false
            var clock = try XCTUnwrap(AdminAPI.parseDate("2026-10-23T18:30:00Z"))
            // The relay's object for this iPhone: Sam's copy, until a round.
            var slot: (person: String?, seq: Int) = (people[0], 1761244200000)
            var taken = 0
            for step in 0..<150 {
                clock += 60
                let context = "seed \(seed), step \(step)"
                let made = ISO8601DateFormatter().string(from: clock)
                let move = random.nextInt(upperBound: 8)
                // A drop runs once the main thread is free, before the work of any step that waits.
                if move >= 2 {
                    if dropping {
                        try await dropRuns(for: app)
                        XCTAssertNotNil(KeepWarmSession.fetches[id], "\(context): the person changed, and no fetch was due")
                        dropping = false
                    }
                    while KeepWarmSession.fetches[id] != nil { await KeepWarmSession.stopFetching(id) }
                }
                switch move {
                case 0:
                    who = people[1 - people.firstIndex(of: who)!]
                case 1:
                    // The connector's round: the off record or the person's copy, under a higher seq,
                    // each for the person it takes the iPhone for.
                    slot = (random.nextBool() ? nil : who, slot.seq + 1)
                    if let person = slot.person {
                        try serveCopy(made: made, seq: slot.seq, etag: "\"\(slot.seq)\"", person: person)
                    } else {
                        try serveOff(made: made, seq: slot.seq, person: who)
                    }
                case 2, 3:
                    answer(as: who)
                    dropping = expected.map { $0 != who } ?? false
                    if move == 2 {
                        await node.rediscover()
                    } else {
                        _ = await node.canReach(app)
                    }
                    expected = who
                case 4:
                    // Nothing but the drop.
                    break
                case 5:
                    let outcome = try await commitDirect(made: made, into: id, fetched: clock, person: who)
                    XCTAssertEqual(outcome, expected == nil || expected == who ? .updated : .failed, context)
                    if expected == nil { expected = who }
                case 6:
                    StubProtocol.answers["/__ovenlight/copy"] = (404, [:], Data(#"{"code":"not_found"}"#.utf8))
                    _ = await CopyFetcher.refresh(host: host, start: "/", storeID: id, session: StubProtocol.session(), store: store, now: clock)
                    XCTAssertFalse(store.exists(id), context)
                default:
                    let record = expected
                    let outcome = await mailbox.refresh(target, unlocked: true, now: clock)
                    if [.updated, .off, .unchanged].contains(outcome) { taken = slot.seq }
                    if outcome == .updated, record == nil { expected = slot.person }
                    if let person = slot.person, record == nil || person == record {
                        XCTAssert([.updated, .unchanged].contains(outcome), "\(context): a copy for the iPhone's person didn't come in")
                    } else if slot.person != nil, slot.seq > taken {
                        XCTAssertEqual(outcome, .refused, context)
                        XCTAssertFalse(store.exists(id), "\(context): a copy stayed though the mailbox brought another person's")
                    }
                }
                XCTAssertEqual(store.person(of: id), expected, "\(context): the iPhone's person")
                if let copy = store.copy(for: id, now: clock) {
                    XCTAssertEqual(copy.manifest.person, expected, "\(context): a copy opens for someone else")
                }
                if !dropping, let stamp = store.stamp(for: id, now: clock) {
                    XCTAssertEqual(stamp.person, expected, "\(context): a copy here for someone else, its drop run")
                }
            }
            while KeepWarmSession.fetches[id] != nil { await KeepWarmSession.stopFetching(id) }
        }
    }

    /// What a look whose whoami takes this iPhone for `person` leaves the store, as its record
    /// and the drop it starts (`KeepWarmSession.dropCopy`), for tests of the store alone.
    private func look(_ person: String) {
        store.see(person, for: storeID)
        if let stamp = store.readStamp(for: storeID, now: now), stamp.person != person { store.remove(storeID) }
    }

    /// Ovenlight starting again: the store and the mailbox read what's on disk.
    private func relaunch() {
        let root = store.root.deletingLastPathComponent()
        store = CopyStore(root: store.root)
        mailbox = Mailbox(relay: relay, session: StubProtocol.session(), store: store,
                          ledger: MailboxLedger(file: root.appendingPathComponent("mailbox.json")), staging: root.appendingPathComponent("staged"))
    }

    /// A guest's app with its membership and node, up and answering, with the mailbox over
    /// the app's own store (`CopyStore.shared`), which `store` and `target` then name, its
    /// slot holding Sam's copy. The node's whoami answers as `answer(as:)` says.
    @MainActor
    private func guestPhone() async throws -> (WebApp, MembershipNode) {
        let registry = try XCTUnwrap(GuestManager.shared.registry, "the test host's launcher set it")
        let nodes = NodeManager.shared
        // A host of its own each time, as the look registers for the app's notifications.
        let host = "pantry-\(UUID().uuidString.prefix(8).lowercased()).tailabc123.ts.net"
        addTeardownBlock { PushKeys.delete(host: host) }
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-1", owner: "Riley",
                                app: "pantry", invite: UUID().uuidString, host: host, name: "Pantry", to: "Sam")
        let membership = Membership(invite: invite)
        nodes.memberships.upsert(membership)
        addTeardownBlock { @MainActor in await GuestManager.shared.leave(membership.id) }
        let node = try XCTUnwrap(nodes.guests[membership.id])
        let app = try XCTUnwrap(registry.addShared(name: "Pantry", host: host, slug: "pantry", membershipID: membership.id, sharedBy: "Riley"))
        addTeardownBlock { CopyStore.shared.remove(app.dataStoreID) }
        let (apps, openApp) = (nodes.appsForCopies, nodes.openApp)
        addTeardownBlock { @MainActor in (nodes.appsForCopies, nodes.openApp) = (apps, openApp) }
        nodes.appsForCopies = { [app] }
        nodes.openApp = { nil }
        addTeardownBlock { @MainActor in await KeepWarmSession.stopFetching(app.dataStoreID) }
        node.pretend(readyWith: StubProtocol.session(), answering: [host: true])
        let root = store.root.deletingLastPathComponent()
        store = .shared
        mailbox = Mailbox(relay: relay, session: StubProtocol.session(), store: store,
                          ledger: MailboxLedger(file: root.appendingPathComponent("mailbox.json")), staging: root.appendingPathComponent("staged"))
        target = Mailbox.Target(host: host, storeID: app.dataStoreID, start: "/", key: try vectors.key())
        try serveCopy(made: "2026-10-23T18:30:00Z", seq: 1761244200000, etag: "\"1\"")
        return (app, node)
    }

    /// A fresh invite's claim of `app`, already here, landing as its join ends
    /// (`GuestManager.claimed`), with the mailbox over the app's store.
    @MainActor
    private func claimAgain(_ app: WebApp, through node: MembershipNode) async throws {
        let guests = GuestManager.shared, membershipID = try XCTUnwrap(app.membershipID)
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: "tskey-2", owner: "Riley",
                                app: "pantry", invite: UUID().uuidString, host: app.host, name: "Pantry", to: "Sam")
        NodeManager.shared.memberships.update(membershipID) { $0.pendingClaims.append(PendingClaim(invite: invite)) }
        let launcher = guests.mailbox
        guests.mailbox = mailbox
        defer { guests.mailbox = launcher }
        await guests.claimed(invite.invite, in: membershipID, ClaimResponse(app: "pantry", appName: "Pantry", owner: "Riley"), node: node)
        XCTAssertEqual(NodeManager.shared.memberships[membershipID]?.pendingClaims, [], "the claim is still waiting")
    }

    /// The `seq` these tests' revocations carry unless given: after the copy's.
    private let revocationSeq: Int64 = 1761244320000

    /// A guest's app at a host of its own, the launcher's only one for the test, with its push
    /// key, whose public half is returned. `target` then names it, so the copies served are its.
    /// A `registered` one is in the launcher's list under a membership of its own with no claim
    /// waiting, as `testAWakesRecordFindsItsApp` sets one up, so a `removed` ends access to it.
    @MainActor
    private func wakingApp(registered: Bool = false) async throws -> (WebApp, Curve25519.KeyAgreement.PublicKey) {
        let host = "wake-\(UUID().uuidString.prefix(8).lowercased()).tailabc123.ts.net"
        var shared = WebApp(name: "Chores", startURL: URL(string: "https://\(host)/")!)
        shared.membershipID = "m1"
        if registered {
            let guests = GuestManager.shared, registry = try XCTUnwrap(guests.registry, "the test host's launcher set it")
            NetworkPath.shared.pretend(satisfied: false)
            let invite = InviteLink(control: URL(string: "http://127.0.0.1:9")!, key: "tskey-1", owner: "Riley", app: "chores",
                                    invite: UUID().uuidString, host: host, name: "Chores", to: "Sam")
            await guests.accept(invite)
            let membershipID = try XCTUnwrap(guests.membershipID(for: invite))
            addTeardownBlock { @MainActor in
                guests.notice = nil
                await NodeManager.shared.removeGuest(membershipID)
                NetworkPath.shared.pretend(satisfied: true)
            }
            shared = try XCTUnwrap(registry.addShared(name: "Chores", host: host, slug: "chores", membershipID: membershipID, sharedBy: "Riley"))
            await guests.cancel(invite)
        }
        let app = shared, id = app.dataStoreID
        let launcher = MailboxRefresh.apps
        MailboxRefresh.apps = { [app] }
        addTeardownBlock { @MainActor in
            MailboxRefresh.apps = launcher
            PushKeys.delete(host: host)
            await KeepWarmSession.stopFetching(id)
        }
        let key = try XCTUnwrap(PushKeys.key(for: host, owner: false, create: true))
        target = try XCTUnwrap(MailboxRefresh.target(for: app))
        return (app, key.publicKey)
    }

    /// A wake's `kind` record for the app `target` names, under `seq`, sealed to `key`.
    private func revocation(_ kind: String, seq: Int64? = nil, to key: Curve25519.KeyAgreement.PublicKey) throws -> Data {
        try sealedRecord(kind, host: target.host, seq: Int(seq ?? revocationSeq), made: "2026-10-23T18:45:00Z", to: key,
                         person: kind == "off" ? vectors.person() : nil)
    }

    /// The `seq` the ledger holds for `target`.
    private func ledgerSeq() -> Int64? { mailbox.ledger.read()?[target.slot]?.seq }

    /// The relay's wake with `record` (`MailboxRefresh.wake`), into this test's mailbox: once the
    /// wake has ended `app`'s fetch under way, or after a second, `release` lets that fetch go,
    /// canceled or not. Says how the wake went, and its revocation.
    @MainActor
    private func wake(_ record: Data, releasing release: DispatchSemaphore?, for app: WebApp) async throws
        -> (UIBackgroundFetchResult, Mailbox.Outcome?) {
        let mailbox: Mailbox = mailbox, revoked = FirstResult<Mailbox.Outcome?>()
        let waking = Task {
            await MailboxRefresh.wake(record, within: .seconds(10)) {
                let outcome = await MailboxRefresh.revoke($0, mailbox: mailbox)
                revoked.offer(outcome)
                return outcome
            }
        }
        for _ in 0..<50 where KeepWarmSession.fetches[app.dataStoreID]?.isCancelled == false { try await Task.sleep(for: .milliseconds(20)) }
        release?.signal()
        let woke = try await value(of: waking, "the wake")
        let outcome = try await value(of: Task { await revoked.value }, "the revocation")
        return (woke, outcome)
    }

    /// Holds each body request until `release`: `asked` says when one waits.
    private func heldBodies() -> (asked: DispatchSemaphore, release: DispatchSemaphore) {
        let asked = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        StubProtocol.onRequest = { if $0.url?.path.hasPrefix("/v1/box/c/") == true { asked.signal(); _ = release.wait(timeout: .now() + 20) } }
        addTeardownBlock { StubProtocol.onRequest = nil }
        return (asked, release)
    }

    /// Mailbox fetches of `app`'s copy made at `made` under `seq`, sealed to its key as it is
    /// now, as `MailboxRefresh.fetch` runs one, each started by `start` and held at its body
    /// until `release`: `asked` says when one is asked for.
    @MainActor
    private func heldFetch(of app: WebApp, unlocked: Bool, made: String = "2026-10-23T18:30:00Z", seq: Int = 1761244200000) throws
        -> (start: () -> Task<Mailbox.Outcome?, Never>, asked: DispatchSemaphore, release: DispatchSemaphore) {
        let key = try XCTUnwrap(PushKeys.key(for: app.host, owner: false, create: true))
        try serveCopy(made: made, seq: seq, etag: "\"1\"", to: key.publicKey)
        let target = try XCTUnwrap(MailboxRefresh.target(for: app))
        let (asked, release) = heldBodies()
        let mailbox: Mailbox = mailbox, now = now
        return ({ Task { await KeepWarmSession.fetch(for: app.dataStoreID) { await mailbox.refresh(target, unlocked: unlocked, now: now) } } }, asked, release)
    }

    /// `task`'s value, failing the test once 30 seconds pass without it.
    private func value<T: Sendable>(of task: Task<T, Never>, _ what: String) async throws -> T {
        guard await FirstResult<Bool>.ended(Task { _ = await task.value }, orAfter: { try? await Task.sleep(for: .seconds(30)) }) else {
            XCTFail("\(what) didn't end within 30 seconds")
            throw XCTestError(.timeoutWhileWaiting)
        }
        return await task.value
    }

    /// Waits up to five seconds for `semaphore`.
    private func waitFor(_ semaphore: DispatchSemaphore, _ message: String) async throws {
        var waited = 0
        while semaphore.wait(timeout: .now()) == .timedOut, waited < 50 {
            waited += 1
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTAssertLessThan(waited, 50, message)
    }

    /// The computer's whoami takes this iPhone for `person`.
    private func answer(as person: String) {
        StubProtocol.answers["/__ovenlight/whoami"] = (200, [:], Data(#"{"role":"guest","user":"Sam","userId":"\#(person)"}"#.utf8))
    }

    /// Waits for the drop a whoami that changed whom this iPhone is started, which runs once the
    /// main thread is free, up to the fetch it makes due (`KeepWarmSession.dropCopy`).
    @MainActor
    private func dropRuns(for app: WebApp) async throws {
        for _ in 0..<100 where KeepWarmSession.fetches[app.dataStoreID] == nil { try await Task.sleep(for: .milliseconds(10)) }
    }

    /// An `off` record for `person` (none for nil), made at `made`, under `seq`, sealed to this
    /// iPhone's key: the vectors' unless given.
    private func offRecord(for person: String?, made: String = "2026-10-23T18:32:00Z", seq: Int = 1761244320000, whoami: Any? = nil) throws -> Data {
        try sealedRecord("off", host: target.host, seq: seq, made: made, to: vectors.key().publicKey, person: person, whoami: whoami)
    }

    /// Serves an `off` record for `person` (none for nil), or with `whoami` as given, made at
    /// `made`, under `seq`, sealed to this iPhone's key.
    private func serveOff(made: String, seq: Int, person: String?, whoami: Any? = nil) throws {
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (200, ["ETag": "\"\(seq)\""], try offRecord(for: person, made: made, seq: seq, whoami: whoami))
    }

    /// Serves the vectors' copy as its computer would make it at `made`, under `seq`, sealed
    /// to `recipient` (this iPhone's key in the vectors unless given), built for `person` (the
    /// vectors' unless given), its one page at `path`.
    private func serveCopy(made: String, seq: Int, etag: String, person: String? = nil, path: String = "/",
                           to recipient: Curve25519.KeyAgreement.PublicKey? = nil, maxAge: Any? = nil) throws {
        let copy = try XCTUnwrap(vectors.manifests.first { $0.kind == "copy" })
        var plain = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(copy.plain.utf8)) as? [String: Any])
        plain["host"] = target.host
        plain["made"] = made
        plain["seq"] = seq
        plain["maxAge"] = maxAge
        plain["entries"] = (plain["entries"] as? [[String: Any]])?.map { $0.merging(["path": path]) { $1 } }
        if let person, var whoami = plain["whoami"] as? [String: Any] {
            whoami["userId"] = person
            plain["whoami"] = whoami
        }
        let recipient = try recipient ?? vectors.key().publicKey
        StubProtocol.answers["/v1/box/m/\(MailboxSeal.slot(for: recipient))"] = (200, ["ETag": etag],
                                                                                 try seal(JSONSerialization.data(withJSONObject: plain), to: recipient))
    }

    /// A copy brought from the computer (`CopyFetcher`), made at `made`, which came at `fetched`
    /// (`now` unless given), built for `person` (the mailbox copy's unless given).
    @discardableResult
    private func commitDirect(made: String, into storeID: UUID, fetched: Date? = nil, person: String? = nil,
                              in copies: CopyStore? = nil) async throws -> CopyFetcher.Outcome {
        StubProtocol.answers["/__ovenlight/copy"] = (200, [:], try copyManifest(made: made, person: person))
        StubProtocol.answers["/__ovenlight/copy/\(vectors.body.sha256)"] = (200, [:], Data(vectors.body.plain.utf8))
        return await CopyFetcher.refresh(host: host, start: "/", storeID: storeID, session: StubProtocol.session(), store: copies ?? store, now: fetched ?? now)
    }

    /// The vectors' copy as its computer serves it, made at `made`, for `person` (the vectors' unless given).
    private func copyManifest(made: String, person: String? = nil) throws -> Data {
        try JSONSerialization.data(withJSONObject: [
            "version": 1, "made": made, "whoami": ["userId": try person ?? vectors.person()],
            "entries": [["path": "/", "status": 200, "headers": [:], "body": vectors.body.sha256, "size": Data(vectors.body.plain.utf8).count]],
        ])
    }

    /// An invite's starter copy opens in a store of its own, only when the link's key signed it.
    func testOpensAStarterOnlyWhenSigned() async throws {
        let starter = vectors.starter
        var invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: starter.authKey, owner: "Riley",
                                app: "chores", invite: starter.invite, host: host, name: "Chores", to: "Sam", sign: starter.signingKey)
        func claim(registered: Bool? = true) -> PendingClaim {
            PendingClaim(invite: invite, registeredNode: registered)
        }
        StubProtocol.answers["/v1/box/s/\(starter.name)"] = (200, [:], try XCTUnwrap(Data(base64Encoded: starter.forged)))
        let forged = await mailbox.openStarter(for: claim(), now: now)
        XCTAssertNil(forged)
        StubProtocol.answers["/v1/box/s/\(starter.name)"] = (200, [:], try XCTUnwrap(Data(base64Encoded: starter.object)))
        let unregistered = await mailbox.openStarter(for: claim(registered: nil), now: now)
        XCTAssertNil(unregistered, "a link whose key didn't register the node, for a network already joined")
        let opened = try await XCTUnwrapAsync(await mailbox.openStarter(for: claim(), now: now))
        XCTAssertEqual(opened.expires, AdminAPI.parseDate("2026-10-30T19:30:00Z"))
        XCTAssertEqual(store.copy(for: opened.storeID, now: now)?.manifest.entries.map(\.path), ["/"])
        XCTAssertNil(store.person(of: opened.storeID), "the starter's invite doesn't name the person: the first whoami does")
        let expired = await mailbox.openStarter(for: claim(), now: opened.expires + 1)
        XCTAssertNil(expired, "past its expiry")
        invite.sign = nil
        let unsigned = await mailbox.openStarter(for: claim(), now: now)
        XCTAssertNil(unsigned, "a link without a signing key")
        invite = InviteLink(control: invite.control, key: starter.authKey2, owner: "Riley", app: "chores", invite: starter.invite2,
                            host: host, name: "Chores", to: "Sam", sign: starter.signingKey)
        let second = MailboxSeal.Starter(authKey: starter.authKey2, host: host)
        StubProtocol.answers["/v1/box/s/\(second.name)"] = (200, [:], try XCTUnwrap(Data(base64Encoded: starter.resealed)))
        let resealed = await mailbox.openStarter(for: claim(), now: now)
        XCTAssertNil(resealed, "another invite's starter, sealed again under this one's key")
    }

    /// A starter ages from when its computer made it, as a mailbox copy does, so a relay
    /// serving an old one can't stretch it past a copy's age, and is due for a fresh copy at once.
    func testAStarterAgesFromWhenItWasMade() async throws {
        let starter = vectors.starter
        let keys = MailboxSeal.Starter(authKey: starter.authKey, host: host)
        let signer = Curve25519.Signing.PrivateKey()
        let invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: starter.authKey, owner: "Riley",
                                app: "chores", invite: starter.invite, host: host, name: "Chores", to: "Sam",
                                sign: MailboxSeal.name(signer.publicKey.rawRepresentation))
        func open(made: Date) async throws -> Mailbox.Starter? {
            var fields = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(starter.plain.utf8)) as? [String: Any])
            fields["made"] = ISO8601DateFormatter().string(from: made)
            let remade = try JSONSerialization.data(withJSONObject: fields)
            let sealed = try XCTUnwrap(AES.GCM.seal(try signer.signature(for: remade) + remade, using: keys.key).combined)
            StubProtocol.answers["/v1/box/s/\(starter.name)"] = (200, [:], sealed)
            return await mailbox.openStarter(for: PendingClaim(invite: invite, registeredNode: true), now: now)
        }
        let old = try await open(made: now - 31 * 24 * 3600)
        XCTAssertNil(old, "made 31 days ago")
        let fresh = try await XCTUnwrapAsync(try await open(made: now))
        XCTAssertNotNil(store.copy(for: fresh.storeID, now: now))
        let stamp = try XCTUnwrap(store.stamp(for: fresh.storeID, now: now))
        XCTAssertGreaterThanOrEqual(now.timeIntervalSince(stamp.fetched), KeepWarm.refreshInterval, "due at once")
    }

    /// The mailbox simulator's traces (connector/testdata/mailbox/traces.json, which its
    /// TestMailboxSimulatorTraces keeps current, and which says what they cover): each phone's
    /// slot reads, wakes and opens, replayed through the real Mailbox and CopyStore on the
    /// trace's clock, leave after every step what the simulator's model of the phones holds.
    func testReplaysTheSimulatorsTraces() async throws {
        struct Trace: Decodable {
            struct Step: Decodable {
                struct Held: Decodable {
                    var person: String?
                    var made: Date?
                    var fetched: Date?
                    var whoami: String?
                    var seq: Int64
                    var stored: Bool
                    /// The copy's limit in seconds, absent at 30 days.
                    var maxAge: Int64?
                }
                var now: Date
                var kind: String
                var manifest: Int?
                var person: String?
                var branch: String
                var held: Held
            }
            var seed: Int64
            var phone: String
            var host: String
            var start: String
            var manifests: [String]
            var bodies: [String: Data]?
            var steps: [Step]
        }
        func seconds(_ date: Date?) -> String { date.map { String(Int64(floor($0.timeIntervalSince1970))) } ?? "none" }
        func state(person: String?, made: Date?, fetched: Date?, maxAge: TimeInterval?, whoami: String?, seq: Int64, stored: Bool) -> String {
            "copy \(person ?? "none") made \(seconds(made)) fetched \(seconds(fetched)) for \(maxAge.map { String(Int64($0)) } ?? "none"), "
                + "taken for \(whoami ?? "no one"), seq \(seq) \(stored ? "stored" : "unstored")"
        }
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("connector/testdata/mailbox/traces.json")
        let traces = try AdminAPI.decoder.decode([Trace].self, from: Data(contentsOf: file))
        XCTAssertFalse(traces.isEmpty)
        for trace in traces {
            let root = FileManager.default.temporaryDirectory.appendingPathComponent("replay-\(UUID().uuidString)", isDirectory: true)
            defer { try? FileManager.default.removeItem(at: root) }
            let store = CopyStore(root: root.appendingPathComponent("copies"))
            let ledger = MailboxLedger(file: root.appendingPathComponent("mailbox.json"))
            let mailbox = Mailbox(relay: relay, session: StubProtocol.session(), store: store, ledger: ledger,
                                  staging: root.appendingPathComponent("staged"))
            let key = Curve25519.KeyAgreement.PrivateKey()
            let target = Mailbox.Target(host: trace.host, storeID: UUID(), start: trace.start, key: key)
            StubProtocol.answers = Dictionary(uniqueKeysWithValues: (trace.bodies ?? [:]).map { ("/v1/box/c/\($0.key)", (200, [:], $0.value)) })
            for (index, step) in trace.steps.enumerated() {
                let sealed = try step.manifest.map { try seal(Data(trace.manifests[$0].utf8), to: key.publicKey) }
                // A copy at its limit ages out first, as the app's next look at it would have it.
                _ = store.copy(for: target.storeID, now: step.now)
                switch step.kind {
                case "opens":
                    // onPersonID's `see`, then KeepWarmSession.dropCopy's rule when it says the person changed.
                    if store.see(try XCTUnwrap(step.person), for: target.storeID),
                       store.stamp(for: target.storeID, now: step.now)?.person != store.person(of: target.storeID) {
                        store.remove(target.storeID)
                    }
                case "read":
                    StubProtocol.answers["/v1/box/m/\(target.slot)"] = sealed.map { (200, [:], $0) } ?? (404, [:], Data())
                    _ = await mailbox.refresh(target, unlocked: true, now: step.now)
                default:
                    _ = await mailbox.revoke(try XCTUnwrap(sealed), for: target, now: step.now)
                }
                let stamp = store.stamp(for: target.storeID, now: step.now), record = ledger.read()?[target.slot]
                let held = step.held
                XCTAssertEqual(state(person: stamp?.person, made: stamp?.made, fetched: stamp?.fetched, maxAge: stamp?.maxAge,
                                     whoami: store.person(of: target.storeID), seq: record?.seq ?? 0, stored: record?.store != nil),
                               state(person: held.person, made: held.made, fetched: held.fetched,
                                     maxAge: held.made == nil ? nil : held.maxAge.map(TimeInterval.init) ?? CopyStore.maxAge,
                                     whoami: held.whoami, seq: held.seq, stored: held.stored),
                               "seed \(trace.seed), phone \(trace.phone), step \(index) (\(step.kind): \(step.branch))")
            }
        }
    }
}

private func XCTUnwrapAsync<T>(_ value: @autoclosure () async throws -> T?, file: StaticString = #filePath, line: UInt = #line) async throws -> T {
    let value = try await value()
    return try XCTUnwrap(value, file: file, line: line)
}

final class PilotLightCountTests: XCTestCase {
    /// A claim says how long it waited for the computer: from a minute up, at most 8 days.
    func testAClaimSaysHowLongItWaited() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        XCTAssertNil(Claim.waited(since: now - 59, now: now))
        XCTAssertEqual(Claim.waited(since: now - 600, now: now), 600)
        XCTAssertEqual(Claim.waited(since: now - 30 * 24 * 3600, now: now), 8 * 24 * 3600)
        XCTAssertNil(Claim.waited(since: now + 600, now: now), "a clock set back")
        let invite = InviteLink(control: URL(string: "https://c.example")!, key: "tskey-1", owner: "R", app: "a", invite: "i",
                                host: host, name: "E", to: "")
        let body = try XCTUnwrap(Claim.request(for: invite, at: host, waited: 600).httpBody)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: body) as? [String: AnyHashable], ["key": "tskey-1", "waited": 600])
    }

    /// Missing and old copies ride with the next registration, and a 200 clears what it took.
    func testMissesRideWithTheRegistration() throws {
        let misses = CopyMisses(directory: .throwaway(for: self))
        XCTAssertNil(misses.counts(for: host))
        misses.note(.none, for: host)
        misses.note(.none, for: host.uppercased())
        misses.note(.old, for: host)
        let counts = try XCTUnwrap(misses.counts(for: host))
        XCTAssertEqual(counts, CopyMisses.Counts(none: 2, old: 1))
        let body = PushRegistration.body(PushRegistration.body(key: "k", to: nil, alerts: true, sleep: true), misses: counts)
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
        XCTAssertEqual(fields["misses"] as? [String: Int], ["none": 2, "old": 1])
        XCTAssertEqual(fields["key"] as? String, "k")
        misses.note(.old, for: host) // while the registration was on its way
        misses.clear(counts, for: host)
        XCTAssertEqual(misses.counts(for: host), CopyMisses.Counts(none: 0, old: 1))
        misses.clear(CopyMisses.Counts(none: 0, old: 1), for: host)
        XCTAssertNil(misses.counts(for: host))
    }
}

extension XCTestCase {
    /// Waits out the test host's launch read of StoreKit (`PilotLightStore.start`) by reading once
    /// more, since refreshes take turns. Until a read lands, `readOnce` is false and a computer's
    /// purchase offers `.statusUnread`, so every class that uses the shared store calls this in its
    /// setUp. A store a test makes itself, and the static `PilotLightStore.offer(read:)`, still
    /// show the unread state.
    @MainActor
    func awaitStoreKitRead() async {
        await PilotLightStore.shared.refresh(handingOff: false)
    }
}

final class PilotLightActivationTests: XCTestCase {
    override func setUp() async throws {
        try await super.setUp()
        await awaitStoreKitRead()
    }

    /// The title the test shows, as `sendIfDue` seals it from the store's computers.
    @MainActor
    private func shownTitle(_ computers: [String: PilotLightStore.Computer]) throws -> String? {
        let store = PilotLightStore.shared
        try XCTSkipIf(store.coverage != .none, "this run holds a purchase")
        addTeardownBlock { @MainActor in store.ownerForgotten() }
        store.took(computers, proof: "apple:jws", asked: store.alertAnswers)
        let own = Curve25519.KeyAgreement.PrivateKey(), now = Date(timeIntervalSince1970: 1_800_000_000)
        let sealed = try PilotLightTest.seal(PilotLightTest.message(title: PilotLightTest.title(computerHasIt: store.computerHasIt), now: now), to: own.publicKey)
        let message = try XCTUnwrap(PushRendering.open(sealed, keys: [PushKeys.AppKey(account: PushKeys.account(PushKeys.selfHost), owner: false, key: own)]))
        return PushPresentation.of(message, now: now, seenBefore: false)?.title
    }

    private func status(active: Bool) throws -> PilotLightStore.Computer {
        .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": active, "apps": []])))
    }

    /// The test says Pilot Light is on when a computer has taken the purchase by the time it goes.
    @MainActor
    func testTheTestSaysPilotLightIsOnOnceAComputerHasThePurchase() throws {
        XCTAssertEqual(try shownTitle(["a": try status(active: true), "b": .tooOld(.itself)]), "Pilot Light is on")
    }

    /// Before any computer has it, asleep, too old or not yet handed it, the test says only that
    /// the owner subscribed.
    @MainActor
    func testTheTestSaysYoureSubscribedWhileNoComputerHasThePurchase() throws {
        XCTAssertEqual(try shownTitle(["a": try status(active: false), "b": .tooOld(.install)]), "You’re subscribed to Pilot Light")
    }

    /// The test after a purchase opens only with this iPhone's own key: no connector holds it.
    func testTheTestOpensOnlyWithTheSelfKey() throws {
        let own = Curve25519.KeyAgreement.PrivateKey(), app = Curve25519.KeyAgreement.PrivateKey()
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let sealed = try PilotLightTest.seal(PilotLightTest.message(id: "AAECAwQFBgcICQoLDA0ODw", now: now), to: own.publicKey)
        XCTAssertLessThanOrEqual(sealed.count, 3000, "within the relay's limit")
        let message = try XCTUnwrap(PushRendering.open(sealed, keys: [PushKeys.AppKey(account: PushKeys.account(PushKeys.selfHost), owner: false, key: own)]))
        XCTAssertEqual(message.kind, "test")
        let shown = try XCTUnwrap(PushPresentation.of(message, now: now, seenBefore: false))
        XCTAssertEqual(shown.title, PilotLightCopy.testTitle)
        XCTAssertEqual(shown.body, "Notifications about your apps arrive like this, and so does an alert when a computer you leave on can’t be reached.")
        XCTAssertFalse(shown.quiet)
        let byApp = try PilotLightTest.seal(PilotLightTest.message(now: now), to: app.publicKey)
        XCTAssertNil(PushRendering.open(byApp, keys: [PushKeys.AppKey(account: PushKeys.account(host), owner: true, key: app)]), "a test sealed to an app's key")
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: PilotLightTest.body(proof: "apple:jws", to: (token: "ab12", grant: "g"),
                                                                                    sealed: sealed)) as? NSDictionary)
        XCTAssertEqual(body, ["to": ["apns": ["token": "ab12", "sandbox": PushRegistration.sandbox]], "grant": "g", "sealed": sealed,
                              "proof": "apple:jws"])
    }

    /// The test's key goes at launch once this iPhone holds no Pilot Light purchase, and
    /// every app's key stays.
    @MainActor
    func testTheTestsKeyGoesWithoutAPurchase() throws {
        try XCTSkipIf(PilotLightStore.shared.transaction != nil, "this run holds a purchase")
        PushKeys.deleteAll()
        defer { PushKeys.deleteAll() }
        for (keyHost, owner) in [(PushKeys.selfHost, false), (host, true)] {
            XCTAssertNotNil(PushKeys.key(for: keyHost, owner: owner, create: true))
        }
        PilotLightStore.shared.sweepTestKey()
        XCTAssertEqual(PushKeys.all()?.map(\.account), [PushKeys.account(host)])
    }

    /// Every released connector before Pilot Light answers its route with a 404 `not_found`.
    func testAConnectorWithoutPilotLightIsTooOld() async throws {
        StubProtocol.answers = ["/v1/pilot-light": (404, ["Ovenlight-Error": "not_found"], Data(#"{"error":"404 page not found","code":"not_found"}"#.utf8))]
        do {
            _ = try await AdminClient(host: host, session: StubProtocol.session()).send("GET", "/v1/pilot-light", as: PilotLightStatus.self)
            XCTFail("a 404 decoded")
        } catch AdminError.notFound {
        }
        StubProtocol.answers["/v1/pilot-light"] = (404, [:], Data("Not Found".utf8))
        do {
            _ = try await AdminClient(host: host, session: StubProtocol.session()).send("GET", "/v1/pilot-light", as: PilotLightStatus.self)
        } catch AdminError.notFound {
            XCTFail("a 404 that isn't the connector's")
        } catch {}
    }

    /// A connector too old for Pilot Light says its version on the 404: a release from 1.1.0
    /// on updates itself, and one before it, a pre-release, a build from source or one that
    /// doesn't say needs the latest installed.
    func testTheTooOldKindComesFromTheConnectorsVersion() async throws {
        let body = Data(#"{"error":"404 page not found","code":"not_found"}"#.utf8)
        let versions: [(String?, PilotLightStore.Update)] = [("1.1.0", .itself), ("1.2.3", .itself), ("1.10.0", .itself), ("1.0.9", .install),
                                                             ("1.2.0-rc.1", .install), ("v1.1.0", .install), ("01.1.0", .install),
                                                             ("devel-9cd108a0f732-modified", .install), (nil, .install)]
        for (version, update) in versions {
            var headers = ["Ovenlight-Error": "not_found"]
            headers["Ovenlight-Connector-Version"] = version
            StubProtocol.answers = ["/v1/pilot-light": (404, headers, body)]
            do {
                _ = try await AdminClient(host: host, session: StubProtocol.session()).send("GET", "/v1/pilot-light", as: PilotLightStatus.self)
                XCTFail("a 404 decoded")
            } catch AdminError.notFound(_, let connector) {
                XCTAssertEqual(PilotLightStore.Update(connector: connector), update, version ?? "no header")
            }
        }
    }

    /// A phone with no purchase of its own hands one a computer holds, whatever store sold it,
    /// to the computers with none the relay takes, at most hourly, and one whose purchase the
    /// relay takes keeps it, so two phones don't take turns replacing it.
    @MainActor
    func testAProofOnOneComputerGoesToTheOthers() throws {
        func status(active: Bool, proof: String? = nil, refused: Bool = false) throws -> PilotLightStore.Computer {
            var fields: [String: Any] = ["active": active, "refused": refused, "apps": []]
            fields["proof"] = proof
            return .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: fields)))
        }
        let computers = ["a.ts.net": try status(active: true, proof: "play:token"), "b.ts.net": try status(active: false),
                         "c.ts.net": try status(active: false, refused: true), "d.ts.net": .tooOld(.install)]
        XCTAssertEqual(computers.compactMapValues { if case .status(let status) = $0 { status.refused } else { nil } },
                       ["a.ts.net": false, "b.ts.net": false, "c.ts.net": true], "the relay turned c's purchase down")
        let online: Set = ["a.ts.net", "b.ts.net", "c.ts.net", "d.ts.net"]
        let handed = try XCTUnwrap(PilotLightStore.handOffs(own: nil, computers: computers, sent: [:], online: online))
        XCTAssertEqual(handed.proof, "play:token")
        XCTAssertEqual(handed.hosts, ["b.ts.net", "c.ts.net"])
        let now = Date.now
        XCTAssertNil(PilotLightStore.handOffs(own: nil, computers: computers, sent: ["b.ts.net": ("play:token", now - 60), "c.ts.net": ("play:token", now - 60)],
                                              online: online, now: now))
        // As a Play purchase back from account hold, which keeps its token, for a computer that refused it.
        XCTAssertEqual(PilotLightStore.handOffs(own: nil, computers: computers, sent: ["b.ts.net": ("play:token", now - 60), "c.ts.net": ("play:token", now - 3601)],
                                                online: online, now: now)?.hosts, ["c.ts.net"], "an hour on, the refused computer is handed it again")
        XCTAssertNil(PilotLightStore.handOffs(own: nil, computers: ["a.ts.net": try status(active: true), "b.ts.net": try status(active: false)], sent: [:], online: online),
                     "a computer that doesn't show its purchase has none to hand on")
        let own = try XCTUnwrap(PilotLightStore.handOffs(own: "apple:jws", computers: ["a.ts.net": try status(active: true, proof: "play:token"),
                                                                                         "b.ts.net": try status(active: false)], sent: [:], online: online))
        XCTAssertEqual(own.proof, "apple:jws")
        XCTAssertEqual(own.hosts, ["b.ts.net"])
        XCTAssertEqual(PilotLightStore.handOffs(own: nil, computers: computers, sent: [:], online: online.subtracting(["b.ts.net"]))?.hosts, ["c.ts.net"],
                       "a computer listed offline is handed nothing until it's back")
    }

    /// The Pilot Light screen asks only the computers listed online, so it never waits out an
    /// asleep one's timeout.
    @MainActor
    func testAnAsleepComputerIsntAsked() {
        XCTAssertEqual(PilotLightStore.asking(["a.ts.net", "b.ts.net", "c.ts.net"], online: ["a.ts.net", "c.ts.net"]), ["a.ts.net", "c.ts.net"])
    }

    /// A purchase this iPhone hands a computer that turns its Pilot Light on registers every
    /// app again, as a return to the front does: each connector's answer then says `notifies`,
    /// which the mailbox and background refresh go by. One that turns none on registers none.
    @MainActor
    func testAPurchaseOnThisPhoneRegistersEveryAppAgain() throws {
        func status(active: Bool) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": active, "refused": false, "apps": []])))
        }
        let store = PilotLightStore.shared, registration = PushRegistration.shared
        PushKeys.deleteAll()
        store.ownerForgotten()
        defer {
            store.ownerForgotten()
            PushKeys.deleteAll()
            registration.cameToFront()
        }
        let app = WebApp(name: "Chores", startURL: URL(string: "https://\(host)/")!, discovered: true)
        let body = try XCTUnwrap(registration.due(app)?.body)
        registration.answered(.registered(notifies: false), for: app.host, body: body, misses: nil)
        store.took(["a.ts.net": try status(active: false), "b.ts.net": .tooOld(.install)], proof: "apple:jws", asked: store.alertAnswers)
        XCTAssertNil(registration.due(app), "no computer turned on")
        store.took(["a.ts.net": try status(active: true)], proof: "apple:jws", asked: store.alertAnswers)
        XCTAssertEqual(registration.due(app)?.body, body, "registered again")
    }

    /// An owner covered is never offered Pilot Light again, wherever they bought it: their
    /// own App Store purchase gets Apple's management sheet, and one a computer holds from
    /// another store shows Pilot Light on, with no offer and no sheet. Which store manages it
    /// waits for StoreKit's first read this launch, since the computer's may be this iPhone's.
    @MainActor
    func testWhatThePilotLightScreenOffers() throws {
        func status(active: Bool) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": active, "apps": []])))
        }
        XCTAssertEqual(PilotLightStore.coverage(entitled: true, computers: ["a": try status(active: true)], remembered: [:], ended: [], now: .now), .own)
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: ["a": try status(active: false), "b": try status(active: true)],
                                                remembered: [:], ended: [], now: .now), .elsewhere)
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: ["a": try status(active: false), "b": .tooOld(.install)], remembered: [:], ended: [], now: .now), .none)
        // Bought here while a computer holds another subscription: the line says which to cancel.
        XCTAssertEqual(PilotLightStore.offer(.own, looking: false, anotherSubscription: true), .own(anotherSubscription: true))
        // A covering answer that lands during a purchase leaves the plans up, so the purchase completes on them.
        XCTAssertEqual(PilotLightStore.offer(.elsewhere, looking: false, anotherSubscription: false, purchasing: true), .plans(looking: false))
        XCTAssertEqual(PilotLightStore.offer(.elsewhere, looking: false, anotherSubscription: false, read: false), .statusUnread)
        XCTAssertEqual(PilotLightStore.offer(.elsewhere, looking: false, anotherSubscription: false, read: true), .status)
        XCTAssertEqual(PilotLightCopy.anotherSubscription, "Your computers already have Pilot Light through another subscription. "
                       + "To pay once, cancel that one where you bought it. This one takes over when it ends.")
    }

    /// A computer that doesn't answer, as at a cold launch while it sleeps, covers the owner as
    /// it last said, so an owner who bought through another store isn't offered a second
    /// subscription, until its expiry and the relay's grace pass. Its answer replaces what's
    /// remembered, and a computer no longer the owner's, its answer on a new admin host, or the
    /// owner signing out, drops it.
    @MainActor
    func testCoverageRemembersAComputerThatDoesntAnswer() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let day: TimeInterval = 86_400
        func status(active: Bool, expires: Date? = nil, answered: Date = now) throws -> PilotLightStore.Computer {
            var fields: [String: Any] = ["active": active, "apps": []]
            if let expires { fields["expires"] = ISO8601DateFormatter().string(from: expires) }
            var status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: fields))
            status.answered = answered
            return .status(status)
        }
        func saved(_ until: [String: Date]) -> [String: PilotLightStore.Remembered] { until.mapValues { .init(until: $0) } }
        func coverage(_ remembered: [String: Date], computers: [String: PilotLightStore.Computer] = [:], at time: Date = now) -> PilotLightStore.Coverage {
            PilotLightStore.coverage(entitled: false, computers: computers, remembered: saved(remembered), ended: [], now: time)
        }
        func remembering(_ remembered: [String: Date], computers: [String: PilotLightStore.Computer], owners: Set<String>,
                         superseded: Set<String> = [], now time: Date) -> [String: Date] {
            PilotLightStore.remembering(saved(remembered), computers: computers, owners: owners, superseded: superseded, now: time).mapValues(\.until)
        }
        let expires = now + 30 * day
        XCTAssertEqual(coverage(["a.ts.net": expires]), .elsewhere)
        XCTAssertEqual(coverage(["a.ts.net": expires], computers: ["a.ts.net": try status(active: false)]), .none,
                       "its answer counts over what's remembered")
        // Counted until its expiry and the relay's 3 days of grace, however long it sleeps.
        XCTAssertEqual(coverage(["a.ts.net": expires], at: expires + 3 * day - 60), .elsewhere, "in the grace")
        XCTAssertEqual(coverage(["a.ts.net": expires], at: expires + 3 * day + 60), .none, "past it")
        // An asleep computer's last answer, kept this launch, lapses the same way.
        let asleep = ["a.ts.net": try status(active: true, expires: expires)]
        XCTAssertEqual(coverage([:], computers: asleep, at: expires + 3 * day - 60), .elsewhere, "its last answer, in the grace")
        XCTAssertEqual(coverage([:], computers: asleep, at: expires + 3 * day + 60), .none, "its last answer, past it")

        // One whose relay gave no expiry lapses from when it answered, however long it sleeps.
        let unexpiring = ["c.ts.net": try status(active: true)]
        XCTAssertEqual(coverage([:], computers: unexpiring, at: now + 3 * day - 60), .elsewhere, "an answer with no expiry, in the grace")
        XCTAssertEqual(coverage([:], computers: unexpiring, at: now + 3 * day + 60), .none, "an answer with no expiry, past it")
        XCTAssertEqual(remembering([:], computers: unexpiring, owners: [], now: now + 2 * day), ["c.ts.net": now],
                       "remembered from when it answered, not from each look since")
        let decoded = try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(#"{"active":true,"apps":[]}"#.utf8))
        XCTAssertLessThan(abs(decoded.answered.timeIntervalSinceNow), 60, "answered as it's decoded")

        var kept = remembering([:], computers: ["a.ts.net": try status(active: true, expires: expires), "b.ts.net": .tooOld(.install),
                                                                "c.ts.net": try status(active: true)], owners: [], now: now)
        XCTAssertEqual(kept, ["a.ts.net": expires, "c.ts.net": now], "its expiry, or when it was heard when the relay gave none")
        kept = remembering(kept, computers: [:], owners: [], now: now + day)
        XCTAssertEqual(kept, ["a.ts.net": expires, "c.ts.net": now], "no answer keeps them")
        XCTAssertEqual(remembering(kept, computers: [:], owners: [], now: now + 4 * day), ["a.ts.net": expires],
                       "one heard with no expiry, past the grace")
        XCTAssertEqual(remembering(kept, computers: [:], owners: ["a.ts.net", "c.ts.net", "d.ts.net"], now: now), kept,
                       "still the owner's, asleep")
        XCTAssertEqual(remembering(kept, computers: ["a.ts.net": try status(active: false)], owners: [], now: now),
                       ["c.ts.net": now])
        XCTAssertEqual(remembering(kept, computers: [:], owners: ["d.ts.net"], now: now), [:], "removed")

        // A computer's admin host moves when the old one stops answering: the new one's answer is that computer's.
        let app = { (host: String) in AdminApp(slug: host, name: host, url: "https://\(host)/", online: true, shareable: true, guests: 0) }
        let machine = OwnerSharing.Machine(adminHost: "b.ts.net", apps: [app("a.ts.net"), app("b.ts.net")])
        XCTAssertEqual(PilotLightStore.superseded([machine], computers: [:]), [], "not yet heard on its new host")
        let superseded = PilotLightStore.superseded([machine], computers: ["b.ts.net": try status(active: false)])
        XCTAssertEqual(superseded, ["a.ts.net"])
        XCTAssertEqual(coverage(remembering(["a.ts.net": expires], computers: ["b.ts.net": try status(active: false)], owners: [],
                                                            superseded: superseded, now: now), computers: ["b.ts.net": try status(active: false)]),
                       .none, "the former admin host's answer no longer covers")

        // Signing out of the owner's computers, or stopping using them, forgets them all.
        let store = PilotLightStore.shared
        PilotLightStore.rememberedFile.write(try JSONEncoder().encode(saved(["a.ts.net": expires])))
        store.ownerForgotten()
        XCTAssertEqual(store.remembered, [:])
        XCTAssertTrue(store.computers.isEmpty)
        XCTAssertNil(PilotLightStore.rememberedFile.read())
    }

    /// A launch prewarmed before the first unlock can't read the saved file, so the computers
    /// remembered are read again at the next refresh, and what's kept goes into what's saved,
    /// never over it: else an owner covered elsewhere would be offered a second subscription.
    @MainActor
    func testRememberedComputersOutlastALaunchBeforeTheFirstUnlock() async throws {
        let store = PilotLightStore.shared
        store.ownerForgotten()
        // Covered, the launcher would ask for notifications that interrupt, and iOS's question
        // would stay over every later run's pages.
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey)
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        defer {
            store.ownerForgotten()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        let until = Date(timeIntervalSince1970: Date.now.timeIntervalSince1970.rounded()) + 30 * 86_400
        // What the disk holds, which the launch read as nothing.
        PilotLightStore.rememberedFile.write(try JSONEncoder().encode(["a.ts.net": PilotLightStore.Remembered(until: until)]))
        store.remember()
        XCTAssertEqual(store.remembered, ["a.ts.net": PilotLightStore.Remembered(until: until)], "kept, not written over")
        store.ownerForgotten()
        PilotLightStore.rememberedFile.write(try JSONEncoder().encode(["a.ts.net": PilotLightStore.Remembered(until: until)]))
        await store.refresh()
        XCTAssertEqual(store.remembered, ["a.ts.net": PilotLightStore.Remembered(until: until)], "read again")
        if store.transaction == nil { XCTAssertEqual(store.coverage, .elsewhere) }
    }

    /// A subscription in Apple's billing grace period is past its expiry but still this
    /// iPhone's: the relay takes it, and Apple's management sheet is where to fix the payment.
    @MainActor
    func testAPurchaseInGraceIsStillOwn() throws {
        let active = PilotLightStore.Computer.status(try AdminAPI.decoder.decode(PilotLightStatus.self,
            from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []])))
        XCTAssertEqual(PilotLightStore.coverage(entitled: true, computers: ["a.ts.net": active], remembered: [:], ended: [], now: .now), .own)
        XCTAssertEqual(PilotLightStore.coverage(entitled: true, computers: [:], remembered: [:], ended: [], now: .now), .own)
    }

    /// A purchase of this iPhone's own, remembered on a computer that doesn't answer this
    /// launch, stops covering once StoreKit shows it refunded (see `PilotLightStore.ended`),
    /// though its expiry is a year out, and so does that computer's answer kept this launch.
    /// A refund also shows through the computer: once the relay refuses the purchase, its
    /// answer reads refused, it covers nothing, and it isn't remembered. One from another
    /// store, or another Apple Account, still counts.
    @MainActor
    func testARefundedOwnPurchaseRememberedOnAnAsleepComputerNoLongerCovers() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        func covering(_ proof: String) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: [
                "active": true, "proof": proof, "expires": ISO8601DateFormatter().string(from: now + 365 * 86_400), "apps": []])))
        }
        let own = ["a.ts.net": try covering("apple:" + signedTransaction("1000"))]
        let remembered = PilotLightStore.remembering([:], computers: own, owners: [], now: now)
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: [:], remembered: remembered, ended: [], now: now), .elsewhere,
                       "before StoreKit is asked")
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: [:], remembered: remembered, ended: ["1000"], now: now), .none)
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: own, remembered: remembered, ended: ["1000"], now: now), .none,
                       "its answer, kept this launch")
        for proof in ["play:token", "apple:" + signedTransaction("2000")] {
            let other = PilotLightStore.remembering([:], computers: ["b.ts.net": try covering(proof)], owners: [], now: now)
            XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: [:], remembered: other, ended: ["1000"], now: now), .elsewhere, proof)
        }

        let refused = ["a.ts.net": PilotLightStore.Computer.status(try AdminAPI.decoder.decode(PilotLightStatus.self,
            from: Data(#"{"active":false,"refused":true,"apps":[]}"#.utf8)))]
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: refused, remembered: remembered, ended: [], now: now), .none,
                       "the relay refused it")
        let next = PilotLightStore.remembering(remembered, computers: refused, owners: [], now: now)
        XCTAssertEqual(PilotLightStore.coverage(entitled: false, computers: [:], remembered: next, ended: [], now: now), .none,
                       "asleep at the next launch")
    }

    /// Only a refund ends a purchase of this iPhone's own: the latest transaction of its
    /// original, by when it was bought, revoked, and none live. One expired, in billing retry,
    /// or missing a renewal StoreKit hasn't heard of yet, isn't one, nor is a refunded earlier
    /// period, nor a latest transaction that doesn't verify.
    @MainActor
    func testOnlyARevokedLatestTransactionEndsAPurchase() {
        let now = Date(timeIntervalSince1970: 1_800_000_000), month: TimeInterval = 30 * 86_400
        func bought(_ original: String, _ purchased: Date, revoked: Bool = false, verified: Bool = true) -> PilotLightStore.Bought {
            PilotLightStore.Bought(original: original, purchased: purchased, revoked: revoked, verified: verified)
        }
        XCTAssertEqual(PilotLightStore.ended([bought("1000", now - month), bought("1000", now, revoked: true)], live: []), ["1000"], "refunded")
        XCTAssertEqual(PilotLightStore.ended([bought("1000", now, revoked: true)], live: ["1000"]), [], "live again")
        XCTAssertEqual(PilotLightStore.ended([bought("2000", now - month)], live: []), [], "expired, or a renewal not heard of yet")
        XCTAssertEqual(PilotLightStore.ended([bought("3000", now - month, revoked: true), bought("3000", now)], live: []), [],
                       "an earlier period refunded, its renewal not")
        XCTAssertEqual(PilotLightStore.ended([bought("4000", now - month, revoked: true), bought("4000", now, verified: false)], live: []), [],
                       "an earlier period refunded, its renewal unverified")
        XCTAssertEqual(PilotLightStore.ended([bought("5000", now - month), bought("5000", now, revoked: true, verified: false)], live: []), [],
                       "an unverified refund")
    }

    /// However Pilot Light first covers this phone (bought here, restored, Ask to Buy approved
    /// later, or bought through another store), notifications that interrupt are asked for
    /// once, and never again.
    @MainActor
    func testAnOwnerCoveredAnyWayIsAskedOnce() async {
        let suite = UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        var asked = 0
        await PilotLightStore.askOnce(defaults: defaults) { asked += 1 }
        await PilotLightStore.askOnce(defaults: defaults) { asked += 1 }
        XCTAssertEqual(asked, 1)
        XCTAssertTrue(defaults.bool(forKey: PilotLightStore.askedKey))
    }

    /// A flag carried over while iOS holds no answer (Reset All Settings, or a restore) owes
    /// both questions again; one under an answer on record stays.
    @MainActor
    func testNoAnswerOnRecordOwesTheQuestionsAgain() async {
        let suite = UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: PilotLightStore.askedKey)
        defaults.set(true, forKey: PushRegistration.guestAskedKey)
        PushRegistration.unanswered(.provisional, defaults: defaults)
        XCTAssertTrue(defaults.bool(forKey: PilotLightStore.askedKey), "an answer on record keeps it")
        PushRegistration.unanswered(.notDetermined, defaults: defaults)
        XCTAssertFalse(defaults.bool(forKey: PushRegistration.guestAskedKey))
        var asked = 0
        await PilotLightStore.askOnce(defaults: defaults) { asked += 1 }
        XCTAssertEqual(asked, 1, "asked again")
    }

    /// The flag is set once the question has been asked, so one Ovenlight was killed under
    /// comes again.
    @MainActor
    func testTheQuestionIsMarkedAskedOnlyOnceItReturns() async {
        let suite = UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        var duringAsk: Bool?
        await PilotLightStore.askOnce(defaults: defaults) { duringAsk = defaults.bool(forKey: PilotLightStore.askedKey) }
        XCTAssertEqual(duringAsk, false)
        XCTAssertTrue(defaults.bool(forKey: PilotLightStore.askedKey))
    }

    /// The relay answers 200 whatever the push service said, so the test counts as sent only
    /// when its result is `sent`. Until then it stays owed, and goes again at the next refresh.
    /// Once sent, it doesn't go again for the same purchase. Before the alerts question has been
    /// asked, as after a reinstall, it waits, so it doesn't arrive quietly.
    @MainActor
    func testTheTestIsSentOnlyWhenItReachesThePhone() async throws {
        func reached(_ status: Int, _ body: String) -> Bool { PilotLightTest.reached(Data(body.utf8), status: status) }
        XCTAssertTrue(reached(200, #"{"until":"2026-11-25T00:00:00Z","result":{"status":"sent"}}"#))
        XCTAssertFalse(reached(200, #"{"result":{"status":"failed","reason":"Unregistered"}}"#), "the push service failed")
        XCTAssertFalse(reached(200, #"{"result":{"status":"gone"}}"#), "the address is gone")
        XCTAssertFalse(reached(200, "{}"))
        XCTAssertFalse(reached(429, #"{"result":{"status":"sent"}}"#))
        XCTAssertFalse(PilotLightTest.reached(Data(), status: nil))

        // The test itself, through a relay that holds the self key's grant.
        let saved = PilotLightTest.sentFile.read(), asked = UserDefaults.standard.bool(forKey: PilotLightStore.askedKey)
        PushKeys.deleteAll()
        PushKeys.setBinding(nil)
        let relay = StubRelay()
        relay.start()
        addTeardownBlock { @MainActor in
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
            PilotLightTest.pretended = nil
            PilotLightTest.sentFile.write(nil)
            if let saved { PilotLightTest.sentFile.write(saved) }
            StubProtocol.onRequest = nil
            StubProtocol.answers = [:]
            PushKeys.deleteAll()
            PushKeys.setBinding(nil)
        }
        PilotLightTest.sentFile.write(nil)
        try await holding(signedTransaction("2000000123456789"))
        _ = PushKeys.key(for: PushKeys.selfHost, owner: false, create: true)
        let registration = PushRegistration(defaults: .throwaway(for: self), directory: .throwaway(for: self))
        registration.relaySession = { StubProtocol.session() }
        registration.didRegister(Data([0xab, 0x12]))
        func settle() async {
            while let work = registration.relayWork {
                await work.value
                if registration.relayWork == work { return }
            }
        }
        await settle()
        await registration.answer("c").value
        await settle()
        XCTAssertNotNil(registration.binding?.secret, "bound")
        await registration.readAuthorization()
        try XCTSkipIf(registration.denied, "this simulator denies Ovenlight's notifications")
        PilotLightTest.pretended = (registration, "2000000123456789")
        StubProtocol.seen = []
        func sentCount() -> Int { StubProtocol.seen.filter { $0.url?.path == "/v1/test" }.count }
        func answering(_ status: String) {
            StubProtocol.answers["/v1/test"] = (200, ["Content-Type": "application/json"], Data(#"{"result":{"status":"\#(status)"}}"#.utf8))
        }
        answering("failed")
        UserDefaults.standard.set(false, forKey: PilotLightStore.askedKey)
        await PilotLightTest.sendIfDue()
        XCTAssertEqual(sentCount(), 0, "the alerts question not yet asked")
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        await PilotLightTest.sendIfDue()
        XCTAssertEqual(sentCount(), 1)
        await PilotLightTest.sendIfDue()
        XCTAssertEqual(sentCount(), 2, "still owed")
        answering("sent")
        await PilotLightTest.sendIfDue()
        XCTAssertEqual(sentCount(), 3)
        await PilotLightTest.sendIfDue()
        XCTAssertEqual(sentCount(), 3, "sent: not again")
    }

    /// With notifications denied the test would only be dropped, so the one a purchase owes
    /// stays owed until iOS lets it show.
    func testTheTestNotificationWaitsWhileNotificationsAreDenied() {
        XCTAssertFalse(PilotLightTest.owed("t1", sent: [], denied: true), "denied: kept for later")
        XCTAssertTrue(PilotLightTest.owed("t1", sent: [], denied: false), "allowed since")
        XCTAssertFalse(PilotLightTest.owed("t1", sent: ["t1"], denied: false), "counted once it reached the phone")
        XCTAssertTrue(PilotLightTest.owed("t2", sent: ["t1"], denied: false), "another purchase's own")
    }

    /// Without a purchase of its own or a covering answer, the screen shows the plans at once,
    /// saying it's looking while its read is under way. Coverage a computer gave, answered or
    /// remembered, shows as Pilot Light on.
    @MainActor
    func testThePlansShowWhileTheComputersAreRead() {
        XCTAssertEqual(PilotLightStore.offer(.none, looking: true, anotherSubscription: false), .plans(looking: true))
        XCTAssertEqual(PilotLightStore.offer(.none, looking: false, anotherSubscription: false), .plans(looking: false))
        XCTAssertEqual(PilotLightStore.offer(.elsewhere, looking: true, anotherSubscription: false), .status)
        XCTAssertEqual(PilotLightStore.offer(.elsewhere, looking: false, anotherSubscription: false), .status)
    }

    /// The screen's read runs while the plans show, saying so, and a covering answer replaces
    /// them with Pilot Light on as it lands, from a connector's node discovery hasn't found.
    /// A look that read nothing moves no look.
    @MainActor
    func testACoveringReadReplacesThePlans() async throws {
        let store = PilotLightStore.shared, nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey), enabled = nodes.ownerEnabled
        // Covered, the launcher would ask for notifications that interrupt.
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        addTeardownBlock { @MainActor in
            ComputersProtocol.reset()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            store.ownerForgotten()
            sharing.forget()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        let host = "mac.tailabc123.ts.net"
        store.ownerForgotten()
        sharing.forget()
        nodes.pretend(ownerEnabled: true)
        node.pretend(sessionsThrough: [ComputersProtocol.self])
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{"p0":{"DNSName":"\#(host).","OS":"linux","Online":true,"UserID":1,"Tags":["tag:ovenlight-app-chores"]}}}"#.utf8)))
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        let before = store.lastLook
        ComputersProtocol.set(host, .fails)
        await store.look(apps: [])
        XCTAssertEqual(store.lastLook, before, "a look that read nothing")
        XCTAssertEqual(store.offer(), .plans(looking: false))

        ComputersProtocol.set(host, .covered(proof: nil))
        ComputersProtocol.set(host, slow: true)
        let look = Task { await store.look(apps: []) }
        while ComputersProtocol.progress().holding == 0 { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(store.offer(), .plans(looking: true))
        ComputersProtocol.set(host, slow: false)
        ComputersProtocol.land(at: 0)
        await look.value
        XCTAssertEqual(store.offer(), .status)
        XCTAssertNotEqual(store.lastLook, before, "a read")
    }

    /// A purchase the Pilot Light screen began keeps the plans up over a covering answer there
    /// alone: once that screen goes with its purchase still under way, never hearing it end, the
    /// next one shows Pilot Light on.
    @MainActor
    func testAPurchaseTheScreenNeverHearsEndGoesWithIt() async throws {
        let store = PilotLightStore.shared, nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey), enabled = nodes.ownerEnabled
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        addTeardownBlock { @MainActor in
            ComputersProtocol.reset()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            store.ownerForgotten()
            sharing.forget()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        let host = "mac.tailabc123.ts.net"
        store.ownerForgotten()
        sharing.forget()
        nodes.pretend(ownerEnabled: true)
        node.pretend(sessionsThrough: [ComputersProtocol.self])
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{"p0":{"DNSName":"\#(host).","OS":"linux","Online":true,"UserID":1,"Tags":["tag:ovenlight-app-chores"]}}}"#.utf8)))
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        ComputersProtocol.set(host, .covered(proof: nil))
        await store.look(apps: [])
        XCTAssertEqual(store.coverage, .elsewhere)
        XCTAssertEqual(store.offer(purchasing: true), .plans(looking: false), "the screen whose purchase is under way")
        XCTAssertEqual(store.offer(), .status, "the next screen")
    }

    /// A computer whose listing answers while its people or feedback don't is still read, and
    /// its covering answer replaces the plans. Sharing keeps it, saying why.
    @MainActor
    func testAComputerWhosePeopleDontAnswerIsStillRead() async throws {
        let store = PilotLightStore.shared, nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey), enabled = nodes.ownerEnabled
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        addTeardownBlock { @MainActor in
            ComputersProtocol.reset()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            store.ownerForgotten()
            sharing.forget()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        let host = "mac.tailabc123.ts.net"
        store.ownerForgotten()
        sharing.forget()
        nodes.pretend(ownerEnabled: true)
        node.pretend(sessionsThrough: [ComputersProtocol.self])
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{"p0":{"DNSName":"\#(host).","OS":"linux","Online":true,"UserID":1,"Tags":["tag:ovenlight-app-chores"]}}}"#.utf8)))
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        ComputersProtocol.set(host, .coveredWithoutPeople)
        await store.look(apps: [])
        XCTAssertEqual(store.offer(), .status)
        XCTAssertEqual(sharing.machines.map(\.adminHost), [host])
        XCTAssertNotNil(sharing.machines.first?.problem)
    }

    /// The plans say it's looking while the look's read is out, not through the hand-off after it.
    @MainActor
    func testLookingEndsWithTheReadNotTheHandOff() async throws {
        let store = PilotLightStore.shared, nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey), enabled = nodes.ownerEnabled
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        addTeardownBlock { @MainActor in
            ComputersProtocol.reset()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            store.ownerForgotten()
            sharing.forget()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        let mac = "mac.tailabc123.ts.net", pi = "pi.tailabc123.ts.net"
        store.ownerForgotten()
        sharing.forget()
        nodes.pretend(ownerEnabled: true)
        node.pretend(sessionsThrough: [ComputersProtocol.self])
        let peers = [mac, pi].enumerated().map { i, host in
            #""p\#(i)":{"DNSName":"\#(host).","OS":"linux","Online":true,"UserID":1,"Tags":["tag:ovenlight-app-chores"]}"#
        }
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{\#(peers.joined(separator: ","))}}"#.utf8)))
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
        ComputersProtocol.set(mac, .covered(proof: "play:tokenA"))
        ComputersProtocol.set(pi, .notCovered)
        ComputersProtocol.set(pi, slow: true)
        let look = Task { await store.look(apps: []) }
        // The Pi answers the read, and holds the Google Play purchase handed on to it.
        for _ in 0..<500 {
            let held = ComputersProtocol.progress()
            if held.holding > 0 && held.reads == 0 { break }
            if held.reads > 0 { ComputersProtocol.land(at: 0) }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTAssertEqual(store.offer(), .status)

        // The Mac now answers off, so the plans show while the hand-off is still out.
        ComputersProtocol.set(mac, .notCovered)
        let pass = Task { await store.loadComputers(apps: []) }
        for _ in 0..<500 where store.coverage != .none { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(store.offer(), .plans(looking: false))
        ComputersProtocol.set(pi, slow: false)
        while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }
        await look.value
        await pass.value
    }

    /// This iPhone's own purchase shows at once, with no wait for a computer that may sleep.
    @MainActor
    func testOwnPurchaseShowsWithoutWaiting() {
        XCTAssertEqual(PilotLightStore.offer(.own, looking: true, anotherSubscription: false), .own(anotherSubscription: false))
        XCTAssertEqual(PilotLightStore.offer(.own, looking: false, anotherSubscription: false), .own(anotherSubscription: false))
    }

    /// The line naming another subscription shows only while this iPhone's purchase renews and
    /// a computer read this launch has Pilot Light on until later, through a Google Play
    /// purchase or another App Store one: not this one, handed on.
    @MainActor
    func testTheTwoSubscriptionsLineShowsOnlyForAnotherSubscription() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        func computer(active: Bool = true, proof: String?, expires: Date? = now + 86_400) throws -> [String: PilotLightStore.Computer] {
            var fields: [String: Any] = ["active": active, "apps": []]
            fields["proof"] = proof
            fields["expires"] = expires.map { ISO8601DateFormatter().string(from: $0) }
            return ["a.ts.net": .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: fields)))]
        }
        func line(_ computers: [String: PilotLightStore.Computer], own: String? = signedTransaction("1000"), renews: Bool = true) -> Bool {
            PilotLightStore.anotherSubscription(own: own, willAutoRenew: renews, computers: computers, now: now)
        }
        XCTAssertTrue(line(try computer(proof: "play:token")), "bought on Google Play too")
        XCTAssertTrue(line(try computer(proof: "apple:" + signedTransaction("2000"))), "another App Store subscription")
        XCTAssertFalse(line(try computer(proof: "apple:" + signedTransaction("1000"))), "this one, handed on")
        XCTAssertFalse(line(try computer(proof: "play:token"), renews: false), "this one set not to renew")
        XCTAssertFalse(line(try computer(proof: "play:token"), own: nil), "none here")
        XCTAssertFalse(line(try computer(active: false, proof: "play:token")), "off on the computer")
        XCTAssertFalse(line(try computer(proof: "play:token", expires: now - 60)), "past its expiry")
        XCTAssertFalse(line(try computer(proof: "play:token", expires: nil)), "no expiry from the relay yet")
        XCTAssertFalse(line(try computer(proof: nil)), "no purchase shown")
        XCTAssertEqual(PilotLightStore.originalTransaction(of: signedTransaction("2000")), "2000")
    }

    /// Past the ten computers one subscription covers, both subscriptions are in use, so the line
    /// naming another says nothing: it shows with ten of the owner's computers read, not eleven,
    /// nor ten read and an eleventh their apps list that didn't answer.
    @MainActor
    func testTheTwoSubscriptionsLineHidesPastTenComputers() throws {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        func status(_ fields: [String: Any]) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: fields.merging(["apps": []]) { a, _ in a })))
        }
        let on = try status(["active": true, "proof": "play:token", "expires": ISO8601DateFormatter().string(from: now + 86_400)])
        var computers = try (1...9).reduce(into: ["full.ts.net": status(["active": false, "refused": true, "refusedFor": "too_many_connectors", "proof": "apple:" + signedTransaction("1000")])]) {
            $0["c\($1).ts.net"] = on
        }
        func line() -> Bool { PilotLightStore.anotherSubscription(own: signedTransaction("1000"), willAutoRenew: true, computers: computers, now: now) }
        XCTAssertTrue(line(), "ten computers, which one subscription covers")
        let sharing = OwnerSharing.shared
        addTeardownBlock { @MainActor in sharing.forget() }
        sharing.useFixture((1...9).map { OwnerSharing.Machine(adminHost: "c\($0).ts.net", apps: []) } + [OwnerSharing.Machine(adminHost: "asleep.ts.net", apps: [])])
        XCTAssertFalse(line(), "ten read, and an eleventh listed that didn't answer")
        sharing.forget()
        computers["c10.ts.net"] = on
        XCTAssertFalse(line(), "eleven, past one subscription's ten")
    }

    /// However the owner's node, computers, purchase and screen move, in whatever order, the
    /// screen never waits: it shows this iPhone's own purchase, Pilot Light on once a covering
    /// answer has landed, or else the plans. The plans say it's looking exactly while the read
    /// the screen started is under way, the own purchase names another subscription exactly
    /// when a computer read this launch holds one, nothing heard before a sign-out counts
    /// after it, and only a read counts as a look.
    @MainActor
    func testTheOfferKeepsItsRuleThroughAnyOrderOfEvents() async throws {
        let store = PilotLightStore.shared, nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey)
        let enabled = nodes.ownerEnabled
        // Covered, the launcher would ask for notifications that interrupt.
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        addTeardownBlock { @MainActor in
            ComputersProtocol.reset()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            store.pretend(purchase: nil, lapsing: false)
            store.ownerForgotten()
            sharing.forget()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        // What the screen shows: this iPhone's own purchase, with the line naming another
        // subscription or without, Pilot Light on, the plans, saying it's looking or not, or a wait.
        enum Screen: Equatable { case own(line: Bool), status, plans(looking: Bool), waiting }
        let hosts = ["mac.tailabc123.ts.net", "pi.tailabc123.ts.net", "studio.tailabc123.ts.net"]
        let ownPurchase = signedTransaction("1000"), ownProof = "apple:" + ownPurchase
        let says: [ComputersProtocol.Says] = [.covered(proof: nil), .covered(proof: "play:tokenA"), .covered(proof: ownProof),
                                               .covered(proof: "apple:" + signedTransaction("2000")), .notCovered, .tooOld, .ownerOnly, .twoOwners,
                                               .unavailable, .timesOut, .fails]
        func status(online: Set<String>, tagged: Set<String>) -> TailnetStatus? {
            let peers = hosts.enumerated().map { i, host in
                #""p\#(i)":{"DNSName":"\#(host).","OS":"macOS","Online":\#(online.contains(host)),"UserID":1,"Tags":[\#(tagged.contains(host) ? #""tag:ovenlight-app-x""# : "")]}"#
            }
            return TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{\#(peers.joined(separator: ","))}}"#.utf8))
        }
        // The screen's opening, and whether the read it last started is under way.
        final class Opening {
            var looks = 0
            var done = true
            var task: Task<Void, Never>?
        }
        final class Running { var passes = 0 }
        let running = Running()
        @discardableResult
        func spawn(_ pass: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
            running.passes += 1
            return Task { @MainActor in
                await pass()
                running.passes -= 1
            }
        }
        // Until every pass has ended or waits only on a computer that hasn't answered.
        func settle() async -> Bool {
            var quiet = 0, mark = -1
            for _ in 0..<1000 {
                guard running.passes > 0, quiet < 3 else { return true }
                try? await Task.sleep(for: .milliseconds(10))
                let progress = ComputersProtocol.progress()
                quiet = progress.events == mark && progress.holding > 0 ? quiet + 1 : 0
                mark = progress.events
            }
            return false
        }
        // Each seed opens on one shape, then walks: what its computers say, which are tagged
        // as a connector's, and its first steps.
        let shapes: [UInt64: (says: [String: ComputersProtocol.Says], tagged: Set<String>?, steps: [String])] = [
            // Signed in again, open at the first answer, before discovery finds the covering computer.
            3: ([hosts[0]: .covered(proof: nil), hosts[1]: .notCovered, hosts[2]: .notCovered], [], ["signIn3", "open", "foundAll"]),
            // Every computer online refuses this phone.
            11: ([hosts[0]: .ownerOnly, hosts[1]: .twoOwners, hosts[2]: .ownerOnly], Set(hosts), ["signIn4", "open"]),
            // Offline: five tries that none answered.
            64: ([:], nil, ["signIn1", "open", "offline"]),
            // Bought here and on Google Play: a plan switch there, then this one cancelled and renewed.
            1999: ([hosts[0]: .covered(proof: "play:tokenA"), hosts[1]: .notCovered, hosts[2]: .tooOld], Set(hosts),
                   ["purchase", "signIn4", "open", "planSwitch", "cancels", "renews"]),
        ]

        for seed: UInt64 in [3, 11, 64, 1999] {
            var generator = SeededGenerator(state: seed)
            ComputersProtocol.reset()
            _ = await settle()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: false)
            store.pretend(purchase: nil, lapsing: false)
            store.ownerForgotten()
            sharing.forget()
            let shape = shapes[seed]!
            for host in hosts { ComputersProtocol.set(host, shape.says[host] ?? says.randomElement(using: &generator)!) }
            // The truth: which computers are online, tagged as a connector's and found by
            // discovery, the sign-outs so far, this phone's purchase (none, its own or lapsing)
            // and whether it renews, each computer's latest Pilot Light answer since the last
            // sign-out, and what's remembered of computers not read since.
            let tagged = shape.tagged ?? Set(hosts.filter { _ in Bool.random(using: &generator) })
            var online = Set(hosts), found: Set<String> = [], era = 0
            var purchase = 0, renews = true
            var answered: [String: ComputersProtocol.Read] = [:], remembered: Set<String> = []
            var opening: Opening?, lastID: [Set<String>?]?
            var readThisStep = false, lookedThisStep = false
            var slow: Set<String> = [], readHosts: Set<String> = []
            var trail: [String] = []
            var failed: Set<Int> = []
            func fail(_ check: Int, _ why: String) {
                guard failed.insert(check).inserted else { return }
                XCTFail("seed \(seed), check \(check), step \(trail.count): \(why), after \(trail.suffix(8).joined(separator: " > "))")
            }
            func apps() -> [WebApp] {
                found.sorted().map { WebApp(name: $0, startURL: URL(string: "https://\($0)/")!, discovered: true) }
            }
            // MARK: The screen, as PilotLightView shows it.
            func screen() -> Screen {
                switch store.offer() {
                case .own(let another): .own(line: another)
                case .status, .statusUnread: .status
                case .plans(let looking): .plans(looking: looking)
                }
            }
            func look(_ opening: Opening) {
                opening.task?.cancel()
                opening.looks += 1
                opening.done = false
                let look = opening.looks, apps = apps()
                opening.task = spawn {
                    await store.look(apps: apps)
                    if opening.looks == look { opening.done = true }
                }
            }
            // MARK: -

            func signIn(_ stages: Int) async {
                nodes.pretend(ownerEnabled: false)
                await node.stop()
                node.pretend(sessionsThrough: nil)
                store.ownerForgotten()
                sharing.forget()
                era += 1
                ComputersProtocol.set(era: era)
                answered = [:]
                remembered = []
                found = []
                guard stages > 0 else { return }
                nodes.pretend(ownerEnabled: true)
                node.pretend(sessionsThrough: [ComputersProtocol.self])
                node.pretend(status: status(online: online, tagged: tagged))
                node.pretend(.start)
                if stages > 1 { node.pretend(.backend(state: "Running", authURL: nil)) }
                if stages > 2 { node.pretend(.reachable) }
                if stages > 3 { found = Set(hosts.filter { _ in Bool.random(using: &generator) }) }
            }
            func act(_ step: String) async {
                trail.append(step)
                switch step {
                case let step where step.hasPrefix("signIn"): await signIn(Int(step.dropFirst(6))!)
                case "foundAll": found = Set(hosts)
                case "found": found = Set(hosts.filter { _ in Bool.random(using: &generator) })
                case "offline":
                    node.pretend(.backend(state: "Running", authURL: nil))
                    for _ in 0...NodeMachine.maxRetries { node.pretend(.unreachable) }
                case "start": node.pretend(.start)
                case "needsLogin": node.pretend(.backend(state: "NeedsLogin", authURL: URL(string: "https://login.tailscale.com/a/1")))
                case "approval": node.pretend(.backend(state: "NeedsMachineAuth", authURL: nil))
                case "running": node.pretend(.backend(state: "Running", authURL: nil))
                case "firstAnswer": node.pretend(.reachable)
                case "unreachable": node.pretend(.unreachable)
                case "failed": node.pretend(.error("broke"))
                case "stop": node.pretend(.stop)
                case let step where step.hasSuffix("Wakes") || step.hasSuffix("Sleeps"):
                    let host = hosts.first { step.hasPrefix($0.prefix(2)) }!
                    if step.hasSuffix("Wakes") { online.insert(host) } else { online.remove(host) }
                    if node.status != nil { node.pretend(status: status(online: online, tagged: tagged)) }
                case let step where step.hasSuffix("Slow") || step.hasSuffix("Quick"):
                    let host = hosts.first { step.hasPrefix($0.prefix(2)) }!
                    ComputersProtocol.set(host, slow: step.hasSuffix("Slow"))
                    if step.hasSuffix("Slow") { slow.insert(host) } else { slow.remove(host) }
                case "lands": ComputersProtocol.land(at: Int.random(in: 0..<max(1, ComputersProtocol.progress().holding), using: &generator))
                case "noPurchase", "purchase", "lapsing":
                    purchase = ["noPurchase", "purchase", "lapsing"].firstIndex(of: step)!
                    store.pretend(purchase: purchase == 1 ? ownPurchase : nil, lapsing: purchase == 2, renewing: renews)
                case "cancels", "renews":
                    renews = step == "renews"
                    store.pretend(purchase: purchase == 1 ? ownPurchase : nil, lapsing: purchase == 2, renewing: renews)
                case "planSwitch":
                    // A plan switch on Google Play issues a new token, which the computer takes.
                    let host = hosts.first { if case .covered(let proof?) = ComputersProtocol.says($0) { proof.hasPrefix("play:") } else { false } } ?? hosts[0]
                    let switched = ComputersProtocol.says(host) == .covered(proof: "play:tokenA") ? "play:tokenB" : "play:tokenA"
                    ComputersProtocol.set(host, .covered(proof: switched))
                case let step where step.hasSuffix("Remembered") || step.hasSuffix("Expired"):
                    let host = hosts.first { step.hasPrefix($0.prefix(2)) }!
                    let live = step.hasSuffix("Remembered")
                    var saved = PilotLightStore.rememberedFile.read()
                        .flatMap { try? JSONDecoder().decode([String: PilotLightStore.Remembered].self, from: $0) } ?? [:]
                    saved[host] = PilotLightStore.Remembered(until: live ? Date.now + 86_400 : Date.now - PilotLightStore.grace - 60)
                    PilotLightStore.rememberedFile.write(try? JSONEncoder().encode(saved))
                    store.remember()
                    if live { remembered.insert(host) } else { remembered.remove(host) }
                case "launcher":
                    // The launcher's `refreshSharing`.
                    let apps = apps()
                    spawn {
                        await sharing.refreshIfStale(apps: apps)
                        await store.loadComputers(apps: apps)
                    }
                case "open":
                    opening = Opening()
                    lastID = nil
                case "close":
                    opening?.task?.cancel()
                    opening = nil
                case let step where step.contains("Says"):
                    let host = hosts.first { step.hasPrefix($0.prefix(2)) }!
                    ComputersProtocol.set(host, says[Int(step.split(separator: "Says")[1])!])
                default: XCTFail("no step \(step)")
                }
            }
            func randomStep() -> String? {
                let host = hosts.randomElement(using: &generator)!.prefix(2)
                switch Int.random(in: 0..<100, using: &generator) {
                case 0..<10: return "signIn\(Int.random(in: 0...4, using: &generator))"
                case 10..<20 where nodes.ownerEnabled:
                    return ["start", "needsLogin", "approval", "running", "firstAnswer", "unreachable", "failed", "stop", "offline"]
                        .randomElement(using: &generator)!
                case 20..<27 where node.state == .ready: return "found"
                case 27..<34: return host + (online.contains(hosts.first { $0.hasPrefix(host) }!) ? "Sleeps" : "Wakes")
                case 34..<48: return "\(host)Says\(Int.random(in: 0..<says.count, using: &generator))"
                case 48..<53: return host + (Bool.random(using: &generator) ? "Slow" : "Quick")
                case 53..<62 where ComputersProtocol.progress().holding > 0: return "lands"
                case 62..<66: return ["noPurchase", "noPurchase", "purchase", "lapsing"].randomElement(using: &generator)!
                case 66..<69: return renews ? "cancels" : "renews"
                case 69..<73:
                    // Only of a computer not read since the sign-out, whose answer would replace it.
                    guard let host = hosts.filter({ answered[$0] == nil }).randomElement(using: &generator) else { return nil }
                    return host.prefix(2) + (Bool.random(using: &generator) ? "Remembered" : "Expired")
                case 73..<80 where nodes.ownerIsConnected && !found.isEmpty: return "launcher"
                case 80..<90: return opening == nil ? "open" : "close"
                case 90..<93: return "planSwitch"
                default: return nil
                }
            }

            for index in 0..<(shape.steps.count + 200) {
                let lookBefore = store.lastLook
                readThisStep = false
                lookedThisStep = false
                readHosts = []
                guard let step = index < shape.steps.count ? shape.steps[index] : randomStep() else { continue }
                await act(step)
                // The screen reads again as it opens, as the owner's node comes up, and as their
                // computers come online or their apps are found.
                if let opening {
                    let id = [nodes.ownerIsConnected ? nodes.ownersOnlineHosts : nil, found]
                    if id != lastID {
                        lastID = id
                        look(opening)
                        lookedThisStep = true
                    }
                }
                if !(await settle()) { fail(7, "a pass that never ends") }
                for served in ComputersProtocol.take() where served.era == era {
                    guard let read = served.read else { continue }
                    answered[served.host] = read
                    if case .status(true, _) = read {} else { remembered.remove(served.host) }
                    if served.get {
                        readThisStep = true
                        readHosts.insert(served.host)
                    }
                }

                if store.lastLook != lookBefore, !readThisStep { fail(5, "lastLook moved with nothing read") }
                let kept = Set(store.computers.keys).subtracting(answered.keys)
                if !kept.isEmpty { fail(4, "\(kept.sorted()) kept from before the sign-out") }
                guard let opening else { continue }
                let shown = screen()
                let covering = answered.values.contains { if case .status(true, _) = $0 { true } else { false } }
                switch shown {
                case .own where purchase != 0, .status where purchase == 0 && (covering || !remembered.isEmpty): break
                case .plans where purchase == 0 && !covering && remembered.isEmpty: break
                case .waiting: fail(2, "a wait, not the plans")
                default: fail(1, "\(shown) with purchase \(purchase), answers \(answered), remembered \(remembered.sorted())")
                }
                if case .plans(let looking) = shown {
                    // Under way, the look waits on what's held: reads, or the hand-off's PUTs after them.
                    let held = ComputersProtocol.progress()
                    if looking && opening.done { fail(3, "looking with the read done") }
                    if !opening.done && held.holding > 0 && !looking && held.reads == held.holding { fail(3, "the read under way, not looking") }
                    if !opening.done && held.holding > 0 && looking && held.reads == 0 { fail(3, "looking through the hand-off") }
                }
                // A look begun and ended this step read every computer it could: each one online,
                // found or tagged as a connector's, that lists its apps and answers at once.
                if lookedThisStep, opening.done, nodes.ownerIsConnected {
                    let unread = hosts.filter { host in
                        guard nodes.ownersOnlineHosts.contains(host), found.contains(host) || tagged.contains(host), !slow.contains(host) else { return false }
                        switch ComputersProtocol.says(host) {
                        case .covered, .coveredWithoutPeople, .notCovered, .tooOld: return !readHosts.contains(host)
                        default: return false
                        }
                    }
                    if !unread.isEmpty { fail(8, "\(unread) never read") }
                }
                if case .own(let line) = shown {
                    let another = purchase == 1 && renews && store.computers.keys.contains { host in
                        if case .status(true, let proof?)? = answered[host] { proof != ownProof } else { false }
                    }
                    if line != another { fail(6, another ? "no line with another subscription" : "the line with none") }
                }
            }
            opening?.task?.cancel()
        }
    }

    /// The card speaks of the first thing Pilot Light would have helped with: a wait, then a
    /// refused notification, then missing copies.
    func testTheCardSaysWhatWasMissed() throws {
        func status(_ apps: [[String: Any]]) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": apps])))
        }
        let quiet = ["slug": "chores", "refused": 0, "waits": [], "missing": 0, "old": 0, "copiesOff": 3] as [String: Any]
        let name: (String, String) -> String = { slug, _ in slug == "chores" ? "Chores" : "Recipe Box" }
        XCTAssertNil(PilotLightTip.line(for: ["a": try status([quiet])], name: name), "copies off for guests is no offer")
        let refused = ["slug": "chores", "refused": 3] as [String: Any]
        let waited = ["slug": "recipes", "waits": [["name": "Sam", "seconds": 600, "at": "2026-10-23T18:30:00Z"]]] as [String: Any]
        XCTAssertEqual(PilotLightTip.line(for: ["a": try status([refused])], name: name), PilotLightCopy.cardRefused(app: "Chores", count: 3))
        XCTAssertEqual(PilotLightTip.line(for: ["a": try status([refused]), "b": try status([waited])], name: name),
                       "Sam waited 10 minutes to join Recipe Box. With Pilot Light, they’d have seen a copy right away.")
        XCTAssertEqual(PilotLightTip.line(for: ["a": .tooOld(.install), "b": try status([["slug": "chores", "missing": 2, "old": 1]])], name: name),
                       PilotLightCopy.cardMissed(app: "Chores", count: 2))
        guard case .status(let decoded) = try status([waited]) else { return XCTFail() }
        XCTAssertEqual(PilotLightCopy.missedLines(decoded.apps[0], subscriber: true), ["Sam waited 10 minutes to join."])
        XCTAssertEqual(PilotLightCopy.cardMissed(app: "Chores", count: 1),
                       "Someone opened Chores once this week while your computer couldn’t be reached, and found no saved copy. With Pilot Light, they’d have seen the latest.")
        XCTAssertEqual(PilotLightCopy.cardMissed(app: "Chores", count: 3),
                       "People opened Chores 3 times this week while your computer couldn’t be reached, and found no saved copy. With Pilot Light, they’d have seen the latest.")
    }

    /// A subscriber's week with an open of an old copy and a refused notification shows the old
    /// copy, as on Android; the plans show the refusal.
    @MainActor
    func testASubscribersOldCopyComesBeforeARefusal() throws {
        let computers = ["a": try missedStatus([["slug": "Budget", "old": 2], ["slug": "Notes", "refused": 5]])]
        XCTAssertEqual(PilotLightComputers.fact(computers, covered: true, apps: []), "Budget opened 2 times with a copy over a day old.")
        XCTAssertEqual(PilotLightComputers.fact(computers, covered: false, apps: []), "Notes had 5 notifications with no server to deliver them.")
    }

    /// An old copy may already have been the latest, so a week whose only misses are old copies
    /// shows no card, and the card's app is one with an open that found no copy.
    func testAWeekOfOnlyOldCopiesShowsNoCard() throws {
        func status(_ apps: [[String: Any]]) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": apps])))
        }
        let name: (String, String) -> String = { slug, _ in slug == "chores" ? "Chores" : "Recipe Box" }
        XCTAssertNil(PilotLightTip.line(for: ["a": try status([["slug": "chores", "old": 4]])], name: name))
        XCTAssertEqual(PilotLightTip.line(for: ["a": try status([["slug": "chores", "old": 4]]), "b": try status([["slug": "recipes", "missing": 1]])], name: name),
                       PilotLightCopy.cardMissed(app: "Recipe Box", count: 1))
    }

    /// A wait under a minute reads as such, not as "0 minutes".
    func testAShortWaitIsLessThanAMinute() throws {
        let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: [
            "active": false, "apps": [["slug": "recipes", "waits": [["name": "Sam", "seconds": 25, "at": "2026-10-23T18:30:00Z"]]]],
        ]))
        XCTAssertEqual(PilotLightCopy.missedLines(status.apps[0], subscriber: true), ["Sam waited less than a minute to join."])
    }

    /// A wait counts from 0 up to the connector's longest, 8 days, as the connector counts one,
    /// so no computer can send one the line can't say.
    func testAWaitPastTheLongestCountedReadsAsTheLongest() throws {
        for (seconds, line) in [("9223372036854775807", "Sam waited 8 days to join."), ("-9223372036854775808", "Sam waited less than a minute to join.")] {
            let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(
                #"{"active":false,"apps":[{"slug":"recipes","waits":[{"name":"Sam","seconds":\#(seconds),"at":"2026-10-23T18:30:00Z"}]}]}"#.utf8))
            XCTAssertEqual(PilotLightCopy.missedLines(status.apps[0], subscriber: true), [line], seconds)
        }
    }

    /// Notifications the relay didn't deliver past its line of phones are counted, so the line
    /// never says nothing was missed. Pilot Light doesn't fix them, so they offer it nothing.
    func testAHeldBackNotificationIsCountedNotMissed() throws {
        let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(
            #"{"active":true,"apps":[{"slug":"chores","refused":0,"phoneLimit":3,"waits":[],"missing":0,"old":0,"copiesOff":0}]}"#.utf8))
        XCTAssertEqual(PilotLightCopy.missedLines(status.apps[0], subscriber: true), ["3 notifications weren’t delivered."])
        XCTAssertFalse(status.apps[0].missed)
        let one = try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(#"{"active":true,"apps":[{"slug":"chores","phoneLimit":1}]}"#.utf8))
        XCTAssertEqual(PilotLightCopy.missedLines(one.apps[0], subscriber: true), ["1 notification wasn’t delivered."])
    }

    /// Each count the computer sends is its own sentence, in the singular for one.
    func testEachMissedCountIsItsOwnSentence() throws {
        func lines(_ app: [String: Any]) throws -> [String] {
            let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": [app]]))
            return PilotLightCopy.missedLines(status.apps[0], subscriber: true)
        }
        XCTAssertEqual(try lines(["slug": "a", "missing": 1]), ["Opened once with no saved copy."])
        XCTAssertEqual(try lines(["slug": "a", "missing": 3]), ["Opened 3 times with no saved copy."])
        XCTAssertEqual(try lines(["slug": "a", "old": 1]), ["Opened once with a copy over a day old."])
        XCTAssertEqual(try lines(["slug": "a", "old": 3]), ["Opened 3 times with a copy over a day old."])
        XCTAssertEqual(try lines(["slug": "a", "refused": 1]), ["1 notification had no server to deliver it."])
        XCTAssertEqual(try lines(["slug": "a", "refused": 4]), ["4 notifications had no server to deliver them."])
        XCTAssertEqual(try lines(["slug": "a", "waits": [["name": "Sam", "seconds": 7200]]]), ["Sam waited 2 hours to join."])
        XCTAssertEqual(try lines(["slug": "a", "copiesOff": 1]), ["Opened once by someone it keeps no copy for."])
        XCTAssertEqual(try lines(["slug": "a", "copiesOff": 2]), ["Opened 2 times by people it keeps no copy for."])
        XCTAssertEqual(try lines(["slug": "a", "tooLarge": true]), ["Its copies are too large to send through Pilot Light."])
        XCTAssertEqual(try lines(["slug": "a"]), [], "nothing missed")
        XCTAssertEqual(try lines(["slug": "a", "refused": 4, "missing": 1, "old": 3, "waits": [["name": "Sam", "seconds": 7200]]]),
                       ["Opened once with no saved copy.", "Opened 3 times with a copy over a day old.", "4 notifications had no server to deliver them.", "Sam waited 2 hours to join."])
    }

    /// Old copies are on a subscriber's Missed This Week only: on the plans, the sheet leaves
    /// them out as its row does, and an app that missed nothing else has no row there.
    func testOnlyASubscribersMissedThisWeekListsOldCopies() throws {
        let computers = ["a": try missedStatus([["slug": "budget", "old": 3], ["slug": "chores", "old": 1, "missing": 2]])]
        XCTAssertEqual(PilotLightComputers.missed(computers, covered: true)?.map(\.lines),
                       [["Opened 3 times with a copy over a day old."], ["Opened 2 times with no saved copy.", "Opened once with a copy over a day old."]])
        XCTAssertEqual(PilotLightComputers.missed(computers, covered: false)?.map(\.lines), [["Opened 2 times with no saved copy."]])
    }

    private func missedStatus(_ apps: [[String: Any]], active: Bool = false) throws -> PilotLightStore.Computer {
        .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": active, "apps": apps])))
    }

    /// Missed This Week lists only what was missed: an app with no missed lines has no row, with
    /// Pilot Light off or on, and "Nothing missed." stands in for the rows when none has. There's
    /// no row to it before any computer has said.
    func testMissedThisWeekLeavesOutAppsThatMissedNothing() throws {
        XCTAssertEqual(PilotLightCopy.nothingMissed, "Nothing missed.")
        XCTAssertNil(PilotLightComputers.missed([:], covered: false))
        XCTAssertNil(PilotLightComputers.missed(["a": .tooOld(.install)], covered: false), "no computer has counted")
        for active in [false, true] {
            XCTAssertEqual(PilotLightComputers.missed(["a": try missedStatus([["slug": "budget"], ["slug": "chores"]], active: active)], covered: active)?.count, 0,
                           "nothing missed anywhere")
            let missed = try XCTUnwrap(PilotLightComputers.missed([
                "a": try missedStatus([["slug": "budget"], ["slug": "chores", "refused": 4]], active: active),
                "b": try missedStatus([["slug": "recipes", "missing": 1]], active: active),
                "c": .tooOld(.install),
            ], covered: active))
            XCTAssertEqual(missed.map(\.id), ["a/chores", "b/recipes"])
            XCTAssertEqual(missed.map(\.lines), [["4 notifications had no server to deliver them."], ["Opened once with no saved copy."]])
        }
    }

    /// The row's one fact is the first kind in its order that any app has, and of those the
    /// largest count or longest wait, the first app in the list on a tie. The plans speak only of
    /// what Pilot Light fixes, and a subscriber's row never says nothing was missed over a page
    /// that lists something.
    @MainActor
    func testTheMissedRowsFactTakesTheFirstKindAndTheLargestCount() throws {
        let both = [false, true]
        func fact(_ apps: [[String: Any]], covered: Bool) throws -> String? {
            PilotLightComputers.fact(["a": try missedStatus(apps)], covered: covered, apps: [])
        }
        let all: [[String: Any]] = [
            ["slug": "Budget", "missing": 1, "old": 2, "refused": 1, "copiesOff": 1, "tooLarge": true],
            ["slug": "Chores", "waits": [["name": "Ana", "seconds": 120], ["name": "Sam", "seconds": 720]], "phoneLimit": 1],
            ["slug": "Recipes", "waits": [["name": "Lee", "seconds": 720]], "missing": 3],
        ]
        for covered in both {
            XCTAssertEqual(try fact(all, covered: covered), "Sam waited 12 minutes to join Chores.", "the longest wait, the first on a tie")
            XCTAssertEqual(try fact([["slug": "Budget", "missing": 1, "old": 5], ["slug": "Recipes", "missing": 3]], covered: covered),
                           "Recipes opened 3 times with no saved copy.")
            XCTAssertEqual(try fact([["slug": "Budget", "missing": 1, "old": 5]], covered: covered), "Budget opened once with no saved copy.")
            XCTAssertEqual(try fact([["slug": "Budget", "old": 2]], covered: covered), covered ? "Budget opened 2 times with a copy over a day old." : nil)
            XCTAssertEqual(try fact([["slug": "Budget", "old": 1]], covered: covered), covered ? "Budget opened once with a copy over a day old." : nil)
            XCTAssertEqual(try fact([["slug": "Recipes", "refused": 3]], covered: covered), "Recipes had 3 notifications with no server to deliver them.")
            XCTAssertEqual(try fact([["slug": "Recipes", "refused": 1]], covered: covered), "Recipes had 1 notification with no server to deliver it.")
            XCTAssertNil(try fact([["slug": "Budget"]], covered: covered), "nothing missed")
        }
        // The plans leave out what a subscription doesn't fix.
        let unfixed: [[String: Any]] = [["slug": "Budget", "copiesOff": 2, "tooLarge": true], ["slug": "Recipes", "phoneLimit": 3]]
        XCTAssertNil(try fact(unfixed, covered: false))
        XCTAssertEqual(try fact(unfixed + [["slug": "Notes", "refused": 2]], covered: false), "Notes had 2 notifications with no server to deliver them.")
        XCTAssertEqual(try fact(unfixed + [["slug": "Notes", "refused": 2]], covered: true), "Notes had 2 notifications with no server to deliver them.")
        XCTAssertEqual(try fact(unfixed, covered: true), "Recipes had 3 notifications that weren’t delivered.")
        XCTAssertEqual(try fact([["slug": "Recipes", "phoneLimit": 1]], covered: true), "Recipes had 1 notification that wasn’t delivered.")
        XCTAssertEqual(try fact([["slug": "Budget", "copiesOff": 2, "tooLarge": true]], covered: true), "Budget opened 2 times by people it keeps no copy for.")
        XCTAssertEqual(try fact([["slug": "Budget", "copiesOff": 1]], covered: true), "Budget opened once by someone it keeps no copy for.")
        XCTAssertEqual(try fact([["slug": "Budget", "tooLarge": true]], covered: true), "Budget’s copies are too large to send through Pilot Light.")
        XCTAssertNil(try fact([], covered: true))
        // A subscriber's row has a fact exactly when the page lists something.
        let kinds: [[String: Any]] = [[:], ["waits": [["name": "Sam", "seconds": 720]]], ["missing": 1], ["old": 1], ["refused": 1],
                                      ["phoneLimit": 1], ["copiesOff": 1], ["tooLarge": true]]
        for kind in kinds {
            let computers = ["a": try missedStatus([kind.merging(["slug": "Budget"]) { $1 }])]
            XCTAssertEqual(PilotLightComputers.fact(computers, covered: true, apps: []) == nil, PilotLightComputers.missed(computers, covered: true)?.isEmpty, "\(kind)")
        }
        // Across computers, in the list's order.
        XCTAssertEqual(PilotLightComputers.fact(["b": try missedStatus([["slug": "Chores", "old": 2]]), "a": try missedStatus([["slug": "Budget", "old": 2]]), "c": .tooOld(.install)],
                                                covered: true, apps: []), "Budget opened 2 times with a copy over a day old.")
    }

    /// How It Works, the same page with Pilot Light off or on, shows the agent's line in full,
    /// once, under the answer that ends by introducing it, and its one button copies exactly it.
    @MainActor
    func testHowItWorksShowsTheAgentLineToEveryoneAndCopiesIt() throws {
        XCTAssertEqual(PilotLightHowItWorks.answers(freeMonth: false, cancelInSettings: true).first { $0.question == PilotLightHowItWorks.notificationsQuestion }?.answer,
                       "An app asks Ovenlight on your computer to send one, and our servers deliver it to you and the people you share with. Your computer sends them only while it’s awake, so a reminder for a set time needs it awake then. To add them to your apps, give your agent this line:")
        XCTAssertEqual(PilotLightCopy.agentLine,
                       "Add Ovenlight notifications to my apps for the moments someone should hear about, like a chore assigned to them.")
        let (shown, window) = try elements(PilotLightCopy.agentLine, in: PilotLightHowItWorks())
        defer { window.isHidden = true }
        XCTAssertEqual(shown.count, 1)
        let button = try XCTUnwrap(try elements(PilotLightCopy.copyLine, in: window.rootViewController!.view).first)
        XCTAssertEqual(try elements(PilotLightCopy.copyLine, in: window.rootViewController!.view).count, 1)
        UIPasteboard.general.string = ""
        XCTAssertTrue(button.accessibilityActivate())
        XCTAssertEqual(UIPasteboard.general.string, PilotLightCopy.agentLine)
    }

    /// The view, laid out in a window the caller hides, and its accessibility elements that
    /// read as `label`.
    @MainActor
    private func elements<Root: View>(_ label: String, in root: Root) throws -> ([NSObject], UIWindow) {
        let host = UIHostingController(rootView: root)
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        window.rootViewController = host
        window.makeKeyAndVisible()
        host.view.layoutIfNeeded()
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 0.5))
        return (try elements(label, in: host.view), window)
    }

    /// The distinct accessibility elements under `view` that read as `label`.
    @MainActor
    private func elements(_ label: String, in view: UIView) throws -> [NSObject] {
        // A scroll view's elements are reached both as its elements and through its subviews.
        var seen: Set<ObjectIdentifier> = [], found: [NSObject] = []
        func walk(_ element: NSObject) {
            guard seen.insert(ObjectIdentifier(element)).inserted else { return }
            if element.isAccessibilityElement {
                if element.accessibilityLabel == label { found.append(element) }
                return
            }
            let n = element.accessibilityElementCount()
            let children = n == NSNotFound || n == 0 ? element.accessibilityElements ?? [] : (0..<n).compactMap { element.accessibilityElement(at: $0) }
            children.compactMap { $0 as? NSObject }.forEach(walk)
            ((element as? UIView)?.subviews ?? []).forEach(walk)
        }
        walk(view)
        return found
    }

    /// While a computer's warning says its phone line is full, the footnote's phone line, which
    /// says the same, is left out. Every other state keeps it.
    func testTheLimitFootnoteHidesWhileTheLimitWarningShows() throws {
        func computer(_ json: String) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(json.utf8)))
        }
        let full = try computer(#"{"active":true,"apps":[{"slug":"chores","phoneLimit":2}]}"#)
        XCTAssertFalse(PilotLightView.showsPhoneLine(["a": full]))
        XCTAssertFalse(PilotLightView.showsPhoneLine(["a": full, "b": try computer(#"{"active":true,"apps":[{"slug":"notes"}]}"#)]), "one computer's is enough")
        XCTAssertTrue(PilotLightView.showsPhoneLine([:]))
        XCTAssertTrue(PilotLightView.showsPhoneLine(["a": .tooOld(.install)]))
        XCTAssertTrue(PilotLightView.showsPhoneLine(["a": try computer(#"{"active":true,"apps":[{"slug":"chores"}]}"#)]))
        XCTAssertTrue(PilotLightView.showsPhoneLine(["a": try computer(#"{"active":true,"sleepPhoneLimit":3,"apps":[]}"#)]), "the offline alert's own line")
        XCTAssertTrue(PilotLightView.showsPhoneLine(["a": try computer(#"{"active":false,"refused":true,"apps":[{"slug":"chores","phoneLimit":2}]}"#)]),
                      "the refused purchase's warning shows instead")
    }

    private func warning(_ json: String, apps: [String] = ["Chores"]) throws -> String? {
        let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: Data(json.utf8))
        return PilotLightComputers.warning(status, apps: apps, now: Date(timeIntervalSince1970: 1_793_640_000),
                                           locale: Locale(identifier: "en_US"), timeZone: .gmt)
    }

    /// A computer whose apps' notifications went undelivered past the relay's line warns of it,
    /// unless its purchase was refused, which comes first.
    func testAFullPhoneLineWarns() throws {
        let rest = " It was at 15 this week, so notifications to any more phones weren’t delivered. A phone counts for 30 days after its last notification. To make room, remove guests who no longer use your apps."
        XCTAssertNil(try warning(#"{"active":true,"apps":[{"slug":"chores"}]}"#))
        XCTAssertEqual(try warning(#"{"active":true,"apps":[{"slug":"chores"},{"slug":"recipes","phoneLimit":2}]}"#, apps: ["Chores", "Recipes"]),
                       "Notifications from the computer with Chores and Recipes reach up to 15 different phones in any 30 days." + rest)
        XCTAssertEqual(try warning(#"{"active":true,"computer":"Riley’s Mac","apps":[{"slug":"chores","phoneLimit":1}]}"#),
                       "Notifications from Riley’s Mac reach up to 15 different phones in any 30 days." + rest)
        XCTAssertEqual(try warning(#"{"active":true,"apps":[{"slug":"chores","phoneLimit":1}]}"#, apps: []),
                       "Notifications from your computer reach up to 15 different phones in any 30 days." + rest)
        XCTAssertEqual(try warning(#"{"active":false,"refused":true,"apps":[{"slug":"chores","phoneLimit":2}]}"#, apps: []),
                       "Pilot Light is off for one of your computers.")
    }

    /// A sleep alert past the relay's line says how many of the owner's phones it can't reach,
    /// naming the computer as the alert does, after a full phone line.
    func testASleepAlertPastItsLineWarns() throws {
        let line = " It reaches 20 phones at most, including any that got your apps’ notifications in the last 30 days. To make room, remove guests who no longer use your apps."
        XCTAssertEqual(try warning(#"{"active":true,"sleepPhoneLimit":1,"apps":[]}"#),
                       "The offline alert for the computer with Chores can’t reach 1 of your phones." + line)
        XCTAssertEqual(try warning(#"{"active":true,"sleepPhoneLimit":3,"computer":"Riley’s Mac","apps":[]}"#),
                       "The offline alert for Riley’s Mac can’t reach 3 of your phones." + line)
        XCTAssertEqual(try warning(#"{"active":true,"sleepPhoneLimit":3,"apps":[]}"#, apps: []),
                       "The offline alert for your computer can’t reach 3 of your phones." + line)
        XCTAssertEqual(try warning(#"{"active":true,"sleepPhoneLimit":3,"apps":[{"slug":"chores","phoneLimit":1}]}"#),
                       PilotLightCopy.phoneLineFull(nil, apps: ["Chores"]))
    }

    /// A mailbox the relay paused for its writes says until when, in the phone's time, ahead
    /// of a full phone line, and says nothing of a pause that ends within 5 minutes.
    func testAMailboxPausedForTheDayWarns() throws {
        XCTAssertEqual(try warning(#"{"active":true,"mailboxHeldUntil":"2026-11-03T00:00:00Z","mailboxHeldFor":"rate_limited","apps":[{"slug":"chores","phoneLimit":1}]}"#),
                       "The computer with Chores won’t send new copies until 12\u{202F}AM. It has sent as many as Pilot Light takes for now.")
        XCTAssertNil(try warning(#"{"active":true,"mailboxHeldUntil":"2026-11-02T17:24:00Z","mailboxHeldFor":"rate_limited","apps":[]}"#), "4 minutes away")
        XCTAssertNil(try warning(#"{"active":true,"mailboxHeldUntil":"2026-11-02T17:25:00Z","mailboxHeldFor":"rate_limited","apps":[]}"#), "5 minutes away")
        XCTAssertEqual(try warning(#"{"active":true,"mailboxHeldUntil":"2026-11-02T22:30:00Z","mailboxHeldFor":"rate_limited","apps":[]}"#, apps: []),
                       "One of your computers won’t send new copies until 10:30\u{202F}PM. It has sent as many as Pilot Light takes for now.")
        XCTAssertNil(try warning(#"{"active":true,"mailboxHeldUntil":"2026-11-02T00:00:00Z","mailboxHeldFor":"rate_limited","apps":[]}"#), "a pause that's over")
        XCTAssertNil(try warning(#"{"active":true,"mailboxHeldUntil":"2026-11-03T00:00:00Z","mailboxHeldFor":"not_yours","apps":[]}"#), "a refusal, not a pause")
    }

    /// A computer that turned the owner's purchase down is named by its apps, or as "your
    /// computer" when it's the owner's only one: on the plans the whole stopped line, on the
    /// list its first sentence.
    @MainActor
    func testTheStoppedLineNamesYourComputerOnlyWhenThereIsOne() throws {
        let refused = try missedStatus([], active: false)
        guard case .status(var status) = refused else { return XCTFail() }
        status.refused = true
        let rest = " Its subscription isn’t active. Subscribed on another phone? Open Ovenlight there."
        XCTAssertEqual(PilotLightComputers.warning(status, apps: ["Budget", "Chores", "Recipes"]),
                       "Pilot Light is off for the computer with Budget, Chores, and Recipes.")
        XCTAssertEqual(PilotLightComputers.warning(status, apps: ["Budget"], only: true), "Pilot Light is off for your computer.")
        XCTAssertEqual(PilotLightComputers.warning(status, apps: []), "Pilot Light is off for one of your computers.")
        let sharing = OwnerSharing.shared
        defer { sharing.forget() }
        func machine(_ host: String, _ apps: [String]) -> OwnerSharing.Machine {
            OwnerSharing.Machine(adminHost: host, apps: apps.map {
                AdminApp(slug: $0.lowercased(), name: $0, url: "https://\($0.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0)
            })
        }
        sharing.useFixture([machine("a", ["Budget", "Chores"])])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status)], bought: false).map(\.text), ["Pilot Light is off for your computer." + rest])
        XCTAssertEqual(PilotLightMissedPage.closing(["a": .status(status)]), "Your computer keeps these counts, and they never reach our servers.")
        sharing.useFixture([machine("a", ["Budget", "Chores"]), machine("b", ["Recipes"])])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status), "b": .tooOld(.install)], bought: false).map(\.text),
                       ["Pilot Light is off for the computer with Budget and Chores." + rest,
                        PilotLightCopy.update(.install, computers: 1, owned: 2)])
        XCTAssertEqual(PilotLightMissedPage.closing(["a": .status(status), "b": .tooOld(.install)]), "Your computers keep these counts, and they never reach our servers.")
        // The stopped lines come first and together, whatever sorts between them.
        sharing.useFixture([machine("a", ["Budget"]), machine("b", ["Chores"]), machine("c", ["Recipes"])])
        let full = try missedStatus([["slug": "chores", "phoneLimit": 1]], active: true)
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status), "b": full, "c": .status(status)], bought: false).map(\.text), [
            "Pilot Light is off for the computer with Budget.",
            "Pilot Light is off for the computer with Recipes. Their subscription isn’t active. Subscribed on another phone? Open Ovenlight there.",
            PilotLightCopy.phoneLineFull(nil, apps: ["Chores"]),
        ])
    }

    /// The stopped line asks about another phone only on a phone that never bought Pilot Light,
    /// with one stopped computer and with several. Until the phone's purchases are read, the
    /// stopped line waits, so it shows once at its length, and the other lines show meanwhile.
    @MainActor
    func testTheStoppedLineAsksAboutAnotherPhoneOnlyIfThisOneNeverBought() throws {
        guard case .status(var status) = try missedStatus([], active: false) else { return XCTFail() }
        status.refused = true
        let sharing = OwnerSharing.shared
        defer { sharing.forget() }
        func machine(_ host: String, _ app: String) -> OwnerSharing.Machine {
            OwnerSharing.Machine(adminHost: host, apps: [
                AdminApp(slug: app.lowercased(), name: app, url: "https://\(app.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0),
            ])
        }
        let question = " Subscribed on another phone? Open Ovenlight there."
        sharing.useFixture([machine("a", "Budget")])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status)], bought: true).map(\.text),
                       ["Pilot Light is off for your computer. Its subscription isn’t active."])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status)], bought: false).map(\.text),
                       ["Pilot Light is off for your computer. Its subscription isn’t active." + question])
        sharing.useFixture([machine("a", "Budget"), machine("b", "Chores")])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status), "b": .status(status)], bought: true).map(\.text),
                       ["Pilot Light is off for the computer with Budget.", "Pilot Light is off for the computer with Chores. Their subscription isn’t active."])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status), "b": .status(status)], bought: false).map(\.text),
                       ["Pilot Light is off for the computer with Budget.", "Pilot Light is off for the computer with Chores. Their subscription isn’t active." + question])
        XCTAssertEqual(PilotLightComputers.warnings(["a": .status(status), "b": .tooOld(.install)], bought: nil).map(\.text),
                       [PilotLightCopy.update(.install, computers: 1, owned: 2)], "purchases not yet read")
    }

    /// A computer the relay refused for its subscription's limit says so in the stopped line's
    /// second sentence, with no question about another phone whether this one bought or not, and
    /// "Their" for several. Support's closing says so and how to add the computers, on the plans
    /// and in a covering phone's row, and a code this version doesn't know reads as an ended
    /// subscription. Refused for different reasons, each reason follows the last computer refused
    /// for it.
    @MainActor
    func testAComputerPastItsSubscriptionsLimitSaysSo() throws {
        func refused(_ code: String) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "refused": true, "refusedFor": code, "apps": []])))
        }
        let full = try refused("too_many_connectors"), closed = try refused("closed"), ended = try refused("not_subscribed")
        let sharing = OwnerSharing.shared
        defer { sharing.forget() }
        func machine(_ host: String, _ app: String) -> OwnerSharing.Machine {
            OwnerSharing.Machine(adminHost: host, apps: [
                AdminApp(slug: app.lowercased(), name: app, url: "https://\(app.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0),
            ])
        }
        let limit = "subscription already covers 10 other computers. A place frees up 30 days after one of them stops using it."
        let notActive = "Its subscription isn’t active. Subscribed on another phone? Open Ovenlight there."
        let closedOne = "Support closed its subscription to all but the computers it named. To add this one, tap Contact Us in Settings and send the code that ovenlight pilot-light shows on it."
        let closedSeveral = "Support closed their subscription to all but the computers it named. To add them, tap Contact Us in Settings and send the codes that ovenlight pilot-light shows on them."
        sharing.useFixture([machine("a", "Budget")])
        for bought in [true, false] {
            XCTAssertEqual(PilotLightComputers.warnings(["a": full], bought: bought).map(\.text), ["Pilot Light is off for your computer. Its " + limit], "bought: \(bought)")
            XCTAssertEqual(PilotLightComputers.warnings(["a": closed], bought: bought).map(\.text), ["Pilot Light is off for your computer. " + closedOne], "bought: \(bought)")
        }
        XCTAssertEqual(PilotLightComputers.warnings(["a": ended], bought: false).map(\.text), ["Pilot Light is off for your computer. " + notActive])
        XCTAssertEqual(PilotLightComputers.warnings(["a": try refused("a_new_code")], bought: false).map(\.text), ["Pilot Light is off for your computer. " + notActive])
        sharing.useFixture([machine("a", "Budget"), machine("b", "Chores"), machine("c", "Recipes"), machine("d", "Todos")])
        XCTAssertEqual(PilotLightComputers.warnings(["a": full, "b": full], bought: false).map(\.text),
                       ["Pilot Light is off for the computer with Budget.", "Pilot Light is off for the computer with Chores. Their " + limit])
        XCTAssertEqual(PilotLightComputers.warnings(["a": closed, "b": closed], bought: true).map(\.text),
                       ["Pilot Light is off for the computer with Budget.", "Pilot Light is off for the computer with Chores. " + closedSeveral])
        XCTAssertEqual(PilotLightComputers.warnings(["a": full, "b": closed, "c": ended, "d": full], bought: false).map(\.text), [
            "Pilot Light is off for the computer with Recipes. " + notActive,
            "Pilot Light is off for the computer with Budget.",
            "Pilot Light is off for the computer with Todos. Their " + limit,
            "Pilot Light is off for the computer with Chores. " + closedOne,
        ])
        // A covering phone's row for the computer says the same.
        guard case .status(let status) = closed else { return XCTFail("a status") }
        XCTAssertEqual(PilotLightComputers.warning(status, apps: ["Budget"]), "Pilot Light is off for the computer with Budget. " + closedOne)
    }

    /// A computer with no place under its subscription doesn't cover: a phone with no purchase of
    /// its own shows the plans, Settings' row says nothing and no Offline Alert row shows. On a
    /// phone whose own purchase covers, no row shows either, since the relay won't watch it, and
    /// its line says why.
    @MainActor
    func testAComputerWithNoPlaceDoesntCover() throws {
        let fields: [String: Any] = ["active": false, "refused": true, "refusedFor": "too_many_connectors", "proof": "apple:" + signedTransaction("1000"), "alerts": true, "apps": []]
        let status = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: fields))
        let computers: [String: PilotLightStore.Computer] = ["a": .status(status)]
        let coverage = PilotLightStore.coverage(entitled: false, computers: computers, remembered: [:], ended: [], now: .now)
        XCTAssertEqual(coverage, .none)
        XCTAssertEqual(PilotLightStore.offer(coverage, looking: false, anotherSubscription: false), .plans(looking: false))
        XCTAssertNil(PilotLightCopy.settingsRow(active: coverage != .none, lapse: nil, notificationsOff: false, computerHasIt: false))
        XCTAssertEqual(PilotLightComputers.withSleepAlert(computers, covered: coverage != .none), [])

        XCTAssertEqual(PilotLightComputers.withSleepAlert(computers, covered: true), [])
        XCTAssertEqual(PilotLightComputers.warning(status, apps: ["Budget"]),
                       "Pilot Light is off for the computer with Budget. Its subscription already covers 10 other computers. A place frees up 30 days after one of them stops using it.")
    }

    /// The plans page's line for computers that need an Ovenlight update, for each way they get
    /// it: for the owner's one computer, one of several, a number of them, and all of them. With
    /// both ways at once, one line counts them all and says to install on each. It follows the
    /// stopped line and comes before any other computer's warning.
    @MainActor
    func testThePlansPageUpdateLines() throws {
        let sharing = OwnerSharing.shared
        defer { sharing.forget() }
        func lines(_ owned: [String], _ computers: [String: PilotLightStore.Computer]) -> [String] {
            sharing.useFixture(owned.map { OwnerSharing.Machine(adminHost: $0, apps: []) })
            return PilotLightComputers.warnings(computers, bought: false).map(\.text)
        }
        let itself = " Pilot Light starts after Ovenlight updates there. It usually updates itself within a few days, with nothing for you to do."
        let install = " Pilot Light starts after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector."
        XCTAssertEqual(lines(["a"], ["a": .tooOld(.itself)]),
                       ["Pilot Light starts on your computer after Ovenlight updates there. It usually updates itself within a few days, with nothing for you to do."])
        XCTAssertEqual(lines(["a"], ["a": .tooOld(.install)]),
                       ["Pilot Light starts on your computer after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector."])
        let three = ["a", "b", "c"]
        for (update, rest) in [(PilotLightStore.Update.itself, itself), (.install, install)] {
            XCTAssertEqual(lines(three, ["a": .tooOld(update)]), ["On one of your computers," + rest])
            XCTAssertEqual(lines(three, ["a": .tooOld(update), "b": .tooOld(update)]), ["On 2 of your computers," + rest])
            XCTAssertEqual(lines(three, ["a": .tooOld(update), "b": .tooOld(update), "c": .tooOld(update)]), ["On your computers," + rest])
        }
        let bothKinds = " Pilot Light starts after Ovenlight updates there. Not all of them update themselves, so run the install command at ovenlight.app/docs/connector on each."
        XCTAssertEqual(lines(three, ["a": .tooOld(.install), "b": .tooOld(.itself)]), ["On 2 of your computers," + bothKinds])
        XCTAssertEqual(lines(["a", "b"], ["a": .tooOld(.install), "b": .tooOld(.itself)]), ["On your computers," + bothKinds])
        XCTAssertEqual(lines(three, ["a": .tooOld(.install), "b": .tooOld(.itself), "c": .tooOld(.install)]), ["On your computers," + bothKinds])
        XCTAssertEqual(lines(["a", "b", "c", "d"], ["a": .tooOld(.itself), "b": .tooOld(.itself), "c": .tooOld(.install)]),
                       ["On 3 of your computers," + bothKinds])
        // Plain words, after a computer's stopped line, which stays its own.
        var refused = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": []]))
        refused.refused = true
        sharing.useFixture(["a", "b"].map { OwnerSharing.Machine(adminHost: $0, apps: []) })
        let both = PilotLightComputers.warnings(["a": .status(refused), "b": .tooOld(.itself)], bought: false)
        XCTAssertEqual(both.map(\.text), ["Pilot Light is off for one of your computers. " + PilotLightCopy.stoppedRest(several: false, bought: false), "On one of your computers," + itself])
        XCTAssertEqual(both.map(\.plain), [true, true])
        // And before another computer's warning, so the plain lines read together.
        sharing.useFixture(["a", "b", "c"].map { OwnerSharing.Machine(adminHost: $0, apps: []) })
        let full = try missedStatus([["slug": "chores", "phoneLimit": 1]], active: true)
        let mixed = PilotLightComputers.warnings(["a": full, "b": .status(refused), "c": .tooOld(.install)], bought: false)
        XCTAssertEqual(mixed.map(\.text), ["Pilot Light is off for one of your computers. " + PilotLightCopy.stoppedRest(several: false, bought: false),
                                           "On one of your computers," + install, PilotLightCopy.phoneLineFull(nil, apps: [])])
        XCTAssertEqual(mixed.map(\.plain), [true, true, false])
    }

    /// While a free month is offered and no computer can take Pilot Light yet, the plans page's
    /// update line ends by saying the free month starts on subscribing: for the owner's one
    /// computer and for all of several, in each kind. Never with no free month, or while
    /// another computer can take it.
    @MainActor
    func testTheUpdateLineSaysWhenTheFreeMonthStarts() {
        let sharing = OwnerSharing.shared
        defer { sharing.forget() }
        func line(_ owned: [String], _ computers: [String: PilotLightStore.Computer], freeMonth: Bool = true) -> String? {
            sharing.useFixture(owned.map { OwnerSharing.Machine(adminHost: $0, apps: []) })
            return PilotLightComputers.warnings(computers, bought: false, freeMonth: freeMonth).last?.text
        }
        let starts = " Your free month starts when you subscribe, not when Pilot Light does."
        let three = ["a", "b", "c"]
        for update in [PilotLightStore.Update.itself, .install] {
            XCTAssertEqual(line(["a"], ["a": .tooOld(update)]), PilotLightCopy.update(update, computers: 1, owned: 1) + starts)
            let all: [String: PilotLightStore.Computer] = ["a": .tooOld(update), "b": .tooOld(update), "c": .tooOld(update)]
            XCTAssertEqual(line(three, all), PilotLightCopy.update(update, computers: 3, owned: 3) + starts)
            XCTAssertEqual(line(three, all, freeMonth: false), PilotLightCopy.update(update, computers: 3, owned: 3), "all, no free month")
            XCTAssertEqual(line(["a"], ["a": .tooOld(update)], freeMonth: false), PilotLightCopy.update(update, computers: 1, owned: 1), "no free month")
            XCTAssertEqual(line(three, ["a": .tooOld(update)]), PilotLightCopy.update(update, computers: 1, owned: 3), "one of several")
        }
        let bothKinds: [String: PilotLightStore.Computer] = ["a": .tooOld(.install), "b": .tooOld(.itself)]
        XCTAssertEqual(line(["a", "b"], bothKinds), PilotLightCopy.updateBothKinds(computers: 2, owned: 2) + starts)
        XCTAssertEqual(line(["a", "b"], bothKinds, freeMonth: false), PilotLightCopy.updateBothKinds(computers: 2, owned: 2), "both kinds, no free month")
        XCTAssertEqual(line(three, bothKinds), PilotLightCopy.updateBothKinds(computers: 2, owned: 3), "2 of 3")
        XCTAssertEqual(line(three, ["a": .tooOld(.itself), "b": .tooOld(.itself)]), PilotLightCopy.update(.itself, computers: 2, owned: 3),
                       "2 of 3, a single kind")
    }

    /// The subscriber's line for a computer that needs an Ovenlight update names it by its apps,
    /// up to three and then how many more, as one of the owner's computers with none, and as
    /// their computer when it's their only one.
    func testTheSubscribersUpdateLineNamesTheComputer() {
        XCTAssertEqual(PilotLightCopy.update(.itself, apps: ["Budget"], only: true),
                       "Pilot Light starts on your computer after Ovenlight updates there, usually within a few days. If it takes longer, you or your agent can run the install command at ovenlight.app/docs/connector.")
        XCTAssertEqual(PilotLightCopy.update(.install, apps: ["Budget"], only: true),
                       "Pilot Light starts on your computer after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector.")
        XCTAssertEqual(PilotLightCopy.update(.itself, apps: ["Budget"], only: false),
                       "Pilot Light starts on the computer with Budget after Ovenlight updates there, usually within a few days. If it takes longer, you or your agent can run the install command at ovenlight.app/docs/connector on that computer.")
        XCTAssertEqual(PilotLightCopy.update(.install, apps: [], only: false),
                       "Pilot Light starts on one of your computers after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector.")
        let install = " after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector."
        for (apps, named) in [(["Budget", "Chores"], "Budget and Chores"), (["Budget", "Chores", "Recipes"], "Budget, Chores, and Recipes"),
                              (["Budget", "Chores", "Recipes", "Notes"], "Budget, Chores, and 2 more apps"),
                              (["Budget", "Chores", "Recipes", "Notes", "Coach"], "Budget, Chores, and 3 more apps")] {
            XCTAssertEqual(PilotLightCopy.update(.install, apps: apps, only: false), "Pilot Light starts on the computer with " + named + install)
        }
        // On iPhone, each shows the address as one link that never breaks inside.
        let lines = [PilotLightCopy.update(.itself, apps: ["Budget"], only: true), PilotLightCopy.update(.install, apps: [], only: false),
                     PilotLightCopy.update(.install, computers: 1, owned: 1), PilotLightCopy.updateBothKinds(computers: 2, owned: 3)]
        for line in lines {
            let shown = PilotLightCopy.linkingDocs(line)
            XCTAssertEqual(String(shown.characters).replacingOccurrences(of: "\u{2060}", with: ""), line)
            let links = shown.runs.compactMap { run in run.link.map { ($0, String(shown[run.range].characters)) } }
            XCTAssertEqual(links.map(\.0), [URL(string: "https://ovenlight.app/docs/connector#install")!], "\(line): the page's install section")
            XCTAssertEqual(links.map(\.1), ["ovenlight.app/\u{2060}docs/\u{2060}connector"], line)
        }
    }

    /// Under "You’re Subscribed", the line saying when Pilot Light starts shows only for this
    /// iPhone's purchase while no computer has Pilot Light, not while every computer needs the
    /// update (whose lines show in its place) or one refuses the purchase, and only once the look
    /// has finished, so a computer that takes the purchase at once never flashes it.
    func testTheLineUnderYoureSubscribedWaitsForTheLook() {
        let one = "Pilot Light starts once this phone reaches your computer, which happens while Ovenlight is open and your computer is awake."
        let several = "Pilot Light starts on each computer once this phone reaches it, which happens while Ovenlight is open and that computer is awake."
        func coming(own: Bool = true, computerHasIt: Bool = false, lookFinished: Bool = true, refused: Bool = false, only: Bool = true) -> String? {
            PilotLightComputers.coming(own: own, signedIn: true, ownerEnabled: true, computerHasIt: computerHasIt, lookFinished: lookFinished, refused: refused, only: only)
        }
        XCTAssertEqual(coming(), one)
        XCTAssertEqual(coming(only: false), several)
        XCTAssertNil(coming(own: false), "covered by a computer's purchase, which is on")
        XCTAssertNil(coming(computerHasIt: true), "under Pilot Light Is On")
        XCTAssertNil(coming(lookFinished: false), "its hand-off not yet ended")
        XCTAssertNil(coming(refused: true), "this phone reached the computer that refuses it, whose stopped line says so")
    }

    /// Not signed in to its computers, a subscriber's page says so under "You’re Subscribed", in
    /// place of when Pilot Light starts, which nothing reaches until it signs in. With owner
    /// mode off it says where to sign in; on with no account, Settings shows the way already. Not
    /// for a purchase this phone doesn't hold.
    @MainActor
    func testTheSubscribersPageSaysWhenThisPhoneIsSignedOut() {
        let signedOut = "This phone isn’t signed in to your computers. To see them here, tap Use My Own Computers in Settings and sign in."
        let signIn = "This phone isn’t signed in to your computers. Sign in to see them here."
        func coming(own: Bool = true, ownerEnabled: Bool = false, computerHasIt: Bool = false, lookFinished: Bool = true,
                    refused: Bool = false) -> String? {
            PilotLightComputers.coming(own: own, signedIn: false, ownerEnabled: ownerEnabled, computerHasIt: computerHasIt,
                                       lookFinished: lookFinished, refused: refused, only: true)
        }
        XCTAssertEqual(coming(), signedOut, "owner mode off")
        XCTAssertEqual(coming(ownerEnabled: true), signIn, "owner mode on with no account")
        XCTAssertEqual(coming(lookFinished: false), signedOut, "no look to wait for while signed out")
        XCTAssertEqual(coming(computerHasIt: true, refused: true), signedOut, "what it last heard of its computers")
        XCTAssertNil(coming(own: false), "covered by a computer's purchase")
        // The page reads signed in as Settings' Sign Out does: owner mode on with an account.
        let login = NodeState.needsLogin(URL(string: "https://login.tailscale.com/a/test")!)
        XCTAssertFalse(NodeManager.ownerSignedIn(ownerEnabled: true, state: login, hasAccount: false, tailnetSeen: true), "a login that expired")
        XCTAssertFalse(NodeManager.ownerSignedIn(ownerEnabled: true, state: .idle, hasAccount: false, tailnetSeen: false), "a sign-in never finished")
        XCTAssertFalse(NodeManager.ownerSignedIn(ownerEnabled: false, state: .idle, hasAccount: false, tailnetSeen: true), "signed out")
        XCTAssertTrue(NodeManager.ownerSignedIn(ownerEnabled: true, state: .idle, hasAccount: false, tailnetSeen: true), "restarting, its tailnet remembered")
        XCTAssertTrue(NodeManager.ownerSignedIn(ownerEnabled: true, state: .ready, hasAccount: true, tailnetSeen: false))
    }

    /// Settings keeps Pilot Light while this phone holds a subscription, signed in to its
    /// computers or not, so Manage Subscription and Request a Refund stay a tap away.
    @MainActor
    func testSettingsKeepsPilotLightForASignedOutSubscriber() {
        XCTAssertTrue(SettingsView.showsPilotLight(ownerEnabled: false, subscribed: true), "signed out, subscribed")
        XCTAssertFalse(SettingsView.showsPilotLight(ownerEnabled: false, subscribed: false), "signed out, not subscribed")
        XCTAssertTrue(SettingsView.showsPilotLight(ownerEnabled: true, subscribed: false), "signed in")
        XCTAssertTrue(SettingsView.showsPilotLight(ownerEnabled: true, subscribed: true), "signed in, subscribed")
    }

    /// Sign Out, and Stop Using My Own Computers before a sign-in, say a subscription this phone
    /// holds keeps renewing and where Pilot Light stays, only while it renews: a canceled one
    /// ends by itself. With the last payment failed, in Apple's grace period or billing retry,
    /// they say the App Store keeps trying instead.
    @MainActor
    func testSigningOutNamesARenewingSubscription() {
        let renews = " Your Pilot Light subscription keeps renewing until you cancel it. Pilot Light stays in Settings, so you can manage it there."
        let failing = " Your last Pilot Light payment didn\u{2019}t go through. The App Store keeps trying, and your subscription renews if a try goes through. Pilot Light stays in Settings, so you can fix the payment or cancel there."
        for (signedIn, title) in [(true, "Sign Out of Your Computers?"), (false, "Stop Using Your Own Computers?")] {
            let plain = OwnerRemoval.words(signedIn: signedIn, transaction: nil, willAutoRenew: true, lapsing: false)
            XCTAssertEqual(plain.title, title)
            XCTAssertFalse(plain.message.contains("Pilot Light"), "not subscribed: \(plain.message)")
            let renewing = OwnerRemoval.words(signedIn: signedIn, transaction: "2000000123456789", willAutoRenew: true, lapsing: false)
            XCTAssertEqual(renewing.title, title)
            XCTAssertEqual(renewing.message, plain.message + renews, title)
            let canceled = OwnerRemoval.words(signedIn: signedIn, transaction: "2000000123456789", willAutoRenew: false, lapsing: false)
            XCTAssertEqual(canceled.message, plain.message, "canceled, not yet ended: \(title)")
            // Billing retry: StoreKit lists no purchase, and Settings says Payment Problem.
            let retrying = OwnerRemoval.words(signedIn: signedIn, transaction: nil, willAutoRenew: true, lapsing: true)
            XCTAssertEqual(retrying.title, title)
            XCTAssertEqual(retrying.message, plain.message + failing, "billing retry: \(title)")
            // A grace period: the purchase still covers, but the renewal has already failed.
            let grace = OwnerRemoval.words(signedIn: signedIn, transaction: "2000000123456789", willAutoRenew: true, lapsing: true)
            XCTAssertEqual(grace.message, plain.message + failing, "grace period: \(title)")
        }
    }

    /// The Missed list names each computer, by its own name or else its apps, only once two have
    /// missed something, and two computers that turned a purchase down share one sentence saying
    /// what to do, after the last one's.
    @MainActor
    func testMissedThisWeekNamesEachComputerWhenTwoMissedSomething() throws {
        let sharing = OwnerSharing.shared
        defer { sharing.forget() }
        sharing.useFixture([("mac", "Budget"), ("pc", "Chores")].map { host, app in
            OwnerSharing.Machine(adminHost: host, apps: [
                AdminApp(slug: app.lowercased(), name: app, url: "https://\(app.lowercased()).tail1.ts.net", online: true, shareable: true, guests: 0),
            ])
        })
        func computer(_ fields: [String: Any]) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false].merging(fields) { $1 })))
        }
        let mac = try computer(["computer": "Riley’s MacBook", "refused": true, "apps": [["slug": "budget", "old": 2]]])
        let pc = try computer(["apps": [["slug": "chores", "missing": 1]]])
        XCTAssertEqual(PilotLightMissedPage.sections(["mac": mac, "pc": pc], covered: true).map(\.title), ["Riley’s MacBook", "The computer with Chores"])
        XCTAssertEqual(PilotLightMissedPage.sections(["mac": mac, "pc": try computer(["apps": [["slug": "chores"]]])], covered: true).map(\.title), [nil],
                       "only one computer missed something")
        let refusing = try computer(["refused": true, "apps": [["slug": "chores", "missing": 1]]])
        XCTAssertEqual(PilotLightComputers.warnings(["mac": mac, "pc": refusing], bought: false).map(\.text), [
            "Pilot Light is off for the computer with Budget.",
            "Pilot Light is off for the computer with Chores. Their subscription isn’t active. Subscribed on another phone? Open Ovenlight there.",
        ])
    }

    /// With Reduce Motion the Pilot Light page moves nothing: each of its animations and its
    /// lines' arrival go through `motion`, which then gives none.
    @MainActor
    func testThePilotLightPageMovesNothingWithReduceMotion() {
        XCTAssertNil(PilotLightView.motion(.default, reduceMotion: true))
        XCTAssertNil(PilotLightView.motion(.easeInOut(duration: 0.3), reduceMotion: true))
        XCTAssertEqual(PilotLightView.motion(.default, reduceMotion: false), .default)
    }

    /// Every animation in PilotLightStore.swift goes through `PilotLightView.motion`, so none
    /// moves with Reduce Motion: each `.animation(` takes `Self.motion(`, past the one allowed
    /// below, with why. This reads the app's source.
    private static let otherAnimations: [String: String] = [
        ".opacity.animation($0)": "PilotLightLines' arrival, where $0 is what PilotLightView.motion gives",
    ]

    func testThePilotLightPagesAnimationsAllGoThroughMotion() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("Ovenlight/Sources/PilotLight/PilotLightStore.swift")
        let animation = try NSRegularExpression(pattern: #"[\w.]*\.animation\((?!Self\.motion\()[^)]*\)?"#)
        var found: [String] = []
        for line in try String(contentsOf: file, encoding: .utf8).components(separatedBy: .newlines) {
            let code = line.trimmingCharacters(in: .whitespaces)
            guard !code.hasPrefix("//") else { continue }
            found += animation.matches(in: code, range: NSRange(code.startIndex..., in: code)).compactMap { Range($0.range, in: code).map { String(code[$0]) } }
        }
        XCTAssertEqual(found, Array(Self.otherAnimations.keys), "an animation past PilotLightView.motion: \(Self.otherAnimations)")
    }

    /// VoiceOver hears a plans line once, as it lands: not again when the free month's sentence
    /// joins the update line already showing, and not while the lock, a pushed page or the Safari
    /// sheet covers it.
    /// A computer's warning that becomes the stopped line, on the same host, is said.
    @MainActor
    func testThePlansSayOnlyTheLinesThatLand() {
        let update = PilotLightComputers.Line(id: "update", text: "Update Ovenlight on your computer.", plain: true)
        let stopped = PilotLightComputers.Line(id: "stopped", text: "Riley’s MacBook stopped Pilot Light.", plain: true)
        var starts = update
        starts.text += " " + PilotLightCopy.freeMonthStarts
        XCTAssertEqual(PilotLightView.landed([update], before: [], locked: false, page: nil, policy: nil), update.text)
        XCTAssertNil(PilotLightView.landed([starts], before: [update.key], locked: false, page: nil, policy: nil), "the same line, its words changed")
        XCTAssertEqual(PilotLightView.landed([stopped, starts], before: [update.key], locked: false, page: nil, policy: nil), stopped.text, "only the new line")
        XCTAssertNil(PilotLightView.landed([stopped, starts], before: [update.key], locked: true, page: nil, policy: nil), "under the lock")
        XCTAssertNil(PilotLightView.landed([stopped, starts], before: [update.key], locked: false, page: .missed, policy: nil), "under a pushed page")
        XCTAssertNil(PilotLightView.landed([stopped, starts], before: [update.key], locked: false, page: nil, policy: PilotLightView.terms),
                     "under the Safari sheet")
        XCTAssertNil(PilotLightView.landed([], before: [update.key], locked: false, page: nil, policy: nil), "a line leaving says nothing")
        let full = PilotLightComputers.Line(id: "mac.tail1.ts.net", text: "Riley’s MacBook’s phone line is full.", plain: false)
        let refused = PilotLightComputers.Line(id: "mac.tail1.ts.net", text: "Riley’s MacBook stopped Pilot Light.", plain: true)
        XCTAssertEqual(PilotLightView.landed([refused], before: [full.key], locked: false, page: nil, policy: nil), refused.text, "a warning become the stopped line")
    }

    /// The plans' terms state the renewal in bold, with a free month and without, then the refund
    /// policy and the links, which VoiceOver reads as the words alone.
    func testThePlansTermsStateTheRenewalInBold() throws {
        let ends = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 26, hour: 15)))
        let refund = " If you cancel, you keep the time left and it won’t renew. Apple handles refund requests. Terms of Use and Privacy Policy"
        for (free, renewal, rest) in [(ends as Date?, "First payment on Dec 26, then renews until you cancel in the Settings app.", " Cancel by Dec 24 to pay nothing." + refund),
                                      (nil, "Renews until canceled.", refund)] {
            let terms = try AttributedString(markdown: PilotLightTerms.markdown(freeMonthEnds: free),
                                             options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))
            XCTAssertEqual(String(terms.characters), renewal + rest)
            let bold = terms.runs.filter { $0.inlinePresentationIntent?.contains(.stronglyEmphasized) == true }
            XCTAssertEqual(bold.map { String(terms[$0.range].characters) }.joined(), renewal)
        }
    }

    /// The plans' terms give the day the free month would end and the day to cancel by, and so
    /// does the trial reminder, with the plan's price. When am I charged? speaks of the free
    /// month only while one applies, and of the Settings app only where the App Store manages
    /// the purchase.
    func testTheFreeMonthEndsOnItsDateAndHowItWorksSaysHowToAvoidACharge() throws {
        let ends = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 26, hour: 15)))
        XCTAssertEqual(PilotLightCopy.freeMonth(ends: ends),
                       "First payment on Dec 26, then renews until you cancel in the Settings app. Cancel by Dec 24 to pay nothing.")
        let reminder = TrialReminder.content(ends: ends, price: "$4.99 a month")
        XCTAssertEqual(reminder.title, "Pilot Light: free till Dec 26")
        XCTAssertEqual(reminder.body, "If you haven’t canceled, it then renews automatically at $4.99 a month until you do. To avoid being charged, cancel by Dec 24: tap here, then Manage Subscription. Questions: ovenlight.app/support")
        // A cancel made since it was scheduled leaves it true, and the trial notice's parts stay:
        // it renews until canceled, at its price, by when and how to cancel, and who to ask.
        for part in ["If you haven’t canceled", "renews automatically at $4.99 a month until you do", "cancel by Dec 24",
                     "tap here, then Manage Subscription", "Questions: ovenlight.app/support"] {
            XCTAssertTrue(reminder.body.contains(part), part)
        }
        XCTAssertFalse(reminder.body.contains("@"), "no email address in the notification")
        func charged(_ freeMonth: Bool, _ settings: Bool) throws -> String {
            try XCTUnwrap(PilotLightHowItWorks.answers(freeMonth: freeMonth, cancelInSettings: settings).first { $0.question == "When am I charged?" }).answer
        }
        let base = "When your free month ends, or right away if you’ve had one before. After that, your plan renews each month or year until you cancel."
        XCTAssertEqual(try charged(true, true), base + " To avoid a charge, cancel at least a day before the free month ends. If notifications are on, Ovenlight reminds you in time to cancel. You can cancel any time in the Settings app.")
        XCTAssertEqual(try charged(true, false), base + " To avoid a charge, cancel at least a day before the free month ends. If notifications are on, Ovenlight reminds you in time to cancel.")
        XCTAssertEqual(try charged(false, true), base + " You can cancel any time in the Settings app.")
        XCTAssertEqual(try charged(false, false), base)
        XCTAssertEqual(PilotLightHowItWorks.answers(freeMonth: false, cancelInSettings: true).map(\.question), [
            "What if I don’t subscribe?", "Can people change things while my computer sleeps?", "When am I charged?", "How do my apps send notifications?", "When do I get an offline alert?",
            "Do two computers cost twice?", "What do invites show?", "Do guests keep a copy?", "What’s kept on our servers?",
        ])
    }

    /// Each row a short title and one plain sentence, inside the budget that keeps it to two
    /// lines; the exceptions the rows leave out are in How It Works and the sharing footer.
    func testThePitchRowsFitTheirBudget() {
        XCTAssertEqual(PilotLightPitch.rows.map(\.title), ["Your apps open with the latest", "Invites open right away",
                                                          "Our servers deliver notifications", "Know when your computer is offline"])
        for row in PilotLightPitch.rows {
            XCTAssertLessThanOrEqual(row.title.count, 34, row.title)
            XCTAssertLessThanOrEqual(row.detail.count, 75, row.detail)
            XCTAssertFalse(row.detail.contains("("), row.detail)
        }
        XCTAssertEqual(SharingCopy.starterCopyFooter("Recipe Box"),
                       "With Pilot Light, a personal invite shows a copy of Recipe Box while your computer sleeps, until the person can join. A group link waits for your computer.")
    }

    /// A subscriber who bought on this iPhone sees no store: no Upgrade, no plans, no Restore,
    /// just as one a computer covers. The store stays up through a purchase it began.
    func testASubscriberWhoBoughtHereSeesNoStore() {
        XCTAssertFalse(PilotLightView.showsStore(.own(anotherSubscription: false), purchasing: false))
        XCTAssertFalse(PilotLightView.showsStore(.own(anotherSubscription: true), purchasing: false))
        XCTAssertFalse(PilotLightView.showsStore(.status, purchasing: false))
        XCTAssertTrue(PilotLightView.showsStore(.plans(looking: false), purchasing: false))
        XCTAssertTrue(PilotLightView.showsStore(.plans(looking: true), purchasing: false))
        XCTAssertTrue(PilotLightView.showsStore(.own(anotherSubscription: false), purchasing: true), "the purchase's completion still runs")
    }

    /// The plan line names the plan and its price as the store gives it, and nothing for a
    /// product it doesn't know. In the free month it says when that ends, with the price after
    /// while it renews.
    func testThePlanLineNamesThePlanAndItsPrice() throws {
        XCTAssertEqual(PilotLightCopy.plan(PilotLightStore.yearly, price: "$39.99"), "Yearly plan, $39.99 a year")
        XCTAssertEqual(PilotLightCopy.plan(PilotLightStore.monthly, price: "$4.99"), "Monthly plan, $4.99 a month")
        XCTAssertNil(PilotLightCopy.plan("com.snowyghost.ovenlight.pilotlight.weekly", price: "$1.99"))
        let ends = try XCTUnwrap(Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 26, hour: 15)))
        XCTAssertEqual(PilotLightCopy.freeUntil(ends, plan: PilotLightStore.monthly, price: "$4.99"), "Free until Dec 26, then $4.99 a month")
        XCTAssertEqual(PilotLightCopy.freeUntil(ends, plan: PilotLightStore.yearly, price: "$39.99"), "Free until Dec 26, then $39.99 a year")
        XCTAssertEqual(PilotLightCopy.freeUntil(ends, plan: PilotLightStore.monthly, price: nil), "Free until Dec 26")
    }

    /// Past the free month, a plan that won't renew says the day it ends, with the year once
    /// that is six calendar months or more away, and no price. One that renews keeps its price,
    /// and the free month keeps its own lines, with no year.
    func testAPlanThatWontRenewSaysTheDayItEnds() throws {
        func day(_ year: Int, _ month: Int, _ day: Int) throws -> Date {
            try XCTUnwrap(Calendar.current.date(from: DateComponents(year: year, month: month, day: day, hour: 15)))
        }
        let now = try day(2026, 12, 1), monthly = PilotLightStore.monthly, yearly = PilotLightStore.yearly
        func line(_ plan: String, free: Date? = nil, paid: Date? = nil, renews: Bool) -> String? {
            PilotLightCopy.planLine(plan, price: plan == yearly ? "$39.99" : "$4.99", freeUntil: free, paidUntil: paid, renews: renews, now: now)
        }
        XCTAssertEqual(line(monthly, paid: try day(2026, 12, 28), renews: false), "Monthly plan until Dec 28")
        XCTAssertEqual(line(monthly, paid: try day(2027, 1, 28), renews: false), "Monthly plan until Jan 28")
        XCTAssertEqual(line(yearly, paid: try day(2026, 12, 28), renews: false), "Yearly plan until Dec 28")
        XCTAssertEqual(line(yearly, paid: try day(2027, 12, 28), renews: false), "Yearly plan until Dec 28, 2027")
        XCTAssertEqual(line(yearly, paid: try day(2027, 6, 1), renews: false), "Yearly plan until Jun 1, 2027", "six calendar months on")
        XCTAssertEqual(line(yearly, paid: try day(2027, 5, 31), renews: false), "Yearly plan until May 31", "a day short of six months")
        XCTAssertEqual(line(monthly, paid: try day(2026, 11, 28), renews: false), "Monthly plan, $4.99 a month", "an end already past, as in billing grace")
        XCTAssertNil(line("com.snowyghost.ovenlight.pilotlight.weekly", paid: try day(2026, 12, 28), renews: false))
        XCTAssertEqual(line(monthly, paid: try day(2026, 12, 28), renews: true), "Monthly plan, $4.99 a month")
        XCTAssertEqual(line(yearly, paid: try day(2027, 12, 28), renews: true), "Yearly plan, $39.99 a year")
        XCTAssertEqual(line(monthly, free: try day(2026, 12, 26), renews: true), "Free until Dec 26, then $4.99 a month")
        XCTAssertEqual(line(monthly, free: try day(2026, 12, 26), renews: false), "Free until Dec 26")
        XCTAssertEqual(line(monthly, free: try day(2027, 1, 5), renews: false), "Free until Jan 5", "the free month's lines keep no year")
        XCTAssertEqual(PilotLightCopy.freeMonth(ends: try day(2027, 1, 5)),
                       "First payment on Jan 5, then renews until you cancel in the Settings app. Cancel by Jan 3 to pay nothing.")
    }
}

/// Each of the owner's computers' sleep alert, as `GET /v1/pilot-light` gives it and the
/// Pilot Light screen's sheet changes it through `PUT /v1/pilot-light/alerts`.
final class PilotLightSleepAlertTests: XCTestCase {
    override func setUp() async throws {
        try await super.setUp()
        await awaitStoreKitRead()
    }

    private func status(_ fields: [String: Any]) throws -> PilotLightStatus {
        try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []].merging(fields) { $1 }))
    }

    private let us = Locale(identifier: "en_US")

    /// An offset beyond a day either way isn't a zone: it reads as none, and `zone` never multiplies it.
    func testAnOffsetBeyondADayReadsAsNone() throws {
        XCTAssertNil(try status(["utcOffset": Int.max]).utcOffset)
        XCTAssertNil(try status(["utcOffset": 1441]).utcOffset)
        XCTAssertEqual(try status(["utcOffset": -1440]).utcOffset, -1440)
        XCTAssertEqual(try status(["utcOffset": 840]).utcOffset, 840)
    }

    /// The row says On only while the relay is watching: the connector's `checkedIn`, which
    /// it sends only then, as `ovenlight status` reads it. A computer the relay refused shows no
    /// row, since the relay won't watch it, and its line says why.
    func testTheSleepAlertRowSaysWhenTheRelayIsntWatching() throws {
        let watched = try status(["alerts": true, "alertsDefault": false, "checkedIn": "2026-11-02T15:04:05.123456789-05:00"])
        XCTAssertEqual(try XCTUnwrap(watched.checkedIn).timeIntervalSince1970, 1_793_649_845.123, accuracy: 0.001, "Go's nanoseconds")
        XCTAssertEqual(SleepAlert(watched).row(watched: watched.checkedIn != nil, locale: us), "On")
        let unwatched = try status(["alerts": true, "alertsDefault": false, "quiet": ["from": "23:00", "to": "07:00"]])
        XCTAssertNil(unwatched.checkedIn)
        XCTAssertEqual(SleepAlert(unwatched).row(watched: false, locale: us), "On, not watching yet", "quiet hours or not")
        XCTAssertEqual(SleepAlert(try status(["alerts": false])).row(watched: false, locale: us), "Off")
        let elsewhere = try status(["alerts": true, "alertsDefault": false, "sleepWatchedElsewhere": true])
        XCTAssertTrue(elsewhere.watched, "another purchase's watch covers it")
        XCTAssertFalse(unwatched.watched)
        let refused = try status(["alerts": true, "alertsDefault": false, "refused": true, "refusedFor": "closed"])
        XCTAssertEqual(PilotLightComputers.withSleepAlert(["h": .status(refused)], covered: true), [])
        XCTAssertEqual(PilotLightComputers.warning(refused, apps: [], only: true), "Pilot Light is off for your computer. " + PilotLightCopy.closed(several: false))
    }

    func testTheSleepAlertRowShowsTheSetting() throws {
        let quiet = try status(["alerts": true, "alertsDefault": false, "quiet": ["from": "23:00", "to": "07:00"], "utcOffset": -300,
                                "computer": "Riley’s Mac"])
        XCTAssertEqual(quiet.quiet, QuietHours(from: "23:00", to: "07:00"))
        XCTAssertEqual(quiet.utcOffset, -300)
        XCTAssertEqual(quiet.computer, "Riley’s Mac")
        XCTAssertNil(try status(["computer": ""]).computer)
        // The row shows while Pilot Light is on.
        XCTAssertEqual(PilotLightComputers.withSleepAlert(["h": .status(quiet)], covered: true), ["h"])
        XCTAssertEqual(PilotLightComputers.withSleepAlert(["h": .status(quiet)], covered: false), [])
        // Each computer with an alert shows a row, a computer too old for Pilot Light none.
        let new = PilotLightStore.Computer.status(quiet)
        XCTAssertEqual(PilotLightComputers.withSleepAlert(["a": new, "c": .tooOld(.install)], covered: true), ["a"])
        XCTAssertEqual(PilotLightComputers.withSleepAlert(["a": new, "b": new], covered: true), ["a", "b"])
        XCTAssertEqual(PilotLightComputers.withSleepAlert(["a": new, "b": new], covered: false), [])
        // Each row's header, with several computers.
        XCTAssertEqual(PilotLightCopy.computer("Riley’s Mac", apps: ["Chores"], start: true), "Riley’s Mac")
        XCTAssertEqual(PilotLightCopy.computer(nil, apps: ["Chores", "Recipes"], start: true), "The computer with Chores and Recipes")
        XCTAssertEqual(PilotLightCopy.computer(nil, apps: [], start: true), "Your computer")
        // The phone's locale writes the times, with a narrow no-break space before PM.
        XCTAssertEqual(SleepAlert(quiet).row(locale: us), "Quiet 11\u{202F}PM to 7\u{202F}AM")
        XCTAssertEqual(SleepAlert(try status(["alerts": true, "quiet": ["from": "22:30", "to": "06:15"]])).row(locale: us),
                       "Quiet 10:30\u{202F}PM to 6:15\u{202F}AM")
        XCTAssertEqual(SleepAlert(try status(["alerts": true, "quiet": ["from": "22:30", "to": "06:00"]])).row(locale: us),
                       "Quiet 10:30\u{202F}PM to 6\u{202F}AM", "a whole hour without its minutes")
        XCTAssertEqual(SleepAlert(quiet).row(locale: Locale(identifier: "en_GB")), "Quiet 23:00 to 7:00", "a 24-hour phone, as its locale writes times")
        XCTAssertEqual(SleepAlert(try status(["alerts": true, "alertsDefault": true])).row(locale: us), "On")
        XCTAssertEqual(SleepAlert(try status(["alerts": false])).row(locale: us), "Off")
        XCTAssertEqual(SleepAlert(try status(["alerts": false, "quiet": ["from": "23:00", "to": "07:00"]])).row(locale: us), "Off",
                       "quiet hours count for nothing with the alert off")
        XCTAssertNil(SleepAlert(try status(["alerts": true, "quiet": ["from": "23", "to": "7am"]])).quiet, "times the sheet can't show")

        // The pickers say whose time they're in, when the computer's isn't the phone's.
        let newYork = try XCTUnwrap(TimeZone(secondsFromGMT: -300 * 60))
        XCTAssertNil(SleepAlert.zone(utcOffset: -300, phone: newYork, now: .now))
        XCTAssertNil(SleepAlert.zone(utcOffset: nil, phone: .gmt, now: .now))
        XCTAssertEqual(SleepAlert.zone(utcOffset: -300, phone: .gmt, now: .now), "UTC-5")
        XCTAssertEqual(SleepAlert.zone(utcOffset: 330, phone: .gmt, now: .now), "UTC+5:30")
        XCTAssertEqual(SleepAlert.zone(utcOffset: 0, phone: newYork, now: .now), "UTC")
        XCTAssertEqual(PilotLightCopy.computersZone("UTC-5"), "In the computer’s own time (UTC-5)")
    }

    /// Only what changed goes, so a change on another of the owner's phones meanwhile stays.
    @MainActor
    func testTheSleepAlertSavesAPartialChange() async throws {
        func body(_ old: SleepAlert, _ new: SleepAlert) -> String? { SleepAlert.change(from: old, to: new).map { String(decoding: $0, as: UTF8.self) } }
        let unset = SleepAlert(on: false, isDefault: true, quiet: nil)
        XCTAssertEqual(body(unset, SleepAlert(on: true, isDefault: false, quiet: nil)), #"{"on":true}"#)
        XCTAssertEqual(body(unset, SleepAlert(on: false, isDefault: false, quiet: nil)), #"{"on":false}"#, "set to what the default was")
        // The sheet never resets the switch to the default, so an edit made while another phone pinned it leaves it.
        XCTAssertNil(body(SleepAlert(on: true, isDefault: false, quiet: nil), SleepAlert(on: true, isDefault: true, quiet: nil)))
        XCTAssertEqual(body(SleepAlert(on: true, isDefault: false, quiet: nil), SleepAlert(on: true, isDefault: true, quiet: QuietHours.overnight)),
                       #"{"quiet":{"from":"23:00","to":"07:00"}}"#)
        let on = SleepAlert(on: true, isDefault: true, quiet: nil), night = QuietHours(from: "23:00", to: "07:00")
        XCTAssertEqual(body(on, SleepAlert(on: true, isDefault: true, quiet: night)), #"{"quiet":{"from":"23:00","to":"07:00"}}"#)
        XCTAssertEqual(body(SleepAlert(on: true, isDefault: true, quiet: night), on), #"{"quiet":null}"#)
        XCTAssertEqual(body(SleepAlert(on: true, isDefault: true, quiet: night), SleepAlert(on: true, isDefault: true, quiet: QuietHours(from: "22:30", to: "07:00"))),
                       #"{"quiet":{"from":"22:30","to":"07:00"}}"#)
        XCTAssertNil(body(on, on))
        XCTAssertNil(body(on, SleepAlert(on: true, isDefault: true, quiet: QuietHours(from: "07:00", to: "07:00"))), "the connector refuses an empty window")
        XCTAssertEqual(QuietHours.time(7 * 60 + 5), "07:05")
        XCTAssertEqual(QuietHours.minutes("23:30"), 23 * 60 + 30)
        XCTAssertNil(QuietHours.minutes("24:00"))

        // It goes as JSON, with the header every change carries, and the answer is the view.
        let change = try XCTUnwrap(SleepAlert.change(from: unset, to: SleepAlert(on: true, isDefault: false, quiet: nil)))
        let request = try XCTUnwrap(AdminAPI.request(host: "a.ts.net", method: "PUT", path: "/v1/pilot-light/alerts", json: change))
        XCTAssertEqual(request.httpBody, change)
        XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
        XCTAssertEqual(request.value(forHTTPHeaderField: AdminAPI.header), "1")
        XCTAssertTrue(SleepAlert(try status(["alerts": true, "alertsDefault": false])).on)

        // A read sent before a change's answer doesn't put the older settings back.
        let store = PilotLightStore(), host = "a.ts.net"
        let before = try status(["active": false, "alerts": true, "alertsDefault": true])
        store.took([host: .status(before)], proof: "apple:jws", asked: store.alertAnswers)
        let asked = store.alertAnswers
        StubProtocol.answers = ["/v1/pilot-light/alerts": (200, [:], Data(#"{"active": false, "apps": [], "alerts": false, "alertsDefault": false, "quiet": {"from": "23:00", "to": "07:00"}, "utcOffset": -300}"#.utf8))]
        let wanted = SleepAlert(on: false, isDefault: false, quiet: night)
        try await store.changeAlerts(try XCTUnwrap(SleepAlert.change(from: SleepAlert(before), to: wanted)), on: host, session: StubProtocol.session())
        store.took([host: .status(try status(["active": false, "proof": "apple:older", "alerts": true, "alertsDefault": true]))],
                   proof: "apple:jws", asked: asked)
        guard case .status(let read) = store.computers[host] else { return XCTFail("no status") }
        XCTAssertEqual(SleepAlert(read), wanted)
        XCTAssertEqual(read.utcOffset, -300)
        XCTAssertEqual(read.proof, "apple:older", "the rest of the read stands")
        store.took([host: .status(before)], proof: "apple:jws", asked: store.alertAnswers)
        XCTAssertEqual(store.computers[host], .status(before), "a read sent after it")
    }

    /// A change sent before a Sign Out that answers after it shows nothing: the owner's
    /// computers are forgotten.
    @MainActor
    func testAChangeAnsweredAfterASignOutShowsNothing() async throws {
        let store = PilotLightStore(), host = "a.ts.net"
        StubProtocol.answers = ["/v1/pilot-light/alerts": (200, [:], Data(#"{"active": true, "apps": [], "alerts": true, "alertsDefault": false}"#.utf8))]
        StubProtocol.onRequest = { _ in DispatchQueue.main.sync { MainActor.assumeIsolated { store.ownerForgotten() } } }
        defer { StubProtocol.onRequest = nil }
        let change = try XCTUnwrap(SleepAlert.change(from: SleepAlert(try status([:])), to: SleepAlert(on: true, isDefault: false, quiet: nil)))
        try await store.changeAlerts(change, on: host, session: StubProtocol.session())
        XCTAssertNil(store.computers[host])
        XCTAssertEqual(store.coverage, .none)
    }

    /// Under the switch, while nobody has set it: why the default is what it is.
    func testTheDefaultSaysWhy() throws {
        XCTAssertEqual(SleepAlert(try status(["alerts": false, "alertsDefault": true])).defaultNote,
                       "Off, since it’s a laptop that sleeps when closed.")
        XCTAssertEqual(SleepAlert(try status(["alerts": true, "alertsDefault": true])).defaultNote, "On, since it isn’t a laptop that sleeps when closed.")
        XCTAssertNil(SleepAlert(try status(["alerts": true, "alertsDefault": false])).defaultNote, "set by the owner")
        XCTAssertEqual(PilotLightCopy.alertMe("Riley’s Mac", apps: ["Chores"]), "Alert me when Riley’s Mac can’t be reached")
        // A view with no name: the computer by its apps, as the screen's other lines name it.
        XCTAssertEqual(PilotLightCopy.alertMe(nil, apps: ["Chores"]), "Alert me when the computer with Chores can’t be reached")
        XCTAssertEqual(PilotLightCopy.alertMe(nil, apps: []), "Alert me when your computer can’t be reached")
        XCTAssertEqual(PilotLightCopy.quietFooter("riley-mbp", apps: []),
                       "riley-mbp can sleep then without an alert. If it still can’t be reached when they end, the alert comes within about 11 minutes.")
        XCTAssertEqual(PilotLightCopy.quietFooter(nil, apps: ["Chores"]),
                       "The computer with Chores can sleep then without an alert. If it still can’t be reached when they end, the alert comes within about 11 minutes.")
        XCTAssertEqual(PilotLightCopy.quietFooter(nil, apps: []),
                       "Your computer can sleep then without an alert. If it still can’t be reached when they end, the alert comes within about 11 minutes.")
    }

    /// With notifications off, the sheet says so with a way to Settings, as the Pilot Light
    /// screen does, though the computer is away and its own settings can't change.
    @MainActor
    func testTheSleepAlertOpensSettingsWhileNotificationsAreOff() async throws {
        let host = "sheet.tailabc123.ts.net", pilot = PilotLightStore.shared, push = PushRegistration.shared
        pilot.took([host: .status(try status(["active": false, "alerts": true, "alertsDefault": true]))], proof: "apple:jws", asked: pilot.alertAnswers)
        push.authorizationRead(.denied)
        defer {
            push.authorizationRead(.authorized)
            pilot.ownerForgotten()
        }
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: SleepAlertPage(host: host, apps: ["Chores"]))
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        func find(_ label: String, in object: NSObject) -> NSObject? {
            if object.isAccessibilityElement, object.accessibilityLabel == label { return object }
            for element in object.accessibilityElements ?? [] {
                if let element = element as? NSObject, let found = find(label, in: element) { return found }
            }
            return ((object as? UIView)?.subviews ?? []).lazy.compactMap { find(label, in: $0) }.first
        }
        var button: NSObject?
        for _ in 0..<40 where button == nil {
            button = find(PilotLightCopy.openSettings, in: window)
            if button == nil { try await Task.sleep(for: .milliseconds(50)) }
        }
        let found = try XCTUnwrap(button, "no way to turn notifications on")
        XCTAssertFalse(found.accessibilityTraits.contains(.notEnabled), "off while the computer is away")
    }

    /// The page opens pushed, not as a sheet, goes back as Pilot Light lapses, since its row
    /// goes, and stays closed when it comes back.
    @MainActor
    func testTheSleepAlertClosesAsPilotLightLapses() async throws {
        final class Cover: ObservableObject { @Published var covered = true }
        struct Host: View {
            @ObservedObject var cover: Cover
            let computers: [String: PilotLightStore.Computer]
            @State private var page: PilotLightPage?
            var body: some View {
                NavigationStack {
                    Form { PilotLightComputers(computers: computers, covered: cover.covered, page: $page) }
                        .pilotLightPages($page, computers: computers, covered: cover.covered, apps: [], freeMonth: false, cancelInSettings: true)
                }
            }
        }
        let host = "lapse.tailabc123.ts.net", cover = Cover()
        let computers = [host: PilotLightStore.Computer.status(try status(["active": true, "alerts": true, "alertsDefault": false]))]
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        let root = UIViewController()
        window.rootViewController = root
        window.makeKeyAndVisible()
        defer { window.isHidden = true }
        let hosting = UIHostingController(rootView: Host(cover: cover, computers: computers))
        root.addChild(hosting)
        hosting.view.frame = root.view.bounds
        root.view.addSubview(hosting.view)
        hosting.didMove(toParent: root)
        func find(_ label: String, in object: NSObject) -> NSObject? {
            if object.isAccessibilityElement, object.accessibilityLabel?.hasPrefix(label) == true { return object }
            for element in object.accessibilityElements ?? [] {
                if let element = element as? NSObject, let found = find(label, in: element) { return found }
            }
            return ((object as? UIView)?.subviews ?? []).lazy.compactMap { find(label, in: $0) }.first
        }
        var button: NSObject?
        for _ in 0..<40 where button == nil {
            button = find(PilotLightCopy.sleepAlert, in: window)
            if button == nil { try await Task.sleep(for: .milliseconds(50)) }
        }
        let row = try XCTUnwrap(button, "no sleep alert row")
        row.accessibilityActivate()
        // Pushed in the screen's own stack, not a sheet.
        func stack(_ controller: UIViewController) -> UINavigationController? {
            controller as? UINavigationController ?? controller.children.lazy.compactMap(stack).first
        }
        func shown() -> Bool { (stack(hosting)?.viewControllers.count ?? 0) > 1 }
        for _ in 0..<40 where !shown() { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertTrue(shown(), "the page never opened")
        XCTAssertNil(root.presentedViewController ?? hosting.presentedViewController, "it opened as a sheet")
        cover.covered = false
        for _ in 0..<60 where shown() { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertFalse(shown(), "the page stayed open after Pilot Light lapsed")
        cover.covered = true
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(shown(), "the page came back with Pilot Light")
    }

    /// The connector holds the settings, so they change only while it answers: a computer
    /// listed offline shows them read-only, and says when they can change.
    @MainActor
    func testTheSheetIsReadOnlyWhileTheComputerIsAway() async throws {
        XCTAssertTrue(SleepAlertPage.unanswered(AdminError.unreachable))
        XCTAssertFalse(SleepAlertPage.unanswered(AdminError.failed("bad quiet hours")))
        XCTAssertEqual(PilotLightCopy.changeWhileOnline("Riley’s Mac", apps: []), "Change these while Riley’s Mac is online.")
        XCTAssertEqual(PilotLightCopy.changeWhileOnline(nil, apps: ["Chores", "Recipes"]),
                       "Change these while the computer with Chores and Recipes is online.")
        XCTAssertEqual(PilotLightCopy.changeWhileOnline(nil, apps: []), "Change these while your computer is online.")
    }

    /// A save the computer doesn't answer or refuses leaves the sheet as editable as before.
    @MainActor
    func testASaveWithNoAnswerLeavesTheSleepAlertEditable() async throws {
        let store = PilotLightStore(), host = "a.ts.net"
        let change = try XCTUnwrap(SleepAlert.change(from: SleepAlert(on: false, isDefault: true, quiet: nil), to: SleepAlert(on: true, isDefault: false, quiet: nil)))
        let lost = URLSessionConfiguration.ephemeral
        lost.protocolClasses = [TimedOutProtocol.self]
        do {
            try await store.changeAlerts(change, on: host, session: URLSession(configuration: lost))
            XCTFail("an unanswered change went through")
        } catch {
            XCTAssertTrue(SleepAlertPage.unanswered(error))
        }
        // An edit made while a save was out stays for the next save, which sends the failed one too.
        let first = SleepAlert(on: true, isDefault: false, quiet: nil), later = SleepAlert(on: true, isDefault: false, quiet: .overnight)
        XCTAssertEqual(SleepAlertPage.settled(later, after: first, answer: first), later)
        XCTAssertNil(SleepAlertPage.settled(first, after: first, answer: first), "the computer's answer shows again")
        XCTAssertNil(SleepAlertPage.settled(nil, after: first, answer: first))
    }

    /// An edit made from a default status goes nowhere once another phone pins the switch, and
    /// the computer's answer shows again rather than the edit.
    func testAnEditThatNoLongerSendsAnythingSettles() throws {
        let pinned = SleepAlert(on: false, isDefault: false, quiet: nil)
        let wanted = SleepAlert(on: true, isDefault: true, quiet: nil)
        XCTAssertNil(SleepAlert.change(from: pinned, to: wanted), "a default switch is never sent")
        XCTAssertNotEqual(wanted, pinned)
        XCTAssertNil(SleepAlertPage.settled(wanted, after: wanted, answer: pinned))
    }

    /// A quiet window the connector would refuse waits for the next save, and its reason stays
    /// under it rather than the sheet snapping back to the computer's window.
    func testAWaitingQuietWindowWithAProblemStaysOnScreen() throws {
        let computer = SleepAlert(on: true, isDefault: false, quiet: .overnight)
        for from in ["07:00", "07:30"] {
            let wanted = SleepAlert(on: true, isDefault: false, quiet: QuietHours(from: from, to: "07:00"))
            XCTAssertNil(SleepAlert.change(from: computer, to: wanted), "a window the connector would refuse isn't sent")
            let shown = try XCTUnwrap(SleepAlertPage.settled(wanted, after: wanted, answer: computer), from)
            XCTAssertEqual(shown.quiet, wanted.quiet)
            XCTAssertNotNil(shown.quiet?.problem)
        }
        // Saved with the switch it rode along with: the window waits on top of the new answer.
        let both = SleepAlert(on: true, isDefault: false, quiet: QuietHours(from: "07:00", to: "07:00"))
        let answer = SleepAlert(on: true, isDefault: false, quiet: nil)
        XCTAssertEqual(SleepAlertPage.settled(both, after: both, answer: answer), both)
    }

    /// The locale decides how a phone shows times, never how it sends them: Arabic and Persian
    /// phones write native digits, which the connector refuses.
    func testQuietHoursGoOutInASCIIDigitsInEveryLocale() throws {
        for minutes in 0..<24 * 60 {
            let time = QuietHours.time(minutes)
            XCTAssertTrue(time.allSatisfy { $0.isASCII }, time)
            XCTAssertEqual(time.count, 5)
            XCTAssertEqual(QuietHours.minutes(time), minutes)
        }
        let night = QuietHours(from: QuietHours.time(23 * 60), to: QuietHours.time(7 * 60))
        let on = SleepAlert(on: true, isDefault: false, quiet: nil)
        let body = try XCTUnwrap(SleepAlert.change(from: on, to: SleepAlert(on: true, isDefault: false, quiet: night)))
        XCTAssertEqual(String(decoding: body, as: UTF8.self), #"{"quiet":{"from":"23:00","to":"07:00"}}"#)
    }

    /// Times out every request, as a computer that went to sleep.
    private final class TimedOutProtocol: URLProtocol {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() { client?.urlProtocol(self, didFailWithError: URLError(.timedOut)) }
        override func stopLoading() {}
    }

    /// A change the computer refuses keeps its last answer, shows its words as the app shows a
    /// connector's, and doesn't count it away: it answered.
    @MainActor
    func testARefusedChangeShowsTheComputersWords() async throws {
        let store = PilotLightStore(), host = "a.ts.net"
        let last = try status(["active": false, "alerts": true, "alertsDefault": true])
        store.took([host: .status(last)], proof: "apple:jws", asked: store.alertAnswers)
        StubProtocol.answers = ["/v1/pilot-light/alerts": (400, ["Ovenlight-Error": "bad_request"],
                                                          Data(#"{"error":"quiet hours can't be longer than 23 hours","code":"bad_request"}"#.utf8))]
        let change = try XCTUnwrap(SleepAlert.change(from: SleepAlert(last), to: SleepAlert(on: false, isDefault: false, quiet: nil)))
        do {
            try await store.changeAlerts(change, on: host, session: StubProtocol.session())
            XCTFail("a refused change went through")
        } catch {
            XCTAssertFalse(SleepAlertPage.unanswered(error))
            XCTAssertEqual(AdminError.message(for: error), "Quiet hours can't be longer than 23 hours")
        }
        XCTAssertEqual(store.computers[host], .status(last))
    }

    /// A window the connector would refuse isn't sent, and the sheet says why.
    func testTheSheetSaysWhyAQuietWindowWontSave() {
        let on = SleepAlert(on: true, isDefault: true, quiet: nil)
        for (from, to, problem) in [("07:00", "07:00", "Quiet hours can’t start and end at the same time."),
                                    ("07:00", "06:59", "Quiet hours can’t be longer than 23 hours."),
                                    ("22:00", "21:30", "Quiet hours can’t be longer than 23 hours.")] {
            let quiet = QuietHours(from: from, to: to)
            XCTAssertEqual(quiet.problem, problem, "\(from) to \(to)")
            XCTAssertNil(SleepAlert.change(from: on, to: SleepAlert(on: true, isDefault: true, quiet: quiet)))
        }
        for (from, to) in [("07:00", "06:00"), ("23:00", "07:00"), ("00:00", "23:00")] {
            XCTAssertNil(QuietHours(from: from, to: to).problem, "\(from) to \(to): 23 hours at most")
        }
    }

    /// While its computer isn't among the owner's online ones, the row says it can't be reached,
    /// ahead of On and quiet hours, so a tap on that alert lands on a screen that says so. Off
    /// stays Off, and the row reads as before once it's back or while that isn't known.
    @MainActor
    func testTheAlertRowSaysWhenItsComputerCantBeReached() async throws {
        let quiet = try status(["alerts": true, "alertsDefault": false, "checkedIn": "2026-11-02T15:04:05Z", "quiet": ["from": "23:00", "to": "07:00"]])
        XCTAssertEqual(SleepAlert(quiet).row(watched: true, reachable: false, locale: us), "Can’t Be Reached")
        XCTAssertEqual(SleepAlert(quiet).row(watched: false, reachable: false, locale: us), "Can’t Be Reached")
        XCTAssertEqual(SleepAlert(quiet).row(watched: true, reachable: true, locale: us), "Quiet 11\u{202F}PM to 7\u{202F}AM")
        XCTAssertEqual(SleepAlert(try status(["alerts": false])).row(reachable: false, locale: us), "Off")

        let host = "away.tailabc123.ts.net"
        let computers = [host: PilotLightStore.Computer.status(quiet)]
        func row(online: Set<String>?) async throws -> String {
            let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
            let window = UIWindow(windowScene: scene)
            window.rootViewController = UIHostingController(rootView: NavigationStack {
                Form { PilotLightComputers(computers: computers, covered: true, online: online, page: .constant(nil)) }
            })
            window.makeKeyAndVisible()
            defer { window.isHidden = true }
            func find(_ object: NSObject) -> NSObject? {
                if object.isAccessibilityElement, object.accessibilityLabel?.hasPrefix(PilotLightCopy.sleepAlert) == true { return object }
                for case let element as NSObject in object.accessibilityElements ?? [] { if let found = find(element) { return found } }
                return ((object as? UIView)?.subviews ?? []).lazy.compactMap { find($0) }.first
            }
            var row: NSObject?
            for _ in 0..<40 where row == nil {
                row = find(window)
                if row == nil { try await Task.sleep(for: .milliseconds(50)) }
            }
            let found = try XCTUnwrap(row, "no sleep alert row")
            return [found.accessibilityLabel, found.accessibilityValue].compactMap { $0 }.joined(separator: ", ")
        }
        let away = try await row(online: []), back = try await row(online: [host]), unknown = try await row(online: nil)
        XCTAssertTrue(away.contains("Can’t Be Reached"), away)
        XCTAssertFalse(back.contains("Can’t Be Reached"), back)
        XCTAssertFalse(unknown.contains("Can’t Be Reached"), "not known while the owner isn't connected: \(unknown)")
    }

    /// An Offline Alert row is named whenever the owner has more than one computer, so a row under
    /// another computer's line can't read as that computer's: with a refused computer, or one
    /// without an alert, the one row there is named too. With one computer, it isn't.
    @MainActor
    func testTheAlertRowIsNamedWhenTheOwnerHasMoreThanOneComputer() async throws {
        OwnerSharing.shared.forget()
        let mac = "riley-mac.tailabc123.ts.net", pc = "sam-pc.tailabc123.ts.net"
        func computer(_ name: String, alerts: Bool = true, refused: Bool = false) throws -> PilotLightStore.Computer {
            var fields: [String: Any] = ["active": !refused, "proof": "apple:jws", "computer": name, "checkedIn": "2026-11-02T15:04:05Z"]
            if alerts { fields["alerts"] = true }
            if refused { fields.merge(["refused": true, "refusedFor": "closed"]) { $1 } }
            return .status(try status(fields))
        }
        func labels(_ computers: [String: PilotLightStore.Computer]) async throws -> [String] {
            let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
            let window = UIWindow(windowScene: scene)
            window.rootViewController = UIHostingController(rootView: NavigationStack {
                Form { PilotLightComputers(computers: computers, covered: true, page: .constant(nil)) }
            })
            window.makeKeyAndVisible()
            defer { window.isHidden = true }
            func labels(_ object: NSObject) -> [String] {
                (object.isAccessibilityElement ? [object.accessibilityLabel].compactMap { $0 } : [])
                    + (object.accessibilityElements ?? []).compactMap { $0 as? NSObject }.flatMap(labels)
                    + ((object as? UIView)?.subviews ?? []).flatMap(labels)
            }
            for _ in 0..<40 where !labels(window).contains(where: { $0.hasPrefix(PilotLightCopy.sleepAlert) }) { try await Task.sleep(for: .milliseconds(50)) }
            return labels(window)
        }
        let one = try await labels([mac: try computer("Riley’s MacBook")])
        XCTAssertFalse(one.contains("Riley’s MacBook"), "named with one computer: \(one)")
        let refused = try await labels([mac: try computer("Riley’s MacBook", refused: true), pc: try computer("Sam’s PC")])
        XCTAssertTrue(refused.contains("Sam’s PC"), "the covering computer's row unnamed: \(refused)")
        XCTAssertFalse(refused.contains("Riley’s MacBook"), "the refused computer named as if it had a row: \(refused)")
        let unset = try await labels([mac: try computer("Riley’s MacBook"), pc: try computer("Sam’s PC", alerts: false)])
        XCTAssertTrue(unset.contains("Riley’s MacBook"), "the one row unnamed: \(unset)")
    }

    /// A laptop's alert, off because nobody set it and it sleeps when closed, says why on its
    /// row. Once the owner has set it, Off is plain Off.
    func testTheAlertRowSaysWhyALaptopsAlertIsOff() throws {
        let laptop = try status(["alerts": false, "alertsDefault": true])
        XCTAssertEqual(SleepAlert(laptop).defaultNote, PilotLightCopy.offOnBattery)
        XCTAssertEqual(SleepAlert(laptop).row(locale: us), "Off for a Laptop")
        XCTAssertEqual(SleepAlert(laptop).row(reachable: false, locale: us), "Off for a Laptop")
        XCTAssertEqual(SleepAlert(try status(["alerts": false, "alertsDefault": false])).row(locale: us), "Off", "set by the owner")
        XCTAssertEqual(SleepAlert(try status(["alerts": true, "alertsDefault": true, "checkedIn": "2026-11-02T15:04:05Z"])).row(locale: us), "On")
    }

    /// While the Pilot Light screen is open, a computer whose sleep alert is on but not watched
    /// yet is looked at again soon, since it checks in within seconds of taking a purchase, and
    /// then each `lookEvery`. The looks end with the screen.
    @MainActor
    func testAnUnwatchedComputerIsLookedAtAgainWhileTheScreenIsOpen() async throws {
        let store = PilotLightStore.shared, host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        ComputersProtocol.set(host, .alerting(watched: false))
        await store.look(apps: [])
        let online = NodeManager.shared.ownersOnlineHosts
        XCTAssertTrue(PilotLightStore.awaitsWatch(store.computers, covered: store.isActive, online: online))
        XCTAssertFalse(PilotLightStore.awaitsWatch(store.computers, covered: store.isActive, online: []), "one asleep is asked nothing")
        XCTAssertFalse(PilotLightStore.awaitsWatch(store.computers, covered: false, online: online), "no row without Pilot Light")
        _ = ComputersProtocol.take()

        let looking = Task { await store.lookWhileCovered(apps: [], first: .milliseconds(100), every: .milliseconds(200)) }
        var reads = 0
        try await until {
            reads += ComputersProtocol.take().filter { $0.get && $0.host == host }.count
            return reads >= 2
        }
        XCTAssertGreaterThanOrEqual(reads, 2, "looked at again, and again")
        ComputersProtocol.set(host, .alerting(watched: true))
        reads = 0
        try await until {
            reads += ComputersProtocol.take().filter { $0.get && $0.host == host }.count
            return reads >= 2 && !PilotLightStore.awaitsWatch(store.computers, covered: store.isActive, online: online)
        }
        XCTAssertFalse(PilotLightStore.awaitsWatch(store.computers, covered: store.isActive, online: online), "watched now")
        XCTAssertGreaterThanOrEqual(reads, 2, "and still each `lookEvery` while Pilot Light is on")
        looking.cancel()
        await looking.value

        ComputersProtocol.set(host, .alerting(watched: false))
        await store.look(apps: [])
        _ = ComputersProtocol.take()
        let closed = Task { await store.lookWhileCovered(apps: [], first: .milliseconds(300)) }
        closed.cancel()
        await closed.value
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertEqual(ComputersProtocol.take().filter(\.get).count, 0, "the screen went, and its looks with it")
    }

    /// While the Pilot Light screen is open and Pilot Light is on, it looks each `lookEvery`,
    /// none sooner with every row watched, so a refund or a lapse the computer learns of shows.
    /// A look that fails leaves it on, and once a look finds it off the plans show and the looks go on.
    @MainActor
    func testAnOpenScreenLooksEachMinuteWhileCoveredAndOnceOff() async throws {
        let store = PilotLightStore.shared, host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        ComputersProtocol.set(host, .covered(proof: nil))
        await store.look(apps: [])
        XCTAssertTrue(store.isActive)
        _ = ComputersProtocol.take()

        let looking = Task { await store.lookWhileCovered(apps: [], first: .seconds(60), every: .milliseconds(200)) }
        var reads = 0
        try await until {
            reads += ComputersProtocol.take().filter { $0.get && $0.host == host }.count
            return reads >= 2
        }
        XCTAssertGreaterThanOrEqual(reads, 2, "looked at each `lookEvery`, with no sooner first look")
        ComputersProtocol.set(host, .fails)
        let events = ComputersProtocol.progress().events
        try await until { ComputersProtocol.progress().events >= events + 8 }
        XCTAssertGreaterThanOrEqual(ComputersProtocol.progress().events, events + 8, "looks that failed")
        XCTAssertTrue(store.isActive, "a look that fails leaves it on")
        ComputersProtocol.set(host, .notCovered)
        try await until { !store.isActive }
        XCTAssertFalse(store.isActive, "off now, so the plans show")
        _ = ComputersProtocol.take()
        reads = 0
        try await until {
            reads += ComputersProtocol.take().filter { $0.get && $0.host == host }.count
            return reads >= 2
        }
        XCTAssertGreaterThanOrEqual(reads, 2, "and still each `lookEvery`")
        looking.cancel()
        await looking.value
    }

    /// While the Pilot Light screen is open and Pilot Light is off, it looks each `lookEvery` too,
    /// so a purchase another phone handed a computer shows with no other change, and the owner
    /// isn't offered a second.
    @MainActor
    func testTheOpenPageSeesAPurchaseFromAnotherPhone() async throws {
        let store = PilotLightStore.shared, host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        ComputersProtocol.set(host, .notCovered)
        await store.look(apps: [])
        XCTAssertFalse(store.isActive)
        _ = ComputersProtocol.take()

        let looking = Task { await store.lookWhileCovered(apps: [], every: .milliseconds(200)) }
        var reads = 0
        try await until {
            reads += ComputersProtocol.take().filter { $0.get && $0.host == host }.count
            return reads >= 1
        }
        XCTAssertGreaterThanOrEqual(reads, 1, "looked at a `lookEvery` on")
        XCTAssertFalse(store.isActive, "still off")
        ComputersProtocol.set(host, .covered(proof: nil))
        try await until { store.isActive }
        XCTAssertTrue(store.isActive, "the next look sees the other phone's purchase")
        looking.cancel()
        await looking.value
    }
}

fileprivate extension XCTestCase {
    /// The owner's node, pretended up through `ComputersProtocol` with `hosts` listed online,
    /// the question already asked, and the store and sharing forgotten: all put back after.
    @MainActor
    func computersOnline(_ hosts: [String]) throws {
        let store = PilotLightStore.shared, nodes = NodeManager.shared, node = nodes.owner, sharing = OwnerSharing.shared
        try XCTSkipIf(store.transaction != nil || store.isLapsing, "this run holds a purchase")
        try XCTSkipIf(node.isRunning || node.state != .idle, "the owner's node runs")
        let asked = UserDefaults.standard.object(forKey: PilotLightStore.askedKey), enabled = nodes.ownerEnabled
        UserDefaults.standard.set(true, forKey: PilotLightStore.askedKey)
        addTeardownBlock { @MainActor in
            ComputersProtocol.reset()
            await node.stop()
            node.pretend(sessionsThrough: nil)
            nodes.pretend(ownerEnabled: enabled)
            store.ownerForgotten()
            sharing.forget()
            UserDefaults.standard.set(asked, forKey: PilotLightStore.askedKey)
        }
        store.ownerForgotten()
        sharing.forget()
        nodes.pretend(ownerEnabled: true)
        node.pretend(sessionsThrough: [ComputersProtocol.self])
        let peers = hosts.enumerated().map { #""p\#($0)":{"DNSName":"\#($1).","OS":"linux","Online":true,"UserID":1,"Tags":["tag:ovenlight-app-chores"]}"# }
        node.pretend(status: TailnetStatus.decode(Data(#"{"BackendState":"Running","CurrentTailnet":{"Name":"owen@","MagicDNSSuffix":"tailabc123.ts.net"},"Self":{"DNSName":"phone.tailabc123.ts.net.","OS":"iOS","UserID":1},"Peer":{\#(peers.joined(separator: ","))}}"#.utf8)))
        node.pretend(.start)
        node.pretend(.backend(state: "Running", authURL: nil))
        node.pretend(.reachable)
    }

    /// This iPhone holds `purchase` until the test ends, once the reads of StoreKit at launch and
    /// at the first return to the front, which would find none, have ended.
    @MainActor
    func holding(_ purchase: String) async throws {
        let store = PilotLightStore.shared
        try await until(5) { LauncherRefresh.shared.started > 0 }
        await LauncherRefresh.shared.run {}
        await store.refresh(handingOff: false)
        store.pretend(purchase: purchase, lapsing: false)
        addTeardownBlock { @MainActor in store.pretend(purchase: nil, lapsing: false) }
    }

    /// Waits until `done`, for at most `seconds`.
    @MainActor
    func until(_ seconds: Double = 10, _ done: () -> Bool) async throws {
        let end = Date.now + seconds
        while !done(), Date.now < end { try await Task.sleep(for: .milliseconds(20)) }
    }
}

/// StoreKit through the test session and PilotLight.storekit.
final class PilotLightStoreKitTests: XCTestCase {
    override func setUp() async throws {
        try await super.setUp()
        await awaitStoreKitRead()
    }

    /// One refresh that reads no subscription, as StoreKit can for a moment, isn't a reason to
    /// take the reminders away: a trial that is over, or won't renew, says so itself.
    @MainActor
    func testARefreshThatReadsNoSubscriptionLeavesTheTrialReminder() async throws {
        let center = UNUserNotificationCenter.current()
        addTeardownBlock { center.removePendingNotificationRequests(withIdentifiers: TrialReminder.ids) }
        for id in TrialReminder.ids {
            try await center.add(UNNotificationRequest(identifier: id, content: TrialReminder.content(ends: .now, price: "$4.99 a month"),
                                                       trigger: UNTimeIntervalNotificationTrigger(timeInterval: 3600, repeats: false)))
        }
        await TrialReminder.update(for: nil, price: "$4.99 a month", willAutoRenew: true)
        let pending = await center.pendingNotificationRequests().map(\.identifier).filter(TrialReminder.ids.contains)
        XCTAssertEqual(Set(pending), Set(TrialReminder.ids))
    }

    /// A purchase that waits for approval, as Ask to Buy holds one, says so over the plans.
    @MainActor
    func testAPurchaseWaitingForApprovalSaysSo() async {
        let store = PilotLightStore.shared
        let failure = await store.purchased(.success(.pending), apps: [])
        XCTAssertNil(failure)
        XCTAssertTrue(store.purchaseAwaitingApproval)
    }

    /// Restore where a computer covers hands back what it found: nothing of this Apple
    /// Account's, or why the App Store couldn't be asked. A cancelled sign-in says nothing. The
    /// store keeps none of it, so it ends with the visit of the screen that asked. A purchase of
    /// this Apple Account's in billing retry is one found, though it doesn't cover.
    @MainActor
    func testARestoreThatFindsNothingSaysSo() async throws {
        let pilot = PilotLightStore.shared
        let covering = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []]))
        pilot.took(["restore.tailabc123.ts.net": .status(covering)], proof: "play:token", asked: pilot.alertAnswers)
        defer { pilot.ownerForgotten() }
        XCTAssertEqual(pilot.coverage, .elsewhere)
        let none = await pilot.restore(sync: {})
        XCTAssertEqual(none, PilotLightCopy.noneToRestore)
        XCTAssertFalse(pilot.restoring)
        let offline = URLError(.notConnectedToInternet)
        let failed = await pilot.restore(sync: { throw offline })
        XCTAssertEqual(failed, offline.localizedDescription)
        let cancelled = await pilot.restore(sync: { throw StoreKitError.userCancelled })
        XCTAssertNil(cancelled, "the person cancelled")
        pilot.pretend(purchase: nil, lapsing: true)
        defer { pilot.pretend(purchase: nil, lapsing: false) }
        XCTAssertEqual(pilot.coverage, .elsewhere, "billing retry doesn't cover")
        let retrying = await pilot.restore(sync: {})
        XCTAssertNil(retrying, "this Apple Account's purchase, in billing retry")
    }


    /// A purchase shows Pilot Light on as soon as the store reads it, so the plans go: the
    /// hand-off to a computer owed it goes on after, however long that computer takes.
    @MainActor
    func testAPurchaseShowsOnBeforeItsHandOffs() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        // A computer without Pilot Light, handed some other purchase: this one is owed to it.
        let without = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": false, "apps": []]))
        store.took([host: .status(without)], proof: "play:other", asked: store.alertAnswers)
        ComputersProtocol.set(host, .notCovered)
        ComputersProtocol.set(host, slow: true)
        XCTAssertFalse(store.isActive)
        let transaction = try await session.buyProduct(identifier: "com.snowyghost.ovenlight.pilotlight.monthly")
        try await refreshed("the purchase") { store.transaction != nil }

        let began = ContinuousClock.now
        let failure = await store.purchased(.success(.success(.verified(transaction))), apps: [])
        XCTAssertNil(failure)
        XCTAssertLessThan(began.duration(to: .now), .seconds(20), "not held for the hand-off's 30 s")
        // The hand-off still goes, and lands when the computer answers. The read after it ends
        // the purchase's requests, so none lands after the test.
        try await until { ComputersProtocol.progress().holding > 0 }
        XCTAssertFalse(store.lookFinished, "the line under You’re Subscribed waits while the hand-off goes")
        ComputersProtocol.set(host, slow: false)
        var served: [ComputersProtocol.Served] = []
        func readAfterHandOff() -> Bool {
            guard let put = served.firstIndex(where: { !$0.get && $0.host == host }) else { return false }
            return served[(put + 1)...].contains { $0.get && $0.host == host }
        }
        try await until {
            while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }
            served += ComputersProtocol.take()
            return readAfterHandOff()
        }
        XCTAssertTrue(readAfterHandOff(), "\(served)")
        try await until { store.lookFinished }
        XCTAssertTrue(store.lookFinished, "read, and handed on")
    }

    /// A purchase that comes through the store's updates (Ask to Buy approved, or bought on
    /// another phone) shows the line under "You’re Subscribed" only once its hand-off to the
    /// computers has ended, as one bought here does.
    @MainActor
    func testAPurchaseFromTheStoresUpdatesShowsTheLineOnlyOnceHandedOn() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        defer { store.readsRenewal = { await PilotLightStore.renews($0) } }
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        _ = try await refreshed("no purchase before the test") { store.transaction == nil }
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        ComputersProtocol.set(host, .notCovered)
        // The open page's look has read the computer, before any purchase.
        await store.look(apps: [])
        XCTAssertFalse(store.lookFinished, "no purchase yet")
        ComputersProtocol.set(host, slow: true)
        // Each read that finds the purchase: whether the line shows then.
        var shown: [Bool] = []
        store.readsRenewal = { @MainActor transaction in
            if store.transaction != nil { shown.append(store.lookFinished) }
            return await PilotLightStore.renews(transaction)
        }
        _ = try await session.buyProduct(identifier: PilotLightStore.monthly)
        // The store's own listener for StoreKit's updates refreshes as it hears of the purchase;
        // these refreshes, as the app's return to the front makes, stand in if StoreKit is slow.
        let refreshes = Task { @MainActor in
            while store.transaction == nil { await store.refresh(); try? await Task.sleep(for: .milliseconds(100)) }
        }
        try await until(20) { !shown.isEmpty && ComputersProtocol.progress().holding > ComputersProtocol.progress().reads }
        let beforeHandOff = shown
        XCTAssertFalse(beforeHandOff.isEmpty, "the purchase never showed")
        XCTAssertFalse(beforeHandOff.contains(true), "the line showed before the hand-off ended: \(beforeHandOff)")
        XCTAssertFalse(store.lookFinished, "the line shows while the hand-off goes")
        ComputersProtocol.set(host, slow: false)
        try await until { while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }; return store.lookFinished }
        await refreshes.value
        XCTAssertTrue(store.lookFinished, "handed on")
    }

    /// Once a hand-off of the purchase has ended, a later look (each minute while Pilot Light is
    /// on, or as a computer comes online) never hides the line under "You’re Subscribed" while
    /// it reads, so nothing under it jumps.
    @MainActor
    func testALaterLookKeepsTheLineUnderYoureSubscribed() async throws {
        let store = PilotLightStore.shared
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        try await holding(signedTransaction("2000000123456789"))
        ComputersProtocol.set(host, .notCovered)
        await store.look(apps: [])
        XCTAssertTrue(store.lookFinished, "read, and handed the purchase")
        ComputersProtocol.set(host, slow: true)
        let later = Task { await store.look(apps: []) }
        try await until { store.looking && ComputersProtocol.progress().reads > 0 }
        XCTAssertTrue(store.lookFinished, "the line went while a later look read")
        ComputersProtocol.set(host, slow: false)
        while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }
        await later.value
        XCTAssertTrue(store.lookFinished)
    }

    /// A computer whose every hand-off fails is handed the purchase again at each look. The line
    /// under "You’re Subscribed" shows once the first has ended, and stays through the rest.
    @MainActor
    func testAHandOffThatFailsAtEachLookKeepsTheLine() async throws {
        let store = PilotLightStore.shared
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        try await holding(signedTransaction("2000000123456789"))
        ComputersProtocol.set(host, slow: true)
        for look in 1...3 {
            ComputersProtocol.set(host, .notCovered)
            let looking = Task { await store.look(apps: []) }
            // The reads land as the computer answers them, until the hand-off is held.
            try await until {
                let now = ComputersProtocol.progress()
                if now.holding > 0, now.reads == now.holding { while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) } }
                return ComputersProtocol.progress().holding > ComputersProtocol.progress().reads
            }
            XCTAssertEqual(store.lookFinished, look > 1, "look \(look), its hand-off under way")
            ComputersProtocol.set(host, .fails)
            while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }
            await looking.value
            XCTAssertTrue(store.lookFinished, "look \(look), its hand-off failed")
        }
    }

    /// A look the last owner started, still reading at Sign Out, never shows the line under
    /// "You’re Subscribed" for the next owner, whose computers it never read, and nor does
    /// anything the last owner's reads finished.
    @MainActor
    func testALookAcrossASignOutLeavesTheNextOwnersLineHidden() async throws {
        let store = PilotLightStore.shared
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        try await holding(signedTransaction("2000000123456789"))
        ComputersProtocol.set(host, .notCovered)
        await store.look(apps: [])
        XCTAssertTrue(store.lookFinished, "the last owner's line")
        ComputersProtocol.set(host, slow: true)
        let look = Task { await store.look(apps: []) }
        try await until { ComputersProtocol.progress().reads > 0 }
        store.ownerForgotten()
        ComputersProtocol.set(host, slow: false)
        try await until { while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }; return !store.looking }
        await look.value
        XCTAssertFalse(store.lookFinished, "the last owner's look showed the next owner's line")
        // Nor does a hand-off before the next owner's computers are read.
        await store.forward()
        XCTAssertFalse(store.lookFinished, "a hand-off before the next owner's computers were read")
    }

    /// A look closed partway (the page closed, or the computers online changed) ends its
    /// hand-off without trying it, so the line under "You’re Subscribed" stays hidden.
    @MainActor
    func testALookClosedBeforeItsHandOffLeavesTheLineHidden() async throws {
        let store = PilotLightStore.shared
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        try await holding(signedTransaction("2000000123456789"))
        ComputersProtocol.set(host, .notCovered)
        ComputersProtocol.set(host, slow: true)
        let look = Task { await store.look(apps: []) }
        try await until { ComputersProtocol.progress().reads > 0 }
        look.cancel()
        ComputersProtocol.set(host, slow: false)
        try await until { while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }; return !store.looking }
        await look.value
        XCTAssertFalse(store.lookFinished, "a closed look's hand-off counted as tried")
    }

    /// A look that can reach none of the computers still ends its hand-off, with nothing to
    /// hand, so the line under "You’re Subscribed" shows rather than waiting for them.
    @MainActor
    func testALookThatReachesNoComputerShowsTheLine() async throws {
        let store = PilotLightStore.shared
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        try await holding(signedTransaction("2000000123456789"))
        ComputersProtocol.set(host, .fails)
        await store.look(apps: [])
        XCTAssertTrue(store.computers.isEmpty, "a computer answered")
        XCTAssertTrue(store.lookFinished, "a look that reached nothing kept the line waiting")
    }

    /// A subscription that lapses and comes back keeps its original transaction, as a renewal
    /// does. A renewal keeps the line under "You’re Subscribed"; a return waits for its hand-off.
    @MainActor
    func testAPurchaseThatLapsesAndComesBackIsHandedOnAgainBeforeTheLine() async throws {
        let store = PilotLightStore.shared
        let host = "mac.tailabc123.ts.net"
        try computersOnline([host])
        let purchase = signedTransaction("2000000123456789")
        try await holding(purchase)
        ComputersProtocol.set(host, .notCovered)
        await store.look(apps: [])
        XCTAssertTrue(store.lookFinished)
        store.pretend(purchase: purchase.replacingOccurrences(of: ".c2ln", with: ".cmVuZXdlZA"), lapsing: false)
        XCTAssertTrue(store.lookFinished, "a renewal, under the same original transaction")
        store.pretend(purchase: nil, lapsing: false)
        store.pretend(purchase: purchase, lapsing: false)
        XCTAssertFalse(store.lookFinished, "back under the same original transaction, before its hand-off")
        await store.look(apps: [])
        XCTAssertTrue(store.lookFinished)
    }

    /// Restore's spinner ends with the store's read: a hand-off owed to a computer goes on
    /// after, as after a purchase, however long that computer takes.
    @MainActor
    func testRestoreDoesNotWaitForHandOffs() async throws {
        let store = PilotLightStore.shared
        let covering = "covering.tailabc123.ts.net", owed = "owed.tailabc123.ts.net"
        try computersOnline([covering, owed])
        func status(_ json: [String: Any]) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: json)))
        }
        // One computer's purchase covers, and the other, handed some other one, is owed it.
        store.took([covering: try status(["active": true, "apps": [], "proof": "play:token"]), owed: try status(["active": false, "apps": []])],
                   proof: "play:other", asked: store.alertAnswers)
        XCTAssertEqual(store.coverage, .elsewhere)
        ComputersProtocol.set(owed, .notCovered)
        ComputersProtocol.set(owed, slow: true)

        let began = ContinuousClock.now
        let found = await store.restore(sync: {})
        XCTAssertEqual(found, PilotLightCopy.noneToRestore)
        XCTAssertFalse(store.restoring)
        XCTAssertLessThan(began.duration(to: .now), .seconds(20), "not held for the hand-off's 30 s")
        try await until { ComputersProtocol.progress().holding > 0 }
        ComputersProtocol.set(owed, slow: false)
        var served: [ComputersProtocol.Served] = []
        try await until {
            while ComputersProtocol.progress().holding > 0 { ComputersProtocol.land(at: 0) }
            served += ComputersProtocol.take()
            return served.contains { !$0.get && $0.host == owed }
        }
        XCTAssertTrue(served.contains { !$0.get && $0.host == owed }, "the hand-off still goes: \(served)")
    }

    /// A person who reads dates in the Hijri calendar sees the day the App Store's Gregorian
    /// month ends, not a Hijri month's.
    func testFreeMonthEndsIsGregorian() throws {
        var hijri = Calendar(identifier: .islamicUmmAlQura)
        hijri.timeZone = try XCTUnwrap(TimeZone(identifier: "Asia/Riyadh"))
        var gregorian = Calendar(identifier: .gregorian)
        gregorian.timeZone = hijri.timeZone
        let start = try XCTUnwrap(gregorian.date(from: DateComponents(year: 2027, month: 1, day: 31, hour: 21)))
        let ends = try XCTUnwrap(PilotLightStore.freeMonthEnds(adding: 1, .month, to: start, in: hijri))
        let day = gregorian.dateComponents([.year, .month, .day, .hour], from: ends)
        XCTAssertEqual([day.year, day.month, day.day, day.hour], [2027, 2, 28, 21])
        XCTAssertNotEqual(ends, hijri.date(byAdding: .month, value: 1, to: start), "the dates don't tell the calendars apart")
    }

    /// Cancelling at any hour of the cancel-by day is at least the 24 hours Apple needs before
    /// the free month ends: for an end at midnight, just after it, and on the night after the
    /// clocks spring forward, where two days before the end day would leave 23 and a half hours.
    func testTheCancelByDayLeavesApple24Hours() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        func at(_ month: Int, _ day: Int, _ hour: Int, _ minute: Int) throws -> Date {
            try XCTUnwrap(calendar.date(from: DateComponents(year: 2027, month: month, day: day, hour: hour, minute: minute)))
        }
        // New York springs forward at 2:00 on Mar 14, 2027.
        for (ends, day, why) in try [(at(1, 5, 0, 0), 3, "at midnight"), (at(1, 5, 0, 1), 3, "just after midnight"),
                                     (at(3, 15, 0, 30), 12, "across the change")] {
            let start = PilotLightCopy.cancelBy(ends, in: calendar)
            XCTAssertEqual(calendar.component(.day, from: start), day, why)
            XCTAssertEqual(start, calendar.startOfDay(for: start), why)
            let next = try XCTUnwrap(calendar.date(byAdding: .day, value: 1, to: start))
            for hour in stride(from: 0, to: next.timeIntervalSince(start), by: 3600).map({ start + $0 }) + [next - 1] {
                XCTAssertGreaterThanOrEqual(ends.timeIntervalSince(hour), 24 * 3600, "\(why): \(hour)")
            }
        }
    }

    private func instant(_ text: String) throws -> Date { try XCTUnwrap(ISO8601DateFormatter().date(from: text)) }

    private func gregorian(_ zone: String) throws -> Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: zone))
        return calendar
    }

    /// Bought on Jan 30, 2027 at 20:00 in Honolulu: the month counted in UTC ends Feb 27 there,
    /// a day before Honolulu's own month, so Feb 27 is shown.
    func testTheFreeMonthEndsNoLaterThanUTCsMonth() throws {
        let honolulu = try gregorian("Pacific/Honolulu")
        let ends = try XCTUnwrap(PilotLightStore.freeMonthEnds(adding: 1, .month, to: instant("2027-01-31T06:00:00Z"), in: honolulu))
        XCTAssertEqual(ends, try instant("2027-02-28T06:00:00Z"), "UTC's Feb 28, 06:00")
        XCTAssertEqual(PilotLightCopy.day(ends, in: honolulu.timeZone), "Feb 27")
        XCTAssertEqual(PilotLightCopy.day(PilotLightCopy.cancelBy(ends, in: honolulu), in: honolulu.timeZone), "Feb 25")
    }

    /// Bought early on Mar 1, 2027 east of US Pacific time, where it's still Feb 28: the month
    /// counted in Los Angeles ends Mar 28 there, so Mar 29 is shown in Tokyo and New York, not Apr 1.
    func testTheFreeMonthEndsNoLaterThanPacificTimesMonth() throws {
        for (zone, start, ends) in [("Asia/Tokyo", "2027-02-28T16:00:00Z", "2027-03-28T15:00:00Z"),
                                    ("America/New_York", "2027-03-01T06:00:00Z", "2027-03-29T05:00:00Z")] {
            let calendar = try gregorian(zone)
            let end = try XCTUnwrap(PilotLightStore.freeMonthEnds(adding: 1, .month, to: instant(start), in: calendar))
            XCTAssertEqual(end, try instant(ends), zone)
            XCTAssertEqual(PilotLightCopy.day(end, in: calendar.timeZone), "Mar 29", zone)
            XCTAssertEqual(PilotLightCopy.day(PilotLightCopy.cancelBy(end, in: calendar), in: calendar.timeZone), "Mar 27", zone)
        }
    }

    /// Adelaide's clocks go back an hour at 3:00 on Apr 4, 2027. A free month begun at 00:30 on
    /// Mar 10 ends at 00:30 on Apr 10 by Adelaide's month, an hour after UTC's and two after Los
    /// Angeles', which ends it at 22:30 on Apr 9, and that day shows.
    /// A free month ending at 00:30 on Apr 5 is cancelled by Apr 3, every hour of which leaves
    /// Apple its 24 hours across the change.
    func testTheFreeMonthAcrossAdelaidesClockChange() throws {
        let adelaide = try gregorian("Australia/Adelaide")
        let ends = try XCTUnwrap(PilotLightStore.freeMonthEnds(adding: 1, .month, to: instant("2027-03-09T14:00:00Z"), in: adelaide))
        XCTAssertEqual(ends, try instant("2027-04-09T13:00:00Z"))
        XCTAssertEqual(PilotLightCopy.day(ends, in: adelaide.timeZone), "Apr 9")
        XCTAssertEqual(PilotLightCopy.day(PilotLightCopy.cancelBy(ends, in: adelaide), in: adelaide.timeZone), "Apr 7")

        let early = try instant("2027-04-04T15:00:00Z")
        let start = PilotLightCopy.cancelBy(early, in: adelaide)
        XCTAssertEqual(start, try instant("2027-04-02T13:30:00Z"), "the start of Apr 3")
        XCTAssertEqual(PilotLightCopy.day(start, in: adelaide.timeZone), "Apr 3")
        let next = try instant("2027-04-03T13:30:00Z")
        for hour in stride(from: 0, to: next.timeIntervalSince(start), by: 3600).map({ start + $0 }) + [next - 1] {
            XCTAssertGreaterThanOrEqual(early.timeIntervalSince(hour), 24 * 3600, "\(hour)")
        }
    }

    /// Fourteen hours east of UTC, a reminder comes at 10:00 on its day there, a day before
    /// the same day in UTC.
    func testTheTrialRemindersEastOfUTC() throws {
        let kiritimati = try gregorian("Pacific/Kiritimati")
        let due = TrialReminder.due(ends: try instant("2027-02-19T19:00:00Z"), now: try instant("2027-01-20T00:00:00Z"), calendar: kiritimati)
        XCTAssertEqual(due.map(\.id), TrialReminder.ids)
        XCTAssertEqual(due.map { [$0.at.year, $0.at.month, $0.at.day, $0.at.hour] }, [[2027, 2, 4, 10], [2027, 2, 17, 10]])
        XCTAssertEqual(due.map(\.at.timeZone), [nil, nil], "the phone's own zone")
        XCTAssertEqual(try due.map { try XCTUnwrap(kiritimati.date(from: $0.at)) },
                       [try instant("2027-02-03T20:00:00Z"), try instant("2027-02-16T20:00:00Z")])
    }

    /// A free month ending at 09:00 on Feb 20 in Kiritimati, still Feb 19 in UTC, shows Feb 20
    /// there, and the day to cancel by is Feb 18 there.
    func testTheFreeMonthsDaysAreThePhones() throws {
        let kiritimati = try gregorian("Pacific/Kiritimati")
        let ends = try instant("2027-02-19T19:00:00Z")
        XCTAssertEqual(PilotLightCopy.day(ends, in: kiritimati.timeZone), "Feb 20")
        XCTAssertEqual(PilotLightCopy.day(ends, in: .gmt), "Feb 19", "the zone tells them apart")
        let cancelBy = PilotLightCopy.cancelBy(ends, in: kiritimati)
        XCTAssertEqual(cancelBy, try instant("2027-02-17T10:00:00Z"), "the start of Feb 18 there")
        XCTAssertEqual(PilotLightCopy.day(cancelBy, in: kiritimati.timeZone), "Feb 18")
    }

    /// The plans' free-month line shows only while this Apple Account can still take the free
    /// month: it ends the day the App Store ends the free month it sells, and once a purchase
    /// has used it there's none.
    @MainActor
    func testTheFreeMonthLineShowsOnlyWhileAPlanCarriesATrial() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        let offered = await PilotLightStore.freeMonth()
        let period = try XCTUnwrap(offered, "one is offered")
        let predicted = try XCTUnwrap(PilotLightStore.freeMonthEnds(period))
        let transaction = try await session.buyProduct(identifier: PilotLightStore.monthly)
        await transaction.finish()
        let expires = try XCTUnwrap(transaction.expirationDate)
        // The day shown is the earliest any store's month could end, so never after StoreKit's and at most 4 days before it.
        let calendar = Calendar.current
        let early = try XCTUnwrap(calendar.dateComponents([.day], from: calendar.startOfDay(for: predicted), to: calendar.startOfDay(for: expires)).day)
        XCTAssertTrue((0...4).contains(early), "shown \(predicted), StoreKit's \(expires)")
        // StoreKit takes a moment to count the purchase against the offer.
        var used = await PilotLightStore.freeMonth()
        for _ in 0..<50 where used != nil {
            try await Task.sleep(for: .milliseconds(100))
            used = await PilotLightStore.freeMonth()
        }
        XCTAssertNil(used, "no second free month")
    }

    /// Each reminder is due only while its time is ahead: 10:00 on the days 16 and 3 days before
    /// the end of a trial that renews, so both with a month left, the 3-day one with ten days
    /// left, and neither with two days left or for a trial that won't renew. The same whatever
    /// calendar the phone reads dates in, as its trigger fires them, in a Chinese leap month too.
    func testTheTrialRemindersComeSixteenAndThreeDaysBefore() throws {
        let newYork = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        var gregorian = Calendar(identifier: .gregorian)
        gregorian.timeZone = newYork
        func at(_ year: Int, _ month: Int, _ day: Int, _ hour: Int, _ minute: Int = 0) throws -> Date {
            try XCTUnwrap(gregorian.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute)))
        }
        let day: TimeInterval = 24 * 3600
        // Ending Jan 26, 2027, and Jul 12, 2028, at 4:46 p.m. there: the second's reminders fall in
        // the Chinese calendar's leap fifth month.
        let trials = [(ends: try at(2027, 1, 26, 16, 46), sixteen: try at(2027, 1, 10, 10), three: try at(2027, 1, 23, 10)),
                      (ends: try at(2028, 7, 12, 16, 46), sixteen: try at(2028, 6, 26, 10), three: try at(2028, 7, 9, 10))]
        for identifier in [Calendar.Identifier.gregorian, .chinese, .japanese, .buddhist] {
            var calendar = Calendar(identifier: identifier)
            calendar.timeZone = newYork
            for trial in trials {
                // When the trigger fires: the next time the components match, by their own calendar
                // or else the phone's, in the phone's zone.
                func due(_ left: TimeInterval) -> [Date?] {
                    TrialReminder.due(ends: trial.ends, now: trial.ends - left, calendar: calendar).map { reminder in
                        XCTAssertNil(reminder.at.timeZone, "the phone's own zone")
                        var fires = reminder.at.calendar ?? calendar
                        fires.timeZone = newYork
                        return fires.nextDate(after: trial.ends - left, matching: reminder.at, matchingPolicy: .nextTime)
                    }
                }
                XCTAssertEqual(due(30 * day), [trial.sixteen, trial.three], "a month left, \(identifier), \(trial.ends)")
                XCTAssertEqual(due(10 * day), [trial.three], "ten days left, \(identifier), \(trial.ends)")
                XCTAssertEqual(due(2 * day), [], "two days left, \(identifier), \(trial.ends)")
            }
            XCTAssertEqual(TrialReminder.due(ends: nil, now: .now, calendar: calendar).map(\.at), [], "a trial that won't renew")
        }
    }

    /// The 16-day reminder lands 15 to 21 days before the free month ends, the window the law
    /// asks for, whatever hour the month began, however long the month, and across clock
    /// changes: a month begun on the 20th of March or November has one between its reminder and
    /// its end. It names no time zone, so it comes at 10:00 wherever the phone is.
    func testTheSixteenDayReminderLandsFifteenToTwentyOneDaysBefore() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let day: TimeInterval = 24 * 3600
        var acrossAChange = 0
        for year in [2027, 2028] {
            for month in 1...12 {
                for first in [1, 20] {
                    for hour in 0..<24 {
                        let start = try XCTUnwrap(calendar.date(from: DateComponents(year: year, month: month, day: first, hour: hour, minute: 30)))
                        let ends = try XCTUnwrap(calendar.date(byAdding: .month, value: 1, to: start))
                        let reminder = try XCTUnwrap(TrialReminder.due(ends: ends, now: start, calendar: calendar).first { $0.id == TrialReminder.ids[0] })
                        XCTAssertNil(reminder.at.timeZone, "the phone's own zone")
                        XCTAssertEqual(reminder.at.hour, 10)
                        let at = try XCTUnwrap(calendar.date(from: reminder.at))
                        let before = ends.timeIntervalSince(at)
                        XCTAssertTrue((15 * day...21 * day).contains(before), "\(start): \(before / day) days before")
                        if calendar.timeZone.secondsFromGMT(for: at) != calendar.timeZone.secondsFromGMT(for: ends) { acrossAChange += 1 }
                    }
                }
            }
        }
        XCTAssertGreaterThan(acrossAChange, 0, "some months put a clock change between the reminder and the end")
    }

    /// The plan line says when this iPhone's free month ends, and the reminders come 16 and 3 days
    /// before it while the plan renews. Once it won't renew, one already shown goes too.
    @MainActor
    func testTheTrialReminderAutoRenewAndExpiry() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        addTeardownBlock {
            session.clearTransactions()
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: TrialReminder.ids)
        }
        let product = "com.snowyghost.ovenlight.pilotlight.monthly"
        // Bought through the session itself, never the App Store sandbox, which asks for a sign-in.
        // The session refuses an app without get-task-allow (notEntitled): see project.yml.
        let transaction = try await session.buyProduct(identifier: product)
        await transaction.finish()
        let expires = try XCTUnwrap(transaction.expirationDate)
        XCTAssertEqual(TrialReminder.ends(transaction), expires, "a trial's")

        let store = PilotLightStore.shared
        await store.refresh()
        XCTAssertTrue(store.isActive)
        XCTAssertEqual(store.everBought, true)
        XCTAssertEqual(store.ended, [])
        XCTAssertEqual(store.proof, store.transaction.map { "apple:" + $0 }, "the signed transaction, named by its store")
        XCTAssertTrue(store.willAutoRenew)
        let plan = try XCTUnwrap(store.plan, "the plan line's plan")
        XCTAssertEqual(plan.id, product)
        XCTAssertEqual(PilotLightCopy.plan(plan.id, price: plan.displayPrice), "Monthly plan, $4.99 a month")
        XCTAssertEqual(store.freeUntil, expires, "in the free month")
        let center = UNUserNotificationCenter.current()
        let day: TimeInterval = 24 * 3600
        func pending() async -> [UNNotificationRequest] {
            await center.pendingNotificationRequests().filter { TrialReminder.ids.contains($0.identifier) }
        }
        func times() async -> [Int] {
            await pending().compactMap { ($0.trigger as? UNCalendarNotificationTrigger)?.nextTriggerDate().map { Int($0.timeIntervalSince1970) } }.sorted()
        }
        let both = try TrialReminder.due(ends: expires, now: .distantPast).map { Int(try XCTUnwrap(Calendar.current.date(from: $0.at)).timeIntervalSince1970) }
        let reminder = TrialReminder.content(ends: expires, price: "$4.99 a month")
        var scheduled = await times()
        XCTAssertEqual(scheduled, both, "a month left: both")
        for request in await pending() {
            XCTAssertEqual(request.content.title, reminder.title)
            XCTAssertEqual(request.content.body, reminder.body, "the plan's price with its period")
            XCTAssertTrue(request.content.body.hasPrefix("If you haven’t canceled, "), "true after a cancel made since: \(request.content.body)")
            XCTAssertNotNil(request.content.sound, "\(request.identifier) arrives silent, while Android's sounds")
        }
        await TrialReminder.update(for: transaction, price: "$4.99 a month", willAutoRenew: true, now: expires - 10 * day)
        scheduled = await times()
        XCTAssertEqual(scheduled, [both[1]], "ten days left: the 3-day one")
        await TrialReminder.update(for: transaction, price: "$4.99 a month", willAutoRenew: true, now: expires - 2 * day)
        scheduled = await times()
        XCTAssertEqual(scheduled, [], "two days left: neither")
        await TrialReminder.update(for: transaction, price: "$4.99 a month", willAutoRenew: true)
        scheduled = await times()
        XCTAssertEqual(scheduled, both, "a refresh redoes both")
        // The 16-day one shown, as the day it comes shows it.
        _ = try? await center.requestAuthorization(options: [.alert, .provisional])
        let shownReminder = try XCTUnwrap(reminder.mutableCopy() as? UNMutableNotificationContent)
        shownReminder.interruptionLevel = .passive
        try await center.add(UNNotificationRequest(identifier: TrialReminder.ids[0], content: shownReminder, trigger: nil))
        func shown() async -> Bool { await center.deliveredNotifications().contains { TrialReminder.ids.contains($0.request.identifier) } }
        for _ in 0..<50 where await !shown() { try await Task.sleep(for: .milliseconds(100)) }
        let delivered = await shown()
        XCTAssertTrue(delivered, "the reminder shows")

        try session.disableAutoRenewForTransaction(identifier: UInt(transaction.id))
        try await refreshed("auto-renew off", handingOff: true) { !store.willAutoRenew }
        XCTAssertFalse(store.willAutoRenew, "the mail link goes to the top")
        // The app's own status listener refreshes on the same change, and can turn the flag off
        // while the test's refresh is still finishing, before the listener's removal goes: wait
        // for the reminders themselves, with no refresh of the test's to take them.
        func reminded() async -> Bool { await !pending().isEmpty }
        for _ in 0..<50 {
            guard await reminded() else { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let left = await reminded()
        XCTAssertFalse(left, "neither reminder for a trial that won't renew")
        for _ in 0..<50 where await shown() { try await Task.sleep(for: .milliseconds(100)) }
        let stillShown = await shown()
        XCTAssertFalse(stillShown, "nor the one already shown")

        try session.expireSubscription(productIdentifier: product)
        try await refreshed("the expiry", handingOff: true) { !store.isActive }
        XCTAssertFalse(store.isActive)
        XCTAssertNil(store.plan, "no purchase, no plan line")
        XCTAssertNil(store.freeUntil)
        XCTAssertEqual(store.ended, [], "expired, not refunded")
        XCTAssertEqual(store.everBought, true, "expired, still bought here: no question about another phone")

        try session.refundTransaction(identifier: UInt(transaction.id))
        try await refreshed("the refund", handingOff: true) { !store.ended.isEmpty }
        XCTAssertEqual(store.ended, [String(transaction.originalID)], "a computer holding it no longer covers")
        XCTAssertEqual(store.everBought, true, "refunded, still bought here")
    }

    /// This iPhone's purchase, lapsed while Pilot Light is open: a computer refusing it makes the
    /// screen's next look read StoreKit again, so the screen follows the store. Once per refusal:
    /// one StoreKit doesn't share isn't read again at every look.
    @MainActor
    func testARefusalOfThisPhonesPurchaseAsksTheStoreOnce() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            store.ownerForgotten()
            session.clearTransactions()
            for _ in 0..<300 {
                await store.refresh(handingOff: false)
                if store.transaction == nil { return }
                try? await Task.sleep(for: .milliseconds(100))
            }
        }
        let product = "com.snowyghost.ovenlight.pilotlight.monthly"
        let bought = try await session.buyProduct(identifier: product)
        await bought.finish()
        for _ in 0..<300 {
            await store.refresh(handingOff: false)
            if store.transaction != nil { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let proof = try XCTUnwrap(store.proof)
        let host = "lapsed.tailabc123.ts.net"
        func status(refused: Bool) throws -> PilotLightStore.Computer {
            .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": !refused, "refused": refused, "proof": proof, "apps": []])))
        }
        // The relay refuses it while StoreKit still calls it current: two looks read StoreKit once.
        var reads = 0
        defer { store.readsRenewal = { await PilotLightStore.renews($0) } }
        store.readsRenewal = { @MainActor transaction in
            if Refreshing.by == "look" { reads += 1 }
            return await PilotLightStore.renews(transaction)
        }
        store.took([host: try status(refused: true)], proof: proof, asked: store.alertAnswers)
        await Refreshing.$by.withValue("look") { await store.look(apps: []) }
        await Refreshing.$by.withValue("look") { await store.look(apps: []) }
        XCTAssertEqual(reads, 1, "read once for the same refusal")
        XCTAssertEqual(store.coverage, .own, "StoreKit's word outranks the computer's")
        // The relay takes it again, then it lapses and is refused.
        store.took([host: try status(refused: false)], proof: proof, asked: store.alertAnswers)
        await store.look(apps: [])
        // Lapsed, and StoreKit's own reads say so: only the store's state is stale.
        try session.expireSubscription(productIdentifier: product)
        func entitled() async -> Bool {
            for await result in Transaction.currentEntitlements {
                if case .verified(let transaction) = result, transaction.productID == product { return true }
            }
            return false
        }
        for _ in 0..<300 {
            if await !entitled() { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        store.took([host: try status(refused: true)], proof: proof, asked: store.alertAnswers)
        await store.look(apps: [])
        XCTAssertNil(store.transaction)
        XCTAssertEqual(store.coverage, .none)
    }

    /// Request a Refund names this iPhone's covering transaction once one has been paid for:
    /// never another store's purchase, nor the free month, while a paid introductory offer is
    /// paid for like any period. A refund of it, granted while it
    /// covers, turns Pilot Light off and the plans show again.
    @MainActor
    func testOnlyAPaidPurchaseOffersARefundAndAGrantedOneTurnsPilotLightOff() async throws {
        // Only a free introductory offer is the free month: a paid one is refunded and charged like any period.
        XCTAssertTrue(StoreKit.Transaction.isFreeMonth(.introductory, .freeTrial))
        for mode in [StoreKit.Transaction.Offer.PaymentMode.payAsYouGo, .payUpFront] {
            XCTAssertFalse(StoreKit.Transaction.isFreeMonth(.introductory, mode), "a paid introductory offer, \(mode)")
        }
        XCTAssertFalse(StoreKit.Transaction.isFreeMonth(.promotional, .freeTrial), "a promotional offer")
        XCTAssertFalse(StoreKit.Transaction.isFreeMonth(nil, nil), "no offer")
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        let covering = try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: ["active": true, "apps": []]))
        store.took(["refund.tailabc123.ts.net": .status(covering)], proof: "play:token", asked: store.alertAnswers)
        XCTAssertEqual(store.offer(), .status)
        XCTAssertNil(store.refundable, "the store it was bought from takes its refunds")
        store.ownerForgotten()

        let product = "com.snowyghost.ovenlight.pilotlight.monthly"
        let trial = try await session.buyProduct(identifier: product)
        await trial.finish()
        try await refreshed("the trial") { store.transaction != nil }
        XCTAssertEqual(store.offer(), .own(anotherSubscription: false))
        XCTAssertNil(store.refundable, "nothing charged in the free month")

        // A renewal forced as soon as the trial reads as current can miss StoreKit's reads: it's
        // forced once more if the latest transaction is still the trial.
        func renewed() async -> Bool { await Transaction.latest(for: product).map { $0.unsafePayloadValue.id != trial.id } ?? false }
        try session.forceRenewalOfSubscription(productIdentifier: product)
        if try await !refreshed("the forced renewal", within: .seconds(10), failing: false, until: renewed) {
            try session.forceRenewalOfSubscription(productIdentifier: product)
            try await refreshed("the renewal forced again", until: renewed)
        }
        try await refreshed("the paid renewal's refund") { store.refundable != nil }
        let paid = try XCTUnwrap(store.refundable)
        XCTAssertNotEqual(paid, trial.id, "the renewal, which was paid for")
        XCTAssertEqual(store.offer(), .own(anotherSubscription: false))

        try session.refundTransaction(identifier: UInt(paid))
        try await refreshed("the refund") { !store.isActive }
        XCTAssertFalse(store.isActive)
        XCTAssertNil(store.refundable)
        XCTAssertTrue(PilotLightView.showsStore(store.offer(), purchasing: false), "the plans, to subscribe again")
    }

    /// Past the free month, a plan set not to renew publishes the day it ends for the plan
    /// line. The free month publishes none.
    @MainActor
    func testAPaidPlanThatWontRenewPublishesItsEnd() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        let product = PilotLightStore.monthly
        let trial = try await session.buyProduct(identifier: product)
        await trial.finish()
        try await refreshed("the trial") { store.freeUntil != nil }
        XCTAssertNil(store.paidUntil, "the free month isn't paid for")

        // As in the refund test: forced once more if the latest transaction is still the trial.
        func renewed() async -> Bool { await Transaction.latest(for: product).map { $0.unsafePayloadValue.id != trial.id } ?? false }
        try session.forceRenewalOfSubscription(productIdentifier: product)
        if try await !refreshed("the forced renewal", within: .seconds(10), failing: false, until: renewed) {
            try session.forceRenewalOfSubscription(productIdentifier: product)
            try await refreshed("the renewal forced again", until: renewed)
        }
        let latest = await Transaction.latest(for: product)
        let paid = try XCTUnwrap(latest).unsafePayloadValue
        try session.disableAutoRenewForTransaction(identifier: UInt(paid.id))
        // Compared with the latest transaction as the store reads it: a second forced renewal
        // may land after `paid` was read.
        func latestEnd() async -> Date? { await Transaction.latest(for: product)?.unsafePayloadValue.expirationDate }
        try await refreshed("auto-renew off past the free month, with its end", handingOff: true) {
            let end = await latestEnd()
            return !store.willAutoRenew && store.freeUntil == nil && end != nil && store.paidUntil == end
        }
        XCTAssertNil(store.freeUntil, "past the free month")
        let ends = try XCTUnwrap(store.paidUntil)
        let plan = try XCTUnwrap(store.plan, "the plan line's plan")
        XCTAssertEqual(PilotLightCopy.planLine(plan.id, price: plan.displayPrice, freeUntil: store.freeUntil, paidUntil: store.paidUntil,
                                               renews: store.willAutoRenew, now: .now),
                       "Monthly plan until \(PilotLightCopy.day(ends, from: .now))")
    }

    /// A renewal whose payment fails after the free month reads as lapsing, and Settings' row says
    /// Payment Problem. In billing grace the subscription still covers, so the header says the
    /// payment failed in place of the plan line, with Pilot Light still on. In billing retry it no
    /// longer covers, the header says Pilot Light is off, and the screen shows it as this
    /// iPhone's, to be fixed, not the plans. In billing retry while another purchase covers, the
    /// header says this one can be canceled, and the row says On.
    @MainActor
    func testARenewalThatFailsReadsAsLapsing() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        session.shouldEnterBillingRetryOnRenewal = true
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            store.ownerForgotten()
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil && !store.isLapsing }
            // Only once none is left: a subscription in billing retry renews when retry goes off.
            session.shouldEnterBillingRetryOnRenewal = false
            session.billingGracePeriodIsEnabled = false
        }
        let product = PilotLightStore.monthly
        for grace in [true, false] {
            session.clearTransactions()
            try await refreshed("no purchase before the next case") { store.transaction == nil && !store.isLapsing }
            session.billingGracePeriodIsEnabled = grace
            let trial = try await session.buyProduct(identifier: product)
            await trial.finish()
            try await refreshed("the trial") { store.transaction != nil }
            XCTAssertFalse(store.isLapsing)
            let proof = try XCTUnwrap(store.proof)

            // As in the refund test: forced once more if the first renewal missed StoreKit's reads.
            // The test session can report the failed renewal's status before the trial's
            // transaction ends, so both are waited for. The waits are bounded by time, as in
            // testOnlyAPaidPurchaseOffersARefundAndAGrantedOneTurnsPilotLightOff: a renewal
            // StoreKit missed brings no status update to wait on instead.
            func lapsed() -> Bool { store.isLapsing && store.freeUntil == nil }
            try session.forceRenewalOfSubscription(productIdentifier: product)
            if try await !refreshed("grace \(grace)", within: .seconds(10), failing: false, until: lapsed) {
                try session.forceRenewalOfSubscription(productIdentifier: product)
                try await refreshed("grace \(grace), the renewal forced again", until: lapsed)
            }
            XCTAssertEqual(store.lapse, grace ? .grace : .retry, "StoreKit's renewal state")
            // None in billing retry, where no purchase covers.
            let planLine = store.plan.flatMap {
                PilotLightCopy.planLine($0.id, price: $0.displayPrice, freeUntil: store.freeUntil, paidUntil: store.paidUntil, renews: store.willAutoRenew, now: .now)
            }
            let header = PilotLightView.underTitle(lapse: store.lapse, covered: store.coverage != .none, plan: planLine)
            XCTAssertEqual(PilotLightCopy.settingsRow(active: store.isActive, lapse: store.lapse, notificationsOff: false, computerHasIt: true),
                           "Payment Problem", "grace \(grace)")
            if grace {
                XCTAssertNotNil(store.transaction, "grace still covers")
                XCTAssertNil(store.freeUntil, "the free month has ended")
                XCTAssertNotEqual(store.coverage, .none)
                XCTAssertEqual(header, "Your last payment didn’t go through.\nTap Manage Subscription to fix it.")
            } else {
                XCTAssertEqual(store.coverage, .none, "nothing covers in billing retry")
                XCTAssertEqual(store.shownCoverage, .own, "this iPhone's, to be fixed")
                XCTAssertEqual(header, "Your last payment didn’t go through, so Pilot\u{00A0}Light is off.\nTap Manage Subscription to fix it.",
                               "the words for retry with nothing covering, unchanged")
                // Another purchase covering, as a computer's answer says.
                XCTAssertEqual(PilotLightView.underTitle(lapse: store.lapse, covered: true, plan: planLine),
                               "Your last payment didn’t go through.\nAnother purchase already keeps Pilot\u{00A0}Light on for your computers, so you can tap Manage Subscription and cancel this one.")
                XCTAssertEqual(PilotLightCopy.settingsRow(active: true, lapse: store.lapse, notificationsOff: false, computerHasIt: true), "On")
                // A computer still holding this purchase, as one that slept through the end of
                // grace last said, covers nothing, as after a refund. Another purchase does.
                func holding(_ proof: String) throws -> PilotLightStore.Computer {
                    .status(try AdminAPI.decoder.decode(PilotLightStatus.self, from: JSONSerialization.data(withJSONObject: [
                        "active": true, "proof": proof, "expires": ISO8601DateFormatter().string(from: .now + 30 * 86_400), "apps": []])))
                }
                store.took(["a.ts.net": try holding(proof)], proof: proof, asked: store.alertAnswers)
                XCTAssertEqual(store.coverage, .none, "a computer holding the purchase in retry")
                XCTAssertFalse(store.computerHasIt)
                store.took(["a.ts.net": try holding("play:token")], proof: proof, asked: store.alertAnswers)
                XCTAssertEqual(store.coverage, .elsewhere, "another purchase")
                store.ownerForgotten()
            }
        }
    }

    /// A Yearly free month switched to Monthly renews as Monthly: its reminders and the page's
    /// free month line give Monthly's price in place of Yearly's, as soon as a read finds the
    /// switch.
    @MainActor
    func testTheRemindersPriceThePlanTheFreeMonthRenewsInto() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared, center = UNUserNotificationCenter.current()
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            center.removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        func bodies() async -> Set<String> {
            Set(await center.pendingNotificationRequests().filter { TrialReminder.ids.contains($0.identifier) }.map(\.content.body))
        }
        let trial = try await session.buyProduct(identifier: PilotLightStore.yearly)
        await trial.finish()
        let ends = try XCTUnwrap(TrialReminder.ends(trial))
        let yearly = TrialReminder.content(ends: ends, price: "$39.99 a year").body
        try await refreshed("the Yearly reminders") { await bodies() == [yearly] }
        XCTAssertEqual(store.planLine, "Free until \(PilotLightCopy.day(ends)), then $39.99 a year")

        let switched = try await session.buyProduct(identifier: PilotLightStore.monthly)
        await switched.finish()
        let monthly = TrialReminder.content(ends: ends, price: "$4.99 a month").body
        try await refreshed("the switch to Monthly") { await bodies() == [monthly] }
        XCTAssertEqual(store.freeUntil, ends, "the same free month")
        XCTAssertEqual(store.plan?.id, PilotLightStore.yearly, "Yearly until the renewal")
        XCTAssertEqual(store.planLine, "Free until \(PilotLightCopy.day(ends)), then $4.99 a month")
    }

    /// A trial bought through the test session and set not to renew, once the store reads it
    /// so: the store's own refreshes in the test host then read as a fresh refresh does.
    @MainActor
    private func cancelledTrial() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            // The next test finds the store holding no purchase, as it was.
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        let transaction = try await session.buyProduct(identifier: "com.snowyghost.ovenlight.pilotlight.monthly")
        await transaction.finish()
        XCTAssertNotNil(TrialReminder.ends(transaction), "a trial's")
        try session.disableAutoRenewForTransaction(identifier: UInt(transaction.id))
        try await refreshed("auto-renew off", handingOff: true) { !store.willAutoRenew }
    }

    /// How It Works tells a subscriber how to avoid a charge, and that Ovenlight reminds them,
    /// only while this iPhone's free month still renews: not once it's canceled.
    @MainActor
    func testHowItWorksSaysHowToAvoidAChargeOnlyWhileTheFreeMonthRenews() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        addTeardownBlock { @MainActor in
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        let trial = try await session.buyProduct(identifier: PilotLightStore.monthly)
        await trial.finish()
        try await refreshed("the free month") { store.willAutoRenew && store.freeUntil != nil }
        XCTAssertTrue(PilotLightView.speaksOfFreeMonth(store, offered: false), "set to renew")
        try session.disableAutoRenewForTransaction(identifier: UInt(trial.id))
        try await refreshed("auto-renew off") { !store.willAutoRenew }
        XCTAssertNotNil(store.freeUntil, "still in the free month")
        XCTAssertFalse(PilotLightView.speaksOfFreeMonth(store, offered: true), "canceled")
    }

    /// Refreshes the store until `done` holds, as a change through the test session shows in
    /// StoreKit's reads a moment after it returns: up to a minute for a loaded run. Once `budget`
    /// runs out it returns false and, unless `failing` is off, fails naming `step`, so a read
    /// that never comes fails by name instead of running into the test's time allowance.
    @MainActor
    @discardableResult
    private func refreshed(_ step: String, within budget: Duration = .seconds(60), handingOff: Bool = false, failing: Bool = true,
                           file: StaticString = #filePath, line: UInt = #line, until done: () async -> Bool) async throws -> Bool {
        let deadline = ContinuousClock.now + budget
        while ContinuousClock.now < deadline {
            await PilotLightStore.shared.refresh(handingOff: handingOff)
            if await done() { return true }
            try await Task.sleep(for: .milliseconds(100))
        }
        if failing { XCTFail("\(step): not read within \(budget)", file: file, line: line) }
        return false
    }

    /// Two refreshes can overlap, as a return to the front and a status update do. One that
    /// read "renews" just before a cancel and finishes after the refresh begun next leaves the
    /// newer read: the subscription won't renew and no reminder is pending. Each caller finds
    /// its refresh applied once its wait returns.
    @MainActor
    func testAnOlderRefreshFinishingLastLeavesTheNewerRenewalRead() async throws {
        try await cancelledTrial()
        let store = PilotLightStore.shared
        defer { store.readsRenewal = { await PilotLightStore.renews($0) } }
        let (entered, enter) = AsyncStream<Void>.makeStream()
        let (released, release) = AsyncStream<Void>.makeStream()
        var holding = false, overlapped = false
        // Only this test's refreshes are held or watched, never one the app's listeners start.
        store.readsRenewal = { @MainActor transaction in
            switch Refreshing.by {
            case "older":
                holding = true
                enter.yield()
                for await _ in released { break }
                holding = false
                return true
            case "newer":
                if holding { overlapped = true }
            default: break
            }
            return await PilotLightStore.renews(transaction)
        }
        let older = Task { await Refreshing.$by.withValue("older") { await store.refresh(handingOff: false) }; return store.willAutoRenew }
        for await _ in entered { break }
        let newer = Task { await Refreshing.$by.withValue("newer") { await store.refresh(handingOff: false) }; return store.willAutoRenew }
        // Let go once the newer refresh is done, or after a while if it waits its turn.
        Task { _ = await newer.value; release.yield() }
        Task { try? await Task.sleep(for: .seconds(5)); release.yield() }
        let newerRenews = await newer.value
        let olderRenews = await older.value
        XCTAssertFalse(overlapped, "the newer refresh read while the older one's read was out")
        XCTAssertTrue(olderRenews, "the older refresh's own read when its wait returned")
        XCTAssertFalse(newerRenews, "the newer refresh's own read when its wait returned")
        XCTAssertFalse(store.willAutoRenew, "the older refresh's stale read came last")
        let pending = await UNUserNotificationCenter.current().pendingNotificationRequests().contains { TrialReminder.ids.contains($0.identifier) }
        XCTAssertFalse(pending, "no reminder for a trial that won't renew")
    }

    /// The first read lands whole: nothing it read is applied, and the page isn't told the store
    /// has read, until renewal and billing retry are read too, so a cold launch never shows a
    /// state it then takes back.
    @MainActor
    func testTheFirstReadLandsOnlyOnceRenewalIsRead() async throws {
        try await cancelledTrial()
        // A store of its own, read here for the first time.
        let store = PilotLightStore()
        let (entered, enter) = AsyncStream<Void>.makeStream()
        let (released, release) = AsyncStream<Void>.makeStream()
        store.readsRenewal = { @MainActor transaction in
            enter.yield()
            for await _ in released { break }
            return await PilotLightStore.renews(transaction)
        }
        let first = Task { await store.refresh(handingOff: false) }
        for await _ in entered { break }
        XCTAssertNil(store.transaction, "the purchase waits for its renewal")
        XCTAssertFalse(store.readOnce, "read once while its renewal was still out")
        release.yield()
        await first.value
        XCTAssertTrue(store.readOnce)
        XCTAssertFalse(store.willAutoRenew, "renewal off, as read")
        XCTAssertFalse(store.isLapsing)
    }

    /// A refresh waits on each of StoreKit's answers for at most a minute, as Android waits on
    /// Google Play's. One that never comes leaves everything as it was: the purchase, its renewal
    /// and the reminders. The next refresh runs and reads the change.
    @MainActor
    func testAStoreKitAnswerThatNeverComesLeavesEverythingAsItWas() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        let store = PilotLightStore.shared
        var released = false
        addTeardownBlock { @MainActor in
            released = true
            store.readsRenewal = { await PilotLightStore.renews($0) }
            store.waitsForAnswer = { try? await Task.sleep(for: .seconds(60)) }
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { store.transaction == nil }
        }
        func reminders() async -> [String] {
            await UNUserNotificationCenter.current().pendingNotificationRequests().map(\.identifier).filter(TrialReminder.ids.contains).sorted()
        }
        let trial = try await session.buyProduct(identifier: PilotLightStore.monthly)
        await trial.finish()
        try await refreshed("the trial") { let pending = await reminders(); return store.willAutoRenew && store.transaction != nil && !pending.isEmpty }
        let (transaction, freeUntil, before) = (store.transaction, store.freeUntil, await reminders())

        // From here every renewal read waits for good, and each wait ends when the test says.
        let (entered, enter) = AsyncStream<Void>.makeStream()
        var overdue = false
        store.readsRenewal = { @MainActor _ in
            enter.yield()
            while !released { try? await Task.sleep(for: .milliseconds(20)) }
            return false
        }
        store.waitsForAnswer = { @MainActor in
            while !overdue, !Task.isCancelled { try? await Task.sleep(for: .milliseconds(20)) }
        }
        try session.disableAutoRenewForTransaction(identifier: UInt(trial.id))
        let done = expectation(description: "the refresh ended")
        Task { await store.refresh(handingOff: false); done.fulfill() }
        for await _ in entered { break }
        overdue = true
        guard await XCTWaiter().fulfillment(of: [done], timeout: 30) == .completed else { return XCTFail("the refresh still waits on StoreKit") }
        XCTAssertTrue(store.willAutoRenew, "renews, as last read")
        XCTAssertEqual(store.transaction, transaction, "the same purchase")
        XCTAssertEqual(store.freeUntil, freeUntil, "the same free month")
        let after = await reminders()
        XCTAssertEqual(after, before, "no reminder cancelled")

        store.readsRenewal = { await PilotLightStore.renews($0) }
        store.waitsForAnswer = { try? await Task.sleep(for: .seconds(60)) }
        try await refreshed("auto-renew off, read once StoreKit answers") { !store.willAutoRenew }
        let gone = await reminders()
        XCTAssertEqual(gone, [], "cancelled once the cancel is read")
    }

    /// A plan the store doesn't give within the wait reads as one it couldn't give: the rest of
    /// the read applies (the purchase, its free month and its renewal) with no plan or renewal
    /// price, as when the fetch fails. The next read asks for them again.
    @MainActor
    func testAProductTheStoreDoesntGiveInTimeLeavesTheRestOfTheRead() async throws {
        let session = try SKTestSession(contentsOf: XCTUnwrap(Bundle(for: Self.self).url(forResource: "PilotLight", withExtension: "storekit")))
        session.resetToDefaultState()
        session.disableDialogs = true
        session.clearTransactions()
        var hung: [CheckedContinuation<Void, Never>] = []
        addTeardownBlock { @MainActor in
            hung.forEach { $0.resume() }
            session.clearTransactions()
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: TrialReminder.ids)
            _ = try? await self.refreshed("no purchase left after the test") { PilotLightStore.shared.transaction == nil }
        }
        let trial = try await session.buyProduct(identifier: PilotLightStore.monthly)
        await trial.finish()
        // A store of its own, with no plan read yet. Every product fetch hangs, and the wait on
        // one ends as soon as it's out. Every other read answers before its wait ends.
        let store = PilotLightStore()
        var overdue = false
        var timer: AsyncStream<Void>.Continuation?
        store.readsProduct = { @MainActor _ in
            overdue = true
            timer?.yield()
            await withCheckedContinuation { hung.append($0) }
            return nil
        }
        store.waitsForAnswer = { @MainActor in
            if !overdue {
                let (ends, end) = AsyncStream<Void>.makeStream()
                timer = end
                // Ends at a product fetch's yield, or once the read it times answers.
                for await _ in ends { break }
            }
            if !Task.isCancelled { overdue = false }
        }
        await store.refresh(handingOff: false)
        XCTAssertFalse(hung.isEmpty, "a product fetch was out")
        XCTAssertNotNil(store.transaction, "the purchase applies")
        XCTAssertNotNil(store.freeUntil, "its free month")
        XCTAssertTrue(store.willAutoRenew, "its renewal")
        XCTAssertTrue(store.readOnce)
        XCTAssertNil(store.plan, "no plan, as when the fetch fails")
        XCTAssertNil(store.renewal, "no renewal price either")

        store.readsProduct = { try? await Product.products(for: [$0]).first }
        store.waitsForAnswer = { try? await Task.sleep(for: .seconds(60)) }
        await store.refresh(handingOff: false)
        XCTAssertEqual(store.plan?.id, PilotLightStore.monthly, "asked again")
    }

    /// A refresh whose caller is cancelled partway still reads to the end and lets the next one
    /// run.
    @MainActor
    func testACancelledRefreshLetsTheNextOneRun() async throws {
        try await cancelledTrial()
        let store = PilotLightStore.shared
        defer { store.readsRenewal = { await PilotLightStore.renews($0) } }
        let (entered, enter) = AsyncStream<Void>.makeStream()
        let (released, release) = AsyncStream<Void>.makeStream()
        var sectionCancelled = false
        store.readsRenewal = { @MainActor transaction in
            if Refreshing.by == "cancelled" {
                enter.yield()
                for await _ in released { break }
                sectionCancelled = Task.isCancelled
            }
            return await PilotLightStore.renews(transaction)
        }
        let cancelled = Task { await Refreshing.$by.withValue("cancelled") { await store.refresh(handingOff: false) } }
        for await _ in entered { break }
        cancelled.cancel()
        let ran = expectation(description: "the next refresh ran")
        Task { await store.refresh(handingOff: false); ran.fulfill() }
        release.yield()
        await cancelled.value
        await fulfillment(of: [ran], timeout: 30)
        XCTAssertFalse(sectionCancelled, "the caller's cancel reached its refresh's reads")
        XCTAssertFalse(store.willAutoRenew)
    }
}

/// Which of a test's refreshes is reading, carried into the task each refresh reads in.
private enum Refreshing {
    @TaskLocal static var by: String?
}

/// `plain` sealed to `recipient` as a connector seals a manifest object.
private func seal(_ plain: Data, to recipient: Curve25519.KeyAgreement.PublicKey) throws -> Data {
    var sender = try HPKE.Sender(recipientKey: recipient, ciphersuite: PushSeal.suite, info: MailboxSeal.copyInfo)
    return sender.encapsulatedKey + (try sender.seal(plain))
}

/// A `removed` or `off` record for `host`, as its connector seals it to `recipient`, naming
/// `person` if given, as an `off` does.
private func sealedRecord(_ kind: String, host: String, seq: Int, made: String, to recipient: Curve25519.KeyAgreement.PublicKey,
                          person: String? = nil, whoami: Any? = nil) throws -> Data {
    var plain: [String: Any] = ["version": 1, "kind": kind, "host": host, "seq": seq, "made": made, "entries": []]
    if let person { plain["whoami"] = ["userId": person] }
    if let whoami { plain["whoami"] = whoami }
    return try seal(JSONSerialization.data(withJSONObject: plain), to: recipient)
}

/// A purchase as the App Store signs it, as far as its original transaction.
private func signedTransaction(_ original: String) -> String {
    let payload = Data(#"{"originalTransactionId":"\#(original)"}"#.utf8).base64EncodedString()
        .replacingOccurrences(of: "=", with: "").replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
    return "eyJhbGciOiJFUzI1NiJ9.\(payload).c2ln"
}

/// The owner's computers, each answering the admin API by its host as the test says it does
/// now, or, while slow, holding its answers until the test lets one land, with each Pilot
/// Light answer served kept for the test.
private final class ComputersProtocol: URLProtocol {
    /// `alerting`: covered, with the sleep alert on, and checking in with the relay once `watched`.
    enum Says: Equatable { case covered(proof: String?), coveredWithoutPeople, notCovered, tooOld, alerting(watched: Bool), ownerOnly, twoOwners, unavailable, timesOut, fails }
    /// A Pilot Light answer: the computer's, or its connector too old for Pilot Light.
    enum Read: Equatable { case status(active: Bool, proof: String?), tooOld }
    /// One answer to `/v1/pilot-light`: asked in the test's `era` (its sign-outs so far), by a
    /// read or a hand-off, and what it said, when it said it.
    struct Served {
        var host: String
        var era: Int
        var get: Bool
        var read: Read?
    }

    /// Read on URLSession's threads and set on the test's, so each access takes the lock.
    private static let lock = NSLock()
    private static var says: [String: Says] = [:]
    private static var slow: Set<String> = []
    private static var held: [ComputersProtocol] = []
    private static var served: [Served] = []
    private static var era = 0
    private static var events = 0
    private var era = 0

    static func set(_ host: String, _ answer: Says) { lock.withLock { says[host] = answer } }
    static func says(_ host: String) -> Says? { lock.withLock { says[host] } }
    static func set(_ host: String, slow isSlow: Bool) { lock.withLock { if isSlow { slow.insert(host) } else { slow.remove(host) } } }
    static func set(era now: Int) { lock.withLock { era = now } }
    /// Every request held fails, and the computers say nothing.
    static func reset() {
        let stuck = lock.withLock {
            defer { (says, slow, held, served, era) = ([:], [], [], [], 0) }
            return held
        }
        for request in stuck { request.client?.urlProtocol(request, didFailWithError: URLError(.cancelled)) }
    }
    /// The answers served since the last call, in order.
    static func take() -> [Served] {
        lock.withLock {
            defer { served = [] }
            return served
        }
    }
    /// Requests begun and answered so far, those held, and how many of those are reads.
    static func progress() -> (events: Int, holding: Int, reads: Int) {
        lock.withLock { (events, held.count, held.count { $0.request.httpMethod != "PUT" }) }
    }
    /// The held request at `index` lands, as its computer says now.
    static func land(at index: Int) {
        let request: ComputersProtocol? = lock.withLock { held.indices.contains(index) ? held.remove(at: index) : nil }
        request?.respond()
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() { Self.lock.withLock { Self.held.removeAll { $0 === self } } }

    override func startLoading() {
        let host = request.url?.host ?? ""
        let holds = Self.lock.withLock {
            era = Self.era
            Self.events += 1
            if Self.slow.contains(host) { Self.held.append(self) }
            return Self.slow.contains(host)
        }
        if !holds { respond() }
    }

    private func respond() {
        let url = request.url!, host = url.host ?? ""
        let says = Self.lock.withLock { Self.says[host] } ?? .fails
        func answer(_ status: Int, _ body: String, _ read: Read? = nil) {
            Self.lock.withLock {
                Self.events += 1
                if url.path == "/v1/pilot-light" { Self.served.append(Served(host: host, era: era, get: request.httpMethod != "PUT", read: read)) }
            }
            client?.urlProtocol(self, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)!,
                                cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(body.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
        switch says {
        case .ownerOnly: answer(403, #"{"error":"not this computer's owner","code":"owner_only"}"#)
        case .twoOwners: answer(403, #"{"error":"This computer's apps are signed in to two Tailscale accounts.","code":"two_owners"}"#)
        case .unavailable: answer(503, #"{"error":"starting up","code":"unavailable"}"#)
        case .timesOut, .fails:
            Self.lock.withLock { Self.events += 1 }
            client?.urlProtocol(self, didFailWithError: URLError(says == .timesOut ? .timedOut : .notConnectedToInternet))
        case .covered, .coveredWithoutPeople, .notCovered, .tooOld, .alerting:
            switch url.path {
            case "/v1/apps": answer(200, #"[{"slug":"app","name":"App","url":"https://\#(host)/","online":true}]"#)
            case "/v1/guests" where says == .coveredWithoutPeople, "/v1/feedback" where says == .coveredWithoutPeople:
                answer(503, #"{"error":"starting up","code":"unavailable"}"#)
            case "/v1/guests": answer(200, "{}")
            case "/v1/feedback": answer(200, "[]")
            case "/v1/pilot-light" where says == .tooOld: answer(404, #"{"error":"404 page not found","code":"not_found"}"#, .tooOld)
            case "/v1/pilot-light":
                let proof: String?
                if case .alerting(let watched) = says {
                    let expires = ISO8601DateFormatter().string(from: .now + 30 * 86_400)
                    return answer(200, #"{"active":true,"refused":false,"apps":[],"expires":"\#(expires)","alerts":true,"sleepWatchedElsewhere":\#(watched)}"#,
                                  .status(active: true, proof: nil))
                }
                switch says {
                case .covered(let covering): proof = covering
                case .coveredWithoutPeople: proof = nil
                default: return answer(200, #"{"active":false,"refused":false,"apps":[]}"#, .status(active: false, proof: nil))
                }
                let expires = ISO8601DateFormatter().string(from: .now + 30 * 86_400)
                answer(200, #"{"active":true,"refused":false,"apps":[],"expires":"\#(expires)"\#(proof.map { #","proof":"\#($0)""# } ?? "")}"#,
                       .status(active: true, proof: proof))
            default: answer(404, "")
            }
        }
    }
}
