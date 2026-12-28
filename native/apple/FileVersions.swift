import SwiftUI

extension PlantFile {
    var fileIcon: String { catalogFormat ?? "file" }

    var formatName: String {
        switch mimeType {
        case "application/pdf": label("filePdf")
        case "image/png": "PNG"
        case "image/jpeg": "JPEG"
        case "image/webp": "WebP"
        default: label("untitledFile")
        }
    }
}

struct FileFormatLabel: View {
    let file: PlantFile

    var body: some View {
        HStack(spacing: 5) {
            Text(file.formatName).fontWeight(.semibold)
            if let size = file.byteCount {
                Text("·").accessibilityHidden(true)
                Text(size, format: .byteCount(style: .file))
            }
        }
    }
}

struct FileSummary: View {
    let file: PlantFile
    var isCurrent: Bool?
    var wide = false
    var expectsThumbnail = true
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let columns = wide && !typeSize.isAccessibilitySize
        HStack(spacing: 12) {
            Group {
                if let path = file.path, file.catalogFormat == "image" {
                    LocalPhoto(path: path, pixelLimit: 160)
                } else {
                    WebIcon(file.fileIcon, size: 26).foregroundStyle(CultivationTint())
                }
            }
            .frame(width: columns ? 64 : 48, height: columns ? 64 : 48)
            .background(CultivationTint().opacity(0.09))
            .clipShape(.rect(cornerRadius: 10))
            .accessibilityHidden(true)

            VStack(alignment: .leading, spacing: 4) {
                if let isCurrent, let version = file.version {
                    let suffix = isCurrent ? " · " + label("currentVersion") : ""
                    Text(label("fileVersion") + " " + version.formatted(.number.locale(appLocale)) + suffix)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(isCurrent ? AnyShapeStyle(CultivationTint()) : AnyShapeStyle(.primary))
                }
                Text(file.displayTitle).font(.headline).lineLimit(2).truncationMode(.middle)
                if file.displayTitle != file.name {
                    Text(file.name).font(.caption).foregroundStyle(Color.primary.opacity(0.76)).lineLimit(1).truncationMode(.middle)
                }
                if let notes = file.description, !notes.isEmpty {
                    Text(notes).font(.subheadline).lineLimit(2)
                }
                if !columns { metadata }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if columns { metadata.fixedSize(horizontal: true, vertical: false) }
        }
        .multilineTextAlignment(.leading)
    }

    private var metadata: some View {
        VStack(alignment: .leading, spacing: 4) {
            FileFormatLabel(file: file)
            Label(Date(timeIntervalSince1970: Double(file.createdAt) / 1000).appFormatted(), webIcon: "clock", size: 13)
            if expectsThumbnail && file.catalogFormat == "image" && file.path == nil {
                Label(label("missingFile"), webIcon: "warning", size: 13)
            }
        }
        .font(.caption)
        .foregroundStyle(Color.primary.opacity(0.76))
    }
}

struct FilePreview: ViewModifier {
    let sites: Sites
    @Binding var preview: PlantFile?
    @Binding var download: PlantFile?
    @Binding var error: String?
    @Binding var notice: String?
    var link: PhotoLink?
    @State private var copy: ConnectedMedia.Copy?
    @State private var exporting = false
    @State private var displayed: PlantFile?

    func body(content: Content) -> some View {
        content
            .modifier(LocalPhotoPreview(preview: $displayed, link: link) { download = $0 })
            .task(id: preview?.id) {
                guard let file = preview else { return }
                defer { preview = nil }
                error = nil
                notice = nil
                do {
                    // Mixed attachment lists and PDF listings omit paths. Only open the selected file.
                    let resolved = file.path == nil ? try await sites.openDocument(id: file.id) : file
                    try Task.checkCancellation()
                    displayed = resolved
                } catch {
                    if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "fileUnavailable" }
                }
            }
            .task(id: download?.id) {
                guard let file = download else { return }
                error = nil
                notice = nil
                defer { download = nil }
                do {
                    let result = try await sites.exportDocument(id: file.id)
                    try Task.checkCancellation()
                    copy = result
                    exporting = true
                } catch {
                    if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable" }
                }
            }
            .saveFile(copy, exporting: $exporting) { key in
                if key == "copySaved" { notice = key } else { error = key }
            }
            .onChange(of: exporting) { if !exporting { copy = nil } }
    }
}

struct FileVersions: View {
    let sites: Sites
    let file: PlantFile
    @Environment(\.dismiss) private var dismiss
    @State private var page = 1
    @State private var revision = 0
    @State private var result: Page<PlantFile>?
    @State private var loading = true
    @State private var error: String?
    @State private var notice: String?
    @State private var preview: PlantFile?
    @State private var download: PlantFile?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label(label("fileVersions"), webIcon: "clock").font(.headline)
                Spacer()
                Button(label("close")) { dismiss() }.keyboardShortcut(.cancelAction)
            }
            if page > 1 {
                Text(file.displayTitle).lineLimit(2).truncationMode(.middle).foregroundStyle(.secondary)
            }
            if let error {
                Text(label(error)).foregroundStyle(.red)
            } else if let notice {
                Label(label(notice), webIcon: "check").foregroundStyle(CultivationTint())
            }
            if loading {
                ProgressView().accessibilityLabel(label("busy"))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                ScrollView {
                    LazyVStack(spacing: 12) {
                        ForEach(result?.data ?? []) { version in
                            HStack(spacing: 12) {
                                Button { preview = version } label: {
                                    FileSummary(file: version, isCurrent: version.id == file.id)
                                        .contentShape(.rect)
                                }
                                .buttonStyle(.plain)
                                .accessibilityHint(label("filePreview"))
                                Button { download = version } label: {
                                    Label(label("export"), systemImage: "square.and.arrow.up")
                                }
                                .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly).help(label("export"))
                                .accessibilityLabel(label("export") + " · " + label("fileVersion") + " " + (version.version?.formatted(.number.locale(appLocale)) ?? version.name))
                            }
                            .padding(12)
                            .connectedCard()
                        }
                    }
                }
                .disabled(download != nil || preview != nil)
                .id(page)
            }
            LocalPager(page: $page, hasNext: result?.hasNext == true) { revision += 1 }
                .disabled(loading || download != nil || preview != nil)
        }
        .padding(16)
        #if os(macOS)
        .frame(minWidth: 360, idealWidth: 540, minHeight: 320, idealHeight: 500)
        #endif
        .modifier(FilePreview(sites: sites, preview: $preview, download: $download, error: $error, notice: $notice))
        .task(id: [page, revision]) { await load() }
    }

    private func load() async {
        loading = true
        error = nil
        notice = nil
        do {
            let history = try await sites.documentVersions(id: file.id, page: page).checked()
            guard !Task.isCancelled else { return }
            if history.data.isEmpty { throw ConnectionFailure("fileChanged") }
            result = history
        } catch {
            guard !Task.isCancelled else { return }
            result = nil
            self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
        }
        loading = false
    }
}
