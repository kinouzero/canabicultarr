import SwiftUI

/// The web catalog is compiled into Assets.car. Platform-specific actions can still use SF Symbols.
struct WebIcon: View {
    private let name: String
    private let size: CGFloat

    // The icon carries the accessible title when SwiftUI uses an icon-only Label.
    private let decorative: Bool

    nonisolated init(_ name: String, size: CGFloat = 18, decorative: Bool = true) {
        self.name = name
        self.size = size
        self.decorative = decorative
    }

    private var vector: Image? {
        #if os(iOS)
        UIImage(named: "web-" + name).map { Image(uiImage: $0) }
        #else
        NSImage(named: "web-" + name).map { Image(nsImage: $0) }
        #endif
    }

    var body: some View {
        Group {
            if let vector {
                vector.renderingMode(.template).resizable().scaledToFit()
            } else {
                Image(systemName: name).font(.system(size: size * 0.9))
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(decorative)
    }

    // StageOptions sends the same symbol to clients with and without a vector catalog.
    private static let stageSymbols = [
        "🌰": "seed", "🌱": "sprout", "🌿": "leaf", "🌸": "flower", "🪴": "pot",
        "✂️": "scissors", "🧺": "harvest", "👕": "hanger", "🗄️": "rack", "🫙": "jar",
        "⏳": "hourglass", "📦": "archive", "🕒": "clock", "💧": "water", "💦": "humidity",
        "💡": "light", "🌀": "fan", "🚰": "pump", "📡": "sensor", "🗃️": "box",
        "📷": "camera", "📓": "journal", "💬": "message", "🔔": "bell", "🔄": "refresh", "➡️": "arrow",
    ]

    nonisolated static func stock(_ type: String) -> String {
        switch type {
        case "stockSeed", "serverTypeSeeds": "seed"
        case "stockPot", "serverTypeContainer": "pot"
        case "stockFertilizer", "serverTypeFertilizer": "ph"
        case "stockSoil", "serverTypeSubstrate": "substrate"
        default: "box"
        }
    }

    static func phase(_ key: String, custom: String? = nil) -> String {
        if let custom {
            if let icon = stageSymbols[custom] { return icon }
            if stageSymbols.values.contains(custom) { return custom }
        }
        return switch key {
        case "planned": "clock"
        case "sowing": "seed"
        case "germination", "cutting": "sprout"
        case "growth": "leaf"
        case "flowering": "flower"
        case "hanging_drying": "hanger"
        case "rack_drying": "rack"
        case "curing": "jar"
        case "maturation": "hourglass"
        case "archived": "archive"
        case "flush": "water"
        default: "refresh"
        }
    }

    static func action(_ key: String) -> String {
        let prefix = "plantEvent_"
        let action = key.hasPrefix(prefix) ? String(key.dropFirst(prefix.count)) : key
        return switch action {
        case "sow": "seed"
        case "plant": "sprout"
        case "harvest": "harvest"
        case "repot_growth", "repot_flowering": "pot"
        case "transfer_to_rack": "rack"
        case "transfer_to_containers": "jar"
        case "start_maturation", "matured": "hourglass"
        case "archive": "archive"
        default: "leaf"
        }
    }
}

extension Label where Title == Text, Icon == WebIcon {
    init(_ title: String, webIcon: String, size: CGFloat = 17) {
        self.init { Text(verbatim: title) } icon: { WebIcon(webIcon, size: size, decorative: false) }
    }
}
