import BackgroundTasks
import CryptoKit
import Foundation
import os
import UIKit

/// Pilot Light's mailbox: copies an owner's connector leaves with the relay, so this iPhone
/// can open an app's copy while its computer is asleep. Each copy is sealed for this
/// iPhone's push key for the app (PushKeys), so the relay holds only what it can't read.
/// A device's manifest names its bodies, each sealed under a key of its own that only the
/// manifest gives. A starter copy waits for an invite not yet claimed, sealed under a key
/// the invite link gives and signed by the connector's key, which the link also carries.
///
/// The formats are the connector's (connector/internal/mailbox), checked against its
/// vectors in MailboxTests.
enum MailboxSeal {
    static let copyInfo = Data("ovenlight copy v1".utf8)
    static let slotPrefix = Data("ovenlight slot v1".utf8)
    static let starterID = "ovenlight starter id v1"
    static let starterKey = "ovenlight starter key v1"
    /// A body's nonce and tag, around its ciphertext.
    static let overhead = 12 + 16
    static let signatureSize = 64

    /// An object's name: 16 bytes in unpadded base64url.
    static func name(_ bytes: some DataProtocol) -> String {
        Data(bytes).base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func isName(_ text: String) -> Bool {
        text.utf8.count == 22 && text.utf8.allSatisfy { $0 == 45 || $0 == 95 || (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) }
    }

    static func decodeBase64URL(_ text: String) -> Data? {
        var base64 = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        base64 += String(repeating: "=", count: (4 - base64.count % 4) % 4)
        return Data(base64Encoded: base64)
    }

    /// The name of this device's manifest for one app, from its push key for the app.
    static func slot(for key: Curve25519.KeyAgreement.PublicKey) -> String {
        name(Data(SHA256.hash(data: slotPrefix + key.rawRepresentation)).prefix(16))
    }

    /// A manifest object: HPKE in push's suite, the encapsulated key and then the ciphertext.
    static func openManifest(_ sealed: Data, with key: Curve25519.KeyAgreement.PrivateKey) throws -> Data {
        try PushSeal.open(sealed, with: key, info: copyInfo)
    }

    /// A body object: a 12-byte nonce, then AES-256-GCM under its entry's `key`, 32 bytes in
    /// standard base64.
    static func openBody(_ object: Data, key: String) throws -> Data {
        guard let raw = Data(base64Encoded: key), raw.count == 32 else { throw CryptoKitError.incorrectKeySize }
        return try AES.GCM.open(AES.GCM.SealedBox(combined: object), using: SymmetricKey(data: raw))
    }

    /// An invite's starter copy: its name and key, from the SHA-256 of the link's auth key.
    struct Starter {
        let name: String
        let key: SymmetricKey

        init(authKey: String, host: String) {
            let hash = SymmetricKey(data: SHA256.hash(data: Data(authKey.utf8)))
            let host = host.lowercased()
            let id = HKDF<SHA256>.deriveKey(inputKeyMaterial: hash, info: Data((starterID + host).utf8), outputByteCount: 16)
            name = MailboxSeal.name(id.withUnsafeBytes { Data($0) })
            key = HKDF<SHA256>.deriveKey(inputKeyMaterial: hash, info: Data((starterKey + host).utf8), outputByteCount: 32)
        }
    }

    /// A starter object's manifest JSON, only when the connector's key, as the link gives it,
    /// signed it: anyone holding the link could seal one, and a forged starter at the app's
    /// own address could leave storage that carries into the live app.
    static func openStarter(_ object: Data, starter: Starter, signedBy signingKey: String) throws -> Data {
        guard let raw = decodeBase64URL(signingKey), raw.count == 32 else { throw CryptoKitError.incorrectKeySize }
        let signer = try Curve25519.Signing.PublicKey(rawRepresentation: raw)
        let plain = try AES.GCM.open(AES.GCM.SealedBox(combined: object), using: starter.key)
        let manifest = plain.dropFirst(signatureSize)
        guard plain.count > signatureSize, signer.isValidSignature(plain.prefix(signatureSize), for: manifest) else {
            throw CryptoKitError.authenticationFailure
        }
        return Data(manifest)
    }
}

/// What a mailbox manifest adds to a copy's (`CopyManifest`): its kind, the app's host, the
/// sequence number that stops rollback, a starter's expiry and invite, and where each body
/// is sealed.
struct MailboxManifest: Decodable {
    struct Entry: Decodable {
        var body: String
        var chunk: String
        var key: String
    }

    var version: Int
    /// `copy`, `removed` (access ended), `off` (no copy kept for this person) or `starter`.
    var kind: String
    var host: String
    var seq: Int64
    var made: Date
    var expires: Date?
    /// A starter's: the ID of the invite it was made for.
    var invite: String?
    /// The person it's for, as its whoami names them (`CopyManifest.Person`, which reads an empty
    /// `userId` as no one). Every `off` names the person the computer takes this iPhone for, and
    /// one that names no one isn't decoded.
    var person: String?
    var entries: [Entry]

    private enum CodingKeys: String, CodingKey { case version, kind, host, seq, made, expires, invite, whoami, entries }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decode(Int.self, forKey: .version)
        kind = try c.decode(String.self, forKey: .kind)
        host = try c.decode(String.self, forKey: .host)
        seq = try c.decode(Int64.self, forKey: .seq)
        made = try c.decode(Date.self, forKey: .made)
        expires = try c.decodeIfPresent(Date.self, forKey: .expires)
        invite = try c.decodeIfPresent(String.self, forKey: .invite)
        person = try c.decodeIfPresent(CopyManifest.Person.self, forKey: .whoami)?.id
        entries = try c.decode(EachDecoded<Entry>.self, forKey: .entries).elements
    }

    static func decode(_ data: Data) -> MailboxManifest? {
        guard let manifest = try? AdminAPI.decoder.decode(MailboxManifest.self, from: data.shallowJSON()), manifest.version == CopyManifest.version,
              manifest.kind != "off" || manifest.person != nil else { return nil }
        return manifest
    }

    /// Where each body the copy names is sealed, by its SHA-256.
    var sealedBodies: [String: Entry] {
        Dictionary(entries.filter { MailboxSeal.isName($0.chunk) }.map { ($0.body, $0) }, uniquingKeysWith: { first, _ in first })
    }
}

/// The highest `seq` taken for each manifest, and its relay ETag, kept outside the copy
/// folder: wiping a copy must not let an older one back in.
final class MailboxLedger: Sendable {
    struct Record: Codable, Equatable {
        var seq: Int64
        var etag: String?
        /// The data store the copy went into, for a `copy`. Nil after a revocation.
        var store: UUID?
    }

    let file: URL
    private let records = OSAllocatedUnfairLock<[String: Record]?>(initialState: nil)

    init(file: URL) { self.file = file }

    /// Every record, or nil while the file can't be read (before the first unlock after a
    /// restart): nothing may be taken then, since any `seq` would pass. One that can't be
    /// decoded starts over, rather than stop the mailbox for good: the copies' 30 days still
    /// bound a seq taken again.
    func read() -> [String: Record]? {
        records.withLock { records in
            if records == nil {
                let data: Data?
                do { data = try SavedJSON.read(file) } catch { return nil }
                records = data.flatMap { try? JSONDecoder().decode([String: Record].self, from: $0) } ?? [:]
            }
            return records
        }
    }

    /// Drops the records of slots no push key has any more, as the key of an app removed or
    /// claimed again.
    func keep(slots: Set<String>) {
        guard let all = read(), all.keys.contains(where: { !slots.contains($0) }) else { return }
        records.withLock { records in
            guard let all = records else { return }
            save(all.filter { slots.contains($0.key) }, in: &records)
        }
    }

    func set(_ record: Record, for slot: String) {
        records.withLock { records in
            guard var all = records else { return }
            all[slot] = record
            save(all, in: &records)
        }
    }

    /// As `set`, for a revocation: kept only if no higher `seq` is in the ledger by now, checked
    /// under its lock. Two revocations of one store may run at once (`KeepWarmSession.removing`
    /// counts them, it doesn't take turns), each having read the ledger before the other wrote,
    /// and the later `seq` must stay, or the relay could serve a copy older than it again. Other
    /// writers stay plain: a fetch that committed below a revocation leaves its lower `seq`, so
    /// the next ask takes the revocation again and the copy goes.
    func raise(_ record: Record, for slot: String) {
        records.withLock { records in
            guard var all = records, all[slot].map({ $0.seq <= record.seq }) ?? true else { return }
            all[slot] = record
            save(all, in: &records)
        }
    }

    private func save(_ all: [String: Record], in records: inout [String: Record]?) {
        records = all
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(all).write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}

/// Fetches an app's copy from the mailbox: the manifest, checked for rollback, then its
/// bodies, each checked against its AEAD tag and SHA-256, then `CopyStore.commit`. While
/// the iPhone is locked, copies can't be written (they're readable only while unlocked), so
/// the sealed objects wait in `staging` and are opened and committed once the iPhone is
/// unlocked. A staged copy is readable from the first unlock after a restart, since its files
/// and the app's push key that opens them both are.
struct Mailbox: Sendable {
    let relay: URL
    let session: URLSession
    let store: CopyStore
    let ledger: MailboxLedger
    let staging: URL

    static let shared = Mailbox(relay: PilotLightRelay.url, session: PilotLightRelay.session(), store: .shared,
                                ledger: MailboxLedger(file: SavedJSON.directory.appendingPathComponent("mailbox.json")),
                                staging: SavedJSON.directory.appendingPathComponent("mailbox", isDirectory: true))

    /// How long a manifest or starter, and a body, may take to arrive: a fetch holds its
    /// store's slot, which the live app's own refresh waits for.
    var objectWithin: Duration = .seconds(30)
    var bodyWithin: Duration = .seconds(120)

    /// A manifest or starter, as the relay takes them.
    static let maxObject = 1 << 20

    /// One app's copy, as this iPhone keeps it.
    struct Target: Sendable {
        var host: String
        var storeID: UUID
        /// The start page's request target: a copy without it is never shown.
        var start: String
        var key: Curve25519.KeyAgreement.PrivateKey
        var slot: String { MailboxSeal.slot(for: key.publicKey) }
    }

    enum Outcome: Equatable, Sendable {
        /// The relay has no manifest for this device: nothing changes, since a 404 never wipes.
        case none
        case unchanged
        case updated
        /// Locked: it waits in staging.
        case staged
        /// Access ended: the copy is gone, and the app goes as a 403 `not_invited` takes it.
        case removed
        /// No copy is kept for this person any more, or the newest can't be shown here: the copy is gone.
        case off
        /// Older than one this iPhone took, or another person's (see `CopyStore.person(of:)`).
        case refused
        case failed
    }

    /// Fetches a body object, by its name and its body's size.
    typealias Fetch = @Sendable (_ chunk: String, _ size: Int) async -> Data?

    func refresh(_ target: Target, unlocked: Bool, now: Date = .now) async -> Outcome {
        let slot = target.slot
        guard let records = ledger.read() else { return .failed }
        let record = records[slot]
        guard let url = URL(string: "v1/box/m/\(slot)", relativeTo: relay) else { return .failed }
        var request = URLRequest(url: url)
        // The ETag says only that the copy here, or the one staged while locked, is that
        // manifest's, so it's asked with only while that copy is still here.
        if !unlocked, let etag = stagedETag(target) {
            request.setValue(etag, forHTTPHeaderField: "If-None-Match")
        } else if let record, let etag = record.etag, record.store == nil || (record.store == target.storeID && store.exists(target.storeID)) {
            request.setValue(etag, forHTTPHeaderField: "If-None-Match")
        }
        guard let (data, response) = try? await session.cappedData(for: request, limit: Self.maxObject, within: objectWithin),
              let http = response as? HTTPURLResponse, !Task.isCancelled else { return .failed }
        switch http.statusCode {
        case 304: return .unchanged
        case 404: return .none
        case 200: break
        default: return .failed
        }
        return await apply(data, etag: http.value(forHTTPHeaderField: "ETag"), to: target, record: record, unlocked: unlocked,
                           now: now, fetch: stagedFirst(target))
    }

    /// Opens and commits a copy staged while the iPhone was locked, now that it isn't. What
    /// was staged stays only if this was cut short.
    func finishStaged(_ target: Target, now: Date = .now) async -> Outcome? {
        let folder = stagingFolder(target.storeID)
        guard let sealed = try? Data(contentsOf: folder.appendingPathComponent("manifest")) else { return nil }
        defer { if !Task.isCancelled { try? FileManager.default.removeItem(at: folder) } }
        guard let records = ledger.read() else { return .failed }
        return await apply(sealed, etag: stagedETag(target), to: target, record: records[target.slot], unlocked: true, now: now,
                           fetch: stagedFirst(target))
    }

    /// A `removed` or `off` record a wake carried, the same bytes as its manifest object:
    /// checked and taken as a fetched one, with no network. Wiping a copy only deletes files,
    /// which a locked iPhone can do, and the ledger is readable after the first unlock.
    func revoke(_ record: Data, for target: Target, now: Date = .now) async -> Outcome {
        guard let records = ledger.read() else { return .failed }
        return await apply(record, etag: nil, to: target, record: records[target.slot], unlocked: false, now: now, fetch: nil)
    }

    /// Whether a wake's record is a `removed` or `off` that `revoke` would take, wiping the
    /// copy here: checked before closing a copy on screen for it.
    func ends(_ record: Data, for target: Target) -> Bool {
        guard let plain = try? MailboxSeal.openManifest(record, with: target.key), let manifest = MailboxManifest.decode(plain),
              PushKeys.normalized(manifest.host) == PushKeys.normalized(target.host),
              manifest.kind == "removed" || manifest.kind == "off", let records = ledger.read() else { return false }
        return untaken(manifest, record: records[target.slot]) == nil
    }

    /// What a `removed` or `off`, or a copy without this iPhone's start page, comes to when it
    /// isn't taken, or nil when it wipes the copy. Its `seq` alone orders it, whatever the clocks,
    /// so a computer's clock set back can't keep one out, and once taken it spends that `seq`: a
    /// copy that came direct since stays.
    private func untaken(_ manifest: MailboxManifest, record: MailboxLedger.Record?) -> Outcome? {
        let last = record?.seq ?? 0
        guard manifest.seq >= last else { return .refused }
        // A `removed` already taken answers again while the app is still shared here, as when
        // Ovenlight was killed before ending access: ending it twice is harmless.
        if manifest.seq == last, record?.store == nil { return manifest.kind == "removed" ? .removed : .unchanged }
        return nil
    }

    func hasStaged(_ target: Target) -> Bool {
        FileManager.default.fileExists(atPath: stagingFolder(target.storeID).appendingPathComponent("manifest").path)
    }

    /// The store is going, or its copy was revoked: what was staged for it goes too.
    func removeStaged(_ storeID: UUID) {
        try? FileManager.default.removeItem(at: stagingFolder(storeID))
    }

    /// Deletes the store's copy and what was staged for it.
    func deleteCopy(_ storeID: UUID) {
        store.remove(storeID)
        removeStaged(storeID)
    }

    /// Deletes what was staged for stores no app uses, as a removal cut short leaves it.
    func sweepStaged(keeping storeIDs: Set<UUID>) {
        for name in (try? FileManager.default.contentsOfDirectory(atPath: staging.path)) ?? []
            where !(UUID(uuidString: name).map(storeIDs.contains) ?? false) {
            try? FileManager.default.removeItem(at: staging.appendingPathComponent(name))
        }
    }

    private func stagingFolder(_ storeID: UUID) -> URL {
        staging.appendingPathComponent(storeID.uuidString, isDirectory: true)
    }

    private func stagedETag(_ target: Target) -> String? {
        guard hasStaged(target) else { return nil }
        return (try? String(contentsOf: stagingFolder(target.storeID).appendingPathComponent("etag"), encoding: .utf8)).flatMap { $0.isEmpty ? nil : $0 }
    }

    /// A body object as staged, or else from the relay.
    private func stagedFirst(_ target: Target) -> Fetch {
        let folder = stagingFolder(target.storeID)
        return { chunk, size in
            if let staged = try? Data(contentsOf: folder.appendingPathComponent(chunk)) { return staged }
            return await fetchBody(chunk, size: size)
        }
    }

    /// Opens a manifest, checks it against what this iPhone took before, and applies it. A
    /// wake's record has no `fetch`, and is never a copy.
    private func apply(_ sealed: Data, etag: String?, to target: Target, record: MailboxLedger.Record?, unlocked: Bool,
                       now: Date, fetch: Fetch?) async -> Outcome {
        guard let plain = try? MailboxSeal.openManifest(sealed, with: target.key), let manifest = MailboxManifest.decode(plain),
              PushKeys.normalized(manifest.host) == PushKeys.normalized(target.host) else { return .failed }
        let last = record?.seq ?? 0
        guard manifest.seq >= last else { return .refused }
        let slot = target.slot
        switch manifest.kind {
        case "removed", "off":
            if let outcome = untaken(manifest, record: record) { return outcome }
            deleteCopy(target.storeID)
            // A `removed` keeps no ETag, so the next ask isn't a conditional one the relay answers 304.
            ledger.raise(.init(seq: manifest.seq, etag: manifest.kind == "removed" ? nil : etag, store: nil), for: slot)
            return manifest.kind == "removed" ? .removed : .off
        case "copy":
            guard let fetch else { return .refused }
            if manifest.seq == last, record?.store == target.storeID, store.exists(target.storeID) {
                ledger.set(.init(seq: manifest.seq, etag: etag, store: target.storeID), for: slot)
                return .unchanged
            }
            let decoded = CopyManifest.decode(plain)
            guard let copy = decoded, copy.entry(for: target.start) != nil else {
                // Never shown, and not asked for again until it changes. One without the start page
                // takes the copy here as an `off` would: the iPhone holds the newest its slot says, or nothing.
                let ends = decoded != nil && untaken(manifest, record: record) == nil
                if ends { deleteCopy(target.storeID) }
                ledger.set(.init(seq: manifest.seq, etag: etag, store: nil), for: slot)
                return ends ? .off : .failed
            }
            // A copy this old would be deleted here, so the relay can't serve it again in
            // place of a newer one: a live app's connector sends a newly made one every 12 hours.
            guard now.timeIntervalSince(copy.made) < copy.maxAge else { return .refused }
            // An age expiry meanwhile leaves the store to this, as it does a direct fetch.
            store.fetching(target.storeID, true)
            defer { store.fetched(target.storeID, now: now) }
            // Only the copies of the person the computer last took this iPhone for come in, and
            // another's takes the copy here with it (`CopyStore.person(of:)`). The ledger stays.
            if let person = store.person(of: target.storeID), person != copy.person {
                deleteCopy(target.storeID)
                return .refused
            }
            if !unlocked {
                return await stage(sealed, etag: etag, copy: copy, sealedBodies: manifest.sealedBodies, for: target) ? .staged : .failed
            }
            // The later of this copy and the same person's here, direct or not, stays.
            if store.holdsNewer(than: copy, in: target.storeID, now: now) {
                ledger.set(.init(seq: manifest.seq, etag: etag, store: target.storeID), for: slot)
                return .unchanged
            }
            // Aged from when the computer made it, not from when it came: a relay serving a
            // copy a day short of its limit, while it withholds a revocation, gives one more day.
            guard await bring(copy, sealed: manifest.sealedBodies, into: target.storeID, fetch: fetch, now: now), !Task.isCancelled,
                  (try? store.commit(manifest: plain, fetched: min(now, copy.made), for: target.storeID, direct: false, now: now)) != nil else { return .failed }
            ledger.set(.init(seq: manifest.seq, etag: etag, store: target.storeID), for: slot)
            removeStaged(target.storeID)
            return .updated
        default:
            return .failed
        }
    }

    /// Writes each body the copy lacks into the store, opened and checked.
    private func bring(_ copy: CopyManifest, sealed: [String: MailboxManifest.Entry], into storeID: UUID, fetch: @escaping Fetch,
                       now: Date) async -> Bool {
        let sizes = Dictionary(copy.entries.map { ($0.body, $0.size) }, uniquingKeysWith: max)
        let missing = sizes.filter { !store.hasBody($0.key, in: storeID) }
        guard missing.keys.allSatisfy({ sealed[$0] != nil }) else { return false }
        store.collect(storeID, keeping: copy, now: now)
        return await CopyFetcher.fetchBodies(missing) { hash, size in
            guard let entry = sealed[hash], let object = await fetch(entry.chunk, size),
                  let body = try? MailboxSeal.openBody(object, key: entry.key) else { return false }
            return (try? store.writeBody(body, hash: hash, in: storeID)) != nil
        }
    }

    /// Keeps a manifest and the bodies the store lacks, still sealed, until the iPhone is
    /// unlocked, when `finishStaged` checks it again and commits it. Bodies an earlier try
    /// staged stay, so a wake cut short doesn't fetch them again, and a copy staged before stays
    /// whole until the new manifest replaces its own. Bodies neither names go first
    /// (`dropAbandonedBodies`). A revocation never comes here: `apply` deletes what was staged
    /// before it writes anything.
    private func stage(_ sealed: Data, etag: String?, copy: CopyManifest, sealedBodies: [String: MailboxManifest.Entry],
                       for target: Target) async -> Bool {
        let folder = stagingFolder(target.storeID)
        let options: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]
        let missing = copy.entries.filter { !store.hasBody($0.body, in: target.storeID) }
        guard missing.allSatisfy({ sealedBodies[$0.body] != nil }) else { return false }
        dropAbandonedBodies(in: folder, for: target, incoming: sealedBodies)
        // Each body once, at its largest, as `bring` counts them, and none an earlier try staged.
        let unstaged = Dictionary(missing.map { ($0.body, $0.size) }, uniquingKeysWith: max).filter { hash, _ in
            sealedBodies[hash].map { !FileManager.default.fileExists(atPath: folder.appendingPathComponent($0.chunk).path) } ?? false
        }
        guard unstaged.isEmpty || DownloadPolicy.leavesRoom(expected: Int64(unstaged.values.reduce(0, +))) else { return false }
        let wanted = Set(missing.compactMap { sealedBodies[$0.body]?.chunk })
        do {
            // Every body first, deleting nothing, so a fetch that fails leaves what was staged as it was.
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            for entry in missing {
                guard let chunk = sealedBodies[entry.body]?.chunk else { continue }
                if FileManager.default.fileExists(atPath: folder.appendingPathComponent(chunk).path) { continue }
                guard let object = await fetchBody(chunk, size: entry.size), !Task.isCancelled else { throw CocoaError(.fileReadUnknown) }
                try object.write(to: folder.appendingPathComponent(chunk), options: options)
            }
            // A staging's files. The manifest marks it complete, and an etag on disk always
            // describes the manifest on disk: the old etag goes before a new manifest is written.
            let manifestFile = folder.appendingPathComponent("manifest"), etagFile = folder.appendingPathComponent("etag")
            try? FileManager.default.removeItem(at: etagFile)
            if FileManager.default.fileExists(atPath: etagFile.path) { throw CocoaError(.fileWriteNoPermission) }
            try sealed.write(to: manifestFile, options: options)
            for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
            where !wanted.contains(name) && name != manifestFile.lastPathComponent && name != etagFile.lastPathComponent {
                try? FileManager.default.removeItem(at: folder.appendingPathComponent(name))
            }
            try Data((etag ?? "").utf8).write(to: etagFile, options: options)
        } catch {
            return false
        }
        return true
    }

    /// Deletes the staged bodies that neither the complete copy staged here (its manifest, if
    /// there is one) nor `incoming` names: those of a stage that failed for a version since
    /// replaced, which no unlock would collect.
    private func dropAbandonedBodies(in folder: URL, for target: Target, incoming: [String: MailboxManifest.Entry]) {
        let staged = (try? Data(contentsOf: folder.appendingPathComponent("manifest")))
            .flatMap { try? MailboxSeal.openManifest($0, with: target.key) }.flatMap(MailboxManifest.decode)?.sealedBodies ?? [:]
        let named = Set(staged.values.map(\.chunk) + incoming.values.map(\.chunk))
        for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
        where !named.contains(name) && name != "manifest" && name != "etag" {
            try? FileManager.default.removeItem(at: folder.appendingPathComponent(name))
        }
    }

    /// A body object, read up to its body's size plus its nonce and tag.
    @Sendable func fetchBody(_ chunk: String, size: Int) async -> Data? {
        guard MailboxSeal.isName(chunk), let url = URL(string: "v1/box/c/\(chunk)", relativeTo: relay),
              let (data, response) = try? await session.cappedData(for: URLRequest(url: url), limit: size + MailboxSeal.overhead,
                                                                   within: bodyWithin),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return data
    }

    // MARK: Starter copies

    /// A starter copy, opened and kept in a new data store.
    struct Starter: Equatable {
        var storeID: UUID
        var expires: Date
    }

    /// Brings the invite's starter copy into a new data store, if the connector left one and
    /// the link's signing key signed it. Nil for a link without one, a 404 (the owner has no
    /// Pilot Light, or the connector hasn't sealed it yet), one as old as a copy may be, and
    /// anything that doesn't check.
    /// Only for a claim whose key registered the node: a link for a network already joined
    /// is never tested, so its signing key could be anyone's.
    func openStarter(for claim: PendingClaim, now: Date = .now) async -> Starter? {
        let invite = claim.invite
        guard claim.registeredNode == true, let signingKey = invite.sign else { return nil }
        let starter = MailboxSeal.Starter(authKey: invite.key, host: invite.host)
        guard let url = URL(string: "v1/box/s/\(starter.name)", relativeTo: relay),
              let (object, response) = try? await session.cappedData(for: URLRequest(url: url), limit: Self.maxObject,
                                                                     within: objectWithin),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let plain = try? MailboxSeal.openStarter(object, starter: starter, signedBy: signingKey),
              let manifest = MailboxManifest.decode(plain), Self.isStarter(manifest, of: invite),
              let expires = manifest.expires, expires > now,
              let copy = CopyManifest.decode(plain), copy.entry(for: KeepWarm.target(of: invite.appURL)) != nil,
              now.timeIntervalSince(copy.made) < copy.maxAge else { return nil }
        let storeID = UUID()
        store.fetching(storeID, true)
        defer { store.fetched(storeID, now: now) }
        // Aged from when its computer made it, as a mailbox copy is, so a relay serving an old
        // one can't stretch it, and due for a fresh copy at once, so the first live load brings
        // the guest's own.
        guard await bring(copy, sealed: manifest.sealedBodies, into: storeID, fetch: fetchBody, now: now),
              (try? store.commit(manifest: plain, fetched: min(now - KeepWarm.refreshInterval, copy.made), for: storeID, names: false, now: now)) != nil else {
            store.remove(storeID)
            return nil
        }
        return Starter(storeID: storeID, expires: expires)
    }

    /// Whether a signed manifest is this invite's starter. The signing key signs every invite's
    /// for every host, and anyone holding two links to one app could seal one's starter again
    /// under the other's key: only the invite it names tells them apart (docs/protocol.md).
    static func isStarter(_ manifest: MailboxManifest, of invite: InviteLink) -> Bool {
        manifest.kind == "starter" && PushKeys.normalized(manifest.host) == PushKeys.normalized(invite.host)
            && manifest.invite == invite.invite
    }
}

/// Pilot Light's relay, which this iPhone reaches only over HTTPS, past any proxy.
enum PilotLightRelay {
    static let production = URL(string: "https://relay.ovenlight.app/")!

    /// Debug builds take `-relayURL http://localhost:8787/` for `wrangler dev`.
    static var url: URL {
        #if DEBUG
        if let text = UserDefaults.standard.string(forKey: "relayURL"), let url = URL(string: text.hasSuffix("/") ? text : text + "/") {
            return url
        }
        #endif
        return production
    }

    /// An ephemeral session with no proxy and no cache, which follows a redirect only to the
    /// relay itself over HTTPS. Every iPhone sends the same User-Agent and language, so its
    /// requests name no build, iOS version or language. A request ends after 15 seconds with
    /// nothing arriving, never for its size, so a full copy lands on a slow link. Background
    /// work keeps to iOS's time by its own limit (`MailboxRefresh.backgroundLimit`).
    static func session() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.connectionProxyDictionary = [:]
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        config.timeoutIntervalForRequest = 15
        config.httpAdditionalHeaders = ["User-Agent": "Ovenlight", "Accept-Language": "en"]
        return URLSession(configuration: config, delegate: RelayRedirects(relay: url), delegateQueue: nil)
    }
}

final class RelayRedirects: NSObject, URLSessionTaskDelegate, Sendable {
    let relay: URL

    init(relay: URL) { self.relay = relay }

    static func follows(_ url: URL?, relay: URL) -> Bool {
        url?.scheme?.lowercased() == "https" && url?.host?.lowercased() == relay.host?.lowercased() && url?.port == relay.port
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(Self.follows(request.url, relay: relay) ? request : nil)
    }
}

/// When this iPhone asks the mailbox: after each look, for apps whose computer didn't answer
/// and whose copy is ten minutes old; in background refresh; and on the relay's wake, a
/// background push that says only that a manifest changed, or carries a revocation's
/// record. Copies staged while locked are committed once the iPhone is unlocked.
@MainActor
enum MailboxRefresh {
    /// The background refresh task, as project.yml permits it.
    static let taskID = "com.snowyghost.ovenlight.mailbox"
    /// Asked for after this long at the soonest, which iOS stretches as it sees fit.
    static let backgroundInterval: TimeInterval = 30 * 60
    /// How long background work runs: a wake gets about 30 seconds, and iOS ends an app that
    /// overruns and wakes it less often.
    nonisolated static let backgroundLimit: Duration = .seconds(25)
    /// The launcher's apps, set at launch: background work runs without the root view.
    static var apps: () -> [WebApp] = { [] }
    /// When each store last asked the mailbox, this launch: a 304 or a 404 leaves its copy's
    /// time as it was.
    private(set) static var asked: [UUID: Date] = [:]
    private static let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "mailbox")

    /// Only apps that keep Keep Warm copies, once this iPhone made the push key their
    /// connector seals copies to.
    static func target(for app: WebApp) -> Mailbox.Target? {
        guard KeepWarm.isAvailable(for: app), let key = PushKeys.key(for: app.host, owner: !app.isShared, create: false) else { return nil }
        return Mailbox.Target(host: app.host, storeID: app.dataStoreID, start: app.copyStartTarget, key: key)
    }

    static func afterLook(of node: MembershipNode, answered: Set<String>, now: Date = .now) {
        guard NetworkPath.shared.isSatisfied else { return }
        for app in apps() where NodeManager.shared.node(for: app) === node && !answered.contains(Discovery.normalizedHost(app.host)) {
            fetchIfDue(app, now: now)
        }
    }

    /// Asks for the app's copy unless the one here, or the last ask, came in the last ten minutes.
    static func fetchIfDue(_ app: WebApp, now: Date = .now) {
        let id = app.dataStoreID
        if let last = asked[id], KeepWarmSession.isRecent(last, now: now) { return }
        if let stamp = CopyStore.shared.stamp(for: id, now: now), KeepWarmSession.isRecent(stamp.fetched, now: now) { return }
        asked[id] = now
        // Nil when another fetch held the store: nothing was asked.
        Task { if await fetch(app) == nil, asked[id] == now { asked[id] = nil } }
    }

    /// Asked only for an app whose computer last said it has Pilot Light: the relay sees each
    /// ask, and when it comes. A wake's record and what was staged reach no network, so they
    /// wait on no such answer: a removed guest's iPhone never registers again to hear one.
    @discardableResult
    static func fetch(_ app: WebApp, mailbox: Mailbox = .shared) async -> Mailbox.Outcome? {
        guard PushRegistration.shared.hasPilotLight(app.host), let target = target(for: app) else { return nil }
        let unlocked = UIApplication.shared.isProtectedDataAvailable
        let outcome = await KeepWarmSession.fetch(for: app.dataStoreID) { await mailbox.refresh(target, unlocked: unlocked) }
        if let outcome { handle(outcome, for: app, opened: target) }
        return outcome
    }

    /// Commits the copies staged while the iPhone was locked.
    static func finishStaged() async {
        guard UIApplication.shared.isProtectedDataAvailable else { return }
        let mailbox = Mailbox.shared
        for app in apps() where !Task.isCancelled {
            guard let target = target(for: app), mailbox.hasStaged(target),
                  case let outcome?? = await KeepWarmSession.fetch(for: app.dataStoreID, { await mailbox.finishStaged(target) }) else { continue }
            handle(outcome, for: app, opened: target)
        }
    }

    /// A wake's record, opened with the key of each app that keeps copies: nothing in the
    /// wake says which app it's for. A copy on screen or kept by the pool closes first
    /// (`close`), as when access ends, since the wake may be the only word of it while the
    /// iPhone is offline, unless the record is too old to apply (`Mailbox.ends`). One that
    /// applies ends the fetch under way for its store and waits for it
    /// (`KeepWarmSession.removing`): left running, that fetch could hold the store past the
    /// wake, or commit an older copy after it. Nil when no key opens it, or, for a record that
    /// wouldn't apply, while a page still shows the copy or another fetch holds its store
    /// (`KeepWarmSession.fetch`).
    static func revoke(_ record: Data, mailbox: Mailbox = .shared,
                       close: @MainActor (WebApp) -> Void = { _ = GuestManager.shared.closePages(of: [$0]) }) async -> Mailbox.Outcome? {
        guard let (app, target) = apps().lazy.compactMap({ app in target(for: app).map { (app, $0) } })
                .first(where: { (try? MailboxSeal.openManifest(record, with: $0.1.key)) != nil }) else { return nil }
        // No copy opens until the record is applied: one showing would keep it from applying.
        let outcome: Mailbox.Outcome? = await KeepWarmSession.revoking(app.dataStoreID) {
            let ends = mailbox.ends(record, for: target)
            if ends, KeepWarmSession.showing[app.dataStoreID] != nil {
                close(app)
                // A copy still opening counts until its open ends, and the fetch below would find it
                // showing. The wait ends with that open, since none begins meanwhile.
                await KeepWarmSession.untilClosed(app.dataStoreID)
            }
            // No delete under a page still showing the copy: the fetch refuses one showing.
            guard ends, KeepWarmSession.showing[app.dataStoreID] == nil else {
                return await KeepWarmSession.fetch(for: app.dataStoreID, { await mailbox.revoke(record, for: target) })
            }
            return await KeepWarmSession.removing([app.dataStoreID]) { await mailbox.revoke(record, for: target) }
        }
        guard let outcome else { return nil }
        handle(outcome, for: app, opened: target)
        return outcome
    }

    /// Background refresh: every app's manifest, mostly 304s. Ended after `limit`, or when
    /// the caller is canceled, as the refresh task is when its time runs out.
    static func backgroundWork(within limit: Duration = backgroundLimit) async -> [String: Mailbox.Outcome] {
        await ending(after: limit, manifests)
    }

    /// The relay's wake: a revocation's record first, when it carries one (`revoke`), then
    /// every app's manifest, the wake ended after `limit` as `backgroundWork` is. The record
    /// can wait on a copy still opening (`KeepWarmSession.untilClosed`), and iOS wakes an app
    /// that overruns its 30 seconds less often. The limit ends the wake's wait for the record,
    /// never its taking: one still running is frozen with Ovenlight, and ends once Ovenlight
    /// wakes again or comes to the front. If iOS ends Ovenlight meanwhile, the taking is lost,
    /// and the next mailbox fetch that reaches the relay takes the record, which the relay keeps
    /// as the slot's manifest. Says how it went, as iOS asks.
    static func wake(_ record: Data?, within limit: Duration = backgroundLimit,
                     revoke: @escaping @MainActor (Data) async -> Mailbox.Outcome? = { await MailboxRefresh.revoke($0) }) async -> UIBackgroundFetchResult {
        let taking = record.map { record in Task { await revoke(record) } }
        let (revoked, outcomes) = await ending(after: limit) {
            let taken = FirstResult<Mailbox.Outcome?>()
            if let taking { Task { taken.offer(await taking.value) } } else { taken.offer(nil) }
            return (await withTaskCancellationHandler { await taken.value } onCancel: { taken.offer(nil) }, await manifests())
        }
        if revoked == .removed || revoked == .off
            || outcomes.values.contains(where: { [.updated, .staged, .removed, .off].contains($0) }) { return .newData }
        return outcomes.values.contains(.failed) ? .failed : .noData
    }

    private static func manifests() async -> [String: Mailbox.Outcome] {
        await finishStaged()
        let apps = apps()
        return await withTaskGroup(of: (String, Mailbox.Outcome?).self) { group in
            for app in apps { group.addTask { @MainActor in (app.host, await fetch(app)) } }
            var outcomes: [String: Mailbox.Outcome] = [:]
            for await (host, outcome) in group { outcomes[host] = outcome }
            return outcomes
        }
    }

    /// `body`, canceled after `limit` or when the caller is.
    private static func ending<T: Sendable>(after limit: Duration, _ body: @escaping @MainActor () async -> T) async -> T {
        let work = Task { await body() }
        let deadline = Task {
            if (try? await Task.sleep(for: limit)) != nil { work.cancel() }
        }
        defer { deadline.cancel() }
        return await withTaskCancellationHandler { await work.value } onCancel: { work.cancel() }
    }

    /// The next background refresh, asked for each time Ovenlight goes to the background while
    /// some app's computer has Pilot Light (`fetch`).
    static func schedule() {
        guard !PushRegistration.shared.notifies.isEmpty else { return BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskID) }
        let request = BGAppRefreshTaskRequest(identifier: taskID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: backgroundInterval)
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            log.info("mailbox: background refresh not scheduled: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// `opened`: the target the outcome was opened with.
    private static func handle(_ outcome: Mailbox.Outcome, for app: WebApp, opened: Mailbox.Target) {
        switch outcome {
        case .updated, .staged, .removed, .off, .refused:
            log.notice("mailbox: \(app.host, privacy: .private(mask: .hash)): \(String(describing: outcome), privacy: .public)")
        default:
            break
        }
        // As a 403 `not_invited` ends access. An app of the owner's own only loses its copy. A
        // `removed` opened with a key a claim of the app made anew since (`PushRegistration.renewKey`)
        // came before that claim, and ends nothing.
        if outcome == .removed, app.isShared, target(for: app)?.slot == opened.slot { GuestManager.shared.accessEnded(for: [app]) }
    }

    #if DEBUG
    /// Simulator testing: `-mailboxNow YES` runs the background work at launch and each time
    /// Ovenlight comes to the front, and writes each app's outcome to Documents/mailbox-log.txt.
    static func runIfAsked() async {
        guard UserDefaults.standard.bool(forKey: "mailboxNow") else { return }
        let outcomes = await backgroundWork()
        let lines = outcomes.sorted { $0.key < $1.key }.map { "\($0.key)\t\($0.value)\n" }.joined()
        SavedJSON.appendToDocuments(lines, file: "mailbox-log.txt")
    }
    #endif
}
