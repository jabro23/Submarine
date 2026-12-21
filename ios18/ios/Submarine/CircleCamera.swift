@preconcurrency import AVFoundation
import AVKit
import SwiftUI

enum CircleHoldGesture { case holding, released }

struct CircleCamera: View {
    @AppStorage("videoPorthole") private var porthole = PortholeStyle.thin.rawValue
    @AppStorage("circleBubbles") private var bubbles = CircleBubblesMode.audio.rawValue
    @AppStorage("frontCircleCamera") private var preferFront = true
    @AppStorage("mirrorCircleRecording") private var mirrorRecording = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.openURL) private var openURL
    @State private var closing = false
    private var colors = OceanColors()
    @StateObject private var camera = CircleCapture()
    @State private var reviewPlayer: AVPlayer?
    @State private var levels: [Double] = []
    let autoStart: Bool
    var hold: CircleHoldGesture?
    var sendOnRelease = false
    let completion: (URL?) -> Void

    init(autoStart: Bool, hold: CircleHoldGesture? = nil, sendOnRelease: Bool = false,
         completion: @escaping (URL?) -> Void) {
        self.autoStart = autoStart
        self.hold = hold
        self.sendOnRelease = sendOnRelease
        self.completion = completion
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Button(action: cancel) {
                    Image(systemName: "chevron.left")
                        .font(.body.weight(.semibold))
                        .frame(width: 44, height: 44)
                        .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Закрыть запись видеокружка")
                Text("Видеокружок").font(colors.font(.headline, weight: .semibold))
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 12).padding(.vertical, 6)
            if !camera.ready && !camera.issue.isEmpty {
                unavailable
            } else {
                GeometryReader { geometry in
                    ViewThatFits(in: .vertical) {
                        layout(maximum: max(1, min(350, geometry.size.width - 32)))
                        layout(maximum: max(1, min(158, geometry.size.width - 32)))
                    }
                    .padding(16).frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
        }
        .background {
            if camera.front && camera.light { Color.white.ignoresSafeArea() }
            else { OceanBackground().ignoresSafeArea() }
        }
        .task {
            await camera.prepare(front: preferFront)
            if autoStart && hold != .released { camera.start(mirrorSelfie: mirrorRecording) }
        }
        .onChange(of: hold) {
            guard hold == .released else { return }
            if camera.started != nil { camera.stop() }
            else if camera.recorded != nil { handleRecorded() }
            else if camera.issue.isEmpty { completion(nil) }
        }
        .task(id: camera.started) {
            levels = []
            guard camera.started != nil, !reduceMotion else { return }
            while !Task.isCancelled {
                let mode = CircleBubblesMode(rawValue: bubbles) ?? .audio
                if mode == .audio { levels.append(await camera.soundLevel()) }
                else if mode == .subtle { levels.append(0) }
                do { try await Task.sleep(for: .milliseconds(50)) }
                catch { break }
            }
        }
        .onChange(of: camera.recorded) { handleRecorded() }
        .onDisappear {
            reviewPlayer?.pause()
            camera.close()
        }
    }

    private var unavailable: some View {
        VStack(spacing: 16) {
            Image(systemName: "video.slash").font(.system(size: 38)).foregroundStyle(colors.accent)
            Text(camera.issue).font(colors.font(.body, weight: .medium)).multilineTextAlignment(.center)
            if camera.permissionDenied, let settings = URL(string: UIApplication.openSettingsURLString) {
                Button("Открыть настройки iOS", systemImage: "gearshape") { openURL(settings) }
                    .buttonStyle(.bordered)
            }
            Button(action: cancel) {
                Label("Закрыть", systemImage: "xmark")
                    .font(colors.font(.body, weight: .semibold))
                    .foregroundStyle(colors.background)
                    .padding(.horizontal, 22)
                    .frame(minHeight: 48)
                    .background(colors.accent, in: Capsule())
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
        }
        .padding(20)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func cancel() {
        guard !closing else { return }
        closing = true
        reviewPlayer?.pause()
        camera.close()
        completion(nil)
    }

    private func handleRecorded() {
        guard !closing, let url = camera.recorded, hold != .holding else { return }
        if hold == .released && sendOnRelease { completion(camera.takeRecording()) }
        else { reviewPlayer = AVPlayer(url: url) }
    }

    private func layout(maximum: CGFloat) -> some View {
        VStack(spacing: 12) {
            Group {
                if let reviewPlayer, let url = camera.recorded {
                    CircleVideoPlayback(player: reviewPlayer, url: url, startsAutomatically: true)
                } else {
                    CircleCameraPreview(session: camera.session, front: camera.front)
                        .clipShape(Circle())
                        .overlay { CirclePorthole(style: PortholeStyle(rawValue: porthole) ?? .thin) }
                        .overlay {
                            if camera.started != nil && !reduceMotion {
                                CirclePlaybackBubbles(mode: CircleBubblesMode(rawValue: bubbles) ?? .audio,
                                                      time: Double(levels.count) * 0.05, sound: .init(levels: levels))
                            }
                        }
                }
            }
            .aspectRatio(1, contentMode: .fit)
            .frame(width: maximum, height: maximum)
            .padding(.top, CirclePlaybackBubbles.headroom(for: maximum))
            if camera.ready, camera.recorded == nil {
                HStack(spacing: 20) {
                    Button("Сменить камеру", systemImage: "camera.rotate") {
                        Task { if await camera.flip() { preferFront = camera.front } }
                    }
                    .disabled(camera.started != nil || !camera.canFlip)
                    Button(camera.front ? "Подсветка экрана" : "Фонарик",
                           systemImage: camera.light ? "bolt.fill" : "bolt.slash") { camera.toggleLight() }
                        .disabled(!camera.front && !camera.hasTorch)
                }
                .labelStyle(.iconOnly).buttonStyle(.bordered)
            }
            if let started = camera.started {
                TimelineView(.periodic(from: started, by: 1)) { context in
                    let seconds = max(0, 60 - Int(context.date.timeIntervalSince(started)))
                    Label(String(format: "Запись · %d:%02d", seconds / 60, seconds % 60), systemImage: "record.circle.fill")
                        .foregroundStyle(.red).font(.footnote.monospacedDigit())
                        .accessibilityLabel("Идёт запись видеокружка")
                }
                if hold == .holding {
                    Text("Отпустите для завершения").font(.footnote).foregroundStyle(.secondary)
                } else {
                    Button("Остановить запись", systemImage: "stop.fill") { camera.stop() }.buttonStyle(.borderedProminent)
                }
            } else if camera.recorded != nil {
                Button("Прикрепить видеокружок", systemImage: "checkmark") {
                    completion(camera.takeRecording())
                }.buttonStyle(.borderedProminent)
                Button("Перезаписать", systemImage: "arrow.counterclockwise") {
                    reviewPlayer?.pause()
                    reviewPlayer = nil
                    camera.discardRecording()
                    camera.start(mirrorSelfie: mirrorRecording)
                }
            } else if camera.ready {
                Button("Начать запись", systemImage: "record.circle") { camera.start(mirrorSelfie: mirrorRecording) }.buttonStyle(.borderedProminent)
            } else if camera.issue.isEmpty { ProgressView() }
            if !camera.issue.isEmpty { Text(camera.issue).font(.footnote).foregroundStyle(.secondary) }
        }
    }
}

private struct CircleCameraPreview: UIViewRepresentable {
    let session: AVCaptureSession
    let front: Bool

    func makeUIView(context: Context) -> Preview {
        let view = Preview()
        view.preview.videoGravity = .resizeAspectFill
        view.preview.session = session
        return view
    }

    func updateUIView(_ uiView: Preview, context: Context) {
        guard let video = uiView.preview.connection else { return }
        if video.isVideoRotationAngleSupported(90) { video.videoRotationAngle = 90 }
        if video.isVideoMirroringSupported {
            video.automaticallyAdjustsVideoMirroring = false
            video.isVideoMirrored = front
        }
    }

    final class Preview: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    }
}

@MainActor
private final class CircleCapture: NSObject, ObservableObject, AVCaptureFileOutputRecordingDelegate {
    let session = AVCaptureSession()
    private let output = AVCaptureMovieFileOutput()
    private let queue = DispatchQueue(label: "app.submarine.circle-camera")

    @Published private(set) var ready = false
    @Published private(set) var started: Date?
    @Published private(set) var recorded: URL?
    @Published private(set) var issue = ""
    @Published private(set) var permissionDenied = false
    @Published private(set) var light = false
    @Published private(set) var front = true
    @Published private(set) var hasTorch = false
    let canFlip = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) != nil
        && AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front) != nil
    private var folder: URL?
    private var starting: Task<Void, Never>?
    private var closed = false

    func prepare(front requestedFront: Bool) async {
        guard AVCaptureDevice.default(for: .video) != nil else {
            #if targetEnvironment(simulator)
            issue = "Этот симулятор не предоставляет камеру. Запись можно проверить на iPhone."
            #else
            issue = "Камера недоступна на этом устройстве."
            #endif
            return
        }
        let video = await AVCaptureDevice.requestAccess(for: .video)
        let audio = await AVAudioApplication.requestRecordPermission()
        guard !Task.isCancelled, !closed else { return }
        guard video, audio else {
            permissionDenied = true
            issue = "Разрешите камеру и микрофон в настройках iOS."
            return
        }
        let session = self.session
        let output = self.output
        let camera: AVCaptureDevice? = await withCheckedContinuation { continuation in
            queue.async {
                let position = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video,
                                                       position: requestedFront ? .front : .back)
                    ?? AVCaptureDevice.default(for: .video)
                guard let position, let microphone = AVCaptureDevice.default(for: .audio),
                      let video = try? AVCaptureDeviceInput(device: position),
                      let audio = try? AVCaptureDeviceInput(device: microphone) else {
                    continuation.resume(returning: nil)
                    return
                }
                session.beginConfiguration()
                if session.canSetSessionPreset(.vga640x480) { session.sessionPreset = .vga640x480 }
                let compatible = session.canAddInput(video) && session.canAddInput(audio) && session.canAddOutput(output)
                if compatible {
                    session.addInput(video)
                    session.addInput(audio)
                    session.addOutput(output)
                    output.maxRecordedDuration = CMTime(seconds: 60, preferredTimescale: 600)
                    output.maxRecordedFileSize = 18 * 1024 * 1024
                    if let connection = output.connection(with: .video), connection.isVideoRotationAngleSupported(90) {
                        connection.videoRotationAngle = 90
                    }
                }
                session.commitConfiguration()
                if compatible { session.startRunning() }
                continuation.resume(returning: compatible ? position : nil)
            }
        }
        guard !Task.isCancelled, !closed else { stopSession(); return }
        ready = camera != nil
        front = camera?.position == .front
        hasTorch = camera?.hasTorch == true
        if !ready { issue = "Не удалось запустить камеру." }
    }

    func flip() async -> Bool {
        guard ready, canFlip, started == nil, !closed else { return false }
        if light { toggleLight() }
        let position: AVCaptureDevice.Position = front ? .back : .front
        let (session, output) = (self.session, self.output)
        let camera: AVCaptureDevice? = await withCheckedContinuation { continuation in
            queue.async {
                guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position),
                      let input = try? AVCaptureDeviceInput(device: device),
                      let previous = session.inputs.compactMap({ $0 as? AVCaptureDeviceInput })
                        .first(where: { $0.device.hasMediaType(.video) }) else {
                    continuation.resume(returning: nil)
                    return
                }
                session.beginConfiguration()
                session.removeInput(previous)
                let switched = session.canAddInput(input)
                session.addInput(switched ? input : previous)
                if let connection = output.connection(with: .video), connection.isVideoRotationAngleSupported(90) {
                    connection.videoRotationAngle = 90
                }
                session.commitConfiguration()
                continuation.resume(returning: switched ? device : nil)
            }
        }
        guard let camera, !closed else { return false }
        front = camera.position == .front
        hasTorch = camera.hasTorch
        return true
    }

    func toggleLight() {
        guard ready, !closed else { return }
        if front {
            light.toggle()
        } else if hasTorch {
            let enabled = !light
            let session = self.session
            queue.async {
                guard let device = session.inputs.compactMap({ $0 as? AVCaptureDeviceInput })
                    .map(\.device).first(where: \.hasTorch) else { return }
                do {
                    try device.lockForConfiguration()
                    defer { device.unlockForConfiguration() }
                    if enabled { try device.setTorchModeOn(level: 0.7) }
                    else { device.torchMode = .off }
                    Task { @MainActor in if !self.closed { self.light = enabled } }
                } catch {
                    Task { @MainActor in self.issue = "Не удалось переключить фонарик." }
                }
            }
        }
    }

    func soundLevel() async -> Double {
        let output = self.output
        return await withCheckedContinuation { continuation in
            queue.async {
                let power = output.connection(with: .audio)?.audioChannels.map(\.averagePowerLevel).max() ?? -160
                continuation.resume(returning: pow(10, Double(power) / 20))
            }
        }
    }

    func start(mirrorSelfie: Bool) {
        guard ready, !closed, started == nil, recorded == nil, starting == nil else { return }
        starting = Task {
            defer { starting = nil }
            do { try await RecordingHaptics.beforeStart() } catch { return }
            guard !closed, !Task.isCancelled else { return }
            beginRecording(mirrorSelfie: mirrorSelfie)
        }
    }

    private func beginRecording(mirrorSelfie: Bool) {
        do {
            let folder = FileManager.default.temporaryDirectory.appendingPathComponent(ChatEvent.identifier())
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
            self.folder = folder
            issue = ""
            started = Date()
            let url = folder.appendingPathComponent("Видеокружок.mov")
            queue.async { [session, output] in
                if let connection = output.connection(with: .video), connection.isVideoMirroringSupported {
                    let isFront = session.inputs.compactMap { $0 as? AVCaptureDeviceInput }
                        .contains { $0.device.position == .front && $0.device.hasMediaType(.video) }
                    connection.automaticallyAdjustsVideoMirroring = false
                    connection.isVideoMirrored = isFront && mirrorSelfie
                }
                output.startRecording(to: url, recordingDelegate: self)
            }
        } catch { issue = error.localizedDescription }
    }

    func stop() {
        starting?.cancel()
        queue.async { [output] in if output.isRecording { output.stopRecording() } }
    }

    nonisolated func fileOutput(_ output: AVCaptureFileOutput, didFinishRecordingTo outputFileURL: URL,
                                from connections: [AVCaptureConnection], error: Error?) {
        let captured = error == nil || (error as NSError?)?.userInfo[AVErrorRecordingSuccessfullyFinishedKey] as? Bool == true
        Task { @MainActor in
            started = nil
            if closed {
                try? FileManager.default.removeItem(at: outputFileURL.deletingLastPathComponent())
                return
            }
            if captured { recorded = outputFileURL }
            else {
                discardRecording()
                issue = "Не удалось сохранить видеокружок."
            }
        }
    }

    func takeRecording() -> URL? {
        let url = recorded
        if url != nil { folder = nil }
        return url
    }

    func discardRecording() {
        if let folder { try? FileManager.default.removeItem(at: folder) }
        recorded = nil
        folder = nil
    }

    func close() {
        closed = true
        stop()
        stopSession()
        if started == nil { discardRecording() }
    }

    private func stopSession() {
        queue.async { [session] in if session.isRunning { session.stopRunning() } }
    }
}
