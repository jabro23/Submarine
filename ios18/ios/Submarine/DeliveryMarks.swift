import SwiftUI

enum DeliveryStyle: String, CaseIterable, Identifiable {
    case text, bubbles, checks
    var id: String { rawValue }

    var label: String {
        switch self {
        case .text: "Текст"
        case .bubbles: "Пузырьки"
        case .checks: "Галочки"
        }
    }
}

enum DeliveryStage: CaseIterable, Identifiable {
    case queued, directSending, diskSending, partial, uploaded, delivered, read
    var id: Self { self }

    var label: String {
        switch self {
        case .queued: "В очереди"
        case .directSending: "Через WebRTC"
        case .diskSending: "Отправляется через Диск"
        case .partial: "Частично доставлено"
        case .uploaded: "На Диске"
        case .delivered: "Доставлено"
        case .read: "Прочитано"
        }
    }

    var explanation: String {
        switch self {
        case .queued: "Сообщение сохранено на устройстве и ждёт отправки."
        case .directSending: "Сообщение передаётся по прямому соединению."
        case .diskSending: "Приложение загружает зашифрованное сообщение на Яндекс Диск."
        case .partial: "Часть участников получила сообщение. Ожидаем остальных."
        case .uploaded: "Диск принял сообщение. Подтверждение от собеседника ещё не получено."
        case .delivered: "Приложение собеседника сохранило сообщение и подтвердило доставку."
        case .read: "Приложение собеседника подтвердило прочтение."
        }
    }

    var inTransit: Bool { self == .directSending || self == .diskSending }
}

struct DeliveryMark: View {
    private var colors = OceanColors()
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let stage: DeliveryStage
    let style: DeliveryStyle
    let showDirect: Bool
    var directRoute: Bool

    init(stage: DeliveryStage, style: DeliveryStyle, showDirect: Bool, directRoute: Bool = false) {
        self.stage = stage
        self.style = style
        self.showDirect = showDirect
        self.directRoute = directRoute
    }

    var body: some View {
        Group {
            switch style {
            case .text:
                Text(stage.label).lineLimit(1)
            case .bubbles:
                if (stage.inTransit || stage == .queued) && !reduceMotion {
                    TimelineView(.animation(minimumInterval: 1.0 / 20)) { time in
                        bubble.opacity(0.675 + 0.325 * cos(time.date.timeIntervalSinceReferenceDate * .pi))
                    }
                } else { bubble }
            case .checks:
                if stage == .delivered || stage == .read {
                    Canvas { canvas, size in
                        let mark = Path { path in
                            path.move(to: CGPoint(x: 1, y: 7))
                            path.addLine(to: CGPoint(x: 4.5, y: 10.5))
                            path.addLine(to: CGPoint(x: 11, y: 4))
                            path.move(to: CGPoint(x: 8, y: 9))
                            path.addLine(to: CGPoint(x: 9.5, y: 10.5))
                            path.addLine(to: CGPoint(x: 16, y: 4))
                        }
                        canvas.stroke(mark, with: .color(stage == .read ? ink : colors.secondary),
                                      style: StrokeStyle(lineWidth: 1.4, lineCap: .round, lineJoin: .round))
                    }
                    .frame(width: 17, height: 14)
                } else {
                    Image(systemName: (stage == .uploaded || stage == .partial) ? "checkmark"
                          : stage == .directSending && showDirect ? "globe" : "clock")
                        .foregroundStyle(stage.inTransit ? ink : colors.secondary)
                }
            }
        }
        .accessibilityLabel(directRoute && showDirect ? "\(stage.label), напрямую" : stage.label)
    }

    private var bubble: some View { Circle().fill(ink).frame(width: 9, height: 9) }

    private var ink: Color {
        switch stage {
        case .queued: Color.gray
        case .directSending: Color(rgb: 0x29B6F6)
        case .diskSending, .partial, .uploaded: Color(rgb: 0xD69C22)
        case .delivered: colors.scheme == .light ? Color(rgb: 0x7947D0) : Color(rgb: 0xB793F6)
        case .read: Color(rgb: 0x269B53)
        }
    }
}

struct YggdrasilRouteIcon: View {
    let size: CGFloat

    var body: some View {
        Image("YggdrasilRoute").resizable().scaledToFit()
            .frame(width: size * 2.85, height: size * 2.85)
            .frame(width: size, height: size)
            .clipped()
    }
}

enum MessageTransportIndicator: String, CaseIterable, View {
    case direct, yggdrasil, disk

    init?(route: String) {
        switch route {
        case "webrtc", "lan": self = .direct
        case "disk": self = .disk
        case "yggdrasil": self = .yggdrasil
        default: return nil
        }
    }

    static func established(webRTC: Bool, yggdrasil: Bool, preferYggdrasil: Bool) -> Self? {
        if yggdrasil && (preferYggdrasil || !webRTC) { return .yggdrasil }
        return webRTC ? .direct : nil
    }

    var title: String {
        switch self {
        case .direct: "Напрямую через WebRTC"
        case .yggdrasil: "Через Yggdrasil"
        case .disk: "через Яндекс Диск"
        }
    }

    var body: some View {
        Group {
            switch self {
            case .direct:
                Image(systemName: "globe").font(.system(size: 14, weight: .medium))
            case .yggdrasil:
                YggdrasilRouteIcon(size: 14)
            case .disk:
                Text("Я").font(.system(size: 10, weight: .bold)).foregroundStyle(.white)
                    .frame(width: 14, height: 14)
                    .background(Color(red: 0xD9 / 255.0, green: 0x36 / 255.0, blue: 0x26 / 255.0), in: Circle())
            }
        }
        .accessibilityLabel(title)
    }
}

struct DeliverySettings: View {
    @AppStorage("deliveryStyle") private var style = DeliveryStyle.bubbles.rawValue
    @AppStorage("showDirectDelivery") private var direct = true

    var body: some View {
        SettingsChoices("Отметки доставки сообщений", selection: $style) {
            ForEach(DeliveryStyle.allCases) { Text($0.label).tag($0.rawValue) }
        }
        Section {
            Toggle("Показывать транспорт сообщений", isOn: $direct)
            if direct {
                ForEach(MessageTransportIndicator.allCases, id: \.self) { indicator in
                    HStack(spacing: 10) {
                        indicator.accessibilityHidden(true)
                        Text(indicator.title)
                    }
                }
            }
            ForEach(DeliveryStage.allCases) { stage in
                HStack(alignment: .firstTextBaseline, spacing: 10) {
                    DeliveryMark(stage: stage, style: DeliveryStyle(rawValue: style) ?? .bubbles,
                                 showDirect: direct).accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 4) {
                        if style != DeliveryStyle.text.rawValue { Text(stage.label) }
                        Text(stage.explanation).font(.footnote).foregroundStyle(.secondary)
                    }
                }
            }
        }
    }
}

struct ContactPresenceMark: View {
    @AppStorage("showContactPresence") private var show = true
    let lastSeen: Date?
    var lastActivity: Date? = nil
    var showsLabel = false
    var route: MessageTransportIndicator?
    var connectedCall: Bool
    private var colors: OceanColors
    private let directColor = Color(red: 0x29 / 255.0, green: 0xB6 / 255.0, blue: 0xF6 / 255.0)

    init(lastSeen: Date?, lastActivity: Date? = nil, showsLabel: Bool = false,
         route: MessageTransportIndicator? = nil, connectedCall: Bool = false) {
        self.lastSeen = lastSeen
        self.lastActivity = lastActivity
        self.showsLabel = showsLabel
        self.route = route
        self.connectedCall = connectedCall
        self.colors = OceanColors()
    }

    var body: some View {
        if show || route != nil || connectedCall {
            TimelineView(.periodic(from: .now, by: 5)) { time in
                let online = connectedCall || route != nil || (lastSeen.map { (0...180).contains(time.date.timeIntervalSince($0)) } ?? false)
                if showsLabel {
                    Text(label(now: time.date, online: online))
                        .font(.caption2).foregroundStyle(route != nil ? directColor : online ? .green : Color.secondary)
                        .lineLimit(1)
                } else {
                    let activity = lastActivity ?? lastSeen ?? .distantPast
                    let age = max(0, time.date.timeIntervalSince(activity))
                    let mark = badge(age: age)
                    Circle().fill(mark.0)
                        .frame(width: 14, height: 14)
                        .overlay { Circle().strokeBorder(colors.raised, lineWidth: 1) }
                        .animation(.easeInOut(duration: 0.6), value: mark.0)
                        .offset(x: 3, y: 3)
                        .accessibilityLabel(mark.1)
                }
            }
        }
    }

    private func badge(age: TimeInterval) -> (Color, String) {
        if let route {
            return (directColor, route.title)
        }
        if connectedCall || age < 300 {
            return (Color(red: 0x38 / 255.0, green: 0xB8 / 255.0, blue: 0x6D / 255.0),
                    "Активность за последние 5 минут")
        }
        if age < 900 {
            return (Color(red: 0xE3 / 255.0, green: 0xAF / 255.0, blue: 0x39 / 255.0),
                    "Активность за последние 15 минут")
        }
        return (Color(red: 0x87 / 255.0, green: 0x90 / 255.0, blue: 0x99 / 255.0), "Нет недавней активности")
    }

    private func label(now: Date, online: Bool) -> String {
        if online { return "В сети" }
        guard let lastSeen, lastSeen <= now else { return "Нет недавней активности" }
        let rounded = Date(timeIntervalSince1970: (lastSeen.timeIntervalSince1970 / 300).rounded(.down) * 300)
        let calendar = Calendar.current
        let date: String
        if calendar.isDate(lastSeen, inSameDayAs: now) { date = "сегодня" }
        else if let yesterday = calendar.date(byAdding: .day, value: -1, to: now),
                calendar.isDate(lastSeen, inSameDayAs: yesterday) { date = "вчера" }
        else {
            let sameYear = calendar.isDate(lastSeen, equalTo: now, toGranularity: .year)
            date = lastSeen.formatted(sameYear ? .dateTime.day().month(.wide) : .dateTime.day().month(.wide).year())
        }
        return "Был(а) \(date) в ~ \(rounded.formatted(date: .omitted, time: .shortened))"
    }
}

struct HistoryRouteMarks: View {
    let routes: [String]

    var body: some View {
        let icons = routes.compactMap(MessageTransportIndicator.init(route:))
        HStack(spacing: 3) {
            ForEach(MessageTransportIndicator.ordered(icons), id: \.self) { icon in
                icon.frame(width: 14, height: 14)
            }
        }
    }
}

extension MessageTransportIndicator {
    static func ordered(_ items: [Self]) -> [Self] {
        var result: [Self] = []
        for item in items where !result.contains(item) { result.append(item) }
        return result
    }
}

struct GroupConnectionRing: View {
    let peers: Set<String>
    @ObservedObject var direct: DirectMessages
    @ObservedObject var ygg: YggMessages

    var body: some View {
        ConnectionAttemptRing(active: peers.contains { peer in
            let route = direct.routes[peer]
            return !ygg.activePeers.contains(peer) && route != .connected
                && (ygg.probing.contains(peer) || route == .checking || route == .negotiating)
        }, clearsActivity: false)
    }
}

struct ConnectionAttemptRing: View {
    let active: Bool
    var clearsActivity = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var phase

    var body: some View {
        ZStack {
            if active && phase == .active {
                TimelineView(.animation(minimumInterval: 1 / 30, paused: reduceMotion)) { tick in
                    Canvas { canvas, size in
                        let center = CGPoint(x: size.width / 2, y: size.height / 2)
                        let radius = min(size.width, size.height) / 2 - 1.75
                        let angle = reduceMotion ? 0 : tick.date.timeIntervalSinceReferenceDate / 1.05 * 360
                        if clearsActivity {
                            var mask = Path(CGRect(origin: .zero, size: size))
                            mask.addEllipse(in: CGRect(x: size.width - 13, y: size.height - 13, width: 20, height: 20))
                            canvas.clip(to: mask, style: FillStyle(eoFill: true))
                        }
                        var arc = Path()
                        arc.addArc(center: center, radius: radius, startAngle: .degrees(angle),
                                   endAngle: .degrees(angle + 245), clockwise: false)
                        canvas.stroke(arc, with: .color(.cyan), style: StrokeStyle(lineWidth: 1.5, lineCap: .round))
                    }
                }.transition(.opacity)
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: active)
        .allowsHitTesting(false).accessibilityHidden(true)
    }
}

struct MessageTextWithReactions: View {
    let text: Text
    let emoji: [String]
    let tint: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            text
            if !emoji.isEmpty {
                HistoryReactions(emoji: emoji, tint: tint, separate: false)
            }
        }
    }
}

private struct AlbumPhotoHeart: Shape {
    func path(in rect: CGRect) -> Path {
        var path = Path()
        path.move(to: CGPoint(x: 12, y: 22))
        path.addCurve(to: CGPoint(x: 1, y: 8), control1: CGPoint(x: 9, y: 19), control2: CGPoint(x: 1, y: 14))
        path.addCurve(to: CGPoint(x: 12, y: 5), control1: CGPoint(x: 1, y: 1), control2: CGPoint(x: 9, y: 0))
        path.addCurve(to: CGPoint(x: 23, y: 8), control1: CGPoint(x: 15, y: 0), control2: CGPoint(x: 23, y: 1))
        path.addCurve(to: CGPoint(x: 12, y: 22), control1: CGPoint(x: 23, y: 14), control2: CGPoint(x: 15, y: 19))
        path.closeSubpath()
        return path.applying(CGAffineTransform(translationX: rect.minX, y: rect.minY)
            .scaledBy(x: rect.width / 24, y: rect.height / 24))
    }
}

struct ReplyReactionBounds: PreferenceKey {
    static var defaultValue: [CGRect] { [] }
    static func reduce(value: inout [CGRect], nextValue: () -> [CGRect]) { value.append(contentsOf: nextValue()) }
}

struct HistoryReactions: View {
    let emoji: [String]
    let tint: Color
    var separate: Bool
    var individualPhoto = false
    var participants: [String: [String]] = [:]
    var inAlbumFooter = false
    var toggle: ((String) -> Void)?
    @State private var selectedMark = ""
    @State private var showParticipants = false
    @State private var measuredHeight: CGFloat = 0
    @AppStorage("largeReactions") private var large = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ScaledMetric(relativeTo: .caption) private var size = 15.0

    var body: some View {
        let counts = Dictionary(grouping: emoji, by: { $0 })
        let marks = HStack(spacing: 5) {
            ForEach(counts.keys.sorted(), id: \.self) { mark in
                let count = counts[mark, default: []].count
                let photoHeart = individualPhoto && mark == "❤️"
                HStack(spacing: 3) {
                    if photoHeart {
                        let heart = AlbumPhotoHeart()
                        heart.stroke(Color(red: 48 / 255, green: 21 / 255, blue: 33 / 255).opacity(0.8),
                                     style: StrokeStyle(lineWidth: 2, lineJoin: .round))
                            .shadow(color: .black.opacity(0.6), radius: 1.5, x: 0, y: 1)
                            .overlay { heart.fill(Color(red: 240 / 255, green: 68 / 255, blue: 85 / 255)) }
                            .frame(width: large ? 23 : 19, height: large ? 23 : 19)
                            .offset(x: count == 1 ? 2 : 0)
                            .accessibilityLabel("❤️")
                    } else {
                        Text(mark).font(.system(size: size * (large ? 1.2 : 1)))
                    }
                    if count > 1 {
                        Text(String(count)).font(.caption2.weight(.semibold))
                            .shadow(color: photoHeart ? .black.opacity(0.9) : .clear, radius: 1, y: 1)
                    }
                }
                .padding(.horizontal, 7).padding(.vertical, 3)
                .background(photoHeart ? Color.clear : tint, in: Capsule())
                .contentShape(Capsule())
                .onTapGesture { toggle?(mark) }
                .onLongPressGesture {
                    guard participants[mark]?.isEmpty == false else { return }
                    selectedMark = mark
                    showParticipants = true
                }
                .transition(.scale(scale: 0.7).combined(with: .opacity))
            }
        }
        let markHeight = max(size * (large ? 1.2 : 1) * 1.3, individualPhoto ? (large ? 23 : 19) : 0) + 7
        let targetHeight = emoji.isEmpty ? 0 : max(measuredHeight, markHeight + (separate ? 3 : 0))
        return ViewThatFits(in: .horizontal) {
            marks.fixedSize(horizontal: true, vertical: true)
            ScrollView(.horizontal) {
                marks.fixedSize(horizontal: true, vertical: true)
            }
            .scrollIndicators(.hidden)
            .horizontalScrollFade()
            .frame(height: markHeight)
        }
        .padding(.top, separate ? 3 : 0)
        .fixedSize(horizontal: false, vertical: true)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height in
            if height > 0 { measuredHeight = height }
        }
        .frame(height: inAlbumFooter ? nil : targetHeight, alignment: .top)
        .clipShape(Rectangle().inset(by: individualPhoto && counts["❤️"] != nil ? -4 : 0))
        .opacity(emoji.isEmpty ? 0 : 1)
        .background {
            if !emoji.isEmpty {
                GeometryReader { proxy in
                    Color.clear.preference(key: ReplyReactionBounds.self,
                                           value: [proxy.frame(in: .named("replySwipe"))])
                }
            }
        }
        .allowsHitTesting(!emoji.isEmpty)
        .accessibilityHidden(emoji.isEmpty)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: emoji)
        .animation(reduceMotion || inAlbumFooter ? nil : .easeInOut(duration: 0.24), value: measuredHeight)
        .sheet(isPresented: $showParticipants) {
            NavigationStack {
                let names = participants[selectedMark] ?? []
                List(names.indices, id: \.self) { index in Text(names[index]) }
                    .navigationTitle(selectedMark)
                    .toolbar { Button("Готово") { showParticipants = false } }
            }.presentationDetents([.medium])
        }
    }
}

struct ReactionChoice: View {
    let emoji: String
    @AppStorage("largeReactions") private var large = false
    @ScaledMetric(relativeTo: .title2) private var size = 28.0

    var body: some View {
        Text(emoji).font(.system(size: size * (large ? 1.25 : 1)))
            .frame(minWidth: 44, minHeight: 44)
    }
}
