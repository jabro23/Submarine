import CryptoKit
import Foundation

struct DiskAccount: Codable, Equatable {
    private static let key = "disk-account-v1"
    private static let previousPathKey = "disk-account-previous-path"
    let token: String
    let path: String
    var publicURL: String

    static func normalizedToken(_ input: String) -> String? {
        let value = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, value.utf8.count <= 4096,
              value.utf8.allSatisfy({ (33...126).contains($0) }) else { return nil }
        return value
    }

    static func load() throws -> Self? {
        guard let data = try ProfileKey.read(key) else { return nil }
        return try JSONDecoder().decode(Self.self, from: data)
    }

    func save() throws {
        try ProfileKey.replace(JSONEncoder().encode(self), account: Self.key)
    }

    static func previousPath() throws -> String? {
        guard let data = try ProfileKey.read(previousPathKey) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    func signOut() throws {
        try ProfileKey.replace(Data(path.utf8), account: Self.previousPathKey)
        try ProfileKey.remove(Self.key)
    }
}

struct DiskError: LocalizedError {
    let status: Int

    static func backgroundRetryNotice(for error: Error) -> String? {
        if let network = error as? URLError, network.code == .timedOut {
            return "Яндекс Диск не ответил вовремя. Синхронизация повторится автоматически."
        }
        guard let disk = error as? DiskError else { return nil }
        switch disk.status {
        case 408, 500...599:
            return "Яндекс Диск временно недоступен. Синхронизация повторится автоматически."
        case 429:
            return disk.errorDescription
        default:
            return nil
        }
    }

    var errorDescription: String? {
        switch status {
        case 401, 403: "Яндекс Диск отклонил запрос. Проверьте токен и права на папку приложения."
        case 404: "Папка или пакет ещё не доступны на Яндекс Диске."
        case 429: "Яндекс Диск ограничил частоту запросов. Синхронизация продолжится автоматически."
        default: "Яндекс Диск вернул HTTP \(status)."
        }
    }
}

struct DiskSpace {
    let total: Int64
    let used: Int64
    var free: Int64 { max(0, total - used) }
    var fraction: Double { min(1, Double(used) / Double(total)) }
    var critical: Bool { free < 64 * 1024 * 1024 || fraction >= 0.98 }
}

struct DiskFolderSize {
    let bytes: Int64
    let partial: Bool
}

enum SmallPacketIssue: LocalizedError {
    case incomplete, damaged

    var errorDescription: String? {
        switch self {
        case .incomplete: "Пакет ещё загружается на Диск."
        case .damaged: "Проверка целостности пакета Диска не пройдена."
        }
    }
}

struct CloudMailboxEntry {
    let name: String
    let size: Int?
    var modified: String?
    var revision: Int64?
    var md5: String?
    var directory = false
}

struct MailboxPage {
    let entries: [CloudMailboxEntry]
    let total: Int?

    func next(after offset: Int, limit: Int) -> Int? {
        let end = offset + entries.count
        guard !entries.isEmpty, total.map({ end < $0 }) ?? (entries.count == limit) else { return nil }
        return end
    }
}

protocol CloudMailbox {
    func ensure(_ path: String) async throws
    func list(publicURL: String, path: String, offset: Int) async throws -> [String]
    func mailboxPage(publicURL: String, path: String, offset: Int, limit: Int) async throws -> MailboxPage
    func download(publicURL: String, path: String) async throws -> Data
    func upload(path: String, bytes: Data) async throws
}

extension CloudMailbox {
    func mailboxPage(publicURL: String, path: String, offset: Int, limit: Int) async throws -> MailboxPage {
        let names = try await list(publicURL: publicURL, path: path, offset: offset)
        return MailboxPage(entries: names.map { .init(name: $0, size: nil) }, total: nil)
    }
}

struct DiskFileID: Equatable, Sendable {
    let peer: String
    let event: String
    let object: String
    let name: String
}

struct LargeDiskCopy: Equatable, Sendable {
    let file: DiskFileID
    let size: Int
    let modified: String
    let revision: Int64?
    let sha256: String
}

actor DiskAPI: CloudMailbox, AttachmentArchiveStorage {
    private struct Resource: Decodable {
        let href: String?
        let public_url: String?
        let type: String?
        let _embedded: Embedded?
        var total_space: Int64? = nil
        var used_space: Int64? = nil
        var size: Int? = nil
        var sha256: String? = nil
        var modified: String? = nil
        var revision: Int64? = nil
        var status: String? = nil
        var httpStatus: Int? = nil

        struct Embedded: Decodable {
            let items: [Item]
            let total: Int?
            let offset: Int?
            let limit: Int?
        }

        struct Item: Decodable, Equatable {
            let name: String
            let type: String?
            let size: Int?
            let modified: String?
            let revision: Int64?
            let md5: String?
        }
    }

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private final class BoundedDownload: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        private let limit: Int
        private let lock = NSLock()
        private var task: URLSessionDataTask?
        private var cancelled = false
        private var continuation: CheckedContinuation<(Data, HTTPURLResponse), Error>?
        private var response: HTTPURLResponse?
        private var body = Data()
        private var failure: Error?

        init(limit: Int) { self.limit = limit }

        func receive(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { continuation in
                    self.continuation = continuation
                    let configuration = URLSessionConfiguration.ephemeral
                    configuration.timeoutIntervalForRequest = 60
                    configuration.timeoutIntervalForResource = 180
                    configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
                    let session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
                    let task = session.dataTask(with: request)
                    lock.lock()
                    self.task = task
                    let cancelled = self.cancelled
                    lock.unlock()
                    if cancelled { task.cancel() } else { task.resume() }
                }
            } onCancel: {
                self.lock.lock()
                self.cancelled = true
                let task = self.task
                self.lock.unlock()
                task?.cancel()
            }
        }

        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
            guard let http = response as? HTTPURLResponse else {
                failure = ImportError.invalid
                completionHandler(.cancel)
                return
            }
            self.response = http
            guard (200...299).contains(http.statusCode) else {
                completionHandler(.allow)
                return
            }
            guard response.expectedContentLength <= limit else {
                failure = ImportError.invalid
                completionHandler(.cancel)
                return
            }
            if response.expectedContentLength > 0 { body.reserveCapacity(Int(response.expectedContentLength)) }
            completionHandler(.allow)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            guard let response, (200...299).contains(response.statusCode), failure == nil else { return }
            guard data.count <= limit - body.count else {
                failure = ImportError.invalid
                dataTask.cancel()
                return
            }
            body.append(data)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            defer { session.finishTasksAndInvalidate() }
            lock.lock()
            let cancelled = self.cancelled
            self.task = nil
            lock.unlock()
            if cancelled { continuation?.resume(throwing: CancellationError()) }
            else if let failure = failure ?? error { continuation?.resume(throwing: failure) }
            else if let response { continuation?.resume(returning: (body, response)) }
            else { continuation?.resume(throwing: ImportError.invalid) }
            continuation = nil
        }
    }

    fileprivate static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 20
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }()

    static let pageSize = 100
    private let token: String
    private var retryAfter = Date.distantPast

    init(token: String) { self.token = token }

    #if DISK_CLEANUP_TESTS
    private var testTransport: (@Sendable (URLRequest) async throws -> (Data, HTTPURLResponse))?

    init(token: String, testTransport: @escaping @Sendable (URLRequest) async throws -> (Data, HTTPURLResponse)) {
        self.token = token
        self.testTransport = testTransport
    }
    #endif

    func space() async throws -> DiskSpace {
        let response = try await request("GET", "", ["fields": "total_space,used_space"])
        guard let total = response.total_space, let used = response.used_space, total > 0, used >= 0 else {
            throw ImportError.invalid
        }
        return DiskSpace(total: total, used: used)
    }

    func folderSize(_ account: DiskAccount) async throws -> DiskFolderSize {
        guard Self.validAppPath(account.path) else { throw ImportError.invalid }
        var folders = [account.path]
        var visited = Set<String>()
        var measured: Int64 = 0
        var partial = false
        var pages = 0
        while let folder = folders.popLast() {
            var offset = 0
            while true {
                try Task.checkCancellation()
                guard pages < 64 else { return DiskFolderSize(bytes: measured, partial: true) }
                pages += 1
                let result = try await request("GET", "/resources", [
                    "path": folder, "limit": "200", "offset": String(offset), "sort": "name",
                    "fields": "_embedded.total,_embedded.items.name,_embedded.items.type,_embedded.items.size"
                ])
                guard let group = result._embedded, let total = group.total else { throw ImportError.invalid }
                if group.items.isEmpty {
                    if total > offset { partial = true }
                    break
                }
                for item in group.items {
                    guard !item.name.isEmpty, item.name != ".", item.name != "..",
                          !item.name.contains("/"), !item.name.contains("\\") else { continue }
                    let path = folder + "/" + item.name
                    guard visited.insert(path).inserted else { continue }
                    if item.type == "dir" {
                        if !item.name.hasSuffix(".meta") { folders.append(path) }
                    } else if let size = item.size, size >= 0 {
                        measured += min(Int64(size), Int64.max - measured)
                    } else { partial = true }
                }
                offset += group.items.count
                if offset >= total { break }
            }
        }
        return DiskFolderSize(bytes: measured, partial: partial)
    }

    private struct DirectorySnapshot: Equatable {
        let modified: String?
        let revision: Int64?
        var items: [String: Resource.Item] = [:]
    }

    private func ownDirectory(_ path: String) async throws -> DirectorySnapshot {
        var snapshot: DirectorySnapshot?
        var expectedTotal: Int?
        var offset = 0
        repeat {
            let result = try await request("GET", "/resources", [
                "path": path, "limit": String(Self.pageSize), "offset": String(offset), "sort": "name",
                "fields": "type,modified,revision,_embedded.total,_embedded.offset,_embedded.limit,_embedded.items.name,_embedded.items.type,_embedded.items.modified,_embedded.items.revision"
            ])
            guard result.httpStatus == 200, result.type == "dir", let page = result._embedded,
                  let total = page.total, total >= offset, expectedTotal == nil || expectedTotal == total,
                  page.offset == offset, let limit = page.limit, (1...Self.pageSize).contains(limit),
                  page.items.count == min(limit, total - offset) else { throw ImportError.invalid }
            if snapshot == nil {
                snapshot = DirectorySnapshot(modified: result.modified, revision: result.revision)
                expectedTotal = total
            }
            guard var directory = snapshot, directory.modified == result.modified,
                  directory.revision == result.revision else { throw ImportError.invalid }
            for item in page.items {
                guard !item.name.isEmpty, item.name != ".", item.name != "..",
                      !item.name.contains("/"), !item.name.contains("\\"),
                      item.type == "file" || item.type == "dir",
                      directory.items.updateValue(item, forKey: item.name) == nil else { throw ImportError.invalid }
            }
            snapshot = directory
            offset += page.items.count
            if offset == total { return directory }
        } while true
    }

    private static func oldEnough(_ modified: String?, before cutoff: Date) -> Bool {
        guard let modified else { return false }
        let parser = ISO8601DateFormatter()
        if let date = parser.date(from: modified) { return date <= cutoff }
        parser.formatOptions.insert(.withFractionalSeconds)
        return parser.date(from: modified).map { $0 <= cutoff } ?? false
    }

    private static func damagedPacket(_ directory: DirectorySnapshot, before cutoff: Date) -> Bool {
        guard oldEnough(directory.modified, before: cutoff), !directory.items.isEmpty else { return false }
        var parts = Set<String>()
        var legacy = Set<String>()
        for item in directory.items.values {
            guard item.type == "dir", oldEnough(item.modified, before: cutoff) else { return false }
            let name = item.name
            if name.range(of: #"^done_([1-9]|[1-9][0-9]|100)_[a-f0-9]{64}$"#, options: .regularExpression) != nil {
                continue
            }
            guard name.range(of: #"^(g[a-f0-9]{12}_)?p[0-9]{3}_[A-Za-z0-9_-]{1,220}$"#,
                             options: .regularExpression) != nil else { return false }
            let key = String(name.prefix(name.hasPrefix("g") ? 18 : 4))
            guard parts.insert(key).inserted else { return false }
            if name.hasPrefix("p") { legacy.insert(name) }
        }
        let names = Set(directory.items.keys)
        guard completeSmallPacket(names) == nil else { return false }
        // A newer generation can shadow a complete legacy packet with the same marker.
        if !legacy.isEmpty {
            legacy.formUnion(names.filter { $0.hasPrefix("done_") })
            guard completeSmallPacket(legacy) == nil else { return false }
        }
        switch smallPacketIssue(names) {
        case .incomplete, .damaged: return true
        }
    }

    func cleanDamagedPackets(account: DiskAccount, own: String, store: ChatStore,
                             current: @MainActor () -> Bool, busy: @MainActor (String) -> Bool,
                             progress: @MainActor (Bool) -> Void) async throws {
        guard Self.validAppPath(account.path), account.token == token else { throw ImportError.invalid }
        let cutoff = Date().addingTimeInterval(-48 * 3600)
        let peers = try await store.packetCleanupPeers(own: own)
        for peer in peers.sorted() {
            guard await current() else { throw CancellationError() }
            let mailbox = CloudPayload.mailbox(sender: own, recipient: peer)
            guard mailbox.range(of: #"^c-[a-f0-9]{32}$"#, options: .regularExpression) != nil else {
                throw ImportError.invalid
            }
            let root = account.path + "/" + mailbox
            let folders: DirectorySnapshot
            do { folders = try await ownDirectory(root) }
            catch let error as DiskError where error.status == 404 { continue }
            let candidates = Set(folders.items.values.compactMap { item -> String? in
                guard item.type == "dir", item.name.hasSuffix(".meta"), !item.name.hasPrefix("00000000-"),
                      Self.oldEnough(item.modified, before: cutoff) else { return nil }
                let id = String(item.name.dropLast(5))
                return ChatEvent.validID(id) ? id : nil
            })
            guard !candidates.isEmpty else { continue }
            let ids = try await store.packetCleanupIDs(peer: peer, candidates: candidates)
            for id in ids.keys.sorted() {
                try Task.checkCancellation()
                guard let event = ids[id], await current() else { throw CancellationError() }
                guard try await store.canCleanPacket(eventID: event, peer: peer, own: own),
                      !(await busy(event)) else { continue }
                let path = root + "/" + id + ".meta"
                let first: DirectorySnapshot
                do { first = try await ownDirectory(path) }
                catch let error as DiskError where error.status == 404 { continue }
                guard let folder = folders.items[id + ".meta"], folder.modified == first.modified,
                      folder.revision == first.revision else { continue }
                await progress(false)
                guard Self.damagedPacket(first, before: cutoff) else { continue }
                let second: DirectorySnapshot
                do { second = try await ownDirectory(path) }
                catch let error as DiskError where error.status == 404 { continue }
                guard first == second, Self.damagedPacket(second, before: cutoff),
                      try await store.packetCleanupPeers(own: own).contains(peer),
                      try await store.canCleanPacket(eventID: event, peer: peer, own: own),
                      !(await busy(event)) else { continue }
                guard await current() else { throw CancellationError() }
                try await movePacketToTrash(path)
                await progress(true)
            }
        }
    }

    private func filePath(account: DiskAccount, own: String, file: DiskFileID) throws -> String {
        guard Self.validAppPath(account.path), account.token == token, ChatEvent.validID(file.object),
              !file.object.hasPrefix("00000000-") else { throw ImportError.invalid }
        let mailbox = CloudPayload.mailbox(sender: own, recipient: file.peer)
        return account.path + "/" + mailbox + "/" + file.object + ".bin"
    }

    private func largeCopy(account: DiskAccount, own: String, file: DiskFileID) async throws -> LargeDiskCopy? {
        let path = try filePath(account: account, own: own, file: file)
        let item: Resource
        do {
            item = try await request("GET", "/resources", [
                "path": path, "fields": "type,size,sha256,modified,revision"
            ])
        } catch let error as DiskError where error.status == 404 { return nil }
        guard item.httpStatus == 200, item.type == "file", let size = item.size,
              (10 * 1024 * 1024...CloudCrypto.maxEnvelope).contains(size),
              let hash = item.sha256, AttachmentArchiveRecord.validHash(hash),
              let modified = item.modified, Self.oldEnough(modified, before: Date().addingTimeInterval(-30 * 86400))
        else { return nil }
        return LargeDiskCopy(file: file, size: size, modified: modified, revision: item.revision, sha256: hash)
    }

    func findLargeFiles(account: DiskAccount, own: String, store: ChatStore,
                        current: @MainActor () -> Bool, busy: @MainActor (String) -> Bool) async throws -> [LargeDiskCopy] {
        var matches: [LargeDiskCopy] = []
        for file in try await store.largeDiskFiles(own: own) {
            guard await current() else { throw CancellationError() }
            guard !(await busy(file.event)), let copy = try await largeCopy(account: account, own: own, file: file) else { continue }
            matches.append(copy)
            if matches.count == 4 { break }
        }
        return matches
    }

    func trashLargeFile(_ copy: LargeDiskCopy, account: DiskAccount, own: String, store: ChatStore,
                        current: @MainActor () -> Bool, busy: @MainActor (String) -> Bool) async throws -> Bool {
        guard await current() else { throw CancellationError() }
        guard try await store.largeDiskFiles(own: own, eventID: copy.file.event).contains(copy.file),
              !(await busy(copy.file.event)),
              try await largeCopy(account: account, own: own, file: copy.file) == copy else { return false }
        guard await current() else { throw CancellationError() }
        guard !(await busy(copy.file.event)) else { return false }
        try await movePacketToTrash(filePath(account: account, own: own, file: copy.file))
        return true
    }

    private func movePacketToTrash(_ path: String) async throws {
        let response = try await request("DELETE", "/resources", ["path": path, "permanently": "false"])
        if response.httpStatus == 204 { return }
        guard response.httpStatus == 202, let href = response.href,
              let url = URLComponents(string: href), url.scheme == "https", url.host == "cloud-api.yandex.net",
              url.port == nil, url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
              url.path.range(of: #"^/v1/disk/operations/[a-zA-Z0-9_-]+$"#, options: .regularExpression) != nil
        else { throw ImportError.invalid }
        for _ in 0..<30 {
            try await Task.sleep(for: .seconds(1))
            let operation = try await request("GET", String(url.path.dropFirst("/v1/disk".count)), [:])
            guard operation.httpStatus == 200 else { throw ImportError.invalid }
            if operation.status == "success" { return }
            guard operation.status == "in-progress" else { throw ImportError.invalid }
        }
        throw URLError(.timedOut)
    }

    func removeDeliveredCopy(account: DiskAccount, mailbox: String, packetID: String) async throws -> Bool {
        guard Self.validAppPath(account.path), ChatEvent.validID(packetID),
              mailbox.range(of: #"^c-[a-f0-9]{32}$"#, options: .regularExpression) != nil else {
            throw ImportError.invalid
        }
        let base = account.path + "/" + mailbox + "/" + packetID
        var removed = false
        let path = base + ".bin"
        do {
            let entry = try await request("GET", "/resources", ["path": path, "fields": "type,size"])
            if entry.type == "file", (entry.size ?? 0) > 0 {
                _ = try await request("DELETE", "/resources", ["path": path, "permanently": "true"])
                removed = true
            }
        } catch let error as DiskError where error.status == 404 { }
        // Small immutable packets are stored as checksum-verified metadata directories.
        let meta = base + ".meta"
        do {
            let entry = try await request("GET", "/resources", ["path": meta, "limit": "200", "fields": "type,_embedded.total,_embedded.items.name,_embedded.items.type"])
            if entry.type == "dir", let children = entry._embedded, children.total == children.items.count,
               children.items.allSatisfy({ item in
                   item.type == "dir" && item.name.range(of: #"^(done_[0-9]+_[a-f0-9]{64}|(g[a-f0-9]{12}_)?p[0-9]{3}_[A-Za-z0-9_-]+)$"#, options: .regularExpression) != nil
               }), Self.completeSmallPacket(Set(children.items.map(\.name))) != nil {
                _ = try await request("DELETE", "/resources", ["path": meta, "permanently": "true"])
                removed = true
            }
        } catch let error as DiskError where error.status == 404 { }
        return removed
    }

    private static func validAppPath(_ path: String) -> Bool {
        let prefix = "app:/submarine-"
        return path.hasPrefix(prefix) && ChatEvent.validID(String(path.dropFirst(prefix.count)))
    }

    func verifyFolder(_ path: String) async throws {
        guard Self.validAppPath(path) else { throw ImportError.invalid }
        let resource = try await request("GET", "/resources", ["path": path, "fields": "type"])
        guard resource.type == "dir" else { throw ImportError.invalid }
    }

    func prepare(_ account: DiskAccount) async throws -> String {
        try await ensure(account.path)
        _ = try await request("PUT", "/resources/publish", ["path": account.path], allowConflict: true)
        let result = try await request("GET", "/resources", ["path": account.path, "fields": "public_url"])
        guard let url = result.public_url, Invitation.validDiskURL(url) else { throw ImportError.invalid }
        return url
    }

    func ensure(_ path: String) async throws {
        do {
            let result = try await request("GET", "/resources", ["path": path, "fields": "type"])
            guard result.type == "dir" else { throw ImportError.invalid }
        } catch let error as DiskError where error.status == 404 {
            let result = try await request("PUT", "/resources", ["path": path], allowConflict: true)
            if result.type != nil, result.type != "dir" { throw ImportError.invalid }
        }
    }

    // Archive objects must use private resources, even when they are small enough for transport .meta packets.
    func archiveDirectory(_ path: String) async throws {
        guard AttachmentArchiveRecord.validPath(path) else { throw ImportError.invalid }
        try await ensure(path)
        let item = try await request("GET", "/resources", ["path": path, "fields": "type,public_url"])
        guard item.type == "dir", item.public_url == nil || item.public_url?.isEmpty == true else { throw ImportError.invalid }
    }

    func archiveCreateExclusiveDirectory(_ path: String) async throws -> Bool {
        guard AttachmentArchiveRecord.validPath(path) else { throw ImportError.invalid }
        do {
            _ = try await request("PUT", "/resources", ["path": path])
            return true
        } catch let error as DiskError where error.status == 409 { return false }
    }

    func archiveDirectoryExists(_ path: String) async throws -> Bool {
        guard AttachmentArchiveRecord.validPath(path) else { throw ImportError.invalid }
        do {
            let item = try await request("GET", "/resources", ["path": path, "fields": "type"])
            guard item.type == "dir" else { throw ImportError.invalid }
            return true
        } catch let error as DiskError where error.status == 404 { return false }
    }

    func archiveHasChildren(_ path: String) async throws -> Bool {
        guard AttachmentArchiveRecord.validPath(path) else { throw ImportError.invalid }
        let item = try await request("GET", "/resources", ["path": path, "limit": "1", "fields": "type,_embedded.total,_embedded.items.name"])
        guard item.type == "dir", let children = item._embedded, let total = children.total else { throw ImportError.invalid }
        return total > 0 || !children.items.isEmpty
    }

    func archiveContainsOnly(_ path: String, child: String) async throws -> Bool {
        guard AttachmentArchiveRecord.validPath(path), ChatEvent.validID(child) else { throw ImportError.invalid }
        let item = try await request("GET", "/resources", ["path": path, "limit": "2", "fields": "type,_embedded.total,_embedded.items.name,_embedded.items.type"])
        guard item.type == "dir", let children = item._embedded, let total = children.total else { throw ImportError.invalid }
        return total == 1 && children.items.count == 1 && children.items[0].name == child && children.items[0].type == "dir"
    }

    func archiveMetadata(_ path: String) async throws -> AttachmentArchiveMetadata? {
        guard AttachmentArchiveRecord.validPath(path) else { throw ImportError.invalid }
        do {
            let item = try await request("GET", "/resources", ["path": path, "fields": "type,size,sha256"])
            guard item.type == "file", let size = item.size, (1...CloudCrypto.maxEnvelope).contains(size) else { throw ImportError.invalid }
            return AttachmentArchiveMetadata(size: size, sha256: item.sha256.flatMap { AttachmentArchiveRecord.validHash($0) ? $0 : nil })
        } catch let error as DiskError where error.status == 404 { return nil }
    }

    func archiveUpload(_ path: String, bytes: Data) async throws {
        guard AttachmentArchiveRecord.validPath(path), path.hasSuffix(".bin"), bytes.count <= CloudCrypto.maxEnvelope else { throw ImportError.invalid }
        let link = try await request("GET", "/resources/upload", ["path": path, "overwrite": "true"])
        guard let href = link.href else { throw ImportError.invalid }
        _ = try await transfer(href, body: bytes)
    }

    func archiveDownload(_ path: String) async throws -> Data {
        guard AttachmentArchiveRecord.validPath(path), path.hasSuffix(".bin") else { throw ImportError.invalid }
        let link = try await request("GET", "/resources/download", ["path": path])
        guard let href = link.href else { throw ImportError.invalid }
        return try await transfer(href, body: nil)
    }

    func archiveRemove(_ path: String) async throws {
        guard AttachmentArchiveRecord.validPath(path) else { throw ImportError.invalid }
        do { _ = try await request("DELETE", "/resources", ["path": path, "permanently": "true"]) }
        catch let error as DiskError where error.status == 404 { return }
    }

    func list(publicURL: String, path: String, offset: Int) async throws -> [String] {
        try await mailboxPage(publicURL: publicURL, path: path, offset: offset, limit: Self.pageSize).entries.map(\.name)
    }

    func mailboxPage(publicURL: String, path: String, offset: Int, limit: Int) async throws -> MailboxPage {
        let page = try await listing(publicURL: publicURL, path: path, offset: offset, limit: limit)
        // Keep the original page boundaries even when the page contains other Android objects.
        let entries = page.items.map { item -> CloudMailboxEntry in
            if CloudPayload.directFiles.contains(item.name), item.type == "file",
               (1...65_536).contains(item.size ?? 0) { return .init(name: item.name, size: item.size, modified: item.modified, revision: item.revision, md5: item.md5) }
            guard (item.size ?? 0) <= CloudCrypto.maxEnvelope,
                  item.name.range(of: #"^(?:(?:ack|call-[012])-)?[a-f0-9-]{36}\.(?:bin|meta)$"#, options: .regularExpression) != nil,
                  item.name != CloudPayload.liveProfileName,
                  (item.type == "file" && item.name.hasSuffix(".bin"))
                    || (item.type == "dir" && item.name.hasSuffix(".meta")) else { return .init(name: "", size: nil, directory: item.type == "dir") }
            return .init(name: item.name, size: item.size, modified: item.modified, revision: item.revision,
                         md5: item.md5, directory: item.type == "dir")
        }
        return MailboxPage(entries: entries, total: page.total)
    }

    func download(publicURL: String, path: String) async throws -> Data {
        guard Invitation.validDiskURL(publicURL) else { throw ImportError.invalid }
        if path.hasSuffix(".meta") {
            var names = Set<String>()
            var offset = 0
            while offset < 2000 {
                let page = try await listing(publicURL: publicURL, path: path, offset: offset, limit: Self.pageSize)
                names.formUnion(page.items.map(\.name))
                if let packet = Self.completeSmallPacket(names) { return packet }
                offset += page.items.count
                guard !page.items.isEmpty, page.total.map({ offset < $0 }) ?? (page.items.count == Self.pageSize) else { break }
            }
            throw Self.smallPacketIssue(names)
        }
        let link = try await request("GET", "/public/resources/download",
                                     ["public_key": publicURL, "path": path], authorized: false)
        guard let href = link.href else { throw ImportError.invalid }
        return try await transfer(href, body: nil)
    }

    func upload(path: String, bytes: Data) async throws {
        let name = path.split(separator: "/").last ?? ""
        let immutable = !name.hasPrefix("call-") && name != CloudPayload.liveProfileName
            && !CloudPayload.directFiles.contains(String(name))
            && name != "push-pair-request.bin" && name != "push-pair-reply.bin"
        if bytes.count <= 16_384, path.hasSuffix(".bin"), immutable {
            try await uploadSmall(path: String(path.dropLast(4)) + ".meta", bytes: bytes)
            return
        }
        let link = try await request("GET", "/resources/upload", ["path": path, "overwrite": "true"])
        guard let href = link.href else { throw ImportError.invalid }
        _ = try await transfer(href, body: bytes)
    }

    private func uploadSmall(path: String, bytes: Data) async throws {
        do {
            _ = try await request("PUT", "/resources", ["path": path])
        } catch let error as DiskError where error.status == 409 {
            var names = Set<String>()
            for offset in stride(from: 0, to: 2000, by: Self.pageSize) {
                let resource = try await request("GET", "/resources", [
                    "path": path, "offset": String(offset), "limit": String(Self.pageSize),
                    "fields": "_embedded.items.name"
                ])
                guard let items = resource._embedded?.items else { throw ImportError.invalid }
                names.formUnion(items.map(\.name))
                if Self.completeSmallPacket(names) != nil { return }
                if items.count < Self.pageSize { break }
            }
        }
        let encoded = Array(bytes.base64URL.utf8)
        let checksum = Invitation.digest(bytes)
        let generation = "g" + checksum.prefix(12) + "_"
        let partSize = 220
        var count = 0
        for offset in stride(from: 0, to: encoded.count, by: partSize) {
            let block = String(decoding: encoded[offset..<min(encoded.count, offset + partSize)], as: UTF8.self)
            let part = generation + String(format: "p%03d_", count) + block
            _ = try await request("PUT", "/resources", ["path": path + "/" + part], allowConflict: true)
            count += 1
        }
        _ = try await request("PUT", "/resources", ["path": path + "/done_\(count)_\(checksum)"], allowConflict: true)
    }

    static func smallPacketIssue(_ names: Set<String>) -> SmallPacketIssue {
        let markers = names.filter { $0.hasPrefix("done_") }
        guard !markers.isEmpty else { return .incomplete }
        for marker in markers {
            let fields = marker.split(separator: "_")
            guard fields.count == 3, let count = Int(fields[1]), (1...100).contains(count),
                  fields[2].count == 64 else { continue }
            let generation = "g" + fields[2].prefix(12) + "_"
            for index in 0..<count {
                let part = String(format: "p%03d_", index)
                if !names.contains(where: { $0.hasPrefix(generation + part) || $0.hasPrefix(part) }) {
                    return .incomplete
                }
            }
        }
        return .damaged
    }

    static func completeSmallPacket(_ names: Set<String>) -> Data? {
        for name in names where name.hasPrefix("done_") {
            let fields = name.split(separator: "_")
            guard fields.count == 3, let count = Int(fields[1]), (1...100).contains(count),
                  fields[2].count == 64 else { continue }
            let generation = "g" + fields[2].prefix(12) + "_"
            var encoded = ""
            for index in 0..<count {
                let part = String(format: "p%03d_", index)
                let versioned = generation + part
                let block: Substring?
                if let match = names.first(where: { $0.hasPrefix(versioned) }) {
                    block = match.dropFirst(versioned.count)
                } else {
                    block = names.first(where: { $0.hasPrefix(part) })?.dropFirst(part.count)
                }
                guard let block, block.count <= 220 else { break }
                encoded += block
                if index == count - 1, let bytes = Data(base64URL: encoded), bytes.count <= 16_384,
                   Invitation.digest(bytes) == fields[2] { return bytes }
            }
        }
        return nil
    }

    private func listing(publicURL: String, path: String, offset: Int, limit: Int) async throws -> Resource.Embedded {
        guard Invitation.validDiskURL(publicURL) else { throw ImportError.invalid }
        let result = try await request("GET", "/public/resources",
                                       ["public_key": publicURL, "path": path, "offset": String(offset),
                                        "limit": String(limit), "sort": "-modified",
                                        "fields": "_embedded.total,_embedded.items.name,_embedded.items.type,_embedded.items.size,_embedded.items.modified,_embedded.items.revision,_embedded.items.md5"], authorized: false)
        guard let items = result._embedded else { throw ImportError.invalid }
        return items
    }

    private func request(_ method: String, _ endpoint: String, _ query: [String: String],
                         authorized: Bool = true, allowConflict: Bool = false) async throws -> Resource {
        try Task.checkCancellation()
        guard Date() >= retryAfter else { throw DiskError(status: 429) }
        var url = URLComponents()
        url.scheme = "https"
        url.host = "cloud-api.yandex.net"
        url.path = "/v1/disk" + endpoint
        url.queryItems = query.sorted(by: { $0.key < $1.key }).map { URLQueryItem(name: $0.key, value: $0.value) }
        // Yandex form-decodes the query, so an OAuth public key containing "+" must stay literal.
        url.percentEncodedQuery = url.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let address = url.url else { throw ImportError.invalid }
        var request = URLRequest(url: address)
        request.httpMethod = method
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        if authorized { request.setValue("OAuth " + token, forHTTPHeaderField: "Authorization") }
        let (body, response) = try await receive(request, limit: 1_048_576)
        if response.statusCode == 409, allowConflict {
            return Resource(href: nil, public_url: nil, type: nil, _embedded: nil)
        }
        try check(response)
        var resource = body.isEmpty ? Resource(href: nil, public_url: nil, type: nil, _embedded: nil)
            : try JSONDecoder().decode(Resource.self, from: body)
        resource.httpStatus = response.statusCode
        return resource
    }

    func macroFile(_ name: String) async throws -> Data {
        guard name.range(of: #"^[A-Za-z0-9][A-Za-z0-9_-]{0,47}\.json$"#, options: .regularExpression) != nil,
              let href = try await request("GET", "/resources/download", ["path": "app:/" + name]).href
        else { throw ImportError.invalid }
        return try await transfer(href, body: nil, limit: 128 * 1024)
    }

    private func transfer(_ href: String, body: Data?, limit: Int = CloudCrypto.maxEnvelope) async throws -> Data {
        var address = URL(string: href)
        for _ in 0..<4 {
            guard Date() >= retryAfter else { throw DiskError(status: 429) }
            guard let url = address, url.scheme == "https", url.user == nil, url.password == nil,
                  url.port == nil || url.port == 443, let host = url.host?.lowercased(),
                  ["yandex.net", "yandex.ru", "yandex.com", "yandexcloud.net"].contains(where: {
                      host == $0 || host.hasSuffix("." + $0)
                  }) else { throw ImportError.invalid }
            var request = URLRequest(url: url)
            if let body {
                request.httpMethod = "PUT"
                let (responseBody, response) = try await Self.session.upload(for: request, from: body)
                guard let response = response as? HTTPURLResponse, responseBody.count <= 65_536 else {
                    throw ImportError.invalid
                }
                if [307, 308].contains(response.statusCode),
                   let location = response.value(forHTTPHeaderField: "Location") {
                    address = URL(string: location, relativeTo: url)?.absoluteURL
                    continue
                }
                try check(response)
                return responseBody
            }
            let (bytes, response) = try await BoundedDownload(limit: limit).receive(request)
            if [301, 302, 303, 307, 308].contains(response.statusCode),
               let location = response.value(forHTTPHeaderField: "Location") {
                address = URL(string: location, relativeTo: url)?.absoluteURL
                continue
            }
            try check(response)
            return bytes
        }
        throw ImportError.invalid
    }

    private func receive(_ request: URLRequest, limit: Int) async throws -> (Data, HTTPURLResponse) {
        #if DISK_CLEANUP_TESTS
        if let testTransport { return try await testTransport(request) }
        #endif
        let (bytes, response) = try await Self.session.bytes(for: request)
        guard let response = response as? HTTPURLResponse else { throw ImportError.invalid }
        guard (200...299).contains(response.statusCode) else { return (Data(), response) }
        guard response.expectedContentLength <= limit else { throw ImportError.invalid }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw ImportError.invalid }
            data.append(byte)
        }
        return (data, response)
    }

    private func check(_ response: HTTPURLResponse) throws {
        let status = response.statusCode
        if status == 429 {
            let seconds = response.value(forHTTPHeaderField: "Retry-After").flatMap(TimeInterval.init)
            retryAfter = Date().addingTimeInterval(min(3600, max(5, seconds ?? 30)))
        }
        guard (200...299).contains(status) else { throw DiskError(status: status) }
    }
}


struct DiskAuthorization {
    private static let clientID = "f718fd3e998440999c467f6f3822c10d"
    private static let scope = "cloud_api:disk.app_folder"
    var includeQuota = false
    private let verifier = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0).base64URL }
    private let expires = Date().addingTimeInterval(600)

    var signInURL: URL {
        var url = Self.endpoint("/authorize")
        url.queryItems = [
            .init(name: "client_id", value: Self.clientID),
            .init(name: "response_type", value: "code"),
            .init(name: "redirect_uri", value: "https://oauth.yandex.ru/verification_code"),
            .init(name: "scope", value: includeQuota ? Self.scope + " cloud_api:disk.info" : Self.scope),
            .init(name: "force_confirm", value: "yes"),
            .init(name: "code_challenge", value: Self.challenge(verifier)),
            .init(name: "code_challenge_method", value: "S256")
        ]
        return url.url!
    }

    static func challenge(_ verifier: String) -> String {
        Data(SHA256.hash(data: Data(verifier.utf8))).base64URL
    }

    static func normalizedCode(_ input: String) -> String? {
        guard input.utf16.count <= 2048 else { return nil }
        let code = input.filter { !$0.isWhitespace && !"\u{200B}\u{200E}\u{200F}\u{FEFF}".contains($0) }
        guard (1...1024).contains(code.utf8.count), !code.lowercased().hasPrefix("y0_"),
              code.utf8.allSatisfy({
                  (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
                      || [45, 46, 95, 126].contains($0)
              }) else { return nil }
        return code
    }

    func exchange(code input: String) async throws -> String {
        guard Date() < expires else { throw Failure.expired }
        guard let code = Self.normalizedCode(input) else { throw Failure.invalidCode }
        var body = URLComponents()
        body.queryItems = [
            .init(name: "grant_type", value: "authorization_code"),
            .init(name: "code", value: code),
            .init(name: "client_id", value: Self.clientID),
            .init(name: "code_verifier", value: verifier)
        ]
        var request = URLRequest(url: Self.endpoint("/token").url!)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.httpBody = Data((body.percentEncodedQuery ?? "").utf8)
        let (bytes, response) = try await DiskAPI.session.bytes(for: request)
        guard let response = response as? HTTPURLResponse, (200...299).contains(response.statusCode) else {
            throw Failure.rejected
        }
        let limit = 16_384
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw Failure.rejected }
            data.append(byte)
        }
        struct Token: Decodable {
            let access_token: String
            let token_type: String
            let scope: String?
        }
        let token = try JSONDecoder().decode(Token.self, from: data)
        guard token.token_type.lowercased() == "bearer", !token.access_token.isEmpty else { throw Failure.rejected }
        if let scope = token.scope, !scope.isEmpty, !scope.split(separator: " ").contains(Substring(Self.scope)) {
            throw Failure.permission
        }
        return token.access_token
    }

    private static func endpoint(_ path: String) -> URLComponents {
        var url = URLComponents()
        url.scheme = "https"
        url.host = "oauth.yandex.ru"
        url.path = path
        return url
    }

    enum Failure: LocalizedError {
        case expired, invalidCode, rejected, permission

        var errorDescription: String? {
            switch self {
            case .expired: "Срок входа истёк. Откройте страницу Яндекса заново."
            case .invalidCode: "Введите код подтверждения с сайта Яндекса."
            case .rejected: "Яндекс не принял код. Проверьте код или начните вход заново."
            case .permission: "Яндекс не выдал доступ к папке приложения."
            }
        }
    }
}
