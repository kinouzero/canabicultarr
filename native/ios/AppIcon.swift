import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

// Flatten the original mark on an opaque canvas before encoding the App Store icon.
let args = CommandLine.arguments
let size = 1024
guard args.count == 4,
      let source = CGImageSourceCreateWithURL(URL(fileURLWithPath: args[1]) as CFURL, nil),
      let mark = CGImageSourceCreateImageAtIndex(source, 0, nil), mark.width == mark.height,
      args[2].count == 7, args[2].hasPrefix("#"), let rgb = UInt32(args[2].dropFirst(), radix: 16),
      let space = CGColorSpace(name: CGColorSpace.sRGB),
      let canvas = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
                            space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else {
    fputs("Expected a square mark, a #RRGGBB background and an output path.\n", stderr)
    exit(1)
}

let bounds = CGRect(x: 0, y: 0, width: size, height: size)
canvas.setFillColor(red: CGFloat(rgb >> 16) / 255, green: CGFloat((rgb >> 8) & 255) / 255,
                    blue: CGFloat(rgb & 255) / 255, alpha: 1)
canvas.fill(bounds)
canvas.interpolationQuality = .high
// Keep the same safe area as the maskable installation icon.
let inset = (bounds.width * 0.09).rounded()
canvas.draw(mark, in: bounds.insetBy(dx: inset, dy: inset))

guard let icon = canvas.makeImage(),
      let png = CGImageDestinationCreateWithURL(URL(fileURLWithPath: args[3]) as CFURL,
                                                UTType.png.identifier as CFString, 1, nil) else {
    fputs("Cannot create the iOS app icon.\n", stderr)
    exit(1)
}
CGImageDestinationAddImage(png, icon, nil)
if !CGImageDestinationFinalize(png) {
    fputs("Cannot save the iOS app icon.\n", stderr)
    exit(1)
}
