import AppIntents
import UniformTypeIdentifiers
import BackgroundTasks
import SwiftUI
import UserNotifications

@MainActor
enum NotificationPrivacy {
    nonisolated static let previewKey = "notificationPreview"
    nonisolated static let privateKey = "submarine_private"
    nonisolated static let previewIncludedKey = "submarine_preview_included"
    private static var unlocked = false
    private static var deferredChat: String?

    static var hidesDetails: Bool {
        UserDefaults.standard.bool(forKey: "appLock")
            && (!unlocked || UIApplication.shared.applicationState != .active)
    }

    static var showsPreviews: Bool {
        UserDefaults.standard.bool(forKey: previewKey) && !hidesDetails
    }

    static func update(unlocked value: Bool) {
        unlocked = value
        if hidesDetails { removeDetails(messagesOnly: false) }
        if value, let chat = deferredChat {
            deferredChat = nil
            if !UserDefaults.standard.bool(forKey: "profileSignedOut") { PushNotifications.shared.openChat = chat }
        }
    }

    static func openChat(_ chat: String) {
        guard !UserDefaults.standard.bool(forKey: "profileSignedOut") else { return }
        if hidesDetails { deferredChat = chat }
        else { PushNotifications.shared.openChat = chat }
    }

    static func removeMessagePreviews() {
        removeDetails(messagesOnly: true)
    }

    private static func removeDetails(messagesOnly: Bool) {
        let center = UNUserNotificationCenter.current()
        Task {
            let delivered = await center.deliveredNotifications()
            let pending = await center.pendingNotificationRequests()
            func privateContent(_ request: UNNotificationRequest) -> Bool {
                let info = request.content.userInfo
                guard info["submarine_chat"] != nil, info[privateKey] as? Bool != true else { return false }
                guard messagesOnly else { return true }
                return info[previewIncludedKey] as? Bool
                    ?? (info[PushNotifications.messageNotificationKey] as? Bool == true)
            }
            center.removeDeliveredNotifications(withIdentifiers: delivered.map(\.request).filter(privateContent).map(\.identifier))
            center.removePendingNotificationRequests(withIdentifiers: pending.filter(privateContent).map(\.identifier))
        }
    }
}

enum DiskBackgroundMode: String, CaseIterable {
    case economical, noSchedule

    var title: String {
        switch self {
        case .economical: "Экономный"
        case .noSchedule: "Без фонового расписания"
        }
    }

    static let intervals = [5, 10, 15, 20, 25, 30]
    static let modeKey = "diskBackgroundMode"
    static let intervalKey = "diskBackgroundInterval"

    static var current: Self {
        Self(rawValue: UserDefaults.standard.string(forKey: modeKey) ?? "") ?? .economical
    }

    static var minutes: Int {
        let saved = UserDefaults.standard.integer(forKey: intervalKey)
        return intervals.contains(saved) ? saved : 15
    }
}

@MainActor
final class PushNotifications: ObservableObject {
    static let shared = PushNotifications()
    // The device build opts in only when Xcode signs it with the APNs entitlement.
    nonisolated static var nativeAPNSEnabled: Bool {
        guard let entitlements = Bundle.main.object(forInfoDictionaryKey: "SubmarineAPNSEntitlements") as? String else { return false }
        return !entitlements.isEmpty && !entitlements.hasPrefix("$(")
    }
    nonisolated static let refreshID = "app.submarine.refresh"
    nonisolated static let foregroundMessageBannersKey = "foregroundMessageBanners"
    nonisolated static let hideVisibleMessagesKey = "hideVisibleMessageNotifications"
    nonisolated static let messageNotificationKey = "submarine_is_message"
    private static let preference = "remoteWakeEnabled"

    @Published private(set) var permission: UNAuthorizationStatus = .notDetermined
    @Published private(set) var badgePermission: UNNotificationSetting = .notSupported
    private var desiredBadge: Int?
    private var appliedBadge: Int?
    private var badgeTask: Task<Void, Never>?
    @Published private(set) var registration = "Не запрошена"
    @Published private(set) var registrationInProgress = false
    @Published private(set) var lastWake: Date?
    @Published private(set) var lastDiskCheck: Date?
    @Published private(set) var checkingDisk = false
    @Published var openChat: String?
    // Transient screen state, shared with the notification delegate at presentation time.
    var visibleMessageChats = Set<String>()

    func suppressVisibleMessage(_ chat: String) -> Bool {
        guard UIApplication.shared.applicationState == .active, !NotificationPrivacy.hidesDetails else { return false }
        let enabled = UserDefaults.standard.object(forKey: Self.hideVisibleMessagesKey) as? Bool ?? true
        return enabled && visibleMessageChats.contains(chat)
    }

    var refresh: (() async -> UIBackgroundFetchResult)?
    var hostingMaintenanceNeeded: (() -> Bool)?
    var refreshHosting: (() async -> Void)?
    private var deviceToken: Data?
    private var registrationTimeout: Task<Void, Never>?
    private var wakeTask: Task<UIBackgroundFetchResult, Never>?
    private var refreshingInBackground = false
    private var scheduleRevision = 0

    static var enabled: Bool { UserDefaults.standard.bool(forKey: preference) }

    func launch() {
        IOSPushRelay.shared.configure()
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.refreshID, using: .main) { [weak self] task in
            guard let task = task as? BGAppRefreshTask else { task.setTaskCompleted(success: false); return }
            Task { @MainActor in
                guard let self else { task.setTaskCompleted(success: false); return }
                self.handleBackgroundTask(task)
            }
        }
        if Self.enabled && !UserDefaults.standard.bool(forKey: "profileSignedOut") {
            startRegistration()
        }
        scheduleRefresh()
        Task { await updatePermission() }
    }

    func updatePermission() async {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        permission = settings.authorizationStatus
        if badgePermission != settings.badgeSetting { appliedBadge = nil }
        badgePermission = settings.badgeSetting
        applyNativeBadge()
    }

    func updateNativeBadge(_ count: Int) {
        desiredBadge = min(max(count, 0), 9999)
        applyNativeBadge()
    }

    private func applyNativeBadge() {
        guard badgePermission == .enabled, badgeTask == nil, desiredBadge != appliedBadge else { return }
        badgeTask = Task {
            defer { badgeTask = nil }
            while badgePermission == .enabled, let count = desiredBadge, count != appliedBadge {
                do {
                    try await UNUserNotificationCenter.current().setBadgeCount(count)
                    appliedBadge = count
                } catch { break }
            }
        }
    }

    func requestPermission() async {
        do { _ = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) }
        catch { registration = error.localizedDescription }
        await updatePermission()
        if Self.enabled { startRegistration() }
    }

    func setEnabled(_ enabled: Bool) {
        UserDefaults.standard.set(enabled, forKey: Self.preference)
        if enabled {
            startRegistration()
            scheduleRefresh()
        } else {
            unregister()
        }
    }

    func startRegistration(force: Bool = false) {
        guard !UserDefaults.standard.bool(forKey: "profileSignedOut"),
              !IOSPushRelay.shared.configurationRestartRequired else { return }
        let relay = IOSPushRelay.shared
        relay.renewExpiredTicketIfNeeded()
        if relay.pairingWaiting { relay.resumeDirectPairing() }
        else if relay.canRequestPairing && !relay.ticketExpired && relay.pairingStatus.isEmpty &&
                (relay.webCompanion || Self.nativeAPNSEnabled) {
            relay.requestPairing()
        }
        if relay.webCompanion {
            registrationTimeout?.cancel()
            registrationInProgress = false
            deviceToken = nil
            UIApplication.shared.unregisterForRemoteNotifications()
            registration = IOSPushRelay.shared.paired ? "Доставка через Submarine Push" : "Подписка Submarine Push получена. Подключите Relay."
            IOSPushRelay.shared.submitIfReady(force: force)
            return
        }
        guard Self.nativeAPNSEnabled else { return }
        guard !registrationInProgress else { return }
        if let deviceToken {
            IOSPushRelay.shared.retryRegistration(apns: deviceToken)
            return
        }
        registrationInProgress = true
        registration = "Ожидается ответ APNs (до 15 секунд)"
        registrationTimeout?.cancel()
        registrationTimeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(15)) } catch { return }
            guard let self, registrationInProgress else { return }
            registrationInProgress = false
            registration = "APNs не ответил. Проверьте сеть и право Push Notifications в подписи. Для Personal Team используйте Submarine Push."
        }
        UIApplication.shared.registerForRemoteNotifications()
    }

    func cancelRegistrationWait() {
        registrationTimeout?.cancel()
        registrationInProgress = false
        registration = "Ожидание APNs отменено. Можно повторить регистрацию."
    }

    func retryRelayRegistration() {
        guard Self.enabled else { return }
        if IOSPushRelay.shared.webCompanion { IOSPushRelay.shared.submitIfReady(force: true); return }
        guard Self.nativeAPNSEnabled else { return }
        guard let deviceToken else { startRegistration(); return }
        IOSPushRelay.shared.retryRegistration(apns: deviceToken)
    }

    func registered(_ token: Data) {
        guard Self.nativeAPNSEnabled, Self.enabled, !IOSPushRelay.shared.webCompanion,
              !UserDefaults.standard.bool(forKey: "profileSignedOut") else { return }
        registrationTimeout?.cancel()
        registrationInProgress = false
        deviceToken = token
        registration = "Устройство зарегистрировано в APNs"
        IOSPushRelay.shared.setAPNS(token)
    }

    func registrationFailed(_ error: Error) {
        guard Self.enabled, !IOSPushRelay.shared.webCompanion else { return }
        registrationTimeout?.cancel()
        registrationInProgress = false
        deviceToken = nil
        let failure = error as NSError
        switch (failure.domain, failure.code) {
        case ("NSCocoaErrorDomain", 3000):
            registration = "Подпись сборки без разрешения Push Notifications (aps-environment)"
        case ("NSCocoaErrorDomain", 3010):
            registration = "Этот симулятор не может зарегистрироваться в APNs"
        default:
            registration = "Ошибка APNs (\(failure.domain) \(failure.code)). \(failure.localizedDescription)"
        }
    }

    func unregister() {
        registrationTimeout?.cancel()
        registrationInProgress = false
        IOSPushRelay.shared.stop()
        UIApplication.shared.unregisterForRemoteNotifications()
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID)
        deviceToken = nil
        registration = "Не запрошена"
        wakeTask?.cancel()
        wakeTask = nil
        scheduleRefresh()
    }

    func handle(_ payload: [AnyHashable: Any]) async -> UIBackgroundFetchResult {
        guard Self.enabled, !UserDefaults.standard.bool(forKey: "profileSignedOut"),
              let signal = IOSPushRelay.shared.acceptSignal(payload)
        else { return .noData }
        lastWake = .now
        if signal == .test {
            let notice = UNMutableNotificationContent()
            notice.title = "Submarine"
            notice.body = "Тестовый сигнал Relay получен"
            let request = UNNotificationRequest(identifier: "submarine-relay-test", content: notice, trigger: nil)
            try? await UNUserNotificationCenter.current().add(request)
            return .newData
        }
        return await synchronize()
    }

    private var allowsScheduledDiskCheck: Bool {
        DiskBackgroundMode.current == .economical &&
            !UserDefaults.standard.bool(forKey: "profileSignedOut") &&
            (try? DiskAccount.load()) != nil
    }

    func scheduleRefresh(replace: Bool = false) {
        scheduleRevision &+= 1
        let revision = scheduleRevision
        let checksDisk = allowsScheduledDiskCheck
        guard checksDisk || MediaPreviewCache.retentionHours > 0 || AttachmentVaultCoordinator.shared.needsMaintenance || hostingMaintenanceNeeded?() == true else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID)
            return
        }
        let deadline = Date().addingTimeInterval(checksDisk ? Double(DiskBackgroundMode.minutes * 60) : 3600)
        if replace { BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID) }
        BGTaskScheduler.shared.getPendingTaskRequests { [weak self] pending in
            Task { @MainActor in
                guard self?.scheduleRevision == revision else { return }
                guard !pending.contains(where: {
                    $0.identifier == Self.refreshID && ($0.earliestBeginDate ?? .distantPast) <= deadline
                }) else { return }
                let request = BGAppRefreshTaskRequest(identifier: Self.refreshID)
                request.earliestBeginDate = deadline
                try? BGTaskScheduler.shared.submit(request)
            }
        }
    }

    func openCompanion() async {
        guard !UserDefaults.standard.bool(forKey: "profileSignedOut") else { return }
        _ = await synchronize()
    }

    @discardableResult
    func checkDiskNow() async -> Bool {
        guard !checkingDisk, !UserDefaults.standard.bool(forKey: "profileSignedOut"),
              (try? DiskAccount.load()) != nil else { return false }
        checkingDisk = true
        defer { checkingDisk = false }
        let result = await synchronize()
        guard refresh != nil, result != .failed else { return false }
        lastDiskCheck = .now
        return true
    }

    private func synchronize() async -> UIBackgroundFetchResult {
        if let wakeTask { return await wakeTask.value }
        let job = Task {
            for _ in 0..<10 {
                if Task.isCancelled { return UIBackgroundFetchResult.failed }
                if let refresh { return await refresh() }
                try? await Task.sleep(for: .milliseconds(150))
            }
            return UIBackgroundFetchResult.failed
        }
        wakeTask = job
        let result = await job.value
        wakeTask = nil
        return result
    }

    private func handleBackgroundTask(_ task: BGAppRefreshTask) {
        scheduleRefresh()
        guard !refreshingInBackground else { task.setTaskCompleted(success: true); return }
        refreshingInBackground = true
        let cleanup = Task.detached(priority: .utility) { try? MediaPreviewCache.pruneIfDue() }
        let attempt = Task {
            _ = await cleanup.value
            let checksDisk = allowsScheduledDiskCheck && !Task.isCancelled
            let result: UIBackgroundFetchResult = checksDisk ? await synchronize() : .noData
            if checksDisk, !Task.isCancelled, result != .failed { lastDiskCheck = .now }
            if !Task.isCancelled { await AttachmentVaultCoordinator.shared.runInBackground() }
            if !Task.isCancelled { await refreshHosting?() }
            refreshingInBackground = false
            task.setTaskCompleted(success: !Task.isCancelled && result != .failed)
        }
        task.expirationHandler = { [weak self] in
            cleanup.cancel()
            attempt.cancel()
            Task { @MainActor in self?.wakeTask?.cancel() }
        }
    }

    static func clearReadMessages(_ identifiers: [String]) {
        guard !identifiers.isEmpty else { return }
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: identifiers)
        center.removePendingNotificationRequests(withIdentifiers: identifiers)
    }

    nonisolated static func chat(from info: [AnyHashable: Any]) -> String? {
        guard let id = info["submarine_chat"] as? String,
              ChatEvent.validID(id) || GroupWire.validMember(id) else { return nil }
        return id
    }
}

struct PushNotificationSettings: View {
    let compact: Bool
    let cloud: CloudSession?

    init(compact: Bool = false, cloud: CloudSession? = nil) {
        self.compact = compact
        self.cloud = cloud
    }
    @ObservedObject private var push = PushNotifications.shared
    @ObservedObject private var relay = IOSPushRelay.shared
    @State private var importingFirebase = false
    @State private var showPairing = false
    @State private var showCompanionSetup = false
    @State private var showAdvancedRelaySettings = false
    @State private var showContactExchange = false
    @State private var showSharedHosting = false
    @State private var ticket = ""
    @State private var issue = ""
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @AppStorage("webBadgeNotifications") private var webBadgeNotifications = false
    @AppStorage("remoteWakeEnabled") private var remoteWake = false
    @AppStorage("warnActiveVPN") private var warnActiveVPN = true
    @AppStorage("sendTypingStatus") private var sendTypingStatus = true
    @AppStorage("messageNotifications") private var messages = true
    @AppStorage("showTransportNotices") private var showTransportNotices = false
    @AppStorage(PushNotifications.foregroundMessageBannersKey) private var foregroundBanners = true
    @AppStorage(PushNotifications.hideVisibleMessagesKey) private var hideVisibleMessages = true
    @AppStorage("callNotifications") private var calls = true

    private var needsCompanion: Bool {
        relay.hasActiveTicket && !relay.webCompanion && !PushNotifications.nativeAPNSEnabled
    }

    @ViewBuilder private var relaySetupButtons: some View {
        if !relay.configured && !relay.configurationRestartRequired {
            Button("Подключить встроенный Firebase", systemImage: "link") {
                do {
                    try relay.activateBundledFirebase()
                    issue = ""
                    if remoteWake { push.startRegistration() }
                } catch { issue = error.localizedDescription }
            }
        }
        if !relay.hasStandardChannel {
            Button("Импортировать другой Firebase из файла", systemImage: "doc.badge.plus") {
                importingFirebase = true
            }
        }
        Button(relay.paired || relay.ticketExpired ? "Заменить билет Relay" : "Ввести билет Relay", systemImage: "link") {
            ticket = ""
            showPairing = true
        }
        .disabled(!relay.configured || relay.busy)
    }

    var body: some View {
        OceanSettingsForm {
            Section("Уведомления Submarine") {
                if !compact {
                    Toggle("Предупреждать об активном VPN", isOn: $warnActiveVPN)
                    Toggle("Отправлять статус набора текста", isOn: $sendTypingStatus)
                    Toggle("Новые сообщения", isOn: $messages)
                    Toggle("Показывать уведомления о способе доставки", isOn: $showTransportNotices)
                    Toggle("Баннеры сообщений в открытом приложении", isOn: $foregroundBanners)
                        .disabled(!messages)
                    Toggle("Скрывать уведомления видимых чатов", isOn: $hideVisibleMessages)
                        .disabled(!messages)
                    Text("В списке чатов сообщения на видимых карточках приходят без баннера и звука. В открытом диалоге уведомления из других чатов продолжают приходить.")
                        .font(.footnote).foregroundStyle(.secondary)
                    Toggle("Входящие и пропущенные звонки", isOn: $calls)
                }
                if push.permission == .denied {
                    Button("Открыть настройки Submarine") {
                        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                    }
                    Text("Настройки → Уведомления → Submarine. Включите «Допуск уведомлений» и «Наклейки» (или «Значки»).")
                        .font(.footnote).foregroundStyle(.secondary)
                } else if push.permission == .notDetermined {
                    Button("Разрешить уведомления") { Task { await push.requestPermission() } }
                } else if compact {
                    Label("Разрешение iOS получено", systemImage: "checkmark.circle")
                }
                if push.permission == .authorized || push.permission == .provisional {
                    LabeledContent("Значок Submarine", value: push.badgePermission == .enabled ? "Разрешён" : "Отключён")
                    if push.badgePermission != .enabled {
                        Button("Включить значки Submarine") {
                            Task {
                                await push.requestPermission()
                                guard push.badgePermission != .enabled,
                                      let url = URL(string: UIApplication.openSettingsURLString) else { return }
                                openURL(url)
                            }
                        }
                        Text("Если откроется общий список, выберите «Уведомления» → «Submarine». Включите «Наклейки» (или «Значки»).")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                }
            }
            if !compact, cloud != nil {
                Section {
                    Button("PythonAnywhere для групп и контактов", systemImage: "server.rack") { showSharedHosting = true }
                        .disabled(cloud?.identityID == nil)
                    Button("Быстрый обмен контактами", systemImage: "person.badge.plus") { showContactExchange = true }
                } header: {
                    Text("Серверы приглашений")
                } footer: {
                    Text("Одна ссылка для заявки в контакты. Настройте PythonAnywhere или собственный сервер.")
                }
            }
            Section {
                if relay.webCompanion || PushNotifications.nativeAPNSEnabled {
                    Toggle("Фоновая доставка", isOn: Binding(get: { remoteWake }, set: { push.setEnabled($0) }))
                    if relay.webCompanion {
                        Toggle("Уведомления об обновлении счётчика", isOn: $webBadgeNotifications)
                            .onChange(of: webBadgeNotifications) { _, enabled in
                                if enabled { relay.resendWebBadge() }
                            }
                        Text("При переходе через ярлык спутника его значок очищается. Если открыть Submarine напрямую, счётчик спутника обновится только при включённых уведомлениях о счётчике.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    VStack(alignment: .leading, spacing: 5) {
                        Text("Регистрация").font(.subheadline.weight(.semibold))
                        HStack(alignment: .top, spacing: 8) {
                            if push.registrationInProgress { ProgressView().controlSize(.small) }
                            if relay.webConnected {
                                Label("Relay подтвердил Web Push", systemImage: "checkmark.circle.fill")
                                    .foregroundStyle(.green)
                            } else if relay.webCompanion {
                                Text(relay.hasActiveTicket ? relay.webSetupStatus : relay.pairingWaiting ? relay.pairingStatus : "Для регистрации спутника запросите билет Relay.")
                                    .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                            } else {
                                Text(push.registration).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                            }
                        }
                    }
                    if remoteWake && relay.webCompanion && !relay.hasActiveTicket && relay.hasStandardChannel {
                        if !relay.pairingWaiting {
                            Button("Запросить подключение Relay", systemImage: "person.badge.plus") {
                                relay.requestPairing()
                            }.disabled(!relay.canRequestPairing)
                        }
                    } else if remoteWake && (!relay.webCompanion || relay.hasActiveTicket) {
                        Button(relay.webCompanion ? "Повторить регистрацию Web Push" : "Повторить регистрацию в APNs", systemImage: "arrow.clockwise") {
                            push.startRegistration(force: true)
                        }
                        .disabled(push.registrationInProgress || relay.checkingRegistration || relay.webConnected)
                        if push.registrationInProgress {
                            Button("Отменить ожидание", role: .cancel) { push.cancelRegistrationWait() }
                        }
                    }
                }
                if !PushNotifications.nativeAPNSEnabled && !relay.webCompanion && !needsCompanion {
                    Text("Для пушей на основной иконке требуется подпись Apple Developer с Push Notifications. С Personal Team подключите спутник Submarine Push.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if !compact && !needsCompanion {
                    Button { showCompanionSetup = true } label: {
                        Label("PWA-спутник на рабочем столе", systemImage: "plus.app")
                    }
                }
                if let last = push.lastWake {
                    LabeledContent("Последний сигнал", value: last.formatted(date: .numeric, time: .shortened))
                }
            } header: {
                Text("Пуши")
            } footer: {
                Text(relay.webCompanion || !PushNotifications.nativeAPNSEnabled ? "Submarine Push показывает уведомления на экране «Домой». Нажмите на уведомление и откройте приложение для получения сообщений или ответа на звонок."
                     : "Сигнал APNs запускает проверку подписанных пакетов. Для удалённой доставки нужен подключённый сервер пушей.")
            }
            Section("Firebase и Relay") {
                if relay.configured {
                    Label("Firebase настроен", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                }
                if relay.hasActiveTicket {
                    Label(relay.registrationConfirmed ? "Relay подключён" : "Билет Relay получен",
                          systemImage: relay.registrationConfirmed ? "checkmark.circle.fill" : "ticket")
                        .foregroundStyle(relay.registrationConfirmed ? Color.green : Color.secondary).font(.headline)
                    if needsCompanion {
                        Text("Чтобы получать пуши, создайте спутник Submarine Push на экране «Домой» и разрешите ему уведомления.")
                            .fixedSize(horizontal: false, vertical: true)
                        Button { showCompanionSetup = true } label: {
                            Label("Создать спутник Submarine Push", systemImage: "plus.app.fill")
                        }
                        .buttonStyle(OceanProminentActionStyle())
                    } else if !remoteWake {
                        Text("Чтобы получать пуши, включите фоновую доставку.").foregroundStyle(.secondary)
                    } else if relay.registrationConfirmed {
                        Text(relay.webCompanion ? "Спутник зарегистрирован в Relay" : "Relay подтвердил токен iOS")
                            .foregroundStyle(.secondary)
                    } else {
                        Text(relay.webCompanion ? relay.webSetupStatus : relay.status).foregroundStyle(.secondary)
                    }
                    DisclosureGroup("Расширенные настройки", isExpanded: $showAdvancedRelaySettings) {
                        relaySetupButtons
                    }
                } else {
                    Text(relay.ticketExpired && !relay.pairingWaiting ? "Срок действия билета Relay истёк. Запросите подключение заново." : relay.status)
                        .foregroundStyle(.secondary)
                    relaySetupButtons
                }
                if !relay.hasActiveTicket, relay.configured, !relay.hasStandardChannel {
                    Text("В этой сборке нет подходящих настроек оператора Relay для выбранного проекта Firebase. Введите билет оператора вручную.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if !relay.hasActiveTicket, relay.configured, relay.hasStandardChannel {
                    if relay.pairingWaiting {
                        if let enrollment = relay.signedEnrollment {
                            ShareLink(item: enrollment) {
                                Label("Поделиться подписанной заявкой Relay", systemImage: "square.and.arrow.up")
                            }
                            Button("Вставить ответ Relay", systemImage: "doc.on.clipboard") {
                                guard let response = UIPasteboard.general.string else { return }
                                Task { await relay.acceptStandaloneEnrollment(response) }
                            }.disabled(relay.busy)
                            if relay.directPairing {
                                Button("Проверить ответ Relay", systemImage: "arrow.clockwise") {
                                    relay.resumeDirectPairing()
                                }
                            }
                            Text(relay.directPairing ? "Заявка передаётся напрямую через Firebase. Можно также передать её вручную."
                                 : relay.operatorAvailable
                                 ? "Заявка отправляется через Яндекс Диск. Дождитесь ответа оператора или передайте заявку вручную."
                                 : "Передайте заявку оператору Relay. После подтверждения скопируйте подписанный ответ и вставьте его сюда.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                        Button("Отменить заявку", role: .destructive) { relay.cancelPairing() }
                            .disabled(relay.busy)
                    } else if !remoteWake || !relay.webCompanion {
                        Button("Запросить подключение Relay", systemImage: "person.badge.plus") {
                            relay.requestPairing()
                        }.disabled(!relay.canRequestPairing)
                    }
                    if !relay.pairingWaiting {
                        Text("Relay получит заявку напрямую через Firebase. Для этого достаточно подключения к интернету.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    if !relay.pairingStatus.isEmpty { Text(relay.pairingStatus).foregroundStyle(.secondary) }
                }
                if relay.webConnected && webBadgeNotifications {
                    if relay.badgeSendFailed {
                        Text("Не удалось отправить счётчик в Relay.").foregroundStyle(.red)
                    } else if let count = relay.sentBadge {
                        Text("Счётчик отправлен в Relay: \(count)").foregroundStyle(.secondary)
                    }
                    Text("В настройках уведомлений iOS выберите ярлык спутника и включите «Наклейки» (или «Значки»).")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if remoteWake && relay.hasActiveTicket && (relay.webCompanion || PushNotifications.nativeAPNSEnabled) {
                    Button("Повторить подключение Firebase и Relay", systemImage: "arrow.clockwise") {
                        push.retryRelayRegistration()
                    }
                    .disabled(relay.busy || relay.registrationConfirmed)
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
            }
            if !compact { DiskBackgroundSettings() }

        }
        .sheet(isPresented: $showCompanionSetup) {
            NavigationStack {
                WebCompanionSettings()
                    .navigationTitle("Submarine Push")
                    .navigationBarTitleDisplayMode(.inline)
                    .modifier(SettingsBackButton(close: { showCompanionSetup = false }))
            }
        }
        .sheet(isPresented: $showContactExchange) {
            if let cloud { PublicContactManagementView(cloud: cloud) }
        }
        .sheet(isPresented: $showSharedHosting) {
            if let cloud {
                GroupJoinHostingSettings(group: cloud.contactHostingKey, initial: cloud.prepareSharedHosting(), contact: true, shared: true)
            }
        }
        .fileImporter(isPresented: $importingFirebase, allowedContentTypes: [.propertyList]) { result in
            do {
                let url = try result.get()
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
                guard (1...65_536).contains(size) else { throw CocoaError(.fileReadCorruptFile) }
                try relay.importConfiguration(Data(contentsOf: url))
                issue = ""
                if remoteWake && !relay.configurationRestartRequired { push.startRegistration() }
            } catch {
                issue = "Выберите GoogleService-Info.plist, скачанный для этого приложения iOS."
            }
        }
        .sheet(isPresented: $showPairing) {
            NavigationStack {
                OceanSettingsForm {
                    Section {
                        SecureField("Билет подключения Relay", text: $ticket)
                            .textInputAutocapitalization(.never).autocorrectionDisabled().privacySensitive()
                        Button("Вставить билет", systemImage: "doc.on.clipboard") {
                            if let value = UIPasteboard.general.string, value.utf8.count <= 4096 { ticket = value }
                        }
                        Button("Подключить Relay", systemImage: "link") {
                            let code = ticket
                            ticket = ""
                            showPairing = false
                            Task { await relay.pair(code) }
                        }.disabled(!ticket.hasPrefix("submarine-push-v2:") || ticket.utf8.count > 4096)
                    } footer: {
                        Text("Вставьте билет подключения, выданный вашим администратором Relay.")
                    }
                }
                .navigationTitle("Подключение Relay")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { showPairing = false; ticket = "" } } }
            }
        }
        .task { await push.updatePermission() }
        .onChange(of: scenePhase) { if scenePhase == .active { Task { await push.updatePermission() } } }
    }
}


struct CheckSubmarineDiskIntent: AppIntent {
    static let title: LocalizedStringResource = "Проверить Яндекс Диск"
    static let description = IntentDescription("Проверяет новые сообщения и отправляет очередь Submarine.")
    static let openAppWhenRun = false

    private struct CheckFailed: LocalizedError {
        var errorDescription: String? {
            "Проверка недоступна. Откройте Submarine и проверьте подключение Диска."
        }
    }

    @MainActor
    func perform() async throws -> some IntentResult {
        let success = await PushNotifications.shared.checkDiskNow()
        UserDefaults.standard.set(success, forKey: "lastShortcutDiskSuccess")
        if !success && UserDefaults.standard.bool(forKey: "showShortcutDiskErrors") {
            throw CheckFailed()
        }
        return .result()
    }
}

struct SubmarineAppShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: CheckSubmarineDiskIntent(),
                    phrases: ["Проверить сообщения в \(.applicationName)"],
                    shortTitle: "Проверить Яндекс Диск", systemImageName: "arrow.clockwise")
    }
}

struct DiskBackgroundSettings: View {
    @Environment(\.openURL) private var openURL
    private func colorsForShortcutStatus(_ success: Bool) -> Color { success ? .secondary : .red }
    @State private var showShortcutsHelp = false
    @AppStorage("showShortcutDiskErrors") private var showShortcutDiskErrors = false
    @AppStorage("lastShortcutDiskSuccess") private var lastShortcutDiskSuccess: Bool?
    @ObservedObject private var push = PushNotifications.shared
    @State private var diskReady = false
    @AppStorage(DiskBackgroundMode.modeKey) private var mode = DiskBackgroundMode.economical.rawValue
    @AppStorage(DiskBackgroundMode.intervalKey) private var minutes = 15

    var body: some View {
        Section {
            SettingsChoices(nil, selection: $mode) {
                ForEach(DiskBackgroundMode.allCases, id: \.rawValue) { option in
                    Text(option.title).tag(option.rawValue)
                }
            }
            if mode == DiskBackgroundMode.economical.rawValue {
                Picker("Минимальная пауза", selection: $minutes) {
                    ForEach(DiskBackgroundMode.intervals, id: \.self) { value in
                        Text("\(value) мин").tag(value)
                    }
                }
            }
            Button("Проверить Диск сейчас", systemImage: "arrow.clockwise") {
                Task { await push.checkDiskNow() }
            }
            .disabled(push.checkingDisk || !diskReady)
            DisclosureGroup("Проверка по расписанию через «Команды»", isExpanded: $showShortcutsHelp) {
                Toggle("Сообщать об ошибках проверки", isOn: $showShortcutDiskErrors)
                if let lastShortcutDiskSuccess {
                    Text(lastShortcutDiskSuccess ? "Последний запуск через «Команды» завершён" : "Последняя проверка через «Команды» не выполнена")
                        .font(.footnote).foregroundStyle(colorsForShortcutStatus(lastShortcutDiskSuccess))
                }
                Text("1. Откройте «Команды» → «Автоматизация» → «+» → «Время суток». Выберите время, «Ежедневно» и «Запускать немедленно». Если доступно, выключите уведомление о запуске.")
                Text("2. Создайте автоматизацию и добавьте действие Submarine → «Проверить Яндекс Диск». Сохраните и проверьте запуск вручную.")
                Text("3. Для нескольких проверок создайте отдельную автоматизацию на каждое время. iOS может ограничить работу при блокировке или после принудительного закрытия приложения.")
                Button("Открыть «Команды»", systemImage: "arrow.up.forward.app") {
                    openURL(URL(string: "shortcuts://")!) { accepted in
                        if !accepted { openURL(URL(string: "https://apps.apple.com/app/id1462947752")!) }
                    }
                }
                Button("«Команды» в App Store", systemImage: "square.and.arrow.down") {
                    openURL(URL(string: "https://apps.apple.com/app/id1462947752")!)
                }
            }
            if let date = push.lastDiskCheck {
                LabeledContent("Последняя проверка", value: date.formatted(date: .numeric, time: .shortened))
            }
        } header: {
            Text("Проверка Яндекс Диска")
        } footer: {
            Text(mode == DiskBackgroundMode.economical.rawValue
                 ? "Submarine запрашивает проверку после выбранной паузы. Момент запуска определяет iOS."
                 : "Проверка выполняется при открытии приложения, по кнопке или по входящему пуш-сигналу.")
        }
        .task { diskReady = (try? DiskAccount.load()) != nil }
        .onChange(of: mode) { push.scheduleRefresh(replace: true) }
        .onChange(of: minutes) { push.scheduleRefresh(replace: true) }
    }
}

struct WebCompanionSettings: View {
    @ObservedObject private var relay = IOSPushRelay.shared
    @ObservedObject private var push = PushNotifications.shared
    @Environment(\.openURL) private var openURL
    @AppStorage("webPushSiteURL") private var site = Bundle.main.object(forInfoDictionaryKey: "SubmarinePushCompanionURL") as? String ?? ""
    @State private var error = ""
    @State private var companionCode = ""
    @State private var codeExpires: Date?
    @State private var showCode = true
    @State private var showRelay = false
    @State private var preparing = false

    var body: some View {
        OceanSettingsForm {
            Section {
                Label("Submarine Push", systemImage: "bell.badge.fill").font(.headline)
                Text("Используйте спутник как главную иконку Submarine на экране «Домой». Он принимает уведомления о новых событиях и звонках без профиля Apple Developer. Нажатие открывает полноценное приложение для ответа.")
                    .foregroundStyle(.secondary)
                if relay.webCompanion {
                    Label(relay.webSetupStatus, systemImage: relay.webConnected ? "checkmark.circle.fill" : "clock")
                        .foregroundStyle(relay.webConnected ? Color.green : Color.secondary)
                    Toggle("Получать уведомления", isOn: Binding(get: { PushNotifications.enabled }, set: { push.setEnabled($0) }))
                        .id(push.registration)
                }
            }
            Section("Установка на экран «Домой»") {
                TextField("HTTPS-адрес спутника", text: $site)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                Button {
                    guard !preparing, let address = IOSPushRelay.companionSite(site) else { return }
                    preparing = true
                    error = ""
                    Task {
                        defer { preparing = false }
                        do {
                            if relay.canRequestPairing { relay.requestPairing() }
                            let pending = try await relay.createCompanionCode(site: address)
                            companionCode = pending.code
                            codeExpires = pending.expires
                            showCode = true
                            copyCompanionCode()
                            openURL(address)
                        } catch {
                            self.error = "Не удалось подготовить код подключения. Проверьте профиль Submarine."
                        }
                    }
                } label: {
                    if preparing { ProgressView("Готовим код подключения…") }
                    else { Label("Создать PWA-спутник Submarine Push", systemImage: "plus.app.fill") }
                }
                .buttonStyle(OceanProminentActionStyle())
                .disabled(preparing || IOSPushRelay.companionSite(site) == nil)
                if IOSPushRelay.companionSite(site) == nil {
                    Text("Вставьте адрес опубликованного сайта Submarine Push. Адрес задаётся один раз.").font(.footnote).foregroundStyle(.secondary)
                }
                if !companionCode.isEmpty {
                    Text("Код скопирован в буфер обмена. Вставьте его в поле «Код подключения» спутника. Действует 20 минут.")
                        .foregroundStyle(.green)
                    Button("Скопировать код повторно", systemImage: "doc.on.clipboard", action: copyCompanionCode)
                    DisclosureGroup("Код подключения", isExpanded: $showCode) {
                        Text(companionCode).font(.system(.caption2, design: .monospaced))
                            .textSelection(.enabled).privacySensitive()
                    }
                }
                Text("1. В Safari нажмите «Поделиться» → «На экран „Домой“». В iOS 26 включите «Открыть как веб-приложение».\n2. Откройте Submarine Push на рабочем столе.\n3. Вставьте скопированный код и разрешите уведомления.\n4. Нажмите «Завершить подключение в Submarine».")
                    .foregroundStyle(.secondary)
                if !error.isEmpty { Text(error).foregroundStyle(.red) }
            }
            Section("Сервер уведомлений") {
                if relay.hasActiveTicket {
                    Label(relay.registrationConfirmed ? "Relay подключён" : "Билет Relay получен",
                          systemImage: relay.registrationConfirmed ? "checkmark.circle.fill" : "ticket")
                        .foregroundStyle(relay.registrationConfirmed ? Color.green : Color.secondary)
                    if !relay.webCompanion {
                        Text("Для получения пушей завершите установку спутника на экране «Домой».").foregroundStyle(.secondary)
                    }
                } else {
                    Text(relay.ticketExpired && !relay.pairingWaiting ? "Срок действия билета Relay истёк. Запросите подключение заново." : relay.status)
                        .foregroundStyle(.secondary)
                    Button("Подключить Firebase и Relay", systemImage: "link") { showRelay = true }
                }
                if relay.hasActiveTicket && relay.webCompanion {
                    Button("Проверить регистрацию спутника", systemImage: "arrow.clockwise") { relay.submitIfReady(force: true) }
                        .disabled(relay.webConnected)
                }
            }
        }
        .onAppear { restoreCompanionCode() }
        .onChange(of: site) { restoreCompanionCode() }
        .onChange(of: relay.webSetupStatus) { restoreCompanionCode() }
        .sheet(isPresented: $showRelay) {
            NavigationStack {
                PushNotificationSettings(compact: true)
                    .navigationTitle("Firebase и Relay")
                    .modifier(SettingsBackButton(close: { showRelay = false }))
            }
        }
    }
    private func restoreCompanionCode() {
        let pending = IOSPushRelay.companionSite(site).flatMap { relay.pendingCompanionCode(site: $0) }
        companionCode = pending?.code ?? ""
        codeExpires = pending?.expires
    }

    private func copyCompanionCode() {
        guard let codeExpires, codeExpires > .now, !companionCode.isEmpty else {
            error = "Код истёк. Нажмите кнопку создания спутника, чтобы получить новый."
            return
        }
        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: companionCode]],
                                       options: [.localOnly: true, .expirationDate: codeExpires])
        error = ""
    }
}
