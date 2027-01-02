import Foundation
import CryptoKit

struct AlbumPlan: Equatable {
    let ratios: [Int]
    let position: Int
    var encoded: String { "photo-v1:" + ratios.map(String.init).joined(separator: ".") + ":\(position)" }

    init(ratios: [Int], position: Int) {
        self.ratios = ratios
        self.position = position
    }

    init?(_ value: String) {
        let fields = value.split(separator: ":", omittingEmptySubsequences: false)
        guard value.utf8.count <= 64, fields.count == 3, fields[0] == "photo-v1",
              let position = Int(fields[2]) else { return nil }
        let parts = fields[1].split(separator: ".", omittingEmptySubsequences: false)
        let ratios = parts.compactMap { Int($0) }
        guard parts.count == ratios.count, (2...10).contains(ratios.count),
              ratios.allSatisfy({ (30...300).contains($0) }), ratios.indices.contains(position) else { return nil }
        self.init(ratios: ratios, position: position)
    }

    static func slots(_ ratios: [Int], width: CGFloat, gap: CGFloat) -> [CGRect] {
        guard width > gap + 1, (2...10).contains(ratios.count) else { return [] }
        let sizes = ratios.map { CGFloat($0) / 100 }
        var result = Array(repeating: CGRect.zero, count: ratios.count)
        let available = width - gap
        var index = 0
        var top: CGFloat = 0
        while index < sizes.count {
            let count = sizes.count - index
            if count == 3 {
                let indices = Array(index..<sizes.count)
                let narrow = indices.min { sizes[$0] < sizes[$1] }!
                let others = indices.filter { $0 != narrow }
                let a = sizes[others[0]], b = sizes[others[1]], c = sizes[narrow]
                if c < 0.85 && c < min(a, b) * 0.85 {
                    let left = max(1, min(available - 1, ((available - c * gap) / (1 + c * (1 / a + 1 / b))).rounded()))
                    let h1 = (left / a).rounded(), h2 = (left / b).rounded()
                    result[others[0]] = CGRect(x: 0, y: top, width: left, height: h1)
                    result[others[1]] = CGRect(x: 0, y: top + h1 + gap, width: left, height: h2)
                    result[narrow] = CGRect(x: left + gap, y: top, width: available - left, height: h1 + gap + h2)
                    break
                }
            }
            if count == 1 {
                result[index] = CGRect(x: 0, y: top, width: width, height: (width / sizes[index]).rounded())
                break
            }
            let a = sizes[index], b = sizes[index + 1]
            let left = abs(a - b) <= max(a, b) * 0.08 ? (available / 2).rounded(.down) : (available * a / (a + b)).rounded()
            let height = (available / (a + b)).rounded()
            result[index] = CGRect(x: 0, y: top, width: left, height: height)
            result[index + 1] = CGRect(x: left + gap, y: top, width: available - left, height: height)
            top += height + gap
            index += 2
        }
        return result
    }

    static func visible(_ plans: [AlbumPlan?], cancelled: Set<Int>) -> [AlbumPlan]? {
        guard let plans = consistent(plans), let first = plans.first else { return nil }
        let indices = first.ratios.indices.filter { !cancelled.contains($0) }
        guard indices.count > 1 else { return nil }
        let ratios = indices.map { first.ratios[$0] }
        let adjusted = plans.compactMap { part in
            indices.firstIndex(of: part.position).map { AlbumPlan(ratios: ratios, position: $0) }
        }
        return adjusted.count == plans.count ? adjusted : nil
    }

    static func consistent(_ plans: [AlbumPlan?]) -> [AlbumPlan]? {
        let parts = plans.compactMap { $0 }
        guard let first = parts.first, parts.count == plans.count,
              parts.allSatisfy({ $0.ratios == first.ratios }), Set(parts.map(\.position)).count == parts.count else { return nil }
        return parts
    }
}

struct AlbumCancellation {
    let album: String
    let position: Int
    var encoded: String { "cancel-photo:\(album):\(position)" }

    init(album: String, position: Int) {
        self.album = album
        self.position = position
    }

    init?(_ value: String) {
        let fields = value.split(separator: ":", omittingEmptySubsequences: false)
        guard value.utf8.count <= 55, fields.count == 3, fields[0] == "cancel-photo",
              ChatEvent.validID(String(fields[1])), let position = Int(fields[2]), (0...9).contains(position) else { return nil }
        self.init(album: String(fields[1]), position: position)
    }
}

struct CallHistoryEntry: Codable, Equatable {
    let incoming: Bool
    let video: Bool
    let connectedSeconds: Int?
    let outcome: String

    var title: String {
        if video { return incoming ? "Входящий видеозвонок" : "Исходящий видеозвонок" }
        return incoming ? "Входящий звонок" : "Исходящий звонок"
    }

    var detail: String {
        guard let connectedSeconds else { return outcome }
        return String(format: "Разговор · %d:%02d", connectedSeconds / 60, connectedSeconds % 60)
    }
}

struct ChatEvent: Codable, Equatable {
    let id: String
    let chatId: String
    let origin: String
    let messageId: String
    let kind: String
    let revision: Int
    let text: String
    let timestamp: Int64
    let quote: String
    let forwarded: Bool
    let targetAuthor: String
    let replyTo: ReplyReference?
    let albumId: String
    let attachment: AttachmentReference?
    let callHistory: CallHistoryEntry?

    struct ReplyReference: Codable, Equatable {
        let messageId: String
        let author: String
        let excerpt: String
        let attachmentName: String
    }

    struct AttachmentReference: Codable, Equatable, Sendable {
        let id: String
        let name: String
        let mime: String
        let size: Int
        let sha256: String

        var isAlbumPhoto: Bool { mime.hasPrefix("image/") && !isGIF }
        var isVisualPreview: Bool { mime.hasPrefix("image/") || mime.hasPrefix("video/") }

        func quoteDescription(caption: String) -> String {
            let kind: String
            if isGIF { kind = "GIF" }
            else if isAlbumPhoto { kind = "Фото" }
            else if isVideoCircle { kind = "Видеокружок" }
            else if mime.hasPrefix("video/") { kind = "Видео" }
            else if mime == "audio/x-submarine-voice" { kind = "Голосовое сообщение" }
            else if mime.hasPrefix("audio/") { kind = "Аудио" }
            else { kind = "Документ" }
            let filename = isVideoCircle || mime == "audio/x-submarine-voice" ? "" : name
            return [kind, filename, caption].filter { !$0.isEmpty }.joined(separator: " · ")
        }
        var isVideoCircle: Bool { mime == "video/x-submarine-circle" }
        var isGIF: Bool { mime.lowercased() == "image/gif" || name.lowercased().hasSuffix(".gif") }
        var notificationName: String {
            mime == "audio/x-submarine-voice" ? "Голосовое сообщение" : displayName
        }
        var displayName: String { isVideoCircle ? "Видеокружок" : isGIF ? "GIF" : name }
    }

    private enum CodingKeys: String, CodingKey {
        case id, chatId, origin, messageId, kind, revision, text, timestamp, quote, forwarded
        case targetAuthor, replyTo, albumId, attachment, callHistory
    }

    static let maxAttachment = 20 * 1024 * 1024
    static let radiogramPrefix = "\u{2063}\u{200B}\u{200C}\u{2063}"

    static func radiogramText(_ value: String) -> String? {
        guard value.utf8.starts(with: radiogramPrefix.utf8) else { return nil }
        let text = String(decoding: value.utf8.dropFirst(radiogramPrefix.utf8.count), as: UTF8.self)
        return text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : text
    }
    static let reactions = [
        "👍", "❤️", "😂", "🔥", "😮", "👎", "😁", "🤣", "🥰", "😍", "😘", "😎", "🥳", "🤩", "👏", "🎉",
        "🙌", "💪", "🤝", "🙏", "👌", "✌️", "🤞", "🫶", "🤔", "👀", "😏", "😉", "😅", "🙃", "🤷", "🤦",
        "😢", "😭", "😔", "🥺", "😬", "😱", "😡", "🤯", "💯", "✅", "🏆", "⭐", "💔", "💙", "🌊", "⚓"
    ]

    init(peer: String, own: String, text: String, reading messageId: String? = nil,
         reply: ReplyReference? = nil, forwarded: Bool = false, attachment: AttachmentReference? = nil,
         albumId: String = "", photoPlan: String = "", date: Date = .now) {
        self.init(peer: peer, own: own, text: text, messageId: messageId ?? Self.identifier(),
                  kind: messageId == nil ? "MESSAGE" : "READ", revision: 0,
                  targetAuthor: messageId == nil ? photoPlan : peer, reply: reply, forwarded: forwarded,
                  attachment: attachment, albumId: albumId, date: date)
    }

    init(peer: String, own: String, text: String, messageId: String, kind: String, revision: Int,
         targetAuthor: String = "", quote: String = "", reply: ReplyReference? = nil,
         forwarded: Bool = false, attachment: AttachmentReference? = nil, albumId: String = "",
         date: Date = .now, callHistory: CallHistoryEntry? = nil) {
        id = Self.identifier()
        chatId = peer
        origin = own
        self.messageId = messageId
        self.kind = kind
        self.revision = revision
        self.text = text
        timestamp = Int64(date.timeIntervalSince1970 * 1000)
        self.quote = quote
        self.forwarded = forwarded
        self.targetAuthor = targetAuthor
        replyTo = reply
        self.albumId = albumId
        self.attachment = attachment
        self.callHistory = callHistory
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        chatId = try c.decode(String.self, forKey: .chatId)
        origin = try c.decode(String.self, forKey: .origin)
        messageId = try c.decode(String.self, forKey: .messageId)
        kind = try c.decodeIfPresent(String.self, forKey: .kind) ?? "MESSAGE"
        revision = try c.decodeIfPresent(Int.self, forKey: .revision) ?? 0
        text = try c.decodeIfPresent(String.self, forKey: .text) ?? ""
        timestamp = try c.decode(Int64.self, forKey: .timestamp)
        quote = try c.decodeIfPresent(String.self, forKey: .quote) ?? ""
        forwarded = try c.decodeIfPresent(Bool.self, forKey: .forwarded) ?? false
        targetAuthor = try c.decodeIfPresent(String.self, forKey: .targetAuthor) ?? ""
        replyTo = try c.decodeIfPresent(ReplyReference.self, forKey: .replyTo)
        albumId = try c.decodeIfPresent(String.self, forKey: .albumId) ?? ""
        attachment = try c.decodeIfPresent(AttachmentReference.self, forKey: .attachment)
        callHistory = try c.decodeIfPresent(CallHistoryEntry.self, forKey: .callHistory)
    }

    var photoCancellation: AlbumCancellation? {
        guard kind == "DELETE", revision == 1, attachment == nil, text.isEmpty else { return nil }
        return AlbumCancellation(targetAuthor)
    }

    var photoPlan: AlbumPlan? {
        guard kind == "MESSAGE", Self.validID(albumId), attachment?.isAlbumPhoto == true else { return nil }
        return AlbumPlan(targetAuthor)
    }

    func validate(from peer: String, to recipient: String) throws {
        let group: GroupWire?
        if kind == "GROUP" {
            guard text.utf16.count <= 40_000, let decoded = try? GroupWire.parse(text) else { throw ImportError.invalid }
            group = decoded
        } else { group = nil }
        let limit = group?.op == "roster" && attachment == nil ? 40_000 : 16_000
        guard callHistory == nil, origin == peer, chatId == recipient, Self.validID(id), Self.validID(messageId),
              timestamp > 0, (0...1_000_000).contains(revision),
              text.utf16.count <= limit, quote.utf16.count <= 500,
              albumId.isEmpty || (Self.validID(albumId) && kind == "MESSAGE" && attachment != nil)
        else { throw ImportError.invalid }
        if let file = attachment {
            guard kind == "MESSAGE" || kind == "EDIT" || kind == "GROUP", Self.validID(file.id),
                  (1...Self.maxAttachment).contains(file.size), (1...180).contains(file.name.utf16.count),
                  (1...100).contains(file.mime.utf16.count), Self.validFingerprint(file.sha256)
            else { throw ImportError.invalid }
        }
        if let reply = replyTo {
            guard kind == "MESSAGE", Self.validID(reply.messageId), reply.author.utf16.count <= 128,
                  reply.excerpt.utf16.count <= 500, reply.attachmentName.utf16.count <= 180
            else { throw ImportError.invalid }
        }
        switch kind {
        case "MESSAGE":
            guard revision == 0, !text.isEmpty || attachment != nil else { throw ImportError.invalid }
        case "EDIT", "DELETE":
            guard revision > 0 else { throw ImportError.invalid }
        case "REACTION":
            guard revision > 0, targetAuthor == peer || targetAuthor == recipient,
                  text.isEmpty || Self.reactions.contains(text) else { throw ImportError.invalid }
        case "GROUP":
            guard group != nil, revision == 0 else { throw ImportError.invalid }
        case "READ":
            guard targetAuthor == recipient else { throw ImportError.invalid }
        default:
            throw ImportError.transport
        }
    }

    var selectedReactions: [String] {
        let tokens = quote.isEmpty ? [text] : quote.split(separator: " ").map(String.init)
        var used = Set<String>()
        return tokens.filter { Self.reactions.contains($0) && used.insert($0).inserted }
    }

    private static func validFingerprint(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func identifier() -> String { UUID().uuidString.lowercased() }
    static func validID(_ value: String) -> Bool { UUID(uuidString: value)?.uuidString.lowercased() == value }
}

struct CallTurn: Codable {
    struct Server: Codable {
        let urls: [String]
        let username: String
        let credential: String

        var connectionURLs: [String] {
            urls.flatMap { $0.hasPrefix("turn:") && !$0.contains("?") ? [$0 + "?transport=tcp", $0] : [$0] }
        }

        private static let endpoint = try! NSRegularExpression(
            pattern: #"^turns?:([A-Za-z0-9.-]+):([0-9]{1,5})(?:\?transport=(?:udp|tcp))?$"#
        )

        func isValid() -> Bool {
            (1...2048).contains(username.utf16.count) && (1...2048).contains(credential.utf16.count)
                && (1...8).contains(urls.count) && urls.allSatisfy(Self.validURL)
        }

        private static func validURL(_ url: String) -> Bool {
            guard url.utf8.count <= 310,
                  let match = endpoint.firstMatch(in: url, range: NSRange(url.startIndex..., in: url)),
                  let hostRange = Range(match.range(at: 1), in: url),
                  let portRange = Range(match.range(at: 2), in: url),
                  let port = Int(url[portRange]), (1...65_535).contains(port) else { return false }
            let host = url[hostRange]
            if [".vk.ru", ".vk.com", ".okcdn.ru"].contains(where: host.hasSuffix) { return true }
            let parts = host.split(separator: ".", omittingEmptySubsequences: false)
            let ip = parts.compactMap { part in
                UInt8(part).flatMap { String($0) == part ? $0 : nil }
            }
            guard parts.count == 4, ip.count == 4 else { return false }
            let first = ip[0], second = ip[1]
            return first < 224 && ![0, 10, 127, 169].contains(first)
                && !(first == 172 && (16...31).contains(second))
                && !(first == 192 && second == 168)
                && !(first == 100 && (64...127).contains(second))
        }
    }

    let servers: [Server]
    let obtainedAt: Int64
    let validUntil: Int64

    func isValid(at date: Date, margin: Int64 = 0) -> Bool {
        let now = Int64(date.timeIntervalSince1970 * 1000)
        guard (now - 600_000...now + 15_000).contains(obtainedAt) else { return false }
        return validUntil > now + margin && validUntil <= obtainedAt + 600_000
            && (1...4).contains(servers.count) && servers.allSatisfy { $0.isValid() }
    }
}

struct CallSignal: Codable {
    enum Kind: String, Codable {
        case offer = "OFFER", answer = "ANSWER", ice = "ICE", end = "END", busy = "BUSY"

        var priority: Int {
            switch self {
            case .offer, .answer: 0
            case .ice: 1
            case .end, .busy: 2
            }
        }
    }

    let id: String
    let callId: String
    let kind: Kind
    let body: String
    let mid: String
    let line: Int
    let createdAt: Int64
    let conference: Bool?
    let turn: CallTurn?

    init(callID: String, kind: Kind, body: String = "", mid: String = "", line: Int = 0,
         date: Date = .now, turn: CallTurn? = nil, conference: Bool? = nil) {
        id = ChatEvent.identifier()
        callId = callID
        self.kind = kind
        self.body = body
        self.mid = mid
        self.line = line
        createdAt = Int64(date.timeIntervalSince1970 * 1000)
        self.conference = conference
        self.turn = turn
    }

    var fileName: String { "call-\(kind.priority)-\(id).bin" }

    func isValid(at date: Date) -> Bool {
        let now = Int64(date.timeIntervalSince1970 * 1000)
        return ChatEvent.validID(id) && ChatEvent.validID(callId)
            && (now - 180_000...now + 15_000).contains(createdAt)
            && body.utf16.count <= 65_536 && mid.utf16.count <= 64 && (0...64).contains(line)
            && (conference != true || kind == .offer)
            && (turn == nil || kind == .offer && turn?.isValid(at: date) == true)
    }
}

struct NicknameAnnouncement: Equatable {
    static let storageKey = "publishedNicknameAppearance"
    static let ownerKey = "publishedNicknameAppearanceOwner"
    let revision: Int64
    let rgb: Int
    var mode = "PLAIN"
    var seconds = 8

    var wireValue: String {
        if mode == "PLAIN" { return "tint1/\(revision)/\(rgb)/0" }
        return "tint2/\(revision)/\(rgb)/\(mode)/\(seconds)/0"
    }

    static func parse(_ value: String?) -> Self? {
        guard let value, value.utf8.count <= 80 else { return nil }
        let fields = value.split(separator: "/", omittingEmptySubsequences: false)
        guard (fields.count == 4 && fields[0] == "tint1") || (fields.count == 6 && fields[0] == "tint2"),
              let revision = Int64(fields[1]), revision > 0, revision < Int64.max,
              let rgb = Int(fields[2]), (-1...0xFFFFFF).contains(rgb) else { return nil }
        if fields.count == 4 { return Self(revision: revision, rgb: rgb) }
        let mode = String(fields[3])
        guard ["PLAIN", "GRADIENT", "SOLID"].contains(mode),
              let seconds = Int(fields[4]), (2...20).contains(seconds) else { return nil }
        return Self(revision: revision, rgb: rgb, mode: mode, seconds: seconds)
    }
}

struct CloudPacket: Codable {
    let version: Int
    let name: String
    let status: String
    let event: ChatEvent?
    var data: String?
    let call: CallSignal?
    var avatar: String? = nil
    var typing: Bool? = nil
    var yggEndpoint: String? = nil

    init(name: String, event: ChatEvent, status: String = "", attachment: Data? = nil) {
        version = 1
        self.name = name
        self.status = status
        self.event = event
        data = attachment?.base64EncodedString()
        call = nil
    }

    init(name: String, controlData: String) {
        version = 1
        self.name = name
        status = ""
        event = nil
        data = controlData
        call = nil
    }

    init(yggAdvertisement: String, attachments: Bool) {
        version = 1
        name = ""
        status = attachments ? "attachments-v1" : ""
        event = nil
        data = yggAdvertisement
        call = nil
    }

    init(name: String, status: String, pulse: Date?) {
        version = 1
        self.name = name
        self.status = status
        event = nil
        data = pulse.map { String(Int64($0.timeIntervalSince1970 * 1000)) }
        call = nil
    }

    init(name: String, status: String, nickname: NicknameAnnouncement) {
        version = 1
        self.name = name
        self.status = status
        event = nil
        data = nickname.wireValue
        call = nil
    }

    var nickname: NicknameAnnouncement? {
        guard version == 1, event == nil, call == nil else { return nil }
        return NicknameAnnouncement.parse(data)
    }

    var presence: Date? {
        guard version == 1, event == nil, call == nil,
              let data, let timestamp = Int64(data), timestamp > 0 else { return nil }
        return Date(timeIntervalSince1970: Double(timestamp) / 1000)
    }

    init(name: String, status: String, call: CallSignal) {
        version = 1
        self.name = name
        self.status = status
        event = nil
        data = nil
        self.call = call
    }
}

struct DirectChatIdlePolicy: Codable, Equatable {
    static let closedKey = "directIdleClosedMinutes"
    static let openKey = "directIdleOpenMinutes"
    static let choices = [1, 2, 3, 4, 5, 10, 15, 20, 30]
    let closedMinutes: Int
    let openMinutes: Int

    var normalized: Self {
        let closed = min(30, max(1, closedMinutes))
        return .init(closedMinutes: closed, openMinutes: min(30, max(closed, openMinutes)))
    }

    static var local: Self {
        let defaults = UserDefaults.standard
        return Self(closedMinutes: defaults.object(forKey: closedKey) as? Int ?? 4,
                    openMinutes: defaults.object(forKey: openKey) as? Int ?? 15).normalized
    }

    func negotiated(with peer: Self?) -> Self {
        let local = normalized
        guard let remote = peer?.normalized else { return local }
        return .init(closedMinutes: max(local.closedMinutes, remote.closedMinutes), openMinutes: max(local.openMinutes, remote.openMinutes))
    }
}

struct DirectChatIdleWindow {
    private var lastActivity: Date
    private var bothClosedSince: Date?

    init(connectedAt: Date) { lastActivity = connectedAt; bothClosedSince = connectedAt }

    mutating func activity(at time: Date) { lastActivity = time }

    mutating func expired(at time: Date, localOpen: Bool, remoteOpen: Bool, local: DirectChatIdlePolicy, remote: DirectChatIdlePolicy?) -> Bool {
        let policy = local.negotiated(with: remote)
        if localOpen || remoteOpen { bothClosedSince = nil }
        else if bothClosedSince == nil { bothClosedSince = time }
        return time.timeIntervalSince(lastActivity) >= Double(policy.openMinutes * 60) ||
            (bothClosedSince.map { time.timeIntervalSince(max($0, lastActivity)) >= Double(policy.closedMinutes * 60) } ?? false)
    }
}

struct DirectReadiness: Codable, Equatable {
    static let probeFile = "capabilities-direct-probe.bin"
    static let proofFile = "capabilities-direct-proof.bin"
    let nonce: String
    let createdAt: Int64
    var available: Bool?

    func valid(at date: Date, remote: Bool = false) -> Bool {
        let now = Int64(date.timeIntervalSince1970 * 1000)
        let skew: Int64 = remote ? 60_000 : 0
        return ChatEvent.validID(nonce) && (now - 35_000 - skew...now + max(10_000, skew)).contains(createdAt)
    }
}

struct InternetSignal: Codable {
    static let file = "direct-link.bin"
    let session: String
    let offer: Bool
    let createdAt: Int64
    let sdp: String
    let readinessNonce: String

    func valid(at date: Date, remote: Bool = false) -> Bool {
        let now = Int64(date.timeIntervalSince1970 * 1000)
        let skew: Int64 = remote ? 60_000 : 0
        guard ChatEvent.validID(session), ChatEvent.validID(readinessNonce),
              (now - 90_000 - skew...now + max(15_000, skew)).contains(createdAt), (1...24_000).contains(sdp.utf8.count) else { return false }
        let media = sdp.components(separatedBy: .newlines).filter { $0.hasPrefix("m=") }
        return media.count == 1 && media[0].hasPrefix("m=application ")
    }
}

struct YggRtcControl: Codable {
    static let prefix = "rtc-control-v1:"
    var readiness: DirectReadiness?
    var signal: InternetSignal?
    var id: String? { readiness?.nonce ?? signal?.session }

    func valid(at date: Date, remote: Bool = false) -> Bool {
        guard (readiness != nil) != (signal != nil) else { return false }
        return readiness?.valid(at: date, remote: remote) ?? signal?.valid(at: date, remote: remote) ?? false
    }

    func packet() throws -> CloudPacket {
        guard valid(at: .now) else { throw ImportError.invalid }
        return CloudPacket(name: "", controlData: Self.prefix + String(decoding: try JSONEncoder().encode(self), as: UTF8.self))
    }

    static func decode(_ packet: CloudPacket, at date: Date = .now) -> Self? {
        guard packet.version == 1, packet.name.isEmpty, packet.status.isEmpty,
              packet.event == nil, packet.call == nil, let data = packet.data,
              data.hasPrefix(prefix), data.utf8.count <= 30_000,
              let control = try? JSONDecoder().decode(Self.self, from: Data(data.dropFirst(prefix.count).utf8)),
              control.valid(at: date, remote: true) else { return nil }
        return control
    }
}

struct GroupBlobKey: Codable, Sendable {
    let key: String
    let nonce: String

    var hasValidParameters: Bool {
        Data(base64Encoded: key)?.count == 32 && Data(base64Encoded: nonce)?.count == 12
    }

    func decrypt(_ encrypted: Data, group: String, line: String, author: String, file: ChatEvent.AttachmentReference) throws -> Data {
        guard let keyBytes = Data(base64Encoded: key), keyBytes.count == 32,
              let iv = Data(base64Encoded: nonce), iv.count == 12,
              encrypted.count == file.size + 16 else { throw ImportError.invalid }
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: iv),
                                       ciphertext: encrypted.dropLast(16), tag: encrypted.suffix(16))
        let aad = Data("submarine-group-file-v1\n\(group)\n\(line)\n\(author)\n\(file.id)\n\(file.sha256)\n\(file.size)".utf8)
        let bytes = try AES.GCM.open(box, using: SymmetricKey(data: keyBytes), authenticating: aad)
        guard bytes.count == file.size, Invitation.digest(bytes) == file.sha256 else { throw ImportError.invalid }
        return bytes
    }
}

struct CloudPayload: Codable {
    static let liveProfileName = "00000000-0000-0000-0000-000000000000.bin"
    static let yggCapabilityFile = "capabilities-yggdrasil.bin"
    static let directFiles: Set = [DirectReadiness.probeFile, DirectReadiness.proofFile, InternetSignal.file, yggCapabilityFile]

    var internet: InternetSignal?
    var directReadiness: DirectReadiness?

    var groupBlob: GroupBlobKey? = nil
    var packet: CloudPacket? = nil
    var ack: String? = nil
    var packets: [CloudPacket]? = nil
    var acks: [String]? = nil

    var events: [CloudPacket] { packets.flatMap { $0.isEmpty ? nil : $0 } ?? (packet.map { [$0] } ?? []) }
    var acknowledgements: [String] { (ack.map { [$0] } ?? []) + (acks ?? []) }

    func encoded() throws -> Data { try JSONEncoder().encode(self).deflated() }

    static func decode(_ compressed: Data) throws -> Self {
        let payload = try JSONDecoder().decode(Self.self, from: compressed.inflated(limit: CloudCrypto.maxFrame))
        guard payload.events.count <= 24, payload.acknowledgements.count <= 48,
              payload.acknowledgements.allSatisfy(ChatEvent.validID),
              payload.events.allSatisfy({ $0.version == 1 && (1...32).contains($0.name.utf16.count)
                  && $0.status.utf16.count <= 80 }) else { throw ImportError.invalid }
        return payload
    }

    static func decodeYggAdvertisement(_ compressed: Data) throws -> Self {
        let payload = try JSONDecoder().decode(Self.self, from: compressed.inflated(limit: 65_536))
        guard let packet = payload.packet, packet.version == 1, packet.name.isEmpty,
              packet.status == "" || packet.status == "attachments-v1", packet.event == nil, packet.call == nil,
              let data = packet.data, (1...256).contains(data.utf8.count), payload.packets == nil,
              payload.acknowledgements.isEmpty, payload.internet == nil, payload.directReadiness == nil else { throw ImportError.invalid }
        return payload
    }

    static func mailbox(sender: String, recipient: String) -> String {
        "c-" + Invitation.digest(Data("\(sender):\(recipient)".utf8)).prefix(32)
    }

    static func stableID(_ value: String) -> String {
        let digest = Invitation.digest(Data(value.utf8))
        let lengths = [8, 4, 4, 4, 12]
        var rest = digest[...]
        return lengths.map { length in
            let field = rest.prefix(length)
            rest = rest.dropFirst(length)
            return String(field)
        }.joined(separator: "-")
    }
}

enum MorseTimings {
    struct Segment: Equatable {
        let duration: Int
        let sound: Bool
        var reveal: Int? = nil
        var letter: Int? = nil
    }

    private static let alphabet: [Character: String] = {
        let english = zip("ABCDEFGHIJKLMNOPQRSTUVWXYZ", ".- -... -.-. -.. . ..-. --. .... .. .--- -.- .-.. -- -. --- .--. --.- .-. ... - ..- ...- .-- -..- -.-- --..".split(separator: " "))
        let russian = zip("АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ", ".- -... .-- --. -.. . . ...- --.. .. .--- -.- .-.. -- -. --- .--. .-. ... - ..- ..-. .... -.-. ---. ---- --.- --.-- -.-- -..- ..-.. ..-- .-.-".split(separator: " "))
        let digits = zip("0123456789", "----- .---- ..--- ...-- ....- ..... -.... --... ---.. ----.".split(separator: " "))
        let marks = zip("?!:;-/()'\"=@+", "..--.. -.-.-- ---... -.-.-. -....- -..-. -.--. -.--.- .----. .-..-. -...- .--.-. .-.-.".split(separator: " "))
        return Dictionary(uniqueKeysWithValues:
            (Array(english) + Array(russian) + Array(digits) + Array(marks)).map { ($0.0, String($0.1)) })
    }()

    static func encode(_ text: String) -> [Segment] {
        var segments: [Segment] = []
        var wordBreak = false
        var nearest = text.first(where: \.isLetter)
        for (offset, source) in text.enumerated() {
            if source.isWhitespace {
                if !segments.isEmpty { wordBreak = true }
                continue
            }
            if !segments.isEmpty { segments.append(.init(duration: wordBreak ? 560 : 240, sound: false)) }
            wordBreak = false
            let normalized = String(source).precomposedStringWithCanonicalMapping.uppercased()
            let symbol: Character? = normalized.count == 1 ? normalized.first : nil
            let code: String?
            switch symbol {
            case ".":
                code = nearest.map(isCyrillic) == true ? "......" : ".-.-.-"
            case ",":
                code = nearest.map(isCyrillic) == true ? ".-.-.-" : "--..--"
            default:
                code = symbol.flatMap { alphabet[$0] }
            }
            if source.isLetter { nearest = source }
            guard let code else {
                segments.append(.init(duration: 80, sound: false, reveal: offset + 1))
                continue
            }
            for (index, mark) in code.enumerated() {
                if index > 0 { segments.append(.init(duration: 80, sound: false, letter: offset)) }
                let reveal = index == code.count - 1 ? offset + 1 : nil
                segments.append(.init(duration: mark == "." ? 80 : 240, sound: true, reveal: reveal, letter: offset))
            }
        }
        return segments
    }

    private static func isCyrillic(_ value: Character) -> Bool {
        guard let scalar = value.unicodeScalars.first else { return false }
        return (0x0400...0x04FF).contains(scalar.value)
    }
}


@MainActor
final class DiagnosticJournal {
    static let shared = DiagnosticJournal()
    private(set) var entries: [String] = []

    func record(_ message: String) {
        guard UserDefaults.standard.bool(forKey: "diagnosticJournalEnabled") else { return }
        entries.append(Date.now.formatted(date: .omitted, time: .standard) + "  " + message)
        if entries.count > 250 { entries.removeFirst(entries.count - 250) }
    }

    func clear() { entries.removeAll() }
}

// Monotonic route samples and a single owner for each in-flight message.
struct DirectRouteQuality {
    var rtt: Double
    var jitter: Double
    var measuredAt: TimeInterval
    var failures: Int = 0
    var score: Double { rtt + jitter + Double(failures * 500) }
    func fresh(_ now: TimeInterval) -> Bool { (0...60).contains(now - measuredAt) }
    static func sample(_ old: Self?, rtt: Double, now: TimeInterval) -> Self {
        guard let old, old.fresh(now) else { return .init(rtt: rtt, jitter: 0, measuredAt: now) }
        return .init(rtt: old.rtt * 0.6 + rtt * 0.4, jitter: old.jitter * 0.6 + abs(rtt - old.rtt) * 0.4,
                     measuredAt: now, failures: max(0, old.failures - 1))
    }
    static func failed(_ old: Self?, now: TimeInterval) -> Self {
        var result = old.flatMap { $0.fresh(now) ? $0 : nil } ?? .init(rtt: 1000, jitter: 0, measuredAt: now)
        result.measuredAt = now
        result.failures = min(4, result.failures + 1)
        return result
    }
}

enum DirectSendRoute: String { case webRTC, yggdrasil }

@MainActor
final class DirectRouteArbiter {
    static let shared = DirectRouteArbiter()
    private struct Choice { var route: DirectSendRoute; var challenger: DirectSendRoute?; var since: TimeInterval = 0; var sampleAt: TimeInterval = 0 }
    private struct Claim { let peer: String; let route: DirectSendRoute; let deadline: TimeInterval }
    private var choices: [String: Choice] = [:]
    private var claims: [String: Claim] = [:]
    private var web: [String: DirectRouteQuality] = [:]
    private var ygg: [String: DirectRouteQuality] = [:]
    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    func sample(_ peer: String, route: DirectSendRoute, rtt: Double, measuredAt: TimeInterval? = nil) {
        guard rtt.isFinite, (0...60_000).contains(rtt) else { return }
        if route == .webRTC { web[peer] = .sample(web[peer], rtt: rtt, now: measuredAt ?? now) }
        else { ygg[peer] = .sample(ygg[peer], rtt: rtt, now: measuredAt ?? now) }
    }
    func failed(_ peer: String, route: DirectSendRoute) {
        DiagnosticJournal.shared.record("Ошибка передачи: " + route.rawValue)
        if route == .webRTC { web[peer] = .failed(web[peer], now: now) }
        else { ygg[peer] = .failed(ygg[peer], now: now) }
    }
    func choose(peer: String, rtc: Bool, yggAvailable: Bool, priority: String, time: TimeInterval? = nil) -> DirectSendRoute? {
        let instant = time ?? now
        guard rtc || yggAvailable else { choices[peer] = nil; return nil }
        func set(_ route: DirectSendRoute) -> DirectSendRoute {
            if choices[peer]?.route != route { DiagnosticJournal.shared.record("Активный маршрут: " + route.rawValue) }
            choices[peer] = Choice(route: route)
            if choices.count > 128, let other = choices.keys.first(where: { $0 != peer }) { choices.removeValue(forKey: other) }
            return route
        }
        if !rtc { return set(.yggdrasil) }; if !yggAvailable { return set(.webRTC) }
        if priority == "WEBRTC" { return set(.webRTC) }; if priority == "YGGDRASIL" { return set(.yggdrasil) }
        let first = web[peer].flatMap { $0.fresh(instant) ? $0 : nil }
        let second = ygg[peer].flatMap { $0.fresh(instant) ? $0 : nil }
        let previous = choices[peer]
        let best: DirectSendRoute
        switch (first, second) {
        case (nil, nil): best = previous?.route ?? .webRTC
        case (nil, _): best = .yggdrasil
        case (_, nil): best = .webRTC
        case (let a?, let b?): best = a.score <= b.score ? .webRTC : .yggdrasil
        }
        guard let previous else { return set(best) }
        guard best != previous.route else { return set(best) }
        let current = previous.route == .webRTC ? first : second
        guard let alternate = best == .webRTC ? first : second,
              current.map({ $0.score - alternate.score >= max(20, $0.score * 0.2) }) ?? true else { return set(previous.route) }
        let sampled = max(current?.measuredAt ?? 0, alternate.measuredAt)
        if previous.challenger != best { choices[peer] = Choice(route: previous.route, challenger: best, since: instant, sampleAt: sampled) }
        else if instant - previous.since >= 8, sampled > previous.sampleAt { return set(best) }
        return previous.route
    }
    private func expire() { claims = claims.filter { $0.value.deadline > now } }
    func acquire(peer: String, event: String, route: DirectSendRoute, timeout: TimeInterval) -> Bool {
        expire()
        guard claims[event] == nil, !claims.values.contains(where: { $0.peer == peer && $0.route != route }) else { return false }
        claims[event] = Claim(peer: peer, route: route, deadline: now + timeout)
        return true
    }
    func active(_ event: String) -> Bool { expire(); return claims[event] != nil }
    func release(_ event: String, route: DirectSendRoute) { if claims[event]?.route == route { claims[event] = nil } }
    func release(peer: String, route: DirectSendRoute) { claims = claims.filter { $0.value.peer != peer || $0.value.route != route } }
}
