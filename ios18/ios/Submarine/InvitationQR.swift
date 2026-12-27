import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI
import Vision
import VisionKit

struct InvitationQR: View {
    let codeImage: CGImage
    @State private var expanded = false

    var body: some View {
        Button { expanded = true } label: {
            VStack(spacing: 8) {
                qrCode.frame(maxWidth: 340)
                Label("Развернуть QR-код", systemImage: "arrow.up.left.and.arrow.down.right")
                    .font(.footnote.weight(.medium))
            }.frame(maxWidth: .infinity)
        }.buttonStyle(.borderless)
            .accessibilityLabel("Развернуть QR-код приглашения")
            .fullScreenCover(isPresented: $expanded) {
                GeometryReader { geometry in
                    VStack(spacing: 12) {
                        HStack {
                            Spacer()
                            Button { expanded = false } label: {
                                Label("Закрыть", systemImage: "xmark.circle.fill").font(.headline)
                            }.buttonStyle(OceanProminentActionStyle())
                        }
                        Spacer(minLength: 0)
                        qrCode.frame(width: max(0, min(geometry.size.width - 16, geometry.size.height - 70)),
                                     height: max(0, min(geometry.size.width - 16, geometry.size.height - 70)))
                        Spacer(minLength: 0)
                    }.padding(8)
                }.background(OceanBackground().ignoresSafeArea())
            }
    }

    private var qrCode: some View {
        Image(decorative: codeImage, scale: 1)
            .interpolation(.none).resizable().scaledToFit()
            .padding(16).background(.white, in: RoundedRectangle(cornerRadius: 12))
            .accessibilityHidden(true)
    }

    static func render(_ link: String) async -> CGImage? {
        await Task.detached(priority: .userInitiated) {
            let filter = CIFilter.qrCodeGenerator()
            filter.message = Data(link.utf8)
            filter.correctionLevel = link.utf8.count > 1500 ? "L" : "M"
            guard let output = filter.outputImage else { return nil as CGImage? }
            let context = CIContext(options: [.useSoftwareRenderer: true])
            return context.createCGImage(output, from: output.extent)
        }.value
    }

    nonisolated static func supported(_ raw: String) -> Bool {
        raw.hasPrefix(Invitation.prefix) || (try? GroupJoinAddress.parse(raw)) != nil
    }

    static func read(_ image: Data) async throws -> String? {
        guard image.count <= 30 * 1024 * 1024 else { return nil }
        return try await Task.detached(priority: .userInitiated) {
            let request = VNDetectBarcodesRequest()
            request.symbologies = [.qr]
            try VNImageRequestHandler(data: image).perform([request])
            return request.results?.compactMap(\.payloadStringValue)
                .first(where: supported)
        }.value
    }
}

struct MyInvitation: View {
    @ObservedObject var cloud: CloudSession
    var onGenerate: () -> Void = {}
    @AppStorage("profileName") private var name = ""
    @State private var generated: Generated?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private struct Generated {
        let link: String
        let image: CGImage?
    }
    @State private var issue = ""
    @State private var copied = false
    @State private var request: Kind?
    @State private var showContactInvitations = false

    private enum Kind { case postQuantum, cloud, local }

    var body: some View {
        OceanSettingsForm {
            if cloud.contactHosting != nil {
                Section {
                    Button("Создать двустороннее облачное приглашение", systemImage: "person.2.badge.plus") {
                        showContactInvitations = true
                    }
                    if !cloud.pendingContactReviews.isEmpty {
                        Button("Заявки в контакты (\(cloud.pendingContactReviews.count))", systemImage: "person.badge.clock") {
                            showContactInvitations = true
                        }
                    }
                } footer: {
                    Text("После одобрения заявки контакты появляются у обеих сторон.")
                }
            }
            Section {
                Button("Создать постквантовое приглашение v3 · ручной обмен", systemImage: "lock.shield") { request = .postQuantum }
                    .disabled(request != nil || !validName || cloud.account?.publicURL.isEmpty != false)
                Button("Создать облачное приглашение v2 · ручной обмен") { request = .cloud }
                    .disabled(request != nil || !validName || cloud.account?.publicURL.isEmpty != false)
                Button("Создать прямое приглашение v1") { request = .local }
                    .disabled(request != nil || !validName)
                if request != nil {
                    VStack(spacing: 8) {
                        ProgressView()
                        Text("Создаём приглашение")
                            .multilineTextAlignment(.center)
                    }
                    .frame(maxWidth: .infinity, alignment: .center)
                    .accessibilityElement(children: .combine)
                }
            } footer: {
                Text("Для двусторонней связи обменяйтесь обычными приглашениями. Публичные облачные ссылки с обратными заявками доступны после настройки сервера личных контактов в быстрых настройках.")
            }
            if let generated {
                Section {
                    if let image = generated.image {
                        InvitationQR(codeImage: image).frame(maxWidth: .infinity)
                    } else {
                        Text("Для этого приглашения доступна ссылка.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    Button(copied ? "Ссылка скопирована" : "Скопировать ссылку",
                           systemImage: copied ? "checkmark" : "doc.on.doc") {
                        UIPasteboard.general.string = generated.link
                        copied = true
                    }
                    ShareLink(item: generated.link) {
                        Label("Поделиться приглашением", systemImage: "square.and.arrow.up")
                    }
                }
            }
            if !issue.isEmpty { Text(issue).foregroundStyle(.red) }
        }
        .navigationTitle("Моё приглашение")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showContactInvitations) {
            PublicContactManagementView(cloud: cloud, onGenerate: onGenerate)
        }
        .onChange(of: cloud.settingsVersion) { request = nil; generated = nil; copied = false }
        .task(id: request) {
            guard let request else { return }
            await generate(request)
        }
    }

    private var validName: Bool { (1...32).contains(name.trimmingCharacters(in: .whitespacesAndNewlines).utf16.count) }

    private func generate(_ kind: Kind) async {
        issue = ""
        copied = false
        let displayName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            let link: String
            switch kind {
            case .postQuantum:
                link = try await cloud.makeInvitation(name: displayName, postQuantum: true)
            case .cloud:
                link = try await cloud.makeInvitation(name: displayName)
            case .local:
                link = try await Task.detached(priority: .userInitiated) {
                    try Invitation.create(name: displayName, hosts: [], key: ProfileKey.load())
                }.value
            }
            let image = await InvitationQR.render(link)
            guard !Task.isCancelled else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) {
                generated = Generated(link: link, image: image)
                request = nil
            }
            onGenerate()
        } catch {
            if !Task.isCancelled {
                issue = error.localizedDescription
                request = nil
            }
        }
    }

}

struct InvitationScanner: UIViewControllerRepresentable {
    let receive: (String) -> Void

    static func authorizationIssue() async -> String? {
        guard DataScannerViewController.isSupported else {
            return "Камера для QR-кодов недоступна на этом устройстве."
        }
        let allowed = await AVCaptureDevice.requestAccess(for: .video)
        guard allowed else { return "Разрешите Submarine доступ к камере в настройках iOS." }
        return DataScannerViewController.isAvailable ? nil : "Камера сейчас недоступна."
    }

    func makeCoordinator() -> Coordinator { Coordinator(receive: receive) }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: [.qr])],
                                                isHighlightingEnabled: true)
        scanner.delegate = context.coordinator
        return scanner
    }

    func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
        guard !scanner.isScanning, !context.coordinator.finished else { return }
        do { try scanner.startScanning() }
        catch { context.coordinator.fail() }
    }

    static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Coordinator) {
        scanner.stopScanning()
    }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let receive: (String) -> Void
        private(set) var finished = false

        init(receive: @escaping (String) -> Void) { self.receive = receive }

        func fail() {
            guard !finished else { return }
            finished = true
            DispatchQueue.main.async { self.receive("") }
        }

        func dataScanner(_ scanner: DataScannerViewController, didAdd addedItems: [RecognizedItem],
                         allItems: [RecognizedItem]) {
            guard !finished else { return }
            for item in addedItems {
                guard case .barcode(let barcode) = item, let link = barcode.payloadStringValue,
                      InvitationQR.supported(link) else { continue }
                finished = true
                scanner.stopScanning()
                receive(link)
                return
            }
        }

        func dataScanner(_ scanner: DataScannerViewController, becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable) {
            fail()
        }
    }
}
