import CryptoKit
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
    }

    var device: Device
    var manifests: [Manifest]
    var body: Body
    var starter: Starter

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
        XCTAssertEqual(MailboxManifest.decode(plain)?.expires, CopyManifest.parseDate("2026-10-30T19:30:00Z"))
        XCTAssertThrowsError(try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: starter.forged)), starter: derived,
                                                         signedBy: starter.signingKey), "a forged starter")
        let other = MailboxSeal.name(Curve25519.Signing.PrivateKey().publicKey.rawRepresentation)
        XCTAssertThrowsError(try MailboxSeal.openStarter(XCTUnwrap(Data(base64Encoded: starter.object)), starter: derived, signedBy: other),
                             "another connector's key")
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

    override func setUpWithError() throws {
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
        store.copy(for: storeID).flatMap { copy in copy.body(of: copy.manifest.entries[0]) }.map { String(decoding: $0, as: UTF8.self) }
    }

    func testBringsTheCopyAndChecksEachBody() async throws {
        let fetched = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(fetched, .updated)
        XCTAssertEqual(bodyText(), vectors.body.plain)
        XCTAssertEqual(store.copy(for: storeID)?.whoami["user"] as? String, "Sam")
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (304, [:], Data())
        let again = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(again, .unchanged)
    }

    /// A body is read only up to its manifest's size plus its nonce and tag.
    func testReadsAreCapped() async throws {
        let sealed = try XCTUnwrap(Data(base64Encoded: vectors.body.sealed))
        StubProtocol.answers["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"] = (200, [:], sealed + Data([0]))
        let fetched = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(fetched, .failed)
        XCTAssertNil(store.copy(for: storeID))
    }

    /// A tampered body fails its tag, and the copy isn't taken.
    func testATamperedBodyIsRefused() async throws {
        var sealed = try XCTUnwrap(Data(base64Encoded: vectors.body.sealed))
        sealed[sealed.count - 1] ^= 1
        StubProtocol.answers["/v1/box/c/AAECAwQFBgcICQoLDA0ODw"] = (200, [:], sealed)
        let fetched = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(fetched, .failed)
        XCTAssertNil(store.copy(for: storeID))
    }

    /// A 404 says only that the relay has nothing, and never wipes a copy.
    func testNothingThereWipesNothing() async throws {
        _ = await mailbox.refresh(target, unlocked: true)
        StubProtocol.answers["/v1/box/m/\(vectors.device.slot)"] = (404, [:], Data(#"{"error":"Not found.","code":"not_found"}"#.utf8))
        let missing = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(missing, .none)
        XCTAssertNotNil(store.copy(for: storeID))
    }

    func testBothRevocationsWipeTheCopy() async throws {
        for (kind, outcome) in [("removed", Mailbox.Outcome.removed), ("off", .off)] {
            try setUpWithError()
            _ = await mailbox.refresh(target, unlocked: true)
            XCTAssertNotNil(store.copy(for: storeID))
            try serve(kind, etag: "\"2\"")
            let revoked = await mailbox.refresh(target, unlocked: true)
            XCTAssertEqual(revoked, outcome, kind)
            XCTAssertNil(store.copy(for: storeID), kind)
        }
    }

    /// An older manifest is refused, even once the copy it would replace is gone: the
    /// highest `seq` is kept outside the copy folder.
    func testRollbackIsRefusedEvenAfterAWipe() async throws {
        try serve("off", etag: "\"3\"")
        let off = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(off, .off)
        try serve("copy", etag: "\"4\"")
        let rolledBack = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(rolledBack, .refused)
        XCTAssertNil(store.copy(for: storeID))
        store.remove(storeID)
        let afterWipe = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(afterWipe, .refused)
    }

    /// While the iPhone is locked, the sealed objects wait, and the copy is committed once
    /// it's unlocked, without the network.
    func testStagesWhileLocked() async throws {
        let locked = await mailbox.refresh(target, unlocked: false)
        XCTAssertEqual(locked, .staged)
        XCTAssertNil(store.copy(for: storeID))
        XCTAssertTrue(mailbox.hasStaged(target))
        StubProtocol.answers = [:]
        let unlocked = await mailbox.finishStaged(target)
        XCTAssertEqual(unlocked, .updated)
        XCTAssertEqual(bodyText(), vectors.body.plain)
        XCTAssertFalse(mailbox.hasStaged(target))
    }

    /// The copy kept is whichever of the direct and mailbox copies was made later.
    func testAnOlderCopyDoesntReplaceANewerOne() async throws {
        let body = Data(vectors.body.plain.utf8)
        try store.writeBody(body, hash: vectors.body.sha256, in: storeID)
        let newer = try JSONSerialization.data(withJSONObject: [
            "version": 1, "made": "2026-10-24T08:00:00Z",
            "entries": [["path": "/", "status": 200, "headers": [:], "body": vectors.body.sha256, "size": body.count]],
        ])
        try store.commit(manifest: newer, fetched: .now, for: storeID)
        let fetched = await mailbox.refresh(target, unlocked: true)
        XCTAssertEqual(fetched, .unchanged)
        XCTAssertEqual(store.copy(for: storeID)?.manifest.made, CopyManifest.parseDate("2026-10-24T08:00:00Z"))
    }

    /// An invite's starter copy opens in a store of its own, only when the link's key signed it.
    func testOpensAStarterOnlyWhenSigned() async throws {
        let starter = vectors.starter
        var invite = InviteLink(control: URL(string: "https://controlplane.tailscale.com")!, key: starter.authKey, owner: "Riley",
                                app: "chores", invite: "i1", host: host, name: "Chores", to: "Sam", sign: starter.signingKey)
        let now = try XCTUnwrap(CopyManifest.parseDate("2026-10-24T08:00:00Z"))
        StubProtocol.answers["/v1/box/s/\(starter.name)"] = (200, [:], try XCTUnwrap(Data(base64Encoded: starter.forged)))
        let forged = await mailbox.openStarter(for: invite, now: now)
        XCTAssertNil(forged)
        StubProtocol.answers["/v1/box/s/\(starter.name)"] = (200, [:], try XCTUnwrap(Data(base64Encoded: starter.object)))
        let opened = try await XCTUnwrapAsync(await mailbox.openStarter(for: invite, now: now))
        XCTAssertEqual(opened.expires, CopyManifest.parseDate("2026-10-30T19:30:00Z"))
        XCTAssertEqual(store.copy(for: opened.storeID, now: now)?.manifest.entries.map(\.path), ["/"])
        let expired = await mailbox.openStarter(for: invite, now: opened.expires + 1)
        XCTAssertNil(expired, "past its expiry")
        invite.sign = nil
        let unsigned = await mailbox.openStarter(for: invite, now: now)
        XCTAssertNil(unsigned, "a link without a signing key")
    }
}

private func XCTUnwrapAsync<T>(_ value: @autoclosure () async throws -> T?, file: StaticString = #filePath, line: UInt = #line) async throws -> T {
    let value = try await value()
    return try XCTUnwrap(value, file: file, line: line)
}

final class PilotLightCountTests: XCTestCase {
    private func defaults() -> UserDefaults {
        let name = "counts-\(UUID().uuidString)"
        addTeardownBlock { UserDefaults().removePersistentDomain(forName: name) }
        return UserDefaults(suiteName: name)!
    }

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
        let misses = CopyMisses(defaults: defaults())
        XCTAssertNil(misses.counts(for: host))
        misses.note(.none, for: host)
        misses.note(.none, for: host.uppercased())
        misses.note(.old, for: host)
        let counts = try XCTUnwrap(misses.counts(for: host))
        XCTAssertEqual(counts, CopyMisses.Counts(none: 2, old: 1))
        let body = PushRegistration.body(PushRegistration.body(token: "00ff", key: "k", enabled: true), misses: counts)
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
        XCTAssertEqual(fields["misses"] as? [String: Int], ["none": 2, "old": 1])
        XCTAssertEqual(fields["token"] as? String, "00ff")
        misses.note(.old, for: host) // while the registration was on its way
        misses.clear(counts, for: host)
        XCTAssertEqual(misses.counts(for: host), CopyMisses.Counts(none: 0, old: 1))
        misses.clear(CopyMisses.Counts(none: 0, old: 1), for: host)
        XCTAssertNil(misses.counts(for: host))
    }
}
