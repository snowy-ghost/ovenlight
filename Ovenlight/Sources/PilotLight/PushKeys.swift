import CryptoKit
import Foundation
import Security

/// This iPhone's keys for Pilot Light's notifications: one for each app, so a connector,
/// which gets only its own app's public key, can seal only messages that open as that app.
/// One key for every app would let anyone who shares an app with this iPhone send a
/// message that opens as another app and takes a tap wherever they chose. The extension
/// shows a message only as the app whose key opened it, and a sleep alert only when that
/// app is the owner's own.
///
/// The keys live in the Keychain, in a group the notification extension shares, readable
/// after the first unlock and on this device only: no backup brings them to another
/// iPhone, which makes and registers its own.
enum PushKeys {
    static let service = "com.snowyghost.ovenlight.push"
    /// The label of an owner's app's key: its connector's sleep alert opens with it.
    static let ownerLabel = "owner"
    /// The key of this iPhone's own, which only the test after a purchase is sealed to. No
    /// app's host has a single label.
    static let selfHost = "self"

    /// One app's key, as the extension reads them.
    struct AppKey {
        var host: String
        var owner: Bool
        var key: Curve25519.KeyAgreement.PrivateKey
    }

    /// The group the app and its notification extension share: the team's prefix, which
    /// each one's Info.plist carries, then the group's own name.
    static var accessGroup: String? {
        (Bundle.main.object(forInfoDictionaryKey: "AppIdentifierPrefix") as? String).map { $0 + service }
    }

    /// A host as the keys are stored under it and as messages are checked against it.
    static func normalized(_ host: String) -> String {
        var host = host.lowercased()
        while host.hasSuffix(".") { host.removeLast() }
        return host
    }

    /// The app's key, which the app makes and keeps on first use (`create`).
    static func key(for host: String, owner: Bool, create: Bool) -> Curve25519.KeyAgreement.PrivateKey? {
        let host = normalized(host)
        if let found = all().first(where: { $0.host == host }) {
            if found.owner != owner { relabel(host, owner: owner) }
            return found.key
        }
        guard create else { return nil }
        let key = Curve25519.KeyAgreement.PrivateKey()
        var item = query(host)
        item[kSecValueData as String] = key.rawRepresentation
        item[kSecAttrLabel as String] = owner ? ownerLabel : ""
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(item as CFDictionary, nil)
        guard status == errSecSuccess || status == errSecDuplicateItem else { return nil }
        // Whichever key the Keychain holds wins, should two adds race.
        return all().first(where: { $0.host == host })?.key
    }

    /// Every app's key, for the extension to try.
    static func all() -> [AppKey] {
        var lookup: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                     kSecMatchLimit as String: kSecMatchLimitAll, kSecReturnAttributes as String: true,
                                     kSecReturnData as String: true]
        if let accessGroup { lookup[kSecAttrAccessGroup as String] = accessGroup }
        var items: CFTypeRef?
        guard SecItemCopyMatching(lookup as CFDictionary, &items) == errSecSuccess, let found = items as? [[String: Any]] else { return [] }
        return found.compactMap { item in
            guard let host = item[kSecAttrAccount as String] as? String, let data = item[kSecValueData as String] as? Data,
                  let key = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: data) else { return nil }
            return AppKey(host: host, owner: item[kSecAttrLabel as String] as? String == ownerLabel, key: key)
        }
    }

    /// The public key as connectors take it: its raw 32 bytes in base64.
    static func publicKey(of key: Curve25519.KeyAgreement.PrivateKey) -> String {
        key.publicKey.rawRepresentation.base64EncodedString()
    }

    /// An app removed from Ovenlight: what its connector still sends no longer opens.
    static func delete(host: String) { SecItemDelete(query(normalized(host)) as CFDictionary) }

    #if DEBUG
    /// Tests start without keys.
    static func deleteAll() {
        var all: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service]
        if let accessGroup { all[kSecAttrAccessGroup as String] = accessGroup }
        SecItemDelete(all as CFDictionary)
    }
    #endif

    private static func relabel(_ host: String, owner: Bool) {
        SecItemUpdate(query(host) as CFDictionary, [kSecAttrLabel as String: owner ? ownerLabel : ""] as CFDictionary)
    }

    private static func query(_ host: String) -> [String: Any] {
        var query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                    kSecAttrAccount as String: host]
        if let accessGroup { query[kSecAttrAccessGroup as String] = accessGroup }
        return query
    }
}
