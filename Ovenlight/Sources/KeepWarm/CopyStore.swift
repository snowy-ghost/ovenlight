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

    /// A copy's or a mailbox manifest's whoami, read only for the person's ID (`userId`): nil for
    /// none, one that isn't a string, or an empty one, which names no one, as whoami reads it
    /// (`GuestProbe.said`).
    struct Person: Decodable, Equatable {
        var id: String?

        init(from decoder: Decoder) throws {
            id = (try? decoder.container(keyedBy: CodingKeys.self).decode(String.self, forKey: .userId)).flatMap { $0.isEmpty ? nil : $0 }
        }

        private enum CodingKeys: String, CodingKey { case userId }
    }

    var version: Int
    var made: Date
    /// The ID of the person the connector built the copy for.
    var person: String?
    var entries: [Entry]
    /// How long the copy may show from when it came (`CopyStore.young`): the manifest's
    /// `maxAge`, read by `limit`.
    var maxAge: TimeInterval

    /// The format this build reads. A newer one is ignored, and the copy on hand kept.
    static let version = 1
    /// What a copy may hold, on top of the connector's own limits.
    static let maxBody = 8 << 20
    static let maxTotal = 64 << 20
    /// The most entries a copy may hold: the connector writes one for each path it keeps,
    /// `maxRequests` (256) and the start page, so 257, and 300 leaves a margin.
    static let maxEntries = 300

    enum CodingKeys: String, CodingKey { case version, made, whoami, entries, maxAge }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decode(Int.self, forKey: .version)
        made = try c.decode(Date.self, forKey: .made)
        person = try c.decodeIfPresent(Person.self, forKey: .whoami)?.id
        entries = try c.decode(EachDecoded<Entry>.self, forKey: .entries).elements
        maxAge = try Self.limit(in: c, forKey: .maxAge)
    }

    /// A copy's `maxAge`, in whole seconds, wherever a manifest names it (a direct copy, and a
    /// mailbox `copy` or `starter`): absent or null is `CopyStore.maxAge`, which also caps it.
    /// Zero, a negative, a fraction, a string, a bool or a number past 64 bits throws, so the
    /// manifest doesn't decode and the copy on hand stays.
    static func limit<Key: CodingKey>(in c: KeyedDecodingContainer<Key>, forKey key: Key) throws -> TimeInterval {
        guard let seconds = try c.decodeIfPresent(Int64.self, forKey: key) else { return CopyStore.maxAge }
        guard seconds > 0 else { throw DecodingError.dataCorruptedError(forKey: key, in: c, debugDescription: "maxAge isn't positive") }
        return min(TimeInterval(seconds), CopyStore.maxAge)
    }

    /// Decodes and checks a manifest: a known version, and a copy no larger than a copy may
    /// be, in bytes or entries. An entry this build can't use (a path off the app's own origin,
    /// a status a copy doesn't keep, a body that isn't a hash or is too large, a 204 or 304 with
    /// a body, a path seen before) is left out, and costs only itself, as does a header whose value holds a control character, which
    /// would split the reply it is written into. Its whoami is written again for the app, so a
    /// manifest JSONSerialization can't write is none.
    static func decode(_ data: Data) -> CopyManifest? {
        guard data.isWritableJSON, var manifest = try? AdminAPI.decoder.decode(CopyManifest.self, from: data.shallowJSON()), manifest.version == version,
              manifest.entries.count <= maxEntries else { return nil }
        var paths = Set<String>()
        manifest.entries = manifest.entries.filter { entry in
            entry.path.hasPrefix("/") && !entry.path.hasPrefix("//") && (200..<400).contains(entry.status)
                && isHash(entry.body) && (0...maxBody).contains(entry.size) && (entry.size == 0 || !HTTPReply.bodiless(entry.status))
                && paths.insert(entry.path).inserted
        }
        for index in manifest.entries.indices {
            manifest.entries[index].headers = manifest.entries[index].headers.filter {
                copiedHeaders.contains($0.key.lowercased()) && !$0.value.unicodeScalars.contains { $0 != "\t" && $0.properties.generalCategory == .control }
            }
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
/// Support named after the store, holding `copy.json` (the manifest as fetched, and when) and
/// its bodies by hash. Copies kept here stay out of backups and are readable only while the
/// iPhone is unlocked. One from the mailbox that comes while it's locked waits staged, readable
/// from the first unlock after a restart, until it's kept here (`Mailbox`). Beside them,
/// `people` keeps whom each store's computer takes this iPhone for (`person(of:)`).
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
    /// Whom each store's computer took this iPhone for, as `see` and `commit` said since launch,
    /// whether or not its record was written (`person(of:)`).
    private let persons = OSAllocatedUnfairLock<[UUID: String]>(initialState: [:])

    static let shared = CopyStore(root: FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Ovenlight/copies", isDirectory: true))

    /// A copy not refreshed for this long is deleted: a guest removed while away loses it
    /// even if their iPhone never hears of it. The longest a copy may show, and how long it
    /// shows unless its manifest names less (`CopyManifest.limit`).
    static let maxAge: TimeInterval = 30 * 24 * 60 * 60

    /// Whether a copy fetched at `fetched` may still show, with its limit `maxAge`. One fetched
    /// while the clock ran more than a day ahead isn't, or it would outlive its limit by the
    /// difference once the clock is set back. Less is allowed, so a small correction keeps a
    /// copy, which can then outlive its limit by as much.
    static func young(_ fetched: Date, maxAge: TimeInterval, now: Date) -> Bool {
        (-24 * 60 * 60..<maxAge).contains(now.timeIntervalSince(fetched))
    }

    /// When a copy was made, when this iPhone brought it, whom it was built for, and its limit.
    struct Stamp: Equatable, Sendable {
        let made: Date
        let fetched: Date
        let person: String?
        var maxAge = CopyStore.maxAge

        func young(now: Date) -> Bool { CopyStore.young(fetched, maxAge: maxAge, now: now) }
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

    /// How deep `copy.json` may nest: it holds the manifest `commit` took one level down.
    private static let fileDepth = Data.maxJSONDepth + 1

    /// Outside every store's folder, so no removal of a copy takes it.
    private var people: URL { root.deletingLastPathComponent().appendingPathComponent("people", isDirectory: true) }

    /// The store's copy, unless there's none, it's too old, which is then deleted, or it was
    /// built for someone other than the person this iPhone is at its computer (`person(of:)`).
    func copy(for storeID: UUID, now: Date = .now) -> Copy? {
        guard let (fetched, manifest, raw) = readCopy(storeID) else { return nil }
        guard Self.young(fetched, maxAge: manifest.maxAge, now: now) else {
            expire(storeID, now: now)
            return nil
        }
        let whoami = (try? JSONSerialization.jsonObject(with: raw) as? [String: Any])?["whoami"] as? [String: Any] ?? [:]
        return Copy(manifest: manifest, whoami: whoami, directory: directory(for: storeID))
    }

    /// The store's copy file as `commit` wrote it, whatever its age: when it was fetched, its
    /// manifest, and the manifest's bytes as they came. Nil when there's none, it can't be read,
    /// or it was built for someone else.
    private func readCopy(_ storeID: UUID) -> (fetched: Date, manifest: CopyManifest, raw: Data)? {
        guard let data = try? Data(contentsOf: copyFile(storeID)), let (fetched, raw) = Self.unwrap(data),
              let manifest = CopyManifest.decode(raw), person(of: storeID).map({ $0 == manifest.person }) ?? true else { return nil }
        return (fetched, manifest, raw)
    }

    private static let filePrefix = Data(#"{"fetched":""#.utf8), fileManifest = Data(#"","manifest":"#.utf8)

    /// `copy.json`: when a manifest was fetched, and its bytes as they came.
    private static func wrap(_ raw: Data, fetched: Date) -> Data {
        filePrefix + Data(ISO8601DateFormatter().string(from: fetched).utf8) + fileManifest + raw + Data("}".utf8)
    }

    private static func unwrap(_ file: Data) -> (fetched: Date, manifest: Data)? {
        guard file.starts(with: filePrefix), file.last == UInt8(ascii: "}"),
              let middle = file.range(of: fileManifest, in: file.startIndex + filePrefix.count..<file.endIndex),
              let fetched = AdminAPI.parseDate(String(decoding: file[(file.startIndex + filePrefix.count)..<middle.lowerBound], as: UTF8.self))
        else { return nil }
        return (fetched, Data(file[middle.upperBound..<(file.endIndex - 1)]))
    }

    /// What `warm` reads of `copy.json`, which `commit` checked whole: the dates and the
    /// person, none of its entries.
    private struct StampFile: Decodable {
        struct Manifest: Decodable {
            let version: Int
            let made: Date
            let whoami: CopyManifest.Person?
            let maxAge: TimeInterval

            private enum CodingKeys: String, CodingKey { case version, made, whoami, maxAge }

            init(from decoder: Decoder) throws {
                let c = try decoder.container(keyedBy: CodingKeys.self)
                version = try c.decode(Int.self, forKey: .version)
                made = try c.decode(Date.self, forKey: .made)
                whoami = try c.decodeIfPresent(CopyManifest.Person.self, forKey: .whoami)
                maxAge = try CopyManifest.limit(in: c, forKey: .maxAge)
            }
        }
        let fetched: Date
        let manifest: Manifest
    }

    /// When the store's copy was made and fetched, if it has one young enough to show: from
    /// what `warm` read and what commits and removals since have said, never from disk, since
    /// tiles draw from it on the main thread.
    func stamp(for storeID: UUID, now: Date = .now) -> Stamp? {
        guard case .copy(let stamp) = stamps.withLock({ $0[storeID] }), stamp.young(now: now) else { return nil }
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
                if !stamp.young(now: now) { expire(id, now: now) }
            case Known.none?:
                if hasAged(directory(for: id), now: now) { expire(id, now: now) }
            case nil:
                break
            }
        }
        return found
    }

    /// Whether a folder is there whose files were all written `maxAge` ago or more: for one
    /// that can't be read, as while the iPhone is locked, so never by the copy's own limit.
    private func hasAged(_ folder: URL, now: Date) -> Bool {
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: folder.path) else { return false }
        return names.allSatisfy { name in
            let written = try? FileManager.default.attributesOfItem(atPath: folder.appendingPathComponent(name).path)[.modificationDate] as? Date
            return written.map { now.timeIntervalSince($0) >= Self.maxAge } ?? false
        }
    }

    /// Whether the store's copy, as `warm` read it or a commit since said, is past its age
    /// (`young`).
    func hasAged(_ storeID: UUID, now: Date) -> Bool {
        guard case .copy(let stamp)? = stamps.withLock({ $0[storeID] }) else { return false }
        return !stamp.young(now: now)
    }

    /// Deletes a store's copy or files that have aged, unless a fetch may be writing to it, or
    /// has made a new copy since they were found.
    func expire(_ storeID: UUID, now: Date) {
        fetches.withLock { if $0[storeID] == nil, stamp(for: storeID, now: now) == nil { remove(storeID) } }
    }

    /// Marks a fetch that may write to the store as under way, or as over.
    func fetching(_ storeID: UUID, _ underWay: Bool) {
        fetches.withLock { $0[storeID] = underWay ? ($0[storeID] ?? 0) + 1 : $0[storeID].flatMap { $0 > 1 ? $0 - 1 : nil } }
    }

    /// Marks a fetch as over, as its `defer` does whether it failed or was cancelled. Once the
    /// last one ends, a copy aged at `now` goes whole, as `warm` would take it, read from disk
    /// first when not known yet. One that can't be read, as while the iPhone is locked, goes at
    /// the first fetch end or `warm` after it opens. One fetched after `now` is a later fetch's,
    /// left for it or `warm`, which still takes one fetched while the clock ran ahead.
    func fetched(_ storeID: UUID, now: Date) {
        fetching(storeID, false)
        _ = readStamp(for: storeID, now: now)
        // Under the count's lock, as in `expire`, so no fetch commits between the look and the removal.
        fetches.withLock {
            guard $0[storeID] == nil, case .copy(let stamp)? = stamps.withLock({ $0[storeID] }), stamp.fetched <= now, !stamp.young(now: now) else { return }
            remove(storeID)
        }
    }

    #if DEBUG
    /// Tests: runs `body` holding the lock the fetches are counted under, as a delete does.
    func holdingFetchCount(_ body: () -> Void) { fetches.withLock { _ in body() } }
    #endif

    /// The store's stamp as its copy file says, or nil while the file can't be read yet. An
    /// aged copy goes now (`expire`), or stays known by its stamp, so one a fetch under way
    /// keeps goes by the same age after.
    private func read(_ storeID: UUID, now: Date) -> Known? {
        guard FileManager.default.fileExists(atPath: copyFile(storeID).path) else { return Known.none }
        guard let data = try? Data(contentsOf: copyFile(storeID)) else { return nil }
        guard let file = try? AdminAPI.decoder.decode(StampFile.self, from: data.shallowJSON(limit: Self.fileDepth)), file.manifest.version == CopyManifest.version else {
            return Known.none
        }
        let stamp = Stamp(made: file.manifest.made, fetched: file.fetched, person: file.manifest.whoami?.id, maxAge: file.manifest.maxAge)
        if !stamp.young(now: now) { expire(storeID, now: now) }
        return .copy(stamp)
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

    /// Makes `manifest` the store's copy, fetched at `fetched`: its bodies must all be here, and
    /// it must be built for the person this iPhone is at its computer (`person(of:)`), once one
    /// is known: the first copy names them. One from the computer (`direct`) is its current
    /// build, and replaces the one here; one from the mailbox mustn't be older than it
    /// (`holdsNewer` at `now`, as a mailbox copy's `fetched` is its `made`, which may be days
    /// before). With none yet, it names them unless `names` is false, as for a starter:
    /// its claim may settle to the person this iPhone already is, which the first whoami says.
    /// Bodies it doesn't name then go (`collect`). Each caller commits from its own `fetching`.
    func commit(manifest raw: Data, fetched: Date, for storeID: UUID, direct: Bool = true, names: Bool = true, now: Date = .now) throws {
        let person = self.person(of: storeID)
        guard let manifest = CopyManifest.decode(raw),
              manifest.entries.allSatisfy({ hasBody($0.body, in: storeID) }),
              person.map({ $0 == manifest.person }) ?? true, direct || !holdsNewer(than: manifest, in: storeID, now: now)
        else { throw CocoaError(.fileWriteUnknown) }
        try prepare(storeID)
        try Self.wrap(raw, fetched: fetched).write(to: copyFile(storeID), options: [.atomic, .completeFileProtection])
        stamps.withLock { $0[storeID] = .copy(Stamp(made: manifest.made, fetched: fetched, person: manifest.person, maxAge: manifest.maxAge)) }
        // Never over a whoami seen or written meanwhile.
        if names, person == nil, let id = manifest.person {
            persons.withLock { persons in
                guard persons[storeID] == nil else { return }
                try? FileManager.default.createDirectory(at: people, withIntermediateDirectories: true)
                guard (try? Data(id.utf8).write(to: record(storeID), options: [.withoutOverwriting, .completeFileProtectionUntilFirstUserAuthentication])) != nil else { return }
                persons[storeID] = id
            }
        }
        collect(storeID, now: now)
    }

    /// Deletes the bodies neither the copy here nor `manifest`, about to be fetched, names, as
    /// `Mailbox.stage` does its own, so failed fetches of a changing copy leave one copy's worth
    /// at most. Never while the copy here can't be read or has aged at `now`, nor while
    /// another fetch is under way: it may have written or counted on a body for a copy it
    /// hasn't saved yet, and a later collection takes what this one leaves. The copy is read
    /// under the lock the fetches are counted under, so none commits or starts partway through.
    func collect(_ storeID: UUID, keeping manifest: CopyManifest? = nil, now: Date) {
        let folder = directory(for: storeID)
        fetches.withLock { fetches in
            guard fetches[storeID] ?? 0 <= 1 else { return }
            var named = Set(manifest?.entries.map(\.body) ?? [])
            if exists(storeID) {
                guard let copy = readCopy(storeID), Self.young(copy.fetched, maxAge: copy.manifest.maxAge, now: now) else { return }
                named.formUnion(copy.manifest.entries.map(\.body))
            }
            for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
                where name != "copy.json" && !named.contains(name) {
                try? FileManager.default.removeItem(at: folder.appendingPathComponent(name))
            }
        }
    }

    /// Whether the store holds a copy a mailbox copy mustn't replace: the same person's, made
    /// after it, or after it came if that's sooner, from the computer or the mailbox. From its
    /// stamp, read from disk when not known yet (`readStamp`), so a copy `warm` hasn't read still
    /// holds back an older one. Off the main thread.
    func holdsNewer(than copy: CopyManifest, in storeID: UUID, now: Date) -> Bool {
        guard let here = readStamp(for: storeID, now: now), here.person == copy.person else { return false }
        return min(here.made, here.fetched) > copy.made
    }

    func remove(_ storeID: UUID) {
        try? FileManager.default.removeItem(at: directory(for: storeID))
        stamps.withLock { $0[storeID] = Known.none }
    }

    /// The ID of the person the store's computer last took this iPhone for, or nil before any
    /// said: its last whoami (`see`), or before any, the first copy that came. No copy changes
    /// it after that: without the computer's clock nothing tells a mailbox copy made before a
    /// move from one made after a move back, and a direct one could have been made before a
    /// move its whoami since told of. Only that person's copies come in or open. Kept outside
    /// the copies, readable after the first unlock, so a removal of the copy keeps it, until the
    /// store goes.
    /// Once said since launch, it's what was said, though the record couldn't be written.
    func person(of storeID: UUID) -> String? {
        persons.withLock { $0[storeID] } ?? recorded(storeID)
    }

    private func record(_ storeID: UUID) -> URL { people.appendingPathComponent(storeID.uuidString) }

    /// The store's record. An empty file, the first copy's create-only write cut short, is none.
    private func recorded(_ storeID: UUID) -> String? {
        (try? String(contentsOf: record(storeID), encoding: .utf8)).flatMap { $0.isEmpty ? nil : $0 }
    }

    /// The store's computer takes this iPhone for `person` now, as its whoami says (see
    /// `person(of:)`). True when it took it for someone else before, as after a move: the copy
    /// here is theirs.
    @discardableResult
    func see(_ person: String, for storeID: UUID) -> Bool {
        persons.withLock { persons in
            let before = persons[storeID] ?? recorded(storeID)
            guard before != person else { return false }
            try? FileManager.default.createDirectory(at: people, withIntermediateDirectories: true)
            try? Data(person.utf8).write(to: record(storeID), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            // Taken for them even when the record can't be written, as on a full disk: the copy here is another person's.
            persons[storeID] = person
            return before != nil
        }
    }

    /// Carries whom the store's computer took this iPhone for to the store that takes its place,
    /// as Clear App Data keeps the app and its notification key: the computer takes this iPhone
    /// for the same person. Before the new store is used, so no copy comes into it without one.
    func carryPerson(from old: UUID, to new: UUID) {
        guard let person = person(of: old) else { return }
        // A sweep keeps it before the app is saved with it.
        madeSinceLaunch.withLock { _ = $0.insert(new) }
        see(person, for: new)
    }

    /// Deletes whom the store's computer took this iPhone for, as its app goes (`person(of:)`).
    func removePerson(of storeID: UUID) {
        persons.withLock { persons in
            try? FileManager.default.removeItem(at: record(storeID))
            persons[storeID] = nil
        }
    }

    /// Deletes the copies of stores no app uses any more, and whom their computers took this
    /// iPhone for, but for stores made since launch.
    func sweep(keeping storeIDs: Set<UUID>) {
        for folder in [root, people] {
            for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? [] {
                let id = UUID(uuidString: name)
                // Asked after the listing: a store noted then made since is in it.
                if let id, storeIDs.contains(id) || madeSinceLaunch.withLock({ $0.contains(id) }) { continue }
                try? FileManager.default.removeItem(at: folder.appendingPathComponent(name))
                if let id {
                    stamps.withLock { $0[id] = Known.none }
                    persons.withLock { $0[id] = nil }
                }
            }
        }
    }

    /// Creates the store's folder.
    private func prepare(_ storeID: UUID) throws {
        // Noted before the folder is made, so a sweep never finds it unnoted.
        if !FileManager.default.fileExists(atPath: directory(for: storeID).path) {
            madeSinceLaunch.withLock { _ = $0.insert(storeID) }
        }
        try FileManager.default.createDirectory(at: directory(for: storeID), withIntermediateDirectories: true)
    }
}
