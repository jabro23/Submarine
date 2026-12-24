import CryptoKit
import AVFoundation
import CoreTransferable
import PhotosUI
import ImageIO
import SwiftUI
import UniformTypeIdentifiers

enum GIFLibrary {
    struct Entry: Identifiable {
        let id: String
        let date: Date
    }

    private static func root() throws -> URL {
        let support = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                  appropriateFor: nil, create: true)
        let directory = support.appendingPathComponent("GIFLibrary", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    fileprivate static func key() throws -> SymmetricKey {
        let bytes = try ProfileKey.loadOrCreate("gif-library-key-v1") {
            SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        }
        guard bytes.count == 32 else { throw MediaError.unavailable }
        return SymmetricKey(data: bytes)
    }

    static func entries() throws -> [Entry] {
        let urls = try FileManager.default.contentsOfDirectory(at: root(), includingPropertiesForKeys: [.creationDateKey])
        return urls.compactMap { url in
            let id = url.deletingPathExtension().lastPathComponent
            guard url.pathExtension == "gifbox", id.utf8.count == 64 else { return nil }
            let date = (try? url.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast
            return Entry(id: id, date: date)
        }.sorted { $0.date > $1.date }
    }

    static func save(_ bytes: Data) throws {
        guard bytes.count <= ChatEvent.maxAttachment, valid(bytes) else { throw MediaError.unavailable }
        let id = Invitation.digest(bytes)
        let url = try root().appendingPathComponent(id).appendingPathExtension("gifbox")
        if FileManager.default.fileExists(atPath: url.path) { return }
        guard let encrypted = try AES.GCM.seal(bytes, using: key(), authenticating: Data(id.utf8)).combined else {
            throw MediaError.unavailable
        }
        try encrypted.write(to: url, options: [.atomic, .completeFileProtection])
    }

    static func load(_ entry: Entry) throws -> Data {
        let url = try root().appendingPathComponent(entry.id).appendingPathExtension("gifbox")
        let bytes = try Data(contentsOf: url)
        guard bytes.count <= ChatEvent.maxAttachment + 28 else { throw MediaError.size }
        return try AES.GCM.open(.init(combined: bytes), using: key(), authenticating: Data(entry.id.utf8))
    }

    static func clearLibrary() throws {
        let folder = try root()
        for entry in try entries() where AttachmentArchiveRecord.validHash(entry.id) {
            try FileManager.default.removeItem(at: folder.appendingPathComponent(entry.id).appendingPathExtension("gifbox"))
        }
    }

    static func exportArchive() throws -> URL {
        let entries = try entries()
        guard entries.count <= 1024 else { throw MediaError.size }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let url = directory.appendingPathComponent("submarine-gif-library.zip")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        do {
            try Data().write(to: url, options: .completeFileProtection)
            let file = try FileHandle(forWritingTo: url)
            defer { try? file.close() }
            var zip = GIFLibraryZIP(file: file)
            try zip.append("submarine-gif-library-v1", bytes: Data(String(entries.count).utf8))
            var total = 0
            for entry in entries {
                try Task.checkCancellation()
                let bytes = try load(entry)
                total += bytes.count
                guard total <= 256 * 1024 * 1024 else { throw MediaError.size }
                guard valid(bytes), Invitation.digest(bytes) == entry.id else { throw MediaError.unavailable }
                try zip.append("gifs/\(entry.id).gif", bytes: bytes)
            }
            try zip.append("complete", bytes: Data())
            try zip.finish()
            return url
        } catch {
            try? FileManager.default.removeItem(at: directory)
            throw error
        }
    }

    static func valid(_ bytes: Data) -> Bool {
        guard bytes.starts(with: Data("GIF87a".utf8)) || bytes.starts(with: Data("GIF89a".utf8)),
              let source = CGImageSourceCreateWithData(bytes as CFData, nil), CGImageSourceGetCount(source) > 0 else {
            return false
        }
        guard let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int else { return false }
        return (1...8192).contains(width) && (1...8192).contains(height) && width * height <= 16_777_216
    }
}

// Android reads a ZIP archive with a count marker, digest-named GIF files, and a final marker.
private struct GIFLibraryZIP {
    let file: FileHandle
    private var directory = Data()
    private var count: UInt16 = 0

    init(file: FileHandle) { self.file = file }

    mutating func append(_ name: String, bytes: Data) throws {
        let filename = Data(name.utf8)
        let size = UInt32(bytes.count)
        let checksum = ~bytes.reduce(UInt32.max) { crc, byte in
            (crc >> 8) ^ Self.crcTable[Int((crc ^ UInt32(byte)) & 0xFF)]
        }
        let offset = UInt32(try file.offset())
        var metadata = Data()
        metadata.appendLE(UInt16(20))       // ZIP version needed
        metadata.appendLE(UInt16(0))        // Flags
        metadata.appendLE(UInt16(0))        // Stored without compression
        metadata.appendLE(UInt16(0))        // DOS time
        metadata.appendLE(UInt16(33))       // 1980-01-01
        metadata.appendLE(checksum)
        metadata.appendLE(size)
        metadata.appendLE(size)
        metadata.appendLE(UInt16(filename.count))
        metadata.appendLE(UInt16(0))        // Extra field length

        var local = Data()
        local.appendLE(UInt32(0x04034b50))
        local.append(metadata)
        local.append(filename)
        try file.write(contentsOf: local)
        try file.write(contentsOf: bytes)

        directory.appendLE(UInt32(0x02014b50))
        directory.appendLE(UInt16(20))       // Version made by
        directory.append(metadata)
        directory.appendLE(UInt16(0))        // Comment length
        directory.appendLE(UInt16(0))        // Disk number
        directory.appendLE(UInt16(0))        // Internal attributes
        directory.appendLE(UInt32(0))        // External attributes
        directory.appendLE(offset)
        directory.append(filename)
        count += 1
    }

    func finish() throws {
        let offset = UInt32(try file.offset())
        try file.write(contentsOf: directory)
        var end = Data()
        end.appendLE(UInt32(0x06054b50))
        end.appendLE(UInt16(0))
        end.appendLE(UInt16(0))
        end.appendLE(count)
        end.appendLE(count)
        end.appendLE(UInt32(directory.count))
        end.appendLE(offset)
        end.appendLE(UInt16(0))
        try file.write(contentsOf: end)
    }

    private static let crcTable: [UInt32] = (0..<256).map { index in
        (0..<8).reduce(UInt32(index)) { crc, _ in
            (crc >> 1) ^ ((crc & 1 == 1) ? 0xedb88320 : 0)
        }
    }
}

private extension Data {
    mutating func appendLE<T: FixedWidthInteger>(_ value: T) {
        Swift.withUnsafeBytes(of: value.littleEndian) { append(contentsOf: $0) }
    }
}

private enum InlineGIFPlayback {
    static func passes(_ data: Data) -> Int {
        data.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
            guard bytes.count >= 13 else { return 1 }
            func tableSize(_ flags: UInt8) -> Int {
                flags & 0x80 == 0 ? 0 : 3 * (2 << Int(flags & 7))
            }
            func skipBlocks(at start: Int) -> Int {
                var cursor = start
                while cursor < bytes.count {
                    let count = Int(bytes[cursor])
                    cursor += 1
                    if count == 0 { return cursor }
                    guard count <= bytes.count - cursor else { break }
                    cursor += count
                }
                return bytes.count
            }

            var cursor = 13 + tableSize(bytes[10])
            var duration = 0
            var delay = 0
            while cursor < bytes.count {
                let kind = bytes[cursor]
                cursor += 1
                switch kind {
                case 0x21:
                    guard cursor < bytes.count else { return 1 }
                    let label = bytes[cursor]
                    cursor += 1
                    if label == 0xf9, bytes.count - cursor >= 6, bytes[cursor] == 4 {
                        delay = Int(bytes[cursor + 2]) | (Int(bytes[cursor + 3]) << 8)
                    } else if label == 0x01 {
                        delay = 0
                    }
                    cursor = skipBlocks(at: cursor)
                case 0x2c:
                    guard bytes.count - cursor >= 9 else { return 1 }
                    let image = cursor + 9 + tableSize(bytes[cursor + 8])
                    guard image < bytes.count else { return 1 }
                    cursor = skipBlocks(at: image + 1)
                    duration += delay >= 2 ? delay : 10
                    if duration >= 500 { return 1 }
                    delay = 0
                case 0x3b:
                    return 3
                default:
                    return 1
                }
            }
            return 1
        }
    }
}

private actor GIFFrameDecoder {
    private let source: CGImageSource
    let inlinePasses: Int

    init?(_ bytes: Data, limitPlayback: Bool) {
        guard GIFLibrary.valid(bytes), let source = CGImageSourceCreateWithData(bytes as CFData, nil) else { return nil }
        self.source = source
        inlinePasses = limitPlayback ? InlineGIFPlayback.passes(bytes) : 1
    }

    var frameCount: Int { CGImageSourceGetCount(source) }

    func frame(at index: Int, maximumSize: Int, readDelay: Bool) -> (CGImage?, Double) {
        guard !Task.isCancelled else { return (nil, 0.1) }
        let image = CGImageSourceCreateThumbnailAtIndex(source, index, [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: maximumSize
        ] as CFDictionary)
        guard readDelay else { return (image, 0.1) }
        let properties = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any]
        let gif = properties?[kCGImagePropertyGIFDictionary] as? [CFString: Any]
        let delay = (gif?[kCGImagePropertyGIFUnclampedDelayTime] as? Double)
            ?? (gif?[kCGImagePropertyGIFDelayTime] as? Double) ?? 0.1
        return (image, delay.isFinite && delay >= 0.02 ? min(10, delay) : 0.1)
    }
}

struct GIFPlayer: View {
    private let bytes: Data
    private let animated: Bool
    private let paused: Bool
    private let loop: Bool
    private let restart: Int
    private let cornerRadius: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var frame: UIImage?
    @State private var progress: Progress?

    init(bytes: Data, animated: Bool = true, paused: Bool = false, loop: Bool = true, restart: Int = 0, cornerRadius: CGFloat = 0) {
        self.bytes = bytes
        self.animated = animated
        self.paused = paused
        self.loop = loop
        self.restart = restart
        self.cornerRadius = cornerRadius
    }

    private struct Playback: Equatable {
        let bytes: Data
        let animated: Bool
        let restart: Int
        let loop: Bool
    }

    private struct PlaybackTask: Equatable {
        let playback: Playback
        let paused: Bool
    }

    private struct Progress {
        let playback: Playback
        var index = 0
        var passes: Int
    }

    var body: some View {
        let playback = Playback(bytes: bytes, animated: animated, restart: restart, loop: loop)
        Group {
            if let frame {
                Image(uiImage: frame).resizable().scaledToFit()
                    .clipShape(RoundedRectangle(cornerRadius: cornerRadius))
            }
            else { Image(systemName: "photo").foregroundStyle(.secondary) }
        }
        .task(id: PlaybackTask(playback: playback, paused: paused)) {
            if (!animated || paused), frame != nil { return }
            let previous = progress.flatMap { $0.playback == playback ? $0 : nil }
            if previous?.passes == 0 { return }
            let data = bytes
            let limitPlayback = animated && !loop && !reduceMotion
            let opening = Task.detached(priority: .utility) { GIFFrameDecoder(data, limitPlayback: limitPlayback) }
            let decoder = await withTaskCancellationHandler(operation: { await opening.value }, onCancel: { opening.cancel() })
            guard let decoder, !Task.isCancelled else { return }
            let count = await decoder.frameCount
            let moving = animated && !paused && !reduceMotion && count > 1
            var position = previous ?? Progress(playback: playback, passes: decoder.inlinePasses)
            repeat {
                let (image, delay) = await decoder.frame(at: position.index, maximumSize: moving ? 700 : 126, readDelay: moving)
                guard !Task.isCancelled else { return }
                if let image { frame = UIImage(cgImage: image) }
                if !moving { return }
                progress = position
                do { try await Task.sleep(for: .seconds(delay)) }
                catch { return }
                position.index += 1
                if position.index == count {
                    position.index = 0
                    if !loop {
                        position.passes -= 1
                        if position.passes == 0 {
                            progress = position
                            return
                        }
                    }
                }
            } while !Task.isCancelled
        }
    }
}

@MainActor
private enum GIFPlaybackVisits {
    private static var recent: [String] = []

    static func start(_ id: String) -> Bool {
        guard !recent.contains(id) else { return false }
        if recent.count == 512 { recent.removeFirst() }
        recent.append(id)
        return true
    }
}

struct ChatGIF: View {
    let id: String
    let digest: String
    let revision: Int
    let mayAnimate: Bool
    var scrolling = false
    let load: () async throws -> Data?

    @Environment(\.scenePhase) private var phase
    @AppStorage("pauseGIFWhileScrolling") private var pauseGIFWhileScrolling = false
    @AppStorage("loopHistoryMedia") private var loopHistoryMedia = true
    @Environment(\.preparesConversationMedia) private var preparesMedia
    @State private var bytes: Data?
    @State private var attempt = 0
    @State private var replay = 0
    @State private var visible = false
    @State private var wantsPlayback = false
    @State private var failed = false

    private struct Load: Equatable {
        let revision: Int
        let attempt: Int
        let preparesMedia: Bool
    }

    var body: some View {
        let allowed = mayAnimate && phase == .active
        let canStart = visible && allowed && bytes != nil
        Button {
            if bytes == nil { attempt += 1 }
            else if allowed { wantsPlayback = true; replay += 1 }
        } label: {
            Group {
                if let bytes {
                    GIFPlayer(bytes: bytes, animated: canStart && wantsPlayback, paused: pauseGIFWhileScrolling && scrolling,
                              loop: loopHistoryMedia, restart: replay, cornerRadius: 14)
                        .transition(.opacity)
                } else if failed {
                    VStack(spacing: 5) {
                        Image(systemName: "arrow.clockwise")
                        Text("Не удалось загрузить GIF").font(.caption2).multilineTextAlignment(.center)
                        Text("Повторить").font(.caption2.weight(.semibold))
                    }.foregroundStyle(.secondary).padding(10)
                } else {
                    ProgressView()
                }
            }
            .frame(width: 174, height: 146)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(failed ? "Повторить загрузку GIF" : "Воспроизвести GIF")
        .onConversationMediaVisibility(0.55) { visible = $0 }
        .onChange(of: canStart) {
            if canStart && (loopHistoryMedia || GIFPlaybackVisits.start(id)) { wantsPlayback = true; replay += 1 }
            else if !visible { wantsPlayback = false }
        }
        .onDisappear { wantsPlayback = false }
        .task(id: Load(revision: revision, attempt: attempt, preparesMedia: preparesMedia && visible)) {
            guard visible, (preparesMedia || attempt > 0), bytes == nil else { return }
            let key = digest
            let cached = await Task.detached(priority: .utility) { MediaPreviewCache.cachedGIF(key) }.value
            guard !Task.isCancelled else { return }
            let data: Data?
            if let cached { data = cached }
            else { data = try? await load() }
            guard !Task.isCancelled else { return }
            if let data, GIFLibrary.valid(data) {
                if cached == nil {
                    Task.detached(priority: .utility) { try? MediaPreviewCache.cacheGIF(data, digest: key) }
                }
                withAnimation(.easeOut(duration: 0.2)) { bytes = data }
                failed = false
            } else { failed = true }
        }
    }
}

struct GIFGrid: View {
    let pick: (Data) -> Void
    @State private var entries: [GIFLibrary.Entry] = []

    var body: some View {
        ScrollView {
            if entries.isEmpty {
                Text("Добавьте GIF или сохраните её из чата.")
                    .font(.footnote).foregroundStyle(.secondary)
                    .padding(12)
            } else {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 68))], spacing: 6) {
                    ForEach(entries) { entry in
                        GIFTile(entry: entry, pick: pick)
                    }
                }
            }
        }
        .onAppear { entries = (try? GIFLibrary.entries()) ?? [] }
    }
}

struct GIFLibraryAdditionButton: View {
    let onChange: () -> Void
    @State private var importing = false
    @State private var creating = false
    @State private var processing = false
    @State private var issue: String?
    private var colors = OceanColors()

    init(onChange: @escaping () -> Void) { self.onChange = onChange }

    var body: some View {
        Menu {
            Button("Выбрать готовую GIF", systemImage: "photo.on.rectangle") { importing = true }
            Button("Создать из видео", systemImage: "film.stack") { creating = true }
        } label: {
            Group {
                if processing { ProgressView("Добавляем GIF…") }
                else { Label("Добавить GIF", systemImage: "plus") }
            }
            .font(.subheadline.weight(.semibold))
            .frame(maxWidth: .infinity, minHeight: 40)
            .foregroundStyle(colors.foreground)
            .background(colors.raised, in: RoundedRectangle(cornerRadius: 11))
            .contentShape(Rectangle())
        }
        .disabled(processing)
        .fileImporter(isPresented: $importing, allowedContentTypes: [.gif], allowsMultipleSelection: true) { response in
            guard case .success(let urls) = response else {
                if case .failure(let error) = response { issue = error.localizedDescription }
                return
            }
            processing = true
            Task {
                defer { processing = false; onChange() }
                do {
                    try await Task.detached(priority: .utility) {
                        for url in urls {
                            let access = url.startAccessingSecurityScopedResource()
                            defer { if access { url.stopAccessingSecurityScopedResource() } }
                            try GIFLibrary.save(MediaFile.read(url))
                        }
                    }.value
                } catch { issue = error.localizedDescription }
            }
        }
        .sheet(isPresented: $creating) {
            GIFCreationSheet(onSaved: onChange)
        }
        .alert("Не удалось добавить GIF", isPresented: Binding(get: { issue != nil }, set: { if !$0 { issue = nil } })) {
            Button("Закрыть", role: .cancel) { issue = nil }
        } message: { Text(issue ?? "") }
    }
}

private struct GIFCreationSheet: View {
    let onSaved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var issue: String?

    init(onSaved: @escaping () -> Void) { self.onSaved = onSaved }

    var body: some View {
        NavigationStack {
            VideoGIFCreator { bytes in
                do {
                    try GIFLibrary.save(bytes)
                    onSaved()
                    dismiss()
                } catch { issue = error.localizedDescription }
            }
            .navigationTitle("Создать GIF")
            .navigationBarTitleDisplayMode(.inline)
            .modifier(SettingsBackButton(close: { dismiss() }))
            .alert("Не удалось сохранить GIF", isPresented: Binding(get: { issue != nil }, set: { if !$0 { issue = nil } })) {
                Button("Закрыть", role: .cancel) { issue = nil }
            } message: { Text(issue ?? "") }
        }
    }
}

private struct GIFTile: View {
    let entry: GIFLibrary.Entry
    let pick: (Data) -> Void
    @State private var bytes: Data?

    var body: some View {
        Button {
            if let bytes { pick(bytes) }
        } label: {
            Group {
                if let bytes { GIFPlayer(bytes: bytes, animated: false) }
                else { ProgressView() }
            }
            .frame(width: 65, height: 65)
            .background(.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 9))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Выбрать GIF")
        .task {
            bytes = await Task.detached(priority: .utility) { try? GIFLibrary.load(entry) }.value
        }
    }
}

struct GIFDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.gif] }
    let bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws {
        guard let bytes = configuration.file.regularFileContents, GIFLibrary.valid(bytes) else { throw MediaError.unavailable }
        self.bytes = bytes
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

final class OpenedAttachment: Identifiable, Sendable {
    let url: URL
    let isTemporary: Bool

    init(url: URL, isTemporary: Bool) {
        self.url = url
        self.isTemporary = isTemporary
    }

    deinit {
        if isTemporary { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
    }
}

enum MediaPreviewCache {
    static let decryptedAttachmentsKey = "keepDecryptedAttachmentPreviews"
    private static let sessionID = UUID().uuidString
    private static var checkedStorageAtLaunch = false

    static var keepsDecryptedAttachments: Bool { UserDefaults.standard.bool(forKey: decryptedAttachmentsKey) }

    static func root() throws -> URL {
        let location = try FileManager.default.url(for: .cachesDirectory, in: .userDomainMask,
                                                   appropriateFor: nil, create: true)
        let directory = location.appendingPathComponent("SubmarinePreviews", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    private static var temporaryRoot: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("SubmarineOpenedAttachments", isDirectory: true)
    }

    private static func fileName(_ ref: ChatEvent.AttachmentReference) -> String {
        let name = ref.name.components(separatedBy: CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/\\:")))
            .filter { !$0.isEmpty }.joined(separator: "_")
        return ["", ".", "..", ".video-poster.jpg"].contains(name) ? "Вложение" : name
    }

    private static func cacheLocation(_ ref: ChatEvent.AttachmentReference) throws -> URL {
        let key = Invitation.digest(Data("\(ref.id):\(ref.sha256)".utf8))
        return try root().appendingPathComponent(key, isDirectory: true).appendingPathComponent(fileName(ref))
    }

    static func cachedAttachmentURL(_ ref: ChatEvent.AttachmentReference) -> URL? {
        lock.withLock {
            guard keepsDecryptedAttachments, let url = try? cacheLocation(ref),
                  (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) == ref.size else { return nil }
            try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: url.deletingLastPathComponent().path)
            return url
        }
    }

    private static func saveDecrypted(_ bytes: Data, for ref: ChatEvent.AttachmentReference) throws -> URL? {
        try lock.withLock {
            guard keepsDecryptedAttachments else { return nil }
            let url = try cacheLocation(ref)
            let directory = url.deletingLastPathComponent()
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try bytes.write(to: url, options: [.atomic, .completeFileProtection])
            return url
        }
    }

    static func attachmentBytes(_ ref: ChatEvent.AttachmentReference, load: () throws -> Data?) throws -> Data? {
        if let url = cachedAttachmentURL(ref), let bytes = try? Data(contentsOf: url),
           bytes.count == ref.size, Invitation.digest(bytes) == ref.sha256 { return bytes }
        let bytes = try load()
        if let bytes {
            guard bytes.count == ref.size, Invitation.digest(bytes) == ref.sha256 else { throw MediaError.unavailable }
            _ = try? saveDecrypted(bytes, for: ref)
        }
        return bytes
    }

    static func materialize(_ ref: ChatEvent.AttachmentReference, load: () throws -> Data?) throws -> OpenedAttachment {
        if let url = cachedAttachmentURL(ref), let bytes = try? Data(contentsOf: url),
           Invitation.digest(bytes) == ref.sha256 { return OpenedAttachment(url: url, isTemporary: false) }
        guard let bytes = try load(), bytes.count == ref.size, Invitation.digest(bytes) == ref.sha256 else { throw MediaError.unavailable }
        if let url = try? saveDecrypted(bytes, for: ref) {
            return OpenedAttachment(url: url, isTemporary: false)
        }
        let directory = temporaryRoot.appendingPathComponent(sessionID, isDirectory: true)
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appendingPathComponent(fileName(ref))
        do { try bytes.write(to: url, options: [.atomic, .completeFileProtection]) }
        catch {
            try? FileManager.default.removeItem(at: directory)
            throw error
        }
        return OpenedAttachment(url: url, isTemporary: true)
    }

    static func materializePreview(_ ref: ChatEvent.AttachmentReference,
                                   load: () async throws -> Data?) async throws -> OpenedAttachment {
        if let url = cachedAttachmentURL(ref), let bytes = try? Data(contentsOf: url),
           Invitation.digest(bytes) == ref.sha256 { return OpenedAttachment(url: url, isTemporary: false) }
        guard let bytes = try await load() else { throw MediaError.unavailable }
        try Task.checkCancellation()
        let write = Task.detached(priority: .utility) {
            try Task.checkCancellation()
            return try materialize(ref) { bytes }
        }
        return try await withTaskCancellationHandler(operation: { try await write.value }, onCancel: { write.cancel() })
    }

    static var retentionHours: Int {
        UserDefaults.standard.object(forKey: "previewCacheHours") as? Int ?? 168
    }

    private static let keepGIFsKey = "keepGIFsDuringScheduledCleanup"
    private static let lastCleanupKey = "lastScheduledMediaCleanup"
    private static let lock = NSLock()

    private static func gifDirectory() throws -> URL {
        try root().appendingPathComponent("GIF", isDirectory: true)
    }

    static func cachedGIF(_ digest: String) -> Data? {
        lock.withLock {
            guard validDigest(digest), let directory = try? gifDirectory() else { return nil }
            let url = directory.appendingPathComponent(digest)
            guard let box = try? Data(contentsOf: url), box.count <= ChatEvent.maxAttachment + 28,
                  let bytes = try? AES.GCM.open(.init(combined: box), using: GIFLibrary.key(),
                                               authenticating: Data("cache:\(digest)".utf8)) else { return nil }
            try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: url.path)
            return bytes
        }
    }

    static func cacheGIF(_ bytes: Data, digest: String) throws {
        guard validDigest(digest), bytes.count <= ChatEvent.maxAttachment,
              Invitation.digest(bytes) == digest else { return }
        try lock.withLock {
            let directory = try gifDirectory()
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let url = directory.appendingPathComponent(digest)
            guard let box = try AES.GCM.seal(bytes, using: GIFLibrary.key(),
                                            authenticating: Data("cache:\(digest)".utf8)).combined else { return }
            try box.write(to: url, options: [.atomic, .completeFileProtection])
        }
    }

    private static func validDigest(_ digest: String) -> Bool {
        digest.utf8.count == 64 && digest.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func pruneIfDue(force: Bool = false) throws {
        try lock.withLock {
            let defaults = UserDefaults.standard
            if !checkedStorageAtLaunch {
                let files = FileManager.default
                if files.fileExists(atPath: temporaryRoot.path) {
                    for directory in try files.contentsOfDirectory(at: temporaryRoot, includingPropertiesForKeys: nil)
                    where directory.lastPathComponent != sessionID {
                        try files.removeItem(at: directory)
                    }
                }
                if !keepsDecryptedAttachments { try clearPreviewDirectories() }
                checkedStorageAtLaunch = true
            }
            let hours = retentionHours
            guard hours > 0 else { return }
            let now = Date()
            let last = defaults.object(forKey: lastCleanupKey) as? Date ?? .distantPast
            guard force || now.timeIntervalSince(last) >= 3600 || now < last else { return }
            let cutoff = now.addingTimeInterval(-Double(hours) * 3600)
            let keepGIFs = defaults.object(forKey: keepGIFsKey) as? Bool ?? true
            let keys: Set<URLResourceKey> = [.contentModificationDateKey]
            let directory = try root()
            let gifs = try gifDirectory()
            let files = FileManager.default
            var candidates = try files.contentsOfDirectory(at: directory, includingPropertiesForKeys: Array(keys))
                .filter { $0.lastPathComponent != gifs.lastPathComponent }
            if !keepGIFs && files.fileExists(atPath: gifs.path) {
                candidates += try files.contentsOfDirectory(at: gifs, includingPropertiesForKeys: Array(keys))
            }
            for child in candidates {
                guard !Task.isCancelled else { return }
                if let time = try? child.resourceValues(forKeys: keys).contentModificationDate, time < cutoff {
                    try files.removeItem(at: child)
                }
            }
            defaults.set(now, forKey: lastCleanupKey)
        }
    }

    static func clear(keepGIFs: Bool = true) throws {
        try lock.withLock {
            try clearPreviewDirectories()
            if !keepGIFs {
                let directory = try gifDirectory()
                if FileManager.default.fileExists(atPath: directory.path) { try FileManager.default.removeItem(at: directory) }
                try GIFLibrary.clearLibrary()
            }
        }
    }

    static func temporaryBytes() -> Int64 {
        lock.withLock {
            guard let directory = try? root(), let enumerator = FileManager.default.enumerator(at: directory,
                      includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey]) else { return 0 }
            var bytes: Int64 = 0
            for case let file as URL in enumerator {
                if let info = try? file.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]), info.isRegularFile == true {
                    bytes += Int64(info.fileSize ?? 0)
                }
            }
            return bytes
        }
    }

    static func discardDecryptedCopiesIfDisabled() throws {
        try lock.withLock {
            if !keepsDecryptedAttachments { try clearPreviewDirectories() }
        }
    }

    private static func clearPreviewDirectories() throws {
        let gifs = try gifDirectory().lastPathComponent
        for child in try FileManager.default.contentsOfDirectory(at: root(), includingPropertiesForKeys: nil)
        where child.lastPathComponent != gifs {
            try FileManager.default.removeItem(at: child)
        }
    }

}

struct MediaStorageSettings: View {
    let openDisk: () -> Void
    @AppStorage("previewCacheHours") private var hours = 168
    @AppStorage("saveGIFInLibrary") private var saveGIFInLibrary = true
    @AppStorage("keepGIFsDuringScheduledCleanup") private var keepGIFs = true
    @AppStorage(AttachmentVaultCoordinator.automaticKey) private var autoOriginals = false
    @AppStorage(AttachmentVaultCoordinator.limitKey) private var originalLimit = AttachmentVaultCoordinator.defaultOriginalLimitMiB
    @AppStorage(AttachmentVaultCoordinator.archiveAgeKey) private var archiveHours = AttachmentVaultCoordinator.defaultArchiveRetentionHours
    @AppStorage(UnusedAttachmentCleanupPolicy.enabledKey) private var autoUnused = true
    @AppStorage(UnusedAttachmentCleanupPolicy.ageKey) private var unusedDays = UnusedAttachmentCleanupPolicy.defaultAgeDays
    @AppStorage(UnusedAttachmentCleanupPolicy.phoneLimitKey) private var phoneLimit = 0
    @AppStorage(UnusedAttachmentCleanupPolicy.diskLimitKey) private var diskLimit = 0
    @AppStorage(PhoneStorageCleanupThreshold.key) private var phoneFree = PhoneStorageCleanupThreshold.current()
    @AppStorage(UnusedAttachmentCleanupPolicy.diskFreeKey) private var diskFree = UnusedAttachmentCleanupPolicy.defaultDiskFreeMiB
    @AppStorage(EmergencyAttachmentCleanupPolicy.enabledKey) private var emergencyCleanup = true
    @ObservedObject private var vault = AttachmentVaultCoordinator.shared
    @State private var temporaryBytes: Int64 = 0
    @State private var manualKeepGIFs = true
    @State private var importing = false
    @State private var creatingGIF = false
    @State private var clearing = false
    @State private var archiveOriginals = false
    @State private var message = ""
    @State private var count = 0
    @State private var refreshKey = UUID()
    @State private var preview: Data?
    @State private var exportPreview = false
    @State private var exporting = false
    @State private var archive: URL?
    @State private var pickArchiveDestination = false

    var body: some View {
        settingsForm
        .fileImporter(isPresented: $importing, allowedContentTypes: [.gif], allowsMultipleSelection: true) { response in
            do {
                for url in try response.get() {
                    let access = url.startAccessingSecurityScopedResource()
                    defer { if access { url.stopAccessingSecurityScopedResource() } }
                    try GIFLibrary.save(MediaFile.read(url))
                }
                message = "GIF добавлены"
            } catch { message = error.localizedDescription }
            refresh()
        }
        .sheet(isPresented: $clearing) {
            AttachmentCleanupSheet(keepGIFs: $manualKeepGIFs, archiveOriginals: archiveOriginals) {
                clearing = false
                if archiveOriginals { vault.requestCleanup(keepGIFs: manualKeepGIFs) }
                else { vault.requestUnusedCleanup(keepGIFs: manualKeepGIFs) }
                temporaryBytes = MediaPreviewCache.temporaryBytes()
                refresh()
            }
        }
        .sheet(isPresented: Binding(get: { preview != nil }, set: { if !$0 { preview = nil } })) {
            if let preview {
                NavigationStack {
                    GIFPlayer(bytes: preview).padding(20)
                        .navigationTitle("GIF").navigationBarTitleDisplayMode(.inline)
                        .toolbar {
                            ToolbarItem(placement: .cancellationAction) { Button("Готово") { self.preview = nil } }
                            ToolbarItem(placement: .primaryAction) {
                                Button("Экспортировать GIF", systemImage: "square.and.arrow.up") { exportPreview = true }
                            }
                        }
                }
                .fileExporter(isPresented: $exportPreview, document: GIFDocument(preview), contentType: .gif,
                              defaultFilename: "Submarine.gif") { result in
                    if case .failure(let error) = result { message = error.localizedDescription }
                }
            }
        }
        .sheet(isPresented: $creatingGIF, onDismiss: refresh) {
            GIFCreationSheet { message = "GIF добавлена" }
        }
        .sheet(isPresented: $pickArchiveDestination, onDismiss: removeArchive) {
            if let archive { MediaExportDestination(url: archive) { pickArchiveDestination = false } }
        }
        .onChange(of: hours) { updateCleanup() }
        .onChange(of: keepGIFs) { updateCleanup() }
        .onChange(of: archivePreferences) { vault.preferencesChanged() }
        .onChange(of: unusedPreferences) { vault.preferencesChanged() }
        .onChange(of: emergencyPreferences) { vault.preferencesChanged() }
        .onChange(of: vault.running) { if !vault.running { temporaryBytes = MediaPreviewCache.temporaryBytes(); refresh() } }
        .animation(.easeInOut(duration: 0.25), value: vault.running)
        .animation(.easeInOut(duration: 0.25), value: vault.manualPending)
        .animation(.easeInOut(duration: 0.25), value: vault.unusedPending)
        .animation(.easeInOut(duration: 0.25), value: autoOriginals)
        .animation(.easeInOut(duration: 0.25), value: autoUnused)
        .animation(.easeInOut(duration: 0.25), value: emergencyCleanup)
        .onAppear { refresh(); vault.refreshUsage(); temporaryBytes = MediaPreviewCache.temporaryBytes() }
    }

    private var settingsForm: some View {
        OceanSettingsForm {
            overviewSection
            autoCleanupSection
            limitsSections
            emergencySection
            cacheSection
            archiveSection
            manualCleanupSection
            gifSections
        }
    }

    private struct ArchivePreferences: Equatable {
        let enabled: Bool
        let limit: Int
        let hours: Int
        let minimumFree: Int
    }

    private var archivePreferences: ArchivePreferences {
        .init(enabled: autoOriginals, limit: originalLimit, hours: archiveHours, minimumFree: phoneFree)
    }

    private var unusedPreferences: UnusedAttachmentCleanupPolicy {
        .init(enabled: autoUnused, ageDays: unusedDays, phoneLimitMiB: phoneLimit,
              diskLimitMiB: diskLimit, phoneFreeMiB: phoneFree, diskFreeMiB: diskFree)
    }

    private var emergencyPreferences: EmergencyAttachmentCleanupPolicy {
        .init(enabled: emergencyCleanup, reserveMiB: phoneFree)
    }

    @ViewBuilder private var overviewSection: some View {
        Section("Занятое место") {
            storageRow("Кэш", detail: "Временные копии для быстрого просмотра", bytes: temporaryBytes, icon: "bolt.horizontal.circle")
            storageRow("Оригиналы вложений на устройстве", detail: "Вложения, сохранённые в Submarine", bytes: vault.localBytes, icon: "iphone")
            storageRow("Архив вложений", detail: "Зашифрованные копии на Яндекс Диске", bytes: vault.archivedBytes, icon: "icloud")
            Button("Проверить место на Яндекс Диске", systemImage: "externaldrive", action: openDisk)
        }
    }

    @ViewBuilder private var manualCleanupSection: some View {
        Section {
            Button("Очистить ненужные данные сейчас", systemImage: "trash") {
                manualKeepGIFs = true
                archiveOriginals = false
                clearing = true
            }
            .disabled(vault.running || vault.manualPending || vault.unusedPending)
            if vault.unusedPending {
                if vault.running { ProgressView("Проверяем ненужные вложения") }
                if !vault.unusedStatus.isEmpty { Text(vault.unusedStatus).font(.footnote).foregroundStyle(.secondary) }
                Button("Отменить очистку", role: .destructive) { vault.cancelCleanup() }
                    .buttonStyle(.bordered)
            } else if !vault.unusedStatus.isEmpty { Text(vault.unusedStatus).font(.footnote).foregroundStyle(.secondary) }
        } header: {
            Text("Ручное обслуживание")
        } footer: {
            Text("Запускает внеплановую проверку кэша и ненужных вложений на телефоне и Яндекс Диске. Вложения действующих переписок сохраняются. Удаление выполняется после 7 дней без ссылок в истории.")
        }
    }

    @ViewBuilder private var emergencySection: some View {
        Section {
            Toggle("Разрешать освобождение при нехватке места", isOn: $emergencyCleanup)
            if vault.emergencyQueued > 0 {
                LabeledContent("В очереди на удаление с Диска", value: String(vault.emergencyQueued))
            }
            if !vault.emergencyStatus.isEmpty { Text(vault.emergencyStatus).font(.footnote).foregroundStyle(.secondary) }
        } header: {
            Text("Аварийное освобождение памяти")
        } footer: {
            Text("Сначала освобождаются кэш и ненужные вложения. Если места всё ещё недостаточно для записи нового сообщения, могут удаляться самые старые прочитанные сообщения с вложениями. Непрочитанные, закреплённые, избранные, сохранённые и ожидающие доставки файлы защищены. Удаление старых копий с Диска выполняется после приёма новых сообщений.")
        }
    }

    @ViewBuilder private var autoCleanupSection: some View {
        Section {
            Toggle("Автоматически удалять оригиналы вложений", isOn: $autoUnused)
            if autoUnused {
                Picker("Срок хранения", selection: $unusedDays) {
                    Text("7 дней").tag(7)
                    Text("14 дней").tag(14)
                    Text("30 дней").tag(30)
                    Text("60 дней").tag(60)
                    Text("90 дней").tag(90)
                    Text("Только по лимитам").tag(0)
                }
                .pickerStyle(.menu)
                if !vault.unusedAutoStatus.isEmpty { Text(vault.unusedAutoStatus).font(.footnote).foregroundStyle(.secondary) }
            }
        } header: {
            Text("Оригиналы вложений")
        } footer: {
            Text("Срок отсчитывается с момента удаления сообщения или исчезновения последней ссылки на файл. По достижении лимита можно освободить место раньше, после защитного периода 7 дней. Файлы в действующих чатах сохраняются.")
        }
    }

    @ViewBuilder private var limitsSections: some View {
        if autoUnused || emergencyCleanup || autoOriginals {
            Section {
                if autoUnused { storageLimitPicker("Лимит оригиналов вложений", selection: $phoneLimit) }
                freeSpacePicker("Минимум свободно", selection: $phoneFree)
            } header: {
                Text("Место на телефоне")
            } footer: {
                Text("Лимит учитывает все оригиналы на устройстве. Минимум свободного места используется при очистке и переносе оригиналов, если они включены. Аварийная защита помогает при фактической нехватке места, даже если минимум не задан.")
            }
        }
        if autoUnused {
            Section {
                storageLimitPicker("Лимит вложений и обмена", selection: $diskLimit)
                freeSpacePicker("Минимум свободно", selection: $diskFree)
            } header: {
                Text("Лимиты на Яндекс Диске")
            } footer: {
                Text("Лимит учитывает папку обмена Submarine и известный приватный архив. Проверка свободного места требует разрешения Яндекс Диска. При любом из условий удаляются только доступные для очистки копии.")
            }
        }
    }

    @ViewBuilder private var cacheSection: some View {
        Section {
            Picker("Хранить кэш", selection: $hours) {
                Text("1 час").tag(1)
                Text("1 день").tag(24)
                Text("7 дней").tag(168)
                Text("30 дней").tag(720)
                Text("Бессрочно").tag(0)
            }
            .pickerStyle(.menu)
            Toggle("Сохранять кэш GIF при автоочистке", isOn: $keepGIFs)
                .disabled(hours == 0)
        } header: {
            Text("Временный кэш")
        } footer: {
            Text("Автоматическая очистка удаляет только временные копии. Оригиналы сообщений остаются доступны.")
        }
    }

    @ViewBuilder private var archiveSection: some View {
        Section {
            Toggle("Автоматически переносить оригиналы", isOn: $autoOriginals)
            if autoOriginals {
                Picker("Лимит оригиналов на устройстве", selection: $originalLimit) {
                    ForEach([128, 512, 1024, 2048, 0], id: \.self) { size in
                        Text(size == 0 ? "Без ограничения" : "\(size) МиБ").tag(size)
                    }
                }
                .pickerStyle(.menu)
                Picker("Переносить после", selection: $archiveHours) {
                    Text("1 час без просмотра").tag(1)
                    Text("1 день без просмотра").tag(24)
                    Text("7 дней без просмотра").tag(168)
                    Text("30 дней без просмотра").tag(720)
                    Text("Только по лимитам").tag(0)
                }
                .pickerStyle(.menu)
            }
            Button("Перенести оригиналы сейчас", systemImage: "icloud.and.arrow.up") {
                manualKeepGIFs = true
                archiveOriginals = true
                clearing = true
            }
            .disabled(vault.running || vault.manualPending || vault.unusedPending)
            if vault.manualPending {
                if vault.running && vault.total > 0 {
                    ProgressView(value: Double(vault.processed), total: Double(max(vault.total, vault.processed)))
                }
                Button("Отменить архивирование", role: .destructive) { vault.cancelCleanup() }.buttonStyle(.bordered)
            }
            if (autoOriginals || vault.manualPending), !vault.status.isEmpty {
                Text(vault.status).font(.footnote).foregroundStyle(.secondary)
            }
        } header: {
            Text("Архивирование в облако (по желанию)")
        } footer: {
            Text("Файлы из прямого обмена могут отсутствовать в облаке, а входящие вложения лежат на Диске отправителя. Свой проверенный архив позволяет восстановить такие файлы после удаления с телефона. Он занимает место на вашем Диске. Для обычной очистки включать эту функцию не требуется.")
        }
    }

    @ViewBuilder private var gifSections: some View {
        SettingsChoices("Сохранять GIF", selection: $saveGIFInLibrary) {
            Text("В библиотеку GIF").tag(true)
            Text("В «Файлы»").tag(false)
        }
        Section("Библиотека GIF") {
            LabeledContent("В библиотеке", value: String(count))
            Button("Импортировать GIF", systemImage: "square.and.arrow.down") { importing = true }
            Button("Создать GIF из видео", systemImage: "film.stack") { creatingGIF = true }
            Button("Экспортировать библиотеку GIF", systemImage: "square.and.arrow.up", action: prepareArchive)
                .disabled(count == 0 || exporting)
            if exporting { ProgressView("Подготовка ZIP…") }
            GIFGrid { preview = $0 }.id(refreshKey).frame(maxHeight: 180)
        }
        if !message.isEmpty { Text(message).font(.footnote) }
    }

    private func storageLimitPicker(_ title: String, selection: Binding<Int>) -> some View {
        Picker(title, selection: selection) {
            Text("Без ограничения").tag(0)
            ForEach([128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768], id: \.self) { size in
                Text(size < 1024 ? "\(size) МиБ" : "\(size / 1024) ГиБ").tag(size)
            }
        }.pickerStyle(.menu)
    }

    private func freeSpacePicker(_ title: String, selection: Binding<Int>) -> some View {
        Picker(title, selection: selection) {
            Text("Не учитывать").tag(0)
            ForEach([64, 128, 256, 512, 1024, 2048, 4096, 8192], id: \.self) { size in
                Text(size < 1024 ? "\(size) МиБ" : "\(size / 1024) ГиБ").tag(size)
            }
        }.pickerStyle(.menu)
    }

    private func formatBytes(_ value: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: value, countStyle: .file)
    }

    private func storageRow(_ title: String, detail: String, bytes: Int64, icon: String) -> some View {
        HStack(alignment: .center, spacing: 10) {
            Image(systemName: icon).foregroundStyle(OceanColors().accent)
                .frame(width: 26).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.subheadline.weight(.semibold))
                Text(detail).font(.caption).foregroundStyle(.secondary)
            }
            Spacer(minLength: 4)
            Text(formatBytes(bytes)).font(.subheadline.weight(.semibold)).monospacedDigit().fixedSize()
        }
        .accessibilityElement(children: .combine)
    }

    private func prepareArchive() {
        exporting = true
        Task {
            let result = await Task.detached(priority: .utility) { Result { try GIFLibrary.exportArchive() } }.value
            exporting = false
            switch result {
            case .success(let url):
                archive = url
                pickArchiveDestination = true
            case .failure(let error):
                message = error.localizedDescription
            }
        }
    }

    private func removeArchive() {
        if let archive { try? FileManager.default.removeItem(at: archive.deletingLastPathComponent()) }
        archive = nil
    }

    private func updateCleanup() {
        PushNotifications.shared.scheduleRefresh()
        Task.detached(priority: .utility) { try? MediaPreviewCache.pruneIfDue(force: true) }
    }

    private func refresh() {
        count = (try? GIFLibrary.entries().count) ?? 0
        refreshKey = UUID()
    }
}

struct MediaExportDestination: UIViewControllerRepresentable {
    let url: URL
    let close: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(close: close) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [url], asCopy: true)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let close: () -> Void
        init(close: @escaping () -> Void) { self.close = close }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) { close() }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { close() }
    }
}


struct AttachmentShareSheet: UIViewControllerRepresentable {
    let file: OpenedAttachment

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [file.url], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

private struct GIFVideoSource: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { file in
            try copy(file.file)
        }
    }

    static func copy(_ source: URL) throws -> GIFVideoSource {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        let target = folder.appendingPathComponent("video").appendingPathExtension(source.pathExtension.isEmpty ? "mov" : source.pathExtension)
        do {
            try FileManager.default.copyItem(at: source, to: target)
            try FileManager.default.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: target.path)
            return .init(url: target)
        } catch {
            try? FileManager.default.removeItem(at: folder)
            throw error
        }
    }

    func remove() { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
}

private enum VideoGIFEncoder {
    static func encode(url: URL, start: Double, duration: Double, dimension: Int, fps: Int,
                       progress: @Sendable (Double) async -> Void) async throws -> Data {
        let asset = AVURLAsset(url: url)
        let length = try await asset.load(.duration).seconds
        guard length.isFinite, length > 0, start.isFinite, duration.isFinite,
              start >= 0, start < length, duration > 0, duration <= 30,
              [240, 360, 480, 640].contains(dimension), [8, 12, 16].contains(fps) else { throw MediaError.unavailable }
        let actualDuration = min(duration, length - start)
        let frames = max(1, Int((actualDuration * Double(fps)).rounded(.up)))
        let step = actualDuration / Double(frames)
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.gif.identifier as CFString, frames, nil) else {
            throw MediaError.unavailable
        }
        CGImageDestinationSetProperties(destination, [kCGImagePropertyGIFDictionary: [kCGImagePropertyGIFLoopCount: 0]] as CFDictionary)
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: dimension, height: dimension)
        generator.requestedTimeToleranceBefore = CMTime(seconds: step / 3, preferredTimescale: 600)
        generator.requestedTimeToleranceAfter = CMTime(seconds: step / 3, preferredTimescale: 600)
        let properties = [kCGImagePropertyGIFDictionary: [kCGImagePropertyGIFDelayTime: step,
                                                         kCGImagePropertyGIFUnclampedDelayTime: step]] as CFDictionary
        for index in 0..<frames {
            try Task.checkCancellation()
            let time = CMTime(seconds: start + Double(index) * step, preferredTimescale: 600)
            let frame = try await generator.image(at: time).image
            CGImageDestinationAddImage(destination, frame, properties)
            guard data.length <= ChatEvent.maxAttachment else { throw MediaError.size }
            await progress(Double(index + 1) / Double(frames))
        }
        try Task.checkCancellation()
        guard CGImageDestinationFinalize(destination), data.length <= ChatEvent.maxAttachment else { throw MediaError.size }
        let bytes = data as Data
        guard GIFLibrary.valid(bytes) else { throw MediaError.unavailable }
        return bytes
    }
}

private struct VideoGIFCreator: View {
    let save: (Data) -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var photo: PhotosPickerItem?
    @State private var pickingFile = false
    @State private var source: GIFVideoSource?
    @State private var length = 0.0
    @State private var start = 0.0
    @State private var duration = 3.0
    @State private var dimension = 480
    @State private var fps = 12
    @State private var progress = 0.0
    @State private var preparing = false
    @State private var generated: Data?
    @State private var issue = ""
    @State private var work: Task<Void, Never>?
    @State private var generation = UUID()

    private var remaining: Double { max(0, length - start) }
    private var maximumDuration: Double { min(30, remaining) }
    private var minimumDuration: Double { min(0.25, maximumDuration) }

    var body: some View {
        ScrollViewReader { reader in
            OceanSettingsForm {
                Section("Видео") {
                    PhotosPicker(selection: $photo, matching: .videos) { Label("Выбрать из галереи", systemImage: "photo.on.rectangle") }
                        .disabled(work != nil)
                    Button("Выбрать из файлов", systemImage: "folder") { pickingFile = true }.disabled(work != nil)
                    if preparing { ProgressView("Подготовка видео…") }
                    if source != nil {
                        LabeledContent("Длительность видео", value: String(format: "%.1f с", length))
                    }
                }
                if source != nil {
                    Section("Фрагмент") {
                        LabeledContent("Начало", value: String(format: "%.1f с", start))
                        Slider(value: $start, in: 0...max(0.001, length - min(0.25, length))).disabled(work != nil)
                        LabeledContent("Длительность GIF", value: String(format: "%.1f с", duration))
                        Slider(value: $duration, in: minimumDuration...max(minimumDuration + 0.001, maximumDuration)).disabled(work != nil)
                    }
                    SettingsChoices("Размер", selection: $dimension) {
                        ForEach([240, 360, 480, 640], id: \.self) { Text("\($0) px").tag($0) }
                    }.disabled(work != nil)
                    SettingsChoices("Частота кадров", selection: $fps) {
                        ForEach([8, 12, 16], id: \.self) { Text("\($0) кадр/с").tag($0) }
                    }.disabled(work != nil)
                    Section {
                        Button("Создать GIF", systemImage: "film", action: encode).disabled(work != nil || maximumDuration <= 0)
                        if work != nil, !preparing {
                            ProgressView(value: progress) { Text("Создаём GIF · \(Int(progress * 100))%") }
                            Button("Отменить", role: .cancel, action: cancel)
                        }
                    }
                }
                if let generated {
                    Section("Предпросмотр") {
                        GIFPlayer(bytes: generated).frame(maxHeight: 280)
                        LabeledContent("Размер", value: ByteCountFormatter.string(fromByteCount: Int64(generated.count), countStyle: .file))
                        Button("Сохранить в библиотеку", systemImage: "checkmark") { save(generated) }
                    }.id("gif-result")
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
            }
            .onChange(of: generated != nil) { _, ready in
                guard ready else { return }
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.38)) { reader.scrollTo("gif-result", anchor: .bottom) }
            }
        }
        .fileImporter(isPresented: $pickingFile, allowedContentTypes: [.movie]) { response in
            switch response {
            case .success(let url): load {
                let accessed = url.startAccessingSecurityScopedResource()
                defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                return try await Task.detached(priority: .utility) { try GIFVideoSource.copy(url) }.value
            }
            case .failure(let error): issue = error.localizedDescription
            }
        }
        .onChange(of: photo) { _, item in
            guard let item else { return }
            load {
                guard let source = try await item.loadTransferable(type: GIFVideoSource.self) else { throw MediaError.unavailable }
                return source
            }
        }
        .onChange(of: start) { _, _ in duration = min(max(duration, minimumDuration), maximumDuration); generated = nil }
        .onChange(of: duration) { generated = nil }
        .onChange(of: dimension) { generated = nil }
        .onChange(of: fps) { generated = nil }
        .onDisappear { cancel(); source?.remove() }
    }

    private func load(_ input: @escaping () async throws -> GIFVideoSource) {
        cancel()
        issue = ""
        preparing = true
        let token = generation
        work = Task {
            var candidate: GIFVideoSource?
            do {
                let video = try await input()
                candidate = video
                let seconds = try await AVURLAsset(url: video.url).load(.duration).seconds
                guard seconds.isFinite, seconds > 0 else { throw MediaError.unavailable }
                guard !Task.isCancelled, generation == token else { video.remove(); return }
                source?.remove()
                source = video
                candidate = nil
                length = seconds
                start = 0
                duration = min(seconds, 3)
                generated = nil
            } catch {
                candidate?.remove()
                if generation == token, !Task.isCancelled { issue = error.localizedDescription }
            }
            if generation == token { preparing = false; work = nil }
        }
    }

    private func encode() {
        guard let source, work == nil else { return }
        issue = ""
        generated = nil
        progress = 0
        let token = generation
        let offset = start, span = min(duration, maximumDuration), size = dimension, rate = fps
        work = Task {
            let encoder = Task.detached(priority: .utility) {
                try await VideoGIFEncoder.encode(url: source.url, start: offset, duration: span, dimension: size, fps: rate) { value in
                    await MainActor.run { if generation == token { progress = value } }
                }
            }
            do {
                let result = try await withTaskCancellationHandler(operation: { try await encoder.value }, onCancel: { encoder.cancel() })
                if generation == token, !Task.isCancelled { generated = result }
            } catch is CancellationError {} catch {
                if generation == token { issue = error.localizedDescription }
            }
            if generation == token { work = nil }
        }
    }

    private func cancel() {
        generation = UUID()
        work?.cancel()
        work = nil
        preparing = false
    }
}
