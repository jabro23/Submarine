import CryptoKit
import Foundation
import SwiftData

private actor ArchiveFixture: AttachmentArchiveStorage {
    enum Fault: Equatable { case none, offline, afterUpload, cancelDuringUpload, wrongSize, wrongHash, quota, authorization, noHash, corrupted }
    private var folders = Set<String>()
    private var blobs: [String: Data] = [:]
    private var fault = Fault.none
    private var uploads = 0
    private var justUploaded = false
    var uploadCount: Int { uploads }
    func setFault(_ value: Fault) { fault = value; justUploaded = false }
    func corrupt(_ path: String) { if let old = blobs[path] { blobs[path] = Data(repeating: 0, count: old.count) } }
    func archiveDirectory(_ path: String) throws { try check(); folders.insert(path) }
    func archiveCreateExclusiveDirectory(_ path: String) throws -> Bool { try check(); return folders.insert(path).inserted }
    func archiveDirectoryExists(_ path: String) throws -> Bool { try check(); return folders.contains(path) }
    func archiveHasChildren(_ path: String) throws -> Bool {
        try check(); guard folders.contains(path) else { throw DiskError(status: 404) }
        return !children(path).isEmpty
    }
    func archiveContainsOnly(_ path: String, child: String) throws -> Bool { try check(); return children(path) == [child] }
    func archiveMetadata(_ path: String) throws -> AttachmentArchiveMetadata? {
        try check()
        guard let data = blobs[path] else { return nil }
        return AttachmentArchiveMetadata(size: data.count + (fault == .wrongSize ? 1 : 0),
                                         sha256: fault == .noHash ? nil : fault == .wrongHash ? String(repeating: "0", count: 64) : Invitation.digest(data))
    }
    func archiveUpload(_ path: String, bytes: Data) throws {
        try check(); if fault == .quota { throw DiskError(status: 507) }
        blobs[path] = bytes; uploads += 1; justUploaded = true
        if fault == .cancelDuringUpload { throw CancellationError() }
    }
    func archiveDownload(_ path: String) throws -> Data {
        try check(); guard let data = blobs[path] else { throw DiskError(status: 404) }
        return fault == .corrupted ? Data(repeating: 0, count: data.count) : data
    }
    func archiveRemove(_ path: String) throws {
        try check()
        blobs = blobs.filter { $0.key != path && !$0.key.hasPrefix(path + "/") }
        folders = folders.filter { $0 != path && !$0.hasPrefix(path + "/") }
    }
    private func children(_ path: String) -> Set<String> {
        let prefix = path + "/"
        return Set((Array(folders) + Array(blobs.keys)).filter { $0.hasPrefix(prefix) }
            .compactMap { $0.dropFirst(prefix.count).split(separator: "/").first.map(String.init) })
    }
    private func check() throws {
        if fault == .offline || fault == .afterUpload && justUploaded { throw URLError(.notConnectedToInternet) }
        if fault == .authorization { throw DiskError(status: 401) }
    }
}

private func assertThat(_ value: Bool, file: StaticString = #file, line: UInt = #line) {
    precondition(value, "Assertion failed", file: file, line: line)
}

@main
struct AttachmentVaultTests {
    static func main() async throws {
        let directory = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        let crypto = try CloudCrypto(signing: .init(rawRepresentation: Data(repeating: 1, count: 32)),
                                     encryption: .init(rawRepresentation: Data(repeating: 2, count: 32)), keyID: 0x1234_abcd)
        let bytes = Data("synthetic attachment — not user content".utf8)
        let hash = Invitation.digest(bytes)
        let root = try AttachmentArchiveRecord.root(for: "app:/submarine-00000000-0000-4000-8000-000000000001")
        let name = try AttachmentArchiveRecord.objectName(secret: crypto.portablePrivateKeyset, sha256: hash)
        let record = AttachmentArchiveRecord(root: root, name: name, sha256: hash, size: bytes.count)
        let one = "00000000-0000-4000-8000-000000000002", two = "00000000-0000-4000-8000-000000000003"
        func expectFailure(_ action: () async throws -> Void) async {
            do { try await action(); preconditionFailure("Expected failure") } catch { }
        }
        let storage = ArchiveFixture()
        let archive = AttachmentArchiveStore(storage: storage, encrypt: { try crypto.encryptHistory($0, plaintext: $1, preferPostQuantum: false) },
                                             decrypt: { try crypto.decryptHistory($0, envelope: $1) })
        let local = try AttachmentVaultFiles(profile: crypto.id, directory: directory, key: SymmetricKey(data: Data(repeating: 3, count: 32)))
        try local.save(record); try local.setManualPending(true)
        let restarted = try AttachmentVaultFiles(profile: crypto.id, directory: directory, key: SymmetricKey(data: Data(repeating: 3, count: 32)))
        assertThat(try restarted.manualPending()); assertThat(try restarted.record(hash) == record)
        await storage.setFault(.offline)
        await expectFailure { _ = try await archive.backup(record, owner: one, plaintext: bytes) }
        assertThat(try restarted.record(hash)?.verified == false)
        await storage.setFault(.afterUpload)
        await expectFailure { _ = try await archive.backup(record, owner: one, plaintext: bytes) }
        assertThat(await storage.uploadCount == 1)
        await storage.setFault(.none)
        let confirmed = try await archive.backup(record, owner: one, plaintext: bytes)
        assertThat(confirmed.verified && confirmed.size == bytes.count)
        assertThat(await storage.uploadCount == 1)
        try restarted.save(confirmed)
        let restored = try await archive.restore(confirmed); assertThat(restored == bytes)
        try restarted.saveRecovered(restored, for: confirmed)
        let file = ChatEvent.AttachmentReference(id: ChatEvent.identifier(), name: "synthetic.txt", mime: "text/plain", size: bytes.count, sha256: hash)
        assertThat(try restarted.recovered(file) == bytes)
        let duplicate = try await archive.backup(confirmed, owner: two, plaintext: bytes)
        assertThat(duplicate.verified); assertThat(await storage.uploadCount == 1)
        let forgottenOne = try await archive.forget(confirmed, owner: one, stillUnreferenced: { true }); assertThat(forgottenOne)
        assertThat(try await archive.restore(duplicate) == bytes)
        let reappeared = try await archive.forget(confirmed, owner: two, stillUnreferenced: { false }); assertThat(!reappeared)
        assertThat(try await archive.restore(duplicate) == bytes)
        let forgottenTwo = try await archive.forget(confirmed, owner: two, stillUnreferenced: { true }); assertThat(forgottenTwo)
        await expectFailure { _ = try await archive.restore(duplicate) }
        for fault in [ArchiveFixture.Fault.wrongSize, .wrongHash, .authorization, .quota] {
            let disk = ArchiveFixture(); await disk.setFault(fault)
            let failing = AttachmentArchiveStore(storage: disk, encrypt: archive.encrypt, decrypt: archive.decrypt)
            await expectFailure { _ = try await failing.backup(record, owner: one, plaintext: bytes) }
        }
        let interrupted = ArchiveFixture()
        let interruptedArchive = AttachmentArchiveStore(storage: interrupted, encrypt: archive.encrypt, decrypt: archive.decrypt)
        await interrupted.setFault(.cancelDuringUpload)
        await expectFailure { _ = try await interruptedArchive.backup(record, owner: one, plaintext: bytes) }
        await interrupted.setFault(.none)
        let retried = try await interruptedArchive.backup(record, owner: one, plaintext: bytes)
        assertThat(retried.verified); assertThat(await interrupted.uploadCount == 1)
        let noHashDisk = ArchiveFixture(); await noHashDisk.setFault(.noHash)
        let noHashArchive = AttachmentArchiveStore(storage: noHashDisk, encrypt: archive.encrypt, decrypt: archive.decrypt)
        let noHash = try await noHashArchive.backup(record, owner: one, plaintext: bytes)
        assertThat(noHash.verified)
        await noHashDisk.setFault(.corrupted)
        await expectFailure { _ = try await noHashArchive.restore(noHash) }
        await noHashDisk.setFault(.none)
        let lock = "\(root)/locks/\(name)"
        _ = try await noHashDisk.archiveCreateExclusiveDirectory(lock)
        await expectFailure { _ = try await noHashArchive.backup(record, owner: two, plaintext: bytes) }
        try await noHashDisk.archiveRemove(lock)
        try restarted.setManualPending(false)
        assertThat(try !restarted.manualPending())
        try databaseTests(crypto: crypto, confirmed: confirmed, bytes: bytes)
        try emergencyTests(crypto: crypto, directory: directory)
        policyTests()
        // Synthetic cross-language fixtures only. No account data or private user key is read.
        try crypto.portablePrivateKeyset.write(to: directory.appendingPathComponent("vault-fixture.keyset"))
        try crypto.signing.publicKey.derRepresentation.write(to: directory.appendingPathComponent("vault-fixture.pub"))
        try bytes.write(to: directory.appendingPathComponent("vault-fixture.plain"))
        try Data(name.utf8).write(to: directory.appendingPathComponent("vault-fixture.name"))
        try crypto.encryptHistory(record.binding, plaintext: bytes, preferPostQuantum: false).write(to: directory.appendingPathComponent("vault-fixture.swift"))
        if FileManager.default.fileExists(atPath: directory.appendingPathComponent("vault-fixture.java").path) {
            let java = try Data(contentsOf: directory.appendingPathComponent("vault-fixture.java"))
            assertThat(try crypto.decryptHistory(record.binding, envelope: java) == bytes)
        }
        print("Attachment vault: journal, offline retry, metadata validation, ownership, restoration, quota, authorization and local eviction passed.")
    }

    private static func policyTests() {
        let grace = AttachmentVaultPolicy.grace
        let disabled = UnusedAttachmentCleanupPolicy(enabled: false)
        assertThat(disabled.minimumAge(manual: false, pressure: true) == nil)
        assertThat(disabled.minimumAge(manual: true, pressure: false) == grace)
        let policy = UnusedAttachmentCleanupPolicy(ageDays: 30, phoneLimitMiB: 512, diskLimitMiB: 1024, phoneFreeMiB: 256, diskFreeMiB: 128)
        assertThat(policy.minimumAge(manual: false, pressure: false) == 30 * UnusedAttachmentCleanupPolicy.day)
        assertThat(policy.minimumAge(manual: false, pressure: true) == grace)
        assertThat(policy.underPressure(used: 512 * 1_048_576, free: nil, limitMiB: policy.phoneLimitMiB, minimumFreeMiB: policy.phoneFreeMiB))
        assertThat(!policy.underPressure(used: 512 * 1_048_576, free: nil, limitMiB: policy.diskLimitMiB, minimumFreeMiB: policy.diskFreeMiB))
        assertThat(policy.underPressure(used: nil, free: 64 * 1_048_576, limitMiB: policy.diskLimitMiB, minimumFreeMiB: policy.diskFreeMiB))
        assertThat(UnusedAttachmentCleanupPolicy(ageDays: 0).minimumAge(manual: false, pressure: false) == nil)
        let emergency = EmergencyAttachmentCleanupPolicy()
        assertThat(emergency.enabled && emergency.requiredReclaim(free: 0, incoming: 1) == 256 * 1_048_576 + 1)
        assertThat(EmergencyAttachmentCleanupPolicy(enabled: false).requiredReclaim(free: 0, incoming: 1) == 0)
        assertThat(emergency.requiredReclaim(free: 512 * 1_048_576, incoming: 1) == 0)
        assertThat(EmergencyAttachmentCleanupPolicy.isOutOfSpace(NSError(domain: NSCocoaErrorDomain, code: NSFileWriteOutOfSpaceError)))
        let highMinimum = EmergencyAttachmentCleanupPolicy(reserveMiB: 4096)
        assertThat(highMinimum.requiredReclaim(free: 2048 * 1_048_576, incoming: 1) > 0)
        assertThat(highMinimum.criticalReclaim(free: 2048 * 1_048_576, incoming: 1) == 0)
        assertThat(highMinimum.criticalReclaim(free: 0, incoming: 1024) == 1_048_576 + 1024)
        assertThat(EmergencyAttachmentCleanupPolicy(reserveMiB: 0).criticalReclaim(free: 0, incoming: 1024) == 1_048_576 + 1024)
        assertThat(EmergencyAttachmentCleanupPolicy(enabled: false).criticalReclaim(free: 0, incoming: 1024) == 0)

        let suite = "AttachmentCleanupTests-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let factory = UnusedAttachmentCleanupPolicy.settings(defaults: defaults)
        assertThat(factory.enabled && factory.ageDays == 90 && factory.phoneLimitMiB == 0 && factory.diskLimitMiB == 0)
        assertThat(factory.phoneFreeMiB == 256 && factory.diskFreeMiB == 256)
        defaults.set(14, forKey: UnusedAttachmentCleanupPolicy.ageKey)
        defaults.set(0, forKey: UnusedAttachmentCleanupPolicy.diskFreeKey)
        let configured = UnusedAttachmentCleanupPolicy.settings(defaults: defaults)
        assertThat(configured.ageDays == 14 && configured.diskFreeMiB == 0)
        defaults.removeObject(forKey: PhoneStorageCleanupThreshold.key)
        defaults.set(512, forKey: UnusedAttachmentCleanupPolicy.phoneFreeKey)
        defaults.set(128, forKey: EmergencyAttachmentCleanupPolicy.reserveKey)
        assertThat(PhoneStorageCleanupThreshold.current(defaults: defaults) == 512)
        defaults.set(0, forKey: PhoneStorageCleanupThreshold.key)
        assertThat(PhoneStorageCleanupThreshold.current(defaults: defaults) == 0)
        defaults.removeObject(forKey: PhoneStorageCleanupThreshold.key)
        defaults.set(0, forKey: UnusedAttachmentCleanupPolicy.phoneFreeKey)
        assertThat(PhoneStorageCleanupThreshold.current(defaults: defaults) == 128)
        print("Cleanup policy: shared free-space threshold, migration, independent limits, and emergency fallback passed.")
    }

    @MainActor
    private static func emergencyTests(crypto: CloudCrypto, directory: URL) throws {
        let schema = Schema([Contact.self, SavedMessage.self, ChatRecord.self, DiskReceipt.self, LocalGroupRecord.self, LocalGroupMessageRecord.self, LocalGroupReadReceipt.self])
        let config = ModelConfiguration(schema: schema, url: directory.appendingPathComponent("emergency-\(UUID().uuidString).store"), cloudKitDatabase: .none)
        let container = try ModelContainer(for: schema, configurations: [config])
        let context = ModelContext(container); context.autosaveEnabled = false
        let store = ChatStore(context: context, key: SymmetricKey(data: Data(repeating: 5, count: 32)))
        let peer = String(repeating: "d", count: 64), other = String(repeating: "e", count: 64)
        let now = Date()
        func queue(_ name: String, peer target: String = "", delivered: Bool = false) throws -> ChatEvent {
            let file = OutgoingFile(name: name + ".txt", mime: "text/plain", bytes: Data(name.utf8))
            let event = ChatEvent(peer: target.isEmpty ? peer : target, own: crypto.id, text: "", attachment: file.reference)
            try store.queue(event, file: file.bytes)
            if delivered {
                let row = try context.fetch(FetchDescriptor<ChatRecord>()).first { $0.eventID == event.id }!
                try store.uploaded(row, at: now)
                _ = try store.acknowledgeDiskReceipts(peer: event.chatId, ids: [event.id])
            }
            return event
        }
        let old = try queue("old delivered", delivered: true)
        let unused = try queue("newer unused", delivered: true)
        try store.hide(try store.page(peer: peer).first { $0.id == unused.id }!)
        assertThat(try store.reclaimEmergencyAttachments(requiredBytes: 1, now: now) > 0)
        assertThat(try store.attachment(eventID: unused.id) == nil)
        assertThat(try store.attachment(eventID: old.id) != nil)
        let firstCleanup = try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: now, minimumAge: nil, includeEmergency: true)
        assertThat(firstCleanup.count == 1 && firstCleanup[0].eventID == unused.id)
        try store.markDiskCopyPruned(firstCleanup[0])
        let pinned = try queue("pin", delivered: true)
        try store.setPinned(try store.page(peer: peer).first { $0.id == pinned.id }!, true)
        let pending = try queue("undelivered")
        let saved = try queue("local saved", peer: ChatStore.savedPeer)
        let incomingFile = OutgoingFile(name: "incoming.txt", mime: "text/plain", bytes: Data("unread incoming".utf8))
        let incoming = ChatEvent(peer: crypto.id, own: peer, text: "", attachment: incomingFile.reference)
        let packet = CloudPacket(name: "Guest", event: incoming, attachment: incomingFile.bytes)
        let accepted = try store.importPacket(CloudPayload(packet: packet), peer: peer, own: crypto.id, marker: "test-incoming")
        assertThat(accepted.contains(incoming.id))
        let freed = try store.reclaimEmergencyAttachments(requiredBytes: Int64.max, now: now)
        assertThat(freed > 0)
        assertThat(try store.attachment(eventID: old.id) == nil)
        assertThat(try !store.page(peer: peer).contains { $0.id == old.id })
        for event in [pinned, pending, saved, incoming] { assertThat(try store.attachment(eventID: event.id) != nil) }
        assertThat(try store.emergencyDiskQueueCount() == 1)
        let reopenedContainer = try ModelContainer(for: schema, configurations: [config])
        let reopenedStore = ChatStore(context: ModelContext(reopenedContainer), key: SymmetricKey(data: Data(repeating: 5, count: 32)))
        assertThat(try reopenedStore.emergencyDiskQueueCount() == 1)
        assertThat(try reopenedStore.obsoleteDiskCleanupCandidates(own: crypto.id, now: now, minimumAge: nil, includeEmergency: true).first?.eventID == old.id)
        assertThat(try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: now, minimumAge: nil).isEmpty)
        let queued = try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: now, minimumAge: nil, includeEmergency: true)
        assertThat(queued.count == 1 && queued.first?.eventID == old.id)
        try store.markDiskCopyPruned(queued[0])
        assertThat(try store.emergencyDiskQueueCount() == 0)
        // A group member who is still offline must prevent emergency eviction of the entire group file.
        let group = try store.createGroup(title: "Emergency test", invitees: [peer: "Bob", other: "Carol"], own: crypto.id, name: "Owner")
        for member in [peer, other] {
            let wire = GroupWire(op: "join", group: group, version: 1)
            let join = ChatEvent(peer: crypto.id, own: member, text: String(decoding: try JSONEncoder().encode(wire), as: UTF8.self), messageId: ChatEvent.identifier(), kind: "GROUP", revision: 0)
            _ = try store.importPacket(CloudPayload(packet: CloudPacket(name: "Guest", event: join)), peer: member, own: crypto.id, marker: nil)
        }
        let groupFile = OutgoingFile(name: "old-group.txt", mime: "text/plain", bytes: Data("old group".utf8))
        try store.groupAction(.init(op: "say", group: group, value: ""), own: crypto.id, name: "Owner", file: groupFile)
        let groupPackets = try context.fetch(FetchDescriptor<ChatRecord>()).filter { $0.wireGroup == group && $0.outgoing && $0.encryptedAttachment != nil }
        assertThat(groupPackets.count == 2)
        for packet in groupPackets { try store.uploaded(packet, at: now) }
        _ = try store.acknowledgeDiskReceipts(peer: groupPackets[0].peer, ids: [groupPackets[0].eventID])
        assertThat(try store.reclaimEmergencyAttachments(requiredBytes: Int64.max, now: now) == 0)
        _ = try store.acknowledgeDiskReceipts(peer: groupPackets[1].peer, ids: [groupPackets[1].eventID])
        assertThat(try store.reclaimEmergencyAttachments(requiredBytes: Int64.max, now: now) > 0)
        assertThat(try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: now, minimumAge: nil, includeEmergency: true).filter { $0.wireGroup == group }.count == 2)
        print("Emergency cleanup: protects pinned, saved, unread and undelivered data; persists low-priority direct and group Disk deletions.")
    }

    @MainActor
    private static func databaseTests(crypto: CloudCrypto, confirmed: AttachmentArchiveRecord, bytes: Data) throws {
        let schema = Schema([Contact.self, SavedMessage.self, ChatRecord.self, DiskReceipt.self, LocalGroupRecord.self, LocalGroupMessageRecord.self, LocalGroupReadReceipt.self])
        let container = try ModelContainer(for: schema, configurations: [ModelConfiguration(schema: schema, isStoredInMemoryOnly: true)])
        let context = ModelContext(container); context.autosaveEnabled = false
        let store = ChatStore(context: context, key: SymmetricKey(data: Data(repeating: 4, count: 32)))
        let file = OutgoingFile(name: "synthetic.txt", mime: "text/plain", bytes: bytes)
        let saved = ChatEvent(peer: ChatStore.savedPeer, own: crypto.id, text: "metadata", attachment: file.reference)
        try store.queue(saved, file: bytes)
        let peer = String(repeating: "b", count: 64)
        let outgoing = ChatEvent(peer: peer, own: crypto.id, text: "pending", attachment: file.reference)
        try store.queue(outgoing, file: bytes)
        let hash = confirmed.sha256
        assertThat(try store.attachmentVaultPlan().protected.contains(hash))
        assertThat(try store.evictVaultAttachments(hash: hash, record: confirmed) == 0)
        assertThat(try store.attachment(eventID: saved.id) == bytes)
        _ = try store.acknowledgeDiskReceipts(peer: peer, ids: [outgoing.id])
        let line = try store.page(peer: ChatStore.savedPeer).first!
        try store.setPinned(line, true)
        assertThat(try store.evictVaultAttachments(hash: hash, record: confirmed) == 0)
        try store.setPinned(line, false)
        assertThat(try store.evictVaultAttachments(hash: hash, record: confirmed) > 0)
        assertThat(try store.page(peer: ChatStore.savedPeer).first?.text == "metadata")
        assertThat(try store.page(peer: peer).first?.delivered == true)
        assertThat(try store.attachment(eventID: saved.id) == nil)
        try store.hide(line)
        let outgoingLine = try store.page(peer: peer).first!
        try store.hide(outgoingLine)
        assertThat(try !store.attachmentVaultPlan().referenced.contains(hash))

        let live = ChatEvent(peer: ChatStore.savedPeer, own: crypto.id, text: "delete grace", attachment: file.reference)
        try store.queue(live, file: bytes)
        let liveLine = try store.page(peer: ChatStore.savedPeer).first!
        try store.hide(liveLine)
        let now = Date()
        assertThat(try store.reclaimUnusedVaultOriginals(now: now) == 0)
        assertThat(try store.attachment(eventID: live.id) == bytes)
        assertThat(try store.reclaimUnusedVaultOriginals(now: now.addingTimeInterval(6 * 86400)) == 0)
        assertThat(try store.reclaimUnusedVaultOriginals(now: now.addingTimeInterval(8 * 86400), minimumAge: nil) == 0)
        assertThat(try store.reclaimUnusedVaultOriginals(now: now.addingTimeInterval(8 * 86400), minimumAge: 30 * UnusedAttachmentCleanupPolicy.day) == 0)
        assertThat(try store.attachment(eventID: live.id) == bytes)
        assertThat(try store.reclaimUnusedVaultOriginals(now: now.addingTimeInterval(8 * 86400)) > 0)
        assertThat(try store.attachment(eventID: live.id) == nil)

        let other = String(repeating: "c", count: 64)
        let group = try store.createGroup(title: "Archive test", invitees: [peer: "Bob", other: "Carol"], own: crypto.id, name: "Owner")
        for member in [peer, other] {
            let wire = GroupWire(op: "join", group: group, version: 1)
            let join = ChatEvent(peer: crypto.id, own: member, text: String(decoding: try JSONEncoder().encode(wire), as: UTF8.self), messageId: ChatEvent.identifier(), kind: "GROUP", revision: 0)
            _ = try store.importPacket(CloudPayload(packet: CloudPacket(name: "Guest", event: join)), peer: member, own: crypto.id, marker: nil)
        }
        assertThat(try store.group(group)?.members == Set([crypto.id, peer, other]))
        try store.groupAction(.init(op: "say", group: group, value: "group attachment"), own: crypto.id, name: "Owner", file: file)
        let candidates = try store.attachmentVaultPlan()
        assertThat(candidates.protected.contains(hash))
        let groupPackets = try context.fetch(FetchDescriptor<ChatRecord>()).filter { $0.wireGroup == group && $0.outgoing && $0.encryptedAttachment != nil }
        assertThat(groupPackets.count == 2)
        _ = try store.acknowledgeDiskReceipts(peer: groupPackets[0].peer, ids: [groupPackets[0].eventID])
        assertThat(try store.evictVaultAttachments(hash: hash, record: confirmed) == 0)
        _ = try store.acknowledgeDiskReceipts(peer: groupPackets[1].peer, ids: [groupPackets[1].eventID])
        assertThat(try store.evictVaultAttachments(hash: hash, record: confirmed) > 0)
        assertThat(try store.groupMessages(group).contains { $0.line.attachment?.sha256 == hash })
        // The sender's transport copy is eligible only after confirmed removal or replacement,
        // even after the local encrypted original has been reclaimed.
        let deletedFile = OutgoingFile(name: "deleted.txt", mime: "text/plain", bytes: Data("delete everywhere".utf8))
        let deleted = ChatEvent(peer: peer, own: crypto.id, text: "", attachment: deletedFile.reference)
        try store.queue(deleted, file: deletedFile.bytes)
        let deletedRow = try context.fetch(FetchDescriptor<ChatRecord>()).first { $0.eventID == deleted.id }!
        try store.uploaded(deletedRow, at: now)
        _ = try store.acknowledgeDiskReceipts(peer: peer, ids: [deleted.id])
        let deletedLine = try store.page(peer: peer).first { $0.id == deleted.id }!
        try store.deleteMessages([deletedLine], own: crypto.id)
        let deletion = try context.fetch(FetchDescriptor<ChatRecord>()).first { $0.messageID == deleted.messageId && $0.eventID != deleted.id }!
        let afterGrace = now.addingTimeInterval(8 * 86400)
        _ = try store.reclaimUnusedVaultOriginals(now: now)
        assertThat(try !store.obsoleteDiskCleanupCandidates(own: crypto.id, now: afterGrace).contains { $0.eventID == deleted.id })
        _ = try store.acknowledgeDiskReceipts(peer: peer, ids: [deletion.eventID])
        assertThat(try !store.obsoleteDiskCleanupCandidates(own: crypto.id, now: now).contains { $0.eventID == deleted.id })
        _ = try store.reclaimUnusedVaultOriginals(now: afterGrace)
        assertThat(try store.attachment(eventID: deleted.id) == nil)
        assertThat(try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: afterGrace).contains { $0.eventID == deleted.id })
        try store.markDiskCopyPruned(deletedRow)
        assertThat(try !store.obsoleteDiskCleanupCandidates(own: crypto.id, now: afterGrace).contains { $0.eventID == deleted.id })

        let hiddenFile = OutgoingFile(name: "hidden.txt", mime: "text/plain", bytes: Data("hidden only".utf8))
        let hidden = ChatEvent(peer: peer, own: crypto.id, text: "", attachment: hiddenFile.reference)
        try store.queue(hidden, file: hiddenFile.bytes)
        let hiddenRow = try context.fetch(FetchDescriptor<ChatRecord>()).first { $0.eventID == hidden.id }!
        try store.uploaded(hiddenRow, at: now)
        _ = try store.acknowledgeDiskReceipts(peer: peer, ids: [hidden.id])
        try store.hide(try store.page(peer: peer).first { $0.id == hidden.id }!)
        _ = try store.reclaimUnusedVaultOriginals(now: now)
        _ = try store.reclaimUnusedVaultOriginals(now: afterGrace)
        assertThat(try store.attachment(eventID: hidden.id) == nil)
        assertThat(try !store.obsoleteDiskCleanupCandidates(own: crypto.id, now: afterGrace).contains { $0.eventID == hidden.id })

        let groupLine = try store.groupMessages(group).first { $0.line.attachment?.sha256 == hash }!
        for packet in groupPackets { try store.uploaded(packet, at: now) }
        try store.deleteOwnGroupMessages(group, messages: [groupLine.id], own: crypto.id, name: "Owner")
        let removalPackets = try context.fetch(FetchDescriptor<ChatRecord>()).filter { row in
            guard row.wireGroup == group, row.outgoing,
                  let operation = try? GroupWire.parse(store.decode(row).text) else { return false }
            return operation.op == "removeLine" && operation.author == groupLine.id
        }
        assertThat(removalPackets.count == 2)
        _ = try store.reclaimUnusedVaultOriginals(now: now)
        _ = try store.acknowledgeDiskReceipts(peer: removalPackets[0].peer, ids: [removalPackets[0].eventID])
        assertThat(try !store.obsoleteDiskCleanupCandidates(own: crypto.id, now: afterGrace).contains { $0.wireGroup == group })
        _ = try store.acknowledgeDiskReceipts(peer: removalPackets[1].peer, ids: [removalPackets[1].eventID])
        let obsoleteGroup = try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: afterGrace).filter { $0.wireGroup == group }
        assertThat(Set(obsoleteGroup.map(\.eventID)) == Set(groupPackets.map(\.eventID)))

        assertThat(AttachmentVaultPolicy.shouldArchive(manual: false, aged: false, remaining: 0, limit: 0, free: 1))
        assertThat(!AttachmentVaultPolicy.shouldArchive(manual: false, aged: false, remaining: 0, limit: 0, free: Int64.max))
        assertThat(AttachmentVaultPolicy.shouldArchive(manual: false, aged: false, remaining: 1024, limit: 512, free: Int64.max))
    }
}
