import AVFoundation
import SwiftUI

struct CirclePreviewBounds: PreferenceKey {
    static let defaultValue: [String: Anchor<CGRect>] = [:]

    static func reduce(value: inout [String: Anchor<CGRect>], nextValue: () -> [String: Anchor<CGRect>]) {
        value.merge(nextValue()) { _, latest in latest }
    }
}

struct CirclePreviewSelection {
    var active: String?

    func target(frames: [String: CGRect], viewport: CGRect, focus: CGFloat?,
                newest: String?, scrolling: Bool) -> String? {
        guard viewport.height > 0 else { return nil }
        func exposure(_ frame: CGRect) -> CGFloat {
            viewport.intersection(frame).height / max(1, min(frame.height, viewport.height))
        }
        let y = focus.map { min(viewport.maxY, max(viewport.minY, $0)) } ?? viewport.midY
        let closest = frames.lazy.filter { viewport.intersects($0.value) && exposure($0.value) >= 0.55 }
            .min { (abs($0.value.midY - y), $0.key) < (abs($1.value.midY - y), $1.key) }

        if focus != nil, let closest, closest.value.minY...closest.value.maxY ~= y { return closest.key }
        if let newest, let frame = frames[newest], viewport.intersects(frame), exposure(frame) >= 0.55 { return newest }
        if let active, let frame = frames[active], viewport.intersects(frame), exposure(frame) >= 0.35 {
            guard let closest else { return active }
            if abs(frame.midY - y) - abs(closest.value.midY - y) < viewport.height * 0.14 { return active }
        }
        if scrolling && focus == nil { return nil }
        return closest?.key
    }
}

struct CirclePresentation {
    let id: String
    private let file: OpenedAttachment
    var url: URL { file.url }
    let poster: UIImage?
    let player: AVPlayer
    let outgoing: Bool
    var closing = false

    init(id: String, file: OpenedAttachment, poster: UIImage?, outgoing: Bool = true) {
        self.outgoing = outgoing
        self.id = id
        self.file = file
        self.poster = poster
        self.player = AVPlayer(url: file.url)
    }
}

struct CirclePresentationLayer: ViewModifier {
    @Binding var presentation: CirclePresentation?
    @Binding var previews: CirclePreviewSelection
    let focus: CGFloat?
    let newest: String?
    let allowPreview: Bool
    let scrolling: Bool
    let topInset: CGFloat
    let bottomInset: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content.overlayPreferenceValue(CirclePreviewBounds.self) { anchors in
            GeometryReader { geometry in
                let global = geometry.frame(in: .global)
                let viewport = CGRect(x: global.minX, y: global.minY + topInset, width: global.width,
                                      height: max(0, global.height - topInset - bottomInset))
                let target = allowPreview && !reduceMotion ? previews.target(
                    frames: anchors.mapValues { geometry[$0].standardized.offsetBy(dx: global.minX, dy: global.minY) },
                    viewport: viewport, focus: focus, newest: newest, scrolling: scrolling
                ) : nil
                Color.clear
                    .allowsHitTesting(false)
                    .task(id: target) {
                        guard let target else { previews.active = nil; return }
                        guard previews.active != target else { return }
                        do { try await Task.sleep(for: .milliseconds(target == newest ? 45 : 110)) }
                        catch { return }
                        previews.active = target
                    }
                if let presentation {
                    let source = anchors[presentation.id].map { geometry[$0].standardized }
                    let messageViewport = viewport.offsetBy(dx: -global.minX, dy: -global.minY)
                    ExpandedVideoCircle(presentation: presentation, source: source,
                                        messageViewport: messageViewport, scrolling: scrolling, requestClose: {
                        self.presentation?.closing = true
                    }, didClose: {
                        if self.presentation?.id == presentation.id { self.presentation = nil }
                    })
                    .id(presentation.id)
                }
            }
            .allowsHitTesting(presentation != nil)
        }
    }
}

private final class CirclePreviewPage: Sendable {
    static let framesPerSecond = 24
    static let maximumSeconds = 10.0
    static let pageSize = 16

    static func startFrame(containing cursor: Int) -> Int {
        cursor == 0 ? 0 : 1 + (cursor - 1) / pageSize * pageSize
    }

    static func endFrame(start: Int, total: Int) -> Int {
        min(total, start + (start == 0 ? 1 : pageSize))
    }
    static let cache: NSCache<NSString, CirclePreviewPage> = {
        let cache = NSCache<NSString, CirclePreviewPage>()
        cache.totalCostLimit = 12 * 1024 * 1024
        return cache
    }()

    let startFrame: Int
    let frames: [CGImage]

    init(startFrame: Int, frames: [CGImage]) {
        self.startFrame = startFrame
        self.frames = frames
    }

    static func prepare(_ generator: AVAssetImageGenerator, digest: String, start: Int, total: Int) async -> CirclePreviewPage? {
        let key = "\(digest)/\(start)" as NSString
        if let page = cache.object(forKey: key) { return page }
        guard !Task.isCancelled, start < total else { return nil }

        let end = endFrame(start: start, total: total)
        let times = (start..<end).map { CMTime(value: Int64($0), timescale: Int32(framesPerSecond)) }
        var frames: [Int: CGImage] = [:]
        for await result in generator.images(for: times) {
            guard !Task.isCancelled else { generator.cancelAllCGImageGeneration(); return nil }
            if case let .success(requestedTime, image, _) = result {
                let index = Int((requestedTime.seconds * Double(framesPerSecond)).rounded())
                frames[index] = image
            }
        }
        guard !Task.isCancelled, var previous = frames.min(by: { $0.key < $1.key })?.value else { return nil }
        let ordered = (start..<end).map { index in
            if let frame = frames[index] { previous = frame }
            return previous
        }
        let page = CirclePreviewPage(startFrame: start, frames: ordered)
        let cost = frames.values.reduce(0) { $0 + $1.bytesPerRow * $1.height }
        cache.setObject(page, forKey: key, cost: cost)
        return page
    }
}

struct InlineVideoCircle: View {
    let reference: ChatEvent.AttachmentReference
    let size: CGFloat
    var revision = 0
    var motionPreview = false
    var hidden = false
    var sourceID: String? = nil
    var outgoing = true
    var onActions: (() -> Void)? = nil
    var selecting = false
    var atVisibleTail = false
    let open: (OpenedAttachment, UIImage?) -> Void
    let load: () async throws -> Data?

    @AppStorage("loopHistoryMedia") private var loopHistoryMedia = true
    @AppStorage("videoPorthole") private var porthole = PortholeStyle.thin.rawValue
    @AppStorage("circleBubbles") private var bubbles = CircleBubblesMode.audio.rawValue
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.preparesConversationMedia) private var preparesMedia
    @Environment(\.conversationMediaViewport) private var viewport
    @State private var visible = false
    @State private var scrollVisible = false
    @AppStorage(MediaPreviewCache.decryptedAttachmentsKey) private var keepDecrypted = false
    @State private var openedFile: OpenedAttachment?
    @State private var opening = false
    @State private var poster: UIImage?
    @State private var previewPage: CirclePreviewPage?
    @State private var pageStarted: Date?
    @State private var previewVisible = false
    @State private var previewCompleted = false
    @State private var previewCursor = 0
    @State private var lastPreviewFrame: UIImage?
    @State private var previewScale: CGFloat = 1
    @State private var unavailable = false
    @State private var sound = CircleSoundEnvelope.silent
    private let colors = OceanColors()

    var body: some View {
        let url = openedFile?.url
        let inView = viewport == nil || visible || scrollVisible || motionPreview || atVisibleTail
        let shouldPrepare = inView && (preparesMedia || atVisibleTail)
        let animate = inView && url != nil && !reduceMotion && (motionPreview || atVisibleTail) && !hidden && scenePhase == .active
        let image = lastPreviewFrame ?? poster
        let thumbnail = Group {
            ZStack {
                colors.background
                if let image { Image(uiImage: image).resizable().scaledToFill() }
                else if !previewVisible {
                    if unavailable {
                        VStack(spacing: 5) {
                            Image(systemName: "arrow.clockwise")
                            Text("Повторить загрузку").font(.caption2).multilineTextAlignment(.center)
                        }.foregroundStyle(colors.secondary).padding(10)
                    }
                    else { ProgressView().tint(colors.accent) }
                }
            }
            .frame(width: size, height: size)
            .clipShape(Circle())
            .overlay {
                if animate, let previewPage, let pageStarted {
                    let fps = Double(CirclePreviewPage.framesPerSecond)
                    TimelineView(.periodic(from: pageStarted, by: 1 / fps)) { timeline in
                        let elapsed = max(0, timeline.date.timeIntervalSince(pageStarted))
                        let index = min(previewPage.frames.count - 1, Int(elapsed * fps))
                        ZStack {
                            Image(decorative: previewPage.frames[index], scale: 1).resizable().scaledToFill()
                                .frame(width: size, height: size).clipShape(Circle())
                            if bubbles != CircleBubblesMode.off.rawValue {
                                CirclePlaybackBubbles(mode: CircleBubblesMode(rawValue: bubbles) ?? .audio,
                                                     time: Double(previewPage.startFrame + index) / fps, sound: sound)
                            }
                        }
                    }
                    .opacity(previewVisible ? 1 : 0)
                    .allowsHitTesting(false)
                }
            }
            .overlay { CirclePorthole(style: PortholeStyle(rawValue: porthole) ?? .thin, messageTint: outgoing ? colors.outgoing : colors.surface) }
            .contentShape(Circle())
        }
        .gesture(LongPressGesture(minimumDuration: 0.38, maximumDistance: 12)
            .exclusively(before: TapGesture()).onEnded { result in
                switch result {
                case .first: onActions?()
                case .second:
                    if selecting { onActions?() }
                    else if !opening { opening = true }
                }
            })
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { if selecting { onActions?() } else { opening = true } }
        .accessibilityAction(named: Text("Действия с сообщением")) { onActions?() }
        .accessibilityLabel(unavailable ? "Видеокружок недоступен. Повторить загрузку" : "Открыть видеокружок")
        .frame(width: size, height: size)
        thumbnail
        .scaleEffect(previewScale)
        .opacity(hidden ? 0 : 1)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: hidden)
        .accessibilityHidden(hidden)
        .anchorPreference(key: CirclePreviewBounds.self, value: .bounds) { anchor in
            guard let sourceID else { return [:] }
            return [sourceID: anchor]
        }
        .onScrollVisibilityChange(threshold: 0.35) { shown in
            scrollVisible = shown
        }
        .onConversationMediaVisibility(0.35) { shown in
            visible = shown
            if !shown && !motionPreview && !scrollVisible && !atVisibleTail { resetPreview(resume: false) }
        }
        .padding(.top, CirclePlaybackBubbles.headroom(for: size))
        .task(id: "\(shouldPrepare):\(keepDecrypted):\(unavailable ? revision : 0)") {
            if let openedFile, openedFile.isTemporary == keepDecrypted {
                resetPreview()
                self.openedFile = nil
            }
            guard shouldPrepare, openedFile == nil else { return }
            do { try await Task.sleep(for: .milliseconds(120)) } catch { return }
            await prepare()
        }
        .task(id: inView ? url : nil) {
            guard inView, let file = openedFile, poster == nil else { return }
            defer { withExtendedLifetime(file) {} }
            let image = await ChatVideoPlayer.preparePoster(file.url, maximumSize: 192)
            guard !Task.isCancelled else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.18)) { poster = image }
        }
        .task(id: opening) {
            guard opening else { return }
            defer { opening = false }
            do {
                let ready: OpenedAttachment
                if let file = openedFile { ready = file.isTemporary ? try await MediaPreviewCache.materializePreview(reference, load: load) : file }
                else { ready = try await MediaPreviewCache.materializePreview(reference, load: load) }
                unavailable = false
                openedFile = ready
                if poster == nil { poster = await ChatVideoPlayer.preparePoster(ready.url) }
                guard !Task.isCancelled else { return }
                open(ready, poster)
            } catch {
                unavailable = true
            }
        }
        .task(id: animate) {
            if animate, let file = openedFile {
                await playPreview(file)
            } else {
                resetPreview(resume: inView)
            }
        }
        .task(id: previewPage != nil && bubbles == CircleBubblesMode.audio.rawValue) {
            guard previewPage != nil, bubbles == CircleBubblesMode.audio.rawValue,
                  sound.levels.isEmpty, let file = openedFile else { return }
            if let envelope = try? await CircleSoundEnvelope.read(file.url, duration: CirclePreviewPage.maximumSeconds), !Task.isCancelled { sound = envelope }
        }
        .onDisappear {
            resetPreview()
            if openedFile?.isTemporary == true { openedFile = nil }
        }
    }

    private func resetPreview(resume: Bool = false) {
        if resume, let previewPage, let pageStarted {
            let elapsed = max(0, Date.now.timeIntervalSince(pageStarted))
            let index = min(previewPage.frames.count - 1, Int(elapsed * Double(CirclePreviewPage.framesPerSecond)))
            previewCursor = previewPage.startFrame + index
            lastPreviewFrame = UIImage(cgImage: previewPage.frames[index])
        } else if !resume {
            previewCursor = 0
            previewCompleted = false
            lastPreviewFrame = nil
        }
        previewPage = nil
        pageStarted = nil
        previewVisible = false
        previewScale = 1
    }

    private func prepare() async {
        guard openedFile == nil else { return }
        do {
            let file = try await MediaPreviewCache.materializePreview(reference, load: load)
            guard !Task.isCancelled else { return }
            if poster == nil { poster = ChatVideoPlayer.cachedPoster(file.url) }
            openedFile = file
            unavailable = false
        } catch {
            if !Task.isCancelled { unavailable = true }
        }
    }

    private func playPreview(_ file: OpenedAttachment) async {
        defer { withExtendedLifetime(file) {} }
        guard !previewCompleted else { return }
        let asset = AVURLAsset(url: file.url)
        guard let duration = try? await asset.load(.duration), duration.seconds.isFinite,
              duration.seconds > 0, !Task.isCancelled else { return }
        let fps = Double(CirclePreviewPage.framesPerSecond)
        let total = Int((min(duration.seconds, CirclePreviewPage.maximumSeconds) * fps).rounded(.up))
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 192, height: 192)
        generator.requestedTimeToleranceBefore = CMTime(value: 1, timescale: 48)
        generator.requestedTimeToleranceAfter = CMTime(value: 1, timescale: 48)
        let digest = reference.sha256
        let cursor = previewCursor
        let start = CirclePreviewPage.startFrame(containing: cursor)
        var page = await CirclePreviewPage.prepare(generator, digest: digest, start: start, total: total)
        guard !Task.isCancelled else { return }
        if page == nil {
            generator.requestedTimeToleranceBefore = .positiveInfinity
            generator.requestedTimeToleranceAfter = .positiveInfinity
            page = await CirclePreviewPage.prepare(generator, digest: digest, start: start, total: total)
        }
        guard let firstFrame = page?.frames.first, !Task.isCancelled else { return }
        if poster == nil { poster = UIImage(cgImage: firstFrame) }

        // Hold the poster until two display pages are ready. The one-frame poster
        // is not counted as a display page when the clip has more frames.
        if start == 0, total > 1 {
            page = await CirclePreviewPage.prepare(generator, digest: digest, start: 1, total: total) ?? page
        }
        let preloadStart = page.map { $0.startFrame + $0.frames.count } ?? total
        var buffered = await CirclePreviewPage.prepare(generator, digest: digest, start: preloadStart, total: total)
        guard !Task.isCancelled else { return }
        if cursor == 0 {
            withAnimation(.easeIn(duration: 0.10)) { previewScale = 0.97 }
            do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
            guard !Task.isCancelled else { return }
            withAnimation(.spring(response: 0.29, dampingFraction: 0.68)) { previewScale = 1 }
        }

        var filling: Task<CirclePreviewPage?, Never>?
        defer { filling?.cancel() }
        while let current = page {
            if filling == nil {
                let last = buffered ?? current
                let nextStart = last.startFrame + last.frames.count
                if nextStart < total {
                    filling = Task(priority: .utility) {
                        await CirclePreviewPage.prepare(generator, digest: digest, start: nextStart, total: total)
                    }
                }
            }

            let skipped = current.startFrame <= cursor && cursor < current.startFrame + current.frames.count && pageStarted == nil ? cursor - current.startFrame : 0
            previewPage = current
            pageStarted = .now.addingTimeInterval(-Double(skipped) / fps)
            if !previewVisible { withAnimation(.easeInOut(duration: 0.18)) { previewVisible = true } }
            do { try await Task.sleep(for: .seconds(Double(current.frames.count - skipped) / fps)) }
            catch { return }

            if let ready = buffered {
                page = ready
                buffered = nil
            } else if let next = filling {
                page = await withTaskCancellationHandler(operation: { await next.value }, onCancel: { next.cancel() })
                filling = nil
            } else if loopHistoryMedia && (motionPreview || atVisibleTail) && scenePhase == .active {
                page = await CirclePreviewPage.prepare(generator, digest: digest, start: 0, total: total)
            } else {
                page = nil
            }
            guard !Task.isCancelled else { return }
            if page == nil, let frame = current.frames.last { lastPreviewFrame = UIImage(cgImage: frame) }
        }
        previewCompleted = true
        previewPage = nil
        pageStarted = nil
    }

}

struct ExpandedVideoCircle: View {
    let presentation: CirclePresentation
    let source: CGRect?
    let messageViewport: CGRect
    let scrolling: Bool
    let requestClose: () -> Void
    let didClose: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var step = Step.source
    @State private var origin: CGRect?
    @State private var translucent = false
    private let colors = OceanColors()

    private enum Step {
        case source, narrowed, overshoot, expanded, shrinking, returned
    }

    var body: some View {
        GeometryReader { geometry in
            let viewport = CGRect(origin: .zero, size: geometry.size)
            let side = max(56, min(360, viewport.width - 48, viewport.height - 44))
            let center = CGRect(x: viewport.midX - side / 2, y: viewport.midY - side / 2, width: side, height: side)
            let sourceFrame = visibleSource(in: messageViewport)
            let initial = origin ?? sourceFrame ?? center.insetBy(dx: side * 0.24, dy: side * 0.24)
            let destination = sourceFrame ?? center.insetBy(dx: side * 0.24, dy: side * 0.24)
            let frame = animatedFrame(center: center, initial: initial, destination: destination)
            let ready = step == .expanded && !presentation.closing
            ZStack {
                Color.black.opacity(step == .expanded || step == .overshoot || step == .shrinking
                                    ? (translucent ? 0.08 : 0.28) : 0)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                CircleVideoPlayback(player: presentation.player, url: presentation.url, poster: presentation.poster,
                                    startsAutomatically: true, presentationReady: ready, outgoing: presentation.outgoing)
                    .frame(width: side, height: side)
                    .shadow(color: .black.opacity(0.24), radius: 12, y: 6)
                    .scaleEffect(reduceMotion ? 1 : max(0.01, frame.width / side))
                    .position(x: reduceMotion ? center.midX : frame.midX, y: reduceMotion ? center.midY : frame.midY)
                    .opacity(step == .returned ? 0 : (translucent && ready ? 0.68 : 1))
                    .allowsHitTesting(ready)
                    .accessibilityHidden(!ready)
                if ready {
                    Button(action: requestClose) {
                        Image(systemName: "xmark")
                            .font(.headline.weight(.semibold))
                            .frame(width: 44, height: 44)
                            .foregroundStyle(colors.foreground)
                            .oceanGlass(in: Circle(), tint: (presentation.outgoing ? colors.outgoing : colors.surface).mix(with: colors.accent, by: 0.3), role: .control)
                            .overlay { Circle().strokeBorder(colors.foreground.opacity(0.28), lineWidth: 1) }
                            .contentShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .shadow(color: .black.opacity(0.25), radius: 5, y: 3)
                    .accessibilityLabel("Закрыть видеокружок")
                    .position(x: min(viewport.maxX - 24, center.midX + side * 0.44),
                              y: max(viewport.minY + 24, center.midY - side * 0.44))
                    .transition(.opacity)
                }
            }
            .frame(width: viewport.width, height: viewport.height)
            .onChange(of: scrolling) {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.18)) {
                    translucent = ready && scrolling
                }
            }
            .task(id: presentation.closing) {
                if presentation.closing { await collapse() }
                else { await expand(from: initial) }
            }
        }
        .accessibilityAction(.escape, requestClose)
    }

    private func visibleSource(in viewport: CGRect) -> CGRect? {
        guard let source, source.midX.isFinite && source.midY.isFinite && source.width.isFinite && source.height.isFinite, source.width > 0, viewport.intersects(source) else { return nil }
        return source
    }

    private func animatedFrame(center: CGRect, initial: CGRect, destination: CGRect) -> CGRect {
        switch step {
        case .source: initial
        case .narrowed: initial.insetBy(dx: initial.width * 0.06, dy: initial.height * 0.06)
        case .overshoot: center.insetBy(dx: -center.width * 0.012, dy: -center.height * 0.012)
        case .expanded: center
        case .shrinking: destination.insetBy(dx: destination.width * 0.06, dy: destination.height * 0.06)
        case .returned: destination
        }
    }

    private func advance(to next: Step, duration: Double, animation: Animation) async throws {
        withAnimation(animation) { step = next }
        try await Task.sleep(for: .seconds(duration))
    }

    private func expand(from initial: CGRect) async {
        origin = initial
        if reduceMotion {
            step = .expanded
            return
        }
        do {
            try await Task.sleep(for: .milliseconds(20))
            try await advance(to: .narrowed, duration: 0.10, animation: .easeIn(duration: 0.10))
            try await advance(to: .overshoot, duration: 0.24, animation: .smooth(duration: 0.24))
            try await advance(to: .expanded, duration: 0.08, animation: .easeOut(duration: 0.08))
        } catch { return }
    }

    private func collapse() async {
        presentation.player.pause()
        if reduceMotion { didClose(); return }
        do {
            try await advance(to: .shrinking, duration: 0.24, animation: .smooth(duration: 0.24))
            try await advance(to: .returned, duration: 0.10, animation: .easeOut(duration: 0.10))
            didClose()
        } catch { return }
    }
}

struct CircleVideoPlayback: View {
    @AppStorage("videoPorthole") private var porthole = PortholeStyle.thin.rawValue
    @AppStorage("circleBubbles") private var bubbles = CircleBubblesMode.audio.rawValue
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var scenePhase
    private let colors = OceanColors()

    let player: AVPlayer
    let url: URL
    var poster: UIImage?
    var startsAutomatically = false
    var presentationReady = true
    var outgoing = true
    @State private var sound = CircleSoundEnvelope.silent
    @State private var playing = false
    @State private var advancing = false
    @State private var frameReady = false
    @State private var showMovie = false
    @State private var revealed = false
    @State private var started = false
    @State private var generatedPoster: UIImage?
    @State private var position = 0.0
    @State private var scrub: Double?
    @State private var resumeAfterSeek = false
    @State private var seeking = false

    var body: some View {
        let style = PortholeStyle(rawValue: porthole) ?? .thin
        let mode = CircleBubblesMode(rawValue: bubbles) ?? .audio
        let thumbnail = poster ?? generatedPoster
        let duration = player.currentItem?.duration.seconds ?? 0
        let canSeek = revealed && frameReady && presentationReady && duration.isFinite && duration > 0
        Button(action: toggle) {
            ZStack {
                colors.background
                if let thumbnail {
                    Image(uiImage: thumbnail).resizable().scaledToFill()
                } else if !showMovie {
                    ProgressView().tint(colors.accent)
                }
                MovieSurface(player: player) { frameReady = true }
                    .opacity(showMovie ? 1 : 0.001)
                    .allowsHitTesting(false)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipShape(Circle())
            .overlay { if thumbnail != nil || showMovie { CirclePorthole(style: style, messageTint: outgoing ? colors.outgoing : colors.surface) } }
            .overlay {
                if revealed && presentationReady && !playing && scrub == nil {
                    Image(systemName: "play.fill").font(.title.weight(.semibold))
                        .foregroundStyle(.white).shadow(radius: 3)
                }
            }
            .overlay {
                if playing && !reduceMotion {
                    TimelineView(.animation(minimumInterval: 0.05)) { _ in
                        CirclePlaybackBubbles(mode: mode, time: currentTime, sound: sound)
                    }
                    .allowsHitTesting(false)
                }
            }
            .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .allowsHitTesting(revealed && presentationReady && !seeking)
        .accessibilityHidden(!revealed || !presentationReady)
        .accessibilityLabel(playing ? "Пауза видеокружка" : "Воспроизвести видеокружок")
        .overlay {
            if canSeek {
                TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !advancing)) { _ in
                    let fraction = min(1, max(0, (scrub ?? (playing ? currentTime : position)) / duration))
                    seekRing(fraction: fraction, duration: duration, rim: style.proportions.rim)
                }
            }
        }
        .onReceive(player.publisher(for: \.status, options: [.initial, .new])) { status in
            guard status == .readyToPlay, !frameReady, !playing else { return }
            player.preroll(atRate: 1) { _ in }
        }
        .onReceive(player.publisher(for: \.timeControlStatus, options: [.initial, .new])) { status in
            advancing = status == .playing
        }
        .onChange(of: presentationReady) {
            if !presentationReady {
                player.cancelPendingPrerolls()
                pause()
                scrub = nil
            }
        }
        .onChange(of: scenePhase) { if scenePhase != .active { pause() } }
        .task(id: presentationReady && frameReady) {
            guard presentationReady && frameReady && !revealed else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) { showMovie = true }
            if !reduceMotion {
                do { try await Task.sleep(for: .milliseconds(220)) } catch { return }
            }
            revealed = true
            if !started && startsAutomatically && scenePhase == .active {
                started = true
                play()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime)) { notification in
            guard let item = notification.object as? AVPlayerItem, item === player.currentItem else { return }
            pause()
            if duration.isFinite { position = duration }
        }
        .task(id: url) {
            guard poster == nil && !showMovie else { return }
            generatedPoster = await ChatVideoPlayer.preparePoster(url)
        }
        .task(id: bubbles) {
            guard mode == .audio, !reduceMotion, sound.levels.isEmpty else { return }
            if let envelope = try? await CircleSoundEnvelope.read(url), !Task.isCancelled { sound = envelope }
        }
        .onDisappear { pause() }
    }

    private func seekRing(fraction: Double, duration: Double, rim: Double) -> some View {
        GeometryReader { geometry in
            let side = min(geometry.size.width, geometry.size.height)
            let radius = max(1, side / 2 * (1 - rim) - 6)
            let center = CGPoint(x: geometry.size.width / 2, y: geometry.size.height / 2)
            let angle = fraction * 2 * Double.pi - Double.pi / 2
            let showsThumb = !playing || scrub != nil
            let width: CGFloat = showsThumb ? 4 : 1.5
            ZStack {
                Circle().stroke(.black.opacity(showsThumb ? 0.55 : 0.24), lineWidth: width)
                    .frame(width: radius * 2, height: radius * 2)
                    .position(center)
                Circle().trim(from: 0, to: fraction)
                    .stroke((outgoing ? colors.outgoing : colors.surface).mix(with: colors.accent, by: 0.4),
                            style: StrokeStyle(lineWidth: width, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .frame(width: radius * 2, height: radius * 2)
                    .position(center)
                if showsThumb {
                    Circle().fill((outgoing ? colors.outgoing : colors.surface).mix(with: .white, by: 0.4))
                        .overlay { Circle().strokeBorder(.black.opacity(0.6), lineWidth: 1) }
                        .frame(width: 11, height: 11)
                        .position(x: center.x + cos(angle) * radius, y: center.y + sin(angle) * radius)
                        .transition(.scale.combined(with: .opacity))
                }
            }
            .frame(width: geometry.size.width, height: geometry.size.height)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: showsThumb)
            .contentShape(CircleSeekBand(radius: radius), eoFill: true)
            .allowsHitTesting(showsThumb)
            .gesture(DragGesture(minimumDistance: 0)
                .onChanged { value in
                    if scrub == nil {
                        guard !seeking else { return }
                        resumeAfterSeek = playing
                        pause()
                    }
                    let bearing = atan2(value.location.y - center.y, value.location.x - center.x) + .pi / 2
                    let portion = (bearing + 2 * .pi).truncatingRemainder(dividingBy: 2 * .pi) / (2 * .pi)
                    scrub = portion * duration
                }
                .onEnded { _ in
                    if let scrub { seek(to: scrub, resume: resumeAfterSeek) }
                })
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Перемотка видеокружка")
        .accessibilityValue(Text(Double(fraction), format: .percent.precision(.fractionLength(0))))
        .accessibilityAdjustableAction { direction in
            guard !seeking else { return }
            let change = direction == .increment ? 0.1 : -0.1
            seek(to: min(1, max(0, fraction + change)) * duration, resume: playing)
        }
    }

    private var currentTime: Double {
        let time = player.currentTime().seconds
        return time.isFinite ? max(0, time) : 0
    }

    private func seek(to time: Double, resume: Bool) {
        pause()
        seeking = true
        position = time
        scrub = nil
        player.seek(to: CMTime(seconds: time, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero) { success in
            Task { @MainActor in
                seeking = false
                if success && resume && presentationReady && scenePhase == .active { play() }
            }
        }
    }

    private func pause() {
        if playing { position = currentTime }
        player.pause()
        playing = false
    }

    private func play() {
        player.play()
        playing = true
    }

    private func toggle() {
        guard revealed, presentationReady, !seeking else { return }
        if playing { pause(); return }
        let length = player.currentItem?.duration.seconds ?? 0
        if length.isFinite && length > 0 && max(position, currentTime) >= length - 0.06 {
            seek(to: 0, resume: true)
        } else {
            play()
        }
    }
}

private struct CircleSeekBand: Shape {
    let radius: CGFloat

    func path(in rect: CGRect) -> Path {
        var path = Path()
        for edge in [radius + 18, max(0, radius - 18)] {
            path.addEllipse(in: CGRect(x: rect.midX - edge, y: rect.midY - edge, width: 2 * edge, height: 2 * edge))
        }
        return path
    }
}

struct MovieSurface: UIViewRepresentable {
    let player: AVPlayer
    var gravity: AVLayerVideoGravity = .resizeAspectFill
    let ready: () -> Void

    final class Coordinator {
        var observation: NSKeyValueObservation?
        var onReady: (() -> Void)?

        func bind(_ layer: AVPlayerLayer, to player: AVPlayer) {
            observation?.invalidate()
            layer.player = player
            observation = layer.observe(\.isReadyForDisplay, options: [.initial, .new]) { [weak self, weak player] layer, _ in
                guard layer.isReadyForDisplay else { return }
                DispatchQueue.main.async { [weak layer] in
                    guard let layer, let player, layer.player === player, layer.isReadyForDisplay else { return }
                    self?.onReady?()
                }
            }
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> Surface {
        let view = Surface()
        updateUIView(view, context: context)
        return view
    }

    func updateUIView(_ uiView: Surface, context: Context) {
        context.coordinator.onReady = ready
        uiView.video.videoGravity = gravity
        if uiView.video.player !== player { context.coordinator.bind(uiView.video, to: player) }
    }

    final class Surface: UIView {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var video: AVPlayerLayer { layer as! AVPlayerLayer }
    }
}
