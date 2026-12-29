import SwiftUI

struct PublicGroupApplicantView: View {
    let preview: PublicGroupPreview
    @ObservedObject var cloud: CloudSession
    let finish: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @AppStorage("profileName") private var name = ""
    @State private var sending = false
    @State private var issue = ""

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                Section("Группа") {
                    LabeledContent("Название", value: preview.descriptor.title)
                    LabeledContent("Владелец", value: preview.descriptor.admin.name)
                    if let expires = preview.expires {
                        LabeledContent("Срок ссылки") { Text(Date(timeIntervalSince1970: Double(expires)), style: .date) }
                    }
                }
                Section {
                    Button("Отправить заявку", systemImage: "paperplane") {
                        sending = true
                        Task {
                            defer { sending = false }
                            do {
                                try await cloud.applyToGroup(preview, name: name)
                                dismiss()
                                finish(preview.descriptor.group)
                            } catch { issue = error.localizedDescription }
                        }
                    }.disabled(sending || !cloud.diskSignedIn || name.isEmpty)
                    if sending { ProgressView("Отправляем заявку") }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                } footer: {
                    Text(cloud.diskSignedIn
                         ? "После одобрения владельцем группа откроется в списке чатов. Добавлять владельца в контакты не нужно."
                         : "Сначала подключите Яндекс Диск в настройках.")
                }
            }
            .navigationTitle("Приглашение в группу")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
        .interactiveDismissDisabled(sending)
    }
}

struct PublicGroupManagementView: View {
    let id: String
    @ObservedObject var cloud: CloudSession
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("profileName") private var name = ""
    @State private var duration = GroupJoinDuration.week
    @State private var hosting: GroupJoinHostingRecord?
    @State private var setup = false
    @State private var reviews: [PublicGroupReview] = []
    @State private var issue = ""
    @State private var busy = false
    @State private var revoke: PublicGroupLink?
    @State private var qr: (link: String, image: CGImage)?

    private var group: GroupSnapshot? { try? cloud.store?.group(id) }
    private var active: PublicGroupLink? { group?.publicLinks?.first(where: \.active) }

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                Section {
                    Button("Настроить сервер приглашений", systemImage: "server.rack") { setup = true }
                    if let hosting { LabeledContent("Адрес", value: hosting.origin) }
                } header: {
                    Text("Сервер приглашений")
                } footer: {
                    Text("Сервер хранит ссылки и зашифрованные заявки. Сообщения группы передаются через Яндекс Диск.")
                }
                Section {
                    if let active {
                        if let qr, qr.link == active.url {
                            InvitationQR(codeImage: qr.image).frame(maxWidth: .infinity)
                        }
                        let link = (try? GroupJoinAddress.parse(active.url))?.appLink ?? active.url
                        Button("Скопировать ссылку", systemImage: "doc.on.doc") { UIPasteboard.general.string = link }
                        ShareLink(item: link) { Label("Поделиться", systemImage: "square.and.arrow.up") }
                        if let expires = active.expires {
                            LabeledContent("Действует до") { Text(Date(timeIntervalSince1970: Double(expires)), style: .date) }
                        }
                        Button(role: .destructive) { revoke = active } label: {
                            Label("Отозвать ссылку", systemImage: "link.badge.minus")
                                .frame(maxWidth: .infinity).contentShape(Rectangle())
                        }
                        .buttonStyle(.borderless)
                        .foregroundStyle(.red)
                        .disabled(busy)
                    } else {
                        SettingsChoices("Срок действия", selection: $duration) {
                            ForEach(GroupJoinDuration.allCases) { Text($0.title).tag($0) }
                        }
                        Button("Создать ссылку", systemImage: "link.badge.plus") {
                            run {
                                guard let hosting else { throw GroupJoinError.server }
                                _ = try await cloud.createGroupLink(group: id, origin: hosting.origin, duration: duration,
                                                                   provision: hosting.provision, name: name)
                            }
                        }.disabled(busy || hosting == nil || !cloud.diskSignedIn)
                    }
                } header: {
                    Text("Ссылка для новых участников").frame(maxWidth: .infinity)
                        .multilineTextAlignment(.center)
                }
                Section {
                    if reviews.isEmpty { Text("Нет ожидающих заявок").foregroundStyle(.secondary) }
                    ForEach(reviews) { review in
                        VStack(alignment: .leading, spacing: 8) {
                            Text(review.guest.name).font(.headline)
                            Text(review.guest.id.prefix(12)).font(.caption.monospaced()).foregroundStyle(.secondary)
                            InvitationReviewActions(approve: { decide(review, approve: true) },
                                                    decline: { decide(review, approve: false) })
                            .disabled(busy || group?.publicDecisions?.contains(where: { $0.id == review.id }) == true)
                        }
                    }
                    Button { run { try await refresh() } } label: {
                        Label("Обновить заявки", systemImage: "arrow.clockwise")
                            .frame(maxWidth: .infinity).contentShape(Rectangle())
                    }
                    .buttonStyle(.borderless)
                    .disabled(busy)
                    if busy { ProgressView().frame(maxWidth: .infinity) }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                } header: {
                    Text("Заявки на вступление").frame(maxWidth: .infinity)
                        .multilineTextAlignment(.center)
                }
            }
            .navigationTitle("Ссылка и заявки")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { dismiss() } } }
            .sheet(isPresented: $setup, onDismiss: { hosting = cloud.groupHosting(for: id) }) {
                if cloud.groupHostingKey(for: id) == id {
                    GroupJoinHostingSettings(group: id, initial: hosting)
                } else {
                    GroupJoinHostingSettings(group: cloud.contactHostingKey, initial: cloud.prepareSharedHosting(), contact: true, shared: true)
                }
            }
            .confirmationDialog("Отозвать ссылку?", isPresented: Binding(get: { revoke != nil }, set: {
                if !$0 { revoke = nil }
            }), titleVisibility: .visible) {
                if let link = revoke {
                    Button("Отозвать", role: .destructive) {
                        run { try await cloud.revokeGroupLink(link, group: id) }
                    }
                }
                Button("Отмена", role: .cancel) {}
            }
            .task(id: active?.url) {
                guard let url = active?.url, let address = try? GroupJoinAddress.parse(url),
                      let image = await InvitationQR.render(address.appLink), !Task.isCancelled else { return }
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) { qr = (url, image) }
            }
            .task {
                hosting = cloud.groupHosting(for: id)
                if let draft = group?.publicLinks?.first(where: \.creating),
                   let previous = GroupJoinDuration(rawValue: draft.duration) { duration = previous }
                while !Task.isCancelled {
                    if !busy, !setup {
                        do { try await refresh() }
                        catch is CancellationError { return }
                        catch { issue = error.localizedDescription }
                    }
                    do { try await Task.sleep(for: .seconds(20)) }
                    catch { return }
                }
            }
        }
    }

    private func refresh() async throws {
        let fetched = try await cloud.groupJoinReviews(group: id)
        guard !Task.isCancelled, fetched != reviews else { return }
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { reviews = fetched }
    }

    private func decide(_ review: PublicGroupReview, approve: Bool) {
        run {
            try await cloud.decideGroupApplication(review, group: id, approve: approve)
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { reviews.removeAll { $0.id == review.id } }
        }
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { busy = true; issue = "" }
        Task {
            defer { withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.24)) { busy = false } }
            do { try await operation() }
            catch { issue = error.localizedDescription }
        }
    }
}

struct ContactReplyInvitationView: View {
    @ObservedObject var cloud: CloudSession
    let version: Int
    @AppStorage("profileName") private var name = ""
    @State private var link: String?
    @State private var qr: CGImage?
    @State private var loading = false
    @State private var issue = ""

    var body: some View {
        OceanSettingsForm {
            Section {
                if let qr { InvitationQR(codeImage: qr).frame(maxWidth: .infinity) }
                if let link {
                    Button("Скопировать ответную ссылку", systemImage: "doc.on.doc") { UIPasteboard.general.string = link }
                    ShareLink(item: link) { Label("Поделиться приглашением", systemImage: "square.and.arrow.up") }
                } else if loading {
                    ProgressView("Создаём приглашение").frame(maxWidth: .infinity)
                } else if version >= 2 && !cloud.diskSignedIn {
                    NavigationLink("Подключить Яндекс Диск") { DiskSettings(cloud: cloud) }
                } else {
                    Button("Создать ответное приглашение") { Task { await generate() } }
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
            } footer: {
                Text("Передайте свою ссылку собеседнику, чтобы ваше имя и ключ появились у него в списке контактов.")
            }
        }
        .navigationTitle("Ответное приглашение")
        .task(id: cloud.diskSignedIn) { if link == nil { await generate() } }
    }

    private func generate() async {
        guard !loading, version < 2 || cloud.diskSignedIn else { return }
        loading = true
        defer { loading = false }
        do {
            let displayName = name
            let raw: String
            if version == 1 {
                raw = try await Task.detached {
                    try Invitation.create(name: displayName, hosts: [], key: ProfileKey.load())
                }.value
            } else {
                raw = try await cloud.makeInvitation(name: displayName, postQuantum: version == 3)
            }
            let image = await InvitationQR.render(raw)
            guard !Task.isCancelled else { return }
            link = raw
            qr = image
        } catch { if !Task.isCancelled { issue = error.localizedDescription } }
    }
}

struct StandardContactInvitationView: View {
    let invite: Invitation
    @ObservedObject var cloud: CloudSession
    @Environment(\.dismiss) private var dismiss
    @State private var saved = false
    @State private var issue = ""

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                Section {
                    LabeledContent("Имя", value: invite.name)
                    LabeledContent("Тип", value: invite.transportTitle)
                }
                Section("Отпечаток ключа") {
                    Text(invite.id).textSelection(.enabled).font(.footnote.monospaced())
                }
                Section {
                    if !saved {
                        Button("Сохранить контакт") {
                            do {
                                try cloud.saveContactInvitation(invite)
                                withAnimation(.easeInOut(duration: 0.22)) { saved = true }
                            } catch { issue = error.localizedDescription }
                        }
                    } else {
                        Label("Контакт сохранён", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                        NavigationLink("Отправить ответное приглашение") {
                            ContactReplyInvitationView(cloud: cloud, version: invite.version)
                        }
                        Button("Готово") { dismiss() }
                    }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                } footer: {
                    Text("Для двусторонней связи обменяйтесь приглашениями. Если владелец отправит публичную контактную ссылку, по ней можно подать обратную заявку.")
                }
            }
            .navigationTitle("Приглашение")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
    }
}

struct PublicContactApplicantView: View {
    let preview: PublicGroupPreview
    @ObservedObject var cloud: CloudSession
    @Environment(\.dismiss) private var dismiss
    @AppStorage("profileName") private var name = ""
    @State private var sending = false
    @State private var issue = ""

    private var current: PublicContactApplication? {
        cloud.contactInvitations.applications.last { $0.descriptor.admin.id == preview.descriptor.admin.id &&
            ($0.application.url == preview.address.link || ["unsent", "pending"].contains($0.application.state)) }
    }

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                Section("Контакт") {
                    LabeledContent("Имя", value: preview.descriptor.admin.name)
                    Text(preview.descriptor.admin.id).font(.footnote.monospaced()).textSelection(.enabled)
                    if let expires = preview.expires {
                        LabeledContent("Срок ссылки") { Text(Date(timeIntervalSince1970: Double(expires)), style: .date) }
                    }
                }
                Section {
                    if !cloud.diskSignedIn {
                        NavigationLink("Подключить Яндекс Диск") { DiskSettings(cloud: cloud) }
                    }
                    if let current { Text(status(current.application.state)).foregroundStyle(.secondary) }
                    if current == nil || current?.application.state == "unsent" {
                        Button("Отправить заявку", systemImage: "paperplane") {
                            sending = true
                            Task {
                                defer { sending = false }
                                do { try await cloud.applyToContact(preview, name: name) }
                                catch { issue = error.localizedDescription }
                            }
                        }.disabled(sending || !cloud.diskSignedIn || name.isEmpty)
                    }
                    if current?.application.state == "pending" {
                        Button("Проверить решение", systemImage: "arrow.clockwise") {
                            Task { await cloud.refreshContactInvitations() }
                        }
                    }
                    if sending { ProgressView("Отправляем заявку").frame(maxWidth: .infinity) }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                } footer: {
                    Text("После одобрения контакт появится у вас и у владельца ссылки. Для подачи заявки собственный сервер не требуется.")
                }
            }
            .navigationTitle("Приглашение в контакты")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
    }

    private func status(_ value: String) -> String {
        switch value {
        case "unsent": "Заявка ждёт отправки"
        case "pending": "Ожидаем подтверждения владельца"
        case "approved": "Заявка принята, контакт добавлен"
        case "declined": "Заявка отклонена"
        default: "Срок ссылки истёк или заявка закрыта"
        }
    }
}

struct PublicContactManagementView: View {
    @ObservedObject var cloud: CloudSession
    var onGenerate: () -> Void = {}
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("profileName") private var name = ""
    @State private var duration = GroupJoinDuration.week
    @State private var hosting: GroupJoinHostingRecord?
    @State private var setup = false
    @State private var serverStatus = "Проверка…"
    private var colors = OceanColors()
    @State private var busy = false
    @State private var issue = ""
    @State private var revoke: PublicGroupLink?
    @State private var qr: CGImage?

    init(cloud: CloudSession, onGenerate: @escaping () -> Void = {}) {
        self.cloud = cloud
        self.onGenerate = onGenerate
        _hosting = State(initialValue: cloud.contactHosting)
    }

    private var active: PublicGroupLink? { cloud.contactInvitations.links.first(where: \.active) }

    var body: some View {
        NavigationStack {
            OceanSettingsForm(standalone: true) {
                Section("Сервер личных контактов") {
                    if let hosting {
                        LabeledContent("Адрес", value: hosting.origin)
                        LabeledContent("Доступность", value: serverStatus)
                        if hosting.user != nil, hosting.token != nil {
                            renewalControls(hosting)
                        }
                    }
                    Button("Настройки PythonAnywhere", systemImage: "server.rack") { setup = true }
                    if !cloud.diskSignedIn { NavigationLink("Подключить Яндекс Диск") { DiskSettings(cloud: cloud) } }
                }
                if hosting != nil || active != nil {
                    linkSection
                }
                if hosting != nil || cloud.hasContactInvitationsToManage {
                    requestsSection
                }
                if hosting == nil {
                    Text("Включите использование общего сервера для личных контактов в настройках PythonAnywhere.")
                        .foregroundStyle(.secondary)
                }
                if !cloud.contactInvitations.applications.isEmpty {
                    Section("Отправленные заявки") {
                        ForEach(cloud.contactInvitations.applications) { item in
                            LabeledContent(item.descriptor.admin.name, value: applicationStatus(item.application.state))
                        }
                    }
                }
                if busy { ProgressView().frame(maxWidth: .infinity) }
                if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                if !cloud.contactInvitationIssue.isEmpty, cloud.contactInvitationIssue != issue {
                    Text(cloud.contactInvitationIssue).foregroundStyle(.secondary)
                }
            }
            .mask {
                VStack(spacing: 0) {
                    LinearGradient(colors: [.clear, .black], startPoint: .top, endPoint: .bottom).frame(height: 12)
                    Color.black
                    LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom).frame(height: 18)
                }
            }
            .task(id: hosting?.origin) {
                guard let current = hosting else { return }
                serverStatus = "Проверка…"
                do {
                    try await PythonAnywhereHosting.check(current.origin, contact: true)
                    guard !Task.isCancelled else { return }
                    serverStatus = "Доступен"
                } catch {
                    guard !Task.isCancelled else { return }
                    serverStatus = "Ошибка проверки"
                }
                if current.token != nil, let updated = try? await cloud.refreshContactHostingExpiry(force: false),
                   !Task.isCancelled { hosting = updated }
            }
            .navigationTitle("Облачное приглашение")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button { dismiss() } label: {
                        Image(systemName: "xmark").font(.body.weight(.semibold))
                            .foregroundStyle(colors.accentForeground)
                            .frame(width: 36, height: 36)
                            .background(colors.accent, in: Circle())
                            .accessibilityLabel("Закрыть")
                    }.buttonStyle(.plain)
                }
            }
            .sheet(isPresented: $setup, onDismiss: { hosting = cloud.contactHosting }) {
                GroupJoinHostingSettings(group: cloud.contactHostingKey, initial: cloud.prepareSharedHosting(), contact: true, shared: true)
            }
            .confirmationDialog("Отозвать ссылку?", isPresented: Binding(get: { revoke != nil }, set: {
                if !$0 { revoke = nil }
            })) {
                if let link = revoke { Button("Отозвать", role: .destructive) { run { try await cloud.revokeContactLink(link) } } }
                Button("Отмена", role: .cancel) {}
            }
            .task(id: active?.url) {
                qr = nil
                if let active, let address = try? GroupJoinAddress.parse(active.url) {
                    let image = await InvitationQR.render(address.appLink)
                    if !Task.isCancelled { withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) { qr = image } }
                }
            }
            .task {
                hosting = cloud.contactHosting
                if let draft = cloud.contactInvitations.links.first(where: \.creating),
                   let previous = GroupJoinDuration(rawValue: draft.duration) { duration = previous }
                await cloud.refreshContactInvitations()
            }
        }
    }

    @ViewBuilder private func renewalControls(_ record: GroupJoinHostingRecord) -> some View {
        LabeledContent("Срок действия", value: record.expiry?.formatted(date: .abbreviated, time: .omitted) ?? "Уточняется")
        Button("Проверить срок действия сервера") {
            run { hosting = try await cloud.refreshContactHostingExpiry() }
        }.buttonStyle(OceanProminentActionStyle()).disabled(busy)
        Toggle("Автоматическое продление", isOn: Binding(
            get: { hosting?.automaticRenewalDays != nil },
            set: { changeInterval($0 ? 20 : nil) }))
        if let days = record.automaticRenewalDays {
            Stepper("Каждые \(days) дн.", value: Binding(
                get: { hosting?.automaticRenewalDays ?? 20 },
                set: { changeInterval($0) }), in: 1...30)
            if record.webSessionConfirmedAt == nil {
                Button("Войти для автопродления") { setup = true }
            }
        }
        if let issue = record.renewalIssue { Text(issue).foregroundStyle(.orange) }
    }

    private func changeInterval(_ days: Int?) {
        guard var current = cloud.contactHosting, current.origin == hosting?.origin else { return }
        current.automaticRenewalDays = days
        current.nextRenewal = days.map { Date.now.addingTimeInterval(Double($0) * 86400) }
        current.lastRenewalAttempt = nil
        current.renewalIssue = nil
        do {
            try current.save(group: cloud.contactHostingKey)
            hosting = current
            PushNotifications.shared.scheduleRefresh()
        } catch { issue = error.localizedDescription }
    }

    @ViewBuilder private var linkSection: some View {
        Section {
            if let active, let address = try? GroupJoinAddress.parse(active.url) {
                if let qr { InvitationQR(codeImage: qr).frame(maxWidth: .infinity) }
                Button("Скопировать ссылку", systemImage: "doc.on.doc") { UIPasteboard.general.string = address.appLink }
                ShareLink(item: address.appLink) { Label("Поделиться приглашением", systemImage: "square.and.arrow.up") }
                if let expires = active.expires {
                    LabeledContent("Срок действия") { Text(Date(timeIntervalSince1970: Double(expires)), style: .date) }
                    Toggle("Автоматически принимать по моей ссылке", isOn: Binding(
                        get: { cloud.contactInvitations.automatic },
                        set: { value in
                            do { try cloud.setAutomaticContactApproval(value) }
                            catch { issue = error.localizedDescription }
                        }))
                }
                Button("Отозвать ссылку", systemImage: "link.badge.minus", role: .destructive) { revoke = active }
                    .disabled(busy)
            } else {
                SettingsChoices("Срок действия", selection: $duration) {
                    ForEach(GroupJoinDuration.allCases) { Text($0.title).tag($0) }
                }
                Button("Создать облачное приглашение", systemImage: "link.badge.plus") {
                    run { _ = try await cloud.createContactLink(duration: duration, name: name); onGenerate() }
                }.disabled(busy || hosting == nil || !cloud.diskSignedIn)
            }
        } header: {
            Text("Двусторонняя ссылка")
        } footer: {
            Text("Заявки по ссылке приходят в Submarine. После принятия контакты появятся у обоих участников.")
        }
    }

    @ViewBuilder private var requestsSection: some View {
        Section("Заявки в контакты") {
            Button("Обновить заявки", systemImage: "arrow.clockwise") { Task { await cloud.refreshContactInvitations() } }
            ForEach(cloud.pendingContactReviews) { review in
                VStack(alignment: .leading, spacing: 8) {
                    Text(review.guest.name).font(.headline)
                    Text(review.guest.id).font(.caption.monospaced()).foregroundStyle(.secondary)
                    InvitationReviewActions(approvalEnabled: cloud.diskSignedIn,
                                            approve: { run { try await cloud.decideContactApplication(review, approve: true) } },
                                            decline: { run { try await cloud.decideContactApplication(review, approve: false) } })
                        .disabled(busy)
                }
            }
            ForEach(cloud.contactInvitations.decisions) { decision in
                Label(decision.review.guest.name + " · решение в очереди", systemImage: "clock")
                    .foregroundStyle(.secondary)
            }
            if cloud.pendingContactReviews.isEmpty && cloud.contactInvitations.decisions.isEmpty {
                Text("Новых заявок нет").foregroundStyle(.secondary)
            }
        }
    }

    private func applicationStatus(_ state: String) -> String {
        switch state {
        case "unsent": "В очереди"
        case "pending": "Ожидает подтверждения"
        case "approved": "Принята"
        case "declined": "Отклонена"
        default: "Закрыта"
        }
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        issue = ""
        Task {
            defer { busy = false }
            do { try await operation() }
            catch { issue = error.localizedDescription }
        }
    }
}

struct IncomingInvitationRequestsView: View {
    @ObservedObject var cloud: CloudSession
    let groups: [GroupSnapshot]
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var reviews: [String: [PublicGroupReview]] = [:]
    @State private var busy = Set<String>()
    @State private var refreshing = false
    @State private var issue = ""

    init(cloud: CloudSession, groups: [GroupSnapshot]) {
        self.cloud = cloud
        self.groups = groups
    }

    private var reviewedGroups: [GroupSnapshot] {
        groups.filter { $0.owner == cloud.identityID && !$0.closed && (cloud.groupJoinReviewCounts[$0.id, default: 0] > 0 || !(reviews[$0.id] ?? []).isEmpty) }
    }

    var body: some View {
        NavigationStack {
            OceanSettingsForm(standalone: true) {
                if !cloud.pendingContactReviews.isEmpty {
                    Section("Заявки в контакты") {
                        ForEach(cloud.pendingContactReviews) { review in
                            requestCard(review, group: nil)
                        }
                    }
                }
                ForEach(reviewedGroups, id: \.id) { group in
                    Section(group.title) {
                        ForEach(reviews[group.id] ?? []) { review in
                            requestCard(review, group: group.id)
                        }
                    }
                }
                if refreshing {
                    ProgressView("Обновляем заявки").frame(maxWidth: .infinity)
                } else if cloud.pendingContactReviews.isEmpty && reviews.values.allSatisfy(\.isEmpty) {
                    ContentUnavailableView("Нет новых заявок", systemImage: "person.badge.plus")
                }
                if !issue.isEmpty { Text(issue).font(.footnote).foregroundStyle(.secondary) }
                Button("Обновить заявки", systemImage: "arrow.clockwise") { Task { await refresh() } }
                    .buttonStyle(OceanProminentActionStyle()).disabled(refreshing)
            }
            .navigationTitle("Входящие заявки")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Готово") { dismiss() } } }
            .task { await refresh() }
            .onChange(of: cloud.groupJoinReviewCounts) { _, _ in
                Task { await refresh() }
            }
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: cloud.pendingContactReviews.count)
        }
    }

    private func requestCard(_ review: PublicGroupReview, group: String?) -> some View {
        let id = (group ?? "contacts") + "/" + review.id
        return InvitationRequestCard(name: review.guest.name,
                                     subtitle: group == nil ? "Просит добавить в контакты" : "Просит вступить в группу",
                                     pending: busy.contains(id), approvalEnabled: cloud.diskSignedIn,
                                     approve: { decide(review, group: group, approve: true) },
                                     decline: { decide(review, group: group, approve: false) })
    }

    private func refresh() async {
        guard !refreshing else { return }
        refreshing = true
        defer { refreshing = false }
        await cloud.refreshContactInvitations()
        for group in reviewedGroups {
            do { reviews[group.id] = try await cloud.groupJoinReviews(group: group.id) }
            catch { issue = error.localizedDescription }
        }
    }

    private func decide(_ review: PublicGroupReview, group: String?, approve: Bool) {
        let id = (group ?? "contacts") + "/" + review.id
        guard busy.insert(id).inserted else { return }
        Task {
            defer { busy.remove(id) }
            do {
                if let group {
                    try await cloud.decideGroupApplication(review, group: group, approve: approve)
                    withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) {
                        reviews[group]?.removeAll { $0.id == review.id }
                    }
                } else { try await cloud.decideContactApplication(review, approve: approve) }
            } catch { issue = error.localizedDescription }
        }
    }
}

// Keep the full action titles on one line, including in narrow split-screen forms.
struct InvitationReviewActions: View {
    var approvalEnabled = true
    let approve: () -> Void
    let decline: () -> Void
    private var colors = OceanColors()

    init(approvalEnabled: Bool = true, approve: @escaping () -> Void, decline: @escaping () -> Void) {
        self.approvalEnabled = approvalEnabled
        self.approve = approve
        self.decline = decline
    }

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                approval(fixedWidth: true)
                rejection(fixedWidth: true)
            }
            VStack(spacing: 8) {
                approval(fixedWidth: false)
                rejection(fixedWidth: false)
            }
        }
    }

    private func approval(fixedWidth: Bool) -> some View {
        Button(action: approve) {
            actionLabel("Одобрить", icon: "checkmark", fixedWidth: fixedWidth)
                .background(colors.raised.mix(with: .green, by: 0.30), in: RoundedRectangle(cornerRadius: 12))
        }
        .buttonStyle(.borderless)
        .disabled(!approvalEnabled)
        .opacity(approvalEnabled ? 1 : 0.5)
    }

    private func rejection(fixedWidth: Bool) -> some View {
        Button(role: .destructive, action: decline) {
            actionLabel("Отклонить", icon: "xmark", fixedWidth: fixedWidth)
                .oceanGlass(in: RoundedRectangle(cornerRadius: 12), tint: colors.raised.mix(with: .red, by: 0.22), role: .control)
        }
        .buttonStyle(.borderless)
    }

    private func actionLabel(_ title: String, icon: String, fixedWidth: Bool) -> some View {
        HStack(spacing: 6) {
            Image(systemName: icon)
            Text(title).lineLimit(1).minimumScaleFactor(0.75)
        }
        .font(colors.font(.subheadline, weight: .semibold))
        .foregroundStyle(colors.foreground)
        .fixedSize(horizontal: fixedWidth, vertical: false)
        .padding(.horizontal, 8)
        .frame(maxWidth: .infinity, minHeight: 44)
        .contentShape(RoundedRectangle(cornerRadius: 12))
    }
}

struct InvitationRequestCard: View {
    let name: String
    let subtitle: String
    let pending: Bool
    let approvalEnabled: Bool
    let approve: () -> Void
    let decline: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    private var colors = OceanColors()

    init(name: String, subtitle: String, pending: Bool, approvalEnabled: Bool,
         approve: @escaping () -> Void, decline: @escaping () -> Void) {
        self.name = name
        self.subtitle = subtitle
        self.pending = pending
        self.approvalEnabled = approvalEnabled
        self.approve = approve
        self.decline = decline
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                Image(systemName: "person.fill")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(colors.accent)
                    .frame(width: 40, height: 40)
                    .background(colors.avatarSurface, in: Circle())
                VStack(alignment: .leading, spacing: 3) {
                    Text(name).font(colors.font(.headline, weight: .semibold))
                    Text(subtitle).font(colors.font(.footnote)).foregroundStyle(colors.secondary)
                }
            }
            if pending {
                ProgressView("Отправляем ответ…").frame(maxWidth: .infinity, minHeight: 44)
            } else {
                InvitationReviewActions(approvalEnabled: approvalEnabled, approve: approve, decline: decline)
            }
        }
        .padding(.vertical, 6)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: pending)
    }
}
