import SwiftUI
import SwiftData
import VisionKit

@Model
final class Contact {
    @Attribute(.unique) var fingerprint: String
    var name: String
    var invitation: String

    init(_ invite: Invitation, raw: String) {
        fingerprint = invite.id
        name = invite.name
        invitation = raw
    }
}

@Model
final class SavedMessage {
    var date: Date
    var text: String

    init(_ text: String) {
        date = Date()
        self.text = text
    }
}

@main
struct SubmarineApp: App {
    var body: some Scene {
        WindowGroup { Home() }
            .modelContainer(for: [Contact.self, SavedMessage.self])
    }
}

struct Home: View {
    @Environment(\.modelContext) private var context
    @Query(sort: \Contact.name) private var contacts: [Contact]
    @AppStorage("profileName") private var name = ""
    @State private var pasted = ""
    @State private var generated = ""
    @State private var scanning = false
    @State private var scanned: String?
    @State private var pending: Invitation?
    @State private var pendingRaw = ""
    @State private var error = ""

    var body: some View {
        NavigationStack {
            List {
                NavigationLink("Сохранённое") { SavedMessages() }
                Section("Мой профиль") {
                    TextField("Имя", text: $name)
                        .onChange(of: name) { generated = "" }
                    Button("Создать приглашение") {
                        do { generated = try Invitation.create(name: name, hosts: [], key: ProfileKey.load()) }
                        catch { self.error = error.localizedDescription }
                    }
                    .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || name.utf16.count > 32)
                    if !generated.isEmpty {
                        InvitationQR(link: generated)
                        ShareLink(item: generated) { Label("Поделиться приглашением", systemImage: "square.and.arrow.up") }
                    }
                }
                Section("Добавить контакт") {
                    TextField("Ссылка Submarine", text: $pasted)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("Проверить приглашение") { inspect(pasted) }.disabled(pasted.isEmpty)
                    if DataScannerViewController.isSupported {
                        Button("Сканировать QR-код") { scanning = true }
                    }
                }
                Section("Контакты") {
                    ForEach(contacts) { contact in
                        NavigationLink(contact.name) {
                            Form { Section("Отпечаток ключа") { Text(contact.fingerprint).textSelection(.enabled) } }
                                .navigationTitle(contact.name)
                        }
                    }
                }
            }
            .navigationTitle("Submarine")
            .onOpenURL { inspect($0.absoluteString) }
            .sheet(isPresented: $scanning, onDismiss: {
                guard let scanned else { return }
                self.scanned = nil
                if scanned.isEmpty { error = "Камера недоступна. Можно вставить ссылку вручную." }
                else { inspect(scanned) }
            }) {
                NavigationStack {
                    InvitationScanner { link in scanned = link; scanning = false }
                        .navigationTitle("Коснитесь QR-кода")
                        .toolbar { Button("Закрыть") { scanning = false } }
                }
            }
            .sheet(item: $pending) { invite in
                NavigationStack {
                    Form {
                        Section("Имя") { Text(invite.name) }
                        Section("Отпечаток ключа") { Text(invite.id).textSelection(.enabled) }
                        Button("Сохранить контакт") {
                            if let existing = contacts.first(where: { $0.fingerprint == invite.id }) {
                                existing.name = invite.name
                                existing.invitation = pendingRaw
                            } else { context.insert(Contact(invite, raw: pendingRaw)) }
                            do { try context.save(); pasted = "" }
                            catch { context.rollback(); self.error = error.localizedDescription }
                            pending = nil
                        }
                        Button("Отмена", role: .cancel) { pending = nil }
                    }.navigationTitle("Приглашение")
                }
            }
            .alert("Submarine", isPresented: Binding(get: { !error.isEmpty }, set: { if !$0 { error = "" } })) {
                Button("Закрыть") { error = "" }
            } message: { Text(error) }
        }
    }

    private func inspect(_ input: String) {
        do {
            let raw = input.trimmingCharacters(in: .whitespacesAndNewlines)
            let own = try ProfileKey.load().publicKey.derRepresentation
            let verified = try Invitation.parse(raw, own: Invitation.digest(own))
            pendingRaw = raw
            pending = verified
        } catch { self.error = error.localizedDescription }
    }
}

struct SavedMessages: View {
    @Environment(\.modelContext) private var context
    @Query(sort: \SavedMessage.date, order: .reverse) private var messages: [SavedMessage]
    @State private var draft = ""
    @State private var error = ""

    var body: some View {
        List {
            TextField("Текст сообщения", text: $draft, axis: .vertical)
            Button("Сохранить") {
                context.insert(SavedMessage(draft))
                do { try context.save(); draft = "" }
                catch { context.rollback(); self.error = error.localizedDescription }
            }.disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            if !error.isEmpty { Text(error).foregroundStyle(.red) }
            ForEach(messages) { message in
                VStack(alignment: .leading) {
                    Text(message.text).textSelection(.enabled)
                    Text(message.date.formatted()).font(.caption).foregroundStyle(.secondary)
                }
            }
        }.navigationTitle("Сохранённое")
    }
}
