import AVFoundation
import ImageIO
import PhotosUI
import QuickLook
import SwiftData
import SwiftUI
import UniformTypeIdentifiers

struct DiskSettings: View {
    @Environment(\.openURL) private var openURL
    @ObservedObject var cloud: CloudSession
    var openNetwork: (() -> Void)? = nil
    @State private var authorization: DiskAuthorization?
    @State private var code = ""
    @State private var token = ""
    @State private var tokenPasteIssue = ""
    @State private var preparation: Task<Void, Never>?
    @State private var confirmSignOut = false
    @AppStorage("internetMessages") private var internetMessages = true
    @AppStorage("directProbeOnOpen") private var directProbeOnOpen = false
    @State private var error = ""
    private var preparing: Bool { preparation != nil }
    private let preparationTimeoutMessage = "Яндекс не ответил вовремя. Проверьте сеть и повторите подключение."

    var body: some View {
        OceanSettingsForm {
            if let openNetwork {
                Section {
                    Button("Проверка сети", systemImage: "network", action: openNetwork)
                }
            }
            Section {
                Button("Войти в Яндекс Диск") {
                    beginAuthorization(includeQuota: false)
                }
                .disabled(preparing || cloud.diskSignedIn)
                if cloud.account != nil {
                    Button("Выйти из Яндекс Диска", role: .destructive) { confirmSignOut = true }
                        .disabled(preparing)
                }
                if let authorization {
                    SecureField("Код подтверждения Яндекса", text: $code)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("Подключить Диск") {
                    let submitted = code
                        prepare { try await authorization.exchange(code: submitted) }
                    }
                    .disabled(preparing || code.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                if preparing {
                    ProgressView("Подключаем Яндекс Диск…")
                    Button("Отменить подключение", role: .cancel) { preparation?.cancel() }
                }
                if cloud.diskSignedIn {
                    Label("Папка обмена готова", systemImage: "checkmark.circle")
                } else if cloud.diskNeedsSignIn {
                    Text("Для доступа к папке обмена снова войдите в Яндекс Диск.")
                }
                if !error.isEmpty { Text(error).foregroundStyle(.red) }
                if !cloud.lastIssue.isEmpty { Text(cloud.lastIssue).foregroundStyle(.secondary) }
            } header: {
                Text("Тестовая учётная запись")
            } footer: {
                Text("На странице Яндекса выберите тестовый аккаунт, затем введите код подтверждения. Для переписки обменяйтесь приглашениями Диска v2.")
            }
            if cloud.diskSignedIn {
                DiskQuotaSettings(cloud: cloud) { beginAuthorization(includeQuota: true) }
            }
            Section("Очередь отправки") {
                let queued = try? cloud.store?.pendingCount()
                LabeledContent("В очереди", value: queued.map(String.init) ?? "—")
            }
            if internetMessages {
                SettingsChoices("Проверка прямого соединения", selection: $directProbeOnOpen) {
                    Text("С первым сообщением").tag(false)
                    Text("При открытии диалога").tag(true)
                }
            }
            DirectRouteDiagnostics()
            Section("Тестовый стенд") {
                SecureField("OAuth-токен", text: $token)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .onChange(of: token) { tokenPasteIssue = "" }
                Button("Вставить", systemImage: "doc.on.clipboard") {
                    guard let text = UIPasteboard.general.string,
                          let value = DiskAccount.normalizedToken(text) else {
                        tokenPasteIssue = "Скопируйте OAuth-токен Яндекс Диска и нажмите «Вставить» ещё раз."
                        return
                    }
                    token = value
                    tokenPasteIssue = ""
                }
                .disabled(preparing)
                .accessibilityLabel("Вставить OAuth-токен Яндекс Диска")
                if !tokenPasteIssue.isEmpty {
                    Text(tokenPasteIssue).font(.footnote).foregroundStyle(.secondary)
                }
                Button("Подготовить папку по токену") {
                    let submitted = token
                    token = ""
                    prepare { submitted }
                }
                .disabled(preparing || token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .navigationTitle("Яндекс Диск")
        .onDisappear { preparation?.cancel() }
        .task(id: cloud.settingsVersion) { await cloud.checkDiskSignIn() }
        .confirmationDialog("Выйти из Яндекс Диска?", isPresented: $confirmSignOut, titleVisibility: .visible) {
            Button("Выйти из Яндекс Диска", role: .destructive) {
                do {
                    try cloud.signOutOfDisk()
                    code = ""
                    token = ""
                    authorization = nil
                    error = ""
                } catch { self.error = error.localizedDescription }
            }
            Button("Отмена", role: .cancel) {}
        } message: {
            Text("Обмен через Диск приостановится. Переписка сохранится на устройстве.")
        }
    }

    private func beginAuthorization(includeQuota: Bool) {
        let pending = DiskAuthorization(includeQuota: includeQuota)
        authorization = pending
        code = ""
        error = ""
        openURL(pending.signInURL) { accepted in
            if !accepted {
                authorization = nil
                error = "Не удалось открыть страницу Яндекса. Попробуйте войти ещё раз."
            }
        }
    }

    private func prepare(token: @escaping () async throws -> String) {
        guard preparation == nil else { return }
        error = ""
        preparation = Task {
            let deadline = Task { @MainActor in
                do { try await Task.sleep(for: .seconds(45)) } catch { return }
                preparation?.cancel()
                error = preparationTimeoutMessage
            }
            defer {
                deadline.cancel()
                preparation = nil
            }
            do {
                let value = try await token()
                try Task.checkCancellation()
                try await cloud.prepare(token: value)
                authorization = nil
                code = ""
            } catch is CancellationError {
            } catch {
                guard !Task.isCancelled else { return }
                self.error = (error as? URLError)?.code == .timedOut
                    ? preparationTimeoutMessage
                    : error.localizedDescription
            }
        }
    }
}

enum AttachmentPlacement: String, CaseIterable {
    case insideInput, besideEmoji, header

    var title: String {
        switch self {
        case .insideInput: "Внутри поля ввода"
        case .besideEmoji: "Рядом с эмодзи"
        case .header: "В шапке диалога"
        }
    }
}

private struct ChatBubbleLayout: Layout {
    private let maxWidth: CGFloat = 264
    private let gap: CGFloat = 5

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let cap = max(0, min(proposal.width ?? maxWidth, maxWidth))
        let sizes = subviews.map { subview in
            let natural = subview.sizeThatFits(.unspecified)
            return subview.sizeThatFits(ProposedViewSize(width: min(cap, natural.width), height: nil))
        }
        return CGSize(width: min(cap, sizes.map(\.width).max() ?? 0),
                      height: sizes.reduce(0) { $0 + $1.height } + (sizes.count > 1 ? gap : 0))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var top = bounds.minY
        for (index, subview) in subviews.enumerated() {
            let ideal = subview.sizeThatFits(.unspecified)
            let width = min(bounds.width, ideal.width)
            let childProposal = ProposedViewSize(width: width, height: nil)
            subview.place(at: CGPoint(x: index == 0 ? bounds.minX : bounds.maxX, y: top),
                          anchor: index == 0 ? .topLeading : .topTrailing, proposal: childProposal)
            top += subview.sizeThatFits(childProposal).height + gap
        }
    }
}

private enum ChatPlayerCorner: CaseIterable {
    case topLeading, topTrailing, bottomLeading, bottomTrailing

    var top: Bool { self == .topLeading || self == .topTrailing }
    var leading: Bool { self == .topLeading || self == .bottomLeading }
}

private struct PlayerObstacleBounds: PreferenceKey {
    static var defaultValue: [Anchor<CGRect>] { [] }

    static func reduce(value: inout [Anchor<CGRect>], nextValue: () -> [Anchor<CGRect>]) {
        value.append(contentsOf: nextValue())
    }
}

struct ChatView: View {
    @Environment(\.modelContext) private var context
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var calls: SubmarineCalls
    @ObservedObject var direct: DirectMessages
    @ObservedObject private var ygg = YggMessages.shared
    @Environment(\.verticalSizeClass) private var verticalSize
    @Query(sort: \Contact.name) private var contacts: [Contact]
    @ObservedObject var cloud: CloudSession
    let contact: Contact
    let showsBack: Bool
    let goBack: (() -> Void)?
    let openGroup: ((String) -> Void)?
    let removeContact: () -> Void
    private let resumeKey: String

    init(cloud: CloudSession, calls: SubmarineCalls, direct: DirectMessages, contact: Contact, showsBack: Bool,
         initialHistory: [ChatLine]? = nil, goBack: (() -> Void)? = nil, openGroup: ((String) -> Void)? = nil,
         removeContact: @escaping () -> Void) {
        self.cloud = cloud
        self.calls = calls
        self.direct = direct
        self.contact = contact
        self.showsBack = showsBack
        self.goBack = goBack
        self.openGroup = openGroup
        self.removeContact = removeContact
        let key = (cloud.identityID ?? "local") + "/chat/" + contact.fingerprint
        resumeKey = key
        var resume = ConversationResume.read(key)
        if let bookmark = resume.bookmark,
           let resolved = try? cloud.store?.resolveBookmark(peer: contact.fingerprint, bookmark) { resume.bookmark = resolved }
        _draft = State(initialValue: resume.draft)
        _pendingBookmark = State(initialValue: resume.bookmark)
        _followingEnd = State(initialValue: resume.bookmark == nil)
        _positionBookmark = State(initialValue: resume.bookmark)
        let hasBookmark = resume.bookmark.map { bookmark in
            initialHistory?.prefix(50).contains { $0.id == bookmark.message } == true
        } ?? false
        if let bookmark = resume.bookmark, !hasBookmark {
            _historyBefore = State(initialValue: bookmark.window(padding: 20))
        } else {
            _lines = State(initialValue: Array((initialHistory ?? []).prefix(50)))
            _didLoadHistory = State(initialValue: initialHistory != nil)
            _hasOlder = State(initialValue: (initialHistory?.count ?? 0) > 50)
        }

    }

    @AppStorage("chatWallpaper") private var wallpaper = true
    @AppStorage("chatWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @AppStorage("bubbleStyle") private var bubbleStyle = "round"
    @AppStorage("showEachMessageTime") private var showEachTime = true
    @AppStorage("separateReactions") private var separateReactions = true
    @AppStorage("showTransportNotices") private var showTransportNotices = false
    @AppStorage("deliveryStyle") private var deliveryStyle = DeliveryStyle.bubbles.rawValue
    @AppStorage("showDirectDelivery") private var showDirectDelivery = true
    @AppStorage("directProbeOnOpen") private var probeOnOpen = false
    @AppStorage("showAudioCallButton") private var showAudioCall = true
    @AppStorage("showVideoCallButton") private var showVideoCall = true
    @AppStorage("showAttachmentButton") private var showAttachment = true
    @AppStorage("openKeyboardOnReply") private var openKeyboardOnReply = true
    @AppStorage("attachmentPlacement") private var attachmentPlacement = AttachmentPlacement.insideInput.rawValue
    @AppStorage("showEmojiButton") private var showEmoji = true
    @AppStorage("showComposerMacros") private var showMacros = false
    @State private var choosingMacros = false
    @State private var composerInput = ComposerInputSize()
    @State private var inputHeight = ComposerInputSize().height
    @State private var lines: [ChatLine] = []
    @State private var didLoadHistory = false
    @State private var arrivals = ConversationArrivals()
    @State private var pinned: [ChatLine] = []
    @State private var favorites: [ChatLine] = []
    @State private var pageLimit = 50
    @State private var hasOlder = false
    @State private var draft = ""
    @State private var peerTyping = false
    @State private var typingStop: Task<Void, Never>?
    @AppStorage("sendTypingStatus") private var sendTypingStatus = true
    @State private var pendingBookmark: ConversationResume.Bookmark?
    @State private var resumeSavedOnExit = false
    @State private var positionBookmark: ConversationResume.Bookmark?
    @State private var atChatEnd = true
    @State private var historyFade: CGFloat = 0
    @State private var historyTailVisible = false
    @State private var atExactChatEnd = true
    @State private var followingEnd = true
    @State private var historyCanScroll = false
    @State private var unreadTargets: [ChatJumpTarget] = []
    private var unreadTarget: ChatJumpTarget? { unreadTargets.first }
    @State private var reactionTargets: [ChatJumpTarget] = []
    @State private var rowVisibility = ConversationRowVisibility()
    @ObservedObject private var incomingTransfers = IncomingAttachmentTransfers.shared
    @State private var readBatch = ConversationReadBatch<ChatLine>()
    @State private var historyBefore = Int64.max
    @State private var waitingForLatest = false
    @ObservedObject private var voicePlayback = VoicePlayback.shared
    @AppStorage("showFloatingAudioPlayer") private var showFloatingAudioPlayer = true
    @State private var glass = ConversationGlass()
    @Environment(\.conversationBottomInset) private var bottomInset
    @State private var composerAccessoryHeight: CGFloat = 0
    @State private var chatHeaderHeight: CGFloat = 56
    private let floatingPlayerWidth: CGFloat = 268
    private let floatingPlayerHeight: CGFloat = 46
    @State private var floatingPlayerCorner: ChatPlayerCorner?
    @State private var scrollingHistory = false
    @State private var historyPosition = ScrollPosition(idType: String.self)
    @State private var endJump = ConversationEndJump()
    @State private var animateEndJump = false
    @State private var reply: ChatLine?
    @State private var editing: ChatLine?
    @State private var draftBeforeEdit: (text: String, attachments: [OutgoingFile], reply: ChatLine?, radio: Bool)?
    @State private var deletion: ChatLine?
    @State private var forwarding: ChatLine?
    @State private var selectedMessages = Set<String>()
    @State private var showBatchForward = false
    @State private var showBatchDelete = false

    @State private var albumReactionIDs: [String] = []
    @State private var reacting: ChatLine?
    @State private var showSearch = false
    @State private var selectedSearchHit: HistorySearchHit?
    @State private var revealedSearchHit: HistorySearchHit?
    @State private var showPinned = false
    @State private var showFavorites = false
    @AppStorage("classicMessageMenu") private var classicMessageMenu = false
    @AppStorage("tapMessageMenu") private var tapMessageMenu = true
    @State private var messageMenu: ChatLine?
    @State private var afterMessageMenu: (() -> Void)?
    @State private var showContact = false
    @State private var invitationVersion: Int?
    @State private var renameContact = false
    @State private var transportNotice = false
    @State private var diskIssueNotice: String?

    private var diskIssue: String? { saved ? nil : cloud.peerIssues[contact.fingerprint] }
    @State private var removeAfterClosingContact = false
    @State private var showCallDisk = false
    @State private var showFiles = false
    @State private var recordingVoice = false
    @State private var recordingCircle = false
    @State private var circleHold: CircleHoldGesture?
    @AppStorage("previewHeldCircle") private var previewHeldCircle = true
    @AppStorage("previewHeldVoice") private var previewHeldVoice = true
    @State private var heldVoiceResult: Result<OutgoingFile, Error>?
    @State private var convertingMovie = false
    @State private var radiogram = false
    @AppStorage("composerMode") private var composerMode = ComposerMode.voice.rawValue
    @StateObject private var holdVoice = ComposerVoice()
    @State private var holdingVoice = false
    @State private var emojiPicker = false
    @FocusState private var composerFocused: Bool
    @State private var video: ChatVideo?
    @State private var circlePreviews = CirclePreviewSelection()
    @State private var circleFocus: CGFloat?
    @State private var circleScrollInProgress = false
    @State private var historyRefreshPending = false
    @State private var timelineCache = ConversationTimelineCache<ChatLine>()
    @State private var expandedCircle: CirclePresentation?
    @State private var deliveryDetails: ChatLine?
    @State private var pickingPhoto = false
    @State private var preparingAttachment = false
    @State private var photos: [PhotosPickerItem] = []
    @State private var draftFiles: [OutgoingFile] = []
    private var file: OutgoingFile? {
        get { draftFiles.first }
        nonmutating set { draftFiles = newValue.map { [$0] } ?? [] }
    }
    @State private var documentPreview: OpenedAttachment?
    @State private var albumPreview: AlbumPreview?
    @State private var export = false
    @State private var document: HistoryDocument?
    @AppStorage("saveGIFInLibrary") private var saveGIFInLibrary = true
    @State private var gifPreview: Data?
    @State private var gifDocument: GIFDocument?
    @State private var exportGIF = false
    @State private var error = ""

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private let transportGap: CGFloat = 9
    private var composerAnimation: Animation? { reduceMotion ? nil : .easeInOut(duration: 0.22) }
    private var colors = OceanColors()
    private var holiday = HolidayPreferences()
    private var saved: Bool { contact.fingerprint == ChatStore.savedPeer }
    private var peer: Invitation? { try? Invitation.parse(contact.invitation, own: "") }
    private var connected: Bool { saved || cloud.account?.publicURL.isEmpty == false }
    private var linkPhase: DirectMessages.Phase? { direct.routes[contact.fingerprint] }

    private var establishedRoute: MessageTransportIndicator? {
        MessageTransportIndicator.established(webRTC: linkPhase == .connected,
                                              yggdrasil: ygg.activePeers.contains(contact.fingerprint),
                                              preferYggdrasil: YggMessages.priority == .yggdrasil)
    }

    private var checkingRoute: Bool {
        establishedRoute == nil && (linkPhase == .checking || linkPhase == .negotiating)
    }

    private var transportLabel: String? {
        if saved { return nil }
        if establishedRoute == .yggdrasil { return "Соединение Yggdrasil установлено" }
        if establishedRoute == .direct { return "Соединение WebRTC установлено" }
        return switch linkPhase {
        case .checking: "Проверка прямого соединения"
        case .negotiating: "Устанавливается прямое соединение"
        case .connected: "Соединение WebRTC установлено"
        case nil: connected ? "через Яндекс Диск" : nil
        }
    }

    private var mode: ComposerMode { ComposerMode(rawValue: composerMode) ?? .voice }
    private var ready: Bool {
        connected && (file != nil || editing?.attachment != nil || !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            && draft.utf16.count + (radiogram ? ChatEvent.radiogramPrefix.utf16.count : 0) <= 16_000
            && !convertingMovie
    }

    var body: some View {
        mediaPresentation(messagePresentation(conversationContent.conversationGlass(glass)))
    }

    private var conversationLayout: some View {
        Group {
            if saved || peer?.isCloud == true {
                conversation(peer)
            } else {
                ContentUnavailableView("Облачный чат недоступен", systemImage: "bubble.left",
                                       description: Text("Для переписки обменяйтесь приглашениями Яндекс Диска v2 или X-Wing v3."))
                    .safeAreaInset(edge: .top, spacing: 0) { chatHeader(nil) }
                    .background(OceanBackground())
            }
        }
    }

    private var conversationPlayback: some View {
        conversationLayout
        .overlayPreferenceValue(ChatVideoBounds.self) { sources in
            if let video {
                GeometryReader { geometry in
                    let anchor = video.sourceID.flatMap { sources[$0] }.map { geometry[$0] }
                    let message = lines.first { $0.id == video.sourceID }
                    ChatVideoPlayer(video: video, anchor: anchor, topInset: chatHeaderHeight + transportGap, bottomInset: composerHeight,
                                    forward: message.map { line in { forwarding = line } },
                                    close: { self.video = nil })
                        .id(video.id)
                }
            }
        }
    }

    private var conversationNotices: some View {
        conversationPlayback
        .toolbar(.hidden, for: .navigationBar)
        .onChange(of: cloud.version) {
            if circleScrollInProgress { historyRefreshPending = true }
            else { reload() }
        }
        .task(id: transportLabel) {
            transportNotice = showTransportNotices && transportLabel != nil
            if !checkingRoute {
                do { try await Task.sleep(for: .seconds(3.2)) }
                catch { return }
                withAnimation(.easeInOut(duration: 0.18)) { transportNotice = false }
            }
        }
        .task(id: diskIssue) {
            diskIssueNotice = showTransportNotices ? diskIssue : nil
            guard diskIssueNotice != nil else { return }
            do { try await Task.sleep(for: .seconds(4)) } catch { return }
            withAnimation(.easeOut(duration: 0.18)) { diskIssueNotice = nil }
        }
    }

    private var conversationEvents: some View {
        conversationNotices
        .onChange(of: reply?.id) { _, target in
            guard target != nil, openKeyboardOnReply else { return }
            emojiPicker = false
            composerFocused = true
        }
        .onChange(of: composerFocused) { if composerFocused { emojiPicker = false } }
        .onChange(of: mode) { radiogram = mode == .radio }
        .preference(key: PetsHidden.self, value: expandedCircle != nil || recordingCircle)
        .onChange(of: showsConversationPlayer) { if !showsConversationPlayer { floatingPlayerCorner = nil } }
        .onChange(of: voicePlayback.playing) { if voicePlayback.playing { closeCircle() } }
        .onChange(of: recordingCircle) { if recordingCircle { closeCircle() } }
    }

    private var conversationContent: some View {
        conversationEvents
        .task(id: contact.fingerprint) {
            reload()
            if pendingBookmark == nil {
                if !saved, let target = unreadTarget, target.id != lines.first?.id, !atChatEnd { revealUnread() }
                else if followingEnd { followEnd(animated: false) }
            }
            radiogram = mode == .radio
            if probeOnOpen && !saved && peer?.isPostQuantum != true { direct.request(contact.fingerprint) }
        }
        .onChange(of: draft) { _, value in
            guard !saved, sendTypingStatus else { return }
            typingStop?.cancel()
            let active = !value.isEmpty
            ygg.setTyping(contact.fingerprint, active: active)
            direct.setTyping(contact.fingerprint, active: active)
            if active {
                typingStop = Task {
                    do { try await Task.sleep(for: .seconds(4)) } catch { return }
                    ygg.setTyping(contact.fingerprint, active: false)
                    direct.setTyping(contact.fingerprint, active: false)
                }
            }
        }
        .task(id: contact.fingerprint + "/typing") {
            guard !saved else { return }
            while !Task.isCancelled {
                let active = ygg.isTyping(contact.fingerprint) || direct.isTyping(contact.fingerprint)
                if peerTyping != active { peerTyping = active }
                do { try await Task.sleep(for: .milliseconds(500)) } catch { return }
            }
        }
        .onAppear { resumeSavedOnExit = false }
        .onDisappear {
            typingStop?.cancel()
            ygg.setTyping(contact.fingerprint, active: false)
            direct.setTyping(contact.fingerprint, active: false)
            if !resumeSavedOnExit { persistResume() }
            video?.player.pause()
            video = nil
            expandedCircle?.player.pause()
            expandedCircle = nil
            circleHold = nil
            holdingVoice = false
            heldVoiceResult = nil
            holdVoice.stop(keep: false) { _ in }
        }
    }

    @ViewBuilder private var focusedMenu: some View {
        if !classicMessageMenu, let line = messageMenu {
                FocusedMessageMenu(preview: line.preview, deleted: line.deleted,
                                   selected: Set(line.reactions[cloud.identityID ?? ""] ?? []),
                                   dismiss: { closeMessageMenu() }, react: { emoji in
                    closeMessageMenu { perform { try cloud.mutate(line, kind: "REACTION", text: emoji) } }
                }, more: { closeMessageMenu { reacting = line } }) {
                    messageActions(line)
                }
            }
    }

    private func messagePresentation<Content: View>(_ content: Content) -> some View {
        content
        .alert("Submarine", isPresented: Binding(get: { !error.isEmpty }, set: { if !$0 { error = "" } })) {
            Button("Закрыть") { error = "" }
        } message: { Text(error) }
        .confirmationDialog("Удалить сообщение?", isPresented: Binding(
            get: { deletion != nil }, set: { if !$0 { deletion = nil } }
        ), presenting: deletion) { line in
            Button("Удалить у меня", role: .destructive) {
                perform { try cloud.localChange { try $0.hide(line) } }
                deletion = nil
            }
            if line.outgoing && connected && !saved {
                Button("Удалить у всех", role: .destructive) {
                    perform { try cloud.mutate(line, kind: "DELETE") }
                    deletion = nil
                }
            }
        }
        .sheet(isPresented: $showSearch, onDismiss: revealSearchSelection) {
            HistorySearch(find: { query in
                let matches = try await cloud.store?.search(peer: contact.fingerprint, text: query) ?? []
                return matches.map {
                    HistorySearchHit(id: $0.id, position: $0.ordinal, timestamp: $0.event.timestamp, text: $0.preview)
                }
            }, select: { selectedSearchHit = $0 })
        }
        .sheet(isPresented: $showPinned) {
            NavigationStack {
                List(pinned) { line in
                    HStack {
                        Text(line.preview)
                        Spacer()
                        Button("Открепить", systemImage: "pin.slash") {
                            perform { try cloud.localChange { try $0.setPinned(line, false) } }
                        }.labelStyle(.iconOnly)
                    }
                }
                .overlay {
                    if pinned.isEmpty { ContentUnavailableView("Закреплённых сообщений нет", systemImage: "pin") }
                }
                .navigationTitle("Закреплённые")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { showPinned = false } } }
            }
        }
        .sheet(isPresented: $showContact, onDismiss: {
            if removeAfterClosingContact {
                removeAfterClosingContact = false
                removeContact()
            }
        }) { contactSheet }
        .sheet(isPresented: $renameContact) { LocalContactNameEditor(contact: contact) }
        .sheet(isPresented: $showCallDisk) {
            NavigationStack {
                DiskSettings(cloud: cloud)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { showCallDisk = false } }
                    }
            }
        }
        .sheet(item: $forwarding) { line in forwardSheet(line) }
        .sheet(isPresented: $showBatchForward) {
            BatchForwardPicker(count: selectedMessages.count, contacts: contacts, send: forwardSelected)
        }
        .confirmationDialog("Удалить выбранные сообщения?", isPresented: $showBatchDelete) {
            Button("Удалить у меня", role: .destructive) {
                perform {
                    let targets = lines.filter { selectedMessages.contains($0.id) }
                    try cloud.localChange { try $0.hideMessages(targets) }
                    selectedMessages.removeAll()
                }
            }
            if connected && !saved && lines.filter({ selectedMessages.contains($0.id) }).allSatisfy({ $0.outgoing && !$0.deleted }) {
                Button("Удалить у всех", role: .destructive) {
                    perform {
                        try cloud.deleteBatch(lines.filter { selectedMessages.contains($0.id) })
                        selectedMessages.removeAll()
                    }
                }
            }
            Button("Отмена", role: .cancel) {}
        }
        .sheet(item: $reacting, onDismiss: { albumReactionIDs = [] }) { line in reactionSheet(line) }
        .sheet(item: classicMessageMenu ? $messageMenu : .constant(nil), onDismiss: runMessageAction) { line in
            messageMenuSheet(line)
        }
        .overlay { focusedMenu }
        .animation(.easeInOut(duration: 0.22), value: messageMenu?.id)
        .onChange(of: messageMenu?.id) { _, value in
            if !classicMessageMenu && value == nil { runMessageAction() }
        }
        .sheet(isPresented: $showFavorites) { favoriteSheet }
    }

    private func mediaPresentation<Content: View>(_ content: Content) -> some View {
        content
        .sheet(isPresented: $choosingMacros) {
            ComposerMacrosPicker(account: cloud.account, conversation: saved ? .saved : .personal) { value in
                draft += draft.isEmpty ? value : "\n" + value
                choosingMacros = false
            }
        }
        .photosPicker(isPresented: $pickingPhoto, selection: $photos, maxSelectionCount: editing == nil ? 10 : 1, selectionBehavior: .ordered, matching: .images)
        .task(id: photos) { await pickPhotos() }
        .fileImporter(isPresented: $showFiles, allowedContentTypes: [.item],
                      allowsMultipleSelection: editing == nil) { result in
            guard !preparingAttachment else { return }
            perform {
                let urls = try result.get()
                guard !urls.isEmpty else { return }
                preparingAttachment = true
                Task { @MainActor in
                    defer { preparingAttachment = false }
                    do {
                        draftFiles = try await OutgoingFile.importFiles(urls)
                        radiogram = false
                    } catch { self.error = error.localizedDescription }
                }
            }
        }
        .sheet(isPresented: $recordingVoice) {
            VoiceCapture { file = $0; radiogram = false }
        }
        .fullScreenCover(isPresented: $recordingCircle) {
            CircleCamera(autoStart: false) { url in
                recordingCircle = false
                if let url { convertCircle(url) }
            }
        }
        .sheet(isPresented: Binding(get: { gifPreview != nil }, set: { if !$0 { gifPreview = nil } })) {
            NavigationStack {
                if let gifPreview {
                    GIFPlayer(bytes: gifPreview).padding(18)
                        .navigationTitle("GIF").navigationBarTitleDisplayMode(.inline)
                        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { self.gifPreview = nil } } }
                }
            }
        }
        .fileExporter(isPresented: $exportGIF, document: gifDocument, contentType: .gif,
                      defaultFilename: "Анимация.gif") { result in
            perform { _ = try result.get() }
            gifDocument = nil
        }
        .sheet(item: $deliveryDetails) { line in
            NavigationStack {
                OceanSettingsForm {
                    LabeledContent("Транспорт", value: line.confirmedRoutes.compactMap(MessageTransportIndicator.init(route:)).first?.title ?? "Ожидает отправки")
                    LabeledContent("Статус", value: line.outgoing ? delivery(line).label : "Получено")
                    LabeledContent("Время", value: Date(timeIntervalSince1970: Double(line.event.timestamp) / 1000).formatted())
                }
                .navigationTitle("Сведения о доставке")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { deliveryDetails = nil } } }
            }
        }
        .fileExporter(isPresented: $export, document: document, contentType: .plainText,
                      defaultFilename: "Submarine-история") { result in perform { _ = try result.get() } }
        .fullScreenCover(item: $albumPreview) { AlbumViewer(album: $0, cloud: cloud) }
        .quickLookPreview(Binding(get: { documentPreview?.url }, set: { url in
            if url == nil { documentPreview = nil }
        }))
    }

    private func forwardSelected(_ target: Contact?) {
        Task {
            do {
                let peer = try target.map { try Invitation.parse($0.invitation, own: cloud.identityID ?? "") }
                var entries: [(String, OutgoingFile?)] = []
                for line in lines.reversed() where selectedMessages.contains(line.id) && !line.deleted {
                    var outgoing: OutgoingFile?
                    if let ref = line.attachment {
                        guard let bytes = try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: ref) else { throw MediaError.unavailable }
                        outgoing = OutgoingFile(name: ref.name, mime: ref.mime, bytes: bytes)
                    }
                    entries.append((line.text, outgoing))
                }
                try cloud.forwardBatch(entries, to: peer)
                showBatchForward = false
                selectedMessages.removeAll()
            } catch { self.error = error.localizedDescription }
        }
    }

    private var showsConversationPlayer: Bool {
        guard showsBack, showFloatingAudioPlayer, !voicePlayback.failed, !holdingVoice, video == nil, expandedCircle == nil,
              let track = voicePlayback.track else { return false }
        return !track.hasPrefix("draft-") && !track.hasPrefix("edit-")
    }

    private var showsLatestJump: Bool {
        pendingBookmark == nil && !lines.isEmpty
            && (historyBefore != .max || (!followingEnd && historyCanScroll && !atChatEnd && !historyTailVisible))
    }

    private var offscreenUnread: [ChatJumpTarget] {
        guard !scrollingHistory, pendingBookmark == nil else { return [] }
        return unreadTargets.filter { !rowVisibility.containsForReaction($0.id) }
    }

    private var unreadOffscreenCount: Int { offscreenUnread.count }

    private var unreadBelow: Bool {
        guard let target = offscreenUnread.first else { return false }
        let firstVisible = lines.last { rowVisibility.visible.contains($0.id) }
        return target.position > (firstVisible?.ordinal ?? lines.first?.ordinal ?? 0)
    }

    private var unseenOffscreen: [ChatJumpTarget] { reactionTargets.filter { !rowVisibility.containsForReaction($0.id) } }

    private var incomingAttachments: [PendingIncomingAttachment] {
        incomingTransfers.pending[contact.fingerprint] ?? []
    }

    private var receivedAttachments: [ChatJumpTarget] {
        (incomingTransfers.completed[contact.fingerprint] ?? []).filter { !rowVisibility.containsForReaction($0.id) }
    }

    private func revealUnread() {
        guard let target = offscreenUnread.first ?? unreadTarget else { return }
        selectedSearchHit = .init(id: target.id, position: target.position, timestamp: target.position, text: "")
        revealSearchSelection()
    }

    private func revealAttachment() {
        guard let target = receivedAttachments.first else { return }
        selectedSearchHit = .init(id: target.id, position: target.position, timestamp: target.position, text: "")
        revealSearchSelection()
        incomingTransfers.seen(chat: contact.fingerprint, id: target.id)
    }

    private func revealSearchSelection() {
        guard let hit = selectedSearchHit else { return }
        selectedSearchHit = nil
        followingEnd = false
        pendingBookmark = nil
        if !lines.contains(where: { $0.id == hit.id }) {
            historyBefore = ConversationResume.Bookmark(message: hit.id, position: hit.position).window(padding: 1)
            reload(keepingPosition: false)
        }
        guard lines.contains(where: { $0.id == hit.id }) else { return }
        positionBookmark = .init(message: hit.id, position: hit.position)
        revealedSearchHit = hit
    }

    private func revealReaction() {
        guard let target = unseenOffscreen.first else { return }
        followingEnd = false
        if !lines.contains(where: { $0.id == target.id }) {
            historyBefore = target.position < Int64.max - 6 ? target.position + 6 : .max
            reload()
        }
        Task { @MainActor in
            await Task.yield()
            withAnimation(composerAnimation) { historyPosition.scrollTo(id: timelineID(target.id), anchor: .center) }
        }
    }

    private func readVisible(_ line: ChatLine) {
        guard !line.deleted else { return }
        readBatch.add(line, id: line.id) { lines in
            perform {
                try cloud.markVisibleHistory(lines, peer: contact.fingerprint)
                let ids = Set(lines.map(\.id))
                unreadTargets.removeAll { ids.contains($0.id) }
            }
        }
    }

    private func historyRow(_ line: ChatLine, mark: HistorySeries.Mark, peer: Invitation?, reactionToken: String?) -> some View {
        Group {
            if let log = line.event.callHistory { callHistoryRow(log, line: line, peer: peer) }
            else { message(line, mark: mark) }
        }
        .historySearchHighlight(revealedSearchHit?.id == line.id, tint: colors.accent)
        // SwiftUI cannot rasterize a scrolling reaction strip inside the distortion shader.
        .conversationRefraction(enabled: line.attachment == nil && line.event.attachment == nil && line.reactions.isEmpty)
        .id(line.id)
        .chatVisibleRead(token: line.outgoing ? reactionToken : (line.read ? nil : line.id),
            settled: reacting == nil && messageMenu == nil && !scrollingHistory && selectedMessages.isEmpty && expandedCircle == nil && video == nil,
            topInset: chatHeaderHeight, bottomInset: composerHeight,
            observe: { visible in
                rowVisibility.setVisible(visible, id: line.id, hasPendingReaction: reactionToken != nil || (!line.outgoing && !line.read))
                if visible { incomingTransfers.seen(chat: contact.fingerprint, id: line.id) }
            }, mark: { readVisible(line) })
    }

    private var timelineRows: [AlbumHistoryRow<ChatLine>] {
        timelineCache.rows(for: lines) {
            AlbumHistoryRow<ChatLine>.grouped(Array(lines.reversed()), album: \.albumKey, position: { $0.event.photoPlan.map { Int64($0.position) } ?? $0.event.timestamp })
        }
    }

    private func timelineID(_ message: String) -> String {
        timelineRows.first { $0.items.contains { $0.id == message } }?.id ?? message
    }

    private func openAlbum(_ lines: [ChatLine], at id: String) {
        let photos = lines.compactMap { line -> AlbumPreviewPhoto? in
            guard !line.deleted, let reference = line.attachment else { return nil }
            return AlbumPreviewPhoto(id: line.id, reference: reference, state: {
                guard let own = cloud.identityID, let current = try cloud.store?.albumPhoto(line.id) else { return (false, false) }
                return (current.reactions[own]?.contains("❤️") == true, current.favorite)
            }, heart: {
                guard let own = cloud.identityID else { throw ImportError.invalid }
                try cloud.localChange { store in try store.reactToAlbum([line.id], own: own, emoji: "❤️") }
            }, bookmark: {
                try cloud.localChange { store in
                    guard let current = try store.albumPhoto(line.id) else { throw ImportError.invalid }
                    try store.setFavorite(current, !current.favorite)
                }
            }) {
                try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: reference)
            }
        }
        guard photos.contains(where: { $0.id == id }) else { return }
        albumPreview = AlbumPreview(photos: photos, selected: id)
    }

    private func albumMarks(_ marks: [String: Set<String>], ids: [String], tint: Color, separate: Bool, individualPhoto: Bool = false) -> some View {
        let participants = marks.reduce(into: [String: [String]]()) { result, entry in
            let actor = entry.key
            let name = actor == cloud.identityID ? "Вы" : contact.displayName
            for mark in entry.value { result[mark, default: []].append(name) }
        }
        return HistoryReactions(emoji: marks.values.flatMap { $0 }.sorted(), tint: tint, separate: separate,
                                individualPhoto: individualPhoto, participants: participants, inAlbumFooter: !individualPhoto) { mark in
            perform {
                guard let own = cloud.identityID else { throw ImportError.invalid }
                try cloud.localChange { store in try store.reactToAlbum(ids, own: own, emoji: mark) }
            }
        }
    }

    private func albumRow(_ row: AlbumHistoryRow<ChatLine>, reactionTokens: [String: String]) -> some View {
        let plans = AlbumPlan.visible(row.items.map { $0.event.photoPlan }, cancelled: row.items.first?.cancelledPositions ?? [])
        let first = row.items[0]
        let active = row.items.filter { !$0.deleted }
        let common = AlbumReactions.common(active.map { $0.reactions.mapValues { Set($0) } })
        let tint = first.outgoing ? colors.outgoing : colors.surface
        return ConversationPhotoAlbum(id: row.id, items: row.items, outgoing: first.outgoing,
                                      date: Date(timeIntervalSince1970: Double(first.event.timestamp) / 1000),
                                      plans: plans, selectReaction: {
            guard let target = active.first else { return }
            albumReactionIDs = active.map(\.id)
            reacting = target
        }, reactions: {
            albumMarks(common, ids: active.map(\.id), tint: tint, separate: false)
        }, footer: {
            if first.outgoing && !saved {
                if showDirectDelivery { HistoryRouteMarks(routes: row.items.flatMap(\.confirmedRoutes)) }
                DeliveryMark(stage: albumDeliveryStage(row.items.map { delivery($0) }),
                             style: DeliveryStyle(rawValue: deliveryStyle) ?? .bubbles, showDirect: showDirectDelivery)
            }
        }, canReply: selectedMessages.isEmpty && editing == nil,
                                      isDeleted: { $0.deleted }, reply: { reply = $0 }) {
            if first.event.forwarded { Label("Переслано", systemImage: "arrowshape.turn.up.right").font(.caption) }
            if let quoted = first.event.replyTo {
                let source = lines.first { $0.event.messageId == quoted.messageId && $0.event.origin == quoted.author }
                quote(source?.deleted == true ? "Сообщение удалено" : (quoted.excerpt.isEmpty ? quoted.attachmentName : quoted.excerpt),
                      title: "Ответ на сообщение", source: source)
            }
        } tile: { line in
            let token = line.outgoing ? reactionTokens[line.id] : (line.read ? nil : line.id)
            VStack(alignment: .leading, spacing: 4) {
                if line.deleted { Text("Сообщение удалено").font(.caption).padding(5) }
                else if let ref = line.attachment {
                    AlbumPhotoTile(reference: ref, revision: cloud.version, planned: plans != nil) {
                        try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: ref)
                    }
                    .onTapGesture {
                        if !selectedMessages.isEmpty { toggleSelection(line.id) }
                        else { openAlbum(row.items, at: line.id) }
                    }
                    .overlay(alignment: .bottomTrailing) {
                        let individual = line.reactions.reduce(into: [String: Set<String>]()) { result, entry in
                            let remaining = Set(entry.value).subtracting(common[entry.key] ?? [])
                            if !remaining.isEmpty { result[entry.key] = remaining }
                        }
                        if !individual.isEmpty {
                            albumMarks(individual, ids: [line.id], tint: tint, separate: false, individualPhoto: true).padding(5)
                        }
                    }
                    if plans == nil && line.id != first.id && !line.text.isEmpty {
                        Text(line.text).font(.caption)
                    }
                }
            }
            .overlay(alignment: .topTrailing) {
                if selectedMessages.contains(line.id) { Image(systemName: "checkmark.circle.fill").foregroundStyle(colors.accent).padding(4) }
            }
            .modifier(MessageHold { activateMessage(line) })
            .accessibilityAction(named: Text("Действия с сообщением")) { activateMessage(line) }
            .historySearchHighlight(revealedSearchHit?.id == line.id, tint: colors.accent)
            .chatVisibleRead(token: token, settled: reacting == nil && messageMenu == nil && !scrollingHistory && selectedMessages.isEmpty && expandedCircle == nil && video == nil,
                topInset: chatHeaderHeight, bottomInset: composerHeight, observe: { visible in
                    rowVisibility.setVisible(visible, id: line.id, hasPendingReaction: reactionTokens[line.id] != nil || (!line.outgoing && !line.read))
                    if visible { incomingTransfers.seen(chat: contact.fingerprint, id: line.id) }
                }, mark: { readVisible(line) })
        } caption: {
            if (plans == nil || first.event.photoPlan?.position == 0) && !first.deleted && !first.text.isEmpty {
                Text(first.text).font(colors.font(.body))
            }
        }
        .anchorPreference(key: PlayerObstacleBounds.self, value: .bounds, transform: playerObstacle)
    }

    private func chatHistory(_ peer: Invitation?, layout: ConversationHistoryLayout) -> some View {
        let reactionTokens = Dictionary(reactionTargets.map { ($0.id, $0.reaction) }, uniquingKeysWith: { first, _ in first })
        let historyEnd = "conversation/history/end"
        let rows = timelineRows
        let hasCircles = lines.contains { !$0.deleted && $0.attachment?.isVideoCircle == true }
        let byID = timelineCache.marks(grouping: bubbleStyle == "grouped", eachTime: showEachTime) {
            rows.map { row in
                let item = row.items[0]
                return HistorySeries(author: item.deleted || item.event.callHistory != nil || row.items.count > 1 ? nil : item.event.origin,
                                     time: item.event.timestamp, forwarded: item.event.forwarded, routes: item.confirmedRoutes)
            }
        }
        return ScrollViewReader { reader in
            ScrollView {
                VStack(spacing: 0) {
                    LazyVStack(spacing: 0) {
                        if hasOlder, let oldest = lines.last {
                            ConversationOlderPage(version: cloud.version, fetch: {
                                try cloud.store?.page(peer: contact.fingerprint, before: oldest.ordinal, count: 51) ?? []
                            }, insert: appendOlder, report: { error = $0.localizedDescription })
                            .id("older/\(oldest.id)")
                        }
                        ConversationRows(rows: rows) { row in
                            let replacing = incomingTransfers.replacing(chat: contact.fingerprint, id: row.id)
                            if row.items.count > 1 || AlbumPlan.visible(row.items.map { $0.event.photoPlan }, cancelled: row.items.first?.cancelledPositions ?? []) != nil {
                                albumRow(row, reactionTokens: reactionTokens).id(row.id)
                                    .messageEntrance(row.items.first.map { arrivals.contains($0.id) } == true, gap: row.id == rows.first?.id && !hasOlder ? 0 : 7)
                                    .trackHistoryPosition(id: row.id, tracker: rowVisibility)
                            } else if let line = row.items.first {
                                historyRow(line, mark: byID[row.id] ?? .init(routes: []),
                                           peer: peer, reactionToken: reactionTokens[line.id]).id(row.id)
                                    .messageEntrance(!replacing && arrivals.contains(line.id), gap: row.id == rows.first?.id && !hasOlder ? 0 : 7)
                                    .trackHistoryPosition(id: row.id, tracker: rowVisibility)
                            }
                        }
                    }
                    .scrollTargetLayout()
                    .observeConversationHistoryTail { historyTailVisible = $0 }
                    .padding(.horizontal, 12)
                    .fitConversationHistory(layout, followingEnd: followingEnd && !scrollingHistory)
                    .environment(\.preparesConversationMedia, !circleScrollInProgress)
                    .environment(\.conversationMediaViewport, .init(topInset: chatHeaderHeight, bottomInset: composerHeight))
                    Color.clear.frame(height: 1)
                        .accessibilityHidden(true)
                        .id(historyEnd)
                }
            }
            .scrollPosition($historyPosition, anchor: followingEnd ? .bottom : .top)
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, value in rowVisibility.scrollY = value }
        .onChange(of: incomingTransfers.completed[contact.fingerprint]) { _, targets in
            for target in targets ?? [] where rowVisibility.visible.contains(target.id) {
                incomingTransfers.seen(chat: contact.fingerprint, id: target.id)
            }
        }
            .task(id: revealedSearchHit?.id) {
                guard let hit = revealedSearchHit else { return }
                await Task.yield()
                guard !Task.isCancelled else { return }
                withAnimation(composerAnimation) { reader.scrollTo(timelineID(hit.id), anchor: .center) }
                do { try await Task.sleep(for: .seconds(2)) } catch { return }
                withAnimation(composerAnimation) { revealedSearchHit = nil }
            }
            .task(id: endJump) {
                guard endJump.generation != 0, pendingBookmark == nil, !lines.isEmpty else { return }
                let request = endJump
                guard await request.needsScroll(atEnd: { atExactChatEnd }) else { return }
                guard !Task.isCancelled, followingEnd, request.interruptsScroll || !circleScrollInProgress else { return }
                withAnimation(animateEndJump && !reduceMotion ? .easeOut(duration: 0.24) : nil) {
                    reader.scrollTo(historyEnd, anchor: .bottom)
                }
            }
            .task(id: "\(pendingBookmark?.message ?? ""):\(didLoadHistory):\(!lines.isEmpty)") {
                guard let bookmark = pendingBookmark, didLoadHistory else { return }
                if lines.isEmpty {
                    positionBookmark = nil
                    pendingBookmark = nil
                    return
                }
                let destination = lines.first { $0.id == bookmark.message }
                    ?? lines.last { $0.ordinal >= bookmark.position }
                    ?? lines.first
                guard let destination else { return }
                let target = timelineID(destination.id)
                followingEnd = false
                do { try await Task.sleep(for: .milliseconds(70)) } catch { return }
                reader.scrollTo(target, anchor: .top)
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                if let offset = bookmark.viewportOffset, let frame = rowVisibility.rowFrames[target] {
                    historyPosition.scrollTo(y: max(0, rowVisibility.scrollY + frame.minY - CGFloat(offset)))
                    do { try await Task.sleep(for: .milliseconds(70)) } catch { return }
                }
                positionBookmark = .init(message: destination.id, position: destination.ordinal, viewportOffset: bookmark.viewportOffset)
                pendingBookmark = nil
            }
            .defaultScrollAnchor(.bottom, for: .initialOffset)
            .defaultScrollAnchor(.bottom, for: .alignment)
            .defaultScrollAnchor(followingEnd ? .bottom : nil, for: .sizeChanges)
            .scrollBounceBehavior(.basedOnSize, axes: .vertical)
            .scrollDismissesKeyboard(.interactively)
            .simultaneousGesture(DragGesture(minimumDistance: 12, coordinateSpace: .global)
                .onChanged { gesture in
                    if hasCircles, abs(gesture.translation.height) > abs(gesture.translation.width) {
                        let location = gesture.location.y
                        if circleFocus.map({ abs($0 - location) >= 24 }) ?? true { circleFocus = location }
                    }
                })
            .onChange(of: composerInput.height) {
                guard followingEnd, !circleScrollInProgress, pendingBookmark == nil else { return }
                if !atExactChatEnd { endJump.request(verifyAfterLayout: true) }
            }
            .onScrollPhaseChange { previousPhase, phase, context in
                scrollingHistory = phase != .idle
                circleScrollInProgress = phase == .interacting || phase == .decelerating
                if phase == .idle, historyRefreshPending {
                    historyRefreshPending = false
                    reload()
                }
                if phase == .interacting {
                    followingEnd = false
                } else if phase == .idle && pendingBookmark == nil && (context.geometry.isAtConversationEnd || historyTailVisible) && historyBefore == .max {
                    followingEnd = true
                }
                if phase == .idle && atChatEnd {
                    circleFocus = nil
                }
                if phase == .idle, pendingBookmark == nil {
                    if historyBefore != .max, context.geometry.isAtConversationEnd || historyTailVisible,
                       previousPhase == .interacting || previousPhase == .decelerating {
                        restoreLatestPage()
                    } else { captureHistoryPosition() }
                }
            }
            .onScrollGeometryChange(for: ConversationEndLayout.self) { geometry in
                ConversationEndLayout(geometry, nearby: 48)
            } action: { _, current in
                let fade = followingEnd && (!scrollingHistory || endJump.interruptsScroll) ? 0 : current.fade
                if historyFade != fade { historyFade = fade }
                if atChatEnd != current.nearEnd { atChatEnd = current.nearEnd }
                if atExactChatEnd != current.atEnd { atExactChatEnd = current.atEnd }
                if historyCanScroll != current.canScroll { historyCanScroll = current.canScroll }
            }
            .oceanScrollBottomFade(depth: layout.fadeDepth * historyFade)
            .animation(reduceMotion || scrollingHistory ? nil : .easeOut(duration: 0.34), value: historyFade)
            // Lay out the rows and apply the saved offset before drawing the history.
            .opacity(pendingBookmark == nil ? 1 : 0)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: pendingBookmark == nil)
            .overlay(alignment: .top) {
                if didLoadHistory && lines.isEmpty {
                    ContentUnavailableView("Сообщений пока нет", systemImage: "bubble.left.and.bubble.right")
                        .padding(.top, chatHeaderHeight + 24)
                }
            }
        }
    }

    private func conversation(_ peer: Invitation?) -> some View {
        GeometryReader { viewport in
            chatHistory(peer, layout: ConversationHistoryLayout(viewportHeight: viewport.size.height,
                                                                  headerHeight: chatHeaderHeight,
                                                                  composerHeight: composerHeight,
                                                                  counterCount: saved || !selectedMessages.isEmpty ? 0 :
                                                                      (unseenOffscreen.isEmpty ? 0 : 1) + (receivedAttachments.isEmpty ? 0 : 1)))
        }
            .oceanScrollTopShade(depth: max(72, chatHeaderHeight + 14), extendsToScreenTop: true)
            .overlayPreferenceValue(PlayerObstacleBounds.self) { anchors in
                if showsConversationPlayer {
                    GeometryReader { geometry in
                        let width = min(floatingPlayerWidth, geometry.size.width - 24)
                        let top = chatHeaderHeight + (diskIssueNotice != nil ? 46 + transportGap : transportNotice ? 33 + transportGap : 6)
                        let bottom = geometry.size.height - composerHeight - 6 - floatingPlayerHeight
                        if width > 0, bottom >= 6 {
                            let corners = ChatPlayerCorner.allCases.map { corner in
                                let x = corner.leading ? 12 : geometry.size.width - width - 12
                                let y = corner.top ? min(top, bottom) : bottom
                                return (corner, CGRect(x: x, y: y, width: width, height: floatingPlayerHeight))
                            }
                            let preferred = scrollingHistory ? nil : preferredPlayerCorner(corners, obstacles: anchors.map { geometry[$0] })
                            let corner = floatingPlayerCorner ?? preferred ?? .bottomLeading
                            let position = corners.first { $0.0 == corner }?.1 ?? corners[0].1
                            FloatingVoicePlayer()
                                .frame(width: width)
                                .position(x: position.midX, y: position.midY)
                                .animation(.easeInOut(duration: 0.26), value: corner)
                                .transition(.opacity)
                                .task(id: preferred) {
                                    guard let preferred else { return }
                                    if floatingPlayerCorner != nil {
                                        do { try await Task.sleep(for: .milliseconds(180)) } catch { return }
                                    }
                                    floatingPlayerCorner = preferred
                                }
                        }
                    }
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if selectedMessages.isEmpty {
                    ConversationJumpButtons(showLatest: showsLatestJump, unreadBelow: unreadBelow,
                                            unread: saved ? 0 : unreadOffscreenCount,
                                            reactions: saved ? 0 : unseenOffscreen.count, jumpToLatest: {
                        restoreLatestPage()
                    }, jumpToReaction: revealReaction, attachments: saved ? 0 : receivedAttachments.count, jumpToAttachment: revealAttachment, jumpToUnread: revealUnread)
                    .allowsHitTesting(reacting == nil && messageMenu == nil)
                    .padding(.trailing, 14).padding(.bottom, composerHeight + 10)
                }
            }
            .overlay(alignment: .bottom) {
                VStack(spacing: 8) {
                    if emojiPicker, selectedMessages.isEmpty {
                        EmojiPanel { emoji in
                            draft += emoji
                        } chooseGIF: { data in
                            file = OutgoingFile(name: "Анимация.gif", mime: "image/gif", bytes: data)
                            radiogram = false
                            emojiPicker = false
                        } close: {
                            emojiPicker = false
                        }
                        .frame(height: verticalSize == .compact ? 175 : 238)
                        .padding(.horizontal, 10)
                        .transition(reduceMotion ? .opacity : .emojiPanel)
                    }
                    composer(peer)
                }
                .offset(y: composerDrop)
            }
            .animation(composerAnimation, value: composerDrop)
            .animation(composerAnimation, value: emojiPicker)
            .overlay(alignment: .top) {
                Group {
                    if selectedMessages.isEmpty { chatHeader(peer) } else { batchHeader }
                }
                .overlay(alignment: .top) {
                    if holiday.mode.active {
                        HolidayGarland(style: holiday.style, motion: holiday.motion)
                            .offset(y: -14).allowsHitTesting(false).accessibilityHidden(true)
                    }
                }
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { chatHeaderHeight = $0 }
                .oceanNoticeOverlay(gap: transportGap, interactive: incomingAttachments.first?.retryMarker != nil) {
                    if !incomingAttachments.isEmpty {
                        IncomingAttachmentRows(transfers: incomingAttachments, retry: cloud.retryDownload)
                    } else if showTransportNotices, let notice = diskIssueNotice ?? (transportNotice ? transportLabel : nil) {
                        HStack(spacing: 7) {
                            if diskIssueNotice != nil {
                                Image(systemName: "exclamationmark.circle").foregroundStyle(.orange).accessibilityHidden(true)
                            } else if checkingRoute {
                                ProgressView().controlSize(.mini).tint(.blue)
                            } else {
                                (establishedRoute ?? .disk)
                                    .accessibilityHidden(true)
                            }
                            Text(notice).font(colors.font(.caption, weight: .medium)).lineLimit(2)
                        }
                        .padding(.horizontal, 12).padding(.vertical, 7)
                        .oceanGlass(in: Capsule(), tint: colors.raised, role: .panel)
                        .padding(.horizontal, 10)
                        .transition(.opacity)
                        .allowsHitTesting(false)
                    }
                }
                .zIndex(1)
            }
            .overlay {
                if let circleHold {
                    CircleCamera(autoStart: true, hold: circleHold, sendOnRelease: !previewHeldCircle) { url in
                        let sendNow = self.circleHold == .released && !previewHeldCircle
                        self.circleHold = nil
                        if let url { convertCircle(url, sendImmediately: sendNow) }
                    }
                    .allowsHitTesting(circleHold == .released)
                    .accessibilityHidden(circleHold == .holding)
                }
            }
            .modifier(CirclePresentationLayer(presentation: $expandedCircle, previews: $circlePreviews,
                                              focus: atChatEnd && !circleScrollInProgress ? nil : circleFocus,
                                              newest: newestCirclePreview, allowPreview: canPreviewCircles,
                                              scrolling: circleScrollInProgress, topInset: chatHeaderHeight,
                                              bottomInset: composerHeight))
            .modifier(OceanScene(wallpaper: wallpaper, brightness: brightness))
    }

    private func openCircle(id: String, file: OpenedAttachment, poster: UIImage?) {
        voicePlayback.pause()
        video?.player.pause()
        video = nil
        composerFocused = false
        expandedCircle = CirclePresentation(id: id, file: file, poster: poster, outgoing: lines.first { $0.id == id }?.outgoing ?? true)
    }

    private func closeCircle() {
        expandedCircle?.closing = true
    }

    private func preferredPlayerCorner(_ corners: [(ChatPlayerCorner, CGRect)], obstacles: [CGRect]) -> ChatPlayerCorner {
        let preferTop = composerHeight > 120 || (atChatEnd && lines.first?.outgoing == false)
        func score(_ candidate: (ChatPlayerCorner, CGRect)) -> CGFloat {
            let (corner, rect) = candidate
            let overlap = obstacles.reduce(CGFloat.zero) { total, obstacle in
                let region = rect.intersection(obstacle)
                return total + (region.isNull ? 0 : region.width * region.height)
            }
            let movement: CGFloat = floatingPlayerCorner == nil || corner == floatingPlayerCorner ? 0 : 1600
            let jumps = showsLatestJump || unreadOffscreenCount > 0 || !unseenOffscreen.isEmpty
            let jumpOverlap: CGFloat = jumps && !corner.top && !corner.leading ? 10_000 : 0
            return overlap + movement + jumpOverlap + (corner.top == preferTop ? 0 : 160) + (corner.leading ? 0 : 120)
        }
        return corners.min { score($0) < score($1) }?.0 ?? .bottomLeading
    }

    private func playerObstacle(_ anchor: Anchor<CGRect>) -> [Anchor<CGRect>] {
        showsConversationPlayer ? [anchor] : []
    }

    private func captureHistoryPosition() {
        guard pendingBookmark == nil else { return }
        if historyBefore == .max && followingEnd {
            positionBookmark = nil
            return
        }
        let leading = rowVisibility.leadingRow(header: chatHeaderHeight)
        let target = leading?.0 ?? historyPosition.viewID(type: String.self)
        let line = timelineRows.first { $0.id == target }?.items.first
            ?? lines.last { rowVisibility.visible.contains($0.id) }
        guard let line else { return }
        positionBookmark = .init(message: line.id, position: line.ordinal,
                                 viewportOffset: leading.map { Double($0.1.minY) })
    }

    private func persistResume() {
        captureHistoryPosition()
        ConversationResume(draft: draftBeforeEdit?.text ?? draft, bookmark: pendingBookmark ?? positionBookmark).write(resumeKey)
    }

    private func restoreLatestPage(sending: Bool = false) {
        let alreadyAtEnd = sending && historyBefore == .max && (atExactChatEnd || historyTailVisible) && !circleScrollInProgress
        if historyBefore != .max {
            historyBefore = .max
            if !waitingForLatest { pageLimit = 50 }
        }
        waitingForLatest = false
        revealedSearchHit = nil
        followingEnd = true
        reload(keepingPosition: false, sending: sending)
        if !alreadyAtEnd { followEnd(animated: true, verifyAfterLayout: sending, interruptingScroll: true) }
    }

    private var composerDrop: CGFloat {
        ConversationHistoryLayout.composerDrop(bottomInset: bottomInset, editing: composerFocused)
    }

    private var composerHeight: CGFloat {
        max(0, inputHeight + 18 + composerAccessoryHeight - composerDrop)
    }

    private func resizeComposerInput(to next: ComposerInputSize) {
        guard next != composerInput else { return }
        if !circleScrollInProgress && (atChatEnd || historyTailVisible) && pendingBookmark == nil {
            followingEnd = true
        }
        composerInput = next
    }

    private func animateInputHeight() async {
        let start = inputHeight
        let target = composerInput.height
        guard !reduceMotion, start != target else { inputHeight = target; return }
        let clock = ContinuousClock()
        let begin = clock.now
        while !Task.isCancelled {
            let elapsed = begin.duration(to: clock.now).components
            let time = Double(elapsed.seconds) + Double(elapsed.attoseconds) / 1e18
            let t = min(1, time / 0.18)
            inputHeight = start + (target - start) * t * t * (3 - 2 * t)
            if t >= 1 { return }
            do { try await Task.sleep(for: .milliseconds(12)) } catch { return }
        }
    }

    private func followEnd(animated: Bool, verifyAfterLayout: Bool = false, interruptingScroll: Bool = false) {
        followingEnd = true
        pendingBookmark = nil
        positionBookmark = nil
        animateEndJump = animated
        endJump.request(interruptingScroll: interruptingScroll, verifyAfterLayout: verifyAfterLayout)
    }

    @ScaledMetric(relativeTo: .body) private var headerHeight = 48.0

    private var batchHeader: some View {
        HStack(spacing: 6) {
            headerButton("Снять выделение", symbol: "xmark") { selectedMessages.removeAll() }
                .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
            ScrollView(.horizontal) {
                HStack(spacing: 4) {
                    Text("Выбрано \(selectedMessages.count)").font(colors.font(.headline)).lineLimit(1)
                    if selectedMessages.count == 1, let target = lines.first(where: { selectedMessages.contains($0.id) && !$0.deleted }) {
                        headerButton("Ответить", symbol: "arrowshape.turn.up.left") {
                            selectedMessages.removeAll()
                            editing = nil
                            reply = target
                        }
                    }
                    headerButton("Переслать выбранное", symbol: "arrowshape.turn.up.right") { showBatchForward = true }
                    headerButton("Удалить выбранное", symbol: "trash") { showBatchDelete = true }
                }
                .padding(.leading, 10)
                .oceanGlass(in: Capsule(), tint: colors.raised, role: .control)
                .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: selectedMessages.count)
            }
            .scrollIndicators(.hidden)
        }
        .padding(.horizontal, 4).padding(.vertical, 2)
    }

    private func toggleSelection(_ id: String) {
        composerFocused = false
        if !selectedMessages.insert(id).inserted { selectedMessages.remove(id) }
    }

    private func activateMessage(_ line: ChatLine) {
        if selectedMessages.isEmpty { messageMenu = line }
        else { toggleSelection(line.id) }
    }

    private func chatHeader(_ peer: Invitation?) -> some View {
        HStack(spacing: 4) {
            if showsBack {
                Button {
                    persistResume()
                    resumeSavedOnExit = true
                    if let goBack { goBack() } else { dismiss() }
                } label: {
                    headerIcon("chevron.left", width: headerHeight)
                        .oceanGlass(in: Circle(), tint: colors.surface, role: .panel)
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Назад")
            }
            Button { if !saved { showContact = true } } label: {
                HStack(spacing: 7) {
                    ContactAvatar(contact: contact, size: 32, direct: establishedRoute != nil)
                        .overlay {
                            ConnectionAttemptRing(active: !saved && !showTransportNotices && establishedRoute == nil
                                                  && (checkingRoute || ygg.probing.contains(contact.fingerprint)))
                        }
                        .overlay(alignment: .bottomTrailing) {
                            if !saved {
                                ContactPresenceMark(lastSeen: contact.lastPresence, lastActivity: contact.lastActivity,
                                                    route: establishedRoute)
                            }
                        }
                    VStack(alignment: .leading, spacing: 1) {
                        HStack(spacing: 5) {
                            StyledNickname(text: contact.displayName,
                                           appearance: NicknameAnnouncement.parse(contact.remoteNicknameAppearance),
                                           font: colors.font(.headline, weight: .semibold))
                                .lineLimit(1)
                                .minimumScaleFactor(0.75)
                            ChatNotificationMark(muted: contact.notificationsMuted == true,
                                                 soundMuted: contact.notificationSoundMuted == true)
                        }
                        if let status = contact.remoteStatus, !status.isEmpty {
                            Text(status).font(.caption2).foregroundStyle(colors.secondary).lineLimit(1)
                        }
                        if saved {
                            Text("На этом устройстве").font(.caption2).foregroundStyle(colors.secondary)
                        } else if peerTyping {
                            Text("Печатает…").font(.caption2).foregroundStyle(colors.accent)
                        } else {
                            ContactPresenceMark(lastSeen: contact.lastPresence, showsLabel: true, route: establishedRoute)
                        }
                    }
                }
                .padding(.leading, 7).padding(.trailing, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .frame(height: headerHeight)
                .oceanGlass(in: Capsule(), tint: colors.surface, role: .panel)
                .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .allowsHitTesting(!saved)
            HStack(spacing: 0) {
                if let peer {
                    if showAudioCall {
                        headerButton("Позвонить", symbol: "phone") { startCall(peer, video: false) }
                    }
                    if showVideoCall {
                        headerButton("Видеозвонок", symbol: "video") { startCall(peer, video: true) }
                    }
                }
                if (peer != nil || saved) && showAttachment && attachmentPlacement == AttachmentPlacement.header.rawValue {
                    attachmentMenu(inHeader: true)
                }
                ChatHeaderMenu(title: "Действия в диалоге") {
                    headerIcon("ellipsis")
                } options: {
                    if let peer, peer.version >= 2, connected {
                        if !showAudioCall {
                            ChatHeaderMenuAction("Позвонить", systemImage: "phone") { startCall(peer, video: false) }
                        }
                        if !showVideoCall {
                            ChatHeaderMenuAction("Видеозвонок", systemImage: "video") { startCall(peer, video: true) }
                        }
                    }
                    ChatHeaderMenuAction("Поиск по истории", systemImage: "magnifyingglass") { showSearch = true }
                    ChatHeaderMenuAction("Закреплённые сообщения", systemImage: "pin") { showPinned = true }
                    ChatHeaderMenuAction("Избранные сообщения", systemImage: "star") { showFavorites = true }
                    ChatHeaderMenuAction("Экспорт истории", systemImage: "square.and.arrow.up") {
                        perform {
                            guard let text = try cloud.store?.exportHistory(peer: contact.fingerprint) else { return }
                            document = HistoryDocument(text: text)
                            export = true
                        }
                    }
                    if !saved {
                        ChatHeaderMenuAction("Информация о контакте", systemImage: "person.crop.circle") { showContact = true }
                        ChatHeaderMenuAction("Переименовать локально", systemImage: "pencil") { renameContact = true }
                        ChatHeaderMenuAction(contact.notificationsMuted == true ? "Включить уведомления" : "Выключить уведомления",
                               systemImage: contact.notificationsMuted == true ? "bell" : "bell.slash") {
                            contact.notificationsMuted = contact.notificationsMuted != true
                            perform { try context.save() }
                        }
                        ChatHeaderMenuAction(contact.notificationSoundMuted == true ? "Включить звук" : "Выключить звук",
                               systemImage: contact.notificationSoundMuted == true ? "speaker.wave.2" : "speaker.slash") {
                            contact.notificationSoundMuted = contact.notificationSoundMuted != true
                            perform { try context.save() }
                        }
                    }
                }
            }
            .frame(height: headerHeight)
            .oceanGlass(in: Capsule(), tint: colors.surface, role: .panel)
        }
        .foregroundStyle(colors.foreground)
        .overlay {
            AudioSpectrumBackdrop(.conversation).opacity(0.55).allowsHitTesting(false).accessibilityHidden(true)
        }
        .padding(.vertical, 2)
        .padding(.horizontal, 4)
    }

    private func headerButton(_ title: String, symbol: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            headerIcon(symbol)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }

    private func headerIcon(_ symbol: String, width: CGFloat = 44) -> some View {
        Image(systemName: symbol).font(.system(size: 17, weight: .medium))
            .foregroundStyle(colors.accent)
            .frame(width: width, height: headerHeight)
            .contentShape(Rectangle())
    }

    private func callHistoryRow(_ log: CallHistoryEntry, line: ChatLine, peer: Invitation?) -> some View {
        let date = Date(timeIntervalSince1970: Double(line.event.timestamp) / 1000)
        let symbol = log.video ? "video.fill" : log.incoming ? "phone.arrow.down.left" : "phone.arrow.up.right"
        return HStack {
            if line.outgoing { Spacer(minLength: 48) }
            HStack(spacing: 10) {
                Image(systemName: symbol)
                    .foregroundStyle(log.connectedSeconds == nil ? .red : colors.accent)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 4) {
                    Text(log.title).font(colors.font(.subheadline, weight: .semibold))
                    Text(log.detail).font(colors.font(.footnote))
                    Text(date.formatted(date: .numeric, time: .shortened))
                        .font(colors.font(.caption2)).foregroundStyle(colors.secondary)
                }
            }
            .padding(.horizontal, 12).padding(.vertical, 10)
            .oceanGlass(in: RoundedRectangle(cornerRadius: 22), tint: colors.raised, role: .bubble)
            .accessibilityElement(children: .combine)
            .anchorPreference(key: PlayerObstacleBounds.self, value: .bounds, transform: playerObstacle)
            .contextMenu {
                if let peer, connected && calls.call == nil {
                    Button("Перезвонить", systemImage: symbol) { calls.dial(peer, video: log.video) }
                }
                Button("Удалить у меня", systemImage: "trash", role: .destructive) {
                    perform { try cloud.localChange { try $0.hide(line) } }
                }
            }
            if !line.outgoing {
                Spacer(minLength: 48)
            }
        }
    }

    private var newestCirclePreview: String? {
        guard atChatEnd else { return nil }
        return lines.first { !$0.deleted && $0.attachment?.isVideoCircle == true }?.id
    }

    private var canPreviewCircles: Bool {
        expandedCircle == nil && !voicePlayback.playing && !recordingCircle && circleHold == nil
            && !holdingVoice && video == nil && selectedMessages.isEmpty && messageMenu == nil && reacting == nil
    }

    private func message(_ line: ChatLine, mark: HistorySeries.Mark) -> some View {
        let circle = !line.deleted && line.attachment?.isVideoCircle == true
        let tint = line.outgoing ? colors.outgoing : colors.surface
        let emoji = line.deleted ? [] : line.reactions.values.flatMap { $0 }.sorted()
        return HStack {
            if line.outgoing {
                MessageActionSpace(minimumWidth: 48) { activateMessage(line) }
            }
            let content = ChatBubbleLayout {
                VStack(alignment: .leading, spacing: 6) {
                    if line.deleted {
                        Text("Сообщение удалено").italic().foregroundStyle(colors.secondary)
                    } else {
                        if line.event.forwarded {
                            Label("Переслано", systemImage: "arrowshape.turn.up.right")
                                .font(colors.font(.caption)).foregroundStyle(colors.accent).padding(.bottom, 4)
                        }
                        if let reply = line.event.replyTo {
                            let source = lines.first { $0.event.messageId == reply.messageId && $0.event.origin == reply.author }
                            quote(source?.deleted == true ? "Сообщение удалено" : (reply.excerpt.isEmpty ? reply.attachmentName : reply.excerpt),
                                  title: "Ответ на сообщение", source: source)
                        } else if !line.event.quote.isEmpty {
                            quote(line.event.quote, title: "Цитата")
                        }
                        if let attachment = line.attachment {
                            if attachment.mime.hasPrefix("audio/") {
                                AudioMessagePlayer(id: line.attachmentEventID,
                                                   voice: attachment.mime == "audio/x-submarine-voice",
                                                   title: attachment.name, prepare: playbackQueue, loadWaveform: {
                                    try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: attachment)
                                }) {
                                    try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: attachment)
                                }
                            } else if attachment.isGIF {
                                ChatGIF(id: line.id + attachment.sha256, digest: attachment.sha256, revision: cloud.version,
                                        mayAnimate: expandedCircle == nil && video == nil, scrolling: scrollingHistory) {
                                    try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: attachment)
                                }
                                .id(attachment.sha256)
                            } else if attachment.isVideoCircle {
                                InlineVideoCircle(reference: attachment, size: 176, revision: cloud.version,
                                                  motionPreview: canPreviewCircles && circlePreviews.active == line.id,
                                                  hidden: expandedCircle?.id == line.id, sourceID: line.id, outgoing: line.outgoing,
                                                  onActions: { activateMessage(line) }, selecting: !selectedMessages.isEmpty,
                              atVisibleTail: canPreviewCircles && atChatEnd && !circleScrollInProgress && lines.first?.id == line.id && circlePreviews.active == nil) { file, poster in
                                    openCircle(id: line.id, file: file, poster: poster)
                                } load: {
                                    try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: attachment)
                                }
                                .id(attachment.sha256)
                            } else {
                                Button { Task { do { try await preview(line) } catch { self.error = error.localizedDescription } } } label: {
                                    AttachmentTile(reference: attachment, revision: cloud.version) {
                                        try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: attachment)
                                    }
                                }
                                .buttonStyle(.plain)
                                .anchorPreference(key: ChatVideoBounds.self, value: .bounds) {
                                    attachment.mime.hasPrefix("video/") ? [line.id: $0] : [:]
                                }
                            }
                        }
                        let inline = !circle && !separateReactions && !emoji.isEmpty
                        if let groupID = groupInvitationID(line.text), let openGroup,
                           let group = try? cloud.store?.group(groupID), !group.closed,
                           line.outgoing || group.owner == contact.fingerprint {
                            Button(group.title, systemImage: "person.3.sequence") { openGroup(groupID) }
                                .buttonStyle(.bordered)
                            if inline { HistoryReactions(emoji: emoji, tint: tint, separate: false) }
                        } else if let text = ChatEvent.radiogramText(line.text) {
                            RadiogramPlayer(text: text)
                            if inline { HistoryReactions(emoji: emoji, tint: tint, separate: false) }
                        } else if !line.text.isEmpty {
                            MessageTextWithReactions(text: Text(line.text).font(colors.font(.body)),
                                                     emoji: inline ? emoji : [], tint: tint)
                        } else if inline {
                            HistoryReactions(emoji: emoji, tint: tint, separate: false)
                        }
                    }
                }
                if showEachTime || !mark.hasNext || circle {
                HStack(spacing: 5) {
                    if circle && line.outgoing {
                        Spacer(minLength: 0)
                        HistoryReactions(emoji: emoji, tint: tint, separate: false)
                    }
                    HStack(spacing: 5) {
                    if line.pinned && !line.deleted { Image(systemName: "pin.fill").accessibilityLabel("Закреплено") }
                    if line.favorite && !line.deleted { Image(systemName: "star.fill").accessibilityLabel("В избранном") }
                    if line.edited && !line.deleted { Image(systemName: "pencil").accessibilityLabel("Изменено") }
                    if !line.deleted, showDirectDelivery, !saved, !mark.routes.isEmpty {
                        HistoryRouteMarks(routes: mark.routes)
                    }
                            Text(Date(timeIntervalSince1970: Double(line.event.timestamp) / 1000), style: .time)
                    if line.outgoing && !saved {
                        DeliveryMark(stage: delivery(line), style: DeliveryStyle(rawValue: deliveryStyle) ?? .bubbles,
                                     showDirect: showDirectDelivery, directRoute: line.directRoute)
                    }
                }
                .font(colors.font(.caption))
                .foregroundStyle(colors.secondary)

                    .padding(.horizontal, circle ? 8 : 0).padding(.vertical, circle ? 3 : 0)
                    .background(circle ? tint : .clear, in: Capsule())
                    .fixedSize(horizontal: circle, vertical: false)
                    .layoutPriority(circle ? 2 : 0)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: mark.routes)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: line.edited)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: delivery(line))
                    if circle && !line.outgoing {
                        HistoryReactions(emoji: emoji, tint: tint, separate: false)
                        Spacer(minLength: 0)
                    }
                }
                .padding(.top, circle ? 4 : 0)
                .frame(minWidth: circle ? 176 : nil, maxWidth: circle ? 240 : nil)
                .contentShape(Rectangle().inset(by: -6))
                .onTapGesture { if tapMessageMenu || !selectedMessages.isEmpty { activateMessage(line) } }
                }
            }
            VStack(alignment: line.outgoing ? .trailing : .leading, spacing: 0) {
                Group {
                if circle {
                    content.frame(minWidth: 176, alignment: line.outgoing ? .trailing : .leading)
                } else {
                    content
                        .padding(.horizontal, 13).padding(.vertical, 9)
                        .oceanGlass(in: bubble(line, grouped: mark.joined),
                                    tint: line.outgoing ? colors.outgoing : colors.surface, role: .bubble)
                        .modifier(PetRowTracker(id: line.id))
                        .contentShape(bubble(line, grouped: mark.joined))
                        .onTapGesture { if tapMessageMenu || !selectedMessages.isEmpty { activateMessage(line) } }
                        .modifier(MessageHold { activateMessage(line) })
                }
            }
                if separateReactions && !circle {
                    HistoryReactions(emoji: emoji, tint: tint, separate: true)
                }
            }
            .overlay(alignment: .topTrailing) {
                if selectedMessages.contains(line.id) {
                    Image(systemName: "checkmark.circle.fill").foregroundStyle(colors.accent)
                        .padding(4).allowsHitTesting(false)
                }
            }
            .modifier(MessageReplySwipe(outgoing: line.outgoing, enabled: selectedMessages.isEmpty && editing == nil && !line.deleted) {
                reply = line
            })
            .accessibilityAction(named: Text("Действия с сообщением")) { activateMessage(line) }
            .accessibilityAction(named: Text("Выбрать сообщение")) { toggleSelection(line.id) }
            .anchorPreference(key: PlayerObstacleBounds.self, value: .bounds, transform: playerObstacle)
            if !line.outgoing {
                MessageActionSpace(minimumWidth: 48) { activateMessage(line) }
            }
        }
    }

    private func groupInvitationID(_ text: String) -> String? {
        guard text.hasPrefix("Приглашение в группу · "),
              let finalLine = text.split(separator: "\n").last,
              finalLine.hasPrefix("submarine://group/") else { return nil }
        let id = String(finalLine.dropFirst("submarine://group/".count))
        return ChatEvent.validID(id) ? id : nil
    }

    private func delivery(_ line: ChatLine) -> DeliveryStage {
        if line.read { return .read }
        if line.delivered { return .delivered }
        if direct.sending.contains(line.id) || ygg.sending.contains(line.id) { return .directSending }
        if line.uploaded { return .uploaded }
        if cloud.diskSending.contains(line.id) { return .diskSending }
        return .queued
    }

    private func bubble(_ line: ChatLine, grouped: Bool) -> UnevenRoundedRectangle {
        let corner: CGFloat = bubbleStyle == "corner" ? 6 : 19
        let top: CGFloat = bubbleStyle == "grouped" && grouped ? 6 : 19
        return UnevenRoundedRectangle(topLeadingRadius: line.outgoing ? 19 : top,
            bottomLeadingRadius: line.outgoing ? 19 : corner,
            bottomTrailingRadius: line.outgoing ? corner : 19,
            topTrailingRadius: line.outgoing ? top : 19)
    }

    @ViewBuilder private func messageActions(_ line: ChatLine) -> some View {
        if !line.deleted {
            if line.outgoing && connected && line.attachment?.isVideoCircle != true {
                Button("Редактировать", systemImage: "pencil") {
                    closeMessageMenu {
                        if editing == nil { draftBeforeEdit = (draft, draftFiles, reply, radiogram) }
                        reply = nil
                        file = nil
                        editing = line
                        let radio = ChatEvent.radiogramText(line.text)
                        radiogram = radio != nil
                        draft = radio ?? line.text
                        composerFocused = true
                    }
                }
            }

            Button("Ответить", systemImage: "arrowshape.turn.up.left") {
                closeMessageMenu { reply = line; editing = nil }
            }
            Button("Переслать", systemImage: "arrowshape.turn.up.right") {
                closeMessageMenu { forwarding = line }
            }
            Button("Выбрать", systemImage: "checkmark.circle") { closeMessageMenu { toggleSelection(line.id) } }
            if line.attachment?.isGIF == true {
                Button(saveGIFInLibrary ? "Сохранить в библиотеку GIF" : "Сохранить GIF в «Файлы»",
                       systemImage: "square.and.arrow.down") {
                    closeMessageMenu { Task {
                        do {
                            guard let bytes = try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID),
                                  GIFLibrary.valid(bytes) else { throw MediaError.unavailable }
                            if saveGIFInLibrary { try GIFLibrary.save(bytes) }
                            else { gifDocument = GIFDocument(bytes); exportGIF = true }
                        } catch { self.error = error.localizedDescription }
                    } }
                }
            }
            if !line.text.isEmpty {
                Button("Копировать", systemImage: "doc.on.doc") {
                    UIPasteboard.general.string = ChatEvent.radiogramText(line.text) ?? line.text
                    closeMessageMenu()
                }
            }
            Button(line.favorite ? "Убрать из избранного" : "В избранное", systemImage: "star") {
                closeMessageMenu { perform { try cloud.localChange { try $0.setFavorite(line, !line.favorite) } } }
            }
            Button(line.pinned ? "Открепить" : "Закрепить", systemImage: "pin") {
                closeMessageMenu { perform { try cloud.localChange { try $0.setPinned(line, !line.pinned) } } }
            }

        }
        if !saved {
            Button("Сведения о доставке", systemImage: "arrow.left.arrow.right") { closeMessageMenu { deliveryDetails = line } }
        }
        Button("Удалить", systemImage: "trash", role: .destructive) { closeMessageMenu { deletion = line } }
    }

    private func closeMessageMenu(then action: (() -> Void)? = nil) {
        afterMessageMenu = action
        messageMenu = nil
    }

    private func runMessageAction() {
        let action = afterMessageMenu
        afterMessageMenu = nil
        action?()
    }

    private func messageMenuSheet(_ line: ChatLine) -> some View {
        NavigationStack {
            OceanSettingsForm {
                if !line.preview.isEmpty {
                    Section { Text(line.preview).lineLimit(3).foregroundStyle(colors.secondary) }
                }
                if !line.deleted {
                    Section("Реакции") {
                        HStack(spacing: 4) {
                            ScrollView(.horizontal) {
                                LazyHStack(spacing: 3) {
                                    ForEach(ChatEvent.reactions, id: \.self) { emoji in
                                        Button {
                                            closeMessageMenu {
                                                perform { try cloud.mutate(line, kind: "REACTION", text: emoji) }
                                            }
                                        } label: {
                                            ReactionChoice(emoji: emoji)
                                                .contentShape(Rectangle())
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                            .frame(height: 44)
                            .scrollIndicators(.hidden)
                            .horizontalScrollFade()
                            Button("Все реакции", systemImage: "plus.circle") {
                                closeMessageMenu { reacting = line }
                            }.labelStyle(.iconOnly).buttonStyle(.plain)
                                .frame(width: 44, height: 44)
                        }
                    }
                }
                Section { messageActions(line) }
            }
            .navigationTitle("Сообщение")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { closeMessageMenu() } } }
        }
        .presentationDetents([.medium, .large])
    }

    private var favoriteSheet: some View {
        NavigationStack {
            List(favorites) { line in
                HStack {
                    Text(line.preview).lineLimit(3)
                    Spacer()
                    Button("Убрать из избранного", systemImage: "star.slash") {
                        perform { try cloud.localChange { try $0.setFavorite(line, false) } }
                    }.labelStyle(.iconOnly)
                }
            }
            .overlay {
                if favorites.isEmpty { ContentUnavailableView("Избранных сообщений пока нет", systemImage: "star") }
            }
            .navigationTitle("Избранное")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { showFavorites = false } } }
        }
    }

    private func quote(_ text: String, title: String, source: ChatLine? = nil) -> some View {
        HStack(spacing: 8) {
            Capsule().fill(colors.accent).frame(width: 3)
            if let source, !source.deleted, let attachment = source.attachment, attachment.isVisualPreview {
                QuoteImagePreview(id: source.attachmentEventID, revision: cloud.version, reference: attachment) {
                    try await cloud.store?.attachmentForPreview(eventID: source.attachmentEventID, reference: attachment)
                }
            }
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 4) {
                    Text(title).font(colors.font(.caption, weight: .semibold)).lineLimit(1)
                    Spacer(minLength: 0)
                    Image(systemName: "quote.closing").font(.caption2)
                }.foregroundStyle(colors.accent)
                Text(source?.attachment?.quoteDescription(caption: source?.text ?? "") ?? text)
                    .font(colors.font(.caption)).lineLimit(2)
            }
            Spacer(minLength: 0)
        }
        .fixedSize(horizontal: false, vertical: true)
        .padding(7)
        .background(colors.accent.opacity(0.08), in: RoundedRectangle(cornerRadius: 9))
    }

    private func composer(_ peer: Invitation?) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            VStack(alignment: .leading, spacing: 8) {
                if !connected {
                    Button("Подключить Яндекс Диск") { showCallDisk = true }
                        .font(colors.font(.footnote)).foregroundStyle(colors.accent)
                }
                if let line = reply ?? editing {
                    HStack {
                        quote(line.preview, title: editing == nil ? "Ответ" : "Редактирование", source: line)
                        Spacer(minLength: 0)
                        composerCancel(editing == nil ? "Отменить ответ" : "Отменить редактирование") {
                            if editing != nil { finishEditing() }
                            else { reply = nil }
                        }
                    }
                }
                if draftFiles.count > 1 {
                    AlbumDraftPreview(files: draftFiles) { draftFiles.remove(at: $0) }
                } else if let file {
                    let key = "draft-" + Invitation.digest(file.bytes)
                    let reference = ChatEvent.AttachmentReference(id: CloudPayload.stableID(key), name: file.name,
                        mime: file.mime, size: file.bytes.count, sha256: Invitation.digest(file.bytes))
                    attachmentDraft(reference, id: key, load: { file.bytes }, remove: { self.file = nil })
                } else if let editing, let reference = editing.attachment {
                    attachmentDraft(reference, id: "edit-" + editing.attachmentEventID, load: {
                        try await cloud.store?.attachmentForPreview(eventID: editing.attachmentEventID, reference: reference)
                    })
                }
                if convertingMovie { ProgressView("Подготовка видеокружка") }
                if radiogram {
                    HStack {
                        Label("Радиограмма", systemImage: "waveform.path")
                        Spacer()
                        if editing == nil {
                            Button { selectMode(.voice) } label: { Image(systemName: "xmark.circle.fill") }
                                .accessibilityLabel("Отключить радиограмму")
                        }
                    }
                    .font(colors.font(.footnote)).foregroundStyle(colors.accent)
                    .transition(.opacity.combined(with: .offset(y: 5)))
                }
                if let started = holdVoice.startedAt {
                    TimelineView(.periodic(from: started, by: 1)) { context in
                        let seconds = max(0, 60 - Int(context.date.timeIntervalSince(started)))
                        Label(String(format: "Запись · %d:%02d", seconds / 60, seconds % 60), systemImage: "mic.fill")
                            .foregroundStyle(.red).font(.footnote.monospacedDigit())
                            .accessibilityLabel("Запись голосового сообщения")
                    }
                }
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height in
                let extra = height > 0 ? height + 8 : 0
                guard abs(composerAccessoryHeight - extra) >= 0.5 else { return }
                withAnimation(composerAnimation) { composerAccessoryHeight = extra }
            }
            .padding(.bottom, composerAccessoryHeight > 0 ? 8 : 0)
            HStack(alignment: .bottom, spacing: 6) {
                HStack(alignment: .bottom, spacing: 0) {
                    ComposerToolButtons(emoji: showEmoji, macros: showMacros, tall: composerInput.stacked,
                                        beside: showAttachment && attachmentPlacement == AttachmentPlacement.besideEmoji.rawValue) {
                        composerFocused = false
                        emojiPicker.toggle()
                    } openMacros: {
                        composerFocused = false
                        emojiPicker = false
                        choosingMacros = true
                    } attachment: { attachmentMenu() }
                    .frame(height: inputHeight, alignment: .bottom)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: composerInput.stacked)
                    HStack(spacing: 0) {
                        TextField(mode == .radio ? "Текст радиограммы" : "Сообщение", text: $draft, axis: .vertical)
                            .font(colors.font(.body)).lineLimit(1...3)
                            .focused($composerFocused)
                            .padding(.leading, 12)
                            .padding(.trailing, showAttachment && attachmentPlacement == AttachmentPlacement.insideInput.rawValue ? 0 : 13)
                            .padding(.vertical, 11)
                            .frame(maxHeight: .infinity, alignment: .top)
                        if showAttachment && attachmentPlacement == AttachmentPlacement.insideInput.rawValue {
                            attachmentMenu()
                        }
                    }
                    .frame(height: inputHeight)
                    .task(id: composerInput.height) { await animateInputHeight() }
                    .clipped()
                    .background(colors.composerField, in: RoundedRectangle(cornerRadius: min(22, max(15, 22 - (inputHeight - 44) * 0.18)), style: .continuous))
                    .overlay {
                        RoundedRectangle(cornerRadius: min(22, max(15, 22 - (inputHeight - 44) * 0.18)), style: .continuous)
                            .strokeBorder(colors.accent.opacity(composerFocused ? 0.60 : 0.30), lineWidth: 1)
                            .allowsHitTesting(false)
                    }
                }
                .background {
                    ComposerInputMeasure(
                        text: draft, font: colors.font(.body), showEmoji: showEmoji, showMacros: showMacros,
                        attachmentInside: showAttachment && attachmentPlacement == AttachmentPlacement.insideInput.rawValue,
                        attachmentBeside: showAttachment && attachmentPlacement == AttachmentPlacement.besideEmoji.rawValue,
                        verticalPadding: 11
                    ) { next in
                        resizeComposerInput(to: next)
                    }
                }
                ZStack {
                    if preparingAttachment || convertingMovie || ready || editing != nil || !draft.isEmpty || file != nil {
                        ComposerSendButton(title: editing == nil ? "Отправить" : "Сохранить правку",
                                           icon: preparingAttachment || convertingMovie ? "paperplane.fill" : editing != nil ? "checkmark" : radiogram ? "waveform" : "paperplane.fill") {
                            send(peer)
                        }
                        .disabled(!ready || preparingAttachment)
                        .transition(.opacity.combined(with: .scale(scale: 0.96)))
                    } else {
                        ComposerHoldButton(title: holdVoice.startedAt == nil ? mode.title : "Идёт запись",
                                           icon: holdVoice.startedAt == nil ? mode.symbol : "record.circle",
                                           ink: UIColor(holdVoice.startedAt == nil ? colors.accentForeground : colors.background),
                                           fill: holdVoice.startedAt == nil ? UIColor(colors.accent) : .systemRed,
                                           tap: switchMode, begin: beginHold,
                                           end: finishHold)
                        .frame(width: 44, height: 44)
                        .transition(.opacity.combined(with: .scale(scale: 0.96)))
                        .accessibilityAction(named: Text("Начать запись")) {
                            if mode == .voice { recordingVoice = true }
                            else if mode == .video { openCircle() }
                            else { composerFocused = true }
                        }
                    }
                }
                .animation(.easeInOut(duration: 0.24), value: ready || editing != nil || !draft.isEmpty || file != nil)
            }
        }
        .padding(.horizontal, 7).padding(.vertical, 7)
        .background { Rectangle().fill(.clear).contentShape(Rectangle()).onTapGesture {} }
        .oceanGlass(in: RoundedRectangle(cornerRadius: min(28, max(20, 28 - (inputHeight - 44) * 0.18)), style: .continuous), tint: colors.surface, role: .panel)
        .padding(.horizontal, 10).padding(.bottom, 4)
        .animation(composerAnimation, value: radiogram)
    }

    private func composerCancel(_ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: "xmark.circle.fill").font(.system(size: 21, weight: .medium))
                .foregroundStyle(colors.accent)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    @ViewBuilder private func attachmentDraft(_ reference: ChatEvent.AttachmentReference, id: String,
                                               load: @escaping () async throws -> Data?, remove: (() -> Void)? = nil) -> some View {
        let voice = reference.mime == "audio/x-submarine-voice"
        let content = HStack(spacing: 5) {
            if voice {
                AudioMessagePlayer(id: id, draft: true, load: load).id(id)
            } else if reference.isGIF {
                ChatGIF(id: id, digest: reference.sha256, revision: cloud.version, mayAnimate: false, load: load)
                    .frame(width: 104, height: 75).clipped()
                Spacer(minLength: 0)
            } else if reference.isVideoCircle {
                InlineVideoCircle(reference: reference, size: 104, hidden: expandedCircle?.id == id, sourceID: id) { file, poster in
                    openCircle(id: id, file: file, poster: poster)
                } load: { try await load() }
                .id(id)
                Spacer(minLength: 0)
            } else {
                Button {
                    Task {
                        do {
                            guard let bytes = try await load() else { throw FileProblem.missing }
                            try preview(reference, bytes: bytes)
                        } catch { self.error = error.localizedDescription }
                    }
                } label: {
                    AttachmentTile(reference: reference, thumbnailHeight: 42, load: load)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                .accessibilityHint("Открыть предпросмотр вложения")
            }
            if let remove { composerCancel("Убрать вложение", action: remove) }
        }
        if reference.isVideoCircle { content }
        else { content.oceanGlass(in: RoundedRectangle(cornerRadius: 16), tint: colors.raised) }
    }

    private func finishEditing() {
        let previous = draftBeforeEdit
        draftBeforeEdit = nil
        editing = nil
        draft = previous?.text ?? ""
        reply = previous?.reply
        draftFiles = previous?.attachments ?? []
        radiogram = previous?.radio ?? (mode == .radio)
    }

    private func attachmentMenu(inHeader: Bool = false) -> some View {
        ChatHeaderMenu(title: "Прикрепить", arrowEdge: inHeader ? .top : .bottom) {
            if inHeader {
                headerIcon("paperclip")
            } else {
                Image(systemName: "paperclip").font(.system(size: 19))
                    .frame(width: 42, height: 44).contentShape(Rectangle())
            }
        } options: {
            ChatHeaderMenuAction("Фото", systemImage: "photo.on.rectangle") { pickingPhoto = true }
            ChatHeaderMenuAction("Файл", systemImage: "doc") { showFiles = true }
        }
        .disabled(holdingVoice)
    }

    private func switchMode() {
        selectMode(mode.next)
    }

    private func startCall(_ peer: Invitation, video: Bool) {
        if connected { calls.dial(peer, video: video) }
        else { showCallDisk = true }
    }

    private func selectMode(_ mode: ComposerMode) {
        composerMode = mode.rawValue
        radiogram = mode == .radio
    }

    private func beginHold() {
        switch mode {
        case .voice:
            VoicePlayback.shared.pause()
            heldVoiceResult = nil
            holdingVoice = true
            Task {
                guard holdingVoice else { return }
                await holdVoice.start { result in
                    if holdingVoice { heldVoiceResult = result }
                    else { acceptRecording(result, sendImmediately: !previewHeldVoice) }
                }
            }
        case .video:
            VoicePlayback.shared.pause()
            closeCircle()
            composerFocused = false
            circleHold = .holding
        case .radio:
            composerFocused = true
        }
    }

    private func finishHold(_ keep: Bool) {
        if circleHold == .holding {
            circleHold = keep ? .released : nil
            return
        }
        guard holdingVoice else { return }
        holdingVoice = false
        let previous = heldVoiceResult
        heldVoiceResult = nil
        if let previous {
            if keep { acceptRecording(previous, sendImmediately: !previewHeldVoice) }
        } else {
            holdVoice.stop(keep: keep) { result in
                acceptRecording(result, sendImmediately: !previewHeldVoice)
            }
        }
    }

    private func openCircle() {
        VoicePlayback.shared.pause()
        composerFocused = false
        recordingCircle = true
    }

    private func acceptRecording(_ result: Result<OutgoingFile, Error>, sendImmediately: Bool) {
        perform {
            file = try result.get()
            radiogram = false
            if sendImmediately { send(peer) }
        }
    }

    private func send(_ peer: Invitation?) {
        guard !preparingAttachment, !convertingMovie else { return }
        perform {
            let text = radiogram ? ChatEvent.radiogramPrefix + draft : draft
            if let editing {
                try cloud.mutate(editing, kind: "EDIT", text: text, file: file)
                finishEditing()
                emojiPicker = false
                choosingMacros = false
                return
            } else if draftFiles.count > 1 {
                guard saved || peer != nil else { throw ImportError.transport }
                try cloud.queueAlbum(text: draft, for: saved ? nil : peer, reply: reply?.replyReference, files: draftFiles)
            } else if saved {
                try cloud.saveLocally(text: text, reply: reply?.replyReference, file: file)
            } else if let peer {
                try cloud.queue(text: text, for: peer, reply: reply?.replyReference, file: file)
            } else {
                throw ImportError.transport
            }
            draft = ""
            reply = nil
            editing = nil
            file = nil
            photos = []
            radiogram = mode == .radio
            emojiPicker = false
            choosingMacros = false
            resizeComposerInput(to: .init())
            restoreLatestPage(sending: true)
        }
    }

    private var contactSheet: some View {
        NavigationStack {
            OceanSettingsForm {
                Section {
                    ContactAvatar(contact: contact, size: 64, direct: establishedRoute != nil)
                        .frame(maxWidth: .infinity)
                    if let status = contact.remoteStatus, !status.isEmpty { LabeledContent("Статус", value: status) }
                    ContactPresenceMark(lastSeen: contact.lastPresence, showsLabel: true, route: establishedRoute)
                }
                Section("Соединение") {
                    if let invitationVersion, contact.mutualInvitationConfirmed != true, establishedRoute == nil {
                        Text("Ожидаем ответного приглашения").foregroundStyle(colors.secondary)
                        NavigationLink("Показать ответное приглашение") {
                            ContactReplyInvitationView(cloud: cloud, version: invitationVersion)
                        }
                    }
                    if let transportLabel { Text(transportLabel) }
                    Button("Проверить прямое соединение", systemImage: "network") {
                        direct.checkNow(contact.fingerprint)
                    }
                    .disabled(!connected || linkPhase != nil)
                }
                TextField("Имя контакта", text: Binding(get: { contact.alias ?? contact.name }, set: {
                    if $0.utf16.count <= 32 { contact.alias = $0 }
                }))
                LabeledContent("Имя в приглашении", value: contact.name)
                Section("Уведомления") {
                    Toggle("Уведомления от контакта", isOn: Binding(
                        get: { contact.notificationsMuted != true },
                        set: { enabled in
                            contact.notificationsMuted = !enabled
                            perform { try context.save() }
                        }
                    ))
                    Toggle("Звук уведомлений", isOn: Binding(
                        get: { contact.notificationSoundMuted != true },
                        set: { enabled in
                            contact.notificationSoundMuted = !enabled
                            perform { try context.save() }
                        }
                    ))
                    .disabled(contact.notificationsMuted == true)
                }
                Section("Отпечаток ключа") {
                    Text(contact.fingerprint).textSelection(.enabled).font(.footnote.monospaced())
                    Button("Скопировать отпечаток ключа") { UIPasteboard.general.string = contact.fingerprint }
                }
                Section {
                    Button("Удалить контакт", systemImage: "trash", role: .destructive) {
                        removeAfterClosingContact = true
                        showContact = false
                    }
                }
            }
            .task(id: contact.invitation) {
                guard contact.mutualInvitationConfirmed != true else { return }
                let raw = contact.invitation
                let own = cloud.identityID ?? ""
                do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
                let available = await Task.detached(priority: .utility) { () -> Int? in
                    guard let invite = try? Invitation.parse(raw, own: own), invite.isCloud else { return nil }
                    return invite.version
                }.value
                if !Task.isCancelled { invitationVersion = available }
            }
            .navigationTitle("Контакт")
            .toolbar { ToolbarItem(placement: .confirmationAction) {
                Button("Готово") { perform { try context.save() }; showContact = false }
            } }
        }
    }

    private func forwardSheet(_ line: ChatLine) -> some View {
        NavigationStack {
            List {
                if line.attachment == nil {
                    Button("Сохранённое") {
                        context.insert(SavedMessage(line.text))
                        perform { try context.save() }
                        forwarding = nil
                    }
                }
                ForEach(contacts) { destination in
                    Button(destination.displayName) {
                        Task {
                            do {
                                guard let invite = try? Invitation.parse(destination.invitation, own: ""), invite.isCloud
                                else { throw ImportError.transport }
                                var outgoing: OutgoingFile?
                                if let ref = line.attachment {
                                    guard let data = try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: ref) else { throw MediaError.unavailable }
                                    outgoing = OutgoingFile(name: ref.name, mime: ref.mime, bytes: data)
                                }
                                try cloud.queue(text: line.text, for: invite, forwarded: true, file: outgoing)
                                forwarding = nil
                            } catch { self.error = error.localizedDescription }
                        }
                    }.disabled(!connected)
                }
            }
            .navigationTitle("Переслать")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { forwarding = nil } } }
        }
    }

    private func reactionSheet(_ line: ChatLine) -> some View {
        NavigationStack {
            ScrollView {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 46))], spacing: 8) {
                    ForEach(ChatEvent.reactions, id: \.self) { emoji in
                        Button {
                            perform {
                                if albumReactionIDs.isEmpty { try cloud.mutate(line, kind: "REACTION", text: emoji) }
                                else {
                                    guard let own = cloud.identityID else { throw ImportError.invalid }
                                    try cloud.localChange { try $0.reactToAlbum(albumReactionIDs, own: own, emoji: emoji) }
                                }
                            }
                            reacting = nil
                        } label: {
                            ReactionChoice(emoji: emoji)
                                .background(colors.raised, in: RoundedRectangle(cornerRadius: 13))
                        }.buttonStyle(.plain)
                    }
                }.padding(16)
            }
            .background(OceanBackground())
            .navigationTitle("Реакции")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { reacting = nil } } }
        }
        .presentationDetents([.medium, .large])
    }

    private func pickPhotos() async {
        let selection = photos
        guard !selection.isEmpty else { return }
        preparingAttachment = true
        defer { if photos == selection { preparingAttachment = false } }
        do {
            let loaded = try await AlbumDraftPreview.load(selection)
            guard !Task.isCancelled, photos == selection else { return }
            radiogram = false
            draftFiles = loaded
        } catch is CancellationError {} catch {
            self.error = error.localizedDescription
        }
    }

    private func convertCircle(_ url: URL, sendImmediately: Bool = false) {
        convertingMovie = true
        Task {
            defer {
                try? FileManager.default.removeItem(at: url.deletingLastPathComponent())
                convertingMovie = false
            }
            do {
                file = try await MediaFile.circle(from: url)
                radiogram = false
                if sendImmediately { send(peer) }
            } catch { self.error = error.localizedDescription }
        }
    }

    private func preview(_ line: ChatLine) async throws {
        guard let ref = line.attachment,
              let bytes = try await cloud.store?.attachmentForPreview(eventID: line.attachmentEventID, reference: ref) else { throw FileProblem.missing }
        try preview(ref, bytes: bytes, sourceID: line.id, outgoing: line.outgoing)
    }

    private func preview(_ ref: ChatEvent.AttachmentReference, bytes: Data,
                         sourceID: String? = nil, outgoing: Bool = false) throws {
        try preview(ref, sourceID: sourceID, outgoing: outgoing) { bytes }
    }

    private func preview(_ ref: ChatEvent.AttachmentReference, sourceID: String?, outgoing: Bool,
                         load: () throws -> Data?) throws {
        if ref.isGIF, let bytes = try load(), GIFLibrary.valid(bytes) {
            gifPreview = bytes
            return
        }
        let opened = try MediaPreviewCache.materialize(ref, load: load)
        if ref.mime.hasPrefix("video/") {
            composerFocused = false
            closeCircle()
            video?.player.pause()
            video = ChatVideo(file: opened, sourceID: sourceID, outgoing: outgoing)
        } else {
            documentPreview = opened
        }
    }

    private func playbackQueue() async -> [VoicePlayback.Item] {
        let peer = contact.fingerprint
        guard let store = cloud.store else { return [] }
        var before = Int64.max
        var entries: [VoicePlayback.Item] = []
        while !Task.isCancelled {
            guard let page = try? store.page(peer: peer, before: before, count: 100),
                  let last = page.last else { break }
            let audio = page.compactMap { line -> VoicePlayback.Item? in
                guard !line.deleted, let attachment = line.attachment, attachment.mime.hasPrefix("audio/") else { return nil }
                let id = line.attachmentEventID
                let isVoiceMessage = attachment.mime == "audio/x-submarine-voice"
                let title = isVoiceMessage ? "Голосовое сообщение" : attachment.name
                return VoicePlayback.Item(id: id, title: title, isVoiceMessage: isVoiceMessage, load: { [weak store] in try await store?.attachmentForPreview(eventID: id, reference: attachment) })
            }
            entries.append(contentsOf: audio)
            if page.count < 100 { break }
            before = last.ordinal
            await Task.yield()
        }
        return entries.reversed()
    }

    private func reload(keepingPosition: Bool = true, sending: Bool = false) {
        guard let store = cloud.store else { return }
        let previous = lines.first
        let followsIncoming = revealedSearchHit == nil && !circleScrollInProgress && (followingEnd || atExactChatEnd)
        perform {
            var newest = try store.page(peer: contact.fingerprint, before: historyBefore, count: pageLimit + 1)
            if keepingPosition, let current = previous, let incoming = newest.first, historyBefore == .max,
               !followsIncoming, !incoming.outgoing, incoming.id != current.id, incoming.ordinal > current.ordinal {
                historyBefore = current.ordinal + 1
                waitingForLatest = true
                newest = try store.page(peer: contact.fingerprint, before: historyBefore, count: pageLimit + 1)
            }
            unreadTargets = saved ? [] : try store.unreadTargets(peer: contact.fingerprint)
            let pending = saved ? [] : try store.unseenReactionTargets(peer: contact.fingerprint)
            if reactionTargets != pending { reactionTargets = pending }
            hasOlder = newest.count > pageLimit
            let updated = Array(newest.prefix(pageLimit))
            if lines != updated {
                if (sending || (keepingPosition && didLoadHistory)), historyBefore == .max,
                   let latest = updated.first, previous.map({ latest.ordinal > $0.ordinal }) ?? true {
                    arrivals.record(updated.map(\.id), after: previous?.id)
                }
                lines = updated
            }
            if keepingPosition, pendingBookmark == nil, revealedSearchHit == nil, historyBefore == .max,
               let latest = updated.first, previous.map({ latest.id != $0.id && latest.ordinal > $0.ordinal }) ?? true,
               latest.outgoing || followsIncoming {
                followEnd(animated: previous != nil, verifyAfterLayout: previous != nil && atExactChatEnd)
            }
            didLoadHistory = true
            let updatedPins = try store.pinned(peer: contact.fingerprint)
            let updatedFavorites = try store.favorites(peer: contact.fingerprint)
            if pinned != updatedPins { pinned = updatedPins }
            if favorites != updatedFavorites { favorites = updatedFavorites }
        }
    }

    private func appendOlder(_ older: [ChatLine]) {
        hasOlder = older.count > 50
        lines += older.prefix(50)
        pageLimit = max(pageLimit, lines.count)
    }

    private func perform(_ action: () throws -> Void) {
        do { try action() } catch { self.error = error.localizedDescription }
    }
}

private struct AttachmentVideoPreviewLayout: Layout {
    let maxHeight: CGFloat
    let aspect: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = min(maxHeight * aspect, 248, proposal.width ?? 248)
        return CGSize(width: width, height: width / aspect)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, anchor: .topLeading, proposal: .init(bounds.size))
    }
}

struct AttachmentTile: View {
    private var colors = OceanColors()
    let reference: ChatEvent.AttachmentReference
    let thumbnailHeight: CGFloat?
    var revision = 0
    let imageOnly: Bool
    @Environment(\.conversationMediaViewport) private var viewport
    @State private var visible = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.preparesConversationMedia) private var preparesMedia
    let load: () async throws -> Data?
    @State private var thumbnail: UIImage?
    @State private var reservedAspect: CGFloat?
    @State private var unavailable = false

    init(reference: ChatEvent.AttachmentReference, thumbnailHeight: CGFloat? = nil, revision: Int = 0, imageOnly: Bool = false,
         load: @escaping () async throws -> Data?) {
        self.reference = reference
        self.thumbnailHeight = thumbnailHeight
        _reservedAspect = State(initialValue: PreviewDimensions.aspect(for: reference))
        self.revision = revision
        self.imageOnly = imageOnly
        self.load = load
    }

    var body: some View {
        Group {
            if reference.mime.hasPrefix("video/"), !reference.isVideoCircle {
                videoPreview
            } else {
                filePreview
            }
        }
        .onChange(of: reference.sha256) {
            thumbnail = nil
            reservedAspect = PreviewDimensions.aspect(for: reference)
            unavailable = false
        }
        .onConversationMediaVisibility(0.35) { visible = $0 }
    }

    private var prepareVisibleMedia: Bool { preparesMedia && (viewport == nil || visible) }

    private var videoPreview: some View {
        AttachmentVideoPreviewLayout(maxHeight: thumbnailHeight ?? 210, aspect: reservedAspect ?? 1) {
            GeometryReader { geometry in
                ZStack {
                    colors.avatarSurface
                    if let thumbnail {
                        Image(uiImage: thumbnail).resizable().scaledToFit()
                            .frame(width: geometry.size.width, height: geometry.size.height)
                            .transition(.opacity).accessibilityHidden(true)
                    }
                    if unavailable {
                        Text("Не удалось загрузить. Нажмите повторно")
                            .font(.caption2).multilineTextAlignment(.center).foregroundStyle(colors.secondary)
                            .padding(8).frame(maxHeight: .infinity, alignment: .bottom)
                    }
                    Image(systemName: "play.fill").font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(.white).frame(width: 44, height: 44)
                        .background(.black.opacity(0.50), in: Circle())
                        .overlay { Circle().strokeBorder(.white.opacity(0.65)) }
                }
                .clipShape(RoundedRectangle(cornerRadius: 15))
            }
        }
        .accessibilityLabel("Открыть видео")
        .task(id: "\(prepareVisibleMedia):\(reference.sha256):\(revision)") {
            guard prepareVisibleMedia, thumbnail == nil else { return }
            if let url = MediaPreviewCache.cachedAttachmentURL(reference), let cached = ChatVideoPlayer.cachedPoster(url) {
                showVideoPoster(cached)
                return
            }
            let file: OpenedAttachment
            do {
                file = try await MediaPreviewCache.materializePreview(reference, load: load)
                unavailable = false
            } catch {
                if !Task.isCancelled { unavailable = true }
                return
            }
            defer { withExtendedLifetime(file) {} }
            guard let image = await ChatVideoPlayer.preparePoster(file.url), !Task.isCancelled else { return }
            showVideoPoster(image)
        }
    }

    private func showVideoPoster(_ image: UIImage) {
        PreviewDimensions.store(image, for: reference)
        let aspect = PreviewDimensions.aspect(for: reference)
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) {
            reservedAspect = aspect
            thumbnail = image
        }
    }

    private var filePreview: some View {
        VStack(alignment: .leading, spacing: 7) {
            if reference.isAlbumPhoto {
                AttachmentVideoPreviewLayout(maxHeight: thumbnailHeight ?? 220, aspect: reservedAspect ?? 1) {
                    ZStack {
                        colors.avatarSurface
                        if let thumbnail { Image(uiImage: thumbnail).resizable().scaledToFit().transition(.opacity) }
                        else { Image(systemName: "photo").foregroundStyle(colors.secondary) }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .accessibilityLabel("Фото")
                }
            }
            if !imageOnly { fileDetails }
            if unavailable {
                Text("Не удалось загрузить. Нажмите повторно")
                    .font(.caption2).foregroundStyle(colors.secondary)
            }
        }
        .task(id: "\(prepareVisibleMedia):\(reference.sha256):\(revision)") {
            guard prepareVisibleMedia, thumbnail == nil, reference.mime.hasPrefix("image/") else { return }
            let data: Data
            do {
                guard let loaded = try await load(), !Task.isCancelled else { return }
                data = loaded
                unavailable = false
            } catch {
                if !Task.isCancelled { unavailable = true }
                return
            }
            let image = await ConversationImageThumbnail.decode(data, maximumSize: 700)
            if let image, !Task.isCancelled {
                PreviewDimensions.store(image, for: reference)
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.2)) {
                    reservedAspect = PreviewDimensions.aspect(for: reference)
                    thumbnail = image
                }
            }
        }
    }

    private var fileDetails: some View {
        HStack(spacing: 8) {
            Image(systemName: reference.mime.hasPrefix("image/") ? "photo" : reference.mime.hasPrefix("video/") ? "play.circle" : "doc")
            VStack(alignment: .leading, spacing: 2) {
                Text(reference.name).lineLimit(2)
                Text(ByteCountFormatter.string(fromByteCount: Int64(reference.size), countStyle: .file))
                    .font(.caption2).foregroundStyle(colors.secondary)
            }
        }
        .font(colors.font(.caption, weight: .semibold))
        .padding(6)
    }
}

struct AlbumPreviewPhoto: Identifiable {
    let id: String
    let reference: ChatEvent.AttachmentReference
    let state: () throws -> (Bool, Bool)
    let heart: () throws -> Void
    let bookmark: (() throws -> Void)?
    let load: () async throws -> Data?
}

struct AlbumPreview: Identifiable {
    let id = UUID()
    let photos: [AlbumPreviewPhoto]
    let selected: String
}

struct AlbumViewer: View {
    let album: AlbumPreview
    @ObservedObject var cloud: CloudSession
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dismiss) private var dismiss
    @State private var selected: String
    @State private var sharing: OpenedAttachment?
    @State private var sharingBusy = false
    @State private var issue = ""

    init(album: AlbumPreview, cloud: CloudSession) { self.cloud = cloud; self.album = album; _selected = State(initialValue: album.selected) }

    var body: some View {
        ZStack(alignment: .top) {
            Color.black.ignoresSafeArea()
            TabView(selection: $selected) {
                ForEach(album.photos) { photo in
                    AlbumViewerPage(photo: photo) { offset in
                        guard selected == photo.id else { return }
                        move(by: offset)
                    }.tag(photo.id)
                }
            }.tabViewStyle(.page(indexDisplayMode: .never))
            HStack {
                Button("Закрыть", systemImage: "xmark.circle.fill") { dismiss() }
                    .labelStyle(.iconOnly).font(.title2)
                Spacer()
                HStack(spacing: 16) {
                    Button("Предыдущее фото", systemImage: "chevron.left") { move(by: -1) }
                        .labelStyle(.iconOnly).disabled(index == 0)
                    Text("\(index + 1) / \(album.photos.count)")
                        .font(.subheadline.monospacedDigit())
                    Button("Следующее фото", systemImage: "chevron.right") { move(by: 1) }
                        .labelStyle(.iconOnly).disabled(index + 1 >= album.photos.count)
                }
                Spacer()
                let photo = album.photos[index]
                let flags = (try? photo.state()) ?? (false, false)
                if let bookmark = photo.bookmark {
                    Button("Избранное", systemImage: flags.1 ? "bookmark.fill" : "bookmark") {
                        do { try bookmark() } catch { issue = error.localizedDescription }
                    }.labelStyle(.iconOnly)
                }
                Button("Сердце", systemImage: flags.0 ? "heart.fill" : "heart") {
                    do { try photo.heart() } catch { issue = error.localizedDescription }
                }
                .labelStyle(.iconOnly).foregroundStyle(flags.0 ? Color.red : Color.white)
                .symbolEffect(.bounce, value: !reduceMotion && flags.0)
                Button("Поделиться фото", systemImage: "square.and.arrow.up") {
                    guard let photo = album.photos.first(where: { $0.id == selected }) else { return }
                    sharingBusy = true
                    Task {
                        defer { sharingBusy = false }
                        do { sharing = try await MediaPreviewCache.materializePreview(photo.reference, load: photo.load) }
                        catch { issue = error.localizedDescription }
                    }
                }.labelStyle(.iconOnly).font(.title2).disabled(sharingBusy)
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 22).padding(.vertical, 12)
            .background(.black.opacity(0.65))
        }
        .preferredColorScheme(.dark)
        .sheet(item: $sharing) { AttachmentShareSheet(file: $0) }
        .alert("Фотография", isPresented: Binding(get: { !issue.isEmpty }, set: { if !$0 { issue = "" } })) {
            Button("Закрыть", role: .cancel) { issue = "" }
        } message: { Text(issue) }
    }

    private var index: Int { album.photos.firstIndex { $0.id == selected } ?? 0 }

    private func move(by offset: Int) {
        let next = index + offset
        guard album.photos.indices.contains(next) else { return }
        withAnimation(.easeInOut(duration: 0.22)) { selected = album.photos[next].id }
    }
}

private struct AlbumViewerPage: View {
    let photo: AlbumPreviewPhoto
    let swipe: (Int) -> Void
    @State private var image: UIImage?
    @State private var failed = false
    @State private var retry = 0

    var body: some View {
        ZStack {
            Color.black
            if let image { AlbumZoomPhoto(image: image, swipe: swipe).transition(.opacity) }
            else if failed {
                Button("Повторить загрузку", systemImage: "arrow.clockwise") { retry += 1 }
                    .foregroundStyle(.white)
            } else { ProgressView().tint(.white) }
        }
        .task(id: retry) {
            guard image == nil else { return }
            failed = false
            guard let data = try? await photo.load(),
                  let decoded = await ConversationImageThumbnail.decode(data, maximumSize: 2800),
                  !Task.isCancelled else {
                if !Task.isCancelled { failed = true }
                return
            }
            withAnimation(.easeOut(duration: 0.18)) { image = decoded }
        }
    }
}

private struct AlbumZoomPhoto: UIViewRepresentable {
    let image: UIImage
    let swipe: (Int) -> Void

    final class Coordinator: NSObject, UIScrollViewDelegate {
        let imageView = UIImageView()
        var swipe: (Int) -> Void
        init(swipe: @escaping (Int) -> Void) { self.swipe = swipe }

        @objc func didSwipe(_ recognizer: UISwipeGestureRecognizer) {
            guard let scroll = recognizer.view as? UIScrollView, scroll.zoomScale <= 1.01 else { return }
            swipe(recognizer.direction == .left ? 1 : -1)
        }
        func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }
        func scrollViewDidZoom(_ scrollView: UIScrollView) {
            scrollView.panGestureRecognizer.isEnabled = scrollView.zoomScale > 1.01
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(swipe: swipe) }

    func makeUIView(context: Context) -> UIScrollView {
        let scroll = UIScrollView()
        scroll.backgroundColor = .black
        scroll.minimumZoomScale = 1
        scroll.maximumZoomScale = 4
        scroll.showsVerticalScrollIndicator = false
        scroll.showsHorizontalScrollIndicator = false
        scroll.delegate = context.coordinator
        scroll.panGestureRecognizer.isEnabled = false
        for direction in [UISwipeGestureRecognizer.Direction.left, .right] {
            let recognizer = UISwipeGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.didSwipe(_:)))
            recognizer.direction = direction
            recognizer.numberOfTouchesRequired = 1
            scroll.addGestureRecognizer(recognizer)
        }
        scroll.contentInsetAdjustmentBehavior = .never
        let imageView = context.coordinator.imageView
        imageView.image = image
        imageView.contentMode = .scaleAspectFit
        imageView.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(imageView)
        NSLayoutConstraint.activate([
            imageView.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor),
            imageView.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor),
            imageView.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor),
            imageView.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor),
            imageView.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor),
            imageView.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor)
        ])
        return scroll
    }
    func updateUIView(_ scroll: UIScrollView, context: Context) {
        context.coordinator.imageView.image = image
        context.coordinator.swipe = swipe
    }
}

private struct AlbumTileBounds: PreferenceKey {
    static var defaultValue: [String: CGRect] = [:]
    static func reduce(value: inout [String: CGRect], nextValue: () -> [String: CGRect]) {
        value.merge(nextValue(), uniquingKeysWith: { _, next in next })
    }
}

func albumDeliveryStage(_ stages: [DeliveryStage]) -> DeliveryStage {
    DeliveryStage.allCases.first { stages.contains($0) } ?? .queued
}

private struct CompactAlbumLayout: Layout {
    var plans: [AlbumPlan]? = nil
    private func plannedFrames(_ views: Subviews, width: CGFloat) -> [CGRect]? {
        guard let plans, let first = plans.first else {
            guard (2...10).contains(views.count) else { return nil }
            let ratios = views.map { view in
                let size = view.sizeThatFits(.init(width: 100, height: nil))
                guard size.height > 0 else { return 100 }
                return Int(min(300, max(30, (size.width / size.height * 100).rounded())))
            }
            return AlbumPlan.slots(ratios, width: width, gap: 6)
        }
        let frames = AlbumPlan.slots(first.ratios, width: width, gap: 6)
        guard !frames.isEmpty else { return nil }
        let used = Set(plans.map(\.position))
        return plans.map { frames[$0.position] } + frames.indices.filter { !used.contains($0) }.map { frames[$0] }
    }
    private func positions(_ views: Subviews, width: CGFloat) -> ([CGPoint], CGFloat) {
        let cell = max(0, (width - 7) / 2)
        var heights: [CGFloat] = [0, 0]
        let points = views.map { view in
            let column = heights[0] <= heights[1] ? 0 : 1
            let point = CGPoint(x: CGFloat(column) * (cell + 7), y: heights[column])
            heights[column] += view.sizeThatFits(.init(width: cell, height: nil)).height + 6
            return point
        }
        return (points, max(0, max(heights[0], heights[1]) - 6))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 272
        if let frames = plannedFrames(subviews, width: width) {
            return CGSize(width: width, height: frames.map(\.maxY).max() ?? 0)
        }
        return CGSize(width: width, height: positions(subviews, width: width).1)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        if let frames = plannedFrames(subviews, width: bounds.width), frames.count == subviews.count {
            for (index, view) in subviews.enumerated() {
                let rect = frames[index]
                view.place(at: CGPoint(x: bounds.minX + rect.minX, y: bounds.minY + rect.minY),
                           anchor: .topLeading, proposal: .init(rect.size))
            }
            return
        }
        let points = positions(subviews, width: bounds.width).0
        for (index, view) in subviews.enumerated() {
            view.place(at: CGPoint(x: bounds.minX + points[index].x, y: bounds.minY + points[index].y),
                       anchor: .topLeading, proposal: .init(width: max(0, (bounds.width - 7) / 2), height: nil))
        }
    }
}

struct ConversationPhotoAlbum<Message: Identifiable, Header: View, Tile: View, Caption: View, Reactions: View, Footer: View>: View where Message.ID == String {
    let id: String
    let items: [Message]
    let outgoing: Bool
    let date: Date
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ScaledMetric(relativeTo: .caption) private var reactionSize = 15.0
    @ViewBuilder let reactions: () -> Reactions
    let selectReaction: () -> Void
    let plans: [AlbumPlan]?
    @ViewBuilder let footer: () -> Footer
    let canReply: Bool
    let isDeleted: (Message) -> Bool
    let reply: (Message) -> Void
    @ViewBuilder let header: () -> Header
    @ViewBuilder let tile: (Message) -> Tile
    @ViewBuilder let caption: () -> Caption
    @State private var bounds: [String: CGRect] = [:]
    @State private var reactionBounds: [CGRect] = []
    @GestureState(resetTransaction: Transaction(animation: .easeOut(duration: 0.17))) private var displacement: CGFloat = 0
    private var colors = OceanColors()

    init(id: String, items: [Message], outgoing: Bool, date: Date, plans: [AlbumPlan]? = nil, selectReaction: @escaping () -> Void,
         @ViewBuilder reactions: @escaping () -> Reactions, @ViewBuilder footer: @escaping () -> Footer, canReply: Bool,
         isDeleted: @escaping (Message) -> Bool, reply: @escaping (Message) -> Void,
         @ViewBuilder header: @escaping () -> Header, @ViewBuilder tile: @escaping (Message) -> Tile,
         @ViewBuilder caption: @escaping () -> Caption) {
        self.id = id
        self.items = items
        self.outgoing = outgoing
        self.date = date
        self.reactions = reactions
        self.plans = plans
        self.selectReaction = selectReaction
        self.footer = footer
        self.canReply = canReply
        self.isDeleted = isDeleted
        self.reply = reply
        self.header = header
        self.tile = tile
        self.caption = caption
    }

    var body: some View {
        HStack {
            if outgoing { MessageActionSpace(minimumWidth: 40) { if canReply { selectReaction() } } }
            VStack(alignment: .leading, spacing: 6) {
                header()
                Label("Фото · \(plans?.first?.ratios.count ?? items.count)", systemImage: "photo.on.rectangle.angled")
                    .font(.caption).foregroundStyle(colors.secondary)
                CompactAlbumLayout(plans: plans) {
                    ForEach(items) { item in
                        tile(item).frame(maxWidth: .infinity, maxHeight: plans == nil ? nil : .infinity)
                            .background {
                                GeometryReader { proxy in
                                    Color.clear.preference(key: AlbumTileBounds.self,
                                        value: [item.id: proxy.frame(in: .named(id))])
                                }
                            }
                    }
                    if let plans, let first = plans.first {
                        let used = Set(plans.map(\.position))
                        ForEach(first.ratios.indices.filter { !used.contains($0) }, id: \.self) { _ in
                            RoundedRectangle(cornerRadius: 13).fill(colors.avatarSurface)
                                .overlay { ProgressView().tint(colors.accent) }
                                .accessibilityLabel("Получаем фото")
                        }
                    }
                }
                .animation(.easeInOut(duration: 0.24), value: items.map(\.id))
                caption()
                HStack(spacing: 6) {
                    reactions()
                        .frame(maxWidth: .infinity, alignment: .leading)
                    HStack(spacing: 4) {
                        footer()
                        Text(date, style: .time).lineLimit(1)
                    }
                    .font(.caption2).foregroundStyle(colors.secondary)
                    .fixedSize(horizontal: true, vertical: false)
                    .layoutPriority(1)
                }
                // Reserve the same footer height when only the photo overlays change size.
                .frame(minHeight: reactionSize * 1.2 + 10)
            }
            .padding(9).frame(maxWidth: 290)

            .contentShape(Rectangle())
            .onTapGesture { if canReply { selectReaction() } }
            .oceanGlass(in: RoundedRectangle(cornerRadius: 19), tint: outgoing ? colors.outgoing : colors.surface, role: .bubble)
            .modifier(PetRowTracker(id: id))
            .contentShape(RoundedRectangle(cornerRadius: 19))
            .coordinateSpace(name: id)
            .coordinateSpace(name: "replySwipe")
            .onPreferenceChange(ReplyReactionBounds.self) { reactionBounds = $0 }
            .onPreferenceChange(AlbumTileBounds.self) { bounds = $0 }
            .offset(x: displacement)
            .simultaneousGesture(DragGesture(minimumDistance: 16, coordinateSpace: .named(id))
                .updating($displacement) { value, offset, _ in
                    guard canReply, !reactionBounds.contains(where: { $0.contains(value.startLocation) }) else { return }
                    let distance = outgoing ? -value.translation.width : value.translation.width
                    guard distance > abs(value.translation.height) * 1.5 else { return }
                    offset = (outgoing ? -1 : 1) * min(72, distance)
                }
                .onEnded { value in
                    let distance = outgoing ? -value.translation.width : value.translation.width
                    guard canReply, !reactionBounds.contains(where: { $0.contains(value.startLocation) }), distance >= 28, distance > abs(value.translation.height) * 1.5 else { return }
                    let target = items.first { !isDeleted($0) && bounds[$0.id]?.contains(value.startLocation) == true }
                        ?? items.first { !isDeleted($0) }
                    if let target { reply(target) }
                }, including: canReply ? .all : .none)
            if !outgoing { MessageActionSpace(minimumWidth: 40) { if canReply { selectReaction() } } }
        }
    }
}

private struct AlbumTileSizing: ViewModifier {
    let planned: Bool
    let aspect: CGFloat

    @ViewBuilder func body(content: Content) -> some View {
        if planned { content }
        else { content.aspectRatio(aspect, contentMode: .fit) }
    }
}

struct AlbumPhotoTile: View {
    @Environment(\.preparesConversationMedia) private var preparesMedia
    let reference: ChatEvent.AttachmentReference
    let revision: Int
    let load: () async throws -> Data?
    @State private var image: UIImage?
    @State private var attemptedRevision: Int?
    @State private var reservedAspect: CGFloat
    private var colors = OceanColors()
    let planned: Bool

    init(reference: ChatEvent.AttachmentReference, revision: Int, planned: Bool = false, load: @escaping () async throws -> Data?) {
        self.reference = reference
        self.revision = revision
        self.planned = planned
        self.load = load
        _reservedAspect = State(initialValue: PreviewDimensions.aspect(for: reference) ?? 1)
    }

    var body: some View {
        GeometryReader { proxy in
            ZStack {
                colors.avatarSurface
                if let image {
                    Image(uiImage: image).resizable().scaledToFill()
                        .frame(width: proxy.size.width, height: proxy.size.height)
                        .transition(.opacity)
                } else { Image(systemName: "photo").foregroundStyle(colors.secondary) }
            }
        }
        .modifier(AlbumTileSizing(planned: planned, aspect: reservedAspect))
        .clipShape(RoundedRectangle(cornerRadius: 13))
        // Static thumbnails use the lazy album row's lifetime. This also covers nested
        // layouts where the scroll visibility coordinate space is unavailable.
        .task(id: "\(preparesMedia):\(reference.sha256):\(attemptedRevision == nil ? 0 : revision)") {
            guard preparesMedia, image == nil, attemptedRevision != revision else { return }
            guard let data = try? await load(),
                  let decoded = await ConversationImageThumbnail.decode(data, maximumSize: 400),
                  !Task.isCancelled else {
                if !Task.isCancelled { attemptedRevision = revision }
                return
            }
            PreviewDimensions.store(decoded, for: reference)
            withAnimation(.easeOut(duration: 0.19)) {
                reservedAspect = PreviewDimensions.aspect(for: reference) ?? reservedAspect
                image = decoded
            }
        }
        .onChange(of: reference.sha256) {
            image = nil
            attemptedRevision = nil
            reservedAspect = PreviewDimensions.aspect(for: reference) ?? 1
        }
        .accessibilityLabel("Фото")
    }
}

struct AlbumDraftPreview: View {
    let files: [OutgoingFile]
    let remove: (Int) -> Void
    private var colors = OceanColors()

    init(files: [OutgoingFile], remove: @escaping (Int) -> Void) {
        self.files = files
        self.remove = remove
    }

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 7) {
                ForEach(Array(files.enumerated()), id: \.offset) { index, file in
                    ZStack(alignment: .topTrailing) {
                        DraftAlbumThumbnail(data: file.bytes)
                        Button { remove(index) } label: {
                            Image(systemName: "xmark.circle.fill").font(.title3)
                                .foregroundStyle(.white, .black.opacity(0.65))
                        }.accessibilityLabel("Убрать фото \(index + 1)")
                    }
                }
            }
        }
        .padding(5)
        .oceanGlass(in: RoundedRectangle(cornerRadius: 16), tint: colors.raised)
    }

    static func load(_ selection: [PhotosPickerItem]) async throws -> [OutgoingFile] {
        var result: [OutgoingFile] = []
        for photo in selection {
            try Task.checkCancellation()
            guard let data = try await photo.loadTransferable(type: Data.self), !data.isEmpty,
                  data.count <= ChatEvent.maxAttachment else { throw FileProblem.size }
            let type = photo.supportedContentTypes.first {
                $0.conforms(to: .image) && $0.preferredMIMEType != nil && $0.preferredFilenameExtension != nil
            }
            result.append(.init(name: "Фото." + (type?.preferredFilenameExtension ?? "jpg"),
                                mime: type?.preferredMIMEType ?? "image/jpeg", bytes: data))
        }
        return result
    }
}

private struct DraftAlbumThumbnail: View {
    let data: Data
    @State private var image: UIImage?
    var body: some View {
        ZStack {
            Color.secondary.opacity(0.15)
            if let image { Image(uiImage: image).resizable().scaledToFill() }
            else { Image(systemName: "photo") }
        }
        .frame(width: 76, height: 68)
        .clipShape(RoundedRectangle(cornerRadius: 10))
        .task(id: data) { image = await ConversationImageThumbnail.decode(data, maximumSize: 180) }
    }
}

struct QuoteImagePreview: View {
    let id: String
    let revision: Int
    var reference: ChatEvent.AttachmentReference? = nil
    let load: () async throws -> Data?
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8).fill(.secondary.opacity(0.13))
            if let image {
                Image(uiImage: image).resizable().scaledToFit().transition(.opacity)
            } else {
                Image(systemName: "photo").font(.caption).foregroundStyle(.secondary)
            }
        }
        .frame(width: 42, height: 42)
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .task(id: "\(id):\(revision)") {
            guard image == nil else { return }
            let decoded: UIImage?
            if let reference, reference.mime.hasPrefix("video/") {
                guard let file = try? await MediaPreviewCache.materializePreview(reference, load: load) else { return }
                decoded = await ChatVideoPlayer.preparePoster(file.url, maximumSize: 128)
                withExtendedLifetime(file) {}
            } else {
                guard let data = try? await load() else { return }
                decoded = await ConversationImageThumbnail.decode(data, maximumSize: 128)
            }
            guard let decoded, !Task.isCancelled else { return }
            withAnimation(.easeOut(duration: 0.19)) { image = decoded }
        }
    }
}

enum ConversationImageThumbnail {
    @MainActor
    static func decode(_ data: Data, maximumSize: Int) async -> UIImage? {
        let work = Task.detached(priority: .utility) {
            guard !Task.isCancelled,
                  let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil as CGImage? }
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: maximumSize
            ]
            return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        }
        let image = await withTaskCancellationHandler(operation: { await work.value }, onCancel: { work.cancel() })
        guard let image, !Task.isCancelled else { return nil }
        return UIImage(cgImage: image)
    }
}

struct HistorySearchHit: Identifiable {
    let id: String
    let position: Int64
    let timestamp: Int64
    let text: String
}

extension View {
    func historySearchHighlight(_ highlighted: Bool, tint: Color) -> some View {
        background {
            if highlighted {
                RoundedRectangle(cornerRadius: 16)
                    .fill(tint.opacity(0.20))
                    .overlay { RoundedRectangle(cornerRadius: 16).strokeBorder(tint.opacity(0.68), lineWidth: 1.5) }
                    .padding(.horizontal, -4)
                    .padding(.vertical, -2)
                    .transition(.opacity)
            }
        }
    }
}

struct HistorySearch: View {
    @Environment(\.dismiss) private var dismiss
    let find: (String) async throws -> [HistorySearchHit]
    let select: (HistorySearchHit) -> Void
    @State private var text = ""
    @State private var results: [HistorySearchHit] = []
    @State private var issue = ""

    var body: some View {
        NavigationStack {
            List {
                if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
                ForEach(results) { hit in
                    Button {
                        select(hit)
                        dismiss()
                    } label: {
                        HStack(spacing: 10) {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(hit.text).foregroundStyle(.primary)
                                Text(Date(timeIntervalSince1970: Double(hit.timestamp) / 1000).formatted())
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer(minLength: 0)
                            Image(systemName: "chevron.right").font(.caption)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityHint("Перейти к сообщению")
                }
            }
            .searchable(text: $text, placement: .navigationBarDrawer(displayMode: .always), prompt: "Текст сообщения")
            .navigationTitle("Поиск по истории")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
        .task(id: text) {
            let query = text.trimmingCharacters(in: .whitespacesAndNewlines)
            issue = ""
            guard !query.isEmpty else { results = []; return }
            do {
                try await Task.sleep(for: .milliseconds(200))
                let matches = try await find(query)
                if !Task.isCancelled { results = matches }
            } catch is CancellationError {} catch { issue = error.localizedDescription }
        }
    }
}

private struct HistoryDocument: FileDocument {
    static let readableContentTypes: [UTType] = [.plainText]
    let text: String

    init(text: String) { self.text = text }

    init(configuration: ReadConfiguration) throws {
        text = String(decoding: configuration.file.regularFileContents ?? Data(), as: UTF8.self)
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(text.utf8))
    }
}

extension OutgoingFile {
    static func importFiles(_ urls: [URL]) async throws -> [OutgoingFile] {
        guard (1...10).contains(urls.count) else { throw FileProblem.size }
        return try await Task.detached(priority: .userInitiated) {
            try urls.map { try readFile($0) }
        }.value
    }

    private static func readFile(_ url: URL) throws -> OutgoingFile {
        let active = url.startAccessingSecurityScopedResource()
        defer { if active { url.stopAccessingSecurityScopedResource() } }
        let info = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey, .contentTypeKey])
        guard info.isRegularFile == true, (info.fileSize ?? 0) <= ChatEvent.maxAttachment else { throw FileProblem.size }
        let input = try FileHandle(forReadingFrom: url)
        defer { try? input.close() }
        guard let bytes = try input.read(upToCount: ChatEvent.maxAttachment + 1),
              !bytes.isEmpty, bytes.count <= ChatEvent.maxAttachment else { throw FileProblem.size }
        return OutgoingFile(name: String(decoding: url.lastPathComponent.utf16.prefix(180), as: UTF16.self),
                            mime: info.contentType?.preferredMIMEType ?? "application/octet-stream", bytes: bytes)
    }

}

private enum FileProblem: LocalizedError {
    case size, missing

    var errorDescription: String? {
        switch self {
        case .size: "Выберите файл размером до 20 МБ."
        case .missing: "Файл ещё не получен или повреждён."
        }
    }
}


struct MessageHold: ViewModifier {
    var enabled = true
    let action: () -> Void
    @State private var pressing = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .scaleEffect(enabled && pressing && !reduceMotion ? 1.055 : 1)
            .animation(reduceMotion ? nil : .easeOut(duration: pressing ? 0.36 : 0.16), value: pressing)
            .onLongPressGesture(minimumDuration: 0.38, maximumDistance: 12) {
                guard enabled else { return }
                pressing = false
                action()
            } onPressingChanged: { active in
                pressing = enabled && active
            }
            .onDisappear { pressing = false }
    }
}

struct MessageActionSpace: View {
    @AppStorage("tapMessageMenu") private var tapMessageMenu = true
    let minimumWidth: CGFloat
    let action: () -> Void

    var body: some View {
        Color.clear
            .frame(minWidth: minimumWidth, maxWidth: .infinity, maxHeight: .infinity)
            .layoutPriority(-1)
            .contentShape(Rectangle())
            .onTapGesture { if tapMessageMenu { action() } }
            .onLongPressGesture(minimumDuration: 0.38, maximumDistance: 12, perform: action)
    }
}

struct MessageReplySwipe: ViewModifier {
    let outgoing: Bool
    let enabled: Bool
    let onReply: () -> Void
    @State private var reactionBounds: [CGRect] = []
    @GestureState(resetTransaction: Transaction(animation: .easeOut(duration: 0.17))) private var displacement: CGFloat = 0

    func body(content: Content) -> some View {
        content
            .coordinateSpace(name: "replySwipe")
            .onPreferenceChange(ReplyReactionBounds.self) { reactionBounds = $0 }
            .offset(x: displacement)
            .simultaneousGesture(DragGesture(minimumDistance: 16, coordinateSpace: .named("replySwipe"))
                .updating($displacement) { value, offset, _ in
                    guard enabled, !reactionBounds.contains(where: { $0.contains(value.startLocation) }), let translation = validTranslation(value.translation) else { return }
                    offset = (outgoing ? -1 : 1) * min(72, translation)
                }
                .onEnded { value in
                    guard enabled, !reactionBounds.contains(where: { $0.contains(value.startLocation) }), let translation = validTranslation(value.translation), translation >= 28 else { return }
                    onReply()
                }, including: enabled ? .all : .none)
    }

    private func validTranslation(_ translation: CGSize) -> CGFloat? {
        let distance = outgoing ? -translation.width : translation.width
        guard distance > 0, distance > abs(translation.height) * 1.5 else { return nil }
        return distance
    }
}

enum PreviewDimensions {
    private static let key = "historyPreviewDimensions.v1"
    private static let cache = NSCache<NSString, NSNumber>()

    static func aspect(for ref: ChatEvent.AttachmentReference) -> CGFloat? {
        let digest = ref.sha256 as NSString
        if let value = cache.object(forKey: digest) { return CGFloat(value.doubleValue) }
        guard let value = UserDefaults.standard.dictionary(forKey: key)?[ref.sha256] as? NSNumber,
              (0.25...4).contains(value.doubleValue) else { return nil }
        cache.setObject(value, forKey: digest)
        return CGFloat(value.doubleValue)
    }

    static func store(_ image: UIImage, for ref: ChatEvent.AttachmentReference) {
        guard image.size.height > 0 else { return }
        let ratio = min(4, max(0.25, Double(image.size.width / image.size.height)))
        guard ratio.isFinite, aspect(for: ref) != CGFloat(ratio) else { return }
        cache.countLimit = 1024
        cache.setObject(NSNumber(value: ratio), forKey: ref.sha256 as NSString)
        var values = UserDefaults.standard.dictionary(forKey: key) ?? [:]
        if values.count >= 1024, let obsolete = values.keys.first { values.removeValue(forKey: obsolete) }
        values[ref.sha256] = ratio
        UserDefaults.standard.set(values, forKey: key)
    }
}
