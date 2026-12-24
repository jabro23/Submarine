import CryptoKit
import Foundation

@main
struct ProfileArchiveTests {
    static func main() throws {
        let password = "длинный пароль 🌊"
        let signer = P256.Signing.PrivateKey()
        let own = Invitation.digest(signer.publicKey.derRepresentation)
        let peer = P256.Signing.PrivateKey()
        let cloud = Curve25519.KeyAgreement.PrivateKey()
        let raw = try Invitation.create(name: "Тест", hosts: [], key: peer,
            cloud: ("https://yadi.sk/d/example", .init(id: 42, key: cloud.publicKey)))
        let contact = try Contact(Invitation.parse(raw, own: own), raw: raw)
        contact.alias = "Друг"
        let group = GroupSnapshot(id: UUID().uuidString.lowercased(), owner: own, title: "Тестовая группа", members: [own])
        let profile = ArchivedProfile(name: "Мой профиль", status: "🌊", avatar: Data([1, 2]),
            signingKey: signer.rawRepresentation, cloudKey: CloudCrypto.bigEndian(42) + cloud.rawRepresentation,
            postQuantumKey: nil, contacts: [ArchivedContact(contact)], groups: [group],
            diskPath: "app:/submarine-" + UUID().uuidString.lowercased(), diskURL: "https://yadi.sk/d/example")
        let first = try ProfileArchive.encode(profile, password: password)
        let second = try ProfileArchive.encode(profile, password: password)
        precondition(first != second)
        let restored = try ProfileArchive.decode(first, password: password)
        precondition(restored.name == profile.name && restored.status == profile.status && restored.avatar == profile.avatar)
        precondition(restored.signingKey == profile.signingKey && restored.cloudKey == profile.cloudKey)
        precondition(restored.diskPath == profile.diskPath && restored.diskURL == profile.diskURL)
        precondition(restored.groups == profile.groups)
        let restoredContact = try restored.contacts[0].restore(own: own)
        precondition(restoredContact.alias == "Друг" && restoredContact.invitation == raw)
        do {
            _ = try ProfileArchive.decode(first, password: "wrong password")
            fatalError("Wrong password accepted")
        } catch ProfileArchiveError.password {}
        var corrupted = first
        corrupted[corrupted.count - 1] ^= 1
        do {
            _ = try ProfileArchive.decode(corrupted, password: password)
            fatalError("Tampered archive accepted")
        } catch ProfileArchiveError.password {}
        do {
            _ = try ProfileArchive.decode(Data("SubmarineProfile\u{1}".utf8), password: password)
            fatalError("Android delegated archive misidentified")
        } catch ProfileArchiveError.android {}
        print("Profile archive: encrypted round-trip, identity keys, contacts, groups, wrong password and tamper rejection OK")
    }
}
