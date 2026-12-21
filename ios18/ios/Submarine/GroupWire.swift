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

    struct Line: Codable, Equatable, Identifiable {
        let id: String
        let author: String
        let name: String
        var text: String
        let time: Int64
        var attachment: ChatEvent.AttachmentReference?
        var system: Bool?

        var valid: Bool {
            ChatEvent.validID(id) && GroupWire.validMember(author) && (1...32).contains(name.utf16.count)
                && text.utf16.count <= 3_000 && time > 0 && system != true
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
    var meshWire: GroupWire? {
        guard kind == "GROUP", let wire = try? GroupWire.parse(text), ["meshLine", "meshReaction"].contains(wire.op) else { return nil }
        return wire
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
    var proposals: [GroupProposal] = []
    var avatarEvent: String?
    var wallpaperEvent: String?
    var avatarRevision: Int64 = 0
    var wallpaperRevision: Int64 = 0
    var publicLinks: [PublicGroupLink]?
    var publicApplication: PublicGroupApplication?
    var publicDecisions: [PublicGroupDecision]?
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
