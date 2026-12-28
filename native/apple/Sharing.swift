#if os(macOS)
import CanabicultarrEngine
import Darwin
import Foundation
import Observation

struct SharedJournal: Decodable, Sendable {
    struct Device: Decodable, Identifiable, Sendable {
        let id, label, expiresAt: String
        let plants, workspace: Bool?
        var displayName: String { "#\(id.prefix(8)) · \(label)" }
    }

    struct Note: Decodable, Identifiable, Sendable {
        let id, title, body: String
        let occurredAt: Int64
    }

    struct Resources: Decodable, Sendable {
        struct Entry: Decodable, Identifiable, Sendable {
            let id, label: String
            let shared: Bool
            let management: Bool?
        }
        let id, kind: String
        let page: Int
        let more: Bool
        let entries: [Entry]
    }

    let resources: Resources?
    let devices: [Device]
    let notes: [Note]
    let plants: Bool?
    var code: String?
}

private struct SharingReply: Decodable {
    let data: SharedJournal?
    let error: String?
}

extension Sites {
    private func host(_ site: Site, local: Bool, input: String) throws -> Data {
        guard let bytes = cana_v1_host(directory.path, site.id, local ? 1 : 0, input) else {
            throw ConnectionFailure("storageUnavailable")
        }
        let count = strlen(bytes)
        defer {
            memset(bytes, 0, count)
            cana_v1_free(bytes)
        }
        return Data(bytes: bytes, count: count)
    }

    func manage(_ site: Site, _ operation: String, _ body: [String: String] = [:]) throws -> SharedJournal {
        let data = try JSONSerialization.data(withJSONObject: ["operation": operation, "body": body])
        let result = try host(site, local: true, input: String(decoding: data, as: UTF8.self))
        let reply = try JSONDecoder().decode(SharingReply.self, from: result)
        guard let journal = reply.data else { throw ConnectionFailure(reply.error ?? "storageUnavailable") }
        return journal
    }

    func mobile(_ site: Site, request: String) throws -> Data {
        try host(site, local: false, input: request)
    }
}

// One worker owns the lock and pipes. Only the Sites actor opens the profile.
private final class SharingGateway: Sendable {
    let site: Site
    let origin: String
    let certificate: URL
    private let owner: FileHandle
    private let process = Process()
    private let exited = DispatchSemaphore(value: 0)
    private let input = Pipe()
    private let output = Pipe()

    static func addresses(_ executable: URL) throws -> [String] {
        let child = Process()
        let pipe = Pipe()
        child.executableURL = executable
        child.arguments = ["addresses"]
        child.standardOutput = pipe
        child.standardError = FileHandle.nullDevice
        try child.run()
        let data = try pipe.fileHandleForReading.readToEnd() ?? Data()
        child.waitUntilExit()
        guard child.terminationStatus == 0 else { throw ConnectionFailure("sharingFailed") }
        return try JSONDecoder().decode([String].self, from: data)
    }

    init(executable: URL, root: URL, site: Site, address: String, port: Int) throws {
        guard (1024...65535).contains(port), try Self.addresses(executable).contains(address) else {
            throw ConnectionFailure("sharingInvalid")
        }
        let network = root.appending(path: "network")
        try FileManager.default.createDirectory(at: network, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
        let fd = open(root.appending(path: "network.lock").path,
                      O_CREAT | O_EXLOCK | O_RDWR | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { throw ConnectionFailure(errno == EWOULDBLOCK ? "sharingOwned" : "storageUnavailable") }
        owner = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        self.site = site
        let endpoint = "\(address):\(port)"
        origin = "https://" + endpoint
        let directory = network.appending(path: address)
        certificate = directory.appending(path: "trust.cer")
        process.executableURL = executable
        process.arguments = ["profile", endpoint, directory.path]
        process.standardInput = input
        process.standardOutput = output
    }

    func start() throws {
        let errors = Pipe()
        process.standardError = errors
        guard fcntl(input.fileHandleForWriting.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else {
            throw ConnectionFailure("sharingFailed")
        }
        // Keep ownership until the helper has actually released its HTTPS listener.
        process.terminationHandler = { [owner, exited] _ in
            try? owner.close()
            exited.signal()
        }
        try process.run()
        let reader = output.fileHandleForReading
        var fd = pollfd(fd: reader.fileDescriptor, events: Int16(POLLIN), revents: 0)
        guard poll(&fd, 1, 15_000) > 0 else { throw ConnectionFailure("sharingFailed") }
        guard try reader.read(upToCount: 6) == Data("READY\n".utf8) else {
            let failure = try errors.fileHandleForReading.readToEnd() ?? Data()
            switch String(decoding: failure, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines) {
            case "listenFailed": throw ConnectionFailure("sharingPortBusy")
            case "certificateFailed": throw ConnectionFailure("sharingCertificateError")
            default: throw ConnectionFailure("sharingFailed")
            }
        }
    }

    func serve(_ sites: Sites) async throws {
        // The helper uses LF as a frame delimiter. AsyncBytes.lines also splits
        // on Unicode separators that are valid text inside JSON strings.
        var frame = Data()
        for try await byte in output.fileHandleForReading.bytes {
            if byte != 10 {
                guard frame.count < 65536 else { throw ConnectionFailure("sharingFailed") }
                frame.append(byte)
                continue
            }
            try Task.checkCancellation()
            guard let request = String(data: frame, encoding: .utf8) else { throw ConnectionFailure("sharingFailed") }
            frame.removeAll(keepingCapacity: true)
            var reply = try await sites.mobile(site, request: request)
            try Task.checkCancellation()
            reply.append(10)
            try input.fileHandleForWriting.write(contentsOf: reply)
        }
    }

    func stop() {
        guard process.isRunning else { return }
        // EOF asks the helper to close its listener and existing connections.
        try? input.fileHandleForWriting.close()
        if exited.wait(timeout: .now() + .milliseconds(500)) == .timedOut && process.isRunning {
            process.terminate()
            _ = exited.wait(timeout: .now() + .milliseconds(500))
        }
    }

    deinit { stop() }
}

@MainActor @Observable
final class SiteSharing {
    private let executable: URL
    private var gateway: SharingGateway?
    private var worker: Task<Void, Never>?
    private var generation = 0
    var site: Site? { gateway?.site }
    var origin: String? { gateway?.origin }
    var certificate: URL? { gateway?.certificate }
    private(set) var failed = false

    init(executable: URL = Bundle.main.executableURL!.deletingLastPathComponent().appending(path: "desktop-lan")) {
        self.executable = executable
    }

    func addresses() async throws -> [String] {
        try await Task.detached { [executable] in try SharingGateway.addresses(executable) }.value
    }

    func start(sites: Sites, site: Site, address: String, port: Int) async throws {
        guard gateway == nil else { throw ConnectionFailure("sharingOwned") }
        let current = generation
        let child = try await Task.detached { [executable] in
            let child = try SharingGateway(executable: executable, root: sites.directory, site: site,
                                           address: address, port: port)
            _ = try await sites.manage(site, "cancel")
            try child.start()
            return child
        }.value
        guard generation == current, !Task.isCancelled else { child.stop(); return }
        failed = false
        gateway = child
        worker = Task { [weak self] in
            // Either EOF or a pipe error means sharing stopped unless we requested it.
            do { try await child.serve(sites) } catch { if Task.isCancelled { return } }
            if let self, self.gateway === child {
                self.stop()
                self.failed = true
            }
        }
    }

    func stop() {
        generation += 1
        worker?.cancel()
        worker = nil
        gateway?.stop()
        gateway = nil
    }
}
#endif
