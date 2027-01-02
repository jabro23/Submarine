import CoreMotion
import SwiftUI

enum GlassStyle: String, CaseIterable, Identifiable {
    case classic, soft, medium, strong, extra
    var id: String { rawValue }

    var label: String {
        switch self {
        case .classic: "Классическое"
        case .soft: "Мягкое"
        case .medium: "Среднее"
        case .strong: "Сильное"
        case .extra: "Экстра"
        }
    }

    var blurFactor: CGFloat {
        switch self {
        case .classic: 1
        case .soft: 0.65
        case .medium: 1.15
        case .strong: 1.65
        case .extra: 2.2
        }
    }

    var gleam: Double {
        switch self {
        case .classic: 0
        case .soft: 0.07
        case .medium: 0.12
        case .strong: 0.19
        case .extra: 0.24
        }
    }
}

enum GlassRole {
    case card, bubble, panel, control
}

struct WallpaperViewport {
    let frame: CGRect
    let image: String
    let brightness: Double
    var shade: Double = 0
    var custom: String = ""
}

private struct WallpaperViewportKey: EnvironmentKey {
    static let defaultValue: WallpaperViewport? = nil
}

private struct OuterWallpaperViewportKey: EnvironmentKey {
    static let defaultValue: WallpaperViewport? = nil
}

private struct SharedWallpaperKey: EnvironmentKey {
    static let defaultValue = false
}

private struct PreparesConversationMediaKey: EnvironmentKey {
    static let defaultValue = true
}

private struct ConversationGlassKey: EnvironmentKey {
    static let defaultValue: ConversationGlass? = nil
}

@Observable
final class ConversationGlass {
    struct Lens: Equatable {
        let frame: CGRect
        let radius: CGFloat
    }

    let coordinateSpace = UUID()
    var lenses: [UUID: Lens] = [:]
}

extension EnvironmentValues {
    var preparesConversationMedia: Bool {
        get { self[PreparesConversationMediaKey.self] }
        set { self[PreparesConversationMediaKey.self] = newValue }
    }

    var conversationGlass: ConversationGlass? {
        get { self[ConversationGlassKey.self] }
        set { self[ConversationGlassKey.self] = newValue }
    }

    var sharedWallpaper: Bool {
        get { self[SharedWallpaperKey.self] }
        set { self[SharedWallpaperKey.self] = newValue }
    }

    var outerWallpaperViewport: WallpaperViewport? {
        get { self[OuterWallpaperViewportKey.self] }
        set { self[OuterWallpaperViewportKey.self] = newValue }
    }
}

private extension EnvironmentValues {
    var wallpaperViewport: WallpaperViewport? {
        get { self[WallpaperViewportKey.self] }
        set { self[WallpaperViewportKey.self] = newValue }
    }
}

struct OceanScene: ViewModifier {
    let wallpaper: Bool
    let brightness: Double
    var custom: String = ""
    @Environment(\.outerWallpaperViewport) private var outerViewport
    @Environment(\.sharedWallpaper) private var sharedWallpaper

    func body(content: Content) -> some View {
        GeometryReader { geometry in
            let frame = geometry.frame(in: .global)
            let landscape = frame.width > frame.height
            let viewport = wallpaper ? (outerViewport ?? WallpaperViewport(
                frame: frame, image: landscape ? "OceanLandscape" : "OceanPortrait", brightness: brightness, custom: custom
            )) : nil
            ZStack {
                if sharedWallpaper && outerViewport != nil {
                    Color.clear.allowsHitTesting(false)
                } else if let outerViewport, wallpaper {
                    GeometryReader { background in
                        let bounds = background.frame(in: .global)
                        OceanWallpaperArt(image: outerViewport.image,
                                          size: outerViewport.frame.size, brightness: outerViewport.brightness,
                                          custom: outerViewport.custom)
                            .clipped()
                            .overlay { Color.black.opacity(outerViewport.shade) }
                            .offset(x: outerViewport.frame.minX - bounds.minX, y: outerViewport.frame.minY - bounds.minY)
                            .frame(width: bounds.width, height: bounds.height, alignment: .topLeading)
                            .clipped()
                    }
                    .transaction { $0.animation = nil }
                    .ignoresSafeArea(.container)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                } else {
                    OceanBackground(wallpaper: wallpaper, brightness: brightness, custom: custom)
                        .transaction { $0.animation = nil }
                        .allowsHitTesting(false)
                }
                content.environment(\.wallpaperViewport, viewport)
            }
        }
    }
}

struct GlassSurface<S: Shape>: ViewModifier {
    let shape: S
    let tint: Color
    let role: GlassRole
    var liveBackdrop = false
    var minimumTintOpacity: Double = 0
    var colors = OceanColors()
    @State private var lensID = UUID()
    @Environment(\.wallpaperViewport) private var viewport
    @Environment(\.conversationGlass) private var conversationGlass
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @AppStorage("interfaceBlurEnabled") private var enabled = true
    @AppStorage("interfaceBlur") private var blur = 8.0
    @AppStorage("glassStyle") private var style = GlassStyle.extra.rawValue
    @AppStorage("glassHighlight") private var highlight = "volume"
    @AppStorage("blurMessageBubbles") private var blurBubbles = true
    @AppStorage("glassOpacity") private var opacity = 0.52
    @AppStorage("chatPanelOpacity") private var panelOpacity = 0.82

    func body(content: Content) -> some View {
        let selected = GlassStyle(rawValue: style) ?? .extra
        let actualOpacity = role == .panel ? panelOpacity : opacity
        let useBlur = enabled && !reduceTransparency && (role != .bubble || blurBubbles)
        let backdrop = role == .bubble ? nil : conversationGlass
        let usesBackdrop = backdrop != nil || liveBackdrop
        content
            .background {
                Group {
                    if useBlur, usesBackdrop {
                        conversationSurface(backdrop, style: selected, opacity: actualOpacity)
                    } else if useBlur, let viewport, viewport.frame.width > 0, viewport.frame.height > 0 {
                        sample(viewport, radius: blur * selected.blurFactor)
                            .overlay(tint.opacity(max(actualOpacity, minimumTintOpacity)))
                            .background(tint)
                            .clipShape(shape)
                    } else {
                        shape.fill(tint)
                    }
                }
                .allowsHitTesting(false)
            }
            .overlay {
                if useBlur, usesBackdrop || viewport != nil, highlight != "none" {
                    let strength = highlight == "volume" ? selected.gleam + 0.12 : selected.gleam + 0.045
                    shape.stroke(
                        LinearGradient(colors: [.white.opacity(strength), .clear, colors.border.opacity(strength)],
                                       startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 1)
                    .allowsHitTesting(false)
                }
            }
    }

    @ViewBuilder
    private func conversationSurface(_ glass: ConversationGlass?, style: GlassStyle, opacity: Double) -> some View {
        let backdropStrength = min(1, max(0, blur * style.blurFactor / 48))
        let tintOpacity = max(minimumTintOpacity, pow(min(1, max(0, opacity)), 2.6))
        if #available(iOS 26.0, *), style != .classic {
            Color.clear.glassEffect(.clear.tint(tint.opacity(tintOpacity)), in: shape)
        } else {
            shape.fill(.ultraThinMaterial)
                .opacity(backdropStrength)
                .overlay(shape.fill(tint.opacity(tintOpacity)))
                .onGeometryChange(for: ConversationGlass.Lens?.self) { geometry in
                    guard style != .classic, let glass else { return nil }
                    let frame = geometry.frame(in: .named(glass.coordinateSpace))
                    guard frame.width > 0, frame.height > 0 else { return nil }
                    let radius = (shape as? RoundedRectangle)?.cornerSize.width ?? min(frame.width, frame.height) / 2
                    return .init(frame: frame, radius: radius)
                } action: { lens in
                    glass?.lenses[lensID] = lens
                }
                .onDisappear { glass?.lenses.removeValue(forKey: lensID) }
        }
    }

    private func sample(_ viewport: WallpaperViewport, radius: CGFloat) -> some View {
        GeometryReader { geometry in
            let region = geometry.frame(in: .global)
            OceanWallpaperArt(image: viewport.image, size: viewport.frame.size, brightness: viewport.brightness,
                              custom: viewport.custom)
                .blur(radius: radius, opaque: true)
                .overlay { Color.black.opacity(viewport.shade) }
                .offset(x: viewport.frame.minX - region.minX, y: viewport.frame.minY - region.minY)
                .frame(width: geometry.size.width, height: geometry.size.height, alignment: .topLeading)
                .clipped()
        }
        .accessibilityHidden(true)
    }
}

private struct ConversationRefraction: ViewModifier {
    let enabled: Bool
    @Environment(\.conversationGlass) private var glass

    private static let shaders: ShaderLibrary? = {
        #if targetEnvironment(simulator)
        let name = "OceanRefraction-simulator"
        #else
        let name = "OceanRefraction-device"
        #endif
        return Bundle.main.url(forResource: name, withExtension: "metallib", subdirectory: "RefractionResources")
            .map { ShaderLibrary(url: $0) }
    }()

    @ViewBuilder func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content
        } else if enabled, let glass, let shaders = Self.shaders {
            let lenses = Array(glass.lenses.values)
            let reach: CGFloat = 7
            content
                .padding(reach)
                .visualEffect { view, geometry in
                    let frame = geometry.frame(in: .named(glass.coordinateSpace))
                    let arguments = lenses.filter { $0.frame.intersects(frame) }.flatMap { lens in
                        [Float(lens.frame.midX - frame.minX), Float(lens.frame.midY - frame.minY),
                         Float(lens.frame.width / 2), Float(lens.frame.height / 2), Float(lens.radius)]
                    }
                    return view.distortionEffect(shaders.oceanRefraction(.floatArray(arguments)),
                                                 maxSampleOffset: CGSize(width: reach, height: reach),
                                                 isEnabled: !arguments.isEmpty)
                }
                .padding(-reach)
        } else {
            content
        }
    }
}

extension View {
    func conversationRefraction(enabled: Bool = true) -> some View {
        modifier(ConversationRefraction(enabled: enabled))
    }

    func conversationGlass(_ glass: ConversationGlass) -> some View {
        coordinateSpace(name: glass.coordinateSpace)
            .environment(\.conversationGlass, glass)
    }
}

struct ScreenSwap<Destination: Hashable, Content: View>: View {
    let desired: Destination
    let depth: (Destination) -> Int
    @ViewBuilder let content: (Destination) -> Content
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var displayed: Destination
    @State private var previous: Destination?
    @State private var direction: CGFloat = 1
    @State private var atRest = true

    init(_ desired: Destination, depth: @escaping (Destination) -> Int,
         @ViewBuilder content: @escaping (Destination) -> Content) {
        self.desired = desired
        self.depth = depth
        self.content = content
        _displayed = State(initialValue: desired)
    }

    var body: some View {
        ZStack {
            ForEach([previous, .some(displayed)].compactMap { $0 }, id: \.self) { destination in
                let current = destination == displayed
                content(destination)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .offset(x: current ? (atRest ? 0 : direction * 34) : (atRest ? -direction * 20 : 0))
                    .opacity(current ? (atRest ? 1 : 0) : (atRest ? 0 : 1))
                    .allowsHitTesting(current && atRest)
                    .accessibilityHidden(!current || !atRest)
                    .zIndex(current ? 1 : 0)
                    .transition(.identity)
            }
        }
        .task(id: desired) {
            guard displayed != desired else { return }
            if reduceMotion {
                previous = nil
                displayed = desired
                atRest = true
                return
            }
            var preparation = Transaction(animation: nil)
            preparation.disablesAnimations = true
            withTransaction(preparation) {
                direction = depth(desired) >= depth(displayed) ? 1 : -1
                previous = .some(displayed)
                displayed = desired
                atRest = false
            }
            // Lay out the new screen before moving both screens in one animation.
            do { try await Task.sleep(for: .milliseconds(16)) } catch { return }
            withAnimation(.timingCurve(0.22, 0.78, 0.24, 1, duration: 0.29)) { atRest = true }
            do { try await Task.sleep(for: .milliseconds(290)) } catch { return }
            previous = nil
        }
    }
}

private struct ScrollTopShade: ViewModifier {
    let depth: CGFloat
    let extendsToScreenTop: Bool
    @Environment(\.outerWallpaperViewport) private var viewport
    @Environment(\.colorScheme) private var scheme

    func body(content: Content) -> some View {
        content.overlay(alignment: .top) {
            GeometryReader { geometry in
                let bounds = geometry.frame(in: .global)
                let screen = extendsToScreenTop ? viewport?.frame : nil
                let inset = extendsToScreenTop ? max(0, min(160, bounds.minY - (screen?.minY ?? 0))) : 0
                let left = screen.map { max(0, bounds.minX - $0.minX) } ?? 0
                let right = screen.map { max(0, $0.maxX - bounds.maxX) } ?? 0
                let strength = scheme == .dark ? 0.59 : 0.28
                LinearGradient(stops: [
                    .init(color: .black.opacity(strength), location: 0),
                    .init(color: .black.opacity(strength * 0.77), location: 0.28),
                    .init(color: .black.opacity(strength * 0.39), location: 0.60),
                    .init(color: .black.opacity(strength * 0.09), location: 0.86),
                    .init(color: .clear, location: 1)
                ], startPoint: .top, endPoint: .bottom)
                .frame(width: geometry.size.width + left + right, height: inset + depth)
                .offset(x: -left, y: -inset)
            }
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }
}

struct ChatHeaderMenu<Label: View, Options: View>: View {
    let title: String
    let arrowEdge: Edge
    @ViewBuilder let label: () -> Label
    @ViewBuilder let options: () -> Options
    @State private var presented = false
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    private var colors = OceanColors()

    init(title: String, arrowEdge: Edge = .top, @ViewBuilder label: @escaping () -> Label,
         @ViewBuilder options: @escaping () -> Options) {
        self.title = title
        self.arrowEdge = arrowEdge
        self.label = label
        self.options = options
    }

    var body: some View {
        Button { presented = true } label: { label() }
            .buttonStyle(.plain)
            .accessibilityLabel(title)
            .popover(isPresented: $presented, attachmentAnchor: .rect(.bounds), arrowEdge: arrowEdge) {
                ViewThatFits(in: .vertical) {
                    items
                    ScrollView { items }.frame(maxHeight: 338)
                }
                .frame(idealWidth: 268)
                .foregroundStyle(colors.foreground)
                .presentationBackground {
                    if reduceTransparency {
                        colors.surface
                    } else {
                        Rectangle().fill(.regularMaterial)
                            .overlay {
                                LinearGradient(colors: [colors.raised.opacity(0.44), colors.surface.opacity(0.24)],
                                               startPoint: .topLeading, endPoint: .bottomTrailing)
                            }
                    }
                }
                .presentationCompactAdaptation(.popover)
            }
    }

    private var items: some View {
        VStack(alignment: .leading, spacing: 2, content: options).padding(7)
    }
}

struct ChatHeaderMenuAction: View {
    let title: String
    let systemImage: String
    var role: ButtonRole?
    let action: () -> Void
    @Environment(\.dismiss) private var dismiss
    private var colors = OceanColors()

    init(_ title: String, systemImage: String, role: ButtonRole? = nil, action: @escaping () -> Void) {
        self.title = title
        self.systemImage = systemImage
        self.role = role
        self.action = action
    }

    var body: some View {
        Button(role: role) {
            dismiss()
            action()
        } label: {
            HStack(spacing: 11) {
                Image(systemName: systemImage).foregroundStyle(role == .destructive ? Color.red : colors.accent)
                    .frame(width: 23)
                Text(title).foregroundStyle(role == .destructive ? Color.red : colors.foreground)
                    .font(colors.font(.subheadline, weight: .medium))
                Spacer(minLength: 0)
            }
            .frame(minHeight: 44)
            .padding(.horizontal, 9)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

struct FloatingCountButton: View {
    let title: String
    let icon: String
    let count: Int
    var emphasized = false
    var diameter: CGFloat = 46
    @AppStorage("redUnreadBadges") private var redBadges = true
    let action: () -> Void
    private let colors = OceanColors()

    init(title: String, icon: String, count: Int, emphasized: Bool = false,
         diameter: CGFloat = 46, action: @escaping () -> Void) {
        self.title = title
        self.icon = icon
        self.count = count
        self.emphasized = emphasized
        self.diameter = diameter
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 19, weight: .semibold))
                .foregroundStyle(emphasized ? Color.red : colors.foreground)
                .frame(width: diameter, height: diameter)
                .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                .overlay(alignment: .topTrailing) {
                    if count > 0 {
                        Text(count > 99 ? "99+" : String(count))
                            .font(.caption.weight(.bold)).monospacedDigit()
                            .contentTransition(.numericText())
                            .padding(.horizontal, 4)
                            .frame(minWidth: 23, minHeight: 23)
                            .foregroundStyle(redBadges ? .white : colors.background)
                            .background(redBadges ? Color.red : colors.accent, in: Capsule())
                            .offset(x: 4, y: -3)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
        .accessibilityValue(count > 0 ? String(count) : "")
    }
}

struct IncomingAttachmentCard: View {
    let transfer: PendingIncomingAttachment
    let retry: (String) -> Void
    private let colors = OceanColors()

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                if let progress = transfer.progress {
                    ProgressView(value: progress).progressViewStyle(.circular)
                        .tint(colors.accent)
                } else {
                    ProgressView().tint(colors.accent)
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text("Получаем вложение…").font(colors.font(.subheadline, weight: .semibold))
                    if let marker = transfer.retryMarker {
                        Button("Повторить загрузку") { retry(marker) }.font(colors.font(.caption))
                    } else if let progress = transfer.progress {
                        Text("\(Int(progress * 100)) %").font(colors.font(.caption)).foregroundStyle(colors.secondary)
                    }
                }
            }
        }
        .foregroundStyle(colors.foreground)
        .padding(12)
        .oceanGlass(in: RoundedRectangle(cornerRadius: 16), tint: colors.accent)
        .frame(maxWidth: .infinity, alignment: .leading)
        .transition(.opacity.combined(with: .offset(y: 8)))
    }
}

struct IncomingAttachmentRows: View {
    let transfers: [PendingIncomingAttachment]
    let retry: (String) -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            if let transfer = transfers.first {
                IncomingAttachmentCard(transfer: transfer, retry: retry)
                    .frame(maxWidth: 280)
                if transfers.count > 1 {
                    Text("Ещё вложений: \(transfers.count - 1)").font(.caption)
                }
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: transfers.map(\.id))
    }
}

private struct HorizontalScrollFade: ViewModifier {
    @State private var edges = 0
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .onScrollGeometryChange(for: Int.self) { geometry in
                let offset = geometry.contentOffset.x + geometry.contentInsets.leading
                let end = geometry.contentSize.width + geometry.contentInsets.trailing - geometry.containerSize.width
                return (offset > 1 ? 1 : 0) + (offset < end - 1 ? 2 : 0)
            } action: { _, value in
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.16)) { edges = value }
            }
            .mask {
                HStack(spacing: 0) {
                    LinearGradient(colors: [edges & 1 == 0 ? .black : .clear, .black],
                                   startPoint: .leading, endPoint: .trailing).frame(width: 14)
                    Color.black
                    LinearGradient(colors: [.black, edges & 2 == 0 ? .black : .clear],
                                   startPoint: .leading, endPoint: .trailing).frame(width: 14)
                }
            }
    }
}

extension View {
    func horizontalScrollFade() -> some View { modifier(HorizontalScrollFade()) }
}

struct FocusedMessageMenu<Commands: View>: View {
    let preview: String
    let deleted: Bool
    let selected: Set<String>
    let dismiss: () -> Void
    let react: (String) -> Void
    let more: () -> Void
    @ViewBuilder let commands: () -> Commands

    init(preview: String, deleted: Bool, selected: Set<String>, dismiss: @escaping () -> Void,
         react: @escaping (String) -> Void, more: @escaping () -> Void, @ViewBuilder commands: @escaping () -> Commands) {
        self.preview = preview
        self.deleted = deleted
        self.selected = selected
        self.dismiss = dismiss
        self.react = react
        self.more = more
        self.commands = commands
    }
    @State private var commandsHeight: CGFloat?
    @State private var fadeTop = false
    @State private var fadeBottom = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var colors = OceanColors()

    private var reactions: some View {
        HStack(spacing: 4) {
            ScrollView(.horizontal) {
                HStack(spacing: 4) {
                    ForEach(ChatEvent.reactions, id: \.self) { emoji in
                        Button { react(emoji) } label: {
                            ReactionChoice(emoji: emoji)
                                .background(selected.contains(emoji) ? colors.accent.opacity(0.3) : .clear, in: Capsule())
                        }
                        .accessibilityAddTraits(selected.contains(emoji) ? .isSelected : [])
                    }
                }
            }
            .scrollIndicators(.hidden)
            .horizontalScrollFade()
            Button("Все реакции", systemImage: "plus.circle", action: more)
                .labelStyle(.iconOnly).frame(width: 44, height: 44)
        }
        .buttonStyle(.plain)
        .frame(height: 46)
    }

    var body: some View {
        GeometryReader { geo in
            let height = max(1, geo.size.height - 24)
            let inline = height < 240
            let showPreview = height >= 315 && !preview.isEmpty
            let width = min(max(1, geo.size.width - 24), 370)
            let commandWidth = min(width, 250)
            let reactionSpace: CGFloat = !inline && !deleted ? 68 : 0
            let previewSpace: CGFloat = showPreview ? (height >= 390 ? 90 : 50) : 0
            let commandLimit = max(1, min(420, height - reactionSpace - previewSpace))
            ZStack {
                Rectangle().fill(.ultraThinMaterial).ignoresSafeArea(.container)
                    .contentShape(Rectangle()).onTapGesture(perform: dismiss)
                    .accessibilityHidden(true)
                VStack(spacing: 8) {
                    if !inline && !deleted {
                        reactions
                            .padding(.horizontal, 10).padding(.vertical, 7)
                            .frame(width: width)
                            .oceanGlass(in: Capsule(), tint: colors.raised, role: .panel)
                    }
                    if showPreview {
                        Text(preview).font(colors.font(.body)).lineLimit(height >= 390 ? 3 : 1)
                            .padding(.horizontal, 14).padding(.vertical, 10)
                            .frame(maxWidth: width, alignment: .leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .oceanGlass(in: RoundedRectangle(cornerRadius: 18), tint: colors.surface, role: .bubble)
                    }
                    ScrollView {
                        VStack(alignment: .leading, spacing: 0) {
                            if inline && !deleted { reactions }
                            commands()
                                .font(colors.font(.body))
                                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .padding(.horizontal, 14).padding(.vertical, 6)
                        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { value in
                            if value > 0 { commandsHeight = value }
                        }
                    }
                    .frame(width: commandWidth, height: min(commandLimit, commandsHeight ?? commandLimit))
                    .scrollIndicators(.hidden)
                    .onScrollGeometryChange(for: Int.self) { g in
                        let top = g.contentOffset.y + g.contentInsets.top
                        return (top > 1 ? 1 : 0) + (top + g.containerSize.height < g.contentSize.height - 1 ? 2 : 0)
                    } action: { _, edges in
                        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.16)) {
                            fadeTop = edges & 1 != 0
                            fadeBottom = edges & 2 != 0
                        }
                    }
                    .mask {
                        VStack(spacing: 0) {
                            LinearGradient(colors: [fadeTop ? .clear : .black, .black], startPoint: .top, endPoint: .bottom)
                                .frame(height: 16)
                            Color.black
                            LinearGradient(colors: [.black, fadeBottom ? .clear : .black], startPoint: .top, endPoint: .bottom)
                                .frame(height: 16)
                        }
                    }
                    .oceanGlass(in: RoundedRectangle(cornerRadius: 22), tint: colors.raised, role: .panel)
                }
                .foregroundStyle(colors.foreground)
                .accessibilityAction(.escape, dismiss)
                .accessibilityAddTraits(.isModal)
                .transition(.scale(scale: 0.94).combined(with: .opacity))
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}

struct ConversationJumpButtons: View {
    let showLatest: Bool
    let unreadBelow: Bool
    let unread: Int
    let reactions: Int
    let jumpToLatest: () -> Void
    let jumpToReaction: () -> Void
    var attachments = 0
    var jumpToAttachment: () -> Void = {}
    var jumpToUnread: (() -> Void)? = nil
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(spacing: 8) {
            if attachments > 0 {
                FloatingCountButton(title: "Полученные вложения", icon: "paperclip",
                                    count: attachments, emphasized: true, action: jumpToAttachment)
                    .transition(appearance)
            }
            if reactions > 0 {
                FloatingCountButton(title: "Непросмотренные реакции", icon: "heart.fill",
                                    count: reactions, emphasized: true, action: jumpToReaction)
                    .transition(appearance)
            }
            if unread > 0, let jumpToUnread {
                FloatingCountButton(title: "К непрочитанным сообщениям", icon: unreadBelow ? "arrow.down" : "arrow.up",
                                    count: unread, emphasized: true, action: jumpToUnread)
                    .transition(appearance)
            } else if showLatest {
                FloatingCountButton(title: "К последним сообщениям",
                                    icon: "arrow.down", count: 0, action: jumpToLatest)
                    .transition(appearance)
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: showLatest)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: unread)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: reactions)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: attachments)
    }

    private var appearance: AnyTransition {
        reduceMotion ? .opacity : .scale(scale: 0.88, anchor: .bottomTrailing).combined(with: .opacity)
    }
}

@Observable
final class ConversationRowVisibility {
    let coordinateSpace = UUID()
    @ObservationIgnored private(set) var visible = Set<String>()
    @ObservationIgnored fileprivate var rowFrames: [String: CGRect] = [:]
    @ObservationIgnored private var offset: CGFloat = 0
    @ObservationIgnored private var topInset: CGFloat = 0
    @ObservationIgnored private var scrolling = false
    @ObservationIgnored private var needsRefresh = false
    private var reactionRevision = 0

    func setScrolling(_ value: Bool) {
        scrolling = value
        if !scrolling && needsRefresh {
            needsRefresh = false
            reactionRevision &+= 1
        }
    }

    func setVisible(_ isVisible: Bool, id: String, hasPendingReaction: Bool) {
        let changed = isVisible ? visible.insert(id).inserted : visible.remove(id) != nil
        guard changed && hasPendingReaction else { return }
        if scrolling { needsRefresh = true }
        else { reactionRevision &+= 1 }
    }

    func updateScroll(offset: CGFloat, topInset: CGFloat) {
        self.offset = offset
        self.topInset = topInset
    }

    func scrollTarget(id: String, viewportOffset: Double) -> CGFloat? {
        rowFrames[id].map { max(0, $0.minY + topInset - CGFloat(viewportOffset)) }
    }

    func leadingRow(header: CGFloat) -> (String, CGRect)? {
        let edge = header + offset
        guard let row = rowFrames.lazy.filter({ $0.value.height > 0 && $0.value.maxY > edge })
            .min(by: { $0.value.minY < $1.value.minY }) else { return nil }
        return (row.key, row.value.offsetBy(dx: 0, dy: -offset))
    }

    func containsForReaction(_ id: String) -> Bool {
        _ = reactionRevision
        return visible.contains(id)
    }
}

extension View {
    func trackHistoryPosition(id: String, tracker: ConversationRowVisibility) -> some View {
        // Content coordinates stay stable while the viewport moves.
        let space = tracker.coordinateSpace
        return self.onGeometryChange(for: CGRect.self) { geometry in
            geometry.frame(in: .named(space))
        } action: { frame in
            tracker.rowFrames[id] = frame
        }
        .onDisappear { tracker.rowFrames[id] = nil }
    }
}

struct ConversationOlderPage<Message>: View {
    let version: Int
    let fetch: () throws -> [Message]
    let insert: ([Message]) -> Void
    let report: (Error) -> Void
    @State private var cache: (version: Int, page: [Message])?
    @State private var visible = false
    @State private var inserted = false

    var body: some View {
        Button("Загрузить предыдущие сообщения") { load(reportErrors: true) }
            .font(.caption).padding(8)
            .onScrollVisibilityChange(threshold: 0.65) { visible = $0 }
            .task {
                await Task.yield()
                guard !Task.isCancelled, !inserted else { return }
                if let page = try? fetch() { cache = (version, page) }
            }
            .task(id: visible) {
                guard visible else { return }
                do { try await Task.sleep(for: .milliseconds(210)) } catch { return }
                guard !Task.isCancelled else { return }
                load(reportErrors: false)
            }
    }

    private func load(reportErrors: Bool) {
        guard !inserted else { return }
        do {
            let page: [Message]
            if let cache, cache.version == version { page = cache.page }
            else { page = try fetch() }
            inserted = true
            insert(page)
        } catch {
            if reportErrors { report(error) }
        }
    }
}

struct ConversationMediaViewport {
    let topInset: CGFloat
    let bottomInset: CGFloat

    func contains(_ row: CGRect, in scrollBounds: CGRect, threshold: CGFloat) -> Bool {
        let height = scrollBounds.height - topInset - bottomInset
        guard height > 0, row.height > 0 else { return false }
        let visible = max(0, min(scrollBounds.height - bottomInset, row.maxY) - max(topInset, row.minY))
        return visible >= min(row.height, height) * threshold
    }
}

private struct ConversationMediaViewportKey: EnvironmentKey {
    static let defaultValue: ConversationMediaViewport? = nil
}

private struct ConversationMediaVisibility: ViewModifier {
    @Environment(\.conversationMediaViewport) private var viewport
    let threshold: CGFloat
    let changed: (Bool) -> Void

    func body(content: Content) -> some View {
        if let viewport {
            content.onGeometryChange(for: Bool.self) { geometry in
                let coordinateSpace = NamedCoordinateSpace.scrollView(axis: .vertical)
                guard let bounds = geometry.bounds(of: coordinateSpace) else { return false }
                return viewport.contains(geometry.frame(in: coordinateSpace), in: bounds, threshold: threshold)
            } action: { changed($0) }
            .onDisappear { changed(false) }
        } else {
            content
        }
    }
}

extension EnvironmentValues {
    var conversationMediaViewport: ConversationMediaViewport? {
        get { self[ConversationMediaViewportKey.self] }
        set { self[ConversationMediaViewportKey.self] = newValue }
    }
}

extension View {
    func onConversationMediaVisibility(_ threshold: CGFloat, change: @escaping (Bool) -> Void) -> some View {
        modifier(ConversationMediaVisibility(threshold: threshold, changed: change))
    }

    func observeConversationHistoryTail(_ change: @escaping (Bool) -> Void) -> some View {
        overlay(alignment: .bottom) {
            Color.clear.frame(height: 1)
                .onConversationMediaVisibility(0.5, change: change)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
    }
}

@MainActor
final class ConversationReadBatch<Message> {
    private var pending: [String: Message] = [:]
    private var scheduled: Task<Void, Never>?

    func add(_ message: Message, id: String, commit: @escaping ([Message]) -> Void) {
        pending[id] = message
        guard scheduled == nil else { return }
        // Keep the batch alive if the conversation closes before this turn finishes.
        scheduled = Task { @MainActor in
            await Task.yield()
            let messages = Array(pending.values)
            pending.removeAll(keepingCapacity: true)
            scheduled = nil
            commit(messages)
        }
    }
}

private struct ChatVisibleRead: ViewModifier {
    let token: String?
    let settled: Bool
    let topInset: CGFloat
    let bottomInset: CGFloat
    let observe: (Bool) -> Void
    let mark: () -> Void
    @Environment(\.scenePhase) private var phase
    @State private var geometryVisible = false

    private var visible: Bool { geometryVisible }

    func body(content: Content) -> some View {
        content
            .onGeometryChange(for: Bool.self) { geometry in
                let coordinateSpace = NamedCoordinateSpace.scrollView(axis: .vertical)
                guard let scrollBounds = geometry.bounds(of: coordinateSpace) else { return false }
                let row = geometry.frame(in: coordinateSpace)
                let viewport = ConversationMediaViewport(topInset: topInset, bottomInset: bottomInset)
                return viewport.contains(row, in: scrollBounds, threshold: 0.35)
            } action: { geometryVisible = $0 }
            .onChange(of: visible, initial: true) { _, shown in observe(shown) }
            .onDisappear {
                geometryVisible = false
                observe(false)
            }
            .task(id: visible && settled && phase == .active ? token : nil) {
                guard visible, settled, phase == .active, token != nil else { return }
                guard !Task.isCancelled else { return }
                mark()
            }
    }
}

extension View {
    func chatVisibleRead(token: String?, settled: Bool, topInset: CGFloat, bottomInset: CGFloat,
                         observe: @escaping (Bool) -> Void, mark: @escaping () -> Void) -> some View {
        modifier(ChatVisibleRead(token: token, settled: settled, topInset: topInset, bottomInset: bottomInset,
                                 observe: observe, mark: mark))
    }
}

struct ChatNotificationMark: View {
    let muted: Bool
    let soundMuted: Bool

    var body: some View {
        if muted || soundMuted {
            Image(systemName: muted ? "bell.slash.fill" : "speaker.slash.fill")
                .font(.caption2.weight(.semibold))
                .foregroundStyle(.secondary)
                .fixedSize()
                .accessibilityLabel(muted ? "Уведомления отключены" : "Звук отключён")
        }
    }
}

extension AnyTransition {
    static var emojiPanel: AnyTransition {
        .scale(scale: 0.72, anchor: .bottom).combined(with: .offset(y: 12)).combined(with: .opacity)
    }
}

extension View {
    func oceanNoticeOverlay<Notice: View>(gap: CGFloat, interactive: Bool = false, @ViewBuilder notice: @escaping () -> Notice) -> some View {
        overlay(alignment: .top) {
            GeometryReader { header in
                notice()
                    .frame(maxWidth: .infinity, alignment: .top)
                    .offset(y: header.size.height + gap)
            }
            .allowsHitTesting(interactive)
        }
    }

    func oceanScrollBottomFade(depth: CGFloat) -> some View {
        mask {
            GeometryReader { viewport in
                // Keep the fade at the bottom edge while the editor grows upward.
                let height = min(max(0, depth), ComposerToolButtons<EmptyView>.rowHeight + 18, viewport.size.height)
                VStack(spacing: 0) {
                    Color.white.frame(height: viewport.size.height - height)
                    LinearGradient(stops: [
                        .init(color: .white, location: 0),
                        .init(color: .white.opacity(0.82), location: 0.38),
                        .init(color: .white.opacity(0.35), location: 0.72),
                        .init(color: .clear, location: 1)
                    ], startPoint: .top, endPoint: .bottom)
                    .frame(height: height)
                }
            }
        }
    }

    func oceanScrollTopShade(depth: CGFloat = 56, extendsToScreenTop: Bool = false) -> some View {
        modifier(ScrollTopShade(depth: depth, extendsToScreenTop: extendsToScreenTop))
    }

    func oceanSettingsTopFade(depth: CGFloat = 38, shade: Double) -> some View {
        overlay(alignment: .top) {
            LinearGradient(colors: [.black.opacity(shade), .clear], startPoint: .top, endPoint: .bottom)
                .frame(height: depth)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
        .mask {
            GeometryReader { viewport in
                if depth <= 0 {
                    Color.white
                } else {
                    let edge = min(0.5, depth / max(1, viewport.size.height))
                    LinearGradient(stops: [
                        .init(color: .clear, location: 0),
                        .init(color: .white.opacity(0.35), location: edge * 0.36),
                        .init(color: .white.opacity(0.76), location: edge * 0.70),
                        .init(color: .white, location: edge)
                    ], startPoint: .top, endPoint: .bottom)
                }
            }
        }
    }

    func oceanGlass(in shape: some Shape, tint: Color, role: GlassRole = .card, liveBackdrop: Bool = false,
                    minimumTintOpacity: Double = 0) -> some View {
        modifier(GlassSurface(shape: shape, tint: tint, role: role, liveBackdrop: liveBackdrop, minimumTintOpacity: minimumTintOpacity))
    }
}


@MainActor
final class UnreadWaterMotion: ObservableObject {
    @Published private(set) var x: Double = 0
    @Published private(set) var y: Double = 0
    private let sensors = CMMotionManager()

    func setActive(_ active: Bool) {
        guard active else { sensors.stopDeviceMotionUpdates(); return }
        guard sensors.isDeviceMotionAvailable, !sensors.isDeviceMotionActive else { return }
        sensors.deviceMotionUpdateInterval = 1.0 / 30
        sensors.startDeviceMotionUpdates(to: .main) { [weak self] motion, _ in
            guard let gravity = motion?.gravity else { return }
            Task { @MainActor in
                guard let self, self.sensors.isDeviceMotionActive else { return }
                self.x += (gravity.x - self.x) * 0.17
                self.y += (gravity.y - self.y) * 0.17
            }
        }
    }
}

struct UnreadCardWater: View {
    @ObservedObject var motion: UnreadWaterMotion
    let orientation: UIInterfaceOrientation
    let seed: Int
    let accent: Color
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    var active: Bool
    @State private var changedAt = Date.now
    @State private var initialFill = 0.0
    @State private var delayedTilt = 0.0

    private func level(at now: Date, filling: Bool) -> Double {
        let duration = filling ? 0.46 + Double(seed & 255) / 850 : 0.34 + Double((seed >> 8) & 255) / 700
        let elapsed = min(1, max(0, now.timeIntervalSince(changedAt) / duration))
        let progress = 1 - pow(1 - elapsed, 3)
        return initialFill + ((filling ? 1 : 0) - initialFill) * progress
    }

    private var orientationTilt: Double {
        switch orientation {
        case .landscapeLeft: motion.y
        case .landscapeRight: -motion.y
        case .portraitUpsideDown: -motion.x
        default: motion.x
        }
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: reduceMotion)) { tick in
            let fill = reduceMotion ? (active ? 1.0 : 0.0) : level(at: tick.date, filling: active)
            Canvas { context, size in
                let t = reduceMotion ? 0 : tick.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 4096)
                let phase = Double(seed & 255) * 0.19
                let slope = reduceMotion ? 0 : min(1, max(-1, delayedTilt * 1.58 / 0.46))
                let base = size.height * (1 - fill * 2 / 3)
                let blue = Color(rgb: 0x1E9ABD).mix(with: accent, by: 0.26)
                let glint = Color(rgb: 0xB2F6FF).mix(with: accent, by: 0.20)
                func boundary(_ x: CGFloat) -> CGFloat {
                    let waves = sin(x * 2 * .pi + t * 2.2 + phase) + 0.42 * sin(x * 5 * .pi - t * 2.9)
                    return max(0, min(size.height, base - (x - 0.5) * slope * size.height * 0.62 * fill + waves * size.height * 0.035 * fill))
                }
                var surface = Path()
                surface.move(to: CGPoint(x: 0, y: boundary(0)))
                for segment in 1...28 {
                    let x = CGFloat(segment) / 28
                    surface.addLine(to: CGPoint(x: size.width * x, y: boundary(x)))
                }
                var water = surface
                water.addLine(to: CGPoint(x: size.width, y: size.height))
                water.addLine(to: CGPoint(x: 0, y: size.height))
                water.closeSubpath()
                context.fill(water, with: .linearGradient(.init(colors: [glint.opacity(0.32), blue.opacity(0.58)]),
                                                          startPoint: CGPoint(x: 0, y: base),
                                                          endPoint: CGPoint(x: 0, y: size.height)))
                context.stroke(surface, with: .linearGradient(.init(colors: [.clear, glint.opacity(0.90), .clear]),
                                                               startPoint: .zero, endPoint: CGPoint(x: size.width, y: 0)),
                               lineWidth: 0.9)
                var bubbles = context
                bubbles.clip(to: water)
                for index in 0..<9 {
                    let x = 0.10 + Double(index) * 0.10 + sin(phase + Double(index)) * 0.032
                    let life = (t * (0.13 + Double(index % 4) * 0.04) + Double(index) * 0.19)
                        .truncatingRemainder(dividingBy: 1)
                    let radius = 0.65 + Double(index % 3) * 0.45
                    let alpha = min(1, life * 6, (1 - life) * 5) * 0.48
                    let y = size.height - (size.height - boundary(x)) * life
                    let circle = CGRect(x: size.width * x - radius, y: y - radius, width: radius * 2, height: radius * 2)
                    bubbles.stroke(Path(ellipseIn: circle), with: .color(glint.opacity(alpha)), lineWidth: 0.65)
                }
            }
        }
        .clipShape(Capsule())
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .onChange(of: active) { old, _ in
            let now = Date.now
            initialFill = level(at: now, filling: old)
            changedAt = now
        }
        .onChange(of: orientationTilt, initial: true) {
            withAnimation(reduceMotion ? nil : .easeOut(duration: Double(seed & 255) * 0.18 / 255)) {
                delayedTilt = orientationTilt
            }
        }
    }
}


private struct ConversationBottomInsetKey: EnvironmentKey {
    static let defaultValue: CGFloat = 0
}

extension EnvironmentValues {
    var conversationBottomInset: CGFloat {
        get { self[ConversationBottomInsetKey.self] }
        set { self[ConversationBottomInsetKey.self] = newValue }
    }
}

struct ConversationHistoryLayout {
    static func composerDrop(bottomInset: CGFloat, editing: Bool) -> CGFloat {
        guard !editing, bottomInset > 0, bottomInset <= 44 else { return 0 }
        return min(18, bottomInset * 0.55)
    }

    let viewportHeight: CGFloat
    let topPadding: CGFloat
    let fadeDepth: CGFloat
    let counterInset: CGFloat

    init(viewportHeight: CGFloat, headerHeight: CGFloat, composerHeight: CGFloat, counterCount: Int = 0) {
        counterInset = CGFloat(max(0, counterCount)) * 54
        self.viewportHeight = viewportHeight
        topPadding = headerHeight + 4
        fadeDepth = composerHeight
    }
}

private struct ConversationHistoryInsets: AnimatableModifier {
    let viewportHeight: CGFloat
    let topPadding: CGFloat
    let followingEnd: Bool
    var composerHeight: CGFloat
    var counterInset: CGFloat

    var animatableData: AnimatablePair<CGFloat, CGFloat> {
        get { AnimatablePair(composerHeight, counterInset) }
        set { composerHeight = newValue.first; counterInset = newValue.second }
    }

    func body(content: Content) -> some View {
        let bottomPadding = max(0, composerHeight) + 12 + max(0, counterInset)
        VStack(spacing: 0) {
            Spacer(minLength: 0)
            content
        }
        .frame(minHeight: max(0, viewportHeight - topPadding - bottomPadding))
        // The scroll view can apply its bottom anchor a frame after the composer
        // moves. Compensate only for the outstanding distance in this frame.
        .visualEffect { rows, geometry in
            let bottom = geometry.frame(in: .scrollView(axis: .vertical)).maxY
            let overlap = max(0, bottom + bottomPadding - viewportHeight)
            return rows.offset(y: followingEnd ? -min(overlap, bottomPadding) : 0)
        }
        .padding(.top, topPadding)
        .padding(.bottom, bottomPadding)
    }
}

extension View {
    func fitConversationHistory(_ layout: ConversationHistoryLayout, followingEnd: Bool) -> some View {
        modifier(ConversationHistoryInsets(viewportHeight: layout.viewportHeight, topPadding: layout.topPadding,
                                          followingEnd: followingEnd,
                                          composerHeight: layout.fadeDepth, counterInset: layout.counterInset))
            .animation(.easeInOut(duration: 0.22), value: layout.counterInset)
    }
}

struct ConversationRows<Row: Identifiable, Content: View>: View {
    let rows: [Row]
    @ViewBuilder let content: (Row) -> Content

    var body: some View {
        // A lazy stack estimates the size of an inserted row before it is measured.
        // Keep a small, measured tail so that the estimate cannot move the viewport.
        let tailCount = min(12, rows.count)
        ForEach(rows.dropLast(tailCount), content: content)
        VStack(spacing: 0) {
            ForEach(rows.suffix(tailCount), content: content)
        }
    }
}

struct ConversationArrivals {
    private var ids = Set<String>()
    private var observedAt = Date.distantPast

    mutating func record(_ newestFirst: [String], after previous: String?) {
        let fresh = newestFirst.prefix { $0 != previous }
        guard !fresh.isEmpty else { return }
        let now = Date.now
        if now.timeIntervalSince(observedAt) > 0.35 { ids.removeAll(keepingCapacity: true) }
        ids.formUnion(fresh)
        observedAt = now
    }

    func contains(_ id: String) -> Bool {
        ids.contains(id) && Date.now.timeIntervalSince(observedAt) < 0.35
    }
}

private struct MessageEntranceLayout: Layout {
    var progress: CGFloat
    let gap: CGFloat
    var animatableData: CGFloat {
        get { progress }
        set { progress = newValue }
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let size = subviews[0].sizeThatFits(.init(width: proposal.width, height: nil))
        return CGSize(width: size.width, height: max(1, (size.height + gap) * progress))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews[0].place(at: CGPoint(x: bounds.minX, y: bounds.minY + gap * progress),
                          anchor: .topLeading, proposal: .init(width: bounds.width, height: nil))
    }
}

// Crop the rising row only during insertion. A settled row needs room for
// the press transform and its shadow without changing the scroll layout.
private struct MessageEntranceClip: Shape {
    var progress: CGFloat

    var animatableData: CGFloat {
        get { progress }
        set { progress = newValue }
    }

    func path(in rect: CGRect) -> Path {
        guard progress >= 1 else { return Path(rect) }
        return Path(rect.insetBy(dx: -max(12, rect.width * 0.04),
                                 dy: -max(12, rect.height * 0.04)))
    }
}

private struct MessageEntrance: ViewModifier {
    let duration: Double
    let arriving: Bool
    let gap: CGFloat
    @State private var appeared = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        let hidden = arriving && !appeared && !reduceMotion
        let progress: CGFloat = hidden ? 0 : 1
        MessageEntranceLayout(progress: progress, gap: gap) {
            content.opacity(progress)
        }
        .clipShape(MessageEntranceClip(progress: progress))
        .onAppear {
            guard !appeared else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: duration)) { appeared = true }
        }
    }
}

extension View {
    func messageEntrance(_ arriving: Bool, gap: CGFloat, duration: Double = 0.34) -> some View {
        modifier(MessageEntrance(duration: duration, arriving: arriving, gap: gap))
    }
}

struct ConversationEndJump: Equatable {
    private(set) var generation = 0
    private(set) var interruptsScroll = false

    private(set) var verifyAfterLayout = false

    mutating func request(interruptingScroll: Bool = false, verifyAfterLayout: Bool = false) {
        generation &+= 1
        interruptsScroll = interruptingScroll
        self.verifyAfterLayout = verifyAfterLayout
    }

    func needsScroll(atEnd: () -> Bool) async -> Bool {
        guard verifyAfterLayout else {
            await Task.yield()
            return !Task.isCancelled
        }
        // Let the new row and the shrinking composer finish their animations.
        do { try await Task.sleep(for: .milliseconds(360)) } catch { return false }
        return !Task.isCancelled && !atEnd()
    }
}

private struct ConversationEndLayout: Equatable {
    let fade: CGFloat
    let atEnd: Bool
    let nearEnd: Bool
    let canScroll: Bool

    init(_ geometry: ScrollGeometry, nearby: CGFloat) {
        let endOffset = geometry.conversationEndOffset
        let distance = endOffset - geometry.contentOffset.y
        fade = min(1, max(0, distance / 96))
        canScroll = endOffset + geometry.contentInsets.top > 2
        atEnd = !canScroll || distance <= 2
        nearEnd = !canScroll || distance <= nearby
    }
}

private struct ConversationEndObserver: ViewModifier {
    let depth: CGFloat
    let nearby: CGFloat
    let pinned: Bool
    let scrolling: Bool
    @Binding var nearEnd: Bool
    @Binding var atEnd: Bool
    @Binding var canScroll: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var fade: CGFloat = 0

    func body(content: Content) -> some View {
        let amount = pinned ? 0 : fade
        content
            .onScrollGeometryChange(for: ConversationEndLayout.self) {
                ConversationEndLayout($0, nearby: nearby)
            } action: { _, current in
                if fade != current.fade { fade = current.fade }
                if nearEnd != current.nearEnd { nearEnd = current.nearEnd }
                if atEnd != current.atEnd { atEnd = current.atEnd }
                if canScroll != current.canScroll { canScroll = current.canScroll }
            }
            .oceanScrollBottomFade(depth: depth * amount)
            .animation(reduceMotion || scrolling ? nil : .easeOut(duration: 0.34), value: amount)
    }
}

extension View {
    func observeConversationEnd(depth: CGFloat, nearby: CGFloat, pinned: Bool, scrolling: Bool,
                                nearEnd: Binding<Bool>, atEnd: Binding<Bool>, canScroll: Binding<Bool>) -> some View {
        modifier(ConversationEndObserver(depth: depth, nearby: nearby, pinned: pinned, scrolling: scrolling,
                                         nearEnd: nearEnd, atEnd: atEnd, canScroll: canScroll))
    }
}

extension ScrollGeometry {
    var conversationEndOffset: CGFloat {
        max(-contentInsets.top, contentSize.height + contentInsets.bottom - containerSize.height)
    }

    var isAtConversationEnd: Bool { conversationEndOffset - contentOffset.y <= 2 }
}
