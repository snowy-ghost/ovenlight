import CryptoKit
import Foundation
import UserNotifications

/// A Pilot Light notification once opened: what a connector sealed for this iPhone
/// (connector/internal/push). An app's message, or the sleep alert, which the relay sends
/// when a computer stops checking in.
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
    // The sleep alert.
    var computer: String?
    var apps: [String]?

    private enum CodingKeys: String, CodingKey { case v, kind, id, at, host, app, title, body, path, computer, apps }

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
    }
}

enum PushSeal {
    /// Must match the connector's: it binds a sealed message to this use.
    static let info = Data("ovenlight push v1".utf8)
    static let suite = HPKE.Ciphersuite.Curve25519_SHA256_ChachaPoly
    /// The X25519 encapsulated key that leads every sealed message.
    static let encapsulatedKeySize = 32

    static func open(_ sealed: String, with key: Curve25519.KeyAgreement.PrivateKey) throws -> PushMessage {
        guard let raw = Data(base64Encoded: sealed), raw.count > encapsulatedKeySize else { throw CryptoKitError.incorrectParameterSize }
        var recipient = try HPKE.Recipient(privateKey: key, ciphersuite: suite, info: info,
                                           encapsulatedKey: raw.prefix(encapsulatedKeySize))
        return try JSONDecoder().decode(PushMessage.self, from: recipient.open(raw.dropFirst(encapsulatedKeySize)))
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
    /// Where a tap opens: the app's host and a path on it.
    var host: String?
    var path: String?
    var quiet: Bool

    /// How old a message may be and still interrupt: a day for an app's, which waits at
    /// Apple while the iPhone is off, and 30 minutes for the sleep alert, which is sealed
    /// at the computer's last check-in and sent about ten minutes after.
    static let appNews: TimeInterval = 24 * 3600
    static let alertNews: TimeInterval = 30 * 60

    /// Nil for a message this version doesn't know how to show: Apple's generic text
    /// stays.
    static func of(_ message: PushMessage, now: Date, seenBefore: Bool) -> PushPresentation? {
        guard message.v == 1 else { return nil }
        let age = now.timeIntervalSince(message.at)
        switch message.kind {
        case "app":
            guard let host = message.host, let title = message.title, !title.isEmpty else { return nil }
            return PushPresentation(title: title, subtitle: message.app ?? "", body: message.body ?? "", thread: host,
                                    host: host, path: message.path, quiet: seenBefore || age > appNews)
        case "down":
            let computer = message.computer.flatMap { $0.isEmpty ? nil : $0 } ?? "Your computer"
            return PushPresentation(title: PushCopy.unreachableTitle(computer),
                                    subtitle: "", body: PushCopy.unreachableBody(apps: message.apps ?? []),
                                    thread: "computers", host: nil, path: nil, quiet: seenBefore || age > alertNews)
        default:
            return nil
        }
    }
}

/// The IDs of messages shown in the last day, in the notification extension's own
/// defaults, so each shows once.
struct PushSeen {
    var defaults: UserDefaults
    static let key = "pilotLight.seen"

    /// Notes the ID, reporting whether it was shown already.
    func note(_ id: String, now: Date) -> Bool {
        var seen = (defaults.dictionary(forKey: Self.key) as? [String: Double]) ?? [:]
        let since = now.timeIntervalSince1970 - PushPresentation.appNews
        seen = seen.filter { $0.value > since }
        let before = seen[id] != nil
        seen[id] = now.timeIntervalSince1970
        defaults.set(seen, forKey: Self.key)
        return before
    }
}

enum PushRendering {
    /// The notification as it shows: the sealed message opened and laid out, or what Apple
    /// delivered when it can't be (no key yet, before the first unlock, or a message from
    /// a newer connector).
    static func content(for delivered: UNNotificationContent, key: Curve25519.KeyAgreement.PrivateKey?, seen: PushSeen,
                        now: Date) -> UNNotificationContent {
        let content = (delivered.mutableCopy() as? UNMutableNotificationContent) ?? UNMutableNotificationContent()
        guard let sealed = delivered.userInfo["s"] as? String, let key,
              let message = try? PushSeal.open(sealed, with: key),
              let shown = PushPresentation.of(message, now: now, seenBefore: seen.note(message.id, now: now)) else { return content }
        content.title = shown.title
        content.subtitle = shown.subtitle
        content.body = shown.body
        content.threadIdentifier = shown.thread
        var info: [AnyHashable: Any] = [:]
        if let host = shown.host { info["host"] = host }
        if let path = shown.path { info["path"] = path }
        content.userInfo = info
        if shown.quiet {
            content.sound = nil
            content.interruptionLevel = .passive
        }
        return content
    }
}

/// The sleep alert's words. The extension shows them, so they live here rather than with
/// the app's other copy.
enum PushCopy {
    static func unreachableTitle(_ computer: String) -> String { "\(computer) can't be reached" }

    static func unreachableBody(apps: [String]) -> String {
        let named = apps.prefix(3).map { $0 }
        let list: String
        switch apps.count {
        case 0: return "It may be asleep or offline. Your apps on it aren't live until it's back."
        case 1...3: list = named.formatted(.list(type: .and))
        default: list = (named + ["\(apps.count - 3) more"]).formatted(.list(type: .and))
        }
        return "It may be asleep or offline. \(list) \(apps.count == 1 ? "isn't" : "aren't") live until it's back."
    }
}
