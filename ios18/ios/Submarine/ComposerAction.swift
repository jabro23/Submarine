import AVFoundation
import SwiftUI

@MainActor
enum RecordingHaptics {
    static func beforeStart() async throws {
        guard UserDefaults.standard.object(forKey: "recordingHaptics") as? Bool ?? true else { return }
        let feedback = UIImpactFeedbackGenerator(style: .light)
        feedback.prepare()
        feedback.impactOccurred()
        try await Task.sleep(for: .milliseconds(90))
    }
}

enum ComposerMode: String, CaseIterable {
    case voice, video, radio

    var title: String {
        switch self {
        case .voice: "Голосовое сообщение"
        case .video: "Видеокружок"
        case .radio: "Радиограмма"
        }
    }

    var symbol: String {
        switch self {
        case .voice: "mic.fill"
        case .video: "video.fill"
        case .radio: "waveform.path"
        }
    }

    var next: Self {
        switch self {
        case .voice: .video
        case .video: .radio
        case .radio: .voice
        }
    }
}

private enum ComposerGlyph: String {
    case send, video, voice, radio, check, recording

    init(symbol: String) {
        switch symbol {
        case "video.fill": self = .video
        case "mic.fill": self = .voice
        case "waveform", "waveform.path": self = .radio
        case "checkmark": self = .check
        case "record.circle": self = .recording
        default: self = .send
        }
    }
}

private struct ComposerMark: View {
    let glyph: ComposerGlyph
    let ink: Color
    @Environment(\.layoutDirection) private var layoutDirection

    var body: some View {
        Canvas { context, size in
            var drawing = context
            drawing.scaleBy(x: size.width / 24, y: size.height / 24)
            func line(_ width: CGFloat, opacity: Double = 1, _ draw: (inout Path) -> Void) {
                drawing.stroke(Path(draw), with: .color(ink.opacity(opacity)),
                               style: StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round))
            }
            func fill(_ path: Path) { drawing.fill(path, with: .color(ink)) }
            switch glyph {
            case .send:
                line(2.65) { path in
                    path.move(to: CGPoint(x: 7, y: 17)); path.addLine(to: CGPoint(x: 18, y: 6))
                    path.addLine(to: CGPoint(x: 18, y: 12))
                    path.move(to: CGPoint(x: 18, y: 6)); path.addLine(to: CGPoint(x: 12, y: 6))
                }
                line(2, opacity: 0.74) { path in
                    path.move(to: CGPoint(x: 5, y: 14)); path.addLine(to: CGPoint(x: 9, y: 10))
                    path.move(to: CGPoint(x: 11, y: 19)); path.addLine(to: CGPoint(x: 15, y: 15))
                }
            case .video:
                line(2.2) { $0.addEllipse(in: CGRect(x: 2.8, y: 2.8, width: 18.4, height: 18.4)) }
                fill(Path(roundedRect: CGRect(x: 6.7, y: 9, width: 7.8, height: 6), cornerRadius: 1.5))
                fill(Path { path in
                    path.move(to: CGPoint(x: 13.5, y: 11.1)); path.addLine(to: CGPoint(x: 17.4, y: 9))
                    path.addLine(to: CGPoint(x: 17.4, y: 15)); path.addLine(to: CGPoint(x: 13.5, y: 12.9))
                    path.closeSubpath()
                })
            case .voice:
                fill(Path(roundedRect: CGRect(x: 9.4, y: 3.8, width: 5.2, height: 9.7), cornerRadius: 2.6))
                line(2.2) { path in
                    path.move(to: CGPoint(x: 6.7, y: 10.8)); path.addLine(to: CGPoint(x: 6.7, y: 12.3))
                    path.addCurve(to: CGPoint(x: 17.3, y: 12.3), control1: CGPoint(x: 6.7, y: 18.1), control2: CGPoint(x: 17.3, y: 18.1))
                    path.addLine(to: CGPoint(x: 17.3, y: 10.8))
                    path.move(to: CGPoint(x: 12, y: 16.7)); path.addLine(to: CGPoint(x: 12, y: 20.2))
                    path.move(to: CGPoint(x: 9, y: 20.2)); path.addLine(to: CGPoint(x: 15, y: 20.2))
                }
            case .radio:
                let center = CGPoint(x: 12, y: 11.3)
                fill(Path(ellipseIn: CGRect(x: 10.2, y: 9.5, width: 3.6, height: 3.6)))
                for (radius, offset) in [(4.5, 42.0), (8.0, 40.0)] {
                    for course in [0.0, 180.0] {
                        line(2.2) { $0.addArc(center: center, radius: radius, startAngle: .degrees(course - offset), endAngle: .degrees(course + offset), clockwise: false) }
                    }
                }
                line(2.2) { path in
                    path.move(to: CGPoint(x: 12, y: 16.1)); path.addLine(to: CGPoint(x: 12, y: 20))
                }
            case .check:
                line(2.65) { path in
                    path.move(to: CGPoint(x: 5, y: 12)); path.addLine(to: CGPoint(x: 10, y: 17))
                    path.addLine(to: CGPoint(x: 19, y: 7))
                }
            case .recording:
                line(2.2) { $0.addEllipse(in: CGRect(x: 3, y: 3, width: 18, height: 18)) }
                fill(Path(ellipseIn: CGRect(x: 7, y: 7, width: 10, height: 10)))
            }
        }
        .frame(width: 26, height: 26)
        .scaleEffect(x: glyph == .send && layoutDirection == .rightToLeft ? -1 : 1, y: 1)
    }
}

private struct ComposerActionFace: View {
    let icon: String
    let accent: Color
    let ink: Color
    let pressed: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var enabled

    var body: some View {
        let glyph = ComposerGlyph(symbol: icon)
        let color = enabled ? accent : Color(rgb: 0x777D83)
        ZStack {
            Circle().fill(LinearGradient(stops: [
                .init(color: color.mix(with: .white, by: pressed ? 0.12 : 0.25), location: 0),
                .init(color: color, location: 0.54),
                .init(color: color.mix(with: .black, by: 0.27), location: 1)
            ], startPoint: .top, endPoint: .bottom))
            Circle().fill(RadialGradient(colors: [.white.opacity(pressed ? 0.08 : 0.2), .clear],
                                         center: UnitPoint(x: 0.31, y: 0.19), startRadius: 0, endRadius: 29))
            Circle().strokeBorder(LinearGradient(colors: [.white.opacity(0.46), .black.opacity(0.26)],
                                                 startPoint: .top, endPoint: .bottom), lineWidth: 1)
            Circle().strokeBorder(.white.opacity(0.12), lineWidth: 0.6).padding(1)
            ComposerMark(glyph: glyph, ink: enabled ? ink : .white)
                .id(glyph)
                .transition(.opacity.combined(with: .scale(scale: 0.96)))
        }
        .frame(width: 44, height: 44)
        .scaleEffect(pressed && enabled ? 0.9 : 1)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: glyph)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.16), value: enabled)
        .animation(reduceMotion ? nil : .easeInOut(duration: pressed ? 0.09 : 0.16), value: pressed)
    }
}

private struct ComposerFaceStyle: ButtonStyle {
    let icon: String
    let accent: Color
    let ink: Color

    func makeBody(configuration: Configuration) -> some View {
        ComposerActionFace(icon: icon, accent: accent, ink: ink, pressed: configuration.isPressed)
            .frame(width: 44, height: 44)
            .contentShape(Rectangle())
    }
}

struct ComposerSendButton: View {
    let title: String
    let icon: String
    let action: () -> Void
    private var colors = OceanColors()

    init(title: String, icon: String, action: @escaping () -> Void) {
        self.title = title
        self.icon = icon
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            Color.clear.frame(width: 44, height: 44).contentShape(Rectangle())
        }
            .buttonStyle(ComposerFaceStyle(icon: icon, accent: colors.accent, ink: colors.accentForeground))
            .frame(width: 44, height: 44)
            .contentShape(Rectangle())
            .accessibilityLabel(title)
    }
}

struct ComposerHoldButton: View {
    let title: String
    let icon: String
    let ink: UIColor
    let fill: UIColor
    let tap: () -> Void
    let begin: () -> Void
    let end: (Bool) -> Void
    @State private var pressed = false

    init(title: String, icon: String, ink: UIColor, fill: UIColor, tap: @escaping () -> Void,
         begin: @escaping () -> Void, end: @escaping (Bool) -> Void) {
        self.title = title
        self.icon = icon
        self.ink = ink
        self.fill = fill
        self.tap = tap
        self.begin = begin
        self.end = end
    }

    var body: some View {
        ComposerActionFace(icon: icon, accent: Color(uiColor: fill), ink: Color(uiColor: ink), pressed: pressed)
            .accessibilityHidden(true)
            .overlay {
                ComposerHoldTarget(title: title, pressed: $pressed, tap: tap, begin: begin, end: end)
            }
    }
}

private struct ComposerHoldTarget: UIViewRepresentable {
    let title: String
    @Binding var pressed: Bool
    let tap: () -> Void
    let begin: () -> Void
    let end: (Bool) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(owner: self) }

    func makeUIView(context: Context) -> UIButton {
        let button = UIButton(type: .custom)
        button.addTarget(context.coordinator, action: #selector(Coordinator.tapped), for: .touchUpInside)
        button.addTarget(context.coordinator, action: #selector(Coordinator.down), for: [.touchDown, .touchDragEnter])
        button.addTarget(context.coordinator, action: #selector(Coordinator.up), for: [.touchUpOutside, .touchCancel, .touchDragExit])
        let hold = UILongPressGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.held(_:)))
        hold.minimumPressDuration = 0.45
        button.addGestureRecognizer(hold)
        return button
    }

    func updateUIView(_ button: UIButton, context: Context) {
        context.coordinator.owner = self
        button.accessibilityLabel = title
        button.accessibilityHint = "Нажмите для смены режима, удерживайте для записи."
    }

    final class Coordinator: NSObject {
        var owner: ComposerHoldTarget
        private var start: CGPoint?
        init(owner: ComposerHoldTarget) { self.owner = owner }

        @objc func down() { owner.pressed = true }
        @objc func up() { owner.pressed = false }
        @objc func tapped() { up(); owner.tap() }

        @objc func held(_ recognizer: UILongPressGestureRecognizer) {
            let current = recognizer.location(in: recognizer.view?.window)
            switch recognizer.state {
            case .began:
                down()
                start = current
                owner.begin()
            case .changed:
                if let start, current.x < start.x - 100 { finish(false) }
            case .ended: finish(true)
            case .cancelled, .failed: finish(false)
            default: break
            }
        }

        private func finish(_ keep: Bool) {
            up()
            guard start != nil else { return }
            start = nil
            owner.end(keep)
        }
    }
}

@MainActor
final class ComposerVoice: ObservableObject {
    @Published private(set) var startedAt: Date?
    private var recorder: AVAudioRecorder?
    private var folder: URL?
    private var request: UUID?
    private var timeout: Task<Void, Never>?

    func start(onReady: @escaping (Result<OutgoingFile, Error>) -> Void) async {
        guard request == nil, recorder == nil else { return }
        let id = UUID()
        request = id
        do {
            let permitted = await AVAudioApplication.requestRecordPermission()
            guard request == id else { return }
            guard permitted else { throw MediaError.microphone }
            try await RecordingHaptics.beforeStart()
            guard request == id else { return }
            let directory = FileManager.default.temporaryDirectory.appendingPathComponent(ChatEvent.identifier())
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
            folder = directory
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playAndRecord, options: [.defaultToSpeaker])
            try session.setActive(true)
            let recording = try AVAudioRecorder(url: directory.appendingPathComponent("Голосовое.m4a"), settings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: 1,
                AVEncoderBitRateKey: 64_000
            ])
            guard recording.record() else { throw MediaError.unavailable }
            recorder = recording
            startedAt = Date()
            timeout = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(60)) }
                catch { return }
                self?.stop(keep: true, onReady: onReady)
            }
        } catch {
            reset()
            onReady(.failure(error))
        }
    }

    func stop(keep: Bool, onReady: (Result<OutgoingFile, Error>) -> Void) {
        defer { reset() }
        guard let recorder else { return }
        let usable = recorder.currentTime > 0.18
        recorder.stop()
        guard keep, usable else { return }
        onReady(Result {
            let bytes = try MediaFile.read(recorder.url)
            return OutgoingFile(name: "Голосовое.m4a", mime: "audio/x-submarine-voice", bytes: bytes)
        })
    }

    private func reset() {
        let ownedAudioSession = folder != nil
        request = nil
        timeout?.cancel()
        timeout = nil
        recorder?.stop()
        recorder = nil
        startedAt = nil
        if let folder { try? FileManager.default.removeItem(at: folder) }
        folder = nil
        if ownedAudioSession {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }
}
