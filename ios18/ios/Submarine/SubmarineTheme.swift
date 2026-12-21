import ImageIO
import SwiftUI

struct OceanPalette: Identifiable {
    let id: String
    let name: String
    let night: UInt32
    let day: UInt32

    static let all: [Self] = [
        .init(id: "ocean", name: "Океан", night: 0x8EE2CE, day: 0x086859),
        .init(id: "blue", name: "Глубина", night: 0x9ACBFF, day: 0x195C9C),
        .init(id: "violet", name: "Сумерки", night: 0xD2B6FF, day: 0x7143A4),
        .init(id: "amber", name: "Маяк", night: 0xFFCF85, day: 0x865309),
        .init(id: "rose", name: "Коралл", night: 0xFFB4BC, day: 0x9A394B),
        .init(id: "graphite", name: "Графит", night: 0xCAD5DE, day: 0x455D6D)
    ]
}

extension Color {
    init(rgb: UInt32) {
        self.init(red: Double(rgb >> 16) / 255, green: Double((rgb >> 8) & 255) / 255,
                  blue: Double(rgb & 255) / 255)
    }
}

struct OceanColors: DynamicProperty {
    @Environment(\.colorScheme) var scheme
    @AppStorage("oceanPalette") private var palette = "ocean"
    @AppStorage("fontDesign") private var fontDesign = "system"
    @AppStorage("fontScale") private var fontScale = 1.0
    @AppStorage("boldText") private var bold = false

    private var selected: OceanPalette { OceanPalette.all.first { $0.id == palette } ?? OceanPalette.all[0] }
    private var dark: Bool { scheme == .dark }
    private var accentRGB: UInt32 { dark ? selected.night : selected.day }
    var accent: Color { Color(rgb: accentRGB) }
    var accentForeground: Color {
        func linearComponent(_ shift: Int) -> Double {
            let component = Double((accentRGB >> shift) & 255) / 255
            return component <= 0.04045 ? component / 12.92 : pow((component + 0.055) / 1.055, 2.4)
        }

        let luminance = 0.2126 * linearComponent(16) + 0.7152 * linearComponent(8) + 0.0722 * linearComponent(0)
        // At this luminance, black and white have equal contrast on the accent.
        return luminance >= 0.17913 ? .black : .white
    }
    var background: Color { Color(rgb: dark ? 0x0B1720 : 0xF5F7F6) }
    var surface: Color { Color(rgb: dark ? 0x14232E : 0xFFFFFF) }
    var raised: Color { Color(rgb: dark ? 0x1A2D38 : 0xE5EEEA) }
    var inputSurface: Color { raised.mix(with: accent, by: dark ? 0.18 : 0.12) }
    var composerField: Color { background.mix(with: accent, by: dark ? 0.07 : 0.035) }
    var avatarSurface: Color { raised.mix(with: accent, by: dark ? 0.25 : 0.17) }
    var foreground: Color { Color(rgb: dark ? 0xEDF5F5 : 0x172B33) }
    var secondary: Color { Color(rgb: dark ? 0x9BB0BA : 0x586B72) }
    var border: Color { Color(rgb: dark ? 0x314752 : 0xADBEB7) }
    var outgoing: Color { Color(rgb: dark ? 0x23453F : 0xD5EEE7) }
    var wallpaperGradient: Gradient {
        let ramp: [UInt32] = switch selected.id {
        case "blue": [0x293C8A, 0x364AB2, 0x235FBA, 0x287FBD]
        case "violet": [0x702654, 0x653BB3, 0x455ACB, 0x3962AD]
        case "amber": [0x713B25, 0xAC591D, 0xBF8428, 0xDBA84A]
        case "rose": [0x771D45, 0xAA345C, 0xBB4E47, 0xD67767]
        case "graphite": [0x343B46, 0x4C5664, 0x657586, 0x8493A0]
        default: [0x184B69, 0x236E87, 0x22828E, 0x2A9682]
        }
        let stops = zip([0.0, 0.26, 0.63, 1.0], zip(ramp, [0.46, 0.64, 0.58, 0.39]))
        return Gradient(stops: stops.map { location, stop in
            .init(color: dark ? Color(rgb: stop.0) : .white.mix(with: accent, by: stop.1, in: .perceptual),
                  location: location)
        })
    }

    func font(_ style: Font.TextStyle, weight: Font.Weight = .regular) -> Font {
        let design: Font.Design = switch fontDesign {
        case "serif": .serif
        case "mono": .monospaced
        case "rounded": .rounded
        default: .default
        }
        let base: CGFloat = switch style {
        case .largeTitle: 32
        case .title: 24
        case .title2: 22
        case .headline: 16
        case .footnote: 13
        case .caption: 12
        default: 16
        }
        let resolved = bold && weight == .regular ? Font.Weight.semibold : weight
        return fontScale == 1 ? .system(style, design: design, weight: resolved)
            : .system(size: base * fontScale, weight: resolved, design: design)
    }
}

struct OceanProminentActionStyle: ButtonStyle {
    var green = false
    @Environment(\.isEnabled) private var isEnabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var colors = OceanColors()

    init(green: Bool = false) { self.green = green }

    func makeBody(configuration: Configuration) -> some View {
        let shape = RoundedRectangle(cornerRadius: 12, style: .continuous)
        let background = green ? colors.raised.mix(with: .green, by: 0.30) : colors.accent
        configuration.label
            .font(colors.font(.subheadline, weight: .semibold))
            .foregroundStyle(isEnabled ? (green ? colors.foreground : colors.accentForeground) : colors.secondary)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .frame(maxWidth: .infinity, minHeight: 44)
            .background(isEnabled ? background : colors.raised, in: shape)
            .contentShape(shape)
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.98 : 1)
    }
}

struct OnboardingActionStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled
    private var colors = OceanColors()

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(colors.font(.headline, weight: .semibold))
            .foregroundStyle(isEnabled ? colors.accentForeground : colors.secondary)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 24)
            .padding(.vertical, 11)
            .frame(minHeight: 46)
            .background(isEnabled ? colors.accent : colors.raised, in: Capsule())
            .contentShape(Capsule())
            .opacity(configuration.isPressed ? 0.78 : 1)
    }
}

struct OceanTint: ViewModifier {
    private var colors = OceanColors()

    func body(content: Content) -> some View {
        content.tint(colors.accent)
            .foregroundStyle(colors.foreground)
    }
}

struct OceanBackground: View {
    private var colors = OceanColors()
    var wallpaper = false
    var brightness: Double
    var custom: String

    init(wallpaper: Bool = false, brightness: Double = 0.45, custom: String = "") {
        self.wallpaper = wallpaper
        self.brightness = brightness
        self.custom = custom
    }

    var body: some View {
        GeometryReader { geometry in
            colors.background.overlay {
                if wallpaper {
                    OceanWallpaperArt(
                        image: geometry.size.width > geometry.size.height ? "OceanLandscape" : "OceanPortrait",
                        size: geometry.size, brightness: brightness, custom: custom
                    )
                }
            }
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

enum CustomWallpaper {
    private static let previews = NSCache<NSString, UIImage>()

    static func image(_ id: String) -> UIImage? {
        guard let file = url(id) else { return nil }
        if let cached = previews.object(forKey: id as NSString) { return cached }
        guard let image = UIImage(contentsOfFile: file.path) else { return nil }
        previews.setObject(image, forKey: id as NSString, cost: (image.cgImage?.bytesPerRow ?? 0) * (image.cgImage?.height ?? 0))
        return image
    }

    static func save(_ bytes: Data) throws -> String {
        guard bytes.count <= 80_000_000,
              let source = CGImageSourceCreateWithData(bytes as CFData, nil),
              let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: 1600
              ] as CFDictionary),
              let jpeg = UIImage(cgImage: thumbnail).jpegData(compressionQuality: 0.88) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        let id = UUID().uuidString
        guard let target = url(id) else { throw CocoaError(.fileWriteInvalidFileName) }
        try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        try jpeg.write(to: target, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        return id
    }

    static func remove(_ id: String) {
        guard let file = url(id) else { return }
        previews.removeObject(forKey: id as NSString)
        try? FileManager.default.removeItem(at: file)
    }

    private static func url(_ id: String) -> URL? {
        guard let uuid = UUID(uuidString: id) else { return nil }
        return URL.applicationSupportDirectory.appending(path: "Wallpapers", directoryHint: .isDirectory)
            .appending(path: uuid.uuidString + ".jpg", directoryHint: .notDirectory)
    }
}

struct OceanWallpaperArt: View {
    let image: String
    let size: CGSize
    let brightness: Double
    let custom: String
    private var colors = OceanColors()

    init(image: String, size: CGSize, brightness: Double, custom: String = "") {
        self.image = image
        self.size = size
        self.brightness = brightness
        self.custom = custom
    }

    var body: some View {
        Group {
            if let photo = CustomWallpaper.image(custom) {
                Image(uiImage: photo).resizable().scaledToFill()
                    .frame(width: size.width, height: size.height).clipped()
                    .opacity(brightness)
            } else {
                LinearGradient(gradient: colors.wallpaperGradient, startPoint: UnitPoint(x: 0, y: 0.08),
                               endPoint: UnitPoint(x: 0.95, y: 1))
                    .frame(width: size.width, height: size.height)
                    .mask {
                        Image(image).resizable().scaledToFill()
                            .frame(width: size.width, height: size.height).clipped()
                    }
                    .opacity(0.35 + brightness * 0.65)
            }
        }
        .background(colors.background)
    }
}

struct OceanCard: View {
    private var colors = OceanColors()
    let icon: String
    let title: String
    var subtitle: String? = nil
    var trailing: String
    let compact: Bool

    init(icon: String, title: String, subtitle: String? = nil, trailing: String = "chevron.right", compact: Bool = false) {
        self.icon = icon
        self.title = title
        self.subtitle = subtitle
        self.trailing = trailing
        self.compact = compact
    }

    var body: some View {
        HStack(spacing: 16) {
            Image(systemName: icon)
                .font(.system(size: 21, weight: .medium))
                .foregroundStyle(colors.accent)
                .frame(width: 34)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 5) {
                Text(title).font(colors.font(.headline, weight: .semibold)).foregroundStyle(colors.foreground)
                    .fixedSize(horizontal: false, vertical: true)
                if let subtitle {
                    Text(subtitle).font(colors.font(.caption)).foregroundStyle(colors.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: 4)
            if !trailing.isEmpty {
                Image(systemName: trailing).font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(colors.secondary).accessibilityHidden(true)
            }
        }
        .padding(.horizontal, 17)
        .padding(.vertical, compact ? 7 : 16)
        .frame(minHeight: compact ? 45 : 65)
        .oceanGlass(in: RoundedRectangle(cornerRadius: 24), tint: colors.surface)
        .contentShape(RoundedRectangle(cornerRadius: 24))
    }
}

struct SubmarineAppBadge: View {
    let size: CGFloat

    var body: some View {
        Image("AboutSubmarineIcon")
            .resizable()
            .scaledToFit()
            .frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: size * 0.23, style: .continuous))
            .accessibilityHidden(true)
    }
}

struct HelmMark: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var intro = 0.0
    @State private var wheel = 0.0
    @State private var lastSequence: UUID?
    let color: Color
    var turn: ScreenTurn? = nil

    var body: some View {
        Canvas { context, size in
            let side = min(size.width, size.height)
            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            let radius = side * 0.31
            let wheel = Path(ellipseIn: CGRect(x: center.x - radius, y: center.y - radius,
                                               width: radius * 2, height: radius * 2))
            let hub = Path(ellipseIn: CGRect(x: center.x - side * 0.09375, y: center.y - side * 0.09375,
                                              width: side * 0.1875, height: side * 0.1875))
            let stroke = StrokeStyle(lineWidth: side / 16, lineCap: .round)
            context.stroke(wheel, with: .color(color), style: stroke)
            context.fill(hub, with: .color(color))
            for spoke in 0..<8 {
                let angle = Double(spoke) * .pi / 4
                let end = CGPoint(x: center.x + cos(angle) * side * 0.46,
                                  y: center.y + sin(angle) * side * 0.46)
                var path = Path()
                path.move(to: center)
                path.addLine(to: end)
                context.stroke(path, with: .color(color), style: stroke)
            }
        }
        .rotationEffect(.degrees(intro + wheel))
        .task {
            guard !reduceMotion else { return }
            intro = 0
            withAnimation(.easeInOut(duration: 0.49).delay(0.1)) { intro = 51 }
            do { try await Task.sleep(for: .milliseconds(590)) } catch { return }
            withAnimation(.spring(duration: 0.28, bounce: 0)) { intro = 45 }
        }
        .task(id: turn?.sequence) {
            guard !reduceMotion, let turn, lastSequence != turn.sequence else { return }
            lastSequence = turn.sequence
            do { try await Task.sleep(for: .seconds(turn.transition * 0.78)) } catch { return }
            withAnimation(.easeInOut(duration: 0.4)) { wheel += turn.degrees }
        }
        .accessibilityHidden(true)
    }
}
