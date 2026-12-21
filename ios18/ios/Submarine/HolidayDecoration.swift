import SwiftUI

enum HolidayMode: String, CaseIterable, Identifiable {
    case automatic, custom, off
    var id: String { rawValue }
    var label: String {
        switch self {
        case .automatic: "Авто"
        case .custom: "Вручную"
        case .off: "Выключено"
        }
    }

    var active: Bool {
        if self == .custom { return true }
        guard self == .automatic else { return false }
        let date = Calendar.current.dateComponents([.month, .day], from: .now)
        return date.month == 12 || date.month == 1 && (date.day ?? 0) <= 15
    }
}

enum GarlandStyle: String, CaseIterable, Identifiable {
    case warm, color, ice
    var id: String { rawValue }
    var label: String {
        switch self {
        case .warm: "Тёплые огни"
        case .color: "Цветные лампочки"
        case .ice: "Ледяные звёзды"
        }
    }
}

enum GarlandMotion: String, CaseIterable, Identifiable {
    case steady, glow, wave
    var id: String { rawValue }
    var label: String {
        switch self {
        case .steady: "Постоянный свет"
        case .glow: "Мягкое мерцание"
        case .wave: "Бегущая волна"
        }
    }
}

struct HolidayPreferences: DynamicProperty {
    @AppStorage("holidayMode") var modeValue = HolidayMode.automatic.rawValue
    @AppStorage("garlandStyle") var styleValue = GarlandStyle.warm.rawValue
    @AppStorage("garlandMotion") var motionValue = GarlandMotion.glow.rawValue
    @AppStorage("holidaySnow") var snow = true
    @AppStorage("holidayHat") var hat = true

    var mode: HolidayMode { HolidayMode(rawValue: modeValue) ?? .automatic }
    var style: GarlandStyle { mode == .automatic ? .color : GarlandStyle(rawValue: styleValue) ?? .warm }
    var motion: GarlandMotion { mode == .automatic ? .glow : GarlandMotion(rawValue: motionValue) ?? .glow }
    var showsHat: Bool { mode == .automatic || hat }
}

struct HolidaySettings: View {
    private var colors = OceanColors()
    private var holiday = HolidayPreferences()

    var body: some View {
        Section {
            SettingsChoices(nil, selection: holiday.$modeValue) {
                ForEach(HolidayMode.allCases) { Text($0.label).tag($0.rawValue) }
            }
            if holiday.mode != .off {
                Toggle("Снег в шапке главного экрана", isOn: holiday.$snow)
                VStack(spacing: 13) {
                    HolidayGarland(style: holiday.style, motion: holiday.motion)
                    StatusPorthole(access: .google, compact: true)
                        .frame(width: 61, height: 61)
                        .modifier(FestivePortholeHat(visible: holiday.showsHat))
                }
                .padding(9)
                .background(colors.raised, in: RoundedRectangle(cornerRadius: 18))
                .overlay { if holiday.snow { HolidaySnow() } }
                .clipped()
                if holiday.mode == .custom {
                    Toggle("Шапка Деда Мороза на подлодке", isOn: holiday.$hat)
                }
            }
        } header: {
            Text("Праздничное оформление")
        } footer: {
            Text("Авто включает оформление с 1 декабря по 15 января включительно.")
        }
        if holiday.mode == .custom {
            SettingsChoices("Вид гирлянды", selection: holiday.$styleValue) {
                ForEach(GarlandStyle.allCases) { Text($0.label).tag($0.rawValue) }
            }
            SettingsChoices("Режим гирлянды", selection: holiday.$motionValue) {
                ForEach(GarlandMotion.allCases) { Text($0.label).tag($0.rawValue) }
            }
        }
    }
}

// The source scene is the GPL-3.0 Android HolidayDecoration.kt.
struct HolidayGarland: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let style: GarlandStyle
    let motion: GarlandMotion
    private let colors: [UInt32] = [0x58D9FF, 0xFFB758, 0xFF6480, 0x68E3AD]

    var body: some View {
        let moving = motion != .steady && !reduceMotion
        TimelineView(.animation(minimumInterval: 1.0 / 24, paused: !moving)) { context in
            let period = motion == .wave ? 2.4 : 3.15
            let phase = context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: period) / period * 2 * .pi
            Canvas { canvas, size in
                let lamps = max(8, min(52, Int(size.width / 15)))
                func wire(_ x: Double) -> Double { size.height * (0.45 + 0.14 * sin(x * 4 * .pi)) }
                let cord = Path { path in
                    path.move(to: CGPoint(x: 0, y: wire(0)))
                    for index in 1...96 {
                        let x = Double(index) / 96
                        path.addLine(to: CGPoint(x: x * size.width, y: wire(x)))
                    }
                }
                canvas.stroke(cord, with: .color(holidayColor(0x867F69).opacity(0.56)), lineWidth: 1)
                let spacing = [0.38, 0.62, 0.47, 0.55]
                let heights = [-2.5, 3.0, 5.0]
                for index in 0..<lamps {
                    let x = (Double(index) + spacing[index % spacing.count]) / Double(lamps)
                    let ink = holidayColor(style == .warm ? 0xFFD890 : style == .ice ? 0x9AEAFF : colors[index % colors.count])
                    let shift = motion == .wave ? x * 2 * .pi : Double(index) * 1.72
                    let pulse = 0.5 + 0.5 * cos(phase - shift)
                    let glow = moving ? (motion == .wave ? 0.16 + 0.84 * pow(pulse, 4) : 0.26 + 0.74 * pulse) : 0.92
                    let anchor = CGPoint(x: x * size.width, y: wire(x))
                    let point = CGPoint(x: anchor.x, y: anchor.y + heights[index % heights.count])
                    let stem = Path { path in path.move(to: anchor); path.addLine(to: point) }
                    canvas.stroke(stem, with: .color(holidayColor(0x93816C)), lineWidth: 1)
                    let halo = holidayEllipse(point, x: 7, y: 7)
                    canvas.fill(halo, with: .radialGradient(Gradient(colors: [ink.opacity(glow * 0.58), .clear]),
                                                            center: point, startRadius: 0, endRadius: 7))
                    if style == .ice {
                        let cross = Path { path in
                            path.move(to: CGPoint(x: point.x - 4, y: point.y))
                            path.addLine(to: CGPoint(x: point.x + 4, y: point.y))
                            path.move(to: CGPoint(x: point.x, y: point.y - 4))
                            path.addLine(to: CGPoint(x: point.x, y: point.y + 4))
                        }
                        canvas.stroke(cross, with: .color(ink.opacity(glow)), lineWidth: 1)
                    }
                    canvas.fill(holidayEllipse(point, x: 3, y: style == .color ? 3.45 : 3), with: .color(ink.opacity(glow)))
                    let glint = CGPoint(x: point.x - 0.66, y: point.y - 0.81)
                    canvas.fill(holidayEllipse(glint, x: 1, y: 1), with: .color(.white.opacity(glow * 0.85)))
                }
            }
        }
        .frame(height: 24).allowsHitTesting(false).accessibilityHidden(true)
    }
}

struct HolidaySnow: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var colors = OceanColors()

    var body: some View {
        if !reduceMotion {
            TimelineView(.animation(minimumInterval: 1.0 / 20)) { context in
                let phase = context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 24) / 24
                Canvas { canvas, size in
                    let ink = holidayColor(colors.scheme == .light ? 0x477591 : 0xE9F8FF)
                    for index in 0..<24 {
                        let seed = Double(index + 719)
                        let x = seed * 0.618034 - floor(seed * 0.618034)
                        let offset = seed * 0.414214 - floor(seed * 0.414214)
                        let progress = (offset + phase * Double(1 + index % 3)).truncatingRemainder(dividingBy: 1)
                        let center = CGPoint(x: size.width * x + 9 * sin((phase + offset) * 2 * .pi),
                                             y: size.height * progress)
                        let radius = 0.65 + 1.2 * x
                        let alpha = min(1, min(progress, 1 - progress) * 8) * (0.22 + 0.5 * offset)
                        canvas.fill(holidayEllipse(center, x: radius, y: radius), with: .color(ink.opacity(alpha)))
                    }
                }
            }
            .clipped().allowsHitTesting(false).accessibilityHidden(true)
        }
    }
}

struct SantaCap: View {
    var body: some View {
        Canvas { canvas, size in
            func point(_ x: Double, _ y: Double) -> CGPoint { CGPoint(x: size.width * x, y: size.height * y) }
            let cap = Path { path in
                path.move(to: point(0.13, 0.56))
                path.addCurve(to: point(0.51, 0.13), control1: point(0.22, 0.42), control2: point(0.32, 0.14))
                path.addCurve(to: point(0.87, 0.36), control1: point(0.67, 0.12), control2: point(0.82, 0.23))
                path.addCurve(to: point(0.92, 0.84), control1: point(0.94, 0.51), control2: point(0.91, 0.68))
                path.addLine(to: point(0.79, 0.86))
                path.addCurve(to: point(0.78, 0.48), control1: point(0.78, 0.69), control2: point(0.78, 0.57))
                path.addCurve(to: point(0.67, 0.77), control1: point(0.75, 0.61), control2: point(0.72, 0.71))
                path.closeSubpath()
            }
            canvas.fill(cap, with: .linearGradient(Gradient(colors: [holidayColor(0xFF4551), holidayColor(0xE40825),
                                                                       holidayColor(0x9B0A21)]),
                                                   startPoint: point(0.31, 0.26), endPoint: point(0.89, 0.72)))
            let cuff = Path { path in
                path.move(to: point(0.13, 0.54))
                path.addCurve(to: point(0.43, 0.60), control1: point(0.20, 0.50), control2: point(0.35, 0.56))
                path.addCurve(to: point(0.70, 0.75), control1: point(0.53, 0.64), control2: point(0.62, 0.69))
                path.addCurve(to: point(0.66, 0.91), control1: point(0.75, 0.80), control2: point(0.72, 0.90))
                path.addCurve(to: point(0.43, 0.77), control1: point(0.60, 0.90), control2: point(0.51, 0.81))
                path.addCurve(to: point(0.11, 0.66), control1: point(0.33, 0.72), control2: point(0.22, 0.69))
                path.addCurve(to: point(0.13, 0.54), control1: point(0.03, 0.64), control2: point(0.06, 0.57))
                path.closeSubpath()
            }
            canvas.fill(cuff, with: .linearGradient(Gradient(colors: [holidayColor(0xE4E7EA), .white, holidayColor(0xC9D6E0)]),
                                                    startPoint: point(0.34, 0.52), endPoint: point(0.21, 0.79)))
            let pom = point(0.85, 0.88)
            let radius = size.height * 0.123
            canvas.fill(holidayEllipse(pom, x: radius, y: radius),
                        with: .radialGradient(Gradient(colors: [.white, holidayColor(0xCED8E0)]),
                                              center: point(0.814, 0.835), startRadius: 0, endRadius: size.height * 0.18))
        }
        .rotationEffect(.degrees(-8), anchor: UnitPoint(x: 0.43, y: 0.68))
        .allowsHitTesting(false).accessibilityHidden(true)
    }
}

struct FestivePortholeHat: ViewModifier {
    let visible: Bool

    func body(content: Content) -> some View {
        content.overlay {
            if visible {
                GeometryReader { geometry in
                    let size = min(geometry.size.width, geometry.size.height)
                    SantaCap()
                        .frame(width: size * 0.65, height: size * 0.58)
                        .position(x: size * 0.66, y: -size * 0.07)
                }
                .allowsHitTesting(false)
                .accessibilityHidden(true)
            }
        }
    }
}

private func holidayColor(_ rgb: UInt32) -> Color {
    Color(red: Double(rgb >> 16) / 255, green: Double((rgb >> 8) & 255) / 255, blue: Double(rgb & 255) / 255)
}

private func holidayEllipse(_ center: CGPoint, x: Double, y: Double) -> Path {
    Path(ellipseIn: CGRect(x: center.x - x, y: center.y - y, width: 2 * x, height: 2 * y))
}
