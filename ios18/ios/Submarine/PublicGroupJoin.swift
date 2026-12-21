import Foundation
import CryptoKit

struct GroupJoinAddress: Equatable, Sendable {
    let origin: String
    let id: String
    var contact = false
    var link: String { "\(origin)/\(contact ? "c" : "j")/\(id)" }
    var appLink: String { "submarine://\(contact ? "contact-join" : "group-join")/" + Data(link.utf8).base64URL }
    var endpoint: URL { URL(string: "\(origin)/v1/\(contact ? "contact-joins" : "group-joins")/\(id)")! }

    static func parse(_ raw: String) throws -> Self {
        let input = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let groupPrefix = "submarine://group-join/"
        let contactPrefix = "submarine://contact-join/"
        let prefix = input.hasPrefix(contactPrefix) ? contactPrefix : groupPrefix
        let url: String
        if input.hasPrefix(prefix) {
            let bytes = try decode(String(input.dropFirst(prefix.count)), limit: 600)
            guard let text = String(data: bytes, encoding: .utf8) else { throw GroupJoinError.link }
            url = text
        } else { url = input }
        guard url.utf8.count <= 450, let address = URLComponents(string: url),
              address.query == nil, address.fragment == nil else { throw GroupJoinError.link }
        let contact = address.percentEncodedPath.hasPrefix("/c/")
        guard contact || address.percentEncodedPath.hasPrefix("/j/"),
              !input.hasPrefix(contactPrefix) || contact,
              !input.hasPrefix(groupPrefix) || !contact else { throw GroupJoinError.link }
        let id = String(address.percentEncodedPath.dropFirst(3))
        guard validID(id) else { throw GroupJoinError.link }
        return try Self(origin: server(String(url.dropLast(address.percentEncodedPath.count))), id: id, contact: contact)
    }

    static func server(_ input: String) throws -> String {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        let bare = trimmed.last == "/" ? String(trimmed.dropLast()) : trimmed
        guard let url = URLComponents(string: bare), let host = url.host?.lowercased(), !host.isEmpty,
              url.scheme == "https", url.user == nil, url.password == nil, url.path.isEmpty,
              url.query == nil, url.fragment == nil, url.port.map({ (1...65535).contains($0) }) ?? true,
              host.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 46 })
        else { throw GroupJoinError.server }
        return "https://" + host + (url.port.map { ":\($0)" } ?? "")
    }

    static func newID() -> String { ChatEvent.identifier().replacingOccurrences(of: "-", with: "") }

    static func validID(_ value: String) -> Bool {
        value.utf8.count == 32 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func decode(_ value: String, limit: Int) throws -> Data {
        guard (1...limit).contains(value.utf8.count), let bytes = Data(base64URL: value),
              bytes.base64URL == value else { throw GroupJoinError.link }
        return bytes
    }
}

enum InvitationLink {
    private static let candidate = try! NSRegularExpression(
        pattern: #"submarine://(?:invite/(?:z/)?|group-join/|contact-join/)[A-Za-z0-9_-]+={0,2}|https://[^\s<>()\[\]\"«»]+"#
    )

    static func find(in text: String) -> String? {
        // A shared message can include a caption or surround the link with markup.
        guard text.utf8.count <= 64 * 1024 else { return nil }
        let range = NSRange(text.startIndex..., in: text)
        for match in candidate.matches(in: text, range: range) {
            guard let bounds = Range(match.range, in: text) else { continue }
            let link = String(text[bounds]).trimmingCharacters(in: CharacterSet(charactersIn: ".,;:!?"))
            if link.hasPrefix(Invitation.prefix), link.utf8.count < 10_000 {
                let prefix = link.hasPrefix(Invitation.compactPrefix) ? Invitation.compactPrefix : Invitation.prefix
                if let payload = Data(base64URL: String(link.dropFirst(prefix.count))), !payload.isEmpty {
                    return link
                }
            } else if (try? GroupJoinAddress.parse(link)) != nil {
                return link
            }
        }
        return nil
    }
}

enum GroupJoinError: LocalizedError {
    case link, server, disk, access, capacity, conflict, response, http(Int, String)

    var errorDescription: String? {
        switch self {
        case .link: "Ссылка приглашения недействительна."
        case .server: "Укажите HTTPS-адрес сервера приглашений."
        case .disk: "Подключите Яндекс Диск для обмена сообщениями."
        case .access: "Ссылками и заявками управляет владелец группы."
        case .capacity: "В группе больше нет свободных мест."
        case .conflict: "По этому приглашению уже есть заявка или участие уже подтверждено."
        case .response: "Сервер приглашений вернул некорректный ответ."
        case .http(_, "provisioning_required"): "Сервер отклонил ключ создания ссылок."
        case .http(410, _): "Ссылка отозвана или срок действия истёк."
        case .http(404, _): "Ссылка или заявка не найдена."
        case .http(409, _): "На сервере уже есть заявка или решение."
        case .http(429, _): "Сервер временно ограничил число запросов."
        case .http(let code, _): "Сервер приглашений вернул ошибку \(code)."
        }
    }
}

enum GroupJoinDuration: String, CaseIterable, Identifiable {
    case day, week, month, unlimited
    var id: String { rawValue }
    var title: String {
        switch self {
        case .day: "День"
        case .week: "Неделя"
        case .month: "Месяц"
        case .unlimited: "Бессрочно"
        }
    }
}

struct PublicGroupDescriptor: Codable, Equatable {
    let group: String
    let link: String
    let title: String
    let origin: String
    let admin: Invitation
    var contact: Bool?
}

struct PublicGroupPreview: Identifiable {
    let address: GroupJoinAddress
    let descriptor: PublicGroupDescriptor
    let expires: Int64?
    var id: String { address.link }
}

struct PublicGroupLink: Codable, Equatable, Identifiable {
    let url: String
    let descriptor: String
    let duration: String
    var expires: Int64?
    var creating = true
    var revokedAt: Date?
    var id: String { url }
    var active: Bool { !creating && revokedAt == nil && (expires.map { $0 > Self.now } ?? true) }
    var reviewable: Bool {
        !creating && (revokedAt.map { $0.addingTimeInterval(30 * 86400) > .now }
            ?? (expires.map { $0 + 30 * 86400 > Self.now } ?? true))
    }
    static var now: Int64 { Int64(Date().timeIntervalSince1970) }
}

struct PublicGroupApplication: Codable, Equatable {
    let url: String
    let id: String
    let envelope: String
    var state = "unsent"
}

struct PublicGroupReview: Codable, Equatable, Identifiable {
    let url: String
    let id: String
    let guest: Invitation
}

struct PublicGroupDecision: Codable, Equatable, Identifiable {
    let review: PublicGroupReview
    let approve: Bool
    var id: String { review.id }
}

struct PublicContactApplication: Codable, Equatable, Identifiable {
    let descriptor: PublicGroupDescriptor
    var application: PublicGroupApplication
    let created: Date
    var id: String { application.id }
}

struct PublicContactInvitations: Codable, Equatable {
    var links: [PublicGroupLink] = []
    var applications: [PublicContactApplication] = []
    var reviews: [PublicGroupReview] = []
    var decisions: [PublicGroupDecision] = []
    var automatic = false

    static func load(own: String) throws -> Self {
        guard let data = try ProfileKey.read("contact-invitations-v1:" + own) else { return .init() }
        return try JSONDecoder().decode(Self.self, from: data)
    }

    func save(own: String) throws {
        try ProfileKey.replace(JSONEncoder().encode(self), account: "contact-invitations-v1:" + own)
    }
}

struct PublicGroupJoinClient {
    var requestOverride: ((URLRequest) async throws -> (Int, Data))? = nil

    private struct Signed: Codable { let data: String; let signature: String }
    private struct Envelope: Codable { let key: String; let data: String }
    private struct Application: Codable { let group: String; let link: String; let request: String; let guest: Invitation }
    private struct Command: Encodable {
        let action: String; let time: Int64; let key: String; let sig: String; let data: [String: String]
    }
    private struct Listed: Decodable { let guest: String; let request: String; let envelope: String }
    private struct Response: Decodable {
        var descriptor: String?
        var expires: Int64?
        var request: String?
        var state: String?
        var revoked: Bool?
        var applications: [Listed]?
        var receipt: String?
        var error: String?
    }
    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    func preview(_ address: GroupJoinAddress, own: String) async throws -> PublicGroupPreview {
        let reply = try await exchange(URLRequest(url: URL(string: address.link)!))
        guard let encoded = reply.descriptor, reply.expires.map({ $0 > PublicGroupLink.now }) ?? true else {
            throw GroupJoinError.link
        }
        let signed: Signed = try unwrap(encoded, limit: 9000)
        let bytes = try GroupJoinAddress.decode(signed.data, limit: 7500)
        let descriptor = try JSONDecoder().decode(PublicGroupDescriptor.self, from: bytes)
        guard descriptor.link == address.id, descriptor.origin == address.origin,
              (descriptor.contact == true) == address.contact,
              (address.contact ? descriptor.group == String(descriptor.admin.id.prefix(32)) : ChatEvent.validID(descriptor.group)), (1...64).contains(descriptor.title.utf16.count),
              let signature = Data(base64Encoded: signed.signature),
              try verified(descriptor.admin, own: own).verifies(signature, data: bytes) else { throw GroupJoinError.link }
        return .init(address: address, descriptor: descriptor, expires: reply.expires)
    }

    func draft(group: GroupSnapshot, origin: String, admin: Invitation, duration: GroupJoinDuration,
               crypto: CloudCrypto) throws -> PublicGroupLink {
        let address = GroupJoinAddress(origin: try GroupJoinAddress.server(origin), id: GroupJoinAddress.newID())
        let value = PublicGroupDescriptor(group: group.id, link: address.id, title: group.title, origin: address.origin,
                                          admin: admin)
        let bytes = try JSONEncoder().encode(value)
        let signature = try crypto.signing.signature(for: bytes).derRepresentation.base64EncodedString()
        let signed = try JSONEncoder().encode(Signed(data: bytes.base64URL, signature: signature))
        return .init(url: address.link, descriptor: signed.base64URL, duration: duration.rawValue)
    }

    func draftContact(origin: String, admin: Invitation, duration: GroupJoinDuration, crypto: CloudCrypto) throws -> PublicGroupLink {
        let address = GroupJoinAddress(origin: try GroupJoinAddress.server(origin), id: GroupJoinAddress.newID(), contact: true)
        guard admin.id == crypto.id, admin.isCloud else { throw GroupJoinError.link }
        let value = PublicGroupDescriptor(group: String(admin.id.prefix(32)), link: address.id,
                                          title: admin.name, origin: address.origin, admin: admin, contact: true)
        let bytes = try JSONEncoder().encode(value)
        let signature = try crypto.signing.signature(for: bytes).derRepresentation.base64EncodedString()
        let signed = try JSONEncoder().encode(Signed(data: bytes.base64URL, signature: signature))
        return .init(url: address.link, descriptor: signed.base64URL, duration: duration.rawValue)
    }

    func create(_ draft: PublicGroupLink, group: String, provision: String, crypto: CloudCrypto) async throws -> PublicGroupLink {
        guard (32...256).contains(provision.utf8.count), provision.utf8.allSatisfy({ (33...126).contains($0) })
        else { throw GroupJoinError.http(403, "provisioning_required") }
        let reply = try await command(GroupJoinAddress.parse(draft.url), "create", crypto: crypto,
                                      data: ["descriptor": draft.descriptor, "duration": draft.duration,
                                             "group": group.replacingOccurrences(of: "-", with: "")], provision: provision)
        var link = draft
        link.expires = reply.expires
        link.creating = false
        return link
    }

    func revoke(_ link: PublicGroupLink, crypto: CloudCrypto) async throws -> PublicGroupLink {
        let reply = try await command(GroupJoinAddress.parse(link.url), "revoke", crypto: crypto)
        guard reply.revoked == true else { throw GroupJoinError.response }
        var result = link
        result.revokedAt = .now
        return result
    }

    func application(for preview: PublicGroupPreview, guest: Invitation, crypto: CloudCrypto) throws -> PublicGroupApplication {
        let id = GroupJoinAddress.newID()
        let payload = Application(group: preview.descriptor.group, link: preview.address.id, request: id, guest: guest)
        let sealed = try crypto.seal(JSONEncoder().encode(payload), to: preview.descriptor.admin)
        let envelope = try JSONEncoder().encode(Envelope(key: guest.signingKey, data: sealed.base64URL))
        return .init(url: preview.address.link, id: id, envelope: envelope.base64URL)
    }

    func update(_ application: PublicGroupApplication, crypto: CloudCrypto) async throws -> String {
        let address = try GroupJoinAddress.parse(application.url)
        let reply = try await command(address, application.state == "unsent" ? "apply" : "status", crypto: crypto,
                                      data: application.state == "unsent"
                                          ? ["request": application.id, "envelope": application.envelope] : [:])
        guard reply.request == application.id, let state = reply.state,
              ["pending", "approved", "declined"].contains(state) else { throw GroupJoinError.response }
        return state
    }

    func updateContact(_ outgoing: PublicContactApplication, crypto: CloudCrypto) async throws -> String {
        let application = outgoing.application
        let address = try GroupJoinAddress.parse(application.url)
        guard address.contact, outgoing.descriptor.contact == true,
              address.id == outgoing.descriptor.link, address.origin == outgoing.descriptor.origin else { throw GroupJoinError.link }
        let reply = try await command(address, application.state == "unsent" ? "apply" : "status", crypto: crypto,
                                      data: application.state == "unsent"
                                          ? ["request": application.id, "envelope": application.envelope] : [:])
        guard reply.request == application.id, let state = reply.state,
              ["pending", "approved", "declined"].contains(state) else { throw GroupJoinError.response }
        if state != "pending" {
            guard let receipt = reply.receipt else { throw GroupJoinError.response }
            try Self.verifyContactReceipt(receipt, address: address, request: application.id,
                                          guest: crypto.id, decision: state, admin: outgoing.descriptor.admin)
        }
        return state
    }

    static func contactDecisionBytes(address: GroupJoinAddress, request: String, guest: String, decision: String) -> Data {
        Data(["submarine-contact-decision/v1", address.origin, address.id, request, guest, decision].joined(separator: "\n").utf8)
    }

    static func verifyContactReceipt(_ receipt: String, address: GroupJoinAddress, request: String,
                                     guest: String, decision: String, admin: Invitation) throws {
        guard address.contact, GroupJoinAddress.validID(request), GroupWire.validMember(guest),
              ["approved", "declined"].contains(decision),
              try admin.verifies(GroupJoinAddress.decode(receipt, limit: 2200),
                  data: contactDecisionBytes(address: address, request: request, guest: guest, decision: decision))
        else { throw GroupJoinError.link }
    }

    func reviews(_ link: PublicGroupLink, group: String, crypto: CloudCrypto) async throws -> [PublicGroupReview] {
        let address = try GroupJoinAddress.parse(link.url)
        let reply = try await command(address, "list", crypto: crypto)
        guard let applications = reply.applications else { throw GroupJoinError.response }
        return applications.prefix(30).compactMap { item in
            try? decrypt(item, address: address, group: group, crypto: crypto)
        }
    }

    func decide(_ decision: PublicGroupDecision, crypto: CloudCrypto) async throws {
        let state = decision.approve ? "approved" : "declined"
        let review = decision.review
        let address = try GroupJoinAddress.parse(review.url)
        var data = ["request": review.id, "decision": state]
        if address.contact {
            let bytes = Self.contactDecisionBytes(address: address, request: review.id, guest: review.guest.id, decision: state)
            data["receipt"] = try crypto.signing.signature(for: bytes).derRepresentation.base64URL
        }
        let reply = try await command(address, "decide", crypto: crypto, data: data)
        guard reply.request == review.id, reply.state == state else { throw GroupJoinError.response }
    }

    private func decrypt(_ item: Listed, address: GroupJoinAddress, group: String, crypto: CloudCrypto) throws -> PublicGroupReview {
        guard GroupJoinAddress.validID(item.request), GroupWire.validMember(item.guest) else { throw GroupJoinError.link }
        let envelope: Envelope = try unwrap(item.envelope, limit: 16000)
        let sender = Invitation(fingerprint: item.guest, name: "", hosts: [], signingKey: envelope.key)
        let bytes = try crypto.open(GroupJoinAddress.decode(envelope.data, limit: 12000), from: sender)
        let request = try JSONDecoder().decode(Application.self, from: bytes)
        guard request.group == group, request.link == address.id, request.request == item.request,
              request.guest.id == sender.id, request.guest.signingKey == sender.signingKey else { throw GroupJoinError.link }
        return .init(url: address.link, id: item.request, guest: try verified(request.guest, own: crypto.id))
    }

    private func verified(_ value: Invitation, own: String) throws -> Invitation {
        let raw = Invitation.prefix + value.wire(signature: value.signature).base64URL
        let result = try Invitation.parse(raw, own: own)
        guard result.version == 2 else { throw GroupJoinError.link }
        return result
    }

    private func unwrap<T: Decodable>(_ value: String, limit: Int) throws -> T {
        try JSONDecoder().decode(T.self, from: GroupJoinAddress.decode(value, limit: limit))
    }

    private func command(_ address: GroupJoinAddress, _ action: String, crypto: CloudCrypto,
                         data: [String: String] = [:], provision: String? = nil) async throws -> Response {
        let timestamp = PublicGroupLink.now
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        let hash = try Invitation.digest(encoder.encode(data))
        let input = [address.contact ? "submarine-contact-join/v1" : "submarine-group-join/v1", action, address.id, String(timestamp), hash].joined(separator: "\n")
        let signature = try crypto.signing.signature(for: Data(input.utf8)).derRepresentation
        var request = URLRequest(url: address.endpoint)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let provision { request.setValue("Bearer " + provision, forHTTPHeaderField: "Authorization") }
        request.httpBody = try encoder.encode(Command(action: action, time: timestamp,
                                                       key: crypto.signing.publicKey.derRepresentation.base64URL,
                                                       sig: signature.base64URL, data: data))
        return try await exchange(request)
    }

    private func exchange(_ input: URLRequest) async throws -> Response {
        var request = input
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.timeoutInterval = 10
        if let requestOverride {
            let (status, data) = try await requestOverride(request)
            return try decodeResponse(data, status: status)
        }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        let session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (stream, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse,
              response.expectedContentLength <= 512 * 1024 else { throw GroupJoinError.response }
        var data = Data()
        for try await byte in stream {
            guard data.count < 512 * 1024 else { throw GroupJoinError.response }
            data.append(byte)
        }
        return try decodeResponse(data, status: http.statusCode)
    }

    private func decodeResponse(_ data: Data, status: Int) throws -> Response {
        guard data.count <= 512 * 1024 else { throw GroupJoinError.response }
        let decoded = try? JSONDecoder().decode(Response.self, from: data)
        guard status == 200 else { throw GroupJoinError.http(status, decoded?.error ?? "") }
        guard let decoded else { throw GroupJoinError.response }
        return decoded
    }
}
