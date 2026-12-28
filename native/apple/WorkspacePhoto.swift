import SwiftUI
import UniformTypeIdentifiers
#if os(iOS)
import AVFoundation
import PhotosUI
import UIKit
#endif

struct CoverImage: View {
    let image: CGImage
    var preservePortrait = true

    var body: some View {
        let photo = Image(decorative: image, scale: 1).resizable().interpolation(.high)
        if preservePortrait && image.height >= image.width {
            // Keep the entire subject visible in vertical and square photos.
            photo.scaledToFit()
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background { photo.scaledToFill().blur(radius: 18).opacity(0.65) }
                .background(.black)
        } else {
            photo.scaledToFill()
        }
    }
}

struct DashboardPhoto<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        Color.clear.aspectRatio(1.6, contentMode: .fit)
            .frame(maxHeight: 256)
            // A neighbor with more rows of tags must not stretch this cover.
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity)
            .overlay(content: content)
            .clipped()
            .accessibilityHidden(true)
    }
}

struct WorkspaceThumbnail: View {
    enum Presentation { case thumbnail, cover, gallery }

    let encoded: String
    var presentation: Presentation = .thumbnail
    @State private var image: CGImage?

    var body: some View {
        let small = presentation == .thumbnail
        Color.clear
            .frame(width: small ? 56 : nil, height: small ? 56 : nil)
            .overlay {
                if let image {
                    CoverImage(image: image, preservePortrait: presentation == .gallery)
                } else {
                    WebIcon("image").foregroundStyle(.secondary)
                }
            }
            .clipShape(.rect(cornerRadius: small ? 8 : 0))
            .accessibilityHidden(true)
            .task(id: encoded) {
                image = nil
                guard encoded.utf8.count <= 32_768 else { return }
                let result = await Task.detached(priority: .utility) { [encoded] in
                    Data(base64Encoded: encoded).flatMap { ImageAnalysis.uploadPreview($0, maxPixels: 160 * 160) }
                }.value
                if !Task.isCancelled { image = result }
            }
    }
}

struct WorkspacePhoto: Sendable {
    let data: Data
    let preview: CGImage
}

struct WorkspacePhotoPicker: View {
    @Binding var photo: WorkspacePhoto?
    @State private var importing = false
    @State private var reading: Task<Void, Never>?
    @State private var error: String?
    #if os(iOS)
    @State private var item: PhotosPickerItem?
    @State private var camera = false
    #endif

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            if let photo {
                Image(decorative: photo.preview, scale: 1)
                    .resizable().scaledToFit().frame(maxHeight: 240)
                    .clipShape(.rect(cornerRadius: 12))
                    .accessibilityHidden(true)
            }
            if reading != nil { ProgressView(label("busy")) }
            Text(label(error ?? "serverPhotoHint"))
                .font(.callout).foregroundStyle(error == nil ? Color.secondary : Color.red)
            Button { importing = true } label: {
                Label(label("serverChoosePhoto"), webIcon: "folder")
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.jpeg, .png, .webP]) { result in
                if case .failure(let failure as CocoaError) = result, failure.code == .userCancelled { return }
                read { try PhotoBytes(url: result.get()).data }
            }
            #if os(iOS)
            PhotosPicker(selection: $item, matching: .images, preferredItemEncoding: .compatible) {
                Label(label("choosePhoto"), webIcon: "image")
            }
            .onChange(of: item) { _, selected in
                guard let selected else { return }
                item = nil
                read { try await selected.loadTransferable(type: PhotoBytes.self)?.data }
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
                .fullScreenCover(isPresented: $camera) {
                    WorkspaceCamera { data in
                        camera = false
                        read { data }
                    }.ignoresSafeArea()
                }
            }
            #endif
        }
        .buttonStyle(.bordered)
        .disabled(reading != nil)
        .onDisappear { reading?.cancel() }
    }

    private func read(_ load: @escaping @Sendable () async throws -> Data?) {
        photo = nil
        error = nil
        reading = Task {
            let result = await Task.detached(priority: .userInitiated) { () -> WorkspacePhoto? in
                guard let bytes = try? await load(), let image = ImageAnalysis.uploadPreview(bytes) else { return nil }
                return WorkspacePhoto(data: bytes, preview: image)
            }.value
            reading = nil
            guard !Task.isCancelled else { return }
            photo = result
            if result == nil { error = "serverPhotoHint" }
        }
    }
}

#if os(iOS)
struct WorkspaceCamera: UIViewControllerRepresentable {
    let captured: (Data?) -> Void
    @Environment(\.dismiss) private var dismiss

    func makeCoordinator() -> Coordinator { Coordinator(owner: self) }

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIImagePickerController, context: Context) {}

    @MainActor final class Coordinator: NSObject, UINavigationControllerDelegate, UIImagePickerControllerDelegate {
        let owner: WorkspaceCamera
        init(owner: WorkspaceCamera) { self.owner = owner }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { owner.dismiss() }

        func imagePickerController(_ picker: UIImagePickerController,
                                   didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            guard let image = info[.originalImage] as? UIImage else { owner.captured(nil); return }
            // Render upright without camera metadata and cap the working image before encoding.
            let scale = min(1, 1600 / max(image.size.width, image.size.height))
            let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            format.opaque = true
            let renderer = UIGraphicsImageRenderer(size: size, format: format)
            let bytes = renderer.jpegData(withCompressionQuality: 0.8) { _ in
                image.draw(in: CGRect(origin: .zero, size: size))
            }
            owner.captured(bytes)
        }
    }
}
#endif
