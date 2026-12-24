import CommonCrypto
import CryptoKit
import Foundation
import Security
import SwiftData

struct ArchivedContact: Codable {
    let invitation: String
    let alias: String?
    let pinned: Bool?
    let rank: Int?
    let muted: Bool?
    let soundMuted: Bool?

    init(_ contact: Contact) {
        invitation = contact.invitation
        alias = contact.alias
        pinned = contact.pinned
        rank = contact.rank
        muted = contact.notificationsMuted
        soundMuted = contact.notificationSoundMuted
    }

    func restore(own: String) throws -> Contact {
        let peer = try Invitation.parse(invitation, own: own)
        guard peer.isCloud, (alias?.utf16.count ?? 0) <= 128 else { throw ProfileArchiveError.invalid }
        let contact = Contact(peer, raw: invitation)
        contact.alias = alias
        contact.pinned = pinned
        contact.rank = rank
        contact.notificationsMuted = muted
        contact.notificationSoundMuted = soundMuted
        return contact
    }
}

struct ArchivedProfile: Codable {
    let name: String
    let status: String
    let avatar: Data
    let signingKey: Data
    let cloudKey: Data
    let postQuantumKey: Data?
    let contacts: [ArchivedContact]
    let groups: [GroupSnapshot]
    let diskPath: String?
    let diskURL: String?

    @MainActor static func capture(cloud: CloudSession, contacts: [Contact]) throws -> Self {
        guard let store = cloud.store, let own = cloud.identityID else { throw ProfileArchiveError.invalid }
        let defaults = UserDefaults.standard
        let signing = try ProfileKey.load()
        guard Invitation.digest(signing.publicKey.derRepresentation) == own,
              let cloudKey = try ProfileKey.read("cloud-x25519-v1") else { throw ProfileArchiveError.invalid }
        let account = try DiskAccount.load()
        let groups = try store.groups().filter { !$0.closed && ($0.invited || $0.members.contains(own)) && !$0.requested }.map { group in
            var group = group
            group.publicLinks = nil
            group.publicApplication = nil
            group.publicDecisions = nil
            group.avatarEvent = nil
            group.wallpaperEvent = nil
            group.progressivePeers = nil
            group.progressiveProbes = nil
            return group
        }
        return Self(name: defaults.string(forKey: "profileName") ?? "", status: defaults.string(forKey: "profileStatus") ?? "",
                    avatar: defaults.data(forKey: "profileAvatar") ?? Data(), signingKey: signing.rawRepresentation, cloudKey: cloudKey,
                    postQuantumKey: try ProfileKey.read("cloud-key-xwing-v1"), contacts: contacts.filter { $0.fingerprint != ChatStore.savedPeer }.map(ArchivedContact.init),
                    groups: groups, diskPath: try account?.path ?? DiskAccount.previousPath(), diskURL: account?.publicURL)
    }

    @MainActor func install(container: ModelContainer) throws {
        let defaults = UserDefaults.standard
        guard (defaults.string(forKey: "profileName") ?? "").isEmpty,
              defaults.string(forKey: "initialProfileSetup") != "complete",
              !defaults.bool(forKey: "profileSignedOut") else { throw ProfileArchiveError.existing }
        let store = try ChatStore(container: container)
        try store.ensureEmptyForProfileImport()
        guard (1...32).contains(name.utf16.count), name == name.trimmingCharacters(in: .whitespacesAndNewlines),
              name.rangeOfCharacter(from: .newlines) == nil, status.utf16.count <= 80,
              status.rangeOfCharacter(from: .newlines) == nil, avatar.count <= 65_536,
              cloudKey.count == 36, cloudKey.prefix(4).contains(where: { $0 != 0 }),
              contacts.count <= 1000, groups.count <= 1000 else { throw ProfileArchiveError.invalid }
        let root = try P256.Signing.PrivateKey(rawRepresentation: signingKey)
        let own = Invitation.digest(root.publicKey.derRepresentation)
        _ = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: cloudKey.dropFirst(4))
        if let postQuantumKey { try CloudXWing.validatePrivateKey(postQuantumKey) }
        let restored = try contacts.map { try $0.restore(own: own) }
        guard Set(restored.map(\.fingerprint)).count == restored.count,
              Set(groups.map(\.id)).count == groups.count else { throw ProfileArchiveError.invalid }
        for group in groups {
            guard ChatEvent.validID(group.id), !group.closed, !group.requested,
                  (group.invited || group.members.contains(own)), group.members.contains(group.owner),
                  (1...64).contains(group.title.utf16.count), group.status.utf16.count <= 80,
                  group.members.count + group.pending.count <= 100, group.members.isDisjoint(with: group.pending),
                  group.members.union(group.pending).allSatisfy(GroupWire.validMember),
                  group.rosterRevision >= 0, group.sequence >= 0, group.statusRevision >= 0 else { throw ProfileArchiveError.invalid }
            for (peer, raw) in group.scopedCredentials ?? [:] {
                guard peer != own, group.members.contains(peer), try Invitation.parse(raw, own: own).id == peer else { throw ProfileArchiveError.invalid }
            }
        }
        if let path = diskPath {
            let prefix = "app:/submarine-"
            guard path.hasPrefix(prefix), ChatEvent.validID(String(path.dropFirst(prefix.count))) else { throw ProfileArchiveError.invalid }
        }
        if let url = diskURL, !url.isEmpty {
            guard diskPath != nil, Invitation.validDiskURL(url) else { throw ProfileArchiveError.invalid }
        }
        // A newly installed app can have a previously generated Keychain identity. Keep its credentials on failure.
        guard try DiskAccount.load() == nil else { throw ProfileArchiveError.existing }
        let keys: [(String, Data?)] = [("p256", signingKey), ("cloud-x25519-v1", cloudKey), ("cloud-key-xwing-v1", postQuantumKey),
                                      ("disk-account-previous-path", diskPath.map { Data($0.utf8) }),
                                      ("profile-import-disk-path", diskPath.map { Data($0.utf8) })]
        let previous = try keys.map { ($0.0, try ProfileKey.read($0.0)) }
        do {
            for (account, bytes) in keys {
                if let bytes { try ProfileKey.replace(bytes, account: account) }
                else { try ProfileKey.remove(account) }
            }
            try store.installTransferredProfile(contacts: restored, groups: groups)
        } catch {
            for (account, bytes) in previous {
                if let bytes { try? ProfileKey.replace(bytes, account: account) }
                else { try? ProfileKey.remove(account) }
            }
            throw error
        }
        defaults.set(status, forKey: "profileStatus")
        defaults.set(avatar, forKey: "profileAvatar")
        defaults.set(Date(), forKey: "profileStatusChangedAt")
        defaults.set("configuring", forKey: "initialProfileSetup")
        defaults.set(name, forKey: "profileName")
    }
}

enum ProfileArchiveError: LocalizedError {
    case invalid, password, android, existing, tooLarge
    var errorDescription: String? {
        switch self {
        case .invalid: "Файл профиля повреждён или имеет неизвестный формат."
        case .password: "Неверный пароль или файл повреждён."
        case .android: "Это архив Android. Перенос делегированного ключа Android в iOS пока не поддерживается."
        case .existing: "Импорт доступен при создании нового профиля на устройстве без существующей переписки."
        case .tooLarge: "Файл профиля слишком большой."
        }
    }
}

enum ProfileArchive {
    private static let header = Data("SubmarineAppleProfile\u{1}".utf8)
    private static let androidHeader = Data("SubmarineProfile\u{1}".utf8)
    static let maxPlain = 1024 * 1024
    static let maxFile = maxPlain + 64

    static func encode(_ profile: ArchivedProfile, password: String) throws -> Data {
        guard password.utf16.count >= 10 else { throw ProfileArchiveError.password }
        var plain = try JSONEncoder().encode(profile)
        defer { plain.resetBytes(in: 0..<plain.count) }
        guard plain.count <= maxPlain else { throw ProfileArchiveError.tooLarge }
        let salt = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
        let key = try derive(password, salt: salt)
        let box = try AES.GCM.seal(plain, using: key, authenticating: header)
        guard let combined = box.combined else { throw ProfileArchiveError.invalid }
        return header + salt + combined
    }

    static func decode(_ file: Data, password: String) throws -> ArchivedProfile {
        guard file.count <= maxFile else { throw ProfileArchiveError.tooLarge }
        if file.starts(with: androidHeader) { throw ProfileArchiveError.android }
        guard file.starts(with: header), file.count > header.count + 16 + 28 else { throw ProfileArchiveError.invalid }
        let salt = Data(file.dropFirst(header.count).prefix(16))
        let key = try derive(password, salt: salt)
        let box = try AES.GCM.SealedBox(combined: file.dropFirst(header.count + 16))
        var plain: Data
        do { plain = try AES.GCM.open(box, using: key, authenticating: header) }
        catch { throw ProfileArchiveError.password }
        defer { plain.resetBytes(in: 0..<plain.count) }
        guard plain.count <= maxPlain else { throw ProfileArchiveError.tooLarge }
        return try JSONDecoder().decode(ArchivedProfile.self, from: plain)
    }

    private static func derive(_ password: String, salt: Data) throws -> SymmetricKey {
        guard !password.isEmpty, password.utf8.count <= 1024, salt.count == 16 else { throw ProfileArchiveError.password }
        var output = Data(count: 32)
        defer { output.resetBytes(in: 0..<output.count) }
        let status = output.withUnsafeMutableBytes { digest in
            salt.withUnsafeBytes { bytes in
                password.withCString { characters in
                    CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), characters, password.utf8.count,
                        bytes.bindMemory(to: UInt8.self).baseAddress, salt.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 600_000,
                        digest.bindMemory(to: UInt8.self).baseAddress, 32)
                }
            }
        }
        guard status == kCCSuccess else { throw ProfileArchiveError.invalid }
        return SymmetricKey(data: output)
    }
}
