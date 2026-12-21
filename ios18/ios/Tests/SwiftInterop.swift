import CryptoKit
import Foundation

@main
struct SwiftInterop {
    static func main() throws {
        let directory = URL(fileURLWithPath: CommandLine.arguments[2], isDirectory: true)
        func path(_ file: String) -> URL { directory.appendingPathComponent(file) }
        func link(_ file: String) throws -> String { try String(contentsOf: path(file), encoding: .utf8) }
        let crypto = try CloudCrypto(
            signing: .init(rawRepresentation: Data(repeating: 1, count: 32)),
            encryption: .init(rawRepresentation: Data(repeating: 2, count: 32)),
            keyID: 0x1234_abcd)
        let name = "Кот 🐈 / e\u{301} \" \\ \u{b}"
        switch CommandLine.arguments[1] {
        case "invitations":
            for file in ["direct", "cloud"] {
                for suffix in ["", "-compact"] {
                    let raw = try link("kotlin-" + file + suffix)
                    let invitation = try Invitation.parse(raw, own: crypto.id)
                    let expected = try Data(contentsOf: path("kotlin-" + file + "-unsigned.json"))
                    precondition(invitation.name == name && invitation.wire(signature: "") == expected)
                    precondition((try? Invitation.parse(raw, own: invitation.id)) == nil)
                }
                let cloud = file == "cloud" ? ("https://disk.yandex.ru/d/swift", crypto.publicKey) : nil
                let hosts = cloud == nil ? ["127.0.0.1", "::1"] : []
                for compact in [false, true] {
                    let generated = try Invitation.create(name: name, hosts: hosts, key: crypto.signing,
                                                          cloud: cloud, compact: compact)
                    let suffix = compact ? "-compact" : ""
                    try generated.write(to: path("swift-" + file + suffix), atomically: true, encoding: .utf8)
                }
            }
            let raw = try link("kotlin-direct")
            let json = Data(base64URL: String(raw.dropFirst(Invitation.prefix.count)))!
            let text = String(decoding: json, as: UTF8.self)
            let changed = Data(text.replacingOccurrences(of: "Кот", with: "Кит").utf8)
            precondition((try? Invitation.parse(Invitation.prefix + changed.base64URL, own: crypto.id)) == nil)
            let padded = String(repeating: "=", count: (4 - json.base64URL.count % 4) % 4)
            let paddedInvite = try Invitation.parse(raw + padded, own: crypto.id)
            precondition(paddedInvite.name == name)
            let oversized = try Data(repeating: 65, count: 7501).deflated()
            precondition((try? Invitation.parse(Invitation.compactPrefix + oversized.base64URL, own: crypto.id)) == nil)
            print("Swift verified 4 Kotlin invitations, canonical bytes, Unicode and rejection cases.")
        case "packet":
            let peer = try Invitation.parse(link("kotlin-cloud"), own: crypto.id)
            let bytes = try Data(contentsOf: path("kotlin-packet"))
            let payload = try CloudPayload.decode(crypto.open(bytes, from: peer))
            let event = payload.events.first!.event!
            try event.validate(from: peer.id, to: crypto.id)
            precondition(event.text == "Android → iOS 🐈 e\u{301}")
            var tampered = bytes
            tampered[tampered.count - 1] ^= 0x80
            precondition((try? crypto.open(tampered, from: peer)) == nil)
            let answer = CloudPacket(name: name, event: .init(peer: peer.id, own: crypto.id, text: "iOS → Android 🐈 e\u{301}"))
            let response = try crypto.seal(CloudPayload(packet: answer).encoded(), to: peer)
            try response.write(to: path("swift-packet"))
            print("Swift verified the Kotlin signature and decrypted/decoded the Tink packet.")
        case "delegate":
            let cert = try Data(contentsOf: path("leaf.der"))
            let leaf = try P256.Signing.PrivateKey(pemRepresentation: link("leaf.pem"))
            let root = try Data(contentsOf: path("root.der"))
            let invitation = Invitation(fingerprint: Invitation.digest(root), name: name,
                                        hosts: [], signingKey: root.base64EncodedString())
            let signature = try leaf.signature(for: invitation.wire(signature: "")).derRepresentation
            let length = Data([UInt8(cert.count >> 8), UInt8(cert.count & 255)])
            let proof = Data("SMT1".utf8) + length + cert + signature
            let raw = Invitation.prefix + invitation.wire(signature: proof.base64EncodedString()).base64URL
            let parsed = try Invitation.parse(raw, own: crypto.id)
            precondition(parsed.id == invitation.id)
            var broken = proof
            broken[broken.count - 1] ^= 0x80
            let corrupted = Invitation.prefix + invitation.wire(signature: broken.base64EncodedString()).base64URL
            precondition((try? Invitation.parse(corrupted, own: crypto.id)) == nil)
            let other = try Data(contentsOf: path("unrelated.der"))
            let otherInvitation = Invitation(fingerprint: Invitation.digest(other), name: name,
                                             hosts: [], signingKey: other.base64EncodedString())
            precondition((try? otherInvitation.verifies(proof, data: invitation.wire(signature: ""))) != true)
            print("Swift verified an Android-format delegated profile proof and rejected two variants.")
        default:
            fatalError("Unknown test command")
        }
    }
}
