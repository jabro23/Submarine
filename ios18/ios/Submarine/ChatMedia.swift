import AVFoundation
import AVKit
import SwiftUI
import UniformTypeIdentifiers

enum AudioEndAction: String, CaseIterable {
    case stop, next, repeatTrack

    var title: String {
        switch self {
        case .stop: "Остановить воспроизведение"
        case .next: "Включить следующий файл"
        case .repeatTrack: "Повторить текущий файл"
        }
    }
}

@MainActor
final class VoicePlayback: NSObject, ObservableObject, AVAudioPlayerDelegate {
    static let shared = VoicePlayback()

    @Published private(set) var track: String?
    @Published private(set) var playing = false
    @Published private(set) var failed = false
    @Published private(set) var loading = false
    @Published private(set) var meter: VoiceAnalysis?
    @Published private(set) var title = "Голосовое сообщение"
    @Published private(set) var seekVersion = 0

    struct Item {
        let id: String
        let title: String
        let isVoiceMessage: Bool
        let load: () async throws -> Data?
    }

    @Published private var playlist: [Item] = []
    private var playlistTask: Task<Void, Never>?
    private var loadTask: Task<Void, Never>?
    private var player: AVAudioPlayer?
    private var analysis: Task<Void, Never>?
    private var isVoiceMessage = false
    @Published private(set) var musicTempo: Double?
    var musicTrack: String? { isVoiceMessage || player == nil ? nil : track }
    private(set) var finished = false

    var position: TimeInterval { finished ? duration : (player?.currentTime ?? 0) }
    var duration: TimeInterval { player?.duration ?? 0 }

    func analyzeMusicTempo() async {
        guard let id = musicTrack, let data = player?.data else { return }
        let work = Task.detached(priority: .utility) { [weak self] in
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".audio")
            defer { try? FileManager.default.removeItem(at: url) }
            guard (try? data.write(to: url, options: .completeFileProtection)) != nil,
                  let file = try? AVAudioFile(forReading: url, commonFormat: .pcmFormatFloat32, interleaved: false) else { return }
            let rate = file.processingFormat.sampleRate
            guard (4000...192000).contains(rate), let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat,
                frameCapacity: AVAudioFrameCount(rate * 0.02)) else { return }
            while !Task.isCancelled {
                guard let time = await self?.position else { return }
                let start = max(0, time - 6)
                file.framePosition = min(file.length, AVAudioFramePosition(start * rate))
                var levels: [Double] = []
                var low = 0.0
                let stride = max(1, Int(rate / 4000))
                let smoothing = 1 - exp(-2 * Double.pi * 150 * Double(stride) / rate)
                for _ in 0..<600 {
                    guard !Task.isCancelled, (try? file.read(into: buffer)) != nil,
                          buffer.frameLength > 0, let channel = buffer.floatChannelData?[0] else { break }
                    var energy = 0.0
                    var count = 0
                    for i in Swift.stride(from: 0, to: Int(buffer.frameLength), by: stride) {
                        let sample = Double(channel[i])
                        low += smoothing * (sample - low)
                        energy += 0.7 * low * low + 0.3 * sample * sample
                        count += 1
                    }
                    levels.append(sqrt(energy / Double(max(1, count))))
                }
                if let bpm = MusicTempo.estimate(levels), !Task.isCancelled {
                    await self?.setTempo(bpm, track: id)
                }
                do { try await Task.sleep(for: .seconds(5)) } catch { return }
            }
        }
        await withTaskCancellationHandler(operation: { await work.value }, onCancel: { work.cancel() })
    }

    private func setTempo(_ bpm: Double, track: String) {
        if musicTrack == track { musicTempo = bpm }
    }

    var hasPrevious: Bool { index.map { $0 > 0 } ?? false }
    var hasNext: Bool { index.map { $0 + 1 < playlist.count } ?? false }
    private var index: Int? { playlist.firstIndex { $0.id == track } }

    func select(_ id: String, title: String, isVoiceMessage: Bool, load: @escaping () async throws -> Data?,
                prepare: (() async -> [Item])? = nil) {
        let newSelection = track != id
        if newSelection {
            self.isVoiceMessage = isVoiceMessage
            playlistTask?.cancel()
            playlist = []
        }
        toggle(id, title: title, load: load)
        guard newSelection, let prepare else { return }
        playlistTask = Task { [weak self] in
            let items = await prepare()
            guard !Task.isCancelled, self?.track == id else { return }
            self?.playlist = items
        }
    }

    func skip(_ direction: Int) {
        guard let index, playlist.indices.contains(index + direction) else { return }
        let item = playlist[index + direction]
        isVoiceMessage = item.isVoiceMessage
        toggle(item.id, title: item.title, load: item.load)
    }

    private func toggle(_ id: String, title: String? = nil, load: @escaping () async throws -> Data?) {
        if track == id, playing || loading {
            pause()
            return
        }
        if track == id, player != nil {
            playPrepared()
            return
        }
        pause()
        analysis?.cancel()
        track = id
        musicTempo = nil
        if let title { self.title = title }
        meter = nil
        player = nil
        failed = false
        loading = true
        loadTask = Task { [weak self] in
            guard let self else { return }
            do {
                guard let data = try await load() else { throw MediaError.unavailable }
                try Task.checkCancellation()
                guard self.track == id else { return }
                self.player = try AVAudioPlayer(data: data)
                self.player?.delegate = self
                self.loading = false
                self.playPrepared()
                self.analysis = Task { [weak self] in
                    let result = await VoiceAnalysis.read(data, spectrum: true)
                    guard !Task.isCancelled, self?.track == id else { return }
                    self?.meter = result
                }
            } catch {
                guard !Task.isCancelled, self.track == id else { return }
                self.loading = false
                self.failed = true
                self.playing = false
            }
        }
    }

    private func playPrepared() {
        do {
            guard let player else { throw MediaError.unavailable }
            try AVAudioSession.sharedInstance().setCategory(.playback)
            try AVAudioSession.sharedInstance().setActive(true)
            if finished || player.duration - player.currentTime < 0.025 { player.currentTime = 0 }
            finished = false
            playing = player.play()
            failed = !playing
        } catch { failed = true; playing = false }
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in
            guard let self, self.player === player else { return }
            if flag {
                self.finishPlayback()
            } else {
                self.playing = false
                self.failed = true
            }
        }
    }

    private func finishPlayback() {
        playing = false
        let value = UserDefaults.standard.string(forKey: "audioEndAction") ?? ""
        switch AudioEndAction(rawValue: value) ?? .stop {
        case .repeatTrack:
            seek(0)
            toggleCurrent()
        case .next where hasNext:
            skip(1)
        default:
            let autoClose = UserDefaults.standard.object(forKey: "closePlayerAfterVoiceMessage") as? Bool ?? true
            if !isVoiceMessage || autoClose { close() }
            else {
                finished = true
                seekVersion &+= 1
            }
        }
    }

    func seek(_ fraction: Double) {
        if let player {
            finished = false
            player.currentTime = min(1, max(0, fraction)) * player.duration
            seekVersion &+= 1
        }
    }

    func pause() {
        loadTask?.cancel()
        loadTask = nil
        loading = false
        player?.pause()
        playing = false
    }

    func close() {
        if let track { closeDraft(track) }
    }

    func toggleCurrent() {
        if let track, player != nil { toggle(track) { nil } }
    }

    func closeDraft(_ id: String) {
        guard track == id else { return }
        pause()
        analysis?.cancel()
        playlistTask?.cancel()
        playlist = []
        player = nil
        finished = false
        meter = nil
        musicTempo = nil
        track = nil
    }
}

struct VoiceAnalysis: Sendable {
    static let columns = 44
    static let bands = 24
    static let interval = 0.04

    let duration: Double
    let waveform: [Double]
    let spectrum: [[Double]]

    func bands(at seconds: Double) -> [Double] {
        let index = min(spectrum.count - 1, max(0, Int(seconds / Self.interval)))
        return spectrum.indices.contains(index) ? spectrum[index] : []
    }

    static func embedded(in data: Data) -> Self? {
        let tail = Array(data.suffix(64))
        guard tail.count == 64, tail.prefix(4).elementsEqual([0, 0, 0, 64]),
              tail[4..<16].elementsEqual("freeSUBMWAV1".utf8) else { return nil }
        let milliseconds = tail[16..<20].reduce(0) { ($0 << 8) | Int($1) }
        guard milliseconds > 0 else { return nil }
        return Self(duration: Double(milliseconds) / 1000,
                    waveform: tail.suffix(columns).map { Double($0) / 255 }, spectrum: [])
    }

    static func read(_ data: Data, spectrum: Bool) async -> Self? {
        let embedded = Self.embedded(in: data)
        if !spectrum, let embedded { return embedded }
        let work = Task.detached(priority: .utility) {
            (try? Self.analyze(data, spectrum: spectrum, embedded: embedded)) ?? embedded
        }
        return await withTaskCancellationHandler(operation: { await work.value }, onCancel: { work.cancel() })
    }

    private static func analyze(_ data: Data, spectrum: Bool, embedded: Self?) throws -> Self {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let audioURL = directory.appendingPathComponent("audio.m4a")
        try data.write(to: audioURL, options: .completeFileProtection)
        let file = try AVAudioFile(forReading: audioURL, commonFormat: .pcmFormatFloat32, interleaved: false)
        let rate = file.processingFormat.sampleRate
        let actualDuration = Double(file.length) / rate
        guard rate.isFinite, (4_000...192_000).contains(rate), actualDuration.isFinite, actualDuration > 0,
              let pcm = AVAudioPCMBuffer(pcmFormat: file.processingFormat,
                                         frameCapacity: AVAudioFrameCount((rate * interval).rounded())) else {
            throw MediaError.unavailable
        }

        var waveform = [Double](repeating: 0, count: columns)
        var spectra: [[Double]] = []
        let trackLimit = min(actualDuration, 120)
        let stride = max(1, Int(pcm.frameCapacity) / 256)
        let effectiveRate = rate / Double(stride)
        let coefficients = (0..<bands).map { band in
            let frequency = 70 * pow(min(6_000, effectiveRate / 2.2) / 70, Double(band) / Double(bands - 1))
            return 2 * cos(2 * .pi * frequency / effectiveRate)
        }
        var frames = 0
        while Double(frames) * interval < trackLimit {
            try Task.checkCancellation()
            try file.read(into: pcm)
            let count = Int(pcm.frameLength)
            guard count > 0, let channels = pcm.floatChannelData else { break }
            let channel = channels[0]
            var samples: [Double] = []
            samples.reserveCapacity(count / stride + 1)
            var peak = 0.0
            for index in Swift.stride(from: 0, to: count, by: stride) {
                let sample = Double(channel[index])
                samples.append(sample)
                peak = max(peak, abs(sample))
            }
            let bin = min(columns - 1, Int(Double(frames) * interval / trackLimit * Double(columns)))
            waveform[bin] = max(waveform[bin], peak)
            if spectrum { spectra.append(frequencies(samples, coefficients: coefficients)) }
            frames += 1
        }
        let scale = max(waveform.max() ?? 0, 0.025)
        return Self(duration: actualDuration, waveform: embedded?.waveform ?? waveform.map { sqrt($0 / scale) },
                    spectrum: spectra)
    }

    private static func frequencies(_ samples: [Double], coefficients: [Double]) -> [Double] {
        let length = Double(samples.count)
        guard length > 2 else { return [Double](repeating: 0, count: bands) }
        let weighted = samples.enumerated().map { index, sample in
            sample * (0.5 - 0.5 * cos(2 * .pi * Double(index) / (length - 1)))
        }
        return coefficients.map { coefficient in
            var previous = 0.0
            var older = 0.0
            for sample in weighted {
                let value = sample + coefficient * previous - older
                older = previous
                previous = value
            }
            let power = max(0, older * older + previous * previous - coefficient * previous * older)
            let decibels = 20 * log10(max(0.000001, sqrt(power) / length))
            return min(1, max(0, (decibels + 65) / 50))
        }
    }
}

struct AudioMessagePlayer: View {
    private var colors = OceanColors()
    let id: String
    var voice: Bool = true
    var draft: Bool = false
    let title: String
    let prepare: (() async -> [VoicePlayback.Item])?
    let load: () async throws -> Data?
    private let loadWaveform: (() async throws -> Data?)?
    @Environment(\.preparesConversationMedia) private var preparesMedia
    @Environment(\.conversationMediaViewport) private var viewport
    @State private var visible = false
    @State private var waveform: VoiceAnalysis?
    @ObservedObject private var playback = VoicePlayback.shared
    @AppStorage("showAudioPlayhead") private var showPlayhead = true

    init(id: String, voice: Bool = true, draft: Bool = false, title: String = "Аудиозапись",
         prepare: (() async -> [VoicePlayback.Item])? = nil, loadWaveform: (() async throws -> Data?)? = nil,
         load: @escaping () async throws -> Data?) {
        self.id = id
        self.voice = voice
        self.draft = draft
        self.title = voice ? "Голосовое сообщение" : title
        self.prepare = prepare
        self.load = load
        self.loadWaveform = loadWaveform
    }

    private var active: Bool { playback.track == id }
    private var playing: Bool { active && playback.playing }

    private var inView: Bool { viewport == nil || visible }

    var body: some View {
        TimelineView(.animation(minimumInterval: 0.04, paused: !playing || !inView)) { _ in
            let position = active ? playback.position : 0
            let total = active && playback.duration > 0 ? playback.duration : waveform?.duration ?? 0
            let progress = total > 0 ? min(1, position / total) : 0
            HStack(spacing: 8) {
                if draft { playButton }
                VStack(alignment: .leading, spacing: 2) {
                    if active && playback.loading {
                        Text("Загрузка оригинала…").font(.caption2).foregroundStyle(colors.secondary)
                    } else if active && playback.failed {
                        Text("Не удалось загрузить. Нажмите повторно").font(.caption2).foregroundStyle(colors.secondary)
                    } else if draft || !voice {
                        Text("\(stamp(position)) / \(stamp(total))")
                            .font(.caption2.monospacedDigit()).foregroundStyle(colors.secondary)
                    }
                    waveformBar(progress: progress, total: total)
                }
                if !draft { playButton }
            }
        }
        .frame(minWidth: 132, idealWidth: draft ? 344 : 216, maxWidth: draft ? .infinity : 240)
        .onConversationMediaVisibility(0.30) { visible = $0 }
        .task(id: preparesMedia && inView ? id : nil) {
            guard preparesMedia, inView, waveform == nil else { return }
            let bytes: Data?
            if let loadWaveform { bytes = try? await loadWaveform() }
            else { bytes = try? await load() }
            guard let data = bytes, !Task.isCancelled else { return }
            let analysis = await VoiceAnalysis.read(data, spectrum: false)
            if !Task.isCancelled { waveform = analysis }
        }
        .onDisappear { if draft { playback.closeDraft(id) } }
    }

    private var playButton: some View {
        Button {
            playback.select(id, title: title, isVoiceMessage: voice && !draft, load: load, prepare: prepare)
        } label: {
            Image(systemName: playing || active && playback.loading ? "pause.fill" : "play.fill")
                .font(.system(size: 16, weight: .semibold)).foregroundStyle(colors.background)
                .frame(width: 36, height: 36).background(colors.accent, in: Circle())
                .frame(width: 44, height: 44).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(playing ? "Пауза" : voice ? "Прослушать голосовое" : "Воспроизвести аудио")
    }

    private func waveformBar(progress: Double, total: Double) -> some View {
        GeometryReader { geometry in
            let values = (active ? playback.meter?.waveform : nil) ?? waveform?.waveform ?? []
            Canvas { canvas, size in
                let step = size.width / Double(VoiceAnalysis.columns)
                let center = size.height / 2
                for index in 0..<VoiceAnalysis.columns {
                    let x = (Double(index) + 0.5) * step
                    let level = values.indices.contains(index) ? values[index] : 0
                    let height = max(1, level * 10)
                    let bar = Path { path in
                        path.move(to: CGPoint(x: x, y: center - height))
                        path.addLine(to: CGPoint(x: x, y: center + height))
                    }
                    canvas.stroke(bar, with: .color(colors.accent.opacity(x <= size.width * progress ? 1 : 0.45)),
                                  style: StrokeStyle(lineWidth: min(4, step * 0.62), lineCap: .round))
                }
                if showPlayhead && active && total > 0 {
                    let x = size.width * progress
                    let cursor = Path(CGRect(x: x, y: center - 13, width: 1.5, height: 26))
                    canvas.fill(cursor, with: .color(colors.foreground))
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged {
                if active && geometry.size.width > 0 { playback.seek($0.location.x / geometry.size.width) }
            })
            .accessibilityLabel("Позиция воспроизведения")
            .accessibilityValue("\(stamp(progress * total)) из \(stamp(total))")
            .accessibilityAdjustableAction {
                guard active, total > 0 else { return }
                switch $0 {
                case .increment: playback.seek(progress + 5 / total)
                case .decrement: playback.seek(progress - 5 / total)
                @unknown default: break
                }
            }
        }
        .frame(height: 34)
    }

    private func stamp(_ value: TimeInterval) -> String {
        let whole = Int(max(0, value))
        return String(format: "%d:%02d", whole / 60, whole % 60)
    }
}

enum SpectrumEffect: String, CaseIterable {
    case none, shimmer, wave

    var title: String {
        switch self {
        case .none: "Без эффекта"
        case .shimmer: "Перелив"
        case .wave: "Волна"
        }
    }
}

enum AudioSpectrumLocation: String, CaseIterable, Identifiable {
    case player, conversation, home
    var id: String { rawValue }

    var title: String {
        switch self {
        case .player: "В плавающем плеере"
        case .conversation: "В шапке диалога"
        case .home: "В шапке главного экрана"
        }
    }
}

struct AudioSpectrumPreferences: DynamicProperty {
    @AppStorage var enabled: Bool
    @AppStorage var intensity: Double
    @AppStorage var blur: Double
    @AppStorage var style: String
    @AppStorage var tintRGB: Int

    init(_ location: AudioSpectrumLocation) {
        let prefix = "audioSpectrum." + location.rawValue + "."
        let old = location == .player ? UserDefaults.standard : nil
        _enabled = AppStorage(wrappedValue: old?.object(forKey: "showHeaderEqualizer") as? Bool ?? (location == .player),
                              prefix + "enabled")
        _intensity = AppStorage(wrappedValue: old?.object(forKey: "headerEqualizerIntensity") as? Double ?? 0.8,
                                prefix + "intensity")
        _blur = AppStorage(wrappedValue: old?.object(forKey: "headerEqualizerBlur") as? Double ?? 3,
                           prefix + "blur")
        _style = AppStorage(wrappedValue: old?.string(forKey: "headerEqualizerEffect") ?? SpectrumEffect.shimmer.rawValue,
                            prefix + "style")
        _tintRGB = AppStorage(wrappedValue: old?.object(forKey: "headerEqualizerColor") as? Int ?? -1,
                              prefix + "tint")
    }
}

struct AudioSpectrumBackdrop: View {
    let preview: Bool
    private var colors = OceanColors()
    private var appearance: AudioSpectrumPreferences

    init(_ location: AudioSpectrumLocation, preview: Bool = false) {
        self.preview = preview
        appearance = AudioSpectrumPreferences(location)
    }
    @ObservedObject private var playback = VoicePlayback.shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        if appearance.enabled && (preview || playback.playing) {
            TimelineView(AnimationTimelineSchedule(minimumInterval: 0.04, paused: reduceMotion)) { context in
                spectrum(at: context.date)
            }
            .blur(radius: min(12, max(0, appearance.blur)))
            .transition(.opacity)
        }
    }

    private func spectrum(at date: Date) -> some View {
        let demo: [Double] = [0.24, 0.32, 0.41, 0.52, 0.66, 0.73, 0.82, 0.72, 0.61, 0.52, 0.46, 0.58,
                              0.71, 0.82, 0.91, 0.72, 0.54, 0.43, 0.34, 0.45, 0.51, 0.41, 0.32, 0.27]
        let levels = preview ? demo : (playback.meter?.bands(at: playback.position) ?? [])
        let effect = SpectrumEffect(rawValue: appearance.style) ?? .none
        let phase = date.timeIntervalSinceReferenceDate
        let base = appearance.tintRGB < 0 ? colors.accent : Color(rgb: UInt32(clamping: appearance.tintRGB))
        let components = colorComponents(base)
        return Canvas { canvas, size in
            let count = Double(VoiceAnalysis.bands)
            let step = size.width / CGFloat(VoiceAnalysis.bands)
            for (index, level) in levels.enumerated() where level > 0.02 {
                let shift = Double(index) / count - phase / 4.6
                let cycle = sin(shift * 2 * Double.pi)
                let wave = effect == .wave ? 0.72 + 0.28 * cycle : 1
                let height = CGFloat(level) * size.height * 0.85
                let hue = components.hue + 1 + cycle * 0.19
                let ink = effect == .shimmer
                    ? Color(hue: hue.truncatingRemainder(dividingBy: 1),
                            saturation: max(0.38, components.saturation), brightness: components.brightness)
                    : base
                let x = (CGFloat(index) + 0.07) * step
                let y = size.height * 0.93 - height
                let rect = CGRect(x: x, y: y, width: step * 0.86, height: height)
                let alpha = (0.38 + 0.4 * level) * appearance.intensity * wave
                canvas.fill(Path(roundedRect: rect, cornerRadius: step * 0.43), with: .color(ink.opacity(alpha)))
            }
        }
    }

    private func colorComponents(_ color: Color) -> (hue: Double, saturation: Double, brightness: Double) {
        var hue: CGFloat = 0.44
        var saturation: CGFloat = 0.66
        var brightness: CGFloat = 0.91
        UIColor(color).getHue(&hue, saturation: &saturation, brightness: &brightness, alpha: nil)
        return (Double(hue), Double(saturation), Double(brightness))
    }

}

struct FloatingVoicePlayer: View {
    @ObservedObject private var playback = VoicePlayback.shared
    @AppStorage("showFloatingAudioPlayer") private var enabled = true
    private var colors = OceanColors()

    var body: some View {
        if enabled, playback.track != nil, !playback.failed {
            HStack(spacing: 3) {
                control("Предыдущая запись", symbol: "backward.end.fill", enabled: playback.hasPrevious) { playback.skip(-1) }
                control(playback.playing ? "Пауза" : playback.finished ? "Воспроизвести снова" : "Продолжить воспроизведение",
                        symbol: playback.playing ? "pause.fill" : "play.fill") { playback.toggleCurrent() }
                control("Следующая запись", symbol: "forward.end.fill", enabled: playback.hasNext) { playback.skip(1) }
                VStack(alignment: .leading, spacing: 2) {
                    Text(playback.title).font(colors.font(.caption, weight: .semibold)).lineLimit(1).minimumScaleFactor(0.65)
                    TimelineView(.periodic(from: .now, by: 0.25)) { _ in
                        Text("−\(stamp(ceil(playback.duration - playback.position))) / \(stamp(ceil(playback.duration)))")
                            .font(.caption2.monospacedDigit()).lineLimit(1).minimumScaleFactor(0.7).foregroundStyle(colors.accent)
                    }
                }
                Spacer(minLength: 0)
                control("Закрыть плеер", symbol: "xmark", action: playback.close)
            }
            .padding(.horizontal, 4)
            .frame(height: 46)
            .background {
                ZStack {
                    Color.clear.oceanGlass(in: Capsule(), tint: colors.raised, role: .panel)
                    TimelineView(.animation(minimumInterval: 0.05, paused: !playback.playing)) { _ in
                        GeometryReader { geometry in
                            let total = playback.duration
                            let fraction = total > 0 ? min(1, max(0, playback.position / total)) : 0
                            Rectangle().fill(colors.accent.opacity(0.24))
                                .frame(width: geometry.size.width * fraction)
                        }
                    }
                    AudioSpectrumBackdrop(.player).opacity(0.35)
                }
                .clipShape(Capsule())
                .allowsHitTesting(false)
                .accessibilityHidden(true)
            }
        }
    }

    private func control(_ title: String, symbol: String, enabled: Bool = true,
                         action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).font(.footnote.weight(.semibold))
                .foregroundStyle(colors.accent.opacity(enabled ? 1 : 0.35))
                .frame(width: 34, height: 46)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .accessibilityLabel(title)
    }

    private func stamp(_ value: TimeInterval) -> String {
        let whole = Int(max(0, value))
        return String(format: "%d:%02d", whole / 60, whole % 60)
    }
}

final class ChatVideo: Identifiable {
    private let file: OpenedAttachment
    var url: URL { file.url }
    let sourceID: String?
    let outgoing: Bool
    let player: AVPlayer
    let id = UUID()
    var beganPlayback = false
    var reachedEnd = false

    init(file: OpenedAttachment, sourceID: String? = nil, outgoing: Bool = false) {
        self.file = file
        self.sourceID = sourceID
        self.outgoing = outgoing
        player = AVPlayer(url: file.url)
    }
}

struct ChatVideoBounds: PreferenceKey {
    static let defaultValue: [String: Anchor<CGRect>] = [:]

    static func reduce(value: inout [String: Anchor<CGRect>], nextValue: () -> [String: Anchor<CGRect>]) {
        value.merge(nextValue()) { _, latest in latest }
    }
}

struct ChatVideoPlayer: View {
    let video: ChatVideo
    let anchor: CGRect?
    let topInset: CGFloat
    let bottomInset: CGFloat
    var forward: (() -> Void)? = nil
    let close: () -> Void

    @AppStorage("closeFloatingVideoOnEnd") private var closeOnEnd = true
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var player: AVPlayer { video.player }
    @State private var duration = 0.0
    @State private var aspect = 16.0 / 9
    @State private var seekPosition: Double?
    @State private var adjusting = false
    @GestureState private var draggingSeekBar = false
    @State private var seekRequest: UUID?
    @State private var decoded = false
    @State private var poster: UIImage?
    @State private var visible = false
    @State private var closing = false
    @State private var openingAnchor: CGRect?
    @State private var exitTask: Task<Void, Never>?
    @State private var playing = false
    @State private var expanded = false
    @State private var windowScale: CGFloat = 1
    @GestureState private var magnification: CGFloat = 1
    @State private var pinching = false
    @State private var rotated = false
    @State private var showTools = false
    @State private var controls = true
    @State private var exporting = false
    @State private var failed = false
    private var colors = OceanColors()

    init(video: ChatVideo, anchor: CGRect?, topInset: CGFloat, bottomInset: CGFloat,
         forward: (() -> Void)? = nil, close: @escaping () -> Void) {
        self.video = video
        self.anchor = anchor
        self.topInset = topInset
        self.bottomInset = bottomInset
        self.forward = forward
        self.close = close
    }

    var body: some View {
        GeometryReader { geometry in
            let frame = CGRect(origin: .zero, size: geometry.size)
            let viewport = compactViewport(in: frame)
            let source = sourceFrame(in: viewport)
            let base = source ?? dockedFrame(in: frame, viewport: viewport)
            let compact = scaledFrame(base, in: viewport)
            let origin = closing ? compact : (openingAnchor ?? compact)
            let folded = origin.insetBy(dx: origin.width * 0.07, dy: origin.height * 0.07)
            let target = visible ? (expanded ? frame : compact) : folded
            let anchored = source != nil && !expanded
            let opacity = source != nil || video.sourceID == nil ? 1.0 : 0.48
            ZStack {
                if visible && expanded { Color.black.ignoresSafeArea().transition(.opacity) }
                screen(size: target.size)
                    .frame(width: target.width, height: target.height)
                    .clipShape(RoundedRectangle(cornerRadius: visible && expanded ? 0 : 18))
                    .overlay {
                        if !expanded {
                            RoundedRectangle(cornerRadius: 18).strokeBorder(colors.accent.opacity(0.48))
                                .allowsHitTesting(false)
                        }
                    }
                    .shadow(color: .black.opacity(expanded ? 0 : 0.55), radius: 8, y: 3)
                    .position(x: target.midX, y: target.midY)
                    .opacity(visible ? (expanded ? 1 : opacity) : 0)
                    .allowsHitTesting(visible && !closing && (expanded || viewport.height >= 48))
                    .accessibilityHidden(!expanded && viewport.height < 48)
                    .animation(motion, value: anchored)
                    .simultaneousGesture(MagnifyGesture(minimumScaleDelta: 0.01)
                        .updating($magnification) { value, scale, _ in scale = value.magnification }
                        .onChanged { _ in
                            pinching = true
                            if adjusting {
                                adjusting = false
                                seekPosition = nil
                                if playing { player.play() }
                            }
                        }
                        .onEnded { value in
                            let maximum = min(viewport.width / max(1, base.width), viewport.height / max(1, base.height))
                            windowScale = min(maximum, max(0.65, windowScale * value.magnification))
                            pinching = false
                        }, including: expanded ? .none : .all)
                    .onChange(of: magnification) { _, value in
                        if value == 1 { pinching = false }
                    }
            }
            .mask(alignment: .top) {
                if expanded {
                    Rectangle().ignoresSafeArea()
                } else {
                    Rectangle().frame(height: viewport.height >= 48 ? viewport.height : 0)
                        .offset(y: viewport.minY)
                }
            }
            .task(id: video.id) {
                guard !closing else { return }
                openingAnchor = source
                poster = Self.cachedPoster(video.url)
                if !reduceMotion {
                    do { try await Task.sleep(for: .milliseconds(32)) } catch { return }
                }
                withAnimation(motion) { visible = true }
                await prepare()
            }
        }
        .statusBarHidden(expanded)
        .onChange(of: scenePhase) { if scenePhase != .active { pause() } }
        .task(id: playing && controls && !showTools && seekPosition == nil) {
            guard playing && controls && !showTools && seekPosition == nil else { return }
            do { try await Task.sleep(for: .milliseconds(1100)) } catch { return }
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.18)) { controls = false }
        }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime)) { notification in
            guard let item = notification.object as? AVPlayerItem, item === player.currentItem,
                  !adjusting, seekRequest == nil else { return }
            video.reachedEnd = true
            pause()
            if !expanded && closeOnEnd { dismissVideo() }
        }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemFailedToPlayToEndTime)) { notification in
            guard let item = notification.object as? AVPlayerItem, item === player.currentItem else { return }
            pause()
            failed = true
        }
        .sheet(isPresented: $exporting) { MediaExportDestination(url: video.url) { exporting = false } }
        .onDisappear { exitTask?.cancel() }
    }

    private var motion: Animation? { reduceMotion ? nil : .easeInOut(duration: 0.25) }

    private func scaledFrame(_ base: CGRect, in viewport: CGRect) -> CGRect {
        guard base.width > 0, base.height > 0, viewport.height > 0 else { return base }
        let limit = min(viewport.width / base.width, viewport.height / base.height)
        let scale = min(limit, max(0.65, windowScale * magnification))
        let width = base.width * scale
        let height = base.height * scale
        let left = min(viewport.maxX - width, max(viewport.minX, base.midX - width / 2))
        let top = min(viewport.maxY - height, max(viewport.minY, base.midY - height / 2))
        return CGRect(x: left, y: top, width: width, height: height)
    }

    private func compactViewport(in frame: CGRect) -> CGRect {
        let top = min(frame.height, max(0, topInset) + 6)
        let bottom = max(0, frame.height - max(0, bottomInset) - 8)
        return CGRect(x: 0, y: top, width: frame.width, height: max(0, bottom - top))
    }

    private func sourceFrame(in viewport: CGRect) -> CGRect? {
        guard let anchor = anchor?.standardized, anchor.width > 0, anchor.height > 0 else { return nil }
        // Release the player before the message touches either fixed panel.
        return viewport.insetBy(dx: 0, dy: 6).contains(anchor) ? anchor : nil
    }

    private func dockedFrame(in frame: CGRect, viewport: CGRect) -> CGRect {
        let ratio = rotated ? 1 / aspect : aspect
        let heightLimit = max(1, min(220, viewport.height))
        let width = max(1, min(frame.width - 18, 244, heightLimit * ratio))
        let height = min(heightLimit, width / ratio)
        let left = video.outgoing ? frame.width - width - 9 : 9
        return CGRect(x: max(0, left), y: viewport.maxY - height, width: width, height: height)
    }

    private func dismissVideo(then action: (() -> Void)? = nil) {
        guard !closing else { return }
        closing = true
        seekRequest = nil
        player.currentItem?.cancelPendingSeeks()
        pause()
        withAnimation(motion) { visible = false; expanded = false }
        exitTask = Task { @MainActor in
            if !reduceMotion {
                do { try await Task.sleep(for: .milliseconds(260)) } catch { return }
            }
            close()
            action?()
        }
    }

    static func cachedPoster(_ url: URL) -> UIImage? {
        UIImage(contentsOfFile: url.deletingLastPathComponent().appendingPathComponent(".video-poster.jpg").path)
    }

    static func preparePoster(_ url: URL, maximumSize: CGFloat = 384) async -> UIImage? {
        if let cached = cachedPoster(url) { return cached }
        let generator = AVAssetImageGenerator(asset: AVURLAsset(url: url))
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: maximumSize, height: maximumSize)
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = CMTime(value: 1, timescale: 4)
        var frame = try? await generator.image(at: .zero)
        if frame == nil, !Task.isCancelled {
            generator.requestedTimeToleranceAfter = .positiveInfinity
            frame = try? await generator.image(at: .zero)
        }
        guard let frame, !Task.isCancelled else { return nil }
        let pixels = frame.image
        let image = UIImage(cgImage: pixels)
        let path = url.deletingLastPathComponent().appendingPathComponent(".video-poster.jpg")
        let writer = Task.detached(priority: .utility) {
            guard !Task.isCancelled,
                  let data = UIImage(cgImage: pixels).jpegData(compressionQuality: 0.80) else { return }
            try? data.write(to: path, options: [.atomic, .completeFileProtection])
        }
        await withTaskCancellationHandler(operation: { await writer.value }, onCancel: { writer.cancel() })
        return image
    }

    private func screen(size: CGSize) -> some View {
        ZStack {
            Color.black
            if let poster, !decoded {
                Image(uiImage: poster).resizable().scaledToFit()
                    .frame(width: size.width, height: size.height).accessibilityHidden(true)
            }
            let turn = expanded && rotated
            MovieSurface(player: player, gravity: .resizeAspect) {
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.18)) { decoded = true }
            }
            .frame(width: turn ? size.height : size.width, height: turn ? size.width : size.height)
            .rotationEffect(.degrees(turn ? 90 : 0))
            .opacity(decoded ? 1 : 0)
            .allowsHitTesting(false)
            Color.clear.contentShape(Rectangle()).onTapGesture {
                guard !pinching else { return }
                if playing { pause() }
                else if !failed { play() }
            }
            .accessibilityHidden(true)
            if failed {
                ShareLink(item: video.url) { Label("Открыть в другом плеере", systemImage: "square.and.arrow.up") }
                    .buttonStyle(.bordered)
            } else if !decoded && poster == nil {
                ProgressView().tint(.white).allowsHitTesting(false)
            }
        }
        .overlay(alignment: .topTrailing) {
            if controls || failed { tools.padding(expanded ? 7 : 4).transition(.opacity) }
        }
        .overlay(alignment: .bottom) {
            if controls, duration > 0, !failed { timeline.padding(expanded ? 7 : 4).transition(.opacity) }
        }
        .foregroundStyle(.white)
        .tint(colors.accent)
        .environment(\.colorScheme, .dark)
    }

    private var tools: some View {
        VStack(alignment: .trailing, spacing: 6) {
            HStack(spacing: 0) {
                if expanded {
                    toolButton("Инструменты видео", symbol: showTools ? "chevron.up" : "ellipsis") {
                        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.18)) { showTools.toggle() }
                    }
                }
                toolButton(expanded ? "Свернуть видео" : "Развернуть видео",
                           symbol: expanded ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right") {
                    withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) {
                        expanded.toggle()
                        if !expanded { showTools = false }
                    }
                }
                toolButton("Закрыть видео", symbol: "xmark") { dismissVideo() }
            }
            .modifier(VideoControlsBackground())
            if expanded && showTools {
                VStack(alignment: .leading, spacing: 0) {
                    if let forward {
                        Button { dismissVideo(then: forward) } label: { actionLabel("Переслать видео", "paperplane") }
                    }
                    Button { exporting = true } label: { actionLabel("Сохранить видео", "square.and.arrow.down") }
                    Button {
                        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { rotated.toggle() }
                    } label: { actionLabel("Повернуть видео", "rotate.right") }
                    ShareLink(item: video.url) { actionLabel("В другом плеере", "arrow.up.right.square") }
                }
                .buttonStyle(.plain)
                .padding(5)
                .modifier(VideoControlsBackground())
                .transition(.opacity.combined(with: .offset(y: -5)))
            }
        }
    }

    private var timeline: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !playing || seekPosition != nil)) { _ in
            let time = player.currentTime().seconds
            let position = time.isFinite ? min(duration, max(0, time)) : 0
            HStack(spacing: 5) {
                toolButton(playing ? "Пауза" : "Воспроизвести", symbol: playing ? "pause.fill" : "play.fill") {
                    if playing { pause() } else { play() }
                }
                seekBar(position: seekPosition ?? position)
            }
            .padding(.trailing, 12)
            .modifier(VideoControlsBackground())
        }
    }

    private func seekBar(position: Double) -> some View {
        let fraction = min(1, max(0, position / duration))
        let thumb: CGFloat = expanded ? 16 : 12
        return GeometryReader { geometry in
            let length = max(1, geometry.size.width - thumb)
            let center = thumb / 2 + fraction * length
            let trackHeight: CGFloat = expanded ? 4 : 3
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.28))
                    .frame(width: length, height: trackHeight).padding(.leading, thumb / 2)
                Capsule().fill(colors.accent)
                    .frame(width: fraction * length, height: trackHeight).padding(.leading, thumb / 2)
                Circle().fill(.white).frame(width: thumb, height: thumb).offset(x: center - thumb / 2)
            }
            .frame(width: geometry.size.width, height: geometry.size.height, alignment: .leading)
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0)
                .updating($draggingSeekBar) { _, active, _ in active = true }
                .onChanged { drag in
                    guard !pinching else { return }
                    if !adjusting {
                        adjusting = true
                        seekRequest = nil
                        player.currentItem?.cancelPendingSeeks()
                        player.pause()
                    }
                    seekPosition = min(1, max(0, (drag.location.x - thumb / 2) / length)) * duration
                }
                .onEnded { drag in
                    guard adjusting, !pinching else { return }
                    adjusting = false
                    commitSeek(min(1, max(0, (drag.location.x - thumb / 2) / length)) * duration)
                })
        }
        .frame(height: expanded ? 42 : 32)
        .onChange(of: draggingSeekBar) { _, active in
            guard !active else { return }
            Task { @MainActor in
                await Task.yield()
                guard adjusting, !draggingSeekBar else { return }
                adjusting = false
                seekPosition = nil
                if playing && scenePhase == .active { player.play() }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Перемотка видео")
        .accessibilityValue(Text(fraction, format: .percent.precision(.fractionLength(0))))
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: commitSeek(min(duration, position + min(5, duration / 10)))
            case .decrement: commitSeek(max(0, position - min(5, duration / 10)))
            @unknown default: break
            }
        }
    }

    private func toolButton(_ title: String, symbol: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: expanded ? 17 : 12, weight: .semibold))
                .frame(width: expanded ? 42 : 32, height: expanded ? 42 : 32)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }

    private func actionLabel(_ title: String, _ symbol: String) -> some View {
        Label(title, systemImage: symbol)
            .font(colors.font(.subheadline, weight: .medium))
            .padding(.horizontal, 12)
            .frame(minHeight: 44, alignment: .leading)
            .contentShape(Rectangle())
    }

    private func prepare() async {
        guard let asset = player.currentItem?.asset else { failed = true; return }
        playing = player.rate != 0
        do {
            let videoTracks = try await asset.loadTracks(withMediaType: .video)
            guard let track = videoTracks.first else { throw MediaError.unavailable }
            let (natural, transform) = try await track.load(.naturalSize, .preferredTransform)
            let size = natural.applying(transform)
            let length = try await asset.load(.duration).seconds
            guard !Task.isCancelled else { return }
            if abs(size.width) > 0, abs(size.height) > 0 {
                withAnimation(motion) { aspect = abs(size.width / size.height) }
            }
            duration = length.isFinite ? max(0, length) : 0
            if !video.beganPlayback && scenePhase == .active && !closing { play() }
        } catch {
            if !Task.isCancelled { failed = true }
        }
    }

    private func commitSeek(_ input: Double) {
        let target = min(duration, max(0, input))
        let request = UUID()
        seekRequest = request
        seekPosition = target
        video.reachedEnd = false
        player.pause()
        let time = CMTime(seconds: target, preferredTimescale: 600)
        player.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero) { success in
            Task { @MainActor in
                guard seekRequest == request, !closing else { return }
                seekRequest = nil
                seekPosition = nil
                if success, playing, scenePhase == .active { player.play() }
                else if !success { playing = false }
            }
        }
    }

    private func play() {
        video.beganPlayback = true
        VoicePlayback.shared.pause()
        playing = true
        controls = true
        guard !adjusting && seekRequest == nil else { return }
        if video.reachedEnd { commitSeek(0) }
        else { player.play() }
    }

    private func pause() {
        player.pause()
        playing = false
        controls = true
    }
}

private struct VideoControlsBackground: ViewModifier {
    private var colors = OceanColors()

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: 22)
        content
            .background(colors.raised.opacity(0.56), in: shape)
            .background(.ultraThinMaterial, in: shape)
            .overlay { shape.strokeBorder(.white.opacity(0.23)).allowsHitTesting(false) }
    }
}

struct VoiceCapture: View {
    @Environment(\.dismiss) private var dismiss
    let onRecord: (OutgoingFile) -> Void
    @State private var recorder: AVAudioRecorder?
    @State private var open = true
    @State private var folder: URL?
    @State private var preparing = false
    @State private var issue = ""

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Image(systemName: recorder == nil ? "mic.circle" : "waveform.circle.fill")
                    .font(.system(size: 68)).foregroundStyle(recorder == nil ? Color.accentColor : .red)
                if let recorder {
                    TimelineView(.periodic(from: .now, by: 0.25)) { _ in
                        let seconds = Int(recorder.currentTime)
                        Text(String(format: "%02d:%02d", seconds / 60, seconds % 60))
                            .font(.title.monospacedDigit())
                    }
                    Button("Прикрепить запись") { finish() }.buttonStyle(OceanProminentActionStyle())
                } else {
                    Button("Начать запись") { Task { await start() } }.buttonStyle(OceanProminentActionStyle())
                        .disabled(preparing)
                }
                if !issue.isEmpty {
                    Text(issue).font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .padding(22)
            .navigationTitle("Голосовое сообщение")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
        .presentationDetents([.medium])
        .onDisappear { open = false; cleanUp() }
    }

    private func start() async {
        preparing = true
        defer { preparing = false }
        do {
            guard await AVAudioApplication.requestRecordPermission() else { throw MediaError.microphone }
            guard open else { return }
            try await RecordingHaptics.beforeStart()
            guard open else { return }
            let directory = FileManager.default.temporaryDirectory.appendingPathComponent(ChatEvent.identifier())
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
            folder = directory
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
            try session.setActive(true)
            let recording = try AVAudioRecorder(url: directory.appendingPathComponent("Голосовое.m4a"), settings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: 1,
                AVEncoderBitRateKey: 64_000
            ])
            guard recording.record() else { throw MediaError.unavailable }
            recorder = recording
        } catch {
            cleanUp()
            self.issue = error.localizedDescription
        }
    }

    private func finish() {
        guard let recorder else { return }
        let url = recorder.url
        recorder.stop()
        do {
            let bytes = try MediaFile.read(url)
            onRecord(OutgoingFile(name: "Голосовое.m4a", mime: "audio/x-submarine-voice", bytes: bytes))
            dismiss()
        } catch {
            cleanUp()
            self.issue = error.localizedDescription
        }
    }

    private func cleanUp() {
        recorder?.stop()
        recorder = nil
        if let folder { try? FileManager.default.removeItem(at: folder) }
        folder = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
}

enum MediaFile {
    static func read(_ url: URL) throws -> Data {
        let info = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        guard info.isRegularFile == true, (info.fileSize ?? 0) <= ChatEvent.maxAttachment else { throw MediaError.size }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        guard let bytes = try file.read(upToCount: ChatEvent.maxAttachment + 1), !bytes.isEmpty,
              bytes.count <= ChatEvent.maxAttachment else { throw MediaError.size }
        return bytes
    }

    static func circle(from original: URL) async throws -> OutgoingFile {
        let asset = AVURLAsset(url: original)
        guard let exporter = AVAssetExportSession(asset: asset, presetName: AVAssetExportPreset1280x720),
              exporter.supportedFileTypes.contains(.mp4) else { throw MediaError.unavailable }
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(ChatEvent.identifier())
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: folder) }
        let file = folder.appendingPathComponent("Видеокружок.mp4")
        let duration = try await asset.load(.duration)
        exporter.timeRange = CMTimeRange(start: .zero, duration: CMTimeMinimum(duration, CMTime(seconds: 60, preferredTimescale: 600)))
        try await exporter.export(to: file, as: .mp4)
        return OutgoingFile(name: "Видеокружок.mp4", mime: "video/x-submarine-circle", bytes: try read(file))
    }
}

enum MediaError: LocalizedError {
    case microphone, unavailable, size

    var errorDescription: String? {
        switch self {
        case .microphone: "Разрешите Submarine доступ к микрофону в настройках iOS."
        case .unavailable: "Не удалось открыть медиаданные."
        case .size: "Выберите файл размером до 20 МБ."
        }
    }
}

struct RadiogramPlayer: View {
    private let text: String
    @State private var decoded: [MorseTimings.Segment] = []
    @AppStorage("radiogramSpeed") private var speed = 1.5
    @AppStorage("radiogramFrequency") private var frequency = 700.0
    @AppStorage("radiogramVolume") private var volume = 20.0
    @AppStorage("radiogramDisplay") private var display = "sonar"
    @AppStorage("radiogramGlow") private var glow = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var segmentStarted: TimeInterval?
    @State private var segmentDuration = 0
    @State private var segmentSpeed = 1.5
    @State private var playback: Task<Void, Never>?
    @State private var player: AVAudioPlayer?
    @State private var showText = false
    @State private var transcriptHeight: CGFloat = 0
    @State private var issue = ""
    @State private var pulse = false
    @State private var revealed = 0
    @State private var activeLetter: Int?
    @State private var elapsed = 0
    @State private var playIndex = 0
    @State private var settings = false
    private var receiver: Bool { display == "receiver" }
    private var sonar: Bool { display == "sonar" }
    private let ink = Color(red: 0.86, green: 0.93, blue: 0.89)

    init(text: String) {
        self.text = text
    }

    private var waveform: [MorseTimings.Segment] { decoded }
    @State private var total = 0
    private var signalColor: Color {
        receiver ? Color(red: 1, green: 0.81, blue: 0.46) : Color(red: 0.64, green: 0.98, blue: 0.67)
    }

    private var metal: [Color] {
        receiver
            ? [Color(red: 0.20, green: 0.27, blue: 0.29), Color(red: 0.06, green: 0.10, blue: 0.11)]
            : [Color(red: 0.12, green: 0.22, blue: 0.19), Color(red: 0.03, green: 0.09, blue: 0.07)]
    }

    private var screen: Color { Color(red: 0.024, green: 0.098, blue: 0.067) }

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            HStack(spacing: 8) {
                Image(systemName: "antenna.radiowaves.left.and.right")
                VStack(alignment: .leading, spacing: 2) {
                    Text("Радиограмма").font(.subheadline.weight(.semibold))
                    Text("Азбука Морзе").font(.caption2).foregroundStyle(ink.opacity(0.74))
                }
                Spacer()
                Circle().fill(signalColor.opacity(pulse ? 1 : 0.25)).frame(width: 8, height: 8)
                    .shadow(color: signalColor.opacity(pulse && glow ? 0.9 : 0), radius: 5)
                Button("Настройки радиограмм", systemImage: "gearshape") { settings = true }.labelStyle(.iconOnly)
            }
            scope.frame(height: 55)
                .background(screen, in: RoundedRectangle(cornerRadius: 11))
                .overlay { RoundedRectangle(cornerRadius: 11).strokeBorder(signalColor.opacity(0.22)) }
                .clipShape(RoundedRectangle(cornerRadius: 11))
            HStack(spacing: 8) {
                Button {
                    if playback != nil { stop() } else { start() }
                } label: {
                    Image(systemName: playback == nil ? "play.fill" : "pause.fill")
                        .foregroundStyle(signalColor)
                        .font(.system(size: 23, weight: .semibold))
                        .frame(width: 54, height: 54)
                        .background(metal[0], in: Circle())
                        .overlay { Circle().strokeBorder(signalColor.opacity(0.56)) }
                }.buttonStyle(.plain)
                    .disabled(decoded.isEmpty)
                    .opacity(decoded.isEmpty ? 0.6 : 1)
                    .accessibilityLabel(playback == nil ? "Воспроизвести радиограмму" : "Пауза")
                progressMeter
                Button(speedLabel(speed)) { speed = speed == 1 ? 1.5 : speed == 1.5 ? 2 : 1 }
                    .font(.caption.monospaced())
                    .frame(width: 38)
                    .lineLimit(1)
            }
            Button(showText ? "Скрыть текст" : "Показать текст") {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.26)) { showText.toggle() }
            }.font(.caption)
            transcriptPanel
            if !issue.isEmpty { Text(issue).font(.caption).foregroundStyle(.secondary) }
        }
        .frame(minWidth: 180, idealWidth: 236, maxWidth: 236)
        .padding(11)
        .foregroundStyle(ink)
        .tint(signalColor)
        .background(LinearGradient(colors: metal, startPoint: .top, endPoint: .bottom),
                    in: RoundedRectangle(cornerRadius: 19))
        .overlay {
            RoundedRectangle(cornerRadius: 19).strokeBorder(
                LinearGradient(colors: [ink.opacity(0.40), ink.opacity(0.10)], startPoint: .top, endPoint: .bottom)
            )
        }
        .sheet(isPresented: $settings) {
            NavigationStack {
                OceanSettingsForm {
                    SettingsChoices("Вид", selection: $display) {
                        Text("Радиоприёмник").tag("receiver")
                        Text("Терминал связи").tag("terminal")
                        Text("Гидроакустическая станция").tag("sonar")
                    }
                    SettingsChoices("Скорость", selection: $speed) {
                        ForEach([1.0, 1.5, 2.0], id: \.self) { Text(speedLabel($0)).tag($0) }
                    }
                    LabeledContent("Частота", value: "\(Int(frequency)) Гц")
                    Slider(value: $frequency, in: 450...950, step: 10) { Text("Частота") }
                    Slider(value: $volume, in: 0...30, step: 1) { Text("Громкость") }
                    Toggle("Свечение экрана", isOn: $glow)
                }
                .navigationTitle("Настройки радиограмм").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { settings = false } } }
            }
        }
        .onConversationMediaVisibility(0.20) { shown in
            if !shown { stop() }
        }
        .task(id: text) {
            guard decoded.isEmpty else { return }
            let value = text
            let segments = await Task.detached(priority: .utility) { MorseTimings.encode(value) }.value
            guard !Task.isCancelled else { return }
            decoded = segments
            total = segments.reduce(0) { $0 + $1.duration }
        }
        .onChange(of: text) {
            stop()
            decoded = []
            total = 0
            elapsed = 0
            playIndex = 0
            revealed = 0
        }
        .onDisappear { stop() }
    }

    private var transcriptPanel: some View {
        Text(text)
            .font(.system(.footnote, design: receiver ? .default : .monospaced))
            .frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
            .padding(6)
            .hidden()
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { transcriptHeight = $0 }
            .overlay(alignment: .topLeading) {
                Text(transcript(full: playback == nil))
                    .font(.system(.footnote, design: receiver ? .default : .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(6)
                    .textSelection(.enabled)
            }
            .frame(height: showText ? transcriptHeight : 0, alignment: .top)
            .background(screen, in: RoundedRectangle(cornerRadius: 8))
            .clipped()
            .opacity(showText ? 1 : 0)
            .accessibilityHidden(!showText)
    }

    private func transcript(full: Bool) -> AttributedString {
        let end = full ? text.count : min(text.count, revealed)
        let offset = full ? 0 : max(0, end - 46)
        let visible = text.dropFirst(offset).prefix(end - offset)
        guard let activeLetter, activeLetter >= offset,
              let start = visible.index(visible.startIndex, offsetBy: activeLetter - offset, limitedBy: visible.endIndex),
              start < visible.endIndex else { return AttributedString(visible) }
        let endIndex = visible.index(after: start)
        var playing = AttributedString(visible[start..<endIndex])
        playing.backgroundColor = signalColor
        playing.foregroundColor = .black
        return AttributedString(visible[..<start]) + playing + AttributedString(visible[endIndex...])
    }

    private var progressMeter: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 20, paused: playback == nil || reduceMotion)) { _ in
            let part = segmentStarted.map { min(Double(segmentDuration), max(0, (ProcessInfo.processInfo.systemUptime - $0) * 1000 * segmentSpeed)) } ?? 0
            let progress = total > 0 ? min(1, max(0, (Double(elapsed) + part) / Double(total))) : 0
            VStack(spacing: 5) {
                GeometryReader { proxy in
                    ZStack(alignment: .leading) {
                        Capsule().fill(signalColor.opacity(0.15))
                        Capsule().fill(signalColor).frame(width: proxy.size.width * progress)
                    }
                }
                .frame(height: 5)
                .clipShape(Capsule())
                Text("\(clock(elapsed + Int(part))) / \(clock(total))")
                    .font(.caption2.monospacedDigit())
                    .lineLimit(1)
                    .minimumScaleFactor(0.75)
            }.frame(maxWidth: .infinity)
                .accessibilityLabel("Прогресс радиограммы")
                .accessibilityValue("\(Int(progress * 100))%")
        }
    }

    private var scope: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 20, paused: playback == nil || reduceMotion)) { frame in
            let time = playback == nil || reduceMotion ? 0 : frame.date.timeIntervalSinceReferenceDate
            Canvas { canvas, size in
                func stroke(_ start: CGPoint, _ end: CGPoint, opacity: Double, width: Double = 1) {
                    var path = Path()
                    path.move(to: start)
                    path.addLine(to: end)
                    canvas.stroke(path, with: .color(signalColor.opacity(opacity)), lineWidth: width)
                }
                if receiver {
                    let center = CGPoint(x: size.width / 2, y: size.height * 0.87)
                    let radius = size.height * 0.70
                    func point(_ angle: Double, _ radius: CGFloat) -> CGPoint {
                        CGPoint(x: center.x + cos(angle) * radius, y: center.y + sin(angle) * radius)
                    }
                    for tick in 0...10 {
                        let angle = .pi * (1.12 + Double(tick) * 0.076)
                        stroke(point(angle, radius - 5), point(angle, radius), opacity: 0.56)
                    }
                    stroke(center, point(.pi * (pulse ? 1.82 : 1.14), radius), opacity: 1, width: 2)
                    canvas.fill(Path(ellipseIn: CGRect(x: center.x - 2, y: center.y - 2, width: 4, height: 4)),
                                with: .color(signalColor))
                } else {
                    for row in 1...8 {
                        let y = size.height * Double(row) / 9
                        stroke(CGPoint(x: 0, y: y), CGPoint(x: size.width, y: y), opacity: 0.10)
                    }
                    if sonar {
                        for column in 1...10 {
                            let x = size.width * Double(column) / 11
                            stroke(CGPoint(x: x, y: 0), CGPoint(x: x, y: size.height), opacity: 0.10)
                        }
                        let radar = CGPoint(x: size.width * 0.88, y: size.height / 2)
                        let radius = size.height * 0.36
                        let bounds = CGRect(x: radar.x - radius, y: radar.y - radius, width: 2 * radius, height: 2 * radius)
                        canvas.stroke(Path(ellipseIn: bounds), with: .color(signalColor.opacity(0.30)))
                        if playback != nil {
                            for tail in (0...16).reversed() {
                                let angle = time * 2.4 - Double(tail) * 0.08
                                let tip = CGPoint(x: radar.x + cos(angle) * radius, y: radar.y + sin(angle) * radius)
                                stroke(radar, tip, opacity: Double(17 - tail) / 27)
                            }
                        }
                    }
                    let trace = Path { path in
                        for step in 0...90 {
                            let x = size.width * (sonar ? 0.72 : 1) * Double(step) / 90
                            let wave = sin(Double(step) * 0.67 + time * 22) * sin(Double(step) * 0.21)
                            let y = size.height * (0.48 + wave * (pulse ? 0.35 : 0.025))
                            if step == 0 { path.move(to: CGPoint(x: x, y: y)) }
                            else { path.addLine(to: CGPoint(x: x, y: y)) }
                        }
                    }
                    if pulse && glow { canvas.stroke(trace, with: .color(signalColor.opacity(0.18)), lineWidth: 6) }
                    canvas.stroke(trace, with: .color(signalColor.opacity(pulse ? 1 : 0.53)), lineWidth: 1.4)
                }
            }
        }
        .accessibilityLabel(receiver ? "Стрелочный индикатор" : sonar ? "Гидролокатор" : "Терминал связи")
    }

    private func speedLabel(_ value: Double) -> String { value == 1.5 ? "×1,5" : "×\(Int(value))" }

    private func clock(_ milliseconds: Int) -> String {
        let seconds = Int(Double(milliseconds) / (speed * 1000))
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }

    private func start() {
        guard !waveform.isEmpty, playback == nil else { return }
        if !showText {
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.26)) { showText = true }
        }
        if playIndex >= waveform.count { playIndex = 0; elapsed = 0; revealed = 0 }
        issue = ""
        playback = Task {
            defer { playback = nil; pulse = false; activeLetter = nil; segmentStarted = nil }
            do {
                let toneFrequency = frequency
                let samples = try await Task.detached(priority: .userInitiated) {
                    try AVAudioSession.sharedInstance().setCategory(.playback)
                    try AVAudioSession.sharedInstance().setActive(true)
                    return (Self.tone(milliseconds: 80, frequency: toneFrequency),
                            Self.tone(milliseconds: 240, frequency: toneFrequency))
                }.value
                try Task.checkCancellation()
                let dot = try AVAudioPlayer(data: samples.0)
                let dash = try AVAudioPlayer(data: samples.1)
                for sound in [dot, dash] {
                    sound.enableRate = true
                    sound.volume = Float(volume / 30)
                }
                dot.prepareToPlay()
                dash.prepareToPlay()
                while playIndex < waveform.count {
                    try Task.checkCancellation()
                    let segment = waveform[playIndex]
                    segmentDuration = segment.duration
                    segmentSpeed = speed
                    segmentStarted = ProcessInfo.processInfo.systemUptime
                    pulse = segment.sound
                    activeLetter = segment.letter
                    if let letter = segment.letter { revealed = max(revealed, letter + 1) }
                    if segment.sound {
                        player = segment.duration == 80 ? dot : dash
                        player?.rate = Float(segmentSpeed)
                        player?.currentTime = 0
                        player?.play()
                    }
                    try await Task.sleep(for: .milliseconds(Int(Double(segment.duration) / segmentSpeed)))
                    segmentStarted = nil
                    elapsed += segment.duration
                    if let reveal = segment.reveal { revealed = reveal }
                    playIndex += 1
                }
                revealed = text.count
            } catch is CancellationError {} catch {
                issue = error.localizedDescription
            }
        }
    }

    private func stop() {
        playback?.cancel()
        player?.stop()
    }

    nonisolated private static func tone(milliseconds: Int, frequency: Double) -> Data {
        let rate = 8000
        let samples = rate * milliseconds / 1000
        var data = Data()
        func ascii(_ text: String) { data.append(contentsOf: text.utf8) }
        func word<T: FixedWidthInteger>(_ number: T) {
            var little = number.littleEndian
            withUnsafeBytes(of: &little) { data.append(contentsOf: $0) }
        }
        ascii("RIFF")
        word(UInt32(36 + samples * 2))
        ascii("WAVEfmt ")
        word(UInt32(16))
        word(UInt16(1))
        word(UInt16(1))
        word(UInt32(rate))
        word(UInt32(rate * 2))
        word(UInt16(2))
        word(UInt16(16))
        ascii("data")
        word(UInt32(samples * 2))
        for index in 0..<samples {
            let envelope = min(1, Double(min(index, samples - index)) / 36)
            let value = sin(Double(index) * 2 * .pi * frequency / Double(rate)) * envelope
            word(Int16(value * 7700))
        }
        return data
    }
}
