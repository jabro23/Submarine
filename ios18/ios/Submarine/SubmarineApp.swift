import SwiftUI
import SwiftData
import PhotosUI
import UserNotifications
#if SUBMARINE_KMP
import SubmarineShared
#endif

@Model
final class ContactFolder {
    var name: String
    var members: [String]
    var emoji: String?
    var rank: Int?
    var memberOrder: Data?

    init(name: String, members: [String], emoji: String? = nil, rank: Int? = nil) {
        self.name = name
        self.members = members
        self.emoji = emoji
        self.rank = rank
    }

    var symbol: String { emoji ?? "📁" }

    var orderedMembers: [String] {
        guard let memberOrder else { return [] }
        return (try? JSONDecoder().decode([String].self, from: memberOrder)) ?? []
    }

    static func arranged(_ folders: [ContactFolder]) -> [ContactFolder] {
        folders.sorted {
            let left = $0.rank ?? Int.max
            let right = $1.rank ?? Int.max
            return left == right ? $0.name.localizedStandardCompare($1.name) == .orderedAscending : left < right
        }
    }
}

private enum InitialProfileSetup: String {
    case unrecorded, configuring, complete

    func needsOnboarding(profileName: String) -> Bool {
        switch self {
        case .unrecorded: profileName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        case .configuring: true
        case .complete: false
        }
    }
}

@main
struct SubmarineApp: App {
    @UIApplicationDelegateAdaptor(SubmarineAppDelegate.self) private var appDelegate
    @AppStorage("autoRotateScreen") private var autoRotate = true
    @AppStorage("oceanTheme") private var theme = "dark"
    @AppStorage("profileSignedOut") private var profileSignedOut = false
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("initialProfileSetup") private var initialSetup = InitialProfileSetup.unrecorded

    private let storage = Result {
        let directory = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                     appropriateFor: nil, create: true)
        let schema = Schema([Contact.self, ContactFolder.self, SavedMessage.self, ChatRecord.self, DiskReceipt.self, LocalGroupRecord.self, LocalGroupMessageRecord.self, LocalGroupReadReceipt.self])
        let configuration = ModelConfiguration(schema: schema, url: directory.appendingPathComponent("default.store"),
                                               cloudKitDatabase: .none)
        return try ModelContainer(for: schema, configurations: [configuration])
    }

    var body: some Scene {
        WindowGroup {
            Group {
                switch storage {
                case .success(let container):
                    if profileSignedOut {
                        ProfileWelcome { profileSignedOut = false }
                    } else if initialSetup.needsOnboarding(profileName: profileName) {
                        ProfileOnboarding(setup: initialSetup == .configuring, profileCreated: {
                            initialSetup = .configuring
                        }, finish: {
                            initialSetup = .complete
                        })
                        .modelContainer(container)
                    } else {
                        Home().modelContainer(container).modifier(OceanAppLock())
                    }
                case .failure(let error):
                    ContentUnavailableView("Хранилище недоступно", systemImage: "externaldrive.badge.exclamationmark",
                                           description: Text(error.localizedDescription))
                }
            }
            .background {
                OceanBackground().ignoresSafeArea()
            }
            .background {
                OceanWindowAppearance(theme: theme)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
            }
            .modifier(OceanTint())
            .preferredColorScheme(theme == "system" ? nil : theme == "light" ? .light : .dark)
            .onChange(of: autoRotate) { SubmarineAppDelegate.apply(automatic: autoRotate) }
            .onChange(of: profileName, initial: true) {
                if initialSetup == .unrecorded, !initialSetup.needsOnboarding(profileName: profileName) {
                    initialSetup = .complete
                }
            }
        }
    }
}

private struct OceanWindowAppearance: UIViewRepresentable {
    let theme: String

    final class AppearanceView: UIView {
        var appearance: UIUserInterfaceStyle = .unspecified {
            didSet { if appearance != oldValue { applyAppearance() } }
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            applyAppearance()
        }

        private func applyAppearance() {
            guard let window, window.overrideUserInterfaceStyle != appearance else { return }
            window.overrideUserInterfaceStyle = appearance
        }
    }

    func makeUIView(context: Context) -> AppearanceView {
        let view = AppearanceView()
        view.appearance = appearance
        return view
    }

    func updateUIView(_ view: AppearanceView, context: Context) { view.appearance = appearance }

    private var appearance: UIUserInterfaceStyle {
        switch theme {
        case "system": .unspecified
        case "light": .light
        default: .dark
        }
    }
}

private struct ProfileWelcome: View {
    @AppStorage("profileName") private var profileName = ""
    let enter: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "person.crop.circle").font(.system(size: 60))
                .foregroundStyle(OceanColors().accent)
            Text(profileName.isEmpty ? "Профиль Submarine" : profileName).font(.title2.weight(.semibold))
            Button("Войти в профиль", action: enter).buttonStyle(OceanProminentActionStyle())
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(OceanBackground().ignoresSafeArea())
    }
}

#if SUBMARINE_KMP
private struct SharedWelcome: UIViewControllerRepresentable {
    let palette: String
    let createProfile: () -> Void

    final class Coordinator: NSObject, WelcomeActions {
        var onCreate: () -> Void
        init(onCreate: @escaping () -> Void) { self.onCreate = onCreate }
        func createProfile() { onCreate() }
    }

    func makeCoordinator() -> Coordinator { Coordinator(onCreate: createProfile) }

    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.mainViewController(palette: palette, actions: context.coordinator)
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {
        context.coordinator.onCreate = createProfile
    }
}

private struct SharedProfileForm: UIViewControllerRepresentable {
    let palette: String
    let name: String
    let status: String
    let avatar: Data
    let saving: Bool
    let loadingPhoto: Bool
    let issue: String?
    let edit: (String, String) -> Void
    let save: () -> Void
    let pick: () -> Void
    let remove: () -> Void
    let back: () -> Void

    final class Coordinator: NSObject, ProfileActions {
        var form: SharedProfileForm
        let state = AppleProfileState()

        init(form: SharedProfileForm) { self.form = form }

        func edit(name: String, status: String) { form.edit(name, status) }
        func save(name: String, status: String) {
            form.edit(name, status)
            form.save()
        }
        func pickPhoto() { form.pick() }
        func removePhoto() { form.remove() }
        func back() { form.back() }
    }

    func makeCoordinator() -> Coordinator { Coordinator(form: self) }

    func makeUIViewController(context: Context) -> UIViewController {
        updateState(context.coordinator)
        return MainViewControllerKt.profileViewController(palette: palette, initialName: name, initialStatus: status,
                                                         state: context.coordinator.state, actions: context.coordinator)
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {
        updateState(context.coordinator)
    }

    private func updateState(_ coordinator: Coordinator) {
        coordinator.form = self
        coordinator.state.update(photoBase64: avatar.base64EncodedString(), saving: saving,
                                 loadingPhoto: loadingPhoto, issue: issue)
    }
}
#endif

private struct ProfileOnboarding: View {
    let setup: Bool
    let profileCreated: () -> Void
    let finish: () -> Void

    init(setup: Bool, profileCreated: @escaping () -> Void, finish: @escaping () -> Void) {
        self.setup = setup
        self.profileCreated = profileCreated
        self.finish = finish
    }

    @Environment(\.modelContext) private var context
    @StateObject private var cloud = CloudSession()
    @StateObject private var network = NetworkDiagnostics()
    @AppStorage("profileName") private var savedName = ""
    @AppStorage("profileStatus") private var savedStatus = ""
    @AppStorage("profileAvatar") private var savedAvatar = Data()
    @AppStorage("oceanPalette") private var palette = "ocean"
    @AppStorage("listWallpaper") private var wallpaper = true
    @AppStorage("listWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @AppStorage("customListWallpaper") private var customWallpaper = ""
    @State private var showForm = false
    @State private var showProfileImport = false
    @State private var name = ""
    @State private var status = ""
    @State private var photo: PhotosPickerItem?
    @State private var choosingPhoto = false
    @State private var avatar = Data()
    @State private var loadingPhoto = false
    @State private var saving = false
    @State private var issue: String?
    @FocusState private var focus: Field?
    private var colors = OceanColors()

    private enum Field { case name, status }
    private var normalizedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var normalizedStatus: String { status.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var validProfile: Bool {
        (1...32).contains(normalizedName.utf16.count) && normalizedStatus.utf16.count <= 80
            && normalizedName.rangeOfCharacter(from: .newlines) == nil
            && normalizedStatus.rangeOfCharacter(from: .newlines) == nil
    }

    var body: some View {
        Group {
            if setup, !savedName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                initialSettings
            } else {
                ScreenSwap(showForm, depth: { $0 ? 1 : 0 }) { form in
                    if form { createProfile }
                    else { welcome }
                }
            }
        }
        .modifier(OceanScene(wallpaper: wallpaper, brightness: brightness, custom: customWallpaper))
        #if SUBMARINE_KMP
        .ignoresSafeArea(.keyboard, edges: showForm && !setup ? .bottom : [])
        #endif
        .sheet(isPresented: $showProfileImport) {
            ProfileTransferView(restore: { profile in
                try profile.install(container: context.container)
                profileCreated()
                savedName = profile.name
            })
        }
        .onDisappear { network.stop() }
    }

    private var welcome: some View {
#if SUBMARINE_KMP
        VStack(spacing: 0) {
            SharedWelcome(palette: palette) { showForm = true }
            importProfileButton
                .padding(.horizontal, 24)
                .padding(.bottom, 20)
        }
#else
        GeometryReader { viewport in
            ScrollView {
                VStack(spacing: 24) {
                    SubmarineAppBadge(size: 106)
                    VStack(spacing: 8) {
                        Text("Добро пожаловать на борт")
                            .font(colors.font(.largeTitle, weight: .semibold))
                            .accessibilityAddTraits(.isHeader)
                        Text("Создайте профиль, чтобы приглашать контакты и начать общаться.")
                            .font(colors.font(.body))
                            .foregroundStyle(colors.secondary)
                    }
                    .multilineTextAlignment(.center)
                    Button("Создать профиль") { showForm = true }
                        .buttonStyle(OnboardingActionStyle())
                    importProfileButton
                }
                .frame(maxWidth: 450)
                .padding(24)
                .frame(maxWidth: .infinity, minHeight: viewport.size.height)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
#endif
    }

    private var importProfileButton: some View {
        Button("Импортировать профиль", systemImage: "square.and.arrow.down") { showProfileImport = true }
            .buttonStyle(OceanProminentActionStyle())
    }

    private var createProfile: some View {
        profileForm.task(id: photo) {
            guard let photo else { loadingPhoto = false; return }
            loadingPhoto = true
            defer { if !Task.isCancelled { loadingPhoto = false } }
            do {
                guard let data = try await photo.loadTransferable(type: Data.self),
                      let image = await ConversationImageThumbnail.decode(data, maximumSize: 200),
                      let bytes = image.jpegData(compressionQuality: 0.75) else { throw ImportError.invalid }
                if !Task.isCancelled { avatar = bytes; issue = nil }
            } catch {
                if !Task.isCancelled { issue = "Не удалось загрузить фото. Выберите другое или продолжите без фото." }
            }
        }
    }

    private var profileForm: some View {
#if SUBMARINE_KMP
        SharedProfileForm(palette: palette, name: name, status: status, avatar: avatar, saving: saving,
                          loadingPhoto: loadingPhoto, issue: issue, edit: { name, status in
            self.name = name
            self.status = status
        }, save: save, pick: { choosingPhoto = true }, remove: {
            photo = nil
            avatar = Data()
        }, back: {
            issue = nil
            showForm = false
        })
        .photosPicker(isPresented: $choosingPhoto, selection: $photo, matching: .images)
#else
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Button {
                    focus = nil
                    issue = nil
                    showForm = false
                } label: {
                    Label("Назад", systemImage: "chevron.backward")
                        .font(colors.font(.headline, weight: .semibold))
                        .padding(.horizontal, 18)
                        .frame(minWidth: 112, minHeight: 48)
                        .foregroundStyle(colors.foreground)
                        .oceanGlass(in: Capsule(), tint: colors.raised.mix(with: colors.accent, by: 0.22), role: .control)
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .disabled(saving)

                VStack(spacing: 18) {
                    Text("Ваш профиль")
                        .font(colors.font(.largeTitle, weight: .semibold))
                        .multilineTextAlignment(.center)
                        .accessibilityAddTraits(.isHeader)

                    VStack(spacing: 8) {
                        profileAvatar
                            .overlay {
                                if loadingPhoto {
                                    Circle().fill(colors.background.opacity(0.65))
                                    ProgressView().accessibilityLabel("Загрузка фото")
                                }
                            }
                        PhotosPicker(selection: $photo, matching: .images) {
                            Label(avatar.isEmpty ? "Добавить фото" : "Изменить фото", systemImage: "photo")
                                .font(colors.font(.headline, weight: .medium))
                                .foregroundStyle(colors.accent)
                                .padding(.horizontal, 16)
                                .frame(minHeight: 46)
                                .background(colors.inputSurface, in: Capsule())
                                .contentShape(Capsule())
                        }
                        .buttonStyle(.plain)
                        .disabled(saving)
                        if !avatar.isEmpty {
                            Button("Убрать фото", role: .destructive) {
                                photo = nil
                                avatar = Data()
                            }
                            .font(colors.font(.subheadline))
                            .disabled(saving || loadingPhoto)
                        }
                    }

                    VStack(spacing: 12) {
                        profileField("Имя", prompt: "Введите имя", text: $name, field: .name)
                            .textContentType(.nickname)
                            .submitLabel(.next)
                            .onSubmit { focus = .status }
                        profileField("Статус (необязательно)", prompt: "Добавьте статус", text: $status, field: .status)
                            .submitLabel(.done)
                            .onSubmit { save() }
                    }
                    .disabled(saving)

                    if normalizedName.utf16.count > 32 || normalizedStatus.utf16.count > 80 {
                        Text("Имя — до 32 символов, статус — до 80.")
                            .font(colors.font(.footnote)).foregroundStyle(colors.secondary)
                    }
                    if let issue {
                        Text(issue).font(colors.font(.footnote)).foregroundStyle(.red)
                            .accessibilityAddTraits(.updatesFrequently)
                    }
                    Button(saving ? "Создаём профиль…" : "Сохранить профиль", action: save)
                        .buttonStyle(OnboardingActionStyle())
                        .disabled(!validProfile || saving || loadingPhoto)
                }
                .frame(maxWidth: .infinity)
                .padding(20)
                .oceanGlass(in: RoundedRectangle(cornerRadius: 26), tint: colors.raised, role: .panel)
            }
            .frame(maxWidth: 460)
            .padding(.horizontal, 20)
            .padding(.vertical, 16)
            .frame(maxWidth: .infinity)
        }
        .scrollBounceBehavior(.basedOnSize)
        .scrollDismissesKeyboard(.interactively)
#endif
    }

    private func profileField(_ title: String, prompt: String, text: Binding<String>, field: Field) -> some View {
        let shape = RoundedRectangle(cornerRadius: 16)
        return VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(colors.font(.footnote, weight: .medium))
                .foregroundStyle(focus == field ? colors.accent : colors.secondary)
                .accessibilityHidden(true)
            TextField(title, text: text, prompt: Text(prompt).foregroundStyle(colors.secondary))
                .font(colors.font(.body))
                .textFieldStyle(.plain)
                .focused($focus, equals: field)
                .tint(colors.accent)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .frame(minHeight: 60)
        .background(colors.inputSurface, in: shape)
        .overlay {
            shape.strokeBorder(focus == field ? colors.accent : colors.border, lineWidth: focus == field ? 2 : 1)
                .allowsHitTesting(false)
        }
        .contentShape(shape)
        .onTapGesture { focus = field }
    }

    private var profileAvatar: some View {
        Group {
            if let image = UIImage(data: avatar) {
                Image(uiImage: image).resizable().scaledToFill()
            } else if let initial = normalizedName.first {
                Text(String(initial).uppercased())
                    .font(colors.font(.largeTitle, weight: .semibold))
                    .foregroundStyle(colors.accent)
            } else {
                Image(systemName: "person.fill").font(.system(size: 33, weight: .medium))
                    .foregroundStyle(colors.accent)
            }
        }
        .frame(width: 84, height: 84)
        .background(colors.avatarSurface, in: Circle())
        .clipShape(Circle())
        .overlay { Circle().strokeBorder(colors.accent.opacity(0.36), lineWidth: 1) }
        .accessibilityHidden(true)
    }

    private var initialSettings: some View {
        NavigationStack {
            QuickSetupView(cloud: cloud, network: network, onFinish: finish)
                .toolbar(.hidden, for: .navigationBar)
        }
        .task {
            cloud.start(container: context.container)
            network.start()
        }
    }

    private func save() {
        guard validProfile, !saving, !loadingPhoto else { return }
        let profileName = normalizedName
        let profileStatus = normalizedStatus
        saving = true
        issue = nil
        focus = nil
        Task { @MainActor in
            await Task.yield()
            cloud.start(container: context.container)
            saving = false
            guard cloud.store != nil, cloud.identityID != nil else {
                issue = cloud.lastIssue.isEmpty ? "Не удалось создать профиль. Повторите попытку." : cloud.lastIssue
                return
            }
            profileCreated()
            savedStatus = profileStatus
            savedAvatar = avatar
            UserDefaults.standard.set(Date(), forKey: "profileStatusChangedAt")
            savedName = profileName
        }
    }
}

struct Home: View {
    @Environment(\.modelContext) private var context
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Query(sort: \Contact.name) private var contacts: [Contact]
    private struct SyncState: Equatable {
        let phase: ScenePhase
        let accountVersion: Int
    }

    @Query(sort: \ContactFolder.name) private var folders: [ContactFolder]
    @StateObject private var cloud = CloudSession()
    @StateObject private var network = NetworkDiagnostics()
    @State private var needsOutgoingPass = false
    @State private var activeExchange: Task<UIBackgroundFetchResult, Never>?
    @State private var backgroundGrant = UIBackgroundTaskIdentifier.invalid
    @State private var finishingExchange: Task<Void, Never>?
    @StateObject private var calls = SubmarineCalls()
    @StateObject private var direct = DirectMessages()
    @ObservedObject private var ygg = YggMessages.shared
    @ObservedObject private var push = PushNotifications.shared
    @AppStorage("incomingCallPresentation") private var incomingPresentation = IncomingCallPresentation.floating.rawValue
    @State private var acceptedFloatingCall: String?
    private var floatingIncoming: SubmarineCalls.Call? {
        guard incomingPresentation == IncomingCallPresentation.floating.rawValue, calls.call?.phase == .incoming else { return nil }
        return calls.call
    }
    private var showsCallScreen: Bool {
        guard floatingIncoming == nil, let call = calls.call else { return false }
        if call.incoming, call.phase == .ended, incomingPresentation == IncomingCallPresentation.floating.rawValue {
            return call.id == acceptedFloatingCall
        }
        return true
    }

    @AppStorage("profileName") private var name = ""
    @AppStorage("profileStatus") private var status = "На своей волне 🌊"
    @AppStorage("showSavedChat") private var showSaved = true
    @AppStorage("showContactFolders") private var showFolders = true
    @AppStorage("showChatsCategoryLabel") private var chatsLabel = true
    @AppStorage("showCustomCategoryLabels") private var customLabels = true
    @AppStorage("showPendingCount") private var showPending = false
    @AppStorage("unreadCardWater") private var unreadCardWater = true
    @AppStorage("redUnreadBadges") private var redUnreadBadges = true
    @State private var unreadMotion = UnreadWaterMotion()
    @AppStorage("listWallpaper") private var wallpaper = true
    @AppStorage("chatWallpaper") private var chatWallpaper = true
    @AppStorage("listWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @AppStorage("chatWallpaperBrightness") private var chatBrightness = WallpaperBrightness.initial
    @AppStorage("customListWallpaper") private var customListWallpaper = ""
    @AppStorage("customChatWallpaper") private var customChatWallpaper = ""
    @State private var search = ""
    @State private var landscape = false
    @State private var selectedConversation: Conversation?
    @StateObject private var pets = ConversationPets()
    @State private var petsHidden = false
    @State private var homeUnread: [String: Int] = [:]
    @State private var visibleChatIDs = Set<String>()
    @State private var homeScrollPosition = ScrollPosition(idType: String.self)
    @State private var previousUnreadJump: String?
    @State private var pendingUnreadJump: String?
    @State private var initialListReady = false
    @State private var chatGroups: [GroupSnapshot] = []
    @State private var savedContact = Contact(saved: ())
    @State private var compactDetail: Conversation?
    @State private var preparedConversation: (id: String, lines: [ChatLine])?
    @State private var screenTurn: ScreenTurn?
    @State private var interfaceOrientation = UIInterfaceOrientation.unknown

    private enum Conversation: Identifiable, Hashable {
        static func == (lhs: Self, rhs: Self) -> Bool { lhs.id == rhs.id }
        func hash(into hasher: inout Hasher) { hasher.combine(id) }

        case contact(Contact)
        case group(String)
        case saved

        var id: String {
            switch self {
            case .contact(let value): value.fingerprint
            case .group(let id): id
            case .saved: "saved"
            }
        }
    }
    @State private var selectedFolder: PersistentIdentifier?
    @State private var listSheet: ListSheet?
    @State private var showSearch = false
    @State private var editingChatOrder = false
    @AppStorage("chatListOrder") private var chatListOrder = Data()
    @State private var showSettings = false
    @State private var widgetMacro: MacroWidgetKind?
    @State private var widgetTrainRouteID: String?
    @State private var submission: String?
    @State private var pending: Invitation?
    @State private var publicGroupPreview: PublicGroupPreview?
    @State private var publicContactPreview: PublicGroupPreview?
    @State private var groupLinkLookup: Task<Void, Never>?
    @State private var removing: Contact?
    @State private var renaming: Contact?
    @State private var error = ""

    private enum ListSheet: String, Identifiable {
        case add, group, folders, network, profile, contactInvitations, incomingRequests
        var id: String { rawValue }
    }

    private var colors = OceanColors()
    private var holiday = HolidayPreferences()

    private var shownContacts: [Contact] {
        let current = showFolders ? folders.first { $0.persistentModelID == selectedFolder } : nil
        let assigned = showFolders && current == nil ? Set(folders.flatMap(\.members)) : []
        let order = current?.orderedMembers ?? []
        return contacts.filter {
            (current?.members.contains($0.fingerprint) ?? !assigned.contains($0.fingerprint))
                && (search.isEmpty || $0.displayName.localizedCaseInsensitiveContains(search))
        }.sorted {
            if ($0.pinned == true) != ($1.pinned == true) { return $0.pinned == true }
            let left = order.firstIndex(of: $0.fingerprint) ?? Int.max
            let right = order.firstIndex(of: $1.fingerprint) ?? Int.max
            if left != right { return left < right }
            if ($0.rank ?? Int.max) != ($1.rank ?? Int.max) { return ($0.rank ?? Int.max) < ($1.rank ?? Int.max) }
            return $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending
        }
    }

    private var responsiveScene: some View {
        GeometryReader { geometry in
            let sideBySide = geometry.size.width > geometry.size.height && geometry.size.width >= 540
            Group {
                if sideBySide {
                    splitLayout(geometry)
                } else {
                    portraitLayout(geometry)
                }
            }
            .environment(\.conversationBottomInset, geometry.safeAreaInsets.bottom)
            .onChange(of: sideBySide, initial: true) { previous, current in
                landscape = current
                if current { compactDetail = nil }
                else if previous { compactDetail = selectedConversation }
            }
            .onChange(of: compactDetail?.id) { _, selected in
                if !landscape && selected == nil { selectedConversation = nil }
            }
        }
    }

    private var sceneWithPets: some View {
        responsiveScene
        .overlay {
            ConversationPetLayer(pets: pets, visible: calls.call == nil && !showSettings && !petsHidden && scenePhase == .active)
        }
        .coordinateSpace(name: ConversationPets.space)
        .simultaneousGesture(TapGesture().onEnded { pets.clearDust() }, isEnabled: pets.dust != nil)
        .onPreferenceChange(PetsHidden.self) { petsHidden = $0 }
        .onChange(of: cloud.identityID, initial: true) { pets.activate(cloud.identityID) }
        .onChange(of: selectedConversation?.id) { pets.clearDust() }
    }

    private var sceneWithRotation: some View {
        sceneWithPets
        .background {
            ScreenRotationReporter(onTurn: { screenTurn = $0 }, onOrientation: { orientation in
                withAnimation(reduceMotion || interfaceOrientation == .unknown ? nil : .easeInOut(duration: 0.24)) {
                    interfaceOrientation = orientation
                }
            })
                .allowsHitTesting(false)
        }
        .background(colors.background.ignoresSafeArea())
        .onChange(of: showFolders) { if !showFolders { selectedFolder = nil } }
        .onChange(of: selectedFolder) { editingChatOrder = false }
        .onChange(of: folders.map(\.persistentModelID)) {
            if let selectedFolder, !folders.contains(where: { $0.persistentModelID == selectedFolder }) {
                self.selectedFolder = nil
            }
        }
    }

    private var sceneWithCalls: some View {
        sceneWithRotation
        .overlay(alignment: .top) { incomingBanner }
        .animation(.easeInOut(duration: 0.24), value: floatingIncoming?.id)
        .onChange(of: calls.call?.phase) {
            if calls.call?.phase == .ended, !showsCallScreen { calls.close() }
            if UIApplication.shared.applicationState == .background, calls.call == nil || calls.call?.phase == .ended {
                finishExchangeOnLock()
            }
        }
        .fullScreenCover(isPresented: Binding(get: { showsCallScreen }, set: { showing in
            if !showing { calls.close() }
        })) {
            SubmarineCallScreen(calls: calls)
                .overlay(alignment: .top) { VPNNotice(network: network, calling: true, noticeID: "call/" + (calls.call?.id ?? "")).padding(.top, 56) }
        }
    }

    private var visibleMessageChats: Set<String> {
        guard scenePhase == .active, !showSettings, !showsCallScreen, listSheet == nil,
              renaming == nil, removing == nil, publicGroupPreview == nil, publicContactPreview == nil,
              pending == nil, widgetMacro == nil, error.isEmpty else { return [] }
        if let chat = landscape ? selectedConversation : compactDetail { return [chat.id] }
        return visibleChatIDs
    }

    private var presentedScene: some View {
        sceneWithCalls
        .sheet(item: $listSheet, onDismiss: importSubmitted) { sheet in
            listSheetContent(sheet)
        }
        .sheet(item: $renaming) { contact in
            LocalContactNameEditor(contact: contact)
        }
        .sheet(item: $removing) { contact in
            ContactRemovalSheet(name: contact.displayName) {
                removeContact(contact)
                removing = nil
            }
        }
        .sheet(item: $publicGroupPreview) { preview in
            PublicGroupApplicantView(preview: preview, cloud: cloud) { id in
                loadGroups()
                select(.group(id))
            }
        }
        .sheet(item: $publicContactPreview) { preview in
            PublicContactApplicantView(preview: preview, cloud: cloud)
        }
        .sheet(item: $pending) { invite in
            StandardContactInvitationView(invite: invite, cloud: cloud)
        }
        .alert("Submarine", isPresented: Binding(get: { !error.isEmpty }, set: { if !$0 { error = "" } })) {
            Button("Закрыть") { error = "" }
        } message: { Text(error) }
    }

    var body: some View {
        presentedScene
        .environmentObject(pets)
        .sheet(item: $widgetMacro) { MacroWidgetSettingsPage(kind: $0, trainRouteID: widgetTrainRouteID) }
        .onOpenURL { url in
            if url.isFileURL {
                do {
                    let value = try IOSPushRelay.readFile(url)
                    Task { self.error = await IOSPushRelay.shared.importRelay(value) }
                } catch { self.error = "Не удалось прочитать файл Relay." }
            } else if url.scheme == "submarine", url.host() == "push" {
                switch url.path() {
                case "/register": IOSPushRelay.shared.acceptCompanion(url)
                case "/open": Task {
                    await push.openCompanion()
                    refreshHomeUnread(forceBadge: true)
                }
                default: break
                }
            } else if url.scheme == "submarine", url.host() == "widget",
               let kind = MacroWidgetKind(rawValue: url.lastPathComponent) {
                widgetTrainRouteID = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "route" }?.value
                widgetMacro = kind
            } else {
                inspect(url.absoluteString)
            }
        }
        .onDisappear {
            push.visibleMessageChats = []
            if UserDefaults.standard.bool(forKey: "profileSignedOut") {
                cloud.packetCleanup.cancel()
                network.stop()
                finishingExchange?.cancel()
                activeExchange?.cancel()
                releaseExchangeGrant()
                direct.stop()
                YggMessages.shared.stop()
                cloud.onMessage = nil
                cloud.store?.onGroupNotification = nil
                calls.onVerifiedIncoming = nil
                push.refresh = nil
                push.refreshHosting = nil
                push.hostingMaintenanceNeeded = nil
                cloud.onPublished = nil
                cloud.onOutgoing = nil
                IOSPushRelay.shared.onPairingRequest = nil
                needsOutgoingPass = false
                IOSPushRelay.shared.grants = { [] }
                IOSPushRelay.shared.webGrants = { _ in [] }
                push.unregister()
                push.updateNativeBadge(0)
                direct.onMessage = { _, _ in }
                direct.onCall = { _, _ in false }
                calls.end()
                calls.close()
                VoicePlayback.shared.close()
                UNUserNotificationCenter.current().removeAllDeliveredNotifications()
                UNUserNotificationCenter.current().removeAllPendingNotificationRequests()
            }
        }
        .onChange(of: cloud.version, initial: true) { loadGroups() }
        .onChange(of: cloud.groupJoinReviewCounts) { loadHomeUnread() }
        .onChange(of: cloud.pendingContactReviews.count) { refreshHomeUnread() }
        .onChange(of: contacts.map(\.fingerprint)) { refreshHomeUnread() }
        .onChange(of: push.openChat, initial: true) {
            guard let id = push.openChat else { return }
            selectedFolder = showFolders ? ContactFolder.arranged(folders).first { $0.members.contains(id) }?.persistentModelID : nil
            search = ""
            showSearch = false
            if let contact = contacts.first(where: { $0.fingerprint == id }) {
                showSettings = false
                select(.contact(contact))
                push.openChat = nil
            } else if (try? cloud.store?.group(id)) != nil {
                showSettings = false
                select(.group(id))
                push.openChat = nil
            }
        }
        .onChange(of: visibleMessageChats, initial: true) { _, chats in
            push.visibleMessageChats = chats
        }
        .onAppear {
            push.visibleMessageChats = visibleMessageChats
            configureMessageSync()
        }
        .onChange(of: unreadWaterActive, initial: true) { _, active in unreadMotion.setActive(active) }
        .onDisappear { unreadMotion.setActive(false) }
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            while !Task.isCancelled {
                await cloud.tickContactInvitations()
                await cloud.tickGroupInvitations()
                await cloud.tickHostingRenewals()
                do { try await Task.sleep(for: .seconds(20)) }
                catch { return }
            }
        }
        .task(id: SyncState(phase: scenePhase, accountVersion: cloud.settingsVersion)) {
            guard scenePhase == .active else {
                network.stop()
                if scenePhase == .background { finishExchangeOnLock() }
                push.scheduleRefresh()
                return
            }
            configureMessageSync()
            await push.updatePermission()
            if PushNotifications.enabled { push.startRegistration() }
            network.start()
            Task.detached(priority: .utility) { try? MediaPreviewCache.pruneIfDue() }
            while !Task.isCancelled {
                direct.readiness = network.google?.available
                _ = await exchangeOnce()
                let interval: TimeInterval = calls.call == nil ? 5 : 2
                let delay = min(interval, max(0.5, cloud.nextFreshRetry?.timeIntervalSinceNow ?? interval))
                do { try await Task.sleep(for: .seconds(delay)) }
                catch { return }
            }
        }
    }

    @ViewBuilder private func listSheetContent(_ sheet: ListSheet) -> some View {
        switch sheet {
        case .add:
            AddContactSheet(cloud: cloud) { submission = $0; listSheet = nil }
        case .group:
            GroupInvitePicker(title: "Создать группу", contacts: groupInviteContacts, newGroup: true) { title, invitees in
                do {
                    guard let own = cloud.identityID else { throw ImportError.invalid }
                    var made: String?
                    try cloud.localChange { made = try $0.createGroup(title: title, invitees: invitees, own: own, name: name) }
                    listSheet = nil
                    if let made { select(.group(made)) }
                } catch { self.error = error.localizedDescription }
            }
        case .contactInvitations:
            PublicContactManagementView(cloud: cloud)
        case .incomingRequests:
            IncomingInvitationRequestsView(cloud: cloud, groups: chatGroups)
        case .folders:
            FolderSettings(contacts: contacts) { folder in
                selectedFolder = folder.persistentModelID
                listSheet = nil
            }
        case .profile:
            NavigationStack {
                OceanProfile(cloud: cloud)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("Назад") { listSheet = nil } }
                    }
            }
        case .network:
            NavigationStack {
                NetworkDetails(network: network, cloud: cloud)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Закрыть") { listSheet = nil }
                        }
                    }
            }
            .presentationDetents([.large])
            .presentationContentInteraction(.scrolls)
        }
    }

    private func configureMessageSync() {
        cloud.start(container: context.container)
        cloud.configureAttachmentVault { [weak cloud, weak calls] in
            guard let cloud, let calls, calls.call == nil else { return false }
            return (try? cloud.store?.pendingCount()) == 0
        }
        loadGroups()
        initialListReady = true
        calls.connect(to: cloud)
        calls.onVerifiedIncoming = { peer, id, video in notifyCall(peer: peer.id, id: id, video: video) }
        cloud.direct = direct
        direct.callHandshakeInProgress = { [weak calls] in
            guard let phase = calls?.call?.phase else { return false }
            return phase == .dialing || phase == .connecting || phase == .requestingPermission
        }
        YggMessages.shared.onRTCControl = { [weak direct] control, peer, crypto, store in
            direct?.receiveRTCControl(control, from: peer, crypto: crypto, store: store) == true
        }
        direct.onChange = { [weak cloud] in try? cloud?.localChange { _ in } }
        direct.onMessage = { peer, event in notify(peer: peer, event: event) }
        direct.onCall = { [weak cloud] peer, signal in cloud?.acceptCall(peer, signal: signal) == true }
        cloud.onMessage = { peer, event in notify(peer: peer, event: event) }
        cloud.store?.onGroupNotification = { note in notifyGroup(note) }
        push.refresh = {
            let result = await exchangeOnce()
            guard !Task.isCancelled, let retry = cloud.nextFreshRetry, retry.timeIntervalSinceNow <= 2.5,
                  UIApplication.shared.backgroundTimeRemaining > 6 else { return result }
            do { try await Task.sleep(for: .seconds(max(0, retry.timeIntervalSinceNow))) }
            catch { return result }
            let second = await exchangeOnce()
            return result == .newData ? result : second
        }
        push.hostingMaintenanceNeeded = { [weak cloud] in cloud?.hasHostingRenewals == true }
        push.refreshHosting = { [weak cloud] in await cloud?.tickHostingRenewals() }
        push.scheduleRefresh()
        cloud.onPublished = { IOSPushRelay.shared.wake($0) }
        cloud.onOutgoing = {
            needsOutgoingPass = true
            beginExchangeGrant()
            if activeExchange == nil { Task { _ = await exchangeOnce() } }
        }
        IOSPushRelay.shared.onPairingRequest = { [weak cloud] in cloud?.onOutgoing?() }
        IOSPushRelay.shared.grants = {
            let peers = contacts.map(\.fingerprint)
            let activeGroups = chatGroups.filter { !$0.invited && !$0.closed }
            let groupMembers = activeGroups.flatMap { Array($0.members) }
            return peers + groupMembers
        }
        IOSPushRelay.shared.webGrants = { kind in
            let settings = UserDefaults.standard
            let enabled = settings.object(forKey: kind == "call" ? "callNotifications" : "messageNotifications") as? Bool ?? true
            guard enabled else { return [] }
            let peers = contacts.filter { $0.notificationsMuted != true }.map(\.fingerprint)
            guard kind == "wake" else { return peers }
            let groupMembers = chatGroups.filter { !$0.invited && !$0.closed && !$0.muted }.flatMap { Array($0.members) }
            return peers + groupMembers
        }
    }

    @ViewBuilder private var incomingBanner: some View {
        if let call = floatingIncoming {
            let display = contacts.first(where: { $0.fingerprint == call.peer.id })?.displayName ?? call.peer.name
            IncomingCallBanner(name: display, video: call.video) {
                acceptedFloatingCall = call.id
                calls.accept()
            } decline: {
                calls.end()
                calls.close()
            }
            .overlay(alignment: .bottom) {
                VPNNotice(network: network, calling: true, noticeID: "call/" + call.id).offset(y: 90).id(call.id)
            }
            .transition(.move(edge: .top).combined(with: .opacity))
        }
    }

    // A grant belongs to the exchange, so changing scene phase cannot cancel an in-flight packet.
    private func exchangeOnce() async -> UIBackgroundFetchResult {
        if let activeExchange { return await activeExchange.value }
        beginExchangeGrant()
        let job = Task {
            var result: UIBackgroundFetchResult
            repeat {
                needsOutgoingPass = false
                result = await synchronizeMessages()
            } while needsOutgoingPass && !Task.isCancelled
            return result
        }
        activeExchange = job
        let result = await job.value
        activeExchange = nil
        if finishingExchange == nil { releaseExchangeGrant() }
        return result
    }

    private func beginExchangeGrant() {
        guard backgroundGrant == .invalid else { return }
        backgroundGrant = UIApplication.shared.beginBackgroundTask(withName: "Submarine delivery") {
            finishingExchange?.cancel()
            activeExchange?.cancel()
            releaseExchangeGrant()
        }
    }

    private func releaseExchangeGrant() {
        if backgroundGrant != .invalid {
            UIApplication.shared.endBackgroundTask(backgroundGrant)
            backgroundGrant = .invalid
        }
    }

    private func finishExchangeOnLock() {
        guard finishingExchange == nil else { return }
        beginExchangeGrant()
        guard backgroundGrant != .invalid else { return }
        finishingExchange = Task {
            defer {
                finishingExchange = nil
                if activeExchange == nil { releaseExchangeGrant() }
            }
            let deadline = Date.now.addingTimeInterval(20)
            if let activeExchange { _ = await activeExchange.value }
            // Check once even with an empty outbox. New incoming packets may already be available.
            while !Task.isCancelled, UIApplication.shared.applicationState == .background,
                  UIApplication.shared.backgroundTimeRemaining > 5, Date.now < deadline {
                _ = await exchangeOnce()
                // Briefly retain existing connections during app switches and finish active transfers.
                guard !direct.routes.isEmpty || !YggMessages.shared.activePeers.isEmpty ||
                        !YggMessages.shared.sending.isEmpty || (try? cloud.store?.hasWorkOnLock()) == true else { break }
                do { try await Task.sleep(for: .seconds(3)) } catch { break }
            }
            if !UserDefaults.standard.bool(forKey: "profileSignedOut"),
               UIApplication.shared.applicationState == .background, calls.call == nil || calls.call?.phase == .ended {
                direct.suspendForBackground()
                YggMessages.shared.suspendForBackground()
            }
        }
    }

    private func synchronizeMessages() async -> UIBackgroundFetchResult {
        let version = cloud.version
        let profileName = UserDefaults.standard.string(forKey: "profileName") ?? name
        let profileStatus = UserDefaults.standard.string(forKey: "profileStatus") ?? status
        guard let current = try? context.fetch(FetchDescriptor<Contact>()) else { return .failed }
        let focusedPeer = UIApplication.shared.applicationState == .active && !showSettings
            ? selectedConversation?.id : nil
        let exchanged = await cloud.tick(contacts: current.map(\.invitation), name: profileName,
                         status: String(decoding: profileStatus.utf16.prefix(80), as: UTF16.self), focusedPeer: focusedPeer) { peer, packet, pulse in
            guard let contact = current.first(where: { $0.fingerprint == peer }) else { return }
            if let nickname = packet.nickname {
                let previous = NicknameAnnouncement.parse(contact.remoteNicknameAppearance)
                if nickname.revision > (previous?.revision ?? 0) {
                    contact.remoteNicknameAppearance = nickname.wireValue
                    try? context.save()
                }
                return
            }
            if let pulse {
                guard pulse > (contact.lastPresence ?? .distantPast) else { return }
                contact.lastPresence = pulse
            }
            if let activity = packet.presence.map({ min($0, .now) }),
               activity > (contact.lastActivity ?? .distantPast) {
                contact.lastActivity = activity
            }
            contact.remoteStatus = packet.status
            if let avatar = packet.avatar, avatar.utf8.count <= 65_536 {
                if avatar.isEmpty { contact.remoteAvatar = nil }
                else if let bytes = Data(base64Encoded: avatar), UIImage(data: bytes) != nil { contact.remoteAvatar = bytes }
            }
            try? context.save()
        }
        if Task.isCancelled { return .failed }
        refreshHomeUnread()
        IOSPushRelay.shared.submitIfReady()
        if UIApplication.shared.applicationState != .active {
            await IOSPushRelay.shared.flushWebBadge()
        } else {
            AttachmentVaultCoordinator.shared.schedule()
        }
        if cloud.version != version { return .newData }
        return exchanged ? .noData : .failed
    }

    private func notify(peer: String, event: ChatEvent) {
        if let store = cloud.store, let count = try? store.unread(peer: peer) {
            homeUnread[peer] = count > 0 ? count : nil
        }
        let settings = UserDefaults.standard
        let age = Date().timeIntervalSince1970 - Double(event.timestamp) / 1000
        guard settings.object(forKey: "messageNotifications") as? Bool ?? true,
              (-15...180).contains(age),
              !push.suppressVisibleMessage(peer),
              let contact = contacts.first(where: { $0.fingerprint == peer }), contact.notificationsMuted != true else { return }
        var body = "Новое сообщение"
        if NotificationPrivacy.showsPreviews {
            if ChatEvent.radiogramText(event.text) != nil { body = "Радиограмма" }
            else if !event.text.isEmpty { body = String(event.text.prefix(140)) }
            else if let file = event.attachment { body = file.notificationName }
        }
        postNotification(id: event.id, title: contact.displayName, body: body, peer: peer,
                         sound: contact.notificationSoundMuted != true, isMessage: true, includesPreview: body != "Новое сообщение")
    }

    private func notifyCall(peer: String, id: String, video: Bool) {
        let settings = UserDefaults.standard
        guard UIApplication.shared.applicationState != .active,
              settings.object(forKey: "callNotifications") as? Bool ?? true,
              let contact = contacts.first(where: { $0.fingerprint == peer }), contact.notificationsMuted != true else { return }
        postNotification(id: "call-" + id, title: contact.displayName,
                         body: video ? "Входящий видеозвонок" : "Входящий звонок", peer: peer,
                         sound: contact.notificationSoundMuted != true)
    }

    private func notifyGroup(_ note: GroupNotification) {
        let group = note.group
        let settings = UserDefaults.standard
        guard settings.object(forKey: "messageNotifications") as? Bool ?? true, !group.muted else { return }
        let body: String
        if let line = note.line {
            guard !push.suppressVisibleMessage(group.id) else { return }
            let age = Date().timeIntervalSince1970 - Double(line.time) / 1000
            guard (-15...180).contains(age) else { return }
            if NotificationPrivacy.showsPreviews, let snippet = line.text.isEmpty ? line.attachment?.notificationName : String(line.text.prefix(140)) {
                body = line.name + " · " + snippet
            } else { body = "Новое сообщение" }
        } else {
            guard UIApplication.shared.applicationState != .active || selectedConversation?.id != group.id || showSettings else { return }
            body = "Приглашение в группу"
        }
        postNotification(id: note.eventID, title: group.title, body: body, peer: group.id,
                         sound: group.soundMuted != true, isMessage: note.line != nil,
                         includesPreview: note.line != nil && body != "Новое сообщение")
    }

    private func postNotification(id: String, title: String, body: String, peer: String, sound: Bool,
                                  isMessage: Bool = false, includesPreview: Bool = false) {
        let content = UNMutableNotificationContent()
        let hidden = NotificationPrivacy.hidesDetails
        content.title = hidden ? "Submarine" : title
        content.body = hidden ? "Откройте и разблокируйте приложение" : body
        content.sound = sound ? .default : nil
        content.threadIdentifier = hidden ? "submarine-locked" : peer
        content.userInfo = ["submarine_chat": peer, NotificationPrivacy.privateKey: hidden,
                            NotificationPrivacy.previewIncludedKey: includesPreview && !hidden,
                            PushNotifications.messageNotificationKey: isMessage]
        let request = UNNotificationRequest(identifier: id, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { _ in }
    }

    private func portraitLayout(_ geometry: GeometryProxy) -> some View {
        let frame = geometry.frame(in: .global)
        let safe = geometry.safeAreaInsets
        let viewport = WallpaperViewport(
            frame: CGRect(x: frame.minX - safe.leading, y: frame.minY - safe.top,
                          width: frame.width + safe.leading + safe.trailing,
                          height: frame.height + safe.top + safe.bottom),
            image: "OceanPortrait", brightness: brightness, custom: customListWallpaper)
        let chat = WallpaperViewport(frame: viewport.frame, image: viewport.image, brightness: chatBrightness,
                                     custom: customChatWallpaper)
        return ScreenSwap(compactDetail, depth: { $0 == nil ? 0 : 1 }) { displayed in
            if let displayed {
                detail(displayed)
                    .id(displayed.id)
                    .environment(\.outerWallpaperViewport, chat)
            } else {
                homeAndSettings()
                    .environment(\.outerWallpaperViewport, viewport)
            }
        }
        .background(alignment: .topLeading) {
            paneBackdrop(viewport, enabled: wallpaper)
                .offset(x: -safe.leading, y: -safe.top)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
    }

    private func splitLayout(_ geometry: GeometryProxy) -> some View {
        let frame = geometry.frame(in: .global)
        let safe = geometry.safeAreaInsets
        let leftWidth = min(max(280, geometry.size.width * 0.40), 420)
        // Read the active scene during layout so initial landscape presentation does not wait for the reporter.
        let activeScene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.windows.contains(where: \.isKeyWindow) }
        let orientation = activeScene?.interfaceOrientation ?? interfaceOrientation
        let reclaimedLeading = orientation == .landscapeLeft ? max(0, safe.leading - 12) : 0
        let reclaimedTrailing = orientation == .landscapeRight ? max(0, safe.trailing - 12) : 0
        let height = frame.height + safe.top + safe.bottom
        let left = WallpaperViewport(
            frame: CGRect(x: frame.minX - safe.leading, y: frame.minY - safe.top,
                          width: leftWidth + safe.leading, height: height),
            image: "OceanLandscapeSoft", brightness: brightness, shade: 0.12, custom: customListWallpaper)
        let right = WallpaperViewport(
            frame: CGRect(x: frame.minX + leftWidth, y: frame.minY - safe.top,
                          width: frame.width - leftWidth + safe.trailing, height: height),
            image: "OceanLandscape", brightness: chatBrightness, custom: customChatWallpaper)
        let obscured = showSettings
        let lowerMargin = ConversationHistoryLayout.composerDrop(bottomInset: safe.bottom, editing: false)
        return HStack(spacing: 0) {
            homeAndSettings(reclaimedLeading: reclaimedLeading)
                .ignoresSafeArea(.container, edges: reclaimedLeading > 0 ? .leading : [])
                .frame(width: leftWidth + reclaimedLeading)
                .environment(\.outerWallpaperViewport, left)
            Divider()
            ScreenSwap(selectedConversation, depth: { $0 == nil ? 0 : 1 }) { conversation in
                if let conversation {
                    detail(conversation).id(conversation.id)
                } else {
                    ContentUnavailableView("Выберите диалог", systemImage: "bubble.left.and.bubble.right")
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .environment(\.outerWallpaperViewport, right)
            .ignoresSafeArea(.container, edges: reclaimedTrailing > 0 ? .trailing : [])
            .blur(radius: obscured ? 7 : 0, opaque: false)
            .overlay { Color.black.opacity(obscured ? 0.25 : 0).allowsHitTesting(false) }
            .opacity(obscured ? 0.78 : 1)
            .disabled(showSettings)
            .allowsHitTesting(!showSettings)
            .accessibilityHidden(showSettings)
            .padding(.bottom, lowerMargin)
            .clipped()
            .padding(.bottom, -lowerMargin)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: obscured)
        }
        .padding(.leading, -reclaimedLeading)
        .padding(.trailing, -reclaimedTrailing)
        .background(alignment: .topLeading) {
            HStack(spacing: 0) {
                paneBackdrop(left, enabled: wallpaper)
                paneBackdrop(right, enabled: chatWallpaper && selectedConversation != nil)
            }
            .offset(x: -safe.leading, y: -safe.top)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }

    private func homeAndSettings(reclaimedLeading: CGFloat = 0) -> some View {
        ScreenSwap(showSettings, depth: { $0 ? 1 : 0 }) { settings in
            if settings {
                NavigationStack {
                    OceanSettings(cloud: cloud, network: network, reclaimedLeading: reclaimedLeading) { showSettings = false }
                        .ignoresSafeArea(.container, edges: reclaimedLeading > 0 ? .leading : [])
                        .environment(\.sharedWallpaper, false)
                }
            } else {
                homePanel
            }
        }
        .environment(\.sharedWallpaper, true)
    }

    private func paneBackdrop(_ viewport: WallpaperViewport, enabled: Bool) -> some View {
        Group {
            if enabled {
                OceanWallpaperArt(image: viewport.image, size: viewport.frame.size, brightness: viewport.brightness,
                                  custom: viewport.custom)
            } else { colors.background }
        }
        .frame(width: viewport.frame.width, height: viewport.frame.height)
        .clipped()
        .overlay { Color.black.opacity(viewport.shade) }
    }

    @ViewBuilder private func detail(_ conversation: Conversation) -> some View {
        switch conversation {
        case .contact(let contact):
            ChatView(cloud: cloud, calls: calls, direct: direct, contact: contact, showsBack: !landscape,
                     initialHistory: historySeed(conversation.id), goBack: closeConversation,
                     openGroup: { select(.group($0)) }) { removing = contact }
                .overlay(alignment: .top) { VPNNotice(network: network, noticeID: "chat/" + contact.fingerprint).padding(.top, 70).id(contact.fingerprint) }
        case .group(let id):
            GroupChatView(id: id, showsBack: !landscape, onClose: {
                selectedConversation = nil
                compactDetail = nil
            }, cloud: cloud, direct: direct)
                .overlay(alignment: .top) { VPNNotice(network: network, noticeID: "group/" + id).padding(.top, 70).id(id) }
        case .saved:
            ChatView(cloud: cloud, calls: calls, direct: direct, contact: savedContact, showsBack: !landscape,
                     initialHistory: historySeed(conversation.id), goBack: closeConversation) {}
        }
    }

    private var groupInviteContacts: [Contact] {
        contacts.filter { (try? Invitation.parse($0.invitation, own: cloud.identityID ?? ""))?.isCloud == true }
    }

    private var shownGroups: [GroupSnapshot] {
        let folder = showFolders ? folders.first(where: { $0.persistentModelID == selectedFolder }) : nil
        let assigned = showFolders ? Set(folders.flatMap(\.members)) : []
        return chatGroups.filter {
            (folder?.members.contains($0.id) ?? !assigned.contains($0.id))
                && (search.isEmpty || $0.title.localizedCaseInsensitiveContains(search))
        }
    }

    private var defaultChatOrder: [String] {
        (try? JSONDecoder().decode([String].self, from: chatListOrder)) ?? []
    }

    private func orderChats<T>(_ rows: [T], id: (T) -> String, preferred: [String]) -> [T] {
        let byID = Dictionary(uniqueKeysWithValues: rows.map { (id($0), $0) })
        var used = Set<String>()
        return preferred.compactMap { key in used.insert(key).inserted ? byID[key] : nil }
            + rows.filter { !used.contains(id($0)) }
    }

    private var visibleConversations: [Conversation] {
        let rows = shownGroups.map { Conversation.group($0.id) } + shownContacts.map(Conversation.contact)
        let folder = showFolders ? folders.first(where: { $0.persistentModelID == selectedFolder }) : nil
        return orderChats(rows, id: \.id, preferred: (folder?.orderedMembers ?? []) + defaultChatOrder)
    }

    private var offscreenUnreadCount: Int {
        homeUnread.reduce(0) { $0 + (visibleChatIDs.contains($1.key) ? 0 : $1.value) }
    }

    private func jumpToUnreadChat() {
        let available = chatGroups.map(\.id) + contacts.map(\.fingerprint)
        let categories = showFolders ? ContactFolder.arranged(folders) : []
        let assigned = Set(categories.flatMap(\.members))
        let defaultOrder = orderChats(available.filter { !assigned.contains($0) }, id: { $0 }, preferred: defaultChatOrder)
        var ordered = defaultOrder
        for category in categories {
            let categoryIDs = Set(category.members)
            ordered += orderChats(available.filter(categoryIDs.contains), id: { $0 },
                                  preferred: category.orderedMembers + defaultChatOrder)
        }
        let start = previousUnreadJump.flatMap { ordered.firstIndex(of: $0) }.map { $0 + 1 } ?? 0
        let next = (Array(ordered.dropFirst(start)) + ordered.prefix(start)).first {
            !visibleChatIDs.contains($0) && homeUnread[$0, default: 0] > 0
        }
        guard let next else { return }
        previousUnreadJump = next
        let folder = categories.first { $0.members.contains(next) }
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) {
            selectedFolder = folder?.persistentModelID
            showSearch = false
            search = ""
            pendingUnreadJump = next
        }
    }

    private func moveChat(_ source: String, to destination: String) -> Bool {
        guard editingChatOrder, source != destination else { return false }
        var order = visibleConversations.map(\.id)
        guard let from = order.firstIndex(of: source), let to = order.firstIndex(of: destination) else { return false }
        order.remove(at: from)
        order.insert(source, at: to)
        do {
            try withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.25)) {
                if showFolders, let folder = folders.first(where: { $0.persistentModelID == selectedFolder }) {
                    folder.memberOrder = try JSONEncoder().encode(order)
                    try context.save()
                } else {
                    let previous = (try? JSONDecoder().decode([String].self, from: chatListOrder)) ?? []
                    let moved = Set(order)
                    chatListOrder = try JSONEncoder().encode(order + previous.filter { !moved.contains($0) })
                }
            }
            return true
        } catch {
            context.rollback()
            self.error = error.localizedDescription
            return false
        }
    }

    @ViewBuilder private func conversationRow(_ conversation: Conversation) -> some View {
        let row = HStack(spacing: 8) {
            switch conversation {
            case .contact(let contact): contactRow(contact).disabled(editingChatOrder)
            case .group(let id):
                if let group = chatGroups.first(where: { $0.id == id }) {
                    groupRow(group).disabled(editingChatOrder)
                }
            case .saved: EmptyView()
            }
            if editingChatOrder {
                Image(systemName: "line.3.horizontal")
                    .font(.body.weight(.medium)).foregroundStyle(colors.accent)
                    .frame(width: 44, height: 44)
                    .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                    .draggable(conversation.id)
                    .accessibilityLabel("Перетащить чат")
                    .accessibilityAction(named: "Переместить выше") { moveChatOneStep(conversation.id, offset: -1) }
                    .accessibilityAction(named: "Переместить ниже") { moveChatOneStep(conversation.id, offset: 1) }
                    .transition(.move(edge: .trailing).combined(with: .opacity))
            }
        }
        if editingChatOrder {
            row.dropDestination(for: String.self) { items, _ in
                guard let dragged = items.first else { return false }
                return moveChat(dragged, to: conversation.id)
            }
        } else {
            row
        }
    }

    private func moveChatOneStep(_ id: String, offset: Int) {
        let rows = visibleConversations
        guard let index = rows.firstIndex(where: { $0.id == id }), rows.indices.contains(index + offset) else { return }
        _ = moveChat(id, to: rows[index + offset].id)
    }

    private func loadGroups() {
        let groups = (try? cloud.store?.groups()) ?? []
        if chatGroups != groups { chatGroups = groups }
        loadHomeUnread()
    }

    private func loadHomeUnread() {
        refreshHomeUnread()
        IOSPushRelay.shared.submitIfReady()
    }

    private func refreshHomeUnread(forceBadge: Bool = false) {
        guard let store = cloud.store else {
            homeUnread = [:]
            return
        }
        var counts: [String: Int] = [:]
        for contact in contacts {
            let total = (try? store.unread(peer: contact.fingerprint)) ?? 0
            if total > 0 { counts[contact.fingerprint] = total }
        }
        for group in chatGroups {
            let messages = (try? store.groupUnread(group.id)) ?? 0
            let invitations = group.invited && !group.requested ? 1 : 0
            let total = messages + invitations + group.contactRequests.count + cloud.groupJoinReviewCounts[group.id, default: 0]
            if total > 0 { counts[group.id] = total }
        }
        if homeUnread != counts { homeUnread = counts }
        var badge = counts.values.reduce(0, +) + cloud.pendingContactReviews.count
        for contact in contacts {
            badge += (try? store.unseenReactionTargets(peer: contact.fingerprint).count) ?? 0
        }
        for group in chatGroups {
            badge += (try? store.groupUnseenReactionTargets(group.id).count) ?? 0
        }
        push.updateNativeBadge(badge)
        if IOSPushRelay.shared.webCompanion {
            IOSPushRelay.shared.updateWebBadge(badge, force: forceBadge)
        }
    }

    private var unreadWaterActive: Bool {
        unreadCardWater && !reduceMotion && !editingChatOrder && !showSettings && scenePhase == .active
            && (landscape || compactDetail == nil) && !homeUnread.isEmpty
    }

    private func conversationCard<Content: View>(_ content: Content, id: String, tint: Color) -> some View {
        content
            .frame(maxWidth: .infinity, alignment: .leading)
            .background {
                ZStack {
                    Color.clear.oceanGlass(in: Capsule(), tint: tint)
                    if unreadCardWater, !editingChatOrder {
                        let seed = id.utf8.reduce(0) { ($0 &* 31) &+ Int($1) }
                        UnreadCardWater(motion: unreadMotion, orientation: interfaceOrientation,
                                        seed: seed, accent: colors.accent, active: homeUnread[id, default: 0] > 0)
                    }
                }
                .allowsHitTesting(false)
            }
    }

    private func groupRow(_ group: GroupSnapshot) -> some View {
        let avatarInset: CGFloat = landscape ? 5 : 12
        return Button { select(.group(group.id)) } label: {
            let content = HStack(spacing: 13) {
                Group {
                    if let id = group.avatarEvent, let bytes = try? cloud.store?.attachment(eventID: id),
                       let image = UIImage(data: bytes) {
                        Image(uiImage: image).resizable().scaledToFill()
                    } else { Image(systemName: "person.2.fill").foregroundStyle(colors.accent) }
                }
                .frame(width: 46, height: 46)
                .background(colors.avatarSurface, in: Circle()).clipShape(Circle())
                VStack(alignment: .leading, spacing: 6) {
                    HStack(spacing: 5) {
                        Text(group.title).font(colors.font(.headline, weight: .semibold)).lineLimit(1)
                        ChatNotificationMark(muted: group.muted, soundMuted: group.soundMuted == true)
                    }
                    Text(group.invited ? (group.requested ? "Ждём подтверждения" : "Приглашение в группу")
                         : group.status.isEmpty ? "\(group.members.count) участников" : group.status)
                        .font(colors.font(.footnote)).foregroundStyle(colors.secondary).lineLimit(1)
                }
                Spacer(minLength: 4)
                if let unread = homeUnread[group.id], unread > 0 {
                    unreadCardBadge(unread)
                }
            }
            .padding(.trailing, 14)
            .padding(.leading, avatarInset).padding(.vertical, avatarInset)
            .foregroundStyle(colors.foreground)
            conversationCard(content, id: group.id, tint: landscape && selectedConversation?.id == group.id
                             ? colors.raised.mix(with: colors.accent, by: 0.13) : colors.surface)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button(group.muted ? "Включить уведомления" : "Выключить уведомления",
                   systemImage: group.muted ? "bell" : "bell.slash") {
                do { try cloud.localChange { try $0.configureGroupNotifications(group.id, muted: !group.muted) } }
                catch { self.error = error.localizedDescription }
            }
            Button(group.soundMuted == true ? "Включить звук" : "Выключить звук",
                   systemImage: group.soundMuted == true ? "speaker.wave.2" : "speaker.slash") {
                do { try cloud.localChange { try $0.configureGroupNotifications(group.id, soundMuted: group.soundMuted != true) } }
                catch { self.error = error.localizedDescription }
            }
        }
    }

    private func historySeed(_ id: String) -> [ChatLine]? {
        if let preparedConversation, preparedConversation.id == id { return preparedConversation.lines }
        return try? cloud.store?.page(peer: id, count: 51)
    }

    private func closeConversation() {
        compactDetail = nil
        selectedConversation = nil
        preparedConversation = nil
    }

    private func select(_ conversation: Conversation) {
        switch conversation {
        case .contact, .saved:
            if let lines = try? cloud.store?.page(peer: conversation.id, count: 51) {
                preparedConversation = (conversation.id, lines)
            }
        case .group:
            preparedConversation = nil
        }
        selectedConversation = conversation
        if !landscape { compactDetail = conversation }
    }

    private var homePanel: some View {
        ScrollViewReader { reader in
            ScrollView {
                    LazyVStack(alignment: .leading, spacing: landscape ? 5 : 10) {
                        header
                        if showFolders { folderBar }
                        listHeading
                        if showSearch { searchField.transition(reduceMotion ? .opacity : .scale(scale: 0.96, anchor: .top).combined(with: .opacity)) }
                        if showPending, let count = try? cloud.store?.pendingCount(), count > 0 {
                            Label("В очереди: \(count)", systemImage: "clock")
                                .font(colors.font(.caption)).foregroundStyle(colors.secondary)
                        }
                        if initialListReady {
                            if showSaved && search.isEmpty && selectedFolder == nil {
                                contactRow(savedContact)
                            }
                            ForEach(visibleConversations) { conversation in
                                conversationRow(conversation).id(conversation.id)
                            }
                            if shownContacts.isEmpty && shownGroups.isEmpty {
                                ContentUnavailableView(
                                    search.isEmpty ? "Здесь появятся ваши контакты" : "Контакты не найдены",
                                    systemImage: search.isEmpty ? "person.2" : "magnifyingglass"
                                )
                                .foregroundStyle(colors.secondary)
                                .padding(.top, 12)
                            }
                        }
                    }
                    .padding(.horizontal, 18)
                    .padding(.bottom, 10)
                    .scrollTargetLayout()
            }
            .scrollPosition($homeScrollPosition)
            .onScrollTargetVisibilityChange(idType: String.self, threshold: 0.35) { visibleChatIDs = Set($0) }
            .task(id: pendingUnreadJump) {
                guard let target = pendingUnreadJump else { return }
                await Task.yield()
                guard !Task.isCancelled else { return }
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.30)) { reader.scrollTo(target, anchor: .center) }
                do { try await Task.sleep(for: .milliseconds(320)) }
                catch { return }
                if pendingUnreadJump == target { pendingUnreadJump = nil }
            }
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.25), value: showSearch)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.25), value: editingChatOrder)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: search)
            .oceanScrollTopShade(depth: 88, extendsToScreenTop: true)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                HStack(spacing: 12) {
                    FloatingVoicePlayer()
                    Spacer(minLength: 0)
                    Button { showSettings = true } label: {
                        HelmMark(color: colors.foreground, turn: screenTurn)
                            .frame(width: 32, height: 32)
                            .frame(width: landscape ? 48 : 56, height: landscape ? 48 : 56)
                            .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                            .contentShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Настройки")
                }
                .padding(.horizontal, 20)
                .padding(.bottom, landscape ? 3 : 14)
            }
            .overlay(alignment: .bottomTrailing) {
                floatingHomeButtons(landscape: landscape)
            }
        }
            .modifier(OceanScene(wallpaper: wallpaper, brightness: brightness))
            .toolbar(.hidden, for: .navigationBar)


    }

    private var incomingRequestCount: Int {
        let ownedGroups = chatGroups.filter { $0.owner == cloud.identityID && !$0.closed }
        let groupCount = ownedGroups.reduce(0) { $0 + cloud.groupJoinReviewCounts[$1.id, default: 0] }
        return cloud.pendingContactReviews.count + groupCount
    }

    private func floatingHomeButtons(landscape: Bool) -> some View {
        let diameter: CGFloat = landscape ? 48 : 56
        let transition: AnyTransition = reduceMotion ? .opacity : .scale(scale: 0.78, anchor: .bottomTrailing).combined(with: .offset(y: 8)).combined(with: .opacity)
        let requests = !editingChatOrder && incomingRequestCount > 0
        let unread = !editingChatOrder && offscreenUnreadCount > 0
        return VStack(spacing: 10) {
            if requests {
                FloatingCountButton(title: "Входящие заявки", icon: "person.badge.plus", count: incomingRequestCount, diameter: diameter) {
                    listSheet = .incomingRequests
                }.transition(transition)
            }
            if unread {
                FloatingCountButton(title: "К непрочитанным чатам", icon: "bell.fill", count: offscreenUnreadCount,
                                    diameter: diameter, action: jumpToUnreadChat).transition(transition)
            }
        }
        .padding(.trailing, 20)
        .padding(.bottom, diameter + (landscape ? 3 : 14) + 10)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.23), value: requests)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.23), value: unread)
    }

    private var header: some View {
        HStack(spacing: 12) {
            Button { listSheet = .profile } label: {
                VStack(alignment: .leading, spacing: 5) {
                    Text("НА СВОЕЙ ВОЛНЕ")
                        .font(.caption2.weight(.semibold)).tracking(3).foregroundStyle(colors.secondary)
                    AnimatedWordmark(access: network.access)
                }
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Профиль Submarine")
            .accessibilityValue(network.access.title)
            Spacer()
            Button { listSheet = .network } label: {
                StatusPorthole(access: network.access, compact: true, elapsed: network.bezelSeconds)
                    .frame(width: landscape ? 62 : 68, height: landscape ? 62 : 68)
                    .modifier(FestivePortholeHat(visible: holiday.mode.active && holiday.showsHat))
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(network.access.title)
            .accessibilityHint("Открыть проверку сети")
        }
        .padding(.top, landscape ? 6 : 14)
        .padding(.bottom, landscape ? 3 : 12)
        .background(alignment: .bottom) {
            AudioSpectrumBackdrop(.home).frame(height: 64)
                .allowsHitTesting(false).accessibilityHidden(true)
        }
        .background { if holiday.mode.active && holiday.snow { HolidaySnow() } }
        .padding(.top, holiday.mode.active ? 27 : 0)
        .overlay(alignment: .top) {
            if holiday.mode.active { HolidayGarland(style: holiday.style, motion: holiday.motion) }
        }
    }

    private var listHeading: some View {
        HStack(spacing: 3) {
            Text("Сообщения").font(colors.font(.title2, weight: .semibold))
                .lineLimit(1).minimumScaleFactor(0.74).accessibilityAddTraits(.isHeader)
            Spacer(minLength: 10)
            Button {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.25)) {
                    editingChatOrder = false
                    showSearch.toggle()
                    if !showSearch { search = "" }
                }
            } label: {
                Image(systemName: showSearch ? "xmark.circle" : "magnifyingglass").frame(width: 40, height: 40)
            }
            .buttonStyle(.plain).accessibilityLabel(showSearch ? "Закрыть поиск" : "Поиск")
            Button {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.25)) {
                    editingChatOrder.toggle()
                    if editingChatOrder { showSearch = false; search = "" }
                }
            } label: {
                Image(systemName: editingChatOrder ? "checkmark" : "pencil").frame(width: 40, height: 40)
                    .contentTransition(.symbolEffect(.replace))
            }
            .buttonStyle(.plain).accessibilityLabel(editingChatOrder ? "Сохранить порядок" : "Изменить порядок")
            .disabled(!editingChatOrder && visibleConversations.count < 2 && !showSearch)
            ChatHeaderMenu(title: "Добавить") {
                Image(systemName: "plus").font(.system(size: 21, weight: .semibold))
                    .frame(width: 40, height: 40)
                    .overlay(alignment: .topTrailing) {
                        if !cloud.pendingContactReviews.isEmpty {
                            unreadCardBadge(cloud.pendingContactReviews.count).offset(x: 4, y: -4)
                                .allowsHitTesting(false)
                        }
                    }
            } options: {
                ChatHeaderMenuAction("Добавить контакт", systemImage: "person.badge.plus") { listSheet = .add }
                if cloud.contactHosting != nil || cloud.hasContactInvitationsToManage {
                    ChatHeaderMenuAction("Заявки в контакты", systemImage: "person.2.badge.plus") { listSheet = .contactInvitations }
                } else if !cloud.contactInvitations.applications.isEmpty {
                    ChatHeaderMenuAction("Отправленные заявки", systemImage: "paperplane") { listSheet = .contactInvitations }
                }
                ChatHeaderMenuAction("Создать группу", systemImage: "person.3.sequence") { listSheet = .group }
            }
        }
        .padding(.top, 5)
    }

    private var searchField: some View {
        VStack(alignment: .leading, spacing: 6) {
            TextField("Поиск по чатам", text: $search)
                .font(colors.font(.body)).autocorrectionDisabled()
                .padding(.horizontal, 14).frame(minHeight: 44)
                .oceanGlass(in: RoundedRectangle(cornerRadius: 17), tint: colors.inputSurface)

        }
    }

    @ScaledMetric(relativeTo: .footnote) private var categoryHeight = 44.0

    private var folderBar: some View {
        HStack(spacing: 8) {
            ScrollView(.horizontal) {
                HStack(spacing: 8) {
                    folderButton("Чаты", id: nil, showsTitle: chatsLabel)
                    ForEach(ContactFolder.arranged(folders)) { folder in
                        folderButton(folder.name, id: folder.persistentModelID,
                                     showsTitle: customLabels, symbol: folder.symbol)
                    }
                }
            }
            .scrollIndicators(.hidden)
            Button { listSheet = .folders } label: {
                FolderOptionsMark(progress: listSheet == .folders ? 1 : 0)
                    .stroke(style: StrokeStyle(lineWidth: 2, lineCap: .round))
                    .frame(width: 24, height: 24)
                    .animation(.easeInOut(duration: 0.19), value: listSheet == .folders)
                    .frame(width: categoryHeight, height: categoryHeight)
                    .oceanGlass(in: Capsule(), tint: colors.surface, role: .control)
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain).accessibilityLabel("Редактор категорий")
        }
        .padding(.vertical, 4)
    }

    private func folderButton(_ title: String, id: PersistentIdentifier?, showsTitle: Bool,
                              symbol: String? = nil) -> some View {
        let isSelected = selectedFolder == id
        return Button { selectedFolder = id } label: {
            HStack(spacing: 7) {
                if let symbol { Text(symbol).accessibilityHidden(true) }
                else { Image(systemName: "folder").accessibilityHidden(true) }
                if showsTitle { Text(title).lineLimit(1) }
            }
            .font(colors.font(.footnote, weight: .semibold))
            .padding(.horizontal, showsTitle ? 16 : 0)
            .frame(width: showsTitle ? nil : categoryHeight, height: categoryHeight)
            .foregroundStyle(isSelected ? colors.accent : colors.foreground)
            .oceanGlass(in: Capsule(), tint: isSelected ? colors.surface.mix(with: colors.accent, by: 0.18) : colors.surface)
            .overlay {
                if isSelected { Capsule().strokeBorder(colors.accent.opacity(0.82), lineWidth: 1) }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }

    private func contactRow(_ contact: Contact) -> some View {
        let saved = contact.fingerprint == ChatStore.savedPeer
        let last = (try? cloud.store?.page(peer: contact.fingerprint, count: 1))?.first
        let unread = homeUnread[contact.fingerprint, default: 0]
        let route = MessageTransportIndicator.established(webRTC: direct.routes[contact.fingerprint] == .connected,
                                                          yggdrasil: ygg.activePeers.contains(contact.fingerprint),
                                                          preferYggdrasil: YggMessages.priority == .yggdrasil)
        let avatarInset: CGFloat = landscape ? 5 : 12
        return Button { select(saved ? .saved : .contact(contact)) } label: {
            let content = HStack(spacing: 13) {
                ContactAvatar(contact: contact, size: 46, direct: route != nil)
                    .overlay(alignment: .bottomTrailing) {
                        if !saved {
                            ContactPresenceMark(lastSeen: contact.lastPresence, lastActivity: contact.lastActivity,
                                                route: route)
                        }
                    }
                VStack(alignment: .leading, spacing: 6) {
                    HStack(spacing: 5) {
                        StyledNickname(text: contact.displayName,
                                       appearance: NicknameAnnouncement.parse(contact.remoteNicknameAppearance),
                                       font: colors.font(.headline, weight: .semibold))
                            .lineLimit(1)
                        ChatNotificationMark(muted: contact.notificationsMuted == true,
                                             soundMuted: contact.notificationSoundMuted == true)
                    }
                    Text(last?.preview ?? (saved ? "Хранится на этом устройстве"
                         : contact.remoteStatus.flatMap { $0.isEmpty ? nil : $0 } ?? "Начните разговор"))
                        .font(colors.font(.footnote)).foregroundStyle(colors.secondary).lineLimit(1)
                }
                Spacer(minLength: 4)
                VStack(alignment: .trailing, spacing: 7) {
                    if let last {
                        Text(Date(timeIntervalSince1970: Double(last.event.timestamp) / 1000), style: .time)
                            .font(colors.font(.caption)).foregroundStyle(colors.secondary)
                    }
                    if unread > 0 {
                        unreadCardBadge(unread)
                    } else if contact.pinned == true {
                        Image(systemName: "pin.fill").font(.caption).foregroundStyle(colors.secondary)
                    }
                }
            }
            .padding(.trailing, 14)
            .padding(.leading, avatarInset).padding(.vertical, avatarInset)
            conversationCard(content, id: contact.fingerprint,
                             tint: landscape && selectedConversation?.id == contact.fingerprint ? colors.outgoing : colors.surface)
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .contextMenu {
            if !saved {
                Button("Переименовать локально", systemImage: "pencil") { renaming = contact }
                Button(contact.pinned == true ? "Открепить чат" : "Закрепить чат", systemImage: "pin") {
                    contact.pinned = contact.pinned != true
                    save()
                }
                if !folders.isEmpty {
                    Menu("Папки", systemImage: "folder") {
                        ForEach(folders) { folder in
                            Button {
                                if folder.members.contains(contact.fingerprint) {
                                    folder.members.removeAll { $0 == contact.fingerprint }
                                } else {
                                    folder.members.append(contact.fingerprint)
                                }
                                save()
                            } label: {
                                if folder.members.contains(contact.fingerprint) {
                                    Label(folder.name, systemImage: "checkmark")
                                } else { Text(folder.name) }
                            }
                        }
                    }
                }
                Button("Удалить контакт", systemImage: "trash", role: .destructive) { removing = contact }
            }
        }
    }

    private func unreadCardBadge(_ count: Int) -> some View {
        Text(count > 99 ? "99+" : String(count)).font(.subheadline.bold())
            .monospacedDigit().contentTransition(.numericText())
            .padding(.horizontal, 8).frame(minWidth: 27, minHeight: 25)
            .foregroundStyle(redUnreadBadges ? .white : colors.foreground)
            .background(redUnreadBadges ? Color.red : colors.outgoing, in: Capsule())
            .accessibilityLabel("Непрочитанных: \(count)")
    }

    private func removeContact(_ contact: Contact) {
        let id = contact.fingerprint
        do {
            for folder in folders where folder.members.contains(id) {
                folder.members.removeAll { $0 == id }
                folder.memberOrder = try JSONEncoder().encode(folder.orderedMembers.filter { $0 != id })
            }
            context.delete(contact)
            try context.save()
            direct.forget(id)
            if calls.activePeerID == id { calls.end() }
            if selectedConversation?.id == id { selectedConversation = nil }
            if compactDetail?.id == id { compactDetail = nil }
        } catch {
            context.rollback()
            self.error = error.localizedDescription
        }
    }

    private func importSubmitted() {
        guard let submission else { return }
        self.submission = nil
        inspect(submission)
    }

    private func inspect(_ input: String) {
        groupLinkLookup?.cancel()
        let raw = input.trimmingCharacters(in: .whitespacesAndNewlines)
        if let address = try? GroupJoinAddress.parse(raw) {
            groupLinkLookup = Task {
                do {
                    let own = try ProfileKey.load().publicKey.derRepresentation
                    let preview = try await PublicGroupJoinClient().preview(address, own: Invitation.digest(own))
                    guard !Task.isCancelled else { return }
                    if address.contact { publicContactPreview = preview }
                    else { publicGroupPreview = preview }
                } catch {
                    if !Task.isCancelled { self.error = error.localizedDescription }
                }
            }
            return
        }
        do {
            let own = try ProfileKey.load().publicKey.derRepresentation
            let verified = try Invitation.parse(raw, own: Invitation.digest(own))
            pending = verified
        } catch { self.error = error.localizedDescription }
    }

    private func save() {
        do { try context.save() }
        catch { context.rollback(); self.error = error.localizedDescription }
    }
}

struct LocalContactNameEditor: View {
    let contact: Contact
    @Environment(\.dismiss) private var dismiss
    @Environment(\.modelContext) private var context
    @State private var name: String
    @State private var issue = ""

    init(contact: Contact) {
        self.contact = contact
        _name = State(initialValue: contact.displayName)
    }

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                Section {
                    TextField("Локальное имя", text: $name)
                        .textInputAutocapitalization(.words)
                        .onChange(of: name) { _, value in name = String(decoding: value.utf16.prefix(32), as: UTF16.self) }
                    LabeledContent("Имя профиля", value: contact.name)
                    if contact.alias?.isEmpty == false {
                        Button("Вернуть имя профиля", systemImage: "arrow.uturn.backward") { save(nil) }
                    }
                } footer: {
                    Text("Новое имя видно только вам на этом устройстве.")
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
            }
            .navigationTitle("Переименовать контакт")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Сохранить") {
                        let value = name.trimmingCharacters(in: .whitespacesAndNewlines)
                        save(value == contact.name ? nil : value)
                    }
                    .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }

    private func save(_ value: String?) {
        let previous = contact.alias
        contact.alias = value
        do {
            try context.save()
            dismiss()
        } catch {
            contact.alias = previous
            issue = error.localizedDescription
        }
    }
}

private struct ContactRemovalSheet: View {
    let name: String
    let delete: () -> Void

    var body: some View {
        TimedDestructiveSheet(title: "Удалить контакт?", subject: name,
                              note: "Контакт исчезнет из списка. История сохранится на устройстве.",
                              action: "Удалить контакт", countdown: "Удалить через", delay: 5, perform: delete)
    }
}

struct TimedDestructiveSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var deadline: ContinuousClock.Instant?
    @State private var seconds: Int?
    let title: String
    let subject: String
    let note: String
    let action: String
    let countdown: String
    let delay: Int
    let perform: () -> Void

    var body: some View {
        let clock = ContinuousClock()
        let left = seconds ?? delay
        VStack(alignment: .leading, spacing: 16) {
            Text(title).font(.title2.weight(.semibold))
            Text(subject).font(.headline)
            Text(note).foregroundStyle(.secondary)
            ProgressView(value: Double(delay - left), total: Double(delay)).tint(.red)
            Button(role: .destructive) {
                guard let deadline, clock.now >= deadline else { return }
                perform()
            } label: {
                Text(left == 0 ? action : "\(countdown) \(left) с")
                    .monospacedDigit()
                    .frame(maxWidth: .infinity, minHeight: 40)
            }
            .buttonStyle(.borderedProminent)
            .tint(.red)
            .disabled(left > 0)
            Button("Отмена", role: .cancel) { dismiss() }
                .buttonStyle(.bordered).frame(maxWidth: .infinity)
        }
        .padding(24)
        .presentationDetents([.medium])
        .task {
            let end = clock.now.advanced(by: .seconds(delay))
            deadline = end
            while !Task.isCancelled {
                let left = clock.now.duration(to: end).components
                seconds = max(0, Int(left.seconds) + (left.attoseconds > 0 ? 1 : 0))
                guard seconds != 0 else { return }
                do { try await clock.sleep(for: .milliseconds(150)) } catch { return }
            }
        }
    }
}

struct ContactAvatar: View {
    let contact: Contact
    let size: CGFloat
    var direct = false
    private var colors = OceanColors()

    init(contact: Contact, size: CGFloat, direct: Bool = false) {
        self.contact = contact
        self.size = size
        self.direct = direct
    }

    var body: some View {
        Group {
            if contact.fingerprint == ChatStore.savedPeer {
                Image(systemName: "bookmark.fill").font(colors.font(.headline))
                    .foregroundStyle(colors.accent)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(colors.avatarSurface)
            } else if let data = contact.remoteAvatar, let image = UIImage(data: data) {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Text(String(contact.displayName.prefix(1)).uppercased())
                    .font(colors.font(.title2, weight: .semibold))
                    .foregroundStyle(colors.accent)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(colors.avatarSurface)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .overlay {
            if direct { Circle().strokeBorder(.blue, lineWidth: 2) }
        }
        .accessibilityHidden(true)
    }
}

private struct AddContactSheet: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var cloud: CloudSession
    @State private var raw = ""
    @State private var scanning = false
    @State private var scanned: String?
    @State private var image: PhotosPickerItem?
    @State private var error = ""
    let submit: (String) -> Void

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                Section {
                    Button("Сканировать QR камерой", systemImage: "qrcode.viewfinder") {
                        Task {
                            if let issue = await InvitationScanner.authorizationIssue() { error = issue }
                            else { error = ""; scanning = true }
                        }
                    }
                    PhotosPicker(selection: $image, matching: .images) {
                        Label("Считать QR-код с фото", systemImage: "photo")
                    }
                    NavigationLink {
                        MyInvitation(cloud: cloud)
                    } label: {
                        Label("Моё приглашение", systemImage: "qrcode")
                    }
                }
                Section("Контакт или группа по ссылке") {
                    TextField("Ссылка Submarine", text: $raw, axis: .horizontal)
                        .lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .fixedSize(horizontal: false, vertical: true)
                        .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("Вставить ссылку", systemImage: "doc.on.clipboard") {
                        let pasteboard = UIPasteboard.general
                        let urls = (pasteboard.urls ?? []).map(\.absoluteString)
                        let link = urls.lazy.compactMap(InvitationLink.find).first
                            ?? (pasteboard.strings ?? []).lazy.compactMap(InvitationLink.find).first
                        guard let link else {
                            error = "В буфере обмена нет ссылки приглашения Submarine."
                            return
                        }
                        raw = link
                        error = ""
                    }
                    Button("Проверить приглашение") {
                        guard let link = InvitationLink.find(in: raw) else {
                            error = "Вставьте ссылку приглашения Submarine."
                            return
                        }
                        submit(link)
                    }
                        .disabled(raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                if !error.isEmpty { Text(error).foregroundStyle(.red) }
            }
            .navigationTitle("Начать общение")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
            .sheet(isPresented: $scanning, onDismiss: {
                if let scanned {
                    if scanned.isEmpty { error = "Камера недоступна. Выберите фото с QR-кодом или вставьте ссылку." }
                    else { raw = scanned; submit(scanned) }
                    self.scanned = nil
                }
            }) {
                NavigationStack {
                    InvitationScanner { link in scanned = link; scanning = false }
                        .navigationTitle("Наведите камеру на QR-код")
                        .toolbar { Button("Отмена") { scanning = false } }
                }
            }
            .task(id: image) {
                guard let image else { return }
                do {
                    guard let data = try await image.loadTransferable(type: Data.self),
                          let link = try await InvitationQR.read(data) else {
                        error = "Приглашение Submarine на фото не найдено."
                        return
                    }
                    try Task.checkCancellation()
                    submit(link)
                } catch is CancellationError {} catch {
                    self.error = "Не удалось считать QR-код с фото."
                }
            }
        }
    }
}

struct FolderVisibilitySettings: View {
    @AppStorage("showContactFolders") private var showFolders = true
    @AppStorage("showChatsCategoryLabel") private var chatsLabel = true
    @AppStorage("showCustomCategoryLabels") private var customLabels = true

    var body: some View {
        Toggle("Разделять контакты по категориям", isOn: $showFolders)
        Toggle("Показывать название «Чаты»", isOn: $chatsLabel)
        Toggle("Показывать названия своих категорий", isOn: $customLabels)
    }
}

struct FolderSettings: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.modelContext) private var context
    @Query(sort: \ContactFolder.name) private var folders: [ContactFolder]
    @State private var error = ""
    @State private var moving = false
    let contacts: [Contact]
    var select: (ContactFolder) -> Void = { _ in }

    var body: some View {
        NavigationStack {
            List {
                Section("Отображение") { FolderVisibilitySettings() }
                Section("Категории") {
                    NavigationLink {
                        editor(nil)
                    } label: { Label("Новая категория", systemImage: "plus") }
                    ForEach(ContactFolder.arranged(folders)) { folder in
                        NavigationLink { editor(folder) } label: {
                            Label {
                                Text(folder.name).fixedSize(horizontal: false, vertical: true)
                            } icon: { Text(folder.symbol) }
                        }
                    }
                    .onMove(perform: reorder)
                    .moveDisabled(!moving)
                }
                if !error.isEmpty { Text(error).foregroundStyle(.red) }
            }
            .environment(\.editMode, .constant(moving ? .active : .inactive))
            .navigationTitle("Категории")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(moving ? "Готово" : "Порядок") { moving.toggle() }
                        .disabled(folders.count < 2)
                }
            }
        }
    }

    private func editor(_ folder: ContactFolder?) -> some View {
        CategoryEditor(folder: folder, contacts: contacts,
                       nextRank: min(Int.max - 1, folders.compactMap(\.rank).max() ?? -1) + 1,
                       select: select)
    }

    private func reorder(_ offsets: IndexSet, _ index: Int) {
        var ordered = ContactFolder.arranged(folders)
        ordered.move(fromOffsets: offsets, toOffset: index)
        for (index, folder) in ordered.enumerated() { folder.rank = index }
        do { try context.save() }
        catch { context.rollback(); self.error = error.localizedDescription }
    }
}

private struct CategoryEditor: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.modelContext) private var context
    @State private var name: String
    @State private var emoji: String
    @State private var members: Set<String>
    @State private var confirmDelete = false
    @State private var error = ""
    let folder: ContactFolder?
    let contacts: [Contact]
    let nextRank: Int
    let select: (ContactFolder) -> Void

    init(folder: ContactFolder?, contacts: [Contact], nextRank: Int, select: @escaping (ContactFolder) -> Void) {
        self.folder = folder
        self.contacts = contacts
        self.nextRank = nextRank
        self.select = select
        _name = State(initialValue: folder?.name ?? "")
        _emoji = State(initialValue: folder?.symbol ?? "📁")
        _members = State(initialValue: Set(folder?.members ?? []))
    }

    private var title: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        OceanSettingsForm {
            Section("Категория") {
                HStack(spacing: 10) {
                    Text(emoji.isEmpty ? "📁" : emoji).font(.system(size: 30)).frame(width: 50, height: 50)
                    TextField("Название", text: $name)
                }
                ScrollView(.horizontal) {
                    HStack(spacing: 5) {
                        ForEach(["📁", "⭐", "🌊", "🐙", "💬", "🏠", "💼", "🎮", "⚓", "🛠️", "🫧", "🐋"], id: \.self) { symbol in
                            Button {
                                emoji = symbol
                            } label: {
                                Text(symbol).font(.title2).frame(width: 44, height: 44)
                                    .background(emoji == symbol ? Color.accentColor.opacity(0.20) : .clear, in: Capsule())
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityAddTraits(emoji == symbol ? .isSelected : [])
                        }
                    }
                }
                TextField("Свой эмодзи", text: $emoji).onChange(of: emoji) {
                    let clean = emoji.trimmingCharacters(in: .whitespacesAndNewlines)
                    if clean.count > 1 { emoji = clean.last.map(String.init) ?? "" }
                }
            }
            Section("Контакты") {
                ForEach(contacts) { contact in
                    Toggle(contact.displayName, isOn: Binding(
                        get: { members.contains(contact.fingerprint) },
                        set: { include in
                            if include { members.insert(contact.fingerprint) }
                            else { members.remove(contact.fingerprint) }
                        }))
                }
            }
            if folder != nil {
                Button("Удалить категорию", role: .destructive) { confirmDelete = true }
            }
            if !error.isEmpty { Text(error).foregroundStyle(.red) }
        }
        .navigationTitle(folder == nil ? "Новая категория" : "Настройка категории")
        .navigationBarTitleDisplayMode(.inline)
        .modifier(SettingsBackButton())
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("Сохранить") { save() }.disabled(title.isEmpty || title.utf16.count > 36)
            }
        }
        .confirmationDialog("Удалить категорию?", isPresented: $confirmDelete) {
            Button("Удалить категорию", role: .destructive) {
                guard let folder else { return }
                context.delete(folder)
                do { try context.save(); dismiss() }
                catch { context.rollback(); self.error = error.localizedDescription }
            }
            Button("Отмена", role: .cancel) {}
        } message: { Text("Контакты вернутся в общий список.") }
    }

    private func save() {
        let symbol = emoji.trimmingCharacters(in: .whitespacesAndNewlines)
        let mark = symbol.utf16.count > 24 || symbol.isEmpty ? "📁" : symbol
        let updated = folder ?? ContactFolder(name: title, members: [], emoji: mark, rank: nextRank)
        if folder == nil { context.insert(updated) }
        updated.name = title
        updated.emoji = mark
        updated.members = Array(members).sorted()
        do {
            try context.save()
            select(updated)
            dismiss()
        } catch { context.rollback(); self.error = error.localizedDescription }
    }
}

private struct FolderOptionsMark: Shape {
    var progress: CGFloat
    var animatableData: CGFloat {
        get { progress }
        set { progress = newValue }
    }

    func path(in rect: CGRect) -> Path {
        let angle = .pi * progress / 4
        let middle = CGPoint(x: rect.midX, y: rect.midY)
        return Path { path in
            for direction in [-1.0, 1.0] {
                let offset = direction * 5 * (1 - progress)
                let rotation = -direction * angle
                let dx = 8 * cos(rotation)
                let dy = 8 * sin(rotation)
                path.move(to: CGPoint(x: middle.x - dx, y: middle.y + offset - dy))
                path.addLine(to: CGPoint(x: middle.x + dx, y: middle.y + offset + dy))
            }
            if progress < 0.99 {
                let width = 8 * (1 - progress)
                path.move(to: CGPoint(x: middle.x - width, y: middle.y))
                path.addLine(to: CGPoint(x: middle.x + width, y: middle.y))
            }
        }
    }
}
