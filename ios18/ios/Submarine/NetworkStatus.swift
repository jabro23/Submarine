import Foundation
import CryptoKit
#if canImport(SubmarineYgg)
import SubmarineYgg
#endif
import Network
import SwiftUI

enum ServiceAccess {
    case checking, google, diskOnly, unreachable

    var title: String {
        switch self {
        case .checking: "Проверка соединения"
        case .google: "Google доступен"
        case .diskOnly: "Доступен Яндекс Диск"
        case .unreachable: "Связь не подтверждена"
        }
    }

    var description: String {
        switch self {
        case .checking: "Субмарина ожидает проверки связи"
        case .google: "Субмарина на поверхности, свет выключен"
        case .diskOnly: "Субмарина под водой, фара и иллюминаторы светятся"
        case .unreachable: "Субмарина под водой, связь не подтверждена"
        }
    }
}

struct ServiceProbe: Sendable {
    let available: Bool
    var elapsed: Duration? = nil
    var timedOut = false

    var label: String {
        if timedOut { return "Время ожидания истекло" }
        guard available else { return "Недоступен" }
        guard let elapsed else { return "Доступен" }
        let milliseconds = elapsed.components.seconds * 1000 + elapsed.components.attoseconds / 1_000_000_000_000_000
        return "Доступен · \(milliseconds) мс"
    }
}

@MainActor
final class NetworkDiagnostics: ObservableObject {
    @Published private(set) var access = ServiceAccess.checking
    @Published private(set) var google: ServiceProbe?
    @Published private(set) var disk: ServiceProbe?
    private let clock = ContinuousClock()
    private var started: ContinuousClock.Instant?
    private var interrupted: ContinuousClock.Instant?
    @Published private var bezelReset: ContinuousClock.Instant?

    func connectionSeconds() -> Int? {
        elapsed(since: started)
    }

    func bezelSeconds() -> Int? {
        let marker = bezelReset.flatMap { reset in started.map { reset >= $0 ? reset : $0 } }
        return elapsed(since: marker ?? started)
    }

    func resetBezel() {
        guard connectionSeconds() != nil else { return }
        bezelReset = clock.now
    }

    private func elapsed(since mark: ContinuousClock.Instant?) -> Int? {
        guard let mark, interrupted.map({ $0.duration(to: clock.now) < .seconds(10) }) ?? true else { return nil }
        return max(0, Int(mark.duration(to: clock.now).components.seconds))
    }

    private var monitor: NWPathMonitor?
    private var path: NWPath?
    @Published private(set) var vpnDetected = false
    private var task: Task<Void, Never>?

    func start() {
        guard monitor == nil else { return }
        let monitor = NWPathMonitor()
        self.monitor = monitor
        monitor.pathUpdateHandler = { [weak self] path in
            Task { @MainActor [weak self] in self?.update(path) }
        }
        monitor.start(queue: DispatchQueue(label: "app.submarine.reachability"))
        refresh()
    }

    func stop() {
        monitor?.cancel()
        monitor = nil
        path = nil
        vpnDetected = false
        task?.cancel()
        task = nil
    }

    func refresh() { restart(resetConnection: false) }

    private func update(_ next: NWPath) {
        guard monitor != nil, next != path else { return }
        let changed = path != nil
        path = next
        // An idle utun interface alone is common on iOS, including Apple services.
        vpnDetected = next.status == .satisfied && next.usesInterfaceType(.other)
            && next.availableInterfaces.contains { interface in
                interface.type == .other && ["ipsec", "ppp"].contains { interface.name.hasPrefix($0) }
            }
        restart(resetConnection: changed)
    }

    private func restart(resetConnection: Bool) {
        task?.cancel()
        access = .checking
        google = nil
        disk = nil
        if resetConnection, started != nil, interrupted == nil { interrupted = clock.now }
        guard monitor != nil else { return }
        task = Task { [weak self] in
            var failures = 0
            while !Task.isCancelled {
                let latest = await NetworkDiagnostics.check()
                guard !Task.isCancelled, let self else { return }
                apply(google: latest.0, disk: latest.1)
                failures = latest.0.available ? 0 : min(failures + 1, 4)
                let interval = failures == 0 ? 60 : min(30, 5 << (failures - 1))
                do { try await Task.sleep(for: .seconds(interval)) } catch { return }
            }
        }
    }

    private func apply(google: ServiceProbe, disk: ServiceProbe) {
        self.google = google
        self.disk = disk
        access = Self.classify(google: google.available, disk: disk.available)
        switch access {
        case .google, .diskOnly:
            if connectionSeconds() == nil { started = clock.now }
            interrupted = nil
        case .unreachable:
            if started != nil, interrupted == nil { interrupted = clock.now }
        case .checking:
            break
        }
    }

    static func classify(google: Bool, disk: Bool) -> ServiceAccess {
        if google { return .google }
        return disk ? .diskOnly : .unreachable
    }

    nonisolated static func check() async -> (ServiceProbe, ServiceProbe) {
        async let google = Endpoint.google.probe()
        async let disk = Endpoint.disk.probe()
        return await (google, disk)
    }
}

private enum Endpoint: Sendable {
    case google, disk

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 5
        config.timeoutIntervalForResource = 6
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }()

    func probe() async -> ServiceProbe {
        let endpoint = self == .google ? "https://www.google.com/generate_204" : "https://cloud-api.yandex.net/v1/disk/"
        guard let url = URL(string: endpoint) else { return ServiceProbe(available: false) }
        let clock = ContinuousClock()
        let start = clock.now
        var request = URLRequest(url: url)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        do {
            let (bytes, response) = try await Self.session.bytes(for: request)
            guard let response = response as? HTTPURLResponse else { return ServiceProbe(available: false) }
            let available: Bool
            switch self {
            case .google:
                available = response.statusCode == 204
            case .disk:
                guard response.statusCode == 401, response.mimeType?.lowercased() == "application/json" else {
                    return ServiceProbe(available: false, elapsed: start.duration(to: clock.now))
                }
                var data = Data()
                for try await byte in bytes {
                    guard data.count < 4096 else { return ServiceProbe(available: false) }
                    data.append(byte)
                }
                struct Failure: Decodable { let error: String }
                available = (try? JSONDecoder().decode(Failure.self, from: data).error) == "UnauthorizedError"
            }
            return ServiceProbe(available: available, elapsed: start.duration(to: clock.now))
        } catch let error as URLError {
            return ServiceProbe(available: false, timedOut: error.code == .timedOut)
        } catch {
            return ServiceProbe(available: false)
        }
    }
}

struct StatusPorthole: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let access: ServiceAccess
    let elapsed: () -> Int?
    var compact = false
    @AppStorage("animateCompactSubmarine") private var animateCompact = true
    @AppStorage("pixelSubmarine") private var pixel = false
    @AppStorage("submarinePorthole") private var porthole = PortholeStyle.thin.rawValue
    @AppStorage("showConnectionBezel") private var showBezel = true
    @AppStorage("connectionBezelMinutes") private var bezelMinutes = 180
    @State private var depth: Double
    @State private var lamp: Double

    init(access: ServiceAccess, compact: Bool = false, elapsed: @escaping () -> Int? = { nil }) {
        self.access = access
        self.elapsed = elapsed
        self.compact = compact
        _depth = State(initialValue: access == .google ? 0 : 1)
        _lamp = State(initialValue: access == .diskOnly ? 1 : 0)
    }

    var body: some View {
        let moving = !reduceMotion && (!compact || animateCompact)
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !moving)) { timeline in
            let time = moving ? timeline.date.timeIntervalSinceReferenceDate : 0
            let period = compact ? 24.0 : 4.8
            PortholeScene(travel: time.truncatingRemainder(dividingBy: period) / period,
                          depth: depth, light: lamp, compact: compact, pixel: pixel)
                .clipShape(Circle())
                .overlay {
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        if showBezel {
                            ConnectionBezel(seconds: elapsed() ?? 0, fullCircle: bezelMinutes * 60, compact: compact)
                        } else if let style = PortholeStyle(rawValue: porthole) {
                            CirclePorthole(style: style)
                        }
                    }
                }
        }
        .aspectRatio(1, contentMode: .fit)
        .onChange(of: access, initial: true) {
            withAnimation(reduceMotion ? nil : .timingCurve(0.4, 0, 0.2, 1, duration: 1.8)) {
                depth = access == .google ? 0 : 1
            }
            withAnimation(reduceMotion || access != .diskOnly ? nil : .easeInOut(duration: 0.24)) {
                lamp = access == .diskOnly ? 1 : 0
            }
        }
        .accessibilityLabel(access.description)
    }

}

struct NetworkDetails: View {
    @ObservedObject var network: NetworkDiagnostics
    @ObservedObject var cloud: CloudSession
    @AppStorage("showConnectionBezel") private var showBezel = true
    @State private var tapCount = 0
    @State private var lastTap = 0.0

    var body: some View {
        OceanSettingsForm {
            Section {
                Button(action: tapBezel) {
                    StatusPorthole(access: network.access, elapsed: network.bezelSeconds)
                        .frame(width: 210, height: 210)
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Подлодка")
                .accessibilityHint("Пять быстрых нажатий сбрасывают шкалу времени связи.")
                .accessibilityAction(named: Text("Сбросить шкалу")) { network.resetBezel() }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
                resultRow("Соединение", value: network.access.title)
                probeRow("Google", probe: network.google)
                probeRow("API Яндекс Диска", probe: network.disk)
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    resultRow("Время соединения", value: network.connectionSeconds().map(connectionTime) ?? "—")
                }
                let queued = try? cloud.store?.pendingCount()
                resultRow("В очереди", value: queued.map(String.init) ?? "—")
                Button("Проверить сеть", systemImage: "arrow.clockwise") { network.refresh() }
            } footer: {
                Text("Проверка API Диска не использует аккаунт. Доступ к папке проверяется при подключении.")
            }
            DirectRouteDiagnostics()
        }
        .navigationTitle("Проверка сети")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { network.refresh() }
    }

    private func probeRow(_ title: String, probe: ServiceProbe?) -> some View {
        let color: Color = if let probe { probe.available ? .green : .red } else { .secondary }
        return resultRow(title, value: probe?.label ?? "Проверяется", indicator: color)
    }

    private func resultRow(_ title: String, value: String, indicator: Color? = nil) -> some View {
        HStack(spacing: 8) {
            if let indicator {
                Circle().fill(indicator).frame(width: 10, height: 10).accessibilityHidden(true)
            }
            Text(title).lineLimit(1).minimumScaleFactor(0.75)
            Spacer(minLength: 4)
            Text(value).monospacedDigit().foregroundStyle(.secondary)
                .lineLimit(1).minimumScaleFactor(0.72)
                .frame(minWidth: 102, maxWidth: 155, alignment: .trailing)
        }
        .frame(height: 30)
        .accessibilityElement(children: .combine)
    }

    private func tapBezel() {
        guard showBezel, network.connectionSeconds() != nil else { return }
        let now = ProcessInfo.processInfo.systemUptime
        tapCount = now - lastTap <= 0.45 ? tapCount + 1 : 1
        lastTap = now
        if tapCount == 5 {
            network.resetBezel()
            tapCount = 0
        }
    }

    private func connectionTime(_ seconds: Int) -> String {
        String(format: "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
}


enum YggPeerProbe {
    static let publicPeers = [
        "tcp://ygg1.mk16.de:1337?key=0000000087ee9949eeab56bd430ee8f324cad55abf3993ed9b9be63ce693e18a",
        "quic://ip4.fvm.mywire.org:443?key=000000000143db657d1d6f80b5066dd109a4cb31f7dc6cb5d56050fffb014217",
        "tls://91.98.161.68:9001?key=0e638944bfd6b277fa5e0dddbeb4444778eea8bece63a9862c661797022a8f05"
    ]

    static var orderedPeers: [String] {
        let defaults = UserDefaults.standard
        var peers = publicPeers
        if let preferred = defaults.string(forKey: "yggLastPublic"), let index = peers.firstIndex(of: preferred) {
            let item = peers.remove(at: index)
            peers.insert(item, at: 0)
        }
        if let custom = defaults.string(forKey: "yggCustomPeer").flatMap(normalize), !peers.contains(custom) {
            if defaults.bool(forKey: "yggCustomFirst") { peers.insert(custom, at: 0) }
            else { peers.append(custom) }
        }
        return peers
    }

    static var available: Bool {
#if canImport(SubmarineYgg)
        true
#else
        false
#endif
    }

    static func normalize(_ input: String) -> String? {
        let value = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (1...384).contains(value.utf8.count),
              value.unicodeScalars.allSatisfy({ !CharacterSet.whitespacesAndNewlines.contains($0) && !CharacterSet.controlCharacters.contains($0) }),
              let url = URLComponents(string: value),
              let scheme = url.scheme, ["tcp", "tls", "quic"].contains(scheme),
              let host = url.host, !host.isEmpty, let port = url.port, (1...65535).contains(port),
              url.percentEncodedPath.isEmpty, url.user == nil, url.password == nil, url.fragment == nil else { return nil }
        if let query = url.percentEncodedQuery {
            guard query.range(of: "^key=[0-9a-f]{64}$", options: .regularExpression) != nil else { return nil }
        }
        return url.string
    }

    static func check(_ peer: String) async -> Int64 {
        guard let normalized = normalize(peer) else { return -1 }
#if canImport(SubmarineYgg)
        return await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .utility).async {
                let seed = Curve25519.Signing.PrivateKey().rawRepresentation
                let elapsed = seed.withUnsafeBytes { bytes in
                    normalized.withCString { address in
                        submarine_ygg_probe_peer(bytes.bindMemory(to: UInt8.self).baseAddress, address)
                    }
                }
                continuation.resume(returning: elapsed)
            }
        }
#else
        return -1
#endif
    }
}

struct DirectRouteDiagnostics: View {
    @AppStorage("yggdrasilEnabled") private var enabled = true
    @AppStorage("internetMessages") private var webRTCEnabled = true
    @AppStorage("directMessagePriority") private var priority = YggMessages.Priority.auto.rawValue
    @AppStorage(DirectChatIdlePolicy.closedKey) private var idleClosed = 4
    @AppStorage(DirectChatIdlePolicy.openKey) private var idleOpen = 15
    @ObservedObject private var ygg = YggMessages.shared
    @AppStorage("yggCustomPeer") private var custom = ""
    @AppStorage("yggCustomFirst") private var customFirst = false
    @AppStorage("yggLastPublic") private var lastPublic = ""
    @State private var entered = ""
    @State private var expanded = false
    @State private var yggExpanded = false
    @State private var results: [String: Int64] = [:]
    @State private var checking = false
    @State private var task: Task<Void, Never>?
    private let colors = OceanColors()

    private var peers: [String] {
        var defaults = YggPeerProbe.publicPeers
        if let index = defaults.firstIndex(of: lastPublic) {
            let preferred = defaults.remove(at: index)
            defaults.insert(preferred, at: 0)
        }
        guard !custom.isEmpty, !defaults.contains(custom) else { return defaults }
        return customFirst ? [custom] + defaults : defaults + [custom]
    }

    var body: some View {
        Section("Прямое соединение") {
            RouteDiagnosticDisclosure(title: "Диагностика прямых маршрутов", expanded: $expanded)
            if expanded {
                Toggle("Использовать WebRTC", isOn: $webRTCEnabled)
                if YggPeerProbe.available {
                    Toggle("Использовать Yggdrasil", isOn: $enabled)
                }
                Picker("Приоритет прямого маршрута", selection: $priority) {
                    ForEach(YggMessages.Priority.allCases) { method in Text(method.label).tag(method.rawValue) }
                }.pickerStyle(.inline).disabled(!webRTCEnabled && !enabled)
                Text("Бездействие в WebRTC и Yggdrasil").font(.subheadline.weight(.semibold))
                Picker("Диалог закрыт у обоих", selection: $idleClosed) {
                    ForEach(DirectChatIdlePolicy.choices.filter { $0 <= idleOpen }, id: \.self) { Text("\($0) мин").tag($0) }
                }
                Picker("Диалог открыт хотя бы у одного", selection: $idleOpen) {
                    ForEach(DirectChatIdlePolicy.choices.filter { $0 >= idleClosed }, id: \.self) { Text("\($0) мин").tag($0) }
                }
                Text("Используется большее из двух значений собеседников. Служебные пакеты не сбрасывают таймер бездействия.")
                    .font(.footnote).foregroundStyle(colors.secondary)
                STUNDiagnosticRows()
                RouteDiagnosticDisclosure(title: "Диагностика Yggdrasil", expanded: $yggExpanded)
                if yggExpanded {
                    if YggPeerProbe.available {
                        Text("Узлы Yggdrasil").font(.subheadline.weight(.semibold))
                        LabeledContent("Состояние узла", value: enabled ? (ygg.nodeReady ? "Подключён" : "Ожидает подключения") : "Выключен")
                        if YggPeerProbe.publicPeers.contains(lastPublic) {
                            Text("Предпочтительный узел · \(display(lastPublic))")
                                .font(.caption.weight(.medium)).foregroundStyle(colors.accent)
                        }
                        ForEach(peers, id: \.self) { peer in
                            RouteDiagnosticResultRow(endpoint: display(peer), result: result(for: peer))
                        }
                        RouteDiagnosticCheckButton(title: "Проверить узлы Yggdrasil", checking: checking, action: checkPeers)
                        TextField("Свой узел Yggdrasil", text: $entered)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                            .disabled(checking)
                        Button("Сохранить узел") {
                            guard let normalized = YggPeerProbe.normalize(entered) else { return }
                            custom = normalized
                            entered = normalized
                            results.removeAll()
                        }
                        .disabled(checking || YggPeerProbe.normalize(entered) == nil || entered == custom)
                        if !custom.isEmpty {
                            Toggle("Свой узел в приоритете", isOn: $customFirst).disabled(checking)
                            Button("Удалить свой узел", role: .destructive) {
                                custom = ""; entered = ""; customFirst = false; results.removeAll()
                            }.disabled(checking)
                        }
                        Text("Проверяется время рукопожатия с узлами Yggdrasil.")
                            .font(.footnote).foregroundStyle(colors.secondary)
                    } else {
                        Text("Нативная библиотека Yggdrasil недоступна в этой сборке.")
                            .foregroundStyle(colors.secondary)
                    }
                }
                Text("Для личной переписки Yggdrasil и WebRTC используют общую очередь. При недоступности прямого маршрута применяется Яндекс Диск.")
                    .font(.footnote).foregroundStyle(colors.secondary)
            }
        }
        .onAppear { entered = custom }
        .onDisappear { task?.cancel(); task = nil; checking = false }
    }

    private func display(_ peer: String) -> String {
        peer.split(separator: "?").first.map(String.init) ?? peer
    }

    private func result(for peer: String) -> STUNDiagnostics.Result {
        guard let elapsed = results[peer] else { return .checking }
        return elapsed >= 0 ? .success(Int(elapsed)) : .unavailable
    }

    private func checkPeers() {
        guard !checking else { return }
        checking = true
        results.removeAll()
        let snapshot = peers
        task = Task { @MainActor in
            await withTaskGroup(of: (String, Int64).self) { group in
                for peer in snapshot { group.addTask { (peer, await YggPeerProbe.check(peer)) } }
                for await (peer, result) in group {
                    guard !Task.isCancelled else { continue }
                    results[peer] = result
                }
            }
            guard !Task.isCancelled else { return }
            if let best = YggPeerProbe.publicPeers.filter({ (results[$0] ?? -1) >= 0 })
                .min(by: { (results[$0] ?? .max) < (results[$1] ?? .max) }) { lastPublic = best }
            checking = false
            task = nil
        }
    }
}

@MainActor private enum VPNNoticeHistory {
    static var shown = Set<String>()
}

struct VPNNotice: View {
    @ObservedObject var network: NetworkDiagnostics
    var calling = false
    @AppStorage("warnActiveVPN") private var enabled = true
    let noticeID: String
    @State private var shown = false
    @State private var seconds = 0
    private var colors = OceanColors()

    init(network: NetworkDiagnostics, calling: Bool = false, noticeID: String = "") {
        self.network = network
        self.calling = calling
        self.noticeID = noticeID
    }

    var body: some View {
        VStack {
            if seconds > 0 && enabled && network.vpnDetected {
                HStack(spacing: 10) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Включён VPN").font(.subheadline.bold())
                        Text(calling ? "Возможны проблемы с соединением" : "Доставка сообщений может работать нестабильно")
                            .font(.footnote).fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: 0)
                    Text("\(seconds)").monospacedDigit()
                    Button { seconds = 0 } label: {
                        Image(systemName: "xmark").font(.body.bold()).frame(width: 36, height: 36)
                            .background(colors.accent.opacity(0.25), in: Circle()).frame(width: 44, height: 44)
                    }.accessibilityLabel("Закрыть")
                }
                .padding(12).foregroundStyle(colors.foreground)
                .background {
                    RoundedRectangle(cornerRadius: 20).fill(.regularMaterial)
                        .overlay(colors.surface.opacity(0.65), in: RoundedRectangle(cornerRadius: 20))
                }
                .clipShape(RoundedRectangle(cornerRadius: 20))
                .padding(.horizontal, 12).frame(maxWidth: 480)
                .transition(.move(edge: .top).combined(with: .opacity))
            }
        }
        .animation(.easeOut(duration: 0.2), value: seconds > 0)
        .task(id: enabled && network.vpnDetected) {
            guard enabled && network.vpnDetected, !shown, !VPNNoticeHistory.shown.contains(noticeID) else { seconds = 0; return }
            shown = true
            if !noticeID.isEmpty { VPNNoticeHistory.shown.insert(noticeID) }
            seconds = 5
            while seconds > 0 {
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
                seconds = max(0, seconds - 1)
            }
        }
    }
}
