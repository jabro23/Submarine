import AVFoundation
import SwiftUI
import SwiftData
@preconcurrency import WebRTC

@MainActor
final class SubmarineCalls: NSObject, ObservableObject {
    enum Phase { case incoming, requestingPermission, dialing, connecting, active, ended }

    struct Call: Identifiable {
        let id: String
        let peer: Invitation
        let incoming: Bool
        let video: Bool
        var phase: Phase
        var detail: String
        var connectedAt: Date?
        var startedAt = Date()
        var conference = false
    }

    enum VKAction { case invitation, login, verification }

    struct VKPage: Identifiable {
        let id = UUID()
        let url: URL
        let login: Bool
        let automatic: Bool
        var visible: Bool
    }

    @Published private(set) var vkPage: VKPage?
    @Published private(set) var vkAction: VKAction?
    private var vkRecord: VKTurnRecord?
    private var triedVKLogin = false
    private var retriedVKLanding = false
    private var checkingVKSession = false

    @Published private(set) var call: Call?
    @Published private(set) var muted = false
    @Published private(set) var speaker = false
    @Published private(set) var localVideo: RTCVideoTrack?
    @Published private(set) var remoteVideo: RTCVideoTrack?
    @Published private(set) var cameraOn = false
    @Published private(set) var remoteCanVideo = false
    @Published private(set) var rtt: Int?
    @Published private(set) var mediaRoute: CallMediaRoute?
    @Published private(set) var iceRoute: CallICEEndpoints?
    @Published private(set) var conferenceMember: String?
    @Published private(set) var conferencePending = false
    @Published private(set) var continuedWith: CallConference.Participant?
    var activePeerID: String? { continuedWith?.id ?? call?.peer.id }
    var isPointToPoint: Bool { conference?.isPointToPoint ?? (call?.conference == false) }
    @Published private(set) var canInvite = false
    private var conference: CallConference?
    private var promotedSignalID: String?
    private var promotedSignalingPeer: Invitation?

    func invite(_ peer: Invitation) {
        guard call?.phase == .active, canInvite, !conferencePending, conferenceMember == nil else { return }
        conference?.invite(peer)
    }

    private var receivedVideo: RTCVideoTrack?
    private var remoteCameraOn = false
    private var autoVideoStarted = false
    private var cameraPosition: AVCaptureDevice.Position = .front
    private var statisticsTask: Task<Void, Never>?
    private var remoteYggKey: String?
    private var localYggMedia: YggCallMediaCandidate?
    private var localYggAdvertised = false
    private var yggRelayPort: UInt16?
    private var yggRelayTask: Task<Void, Never>?

    var isFrontCamera: Bool { cameraPosition == .front }

    var canFlipCamera: Bool {
        let positions = Set(RTCCameraVideoCapturer.captureDevices().map(\.position))
        return positions.contains(.front) && positions.contains(.back)
    }


    var onVerifiedIncoming: ((Invitation, String, Bool) -> Void)?
    private weak var cloud: CloudSession?
    private lazy var factory = RTCPeerConnectionFactory(encoderFactory: RTCDefaultVideoEncoderFactory(),
                                                       decoderFactory: RTCDefaultVideoDecoderFactory())
    private var connection: RTCPeerConnection?
    private var control: RTCDataChannel?
    private var microphone: RTCAudioTrack?
    private var capturer: RTCCameraVideoCapturer?
    private var audioActive = false
    private var incomingOffer: String?
    private var incomingTurn: CallTurn?
    private var shareTurn: CallTurn?
    private var localAnnounced = false
    private var bufferedLocal: [RTCIceCandidate] = []
    private var bufferedRemote: [RTCIceCandidate] = []
    private var missedIce: [String: (at: Date, candidates: [RTCIceCandidate])] = [:]
    private var closed: [String: Date] = [:]
    private var deadline: Task<Void, Never>?
    private var negotiation: Task<Void, Never>?
    private var promotedHello: Task<Void, Never>?
    private var cameraTask: Task<Void, Never>?
    private var waitingTone: AVAudioPlayer?

    var sonarPosition: (time: TimeInterval, duration: TimeInterval)? {
        guard let waitingTone else { return nil }
        return (waitingTone.currentTime, waitingTone.duration)
    }

    private func startSonar() {
        guard waitingTone == nil, let url = Bundle.main.url(forResource: "sonar_waiting", withExtension: "mp3"),
              let player = try? AVAudioPlayer(contentsOf: url) else { return }
        player.volume = 0.18
        player.numberOfLoops = -1
        if player.play() { waitingTone = player }
    }

    private func stopSonar() {
        waitingTone?.stop()
        waitingTone = nil
    }

    func connect(to cloud: CloudSession) {
        self.cloud = cloud
        cloud.onCall = { [weak self] peer, signal in self?.receive(signal, from: peer) }
    }

    func dial(_ peer: Invitation, video: Bool) {
        guard call == nil, cloud?.account?.publicURL.isEmpty == false else { return }
        let id = ChatEvent.identifier()
        call = Call(id: id, peer: peer, incoming: false, video: video,
                    phase: .requestingPermission, detail: "Подготавливаем вызов")
        prepare(id: id)
    }

    func accept() {
        guard let call, call.phase == .incoming else { return }
        update(.requestingPermission, detail: "Подключаем микрофон")
        prepare(id: call.id)
    }

    func end() {
        let detail = call?.phase == .incoming ? "Звонок отклонён" : "Вызов завершён"
        finish(detail: detail, notify: true)
    }

    func close() {
        guard call?.phase == .ended else { return }
        call = nil
        continuedWith = nil
    }

    func toggleMute() {
        guard let microphone else { return }
        muted.toggle()
        microphone.isEnabled = !muted
    }

    func toggleSpeaker() {
        guard audioActive else { return }
        do {
            try AVAudioSession.sharedInstance().overrideOutputAudioPort(speaker ? .none : .speaker)
            refreshAudioRoute()
        } catch { call?.detail = "Не удалось изменить вывод звука" }
    }

    @objc nonisolated private func audioRouteChanged(_ notification: Notification) {
        Task { @MainActor in refreshAudioRoute() }
    }

    private func refreshAudioRoute() {
        let output = AVAudioSession.sharedInstance().currentRoute.outputs
        let live = audioActive && call?.phase != .ended
        speaker = live && output.contains { $0.portType == .builtInSpeaker }
        let receiver = live && output.contains { $0.portType == .builtInReceiver }
        if UIDevice.current.isProximityMonitoringEnabled != receiver {
            UIDevice.current.isProximityMonitoringEnabled = receiver
        }
    }

    func toggleCamera() {
        if cameraOn {
            capturer?.stopCapture()
            localVideo?.isEnabled = false
            cameraOn = false
            sendControl(.init(type: "camera", on: false))
        } else {
            guard remoteCanVideo else {
                call?.detail = "Видеоканал недоступен. Проверьте настройки видео у собеседника."
                return
            }
            startCamera(position: cameraPosition)
        }
    }

    func flipCamera() {
        guard cameraOn, canFlipCamera else { return }
        startCamera(position: cameraPosition == .front ? .back : .front)
    }

    func suspendCamera() {
        cameraTask?.cancel()
        if cameraOn { toggleCamera() }
    }

    private func startCamera(position: AVCaptureDevice.Position) {
        guard cameraTask == nil, let capturer, let localVideo, let call, call.phase == .active else { return }
        cameraTask = Task {
            defer { if self.call?.id == call.id { self.cameraTask = nil } }
            let allowed = await AVCaptureDevice.requestAccess(for: .video)
            guard !Task.isCancelled, self.call?.id == call.id, self.call?.phase == .active else { return }
            let devices = RTCCameraVideoCapturer.captureDevices()
            guard allowed, let device = devices.first(where: { $0.position == position }) ?? devices.first else {
                self.call?.detail = allowed ? "Камера недоступна" : "Разрешите камеру в настройках iOS"
                return
            }
            let formats = RTCCameraVideoCapturer.supportedFormats(for: device)
            guard let format = formats.min(by: { distance($0) < distance($1) }) else { return }
            let fps = Int(min(20, format.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 20))
            guard fps > 0 else { return }
            do {
                if cameraOn { await capturer.stopCapture() }
                try ensureCurrent(call.id)
                try await capturer.startCapture(with: device, format: format, fps: fps)
                guard !Task.isCancelled, self.call?.id == call.id, self.call?.phase == .active else {
                    await capturer.stopCapture()
                    return
                }
                cameraPosition = device.position
                localVideo.isEnabled = true
                cameraOn = true
                sendControl(.init(type: "camera", on: true))
            } catch {
                if !Task.isCancelled, self.call?.id == call.id {
                    if cameraOn { toggleCamera() }
                    self.call?.detail = "Не удалось включить камеру"
                }
            }
        }
    }

    private func startRequestedVideo() {
        guard let call, call.phase == .active, call.video, !call.incoming,
              remoteCanVideo, !autoVideoStarted, UIApplication.shared.applicationState == .active else { return }
        autoVideoStarted = true
        startCamera(position: .front)
    }

    private func sampleLatency(id: String, connection: RTCPeerConnection) {
        guard statisticsTask == nil else { return }
        statisticsTask = Task {
            while !Task.isCancelled, call?.id == id, call?.phase == .active {
                let report = await withCheckedContinuation { continuation in
                    connection.statistics { continuation.resume(returning: $0) }
                }
                guard !Task.isCancelled, call?.phase == .active,
                      self.connection === connection else { return }
                let stats = report.statistics
                let selected = stats.values.lazy.compactMap { entry -> RTCStatistics? in
                    guard entry.type == "transport", let pair = entry.values["selectedCandidatePairId"] as? String else { return nil }
                    return stats[pair]
                }.first ?? stats.values.first {
                    $0.type == "candidate-pair" && ($0.values["state"] as? String) == "succeeded"
                        && ($0.values["nominated"] as? NSNumber)?.boolValue == true
                }
                let seconds = (selected?.values["currentRoundTripTime"] as? NSNumber)?.doubleValue
                rtt = seconds.flatMap { $0.isFinite && (0...60).contains($0) ? Int(($0 * 1000).rounded()) : nil }
                let endpoints = selected.flatMap { CallICEEndpoints(pair: $0, statistics: stats) }
                iceRoute = endpoints
                let selectedYgg = yggRelayPort.map { port in
                    endpoints?.remote.port == Int(port) && endpoints?.remote.address == localYggMedia?.host
                } ?? false
                if promotedSignalID == nil, yggRelayPort != nil, selectedYgg || YggCallMedia.isActive(id) {
                    mediaRoute = .yggdrasil
                } else if let endpoints {
                    mediaRoute = endpoints.local.type == "relay" || endpoints.remote.type == "relay" ? .turn : .direct
                } else { mediaRoute = nil }
                do { try await Task.sleep(for: .seconds(2)) } catch { return }
            }
        }
    }

    private func stopLatency() {
        statisticsTask?.cancel()
        statisticsTask = nil
        rtt = nil
        mediaRoute = nil
        iceRoute = nil
    }

    private var canTryYggRelay: Bool {
        guard let call, call.phase == .connecting || call.phase == .active,
              !call.conference, conferenceMember == nil, promotedSignalID == nil,
              localYggAdvertised, localAnnounced, connection?.remoteDescription != nil,
              localYggMedia != nil, remoteYggKey != nil else { return false }
        return true
    }

    private func prepareYggRelay() {
        guard canTryYggRelay, yggRelayPort == nil, yggRelayTask == nil,
              let call, let connection, let media = localYggMedia, let peer = remoteYggKey else { return }
        yggRelayTask = Task { [weak self] in
            defer {
                if let self, self.call?.id == call.id, self.connection === connection { self.yggRelayTask = nil }
            }
            do { try await Task.sleep(for: .seconds(4)) } catch { return }
            guard let self, !Task.isCancelled, self.connection === connection,
                  self.call?.id == call.id, self.canTryYggRelay else { return }
            let port = await YggCallMedia.open(id: call.id, peer: peer, media: media)
            guard port > 0 else { return }
            var retained = false
            defer { if !retained { YggCallMedia.close(call.id) } }
            guard !Task.isCancelled, self.connection === connection, self.call?.id == call.id, self.canTryYggRelay else { return }
            do {
                try await connection.add(RTCIceCandidate(sdp: media.relaySDP(port: port), sdpMLineIndex: media.line, sdpMid: media.mid))
                guard !Task.isCancelled, self.connection === connection, self.call?.id == call.id else { return }
                self.yggRelayPort = port
                retained = true
            } catch { }
        }
    }

    private func closeYggRelay(_ id: String) {
        yggRelayTask?.cancel()
        yggRelayTask = nil
        if yggRelayPort != nil { YggCallMedia.close(id) }
        yggRelayPort = nil
        remoteYggKey = nil
        localYggMedia = nil
        localYggAdvertised = false
        YggMessages.shared.releaseCallMedia(id)
    }

    private func distance(_ format: AVCaptureDevice.Format) -> Int {
        let dimensions = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
        return abs(Int(dimensions.width) - 1280) + abs(Int(dimensions.height) - 720)
    }

    private var setupStep = "Параметры вызова"

    private func setupFailed(_ error: Error) {
        let failure = error as NSError
        let reason = "\(setupStep) · \(failure.domain) (\(failure.code))"
        NSLog("Submarine call setup: %@", reason)
        if failure.domain == NSOSStatusErrorDomain && failure.code == 561145203 {
            finish(detail: "Аудиовход недоступен. Проверьте микрофон и подключение гарнитуры, затем повторите вызов.", notify: true)
            return
        }
        finish(detail: "Не удалось установить вызов. " + reason, notify: true)
    }

    private func prepare(id: String) {
        VoicePlayback.shared.close()
        negotiation?.cancel()
        negotiation = Task {
            let allowed = await AVAudioApplication.requestRecordPermission()
            guard !Task.isCancelled, let call, call.id == id, call.phase == .requestingPermission else { return }
            guard allowed else { finish(detail: "Для звонка нужен доступ к микрофону", notify: call.incoming); return }
            do {
                var record = try VKTurnRecord.load()
                let acceptRemote = call.incoming && UserDefaults.standard.bool(forKey: "acceptRemoteVKTurn")
                let remote = acceptRemote && incomingTurn?.isValid(at: .now) == true ? incomingTurn : nil
                guard record.enabled, !record.request.isEmpty || record.configuration?.isValid(at: .now) == true else {
                    try await connectCall(call, turn: remote, shareWith: [])
                    return
                }
                setupStep = "Настройки VK TURN"
                let turn: CallTurn?
                do {
                    turn = try await record.refresh(force: false) ?? remote
                } catch {
                    try ensureCurrent(id)
                    guard let remote else {
                        if call.incoming {
                            try await connectCall(call, turn: nil, shareWith: [])
                            return
                        }
                        beginVKSetup(record)
                        return
                    }
                    turn = remote
                }
                try await connectCall(call, turn: turn, shareWith: record.shareWith)
            } catch is CancellationError {} catch {
                if self.call?.id == id {
                    setupFailed(error)
                }
            }
        }
    }

    private func beginVKSetup(_ record: VKTurnRecord) {
        var pending = record
        pending.request = ""
        pending.configuration = nil
        vkRecord = pending
        vkAction = .invitation
        if let url = VKTurnRecord.callURL(record.link), record.automatic {
            openVKPage(url, login: false, visible: false)
        } else {
            call?.detail = "Для звонка нужно подготовить подключение VK TURN"
        }
    }

    var vkInvitation: String { vkRecord?.link ?? "" }

    func openVKAuthorization() {
        guard let vkAction else { return }
        switch vkAction {
        case .login:
            offerVKLogin(manual: true)
        case .verification:
            vkPage?.visible = true
            self.vkAction = nil
        case .invitation:
            if let url = VKTurnRecord.callURL(vkInvitation) {
                openVKPage(url, login: false, visible: true)
            }
        }
    }

    func setVKInvitation(_ value: String) {
        let link = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = VKTurnRecord.callURL(link), var record = vkRecord else { return }
        record.useLink(link)
        vkRecord = record
        openVKPage(url, login: false, visible: true)
    }

    private func openVKPage(_ url: URL, login: Bool, visible: Bool) {
        vkAction = nil
        call?.detail = login ? "Проверяем вход в VK" : "Подготавливаем VK TURN"
        vkPage = VKPage(url: url, login: login, automatic: vkRecord?.automatic == true, visible: visible)
    }

    func dismissVKPage(_ id: UUID) {
        guard let page = vkPage, page.id == id else { return }
        vkPage = nil
        vkAction = page.login ? .login : .invitation
        call?.detail = page.login ? "Войдите в VK, чтобы продолжить звонок" : "Подготовьте VK TURN для звонка"
    }

    func expireVKPage(_ id: UUID) {
        guard let page = vkPage, page.id == id, !page.visible, vkAction == nil else { return }
        if page.login {
            guard !retriedVKLanding else { dismissVKPage(id); return }
            Task {
                let authenticated = await VKWebSession.authenticated()
                guard vkPage?.id == id, vkPage?.visible == false else { return }
                if authenticated {
                    retriedVKLanding = true
                    openVKPage(VKWebSession.login, login: true, visible: false)
                } else {
                    dismissVKPage(id)
                }
            }
        } else {
            offerVKLogin()
        }
    }

    private func offerVKLogin(manual: Bool = false) {
        guard !checkingVKSession, let callID = call?.id else { return }
        let pageID = vkPage?.id
        checkingVKSession = true
        Task {
            defer { checkingVKSession = false }
            let signedIn = await VKWebSession.authenticated()
            guard call?.id == callID, vkRecord != nil, vkPage?.id == pageID else { return }
            if signedIn {
                if let page = vkPage, !page.login {
                    if !page.visible { vkAction = .verification }
                    call?.detail = "Проверьте подключение на странице VK"
                } else if let url = VKTurnRecord.callURL(vkInvitation), manual {
                    openVKPage(url, login: false, visible: true)
                } else {
                    vkPage = nil
                    vkAction = .invitation
                    call?.detail = "Подготовьте подключение VK TURN"
                }
            } else if manual || !triedVKLogin {
                triedVKLogin = true
                openVKPage(VKWebSession.login, login: true, visible: manual)
            } else {
                vkPage = nil
                vkAction = .login
                call?.detail = "Войдите в VK, чтобы продолжить звонок"
            }
        }
    }

    func captureVK(_ value: [String: Any], page id: UUID) {
        guard let page = vkPage, page.id == id, var record = vkRecord else { return }
        switch value["kind"] as? String {
        case "authorized" where page.login:
            guard let url = VKTurnRecord.callURL(record.link) else { dismissVKPage(id); return }
            openVKPage(url, login: false, visible: page.visible && !record.automatic)
        case "login" where !page.login:
            offerSignIn(from: page)
        case "challenge" where !page.login:
            call?.detail = "VK запросил подтверждение"
            if !page.visible { vkAction = .verification }
        case "unavailable":
            dismissVKPage(id)
            call?.detail = "Не удалось открыть страницу VK. Попробуйте ещё раз."
        default:
            guard !page.login else { return }
            do {
                guard try record.capture(value) else { return }
                vkRecord = record
                guard let turn = record.configuration, turn.isValid(at: .now, margin: 120_000),
                      record.accepting(request: record.request) else { return }
                var current = try VKTurnRecord.load()
                current.useLink(record.link)
                current.request = record.request
                current.configuration = turn
                try current.save()
                resumeCall(turn: turn, shareWith: current.shareWith)
            } catch {
                dismissVKPage(id)
                call?.detail = "Не удалось подготовить параметры VK TURN"
            }
        }
    }

    private func offerSignIn(from page: VKPage) {
        offerVKLogin(manual: page.visible)
    }

    func continueWithoutVK() {
        guard vkRecord != nil else { return }
        resumeCall(turn: nil, shareWith: [])
    }

    private func resumeCall(turn: CallTurn?, shareWith: Set<String>) {
        guard let call, call.phase == .requestingPermission else { return }
        clearVK()
        negotiation?.cancel()
        negotiation = Task {
            do {
                try await connectCall(call, turn: turn, shareWith: shareWith)
            } catch is CancellationError {} catch {
                if self.call?.id == call.id { setupFailed(error) }
            }
        }
    }

    private func clearVK() {
        vkPage = nil
        vkAction = nil
        vkRecord = nil
        triedVKLogin = false
        retriedVKLanding = false
    }

    private func connectCall(_ call: Call, turn: CallTurn?, shareWith: Set<String>) async throws {
        try ensureCurrent(call.id)
        shareTurn = !call.incoming && shareWith.contains(call.peer.id) ? turn : nil
        setupStep = "Аудиосессия"
        try await activateCallAudio(call)
        try openConnection(call, turn: turn)
        guard let connection else { throw ImportError.invalid }
        if call.incoming {
            guard let incomingOffer else { throw ImportError.invalid }
            update(.connecting, detail: "Устанавливаем соединение")
            setupStep = "Входящее предложение WebRTC"
            try await setRemote(incomingOffer, offer: true, connection: connection)
            try ensureCurrent(call.id)
            try await announce(offer: false, call: call, connection: connection)
        } else {
            update(.dialing, detail: "Ожидаем ответа")
            startSonar()
            try await announce(offer: true, call: call, connection: connection)
        }
        try ensureCurrent(call.id)
    }

    private func activateCallAudio(_ call: Call) async throws {
        let session = AVAudioSession.sharedInstance()
        let rtc = RTCAudioSession.sharedInstance()
        let mode: AVAudioSession.Mode = call.video ? .videoChat : .voiceChat
        for attempt in 0...2 {
            try ensureCurrent(call.id)
            do {
                rtc.lockForConfiguration()
                defer { rtc.unlockForConfiguration() }
                try session.setCategory(.playAndRecord, mode: attempt == 0 ? mode : .default,
                                        options: attempt == 0 ? [.allowBluetoothHFP] : [])
                try rtc.setActive(true)
                break
            } catch {
                let failure = error as NSError
                guard attempt < 2 else { throw error }
                if failure.domain == NSOSStatusErrorDomain && failure.code == 561145203 {
                    self.call?.detail = "Ожидаем доступ к микрофону"
                    try await Task.sleep(for: .milliseconds(attempt == 0 ? 300 : 650))
                } else if attempt > 0 {
                    throw error
                }
            }
        }
        audioActive = true
        NotificationCenter.default.addObserver(self, selector: #selector(audioRouteChanged(_:)),
                                               name: AVAudioSession.routeChangeNotification, object: session)
        refreshAudioRoute()
    }

    private func openConnection(_ call: Call, turn: CallTurn?) throws {
        setupStep = "Создание соединения WebRTC"
        let config = RTCConfiguration()
        config.sdpSemantics = .unifiedPlan
        let stun = RTCIceServer(urlStrings: STUNDiagnostics.shared.ordered(remoteSDP: call.incoming ? incomingOffer : nil))
        if let turn {
            config.iceServers = turn.servers.map {
                RTCIceServer(urlStrings: $0.connectionURLs, username: $0.username, credential: $0.credential)
            }
            if CallICEPolicy.usesRelayOnly(incoming: call.incoming, hasTurn: true) {
                config.iceTransportPolicy = .relay
            } else {
                config.iceServers.append(stun)
            }
        } else {
            config.iceServers = [stun]
        }
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let connection = factory.peerConnection(with: config, constraints: constraints, delegate: self) else {
            throw ImportError.invalid
        }
        self.connection = connection
        let audioTrack = factory.audioTrack(with: factory.audioSource(with: constraints), trackId: "microphone")
        microphone = audioTrack
        connection.add(audioTrack, streamIds: ["submarine"])
        if !call.conference && (!call.incoming || incomingOffer?.contains("m=video ") == true) {
            let source = factory.videoSource()
            let track = factory.videoTrack(with: source, trackId: "camera")
            localVideo = track
            track.isEnabled = false
            capturer = RTCCameraVideoCapturer(delegate: source)
            connection.add(track, streamIds: ["submarine"])
        }
        let channelConfig = RTCDataChannelConfiguration()
        channelConfig.isNegotiated = true
        channelConfig.channelId = 4
        control = connection.dataChannel(forLabel: "submarine-control", configuration: channelConfig)
        control?.delegate = self
        bindConference(peer: .init(id: call.peer.id, name: call.peer.name), incoming: call.incoming,
                       guest: call.conference, config: config, microphone: audioTrack)
    }

    private func bindConference(peer: CallConference.Participant, incoming: Bool, guest: Bool,
                                config: RTCConfiguration, microphone: RTCAudioTrack) {
        guard let own = cloud?.identityID else { return }
        conference = CallConference(peer: peer, own: own, incoming: incoming, isGuest: guest,
                                    factory: factory, config: config, microphone: microphone,
                                    primary: { [weak self] in self?.sendConference($0) == true },
                                    signal: { [weak cloud] peer, signal in
            guard let cloud else { throw ImportError.transport }
            try await cloud.sendCall(signal, to: peer)
        }, update: { [weak self] member, pending, notice in
            guard let self else { return }
            conferenceMember = member
            conferencePending = pending
            canInvite = control?.readyState == .open && conference?.allowsInvite == true
            if member != nil || pending {
                suspendCamera()
                remoteVideo = nil
            }
            if let notice, self.call?.phase == .active { self.call?.detail = notice }
        })
    }

    private func announce(offer: Bool, call: Call, connection: RTCPeerConnection) async throws {
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        setupStep = offer ? "Предложение WebRTC" : "Ответ WebRTC"
        let description: RTCSessionDescription
        if offer { description = try await connection.offer(for: constraints) }
        else { description = try await connection.answer(for: constraints) }
        try ensureCurrent(call.id)
        setupStep = "Локальные параметры WebRTC"
        try await connection.setLocalDescription(description)
        if connection.iceGatheringState != .complete { try await Task.sleep(for: .milliseconds(1200)) }
        try ensureCurrent(call.id)
        var sdp = connection.localDescription?.sdp ?? description.sdp
        if offer { sdp = CallICEPolicy.advertiseStun(in: sdp) }
        if !call.conference, let key = YggMessages.shared.reserveCallMedia(call.id) {
            sdp = YggCallMedia.advertise(key, in: sdp)
            localYggAdvertised = YggCallMedia.readHint(sdp) == key
        }
        if offer, call.video, let media = sdp.range(of: "m=") {
            sdp.insert(contentsOf: "a=x-submarine-video-call:1\r\n", at: media.lowerBound)
        }
        setupStep = "Передача сигнала вызова"
        let shared = offer && shareTurn?.isValid(at: .now) == true ? shareTurn : nil
        try await send(.init(callID: call.id, kind: offer ? .offer : .answer, body: sdp,
                             turn: shared), peer: call.peer)
        try ensureCurrent(call.id)
        localAnnounced = true
        prepareYggRelay()
        let candidates = bufferedLocal.filter { !sdp.contains($0.sdp.trimmingCharacters(in: .whitespacesAndNewlines)) }
        bufferedLocal.removeAll()
        candidates.forEach { sendIce($0, call: call) }
        if self.call?.phase != .active { armTimeout(id: call.id, seconds: offer ? 120 : 45) }
    }

    private func setRemote(_ body: String, offer: Bool, connection: RTCPeerConnection) async throws {
        try await connection.setRemoteDescription(RTCSessionDescription(type: offer ? .offer : .answer, sdp: body))
        guard self.connection === connection else { throw CancellationError() }
        remoteYggKey = YggCallMedia.readHint(body)
        let candidates = bufferedRemote
        bufferedRemote.removeAll()
        for candidate in candidates {
            try Task.checkCancellation()
            try? await connection.add(candidate)
        }
        prepareYggRelay()
    }

    private func receive(_ signal: CallSignal, from peer: Invitation) {
        let now = Date()
        closed = closed.filter { $0.value > now }
        missedIce = missedIce.filter { now.timeIntervalSince($0.value.at) < 180 }
        let key = peer.id + ":" + signal.callId
        guard closed[key] == nil else { return }
        if conference?.receive(signal, from: peer) == true { return }
        let signalID = promotedSignalID ?? call?.id
        let signalPeerID = promotedSignalID == nil ? call?.peer.id : promotedSignalingPeer?.id
        let forCurrent = signalID == signal.callId && signalPeerID == peer.id && call?.phase != .ended

        switch signal.kind {
        case .offer:
            guard !forCurrent, now.timeIntervalSince1970 * 1000 - Double(signal.createdAt) < 120_000 else { return }
            if call.map({ $0.phase != .ended }) == true {
                post(.init(callID: signal.callId, kind: .busy), peer: peer)
                closed[key] = now.addingTimeInterval(180)
                return
            }
            incomingOffer = signal.body
            incomingTurn = signal.turn
            bufferedRemote = missedIce.removeValue(forKey: key)?.candidates ?? []
            let joining = signal.conference == true
            let video = !joining && signal.body.components(separatedBy: .newlines).contains("a=x-submarine-video-call:1")
            let detail = joining ? "Приглашение в групповой звонок" : video ? "Входящий видеозвонок" : "Входящий звонок"
            continuedWith = nil
            call = Call(id: signal.callId, peer: peer, incoming: true, video: video, phase: .incoming, detail: detail,
                        startedAt: Date(timeIntervalSince1970: Double(signal.createdAt) / 1000), conference: joining)
            onVerifiedIncoming?(peer, signal.callId, video)
            armTimeout(id: signal.callId, seconds: max(1, 120 - now.timeIntervalSince1970 + Double(signal.createdAt) / 1000))
        case .answer:
            guard forCurrent, let call, !call.incoming, call.phase == .dialing, let connection else { return }
            update(.connecting, detail: "Устанавливаем соединение")
            stopSonar()
            armTimeout(id: call.id, seconds: 45)
            Task {
                do { try await setRemote(signal.body, offer: false, connection: connection) }
                catch {
                    if self.connection === connection, self.call?.id == signal.callId {
                        finish(detail: "Не удалось принять ответ", notify: true)
                    }
                }
            }
        case .ice:
            let candidate = RTCIceCandidate(sdp: signal.body, sdpMLineIndex: Int32(signal.line),
                                            sdpMid: signal.mid.isEmpty ? nil : signal.mid)
            if forCurrent {
                if let connection, connection.remoteDescription != nil {
                    Task { try? await connection.add(candidate) }
                } else if bufferedRemote.count < 128 { bufferedRemote.append(candidate) }
            } else if (missedIce.count < 32 || missedIce[key] != nil),
                      !(continuedWith != nil && call?.peer.id == peer.id && call?.id == signal.callId) {
                let cached = missedIce[key] ?? (now, [])
                if cached.candidates.count < 128 { missedIce[key] = (cached.at, cached.candidates + [candidate]) }
            }
        case .end, .busy:
            if forCurrent {
                if signal.kind == .end { primaryEnded(detail: "Собеседник завершил вызов", notify: false) }
                else { finish(detail: "Собеседник занят", notify: false) }
            } else {
                closed[key] = now.addingTimeInterval(180)
            }
        }
    }

    private func sendIce(_ candidate: RTCIceCandidate, call: Call) {
        guard let peer = promotedSignalID == nil ? call.peer : promotedSignalingPeer else { return }
        post(.init(callID: promotedSignalID ?? call.id, kind: .ice, body: candidate.sdp, mid: candidate.sdpMid ?? "",
                   line: Int(candidate.sdpMLineIndex)), peer: peer)
    }

    private func send(_ signal: CallSignal, peer: Invitation) async throws {
        guard let cloud else { throw ImportError.transport }
        try await cloud.sendCall(signal, to: peer)
    }

    private func post(_ signal: CallSignal, peer: Invitation) {
        Task { try? await send(signal, peer: peer) }
    }

    private func armTimeout(id: String, seconds: Double) {
        deadline?.cancel()
        deadline = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(seconds)) }
            catch { return }
            if self?.call?.id == id { self?.primaryEnded(detail: "Время ожидания истекло", notify: true) }
        }
    }

    private func ensureCurrent(_ id: String) throws {
        try Task.checkCancellation()
        guard call?.id == id, call?.phase != .ended else { throw CancellationError() }
    }

    private func update(_ phase: Phase, detail: String) {
        call?.phase = phase
        call?.detail = detail
    }

    private func primaryEnded(detail: String, notify: Bool) {
        guard let call, call.connectedAt != nil, let microphone,
              let remaining = conference?.takeSurvivingLeg() else {
            finish(detail: detail, notify: notify)
            return
        }

        retirePrimarySignal(for: call, notify: notify)
        deadline?.cancel()
        deadline = nil
        negotiation?.cancel()
        negotiation = nil
        stopLatency()
        closeYggRelay(call.id)
        suspendCamera()
        cameraTask = nil
        capturer = nil
        localVideo = nil
        remoteVideo = nil
        receivedVideo = nil
        remoteCameraOn = false
        remoteCanVideo = false

        let closing = connection
        let oldControl = control
        closing?.delegate = nil
        oldControl?.delegate = nil
        connection = remaining.connection
        control = remaining.channel
        remaining.connection.delegate = self
        remaining.channel.delegate = self
        oldControl?.close()
        closing?.close()

        promotedSignalID = remaining.signalingID
        promotedSignalingPeer = remaining.signalingPeer
        continuedWith = remaining.participant
        conferenceMember = nil
        conferencePending = false
        bufferedLocal.removeAll()
        bufferedRemote.removeAll()
        localAnnounced = true
        bindConference(peer: remaining.participant, incoming: remaining.incoming, guest: false,
                       config: remaining.configuration, microphone: microphone)
        canInvite = false
        update(.active, detail: "Продолжаем разговор вдвоём")
        promotedHello?.cancel()
        let activeConnection = remaining.connection
        promotedHello = Task { [weak self] in
            for attempt in 0..<4 {
                guard let self, !Task.isCancelled, self.connection === activeConnection,
                      self.call?.phase == .active, attempt == 0 || !self.canInvite else { return }
                self.hello(reply: true)
                do { try await Task.sleep(for: .milliseconds(1500)) } catch { return }
            }
        }
        sampleLatency(id: call.id, connection: remaining.connection)
    }

    private func retirePrimarySignal(for call: Call, notify: Bool) {
        guard let peer = promotedSignalID == nil ? call.peer : promotedSignalingPeer else { return }
        let id = promotedSignalID ?? call.id
        closed[peer.id + ":" + id] = Date().addingTimeInterval(180)
        if notify { post(.init(callID: id, kind: .end), peer: peer) }
    }

    private func finish(detail: String, notify: Bool) {
        guard let call, call.phase != .ended else { return }
        let elapsed = call.connectedAt.map { max(0, Int(Date().timeIntervalSince($0))) }
        let outcome = call.phase == .incoming && detail != "Звонок отклонён" ? "Пропущенный звонок" : detail
        let log = CallHistoryEntry(incoming: call.incoming, video: call.video || cameraOn || remoteCameraOn,
                                   connectedSeconds: elapsed, outcome: outcome)
        cloud?.recordCall(log, id: call.id, peer: call.peer.id, at: call.startedAt)
        if notify { _ = sendConference(.init(t: "peerLeft", id: cloud?.identityID)) }
        retirePrimarySignal(for: call, notify: notify)
        promotedSignalID = nil
        promotedSignalingPeer = nil
        update(.ended, detail: detail)
        clearVK()
        stopSonar()
        deadline?.cancel()
        negotiation?.cancel()
        cameraTask?.cancel()
        cameraTask = nil
        promotedHello?.cancel()
        promotedHello = nil
        stopLatency()
        closeYggRelay(call.id)
        microphone?.isEnabled = false
        capturer?.stopCapture()
        conference?.close()
        conference = nil
        canInvite = false
        conferenceMember = nil
        conferencePending = false
        control?.close()
        connection?.close()
        deadline = nil
        negotiation = nil
        microphone = nil
        capturer = nil
        control = nil
        connection = nil
        localVideo = nil
        remoteVideo = nil
        receivedVideo = nil
        remoteCameraOn = false
        remoteCanVideo = false
        autoVideoStarted = false
        cameraPosition = .front
        muted = false
        speaker = false
        cameraOn = false
        incomingOffer = nil
        incomingTurn = nil
        shareTurn = nil
        localAnnounced = false
        bufferedLocal.removeAll()
        bufferedRemote.removeAll()
        NotificationCenter.default.removeObserver(self, name: AVAudioSession.routeChangeNotification,
                                                  object: AVAudioSession.sharedInstance())
        if audioActive {
            let rtc = RTCAudioSession.sharedInstance()
            rtc.lockForConfiguration()
            defer { rtc.unlockForConfiguration() }
            try? rtc.setActive(false)
            audioActive = false
        }
        refreshAudioRoute()
    }

    private struct ControlMessage: Codable {
        var type: String
        var video: Bool? = nil
        var requestReply: Bool? = nil
        var on: Bool? = nil

        enum CodingKeys: String, CodingKey { case type = "t", video, requestReply, on }
    }

    private func sendControl(_ message: ControlMessage) {
        guard let control, control.readyState == .open,
              let data = try? JSONEncoder().encode(message) else { return }
        control.sendData(RTCDataBuffer(data: data, isBinary: false))
    }

    private func sendConference(_ message: ConferenceMessage) -> Bool {
        guard let control, control.readyState == .open,
              let data = try? JSONEncoder().encode(message) else { return false }
        return control.sendData(RTCDataBuffer(data: data, isBinary: false))
    }

    private func hello(reply: Bool) {
        sendControl(.init(type: "hello", video: localVideo != nil, requestReply: reply))
    }
}

extension SubmarineCalls: RTCPeerConnectionDelegate, RTCDataChannelDelegate {
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    nonisolated func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        Task { @MainActor in
            guard connection === peerConnection, let call, call.phase != .ended else { return }
            switch newState {
            case .connected, .completed:
                deadline?.cancel()
                stopSonar()
                if call.connectedAt == nil { self.call?.connectedAt = Date() }
                update(.active, detail: "Защищённое соединение")
                sampleLatency(id: call.id, connection: peerConnection)
                prepareYggRelay()
                startRequestedVideo()
            case .disconnected:
                stopLatency()
                update(.connecting, detail: "Восстанавливаем соединение")
                prepareYggRelay()
                armTimeout(id: call.id, seconds: 45)
            case .failed:
                if canTryYggRelay {
                    stopLatency()
                    update(.connecting, detail: "Пробуем соединение через Yggdrasil")
                    prepareYggRelay()
                    armTimeout(id: call.id, seconds: 45)
                } else { primaryEnded(detail: "Соединение прервано", notify: true) }
            case .closed:
                primaryEnded(detail: "Соединение прервано", notify: true)
            default: break
            }
        }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        Task { @MainActor in
            guard connection === peerConnection, let call, call.phase != .ended else { return }
            if localYggMedia == nil, promotedSignalID == nil, !call.conference {
                localYggMedia = YggCallMediaCandidate.parse(candidate.sdp, mid: candidate.sdpMid, line: candidate.sdpMLineIndex,
                                                             localAddresses: YggCallMediaCandidate.localIPv4Addresses())
                prepareYggRelay()
            }
            if localAnnounced { sendIce(candidate, call: call) }
            else if bufferedLocal.count < 128 { bufferedLocal.append(candidate) }
        }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didAdd rtpReceiver: RTCRtpReceiver,
                                    streams: [RTCMediaStream]) {
        Task { @MainActor in
            guard connection === peerConnection else { return }
            if let track = rtpReceiver.track as? RTCVideoTrack {
                receivedVideo = track
                remoteVideo = remoteCameraOn ? track : nil
            }
        }
    }

    nonisolated func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        Task { @MainActor in
            guard control === dataChannel, dataChannel.readyState == .open else { return }
            hello(reply: true)
            if cameraOn { sendControl(.init(type: "camera", on: true)) }
        }
    }

    nonisolated func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        guard !buffer.isBinary, buffer.data.count <= 100_000,
              let message = try? JSONDecoder().decode(ControlMessage.self, from: buffer.data) else { return }
        Task { @MainActor in
            guard control === dataChannel else { return }
            switch message.type {
            case "hello":
                canInvite = conference?.allowsInvite == true
                remoteCanVideo = message.video == true && localVideo != nil
                if message.requestReply == true {
                    hello(reply: false)
                    if cameraOn { sendControl(.init(type: "camera", on: true)) }
                }
                startRequestedVideo()
            case "depart", "peerLeft", "peer-left":
                if let command = try? JSONDecoder().decode(ConferenceMessage.self, from: buffer.data) {
                    if command.isDeparture(from: activePeerID) {
                        primaryEnded(detail: "Собеседник завершил вызов", notify: false)
                    } else {
                        conference?.receive(command)
                    }
                }
            case "camera":
                remoteCameraOn = message.on == true
                remoteVideo = remoteCameraOn && conferenceMember == nil && !conferencePending ? receivedVideo : nil
            default:
                if let command = try? JSONDecoder().decode(ConferenceMessage.self, from: buffer.data) {
                    conference?.receive(command)
                }
            }
        }
    }
}

enum IncomingCallPresentation: String, CaseIterable {
    case floating, fullScreen

    var title: String {
        switch self {
        case .floating: "Плавающее окно"
        case .fullScreen: "Полноэкранный вызов"
        }
    }
}

struct IncomingCallBanner: View {
    let name: String
    let video: Bool
    let accept: () -> Void
    let decline: () -> Void
    private let colors = OceanColors()

    var body: some View {
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                Image(systemName: video ? "video.fill" : "phone.arrow.down.left")
                    .foregroundStyle(colors.accent)
                    .frame(width: 38, height: 38)
                    .background(colors.accent.opacity(0.13), in: Circle())
                VStack(alignment: .leading, spacing: 3) {
                    Text(name).font(colors.font(.headline, weight: .semibold)).lineLimit(1)
                    Text(video ? "Входящий видеозвонок" : "Входящий звонок")
                        .font(colors.font(.caption)).foregroundStyle(colors.secondary)
                }
                Spacer(minLength: 0)
            }
            HStack(spacing: 8) {
                action("Отклонить", icon: "phone.down.fill", color: Color(red: 0.79, green: 0.25, blue: 0.31),
                       text: .white, perform: decline)
                action("Принять", icon: "phone.fill", color: colors.accent, text: colors.background, perform: accept)
            }
        }
        .padding(12)
        .oceanGlass(in: RoundedRectangle(cornerRadius: 22), tint: colors.raised, role: .panel)
        .frame(maxWidth: 380)
        .padding(.horizontal, 12).padding(.top, 8)
    }

    private func action(_ title: String, icon: String, color: Color, text: Color,
                        perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            Label(title, systemImage: icon)
                .font(colors.font(.subheadline, weight: .semibold))
                .frame(maxWidth: .infinity, minHeight: 44)
                .foregroundStyle(text)
                .background(color, in: Capsule())
        }
        .buttonStyle(.plain)
    }
}

enum CallMediaRoute {
    case direct, turn, yggdrasil

    var title: String {
        switch self {
        case .direct: "Напрямую через WebRTC"
        case .turn: "VK TURN"
        case .yggdrasil: "Через Yggdrasil"
        }
    }

    @ViewBuilder var icon: some View {
        switch self {
        case .direct: Image(systemName: "globe").font(.system(size: 20, weight: .medium)).frame(width: 22, height: 22)
        case .turn: Image("VKCallRoute").resizable().scaledToFit().frame(width: 22, height: 22)
        case .yggdrasil: YggdrasilRouteIcon(size: 22)
        }
    }
}

struct CallICEEndpoints {
    struct Endpoint {
        let type: String
        let address: String?
        let port: Int?
        let transport: String?

        var description: String {
            [type, transport, address.map { address in port.map { "\(address):\($0)" } ?? address }].compactMap { $0 }.joined(separator: " · ")
        }
    }

    let local: Endpoint
    let remote: Endpoint

    init?(pair: RTCStatistics, statistics: [String: RTCStatistics]) {
        func endpoint(_ key: String) -> Endpoint? {
            guard let id = pair.values[key] as? String, let values = statistics[id]?.values,
                  let type = values["candidateType"] as? String else { return nil }
            return Endpoint(type: type, address: (values["address"] ?? values["ip"]) as? String,
                            port: (values["port"] as? NSNumber)?.intValue, transport: values["protocol"] as? String)
        }
        guard let local = endpoint("localCandidateId"), let remote = endpoint("remoteCandidateId") else { return nil }
        self.local = local
        self.remote = remote
    }
}

struct SubmarineCallScreen: View {
    @ObservedObject var calls: SubmarineCalls
    @Environment(\.verticalSizeClass) private var verticalSize
    @Environment(\.scenePhase) private var scenePhase
    @Query(sort: \Contact.name) private var contacts: [Contact]
    @AppStorage("showCallRoute") private var showCallRoute = false
    @State private var showParticipants = false
    @State private var showVideoControls = true
    @State private var videoControlsHeight: CGFloat = 0
    @State private var videoSurfaceWidth: CGFloat = 390
    @State private var editInvitation = false
    @State private var invitation = ""
    private var colors = OceanColors()

    init(calls: SubmarineCalls) { self.calls = calls }

    var body: some View {
        if let call = calls.call {
            let videoMode = call.phase == .active && (calls.remoteVideo != nil || calls.cameraOn)
            Group {
                if videoMode {
                    videoCall(call)
                } else {
                    ViewThatFits(in: .vertical) {
                        VStack(spacing: 17) {
                            heading(call)
                            Spacer(minLength: 0)
                            identity(call)
                            connectionDetails(call)
                            Spacer(minLength: 0)
                            actions(call)
                        }
                        VStack(spacing: 10) {
                            heading(call)
                            HStack(spacing: 24) {
                                identity(call)
                                VStack(spacing: 13) {
                                    connectionDetails(call)
                                    actions(call)
                                }
                            }
                        }
                    }
                    .padding(verticalSize == .compact ? 12 : 27)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(OceanBackground())
                }
            }
            .overlay {
                if let page = calls.vkPage {
                    CallVKBrowser(page: page, calls: calls)
                        .id(page.id)
                        .opacity(page.visible ? 1 : 0)
                        .allowsHitTesting(page.visible)
                        .accessibilityHidden(!page.visible)
                }
            }
            .alert("Ссылка на звонок VK", isPresented: $editInvitation) {
                TextField("https://vk.ru/call/join/…", text: $invitation)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                Button("Отмена", role: .cancel) {}
                Button("Открыть") { calls.setVKInvitation(invitation) }
                    .disabled(VKTurnRecord.callURL(invitation.trimmingCharacters(in: .whitespacesAndNewlines)) == nil)
            }
            .sheet(isPresented: $showParticipants) { participants(excluding: calls.activePeerID ?? call.peer.id) }
            .onChange(of: scenePhase) { if scenePhase == .background { calls.suspendCamera() } }
            .interactiveDismissDisabled(call.phase != .ended)
        }
    }

    private func heading(_ call: SubmarineCalls.Call) -> some View {
        let title: String = switch call.phase {
        case .incoming: call.conference ? "Групповой звонок" : call.video ? "Входящий видеовызов" : "Входящий звонок"
        case .dialing: call.video ? "Исходящий видеовызов" : "Исходящий звонок"
        case .active: "На связи"
        case .ended: "Звонок завершён"
        case .requestingPermission, .connecting: "Подключение"
        }
        return Text(title).font(colors.font(.title2, weight: .semibold))
            .multilineTextAlignment(.center)
            .contentTransition(.opacity)
            .animation(.easeInOut(duration: 0.24), value: title)
    }

    private func identity(_ call: SubmarineCalls.Call) -> some View {
        let name = participantName(call)
        return VStack(spacing: 6) {
            ZStack {
                CallSonar(calls: calls, call: call).frame(width: 140, height: 140)
                participantAvatar(call, size: 100)
            }
            Text(name).font(colors.font(.largeTitle, weight: .semibold))
                .lineLimit(2).minimumScaleFactor(0.65)
                .multilineTextAlignment(.center)
        }
    }

    private func connectionDetails(_ call: SubmarineCalls.Call) -> some View {
        VStack(spacing: 12) {
            Text(call.detail).font(colors.font(.body)).foregroundStyle(colors.secondary)
                .multilineTextAlignment(.center)
            if let since = call.connectedAt, call.phase == .active {
                Text(since, style: .timer)
                    .font(.system(size: 30, weight: .medium, design: .monospaced))
                    .accessibilityLabel("Длительность разговора")
                latency
                if showCallRoute { callRouteDetails }
            }
            if let participant = calls.conferenceMember {
                Label(participant, systemImage: "person.2.fill").font(colors.font(.subheadline))
            } else if calls.conferencePending {
                ProgressView("Ждём участника").font(colors.font(.footnote))
            }
            if call.phase == .active || call.phase == .connecting { callControls(call) }
        }
    }

    private func callControls(_ call: SubmarineCalls.Call, inVideo: Bool = false) -> some View {
        let hasInvite = call.phase == .active && calls.isPointToPoint
        let hasVideo = call.phase == .active && calls.isPointToPoint
            && ((!call.conference && calls.continuedWith == nil) || calls.remoteCanVideo)
        let hasFlip = hasVideo && calls.cameraOn && calls.canFlipCamera
        let hasSpeaker = !inVideo || !calls.cameraOn
        let count = 1 + (hasInvite ? 1 : 0) + (hasVideo ? 1 : 0) + (hasFlip ? 1 : 0)
            + (hasSpeaker ? 1 : 0) + (inVideo ? 1 : 0)
        let diameter = inVideo ? min(56, max(40, (videoSurfaceWidth - 16 - CGFloat(count - 1) * 8) / CGFloat(count))) : 54
        return HStack(spacing: 8) {
            if hasInvite {
                circleControl("Пригласить участника", symbol: "person.badge.plus", selected: false,
                              enabled: calls.canInvite && !calls.conferencePending, diameter: diameter) {
                    showParticipants = true
                }
            }
            if inVideo {
                microphoneControl(diameter: diameter)
                if hasSpeaker { speakerControl(diameter: diameter) }
            }
            if hasVideo {
                circleControl(calls.cameraOn ? "Выключить камеру" : "Включить камеру",
                              symbol: calls.cameraOn ? "video.slash" : "video", selected: calls.cameraOn,
                              diameter: diameter) { calls.toggleCamera() }
                if hasFlip {
                    circleControl("Сменить камеру", symbol: "camera.rotate", selected: false, diameter: diameter) {
                        calls.flipCamera()
                    }
                }
            }
            if !inVideo {
                microphoneControl(diameter: diameter)
                if hasSpeaker { speakerControl(diameter: diameter) }
            }
            if inVideo {
                Button(action: calls.end) {
                    Image(systemName: "phone.down.fill").font(.system(size: 21, weight: .semibold))
                        .frame(width: diameter, height: diameter).foregroundStyle(.white)
                        .background(Color(red: 0.79, green: 0.25, blue: 0.31), in: Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Завершить")
            }
        }
        .animation(.easeInOut(duration: 0.22), value: count)
    }

    private func microphoneControl(diameter: CGFloat) -> some View {
        circleControl(calls.muted ? "Включить микрофон" : "Выключить микрофон",
                      symbol: calls.muted ? "mic.slash" : "mic", selected: calls.muted,
                      diameter: diameter) { calls.toggleMute() }
    }

    private func speakerControl(diameter: CGFloat) -> some View {
        circleControl(calls.speaker ? "Выключить громкую связь" : "Громкая связь",
                      symbol: calls.speaker ? "speaker.wave.3.fill" : "ear", selected: calls.speaker,
                      diameter: diameter) { calls.toggleSpeaker() }
    }

    private var latency: some View {
        let value = calls.rtt
        let tint: Color = if let value {
            value < 200 ? Color(red: 0.34, green: 0.79, blue: 0.55)
                : value < 700 ? Color(red: 1, green: 0.75, blue: 0.34)
                : Color(red: 0.94, green: 0.42, blue: 0.45)
        } else { .gray }
        return HStack(spacing: 8) {
            if let route = calls.mediaRoute {
                route.icon.accessibilityLabel(route.title)
            }
            Text("Задержка")
            Text(value.map { "\($0) мс" } ?? "—").monospacedDigit()
            Circle().fill(tint).frame(width: 9, height: 9).accessibilityHidden(true)
        }
        .font(colors.font(.subheadline)).accessibilityElement(children: .combine)
    }

    @ViewBuilder private var callRouteDetails: some View {
        if let route = calls.iceRoute {
            VStack(alignment: .leading, spacing: 4) {
                if let media = calls.mediaRoute { Text(media.title).fontWeight(.semibold) }
                Text("Локальный: \(route.local.description)")
                Text("Удалённый: \(route.remote.description)")
            }
            .font(colors.font(.caption))
            .foregroundStyle(colors.secondary)
            .frame(maxWidth: .infinity, alignment: .center)
        }
    }

    private func videoCall(_ call: SubmarineCalls.Call) -> some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let remote = calls.remoteVideo {
                CallVideoSurface(track: remote)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .clipped()
                    .ignoresSafeArea()
            } else {
                VStack(spacing: 8) {
                    participantAvatar(call, size: 96)
                    videoParticipantName(call)
                }
                .padding(.bottom, showVideoControls && verticalSize == .compact ? max(128, videoControlsHeight + 36) : 0)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .allowsHitTesting(false)
                .transition(.opacity)
            }
            Color.clear.contentShape(Rectangle()).ignoresSafeArea()
                .onTapGesture { withAnimation(.easeInOut(duration: 0.2)) { showVideoControls.toggle() } }
                .accessibilityLabel(showVideoControls ? "Скрыть кнопки звонка" : "Показать кнопки звонка")
                .accessibilityAddTraits(.isButton)
                .accessibilityAction { withAnimation(.easeInOut(duration: 0.2)) { showVideoControls.toggle() } }

            CallVideoFloatingOverlays(track: calls.cameraOn ? calls.localVideo : nil,
                                      mirror: calls.isFrontCamera, showPing: showVideoControls,
                                      bottomClearance: showVideoControls ? videoControlsHeight : 0) {
                VStack(alignment: .trailing, spacing: 6) {
                    latency
                        .foregroundStyle(.white)
                        .padding(.horizontal, 12)
                        .frame(minHeight: 44)
                        .background(.black.opacity(0.64), in: Capsule())
                        .overlay { Capsule().strokeBorder(.white.opacity(0.19)) }
                    if showCallRoute {
                        callRouteDetails
                            .padding(8)
                            .background(.black.opacity(0.64), in: RoundedRectangle(cornerRadius: 12))
                    }
                }
                .fixedSize(horizontal: true, vertical: false)
            }
            .id(call.id)
            if showVideoControls {
                VStack(spacing: 10) {
                    if calls.remoteVideo != nil, !calls.cameraOn, calls.remoteCanVideo {
                        Button("Включить камеру", systemImage: "video") { calls.toggleCamera() }
                            .font(colors.font(.subheadline, weight: .medium))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 15).padding(.vertical, 9)
                            .background(.black.opacity(0.55), in: Capsule())
                    }
                    if calls.remoteVideo != nil {
                        videoParticipantName(call)
                            .transition(.opacity)
                    }
                    callControls(call, inVideo: true)
                        .padding(8)
                        .background(.black.opacity(0.44), in: Capsule())
                }
                .padding(.bottom, 20)
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { videoControlsHeight = $0 }
                .frame(maxHeight: .infinity, alignment: .bottom)
                .transition(.opacity.combined(with: .offset(y: 12)))
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { videoSurfaceWidth = $0 }
        .animation(.easeInOut(duration: 0.25), value: calls.remoteVideo != nil)
    }

    private func videoParticipantName(_ call: SubmarineCalls.Call) -> some View {
        Text(participantName(call))
            .font(colors.font(.subheadline, weight: .semibold))
            .foregroundStyle(colors.foreground)
            .lineLimit(1)
            .padding(.horizontal, 14).padding(.vertical, 7)
            .background(.regularMaterial, in: Capsule())
            .background(colors.surface.opacity(0.65), in: Capsule())
            .frame(maxWidth: 320)
            .allowsHitTesting(false)
    }

    private func participantName(_ call: SubmarineCalls.Call) -> String {
        contacts.first { $0.fingerprint == calls.activePeerID }?.displayName
            ?? calls.continuedWith?.name ?? call.peer.name
    }

    private func participantAvatar(_ call: SubmarineCalls.Call, size: CGFloat) -> some View {
        let contact = contacts.first { $0.fingerprint == calls.activePeerID }
        let route: MessageTransportIndicator? = switch (call.phase, calls.mediaRoute) {
        case (.active, .direct?): .direct
        case (.active, .yggdrasil?): .yggdrasil
        default: nil
        }
        return Group {
            if let contact {
                ContactAvatar(contact: contact, size: size)
            } else {
                Circle().fill(colors.avatarSurface).frame(width: size, height: size)
                    .overlay {
                        Text(participantName(call).prefix(1).uppercased())
                            .font(.system(size: 38, weight: .semibold)).foregroundStyle(colors.accent)
                    }
            }
        }
        .overlay(alignment: .bottomTrailing) {
            ContactPresenceMark(lastSeen: contact?.lastPresence, lastActivity: contact?.lastActivity,
                                route: route, connectedCall: call.phase == .active)
                .scaleEffect(1.35, anchor: .bottomTrailing)
                .padding(3)
        }
    }

    private func actions(_ call: SubmarineCalls.Call) -> some View {
        VStack(spacing: 9) {
            if let action = calls.vkAction {
                switch action {
                case .invitation:
                    if !calls.vkInvitation.isEmpty {
                        wideButton("Открыть приглашение VK", symbol: "link", tint: colors.accent,
                                   action: calls.openVKAuthorization)
                    }
                    wideButton(calls.vkInvitation.isEmpty ? "Добавить ссылку VK" : "Изменить ссылку VK",
                               symbol: "pencil", tint: colors.raised, foreground: colors.foreground) {
                        invitation = calls.vkInvitation
                        editInvitation = true
                    }
                case .login:
                    wideButton("Войти в VK", symbol: "person.crop.circle.badge.checkmark", tint: colors.accent,
                               action: calls.openVKAuthorization)
                case .verification:
                    wideButton("Открыть проверку VK", symbol: "checkmark.shield", tint: colors.accent,
                               action: calls.openVKAuthorization)
                }
                wideButton("Позвонить напрямую", symbol: "bolt.horizontal", tint: colors.raised,
                           foreground: colors.foreground, action: calls.continueWithoutVK)
            }
            if call.phase == .incoming {
                wideButton("Ответить", symbol: "phone.fill", tint: colors.accent, action: calls.accept)
            }
            if call.phase == .ended {
                wideButton("Закрыть", symbol: "xmark", tint: colors.accent, action: calls.close)
            } else {
                wideButton(call.phase == .incoming ? "Отклонить" : "Завершить",
                           symbol: "phone.down.fill", tint: Color(red: 0.85, green: 0.31, blue: 0.38),
                           action: calls.end)
            }
        }
        .frame(maxWidth: 320)
    }

    private func circleControl(_ title: String, symbol: String, selected: Bool, enabled: Bool = true,
                               diameter: CGFloat = 54, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(size: diameter >= 54 ? 21 : 19, weight: .medium))
                .contentTransition(.symbolEffect(.replace))
                .animation(.easeInOut(duration: 0.2), value: symbol)
                .frame(width: diameter, height: diameter)
                .foregroundStyle(selected ? colors.background : colors.accent)
                .background(selected ? colors.accent : colors.raised, in: Circle())
        }
        .buttonStyle(.plain)
        .disabled(!enabled).opacity(enabled ? 1 : 0.45)
        .accessibilityLabel(title)
    }

    private func participants(excluding peerID: String) -> some View {
        let eligible = contacts.filter { contact in
            contact.fingerprint != peerID && (try? Invitation.parse(contact.invitation, own: ""))?.isCloud == true
        }
        return NavigationStack {
            List {
                ForEach(eligible) { contact in
                    Button(contact.displayName, systemImage: "person.badge.plus") {
                        if let peer = try? Invitation.parse(contact.invitation, own: "") { calls.invite(peer) }
                        showParticipants = false
                    }
                }
            }
            .overlay {
                if eligible.isEmpty { ContentUnavailableView("Нет доступных контактов", systemImage: "person.2") }
            }
            .navigationTitle("Пригласить участника")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { showParticipants = false } } }
        }
        .presentationDetents([.medium, .large])
    }

    private func wideButton(_ title: String, symbol: String, tint: Color, foreground: Color? = nil,
                            action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: symbol).font(colors.font(.headline, weight: .semibold))
                .multilineTextAlignment(.center)
                .padding(.horizontal, 12).padding(.vertical, 4)
                .frame(maxWidth: .infinity, minHeight: 48)
                .foregroundStyle(foreground ?? (tint == colors.accent ? colors.background : .white))
                .background(tint, in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
    }
}

private struct CallVKBrowser: View {
    let page: SubmarineCalls.VKPage
    @ObservedObject var calls: SubmarineCalls
    @State private var signedIn: Bool?
    @State private var loading = true

    var body: some View {
        NavigationStack {
            Group {
                if let signedIn {
                    VKTurnPage(url: page.url, automatic: page.automatic, login: page.login, signedIn: signedIn) {
                        switch $0["kind"] as? String {
                        case "loginLoading": loading = true
                        case "loginReady": loading = false
                        default: calls.captureVK($0, page: page.id)
                        }
                    }
                    .overlay {
                        if page.login && loading {
                            OceanBackground().overlay { ProgressView("Открываем мобильный вход VK") }
                        }
                    }
                } else {
                    ProgressView()
                }
            }
            .navigationTitle(page.login ? "Вход в VK" : "Подключение VK")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Назад") { calls.dismissVKPage(page.id) }
                }
            }
        }
        .background(OceanBackground().ignoresSafeArea())
        .task {
            signedIn = await VKWebSession.authenticated()
            guard !page.visible else { return }
            do {
                try await Task.sleep(for: .seconds(page.login ? 15 : 18))
                calls.expireVKPage(page.id)
            } catch {}
        }
    }
}

// The Android video-call collision rules operate on the top-left points of the overlays.
enum VideoOverlayCollision {
    private static let tolerance: CGFloat = 0.5

    static func clamp(_ point: CGPoint, to bounds: CGRect) -> CGPoint {
        CGPoint(x: min(bounds.maxX, max(bounds.minX, point.x)), y: min(bounds.maxY, max(bounds.minY, point.y)))
    }

    static func avoid(_ position: CGPoint, bounds: CGRect, obstacle: CGRect?) -> CGPoint {
        let point = clamp(position, to: bounds)
        guard let obstacle, blocksX(point.x, obstacle), blocksY(point.y, obstacle) else { return point }
        return [CGPoint(x: obstacle.minX, y: point.y), CGPoint(x: obstacle.maxX, y: point.y),
                CGPoint(x: point.x, y: obstacle.minY), CGPoint(x: point.x, y: obstacle.maxY)]
            .filter { $0.x >= bounds.minX && $0.x <= bounds.maxX && $0.y >= bounds.minY && $0.y <= bounds.maxY }
            .min { distance($0, point) < distance($1, point) } ?? point
    }

    static func drag(_ position: CGPoint, delta: CGSize, bounds: CGRect, obstacle: CGRect?) -> CGPoint {
        let start = avoid(position, bounds: bounds, obstacle: obstacle)
        let target = clamp(CGPoint(x: start.x + delta.width, y: start.y + delta.height), to: bounds)
        guard let obstacle else { return target }
        var x = target.x
        if blocksY(start.y, obstacle) {
            if start.x <= obstacle.minX + tolerance { x = min(x, obstacle.minX) }
            else if start.x >= obstacle.maxX - tolerance { x = max(x, obstacle.maxX) }
        }
        var y = target.y
        if blocksX(x, obstacle) {
            if start.y <= obstacle.minY + tolerance { y = min(y, obstacle.minY) }
            else if start.y >= obstacle.maxY - tolerance { y = max(y, obstacle.maxY) }
        }
        return clamp(CGPoint(x: x, y: y), to: bounds)
    }

    static func obstacle(for rect: CGRect, movingSize: CGSize, gap: CGFloat = 6) -> CGRect {
        CGRect(x: rect.minX - movingSize.width - gap, y: rect.minY - movingSize.height - gap,
               width: rect.width + movingSize.width + 2 * gap, height: rect.height + movingSize.height + 2 * gap)
    }

    private static func blocksX(_ x: CGFloat, _ rect: CGRect) -> Bool { x > rect.minX + tolerance && x < rect.maxX - tolerance }
    private static func blocksY(_ y: CGFloat, _ rect: CGRect) -> Bool { y > rect.minY + tolerance && y < rect.maxY - tolerance }
    private static func distance(_ a: CGPoint, _ b: CGPoint) -> CGFloat { abs(a.x - b.x) + abs(a.y - b.y) }
}

private struct CallVideoFloatingOverlays<Badge: View>: View {
    let track: RTCVideoTrack?
    let mirror: Bool
    let showPing: Bool
    let bottomClearance: CGFloat
    @ViewBuilder let badge: () -> Badge
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var cameraWidth: CGFloat = 112
    @State private var cameraOffset = CGSize.zero
    @State private var cameraDrag: CGSize?
    @State private var magnification: CGFloat = 1
    @State private var pingPlacement = CGPoint(x: 1, y: 0)
    @State private var pingDrag: CGSize?
    @State private var badgeSize = CGSize(width: 142, height: 44)

    var body: some View {
        GeometryReader { geometry in
            let area = geometry.size
            let camera = requestedCamera(area)
            let pingBounds = movableBounds(area, item: badgeSize, inset: 12, bottom: bottomClearance)
            let forbiddenPing = track == nil ? nil : VideoOverlayCollision.obstacle(for: camera, movingSize: badgeSize)
            let ping = VideoOverlayCollision.avoid(preferredPing(pingBounds), bounds: pingBounds, obstacle: forbiddenPing)
            let pingRect = CGRect(origin: ping, size: badgeSize)
            let cameraBounds = movableBounds(area, item: camera.size, inset: 0)
            let cameraOrigin = VideoOverlayCollision.avoid(camera.origin, bounds: cameraBounds,
                obstacle: showPing ? VideoOverlayCollision.obstacle(for: pingRect, movingSize: camera.size) : nil)
            let visibleCamera = CGRect(origin: cameraOrigin, size: camera.size)

            if let track {
                CallVideoSurface(track: track)
                    .scaleEffect(x: mirror ? -1 : 1)
                    .frame(width: camera.width, height: camera.height)
                    .background(.black)
                    .clipShape(RoundedRectangle(cornerRadius: 18))
                    .overlay { RoundedRectangle(cornerRadius: 18).strokeBorder(.white.opacity(0.2)) }
                    .contentShape(RoundedRectangle(cornerRadius: 18))
                    .gesture(DragGesture(minimumDistance: 3, coordinateSpace: .global)
                        .onChanged { value in
                            let prior = cameraDrag ?? .zero
                            cameraDrag = value.translation
                            moveCamera(delta: CGSize(width: value.translation.width - prior.width,
                                                     height: value.translation.height - prior.height), zoom: 1, area: area)
                        }
                        .onEnded { _ in cameraDrag = nil })
                    .simultaneousGesture(MagnifyGesture()
                        .onChanged { value in
                            let zoom = value.magnification / magnification
                            magnification = value.magnification
                            moveCamera(delta: .zero, zoom: zoom, area: area)
                        }
                        .onEnded { _ in magnification = 1 })
                    .accessibilityLabel("Моё видео")
                    .accessibilityAdjustableAction { direction in
                        switch direction {
                        case .increment: moveCamera(delta: .zero, zoom: (cameraWidth + 15) / cameraWidth, area: area)
                        case .decrement: moveCamera(delta: .zero, zoom: max(80, cameraWidth - 15) / cameraWidth, area: area)
                        @unknown default: break
                        }
                    }
                    .position(x: visibleCamera.midX, y: visibleCamera.midY)
                    .zIndex(2)
            }
            if showPing {
                badge()
                    .contentShape(Rectangle())
                    .onGeometryChange(for: CGSize.self) { $0.size } action: { badgeSize = $0 }
                    .gesture(DragGesture(minimumDistance: 3, coordinateSpace: .global)
                        .onChanged { value in
                            let previous = pingDrag ?? .zero
                            pingDrag = value.translation
                            let delta = CGSize(width: value.translation.width - previous.width, height: value.translation.height - previous.height)
                            let obstacle = track == nil ? nil : VideoOverlayCollision.obstacle(for: visibleCamera, movingSize: badgeSize)
                            rememberPing(VideoOverlayCollision.drag(ping, delta: delta, bounds: pingBounds, obstacle: obstacle), bounds: pingBounds)
                        }
                        .onEnded { _ in pingDrag = nil })
                    .accessibilityAction(named: Text("Переместить влево")) { movePing(ping, delta: CGSize(width: -32, height: 0), bounds: pingBounds, obstacle: forbiddenPing) }
                    .accessibilityAction(named: Text("Переместить вправо")) { movePing(ping, delta: CGSize(width: 32, height: 0), bounds: pingBounds, obstacle: forbiddenPing) }
                    .accessibilityAction(named: Text("Переместить вверх")) { movePing(ping, delta: CGSize(width: 0, height: -32), bounds: pingBounds, obstacle: forbiddenPing) }
                    .accessibilityAction(named: Text("Переместить вниз")) { movePing(ping, delta: CGSize(width: 0, height: 32), bounds: pingBounds, obstacle: forbiddenPing) }
                    .position(x: pingRect.midX, y: pingRect.midY)
                    .animation(reduceMotion || pingDrag != nil || cameraDrag != nil || magnification != 1 ? nil : .spring(response: 0.32, dampingFraction: 0.92), value: ping)
                    .transition(.opacity)
            }
        }
    }

    private func movableBounds(_ area: CGSize, item: CGSize, inset: CGFloat, bottom: CGFloat = 0) -> CGRect {
        let roomX = max(0, area.width - item.width)
        let roomY = max(0, area.height - item.height - bottom)
        let x = min(inset, roomX / 2), y = min(inset, roomY / 2)
        return CGRect(x: x, y: y, width: roomX - 2 * x, height: roomY - 2 * y)
    }

    private func requestedCamera(_ area: CGSize) -> CGRect {
        let size = CGSize(width: max(1, min(cameraWidth, area.width)), height: max(1, min(cameraWidth * 1.32, area.height)))
        let bounds = movableBounds(area, item: size, inset: 0)
        let origin = VideoOverlayCollision.clamp(CGPoint(x: bounds.maxX - 12 + cameraOffset.width, y: 64 + cameraOffset.height), to: bounds)
        return CGRect(origin: origin, size: size)
    }

    private func preferredPing(_ bounds: CGRect) -> CGPoint {
        CGPoint(x: bounds.minX + bounds.width * pingPlacement.x, y: bounds.minY + bounds.height * pingPlacement.y)
    }

    private func rememberPing(_ position: CGPoint, bounds: CGRect) {
        if bounds.width > 0 { pingPlacement.x = min(1, max(0, (position.x - bounds.minX) / bounds.width)) }
        if bounds.height > 0 { pingPlacement.y = min(1, max(0, (position.y - bounds.minY) / bounds.height)) }
    }

    private func movePing(_ ping: CGPoint, delta: CGSize, bounds: CGRect, obstacle: CGRect?) {
        rememberPing(VideoOverlayCollision.drag(ping, delta: delta, bounds: bounds, obstacle: obstacle), bounds: bounds)
    }

    private func moveCamera(delta: CGSize, zoom: CGFloat, area: CGSize) {
        let bounds = movableBounds(area, item: badgeSize, inset: 12, bottom: bottomClearance)
        let before = requestedCamera(area)
        let ping = VideoOverlayCollision.avoid(preferredPing(bounds), bounds: bounds,
                                              obstacle: VideoOverlayCollision.obstacle(for: before, movingSize: badgeSize))
        let maximum = max(80, min(200, area.width, area.height / 1.32))
        cameraWidth = min(maximum, max(80, cameraWidth * zoom))
        cameraOffset.width += delta.width
        cameraOffset.height += delta.height
        let requested = requestedCamera(area)
        cameraOffset = CGSize(width: requested.minX - (area.width - requested.width - 12), height: requested.minY - 64)
        if showPing {
            rememberPing(VideoOverlayCollision.avoid(ping, bounds: bounds,
                obstacle: VideoOverlayCollision.obstacle(for: requested, movingSize: badgeSize)), bounds: bounds)
        }
    }
}

private struct CallVideoSurface: UIViewRepresentable {
    let track: RTCVideoTrack

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView()
        view.videoContentMode = .scaleAspectFill
        return view
    }

    func updateUIView(_ view: RTCMTLVideoView, context: Context) {
        if context.coordinator.track !== track {
            context.coordinator.track?.remove(view)
            track.add(view)
            context.coordinator.track = track
        }
    }

    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: Coordinator) {
        coordinator.track?.remove(view)
    }

    final class Coordinator { weak var track: RTCVideoTrack? }
}
