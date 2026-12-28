import CoreImage
import Foundation
import ImageIO

enum SharingQR {
    static func image(origin: String, code: String) -> CIImage? {
        let generator = CIFilter(name: "CIQRCodeGenerator")
        generator?.setValue(Data("\(origin)/#native-pairing=\(code)".utf8), forKey: "inputMessage")
        guard let qr = generator?.outputImage?.transformed(by: CGAffineTransform(scaleX: 9, y: 9)) else { return nil }
        return qr.composited(over: CIImage(color: .white).cropped(to: qr.extent.insetBy(dx: -40, dy: -40)))
    }
}

enum PairingImage {
    static func read(_ url: URL) -> String? {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard url.isFileURL,
              let info = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
              info.isRegularFile == true, let size = info.fileSize, (1...10_485_760).contains(size),
              let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 1600,
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        let reader = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        guard let codes = reader?.features(in: CIImage(cgImage: image)), codes.count == 1,
              let code = codes.first as? CIQRCodeFeature else { return nil }
        return code.messageString
    }
}
