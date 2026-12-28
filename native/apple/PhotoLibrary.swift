import PDFKit
import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import PhotosUI
#endif

private struct PhotoQuery: Equatable {
    var search = "" { didSet { page = 1 } }
    var photosOnly = false { didSet { page = 1 } }
    var page = 1
    var revision = 0
}

struct PhotoLibrary: View {
    enum Mode {
        case library
        case files(PhotoTarget, name: String)
        case choose(PhotoTarget, linked: () -> Void)
    }

    let sites: Sites
    var mode: Mode = .library
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var query = PhotoQuery()
    @State private var result: Page<PlantFile>?
    @State private var loading = true
    @State private var job: Task<Void, Never>?
    @State private var error: String?
    @State private var notice: String?
    @State private var choosing = false
    @State private var preview: PlantFile?
    @State private var download: PlantFile?

    private var busy: Bool { loading || job != nil || preview != nil || download != nil }
    private var files: [PlantFile] { result?.data ?? [] }
    private var listFiles: Bool {
        if case .files(.plant, _) = mode { return !query.photosOnly }
        return false
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            controls
            if let error, !files.isEmpty {
                Label(label(error), webIcon: "warning").foregroundStyle(.red)
            } else if let notice, error == nil {
                Label(label(notice), webIcon: "check").foregroundStyle(CultivationTint())
            }
            Group {
                if loading {
                    ProgressView(label("busy"))
                } else if files.isEmpty {
                    if let error {
                        ConnectedRetry(error: error) { query.revision += 1 }
                    } else {
                        ContentUnavailableView {
                            Label(label(emptyMessage), webIcon: listFiles ? "folder" : "image", size: 40)
                        }
                    }
                } else if listFiles {
                    documents
                } else {
                    gallery
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .disabled(busy)
            LocalPager(page: $query.page, hasNext: result?.hasNext == true) { query.revision += 1 }
                .disabled(busy)
        }
        .onChange(of: query) { previous, current in
            if previous.revision == current.revision { notice = nil }
        }
        .task(id: query) { await load(query) }
        .onDisappear { job?.cancel() }
        .modifier(FilePreview(sites: sites, preview: $preview, download: $download,
                              error: $error, notice: $notice, link: link))
    }

    @ViewBuilder private var controls: some View {
        if case .files(let target, let name) = mode {
            HStack(spacing: 12) {
                switch target {
                case .strain:
                    Label(name, webIcon: "strain").font(.headline).lineLimit(1)
                case .location(let type, _):
                    let icon = switch type {
                    case .site: "building"
                    case .room: "home"
                    case .zone: "zone"
                    }
                    Label(name, webIcon: icon).font(.headline).lineLimit(2)
                case .plant:
                    Toggle(isOn: $query.photosOnly) {
                        Label(label("photosOnly"), webIcon: "image")
                    }.toggleStyle(.switch)
                }
                Spacer(minLength: 0)
                importButton(target: target).labelStyle(.iconOnly)
                Button { choosing = true } label: {
                    Label(label("choosePhoto"), webIcon: "library")
                }.labelStyle(.iconOnly).help(label("choosePhoto"))
            }
            .buttonStyle(ConnectedIconStyle()).disabled(busy)
            .sheet(isPresented: $choosing) {
                VStack(spacing: 12) {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Label(label("choosePhoto"), webIcon: "library").font(.headline)
                            Text(name).font(.subheadline).lineLimit(1)
                        }
                        Spacer()
                        Button(label("close")) { choosing = false }.keyboardShortcut(.cancelAction)
                    }
                    PhotoLibrary(sites: sites, mode: .choose(target) {
                        choosing = false
                        refresh("photoLinked")
                    })
                }
                .padding(16)
                #if os(macOS)
                .frame(minWidth: 360, idealWidth: 700, minHeight: 340, idealHeight: 540)
                #endif
            }
        } else {
            HStack(spacing: 12) {
                CatalogSearch(text: $query.search, prompt: "searchPhotos").disabled(job != nil)
                if case .library = mode {
                    importButton(target: nil).buttonStyle(ConnectedIconStyle())
                        .labelStyle(.iconOnly).disabled(busy)
                }
            }
            .controlSize(.large)
        }
    }

    private var emptyMessage: String {
        if !query.search.isEmpty { return "noMatchingPhotos" }
        switch mode {
        case .library: return "emptyLibrary"
        case .choose(.plant, _): return "noAvailablePhotos"
        case .choose(.strain, _): return "noAvailableStrainPhotos"
        case .choose(.location, _): return "noAvailableLocationPhotos"
        case .files(.strain, _): return "noStrainPhotos"
        case .files(.location, _): return "noLocationPhotos"
        case .files(.plant, _): return query.photosOnly ? "noPhotos" : "filesEmpty"
        }
    }

    private func importButton(target: PhotoTarget?) -> some View {
        LocalPhotoPicker(title: "importPhoto", job: $job, error: $error) { photo in
            let reply = try await sites.addPhoto(name: photo.name, data: photo.data, target: target)
            guard reply.status == 201 else { throw ConnectionFailure(reply.error ?? "storageUnavailable") }
            guard !Task.isCancelled else { return }
            refresh(target == nil ? "photoImported" : "photoLinked")
        }
    }

    private func refresh(_ message: String) {
        notice = message
        query = PhotoQuery(photosOnly: query.photosOnly, revision: query.revision + 1)
    }

    private func load(_ query: PhotoQuery) async {
        loading = true
        error = nil
        result = nil
        do {
            let reply: Page<PlantFile>
            switch mode {
            case .files(let target, _):
                reply = try await sites.files(for: target, page: query.page, photosOnly: query.photosOnly)
            case .library, .choose:
                if !query.search.isEmpty { try await Task.sleep(for: .milliseconds(300)) }
                let target: PhotoTarget? = if case .choose(let owner, _) = mode { owner } else { nil }
                reply = try await sites.photoLibrary(page: query.page, search: query.search, target: target)
            }
            guard !Task.isCancelled else { return }
            if reply.error == nil, reply.data.isEmpty, query.page > 1 {
                self.query.page -= 1
                return
            }
            result = reply
            error = reply.error
        } catch {
            guard !Task.isCancelled else { return }
            self.error = "storageUnavailable"
        }
        loading = false
    }

    private var documents: some View {
        ScrollView {
            LazyVStack(spacing: 12) {
                ForEach(files) { file in
                    HStack(spacing: 12) {
                        Button { preview = file } label: {
                            FileSummary(file: file, expectsThumbnail: false)
                                .contentShape(.rect)
                        }
                        .buttonStyle(.plain)
                        .accessibilityHint(label("filePreview"))
                        exportButton(file)
                    }
                    .padding(12)
                    .connectedCard()
                }
            }
        }
        .id(query.page)
    }

    private var gallery: some View {
        let size: GridItem.Size = typeSize.isAccessibilitySize ? .flexible() : .adaptive(minimum: 160)
        return ScrollView {
            LazyVGrid(columns: [GridItem(size, spacing: 12)], spacing: 12) {
                ForEach(files) { file in
                    PhotoTile(file: file) { preview = file } export: { exportButton(file) }
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .id(query.page)
    }

    private func exportButton(_ file: PlantFile) -> some View {
        Button { download = file } label: {
            Label(label("export"), webIcon: "download", size: 16)
                .labelStyle(.iconOnly)
                .frame(width: 40, height: 40)
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label("export") + " · " + file.displayTitle)
        .help(label("export"))
        .disabled(!listFiles && file.path == nil)
    }

    private var link: PhotoLink? {
        guard case .choose(let target, let linked) = mode else { return nil }
        let title = switch target {
        case .plant: "linkPhoto"
        case .strain: "linkStrainPhoto"
        case .location: "linkLocationPhoto"
        }
        return PhotoLink(title: title) { file in
            guard job == nil else { return }
            error = nil
            notice = nil
            job = Task {
                defer { job = nil }
                do {
                    let reply = try await sites.attachPhoto(to: target, documentId: file.id)
                    guard !Task.isCancelled else { return }
                    if reply.status == 200 { linked() }
                    else { error = reply.error ?? "storageUnavailable" }
                } catch {
                    if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable" }
                }
            }
        }
    }
}

struct PhotoLink {
    let title: String
    let attach: (PlantFile) -> Void
}

private struct PhotoTile<Export: View>: View {
    let file: PlantFile
    let open: () -> Void
    @ViewBuilder let export: () -> Export
    @State private var ready = false

    var body: some View {
        VStack(spacing: 0) {
            Rectangle()
                .fill(CultivationTint().opacity(0.08))
                .aspectRatio(4 / 3, contentMode: .fit)
                .overlay {
                    LocalPhoto(path: file.path, pixelLimit: 512) { ready = $0 }
                        .accessibilityHidden(ready)
                }
                .overlay {
                    if ready {
                        Button(action: open) {
                            WebIcon("expand", size: 16)
                                .frame(width: 32, height: 32)
                                .background(.regularMaterial, in: .circle)
                                .padding(8)
                                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                                .contentShape(.rect)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(label("filePreview") + " · " + file.displayTitle)
                        .help(label("filePreview") + " · " + file.displayTitle)
                    }
                }
            HStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(file.displayTitle).font(.subheadline.weight(.semibold)).truncationMode(.middle)
                    FileFormatLabel(file: file)
                        .font(.caption).foregroundStyle(Color.primary.opacity(0.76))
                }
                .lineLimit(1)
                .frame(maxWidth: .infinity, alignment: .leading)
                export()
            }
            .padding(.leading, 12)
            .padding([.vertical, .trailing], 6)
        }
        .connectedCard()
    }
}

#if os(iOS)
private typealias PDFSurface = UIViewRepresentable
#else
private typealias PDFSurface = NSViewRepresentable
#endif

private struct LocalPDF: PDFSurface {
    let document: PDFDocument

    private func makeView() -> PDFView {
        let view = PDFView()
        view.document = document
        view.autoScales = true
        return view
    }

    #if os(iOS)
    func makeUIView(context: Context) -> PDFView { makeView() }
    func updateUIView(_ view: PDFView, context: Context) {}
    #else
    func makeNSView(context: Context) -> PDFView { makeView() }
    func updateNSView(_ view: PDFView, context: Context) {}
    #endif
}

struct LocalPhotoPreview: ViewModifier {
    @Binding var preview: PlantFile?
    let link: PhotoLink?
    let action: (PlantFile) -> Void
    @State private var ready = false
    @State private var confirmed: PlantFile?

    func body(content: Content) -> some View {
        content.sheet(item: $preview, onDismiss: {
            ready = false
            if let file = confirmed {
                confirmed = nil
                (link?.attach ?? action)(file)
            }
        }) { file in
            VStack(spacing: 12) {
                HStack {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(file.displayTitle).font(.headline).lineLimit(2).truncationMode(.middle)
                        if file.displayTitle != file.name {
                            Text(file.name).font(.caption).lineLimit(1).truncationMode(.middle)
                        }
                        FileFormatLabel(file: file).font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button(label("close")) { preview = nil }.keyboardShortcut(.cancelAction)
                }
                Group {
                    if file.mimeType == "application/pdf" {
                        if let path = file.path, let document = PDFDocument(url: URL(fileURLWithPath: path)),
                           !document.isLocked, document.pageCount > 0 {
                            LocalPDF(document: document)
                        } else {
                            ContentUnavailableView {
                                Label(label("fileUnavailable"), webIcon: "file", size: 40)
                            }
                        }
                    } else {
                        LocalPhoto(path: file.path, pixelLimit: 2048) { ready = $0 }
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                let confirm = Button {
                    confirmed = file
                    preview = nil
                } label: {
                    Label(label(link?.title ?? "export"), systemImage: link == nil ? "square.and.arrow.up" : "link")
                }
                if link == nil {
                    confirm.buttonStyle(.bordered)
                } else {
                    confirm.buttonStyle(.borderedProminent).disabled(!ready)
                }
            }
            .padding(16)
            #if os(macOS)
            .frame(minWidth: 360, idealWidth: 700, minHeight: 300, idealHeight: 540)
            #endif
        }
    }
}

struct LocalPhotoFile: Transferable {
    let name: String
    let data: Data

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { file in
            try LocalPhotoFile(url: file.file)
        }
    }

    init(url: URL) throws {
        name = url.lastPathComponent
        data = try PhotoBytes(url: url, maxBytes: Sites.maxPhotoBytes).data
    }
}

struct LocalPhotoPicker: View {
    let title: String
    @Binding var job: Task<Void, Never>?
    @Binding var error: String?
    let picked: (LocalPhotoFile) async throws -> Void
    #if os(iOS)
    @State private var selected: PhotosPickerItem?
    #else
    @State private var choosing = false
    #endif

    var body: some View {
        Group {
            #if os(iOS)
            PhotosPicker(selection: $selected, matching: .images, preferredItemEncoding: .compatible) {
                Label(label(title), webIcon: "image")
            }
            .onChange(of: selected) { _, item in
                guard let item else { return }
                selected = nil
                read { try await item.loadTransferable(type: LocalPhotoFile.self) }
            }
            #else
            Button { choosing = true } label: {
                Label(label(title), webIcon: "image")
            }
            .fileImporter(isPresented: $choosing, allowedContentTypes: [.jpeg, .png, .webP]) { result in
                read { try LocalPhotoFile(url: result.get()) }
            }
            #endif
        }
        .help(label(title))
        .disabled(job != nil)
    }

    private func read(_ load: @escaping @Sendable () async throws -> LocalPhotoFile?) {
        guard job == nil else { return }
        error = nil
        job = Task {
            defer { job = nil }
            let image = try? await Task.detached(priority: .utility, operation: load).value
            guard !Task.isCancelled else { return }
            guard let image else { error = "invalidMedia"; return }
            do { try await picked(image) }
            catch let failure as ConnectionFailure { error = failure.key }
            catch { self.error = "storageUnavailable" }
        }
    }
}
