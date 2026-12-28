import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import PhotosUI
#endif

struct NativeTools: View {
    @State private var heads: Bool

    init(heads: Bool = true) {
        _heads = State(initialValue: heads)
    }

    @State private var photo: CGImage?
    @State private var analysis: ImageAnalysis?
    @State private var failure: String?
    @State private var loading = false
    @State private var markers = true
    @State private var plant = ""
    @State private var note = ""
    @State private var gallery = [Observation]()
    @State private var current: UUID?

    private struct Observation: Identifiable {
        let id = UUID()
        let date = Date()
        let name, note: String
        let photo: CGImage
        let result: ImageAnalysis
    }
    #if os(iOS)
    @State private var selected: PhotosPickerItem?
    #else
    @State private var choosing = false
    #endif

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                Picker(label("nativeTools"), selection: $heads) {
                    Text(label("trichomeTool")).tag(true)
                    Text(label("lightTool")).tag(false)
                }
                .pickerStyle(.segmented)
                if heads {
                    trichomes
                } else {
                    // Neither platform exposes a live ambient sensor to this application.
                    VStack(alignment: .leading, spacing: 8) {
                        Label(label("ambientLightUnavailable"), webIcon: "sun")
                            .font(.headline)
                        Text(label("ambientLightHint")).font(.callout).foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .cultivationPanel()
                }
            }
            .padding(16)
            .frame(maxWidth: 620)
        }
        .navigationTitle(label("nativeTools"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }

    @ViewBuilder private var trichomes: some View {
        Label(label("visualHint"), webIcon: "search")
            .font(.callout).foregroundStyle(.secondary)
            .frame(maxWidth: .infinity, alignment: .leading)
        #if os(iOS)
        PhotosPicker(selection: $selected, matching: .images, preferredItemEncoding: .compatible) {
            Label(label("pickImage"), webIcon: "image")
        }
        .onChange(of: selected) { _, item in
            guard let item else { return }
            selected = nil
            inspect {
                ImageAnalysis.photo(try? await item.loadTransferable(type: Data.self))
            }
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .disabled(loading)
        #else
        Button { choosing = true } label: {
            Label(label("pickImage"), webIcon: "image")
        }
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            switch result {
            case .success(let url): inspect { ImageAnalysis.photo(at: url) }
            case .failure: failure = "photoError"
            }
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .disabled(loading)
        #endif
        if let failure {
            Label(label(failure), webIcon: "warning")
                .foregroundStyle(.red).font(.callout)
        }
        if loading { ProgressView(label("busy")) }
        if let photo, let analysis {
            headCounts(analysis)
            if !analysis.issue.isEmpty {
                Label(label(analysis.issue), webIcon: "warning")
                    .font(.callout).frame(maxWidth: .infinity, alignment: .leading)
            }
            Image(decorative: photo, scale: 1)
                .resizable().scaledToFit()
                .overlay {
                    if markers {
                        Canvas { context, bounds in
                            let scale = bounds.width / CGFloat(photo.width)
                            for head in analysis.heads {
                                let rect = CGRect(x: (head.x - head.radius) * scale, y: (head.y - head.radius) * scale,
                                                  width: head.radius * 2 * scale, height: head.radius * 2 * scale)
                                let color = Color(red: Double(head.rgb >> 16) / 255,
                                                  green: Double((head.rgb >> 8) & 255) / 255,
                                                  blue: Double(head.rgb & 255) / 255)
                                let ring = Path(ellipseIn: rect)
                                context.stroke(ring, with: .color(.black), lineWidth: 2.5)
                                context.stroke(ring, with: .color(color), lineWidth: 1.5)
                            }
                        }.allowsHitTesting(false)
                    }
                }
                .frame(maxHeight: 320)
                .clipShape(.rect(cornerRadius: 16))
                .accessibilityHidden(true)
            if !analysis.heads.isEmpty {
                Toggle(label("toolMarkers"), isOn: $markers)
                if markers { Text(label("toolLegend")).font(.caption) }
            }
            if current != nil {
                Text(plant).font(.headline)
                if !note.isEmpty { Text(note) }
            } else if gallery.count < 5 {
                TextField(label("toolPlant"), text: $plant)
                    .textFieldStyle(.roundedBorder)
                    .onChange(of: plant) { plant = String(plant.prefix(120)) }
                TextField(label("toolNote"), text: $note, axis: .vertical)
                    .textFieldStyle(.roundedBorder).lineLimit(1...4)
                    .onChange(of: note) { note = String(note.prefix(500)) }
                Button(label("toolSave")) {
                    plant = plant.trimmingCharacters(in: .whitespacesAndNewlines)
                    note = note.trimmingCharacters(in: .whitespacesAndNewlines)
                    let saved = Observation(name: plant, note: note, photo: photo, result: analysis)
                    gallery.insert(saved, at: 0)
                    current = saved.id
                }
                .buttonStyle(.bordered)
                .disabled(plant.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            } else {
                Text(label("toolFull")).font(.callout)
            }
        }
        observations
    }

    private var observations: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(label("toolGallery")).font(.headline)
            Text(label("toolGalleryInfo")).font(.callout)
            ForEach(Set(gallery.map(\.name)).sorted(), id: \.self) { name in
                Text(name).font(.headline)
                ForEach(gallery.filter { $0.name == name }) { entry in
                    HStack(spacing: 8) {
                        Button {
                            photo = entry.photo
                            plant = entry.name
                            note = entry.note
                            analysis = entry.result
                            failure = nil
                            current = entry.id
                        } label: {
                            HStack {
                                Image(decorative: entry.photo, scale: 1)
                                    .resizable().scaledToFit().frame(width: 60, height: 60)
                                VStack(alignment: .leading) {
                                    Text(entry.date, format: .dateTime.day().month().hour().minute().second())
                                    Text(label(entry.result.stage.isEmpty ? "unknownStage" : entry.result.stage))
                                    if !entry.note.isEmpty { Text(entry.note).lineLimit(2) }
                                }
                            }.frame(maxWidth: .infinity, alignment: .leading)
                        }.buttonStyle(.bordered)
                        Button(role: .destructive) {
                            gallery.removeAll { $0.id == entry.id }
                            if current == entry.id {
                                current = nil
                                photo = nil
                                analysis = nil
                                note = ""
                            }
                        } label: {
                            Label(label("toolForget"), webIcon: "trash").labelStyle(.iconOnly)
                        }.buttonStyle(.bordered)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .disabled(loading)
    }

    private func headCounts(_ result: ImageAnalysis) -> some View {
        VStack(spacing: 10) {
            Text(label(result.stage.isEmpty ? "unknownStage" : result.stage))
                .font(.headline).multilineTextAlignment(.center)
            if !result.quality.isEmpty {
                Text(label(result.quality)).font(.callout).foregroundStyle(.secondary)
            }
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 114), spacing: 8)], spacing: 8) {
                count("clearHeads", result.clear)
                count("milkyHeads", result.milky)
                count("amberHeads", result.amber)
                count("unknownHeads", result.unknown)
            }
        }
    }

    private func count(_ title: String, _ amount: Int) -> some View {
        VStack(spacing: 4) {
            Text(label(title)).font(.caption).foregroundStyle(.secondary)
            Text(amount, format: .number).font(.title2.bold().monospacedDigit())
        }
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .combine)
        .cultivationPanel()
    }

    private func inspect(_ load: @escaping @Sendable () async -> CGImage?) {
        loading = true
        current = nil
        note = ""
        failure = nil
        analysis = nil
        Task {
            let frame = await Task.detached(priority: .userInitiated) { () -> (CGImage, ImageAnalysis)? in
                guard let image = await load(), let reading = ImageAnalysis.inspectTrichomes(image)
                else { return nil }
                return (image, reading)
            }.value
            loading = false
            photo = frame?.0
            analysis = frame?.1
            if frame == nil { failure = "photoError" }
        }
    }
}
