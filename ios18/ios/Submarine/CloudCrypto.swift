import CryptoKit
import Foundation
#if canImport(SubmarineXWing)
import SubmarineXWing
#endif

private enum ProtoValue: Equatable {
    case integer(UInt64)
    case bytes(Data)
}

private struct ProtoFields {
    private var fields: [UInt64: [ProtoValue]] = [:]

    init(_ data: Data) throws {
        var index = data.startIndex
        func readInteger() throws -> UInt64 {
            var value: UInt64 = 0
            for shift in stride(from: 0, to: 64, by: 7) {
                guard index < data.endIndex else { throw ImportError.cloudKey }
                let byte = data[index]
                index += 1
                guard shift < 63 || byte <= 1 else { throw ImportError.cloudKey }
                value |= UInt64(byte & 127) << shift
                if byte < 128 { return value }
            }
            throw ImportError.cloudKey
        }

        while index < data.endIndex {
            let tag = try readInteger()
            guard tag >> 3 > 0 else { throw ImportError.cloudKey }
            let value: ProtoValue
            switch tag & 7 {
            case 0:
                value = .integer(try readInteger())
            case 2:
                let size = try readInteger()
                guard size <= UInt64(data.endIndex - index) else { throw ImportError.cloudKey }
                let end = index + Int(size)
                value = .bytes(data[index..<end])
                index = end
            default:
                throw ImportError.cloudKey
            }
            fields[tag >> 3, default: []].append(value)
        }
    }

    func values(_ number: UInt64) -> [ProtoValue] { fields[number] ?? [] }

    func integer(_ number: UInt64, default fallback: UInt64? = nil) throws -> UInt64 {
        let values = values(number)
        if values.isEmpty, let fallback { return fallback }
        guard values.count == 1, case .integer(let value) = values[0] else { throw ImportError.cloudKey }
        return value
    }

    func bytes(_ number: UInt64) throws -> Data {
        let values = values(number)
        guard values.count == 1, case .bytes(let data) = values[0] else { throw ImportError.cloudKey }
        return data
    }

    static func encode(_ number: UInt64, _ value: ProtoValue) -> Data {
        func varint(_ input: UInt64) -> Data {
            var data = Data()
            var rest = input
            while rest >= 128 {
                data.append(UInt8(rest & 127) | 128)
                rest >>= 7
            }
            data.append(UInt8(rest))
            return data
        }
        switch value {
        case .integer(let value): return varint(number << 3) + varint(value)
        case .bytes(let data): return varint(number << 3 | 2) + varint(UInt64(data.count)) + data
        }
    }
}

struct TinkPublicKey {
    private static let type = Data("type.googleapis.com/google.crypto.tink.HpkePublicKey".utf8)
    let id: UInt32
    let key: Curve25519.KeyAgreement.PublicKey

    init(id: UInt32, key: Curve25519.KeyAgreement.PublicKey) {
        self.id = id
        self.key = key
    }

    init(invitation: Invitation) throws {
        guard invitation.version == 2, invitation.encryptionKey.utf8.count <= 4096,
              let data = Data(base64Encoded: invitation.encryptionKey) else { throw ImportError.cloudKey }
        try self.init(keyset: data)
    }

    init(keyset: Data) throws {
        let keyset = try ProtoFields(keyset)
        let primary = try keyset.integer(1)
        guard let id = UInt32(exactly: primary), id != 0, keyset.values(2).count == 1 else {
            throw ImportError.cloudKey
        }
        let entry = try ProtoFields(keyset.bytes(2))
        guard try entry.integer(2) == 1, try entry.integer(3) == primary, try entry.integer(4) == 1 else {
            throw ImportError.cloudKey
        }
        let data = try ProtoFields(entry.bytes(1))
        guard try data.bytes(1) == Self.type, try data.integer(3) == 3 else { throw ImportError.cloudKey }
        let publicKey = try ProtoFields(data.bytes(2))
        guard try publicKey.integer(1, default: 0) == 0 else { throw ImportError.cloudKey }
        let params = try ProtoFields(publicKey.bytes(2))
        guard try params.integer(1) == 1, try params.integer(2) == 1, try params.integer(3) == 2 else {
            throw ImportError.cloudKey
        }
        self.init(id: id, key: try .init(rawRepresentation: publicKey.bytes(3)))
    }

    var prefix: Data { Data([1]) + CloudCrypto.bigEndian(id) }

    var keyset: Data {
        let encode = ProtoFields.encode
        let params = encode(1, .integer(1)) + encode(2, .integer(1)) + encode(3, .integer(2))
        let publicKey = encode(2, .bytes(params)) + encode(3, .bytes(key.rawRepresentation))
        let data = encode(1, .bytes(Self.type)) + encode(2, .bytes(publicKey)) + encode(3, .integer(3))
        let entry = encode(1, .bytes(data)) + encode(2, .integer(1)) + encode(3, .integer(UInt64(id)))
            + encode(4, .integer(1))
        return encode(1, .integer(UInt64(id))) + encode(2, .bytes(entry))
    }
}

struct CloudCrypto {
    private static let suite = HPKE.Ciphersuite(kem: .Curve25519_HKDF_SHA256, kdf: .HKDF_SHA256, aead: .AES_GCM_256)
    static let maxEnvelope = 30 * 1024 * 1024
    static let maxFrame = 29 * 1024 * 1024
    let signing: P256.Signing.PrivateKey
    let encryption: Curve25519.KeyAgreement.PrivateKey
    let keyID: UInt32

    var id: String { Invitation.digest(signing.publicKey.derRepresentation) }
    var publicKey: TinkPublicKey { TinkPublicKey(id: keyID, key: encryption.publicKey) }

    static func load() throws -> Self {
        let stored = try ProfileKey.loadOrCreate("cloud-x25519-v1") {
            bigEndian(UInt32.random(in: 1...UInt32(Int32.max))) + Curve25519.KeyAgreement.PrivateKey().rawRepresentation
        }
        guard stored.count == 36 else { throw ImportError.cloudKey }
        return try Self(signing: ProfileKey.load(), encryption: .init(rawRepresentation: stored.dropFirst(4)),
                        keyID: integer(stored.prefix(4)))
    }

    func seal(_ data: Data, to peer: Invitation) throws -> Data {
        try seal(data, to: peer, historyName: nil)
    }

    private func seal(_ data: Data, to peer: Invitation, historyName: String?) throws -> Data {
        guard data.count <= Self.maxFrame else { throw ImportError.invalid }
        let context = Self.binding(sender: id, recipient: peer.id, postQuantum: peer.isPostQuantum, historyName: historyName)
        let ciphertext: Data
        if peer.isPostQuantum {
            ciphertext = try CloudXWing.encrypt(data, recipient: CloudXWing.publicKey(in: peer), context: context)
        } else {
            let recipient = try TinkPublicKey(invitation: peer)
            var sender = try HPKE.Sender(recipientKey: recipient.key, ciphersuite: Self.suite, info: context)
            let encrypted = try sender.seal(data)
            ciphertext = recipient.prefix + sender.encapsulatedKey + encrypted
        }
        let signature = try signing.signature(for: context + ciphertext).derRepresentation
        let envelope = Self.bigEndian(UInt32(signature.count)) + signature + ciphertext
        return peer.isPostQuantum ? Self.bigEndian(CloudXWing.marker) + envelope : envelope
    }

    func open(_ envelope: Data, from peer: Invitation) throws -> Data {
        try open(envelope, from: peer, historyName: nil)
    }

    private func open(_ envelope: Data, from peer: Invitation, historyName: String?) throws -> Data {
        guard (50...Self.maxEnvelope).contains(envelope.count) else { throw ImportError.invalid }
        let marker = Self.integer(envelope.prefix(4))
        let postQuantum = marker == CloudXWing.marker
        let headerSize = postQuantum ? 8 : 4
        let size = Int(postQuantum ? Self.integer(envelope.dropFirst(4).prefix(4)) : marker)
        let minimumCiphertext = postQuantum ? 1136 : 53
        guard (8...2048).contains(size), envelope.count >= headerSize + size + minimumCiphertext,
              !peer.isPostQuantum || postQuantum else { throw ImportError.invalid }
        let signature = envelope.dropFirst(headerSize).prefix(size)
        let ciphertext = envelope.dropFirst(headerSize + size)
        let context = Self.binding(sender: peer.id, recipient: id, postQuantum: postQuantum, historyName: historyName)
        guard try peer.verifies(signature, data: context + ciphertext) else { throw ImportError.invalid }
        let data: Data
        if postQuantum {
            data = try CloudXWing.decrypt(Data(ciphertext), context: context)
        } else {
            guard ciphertext.starts(with: publicKey.prefix) else { throw ImportError.invalid }
            var recipient = try HPKE.Recipient(privateKey: encryption, ciphersuite: Self.suite, info: context,
                                                encapsulatedKey: Data(ciphertext.dropFirst(5).prefix(32)))
            data = try recipient.open(ciphertext.dropFirst(37))
        }
        guard data.count <= Self.maxFrame else { throw ImportError.invalid }
        return data
    }

    static func bigEndian(_ value: UInt32) -> Data {
        withUnsafeBytes(of: value.bigEndian) { Data($0) }
    }

    private static func integer(_ bytes: Data) -> UInt32 {
        bytes.reduce(0) { ($0 << 8) | UInt32($1) }
    }

    // Tink's portable binary private Keyset (cloud-key-v1), in protobuf field order.
    var portablePrivateKeyset: Data {
        let encode = ProtoFields.encode
        let params = encode(1, .integer(1)) + encode(2, .integer(1)) + encode(3, .integer(2))
        let publicBytes = encode(2, .bytes(params)) + encode(3, .bytes(encryption.publicKey.rawRepresentation))
        let privateBytes = encode(2, .bytes(publicBytes)) + encode(3, .bytes(encryption.rawRepresentation))
        let type = Data("type.googleapis.com/google.crypto.tink.HpkePrivateKey".utf8)
        let keyData = encode(1, .bytes(type)) + encode(2, .bytes(privateBytes)) + encode(3, .integer(2))
        let entry = encode(1, .bytes(keyData)) + encode(2, .integer(1)) + encode(3, .integer(UInt64(keyID))) + encode(4, .integer(1))
        return encode(1, .integer(UInt64(keyID))) + encode(2, .bytes(entry))
    }

    private func historyPeer(postQuantum: Bool, encryptionKey: Data = Data()) -> Invitation {
        Invitation(version: postQuantum ? 3 : 2, fingerprint: id, name: "", hosts: [],
                   signingKey: signing.publicKey.derRepresentation.base64EncodedString(),
                   encryptionKey: encryptionKey.base64EncodedString())
    }

    func encryptHistory(_ name: String, plaintext: Data, preferPostQuantum: Bool? = nil) throws -> Data {
        let postQuantum = try preferPostQuantum ?? (ProfileKey.read("cloud-key-xwing-v1") != nil)
        let recipient = postQuantum ? try CloudXWing.makePublicKey() : publicKey.keyset
        return try seal(plaintext, to: historyPeer(postQuantum: postQuantum, encryptionKey: recipient), historyName: name)
    }

    func decryptHistory(_ name: String, envelope: Data) throws -> Data {
        try open(envelope, from: historyPeer(postQuantum: false), historyName: name)
    }

    private static func binding(sender: String, recipient: String, postQuantum: Bool, historyName: String?) -> Data {
        let suite = postQuantum ? "xwing-v1" : "v1"
        if let historyName { return Data("submarine-history-\(suite)\n\(sender)\n\(historyName)".utf8) }
        return Data("submarine-cloud-\(suite)\n\(sender)\n\(recipient)".utf8)
    }
}

enum CloudXWing {
    static let marker = UInt32(bitPattern: -2)
    private static let keyAccount = "cloud-key-xwing-v1"
    private static let keyLimit = 4096

    static func makePublicKey() throws -> Data {
        #if canImport(SubmarineXWing)
        var secret = try ProfileKey.loadOrCreate(keyAccount) {
            try result(capacity: keyLimit) { submarine_xwing_generate($0, $1) }
        }
        defer { secret.resetBytes(in: 0..<secret.count) }
        return try withInput(secret) { pointer, length in
            try result(capacity: keyLimit) { submarine_xwing_public(pointer, length, $0, $1) }
        }
        #else
        throw ImportError.postQuantumUnavailable
        #endif
    }

    static func validatePrivateKey(_ secret: Data) throws {
        #if canImport(SubmarineXWing)
        guard (1...keyLimit).contains(secret.count) else { throw ImportError.cloudKey }
        _ = try withInput(secret) { pointer, length in
            try result(capacity: keyLimit) { submarine_xwing_public(pointer, length, $0, $1) }
        }
        #else
        throw ImportError.postQuantumUnavailable
        #endif
    }

    static func publicKey(in invitation: Invitation) throws -> Data {
        #if canImport(SubmarineXWing)
        guard invitation.isPostQuantum, invitation.encryptionKey.utf8.count <= keyLimit,
              let key = Data(base64Encoded: invitation.encryptionKey),
              withInput(key, submarine_xwing_check) == 0 else { throw ImportError.cloudKey }
        return key
        #else
        throw ImportError.postQuantumUnavailable
        #endif
    }

    static func encrypt(_ plaintext: Data, recipient: Data, context: Data) throws -> Data {
        #if canImport(SubmarineXWing)
        return try crypt(plaintext, key: recipient, context: context, encrypt: true)
        #else
        throw ImportError.postQuantumUnavailable
        #endif
    }

    static func decrypt(_ ciphertext: Data, context: Data) throws -> Data {
        #if canImport(SubmarineXWing)
        guard var secret = try ProfileKey.read(keyAccount) else { throw ImportError.cloudKey }
        defer { secret.resetBytes(in: 0..<secret.count) }
        return try crypt(ciphertext, key: secret, context: context, encrypt: false)
        #else
        throw ImportError.postQuantumUnavailable
        #endif
    }

    #if canImport(SubmarineXWing)
    private static func crypt(_ data: Data, key: Data, context: Data, encrypt: Bool) throws -> Data {
        try withInput(key) { keyBytes, keyLength in
            try withInput(context) { info, infoLength in
                try withInput(data) { bytes, length in
                    // One 1120-byte encapsulation and one 16-byte GCM tag, with no Tink output prefix.
                    try result(capacity: encrypt ? data.count + 1136 : data.count) { out, capacity in
                        submarine_xwing_crypt(encrypt ? 1 : 0, keyBytes, keyLength, info, infoLength,
                                             bytes, length, out, capacity)
                    }
                }
            }
        }
    }

    private static func withInput<T>(_ data: Data, _ body: (UnsafeMutablePointer<UInt8>?, Int32) throws -> T) rethrows -> T {
        try data.withUnsafeBytes { bytes in
            let pointer = UnsafeMutablePointer(mutating: bytes.bindMemory(to: UInt8.self).baseAddress)
            return try body(pointer, Int32(bytes.count))
        }
    }

    private static func result(capacity: Int, _ body: (UnsafeMutablePointer<UInt8>?, Int32) -> Int32) throws -> Data {
        var data = Data(count: capacity)
        let length = data.withUnsafeMutableBytes { bytes in
            body(bytes.bindMemory(to: UInt8.self).baseAddress, Int32(capacity))
        }
        guard length >= 0, length <= capacity else { throw ImportError.cloudKey }
        data.count = Int(length)
        return data
    }
    #endif
}
