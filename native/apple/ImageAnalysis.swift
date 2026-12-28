import CanabicultarrEngine
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

struct ImageAnalysis: Decodable, Sendable {
    let clear, milky, amber, unknown: Int
    let issue, quality, stage: String
    struct Marker: Decodable, Sendable {
        let x, y, radius: CGFloat
        let rgb: Int
    }
    let heads: [Marker]

    static func photo(at url: URL) -> CGImage? {
        let granted = url.startAccessingSecurityScopedResource()
        defer { if granted { url.stopAccessingSecurityScopedResource() } }
        guard url.isFileURL,
              let info = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
              info.isRegularFile == true, let size = info.fileSize, size <= maxBytes else { return nil }
        return thumbnail(CGImageSourceCreateWithURL(url as CFURL, nil))
    }

    static func photo(_ data: Data?) -> CGImage? {
        guard let data, data.count <= maxBytes else { return nil }
        return thumbnail(CGImageSourceCreateWithData(data as CFData, nil))
    }

    static func uploadPreview(_ data: Data, maxPixels: Int = 16_000_000) -> CGImage? {
        guard data.count <= 2_097_152,
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let type = CGImageSourceGetType(source),
              [UTType.jpeg, .png, .webP].contains(where: { $0.identifier == type as String }),
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = info[kCGImagePropertyPixelWidth] as? Int, width > 0,
              let height = info[kCGImagePropertyPixelHeight] as? Int, height > 0,
              width <= maxPixels / height else { return nil }
        return thumbnail(source)
    }

    private static let maxBytes = 32 * 1024 * 1024

    private static func thumbnail(_ source: CGImageSource?) -> CGImage? {
        guard let source else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 1280,
            kCGImageSourceShouldCacheImmediately: true
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    static func inspectTrichomes(_ image: CGImage) -> Self? {
        let width = image.width, height = image.height
        guard (1...1280).contains(width), (1...1280).contains(height),
              let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: width, height: height,
                                     bitsPerComponent: 8, bytesPerRow: width * 4, space: space,
                                     bitmapInfo: CGBitmapInfo.byteOrder32Big.rawValue |
                                         CGImageAlphaInfo.premultipliedLast.rawValue),
              let bytes = context.data else { return nil }
        let bounds = CGRect(x: 0, y: 0, width: width, height: height)
        context.setFillColor(gray: 0, alpha: 1)
        context.fill(bounds)
        context.draw(image, in: bounds)
        return withExtendedLifetime(context) {
            guard let raw = cana_v1_image(bytes.assumingMemoryBound(to: UInt8.self), Int32(width * height * 4),
                                          Int32(width), Int32(height), 1) else { return nil }
            defer { cana_v1_free(raw) }
            return try? JSONDecoder().decode(Self.self, from: Data(bytes: raw, count: strlen(raw)))
        }
    }
}
