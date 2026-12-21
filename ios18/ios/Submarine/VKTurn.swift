import Foundation
import SwiftData
import SwiftUI
import WebKit

enum VKTurnError: LocalizedError {
    case link, authorize, verification, response, servers

    var errorDescription: String? {
        switch self {
        case .link: "Вставьте ссылку VK вида https://vk.ru/call/join/…"
        case .authorize: "Откройте подключение VK TURN и завершите вход в VK."
        case .verification: "VK запросил подтверждение. Откройте страницу VK и пройдите проверку."
        case .response: "Не удалось обновить параметры VK TURN. Повторите подключение в настройках."
        case .servers: "VK вернул неподдерживаемые параметры TURN."
        }
    }
}

struct VKTurnRecord: Codable {
    static let key = "vk-turn-v1"
    var enabled = false
    var link = ""
    var request = ""
    var configuration: CallTurn?
    var automatic = true
    var shareWith: Set<String> = []

    static func load() throws -> Self {
        guard let data = try ProfileKey.read(key) else { return Self() }
        return try JSONDecoder().decode(Self.self, from: data)
    }

    func save() throws { try ProfileKey.replace(JSONEncoder().encode(self), account: Self.key) }

    static func callURL(_ value: String) -> URL? {
        guard value.utf8.count <= 512,
              let parts = URLComponents(string: value), parts.scheme == "https",
              let host = parts.host, ["vk.ru", "vk.com"].contains(host),
              parts.port == nil, parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              parts.percentEncodedPath.range(of: #"^/call/join/[A-Za-z0-9_-]{8,256}$"#, options: .regularExpression) != nil
        else { return nil }
        return parts.url
    }

    static func trusted(_ url: URL) -> Bool {
        guard url.scheme == "https", url.port == nil, url.user == nil, url.password == nil,
              let host = url.host() else { return false }
        let domains = ["vk.ru", "vk.com", "vk.me"]
        return host == "calls.okcdn.ru" || domains.contains { host == $0 || host.hasSuffix("." + $0) }
    }

    func accepting(request body: String) -> Bool {
        guard (1...32768).contains(body.utf8.count), let link = Self.callURL(link) else { return false }
        let fields = body.split(separator: "&").compactMap { field -> (String, String)? in
            let pair = field.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard pair.count == 2, let key = pair[0].removingPercentEncoding,
                  let value = pair[1].replacingOccurrences(of: "+", with: " ").removingPercentEncoding else { return nil }
            return (key, value)
        }
        let join = fields.filter { $0.0 == "joinLink" }
        let method = fields.filter { $0.0 == "method" }
        guard method.count == 1, method.first?.1 == "vchat.joinConversationByLink",
              join.count == 1, let value = join.first?.1 else { return false }
        return value.split(separator: "/").last.map(String.init) == link.lastPathComponent
    }

    static func parseServers(_ source: [[String: Any]]) throws -> CallTurn {
        guard (1...4).contains(source.count) else { throw VKTurnError.servers }
        let servers = source.compactMap { server -> CallTurn.Server? in
            guard let username = server["username"] as? String, let credential = server["credential"] as? String else {
                return nil
            }
            let values = (server["urls"] as? [String]) ?? (server["urls"] as? String).map { [$0] } ?? []
            let urls = values.filter { $0.hasPrefix("turn:") || $0.hasPrefix("turns:") }
            guard !urls.isEmpty else { return nil }
            return CallTurn.Server(urls: urls, username: username, credential: credential)
        }
        let date = Date()
        let timestamp = Int64(date.timeIntervalSince1970 * 1000)
        let configuration = CallTurn(servers: servers, obtainedAt: timestamp, validUntil: timestamp + 600_000)
        guard configuration.isValid(at: date) else { throw VKTurnError.servers }
        return configuration
    }

    mutating func useLink(_ link: String) {
        guard self.link != link else { return }
        self.link = link
        request = ""
        configuration = nil
    }

    mutating func capture(_ value: [String: Any]) throws -> Bool {
        switch value["kind"] as? String {
        case "refreshRequest":
            guard let body = value["body"] as? String, accepting(request: body) else { return false }
            request = body
        case "servers":
            guard let servers = value["servers"] as? [[String: Any]] else { return false }
            configuration = try Self.parseServers(servers)
        default:
            return false
        }
        return true
    }

    mutating func refresh(force: Bool) async throws -> CallTurn? {
        guard enabled else { return nil }
        if !force, let configuration, configuration.isValid(at: .now, margin: 120_000) { return configuration }
        guard accepting(request: request) else { throw VKTurnError.authorize }
        let endpoint = URL(string: "https://calls.okcdn.ru/fb.do")!
        var request = URLRequest(url: endpoint)
        request.httpMethod = "POST"
        request.timeoutInterval = 12
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.setValue("https://vk.ru", forHTTPHeaderField: "Origin")
        request.httpBody = Data(self.request.utf8)
        let session = URLSession(configuration: .ephemeral, delegate: VKNoRedirect(), delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        let response: (Data, URLResponse)
        do { response = try await session.data(for: request) }
        catch let error as URLError where !force && [.timedOut, .networkConnectionLost, .notConnectedToInternet].contains(error.code) {
            if let configuration, configuration.isValid(at: .now) { return configuration }
            throw error
        }
        let (body, raw) = response
        guard let http = raw as? HTTPURLResponse else { throw VKTurnError.response }
        if http.statusCode == 401 { throw VKTurnError.authorize }
        if [403, 418].contains(http.statusCode) { throw VKTurnError.verification }
        guard http.statusCode == 200, body.count <= 131_072,
              let object = try JSONSerialization.jsonObject(with: body) as? [String: Any] else {
            throw VKTurnError.response
        }
        guard let server = object["turn_server"] as? [String: Any] else {
            let error = object["error"] as? [String: Any] ?? object
            if error["captcha_url"] as? String != nil || error["error_code"] as? Int == 14 {
                throw VKTurnError.verification
            }
            throw VKTurnError.authorize
        }
        let updated = try Self.parseServers([server])
        try Task.checkCancellation()
        // A refresh may overlap an edit in Settings. Preserve current preferences and never resurrect a removed session.
        var current = try Self.load()
        guard current.enabled, current.link == link, current.request == self.request else { throw VKTurnError.authorize }
        current.configuration = updated
        try current.save()
        self = current
        return updated
    }
}

private final class VKNoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

@MainActor
enum VKWebSession {
    static var cookies: WKHTTPCookieStore { WKWebsiteDataStore.default().httpCookieStore }
    static let login = URL(string: "https://m.vk.com/login")!
    private static let keychainAccount = "vk-web-session-v1"
    private static var restoration: Task<Bool, Never>?
    private static var signingOut = false

    private struct SessionCookie: Codable {
        let name: String
        let domain: String
        let path: String
        let value: String
        let expiry: Date
        let httpOnly: Bool

        init(_ cookie: HTTPCookie, previousExpiry: Date?) {
            name = cookie.name
            domain = cookie.domain
            path = cookie.path
            value = cookie.value
            expiry = cookie.expiresDate ?? previousExpiry ?? .now.addingTimeInterval(30 * 24 * 60 * 60)
            httpOnly = cookie.isHTTPOnly
        }

        func cookie() -> HTTPCookie? {
            guard expiry > .now else { return nil }
            var properties: [HTTPCookiePropertyKey: Any] = [
                .name: name, .domain: domain, .path: path, .value: value,
                .expires: expiry, .secure: "TRUE"
            ]
            if httpOnly { properties[HTTPCookiePropertyKey("HttpOnly")] = "TRUE" }
            guard let cookie = HTTPCookie(properties: properties), isSessionCookie(cookie) else { return nil }
            return cookie
        }
    }

    static var hasSavedSession: Bool {
        !signingOut && storedCookies().contains { $0.cookie() != nil }
    }

    private static func storedCookies() -> [SessionCookie] {
        (try? ProfileKey.read(keychainAccount))
            .flatMap { try? JSONDecoder().decode([SessionCookie].self, from: $0) } ?? []
    }

    static func authenticated() async -> Bool {
        guard !signingOut else { return false }
        if let restoration { return await restoration.value }
        let task = Task { @MainActor in
            let saved = storedCookies()
            let current = await cookies.allCookies().filter(isSessionCookie)
            guard !signingOut else { return false }
            if !current.isEmpty {
                let snapshot = current.map { cookie in
                    SessionCookie(cookie, previousExpiry: saved.first {
                        $0.name == cookie.name && $0.domain == cookie.domain &&
                        $0.path == cookie.path && $0.value == cookie.value
                    }?.expiry)
                }
                if let data = try? JSONEncoder().encode(snapshot) {
                    try? ProfileKey.replace(data, account: keychainAccount)
                }
                return true
            }
            let valid = saved.compactMap { $0.cookie() }
            for cookie in valid {
                guard !signingOut else { return false }
                await cookies.setCookie(cookie)
            }
            return !signingOut && !valid.isEmpty
        }
        restoration = task
        let result = await task.value
        restoration = nil
        return !signingOut && result
    }

    static func signOut() async {
        signingOut = true
        _ = await restoration?.value
        try? ProfileKey.remove(keychainAccount)
        for cookie in await cookies.allCookies() where isSessionCookie(cookie) {
            await cookies.deleteCookie(cookie)
        }
        signingOut = false
    }

    nonisolated private static func isSessionCookie(_ cookie: HTTPCookie) -> Bool {
        let host = cookie.domain.trimmingCharacters(in: CharacterSet(charactersIn: "."))
        let vk = ["vk.ru", "vk.com"].contains { host == $0 || host.hasSuffix("." + $0) }
        return vk && ["remixsid", "remixsid6"].contains(cookie.name) && !cookie.value.isEmpty
            && (cookie.expiresDate.map { $0 > .now } ?? true)
    }

    static func accountLanding(_ url: URL) -> Bool {
        guard VKTurnRecord.trusted(url), let host = url.host(),
              ["vk.ru", "vk.com", "m.vk.ru", "m.vk.com"].contains(host) else { return false }
        let action = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
            .first(where: { $0.name == "act" })?.value ?? ""
        return !["login", "auth", "captcha", "challenge", "validate"].contains {
            url.path.localizedCaseInsensitiveContains($0) || action.localizedCaseInsensitiveContains($0)
        }
    }
}

struct VKTurnSettingsView: View {
    let showCallSettings: Bool

    init(showCallSettings: Bool = false) { self.showCallSettings = showCallSettings }

    @Query(sort: \Contact.name) private var contacts: [Contact]
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("acceptRemoteVKTurn") private var acceptRemote = false
    @AppStorage("incomingCallPresentation") private var incoming = IncomingCallPresentation.floating.rawValue
    @AppStorage("showCallRoute") private var showCallRoute = false
    @State private var record = VKTurnRecord()
    @State private var input = ""
    @State private var open: Screen?
    @State private var signedIn = false
    @State private var checkingSession = true
    @State private var signOut = false
    @State private var loadingLogin = false
    @State private var working = false
    @State private var message = ""

    private enum Screen: String, Identifiable {
        case login, setup
        var id: String { rawValue }
    }

    var body: some View {
        ScrollViewReader { reader in
            settingsForm {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.28)) {
                    reader.scrollTo("webrtc-diagnostics", anchor: .center)
                }
            }
        }
    }

    private func settingsForm(revealDiagnostics: @escaping () -> Void) -> some View {
        OceanSettingsForm {
            if showCallSettings {
                Section("Входящий вызов в приложении") {
                    SettingsChoices(nil, selection: $incoming) {
                        ForEach(IncomingCallPresentation.allCases, id: \.rawValue) { style in
                            Text(style.title).tag(style.rawValue)
                        }
                    }
                }
            }
            Section("VK TURN") {
                Toggle("Использовать VK TURN для звонков", isOn: Binding(get: { record.enabled }, set: { enabled in
                    record.enabled = enabled
                    persist()
                }))
                TextField("Ссылка на звонок VK", text: $input)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                Toggle("Автоматически подключаться на странице VK", isOn: Binding(get: { record.automatic }, set: { value in
                    record.automatic = value
                    persist()
                }))
                Button("Подготовить подключение в VK") { start() }
                    .buttonStyle(OceanProminentActionStyle())
                    .disabled(VKTurnRecord.callURL(input.trimmingCharacters(in: .whitespacesAndNewlines)) == nil || working)
                Button("Обновить параметры") { Task { await refresh() } }
                    .buttonStyle(OceanProminentActionStyle())
                    .disabled(!record.enabled || record.request.isEmpty || working)
                if working { ProgressView() }
                if !message.isEmpty { Text(message).foregroundStyle(.secondary) }
                else if record.configuration?.isValid(at: .now) == true {
                    Label("Параметры TURN готовы", systemImage: "checkmark.circle")
                }
            }
            Section("Аккаунт VK") {
                if checkingSession && !signedIn && !VKWebSession.hasSavedSession {
                    ProgressView("Проверяем сессию VK")
                } else {
                    Button("Войти в VK", systemImage: "person.crop.circle.badge.checkmark") {
                        Task {
                            await checkSession()
                            guard !signedIn else { return }
                            message = ""
                            loadingLogin = true
                            open = .login
                        }
                    }
                    .disabled(signedIn || checkingSession)
                }
                if signedIn || (checkingSession && VKWebSession.hasSavedSession) {
                    Button("Выйти из VK", systemImage: "rectangle.portrait.and.arrow.right", role: .destructive) {
                        signOut = true
                    }
                    .foregroundStyle(.red)
                    .disabled(checkingSession)
                }
            }
            Section {
                Toggle("Принимать параметры VK TURN от собеседника", isOn: $acceptRemote)
            } footer: {
                Text("Для входящего звонка сначала используются свои параметры. Параметры из подписанного вызова используются, если свои выключены, истекли или не обновились.")
            }
            if !contacts.isEmpty {
                Section {
                    ForEach(contacts) { contact in
                        Toggle(contact.displayName, isOn: Binding(
                            get: { record.shareWith.contains(contact.fingerprint) },
                            set: { value in
                                if value { record.shareWith.insert(contact.fingerprint) }
                                else { record.shareWith.remove(contact.fingerprint) }
                                persist()
                            }
                        ))
                    }
                } header: {
                    Text("Доверенные контакты")
                } footer: {
                    Text("Передавать выбранным контактам действующие параметры TURN в зашифрованном сигнале звонка.")
                }
            }
            if showCallSettings {
                Section {
                    Toggle("Показывать маршрут звонка", isOn: $showCallRoute)
                    STUNDiagnosticRows(reveal: revealDiagnostics, scrollAnchor: "webrtc-diagnostics")
                }
            }
        }
        .onAppear {
            do {
                record = try VKTurnRecord.load()
                input = record.link
            } catch { message = error.localizedDescription }
        }
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            await checkSession()
        }
        .sheet(item: $open, onDismiss: { Task { await checkSession() } }) { screen in
            if let url = screen == .login ? VKWebSession.login : VKTurnRecord.callURL(record.link) {
                NavigationStack {
                    VKTurnPage(url: url, automatic: record.automatic, login: screen == .login,
                               signedIn: signedIn, receive: capture)
                        .overlay {
                            if screen == .login && loadingLogin {
                                colorsForLogin
                            }
                        }
                        .navigationTitle(screen == .login ? "Вход в VK" : "Подключение VK")
                        .navigationBarTitleDisplayMode(.inline)
                        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { open = nil } } }
                        .safeAreaInset(edge: .bottom) {
                            if !message.isEmpty {
                                Text(message).font(.footnote).padding(10).frame(maxWidth: .infinity)
                                    .background(.regularMaterial)
                            }
                        }
                }
            }
        }
        .confirmationDialog("Выйти из VK?", isPresented: $signOut) {
            Button("Выйти", role: .destructive) {
                Task {
                    checkingSession = true
                    await VKWebSession.signOut()
                    await checkSession()
                    if !signedIn {
                        record.request = ""
                        record.configuration = nil
                        persist()
                    }
                }
            }
            Button("Отмена", role: .cancel) {}
        }
    }

    private var colorsForLogin: some View {
        OceanBackground().overlay {
            ProgressView("Открываем мобильный вход VK")
                .padding().frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private func persist() {
        do { try record.save() }
        catch { message = error.localizedDescription }
    }

    private func checkSession() async {
        checkingSession = true
        signedIn = await VKWebSession.authenticated()
        checkingSession = false
    }

    private func start() {
        let link = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard VKTurnRecord.callURL(link) != nil else { message = VKTurnError.link.localizedDescription; return }
        record.useLink(link)
        do {
            try record.save()
            message = ""
            working = true
            Task {
                await checkSession()
                working = false
                open = .setup
            }
        } catch { message = error.localizedDescription }
    }

    private func capture(_ value: [String: Any]) {
        do {
            switch value["kind"] as? String {
            case "authorized":
                signedIn = true
                message = "Вход в VK выполнен"
                open = nil
                return
            case "loginLoading":
                loadingLogin = true
                return
            case "loginReady":
                loadingLogin = false
                return
            case "login":
                message = "Продолжите вход на странице VK."
                return
            case "challenge":
                message = "Пройдите проверку на странице VK."
                return
            case "unavailable":
                loadingLogin = false
                message = "Не удалось загрузить страницу VK."
                return
            default:
                guard try record.capture(value) else { return }
            }
            try record.save()
            if !record.request.isEmpty, record.configuration?.isValid(at: .now) == true {
                message = "Параметры VK TURN готовы"
                open = nil
            }
        } catch { message = error.localizedDescription }
    }

    private func refresh() async {
        working = true
        defer { working = false }
        do {
            var current = try VKTurnRecord.load()
            if try await current.refresh(force: true) != nil {
                record = current
                message = "Параметры VK TURN обновлены"
            }
        } catch { message = error.localizedDescription }
    }
}

struct VKTurnPage: UIViewRepresentable {
    let url: URL
    let automatic: Bool
    let login: Bool
    let signedIn: Bool
    let receive: ([String: Any]) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(login: login, receive: receive) }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        configuration.defaultWebpagePreferences.preferredContentMode = login ? .mobile : .desktop
        let controller = configuration.userContentController
        controller.add(context.coordinator, name: login ? "VKLoginReady" : "SubmarineLab")
        let allowedPage = """
        const host = location.hostname;
        if (location.protocol !== 'https:' ||
            !(host === 'vk.ru' || host.endsWith('.vk.ru') || host === 'vk.com' || host.endsWith('.vk.com')
              || host === 'vk.me' || host.endsWith('.vk.me') || host === 'calls.okcdn.ru')) return;
        """
        let guardScript = """
        if (!['vk.ru', 'vk.com', 'calls.vk.ru', 'calls.vk.com'].includes(location.hostname)) return;
        const SubmarineLab = window.webkit.messageHandlers.SubmarineLab;
        """
        let scripts = login ? ["vk-promo", "vk-sign-in"] : ["vk-promo", "vk-call", "vk-guest"]
        for name in scripts {
            guard let url = Bundle.main.url(forResource: name, withExtension: "js"),
                  let script = try? String(contentsOf: url, encoding: .utf8) else { continue }
            let manual = automatic ? "" : "window.submarineManual = true;"
            let session = signedIn ? "window.submarineSignedIn = true;" : ""
            let prelude = name == "vk-call" || name == "vk-guest" ? guardScript + manual + session : allowedPage
            let source = "(() => { " + prelude + "\n" + script + "\n})();"
            controller.addUserScript(WKUserScript(source: source, injectionTime: .atDocumentStart,
                                                    forMainFrameOnly: name != "vk-promo"))
        }
        let web = WKWebView(frame: .zero, configuration: configuration)
        web.navigationDelegate = context.coordinator
        web.uiDelegate = context.coordinator
        web.load(URLRequest(url: url))
        return web
    }

    func updateUIView(_ web: WKWebView, context: Context) { context.coordinator.receive = receive }

    static func dismantleUIView(_ web: WKWebView, coordinator: Coordinator) {
        coordinator.cancelLoginProbe()
        web.stopLoading()
        web.configuration.userContentController.removeScriptMessageHandler(forName: coordinator.login ? "VKLoginReady" : "SubmarineLab")
    }

    final class Coordinator: NSObject, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate {
        var receive: ([String: Any]) -> Void
        let login: Bool
        private var loginProbe: Task<Void, Never>?

        init(login: Bool, receive: @escaping ([String: Any]) -> Void) {
            self.login = login
            self.receive = receive
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard login, let url = webView.url, VKWebSession.accountLanding(url) else { return }
            cancelLoginProbe()
            loginProbe = Task { @MainActor [weak self, weak webView] in
                for _ in 0..<90 {
                    guard !Task.isCancelled, let self, webView?.url == url else { return }
                    if await VKWebSession.authenticated() {
                        guard !Task.isCancelled, webView?.url == url else { return }
                        self.receive(["kind": "authorized"])
                        return
                    }
                    do { try await Task.sleep(for: .milliseconds(250)) }
                    catch { return }
                }
            }
        }

        func cancelLoginProbe() {
            loginProbe?.cancel()
            loginProbe = nil
        }

        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            cancelLoginProbe()
            if login { receive(["kind": "loginLoading"]) }
        }

        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard message.frameInfo.isMainFrame, let url = message.frameInfo.request.url,
                  VKTurnRecord.trusted(url) else { return }
            if login, message.name == "VKLoginReady" {
                receive(["kind": "loginReady"])
                return
            }
            guard !login, message.name == "SubmarineLab", let text = message.body as? String,
                  text.utf8.count <= 65_536,
                  let object = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] else { return }
            receive(object)
        }

        func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            if let url = navigationAction.request.url, VKTurnRecord.trusted(url) {
                if navigationAction.targetFrame == nil {
                    webView.load(navigationAction.request)
                    decisionHandler(.cancel)
                } else { decisionHandler(.allow) }
            } else { decisionHandler(.cancel) }
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            if (error as NSError).code != NSURLErrorCancelled { receive(["kind": "unavailable"]) }
        }

        func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                     initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                     decisionHandler: @escaping (WKPermissionDecision) -> Void) {
            decisionHandler(.deny)
        }
    }
}
