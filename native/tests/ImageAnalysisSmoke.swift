import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

@main
enum ImageAnalysisSmoke {
    static func main() throws {
        try checkPhoto()
        print("Apple trichome photo and image preview checks passed.")
    }

    private static func checkPhoto() throws {
        let path = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".png")
        defer { try? FileManager.default.removeItem(at: path) }
        let context = CGContext(data: nil, width: 2048, height: 1024, bitsPerComponent: 8, bytesPerRow: 0,
                                space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        context.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 2048, height: 1024))
        let image = context.makeImage()!
        precondition(ImageAnalysis.inspectTrichomes(image) == nil)
        let destination = CGImageDestinationCreateWithURL(path as CFURL, UTType.png.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, image, nil)
        precondition(CGImageDestinationFinalize(destination))

        let photo = ImageAnalysis.photo(at: path)!
        precondition(photo.width == 1280 && photo.height == 640)
        let bytes = try Data(contentsOf: path)
        precondition(ImageAnalysis.uploadPreview(bytes, maxPixels: 2048 * 1024)?.width == 1280)
        precondition(ImageAnalysis.uploadPreview(bytes, maxPixels: 2048 * 1024 - 1) == nil)
        let cameraRoll = ImageAnalysis.photo(bytes)!
        let shapes = ImageAnalysis.inspectTrichomes(cameraRoll)!
        precondition(shapes.stage.isEmpty && !shapes.quality.isEmpty && !shapes.issue.isEmpty)
        precondition(ImageAnalysis.photo(Data("invalid".utf8)) == nil)
    }
}
