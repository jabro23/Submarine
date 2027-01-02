import CryptoKit
import Foundation
import ImageIO
import SwiftData

@Model
final class Contact {
    @Attribute(.unique) var fingerprint: String
    var name: String
    var invitation: String
    var alias: String?
    var pinned: Bool?
    var rank: Int?
    var lastPresence: Date?
    var lastActivity: Date?
    var remoteStatus: String?
    var remoteAvatar: Data?
    var remoteNicknameAppearance: String?
    var notificationsMuted: Bool?
    var notificationSoundMuted: Bool?
    var mutualInvitationConfirmed: Bool?

    var displayName: String {
        if let alias, !alias.isEmpty { return alias }
        return name
    }

    init(saved: Void) {
        fingerprint = ChatStore.savedPeer
        name = "Сохранённое"
        invitation = ""
    }

    init(_ invite: Invitation, raw: String) {
        fingerprint = invite.id
        name = invite.name
        invitation = raw
    }
}

struct ConversationResume: Codable {
    struct Bookmark: Codable {
        let message: String
        let position: Int64
        var viewportOffset: Double? = nil

        func window(padding: Int64) -> Int64 {
            min(position, .max - padding) + padding
        }
    }

    var draft = ""
    var bookmark: Bookmark?

    static func read(_ id: String) -> Self {
        guard let data = try? Data(contentsOf: url(id)), data.count <= 80_000,
              let key = try? ProfileKey.read("conversation-resume-v1"),
              let box = try? AES.GCM.SealedBox(combined: data),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: Data(id.utf8)),
              let state = try? JSONDecoder().decode(Self.self, from: plain) else { return Self() }
        return state
    }

    func write(_ id: String) {
        let file = Self.url(id)
        do {
            if draft.isEmpty, bookmark == nil {
                if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
                return
            }
            let key = try ProfileKey.loadOrCreate("conversation-resume-v1") {
                SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            }
            let bytes = try JSONEncoder().encode(self)
            let box = try AES.GCM.seal(bytes, using: SymmetricKey(data: key), authenticating: Data(id.utf8))
            guard let data = box.combined else { return }
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: [.atomic, .completeFileProtection])
        } catch { }
    }

    private static func url(_ id: String) -> URL {
        URL.applicationSupportDirectory.appending(path: "ConversationState", directoryHint: .isDirectory)
            .appending(path: Invitation.digest(Data(id.utf8)) + ".bin", directoryHint: .notDirectory)
    }
}

@Model
final class SavedMessage {
    var date: Date
    var text: String

    init(_ text: String) {
        date = Date()
        self.text = text
    }
}

@Model
final class ChatRecord {
    #Index<ChatRecord>([\.peer, \.visible, \.ordinal], [\.peer, \.pending, \.retryAt],
                       [\.peer, \.messageID, \.outgoing], [\.ordinal], [\.wireGroup, \.groupLineID])
    @Attribute(.unique) var eventID: String
    var peer: String
    var messageID: String
    var ordinal: Int64
    var timelineTime: Int64?
    var visible: Bool
    var outgoing: Bool
    var pending: Bool
    var delivered: Bool
    var read: Bool
    var retryAt: Date
    var attempt: Int
    var encrypted: Data
    @Attribute(.externalStorage) var encryptedAttachment: Data?
    var archivedAttachmentHash: String?
    var attachmentAccessedAt: Date?
    var attachmentUnreferencedSince: Date?
    var emergencyPruned: Bool?
    var hidden: Bool?
    var pinned: Bool?
    var favorite: Bool?
    var diskCopyPruned: Bool?
    var directRoute: Bool?
    var deliveryRoute: String?
    var wireGroup: String?
    var groupLineID: String?
    var photoScope: String?
    var unseenReaction: Bool?

    init(event: ChatEvent, peer: String, ordinal: Int64, outgoing: Bool, encrypted: Data) {
        eventID = event.id
        self.peer = peer
        messageID = event.messageId
        self.ordinal = ordinal
        visible = event.kind == "MESSAGE" || event.callHistory != nil
        self.outgoing = outgoing
        pending = outgoing && event.callHistory == nil
        delivered = false
        read = false
        retryAt = .distantPast
        attempt = 0
        self.encrypted = encrypted
    }
}

@Model
final class DiskReceipt {
    #Index<DiskReceipt>([\.peer, \.pending])
    @Attribute(.unique) var marker: String
    var peer: String
    var pending: Bool
    var acknowledgements: [String]
    var uploadedCount: Int
    var verifiedEmptyReceipt: Bool?

    init(marker: String, peer: String, acknowledgements: [String]) {
        self.marker = marker
        self.peer = peer
        pending = !acknowledgements.isEmpty
        self.acknowledgements = acknowledgements
        uploadedCount = 0
        verifiedEmptyReceipt = true
    }

    var remaining: ArraySlice<String> { acknowledgements.dropFirst(uploadedCount) }

    func uploaded() {
        uploadedCount += 1
        pending = uploadedCount < acknowledgements.count
    }
}

struct OutgoingFile {
    let name: String
    let mime: String
    let bytes: Data

    static func albumRatios(_ files: [Self]) -> [Int]? {
        guard (2...10).contains(files.count) else { return nil }
        var values: [Int] = []
        for file in files {
            guard file.mime.hasPrefix("image/"), file.mime.lowercased() != "image/gif",
                  let source = CGImageSourceCreateWithData(file.bytes as CFData, nil),
                  let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                  let width = properties[kCGImagePropertyPixelWidth] as? NSNumber,
                  let height = properties[kCGImagePropertyPixelHeight] as? NSNumber,
                  width.doubleValue > 0, height.doubleValue > 0 else { return nil }
            let orientation = (properties[kCGImagePropertyOrientation] as? NSNumber)?.intValue ?? 1
            let ratio = (5...8).contains(orientation) ? height.doubleValue / width.doubleValue : width.doubleValue / height.doubleValue
            values.append(Int(min(300, max(30, (ratio * 100).rounded()))))
        }
        return values
    }

    var reference: ChatEvent.AttachmentReference {
        .init(id: ChatEvent.identifier(), name: name, mime: mime,
              size: bytes.count, sha256: Invitation.digest(bytes))
    }
}

struct ChatJumpTarget: Equatable, Identifiable {
    let id: String
    let position: Int64
    let reaction: String
}

struct ChatLine: Identifiable, Equatable {
    let event: ChatEvent
    let ordinal: Int64
    let outgoing: Bool
    let delivered: Bool
    let uploaded: Bool
    let directRoute: Bool
    let deliveryRoute: String?
    let read: Bool
    let text: String
    let edited: Bool
    let deleted: Bool
    let pinned: Bool
    let favorite: Bool
    let reactions: [String: [String]]
    let attachment: ChatEvent.AttachmentReference?
    let attachmentEventID: String
    var cancelledPositions: Set<Int> = []
    var id: String { event.id }

    var preview: String {
        if deleted { return "Сообщение удалено" }
        if let call = event.callHistory { return "\(call.title) · \(call.detail)" }
        if ChatEvent.radiogramText(text) != nil { return "Радиограмма" }
        return text.isEmpty ? (attachment?.displayName ?? "") : text
    }

    var replyReference: ChatEvent.ReplyReference {
        .init(messageId: event.messageId, author: event.origin,
              excerpt: String(decoding: (ChatEvent.radiogramText(text) ?? text).utf16.prefix(500), as: UTF16.self),
              attachmentName: attachment?.displayName ?? "")
    }
}

struct HistorySeries {
    let author: String?
    let time: Int64
    let forwarded: Bool
    let routes: [String]

    struct Mark {
        var joined = false
        var hasNext = false
        var routes: [String]
    }

    static func marks(_ rows: [HistorySeries], grouping: Bool, eachTime: Bool) -> [Mark] {
        var result: [Mark] = []
        var routes: [String] = []
        for (index, row) in rows.enumerated() {
            let previous = index > 0 ? rows[index - 1] : nil
            let joined = grouping && row.author != nil && previous?.author == row.author
                && previous?.forwarded == row.forwarded && row.time >= (previous?.time ?? 0)
                && row.time / 60_000 == (previous?.time ?? 0) / 60_000
            if !joined || eachTime { routes.removeAll(keepingCapacity: true) }
            if joined { result[index - 1].hasNext = true }
            for route in row.routes where !routes.contains(route) { routes.append(route) }
            result.append(Mark(joined: joined, routes: row.routes.isEmpty ? [] : routes))
        }
        return result
    }
}

extension ChatLine {
    var confirmedRoutes: [String] {
        if let route = deliveryRoute { return [route] }
        if directRoute { return ["webrtc"] }
        return uploaded ? ["disk"] : []
    }
}

struct GroupDeliveryPacket: Equatable {
    let id: String
    let delivered: Bool
    let uploaded: Bool
    let route: String?
}

enum GroupDeliveryProgress: String {
    case queued, directSending, diskSending, partial, uploaded, delivered

    static func evaluate(_ packets: [GroupDeliveryPacket], direct: Set<String>, disk: Set<String>) -> Self? {
        guard !packets.isEmpty else { return nil }
        if packets.allSatisfy(\.delivered) { return .delivered }
        if packets.allSatisfy({ $0.uploaded || $0.delivered }) { return .uploaded }
        if packets.allSatisfy({ $0.uploaded || $0.delivered || disk.contains($0.id) }) { return .diskSending }
        if packets.allSatisfy({ direct.contains($0.id) || $0.uploaded || $0.delivered || disk.contains($0.id) }) { return .directSending }
        if packets.contains(where: { $0.uploaded || $0.delivered }) { return .partial }
        if packets.contains(where: { disk.contains($0.id) }) { return .diskSending }
        if packets.contains(where: { direct.contains($0.id) }) { return .directSending }
        return .queued
    }
}

// Scroll geometry changes do not change the album membership.
final class ConversationTimelineCache<Message: Identifiable & Equatable> where Message.ID == String {
    private var previous: [Message]?
    private var cached: [AlbumHistoryRow<Message>] = []
    private var cachedMarks: (grouping: Bool, eachTime: Bool, values: [String: HistorySeries.Mark])?
    private var cachedCircle: (messages: [Message], id: String?)?

    func invalidateMarks() { cachedMarks = nil }

    func newestCircle(for messages: [Message], find: () -> String?) -> String? {
        if let cachedCircle, cachedCircle.messages == messages { return cachedCircle.id }
        let id = find()
        cachedCircle = (messages, id)
        return id
    }

    func marks(grouping: Bool, eachTime: Bool, build: () -> [HistorySeries]) -> [String: HistorySeries.Mark] {
        if let cachedMarks, cachedMarks.grouping == grouping, cachedMarks.eachTime == eachTime {
            return cachedMarks.values
        }
        let series = HistorySeries.marks(build(), grouping: grouping, eachTime: eachTime)
        let values = Dictionary(uniqueKeysWithValues: zip(cached.map(\.id), series))
        cachedMarks = (grouping, eachTime, values)
        return values
    }

    func rows(for messages: [Message], build: () -> [AlbumHistoryRow<Message>]) -> [AlbumHistoryRow<Message>] {
        if previous != messages {
            cached = build()
            cachedMarks = nil
            previous = messages
        }
        return cached
    }
}

struct AlbumHistoryRow<Message: Identifiable>: Identifiable where Message.ID == String {
    let id: String
    var items: [Message]

    static func grouped(_ messages: [Message], album: (Message) -> String?, position: (Message) -> Int64) -> [Self] {
        var rows: [Self] = []
        var indexes: [String: Int] = [:]
        for message in messages {
            if let key = album(message) {
                if let index = indexes[key] { rows[index].items.append(message) }
                else {
                    indexes[key] = rows.count
                    rows.append(.init(id: key, items: [message]))
                }
            } else { rows.append(.init(id: message.id, items: [message])) }
        }
        for index in indexes.values {
            rows[index].items = rows[index].items.enumerated().sorted {
                let left = position($0.element), right = position($1.element)
                return left == right ? $0.offset < $1.offset : left < right
            }.map(\.element)
        }
        return rows
    }
}

extension ChatLine {
    var albumKey: String? {
        guard !event.albumId.isEmpty, (attachment ?? event.attachment)?.isAlbumPhoto == true else { return nil }
        return event.chatId + "/" + event.origin + "/album/" + event.albumId + "/" + String(event.forwarded)
    }
}

extension GroupMessage {
    var albumKey: String? {
        guard let album = line.album, line.attachment?.isAlbumPhoto == true else { return nil }
        return line.author + "/album/" + album.id
    }
}

private final class CachedChatPayload<Value> {
    let encrypted: Data
    let value: Value

    init(_ encrypted: Data, _ value: Value) {
        self.encrypted = encrypted
        self.value = value
    }
}

@MainActor
final class ChatStore {
    var onCancelTransfer: ((String) -> Void)?
    private var cancelledTransfers = Set<String>()
    nonisolated static let savedPeer = "saved"
    var onGroupNotification: ((GroupNotification) -> Void)?
    private let context: ModelContext
    private var knownGroupRoutes = Set<String>()
    private let key: SymmetricKey
    private let eventCache = NSCache<NSString, CachedChatPayload<ChatEvent>>()
    private let groupMessageCache = NSCache<NSString, CachedChatPayload<GroupMessage>>()
    #if os(iOS)
    private lazy var previewReader = AttachmentPreviewReader(container: context.container, key: key)
    #endif
    private let encoder: JSONEncoder = {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        return encoder
    }()

    init(context: ModelContext, key: SymmetricKey) {
        self.context = context
        self.key = key
        eventCache.countLimit = 350
        eventCache.totalCostLimit = 2 * 1024 * 1024
        groupMessageCache.countLimit = 350
        groupMessageCache.totalCostLimit = 2 * 1024 * 1024
    }

    convenience init(container: ModelContainer) throws {
        let context = ModelContext(container)
        context.autosaveEnabled = false
        let key = try ProfileKey.loadOrCreate("chat-at-rest-v1") {
            SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        }
        self.init(context: context, key: SymmetricKey(data: key))
    }

    func page(peer: String, before: Int64 = .max, count: Int = 50) throws -> [ChatLine] {
        try migrateTimeline(peer)
        var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.visible && !($0.hidden ?? false) && $0.ordinal < before
        }, sortBy: [SortDescriptor(\.ordinal, order: .reverse)])
        query.fetchLimit = count
        return try project(context.fetch(query), peer: peer)
    }

    func resolveBookmark(peer: String, _ bookmark: ConversationResume.Bookmark) throws -> ConversationResume.Bookmark {
        try migrateTimeline(peer)
        guard let row = try record(bookmark.message), row.peer == peer, row.visible, row.hidden != true else { return bookmark }
        return .init(message: bookmark.message, position: row.ordinal, viewportOffset: bookmark.viewportOffset)
    }

    func pinned(peer: String) throws -> [ChatLine] {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.visible && $0.pinned == true && !($0.hidden ?? false)
        }, sortBy: [SortDescriptor(\.ordinal, order: .reverse)])
        return try project(context.fetch(query), peer: peer).filter { !$0.deleted }
    }

    func favorites(peer: String) throws -> [ChatLine] {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.visible && $0.favorite == true && !($0.hidden ?? false)
        }, sortBy: [SortDescriptor(\.ordinal, order: .reverse)])
        return try project(context.fetch(query), peer: peer).filter { !$0.deleted }
    }

    func search(peer: String, text: String, limit: Int = 100) async throws -> [ChatLine] {
        var before = Int64.max
        var results: [ChatLine] = []
        while results.count < limit {
            try Task.checkCancellation()
            let batch = try page(peer: peer, before: before, count: 100)
            guard let last = batch.last else { break }
            results += batch.filter { !$0.deleted && $0.preview.localizedCaseInsensitiveContains(text) }
            before = last.ordinal
            await Task.yield()
        }
        return Array(results.prefix(limit))
    }

    func hasWorkOnLock() throws -> Bool {
        var outgoing = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.pending })
        outgoing.fetchLimit = 1
        if try !context.fetch(outgoing).isEmpty { return true }
        var receipts = FetchDescriptor<DiskReceipt>(predicate: #Predicate { $0.pending })
        receipts.fetchLimit = 1
        return try !context.fetch(receipts).isEmpty
    }

    func pendingPeers() throws -> Set<String> {
        var query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.pending })
        query.propertiesToFetch = [\.peer]
        return Set(try context.fetch(query).map(\.peer))
    }

    func pendingCount() throws -> Int {
        try context.fetchCount(FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.pending }))
    }

    private func unreadRecords(peer: String) throws -> [ChatRecord] {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.visible && !$0.outgoing && !$0.read && !($0.hidden ?? false)
        }, sortBy: [SortDescriptor(\.ordinal)])
        let rows = try context.fetch(query)
        guard !rows.isEmpty else { return [] }
        // A deletion can precede its original message or come from an older client.
        let deleted = Set(try changes(peer: peer, messageIDs: rows.map(\.messageID))
            .filter { $0.kind == "DELETE" && $0.origin == peer }.map(\.messageId))
        return rows.filter { !deleted.contains($0.messageID) }
    }

    func unread(peer: String) throws -> Int {
        try unreadRecords(peer: peer).count
    }

    func unreadTargets(peer: String) throws -> [ChatJumpTarget] {
        try unreadRecords(peer: peer).map {
            .init(id: $0.eventID, position: $0.ordinal, reaction: "")
        }
    }

    func nextUnread(peer: String) throws -> ChatJumpTarget? {
        try unreadTargets(peer: peer).first
    }

    func unseenReactionTargets(peer: String) throws -> [ChatJumpTarget] {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.unseenReaction == true
        }, sortBy: [SortDescriptor(\.ordinal)])
        return try context.fetch(query).compactMap { row in
            guard let target = try messages(peer: peer, messageID: row.messageID, outgoing: true)
                .first(where: { $0.visible && $0.hidden != true }) else { return nil }
            return ChatJumpTarget(id: target.eventID, position: target.ordinal, reaction: row.eventID)
        }
    }

    func seeReactions(peer: String, message: String) throws -> Bool {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.messageID == message && $0.unseenReaction == true
        })
        let rows = try context.fetch(query)
        guard !rows.isEmpty else { return false }
        try transaction { for row in rows { row.unseenReaction = false } }
        return true
    }

    private func registerReaction(_ event: ChatEvent, peer: String, own: String) throws {
        guard event.targetAuthor == own, event.origin != own,
              let target = try messages(peer: peer, messageID: event.messageId, outgoing: true)
                .first(where: { $0.visible && $0.hidden != true }),
              target.eventID != event.id else { return }
        let controls = try changes(peer: peer, messageIDs: [event.messageId])
        let reactions = controls.filter { $0.kind == "REACTION" && $0.origin == event.origin && $0.targetAuthor == own }
        guard newest(reactions)?.id == event.id,
              !controls.contains(where: { $0.kind == "DELETE" && $0.origin == own }) else { return }
        let previous = Set(newest(reactions.filter { $0.id != event.id })?.selectedReactions ?? [])
        let current = Set(event.selectedReactions)
        let oldRows = try messages(peer: peer, messageID: event.messageId, outgoing: false)
            .filter { $0.unseenReaction == true }
        for row in oldRows { row.unseenReaction = false }
        if !current.subtracting(previous).isEmpty || (!oldRows.isEmpty && !current.intersection(previous).isEmpty) {
            try record(event.id)?.unseenReaction = true
        }
    }

    func importSavedNotes(own: String) throws -> Int {
        let legacy = try context.fetch(FetchDescriptor<SavedMessage>(sortBy: [SortDescriptor(\.date)]))
        guard !legacy.isEmpty else { return 0 }
        try transaction {
            for note in legacy {
                let event = ChatEvent(peer: Self.savedPeer, own: own, text: note.text,
                                      messageId: ChatEvent.identifier(), kind: "MESSAGE", revision: 0, date: note.date)
                try insert(event, peer: Self.savedPeer, outgoing: true)
                context.delete(note)
            }
        }
        return legacy.count
    }

    func recordCall(_ log: CallHistoryEntry, id: String, peer: String, own: String, at date: Date) throws {
        guard try messages(peer: peer, messageID: id, outgoing: !log.incoming).isEmpty else { return }
        let event = ChatEvent(peer: peer, own: log.incoming ? peer : own, text: "", messageId: id,
                              kind: "CALL_LOCAL", revision: 0, date: date, callHistory: log)
        try transaction { try insert(event, peer: peer, outgoing: !log.incoming) }
    }

    func queue(_ event: ChatEvent, file: Data? = nil) throws {
        try transaction {
            try event.validate(from: event.origin, to: event.chatId)
            try insert(event, peer: event.chatId, outgoing: true, file: file)
        }
    }

    func queueBatch(_ batch: [(ChatEvent, Data?)]) throws {
        try transaction {
            for (event, file) in batch {
                try event.validate(from: event.origin, to: event.chatId)
                try insert(event, peer: event.chatId, outgoing: true, file: file)
            }
        }
    }

    func hideMessages(_ lines: [ChatLine]) throws {
        try transaction {
            for line in lines { if let row = try record(line.id) { row.hidden = true } }
        }
    }

    func deleteMessages(_ lines: [ChatLine], own: String) throws {
        try transaction {
            for line in lines {
                guard line.outgoing, !line.deleted, line.event.callHistory == nil, line.event.origin == own,
                      let row = try record(line.id) else { throw ImportError.invalid }
                let revision = try changes(peer: row.peer, messageIDs: [line.event.messageId])
                    .filter { $0.origin == own && ["EDIT", "DELETE"].contains($0.kind) }
                    .map(\.revision).max() ?? 0
                let cancel = row.pending ? line.event.photoPlan.map {
                    AlbumCancellation(album: line.event.albumId, position: $0.position).encoded
                } : nil
                let event = ChatEvent(peer: row.peer, own: own, text: "", messageId: line.event.messageId,
                                      kind: "DELETE", revision: cancel == nil ? revision + 1 : 1,
                                      targetAuthor: cancel ?? "", forwarded: line.event.forwarded)
                try event.validate(from: own, to: row.peer)
                try insert(event, peer: row.peer, outgoing: true)
                row.hidden = true
            }
        }
    }

    func albumPhoto(_ id: String) throws -> ChatLine? {
        guard let row = try record(id), row.hidden != true else { return nil }
        return try project([row], peer: row.peer).first
    }

    func reactToAlbum(_ ids: [String], own: String, emoji: String) throws {
        let items = try ids.compactMap { try albumPhoto($0) }.filter { !$0.deleted }
        let changes = AlbumReactions.targets(items, emoji: emoji) { $0.reactions[own]?.contains(emoji) == true }
        try queueBatch(changes.map { (try reactionEvent($0, own: own, text: emoji), nil) })
    }

    private func reactionEvent(_ line: ChatLine, own: String, text: String) throws -> ChatEvent {
        guard let row = try record(line.id), !line.deleted, ChatEvent.reactions.contains(text) else { throw ImportError.invalid }
        let base = line.event
        let previous = try changes(peer: row.peer, messageIDs: [base.messageId])
        let last = newest(previous.filter { $0.kind == "REACTION" && $0.origin == own && $0.targetAuthor == base.origin })
        var emojis = last?.selectedReactions ?? []
        if let index = emojis.firstIndex(of: text) { emojis.remove(at: index) }
        else { emojis.append(text) }
        return ChatEvent(peer: row.peer, own: own, text: emojis.last ?? "", messageId: base.messageId,
                         kind: "REACTION", revision: (last?.revision ?? 0) + 1, targetAuthor: base.origin,
                         quote: emojis.count > 1 ? emojis.joined(separator: " ") : "")
    }

    func mutate(_ line: ChatLine, own: String, kind: String, text: String, file: OutgoingFile? = nil) throws {
        guard !line.deleted, line.event.callHistory == nil, let row = try record(line.id) else { throw ImportError.invalid }
        let base = line.event
        if kind == "REACTION" {
            try queue(reactionEvent(line, own: own, text: text))
        } else {
            let previous = try changes(peer: row.peer, messageIDs: [base.messageId])
            guard base.origin == own, ["EDIT", "DELETE"].contains(kind),
                  kind == "DELETE" || !text.isEmpty || line.attachment != nil || file != nil,
                  kind == "EDIT" || file == nil else { throw ImportError.invalid }
            let last = newest(previous.filter { $0.origin == own && ["EDIT", "DELETE"].contains($0.kind) })
            let cancel = kind == "DELETE" && row.pending ? base.photoPlan.map {
                AlbumCancellation(album: base.albumId, position: $0.position).encoded
            } : nil
            let event = ChatEvent(peer: row.peer, own: own, text: text, messageId: base.messageId,
                                  kind: kind, revision: cancel == nil ? (last?.revision ?? 0) + 1 : 1,
                                  targetAuthor: cancel ?? "", forwarded: base.forwarded, attachment: file?.reference)
            if kind == "DELETE" {
                try transaction { try insert(event, peer: row.peer, outgoing: true); row.hidden = true }
            } else { try queue(event, file: file?.bytes) }
        }
    }

    func setPinned(_ line: ChatLine, _ pinned: Bool) throws {
        guard let row = try record(line.id) else { return }
        try transaction { row.pinned = pinned }
    }

    func setFavorite(_ line: ChatLine, _ favorite: Bool) throws {
        guard let row = try record(line.id) else { return }
        try transaction { row.favorite = favorite }
    }

    func hide(_ line: ChatLine) throws {
        guard let row = try record(line.id) else { return }
        try transaction { row.hidden = true }
    }

    func attachment(eventID: String, usePreviewCache: Bool = true) throws -> Data? {
        guard let row = try record(eventID) else { return nil }
        func decrypt() throws -> Data? {
            guard let encrypted = row.encryptedAttachment else {
                #if os(iOS)
                if let hash = row.archivedAttachmentHash, let reference = try decode(row).attachment, reference.sha256 == hash {
                    return try AttachmentVaultCoordinator.shared.localRecovered(reference)
                }
                #endif
                return nil
            }
            let bytes = try AES.GCM.open(.init(combined: encrypted), using: key, authenticating: attachmentContext(eventID))
            if usePreviewCache { touchVaultAttachment(row) }
            return bytes
        }
        #if os(iOS)
        if usePreviewCache, MediaPreviewCache.keepsDecryptedAttachments, let reference = try decode(row).attachment {
            return try MediaPreviewCache.attachmentBytes(reference, load: decrypt)
        }
        #endif
        return try decrypt()
    }

    #if os(iOS)
    func attachmentForPreview(eventID: String, reference: ChatEvent.AttachmentReference) async throws -> Data? {
        if let bytes = try await previewReader.read(eventID: eventID, reference: reference) {
            if let row = try record(eventID) { touchVaultAttachment(row) }
            return bytes
        }
        guard let row = try record(eventID), row.archivedAttachmentHash == reference.sha256,
              try decode(row).attachment == reference else { return nil }
        return try await AttachmentVaultCoordinator.shared.restore(reference)
    }

    func attachmentForPreview(eventID: String) async throws -> Data? {
        guard let row = try record(eventID), let reference = try decode(row).attachment else { return nil }
        return try await attachmentForPreview(eventID: eventID, reference: reference)
    }
    #endif

    private func touchVaultAttachment(_ row: ChatRecord) {
        guard row.encryptedAttachment != nil, Date().timeIntervalSince(row.attachmentAccessedAt ?? .distantPast) >= 300 else { return }
        try? transaction { row.attachmentAccessedAt = .now }
    }

    // Snapshot only the known attachment-bearing records. Projection preserves the newest edit,
    // hidden/deleted messages, group packet references and delivery state.
    func attachmentVaultPlan() throws -> AttachmentVaultPlan {
        let local = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.encryptedAttachment != nil }))
        let archived = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.archivedAttachmentHash != nil || $0.attachmentUnreferencedSince != nil }))
        let localIDs = Set(local.map(\.eventID))
        var rowsByID = [String: ChatRecord]()
        for row in local {
            guard rowsByID.updateValue(row, forKey: row.eventID) == nil else {
                throw HistoryReadFailure(stage: "local-index", reason: "duplicate-ID")
            }
        }
        for row in archived { rowsByID[row.eventID] = row }
        var candidates: [AttachmentVaultCandidate] = []
        var byID: [String: ChatEvent.AttachmentReference] = [:]
        var directMessages: [String: Set<String>] = [:]
        var groupAttachmentHashes = Set<String>()
        var projectedGroupHashes = Set<String>()
        var referenced = Set<String>()
        var protected = Set<String>()
        let groups = try self.groups()
        let knownGroups = Set(groups.map(\.id))
        for row in rowsByID.values {
            let event = try decode(row)
            guard let ref = event.attachment else { continue }
            byID[row.eventID] = ref
            let date = row.attachmentAccessedAt ?? Date(timeIntervalSince1970: Double(event.timestamp) / 1000)
            candidates.append(.init(eventID: row.eventID, reference: ref, local: localIDs.contains(row.eventID), lastAccess: date))
            if row.outgoing && row.peer != Self.savedPeer && (row.pending || !row.delivered) {
                protected.insert(ref.sha256)
                referenced.insert(ref.sha256)
            }
            if let group = row.wireGroup {
                groupAttachmentHashes.insert(ref.sha256)
                if !knownGroups.contains(group) || (try? GroupWire.parse(event.text).op).map({ ["avatar", "wallpaper"].contains($0) }) == true {
                    protected.insert(ref.sha256)
                    referenced.insert(ref.sha256)
                }
            } else {
                directMessages[row.peer, default: []].insert(row.messageID)
            }
        }
        for (peer, ids) in directMessages {
            let ids = Array(ids)
            for offset in stride(from: 0, to: ids.count, by: 300) {
                let batch = Array(ids[offset..<min(ids.count, offset + 300)])
                let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                    $0.peer == peer && $0.visible && !($0.hidden ?? false) && batch.contains($0.messageID)
                })
                for line in try project(context.fetch(query), peer: peer) where !line.deleted {
                    if let ref = line.attachment {
                        referenced.insert(ref.sha256)
                        if line.pinned || line.favorite { protected.insert(ref.sha256) }
                    }
                }
            }
        }
        for group in groups {
            for packet in [group.avatarEvent, group.wallpaperEvent].compactMap({ $0 }) {
                if let ref = byID[packet] { projectedGroupHashes.insert(ref.sha256); referenced.insert(ref.sha256); protected.insert(ref.sha256) }
            }
        }
        for record in try context.fetch(FetchDescriptor<LocalGroupMessageRecord>()) {
            let line = try decodeGroupMessage(record)
            guard let ref = line.line.attachment else { continue }
            projectedGroupHashes.insert(ref.sha256)
            if !line.hidden && !line.deleted { referenced.insert(ref.sha256) }
            if line.pending || line.pinned {
                referenced.insert(ref.sha256); protected.insert(ref.sha256)
            }
        }
        // Preserve unresolved group packets (e.g. delivery before the roster or a later replay).
        protected.formUnion(groupAttachmentHashes.subtracting(projectedGroupHashes))
        return AttachmentVaultPlan(candidates: candidates, referenced: referenced, protected: protected)
    }

    func reclaimUnusedVaultOriginals(now: Date, minimumAge: Int64? = AttachmentVaultPolicy.grace) throws -> Int64 {
        let plan = try attachmentVaultPlan()
        let cutoff = minimumAge.map { now.addingTimeInterval(-Double(max($0, AttachmentVaultPolicy.grace)) / 1000) }
        var freed: Int64 = 0
        // The grace period begins when the local attachment is first observed without any live reference.
        try transaction {
            for candidate in plan.candidates {
                guard let row = try record(candidate.eventID) else { continue }
                let hash = candidate.reference.sha256
                if plan.referenced.contains(hash) || plan.protected.contains(hash) {
                    if row.attachmentUnreferencedSince != nil { row.attachmentUnreferencedSince = nil }
                } else if let cutoff, let date = row.attachmentUnreferencedSince, date <= cutoff,
                          let encrypted = row.encryptedAttachment,
                          row.peer == Self.savedPeer || !row.outgoing || row.delivered && !row.pending {
                    row.encryptedAttachment = nil
                    freed += Int64(encrypted.count)
                } else if row.attachmentUnreferencedSince == nil { row.attachmentUnreferencedSince = now }
            }
        }
        return freed
    }

    // Emergency removal keeps delivery metadata and journals the sender's cloud packet in the same transaction.
    // It never deletes unread, pinned, favourite, saved or undelivered content.
    func reclaimEmergencyAttachments(requiredBytes: Int64, now: Date) throws -> Int64 {
        guard requiredBytes > 0 else { return 0 }
        let plan = try attachmentVaultPlan()
        let candidates = plan.candidates.filter(\.local).sorted {
            let leftUnused = !plan.referenced.contains($0.reference.sha256)
            let rightUnused = !plan.referenced.contains($1.reference.sha256)
            if leftUnused != rightUnused { return leftUnused }
            return $0.lastAccess < $1.lastAccess
        }
        var freed: Int64 = 0
        var handled = Set<String>()
        try transaction {
            func reclaim(_ row: ChatRecord) {
                if let encrypted = row.encryptedAttachment {
                    freed += Int64(encrypted.count)
                    row.encryptedAttachment = nil
                }
                row.attachmentUnreferencedSince = row.attachmentUnreferencedSince ?? now
                if row.outgoing && row.delivered && !row.pending && row.attempt > 0 { row.emergencyPruned = true }
            }
            for candidate in candidates {
                if freed >= requiredBytes { break }
                guard let row = try record(candidate.eventID), row.encryptedAttachment != nil,
                      row.peer != Self.savedPeer, !plan.protected.contains(candidate.reference.sha256),
                      !row.outgoing || row.delivered && !row.pending else { continue }
                if !plan.referenced.contains(candidate.reference.sha256) {
                    reclaim(row)
                    continue
                }
                if let group = row.wireGroup {
                    let event = try decode(row)
                    let wire = try GroupWire.parse(event.text)
                    guard let id = wire.line?.id ?? (wire.op == "say" ? GroupWire.lineID(sender: event.origin, packet: event.id) : nil),
                          let groupRow = try groupMessageRecord(group, id), groupRow.unread != true,
                          var line = try groupMessage(group, id), !line.hidden, !line.deleted, !line.pending, !line.pinned,
                          line.line.attachment?.sha256 == candidate.reference.sha256 else { continue }
                    let groupKey = group + ":" + id
                    guard !handled.contains(groupKey) else { continue }
                    let packets = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.wireGroup == group }))
                    let related = try packets.filter { packet in
                        let packetEvent = try decode(packet)
                        guard packetEvent.attachment != nil, let operation = try? GroupWire.parse(packetEvent.text) else { return false }
                        return operation.line?.id == id || (operation.op == "say" && GroupWire.lineID(sender: packetEvent.origin, packet: packetEvent.id) == id)
                    }
                    guard related.contains(where: { $0.eventID == row.eventID }),
                          related.allSatisfy({ !$0.outgoing || $0.delivered && !$0.pending }) else { continue }
                    handled.insert(groupKey)
                    line.hidden = true
                    try saveGroupMessage(line, in: group)
                    for packet in related { reclaim(packet) }
                } else {
                    let base = try messages(peer: row.peer, messageID: row.messageID, outgoing: row.outgoing)
                    guard let baseRow = base.first, baseRow.hidden != true, baseRow.pinned != true, baseRow.favorite != true,
                          baseRow.outgoing ? baseRow.delivered && !baseRow.pending : baseRow.read,
                          let line = try project([baseRow], peer: row.peer).first, !line.deleted, line.attachmentEventID == row.eventID else { continue }
                    let key = baseRow.peer + ":" + baseRow.messageID
                    guard !handled.contains(key) else { continue }
                    let peer = row.peer, messageID = row.messageID, outgoing = row.outgoing
                    let packets = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate {
                        $0.peer == peer && $0.messageID == messageID && $0.outgoing == outgoing
                    }))
                    let related = try packets.filter { try decode($0).attachment != nil }
                    guard related.allSatisfy({ !$0.outgoing || $0.delivered && !$0.pending }) else { continue }
                    handled.insert(key)
                    baseRow.hidden = true
                    for packet in related { reclaim(packet) }
                }
            }
        }
        return freed
    }

    #if os(iOS)
    func prepareEmergencyStorage(requiredBytes: Int64, incomingBytes: Int64, force: Bool = false,
                                 unusedAlreadyChecked: Bool = false) throws -> Int64 {
        guard requiredBytes > 0 else { return 0 }
        let policy = EmergencyAttachmentCleanupPolicy.current
        guard policy.enabled else { return 0 }
        let initialFree = EmergencyAttachmentCleanupPolicy.volumeFree()
        let before = MediaPreviewCache.temporaryBytes()
        try? MediaPreviewCache.clear(keepGIFs: true)
        let cacheFreed = max(0, before - MediaPreviewCache.temporaryBytes())
        let unusedFreed = unusedAlreadyChecked ? 0
            : try reclaimUnusedVaultOriginals(now: .now, minimumAge: AttachmentVaultPolicy.grace)
        let safeFreed = cacheFreed + unusedFreed
        let free = EmergencyAttachmentCleanupPolicy.volumeFree() ?? initialFree.map { $0 + safeFreed }
        let remaining = free.map {
            policy.criticalReclaim(free: $0, incoming: incomingBytes)
        } ?? 0
        let need = force ? max(remaining, max(0, requiredBytes - safeFreed)) : remaining
        let freed = safeFreed + (try reclaimEmergencyAttachments(requiredBytes: need, now: .now))
        AttachmentVaultCoordinator.shared.noteEmergencyReclaim(bytes: freed)
        return freed
    }

    #endif

    func evictVaultAttachments(hash: String, record confirmed: AttachmentArchiveRecord) throws -> Int64 {
        guard confirmed.verified, confirmed.sha256 == hash else { throw AttachmentVaultError.missingReference }
        let plan = try attachmentVaultPlan()
        guard !plan.protected.contains(hash), plan.referenced.contains(hash) else { return 0 }
        let ids = plan.candidates.filter { $0.local && $0.reference.sha256 == hash }.map(\.eventID)
        var freed: Int64 = 0
        try transaction {
            for id in ids {
                guard let row = try self.record(id), let file = try decode(row).attachment,
                      file.sha256 == hash, file.size == confirmed.size, let encrypted = row.encryptedAttachment,
                      (row.peer == Self.savedPeer || !row.outgoing || row.delivered && !row.pending) else { continue }
                row.archivedAttachmentHash = hash
                row.encryptedAttachment = nil
                freed += Int64(encrypted.count)
            }
        }
        return freed
    }

    func exportHistory(peer: String) throws -> String {
        var before = Int64.max
        var result: [String] = []
        while true {
            let batch = try page(peer: peer, before: before, count: 100)
            guard let last = batch.last else { break }
            result += batch.map { line in
                let date = Date(timeIntervalSince1970: Double(line.event.timestamp) / 1000).formatted()
                return "[\(date)] \(line.outgoing ? "Я" : "Собеседник"): \(line.preview)"
            }
            before = last.ordinal
        }
        return result.reversed().joined(separator: "\n")
    }

    private func cancelledPhotos(_ scope: String) throws -> Set<Int> {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.photoScope == scope && !$0.visible })
        return Set(try context.fetch(query).compactMap { try decode($0).photoCancellation?.position })
    }

    private func project(_ rows: [ChatRecord], peer: String) throws -> [ChatLine] {
        let controls = Dictionary(grouping: try changes(peer: peer, messageIDs: rows.map(\.messageID)),
                                  by: \.messageId)
        var cancellations: [String: Set<Int>] = [:]
        return try rows.map { row in
            let event = try decode(row)
            if let scope = row.photoScope, cancellations[scope] == nil {
                cancellations[scope] = try cancelledPhotos(scope)
            }
            let events = event.callHistory == nil ? (controls[event.messageId] ?? []) : []
            let edits = events.filter { $0.origin == event.origin && $0.kind == "EDIT" }
            let edit = newest(edits)
            let replacement = newest(edits.filter { $0.attachment != nil })
            let reactions = Dictionary(grouping: events.filter {
                $0.kind == "REACTION" && $0.targetAuthor == event.origin
            }, by: \.origin).compactMapValues { entries in
                let emojis = newest(entries)?.selectedReactions ?? []
                return emojis.isEmpty ? nil : emojis
            }
            let deleted = events.contains { $0.kind == "DELETE" && $0.origin == event.origin }
            return ChatLine(event: event, ordinal: row.ordinal, outgoing: row.outgoing, delivered: row.delivered,
                            uploaded: row.attempt > 0, directRoute: row.directRoute == true, deliveryRoute: row.deliveryRoute, read: row.read, text: edit?.text ?? event.text, edited: edit != nil, deleted: deleted,
                            pinned: row.pinned == true, favorite: row.favorite == true, reactions: reactions,
                            attachment: replacement?.attachment ?? event.attachment,
                            attachmentEventID: replacement?.id ?? event.id,
                            cancelledPositions: row.photoScope.flatMap { cancellations[$0] } ?? [])
        }
    }

    private func newest(_ events: [ChatEvent]) -> ChatEvent? {
        events.max { ($0.revision, $0.id) < ($1.revision, $1.id) }
    }

    private func changes(peer: String, messageIDs: [String]) throws -> [ChatEvent] {
        guard !messageIDs.isEmpty else { return [] }
        var events: [ChatEvent] = []
        for offset in stride(from: 0, to: messageIDs.count, by: 300) {
            let batch = Array(messageIDs[offset..<min(messageIDs.count, offset + 300)])
            let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                $0.peer == peer && !$0.visible && batch.contains($0.messageID)
            })
            events += try context.fetch(query).map(decode)
        }
        return events
    }

    func markRead(_ line: ChatLine, own: String, report: Bool = true) throws {
        guard !line.outgoing, let row = try record(line.id), !row.read else { return }
        try transaction {
            if report, line.event.callHistory == nil {
                let event = ChatEvent(peer: row.peer, own: own, text: "", reading: row.messageID)
                try insert(event, peer: row.peer, outgoing: true)
            }
            row.read = true
        }
    }

    func markVisibleHistory(_ lines: [ChatLine], peer: String, own: String?, report: Bool) throws -> Bool {
        let reactions = lines.filter(\.outgoing).map(\.event.messageId)
        let reactionQuery = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.unseenReaction == true && reactions.contains($0.messageID)
        })
        let unseen = reactions.isEmpty ? [] : try context.fetch(reactionQuery)
        var incomingIDs = Set<String>()
        let incoming = lines.filter { line in
            !line.outgoing && !line.read && !line.deleted && incomingIDs.insert(line.id).inserted
        }
        let unread = try incoming.compactMap { line -> (ChatRecord, Bool)? in
            guard let row = try record(line.id), row.peer == peer, !row.outgoing, !row.read else { return nil }
            return (row, line.event.callHistory == nil)
        }
        guard !unread.isEmpty || !unseen.isEmpty else { return false }
        // Persist local visibility and enqueue optional receipts without waiting for any transport.
        try transaction {
            for (row, shouldReport) in unread {
                if report, shouldReport, let own {
                    let event = ChatEvent(peer: peer, own: own, text: "", reading: row.messageID)
                    try insert(event, peer: peer, outgoing: true)
                }
                row.read = true
            }
            for row in unseen { row.unseenReaction = false }
        }
        return true
    }

    @discardableResult
    func importPacket(_ payload: CloudPayload, peer: String, own: String, marker: String?,
                      groupScope: Set<String>? = nil, route: String = "webrtc", onMessage: (ChatEvent) -> Void = { _ in }) throws -> [String] {
        if let marker, try hasReceipt(marker) { return [] }
        #if os(iOS)
        let emergency = EmergencyAttachmentCleanupPolicy.current
        let incomingPackets = payload.events.filter { packet in
            guard let event = packet.event, (try? event.validate(from: peer, to: own)) != nil,
                  (try? record(event.id)) == nil else { return false }
            if let groupScope {
                guard event.kind == "GROUP", let wire = try? GroupWire.parse(event.text), groupScope.contains(wire.group) else { return false }
            }
            return event.kind == "MESSAGE" || event.kind == "EDIT" || event.kind == "GROUP"
        }
        let incomingBytes = incomingPackets.reduce(Int64(0)) { $0 + Int64($1.event?.attachment?.size ?? 0) }
        func validIncomingBytes() -> Int64? {
            var bytes: Int64 = 0
            var valid = false
            for packet in incomingPackets {
                if let ref = packet.event?.attachment {
                    guard let encoded = packet.data, encoded.utf8.count <= ChatEvent.maxAttachment * 4 / 3 + 8,
                          let data = Data(base64Encoded: encoded), data.count == ref.size, Invitation.digest(data) == ref.sha256 else { continue }
                    bytes += Int64(data.count)
                } else if packet.data != nil { continue }
                valid = true
            }
            return valid ? bytes : nil
        }
        if emergency.enabled, !incomingPackets.isEmpty, let free = EmergencyAttachmentCleanupPolicy.volumeFree(),
           emergency.criticalReclaim(free: free, incoming: incomingBytes) > 0, let validBytes = validIncomingBytes() {
            let required = emergency.criticalReclaim(free: free, incoming: validBytes)
            if required > 0 { _ = try? prepareEmergencyStorage(requiredBytes: required, incomingBytes: validBytes) }
        }
        do {
            return try importPacketOnce(payload, peer: peer, own: own, marker: marker, groupScope: groupScope, route: route, onMessage: onMessage)
        } catch {
            let storageFailure = EmergencyAttachmentCleanupPolicy.isOutOfSpace(error)
                || EmergencyAttachmentCleanupPolicy.volumeFree().map { $0 < incomingBytes + 1_048_576 } == true
            guard emergency.enabled, storageFailure, let bytes = validIncomingBytes() else { throw error }
            let freed = try prepareEmergencyStorage(requiredBytes: max(1, bytes + 1_048_576), incomingBytes: bytes, force: true)
            guard freed > 0 else { throw error }
            return try importPacketOnce(payload, peer: peer, own: own, marker: marker, groupScope: groupScope, route: route, onMessage: onMessage)
        }
        #else
        return try importPacketOnce(payload, peer: peer, own: own, marker: marker, groupScope: groupScope, route: route, onMessage: onMessage)
        #endif
    }

    enum DirectAttachmentStart {
        case receive, alreadyStored, reject
    }

    func directAttachmentStart(peer: String, eventID: String, size: Int) throws -> DirectAttachmentStart {
        guard ChatEvent.validID(eventID), (1...CloudCrypto.maxEnvelope).contains(size) else { return .reject }
        guard let previous = try record(eventID) else { return .receive }
        guard previous.peer == peer, !previous.outgoing else { return .reject }
        let event = try decode(previous)
        guard event.attachment != nil, ["MESSAGE", "EDIT"].contains(event.kind) else { return .reject }
        return .alreadyStored
    }

    func isNewGroupAttachment(_ wire: GroupWire, peer: String, eventID: String) throws -> Bool {
        guard let line = wire.line, line.author == peer, let file = line.attachment,
              line.album == nil, wire.albumPart(file: file) == nil,
              try record(eventID) == nil, try groupMessage(wire.group, line.id) == nil else { return false }
        return try groupReadState(wire.group, message: GroupMessage(line: line)) == nil
    }

    func hasStoredEvent(_ event: ChatEvent, from peer: String) throws -> Bool {
        guard let previous = try record(event.id), previous.peer == peer, !previous.outgoing else { return false }
        return try plaintext(previous) == encoder.encode(event)
    }

    private func importPacketOnce(_ payload: CloudPayload, peer: String, own: String, marker: String?,
                                  groupScope: Set<String>?, route: String, onMessage: (ChatEvent) -> Void) throws -> [String] {
        if let marker, try hasReceipt(marker) { return [] }
        var accepted: [String] = []
        var newMessages: [ChatEvent] = []
        var attachments: [(String, ChatJumpTarget)] = []
        var groupNotifications: [GroupNotification] = []
        try transaction {
            for id in payload.acknowledgements {
                guard let row = try record(id), row.peer == peer, row.outgoing, row.pending || row.delivered,
                      groupScope.map({ scope in row.wireGroup.map(scope.contains) ?? false }) ?? true else { continue }
                if !row.delivered, row.deliveryRoute == nil {
                    let direct = marker == nil && row.attempt == 0
                    row.directRoute = direct
                    row.deliveryRoute = direct ? route : "disk"
                }
                row.delivered = true
                row.pending = false
                try updateMeshDelivery(row)
            }
            for packet in payload.events {
                guard let event = packet.event else { continue }
                if let groupScope {
                    guard event.kind == "GROUP", let wire = try? GroupWire.parse(event.text),
                          groupScope.contains(wire.group) else { continue }
                }
                do { try event.validate(from: peer, to: own) }
                catch is ImportError { continue }
                if let mesh = event.meshWire, !(try acceptsMesh(mesh, from: peer, own: own, attachment: event.attachment)) { continue }
                if let previous = try record(event.id) {
                    let bytes = try encoder.encode(event)
                    guard previous.peer == peer, !previous.outgoing, try plaintext(previous) == bytes else {
                        continue
                    }
                    if let wire = event.meshWire, wire.op == "meshLine", let line = wire.line,
                       try groupMessage(wire.group, line.id) == nil {
                        try applyGroupPacket(event, sender: peer, own: own, personName: packet.name, file: nil)
                        if var restored = try groupMessage(wire.group, line.id) {
                            let read = try groupReadState(wire.group, message: restored)
                            restored.deliveryRoutes = read?.routes ?? [previous.deliveryRoute ?? (previous.directRoute == true ? "webrtc" : "disk")]
                            try saveGroupMessage(restored, in: wire.group)
                            try groupMessageRecord(wire.group, line.id)?.unread = read == nil
                        }
                    }
                } else {
                    let file: Data?
                    if let ref = event.attachment {
                        guard let encoded = packet.data, encoded.utf8.count <= ChatEvent.maxAttachment * 4 / 3 + 8,
                              let bytes = Data(base64Encoded: encoded), bytes.count == ref.size,
                              Invitation.digest(bytes) == ref.sha256 else { throw ImportError.transport }
                        file = bytes
                    } else {
                        guard packet.data == nil else { continue }
                        file = nil
                    }
                    let inserted = try insert(event, peer: peer, outgoing: false, file: file, direct: marker == nil, route: route)
                    if event.kind == "MESSAGE" {
                        let deleted = try changes(peer: peer, messageIDs: [event.messageId])
                            .contains { $0.kind == "DELETE" && $0.origin == peer }
                        let alreadyRead = try messages(peer: peer, messageID: event.messageId, outgoing: false)
                            .contains { $0.visible && $0.read && $0.eventID != event.id }
                        if deleted || alreadyRead || inserted.hidden == true { inserted.read = true }
                        else { newMessages.append(event) }
                        if !deleted, !alreadyRead, inserted.hidden != true, event.attachment != nil, event.albumId.isEmpty {
                            attachments.append((peer, .init(id: event.id, position: inserted.ordinal, reaction: event.id)))
                        }
                    }
                    if event.kind == "DELETE" {
                        for row in try messages(peer: peer, messageID: event.messageId, outgoing: false) {
                            if row.visible { row.read = true }
                        }
                    }
                    if event.kind == "REACTION" { try registerReaction(event, peer: peer, own: own) }
                    if event.kind == "GROUP" {
                        let wire = try GroupWire.parse(event.text)
                        let id = wire.op == "say" ? GroupWire.lineID(sender: peer, packet: event.id) : wire.line?.id
                        let existing = try id.flatMap { try groupMessage(wire.group, $0) }
                        let previous = try group(wire.group)
                        try applyGroupPacket(event, sender: peer, own: own, personName: packet.name, file: file)
                        if existing == nil, wire.op == "meshLine", let id, var message = try groupMessage(wire.group, id) {
                            message.deliveryRoutes = try groupReadState(wire.group, message: message)?.routes ?? [marker == nil ? route : "disk"]
                            try saveGroupMessage(message, in: wire.group)
                        }
                        if let current = try group(wire.group), !current.closed {
                            if ["invite", "inviteRelay"].contains(wire.op), current.invited, previous?.invited != true, !current.muted {
                                groupNotifications.append(.init(group: current, eventID: event.id, line: nil))
                            } else if ["line", "say", "meshLine"].contains(wire.op), existing == nil, !current.invited, let id,
                                      let inserted = try groupMessage(wire.group, id), inserted.line.author != own,
                                      !inserted.hidden, inserted.line.system != true, try groupReadState(wire.group, message: inserted) == nil {
                                try groupMessageRecord(wire.group, id)?.unread = true
                                if inserted.line.attachment != nil, inserted.line.album == nil {
                                    attachments.append((wire.group, .init(id: inserted.id, position: inserted.line.time, reaction: event.id)))
                                }
                                if !current.muted {
                                    groupNotifications.append(.init(group: current, eventID: inserted.id, line: inserted.line))
                                }
                            }
                        }
                    }
                    if event.kind == "READ" {
                        for row in try messages(peer: peer, messageID: event.messageId, outgoing: true) {
                            row.read = true
                        }
                    }
                }
                if !accepted.contains(event.id) { accepted.append(event.id) }
            }
            if let marker {
                if let receipt = try diskReceipt(marker) {
                    receipt.acknowledgements = accepted
                    receipt.uploadedCount = 0
                    receipt.pending = !accepted.isEmpty
                    receipt.verifiedEmptyReceipt = true
                } else {
                    context.insert(DiskReceipt(marker: marker, peer: peer, acknowledgements: accepted))
                }
            }
        }
        for (chat, target) in attachments { IncomingAttachmentTransfers.shared.finish(chat: chat, target: target) }
        newMessages.forEach(onMessage)
        if let onGroupNotification { groupNotifications.forEach(onGroupNotification) }
        return accepted
    }

    private func diskReceipt(_ marker: String) throws -> DiskReceipt? {
        var query = FetchDescriptor<DiskReceipt>(predicate: #Predicate { $0.marker == marker })
        query.fetchLimit = 1
        return try context.fetch(query).first
    }

    func hasReceipt(_ marker: String) throws -> Bool {
        guard let receipt = try diskReceipt(marker) else { return false }
        return isConsumed(receipt)
    }

    func consumedReceipts(_ markers: [String]) throws -> Set<String> {
        guard !markers.isEmpty else { return [] }
        let query = FetchDescriptor<DiskReceipt>(predicate: #Predicate { markers.contains($0.marker) })
        return Set(try context.fetch(query).filter(isConsumed).map(\.marker))
    }

    private func isConsumed(_ receipt: DiskReceipt) -> Bool {
        let name = receipt.marker.split(separator: ":").last.map(String.init) ?? ""
        let id = String(name.dropLast(name.hasSuffix(".meta") ? 5 : 4))
        if receipt.acknowledgements.isEmpty, receipt.verifiedEmptyReceipt != true,
           !name.hasPrefix("00000000-"), ChatEvent.validID(id) { return false }
        return true
    }

    func receipts(peer: String) throws -> [DiskReceipt] {
        var query = FetchDescriptor<DiskReceipt>(predicate: #Predicate { $0.peer == peer && $0.pending })
        query.fetchLimit = 24
        return try context.fetch(query)
    }

    func outbox(peer: String, now: Date) throws -> [ChatRecord] {
        var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.pending && $0.retryAt <= now
        }, sortBy: [SortDescriptor(\.retryAt), SortDescriptor(\.ordinal)])
        query.fetchLimit = 24
        return try context.fetch(query)
    }

    func directOutbox(peer: String, includingAttachments: Bool = false) throws -> [ChatRecord] {
        var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.pending && $0.outgoing && !$0.delivered && (includingAttachments || $0.encryptedAttachment == nil) && $0.wireGroup == nil
        }, sortBy: [SortDescriptor(\.ordinal)])
        query.fetchLimit = 64
        return try context.fetch(query)
    }

    func directMeshOutbox(peer: String, scope: Set<String>?, own: String) throws -> [ChatRecord] {
        var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.pending && $0.outgoing && !$0.delivered && $0.encryptedAttachment == nil && $0.wireGroup != nil
        }, sortBy: [SortDescriptor(\.ordinal)])
        query.fetchLimit = 64
        return try context.fetch(query).filter { row in
            let event = try decode(row)
            if let relay = event.relayInvitationWire {
                return scope.map { $0.contains(relay.group) } ?? true
            }
            guard let mesh = event.meshWire, scope.map({ $0.contains(mesh.group) }) ?? true else { return false }
            return try canUseGroupMesh(mesh.group, peer: peer, own: own)
        }
    }

    func canUseGroupMesh(_ id: String, peer: String, own: String) throws -> Bool {
        guard let group = try group(id), !group.closed, !group.invited, group.members.contains(own),
              group.members.contains(peer), peer != own, knownGroupRoutes.contains(peer) else { return false }
        return group.progressivePeers?.contains(peer) == true
    }

    func acceptsMesh(_ wire: GroupWire, from peer: String, own: String, attachment: ChatEvent.AttachmentReference?) throws -> Bool {
        guard let group = try group(wire.group), !group.invited, !group.closed,
              group.members.contains(own), group.members.contains(peer), peer != own else { return false }
        if ["contactAsk", "contactAccept", "contactDecline"].contains(wire.op) {
            guard attachment == nil, wire.author == peer else { return false }
            if wire.op == "contactDecline" { return wire.value.isEmpty }
            return (try? Invitation.parse(wire.value, own: own))?.id == peer
        }
        if wire.op == "meshAlbumCancel" {
            return attachment == nil && wire.line == nil && wire.author == peer && AlbumCancellation(wire.value) != nil
        }
        let epoch = wire.op == "meshLine" ? wire.version : Int64(wire.members.first ?? "") ?? 0
        guard epoch > 0, epoch <= max(1, group.rosterRevision, group.sequence) else { return false }
        if wire.op == "meshLine" {
            guard let line = wire.line, line.valid, line.author == peer, line.attachment == attachment else { return false }
            return !line.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || attachment != nil
        }
        guard attachment == nil, wire.members.count == 1, wire.value.utf16.count <= 512,
              let row = try groupMessage(wire.group, wire.author), row.directMesh == true else { return false }
        return wire.version > 0 && wire.value.split(separator: " ").allSatisfy { ChatEvent.reactions.contains(String($0)) }
    }

    private func updateMeshDelivery(_ record: ChatRecord) throws {
        guard record.wireGroup != nil, let wire = try decode(record).meshWire, wire.op == "meshLine", let id = wire.line?.id,
              var message = try groupMessage(wire.group, id), let packets = message.meshDeliveryPackets else { return }
        let rows = try packets.compactMap { try self.record($0) }
        message.pending = rows.count != packets.count || rows.contains { $0.pending && !$0.delivered }
        message.deliveryRoutes = Set(rows.filter { $0.delivered || $0.deliveryRoute != nil }.map { $0.deliveryRoute ?? ($0.directRoute == true ? "webrtc" : "disk") })
        try saveGroupMessage(message, in: wire.group)
    }

    // An opaque .meta directory alone cannot distinguish a message from an attachment
    // or a service packet. Resolve it against this profile's outgoing history.
    func packetCleanupPeers(own: String) throws -> Set<String> {
        var invitations = try context.fetch(FetchDescriptor<Contact>()).map(\.invitation)
        invitations += try scopedGroupCredentials().values.map(\.raw)
        return Set(invitations.compactMap { raw in
            guard let invite = try? Invitation.parse(raw, own: own), invite.isCloud else { return nil }
            return invite.id
        })
    }

    func packetCleanupIDs(peer: String, candidates: Set<String>) throws -> [String: String] {
        var ids = [String: String]()
        for id in candidates {
            if let row = try record(id), row.peer == peer, row.outgoing { ids[id] = id }
        }
        // A retry has a deterministic disk name distinct from the original event.
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.outgoing && $0.attempt > 0
        })
        for row in try context.fetch(query) {
            for attempt in 1...row.attempt {
                let id = CloudPayload.stableID("retry:\(row.eventID):\(attempt)")
                if candidates.contains(id) { ids[id] = row.eventID }
            }
        }
        return ids
    }

    func canCleanPacket(eventID: String, peer: String, own: String) throws -> Bool {
        guard let row = try record(eventID), row.peer == peer, row.outgoing, !row.pending,
              row.encryptedAttachment == nil, row.archivedAttachmentHash == nil else { return false }
        let event = try decode(row)
        guard event.id == eventID, event.origin == own, event.chatId == peer,
              event.callHistory == nil, event.attachment == nil else { return false }
        if event.kind == "GROUP" {
            return event.meshWire?.op == "meshLine" && event.meshWire?.line?.attachment == nil
        }
        return ["MESSAGE", "EDIT", "DELETE", "REACTION"].contains(event.kind)
    }

    func pendingOutgoing(_ eventID: String, peer: String) throws -> Bool {
        guard let row = try record(eventID) else { return false }
        return row.peer == peer && row.outgoing && row.pending && !row.delivered
    }

    func decode(_ row: ChatRecord) throws -> ChatEvent {
        let id = row.eventID as NSString
        let encrypted = row.encrypted
        if let cached = eventCache.object(forKey: id), cached.encrypted == encrypted { return cached.value }
        let event = try JSONDecoder().decode(ChatEvent.self, from: plaintext(row))
        eventCache.setObject(CachedChatPayload(encrypted, event), forKey: id, cost: encrypted.count)
        return event
    }

    func uploaded(_ row: ChatRecord, at now: Date) throws {
        try transaction {
            if row.deliveryRoute == nil && !row.delivered {
                row.deliveryRoute = "disk"
                try updateMeshDelivery(row)
            }
            row.attempt += 1
            row.retryAt = now.addingTimeInterval(min(900, 120 * pow(2, Double(min(row.attempt - 1, 3)))))
        }
    }

    func acknowledged(_ receipt: DiskReceipt, count: Int = 1) throws {
        try transaction {
            for _ in 0..<min(max(0, count), receipt.remaining.count) { receipt.uploaded() }
        }
    }

    func acknowledgeDiskReceipts(peer: String, ids: [String]) throws -> Bool {
        guard (1...48).contains(ids.count), Set(ids).count == ids.count, ids.allSatisfy(ChatEvent.validID) else { return false }
        let rows = try ids.compactMap { try record($0) }.filter { $0.peer == peer && $0.outgoing && ($0.pending || $0.delivered) }
        guard rows.count == ids.count else { return false }
        try transaction {
            for row in rows {
                row.delivered = true
                row.pending = false
                try updateMeshDelivery(row)
            }
        }
        return true
    }

    func diskCleanupCandidates(own: String, now: Date, largeFilesOnly: Bool = false,
                               eventID: String? = nil) throws -> [ChatRecord] {
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.outgoing && $0.delivered && !$0.pending && $0.encryptedAttachment != nil
        }, sortBy: [SortDescriptor(\.ordinal)])
        let cutoff = Int64(now.timeIntervalSince1970 * 1000) - 30 * 24 * 60 * 60 * 1000
        var matches: [ChatRecord] = []
        for row in try context.fetch(query) where row.diskCopyPruned != true {
            if let eventID, row.eventID != eventID { continue }
            let event = try decode(row)
            guard event.kind == "MESSAGE", event.origin == own, event.timestamp > 0, event.timestamp <= cutoff,
                  let file = event.attachment, file.mime != "application/x-submarine-link-preview",
                  event.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  event.quote.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, event.replyTo == nil else { continue }
            if largeFilesOnly {
                guard (1...16).contains(row.attempt), row.peer != Self.savedPeer,
                      file.size >= 10 * 1024 * 1024, !file.isVisualPreview, !file.isGIF,
                      !file.mime.lowercased().hasPrefix("audio/") else { continue }
            }
            let changes = try messages(peer: row.peer, messageID: row.messageID, outgoing: true)
            let edited = try changes.contains { try decode($0).kind == "EDIT" }
            if edited { continue }
            guard let bytes = try attachment(eventID: row.eventID, usePreviewCache: false), bytes.count == file.size,
                  Invitation.digest(bytes) == file.sha256 else { continue }
            matches.append(row)
            if matches.count == 12 { break }
        }
        return matches
    }

    func largeDiskFiles(own: String, eventID: String? = nil) throws -> [DiskFileID] {
        let peers = try packetCleanupPeers(own: own)
        let rows = try diskCleanupCandidates(own: own, now: .now, largeFilesOnly: true, eventID: eventID)
        var files: [DiskFileID] = []
        for row in rows where peers.contains(row.peer) {
            guard let file = try decode(row).attachment else { continue }
            for attempt in 0..<row.attempt {
                let id = attempt == 0 ? row.eventID : CloudPayload.stableID("retry:\(row.eventID):\(attempt)")
                files.append(DiskFileID(peer: row.peer, event: row.eventID, object: id, name: file.name))
            }
        }
        return files
    }

    // Only delete transport packets whose removal is already confirmed by the recipients.
    // Locally hidden messages alone do not authorize deleting a recipient's recoverable history.
    func obsoleteDiskCleanupCandidates(own: String, now: Date, minimumAge: Int64? = AttachmentVaultPolicy.grace, includeEmergency: Bool = false) throws -> [ChatRecord] {
        let cutoff = minimumAge.map { now.addingTimeInterval(-Double(max($0, AttachmentVaultPolicy.grace)) / 1000) }
        let rows = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.outgoing && $0.delivered && !$0.pending && $0.attachmentUnreferencedSince != nil
        }, sortBy: [SortDescriptor(\.ordinal)]))
        let plan = try attachmentVaultPlan()
        var matches: [ChatRecord] = []
        for row in rows where row.diskCopyPruned != true {
            guard row.peer != Self.savedPeer, (1...16).contains(row.attempt), let since = row.attachmentUnreferencedSince else { continue }
            let emergency = includeEmergency && row.emergencyPruned == true
            guard emergency || cutoff.map({ since <= $0 }) == true else { continue }
            let event = try decode(row)
            guard event.origin == own, let ref = event.attachment,
                  !plan.referenced.contains(ref.sha256), !plan.protected.contains(ref.sha256) else { continue }
            if event.kind == "MESSAGE" || event.kind == "EDIT" {
                let peer = row.peer, id = row.messageID
                let controls = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate {
                    $0.peer == peer && $0.messageID == id && $0.outgoing && !$0.visible
                }))
                let confirmedDelete = try controls.contains { control in
                    let change = try decode(control)
                    return change.kind == "DELETE" && change.origin == own && control.delivered && !control.pending
                }
                let confirmedReplacement = try controls.contains { control in
                    let change = try decode(control)
                    return change.kind == "EDIT" && change.origin == own && change.revision > event.revision
                        && change.attachment != nil && change.attachment?.sha256 != ref.sha256 && control.delivered && !control.pending
                }
                if emergency {
                    let originals = try messages(peer: peer, messageID: id, outgoing: true)
                    guard originals.contains(where: { $0.hidden == true }) || confirmedDelete || confirmedReplacement else { continue }
                } else { guard confirmedDelete || confirmedReplacement else { continue } }
            } else if event.kind == "GROUP", let group = row.wireGroup {
                let wire = try GroupWire.parse(event.text)
                guard ["line", "meshLine", "say"].contains(wire.op),
                      let lineID = wire.line?.id ?? (wire.op == "say" ? GroupWire.lineID(sender: event.origin, packet: event.id) : nil),
                      let groupLine = try groupMessage(group, lineID), groupLine.deleted || emergency && groupLine.hidden else { continue }
                let packets = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.wireGroup == group && $0.outgoing }))
                var recipients = Set<String>(), acknowledged = Set<String>()
                var allDelivered = true
                for packet in packets {
                    let packetEvent = try decode(packet)
                    guard let operation = try? GroupWire.parse(packetEvent.text) else { continue }
                    let copyID = operation.line?.id ?? (operation.op == "say" ? GroupWire.lineID(sender: packetEvent.origin, packet: packetEvent.id) : nil)
                    if ["line", "meshLine", "say"].contains(operation.op), copyID == lineID {
                        recipients.insert(packet.peer)
                        if !packet.delivered || packet.pending { allDelivered = false; break }
                    } else if operation.op == "removeLine", operation.author == lineID,
                              packet.delivered && !packet.pending { acknowledged.insert(packet.peer) }
                }
                guard allDelivered, !recipients.isEmpty, emergency && groupLine.hidden || recipients.isSubset(of: acknowledged) else { continue }
            } else { continue }
            matches.append(row)
            if matches.count == 12 { break }
        }
        return matches
    }

    func emergencyDiskQueueCount() throws -> Int {
        let rows = try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.emergencyPruned == true && $0.outgoing }))
        return rows.filter { $0.diskCopyPruned != true && $0.attempt > 0 }.count
    }

    func markDiskCopyPruned(_ row: ChatRecord) throws {
        try transaction { row.diskCopyPruned = true }
    }

    private func messages(peer: String, messageID: String, outgoing: Bool) throws -> [ChatRecord] {
        try context.fetch(FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.messageID == messageID && $0.outgoing == outgoing && $0.visible
        }))
    }

    private func record(_ id: String) throws -> ChatRecord? {
        var query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.eventID == id })
        query.fetchLimit = 1
        return try context.fetch(query).first
    }

    @discardableResult
    private func insert(_ event: ChatEvent, peer: String, outgoing: Bool, file: Data? = nil, direct: Bool = false, route: String = "webrtc") throws -> ChatRecord {
        var latest = FetchDescriptor<ChatRecord>(sortBy: [SortDescriptor(\.ordinal, order: .reverse)])
        latest.fetchLimit = 1
        let ordinal = (try context.fetch(latest).first?.ordinal ?? 0) + 1
        guard let encrypted = try AES.GCM.seal(encoder.encode(event), using: key,
                                               authenticating: Data(event.id.utf8)).combined else {
            throw ImportError.invalid
        }
        let row = ChatRecord(event: event, peer: peer, ordinal: ordinal, outgoing: outgoing, encrypted: encrypted)
        if let album = event.photoCancellation?.album ?? (event.photoPlan == nil ? nil : event.albumId) {
            row.photoScope = Invitation.digest(Data("\(peer)/\(event.origin)/\(album)/\(event.forwarded)".utf8))
        }
        if peer == Self.savedPeer { row.pending = false }
        if let call = event.callHistory {
            row.read = !call.incoming || call.connectedSeconds != nil || call.outcome != "Пропущенный звонок"
        }
        if direct { row.directRoute = true; row.deliveryRoute = route }
        if event.kind == "GROUP" {
            let wire = try GroupWire.parse(event.text)
            row.wireGroup = wire.group
            row.groupLineID = outgoing ? (Self.packetLineID(event, wire: wire) ?? "") : ""
        }
        if let file {
            guard let ref = event.attachment, ref.size == file.count, ref.sha256 == Invitation.digest(file),
                  let box = try AES.GCM.seal(file, using: key, authenticating: attachmentContext(event.id)).combined
            else { throw ImportError.invalid }
            row.encryptedAttachment = box
            row.attachmentAccessedAt = .now
        } else if event.attachment != nil {
            throw ImportError.invalid
        }
        context.insert(row)
        if let scope = row.photoScope {
            if let cancel = event.photoCancellation {
                let query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.photoScope == scope && $0.visible })
                for photo in try context.fetch(query) where try decode(photo).photoPlan?.position == cancel.position {
                    photo.hidden = true
                    photo.read = true
                    if photo.pending { cancelledTransfers.insert(photo.eventID) }
                    photo.pending = false
                }
            } else if let position = event.photoPlan?.position, try cancelledPhotos(scope).contains(position) {
                row.hidden = true
                row.read = true
            }
        }
        if row.visible {
            row.timelineTime = Self.timelineTime(event.timestamp)
            try placeIncoming(row, event: event)
        }
        return row
    }

    private static func timelineTime(_ timestamp: Int64) -> Int64 {
        let now = Date().millisecondsSinceEpoch
        return timestamp > now + 60_000 ? now : timestamp
    }

    // Older builds stopped sorting at each outgoing reply. Reuse the same slots
    // after authenticating the whole conversation, leaving encrypted events intact.
    private var migratedPeers = Set<String>()

    private func migrateTimeline(_ peer: String) throws {
        guard !migratedPeers.contains(peer) else { return }
        var missing = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.visible && $0.timelineTime == nil
        })
        missing.fetchLimit = 1
        guard try !context.fetch(missing).isEmpty else {
            migratedPeers.insert(peer)
            return
        }
        let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
            $0.peer == peer && $0.visible
        }, sortBy: [SortDescriptor(\.ordinal)])
        let rows = try context.fetch(query)
        let slots = rows.map(\.ordinal)
        guard Set(slots).count == rows.count else { throw HistoryReadFailure(stage: "timeline", reason: "duplicate-position") }
        let keyed = try rows.map { row -> (ChatRecord, Int64) in
            let event = try decode(row)
            guard event.id == row.eventID else { throw ImportError.invalid }
            return (row, row.timelineTime ?? Self.timelineTime(event.timestamp))
        }.sorted { ($0.1, $0.0.eventID) < ($1.1, $1.0.eventID) }
        try transaction {
            for (slot, entry) in zip(slots, keyed) {
                if entry.0.ordinal != slot { entry.0.ordinal = slot }
                if entry.0.timelineTime == nil { entry.0.timelineTime = entry.1 }
            }
        }
        migratedPeers.insert(peer)
    }

    private func placeIncoming(_ inserted: ChatRecord, event: ChatEvent) throws {
        let peer = inserted.peer
        var before = inserted.ordinal
        var later: [ChatRecord] = []
        var finished = false
        while !finished {
            var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                $0.peer == peer && $0.visible && $0.ordinal < before
            }, sortBy: [SortDescriptor(\.ordinal, order: .reverse)])
            query.fetchLimit = 64
            let rows = try context.fetch(query)
            if rows.isEmpty { break }
            for row in rows {
                let previous = try row.timelineTime ?? decode(row).timestamp
                guard (previous, row.eventID) > (inserted.timelineTime ?? event.timestamp, event.id) else {
                    finished = true
                    break
                }
                later.append(row)
            }
            before = rows.last!.ordinal
            if rows.count < 64 { break }
        }
        var slot = inserted.ordinal
        for row in later {
            let previous = row.ordinal
            row.ordinal = slot
            slot = previous
        }
        inserted.ordinal = slot
    }

    private func attachmentContext(_ eventID: String) -> Data {
        Data(("attachment:" + eventID).utf8)
    }

    private func plaintext(_ row: ChatRecord) throws -> Data {
        try AES.GCM.open(.init(combined: row.encrypted), using: key, authenticating: Data(row.eventID.utf8))
    }

    private func transaction(_ changes: () throws -> Void) throws {
        defer { cancelledTransfers.removeAll() }
        do {
            try changes()
            try context.save()
            for id in cancelledTransfers { onCancelTransfer?(id) }
        } catch {
            context.rollback()
            throw error
        }
    }
}

extension ChatStore {
    func ensureEmptyForProfileImport() throws {
        let contacts = try context.fetch(FetchDescriptor<Contact>())
        guard contacts.allSatisfy({ $0.fingerprint == Self.savedPeer }),
              try context.fetchCount(FetchDescriptor<ChatRecord>()) == 0,
              try context.fetchCount(FetchDescriptor<LocalGroupRecord>()) == 0,
              try context.fetchCount(FetchDescriptor<LocalGroupMessageRecord>()) == 0,
              try context.fetchCount(FetchDescriptor<SavedMessage>()) == 0,
              try context.fetchCount(FetchDescriptor<DiskReceipt>()) == 0 else { throw ProfileArchiveError.existing }
    }

    func installTransferredProfile(contacts: [Contact], groups: [GroupSnapshot]) throws {
        try ensureEmptyForProfileImport()
        try transaction {
            for contact in contacts { context.insert(contact) }
            for group in groups { try saveGroup(group) }
        }
    }

    private static func packetLineID(_ event: ChatEvent, wire: GroupWire) -> String? {
        switch wire.op {
        case "say": GroupWire.lineID(sender: event.origin, packet: event.id)
        case "line", "meshLine": wire.line?.author == event.origin ? wire.line?.id : nil
        default: nil
        }
    }

    /// Materialize only missing index entries. Each batch is committed before yielding.
    func prepareGroupPacketIndex() async throws -> Bool {
        var changed = false
        while !Task.isCancelled {
            var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                $0.outgoing && $0.wireGroup != nil && $0.groupLineID == nil
            }, sortBy: [SortDescriptor(\.ordinal)])
            query.fetchLimit = 96
            let rows = try context.fetch(query)
            guard !rows.isEmpty else { return changed }
            try transaction {
                for row in rows {
                    let event = try decode(row)
                    let wire = try GroupWire.parse(event.text)
                    row.groupLineID = Self.packetLineID(event, wire: wire) ?? ""
                }
            }
            changed = true
            await Task.yield()
        }
        return changed
    }

    func recoverGroupRelayInvitations(own: String) async throws -> Bool {
        var changed = false
        while !Task.isCancelled {
            var query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                !$0.outgoing && $0.wireGroup != nil && $0.groupLineID == nil
            }, sortBy: [SortDescriptor(\.ordinal)])
            query.fetchLimit = 96
            let rows = try context.fetch(query)
            guard !rows.isEmpty else { return changed }
            try transaction {
                for row in rows {
                    let event = try decode(row)
                    if let wire = event.relayInvitationWire, wire.op == "inviteRelay" {
                        if try applyGroupRelay(wire, sender: row.peer, own: own) { changed = true }
                    }
                    row.groupLineID = ""
                }
            }
            await Task.yield()
        }
        return changed
    }

    func groupDeliveryPackets(_ group: String, messages: [String]) throws -> [String: [GroupDeliveryPacket]] {
        var result: [String: [GroupDeliveryPacket]] = [:]
        for offset in stride(from: 0, to: messages.count, by: 300) {
            let ids: [String?] = messages[offset..<min(messages.count, offset + 300)].map(Optional.some)
            let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                $0.wireGroup == group && $0.outgoing && ($0.pending || $0.delivered) && ids.contains($0.groupLineID)
            }, sortBy: [SortDescriptor(\.ordinal)])
            for row in try context.fetch(query) {
                guard let line = row.groupLineID else { continue }
                let route = row.deliveryRoute ?? (row.directRoute == true ? "webrtc" : row.attempt > 0 ? "disk" : nil)
                result[line, default: []].append(.init(id: row.eventID, delivered: row.delivered,
                                                       uploaded: row.attempt > 0, route: route))
            }
        }
        return result
    }

    func groups() throws -> [GroupSnapshot] {
        let query = FetchDescriptor<LocalGroupRecord>(sortBy: [SortDescriptor(\.activity, order: .reverse)])
        return try context.fetch(query).map(decodeGroup).filter { !$0.closed }
    }

    func group(_ id: String) throws -> GroupSnapshot? {
        try groupRecord(id).map(decodeGroup)
    }

    func groupMessages(_ id: String, limit: Int = 100, through: Int64 = .max, before: GroupMessage? = nil) throws -> [GroupMessage] {
        var boundaryTime = before?.line.time ?? through
        var boundaryID = before.map { id + "/" + $0.id }
        var messages: [GroupMessage] = []
        while messages.count < limit {
            let time = boundaryTime
            let predicate: Predicate<LocalGroupMessageRecord>
            if let storageID = boundaryID {
                predicate = #Predicate {
                    $0.groupID == id && ($0.time < time || ($0.time == time && $0.storageID < storageID))
                }
            } else {
                predicate = #Predicate { $0.groupID == id && $0.time <= time }
            }
            var query = FetchDescriptor(predicate: predicate,
                                        sortBy: [SortDescriptor(\.time, order: .reverse), SortDescriptor(\.storageID, order: .reverse)])
            query.fetchLimit = min(100, limit - messages.count)
            let rows = try context.fetch(query)
            guard let last = rows.last else { break }
            messages += try rows.map(decodeGroupMessage).filter { !$0.hidden }
            if rows.count < (query.fetchLimit ?? 0) { break }
            boundaryTime = last.time
            boundaryID = last.storageID
        }
        return messages.reversed()
    }

    func resolveGroupBookmark(_ group: String, _ bookmark: ConversationResume.Bookmark) throws -> ConversationResume.Bookmark {
        guard let row = try groupMessage(group, bookmark.message), !row.hidden else { return bookmark }
        return .init(message: bookmark.message, position: row.line.time, viewportOffset: bookmark.viewportOffset)
    }

    func searchGroup(_ id: String, text: String, limit: Int = 100) async throws -> [GroupMessage] {
        var time = Int64.max
        var storageID: String? = nil
        var matches: [GroupMessage] = []
        while matches.count < limit {
            try Task.checkCancellation()
            let boundaryTime = time
            let predicate: Predicate<LocalGroupMessageRecord>
            if let boundaryID = storageID {
                predicate = #Predicate {
                    $0.groupID == id && ($0.time < boundaryTime || ($0.time == boundaryTime && $0.storageID < boundaryID))
                }
            } else {
                predicate = #Predicate { $0.groupID == id }
            }
            var query = FetchDescriptor(predicate: predicate,
                                        sortBy: [SortDescriptor(\.time, order: .reverse), SortDescriptor(\.storageID, order: .reverse)])
            query.fetchLimit = 100
            let rows = try context.fetch(query)
            guard let last = rows.last else { break }
            for record in rows {
                let row = try decodeGroupMessage(record)
                guard !row.hidden, !row.deleted else { continue }
                let preview = ChatEvent.radiogramText(row.line.text) ?? row.line.text
                if preview.localizedCaseInsensitiveContains(text) { matches.append(row) }
            }
            time = last.time
            storageID = last.storageID
            await Task.yield()
        }
        return Array(matches.prefix(limit))
    }

    func groupUnread(_ id: String) throws -> Int {
        try context.fetchCount(FetchDescriptor<LocalGroupMessageRecord>(predicate: #Predicate {
            $0.groupID == id && $0.unread == true
        }))
    }

    func groupUnreadTargets(_ id: String) throws -> [ChatJumpTarget] {
        let query = FetchDescriptor<LocalGroupMessageRecord>(predicate: #Predicate {
            $0.groupID == id && $0.unread == true
        }, sortBy: [SortDescriptor(\.time), SortDescriptor(\.storageID)])
        return try context.fetch(query).map { record in
            let row = try decodeGroupMessage(record)
            return .init(id: row.id, position: row.line.time, reaction: "")
        }
    }

    func nextGroupUnread(_ id: String) throws -> ChatJumpTarget? {
        try groupUnreadTargets(id).first
    }

    func groupUnseenReactionTargets(_ id: String) throws -> [ChatJumpTarget] {
        let query = FetchDescriptor<LocalGroupMessageRecord>(predicate: #Predicate {
            $0.groupID == id && $0.unseenReaction == true
        }, sortBy: [SortDescriptor(\.time)])
        return try context.fetch(query).flatMap { record in
            let row = try decodeGroupMessage(record)
            guard !row.hidden, !row.deleted, let unseen = row.unseenReactions else { return [ChatJumpTarget]() }
            return unseen.sorted(by: { $0.key < $1.key }).map { actor, version in
                ChatJumpTarget(id: row.id, position: row.line.time, reaction: "\(actor)/\(version)")
            }
        }
    }

    private func groupReadReceiptKey(_ group: String, message: GroupMessage) -> String {
        Invitation.digest(Data("\(group)/\(message.line.author)/\(message.id)".utf8))
    }

    private struct GroupReadState: Codable {
        let identity: String
        let routes: Set<String>?
    }

    private func groupReadState(_ group: String, message: GroupMessage) throws -> GroupReadState? {
        let key = groupReadReceiptKey(group, message: message)
        var query = FetchDescriptor<LocalGroupReadReceipt>(predicate: #Predicate { $0.storageID == key })
        query.fetchLimit = 1
        guard let receipt = try context.fetch(query).first else { return nil }
        let value: GroupReadState = try openGroupBlob(receipt.sealed, key: "group-read:" + key)
        guard value.identity == key else { throw ImportError.invalid }
        return value
    }

    private func rememberGroupRead(_ group: String, message: GroupMessage) throws {
        guard try groupReadState(group, message: message) == nil else { return }
        let key = groupReadReceiptKey(group, message: message)
        let state = GroupReadState(identity: key, routes: message.deliveryRoutes)
        context.insert(LocalGroupReadReceipt(storageID: key, sealed: try sealGroupBlob(state, key: "group-read:" + key)))
    }

    func seeGroupMessage(_ group: String, message: String) throws -> Bool {
        try seeGroupMessages(group, messages: [message])
    }

    func seeGroupMessages(_ group: String, messages: [String]) throws -> Bool {
        let ids = messages.map { group + "/" + $0 }
        let query = FetchDescriptor<LocalGroupMessageRecord>(predicate: #Predicate {
            $0.groupID == group && ids.contains($0.storageID)
        })
        let records = try context.fetch(query)
        guard !records.isEmpty else { return false }
        let changed = records.contains { $0.unread == true || $0.unseenReaction == true }
        try transaction {
            for record in records {
                let message = try decodeGroupMessage(record)
                try rememberGroupRead(group, message: message)
                record.unread = false
                if record.unseenReaction == true {
                    var row = try decodeGroupMessage(record)
                    row.unseenReactions = nil
                    try saveGroupMessage(row, in: group)
                }
            }
        }
        return changed
    }

    func createGroup(title: String, invitees: [String: String], own: String, name: String) throws -> String {
        let label = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let targets = Set(invitees.keys)
        guard (1...64).contains(label.utf16.count), targets.count <= 99, !targets.contains(own),
              targets.allSatisfy(GroupWire.validMember) else { throw ImportError.invalid }
        let id = ChatEvent.identifier()
        let group = GroupSnapshot(id: id, owner: own, title: label, members: [own],
                                  names: invitees.merging([own: name]) { _, name in name }, pending: targets)
        try transaction {
            try saveGroup(group)
            try sendInvitations(group, targets: targets, own: own)
        }
        return id
    }

    func prepareProgressiveGroupRoutes(own: String, knownPeers: Set<String>) throws {
        knownGroupRoutes = knownPeers
        try transaction {
            for var group in try groups() where !group.closed && !group.invited && group.members.contains(own) {
                let eligible = group.members.subtracting([own]).intersection(knownPeers)
                let previous = group.progressivePeers ?? []
                let probes = group.progressiveProbes ?? []
                let new = eligible.subtracting(probes)
                // Migrate queued contact operations once the target has a confirmed group route.
                let groupID = group.id
                let query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.wireGroup == groupID && $0.outgoing && $0.pending && !$0.delivered })
                for row in try context.fetch(query) {
                    guard let event = try? decode(row), let wire = try? GroupWire.parse(event.text),
                          ["contactAsk", "contactAccept", "contactDecline"].contains(wire.op),
                          row.peer == group.owner, wire.author != own, eligible.contains(wire.author), previous.contains(wire.author) else { continue }
                    _ = try queueGroup(.init(op: wire.op, group: group.id, value: wire.value, author: own), to: wire.author, own: own)
                    row.pending = false
                }
                if new.isEmpty && previous.isSubset(of: eligible) && probes.isSubset(of: eligible) { continue }
                group.progressivePeers = previous.intersection(eligible)
                group.progressiveProbes = probes.intersection(eligible).union(new)
                for peer in new.sorted() {
                    try queueGroup(.init(op: "meshRouteAck", group: group.id, members: group.members), to: peer, own: own)
                }
                try saveGroup(group)
            }
        }
    }

    func scopedGroupCredentials() throws -> [String: (raw: String, groups: Set<String>)] {
        let query = FetchDescriptor<LocalGroupRecord>(sortBy: [SortDescriptor(\.activity, order: .reverse)])
        var result: [String: (raw: String, groups: Set<String>)] = [:]
        for record in try context.fetch(query) {
            let group = try decodeGroup(record)
            for (peer, raw) in group.scopedCredentials ?? [:] {
                let applicationClosed = ["declined", "closed"].contains(group.publicApplication?.state ?? "")
                let active = !group.closed && !applicationClosed && group.members.contains(peer)
                if !active {
                    let id = group.id
                    let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                        $0.peer == peer && $0.wireGroup == id && $0.outgoing && $0.pending
                    })
                    guard try context.fetchCount(query) > 0 else { continue }
                }
                if let route = result[peer] {
                    result[peer] = (route.raw, route.groups.union([group.id]))
                } else {
                    result[peer] = (raw, [group.id])
                }
            }
        }
        return result
    }

    func savePublicLink(_ link: PublicGroupLink, group id: String, own: String) throws {
        guard var group = try group(id), group.owner == own else { throw GroupJoinError.access }
        var links = group.publicLinks ?? []
        links.removeAll { $0.id == link.id || !$0.creating && !$0.reviewable }
        links.append(link)
        group.publicLinks = links
        try transaction { try saveGroup(group) }
    }

    func discardPublicLinkDraft(_ url: String, group id: String, own: String) throws {
        guard var group = try group(id), group.owner == own else { throw GroupJoinError.access }
        group.publicLinks?.removeAll { $0.url == url && $0.creating }
        try transaction { try saveGroup(group) }
    }

    func preparePublicApplication(_ application: PublicGroupApplication, preview: PublicGroupPreview, own: String) throws {
        let invite = preview.descriptor
        let previous = try group(invite.group)
        guard previous.map({ $0.closed && $0.owner == invite.admin.id }) ?? true,
              invite.admin.id != own else { throw GroupJoinError.conflict }
        var waiting = GroupSnapshot(id: invite.group, owner: invite.admin.id, title: invite.title,
                                    members: [invite.admin.id], names: [invite.admin.id: invite.admin.name])
        waiting.invited = true
        waiting.requested = true
        waiting.publicApplication = application
        waiting.scopedCredentials = [invite.admin.id: Invitation.prefix + invite.admin.wire(signature: invite.admin.signature).base64URL]
        try transaction { try saveGroup(waiting) }
    }

    func updatePublicApplication(_ id: String, request: String, state: String) throws {
        guard var group = try group(id), group.invited, var application = group.publicApplication,
              application.id == request, application.state != state else { return }
        application.state = state
        group.publicApplication = application
        try transaction { try saveGroup(group) }
    }

    func queuePublicDecision(_ decision: PublicGroupDecision, group id: String, own: String) throws {
        guard var group = try group(id), group.owner == own, !group.closed, !group.invited,
              group.publicLinks?.contains(where: { $0.url == decision.review.url }) == true,
              decision.review.guest.id != own else { throw GroupJoinError.access }
        var decisions = group.publicDecisions ?? []
        if let existing = decisions.first(where: { $0.id == decision.id }) {
            guard existing == decision else { throw GroupJoinError.conflict }
            return
        }
        let reserved = decisions.filter(\.approve).map { $0.review.guest.id }
        if decision.approve,
           group.members.union(group.pending).union(reserved).union([decision.review.guest.id]).count > 100 {
            throw GroupJoinError.capacity
        }
        decisions.append(decision)
        group.publicDecisions = decisions
        try transaction { try saveGroup(group) }
    }

    func finishPublicDecision(_ decision: PublicGroupDecision, group id: String, own: String,
                              accepted: Bool = true) throws {
        guard var group = try group(id), group.owner == own,
              group.publicDecisions?.contains(decision) == true else { return }
        group.publicDecisions?.removeAll { $0.id == decision.id }
        try transaction {
            let guest = decision.review.guest
            if accepted && decision.approve && !group.closed && !group.members.contains(guest.id) {
                guard group.members.count < 100 else { throw GroupJoinError.capacity }
                var credentials = group.scopedCredentials ?? [:]
                credentials[guest.id] = Invitation.prefix + guest.wire(signature: guest.signature).base64URL
                group.scopedCredentials = credentials
                group.pending.insert(guest.id)
                group.names[guest.id] = guest.name
                let wire = GroupWire(op: "join", group: id, version: group.sequence + 1)
                guard try administer(wire, group: &group, actor: guest.id, own: own, name: guest.name,
                                     packet: nil, reference: nil, file: nil) else { throw GroupJoinError.conflict }
            } else {
                try saveGroup(group)
            }
        }
    }

    func inviteToGroup(_ id: String, invitees: [String: String], own: String) throws {
        guard var group = try group(id), group.owner == own, !group.closed else { throw ImportError.invalid }
        let targets = Set(invitees.keys).subtracting(group.members).subtracting(group.pending)
        guard !targets.isEmpty, targets.allSatisfy(GroupWire.validMember),
              group.members.union(group.pending).union(targets)
                .union((group.publicDecisions ?? []).filter(\.approve).map { $0.review.guest.id }).count <= 100 else { throw ImportError.invalid }
        group.pending.formUnion(targets)
        group.names.merge(invitees) { old, _ in old }
        try transaction {
            try saveGroup(group)
            try sendInvitations(group, targets: targets, own: own)
        }
    }

    func controlGroupInvite(_ id: String, member: String, resend: Bool, own: String,
                            grant: GroupInvitationGrant? = nil) throws {
        guard var group = try group(id), group.owner == own, !group.closed, group.pending.contains(member) else {
            throw ImportError.invalid
        }
        let relayIndex = group.proposals.firstIndex {
            $0.target == member && ($0.relayVersion ?? 0) > 0 && $0.status == "SENT"
        }
        try transaction {
            if let index = relayIndex {
                let proposal = group.proposals[index]
                let now = Date().millisecondsSinceEpoch
                let currentRevision = proposal.relayVersion ?? 0
                let expired = now - (proposal.updatedAt ?? 0) > GroupInvitationGrant.validity
                let revision = resend && !expired ? currentRevision : group.sequence + 1
                if let grant {
                    guard grant.group == id, grant.admin.id == own, grant.broker == proposal.proposer,
                          grant.guest == member, grant.request == proposal.id, grant.revision == revision,
                          grant.revoked == !resend, grant.verified(now: now) else { throw ImportError.invalid }
                    let value = String(decoding: try encoder.encode(grant), as: UTF8.self)
                    try queueGroup(.init(op: "inviteGrant", group: id, value: value), to: proposal.proposer, own: own)
                } else if resend { throw ImportError.transport }
                group.sequence = max(group.sequence, revision)
                group.proposals[index].relayVersion = revision
                group.proposals[index].updatedAt = now
            } else if resend {
                try sendInvitations(group, targets: [member], own: own)
                return
            }
            if !resend {
                group.pending.remove(member)
                if relayIndex == nil {
                    group.sequence += 1
                    try queueGroup(.init(op: "revokeInvite", group: id, value: group.title, version: group.sequence),
                                   to: member, own: own)
                }
                group.revoked[member] = group.sequence
                try updateSentProposals(group: &group, target: member, status: "REVOKED", own: own)
            }
            try saveGroup(group)
        }
    }

    func configureGroupNotifications(_ id: String, muted: Bool? = nil, soundMuted: Bool? = nil) throws {
        guard var group = try group(id) else { throw ImportError.invalid }
        if let muted { group.muted = muted }
        if let soundMuted { group.soundMuted = soundMuted }
        try transaction { try saveGroup(group) }
    }

    func hideGroupMessage(_ id: String, message: String) throws {
        guard var row = try groupMessage(id, message) else { return }
        row.hidden = true
        try transaction { try saveGroupMessage(row, in: id) }
    }

    func hideGroupMessages(_ id: String, messages: [String]) throws {
        try transaction {
            for message in messages {
                if var row = try groupMessage(id, message) {
                    row.hidden = true
                    try saveGroupMessage(row, in: id)
                }
            }
        }
    }

    @discardableResult
    private func cancelGroupPhoto(_ cancel: AlbumCancellation, author: String, group: inout GroupSnapshot) throws -> Bool {
        let key = author + "/" + cancel.album
        var positions = group.cancelledPhotos ?? [:]
        guard positions[key, default: []].insert(cancel.position).inserted else { return false }
        group.cancelledPhotos = positions
        let id = group.id
        let query = FetchDescriptor<LocalGroupMessageRecord>(predicate: #Predicate { $0.groupID == id })
        for record in try context.fetch(query) {
            var photo = try decodeGroupMessage(record)
            guard photo.line.author == author, photo.line.album?.id == cancel.album,
                  let position = photo.line.album?.plan?.position else { continue }
            photo.cancelledPositions = positions[key]
            if position == cancel.position {
                photo.hidden = true
                photo.pending = false
                let lineID = photo.id
                let packets = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                    $0.wireGroup == id && $0.groupLineID == lineID && $0.outgoing && $0.pending
                })
                for packet in try context.fetch(packets) {
                    packet.pending = false
                    cancelledTransfers.insert(packet.eventID)
                }
            }
            try saveGroupMessage(photo, in: id)
        }
        try saveGroup(group)
        return true
    }

    func deleteOwnGroupMessages(_ id: String, messages: [String], own: String, name: String) throws {
        guard var group = try group(id), !group.closed, !group.invited, group.members.contains(own) else {
            throw ImportError.invalid
        }
        try transaction {
            for message in messages {
                guard var row = try groupMessage(id, message), row.line.author == own, !row.deleted,
                      row.line.system != true else { throw ImportError.invalid }
                if let part = row.line.album, part.plan != nil {
                    let packets = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                        $0.wireGroup == id && $0.groupLineID == message && $0.outgoing && $0.pending
                    })
                    if try row.pending || !context.fetch(packets).isEmpty {
                        let cancel = AlbumCancellation(album: part.id, position: part.position)
                        try cancelGroupPhoto(cancel, author: own, group: &group)
                        let wire = GroupWire(op: row.directMesh == true ? "meshAlbumCancel" : "albumCancel",
                                             group: id, value: cancel.encoded, author: own)
                        if row.directMesh == true || group.owner == own {
                            _ = try broadcast(wire, targets: group.members.subtracting([own]), own: own)
                        } else {
                            try queueGroup(wire, to: group.owner, own: own)
                        }
                        continue
                    }
                }
                let wire = GroupWire(op: "removeLine", group: id, author: message)
                if group.owner == own {
                    guard try administer(wire, group: &group, actor: own, own: own, name: name,
                                         packet: nil, reference: nil, file: nil) else { throw ImportError.invalid }
                } else if row.pending {
                    group.pendingRemovals = (group.pendingRemovals ?? []).union([message])
                } else {
                    try queueGroup(wire, to: group.owner, own: own)
                }
                if let updated = try groupMessage(id, message) { row = updated }
                row.hidden = true
                try saveGroupMessage(row, in: id)
            }
            try saveGroup(group)
        }
    }

    func reactToGroupAlbum(_ group: String, ids: [String], own: String, name: String, emoji: String) throws {
        let items = try ids.compactMap { try groupMessage(group, $0) }.filter { !$0.deleted && !$0.hidden }
        let changes = AlbumReactions.targets(items, emoji: emoji) { $0.reactions[own]?.contains(emoji) == true }
        try transaction {
            for item in changes {
                try applyGroupAction(.init(op: "react", group: group, value: emoji, author: item.id),
                                     own: own, name: name, file: nil)
            }
        }
    }

    func groupAction(_ wire: GroupWire, own: String, name: String, file: OutgoingFile? = nil) throws {
        try transaction { try applyGroupAction(wire, own: own, name: name, file: file) }
    }

    func groupAlbum(_ wire: GroupWire, own: String, name: String, files: [OutgoingFile]) throws {
        guard wire.op == "say", (1...10).contains(files.count), files.allSatisfy({ $0.mime.hasPrefix("image/") }) else { throw ImportError.invalid }
        let album = ChatEvent.identifier()
        let ratios = OutgoingFile.albumRatios(files)
        try transaction {
            for (index, file) in files.enumerated() {
                let part = GroupWire.AlbumPart(id: album, position: index,
                    layout: ratios.map { AlbumPlan(ratios: $0, position: index).encoded })
                let members: Set<String> = files.count > 1 ? [part.token] : []
                let item = GroupWire(op: "say", group: wire.group, value: index == 0 ? wire.value : "",
                                     members: members, author: index == 0 ? wire.author : "")
                try applyGroupAction(item, own: own, name: name, file: file)
            }
        }
    }

    private func applyGroupAction(_ wire: GroupWire, own: String, name: String, file: OutgoingFile?) throws {
        guard var group = try group(wire.group), !group.closed else { throw ImportError.invalid }
        if group.invited {
            guard group.relayBroker == nil, !group.requested, ["join", "declineInvite"].contains(wire.op), file == nil else {
                throw ImportError.invalid
            }
            try queueGroup(.init(op: wire.op, group: group.id, version: group.invitationRevision),
                           to: group.owner, own: own)
            group.requested = wire.op == "join"
            group.closed = wire.op == "declineInvite"
            try saveGroup(group)
            return
        }
        guard group.members.contains(own) else { throw ImportError.invalid }
        let others = group.members.subtracting([own])
        // Advertise the progressive protocol only. Shared-feed and partial relay use separate Android capabilities.
        if wire.op == "say", !others.isEmpty, others.isSubset(of: group.progressivePeers ?? []), others.isSubset(of: knownGroupRoutes) {
            let reference = file?.reference
            guard wire.value.utf16.count <= 3_000, !wire.value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || reference != nil else { throw ImportError.invalid }
            let line = GroupWire.Line(id: ChatEvent.identifier(), author: own, name: name, text: wire.value,
                                      time: Date().millisecondsSinceEpoch, attachment: reference, album: wire.albumPart(file: reference))
            let reply = try groupReply(group.id, target: wire.author)
            let encodedReply = try reply.map { String(decoding: try encoder.encode($0), as: UTF8.self) } ?? ""
            let mesh = GroupWire(op: "meshLine", group: group.id, value: encodedReply, line: line, version: 1, author: wire.author)
            let packets = try others.sorted().map { try queueGroup(mesh, to: $0, own: own, reference: reference, file: file?.bytes) }
            try saveGroupMessage(.init(line: line, packet: packets.first, reply: reply, pending: true,
                                       meshDeliveryPackets: packets, directMesh: true), in: group.id)
            group.activity = .now
            try saveGroup(group)
            return
        }
        if group.owner == own {
            let sent = try administer(wire, group: &group, actor: own, own: own, name: name,
                                      packet: nil, reference: file?.reference, file: file?.bytes)
            if !sent { throw ImportError.invalid }
            return
        }
        guard ["say", "leave", "editLine", "removeLine", "react", "pin", "contactAsk", "contactAccept",
               "contactDecline", "inviteSuggest", "inviteWithdraw"].contains(wire.op) else { throw ImportError.invalid }

        if wire.op == "inviteSuggest" {
            guard let target = wire.members.first, wire.members.count == 1, GroupWire.validMember(target),
                  !group.members.contains(target), group.proposals.count < 150, ChatEvent.validID(wire.author)
            else { throw ImportError.invalid }
            group.proposals.append(.init(id: wire.author, proposer: own, target: target, name: wire.value,
                                         relayAvailable: wire.version == 1, updatedAt: Date().millisecondsSinceEpoch))
        } else if wire.op == "inviteWithdraw" {
            guard let index = group.proposals.firstIndex(where: { $0.id == wire.author && $0.proposer == own
                && $0.status == "WAITING" }) else { throw ImportError.invalid }
            group.proposals[index].status = "WITHDRAWN"
        } else if wire.op.hasPrefix("contact") {
            guard group.members.contains(wire.author), wire.author != own else { throw ImportError.invalid }
            if wire.op == "contactAsk" {
                group.requestedContacts.insert(wire.author)
            } else {
                try resolveGroupContact(wire, group: &group, own: own)
            }
        }

        let reference = file?.reference
        let packet: String
        if ["contactAsk", "contactAccept", "contactDecline"].contains(wire.op),
           try canUseGroupMesh(group.id, peer: wire.author, own: own) {
            let direct = GroupWire(op: wire.op, group: wire.group, value: wire.value, author: own)
            packet = try queueGroup(direct, to: wire.author, own: own)
        } else {
            packet = try queueGroup(wire, to: group.owner, own: own, reference: reference, file: file?.bytes)
        }
        if wire.op == "say" {
            guard wire.value.utf16.count <= 3_000, !wire.value.isEmpty || reference != nil else {
                throw ImportError.invalid
            }
            let row = GroupWire.Line(id: GroupWire.lineID(sender: own, packet: packet), author: own, name: name,
                                     text: wire.value, time: Date().millisecondsSinceEpoch, attachment: reference, album: wire.albumPart(file: reference))
            try saveGroupMessage(.init(line: row, packet: packet, reply: groupReply(group.id, target: wire.author),
                                       pending: true), in: group.id)
        } else if wire.op == "leave" {
            group.members.remove(own)
            group.closed = true
        }
        group.activity = .now
        try saveGroup(group)
    }

    func resolveGroupProposal(_ id: String, proposal: String, accept: Bool, reachable: Bool, own: String, grant: GroupInvitationGrant? = nil) throws {
        guard var group = try group(id), group.owner == own, !group.closed,
              let index = group.proposals.firstIndex(where: { $0.id == proposal && $0.status == "WAITING" })
        else { throw ImportError.invalid }
        let request = group.proposals[index]
        if accept {
            guard reachable || (grant != nil && request.relayAvailable == true),
                  !group.members.contains(request.target), !group.pending.contains(request.target),
                  group.members.count + group.pending.count < 100 else { throw ImportError.transport }
        }
        try transaction {
            group.proposals[index].status = accept ? "SENT" : "REJECTED"
            if accept {
                group.pending.insert(request.target)
                group.names[request.target] = request.name
                if let grant {
                    guard grant.group == id, grant.admin.id == own, grant.guest == request.target,
                          grant.broker == request.proposer, grant.request == request.id,
                          grant.revision == group.sequence + 1, grant.verified(now: Date().millisecondsSinceEpoch) else { throw ImportError.invalid }
                    group.sequence = grant.revision
                    group.proposals[index].relayVersion = grant.revision
                    group.proposals[index].updatedAt = Date().millisecondsSinceEpoch
                    let value = String(decoding: try encoder.encode(grant), as: UTF8.self)
                    try queueGroup(.init(op: "inviteGrant", group: id, value: value), to: request.proposer, own: own)
                } else {
                    try sendInvitations(group, targets: [request.target], own: own)
                }
            }
            try queueGroup(.init(op: "inviteDecision", group: group.id, value: group.proposals[index].status,
                                 members: [request.target], author: request.id), to: request.proposer, own: own)
            try saveGroup(group)
        }
    }

    private func groupRecord(_ id: String) throws -> LocalGroupRecord? {
        var query = FetchDescriptor<LocalGroupRecord>(predicate: #Predicate { $0.groupID == id })
        query.fetchLimit = 1
        return try context.fetch(query).first
    }

    private func decodeGroup(_ row: LocalGroupRecord) throws -> GroupSnapshot {
        try openGroupBlob(row.payload, key: "group:" + row.groupID)
    }

    private func saveGroup(_ value: GroupSnapshot) throws {
        var group = value
        let row = try groupRecord(group.id)
        if let row {
            let old = try decodeGroup(row)
            if old.members != group.members || group.closed && !old.closed {
                group.progressivePeers = nil
                group.progressiveProbes = nil
                let removed = group.closed ? old.members : old.members.subtracting(group.members)
                if !removed.isEmpty {
                    let id = group.id
                    let query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.wireGroup == id && $0.outgoing && $0.pending })
                    for packet in try context.fetch(query) where removed.contains(packet.peer) {
                        if try decode(packet).meshWire != nil {
                            packet.pending = false
                            try updateMeshDelivery(packet)
                        }
                    }
                }
            }
        }
        let encrypted = try sealGroupBlob(group, key: "group:" + group.id)
        if let row {
            row.activity = group.activity
            row.payload = encrypted
        } else {
            context.insert(LocalGroupRecord(groupID: group.id, activity: group.activity, payload: encrypted))
        }
    }

    private func openGroupBlob<Value: Decodable>(_ bytes: Data, key context: String) throws -> Value {
        let clear = try AES.GCM.open(.init(combined: bytes), using: key, authenticating: Data(context.utf8))
        return try JSONDecoder().decode(Value.self, from: clear)
    }

    private func sealGroupBlob<Value: Encodable>(_ value: Value, key context: String) throws -> Data {
        guard let data = try AES.GCM.seal(encoder.encode(value), using: key,
                                          authenticating: Data(context.utf8)).combined else { throw ImportError.invalid }
        return data
    }

    private func groupMessageRecord(_ group: String, _ id: String) throws -> LocalGroupMessageRecord? {
        let storageID = group + "/" + id
        var query = FetchDescriptor<LocalGroupMessageRecord>(predicate: #Predicate { $0.storageID == storageID })
        query.fetchLimit = 1
        return try context.fetch(query).first
    }

    private func decodeGroupMessage(_ row: LocalGroupMessageRecord) throws -> GroupMessage {
        let id = row.storageID as NSString
        let encrypted = row.payload
        if let cached = groupMessageCache.object(forKey: id), cached.encrypted == encrypted { return cached.value }
        let message: GroupMessage
        do {
            message = try openGroupBlob(encrypted, key: "group-line:" + row.storageID)
            guard row.storageID == row.groupID + "/" + message.id else { throw ImportError.invalid }
        } catch {
            throw HistoryReadFailure(stage: "group-line", reason: String(describing: type(of: error)))
        }
        groupMessageCache.setObject(CachedChatPayload(encrypted, message), forKey: id, cost: encrypted.count)
        return message
    }

    func groupMessage(_ group: String, _ id: String) throws -> GroupMessage? {
        try groupMessageRecord(group, id).map(decodeGroupMessage)
    }

    private func updateUnseenGroupReaction(_ row: inout GroupMessage, actor: String, own: String, version: Int64,
                                           values: Set<String>, previous: Set<String>) {
        guard actor != own, row.line.author == own, !row.deleted, !row.hidden else { return }
        var pending = row.unseenReactions ?? [:]
        let kept = pending[actor] != nil && !values.intersection(previous).isEmpty
        pending[actor] = kept || !values.subtracting(previous).isEmpty ? version : nil
        row.unseenReactions = pending
    }

    private func saveGroupMessage(_ original: GroupMessage, in group: String) throws {
        var item = original
        if let part = item.line.album, part.plan != nil, let positions = try self.group(group)?.cancelledPhotos?[item.line.author + "/" + part.id] {
            item.cancelledPositions = positions
            if positions.contains(part.position) { item.hidden = true; item.pending = false }
        }
        let id = group + "/" + item.line.id
        let encrypted = try sealGroupBlob(item, key: "group-line:" + id)
        if let row = try groupMessageRecord(group, item.line.id) {
            let previous = try decodeGroupMessage(row)
            guard previous.line.author == item.line.author else {
                throw HistoryReadFailure(stage: "group-line", reason: "author-conflict")
            }
            row.payload = encrypted
            row.time = item.line.time
            row.unseenReaction = item.unseenReactions?.isEmpty == false && !item.deleted && !item.hidden
            if item.deleted || item.hidden { row.unread = false }
        } else {
            let row = LocalGroupMessageRecord(storageID: id, groupID: group, time: item.line.time, payload: encrypted)
            row.unseenReaction = item.unseenReactions?.isEmpty == false
            context.insert(row)
        }
    }

    @discardableResult
    private func queueGroup(_ wire: GroupWire, to target: String, own: String,
                            reference: ChatEvent.AttachmentReference? = nil, file: Data? = nil) throws -> String {
        let text = String(decoding: try encoder.encode(wire.forTransport), as: UTF8.self)
        let event = ChatEvent(peer: target, own: own, text: text, messageId: ChatEvent.identifier(),
                              kind: "GROUP", revision: 0, attachment: reference)
        try event.validate(from: own, to: target)
        try insert(event, peer: target, outgoing: true, file: file)
        return event.id
    }

    private func sendInvitations(_ group: GroupSnapshot, targets: Set<String>, own: String) throws {
        for target in targets.sorted() {
            try queueGroup(.init(op: "invite", group: group.id, value: group.title, version: group.sequence),
                           to: target, own: own)
            let notice = ChatEvent(peer: target, own: own, text: "Приглашение в группу · \(group.title)\nsubmarine://group/\(group.id)")
            try insert(notice, peer: target, outgoing: true)
        }
    }

    private func broadcast(_ wire: GroupWire, targets: Set<String>, own: String,
                           reference: ChatEvent.AttachmentReference? = nil, file: Data? = nil) throws -> String? {
        var attachmentPacket: String?
        for target in targets.subtracting([own]).sorted() {
            let packet = try queueGroup(wire, to: target, own: own, reference: reference, file: file)
            if attachmentPacket == nil { attachmentPacket = packet }
        }
        return attachmentPacket
    }

    private func roster(_ group: GroupSnapshot) throws -> GroupWire {
        let names = group.names.filter { group.members.contains($0.key) }
        return GroupWire(op: "roster", group: group.id, value: group.status, members: group.members,
                         version: group.sequence, author: String(decoding: try encoder.encode(names), as: UTF8.self))
    }

    private func groupReply(_ group: String, target: String) throws -> ChatEvent.ReplyReference? {
        guard ChatEvent.validID(target), let line = try groupMessage(group, target), !line.deleted else { return nil }
        return .init(messageId: line.id, author: line.line.author, excerpt: String(line.line.text.prefix(250)),
                     attachmentName: line.line.attachment?.displayName ?? "")
    }

    private func updateSentProposals(group: inout GroupSnapshot, target: String, status: String, own: String) throws {
        for index in group.proposals.indices where group.proposals[index].target == target && group.proposals[index].status == "SENT" {
            group.proposals[index].status = status
            let proposal = group.proposals[index]
            try queueGroup(.init(op: "inviteDecision", group: group.id, value: status, members: [target], author: proposal.id),
                           to: proposal.proposer, own: own)
        }
    }

    @discardableResult
    private func administer(_ action: GroupWire, group: inout GroupSnapshot, actor: String, own: String, name: String,
                            packet: String?, reference: ChatEvent.AttachmentReference?, file: Data?, sentAt: Int64? = nil) throws -> Bool {
        guard !group.closed else { return false }
        let ownerActing = actor == own
        let member = group.members.contains(actor)
        let rev = group.sequence + 1
        var outgoing = action
        outgoing.version = rev
        var targets = group.members
        var usesFile = false

        switch action.op {
        case "join", "declineInvite":
            guard reference == nil, group.pending.contains(actor), action.version >= (group.revoked[actor] ?? 0)
            else { return false }
            group.pending.remove(actor)
            try updateSentProposals(group: &group, target: actor,
                                    status: action.op == "join" ? "ACCEPTED" : "DECLINED", own: own)
            if action.op == "join" {
                group.members.insert(actor)
                group.names[actor] = name
                group.rosterRevision = rev
                group.sequence = rev
                outgoing = try roster(group)
                targets = group.members
            } else {
                try saveGroup(group)
                return true
            }
        case "leave", "kick":
            let target = action.op == "leave" ? actor : action.value
            guard reference == nil, target != own, group.members.contains(target),
                  action.op == "leave" || ownerActing else { return false }
            group.members.remove(target)
            group.contactRequests.removeValue(forKey: target)
            group.requestedContacts.remove(target)
            group.rosterRevision = rev
            group.sequence = rev
            outgoing = try roster(group)
        case "delete":
            guard ownerActing else { return false }
            group.closed = true
            targets.formUnion(group.pending)
        case "status":
            guard ownerActing, action.value.utf16.count <= 80, reference == nil else { return false }
            group.status = action.value
            group.statusRevision = rev
        case "avatar", "wallpaper":
            guard ownerActing, reference == nil || reference?.mime == "image/jpeg" else { return false }
            usesFile = true
        case "say":
            guard member, action.value.utf16.count <= 3_000,
                  !action.value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || reference != nil else { return false }
            let row = GroupWire.Line(id: packet.map { GroupWire.lineID(sender: actor, packet: $0) } ?? ChatEvent.identifier(),
                                     author: actor, name: name, text: action.value, time: Self.timelineTime(sentAt ?? Date().millisecondsSinceEpoch),
                                     attachment: reference, album: action.albumPart(file: reference))
            let previous = try groupMessage(group.id, row.id)
            if let previous {
                guard previous.line.author == actor, previous.line.text == row.text,
                      previous.line.attachment == reference, !previous.deleted else { return false }
            }
            if let part = row.album, part.plan != nil,
               group.cancelledPhotos?[actor + "/" + part.id]?.contains(part.position) == true { return true }
            let reply = try groupReply(group.id, target: action.author)
            let replyText = try reply.map { String(decoding: try encoder.encode($0), as: UTF8.self) } ?? ""
            outgoing = .init(op: "line", group: group.id, value: replyText, line: row, version: rev, author: action.author)
            var copy = try broadcast(outgoing, targets: targets, own: own, reference: reference, file: file)
            if copy == nil, packet == nil, reference != nil, file != nil {
                // A group with only its owner still needs a local encrypted attachment.
                copy = try queueGroup(outgoing, to: Self.savedPeer, own: own, reference: reference, file: file)
            }
            if previous == nil {
                try saveGroupMessage(.init(line: row, packet: packet ?? copy, reply: reply), in: group.id)
            }
            group.sequence = rev
            group.activity = .now
            try saveGroup(group)
            return true
        case "albumCancel":
            guard member, reference == nil, action.line == nil, let cancel = AlbumCancellation(action.value) else { return false }
            if try cancelGroupPhoto(cancel, author: actor, group: &group) {
                let notice = GroupWire(op: "albumCancel", group: group.id, value: cancel.encoded, author: actor)
                _ = try broadcast(notice, targets: targets.subtracting([own, actor]), own: own)
            }
            return true
        case "react", "pin", "editLine", "removeLine":
            guard member, reference == nil, var row = try groupMessage(group.id, action.author),
                  !row.deleted, row.line.system != true else { return false }
            if action.op == "react" {
                guard ChatEvent.reactions.contains(action.value) else { return false }
                let previousMarks = row.reactions[actor] ?? []
                var marks = previousMarks
                if marks.contains(action.value) { marks.remove(action.value) } else { marks.insert(action.value) }
                row.reactions[actor] = marks
                row.reactionRevisions[actor] = rev
                updateUnseenGroupReaction(&row, actor: actor, own: own, version: rev, values: marks,
                                          previous: previousMarks)
                outgoing = .init(op: "mark", group: group.id, value: marks.sorted().last ?? "", line: row.line,
                                 members: marks, version: rev, author: actor)
            } else if action.op == "pin" {
                guard let pinned = Bool(action.value) else { return false }
                row.pinned = pinned
                row.pinRevision = rev
                outgoing = .init(op: "pinState", group: group.id, value: action.value, version: rev, author: row.id)
            } else {
                guard row.line.author == actor else { return false }
                if action.op == "editLine" {
                    guard row.line.attachment?.isVideoCircle != true, action.value.utf16.count <= 3_000,
                          !action.value.isEmpty || row.line.attachment != nil else { return false }
                    row.line.text = action.value
                } else { row.deleted = true }
                row.editedRevision = rev
            }
            try saveGroupMessage(row, in: group.id)
        case "contactAsk", "contactAccept", "contactDecline":
            guard member, group.members.contains(action.author), action.author != actor, reference == nil else { return false }
            if action.op == "contactDecline" { guard action.value.isEmpty else { return false } }
            else {
                guard (try? Invitation.parse(action.value, own: ownerActing ? "" : own))?.id == actor else { return false }
            }
            if action.author == own {
                guard action.op == "contactAsk" else { return false }
                guard group.resolvedContactRequests?[actor] != Invitation.digest(Data(action.value.utf8)) else { return true }
                group.contactRequests[actor] = action.value
                group.activity = .now
                try saveGroup(group)
                return true
            }
            if ownerActing {
                guard action.op != "contactAsk" else { return false }
                try resolveGroupContact(action, group: &group, own: own)
                try saveGroup(group)
            }
            try queueGroup(.init(op: action.op, group: group.id, value: action.value, author: actor),
                           to: action.author, own: own)
            return true
        case "inviteSuggest", "inviteWithdraw":
            guard !ownerActing, member, reference == nil, action.members.count == 1, let target = action.members.first,
                  GroupWire.validMember(target), own != target, actor != target, ChatEvent.validID(action.author)
            else { return false }
            if action.op == "inviteSuggest" {
                guard !group.proposals.contains(where: { $0.id == action.author }), (1...32).contains(action.value.utf16.count),
                      group.proposals.count < 150 else { return false }
                let open = group.proposals.filter { $0.status == "WAITING" }
                if group.members.contains(target) || group.pending.contains(target) || open.contains(where: { $0.target == target })
                    || open.count >= 30 || open.filter({ $0.proposer == actor }).count >= 10 {
                    try queueGroup(.init(op: "inviteDecision", group: group.id, value: "REJECTED",
                                         members: [target], author: action.author), to: actor, own: own)
                    return true
                }
                group.proposals.append(.init(id: action.author, proposer: actor, target: target, name: action.value,
                                             relayAvailable: action.version == 1, updatedAt: Date().millisecondsSinceEpoch))
            } else {
                if let index = group.proposals.firstIndex(where: { $0.id == action.author }) {
                    guard group.proposals[index].proposer == actor, group.proposals[index].target == target,
                          group.proposals[index].status == "WAITING" else { return false }
                    group.proposals[index].status = "WITHDRAWN"
                } else if group.proposals.count < 150 {
                    group.proposals.append(.init(id: action.author, proposer: actor, target: target,
                                                 name: group.name(target), status: "WITHDRAWN"))
                }
            }
            group.activity = .now
            try saveGroup(group)
            return true
        default: return false
        }

        let copy = try broadcast(outgoing, targets: targets, own: own,
                                 reference: usesFile ? reference : nil, file: usesFile ? file : nil)
        if action.op == "avatar" { group.avatarEvent = copy; group.avatarRevision = rev }
        if action.op == "wallpaper" { group.wallpaperEvent = copy; group.wallpaperRevision = rev }
        if ["join", "leave", "kick"].contains(action.op) {
            let person = action.op == "kick" ? action.value : actor
            let system = GroupWire.Line(id: ChatEvent.identifier(), author: person, name: group.name(person), text: "",
                                        time: Date().millisecondsSinceEpoch)
            try saveMemberEvent(system, action: action.op, group: group.id)
            _ = try broadcast(.init(op: "memberEvent", group: group.id, value: action.op, line: system, version: rev),
                              targets: group.members, own: own)
        }
        group.sequence = rev
        group.activity = .now
        try saveGroup(group)
        return true
    }

    private func saveMemberEvent(_ row: GroupWire.Line, action: String, group: String) throws {
        var notice = row
        notice.system = true
        switch action {
        case "join": notice.text = "\(row.name) присоединился к группе"
        case "leave": notice.text = "\(row.name) вышел из группы"
        case "kick": notice.text = "\(row.name) исключён из группы"
        default: return
        }
        try saveGroupMessage(.init(line: notice), in: group)
    }

    private func acceptGroupContact(_ wire: GroupWire, group: inout GroupSnapshot, own: String) throws {
        if wire.op == "contactDecline" {
            guard wire.value.isEmpty else { return }
            group.requestedContacts.remove(wire.author)
        } else {
            guard let contact = try? Invitation.parse(wire.value, own: own), contact.id == wire.author else { return }
            if wire.op == "contactAsk" {
                guard group.resolvedContactRequests?[wire.author] != Invitation.digest(Data(wire.value.utf8)) else { return }
                group.contactRequests[wire.author] = wire.value
            } else {
                guard group.requestedContacts.remove(wire.author) != nil else { return }
                try addGroupContact(contact, raw: wire.value)
                if let request = group.contactRequests.removeValue(forKey: wire.author) {
                    group.resolvedContactRequests = (group.resolvedContactRequests ?? [:]).merging([wire.author: Invitation.digest(Data(request.utf8))]) { _, latest in latest }
                }
            }
        }
        group.activity = .now
    }

    private func resolveGroupContact(_ wire: GroupWire, group: inout GroupSnapshot, own: String) throws {
        guard let request = group.contactRequests[wire.author] else { throw ImportError.invalid }
        let accepted = wire.op == "contactAccept"
        if accepted {
            let contact = try Invitation.parse(request, own: own)
            guard contact.id == wire.author else { throw ImportError.invalid }
            try addGroupContact(contact, raw: request)
        }
        group.resolvedContactRequests = (group.resolvedContactRequests ?? [:]).merging([wire.author: Invitation.digest(Data(request.utf8))]) { _, latest in latest }
        group.contactRequests.removeValue(forKey: wire.author)
        group.requestedContacts.remove(wire.author)
        group.activity = .now
        let name = group.name(wire.author)
        let notice = GroupWire.Line(id: ChatEvent.identifier(), author: own, name: name,
                                    text: accepted ? "Заявка в контакты от \(name) одобрена" : "Заявка в контакты от \(name) отклонена",
                                    time: group.activity.millisecondsSinceEpoch, system: true)
        try saveGroupMessage(.init(line: notice), in: group.id)
    }

    func saveVerifiedContact(_ invite: Invitation, own: String, mutual: Bool = false) throws {
        let raw = Invitation.prefix + invite.wire(signature: invite.signature).base64URL
        let peer = try Invitation.parse(raw, own: own)
        let id = peer.id
        var query = FetchDescriptor<Contact>(predicate: #Predicate { $0.fingerprint == id })
        query.fetchLimit = 1
        try transaction {
            if let existing = try context.fetch(query).first {
                let previous = try Invitation.parse(existing.invitation, own: own)
                guard previous.signingKey == peer.signingKey else { throw ImportError.invalid }
                if previous.version <= peer.version {
                    existing.name = peer.name
                    existing.invitation = raw
                }
                if mutual { existing.mutualInvitationConfirmed = true }
            } else {
                let contact = Contact(peer, raw: raw)
                contact.mutualInvitationConfirmed = mutual ? true : nil
                context.insert(contact)
            }
        }
    }

    func confirmMutualContact(_ id: String) throws {
        var query = FetchDescriptor<Contact>(predicate: #Predicate { $0.fingerprint == id })
        query.fetchLimit = 1
        if let contact = try context.fetch(query).first, contact.mutualInvitationConfirmed != true {
            try transaction { contact.mutualInvitationConfirmed = true }
        }
    }

    private func addGroupContact(_ peer: Invitation, raw: String) throws {
        let id = peer.id
        var query = FetchDescriptor<Contact>(predicate: #Predicate { $0.fingerprint == id })
        query.fetchLimit = 1
        if try context.fetch(query).isEmpty { context.insert(Contact(peer, raw: raw)) }
    }

    private func hasPersonalGroupRoute(_ peer: String, own: String) throws -> Bool {
        var query = FetchDescriptor<Contact>(predicate: #Predicate { $0.fingerprint == peer })
        query.fetchLimit = 1
        guard let contact = try context.fetch(query).first,
              let invitation = try? Invitation.parse(contact.invitation, own: own) else { return false }
        return invitation.version == 2
    }

    @discardableResult
    private func applyGroupRelay(_ wire: GroupWire, sender: String, own: String) throws -> Bool {
        let now = Date().millisecondsSinceEpoch
        let existing = try group(wire.group)
        if wire.op == "inviteRelay" || wire.op == "inviteGrant" {
            guard let grant = try? JSONDecoder().decode(GroupInvitationGrant.self, from: Data(wire.value.utf8)),
                  grant.group == wire.group, grant.verified(now: now) else { return false }
            if wire.op == "inviteGrant" {
                guard let group = existing, !group.closed, !group.invited, group.owner == sender,
                      grant.admin.id == sender, grant.broker == own, group.members.contains(own),
                      group.proposals.contains(where: {
                          $0.id == grant.request && $0.target == grant.guest && $0.proposer == own && $0.status != "REJECTED"
                      }), try hasPersonalGroupRoute(grant.guest, own: own) else { return false }
                try queueGroup(.init(op: "inviteRelay", group: wire.group, value: wire.value), to: grant.guest, own: own)
                return true
            }
            guard grant.guest == own, grant.broker == sender, try hasPersonalGroupRoute(sender, own: own) else { return false }
            if let group = existing {
                guard group.owner == grant.admin.id, group.sequence <= grant.revision,
                      group.invited || group.closed else { return false }
                if group.sequence == grant.revision && !grant.revoked {
                    guard group.invited, !group.closed, !group.requested, group.relayRequest == grant.request,
                          (group.relayExpiresAt ?? 0) < grant.expiresAt else { return false }
                }
            }
            var group = existing ?? GroupSnapshot(id: grant.group, owner: grant.admin.id, title: grant.title, members: [grant.admin.id])
            group.title = grant.title
            group.invited = true
            group.closed = grant.revoked
            group.requested = false
            group.sequence = grant.revision
            group.invitationRevision = grant.revision
            group.names[grant.admin.id] = grant.admin.name
            group.relayBroker = grant.broker
            group.relayRequest = grant.request
            group.relayExpiresAt = grant.expiresAt
            group.scopedCredentials = grant.revoked ? [:] : [
                grant.admin.id: Invitation.prefix + grant.admin.wire(signature: grant.admin.signature).base64URL
            ]
            group.activity = .now
            try saveGroup(group)
            return true
        }
        guard ["inviteRelayAnswer", "inviteGrantAnswer"].contains(wire.op), var group = existing,
              !group.closed, !group.invited,
              let answer = try? JSONDecoder().decode(GroupInvitationAnswer.self, from: Data(wire.value.utf8)),
              answer.group == group.id, answer.admin == group.owner, group.members.contains(answer.broker),
              !group.members.contains(answer.guest.id), answer.verified(),
              let proposal = group.proposals.first(where: { $0.id == answer.request && $0.proposer == answer.broker && $0.target == answer.guest.id })
        else { return false }
        if wire.op == "inviteRelayAnswer" {
            guard answer.broker == own, answer.guest.id == sender, ["WAITING", "SENT"].contains(proposal.status) else { return false }
            try queueGroup(.init(op: "inviteGrantAnswer", group: group.id, value: wire.value), to: group.owner, own: own)
            return true
        }
        guard group.owner == own, sender == proposal.proposer, proposal.status == "SENT", group.pending.contains(proposal.target),
              proposal.relayVersion == answer.revision, let updated = proposal.updatedAt,
              (0...GroupInvitationGrant.validity).contains(now - updated),
              answer.revision >= (group.revoked[proposal.target] ?? 0) else { return false }
        if answer.accepted {
            group.scopedCredentials = (group.scopedCredentials ?? [:]).merging([
                answer.guest.id: Invitation.prefix + answer.guest.wire(signature: answer.guest.signature).base64URL
            ]) { _, new in new }
        }
        let action = GroupWire(op: answer.accepted ? "join" : "declineInvite", group: group.id, version: answer.revision)
        return try administer(action, group: &group, actor: answer.guest.id, own: own, name: answer.guest.name,
                              packet: nil, reference: nil, file: nil)
    }

    func answerGroupRelay(_ id: String, answer: GroupInvitationAnswer, own: String) throws {
        guard var group = try group(id), group.invited, !group.closed, !group.requested,
              group.owner == answer.admin, group.relayBroker == answer.broker, group.relayRequest == answer.request,
              group.invitationRevision == answer.revision, answer.guest.id == own,
              (group.relayExpiresAt ?? 0) >= Date().millisecondsSinceEpoch,
              answer.verified(), try hasPersonalGroupRoute(answer.broker, own: own) else { throw ImportError.invalid }
        try transaction {
            let value = String(decoding: try encoder.encode(answer), as: UTF8.self)
            try queueGroup(.init(op: "inviteRelayAnswer", group: id, value: value), to: answer.broker, own: own)
            group.requested = answer.accepted
            group.closed = !answer.accepted
            try saveGroup(group)
        }
    }

    private func applyGroupPacket(_ event: ChatEvent, sender: String, own: String, personName: String, file: Data?) throws {
        let wire = try GroupWire.parse(event.text)
        if event.relayInvitationWire != nil {
            _ = try applyGroupRelay(wire, sender: sender, own: own)
            return
        }
        if wire.op == "directPin", let active = Bool(wire.value), wire.version > 0, event.attachment == nil,
           let row = try record(wire.group), row.visible, row.peer == sender {
            row.pinned = active
            return
        }

        let existing = try group(wire.group)
        if wire.op == "invite" {
            guard event.attachment == nil, (1...64).contains(wire.value.utf16.count),
                  existing == nil || (existing?.owner == sender && existing?.closed == true
                                      && wire.version > (existing?.rosterRevision ?? 0)) else { return }
            var invitation = existing ?? GroupSnapshot(id: wire.group, owner: sender, title: wire.value, members: [sender])
            invitation.title = wire.value
            invitation.invited = true
            invitation.closed = false
            invitation.requested = false
            invitation.members = [sender]
            invitation.names[sender] = personName
            invitation.invitationRevision = wire.version
            try saveGroup(invitation)
            let id = wire.group
            let current = event.id
            let query = FetchDescriptor<ChatRecord>(predicate: #Predicate {
                $0.wireGroup == id && !$0.outgoing && $0.peer == sender && $0.eventID != current
            }, sortBy: [SortDescriptor(\.ordinal)])
            for pending in try context.fetch(query) {
                let packet = try decode(pending)
                if (try? GroupWire.parse(packet.text).op) != "invite" {
                    try applyGroupPacket(packet, sender: sender, own: own, personName: personName,
                                         file: attachment(eventID: pending.eventID, usePreviewCache: false))
                }
            }
            return
        }
        guard var group = existing, !group.closed else { return }

        if wire.op == "meshAlbumCancel" {
            guard try acceptsMesh(wire, from: sender, own: own, attachment: event.attachment),
                  let cancel = AlbumCancellation(wire.value) else { return }
            try cancelGroupPhoto(cancel, author: sender, group: &group)
            return
        }
        if wire.op == "meshRouteAck" {
            guard !group.invited, group.members.contains(own), group.members.contains(sender),
                  sender != own, event.attachment == nil, wire.members == group.members, ["", "confirmed"].contains(wire.author),
                  knownGroupRoutes.contains(sender) else { return }
            group.progressivePeers = (group.progressivePeers ?? []).union([sender])
            group.progressiveProbes = (group.progressiveProbes ?? []).union([sender])
            if wire.author != "confirmed" {
                try queueGroup(.init(op: "meshRouteAck", group: group.id, members: group.members, author: "confirmed"), to: sender, own: own)
            }
            try saveGroup(group)
            return
        }
        if wire.op == "meshLine", let line = wire.line, try acceptsMesh(wire, from: sender, own: own, attachment: event.attachment) {
            if try groupMessage(group.id, line.id) != nil { return }
            let reply = (try? JSONDecoder().decode(ChatEvent.ReplyReference.self, from: Data(wire.value.utf8))).flatMap {
                $0.messageId == wire.author && $0.excerpt.utf16.count <= 500 && $0.attachmentName.utf16.count <= 180 ? $0 : nil
            }
            let clamped = GroupWire.Line(id: line.id, author: line.author, name: line.name, text: line.text,
                                        time: min(line.time, Date().millisecondsSinceEpoch), attachment: line.attachment, album: wire.albumPart(file: event.attachment))
            try saveGroupMessage(.init(line: clamped, packet: event.id, reply: reply, directMesh: true), in: group.id)
            group.activity = .now
            try saveGroup(group)
            return
        }
        if wire.op == "meshReaction", try acceptsMesh(wire, from: sender, own: own, attachment: event.attachment),
           var row = try groupMessage(group.id, wire.author), wire.version > (row.reactionRevisions[sender] ?? 0) {
            let marks = Set(wire.value.split(separator: " ").map(String.init))
            let previous = row.reactions[sender] ?? []
            if marks.isEmpty { row.reactions[sender] = nil } else { row.reactions[sender] = marks }
            row.reactionRevisions[sender] = wire.version
            updateUnseenGroupReaction(&row, actor: sender, own: own, version: wire.version, values: marks, previous: previous)
            try saveGroupMessage(row, in: group.id)
            return
        }
        if ["contactAsk", "contactAccept", "contactDecline"].contains(wire.op), wire.author == sender {
            guard try acceptsMesh(wire, from: sender, own: own, attachment: event.attachment) else { return }
            try acceptGroupContact(wire, group: &group, own: own)
            try saveGroup(group)
            return
        }
        if group.owner == own {
            _ = try administer(wire, group: &group, actor: sender, own: own, name: personName,
                               packet: event.id, reference: event.attachment, file: file, sentAt: event.timestamp)
            return
        }
        guard sender == group.owner else { return }
        switch wire.op {
        case "albumCancel":
            guard !group.invited, group.members.contains(own), group.members.contains(wire.author),
                  wire.line == nil, event.attachment == nil, let cancel = AlbumCancellation(wire.value) else { return }
            try cancelGroupPhoto(cancel, author: wire.author, group: &group)
            return
        case "revokeInvite":
            guard group.invited, wire.version > group.invitationRevision, event.attachment == nil else { return }
            group.closed = true
            group.rosterRevision = max(group.rosterRevision, wire.version)
        case "roster":
            guard wire.version > group.rosterRevision, wire.members.contains(sender), wire.members.allSatisfy(GroupWire.validMember),
                  wire.value.utf16.count <= 80, event.attachment == nil else { return }
            group.members = wire.members
            let names = (try? JSONDecoder().decode([String: String].self, from: Data(wire.author.utf8))) ?? group.names
            group.names = names.filter { group.members.contains($0.key) && (1...32).contains($0.value.utf16.count) }
            group.rosterRevision = wire.version
            group.invited = false
            group.requested = false
            group.publicApplication = nil
            group.closed = !wire.members.contains(own)
            group.status = wire.version >= group.statusRevision ? wire.value : group.status
            group.statusRevision = max(group.statusRevision, wire.version)
            group.contactRequests = group.contactRequests.filter { group.members.contains($0.key) }
            group.requestedContacts.formIntersection(group.members)
            group.resolvedContactRequests = group.resolvedContactRequests?.filter { group.members.contains($0.key) }
        case "delete":
            guard event.attachment == nil else { return }
            group.closed = true
        case "status":
            guard wire.version > group.statusRevision, wire.value.utf16.count <= 80, event.attachment == nil else { return }
            group.status = wire.value
            group.statusRevision = wire.version
        case "avatar", "wallpaper":
            guard event.attachment == nil || event.attachment?.mime == "image/jpeg" else { return }
            if wire.op == "avatar", wire.version > group.avatarRevision {
                group.avatarEvent = event.attachment == nil ? nil : event.id
                group.avatarRevision = wire.version
            } else if wire.op == "wallpaper", wire.version > group.wallpaperRevision {
                group.wallpaperEvent = event.attachment == nil ? nil : event.id
                group.wallpaperRevision = wire.version
            }
        case "line":
            guard let row = wire.line, row.valid, row.attachment == event.attachment,
                  !row.text.isEmpty || row.attachment != nil else { return }
            let existing = try groupMessage(group.id, row.id)
            if let existing, !existing.pending || existing.line.author != row.author { return }
            let reply = (try? JSONDecoder().decode(ChatEvent.ReplyReference.self, from: Data(wire.value.utf8)))
                .flatMap { item in
                    item.messageId == wire.author && item.excerpt.utf16.count <= 500 && item.attachmentName.utf16.count <= 180
                        ? item : nil
                }
            var message = existing ?? GroupMessage(line: row)
            message.line = GroupWire.Line(id: row.id, author: row.author, name: row.name, text: row.text,
                                          time: existing?.line.time ?? Self.timelineTime(row.time), attachment: row.attachment, album: wire.albumPart(file: event.attachment))
            message.packet = event.id
            message.reply = reply
            message.pending = false
            if group.pendingRemovals?.contains(row.id) == true, row.author == own {
                message.hidden = true
                try queueGroup(.init(op: "removeLine", group: group.id, author: row.id), to: group.owner, own: own)
                group.pendingRemovals?.remove(row.id)
            }
            try saveGroupMessage(message, in: group.id)
        case "memberEvent":
            guard let row = wire.line, row.valid, row.attachment == nil, event.attachment == nil else { return }
            try saveMemberEvent(row, action: wire.value, group: group.id)
        case "editLine", "removeLine", "pinState", "mark":
            let id = wire.op == "mark" ? wire.line?.id ?? "" : wire.author
            guard event.attachment == nil, wire.version > 0, var row = try groupMessage(group.id, id) else { return }
            switch wire.op {
            case "editLine", "removeLine":
                guard wire.version > row.editedRevision, wire.value.utf16.count <= 3_000 else { return }
                if wire.op == "editLine" { row.line.text = wire.value }
                else { row.deleted = true }
                row.editedRevision = wire.version
            case "pinState":
                guard wire.version > row.pinRevision, let pin = Bool(wire.value) else { return }
                row.pinned = pin
                row.pinRevision = wire.version
            default:
                guard GroupWire.validMember(wire.author), wire.version > (row.reactionRevisions[wire.author] ?? 0)
                else { return }
                let values = wire.members.isEmpty ? [wire.value] : Array(wire.members)
                let previous = row.reactions[wire.author] ?? []
                let marks = Set(values.filter { ChatEvent.reactions.contains($0) })
                row.reactions[wire.author] = marks
                row.reactionRevisions[wire.author] = wire.version
                updateUnseenGroupReaction(&row, actor: wire.author, own: own, version: wire.version, values: marks, previous: previous)
            }
            try saveGroupMessage(row, in: group.id)
        case "contactAsk", "contactAccept", "contactDecline":
            guard !group.invited, group.members.contains(wire.author), wire.author != own, event.attachment == nil else { return }
            try acceptGroupContact(wire, group: &group, own: own)
        case "inviteDecision":
            guard let index = group.proposals.firstIndex(where: { $0.id == wire.author && $0.proposer == own
                && wire.members == [$0.target] }), ["SENT", "REJECTED", "ACCEPTED", "DECLINED", "REVOKED"].contains(wire.value)
            else { return }
            group.proposals[index].status = wire.value
        default: return
        }
        group.activity = .now
        try saveGroup(group)
    }
}

private extension Date {
    var millisecondsSinceEpoch: Int64 { Int64(timeIntervalSince1970 * 1000) }
}


#if os(iOS)
private actor AttachmentPreviewReader {
    private let container: ModelContainer
    private let key: SymmetricKey

    init(container: ModelContainer, key: SymmetricKey) {
        self.container = container
        self.key = key
    }

    func read(eventID: String, reference: ChatEvent.AttachmentReference) throws -> Data? {
        try Task.checkCancellation()
        return try MediaPreviewCache.attachmentBytes(reference) {
            let context = ModelContext(container)
            var query = FetchDescriptor<ChatRecord>(predicate: #Predicate { $0.eventID == eventID })
            query.fetchLimit = 1
            guard let box = try context.fetch(query).first?.encryptedAttachment else { return nil }
            try Task.checkCancellation()
            return try AES.GCM.open(.init(combined: box), using: key,
                                    authenticating: Data(("attachment:" + eventID).utf8))
        }
    }
}
#endif

private struct HistoryReadFailure: LocalizedError {
    let stage: String
    let reason: String
    var errorDescription: String? {
        "Не удалось прочитать защищённую историю (\(stage), \(reason)). Данные сохранены."
    }
}

enum AlbumReactions {
    static func targets<T>(_ items: [T], emoji: String, contains: (T) -> Bool) -> [T] {
        let missing = items.filter { !contains($0) }
        return missing.isEmpty ? items : missing
    }

    static func common(_ photos: [[String: Set<String>]]) -> [String: Set<String>] {
        guard var result = photos.first else { return [:] }
        for photo in photos.dropFirst() {
            for actor in result.keys {
                result[actor]?.formIntersection(photo[actor] ?? [])
            }
        }
        return result.filter { !$0.value.isEmpty }
    }
}
