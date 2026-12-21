import Foundation
import Network
import SwiftUI

enum STUNProbe {
    static func normalize(_ value: String) -> String? {
        let input = value.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let endpoint = input.hasPrefix("stun:") ? String(input.dropFirst(5)) : input
        let parts = endpoint.split(separator: ":", omittingEmptySubsequences: false)
        guard (1...2).contains(parts.count), let host = parts.first, (1...253).contains(host.utf8.count),
              let port = UInt16(parts.count == 2 ? String(parts[1]) : "3478"), port > 0 else { return nil }
        let labelPattern = #"\A[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\z"#
        guard host.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({
            $0.range(of: labelPattern, options: .regularExpression) != nil
        }) else { return nil }
        return "stun:\(host):\(port)"
    }

    static func validReply(_ bytes: Data, transaction: [UInt8]) -> Bool {
        guard bytes.count >= 20, bytes.count.isMultiple(of: 4), transaction.count == 12 else { return false }
        let packet = [UInt8](bytes)
        return packet[0...1].elementsEqual([1, 1])
            && Int(packet[2]) * 256 + Int(packet[3]) == packet.count - 20
            && packet[4...7].elementsEqual([0x21, 0x12, 0xA4, 0x42])
            && packet[8...19].elementsEqual(transaction)
    }

    static func latency(_ url: String) async -> Int? {
        guard let normalized = normalize(url) else { return nil }
        let address = normalized.dropFirst(5).split(separator: ":")
        guard let port = UInt16(address[1]).flatMap(NWEndpoint.Port.init(rawValue:)) else { return nil }
        let connection = NWConnection(host: NWEndpoint.Host(String(address[0])), port: port, using: .udp)
        let queue = DispatchQueue(label: "app.submarine.stun")
        let transaction = (0..<12).map { _ in UInt8.random(in: .min ... .max) }
        let request = Data([0, 1, 0, 0, 0x21, 0x12, 0xA4, 0x42] + transaction)
        let answers = AsyncStream<Int>(bufferingPolicy: .bufferingNewest(1)) { output in
            output.onTermination = { _ in
                connection.stateUpdateHandler = nil
                connection.cancel()
            }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    connection.stateUpdateHandler = nil
                    let start = DispatchTime.now()
                    connection.send(content: request, completion: .contentProcessed { error in
                        guard error == nil else { output.finish(); return }
                        connection.receiveMessage { data, _, _, _ in
                            if let data, validReply(data, transaction: transaction) {
                                let elapsed = DispatchTime.now().uptimeNanoseconds - start.uptimeNanoseconds
                                output.yield(max(1, Int(elapsed / 1_000_000)))
                            }
                            output.finish()
                        }
                    })
                case .failed, .cancelled: output.finish()
                default: break
                }
            }
            queue.asyncAfter(deadline: .now() + .milliseconds(2400)) { output.finish() }
            connection.start(queue: queue)
        }
        for await value in answers { return value }
        return nil
    }
}

@MainActor
final class STUNDiagnostics: ObservableObject {
    static let shared = STUNDiagnostics()

    enum Result {
        case checking, success(Int), unavailable

        var label: String {
            switch self {
            case .checking: "—"
            case .success(let ms): "\(ms) мс"
            case .unavailable: "Нет ответа"
            }
        }

        var color: Color? {
            switch self {
            case .checking: nil
            case .success: Color(rgb: 0x35B87C)
            case .unavailable: Color(rgb: 0xE25260)
            }
        }
    }

    @Published private(set) var results: [String: Result] = [:]
    @Published private(set) var running = false
    @Published var customFirst = UserDefaults.standard.bool(forKey: "stunCustomFirst") {
        didSet { UserDefaults.standard.set(customFirst, forKey: "stunCustomFirst") }
    }
    @Published private(set) var custom = UserDefaults.standard.string(forKey: "stunCustomServer").flatMap(STUNProbe.normalize)
    @Published private(set) var preferred = UserDefaults.standard.string(forKey: "stunPreferredPublic")
    private var measured = [String: Int]()
    private var measuredAt: ContinuousClock.Instant?
    private var task: Task<Void, Never>?

    func ordered(remoteSDP: String? = nil) -> [String] {
        let publicServers = CallICEPolicy.stunServers(remoteSDP: remoteSDP)
        let fresh = measuredAt.map { $0.duration(to: .now) < .seconds(900) } ?? false
        let sorted = publicServers.enumerated().sorted { lhs, rhs in
            let left = fresh ? measured[lhs.element] ?? Int.max : Int.max
            let right = fresh ? measured[rhs.element] ?? Int.max : Int.max
            if left != right { return left < right }
            if (lhs.element == preferred) != (rhs.element == preferred) { return lhs.element == preferred }
            return lhs.offset < rhs.offset
        }.map(\.element)
        guard let custom, !sorted.contains(custom) else { return sorted }
        return customFirst ? [custom] + sorted : sorted + [custom]
    }

    func customCandidate(_ input: String) -> String? {
        guard let normalized = STUNProbe.normalize(input),
              !CallICEPolicy.stunServers(remoteSDP: nil).contains(normalized) else { return nil }
        return normalized
    }

    func setCustom(_ url: String?) {
        guard !running else { return }
        if let custom { results.removeValue(forKey: custom) }
        custom = url.flatMap(customCandidate)
        UserDefaults.standard.set(custom, forKey: "stunCustomServer")
        if custom == nil { customFirst = false }
    }

    func check() {
        guard !running else { return }
        let urls = ordered()
        results = Dictionary(uniqueKeysWithValues: urls.map { ($0, .checking) })
        running = true
        task = Task {
            await withTaskGroup(of: (String, Int?).self) { group in
                for url in urls { group.addTask { (url, await STUNProbe.latency(url)) } }
                var speeds = [String: Int]()
                let publicServers = CallICEPolicy.stunServers(remoteSDP: nil)
                for await (url, latency) in group {
                    results[url] = latency.map(Result.success) ?? .unavailable
                    if let latency, publicServers.contains(url) { speeds[url] = latency }
                }
                measuredAt = .now
                measured = speeds
                if let fastest = publicServers.sorted(by: { (speeds[$0] ?? .max) < (speeds[$1] ?? .max) }).first,
                   speeds[fastest] != nil {
                    preferred = fastest
                    UserDefaults.standard.set(fastest, forKey: "stunPreferredPublic")
                }
            }
            running = false
            task = nil
        }
    }
}

struct RouteDiagnosticDisclosure: View {
    let title: String
    @Binding var expanded: Bool
    var reveal: () -> Void = {}
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    init(title: String, expanded: Binding<Bool>, reveal: @escaping () -> Void = {}) {
        self.title = title
        _expanded = expanded
        self.reveal = reveal
    }

    var body: some View {
        Button {
            let opening = !expanded
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.26), completionCriteria: .removed) {
                expanded = opening
            } completion: {
                if opening && expanded { reveal() }
            }
        } label: {
            HStack {
                Label(title, systemImage: "network")
                Spacer()
                Image(systemName: expanded ? "chevron.up" : "chevron.down")
                    .accessibilityHidden(true)
            }
        }
        .accessibilityValue(expanded ? "Развёрнуто" : "Свёрнуто")
    }
}

struct RouteDiagnosticResultRow: View {
    let endpoint: String
    let result: STUNDiagnostics.Result
    private let colors = OceanColors()

    var body: some View {
        HStack(spacing: 8) {
            Circle().fill(result.color ?? colors.border)
                .frame(width: 10, height: 10)
                .accessibilityHidden(true)
            Text(endpoint)
                .font(.subheadline)
                .frame(maxWidth: .infinity, alignment: .leading)
            Text(result.label)
                .font(.footnote.monospacedDigit())
                .foregroundStyle(colors.secondary)
                .fixedSize()
        }
        .accessibilityElement(children: .combine)
    }
}

struct RouteDiagnosticCheckButton: View {
    let title: String
    let checking: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            if checking { ProgressView("Проверяем…") }
            else { Label(title, systemImage: "arrow.clockwise") }
        }
        .disabled(checking)
    }
}

struct STUNDiagnosticRows: View {
    var reveal: () -> Void = {}
    var scrollAnchor: String? = nil
    @ObservedObject private var diagnostics = STUNDiagnostics.shared
    @State private var expanded = false
    @State private var input = ""
    private var colors = OceanColors()

    init(reveal: @escaping () -> Void = {}, scrollAnchor: String? = nil) {
        self.reveal = reveal
        self.scrollAnchor = scrollAnchor
        _input = State(initialValue: STUNDiagnostics.shared.custom ?? "")
    }

    var body: some View {
        Group {
            RouteDiagnosticDisclosure(title: "Диагностика WebRTC", expanded: $expanded, reveal: reveal)
            if expanded {
                Text("Серверы STUN").font(.subheadline.weight(.semibold))
                if let preferred = diagnostics.preferred {
                    Text("Предпочтительный сервер · \(display(preferred))")
                        .font(.caption.weight(.medium)).foregroundStyle(colors.accent)
                }
                ForEach(diagnostics.ordered(), id: \.self) { url in
                    RouteDiagnosticResultRow(endpoint: display(url), result: diagnostics.results[url] ?? .checking)
                }
                RouteDiagnosticCheckButton(title: "Проверить серверы STUN", checking: diagnostics.running, action: diagnostics.check)
                let valid = diagnostics.customCandidate(input)
                TextField("Свой STUN-сервер", text: $input)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .disabled(diagnostics.running)
                Button("Сохранить сервер") {
                    diagnostics.setCustom(valid)
                    input = diagnostics.custom ?? ""
                }
                .disabled(valid == nil || valid == diagnostics.custom || diagnostics.running)
                if diagnostics.custom != nil {
                    Toggle("Свой сервер в приоритете", isOn: $diagnostics.customFirst).disabled(diagnostics.running)
                    Button("Удалить свой сервер", role: .destructive) {
                        diagnostics.setCustom(nil)
                        input = ""
                    }.disabled(diagnostics.running)
                }
                Text("Проверяется отклик STUN по UDP. Время соединения с собеседником может отличаться.")
                    .font(.footnote).foregroundStyle(colors.secondary)
                    .id(scrollAnchor ?? "stun-diagnostics-description")
            }
        }
        .onChange(of: diagnostics.custom) { _, value in input = value ?? "" }
    }

    private func display(_ url: String) -> String { String(url.dropFirst(5)) }
}
