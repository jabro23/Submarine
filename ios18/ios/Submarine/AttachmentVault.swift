import CryptoKit
import Foundation
import SwiftUI

struct AttachmentArchiveRecord: Codable, Equatable, Sendable {
    let root: String
    let name: String
    let sha256: String
    let size: Int
    var envelopeHash = ""
    var envelopeSize = 0
    var unreferencedSince: Int64 = 0

    var verified: Bool { Self.validHash(envelopeHash) && (1...CloudCrypto.maxEnvelope).contains(envelopeSize) }
    var blob: String { "\(root)/blobs/\(name).bin" }
    var references: String { "\(root)/refs/\(name)" }
    var binding: String { "attachment-v1:\(name)" }

    static func validHash(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func root(for path: String) throws -> String {
        let prefix = "app:/submarine-"
        guard path.hasPrefix(prefix), ChatEvent.validID(String(path.dropFirst(prefix.count))) else { throw ImportError.invalid }
        return path + "-attachments-v1"
    }

    static func validPath(_ path: String) -> Bool {
        let prefix = "app:/submarine-"
        let suffix = "-attachments-v1"
        guard path.hasPrefix(prefix), path.count >= prefix.count + 36 + suffix.count else { return false }
        let remainder = path.dropFirst(prefix.count)
        guard ChatEvent.validID(String(remainder.prefix(36))), remainder.dropFirst(36).hasPrefix(suffix) else { return false }
        let tail = String(remainder.dropFirst(36 + suffix.count))
        if tail.isEmpty { return true }
        let parts = tail.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard parts.first == "", (2...4).contains(parts.count), ["blobs", "refs", "locks"].contains(parts[1]) else { return false }
        if parts.count == 2 { return true }
        if parts[1] == "blobs" { return parts.count == 3 && parts[2].hasSuffix(".bin") && validHash(String(parts[2].dropLast(4))) }
        return validHash(parts[2]) && (parts.count == 3 || ChatEvent.validID(parts[3]))
    }

    func validate() throws {
        guard Self.validPath(root), root.hasSuffix("-attachments-v1"), Self.validHash(name), Self.validHash(sha256),
              (1...ChatEvent.maxAttachment).contains(size), unreferencedSince >= 0 else { throw ImportError.invalid }
    }

    static func objectName(secret: Data, sha256: String) throws -> String {
        guard validHash(sha256) else { throw ImportError.invalid }
        return HMAC<SHA256>.authenticationCode(for: Data("submarine-attachment-archive-v1\n\(sha256)".utf8),
                                               using: SymmetricKey(data: secret)).map { String(format: "%02x", $0) }.joined()
    }

    func intact(_ bytes: Data) -> Bool { bytes.count == size && Invitation.digest(bytes) == sha256 }
}

struct AttachmentArchiveMetadata: Equatable, Sendable {
    let size: Int
    let sha256: String?
}

protocol AttachmentArchiveStorage: Sendable {
    func archiveDirectory(_ path: String) async throws
    func archiveCreateExclusiveDirectory(_ path: String) async throws -> Bool
    func archiveDirectoryExists(_ path: String) async throws -> Bool
    func archiveHasChildren(_ path: String) async throws -> Bool
    func archiveContainsOnly(_ path: String, child: String) async throws -> Bool
    func archiveMetadata(_ path: String) async throws -> AttachmentArchiveMetadata?
    func archiveUpload(_ path: String, bytes: Data) async throws
    func archiveDownload(_ path: String) async throws -> Data
    func archiveRemove(_ path: String) async throws
}

enum AttachmentVaultError: LocalizedError {
    case busy, unavailable, changed, corrupt, inaccessible, missingReference
    var errorDescription: String? {
        switch self {
        case .busy: "Архив занят другой установкой. Повторите позднее."
        case .unavailable: "Для восстановления оригинала подключите Яндекс Диск и повторите."
        case .changed: "Профиль или папка Яндекс Диска изменились. Очистка приостановлена."
        case .corrupt: "Размер, подпись или контрольная сумма архивного вложения не совпали."
        case .inaccessible: "Архив не подтверждён Яндекс Диском. Локальный оригинал сохранён."
        case .missingReference: "Нет подтверждённой ссылки на архив вложения."
        }
    }
}

struct AttachmentArchiveStore: Sendable {
    let storage: any AttachmentArchiveStorage
    let encrypt: @Sendable (String, Data) throws -> Data
    let decrypt: @Sendable (String, Data) throws -> Data

    private func locked<T>(_ record: AttachmentArchiveRecord, owner: String,
                           action: () async throws -> T) async throws -> T {
        try record.validate()
        guard ChatEvent.validID(owner) else { throw ImportError.invalid }
        for path in [record.root, record.root + "/blobs", record.root + "/refs", record.root + "/locks"] {
            try Task.checkCancellation()
            try await storage.archiveDirectory(path)
        }
        let lock = "\(record.root)/locks/\(record.name)"
        let marker = "\(lock)/\(owner)"
        let created = try await storage.archiveCreateExclusiveDirectory(lock)
        if !created {
            guard try await storage.archiveDirectoryExists(marker) else { throw AttachmentVaultError.busy }
        } else {
            // If marker creation has an unknown outcome, deliberately leave the lock in place.
            try await storage.archiveDirectory(marker)
        }
        func release() async {
            // Only our marker can be removed; unknown children are never removed recursively.
            let release = Task.detached {
                guard (try? await storage.archiveContainsOnly(lock, child: owner)) == true,
                      (try? await storage.archiveHasChildren(marker)) == false else { return }
                try? await storage.archiveRemove(lock)
            }
            await release.value
        }
        do {
            try Task.checkCancellation()
            let result = try await action()
            await release()
            return result
        } catch {
            await release()
            throw error
        }
    }

    func backup(_ record: AttachmentArchiveRecord, owner: String, plaintext: Data) async throws -> AttachmentArchiveRecord {
        guard record.intact(plaintext) else { throw AttachmentVaultError.corrupt }
        return try await locked(record, owner: owner) {
            try await storage.archiveDirectory(record.references)
            try await storage.archiveDirectory("\(record.references)/\(owner)")
            let metadata = try await storage.archiveMetadata(record.blob)
            var confirmed = record
            confirmed.unreferencedSince = 0
            if record.verified, metadata?.sha256 == record.envelopeHash, metadata?.size == record.envelopeSize { return confirmed }
            if let metadata {
                let envelope = try await storage.archiveDownload(record.blob)
                let hash = Invitation.digest(envelope)
                guard envelope.count == metadata.size, metadata.sha256 == nil || metadata.sha256 == hash,
                      record.intact(try decrypt(record.binding, envelope)) else { throw AttachmentVaultError.corrupt }
                confirmed.envelopeHash = hash
                confirmed.envelopeSize = envelope.count
                return confirmed
            }
            try Task.checkCancellation()
            let envelope = try encrypt(record.binding, plaintext)
            let hash = Invitation.digest(envelope)
            try await storage.archiveUpload(record.blob, bytes: envelope)
            try Task.checkCancellation()
            guard let metadata = try await storage.archiveMetadata(record.blob), metadata.size == envelope.count else {
                throw AttachmentVaultError.inaccessible
            }
            if let sha256 = metadata.sha256 {
                guard sha256 == hash else { throw AttachmentVaultError.corrupt }
            } else {
                let downloaded = try await storage.archiveDownload(record.blob)
                guard downloaded.count == metadata.size, Invitation.digest(downloaded) == hash else {
                    throw AttachmentVaultError.corrupt
                }
            }
            confirmed.envelopeHash = hash
            confirmed.envelopeSize = envelope.count
            return confirmed
        }
    }

    func restore(_ record: AttachmentArchiveRecord) async throws -> Data {
        try record.validate()
        guard record.verified else { throw AttachmentVaultError.missingReference }
        let envelope = try await storage.archiveDownload(record.blob)
        let bytes = try decrypt(record.binding, envelope)
        guard record.intact(bytes) else { throw AttachmentVaultError.corrupt }
        return bytes
    }

    func forget(_ record: AttachmentArchiveRecord, owner: String,
                stillUnreferenced: @escaping @Sendable () async -> Bool) async throws -> Bool {
        try await locked(record, owner: owner) {
            guard await stillUnreferenced() else { return false }
            // When the reference root is unknown, keep the remote object rather than guessing ownership.
            guard try await storage.archiveDirectoryExists(record.references) else { throw AttachmentVaultError.missingReference }
            try await storage.archiveRemove("\(record.references)/\(owner)")
            guard await stillUnreferenced() else {
                try await storage.archiveDirectory("\(record.references)/\(owner)")
                return false
            }
            if try await storage.archiveHasChildren(record.references) == false {
                guard await stillUnreferenced() else {
                    try await storage.archiveDirectory("\(record.references)/\(owner)")
                    return false
                }
                try await storage.archiveRemove(record.blob)
                try await storage.archiveRemove(record.references)
            }
            return true
        }
    }
}

struct AttachmentVaultFiles: Sendable {
    let profile: String
    let root: URL
    private let key: SymmetricKey

    init(profile: String, directory: URL? = nil, key: SymmetricKey? = nil) throws {
        guard AttachmentArchiveRecord.validHash(profile) else { throw ImportError.invalid }
        self.profile = profile
        self.root = (directory ?? URL.applicationSupportDirectory.appending(path: "AttachmentVault", directoryHint: .isDirectory))
            .appending(path: profile, directoryHint: .isDirectory)
        if let key { self.key = key }
        else {
            let bytes = try ProfileKey.loadOrCreate("attachment-vault-v1") {
                SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            }
            self.key = SymmetricKey(data: bytes)
        }
    }

    static var owner: String {
        get throws {
            let data = try ProfileKey.loadOrCreate("attachment-vault-install-v1") { Data(ChatEvent.identifier().utf8) }
            guard let owner = String(data: data, encoding: .utf8), ChatEvent.validID(owner) else { throw ImportError.invalid }
            return owner
        }
    }

    private func path(_ name: String) -> URL { root.appending(path: name) }
    private func associatedData(_ name: String) -> Data { Data("attachment-vault-v1:\(profile):\(name)".utf8) }
    private func read(_ name: String) throws -> Data? {
        let url = path(name)
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        let box = try Data(contentsOf: url)
        do { return try AES.GCM.open(.init(combined: box), using: key, authenticating: associatedData(name)) }
        catch { throw AttachmentVaultError.corrupt }
    }

    private func write(_ data: Data, name: String) throws {
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let url = path(name)
        guard let box = try AES.GCM.seal(data, using: key, authenticating: associatedData(name)).combined else { throw ImportError.invalid }
        try box.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    func record(_ hash: String) throws -> AttachmentArchiveRecord? {
        guard AttachmentArchiveRecord.validHash(hash), let data = try read("record-\(hash)") else { return nil }
        let record = try JSONDecoder().decode(AttachmentArchiveRecord.self, from: data)
        try record.validate()
        guard record.sha256 == hash else { throw ImportError.invalid }
        return record
    }

    func records() throws -> [AttachmentArchiveRecord] {
        guard FileManager.default.fileExists(atPath: root.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil).compactMap {
            let name = $0.lastPathComponent
            guard name.hasPrefix("record-") else { return nil }
            return try record(String(name.dropFirst(7)))
        }
    }

    func save(_ record: AttachmentArchiveRecord) throws {
        try record.validate()
        try write(JSONEncoder().encode(record), name: "record-\(record.sha256)")
    }

    func recovered(_ reference: ChatEvent.AttachmentReference) throws -> Data? {
        guard AttachmentArchiveRecord.validHash(reference.sha256), let bytes = try read("blob-\(reference.sha256)") else { return nil }
        guard bytes.count == reference.size, Invitation.digest(bytes) == reference.sha256 else { throw AttachmentVaultError.corrupt }
        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: path("blob-\(reference.sha256)").path)
        return bytes
    }

    func saveRecovered(_ bytes: Data, for record: AttachmentArchiveRecord) throws {
        guard record.verified, record.intact(bytes) else { throw AttachmentVaultError.corrupt }
        try write(bytes, name: "blob-\(record.sha256)")
    }

    func recoveredSize(_ hash: String) -> Int {
        guard AttachmentArchiveRecord.validHash(hash) else { return 0 }
        return (try? path("blob-\(hash)").resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
    }

    func recoveredDate(_ hash: String) -> Date {
        (try? path("blob-\(hash)").resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
    }

    func discardRecovered(_ hash: String) throws {
        guard AttachmentArchiveRecord.validHash(hash) else { throw ImportError.invalid }
        let url = path("blob-\(hash)")
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }

    func forget(_ hash: String) throws {
        try discardRecovered(hash)
        let url = path("record-\(hash)")
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }

    func manualPending() throws -> Bool { try read("manual-cleanup") == Data([1]) }
    func setManualPending(_ flag: Bool) throws { try write(Data([flag ? 1 : 0]), name: "manual-cleanup") }
    func unusedPending() throws -> Bool { try read("unused-cleanup") == Data([1]) }
    func setUnusedPending(_ flag: Bool) throws { try write(Data([flag ? 1 : 0]), name: "unused-cleanup") }
}

struct AttachmentVaultCandidate: Sendable {
    let eventID: String
    let reference: ChatEvent.AttachmentReference
    let local: Bool
    let lastAccess: Date
}

struct AttachmentVaultPlan: Sendable {
    let candidates: [AttachmentVaultCandidate]
    let referenced: Set<String>
    let protected: Set<String>

    var eligible: [AttachmentVaultCandidate] {
        candidates.filter { referenced.contains($0.reference.sha256) && !protected.contains($0.reference.sha256) }
    }
}

enum AttachmentVaultPolicy {
    static let grace: Int64 = 7 * 24 * 60 * 60 * 1000
    static let lowSpaceThreshold: Int64 = 256 * 1024 * 1024
    static func shouldArchive(manual: Bool, aged: Bool, remaining: Int64, limit: Int64, free: Int64, minimumFree: Int64 = lowSpaceThreshold) -> Bool {
        manual || aged || (limit > 0 && remaining > limit) || (minimumFree > 0 && free < minimumFree)
    }
}

enum PhoneStorageCleanupThreshold {
    static let key = "attachmentPhoneMinimumFreeMiB"
    static let defaultMiB = 256

    static func current(defaults: UserDefaults = .standard) -> Int {
        if let configured = defaults.object(forKey: key) as? Int { return max(0, configured) }
        let previous = defaults.object(forKey: UnusedAttachmentCleanupPolicy.phoneFreeKey) as? Int
        let emergencyEnabled = defaults.object(forKey: EmergencyAttachmentCleanupPolicy.enabledKey) as? Bool ?? true
        let minimum: Int
        if let previous, previous > 0 {
            minimum = previous
        } else if emergencyEnabled {
            minimum = defaults.object(forKey: EmergencyAttachmentCleanupPolicy.reserveKey) as? Int ?? defaultMiB
        } else if defaults.bool(forKey: "attachmentOriginalAutoCleanup") {
            minimum = defaults.object(forKey: "attachmentArchiveMinimumFreeMiB") as? Int ?? defaultMiB
        } else {
            minimum = previous ?? 0
        }
        let migrated = max(0, minimum)
        defaults.set(migrated, forKey: key)
        return migrated
    }
}

struct UnusedAttachmentCleanupPolicy: Equatable {
    static let enabledKey = "attachmentUnusedAutoCleanup"
    static let ageKey = "attachmentUnusedAgeDays"
    static let phoneLimitKey = "attachmentUnusedPhoneLimitMiB"
    static let diskLimitKey = "attachmentUnusedDiskLimitMiB"
    static let phoneFreeKey = "attachmentUnusedPhoneFreeMiB"
    static let diskFreeKey = "attachmentUnusedDiskFreeMiB"
    static let defaultAgeDays = 90
    static let defaultDiskFreeMiB = 256
    static let day: Int64 = 86_400_000

    var enabled = true
    var ageDays = defaultAgeDays
    var phoneLimitMiB = 0
    var diskLimitMiB = 0
    var phoneFreeMiB = PhoneStorageCleanupThreshold.defaultMiB
    var diskFreeMiB = defaultDiskFreeMiB

    static var current: Self { settings(defaults: .standard) }

    static func settings(defaults: UserDefaults) -> Self {
        return .init(enabled: defaults.object(forKey: enabledKey) as? Bool ?? true,
                     ageDays: defaults.object(forKey: ageKey) as? Int ?? defaultAgeDays,
                     phoneLimitMiB: defaults.integer(forKey: phoneLimitKey),
                     diskLimitMiB: defaults.integer(forKey: diskLimitKey),
                     phoneFreeMiB: PhoneStorageCleanupThreshold.current(defaults: defaults),
                     diskFreeMiB: defaults.object(forKey: diskFreeKey) as? Int ?? defaultDiskFreeMiB)
    }

    static func bytes(_ mebibytes: Int) -> Int64 { Int64(max(0, mebibytes)) * 1_048_576 }

    func underPressure(used: Int64?, free: Int64?, limitMiB: Int, minimumFreeMiB: Int) -> Bool {
        let limitReached = limitMiB > 0 && used.map { $0 >= Self.bytes(limitMiB) } == true
        let spaceLow = minimumFreeMiB > 0 && free.map { $0 <= Self.bytes(minimumFreeMiB) } == true
        return limitReached || spaceLow
    }

    func minimumAge(manual: Bool, pressure: Bool) -> Int64? {
        if manual { return AttachmentVaultPolicy.grace }
        guard enabled else { return nil }
        if pressure { return AttachmentVaultPolicy.grace }
        guard ageDays > 0 else { return nil }
        return max(AttachmentVaultPolicy.grace, Int64(ageDays) * Self.day)
    }
}

struct EmergencyAttachmentCleanupPolicy: Equatable {
    static let enabledKey = "emergencyAttachmentCleanupEnabled"
    static let reserveKey = "emergencyAttachmentReserveMiB"
    static let defaultReserveMiB = PhoneStorageCleanupThreshold.defaultMiB

    var enabled = true
    var reserveMiB = defaultReserveMiB

    static var current: Self {
        let defaults = UserDefaults.standard
        return .init(enabled: defaults.object(forKey: enabledKey) as? Bool ?? true,
                     reserveMiB: PhoneStorageCleanupThreshold.current(defaults: defaults))
    }

    func requiredReclaim(free: Int64, incoming: Int64) -> Int64 {
        guard enabled else { return 0 }
        let reserve = max(1_048_576, UnusedAttachmentCleanupPolicy.bytes(reserveMiB))
        return max(0, reserve + max(0, incoming) - max(0, free))
    }

    // Deleting content still referenced by a conversation is reserved for an actual storage shortage.
    func criticalReclaim(free: Int64, incoming: Int64) -> Int64 {
        guard enabled else { return 0 }
        return max(0, 1_048_576 + max(0, incoming) - max(0, free))
    }

    static func volumeFree() -> Int64? {
        try? URL.applicationSupportDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage
    }

    static func isOutOfSpace(_ error: Error) -> Bool {
        let value = error as NSError
        if value.domain == NSCocoaErrorDomain && value.code == NSFileWriteOutOfSpaceError { return true }
        if value.domain == NSPOSIXErrorDomain && value.code == 28 { return true }
        if value.domain == "NSSQLiteErrorDomain" && value.code == 13 { return true }
        if let underlying = value.userInfo[NSUnderlyingErrorKey] as? NSError, underlying !== value {
            return isOutOfSpace(underlying)
        }
        return false
    }
}

#if os(iOS)
@MainActor
final class AttachmentVaultCoordinator: ObservableObject {
    static let shared = AttachmentVaultCoordinator()
    static let automaticKey = "attachmentOriginalAutoCleanup"
    static let limitKey = "attachmentOriginalLimitMiB"
    static let archiveAgeKey = "attachmentArchiveRetentionHours"
    static let defaultOriginalLimitMiB = 0
    static let defaultArchiveRetentionHours = 168
    static let grace = AttachmentVaultPolicy.grace

    @Published private(set) var localBytes: Int64 = 0
    @Published private(set) var archivedBytes: Int64 = 0
    @Published private(set) var savedBytes: Int64 = 0
    @Published private(set) var processed = 0
    @Published private(set) var total = 0
    @Published private(set) var manualPending = false
    @Published private(set) var unusedPending = false
    @Published private(set) var removedDiskCopies = 0
    @Published private(set) var releasedArchiveReferences = 0
    @Published private(set) var running = false
    @Published private(set) var status = ""
    @Published private(set) var unusedStatus = ""
    @Published private(set) var unusedAutoStatus = ""
    @Published private(set) var emergencyQueued = 0
    @Published private(set) var emergencyStatus = ""

    private weak var store: ChatStore?
    private var crypto: CloudCrypto?
    private var files: AttachmentVaultFiles?
    private var work: Task<Void, Never>?
    private var restoring: [String: Task<Data, Error>] = [:]
    private var nextRun = Date.distantPast
    private var canMaintain: () -> Bool = { true }
    private var profile: String? { crypto?.id }
    private var lastDiskMeasurement = Date.distantPast
    private var diskMeasurementPath: String?
    private var measuredDiskUsed: Int64?
    private var measuredDiskFree: Int64?
    private var diskMeasurementIssue = ""
    var needsMaintenance: Bool {
        let policy = UnusedAttachmentCleanupPolicy.current
        let autoCleanup = policy.enabled && (policy.ageDays > 0 || policy.phoneLimitMiB > 0 || policy.diskLimitMiB > 0 || policy.phoneFreeMiB > 0 || policy.diskFreeMiB > 0)
        return unusedPending || manualPending || Self.automatic || autoCleanup || EmergencyAttachmentCleanupPolicy.current.enabled || emergencyQueued > 0
    }

    static var automatic: Bool { UserDefaults.standard.bool(forKey: automaticKey) }
    static var originalLimitMiB: Int { UserDefaults.standard.object(forKey: limitKey) as? Int ?? defaultOriginalLimitMiB }
    static var archiveRetentionHours: Int { UserDefaults.standard.object(forKey: archiveAgeKey) as? Int ?? defaultArchiveRetentionHours }
    static var archiveMinimumFreeMiB: Int { PhoneStorageCleanupThreshold.current() }

    func configure(store: ChatStore, crypto: CloudCrypto, canMaintain: @escaping () -> Bool) {
        self.canMaintain = canMaintain
        guard self.store !== store || self.crypto?.id != crypto.id else { return }
        work?.cancel()
        for task in restoring.values { task.cancel() }
        restoring.removeAll()
        self.store = store
        self.crypto = crypto
        do {
            files = try AttachmentVaultFiles(profile: crypto.id)
            manualPending = try files?.manualPending() ?? false
            unusedPending = try files?.unusedPending() ?? false
            emergencyQueued = try store.emergencyDiskQueueCount()
            archivedBytes = try files?.records().filter(\.verified).reduce(Int64(0)) { $0 + Int64($1.envelopeSize) } ?? 0
            if unusedPending { unusedStatus = "Ожидает продолжения очистки ненужных вложений" }
            else if manualPending { status = "Ожидает возобновления переноса оригиналов" }
        } catch { status = error.localizedDescription }
        nextRun = .distantPast
        lastDiskMeasurement = .distantPast
        diskMeasurementPath = nil
        measuredDiskUsed = nil
        measuredDiskFree = nil
        diskMeasurementIssue = ""
    }

    func noteEmergencyReclaim(bytes: Int64) {
        guard bytes > 0 else { return }
        emergencyStatus = "Освобождено для новых сообщений: \(ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file))."
        if let store { emergencyQueued = (try? store.emergencyDiskQueueCount()) ?? emergencyQueued }
        nextRun = .distantPast
    }

    func localRecovered(_ reference: ChatEvent.AttachmentReference) throws -> Data? {
        try files?.recovered(reference)
    }

    private func archive(account: DiskAccount, crypto: CloudCrypto) -> AttachmentArchiveStore {
        AttachmentArchiveStore(storage: DiskAPI(token: account.token),
                               encrypt: { try crypto.encryptHistory($0, plaintext: $1) },
                               decrypt: { try crypto.decryptHistory($0, envelope: $1) })
    }

    func restore(_ reference: ChatEvent.AttachmentReference) async throws -> Data {
        guard let files, let crypto else { throw AttachmentVaultError.unavailable }
        do { if let bytes = try files.recovered(reference) { return bytes } }
        catch AttachmentVaultError.corrupt {
            // A corrupted recovered cache is replaceable only when a verified archive exists.
            if try files.record(reference.sha256)?.verified == true { try files.discardRecovered(reference.sha256) }
            else { throw AttachmentVaultError.corrupt }
        }
        let hash = reference.sha256
        if let task = restoring[hash] { return try await task.value }
        while restoring.count >= 2 {
            try await Task.sleep(for: .milliseconds(150))
            if let task = restoring[hash] { return try await task.value }
        }
        try Task.checkCancellation()
        guard let record = try files.record(hash), record.verified, record.size == reference.size else {
            throw AttachmentVaultError.missingReference
        }
        guard let account = try DiskAccount.load(), try AttachmentArchiveRecord.root(for: account.path) == record.root else {
            throw AttachmentVaultError.unavailable
        }
        let archive = archive(account: account, crypto: crypto)
        let task = Task.detached(priority: .userInitiated) {
            let bytes = try await archive.restore(record)
            try Task.checkCancellation()
            // Low local space must not prevent use of bytes already verified in memory.
            try? files.saveRecovered(bytes, for: record)
            return bytes
        }
        restoring[hash] = task
        defer { restoring[hash] = nil }
        let bytes = try await task.value
        guard profile == crypto.id else { throw AttachmentVaultError.changed }
        return bytes
    }

    func refreshUsage() {
        do {
            guard let store, let files else { return }
            let plan = try store.attachmentVaultPlan()
            let records = try files.records()
            localBytes = localUsage(plan: plan, records: records, files: files)
            archivedBytes = records.filter(\.verified).reduce(0) { $0 + Int64($1.envelopeSize) }
            emergencyQueued = try store.emergencyDiskQueueCount()
        } catch { status = error.localizedDescription }
    }

    func requestCleanup(keepGIFs: Bool) {
        do {
            try MediaPreviewCache.clear(keepGIFs: keepGIFs)
            guard let files else { throw AttachmentVaultError.unavailable }
            try files.setManualPending(true)
            manualPending = true
            savedBytes = 0
            processed = 0
            status = "Временный кэш очищен. Подготавливаем архив оригиналов."
            nextRun = .distantPast
            schedule()
            PushNotifications.shared.scheduleRefresh(replace: true)
        } catch { status = error.localizedDescription }
    }

    func requestUnusedCleanup(keepGIFs: Bool) {
        do {
            let before = MediaPreviewCache.temporaryBytes()
            try MediaPreviewCache.clear(keepGIFs: keepGIFs)
            guard let files else { throw AttachmentVaultError.unavailable }
            try files.setUnusedPending(true)
            unusedPending = true
            savedBytes = max(0, before - MediaPreviewCache.temporaryBytes())
            removedDiskCopies = 0
            releasedArchiveReferences = 0
            unusedStatus = "Кэш очищен. Проверяем ненужные вложения на устройстве и Диске."
            nextRun = .distantPast
            schedule()
            PushNotifications.shared.scheduleRefresh(replace: true)
        } catch { unusedStatus = error.localizedDescription }
    }

    func cancelCleanup() {
        do {
            let wasUnused = unusedPending
            try files?.setManualPending(false)
            try files?.setUnusedPending(false)
            manualPending = false
            unusedPending = false
            if wasUnused { unusedStatus = "Очистка отменена." }
            else { status = "Архивирование отменено." }
        } catch { status = error.localizedDescription }
    }

    func preferencesChanged() {
        nextRun = .distantPast
        lastDiskMeasurement = .distantPast
        unusedAutoStatus = ""
        schedule()
        PushNotifications.shared.scheduleRefresh(replace: true)
    }

    func schedule() {
        guard work == nil, !running, Date() >= nextRun, store != nil, files != nil else { return }
        work = Task(priority: .utility) { [weak self] in
            guard let self else { return }
            await self.runBatch()
            self.work = nil
        }
    }

    func runInBackground() async {
        guard work == nil, !running, needsMaintenance else { return }
        await runBatch()
    }

    private func localUsage(plan: AttachmentVaultPlan, records: [AttachmentArchiveRecord], files: AttachmentVaultFiles) -> Int64 {
        let local = plan.candidates.filter(\.local).reduce(Int64(0)) { $0 + Int64($1.reference.size + 28) }
        return local + records.reduce(0) { $0 + Int64(files.recoveredSize($1.sha256)) }
    }

    private func current(_ account: DiskAccount, profile: String) -> Bool {
        self.profile == profile && (try? DiskAccount.load()) == account && !UserDefaults.standard.bool(forKey: "profileSignedOut")
    }

    private func diskPressure(policy: UnusedAttachmentCleanupPolicy, account: DiskAccount, records: [AttachmentArchiveRecord]) async throws -> Bool {
        guard policy.enabled, policy.diskLimitMiB > 0 || policy.diskFreeMiB > 0 else { return false }
        if diskMeasurementPath != account.path || Date().timeIntervalSince(lastDiskMeasurement) >= 300 {
            let disk = DiskAPI(token: account.token)
            measuredDiskUsed = nil
            measuredDiskFree = nil
            diskMeasurementIssue = ""
            if policy.diskLimitMiB > 0 {
                do { measuredDiskUsed = try await disk.folderSize(account).bytes }
                catch is CancellationError { throw CancellationError() }
                catch { diskMeasurementIssue = "Не удалось измерить папку обмена. Проверка лимита Диска повторится." }
            }
            if policy.diskFreeMiB > 0 {
                do { measuredDiskFree = try await disk.space().free }
                catch is CancellationError { throw CancellationError() }
                catch { diskMeasurementIssue = "Не удалось получить свободное место на Диске. Проверьте разрешение на просмотр занятого места." }
            }
            diskMeasurementPath = account.path
            lastDiskMeasurement = .now
        }
        let archiveBytes = records.filter(\.verified).reduce(Int64(0)) { $0 + Int64($1.envelopeSize) }
        let used = measuredDiskUsed.map { $0 + archiveBytes }
        return policy.underPressure(used: used, free: measuredDiskFree, limitMiB: policy.diskLimitMiB, minimumFreeMiB: policy.diskFreeMiB)
    }

    private func runBatch() async {
        guard let files, let crypto, let store, !running else { return }
        let manual = manualPending
        let unused = unusedPending
        let cleanupPolicy = UnusedAttachmentCleanupPolicy.current
        let emergencyPolicy = EmergencyAttachmentCleanupPolicy.current
        running = true
        defer {
            running = false
            refreshUsage()
            nextRun = UnusedAttachmentCleanupPolicy.current != cleanupPolicy || EmergencyAttachmentCleanupPolicy.current != emergencyPolicy ? .distantPast
                : .now.addingTimeInterval(manualPending || unusedPending ? 5 : Self.automatic ? 60 : 300)
        }
        do {
            if !unused && cleanupPolicy.enabled { unusedAutoStatus = "" }
            guard canMaintain(), restoring.isEmpty, !UserDefaults.standard.bool(forKey: "profileSignedOut") else {
                if unused { unusedStatus = "Очистка ожидает завершения отправки, восстановления или звонка." }
                else if manual { status = "Архивирование ожидает завершения отправки, восстановления или звонка." }
                return
            }
            let records = try files.records()
            var plan = try store.attachmentVaultPlan()
            let phoneFree = try? URL.applicationSupportDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage
            let phonePressure = cleanupPolicy.underPressure(used: localUsage(plan: plan, records: records, files: files), free: phoneFree,
                limitMiB: cleanupPolicy.phoneLimitMiB, minimumFreeMiB: cleanupPolicy.phoneFreeMiB)
            let localAge = cleanupPolicy.minimumAge(manual: unused, pressure: phonePressure)
            let local = try store.reclaimUnusedVaultOriginals(now: .now, minimumAge: localAge)
            if unused { savedBytes += local }
            if cleanupPolicy.enabled && !unused {
                if local > 0 { unusedAutoStatus = "Освобождено на устройстве: \(ByteCountFormatter.string(fromByteCount: local, countStyle: .file))." }
                else if phonePressure { unusedAutoStatus = "На устройстве достигнут лимит. Оригиналов вложений, доступных для удаления, пока нет." }
            }
            let emergency = emergencyPolicy
            if emergency.enabled, let free = EmergencyAttachmentCleanupPolicy.volumeFree() {
                let required = emergency.requiredReclaim(free: free, incoming: 0)
                if required > 0 {
                    let freed = try store.prepareEmergencyStorage(requiredBytes: required, incomingBytes: 0,
                        unusedAlreadyChecked: localAge == AttachmentVaultPolicy.grace)
                    let critical = EmergencyAttachmentCleanupPolicy.volumeFree().map {
                        emergency.criticalReclaim(free: $0, incoming: 0) > 0
                    } ?? false
                    if freed > 0 {
                        emergencyStatus = "Освобождено на устройстве: \(ByteCountFormatter.string(fromByteCount: freed, countStyle: .file))."
                    } else if critical {
                        emergencyStatus = "Недостаточно места. Подходящих старых прочитанных вложений нет."
                    } else { emergencyStatus = "" }
                } else { emergencyStatus = "" }
            }
            guard let account = try DiskAccount.load(), !account.publicURL.isEmpty else {
                if unused { unusedStatus = "Устройство проверено. Очистка Яндекс Диска продолжится после подключения." }
                else if manual { status = "Для переноса оригиналов подключите Яндекс Диск." }
                return
            }
            let root = try AttachmentArchiveRecord.root(for: account.path)
            guard canMaintain(), restoring.isEmpty, current(account, profile: crypto.id) else {
                if unused { unusedStatus = "Очистка ожидает завершения отправки, восстановления или звонка." }
                else if manual { status = "Архивирование ожидает завершения отправки, восстановления или звонка." }
                return
            }
            let archive = archive(account: account, crypto: crypto)
            let owner = try AttachmentVaultFiles.owner
            plan = try store.attachmentVaultPlan()
            // Phone and Disk policies are independent; a full phone does not require deleting live cloud copies.
            let pressureOnDisk = unused ? false : try await diskPressure(policy: cleanupPolicy, account: account, records: records)
            let diskAge = cleanupPolicy.minimumAge(manual: unused, pressure: pressureOnDisk)
            let references = try await collectUnused(archive: archive, files: files, owner: owner, account: account, crypto: crypto, manual: unused, minimumAge: diskAge, policy: cleanupPolicy)
            let diskCopies = try await cleanObsoleteDiskCopies(store: store, account: account, crypto: crypto, manual: unused, minimumAge: diskAge, policy: cleanupPolicy)
            if !unused && cleanupPolicy.enabled {
                if diskCopies + references > 0 {
                    unusedAutoStatus += " Удалено копий с Диска: \(diskCopies), снято архивных ссылок: \(references)."
                } else if pressureOnDisk { unusedAutoStatus += " На Диске достигнут лимит. Подходящих для удаления копий пока нет." }
                if !diskMeasurementIssue.isEmpty { unusedAutoStatus += " " + diskMeasurementIssue }
                unusedAutoStatus = unusedAutoStatus.trimmingCharacters(in: .whitespaces)
                if diskCopies > 0 || references > 0 { lastDiskMeasurement = .distantPast }
            }
            if unused {
                releasedArchiveReferences += references
                removedDiskCopies += diskCopies
                guard unusedPending else { return }
                let hasMore = try !store.obsoleteDiskCleanupCandidates(own: crypto.id, now: .now, includeEmergency: true).isEmpty
                if references < 4 && diskCopies < 4 && !hasMore {
                    try files.setUnusedPending(false)
                    unusedPending = false
                    unusedStatus = "Проверка завершена. Освобождено на устройстве: \(ByteCountFormatter.string(fromByteCount: savedBytes, countStyle: .file)). Удалено копий с Диска: \(removedDiskCopies). Снято архивных ссылок: \(releasedArchiveReferences)."
                } else { unusedStatus = "Продолжаем удалять ненужные копии следующей порцией." }
                return
            }
            if !manual && !Self.automatic { return }
            var remaining = localUsage(plan: plan, records: records, files: files)
            let byHash = Dictionary(grouping: plan.eligible, by: { $0.reference.sha256 })
            let now = Date()
            let retention = Self.archiveRetentionHours
            let limit = Int64(Self.originalLimitMiB) * 1024 * 1024
            let free = (try? URL.applicationSupportDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage) ?? Int64.max
            let groups = byHash.values.filter { refs in
                refs.contains(where: \.local) || files.recoveredSize(refs[0].reference.sha256) > 0
            }.sorted {
                func access(_ refs: [AttachmentVaultCandidate]) -> Date {
                    min(refs.filter(\.local).map(\.lastAccess).min() ?? .distantFuture,
                        files.recoveredSize(refs[0].reference.sha256) > 0 ? files.recoveredDate(refs[0].reference.sha256) : .distantFuture)
                }
                return access($0) < access($1)
            }
            if manual { total = processed + groups.count }
            else { processed = 0; total = groups.count; savedBytes = 0 }
            var count = 0
            for refs in groups {
                try Task.checkCancellation()
                guard !manual || manualPending else { return }
                guard current(account, profile: crypto.id) else { throw AttachmentVaultError.changed }
                guard canMaintain(), restoring.isEmpty else { status = "Очистка ожидает завершения приоритетного обмена."; return }
                let ref = refs[0].reference
                let aged = retention > 0 && (refs.contains { $0.local && now.timeIntervalSince($0.lastAccess) >= Double(retention * 3600) }
                            || files.recoveredSize(ref.sha256) > 0 && now.timeIntervalSince(files.recoveredDate(ref.sha256)) >= Double(retention * 3600))
                guard AttachmentVaultPolicy.shouldArchive(manual: manual, aged: aged, remaining: remaining, limit: limit, free: free, minimumFree: UnusedAttachmentCleanupPolicy.bytes(Self.archiveMinimumFreeMiB)) else { continue }
                if count >= 4 { status = "Очистка продолжится следующей порцией."; return }
                if restoring[ref.sha256] != nil { continue }
                let bytes: Data
                if let restored = try files.recovered(ref) { bytes = restored }
                else if let local = refs.first(where: \.local), let data = try store.attachment(eventID: local.eventID, usePreviewCache: false) { bytes = data }
                else { continue }
                var pending: AttachmentArchiveRecord
                if let existing = try files.record(ref.sha256) {
                    guard existing.root == root, existing.size == ref.size else { throw AttachmentVaultError.changed }
                    pending = existing
                } else {
                    var secret = crypto.portablePrivateKeyset
                    defer { secret.resetBytes(in: 0..<secret.count) }
                    pending = .init(root: root, name: try AttachmentArchiveRecord.objectName(secret: secret, sha256: ref.sha256), sha256: ref.sha256, size: ref.size)
                    // Journal before allocating or contacting remote storage.
                    try files.save(pending)
                }
                status = "Проверяем зашифрованный оригинал на Яндекс Диске"
                let confirmed = try await archive.backup(pending, owner: owner, plaintext: bytes)
                guard current(account, profile: crypto.id) else { throw AttachmentVaultError.changed }
                try files.save(confirmed)
                try Task.checkCancellation()
                guard !manual || manualPending else { return }
                guard canMaintain(), restoring.isEmpty else { return }
                plan = try store.attachmentVaultPlan()
                guard !plan.protected.contains(ref.sha256), plan.referenced.contains(ref.sha256), restoring[ref.sha256] == nil else { continue }
                let local = try store.evictVaultAttachments(hash: ref.sha256, record: confirmed)
                let cached = files.recoveredSize(ref.sha256)
                try files.discardRecovered(ref.sha256)
                savedBytes += local + Int64(cached)
                remaining -= local + Int64(cached)
                count += 1
                processed += 1
            }
            if current(account, profile: crypto.id), canMaintain(), (!manual || manualPending), UnusedAttachmentCleanupPolicy.current == cleanupPolicy {
                savedBytes += try store.reclaimUnusedVaultOriginals(now: .now, minimumAge: localAge)
            }
            if manual && manualPending {
                // Protected or concurrently restored attachments stay on disk, and are reconsidered later.
                let remainingPlan = try store.attachmentVaultPlan()
                let hasEligible = remainingPlan.eligible.contains { $0.local || files.recoveredSize($0.reference.sha256) > 0 }
                if !hasEligible { try files.setManualPending(false); manualPending = false }
            }
            status = manualPending ? "Архивирование продолжится при следующей возможности." : "Архивирование завершено. Проверенные копии доступны на Яндекс Диске."
        } catch is CancellationError {
            if unused { unusedStatus = "Очистка приостановлена системой." }
            else if manual || Self.automatic { status = "Архивирование приостановлено системой. Оригиналы сохранены." }
        } catch {
            if unused { unusedStatus = error.localizedDescription }
            else if manual || Self.automatic { status = error.localizedDescription }
        }
    }

    private func cleanObsoleteDiskCopies(store: ChatStore, account: DiskAccount, crypto: CloudCrypto, manual: Bool, minimumAge: Int64?, policy: UnusedAttachmentCleanupPolicy) async throws -> Int {
        let disk = DiskAPI(token: account.token)
        let candidates = try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: .now, minimumAge: minimumAge, includeEmergency: true)
        var removed = 0
        for row in candidates {
            let mailbox = CloudPayload.mailbox(sender: crypto.id, recipient: row.peer)
            let attempts = max(1, row.attempt)
            guard attempts <= 16 else { continue }
            for attempt in 0..<attempts {
                try Task.checkCancellation()
                guard current(account, profile: crypto.id), canMaintain(), manual ? unusedPending : UnusedAttachmentCleanupPolicy.current == policy, removed < 4 else { return removed }
                guard try store.obsoleteDiskCleanupCandidates(own: crypto.id, now: .now, minimumAge: minimumAge, includeEmergency: true).contains(where: { $0.eventID == row.eventID }) else { break }
                let id = attempt == 0 ? row.eventID : CloudPayload.stableID("retry:\(row.eventID):\(attempt)")
                if try await disk.removeDeliveredCopy(account: account, mailbox: mailbox, packetID: id) { removed += 1 }
                if attempt == attempts - 1 { try store.markDiskCopyPruned(row) }
            }
        }
        return removed
    }

    private func collectUnused(archive: AttachmentArchiveStore, files: AttachmentVaultFiles, owner: String,
                               account: DiskAccount, crypto: CloudCrypto, manual: Bool, minimumAge: Int64?, policy: UnusedAttachmentCleanupPolicy) async throws -> Int {
        guard let store else { return 0 }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let plan = try store.attachmentVaultPlan()
        var removed = 0
        for var record in try files.records() {
            try Task.checkCancellation()
            guard manual ? unusedPending : UnusedAttachmentCleanupPolicy.current == policy else { return removed }
            if plan.referenced.contains(record.sha256) || plan.protected.contains(record.sha256) {
                if record.unreferencedSince != 0 { record.unreferencedSince = 0; try files.save(record) }
                continue
            }
            if record.unreferencedSince == 0 { record.unreferencedSince = now; try files.save(record); continue }
            guard let minimumAge, now - record.unreferencedSince >= minimumAge, removed < 4, record.verified,
                  record.root == (try AttachmentArchiveRecord.root(for: account.path)),
                  restoring[record.sha256] == nil, current(account, profile: crypto.id), canMaintain() else { continue }
            let hash = record.sha256
            let removedReference = try await archive.forget(record, owner: owner) { [self] in
                await MainActor.run {
                    guard self.current(account, profile: crypto.id), self.restoring[hash] == nil,
                          (manual ? self.unusedPending : UnusedAttachmentCleanupPolicy.current == policy), let latest = try? self.store?.attachmentVaultPlan() else { return false }
                    return !latest.referenced.contains(hash) && !latest.protected.contains(hash)
                }
            }
            if removedReference {
                let latest = try store.attachmentVaultPlan()
                guard !latest.referenced.contains(hash), !latest.protected.contains(hash) else {
                    record.unreferencedSince = 0
                    record.envelopeHash = ""; record.envelopeSize = 0
                    try files.save(record)
                    continue
                }
                try files.forget(hash)
                removed += 1
            }
        }
        return removed
    }
}

struct AttachmentCleanupSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Binding var keepGIFs: Bool
    let archiveOriginals: Bool
    @State private var seconds = 5
    @State private var deadline: ContinuousClock.Instant?
    let action: () -> Void

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Label(archiveOriginals ? "Перенести оригиналы в облако" : "Очистить ненужные данные", systemImage: archiveOriginals ? "externaldrive.badge.icloud" : "trash")
                    .font(.title2.weight(.semibold))
                Text(archiveOriginals
                     ? "Кэш удалится сразу. Доступные оригиналы будут перенесены в приватный зашифрованный архив на Яндекс Диске. Для повторного просмотра может потребоваться интернет; место на Диске может увеличиться."
                     : "Кэш удалится сразу. Вложения удалённых сообщений очищаются с телефона и из приватного архива через 7 дней после исчезновения последней ссылки. Доставленные копии на Диске удаляются только при подтверждённом удалении или замене сообщения. Доступные в чатах оригиналы сохраняются.")
                    .foregroundStyle(.secondary)
                Toggle("Сохранить GIF-библиотеку и кэш GIF", isOn: $keepGIFs)
                if !keepGIFs { Text("GIF из локальной библиотеки также будут удалены.").font(.footnote).foregroundStyle(.red) }
                ProgressView(value: Double(5 - seconds), total: 5).animation(.easeInOut, value: seconds)
                Button {
                    guard let deadline, ContinuousClock.now >= deadline else { return }
                    action()
                } label: {
                    Text(seconds > 0 ? "Подтвердить через \(seconds) с" : archiveOriginals ? "Перенести оригиналы" : "Очистить ненужные данные")
                        .monospacedDigit().frame(maxWidth: .infinity)
                }
                .buttonStyle(OceanProminentActionStyle()).disabled(seconds > 0)
                Button("Отмена", role: .cancel) { dismiss() }
                    .buttonStyle(.bordered).frame(maxWidth: .infinity)
            }
            .padding(24)
        }
        .background(OceanBackground().ignoresSafeArea())
        .presentationDetents([.large])
        .task {
            let end = ContinuousClock.now.advanced(by: .seconds(5))
            deadline = end
            while !Task.isCancelled {
                let remaining = ContinuousClock.now.duration(to: end).components
                seconds = max(0, Int(remaining.seconds) + (remaining.attoseconds > 0 ? 1 : 0))
                guard seconds > 0 else { return }
                do { try await Task.sleep(for: .milliseconds(150)) } catch { return }
            }
        }
    }
}

#endif
