import Foundation
import Security

/// The certificates a copy server answers with: one for each copy it opens, made on this
/// iPhone with a key of its own. Only Ovenlight's own web views accept one, for that host,
/// while it shows the copy (see `KeepWarmTrust`).
enum CopyCertificate {
    static let issuer = "Ovenlight Keep Warm"
    /// What a copy's key and certificate are labelled in the Keychain, and all the sweep deletes.
    static let label = issuer

    enum Failure: Error {
        case keychain(OSStatus)
        case key
        case signature
        case identity
    }

    /// Held while the Keychain holds a key and certificate, so one open doesn't sweep another's.
    private static let keychain = NSLock()

    /// Deletes the key and certificate an open ended before it could delete them left, which
    /// name the host, and those earlier builds left: labelled by a UUID, or by the issuer and
    /// host with a tagged key. Run at launch, so the first launch of this build takes the older
    /// ones once, and finds none after.
    static func sweepLeftovers() {
        keychain.withLock {
            deleteAll()
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrApplicationTag: Data("com.snowyghost.ovenlight.keep-warm".utf8)] as CFDictionary)
            for kind in [kSecClassKey, kSecClassCertificate] {
                var found: CFTypeRef?
                guard SecItemCopyMatching([kSecClass: kind, kSecMatchLimit: kSecMatchLimitAll, kSecReturnAttributes: true] as CFDictionary, &found) == errSecSuccess else { continue }
                for case let name? in (found as? [[CFString: Any]] ?? []).map({ $0[kSecAttrLabel] as? String })
                where UUID(uuidString: name) != nil || name.hasPrefix(issuer + " ") {
                    SecItemDelete([kSecClass: kind, kSecAttrLabel: name] as CFDictionary)
                }
            }
        }
    }

    /// Deletes the copy's key and certificate, by `label`. Run before each identity is made too. With `keychain` held.
    private static func deleteAll() {
        for kind in [kSecClassKey, kSecClassCertificate] { SecItemDelete([kSecClass: kind, kSecAttrLabel: label] as CFDictionary) }
    }

    /// A new certificate for `host`, with a new key, and the identity to serve it with. The
    /// Keychain holds the two only until the identity is read: an item there outlives
    /// Ovenlight, and the certificate names the host.
    static func identity(for host: String, now: Date = .now) throws -> (identity: SecIdentity, certificate: Data) {
        let attributes: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits: 256]
        guard let key = SecKeyCreateRandomKey(attributes as CFDictionary, nil), let publicKey = SecKeyCopyPublicKey(key),
              let point = SecKeyCopyExternalRepresentation(publicKey, nil) as Data? else { throw Failure.key }
        var serial = Data(count: 16)
        _ = serial.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        let der = try certificate(for: host, publicKey: point, serial: serial, now: now) { tbs in
            guard let signature = SecKeyCreateSignature(key, .ecdsaSignatureMessageX962SHA256, tbs as CFData, nil) as Data? else {
                throw Failure.signature
            }
            return signature
        }
        guard let certificate = SecCertificateCreateWithData(nil, der as CFData) else { throw Failure.identity }
        let items: [[CFString: Any]] = [[kSecClass: kSecClassKey, kSecAttrLabel: label], [kSecClass: kSecClassCertificate, kSecAttrLabel: label]]
        return try keychain.withLock {
            deleteAll()
            defer { items.forEach { SecItemDelete($0 as CFDictionary) } }
            for (item, value) in zip(items, [key, certificate] as [Any]) {
                let added = SecItemAdd(item.merging([kSecValueRef: value, kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]) { $1 } as CFDictionary, nil)
                guard added == errSecSuccess else { throw Failure.keychain(added) }
            }
            var found: CFTypeRef?
            let status = SecItemCopyMatching([kSecClass: kSecClassIdentity, kSecAttrLabel: label, kSecReturnRef: true] as CFDictionary, &found)
            guard status == errSecSuccess, let found, CFGetTypeID(found) == SecIdentityGetTypeID() else { throw Failure.keychain(status) }
            return (found as! SecIdentity, der)
        }
    }

    /// A self-signed X.509 v3 certificate for `host`, valid from a day before `now` for a
    /// year: P-256, ECDSA with SHA-256, the host as its one DNS name, for TLS servers only.
    /// `sign` signs the to-be-signed part with the key `publicKey` (X9.63) belongs to.
    static func certificate(for host: String, publicKey: Data, serial: Data, now: Date, sign: (Data) throws -> Data) throws -> Data {
        let ecdsaWithSHA256 = DER.sequence(DER.oid([1, 2, 840, 10045, 4, 3, 2]))
        func name(_ commonName: String) -> Data {
            DER.sequence(DER.set(DER.sequence(DER.oid([2, 5, 4, 3]), DER.utf8String(commonName))))
        }
        func extensionField(_ oid: [UInt], critical: Bool, _ value: Data) -> Data {
            DER.sequence(DER.oid(oid), critical ? DER.boolean(true) : Data(), DER.octetString(value))
        }
        let tbs = DER.sequence(
            DER.explicit(0, DER.integer(Data([2]))), // v3
            DER.integer(serial),
            ecdsaWithSHA256,
            name(issuer),
            DER.sequence(DER.utcTime(now.addingTimeInterval(-86_400)), DER.utcTime(now.addingTimeInterval(365 * 86_400))),
            name(host),
            DER.sequence(DER.sequence(DER.oid([1, 2, 840, 10045, 2, 1]), DER.oid([1, 2, 840, 10045, 3, 1, 7])), DER.bitString(publicKey)),
            DER.explicit(3, DER.sequence(
                extensionField([2, 5, 29, 17], critical: false, DER.sequence(DER.tlv(0x82, Data(host.utf8)))), // subjectAltName dNSName
                extensionField([2, 5, 29, 37], critical: false, DER.sequence(DER.oid([1, 3, 6, 1, 5, 5, 7, 3, 1]))), // serverAuth
                extensionField([2, 5, 29, 15], critical: true, DER.bitString(Data([0x80]), unusedBits: 7)), // digitalSignature
                extensionField([2, 5, 29, 19], critical: true, DER.sequence()) // not a CA
            ))
        )
        return DER.sequence(tbs, ecdsaWithSHA256, DER.bitString(try sign(tbs)))
    }
}

/// Just enough DER to write a certificate.
enum DER {
    static func tlv(_ tag: UInt8, _ content: Data) -> Data {
        var data = Data([tag])
        if content.count < 0x80 {
            data.append(UInt8(content.count))
        } else {
            var length = content.count
            var bytes: [UInt8] = []
            while length > 0 {
                bytes.insert(UInt8(length & 0xFF), at: 0)
                length >>= 8
            }
            data.append(0x80 | UInt8(bytes.count))
            data.append(contentsOf: bytes)
        }
        return data + content
    }

    static func sequence(_ parts: Data...) -> Data { tlv(0x30, parts.reduce(Data(), +)) }
    static func set(_ parts: Data...) -> Data { tlv(0x31, parts.reduce(Data(), +)) }
    static func explicit(_ number: UInt8, _ content: Data) -> Data { tlv(0xA0 | number, content) }
    static func octetString(_ content: Data) -> Data { tlv(0x04, content) }
    static func utf8String(_ text: String) -> Data { tlv(0x0C, Data(text.utf8)) }
    static func boolean(_ value: Bool) -> Data { tlv(0x01, Data([value ? 0xFF : 0])) }
    static func bitString(_ content: Data, unusedBits: UInt8 = 0) -> Data { tlv(0x03, Data([unusedBits]) + content) }

    /// A non-negative INTEGER from big-endian bytes.
    static func integer(_ bytes: Data) -> Data {
        var bytes = Data(bytes.drop { $0 == 0 })
        if bytes.isEmpty || bytes.first! & 0x80 != 0 { bytes.insert(0, at: 0) }
        return tlv(0x02, bytes)
    }

    static func oid(_ components: [UInt]) -> Data {
        var body = Data([UInt8(components[0] * 40 + components[1])])
        for var component in components.dropFirst(2) {
            var chunk = [UInt8(component & 0x7F)]
            component >>= 7
            while component > 0 {
                chunk.insert(UInt8(component & 0x7F) | 0x80, at: 0)
                component >>= 7
            }
            body.append(contentsOf: chunk)
        }
        return tlv(0x06, body)
    }

    static func utcTime(_ date: Date) -> Data {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "UTC")
        formatter.dateFormat = "yyMMddHHmmss'Z'"
        return tlv(0x17, Data(formatter.string(from: date).utf8))
    }
}
