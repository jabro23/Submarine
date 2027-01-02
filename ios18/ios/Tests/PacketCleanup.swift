import Foundation

@MainActor
private final class CleanupDisk {
    struct Entry {
        let name: String
        var type = "dir"
        var modified: String? = "2024-01-01T00:00:00Z"

        var fields: [String: Any] {
            var value: [String: Any] = ["name": name, "type": type, "revision": 7]
            value["modified"] = modified
            return value
        }
    }

    let root: String
    var folders: [String: [Entry]] = [:]
    var reads: [String: Int] = [:]
    var moved: [String] = []
    var fileHashes: [String: String] = [:]
    var incomplete: String?
    var rejected: String?
    var status = 403
    var asynchronous = false
    var operationStatus = "success"
    var beforeRead: ((String) async throws -> Void)?

    init(root: String) { self.root = root }

    func request(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        let url = request.url!
        precondition(url.host == "cloud-api.yandex.net")
        precondition(request.value(forHTTPHeaderField: "Authorization") == "OAuth synthetic")
        func response(_ code: Int, _ body: [String: Any]? = nil) throws -> (Data, HTTPURLResponse) {
            let bytes = try body.map { try JSONSerialization.data(withJSONObject: $0) } ?? Data()
            return (bytes, HTTPURLResponse(url: url, statusCode: code, httpVersion: nil, headerFields: nil)!)
        }
        if url.path == "/v1/disk/operations/test" {
            precondition(request.httpMethod == "GET")
            return try response(200, ["status": operationStatus])
        }
        precondition(url.path == "/v1/disk/resources")
        let query = URLComponents(url: url, resolvingAgainstBaseURL: false)!.queryItems!
        let path = query.first { $0.name == "path" }!.value!
        precondition(path == root || path.hasPrefix(root + "/"))
        if request.httpMethod == "DELETE" {
            precondition(query.contains { $0.name == "permanently" && $0.value == "false" })
            precondition((path.hasSuffix(".meta") && folders[path] != nil) ||
                         (path.hasSuffix(".bin") && fileHashes[path] != nil))
            moved.append(path)
            if asynchronous { return try response(202, ["href": "https://cloud-api.yandex.net/v1/disk/operations/test"]) }
            return try response(204)
        }
        precondition(request.httpMethod == "GET")
        if let hash = fileHashes[path] {
            return try response(200, ["type": "file", "size": 11 * 1024 * 1024,
                                      "modified": "2024-01-01T00:00:00Z", "revision": 7, "sha256": hash])
        }
        let offset = Int(query.first { $0.name == "offset" }!.value!)!
        if offset == 0 {
            reads[path, default: 0] += 1
            try await beforeRead?(path)
        }
        if path == rejected { return try response(status) }
        guard let entries = folders[path] else { return try response(404) }
        let limit = 2
        let page = entries.dropFirst(offset).prefix(limit)
        let embedded: [String: Any] = [
            "total": entries.count + (path == incomplete ? 1 : 0), "offset": offset,
            "limit": limit, "items": page.map(\.fields)
        ]
        return try response(200, ["type": "dir", "modified": Entry(name: "").modified!, "revision": 7, "_embedded": embedded])
    }
}

@MainActor
func checkPacketCleanup(store: ChatStore, own: String, peer: Invitation) async throws {
    let account = DiskAccount(token: "synthetic", path: "app:/submarine-" + ChatEvent.identifier(), publicURL: "")
    let root = account.path + "/" + CloudPayload.mailbox(sender: own, recipient: peer.id)
    let disk = CleanupDisk(root: root)
    let api = DiskAPI(token: account.token) { request in try await disk.request(request) }
    try store.saveVerifiedContact(peer, own: own)
    let peers = try store.packetCleanupPeers(own: own)
    precondition(peers == [peer.id])
    let session = CloudSession()
    let cleanup = session.packetCleanup
    var profile = own
    var busy = Set<String>()
    func start() {
        cleanup.start(account: account, own: own, store: store, api: api,
                      current: { profile == own }, busy: { busy.contains($0) })
    }
    func wait() async throws {
        for _ in 0..<500 where cleanup.running { try await Task.sleep(for: .milliseconds(10)) }
        precondition(!cleanup.running)
    }
    func packet(_ entries: [CleanupDisk.Entry], pending: Bool = false,
                attachment: Bool = false, fresh: Bool = false) throws -> String {
        let file = attachment ? OutgoingFile(name: "a.bin", mime: "application/octet-stream", bytes: Data([1])) : nil
        let event = ChatEvent(peer: peer.id, own: own, text: "Test", attachment: file?.reference)
        try store.queue(event, file: file?.bytes)
        if !pending {
            let applied = try store.acknowledgeDiskReceipts(peer: peer.id, ids: [event.id])
            precondition(applied)
        }
        let name = event.id + ".meta"
        disk.folders[root, default: []].append(.init(name: name, modified: fresh ? ISO8601DateFormatter().string(from: .now) : "2024-01-01T00:00:00Z"))
        disk.folders[root + "/" + name] = entries
        return root + "/" + name
    }

    disk.folders[root] = []
    precondition(cleanup.result == nil && disk.reads.isEmpty)
    start()
    try await wait()
    precondition(cleanup.result?.checked == 0 && cleanup.result?.moved == 0 && cleanup.result?.interruption == nil)
    precondition(disk.reads[root] == 1)

    let bytes = Data("complete packet".utf8)
    let digest = Invitation.digest(bytes)
    let marker = CleanupDisk.Entry(name: "done_1_" + digest)
    let part = CleanupDisk.Entry(name: "p000_" + bytes.base64URL)
    let corrupt = CleanupDisk.Entry(name: "g" + digest.prefix(12) + "_p000_YQ")
    let incomplete = try packet([part])
    let damaged = try packet([marker, corrupt])
    let valid = try packet([part, marker])
    let versions = try packet([part, marker, corrupt])
    let fresh = try packet([part], fresh: true)
    let queued = try packet([part], pending: true)
    let attachment = try packet([part], attachment: true)
    let active = try packet([part])
    busy.insert(String(active.split(separator: "/").last!.dropLast(5)))
    let changed = try packet([part])
    _ = try packet([part, .init(name: "other")])
    _ = try packet([part, .init(name: "p001_YQ", type: "file")])
    _ = try packet([part, .init(name: "p001_YQ", modified: nil)])
    _ = try packet([part, .init(name: "p001_YQ", modified: ISO8601DateFormatter().string(from: .now))])
    _ = try packet([])
    disk.folders[root]?.append(contentsOf: [
        .init(name: "00000000-0000-0000-0000-000000000000.meta"),
        .init(name: "ack-" + ChatEvent.identifier() + ".meta"),
        .init(name: "call-0-" + ChatEvent.identifier() + ".meta"),
        .init(name: ChatEvent.identifier() + ".meta"), .init(name: ChatEvent.identifier() + ".bin", type: "file")
    ])
    let history = try store.page(peer: peer.id)
    let rootReads = disk.reads[root, default: 0]
    var screen: DiskPacketCleanup? = session.packetCleanup
    disk.beforeRead = { path in
        if path == root {
            screen = nil
            start()
            await Task.yield()
        }
        if path == changed && disk.reads[path] == 2 { disk.folders[path]?.append(marker) }
    }
    start()
    start()
    precondition(screen?.running == true)
    try await wait()
    precondition(screen == nil)
    screen = session.packetCleanup
    precondition(screen?.result?.checked == 10 && screen?.result?.moved == 2 && screen?.result?.interruption == nil)
    precondition(disk.reads[root] == rootReads + 1 && Set(disk.moved) == [incomplete, damaged])
    precondition(disk.reads[valid] == 1 && disk.reads[versions] == 1 && disk.reads[changed] == 2)
    precondition([fresh, queued, attachment, active].allSatisfy { disk.reads[$0] == nil })
    let after = try store.page(peer: peer.id)
    precondition(history == after)
    print("PASS: packet cleanup pagination, session lifetime, single flight, age, integrity, mixed versions, exclusions and unchanged history.")

    disk.beforeRead = nil
    disk.moved = []
    disk.folders[root] = []
    let target = try packet([part])
    disk.incomplete = target
    start()
    try await wait()
    precondition(cleanup.result?.interruption != nil && disk.moved.isEmpty)
    disk.incomplete = nil
    disk.rejected = target
    start()
    try await wait()
    precondition(cleanup.result?.interruption != nil && disk.moved.isEmpty)
    disk.rejected = nil
    disk.beforeRead = { path in
        if path == target && disk.reads[path] == 4 { profile = "another profile" }
    }
    start()
    try await wait()
    precondition(cleanup.result?.checked == 1 && cleanup.result?.moved == 0 && cleanup.result?.interruption != nil)
    precondition(disk.moved.isEmpty)
    profile = own
    disk.beforeRead = { path in
        if path == target { cleanup.cancel() }
    }
    start()
    try await wait()
    precondition(cleanup.result?.interruption != nil && disk.moved.isEmpty)
    disk.beforeRead = nil
    disk.asynchronous = true
    disk.operationStatus = "failed"
    start()
    try await wait()
    precondition(cleanup.result?.moved == 0 && cleanup.result?.interruption != nil)
    disk.operationStatus = "success"
    start()
    try await wait()
    precondition(cleanup.result?.moved == 1 && cleanup.result?.interruption == nil)
    disk.moved = []
    disk.rejected = target
    disk.status = 404
    start()
    try await wait()
    precondition(cleanup.result?.checked == 0 && disk.moved.isEmpty)
    disk.rejected = nil
    disk.beforeRead = { path in
        if path == target { throw URLError(.timedOut) }
    }
    start()
    try await wait()
    precondition(cleanup.result?.interruption != nil && disk.moved.isEmpty)
    disk.beforeRead = nil
    disk.rejected = target
    disk.status = 429
    start()
    try await wait()
    precondition(cleanup.result?.interruption != nil && disk.moved.isEmpty)
    print("PASS: incomplete responses, denied access, profile change, cancellation, retry and asynchronous trash confirmation.")

    let document = OutgoingFile(name: "report.pdf", mime: "application/pdf",
                                bytes: Data(repeating: 3, count: 10 * 1024 * 1024))
    let message = ChatEvent(peer: peer.id, own: own, text: "", attachment: document.reference,
                            date: Date(timeIntervalSince1970: 1_700_000_000))
    try store.queue(message, file: document.bytes)
    let row = try store.directOutbox(peer: peer.id, includingAttachments: true).first { $0.eventID == message.id }!
    try store.uploaded(row, at: .now)
    let delivered = try store.acknowledgeDiskReceipts(peer: peer.id, ids: [message.id])
    precondition(delivered)
    let path = root + "/" + message.id + ".bin"
    disk.fileHashes[path] = String(repeating: "a", count: 64)
    disk.asynchronous = false
    disk.rejected = nil
    func checkFiles(_ confirmed: [LargeDiskCopy]? = nil) async throws {
        // Every manual pass gets its own API instance, as in CloudSession.
        let fileAPI = DiskAPI(token: account.token) { request in try await disk.request(request) }
        cleanup.checkFiles(account: account, own: own, store: store, api: fileAPI, confirmed: confirmed,
                           current: { profile == own }, busy: { busy.contains($0) })
        for _ in 0..<500 where cleanup.checkingFiles { try await Task.sleep(for: .milliseconds(10)) }
        precondition(!cleanup.checkingFiles)
    }
    try await checkFiles()
    precondition(cleanup.files.count == 1 && disk.moved.isEmpty, cleanup.fileResult)
    let offered = cleanup.files
    cleanup.dismissFiles()
    try await checkFiles(offered)
    precondition(disk.moved.isEmpty)
    try await checkFiles()
    disk.fileHashes[path] = String(repeating: "b", count: 64)
    try await checkFiles(cleanup.files)
    precondition(disk.moved.isEmpty)
    try await checkFiles()
    try await checkFiles(cleanup.files)
    precondition(disk.moved == [path])
    let saved = try store.attachment(eventID: message.id, usePreviewCache: false)
    precondition(saved == document.bytes && row.delivered && !row.pending)
    print("PASS: large standalone file confirmation, dismissal, changed remote copy and local preservation.")
}
