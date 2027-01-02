import CryptoKit
import FirebaseCore
import FirebaseMessaging
import Foundation

private enum RelayIOSError: LocalizedError {
    case configuration, ticket, expired, identity, network, confirmation
    case firebaseHTTP(Int, String)
    case timeout

    var errorDescription: String? {
        switch self {
        case .configuration: "Нужен GoogleService-Info.plist для этой сборки iOS."
        case .ticket: "Билет Relay недействителен, просрочен или выпущен для другого проекта Firebase."
        case .expired: "Срок действия билета Relay истёк. Запросите подключение заново."
        case .identity: "Билет Relay привязан к другому профилю или устройству."
        case .network: "Firebase или Relay не ответил на запрос."
        case .timeout: "Истекло время ожидания ответа Firebase. Проверьте сеть."
        case let .firebaseHTTP(code, stage):
            "Firebase отклонил запрос (HTTP \(code)). \(stage)"
        case .confirmation: "Relay не подтвердил регистрацию. Проверьте поддержку iOS на сервере."
        }
    }
}

private struct RelayFirebase: Codable, Equatable {
    let project: String
    let app: String
    let sender: String
    let key: String
    let bundle: String

    init(_ data: Data, expectedBundle: String? = Bundle.main.bundleIdentifier) throws {
        guard data.count <= 64 * 1024,
              let values = try PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any],
              let project = values["PROJECT_ID"] as? String, Self.matches(project, "[a-z0-9-]{4,80}"),
              let app = values["GOOGLE_APP_ID"] as? String, Self.matches(app, "1:[0-9]+:ios:[a-f0-9]+"),
              let sender = values["GCM_SENDER_ID"] as? String, Self.matches(sender, "[0-9]{5,24}"),
              app.hasPrefix("1:" + sender + ":ios:"),
              let key = values["API_KEY"] as? String, Self.matches(key, "[a-zA-Z0-9_-]{20,128}"),
              let bundle = values["BUNDLE_ID"] as? String, bundle == expectedBundle
        else { throw RelayIOSError.configuration }
        self.project = project
        self.app = app
        self.sender = sender
        self.key = key
        self.bundle = bundle
    }

    static func matches(_ value: String, _ pattern: String) -> Bool {
        value.range(of: "^" + pattern + "$", options: .regularExpression) != nil
    }
}

private struct IOSRelayDescriptor: Codable, Equatable {
    let version: Int
    let relayId: String
    let databaseUrl: String
    let authProjectId: String
    let fcmProjectId: String
    let androidPackage: String
    let relayPublicKey: String
    let relaySigningKey: String

    func validate(_ firebase: RelayFirebase) throws {
        guard version == 2, RelayFirebase.matches(relayId, "[a-f0-9]{32}"),
              firebase.project == authProjectId, firebase.project == fcmProjectId,
              let url = URLComponents(string: databaseUrl), url.scheme == "https",
              url.user == nil, url.password == nil, url.port == nil,
              url.path.isEmpty, url.query == nil, url.fragment == nil,
              let host = url.host, RelayFirebase.matches(host, #"[a-z0-9.-]+\.(firebaseio\.com|firebasedatabase\.app)"#),
              Data(base64URL: relayPublicKey)?.count == 32, Data(base64URL: relaySigningKey)?.count == 32
        else { throw RelayIOSError.ticket }
    }
}

private struct IOSStandardPushChannel: Decodable {
    let operatorProfile: String?
    let relay: IOSRelayDescriptor
}

private struct IOSPairingRequest: Codable, Equatable {
    let expires: Int64
    let nonce: String
    let profile: String
    let relay: String
    let replyKey: String

    func context(_ domain: String) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return Data((domain + "\n" + (try encoder.encode(self)).base64URL).utf8)
    }
}

private struct IOSPairingPending: Codable {
    let request: IOSPairingRequest
    let payload: String
    let replySecret: Data
    var sentAt: Date?
    var renewals: Int
    var direct: Bool? = nil
}

private struct IOSRelayTicket: Decodable {
    let descriptor: IOSRelayDescriptor
    let device: String
    let epoch: String
    let until: Int64
    let customToken: String

    init(_ raw: String, firebase: RelayFirebase) throws {
        let prefix = "submarine-push-v2:"
        let cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard cleaned.hasPrefix(prefix), cleaned.utf8.count <= 4096 else { throw RelayIOSError.ticket }
        self = try JSONDecoder().decode(Self.self, from: Data(cleaned.dropFirst(prefix.count).utf8))
        try descriptor.validate(firebase)
        guard until > IOSRelayTransport.now else { throw RelayIOSError.expired }
        guard RelayFirebase.matches(device, "[a-f0-9]{64}"), RelayFirebase.matches(epoch, "[a-f0-9]{32}"),
              RelayFirebase.matches(customToken, #"[a-zA-Z0-9_.-]{40,3500}"#)
        else { throw RelayIOSError.ticket }
    }
}

private struct IOSRelayLease: Codable {
    let descriptor: IOSRelayDescriptor
    let device: String
    let epoch: String
    let profile: String
    var credential: String
    var until: Int64
    var registrationDigest: String?
}

private enum IOSRelayTransport {
    static let permanent: Int64 = 253402300799000
    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let session: URLSession = {
        let settings = URLSessionConfiguration.ephemeral
        settings.httpShouldSetCookies = false
        settings.urlCredentialStorage = nil
        settings.timeoutIntervalForRequest = 8
        settings.timeoutIntervalForResource = 10
        return URLSession(configuration: settings, delegate: NoRedirect(), delegateQueue: nil)
    }()

    static var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    static func directEnrollment(_ descriptor: IOSRelayDescriptor, nonce: String,
                                 envelope: String?) async throws -> String? {
        let path = descriptor.databaseUrl + "/spr_v2/" + descriptor.relayId + "/direct/" + nonce
        if let envelope {
            guard envelope.utf8.count <= 4096 else { throw RelayIOSError.configuration }
            _ = try await request(path + "/request.json", parameters: ["print": "silent"],
                                  method: "PUT", body: JSONEncoder().encode(envelope))
            return nil
        }
        let reply = try await request(path + "/reply.json", parameters: [:])
        guard !reply.isEmpty else { return nil }
        guard reply["nonce"] as? String == nonce, let until = reply["until"] as? Int64,
              until > now, let answer = reply["data"] as? String else { throw RelayIOSError.confirmation }
        return answer
    }

    static func exchange(_ ticket: IOSRelayTicket, firebase: RelayFirebase) async throws -> (token: String, refresh: String) {
        let values = try await request("https://identitytoolkit.googleapis.com/v1/accounts:signInWithCustomToken",
                                       parameters: ["key": firebase.key], method: "POST",
                                       body: JSONSerialization.data(withJSONObject: [
                                        "token": ticket.customToken, "returnSecureToken": true
                                       ]))
        guard let token = values["idToken"] as? String, let refresh = values["refreshToken"] as? String else {
            throw RelayIOSError.ticket
        }
        try checkClaims(token, device: ticket.device, epoch: ticket.epoch, relay: ticket.descriptor.relayId, firebase: firebase)
        return (token, refresh)
    }

    static func refresh(_ lease: IOSRelayLease, firebase: RelayFirebase) async throws -> (token: String, refresh: String) {
        var query = URLComponents()
        query.queryItems = [.init(name: "grant_type", value: "refresh_token"), .init(name: "refresh_token", value: lease.credential)]
        let body = query.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B") ?? ""
        let values = try await request("https://securetoken.googleapis.com/v1/token",
                                       parameters: ["key": firebase.key], method: "POST", body: Data(body.utf8),
                                       contentType: "application/x-www-form-urlencoded")
        guard let token = values["id_token"] as? String, let refresh = values["refresh_token"] as? String,
              values["user_id"] as? String == lease.device, values["project_id"] as? String == firebase.sender
        else { throw RelayIOSError.identity }
        try checkClaims(token, device: lease.device, epoch: lease.epoch, relay: lease.descriptor.relayId, firebase: firebase)
        return (token, refresh)
    }

    static func submit(_ lease: IOSRelayLease, token: String, kind: String, operation: String,
                       payload: [String: Any], signing: P256.Signing.PrivateKey) async throws -> String {
        guard Invitation.digest(signing.publicKey.derRepresentation) == lease.profile,
              let serverKey = Data(base64URL: lease.descriptor.relayPublicKey) else { throw RelayIOSError.identity }
        let id = UUID().uuidString.lowercased().replacingOccurrences(of: "-", with: "")
        let issued = now
        let expires = issued + (kind == "call" ? 25_000 : 120_000)
        let context = ["submarine-push/request/v2", lease.descriptor.relayId, lease.device, kind,
                       lease.epoch, id, operation, String(issued), String(expires)].joined(separator: "\n")
        let privateKey = Curve25519.KeyAgreement.PrivateKey()
        let shared = try privateKey.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: serverKey))
        let key = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: Data(repeating: 0, count: 32),
                                                 sharedInfo: Data("submarine-push/token/v2".utf8), outputByteCount: 32)
        let encrypted = try AES.GCM.seal(JSONSerialization.data(withJSONObject: payload), using: key,
                                         authenticating: Data(context.utf8))
        guard let combined = encrypted.combined else { throw RelayIOSError.configuration }
        let box = (privateKey.publicKey.rawRepresentation + combined).base64URL
        guard box.utf8.count <= 20_000 else { throw RelayIOSError.configuration }
        let proof = try signing.signature(for: Data((context + "\n" + box).utf8)).derRepresentation.base64URL
        let bytes = try JSONSerialization.data(withJSONObject: ["request": [
            "epoch": lease.epoch, "id": id, "op": operation, "iat": issued, "exp": expires, "box": box, "sig": proof
        ]])
        _ = try await request(path(lease, "queue/\(lease.device)/" + kind),
                              parameters: ["auth": token, "print": "silent"], method: "PUT", body: bytes)
        return id
    }

    static func confirmation(_ lease: IOSRelayLease, token: String, requestID: String?, probe: Bool = false) async throws -> Int64? {
        let signed = try await request(path(lease, "status/" + lease.device), parameters: ["auth": token])
        guard !signed.isEmpty else { return nil }
        guard let value = signed["data"] as? String, value.utf8.count <= 8192,
              let proof = signed["signature"] as? String, let signature = Data(base64URL: proof),
              let key = Data(base64URL: lease.descriptor.relaySigningKey), let data = Data(base64URL: value),
              try Curve25519.Signing.PublicKey(rawRepresentation: key)
                .isValidSignature(signature, for: Data(("submarine-push/record/v2\n" + value).utf8)),
              let status = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              status["device"] as? String == lease.device, status["profile"] as? String == lease.profile,
              status["relayId"] as? String == lease.descriptor.relayId
        else { throw RelayIOSError.confirmation }
        if let requestID, status["request"] as? String != requestID { return nil }
        if requestID == nil {
            // A cold launch can reuse the saved subscription only after checking its signed receipt.
            guard status["result"] as? String == "registered", let until = status["until"] as? Int64,
                  until > now, until == lease.until || until == permanent else { return nil }
            return until
        }
        guard status["result"] as? String == (probe ? "probe" : "registered"),
              let date = status["until"] as? Int64, date > now else { throw RelayIOSError.confirmation }
        if probe {
            guard let webRegistered = status["webRegistered"] as? Bool else { throw RelayIOSError.confirmation }
            return webRegistered ? date : 0
        }
        return date
    }

    private static func checkClaims(_ token: String, device: String, epoch: String, relay: String, firebase: RelayFirebase) throws {
        let fields = token.split(separator: ".")
        guard fields.count == 3, let data = Data(base64URL: String(fields[1])),
              let claims = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              claims["sub"] as? String == device, claims["aud"] as? String == firebase.project,
              claims["spr_relay"] as? String == relay, claims["spr_epoch"] as? String == epoch
        else { throw RelayIOSError.identity }
    }

    private static func path(_ lease: IOSRelayLease, _ path: String) -> String {
        lease.descriptor.databaseUrl + "/spr_v2/" + lease.descriptor.relayId + "/" + path + ".json"
    }

    private static func request(_ endpoint: String, parameters: [String: String], method: String = "GET",
                                body: Data? = nil, contentType: String = "application/json") async throws -> [String: Any] {
        guard var address = URLComponents(string: endpoint) else { throw RelayIOSError.configuration }
        address.queryItems = parameters.map { .init(name: $0.key, value: $0.value) }
        guard let url = address.url else { throw RelayIOSError.configuration }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        request.httpMethod = method
        request.httpBody = body
        if url.host() == "identitytoolkit.googleapis.com" || url.host() == "securetoken.googleapis.com" {
            request.setValue(Bundle.main.bundleIdentifier, forHTTPHeaderField: "X-Ios-Bundle-Identifier")
        }
        if body != nil { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        do {
            let (bytes, response) = try await session.bytes(for: request)
            guard let status = (response as? HTTPURLResponse)?.statusCode else { throw RelayIOSError.network }
            guard (200...299).contains(status) else {
                let stage: String
                if url.path.contains("/direct/") {
                    stage = "Проверьте поддержку прямого подключения на Relay и правила Firebase."
                } else if url.path.hasSuffix("/register.json") && (status == 401 || status == 403) {
                    stage = "Проверьте доступ к очереди регистрации. Предыдущая заявка может ещё ожидать обработки."
                } else if url.path.contains("/queue/") {
                    stage = "Не удалось передать запрос в очередь Relay."
                } else if url.path.contains("/status/") {
                    stage = "Не удалось получить подтверждение Relay."
                } else {
                    stage = "Не удалось получить токен Firebase."
                }
                throw RelayIOSError.firebaseHTTP(status, stage)
            }
            guard response.expectedContentLength <= 32768 else { throw RelayIOSError.network }
            var data = Data()
            for try await byte in bytes {
                guard data.count < 32768 else { throw RelayIOSError.network }
                data.append(byte)
            }
            if data.isEmpty || data == Data("null".utf8) { return [:] }
            guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw RelayIOSError.network }
            return json
        } catch is CancellationError { throw CancellationError() }
        catch let error as RelayIOSError { throw error }
        catch let error as URLError where error.code == .timedOut { throw RelayIOSError.timeout }
        catch { throw RelayIOSError.network }
    }
}

struct IOSRelaySignal {
    enum Kind: String { case wake, call, test }

    let kind: Kind
    let id: String
    let expires: Int64

    init?(_ payload: [AnyHashable: Any], relayID: String, device: String, now: Int64) {
        guard payload["spr_v"] as? String == "2",
              payload["relay"] as? String == relayID, payload["device"] as? String == device,
              (payload["aps"] as? [String: Any])?["content-available"] as? Int == 1,
              let name = payload["kind"] as? String, let kind = Kind(rawValue: name),
              let id = payload["event_id"] as? String, RelayFirebase.matches(id, "[a-f0-9]{32}"),
              let deadline = payload["expires"] as? String, let expires = Int64(deadline),
              expires > now, expires <= now + 125_000 else { return nil }
        self.kind = kind
        self.id = id
        self.expires = expires
    }
}


private struct WebCompanionPending: Codable {
    let profile: String
    let nonce: String
    let secret: Data
    let vapidPrivate: Data
    let subject: String
    let expires: Int64
}

private struct WebCompanionRegistration: Codable {
    let profile: String
    let token: String
}

private struct WebCompanionSubscription: Decodable {
    let endpoint: String
    let p256dh: String
    let auth: String

    func validate() throws {
        guard endpoint.utf8.count <= 2048, let parts = URLComponents(string: endpoint),
              parts.scheme == "https", let host = parts.host, host.hasSuffix(".push.apple.com"),
              parts.user == nil, parts.password == nil, parts.port == nil, parts.fragment == nil,
              !parts.path.isEmpty, let key = Data(base64URL: p256dh), key.count == 65, key.first == 4,
              Data(base64URL: auth)?.count == 16 else { throw RelayIOSError.configuration }
        _ = try P256.KeyAgreement.PublicKey(x963Representation: key)
    }
}

@MainActor
final class IOSPushRelay: NSObject, ObservableObject, MessagingDelegate, PairingMailboxClient {
    static let shared = IOSPushRelay()
    private static let configKey = "ios-firebase-client-v1"
    private static let leaseKey = "ios-push-relay-lease-v2"
    private static let webKey = "ios-web-push-registration-v1"
    private static let webPendingKey = "ios-web-push-pending-v1"

    @Published private(set) var webCompanion = false
    @Published private(set) var webSetupStatus = "Спутник не подключён"
    var hasActiveTicket: Bool {
        paired && !configurationRestartRequired && (lease?.until ?? 0) > IOSRelayTransport.now
    }
    var ticketExpired: Bool {
        guard let lease, !configurationRestartRequired else { return false }
        return lease.until <= IOSRelayTransport.now
    }
    var registrationConfirmed: Bool { hasActiveTicket && registered && PushNotifications.enabled }
    var webConnected: Bool { webCompanion && registrationConfirmed }
    private var webRegistration: WebCompanionRegistration?
    private var webPending: WebCompanionPending?
    private var webPause: Task<Void, Never>?
    var webGrants: ((_ kind: String) -> [String])?


    @Published private(set) var status = "Firebase не настроен"
    @Published private(set) var configured = false
    @Published private(set) var configurationRestartRequired = false
    @Published private(set) var paired = false
    @Published private(set) var registered = false
    @Published private(set) var checkingRegistration = false
    @Published private(set) var relayCheck = ""
    @Published private(set) var checkingRelay = false
    @Published private(set) var busy = false
    @Published private(set) var pairingStatus = ""
    @Published private(set) var pairingWaiting = false
    @Published private(set) var operatorAvailable = false
    private static let pairingKey = "ios-push-pairing-v1"
    private var standard: IOSStandardPushChannel?
    private var pendingPair: IOSPairingPending? {
        didSet { enrollment = pendingPair.flatMap(Self.makeEnrollment) }
    }
    private var enrollment: String?
    private var directTask: Task<Void, Never>?
    private var pairingNextPoll = Date.distantPast
    private var pairingNextSend = Date.distantPast
    var operatorID: String? { standard?.operatorProfile }
    var pairingNonce: String? { pendingPair?.direct == true ? nil : pendingPair?.request.nonce }
    var onPairingRequest: (() -> Void)?
    var hasStandardChannel: Bool { standard != nil }
    var directPairing: Bool { pendingPair?.direct == true }
    var canRequestPairing: Bool { !recoveringRegistration && configured && hasStandardChannel && !hasActiveTicket && !pairingWaiting && !busy }

    var signedEnrollment: String? {
        guard let pending = pendingPair, pending.request.expires > IOSRelayTransport.now else { return nil }
        return enrollment
    }

    private static func makeEnrollment(_ pending: IOSPairingPending) -> String? {
        guard pending.request.expires > IOSRelayTransport.now,
              let signing = try? ProfileKey.load(),
              Invitation.digest(signing.publicKey.derRepresentation) == pending.request.profile,
              let request = try? JSONSerialization.jsonObject(with: Data(pending.payload.utf8)),
              let envelope = try? JSONSerialization.data(withJSONObject: [
                  "request": request, "spki": signing.publicKey.derRepresentation.base64URL
              ], options: [.sortedKeys]) else { return nil }
        return String(decoding: envelope, as: UTF8.self)
    }

    func acceptStandaloneEnrollment(_ response: String) async {
        guard signedEnrollment != nil else {
            pairingStatus = "Нет действующей заявки. Сначала запросите подключение Relay."
            return
        }
        pairingStatus = "Ответ Relay не прошёл проверку. Выберите ответ на текущую заявку."
        var signedResponse = response
        if let wrapper = try? JSONSerialization.jsonObject(with: Data(response.utf8)) as? [String: Any],
           let nonce = wrapper["nonce"] as? String, let data = wrapper["data"] as? String {
            guard nonce == pendingPair?.request.nonce else { pairingStatus = "Ответ относится к другой заявке"; return }
            signedResponse = data
        }
        await acceptSignedPairingReply(signedResponse, allowUnsignedDecline: false)
    }
    var grants: () -> [String] = { [] }

    private var firebase: RelayFirebase?
    private var lease: IOSRelayLease?
    private var apnsToken: Data?
    private var installationID: String?
    private var auth: String?
    private var nextRefresh = Date.distantPast
    private var nextRegistrationAttempt = Date.distantPast
    private var registrationFailures = 0
    private var recoveringRegistration = false
    private var nextWake: [String: Date] = [:]
    private var receivedSignals: [String: Int64] = [:]
    private var pendingWakePeers = Set<String>()
    private var wakeDispatch: Task<Void, Never>?
    private var desiredBadge: Int?
    @Published private(set) var sentBadge: Int?
    @Published private(set) var badgeSendFailed = false
    private var badgeRevision = 0
    private var sentBadgeRevision = -1
    private var registration: Task<Void, Never>?
    private var firebaseTimeout: Task<Void, Never>?

    func configure() {
        if let key = try? ProfileKey.load(),
           let data = try? ProfileKey.read(Self.webKey),
           let record = try? JSONDecoder().decode(WebCompanionRegistration.self, from: data),
           record.profile == Invitation.digest(key.publicKey.derRepresentation) {
            webRegistration = record
            webCompanion = true
            webSetupStatus = "Подписка спутника сохранена. Ожидается подтверждение Relay."
        }
        if let data = try? ProfileKey.read(Self.webPendingKey),
           let pending = try? JSONDecoder().decode(WebCompanionPending.self, from: data),
           pending.expires > IOSRelayTransport.now { webPending = pending }
        do {
            if let stored = try? ProfileKey.read(Self.configKey), let options = try? RelayFirebase(stored) {
                try activate(options)
            } else {
                try activateBundledFirebase()
            }
        } catch {
            status = "Не удалось подключить встроенный Firebase. " + error.localizedDescription
        }
        if let data = try? ProfileKey.read(Self.pairingKey), let pending = try? JSONDecoder().decode(IOSPairingPending.self, from: data),
           pending.request.expires > IOSRelayTransport.now,
           pending.request.relay == standard?.relay.relayId,
           let profile = try? ProfileKey.load(), Invitation.digest(profile.publicKey.derRepresentation) == pending.request.profile {
            pendingPair = pending
            pairingWaiting = true
            pairingStatus = pending.direct == true ? "Ожидаем ответ Relay" : "Ожидаем разрешение оператора"
        }
        if let saved = try? ProfileKey.read(Self.leaseKey), let record = try? JSONDecoder().decode(IOSRelayLease.self, from: saved),
           let firebase, (try? record.descriptor.validate(firebase)) != nil {
            lease = record
            paired = record.until > IOSRelayTransport.now
            if !paired, record.registrationDigest != nil, webRegistration?.profile == record.profile {
                recoverMigratedRegistration(record)
            }
            if paired {
                status = "Relay подключён. Ожидается регистрация Firebase."
                try? savePairing(nil)
            }
        }
    }

    // SideStore can rewrite CFBundleIdentifier. The original build identifier is
    // used only for the client configuration shipped inside this signed bundle.
    func activateBundledFirebase() throws {
        let url = Bundle.main.url(forResource: "GoogleService-Info", withExtension: "plist",
                                  subdirectory: "FirebaseResources")
            ?? Bundle.main.url(forResource: "GoogleService-Info", withExtension: "plist")
        guard let url else { throw RelayIOSError.configuration }
        let original = Bundle.main.object(forInfoDictionaryKey: "SubmarineFirebaseBundleID") as? String
        let options = try RelayFirebase(Data(contentsOf: url), expectedBundle: original ?? Bundle.main.bundleIdentifier)
        try activate(options)
    }

    func importConfiguration(_ data: Data) throws {
        let options = try RelayFirebase(data)
        if let existing = FirebaseApp.app(), existing.options.googleAppID != options.app {
            // The default Firebase app and Messaging instance cannot be safely swapped in a running session.
            // Persist the new project first, and stop the old registration before the next cold launch.
            try ProfileKey.replace(data, account: Self.configKey)
            PushNotifications.shared.setEnabled(false)
            try? ProfileKey.remove(Self.webKey)
            try? ProfileKey.remove(Self.webPendingKey)
            try? ProfileKey.remove(Self.leaseKey)
            try? savePairing(nil)
            webRegistration = nil
            webPending = nil
            webCompanion = false
            webSetupStatus = "Подключите спутник к новому проекту после перезапуска"
            standard = nil
            configured = false
            paired = false
            registered = false
            configurationRestartRequired = true
            status = "Настройки нового Firebase сохранены. Полностью закройте и снова откройте Submarine, затем подключите новый Relay."
            return
        }
        try activate(options)
        try ProfileKey.replace(data, account: Self.configKey)
        configurationRestartRequired = false
        if let apnsToken { setAPNS(apnsToken) }
    }

    private func activate(_ settings: RelayFirebase) throws {
        if let existing = FirebaseApp.app() {
            guard existing.options.googleAppID == settings.app else { throw RelayIOSError.configuration }
        } else {
            let options = FirebaseOptions(googleAppID: settings.app, gcmSenderID: settings.sender)
            options.projectID = settings.project
            options.apiKey = settings.key
            options.bundleID = settings.bundle
            FirebaseApp.configure(options: options)
        }
        firebase = settings
        standard = nil
        if let url = Bundle.main.url(forResource: "standard-push-channel", withExtension: "json", subdirectory: "FirebaseResources"),
           let data = try? Data(contentsOf: url),
           let config = try? JSONDecoder().decode(IOSStandardPushChannel.self, from: data),
           config.operatorProfile.map({ RelayFirebase.matches($0, "[a-f0-9]{64}") }) ?? true,
           (try? config.relay.validate(settings)) != nil {
            standard = config
        }
        configured = true
        status = "Firebase настроен. Подключите Relay."
        let messaging = Messaging.messaging()
        messaging.isAutoInitEnabled = PushNotifications.enabled && apnsToken != nil
        messaging.delegate = self
    }

    private func recoverMigratedRegistration(_ record: IOSRelayLease) {
        recoveringRegistration = true
        Task {
            defer { recoveringRegistration = false }
            guard let firebase, let result = try? await IOSRelayTransport.refresh(record, firebase: firebase),
                  let until = try? await IOSRelayTransport.confirmation(record, token: result.token, requestID: nil),
                  until == IOSRelayTransport.permanent, lease?.device == record.device,
                  lease?.epoch == record.epoch, !UserDefaults.standard.bool(forKey: "profileSignedOut")
            else { return }
            var updated = record
            updated.credential = result.refresh
            updated.until = until
            guard (try? save(updated)) != nil else { return }
            paired = true
            auth = result.token
            nextRefresh = .now.addingTimeInterval(45 * 60)
            try? savePairing(nil)
            submitIfReady()
        }
    }

    private func expireTicketIfNeeded() {
        guard paired, ticketExpired else { return }
        registration?.cancel()
        registered = false
        paired = false
        auth = nil
        nextRefresh = .distantPast
        status = RelayIOSError.expired.localizedDescription
    }

    func updatePairingAvailability(contacts: Set<String>, diskReady: Bool) {
        expireTicketIfNeeded()
        let available = diskReady && (operatorID.map(contacts.contains) ?? false)
        if available != operatorAvailable { operatorAvailable = available }
        renewExpiredTicketIfNeeded()
    }

    func renewExpiredTicketIfNeeded() {
        guard !recoveringRegistration, PushNotifications.enabled, canRequestPairing, ticketExpired,
              let lease, lease.descriptor == standard?.relay,
              let profile = try? ProfileKey.load(),
              Invitation.digest(profile.publicKey.derRepresentation) == lease.profile else { return }
        // Request a new signed ticket once per expired lease. A refusal or cancellation stays final.
        let key = "relayRenewalRequestedUntil"
        let until = String(lease.until)
        guard UserDefaults.standard.string(forKey: key) != until else { return }
        UserDefaults.standard.set(until, forKey: key)
        requestPairing()
    }

    func requestPairing() {
        expireTicketIfNeeded()
        guard canRequestPairing else { return }
        do {
            try createPairingRequest(renewals: 0)
            resumeDirectPairing()
        }
        catch { pairingStatus = error.localizedDescription }
    }

    private func createPairingRequest(renewals: Int) throws {
        guard let standard else { throw RelayIOSError.configuration }
        let signing = try ProfileKey.load()
        let replyKey = Curve25519.KeyAgreement.PrivateKey()
        let nonce = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0).map { String(format: "%02x", $0) }.joined() }
        let request = IOSPairingRequest(expires: IOSRelayTransport.now + 7 * 24 * 60 * 60 * 1000, nonce: nonce,
            profile: Invitation.digest(signing.publicKey.derRepresentation), relay: standard.relay.relayId,
            replyKey: replyKey.publicKey.rawRepresentation.base64URL)
        let signature = try signing.signature(for: request.context("submarine-push/pair/request/v1")).derRepresentation.base64URL
        var fields = try JSONSerialization.jsonObject(with: JSONEncoder().encode(request)) as? [String: Any] ?? [:]
        fields["signature"] = signature
        let payload = String(decoding: try JSONSerialization.data(withJSONObject: fields), as: UTF8.self)
        try savePairing(.init(request: request, payload: payload, replySecret: replyKey.rawRepresentation, renewals: renewals, direct: true))
        pairingStatus = "Заявка подготовлена к отправке"
        pairingNextPoll = .distantPast
        pairingNextSend = .distantPast
    }

    func resumeDirectPairing() {
        if pendingPair?.direct == true, signedEnrollment == nil {
            try? savePairing(nil)
            pairingStatus = "Срок заявки истёк. Запросите подключение заново."
            return
        }
        guard !recoveringRegistration, !hasActiveTicket, !busy, directTask == nil, let standard,
              let pending = pendingPair, pending.direct == true, let envelope = signedEnrollment,
              !UserDefaults.standard.bool(forKey: "profileSignedOut") else { return }
        let nonce = pending.request.nonce
        directTask = Task {
            defer { directTask = nil }
            do {
                for delay in [0, 2, 4, 6, 8, 10, 15, 20, 30, 45, 60] {
                    if delay > 0 { try await Task.sleep(for: .seconds(delay)) }
                    try Task.checkCancellation()
                    guard pendingPair?.request.nonce == nonce, !hasActiveTicket else { return }
                    if let response = try await IOSRelayTransport.directEnrollment(standard.relay, nonce: nonce, envelope: nil) {
                        try Task.checkCancellation()
                        pairingStatus = "Ответ Relay не прошёл проверку."
                        await acceptSignedPairingReply(response, allowUnsignedDecline: false)
                        return
                    }
                    // A previous response may have expired while the app was closed.
                    let sentAt = pendingPair?.sentAt
                    if sentAt == nil || sentAt.map({ Date.now.timeIntervalSince($0) >= 3600 }) == true {
                        pairingStatus = "Отправляем заявку напрямую в Relay…"
                        _ = try await IOSRelayTransport.directEnrollment(standard.relay, nonce: nonce, envelope: envelope)
                        try Task.checkCancellation()
                        guard var saved = pendingPair, saved.request.nonce == nonce else { return }
                        saved.sentAt = .now
                        try savePairing(saved)
                    }
                    pairingStatus = "Заявка отправлена. Ожидаем ответ Relay."
                }
                pairingStatus = "Relay пока не ответил. Повторите проверку этой заявки."
            } catch {
                guard !Task.isCancelled, pendingPair?.request.nonce == nonce else { return }
                pairingStatus = error.localizedDescription
            }
        }
    }

    func cancelPairing() {
        directTask?.cancel()
        guard !busy else { return }
        do { try savePairing(nil); pairingStatus = "Заявка отменена" }
        catch { pairingStatus = error.localizedDescription }
    }

    private func savePairing(_ value: IOSPairingPending?) throws {
        if let value { try ProfileKey.replace(JSONEncoder().encode(value), account: Self.pairingKey) }
        else { try ProfileKey.remove(Self.pairingKey) }
        pendingPair = value
        pairingWaiting = value != nil
    }

    func pairingOutbound(peer: String) -> (nonce: String, data: String)? {
        guard pendingPair?.direct != true, peer == operatorID, operatorAvailable, !paired, !busy, Date.now >= pairingNextSend,
              let pending = pendingPair else { return nil }
        if pending.request.expires <= IOSRelayTransport.now {
            try? savePairing(nil)
            pairingStatus = "Срок заявки истёк"
            return nil
        }
        if let sent = pending.sentAt {
            // Keep the original reply key and nonce while the operator is processing the request.
            guard Date.now.timeIntervalSince(sent) >= 3600 else { return nil }
        }
        guard let current = pendingPair else { return nil }
        pairingNextSend = .now.addingTimeInterval(30)
        return (current.request.nonce, current.payload)
    }

    func pairingSent(_ nonce: String) {
        guard var pending = pendingPair, pending.request.nonce == nonce else { return }
        pending.sentAt = .now
        try? savePairing(pending)
        pairingStatus = "Заявка отправлена. Ожидаем ответ оператора"
    }

    func shouldPollPairing(peer: String) -> Bool {
        guard pendingPair?.direct != true, peer == operatorID, let pending = pendingPair, pending.sentAt != nil,
              pending.request.expires > IOSRelayTransport.now, !busy, Date.now >= pairingNextPoll else { return false }
        pairingNextPoll = .now.addingTimeInterval(10)
        return true
    }

    func acceptPairingReply(_ value: String, from peer: String, allowUnsignedDecline: Bool = true) async {
        guard peer == operatorID, pendingPair?.direct != true else { return }
        await acceptSignedPairingReply(value, allowUnsignedDecline: allowUnsignedDecline)
    }

    private func acceptSignedPairingReply(_ value: String, allowUnsignedDecline: Bool) async {
        guard let pending = pendingPair, let standard, let firebase,
              !busy, !paired, pending.request.expires > IOSRelayTransport.now,
              value.utf8.count <= 8192, let map = try? JSONSerialization.jsonObject(with: Data(value.utf8)) as? [String: Any] else { return }
        do {
            if allowUnsignedDecline, map["declined"] as? String == pending.request.nonce {
                try savePairing(nil); pairingStatus = "Оператор отклонил заявку"; return
            }
            guard let signed = map["data"] as? String, signed.utf8.count <= 8192,
                  let bytes = Data(base64URL: signed), bytes.base64URL == signed,
                  let proof = map["signature"] as? String, let signature = Data(base64URL: proof), signature.base64URL == proof,
                  let key = Data(base64URL: standard.relay.relaySigningKey),
                  try Curve25519.Signing.PublicKey(rawRepresentation: key).isValidSignature(signature,
                      for: Data(("submarine-push/record/v2\n" + signed).utf8)),
                  let response = try JSONSerialization.jsonObject(with: bytes) as? [String: Any],
                  response["request"] as? String == pending.request.nonce else { return }
            if let error = response["error"] as? String, !error.isEmpty {
                try savePairing(nil)
                pairingStatus = error == "declined" && pending.direct != true ? "Оператор отклонил заявку" : "Relay отклонил заявку"
                return
            }
            guard let encoded = response["box"] as? String, let box = Data(base64URL: encoded), box.base64URL == encoded,
                  box.count > 60 else { return }
            let privateKey = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: pending.replySecret)
            let publicKey = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: box.prefix(32))
            let associated = try pending.request.context("submarine-push/pair/response/v1")
            let shared = try privateKey.sharedSecretFromKeyAgreement(with: publicKey)
            let keyData = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: Data(repeating: 0, count: 32),
                                                         sharedInfo: associated, outputByteCount: 32)
            let raw = try AES.GCM.open(.init(combined: box.dropFirst(32)), using: keyData, authenticating: associated)
            let ticketText = "submarine-push-v2:" + String(decoding: raw, as: UTF8.self)
            let ticket = try IOSRelayTicket(ticketText, firebase: firebase)
            let profile = Invitation.digest(try ProfileKey.load().publicKey.derRepresentation)
            guard ticket.descriptor == standard.relay, ticket.until <= pending.request.expires,
                  profile == pending.request.profile, pendingPair?.request.nonce == pending.request.nonce else { return }
            pairingStatus = "Разрешение получено. Подключаем Relay"
            guard await pair(ticketText) else { pairingStatus = status; return }
            if pendingPair?.request.nonce == pending.request.nonce {
                try savePairing(nil)
                pairingStatus = "Relay разрешил подключение"
            }
        } catch { pairingStatus = error.localizedDescription }
    }

    static func readFile(_ url: URL) throws -> String {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        guard let bytes = try file.read(upToCount: 8193), bytes.count <= 8192,
              let value = String(data: bytes, encoding: .utf8) else { throw RelayIOSError.ticket }
        let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { throw RelayIOSError.ticket }
        return text
    }

    func importRelay(_ value: String) async -> String {
        guard !busy else { return "Подключение Relay уже выполняется." }
        let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("submarine-push-v2:") {
            if await pair(text) {
                if !PushNotifications.enabled { return "Relay подключён. Включите фоновую доставку в уведомлениях." }
                if !webCompanion && !PushNotifications.nativeAPNSEnabled {
                    return "Relay подключён. Для уведомлений подключите Submarine Push."
                }
                return "Relay подключён. Проверяем регистрацию устройства."
            }
            return status
        }
        if text.hasPrefix("{") {
            await acceptStandaloneEnrollment(text)
            return pairingStatus
        }
        return "Выберите текстовый билет Relay или подписанный ответ на заявку."
    }

    @discardableResult
    func pair(_ raw: String) async -> Bool {
        guard !busy else { return false }
        busy = true
        defer { busy = false }
        status = "Проверяем билет Relay…"
        do {
            guard let firebase else { throw RelayIOSError.configuration }
            let ticket = try IOSRelayTicket(raw, firebase: firebase)
            let identity = try ProfileKey.load().publicKey.derRepresentation
            let credential = try await IOSRelayTransport.exchange(ticket, firebase: firebase)
            let record = IOSRelayLease(descriptor: ticket.descriptor, device: ticket.device, epoch: ticket.epoch,
                                       profile: Invitation.digest(identity), credential: credential.refresh, until: ticket.until)
            registration?.cancel()
            try save(record)
            nextRegistrationAttempt = .distantPast
            auth = credential.token
            nextRefresh = .now.addingTimeInterval(45 * 60)
            paired = true
            receivedSignals.removeAll()
            registered = false
            status = "Relay подключён. Ожидается регистрация Firebase."
            submitIfReady(force: true)
            return true
        } catch let error as RelayIOSError {
            status = error.localizedDescription
        } catch {
            status = RelayIOSError.ticket.localizedDescription
        }
        return false
    }

    static func companionSite(_ input: String) -> URL? {
        guard let parts = URLComponents(string: input.trimmingCharacters(in: .whitespacesAndNewlines)),
              parts.scheme == "https", parts.host != nil, parts.user == nil, parts.password == nil,
              parts.fragment == nil, parts.query == nil else { return nil }
        return parts.url
    }

    func checkRelayConnection(fromCompanion: Bool = false) async {
        guard !checkingRelay, !checkingRegistration, hasActiveTicket, let record = lease,
              !UserDefaults.standard.bool(forKey: "profileSignedOut") else { return }
        checkingRelay = true
        defer {
            checkingRelay = false
            if webCompanion && !registered { submitIfReady(force: true) }
        }
        relayCheck = "Проверяем связь с Relay…"
        do {
            relayCheck = "Получаем токен Firebase…"
            let token = try await authorization(record)
            relayCheck = "Отправляем запрос в очередь Firebase…"
            let signing = try ProfileKey.load()
            let request = try await IOSRelayTransport.submit(record, token: token, kind: "register", operation: "register",
                payload: ["profile": record.profile, "spki": signing.publicKey.derRepresentation.base64URL, "probe": true], signing: signing)
            relayCheck = "Запрос передан в Firebase. Ждём ответ роутера…"
            for delay in [1, 2, 3, 5, 5, 5] {
                try await Task.sleep(for: .seconds(delay))
                guard lease?.device == record.device, lease?.epoch == record.epoch else { return }
                if let result = try await IOSRelayTransport.confirmation(record, token: token, requestID: request, probe: true) {
                    if fromCompanion && result == 0 {
                        relayCheck = "Спутник → Submarine → Relay → Submarine. Ответ проверен. WebKit не выдал адрес доставки."
                    } else {
                        relayCheck = result == 0 ? "Relay ответил. Подписка Web Push ещё не зарегистрирована."
                                                : "Relay ответил. Подписка Web Push зарегистрирована."
                    }
                    return
                }
            }
            relayCheck = "Firebase принял запрос, но Relay не вернул подтверждение."
        } catch {
            relayCheck += " " + error.localizedDescription
        }
    }

    func createCompanionCode(site: URL) async throws -> (code: String, expires: Date) {
        guard !UserDefaults.standard.bool(forKey: "profileSignedOut"),
              let safeURL = Self.companionSite(site.absoluteString) else { throw RelayIOSError.identity }
        let pending = try await Task.detached(priority: .userInitiated) {
            try Self.prepareCompanion(site: safeURL)
        }.value
        try Task.checkCancellation()
        guard !UserDefaults.standard.bool(forKey: "profileSignedOut") else { throw RelayIOSError.identity }
        let code = try encodeCompanionCode(pending)
        try ProfileKey.replace(JSONEncoder().encode(pending), account: Self.webPendingKey)
        webPending = pending
        webSetupStatus = "Код готов. Вставьте его в приложение Submarine Push на экране «Домой»."
        if hasActiveTicket && !webCompanion { Task { await checkRelayConnection() } }
        return (code, Date(timeIntervalSince1970: Double(pending.expires) / 1000))
    }

    private nonisolated static func prepareCompanion(site: URL) throws -> WebCompanionPending {
        let profile = Invitation.digest(try ProfileKey.load().publicKey.derRepresentation)
        let privateKey = P256.Signing.PrivateKey()
        let secret = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let nonce = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        return WebCompanionPending(profile: profile, nonce: nonce, secret: secret,
                                          vapidPrivate: privateKey.rawRepresentation, subject: site.absoluteString,
                                          expires: IOSRelayTransport.now + 20 * 60_000)
    }

    private func encodeCompanionCode(_ pending: WebCompanionPending) throws -> String {
        let key = try P256.Signing.PrivateKey(rawRepresentation: pending.vapidPrivate)
        let code = try JSONSerialization.data(withJSONObject: ["version": 1, "nonce": pending.nonce,
            "secret": pending.secret.base64URL, "publicKey": key.publicKey.x963Representation.base64URL,
            "expires": pending.expires], options: [.sortedKeys])
        return code.base64URL
    }

    func pendingCompanionCode(site: URL) -> (code: String, expires: Date)? {
        guard let pending = webPending, pending.subject == site.absoluteString,
              pending.expires > IOSRelayTransport.now,
              let key = try? ProfileKey.load(), pending.profile == Invitation.digest(key.publicKey.derRepresentation),
              let code = try? encodeCompanionCode(pending) else { return nil }
        return (code, Date(timeIntervalSince1970: Double(pending.expires) / 1000))
    }

    func acceptCompanion(_ url: URL) {
        var failure = "Код подключения истёк. Получите новый код в Submarine."
        do {
            guard !UserDefaults.standard.bool(forKey: "profileSignedOut"),
                  let current = webPending, current.expires > IOSRelayTransport.now else { throw RelayIOSError.ticket }
            failure = "Код создан для другого профиля Submarine."
            guard Invitation.digest(try ProfileKey.load().publicKey.derRepresentation) == current.profile else { throw RelayIOSError.identity }
            failure = "Спутник прислал неполный ответ. Повторите передачу в Submarine."
            guard let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
                  query.count == 2, let nonce = query.first(where: { $0.name == "nonce" })?.value,
                  let box = query.first(where: { $0.name == "box" })?.value, box.count <= 8192,
                  let bytes = Data(base64URL: box), bytes.count >= 28 else { throw RelayIOSError.ticket }
            failure = "Спутник использовал другой код. Скопируйте текущий код и настройте уведомления заново."
            guard nonce == current.nonce else { throw RelayIOSError.ticket }
            failure = "Не удалось расшифровать ответ спутника. Повторите подключение с новым кодом."
            let clear = try AES.GCM.open(.init(combined: bytes), using: SymmetricKey(data: current.secret),
                                         authenticating: Data(current.nonce.utf8))
            if let report = try? JSONDecoder().decode([String: String].self, from: clear),
               report == ["problem": "empty-endpoint"] {
                webSetupStatus = "Спутник передал результат проверки. WebKit не вернул адрес доставки."
                Task { await checkRelayConnection(fromCompanion: true) }
                return
            }
            failure = "Спутник передал неполные данные подписки."
            let subscription = try JSONDecoder().decode(WebCompanionSubscription.self, from: clear)
            failure = "WebKit не выдал адрес Apple Web Push. Проверьте подписку на физическом iPhone."
            guard let host = URLComponents(string: subscription.endpoint)?.host,
                  host.hasSuffix(".push.apple.com") else { throw RelayIOSError.configuration }
            failure = "WebKit вернул некорректные параметры подписки. Настройте уведомления заново."
            try subscription.validate()
            failure = "Не удалось сохранить подписку в связке ключей Submarine."
            let token = try JSONSerialization.data(withJSONObject: ["endpoint": subscription.endpoint,
                "p256dh": subscription.p256dh, "auth": subscription.auth, "vapid": current.vapidPrivate.base64URL,
                "subject": current.subject], options: [.sortedKeys]).base64URL
            let record = WebCompanionRegistration(profile: current.profile, token: token)
            try ProfileKey.replace(JSONEncoder().encode(record), account: Self.webKey)
            try? ProfileKey.remove(Self.webPendingKey)
            webPending = nil
            webRegistration = record
            webCompanion = true
            apnsToken = nil
            installationID = nil
            firebaseTimeout?.cancel()
            if configured { Messaging.messaging().isAutoInitEnabled = false }
            registered = false
            nextRegistrationAttempt = .distantPast
            registration?.cancel()
            webSetupStatus = paired ? "Подписка получена. Регистрируем спутник в Relay." : "Подписка получена. Подключите Firebase и Relay."
            PushNotifications.shared.setEnabled(true)
        } catch {
            webSetupStatus = failure
        }
    }

    private var registrationTarget: (token: String, platform: String)? {
        if let webRegistration { return (webRegistration.token, "web") }
        guard apnsToken != nil, let installationID else { return nil }
        return (installationID, "ios")
    }

    private func allowList(_ contacts: [String]) -> [String] {
        Array(Set(contacts.filter { RelayFirebase.matches($0, "[a-f0-9]{64}") && $0 != lease?.profile }).sorted().prefix(100))
    }

    func retryRegistration(apns token: Data) {
        if apnsToken == token, installationID != nil { submitIfReady(force: true) }
        else { setAPNS(token) }
    }

    func setAPNS(_ token: Data) {
        guard !webCompanion else { return }
        if apnsToken != token {
            installationID = nil
            registered = false
            nextRegistrationAttempt = .distantPast
        }
        apnsToken = token
        guard configured, PushNotifications.enabled else { return }
        let messaging = Messaging.messaging()
        messaging.setAPNSToken(token, type: .unknown)
        messaging.isAutoInitEnabled = true
        if installationID == nil {
            status = "Регистрируем iPhone в Firebase"
            firebaseTimeout?.cancel()
            firebaseTimeout = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(25)) } catch { return }
                self?.firebaseDidNotRespond(to: token)
            }
        }
        // The FCM HTTP v1 token field also accepts installation IDs during the transition.
        messaging.register { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                self?.firebaseDidNotRespond(to: token)
            }
        }
    }

    private func firebaseDidNotRespond(to token: Data) {
        guard PushNotifications.enabled, apnsToken == token, installationID == nil else { return }
        firebaseTimeout?.cancel()
        firebaseTimeout = nil
        status = "Firebase не подтвердил регистрацию. Проверьте подключение и повторите."
    }

    nonisolated func messaging(_ messaging: Messaging, didReceiveRegistration installationID: String?) {
        guard let installationID else { return }
        Task { @MainActor in
            guard !webCompanion, PushNotifications.enabled, apnsToken != nil,
                  RelayFirebase.matches(installationID, "[a-zA-Z0-9_-]{20,128}") else { return }
            firebaseTimeout?.cancel()
            firebaseTimeout = nil
            self.installationID = installationID
            if !paired { status = "Firebase зарегистрирован. Подключите Relay." }
            submitIfReady()
        }
    }

    func submitIfReady(force: Bool = false) {
        expireTicketIfNeeded()
        dispatchWakeIfNeeded()
        guard !configurationRestartRequired, PushNotifications.enabled, !UserDefaults.standard.bool(forKey: "profileSignedOut"),
              paired, let target = registrationTarget, registration == nil, webPause == nil, !checkingRelay,
              target.platform != "web" || webGrants != nil,
              force || Date.now >= nextRegistrationAttempt else { return }
        checkingRegistration = true
        registration = Task {
            defer {
                checkingRegistration = false
                registration = nil
                if self.registrationTarget?.token != target.token { submitIfReady(force: true) }
            }
            do {
                guard let record = lease, record.until > IOSRelayTransport.now else { throw RelayIOSError.ticket }
                let signing = try ProfileKey.load()
                guard target.platform != "web" || webRegistration?.profile == record.profile else { throw RelayIOSError.identity }
                let contacts = allowList(grants())
                let wakeContacts = target.platform == "web" ? allowList(webGrants?("wake") ?? []) : contacts
                let callContacts = target.platform == "web" ? allowList(webGrants?("call") ?? []) : contacts
                let digest = Invitation.digest(try JSONSerialization.data(withJSONObject: [target.platform, target.token, wakeContacts, callContacts]))
                let unchanged = !force && record.registrationDigest == digest
                    && record.until - IOSRelayTransport.now > 6 * 24 * 60 * 60 * 1000
                if unchanged && registered { return }
                status = target.platform == "web" ? "Регистрируем Submarine Push в Relay" : "Передаём идентификатор Firebase в Relay"
                if target.platform == "web" { webSetupStatus = status }
                let token = try await authorization(record)
                try Task.checkCancellation()
                guard PushNotifications.enabled, lease?.device == record.device, lease?.epoch == record.epoch,
                      self.registrationTarget?.token == target.token else { return }
                if unchanged, target.platform == "web",
                   let until = try await IOSRelayTransport.confirmation(record, token: token, requestID: nil) {
                    try Task.checkCancellation()
                    guard PushNotifications.enabled, lease?.device == record.device, lease?.epoch == record.epoch,
                          self.registrationTarget?.token == target.token else { return }
                    if var updated = lease, updated.until != until {
                        updated.until = until
                        try save(updated)
                    }
                    finishRegistration(web: true)
                    return
                }
                let request = try await IOSRelayTransport.submit(record, token: token, kind: "register", operation: "register",
                                                                  payload: ["profile": record.profile, "spki": signing.publicKey.derRepresentation.base64URL,
                                                                            "token": target.token, "platform": target.platform,
                                                                            "allow": ["wake": wakeContacts, "call": callContacts]],
                                                                  signing: signing)
                if target.platform == "web" {
                    webSetupStatus = "Подписка отправлена. Ждём подписанный ответ Relay…"
                }
                for wait in [1, 2, 4, 5, 5, 5] {
                    try await Task.sleep(for: .seconds(wait))
                    guard PushNotifications.enabled, lease?.device == record.device, lease?.epoch == record.epoch,
                          self.registrationTarget?.token == target.token else { return }
                    if let until = try await IOSRelayTransport.confirmation(record, token: token, requestID: request),
                       var current = lease, current.device == record.device, current.epoch == record.epoch {
                        try Task.checkCancellation()
                        guard PushNotifications.enabled, self.registrationTarget?.token == target.token else { return }
                        current.until = until
                        current.registrationDigest = digest
                        try save(current)
                        finishRegistration(web: target.platform == "web")
                        return
                    }
                }
                throw RelayIOSError.confirmation
            } catch is CancellationError {
            } catch {
                guard !Task.isCancelled else { return }
                registered = false
                registrationFailures = min(registrationFailures + 1, 6)
                nextRegistrationAttempt = .now.addingTimeInterval(30 * pow(2, Double(registrationFailures - 1)))
                status = (error as? RelayIOSError ?? .network).localizedDescription
                if target.platform == "web" {
                    if case .confirmation? = error as? RelayIOSError {
                        webSetupStatus = "Firebase принял регистрацию, но Relay не подтвердил её вовремя."
                    } else { webSetupStatus = status }
                }
            }
        }
    }

    private func finishRegistration(web: Bool) {
        registered = true
        registrationFailures = 0
        nextRegistrationAttempt = .distantPast
        status = web ? "Relay подтвердил Web Push" : "Relay подтвердил токен iOS"
        if web {
            webSetupStatus = "Submarine Push подключён и готов к уведомлениям"
            sentBadgeRevision = -1
        }
        dispatchWakeIfNeeded()
    }

    func acceptSignal(_ payload: [AnyHashable: Any]) -> IOSRelaySignal.Kind? {
        let now = IOSRelayTransport.now
        guard let lease, lease.until > now,
              let signal = IOSRelaySignal(payload, relayID: lease.descriptor.relayId, device: lease.device, now: now)
        else { return nil }
        receivedSignals = receivedSignals.filter { $0.value > now }
        guard receivedSignals[signal.id] == nil else { return nil }
        receivedSignals[signal.id] = signal.expires
        return signal.kind
    }

    private var sendBadgeNotifications: Bool {
        UserDefaults.standard.bool(forKey: "webBadgeNotifications")
    }

    func updateWebBadge(_ count: Int, force: Bool = false) {
        let count = min(max(count, 0), 9999)
        if desiredBadge != count || force {
            desiredBadge = count
            badgeRevision += 1
        }
        dispatchWakeIfNeeded()
    }

    func resendWebBadge() {
        guard webConnected, let desiredBadge else { return }
        badgeSendFailed = false
        sentBadge = nil
        updateWebBadge(desiredBadge, force: true)
    }

    func flushWebBadge() async {
        guard webCompanion else { return }
        dispatchWakeIfNeeded()
        await wakeDispatch?.value
    }

    private func dispatchWakeIfNeeded() {
        let pendingBadge = sendBadgeNotifications && webConnected && desiredBadge != nil &&
            (sentBadge != desiredBadge || sentBadgeRevision != badgeRevision)
        guard registered, PushNotifications.enabled, wakeDispatch == nil,
              !pendingWakePeers.isEmpty || pendingBadge, let record = lease else { return }
        wakeDispatch = Task {
            var submitted = false
            defer {
                wakeDispatch = nil
                if submitted && !Task.isCancelled { dispatchWakeIfNeeded() }
            }
            do {
                try await Task.sleep(for: .milliseconds(500))
                guard registered, PushNotifications.enabled, lease?.device == record.device else { return }
                let targets = Array(pendingWakePeers.sorted().prefix(32))
                let badge = sendBadgeNotifications && webConnected ? desiredBadge : nil
                let revision = badgeRevision
                let includeBadge = badge != nil && (sentBadge != badge || sentBadgeRevision != revision)
                var payload: [String: Any] = ["profile": record.profile, "targets": targets]
                if includeBadge, let badge { payload["badge"] = badge }
                guard !targets.isEmpty || includeBadge else { return }
                let token = try await authorization(record)
                try Task.checkCancellation()
                guard lease?.device == record.device, registered, PushNotifications.enabled else { return }
                _ = try await IOSRelayTransport.submit(record, token: token, kind: "wake", operation: "wake",
                                                        payload: payload, signing: ProfileKey.load())
                submitted = true
                pendingWakePeers.subtract(targets)
                if includeBadge {
                    badgeSendFailed = false
                    sentBadge = badge
                    sentBadgeRevision = revision
                }
                // The RTDB wake mailbox also carries outgoing peer signals. Allow the relay to consume this batch.
                try await Task.sleep(for: .seconds(1))
            } catch {
                if !Task.isCancelled && sendBadgeNotifications && webConnected && desiredBadge != nil {
                    badgeSendFailed = true
                }
            }
        }
    }

    func wake(_ peer: String, forCall: Bool = false) {
        let kind = forCall ? "call" : "wake"
        let route = kind + "/" + peer
        guard hasActiveTicket, registered, PushNotifications.enabled, let record = lease, peer != record.profile,
              RelayFirebase.matches(peer, "[a-f0-9]{64}"), (nextWake[route] ?? .distantPast) <= .now
        else { return }
        nextWake[route] = .now.addingTimeInterval(12)
        if !forCall && webCompanion {
            pendingWakePeers.insert(peer)
            dispatchWakeIfNeeded()
            return
        }
        Task {
            guard hasActiveTicket, registered, lease?.device == record.device,
                  let token = try? await authorization(record), let key = try? ProfileKey.load() else { return }
            _ = try? await IOSRelayTransport.submit(record, token: token, kind: kind, operation: kind,
                                                    payload: ["profile": record.profile, "targets": [peer]], signing: key)
        }
    }

    func stop() {
        directTask?.cancel()
        wakeDispatch?.cancel()
        pendingWakePeers.removeAll()
        badgeSendFailed = false
        sentBadge = nil
        sentBadgeRevision = -1
        let oldRegistration = registration
        if let web = webRegistration, let record = lease, webPause == nil {
            // Pausing delivery changes the server allowlist. Do not reuse the previous receipt.
            var paused = record
            paused.registrationDigest = nil
            try? save(paused)
            webPause = Task {
                defer { webPause = nil; submitIfReady(force: true) }
                _ = await oldRegistration?.value
                guard !PushNotifications.enabled || UserDefaults.standard.bool(forKey: "profileSignedOut"),
                      let token = try? await authorization(record), let signing = try? ProfileKey.load() else { return }
                do {
                    let request = try await IOSRelayTransport.submit(record, token: token, kind: "register", operation: "register",
                        payload: ["profile": record.profile, "spki": signing.publicKey.derRepresentation.base64URL,
                                  "token": web.token, "platform": "web", "allow": ["wake": [], "call": []]], signing: signing)
                    for wait in [1, 2, 4] {
                        try await Task.sleep(for: .seconds(wait))
                        if try await IOSRelayTransport.confirmation(record, token: token, requestID: request) != nil {
                            webSetupStatus = "Удалённые уведомления выключены"
                            return
                        }
                    }
                    webSetupStatus = "Relay пока не подтвердил отключение уведомлений"
                } catch { webSetupStatus = "Не удалось подтвердить отключение. Отключите уведомления также в Submarine Push." }
            }
        }
        firebaseTimeout?.cancel()
        firebaseTimeout = nil
        registration?.cancel()
        apnsToken = nil
        installationID = nil
        receivedSignals.removeAll()
        registered = false
        registrationFailures = 0
        nextRegistrationAttempt = .distantPast
        if configured {
            Messaging.messaging().isAutoInitEnabled = false
            status = paired ? "Relay подключён. Пуши выключены." : "Firebase настроен. Подключите Relay."
        }
    }

    private func authorization(_ record: IOSRelayLease) async throws -> String {
        guard record.until > IOSRelayTransport.now else { throw RelayIOSError.expired }
        if let auth, nextRefresh > .now { return auth }
        guard let firebase else { throw RelayIOSError.configuration }
        let result = try await IOSRelayTransport.refresh(record, firebase: firebase)
        try Task.checkCancellation()
        guard var current = lease, current.device == record.device, current.epoch == record.epoch else { throw RelayIOSError.identity }
        current.credential = result.refresh
        try save(current)
        auth = result.token
        nextRefresh = .now.addingTimeInterval(45 * 60)
        return result.token
    }

    private func save(_ record: IOSRelayLease) throws {
        try ProfileKey.replace(JSONEncoder().encode(record), account: Self.leaseKey)
        lease = record
    }
}
