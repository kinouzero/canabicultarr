import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import AVFoundation
import VisionKit
#endif

struct PairingCodePicker: View {
    @Binding var link: String
    @State private var choosing = false
    @State private var failure: String?
    #if os(iOS)
    @State private var scanning = false
    #endif

    var body: some View {
        #if os(iOS)
        if DataScannerViewController.isSupported {
            Button { startScan() } label: {
                Label(label("scan"), systemImage: "qrcode.viewfinder")
            }
            .sheet(isPresented: $scanning) {
                NavigationStack {
                    PairingScanner { code in
                        scanning = false
                        link = code ?? ""
                        failure = code == nil ? "cameraDenied" : nil
                    }
                    .navigationTitle(label("scan"))
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(label("closeScanner")) { scanning = false }
                        }
                    }
                }
            }
        }
        #endif
        Button { choosing = true } label: {
            Label(label("chooseQR"), webIcon: "image")
        }
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            link = ""
            failure = nil
            Task {
                let code = await Task.detached { PairingImage.read(url) }.value
                guard link.isEmpty else { return }
                if let code { link = code } else { failure = "invalidQR" }
            }
        }
        if let failure, link.isEmpty { Text(label(failure)).foregroundStyle(.red) }
    }

    #if os(iOS)
    private func startScan() {
        Task {
            let allowed = await AVCaptureDevice.requestAccess(for: .video)
            guard allowed && DataScannerViewController.isAvailable else {
                failure = "cameraDenied"
                return
            }
            failure = nil
            scanning = true
        }
    }
    #endif
}

#if os(iOS)
private struct PairingScanner: UIViewControllerRepresentable {
    let finish: (String?) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(finish: finish) }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])],
            recognizesMultipleItems: false, isHighlightingEnabled: true
        )
        scanner.delegate = context.coordinator
        Task { @MainActor in
            do { try scanner.startScanning() } catch { context.coordinator.complete(nil) }
        }
        return scanner
    }

    func updateUIViewController(_ controller: DataScannerViewController, context: Context) {}

    static func dismantleUIViewController(_ controller: DataScannerViewController, coordinator: Coordinator) {
        controller.stopScanning()
        controller.delegate = nil
    }

    @MainActor
    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        private var finish: ((String?) -> Void)?

        init(finish: @escaping (String?) -> Void) { self.finish = finish }

        func complete(_ code: String?) {
            finish?(code)
            finish = nil
        }

        func dataScanner(_ scanner: DataScannerViewController, didAdd items: [RecognizedItem], allItems: [RecognizedItem]) {
            for case .barcode(let barcode) in items {
                if let code = barcode.payloadStringValue {
                    scanner.stopScanning()
                    complete(code)
                    return
                }
            }
        }

        func dataScanner(_ scanner: DataScannerViewController, becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable) {
            complete(nil)
        }
    }
}
#endif
