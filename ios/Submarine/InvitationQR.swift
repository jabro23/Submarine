import CoreImage.CIFilterBuiltins
import SwiftUI
import VisionKit

struct InvitationQR: View {
    let link: String

    var body: some View {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(link.utf8)
        filter.correctionLevel = "M"
        if let output = filter.outputImage,
           let cg = CIContext().createCGImage(output, from: output.extent) {
            Image(decorative: cg, scale: 1)
                .interpolation(.none).resizable().scaledToFit()
                .padding(20).background(.white)
                .accessibilityLabel("QR-код приглашения")
        }
    }
}

struct InvitationScanner: UIViewControllerRepresentable {
    let receive: (String) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(receive: receive) }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: [.qr])],
                                                isHighlightingEnabled: true)
        scanner.delegate = context.coordinator
        return scanner
    }

    func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
        guard !scanner.isScanning else { return }
        do { try scanner.startScanning() }
        catch { context.coordinator.fail() }
    }

    static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Coordinator) {
        scanner.stopScanning()
    }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let receive: (String) -> Void
        init(receive: @escaping (String) -> Void) { self.receive = receive }

        func fail() { DispatchQueue.main.async { self.receive("") } }

        func dataScanner(_ scanner: DataScannerViewController, didTapOn item: RecognizedItem) {
            if case .barcode(let barcode) = item, let link = barcode.payloadStringValue {
                scanner.stopScanning()
                receive(link)
            }
        }
    }
}
