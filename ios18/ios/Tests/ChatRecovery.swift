import CryptoKit
import Foundation
import SwiftData

@MainActor
private final class TestPairing: PairingMailboxClient {
    let operatorID: String
    var pairingNonce: String? = String(repeating: "a", count: 32)
    var sent = false
    var received: String?
    init(_ operatorID: String) { self.operatorID = operatorID }
    func pairingOutbound(peer: String) -> (nonce: String, data: String)? {
        guard peer == operatorID, !sent, let nonce = pairingNonce else { return nil }
        return (nonce, "request")
    }
    func pairingSent(_ nonce: String) { sent = pairingNonce == nonce }
    func shouldPollPairing(peer: String) -> Bool { sent && peer == operatorID }
    func acceptPairingReply(_ value: String, from peer: String, allowUnsignedDecline: Bool) async {
        guard peer == operatorID else { return }
        received = value
        pairingNonce = nil
    }
}

private final class TestMailbox: CloudMailbox {
    var listing: [CloudMailboxEntry]?
    var cap = 1000
    var requests = [(Int, Int)]()
    var rateLimited = false

    func mailboxPage(publicURL: String, path: String, offset: Int, limit: Int) async throws -> MailboxPage {
        if rateLimited { throw DiskError(status: 429) }
        if let listing {
            requests.append((offset, limit))
            let rows = listing.dropFirst(offset).prefix(min(limit, cap))
            return MailboxPage(entries: Array(rows), total: listing.count)
        }
        let names = try await list(publicURL: publicURL, path: path, offset: offset)
        return MailboxPage(entries: names.map { .init(name: $0, size: nil) }, total: nil)
    }

    var offline = false
    var lostAcknowledgements = false
    var unavailableObjects = Set<String>()
    var beforeDownload: ((String) async throws -> Void)?
    var timedOutListURLs = Set<String>()
    var objects: [String: Data] = [:]
    private var folders = Set<String>()

    func ensure(_ path: String) async throws {
        if offline { throw URLError(.notConnectedToInternet) }
        folders.insert(path)
    }

    private func local(_ publicURL: String, _ path: String) -> String {
        "app:/" + publicURL.split(separator: "/").last! + path
    }

    func list(publicURL: String, path: String, offset: Int) async throws -> [String] {
        if offline { throw URLError(.notConnectedToInternet) }
        if timedOutListURLs.contains(publicURL) { throw URLError(.timedOut) }
        let root = local(publicURL, path)
        guard folders.contains(root) else { throw DiskError(status: 404) }
        return Array(objects.keys.filter { $0.hasPrefix(root + "/") }.sorted()
            .dropFirst(offset).prefix(DiskAPI.pageSize).map { String($0.dropFirst(root.count + 1)) })
    }

    func download(publicURL: String, path: String) async throws -> Data {
        let key = local(publicURL, path)
        try await beforeDownload?(path)
        guard !unavailableObjects.contains(key), let data = objects[key] else { throw DiskError(status: 404) }
        return data
    }

    func upload(path: String, bytes: Data) async throws {
        if offline { throw URLError(.notConnectedToInternet) }
        if lostAcknowledgements, path.split(separator: "/").last!.hasPrefix("ack-") { return }
        objects[path] = bytes
    }
}

@MainActor
private final class TestDirectTransport: DirectMessageTransport {
    var sent: [String] = []
    var attachmentBusy = false
    var attachmentAvailable = false
    var attachmentFailed = false
    var ready = false
    var capacity: Int?
    var signalingCount = 0
    var sendBeforeSignaling = false
    func outgoingReady(peer: String) -> Bool { ready }
    func request(_ peer: String) {}
    func attachmentState(eventID: String, peer: String) -> DirectAttachmentState {
        if attachmentFailed { return .failed }
        if attachmentBusy { return .busy }
        return attachmentAvailable ? .ready : .unavailable
    }
    func send(_ event: ChatEvent, to peer: Invitation) -> Bool {
        if signalingCount == 0 { sendBeforeSignaling = true }
        if let capacity, sent.count >= capacity { return false }
        if event.attachment != nil { attachmentBusy = true }
        sent.append(event.id)
        return true
    }
    func exchange(peer: Invitation, crypto: CloudCrypto, store: ChatStore, files: Set<String>,
                  read: (String) async throws -> CloudPayload,
                  write: (String, CloudPayload) async throws -> Void) async { signalingCount += 1 }
    func stop() {}
}

@main
struct ChatRecovery {
    @MainActor
    static func main() async throws {
        do {
            let series = ["disk", "yggdrasil", "disk", "webrtc"].enumerated().map {
                HistorySeries(author: "peer", time: 120_000 + Int64($0.offset) * 1000, forwarded: false, routes: [$0.element])
            }
            let common = AlbumReactions.common([["a": ["❤️", "🌊"], "b": ["🌊"]], ["a": ["❤️"], "c": ["🌊"]]])
            precondition(common == ["a": ["❤️"]])
            let waiting = HistorySeries(author: "peer", time: 125_000, forwarded: false, routes: [])
            precondition(HistorySeries.marks(series + [waiting], grouping: true, eachTime: false).last?.routes.isEmpty == true)
            let marks = HistorySeries.marks(series, grouping: true, eachTime: false)
            precondition(marks.map(\.hasNext) == [true, true, true, false])
            precondition(marks.last?.routes == ["disk", "yggdrasil", "webrtc"])
            let separate = HistorySeries.marks(series, grouping: false, eachTime: false)
            precondition(separate.allSatisfy { !$0.joined && !$0.hasNext })
            let boundary = HistorySeries(author: "peer", time: 180_000, forwarded: false, routes: [])
            let other = HistorySeries(author: "other", time: 181_000, forwarded: false, routes: ["disk"])
            let fresh = HistorySeries.marks(series + [boundary, other], grouping: true, eachTime: false)
            precondition(!fresh[4].joined && !fresh[5].joined && fresh[4].routes.isEmpty)
            let grouped = HistorySeries.marks(series, grouping: true, eachTime: true)
            precondition(grouped.last?.routes == ["webrtc"])
            print("PASS: grouped routes preserve order and deduplicate, row boundaries and individual timestamps.")
            let steps = (0...4).map { PetGait.frame(distance: Double($0 * 8), running: false) }
            let runs = (0...4).map { PetGait.frame(distance: Double($0 * 12), running: true) }
            precondition(steps == [0, 1, 2, 3, 0] && runs == [4, 5, 6, 7, 4])
            print("PASS: walking and running cycles follow distance.")
            let signatures: [DancerScene] = [.firefly, .juggle, .stars, .hide, .flower, .ribbon]
            for index in signatures.indices {
                precondition(DancerScene.tap(character: index, index: 4) == signatures[index])
                precondition(DancerScene.tap(character: index, index: 5) == .yoYo)
                precondition(DancerScene.tap(character: index, index: 8) == .sit)
                precondition(DancerScene.tap(character: index, index: 9) == DancerScene.tap(character: index, index: 0))
            }
            precondition(DancerScene.yoYo.steps.map(\.scene) == [.lookAround, .yoYo, .catchToy, .curtsy])
            precondition(DancerScene.starCatch.steps.map(\.scene) == [.stars, .starCatch, .shy])
            precondition(DancerScene.dances.count == 4 && DancerScene.dances.allSatisfy { $0.count == 8 })
            for scene in DancerScene.allCases {
                for step in scene.steps {
                    precondition(step.duration > 0)
                    for i in 0...100 {
                        if let frame = step.scene.motionFrame(Double(i) / 100) {
                            precondition((0...7).contains(frame))
                        }
                    }
                }
            }
            print("PASS: six dancer interaction sequences, four dance styles and valid atlas frames.")
            let profile = UUID().uuidString
            let pets = ConversationPets()
            pets.activate(profile)
            defer { UserDefaults.standard.removeObject(forKey: "conversationPets.v1." + profile) }
            pets.enable(.cat, true)
            pets.enable(.octopus, true)
            pets.enable(.dancer, true)
            pets.toggle(.cat)
            pets.toggle(.dancer)
            pets.choose(5)
            pets.toggle(.dancer)
            precondition(pets.preferences.visible == [.cat])
            let restored = ConversationPets()
            restored.activate(profile)
            precondition(restored.preferences.visible == [.cat] && restored.preferences.character == 5)
            restored.toggle(.dancer)
            restored.enable(.octopus, false)
            precondition(restored.preferences.visible == [.cat, .dancer])
            let row = CGRect(x: 20, y: 200, width: 134, height: 54)
            restored.update("row", row)
            restored.sit("row")
            restored.update("row", row.offsetBy(dx: 4, dy: -22))
            precondition(restored.seat == row.offsetBy(dx: 4, dy: -22))
            restored.update("row", nil)
            precondition(restored.seat == nil)
            restored.update("row", row)
            let start = Date(timeIntervalSince1970: 100)
            restored.inspect("row", start: start)
            let wipe = restored.dust!
            precondition(wipe.hand(at: start).x == row.minX)
            precondition(wipe.hand(at: start.addingTimeInterval(0.1)).y > row.midY)
            precondition(wipe.hand(at: start.addingTimeInterval(0.3)).y < row.midY)
            precondition(wipe.hand(at: start.addingTimeInterval(2)).x == row.maxX)
            restored.update("row", row.offsetBy(dx: 0, dy: 2))
            precondition(restored.dust == nil)
            print("PASS: dust follows hand movement and stops when the row scrolls.")
            restored.activate(nil)
            precondition(restored.preferences.visible.isEmpty)
            print("PASS: independent pet controls, hidden character selection, profile restore and tracking the seated row.")
            let levels: [Double] = (0..<600).map { $0 % 25 == 0 ? 1 : 0 }
            let bpm = MusicTempo.estimate(levels)
            precondition(abs((bpm ?? 0) - 120) < 1)
            precondition(MusicTempo.estimate(Array(repeating: 0, count: 600)) == nil)
            var phase = MusicTempo.Phase()
            phase.update(at: 3, bpm: bpm)
            let before = phase.value(at: 8)
            phase.update(at: 8, bpm: 90)
            precondition(phase.value(at: 8) == before)
            phase.update(at: 8, bpm: nil)
            precondition(phase.value(at: 10) == before + 3 && phase.value(at: 7) == before - 1.5)
            print("PASS: 120 BPM attack correlation, silence, tempo continuity and seek.")
        }

        let directory = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        let model = Schema([ChatRecord.self, DiskReceipt.self])
        let storageKey = SymmetricKey(data: Data(repeating: 3, count: 32))
        if CommandLine.arguments.count == 4, let count = Int(CommandLine.arguments[3]), count > 0 {
            let config = ModelConfiguration(schema: model, url: directory.appendingPathComponent("scale-\(count).store"),
                                            cloudKitDatabase: .none)
            if CommandLine.arguments[2] == "seed" {
                try seed(model: model, config: config, key: storageKey, count: count)
            } else {
                try scale(model: model, config: config, key: storageKey, count: count)
            }
            return
        }
        do {
            let clock = Date.now
            let nowMS = Int64(clock.timeIntervalSince1970 * 1000)
            let nonce = UUID().uuidString.lowercased()
            let readiness = DirectReadiness(nonce: nonce, createdAt: nowMS, available: nil)
            let control = YggRtcControl(readiness: readiness)
            let packet = try control.packet()
            precondition(YggRtcControl.decode(packet, at: clock)?.id == nonce)
            let stale = DirectReadiness(nonce: nonce, createdAt: nowMS - 80_000, available: nil)
            precondition(!stale.valid(at: clock) && stale.valid(at: clock, remote: true))
            precondition(!stale.valid(at: clock.addingTimeInterval(20), remote: true))
            let signal = InternetSignal(session: UUID().uuidString.lowercased(), offer: true, createdAt: nowMS,
                                        sdp: "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n", readinessNonce: nonce)
            precondition(signal.valid(at: clock))
            precondition(!YggRtcControl(readiness: readiness, signal: signal).valid(at: clock))
            let arbiter = DirectRouteArbiter()
            arbiter.sample("peer", route: .webRTC, rtt: 150, measuredAt: 1)
            precondition(arbiter.choose(peer: "peer", rtc: true, yggAvailable: false, priority: "AUTO", time: 1) == .webRTC)
            arbiter.sample("peer", route: .yggdrasil, rtt: 10, measuredAt: 2)
            precondition(arbiter.choose(peer: "peer", rtc: true, yggAvailable: true, priority: "AUTO", time: 2) == .webRTC)
            precondition(arbiter.choose(peer: "peer", rtc: true, yggAvailable: true, priority: "AUTO", time: 10) == .webRTC)
            arbiter.sample("peer", route: .yggdrasil, rtt: 10, measuredAt: 11)
            precondition(arbiter.choose(peer: "peer", rtc: true, yggAvailable: true, priority: "AUTO", time: 11) == .yggdrasil)
            precondition(arbiter.acquire(peer: "peer", event: "one", route: .yggdrasil, timeout: 30))
            precondition(!arbiter.acquire(peer: "peer", event: "two", route: .webRTC, timeout: 30))
            arbiter.release("one", route: .yggdrasil)
            precondition(arbiter.acquire(peer: "peer", event: "two", route: .webRTC, timeout: 30))
            print("PASS: RTC control wire, remote clock tolerance, hysteresis, and exclusive direct claims.")
        }
        let inactiveSession = CloudSession()
        let checked = await inactiveSession.tick(contacts: [], name: "Test")
        precondition(!checked)
        print("PASS: an uninitialized session cannot report a successful background refresh.")
        let mailbox = TestMailbox()

        func store(_ name: String) throws -> ChatStore {
            let config = ModelConfiguration(schema: model, url: directory.appendingPathComponent(name + ".store"),
                                            cloudKitDatabase: .none)
            let container = try ModelContainer(for: model, configurations: [config])
            let context = ModelContext(container)
            context.autosaveEnabled = false
            return ChatStore(context: context, key: storageKey)
        }

        func identity(_ byte: UInt8) throws -> CloudCrypto {
            try CloudCrypto(signing: .init(rawRepresentation: Data(repeating: byte, count: 32)),
                            encryption: .init(rawRepresentation: Data(repeating: byte + 1, count: 32)),
                            keyID: UInt32(byte))
        }

        func account(_ name: String) -> DiskAccount {
            DiskAccount(token: "synthetic", path: "app:/submarine-\(name)",
                        publicURL: "https://disk.yandex.ru/d/submarine-\(name)")
        }

        func invitation(_ name: String, _ crypto: CloudCrypto, _ own: String) throws -> Invitation {
            let link = try Invitation.create(name: name, hosts: [], key: crypto.signing,
                                             cloud: (account(name).publicURL, crypto.publicKey))
            return try Invitation.parse(link, own: own)
        }

        let alice = try identity(4)
        let bob = try identity(7)
        do {
            let album = ChatEvent.identifier()
            let file = OutgoingFile(name: "test.jpg", mime: "image/jpeg", bytes: Data([1, 2, 3]))
            let plan = AlbumPlan(ratios: [100, 100, 50], position: 2)
            precondition(plan.encoded == "photo-v1:100.100.50:2")
            let part = GroupWire.AlbumPart(id: album, position: 2, layout: plan.encoded)
            let wire = GroupWire(op: "say", group: ChatEvent.identifier(), members: [part.token])
            precondition(wire.albumPart(file: file.reference) == part)
            precondition(GroupWire(op: "say", group: wire.group, members: [part.token + "0"]).albumPart(file: file.reference) == nil)
            precondition(AlbumPlan.consistent([plan, plan]) == nil)
            precondition(AlbumPlan.consistent([plan, nil]) == nil)
            for invalid in ["photo-v1:29.100:0", "photo-v1:100.301:1", "photo-v1:100:0", "photo-v1:100.100:2", "photo-v1:100..100:1"] {
                precondition(AlbumPlan(invalid) == nil)
            }
            for count in 2...10 {
                let ratios = (0..<count).map { [100, 112, 50, 180, 90][$0 % 5] }
                let frames = AlbumPlan.slots(ratios, width: 270, gap: 6)
                precondition(frames.count == count && frames.allSatisfy { $0.minX >= 0 && $0.maxX <= 270 && $0.height > 0 })
                for i in frames.indices {
                    for j in frames.indices where i != j { precondition(!frames[i].intersects(frames[j])) }
                    let one = AlbumPlan(ratios: ratios, position: i)
                    precondition(AlbumPlan(one.encoded) == one)
                    let remaining = AlbumPlan.visible([one], cancelled: [ (i + 1) % count ])
                    precondition(count == 2 ? remaining == nil : remaining?.first?.ratios.count == count - 1)
                }
            }
            let frames = AlbumPlan.slots(plan.ratios, width: 270, gap: 6)
            precondition(frames[2].minX > frames[0].minX && frames[2].maxY == frames[1].maxY)
            print("PASS: album markers, invalid layouts, mixed 2–10 photo grids, tall slot and cancellation reindexing.")
            let sender = try store("album-sender")
            let recipient = try store("album-recipient")
            let photos = (0..<3).map { i in
                ChatEvent(peer: bob.id, own: alice.id, text: i == 0 ? "Caption" : "", attachment: file.reference,
                          albumId: album, photoPlan: AlbumPlan(ratios: plan.ratios, position: i).encoded)
            }
            for event in photos { try sender.queue(event, file: file.bytes) }
            let sent = try sender.page(peer: bob.id)
            try sender.deleteMessages([sent.first { $0.id == photos[1].id }!], own: alice.id)
            let outbox = try sender.outbox(peer: bob.id, now: .now).map(sender.decode)
            precondition(outbox.count == 3 && !outbox.contains(photos[1]))
            let cancel = outbox.first { $0.kind == "DELETE" }!
            precondition(cancel.photoCancellation?.position == 1 && cancel.revision == 1)
            for event in [photos[2], cancel, cancel, photos[1], photos[0], photos[2]] {
                _ = try recipient.importPacket(.init(packet: .init(name: "Peer", event: event, attachment: event.attachment == nil ? nil : file.bytes)),
                                               peer: alice.id, own: bob.id, marker: nil)
            }
            let restored = try store("album-recipient").page(peer: alice.id)
            precondition(Set(restored.map(\.id)) == [photos[0].id, photos[2].id])
            precondition(restored.allSatisfy { $0.cancelledPositions == [1] })
            print("PASS: personal cancellation frees the outbox, suppresses late duplicates and survives reopening the encrypted store.")
            let transfers = IncomingAttachmentTransfers()
            let fast = ChatEvent.identifier()
            transfers.beginVerified(chat: "peer", token: fast)
            transfers.end(chat: "peer", token: fast)
            transfers.beginVerified(chat: "peer", token: "anonymous")
            let ready = restored[0]
            transfers.beginVerified(chat: "peer", token: ready.id)
            transfers.beginVerified(chat: "peer", token: ready.id)
            precondition(transfers.pending.isEmpty)
            try await Task.sleep(for: .milliseconds(800))
            precondition(transfers.pending["peer"]?.map(\.id) == [ready.id])
            transfers.progress(chat: "peer", token: ready.id, fraction: 0.6)
            precondition(transfers.pending["peer"]?.first?.progress == 0.6)
            transfers.retry(chat: "peer", token: ready.id, marker: "verified")
            precondition(transfers.pending["peer"]?.first?.retryMarker == "verified")
            transfers.beginVerified(chat: "peer", token: ready.id)
            precondition(transfers.pending["peer"]?.first?.retryMarker == nil)
            transfers.finish(chat: "peer", target: .init(id: ready.id, position: ready.ordinal, reaction: ready.id))
            precondition(transfers.pending.isEmpty && transfers.replacing(chat: "peer", id: ready.id))
            precondition(!transfers.replacing(chat: "other", id: ready.id))
            print("PASS: verified progress, retry, cancellation, deduplication and chat isolation.")
        }
        do {
            let contactLink = try Invitation.create(name: "alice", hosts: [], key: alice.signing)
            let compactLink = try Invitation.create(name: "alice", hosts: [], key: alice.signing, compact: true)
            let address = try GroupJoinAddress.parse("https://groups.example/j/" + String(repeating: "a", count: 32))
            precondition(InvitationLink.find(in: "中文だけ") == nil)
            precondition(InvitationLink.find(in: "submarine://invite/中文") == nil)
            precondition(InvitationLink.find(in: "Приглашение: \(contactLink).") == contactLink)
            precondition(InvitationLink.find(in: "[Контакт](\(compactLink))") == compactLink)
            precondition(InvitationLink.find(in: "«\(address.link)»") == address.link)
            precondition(InvitationLink.find(in: "Группа: \(address.appLink)") == address.appLink)
            precondition(InvitationLink.find(in: "https://example.com/обычный-текст") == nil)
            print("PASS: copying contact and group invitations extracts links and rejects unrelated text.")
        }

        let aliceInvite = try invitation("alice", alice, bob.id)
        let bobInvite = try invitation("bob", bob, alice.id)
        do {
            let disk = TestMailbox()
            let recipient = try store("incoming-notices")
            let now = Date()
            let sync = CloudSync(mailbox: disk, store: recipient, crypto: bob, account: account("bob"), now: { now })
            let root = account("alice").path + "/" + CloudPayload.mailbox(sender: alice.id, recipient: bob.id)
            try await disk.ensure(root)
            let messages = (0..<4).map { _ in
                let text = (0..<400).map { _ in UUID().uuidString }.joined()
                return ChatEvent(peer: bob.id, own: alice.id, text: text)
            }
            let batch = CloudPayload(packets: messages.map { CloudPacket(name: "Alice", event: $0) })
            let envelope = try alice.seal(batch.encoded(), to: bobInvite)
            precondition(envelope.count > 16_384)
            let name = messages[0].id + ".bin"
            let incomplete = ChatEvent.identifier() + ".meta"
            let missing = ChatEvent.identifier() + ".bin"
            let modified = ISO8601DateFormatter().string(from: now)
            disk.listing = [name, incomplete, missing].map {
                CloudMailboxEntry(name: $0, size: envelope.count, modified: modified)
            }
            disk.objects[root + "/" + name] = envelope
            let transfers = IncomingAttachmentTransfers.shared
            var observed = Set<String>()
            disk.beforeDownload = { path in
                let file = (path as NSString).lastPathComponent
                guard [name, incomplete, missing].contains(file) else { return }
                observed.insert(file)
                try await Task.sleep(for: .milliseconds(800))
                precondition(transfers.pending[alice.id] == nil)
                if file == incomplete { throw SmallPacketIssue.incomplete }
            }
            try await sync.sync(peer: aliceInvite, name: "Bob") {}
            precondition(observed == [name, incomplete, missing])
            let saved = try recipient.page(peer: alice.id)
            precondition(saved.count == messages.count && transfers.pending[alice.id] == nil)
            precondition(sync.nextFreshRetry != nil)
            let file = OutgoingFile(name: "real.bin", mime: "application/octet-stream", bytes: Data(repeating: 3, count: 40_000))
            let event = ChatEvent(peer: bob.id, own: alice.id, text: "Файл", attachment: file.reference)
            let payload = CloudPayload(packet: .init(name: "Alice", event: event, attachment: file.bytes))
            let sealed = try alice.seal(payload.encoded(), to: bobInvite)
            let before = try recipient.directAttachmentStart(peer: alice.id, eventID: event.id, size: sealed.count)
            precondition(before == .receive)
            let fileName = event.id + ".bin"
            disk.listing = [.init(name: fileName, size: sealed.count, modified: modified)]
            disk.objects[root + "/" + fileName] = sealed
            disk.beforeDownload = { path in
                guard path.hasSuffix(fileName) else { return }
                try await Task.sleep(for: .milliseconds(800))
                precondition(transfers.pending[alice.id] == nil)
            }
            try await sync.sync(peer: aliceInvite, name: "Bob") {}
            let bytes = try recipient.attachment(eventID: event.id)
            precondition(bytes == file.bytes && transfers.pending[alice.id] == nil)
            let replay = try recipient.directAttachmentStart(peer: alice.id, eventID: event.id, size: sealed.count)
            let unrelated = try recipient.directAttachmentStart(peer: bob.id, eventID: event.id, size: sealed.count)
            let textID = try recipient.directAttachmentStart(peer: alice.id, eventID: messages[0].id, size: sealed.count)
            let invalid = try recipient.directAttachmentStart(peer: alice.id, eventID: "anonymous", size: sealed.count)
            precondition(replay == .alreadyStored && unrelated == .reject && textID == .reject && invalid == .reject)
            transfers.seen(chat: alice.id, id: event.id)
            let repeated = try recipient.importPacket(payload, peer: alice.id, own: bob.id, marker: "replayed")
            precondition(repeated == [event.id] && transfers.completed[alice.id]?.contains { $0.id == event.id } != true)
            print("PASS: large text, incomplete metadata, 404, real personal attachment and duplicate delivery.")
        }
        do {
            let client = TestPairing(bob.id)
            let channel = TestMailbox()
            let sync = CloudSync(mailbox: channel, store: try store("relay-mail"), crypto: alice, account: account("alice"))
            let nonce = client.pairingNonce!
            await sync.exchangePushPairing(peer: bobInvite, name: "Alice", relay: client)
            precondition(client.sent && client.received == nil && channel.objects.count == 2)
            let root = account("alice").path + "/" + CloudPayload.mailbox(sender: alice.id, recipient: bob.id)
            for name in ["push-pair-request.bin", "push-pair-request-\(nonce).bin"] {
                let payload = try CloudPayload.decode(bob.open(channel.objects[root + "/" + name]!, from: aliceInvite))
                precondition(payload.packet?.data == "request")
            }
            let response = CloudPayload(packet: CloudPacket(name: "Bob", controlData: "response"))
            let reply = account("bob").path + "/" + CloudPayload.mailbox(sender: bob.id, recipient: alice.id) + "/push-pair-reply-\(nonce).meta"
            channel.objects[reply] = try bob.seal(response.encoded(), to: aliceInvite)
            await sync.exchangePushPairing(peer: bobInvite, name: "Alice", relay: client)
            precondition(client.received == "response" && client.pairingNonce == nil)
            print("PASS: automatic Relay mailbox request and delayed response over encrypted cloud transport.")
        }
        do {
            let disk = TestMailbox()
            let database = try store("split-listing")
            let sync = CloudSync(mailbox: disk, store: database, crypto: alice, account: account("alice"))
            let names = ["fresh.bin", "ack-fresh.bin", "call-0-fresh.bin", CloudPayload.directFiles.first!]
            let fresh = names.map { CloudMailboxEntry(name: $0, size: 12) }
            let old = CloudMailboxEntry(name: "old.meta", size: nil, directory: true)
            let tail = CloudMailboxEntry(name: "old.bin", size: 12)
            for count in [28, 99, 100, 101, 7000, 6950, 7210, 101] {
                disk.cap = count > 1000 ? 800 : 1000
                disk.listing = Array(repeating: old, count: count) + fresh + Array(repeating: tail, count: 848)
                for pass in 0..<4 {
                    disk.requests.removeAll()
                    let client = pass < 3 ? sync : CloudSync(mailbox: disk, store: database, crypto: alice, account: account("alice"))
                    let pages = try await client.inboxPages(peer: bobInvite, remote: "/in", scope: "bob")
                    let hot = Set(pages.prefix(2).flatMap { $0.map(\.name) })
                    precondition(Set(names).isSubset(of: hot), "hidden files at \(count), pass \(pass)")
                    precondition(disk.requests.first?.1 == 100 && disk.requests.allSatisfy { $0.1 <= 1000 })
                    precondition(disk.requests.count <= 12)
                }
            }
            disk.listing = Array(repeating: old, count: 7852)
            _ = try await sync.inboxPages(peer: bobInvite, remote: "/in", scope: "bob")
            disk.listing!.append(contentsOf: fresh)
            let changed = try await sync.inboxPages(peer: bobInvite, remote: "/in", scope: "bob")
            precondition(changed.flatMap { $0 }.contains { $0.name == "fresh.bin" })
            disk.rateLimited = true
            do {
                _ = try await sync.inboxPages(peer: bobInvite, remote: "/in", scope: "bob")
                preconditionFailure("429 swallowed")
            } catch let error as DiskError { precondition(error.status == 429) }
            print("PASS: file head, calls, control and ack across split Disk pages, capped responses, cursor, inserts, deletes, restart and HTTP 429.")
        }
        let message = ChatEvent(peer: bob.id, own: alice.id, text: "Офлайн 🐈")
        do {
            let database = try store("alice")
            try database.queue(message)
            mailbox.offline = true
            let sync = CloudSync(mailbox: mailbox, store: database, crypto: alice, account: account("alice"))
            do {
                try await sync.sync(peer: bobInvite, name: "alice") {}
                preconditionFailure("An offline sync must report a failure")
            } catch is URLError {}
            let queued = try database.outbox(peer: bob.id, now: Date())
            precondition(queued.count == 1 && queued[0].attempt == 0)
        }

        do {
            let database = try store("direct-before-disk")
            let event = ChatEvent(peer: bob.id, own: alice.id, text: "Повторная доставка")
            try database.queue(event)
            let queued = try database.outbox(peer: bob.id, now: .now)
            try database.uploaded(queued[0], at: .now)
            let notDue = try database.outbox(peer: bob.id, now: .now)
            precondition(notDue.isEmpty)
            let sync = CloudSync(mailbox: mailbox, store: database, crypto: alice, account: account("alice"))
            let direct = TestDirectTransport()
            sync.direct = direct
            do {
                try await sync.sync(peer: bobInvite, name: "alice") {}
                preconditionFailure("Disk should still report offline")
            } catch is URLError {}
            precondition(direct.sent == [event.id], "An established direct route must send before Disk, including uploaded rows")
            print("PASS: direct delivery attempts existing queued rows before an unavailable Disk.")
        }

        mailbox.offline = false
        do {
            let database = try store("direct-attachment-queue")
            let isolated = TestMailbox()
            let sync = CloudSync(mailbox: isolated, store: database, crypto: alice, account: account("alice"))
            let direct = TestDirectTransport()
            direct.attachmentAvailable = true
            sync.direct = direct
            let file = OutgoingFile(name: "photo.jpg", mime: "image/jpeg", bytes: Data(repeating: 3, count: 100))
            let events = (0..<3).map { _ in ChatEvent(peer: bob.id, own: alice.id, text: "Фото", attachment: file.reference) }
            for event in events { try database.queue(event, file: file.bytes) }
            try await sync.sync(peer: bobInvite, name: "alice") {}
            precondition(direct.sent.count == 1)
            precondition(!isolated.objects.keys.contains { path in events.contains { path.hasSuffix($0.id + ".bin") } })
            direct.attachmentBusy = false
            direct.attachmentFailed = true
            try await sync.sync(peer: bobInvite, name: "alice") {}
            precondition(events.allSatisfy { event in isolated.objects.keys.contains { $0.hasSuffix(event.id + ".bin") } })
            print("PASS: busy direct attachment queue never falls through to Disk; failed route permits fallback.")
        }

        do {
            let database = try store("pressured-direct-queue")
            let isolated = TestMailbox()
            let sync = CloudSync(mailbox: isolated, store: database, crypto: alice, account: account("alice"))
            let direct = TestDirectTransport()
            direct.ready = true
            direct.capacity = 8
            sync.direct = direct
            let events = (0..<30).map { ChatEvent(peer: bob.id, own: alice.id, text: "Очередь \($0)") }
            for event in events { try database.queue(event) }
            let order = try database.directOutbox(peer: bob.id).map(\.eventID)
            let drain = Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(150))
                direct.capacity = nil
            }
            try await sync.sync(peer: bobInvite, name: "alice") {}
            _ = await drain.value
            precondition(!direct.sendBeforeSignaling && direct.sent.count >= 24)
            precondition(direct.sent == Array(order.prefix(direct.sent.count)))
            precondition(!isolated.objects.keys.contains { path in events.contains { path.hasSuffix($0.id + ".bin") } })
            print("PASS: signaling precedes 30 queued sends; bounded direct drain preserves ordering without cloud duplicates.")
        }

        let sent = try store("alice")
        let bobStore = try store("bob")
        var clock = Date()
        let aliceSync = CloudSync(mailbox: mailbox, store: sent, crypto: alice, account: account("alice")) { clock }
        let bobSync = CloudSync(mailbox: mailbox, store: bobStore, crypto: bob, account: account("bob"))
        try await aliceSync.sync(peer: bobInvite, name: "alice") {}
        mailbox.lostAcknowledgements = true
        try await bobSync.sync(peer: aliceInvite, name: "bob") {}
        try await aliceSync.sync(peer: bobInvite, name: "alice") {}
        var page = try sent.page(peer: bob.id)
        precondition(page.count == 1 && !page[0].delivered && !page[0].read)

        let filesBeforeRetry = Set(mailbox.objects.keys)
        clock = clock.addingTimeInterval(121)
        try await aliceSync.sync(peer: bobInvite, name: "alice") {}
        let retries = Set(mailbox.objects.keys).subtracting(filesBeforeRetry)
        precondition(retries.count == 1 && retries.first!.hasSuffix(".bin"))
        mailbox.lostAcknowledgements = false
        try await bobSync.sync(peer: aliceInvite, name: "bob") {}
        try await aliceSync.sync(peer: bobInvite, name: "alice") {}
        page = try sent.page(peer: bob.id)
        precondition(page[0].delivered && !page[0].read)

        let original = try JSONEncoder().encode(message)
        var conflict = try JSONSerialization.jsonObject(with: original) as! [String: Any]
        conflict["text"] = "Другой текст с тем же ID"
        let altered = try JSONDecoder().decode(ChatEvent.self, from: JSONSerialization.data(withJSONObject: conflict))
        try bobStore.importPacket(CloudPayload(packet: CloudPacket(name: "alice", event: altered)),
                                  peer: alice.id, own: bob.id, marker: "same-id-different-content")
        let receipts = try bobStore.receipts(peer: alice.id)
        precondition(receipts.isEmpty)
        let received = try bobStore.page(peer: alice.id)
        precondition(received.count == 1 && received[0].event.text == message.text)
        try bobStore.markRead(received[0], own: bob.id)
        try await bobSync.sync(peer: aliceInvite, name: "bob") {}
        try await aliceSync.sync(peer: bobInvite, name: "alice") {}
        page = try sent.page(peer: bob.id)
        precondition(page[0].delivered && page[0].read)
        let renewed = try store("alice").page(peer: bob.id)
        precondition(renewed.count == 1 && renewed[0].id == message.id && renewed[0].read)

        let nicknameMailbox = TestMailbox()
        let nicknameSender = CloudSync(mailbox: nicknameMailbox, store: try store("nickname-sender"),
                                       crypto: alice, account: account("alice"))
        let nicknameReceiver = CloudSync(mailbox: nicknameMailbox, store: try store("nickname-receiver"),
                                         crypto: bob, account: account("bob"))
        let tint = NicknameAnnouncement(revision: 42, rgb: 0x328c81, mode: "GRADIENT", seconds: 11)
        try await nicknameSender.sync(peer: bobInvite, name: "alice", nickname: tint) {}
        var receivedAppearance: NicknameAnnouncement?
        try await nicknameReceiver.sync(peer: aliceInvite, name: "bob", onProfile: { packet, _ in
            if let tint = packet.nickname { receivedAppearance = tint }
        }) {}
        precondition(receivedAppearance == tint)
        precondition(tint.wireValue == "tint2/42/3312769/GRADIENT/11/0")
        precondition(NicknameAnnouncement.parse("tint1/43/-1/0") == NicknameAnnouncement(revision: 43, rgb: -1))
        print("PASS: nickname appearance reaches a contact using the Android tint wire format.")

        let afterTimeout = ChatEvent(peer: bob.id, own: alice.id, text: "Отправка при тайм-ауте входящих")
        let timeoutMailbox = TestMailbox()
        let timeoutSender = try store("timeout-sender")
        let timeoutReceiver = try store("timeout-receiver")
        let sendingWhileTimedOut = CloudSync(mailbox: timeoutMailbox, store: timeoutSender, crypto: alice, account: account("alice"))
        let receivingAfterTimeout = CloudSync(mailbox: timeoutMailbox, store: timeoutReceiver, crypto: bob, account: account("bob"))
        try timeoutSender.queue(afterTimeout)
        timeoutMailbox.timedOutListURLs.insert(bobInvite.diskUrl)
        do {
            try await sendingWhileTimedOut.sync(peer: bobInvite, name: "alice") {}
            preconditionFailure("An inbound timeout must remain visible in diagnostics")
        } catch {
            precondition(DiskError.backgroundRetryNotice(for: error) != nil)
        }
        timeoutMailbox.timedOutListURLs.remove(bobInvite.diskUrl)
        try await receivingAfterTimeout.sync(peer: aliceInvite, name: "bob") {}
        try await sendingWhileTimedOut.sync(peer: bobInvite, name: "alice") {}
        let afterTimeoutLine = try timeoutSender.page(peer: bob.id).first { $0.id == afterTimeout.id }
        precondition(afterTimeoutLine?.delivered == true)
        precondition(DiskError.backgroundRetryNotice(for: DiskError(status: 401)) == nil)
        print("PASS: an inbound timeout remains diagnostic while the outbound message is delivered.")

        let radio = "Привет, SOS 🌊"
        precondition(ChatEvent.radiogramText(ChatEvent.radiogramPrefix + radio) == radio)
        precondition(ChatEvent.radiogramText(radio) == nil)
        precondition(ChatEvent.radiogramText(ChatEvent.radiogramPrefix + " ") == nil)
        let sos = MorseTimings.encode("SOS")
        let radioLetters = MorseTimings.encode("a 🌊 О")
        precondition(radioLetters.filter(\.sound).compactMap(\.letter) == [0, 0, 4, 4, 4])
        precondition(radioLetters.contains { !$0.sound && $0.duration == 80 && $0.letter == 0 })
        precondition(radioLetters.filter { $0.duration == 560 && !$0.sound }.allSatisfy { $0.letter == nil })
        precondition(sos.filter(\.sound).map(\.duration) == [80, 80, 80, 240, 240, 240, 80, 80, 80])
        precondition(sos.compactMap(\.reveal) == [1, 2, 3])

        let callTime = Date()
        let millis = Int64(callTime.timeIntervalSince1970 * 1000)
        let turn = CallTurn(servers: [.init(urls: ["turn:calls.vk.ru:3478"], username: "test", credential: "test")],
                            obtainedAt: millis, validUntil: millis + 480_000)
        let unsafe = CallTurn.Server(urls: ["turn:192.168.10.1:3478"], username: "test", credential: "test")
        precondition(turn.isValid(at: callTime) && !unsafe.isValid())
        let signal = CallSignal(callID: ChatEvent.identifier(), kind: .offer, body: "v=0\r\nm=audio", date: callTime, turn: turn)
        try await aliceSync.sendCall(signal, to: bobInvite, name: "alice", status: "")
        var callIDs: [String] = []
        try await bobSync.sync(peer: aliceInvite, name: "bob", onCall: { callIDs.append($0.id) }) {}
        try await bobSync.sync(peer: aliceInvite, name: "bob", onCall: { callIDs.append($0.id) }) {}
        precondition(callIDs == [signal.id])
        precondition(!signal.isValid(at: callTime.addingTimeInterval(181)))
        let withCall = try bobStore.page(peer: alice.id)
        precondition(withCall.count == 1)
        print("PASS: radiogram wire prefix, SOS timing, TURN validation, signed call delivery once, and expiry.")

        for number in 0..<101 {
            try sent.queue(.init(peer: bob.id, own: alice.id, text: "Page \(number)"))
        }
        let first = try sent.page(peer: bob.id)
        let second = try sent.page(peer: bob.id, before: first.last!.ordinal)
        let third = try sent.page(peer: bob.id, before: second.last!.ordinal)
        precondition(first.count == 50 && second.count == 50 && third.count == 2)
        precondition(Set((first + second + third).map(\.id)).count == 102)

        let attachments = try store("attachments")
        let bytes = Data("Синтетическое вложение".utf8)
        let file = OutgoingFile(name: "test.txt", mime: "text/plain", bytes: bytes)
        let reference = file.reference
        let sentFile = ChatEvent(peer: bob.id, own: alice.id, text: "Файл", attachment: reference)
        try attachments.queue(sentFile, file: bytes)
        let savedFile = try attachments.attachment(eventID: sentFile.id)
        precondition(savedFile == bytes)
        let signedPacket = CloudPayload(packet: CloudPacket(name: "alice", event: sentFile, attachment: bytes))
        let envelope = try alice.seal(signedPacket.encoded(), to: bobInvite)
        let decoded = try CloudPayload.decode(bob.open(envelope, from: aliceInvite))
        try bobStore.importPacket(decoded, peer: alice.id, own: bob.id, marker: "file")
        let receivedFile = try bobStore.attachment(eventID: sentFile.id)
        precondition(receivedFile == bytes)
        let corruptedFile = ChatEvent(peer: bob.id, own: alice.id, text: "", attachment: reference)
        let corruptPacket = CloudPacket(name: "alice", event: corruptedFile, attachment: Data(repeating: 1, count: bytes.count))
        do {
            try bobStore.importPacket(CloudPayload(packet: corruptPacket), peer: alice.id, own: bob.id, marker: "bad-file")
            preconditionFailure("Corrupt attachment must remain retryable")
        } catch ImportError.transport {}
        let corruptBlob = try bobStore.attachment(eventID: corruptedFile.id)
        let consumed = try bobStore.hasReceipt("bad-file")
        precondition(corruptBlob == nil && !consumed)
        let recovery = try store("attachment-retry")
        do {
            try recovery.importPacket(.init(packet: .init(name: "alice", event: corruptedFile)), peer: alice.id, own: bob.id, marker: "retry-file")
            preconditionFailure("Missing file must remain retryable")
        } catch ImportError.transport {}
        let retryAccepted = try recovery.importPacket(.init(packet: .init(name: "alice", event: corruptedFile, attachment: bytes)), peer: alice.id, own: bob.id, marker: "retry-file")
        precondition(retryAccepted == [corruptedFile.id])
        let retryFile = try recovery.attachment(eventID: corruptedFile.id)
        precondition(retryFile == bytes)
        let oldContainer = try ModelContainer(for: model, configurations: [ModelConfiguration(schema: model, isStoredInMemoryOnly: true)])
        let oldContext = ModelContext(oldContainer)
        let oldMarker = "legacy:" + corruptedFile.id + ".bin"
        let oldReceipt = DiskReceipt(marker: oldMarker, peer: alice.id, acknowledgements: [])
        oldReceipt.verifiedEmptyReceipt = nil
        oldContext.insert(oldReceipt)
        try oldContext.save()
        let oldStore = ChatStore(context: oldContext, key: storageKey)
        let wasConsumed = try oldStore.hasReceipt(oldMarker)
        precondition(!wasConsumed)
        let beforeRepair = try oldStore.consumedReceipts([oldMarker, "missing"])
        precondition(beforeRepair.isEmpty)
        let repaired = try oldStore.importPacket(.init(packet: .init(name: "alice", event: corruptedFile, attachment: bytes)), peer: alice.id, own: bob.id, marker: oldMarker)
        let isConsumed = try oldStore.hasReceipt(oldMarker)
        precondition(repaired == [corruptedFile.id] && isConsumed)
        let afterRepair = try oldStore.consumedReceipts([oldMarker, "missing"])
        precondition(afterRepair == [oldMarker])
        let repairedFile = try oldStore.attachment(eventID: corruptedFile.id)
        precondition(repairedFile == bytes)
        print("PASS: previously skipped attachment with an empty legacy receipt can be recovered.")
        print("PASS: missing/corrupt attachment leaves no receipt; the same packet succeeds once file is available.")

        let remoteMark = ChatEvent(peer: alice.id, own: bob.id, text: "👍", messageId: sentFile.messageId,
                                   kind: "REACTION", revision: 1, targetAuthor: alice.id)
        try attachments.importPacket(.init(packet: .init(name: "Боб", event: remoteMark)),
                                     peer: bob.id, own: alice.id, marker: "remote-reaction")
        let unreadReaction = try attachments.unseenReactionTargets(peer: bob.id)
        precondition(unreadReaction.map(\.id) == [sentFile.id])
        let reactedLine = try attachments.page(peer: bob.id).first!
        let seenReaction = try attachments.markVisibleHistory([reactedLine], peer: bob.id, own: alice.id, report: true)
        precondition(seenReaction)
        try attachments.importPacket(.init(packet: .init(name: "Боб", event: remoteMark)),
                                     peer: bob.id, own: alice.id, marker: "duplicate-remote-reaction")
        let unreadAfterReplay = try attachments.unseenReactionTargets(peer: bob.id)
        precondition(unreadAfterReplay.isEmpty)
        let originalFileLine = try bobStore.page(peer: alice.id).first!
        let beforeBatchReceipts = try bobStore.pendingCount()
        let markedVisible = try bobStore.markVisibleHistory([originalFileLine, originalFileLine], peer: alice.id,
                                                            own: bob.id, report: true)
        let afterBatchReceipts = try bobStore.pendingCount()
        let markedAgain = try bobStore.markVisibleHistory([originalFileLine], peer: alice.id, own: bob.id, report: true)
        precondition(markedVisible && !markedAgain && afterBatchReceipts == beforeBatchReceipts + 1)
        precondition(originalFileLine.event.id == sentFile.id && originalFileLine.replyReference.attachmentName == file.name)
        try bobStore.mutate(originalFileLine, own: bob.id, kind: "REACTION", text: "👍")
        try bobStore.mutate(originalFileLine, own: bob.id, kind: "REACTION", text: "🌊")
        let reactionLine = try bobStore.page(peer: alice.id).first!
        precondition(reactionLine.reactions[bob.id] == ["👍", "🌊"])
        let edit = ChatEvent(peer: bob.id, own: alice.id, text: "Новая подпись", messageId: sentFile.messageId,
                             kind: "EDIT", revision: 1)
        try bobStore.importPacket(CloudPayload(packet: CloudPacket(name: "alice", event: edit)),
                                  peer: alice.id, own: bob.id, marker: "edit-file-caption")
        let edited = try bobStore.page(peer: alice.id).first!
        precondition(edited.text == "Новая подпись" && edited.edited && edited.attachment == reference)
        try bobStore.setPinned(edited, true)
        let pinned = try bobStore.pinned(peer: alice.id)
        precondition(pinned.map(\.id) == [edited.id])
        let search = try await bobStore.search(peer: alice.id, text: "подпись")
        precondition(search.map(\.id) == [edited.id])
        let deletion = ChatEvent(peer: bob.id, own: alice.id, text: "", messageId: sentFile.messageId,
                                 kind: "DELETE", revision: 2)
        try bobStore.importPacket(CloudPayload(packet: CloudPacket(name: "alice", event: deletion)),
                                  peer: alice.id, own: bob.id, marker: "delete-file")
        let deleted = try bobStore.page(peer: alice.id).first!
        precondition(deleted.deleted)
        try bobStore.hide(deleted)
        let visible = try bobStore.page(peer: alice.id)
        precondition(visible.count == 1 && visible[0].id == message.id)
        print("PASS: file ciphertext, wrong digest rejection, multi-reaction, edit, pin, search, delete and hide.")

        precondition(DiskAuthorization.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
                     == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
        precondition(DiskAuthorization.normalizedCode(" 123 456 ") == "123456")
        precondition(DiskAuthorization.normalizedCode("y0_invalid") == nil)
        precondition(DiskAuthorization.normalizedCode("https://oauth.yandex.ru/verification_code") == nil)
        let smallPacket = Data((0..<250).map(UInt8.init))
        let encoded = smallPacket.base64URL
        let sha = Invitation.digest(smallPacket)
        let generation = "g" + sha.prefix(12) + "_"
        let commit = "done_2_" + sha
        let secondBlock = String(encoded.dropFirst(220))
        let firstPart = generation + "p000_" + encoded.prefix(220)
        precondition(DiskAPI.smallPacketIssue([commit, firstPart]) == .incomplete)
        precondition(DiskAPI.smallPacketIssue([commit, firstPart, generation + "p001_invalid"]) == .damaged)
        precondition(DiskAPI.completeSmallPacket([commit, firstPart]) == nil)
        precondition(DiskAPI.completeSmallPacket([commit, firstPart, generation + "p001_" + secondBlock]) == smallPacket)
        precondition(DiskAPI.completeSmallPacket([commit, firstPart, generation + "p001_" + secondBlock + "a"]) == nil)
        print("PASS: offline queue, reopen, lost ACK, timed retry, duplicate/collision, delivery/read split, pagination, .meta.")
        let directTime = Int64(clock.timeIntervalSince1970 * 1000)
        let readiness = DirectReadiness(nonce: ChatEvent.identifier(), createdAt: directTime)
        let readyPayload = CloudPayload(directReadiness: readiness)
        let sealedReady = try alice.seal(readyPayload.encoded(), to: bobInvite)
        let verifiedReady = try CloudPayload.decode(bob.open(sealedReady, from: aliceInvite))
        precondition(verifiedReady.directReadiness == readiness && readiness.valid(at: clock))
        precondition(!readiness.valid(at: clock.addingTimeInterval(36)))
        let directSignal = InternetSignal(session: ChatEvent.identifier(), offer: true, createdAt: directTime,
                                    sdp: "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n",
                                    readinessNonce: readiness.nonce)
        precondition(directSignal.valid(at: clock) && !directSignal.valid(at: clock.addingTimeInterval(91)))
        let directMessage = ChatEvent(peer: bob.id, own: alice.id, text: "По прямому каналу")
        try sent.queue(directMessage)
        let pendingRecipients = try sent.pendingPeers()
        precondition(pendingRecipients.contains(bob.id))
        print("PASS: pending outbox identifies the recipient before dispatch.")
        let directPacket = CloudPayload(packet: CloudPacket(name: "alice", event: directMessage))
        let directReceipt = try bobStore.importPacket(directPacket, peer: alice.id, own: bob.id, marker: nil)
        precondition(directReceipt == [directMessage.id])
        try sent.importPacket(.init(ack: directMessage.id), peer: bob.id, own: alice.id, marker: nil)
        let outgoingDirect = try sent.page(peer: bob.id).first { $0.id == directMessage.id }
        let incomingDirect = try bobStore.page(peer: alice.id).first { $0.id == directMessage.id }
        precondition(outgoingDirect?.delivered == true && outgoingDirect?.directRoute == true)
        precondition(incomingDirect?.directRoute == true)

        try await aliceSync.sync(peer: bobInvite, name: "alice", status: "На связи", publishPresence: true) {}
        var verifiedPresence: Date?
        try await CloudSync(mailbox: mailbox, store: bobStore, crypto: bob, account: account("bob"), now: { clock })
            .sync(peer: aliceInvite, name: "bob", onProfile: { profile, observed in
                if profile.status == "На связи" { verifiedPresence = observed }
            }) {}
        precondition(verifiedPresence.map { abs($0.timeIntervalSince(clock)) < 0.01 } == true)
        print("PASS: signed readiness, signal expiration, direct receipts and profile pulse.")
        do {
            let database = try store("arrival-order")
            let created = Date().addingTimeInterval(-10)
            func incoming(_ text: String, seconds: TimeInterval) -> ChatEvent {
                ChatEvent(peer: alice.id, own: bob.id, text: text, messageId: ChatEvent.identifier(),
                          kind: "MESSAGE", revision: 0, date: created.addingTimeInterval(seconds))
            }
            let later = incoming("Позднее", seconds: 2)
            let earlier = incoming("Ранее", seconds: 1)
            for event in [later, earlier] {
                try database.importPacket(.init(packet: CloudPacket(name: "bob", event: event)), peer: bob.id, own: alice.id, marker: event.id)
            }
            let reply = ChatEvent(peer: bob.id, own: alice.id, text: "Ответ")
            try database.queue(reply)
            let oldest = incoming("До ответа", seconds: 0)
            try database.importPacket(.init(packet: CloudPacket(name: "bob", event: oldest)), peer: bob.id, own: alice.id, marker: "late")
            let ordered = try database.page(peer: bob.id)
            precondition(ordered.map(\.id) == [reply.id, later.id, earlier.id, oldest.id])
            let reopened = try store("arrival-order").page(peer: bob.id)
            precondition(reopened.map(\.id) == ordered.map(\.id))
            let published = try database.directOutbox(peer: bob.id).first!
            try database.uploaded(published, at: .now)
            try database.importPacket(.init(ack: reply.id), peer: bob.id, own: alice.id, marker: nil, route: "yggdrasil")
            let acknowledged = try database.page(peer: bob.id).first { $0.id == reply.id }
            precondition(acknowledged?.delivered == true && acknowledged?.directRoute == false && acknowledged?.deliveryRoute == "disk")
            print("PASS: delayed incoming messages preserve sender order and local reply boundary; late direct ACK preserves original route.")
            let diskOnly = ChatEvent(peer: bob.id, own: alice.id, text: "Квитанция Диска")
            try database.queue(diskOnly)
            let partial = try database.acknowledgeDiskReceipts(peer: bob.id, ids: [diskOnly.id, ChatEvent.identifier()])
            let duplicate = try database.acknowledgeDiskReceipts(peer: bob.id, ids: [diskOnly.id, diskOnly.id])
            let pending = try database.pendingOutgoing(diskOnly.id, peer: bob.id)
            precondition(!partial && !duplicate && pending)
            let applied = try database.acknowledgeDiskReceipts(peer: bob.id, ids: [diskOnly.id])
            let diskLine = try database.page(peer: bob.id).first { $0.id == diskOnly.id }
            precondition(applied && diskLine?.delivered == true && diskLine?.directRoute != true)
            print("PASS: accelerated Disk receipts validate the entire batch and preserve the original route.")
        }


        let localSchema = Schema([ChatRecord.self, DiskReceipt.self, SavedMessage.self])
        let localConfig = ModelConfiguration(schema: localSchema, isStoredInMemoryOnly: true, cloudKitDatabase: .none)
        let localContainer = try ModelContainer(for: localSchema, configurations: [localConfig])
        let localContext = ModelContext(localContainer)
        let note = SavedMessage("Старая заметка")
        note.date = Date(timeIntervalSince1970: 1_700_000_000)
        localContext.insert(note)
        try localContext.save()
        let local = ChatStore(context: localContext, key: storageKey)
        let migrated = try local.importSavedNotes(own: alice.id)
        let repeated = try local.importSavedNotes(own: alice.id)
        let previousNotes = try local.page(peer: ChatStore.savedPeer)
        precondition(migrated == 1 && repeated == 0 && previousNotes.count == 1)
        precondition(previousNotes[0].text == "Старая заметка" && previousNotes[0].event.timestamp == 1_700_000_000_000)

        let before = OutgoingFile(name: "original.txt", mime: "text/plain", bytes: Data("First".utf8))
        let replacement = OutgoingFile(name: "replacement.txt", mime: "text/plain", bytes: Data("Second".utf8))
        let messageWithFile = ChatEvent(peer: ChatStore.savedPeer, own: alice.id, text: "", attachment: before.reference)
        try local.queue(messageWithFile, file: before.bytes)
        let toEdit = try local.page(peer: ChatStore.savedPeer).first!
        try local.mutate(toEdit, own: alice.id, kind: "EDIT", text: "", file: replacement)
        let updatedLocal = try local.page(peer: ChatStore.savedPeer).first!
        let editedBytes = try local.attachment(eventID: updatedLocal.attachmentEventID)
        let outbox = try local.outbox(peer: ChatStore.savedPeer, now: .now)
        precondition(updatedLocal.attachment?.name == replacement.name && editedBytes == replacement.bytes && outbox.isEmpty)
        print("PASS: original note dates, repeat-safe migration, local-only storage and attachment replacement.")

        let localHistory = try store("call-history")
        let log = CallHistoryEntry(incoming: true, video: false, connectedSeconds: nil, outcome: "Пропущенный звонок")
        let callID = ChatEvent.identifier()
        try localHistory.recordCall(log, id: callID, peer: alice.id, own: bob.id, at: clock)
        try localHistory.recordCall(log, id: callID, peer: alice.id, own: bob.id, at: clock)
        let reopenedHistory = try store("call-history")
        let callRows = try reopenedHistory.page(peer: alice.id)
        precondition(callRows.count == 1 && callRows[0].event.callHistory == log && !callRows[0].read)
        try reopenedHistory.markRead(callRows[0], own: bob.id)
        let historyOutbox = try reopenedHistory.outbox(peer: alice.id, now: clock)
        precondition(historyOutbox.isEmpty)
        let failed = CallHistoryEntry(incoming: true, video: false, connectedSeconds: nil, outcome: "Не удалось подключиться")
        try reopenedHistory.recordCall(failed, id: ChatEvent.identifier(), peer: alice.id, own: bob.id, at: clock)
        let afterAnswer = try reopenedHistory.unread(peer: alice.id)
        precondition(afterAnswer == 0)

        let badgeStore = try store("unread-badge")
        let olderUnread = ChatEvent(peer: bob.id, own: alice.id, text: "Старое непрочитанное", date: Date.now.addingTimeInterval(-60))
        let newestRead = ChatEvent(peer: bob.id, own: alice.id, text: "Последнее")
        for event in [olderUnread, newestRead] {
            try badgeStore.importPacket(.init(packet: .init(name: "Алиса", event: event)),
                                        peer: alice.id, own: bob.id, marker: event.id)
        }
        let newestLine = try badgeStore.page(peer: alice.id).first { $0.id == newestRead.id }!
        let initialTargets = try badgeStore.unreadTargets(peer: alice.id)
        precondition(initialTargets.map(\.id) == [olderUnread.id, newestRead.id])
        try badgeStore.markRead(newestLine, own: bob.id, report: false)
        let unreadTarget = try badgeStore.nextUnread(peer: alice.id)
        precondition(unreadTarget?.id == olderUnread.id)
        let unreadCount = try badgeStore.unread(peer: alice.id)
        precondition(unreadCount == 1)
        let oldLine = try badgeStore.page(peer: alice.id).first { $0.id == olderUnread.id }!
        let readOld = try badgeStore.markVisibleHistory([oldLine], peer: alice.id, own: bob.id, report: false)
        let cleared = try badgeStore.unread(peer: alice.id)
        precondition(readOld && cleared == 0)
        let remainingTargets = try badgeStore.unreadTargets(peer: alice.id)
        precondition(remainingTargets.isEmpty)
        let removedMessage = ChatEvent(peer: bob.id, own: alice.id, text: "Удалено до доставки")
        let removeControl = ChatEvent(peer: bob.id, own: alice.id, text: "", messageId: removedMessage.messageId,
                                      kind: "DELETE", revision: 1)
        try badgeStore.importPacket(.init(packet: .init(name: "Алиса", event: removeControl)), peer: alice.id, own: bob.id, marker: removeControl.id)
        try badgeStore.importPacket(.init(packet: .init(name: "Алиса", event: removedMessage)), peer: alice.id, own: bob.id, marker: removedMessage.id)
        let afterRemoval = try badgeStore.unread(peer: alice.id)
        precondition(afterRemoval == 0)
        print("PASS: an older unread message remains reachable; visible read clears the badge; reordered deletion does not resurrect unread state.")

        do {
            let offline = try store("offline-read")
            let first = ChatEvent(peer: bob.id, own: alice.id, text: "Первое")
            let second = ChatEvent(peer: bob.id, own: alice.id, text: "Второе")
            for event in [first, second] {
                try offline.importPacket(.init(packet: .init(name: "Алиса", event: event)),
                                         peer: alice.id, own: bob.id, marker: nil)
            }
            let visible = try offline.page(peer: alice.id).filter { $0.id == first.id }
            let marked = try offline.markVisibleHistory(visible, peer: alice.id, own: bob.id, report: true)
            precondition(marked)
            let reopened = try store("offline-read")
            let queued = try reopened.outbox(peer: alice.id, now: .now)
            precondition(queued.count == 1 && queued[0].messageID == first.messageId)
            let resend = ChatEvent(peer: bob.id, own: alice.id, text: first.text,
                                   messageId: first.messageId, kind: "MESSAGE", revision: 0)
            var notifications = 0
            for event in [first, resend] {
                try reopened.importPacket(.init(packet: .init(name: "Алиса", event: event)),
                                          peer: alice.id, own: bob.id, marker: event.id) { _ in notifications += 1 }
            }
            let targets = try reopened.unreadTargets(peer: alice.id)
            precondition(notifications == 0 && targets.map(\.id) == [second.id])
            let remaining = try reopened.page(peer: alice.id).filter { $0.id == second.id }
            let localOnly = try reopened.markVisibleHistory(remaining, peer: alice.id, own: nil, report: true)
            let final = try store("offline-read").unread(peer: alice.id)
            precondition(localOnly && final == 0)
            print("PASS: local reads survive restart and replay before a read receipt is delivered.")
        }

        let delayed = ChatEvent(peer: bob.id, own: alice.id, text: "Объект появится позже")
        let delayedPath = account("alice").path + "/" + CloudPayload.mailbox(sender: alice.id, recipient: bob.id)
            + "/" + delayed.id + ".bin"
        let delayedPayload = CloudPayload(packet: CloudPacket(name: "alice", event: delayed))
        mailbox.objects[delayedPath] = try alice.seal(delayedPayload.encoded(), to: bobInvite)
        mailbox.unavailableObjects.insert(delayedPath)
        let deferredSync = CloudSync(mailbox: mailbox, store: bobStore, crypto: bob, account: account("bob")) { clock }
        try await deferredSync.sync(peer: aliceInvite, name: "bob") {}
        mailbox.unavailableObjects.remove(delayedPath)
        clock = clock.addingTimeInterval(61)
        try await deferredSync.sync(peer: aliceInvite, name: "bob") {}
        let delivered = try bobStore.page(peer: alice.id)
        precondition(delivered.contains { $0.id == delayed.id })
        print("PASS: call history persists without sending receipts, and a listed 404 is retried.")

        let groupSchema = Schema([Contact.self, ChatRecord.self, DiskReceipt.self, LocalGroupRecord.self, LocalGroupMessageRecord.self, LocalGroupReadReceipt.self])
        func groupContext(_ name: String) throws -> ModelContext {
            let config = ModelConfiguration(schema: groupSchema, url: directory.appendingPathComponent(name + ".store"),
                                            cloudKitDatabase: .none)
            let context = ModelContext(try ModelContainer(for: groupSchema, configurations: [config]))
            context.autosaveEnabled = false
            return context
        }
        func groupStore(_ name: String) throws -> ChatStore {
            try ChatStore(context: groupContext(name), key: storageKey)
        }
        try await checkPacketCleanup(store: groupStore("packet-cleanup"), own: alice.id, peer: bobInvite)
        do {
            let client = PublicGroupJoinClient()
            let draft = try client.draftContact(origin: "https://submarine.example", admin: aliceInvite, duration: .week, crypto: alice)
            let address = try GroupJoinAddress.parse(draft.url)
            let parsed = try GroupJoinAddress.parse(address.appLink)
            precondition(address.contact && parsed == address && address.endpoint.path == "/v1/contact-joins/" + address.id)
            precondition(InvitationLink.find(in: "Контакт: " + address.appLink) == address.appLink)
            precondition((try? GroupJoinAddress.parse("submarine://group-join/" + Data(address.link.utf8).base64URL)) == nil)
            var submitted: [String: String]?
            var receipt: String?
            var result = "pending"
            let testClient = PublicGroupJoinClient(requestOverride: { request in
                var response: [String: Any]
                if request.httpBody == nil {
                    precondition(request.url == URL(string: address.link))
                    response = ["descriptor": draft.descriptor, "expires": PublicGroupLink.now + 3600]
                } else {
                    precondition(request.url == address.endpoint)
                    let command = try JSONSerialization.jsonObject(with: request.httpBody!) as! [String: Any]
                    let action = command["action"] as! String
                    let data = command["data"] as! [String: String]
                    let canonical = try JSONSerialization.data(withJSONObject: data, options: [.sortedKeys, .withoutEscapingSlashes])
                    let key = try GroupJoinAddress.decode(command["key"] as! String, limit: 2200)
                    let signature = try GroupJoinAddress.decode(command["sig"] as! String, limit: 2200)
                    let time = command["time"] as! Int64
                    let signed = Data(["submarine-contact-join/v1", action, address.id, String(time), Invitation.digest(canonical)].joined(separator: "\n").utf8)
                    let signer = Invitation.digest(key)
                    let expected = ["apply", "status"].contains(action) ? bobInvite : aliceInvite
                    precondition(signer == expected.id)
                    let validSignature = try expected.verifies(signature, data: signed)
                    precondition(validSignature)
                    switch action {
                    case "create":
                        precondition(data["group"] == String(alice.id.prefix(32)))
                        response = ["expires": PublicGroupLink.now + 3600]
                    case "apply":
                        if let submitted { precondition(submitted == data) }
                        submitted = data
                        response = ["request": data["request"]!, "state": "pending"]
                    case "list":
                        response = ["applications": [["guest": bob.id, "request": submitted!["request"]!, "envelope": submitted!["envelope"]!]]]
                    case "decide":
                        try PublicGroupJoinClient.verifyContactReceipt(data["receipt"]!, address: address, request: data["request"]!,
                                                                       guest: bob.id, decision: data["decision"]!, admin: aliceInvite)
                        receipt = data["receipt"]
                        result = data["decision"]!
                        response = ["request": data["request"]!, "state": result, "receipt": receipt!]
                    case "status":
                        response = ["request": submitted!["request"]!, "state": result]
                        if let receipt { response["receipt"] = receipt }
                    default: preconditionFailure("Unexpected contact command")
                    }
                }
                return (200, try JSONSerialization.data(withJSONObject: response))
            })
            let created = try await testClient.create(draft, group: String(alice.id.prefix(32)), provision: String(repeating: "x", count: 32), crypto: alice)
            precondition(created.active && !created.creating)
            let preview = try await testClient.preview(address, own: bob.id)
            precondition(preview.descriptor.contact == true && preview.descriptor.admin.id == alice.id)
            let application = try testClient.application(for: preview, guest: bobInvite, crypto: bob)
            var outgoing = PublicContactApplication(descriptor: preview.descriptor, application: application, created: .now)
            let first = try await testClient.updateContact(outgoing, crypto: bob)
            let retry = try await testClient.updateContact(outgoing, crypto: bob)
            precondition(first == "pending" && retry == first)
            outgoing.application.state = first
            let reviews = try await testClient.reviews(created, group: String(alice.id.prefix(32)), crypto: alice)
            precondition(reviews.count == 1 && reviews[0].guest == bobInvite)
            let ownerContext = try groupContext("contact-owner")
            let guestContext = try groupContext("contact-guest")
            let owner = ChatStore(context: ownerContext, key: storageKey)
            let guest = ChatStore(context: guestContext, key: storageKey)
            // Guest already imported an ordinary invitation. Approval must merge the existing record.
            try guest.saveVerifiedContact(aliceInvite, own: bob.id)
            let preexisting = try guestContext.fetch(FetchDescriptor<Contact>()).first!
            preexisting.alias = "Локальное имя"
            preexisting.notificationsMuted = true
            try guestContext.save()
            let decision = PublicGroupDecision(review: reviews[0], approve: true)
            try owner.saveVerifiedContact(reviews[0].guest, own: alice.id)
            try await testClient.decide(decision, crypto: alice)
            try owner.saveVerifiedContact(bobInvite, own: alice.id, mutual: true)
            let approved = try await testClient.updateContact(outgoing, crypto: bob)
            precondition(approved == "approved")
            try guest.saveVerifiedContact(preview.descriptor.admin, own: bob.id, mutual: true)
            let ownerContacts = try ownerContext.fetch(FetchDescriptor<Contact>())
            let guestContacts = try guestContext.fetch(FetchDescriptor<Contact>())
            precondition(ownerContacts.count == 1 && ownerContacts[0].fingerprint == bob.id && ownerContacts[0].mutualInvitationConfirmed == true)
            precondition(guestContacts.count == 1 && guestContacts[0].fingerprint == alice.id && guestContacts[0].alias == "Локальное имя" && guestContacts[0].notificationsMuted == true)
            do {
                try PublicGroupJoinClient.verifyContactReceipt(receipt!, address: address, request: application.id,
                                                                guest: alice.id, decision: "approved", admin: aliceInvite)
                preconditionFailure("A receipt for another guest must be rejected")
            } catch {}
            receipt = Data(repeating: 1, count: 64).base64URL
            do {
                _ = try await testClient.updateContact(outgoing, crypto: bob)
                preconditionFailure("Forged approval must be rejected")
            } catch {}
            let state = PublicContactInvitations(links: [created], applications: [outgoing], reviews: reviews, decisions: [decision])
            let reopened = try JSONDecoder().decode(PublicContactInvitations.self, from: JSONEncoder().encode(state))
            precondition(reopened == state)
            print("PASS: bidirectional contact invitations, signed protocol, request retry, owner receipt, mutual contact merge and persistent state.")
        }

        do {
            let broker = try identity(12)
            let brokerInvite = try invitation("broker", broker, bob.id)
            let guestContext = try groupContext("relay-guest")
            let guest = ChatStore(context: guestContext, key: storageKey)
            try guest.saveVerifiedContact(brokerInvite, own: bob.id)
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            let id = ChatEvent.identifier()
            let request = ChatEvent.identifier()
            var grant = GroupInvitationGrant(group: id, title: "Relay", request: request,
                                             broker: broker.id, guest: bob.id, revision: 1,
                                             expiresAt: now + GroupInvitationGrant.validity, admin: aliceInvite)
            grant.signature = try alice.signing.signature(for: grant.signedBytes()).derRepresentation.base64EncodedString()
            func deliver(_ grant: GroupInvitationGrant, sender: String) throws {
                let wire = GroupWire(op: "inviteRelay", group: id, value: String(decoding: try JSONEncoder().encode(grant), as: UTF8.self))
                let event = ChatEvent(peer: bob.id, own: sender, text: String(decoding: try JSONEncoder().encode(wire), as: UTF8.self),
                                      messageId: ChatEvent.identifier(), kind: "GROUP", revision: 0)
                _ = try guest.importPacket(.init(packet: .init(name: "Broker", event: event)), peer: sender, own: bob.id, marker: nil)
            }
            precondition(grant.verified(now: now))
            precondition(!grant.verified(now: grant.expiresAt + 1))
            var tampered = grant
            tampered.signature = Data(repeating: 0, count: 72).base64EncodedString()
            try deliver(tampered, sender: broker.id)
            let rejected = try guest.group(id)
            precondition(rejected == nil)
            try deliver(grant, sender: alice.id)
            let wrongSender = try guest.group(id)
            precondition(wrongSender == nil)
            try deliver(grant, sender: broker.id)
            let received = try guest.group(id)
            precondition(received?.invited == true && received?.owner == alice.id && received?.relayBroker == broker.id)
            let contacts = try guestContext.fetch(FetchDescriptor<Contact>())
            precondition(contacts.map(\.fingerprint) == [broker.id])
            var answer = GroupInvitationAnswer(group: id, request: request, broker: broker.id,
                                               admin: alice.id, revision: 1, guest: bobInvite, accepted: true)
            answer.signature = try bob.signing.signature(for: answer.signedBytes()).derRepresentation.base64EncodedString()
            try guest.answerGroupRelay(id, answer: answer, own: bob.id)
            let rows = try guest.outbox(peer: broker.id, now: .now)
            let reply = try rows.map(guest.decode).compactMap(\.relayInvitationWire).first { $0.op == "inviteRelayAnswer" }
            let decoded = try JSONDecoder().decode(GroupInvitationAnswer.self, from: Data(reply!.value.utf8))
            precondition(decoded == answer && decoded.verified())
            try deliver(grant, sender: broker.id)
            let waiting = try guest.group(id)
            precondition(waiting?.requested == true)
            var revoked = GroupInvitationGrant(group: id, title: grant.title, request: request,
                                               broker: broker.id, guest: bob.id, revision: 2,
                                               expiresAt: grant.expiresAt, admin: aliceInvite, revoked: true)
            revoked.signature = try alice.signing.signature(for: revoked.signedBytes()).derRepresentation.base64EncodedString()
            try deliver(revoked, sender: broker.id)
            try deliver(grant, sender: broker.id)
            let closed = try guest.group(id)
            precondition(closed?.closed == true && closed?.invitationRevision == 2)
            print("PASS: signed group invitation through a broker, bad signatures and foreign senders rejected, signed answer queued, no admin friend created.")
        }

        do {
            let brokerCrypto = try identity(13)
            let brokerInvite = try invitation("broker", brokerCrypto, "")
            let owner = try groupStore("relay-owner")
            let broker = try groupStore("relay-broker")
            let guest = try groupStore("relay-roundtrip-guest")
            try owner.saveVerifiedContact(brokerInvite, own: alice.id)
            try broker.saveVerifiedContact(aliceInvite, own: brokerCrypto.id)
            try broker.saveVerifiedContact(bobInvite, own: brokerCrypto.id)
            try guest.saveVerifiedContact(brokerInvite, own: bob.id)
            let id = try owner.createGroup(title: "Relay round trip", invitees: [brokerCrypto.id: "Broker"], own: alice.id, name: "Alice")
            func transfer(_ source: ChatStore, _ destination: ChatStore, from sender: CloudCrypto, to receiver: CloudCrypto, operation: String) throws {
                let rows = try source.outbox(peer: receiver.id, now: .now)
                let events = try rows.map(source.decode)
                let event = events.first { (try? GroupWire.parse($0.text).op) == operation }!
                _ = try destination.importPacket(.init(packet: .init(name: "Peer", event: event)), peer: sender.id, own: receiver.id, marker: nil)
                _ = try source.importPacket(.init(ack: event.id), peer: receiver.id, own: sender.id, marker: nil)
            }
            try transfer(owner, broker, from: alice, to: brokerCrypto, operation: "invite")
            try broker.groupAction(.init(op: "join", group: id), own: brokerCrypto.id, name: "Broker")
            try transfer(broker, owner, from: brokerCrypto, to: alice, operation: "join")
            try transfer(owner, broker, from: alice, to: brokerCrypto, operation: "roster")
            let request = ChatEvent.identifier()
            try broker.groupAction(.init(op: "inviteSuggest", group: id, value: "Bob", members: [bob.id], version: 1, author: request), own: brokerCrypto.id, name: "Broker")
            try transfer(broker, owner, from: brokerCrypto, to: alice, operation: "inviteSuggest")
            let state = try owner.group(id)!
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            var grant = GroupInvitationGrant(group: id, title: state.title, request: request,
                                             broker: brokerCrypto.id, guest: bob.id, revision: state.sequence + 1,
                                             expiresAt: now + GroupInvitationGrant.validity, admin: aliceInvite)
            grant.signature = try alice.signing.signature(for: grant.signedBytes()).derRepresentation.base64EncodedString()
            try owner.resolveGroupProposal(id, proposal: request, accept: true, reachable: false, own: alice.id, grant: grant)
            try transfer(owner, broker, from: alice, to: brokerCrypto, operation: "inviteDecision")
            try transfer(owner, broker, from: alice, to: brokerCrypto, operation: "inviteGrant")
            try transfer(broker, guest, from: brokerCrypto, to: bob, operation: "inviteRelay")
            var renewed = GroupInvitationGrant(group: id, title: state.title, request: request,
                                               broker: brokerCrypto.id, guest: bob.id, revision: grant.revision,
                                               expiresAt: grant.expiresAt + 1_000, admin: aliceInvite)
            renewed.signature = try alice.signing.signature(for: renewed.signedBytes()).derRepresentation.base64EncodedString()
            try owner.controlGroupInvite(id, member: bob.id, resend: true, own: alice.id, grant: renewed)
            try transfer(owner, broker, from: alice, to: brokerCrypto, operation: "inviteGrant")
            try transfer(broker, guest, from: brokerCrypto, to: bob, operation: "inviteRelay")
            let refreshed = try guest.group(id)
            precondition(refreshed?.relayExpiresAt == renewed.expiresAt)
            var answer = GroupInvitationAnswer(group: id, request: request, broker: brokerCrypto.id,
                                               admin: alice.id, revision: grant.revision, guest: bobInvite, accepted: true)
            answer.signature = try bob.signing.signature(for: answer.signedBytes()).derRepresentation.base64EncodedString()
            try guest.answerGroupRelay(id, answer: answer, own: bob.id)
            try transfer(guest, broker, from: bob, to: brokerCrypto, operation: "inviteRelayAnswer")
            try transfer(broker, owner, from: brokerCrypto, to: alice, operation: "inviteGrantAnswer")
            try transfer(owner, guest, from: alice, to: bob, operation: "roster")
            let joined = try guest.group(id)
            let approved = try owner.group(id)
            precondition(joined?.members == [alice.id, bob.id, brokerCrypto.id] && joined?.invited == false)
            precondition(approved?.members.contains(bob.id) == true && approved?.pending.contains(bob.id) == false)
            print("PASS: administrator, broker and guest complete the signed relay round trip and join with scoped group keys.")
        }

        let groupOwnerContext = try groupContext("group-alice")
        let groupGuestContext = try groupContext("group-bob")
        let groupOwner = ChatStore(context: groupOwnerContext, key: storageKey)
        let groupGuest = ChatStore(context: groupGuestContext, key: storageKey)
        let transit = TestMailbox()
        let ownerSend = CloudSync(mailbox: transit, store: groupOwner, crypto: alice, account: account("alice"))
        let guestSend = CloudSync(mailbox: transit, store: groupGuest, crypto: bob, account: account("bob"))
        let groupID = try groupOwner.createGroup(title: "Экспедиция", invitees: [bob.id: "Боб"], own: alice.id, name: "Алиса")
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        let invitation = try groupGuest.group(groupID)
        precondition(invitation?.invited == true && invitation?.owner == alice.id)
        try groupGuest.groupAction(.init(op: "join", group: groupID), own: bob.id, name: "Боб")
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        let roster = try groupGuest.group(groupID)
        precondition(roster?.members == [alice.id, bob.id] && roster?.invited == false)

        try groupGuest.groupAction(.init(op: "say", group: groupID, value: "Проверка группы"), own: bob.id, name: "Боб")
        let outgoing = try groupGuest.groupMessages(groupID).first { $0.line.author == bob.id && $0.line.system != true }
        precondition(outgoing?.pending == true)
        if let original = outgoing?.line {
            let late = GroupWire.Line(id: original.id, author: bob.id, name: "Боб", text: original.text,
                                      time: original.time + 900_000)
            let wire = GroupWire(op: "line", group: groupID, line: late, version: 1)
            let echo = ChatEvent(peer: bob.id, own: alice.id, text: String(decoding: try JSONEncoder().encode(wire), as: UTF8.self),
                                 messageId: ChatEvent.identifier(), kind: "GROUP", revision: 0)
            for _ in 0..<2 {
                _ = try groupGuest.importPacket(.init(packet: .init(name: "Алиса", event: echo)), peer: alice.id, own: bob.id, marker: nil)
            }
            let reopened = try groupStore("group-bob").groupMessages(groupID).filter { $0.id == original.id }
            precondition(reopened.count == 1 && !reopened[0].pending && reopened[0].line.time == original.time)
            print("PASS: delayed group confirmation (+15 min), replay and reopen preserve original timestamp.")
        }
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        let echoed = try groupGuest.groupMessages(groupID).filter { $0.line.author == bob.id && $0.line.system != true }
        precondition(echoed.count == 1 && echoed.first?.id == outgoing?.id && echoed.first?.pending == false)
        let messageID = echoed[0].id
        let unreadGroupCount = try groupOwner.groupUnread(groupID)
        precondition(unreadGroupCount == 1)
        let groupRead = try groupOwner.seeGroupMessages(groupID, messages: [messageID, messageID])
        precondition(groupRead)
        let groupReadRepeated = try groupOwner.seeGroupMessages(groupID, messages: [messageID])
        precondition(!groupReadRepeated)
        let persistedUnreadGroup = try groupStore("group-alice").groupUnread(groupID)
        precondition(persistedUnreadGroup == 0)
        try groupOwner.groupAction(.init(op: "react", group: groupID, value: "🌊", author: messageID),
                                   own: alice.id, name: "Алиса")
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        let groupReactions = try groupGuest.groupUnseenReactionTargets(groupID)
        precondition(groupReactions.map(\.id) == [messageID])
        let seenGroupReaction = try groupGuest.seeGroupMessage(groupID, message: messageID)
        precondition(seenGroupReaction)
        let remainingGroupReactions = try groupGuest.groupUnseenReactionTargets(groupID)
        precondition(remainingGroupReactions.isEmpty)
        print("PASS: unread reactions and group message markers persist and clear without replaying duplicates.")
        try groupOwner.groupAction(.init(op: "pin", group: groupID, value: "true", author: messageID),
                                   own: alice.id, name: "Алиса")
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        let groupPin = try groupGuest.groupMessages(groupID).first { $0.id == messageID }
        precondition(groupPin?.pinned == true)
        try groupGuest.configureGroupNotifications(groupID, muted: false, soundMuted: true)
        let reopenedGroup = try groupStore("group-bob").group(groupID)
        precondition(reopenedGroup?.muted == false && reopenedGroup?.soundMuted == true)
        let groupSearch = try await groupOwner.searchGroup(groupID, text: "ПРОВЕРКА")
        precondition(groupSearch.map(\.id) == [messageID])

        let applicantLink = try Invitation.create(name: "Боб", hosts: [], key: bob.signing,
                                                    cloud: (bobInvite.diskUrl, bob.publicKey), compact: true)
        let adminLink = try Invitation.create(name: "Алиса", hosts: [], key: alice.signing,
                                                cloud: (aliceInvite.diskUrl, alice.publicKey), compact: true)
        for approval in [false, true] {
            // A second explicit request has a newly signed invitation; a replay of the declined bytes stays resolved.
            let applicantLink = approval ? try Invitation.create(name: "Боб2", hosts: [], key: bob.signing,
                                                  cloud: (bobInvite.diskUrl, bob.publicKey), compact: true) : applicantLink
            try groupGuest.groupAction(.init(op: "contactAsk", group: groupID, value: applicantLink, author: alice.id),
                                       own: bob.id, name: "Боб")
            try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
            try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
            let pending = try groupOwner.group(groupID)
            precondition(pending?.pendingContactApplicants == [bob.id])
            precondition(pending?.contactRequests[bob.id] == applicantLink)
            try groupOwner.groupAction(.init(op: approval ? "contactAccept" : "contactDecline", group: groupID,
                                            value: approval ? adminLink : "", author: bob.id), own: alice.id, name: "Алиса")
            try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
            try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
            let ownerGroup = try groupOwner.group(groupID)
            let guestGroup = try groupGuest.group(groupID)
            let ownerContacts = try groupOwnerContext.fetch(FetchDescriptor<Contact>())
            let guestContacts = try groupGuestContext.fetch(FetchDescriptor<Contact>())
            precondition(ownerGroup?.pendingContactApplicants.isEmpty == true)
            precondition(guestGroup?.requestedContacts.contains(alice.id) == false)
            precondition(ownerContacts.map(\.fingerprint) == (approval ? [bob.id] : []))
            precondition(guestContacts.map(\.fingerprint) == (approval ? [alice.id] : []))
        }
        let contactNotices = try groupOwner.groupMessages(groupID).filter { $0.line.system == true && $0.line.text.contains("Заявка в контакты") }
        precondition(contactNotices.count == 2)
        print("PASS: group history search, private requests to the administrator, decline, accept, and stored decisions.")
        for index in 1...4 {
            try groupOwner.groupAction(.init(op: "say", group: groupID, value: "Страница \(index)"),
                                       own: alice.id, name: "Алиса")
        }
        let completeHistory = try groupOwner.groupMessages(groupID)
        var pages = try groupOwner.groupMessages(groupID, limit: 2)
        while let boundary = pages.first {
            let older = try groupOwner.groupMessages(groupID, limit: 2, before: boundary)
            guard !older.isEmpty else { break }
            precondition(Set(pages.map(\.id)).isDisjoint(with: older.map(\.id)))
            pages.insert(contentsOf: older, at: 0)
        }
        precondition(pages == completeHistory)
        let hidden = pages[pages.count - 2]
        try groupOwner.hideGroupMessages(groupID, messages: [hidden.id])
        let afterHiding = try groupOwner.groupMessages(groupID, limit: 2)
        precondition(afterHiding.map(\.id) == [pages[pages.count - 3].id, pages[pages.count - 1].id])
        print("PASS: group pages are adjacent and duplicate-free; hidden rows do not consume visible page slots.")

        try groupOwner.prepareProgressiveGroupRoutes(own: alice.id, knownPeers: [bob.id])
        try groupGuest.prepareProgressiveGroupRoutes(own: bob.id, knownPeers: [alice.id])
        for _ in 0..<3 {
            try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
            try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        }
        let meshOwner = try groupOwner.group(groupID)
        let meshGuest = try groupGuest.group(groupID)
        precondition(meshOwner?.progressivePeers == [bob.id] && meshGuest?.progressivePeers == [alice.id])
        try groupGuest.groupAction(.init(op: "say", group: groupID, value: "Прямой обмен группы"), own: bob.id, name: "Боб")
        let meshRows = try groupGuest.directMeshOutbox(peer: alice.id, scope: nil, own: bob.id)
        let meshEvent = try groupGuest.decode(meshRows.last!)
        let meshLine = meshEvent.meshWire!.line!.id
        let meshPacket = CloudPayload(packet: CloudPacket(name: "Боб", event: meshEvent))
        let meshAccepted = try groupOwner.importPacket(meshPacket, peer: bob.id, own: alice.id, marker: nil, route: "yggdrasil")
        precondition(meshAccepted == [meshEvent.id])
        try groupGuest.importPacket(.init(ack: meshEvent.id), peer: alice.id, own: bob.id, marker: nil, route: "yggdrasil")
        let meshReceived = try groupOwner.groupMessages(groupID).first { $0.id == meshLine }
        let meshSent = try groupGuest.groupMessages(groupID).first { $0.id == meshLine }
        precondition(meshReceived?.line.text == "Прямой обмен группы" && meshReceived?.deliveryRoutes == ["yggdrasil"])
        precondition(meshSent?.pending == false && meshSent?.deliveryRoutes == ["yggdrasil"])
        try groupOwner.importPacket(meshPacket, peer: bob.id, own: alice.id, marker: "disk-after-mesh")
        let afterMeshReplay = try groupStore("group-alice").groupMessages(groupID).filter { $0.id == meshLine }
        precondition(afterMeshReplay.count == 1 && afterMeshReplay[0].deliveryRoutes == ["yggdrasil"])
        do {
            let scratch = try groupContext("damaged-history")
            let original = try groupOwnerContext.fetch(FetchDescriptor<LocalGroupMessageRecord>()).first { $0.storageID == groupID + "/" + meshLine }!
            let damaged = LocalGroupMessageRecord(storageID: original.storageID, groupID: groupID,
                                                   time: original.time, payload: Data(original.payload.dropLast()))
            scratch.insert(damaged)
            try scratch.save()
            let reader = try groupStore("damaged-history")
            do {
                _ = try reader.groupMessages(groupID)
                preconditionFailure("Damaged group ciphertext was accepted")
            } catch {
                precondition(error.localizedDescription.contains("group-line"))
            }
            let retained = try groupContext("damaged-history").fetch(FetchDescriptor<LocalGroupMessageRecord>())
            precondition(retained.count == 1 && retained[0].payload == damaged.payload)
        }
        var repeatedNotifications = 0
        groupOwner.onGroupNotification = { _ in repeatedNotifications += 1 }
        _ = try groupOwner.seeGroupMessage(groupID, message: meshLine)
        let savedReadRow = try groupOwnerContext.fetch(FetchDescriptor<LocalGroupMessageRecord>()).first { $0.storageID == groupID + "/" + meshLine }!
        groupOwnerContext.delete(savedReadRow)
        try groupOwnerContext.save()
        let restoredOwner = try groupStore("group-alice")
        restoredOwner.onGroupNotification = { _ in repeatedNotifications += 1 }
        let restoredEvent = ChatEvent(peer: alice.id, own: bob.id, text: meshEvent.text, messageId: ChatEvent.identifier(), kind: "GROUP", revision: 0)
        _ = try restoredOwner.importPacket(.init(packet: CloudPacket(name: "Боб", event: restoredEvent)), peer: bob.id, own: alice.id, marker: "restored-group")
        let restoredLine = try restoredOwner.groupMessages(groupID).filter { $0.id == meshLine }
        precondition(restoredLine.count == 1 && restoredLine[0].deliveryRoutes == ["yggdrasil"] && repeatedNotifications == 0)
        let restoredRecord = try groupContext("group-alice").fetch(FetchDescriptor<LocalGroupMessageRecord>()).first { $0.storageID == groupID + "/" + meshLine }
        precondition(restoredRecord?.unread != true)
        print("PASS: read group receipt survives row removal, reopen and restored packet without another notification.")
        print("PASS: mesh replay after disk, reopen, damaged group ciphertext retained.")
        print("PASS: negotiated progressive group delivery uses independent authenticated packets and records the actual route.")

        let groupFile = OutgoingFile(name: "group-photo.jpg", mime: "image/jpeg", bytes: Data(repeating: 19, count: 40_000))
        try groupGuest.groupAction(.init(op: "say", group: groupID, value: "Подпись фото"),
                                   own: bob.id, name: "Боб", file: groupFile)
        let fileRows = try groupGuest.outbox(peer: alice.id, now: .now)
        let fileEvent = try fileRows.map { try groupGuest.decode($0) }.first { $0.attachment != nil }!
        let fileWire = fileEvent.meshWire!
        let fileLine = fileWire.line!
        let ref = fileEvent.attachment!
        let blobKeyBytes = Data(repeating: 53, count: 32)
        let blobNonce = Data(repeating: 9, count: 12)
        let blobKey = GroupBlobKey(key: blobKeyBytes.base64EncodedString(), nonce: blobNonce.base64EncodedString())
        let aad = Data("submarine-group-file-v1\n\(groupID)\n\(fileLine.id)\n\(bob.id)\n\(ref.id)\n\(ref.sha256)\n\(ref.size)".utf8)
        let encryptedBlob = try AES.GCM.seal(groupFile.bytes, using: SymmetricKey(data: blobKeyBytes),
                                            nonce: AES.GCM.Nonce(data: blobNonce), authenticating: aad)
        let metadata = CloudPayload(groupBlob: blobKey, packet: .init(name: "Боб", event: fileEvent))
        let fileRoot = account("bob").path + "/" + CloudPayload.mailbox(sender: bob.id, recipient: alice.id)
        try await transit.ensure(fileRoot)
        try await transit.upload(path: fileRoot + "/" + fileEvent.id + ".bin", bytes: bob.seal(metadata.encoded(), to: aliceInvite))
        try await transit.upload(path: account("bob").path + "/group-media/" + fileLine.id + ".bin",
                                 bytes: encryptedBlob.ciphertext + encryptedBlob.tag)
        let groupTransfers = IncomingAttachmentTransfers.shared
        let blobPath = "/group-media/" + fileLine.id + ".bin"
        var observedGroupTransfer = false
        transit.beforeDownload = { path in
            guard path == blobPath else { return }
            try await Task.sleep(for: .milliseconds(800))
            precondition(groupTransfers.pending[groupID]?.map(\.id) == [fileLine.id])
            precondition(groupTransfers.pending[bob.id] == nil)
            observedGroupTransfer = true
            throw URLError(.timedOut)
        }
        do {
            try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
            preconditionFailure("An interrupted group download must remain retryable")
        } catch let error as URLError where error.code == .timedOut {}
        precondition(observedGroupTransfer)
        let marker = groupTransfers.pending[groupID]?.first?.retryMarker
        precondition(marker != nil)
        ownerSend.retryDownload(marker!)
        transit.beforeDownload = nil
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        precondition(groupTransfers.pending[groupID] == nil)
        let importedGroupFile = try groupOwner.groupMessages(groupID).first { $0.id == fileLine.id }
        let importedGroupBytes = try groupOwner.attachment(eventID: fileEvent.id)
        precondition(importedGroupFile?.line.text == "Подпись фото" && importedGroupBytes == groupFile.bytes)
        let duplicate = try groupOwner.isNewGroupAttachment(fileWire, peer: bob.id, eventID: fileEvent.id)
        let wrongSender = try groupOwner.isNewGroupAttachment(fileWire, peer: alice.id, eventID: ChatEvent.identifier())
        precondition(!duplicate && !wrongSender)
        print("PASS: authenticated group attachment, isolated retry, receipt and replay suppression.")

        let albumFiles = [OutgoingFile(name: "1.jpg", mime: "image/jpeg", bytes: Data(repeating: 81, count: 100)),
                          OutgoingFile(name: "2.jpg", mime: "image/jpeg", bytes: Data(repeating: 82, count: 100))]
        let localAlbum = try store("personal-album")
        let albumID = ChatEvent.identifier()
        let albumEvents = albumFiles.enumerated().map { index, file in
            ChatEvent(peer: bob.id, own: alice.id, text: index == 0 ? "Альбом" : "", attachment: file.reference, albumId: albumID)
        }
        try localAlbum.queueBatch(zip(albumEvents, albumFiles).map { ($0.0, $0.1.bytes) })
        let ids = albumEvents.map(\.id)
        let mark = ChatEvent.reactions[0]
        try localAlbum.reactToAlbum([ids[0]], own: alice.id, emoji: mark)
        try localAlbum.reactToAlbum(ids, own: alice.id, emoji: mark)
        for id in ids {
            let photo = try localAlbum.albumPhoto(id)
            precondition(photo?.reactions[alice.id]?.contains(mark) == true)
        }
        try localAlbum.reactToAlbum(ids, own: alice.id, emoji: mark)
        for id in ids {
            let photo = try localAlbum.albumPhoto(id)
            precondition(photo?.reactions[alice.id]?.contains(mark) != true)
        }
        print("PASS: partial album reaction, toggle all, per-actor intersection and missing last route.")
        let personalRows = try localAlbum.page(peer: bob.id)
        let personalTimeline = AlbumHistoryRow<ChatLine>.grouped(Array(personalRows.reversed()), album: \.albumKey, position: \.event.timestamp)
        precondition(personalTimeline.count == 1 && personalTimeline[0].items.count == 2)
        try localAlbum.deleteMessages([personalRows[0]], own: alice.id)
        let surviving = try localAlbum.page(peer: bob.id)
        precondition(surviving.count == 1 && surviving[0].albumKey != nil)

        do {
            let album = ChatEvent.identifier()
            let cancelled = AlbumCancellation(album: album, position: 0)
            let wire = GroupWire(op: "meshAlbumCancel", group: groupID, value: cancelled.encoded, author: bob.id)
            let request = ChatEvent(peer: alice.id, own: bob.id, text: String(decoding: try JSONEncoder().encode(wire), as: UTF8.self),
                                    messageId: ChatEvent.identifier(), kind: "GROUP", revision: 0)
            for _ in 0..<2 {
                try groupOwner.importPacket(.init(packet: .init(name: "Bob", event: request)), peer: bob.id, own: alice.id, marker: nil)
            }
            let snapshot = try groupStore("group-alice").group(groupID)
            precondition(snapshot?.cancelledPhotos?[bob.id + "/" + album] == [0])
            precondition(snapshot?.cancelledPhotos?[alice.id + "/" + album] == nil)
            print("PASS: author-scoped group cancellation survives duplicate receipt and store reopening.")
        }
        try groupGuest.groupAlbum(.init(op: "say", group: groupID, value: "Альбом группы"), own: bob.id, name: "Боб", files: albumFiles)
        let albumOutbox = try groupGuest.outbox(peer: alice.id, now: .now)
        let packets = try albumOutbox.map { try groupGuest.decode($0) }.filter { event in
            event.meshWire?.albumPart(file: event.attachment) != nil
        }
        precondition(packets.count == 2)
        let parts = packets.compactMap { $0.meshWire?.albumPart(file: $0.attachment) }
        precondition(Set(parts.map(\.id)).count == 1 && Set(parts.map(\.position)) == [0, 1])
        precondition(packets.allSatisfy { $0.meshWire?.line?.album == nil })
        for event in packets.reversed() {
            let part = event.meshWire!.albumPart(file: event.attachment)!
            try groupOwner.importPacket(.init(packet: .init(name: "Боб", event: event, attachment: albumFiles[part.position].bytes)),
                                        peer: bob.id, own: alice.id, marker: nil, route: "yggdrasil")
            try groupGuest.importPacket(.init(ack: event.id), peer: alice.id, own: bob.id, marker: nil, route: "yggdrasil")
        }
        let receivedAlbum = try groupOwner.groupMessages(groupID).filter { $0.line.album?.id == parts[0].id }
        let cache = ConversationTimelineCache<GroupMessage>()
        var builds = 0
        for page in [receivedAlbum, receivedAlbum, Array(receivedAlbum.dropLast())] {
            _ = cache.rows(for: page) {
                builds += 1
                return AlbumHistoryRow<GroupMessage>.grouped(page, album: \.albumKey, position: { Int64($0.line.album!.position) })
            }
        }
        precondition(builds == 2)
        var markBuilds = 0
        func marks(_ route: String) -> [String: HistorySeries.Mark] {
            cache.marks(grouping: true, eachTime: false) {
                markBuilds += 1
                return [.init(author: "peer", time: 1, forwarded: false, routes: [route])]
            }
        }
        let lastPage = Array(receivedAlbum.dropLast())
        let rowID = lastPage[0].albumKey ?? lastPage[0].id
        for _ in 0..<100 {
            precondition(marks("disk")[rowID]?.routes == ["disk"])
        }
        precondition(markBuilds == 1)
        cache.invalidateMarks()
        precondition(marks("webrtc")[rowID]?.routes == ["webrtc"] && markBuilds == 2)
        var circleLookups = 0
        for _ in 0..<100 {
            let id = cache.newestCircle(for: lastPage) {
                circleLookups += 1
                return nil
            }
            precondition(id == nil)
        }
        let changedCircle = cache.newestCircle(for: receivedAlbum) {
            circleLookups += 1
            return rowID
        }
        precondition(changedCircle == rowID && circleLookups == 2)
        print("PASS: scroll reuses album rows and changes invalidate the cache.")
        let groupTimeline = AlbumHistoryRow<GroupMessage>.grouped(receivedAlbum, album: \.albumKey, position: { Int64($0.line.album!.position) })
        precondition(groupTimeline.count == 1 && groupTimeline[0].items.map { $0.line.album!.position } == [0, 1])
        let senderAlbum = try groupGuest.groupMessages(groupID).filter { $0.line.album?.id == parts[0].id }
        let groupPacketIndex = try groupGuest.groupDeliveryPackets(groupID, messages: senderAlbum.map(\.id))
        precondition(groupPacketIndex.count == 2 && groupPacketIndex.values.allSatisfy { GroupDeliveryProgress.evaluate($0, direct: [], disk: []) == .delivered })
        let mixed = [GroupDeliveryPacket(id: "a", delivered: true, uploaded: false, route: "yggdrasil"),
                     GroupDeliveryPacket(id: "b", delivered: false, uploaded: false, route: nil)]
        precondition(GroupDeliveryProgress.evaluate(mixed, direct: [], disk: []) == .partial)
        print("PASS: personal album grouping, partial deletion, Android group album tokens, out-of-order receive, and per-line delivery index.")

        let idleStart = Date()
        let localIdle = DirectChatIdlePolicy(closedMinutes: 4, openMinutes: 15)
        let remoteIdle = DirectChatIdlePolicy(closedMinutes: 10, openMinutes: 20)
        var idle = DirectChatIdleWindow(connectedAt: idleStart)
        precondition(!idle.expired(at: idleStart.addingTimeInterval(4 * 60), localOpen: false, remoteOpen: false, local: localIdle, remote: remoteIdle))
        precondition(idle.expired(at: idleStart.addingTimeInterval(10 * 60), localOpen: false, remoteOpen: false, local: localIdle, remote: remoteIdle))
        idle = DirectChatIdleWindow(connectedAt: idleStart)
        precondition(!idle.expired(at: idleStart.addingTimeInterval(15 * 60), localOpen: true, remoteOpen: false, local: localIdle, remote: remoteIdle))
        precondition(idle.expired(at: idleStart.addingTimeInterval(20 * 60), localOpen: true, remoteOpen: false, local: localIdle, remote: remoteIdle))
        print("PASS: shared idle policy uses the longer window and keepalive does not count as user activity.")

        do {
            let text = "Проверка группы"
            try groupGuest.hideGroupMessage(groupID, message: messageID)
            try groupGuest.groupAction(.init(op: "say", group: groupID, value: text), own: bob.id, name: "Боб")
            let repeated = try groupGuest.groupMessages(groupID).filter { $0.line.text == text && !$0.hidden }
            precondition(repeated.count == 1 && repeated[0].id != messageID)
            print("PASS: resending identical text after local deletion creates an independent group message.")
        }
        try groupOwner.groupAction(.init(op: "kick", group: groupID, value: bob.id), own: alice.id, name: "Алиса")
        try await ownerSend.sync(peer: bobInvite, name: "Алиса") {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб") {}
        let removed = try groupGuest.group(groupID)
        precondition(removed?.closed == true && removed?.members == [alice.id])
        print("PASS: group invitation, joining, moderated message echo, shared pin, silence preference, and removal.")

        let publicID = try groupOwner.createGroup(title: "Без списка контактов", invitees: [:], own: alice.id, name: "Алиса")
        try groupOwner.groupAlbum(.init(op: "say", group: publicID, value: "Локальный альбом"), own: alice.id, name: "Алиса", files: albumFiles)
        let localPhotos = try groupOwner.groupMessages(publicID).filter { $0.line.album != nil }
        precondition(localPhotos.count == 2)
        for photo in localPhotos {
            let bytes = try groupOwner.attachment(eventID: photo.packet!)
            precondition(bytes == albumFiles[photo.line.album!.position].bytes)
        }
        try groupOwner.reactToGroupAlbum(publicID, ids: localPhotos.map(\.id), own: alice.id, name: "Алиса", emoji: "❤️")
        let reacted = try groupOwner.groupMessages(publicID).filter { $0.line.album != nil }
        precondition(reacted.allSatisfy { $0.reactions[alice.id]?.contains("❤️") == true })
        print("PASS: local group album retains encrypted images and common reactions.")
        let publicGroup = try groupOwner.group(publicID)!
        let client = PublicGroupJoinClient()
        let draft = try client.draft(group: publicGroup, origin: "https://submarine.example", admin: aliceInvite,
                                     duration: .week, crypto: alice)
        let address = try GroupJoinAddress.parse(draft.url)
        let appLink = "submarine://group-join/" + Data(address.link.utf8).base64URL
        let decodedLink = try GroupJoinAddress.parse(appLink)
        precondition(decodedLink == address)
        precondition((try? GroupJoinAddress.parse(address.link + "?redirect=yes")) == nil)
        precondition((try? GroupJoinAddress.server("https://submarine.example@wrong.example")) == nil)
        let preview = PublicGroupPreview(address: address,
                                         descriptor: .init(group: publicID, link: address.id, title: publicGroup.title,
                                                           origin: address.origin, admin: aliceInvite), expires: nil)
        let join = try client.application(for: preview, guest: bobInvite, crypto: bob)
        let joinEnvelope = try JSONSerialization.jsonObject(with: GroupJoinAddress.decode(join.envelope, limit: 16000)) as! [String: String]
        precondition(joinEnvelope["key"] == bobInvite.signingKey)
        let sealed = try GroupJoinAddress.decode(joinEnvelope["data"]!, limit: 12000)
        let application = try JSONSerialization.jsonObject(with: alice.open(sealed, from: bobInvite)) as! [String: Any]
        precondition(application["request"] as? String == join.id && application["group"] as? String == publicID)
        try groupGuest.preparePublicApplication(join, preview: preview, own: bob.id)
        let waiting = try groupStore("group-bob").group(publicID)
        precondition(waiting?.publicApplication?.id == join.id && waiting?.requested == true)
        try groupOwner.savePublicLink(draft, group: publicID, own: alice.id)
        let review = PublicGroupReview(url: address.link, id: join.id, guest: bobInvite)
        let approved = PublicGroupDecision(review: review, approve: true)
        try groupOwner.queuePublicDecision(approved, group: publicID, own: alice.id)
        let decisionRecord = try groupStore("group-alice").group(publicID)
        precondition(decisionRecord?.publicDecisions == [approved])
        try groupOwner.finishPublicDecision(approved, group: publicID, own: alice.id)
        let privateMessage = ChatEvent(peer: bob.id, own: alice.id, text: "Личное сообщение")
        try groupOwner.queue(privateMessage)
        try await ownerSend.sync(peer: bobInvite, name: "Алиса", groupScope: [publicID]) {}
        try await guestSend.sync(peer: aliceInvite, name: "Боб", groupScope: [publicID]) {}
        let accepted = try groupGuest.group(publicID)
        precondition(accepted?.publicApplication == nil && accepted?.members == [alice.id, bob.id])
        let privateOutbox = try groupOwner.outbox(peer: bob.id, now: .now)
        precondition(privateOutbox.contains { $0.eventID == privateMessage.id && $0.attempt == 0 })
        let scoped = try groupGuest.scopedGroupCredentials()
        precondition(scoped[alice.id]?.groups == [publicID])
        print("PASS: public group link, encrypted application, restart-safe approval, and group-only transport.")


    }

    @MainActor
    private static func seed(model: Schema, config: ModelConfiguration, key: SymmetricKey, count: Int) throws {
        let encoder = JSONEncoder()
        let peer = String(repeating: "a", count: 64)
        let own = String(repeating: "b", count: 64)
        let container = try ModelContainer(for: model, configurations: [config])
        for start in stride(from: 0, to: count, by: 1000) {
            let context = ModelContext(container)
            context.autosaveEnabled = false
            for index in start..<min(start + 1000, count) {
                let event = ChatEvent(peer: peer, own: own, text: "Synthetic history message \(index)")
                let data = try AES.GCM.seal(encoder.encode(event), using: key,
                                           authenticating: Data(event.id.utf8)).combined!
                context.insert(ChatRecord(event: event, peer: peer, ordinal: Int64(index + 1),
                                          outgoing: false, encrypted: data))
            }
            try context.save()
        }
    }

    @MainActor
    private static func scale(model: Schema, config: ModelConfiguration, key: SymmetricKey, count: Int) throws {
        let clock = ContinuousClock()
        let peer = String(repeating: "a", count: 64)
        let started = clock.now
        let container = try ModelContainer(for: model, configurations: [config])
        let database = ChatStore(context: ModelContext(container), key: key)
        var page = try database.page(peer: peer)
        let opening = started.duration(to: clock.now)
        let traversing = clock.now
        var rows = page.count
        for _ in 1..<20 {
            guard let last = page.last else { break }
            page = try database.page(peer: peer, before: last.ordinal)
            rows += page.count
        }
        let paging = traversing.duration(to: clock.now)
        var usage = rusage()
        getrusage(RUSAGE_SELF, &usage)
        func milliseconds(_ duration: Duration) -> Double {
            Double(duration.components.seconds) * 1000 + Double(duration.components.attoseconds) / 1e15
        }
        precondition(rows == min(count, 1000))
        print(String(format: "%d rows, open + first page %.1f ms, next pages %.1f ms, peak %.1f MiB",
                     count, milliseconds(opening), milliseconds(paging), Double(usage.ru_maxrss) / 1_048_576))
    }

}
