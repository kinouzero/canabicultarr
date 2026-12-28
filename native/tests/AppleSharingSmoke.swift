import Foundation

enum AppleSharingSmoke {
    // Use this same executable as the helper so the test never opens a listener on the build machine.
    static func handleGatewayCommand() throws -> Bool {
        let arguments = CommandLine.arguments
        switch arguments.dropFirst().first {
        case "addresses":
            FileHandle.standardOutput.write(Data("[\"192.168.10.2\"]\n".utf8))
        case "profile" where arguments.count == 4:
            if arguments[2].hasSuffix(":8123") {
                FileHandle.standardError.write(Data("listenFailed\n".utf8))
                return true
            }
            FileHandle.standardOutput.write(Data("READY\n{\"operation\":\"invite\"}\n".utf8))
            guard let reply = readLine(), try status(Data(reply.utf8)) == 401 else { return true }
            let directory = URL(fileURLWithPath: arguments[3])
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try Data().write(to: directory.appending(path: "request-checked"))
            while readLine() != nil {}
            // Leave a window where the port would still belong to the previous helper.
            Thread.sleep(forTimeInterval: 0.05)
            try Data().write(to: directory.appending(path: "helper-stopped"))
        default: return false
        }
        return true
    }

    // The test driver owns the temporary profile. Replies, including one-time
    // pairing links, go only to its private pipe.
    @MainActor
    static func servePhones() async throws {
        let arguments = CommandLine.arguments
        guard arguments.count == 4, let port = Int(arguments[3]), isatty(STDOUT_FILENO) == 0 else {
            throw ConnectionFailure("invalidArguments")
        }
        let root = URL(fileURLWithPath: arguments[2], isDirectory: true)
        let sites = Sites(directory: root.appending(path: "profile"))
        let host = SiteSharing(executable: root.appending(path: "desktop-lan-test"))
        defer { host.stop() }
        if try await sites.execute().data.isEmpty {
            _ = try await sites.execute(create: "Private")
            _ = try await sites.execute(create: "Remote")
        }
        guard let site = try await sites.execute().data.first(where: { $0.name == "Remote" }) else {
            throw ConnectionFailure("missingSite")
        }
        try await host.start(sites: sites, site: site, address: "127.0.0.1", port: port)
        func reply(_ text: String) throws {
            try FileHandle.standardOutput.write(contentsOf: Data((text + "\n").utf8))
        }
        // Foundation serializes FileHandle.AsyncBytes reads across pipes. Do not
        // block the actual sharing gateway while waiting for the test driver.
        func nextCommand() async -> String? {
            await withCheckedContinuation { continuation in
                DispatchQueue.global().async { continuation.resume(returning: readLine()) }
            }
        }
        try reply("ready")
        while let command = await nextCommand() {
            switch command {
            case "seedPlants":
                guard let other = try await sites.execute().data.first(where: { $0.name == "Private" }) else {
                    throw ConnectionFailure("missingSite")
                }
                _ = try await sites.createPlant(siteId: other.id, strain: "Hidden", name: "Other site")
                let created = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Flora")
                let photo = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")!
                _ = try await sites.addEntry(plantId: created.data[0].id, note: "Private details", photo: photo)
                let item = try await sites.createItem(name: "Clay", unit: "kg", decimals: 2).data[0]
                _ = try await sites.recordMovement(itemId: item.id, kind: "receipt", quantity: "3.75")
                let file = root.appending(path: "Report.pdf")
                try (Data("%PDF-".utf8) + Data(repeating: 65, count: 2 * 1024 * 1024 - 5)).write(to: file)
                try await sites.importSharedDocument(file)
            case "sharePlants", "hidePlants", "sharePlantsApple", "hidePlantsApple",
                 "shareWorkspace", "hideWorkspace", "shareWorkspaceApple", "hideWorkspaceApple",
                 "grant", "remove", "grantApple", "removeApple",
                 "grantHistory", "enableStock", "disableStock", "removeStock", "grantStock", "removeStockApple", "grantStockApple":
                let change = command.hasPrefix("grant") ? "grant" : "remove"
                let labels = command.hasSuffix("Apple") ? ["iPhone"] : ["Viewer", "Android"]
                let list = try await sites.manage(site, "view")
                guard let device = list.devices.first(where: { labels.contains($0.label) }) else {
                    throw ConnectionFailure("missingDevice")
                }
                if command.contains("Plants") || command.contains("Workspace") {
                    let workspace = command.contains("Workspace")
                    let action = command.replacingOccurrences(of: "Apple", with: "")
                    let result = try await sites.manage(site, action, ["id": device.id])
                    guard let updated = result.devices.first(where: { $0.id == device.id }),
                          ((workspace ? updated.workspace : updated.plants) == true) == command.hasPrefix("share") else {
                        throw ConnectionFailure("wrongDeviceAccess")
                    }
                    try reply("ok")
                    continue
                }
                let kinds = command == "grantHistory" ? ["plants"] : (command.contains("Stock") ? ["stock"] : ["stock", "files"])
                for kind in kinds {
                    var fields = ["id": device.id, "kind": kind]
                    let page = try await sites.manage(site, "resources", fields).resources
                    if command == "enableStock" || command == "disableStock" {
                        let enable = command == "enableStock"
                        guard let row = page?.entries.first, row.management == !enable else {
                            throw ConnectionFailure("unexpectedResources")
                        }
                        fields[enable ? "enable" : "disable"] = row.id
                        let result = try await sites.manage(site, "resources", fields).resources
                        guard result?.entries.first?.management == enable else { throw ConnectionFailure("unchangedResource") }
                        continue
                    }
                    guard let row = page?.entries.first, page?.entries.count == 1, row.shared == (change == "remove")
                    else { throw ConnectionFailure("unexpectedResources") }
                    fields[change] = row.id
                    let result = try await sites.manage(site, "resources", fields).resources
                    guard result?.entries.first?.shared == (change == "grant") else {
                        throw ConnectionFailure("unchangedResource")
                    }
                }
            case "invite", "invitePlants":
                let invite = try await sites.manage(site, command)
                guard (invite.plants == true) == (command == "invitePlants"),
                      let code = invite.code, let origin = host.origin else {
                    throw ConnectionFailure("missingInvite")
                }
                try reply(origin + "/#native-pairing=" + code)
                continue
            case "write", "writeSingle":
                let result = try await sites.manage(site, "write", [
                    "operationId": UUID().uuidString.lowercased(), "title": "Computer", "body": "Café"
                ])
                guard result.devices.count == (command == "writeSingle" ? 1 : 2), result.notes.count == 1 else {
                    throw ConnectionFailure("missingDevices")
                }
            case "revoke", "revokeSingle":
                let journal = try await sites.manage(site, "view")
                guard let phone = journal.devices.first(where: { $0.label == "iPhone" }) else {
                    throw ConnectionFailure("missingPhone")
                }
                let result = try await sites.manage(site, "revoke", ["id": phone.id])
                let remaining = command == "revokeSingle" ? [] : ["Android"]
                guard result.devices.map(\.label) == remaining else { throw ConnectionFailure("wrongDevice") }
            case "verify", "verifySingle":
                let journal = try await sites.manage(site, "view")
                let expected = command == "verifySingle" ? ["Computer", "iPhone"] : ["Android", "Computer", "iPhone"]
                guard journal.devices.isEmpty, journal.notes.map(\.title).sorted() == expected
                else { throw ConnectionFailure("unexpectedJournal") }
            default:
                throw ConnectionFailure("invalidCommand")
            }
            try reply("ok")
        }
    }

    private static func status(_ data: Data) throws -> Int {
        struct Reply: Decodable { let status: Int }
        return try JSONDecoder().decode(Reply.self, from: data).status
    }

    @MainActor
    static func run(sites: Sites, site: Site) async throws {
        let executable = URL(fileURLWithPath: CommandLine.arguments[0]).standardizedFileURL
        let host = SiteSharing(executable: executable)
        defer { host.stop() }
        let addresses = try await host.addresses()
        precondition(addresses == ["192.168.10.2"])
        let address = addresses[0]
        do {
            try await host.start(sites: sites, site: site, address: address, port: 8123)
            preconditionFailure("Accepted occupied port")
        } catch let failure as ConnectionFailure { precondition(failure.key == "sharingPortBusy") }
        try await host.start(sites: sites, site: site, address: address, port: 8420)
        precondition(host.origin == "https://192.168.10.2:8420" && host.site?.id == site.id)
        let signal = host.certificate!.deletingLastPathComponent().appending(path: "request-checked")
        for _ in 0..<100 {
            if FileManager.default.fileExists(atPath: signal.path) { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        precondition(FileManager.default.fileExists(atPath: signal.path), "Remote request was not handled safely")
        let second = SiteSharing(executable: executable)
        defer { second.stop() }
        do {
            try await second.start(sites: sites, site: site, address: address, port: 8420)
            preconditionFailure("A second helper opened this profile")
        } catch let failure as ConnectionFailure { precondition(failure.key == "sharingOwned") }

        let invite = try await sites.manage(site, "invite")
        let request = try JSONSerialization.data(withJSONObject: [
            "operation": "redeem", "body": ["code": invite.code!, "label": "Téléphone"]
        ])
        let mobile = String(decoding: request, as: UTF8.self)
        let accepted = try await status(sites.mobile(site, request: mobile))
        let reused = try await status(sites.mobile(site, request: mobile))
        precondition(accepted == 201 && reused == 422)
        let journal = try await sites.manage(site, "write", [
            "operationId": UUID().uuidString.lowercased(), "title": "Check", "body": "Café"
        ])
        precondition(journal.notes.first?.body == "Café" && journal.devices.first?.label == "Téléphone")
        let original = journal.devices[0]
        do {
            _ = try await sites.manage(site, "shareWorkspace", ["id": original.id])
            preconditionFailure("Guest editing was granted without plant access")
        } catch let failure as ConnectionFailure { precondition(failure.key == "accessDenied") }
        let plants = try await sites.manage(site, "sharePlants", ["id": original.id])
        precondition(plants.devices.first?.plants == true && plants.devices.first?.workspace != true)
        let granted = try await sites.manage(site, "shareWorkspace", ["id": original.id])
        precondition(granted.devices.first?.workspace == true)
        let renamed = try await sites.manage(site, "renameDevice", ["id": original.id, "label": "Téléphone 2"])
        precondition(renamed.devices.first?.workspace == true)
        precondition(renamed.devices.first?.displayName == "#\(original.id.prefix(8)) · Téléphone 2")
        let hidden = try await sites.manage(site, "hideWorkspace", ["id": original.id])
        precondition(hidden.devices.first?.workspace != true && hidden.devices.first?.plants == true)
        _ = try await sites.manage(site, "shareWorkspace", ["id": original.id])
        let removed = try await sites.manage(site, "hidePlants", ["id": original.id])
        precondition(removed.devices.count == 1 && removed.devices[0].workspace != true && removed.devices[0].plants != true)
        let revoked = try await sites.manage(site, "revoke", ["id": original.id])
        precondition(revoked.devices.isEmpty && revoked.notes.count == 1)
        host.stop()
        precondition(host.site == nil && host.origin == nil)
        let stopped = signal.deletingLastPathComponent().appending(path: "helper-stopped")
        precondition(FileManager.default.fileExists(atPath: stopped.path), "Sharing returned before the helper stopped")
        try await second.start(sites: sites, site: site, address: address, port: 8420)
        print("Swift passed: helper pipes, occupied port, single owner, one-use pairing, journal, revocation and restart")
    }
}
