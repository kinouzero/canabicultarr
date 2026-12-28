import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import AVFoundation
import PhotosUI
import UIKit

extension EntryFiles.Source: Transferable {
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { file in
            try EntryFiles.Source(url: file.file)
        }
    }
}
#endif

struct EntryFilePicker: View {
    @Binding var files: EntryFiles
    @Binding var job: Task<Void, Never>?
    @Binding var error: String?
    @State private var importing = false
    #if os(iOS)
    @State private var photos = false
    @State private var selected = [PhotosPickerItem]()
    @State private var camera = false
    #endif

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            addButton
                .buttonStyle(.bordered)
                .disabled(!files.canAdd)
                .fileImporter(isPresented: $importing, allowedContentTypes: [.jpeg, .png, .webP, .pdf],
                              allowsMultipleSelection: true) { result in
                    if case .failure(let failure as CocoaError) = result, failure.code == .userCancelled { return }
                    guard let urls = try? result.get() else { error = "entryFilesInvalid"; return }
                    load(count: urls.count) { try urls.map(EntryFiles.Source.init(url:)) }
                }
            Text(label("entryFilesHint")).font(.caption).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            ForEach(files.items) { item in
                HStack(spacing: 10) {
                    Image(systemName: item.data.starts(with: "%PDF-".utf8) ? "doc.richtext" : "photo")
                        .accessibilityHidden(true)
                    VStack(alignment: .leading) {
                        Text(verbatim: item.name).lineLimit(1).truncationMode(.middle)
                        Text(Int64(item.data.count), format: .byteCount(style: .file))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 0)
                    Button(role: .destructive) {
                        guard job == nil else { return }
                        files.remove(item.id)
                        error = nil
                    } label: {
                        Label(label("entryRemoveFile"), webIcon: "trash")
                    }
                    .buttonStyle(.bordered)
                    .labelStyle(.iconOnly)
                    .accessibilityLabel(label("entryRemoveFile") + " " + item.name)
                    .help(label("entryRemoveFile"))
                }
            }
        }
        .disabled(job != nil)
    }

    private var addButton: some View {
        let title = Label(label("entryAddFiles"), systemImage: "paperclip")
        #if os(iOS)
        return Menu {
            Button { importing = true } label: {
                Label(label("careDocuments"), webIcon: "folder")
            }
            Button { photos = true } label: {
                Label(label("choosePhoto"), webIcon: "image")
            }
            if UIImagePickerController.isSourceTypeAvailable(.camera) {
                Button {
                    Task {
                        if await AVCaptureDevice.requestAccess(for: .video) { camera = true }
                        else { error = "noCamera" }
                    }
                } label: {
                    Label(label("serverTakePhoto"), webIcon: "camera")
                }
            }
        } label: { title }
        .photosPicker(isPresented: $photos, selection: $selected, maxSelectionCount: max(1, files.remainingCount),
                      selectionBehavior: .ordered, matching: .images, preferredItemEncoding: .compatible)
        .onChange(of: selected) { _, items in
            selected = []
            load(count: items.count) {
                var sources = [EntryFiles.Source]()
                for item in items {
                    guard let source = try await item.loadTransferable(type: EntryFiles.Source.self) else {
                        throw ConnectionFailure("entryFilesInvalid")
                    }
                    sources.append(source)
                }
                return sources
            }
        }
        .fullScreenCover(isPresented: $camera) {
            WorkspaceCamera { data in
                camera = false
                guard job == nil else { return }
                guard let data else { error = "entryFilesInvalid"; return }
                do {
                    try files.append(name: "photo-\(UUID().uuidString.lowercased()).jpg", data: data)
                    error = nil
                } catch let failure as ConnectionFailure { error = failure.key }
                catch { self.error = "entryFilesInvalid" }
            }.ignoresSafeArea()
        }
        #else
        return Button { importing = true } label: { title }
        #endif
    }

    private func load(count: Int, sources: @escaping @Sendable () async throws -> [EntryFiles.Source]) {
        guard job == nil, count > 0 else { return }
        guard count <= files.remainingCount else { error = "entryFilesLimit"; return }
        let current = files
        error = nil
        job = Task {
            defer { job = nil }
            do {
                let updated = try await Task.detached(priority: .userInitiated) {
                    try await current.adding(sources())
                }.value
                if !Task.isCancelled { files = updated }
            } catch let failure as ConnectionFailure { error = failure.key }
            catch { self.error = "entryFilesInvalid" }
        }
    }
}
