import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import PhotosUI
#endif

struct PhotoBytes: Transferable {
    let data: Data

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { file in
            try PhotoBytes(url: file.file)
        }
    }

    init(url: URL, maxBytes: Int = 2_097_152) throws {
        let granted = url.startAccessingSecurityScopedResource()
        defer { if granted { url.stopAccessingSecurityScopedResource() } }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        guard let data = try file.read(upToCount: maxBytes + 1), !data.isEmpty, data.count <= maxBytes else {
            throw ConnectionFailure("photoHint")
        }
        self.data = data
    }
}

private struct ExportDocument: FileDocument {
    static let readableContentTypes: [UTType] = [.data, .commaSeparatedText, .pdf]
    let content: Data
    init(_ copy: ConnectedMedia.Copy) { content = copy.content }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw ConnectionFailure("fileUnavailable") }
        content = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: content)
    }
}

extension View {
    func saveFile(_ copy: ConnectedMedia.Copy?, exporting: Binding<Bool>, type: UTType = .data,
                  completion: @escaping (String) -> Void) -> some View {
        fileExporter(
            isPresented: exporting, document: copy.map(ExportDocument.init),
            contentType: type, defaultFilename: copy?.name
        ) { result in
            switch result {
            case .success: completion("copySaved")
            case .failure: completion("storageUnavailable")
            }
        }
    }
}

struct TransferView: View {
    let media: ConnectedMedia
    let filesOnly: Bool
    let submit: (MediaAction, Data?, @escaping @MainActor () -> Void) -> Void

    private func send(_ action: MediaAction, _ data: Data?) {
        submit(action, data, {})
    }

    @State private var selected: String?
    @State private var browsingPlants = false
    @State private var showingOverview = false
    @State private var plantScope: ConnectedPlantQuery.Scope?
    @State private var browsingDirectory: ConnectedDirectoryQuery.Kind?
    @State private var viewedStrain: String?
    @State private var viewedLocation: String?
    @State private var source: String?
    @State private var location: String?
    @State private var strain: String?
    @State private var backupPassword = ""
    @State private var query = ""
    @State private var ids: Set<String> = []
    @State private var confirmation: MediaAction?
    @State private var exporting = false
    @State private var message: String?
    @State private var reading: Task<Void, Never>?
    #if os(iOS)
    @State private var photo: PhotosPickerItem?
    #else
    @State private var importing = false
    #endif

    var body: some View {
        Section {
            if filesOnly {
                Button { search() } label: {
                    Label(label("findFiles"), webIcon: "folder")
                }
            } else {
                Button { send(MediaAction(kind: "gallery"), nil) } label: {
                    Label(label("loadPlants"), webIcon: "leaf")
                }
            }
            if let message { Text(label(message)) }
        }
        .buttonStyle(.bordered)
        .onDisappear { reading?.cancel() }
        .onChange(of: selected) { _, _ in backupPassword = "" }
        .onChange(of: media.plants?.contains { $0.id == selected }) { _, allowed in
            if allowed != true { selected = nil }
        }
        .onChange(of: media.strains.contains { $0.id == viewedStrain }) { _, allowed in
            if !allowed { viewedStrain = nil }
        }
        .onChange(of: media.locations.contains { $0.id == viewedLocation }) { _, allowed in
            if !allowed { viewedLocation = nil }
        }
        .onChange(of: plantScope != nil && plantScope?.entry(in: media) == nil) { _, expired in
            if expired { browsingPlants = false }
        }
        .alert(label(confirmation?.kind ?? "cancel"), isPresented: Binding(
            get: { confirmation != nil }, set: { if !$0 { confirmation = nil } }
        ), presenting: confirmation) { action in
            Button(label("cancel"), role: .cancel) {}
            Button(label(action.kind), role: action.kind.hasPrefix("retry") ? nil : .destructive) {
                send(action, nil)
            }
        } message: { action in
            let name = media.uploads.first { $0.id == action.id }?.label
            let care = media.careDrafts.first { $0.id == action.id }
            Text([label(action.kind + "Warning"), name ?? care?.label, care?.detail].compactMap { $0 }.joined(separator: "\n"))
        }
        .onChange(of: media.export?.id) { _, id in
            if id != nil { exporting = true }
        }
        .saveFile(media.export, exporting: $exporting) { message = $0 }
        .sheet(isPresented: $browsingPlants, onDismiss: { plantScope = nil }) {
            ConnectedPlantChooser(media: media, selected: $selected, scope: $plantScope)
        }
        if filesOnly {
            if !media.files.isEmpty { offlineFiles }
            if let files = media.results { library(files) }
        } else {
            plantsAndPhotos
        }
    }

    @ViewBuilder private var plantsAndPhotos: some View {
        if let overview = media.overview { dashboard(overview) }
        if let options = media.imports { uploadPlant(options) }
        if !media.strains.isEmpty || !media.locations.isEmpty {
            Section(label("catalogBrowse")) {
                directoryPicker(.strain, media.strains, viewedStrain)
                directoryPicker(.location, media.locations, viewedLocation)
            }
            .sheet(item: $browsingDirectory) { kind in
                ConnectedDirectoryChooser(kind: kind, entries: kind == .strain ? media.strains : media.locations,
                                          selected: kind == .strain ? $viewedStrain : $viewedLocation)
            }
        }
        if let plants = media.plants { gallery(plants) }
        if !media.careDrafts.isEmpty {
            Section(label("pendingCare")) {
                ForEach(media.careDrafts) { item in
                    CareDraftRow(item: item, confirmation: $confirmation)
                }
            }
        }
        if !media.uploads.isEmpty {
            Section(label("pendingPhotos")) {
                ForEach(media.uploads) { item in upload(item) }
            }
        }
    }

    private func choice(_ key: String, _ options: [ConnectedStock.Choice], _ selection: Binding<String?>) -> some View {
        Picker(label(key), selection: selection) {
            Text(label(key)).tag(String?.none)
            ForEach(options) { item in Text(item.name).tag(Optional(item.id)) }
        }
        .onChange(of: selection.wrappedValue) { _, _ in backupPassword = "" }
    }

    private func uploadPlant(_ options: ConnectedMedia.Imports) -> some View {
        Section(label("copyNewPlant")) {
            Text(label("plantUploadInfo")).font(.callout)
            if options.truncated { Text(label("plantUploadLimit")).font(.caption) }
            choice("plantSource", options.plants, $source)
            choice("plantDestination", options.locations, $location)
            choice("plantStrain", options.strains, $strain)
            Button {
                backupPassword = ""
                send(MediaAction(kind: "copyNewPlant", id: source, locationId: location, strainId: strain), nil)
            } label: {
                Label(label("plantUploadPreview"), systemImage: "square.and.arrow.up")
            }
            .buttonStyle(.bordered)
            .disabled(!options.plants.contains { $0.id == source } || !options.locations.contains { $0.id == location }
                      || !options.strains.contains { $0.id == strain })
            if let plan = media.transfer, plan.id == source, plan.locationId != nil,
               plan.locationId == location, plan.strainId == strain {
                plantReport(plan)
            }
        }
        .onChange(of: media.transfer?.proof) { _, _ in backupPassword = "" }
    }

    @ViewBuilder private func directoryPicker(
        _ kind: ConnectedDirectoryQuery.Kind, _ entries: [ConnectedMedia.Entry], _ selection: String?
    ) -> some View {
        if !entries.isEmpty {
            Button { browsingDirectory = kind } label: {
                HStack {
                    Label(label(kind.prompt), webIcon: "search")
                    Spacer()
                    Text(entries.count, format: .number).monospacedDigit()
                }
            }
            .buttonStyle(.bordered)
            if let entry = entries.first(where: { $0.id == selection }) {
                LabeledContent(label(kind.rawValue), value: entry.name)
                    .textSelection(.enabled)
                ConnectedFactSummary(facts: entry.facts)
                linkedPlants(kind, entry)
            }
        }
    }

    @ViewBuilder private func linkedPlants(
        _ kind: ConnectedDirectoryQuery.Kind, _ entry: ConnectedMedia.Entry, excluding plantID: String? = nil
    ) -> some View {
        let scope = ConnectedPlantQuery.Scope(kind: kind, id: entry.id)
        if scope.hasPlants(in: media.plants, excluding: plantID) {
            Button {
                plantScope = scope
                browsingPlants = true
            } label: {
                Label(label(kind == .strain ? "catalogViewPlants" : "catalogViewDirectPlants"), webIcon: "leaf")
            }
            .buttonStyle(.bordered)
            .disabled(reading != nil)
        }
    }

    private func dashboard(_ overview: ConnectedMedia.Overview) -> some View {
        Section {
            DisclosureGroup(isExpanded: $showingOverview) {
                ConnectedFactSummary(facts: overview.summary)
                Text(label("connectedWateringHint")).font(.caption).foregroundStyle(.secondary)
                ForEach(overview.priorities) { item in
                    Button {
                        selected = item.id
                        showingOverview = false
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(item.label).font(.headline)
                            let reason = item.reason
                            let details = reason.text(translate: label)
                            Text([label(reason.label), details].filter { !$0.isEmpty }.joined(separator: " · "))
                                .font(.subheadline)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .buttonStyle(.bordered)
                    .disabled(reading != nil)
                }
                if overview.remaining > 0 {
                    Button(label("catalogAllPlants")) { browsingPlants = true }
                        .disabled(reading != nil)
                }
            } label: {
                Label(label("connectedDashboard"), webIcon: "chart")
            }
        }
    }

    private func gallery(_ plants: [ConnectedMedia.Plant]) -> some View {
        Section(label("photos")) {
            ConnectedCatalogStatus(syncedAt: media.catalogSyncedAt, expiresAt: media.catalogExpiresAt)
            if plants.isEmpty {
                Text(label("galleryEmpty"))
            } else {
                let current = plants.first { $0.id == selected }
                Button { browsingPlants = true } label: {
                    HStack {
                        Label(label(current == nil ? "searchPlants" : "changePlant"), webIcon: "search")
                        Spacer()
                        Text(plants.count, format: .number).monospacedDigit()
                    }
                }
                .buttonStyle(.bordered)
                .disabled(reading != nil)
                if let plant = current {
                    let facts = plant.detailFacts
                    if facts.isEmpty {
                        LabeledContent(label("photoTarget"), value: plant.label)
                    } else {
                        ConnectedFactSummary(facts: facts)
                    }
                    linkedDetails(.strain, for: plant)
                    linkedDetails(.location, for: plant)
                    ConnectedPlantStatus(plant: plant)
                    if plant.canCopy { plantTransfer(plant) }
                    if plant.canMaintain || plant.canWater {
                        CareComposer(plant: plant, submit: submit).id(plant.id)
                    }
                    if plant.canAttach { galleryPhoto(plant) }
                }
            }
            if media.truncated { Text(label("galleryTruncated")).font(.caption) }
        }
    }

    @ViewBuilder private func linkedDetails(
        _ kind: ConnectedDirectoryQuery.Kind, for plant: ConnectedMedia.Plant
    ) -> some View {
        if let entry = media.entry(kind, id: kind == .strain ? plant.strainId : plant.locationId) {
            DisclosureGroup {
                LabeledContent(label(kind.rawValue), value: entry.name)
                    .fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
                if !entry.facts.contains(where: { $0.label == "catalogReference" }) {
                    LabeledContent(label("catalogReference"), value: entry.reference)
                        .textSelection(.enabled)
                }
                if !entry.facts.isEmpty { ConnectedFactSummary(facts: entry.facts) }
                linkedPlants(kind, entry, excluding: plant.id)
            } label: {
                Label(label(kind == .strain ? "catalogPlantStrain" : "catalogPlantLocation"),
                      webIcon: kind == .strain ? "strain" : "location")
                    .fixedSize(horizontal: false, vertical: true)
            }
            .id([plant.id, kind.rawValue, entry.id])
        }
    }

    @ViewBuilder private func plantTransfer(_ plant: ConnectedMedia.Plant) -> some View {
        Button {
            backupPassword = ""
            send(MediaAction(kind: "copyPlant", id: plant.id, version: plant.version), nil)
        } label: {
            Label(label("plantTransfer"), webIcon: "download")
        }
        .buttonStyle(.bordered)
        .onChange(of: media.transfer?.proof) { _, _ in backupPassword = "" }
        if let plan = media.transfer, plan.locationId == nil, plan.id == plant.id, plan.version == plant.version {
            plantReport(plan)
        }
    }

    @ViewBuilder private func plantReport(_ plan: ConnectedMedia.Transfer) -> some View {
        let upload = plan.locationId != nil
        Group {
            Text(plan.site + " · " + plan.strain).font(.headline)
            if !upload { Text(label("plantTransferInfo")).font(.callout) }
            if let count = plan.attachments, count > 0 {
                LabeledContent(label("plantAttachments"), value: String(count))
                LabeledContent(label("plantTransferSize"), value: String(((plan.fileBytes ?? 0) + 1023) / 1024))
            }
            if let excluded = plan.excluded, excluded > 0 {
                LabeledContent(label("plantAttachmentsExcluded"), value: String(excluded))
            }
            LabeledContent(label("plantTransferStages"), value: String(plan.stages))
            LabeledContent(label("plantTransferIncoming"), value: String(plan.incoming))
            LabeledContent(label("transferDuplicates"), value: String(plan.duplicates))
            if plan.completed {
                Label(label("transferDone"), webIcon: "check")
            } else if plan.conflict {
                Text(label(upload ? "plantUploadBlocked" : "plantTransferBlocked")).foregroundStyle(.red)
            } else if let proof = plan.proof {
                if plan.createSite { Text(label("transferCreate")) }
                if !upload && plan.createPlant { Text(label("plantTransferNew")) }
                TransferConfirmation(password: $backupPassword) { secret in
                    send(MediaAction(kind: upload ? "copyNewPlant" : "copyPlant", id: plan.id, version: plan.version,
                                     proof: proof, backupPassword: secret, locationId: plan.locationId, strainId: plan.strainId), nil)
                }
            }
        }
    }

    @ViewBuilder private func galleryPhoto(_ plant: ConnectedMedia.Plant) -> some View {
        Text(label("photoHint")).font(.caption)
        #if os(iOS)
        PhotosPicker(selection: $photo, matching: .images, preferredItemEncoding: .compatible) {
            Label(label("attach"), webIcon: "image")
        }
        .disabled(reading != nil)
        .onChange(of: photo) { _, item in
            guard let item else { return }
            photo = nil
            attach(plant) { try await item.loadTransferable(type: PhotoBytes.self) }
        }
        #else
        Button(label("attach")) { importing = true }
            .disabled(reading != nil)
            .fileImporter(isPresented: $importing, allowedContentTypes: [.jpeg, .png, .webP]) { result in
                attach(plant) { try PhotoBytes(url: result.get()) }
            }
        #endif
    }

    private func attach(_ plant: ConnectedMedia.Plant, load: @escaping @Sendable () async throws -> PhotoBytes?) {
        message = nil
        reading = Task {
            defer { reading = nil }
            guard let image = try? await load(), !Task.isCancelled else {
                message = "photoHint"
                return
            }
            send(MediaAction(kind: "addPhoto", id: plant.id, version: plant.version), image.data)
        }
    }

    private func upload(_ item: ConnectedMedia.Upload) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(item.label ?? label("photoUnavailable"))
            Text(Date(timeIntervalSince1970: Double(item.createdAt) / 1000).appFormatted()).font(.caption)
            if let error = item.error { Text(label(error)).foregroundStyle(.red) }
            if let retry = item.retryAt {
                Text(label("retryAt") + " " + Date(timeIntervalSince1970: Double(retry) / 1000).appFormatted())
            }
            if item.paused {
                if let version = item.version {
                    Button(label("retryPhoto")) {
                        confirmation = MediaAction(kind: "retryPhoto", id: item.id, version: version, attempts: item.attempts)
                    }
                }
                Button(label("discardPhoto"), role: .destructive) {
                    confirmation = MediaAction(kind: "discardPhoto", id: item.id, attempts: item.attempts)
                }
            }
        }.buttonStyle(.bordered)
    }

    private var offlineFiles: some View {
        Section(label("offlineFiles")) {
            if !media.partial { Text(label("exportHint")).font(.caption) }
            ForEach(media.files) { file in
                VStack(alignment: .leading, spacing: 6) {
                    Text(file.label)
                    if !media.partial {
                        Button(label("export")) { send(MediaAction(kind: "export", id: file.id), nil) }
                    }
                }
            }
            if media.partial { Button(label("resume")) { send(MediaAction(kind: "resume"), nil) } }
            Button(label("clearFiles"), role: .destructive) { confirmation = MediaAction(kind: "clearFiles") }
        }
    }

    private func search() {
        ids.removeAll()
        send(MediaAction(kind: "findFiles", search: query), nil)
    }

    private func library(_ files: [ConnectedMedia.File]) -> some View {
        Section(label("findFiles")) {
            TextField(label("fileSearch"), text: $query).onSubmit { search() }
            Button(label("findFiles")) { search() }.disabled(query.count > 120)
            Text(label(files.isEmpty ? "filesEmpty" : "filesHint")).font(.caption)
            ForEach(files) { file in
                Toggle(file.label, isOn: Binding(
                    get: { ids.contains(file.id) },
                    set: { if $0 { ids.insert(file.id) } else { ids.remove(file.id) } }
                )).disabled(ids.count >= 4 && !ids.contains(file.id))
            }
            if !files.isEmpty {
                Button(label("download") + " · " + ids.count.formatted(.number.locale(appLocale))) {
                    send(MediaAction(kind: "download", ids: files.map(\.id).filter(ids.contains)), nil)
                    ids.removeAll()
                }.disabled(ids.isEmpty)
            }
        }
    }
}
