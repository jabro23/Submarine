import CryptoKit
import Foundation
import SwiftData

struct GroupWire: Codable, Equatable {
    let op: String
    let group: String
    var value = ""
    var line: Line?
    var members: Set<String> = []
    var version: Int64 = 0
    var author = ""

    struct AlbumPart: Codable, Equatable {
        let id: String
        let position: Int
        var valid: Bool { ChatEvent.validID(id) && (0...9).contains(position) && (layout == nil || plan != nil) }
        var layout: String? = nil
        var plan: AlbumPlan? {
            guard let layout, let plan = AlbumPlan(layout), plan.position == position else { return nil }
            return plan
        }
        var token: String { "album:\(id):" + (plan.map { $0.encoded + ":" } ?? "") + String(position) }
    }

    struct Line: Codable, Equatable, Identifiable {
        let id: String
        let author: String
        let name: String
        var text: String
        let time: Int64
        var attachment: ChatEvent.AttachmentReference?
        var system: Bool?
        var album: AlbumPart? = nil

        var valid: Bool {
            ChatEvent.validID(id) && GroupWire.validMember(author) && (1...32).contains(name.utf16.count)
                && text.utf16.count <= 3_000 && time > 0 && system != true
                && (album == nil || (album?.valid == true && attachment?.isAlbumPhoto == true))
        }
    }

    private enum CodingKeys: String, CodingKey { case op, group, value, line, members, version, author }

    init(op: String, group: String, value: String = "", line: Line? = nil,
         members: Set<String> = [], version: Int64 = 0, author: String = "") {
        self.op = op
        self.group = group
        self.value = value
        self.line = line
        self.members = members
        self.version = version
        self.author = author
    }

    init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        op = try fields.decode(String.self, forKey: .op)
        group = try fields.decode(String.self, forKey: .group)
        value = try fields.decodeIfPresent(String.self, forKey: .value) ?? ""
        line = try fields.decodeIfPresent(Line.self, forKey: .line)
        members = try fields.decodeIfPresent(Set<String>.self, forKey: .members) ?? []
        version = try fields.decodeIfPresent(Int64.self, forKey: .version) ?? 0
        author = try fields.decodeIfPresent(String.self, forKey: .author) ?? ""
        guard ChatEvent.validID(group), (1...32).contains(op.utf8.count),
              version >= 0, version < Int64.max - 1, members.count <= 100 else { throw ImportError.invalid }
    }

    func albumPart(file: ChatEvent.AttachmentReference?) -> AlbumPart? {
        guard ["say", "line", "meshLine"].contains(op), file?.isAlbumPhoto == true else { return nil }
        let tokens = members.filter { $0.hasPrefix("album:") }
        guard tokens.count == 1, let token = tokens.first else { return nil }
        let fields = token.split(separator: ":", omittingEmptySubsequences: false)
        guard [3, 6].contains(fields.count), let position = Int(fields[fields.count - 1]) else { return nil }
        let layout = fields.count == 6 ? fields[2...4].joined(separator: ":") : nil
        let part = AlbumPart(id: String(fields[1]), position: position, layout: layout)
        return part.valid ? part : nil
    }

    var forTransport: GroupWire {
        guard var row = line, let part = row.album else { return self }
        row.album = nil
        var packet = self
        packet.line = row
        if op == "line" || op == "meshLine" { packet.members = [part.token] }
        return packet
    }

    static func parse(_ text: String) throws -> Self {
        try JSONDecoder().decode(Self.self, from: Data(text.utf8))
    }

    static func validMember(_ id: String) -> Bool {
        id.utf8.count == 64 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func lineID(sender: String, packet: String) -> String {
        // Android uses UUID.nameUUIDFromBytes for moderated group submissions.
        var bytes = Array(Insecure.MD5.hash(data: Data("\(sender)/\(packet)".utf8)))
        bytes[6] = (bytes[6] & 15) | 48
        bytes[8] = (bytes[8] & 63) | 128
        let text = bytes.map { String(format: "%02x", $0) }
        return [text[0..<4], text[4..<6], text[6..<8], text[8..<10], text[10..<16]]
            .map { $0.joined() }.joined(separator: "-")
    }
}

extension ChatEvent {
    var relayInvitationWire: GroupWire? {
        guard kind == "GROUP", attachment == nil, let wire = try? GroupWire.parse(text),
              ["inviteGrant", "inviteRelay", "inviteRelayAnswer", "inviteGrantAnswer"].contains(wire.op) else { return nil }
        return wire
    }

    var meshWire: GroupWire? {
        guard kind == "GROUP", let wire = try? GroupWire.parse(text), ["meshLine", "meshReaction", "meshAlbumCancel"].contains(wire.op) || (["contactAsk", "contactAccept", "contactDecline"].contains(wire.op) && wire.author == origin) else { return nil }
        return wire
    }
}

struct GroupInvitationGrant: Codable, Equatable {
    static let validity: Int64 = 7 * 24 * 60 * 60 * 1000
    let group: String
    let title: String
    let request: String
    let broker: String
    let guest: String
    let revision: Int64
    let expiresAt: Int64
    let admin: Invitation
    var revoked = false
    var signature = ""

    func signedBytes() -> Data {
        let q = Invitation.jsonString
        let fields = [
            "\"group\":\(q(group))", "\"title\":\(q(title))", "\"request\":\(q(request))",
            "\"broker\":\(q(broker))", "\"guest\":\(q(guest))", "\"revision\":\(revision)",
            "\"expiresAt\":\(expiresAt)", "\"admin\":\(String(decoding: admin.wire(signature: admin.signature), as: UTF8.self))",
            "\"revoked\":\(revoked ? "true" : "false")", "\"signature\":\"\""
        ]
        return Data(("submarine/group-invitation/v1\n{" + fields.joined(separator: ",") + "}").utf8)
    }

    func verified(now: Int64) -> Bool {
        guard ChatEvent.validID(group), ChatEvent.validID(request), (1...64).contains(title.utf16.count),
              GroupWire.validMember(broker), GroupWire.validMember(guest), Set([broker, guest, admin.id]).count == 3,
              revision > 0, revision < Int64.max - 1, (now...now + Self.validity + 300_000).contains(expiresAt),
              admin.version == 2, let signature = Data(base64Encoded: signature) else { return false }
        let raw = Invitation.prefix + admin.wire(signature: admin.signature).base64URL
        guard (try? Invitation.parse(raw, own: "")) != nil else { return false }
        return (try? admin.verifies(signature, data: signedBytes())) == true
    }
}

struct GroupInvitationAnswer: Codable, Equatable {
    let group: String
    let request: String
    let broker: String
    let admin: String
    let revision: Int64
    let guest: Invitation
    let accepted: Bool
    var signature = ""

    func signedBytes() -> Data {
        let q = Invitation.jsonString
        let fields = [
            "\"group\":\(q(group))", "\"request\":\(q(request))", "\"broker\":\(q(broker))",
            "\"admin\":\(q(admin))", "\"revision\":\(revision)",
            "\"guest\":\(String(decoding: guest.wire(signature: guest.signature), as: UTF8.self))",
            "\"accepted\":\(accepted ? "true" : "false")", "\"signature\":\"\""
        ]
        return Data(("submarine/group-invitation-answer/v1\n{" + fields.joined(separator: ",") + "}").utf8)
    }

    func verified() -> Bool {
        guard ChatEvent.validID(group), ChatEvent.validID(request), GroupWire.validMember(admin),
              GroupWire.validMember(broker), Set([broker, admin, guest.id]).count == 3, guest.version == 2,
              revision > 0, revision < Int64.max - 1, let signature = Data(base64Encoded: signature) else { return false }
        let raw = Invitation.prefix + guest.wire(signature: guest.signature).base64URL
        guard (try? Invitation.parse(raw, own: "")) != nil else { return false }
        return (try? guest.verifies(signature, data: signedBytes())) == true
    }
}

struct GroupSnapshot: Codable, Equatable, Identifiable {
    let id: String
    let owner: String
    var title: String
    var members: Set<String>
    var names: [String: String] = [:]
    var pending: Set<String> = []
    var invitationRevision: Int64 = 0
    var rosterRevision: Int64 = 0
    var sequence: Int64 = 0
    var invited = false
    var requested = false
    var closed = false
    var muted = false
    var soundMuted: Bool?
    var status = ""
    var statusRevision: Int64 = 0
    var revoked: [String: Int64] = [:]
    var contactRequests: [String: String] = [:]
    var requestedContacts: Set<String> = []
    var resolvedContactRequests: [String: String]?
    var pendingRemovals: Set<String>?
    var cancelledPhotos: [String: Set<Int>]?
    var proposals: [GroupProposal] = []
    var avatarEvent: String?
    var wallpaperEvent: String?
    var avatarRevision: Int64 = 0
    var wallpaperRevision: Int64 = 0
    var publicLinks: [PublicGroupLink]?
    var publicApplication: PublicGroupApplication?
    var publicDecisions: [PublicGroupDecision]?
    var relayBroker: String?
    var relayRequest: String?
    var relayExpiresAt: Int64?
    var scopedCredentials: [String: String]?
    var progressivePeers: Set<String>?
    var progressiveProbes: Set<String>?
    var activity: Date = .now

    var pendingContactApplicants: [String] {
        guard !closed, !invited else { return [] }
        return contactRequests.keys.filter(members.contains).sorted()
    }

    func name(_ member: String) -> String { names[member] ?? String(member.prefix(8)) }
}

struct GroupNotification {
    let group: GroupSnapshot
    let eventID: String
    let line: GroupWire.Line?
}

struct GroupProposal: Codable, Equatable, Identifiable {
    let id: String
    let proposer: String
    let target: String
    let name: String
    var status = "WAITING"
    var relayAvailable: Bool?
    var relayVersion: Int64?
    var updatedAt: Int64?
}

struct GroupMessage: Codable, Equatable, Identifiable {
    var line: GroupWire.Line
    var packet: String?
    var reply: ChatEvent.ReplyReference?
    var pending = false
    var hidden = false
    var deleted = false
    var editedRevision: Int64 = 0
    var pinRevision: Int64 = 0
    var pinned = false
    var reactions: [String: Set<String>] = [:]
    var reactionRevisions: [String: Int64] = [:]
    var unseenReactions: [String: Int64]?
    var meshDeliveryPackets: [String]?
    var deliveryRoutes: Set<String>?
    var directMesh: Bool?
    var cancelledPositions: Set<Int>?
    var id: String { line.id }
}

@Model
final class LocalGroupRecord {
    @Attribute(.unique) var groupID: String
    var activity: Date
    var payload: Data

    init(groupID: String, activity: Date, payload: Data) {
        self.groupID = groupID
        self.activity = activity
        self.payload = payload
    }
}

@Model
final class LocalGroupMessageRecord {
    #Index<LocalGroupMessageRecord>([\.groupID, \.time])
    @Attribute(.unique) var storageID: String
    var groupID: String
    var time: Int64
    var payload: Data
    var unread: Bool?
    var unseenReaction: Bool?

    init(storageID: String, groupID: String, time: Int64, payload: Data) {
        self.storageID = storageID
        self.groupID = groupID
        self.time = time
        self.payload = payload
    }
}

// Independent from the message row, allowing restoration without replaying notifications.
@Model
final class LocalGroupReadReceipt {
    @Attribute(.unique) var storageID: String
    var sealed: Data

    init(storageID: String, sealed: Data) {
        self.storageID = storageID
        self.sealed = sealed
    }
}
