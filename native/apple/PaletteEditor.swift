import SwiftUI

extension PaletteRGB {
    var color: Color { Color(.sRGB, red: red, green: green, blue: blue) }
}

struct PaletteEditor: View {
    @Environment(\.dismiss) private var dismiss
    @State private var draft: CustomPalette
    @State private var dark: Bool
    let apply: (CustomPalette) -> Void

    init(initial: CustomPalette, dark: Bool, apply: @escaping (CustomPalette) -> Void) {
        _draft = State(initialValue: initial)
        _dark = State(initialValue: dark)
        self.apply = apply
    }

    var body: some View {
        let swatches = dark ? $draft.dark : $draft.light
        let lightIssue = draft.light.issue(dark: false)
        let darkIssue = draft.dark.issue(dark: true)
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Picker(label("appearance"), selection: $dark) {
                        Label(label("themeLight"), webIcon: "sun").tag(false)
                        Label(label("themeDark"), webIcon: "moon").tag(true)
                    }
                    .pickerStyle(.segmented)
                    preview(swatches.wrappedValue)
                    VStack(spacing: 12) {
                        ColorInput(title: "paletteAccent", hex: swatches.accent)
                        ColorInput(title: "paletteCanvas", hex: swatches.canvas)
                        ColorInput(title: "paletteSurface", hex: swatches.surface)
                    }
                    if let lightIssue { warning("themeLight", lightIssue) }
                    if let darkIssue { warning("themeDark", darkIssue) }
                    Text(label("paletteHint")).font(.callout).foregroundStyle(.secondary)
                    Button { draft = CustomPalette() } label: {
                        Label(label("paletteReset"), systemImage: "arrow.counterclockwise")
                    }
                    .buttonStyle(.bordered)
                }
                .padding(18)
                .frame(maxWidth: 520)
            }
            .navigationTitle(label("paletteEdit"))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("cancel")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(label("save")) {
                        guard let palette = CustomPalette(rawValue: draft.rawValue) else { return }
                        apply(palette)
                        dismiss()
                    }
                    .disabled(lightIssue != nil || darkIssue != nil)
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, idealWidth: 500, minHeight: 420, idealHeight: 500)
        #endif
    }

    private func warning(_ mode: String, _ key: String) -> some View {
        Label(label(mode) + " · " + label(key), webIcon: "warning")
            .font(.callout).foregroundStyle(.red)
    }

    @ViewBuilder private func preview(_ values: PaletteSwatches) -> some View {
        if let colors = values.resolved(dark: dark) {
            let accent = colors.accent.color
            HStack(spacing: 12) {
                WebIcon("leaf", size: 23).foregroundStyle(accent)
                    .padding(10).background(accent.opacity(0.12), in: .circle)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 3) {
                    Text(label("palettePreview")).font(.headline).foregroundStyle(.primary)
                    Text(label(dark ? "themeDark" : "themeLight")).foregroundStyle(accent)
                }
                Spacer()
            }
            .padding(14)
            .background(colors.surface.color, in: .rect(cornerRadius: 12))
            .padding(14)
            .background(colors.canvas.color, in: .rect(cornerRadius: 16))
            .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(accent.opacity(0.24)))
            .environment(\.colorScheme, dark ? .dark : .light)
            .accessibilityElement(children: .combine)
        } else {
            Label(label("palettePreview"), webIcon: "palette")
                .frame(maxWidth: .infinity, minHeight: 104).foregroundStyle(.secondary)
        }
    }
}

private struct ColorInput: View {
    let title: String
    @Binding var hex: String

    private var color: Binding<Color> {
        Binding {
            PaletteRGB(hex)?.color ?? .gray
        } set: { newColor in
            let rgb = newColor.resolve(in: EnvironmentValues())
            hex = PaletteRGB(red: Double(rgb.red), green: Double(rgb.green), blue: Double(rgb.blue)).hex
        }
    }

    var body: some View {
        HStack(spacing: 12) {
            Text(label(title)).frame(maxWidth: .infinity, alignment: .leading)
            ColorPicker(label(title), selection: color, supportsOpacity: false)
                .labelsHidden()
            TextField(label(title), text: $hex)
                .font(.body.monospaced())
                .autocorrectionDisabled()
                .textFieldStyle(.roundedBorder)
                .frame(width: 112)
                #if os(iOS)
                .textInputAutocapitalization(.characters)
                .keyboardType(.asciiCapable)
                #endif
        }
    }
}
