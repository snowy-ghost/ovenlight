import Combine
import os
import UIKit

/// Ovenlight's place in someone else's network: a guest device, one per owner whose invite
/// was accepted, with its own node, state directory and loopback proxy. The owner's own
/// network is not a stored membership; it is always `Membership.ownerID`.
struct Membership: Codable, Identifiable, Equatable {
    /// The owner's own node.
    static let ownerID = "owner"

    var id: String
    /// The person who shared ("Riley").
    var ownerName: String
    var controlURL: URL
    /// The part of the app names after the first label; with the control URL it tells
    /// one owner's network from another.
    var networkDomain: String
    /// This phone's person's name in the owner's network, as a claim answered or whoami says
    /// now. Never an invite's `to`: a claim that hasn't landed names no one yet.
    var guestName: String
    var created: Date
    /// The node registered with an invite key at least once. From then on it restarts
    /// from its saved state, and losing its login means the owner removed it.
    var joined: Bool
    /// Invites accepted but not claimed yet, with their keys.
    var pendingClaims: [PendingClaim]
    /// This iPhone's name in the owner's network, its own per membership so owners who
    /// compare notes can't tell it's the same phone.
    var hostName: String
    /// Joined with a trial server's invite (`InviteLink.isTrial`), kept so its words hold
    /// after a restart.
    var trial: Bool

    init(id: String = UUID().uuidString, invite: InviteLink, created: Date = .now) {
        self.id = id
        ownerName = invite.owner
        controlURL = invite.control
        networkDomain = invite.networkDomain
        guestName = ""
        self.created = created
        joined = false
        pendingClaims = []
        hostName = Self.randomHostName()
        trial = invite.isTrial
    }

    /// `ovenlight-` plus a short random suffix.
    static func randomHostName() -> String {
        let alphabet = Array("abcdefghijklmnopqrstuvwxyz0123456789")
        return "ovenlight-" + String((0..<6).map { _ in alphabet.randomElement()! })
    }

    func matches(_ invite: InviteLink) -> Bool {
        controlURL == invite.control && networkDomain == invite.networkDomain
    }

    /// The key a node that hasn't joined yet registers with.
    var joinKey: String? { joined ? nil : pendingClaims.first?.invite.key }
}

extension Membership {
    /// Only what the node runs on is required; the rest falls back, so a file another
    /// version wrote still loads.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        controlURL = try c.decode(URL.self, forKey: .controlURL)
        networkDomain = try c.decode(String.self, forKey: .networkDomain)
        joined = try c.decode(Bool.self, forKey: .joined)
        hostName = try c.decode(String.self, forKey: .hostName)
        ownerName = (try? c.decodeIfPresent(String.self, forKey: .ownerName)) ?? ""
        guestName = (try? c.decodeIfPresent(String.self, forKey: .guestName)) ?? ""
        created = (try? c.decodeIfPresent(Date.self, forKey: .created)) ?? .distantPast
        pendingClaims = (try? c.decodeIfPresent(EachDecoded<PendingClaim>.self, forKey: .pendingClaims))?.elements ?? []
        trial = (try? c.decodeIfPresent(Bool.self, forKey: .trial)) ?? false
    }
}

/// An accepted invite waiting for its claim at the owner's connector.
struct PendingClaim: Codable, Equatable {
    var invite: InviteLink
    /// When this claim first found its computer out of reach, with a network, where a starter
    /// copy would open (`GuestManager.openStarter`): its wait counts from here (`claimWaited`).
    var outOfReach: Date?
    /// This invite's key registered the node, so the owner's network took the link: only
    /// then may its starter copy open (`Mailbox.openStarter`).
    var registeredNode: Bool?
    /// The name typed for a group invite, which its claim sends.
    var name: String?
    /// The connector refused `name` as taken: the claim waits for another, after a relaunch
    /// too (`GuestManager.rename`).
    var nameTaken: Bool?
}

/// The guest memberships, saved as JSON in Application Support, protected until the first
/// unlock after a restart like the node state beside them (pending claims hold invite
/// keys until they are spent).
@MainActor
final class MembershipStore: ObservableObject {
    @Published private(set) var memberships: [Membership] = []
    /// The file is there but couldn't be read or decoded. Nothing is saved over it, and
    /// nothing may clean up after the empty list, until a reload reads it.
    private(set) var loadFailed = false
    /// Memberships another build saved that this one can't read (see `SavedJSON.List`).
    private var unread: [Any] = []
    /// Every saved membership was read, so cleaning up after the list deletes only what
    /// it means to.
    var readInFull: Bool { !loadFailed && unread.isEmpty }
    private let fileURL: URL
    private var reloadOnUnlock: AnyCancellable?

    init(directory: URL? = nil) {
        let base = directory ?? SavedJSON.directory
        try? FileManager.default.createDirectory(at: base, withIntermediateDirectories: true)
        fileURL = base.appendingPathComponent("memberships.json")
        load()
        reloadOnUnlock = SavedJSON.whenUnlocked { [weak self] in self?.reloadIfFailed() }
    }

    /// Reads the file again if it couldn't be read before.
    func reloadIfFailed() {
        if loadFailed { load() }
    }

    private func load() {
        do {
            let list = try SavedJSON.read([Membership].self, from: fileURL) ?? .init()
            memberships = list.elements
            unread = list.unread
            loadFailed = false
            if !unread.isEmpty { SavedJSON.log.error("memberships: kept \(self.unread.count) this version can't read") }
        } catch {
            loadFailed = true
            SavedJSON.log.error("memberships: couldn't read: \(String(describing: error), privacy: .public)")
        }
    }

    subscript(id: String) -> Membership? { memberships.first { $0.id == id } }

    func upsert(_ membership: Membership) {
        if let index = memberships.firstIndex(where: { $0.id == membership.id }) {
            memberships[index] = membership
        } else {
            memberships.append(membership)
        }
        save()
    }

    func update(_ id: String, _ change: (inout Membership) -> Void) {
        guard let index = memberships.firstIndex(where: { $0.id == id }) else { return }
        change(&memberships[index])
        save()
    }

    func delete(_ id: String) {
        memberships.removeAll { $0.id == id }
        save()
    }

    private func save() {
        guard !loadFailed else { return }
        do {
            try SavedJSON.encode(memberships, keeping: unread)
                .write(to: fileURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            return SavedJSON.log.error("memberships: couldn't save: \(String(describing: error), privacy: .public)")
        }
    }
}

/// Ovenlight's saved lists. A missing file is an empty list; a file that is there but can't
/// be read (before the first unlock after a restart, say) or decoded throws, and must never
/// be taken for an empty one: the next save would write that over it.
enum SavedJSON {
    /// Where Ovenlight keeps its files: `Ovenlight` in Application Support.
    static let directory = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Ovenlight", isDirectory: true)

    static let log = Logger(subsystem: "com.snowyghost.ovenlight", category: "storage")

    /// Keeps everything Ovenlight stores out of backups, so a restored iPhone starts clean as an
    /// Android phone does: node keys, memberships, apps, copies and the mailbox in Application
    /// Support, each app's web data store in Library/WebKit, and what URLSession and WebKit keep in
    /// Library/Cookies and Library/HTTPStorages. Each folder is made first and excluded whole, which
    /// covers whatever is written in it later. At launch, before anything writes there.
    static func keepOutOfBackups() {
        let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0]
        for name in ["Application Support", "WebKit", "Cookies", "HTTPStorages"] {
            var folder = library.appendingPathComponent(name, isDirectory: true)
            try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            folder.excludeFromBackup()
        }
    }

    #if DEBUG
    /// Simulator testing: adds `text` to the end of Documents/`file`, for an e2e script to read.
    static func appendToDocuments(_ text: String, file: String) {
        let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent(file)
        guard let handle = try? FileHandle(forWritingTo: url) else {
            try? Data(text.utf8).write(to: url)
            return
        }
        handle.seekToEndOfFile()
        handle.write(Data(text.utf8))
        try? handle.close()
    }
    #endif

    /// A saved list as read.
    struct List<Element> {
        var elements: [Element] = []
        /// Entries this version can't read (another build wrote them), as they were. A save
        /// writes them back, and while there are any, nothing that deletes what the list
        /// doesn't name may run: it would delete what they name.
        var unread: [Any] = []
    }

    static func read<Element: Decodable>(_: [Element].Type, from url: URL) throws -> List<Element>? {
        guard let data = try read(url) else { return nil }
        let decoded = try JSONDecoder().decode(EachDecoded<Element>.self, from: data)
        guard !decoded.skipped.isEmpty else { return List(elements: decoded.elements) }
        // A file JSONSerialization can't read (1e999) keeps no unread entries, and one it can't write
        // back (-1e999, read as infinity) goes: either would leave the list unread at every launch or
        // end the app at the next save.
        let raw = (try? JSONSerialization.jsonObject(with: data)) as? [Any] ?? []
        let unread = decoded.skipped.filter(raw.indices.contains).map { raw[$0] }.filter { JSONSerialization.isValidJSONObject([$0]) }
        return List(elements: decoded.elements, unread: unread)
    }

    /// `elements`, then the `unread` entries as they were read.
    static func encode<Element: Encodable>(_ elements: [Element], keeping unread: [Any]) throws -> Data {
        let data = try JSONEncoder().encode(elements)
        guard !unread.isEmpty else { return data }
        return try JSONSerialization.data(withJSONObject: (JSONSerialization.jsonObject(with: data) as? [Any] ?? []) + unread)
    }

    static func read(_ url: URL) throws -> Data? {
        do {
            return try Data(contentsOf: url)
        } catch CocoaError.fileReadNoSuchFile {
            return nil
        }
    }

    /// Calls `reload` each time protected files become readable.
    static func whenUnlocked(_ reload: @escaping @MainActor () -> Void) -> AnyCancellable {
        NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)
            .receive(on: RunLoop.main)
            .sink { _ in MainActor.assumeIsolated { reload() } }
    }
}

/// A JSON array decoded one element at a time: an entry this version can't read is
/// skipped rather than costing the rest. Anything but an array still fails.
struct EachDecoded<Element: Decodable>: Decodable {
    var elements: [Element] = []
    /// The positions of the entries skipped.
    var skipped: [Int] = []

    init(from decoder: Decoder) throws {
        var container = try decoder.unkeyedContainer()
        while !container.isAtEnd {
            let index = container.currentIndex
            if let element = try? container.decode(Element.self) {
                elements.append(element)
            } else {
                _ = try container.decode(Skipped.self)
                skipped.append(index)
            }
        }
    }

    /// Decodes from any value, to step past one.
    private struct Skipped: Decodable {
        init(from decoder: Decoder) throws {}
    }
}

extension URL {
    /// Keeps this file, or this directory and everything in it, out of backups.
    mutating func excludeFromBackup() {
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? setResourceValues(values)
    }
}

/// What to clean up when access ends. Pure, so the rules are tested apart from WebKit.
enum GuestCleanup {
    /// Memberships with no app left and no invite waiting: their node leaves.
    static func orphans(_ memberships: [Membership], apps: [WebApp]) -> [String] {
        memberships.filter { m in
            m.pendingClaims.isEmpty && !apps.contains { $0.membershipID == m.id }
        }.map(\.id)
    }

    /// The apps to take away after a membership's probe: those whose connector answered
    /// "not invited". Hosts still being claimed are left alone; before the claim every
    /// guest is "not invited".
    static func revokedApps(in membership: Membership, apps: [WebApp], notInvited: Set<String>) -> [WebApp] {
        let claiming = Set(membership.pendingClaims.map { Discovery.normalizedHost($0.invite.host) })
        return apps.filter {
            $0.membershipID == membership.id
                && notInvited.contains(Discovery.normalizedHost($0.host))
                && !claiming.contains(Discovery.normalizedHost($0.host))
        }
    }
}
