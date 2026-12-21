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
    case queued, directSending, diskSending, uploaded, delivered, read
    var id: Self { self }

    var label: String {
        switch self {
        case .queued: "В очереди"
        case .directSending: "Через WebRTC"
        case .diskSending: "Отправляется через Диск"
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
                if stage.inTransit && !reduceMotion {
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
                        canvas.stroke(mark, with: .color(stage == .read || (directRoute && showDirect) ? ink : colors.secondary),
                                      style: StrokeStyle(lineWidth: 1.4, lineCap: .round, lineJoin: .round))
                    }
                    .frame(width: 17, height: 14)
                } else {
                    Image(systemName: stage == .uploaded ? "checkmark"
                          : stage == .directSending && showDirect ? "globe" : "clock")
                        .foregroundStyle(stage.inTransit ? ink : colors.secondary)
                }
            }
        }
        .accessibilityLabel(directRoute && showDirect ? "\(stage.label), напрямую" : stage.label)
    }

    private var bubble: some View { Circle().fill(ink).frame(width: 9, height: 9) }

    private var ink: Color {
        if showDirect && directRoute && stage == .delivered { return Color(red: 0.16, green: 0.71, blue: 0.96) }
        return switch stage {
        case .queued: .gray
        case .directSending: showDirect ? Color(red: 0.16, green: 0.71, blue: 0.96) : colors.secondary
        case .diskSending, .uploaded: Color(red: 0.84, green: 0.61, blue: 0.13)
        case .delivered: colors.scheme == .light ? Color(red: 0.47, green: 0.28, blue: 0.82)
            : Color(red: 0.72, green: 0.58, blue: 0.96)
        case .read: Color(red: 0.15, green: 0.61, blue: 0.33)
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
