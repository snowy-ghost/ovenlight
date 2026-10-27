import CryptoKit
import Foundation
import os

/// A member's copy of an app, as the connector answers `GET /__ovenlight/copy`: what the
/// app answered each path this person's devices used. Bodies are fetched by their SHA-256
/// from `/__ovenlight/copy/<sha256>`.
struct CopyManifest: Decodable, Equatable {
    struct Entry: Decodable, Equatable {
        var path: String
        var status: Int
        var headers: [String: String]
        var body: String
        var size: Int
    }

    /// A copy's whoami, read only for the person's ID (`userId`): nil for none, or one that
    /// isn't a string.
    struct Person: Decodable, Equatable {
        var id: String?

        init(from decoder: Decoder) throws {
            id = try? decoder.container(keyedBy: CodingKeys.self).decode(String.self, forKey: .userId)
        }

        private enum CodingKeys: String, CodingKey { case userId }
    }

    var version: Int
    var made: Date
    /// The ID of the person the connector built the copy for.
    var person: String?
    var entries: [Entry]

    /// The format this build reads. A newer one is ignored, and the copy on hand kept.
    static let version = 1
    /// What a copy may hold, on top of the connector's own limits.
    static let maxBody = 8 << 20
    static let maxTotal = 64 << 20

    enum CodingKeys: String, CodingKey { case version, made, whoami, entries }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decode(Int.self, forKey: .version)
        made = try c.decode(Date.self, forKey: .made)
        person = try c.decodeIfPresent(Person.self, forKey: .whoami)?.id
        entries = try c.decode(EachDecoded<Entry>.self, forKey: .entries).elements
    }

    /// Decodes and checks a manifest: a known version, and a copy no larger than a copy may
    /// be. An entry this build can't use (a path off the app's own origin, a status a copy
    /// doesn't keep, a body that isn't a hash or is too large, a path seen before) is left
    /// out, and costs only itself.
    static func decode(_ data: Data) -> CopyManifest? {
        guard var manifest = try? AdminAPI.decoder.decode(CopyManifest.self, from: data), manifest.version == version else { return nil }
        var paths = Set<String>()
        manifest.entries = manifest.entries.filter { entry in
            entry.path.hasPrefix("/") && !entry.path.hasPrefix("//") && (200..<400).contains(entry.status)
                && isHash(entry.body) && (0...maxBody).contains(entry.size) && paths.insert(entry.path).inserted
        }
        for index in manifest.entries.indices {
            manifest.entries[index].headers = manifest.entries[index].headers.filter { copiedHeaders.contains($0.key.lowercased()) }
        }
        return manifest.entries.reduce(0) { $0 + $1.size } <= maxTotal ? manifest : nil
    }

    /// The headers a copy keeps, as the connector picks them (`copiedHeaders` and a
    /// redirect's Location, connector/internal/copies): what a body is, and the security
    /// headers the app chose. Never a cookie.
    static let copiedHeaders: Set<String> = ["content-type", "content-language", "content-security-policy", "x-content-type-options",
                                             "x-frame-options", "referrer-policy", "permissions-policy", "cross-origin-opener-policy",
                                             "cross-origin-embedder-policy", "cross-origin-resource-policy", "location"]

    static func isHash(_ text: String) -> Bool {
        text.utf8.count == 64 && text.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    func entry(for target: String) -> Entry? {
        entries.first { $0.path == target }
    }
}

/// The copies on this iPhone, one per app's data store: a copy is part of what the app
/// keeps here, so it lives and dies with the store. Each is a folder in Application
/// Support named after the store, holding `copy.json` (the manifest as fetched, and when),
/// `made` (when the copy was made), after a move `dropped` (`drop`), and its bodies by
/// hash. Copies stay out of backups and are readable only while the iPhone is unlocked.
struct CopyStore: Sendable {
    let root: URL
    /// What `warm` and `readStamp` read, by store, and what commits and removals since have
    /// said: all `stamp` reads.
    private let stamps = OSAllocatedUnfairLock<[UUID: Known]>(initialState: [:])
    /// How many fetches may be writing to each store (see `fetching`), where nothing goes
    /// for its age meanwhile (see `expire`).
    private let fetches = OSAllocatedUnfairLock<[UUID: Int]>(initialState: [:])
    /// Stores made since launch, which `sweep` leaves: one is filled before its app names it,
    /// as a starter's is while its join adds the app.
    private let madeSinceLaunch = OSAllocatedUnfairLock<Set<UUID>>(initialState: [])

    static let shared = CopyStore(root: FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Ovenlight/copies", isDirectory: true))

    /// A copy not refreshed for this long is deleted: a guest removed while away loses it
    /// even if their iPhone never hears of it.
    static let maxAge: TimeInterval = 30 * 24 * 60 * 60

    /// When a copy was made, when this iPhone brought it, and whom it was built for.
    struct Stamp: Equatable, Sendable {
        let made: Date
        let fetched: Date
        let person: String?
    }

    private enum Known: Sendable {
        case copy(Stamp)
        case none
    }

    /// Read once and never changed, so it goes between threads as it is.
    struct Copy: @unchecked Sendable {
        let manifest: CopyManifest
        /// The manifest's whoami answer, to answer `whoami` from.
        let whoami: [String: Any]
        let directory: URL

        func body(of entry: CopyManifest.Entry) -> Data? {
            try? Data(contentsOf: directory.appendingPathComponent(entry.body))
        }
    }

    func directory(for storeID: UUID) -> URL {
        root.appendingPathComponent(storeID.uuidString, isDirectory: true)
    }

    private func copyFile(_ storeID: UUID) -> URL {
        directory(for: storeID).appendingPathComponent("copy.json")
    }

    private func madeFile(_ storeID: UUID) -> URL {
        directory(for: storeID).appendingPathComponent("made")
    }

    private func droppedFile(_ storeID: UUID) -> URL {
        directory(for: storeID).appendingPathComponent("dropped")
    }

    /// When the store's copy was made, or when it came if that's sooner, kept beside it and
    /// readable while the iPhone is locked, after its first unlock, where the copy isn't: a
    /// revocation or a copy made before it is stale. A copy can't have been made after it
    /// came, so one from a computer whose clock ran ahead holds back nothing made since.
    func made(of storeID: UUID) -> Date? {
        (try? String(contentsOf: madeFile(storeID), encoding: .utf8)).flatMap(Double.init).map(Date.init(timeIntervalSince1970:))
    }

    /// The store's copy, unless there's none or it's too old, which is then deleted.
    func copy(for storeID: UUID, now: Date = .now) -> Copy? {
        guard let data = try? Data(contentsOf: copyFile(storeID)),
              let file = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let fetchedText = file["fetched"] as? String, let fetched = AdminAPI.parseDate(fetchedText),
              let raw = file["manifest"], let manifestData = try? JSONSerialization.data(withJSONObject: raw),
              let manifest = CopyManifest.decode(manifestData) else { return nil }
        guard now.timeIntervalSince(fetched) < Self.maxAge else {
            expire(storeID, now: now)
            return nil
        }
        let whoami = (raw as? [String: Any])?["whoami"] as? [String: Any] ?? [:]
        return Copy(manifest: manifest, whoami: whoami, directory: directory(for: storeID))
    }

    /// What `warm` reads of `copy.json`, which `commit` checked whole: the dates and the
    /// person, none of its entries.
    private struct StampFile: Decodable {
        struct Manifest: Decodable {
            let version: Int
            let made: Date
            let whoami: CopyManifest.Person?
        }
        let fetched: Date
        let manifest: Manifest
    }

    /// When the store's copy was made and fetched, if it has one young enough to show: from
    /// what `warm` read and what commits and removals since have said, never from disk, since
    /// tiles draw from it on the main thread.
    func stamp(for storeID: UUID, now: Date = .now) -> Stamp? {
        guard case .copy(let stamp) = stamps.withLock({ $0[storeID] }), now.timeIntervalSince(stamp.fetched) < Self.maxAge else { return nil }
        return stamp
    }

    /// The same, read from disk first when it isn't known yet, so a copy `warm` hasn't read
    /// never passes for none, as for an app opened before the launch's warm is done. Off the
    /// main thread.
    func readStamp(for storeID: UUID, now: Date = .now) -> Stamp? {
        if stamps.withLock({ $0[storeID] }) == nil, let known = read(storeID, now: now) {
            // A commit or removal meanwhile knows better.
            stamps.withLock { if $0[storeID] == nil { $0[storeID] = known } }
        }
        return stamp(for: storeID, now: now)
    }

    /// Whether the store has a copy, readable or not yet.
    func exists(_ storeID: UUID) -> Bool {
        FileManager.default.fileExists(atPath: copyFile(storeID).path)
    }

    /// Reads the stamp of each store not known yet from disk, off the main thread: at launch,
    /// and each time Ovenlight comes to the front, for a copy that couldn't be read before
    /// (its files open only while the iPhone is unlocked). A copy too old goes, read now or
    /// before, and so do the bodies of a fetch that never made a copy, once all of them
    /// are. Says whether it found a copy, for tiles drawn before to draw again.
    @discardableResult
    func warm(now: Date = .now) -> Bool {
        var found = false
        for name in (try? FileManager.default.contentsOfDirectory(atPath: root.path)) ?? [] {
            guard let id = UUID(uuidString: name) else { continue }
            if stamps.withLock({ $0[id] }) == nil, readStamp(for: id, now: now) != nil { found = true }
            switch stamps.withLock({ $0[id] }) {
            case .copy(let stamp)?:
                if now.timeIntervalSince(stamp.fetched) >= Self.maxAge { expire(id, now: now) }
            case Known.none?:
                if hasAged(directory(for: id), now: now) { expire(id, now: now) }
            case nil:
                break
            }
        }
        return found
    }

    /// Whether a folder is there whose files were all written `maxAge` ago or more.
    private func hasAged(_ folder: URL, now: Date) -> Bool {
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: folder.path) else { return false }
        return names.allSatisfy { name in
            let written = try? FileManager.default.attributesOfItem(atPath: folder.appendingPathComponent(name).path)[.modificationDate] as? Date
            return written.map { now.timeIntervalSince($0) >= Self.maxAge } ?? false
        }
    }

    /// Deletes a store's copy or files that have aged, unless a fetch may be writing to it, or
    /// has made a new copy since they were found.
    private func expire(_ storeID: UUID, now: Date) {
        fetches.withLock { if $0[storeID] == nil, stamp(for: storeID, now: now) == nil { remove(storeID) } }
    }

    /// Marks a fetch that may write to the store as under way, or as over.
    func fetching(_ storeID: UUID, _ underWay: Bool) {
        fetches.withLock { $0[storeID] = underWay ? ($0[storeID] ?? 0) + 1 : $0[storeID].flatMap { $0 > 1 ? $0 - 1 : nil } }
    }

    /// The store's stamp as its copy file says, or nil while the file can't be read yet.
    private func read(_ storeID: UUID, now: Date) -> Known? {
        guard FileManager.default.fileExists(atPath: copyFile(storeID).path) else { return Known.none }
        guard let data = try? Data(contentsOf: copyFile(storeID)) else { return nil }
        guard let file = try? AdminAPI.decoder.decode(StampFile.self, from: data), file.manifest.version == CopyManifest.version else {
            return Known.none
        }
        guard now.timeIntervalSince(file.fetched) < Self.maxAge else {
            expire(storeID, now: now)
            return Known.none
        }
        return .copy(Stamp(made: file.manifest.made, fetched: file.fetched, person: file.manifest.whoami?.id))
    }

    func hasBody(_ hash: String, in storeID: UUID) -> Bool {
        FileManager.default.fileExists(atPath: directory(for: storeID).appendingPathComponent(hash).path)
    }

    /// Keeps a body, after checking it is what its hash names.
    func writeBody(_ data: Data, hash: String, in storeID: UUID) throws {
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        guard digest == hash, data.count <= CopyManifest.maxBody else { throw CocoaError(.fileWriteInvalidFileName) }
        try prepare(storeID)
        try data.write(to: directory(for: storeID).appendingPathComponent(hash), options: [.atomic, .completeFileProtection])
    }

    /// Makes `manifest` the store's copy, fetched at `fetched`: its bodies must all be
    /// here, and the store mustn't hold it back (`holdsBack`). Bodies it doesn't name then go.
    func commit(manifest raw: Data, fetched: Date, for storeID: UUID) throws {
        guard let manifest = CopyManifest.decode(raw),
              manifest.entries.allSatisfy({ hasBody($0.body, in: storeID) }),
              !holdsBack(manifest, in: storeID, now: fetched)
        else { throw CocoaError(.fileWriteUnknown) }
        let stamp = ISO8601DateFormatter().string(from: fetched)
        let file = Data(#"{"fetched":"\#(stamp)","manifest":"#.utf8) + raw + Data("}".utf8)
        try prepare(storeID)
        try file.write(to: copyFile(storeID), options: [.atomic, .completeFileProtection])
        // After the copy, so a write cut short leaves it older, never newer, than the copy.
        try? Data(String(min(manifest.made, fetched).timeIntervalSince1970).utf8)
            .write(to: madeFile(storeID), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        stamps.withLock { $0[storeID] = .copy(Stamp(made: manifest.made, fetched: fetched, person: manifest.person)) }
        let named = Set(manifest.entries.map(\.body))
        let folder = directory(for: storeID)
        for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
            where name != "copy.json" && name != "made" && name != "dropped" && !named.contains(name) {
            try? FileManager.default.removeItem(at: folder.appendingPathComponent(name))
        }
    }

    /// Whether the store holds `copy` back: one built for the person whose copy a move dropped,
    /// made no later than the look that dropped it (`drop`), or the same person's made before
    /// the copy here (`made(of:)`), from the computer or the mailbox. Another person's never
    /// holds it back: after a move, the connector may hand on the new person's copy made before it.
    func holdsBack(_ copy: CopyManifest, in storeID: UUID, now: Date = .now) -> Bool {
        if let note = dropped(storeID), note.person == copy.person ?? "", note.lookedAt.map({ copy.made <= $0 }) ?? true {
            return true
        }
        guard let here = self.copy(for: storeID, now: now), here.manifest.person == copy.person else { return false }
        return (made(of: storeID) ?? here.manifest.made) > copy.made
    }

    func remove(_ storeID: UUID) {
        try? FileManager.default.removeItem(at: directory(for: storeID))
        stamps.withLock { $0[storeID] = Known.none }
    }

    /// Deletes the store's copy, which a look found built for `person` (nil for no one) when
    /// it takes this iPhone for someone else, as after a move (`KeepWarmSession.dropCopy`).
    /// Until a look takes the iPhone for them again (`admit`), no copy built for them comes in,
    /// from the computer or the mailbox, that was made no later than `lookedAt`, when that
    /// look's whoami answered by its computer's clock, nor any when it didn't say. Until the
    /// connector replaces it, the relay can serve one made before the move, as the one this
    /// iPhone took, and with the copy gone neither its ETag nor its `seq` stops it. One made
    /// after the look was built since, as after a move back, since the move deleted the ones
    /// before. A copy's `made` is on the same clock, so the iPhone's doesn't count. The note is
    /// kept beside the copies, readable as `made` is, until the store goes or ages out.
    func drop(_ storeID: UUID, person: String?, lookedAt: Date?) {
        remove(storeID)
        try? prepare(storeID)
        let note = (lookedAt.map { String($0.timeIntervalSince1970) } ?? "") + "\n" + (person ?? "")
        try? Data(note.utf8).write(to: droppedFile(storeID), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    /// A look took this iPhone for `person`: copies built for them come in again (see `drop`).
    func admit(_ person: String, in storeID: UUID) {
        if dropped(storeID)?.person == person { try? FileManager.default.removeItem(at: droppedFile(storeID)) }
    }

    /// The person `drop` keeps copies out for, empty for no one, and the look's time it keeps
    /// out those made no later than, nil for all of them.
    private func dropped(_ storeID: UUID) -> (person: String, lookedAt: Date?)? {
        guard let note = try? String(contentsOf: droppedFile(storeID), encoding: .utf8) else { return nil }
        let (time, person) = note.firstIndex(of: "\n").map { (note[..<$0], note[note.index(after: $0)...]) } ?? ("", note[...])
        return (String(person), Double(time).map(Date.init(timeIntervalSince1970:)))
    }

    /// Deletes the copies of stores no app uses any more, but for stores made since launch.
    func sweep(keeping storeIDs: Set<UUID>) {
        for name in (try? FileManager.default.contentsOfDirectory(atPath: root.path)) ?? [] {
            let id = UUID(uuidString: name)
            // Asked after the listing: a store noted then made since is in it.
            if let id, storeIDs.contains(id) || madeSinceLaunch.withLock({ $0.contains(id) }) { continue }
            try? FileManager.default.removeItem(at: root.appendingPathComponent(name))
            if let id { stamps.withLock { $0[id] = Known.none } }
        }
    }

    /// Creates the store's folder, keeping every copy out of backups: they belong to this
    /// iPhone, and a fresh one comes from the computer.
    private func prepare(_ storeID: UUID) throws {
        // Noted before the folder is made, so a sweep never finds it unnoted.
        if !FileManager.default.fileExists(atPath: directory(for: storeID).path) {
            madeSinceLaunch.withLock { _ = $0.insert(storeID) }
        }
        try FileManager.default.createDirectory(at: directory(for: storeID), withIntermediateDirectories: true)
        var root = root
        root.excludeFromBackup()
    }
}
