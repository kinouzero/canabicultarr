import SwiftUI
import UniformTypeIdentifiers

private struct FolderQuery: Equatable {
    var id: String?
    var page = 1
    var search = "" { didSet { page = 1 } }
    var archived = false { didSet { page = 1 } }
    var sort = "newest" { didSet { page = 1 } }
    var format = "" { didSet { page = 1 } }
    var revision = 0

    var filtered: Bool { archived || !format.isEmpty || sort != "newest" }
}

extension Page {
    @discardableResult
    func checked() throws -> Self {
        guard (200..<300).contains(status) else {
            throw ConnectionFailure(error == "invalidMedia" ? "invalidDocument" : error ?? "storageUnavailable")
        }
        return self
    }
}

struct FileExplorer: View {
    struct Move: Identifiable {
        enum Items {
            case folder(LocalFolder)
            case documents([String], archived: Bool)
        }

        let id = UUID()
        let name: String
        let sourceId: String?
        let items: Items

        var folderId: String? {
            if case .folder(let folder) = items { return folder.id }
            return nil
        }
    }

    let sites: Sites
    var moving: Move?
    var moved: (() -> Void)?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.dynamicTypeSize) private var typeSize
    @FocusState private var searching: Bool
    @State private var wide = false
    @State private var query = FolderQuery()
    @State private var result: Page<FolderEntry>?
    @State private var loading = true
    @State private var job: Task<Void, Never>?
    @State private var error: String?
    @State private var notice: String?
    @State private var renaming: LocalFolder?
    @State private var editing = false
    @State private var name = ""
    @State private var deleting: FolderEntry?
    @State private var editingFile: PlantFile?
    @State private var versions: PlantFile?
    @State private var replacing: PlantFile?
    @State private var destination: Move?
    @State private var selected: Set<String>?
    @State private var confirmingArchive = false
    @State private var importing = false
    @State private var preview: PlantFile?
    @State private var download: PlantFile?

    private var busy: Bool { loading || job != nil || download != nil || preview != nil }
    private var deleteLabel: String {
        if case .document = deleting { return label("deleteFile") }
        return label("deleteFolder")
    }
    private var path: [LocalFolder] { result?.folderPath ?? [] }
    private var nameValue: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var files: [PlantFile] {
        result?.data.compactMap { if case .document(let file) = $0 { file } else { nil } } ?? []
    }
    private var pageIds: [String] { files.map(\.id) }
    private var selectedIds: [String] { pageIds.filter { selected?.contains($0) == true } }
    private var selectionLabel: String { label("selectedFiles") + " · " + selectedIds.count.formatted(.number.locale(appLocale)) }
    private var archiveLabel: String { label(query.archived ? "restoreFiles" : "archiveFiles") }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let moving {
                HStack {
                    Label(label("movingTo"), webIcon: "folder").font(.headline)
                    Spacer()
                    Button(label("cancel")) { dismiss() }.keyboardShortcut(.cancelAction).disabled(job != nil)
                }
                if !searching {
                    Text(moving.name).lineLimit(1).truncationMode(.middle).foregroundStyle(.secondary)
                }
            }
            folderBar
            filters
            if selected != nil { selectionBar }
            if let error {
                Text(label(error)).foregroundStyle(.red)
            } else if let notice {
                Label(label(notice), webIcon: "check").foregroundStyle(CultivationTint())
            }
            entries.frame(maxWidth: .infinity, maxHeight: .infinity).disabled(busy)
            LocalPager(page: $query.page, hasNext: result?.hasNext == true) { query.revision += 1 }
                .disabled(busy)
            if let moving, !searching {
                Button { move(moving) } label: {
                    Label(label("moveHere"), systemImage: "folder.badge.plus")
                        .frame(maxWidth: .infinity)
                }
                .controlSize(.large).buttonStyle(.borderedProminent)
                .disabled(busy || result == nil || query.id == moving.sourceId || path.contains { $0.id == moving.folderId })
            }
        }
        .padding(16)
        .frame(maxWidth: 1120)
        .onGeometryChange(for: Bool.self) { $0.size.width >= 780 } action: { wide = $0 }
        .interactiveDismissDisabled(job != nil)
        .task(id: query) { await load(query) }
        .onDisappear { job?.cancel() }
        .onChange(of: query) { before, after in
            selected = nil
            if before.revision == after.revision { notice = nil }
        }
        .alert(label(renaming == nil ? "newFolder" : "renameFolder"), isPresented: $editing) {
            TextField(label("folderName"), text: $name)
            Button(label("cancel"), role: .cancel) {}
            Button(label("save")) { saveFolder() }
                .disabled(nameValue.isEmpty || nameValue.unicodeScalars.count > 120 || nameValue == renaming?.name)
        }
        .alert(deleteLabel, isPresented: Binding(
            get: { deleting != nil }, set: { if !$0 { deleting = nil } }
        ), presenting: deleting) { entry in
            Button(label("cancel"), role: .cancel) {}
            Button(deleteLabel, role: .destructive) { delete(entry) }
        } message: { entry in
            switch entry {
            case .document: Text(entry.name + "\n" + label("confirmDeleteFile"))
            case .folder: Text(entry.name + "\n" + label("confirmDeleteFolder"))
            }
        }
        .alert(archiveLabel, isPresented: $confirmingArchive) {
            Button(label("cancel"), role: .cancel) {}
            Button(archiveLabel) { changeArchiveState() }.disabled(selectedIds.isEmpty)
        } message: {
            Text(label(query.archived ? "confirmRestoreFiles" : "confirmArchiveFiles") + "\n" + selectionLabel)
        }
        .sheet(item: $destination) { move in
            FileExplorer(sites: sites, moving: move) {
                destination = nil
                refresh(selected == nil ? "fileMoved" : "filesMoved")
            }
            #if os(macOS)
            .frame(minWidth: 360, idealWidth: 540, minHeight: 380, idealHeight: 520)
            #endif
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.jpeg, .png, .webP, .pdf]) { picked in
            importFile(picked)
        }
        .sheet(item: $editingFile) { file in
            FileInfoEditor(sites: sites, file: file, folderId: query.id, archived: query.archived) {
                editingFile = nil
                refresh("fileInfoSaved")
            }
        }
        .sheet(item: $versions) { file in
            FileVersions(sites: sites, file: file)
        }
        .modifier(FilePreview(sites: sites, preview: $preview, download: $download, error: $error, notice: $notice))
    }

    private var folderBar: some View {
        HStack(spacing: 8) {
            breadcrumbs
            Spacer(minLength: 0)
            HStack(spacing: 8) {
                if moving == nil && (selected != nil || !files.isEmpty) {
                    let toggle = label(selected == nil ? "selectFiles" : "cancelSelection")
                    Button {
                        searching = false
                        selected = selected == nil ? [] : nil
                    } label: {
                        Label(toggle, systemImage: selected == nil ? "checklist" : "xmark")
                    }
                    .help(toggle)
                }
                if selected == nil {
                    Button { edit(nil) } label: {
                        Label(label("newFolder"), systemImage: "folder.badge.plus")
                    }
                    .help(label("newFolder"))
                    .disabled(result == nil)
                    if moving == nil && !query.archived {
                        Button { pickFile() } label: {
                            Label(label("importFile"), webIcon: "plus")
                        }
                        .help(label("importFile"))
                        .disabled(result == nil)
                    }
                }
            }
            .fixedSize().labelStyle(.iconOnly).buttonStyle(ConnectedIconStyle())
        }
        .disabled(busy)
    }

    @ViewBuilder private var breadcrumbs: some View {
        let root = Label(label("rootFolder"), webIcon: "folder")
        if query.id == nil {
            root.font(.headline)
        } else {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 6) {
                    Button { open(nil) } label: { root }
                    ForEach(path) { folder in
                        WebIcon("chevronRight", size: 14)
                        if folder.id == query.id {
                            Text(folder.name).font(.headline)
                        } else {
                            Button(folder.name) { open(folder.id) }
                        }
                    }
                }
                .buttonStyle(.plain)
                .fixedSize(horizontal: true, vertical: false)
                HStack(spacing: 8) {
                    Button { open(path.last?.parentId) } label: {
                        Label(label("back"), webIcon: "arrowUp")
                    }.labelStyle(.iconOnly).buttonStyle(ConnectedIconStyle()).help(label("back"))
                    Menu {
                        Button { open(nil) } label: { root }
                        ForEach(path.dropLast()) { folder in
                            Button { open(folder.id) } label: { Label(folder.name, webIcon: "folder") }
                        }
                    } label: {
                        Text(path.last?.name ?? label("chooseFolder")).lineLimit(1).truncationMode(.middle)
                    }
                }
            }
        }
    }

    private var filters: some View {
        let expanded = wide && !typeSize.isAccessibilitySize
        let layout = expanded ? AnyLayout(HStackLayout(spacing: 12)) : AnyLayout(VStackLayout(spacing: 12))
        return layout {
            HStack(spacing: 8) {
                CatalogSearch(text: $query.search, prompt: "searchFolder", showsClear: !query.filtered)
                    .focused($searching).onSubmit { searching = false }
                if moving == nil {
                    CatalogMenu(title: "catalogSort", value: $query.sort, expanded: expanded,
                                choices: [("newest", "sortNewest"), ("oldest", "sortOldest"),
                                          ("name", "sortName"), ("size", "sortLargest")])
                }
                if query.filtered {
                    Button {
                        searching = false
                        query = FolderQuery(id: query.id, revision: query.revision)
                    } label: {
                        Label(label("clearFilters"), systemImage: "arrow.uturn.backward")
                    }.labelStyle(.iconOnly).help(label("clearFilters"))
                }
            }
            if moving == nil {
                HStack(spacing: 8) {
                    Picker(label("fileExplorer"), selection: $query.archived) {
                        Text(label("activeFiles")).tag(false)
                        Text(label("archivedFiles")).tag(true)
                    }.pickerStyle(.segmented).labelsHidden().frame(maxWidth: expanded ? 220 : .infinity)
                    CatalogMenu(title: "fileFormat", value: $query.format, expanded: !typeSize.isAccessibilitySize,
                                choices: [("", wide ? "fileAllFormats" : "fileFormat"), ("image", "fileImages"), ("pdf", "filePdf")],
                                icon: query.format.isEmpty ? "filters" : query.format)
                }
            }
        }
        .buttonStyle(ConnectedIconStyle())
        .disabled(job != nil || download != nil)
    }

    private var selectionBar: some View {
        ViewThatFits(in: .horizontal) {
            selectionActions.fixedSize(horizontal: true, vertical: false)
            selectionActions.labelStyle(.iconOnly)
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .disabled(busy)
    }

    private var selectionActions: some View {
        let ids = selectedIds
        let all = ids.count == pageIds.count
        return HStack(spacing: 12) {
            Button { selected = all ? [] : Set(pageIds) } label: {
                Label(label("selectPage"), systemImage: all ? "checkmark.square.fill" : "square")
            }
            .help(label("selectPage"))
            .accessibilityAddTraits(all ? .isSelected : [])
            Text(ids.count, format: .number).font(.headline).monospacedDigit()
                .accessibilityLabel(label("selectedFiles")).accessibilityValue(ids.count.formatted(.number.locale(appLocale)))
            Spacer(minLength: 0)
            Button {
                searching = false
                destination = Move(name: selectionLabel, sourceId: query.id, items: .documents(ids, archived: query.archived))
            } label: {
                Label(label("moveFile"), webIcon: "folder")
            }.disabled(ids.isEmpty).help(label("moveFile"))
            Button {
                searching = false
                confirmingArchive = true
            } label: {
                Label(archiveLabel, systemImage: query.archived ? "arrow.uturn.backward" : "archivebox")
            }.disabled(ids.isEmpty).help(archiveLabel)
        }
    }

    @ViewBuilder private var entries: some View {
        if loading || job != nil {
            ProgressView().accessibilityLabel(label("busy"))
        } else if let result {
            let folders = result.data.compactMap { entry -> LocalFolder? in
                if case .folder(let folder) = entry { folder } else { nil }
            }
            let documents = files
            ScrollView {
                LazyVStack(spacing: 12) {
                    if !folders.isEmpty {
                        DashboardGrid {
                            ForEach(folders) { folder in
                                entryRow(.folder(folder)) { folderLink(folder) }
                            }
                        }
                    }
                    ForEach(documents) { file in
                        entryRow(.document(file)) { document(file) }
                    }
                    if result.data.isEmpty || (moving == nil && documents.isEmpty && !result.hasNext) {
                        ContentUnavailableView {
                            Label(label(emptyMessage), webIcon: moving == nil ? "file" : "folder", size: 36)
                        }.connectedCard()
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .id(query.page)
        }
    }

    private var emptyMessage: String {
        if !query.search.isEmpty || !query.format.isEmpty { return "noFolderResults" }
        if moving != nil { return "noSubfolders" }
        if query.archived { return "emptyArchivedFiles" }
        return result?.data.isEmpty == true ? "emptyFolder" : "filesEmpty"
    }

    private func folderLink(_ folder: LocalFolder) -> some View {
        Button { open(folder.id) } label: {
            HStack(spacing: 12) {
                WebIcon("folder", size: 22).foregroundStyle(CultivationTint())
                Text(folder.name).font(.headline).lineLimit(2).truncationMode(.middle)
                Spacer(minLength: 0)
                WebIcon("arrow").foregroundStyle(CultivationTint())
            }.frame(minHeight: 40).contentShape(.rect)
        }.disabled(folder.id == moving?.folderId)
    }

    private func entryRow(_ entry: FolderEntry, @ViewBuilder content: () -> some View) -> some View {
        HStack(spacing: 12) {
            content()
            if moving == nil && selected == nil {
                actions(entry)
            }
        }
        .buttonStyle(.plain)
        .padding(12)
        .connectedCard()
    }

    private func document(_ file: PlantFile) -> some View {
        let checked = selected?.contains(file.id) == true
        return Button {
            searching = false
            if selected != nil {
                if checked { selected?.remove(file.id) } else { selected?.insert(file.id) }
            } else {
                preview = file
            }
        } label: {
            HStack(spacing: 12) {
                FileSummary(file: file, wide: wide)
                if selected != nil {
                    Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(CultivationTint()).font(.title2).accessibilityHidden(true)
                }
            }
            .contentShape(.rect)
        }
        .accessibilityAddTraits(checked ? .isSelected : [])
        .accessibilityHint(label(selected != nil ? "selectFiles" : "filePreview"))
    }

    private func actions(_ entry: FolderEntry) -> some View {
        let title = switch entry {
        case .folder: label("folderActions")
        case .document: label("fileActions")
        }
        return Menu {
            Button {
                searching = false
                let items: Move.Items = switch entry {
                case .folder(let folder): .folder(folder)
                case .document(let file): .documents([file.id], archived: query.archived)
                }
                destination = Move(name: entry.name, sourceId: query.id, items: items)
            } label: {
                Label(label("moveFile"), webIcon: "folder")
            }
            switch entry {
            case .folder(let folder):
                Button { edit(folder) } label: {
                    Label(label("renameFolder"), webIcon: "edit")
                }
                deleteAction(entry, key: "deleteFolder")
            case .document(let file):
                Button { searching = false; editingFile = file } label: {
                    Label(label("editFileInfo"), webIcon: "edit")
                }
                Button { searching = false; versions = file } label: {
                    Label(label("fileVersions"), webIcon: "clock")
                }
                Button { searching = false; download = file } label: {
                    Label(label("export"), systemImage: "square.and.arrow.up")
                }
                if query.archived {
                    deleteAction(entry, key: "deleteFile")
                } else {
                    Button { pickFile(replacing: file) } label: {
                        Label(label("replaceFile"), webIcon: "refresh")
                    }
                }
            }
        } label: {
            WebIcon("more")
        }
        .menuStyle(.button).menuIndicator(.hidden)
        .buttonStyle(ConnectedIconStyle())
        .fixedSize()
        .help(title)
        .accessibilityLabel(title + " · " + entry.name)
    }

    private func deleteAction(_ entry: FolderEntry, key: String) -> some View {
        Button(role: .destructive) { searching = false; deleting = entry } label: {
            Label(label(key), webIcon: "trash")
        }
    }

    private func open(_ id: String?) {
        searching = false
        query.id = id
        query.search = ""
    }

    private func refresh(_ message: String) {
        notice = message
        query.revision += 1
    }

    private func load(_ query: FolderQuery) async {
        loading = true
        error = nil
        do {
            if !query.search.isEmpty { try await Task.sleep(for: .milliseconds(220)) }
            let page = try await sites.browseFolder(query.id, page: query.page, search: query.search,
                                                    foldersOnly: moving != nil, archived: query.archived,
                                                    sort: query.sort, format: query.format).checked()
            guard !Task.isCancelled else { return }
            if page.data.isEmpty && query.page > 1 {
                self.query.page -= 1
                return
            }
            result = page
        } catch {
            guard !Task.isCancelled else { return }
            result = nil
            self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
        }
        loading = false
    }

    private func edit(_ folder: LocalFolder?) {
        searching = false
        renaming = folder
        name = folder?.name ?? ""
        editing = true
    }

    private func saveFolder() {
        let value = nameValue
        run {
            let reply = try await sites.saveFolder(renaming, name: value, parentId: query.id).checked()
            guard let saved = reply.data.first else { throw ConnectionFailure("storageUnavailable") }
            if moving != nil {
                open(saved.id)
            } else if renaming == nil {
                open(query.id)
            }
            refresh(renaming == nil ? "folderCreated" : "folderUpdated")
        }
    }

    private func delete(_ entry: FolderEntry) {
        run {
            switch entry {
            case .folder(let folder):
                try await sites.deleteFolder(folder).checked()
                refresh("folderDeleted")
            case .document(let file):
                guard query.archived else { throw ConnectionFailure("fileChanged") }
                try await sites.deleteDocument(id: file.id, folderId: query.id).checked()
                refresh("fileDeleted")
            }
        }
    }

    private func changeArchiveState() {
        let ids = selectedIds
        guard !ids.isEmpty else { return }
        let archived = !query.archived
        run {
            try await sites.setDocumentsArchived(ids: ids, folderId: query.id, archived: archived).checked()
            refresh(archived ? "filesArchived" : "filesRestored")
        }
    }

    private func move(_ move: Move) {
        run {
            switch move.items {
            case .documents(let ids, let archived):
                try await sites.moveDocuments(ids: ids, fromFolderId: move.sourceId,
                                              folderId: query.id, archived: archived).checked()
            case .folder(let folder):
                try await sites.saveFolder(folder, name: folder.name, parentId: query.id).checked()
            }
            if !Task.isCancelled { moved?() }
        }
    }

    private func pickFile(replacing file: PlantFile? = nil) {
        searching = false
        replacing = file
        importing = true
    }

    private func importFile(_ picked: Result<URL, Error>) {
        let target = replacing
        replacing = nil
        run {
            guard !query.archived else { throw ConnectionFailure("fileChanged") }
            let url = try picked.get()
            guard let photo = try? await Task.detached(priority: .utility, operation: {
                try PhotoBytes(url: url, maxBytes: Sites.maxPhotoBytes)
            }).value else { throw ConnectionFailure("invalidDocument") }
            try Task.checkCancellation()
            let reply: Page<PlantFile>
            if let target {
                reply = try await sites.replaceDocument(id: target.id, name: url.lastPathComponent,
                                                        data: photo.data, folderId: query.id).checked()
            } else {
                reply = try await sites.addDocument(name: url.lastPathComponent, data: photo.data, folderId: query.id).checked()
            }
            guard let saved = reply.data.first else { throw ConnectionFailure("storageUnavailable") }
            if saved.catalogFormat != query.format { query.format = "" }
            query.search = ""
            refresh(target == nil ? "fileImported" : "fileReplaced")
        }
    }

    private func run(_ action: @escaping () async throws -> Void) {
        guard job == nil else { return }
        searching = false
        error = nil
        notice = nil
        job = Task {
            defer { job = nil }
            do { try await action() }
            catch {
                if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable" }
            }
        }
    }
}
