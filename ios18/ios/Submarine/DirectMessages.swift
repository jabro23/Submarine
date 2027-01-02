import Foundation
import SwiftUI
@preconcurrency import WebRTC
#if SUBMARINE_KMP
import SubmarineShared
#else
private final class AppleDirectReceiptWindow {
    private var expiry: [String: Int64] = [:]
    private var order: [String] = []

    func record(id: String, now: Int64) {
        remove(id: id)
        expiry[id] = now + 300_000
        order.append(id)
        if order.count > 1024 { remove(id: order[0]) }
    }

    func accepts(id: String, now: Int64) -> Bool { (expiry[id] ?? .min) > now }
    func remove(id: String) { expiry[id] = nil; order.removeAll { $0 == id } }
    func expire(now: Int64) { order.filter { !accepts(id: $0, now: now) }.forEach { remove(id: $0) } }
}
#endif

private var directTime: Int64 { Int64(ProcessInfo.processInfo.systemUptime * 1000) }

@MainActor
final class DirectMessages: ObservableObject, DirectMessageTransport {
    enum Phase {
        case checking, negotiating, connected
    }

    @Published private(set) var routes: [String: Phase] = [:]
    @Published private(set) var sending = Set<String>()
    var readiness: Bool?
    var onChange: () -> Void = {}
    var onMessage: (String, ChatEvent) -> Void = { _, _ in }
    var onCall: (Invitation, CallSignal) -> Bool = { _, _ in false }

    private lazy var factory = RTCPeerConnectionFactory()
    private var sessions: [String: DirectSession] = [:]
    var hasActiveAttachmentTransfer: Bool { sessions.values.contains { $0.receivingAttachment || $0.attachmentSending != nil } }
    private var requested: [String: Date] = [:]
    private var pending: [String: DirectReadiness] = [:]
    private var answered: [String: DirectReadiness] = [:]
    private var nextProbe: [String: Date] = [:]
    private var nextRead: [String: Date] = [:]
    private var queuedProofs: [String: DirectReadiness] = [:]
    private var sendingControls = Set<String>()
    var callHandshakeInProgress: () -> Bool = { false }

    private func sendControl(_ control: YggRtcControl, to peer: Invitation) async -> Bool {
        guard !callHandshakeInProgress() else { return false }
        return await YggMessages.shared.sendRTCControl(control, to: peer)
    }

    private func sendPendingControl(_ peer: Invitation) {
        guard !sendingControls.contains(peer.id), !callHandshakeInProgress() else { return }
        sendingControls.insert(peer.id)
        Task { [weak self] in
            guard let self else { return }
            defer { self.sendingControls.remove(peer.id) }
            if let proof = self.queuedProofs[peer.id], await self.sendControl(.init(readiness: proof), to: peer),
               self.queuedProofs[peer.id] == proof { self.queuedProofs[peer.id] = nil }
            if let session = self.sessions[peer.id], let signal = session.outgoing,
               await self.sendControl(.init(signal: signal), to: peer), self.sessions[peer.id] === session,
               session.outgoing?.session == signal.session, session.outgoing?.sdp == signal.sdp { session.outgoing = nil }
        }
    }

    func receiveRTCControl(_ control: YggRtcControl, from peer: Invitation, crypto: CloudCrypto, store: ChatStore) -> Bool {
        guard enabled, !peer.isPostQuantum, control.valid(at: .now, remote: true) else { return false }
        do {
            if let probe = control.readiness {
                if probe.available == nil {
                    if let old = answered[peer.id] {
                        if old.nonce == probe.nonce { return true }
                        guard probe.createdAt > old.createdAt else { return false }
                    }
                    let proof = DirectReadiness(nonce: probe.nonce, createdAt: stamp, available: readiness == true)
                    answered[peer.id] = probe
                    queuedProofs[peer.id] = proof
                    sendPendingControl(peer)
                } else {
                    guard let pendingProbe = pending[peer.id], pendingProbe.valid(at: .now), pendingProbe.nonce == probe.nonce else { return false }
                    pending[peer.id] = nil
                    if probe.available == true, readiness == true, sessions[peer.id] == nil {
                        try begin(peer, crypto: crypto, store: store, session: ChatEvent.identifier(), nonce: probe.nonce, initiator: true)
                    } else if sessions[peer.id] == nil { routes[peer.id] = nil }
                }
                return true
            }
            if let signal = control.signal, readiness == true {
                if signal.offer {
                    guard answered[peer.id]?.nonce == signal.readinessNonce else { return false }
                } else {
                    guard sessions[peer.id]?.id == signal.session, sessions[peer.id]?.nonce == signal.readinessNonce else { return false }
                }
                try accept(signal, from: peer, crypto: crypto, store: store)
                return true
            }
        } catch { return false }
        return false
    }

    private var focusedPeer: String?
    private var typingUntil: [String: Date] = [:]
    private var lastTypingSent: [String: Date] = [:]

    private var enabled: Bool { UserDefaults.standard.object(forKey: "internetMessages") as? Bool ?? true }

    func request(_ peer: String) {
        guard enabled else { return }
        requested[peer] = .now.addingTimeInterval(900)
    }

    func focus(_ peer: String?) {
        guard focusedPeer != peer else { return }
        focusedPeer = peer
        for (id, session) in sessions { session.setFocus(id == peer) }
    }

    func setTyping(_ peer: String, active: Bool) {
        guard let session = sessions[peer], session.isOpen else { return }
        if active, Date.now.timeIntervalSince(lastTypingSent[peer] ?? .distantPast) < 1.5 { return }
        if session.send(.init(session: session.id, typing: active)) { lastTypingSent[peer] = .now }
    }

    func isTyping(_ peer: String) -> Bool {
        typingUntil[peer, default: .distantPast] > .now
    }

    func checkNow(_ peer: String) {
        guard routes[peer] == nil else { return }
        nextProbe[peer] = nil
        request(peer)
    }

    func forget(_ peer: String) {
        close(peer)
        requested[peer] = nil
        pending[peer] = nil
        answered[peer] = nil
        nextProbe[peer] = nil
        nextRead[peer] = nil
    }

    func suspendForBackground() {
        let now = Date.now
        var pendingRequests = requested.filter { $0.value > now }
        for (peer, session) in sessions where !session.expired(at: now) {
            let deadline = now.addingTimeInterval(Double(DirectChatIdlePolicy.local.closedMinutes) * 60)
            pendingRequests[peer] = max(pendingRequests[peer] ?? now, deadline)
        }
        stop()
        requested = pendingRequests
    }

    func stop() {
        for (peer, session) in sessions { DirectRouteArbiter.shared.release(peer: peer, route: .webRTC); session.close() }
        sessions.removeAll()
        routes.removeAll()
        sending.removeAll()
        requested.removeAll()
        pending.removeAll()
        answered.removeAll()
        nextProbe.removeAll()
        nextRead.removeAll()
        queuedProofs.removeAll()
        sendingControls.removeAll()
        focusedPeer = nil
    }

    func canTransferAttachments(peer: String) -> Bool {
        enabled && readiness == true && sessions[peer]?.canTransferAttachments == true
    }

    func attachmentState(eventID: String, peer: String) -> DirectAttachmentState {
        guard enabled, readiness == true, let session = sessions[peer], session.isOpen else { return .unavailable }
        if session.attachmentSending == eventID { return .inFlight }
        guard session.canTransferAttachments else {
            return Date.now.timeIntervalSince(session.openedAt ?? .distantPast) < 5
                ? .busy : .unavailable
        }
        if (session.retryAfter[eventID] ?? .min) > directTime { return .failed }
        return sessions.values.contains(where: { $0.attachmentSending != nil }) ? .busy : .ready
    }

    func sendCallSignal(_ signal: CallSignal, to peer: Invitation) async -> Bool {
        guard enabled, readiness == true, let session = sessions[peer.id], session.isOpen,
              signal.isValid(at: .now) else { return false }
        return await session.sendCallSignal(signal)
    }

    func sendDiskReceipts(peer: String, ids: [String]) async -> Bool {
        guard enabled, readiness == true, let session = sessions[peer] else { return false }
        return await session.sendDiskReceipts(ids)
    }

    func outgoingReady(peer: String) -> Bool { enabled && readiness == true && sessions[peer]?.confirmedDirect == true }

    func cancelTransfer(_ id: String) {
        guard let session = sessions.values.first(where: { $0.attachmentSending == id }) else { return }
        session.attachmentTask?.cancel()
        session.attachmentSending = nil
        DirectRouteArbiter.shared.release(id, route: .webRTC)
        sending.remove(id)
    }

    func send(_ event: ChatEvent, to peer: Invitation) -> Bool {
        guard enabled, readiness == true,
              (event.kind != "GROUP" || (event.meshWire != nil || event.relayInvitationWire != nil) && event.attachment == nil), let session = sessions[peer.id], session.confirmedDirect else { return false }
        if event.attachment != nil {
            if session.attachmentSending == event.id { return true }
            guard session.canTransferAttachments, session.attachmentSending == nil,
                  !sessions.values.contains(where: { $0.attachmentSending != nil }),
                  (session.retryAfter[event.id] ?? .min) <= directTime,
                  ["MESSAGE", "EDIT"].contains(event.kind) else { return false }
            guard DirectRouteArbiter.shared.acquire(peer: peer.id, event: event.id, route: .webRTC, timeout: 50) else { return false }
            session.attachmentSending = event.id
            sending.insert(event.id)
            session.attachmentTask = Task { [weak self, weak session] in
                guard let self, let session else { return }
                defer {
                    if session.attachmentSending == event.id { session.attachmentSending = nil }
                    DirectRouteArbiter.shared.release(event.id, route: .webRTC)
                    self.sending.remove(event.id)
                }
                if await session.sendAttachment(event) == false { session.retryAfter[event.id] = directTime + 15_000 }
            }
            return true
        }
        let now = directTime
        session.receiptWindow.expire(now: now)
        for id in session.waiting.filter({ now - $0.value >= 3_000 }).keys {
            session.waiting.removeValue(forKey: id)
            sending.remove(id)
            session.retryAfter[id] = now + 15_000
            DirectRouteArbiter.shared.release(id, route: .webRTC)
            DirectRouteArbiter.shared.failed(peer.id, route: .webRTC)
        }
        if session.waiting[event.id] != nil { return true }
        session.retryAfter = session.retryAfter.filter { $0.value > now }
        guard session.retryAfter[event.id] == nil,
              session.waiting.count < 8, DirectRouteArbiter.shared.acquire(peer: peer.id, event: event.id, route: .webRTC, timeout: 3) else { return false }
        guard session.send(.init(session: session.id, event: event)) else {
            DirectRouteArbiter.shared.release(event.id, route: .webRTC)
            return false
        }
        session.waiting[event.id] = now
        session.receiptWindow.record(id: event.id, now: now)
        sending.insert(event.id)
        return true
    }

    func exchange(peer: Invitation, crypto: CloudCrypto, store: ChatStore, files: Set<String>,
                  read: (String) async throws -> CloudPayload,
                  write: (String, CloudPayload) async throws -> Void) async {
        let now = Date()
        let id = peer.id
        guard enabled else { stop(); return }
        if let session = sessions[id], readiness == false || session.expired(at: now) {
            close(id)
            if focusedPeer == id && requested[id, default: .distantPast] > now { nextProbe[id] = now }
        }
        if pending[id]?.valid(at: now) == false {
            pending[id] = nil
            if sessions[id] == nil { routes[id] = nil }
        }
        if answered[id]?.valid(at: now, remote: true) == false { answered[id] = nil }
        guard let readiness, now >= (nextRead[id] ?? .distantPast) else { return }
        nextRead[id] = now.addingTimeInterval(focusedPeer == id && sessions[id]?.isOpen != true ? 3 : 5)
        do {
            if readiness, !callHandshakeInProgress(), requested[id, default: .distantPast] > now, sessions[id] == nil,
               now >= (nextProbe[id] ?? .distantPast), sessions.count + pending.count < 2 {
                let probe = DirectReadiness(nonce: ChatEvent.identifier(), createdAt: stamp)
                pending[id] = probe
                routes[id] = .checking
                do {
                    if !(await sendControl(.init(readiness: probe), to: peer)) { try await write(DirectReadiness.probeFile, .init(directReadiness: probe)) }
                    try Task.checkCancellation()
                    guard pending[id] == probe || sessions[id] != nil else { return }
                    nextProbe[id] = now.addingTimeInterval(focusedPeer == id ? 5 : 60)
                } catch {
                    if pending[id] == probe {
                        pending[id] = nil
                        if sessions[id] == nil { routes[id] = nil }
                    }
                    throw error
                }
            }
            if let proof = queuedProofs[id], !sendingControls.contains(id) {
                if !(await sendControl(.init(readiness: proof), to: peer)) { try await write(DirectReadiness.proofFile, .init(directReadiness: proof)) }
                if queuedProofs[id] == proof { queuedProofs[id] = nil }
            }
            if files.contains(DirectReadiness.probeFile),
               let probe = try await read(DirectReadiness.probeFile).directReadiness,
               probe.valid(at: .now, remote: true), probe.available == nil, (answered[id]?.createdAt ?? .min) < probe.createdAt {
                let proof = DirectReadiness(nonce: probe.nonce, createdAt: stamp, available: readiness)
                if !(await sendControl(.init(readiness: proof), to: peer)) { try await write(DirectReadiness.proofFile, .init(directReadiness: proof)) }
                try Task.checkCancellation()
                answered[id] = probe
            }
            guard readiness else { return }
            if let probe = pending[id], files.contains(DirectReadiness.proofFile),
               let proof = try await read(DirectReadiness.proofFile).directReadiness,
               probe.valid(at: .now), proof.valid(at: .now, remote: true), proof.nonce == probe.nonce, let available = proof.available {
                pending[id] = nil
                if available, sessions[id] == nil {
                    try begin(peer, crypto: crypto, store: store, session: ChatEvent.identifier(),
                              nonce: proof.nonce, initiator: true)
                } else if sessions[id] == nil { routes[id] = nil }
            }
            if files.contains(InternetSignal.file), let signal = try await read(InternetSignal.file).internet,
               signal.valid(at: .now, remote: true) {
                try Task.checkCancellation()
                try accept(signal, from: peer, crypto: crypto, store: store)
            }
            if let session = sessions[id] {
                session.keepAlive()
                session.sampleRoute()
                if let signal = session.outgoing, signal.valid(at: .now), !sendingControls.contains(id) {
                    if !(await sendControl(.init(signal: signal), to: peer)) { try await write(InternetSignal.file, .init(internet: signal)) }
                    if session.outgoing?.sdp == signal.sdp { session.outgoing = nil }
                }
            }
        } catch { }
    }

    private var stamp: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    private func accept(_ signal: InternetSignal, from peer: Invitation, crypto: CloudCrypto, store: ChatStore) throws {
        if signal.offer {
            guard answered[peer.id]?.nonce == signal.readinessNonce,
                  answered[peer.id]?.valid(at: .now, remote: true) == true else { return }
            if let current = sessions[peer.id] {
                guard current.id != signal.session, !current.isOpen, !current.initiator || crypto.id > peer.id else { return }
            } else if sessions.count >= 2 { return }
            close(peer.id)
            try begin(peer, crypto: crypto, store: store, session: signal.session,
                      nonce: signal.readinessNonce, initiator: false)
            answered[peer.id] = nil
        }
        guard let session = sessions[peer.id], session.id == signal.session,
              session.nonce == signal.readinessNonce, session.initiator != signal.offer else { return }
        session.accept(signal)
    }

    private func begin(_ peer: Invitation, crypto: CloudCrypto, store: ChatStore,
                       session id: String, nonce: String, initiator: Bool) throws {
        let session = DirectSession(id: id, peer: peer, crypto: crypto, store: store, nonce: nonce, initiator: initiator)
        try session.start(factory: factory)
        sessions[peer.id] = session
        session.setFocus(peer.id == focusedPeer)
        routes[peer.id] = .negotiating
        session.onOutgoing = { [weak self] in self?.sendPendingControl(peer) }
        session.onRoute = { [weak self, weak session] direct in
            guard let self, let session, self.sessions[peer.id] === session else { return }
            self.routes[peer.id] = direct ? .connected : .negotiating
        }
        session.onOpen = { [weak self, weak session] in
            guard let self, let session, self.sessions[peer.id] === session else { return }
            self.routes[peer.id] = .negotiating
            self.requested[peer.id] = nil
            session.announceFocus()
            session.openedAt = .now
            session.sampleRoute()
            _ = session.send(.init(session: session.id, attachmentCapability: true))
        }
        session.onClose = { [weak self, weak session] in
            guard let self, let session, self.sessions[peer.id] === session else { return }
            self.close(peer.id)
        }
        session.onFrame = { [weak self, weak session] frame in
            guard let self, let session, self.sessions[peer.id] === session else { return }
            session.acceptFocus(frame)
            if let typing = frame.typing { self.typingUntil[peer.id] = typing ? .now.addingTimeInterval(6) : nil }
            if let call = frame.call, call.isValid(at: .now), self.onCall(peer, call) {
                _ = session.send(.init(session: session.id, callReceipt: call.id))
            }
            if let receipt = frame.callReceipt { session.pendingCallSignals.remove(receipt) }
            if frame.attachmentCapability == true { session.remoteAttachments = true }
            if let start = frame.attachmentStart, !self.sessions.values.contains(where: { $0.receivingAttachment }) {
                session.startReceiving(start)
            }
            if let ready = frame.attachmentReady, ready == session.attachmentSending { session.attachmentReady = true }
            if let receipt = frame.diskReceipts, ChatEvent.validID(receipt.nonce),
               (try? store.acknowledgeDiskReceipts(peer: peer.id, ids: receipt.events)) == true {
                _ = session.send(.init(session: session.id, diskReceiptsConfirmed: receipt.nonce))
                self.onChange()
            }
            if let confirmed = frame.diskReceiptsConfirmed, session.pendingDiskReceipt == confirmed { session.diskReceiptConfirmed = true }
            if let receipt = frame.receipt, session.receiptWindow.accepts(id: receipt, now: directTime) {
                if (try? store.importPacket(.init(ack: receipt), peer: peer.id, own: crypto.id, marker: nil)) != nil {
                    if receipt == session.attachmentSending { session.attachmentDelivered = true }
                    session.receiptWindow.remove(id: receipt)
                    session.waiting.removeValue(forKey: receipt)
                    session.retryAfter.removeValue(forKey: receipt)
                    self.sending.remove(receipt)
                    DirectRouteArbiter.shared.release(receipt, route: .webRTC)
                    self.onChange()
                }
            }
            if let event = frame.event, event.attachment == nil, (event.kind != "GROUP" || event.meshWire != nil || event.relayInvitationWire != nil),
               let accepted = try? store.importPacket(
                .init(packet: CloudPacket(name: peer.name, event: event)), peer: peer.id, own: crypto.id, marker: nil,
                onMessage: { self.onMessage(peer.id, $0) }
               ), accepted.contains(event.id) {
                _ = session.send(.init(session: session.id, receipt: event.id))
                self.onChange()
            }
        }
        session.onAttachment = { [weak self, weak session] packet in
            guard let self, let session, self.sessions[peer.id] === session, let event = packet.event,
                  let accepted = try? store.importPacket(.init(packet: packet), peer: peer.id, own: crypto.id, marker: nil,
                    onMessage: { self.onMessage(peer.id, $0) }), accepted.contains(event.id) else { return }
            _ = session.send(.init(session: session.id, receipt: event.id))
            self.onChange()
        }
        if initiator { session.describe() }
    }

    private func close(_ peer: String) {
        DirectRouteArbiter.shared.release(peer: peer, route: .webRTC)
        if let session = sessions.removeValue(forKey: peer) {
            sending.subtract(session.waiting.keys)
            session.close()
        }
        routes[peer] = nil
    }
}

private struct AttachmentStart: Codable {
    let event: String
    let size: Int
    var album: Bool? = nil
}
private struct AttachmentPart: Codable { let attachment: String; let session: String; let offset: Int; let part: String }
private struct DirectDiskReceipts: Codable { let nonce: String; let events: [String] }

private struct InternetFrame: Codable {
    let session: String
    var event: ChatEvent?
    var receipt: String?
    var typing: Bool?
    var chatOpen: Bool?
    var chatIdlePolicy: DirectChatIdlePolicy?
    var call: CallSignal?
    var callReceipt: String?
    var attachmentCapability: Bool?
    var attachmentStart: AttachmentStart?
    var attachmentReady: String?
    var diskReceipts: DirectDiskReceipts?
    var diskReceiptsConfirmed: String?
}

@MainActor
private final class DirectSession: NSObject {
    private struct Sealed: Codable { let sealed: String }

    let id: String
    let nonce: String
    let initiator: Bool
    private let peer: Invitation
    private let crypto: CloudCrypto
    private let store: ChatStore
    private var connection: RTCPeerConnection?
    private var channel: RTCDataChannel?
    private var negotiation: Task<Void, Never>?
    private var remoteStarted = false
    private var activity = Date()
    private var chatIdle = DirectChatIdleWindow(connectedAt: .now)
    private var localOpen = false
    private var remoteOpen = false
    private var remotePolicy: DirectChatIdlePolicy?
    private var announcedPolicy: DirectChatIdlePolicy?
    private var keepAliveAt = Date.distantPast
    private var disconnect: Date?
    var waiting: [String: Int64] = [:]
    var retryAfter: [String: Int64] = [:]
    let receiptWindow = AppleDirectReceiptWindow()
    var onOutgoing: () -> Void = {}
    var outgoing: InternetSignal? { didSet { if outgoing != nil { onOutgoing() } } }
    var onOpen: () -> Void = {}
    var onClose: () -> Void = {}
    var onFrame: (InternetFrame) -> Void = { _ in }
    var onAttachment: (CloudPacket) -> Void = { _ in }
    var remoteAttachments = false
    var openedAt: Date?
    var attachmentSending: String?
    var attachmentTask: Task<Void, Never>?
    var attachmentReady = false
    var attachmentDelivered = false
    var pendingDiskReceipt: String?
    var pendingCallSignals = Set<String>()
    var diskReceiptConfirmed = false
    private var incoming: (start: AttachmentStart, data: Data, expires: Date)?
    private var receivingDecode = false
    var receivingAttachment: Bool {
        if let incoming, incoming.expires <= .now {
            IncomingAttachmentTransfers.shared.end(chat: peer.id, token: incoming.start.event)
            self.incoming = nil
        }
        return incoming != nil || receivingDecode
    }
    var canTransferAttachments: Bool {
        confirmedDirect && remoteAttachments
    }

    init(id: String, peer: Invitation, crypto: CloudCrypto, store: ChatStore, nonce: String, initiator: Bool) {
        self.id = id
        self.peer = peer
        self.crypto = crypto
        self.store = store
        self.nonce = nonce
        self.initiator = initiator
    }

    var isOpen: Bool { channel?.readyState == .open }
    var onRoute: (Bool) -> Void = { _ in }
    private var selectedDirect = false { didSet { if oldValue != selectedDirect { onRoute(selectedDirect) } } }
    private var samplingRoute = false
    private var lastSample: TimeInterval = -.infinity
    var confirmedDirect: Bool {
        isOpen && selectedDirect && (connection?.iceConnectionState == .connected || connection?.iceConnectionState == .completed)
    }
    func sampleRoute() {
        guard isOpen, let connection, [.connected, .completed].contains(connection.iceConnectionState) else { selectedDirect = false; return }
        let now = ProcessInfo.processInfo.systemUptime
        guard !samplingRoute, now - lastSample >= 2 else { return }
        samplingRoute = true
        lastSample = now
        connection.statistics { [weak self] report in
            Task { @MainActor in
                guard let self, self.connection === connection else { return }
                self.samplingRoute = false
                let stats = report.statistics
                let pair = stats.values.lazy.compactMap { stat -> RTCStatistics? in
                    guard stat.type == "transport", let id = stat.values["selectedCandidatePairId"] as? String else { return nil }
                    return stats[id]
                }.first
                guard self.isOpen, let pair, let endpoints = CallICEEndpoints(pair: pair, statistics: stats),
                      ["host", "srflx", "prflx"].contains(endpoints.local.type),
                      ["host", "srflx", "prflx"].contains(endpoints.remote.type) else { self.selectedDirect = false; return }
                self.selectedDirect = true
                if let seconds = (pair.values["currentRoundTripTime"] as? NSNumber)?.doubleValue {
                    DirectRouteArbiter.shared.sample(self.peer.id, route: .webRTC, rtt: seconds * 1000)
                }
            }
        }
    }

    func start(factory: RTCPeerConnectionFactory) throws {
        let configuration = RTCConfiguration()
        configuration.sdpSemantics = .unifiedPlan
        configuration.iceServers = [RTCIceServer(urlStrings: STUNDiagnostics.shared.ordered())]
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let connection = factory.peerConnection(with: configuration, constraints: constraints, delegate: self) else {
            throw ImportError.invalid
        }
        self.connection = connection
        let config = RTCDataChannelConfiguration()
        config.isNegotiated = true
        config.channelId = 4
        guard let channel = connection.dataChannel(forLabel: "submarine-control", configuration: config) else {
            connection.close()
            throw ImportError.invalid
        }
        self.channel = channel
        channel.delegate = self
    }

    func expired(at now: Date) -> Bool {
        if disconnect.map({ now.timeIntervalSince($0) > 12 }) == true { return true }
        if !isOpen { return now.timeIntervalSince(activity) > 90 }
        return chatIdle.expired(at: now, localOpen: localOpen, remoteOpen: remoteOpen,
                                local: .local, remote: remotePolicy)
    }

    func setFocus(_ open: Bool) {
        localOpen = open
        if isOpen { announceFocus() }
    }

    func acceptFocus(_ frame: InternetFrame) {
        if let policy = frame.chatIdlePolicy { remotePolicy = policy.normalized }
        if let open = frame.chatOpen { remoteOpen = open }
        if frame.event != nil || frame.call != nil { chatIdle.activity(at: .now) }
        if expired(at: .now) { onClose() }
    }

    func announceFocus() {
        let policy = DirectChatIdlePolicy.local
        if send(.init(session: id, chatOpen: localOpen, chatIdlePolicy: policy)) {
            announcedPolicy = policy
            keepAliveAt = .now
        }
    }

    func keepAlive() {
        _ = receivingAttachment
        let interval: TimeInterval = localOpen || remoteOpen ? 10 : 45
        if isOpen, Date.now.timeIntervalSince(keepAliveAt) >= interval || announcedPolicy != .local { announceFocus() }
    }

    func describe() {
        guard let connection else { return }
        negotiation = Task {
            do {
                let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
                let sdp = try await (initiator ? connection.offer(for: constraints) : connection.answer(for: constraints))
                try await connection.setLocalDescription(sdp)
                if connection.iceGatheringState != .complete { try await Task.sleep(for: .seconds(3)) }
                try Task.checkCancellation()
                let signal = InternetSignal(session: id, offer: initiator,
                                            createdAt: Int64(Date().timeIntervalSince1970 * 1000),
                                            sdp: connection.localDescription?.sdp ?? sdp.sdp, readinessNonce: nonce)
                guard signal.valid(at: .now) else { onClose(); return }
                outgoing = signal
            } catch is CancellationError {} catch { onClose() }
        }
    }

    func accept(_ signal: InternetSignal) {
        guard !remoteStarted, let connection else { return }
        remoteStarted = true
        negotiation = Task {
            do {
                try await connection.setRemoteDescription(.init(type: signal.offer ? .offer : .answer, sdp: signal.sdp))
                try Task.checkCancellation()
                if signal.offer { describe() }
            } catch is CancellationError {} catch { onClose() }
        }
    }

    func send(_ frame: InternetFrame) -> Bool {
        guard let channel, isOpen, channel.bufferedAmount < 128 * 1024,
              let data = try? JSONEncoder().encode(frame), data.count <= 30_000,
              let ciphertext = try? crypto.seal(data, to: peer),
              let payload = try? JSONEncoder().encode(Sealed(sealed: ciphertext.base64EncodedString())) else { return false }
        if channel.sendData(RTCDataBuffer(data: payload, isBinary: false)) {
            activity = .now
            if frame.event != nil || frame.call != nil { chatIdle.activity(at: activity) }
            return true
        }
        return false
    }

    func sendCallSignal(_ signal: CallSignal) async -> Bool {
        guard isOpen, pendingCallSignals.insert(signal.id).inserted else { return false }
        defer { pendingCallSignals.remove(signal.id) }
        guard send(.init(session: id, call: signal)) else { return false }
        let deadline = Date.now.addingTimeInterval(1.5)
        while !Task.isCancelled, isOpen, pendingCallSignals.contains(signal.id), Date.now < deadline {
            try? await Task.sleep(for: .milliseconds(25))
        }
        return !pendingCallSignals.contains(signal.id)
    }

    func sendDiskReceipts(_ ids: [String]) async -> Bool {
        guard canTransferAttachments, (1...48).contains(ids.count), pendingDiskReceipt == nil else { return false }
        let nonce = ChatEvent.identifier()
        pendingDiskReceipt = nonce
        diskReceiptConfirmed = false
        defer { pendingDiskReceipt = nil }
        guard send(.init(session: id, diskReceipts: .init(nonce: nonce, events: ids))) else { return false }
        let deadline = Date.now.addingTimeInterval(1.5)
        while !Task.isCancelled, isOpen, !diskReceiptConfirmed, Date.now < deadline {
            try? await Task.sleep(for: .milliseconds(30))
        }
        return diskReceiptConfirmed
    }

    func sendAttachment(_ event: ChatEvent) async -> Bool {
        guard canTransferAttachments, let file = try? await store.attachmentForPreview(eventID: event.id) else { return false }
        let packet = CloudPacket(name: UserDefaults.standard.string(forKey: "profileName") ?? "Submarine", event: event, attachment: file)
        guard let envelope = try? await Task.detached(priority: .utility, operation: { [crypto, peer] in
            try crypto.seal(JSONEncoder().encode(packet), to: peer)
        }).value, (1...CloudCrypto.maxEnvelope).contains(envelope.count), canTransferAttachments, !Task.isCancelled else { return false }
        attachmentReady = false
        attachmentDelivered = false
        receiptWindow.record(id: event.id, now: directTime)
        guard send(.init(session: id, attachmentStart: .init(event: event.id, size: envelope.count, album: !event.albumId.isEmpty || event.meshWire?.albumPart(file: event.attachment) != nil ? true : nil))) else { return false }
        let readyDeadline = Date.now.addingTimeInterval(2)
        let deadline = Date.now.addingTimeInterval(45)
        while !Task.isCancelled, canTransferAttachments, !attachmentReady, !attachmentDelivered, Date.now < readyDeadline {
            try? await Task.sleep(for: .milliseconds(20))
        }
        if attachmentDelivered { return true }
        guard attachmentReady else { return false }
        var offset = 0
        while offset < envelope.count {
            guard !Task.isCancelled, canTransferAttachments, Date.now < deadline, let channel,
                  (try? store.pendingOutgoing(event.id, peer: peer.id)) == true else { return false }
            while channel.bufferedAmount >= 128 * 1024, Date.now < deadline, !Task.isCancelled, canTransferAttachments {
                try? await Task.sleep(for: .milliseconds(12))
            }
            guard !Task.isCancelled, Date.now < deadline, canTransferAttachments else { return false }
            let end = min(envelope.count, offset + 16 * 1024)
            let part = AttachmentPart(attachment: event.id, session: id, offset: offset,
                                      part: envelope[offset..<end].base64EncodedString())
            guard let data = try? JSONEncoder().encode(part), channel.sendData(RTCDataBuffer(data: data, isBinary: false)) else { return false }
            activity = .now
            chatIdle.activity(at: activity)
            offset = end
            await Task.yield()
        }
        while !Task.isCancelled, canTransferAttachments, !attachmentDelivered, Date.now < deadline {
            try? await Task.sleep(for: .milliseconds(25))
        }
        return attachmentDelivered
    }

    func startReceiving(_ start: AttachmentStart) {
        guard canTransferAttachments, !receivingAttachment,
              let decision = try? store.directAttachmentStart(peer: peer.id, eventID: start.event, size: start.size) else { return }
        switch decision {
        case .reject: return
        case .alreadyStored:
            _ = send(.init(session: id, receipt: start.event))
            return
        case .receive: break
        }
        incoming = (start, Data(), .now.addingTimeInterval(45))
        if start.album != true {
            IncomingAttachmentTransfers.shared.beginVerified(chat: peer.id, token: start.event)
        }
        if !send(.init(session: id, attachmentReady: start.event)) {
            incoming = nil
            IncomingAttachmentTransfers.shared.end(chat: peer.id, token: start.event)
        }
    }

    func receivePart(_ part: AttachmentPart) {
        guard var stream = incoming, part.session == id, part.attachment == stream.start.event else { return }
        incoming = nil
        guard stream.expires > .now, part.offset == stream.data.count, part.part.utf8.count <= 21_856,
              let data = Data(base64Encoded: part.part), (1...16 * 1024).contains(data.count),
              data.count <= stream.start.size - stream.data.count else {
            IncomingAttachmentTransfers.shared.end(chat: peer.id, token: stream.start.event)
            return
        }
        stream.data.append(data)
        IncomingAttachmentTransfers.shared.progress(chat: peer.id, token: stream.start.event,
            fraction: Double(stream.data.count) / Double(stream.start.size))
        activity = .now
        chatIdle.activity(at: activity)
        guard stream.data.count == stream.start.size else {
            incoming = stream
            return
        }
        let complete = stream
        receivingDecode = true
        Task { [weak self] in
            guard let self else { return }
            defer {
                self.receivingDecode = false
                IncomingAttachmentTransfers.shared.end(chat: self.peer.id, token: complete.start.event)
            }
            let packet = try? await Task.detached(priority: .utility) { [crypto, peer] in
                try JSONDecoder().decode(CloudPacket.self, from: crypto.open(complete.data, from: peer))
            }.value
            guard self.isOpen, let packet, packet.version == 1, packet.call == nil, let event = packet.event,
                  event.id == complete.start.event, event.origin == self.peer.id, event.attachment != nil,
                  ["MESSAGE", "EDIT"].contains(event.kind),
                  (try? event.validate(from: self.peer.id, to: self.crypto.id)) != nil else { return }
            self.onAttachment(packet)
        }
    }

    func close() {
        negotiation?.cancel()
        attachmentTask?.cancel()
        if let incoming { IncomingAttachmentTransfers.shared.end(chat: peer.id, token: incoming.start.event) }
        incoming = nil
        channel?.delegate = nil
        channel?.close()
        channel = nil
        connection?.delegate = nil
        connection?.close()
        connection = nil
    }
}

extension DirectSession: RTCPeerConnectionDelegate, RTCDataChannelDelegate {
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    nonisolated func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        Task { @MainActor in
            guard connection === peerConnection else { return }
            switch newState {
            case .closed, .failed: onClose()
            case .connected, .completed: disconnect = nil
            case .disconnected: disconnect = .now
            default: break
            }
        }
    }

    nonisolated func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        Task { @MainActor in
            guard channel === dataChannel else { return }
            if dataChannel.readyState == .open {
                activity = .now
                chatIdle = DirectChatIdleWindow(connectedAt: activity)
                onOpen()
            }
            if dataChannel.readyState == .closed { onClose() }
        }
    }

    nonisolated func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        guard !buffer.isBinary, (1...65_536).contains(buffer.data.count) else { return }
        let data = buffer.data
        Task { @MainActor in
            guard channel === dataChannel else { return }
            if let part = try? JSONDecoder().decode(AttachmentPart.self, from: data) {
                receivePart(part)
                return
            }
            guard let sealed = try? JSONDecoder().decode(Sealed.self, from: data).sealed,
                  sealed.utf8.count <= 48_000, let ciphertext = Data(base64Encoded: sealed),
                  let plaintext = try? crypto.open(ciphertext, from: peer), plaintext.count <= 30_000,
                  let frame = try? JSONDecoder().decode(InternetFrame.self, from: plaintext),
                  frame.session == id else { return }
            activity = .now
            onFrame(frame)
        }
    }
}
