import CryptoKit
import Foundation
import Security

enum ProfileKey {
    static func load() throws -> P256.Signing.PrivateKey {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "app.submarine.identity",
            kSecAttrAccount as String: "p256"
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query.merging([kSecReturnData as String: true]) { _, b in b } as CFDictionary, &result)
        if status == errSecSuccess, let bytes = result as? Data {
            return try P256.Signing.PrivateKey(rawRepresentation: bytes)
        }
        guard status == errSecItemNotFound else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        let key = P256.Signing.PrivateKey()
        var item = query
        item[kSecValueData as String] = key.rawRepresentation
        item[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        let added = SecItemAdd(item as CFDictionary, nil)
        guard added == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(added)) }
        return key
    }
}

struct Invitation: Codable, Identifiable {
    var version = 1
    let fingerprint: String
    let name: String
    let hosts: [String]
    var port = 47473
    var diskUrl = ""
    let signingKey: String
    var encryptionKey = ""
    var signature = ""
    var id: String { fingerprint }

    static func digest(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    // kotlinx.serialization signs compact JSON in Kotlin declaration order.
    func wire(signature value: String) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        func json<T: Encodable>(_ value: T) throws -> String {
            String(decoding: try encoder.encode(value), as: UTF8.self)
        }
        let fields = try [
            "\"version\":\(version)", "\"fingerprint\":\(json(fingerprint))",
            "\"name\":\(json(name))", "\"hosts\":\(json(hosts))", "\"port\":\(port)",
            "\"diskUrl\":\(json(diskUrl))", "\"signingKey\":\(json(signingKey))",
            "\"encryptionKey\":\(json(encryptionKey))", "\"signature\":\(json(value))"
        ]
        return Data(("{" + fields.joined(separator: ",") + "}").utf8)
    }

    static let prefix = "submarine://invite/"

    static func create(name: String, hosts: [String], key: P256.Signing.PrivateKey) throws -> String {
        let der = key.publicKey.derRepresentation
        let invite = Invitation(fingerprint: digest(der), name: name, hosts: hosts, signingKey: der.base64EncodedString())
        let signature = try key.signature(for: invite.wire(signature: "")).derRepresentation
        let encoded = try invite.wire(signature: signature.base64EncodedString()).base64EncodedString()
        return prefix + encoded.replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    static func parse(_ raw: String, own: String) throws -> Self {
        guard raw.hasPrefix(prefix), raw.utf8.count < 10000 else { throw ImportError.invalid }
        var base64 = raw.dropFirst(prefix.count).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        base64 += String(repeating: "=", count: (4 - base64.count % 4) % 4)
        guard let data = Data(base64Encoded: base64) else { throw ImportError.invalid }
        let invite = try JSONDecoder().decode(Self.self, from: data)
        guard invite.version == 1 else { throw ImportError.transport }
        guard (1...32).contains(invite.name.utf16.count), invite.hosts.count <= 16,
              (1...65535).contains(invite.port), invite.diskUrl.isEmpty, invite.encryptionKey.isEmpty,
              let der = Data(base64Encoded: invite.signingKey), digest(der) == invite.id,
              let sig = Data(base64Encoded: invite.signature) else { throw ImportError.invalid }
        let key = try P256.Signing.PublicKey(derRepresentation: der)
        guard try key.isValidSignature(P256.Signing.ECDSASignature(derRepresentation: sig), for: invite.wire(signature: "")) else { throw ImportError.invalid }
        guard invite.id != own else { throw ImportError.own }
        return invite
    }
}

enum ImportError: LocalizedError {
    case invalid, own, transport
    var errorDescription: String? {
        switch self {
        case .invalid: "Некорректное приглашение или подпись."
        case .own: "Это приглашение вашего профиля."
        case .transport: "Эта версия поддерживает прямые приглашения."
        }
    }
}
