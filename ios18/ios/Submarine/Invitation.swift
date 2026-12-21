import CryptoKit
import Foundation
import Security

enum ProfileKey {
    static func read(_ account: String) throws -> Data? {
        var query = attributes(account)
        query[kSecReturnData as String] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        guard let bytes = result as? Data else { throw ImportError.invalid }
        return bytes
    }

    @discardableResult
    static func insert(_ bytes: Data, account: String, accessible: CFString? = nil) throws -> Bool {
        var item = attributes(account)
        item[kSecValueData as String] = bytes
        item[kSecAttrAccessible as String] = accessible ?? kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        let status = SecItemAdd(item as CFDictionary, nil)
        if status == errSecDuplicateItem { return false }
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        return true
    }

    static func replace(_ bytes: Data, account: String, accessible: CFString? = nil) throws {
        if try insert(bytes, account: account, accessible: accessible) { return }
        var updates: [String: Any] = [kSecValueData as String: bytes]
        if let accessible { updates[kSecAttrAccessible as String] = accessible }
        let status = SecItemUpdate(attributes(account) as CFDictionary, updates as CFDictionary)
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
    }

    static func remove(_ account: String) throws {
        let status = SecItemDelete(attributes(account) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw NSError(domain: NSOSStatusErrorDomain, code: Int(status))
        }
    }

    static func loadOrCreate(_ account: String, make: () throws -> Data) throws -> Data {
        if let value = try read(account) { return value }
        let value = try make()
        if try insert(value, account: account) { return value }
        guard let existing = try read(account) else { throw ImportError.invalid }
        return existing
    }

    static func load() throws -> P256.Signing.PrivateKey {
        try P256.Signing.PrivateKey(rawRepresentation: loadOrCreate("p256") {
            P256.Signing.PrivateKey().rawRepresentation
        })
    }

    private static func attributes(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "app.submarine.identity",
         kSecAttrAccount as String: account]
    }
}

struct Invitation: Codable, Equatable, Identifiable {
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
    var isCloud: Bool { version == 2 || version == 3 }
    var isPostQuantum: Bool { version == 3 }

    var transportTitle: String {
        switch version {
        case 3: "Яндекс Диск · X-Wing v3"
        case 2: "Яндекс Диск v2"
        default: "Прямое v1"
        }
    }

    private enum CodingKeys: String, CaseIterable, CodingKey {
        case version, fingerprint, name, hosts, port, diskUrl, signingKey, encryptionKey, signature
    }

    init(version: Int = 1, fingerprint: String, name: String, hosts: [String],
         diskUrl: String = "", signingKey: String, encryptionKey: String = "") {
        self.version = version
        self.fingerprint = fingerprint
        self.name = name
        self.hosts = hosts
        self.diskUrl = diskUrl
        self.signingKey = signingKey
        self.encryptionKey = encryptionKey
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.decodeIfPresent(Int.self, forKey: .version) ?? 1
        fingerprint = try c.decode(String.self, forKey: .fingerprint)
        name = try c.decode(String.self, forKey: .name)
        hosts = try c.decode([String].self, forKey: .hosts)
        port = try c.decodeIfPresent(Int.self, forKey: .port) ?? 47473
        diskUrl = try c.decodeIfPresent(String.self, forKey: .diskUrl) ?? ""
        signingKey = try c.decodeIfPresent(String.self, forKey: .signingKey) ?? ""
        encryptionKey = try c.decodeIfPresent(String.self, forKey: .encryptionKey) ?? ""
        signature = try c.decodeIfPresent(String.self, forKey: .signature) ?? ""
    }

    static func digest(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    // Kotlin signs its compact JSON in declaration order, with defaults present.
    func wire(signature value: String) -> Data {
        func json(_ text: String) -> String {
            var output = "\""
            for scalar in text.unicodeScalars {
                switch scalar.value {
                case 34: output += "\\\""
                case 92: output += "\\\\"
                case 8: output += "\\b"
                case 9: output += "\\t"
                case 10: output += "\\n"
                case 12: output += "\\f"
                case 13: output += "\\r"
                case 0...31: output += String(format: "\\u%04x", scalar.value)
                default: output.unicodeScalars.append(scalar)
                }
            }
            return output + "\""
        }
        let fields = [
            "\"version\":\(version)", "\"fingerprint\":\(json(fingerprint))",
            "\"name\":\(json(name))", "\"hosts\":[\(hosts.map(json).joined(separator: ","))]",
            "\"port\":\(port)", "\"diskUrl\":\(json(diskUrl))", "\"signingKey\":\(json(signingKey))",
            "\"encryptionKey\":\(json(encryptionKey))", "\"signature\":\(json(value))"
        ]
        return Data(("{" + fields.joined(separator: ",") + "}").utf8)
    }

    static let prefix = "submarine://invite/"
    static let compactPrefix = prefix + "z/"

    static func create(name: String, hosts: [String], key: P256.Signing.PrivateKey,
                       cloud: (diskURL: String, key: TinkPublicKey)? = nil, compact: Bool = false,
                       postQuantum: (diskURL: String, keyset: Data)? = nil) throws -> String {
        guard (1...32).contains(name.utf16.count), hosts.count <= 16 else { throw ImportError.invalid }
        let der = key.publicKey.derRepresentation
        let invite = Invitation(version: postQuantum != nil ? 3 : (cloud == nil ? 1 : 2),
                                fingerprint: digest(der), name: name, hosts: hosts,
                                diskUrl: postQuantum?.diskURL ?? cloud?.diskURL ?? "", signingKey: der.base64EncodedString(),
                                encryptionKey: (postQuantum?.keyset ?? cloud?.key.keyset)?.base64EncodedString() ?? "")
        let signature = try key.signature(for: invite.wire(signature: "")).derRepresentation
        let bytes = invite.wire(signature: signature.base64EncodedString())
        return compact ? Self.compactPrefix + (try bytes.deflated()).base64URL : prefix + bytes.base64URL
    }

    static func parse(_ raw: String, own: String) throws -> Self {
        guard raw.hasPrefix(prefix), raw.utf8.count < 10_000 else { throw ImportError.invalid }
        let compact = raw.hasPrefix(compactPrefix)
        let offset = compact ? compactPrefix.count : prefix.count
        guard let encoded = Data(base64URL: String(raw.dropFirst(offset))) else { throw ImportError.invalid }
        do {
            let data = compact ? try encoded.inflated(limit: 7500) : encoded
            let object = try JSONSerialization.jsonObject(with: data)
            guard let fields = object as? [String: Any] else { throw ImportError.invalid }
            if let version = fields["version"] as? Int, !(1...3).contains(version) { throw ImportError.transport }
            guard Set(fields.keys).isSubset(of: Set(CodingKeys.allCases.map(\.rawValue))) else {
                throw ImportError.invalid
            }
            let invite = try JSONDecoder().decode(Self.self, from: data)
            guard (1...32).contains(invite.name.utf16.count), invite.hosts.count <= 16,
                  (1...65535).contains(invite.port), invite.signingKey.count <= 2048,
                  invite.signature.count <= 3072,
                  let sig = Data(base64Encoded: invite.signature),
                  try invite.verifies(sig, data: invite.wire(signature: "")) else { throw ImportError.invalid }
            if invite.isCloud {
                guard invite.hosts.isEmpty, validDiskURL(invite.diskUrl) else { throw ImportError.invalid }
                if invite.isPostQuantum {
                    _ = try CloudXWing.publicKey(in: invite)
                } else {
                    _ = try TinkPublicKey(invitation: invite)
                }
            } else {
                guard invite.diskUrl.isEmpty, invite.encryptionKey.isEmpty else { throw ImportError.invalid }
            }
            guard invite.id != own else { throw ImportError.own }
            return invite
        } catch let error as ImportError {
            throw error
        } catch {
            throw ImportError.invalid
        }
    }

    func verifies(_ signature: Data, data: Data) throws -> Bool {
        guard let der = Data(base64Encoded: signingKey), Self.digest(der) == id else { return false }
        let root = try P256.Signing.PublicKey(derRepresentation: der)
        if signature.count <= 128 {
            return try root.isValidSignature(.init(derRepresentation: signature), for: data)
        }
        let delegated = try DelegatedSignature(proof: signature, root: root)
        return delegated.key.isValidSignature(delegated.signature, for: data)
    }

    static func validDiskURL(_ value: String) -> Bool {
        guard value.utf16.count <= 2048, let url = URLComponents(string: value),
              url.scheme == "https", url.user == nil, url.password == nil, url.port == nil,
              let host = url.host, ["disk.yandex.ru", "disk.yandex.com", "disk.yandex.com.tr", "yadi.sk"].contains(host)
        else { return false }
        return url.percentEncodedPath.hasPrefix("/d/")
    }
}

// Android's transferred profile wraps an ECDSA signature with a root-signed X.509 leaf.
private struct DelegatedSignature {
    let key: P256.Signing.PublicKey
    let signature: P256.Signing.ECDSASignature

    init(proof: Data, root: P256.Signing.PublicKey) throws {
        guard proof.count >= 6, proof.prefix(4) == Data("SMT1".utf8) else { throw ImportError.invalid }
        let size = proof.dropFirst(4).prefix(2).reduce(0) { ($0 << 8) | Int($1) }
        let signatureSize = proof.count - 6 - size
        guard (1...1536).contains(size), (8...128).contains(signatureSize) else { throw ImportError.invalid }

        var input = DERReader(Data(proof.dropFirst(6).prefix(size)))
        var certificate = DERReader(try input.read(0x30).value)
        guard input.finished else { throw ImportError.invalid }
        let tbs = try certificate.read(0x30)
        let algorithm = try certificate.read(0x30).value
        let sha256ECDSA = Data([0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02])
        let signedCertificate = try certificate.read(0x03).value
        guard algorithm == sha256ECDSA, certificate.finished, signedCertificate.first == 0,
              try root.isValidSignature(.init(derRepresentation: signedCertificate.dropFirst()), for: tbs.encoded)
        else { throw ImportError.invalid }

        var fields = DERReader(tbs.value)
        if fields.nextTag == 0xa0 { _ = try fields.read(0xa0) }
        _ = try fields.read(0x02)
        guard try fields.read(0x30).value == sha256ECDSA else { throw ImportError.invalid }
        _ = try fields.read(0x30) // Issuer name. The signature above pins the account root key.
        var validity = DERReader(try fields.read(0x30).value)
        let start = try Self.date(&validity)
        let end = try Self.date(&validity)
        let now = Date()
        guard validity.finished, start <= now, now <= end else { throw ImportError.invalid }

        var subject = DERReader(try fields.read(0x30).value)
        var rdn = DERReader(try subject.read(0x31).value)
        var commonName = DERReader(try rdn.read(0x30).value)
        guard try commonName.read(0x06).value == Data([0x55, 0x04, 0x03]),
              let tag = commonName.nextTag, [0x0c, 0x13].contains(tag),
              try commonName.read(tag).value == Data("Submarine Profile Transfer v1".utf8),
              subject.finished, rdn.finished, commonName.finished else { throw ImportError.invalid }

        key = try P256.Signing.PublicKey(derRepresentation: fields.read(0x30).encoded)
        signature = try .init(derRepresentation: proof.suffix(signatureSize))
    }

    private static func date(_ reader: inout DERReader) throws -> Date {
        guard let tag = reader.nextTag, tag == 0x17 || tag == 0x18 else { throw ImportError.invalid }
        var value = String(decoding: try reader.read(tag).value, as: UTF8.self)
        guard value.utf8.count == (tag == 0x17 ? 13 : 15), value.last == "Z",
              value.dropLast().utf8.allSatisfy({ (48...57).contains($0) }) else { throw ImportError.invalid }
        if tag == 0x17 {
            guard let year = Int(value.prefix(2)) else { throw ImportError.invalid }
            value = (year < 50 ? "20" : "19") + value
        }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyyyMMddHHmmss'Z'"
        guard let date = formatter.date(from: value), formatter.string(from: date) == value else {
            throw ImportError.invalid
        }
        return date
    }
}

private struct DERReader {
    private let data: Data
    private var offset: Data.Index

    init(_ data: Data) {
        self.data = data
        offset = data.startIndex
    }

    var finished: Bool { offset == data.endIndex }
    var nextTag: UInt8? { finished ? nil : data[offset] }

    mutating func read(_ tag: UInt8) throws -> (encoded: Data, value: Data) {
        let start = offset
        guard nextTag == tag, data.endIndex - offset >= 2 else { throw ImportError.invalid }
        let header = Int(data[offset + 1])
        offset += 2
        var length = header
        if header >= 128 {
            let bytes = header - 128
            guard (1...4).contains(bytes), data.endIndex - offset >= bytes, data[offset] != 0
            else { throw ImportError.invalid }
            length = data[offset..<(offset + bytes)].reduce(0) { ($0 << 8) | Int($1) }
            guard length >= 128 else { throw ImportError.invalid }
            offset += bytes
        }
        guard length <= data.endIndex - offset else { throw ImportError.invalid }
        let end = offset + length
        let value = Data(data[offset..<end])
        offset = end
        return (Data(data[start..<end]), value)
    }
}

enum ImportError: LocalizedError {
    case invalid, own, transport, cloudKey, postQuantumUnavailable
    var errorDescription: String? {
        switch self {
        case .invalid: "Некорректное приглашение, сообщение или подпись."
        case .own: "Это приглашение вашего профиля."
        case .transport: "Для облачного чата нужно приглашение Яндекс Диска v2 или X-Wing v3."
        case .postQuantumUnavailable: "В этой сборке отсутствует криптографический провайдер X-Wing."
        case .cloudKey: "Приглашение содержит неподдерживаемый ключ облачного обмена."
        }
    }
}
