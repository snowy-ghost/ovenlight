import CryptoKit
import Foundation
import Security

/// This iPhone's key for Pilot Light's notifications. Its public half goes to the connector
/// of each app, over the tailnet, and its private half opens what those connectors seal
/// (connector/internal/push). It lives in the Keychain, in a group the notification
/// extension shares, readable after the first unlock and on this device only: no backup
/// brings it to another iPhone, which makes and registers its own.
enum PushKeys {
    static let service = "com.snowyghost.ovenlight.push"
    static let account = "device-key"

    /// The group the app and its notification extension share: the team's prefix, which
    /// each one's Info.plist carries, then the group's own name.
    static var accessGroup: String? {
        (Bundle.main.object(forInfoDictionaryKey: "AppIdentifierPrefix") as? String).map { $0 + service }
    }

    /// The key, which the app makes and keeps on first use (`create`). The extension only
    /// reads it.
    static func key(create: Bool) -> Curve25519.KeyAgreement.PrivateKey? {
        if let data = read() { return try? .init(rawRepresentation: data) }
        guard create else { return nil }
        let key = Curve25519.KeyAgreement.PrivateKey()
        var item = query()
        item[kSecValueData as String] = key.rawRepresentation
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(item as CFDictionary, nil)
        guard status == errSecSuccess || status == errSecDuplicateItem else { return nil }
        // Whichever key the Keychain holds wins, should two adds race.
        return read().flatMap { try? .init(rawRepresentation: $0) }
    }

    /// The public key as connectors take it: its raw 32 bytes in base64.
    static func publicKey(of key: Curve25519.KeyAgreement.PrivateKey) -> String {
        key.publicKey.rawRepresentation.base64EncodedString()
    }

    #if DEBUG
    /// Tests start without a key.
    static func delete() { SecItemDelete(query() as CFDictionary) }
    #endif

    private static func read() -> Data? {
        var lookup = query()
        lookup[kSecReturnData as String] = true
        var item: CFTypeRef?
        guard SecItemCopyMatching(lookup as CFDictionary, &item) == errSecSuccess else { return nil }
        return item as? Data
    }

    private static func query() -> [String: Any] {
        var query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                    kSecAttrAccount as String: account]
        if let accessGroup { query[kSecAttrAccessGroup as String] = accessGroup }
        return query
    }
}
