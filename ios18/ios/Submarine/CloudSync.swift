import Foundation
import Security
import SwiftData

enum DirectAttachmentState {
    case unavailable, ready, busy, inFlight, failed
}

@MainActor
protocol DirectMessageTransport: AnyObject {
    func request(_ peer: String)
    func focus(_ peer: String?)
    func send(_ event: ChatEvent, to peer: Invitation) -> Bool
    func outgoingReady(peer: String) -> Bool
    func exchange(peer: Invitation, crypto: CloudCrypto, store: ChatStore, files: Set<String>,
                  read: (String) async throws -> CloudPayload,
                  write: (String, CloudPayload) async throws -> Void) async
    func stop()
    func cancelTransfer(_ id: String)
    func canTransferAttachments(peer: String) -> Bool
    func attachmentState(eventID: String, peer: String) -> DirectAttachmentState
    func sendDiskReceipts(peer: String, ids: [String]) async -> Bool
    func sendCallSignal(_ signal: CallSignal, to peer: Invitation) async -> Bool
}

extension DirectMessageTransport {
    func cancelTransfer(_ id: String) {}
    func focus(_ peer: String?) {}
    func outgoingReady(peer: String) -> Bool { false }
    func canTransferAttachments(peer: String) -> Bool { false }
    func attachmentState(eventID: String, peer: String) -> DirectAttachmentState {
        canTransferAttachments(peer: peer) ? .ready : .unavailable
    }
    func sendDiskReceipts(peer: String, ids: [String]) async -> Bool { false }
    func sendCallSignal(_ signal: CallSignal, to peer: Invitation) async -> Bool { false }
}

struct PendingIncomingAttachment: Identifiable, Equatable {
    let id: String
    var progress: Double?
    var retryMarker: String?
}

@MainActor
final class IncomingAttachmentTransfers: ObservableObject {
    static let shared = IncomingAttachmentTransfers()
    @Published private(set) var pending: [String: [PendingIncomingAttachment]] = [:]
    @Published private(set) var completed: [String: [ChatJumpTarget]] = [:]
    private var replaced: [String: Date] = [:]

    func replacing(chat: String, id: String) -> Bool {
        guard let time = replaced[chat + "/" + id] else { return false }
        return time.timeIntervalSinceNow > -1
    }
    private var expiry: [String: Task<Void, Never>] = [:]

    // Called only for a verified group attachment or a decrypted direct start frame.
    func beginVerified(chat: String, token: String) {
        guard ChatEvent.validID(token) else { return }
        let key = chat + "/" + token
        if let index = pending[chat]?.firstIndex(where: { $0.id == token }) {
            pending[chat]?[index].retryMarker = nil
            pending[chat]?[index].progress = nil
            scheduleExpiry(chat: chat, token: token)
            return
        }
        guard expiry[key] == nil else { return }
        expiry[key] = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(700)) } catch { return }
            guard let self, !Task.isCancelled else { return }
            self.pending[chat, default: []].append(.init(id: token))
            self.scheduleExpiry(chat: chat, token: token)
        }
    }

    func retry(chat: String, token: String, marker: String) {
        guard let index = pending[chat]?.firstIndex(where: { $0.id == token }) else {
            end(chat: chat, token: token)
            return
        }
        pending[chat]?[index].retryMarker = marker
        pending[chat]?[index].progress = nil
        scheduleExpiry(chat: chat, token: token)
    }

    func progress(chat: String, token: String, fraction: Double) {
        guard var items = pending[chat], let index = items.firstIndex(where: { $0.id == token }),
              fraction - (items[index].progress ?? 0) >= 0.05 else { return }
        items[index].progress = fraction
        pending[chat] = items
        scheduleExpiry(chat: chat, token: token)
    }

    private func scheduleExpiry(chat: String, token: String) {
        let key = chat + "/" + token
        expiry.removeValue(forKey: key)?.cancel()
        expiry[key] = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(120)) } catch { return }
            self?.end(chat: chat, token: token)
        }
    }

    func end(chat: String, token: String) {
        expiry.removeValue(forKey: chat + "/" + token)?.cancel()
        guard let items = pending[chat], items.contains(where: { $0.id == token }) else { return }
        let remaining = items.filter { $0.id != token }
        pending[chat] = remaining.isEmpty ? nil : remaining
    }

    func finish(chat: String, target: ChatJumpTarget) {
        if pending[chat]?.contains(where: { $0.id == target.id || $0.id == target.reaction }) == true {
            replaced = replaced.filter { $0.value.timeIntervalSinceNow > -1 }
            replaced[chat + "/" + target.id] = .now
        }
        end(chat: chat, token: target.reaction)
        if target.id != target.reaction { end(chat: chat, token: target.id) }
        var targets = completed[chat] ?? []
        targets.removeAll { $0.id == target.id }
        targets.append(target)
        completed[chat] = Array(targets.suffix(64))
    }

    func seen(chat: String, id: String) {
        guard let targets = completed[chat], targets.contains(where: { $0.id == id }) else { return }
        completed[chat] = targets.filter { $0.id != id }
    }
}

@MainActor
protocol PairingMailboxClient: AnyObject {
    var pairingNonce: String? { get }
    func pairingOutbound(peer: String) -> (nonce: String, data: String)?
    func pairingSent(_ nonce: String)
    func shouldPollPairing(peer: String) -> Bool
    func acceptPairingReply(_ value: String, from peer: String, allowUnsignedDecline: Bool) async
}

@MainActor
final class CloudSync {
    private let mailbox: any CloudMailbox
    private let store: ChatStore
    private let crypto: CloudCrypto
    private let account: DiskAccount
    private let now: () -> Date
    private var knownRoots = Set<String>()
    private var olderOffsets: [String: Int] = [:]
    private var fileOffsets: [String: Int] = [:]
    private struct Retry {
        let revision: String
        let failures: Int
        let due: Date
    }
    func retryDownload(_ marker: String) {
        fetchBackoff.removeValue(forKey: marker)
    }

    private var uploads: [String: Task<Void, Error>] = [:]
    private var activePackets: [String: Int] = [:]

    func isUploadingPacket(_ id: String) -> Bool {
        activePackets[id] != nil || uploads[id] != nil
    }

    func cancelTransfer(_ id: String) {
        uploads.removeValue(forKey: id)?.cancel()
        direct?.cancelTransfer(id)
        #if os(iOS)
        YggMessages.shared.cancelTransfer(id)
        #endif
    }

    private var fetchBackoff: [String: Retry] = [:]

    var nextFreshRetry: Date? {
        let current = now()
        return fetchBackoff.values.filter { $0.failures <= 5 && $0.due > current }.map(\.due).min()
    }
    private var nextPresencePoll: [String: Date] = [:]
    private var nextPresencePublish: [String: Date] = [:]
    private var remoteControls: [String: Set<String>] = [:]
    private var readProfiles: [String: String] = [:]
    private var publishedProfiles: [String: String] = [:]
    private var publishedNicknames: [String: Int64] = [:]
    weak var direct: (any DirectMessageTransport)?

    init(mailbox: any CloudMailbox, store: ChatStore, crypto: CloudCrypto, account: DiskAccount,
         now: @escaping () -> Date = Date.init) {
        self.mailbox = mailbox
        self.store = store
        self.crypto = crypto
        self.account = account
        self.now = now
    }

    func sync(peer: Invitation, name: String, status: String = "",
              onSending: (String, Bool) -> Void = { _, _ in },
              onCall: (CallSignal) -> Void = { _ in }, publishPresence: Bool = false,
              avatar: String? = nil, statusChanged: Date? = nil, nickname: NicknameAnnouncement? = nil,
              onProfile: (CloudPacket, Date?) -> Void = { _, _ in },
              onMessage: (ChatEvent) -> Void = { _ in }, groupScope: Set<String>? = nil,
              onPublished: (String) -> Void = { _ in }, onChange: () -> Void) async throws {
        let own = crypto.id
        let inbound = "/" + CloudPayload.mailbox(sender: peer.id, recipient: own)
        let outbound = account.path + "/" + CloudPayload.mailbox(sender: own, recipient: peer.id)
        let scope = peer.id + ":" + Invitation.digest(Data(peer.diskUrl.utf8))
        var sentDirect = Set<String>()
        var attemptedDirect = false
        func dispatchPendingDirect() throws {
            guard !attemptedDirect else { return }
            attemptedDirect = true
            let personalRows = groupScope == nil ? try store.directOutbox(peer: peer.id, includingAttachments: true) : []
            let groupRows = try store.directMeshOutbox(peer: peer.id, scope: groupScope, own: own)
            for row in (personalRows + groupRows).sorted(by: { ($0.encryptedAttachment != nil ? 1 : 0, $0.ordinal) < ($1.encryptedAttachment != nil ? 1 : 0, $1.ordinal) }) {
                try Task.checkCancellation()
                let event = try store.decode(row)
                if groupScope == nil, event.attachment != nil, event.kind == "MESSAGE" || event.kind == "EDIT" {
                    if dispatchDirectAttachment(event, to: peer) { sentDirect.insert(event.id) }
                    continue
                }
                func webRTC() -> Bool { groupScope == nil && !peer.isPostQuantum && direct?.send(event, to: peer) == true }
                #if os(iOS)
                let accepted = DirectRouteArbiter.shared.choose(peer: peer.id, rtc: groupScope == nil && !peer.isPostQuantum && direct?.outgoingReady(peer: peer.id) == true, yggAvailable: YggMessages.shared.outboundPeers.contains(peer.id), priority: YggMessages.priority.rawValue) == .yggdrasil
                    ? (YggMessages.shared.dispatch(event, to: peer) || webRTC())
                    : (webRTC() || YggMessages.shared.dispatch(event, to: peer))
                #else
                let accepted = webRTC()
                #endif
                if accepted { sentDirect.insert(event.id) }
            }
        }
        var failure: Error?
        do {
            try await receive(peer: peer, remote: inbound, scope: scope, onCall: onCall, onProfile: onProfile,
                              onMessage: onMessage, groupScope: groupScope, beforeMessages: {
                if !knownRoots.contains(outbound) {
                    try await mailbox.ensure(outbound)
                    knownRoots.insert(outbound)
                }
                try Task.checkCancellation()
                if groupScope == nil, let direct, !peer.isPostQuantum {
                    await direct.exchange(peer: peer, crypto: crypto, store: store, files: remoteControls[scope] ?? []) { file in
                        let envelope = try await mailbox.download(publicURL: peer.diskUrl, path: "\(inbound)/\(file)")
                        return try CloudPayload.decode(crypto.open(envelope, from: peer))
                    } write: { file, payload in
                        try await upload(payload, to: peer, path: "\(outbound)/\(file)")
                    }
                }
                #if os(iOS)
                await YggMessages.shared.exchangeCapability(peer: peer, files: remoteControls[scope] ?? []) {
                    let envelope = try await mailbox.download(publicURL: peer.diskUrl, path: "\(inbound)/\(CloudPayload.yggCapabilityFile)")
                    return try CloudPayload.decodeYggAdvertisement(crypto.open(envelope, from: peer))
                } write: { payload in
                    try await upload(payload, to: peer, path: "\(outbound)/\(CloudPayload.yggCapabilityFile)")
                }
                #endif
                try dispatchPendingDirect()
            }, onChange: onChange)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            failure = error
        }

        try Task.checkCancellation()
        try dispatchPendingDirect()
        if !knownRoots.contains(outbound) {
            try await mailbox.ensure(outbound)
            knownRoots.insert(outbound)
        }
        for receipt in try store.receipts(peer: peer.id) {
            let ids = Array(receipt.remaining)
            if groupScope == nil, !ids.isEmpty {
                if await direct?.sendDiskReceipts(peer: peer.id, ids: ids) == true {
                    try store.acknowledged(receipt, count: ids.count)
                    continue
                }
                #if os(iOS)
                if await YggMessages.shared.sendDiskReceipts(ids, to: peer, name: name) {
                    try store.acknowledged(receipt, count: ids.count)
                    continue
                }
                #endif
            }
            for id in receipt.remaining {
                try Task.checkCancellation()
                let object = "ack-" + CloudPayload.stableID("\(receipt.marker):\(id)")
                try await upload(.init(ack: id), to: peer, path: "\(outbound)/\(object).bin")
                try store.acknowledged(receipt)
            }
        }
        var directDrainDeadline: Date?
        for row in try store.outbox(peer: peer.id, now: now()).sorted(by: { ($0.encryptedAttachment != nil ? 1 : 0, $0.ordinal) < ($1.encryptedAttachment != nil ? 1 : 0, $1.ordinal) }) {
            try Task.checkCancellation()
            guard row.pending, !row.delivered else { continue }
            let event = try store.decode(row)
            if let groupScope {
                guard let group = row.wireGroup, groupScope.contains(group) else { continue }
            }
            if sentDirect.contains(event.id) || DirectRouteArbiter.shared.active(event.id) { continue }
            if event.attachment == nil {
                func directReady() -> Bool {
                    if groupScope == nil, !peer.isPostQuantum, direct?.outgoingReady(peer: peer.id) == true { return true }
                    #if os(iOS)
                    return YggMessages.shared.outboundPeers.contains(peer.id)
                    #else
                    return false
                    #endif
                }
                func dispatch() -> Bool {
                    func webRTC() -> Bool { groupScope == nil && !peer.isPostQuantum && direct?.send(event, to: peer) == true }
                    #if os(iOS)
                    return DirectRouteArbiter.shared.choose(peer: peer.id, rtc: groupScope == nil && !peer.isPostQuantum && direct?.outgoingReady(peer: peer.id) == true, yggAvailable: YggMessages.shared.outboundPeers.contains(peer.id), priority: YggMessages.priority.rawValue) == .yggdrasil ? (YggMessages.shared.dispatch(event, to: peer) || webRTC()) : (webRTC() || YggMessages.shared.dispatch(event, to: peer))
                    #else
                    return webRTC()
                    #endif
                }
                if dispatch() { continue }
                if directReady() {
                    // A saturated direct channel gets a brief chance to drain, shared by this sync pass.
                    let deadline = directDrainDeadline ?? Date.now.addingTimeInterval(1.0)
                    directDrainDeadline = deadline
                    var accepted = false
                    while Date.now < deadline, directReady(), !Task.isCancelled {
                        try await Task.sleep(for: .milliseconds(50))
                        if dispatch() || !row.pending || row.delivered { accepted = true; break }
                    }
                    if accepted { continue }
                }
            }
            if groupScope == nil, event.attachment != nil, event.kind == "MESSAGE" || event.kind == "EDIT",
               dispatchDirectAttachment(event, to: peer) { continue }
            onSending(row.eventID, true)
            defer { onSending(row.eventID, false) }
            let attachment: Data?
            #if os(iOS)
            if let ref = event.attachment {
                attachment = try await store.attachmentForPreview(eventID: event.id, reference: ref)
            } else { attachment = nil }
            #else
            attachment = try store.attachment(eventID: event.id, usePreviewCache: false)
            #endif
            if event.attachment != nil, attachment == nil { continue }
            guard row.pending, !row.delivered, !DirectRouteArbiter.shared.active(event.id) else { continue }
            if groupScope == nil, event.attachment != nil, event.kind == "MESSAGE" || event.kind == "EDIT",
               dispatchDirectAttachment(event, to: peer) { continue }
            let object = row.attempt == 0 ? event.id : CloudPayload.stableID("retry:\(event.id):\(row.attempt)")
            let payload = CloudPayload(packet: CloudPacket(name: name, event: event, status: groupScope == nil ? status : "", attachment: attachment))
            let path = "\(outbound)/\(object).bin"
            if event.attachment != nil {
                let task = Task { try await self.upload(payload, to: peer, path: path) }
                uploads[event.id] = task
                defer { uploads[event.id] = nil }
                do {
                    try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
                } catch {
                    if !row.pending && !Task.isCancelled { continue }
                    throw error
                }
                guard row.pending else { continue }
            } else {
                try await upload(payload, to: peer, path: path)
            }
            try store.uploaded(row, at: now())
            onPublished(peer.id)
            onChange()
        }
        if groupScope != nil {
            if let failure { throw failure }
            return
        }
        try Task.checkCancellation()
        let currentDate = now()
        let live = CloudPayload.liveProfileName
        let profileHash = Invitation.digest(Data("\(name)\n\(status)\n\(avatar ?? "")".utf8))
        if publishedProfiles[scope] != profileHash {
            let hash = profileHash
            let identifier = "00000000-\(hash.prefix(4))-\(hash.dropFirst(4).prefix(4))-\(hash.dropFirst(8).prefix(4))-\(hash.dropFirst(12).prefix(12))"
            var profile = CloudPacket(name: name, status: status, pulse: statusChanged)
            profile.avatar = avatar ?? ""
            if (try? await upload(.init(packet: profile), to: peer, path: "\(outbound)/\(identifier).bin")) != nil {
                publishedProfiles[scope] = profileHash
            }
        }
        if let nickname, publishedNicknames[scope] != nickname.revision {
            let id = CloudPayload.stableID("nick/\(own)/\(nickname.wireValue)")
            try await upload(.init(packet: CloudPacket(name: name, status: status, nickname: nickname)),
                             to: peer, path: "\(outbound)/\(id).bin")
            publishedNicknames[scope] = nickname.revision
        }
        if publishPresence, currentDate >= (nextPresencePublish[scope] ?? .distantPast) {
            nextPresencePublish[scope] = currentDate.addingTimeInterval(60)
            var profile = CloudPacket(name: name, status: status, pulse: currentDate)
            profile.avatar = avatar ?? ""
            try? await upload(.init(packet: profile), to: peer, path: "\(outbound)/\(live)")
        }
        try Task.checkCancellation()
        if currentDate >= (nextPresencePoll[scope] ?? .distantPast) {
            nextPresencePoll[scope] = currentDate.addingTimeInterval(60)
            if let envelope = try? await mailbox.download(publicURL: peer.diskUrl, path: "\(inbound)/\(live)"),
               let payload = try? CloudPayload.decode(crypto.open(envelope, from: peer)),
               let profile = payload.packet, let presence = profile.presence, !Task.isCancelled {
                onProfile(profile, min(presence, currentDate))
            }
        }
        if let failure { throw failure }
    }

    // A busy direct channel owns its queue until it can send or reports a failure.
    private func dispatchDirectAttachment(_ event: ChatEvent, to peer: Invitation) -> Bool {
        let rtcState = peer.isPostQuantum ? .unavailable : direct?.attachmentState(eventID: event.id, peer: peer.id) ?? .unavailable
        #if os(iOS)
        let ygg = YggMessages.shared
        let yggState = ygg.attachmentState(eventID: event.id, peer: peer.id)
        if rtcState == .inFlight || yggState == .inFlight { return true }
        if DirectRouteArbiter.shared.choose(peer: peer.id, rtc: direct?.outgoingReady(peer: peer.id) == true, yggAvailable: YggMessages.shared.outboundPeers.contains(peer.id), priority: YggMessages.priority.rawValue) == .yggdrasil {
            if yggState == .busy { return true }
            if yggState == .ready, ygg.dispatch(event, to: peer) { return true }
            if rtcState == .busy { return true }
            if rtcState == .ready, direct?.send(event, to: peer) == true { return true }
        } else {
            if rtcState == .busy { return true }
            if rtcState == .ready, direct?.send(event, to: peer) == true { return true }
            if yggState == .busy { return true }
            if yggState == .ready, ygg.dispatch(event, to: peer) { return true }
        }
        #else
        if rtcState == .busy || rtcState == .inFlight { return true }
        if rtcState == .ready, direct?.send(event, to: peer) == true { return true }
        #endif
        return false
    }

    func exchangePushPairing(peer: Invitation, name: String, relay: any PairingMailboxClient) async {
        let inbound = "/" + CloudPayload.mailbox(sender: peer.id, recipient: crypto.id)
        let outbound = account.path + "/" + CloudPayload.mailbox(sender: crypto.id, recipient: peer.id)
        if let request = relay.pairingOutbound(peer: peer.id) {
            do {
                if !knownRoots.contains(outbound) {
                    try await mailbox.ensure(outbound)
                    knownRoots.insert(outbound)
                }
                let packet = CloudPayload(packet: CloudPacket(name: name, controlData: request.data))
                let regular: Void? = try? await upload(packet, to: peer, path: "\(outbound)/push-pair-request.bin")
                let metadata: Void? = try? await upload(packet, to: peer, path: "\(outbound)/push-pair-request-\(request.nonce).bin")
                if regular != nil || metadata != nil { relay.pairingSent(request.nonce) }
            } catch { return }
        }
        guard relay.shouldPollPairing(peer: peer.id), let nonce = relay.pairingNonce else { return }
        for file in ["push-pair-reply-\(nonce).meta", "push-pair-reply.bin"] {
            guard !Task.isCancelled, relay.pairingNonce == nonce else { return }
            if let envelope = try? await mailbox.download(publicURL: peer.diskUrl, path: "\(inbound)/\(file)"),
               let payload = try? CloudPayload.decode(crypto.open(envelope, from: peer)),
               let packet = payload.packet, packet.event == nil, packet.call == nil, packet.status.isEmpty,
               let data = packet.data {
                await relay.acceptPairingReply(data, from: peer.id, allowUnsignedDecline: true)
            }
        }
    }
    func sendCall(_ signal: CallSignal, to peer: Invitation, name: String, status: String) async throws {
        guard signal.isValid(at: now()) else { throw ImportError.invalid }
        let outbound = account.path + "/" + CloudPayload.mailbox(sender: crypto.id, recipient: peer.id)
        if !knownRoots.contains(outbound) {
            try await mailbox.ensure(outbound)
            knownRoots.insert(outbound)
        }
        try await upload(.init(packet: CloudPacket(name: name, status: status, call: signal)),
                         to: peer, path: "\(outbound)/\(signal.fileName)")
    }

    private func receive(peer: Invitation, remote: String, scope: String,
                         onCall: (CallSignal) -> Void, onProfile: (CloudPacket, Date?) -> Void,
                         onMessage: (ChatEvent) -> Void, groupScope: Set<String>?, beforeMessages: () async throws -> Void, onChange: () -> Void) async throws {
        let pages = try await inboxPages(peer: peer, remote: remote, scope: scope)
        let first = pages.prefix(2).flatMap { $0 }
        remoteControls[scope] = Set(first.map(\.name)).intersection(CloudPayload.directFiles)
        if groupScope == nil, let latest = first.first(where: { $0.name.hasPrefix("00000000-") })?.name, readProfiles[scope] != latest,
           let envelope = try? await mailbox.download(publicURL: peer.diskUrl, path: "\(remote)/\(latest)"),
           let payload = try? CloudPayload.decode(crypto.open(envelope, from: peer)),
           let profile = payload.packet, profile.event == nil, profile.call == nil, !Task.isCancelled {
            readProfiles[scope] = latest
            onProfile(profile, nil)
        }
        let now = now()
        fetchBackoff = fetchBackoff.filter { $0.value.due > now.addingTimeInterval(-3600) }
        var pending: [(name: String, marker: String, size: Int?, revision: String, modified: String?)] = []
        var visited = Set<String>()
        for names in pages {
            for entry in names.reversed() {
                let name = entry.name
                guard !name.isEmpty, !name.hasPrefix("00000000-"), !CloudPayload.directFiles.contains(name),
                      !name.hasPrefix("push-pair-"),
                      groupScope == nil || !name.hasPrefix("call-"), visited.insert(name).inserted else { continue }
                let marker = scope + ":" + name
                let revision = "\(entry.revision ?? 0):\(entry.modified ?? ""):\(entry.size ?? 0):\(entry.md5 ?? "")"
                if fetchBackoff[marker]?.revision != revision { fetchBackoff[marker] = nil }
                if let retry = fetchBackoff[marker], retry.due > now { continue }
                pending.append((name, marker, entry.size, revision, entry.modified))
            }
        }
        let consumed = try store.consumedReceipts(pending.map(\.marker))
        pending.removeAll { consumed.contains($0.marker) }
        var failure: Error?
        let ordered = pending.filter { $0.name.hasPrefix("call-0-") }
            + pending.filter { $0.name.hasPrefix("call-") && !$0.name.hasPrefix("call-0-") }
            + pending.filter { $0.name.hasPrefix("ack-") }
            + pending.filter { !$0.name.hasPrefix("call-") && !$0.name.hasPrefix("ack-") }
        var signaled = false
        for item in ordered.prefix(32) {
            if !signaled && !item.name.hasPrefix("call-") {
                signaled = true
                try await beforeMessages()
            }
            try Task.checkCancellation()
            let transfers = IncomingAttachmentTransfers.shared
            let modified = item.modified.flatMap { ISO8601DateFormatter().date(from: $0) }
            var groupNotice: (chat: String, event: String)?
            do {
                let envelope = try await mailbox.download(publicURL: peer.diskUrl, path: remote + "/" + item.name)
                var payload = try await Task.detached(priority: .utility) { [crypto] in
                    try CloudPayload.decode(crypto.open(envelope, from: peer))
                }.value
                try Task.checkCancellation()
                if let key = payload.groupBlob {
                    guard var packet = payload.packet, let event = packet.event, let wire = event.meshWire,
                          wire.op == "meshLine", let line = wire.line, let file = event.attachment,
                          packet.data == nil, line.author == peer.id, line.attachment == file else { throw ImportError.invalid }
                    try event.validate(from: peer.id, to: crypto.id)
                    guard groupScope?.contains(wire.group) ?? true,
                          try store.acceptsMesh(wire, from: peer.id, own: crypto.id, attachment: file),
                          key.hasValidParameters else { throw ImportError.invalid }
                    if try !store.hasStoredEvent(event, from: peer.id) {
                        if try store.isNewGroupAttachment(wire, peer: peer.id, eventID: event.id) {
                            transfers.beginVerified(chat: wire.group, token: line.id)
                            groupNotice = (wire.group, line.id)
                        }
                        let encrypted = try await mailbox.download(publicURL: peer.diskUrl, path: "/group-media/\(line.id).bin")
                        try Task.checkCancellation()
                        let bytes = try await Task.detached(priority: .utility) {
                            try key.decrypt(encrypted, group: wire.group, line: line.id, author: peer.id, file: file)
                        }.value
                        packet.data = bytes.base64EncodedString()
                        payload.packet = packet
                    }
                }
                try Task.checkCancellation()
                try store.importPacket(payload, peer: peer.id, own: crypto.id, marker: item.marker, groupScope: groupScope, onMessage: onMessage)
                for packet in payload.events {
                    if groupScope == nil, packet.nickname != nil { onProfile(packet, nil) }
                    if let call = packet.call, packet.event == nil, call.isValid(at: now),
                       item.name == call.fileName || item.name == String(call.fileName.dropLast(4)) + ".meta" {
                        onCall(call)
                    }
                }
                fetchBackoff[item.marker] = nil
                if !payload.events.isEmpty || !payload.acknowledgements.isEmpty { onChange() }
                if let groupNotice { transfers.end(chat: groupNotice.chat, token: groupNotice.event) }
            } catch {
                if let groupNotice {
                    let retryable = (error as? URLError).map {
                        [.timedOut, .networkConnectionLost, .notConnectedToInternet].contains($0.code)
                    } == true
                    if retryable && !Task.isCancelled && (fetchBackoff[item.marker]?.failures ?? 0) < 5 {
                        transfers.retry(chat: groupNotice.chat, token: groupNotice.event, marker: item.marker)
                    } else {
                        transfers.end(chat: groupNotice.chat, token: groupNotice.event)
                    }
                }
                let incomplete = (error as? SmallPacketIssue) == .incomplete || (error as? DiskError)?.status == 404
                if error is CancellationError { throw CancellationError() }
                if let diskError = error as? DiskError, [429, 401, 403].contains(diskError.status) { throw diskError }
                let fresh = incomplete && now.timeIntervalSince(modified ?? now) < 300
                let failures = max(fresh ? 1 : 6, (fetchBackoff[item.marker]?.failures ?? 0) + 1)
                let delays: [TimeInterval] = [1, 2, 4, 8, 15, 60, 120, 300]
                let delay = delays[min(failures, delays.count) - 1] + Double.random(in: 0...0.2)
                fetchBackoff[item.marker] = Retry(revision: item.revision, failures: failures,
                                                   due: self.now().addingTimeInterval(delay))
                if !incomplete { failure = error }
            }
        }
        if !signaled { try await beforeMessages() }
        if let failure { throw failure }
    }

    // Disk sorts directories and files independently. Probe both heads on every
    // poll, even when the rotating history cursor has moved past the boundary.
    func inboxPages(peer: Invitation, remote: String, scope: String) async throws -> [[CloudMailboxEntry]] {
        let size = DiskAPI.pageSize
        func page(_ offset: Int, _ limit: Int) async throws -> MailboxPage {
            try Task.checkCancellation()
            do { return try await mailbox.mailboxPage(publicURL: peer.diskUrl, path: remote, offset: offset, limit: limit) }
            catch let error as DiskError where error.status == 404 { return MailboxPage(entries: [], total: nil) }
        }
        let head = try await page(0, size)
        guard let start = head.next(after: 0, limit: size) else {
            olderOffsets[scope] = nil
            fileOffsets[scope] = nil
            return [head.entries]
        }
        var pages = [head.entries]
        var offset = max(start, olderOffsets[scope] ?? start)
        if let total = head.total, offset >= total { offset = start }
        let older = try await page(offset, size)
        if let next = older.next(after: offset, limit: size), older.total != nil || next < 10000 {
            olderOffsets[scope] = next
        } else {
            olderOffsets[scope] = nil
        }

        if let index = head.entries.firstIndex(where: { !$0.directory }) {
            // A mixed page can end immediately after the first file.
            fileOffsets[scope] = index
            if index > 0 && offset != start {
                pages.append(try await page(start, size).entries)
            }
        } else if let total = head.total {
            // Search by ranges, not by walking thousands of old .meta folders.
            // A cached boundary is only a hint: check both sides after inserts/deletes.
            var low = start
            var high = total
            var hint = fileOffsets[scope].map { max(start, $0 - 1) }.flatMap { $0 < total ? $0 : nil }
            var boundary: Int?
            while low < high {
                let width = min(1000, high - low)
                let middle = low + (high - low - width) / 2
                let base = hint ?? middle
                let limit = min(high - base, hint == nil ? width : size + 1)
                hint = nil
                let probe = base == offset && limit <= size ? older : try await page(base, limit)
                guard !probe.entries.isEmpty else { break }
                if let index = probe.entries.firstIndex(where: { !$0.directory }) {
                    if index > 0 || base == low {
                        boundary = base + index
                        let files = Array(probe.entries.dropFirst(index).prefix(size))
                        if files.count >= min(size, total - base - index) {
                            pages.append(files)
                        } else {
                            pages.append(try await page(base + index, size).entries)
                        }
                        break
                    }
                    high = base
                } else {
                    low = base + probe.entries.count
                }
            }
            if boundary == nil, low == high, low < total {
                boundary = low
                pages.append(try await page(low, size).entries)
            }
            fileOffsets[scope] = boundary ?? total
        }
        // Keep a rotating history page out of profile and signaling discovery.
        if pages.count == 1 && offset != start { pages.append([]) }
        pages.append(older.entries)
        return pages
    }

    private func upload(_ payload: CloudPayload, to peer: Invitation, path: String) async throws {
        let id = payload.packet?.event?.id
        if let id { activePackets[id, default: 0] += 1 }
        defer {
            if let id, let count = activePackets[id] {
                activePackets[id] = count == 1 ? nil : count - 1
            }
        }
        let bytes = try crypto.seal(payload.encoded(), to: peer)
        do { try await mailbox.upload(path: path, bytes: bytes) }
        catch let error as DiskError where error.status == 404 {
            if let folder = path.lastIndex(of: "/") { knownRoots.remove(String(path[..<folder])) }
            throw error
        }
    }
}

@MainActor
final class DiskPacketCleanup: ObservableObject {
    struct Result {
        var checked = 0
        var moved = 0
        var interruption: String?
    }

    @Published private(set) var result: Result?
    @Published private(set) var running = false
    @Published private(set) var checkingFiles = false
    @Published private(set) var files: [LargeDiskCopy] = []
    @Published private(set) var fileResult = ""
    private var task: Task<Void, Never>?

    func start(account: DiskAccount, own: String, store: ChatStore, api: DiskAPI,
               current: @escaping @MainActor () -> Bool, busy: @escaping @MainActor (String) -> Bool) {
        guard task == nil, current() else { return }
        result = Result()
        running = true
        task = Task { [weak self] in
            guard let self else { return }
            defer {
                self.task = nil
                self.running = false
            }
            do {
                try await api.cleanDamagedPackets(account: account, own: own, store: store,
                                                  current: current, busy: busy) { moved in
                    if moved { self.result?.moved += 1 }
                    else { self.result?.checked += 1 }
                }
                guard current(), !Task.isCancelled else { throw CancellationError() }
            } catch {
                if Task.isCancelled || error is CancellationError {
                    self.result?.interruption = "Проверка прервана."
                } else {
                    self.result?.interruption = "Проверка прервана. " + error.localizedDescription
                }
            }
        }
    }

    func checkFiles(account: DiskAccount, own: String, store: ChatStore, api: DiskAPI,
                    confirmed: [LargeDiskCopy]?, current: @escaping @MainActor () -> Bool,
                    busy: @escaping @MainActor (String) -> Bool) {
        guard task == nil, current(), confirmed == nil || confirmed == files else { return }
        files = []
        fileResult = ""
        checkingFiles = true
        task = Task { [weak self] in
            guard let self else { return }
            defer {
                self.task = nil
                self.checkingFiles = false
            }
            var moved = 0
            do {
                if let confirmed {
                    for copy in confirmed {
                        if try await api.trashLargeFile(copy, account: account, own: own, store: store,
                                                       current: current, busy: busy) { moved += 1 }
                    }
                    self.fileResult = "Перемещено в корзину: \(moved) из \(confirmed.count)."
                } else {
                    let found = try await api.findLargeFiles(account: account, own: own, store: store,
                                                             current: current, busy: busy)
                    guard current(), !Task.isCancelled else { throw CancellationError() }
                    self.files = found
                    if found.isEmpty { self.fileResult = "Подходящих крупных файлов не найдено." }
                }
            } catch {
                let detail = Task.isCancelled || error is CancellationError ? "" : " " + error.localizedDescription
                self.fileResult = "Проверка прервана. Перемещено в корзину: \(moved)." + detail
            }
        }
    }

    func dismissFiles() { files = [] }

    func cancel() {
        task?.cancel()
        dismissFiles()
    }
}

@MainActor
final class CloudSession: ObservableObject {
    let packetCleanup = DiskPacketCleanup()
    @Published private(set) var account: DiskAccount? {
        didSet { if account != oldValue { packetCleanup.cancel() } }
    }
    @Published private(set) var version = 0
    @Published private(set) var diskSending = Set<String>()
    @Published private(set) var lastIssue = ""
    @Published private(set) var peerIssues: [String: String] = [:]
    @Published private(set) var settingsVersion = 0
    @Published private(set) var diskNeedsSignIn = false {
        didSet { if diskNeedsSignIn { packetCleanup.cancel() } }
    }
    @Published private(set) var groupJoinReviewCounts: [String: Int] = [:]
    @Published private(set) var contactInvitations = PublicContactInvitations()
    @Published private(set) var contactInvitationIssue = ""
    private var nextContactBrokerPoll = Date.distantPast
    private var nextContactExpiryPoll = Date.distantPast
    private var nextHostingRenewalPoll = Date.distantPast
    private var contactExpiryBusy = false
    private var contactBrokerBusy = false
    private var contactReviewCursor = 0
    private var contactApplicantCursor = 0

    var diskSignedIn: Bool { account?.publicURL.isEmpty == false && !diskNeedsSignIn }

    private(set) var store: ChatStore?
    private var crypto: CloudCrypto?
    var identityID: String? { crypto?.id }
    private var sync: CloudSync?
    private var syncing = false
    private var cleaningDisk = false
    private var nextQuotaCheck = Date.distantPast
    private var nextGroupBrokerPoll = Date.distantPast
    private var groupBrokerCursor = 0
    private var groupReviewCursor = 0
    private var groupBrokerBusy = Set<String>()
    var onCall: ((Invitation, CallSignal) -> Void)?
    private var receivedCallSignals: [String: Date] = [:]
    var onMessage: ((String, ChatEvent) -> Void)?
    var onOutgoing: (() -> Void)?
    var onPublished: ((String) -> Void)?
    weak var direct: (any DirectMessageTransport)? {
        didSet { sync?.direct = direct }
    }

    func acceptCall(_ peer: Invitation, signal: CallSignal) -> Bool {
        guard signal.isValid(at: .now), let onCall else { return false }
        let now = Date()
        receivedCallSignals = receivedCallSignals.filter { $0.value > now }
        let key = peer.id + ":" + signal.id
        if receivedCallSignals[key] == nil {
            receivedCallSignals[key] = now.addingTimeInterval(180)
            onCall(peer, signal)
        }
        return true
    }

    func sendCall(_ signal: CallSignal, to peer: Invitation) async throws {
        guard let sync, peer.version >= 2 else { throw ImportError.transport }
        let rawName = UserDefaults.standard.string(forKey: "profileName")?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let name = rawName.isEmpty ? "Submarine" : String(decoding: rawName.utf16.prefix(32), as: UTF16.self)
        let status = UserDefaults.standard.string(forKey: "profileStatus") ?? ""
        guard signal.isValid(at: .now) else { throw ImportError.invalid }
        // Older clients acknowledge only offers. Unacknowledged signals keep their ID on fallback.
        if !peer.isPostQuantum, await direct?.sendCallSignal(signal, to: peer) == true { return }
        try Task.checkCancellation()
        let publishedStatus = String(decoding: status.utf16.prefix(80), as: UTF16.self)
        #if os(iOS)
        // A slow overlay exchange must not stall normal Disk signaling. Both routes use the same signal ID.
        var yggResult: Bool?
        let overlay = Task { @MainActor in
            yggResult = await YggMessages.shared.sendCall(signal, to: peer, name: name, status: publishedStatus)
        }
        if signal.kind != .ice {
            let deadline = Date.now.addingTimeInterval(1.5)
            while yggResult == nil, !Task.isCancelled, Date.now < deadline { try await Task.sleep(for: .milliseconds(50)) }
            if yggResult == true { return }
        }
        if Task.isCancelled { overlay.cancel(); throw CancellationError() }
        #endif
        try await sync.sendCall(signal, to: peer, name: name, status: publishedStatus)
        #if os(iOS)
        if signal.kind == .offer { IOSPushRelay.shared.wake(peer.id, forCall: true) }
        #endif
    }

    func start(container: ModelContainer) {
        guard store == nil else { return }
        do {
            store = try ChatStore(container: container)
            store?.onCancelTransfer = { [weak self] id in self?.sync?.cancelTransfer(id) }
            crypto = try CloudCrypto.load()
            if let own = crypto?.id {
                do { contactInvitations = try PublicContactInvitations.load(own: own) }
                catch { contactInvitationIssue = error.localizedDescription }
            }
            account = try DiskAccount.load()
            rebuildSync()
            if let store {
                Task(priority: .utility) { [weak self] in
                    do {
                        let indexed = try await store.prepareGroupPacketIndex()
                        var recovered = false
                        if let own = self?.identityID { recovered = try await store.recoverGroupRelayInvitations(own: own) }
                        if indexed || recovered, self?.store === store { self?.version += 1 }
                    } catch { self?.lastIssue = error.localizedDescription }
                }
            }
            if let store, let crypto {
                do {
                    if try store.importSavedNotes(own: crypto.id) > 0 { version += 1 }
                } catch { lastIssue = error.localizedDescription }
            }
        } catch {
            store = nil
            lastIssue = error.localizedDescription
        }
    }

    #if os(iOS)
    func configureAttachmentVault(canMaintain: @escaping () -> Bool) {
        guard let store, let crypto else { return }
        AttachmentVaultCoordinator.shared.configure(store: store, crypto: crypto) { [weak self] in
            guard let self, !self.syncing, !self.cleaningDisk, self.diskSending.isEmpty,
                  (self.direct as? DirectMessages)?.hasActiveAttachmentTransfer != true,
                  YggMessages.shared.sending.isEmpty else { return false }
            return canMaintain()
        }
    }
    #endif

    func prepare(token input: String) async throws {
        guard let token = DiskAccount.normalizedToken(input), crypto != nil else { throw ImportError.invalid }
        let api = DiskAPI(token: token)
        let current = account
        var path = "app:/submarine-\(ChatEvent.identifier())"
        let importedPath = try ProfileKey.read("profile-import-disk-path").flatMap { String(data: $0, encoding: .utf8) }
        if let importedPath {
            try await api.verifyFolder(importedPath)
            path = importedPath
        } else if let existing = try current?.path ?? DiskAccount.previousPath() {
            do {
                try await api.verifyFolder(existing)
                path = existing
            } catch let error as DiskError where error.status == 404 {
                if current?.publicURL.isEmpty == true { path = existing }
            }
        }
        var next = DiskAccount(token: token, path: path, publicURL: "")
        next.publicURL = try await api.prepare(next)
        try Task.checkCancellation()
        try next.save()
        try? ProfileKey.remove("profile-import-disk-path")
        account = next
        diskNeedsSignIn = false
        rebuildSync()
        settingsVersion += 1
        lastIssue = ""
    }

    func checkDiskSignIn() async {
        guard let account, !account.publicURL.isEmpty else { return }
        do {
            try await DiskAPI(token: account.token).verifyFolder(account.path)
            if self.account == account, !Task.isCancelled { diskNeedsSignIn = false }
        } catch let error as DiskError where [401, 403, 404].contains(error.status) {
            if self.account == account, !Task.isCancelled { diskNeedsSignIn = true }
        } catch {}
    }

    func signOutOfDisk() throws {
        guard let account else { return }
        packetCleanup.cancel()
        try account.signOut()
        sync = nil
        direct?.stop()
        self.account = nil
        diskNeedsSignIn = false
        diskSending.removeAll()
        lastIssue = ""
        peerIssues.removeAll()
        nextQuotaCheck = .distantPast
        settingsVersion += 1
    }

    func makeInvitation(name: String, postQuantum: Bool = false) async throws -> String {
        guard let crypto, let url = account?.publicURL, !url.isEmpty else { throw ImportError.transport }
        let signing = crypto.signing
        let encryption = crypto.publicKey
        return try await Task.detached(priority: .userInitiated) {
            if postQuantum {
                return try Invitation.create(name: name, hosts: [], key: signing, compact: true,
                                             postQuantum: (url, CloudXWing.makePublicKey()))
            }
            return try Invitation.create(name: name, hosts: [], key: signing, cloud: (url, encryption), compact: true)
        }.value
    }

    func queue(text: String, for peer: Invitation, reply: ChatEvent.ReplyReference? = nil,
               forwarded: Bool = false, file: OutgoingFile? = nil) throws {
        let (crypto, store) = try sendingContext()
        guard peer.isCloud else { throw ImportError.transport }
        let event = ChatEvent(peer: peer.id, own: crypto.id, text: text, reply: reply,
                              forwarded: forwarded, attachment: file?.reference)
        try store.queue(event, file: file?.bytes)
        if !peer.isPostQuantum { direct?.request(peer.id) }
        version += 1
        onOutgoing?()
    }

    func saveLocally(text: String, reply: ChatEvent.ReplyReference? = nil,
                     forwarded: Bool = false, file: OutgoingFile? = nil) throws {
        guard let crypto, let store else { throw ImportError.invalid }
        let event = ChatEvent(peer: ChatStore.savedPeer, own: crypto.id, text: text,
                              reply: reply, forwarded: forwarded, attachment: file?.reference)
        try store.queue(event, file: file?.bytes)
        version += 1
    }

    func queueAlbum(text: String, for peer: Invitation?, reply: ChatEvent.ReplyReference?, files: [OutgoingFile]) throws {
        guard let crypto, let store, (1...10).contains(files.count),
              files.allSatisfy({ $0.mime.hasPrefix("image/") }) else { throw ImportError.invalid }
        if let peer {
            guard peer.isCloud, account?.publicURL.isEmpty == false else { throw ImportError.transport }
        }
        let target = peer?.id ?? ChatStore.savedPeer
        let album = files.count > 1 ? ChatEvent.identifier() : ""
        let now = Date.now
        let ratios = OutgoingFile.albumRatios(files)
        let batch: [(ChatEvent, Data?)] = files.enumerated().map { index, file in
            (ChatEvent(peer: target, own: crypto.id, text: index == 0 ? text : "",
                       reply: index == 0 ? reply : nil, attachment: file.reference, albumId: album,
                       photoPlan: ratios.map { AlbumPlan(ratios: $0, position: index).encoded } ?? "",
                       date: now.addingTimeInterval(Double(index) / 1000)), file.bytes)
        }
        try store.queueBatch(batch)
        if let peer, !peer.isPostQuantum { direct?.request(peer.id) }
        version += 1
        if peer != nil { onOutgoing?() }
    }

    func forwardBatch(_ messages: [(text: String, file: OutgoingFile?)], to peer: Invitation?) throws {
        guard let crypto, let store, !messages.isEmpty else { throw ImportError.invalid }
        if let peer {
            guard peer.isCloud, account?.publicURL.isEmpty == false else { throw ImportError.transport }
        }
        let target = peer?.id ?? ChatStore.savedPeer
        let batch = messages.map { item in
            (ChatEvent(peer: target, own: crypto.id, text: item.text, forwarded: true,
                       attachment: item.file?.reference), item.file?.bytes)
        }
        try store.queueBatch(batch)
        if let peer, !peer.isPostQuantum { direct?.request(peer.id) }
        version += 1
        if peer != nil { onOutgoing?() }
    }

    func retryDownload(_ marker: String) {
        sync?.retryDownload(marker)
        onOutgoing?()
    }

    func deleteBatch(_ messages: [ChatLine]) throws {
        guard let crypto, let store, account?.publicURL.isEmpty == false else { throw ImportError.transport }
        try store.deleteMessages(messages, own: crypto.id)
        version += 1
        onOutgoing?()
    }

    func mutate(_ line: ChatLine, kind: String, text: String = "", file: OutgoingFile? = nil) throws {
        guard let crypto, let store else { throw ImportError.invalid }
        // Reactions can wait in the encrypted outbox for an available route.
        if kind != "REACTION", line.event.chatId != ChatStore.savedPeer, account?.publicURL.isEmpty != false {
            throw ImportError.transport
        }
        try store.mutate(line, own: crypto.id, kind: kind, text: text, file: file)
        if line.event.chatId != ChatStore.savedPeer { onOutgoing?() }
        version += 1
    }

    func recordCall(_ log: CallHistoryEntry, id: String, peer: String, at date: Date) {
        guard let own = crypto?.id else { return }
        do { try localChange { try $0.recordCall(log, id: id, peer: peer, own: own, at: date) } }
        catch { lastIssue = error.localizedDescription }
    }

    func localChange(_ action: (ChatStore) throws -> Void) throws {
        guard let store else { throw ImportError.invalid }
        try action(store)
        version += 1
    }

    private func sendingContext() throws -> (CloudCrypto, ChatStore) {
        guard let crypto, let store, account?.publicURL.isEmpty == false else { throw ImportError.transport }
        return (crypto, store)
    }

    func markRead(_ line: ChatLine) throws {
        guard !line.read, !line.outgoing else { return }
        try markVisibleHistory([line], peer: line.event.origin)
    }

    func markVisibleHistory(_ lines: [ChatLine], peer: String) throws {
        guard let store else { throw ImportError.invalid }
        let report = UserDefaults.standard.object(forKey: "sendReadReceipts") as? Bool ?? true
        if try store.markVisibleHistory(lines, peer: peer, own: crypto?.id, report: report) { version += 1 }
        #if os(iOS)
        PushNotifications.clearReadMessages(lines.filter { !$0.outgoing }.map(\.id))
        #endif
    }

    func markVisibleGroupHistory(_ group: String, messages: [String]) throws {
        guard let store else { throw ImportError.invalid }
        if try store.seeGroupMessages(group, messages: messages) { version += 1 }
        #if os(iOS)
        PushNotifications.clearReadMessages(messages)
        #endif
    }

    var nextFreshRetry: Date? { sync?.nextFreshRetry }

    func tick(contacts: [String], name: String, status: String = "", focusedPeer: String? = nil,
              onProfile: @escaping (String, CloudPacket, Date?) -> Void = { _, _, _ in }) async -> Bool {
        direct?.focus(focusedPeer)
        #if os(iOS)
        YggMessages.shared.setFocus(focusedPeer)
        #endif
        guard !syncing, let sync, let own = crypto?.id, (1...32).contains(name.utf16.count),
              !Task.isCancelled else { return false }
        syncing = true
        defer { syncing = false }
        var issues: [String: String] = [:]
        var temporaryIssue: String?
        let defaults = UserDefaults.standard
        let nickname = defaults.string(forKey: NicknameAnnouncement.ownerKey) == own
            ? NicknameAnnouncement.parse(defaults.string(forKey: NicknameAnnouncement.storageKey))
            : nil
        let picture = UserDefaults.standard.data(forKey: "profileAvatar")
        let updatedAt = UserDefaults.standard.object(forKey: "profileStatusChangedAt") as? Date
        let avatar = picture.flatMap { $0.count <= 49_152 ? $0.base64EncodedString() : nil }
        var known = Set<String>()
        var peers: [(Invitation, Set<String>?)] = contacts.compactMap { link in
            guard let peer = try? Invitation.parse(link, own: own), peer.isCloud, known.insert(peer.id).inserted else { return nil }
            return (peer, nil)
        }
        for (fingerprint, route) in (try? store?.scopedGroupCredentials()) ?? [:] where !known.contains(fingerprint) {
            guard let peer = try? Invitation.parse(route.raw, own: own), peer.isCloud else { continue }
            peers.append((peer, route.groups))
        }
        if let store {
            try? store.prepareProgressiveGroupRoutes(own: own, knownPeers: Set(peers.map { $0.0.id }))
        }
        #if os(iOS)
        IOSPushRelay.shared.updatePairingAvailability(contacts: known, diskReady: diskSignedIn)
        if let crypto, let store {
            let ygg = YggMessages.shared
            ygg.onChange = { [weak self] in self?.version += 1 }
            ygg.onMessage = { [weak self] peer, event in self?.onMessage?(peer, event) }
            ygg.onCall = { [weak self] peer, signal in self?.acceptCall(peer, signal: signal) == true }
            let scopes = Dictionary(uniqueKeysWithValues: peers.compactMap { invite, scope in scope.map { (invite.id, $0) } })
            ygg.configure(crypto: crypto, store: store, contacts: peers.map(\.0), groupScopes: scopes)
        }
        #endif
        // A failed check cannot be reported as a successful refresh with no new messages.
        var exchanged = peers.isEmpty && contacts.isEmpty && diskSignedIn
        @MainActor func exchange(_ peer: Invitation, scope: Set<String>?) async {
            guard !Task.isCancelled, self.sync === sync else { return }
            #if os(iOS)
            if scope == nil, peer.id == IOSPushRelay.shared.operatorID, IOSPushRelay.shared.pairingNonce != nil {
                await sync.exchangePushPairing(peer: peer, name: name, relay: IOSPushRelay.shared)
            }
            #endif
            do {
                try await sync.sync(peer: peer, name: name, status: status, onSending: { id, sending in
                    if sending { diskSending.insert(id) }
                    else { diskSending.remove(id) }
                }, onCall: { _ = acceptCall(peer, signal: $0) },
                   publishPresence: UserDefaults.standard.object(forKey: "publishOnlinePresence") as? Bool ?? true,
                   avatar: avatar, statusChanged: updatedAt, nickname: nickname, onProfile: { packet, date in
                       if scope == nil { try? self.store?.confirmMutualContact(peer.id) }
                       onProfile(peer.id, packet, date)
                   },
                   onMessage: { event in
                       if scope == nil { try? self.store?.confirmMutualContact(peer.id) }
                       onMessage?(peer.id, event)
                   }, groupScope: scope,
                   onPublished: { onPublished?($0) }) { version += 1 }
            }
            catch is CancellationError { return }
            catch {
                if let retry = DiskError.backgroundRetryNotice(for: error) {
                    temporaryIssue = retry
                } else {
                    issues[peer.id] = error.localizedDescription
                }
                return
            }
            exchanged = true
            issues.removeValue(forKey: peer.id)
        }
        let preferred = peers.first { $0.0.id == focusedPeer }
        var pending = (try? store?.pendingPeers()) ?? []
        #if os(iOS)
        if IOSPushRelay.shared.pairingNonce != nil, let operatorID = IOSPushRelay.shared.operatorID {
            pending.insert(operatorID)
        }
        #endif
        let others = peers.filter { $0.0.id != focusedPeer }
        let background = others.filter { pending.contains($0.0.id) } + others.filter { !pending.contains($0.0.id) }
        await withTaskGroup(of: Void.self) { workers in
            if let preferred, !background.isEmpty {
                var backgroundFinished = false
                workers.addTask { @MainActor in
                    defer { backgroundFinished = true }
                    for (peer, scope) in background { await exchange(peer, scope: scope) }
                }
                await exchange(preferred.0, scope: preferred.1)
                while !backgroundFinished, !Task.isCancelled, self.sync === sync {
                    do { try await Task.sleep(for: .milliseconds(1500)) } catch { break }
                    guard !backgroundFinished else { break }
                    await exchange(preferred.0, scope: preferred.1)
                }
            } else {
                for lane in 0..<2 {
                    let assigned = peers.enumerated().filter { $0.offset % 2 == lane }.map(\.element)
                    workers.addTask { @MainActor in
                        for (peer, scope) in assigned { await exchange(peer, scope: scope) }
                    }
                }
            }
        }
        guard !Task.isCancelled, self.sync === sync else { return false }
        if peerIssues != issues { peerIssues = issues }
        let issue = issues.values.sorted().first ?? temporaryIssue ?? ""
        if lastIssue != issue { lastIssue = issue }
        if UserDefaults.standard.bool(forKey: "autoCleanDeliveredDiskCopies"), Date() >= nextQuotaCheck, let account {
            nextQuotaCheck = .now.addingTimeInterval(900)
            let api = DiskAPI(token: account.token)
            if let space = try? await api.space(), space.critical, self.account == account, !Task.isCancelled {
                _ = try? await cleanDiskCopies()
            }
        }
        return exchanged && !Task.isCancelled && self.sync === sync
    }

    func cleanDiskCopies() async throws -> Int {
        guard !cleaningDisk else { return 0 }
        guard let account, let store, let own = crypto?.id else { throw ImportError.transport }
        cleaningDisk = true
        defer { cleaningDisk = false }
        let api = DiskAPI(token: account.token)
        let candidates = try store.diskCleanupCandidates(own: own, now: .now)
        var removed = 0
        for row in candidates {
            let folder = CloudPayload.mailbox(sender: own, recipient: row.peer)
            let count = max(1, row.attempt)
            guard count <= 16 else { continue }
            for attempt in 0..<count {
                try Task.checkCancellation()
                guard self.account == account, removed < 4 else { return removed }
                let id = attempt == 0 ? row.eventID : CloudPayload.stableID("retry:\(row.eventID):\(attempt)")
                if try await api.removeDeliveredCopy(account: account, mailbox: folder, packetID: id) { removed += 1 }
            }
            try store.markDiskCopyPruned(row)
        }
        return removed
    }

    func startPacketCleanup() {
        guard diskSignedIn, let account, let own = identityID, let store else { return }
        packetCleanup.start(account: account, own: own, store: store, api: DiskAPI(token: account.token),
                            current: cleanupProfile(account, own, store), busy: packetBusy)
    }

    func checkLargeFiles(confirmed: [LargeDiskCopy]? = nil) {
        guard diskSignedIn, let account, let own = identityID, let store else { return }
        packetCleanup.checkFiles(account: account, own: own, store: store, api: DiskAPI(token: account.token),
                                 confirmed: confirmed, current: cleanupProfile(account, own, store), busy: packetBusy)
    }

    private func cleanupProfile(_ account: DiskAccount, _ own: String, _ store: ChatStore) -> @MainActor () -> Bool {
        { [weak self] in
            guard let self else { return false }
            return self.diskSignedIn && self.account == account && self.identityID == own && self.store === store
                && !UserDefaults.standard.bool(forKey: "profileSignedOut")
        }
    }

    private func packetBusy(_ id: String) -> Bool {
        diskSending.contains(id) || sync?.isUploadingPacket(id) == true || DirectRouteArbiter.shared.active(id)
    }

    private func rebuildSync() {
        guard let account, !account.publicURL.isEmpty, let crypto, let store else { return }
        sync = CloudSync(mailbox: DiskAPI(token: account.token), store: store, crypto: crypto, account: account)
        sync?.direct = direct
    }
}


extension CloudSession {
    private func groupJoinIdentity(name: String) throws -> (CloudCrypto, Invitation) {
        guard diskSignedIn, let account, let crypto else { throw GroupJoinError.disk }
        let raw = try Invitation.create(name: name, hosts: [], key: crypto.signing,
                                        cloud: (account.publicURL, crypto.publicKey))
        return (crypto, try Invitation.parse(raw, own: ""))
    }

    func answerGroupRelay(_ group: GroupSnapshot, accepted: Bool, name: String) throws {
        guard let broker = group.relayBroker, let request = group.relayRequest else { throw ImportError.invalid }
        let (crypto, guest) = try groupJoinIdentity(name: name)
        var answer = GroupInvitationAnswer(group: group.id, request: request, broker: broker,
                                           admin: group.owner, revision: group.invitationRevision, guest: guest, accepted: accepted)
        answer.signature = try crypto.signing.signature(for: answer.signedBytes()).derRepresentation.base64EncodedString()
        try localChange { try $0.answerGroupRelay(group.id, answer: answer, own: crypto.id) }
    }

    private func signedGroupGrant(_ snapshot: GroupSnapshot, proposal: GroupProposal,
                                  revision: Int64, revoked: Bool = false, name: String) throws -> GroupInvitationGrant {
        let (crypto, admin) = try groupJoinIdentity(name: name)
        var signed = GroupInvitationGrant(group: snapshot.id, title: snapshot.title, request: proposal.id,
            broker: proposal.proposer, guest: proposal.target, revision: revision,
            expiresAt: Int64(Date.now.timeIntervalSince1970 * 1000) + GroupInvitationGrant.validity, admin: admin, revoked: revoked)
        signed.signature = try crypto.signing.signature(for: signed.signedBytes()).derRepresentation.base64EncodedString()
        return signed
    }

    func resolveGroupProposal(_ group: String, proposal: GroupProposal, accept: Bool, reachable: Bool, name: String) throws {
        guard let own = identityID, let snapshot = try store?.group(group) else { throw ImportError.invalid }
        var grant: GroupInvitationGrant?
        if accept && !reachable && proposal.relayAvailable == true {
            grant = try signedGroupGrant(snapshot, proposal: proposal, revision: snapshot.sequence + 1, name: name)
        }
        try localChange { try $0.resolveGroupProposal(group, proposal: proposal.id, accept: accept, reachable: reachable, own: own, grant: grant) }
    }

    func controlGroupInvite(_ group: String, member: String, resend: Bool, name: String) throws {
        guard let own = identityID, let snapshot = try store?.group(group) else { throw ImportError.invalid }
        var grant: GroupInvitationGrant?
        if let proposal = snapshot.proposals.first(where: { $0.target == member && ($0.relayVersion ?? 0) > 0 && $0.status == "SENT" }) {
            let now = Int64(Date.now.timeIntervalSince1970 * 1000)
            let expired = now - (proposal.updatedAt ?? 0) > GroupInvitationGrant.validity
            let revision = resend && !expired ? (proposal.relayVersion ?? 0) : snapshot.sequence + 1
            if resend { grant = try signedGroupGrant(snapshot, proposal: proposal, revision: revision, name: name) }
            else { grant = try? signedGroupGrant(snapshot, proposal: proposal, revision: revision, revoked: true, name: name) }
        }
        try localChange { try $0.controlGroupInvite(group, member: member, resend: resend, own: own, grant: grant) }
    }

    #if os(iOS)
    var contactHostingKey: String {
        "contacts/" + (identityID ?? "")
    }

    private var legacyGroupHostingKey: String { "groups/" + (identityID ?? "") }

    var sharedHosting: GroupJoinHostingRecord? {
        guard identityID != nil else { return nil }
        return GroupJoinHostingRecord.load(group: contactHostingKey)
    }

    var defaultGroupHostingKey: String {
        sharedHosting?.useForGroups == true ? contactHostingKey : legacyGroupHostingKey
    }

    var defaultGroupHosting: GroupJoinHostingRecord? {
        guard identityID != nil else { return nil }
        return GroupJoinHostingRecord.load(group: defaultGroupHostingKey)
    }

    func groupHostingKey(for group: String) -> String {
        if let separate = GroupJoinHostingRecord.load(group: group) {
            if let shared = sharedHosting, shared.useForGroups == true, shared.origin == separate.origin { return contactHostingKey }
            return group
        }
        return defaultGroupHostingKey
    }

    func groupHosting(for group: String) -> GroupJoinHostingRecord? {
        GroupJoinHostingRecord.load(group: groupHostingKey(for: group))
    }

    var contactHosting: GroupJoinHostingRecord? {
        guard identityID != nil else { return nil }
        guard let record = sharedHosting, record.useForContacts != false,
              (try? GroupJoinAddress.server(record.origin)) == record.origin,
              (32...256).contains(record.provision.utf8.count) else { return nil }
        return record
    }

    private var existingGroupHostingKey: String? {
        if GroupJoinHostingRecord.load(group: legacyGroupHostingKey) != nil { return legacyGroupHostingKey }
        guard let own = identityID, let groups = try? store?.groups() else { return nil }
        return groups.first { $0.owner == own && GroupJoinHostingRecord.load(group: $0.id) != nil }?.id
    }

    // Keep already issued links and separately configured group servers usable. Only common settings migrate.
    func prepareSharedHosting() -> GroupJoinHostingRecord? {
        guard let own = identityID else { return nil }
        let migratedKey = "sharedHostingMigrated/" + own
        let legacyKey = existingGroupHostingKey
        let legacy = legacyKey.flatMap { GroupJoinHostingRecord.load(group: $0) }
        if var record = sharedHosting {
            if record.useForContacts == nil || record.useForGroups == nil {
                record.useForContacts = record.useForContacts ?? true
                record.useForGroups = record.useForGroups ?? (legacy == nil || legacy?.origin == record.origin)
            }
            if record.useForGroups == true { consolidateGroupHosting(record: &record, own: own) }
            try? record.save(group: contactHostingKey)
            UserDefaults.standard.set(true, forKey: migratedKey)
            return record
        }
        guard !UserDefaults.standard.bool(forKey: migratedKey) else { return nil }
        guard var record = legacy, let legacyKey else { return nil }
        record.useForContacts = false
        record.useForGroups = true
        do {
            if let session = try ProfileKey.read("pythonanywhere-web-session:" + legacyKey) {
                try ProfileKey.replace(session, account: "pythonanywhere-web-session:" + contactHostingKey,
                                       accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            }
            try record.save(group: contactHostingKey)
            consolidateGroupHosting(record: &record, own: own)
            UserDefaults.standard.set(true, forKey: migratedKey)
        } catch { return nil }
        return record
    }

    private func consolidateGroupHosting(record: inout GroupJoinHostingRecord, own: String) {
        let groups = (try? store?.groups()) ?? []
        let keys = [legacyGroupHostingKey] + groups.filter { $0.owner == own }.map(\.id)
        let destination = "pythonanywhere-web-session:" + contactHostingKey
        for key in keys {
            guard let duplicate = GroupJoinHostingRecord.load(group: key), duplicate.origin == record.origin,
                  duplicate.provision == record.provision, duplicate.user == record.user,
                  duplicate.token == record.token else { continue }
            if record.automaticRenewalDays == nil, duplicate.automaticRenewalDays != nil {
                record.automaticRenewalDays = duplicate.automaticRenewalDays
                record.nextRenewal = duplicate.nextRenewal
                record.lastRenewalAttempt = duplicate.lastRenewalAttempt
                record.renewalIssue = duplicate.renewalIssue
                record.webSessionConfirmedAt = duplicate.webSessionConfirmedAt
            }
            do {
                if try ProfileKey.read(destination) == nil,
                   let session = try ProfileKey.read("pythonanywhere-web-session:" + key) {
                    try ProfileKey.replace(session, account: destination, accessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                }
                try record.save(group: contactHostingKey)
                try GroupJoinHostingRecord.remove(group: key)
            } catch { continue }
        }
    }

    var pendingContactReviews: [PublicGroupReview] {
        let deciding = Set(contactInvitations.decisions.map(\.id))
        return contactInvitations.reviews.filter { !deciding.contains($0.id) }
    }

    var hasContactInvitationsToManage: Bool {
        contactInvitations.links.contains(where: \.reviewable) ||
            !pendingContactReviews.isEmpty || !contactInvitations.decisions.isEmpty
    }

    private var hostingRenewalKeys: [String] {
        guard let own = identityID else { return [] }
        let groups = (try? store?.groups()) ?? []
        return Array(Set([contactHostingKey, defaultGroupHostingKey] + groups.filter { $0.owner == own && !$0.closed }.map { groupHostingKey(for: $0.id) })).filter {
            guard let record = GroupJoinHostingRecord.load(group: $0) else { return false }
            return record.user != nil && record.token != nil && record.webURL != nil
        }
    }

    var hasHostingRenewals: Bool { !hostingRenewalKeys.isEmpty }

    func tickHostingRenewals() async {
        guard identityID != nil, .now >= nextHostingRenewalPoll else { return }
        nextHostingRenewalPoll = .now.addingTimeInterval(3600)
        for key in hostingRenewalKeys {
            guard !Task.isCancelled else { return }
            await PythonAnywhereAutoRenewal.check(group: key)
            await PythonAnywhereAutoRenewal.refreshStatus(group: key)
        }
    }

    private func persistContactInvitations(_ state: PublicContactInvitations, own: String) throws {
        guard identityID == own else { throw GroupJoinError.access }
        try state.save(own: own)
        contactInvitations = state
    }

    func refreshContactHostingExpiry(force: Bool = true, interval: TimeInterval = 24 * 3600) async throws -> GroupJoinHostingRecord {
        guard let record = sharedHosting, record.user != nil, record.token != nil else { throw GroupJoinError.server }
        guard !contactExpiryBusy else { return record }
        contactExpiryBusy = true
        defer { contactExpiryBusy = false }
        let key = contactHostingKey
        let updated = try await record.refreshedExpiry(force: force, interval: interval)
        guard key == contactHostingKey, var current = sharedHosting,
              current.origin == record.origin, current.user == record.user,
              current.token == record.token, current.provision == record.provision else { throw GroupJoinError.conflict }
        current.expiry = updated.expiry
        current.lastExpiryCheck = updated.lastExpiryCheck
        try current.save(group: key)
        return current
    }

    func createContactLink(duration: GroupJoinDuration, name: String) async throws -> PublicGroupLink {
        let (crypto, admin) = try groupJoinIdentity(name: name)
        guard let hosting = contactHosting else { throw GroupJoinError.server }
        guard !contactBrokerBusy else { throw GroupJoinError.conflict }
        contactBrokerBusy = true
        defer { contactBrokerBusy = false }
        let client = PublicGroupJoinClient()
        if let active = contactInvitations.links.first(where: \.active) { return active }
        try await PythonAnywhereHosting.check(hosting.origin, contact: true)
        let draft: PublicGroupLink
        if let saved = contactInvitations.links.first(where: \.creating) {
            guard try GroupJoinAddress.parse(saved.url).origin == hosting.origin, saved.duration == duration.rawValue else {
                throw GroupJoinError.conflict
            }
            draft = saved
        } else {
            draft = try client.draftContact(origin: hosting.origin, admin: admin, duration: duration, crypto: crypto)
            var state = contactInvitations
            state.links.removeAll { !$0.creating && !$0.reviewable }
            guard state.links.count < 64 else { throw GroupJoinError.capacity }
            state.links.append(draft)
            try persistContactInvitations(state, own: crypto.id)
        }
        do {
            let link = try await client.create(draft, group: String(crypto.id.prefix(32)), provision: hosting.provision, crypto: crypto)
            var state = contactInvitations
            state.links = state.links.map { $0.url == link.url ? link : $0 }
            if link.expires == nil { state.automatic = false }
            try persistContactInvitations(state, own: crypto.id)
            return link
        } catch GroupJoinError.http(403, _) {
            var state = contactInvitations
            state.links.removeAll { $0.url == draft.url && $0.creating }
            try persistContactInvitations(state, own: crypto.id)
            throw GroupJoinError.http(403, "provisioning_required")
        }
    }

    func revokeContactLink(_ link: PublicGroupLink) async throws {
        guard let crypto, contactInvitations.links.contains(link), !contactBrokerBusy else { throw GroupJoinError.access }
        contactBrokerBusy = true
        defer { contactBrokerBusy = false }
        let revoked = try await PublicGroupJoinClient().revoke(link, crypto: crypto)
        var state = contactInvitations
        state.links = state.links.map { $0.url == revoked.url ? revoked : $0 }
        state.automatic = false
        try persistContactInvitations(state, own: crypto.id)
    }

    func setAutomaticContactApproval(_ enabled: Bool) throws {
        guard let own = identityID, !enabled || contactInvitations.links.contains(where: {
            $0.active && $0.expires != nil
        }) else { throw GroupJoinError.access }
        var state = contactInvitations
        state.automatic = enabled
        try persistContactInvitations(state, own: own)
    }

    func saveContactInvitation(_ invite: Invitation, mutual: Bool = false) throws {
        guard let own = identityID else { throw ImportError.invalid }
        try localChange { try $0.saveVerifiedContact(invite, own: own, mutual: mutual) }
        if mutual && !invite.isPostQuantum { direct?.request(invite.id) }
    }

    func applyToContact(_ preview: PublicGroupPreview, name: String) async throws {
        let (crypto, guest) = try groupJoinIdentity(name: name)
        guard preview.address.contact, preview.descriptor.contact == true, !contactBrokerBusy else { throw GroupJoinError.conflict }
        contactBrokerBusy = true
        defer { contactBrokerBusy = false }
        let outgoing: PublicContactApplication
        if let prior = contactInvitations.applications.first(where: {
            $0.descriptor.admin.id == preview.descriptor.admin.id && ["unsent", "pending"].contains($0.application.state)
        }) {
            guard prior.descriptor.admin.signingKey == preview.descriptor.admin.signingKey else { throw GroupJoinError.link }
            outgoing = prior
        } else {
            let client = PublicGroupJoinClient()
            let application = try client.application(for: preview, guest: guest, crypto: crypto)
            outgoing = .init(descriptor: preview.descriptor, application: application, created: .now)
            var state = contactInvitations
            state.applications.removeAll { $0.application.state == "approved" || $0.created.addingTimeInterval(30 * 86400) < .now }
            guard state.applications.count < 64 else { throw GroupJoinError.capacity }
            state.applications.append(outgoing)
            try persistContactInvitations(state, own: crypto.id)
        }
        try await updateContactApplication(outgoing, crypto: crypto)
    }

    func decideContactApplication(_ review: PublicGroupReview, approve: Bool) async throws {
        guard let crypto, !contactBrokerBusy,
              contactInvitations.reviews.contains(review) else { throw GroupJoinError.conflict }
        if approve && !diskSignedIn { throw GroupJoinError.disk }
        contactBrokerBusy = true
        defer { contactBrokerBusy = false }
        let decision = PublicGroupDecision(review: review, approve: approve)
        try queueContactDecision(decision, own: crypto.id)
        try await sendContactDecision(decision, crypto: crypto)
    }

    private func queueContactDecision(_ decision: PublicGroupDecision, own: String) throws {
        var state = contactInvitations
        if let prior = state.decisions.first(where: { $0.id == decision.id }) {
            guard prior == decision else { throw GroupJoinError.conflict }
        } else { state.decisions.append(decision) }
        try persistContactInvitations(state, own: own)
    }

    private func sendContactDecision(_ decision: PublicGroupDecision, crypto: CloudCrypto) async throws {
        guard contactInvitations.decisions.contains(decision), identityID == crypto.id else { throw GroupJoinError.access }
        if decision.approve {
            guard diskSignedIn else { throw GroupJoinError.disk }
            try saveContactInvitation(decision.review.guest)
        }
        do {
            try await PublicGroupJoinClient().decide(decision, crypto: crypto)
        } catch GroupJoinError.http(let code, let reason) where ["application_not_found", "link_not_found", "link_inactive", "decision_conflict", "owner_required"].contains(reason) {
            var state = contactInvitations
            state.decisions.removeAll { $0.id == decision.id }
            state.reviews.removeAll { $0.id == decision.id }
            try persistContactInvitations(state, own: crypto.id)
            throw GroupJoinError.http(code, reason)
        }
        if decision.approve { try saveContactInvitation(decision.review.guest, mutual: true) }
        var state = contactInvitations
        state.decisions.removeAll { $0.id == decision.id }
        state.reviews.removeAll { $0.id == decision.id }
        try persistContactInvitations(state, own: crypto.id)
    }

    private func updateContactApplication(_ outgoing: PublicContactApplication, crypto: CloudCrypto) async throws {
        var result: String
        do {
            result = try await PublicGroupJoinClient().updateContact(outgoing, crypto: crypto)
        } catch GroupJoinError.http(let code, let reason) where code == 410 || (code == 409 && reason == "application_exists") {
            result = "closed"
        }
        if result == "approved" { try saveContactInvitation(outgoing.descriptor.admin, mutual: true) }
        var state = contactInvitations
        guard let index = state.applications.firstIndex(where: { $0.id == outgoing.id }) else { return }
        state.applications[index].application.state = result
        try persistContactInvitations(state, own: crypto.id)
    }

    func refreshContactInvitations() async {
        guard let crypto, diskSignedIn, !contactBrokerBusy else { return }
        contactBrokerBusy = true
        defer { contactBrokerBusy = false }
        var issue = ""
        for decision in contactInvitations.decisions.prefix(4) {
            do { try await sendContactDecision(decision, crypto: crypto) }
            catch { issue = error.localizedDescription }
        }
        let pending = contactInvitations.applications.filter { ["unsent", "pending"].contains($0.application.state) }
        if !pending.isEmpty {
            let batch = (0..<min(4, pending.count)).map { pending[(contactApplicantCursor + $0) % pending.count] }
            contactApplicantCursor = (contactApplicantCursor + batch.count) % pending.count
            for outgoing in batch {
                do { try await updateContactApplication(outgoing, crypto: crypto) }
                catch { issue = error.localizedDescription }
            }
        }
        let links = contactInvitations.links.filter(\.reviewable)
        if !links.isEmpty {
            let batch = (0..<min(4, links.count)).map { links[(contactReviewCursor + $0) % links.count] }
            contactReviewCursor = (contactReviewCursor + batch.count) % links.count
            for link in batch {
                do {
                    let reviews = try await PublicGroupJoinClient().reviews(link, group: String(crypto.id.prefix(32)), crypto: crypto)
                    var state = contactInvitations
                    state.reviews.removeAll { $0.url == link.url }
                    state.reviews += reviews
                    try persistContactInvitations(state, own: crypto.id)
                    if state.automatic, contactHosting != nil, link.active, link.expires != nil {
                        for review in reviews.prefix(4) where !state.decisions.contains(where: { $0.id == review.id }) {
                            let decision = PublicGroupDecision(review: review, approve: true)
                            try queueContactDecision(decision, own: crypto.id)
                            try await sendContactDecision(decision, crypto: crypto)
                        }
                    }
                } catch { issue = error.localizedDescription }
            }
        }
        contactInvitationIssue = issue
    }

    func tickContactInvitations() async {
        guard .now >= nextContactBrokerPoll else { return }
        nextContactBrokerPoll = .now.addingTimeInterval(15)
        if .now >= nextContactExpiryPoll, let record = sharedHosting, record.user != nil, record.token != nil,
           record.lastExpiryCheck.map({ Date.now.timeIntervalSince($0) >= 24 * 3600 }) ?? true {
            nextContactExpiryPoll = .now.addingTimeInterval(24 * 3600)
            _ = try? await refreshContactHostingExpiry(force: false, interval: 24 * 3600)
        }
        guard !contactInvitations.links.isEmpty || !contactInvitations.applications.isEmpty ||
              !contactInvitations.decisions.isEmpty else { return }
        await refreshContactInvitations()
    }

    #endif

    func createGroupLink(group id: String, origin: String, duration: GroupJoinDuration, provision: String,
                         name: String) async throws -> PublicGroupLink {
        let (crypto, admin) = try groupJoinIdentity(name: name)
        guard let group = try store?.group(id), group.owner == crypto.id, !group.closed, !group.invited else {
            throw GroupJoinError.access
        }
        guard groupBrokerBusy.insert(id).inserted else { throw GroupJoinError.conflict }
        defer { groupBrokerBusy.remove(id) }
        let client = PublicGroupJoinClient()
        let server = try GroupJoinAddress.server(origin)
        if let active = group.publicLinks?.first(where: \.active) { return active }
        let draft: PublicGroupLink
        if let previous = group.publicLinks?.first(where: \.creating) {
            guard try GroupJoinAddress.parse(previous.url).origin == server, previous.duration == duration.rawValue else {
                throw GroupJoinError.conflict
            }
            draft = previous
        } else {
            draft = try client.draft(group: group, origin: server, admin: admin, duration: duration, crypto: crypto)
            try localChange { try $0.savePublicLink(draft, group: id, own: crypto.id) }
        }
        do {
            let link = try await client.create(draft, group: id, provision: provision, crypto: crypto)
            try localChange { try $0.savePublicLink(link, group: id, own: crypto.id) }
            return link
        } catch GroupJoinError.http(403, "provisioning_required") {
            try localChange { try $0.discardPublicLinkDraft(draft.url, group: id, own: crypto.id) }
            throw GroupJoinError.http(403, "provisioning_required")
        }
    }

    func revokeGroupLink(_ link: PublicGroupLink, group id: String) async throws {
        guard let crypto, try store?.group(id)?.owner == crypto.id else { throw GroupJoinError.access }
        guard groupBrokerBusy.insert(id).inserted else { throw GroupJoinError.conflict }
        defer { groupBrokerBusy.remove(id) }
        let result = try await PublicGroupJoinClient().revoke(link, crypto: crypto)
        try localChange { try $0.savePublicLink(result, group: id, own: crypto.id) }
    }

    func applyToGroup(_ preview: PublicGroupPreview, name: String) async throws {
        let (crypto, guest) = try groupJoinIdentity(name: name)
        guard !preview.address.contact else { throw GroupJoinError.link }
        let id = preview.descriptor.group
        guard groupBrokerBusy.insert(id).inserted else { throw GroupJoinError.conflict }
        defer { groupBrokerBusy.remove(id) }
        let client = PublicGroupJoinClient()
        let application: PublicGroupApplication
        if let current = try store?.group(id), let queued = current.publicApplication,
           queued.url == preview.address.link, queued.state != "declined", queued.state != "closed" {
            application = queued
        } else {
            application = try client.application(for: preview, guest: guest, crypto: crypto)
            try localChange { try $0.preparePublicApplication(application, preview: preview, own: crypto.id) }
        }
        try await updateGroupApplication(application, group: id, crypto: crypto)
    }

    func groupJoinReviews(group id: String) async throws -> [PublicGroupReview] {
        guard let crypto, let group = try store?.group(id), group.owner == crypto.id, !group.closed else {
            throw GroupJoinError.access
        }
        let client = PublicGroupJoinClient()
        var result: [PublicGroupReview] = []
        for link in (group.publicLinks ?? []).filter(\.reviewable) {
            do {
                result += try await client.reviews(link, group: id, crypto: crypto)
            } catch GroupJoinError.http(404, _) where !link.active {}
        }
        let count = result.count
        if groupJoinReviewCounts[id] != count { groupJoinReviewCounts[id] = count }
        return result
    }

    func decideGroupApplication(_ review: PublicGroupReview, group id: String, approve: Bool) async throws {
        guard let crypto else { throw GroupJoinError.access }
        if approve && !diskSignedIn { throw GroupJoinError.disk }
        guard groupBrokerBusy.insert(id).inserted else { throw GroupJoinError.conflict }
        defer { groupBrokerBusy.remove(id) }
        let decision = PublicGroupDecision(review: review, approve: approve)
        try localChange { try $0.queuePublicDecision(decision, group: id, own: crypto.id) }
        try await sendGroupDecision(decision, group: id, crypto: crypto)
        if let count = groupJoinReviewCounts[id], count > 0 { groupJoinReviewCounts[id] = count - 1 }
    }

    func tickGroupInvitations() async {
        guard let crypto, diskSignedIn, .now >= nextGroupBrokerPoll else { return }
        nextGroupBrokerPoll = .now.addingTimeInterval(20)
        let groups = (try? store?.groups()) ?? []
        let reviewable = groups.filter { $0.owner == crypto.id && $0.publicLinks?.contains(where: \.reviewable) == true }
        if !reviewable.isEmpty {
            let group = reviewable[groupReviewCursor % reviewable.count]
            groupReviewCursor = (groupReviewCursor + 1) % reviewable.count
            if !groupBrokerBusy.contains(group.id) { _ = try? await groupJoinReviews(group: group.id) }
        }
        let pending = groups.filter {
            if let application = $0.publicApplication, ["unsent", "pending"].contains(application.state) { return true }
            return $0.owner == crypto.id && !$0.closed && $0.publicDecisions?.isEmpty == false
        }
        guard !pending.isEmpty else { return }
        let group = pending[groupBrokerCursor % pending.count]
        groupBrokerCursor = (groupBrokerCursor + 1) % pending.count
        guard groupBrokerBusy.insert(group.id).inserted else { return }
        defer { groupBrokerBusy.remove(group.id) }
        if let application = group.publicApplication {
            try? await updateGroupApplication(application, group: group.id, crypto: crypto)
        } else if let decision = group.publicDecisions?.first {
            try? await sendGroupDecision(decision, group: group.id, crypto: crypto)
        }
    }

    private func updateGroupApplication(_ application: PublicGroupApplication, group: String, crypto: CloudCrypto) async throws {
        do {
            let state = try await PublicGroupJoinClient().update(application, crypto: crypto)
            if application.state != state {
                try localChange { try $0.updatePublicApplication(group, request: application.id, state: state) }
            }
        } catch GroupJoinError.http(let code, let reason) where code == 410 || (code == 409 && reason == "application_exists") {
            try localChange { try $0.updatePublicApplication(group, request: application.id, state: "closed") }
            throw GroupJoinError.http(code, reason)
        }
    }

    private func sendGroupDecision(_ decision: PublicGroupDecision, group: String, crypto: CloudCrypto) async throws {
        do {
            try await PublicGroupJoinClient().decide(decision, crypto: crypto)
        } catch GroupJoinError.http(let code, let reason) where [404, 409].contains(code) {
            try localChange { try $0.finishPublicDecision(decision, group: group, own: crypto.id, accepted: false) }
            throw GroupJoinError.http(code, reason)
        }
        try localChange { try $0.finishPublicDecision(decision, group: group, own: crypto.id) }
    }
}
