import CryptoKit
import Foundation
import Darwin
import SwiftUI
import UIKit
#if canImport(SubmarineYgg)
import SubmarineYgg
#endif

// Personal Yggdrasil traffic uses the same signed and encrypted packets, IDs and store as Disk.
@MainActor
final class YggMessages: ObservableObject {
    enum Priority: String, CaseIterable, Identifiable {
        case auto = "AUTO", webRTC = "WEBRTC", yggdrasil = "YGGDRASIL"
        var id: String { rawValue }
        var label: String {
            switch self {
            case .auto: "Авто"
            case .webRTC: "Сначала WebRTC"
            case .yggdrasil: "Сначала Yggdrasil"
            }
        }
    }

    static let shared = YggMessages()
    static let capabilityFile = "capabilities-yggdrasil.bin"
    static var enabled: Bool { YggPeerProbe.available && (UserDefaults.standard.object(forKey: "yggdrasilEnabled") as? Bool ?? true) }
    static var priority: Priority { Priority(rawValue: UserDefaults.standard.string(forKey: "directMessagePriority") ?? "AUTO") ?? .auto }

    @Published private(set) var nodeReady = false
    @Published private(set) var activePeers = Set<String>()
    @Published private(set) var sending = Set<String>()
    private var nodeAddress: String?
    private var runningPeers = ""
    private var stopping = false
    private var runningIdentity: String?
    private var retainedMediaCall: String?
    private var focusedPeer: String?
    @Published private(set) var probing = Set<String>()
    private var probeRetry: [String: Date] = [:]
    private var lastQualitySample: [String: TimeInterval] = [:]
    private var probeFailures: [String: Int] = [:]
    private var desiredUntil: [String: Date] = [:]
    @Published private(set) var outboundPeers = Set<String>()
    private var contacts: [String: Invitation] = [:]
    private var groupScopes: [String: Set<String>] = [:]
    private var crypto: CloudCrypto?
    private weak var store: ChatStore?
    private var generation = UUID()
    private var endpoints: [String: Endpoint] = [:]
    private var retryAt: [String: Date] = [:]
    private var advertised: [String: Date] = [:]
    private var readAt: [String: Date] = [:]
    private var lastActivity: [String: Date] = [:]
    private var localTyping: [String: Date] = [:]
    private var remoteTyping: [String: Date] = [:]
    private var transfers: [String: Transfer] = [:]
    var onChange: () -> Void = {}
    var onMessage: (String, ChatEvent) -> Void = { _, _ in }
    var onCall: (Invitation, CallSignal) -> Bool = { _, _ in false }
    var onRTCControl: (YggRtcControl, Invitation, CloudCrypto, ChatStore) -> Bool = { _, _, _, _ in false }

    private struct Endpoint {
        let key: Data
        let until: Date
        let attachments: Bool
    }
    private struct Transfer {
        let started: Date
        let peer: String
        let task: Task<Void, Never>
    }

    func configure(crypto: CloudCrypto, store: ChatStore, contacts peers: [Invitation], groupScopes: [String: Set<String>] = [:]) {
        guard Self.enabled else { suspendIfIdle(); return }
        guard UIApplication.shared.applicationState == .active || nodeAddress != nil else { return }
        guard !stopping else { return }
        let bootstrap = YggPeerProbe.orderedPeers.joined(separator: "\n")
        if nodeAddress != nil, runningPeers != bootstrap || runningIdentity != crypto.id {
            if runningIdentity != crypto.id || retainedMediaCall == nil { stop() }
            return
        }
        self.crypto = crypto
        self.store = store
        let next = Dictionary(uniqueKeysWithValues: peers.map { ($0.id, $0) })
        let changed = Set(next.keys) != Set(contacts.keys)
        contacts = next
        self.groupScopes = groupScopes
        endpoints = endpoints.filter { contacts[$0.key] != nil && $0.value.until > .now }
        lastActivity = lastActivity.filter { contacts[$0.key] != nil && Date.now.timeIntervalSince($0.value) < 75 }
#if canImport(SubmarineYgg)
        if nodeAddress == nil {
            guard let seed = try? ProfileKey.loadOrCreate("yggdrasil-ed25519-v1", make: { Curve25519.Signing.PrivateKey().rawRepresentation }), seed.count == 32 else { return }
            let gate = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            let privateKey = crypto.signing.derRepresentation
            let allowed = contacts.keys.sorted().joined(separator: "\n")
            var publicKey = Data(count: 32)
            let started = seed.withUnsafeBytes { seedBytes in
              privateKey.withUnsafeBytes { keyBytes in
                gate.withUnsafeBytes { gateBytes in
                  publicKey.withUnsafeMutableBytes { output in
                    bootstrap.withCString { bootstrapText in
                      "".withCString { warm in
                        allowed.withCString { allowedText in
                            submarine_ygg_start_transport(seedBytes.bindMemory(to: UInt8.self).baseAddress,
                                keyBytes.bindMemory(to: UInt8.self).baseAddress, privateKey.count,
                                bootstrapText, gateBytes.bindMemory(to: UInt8.self).baseAddress, warm, allowedText,
                                Self.receiveCallback, output.bindMemory(to: UInt8.self).baseAddress)
                        }
                      }
                    }
                  }
                }
              }
            }
            guard started else { return }
            nodeAddress = "key:" + publicKey.map { String(format: "%02x", $0) }.joined()
            runningPeers = bootstrap
            runningIdentity = crypto.id
        } else if changed {
            contacts.keys.sorted().joined(separator: "\n").withCString { submarine_ygg_set_contacts($0) }
        }
        updateNativeFocus()
        let ready = submarine_ygg_connected()
        if ready != nodeReady { nodeReady = ready }
        let routes = ready ? Set(contacts.keys.filter { peer in
            guard let fingerprint = Self.hex(peer) else { return false }
            return fingerprint.withUnsafeBytes { submarine_ygg_peer_active($0.bindMemory(to: UInt8.self).baseAddress) }
        }) : []
        if routes != activePeers { activePeers = routes }
        var outbound = Set<String>()
        for peer in contacts.keys {
            guard let fingerprint = Self.hex(peer) else { continue }
            var target = Data(count: 32)
            let learned = fingerprint.withUnsafeBytes { source in
                target.withUnsafeMutableBytes { destination in
                    submarine_ygg_peer_target(source.bindMemory(to: UInt8.self).baseAddress,
                                              destination.bindMemory(to: UInt8.self).baseAddress)
                }
            }
            if learned {
                let changed = endpoints[peer]?.key != target
                endpoints[peer] = Endpoint(key: target, until: .now.addingTimeInterval(900),
                                           attachments: endpoints[peer]?.attachments ?? false)
                if changed {
                    retryAt[peer] = nil
                    probeRetry[peer] = nil
                }
                if routes.contains(peer), desiredUntil[peer] == nil {
                    desiredUntil[peer] = .now.addingTimeInterval(Double(DirectChatIdlePolicy.local.closedMinutes) * 60)
                }
            }
            var rtt: UInt64 = 0, age: UInt64 = 0
            if fingerprint.withUnsafeBytes({ submarine_ygg_peer_quality($0.bindMemory(to: UInt8.self).baseAddress, &rtt, &age) }) {
                let measured = ProcessInfo.processInfo.systemUptime - Double(age) / 1000
                if measured - (lastQualitySample[peer] ?? -.infinity) > 0.1 {
                    lastQualitySample[peer] = measured
                    DirectRouteArbiter.shared.sample(peer, route: .yggdrasil, rtt: Double(rtt), measuredAt: measured)
                }
            }
            if fingerprint.withUnsafeBytes({ submarine_ygg_peer_outbound_ready($0.bindMemory(to: UInt8.self).baseAddress) }) || (outboundPeers.contains(peer) && transfers.values.contains { $0.peer == peer }) {
                outbound.insert(peer)
            }
        }
        if outbound != outboundPeers { outboundPeers = outbound }
        maybeConnectFocused()
#endif
    }

    func setTyping(_ peer: String, active: Bool) {
        localTyping[peer] = active ? .now.addingTimeInterval(5) : nil
#if canImport(SubmarineYgg)
        guard let fingerprint = Self.hex(peer) else { return }
        fingerprint.withUnsafeBytes { submarine_ygg_set_typing($0.bindMemory(to: UInt8.self).baseAddress, active) }
#endif
    }

    func isTyping(_ peer: String) -> Bool {
#if canImport(SubmarineYgg)
        guard let fingerprint = Self.hex(peer) else { return false }
        return remoteTyping[peer, default: .distantPast] > .now || fingerprint.withUnsafeBytes { submarine_ygg_peer_typing($0.bindMemory(to: UInt8.self).baseAddress) }
#else
        return false
#endif
    }

    func setFocus(_ peer: String?) {
        if focusedPeer != peer {
            if let previous = focusedPeer {
                desiredUntil[previous] = min(desiredUntil[previous] ?? .now,
                                             .now.addingTimeInterval(Double(DirectChatIdlePolicy.local.closedMinutes) * 60))
            }
            focusedPeer = peer
            if let peer, UserDefaults.standard.bool(forKey: "directProbeOnOpen") {
                wantRoute(peer)
            }
        }
        updateNativeFocus()
        maybeConnectFocused()
    }

    private func updateNativeFocus() {
#if canImport(SubmarineYgg)
        let policy = DirectChatIdlePolicy.local
        (focusedPeer ?? "").withCString { submarine_ygg_set_idle($0, UInt8(policy.closedMinutes), UInt8(policy.openMinutes)) }
#endif
    }

    private func wantRoute(_ peer: String) {
        desiredUntil[peer] = .now.addingTimeInterval(Double(DirectChatIdlePolicy.local.openMinutes) * 60)
    }

    private func maybeConnectFocused() {
#if canImport(SubmarineYgg)
        guard Self.enabled, nodeReady, probing.count < 2 else { return }
        let now = Date.now
        let eligible = desiredUntil.keys.filter { peer in
            desiredUntil[peer, default: .distantPast] > now && !outboundPeers.contains(peer)
                && !probing.contains(peer) && probeRetry[peer, default: .distantPast] <= now
                && (endpoints[peer]?.until ?? .distantPast) > now
        }.sorted { ($0 == focusedPeer ? 0 : 1, $0) < ($1 == focusedPeer ? 0 : 1, $1) }
        guard let peer = eligible.first, let endpoint = endpoints[peer], let recipient = Self.hex(peer) else { return }
        probing.insert(peer)
        let generation = self.generation
        Task { [weak self] in
            let result = await Task.detached(priority: .utility) {
                endpoint.key.withUnsafeBytes { target in
                    recipient.withUnsafeBytes { fingerprint in
                        submarine_ygg_connect_peer(target.bindMemory(to: UInt8.self).baseAddress,
                            fingerprint.bindMemory(to: UInt8.self).baseAddress)
                    }
                }
            }.value
            guard let self, self.generation == generation else { return }
            self.probing.remove(peer)
            if result {
                self.outboundPeers.insert(peer)
                self.probeFailures[peer] = nil
                self.probeRetry[peer] = nil
                self.markActive(peer)
            } else {
                let failures = min(5, self.probeFailures[peer, default: 0] + 1)
                self.probeFailures[peer] = failures
                self.probeRetry[peer] = .now.addingTimeInterval(min(20, pow(2, Double(failures - 1))))
            }
        }
#endif
    }

    func reserveCallMedia(_ id: String) -> String? {
        guard Self.enabled, nodeReady, let nodeAddress, retainedMediaCall == nil || retainedMediaCall == id else { return nil }
        retainedMediaCall = id
        return nodeAddress
    }

    func releaseCallMedia(_ id: String) {
        guard retainedMediaCall == id else { return }
        retainedMediaCall = nil
        if UIApplication.shared.applicationState != .active { stop() }
    }

    func suspendIfIdle() {
        if retainedMediaCall == nil { stop() }
    }

    func suspendForBackground() {
        guard retainedMediaCall == nil else { return }
        let desired = desiredUntil.filter { $0.value > .now }
        let knownEndpoints = endpoints.filter { $0.value.until > .now }
        stop()
        desiredUntil = desired
        endpoints = knownEndpoints
        focusedPeer = nil
    }

    func stop() {
        retainedMediaCall = nil
        probing.removeAll()
        probeRetry.removeAll()
        lastQualitySample.removeAll()
        probeFailures.removeAll()
        desiredUntil.removeAll()
        outboundPeers.removeAll()
        guard nodeAddress != nil || !transfers.isEmpty || !contacts.isEmpty else { return }
        generation = UUID()
        for (id, transfer) in transfers { DirectRouteArbiter.shared.release(id, route: .yggdrasil); transfer.task.cancel() }
        transfers.removeAll()
        sending.removeAll()
        contacts.removeAll()
        groupScopes.removeAll()
        endpoints.removeAll()
        retryAt.removeAll()
        advertised.removeAll()
        readAt.removeAll()
        lastActivity.removeAll()
        localTyping.removeAll()
        remoteTyping.removeAll()
        activePeers.removeAll()
        nodeAddress = nil
        nodeReady = false
        crypto = nil
        store = nil
#if canImport(SubmarineYgg)
        // Shutting down the native runtime can wait up to two seconds.
        stopping = true
        DispatchQueue.global(qos: .utility).async {
            submarine_ygg_stop()
            Task { @MainActor in YggMessages.shared.stopping = false }
        }
#endif
    }

    func exchangeCapability(peer: Invitation, files: Set<String>, read: () async throws -> CloudPayload,
                            write: (CloudPayload) async throws -> Void) async {
        guard Self.enabled, contacts[peer.id] != nil else { return }
        let now = Date()
        if files.contains(Self.capabilityFile), now >= (readAt[peer.id] ?? .distantPast) {
            readAt[peer.id] = now.addingTimeInterval(30)
            if let packet = try? await read().packet, let value = packet.data,
               packet.name.isEmpty, packet.event == nil, packet.call == nil {
                observe(value, attachments: packet.status == "attachments-v1", peer: peer.id)
            }
        }
        guard let address = nodeAddress, nodeReady, now >= (advertised[peer.id] ?? .distantPast) else { return }
        do {
            let data = "\(address)|\(Int64(now.timeIntervalSince1970 * 1000))"
            try await write(.init(packet: CloudPacket(yggAdvertisement: data, attachments: groupScopes[peer.id] == nil)))
            advertised[peer.id] = now.addingTimeInterval(300)
        } catch { advertised[peer.id] = now.addingTimeInterval(30) }
    }

    private func observe(_ value: String, attachments: Bool, peer: String) {
        let parts = value.split(separator: "|", omittingEmptySubsequences: false)
        guard parts.count == 2, parts[0].hasPrefix("key:"), let published = Int64(parts[1]),
              let key = Self.hex(String(parts[0].dropFirst(4))), key.count == 32 else { return }
        let age = Date.now.timeIntervalSince1970 - Double(published) / 1000
        guard age >= -60, age < 900 else { return }
        if endpoints[peer]?.key != key { retryAt[peer] = nil; probeRetry[peer] = nil }
        endpoints[peer] = Endpoint(key: key, until: .now.addingTimeInterval(900 - max(age, 0)), attachments: attachments)
        maybeConnectFocused()
    }

    func canSendAttachment(to peer: String) -> Bool {
        Self.enabled && nodeReady && groupScopes[peer] == nil && endpoints[peer]?.attachments == true && (endpoints[peer]?.until ?? .distantPast) > .now
    }

    func attachmentState(eventID: String, peer: String) -> DirectAttachmentState {
        if transfers[eventID] != nil { return .inFlight }
        guard canSendAttachment(to: peer), outboundPeers.contains(peer) else { return .unavailable }
        if Date.now < (retryAt[peer] ?? .distantPast) { return .failed }
        return transfers.count >= 2 ? .busy : .ready
    }

    func dispatch(_ event: ChatEvent, to peer: Invitation) -> Bool {
#if canImport(SubmarineYgg)
        guard Self.enabled, nodeReady, let endpoint = endpoints[peer.id], endpoint.until > .now,
              contacts[peer.id] != nil, let crypto, let store, event.origin == crypto.id, event.chatId == peer.id,
              eligible(event, endpoint: endpoint, peer: peer.id), let fingerprint = Self.hex(peer.id) else { return false }
        wantRoute(peer.id)
        if let transfer = transfers[event.id] { return Date.now.timeIntervalSince(transfer.started) < (event.attachment == nil ? 3 : 45) }
        guard outboundPeers.contains(peer.id), transfers.count < 2, !transfers.values.contains(where: { $0.peer == peer.id }), !probing.contains(peer.id), Date.now >= (retryAt[peer.id] ?? .distantPast),
              DirectRouteArbiter.shared.acquire(peer: peer.id, event: event.id, route: .yggdrasil, timeout: event.attachment == nil ? 25 : 50) else { return false }
        let generation = self.generation
        let task = Task { [weak self, weak store] in
            guard let self, let store else { return }
            defer {
                DirectRouteArbiter.shared.release(event.id, route: .yggdrasil)
                if generation == self.generation {
                    self.transfers[event.id] = nil
                    self.sending.remove(event.id)
                }
            }
            do {
                guard try store.pendingOutgoing(event.id, peer: peer.id) else { return }
                let attachment = event.attachment == nil ? nil : try await store.attachmentForPreview(eventID: event.id)
                guard event.attachment == nil || attachment != nil else { return }
                var packet = CloudPacket(name: UserDefaults.standard.string(forKey: "profileName") ?? "Submarine",
                                         event: event, attachment: attachment)
                packet.yggEndpoint = self.nodeAddress
                packet.typing = self.localTyping[peer.id, default: .distantPast] > .now
                let envelope = try await Task.detached(priority: .utility) { try crypto.seal(JSONEncoder().encode(packet), to: peer) }.value
                guard !Task.isCancelled, generation == self.generation, try store.pendingOutgoing(event.id, peer: peer.id) else { return }
                let result = await withCheckedContinuation { continuation in
                    DispatchQueue.global(qos: .utility).async {
                        let delivered = endpoint.key.withUnsafeBytes { target in
                            fingerprint.withUnsafeBytes { recipient in
                                envelope.withUnsafeBytes { data in
                                    event.id.withCString { id in
                                        submarine_ygg_send_message(target.bindMemory(to: UInt8.self).baseAddress,
                                            recipient.bindMemory(to: UInt8.self).baseAddress,
                                            data.bindMemory(to: UInt8.self).baseAddress, envelope.count, id)
                                    }
                                }
                            }
                        }
                        continuation.resume(returning: delivered)
                    }
                }
                guard generation == self.generation, Self.enabled, !Task.isCancelled else { return }
                if result {
                    try store.importPacket(.init(ack: event.id), peer: peer.id, own: crypto.id, marker: nil, route: "yggdrasil")
                    self.markActive(peer.id)
                    self.wantRoute(peer.id)
                    self.onChange()
                } else { self.retryAt[peer.id] = .now.addingTimeInterval(3); DirectRouteArbiter.shared.failed(peer.id, route: .yggdrasil) }
            } catch { self.retryAt[peer.id] = .now.addingTimeInterval(3) }
        }
        transfers[event.id] = Transfer(started: .now, peer: peer.id, task: task)
        sending.insert(event.id)
        return true
#else
        return false
#endif
    }

    func sendRTCControl(_ control: YggRtcControl, to peer: Invitation) async -> Bool {
        guard activePeers.contains(peer.id), outboundPeers.contains(peer.id), groupScopes[peer.id] == nil,
              let id = control.id, let packet = try? control.packet() else { return false }
        return await transmitControl(packet, id: id, to: peer)
    }

    func sendCall(_ signal: CallSignal, to peer: Invitation, name: String, status: String) async -> Bool {
        guard signal.isValid(at: .now) else { return false }
        return await transmitControl(CloudPacket(name: name, status: status, call: signal), id: signal.id, to: peer)
    }

    func sendDiskReceipts(_ ids: [String], to peer: Invitation, name: String) async -> Bool {
        guard (1...48).contains(ids.count), Set(ids).count == ids.count, ids.allSatisfy(ChatEvent.validID),
              activePeers.contains(peer.id) else { return false }
        let nonce = ChatEvent.identifier()
        let packet = CloudPacket(name: name, controlData: "disk-receipts:\(nonce):\(ids.joined(separator: ","))")
        var result: Bool?
        Task { @MainActor in result = await transmitControl(packet, id: nonce, to: peer) }
        let deadline = Date.now.addingTimeInterval(1.5)
        while result == nil, !Task.isCancelled, Date.now < deadline { try? await Task.sleep(for: .milliseconds(50)) }
        return result == true
    }

    private func transmitControl(_ packet: CloudPacket, id: String, to peer: Invitation) async -> Bool {
#if canImport(SubmarineYgg)
        guard Self.enabled, nodeReady, groupScopes[peer.id] == nil, contacts[peer.id] != nil,
              let endpoint = endpoints[peer.id], endpoint.until > .now, let fingerprint = Self.hex(peer.id), let crypto else { return false }
        let generation = self.generation
        var packet = packet
        packet.yggEndpoint = nodeAddress
        let result = await Task.detached(priority: .userInitiated) {
            guard let envelope = try? crypto.seal(JSONEncoder().encode(packet), to: peer), envelope.count <= 65_536 else { return false }
            return endpoint.key.withUnsafeBytes { target in
                fingerprint.withUnsafeBytes { recipient in
                    envelope.withUnsafeBytes { data in
                        id.withCString { identifier in
                            submarine_ygg_send_message(target.bindMemory(to: UInt8.self).baseAddress,
                                recipient.bindMemory(to: UInt8.self).baseAddress,
                                data.bindMemory(to: UInt8.self).baseAddress, envelope.count, identifier)
                        }
                    }
                }
            }
        }.value
        guard generation == self.generation else { return false }
        if result { markActive(peer.id) }
        return result
#else
        return false
#endif
    }

    private func eligible(_ event: ChatEvent, endpoint: Endpoint, peer: String) -> Bool {
        if event.kind == "GROUP" {
            if let relay = event.relayInvitationWire { return groupScopes[peer].map { $0.contains(relay.group) } ?? true }
            guard event.attachment == nil, let mesh = event.meshWire, let crypto, let store,
                  groupScopes[peer].map({ $0.contains(mesh.group) }) ?? true else { return false }
            return (try? store.canUseGroupMesh(mesh.group, peer: peer, own: crypto.id)) == true
        }
        guard groupScopes[peer] == nil, event.callHistory == nil,
              !event.text.hasPrefix("Приглашение в группу · ") else { return false }
        if event.attachment != nil { return endpoint.attachments && ["MESSAGE", "EDIT"].contains(event.kind) }
        return true
    }

    private func markActive(_ peer: String) {
        lastActivity[peer] = .now
        retryAt[peer] = nil
        activePeers.insert(peer)
    }

#if canImport(SubmarineYgg)
    nonisolated private static let receiveCallback: SubmarineYggReceive = { request, fingerprint, bytes, count in
        guard let fingerprint, count <= CloudCrypto.maxEnvelope else { return }
        let peer = Data(bytes: fingerprint, count: 32).map { String(format: "%02x", $0) }.joined()
        let token = "ygg/\(request)"
        guard let bytes else {
            Task { @MainActor in
                let transport = YggMessages.shared
                guard transport.contacts[peer] != nil, transport.groupScopes[peer] == nil else { return }
                if count > 65_536 { IncomingAttachmentTransfers.shared.begin(chat: peer, token: token) }
                else { IncomingAttachmentTransfers.shared.end(chat: peer, token: token) }
            }
            return
        }
        guard count > 0 else { return }
        let envelope = Data(bytes: bytes, count: count)
        Task { @MainActor in await YggMessages.shared.receive(request: request, peerID: peer, envelope: envelope) }
    }

    private func receive(request: UInt64, peerID: String, envelope: Data) async {
        guard Self.enabled, let peer = contacts[peerID], let crypto, let store else { return }
        let generation = self.generation
        let token = "ygg/\(request)"
        let possibleAttachment = envelope.count > 65_536 && groupScopes[peerID] == nil
        if possibleAttachment { IncomingAttachmentTransfers.shared.begin(chat: peerID, token: token) }
        defer { if possibleAttachment { IncomingAttachmentTransfers.shared.end(chat: peerID, token: token) } }
        do {
            let packet = try await Task.detached(priority: .utility) {
                let bytes = try crypto.open(envelope, from: peer)
                return try JSONDecoder().decode(CloudPacket.self, from: bytes)
            }.value
            guard generation == self.generation, Self.enabled, contacts[peerID] != nil,
                  packet.version == 1 else { return }
            if packet.data?.hasPrefix(YggRtcControl.prefix) == true {
                guard groupScopes[peerID] == nil, let control = YggRtcControl.decode(packet), let id = control.id,
                      onRTCControl(control, peer, crypto, store) else { return }
                id.withCString { submarine_ygg_ack(request, $0) }
                markActive(peerID)
                wantRoute(peerID)
                return
            }
            guard (1...32).contains(packet.name.utf16.count), packet.status.utf16.count <= 80 else { return }
            if let typing = packet.typing { remoteTyping[peerID] = typing ? .now.addingTimeInterval(6) : nil }
            if let address = packet.yggEndpoint, address.hasPrefix("key:"), Self.hex(String(address.dropFirst(4))) != nil {
                observe("\(address)|\(Int64(Date.now.timeIntervalSince1970 * 1000))", attachments: endpoints[peerID]?.attachments ?? false, peer: peerID)
                wantRoute(peerID)
            }
            if let signal = packet.call, packet.event == nil, groupScopes[peerID] == nil, signal.isValid(at: .now), onCall(peer, signal) {
                signal.id.withCString { submarine_ygg_ack(request, $0) }
                markActive(peerID)
                return
            }
            if packet.event == nil, packet.call == nil, groupScopes[peerID] == nil,
               let value = packet.data, value.hasPrefix("disk-receipts:"), value.utf8.count <= 1900 {
                let parts = value.dropFirst("disk-receipts:".count).split(separator: ":", maxSplits: 1)
                if parts.count == 2, ChatEvent.validID(String(parts[0])),
                   try store.acknowledgeDiskReceipts(peer: peerID, ids: parts[1].split(separator: ",", omittingEmptySubsequences: false).map(String.init)) {
                    String(parts[0]).withCString { submarine_ygg_ack(request, $0) }
                    markActive(peerID)
                    onChange()
                }
                return
            }
            guard packet.call == nil, let event = packet.event, event.origin == peerID, event.callHistory == nil,
                  event.kind != "GROUP" || (event.meshWire != nil || event.relayInvitationWire != nil) && event.attachment == nil,
                  event.attachment == nil || ["MESSAGE", "EDIT"].contains(event.kind) else { return }
            let scope = groupScopes[peerID]
            if let scope { guard let wire = event.meshWire ?? event.relayInvitationWire, scope.contains(wire.group) else { return } }
            let accepted = try store.importPacket(.init(packet: packet), peer: peerID, own: crypto.id, marker: nil,
                                                  groupScope: scope, route: "yggdrasil", onMessage: { self.onMessage(peerID, $0) })
            guard accepted.contains(event.id) else { return }
            event.id.withCString { submarine_ygg_ack(request, $0) }
            markActive(peerID)
            wantRoute(peerID)
            onChange()
        } catch { }
    }
#endif

    private static func hex(_ value: String) -> Data? {
        guard value.utf8.count == 64 else { return nil }
        var result = Data(capacity: 32)
        let characters = Array(value.utf8)
        for index in stride(from: 0, to: characters.count, by: 2) {
            guard let byte = UInt8(String(decoding: characters[index...index + 1], as: UTF8.self), radix: 16) else { return nil }
            result.append(byte)
        }
        return result
    }
}

// Same SDP attribute and 16-byte call tag as the Android overlay media transport.
struct YggCallMediaCandidate: Equatable {
    let host: String
    let port: UInt16
    let mid: String?
    let line: Int32

    static func parse(_ sdp: String, mid: String?, line: Int32, localAddresses: Set<String>) -> Self? {
        let fields = sdp.split(whereSeparator: \.isWhitespace)
        guard line == 0, fields.count >= 8, fields[1] == "1", fields[2].lowercased() == "udp",
              fields[6] == "typ", fields[7] == "host", localAddresses.contains(String(fields[4])),
              let port = UInt16(fields[5]), port > 0 else { return nil }
        return .init(host: String(fields[4]), port: port, mid: mid, line: line)
    }

    var candidatePrefix: String { "candidate:yggdrasil 1 udp 255 \(host)" }
    func relaySDP(port relayPort: UInt16) -> String {
        "\(candidatePrefix) \(relayPort) typ relay raddr \(host) rport \(port)"
    }

    static func localIPv4Addresses() -> Set<String> {
        var first: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&first) == 0, let first else { return [] }
        defer { freeifaddrs(first) }
        var addresses = Set<String>()
        var current: UnsafeMutablePointer<ifaddrs>? = first
        while let cursor = current {
            let item = cursor.pointee
            current = item.ifa_next
            guard let address = item.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
                  item.ifa_flags & UInt32(IFF_UP) != 0, item.ifa_flags & UInt32(IFF_LOOPBACK) == 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                addresses.insert(String(cString: host))
            }
        }
        return addresses
    }
}

enum YggCallMedia {
    static let hint = "a=x-submarine-ygg-media:"

    static func nodeKey(_ value: String) -> Data? {
        guard value.hasPrefix("key:"), value.utf8.count == 68 else { return nil }
        let hex = Array(value.dropFirst(4).utf8)
        guard hex.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else { return nil }
        var bytes = Data(capacity: 32)
        for index in stride(from: 0, to: hex.count, by: 2) {
            guard let byte = UInt8(String(decoding: hex[index...index + 1], as: UTF8.self), radix: 16) else { return nil }
            bytes.append(byte)
        }
        return bytes
    }

    static func advertise(_ key: String, in sdp: String) -> String {
        guard nodeKey(key) != nil, let firstMedia = sdp.range(of: "\nm=", options: .literal) else { return sdp }
        return sdp.replacingOccurrences(of: "\nm=", with: "\n" + hint + key + "\r\nm=", options: .literal, range: firstMedia)
    }

    static func readHint(_ sdp: String) -> String? {
        guard let line = sdp.components(separatedBy: .newlines).first(where: { $0.hasPrefix(hint) }) else { return nil }
        let key = String(line.dropFirst(hint.count))
        return nodeKey(key) != nil ? key : nil
    }

    static func tag(_ id: String) -> Data? {
        guard ChatEvent.validID(id), var uuid = UUID(uuidString: id)?.uuid else { return nil }
        return withUnsafeBytes(of: &uuid) { Data($0) }
    }

    static func open(id: String, peer: String, media: YggCallMediaCandidate) async -> UInt16 {
#if canImport(SubmarineYgg)
        guard let tag = tag(id), let key = nodeKey(peer) else { return 0 }
        return await Task.detached(priority: .utility) {
            tag.withUnsafeBytes { call in
                key.withUnsafeBytes { target in
                    media.host.withCString { host in
                        submarine_ygg_open_media(call.bindMemory(to: UInt8.self).baseAddress,
                            target.bindMemory(to: UInt8.self).baseAddress, host, media.port)
                    }
                }
            }
        }.value
#else
        return 0
#endif
    }

    static func isActive(_ id: String) -> Bool {
#if canImport(SubmarineYgg)
        guard let tag = tag(id) else { return false }
        return tag.withUnsafeBytes { submarine_ygg_media_active($0.bindMemory(to: UInt8.self).baseAddress) }
#else
        return false
#endif
    }

    static func close(_ id: String) {
#if canImport(SubmarineYgg)
        guard let tag = tag(id) else { return }
        tag.withUnsafeBytes { submarine_ygg_close_media($0.bindMemory(to: UInt8.self).baseAddress) }
#endif
    }
}
