import Foundation
@preconcurrency import WebRTC

struct ConferenceMessage: Codable {
    let t: String
    var id: String? = nil
    var name: String? = nil
    var offer: Bool? = nil
    var sendFromContact: Bool? = nil
    var reason: String? = nil
    var k: CallSignal.Kind? = nil
    var b: String? = nil
    var m: String? = nil
    var l: Int? = nil

    func isDeparture(from participantID: String?) -> Bool {
        ["depart", "peerLeft", "peer-left"].contains(t) && (id == nil || id == participantID)
    }
}

@MainActor
final class CallConference {
    private enum Role { case anchor, participant, guest }

    struct Participant: Equatable {
        let id: String
        let name: String
    }

    struct Promotion {
        let participant: Participant
        let connection: RTCPeerConnection
        let channel: RTCDataChannel
        let signalingPeer: Invitation?
        let signalingID: String
        let incoming: Bool
        let configuration: RTCConfiguration
    }

    var isPointToPoint: Bool { role != .guest && leg == nil && !pending }
    var allowsInvite: Bool { isPointToPoint && requested == nil }
    private var role: Role
    private let peer: Participant
    private let own: String
    private let factory: RTCPeerConnectionFactory
    private let config: RTCConfiguration
    private let microphone: RTCAudioTrack
    private let primary: (ConferenceMessage) -> Bool
    private let signal: (Invitation, CallSignal) async throws -> Void
    private let update: (_ participant: String?, _ pending: Bool, _ notice: String?) -> Void
    private var requested: Invitation?
    private var calledPeer: Invitation?
    private var leg: ConferenceAudioLeg?
    private var expiry: Task<Void, Never>?
    private var introduced = false
    private var participant: Participant?
    private var pending = false

    init(peer: Participant, own: String, incoming: Bool, isGuest: Bool,
         factory: RTCPeerConnectionFactory, config: RTCConfiguration, microphone: RTCAudioTrack,
         primary: @escaping (ConferenceMessage) -> Bool,
         signal: @escaping (Invitation, CallSignal) async throws -> Void,
         update: @escaping (String?, Bool, String?) -> Void) {
        self.peer = peer
        self.own = own
        self.factory = factory
        self.config = config
        self.microphone = microphone
        self.primary = primary
        self.signal = signal
        self.update = update
        role = isGuest ? .guest : incoming ? .participant : .anchor
    }

    func invite(_ person: Invitation) {
        guard allowsInvite, person.id != peer.id, person.id != own else { return }
        if role == .anchor {
            ring(person)
        } else {
            requested = person
            if primary(.init(t: "invite", id: person.id, sendFromContact: true)) {
                wait()
            } else {
                clear("Не удалось отправить приглашение")
            }
        }
    }

    func receive(_ message: ConferenceMessage) {
        if ["depart", "peerLeft", "peer-left", "leave"].contains(message.t), let id = message.id {
            guard id == participant?.id || id == calledPeer?.id || id == requested?.id else { return }
            clear("Участник вышел из звонка", sendEnd: false)
            return
        }
        if role == .anchor {
            switch message.t {
            case "invite":
                guard allowsInvite, message.sendFromContact == true, let id = message.id, eligible(id) else {
                    _ = primary(.init(t: "inviteRejected"))
                    return
                }
                if primary(.init(t: "inviteGranted", id: id)) {
                    role = .participant
                    wait()
                }
            case "mesh":
                if introduced { _ = leg?.send(message) }
            default: break
            }
            return
        }

        switch message.t {
        case "inviteGranted":
            guard role == .participant, let person = requested, person.id == message.id else { return }
            requested = nil
            role = .anchor
            ring(person)
        case "inviteRejected":
            if requested != nil { clear("Другое приглашение уже обрабатывается") }
        case "pending":
            wait()
        case "unavailable", "leave":
            clear(message.reason.map { String($0.prefix(150)) } ?? "Участник вышел из звонка", sendEnd: false)
        case "join":
            guard leg == nil, let id = message.id, eligible(id) else { return }
            let name = String((message.name ?? "Участник").prefix(64))
            let legID = ChatEvent.identifier()
            leg = makeLeg(id: legID, emit: { [weak self] signal in
                guard let self, self.leg?.id == legID else { throw CancellationError() }
                guard self.primary(.init(t: "mesh", k: signal.kind, b: signal.body,
                                         m: signal.mid, l: signal.line)) else { throw ImportError.transport }
            }, receive: { [weak self] packet in
                guard let self, self.leg?.id == legID,
                      packet.isDeparture(from: self.participant?.id) else { return }
                self.clear("Участник вышел из звонка", sendEnd: false)
            })
            guard let leg else { clear("Не удалось подключить участника"); return }
            participant = Participant(id: id, name: name)
            introduced = true
            expiry?.cancel()
            pending = false
            requested = nil
            update(name, false, nil)
            if message.offer == true { leg.describe(offer: true) }
        case "mesh":
            guard let leg, let kind = message.k, [.offer, .answer, .ice].contains(kind) else { return }
            let signal = CallSignal(callID: leg.id, kind: kind, body: message.b ?? "",
                                    mid: message.m ?? "", line: message.l ?? 0)
            if signal.isValid(at: .now) { leg.receive(signal) }
        default: break
        }
    }

    func receive(_ packet: CallSignal, from sender: Invitation) -> Bool {
        guard let leg, sender.id == calledPeer?.id, packet.callId == leg.id else { return false }
        switch packet.kind {
        case .end, .busy:
            clear(packet.kind == .busy ? "Участник занят" : "Участник вышел из звонка", sendEnd: false)
        default:
            leg.receive(packet)
        }
        return true
    }

    func takeSurvivingLeg() -> Promotion? {
        guard introduced, let participant, let leg, let transport = leg.takeEstablishedTransport() else { return nil }
        expiry?.cancel()
        expiry = nil
        self.leg = nil
        return Promotion(participant: participant, connection: transport.connection, channel: transport.channel,
                         signalingPeer: calledPeer, signalingID: leg.id,
                         incoming: !leg.madeOffer, configuration: config)
    }

    func close() { clear(nil, leavingCall: true) }

    private func eligible(_ id: String) -> Bool {
        id != own && id != peer.id && id.utf8.count == 64
            && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    private func ring(_ person: Invitation) {
        calledPeer = person
        let id = ChatEvent.identifier()
        leg = makeLeg(id: id, emit: { [weak self] packet in
            guard let self, self.leg?.id == id else { throw CancellationError() }
            let invite = CallSignal(callID: id, kind: packet.kind, body: packet.body, mid: packet.mid,
                                    line: packet.line, conference: packet.kind == .offer ? true : nil)
            try await self.signal(person, invite)
        }, receive: { [weak self] message in
            guard let self, self.leg?.id == id else { return }
            if message.isDeparture(from: person.id) {
                self.clear("Участник вышел из звонка", sendEnd: false)
            } else if message.t == "hello", !self.introduced {
                guard self.leg?.send(.init(t: "join", id: self.peer.id, name: self.peer.name, offer: false)) == true,
                      self.primary(.init(t: "join", id: person.id, name: person.name, offer: true)) else {
                    self.clear("Не удалось подключить участника")
                    return
                }
                self.expiry?.cancel()
                self.participant = Participant(id: person.id, name: person.name)
                self.introduced = true
                self.pending = false
                self.update(person.name, false, nil)
            } else if message.t == "mesh", self.introduced {
                _ = self.primary(message)
            }
        })
        guard let leg else { clear("Не удалось подготовить соединение"); return }
        _ = primary(.init(t: "pending"))
        wait()
        leg.describe(offer: true)
    }

    private func makeLeg(id: String, emit: @escaping (CallSignal) async throws -> Void,
                         receive: @escaping (ConferenceMessage) -> Void) -> ConferenceAudioLeg? {
        ConferenceAudioLeg(id: id, factory: factory, config: config, microphone: microphone, emit: emit,
                           fail: { [weak self] in
            guard let self, self.leg?.id == id else { return }
            self.clear("Связь с участником потеряна")
        }, receive: receive)
    }

    private func wait() {
        pending = true
        update(nil, true, nil)
        expiry?.cancel()
        expiry = Task {
            do { try await Task.sleep(for: .seconds(125)) } catch { return }
            clear("Время приглашения истекло")
        }
    }

    private func clear(_ notice: String?, sendEnd: Bool = true, leavingCall: Bool = false) {
        expiry?.cancel()
        expiry = nil
        if let leg, sendEnd, let calledPeer {
            let end = CallSignal(callID: leg.id, kind: .end)
            let signal = self.signal
            Task { try? await signal(calledPeer, end) }
        }
        // "leave" on the primary channel announces the departure of the third
        // participant. Ending our own call must not tear down the survivors' link.
        if !leavingCall, role == .anchor && (leg != nil || pending) {
            _ = primary(.init(t: introduced ? "leave" : "unavailable", id: participant?.id, reason: notice))
        }
        if introduced, !leavingCall, role == .guest { role = .participant }
        let closing = leg
        leg = nil
        participant = nil
        requested = nil
        calledPeer = nil
        introduced = false
        pending = false
        if leavingCall { closing?.leave(own: own) }
        else { closing?.close() }
        update(nil, false, notice)
    }
}

@MainActor
private final class ConferenceAudioLeg: NSObject, RTCPeerConnectionDelegate, RTCDataChannelDelegate {
    let id: String
    private var connection: RTCPeerConnection?
    private var channel: RTCDataChannel?
    private var disconnectTimeout: Task<Void, Never>?
    private var iceConnected = false
    private(set) var madeOffer = false

    func takeEstablishedTransport() -> (connection: RTCPeerConnection, channel: RTCDataChannel)? {
        guard let connection, let channel, channel.readyState == .open,
              connection.iceConnectionState == .connected || connection.iceConnectionState == .completed else { return nil }
        disconnectTimeout?.cancel()
        disconnectTimeout = nil
        self.connection = nil
        self.channel = nil
        connection.delegate = nil
        channel.delegate = nil
        return (connection, channel)
    }
    private var early: [RTCIceCandidate] = []
    private var local: [RTCIceCandidate] = []
    private var announced = false
    private var emit: (CallSignal) async throws -> Void
    private var fail: () -> Void
    private var receiveMessage: (ConferenceMessage) -> Void

    init?(id: String, factory: RTCPeerConnectionFactory, config: RTCConfiguration, microphone: RTCAudioTrack,
          emit: @escaping (CallSignal) async throws -> Void, fail: @escaping () -> Void,
          receive: @escaping (ConferenceMessage) -> Void) {
        self.id = id
        self.emit = emit
        self.fail = fail
        self.receiveMessage = receive
        super.init()
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let connection = factory.peerConnection(with: config, constraints: constraints, delegate: self) else {
            return nil
        }
        self.connection = connection
        connection.add(microphone, streamIds: ["submarine"])
        let config = RTCDataChannelConfiguration()
        config.isNegotiated = true
        config.channelId = 4
        channel = connection.dataChannel(forLabel: "submarine-control", configuration: config)
        channel?.delegate = self
    }

    func send(_ message: ConferenceMessage) -> Bool {
        guard let channel, channel.readyState == .open, let bytes = try? JSONEncoder().encode(message) else { return false }
        return channel.sendData(RTCDataBuffer(data: bytes, isBinary: false))
    }

    func describe(offer: Bool) {
        guard let connection else { return }
        if offer { madeOffer = true }
        Task {
            do {
                let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
                let sdp = try await (offer ? connection.offer(for: constraints) : connection.answer(for: constraints))
                try await connection.setLocalDescription(sdp)
                guard self.connection === connection else { return }
                let body = connection.localDescription?.sdp ?? sdp.sdp
                try await emit(.init(callID: id, kind: offer ? .offer : .answer, body: body))
                guard self.connection === connection else { return }
                announced = true
                let buffered = local
                local.removeAll()
                for candidate in buffered where !body.contains(candidate.sdp.trimmingCharacters(in: .whitespacesAndNewlines)) {
                    transmit(candidate)
                }
            } catch {
                if self.connection === connection { fail() }
            }
        }
    }

    func receive(_ signal: CallSignal) {
        guard let connection else { return }
        switch signal.kind {
        case .offer, .answer:
            let offer = signal.kind == .offer
            Task {
                do {
                    try await connection.setRemoteDescription(.init(type: offer ? .offer : .answer, sdp: signal.body))
                    guard self.connection === connection else { return }
                    let buffered = early
                    early.removeAll()
                    for candidate in buffered { try? await connection.add(candidate) }
                    if offer { describe(offer: false) }
                } catch {
                    if self.connection === connection { fail() }
                }
            }
        case .ice:
            let candidate = RTCIceCandidate(sdp: signal.body, sdpMLineIndex: Int32(signal.line), sdpMid: signal.mid)
            if connection.remoteDescription != nil { Task { try? await connection.add(candidate) } }
            else if early.count < 128 { early.append(candidate) }
        default: fail()
        }
    }

    private func transmit(_ candidate: RTCIceCandidate) {
        Task {
            guard connection != nil else { return }
            try? await emit(.init(callID: id, kind: .ice, body: candidate.sdp,
                                  mid: candidate.sdpMid ?? "", line: Int(candidate.sdpMLineIndex)))
        }
    }

    func leave(own: String) {
        guard send(.init(t: "peerLeft", id: own)) else { close(); return }
        connection?.receivers.forEach { $0.track?.isEnabled = false }
        Task {
            try? await Task.sleep(for: .milliseconds(200))
            close()
        }
    }

    func close() {
        disconnectTimeout?.cancel()
        disconnectTimeout = nil
        iceConnected = false
        channel?.close()
        channel = nil
        let closing = connection
        connection = nil
        closing?.close()
    }

    nonisolated func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        Task { @MainActor in
            guard channel === dataChannel, dataChannel.readyState == .open else { return }
            _ = send(.init(t: "hello"))
        }
    }

    nonisolated func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        guard !buffer.isBinary, buffer.data.count <= 100_000,
              let message = try? JSONDecoder().decode(ConferenceMessage.self, from: buffer.data) else { return }
        Task { @MainActor in
            if channel === dataChannel { receiveMessage(message) }
        }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        Task { @MainActor in
            guard connection === peerConnection else { return }
            if announced { transmit(candidate) }
            else if local.count < 128 { local.append(candidate) }
        }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange state: RTCIceConnectionState) {
        Task { @MainActor in
            guard connection === peerConnection else { return }
            switch state {
            case .connected, .completed:
                iceConnected = true
                disconnectTimeout?.cancel()
                disconnectTimeout = nil
            case .disconnected where iceConnected && disconnectTimeout == nil:
                disconnectTimeout = Task { [weak self] in
                    do { try await Task.sleep(for: .seconds(12)) } catch { return }
                    self?.fail()
                }
            case .failed, .closed:
                fail()
            default:
                break
            }
        }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange state: RTCSignalingState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange state: RTCIceGatheringState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}
    nonisolated func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
}
