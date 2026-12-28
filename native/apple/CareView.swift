import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import PhotosUI
#endif

struct CareComposer: View {
    let plant: ConnectedMedia.Plant
    let submit: (MediaAction, Data?, @escaping @MainActor () -> Void) -> Void
    @State private var kind = ""
    @State private var type = ""
    @State private var comment = ""
    @State private var liters = ""
    @State private var balances: [String: String] = [:]
    @State private var doses: [String: String] = [:]
    @State private var importing = false
    #if os(iOS)
    @State private var photos = false
    @State private var image: PhotosPickerItem?
    #endif
    @State private var fileError = false

    var body: some View {
        Picker(label("careAction"), selection: $kind) {
            Text(label("careAction")).tag("")
            if plant.canMaintain { Text(label("maintenance")).tag("maintenance") }
            if plant.canWater { Text(label("watering")).tag("watering") }
        }
        .onChange(of: kind) { _, _ in
            type = ""
            liters = plant.waterLiters ?? ""
            comment = ""
            balances = [:]
            doses = [:]
            fileError = false
        }
        .onChange(of: plant.version) { _, _ in kind = "" }
        .onChange(of: plant.products.map(\.id)) { _, _ in if kind == "watering" { kind = "" } }
        if !kind.isEmpty {
            if kind == "maintenance" {
                TextField(label("careType"), text: $type)
            } else {
                TextField(label("waterLiters"), text: $liters)
                    #if os(iOS)
                    .keyboardType(.decimalPad)
                    #endif
                Text(label(plant.products.isEmpty ? "carePlain" : "careRecipe")).font(.caption)
                ForEach(plant.products) { product in ingredient(product) }
            }
            TextField(label("careComment"), text: $comment, axis: .vertical)
            Button(label("careSave")) { record(nil) }.disabled(!ready)
            if plant.canAttach {
                attach
                .disabled(!ready)
                .fileImporter(isPresented: $importing, allowedContentTypes: [.jpeg, .png, .webP, .pdf]) { result in
                    guard let file = try? PhotoBytes(url: result.get()) else {
                        fileError = true
                        return
                    }
                    record(file.data)
                }
                Text(label("careFileHint")).font(.caption).foregroundStyle(fileError ? .red : .secondary)
            }
        }
    }

    @ViewBuilder private var attach: some View {
        #if os(iOS)
        Menu {
            Button(label("careLibrary")) { photos = true }
            Button(label("careDocuments")) { importing = true }
        } label: {
            Label(label("careWithFile"), systemImage: "paperclip")
        }
        .photosPicker(isPresented: $photos, selection: $image, matching: .images, preferredItemEncoding: .compatible)
        .task(id: image) {
            guard let image else { return }
            defer { self.image = nil }
            guard let bytes = try? await image.loadTransferable(type: PhotoBytes.self), !Task.isCancelled else {
                fileError = true
                return
            }
            record(bytes.data)
        }
        #else
        Button { importing = true } label: {
            Label(label("careWithFile"), systemImage: "paperclip")
        }
        #endif
    }

    @ViewBuilder private func ingredient(_ product: ConnectedMedia.Product) -> some View {
        Picker(product.name, selection: Binding(
            get: { balances[product.id] ?? "" }, set: { balances[product.id] = $0 }
        )) {
            Text(label("careSkip")).tag("")
            ForEach(product.balances) { place in Text(place.name).tag(place.id) }
        }
        if let location = balances[product.id], !location.isEmpty {
            TextField(label("careDose") + " (" + product.unit + "/L)", text: Binding(
                get: { doses[product.id] ?? product.dose }, set: { doses[product.id] = $0 }
            ))
            #if os(iOS)
            .keyboardType(.decimalPad)
            #endif
        }
    }

    private var ready: Bool {
        if kind == "maintenance" { return !type.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        return !liters.isEmpty || balances.values.allSatisfy(\.isEmpty)
    }

    private func record(_ file: Data?) {
        var action = MediaAction(kind: kind, id: plant.id, version: plant.version, comment: comment)
        if kind == "maintenance" {
            action.maintenanceType = type
        } else {
            action.liters = liters
            action.products = plant.products.compactMap { product in
                guard let id = balances[product.id], !id.isEmpty else { return nil }
                return MediaAction.Dose(itemId: product.id, balanceId: id, dose: doses[product.id] ?? product.dose)
            }
        }
        submit(action, file) { kind = "" }
    }
}

struct CareDraftRow: View {
    let item: ConnectedMedia.Care
    @Binding var confirmation: MediaAction?

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(item.label ?? label("careUnknown"))
            Text(Date(timeIntervalSince1970: Double(item.createdAt) / 1000).appFormatted()).font(.caption)
            if let kind = item.kind { Text(label(kind)).bold() }
            if let detail = item.detail, !detail.isEmpty { Text(detail) }
            if item.attached { Label(label("careAttached"), systemImage: "paperclip").font(.caption) }
            if let error = item.error { Text(label(error)).foregroundStyle(.secondary) }
            if let time = item.retryAt {
                Text(label("retryAt") + " " + Date(timeIntervalSince1970: Double(time) / 1000).appFormatted()).font(.caption)
            }
            if item.paused {
                if let version = item.version {
                    Button(label("retryCare")) {
                        confirmation = MediaAction(kind: "retryCare", id: item.id, version: version, attempts: item.attempts)
                    }
                }
                Button(label("discardCare"), role: .destructive) {
                    confirmation = MediaAction(kind: "discardCare", id: item.id, attempts: item.attempts)
                }
            }
        }.buttonStyle(.bordered)
    }
}
