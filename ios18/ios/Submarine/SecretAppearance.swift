import SwiftUI

enum WordmarkEffect: String, CaseIterable, Identifiable {
    case plain, gradient, solid

    var id: String { rawValue }

    var description: String {
        switch self {
        case .plain: "Без перелива"
        case .gradient: "Волна по буквам"
        case .solid: "Смена цвета всей надписи"
        }
    }
}

struct AnimatedWordmark: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("wordmarkEffect") private var effect = WordmarkEffect.plain.rawValue
    @AppStorage("wordmarkSeconds") private var seconds = 8.0
    let access: ServiceAccess?
    private var colors = OceanColors()
    private let font = Font.system(size: 36, weight: .bold)

    init(access: ServiceAccess? = nil) { self.access = access }

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 0) {
            word
            if let access {
                let pulses = access == .diskOnly && !reduceMotion
                TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !pulses)) { context in
                    let phase = context.date.timeIntervalSinceReferenceDate * .pi / 1.1
                    Text(".").font(font).tracking(-1.6)
                        .foregroundStyle(dotColor(access))
                        .opacity(pulses ? 0.575 + 0.425 * cos(phase) : 1)
                        .animation(.easeInOut(duration: 0.35), value: access)
                }
                .fixedSize()
                .accessibilityHidden(true)
            }
        }
        .lineLimit(1)
        .minimumScaleFactor(0.6)
    }

    private var word: some View {
        let type = WordmarkEffect(rawValue: effect) ?? .plain
        let label = Text("submarine").font(font).tracking(-1.6)
        return Group {
            if type == .plain || reduceMotion {
                label
            } else {
                TimelineView(.animation(minimumInterval: 1.0 / 30)) { context in
                    let phase = context.date.timeIntervalSinceReferenceDate / max(seconds, 2)
                    if type == .solid {
                        label.foregroundStyle(hue(phase))
                    } else {
                        label.foregroundStyle(LinearGradient(
                            colors: [hue(phase), hue(phase + 0.1), hue(phase + 0.24)],
                            startPoint: .leading, endPoint: .trailing))
                    }
                }
            }
        }
    }

    private func dotColor(_ access: ServiceAccess) -> Color {
        switch access {
        case .checking: colors.secondary
        case .google: Color(red: 0x56 / 255.0, green: 0xC9 / 255.0, blue: 0x8B / 255.0)
        case .diskOnly: Color(red: 1, green: 0xB3 / 255.0, blue: 0x47 / 255.0)
        case .unreachable: Color(red: 0xEF / 255.0, green: 0x6B / 255.0, blue: 0x73 / 255.0)
        }
    }

    private func hue(_ phase: Double) -> Color {
        Color(hue: phase - floor(phase), saturation: 0.55, brightness: colors.scheme == .dark ? 0.99 : 0.64)
    }
}

struct SecretAppearanceSettings: View {
    @AppStorage("secretAppearance") private var enabled = false
    @AppStorage("wordmarkEffect") private var effect = WordmarkEffect.plain.rawValue
    @AppStorage("wordmarkSeconds") private var seconds = 8.0
    @AppStorage("secretNicknameColor") private var color = -1
    @AppStorage("secretNicknameMode") private var nicknameMode = WordmarkEffect.plain.rawValue
    @AppStorage("secretNicknameSeconds") private var nicknameSeconds = 8
    @AppStorage(NicknameAnnouncement.storageKey) private var published = ""
    @AppStorage(NicknameAnnouncement.ownerKey) private var publishedOwner = ""
    @AppStorage("profileName") private var profile = ""
    @AppStorage("profileAvatar") private var avatar: Data?
    @State private var draftColor = -1
    @State private var draftMode = WordmarkEffect.plain
    @State private var draftSeconds = 8
    @State private var feedback = ""
    private var colors = OceanColors()

    private let swatches: [(String, Int)] = [
        ("Бирюза", 0x328c81), ("Лазурь", 0x497ad0), ("Аметист", 0x9161c4),
        ("Роза", 0xc65480), ("Янтарь", 0xcb7132), ("Зелень", 0x539051)
    ]

    private var draft: NicknameAnnouncement {
        .init(revision: 1, rgb: draftColor, mode: draftMode.rawValue.uppercased(), seconds: draftSeconds)
    }

    private var ownName: String {
        profile.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Искатель" : profile
    }

    private var hasChanges: Bool {
        draftColor != color || draftMode.rawValue != nicknameMode || draftSeconds != nicknameSeconds
    }

    var body: some View {
        SettingsChoices("Секретное оформление · Перелив submarine", selection: $effect) {
            ForEach(WordmarkEffect.allCases) { mode in Text(mode.description).tag(mode.rawValue) }
        }
        Section {
            if effect != WordmarkEffect.plain.rawValue {
                LabeledContent("Длительность перелива", value: "\(Int(seconds)) с")
                Slider(value: $seconds, in: 2...20, step: 1) { Text("Длительность перелива") }
            }
            AnimatedWordmark()
        }
        Section("Предпросмотр ника") {
            HStack(spacing: 12) {
                if let avatar, let image = UIImage(data: avatar) {
                    Image(uiImage: image).resizable().scaledToFill()
                        .frame(width: 42, height: 42).clipShape(Circle())
                        .accessibilityHidden(true)
                }
                StyledNickname(text: ownName, appearance: draft, font: colors.font(.title2, weight: .semibold))
            }
            .padding(.vertical, 6)
        }
        SettingsChoices("Цвет моего ника", selection: $draftColor) {
            swatch("Цвет темы", value: -1).tag(-1)
            ForEach(swatches, id: \.1) { name, value in swatch(name, value: value).tag(value) }
        }
        Section {
            ColorPicker("Свой цвет", selection: Binding(
                get: { draftColor < 0 ? colors.accent : Color(rgb: UInt32(draftColor)) },
                set: { chosen in
                    var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0
                    if UIColor(chosen).getRed(&r, green: &g, blue: &b, alpha: nil) {
                        draftColor = (Int((r * 255).rounded()) << 16)
                            | (Int((g * 255).rounded()) << 8) | Int((b * 255).rounded())
                    }
                }
            ), supportsOpacity: false)
        }
        SettingsChoices("Перелив ника", selection: $draftMode) {
            Text("Без перелива").tag(WordmarkEffect.plain)
            Text("Волна по буквам").tag(WordmarkEffect.gradient)
            Text("Смена цвета всего имени").tag(WordmarkEffect.solid)
        }
        if draftMode != .plain {
            Section {
                LabeledContent("Длительность перелива ника", value: "\(draftSeconds) с")
                Slider(value: Binding(get: { Double(draftSeconds) }, set: { draftSeconds = Int($0) }),
                       in: 2...20, step: 1)
                    .accessibilityLabel("Длительность перелива ника")
            }
        }
        Section {
            Button("Сохранить оформление ника", systemImage: "checkmark", action: saveDraft)
                .buttonStyle(.bordered)
                .disabled(!hasChanges)
            Button("Опубликовать оформление ника", systemImage: "paperplane", action: publishDraft)
                .buttonStyle(OceanProminentActionStyle())
                .disabled(profile.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            if !feedback.isEmpty { Text(feedback).font(.footnote).foregroundStyle(colors.secondary) }
        }
        Section {
            Button("Вернуть обычное оформление", role: .destructive) {
                draftColor = -1
                draftMode = .plain
                draftSeconds = 8
                saveDraft()
                if !published.isEmpty { publishDraft() }
                effect = WordmarkEffect.plain.rawValue
                seconds = 8
                enabled = false
            }
        }
        .onAppear {
            draftColor = color
            draftMode = WordmarkEffect(rawValue: nicknameMode) ?? .plain
            draftSeconds = nicknameSeconds
        }
    }

    private func swatch(_ title: String, value: Int) -> some View {
        Label {
            Text(title)
        } icon: {
            Circle().fill(nicknameColor(value, fallback: colors.foreground, light: colors.scheme == .light))
                .frame(width: 22, height: 22)
        }
    }

    private func saveDraft() {
        color = draftColor
        nicknameMode = draftMode.rawValue
        nicknameSeconds = draftSeconds
        feedback = "Оформление сохранено на этом устройстве."
    }

    private func publishDraft() {
        guard let key = try? ProfileKey.load() else {
            feedback = "Не удалось открыть ключ профиля."
            return
        }
        saveDraft()
        let owner = Invitation.digest(key.publicKey.derRepresentation)
        let previous = publishedOwner == owner ? NicknameAnnouncement.parse(published)?.revision ?? 0 : 0
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let revision = max(now, min(previous + 1, Int64.max - 1))
        let announcement = NicknameAnnouncement(revision: revision, rgb: draft.rgb, mode: draft.mode, seconds: draft.seconds)
        publishedOwner = owner
        published = announcement.wireValue
        feedback = "Оформление будет отправлено контактам при следующей синхронизации."
    }
}

struct StyledNickname: View {
    let text: String
    let appearance: NicknameAnnouncement?
    let font: Font
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var colors = OceanColors()

    init(text: String, appearance: NicknameAnnouncement?, font: Font) {
        self.text = text
        self.appearance = appearance
        self.font = font
    }

    var body: some View {
        let label = Text(text).font(font)
        let rgb = appearance?.rgb ?? -1
        let base = nicknameColor(rgb, fallback: colors.foreground, light: colors.scheme == .light)
        if let appearance, appearance.mode != "PLAIN", !reduceMotion {
            TimelineView(.animation(minimumInterval: 1.0 / 24)) { timeline in
                let phase = timeline.date.timeIntervalSinceReferenceDate / Double(appearance.seconds)
                if appearance.mode == "SOLID" {
                    label.foregroundStyle(hue(rgb, at: phase))
                } else {
                    label.foregroundStyle(LinearGradient(
                        colors: [hue(rgb, at: phase), hue(rgb, at: phase + 0.14), hue(rgb, at: phase + 0.31)],
                        startPoint: .leading, endPoint: .trailing))
                }
            }
        } else {
            label.foregroundStyle(base)
        }
    }

    private func hue(_ rgb: Int, at phase: Double) -> Color {
        let base = rgb >= 0 ? Color(rgb: UInt32(rgb)) : colors.accent
        var h: CGFloat = 0, s: CGFloat = 0, b: CGFloat = 0
        UIColor(base).getHue(&h, saturation: &s, brightness: &b, alpha: nil)
        let value = h + phase
        return Color(hue: value - floor(value), saturation: max(0.55, s),
                     brightness: colors.scheme == .light ? min(0.59, b) : max(0.85, b))
    }
}

func nicknameColor(_ rgb: Int, fallback: Color, light: Bool) -> Color {
    guard rgb >= 0 else { return fallback }
    let source = [Double((rgb >> 16) & 255) / 255, Double((rgb >> 8) & 255) / 255, Double(rgb & 255) / 255]
    let mixed = source.map { light ? $0 * 0.67 : $0 * 0.74 + 0.26 }
    return Color(red: mixed[0], green: mixed[1], blue: mixed[2])
}

struct OceanAbout: View {
    @AppStorage("secretAppearance") private var enabled = false
    @AppStorage("wordmarkEffect") private var effect = WordmarkEffect.plain.rawValue
    @State private var taps = 0
    @State private var firstTap = 0.0
    @State private var lastTap = 0.0
    @State private var showSecret = false
    @State private var word = ""
    @State private var rejected = false

    var body: some View {
        OceanSettingsForm {
            Section {
                HStack(spacing: 16) {
                    SubmarineAppBadge(size: 58)
                    VStack(alignment: .leading) {
                        Text("Submarine").font(.title2.weight(.semibold))
                        Button("Версия \(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.3.91") · iOS 18+") { registerTap() }.buttonStyle(.plain)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            Section("Возможности") {
                LabeledContent("Обмен", value: "Яндекс Диск")
                LabeledContent("Приглашения", value: "v1, v2 и X-Wing v3")
                LabeledContent("Лицензия", value: "GPL-3.0")
                Link("Исходный проект", destination: URL(string: "https://github.com/jabro23/Submarine")!)
            }
        }
        .alert("Секретное слово", isPresented: $showSecret) {
            SecureField("Введите слово", text: $word)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            Button("Отмена", role: .cancel) { word = "" }
            Button("Открыть") { unlock() }
        }
        .alert("Попробуйте в другой раз", isPresented: $rejected) {
            Button("Закрыть", role: .cancel) {}
        }
    }

    private func registerTap() {
        let now = ProcessInfo.processInfo.systemUptime
        if taps == 0 || now - lastTap > 0.65 || now - firstTap > 3 {
            taps = 0
            firstTap = now
        }
        lastTap = now
        taps += 1
        if taps == 7 {
            taps = 0
            showSecret = true
        }
    }

    private var appearanceUnlockHash: String? {
        // Local builds may include an ignored configuration file. Published sources use the Info.plist default.
        if let url = Bundle.main.url(forResource: "LocalAppearance", withExtension: "plist",
                                     subdirectory: "FirebaseResources"),
           let data = try? Data(contentsOf: url),
           let values = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: String],
           let hash = values["AppearanceUnlockSHA256"] {
            return hash
        }
        return Bundle.main.object(forInfoDictionaryKey: "AppearanceUnlockSHA256") as? String
    }

    private func unlock() {
        let configured = appearanceUnlockHash
        let visible = Invitation.digest(Data(word.utf8))
        word = ""
        guard let configured, visible == configured else {
            rejected = true
            return
        }
        if !enabled {
            enabled = true
            effect = WordmarkEffect.gradient.rawValue
        }
    }
}
