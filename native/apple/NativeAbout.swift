import ImageIO
import SwiftUI

// The native bundles ship standalone PNG files outside the asset catalog.
extension Image {
    private static let lightLogo = loadLogo("app-192-light")
    private static let darkLogo = loadLogo("app-192")

    private static func loadLogo(_ name: String) -> CGImage? {
        guard let url = Bundle.main.url(forResource: name, withExtension: "png"),
              let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
        return CGImageSourceCreateImageAtIndex(source, 0, nil)
    }

    static func appLogo(_ scheme: ColorScheme) -> Image {
        guard let image = scheme == .dark ? darkLogo : lightLogo else { return Image(systemName: "leaf") }
        return Image(decorative: image, scale: 1)
    }
}

enum NativeAppearance: String, CaseIterable {
    case system, light, dark

    var colorScheme: ColorScheme? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }

    var symbol: String {
        switch self {
        case .system: "circle.lefthalf.filled"
        case .light: "sun"
        case .dark: "moon"
        }
    }

    var title: String {
        switch self {
        case .system: "themeSystem"
        case .light: "themeLight"
        case .dark: "themeDark"
        }
    }
}

enum NativePalette: String, CaseIterable {
    case botanical, ocean, terracotta, slate, custom

    var title: String { "palette" + rawValue.capitalized }

    // Web accent colors in light mode, lighter focus colors on dark surfaces.
    func colors(_ scheme: ColorScheme, custom: CustomPalette) -> AppliedPalette.Colors {
        let dark = scheme == .dark
        if self == .custom, let colors = (dark ? custom.dark : custom.light).resolved(dark: dark) {
            return (colors.accent.color, colors.canvas.color, colors.surface.color)
        }
        let values: (Int, Int, Int) = switch (self, dark) {
        case (.botanical, false), (.custom, false): (0x607b45, 0xf6f8f3, 0xffffff)
        case (.botanical, true), (.custom, true): (0x9bbf7f, 0x111812, 0x1b241d)
        case (.ocean, false): (0x256c94, 0xf2f7fb, 0xffffff)
        case (.ocean, true): (0x7fbfe2, 0x0e1922, 0x172733)
        case (.terracotta, false): (0xa65539, 0xfaf5f1, 0xfffdfb)
        case (.terracotta, true): (0xe8ac86, 0x211713, 0x2d211b)
        case (.slate, false): (0x586681, 0xf4f5f7, 0xffffff)
        case (.slate, true): (0xa3b8db, 0x141820, 0x1e2530)
        }
        func rgb(_ hex: Int, intensity: Double = 1) -> Color {
            let scale = intensity / 255
            return Color(red: Double(hex >> 16) * scale, green: Double((hex >> 8) & 255) * scale,
                         blue: Double(hex & 255) * scale)
        }
        // Keep small text readable even inside selected tiles with a tinted background.
        return (rgb(values.0, intensity: scheme == .light ? 0.8 : 1), rgb(values.1), rgb(values.2))
    }
}

struct AppliedPalette: Sendable {
    typealias Colors = (accent: Color, canvas: Color, surface: Color)
    private let light, dark: Colors

    init(_ selection: NativePalette, custom: CustomPalette) {
        light = selection.colors(.light, custom: custom)
        dark = selection.colors(.dark, custom: custom)
    }

    func colors(_ scheme: ColorScheme) -> Colors { scheme == .dark ? dark : light }
}

extension EnvironmentValues {
    @Entry var nativePalette: AppliedPalette = AppliedPalette(.botanical, custom: CustomPalette())
}

struct AppearanceMenu: View {
    @Binding var appearance: NativeAppearance
    @AppStorage("nativePalette") private var palette: NativePalette = .botanical
    @AppStorage(CustomPalette.storageKey) private var custom = CustomPalette()
    @State private var editingPalette = false
    @Bindable private var language = LanguagePreference.shared
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        Menu {
            Picker(label("appearance"), selection: $appearance) {
                ForEach(NativeAppearance.allCases, id: \.self) { mode in
                    Label(label(mode.title), webIcon: mode.symbol).tag(mode)
                }
            }
            .pickerStyle(.menu)
            Picker(label("appPalette"), selection: $palette) {
                ForEach(NativePalette.allCases, id: \.self) { option in
                    Label {
                        Text(label(option.title))
                    } icon: {
                        Image(systemName: "circle.fill").foregroundStyle(option.colors(scheme, custom: custom).accent)
                    }.tag(option)
                }
            }
            .pickerStyle(.menu)
            Button { editingPalette = true } label: {
                Label(label("paletteEdit"), webIcon: "palette")
            }
            Picker(label("appLanguage"), selection: $language.selection) {
                ForEach(NativeLanguage.allCases, id: \.self) { option in
                    Text(label(option.title)).tag(option)
                }
            }
            .pickerStyle(.menu)
        } label: {
            Label(label("appearance"), webIcon: appearance.symbol)
        }
        .accessibilityValue([appearance.title, palette.title, language.selection.title].map(label).joined(separator: ", "))
        .sheet(isPresented: $editingPalette) {
            PaletteEditor(initial: custom, dark: scheme == .dark) { saved in
                custom = saved
                palette = .custom
            }
        }
    }
}

struct NativeAbout: View {
    @Environment(\.colorScheme) private var scheme
    var bundle: Bundle = .main
    #if os(macOS)
    @State private var update: NativeUpdate?
    @State private var check: Task<Void, Never>?
    #endif

    private var name: String {
        bundle.object(forInfoDictionaryKey: "CFBundleName") as? String ?? "Canabicultarr"
    }

    private var installed: String {
        bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
    }

    var version: String {
        let version = installed
        guard !version.isEmpty else { return label("nativePreview") }
        guard let build = bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String,
              !build.isEmpty else { return version }
        return "\(version) (\(build))"
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                Image.appLogo(scheme)
                    .resizable().scaledToFit().frame(width: 84, height: 84)
                    .clipShape(.rect(cornerRadius: 19))
                    .accessibilityHidden(true)
                VStack(spacing: 5) {
                    Text(name).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                    #if os(macOS)
                    Text(label("nativePreview")).font(.subheadline).foregroundStyle(.secondary)
                    #endif
                }
                VStack(spacing: 8) {
                    Label(label("nativeVersion"), systemImage: "tag").font(.callout)
                        .foregroundStyle(.secondary)
                    Text(version).font(.title3.weight(.semibold).monospacedDigit()).textSelection(.enabled)
                }
                .frame(maxWidth: .infinity)
                .cultivationPanel()
                VStack(spacing: 5) {
                    Label(label("nativeComponents"), systemImage: "square.stack.3d.up").font(.callout)
                    Text(verbatim: "SwiftUI · Kotlin Multiplatform · SQLDelight · SQLite")
                        .textSelection(.enabled).font(.footnote).foregroundStyle(.secondary)
                }
                #if os(macOS)
                Text(label("nativeUpdateHint")).font(.footnote)
                Button(action: checkForUpdate) {
                    if check != nil {
                        ProgressView(label("nativeCheckingUpdate")).frame(maxWidth: .infinity)
                    } else {
                        Label(label("nativeCheckUpdate"), webIcon: "refresh")
                            .frame(maxWidth: .infinity)
                    }
                }
                .controlSize(.large)
                .buttonStyle(.bordered)
                .disabled(check != nil)
                if let update {
                    VStack(spacing: 4) {
                        Text(label(update.status.rawValue)).font(.headline)
                        if let latest = update.latest, !latest.isEmpty {
                            Text(label("serverAboutLatest") + " · " + latest).textSelection(.enabled)
                        }
                    }
                    .accessibilityElement(children: .combine)
                }
                if let releases = URL(string: "https://github.com/kinouzero/canabicultarr/releases") {
                    Link(destination: releases) {
                        Label(label("nativeReleases"), webIcon: "externalLink")
                            .frame(maxWidth: .infinity)
                    }
                    .controlSize(.large)
                    .buttonStyle(.bordered)
                    .help(releases.absoluteString)
                }
                #else
                Label(label("nativeAppleUpdateHint"), systemImage: "arrow.down.app")
                    .font(.footnote)
                #endif
            }
            .multilineTextAlignment(.center)
            .padding(20)
            .frame(maxWidth: 480)
        }
        #if os(macOS)
        .onDisappear {
            check?.cancel()
            check = nil
        }
        #endif
        .navigationTitle(label("aboutNative"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }

    #if os(macOS)
    private func checkForUpdate() {
        guard check == nil else { return }
        update = nil
        check = Task {
            let result = await NativeUpdate.check(installed: installed)
            guard !Task.isCancelled else { return }
            update = result
            check = nil
        }
    }
    #endif
}
