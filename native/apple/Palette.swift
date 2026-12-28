import Foundation

struct PaletteRGB: Equatable, Sendable {
    let red, green, blue: Double

    init?(_ value: String) {
        let digits = value.hasPrefix("#") ? value.dropFirst() : value[...]
        guard digits.utf8.count == 6, digits.allSatisfy(\.isHexDigit), let rgb = Int(digits, radix: 16) else { return nil }
        red = Double(rgb >> 16) / 255
        green = Double((rgb >> 8) & 255) / 255
        blue = Double(rgb & 255) / 255
    }

    init(red: Double, green: Double, blue: Double) {
        self.red = max(0, min(1, red))
        self.green = max(0, min(1, green))
        self.blue = max(0, min(1, blue))
    }

    var hex: String {
        func byte(_ value: Double) -> Int { Int((value * 255).rounded()) }
        return String(format: "#%02X%02X%02X", byte(red), byte(green), byte(blue))
    }

    var luminance: Double {
        func linear(_ value: Double) -> Double {
            value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linear(red) + 0.7152 * linear(green) + 0.0722 * linear(blue)
    }

    func contrast(with other: PaletteRGB) -> Double {
        let a = luminance, b = other.luminance
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    func blended(with other: PaletteRGB, amount: Double) -> PaletteRGB {
        func mix(_ a: Double, _ b: Double) -> Double { a + (b - a) * amount }
        return PaletteRGB(red: mix(red, other.red), green: mix(green, other.green), blue: mix(blue, other.blue))
    }
}

struct PaletteSwatches: Equatable, Sendable {
    var accent, canvas, surface: String

    var colors: (accent: PaletteRGB, canvas: PaletteRGB, surface: PaletteRGB)? {
        guard let accent = PaletteRGB(accent), let canvas = PaletteRGB(canvas), let surface = PaletteRGB(surface)
        else { return nil }
        return (accent, canvas, surface)
    }

    func issue(dark: Bool) -> String? {
        guard let colors else { return "paletteInvalid" }
        for background in [colors.canvas, colors.surface] {
            if dark ? background.luminance > 0.08 : background.luminance < 0.65 { return "paletteContrast" }
        }
        return nil
    }

    func resolved(dark: Bool) -> (accent: PaletteRGB, canvas: PaletteRGB, surface: PaletteRGB)? {
        guard issue(dark: dark) == nil, let colors else { return nil }
        let edge: Double = dark ? 1 : 0
        let target = PaletteRGB(red: edge, green: edge, blue: edge)
        // The dashboard draws its selected panels with a 12% accent overlay.
        for step in 0...32 {
            let accent = colors.accent.blended(with: target, amount: Double(step) / 32)
            if accent.contrast(with: colors.canvas) >= 4.5,
               accent.contrast(with: colors.surface) >= 4.5,
               accent.contrast(with: colors.surface.blended(with: accent, amount: 0.12)) >= 4.5 {
                return (accent, colors.canvas, colors.surface)
            }
        }
        return nil
    }
}

struct CustomPalette: RawRepresentable, Equatable, Sendable {
    static let storageKey = "nativeCustomPalette"
    var light = PaletteSwatches(accent: "#607B45", canvas: "#F6F8F3", surface: "#FFFFFF")
    var dark = PaletteSwatches(accent: "#9BBF7F", canvas: "#111812", surface: "#1B241D")

    init() {}

    // Persist the six chosen colors together, never the contrast-adjusted accent.
    init?(rawValue: String) {
        guard rawValue.utf8.count <= 47 else { return nil }
        let values = rawValue.split(separator: ",", omittingEmptySubsequences: false)
        guard values.count == 6 else { return nil }
        let colors = values.compactMap { PaletteRGB(String($0))?.hex }
        guard colors.count == 6 else { return nil }
        light = PaletteSwatches(accent: colors[0], canvas: colors[1], surface: colors[2])
        dark = PaletteSwatches(accent: colors[3], canvas: colors[4], surface: colors[5])
        guard light.issue(dark: false) == nil, dark.issue(dark: true) == nil else { return nil }
    }

    var rawValue: String {
        [light.accent, light.canvas, light.surface, dark.accent, dark.canvas, dark.surface].joined(separator: ",")
    }
}
