import AVFoundation
import CommonCrypto
import CryptoKit
import Photos
import LocalAuthentication
import PhotosUI
import SwiftData
import SwiftUI
import UserNotifications
import UniformTypeIdentifiers
#if SUBMARINE_KMP
import SubmarineShared
#endif

struct OceanSettings: View {
    @ObservedObject var cloud: CloudSession
    @ObservedObject var network: NetworkDiagnostics
    @State private var page: Page?
    @State private var searching = false
    @State private var query = ""
    @State private var settingsHeaderHeight: CGFloat = 48
    @FocusState private var searchFocused: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("oceanPalette") private var palette = "ocean"
    @AppStorage("listWallpaper") private var wallpaper = true
    @AppStorage("listWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    private var colors = OceanColors()
    let reclaimedLeading: CGFloat
    let close: () -> Void

    init(cloud: CloudSession, network: NetworkDiagnostics, reclaimedLeading: CGFloat, close: @escaping () -> Void) {
        self.cloud = cloud
        self.network = network
        self.reclaimedLeading = reclaimedLeading
        self.close = close
    }

    private enum Page: String, CaseIterable, Identifiable {
        case quick, profile, general, appearance, privacy, notifications, calls, connection, about
        case wallpapers, macros, storage, network, profileInvitation, profileDisk, debug, messageAppearance
        var id: String { rawValue }

        var parent: Page? {
            switch self {
            case .profileInvitation, .profileDisk: .profile
            case .wallpapers, .messageAppearance: .appearance
            case .macros, .storage, .debug: .general
            case .network: .connection
            default: nil
            }
        }
        var depth: Int { parent == nil ? 1 : 2 }

        var searchTerms: String {
            switch self {
            case .debug: "debug debug mode diagnostics diagnostic log logs журнал логи отладка диагностика otladka diagnostika zhurnal"
            case .quick: "первый запуск разрешение микрофон камера фотографии пуши"
            case .profile: "аватар имя статус аккаунт выход импорт экспорт перенос профиль backup"
            case .profileInvitation: "поделиться ссылка QR постквантовое приглашение"
            case .profileDisk, .connection: "облако OAuth свободное место авторизация очередь история"
            case .general: "Запоминать последнюю камеру camera супер-зум открывать клавиатуру при ответе скрепка чаты категории избранное сортировка автоповорот прямое соединение кнопки голосовые вибрация плеер эквалайзер запись GIF гифки пауза прокрутка видео повтор yggdrasil WebRTC"
            case .appearance: "палитра светлая тёмная тема стекло размытие шрифт гирлянда подлодка ободок видеокружка пузырьки"
            case .messageAppearance: "меню сообщений коротким касанием удержание реакции реакция отдельно крупные сообщения пузырьки время объединять группировка минута"
            case .wallpapers: "обои яркость картинка свой фон"
            case .macros: "Яндекс расписания API ключ погода электричка станции котик осьминог девочка питомцы танец cat pet dancer octopus"
            case .storage: "GIF гифки очистка кэш память экспорт"
            case .privacy: "код пароль блокировка биометрия Face ID Touch ID шифрование хранение вложений кэш расшифрованные копии предпросмотр содержимое текст уведомлений"
            case .notifications: "баннеры способ доставки транспорт уведомления пуши Firebase Relay звук звонок сообщения фоновая доставка проверка диска команды автоматизация расписание быстрый обмен контактами PythonAnywhere приглашения"
            case .network: "интернет Google Яндекс доступность диагностика yggdrasil webRTC diagnostic diagnostics"
            case .calls: "ВКонтакте VK TURN авторизация звонки видео ретранслятор диагностика WebRTC STUN UDP доступность задержка"
            case .about: "версия лицензия разработчики"
            }
        }

        var label: (String, String, String) {
            switch self {
            case .debug: ("Debug-режим", "Диагностика и журнал", "ladybug")
            case .quick: ("Быстрая настройка", "Подключение и разрешения", "checklist")
            case .profile: ("Профиль", "Фото, имя и статус", "person.crop.circle")
            case .profileInvitation: ("Моё приглашение", "", "qrcode")
            case .profileDisk: ("Яндекс Диск", "", "externaldrive")
            case .general: ("Основные", "Чаты, приватность и хранилище", "slider.horizontal.3")
            case .appearance: ("Оформление", "Тема, шрифты и фон", "paintpalette")
            case .messageAppearance: ("Оформление сообщений", "Реакции, время и объединение сообщений", "bubble.left.and.bubble.right")
            case .wallpapers: ("Фоны", "Фон списка чатов и фон переписки", "photo.on.rectangle")
            case .macros: ("Макросы", "Погода, электрички и свои шаблоны", "curlybraces")
            case .storage: ("Хранилище", "Кэш вложений и библиотека GIF", "externaldrive")
            case .privacy: ("Безопасность и приватность", "Защита входа, видимость и уведомления", "lock")
            case .notifications: ("Уведомления и связь", "Сообщения, звонки и фоновая доставка", "bell")
            case .connection: ("Подключение", "Яндекс Диск и очередь отправки", "antenna.radiowaves.left.and.right")
            case .network: ("Проверка сети", "Доступность Google и Яндекс Диска", "network")
            case .calls: ("Звонки", "Видеосвязь, запись и входящие вызовы", "phone")
            case .about: ("О приложении", "Возможности Submarine и авторы", "info.circle")
            }
        }
    }

    var body: some View {
        ScreenSwap(page, depth: { $0?.depth ?? 0 }) { displayed in
            if let displayed {
                destination(displayed)
            } else {
                settingsList
            }
        }
        .modifier(OceanScene(wallpaper: wallpaper, brightness: brightness))
        .toolbar(.hidden, for: .navigationBar)
    }

    private var matchingPages: [Page] {
        let terms = query.split(whereSeparator: \.isWhitespace)
        let pages = Page.allCases.filter { $0 != .profileDisk }
        guard !terms.isEmpty else { return pages.filter { $0.parent == nil } }
        return pages.filter { page in
            let text = [page.label.0, page.label.1, page.searchTerms].joined(separator: " ")
            return terms.allSatisfy { text.localizedStandardContains(String($0)) }
        }
    }

    private func toggleSearch() {
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) {
            searching.toggle()
            if !searching { query = "" }
        }
        searchFocused = searching
    }

    private var settingsList: some View {
#if SUBMARINE_KMP
        SharedSettingsHome(palette: palette, destinations: Page.allCases.filter { $0 != .profileDisk }.map {
            SettingsDestination(key: $0.rawValue, title: $0.label.0, subtitle: $0.label.1,
                                searchTerms: $0.searchTerms, root: $0.parent == nil)
        }, open: { key in
            if let destination = Page(rawValue: key) { self.page = destination }
        }, back: close)
        .oceanSettingsTopFade(shade: colors.scheme == .dark ? 0.28 : 0.13)
        .ignoresSafeArea(.container, edges: .bottom)
#else
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("Настройки").font(colors.font(.largeTitle, weight: .semibold))
                    .accessibilityAddTraits(.isHeader)
                if searching {
                    HStack(spacing: 10) {
                        Image(systemName: "magnifyingglass").accessibilityHidden(true)
                        TextField("Поиск по настройкам", text: $query)
                            .focused($searchFocused)
                            .submitLabel(.search)
                            .onSubmit { searchFocused = false }
                        if !query.isEmpty {
                            Button { query = "" } label: { Image(systemName: "xmark.circle.fill") }
                                .buttonStyle(.plain)
                                .accessibilityLabel("Очистить поиск")
                        }
                    }
                    .padding(.horizontal, 14).frame(minHeight: 44)
                    .oceanGlass(in: Capsule(), tint: colors.raised, role: .control)
                    .transition(.move(edge: .top).combined(with: .opacity))
                }
                let results = matchingPages
                if results.isEmpty {
                    ContentUnavailableView.search(text: query)
                }
                ForEach(results) { result in
                    Button {
                        searchFocused = false
                        page = result
                    } label: {
                        HStack(spacing: 18) {
                            Image(systemName: result.label.2)
                                .foregroundStyle(colors.accent)
                                .frame(width: 24)
                                .accessibilityHidden(true)
                            VStack(alignment: .leading, spacing: 6) {
                                Text(result.label.0).font(colors.font(.headline, weight: .medium))
                                    .foregroundStyle(colors.foreground)
                                Text(result.label.1).font(colors.font(.footnote))
                                    .foregroundStyle(colors.secondary)
                            }
                            Spacer(minLength: 0)
                            Image(systemName: "chevron.right")
                                .font(.footnote.weight(.semibold))
                                .foregroundStyle(colors.secondary)
                                .accessibilityHidden(true)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(18)
                        .background {
                            let shape = RoundedRectangle(cornerRadius: 24)
                            shape.fill(colors.surface.mix(with: colors.accent, by: colors.scheme == .light ? 0.15 : 0.08))
                                .overlay { shape.strokeBorder(colors.accent.opacity(0.18), lineWidth: 1) }
                        }
                        .contentShape(RoundedRectangle(cornerRadius: 24))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.leading, reclaimedLeading > 0 ? 12 : 24)
            .padding(.trailing, 24)
            .padding(.top, 24)
            .padding(.bottom, 44)
        }
        .scrollClipDisabled(reclaimedLeading > 0)
        .oceanSettingsTopFade(shade: colors.scheme == .dark ? 0.28 : 0.13)
        .ignoresSafeArea(.container, edges: .bottom)
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .top, spacing: 0) { pageHeader(title: nil, search: toggleSearch, back: close) }
        .toolbar(.hidden, for: .navigationBar)
#endif
    }

    private func pageHeader(title: String?, search: (() -> Void)? = nil, back: @escaping () -> Void) -> some View {
        HStack(spacing: 10) {
            Button(action: back) {
                Label("Назад", systemImage: "chevron.backward")
                    .font(colors.font(.subheadline, weight: .medium))
                    .padding(.horizontal, 12)
                    .frame(minHeight: 40)
                    .foregroundStyle(colors.foreground)
                    .oceanGlass(in: Capsule(), tint: colors.raised.mix(with: colors.accent, by: 0.28), role: .control)
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            if let title {
                Text(title).font(colors.font(.headline, weight: .semibold))
                    .lineLimit(1).minimumScaleFactor(0.75)
                    .accessibilityAddTraits(.isHeader)
            }
            Spacer(minLength: 0)
            if let search {
                Button(action: search) {
                    Image(systemName: searching ? "xmark" : "magnifyingglass")
                        .font(colors.font(.subheadline, weight: .semibold))
                        .frame(width: 44, height: 44)
                        .foregroundStyle(colors.foreground)
                        .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(searching ? "Закрыть поиск" : "Поиск по настройкам")
            }
        }
        .padding(.leading, reclaimedLeading > 0 ? 12 : 24)
        .padding(.trailing, 12)
        .padding(.vertical, 4)
    }

    private func destination(_ page: Page) -> some View {
        GeometryReader { viewport in
            let top = settingsHeaderHeight + viewport.safeAreaInsets.top
            ZStack(alignment: .top) {
                settingsContent(page, panelWidth: viewport.size.width)
                    .environment(\.settingsScrollInsets, .init(top: top, bottom: viewport.safeAreaInsets.bottom))
                    .ignoresSafeArea(.container, edges: .vertical)
                pageHeader(title: page == .debug ? Page.general.label.0 : page.label.0) { self.page = page == .debug ? nil : page.parent }
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { settingsHeaderHeight = $0 }
            }
        }
        .toolbar(.hidden, for: .navigationBar)
    }

    @ViewBuilder private func settingsContent(_ page: Page, panelWidth: CGFloat) -> some View {
        switch page {
        case .quick: QuickSetupView(cloud: cloud, network: network)
        case .profile:
            OceanProfile(cloud: cloud,
                         openInvitation: { self.page = .profileInvitation },
                         openDisk: { self.page = .profileDisk })
        case .profileInvitation: MyInvitation(cloud: cloud)
        case .profileDisk: DiskSettings(cloud: cloud)
        case .general, .debug:
            OceanGeneral(panelWidth: panelWidth, openStorage: { self.page = .storage },
                         openMacros: { self.page = .macros }, focusDebug: page == .debug)
        case .appearance: OceanAppearance { self.page = .wallpapers }
        case .messageAppearance: OceanSettingsForm { MessageAppearanceSettings() }
        case .wallpapers: OceanWallpapers()
        case .macros: ComposerMacroSettings()
        case .storage: MediaStorageSettings { self.page = .connection }
        case .privacy: OceanPrivacy()
        case .notifications: PushNotificationSettings(cloud: cloud)
        case .connection: DiskSettings(cloud: cloud, openNetwork: { self.page = .network })
        case .network: NetworkDetails(network: network, cloud: cloud)
        case .calls: VKTurnSettingsView(showCallSettings: true)
        case .about: OceanAbout()
        }
    }
}

#if SUBMARINE_KMP
private struct SharedSettingsHome: UIViewControllerRepresentable {
    let palette: String
    let destinations: [SettingsDestination]
    let open: (String) -> Void
    let back: () -> Void

    final class Coordinator: NSObject, SettingsActions {
        var owner: SharedSettingsHome

        init(_ owner: SharedSettingsHome) { self.owner = owner }
        func open(key: String) { owner.open(key) }
        func back() { owner.back() }
    }

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIViewController(context: Context) -> UIViewController {
        SettingsViewControllerKt.settingsViewController(palette: palette, destinations: destinations,
                                                         actions: context.coordinator)
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {
        context.coordinator.owner = self
    }
}
#endif

struct QuickSetupView: View {
    @ObservedObject var cloud: CloudSession
    @ObservedObject var network: NetworkDiagnostics
    private let onFinish: (() -> Void)?
    private var initialSetup: Bool { onFinish != nil }
    private var colors = OceanColors()

    init(cloud: CloudSession, network: NetworkDiagnostics, onFinish: (() -> Void)? = nil) {
        self.cloud = cloud
        self.network = network
        self.onFinish = onFinish
    }

    @ObservedObject private var push = PushNotifications.shared
    @ObservedObject private var relay = IOSPushRelay.shared
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL
    @AppStorage("profileName") private var name = ""
    @AppStorage("quickSetupCompleted") private var stored = ""
    @State private var permissions: Set<Step> = []
    @State private var showDiskSetup = false
    @State private var showInvitation = false
    @State private var showPushSetup = false
    @State private var showCompanionSetup = false
    @State private var showSharedHostingSetup = false
    @State private var contactHostingRecord: GroupJoinHostingRecord?
    private var contactHostingReady: Bool { contactHostingRecord != nil }
    @State private var contactSetupIssue = ""
    @State private var contactExpiryChecking = false

    private enum Step: String, CaseIterable {
        case profile, disk, microphone, camera, photos, notifications, pushService, pushCompanion, network, invitation, turn
    }

    var body: some View {
        OceanSettingsForm(onboarding: initialSetup) {
            Section {
                if initialSetup {
                    Text("Подключите Яндекс Диск для обмена сообщениями. Разрешения, пуши и звонки можно настроить позже.")
                        .foregroundStyle(.secondary)
                }
                ProgressView(value: Double(completed.count), total: Double(Step.allCases.count)) {
                    Text("Пройдено \(completed.count) из \(Step.allCases.count)")
                        .font(.subheadline)
                }
            } header: {
                if initialSetup {
                    Text("Первоначальная настройка")
                        .font(colors.font(.largeTitle, weight: .semibold))
                        .foregroundStyle(colors.foreground)
                        .textCase(nil)
                        .accessibilityAddTraits(.isHeader)
                }
            }
            Section("1. Профиль и папка обмена") {
                if initialSetup { row(.profile, "Профиль: \(name)") }
                else { step(.profile, "Указать имя профиля") { OceanProfile(cloud: cloud) } }
                Button { showDiskSetup = true } label: { row(.disk, "Подключить Яндекс Диск") }
            }
            Section("2. Микрофон, камера и фотографии") {
                permission(.microphone, "Разрешить микрофон") {
                    let status = AVAudioApplication.shared.recordPermission
                    if status == .denied { openSettings() }
                    else { _ = await AVAudioApplication.requestRecordPermission() }
                }
                permission(.camera, "Разрешить камеру") {
                    if AVCaptureDevice.authorizationStatus(for: .video) == .denied { openSettings() }
                    else { _ = await AVCaptureDevice.requestAccess(for: .video) }
                }
                permission(.photos, "Разрешить доступ к фотографиям") {
                    if PHPhotoLibrary.authorizationStatus(for: .readWrite) == .denied { openSettings() }
                    else { _ = await PHPhotoLibrary.requestAuthorization(for: .readWrite) }
                }
            }
            Section("Уведомления") {
                permission(.notifications, "Разрешить уведомления") {
                    let center = UNUserNotificationCenter.current()
                    let settings = await center.notificationSettings()
                    if settings.authorizationStatus == .denied { openSettings() }
                    else { await push.requestPermission() }
                }
            }
            Section("Пуш-уведомления") {
                Button { showPushSetup = true } label: { row(.pushService, "Подготовить пуши") }
                Button { showCompanionSetup = true } label: { row(.pushCompanion, "Создать PWA-спутник Submarine Push") }
                Text("Уведомления и запуск Submarine с домашнего экрана без платного аккаунта разработчика.")
                    .font(.footnote).foregroundStyle(.secondary)
                if relay.webCompanion || PushNotifications.nativeAPNSEnabled {
                    Text(push.registration).foregroundStyle(.secondary)
                }
                if relay.registrationConfirmed {
                    Label("Relay подключён", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                } else {
                    Text(relay.hasActiveTicket && !relay.webCompanion && !PushNotifications.nativeAPNSEnabled ? "Билет Relay получен. Подключите Submarine Push." : relay.status).foregroundStyle(.secondary)
                }
            }
            DiskBackgroundSettings()
            Section("3. Соединение и первое приглашение") {
                step(.network, "Проверить сеть") { NetworkDetails(network: network, cloud: cloud) }
                Button { showInvitation = true } label: { row(.invitation, "Создать приглашение") }
                Button {
                    showSharedHostingSetup = true
                } label: {
                    Label("PythonAnywhere для групп и контактов",
                          systemImage: contactHostingReady ? "checkmark.circle.fill" : "server.rack")
                }.disabled(cloud.identityID == nil)
                if let record = contactHostingRecord {
                    if let days = record.remainingDays {
                        LabeledContent("Осталось дней серверу", value: String(max(0, days)))
                    }
                    if let due = record.renewalDue {
                        LabeledContent("Автопродление", value: due.formatted(date: .abbreviated, time: .omitted))
                    }
                    if let issue = record.renewalIssue {
                        Text(issue).font(.footnote).foregroundStyle(.orange)
                    }
                }
                Text("Дополнительно: облачная ссылка с обратной заявкой создаёт контакт у обеих сторон после подтверждения.")
                    .font(.footnote).foregroundStyle(.secondary)
                if !contactSetupIssue.isEmpty { Text(contactSetupIssue).font(.footnote).foregroundStyle(.secondary) }
            }
            Section("4. VK TURN") {
                step(.turn, "Подготовить VK TURN для звонков") {
                    VKTurnSettingsView().onDisappear { refresh() }
                }
            }
            if let onFinish {
                Section {
                    Button("Перейти к чатам", action: onFinish)
                        .buttonStyle(OnboardingActionStyle())
                        .frame(maxWidth: .infinity)
                        .listRowBackground(Color.clear)
                        .listRowSeparator(.hidden)
                }
            }
        }
        .sheet(isPresented: $showDiskSetup) {
            NavigationStack {
                DiskSettings(cloud: cloud)
                    .navigationBarTitleDisplayMode(.inline)
                    .modifier(SettingsBackButton(close: { showDiskSetup = false }))
            }
        }
        .sheet(isPresented: $showPushSetup) {
            NavigationStack {
                PushNotificationSettings(compact: true)
                    .navigationTitle("Подготовить пуши")
                    .navigationBarTitleDisplayMode(.inline)
                    .modifier(SettingsBackButton(close: { showPushSetup = false }))
            }
        }
        .sheet(isPresented: $showCompanionSetup) {
            NavigationStack {
                WebCompanionSettings().navigationTitle("Submarine Push")
                    .navigationBarTitleDisplayMode(.inline)
                    .modifier(SettingsBackButton(close: { showCompanionSetup = false }))
            }
        }
        .sheet(isPresented: $showSharedHostingSetup, onDismiss: { contactHostingRecord = cloud.sharedHosting }) {
            GroupJoinHostingSettings(group: cloud.contactHostingKey, initial: cloud.prepareSharedHosting(), contact: true, shared: true)
        }
        .sheet(isPresented: $showInvitation) {
            NavigationStack {
                MyInvitation(cloud: cloud) { mark(.invitation) }
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("Назад") { showInvitation = false } }
                    }
            }
        }
        .onAppear { contactHostingRecord = cloud.sharedHosting; refresh() }
        .task { await refreshPersonalServerExpiry(force: false) }
        .onChange(of: scenePhase) {
            if scenePhase == .active {
                refresh()
                Task { await refreshPersonalServerExpiry(force: false) }
            }
        }
        .onChange(of: name) { refresh() }
        .onChange(of: relay.registered, initial: true) { _, ready in
            if ready {
                mark(.pushService)
                if relay.webCompanion { mark(.pushCompanion) }
            }
        }
        .onChange(of: cloud.diskSignedIn) { refresh() }
        .onChange(of: network.access) {
            if network.access == .google || network.access == .diskOnly { mark(.network) }
        }
    }

    private func refreshPersonalServerExpiry(force: Bool) async {
        guard !contactExpiryChecking, let record = cloud.sharedHosting, record.user != nil, record.token != nil else { return }
        contactExpiryChecking = true
        defer { contactExpiryChecking = false }
        do { contactHostingRecord = try await cloud.refreshContactHostingExpiry(force: force); contactSetupIssue = "" }
        catch { contactSetupIssue = error.localizedDescription }
    }

    private var completed: Set<Step> {
        Set(stored.split(separator: ",").compactMap { Step(rawValue: String($0)) })
    }

    private func mark(_ step: Step) {
        saveProgress(completed.union([step]))
    }

    private func refresh() {
        let photoStatus = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        permissions = Set([
            AVAudioApplication.shared.recordPermission == .granted ? Step.microphone : nil,
            AVCaptureDevice.authorizationStatus(for: .video) == .authorized ? .camera : nil,
            photoStatus == .authorized || photoStatus == .limited ? .photos : nil
        ].compactMap { $0 })
        Task {
            let state = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
            if state == .authorized || state == .provisional {
                permissions.insert(.notifications)
                mark(.notifications)
            }
        }
        let config = try? VKTurnRecord.load()
        let vkReady = config?.enabled == true && config?.configuration?.isValid(at: .now) == true
        var verified = completed.union(permissions)
        if !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { verified.insert(.profile) }
        if cloud.diskSignedIn { verified.insert(.disk) }
        if network.access == .google || network.access == .diskOnly { verified.insert(.network) }
        if vkReady { verified.insert(.turn) }
        saveProgress(verified)
    }

    private func saveProgress(_ steps: Set<Step>) {
        let value = steps.map(\.rawValue).sorted().joined(separator: ",")
        if value != stored { stored = value }
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
    }

    private func step<Destination: View>(_ item: Step, _ title: String,
                                         @ViewBuilder destination: @escaping () -> Destination) -> some View {
        NavigationLink {
            destination().modifier(SettingsBackButton()).onDisappear { refresh() }
        } label: { row(item, title) }
    }

    private func permission(_ item: Step, _ title: String, request: @escaping () async -> Void) -> some View {
        Button {
            Task { await request(); refresh() }
        } label: { row(item, title) }
          .disabled(permissions.contains(item))
    }

    private func row(_ item: Step, _ title: String) -> some View {
        HStack {
            Text(title)
            Spacer()
            if completed.contains(item) {
                Image(systemName: "checkmark.circle.fill").foregroundStyle(.green).accessibilityLabel("Пройдено")
            }
        }
    }
}

private struct SettingsScrollInsets {
    let top: CGFloat
    let bottom: CGFloat
}

private struct SettingsScrollInsetsKey: EnvironmentKey {
    static let defaultValue: SettingsScrollInsets? = nil
}

private extension EnvironmentValues {
    var settingsScrollInsets: SettingsScrollInsets? {
        get { self[SettingsScrollInsetsKey.self] }
        set { self[SettingsScrollInsetsKey.self] = newValue }
    }
}

struct OceanSettingsForm<Content: View>: View {
    private var colors = OceanColors()
    @Environment(\.outerWallpaperViewport) private var viewport
    @Environment(\.settingsScrollInsets) private var inheritedScrollInsets
    @AppStorage("listWallpaper") private var wallpaper = true
    @AppStorage("listWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @AppStorage("customListWallpaper") private var customWallpaper = ""
    @State private var onboardingFade: CGFloat = 0
    private let onboarding: Bool
    private let standalone: Bool
    private let content: Content
    private var scrollInsets: SettingsScrollInsets? { standalone ? nil : inheritedScrollInsets }

    init(onboarding: Bool = false, standalone: Bool = false, @ViewBuilder content: () -> Content) {
        self.onboarding = onboarding
        self.standalone = standalone
        self.content = content()
    }

    var body: some View {
        GeometryReader { geometry in
            form(bottomInset: scrollInsets?.bottom ?? geometry.safeAreaInsets.bottom)
                .ignoresSafeArea(.container, edges: .bottom)
        }
    }

    private func form(bottomInset: CGFloat) -> some View {
        let surface = colors.background.mix(with: colors.accent, by: colors.scheme == .light ? 0.12 : 0.09)
        return Form {
            if let scrollInsets {
                Color.clear
                    .frame(height: scrollInsets.top)
                    .listRowInsets(.init())
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
                    .accessibilityHidden(true)
            }
            Group { content }
                .listRowBackground(
                    LinearGradient(colors: [surface.mix(with: colors.accent, by: 0.045), surface],
                                   startPoint: .leading, endPoint: .trailing)
                )
                .listRowSeparatorTint(colors.accent.opacity(0.19))
        }
        .formStyle(.grouped)
        .defaultScrollAnchor(.top, for: .initialOffset)
        .defaultScrollAnchor(.top, for: .sizeChanges)
        .toggleStyle(OceanSettingsSwitchStyle())
        .scrollContentBackground(.hidden)
        .contentMargins(.top, scrollInsets == nil ? 24 : 0, for: .scrollContent)
        .contentMargins(.bottom, bottomInset + 16, for: .scrollContent)
        .onScrollGeometryChange(for: CGFloat.self) { geometry in
            onboarding ? min(64, max(0, geometry.contentOffset.y + geometry.contentInsets.top)) : 0
        } action: { _, depth in onboardingFade = depth }
        .oceanSettingsTopFade(depth: onboarding ? onboardingFade : (scrollInsets?.top ?? 38),
                              shade: colors.scheme == .dark ? 0.28 : 0.13)
        .background {
            colors.background.opacity(viewport == nil ? 1 : 0.82)
                .ignoresSafeArea()
        }
        .tint(colors.accent)
        .toolbarBackground(.hidden, for: .navigationBar)
        // A presented submenu has its own navigation bar and safe area.
        .environment(\.settingsScrollInsets, nil)
    }
}

private struct OceanSettingsSwitchStyle: ToggleStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var isEnabled
    private var colors = OceanColors()

    func makeBody(configuration: Configuration) -> some View {
        let on = configuration.isOn
        let idleTrack = colors.scheme == .light ? colors.raised.mix(with: colors.secondary, by: 0.20) : colors.raised
        let track = on ? colors.accent : idleTrack
        let outline = on ? colors.accent : colors.secondary
        return Button {
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.2)) {
                configuration.isOn.toggle()
            }
        } label: {
            HStack(spacing: 14) {
                configuration.label
                Spacer(minLength: 0)
                Capsule()
                    .fill(LinearGradient(colors: [track.mix(with: .white, by: 0.12), track],
                                         startPoint: .top, endPoint: .bottom))
                    .overlay { Capsule().strokeBorder(outline.opacity(0.55), lineWidth: 1) }
                    .overlay(alignment: on ? .trailing : .leading) {
                        Circle()
                            .fill(on ? colors.accentForeground : colors.foreground)
                            .overlay {
                                Image(systemName: on ? "checkmark" : "minus")
                                    .font(.system(size: 9, weight: .semibold))
                                    .foregroundStyle(on ? colors.accent : colors.raised)
                            }
                            .padding(3)
                    }
                    .frame(width: 48, height: 28)
                    .opacity(isEnabled ? 1 : 0.45)
                    .accessibilityHidden(true)
            }
            .frame(minHeight: 34)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityRepresentation { Toggle(configuration).toggleStyle(.switch) }
    }
}

struct SettingsChoices<Value: Hashable, Options: View>: View {
    private let title: String?
    @Binding private var selection: Value
    private let options: Options

    init(_ title: String?, selection: Binding<Value>, @ViewBuilder options: () -> Options) {
        self.title = title
        _selection = selection
        self.options = options()
    }

    var body: some View {
        if let title {
            Section {
                choices
            } header: {
                Text(title)
            }
        } else {
            choices
        }
    }

    private var choices: some View {
        Picker(title ?? "", selection: $selection) { options }
            .labelsHidden()
            .pickerStyle(.inline)
    }

}

struct SettingsBackButton: ViewModifier {
    @Environment(\.dismiss) private var dismiss
    let close: (() -> Void)?
    let leadingOffset: CGFloat
    private var colors = OceanColors()
    @AppStorage("listWallpaper") private var wallpaper = true
    @AppStorage("listWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @AppStorage("customListWallpaper") private var customWallpaper = ""

    init(close: (() -> Void)? = nil, leadingOffset: CGFloat = 0) {
        self.close = close
        self.leadingOffset = leadingOffset
    }

    func body(content: Content) -> some View {
        content.environment(\.settingsScrollInsets, nil)
            .background {
                OceanBackground(wallpaper: wallpaper, brightness: brightness, custom: customWallpaper)
                    .ignoresSafeArea(.container)
            }
            .navigationBarBackButtonHidden()
            .toolbar(.visible, for: .navigationBar)
            .toolbarBackground(.hidden, for: .navigationBar)
            .toolbar {
                #if compiler(>=6.2)
                if #available(iOS 26.0, *) {
                    ToolbarItem(placement: .topBarLeading) { backButton }
                        .sharedBackgroundVisibility(.hidden)
                } else {
                    ToolbarItem(placement: .topBarLeading) { backButton }
                }
                #else
                ToolbarItem(placement: .topBarLeading) { backButton }
                #endif
            }
    }

    private var backButton: some View {
        Button {
            if let close { close() }
            else { dismiss() }
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "chevron.backward")
                Text("Назад")
            }
            .font(colors.font(.subheadline, weight: .medium))
            .padding(.horizontal, 12)
            .frame(minHeight: 34)
            .foregroundStyle(colors.foreground)
            .oceanGlass(in: Capsule(), tint: colors.raised.mix(with: colors.accent, by: 0.28), role: .control, liveBackdrop: true)
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .offset(x: leadingOffset)
    }
}

struct OceanProfile: View {
    @ObservedObject var cloud: CloudSession
    var openInvitation: (() -> Void)? = nil
    var openDisk: (() -> Void)? = nil

    init(cloud: CloudSession) { self.cloud = cloud }
    @AppStorage("profileName") private var name = ""
    @AppStorage("profileSignedOut") private var profileSignedOut = false
    @AppStorage("profileStatus") private var status = "На своей волне 🌊"
    @AppStorage("profileAvatar") private var avatar = Data()
    @AppStorage("secretNicknameColor") private var nicknameTint = -1
    private var colors = OceanColors()
    @State private var item: PhotosPickerItem?
    @State private var issue = ""
    @State private var confirmSignOut = false
    @State private var showExport = false
    @State private var showImportInfo = false
    @Query(sort: \Contact.name) private var contacts: [Contact]

    init(cloud: CloudSession, openInvitation: (() -> Void)? = nil, openDisk: (() -> Void)? = nil) {
        self.cloud = cloud
        self.openInvitation = openInvitation
        self.openDisk = openDisk
    }

    var body: some View {
        OceanSettingsForm {
            Section("Мой профиль") {
                PhotosPicker(selection: $item, matching: .images) {
                    HStack(spacing: 12) {
                        if let picture = UIImage(data: avatar) {
                            Image(uiImage: picture).resizable().scaledToFill().frame(width: 48, height: 48).clipShape(Circle())
                        } else {
                            Image(systemName: "person.fill").font(.system(size: 23, weight: .medium))
                                .foregroundStyle(colors.accent)
                                .frame(width: 48, height: 48)
                                .background(colors.avatarSurface, in: Circle())
                        }
                        Text("Фото профиля")
                    }
                }
                if !avatar.isEmpty { Button("Удалить фото", role: .destructive) { avatar = Data() } }
                TextField("Имя", text: $name).foregroundStyle(nicknameColor(nicknameTint, fallback: colors.foreground, light: colors.scheme == .light))
                TextField("Статус", text: $status)
            }
            Section("Приглашение") {
                if let openInvitation {
                    profileLink("Моё приглашение", action: openInvitation)
                } else {
                    NavigationLink("Моё приглашение") { MyInvitation(cloud: cloud) }
                }
                if let openDisk {
                    profileLink("Яндекс Диск", action: openDisk)
                } else {
                    NavigationLink("Яндекс Диск") { DiskSettings(cloud: cloud) }
                }
            }
            Section {
                Button("Экспорт профиля и ключей", systemImage: "square.and.arrow.up") { showExport = true }
                    .disabled(cloud.identityID == nil || cloud.store == nil)
                Button("Импортировать профиль", systemImage: "square.and.arrow.down") { showImportInfo = true }
            } header: {
                Text("Перенос аккаунта")
            } footer: {
                Text("Защищённая паролем копия профиля, ключей, контактов и групп. История и файлы переписки в архив не входят.")
            }
            if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
            Section {
                Button("Выйти из профиля", role: .destructive) { confirmSignOut = true }
            }
        }
        .sheet(isPresented: $showExport) {
            ProfileTransferView(capture: { try ArchivedProfile.capture(cloud: cloud, contacts: contacts) })
        }
        .alert("Импорт профиля", isPresented: $showImportInfo) {
            Button("Понятно", role: .cancel) {}
        } message: {
            Text("На новом iPhone при первом запуске выберите «Импортировать профиль» и укажите сохранённый файл. На этом устройстве уже есть профиль и переписка.")
        }
        .confirmationDialog("Выйти из профиля?", isPresented: $confirmSignOut, titleVisibility: .visible) {
            Button("Выйти из профиля", role: .destructive) {
                cloud.packetCleanup.cancel()
                profileSignedOut = true
            }
            Button("Отмена", role: .cancel) {}
        } message: {
            Text("Обмен приостановится до следующего входа. Профиль и переписка сохранятся на устройстве.")
        }
        .onChange(of: status) { UserDefaults.standard.set(Date(), forKey: "profileStatusChangedAt") }
        .task(id: item) {
            guard let item else { return }
            do {
                guard let data = try await item.loadTransferable(type: Data.self), let image = UIImage(data: data)
                else { throw ImportError.invalid }
                let size = image.size
                guard size.width > 0, size.height > 0 else { throw ImportError.invalid }
                let factor = min(1, 200 / max(size.width, size.height))
                let target = CGSize(width: size.width * factor, height: size.height * factor)
                let format = UIGraphicsImageRendererFormat()
                format.scale = 1
                let scaled = UIGraphicsImageRenderer(size: target, format: format).image { _ in
                    image.draw(in: CGRect(origin: .zero, size: target))
                }
                guard let data = scaled.jpegData(compressionQuality: 0.75) else { throw ImportError.invalid }
                avatar = data
            } catch is CancellationError {} catch {
                issue = error.localizedDescription
            }
        }
    }
    private func profileLink(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(title)
                Spacer()
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold))
                    .foregroundStyle(colors.secondary).accessibilityHidden(true)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

}

private struct OceanGeneral: View {
    let panelWidth: CGFloat
    @ScaledMetric(relativeTo: .body) private var singleLineWidth: CGFloat = 385
    let openStorage: () -> Void
    let openMacros: () -> Void
    var focusDebug = false
    @AppStorage("diagnosticJournalEnabled") private var diagnostic = false
    @State private var showJournal = false

    @AppStorage("showSavedChat") private var showSaved = true
    @Query(sort: \Contact.name) private var contacts: [Contact]
    @State private var folders = false
    @AppStorage("autoRotateScreen") private var autoRotate = true
    @AppStorage("sendReadReceipts") private var read = true
    @AppStorage("showPendingCount") private var pending = false
    @AppStorage("publishOnlinePresence") private var publishPresence = true
    @AppStorage("loopHistoryMedia") private var loopHistoryMedia = true
    @AppStorage("pauseGIFWhileScrolling") private var pauseGIFWhileScrolling = false
    @AppStorage("showContactPresence") private var showPresence = true

    var body: some View {
        ScrollViewReader { reader in
        OceanSettingsForm {
            Section("Список чатов") {
                Toggle("Показывать «Сохранённое»", isOn: $showSaved)
                FolderVisibilitySettings()
                Button("Управление категориями", systemImage: "folder.badge.gearshape") { folders = true }
                Toggle(isOn: $pending) {
                    // Form temporarily proposes a narrower row while the previous screen is removed.
                    let fits = panelWidth >= singleLineWidth
                    Text(fits ? "Показывать счётчик очереди" : "Показывать счётчик\nочереди")
                        .font(.body)
                        .fixedSize(horizontal: fits, vertical: true)
                        .layoutPriority(1)
                        .accessibilityLabel("Показывать счётчик очереди")
                }
            }
            Section {
                Toggle("Автоповорот экрана", isOn: $autoRotate)
            } header: {
                Text("Поворот экрана")
            } footer: {
                Text("Учитывает настройку поворота iOS. При выключении сохраняет текущую ориентацию.")
            }
            Section("Приватность") {
                Toggle("Отправлять подтверждения прочтения", isOn: $read)
                Toggle("Показывать активность контактов", isOn: $showPresence)
                Toggle("Сообщать контактам, что я в сети", isOn: $publishPresence)
            }
            DeliverySettings()
            GeneralMediaSettings()
            Section("Воспроизведение в истории") {
                Toggle("Повторять GIF и видеокружки в истории", isOn: $loopHistoryMedia)
                Toggle("Приостанавливать GIF при прокрутке", isOn: $pauseGIFWhileScrolling)
            }
            Section("Диагностика") {
                Toggle("Debug-режим", isOn: $diagnostic).id("diagnosticMode")
                Button("Открыть журнал", systemImage: "doc.text") { showJournal = true }
                Button("Копировать журнал", systemImage: "doc.on.doc") {
                    UIPasteboard.general.string = DiagnosticJournal.shared.entries.joined(separator: "\n")
                }
                Button("Очистить журнал", systemImage: "trash") { DiagnosticJournal.shared.clear() }
            }
            Section("Медиа и хранилище") {
                Button("Хранилище", systemImage: "externaldrive", action: openStorage)
                Button("Макросы", systemImage: "curlybraces", action: openMacros)
            }
        }
        .task(id: focusDebug) {
            guard focusDebug else { return }
            try? await Task.sleep(for: .milliseconds(150))
            withAnimation(.easeInOut(duration: 0.3)) { reader.scrollTo("diagnosticMode", anchor: .center) }
        }
        }
        .sheet(isPresented: $showJournal) {
            NavigationStack {
                ScrollView {
                    Text(DiagnosticJournal.shared.entries.isEmpty ? "Журнал пока пуст" : DiagnosticJournal.shared.entries.joined(separator: "\n"))
                        .font(.system(.footnote, design: .monospaced)).textSelection(.enabled).padding()
                }
                .navigationTitle("Журнал диагностики")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { showJournal = false } } }
            }
        }
        .sheet(isPresented: $folders) { FolderSettings(contacts: contacts) }
    }
}

private struct MessageAppearanceSettings: View {
    @AppStorage("bubbleStyle") private var bubble = "round"
    @AppStorage("showEachMessageTime") private var showEachTime = true
    @AppStorage("separateReactions") private var separateReactions = true
    @AppStorage("largeReactions") private var largeReactions = false
    @AppStorage("classicMessageMenu") private var classicMessageMenu = false
    @AppStorage("tapMessageMenu") private var tapMessageMenu = true

    var body: some View {
        SettingsChoices("Пузырьки сообщений", selection: $bubble) {
            Text("Округлые").tag("round")
            Text("С уголком").tag("corner")
            Text("Объединять за минуту").tag("grouped")
        }
        Section("Сообщения") {
            Toggle("Показывать время каждого сообщения", isOn: $showEachTime).disabled(bubble != "grouped")
            Toggle("Реакции отдельно под сообщением", isOn: $separateReactions)
            Toggle("Крупные реакции", isOn: $largeReactions)
            Toggle("Меню сообщений коротким касанием", isOn: $tapMessageMenu)
            Text("При выключении удерживайте сообщение, чтобы открыть меню.")
                .font(.footnote).foregroundStyle(.secondary)
            Toggle("Классическое меню сообщений", isOn: $classicMessageMenu)
        }
    }
}

private struct OceanAppearance: View {
    let openWallpapers: () -> Void
    @AppStorage("unreadCardWater") private var unreadCardWater = true
    @AppStorage("redUnreadBadges") private var redUnreadBadges = true
    @AppStorage("secretAppearance") private var secret = false
    private var colors = OceanColors()
    @AppStorage("oceanTheme") private var theme = "dark"
    @AppStorage("oceanPalette") private var palette = "ocean"
    @AppStorage("pixelSubmarine") private var pixel = false
    @AppStorage("animateCompactSubmarine") private var animateCompact = true
    @AppStorage("submarinePorthole") private var porthole = PortholeStyle.thin.rawValue
    @AppStorage("showConnectionBezel") private var showBezel = true
    @AppStorage("connectionBezelMinutes") private var bezelMinutes = 180
    @AppStorage("fontScale") private var fontScale = 1.0
    @AppStorage("fontDesign") private var design = "system"
    @AppStorage("boldText") private var bold = false
    @AppStorage("interfaceBlurEnabled") private var blurEnabled = true
    @AppStorage("interfaceBlur") private var blur = 8.0
    @AppStorage("glassStyle") private var glassStyle = GlassStyle.extra.rawValue
    @AppStorage("glassOpacity") private var glassOpacity = 0.52
    @AppStorage("glassHighlight") private var glassHighlight = "volume"
    @AppStorage("blurMessageBubbles") private var blurBubbles = true
    @AppStorage("chatPanelOpacity") private var panelOpacity = 0.82

    init(openWallpapers: @escaping () -> Void) { self.openWallpapers = openWallpapers }

    var body: some View {
        OceanSettingsForm {
            SettingsChoices("Режим темы", selection: $theme) {
                Text("Как в системе").tag("system")
                Text("Светлая").tag("light")
                Text("Тёмная").tag("dark")
            }
            SettingsChoices("Палитра", selection: $palette) {
                ForEach(OceanPalette.all) { Text($0.name).tag($0.id) }
            }
            HolidaySettings()
            SettingsChoices("Стиль подлодки", selection: $pixel) {
                Text("Округлая").tag(false)
                Text("Пиксельная").tag(true)
            }
            Section("Подлодка") {
                StatusPorthole(access: .google, compact: true).frame(width: 72, height: 72)
                Toggle("Анимация подлодки в списке чатов", isOn: $animateCompact)
                Toggle("Шкала времени связи", isOn: $showBezel)
            }
            PortholeChoices(title: "Ободок иллюминатора", selection: $porthole, allowsNone: true)
            if showBezel {
                SettingsChoices("Время полного оборота шкалы", selection: $bezelMinutes) {
                    ForEach([15, 30, 40, 60, 120, 180, 360, 720, 1440], id: \.self) { minutes in
                        Text(Self.rangeLabel(minutes)).tag(minutes)
                    }
                }
            }
            SettingsChoices("Стиль шрифта", selection: $design) {
                Text("Системный").tag("system")
                Text("Округлый").tag("rounded")
                Text("С засечками").tag("serif")
                Text("Моноширинный").tag("mono")
            }
            Section("Текст") {
                Slider(value: $fontScale, in: 1...1.6, step: 0.05) { Text("Размер текста") }
                Toggle("Полужирный текст", isOn: $bold)
                Text("На своей волне 🌊").font(colors.font(.body))
            }
            if secret { SecretAppearanceSettings() }
            Section("Размытие интерфейса") {
                Toggle("Включить размытие", isOn: $blurEnabled)
                if blurEnabled {
                    ConversationGlassPreview()
                    glassSlider("Сила размытия", value: $blur, in: 0...32, step: 1)
                    glassSlider("Непрозрачность карточек и кнопок", value: $glassOpacity, in: 0.1...0.95)
                    glassSlider("Непрозрачность панелей", value: $panelOpacity, in: 0.1...0.95)
                    Toggle("Размытие пузырьков сообщений", isOn: $blurBubbles)
                }
            }
            if blurEnabled {
                SettingsChoices("Стиль стекла", selection: $glassStyle) {
                    ForEach(GlassStyle.allCases) { Text($0.label).tag($0.rawValue) }
                }
                SettingsChoices("Подсветка контура", selection: $glassHighlight) {
                    Text("Без контура").tag("none")
                    Text("Оригинальная").tag("original")
                    Text("Объёмная").tag("volume")
                }
            }
            CircleAppearanceSettings()
            MessageAppearanceSettings()
            Section("Оформление чата") {
                Button("Фоны", systemImage: "photo.on.rectangle", action: openWallpapers)
                Toggle("Вода в карточках с новыми событиями", isOn: $unreadCardWater)
                Toggle("Красный фон счётчиков пропущенного", isOn: $redUnreadBadges)
            }
        }
        .onAppear { if porthole == "timer" { porthole = PortholeStyle.thin.rawValue } }
    }

    private func glassSlider(_ title: String, value: Binding<Double>, in range: ClosedRange<Double>,
                             step: Double = 0.01) -> some View {
        let display = step == 1
            ? Text(value.wrappedValue, format: .number.precision(.fractionLength(0)))
            : Text(value.wrappedValue, format: .percent.precision(.fractionLength(0)))
        return VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(title)
                Spacer(minLength: 0)
                display.monospacedDigit().foregroundStyle(colors.secondary)
            }
            .accessibilityHidden(true)
            Slider(value: value, in: range, step: step)
                .accessibilityLabel(title)
                .accessibilityValue(display)
        }
    }

    private static func rangeLabel(_ minutes: Int) -> String {
        let formatter = DateComponentsFormatter()
        formatter.unitsStyle = .full
        formatter.allowedUnits = minutes < 60 ? [.minute] : [.hour]
        var calendar = Calendar(identifier: .gregorian)
        calendar.locale = Locale(identifier: "ru_RU")
        formatter.calendar = calendar
        return formatter.string(from: Double(minutes) * 60) ?? "\(minutes) минут"
    }
}

private struct ConversationGlassPreview: View {
    @AppStorage("chatWallpaper") private var wallpaper = true
    @AppStorage("chatWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @State private var glass = ConversationGlass()
    private var colors = OceanColors()

    var body: some View {
        ZStack(alignment: .top) {
            VStack(spacing: 8) {
                Text("Привет!").font(colors.font(.body))
                    .padding(.horizontal, 12).padding(.vertical, 7)
                    .oceanGlass(in: RoundedRectangle(cornerRadius: 18), tint: colors.surface, role: .bubble)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .conversationRefraction()
                Text("На связи 🌊").font(colors.font(.body))
                    .padding(.horizontal, 12).padding(.vertical, 7)
                    .oceanGlass(in: RoundedRectangle(cornerRadius: 18), tint: colors.outgoing, role: .bubble)
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .conversationRefraction()
                HStack {
                    Image(systemName: "face.smiling")
                    Text("Сообщение").foregroundStyle(colors.secondary).lineLimit(1)
                    Spacer(minLength: 0)
                    Image(systemName: "paperclip")
                }
                .font(colors.font(.subheadline))
                .padding(.horizontal, 12).frame(height: 37)
                .oceanGlass(in: Capsule(), tint: colors.surface, role: .panel)
            }
            .padding(.top, 40)
            HStack(spacing: 6) {
                Image(systemName: "chevron.left").frame(width: 36, height: 36)
                    .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                HStack(spacing: 8) {
                    Image(systemName: "person.circle.fill").font(.title2).foregroundStyle(colors.accent)
                    Text("Диалог").font(colors.font(.subheadline, weight: .semibold)).lineLimit(1)
                    Spacer(minLength: 0)
                    Image(systemName: "phone")
                    Image(systemName: "video")
                }
                .padding(.horizontal, 10).frame(height: 36)
                .oceanGlass(in: Capsule(), tint: colors.surface, role: .panel)
            }
        }
        .padding(9)
        .foregroundStyle(colors.foreground)
        .conversationGlass(glass)
        .modifier(OceanScene(wallpaper: wallpaper, brightness: brightness))
        .frame(height: 194)
        .clipShape(RoundedRectangle(cornerRadius: 20))
        .allowsHitTesting(false)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Предпросмотр оформления диалога")
    }
}

private struct PortholeChoices: View {
    let title: String
    @Binding var selection: String
    var allowsNone = false
    private var colors = OceanColors()

    init(title: String, selection: Binding<String>, allowsNone: Bool = false) {
        self.title = title
        _selection = selection
        self.allowsNone = allowsNone
    }

    var body: some View {
        SettingsChoices(title, selection: $selection) {
            if allowsNone {
                sample("Без ободка", style: nil).tag("none")
            }
            ForEach(PortholeStyle.allCases) { style in
                sample(style.label, style: style).tag(style.rawValue)
            }
        }
    }

    private func sample(_ title: String, style: PortholeStyle?) -> some View {
        HStack(spacing: 12) {
            Circle()
                .fill(colors.surface.mix(with: colors.accent, by: 0.19))
                .overlay {
                    Image(systemName: allowsNone ? "water.waves" : "video.fill")
                        .foregroundStyle(colors.accent)
                }
                .overlay {
                    if let style { CirclePorthole(style: style) }
                }
                .frame(width: 50, height: 50)
                .accessibilityHidden(true)
            Text(title)
        }
    }
}

private struct GeneralMediaSettings: View {
    @AppStorage("mirrorCircleRecording") private var mirrorRecording = false
    @AppStorage("stabilizeCircleRecording") private var stabilizeCircleRecording = true
    @AppStorage("circleSuperZoom") private var superZoom = false
    @AppStorage(CircleCameraPreference.key) private var rememberCamera = false

    @AppStorage("closeFloatingVideoOnEnd") private var closeFloatingVideoOnEnd = true
    @AppStorage("previewHeldVoice") private var previewHeldVoice = true
    @AppStorage("previewHeldCircle") private var previewHeldCircle = true
    @AppStorage("recordingHaptics") private var recordingHaptics = true
    @AppStorage("showAudioCallButton") private var showAudioCall = true
    @AppStorage("showVideoCallButton") private var showVideoCall = true
    @AppStorage("showAttachmentButton") private var showAttachment = true
    @AppStorage("openKeyboardOnReply") private var openKeyboardOnReply = true
    @AppStorage("attachmentPlacement") private var attachmentPlacement = AttachmentPlacement.insideInput.rawValue
    @AppStorage("showEmojiButton") private var showEmoji = true

    var body: some View {
        Group {
            Section("Кнопки в диалоге") {
                Toggle("Аудиозвонок в шапке", isOn: $showAudioCall)
                Toggle("Видеозвонок в шапке", isOn: $showVideoCall)
                Toggle("Показывать скрепку", isOn: $showAttachment)
                Toggle("Кнопка эмодзи и GIF", isOn: $showEmoji)
            }
            if showAttachment {
                SettingsChoices("Положение скрепки", selection: $attachmentPlacement) {
                    ForEach(AttachmentPlacement.allCases, id: \.self) { Text($0.title).tag($0.rawValue) }
                }
            }
            Toggle("Открывать клавиатуру при ответе", isOn: $openKeyboardOnReply)
            AudioPlayerSettings()
            Section("Проигрыватель видео") {
                Toggle("Закрывать плавающее видео после просмотра", isOn: $closeFloatingVideoOnEnd)
            }
            Section("Запись") {
                Toggle("Виброотклик перед записью", isOn: $recordingHaptics)
            }
            Section {
                Toggle("Прослушивать голосовые перед отправкой", isOn: $previewHeldVoice)
                Toggle("Просматривать кружки перед отправкой", isOn: $previewHeldCircle)
            } header: {
                Text("После записи удержанием")
            } footer: {
                Text("При выключенном предпросмотре сообщение отправляется после отпускания кнопки записи.")
            }
            Section("Видеокружки") {
                Toggle("Зеркальная запись с фронтальной камеры", isOn: $mirrorRecording)
                Toggle("Стабилизация видеокружков", isOn: $stabilizeCircleRecording)
                Toggle("Супер-зум", isOn: $superZoom)
                Toggle("Запоминать последнюю камеру", isOn: $rememberCamera)
                    .onChange(of: rememberCamera) {
                        if !rememberCamera { UserDefaults.standard.removeObject(forKey: CircleCameraPreference.key + ".lens") }
                    }
                Text("Открывать видеокружок с камеры, на которую записали предыдущий")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}

private struct CircleAppearanceSettings: View {
    @AppStorage("videoPorthole") private var porthole = PortholeStyle.thin.rawValue
    @AppStorage("circleBubbles") private var bubbles = CircleBubblesMode.audio.rawValue

    var body: some View {
        PortholeChoices(title: "Ободок видеокружка", selection: $porthole)
        SettingsChoices("Пузырьки воздуха", selection: $bubbles) {
            ForEach(CircleBubblesMode.allCases) { Text($0.label).tag($0.rawValue) }
        }
    }
}

private struct AudioPlayerSettings: View {
    @AppStorage("showFloatingAudioPlayer") private var floating = true
    @AppStorage("showAudioPlayhead") private var playhead = true
    @AppStorage("closePlayerAfterVoiceMessage") private var closeAfterVoice = true
    @AppStorage("audioEndAction") private var endAction = AudioEndAction.stop.rawValue

    var body: some View {
        Section("Проигрыватель аудио") {
            Toggle(isOn: $floating) {
                Text("Плавающий плеер")
                Text("В списке чатов и в вертикальной переписке")
            }
            Toggle(isOn: $closeAfterVoice) {
                Text("Закрывать плеер после голосового")
                Text("Когда воспроизведение останавливается")
            }
            .disabled(!floating)
            Toggle("Показывать позицию на звуковой волне", isOn: $playhead)
        }
        SettingsChoices("После воспроизведения", selection: $endAction) {
            ForEach(AudioEndAction.allCases, id: \.self) { Text($0.title).tag($0.rawValue) }
        }
        Section("Эквалайзер") {
            ForEach(AudioSpectrumLocation.allCases) { location in
                AudioSpectrumLocationSettings(location)
            }
        }
    }
}

private struct AudioSpectrumLocationSettings: View {
    let location: AudioSpectrumLocation
    private var appearance: AudioSpectrumPreferences
    private var colors = OceanColors()

    init(_ location: AudioSpectrumLocation) {
        self.location = location
        appearance = AudioSpectrumPreferences(location)
    }

    var body: some View {
        Toggle(location.title, isOn: appearance.$enabled)
        if appearance.enabled {
            DisclosureGroup("Параметры спектра") {
                AudioSpectrumBackdrop(location, preview: true).frame(height: 42)
                Text("Интенсивность · \(Int((appearance.intensity * 100).rounded()))%")
                Slider(value: appearance.$intensity, in: 0...1)
                Text("Размытие · \(Int(appearance.blur.rounded()))")
                Slider(value: appearance.$blur, in: 0...12, step: 1)
                Text("Анимация").font(.subheadline.weight(.semibold))
                SettingsChoices(nil, selection: appearance.$style) {
                    ForEach(SpectrumEffect.allCases, id: \.self) { Text($0.title).tag($0.rawValue) }
                }
                ColorPicker("Цвет эквалайзера", selection: Binding(
                    get: { appearance.tintRGB < 0 ? colors.accent : Color(rgb: UInt32(clamping: appearance.tintRGB)) },
                    set: { chosen in
                        var r: CGFloat = 0
                        var g: CGFloat = 0
                        var b: CGFloat = 0
                        if UIColor(chosen).getRed(&r, green: &g, blue: &b, alpha: nil) {
                            appearance.tintRGB = (Int((r * 255).rounded()) << 16)
                                | (Int((g * 255).rounded()) << 8) | Int((b * 255).rounded())
                        }
                    }
                ), supportsOpacity: false)
                Button("Цвет темы") { appearance.tintRGB = -1 }.disabled(appearance.tintRGB < 0)
            }
        }
    }
}

enum WallpaperBrightness {
    static var initial: Double {
        UserDefaults.standard.object(forKey: "wallpaperBrightness") as? Double ?? 0.45
    }
}

private struct OceanWallpapers: View {
    @AppStorage("listWallpaper") private var listWallpaper = true
    @AppStorage("chatWallpaper") private var chatWallpaper = true
    @AppStorage("listWallpaperBrightness") private var listBrightness = WallpaperBrightness.initial
    @AppStorage("chatWallpaperBrightness") private var chatBrightness = WallpaperBrightness.initial
    @AppStorage("customListWallpaper") private var customListWallpaper = ""
    @AppStorage("customChatWallpaper") private var customChatWallpaper = ""

    var body: some View {
        OceanSettingsForm {
            WallpaperChoice(title: "Фон списка чатов", enabled: $listWallpaper,
                            brightness: $listBrightness, custom: $customListWallpaper)
            WallpaperChoice(title: "Фон переписки", enabled: $chatWallpaper,
                            brightness: $chatBrightness, custom: $customChatWallpaper)
        }
    }
}

private struct WallpaperChoice: View {
    let title: String
    @Binding var enabled: Bool
    @Binding var brightness: Double
    @Binding var custom: String
    @State private var item: PhotosPickerItem?
    @State private var issue = ""
    private var colors = OceanColors()

    init(title: String, enabled: Binding<Bool>, brightness: Binding<Double>, custom: Binding<String>) {
        self.title = title
        _enabled = enabled
        _brightness = brightness
        _custom = custom
    }

    var body: some View {
        Section(title) {
            Toggle("Показывать фон", isOn: $enabled)
            GeometryReader { geometry in
                if enabled {
                    OceanWallpaperArt(image: "OceanPortrait", size: geometry.size, brightness: brightness, custom: custom)
                } else {
                    colors.background.overlay { Text("Фон выключен").foregroundStyle(colors.secondary) }
                }
            }
            .frame(height: 116)
            .clipShape(RoundedRectangle(cornerRadius: 16))
            PhotosPicker(selection: $item, matching: .images) {
                Label(custom.isEmpty ? "Выбрать фото" : "Заменить фото", systemImage: "photo.on.rectangle")
            }
            if !custom.isEmpty {
                Button("Вернуть фон «Океан»", systemImage: "arrow.uturn.backward") {
                    let old = custom
                    item = nil
                    custom = ""
                    CustomWallpaper.remove(old)
                }
            }
            if enabled {
                LabeledContent("Яркость", value: "\(Int(brightness * 100))%")
                Slider(value: $brightness, in: 0.1...0.9, step: 0.01) { Text("Яркость") }
            }
            if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
        }
        .task(id: item) {
            guard let item else { return }
            issue = ""
            defer { if self.item == item { self.item = nil } }
            do {
                guard let bytes = try await item.loadTransferable(type: Data.self) else {
                    throw CocoaError(.fileReadCorruptFile)
                }
                try Task.checkCancellation()
                let id = try await Task.detached(priority: .userInitiated) { try CustomWallpaper.save(bytes) }.value
                guard !Task.isCancelled else { CustomWallpaper.remove(id); return }
                let old = custom
                custom = id
                enabled = true
                CustomWallpaper.remove(old)
            } catch is CancellationError {
            } catch {
                if !Task.isCancelled { issue = "Не удалось открыть выбранное фото." }
            }
        }
    }
}

private enum AppLockCredential {
    enum Style: String, Codable { case pin, password }

    struct Record: Codable {
        let style: Style
        let salt: Data
        let check: Data
    }

    private static let key = "app-lock-v1"

    static func read() throws -> Record? {
        guard let data = try ProfileKey.read(key) else { return nil }
        return try JSONDecoder().decode(Record.self, from: data)
    }

    static func verify(_ input: String, record: Record) async throws -> Bool {
        let derived = try await Task.detached { try hash(input, salt: record.salt) }.value
        return record.check.count == derived.count &&
            zip(record.check, derived).reduce(UInt8.zero) { $0 | ($1.0 ^ $1.1) } == 0
    }

    static func save(_ input: String, style: Style) async throws {
        let salt = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let check = try await Task.detached { try hash(input, salt: salt) }.value
        let record = Record(style: style, salt: salt, check: check)
        try ProfileKey.replace(JSONEncoder().encode(record), account: key)
    }

    static func remove() throws { try ProfileKey.remove(key) }

    private static func hash(_ input: String, salt: Data) throws -> Data {
        guard input.utf8.count <= 256, salt.count == 32 else { throw ImportError.invalid }
        var result = Data(count: 32)
        let status = result.withUnsafeMutableBytes { digest in
            salt.withUnsafeBytes { bytes in
                input.withCString { password in
                    CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), password, input.utf8.count,
                                          bytes.bindMemory(to: UInt8.self).baseAddress, salt.count,
                                          CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 210_000,
                                          digest.bindMemory(to: UInt8.self).baseAddress, 32)
                }
            }
        }
        guard status == kCCSuccess else { throw ImportError.invalid }
        return result
    }
}

private enum AppBiometrics {
    static func title() -> String {
        let context = LAContext()
        _ = context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil)
        switch context.biometryType {
        case .faceID: return "Face ID"
        case .touchID: return "Touch ID"
        default: return "Face ID или Touch ID"
        }
    }
}

private struct OceanPrivacy: View {
    private enum Edit: String, Identifiable {
        case pin, password, remove
        var id: String { rawValue }
        var title: String {
            switch self {
            case .pin: "PIN-код приложения"
            case .password: "Пароль приложения"
            case .remove: "Отключить блокировку"
            }
        }
    }

    @Environment(\.scenePhase) private var scenePhase
    @AppStorage("appLock") private var lock = false
    @AppStorage(NotificationPrivacy.previewKey) private var notificationPreview = false
    @AppStorage(MediaPreviewCache.decryptedAttachmentsKey) private var keepDecrypted = false
    @State private var storageIssue = ""
    @AppStorage("appLockBiometry") private var biometry = false
    @AppStorage("appLockAutoBiometry") private var autoBiometry = false
    @AppStorage("appLockFailures") private var failures = 0
    @AppStorage("appLockRetryAfter") private var retryAfter = 0.0
    @State private var record: AppLockCredential.Record?
    @State private var edit: Edit?
    @State private var old = ""
    @State private var new = ""
    @State private var repeated = ""
    @State private var issue = ""
    @State private var busy = false
    @State private var biometricTitle = "Face ID или Touch ID"
    @State private var checkingBiometry = false

    var body: some View {
        OceanSettingsForm {
            Section("Блокировка приложения") {
                LabeledContent("Состояние", value: lock ? "Включена" : "Выключена")
                Button(record?.style == .pin ? "Изменить PIN-код" : "Установить PIN-код") { configure(.pin) }
                Button(record?.style == .password ? "Изменить пароль" : "Установить пароль") { configure(.password) }
                if lock { Button("Отключить блокировку", role: .destructive) { configure(.remove) } }
            }
            Section {
                Toggle("Разблокировка через \(biometricTitle)", isOn: Binding(get: { biometry }, set: setBiometry))
                    .disabled(!lock || record == nil || checkingBiometry)
                if biometry && lock && record != nil {
                    Toggle("Запрашивать биометрию при открытии", isOn: $autoBiometry)
                }
            } header: {
                Text("Биометрия")
            } footer: {
                Text("Задайте PIN-код или пароль приложения. Они пригодятся, если биометрия недоступна.")
            }
            Section {
                SettingsChoices(nil, selection: $keepDecrypted) {
                    Text("Хранить зашифрованными").tag(false)
                    Text("Кэшировать расшифрованные копии").tag(true)
                }
                if !storageIssue.isEmpty { Text(storageIssue).foregroundStyle(.red) }
            } header: {
                Text("Хранение вложений")
            } footer: {
                Text("По умолчанию вложения хранятся зашифрованными. Для предпросмотра, воспроизведения и экспорта приложение расшифровывает данные по мере необходимости и удаляет временные файлы после использования. Расшифрованные копии в кэше ускоряют повторное открытие и занимают дополнительное место. Сами вложения в истории и библиотека GIF остаются зашифрованными.")
            }
            Section {
                Toggle("Показывать содержимое уведомлений", isOn: $notificationPreview)
            } header: {
                Text("Приватность уведомлений")
            } footer: {
                Text("При включённой настройке уведомление может показать текст сообщения или имя файла. Пока Submarine заблокирован кодом, паролем, Face ID или Touch ID, уведомления скрывают содержимое и быстрые действия. После разблокировки настройка применяется к новым уведомлениям.")
            }
            if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
        }
        .onChange(of: scenePhase, initial: true) {
            if scenePhase == .active {
                reloadCredential()
                biometricTitle = AppBiometrics.title()
            }
        }
        .onChange(of: notificationPreview) { _, show in
            if !show { NotificationPrivacy.removeMessagePreviews() }
        }
        .onChange(of: keepDecrypted) { _, keep in
            storageIssue = ""
            guard !keep else { return }
            Task {
                let result = await Task.detached(priority: .utility) {
                    Result { try MediaPreviewCache.discardDecryptedCopiesIfDisabled() }
                }.value
                if case .failure(let error) = result { storageIssue = error.localizedDescription }
            }
        }
        .sheet(item: $edit) { operation in
            NavigationStack {
                OceanSettingsForm {
                    if let record {
                        SecureField("Текущий код или пароль", text: $old)
                            .keyboardType(record.style == .pin ? .numberPad : .default)
                    }
                    if operation != .remove {
                        SecureField(operation == .pin ? "Новый PIN, 4–8 цифр" : "Новый пароль, от 6 символов", text: $new)
                            .keyboardType(operation == .pin ? .numberPad : .default)
                        SecureField("Повторите", text: $repeated)
                            .keyboardType(operation == .pin ? .numberPad : .default)
                    }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
                }
                .navigationTitle(operation.title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("Отмена") { edit = nil; issue = "" } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button(operation == .remove ? "Отключить" : "Сохранить") { change(operation) }
                            .disabled(busy || (record != nil && old.isEmpty)
                                      || (operation != .remove && (new.isEmpty || repeated.isEmpty)))
                    }
                }
                .interactiveDismissDisabled(busy)
            }
        }
    }

    private func reloadCredential() {
        do { record = try AppLockCredential.read() } catch { issue = error.localizedDescription }
    }

    private func configure(_ operation: Edit) {
        old = ""
        new = ""
        repeated = ""
        issue = ""
        edit = operation
    }

    private func change(_ operation: Edit) {
        if operation != .remove {
            let valid = operation == .pin
                ? (4...8).contains(new.utf8.count) && new.utf8.allSatisfy { (48...57).contains($0) }
                : new.count >= 6 && new.utf8.count <= 256
            guard valid, new == repeated else {
                issue = valid ? "Значения не совпадают." : "Проверьте длину и формат."
                return
            }
        }
        busy = true
        Task {
            defer { busy = false }
            do {
                if let record {
                    guard Date().timeIntervalSince1970 >= retryAfter else {
                        issue = "Слишком много попыток. Попробуйте позже."
                        return
                    }
                    guard try await AppLockCredential.verify(old, record: record) else {
                        failures += 1
                        if failures >= 5 { retryAfter = Date().timeIntervalSince1970 + 30 }
                        issue = "Текущий код или пароль неверен."
                        return
                    }
                } else if lock {
                    guard try await LAContext().evaluatePolicy(.deviceOwnerAuthentication,
                                                                localizedReason: "Изменить блокировку Submarine") else { return }
                }
                if operation == .remove {
                    try AppLockCredential.remove()
                    lock = false
                    biometry = false
                    autoBiometry = false
                } else {
                    try await AppLockCredential.save(new, style: operation == .pin ? .pin : .password)
                    lock = true
                }
                failures = 0
                retryAfter = 0
                reloadCredential()
                edit = nil
                issue = ""
                old = ""
                new = ""
                repeated = ""
            } catch { issue = error.localizedDescription }
        }
    }

    private func setBiometry(_ enabled: Bool) {
        if !enabled { biometry = false; autoBiometry = false; return }
        guard lock, record != nil, !checkingBiometry else { return }
        checkingBiometry = true
        Task {
            defer { checkingBiometry = false }
            do {
                biometry = try await LAContext().evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics,
                                                                  localizedReason: "Включить биометрию для Submarine")
                issue = ""
            } catch { issue = error.localizedDescription }
        }
    }
}

@MainActor
private final class OceanLockShield: ObservableObject {
    @Published fileprivate var locked = true
    @Published fileprivate var active = true
    private var window: UIWindow?
    private weak var contentWindow: UIWindow?

    func update(enabled: Bool, active: Bool) {
        self.active = active
        NotificationPrivacy.update(unlocked: !enabled || (active && !locked))
        guard enabled && (locked || !active) else { dismiss(); return }
        if window == nil {
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            guard let scene = scenes.first(where: { $0.windows.contains(where: \.isKeyWindow) }) else { return }
            contentWindow = scene.windows.first(where: \.isKeyWindow)
            let shield = UIWindow(windowScene: scene)
            shield.windowLevel = .alert + 1
            shield.rootViewController = UIHostingController(rootView: OceanLockScreen(shield: self).modifier(OceanTint()))
            window = shield
        }
        if active && locked { window?.makeKeyAndVisible() }
        else { window?.isHidden = false }
    }

    func unlock() {
        locked = false
        NotificationPrivacy.update(unlocked: active)
        if active { dismiss() }
    }

    func dismiss() {
        let restore = window?.isKeyWindow == true
        window?.isHidden = true
        window = nil
        if restore { contentWindow?.makeKey() }
    }
}

struct OceanAppLock: ViewModifier {
    @Environment(\.scenePhase) private var phase
    @AppStorage("appLock") private var enabled = false
    @StateObject private var shield = OceanLockShield()

    func body(content: Content) -> some View {
        content
            .onChange(of: enabled) {
                shield.locked = false
                shield.update(enabled: enabled, active: phase == .active)
            }
            .onChange(of: phase, initial: true) {
                if phase == .background { shield.locked = true }
                shield.update(enabled: enabled, active: phase == .active)
            }
            .onDisappear {
                NotificationPrivacy.update(unlocked: false)
                shield.dismiss()
            }
    }
}

private struct OceanLockScreen: View {
    @ObservedObject var shield: OceanLockShield
    @AppStorage("appLockBiometry") private var biometry = false
    @AppStorage("appLockAutoBiometry") private var autoBiometry = false
    @AppStorage("appLockFailures") private var failures = 0
    @AppStorage("appLockRetryAfter") private var retryAfter = 0.0
    @State private var record: AppLockCredential.Record?
    @State private var input = ""
    @State private var issue = ""
    @State private var busy = false
    @State private var triedAutomatically = false
    @State private var credentialReadable = true
    @State private var biometricTitle = "Face ID или Touch ID"

    var body: some View {
        VStack(spacing: 16) {
            SubmarineAppBadge(size: 70)
            Text("Submarine").font(.largeTitle.bold())
            if shield.active && shield.locked {
                if let record {
                    SecureField(record.style == .pin ? "PIN-код" : "Пароль", text: $input)
                        .keyboardType(record.style == .pin ? .numberPad : .default)
                        .textFieldStyle(.roundedBorder)
                        .frame(maxWidth: 250)
                        .disabled(busy)
                        .onSubmit { unlock() }
                    Button("Разблокировать") { unlock() }.buttonStyle(OceanProminentActionStyle())
                        .disabled(input.isEmpty || busy)
                    if biometry {
                        Button(biometricTitle) { authenticate(.deviceOwnerAuthenticationWithBiometrics) }
                            .disabled(busy)
                    }
                } else if credentialReadable {
                    Button("Разблокировать") { authenticate(.deviceOwnerAuthentication) }.buttonStyle(OceanProminentActionStyle())
                        .disabled(busy)
                }
                if !issue.isEmpty { Text(issue).font(.footnote).foregroundStyle(.secondary) }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(OceanBackground().ignoresSafeArea())
        .onChange(of: shield.active, initial: true) {
            guard shield.active else { return }
            biometricTitle = AppBiometrics.title()
            do {
                record = try AppLockCredential.read()
                credentialReadable = true
            } catch {
                credentialReadable = false
                issue = error.localizedDescription
            }
            if shield.locked, record != nil, biometry, autoBiometry, !triedAutomatically {
                triedAutomatically = true
                authenticate(.deviceOwnerAuthenticationWithBiometrics)
            }
        }
    }

    private func unlock() {
        guard !busy, let record, !input.isEmpty else { return }
        guard Date().timeIntervalSince1970 >= retryAfter else { issue = "Попробуйте ещё раз через 30 секунд."; return }
        let provided = input
        input = ""
        busy = true
        Task {
            defer { busy = false }
            do {
                if try await AppLockCredential.verify(provided, record: record) {
                    failures = 0
                    retryAfter = 0
                    shield.unlock()
                } else {
                    failures += 1
                    if failures >= 5 { retryAfter = Date().timeIntervalSince1970 + 30 }
                    issue = failures < 5 ? "Неверный код или пароль." : "Попробуйте ещё раз через 30 секунд."
                }
            } catch { issue = error.localizedDescription }
        }
    }

    private func authenticate(_ policy: LAPolicy) {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do {
                if try await LAContext().evaluatePolicy(policy, localizedReason: "Разблокировать Submarine") {
                    failures = 0
                    retryAfter = 0
                    shield.unlock()
                }
            } catch { issue = error.localizedDescription }
        }
    }
}


private struct ProfileArchiveDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents, data.count <= ProfileArchive.maxFile else { throw ProfileArchiveError.tooLarge }
        self.data = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}

struct ProfileTransferView: View {
    var capture: (() throws -> ArchivedProfile)? = nil
    var restore: ((ArchivedProfile) throws -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var password = ""
    @State private var confirmation = ""
    @State private var selectedFile: URL?
    @State private var selectedData: Data?
    @State private var choosingFile = false
    @State private var savingFile = false
    @State private var document: ProfileArchiveDocument?
    @State private var busy = false
    @State private var issue = ""
    @State private var completed = false
    private var importing: Bool { restore != nil }
    private var validPassword: Bool {
        password.utf8.count <= 1024 && (importing ? !password.isEmpty : password.utf16.count >= 10 && password == confirmation)
    }

    var body: some View {
        NavigationStack {
            OceanSettingsForm(standalone: true) {
                Section {
                    Text(importing ? "Выберите архив Submarine для iOS и введите пароль, заданный при экспорте." : "В файл войдут имя, статус, аватар, ключи шифрования, контакты, группы и путь к папке Яндекс Диска. Пароль Яндекс Диска и история сообщений не сохраняются.")
                        .foregroundStyle(.secondary)
                    if importing {
                        Button(selectedFile?.lastPathComponent ?? "Выбрать файл профиля", systemImage: "folder") { choosingFile = true }
                            .disabled(busy)
                    }
                }
                Section("Пароль файла") {
                    SecureField(importing ? "Пароль файла" : "Пароль от 10 символов", text: $password)
                        .textContentType(importing ? .password : .newPassword).disabled(busy)
                    if !importing {
                        SecureField("Повторите пароль", text: $confirmation).textContentType(.newPassword).disabled(busy)
                    }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
                    if completed { Label("Архив профиля сохранён", systemImage: "checkmark.circle.fill").foregroundStyle(.green) }
                    if busy { ProgressView(importing ? "Восстанавливаем профиль…" : "Шифруем архив…").frame(maxWidth: .infinity) }
                    Button(importing ? "Восстановить профиль" : "Сохранить архив", systemImage: importing ? "square.and.arrow.down" : "lock.shield") { perform() }
                        .buttonStyle(OceanProminentActionStyle())
                        .disabled(busy || !validPassword || (importing && selectedData == nil))
                }
            }
            .navigationTitle(importing ? "Импорт профиля" : "Экспорт профиля")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Назад") { dismiss() }.disabled(busy) } }
        }
        .interactiveDismissDisabled(busy)
        .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.data]) { result in
            do {
                let url = try result.get()
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
                guard (1...ProfileArchive.maxFile).contains(size) else { throw ProfileArchiveError.tooLarge }
                let data = try Data(contentsOf: url)
                guard data.count <= ProfileArchive.maxFile else { throw ProfileArchiveError.tooLarge }
                selectedFile = url
                selectedData = data
                issue = ""
            } catch { issue = error.localizedDescription }
        }
        .fileExporter(isPresented: $savingFile, document: document, contentType: .data, defaultFilename: "Submarine-profile-ios.submarine") { result in
            document = nil
            switch result {
            case .success: completed = true
            case .failure(let error): issue = error.localizedDescription
            }
        }
    }

    private func perform() {
        guard !busy, validPassword else { return }
        issue = ""
        completed = false
        busy = true
        let secret = password
        Task { @MainActor in
            defer { busy = false; password = ""; confirmation = "" }
            do {
                if let restore, let selectedData {
                    let profile = try await Task.detached(priority: .userInitiated) { try ProfileArchive.decode(selectedData, password: secret) }.value
                    try restore(profile)
                    dismiss()
                } else if let capture {
                    let profile = try capture()
                    let encrypted = try await Task.detached(priority: .userInitiated) { try ProfileArchive.encode(profile, password: secret) }.value
                    document = ProfileArchiveDocument(data: encrypted)
                    savingFile = true
                }
            } catch { issue = error.localizedDescription }
        }
    }
}
