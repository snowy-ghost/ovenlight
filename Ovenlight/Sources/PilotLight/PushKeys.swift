import CryptoKit
import Foundation
import Security

/// This iPhone's keys for Pilot Light's notifications: one for each app, so a connector,
/// which gets only its own app's public key, can seal only messages that open as that app.
/// One key for every app would let anyone who shares an app with this iPhone send a
/// message that opens as another app and takes a tap wherever they chose. The extension
/// shows a message only as the app whose key opened it, and an Offline Alert only when that
/// app is the owner's own.
///
/// The keys live in the Keychain, in a group the notification extension shares, readable
/// after the first unlock and on this device only: no backup brings them to another
/// iPhone, which makes and registers its own. Each is kept under a hash of its app's host
/// (`account`), since Keychain items outlive Ovenlight, so those it leaves name no app.
enum PushKeys {
    static let service = "com.snowyghost.ovenlight.push"
    /// The label of an owner's app's key: its connector's Offline Alert opens with it.
    static let ownerLabel = "owner"
    /// The comment on the key of an app whose notifications this iPhone turned off
    /// (`PushRegistration.off`): the extension shows what its connector still sends quietly.
    static let mutedComment = "off"
    /// The key of this iPhone's own, which only the test after a purchase is sealed to. No
    /// app's host has a single label.
    static let selfHost = "self"

    /// One app's key, as the extension reads them, under its host's `account`.
    struct AppKey {
        var account: String
        var owner: Bool
        var key: Curve25519.KeyAgreement.PrivateKey
        var muted = false
    }

    /// The group the app and its notification extension share: the team's prefix, which
    /// each one's Info.plist carries, then the group's own name.
    static var accessGroup: String? {
        (Bundle.main.object(forInfoDictionaryKey: "AppIdentifierPrefix") as? String).map { $0 + service }
    }

    /// A host as the keys are stored under it and as messages are checked against it.
    static func normalized(_ host: String) -> String {
        var host = host.lowercased().trimmingCharacters(in: .whitespaces)
        while host.hasSuffix(".") { host.removeLast() }
        return host
    }

    /// The Keychain account of a host's key: the SHA-256 of the normalized host, in hex.
    static func account(_ host: String) -> String {
        SHA256.hash(data: Data(normalized(host).utf8)).map { String(format: "%02x", $0) }.joined()
    }

    /// The app's key, which the app makes and keeps on first use (`create`), marked as muted
    /// or not (`muted`, nil to leave it).
    static func key(for host: String, owner: Bool, muted: Bool? = nil, create: Bool) -> Curve25519.KeyAgreement.PrivateKey? {
        let account = Self.account(host)
        if let found = find(account) {
            if found.owner != owner || muted.map({ $0 != found.muted }) == true {
                relabel(account, owner: owner, muted: muted ?? found.muted)
            }
            return found.key
        }
        guard create else { return nil }
        let key = Curve25519.KeyAgreement.PrivateKey()
        var item = query(account)
        item[kSecValueData as String] = key.rawRepresentation
        item[kSecAttrLabel as String] = owner ? ownerLabel : ""
        item[kSecAttrComment as String] = muted == true ? mutedComment : ""
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(item as CFDictionary, nil)
        guard status == errSecSuccess || status == errSecDuplicateItem else { return nil }
        // Whichever key the Keychain holds wins, should two adds race.
        return find(account)?.key
    }

    #if DEBUG
    /// For tests: each read of every key fails, as the Keychain's may for something other
    /// than the lock.
    nonisolated(unsafe) static var readsFail = false
    #endif

    /// Every app's key, for the extension to try, or nil when the Keychain couldn't be read, as
    /// before the first unlock. A read that failed is never taken for no keys: what's kept for
    /// each key would go with it.
    static func all() -> [AppKey]? {
        #if DEBUG
        if readsFail { return nil }
        #endif
        var lookup: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                     kSecMatchLimit as String: kSecMatchLimitAll, kSecReturnAttributes as String: true,
                                     kSecReturnData as String: true]
        if let accessGroup { lookup[kSecAttrAccessGroup as String] = accessGroup }
        var items: CFTypeRef?
        let status = SecItemCopyMatching(lookup as CFDictionary, &items)
        guard status == errSecSuccess else { return status == errSecItemNotFound ? [] : nil }
        return (items as? [[String: Any]])?.compactMap(appKey)
    }

    /// Whether a key is saved for `host`, whether or not it opens.
    static func saved(host: String) -> Bool {
        var lookup = query(account(host))
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne
        lookup[kSecReturnAttributes as String] = true
        return SecItemCopyMatching(lookup as CFDictionary, nil) == errSecSuccess
    }

    /// One app's key, by its account, read alone.
    private static func find(_ account: String) -> AppKey? {
        var lookup = query(account)
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne
        lookup[kSecReturnAttributes as String] = true
        lookup[kSecReturnData as String] = true
        var item: CFTypeRef?
        guard SecItemCopyMatching(lookup as CFDictionary, &item) == errSecSuccess, let found = item as? [String: Any] else { return nil }
        return appKey(found)
    }

    private static func appKey(_ item: [String: Any]) -> AppKey? {
        guard let account = item[kSecAttrAccount as String] as? String, let data = item[kSecValueData as String] as? Data,
              let key = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: data) else { return nil }
        return AppKey(account: account, owner: item[kSecAttrLabel as String] as? String == ownerLabel, key: key,
                      muted: item[kSecAttrComment as String] as? String == mutedComment)
    }

    /// The public key as connectors take it: its raw 32 bytes in base64.
    static func publicKey(of key: Curve25519.KeyAgreement.PrivateKey) -> String {
        key.publicKey.rawRepresentation.base64EncodedString()
    }

    /// The host's key made anew in one step, as a fresh invite to its app makes it, so the
    /// host is never left without one. Nil when the Keychain didn't take it.
    static func replace(host: String, owner: Bool, muted: Bool) -> Curve25519.KeyAgreement.PrivateKey? {
        #if DEBUG
        if replacing?(normalized(host)) == false { return nil }
        #endif
        let key = Curve25519.KeyAgreement.PrivateKey()
        let status = SecItemUpdate(query(account(host)) as CFDictionary, [kSecValueData as String: key.rawRepresentation,
                                                                         kSecAttrLabel as String: owner ? ownerLabel : "",
                                                                         kSecAttrComment as String: muted ? mutedComment : ""] as CFDictionary)
        return status == errSecSuccess ? key : nil
    }

    #if DEBUG
    /// For tests: runs as a host's key is about to be made anew (`replace`), which fails when
    /// it returns false.
    nonisolated(unsafe) static var replacing: ((String) -> Bool)?
    #endif

    /// An app removed from Ovenlight: what its connector still sends no longer opens.
    static func delete(host: String) { delete(account: account(host)) }

    /// A key by its account, as the launch's sweep finds one whose app is gone.
    static func delete(account: String) { SecItemDelete(query(account) as CFDictionary) }

    /// The item that holds this iPhone's binding at the relay (`PushRegistration.Binding`): in
    /// the app's own group, since only the app uses it (the extension holds only the keys'),
    /// readable after the first unlock, as a background push needs it, and on this device
    /// only, so no backup brings its secret to another iPhone.
    private static let bindingService = service + ".binding"
    static var bindingItem: [String: Any] {
        let appGroup = (Bundle.main.object(forInfoDictionaryKey: "AppIdentifierPrefix") as? String).map { $0 + "com.snowyghost.ovenlight" }
        return query("binding", service: bindingService, group: appGroup)
    }

    /// What the Keychain holds of the binding: the item, none, or nothing it could read now.
    enum Stored: Equatable {
        case item(Data)
        case missing
        case unreadable
    }

    static func binding() -> Stored {
        #if DEBUG
        if bindingUnreadable { return .unreadable }
        #endif
        var lookup = bindingItem
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne
        lookup[kSecReturnData as String] = true
        var item: CFTypeRef?
        switch SecItemCopyMatching(lookup as CFDictionary, &item) {
        case errSecSuccess: return (item as? Data).map(Stored.item) ?? .unreadable
        case errSecItemNotFound: return .missing
        default: return .unreadable
        }
    }

    #if DEBUG
    /// Tests: the binding's read fails, as at a background launch the Keychain turns away.
    nonisolated(unsafe) static var bindingUnreadable = false
    #endif

    /// Nil deletes it. Whether the Keychain took it.
    @discardableResult
    static func setBinding(_ data: Data?) -> Bool {
        let item = bindingItem
        guard let data else {
            let deleted = SecItemDelete(item as CFDictionary)
            return deleted == errSecSuccess || deleted == errSecItemNotFound
        }
        let updated = SecItemUpdate(item as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        guard updated == errSecItemNotFound else { return updated == errSecSuccess }
        var added = item
        added[kSecValueData as String] = data
        added[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(added as CFDictionary, nil) == errSecSuccess
    }

    #if DEBUG
    /// Tests start without keys.
    static func deleteAll() {
        var all: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service]
        if let accessGroup { all[kSecAttrAccessGroup as String] = accessGroup }
        SecItemDelete(all as CFDictionary)
    }
    #endif

    private static func relabel(_ account: String, owner: Bool, muted: Bool) {
        SecItemUpdate(query(account) as CFDictionary, [kSecAttrLabel as String: owner ? ownerLabel : "",
                                                       kSecAttrComment as String: muted ? mutedComment : ""] as CFDictionary)
    }

    private static func query(_ account: String, service: String = service, group: String? = accessGroup) -> [String: Any] {
        var query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                    kSecAttrAccount as String: account]
        if let group { query[kSecAttrAccessGroup as String] = group }
        return query
    }
}
