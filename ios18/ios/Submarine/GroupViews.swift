import AVFoundation
import AVKit
import PhotosUI
import SwiftData
import SwiftUI
import UniformTypeIdentifiers

struct GroupInvitePicker: View {
    let title: String
    let contacts: [Contact]
    var newGroup = false
    let finish: (String, [String: String]) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var selected = Set<String>()

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                if newGroup {
                    TextField("Название группы", text: $name)
                        .onChange(of: name) { if name.count > 64 { name = String(name.prefix(64)) } }
                }
                Section("Контакты") {
                    ForEach(contacts) { contact in
                        Button {
                            if !selected.insert(contact.fingerprint).inserted { selected.remove(contact.fingerprint) }
                        } label: {
                            HStack {
                                ContactAvatar(contact: contact, size: 32)
                                Text(contact.displayName)
                                Spacer()
                                if selected.contains(contact.fingerprint) { Image(systemName: "checkmark") }
                            }
                        }
                    }
                    if contacts.isEmpty { Text("Нет доступных облачных контактов").foregroundStyle(.secondary) }
                }
            }
            .navigationTitle(title).navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(newGroup ? "Создать" : "Пригласить") {
                        let members = contacts.filter { selected.contains($0.fingerprint) }
                        finish(name, Dictionary(uniqueKeysWithValues: members.map { ($0.fingerprint, $0.displayName) }))
                    }
                    .disabled(newGroup ? name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty : selected.isEmpty)
                }
            }
        }
    }
}

struct BatchForwardPicker: View {
    let count: Int
    let contacts: [Contact]
    let send: (Contact?) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Button("Сохранённое", systemImage: "bookmark") { send(nil) }
                ForEach(contacts) { contact in
                    Button(contact.displayName, systemImage: "person.crop.circle") { send(contact) }
                }
            }
            .navigationTitle("Переслать · \(count)").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
    }
}

struct GroupChatView: View {
    let id: String
    let showsBack: Bool
    let onClose: () -> Void
    @ObservedObject var cloud: CloudSession
    let direct: DirectMessages
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.verticalSizeClass) private var verticalSize
    @Environment(\.modelContext) private var context
    @Query(sort: \Contact.name) private var contacts: [Contact]
    @AppStorage("profileName") private var profileName = ""
    @AppStorage("composerMode") private var composerMode = ComposerMode.voice.rawValue
    @AppStorage("showEmojiButton") private var showEmoji = true
    @AppStorage("showComposerMacros") private var showMacros = false
    @AppStorage("deliveryStyle") private var deliveryStyle = DeliveryStyle.bubbles.rawValue
    @State private var choosingMacros = false
    @State private var composerInput = ComposerInputSize()
    @State private var inputHeight = ComposerInputSize().height
    @AppStorage("showAttachmentButton") private var showAttachment = true
    @AppStorage("openKeyboardOnReply") private var openKeyboardOnReply = true
    @AppStorage("attachmentPlacement") private var attachmentPlacement = AttachmentPlacement.insideInput.rawValue
    @AppStorage("previewHeldVoice") private var previewHeldVoice = true
    @AppStorage("previewHeldCircle") private var previewHeldCircle = true
    @StateObject private var holdVoice = ComposerVoice()
    @State private var holdingVoice = false
    @State private var heldVoiceResult: Result<OutgoingFile, Error>?
    @State private var circleHold: CircleHoldGesture?
    @State private var showDiskRoute = false
    @State private var converting = false
    @FocusState private var composerFocused: Bool
    private var mode: ComposerMode { ComposerMode(rawValue: composerMode) ?? .voice }
    private var showsRadioMode: Bool { mode == .radio && editing == nil }

    @AppStorage("chatWallpaper") private var wallpaper = true
    @AppStorage("chatWallpaperBrightness") private var brightness = WallpaperBrightness.initial
    @State private var group: GroupSnapshot?
    @State private var groupAvatarImage: UIImage?
    @State private var groupWallpaperImage: UIImage?
    @State private var messages: [GroupMessage] = []
    @State private var arrivals = ConversationArrivals()
    @State private var deliveryPackets: [String: [GroupDeliveryPacket]] = [:]
    @ObservedObject private var ygg = YggMessages.shared
    @State private var limit = 50
    @State private var hasOlder = false
    @State private var draft = ""
    @State private var previousDraft: String?
    @AppStorage("showDirectDelivery") private var showDirectDelivery = true
    @AppStorage("showTransportNotices") private var showTransportNotices = false
    @AppStorage("bubbleStyle") private var bubbleStyle = "round"
    @AppStorage("showEachMessageTime") private var showEachTime = true
    @AppStorage("separateReactions") private var separateReactions = true
    @State private var pendingBookmark: ConversationResume.Bookmark?
    @State private var resumeSavedOnExit = false
    @State private var positionBookmark: ConversationResume.Bookmark?
    @State private var editing: GroupMessage?
    @State private var reply: GroupMessage?
    @State private var attachments = false
    @State private var draftFiles: [OutgoingFile] = []
    private var file: OutgoingFile? {
        get { draftFiles.first }
        nonmutating set { draftFiles = newValue.map { [$0] } ?? [] }
    }
    @State private var filesBeforeEdit: [OutgoingFile] = []
    @State private var choosingPhoto = false
    @State private var preparingAttachment = false
    @State private var photos: [PhotosPickerItem] = []
    @State private var emoji = false
    @State private var recordVoice = false
    @State private var recordCircle = false
    @State private var showMembers = false
    @State private var showPublicInvites = false
    @State private var showPins = false
    @State private var showSearch = false
    @State private var selectedSearchHit: HistorySearchHit?
    @State private var revealedSearchHit: HistorySearchHit?
    @State private var confirm: String?
    @State private var error = ""
    @State private var circle: CirclePresentation?
    @State private var circlePreviews = CirclePreviewSelection()
    @State private var circleFocus: CGFloat?
    @State private var circleScrollInProgress = false
    @State private var historyRefreshPending = false
    @State private var timelineCache = ConversationTimelineCache<GroupMessage>()
    @State private var scrollingHistory = false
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
    @State private var readBatch = ConversationReadBatch<String>()
    @State private var checkedIncoming = Set<String>()
    @State private var historyThrough = Int64.max
    @State private var waitingForLatest = false
    @State private var groupScroll = ScrollPosition(idType: String.self)
    @State private var endJump = ConversationEndJump()
    @ObservedObject private var circleVoice = VoicePlayback.shared
    @State private var video: ChatVideo?
    @State private var sharedAttachment: OpenedAttachment?
    @State private var albumPreview: AlbumPreview?
    @State private var albumReactionIDs: [String] = []
    @State private var reaction: GroupMessage?
    @AppStorage("classicMessageMenu") private var classicMessageMenu = false
    @AppStorage("tapMessageMenu") private var tapMessageMenu = true
    @State private var messageMenu: GroupMessage?
    @State private var selected = Set<String>()
    @State private var showBatchForward = false
    @State private var showBatchDelete = false
    @State private var glass = ConversationGlass()
    @Environment(\.conversationBottomInset) private var bottomInset
    @State private var composerAccessoryHeight: CGFloat = 0
    @State private var chatHeaderHeight: CGFloat = 56

    private var holiday = HolidayPreferences()
    private let transportGap: CGFloat = 9
    private let colors = OceanColors()

    private let resumeKey: String

    init(id: String, showsBack: Bool, onClose: @escaping () -> Void, cloud: CloudSession, direct: DirectMessages) {
        self.direct = direct
        self.id = id
        self.showsBack = showsBack
        self.onClose = onClose
        self.cloud = cloud
        let key = (cloud.identityID ?? "local") + "/group/" + id
        resumeKey = key
        var resume = ConversationResume.read(key)
        if let bookmark = resume.bookmark,
           let resolved = try? cloud.store?.resolveGroupBookmark(id, bookmark) { resume.bookmark = resolved }
        _draft = State(initialValue: resume.draft)
        _pendingBookmark = State(initialValue: resume.bookmark)
        _followingEnd = State(initialValue: resume.bookmark == nil)
        _positionBookmark = State(initialValue: resume.bookmark)
        if let bookmark = resume.bookmark {
            _historyThrough = State(initialValue: bookmark.window(padding: 1))
        }
    }

    var body: some View {
        messagePresentation(mediaPresentation(conversationContent.conversationGlass(glass)))
    }

    private var conversationContent: some View {
        VStack(spacing: 0) {
            if let group {
                if group.closed {
                    ContentUnavailableView("Группа закрыта", systemImage: "person.2.slash").padding(.top, chatHeaderHeight)
                } else if group.invited {
                    invitation(group).padding(.top, chatHeaderHeight)
                } else {
                    GeometryReader { viewport in
                        history(layout: ConversationHistoryLayout(viewportHeight: viewport.size.height,
                                                                  headerHeight: chatHeaderHeight,
                                                                  composerHeight: selected.isEmpty ? composerHeight : 0,
                                                                  counterCount: selected.isEmpty ? (unseenOffscreen.isEmpty ? 0 : 1) + (receivedAttachments.isEmpty ? 0 : 1) : 0))
                    }
                }
            } else {
                ProgressView().frame(maxHeight: .infinity)
            }
        }
        .oceanScrollTopShade(depth: max(72, chatHeaderHeight + 14), extendsToScreenTop: true)
        .overlay(alignment: .bottomTrailing) {
            if selected.isEmpty {
                ConversationJumpButtons(showLatest: showsLatestJump, unreadBelow: unreadBelow,
                                        unread: unreadOffscreenCount,
                                        reactions: unseenOffscreen.count, jumpToLatest: { jumpToLatest() }, jumpToReaction: revealReaction, attachments: receivedAttachments.count, jumpToAttachment: revealAttachment, jumpToUnread: revealUnread)
                    .allowsHitTesting(reaction == nil)
                    .padding(.trailing, 14).padding(.bottom, composerHeight + 10)
            }
        }
        .overlay(alignment: .top) {
            Group {
                if selected.isEmpty { header } else { selectionHeader }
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
                } else if selected.isEmpty && showTransportNotices && showDiskRoute {
                    Label("через Яндекс Диск", systemImage: "externaldrive")
                        .font(colors.font(.caption, weight: .medium))
                        .padding(.horizontal, 12).padding(.vertical, 7)
                        .oceanGlass(in: Capsule(), tint: colors.raised, role: .panel)
                        .allowsHitTesting(false)
                        .transition(.opacity)
                }
            }
            .zIndex(1)
        }
        .overlay(alignment: .bottomLeading) {
            if group?.invited == false, selected.isEmpty, video == nil, circle == nil {
                FloatingVoicePlayer().frame(maxWidth: 268)
                    .padding(.leading, 12).padding(.bottom, composerHeight + 8)
            }
        }
        .overlay(alignment: .bottom) {
            if selected.isEmpty, group?.invited == false, group?.closed == false {
                VStack(spacing: 8) {
                    if emoji {
                        EmojiPanel { draft += $0 } chooseGIF: { bytes in
                            file = .init(name: "Анимация.gif", mime: "image/gif", bytes: bytes)
                            composerMode = ComposerMode.voice.rawValue
                            emoji = false
                        } close: { emoji = false }
                        .frame(height: verticalSize == .compact ? 175 : 238)
                        .padding(.horizontal, 10)
                        .transition(reduceMotion ? .opacity : .emojiPanel)
                    }
                    composer
                }
                .offset(y: composerDrop)
            }
        }
        .overlayPreferenceValue(ChatVideoBounds.self) { sources in
            if let video {
                GeometryReader { geometry in
                    let anchor = video.sourceID.flatMap { sources[$0] }.map { geometry[$0] }
                    ChatVideoPlayer(video: video, anchor: anchor, topInset: chatHeaderHeight + transportGap, bottomInset: composerHeight,
                                    forward: video.sourceID.map { line in
                                        {
                                            selected = [line]
                                            showBatchForward = true
                                        }
                                    }, close: { self.video = nil })
                        .id(video.id)
                }
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: composerDrop)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: showsRadioMode)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: emoji)
        .overlay {
            if let circleHold {
                CircleCamera(autoStart: true, hold: circleHold, sendOnRelease: !previewHeldCircle) { url in
                    let sendNow = self.circleHold == .released && !previewHeldCircle
                    self.circleHold = nil
                    if let url { convert(url, sendImmediately: sendNow) }
                }
                .allowsHitTesting(circleHold == .released)
                .accessibilityHidden(circleHold == .holding)
            }
        }
        .modifier(CirclePresentationLayer(presentation: $circle, previews: $circlePreviews,
                                          focus: atChatEnd && !circleScrollInProgress ? nil : circleFocus,
                                          newest: newestCirclePreview, allowPreview: canPreviewCircles,
                                          scrolling: circleScrollInProgress, topInset: chatHeaderHeight,
                                          bottomInset: selected.isEmpty ? composerHeight : 0))
        .task(id: group.map { !$0.invited && !$0.closed }) {
            guard let group, !group.invited, !group.closed else { return }
            showDiskRoute = showTransportNotices
            do { try await Task.sleep(for: .seconds(3.2)) } catch { return }
            withAnimation(.easeOut(duration: 0.18)) { showDiskRoute = false }
        }
        .onChange(of: reply?.id) { _, target in
            guard target != nil, openKeyboardOnReply else { return }
            emoji = false
            composerFocused = true
        }
        .onChange(of: composerFocused) { if composerFocused { emoji = false } }
        .preference(key: PetsHidden.self, value: circle != nil || circleHold != nil)
        .onAppear { resumeSavedOnExit = false }
        .onDisappear {
            if !resumeSavedOnExit { persistResume() }
            holdingVoice = false
            heldVoiceResult = nil
            holdVoice.stop(keep: false) { _ in }
            circleHold = nil
            circle?.player.pause()
            circle = nil
            video?.player.pause()
            video = nil
        }
        .background {
            if let image = groupWallpaperImage {
                GeometryReader { geometry in
                    Image(uiImage: image).resizable().scaledToFill()
                        .frame(width: geometry.size.width, height: geometry.size.height).clipped()
                }
                .ignoresSafeArea(.container)
            }
        }
        .task(id: group?.avatarEvent) {
            let image = await groupDecoration(group?.avatarEvent, maximumSize: 112)
            if !Task.isCancelled { groupAvatarImage = image }
        }
        .task(id: group?.wallpaperEvent) {
            let image = await groupDecoration(group?.wallpaperEvent, maximumSize: 2048)
            if !Task.isCancelled { groupWallpaperImage = image }
        }
        .modifier(OceanScene(wallpaper: wallpaper, brightness: brightness))
        .toolbar(.hidden, for: .navigationBar)
        .task(id: cloud.version) {
            if group != nil {
                do { try await Task.sleep(for: .milliseconds(65)) } catch { return }
            }
            if group != nil, circleScrollInProgress { historyRefreshPending = true; return }
            let firstLoad = group == nil
            load()
            if firstLoad, pendingBookmark == nil {
                if let target = unreadTarget, target.id != messages.last?.id, !atChatEnd { revealUnread() }
                else if followingEnd { endJump.request() }
            }
        }
    }

    private func mediaPresentation<Content: View>(_ content: Content) -> some View {
        content
        .sheet(isPresented: $choosingMacros) {
            ComposerMacrosPicker(account: cloud.account, conversation: .group) { value in
                draft += draft.isEmpty ? value : "\n" + value
                choosingMacros = false
            }
        }
        .fileImporter(isPresented: $attachments, allowedContentTypes: [.item],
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
                    } catch { self.error = error.localizedDescription }
                }
            }
        }
        .photosPicker(isPresented: $choosingPhoto, selection: $photos, maxSelectionCount: editing == nil ? 10 : 1, selectionBehavior: .ordered, matching: .images)
        .task(id: photos) {
            let selection = photos
            guard !selection.isEmpty else { return }
            preparingAttachment = true
            defer { if photos == selection { preparingAttachment = false } }
            do {
                let loaded = try await AlbumDraftPreview.load(selection)
                guard !Task.isCancelled, photos == selection else { return }
                draftFiles = loaded
            } catch is CancellationError {} catch {
                self.error = error.localizedDescription
            }
        }
        .sheet(isPresented: $recordVoice) { VoiceCapture { file = $0 } }
        .sheet(item: $sharedAttachment) { AttachmentShareSheet(file: $0) }
        .fullScreenCover(item: $albumPreview) { AlbumViewer(album: $0, cloud: cloud) }
        .fullScreenCover(isPresented: $recordCircle) {
            CircleCamera(autoStart: false) { url in
                recordCircle = false
                if let url { convert(url) }
            }
        }
    }

    @ViewBuilder private var focusedMenu: some View {
        if !classicMessageMenu, let item = messageMenu {
                FocusedMessageMenu(preview: item.line.text.isEmpty ? (item.line.attachment?.displayName ?? "") : item.line.text,
                                   deleted: item.deleted, selected: item.reactions[cloud.identityID ?? ""] ?? [],
                                   dismiss: { messageMenu = nil }, react: { emoji in
                    messageMenu = nil
                    action("react", value: emoji, author: item.id)
                }, more: { messageMenu = nil; reaction = item }) {
                    messageActions(item, own: item.line.author == cloud.identityID)
                }
            }
    }

    private func messagePresentation<Content: View>(_ content: Content) -> some View {
        content
        .sheet(isPresented: $showSearch, onDismiss: revealSearchSelection) {
            HistorySearch(find: { query in
                let matches = try await cloud.store?.searchGroup(id, text: query) ?? []
                return matches.map { row in
                    HistorySearchHit(id: row.id, position: row.line.time, timestamp: row.line.time,
                                     text: ChatEvent.radiogramText(row.line.text) ?? row.line.text)
                }
            }, select: { selectedSearchHit = $0 })
        }
        .sheet(isPresented: $showBatchForward) {
            BatchForwardPicker(count: selected.count, contacts: contacts, send: forwardSelected)
        }
        .confirmationDialog("Удалить выбранные сообщения?", isPresented: $showBatchDelete) {
            Button("Удалить у меня", role: .destructive) {
                perform {
                    try cloud.localChange { try $0.hideGroupMessages(id, messages: Array(selected)) }
                    selected.removeAll()
                }
            }
            if messages.filter({ selected.contains($0.id) }).allSatisfy({ $0.line.author == cloud.identityID && !$0.deleted }) {
                Button("Удалить у всех", role: .destructive) {
                    perform {
                        guard let own = cloud.identityID else { throw ImportError.invalid }
                        try cloud.localChange {
                            try $0.deleteOwnGroupMessages(id, messages: Array(selected), own: own, name: profileName)
                        }
                        selected.removeAll()
                    }
                }
            }
            Button("Отмена", role: .cancel) {}
        }
        .sheet(isPresented: $showPublicInvites) {
            PublicGroupManagementView(id: id, cloud: cloud)
        }
        .sheet(isPresented: $showMembers) {
            GroupMembersView(id: id, cloud: cloud) { confirm = $0 }
        }
        .sheet(isPresented: $showPins) {
            NavigationStack {
                List(messages.filter(\.pinned)) { message in
                    Text(message.line.text.isEmpty ? message.line.attachment?.displayName ?? "" : message.line.text)
                }
                .navigationTitle("Закреплённое")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { showPins = false } } }
            }
        }
        .overlay { focusedMenu }
        .animation(.easeInOut(duration: 0.22), value: messageMenu?.id)
        .sheet(item: classicMessageMenu ? $messageMenu : .constant(nil)) { item in
            NavigationStack {
                OceanSettingsForm {
                    if !item.deleted {
                    Section("Реакции") {
                        ScrollView(.horizontal) {
                            HStack {
                                ForEach(ChatEvent.reactions, id: \.self) { mark in
                                    Button {
                                        action("react", value: mark, author: item.id)
                                        messageMenu = nil
                                    } label: { ReactionChoice(emoji: mark) }
                                        .buttonStyle(.plain)
                                }
                            }
                        }
                        .scrollIndicators(.hidden)
                        .horizontalScrollFade()
                    }
                    }
                    Section { messageActions(item, own: item.line.author == cloud.identityID) }
                }
                .navigationTitle("Сообщение")
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { messageMenu = nil } } }
            }.presentationDetents([.medium, .large])
        }
        .sheet(item: $reaction, onDismiss: { albumReactionIDs = [] }) { message in
            ScrollView {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 44))]) {
                    ForEach(ChatEvent.reactions, id: \.self) { emoji in
                        Button {
                            if albumReactionIDs.isEmpty { action("react", value: emoji, author: message.id) }
                            else {
                                perform {
                                    guard let own = cloud.identityID else { throw ImportError.invalid }
                                    try cloud.localChange { try $0.reactToGroupAlbum(id, ids: albumReactionIDs, own: own, name: profileName, emoji: emoji) }
                                }
                            }
                            reaction = nil
                        } label: { ReactionChoice(emoji: emoji) }
                            .font(.title2).frame(width: 44, height: 44)
                    }
                }.padding(16)
            }.presentationDetents([.medium, .large])
        }
        .sheet(isPresented: Binding(get: { confirm != nil }, set: { if !$0 { confirm = nil } })) {
            if let confirm, let group {
                let removing = confirm == "delete"
                TimedDestructiveSheet(title: removing ? "Удалить группу?" : "Покинуть группу?", subject: group.title,
                                      note: removing ? "Группа будет удалена у всех участников." : "Новые сообщения этой группы больше не будут приходить.",
                                      action: removing ? "Удалить группу" : "Покинуть группу",
                                      countdown: removing ? "Удалить через" : "Выйти через", delay: removing ? 15 : 5) {
                    action(confirm)
                    self.confirm = nil
                    if error.isEmpty { onClose() }
                }
            }
        }
        .alert("Submarine", isPresented: Binding(get: { !error.isEmpty }, set: { if !$0 { error = "" } })) {
            Button("Закрыть") { error = "" }
        } message: { Text(error) }
    }

    private func forwardSelected(_ contact: Contact?) {
        Task {
            do {
                let peer = try contact.map { try Invitation.parse($0.invitation, own: cloud.identityID ?? "") }
                var entries: [(String, OutgoingFile?)] = []
                for row in messages where selected.contains(row.id) && !row.deleted {
                    var outgoing: OutgoingFile?
                    if let ref = row.line.attachment {
                        guard let packet = row.packet, let bytes = try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref) else { throw MediaError.unavailable }
                        outgoing = OutgoingFile(name: ref.name, mime: ref.mime, bytes: bytes)
                    }
                    entries.append((row.line.text, outgoing))
                }
                try cloud.forwardBatch(entries, to: peer)
                showBatchForward = false
                selected.removeAll()
            } catch { self.error = error.localizedDescription }
        }
    }

    private var selectionHeader: some View {
        HStack(spacing: 6) {
            headerButton("Снять выделение", symbol: "xmark") { selected.removeAll() }
                .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
            ScrollView(.horizontal) {
                HStack(spacing: 4) {
                    Text("Выбрано \(selected.count)").font(colors.font(.headline)).lineLimit(1)
                    if selected.count == 1, let target = messages.first(where: { selected.contains($0.id) && !$0.deleted }) {
                        headerButton("Ответить", symbol: "arrowshape.turn.up.left") {
                            selected.removeAll()
                            editing = nil
                            reply = target
                        }
                    }
                    headerButton("Переслать выбранное", symbol: "arrowshape.turn.up.right") { showBatchForward = true }
                    headerButton("Удалить выбранное", symbol: "trash") { showBatchDelete = true }
                }
                .padding(.leading, 10)
                .oceanGlass(in: Capsule(), tint: colors.raised, role: .panel)
                .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: selected.count)
            }
            .scrollIndicators(.hidden)
        }
        .padding(.horizontal, 4).padding(.vertical, 2)
    }

    private func toggleSelection(_ id: String) {
        if !selected.insert(id).inserted { selected.remove(id) }
    }

    private var header: some View {
        HStack(spacing: 7) {
            if showsBack {
                headerButton("Назад", symbol: "chevron.left") { persistResume(); resumeSavedOnExit = true; onClose() }
            }
            Button { showMembers = true } label: {
                HStack(spacing: 9) {
                    groupAvatar
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(spacing: 5) {
                            Text(group?.title ?? "Группа").font(colors.font(.subheadline, weight: .semibold)).lineLimit(1)
                            ChatNotificationMark(muted: group?.muted == true, soundMuted: group?.soundMuted == true)
                        }
                        if let group {
                            Text(group.invited ? "Приглашение" : group.status.isEmpty ? "\(group.members.count) участников" : group.status)
                                .font(colors.font(.caption2)).foregroundStyle(colors.secondary).lineLimit(1)
                        }
                    }
                    Spacer(minLength: 0)
                }
                .padding(.leading, 7).padding(.trailing, 10)
                .frame(maxWidth: .infinity, minHeight: 48, maxHeight: 48, alignment: .leading)
                .oceanGlass(in: Capsule(), tint: colors.raised, role: .panel)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Участники и настройки группы")
            .accessibilityValue(contactApplicants.isEmpty ? "" : "Заявок в контакты: \(contactApplicants.count)")
            .overlay(alignment: .topTrailing) {
                if !contactApplicants.isEmpty {
                    Text("\(contactApplicants.count)")
                        .font(.caption2.weight(.bold).monospacedDigit())
                        .foregroundStyle(.white)
                        .padding(.horizontal, 5)
                        .frame(minWidth: 20, minHeight: 20)
                        .background(.red, in: Capsule())
                        .offset(x: 4, y: -3)
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                        .transition(.scale.combined(with: .opacity))
                }
            }
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: contactApplicants.count)
            if showAttachment && attachmentPlacement == AttachmentPlacement.header.rawValue, group?.invited == false {
                attachButton.frame(width: 48, height: 48)
                    .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
            }
            ChatHeaderMenu(title: "Действия с группой") {
                Image(systemName: "ellipsis").foregroundStyle(colors.accent).frame(width: 48, height: 48)
                    .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                    .contentShape(Rectangle())
            } options: {
                ChatHeaderMenuAction("Участники и настройки", systemImage: "person.2") { showMembers = true }
                if let group, group.owner == cloud.identityID, !group.closed, !group.invited {
                    ChatHeaderMenuAction("Ссылка и заявки", systemImage: "link") { showPublicInvites = true }
                }
                ChatHeaderMenuAction("Закреплённое", systemImage: "pin") { showPins = true }
                if group?.invited == false, group?.closed == false {
                    ChatHeaderMenuAction("Поиск по истории", systemImage: "magnifyingglass") { showSearch = true }
                }
                if let group, !group.invited {
                    ChatHeaderMenuAction(group.muted ? "Включить уведомления" : "Выключить уведомления",
                           systemImage: group.muted ? "bell" : "bell.slash") {
                        perform { try cloud.localChange { try $0.configureGroupNotifications(id, muted: !group.muted) } }
                    }
                    ChatHeaderMenuAction(group.owner == cloud.identityID ? "Удалить группу" : "Покинуть группу",
                           systemImage: "rectangle.portrait.and.arrow.right", role: .destructive) {
                        confirm = group.owner == cloud.identityID ? "delete" : "leave"
                    }
                }
            }
        }
        .padding(.horizontal, 8).padding(.bottom, 6)
    }

    private var groupAvatar: some View {
        Group {
            if let avatar = groupAvatarImage {
                Image(uiImage: avatar).resizable().scaledToFill()
            } else { Image(systemName: "person.2.fill").font(.caption).foregroundStyle(colors.accent) }
        }.frame(width: 34, height: 34).background(colors.avatarSurface, in: Circle()).clipShape(Circle())
            .overlay {
                let peers = group?.members.subtracting([cloud.identityID ?? ""]) ?? []
                if !showTransportNotices {
                    GroupConnectionRing(peers: peers, direct: direct, ygg: ygg)
                }
            }
    }

    private func groupDecoration(_ eventID: String?, maximumSize: Int) async -> UIImage? {
        guard let eventID, let data = try? await cloud.store?.attachmentForPreview(eventID: eventID),
              !Task.isCancelled else { return nil }
        return await ConversationImageThumbnail.decode(data, maximumSize: maximumSize)
    }

    private func headerButton(_ title: String, symbol: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).frame(width: 48, height: 48)
                .oceanGlass(in: Circle(), tint: colors.raised, role: .control)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }

    private func invitationStatus(_ group: GroupSnapshot) -> String {
        switch group.publicApplication?.state {
        case "unsent": return "Заявка в очереди на отправку"
        case "approved": return "Заявка одобрена. Ожидаем данные группы"
        case "declined": return "Владелец отклонил заявку"
        case "closed": return "Ссылка закрыта или заявка уже существует"
        default: return group.requested ? "Ждём подтверждения администратора" : "Приглашает \(group.name(group.owner))"
        }
    }

    private func invitation(_ group: GroupSnapshot) -> some View {
        VStack(spacing: 16) {
            Image(systemName: "person.3.sequence").font(.largeTitle).foregroundStyle(colors.accent)
            Text(group.title).font(colors.font(.title2, weight: .semibold))
            Text(invitationStatus(group))
                .foregroundStyle(colors.secondary)
            if !group.requested {
                VStack(spacing: 12) {
                    Button("Вступить") { action("join") }
                        .buttonStyle(OceanProminentActionStyle())
                    Button("Отклонить", role: .destructive) {
                        action("declineInvite")
                        if error.isEmpty { onClose() }
                    }
                    .buttonStyle(.plain)
                    .font(colors.font(.subheadline, weight: .semibold))
                    .foregroundStyle(colors.foreground)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .background(colors.raised, in: RoundedRectangle(cornerRadius: 12))
                }
                .frame(maxWidth: 260)
                .padding(.top, 8)
            } else { ProgressView() }
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var contactApplicants: [String] {
        group?.pendingContactApplicants ?? []
    }

    private var showsLatestJump: Bool {
        pendingBookmark == nil && (!messages.isEmpty || !contactApplicants.isEmpty)
            && (historyThrough != .max || (!followingEnd && historyCanScroll && !atChatEnd && !historyTailVisible))
    }

    private var offscreenUnread: [ChatJumpTarget] {
        guard !scrollingHistory, pendingBookmark == nil else { return [] }
        return unreadTargets.filter { !rowVisibility.containsForReaction($0.id) }
    }

    private var unreadOffscreenCount: Int { offscreenUnread.count }

    private var unreadBelow: Bool {
        guard let target = offscreenUnread.first else { return false }
        let firstVisible = messages.first { rowVisibility.visible.contains($0.id) }
        return target.position > (firstVisible?.line.time ?? messages.last?.line.time ?? 0)
    }

    private var unseenOffscreen: [ChatJumpTarget] { reactionTargets.filter { !rowVisibility.containsForReaction($0.id) } }

    private var incomingAttachments: [PendingIncomingAttachment] { incomingTransfers.pending[id] ?? [] }
    private var receivedAttachments: [ChatJumpTarget] {
        (incomingTransfers.completed[id] ?? []).filter { !rowVisibility.containsForReaction($0.id) }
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
        incomingTransfers.seen(chat: id, id: target.id)
    }

    private func historyRow(_ line: GroupMessage, mark: HistorySeries.Mark, reactionToken: String?) -> some View {
        let token = line.line.author == cloud.identityID ? reactionToken : (checkedIncoming.contains(line.id) ? nil : line.id)
        return message(line, mark: mark)
            .historySearchHighlight(revealedSearchHit?.id == line.id, tint: colors.accent)
            .conversationRefraction(enabled: line.line.attachment == nil && line.reactions.isEmpty)
            .id(line.id)
            .chatVisibleRead(token: token,
                settled: reaction == nil && messageMenu == nil && !scrollingHistory && selected.isEmpty && circle == nil && video == nil,
                topInset: chatHeaderHeight, bottomInset: selected.isEmpty ? composerHeight : 0,
                observe: { showing in
                    rowVisibility.setVisible(showing, id: line.id, hasPendingReaction: reactionToken != nil || !checkedIncoming.contains(line.id))
                    if showing { incomingTransfers.seen(chat: id, id: line.id) }
                }, mark: {
                    readBatch.add(line.id, id: line.id) { ids in
                        markVisible(ids)
                    }
                })
    }

    private var timelineRows: [AlbumHistoryRow<GroupMessage>] {
        timelineCache.rows(for: messages) {
            AlbumHistoryRow<GroupMessage>.grouped(messages, album: \.albumKey, position: { Int64($0.line.album?.position ?? 0) })
        }
    }

    private func timelineID(_ message: String) -> String {
        timelineRows.first { $0.items.contains { $0.id == message } }?.id ?? message
    }

    private func openAlbum(_ messages: [GroupMessage], at id: String) {
        let photos = messages.compactMap { item -> AlbumPreviewPhoto? in
            guard !item.deleted, let reference = item.line.attachment, let packet = item.packet else { return nil }
            return AlbumPreviewPhoto(id: item.id, reference: reference, state: {
                guard let own = cloud.identityID, let current = try cloud.store?.groupMessage(self.id, item.id) else { return (false, false) }
                return (current.reactions[own]?.contains("❤️") == true, false)
            }, heart: {
                guard let own = cloud.identityID else { throw ImportError.invalid }
                try cloud.localChange { store in try store.reactToGroupAlbum(self.id, ids: [item.id], own: own, name: profileName, emoji: "❤️") }
            }, bookmark: nil) {
                try await cloud.store?.attachmentForPreview(eventID: packet, reference: reference)
            }
        }
        guard photos.contains(where: { $0.id == id }) else { return }
        albumPreview = AlbumPreview(photos: photos, selected: id)
    }

    private func albumMarks(_ marks: [String: Set<String>], ids: [String], tint: Color, separate: Bool, individualPhoto: Bool = false) -> some View {
        let participants = marks.reduce(into: [String: [String]]()) { result, entry in
            let actor = entry.key
            let name = actor == cloud.identityID ? "Вы" : group?.name(actor) ?? String(actor.prefix(8))
            for mark in entry.value { result[mark, default: []].append(name) }
        }
        return HistoryReactions(emoji: marks.values.flatMap { $0 }.sorted(), tint: tint, separate: separate,
                                individualPhoto: individualPhoto, participants: participants, inAlbumFooter: !individualPhoto) { mark in
            perform {
                guard let own = cloud.identityID else { throw ImportError.invalid }
                try cloud.localChange { store in try store.reactToGroupAlbum(id, ids: ids, own: own, name: profileName, emoji: mark) }
            }
        }
    }

    private func albumRow(_ row: AlbumHistoryRow<GroupMessage>, reactionTokens: [String: String]) -> some View {
        let plans = AlbumPlan.visible(row.items.map { $0.line.album?.plan }, cancelled: row.items.first?.cancelledPositions ?? [])
        let first = row.items[0]
        let active = row.items.filter { !$0.deleted }
        let common = AlbumReactions.common(active.map { $0.reactions })
        let tint = first.line.author == cloud.identityID ? colors.outgoing : colors.surface
        let own = first.line.author == cloud.identityID
        return ConversationPhotoAlbum(id: row.id, items: row.items, outgoing: own,
                                      date: Date(timeIntervalSince1970: Double(first.line.time) / 1000),
                                      plans: plans, selectReaction: {
            guard let target = active.first else { return }
            albumReactionIDs = active.map(\.id)
            reaction = target
        }, reactions: {
            albumMarks(common, ids: active.map(\.id), tint: tint, separate: false)
        }, footer: {
            if own {
                if showDirectDelivery { HistoryRouteMarks(routes: row.items.flatMap { groupDeliveryRoutes($0) }) }
                DeliveryMark(stage: albumDeliveryStage(row.items.map { groupDeliveryStage($0) }),
                             style: DeliveryStyle(rawValue: deliveryStyle) ?? .bubbles, showDirect: showDirectDelivery)
            }
        }, canReply: selected.isEmpty && editing == nil,
                                      isDeleted: { $0.deleted }, reply: { reply = $0 }) {
            if !own { Text(first.line.name).font(colors.font(.caption, weight: .semibold)).foregroundStyle(colors.accent) }
            if let quoted = first.reply { Text(quoted.excerpt.isEmpty ? quoted.attachmentName : quoted.excerpt).font(.caption).foregroundStyle(colors.secondary) }
        } tile: { item in
            let token = own ? reactionTokens[item.id] : (checkedIncoming.contains(item.id) ? nil : item.id)
            VStack(alignment: .leading, spacing: 4) {
                if item.deleted { Text("Сообщение удалено").font(.caption).padding(5) }
                else if let ref = item.line.attachment, let packet = item.packet {
                    AlbumPhotoTile(reference: ref, revision: cloud.version, planned: plans != nil) {
                        try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref)
                    }
                    .onTapGesture {
                        if !selected.isEmpty { toggleSelection(item.id) }
                        else { openAlbum(row.items, at: item.id) }
                    }
                    .overlay(alignment: .bottomTrailing) {
                        let individual = item.reactions.reduce(into: [String: Set<String>]()) { result, entry in
                            let remaining = Set(entry.value).subtracting(common[entry.key] ?? [])
                            if !remaining.isEmpty { result[entry.key] = remaining }
                        }
                        if !individual.isEmpty {
                            albumMarks(individual, ids: [item.id], tint: tint, separate: false, individualPhoto: true).padding(5)
                        }
                    }
                    if plans == nil && item.id != first.id && !item.line.text.isEmpty {
                        Text(item.line.text).font(.caption)
                    }
                }
            }
            .overlay(alignment: .topTrailing) {
                if selected.contains(item.id) { Image(systemName: "checkmark.circle.fill").foregroundStyle(colors.accent).padding(4) }
            }
            .modifier(MessageHold { activateMessage(item) })
            .historySearchHighlight(revealedSearchHit?.id == item.id, tint: colors.accent)
            .chatVisibleRead(token: token, settled: reaction == nil && messageMenu == nil && !scrollingHistory && selected.isEmpty && circle == nil && video == nil,
                topInset: chatHeaderHeight, bottomInset: composerHeight, observe: { visible in
                    rowVisibility.setVisible(visible, id: item.id, hasPendingReaction: reactionTokens[item.id] != nil || !checkedIncoming.contains(item.id))
                    if visible { incomingTransfers.seen(chat: id, id: item.id) }
                }, mark: {
                    readBatch.add(item.id, id: item.id) { ids in
                        markVisible(ids)
                    }
                })
        } caption: {
            if (plans == nil || first.line.album?.plan?.position == 0) && !first.deleted && !first.line.text.isEmpty { Text(first.line.text).font(colors.font(.body)) }
        }
    }

    private func groupDeliveryStage(_ item: GroupMessage) -> DeliveryStage {
        let packets = deliveryPackets[item.id] ?? []
        return switch GroupDeliveryProgress.evaluate(packets, direct: ygg.sending, disk: cloud.diskSending) {
        case .queued: .queued
        case .directSending: .directSending
        case .diskSending: .diskSending
        case .partial: .partial
        case .uploaded: .uploaded
        case .delivered: .delivered
        case nil: item.pending ? .queued : .delivered
        }
    }

    private func groupDeliveryRoutes(_ item: GroupMessage) -> [String] {
        let packets = deliveryPackets[item.id] ?? []
        let routes = packets.compactMap(\.route)
        return routes.isEmpty ? (item.deliveryRoutes ?? []).sorted() : routes
    }

    private func groupDeliveryFooter(_ item: GroupMessage, routes: [String]? = nil) -> some View {
        HStack(spacing: 4) {
            if showDirectDelivery, !(routes ?? groupDeliveryRoutes(item)).isEmpty { HistoryRouteMarks(routes: routes ?? groupDeliveryRoutes(item)) }
            DeliveryMark(stage: groupDeliveryStage(item),
                         style: DeliveryStyle(rawValue: deliveryStyle) ?? .bubbles, showDirect: showDirectDelivery)
        }
        .font(.caption2).foregroundStyle(colors.secondary)
    }

    private func history(layout: ConversationHistoryLayout) -> some View {
        let reactionTokens = Dictionary(reactionTargets.map { ($0.id, $0.reaction) }, uniquingKeysWith: { first, _ in first })
        let rows = timelineRows
        let marks = HistorySeries.marks(rows.map { row in
            let item = row.items[0]
            return HistorySeries(author: item.deleted || item.line.system == true || row.items.count > 1 ? nil : item.line.author,
                                 time: item.line.time, forwarded: false, routes: groupDeliveryRoutes(item))
        }, grouping: bubbleStyle == "grouped", eachTime: showEachTime)
        let byID = Dictionary(uniqueKeysWithValues: zip(rows.map(\.id), marks))
        let historyEnd = "group/history/end"
        return ScrollViewReader { reader in
            ScrollView {
                VStack(spacing: 0) {
                    LazyVStack(spacing: 0) {
                        if hasOlder, let oldest = messages.first {
                            ConversationOlderPage(version: cloud.version, fetch: {
                                try cloud.store?.groupMessages(id, limit: 51, before: oldest) ?? []
                            }, insert: prependOlder, report: { error = $0.localizedDescription })
                            .id("older/\(oldest.id)")
                        }
                        ConversationRows(rows: rows) { row in
                            let replacing = incomingTransfers.replacing(chat: id, id: row.id)
                            if row.items.count > 1 || AlbumPlan.visible(row.items.map { $0.line.album?.plan }, cancelled: row.items.first?.cancelledPositions ?? []) != nil {
                                albumRow(row, reactionTokens: reactionTokens).id(row.id)
                                    .messageEntrance(row.items.first.map { arrivals.contains($0.id) } == true, gap: row.id == rows.first?.id && !hasOlder ? 0 : 7)
                                    .trackHistoryPosition(id: row.id, tracker: rowVisibility)
                            } else if let line = row.items.first {
                                historyRow(line, mark: byID[row.id] ?? .init(routes: []), reactionToken: reactionTokens[line.id]).id(row.id)
                                    .messageEntrance(!replacing && arrivals.contains(line.id), gap: row.id == rows.first?.id && !hasOlder ? 0 : 7)
                                    .trackHistoryPosition(id: row.id, tracker: rowVisibility)
                            }
                        }
                        if historyThrough == .max, let group {
                            ForEach(contactApplicants, id: \.self) { member in
                                GroupContactRequestCard(name: group.name(member)) { approved in
                                    try await cloud.sendGroupContact(group, member: member, profileName: profileName,
                                                                     operation: approved ? "contactAccept" : "contactDecline")
                                }
                                .padding(.top, 7)
                                .id("contact-request/\(member)")
                                .transition(.opacity)
                            }
                        }
                    }
                    .scrollTargetLayout()
                    .observeConversationHistoryTail { historyTailVisible = $0 }
                    .padding(.horizontal, 12)
                    .fitConversationHistory(layout, followingEnd: followingEnd && !scrollingHistory)
                    .environment(\.preparesConversationMedia, !circleScrollInProgress)
                    .environment(\.conversationMediaViewport, .init(topInset: chatHeaderHeight, bottomInset: selected.isEmpty ? composerHeight : 0))
                Color.clear.frame(height: 1)
                    .accessibilityHidden(true)
                    .id(historyEnd)
                }
            }
            .scrollPosition($groupScroll, anchor: followingEnd ? .bottom : .top)
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, value in rowVisibility.scrollY = value }
            .onChange(of: incomingTransfers.completed[id]) { _, targets in
                for target in targets ?? [] where rowVisibility.visible.contains(target.id) {
                    incomingTransfers.seen(chat: id, id: target.id)
                }
            }
            .task(id: revealedSearchHit?.id) {
                guard let hit = revealedSearchHit else { return }
                await Task.yield()
                guard !Task.isCancelled else { return }
                let animation: Animation? = reduceMotion ? nil : .easeInOut(duration: 0.22)
                withAnimation(animation) { groupScroll.scrollTo(id: timelineID(hit.id), anchor: .center) }
                do { try await Task.sleep(for: .seconds(2)) } catch { return }
                withAnimation(animation) { revealedSearchHit = nil }
            }
            .scrollBounceBehavior(.basedOnSize, axes: .vertical)
            .task(id: "\(pendingBookmark?.message ?? ""):\(!messages.isEmpty)") {
                guard let bookmark = pendingBookmark, !messages.isEmpty else { return }
                guard let destination = messages.first(where: { $0.id == bookmark.message }) ?? messages.last else { return }
                let target = timelineID(destination.id)
                followingEnd = false
                do { try await Task.sleep(for: .milliseconds(70)) } catch { return }
                groupScroll.scrollTo(id: target, anchor: .top)
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                if let offset = bookmark.viewportOffset, let frame = rowVisibility.rowFrames[target] {
                    groupScroll.scrollTo(y: max(0, rowVisibility.scrollY + frame.minY - CGFloat(offset)))
                    do { try await Task.sleep(for: .milliseconds(70)) } catch { return }
                }
                positionBookmark = .init(message: destination.id, position: destination.line.time, viewportOffset: bookmark.viewportOffset)
                pendingBookmark = nil
            }
            .task(id: endJump) {
                guard endJump.generation != 0, pendingBookmark == nil, historyThrough == .max,
                      !messages.isEmpty || !contactApplicants.isEmpty else { return }
                let request = endJump
                guard await request.needsScroll(atEnd: { atExactChatEnd }) else { return }
                guard !Task.isCancelled, followingEnd, request.interruptsScroll || !circleScrollInProgress else { return }
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.24)) {
                    reader.scrollTo(historyEnd, anchor: .bottom)
                }
            }
            .simultaneousGesture(DragGesture(minimumDistance: 12, coordinateSpace: .global)
                .onChanged { gesture in
                    if abs(gesture.translation.height) > abs(gesture.translation.width) {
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
                    load()
                }
                if phase == .interacting { followingEnd = false }
                if phase == .idle, pendingBookmark == nil {
                    let atEnd = context.geometry.isAtConversationEnd || historyTailVisible
                    if atEnd {
                        circleFocus = nil
                        if historyThrough != .max,
                           previousPhase == .interacting || previousPhase == .decelerating {
                            jumpToLatest()
                            return
                        }
                        if historyThrough == .max { followingEnd = true }
                    }
                    captureHistoryPosition()
                }
            }
            .onScrollGeometryChange(for: ConversationEndLayout.self) { geometry in
                ConversationEndLayout(geometry, nearby: 56)
            } action: { _, current in
                let fade = followingEnd && (!scrollingHistory || endJump.interruptsScroll) ? 0 : current.fade
                if historyFade != fade { historyFade = fade }
                if atChatEnd != current.nearEnd { atChatEnd = current.nearEnd }
                if atExactChatEnd != current.atEnd { atExactChatEnd = current.atEnd }
                if historyCanScroll != current.canScroll { historyCanScroll = current.canScroll }
            }
            .defaultScrollAnchor(.bottom, for: .initialOffset)
            .defaultScrollAnchor(.bottom, for: .alignment)
            .defaultScrollAnchor(followingEnd ? .bottom : nil, for: .sizeChanges)
            .onChange(of: contactApplicants) { previous, current in
                if historyThrough == .max, pendingBookmark == nil, followingEnd, !circleScrollInProgress,
                   current.contains(where: { !previous.contains($0) }) {
                    endJump.request()
                }
            }
            .oceanScrollBottomFade(depth: layout.fadeDepth * historyFade)
            .animation(reduceMotion || scrollingHistory ? nil : .easeOut(duration: 0.34), value: historyFade)
        }
    }

    private func captureHistoryPosition() {
        guard pendingBookmark == nil else { return }
        if historyThrough == .max, followingEnd {
            positionBookmark = nil
            return
        }
        let leading = rowVisibility.leadingRow(header: chatHeaderHeight)
        let target = leading?.0 ?? groupScroll.viewID(type: String.self)
        let row = timelineRows.first { $0.id == target }?.items.first
            ?? messages.first { rowVisibility.visible.contains($0.id) }
        guard let row else { return }
        positionBookmark = .init(message: row.id, position: row.line.time,
                                 viewportOffset: leading.map { Double($0.1.minY) })
    }

    private func persistResume() {
        captureHistoryPosition()
        ConversationResume(draft: previousDraft ?? draft, bookmark: pendingBookmark ?? positionBookmark).write(resumeKey)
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

    private func jumpToLatest(sending: Bool = false) {
        let alreadyAtEnd = sending && historyThrough == .max && (atExactChatEnd || historyTailVisible) && !circleScrollInProgress
        followingEnd = true
        pendingBookmark = nil
        positionBookmark = nil
        if historyThrough != .max {
            historyThrough = .max
            if !waitingForLatest { limit = 50 }
        }
        waitingForLatest = false
        revealedSearchHit = nil
        load(keepingPosition: false, sending: sending)
        if !alreadyAtEnd { endJump.request(interruptingScroll: true, verifyAfterLayout: sending) }
    }

    private func revealSearchSelection() {
        guard let hit = selectedSearchHit else { return }
        selectedSearchHit = nil
        followingEnd = false
        pendingBookmark = nil
        if !messages.contains(where: { $0.id == hit.id }) {
            historyThrough = hit.position
            load(keepingPosition: false)
        }
        guard messages.contains(where: { $0.id == hit.id }) else { return }
        positionBookmark = .init(message: hit.id, position: hit.position)
        revealedSearchHit = hit
    }

    private func revealReaction() {
        guard let target = unseenOffscreen.first else { return }
        followingEnd = false
        if !messages.contains(where: { $0.id == target.id }) {
            historyThrough = target.position + 1
            load()
        }
        Task { @MainActor in
            await Task.yield()
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) { groupScroll.scrollTo(id: timelineID(target.id), anchor: .center) }
        }
    }

    private func message(_ item: GroupMessage, mark: HistorySeries.Mark) -> some View {
        let line = item.line
        let own = line.author == cloud.identityID
        return Group {
            if line.system == true {
                Text(line.text).font(colors.font(.caption)).foregroundStyle(colors.secondary)
                    .padding(6).frame(maxWidth: .infinity)
            } else {
                HStack {
                    let bareCircle = !item.deleted && line.attachment?.isVideoCircle == true
                    if own {
                        MessageActionSpace(minimumWidth: 40) { activateMessage(item) }
                    }
                    let tint = own ? colors.outgoing : colors.surface
                    let emoji = item.deleted ? [] : item.reactions.values.flatMap { $0 }.sorted()
                    let content = VStack(alignment: .leading, spacing: 5) {
                        if !own && !mark.joined { Text(line.name).font(colors.font(.caption, weight: .semibold)).foregroundStyle(colors.accent) }
                        if item.deleted { Text("Сообщение удалено").italic() }
                        else {
                            if let quoted = item.reply {
                                let source = messages.first { $0.id == quoted.messageId && $0.line.author == quoted.author }
                                HStack(spacing: 7) {
                                    if let source, !source.deleted, let packet = source.packet,
                                       let attachment = source.line.attachment, attachment.isVisualPreview {
                                        QuoteImagePreview(id: packet, revision: cloud.version, reference: attachment) {
                                            try await cloud.store?.attachmentForPreview(eventID: packet, reference: attachment)
                                        }
                                    }
                                    Text(source?.deleted == true ? "Сообщение удалено" : (source?.line.attachment?.quoteDescription(caption: source?.line.text ?? "") ?? (quoted.excerpt.isEmpty ? quoted.attachmentName : quoted.excerpt)))
                                        .font(colors.font(.caption)).lineLimit(2).foregroundStyle(colors.secondary)
                                    Image(systemName: "quote.closing").font(.caption2).foregroundStyle(colors.accent)
                                        .frame(maxHeight: .infinity, alignment: .top)
                                }.fixedSize(horizontal: false, vertical: true)
                            }
                            if let ref = line.attachment, let packet = item.packet { media(ref, packet: packet, id: item.id, outgoing: own) }
                            let inline = !bareCircle && !separateReactions && !emoji.isEmpty
                            if let radio = ChatEvent.radiogramText(line.text) {
                                RadiogramPlayer(text: radio)
                                if inline { HistoryReactions(emoji: emoji, tint: tint, separate: false) }
                            } else if !line.text.isEmpty {
                                MessageTextWithReactions(text: Text(line.text).font(colors.font(.body)),
                                                         emoji: inline ? emoji : [], tint: tint)
                            } else if inline {
                                HistoryReactions(emoji: emoji, tint: tint, separate: false)
                            }
                        }
                        if showEachTime || !mark.hasNext || bareCircle {
                        HStack(spacing: 5) {
                    if bareCircle && own {
                        Spacer(minLength: 0)
                        HistoryReactions(emoji: emoji, tint: tint, separate: false)
                    }
                    HStack(spacing: 4) {
                            if item.pinned { Image(systemName: "pin.fill") }
                            if item.editedRevision > 0, !item.deleted { Image(systemName: "pencil").accessibilityLabel("Изменено") }
                            Text(Date(timeIntervalSince1970: Double(line.time) / 1000), style: .time)
                            if !item.deleted && showDirectDelivery && !mark.routes.isEmpty { HistoryRouteMarks(routes: mark.routes) }
                            if own && !item.deleted { groupDeliveryFooter(item, routes: []) }
                        }
                        .font(.caption2).foregroundStyle(colors.secondary)

                    .padding(.horizontal, bareCircle ? 8 : 0).padding(.vertical, bareCircle ? 3 : 0)
                    .background(bareCircle ? tint : .clear, in: Capsule())
                    .fixedSize(horizontal: bareCircle, vertical: false)
                    .layoutPriority(bareCircle ? 2 : 0)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: mark.routes)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: item.editedRevision)
                    if bareCircle && !own {
                        HistoryReactions(emoji: emoji, tint: tint, separate: false)
                        Spacer(minLength: 0)
                    }
                }
                .padding(.top, bareCircle ? 4 : 0)
                .frame(minWidth: bareCircle ? 176 : nil, maxWidth: bareCircle ? 240 : nil)
                .contentShape(Rectangle().inset(by: -6))
                .onTapGesture { if tapMessageMenu || !selected.isEmpty { activateMessage(item) } }
                        }
                    }
                    VStack(alignment: own ? .trailing : .leading, spacing: 0) {
                    Group {
                        if bareCircle { content.frame(minWidth: 176, alignment: own ? .trailing : .leading) }
                        else {
                            content
                                .padding(10)
                                .oceanGlass(in: UnevenRoundedRectangle(topLeadingRadius: mark.joined && !own ? 6 : 19,
                                    bottomLeadingRadius: mark.hasNext && !own ? 6 : 19, bottomTrailingRadius: mark.hasNext && own ? 6 : 19,
                                    topTrailingRadius: mark.joined && own ? 6 : 19), tint: tint, role: .bubble)
                                .modifier(PetRowTracker(id: item.id))
                        }
                    }
                    if separateReactions && !bareCircle { HistoryReactions(emoji: emoji, tint: tint, separate: true) }
                    }
                    .overlay(alignment: .topTrailing) {
                        if selected.contains(item.id) {
                            Image(systemName: "checkmark.circle.fill").foregroundStyle(colors.accent)
                                .padding(4).allowsHitTesting(false)
                        }
                    }
                    .onTapGesture { if !bareCircle && (tapMessageMenu || !selected.isEmpty) { activateMessage(item) } }
                    .modifier(MessageReplySwipe(outgoing: own, enabled: selected.isEmpty && editing == nil && !item.deleted) {
                        reply = item
                    })
                    .modifier(MessageHold(enabled: !bareCircle) { activateMessage(item) })
                    if !own {
                        MessageActionSpace(minimumWidth: 40) { activateMessage(item) }
                    }
                }
            }
        }
    }

    private var newestCirclePreview: String? {
        guard atChatEnd else { return nil }
        return messages.last { !$0.deleted && $0.line.attachment?.isVideoCircle == true }?.id
    }

    private var canPreviewCircles: Bool {
        circle == nil && video == nil && circleHold == nil && !recordCircle && !holdingVoice
            && selected.isEmpty && !circleVoice.playing && messageMenu == nil && reaction == nil
    }

    @ViewBuilder private func media(_ ref: ChatEvent.AttachmentReference, packet: String, id: String, outgoing: Bool) -> some View {
        if ref.isVideoCircle {
            InlineVideoCircle(reference: ref, size: 176, revision: cloud.version,
                              motionPreview: canPreviewCircles && circlePreviews.active == id,
                              hidden: circle?.id == id, sourceID: id, outgoing: outgoing,
                              onActions: { if let item = messages.first(where: { $0.id == id }) { activateMessage(item) } },
                              selecting: !selected.isEmpty,
                              atVisibleTail: canPreviewCircles && (atChatEnd || historyTailVisible || !historyCanScroll) && !circleScrollInProgress && messages.last?.id == id && circlePreviews.active == nil) { file, poster in
                openCircle(id: id, file: file, poster: poster)
            } load: { try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref) }
        } else if ref.isGIF {
            ChatGIF(id: id, digest: ref.sha256, revision: cloud.version, mayAnimate: circle == nil && video == nil, scrolling: scrollingHistory) {
                try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref)
            }
        } else if ref.mime.hasPrefix("audio/") {
            AudioMessagePlayer(id: packet, voice: ref.mime == "audio/x-submarine-voice", title: ref.name,
                               prepare: groupAudioQueue, loadWaveform: {
                try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref)
            }) {
                try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref)
            }
        } else if ref.mime.hasPrefix("image/") {
            Button {
                Task { do { sharedAttachment = try await openFile(ref, packet: packet) } catch { self.error = error.localizedDescription } }
            } label: {
                AttachmentTile(reference: ref, thumbnailHeight: 180, revision: cloud.version, imageOnly: true) {
                    try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref)
                }
            }.buttonStyle(.plain)
        } else if ref.mime.hasPrefix("video/") {
            Button {
                Task {
                    do {
                        let file = try await openFile(ref, packet: packet)
                        composerFocused = false
                        closeCircle()
                        video?.player.pause()
                        video = ChatVideo(file: file, sourceID: id, outgoing: outgoing)
                    } catch { self.error = error.localizedDescription }
                }
            } label: {
                AttachmentTile(reference: ref, revision: cloud.version) {
                    try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref)
                }
            }
            .buttonStyle(.plain)
            .anchorPreference(key: ChatVideoBounds.self, value: .bounds) { [id: $0] }
        } else {
            Button {
                Task { do { sharedAttachment = try await openFile(ref, packet: packet) } catch { self.error = error.localizedDescription } }
            } label: { Label(ref.displayName, systemImage: "doc") }
        }
    }

    private func openCircle(id: String, file: OpenedAttachment, poster: UIImage?) {
        VoicePlayback.shared.pause()
        video?.player.pause()
        video = nil
        composerFocused = false
        circle = CirclePresentation(id: id, file: file, poster: poster, outgoing: messages.first { $0.id == id }.map { $0.line.author == cloud.identityID } ?? true)
    }

    private func closeCircle() {
        circle?.closing = true
    }

    private func openFile(_ ref: ChatEvent.AttachmentReference, packet: String) async throws -> OpenedAttachment {
        try await MediaPreviewCache.materializePreview(ref) { try await cloud.store?.attachmentForPreview(eventID: packet, reference: ref) }
    }

    private func activateMessage(_ item: GroupMessage) {
        if selected.isEmpty { messageMenu = item }
        else { toggleSelection(item.id) }
    }

    @ViewBuilder private func messageActions(_ item: GroupMessage, own: Bool) -> some View {

        if !item.deleted {
            if own && item.line.attachment?.isVideoCircle != true {
                Button("Редактировать", systemImage: "pencil") {
                    messageMenu = nil
                    if editing == nil { previousDraft = draft; filesBeforeEdit = draftFiles; draftFiles = [] }
                    editing = item
                    reply = nil
                    draft = ChatEvent.radiogramText(item.line.text) ?? item.line.text
                }
            }
            Button("Ответить", systemImage: "arrowshape.turn.up.left") { messageMenu = nil; reply = item; editing = nil }
            Button("Переслать", systemImage: "arrowshape.turn.up.right") {
                messageMenu = nil
                selected = [item.id]
                showBatchForward = true
            }
            Button(selected.contains(item.id) ? "Снять выделение" : "Выбрать", systemImage: "checkmark.circle") {
                messageMenu = nil
                toggleSelection(item.id)
            }
            if messageMenu == nil { Button("Поставить реакцию", systemImage: "face.smiling") { reaction = item } }
            Button(item.pinned ? "Открепить" : "Закрепить", systemImage: "pin") {
                messageMenu = nil
                action("pin", value: item.pinned ? "false" : "true", author: item.id)
            }

            if own {
                Button("Удалить у всех", systemImage: "trash", role: .destructive) {
                    messageMenu = nil
                    perform {
                        guard let own = cloud.identityID else { throw ImportError.invalid }
                        try cloud.localChange { try $0.deleteOwnGroupMessages(id, messages: [item.id], own: own, name: profileName) }
                        cloud.onOutgoing?()
                    }
                }
            }
        }
        Button("Скрыть у меня", systemImage: "eye.slash") {
            messageMenu = nil
            perform { try cloud.localChange { try $0.hideGroupMessage(id, message: item.id) } }
        }
    }

    private var composer: some View {
        VStack(alignment: .leading, spacing: 0) {
            VStack(alignment: .leading, spacing: 7) {
                if let current = editing ?? reply {
                    HStack {
                        Text((editing == nil ? "Ответ · " : "Редактирование · ") + current.line.text).lineLimit(1)
                        Spacer()
                        composerCancel("Отмена") { editing = nil; reply = nil }
                    }.font(colors.font(.footnote))
                }
                if draftFiles.count > 1 {
                    AlbumDraftPreview(files: draftFiles) { draftFiles.remove(at: $0) }
                } else if let file {
                    HStack(spacing: 5) {
                        if file.mime == "audio/x-submarine-voice" {
                            AudioMessagePlayer(id: "draft-" + Invitation.digest(file.bytes), draft: true) { file.bytes }
                        } else if file.mime == "video/x-submarine-circle" {
                            let hash = Invitation.digest(file.bytes)
                            let reference = ChatEvent.AttachmentReference(id: CloudPayload.stableID(hash), name: file.name,
                                                                            mime: file.mime, size: file.bytes.count, sha256: hash)
                            let id = "draft-" + hash
                            InlineVideoCircle(reference: reference, size: 96, hidden: circle?.id == id, sourceID: id) { file, poster in
                                openCircle(id: id, file: file, poster: poster)
                            } load: { file.bytes }
                        } else if file.mime == "image/gif" {
                            GIFPlayer(bytes: file.bytes, animated: false, cornerRadius: 12).frame(width: 105, height: 73)
                        } else if file.mime.hasPrefix("image/"), let image = UIImage(data: file.bytes) {
                            Image(uiImage: image).resizable().scaledToFit().frame(width: 105, height: 73)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                        } else {
                            Label(file.name, systemImage: "doc").lineLimit(1)
                        }
                        Spacer(minLength: 0)
                        composerCancel("Убрать вложение") { self.file = nil }
                    }.font(colors.font(.footnote))
                }
                if converting { ProgressView("Подготовка видеокружка") }
                if let started = holdVoice.startedAt {
                    TimelineView(.periodic(from: started, by: 1)) { context in
                        let seconds = max(0, 60 - Int(context.date.timeIntervalSince(started)))
                        Label(String(format: "Запись · %d:%02d", seconds / 60, seconds % 60), systemImage: "mic.fill")
                            .foregroundStyle(.red).font(.footnote.monospacedDigit())
                            .accessibilityLabel("Запись голосового сообщения")
                    }
                }
                if showsRadioMode {
                    Label("Радиограмма", systemImage: "waveform.path")
                        .font(colors.font(.footnote)).foregroundStyle(colors.accent)
                        .transition(.opacity.combined(with: .offset(y: 5)))
                }
            }
            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height in
                let extra = height > 0 ? height + 7 : 0
                guard abs(composerAccessoryHeight - extra) >= 0.5 else { return }
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) { composerAccessoryHeight = extra }
            }
            .padding(.bottom, composerAccessoryHeight > 0 ? 7 : 0)
            HStack(alignment: .bottom, spacing: 6) {
                HStack(alignment: .bottom, spacing: 0) {
                    ComposerToolButtons(emoji: showEmoji, macros: showMacros, tall: composerInput.stacked,
                                        beside: showAttachment && attachmentPlacement == AttachmentPlacement.besideEmoji.rawValue) {
                        composerFocused = false
                        emoji.toggle()
                    } openMacros: {
                        composerFocused = false
                        emoji = false
                        choosingMacros = true
                    } attachment: { attachButton }
                    .frame(height: inputHeight, alignment: .bottom)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: composerInput.stacked)
                    HStack(spacing: 0) {
                        TextField("Сообщение", text: $draft, axis: .vertical)
                            .font(colors.font(.body)).lineLimit(1...3).focused($composerFocused)
                            .padding(.vertical, 8).padding(.leading, 12)
                            .frame(maxHeight: .infinity, alignment: .top)
                            .padding(.trailing, showAttachment && attachmentPlacement == AttachmentPlacement.insideInput.rawValue ? 0 : 13)
                        if showAttachment && attachmentPlacement == AttachmentPlacement.insideInput.rawValue { attachButton }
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
                        verticalPadding: 8
                    ) { next in
                        resizeComposerInput(to: next)
                    }
                }
                ZStack {
                    if preparingAttachment || converting || !draft.isEmpty || file != nil || editing != nil {
                        ComposerSendButton(title: editing == nil ? "Отправить" : "Сохранить правку",
                                           icon: preparingAttachment || converting ? "paperplane.fill" : editing != nil ? "checkmark" : mode == .radio ? "waveform" : "paperplane.fill",
                                           action: send)
                        .disabled(preparingAttachment || converting || (draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && file == nil)
                                  || draft.utf16.count > 3_000)
                        .transition(.opacity.combined(with: .scale(scale: 0.96)))
                    } else {
                        ComposerHoldButton(title: holdVoice.startedAt == nil ? mode.title : "Идёт запись",
                                           icon: holdVoice.startedAt == nil ? mode.symbol : "record.circle",
                                           ink: UIColor(holdVoice.startedAt == nil ? colors.accentForeground : colors.background),
                                           fill: holdVoice.startedAt == nil ? UIColor(colors.accent) : .systemRed,
                                           tap: { composerMode = mode.next.rawValue }, begin: beginHold, end: finishHold)
                            .frame(width: 44, height: 44)
                        .transition(.opacity.combined(with: .scale(scale: 0.96)))
                            .accessibilityAction(named: Text("Начать запись")) {
                                if mode == .voice { recordVoice = true }
                                else if mode == .video { recordCircle = true }
                                else { composerFocused = true }
                            }
                    }
                }
                .animation(.easeInOut(duration: 0.24), value: !draft.isEmpty || file != nil || editing != nil)
            }
        }
        .padding(7).foregroundStyle(colors.foreground)
        .background { Rectangle().fill(.clear).contentShape(Rectangle()).onTapGesture {} }
        .oceanGlass(in: RoundedRectangle(cornerRadius: min(28, max(20, 28 - (inputHeight - 44) * 0.18)), style: .continuous), tint: colors.surface, role: .panel)
        .padding(.horizontal, 10).padding(.bottom, 4)

    }

    private var attachButton: some View {
        ChatHeaderMenu(title: "Прикрепить", arrowEdge: attachmentPlacement == AttachmentPlacement.header.rawValue ? .top : .bottom) {
            Image(systemName: "paperclip").font(.system(size: 19))
                .frame(width: 42, height: 44).contentShape(Rectangle())
        } options: {
            ChatHeaderMenuAction("Фото", systemImage: "photo.on.rectangle") { choosingPhoto = true }
            ChatHeaderMenuAction("Файл", systemImage: "doc") { attachments = true }
        }
        .disabled(holdingVoice || circleHold == .holding)
    }

    private func composerCancel(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: "xmark.circle.fill").font(.system(size: 21, weight: .medium))
                .foregroundStyle(colors.accent).frame(width: 44, height: 44)
        }.buttonStyle(.plain).accessibilityLabel(title)
    }

    private func beginHold() {
        VoicePlayback.shared.pause()
        switch mode {
        case .voice:
            heldVoiceResult = nil
            holdingVoice = true
            Task {
                guard holdingVoice else { return }
                await holdVoice.start { result in
                    if holdingVoice { heldVoiceResult = result }
                    else { acceptVoice(result) }
                }
            }
        case .video:
            composerFocused = false
            circleHold = .holding
        case .radio: composerFocused = true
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
            if keep { acceptVoice(previous) }
        } else { holdVoice.stop(keep: keep, onReady: acceptVoice) }
    }

    private func acceptVoice(_ result: Result<OutgoingFile, Error>) {
        perform {
            file = try result.get()
            if !previewHeldVoice { send() }
        }
    }

    private func convert(_ url: URL, sendImmediately: Bool = false) {
        converting = true
        Task {
            defer {
                try? FileManager.default.removeItem(at: url.deletingLastPathComponent())
                converting = false
            }
            do {
                file = try await MediaFile.circle(from: url)
                if sendImmediately { send() }
            } catch { self.error = error.localizedDescription }
        }
    }

    private func groupAudioQueue() async -> [VoicePlayback.Item] {
        let rows = (try? cloud.store?.groupMessages(id, limit: 500)) ?? []
        return rows.compactMap { row in
            guard !row.deleted, let ref = row.line.attachment, ref.mime.hasPrefix("audio/"),
                  let packet = row.packet else { return nil }
            let isVoiceMessage = ref.mime == "audio/x-submarine-voice"
            return VoicePlayback.Item(id: packet, title: isVoiceMessage ? "Голосовое сообщение" : ref.name,
                                      isVoiceMessage: isVoiceMessage, load: { [weak cloud] in try await cloud?.store?.attachmentForPreview(eventID: packet, reference: ref) })
        }
    }

    private func send() {
        guard !preparingAttachment, !converting else { return }
        let edit = editing
        let radio = edit.map { ChatEvent.radiogramText($0.line.text) != nil } ?? (mode == .radio && file == nil)
        let text = radio ? ChatEvent.radiogramPrefix + (ChatEvent.radiogramText(draft) ?? draft) : draft
        let wire = GroupWire(op: edit == nil ? "say" : "editLine", group: id, value: text, author: edit?.id ?? reply?.id ?? "")
        perform {
            guard let own = cloud.identityID else { throw ImportError.invalid }
            try cloud.localChange { store in
                if edit == nil, draftFiles.count > 1 {
                    try store.groupAlbum(wire, own: own, name: profileName, files: draftFiles)
                } else {
                    try store.groupAction(wire, own: own, name: profileName, file: edit == nil ? file : nil)
                }
            }
            cloud.onOutgoing?()
            draft = edit == nil ? "" : (previousDraft ?? "")
            previousDraft = nil
            draftFiles = edit == nil ? [] : filesBeforeEdit
            filesBeforeEdit = []
            photos = []
            editing = nil
            reply = nil
            emoji = false
            choosingMacros = false
            if edit == nil {
                resizeComposerInput(to: .init())
                jumpToLatest(sending: true)
            }
        }
    }

    private func action(_ op: String, value: String = "", author: String = "") {
        perform {
            guard let own = cloud.identityID else { throw ImportError.invalid }
            if let group, group.relayBroker != nil, ["join", "declineInvite"].contains(op) {
                try cloud.answerGroupRelay(group, accepted: op == "join", name: profileName)
                return
            }
            let wire = GroupWire(op: op, group: id, value: value, author: author)
            try cloud.localChange { try $0.groupAction(wire, own: own, name: profileName) }
            cloud.onOutgoing?()
        }
    }

    private func perform(_ work: () throws -> Void) {
        do { try work() } catch { self.error = error.localizedDescription }
    }

    private func markVisible(_ ids: [String]) {
        perform {
            try cloud.markVisibleGroupHistory(id, messages: ids)
            checkedIncoming.formUnion(ids)
            unreadTargets.removeAll { ids.contains($0.id) }
        }
    }

    private func prependOlder(_ older: [GroupMessage]) {
        hasOlder = older.count > 50
        messages.insert(contentsOf: older.suffix(50), at: 0)
        limit = max(limit, messages.count)
        refreshDeliveryPackets()
    }

    private func refreshDeliveryPackets() {
        let own = messages.filter { $0.line.author == cloud.identityID }.map(\.id)
        if let updated = try? cloud.store?.groupDeliveryPackets(id, messages: own), updated != deliveryPackets {
            deliveryPackets = updated
        }
    }

    private func load(keepingPosition: Bool = true, sending: Bool = false) {
        let historyReady = group != nil
        let previous = messages.last
        let followsIncoming = revealedSearchHit == nil && !circleScrollInProgress && (followingEnd || atExactChatEnd)
        perform {
            let updated = try cloud.store?.group(id)
            var rows = try cloud.store?.groupMessages(id, limit: limit + 1, through: historyThrough) ?? []
            if let bookmark = pendingBookmark, historyThrough != .max,
               let latest = try cloud.store?.groupMessages(id, limit: limit + 1),
               let last = latest.last, last.line.time <= historyThrough {
                historyThrough = .max
                rows = latest
                if last.id == bookmark.message {
                    pendingBookmark = nil
                    positionBookmark = nil
                    followingEnd = true
                }
            }
            if keepingPosition, let current = previous, let incoming = rows.last, historyThrough == .max,
               !followsIncoming, incoming.line.author != cloud.identityID, incoming.line.time > current.line.time {
                historyThrough = current.line.time
                waitingForLatest = true
                rows = try cloud.store?.groupMessages(id, limit: limit + 1, through: historyThrough) ?? []
            }
            unreadTargets = try cloud.store?.groupUnreadTargets(id) ?? []
            checkedIncoming.subtract(unreadTargets.map(\.id))
            let pending = try cloud.store?.groupUnseenReactionTargets(id) ?? []
            if reactionTargets != pending { reactionTargets = pending }
            if group != updated { group = updated }
            hasOlder = rows.count > limit
            let loaded = Array(rows.suffix(limit))
            if messages != loaded {
                if (sending || (keepingPosition && historyReady)), historyThrough == .max,
                   let latest = loaded.last, previous.map({ (latest.line.time, latest.id) > ($0.line.time, $0.id) }) ?? true {
                    arrivals.record(loaded.reversed().map(\.id), after: previous?.id)
                }
                messages = loaded
            }
            refreshDeliveryPackets()
            if keepingPosition, pendingBookmark == nil, revealedSearchHit == nil, historyThrough == .max,
               let latest = loaded.last,
               previous.map({ (latest.line.time, latest.id) > ($0.line.time, $0.id) }) ?? true,
               latest.line.author == cloud.identityID || (!circleScrollInProgress && (followsIncoming || followingEnd)) {
                followingEnd = true
                waitingForLatest = false
                positionBookmark = nil
                endJump.request(verifyAfterLayout: previous != nil && atExactChatEnd)
            }
        }
    }
}

private struct GroupMembersView: View {
    let id: String
    @ObservedObject var cloud: CloudSession
    let closeGroup: (String) -> Void
    private var colors = OceanColors()
    @Environment(\.dismiss) private var dismiss
    @Environment(\.modelContext) private var context
    @Query(sort: \Contact.name) private var contacts: [Contact]
    @AppStorage("profileName") private var profileName = ""
    @State private var group: GroupSnapshot?
    @State private var invite = false
    @State private var publicInvites = false
    @State private var status = ""
    @State private var editStatus = false
    @State private var kick: String?
    @State private var issue = ""
    @State private var image: PhotosPickerItem?
    @State private var imageOperation = "avatar"

    init(id: String, cloud: CloudSession, closeGroup: @escaping (String) -> Void) {
        self.id = id
        self.cloud = cloud
        self.closeGroup = closeGroup
    }

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                if let group {
                    if !group.status.isEmpty { Section("Статус") { Text(group.status) } }
                    Section("Участники") {
                        ForEach(group.members.sorted(by: { group.name($0) < group.name($1) }), id: \.self) { member in
                            memberRow(member, group: group)
                        }
                    }
                    if !group.invited {
                        Section("Уведомления") {
                            Toggle("Получать уведомления", isOn: Binding(get: { !group.muted }, set: { enabled in
                                perform { try cloud.localChange { try $0.configureGroupNotifications(id, muted: !enabled) } }
                            }))
                            Toggle("Звук уведомлений", isOn: Binding(get: { group.soundMuted != true }, set: { enabled in
                                perform { try cloud.localChange { try $0.configureGroupNotifications(id, soundMuted: !enabled) } }
                            }))
                            .disabled(group.muted)
                        }
                        if !group.pendingContactApplicants.isEmpty {
                            Section("Заявки в контакты") {
                                ForEach(group.pendingContactApplicants, id: \.self) { member in
                                    GroupContactRequestCard(name: group.name(member), inHistory: false) { approved in
                                        try await cloud.sendGroupContact(group, member: member, profileName: profileName,
                                                                         operation: approved ? "contactAccept" : "contactDecline")
                                    }
                                }
                            }
                        }
                        if group.owner == cloud.identityID {
                            ownerSettings(group)
                        } else {
                            Section {
                                Button("Предложить участника", systemImage: "person.badge.plus") { invite = true }
                                ForEach(group.proposals.filter { $0.proposer == cloud.identityID }) { proposal in
                                    HStack {
                                        LabeledContent(proposal.name, value: proposalStatus(proposal.status))
                                        if proposal.status == "WAITING" {
                                            Button("Отозвать") {
                                                act(.init(op: "inviteWithdraw", group: id, members: [proposal.target], author: proposal.id))
                                            }
                                            .buttonStyle(.borderless)
                                        }
                                    }
                                }
                                Button("Покинуть группу", role: .destructive) { dismiss(); closeGroup("leave") }
                            }
                        }
                    }
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
            }
            .navigationTitle(group?.title ?? "Участники").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { dismiss() } } }
            .onChange(of: cloud.version, initial: true) { load() }
            .alert("Статус группы", isPresented: $editStatus) {
                TextField("Статус", text: $status)
                Button("Отмена", role: .cancel) {}
                Button("Сохранить") { act(.init(op: "status", group: id, value: status)) }
                    .disabled(status.utf16.count > 80)
            }
            .sheet(isPresented: Binding(get: { kick != nil }, set: { if !$0 { kick = nil } })) {
                if let kick, let group {
                    TimedDestructiveSheet(title: "Исключить участника?", subject: group.name(kick),
                                          note: "Участник потеряет доступ к новым сообщениям группы.",
                                          action: "Исключить", countdown: "Исключить через", delay: 5) {
                        act(.init(op: "kick", group: id, value: kick))
                        self.kick = nil
                    }
                }
            }
            .sheet(isPresented: $publicInvites) {
                PublicGroupManagementView(id: id, cloud: cloud)
            }
            .sheet(isPresented: $invite) {
                if let group {
                    GroupInvitePicker(title: group.owner == cloud.identityID ? "Пригласить в группу" : "Предложить участника",
                                      contacts: eligible(group)) { _, members in
                        perform {
                            guard let own = cloud.identityID else { throw ImportError.invalid }
                            if group.owner == own {
                                try cloud.localChange { try $0.inviteToGroup(id, invitees: members, own: own) }
                            } else {
                                for (member, name) in members {
                                    let proposal = GroupWire(op: "inviteSuggest", group: id, value: name, members: [member],
                                                             version: cloud.diskSignedIn ? 1 : 0, author: ChatEvent.identifier())
                                    try cloud.localChange { try $0.groupAction(proposal, own: own, name: profileName) }
                                }
                            }
                            invite = false
                        }
                    }
                }
            }
            .task(id: image) {
                if let image, let bytes = try? await image.loadTransferable(type: Data.self),
                   let uiImage = UIImage(data: bytes), let jpeg = uiImage.jpegData(compressionQuality: 0.72) {
                    let file = OutgoingFile(name: imageOperation == "avatar" ? "Аватар.jpg" : "Фон.jpg",
                                            mime: "image/jpeg", bytes: jpeg)
                    act(.init(op: imageOperation, group: id), file: file)
                    self.image = nil
                }
            }
        }
    }

    private func memberRow(_ member: String, group: GroupSnapshot) -> some View {
        HStack {
            if let contact = contacts.first(where: { $0.fingerprint == member }) {
                ContactAvatar(contact: contact, size: 33)
            } else {
                Image(systemName: "person.fill").font(.subheadline)
                    .foregroundStyle(colors.accent)
                    .frame(width: 33, height: 33)
                    .background(colors.avatarSurface, in: Circle())
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(member == cloud.identityID ? "Вы" : group.name(member))
                if member == group.owner { Text("Администратор").font(.caption).foregroundStyle(.secondary) }
                if group.requestedContacts.contains(member) { Text("Заявка отправлена").font(.caption).foregroundStyle(.secondary) }
            }
            Spacer()
            if member != cloud.identityID, !group.closed, !group.invited {
                ChatHeaderMenu(title: "Действия с участником") {
                    Image(systemName: "ellipsis.circle").font(.title3)
                } options: {
                    if group.owner == cloud.identityID {
                        ChatHeaderMenuAction("Исключить", systemImage: "person.badge.minus", role: .destructive) { kick = member }
                    } else if !contacts.contains(where: { $0.fingerprint == member }) {
                        ChatHeaderMenuAction("Отправить заявку в контакты", systemImage: "person.badge.plus") {
                            Task {
                                do { try await cloud.sendGroupContact(group, member: member, profileName: profileName, operation: "contactAsk") }
                                catch { issue = error.localizedDescription }
                            }
                        }.disabled(group.requestedContacts.contains(member))
                    }
                }
            }
        }
    }

    @ViewBuilder private func ownerSettings(_ group: GroupSnapshot) -> some View {
        Section("Приглашения") {
            Button("Ссылка и заявки", systemImage: "link") { publicInvites = true }
            Button("Пригласить участника", systemImage: "person.badge.plus") { invite = true }
            ForEach(group.pending.sorted(), id: \.self) { member in
                HStack {
                    LabeledContent(group.name(member), value: "Ожидает ответа")
                    ChatHeaderMenu(title: "Действия с приглашением") {
                        Image(systemName: "ellipsis.circle")
                    } options: {
                        ChatHeaderMenuAction("Повторить приглашение", systemImage: "arrow.clockwise") {
                            controlInvite(member, resend: true)
                        }
                        ChatHeaderMenuAction("Отозвать приглашение", systemImage: "xmark.circle", role: .destructive) {
                            controlInvite(member, resend: false)
                        }
                    }
                }
            }
        }
        let requests = group.proposals.filter { $0.status == "WAITING" }
        if !requests.isEmpty {
            Section("Заявки на приглашение") {
                ForEach(requests) { item in
                    VStack(alignment: .leading, spacing: 5) {
                        Text(item.name)
                        Text("Предложил \(group.name(item.proposer))").font(.caption).foregroundStyle(.secondary)
                        HStack {
                            Button("Одобрить") { resolve(item, accept: true) }
                                .disabled(!contacts.contains(where: { $0.fingerprint == item.target }))
                            Button("Отклонить", role: .destructive) { resolve(item, accept: false) }
                        }.buttonStyle(.borderless)
                    }
                }
            }
        }
        Section("Управление группой") {
            Button { status = group.status; editStatus = true } label: {
                Label("Изменить статус", systemImage: "pencil")
            }
            PhotosPicker(selection: $image, matching: .images) {
                Label("Выбрать аватар", systemImage: "person.crop.circle")
            }.simultaneousGesture(TapGesture().onEnded { imageOperation = "avatar" })
            PhotosPicker(selection: $image, matching: .images) {
                Label("Выбрать фон переписки", systemImage: "photo")
            }.simultaneousGesture(TapGesture().onEnded { imageOperation = "wallpaper" })
            if group.avatarEvent != nil { Button("Убрать аватар") { act(.init(op: "avatar", group: id)) } }
            if group.wallpaperEvent != nil { Button("Убрать фон") { act(.init(op: "wallpaper", group: id)) } }
            Button(role: .destructive) { dismiss(); closeGroup("delete") } label: {
                Label("Удалить группу", systemImage: "trash")
            }
        }
    }

    private func eligible(_ group: GroupSnapshot) -> [Contact] {
        contacts.filter { contact in
            !group.members.contains(contact.fingerprint) && !group.pending.contains(contact.fingerprint)
                && (try? Invitation.parse(contact.invitation, own: cloud.identityID ?? ""))?.isCloud == true
        }
    }

    private func act(_ wire: GroupWire, file: OutgoingFile? = nil) {
        perform {
            guard let own = cloud.identityID else { throw ImportError.invalid }
            try cloud.localChange { try $0.groupAction(wire, own: own, name: profileName, file: file) }
        }
    }

    private func controlInvite(_ target: String, resend: Bool) {
        perform {
            try cloud.controlGroupInvite(id, member: target, resend: resend, name: profileName)
        }
    }

    private func resolve(_ proposal: GroupProposal, accept: Bool) {
        perform {
            guard cloud.identityID != nil else { throw ImportError.invalid }
            let reachable = contacts.contains { $0.fingerprint == proposal.target }
            try cloud.resolveGroupProposal(id, proposal: proposal, accept: accept, reachable: reachable, name: profileName)
        }
    }

    private func proposalStatus(_ value: String) -> String {
        switch value {
        case "WAITING": "На рассмотрении"
        case "SENT": "Приглашение отправлено"
        case "ACCEPTED": "Участник вступил"
        case "DECLINED": "Приглашение отклонено"
        case "WITHDRAWN", "REVOKED": "Отозвана"
        default: "Отклонена"
        }
    }

    private func load() {
        perform { group = try cloud.store?.group(id) }
    }

    private func perform(_ work: () throws -> Void) {
        do { try work(); issue = "" } catch { issue = error.localizedDescription }
    }
}


private struct GroupContactRequestCard: View {
    let name: String
    var inHistory = true
    let decide: (Bool) async throws -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var pending = false
    @State private var error: String?
    private let colors = OceanColors()

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 18)
        VStack(alignment: .leading, spacing: 8) {
            Label("Заявка в контакты", systemImage: "person.badge.plus")
                .font(colors.font(.subheadline, weight: .semibold))
            Text(name).font(colors.font(.body))
            ZStack(alignment: .leading) {
                HStack(spacing: 10) {
                    Button("Одобрить") { submit(approve: true) }
                        .buttonStyle(OceanProminentActionStyle())
                        .tint(colors.accent)
                    Button("Отклонить", role: .destructive) { submit(approve: false) }
                        .buttonStyle(.bordered)
                }
                .opacity(pending ? 0 : 1)
                .disabled(pending)
                .accessibilityHidden(pending)
                if pending {
                    HStack(spacing: 8) {
                        ProgressView().tint(colors.accent)
                        Text("Отправляем ответ…")
                    }
                    .transition(.opacity)
                }
            }
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.18), value: pending)
            if let error {
                Text(error).font(colors.font(.caption)).foregroundStyle(.red)
            }
        }
        .padding(inHistory ? 12 : 0)
        .background {
            if inHistory { shape.fill(colors.raised) }
        }
        .frame(maxWidth: .infinity, alignment: inHistory ? .center : .leading)
    }

    private func submit(approve: Bool) {
        guard !pending else { return }
        error = nil
        pending = true
        Task {
            do {
                try await Task.sleep(for: .milliseconds(260))
                try await decide(approve)
            } catch {
                self.error = error.localizedDescription
                pending = false
            }
        }
    }
}

@MainActor
private extension CloudSession {
    func sendGroupContact(_ group: GroupSnapshot, member: String, profileName: String, operation: String) async throws {
        guard let own = identityID else { throw ImportError.invalid }
        let link = operation == "contactDecline" ? "" : try await makeInvitation(name: profileName)
        guard identityID == own else { throw ImportError.invalid }
        try localChange { store in
            guard let current = try store.group(group.id), !current.invited, !current.closed else { throw ImportError.invalid }
            if operation == "contactAsk" {
                guard !current.requestedContacts.contains(member) else { throw ImportError.invalid }
            } else {
                guard let request = group.contactRequests[member], current.contactRequests[member] == request else {
                    throw ImportError.invalid
                }
            }
            try store.groupAction(.init(op: operation, group: group.id, value: link, author: member), own: own, name: profileName)
        }
    }
}
