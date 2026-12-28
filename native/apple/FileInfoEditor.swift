import SwiftUI

struct FileInfoEditor: View {
    private enum Field { case title, description }

    let sites: Sites
    let file: PlantFile
    let folderId: String?
    let archived: Bool
    let saved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @FocusState private var focus: Field?
    @State private var title: String
    @State private var description: String
    @State private var error: String?
    @State private var job: Task<Void, Never>?

    init(sites: Sites, file: PlantFile, folderId: String?, archived: Bool, saved: @escaping () -> Void) {
        self.sites = sites
        self.file = file
        self.folderId = folderId
        self.archived = archived
        self.saved = saved
        _title = State(initialValue: file.displayTitle)
        _description = State(initialValue: file.description ?? "")
    }

    private var titleValue: String { title.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var descriptionValue: String { description.trimmingCharacters(in: .whitespacesAndNewlines) }

    private var validation: String? {
        if titleValue.isEmpty || titleValue.unicodeScalars.count > 160 { return "fileTitleInvalid" }
        if descriptionValue.unicodeScalars.count > 2000 { return "fileDescriptionInvalid" }
        return nil
    }

    private var canSave: Bool {
        job == nil && validation == nil && (titleValue != file.displayTitle || descriptionValue != (file.description ?? ""))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(label("editFileInfo"), webIcon: "edit").font(.headline)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Label(file.name, webIcon: file.fileIcon).foregroundStyle(.secondary)
                        .textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
                    VStack(alignment: .leading, spacing: 4) {
                        caption("fileTitle", value: titleValue, limit: 160)
                        TextField(label("fileTitle"), text: $title)
                            .focused($focus, equals: .title)
                            .submitLabel(.next).onSubmit { focus = .description }
                    }
                    VStack(alignment: .leading, spacing: 4) {
                        caption("fileDescription", value: descriptionValue, limit: 2000)
                        TextField(label("fileDescription"), text: $description, axis: .vertical)
                            .lineLimit(4...8).focused($focus, equals: .description)
                    }
                }
                .textFieldStyle(.roundedBorder)
                .disabled(job != nil)
                .padding(3)
            }
            .scrollDismissesKeyboard(.interactively)
            if let message = validation ?? error {
                Text(label(message)).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true)
            }
            HStack {
                if job != nil { ProgressView().accessibilityLabel(label("busy")) }
                Spacer(minLength: 0)
                Button(label("cancel")) { dismiss() }.keyboardShortcut(.cancelAction).disabled(job != nil)
                Button(label("save")) { save() }.buttonStyle(.borderedProminent)
                    .keyboardShortcut("s", modifiers: .command).disabled(!canSave)
            }
        }
        .padding(16)
        .controlSize(.large)
        .interactiveDismissDisabled(job != nil)
        .onAppear { focus = .title }
        .onDisappear { job?.cancel() }
        .onChange(of: title) { error = nil }
        .onChange(of: description) { error = nil }
        #if os(macOS)
        .frame(minWidth: 340, idealWidth: 520, minHeight: 340, idealHeight: 420)
        #endif
    }

    private func caption(_ key: String, value: String, limit: Int) -> some View {
        HStack {
            Text(label(key)).font(.subheadline.weight(.medium))
            Spacer(minLength: 4)
            Text("\(value.unicodeScalars.count)/\(limit)").font(.caption.monospacedDigit()).foregroundStyle(.secondary)
        }.accessibilityElement(children: .combine)
    }

    private func save() {
        guard canSave else { return }
        let title = titleValue
        let details = descriptionValue
        focus = nil
        error = nil
        job = Task {
            defer { job = nil }
            do {
                let updated = try await sites.updateDocumentInfo(file, title: title,
                    description: details.isEmpty ? nil : details, folderId: folderId, archived: archived).checked()
                guard updated.data.first?.id == file.id else { throw ConnectionFailure("fileChanged") }
                if !Task.isCancelled { saved() }
            } catch {
                if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable" }
            }
        }
    }
}
