import SwiftUI

struct DiskQuotaSettings: View {
    @ObservedObject var cloud: CloudSession
    @ObservedObject private var packetCleanup: DiskPacketCleanup
    let authorizeQuota: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("autoCleanDeliveredDiskCopies") private var autoClean = false
    @State private var quota: DiskSpace?
    @State private var size: DiskFolderSize?
    @State private var needsPermission = false
    @State private var quotaIssue = ""
    @State private var folderIssue = ""
    @State private var cleanupMessage = ""
    @State private var checking = false
    @State private var cleaning = false
    @State private var confirm = false
    @State private var confirmLargeFiles = false

    init(cloud: CloudSession, authorizeQuota: @escaping () -> Void) {
        self.cloud = cloud
        self.packetCleanup = cloud.packetCleanup
        self.authorizeQuota = authorizeQuota
    }

    var body: some View {
        Section("Место на Яндекс Диске") {
            if let quota {
                LabeledContent("Свободно", value: bytes(quota.free))
                LabeledContent("Занято", value: "\(bytes(quota.used)) из \(bytes(quota.total))")
                ProgressView(value: quota.fraction)
                    .tint(quota.critical ? .red : quota.fraction >= 0.9 ? .orange : .accentColor)
                if quota.fraction >= 0.9 || quota.critical {
                    Text(quota.free == 0 ? "На Диске закончилось место." : "На Диске мало свободного места.")
                    Link("Открыть Яндекс Диск", destination: URL(string: "https://disk.yandex.ru/")!)
                }
            }
            if let size {
                LabeledContent("Папка обмена Submarine", value: size.partial ? "Не менее \(bytes(size.bytes))" : bytes(size.bytes))
            }
            if checking { ProgressView("Получаем сведения о месте") }
            if needsPermission {
                Button("Разрешить просмотр занятого места", action: authorizeQuota)
            }
            if !quotaIssue.isEmpty { Text(quotaIssue).font(.footnote).foregroundStyle(.secondary) }
            if !folderIssue.isEmpty { Text(folderIssue).font(.footnote).foregroundStyle(.secondary) }
            Button("Обновить сведения", systemImage: "arrow.clockwise") { Task { await refresh() } }
                .disabled(checking || cleaning)
            Text("Проверяем исходящие пакеты сообщений старше 48 часов. Неполные пакеты и пакеты с ошибкой контрольной суммы сразу перемещаются в корзину Диска. Очередь и вложения пропускаются.")
                .font(.footnote).foregroundStyle(.secondary)
            Button("Найти и удалить повреждённые пакеты", systemImage: "trash", role: .destructive) {
                cloud.startPacketCleanup()
            }
            .disabled(packetCleanup.running || packetCleanup.checkingFiles || cleaning || !cloud.diskSignedIn)
            if packetCleanup.running { ProgressView("Проверяем пакеты") }
            if let result = packetCleanup.result {
                LabeledContent("Проверено пакетов", value: String(result.checked))
                LabeledContent("Перемещено в корзину", value: String(result.moved))
                if let interruption = result.interruption {
                    Text(interruption).font(.footnote).foregroundStyle(.secondary)
                } else if !packetCleanup.running {
                    Text("Проверка завершена.").font(.footnote).foregroundStyle(.secondary)
                }
            }
            Button("Найти и удалить крупные файлы", systemImage: "doc.badge.magnifyingglass") {
                cloud.checkLargeFiles()
            }
            .disabled(packetCleanup.running || packetCleanup.checkingFiles || cleaning || !cloud.diskSignedIn)
            Text("За один проход можно переместить в корзину до четырёх отдельно отправленных документов от 10 МиБ. Копии должны быть старше 30 дней, доставлены и сохранены на устройстве.")
                .font(.footnote).foregroundStyle(.secondary)
            if packetCleanup.checkingFiles { ProgressView("Проверяем крупные файлы") }
            if !packetCleanup.fileResult.isEmpty { Text(packetCleanup.fileResult).font(.footnote) }
            if !packetCleanup.files.isEmpty {
                Button("Показать найденные файлы") { confirmLargeFiles = true }
            }
        }
        .onChange(of: packetCleanup.files) { _, files in confirmLargeFiles = !files.isEmpty }
        .alert("Переместить крупные файлы в корзину?", isPresented: $confirmLargeFiles, presenting: packetCleanup.files) { files in
            Button("Переместить в корзину", role: .destructive) { cloud.checkLargeFiles(confirmed: files) }
            Button("Отмена", role: .cancel) { packetCleanup.dismissFiles() }
        } message: { files in
            Text(files.map { "\($0.file.name) · \(bytes(Int64($0.size)))" }.joined(separator: "\n"))
        }
        Section {
            Toggle("Освобождать место при заполнении Диска", isOn: $autoClean)
            Button("Удалить старые копии вложений", role: .destructive) { confirm = true }
                .disabled(checking || cleaning || packetCleanup.running || packetCleanup.checkingFiles)
            if cleaning { ProgressView("Проверяем доставленные вложения") }
            if !cleanupMessage.isEmpty { Text(cleanupMessage).font(.footnote) }
        } header: {
            Text("Освобождение места")
        } footer: {
            Text("Можно удалить облачные копии вложений старше 30 дней, если собеседник подтвердил доставку и файл сохранился на устройстве. За один проход удаляется до четырёх копий.")
        }
        .confirmationDialog("Удалить старые копии вложений?", isPresented: $confirm, titleVisibility: .visible) {
            Button("Удалить копии с Диска", role: .destructive) { Task { await cleanup() } }
            Button("Отмена", role: .cancel) {}
        } message: {
            Text("Удаление освобождает место на Диске. Проверьте, что локальная история и вложения доступны.")
        }
        .task(id: cloud.settingsVersion) { await refresh() }
    }

    private func bytes(_ count: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: count, countStyle: .file)
    }

    private func refresh() async {
        guard let account = cloud.account else { return }
        guard !checking else { return }
        animate { checking = true }
        defer { animate { checking = false } }
        var quotaResult: Result<DiskSpace, Error>
        var folderResult: Result<DiskFolderSize, Error>
        let api = DiskAPI(token: account.token)
        do {
            quotaResult = .success(try await api.space())
        } catch is CancellationError {
            return
        } catch { quotaResult = .failure(error) }
        do {
            folderResult = .success(try await api.folderSize(account))
        } catch is CancellationError {
            return
        } catch { folderResult = .failure(error) }
        guard !Task.isCancelled, cloud.account == account else { return }
        animate {
            quotaIssue = ""
            folderIssue = ""
            needsPermission = false
            switch quotaResult {
            case .success(let value): quota = value
            case .failure(let error as DiskError) where error.status == 403:
                quota = nil
                needsPermission = true
            case .failure(let error): quotaIssue = error.localizedDescription
            }
            switch folderResult {
            case .success(let value): size = value
            case .failure(let error): folderIssue = error.localizedDescription
            }
            checking = false
        }
    }

    private func animate(_ updates: () -> Void) {
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.26), updates)
    }

    private func cleanup() async {
        guard !cleaning else { return }
        animate { cleaning = true }
        defer { animate { cleaning = false } }
        do {
            let removed = try await cloud.cleanDiskCopies()
            animate { cleanupMessage = removed == 0 ? "Подходящих копий не найдено." : "Удалено копий: \(removed)" }
            if removed > 0 { await refresh() }
        } catch { animate { cleanupMessage = error.localizedDescription } }
    }
}
