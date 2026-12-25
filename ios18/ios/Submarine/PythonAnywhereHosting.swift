import Foundation
import Security
import SwiftUI
import UIKit
import UserNotifications
import WebKit

struct GroupJoinHostingRecord: Codable {
    let origin: String
    let provision: String
    var user: String?
    var europe = false
    var token: String?
    var expiry: Date?
    var lastExpiryCheck: Date?
    var automaticRenewalDays: Int?
    var nextRenewal: Date?
    var lastRenewalAttempt: Date?
    var renewalIssue: String?
    var webSessionConfirmedAt: Date?
    var useForContacts: Bool?
    var useForGroups: Bool?

    var remainingDays: Int? {
        guard let expiry else { return nil }
        let calendar = Calendar.current
        return calendar.dateComponents([.day], from: calendar.startOfDay(for: .now),
                                       to: calendar.startOfDay(for: expiry)).day
    }

    var accountURL: URL? { user.map { _ in URL(string: "https://\(portal)/account/")! } }
    var webURL: URL? {
        guard URLComponents(string: origin)?.host?.hasSuffix(".pythonanywhere.com") == true else { return nil }
        return URL(string: "https://\(portal)/web_app_setup/")
    }
    private var portal: String {
        europe || origin.hasSuffix(".eu.pythonanywhere.com") ? "eu.pythonanywhere.com" : "www.pythonanywhere.com"
    }

    var renewalDue: Date? {
        guard let days = automaticRenewalDays, days > 0 else { return nil }
        let scheduled = nextRenewal ?? .now
        return expiry.map { min(scheduled, $0.addingTimeInterval(-86400)) } ?? scheduled
    }

    static func load(group: String) -> Self? {
        (try? ProfileKey.read("group-hosting:" + group)).flatMap { try? JSONDecoder().decode(Self.self, from: $0) }
    }

    static func remove(group: String) throws {
        try ProfileKey.remove("group-hosting:" + group)
        try? ProfileKey.remove("pythonanywhere-web-session:" + group)
    }

    func save(group: String) throws {
        try ProfileKey.replace(JSONEncoder().encode(self), account: "group-hosting:" + group,
                               accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
    }

    func refreshedExpiry(force: Bool = false, interval: TimeInterval = 24 * 3600) async throws -> Self {
        guard let user, let token, webURL != nil else { return self }
        if !force, let lastExpiryCheck, Date.now.timeIntervalSince(lastExpiryCheck) < interval { return self }
        var result = self
        result.expiry = try await PythonAnywhereHosting(user: user, token: token, europe: europe).renewal()
        result.lastExpiryCheck = .now
        return result
    }
}

struct PythonAnywhereHosting {
    struct Failure: LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }

    private struct Site: Decodable { let expiry: String? }
    private struct Health: Decodable { let service: String; let version: Int }
    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    let user: String
    let token: String
    let europe: Bool
    var domain: String { "\(user)\(europe ? ".eu" : "").pythonanywhere.com" }
    private var root: String { "/home/\(user)/submarine-invites" }
    private var site: String { "webapps/\(domain)/" }
    private var origin: String { "https://\(domain)" }

    init(user: String, token: String, europe: Bool) throws {
        let account = user.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let secret = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard account.range(of: "^[a-z0-9]{1,32}$", options: .regularExpression) != nil else {
            throw Failure(message: "Введите имя аккаунта PythonAnywhere.")
        }
        guard secret.range(of: "^[a-fA-F0-9]{40}$", options: .regularExpression) != nil else {
            throw Failure(message: "Вставьте API-токен из настроек аккаунта PythonAnywhere.")
        }
        self.user = account
        self.token = secret
        self.europe = europe
    }

    func install(update: Bool = false) async throws -> GroupJoinHostingRecord {
        let wsgi = "/var/www/\(domain.replacingOccurrences(of: ".", with: "_"))_wsgi.py"
        let marker = "\(root)/.setup-wsgi"
        let config = "\(root)/settings.json"
        let loader = try resource("group_join_pythonanywhere", type: "py")
        let details = try await request(site)
        let current = if details != nil { try await request("files/path" + wsgi) } else { nil as Data? }
        let installed = current == loader
        if details != nil && !installed {
            let saved = try await request("files/path" + marker)
            guard let current, saved == Data(Invitation.digest(current).utf8) else {
                throw Failure(message: "По этому адресу уже есть сайт. Для сервера приглашений нужен отдельный сайт.")
            }
        }

        let settings = try await request("files/path" + config)
        let key: String
        if let settings {
            guard let saved = try JSONSerialization.jsonObject(with: settings) as? [String: String],
                  saved["SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN"] == origin,
                  let value = saved["SUBMARINE_GROUP_JOIN_PROVISION_KEY"],
                  (32...256).contains(value.utf8.count), value.utf8.allSatisfy({ (33...126).contains($0) }) else {
                throw Failure(message: "Сохранённые настройки относятся к другому серверу приглашений.")
            }
            key = value
        } else {
            guard !installed else { throw Failure(message: "Не найден файл настроек установленного сервера.") }
            var random = Data(count: 32)
            let status = random.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 32, $0.baseAddress!) }
            guard status == errSecSuccess else { throw Failure(message: "Не удалось создать ключ приглашений.") }
            key = random.base64URL
        }

        if !installed || update {
            let package = try resource("submarine-invites", type: "pyz")
            try await upload("\(root)/submarine-invites.pyz", file: package)
            if settings == nil {
                let body = try JSONEncoder().encode([
                    "SUBMARINE_GROUP_JOIN_DB": "\(root)/queue.sqlite",
                    "SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN": origin,
                    "SUBMARINE_GROUP_JOIN_PROVISION_KEY": key
                ])
                try await upload(config, file: body)
            }
            if details == nil {
                try await post("webapps/", form: "domain_name=\(domain)&python_version=python313")
                guard let original = try await request("files/path" + wsgi) else {
                    throw Failure(message: "Не удалось получить конфигурацию созданного сайта.")
                }
                try await upload(marker, file: Data(Invitation.digest(original).utf8))
            }
            if !installed { try await upload(wsgi, file: loader) }
            try await post(site + "reload/", form: "")
        }
        let date = try? await renewal()
        return .init(origin: origin, provision: key, user: user, europe: europe, token: token, expiry: date, lastExpiryCheck: date == nil ? nil : .now)
    }

    func renewal() async throws -> Date? {
        guard let data = try await request(site) else { throw Failure(message: "Сайт не найден в панели Web.") }
        guard let raw = try JSONDecoder().decode(Site.self, from: data).expiry else { return nil }
        let parser = DateFormatter()
        parser.locale = Locale(identifier: "en_US_POSIX")
        parser.dateFormat = "yyyy-MM-dd"
        return parser.date(from: raw)
    }

    static func check(_ input: String, contact: Bool = false) async throws {
        let origin = try GroupJoinAddress.server(input)
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        let session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var request = URLRequest(url: URL(string: origin + (contact ? "/contact-health" : "/health"))!, timeoutInterval: 8)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, response) = try await bounded(request, using: session)
        if let http = response as? HTTPURLResponse, http.statusCode == 200,
           let health = try? JSONDecoder().decode(Health.self, from: data),
           health.version == 1, health.service == "submarine-group-join" { return }
        if origin.contains(".pythonanywhere.com"),
           String(decoding: data, as: UTF8.self).localizedCaseInsensitiveContains("another great website hosted by") {
            throw Failure(message: "PythonAnywhere показывает страницу-заглушку. Проверьте срок службы сайта в панели Web.")
        }
        throw Failure(message: "Сервер приглашений не отвечает как Submarine. Проверьте адрес и состояние сайта.")
    }

    private func resource(_ name: String, type: String) throws -> Data {
        guard let url = Bundle.main.url(forResource: name, withExtension: type, subdirectory: "GroupJoinResources")
            ?? Bundle.main.url(forResource: name, withExtension: type) else {
            throw Failure(message: "Пакет установки отсутствует в сборке Submarine.")
        }
        return try Data(contentsOf: url)
    }

    private func post(_ path: String, form: String) async throws {
        _ = try await request(path, body: Data(form.utf8), type: "application/x-www-form-urlencoded")
    }

    private func upload(_ path: String, file: Data) async throws {
        let boundary = UUID().uuidString
        var body = Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"content\"; filename=\"submarine\"\r\nContent-Type: application/octet-stream\r\n\r\n".utf8)
        body += file
        body += Data("\r\n--\(boundary)--\r\n".utf8)
        _ = try await request("files/path" + path, body: body, type: "multipart/form-data; boundary=\(boundary)")
    }

    private func request(_ path: String, body: Data? = nil, type: String? = nil) async throws -> Data? {
        let portal = europe ? "eu" : "www"
        let url = URL(string: "https://\(portal).pythonanywhere.com/api/v0/user/\(user)/\(path)")!
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        request.setValue("Token " + token, forHTTPHeaderField: "Authorization")
        if let body {
            request.httpMethod = "POST"
            request.httpBody = body
            request.setValue(type, forHTTPHeaderField: "Content-Type")
        }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        let session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (data, response) = try await Self.bounded(request, using: session)
        guard let http = response as? HTTPURLResponse else { throw Failure(message: "Нет ответа PythonAnywhere.") }
        switch http.statusCode {
        case 200...299: return data
        case 404 where body == nil: return nil
        case 401, 403: throw Failure(message: "Проверьте API-токен, имя аккаунта и регион PythonAnywhere.")
        case 429: throw Failure(message: "PythonAnywhere ограничил частоту запросов. Повторите позже.")
        default: throw Failure(message: "PythonAnywhere отклонил действие (HTTP \(http.statusCode)). Проверьте панель Web.")
        }
    }

    private static func bounded(_ request: URLRequest, using session: URLSession) async throws -> (Data, URLResponse) {
        let (bytes, response) = try await session.bytes(for: request)
        let limit = 64 * 1024
        guard response.expectedContentLength <= limit else { throw Failure(message: "Слишком большой ответ сервера.") }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw Failure(message: "Слишком большой ответ сервера.") }
            data.append(byte)
        }
        return (data, response)
    }

    var webPage: URL {
        URL(string: "https://\(europe ? "eu" : "www").pythonanywhere.com/user/\(user)/webapps/")!
    }

    private struct WebCookie: Codable {
        let name: String
        let value: String
        let domain: String
        let path: String
        let expiry: Date?
        let secure: Bool
        let httpOnly: Bool

        init(_ cookie: HTTPCookie) {
            name = cookie.name
            value = cookie.value
            domain = cookie.domain
            path = cookie.path
            expiry = cookie.expiresDate
            secure = cookie.isSecure
            httpOnly = cookie.isHTTPOnly
        }

        var cookie: HTTPCookie? {
            guard expiry.map({ $0 > .now }) ?? true else { return nil }
            var properties: [HTTPCookiePropertyKey: Any] = [.name: name, .value: value, .domain: domain, .path: path]
            if let expiry { properties[.expires] = expiry }
            if secure { properties[.secure] = "TRUE" }
            if httpOnly { properties[HTTPCookiePropertyKey("HttpOnly")] = "TRUE" }
            return HTTPCookie(properties: properties)
        }
    }

    @MainActor func renewUsingWebSession(group: String, submit: Bool, refreshSession: Bool = false,
                                       canSubmit: () -> Bool = { true }) async throws {
        let host = webPage.host()!
        let account = "pythonanywhere-web-session:" + group
        let available: [HTTPCookie]
        if refreshSession {
            available = await WKWebsiteDataStore.default().httpCookieStore.allCookies()
        } else {
            available = (try? ProfileKey.read(account)).flatMap {
                try? JSONDecoder().decode([WebCookie].self, from: $0)
            }?.compactMap(\.cookie) ?? []
        }
        var cookies = available.filter { cookie in
            let domain = cookie.domain.trimmingCharacters(in: CharacterSet(charactersIn: "."))
            return (host == domain || host.hasSuffix("." + domain)) &&
                (cookie.expiresDate.map { $0 > .now } ?? true)
        }
        guard !cookies.isEmpty else { throw Self.webLoginRequired }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 12
        configuration.timeoutIntervalForResource = 18
        configuration.httpShouldSetCookies = false
        let session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        func applyCookies(to request: inout URLRequest) {
            guard let url = request.url else { return }
            let path = url.path.isEmpty ? "/" : url.path
            let selected = cookies.filter { cookie in
                let cookiePath = cookie.path.isEmpty ? "/" : cookie.path
                return path == cookiePath || path.hasPrefix(cookiePath.hasSuffix("/") ? cookiePath : cookiePath + "/")
            }
            for (field, value) in HTTPCookie.requestHeaderFields(with: selected) { request.setValue(value, forHTTPHeaderField: field) }
            request.httpShouldHandleCookies = false
        }
        func absorbCookies(from response: HTTPURLResponse, url: URL) {
            let headers = response.allHeaderFields.reduce(into: [String: String]()) { result, item in
                if let name = item.key as? String, let value = item.value as? String { result[name] = value }
            }
            for cookie in HTTPCookie.cookies(withResponseHeaderFields: headers, for: url) {
                let domain = cookie.domain.trimmingCharacters(in: CharacterSet(charactersIn: "."))
                guard host == domain || host.hasSuffix("." + domain) else { continue }
                cookies.removeAll { $0.name == cookie.name && $0.domain == cookie.domain && $0.path == cookie.path }
                if cookie.expiresDate.map({ $0 > .now }) ?? true { cookies.append(cookie) }
            }
        }
        var page = webPage
        var data = Data()
        var http: HTTPURLResponse?
        for _ in 0..<4 {
            var get = URLRequest(url: page, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
            get.setValue("text/html", forHTTPHeaderField: "Accept")
            applyCookies(to: &get)
            let (body, response) = try await session.data(for: get)
            guard let result = response as? HTTPURLResponse else { throw Failure(message: "Нет ответа панели PythonAnywhere.") }
            absorbCookies(from: result, url: page)
            if [301, 302, 303, 307, 308].contains(result.statusCode) {
                guard let location = result.value(forHTTPHeaderField: "Location"),
                      let target = URL(string: location, relativeTo: page)?.absoluteURL,
                      target.scheme == "https", target.host() == host, target.port == nil,
                      target.user == nil, target.password == nil,
                      target.path.hasPrefix("/user/\(user)/webapps/") else { throw Self.webLoginRequired }
                page = target
                continue
            }
            data = body
            http = result
            break
        }
        guard let http else { throw Failure(message: "PythonAnywhere не открыл панель сервера.") }
        if [401, 403].contains(http.statusCode) { throw Self.webLoginRequired }
        guard http.statusCode == 200, data.count <= 2 * 1024 * 1024,
              let html = String(data: data, encoding: .utf8) else {
            throw Failure(message: "Не удалось получить страницу продления PythonAnywhere.")
        }
        let form = try renewalForm(in: html)
        guard submit else {
            try ProfileKey.replace(JSONEncoder().encode(cookies.map(WebCookie.init)), account: account,
                                   accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            return
        }
        guard canSubmit(), !Task.isCancelled else { throw CancellationError() }
        var request = URLRequest(url: form.url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
        request.httpMethod = "POST"
        request.httpBody = Data("csrfmiddlewaretoken=\(form.csrf)".utf8)
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.setValue(page.absoluteString, forHTTPHeaderField: "Referer")
        request.setValue("https://\(host)", forHTTPHeaderField: "Origin")
        applyCookies(to: &request)
        let (_, reply) = try await session.data(for: request)
        guard let result = reply as? HTTPURLResponse else { throw Failure(message: "Нет ответа на продление PythonAnywhere.") }
        if result.statusCode == 401 || result.statusCode == 403 ||
            result.value(forHTTPHeaderField: "Location")?.contains("/login") == true { throw Self.webLoginRequired }
        guard [200, 201, 202, 204, 302, 303].contains(result.statusCode) else {
            throw Failure(message: "PythonAnywhere не принял форму продления (HTTP \(result.statusCode)).")
        }
        absorbCookies(from: result, url: form.url)
        try ProfileKey.replace(JSONEncoder().encode(cookies.map(WebCookie.init)), account: account,
                               accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        if refreshSession {
            for cookie in cookies { await WKWebsiteDataStore.default().httpCookieStore.setCookie(cookie) }
        }
    }

    static var webLoginRequired: Failure {
        Failure(message: "Войдите снова в PythonAnywhere для автоматического продления.")
    }

    func renewalForm(in html: String) throws -> (url: URL, csrf: String) {
        func matches(_ pattern: String, in text: String) -> [String] {
            guard let regex = try? NSRegularExpression(pattern: pattern) else { return [] }
            return regex.matches(in: text, range: NSRange(text.startIndex..., in: text)).compactMap { match in
                Range(match.range, in: text).map { String(text[$0]) }
            }
        }
        func attribute(_ name: String, in tag: String) -> String? {
            let pattern = #"(?i)\b"# + name + #"\s*=\s*(?:"([^"]*)"|'([^']*)')"#
            guard let regex = try? NSRegularExpression(pattern: pattern),
                  let match = regex.firstMatch(in: tag, range: NSRange(tag.startIndex..., in: tag)) else { return nil }
            return (1...2).compactMap { Range(match.range(at: $0), in: tag).map { String(tag[$0]) } }.first
        }
        let expected = "/user/\(user)/webapps/\(domain)/extend"
        let candidates = matches(#"(?is)<form\b[^>]*>.*?</form\s*>"#, in: html).compactMap { form -> (URL, String)? in
            guard let start = form.firstIndex(of: ">"),
                  let raw = attribute("action", in: String(form[...start])),
                  attribute("method", in: String(form[...start]))?.lowercased() == "post",
                  let url = URL(string: raw, relativeTo: webPage)?.absoluteURL,
                  url.scheme == "https", url.host() == webPage.host(), url.port == nil,
                  url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
                  url.path == expected || url.path == expected + "/" else { return nil }
            let csrf = matches(#"(?is)<input\b[^>]*>"#, in: form).compactMap { input -> String? in
                guard attribute("name", in: input) == "csrfmiddlewaretoken" else { return nil }
                return attribute("value", in: input)
            }
            guard csrf.count == 1, csrf[0].range(of: "^[a-zA-Z0-9_-]{16,256}$", options: .regularExpression) != nil else { return nil }
            return (url, csrf[0])
        }
        guard candidates.count == 1, let result = candidates.first else {
            throw Failure(message: "На странице PythonAnywhere не найдена форма продления этого сервера.")
        }
        return result
    }
}

@MainActor
enum PythonAnywhereAutoRenewal {
    private static var running = Set<String>()

    static func refreshStatus(group: String) async {
        guard let record = GroupJoinHostingRecord.load(group: group), record.user != nil, record.token != nil,
              record.lastExpiryCheck.map({ Date.now.timeIntervalSince($0) >= 86400 }) ?? true,
              running.insert(record.origin).inserted else { return }
        defer { running.remove(record.origin) }
        do {
            let updated = try await record.refreshedExpiry()
            guard var current = GroupJoinHostingRecord.load(group: group), current.origin == record.origin,
                  current.token == record.token, current.lastExpiryCheck == record.lastExpiryCheck else { return }
            current.expiry = updated.expiry
            current.lastExpiryCheck = updated.lastExpiryCheck
            try current.save(group: group)
        } catch { }
    }

    @discardableResult
    static func check(group: String, validateSession: Bool = false, forceRenewal: Bool = false) async -> Bool {
        guard let record = GroupJoinHostingRecord.load(group: group),
              let user = record.user, let token = record.token else { return false }
        let days = record.automaticRenewalDays
        let isDue = forceRenewal || (record.renewalDue.map { $0 <= .now } ?? false)
        guard validateSession || isDue else { return false }
        guard validateSession || forceRenewal || (record.lastRenewalAttempt.map({ Date.now.timeIntervalSince($0) >= 86400 }) ?? true),
              running.insert(record.origin).inserted else { return false }
        defer { running.remove(record.origin) }
        var expiry = record.expiry
        var next = record.nextRenewal
        var issue: String?
        var checkedAt: Date?
        var sessionValidated = false
        func nextScheduledRenewal() -> Date? {
            days.map { .now.addingTimeInterval(Double($0) * 86400) }
        }
        func stillConfigured() -> Bool {
            guard let current = GroupJoinHostingRecord.load(group: group) else { return false }
            return current.origin == record.origin && current.token == token && current.automaticRenewalDays == days
        }
        do {
            let api = try PythonAnywhereHosting(user: user, token: token, europe: record.europe)
            let before = try await api.renewal()
            expiry = before
            checkedAt = .now
            if isDue, !forceRenewal, let old = record.expiry, let before, before > old {
                next = nextScheduledRenewal()
                if validateSession {
                    try await api.renewUsingWebSession(group: group, submit: false, refreshSession: true)
                    sessionValidated = true
                }
            } else if isDue {
                try await api.renewUsingWebSession(group: group, submit: true, refreshSession: validateSession, canSubmit: stillConfigured)
                sessionValidated = true
                var after = try await api.renewal()
                for _ in 0..<4 {
                    if let after, before.map({ after > $0 }) ?? true { break }
                    try await Task.sleep(for: .seconds(1))
                    after = try await api.renewal()
                }
                expiry = after ?? before
                checkedAt = .now
                guard let after, before.map({ after > $0 }) ?? true else {
                    let date = expiry?.formatted(date: .abbreviated, time: .omitted) ?? "неизвестна"
                    throw PythonAnywhereHosting.Failure(message: "PythonAnywhere принял запрос, но срок не изменился. Текущая дата: \(date).")
                }
                next = nextScheduledRenewal()
            } else {
                try await api.renewUsingWebSession(group: group, submit: false, refreshSession: true)
                sessionValidated = true
            }
        } catch { issue = error.localizedDescription }
        guard !Task.isCancelled, var current = GroupJoinHostingRecord.load(group: group),
              current.origin == record.origin, current.token == token, current.user == user,
              current.automaticRenewalDays == days else { return false }
        let previousIssue = current.renewalIssue
        current.lastRenewalAttempt = .now
        if let checkedAt, current.lastExpiryCheck.map({ $0 <= checkedAt }) ?? true {
            current.expiry = expiry
            current.lastExpiryCheck = checkedAt
        }
        current.nextRenewal = next
        current.renewalIssue = issue
        if sessionValidated { current.webSessionConfirmedAt = .now }
        else if validateSession || issue == PythonAnywhereHosting.webLoginRequired.message { current.webSessionConfirmedAt = nil }
        try? current.save(group: group)
        if let issue, issue != previousIssue {
            let notice = UNMutableNotificationContent()
            notice.title = "Submarine · PythonAnywhere"
            notice.body = issue
            notice.sound = .default
            try? await UNUserNotificationCenter.current().add(UNNotificationRequest(
                identifier: "pythonanywhere-renewal-" + Invitation.digest(Data(record.origin.utf8)),
                content: notice, trigger: nil))
        }
        return issue == nil
    }
}

private struct PythonAnywhereLoginPage: UIViewRepresentable {
    let url: URL
    let authenticated: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(url: url, authenticated: authenticated) }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        let view = WKWebView(frame: .zero, configuration: configuration)
        view.navigationDelegate = context.coordinator
        view.load(URLRequest(url: url))
        return view
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    @MainActor final class Coordinator: NSObject, WKNavigationDelegate {
        let url: URL
        let authenticated: () -> Void
        private var completed = false
        private var returnedToPanel = false

        init(url: URL, authenticated: @escaping () -> Void) {
            self.url = url
            self.authenticated = authenticated
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard !completed, let current = webView.url, current.scheme == "https",
                  current.host() == url.host() else { return }
            if !current.path.hasPrefix(url.path) {
                let account = url.deletingLastPathComponent().path
                if !returnedToPanel && (current.path == account || current.path.hasPrefix(account + "/")) {
                    returnedToPanel = true
                    webView.load(URLRequest(url: url))
                }
                return
            }
            Task {
                guard !completed else { return }
                let cookies = await webView.configuration.websiteDataStore.httpCookieStore.allCookies()
                guard cookies.contains(where: { cookie in
                    let domain = cookie.domain.trimmingCharacters(in: CharacterSet(charactersIn: "."))
                    let host = url.host() ?? ""
                    return (host == domain || host.hasSuffix("." + domain)) &&
                        (cookie.expiresDate.map { $0 > .now } ?? true)
                }) else { return }
                completed = true
                authenticated()
            }
        }
    }
}

struct GroupJoinHostingSettings: View {
    let group: String
    let contact: Bool
    let shared: Bool
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL
    @State private var waitingForRenewalReturn = false
    @State private var automatic: Bool
    @State private var europe: Bool
    @State private var user: String
    @State private var token: String
    @State private var address: String
    @State private var key: String
    @State private var stored: GroupJoinHostingRecord?
    @State private var status = ""
    @State private var healthy: Bool?
    @State private var busy = false
    @State private var editExpiry = false
    @State private var advancedContactServer = false
    @State private var expiry = Date()
    @State private var showRenewalLogin = false
    @State private var pendingManualRenewal = false
    @State private var renewalResult = ""

    init(group: String, initial: GroupJoinHostingRecord?, contact: Bool = false, shared: Bool = false) {
        self.group = group
        self.contact = contact
        self.shared = shared
        _automatic = State(initialValue: contact || initial?.user != nil || initial == nil)
        _europe = State(initialValue: initial?.europe ?? false)
        _user = State(initialValue: initial?.user ?? "")
        _token = State(initialValue: initial?.token ?? "")
        _address = State(initialValue: initial?.origin ?? "")
        _key = State(initialValue: initial?.provision ?? "")
        _stored = State(initialValue: initial)
    }

    private var portal: String { europe ? "eu.pythonanywhere.com" : "www.pythonanywhere.com" }

    var body: some View {
        NavigationStack {
            OceanSettingsForm(standalone: true) {
                Section {
                    Text(shared ? "Один сервер PythonAnywhere может принимать заявки в контакты и приглашения во все группы. Веб-аккаунт, срок действия и автопродление общие."
                         : contact
                         ? "Сервер приглашений передаёт зашифрованные заявки для взаимного добавления контактов. Можно использовать тот же сервер, который обслуживает группы."
                         : "Чтобы приглашать в группу людей вне списка контактов, Submarine создаёт ссылку на сервере. Там хранится очередь зашифрованных заявок, которые рассматривает владелец группы.")
                }
                Section("Подключение") {
                    if let stored, let account = stored.user, let savedToken = stored.token {
                        LabeledContent("Аккаунт PythonAnywhere", value: account)
                        LabeledContent("Регион", value: stored.europe ? "Европа" : "Международный")
                        Button("Обновить сервер", systemImage: "arrow.clockwise") {
                            installPythonAnywhere(user: account, token: savedToken, europe: stored.europe)
                        }
                        Button("Выйти из аккаунта", role: .destructive, action: signOut)
                    } else if contact {
                        pythonAnywhereFields
                        DisclosureGroup("Свой сервер (расширенные настройки)", isExpanded: $advancedContactServer) {
                            serverFields
                        }
                    } else {
                        Picker("Способ", selection: $automatic) {
                            Text("PythonAnywhere").tag(true)
                            Text("Свой сервер").tag(false)
                        }
                        if automatic { pythonAnywhereFields } else { serverFields }
                    }
                }
                if let stored {
                    if shared {
                        Section("Использование сервера") {
                            Toggle("Для личных контактов", isOn: Binding(get: { self.stored?.useForContacts != false },
                                                                       set: { setSharedUsage(contacts: true, enabled: $0) }))
                            Toggle("Для групп", isOn: Binding(get: { self.stored?.useForGroups == true },
                                                            set: { setSharedUsage(contacts: false, enabled: $0) }))
                        }
                    }
                    Section("Доступность сервиса") {
                        Text(stored.origin).font(.footnote).textSelection(.enabled)
                        if let healthy {
                            Label(healthy ? "Сервер доступен" : "Сервер недоступен",
                                  systemImage: healthy ? "checkmark.circle.fill" : "exclamationmark.circle.fill")
                                .foregroundStyle(healthy ? .green : .orange)
                        }
                        Button("Проверить сервер", systemImage: "network") { run { await check(stored) } }.disabled(busy)
                    }
                    if let web = stored.webURL { renewalSection(stored, web: web) }
                }
                if !status.isEmpty { Text(status).foregroundStyle(.secondary) }
            }
            .disabled(busy)
            .overlay {
                if busy {
                    VStack(spacing: 12) {
                        ProgressView().controlSize(.large).accessibilityHidden(true)
                        Text("Связываемся с сервером")
                            .font(.subheadline.weight(.medium))
                            .multilineTextAlignment(.center)
                    }
                    .padding(.horizontal, 24)
                    .padding(.vertical, 18)
                    .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 22))
                    .padding(16)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .transition(.opacity)
                }
            }
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: busy)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: automatic)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: stored?.user)
            .navigationTitle(shared ? "PythonAnywhere" : (contact ? "Сервер личных контактов" : "Сервер приглашений групп"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { dismiss() }.disabled(busy) } }
            .task {
                if let stored, !busy { run { await check(stored); try await refreshExpiry(stored, force: false) } }
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .active, let stored, !busy {
                    let renewed = waitingForRenewalReturn
                    waitingForRenewalReturn = false
                    run { await check(stored); try await refreshExpiry(stored, force: renewed) }
                }
            }
            .sheet(isPresented: $editExpiry) {
                NavigationStack {
                    OceanSettingsForm { DatePicker("Дата продления", selection: $expiry, displayedComponents: .date) }
                        .navigationTitle("Продление")
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) { Button("Отмена") { editExpiry = false } }
                            ToolbarItem(placement: .confirmationAction) {
                                Button("Сохранить") { updateExpiry(expiry); editExpiry = false }
                            }
                        }
                }
                .presentationDetents([.medium])
            }
            .sheet(isPresented: $showRenewalLogin, onDismiss: verifyRenewalLogin) {
                if let record = stored, let user = record.user, let token = record.token,
                   let api = try? PythonAnywhereHosting(user: user, token: token, europe: record.europe) {
                    NavigationStack {
                        PythonAnywhereLoginPage(url: api.webPage) { showRenewalLogin = false }
                            .navigationTitle("Вход в PythonAnywhere")
                            .navigationBarTitleDisplayMode(.inline)
                            .toolbar { ToolbarItem(placement: .confirmationAction) {
                                Button("Готово") { showRenewalLogin = false }
                            } }
                    }
                }
            }
        }
        .interactiveDismissDisabled(busy)
    }

    @ViewBuilder private var pythonAnywhereFields: some View {
        Picker("Регион", selection: $europe) {
            Text("Международный").tag(false)
            Text("Европа").tag(true)
        }
        Link("Создать аккаунт PythonAnywhere", destination: URL(string: "https://\(portal)/registration/register/beginner/")!)
        Link("Войти в аккаунт и получить API-токен", destination: URL(string: "https://\(portal)/account/")!)
        Text("В аккаунте откройте вкладку API Token. Введите имя аккаунта и токен. Submarine загрузит сервер, создаст сайт и проверит его доступность.")
            .font(.footnote).foregroundStyle(.secondary)
        TextField("Имя аккаунта", text: $user).textInputAutocapitalization(.never).autocorrectionDisabled()
        HStack(spacing: 12) {
            SecureField("API-токен", text: $token)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            Button("Вставить", systemImage: "doc.on.clipboard") {
                if let text = UIPasteboard.general.string {
                    token = text.trimmingCharacters(in: .whitespacesAndNewlines)
                }
            }
            .buttonStyle(.borderless)
            .fixedSize()
            .accessibilityLabel("Вставить API-токен")
        }
        Button("Установить автоматически", systemImage: "arrow.down.to.line") {
            installPythonAnywhere(user: user, token: token, europe: europe)
        }.disabled(busy || user.isEmpty || token.isEmpty)
    }

    private func installPythonAnywhere(user: String, token: String, europe: Bool) {
        run {
            let api = try PythonAnywhereHosting(user: user, token: token, europe: europe)
            var record = try await api.install(update: stored?.user == api.user && stored?.europe == api.europe)
            if contact {
                do { try await PythonAnywhereHosting.check(record.origin, contact: true) }
                catch {
                    record = try await api.install(update: true)
                    try await PythonAnywhereHosting.check(record.origin, contact: true)
                }
            }
            if let previous = stored, previous.origin == record.origin {
                record.automaticRenewalDays = previous.automaticRenewalDays
                record.nextRenewal = previous.nextRenewal
                record.lastRenewalAttempt = previous.lastRenewalAttempt
                record.renewalIssue = previous.renewalIssue
                record.webSessionConfirmedAt = previous.webSessionConfirmedAt
                record.useForContacts = previous.useForContacts
                record.useForGroups = previous.useForGroups
            }
            if shared {
                record.useForContacts = record.useForContacts ?? true
                record.useForGroups = record.useForGroups ?? true
            }
            try record.save(group: group)
            stored = record
            await check(record)
        }
    }

    @ViewBuilder private var serverFields: some View {
        TextField("HTTPS-адрес сервера", text: $address).keyboardType(.URL).textInputAutocapitalization(.never)
        SecureField("Ключ создания ссылок", text: $key)
        Button("Проверить и сохранить", systemImage: "checkmark.circle") {
            run {
                let origin = try GroupJoinAddress.server(address)
                let provision = key.trimmingCharacters(in: .whitespacesAndNewlines)
                guard (32...256).contains(provision.utf8.count), provision.utf8.allSatisfy({ (33...126).contains($0) }) else {
                    throw GroupJoinError.http(403, "provisioning_required")
                }
                try await PythonAnywhereHosting.check(origin, contact: contact)
                var record = GroupJoinHostingRecord(origin: origin, provision: provision)
                if shared {
                    record.useForContacts = stored?.useForContacts ?? true
                    record.useForGroups = stored?.useForGroups ?? true
                }
                try record.save(group: group)
                stored = record
                healthy = true
            }
        }.disabled(busy || address.isEmpty || key.isEmpty)
    }

    private func renewalSection(_ record: GroupJoinHostingRecord, web: URL) -> some View {
        Section("Продление PythonAnywhere") {
            if let date = record.expiry {
                let days = record.remainingDays ?? 0
                LabeledContent("Дата", value: date.formatted(date: .abbreviated, time: .omitted))
                LabeledContent("Осталось дней", value: String(max(0, days)))
                if days <= 3 {
                    Text(days < 0 ? "Срок прошёл. Продлите сайт в панели Web."
                         : days == 0 ? "Сайт нужно продлить сегодня." : "До продления осталось \(days) дн.")
                        .foregroundStyle(.orange)
                }
            } else {
                Text("Срок можно посмотреть в панели Web и сохранить здесь.").foregroundStyle(.secondary)
            }
            Button("Продлить сервер", systemImage: "calendar.badge.plus") {
                renewalResult = ""
                if record.webSessionConfirmedAt != nil {
                    renewNow()
                } else {
                    pendingManualRenewal = true
                    showRenewalLogin = true
                }
            }.buttonStyle(OceanProminentActionStyle(green: true))
                .disabled(record.user == nil || record.token == nil)
            Button("Открыть панель PythonAnywhere", systemImage: "safari") {
                waitingForRenewalReturn = true
                openURL(web)
            }.buttonStyle(OceanProminentActionStyle())
            if !renewalResult.isEmpty {
                Label(renewalResult, systemImage: "checkmark.circle.fill").foregroundStyle(.green)
            }
            if let issue = record.renewalIssue {
                Text(issue).font(.footnote).foregroundStyle(.orange)
            }
            if record.webSessionConfirmedAt != nil {
                Label("Веб-сессия подтверждена", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
            }
            if record.user != nil, record.token != nil {
                Button("Проверить срок действия сервера", systemImage: "calendar") {
                    run { try await refreshExpiry(record, force: true); await check(record) }
                }.buttonStyle(OceanProminentActionStyle()).disabled(busy)
                Toggle("Автоматическое продление", isOn: Binding(
                    get: { stored?.automaticRenewalDays != nil },
                    set: { enabled in
                        setRenewalInterval(enabled ? 20 : nil)
                        if enabled && stored?.webSessionConfirmedAt == nil { showRenewalLogin = true }
                    }))
                if let days = record.automaticRenewalDays {
                    Stepper("Продлевать каждые \(days) дн.", value: Binding(
                        get: { stored?.automaticRenewalDays ?? 20 },
                        set: { setRenewalInterval($0) }), in: 1...30)
                    if let due = record.renewalDue {
                        LabeledContent("Следующее продление", value: due.formatted(date: .abbreviated, time: .omitted))
                    }
                    if record.webSessionConfirmedAt == nil {
                        Button("Войти для автопродления", systemImage: "person.crop.circle.badge.checkmark") {
                            showRenewalLogin = true
                        }.buttonStyle(OceanProminentActionStyle())
                    }
                    Text("Продление выполняется в фоне по сохранённой веб-сессии. Если она истечёт, необходимо снова войти. При приближении срока сервер будет продлён раньше выбранного интервала.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
            Button("Указать дату продления") { expiry = record.expiry ?? .now; editExpiry = true }.disabled(busy)
            if record.expiry != nil { Button("Убрать дату") { updateExpiry(nil) }.disabled(busy) }
        }
    }

    private func check(_ record: GroupJoinHostingRecord) async {
        do {
            let checksContacts = contact && (!shared || record.useForContacts != false)
            try await PythonAnywhereHosting.check(record.origin, contact: checksContacts)
            if shared && checksContacts && record.useForGroups == true {
                try await PythonAnywhereHosting.check(record.origin, contact: false)
            }
            healthy = true
        }
        catch { healthy = false; status = error.localizedDescription }
    }

    private func signOut() {
        do {
            try GroupJoinHostingRecord.remove(group: group)
            stored = nil
            user = ""
            token = ""
            address = ""
            key = ""
            healthy = nil
            status = ""
            advancedContactServer = false
            automatic = true
        } catch { status = error.localizedDescription }
    }

    private func setSharedUsage(contacts: Bool, enabled: Bool) {
        guard var current = stored else { return }
        run {
            if enabled {
                do { try await PythonAnywhereHosting.check(current.origin, contact: contacts) }
                catch {
                    guard contacts, let user = current.user, let token = current.token else { throw error }
                    let api = try PythonAnywhereHosting(user: user, token: token, europe: current.europe)
                    let updated = try await api.install(update: true)
                    try await PythonAnywhereHosting.check(updated.origin, contact: true)
                    current.expiry = updated.expiry
                    current.lastExpiryCheck = updated.lastExpiryCheck
                }
            }
            if contacts { current.useForContacts = enabled } else { current.useForGroups = enabled }
            try current.save(group: group)
            stored = current
        }
    }

    private func refreshExpiry(_ record: GroupJoinHostingRecord, force: Bool) async throws {
        let updated = try await record.refreshedExpiry(force: force)
        guard var current = GroupJoinHostingRecord.load(group: group), current.origin == record.origin,
              current.token == record.token else { return }
        current.expiry = updated.expiry
        current.lastExpiryCheck = updated.lastExpiryCheck
        try current.save(group: group)
        stored = current
    }

    private func setRenewalInterval(_ days: Int?) {
        guard var current = stored else { return }
        current.automaticRenewalDays = days
        current.nextRenewal = days.map { .now.addingTimeInterval(Double($0) * 86400) }
        current.lastRenewalAttempt = nil
        current.renewalIssue = nil
        do {
            try current.save(group: group)
            stored = current
            PushNotifications.shared.scheduleRefresh()
        } catch { status = error.localizedDescription }
    }

    private func verifyRenewalLogin() {
        run {
            let center = UNUserNotificationCenter.current()
            if await center.notificationSettings().authorizationStatus == .notDetermined {
                _ = try? await center.requestAuthorization(options: [.alert, .sound, .badge])
            }
            let renew = pendingManualRenewal
            pendingManualRenewal = false
            let confirmed = await PythonAnywhereAutoRenewal.check(group: group, validateSession: true, forceRenewal: renew)
            stored = GroupJoinHostingRecord.load(group: group)
            if renew, confirmed, let expiry = stored?.expiry {
                renewalResult = "Сервер продлён до \(expiry.formatted(date: .abbreviated, time: .omitted))"
            }
        }
    }

    private func renewNow() {
        run {
            let confirmed = await PythonAnywhereAutoRenewal.check(group: group, forceRenewal: true)
            stored = GroupJoinHostingRecord.load(group: group)
            if confirmed, let expiry = stored?.expiry {
                renewalResult = "Сервер продлён до \(expiry.formatted(date: .abbreviated, time: .omitted))"
            } else if stored?.webSessionConfirmedAt == nil {
                pendingManualRenewal = true
                showRenewalLogin = true
            } else if stored?.renewalIssue == nil {
                status = "Продление уже выполняется. Проверьте срок после завершения."
            }
        }
    }

    private func updateExpiry(_ date: Date?) {
        guard var record = stored else { return }
        record.expiry = date
        do { try record.save(group: group); stored = record }
        catch { status = error.localizedDescription }
    }

    private func run(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { busy = true; status = "" }
        Task {
            defer { withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { busy = false } }
            do { try await action() }
            catch { status = error.localizedDescription }
        }
    }
}
