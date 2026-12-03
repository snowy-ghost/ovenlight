import CryptoKit
import Foundation
import os
import UserNotifications

/// A Pilot Light notification once opened: what a connector sealed for this iPhone
/// (connector/internal/push). An app's message, or the Offline Alert, which the relay sends
/// when a computer stops checking in, and its all-clear, which the connector sends once
/// the computer is back.
struct PushMessage: Decodable, Equatable {
    var v: Int
    var kind: String
    var id: String
    /// When it was sealed.
    var at: Date
    // An app's message.
    var host: String?
    var app: String?
    var title: String?
    var body: String?
    var path: String?
    // The Offline Alert: the apps it names, and how many more there are.
    var computer: String?
    var apps: [String]?
    var more: Int?
    /// The computer's own ID, the same in its alert and its all-clear, which replaces it.
    var key: String?
    /// The end of the owner's quiet hours, for an alert held until then.
    var until: Date?

    private enum CodingKeys: String, CodingKey { case v, kind, id, at, host, app, title, body, path, computer, apps, more, key, until }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        v = try c.decode(Int.self, forKey: .v)
        kind = try c.decode(String.self, forKey: .kind)
        id = try c.decode(String.self, forKey: .id)
        at = Date(timeIntervalSince1970: TimeInterval(try c.decode(Int64.self, forKey: .at)))
        host = try c.decodeIfPresent(String.self, forKey: .host)
        app = try c.decodeIfPresent(String.self, forKey: .app)
        title = try c.decodeIfPresent(String.self, forKey: .title)
        body = try c.decodeIfPresent(String.self, forKey: .body)
        path = try c.decodeIfPresent(String.self, forKey: .path)
        computer = try c.decodeIfPresent(String.self, forKey: .computer)
        apps = try c.decodeIfPresent([String].self, forKey: .apps)
        more = try c.decodeIfPresent(Int.self, forKey: .more)
        key = try c.decodeIfPresent(String.self, forKey: .key)
        until = try c.decodeIfPresent(Int64.self, forKey: .until).map { Date(timeIntervalSince1970: TimeInterval($0)) }
    }
}

enum PushSeal {
    /// Must match the connector's: it binds a sealed message to this use.
    static let info = Data("ovenlight push v1".utf8)
    static let suite = HPKE.Ciphersuite.Curve25519_SHA256_ChachaPoly
    /// The X25519 encapsulated key that leads every sealed message.
    static let encapsulatedKeySize = 32

    static func open(_ sealed: String, with key: Curve25519.KeyAgreement.PrivateKey) throws -> PushMessage {
        guard let raw = Data(base64Encoded: sealed) else { throw CryptoKitError.incorrectParameterSize }
        return try JSONDecoder().decode(PushMessage.self, from: open(raw, with: key, info: info).shallowJSON())
    }

    /// What a connector sealed in this suite for `info`: the encapsulated key, then the
    /// ciphertext. The mailbox's manifests are sealed so too.
    static func open(_ sealed: Data, with key: Curve25519.KeyAgreement.PrivateKey, info: Data) throws -> Data {
        guard sealed.count > encapsulatedKeySize else { throw CryptoKitError.incorrectParameterSize }
        var recipient = try HPKE.Recipient(privateKey: key, ciphersuite: suite, info: info, encapsulatedKey: sealed.prefix(encapsulatedKeySize))
        return try recipient.open(sealed.dropFirst(encapsulatedKeySize))
    }
}

/// What an opened message shows. A message this iPhone has shown already, or one too old
/// to be news, comes quietly, with no sound or banner, so a relay that sends one again
/// interrupts nobody.
struct PushPresentation: Equatable {
    var title: String
    var subtitle: String
    var body: String
    /// Groups an app's notifications together.
    var thread: String
    var quiet: Bool

    /// How old a message may be and still interrupt: a day for an app's, which waits at
    /// Apple while the iPhone is off, and 53 minutes for the Offline Alert: its worst case
    /// before the relay sends it, plus 2 minutes for delivery, rounded up (derived in
    /// docs/protocol.md, the Offline Alert).
    static let appNews: TimeInterval = 24 * 3600
    static let alertNews: TimeInterval = 53 * 60

    /// How far ahead of the end of its quiet hours an alert may come and still interrupt, for
    /// a relay's clock a little ahead of the phone's.
    static let quietSlack: TimeInterval = 5 * 60

    /// Nil for a message this version doesn't know how to show: the relay's generic text
    /// stays.
    static func of(_ message: PushMessage, now: Date, seenBefore: Bool) -> PushPresentation? {
        guard message.v == 1 else { return nil }
        let age = now.timeIntervalSince(message.at)
        switch message.kind {
        case "app":
            guard let host = message.host, let title = message.title, !title.isEmpty else { return nil }
            return PushPresentation(title: title, subtitle: message.app ?? "", body: message.body ?? "", thread: host,
                                    quiet: seenBefore || age > appNews)
        case "down":
            // One that comes well before the end of the quiet hours it was held to comes
            // quietly, so a relay that sends it early wakes nobody.
            let news = max(message.at, message.until ?? message.at), early = (message.until ?? now).timeIntervalSince(now) > quietSlack
            return PushPresentation(title: PushCopy.unreachableTitle(computer(message)),
                                    subtitle: "", body: PushCopy.unreachableBody(apps: message.apps ?? [], more: message.more ?? 0),
                                    thread: Self.computers, quiet: seenBefore || early || now.timeIntervalSince(news) > alertNews)
        case "up":
            // Without a key it can't say which alert it clears.
            guard message.key?.isEmpty == false else { return nil }
            return PushPresentation(title: PushCopy.backTitle(computer(message)), subtitle: "", body: PushCopy.backBody,
                                    thread: Self.computers, quiet: true)
        case "test":
            guard let title = message.title, !title.isEmpty else { return nil }
            return PushPresentation(title: title, subtitle: "", body: message.body ?? "", thread: Self.pilotLight,
                                    quiet: seenBefore || age > appNews)
        default:
            return nil
        }
    }

    /// The thread of the Offline Alerts and all-clears.
    static let computers = "computers"
    /// The thread of Pilot Light's own notifications: its test, which Sign Out takes, and the
    /// trial's reminders, which it leaves.
    static let pilotLight = "pilot-light"

    private static func computer(_ message: PushMessage) -> String {
        message.computer.flatMap { $0.isEmpty ? nil : $0 } ?? "Your computer"
    }
}

/// A record in a file kept out of backups, where preferences would carry it into one. A write
/// replaces the file whole, so a reader gets the old one or the new.
struct UnbackedRecord {
    let file: URL
    /// Readable once the phone is first unlocked, as preferences are.
    static let writeOptions: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]

    func read() -> Data? { try? Data(contentsOf: file) }

    /// Nil removes it. One saved but unreadable, as before the first unlock after a restart,
    /// stays: what would replace it comes from a read that found nothing. Out of backups by its
    /// folder, since each atomic write puts a new file in it.
    func write(_ data: Data?) {
        let files = FileManager.default
        guard read() != nil || !files.fileExists(atPath: file.path) else { return }
        guard let data else {
            try? files.removeItem(at: file)
            return
        }
        var folder = file.deletingLastPathComponent()
        try? files.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? folder.setResourceValues(values)
        try? data.write(to: file, options: Self.writeOptions)
    }
}

/// The IDs of messages shown while each could still be news, so each shows once, and the words
/// last shown for each computer. In a file in the notification extension's own container,
/// kept out of backups: preferences go into a backup, and these hold a computer's name and
/// its apps' names.
struct PushSeen {
    var file: URL = Self.standardFile
    static let standardFile = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Ovenlight", isDirectory: true).appendingPathComponent("push-seen.json")
    /// Notifications arriving together can be worked out at once: each reads and writes its
    /// records under this, so none is lost to another's write. Only the extension writes them
    /// (the app's own container is another).
    private static let writing = OSAllocatedUnfairLock()

    /// What was last shown for a computer (`key`): when it was sent, and its words.
    struct Newest: Codable, Equatable {
        var at: Double
        var title: String
        var body: String
    }

    private struct Records: Codable {
        /// Each message ID, with when it stops being news.
        var seen: [String: Double] = [:]
        var newest: [String: Newest] = [:]
    }

    /// The records that can still matter: IDs still news, and words sent within a day.
    private func read(now: Date) -> Records {
        let time = now.timeIntervalSince1970
        var records = UnbackedRecord(file: file).read().flatMap { try? JSONDecoder().decode(Records.self, from: $0) } ?? Records()
        records.seen = records.seen.filter { $0.value > time }
        records.newest = records.newest.filter { $0.value.at > time - PushPresentation.appNews }
        return records
    }

    private func write(_ records: Records) {
        if let data = try? JSONEncoder().encode(records) { UnbackedRecord(file: file).write(data) }
    }

    /// Notes the ID, reporting whether it was shown already. It's kept until the message can't
    /// be news, a day past the latest of now, its time and the end of its quiet hours, so a
    /// replay of one sent ahead still finds it. Two days at most, so no time far ahead keeps
    /// it for good, and never less than it was kept already.
    private static func note(_ id: String, at: Date, until: Date?, now: Date, in records: inout Records) -> Bool {
        let time = now.timeIntervalSince1970, news = PushPresentation.appNews
        let before = records.seen[id] != nil
        let latest = max(time, at.timeIntervalSince1970, (until ?? at).timeIntervalSince1970)
        let new = min(latest + news, time + 2 * news)
        records.seen[id] = max(new, records.seen[id] ?? new)
        return before
    }

    /// What a newer message already shows for `key`, so this one, out of order, shows that
    /// again and nothing of its own. An `allClear` as old as the one shown goes too: a
    /// check-in seals its alert and the all-clear it owes with the same `at`, and the alert is
    /// the news.
    private static func superseder(of key: String, at: Date, allClear: Bool, in records: Records) -> Newest? {
        guard let newest = records.newest[key] else { return nil }
        let sent = at.timeIntervalSince1970
        return newest.at > sent || (allClear && newest.at == sent) ? newest : nil
    }

    enum Decision {
        /// A newer message already shows for the computer: these are its words.
        case newer(key: String, Newest)
        /// What this message shows, nil when this version can't show it.
        case shown(PushPresentation?)
    }

    /// What `message` shows, worked out and recorded under one hold of the lock, so two
    /// messages for one computer arriving together can't both show their own words: the
    /// second to take the lock sees the first's. `key` is the computer's, for its alert and
    /// all-clear.
    func present(_ message: PushMessage, key: String?, now: Date) -> Decision {
        Self.writing.withLock {
            var records = read(now: now)
            if let key, let newer = Self.superseder(of: key, at: message.at, allClear: message.kind == "up", in: records) {
                return .newer(key: key, newer)
            }
            let before = Self.note(message.id, at: message.at, until: message.until, now: now, in: &records)
            let shown = PushPresentation.of(message, now: now, seenBefore: before)
            if let key, let shown { Self.show(key, at: message.at, title: shown.title, body: shown.body, now: now, in: &records) }
            write(records)
            return .shown(shown)
        }
    }

    /// Notes what was shown for `key`: from a clock ahead of the phone's by more than the
    /// slack a relay's may be (`quietSlack`), as sent that far ahead. A few minutes ahead
    /// stays as sent, so an older message that comes late is still older than this one.
    private static func show(_ key: String, at: Date, title: String, body: String, now: Date, in records: inout Records) {
        let sent = min(at.timeIntervalSince1970, now.timeIntervalSince1970 + PushPresentation.quietSlack)
        if let held = records.newest[key], held.at > sent { return }
        records.newest[key] = Newest(at: sent, title: title, body: body)
    }
}

/// What the notification extension hands iOS when its time runs out: what it worked out,
/// once it has, since working that out recorded the message as shown; until then, what
/// arrived, quietly.
struct PushHandoff {
    let arrived: UNNotificationContent
    var computed: UNNotificationContent?

    var onExpiry: UNNotificationContent { computed ?? PushRendering.unopened(arrived) }
}

enum PushRendering {
    /// The message a sealed notification holds, from the app whose key opens it: an app's
    /// message only when it names that app's host, and the Offline Alert only when that app
    /// is the owner's own. A connector holds only its own apps' keys, so it can't pass a
    /// message off as another app's.
    static func open(_ sealed: String, keys: [PushKeys.AppKey]) -> PushMessage? {
        for appKey in keys {
            guard let message = try? PushSeal.open(sealed, with: appKey.key) else { continue }
            switch message.kind {
            case "app": return message.host.map(PushKeys.account) == appKey.account ? message : nil
            case "down", "up": return appKey.owner ? message : nil
            // Only this iPhone seals to its own key.
            case "test": return appKey.account == PushKeys.account(PushKeys.selfHost) ? message : nil
            default: return message
            }
        }
        return nil
    }

    /// Where the app saves the app node each host is pinned to (`NodePins`), which the
    /// extension reads to say on each notification it opens which node it came for.
    static let pinsGroup = "group.com.snowyghost.ovenlight"
    static let pinsFile = (FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: pinsGroup)
        ?? PushSeen.standardFile.deletingLastPathComponent())
        .appendingPathComponent("PilotLight", isDirectory: true).appendingPathComponent("node-pins.json")

    /// The stable ID of the app node `host` is pinned to in `file`. Only the ID is read, so
    /// the extension needs nothing else of the pins.
    static func pinnedNode(of host: String, in file: URL) -> String? {
        guard let data = UnbackedRecord(file: file).read(),
              let pins = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return (pins[PushKeys.normalized(host)] as? [String: Any])?["id"] as? String
    }

    /// Where a tap on a notification opens: the app and page its sealed message names, once
    /// that app's own key opens it. A host or path the relay could add in the clear counts
    /// for nothing, so a relay can't choose what a tap opens.
    static func target(of userInfo: [AnyHashable: Any], keys: [PushKeys.AppKey]) -> (host: String, path: String?)? {
        guard let sealed = userInfo["s"] as? String, let message = open(sealed, keys: keys), message.kind == "app",
              let host = message.host else { return nil }
        return (host, message.path)
    }

    /// Takes out of Notification Center what a computer's alert or all-clear replaces: the
    /// last one shown for the same computer (`key`). APNs replaces it already by the relay's
    /// collapse ID, but a delivery without one, as on the simulator, relies on this. Then
    /// `done`, which shows the new one. The one under the incoming request's `identifier`
    /// stays: on a device that's the collapse ID, which the new one takes the place of.
    static func replace(with content: UNNotificationContent, identifier: String, center: UNUserNotificationCenter, then done: @escaping () -> Void) {
        guard content.threadIdentifier == PushPresentation.computers, let key = content.userInfo["key"] as? String else { return done() }
        center.getDeliveredNotifications { shown in
            let ids = shown.map(\.request).filter {
                $0.identifier != identifier && $0.content.threadIdentifier == PushPresentation.computers
                    && $0.content.userInfo["key"] as? String == key
            }.map(\.identifier)
            if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
            done()
        }
    }

    private static func quieted(_ content: UNMutableNotificationContent) -> UNNotificationContent {
        content.sound = nil
        content.interruptionLevel = .passive
        return content
    }

    /// What Apple delivered, quietly and opening nothing: for a message that can't be opened or
    /// shown, and for the extension out of time.
    static func unopened(_ delivered: UNNotificationContent) -> UNNotificationContent {
        let content = (delivered.mutableCopy() as? UNMutableNotificationContent) ?? UNMutableNotificationContent()
        content.userInfo = [:]
        return quieted(content)
    }

    /// The notification as it shows: the sealed message opened and laid out, or what Apple
    /// delivered when it can't be (no key yet, before the first unlock, or a message from
    /// a newer connector). That one comes quietly and opens nothing: anyone holding this
    /// iPhone's token, a subscriber it once took notifications from among them, could send
    /// it. The sealed form stays with a message that opens, for a tap to open again, and with
    /// an app's message the app node its host was pinned to as its key opened it (`node`), the
    /// only one its tap opens a page from.
    static func content(for delivered: UNNotificationContent, keys: [PushKeys.AppKey], seen: PushSeen,
                        now: Date, node: (String) -> String? = { _ in nil }) -> UNNotificationContent {
        guard let sealed = delivered.userInfo["s"] as? String, let message = open(sealed, keys: keys) else {
            return unopened(delivered)
        }
        let content = (delivered.mutableCopy() as? UNMutableNotificationContent) ?? UNMutableNotificationContent()
        // A computer's alert and its all-clear go under its key, so the second replaces the
        // first: one that comes out of order can't show nothing, so it shows what is newer.
        let key = message.key.flatMap { !$0.isEmpty && (message.kind == "down" || message.kind == "up") ? $0 : nil }
        let shown: PushPresentation
        switch seen.present(message, key: key, now: now) {
        case .newer(let key, let newer):
            content.title = newer.title
            content.subtitle = ""
            content.body = newer.body
            content.threadIdentifier = PushPresentation.computers
            content.userInfo = ["s": sealed, "key": key]
            return quieted(content)
        case .shown(let presentation?): shown = presentation
        case .shown(nil): return unopened(delivered)
        }
        content.title = shown.title
        content.subtitle = shown.subtitle
        content.body = shown.body
        content.threadIdentifier = shown.thread
        content.userInfo = ["s": sealed]
        if let key { content.userInfo["key"] = key }
        if message.kind == "app", let host = message.host, let pinned = node(host) { content.userInfo["n"] = pinned }
        // An app this iPhone muted, whose connector sent before it heard or sends anyway: iOS
        // lets the extension hold back no notification, so it comes with no banner or sound.
        let muted = message.kind == "app" && keys.contains { $0.muted && $0.account == message.host.map(PushKeys.account) }
        if shown.quiet || muted { return quieted(content) }
        // An Offline Alert that sounds is time sensitive, so a Focus lets it through. The level is
        // set either way, since the relay chooses none of it.
        content.interruptionLevel = message.kind == "down" ? .timeSensitive : .active
        return content
    }
}

/// The Offline Alert's and the all-clear's words. The extension shows them, so they live
/// here rather than with the app's other copy.
enum PushCopy {
    static func unreachableTitle(_ computer: String) -> String { "\(computer) can’t be reached" }
    static func backTitle(_ computer: String) -> String { "\(computer) is back" }
    static let backBody = "Your apps on it are live again."

    /// The connector names three apps at most and counts the rest (`more`), taken as 999 at
    /// most: a count near `Int.max` would overflow, and end the extension.
    static func unreachableBody(apps: [String], more: Int) -> String {
        let named = Array(apps.prefix(3))
        let others = min(max(more, 0), 999) + apps.count - named.count
        guard !named.isEmpty else { return "It may be asleep or offline, or its apps may need signing in to Tailscale again. Your apps on it aren’t live until it’s back." }
        let list = (others > 0 ? named + ["\(others) more"] : named).formatted(.list(type: .and))
        return "It may be asleep or offline, or its apps may need signing in to Tailscale again. \(list) \(named.count + others == 1 ? "isn’t" : "aren’t") live until it’s back."
    }
}
