import CoreImage
import SwiftUI
import UserNotifications

@main
struct SimulatorSmoke: App {
    var body: some Scene {
        WindowGroup {
            ProgressView().task {
                let result = URL.documentsDirectory.appending(path: "smoke-result")
                let message: String
                do { message = try await check() }
                catch let error as ConnectionFailure { message = error.key }
                catch { message = "failed (\((error as NSError).domain), \((error as NSError).code))" }
                try? message.write(to: result, atomically: true, encoding: .utf8)
            }
        }
    }

    private func check() async throws -> String {
        if let step = ProcessInfo.processInfo.environment["CANA_SYNC_STEP"] {
            if step == "android-backup" { return try await roundTripAndroidBackup() }
            let path = URL.documentsDirectory.appending(path: "profile")
            let sync = ServerSync(directory: path, store: KeychainStore())
            let file = URL.documentsDirectory.appending(path: "pairing")
            let link = ["pair", "journal-pair"].contains(step) ? try String(contentsOf: file, encoding: .utf8) : nil
            if link != nil { try FileManager.default.removeItem(at: file) }
            return try await sync.check(step, link: link)
        }
        let suggestedName = pairingDeviceName()
        guard (1...80).contains(suggestedName.utf16.count) else { return "invalid pairing name" }
        let store = KeychainStore()
        let marker = Data("disposable fixture".utf8)
        let archive = URL.documentsDirectory.appending(path: "fixture.cana")
        let password = "Échantillon-🌳"
        let origin = "https://example.test:8420"
        let code = String(repeating: "a", count: 43)
        let source = Sites(directory: URL.documentsDirectory.appending(path: "source"))
        if try store.exists() {
            guard let site = try await source.execute().data.first, site.name == "Étage",
                  let plant = try await source.plants(siteId: site.id).data.first, plant.stage == "growth",
                  let entry = try await source.entries(plantId: plant.id).data.first,
                  entry.note == "Observation", let id = entry.documentId,
                  PairingImage.read(try await source.fileURL(id: id)) == origin + "/#native-pairing=" + code
            else { return "missing profile or photo after update" }
            let copy = Sites(directory: URL.documentsDirectory.appending(path: "copy"))
            let totals = try await copy.verifyBackup(archive, password: password)
            guard totals.sites == 1, totals.plants == 1, totals.documents == 1,
                  !FileManager.default.fileExists(atPath: copy.directory.path)
            else { return "verification returned incorrect totals or created a profile" }
            if let error = try await copy.backup(archive, restore: true, password: password) { return error }
            guard let site = try await copy.execute().data.first, site.name == "Étage" else { return "missing local site" }
            guard let plant = try await copy.plants(siteId: site.id).data.first, plant.stage == "growth",
                  let reminder = try await copy.agenda().data.first, reminder.plantId == plant.id,
                  reminder.label == "Photo" else { return "missing local schedule" }
            let plan = ReminderPlan(upcoming: [reminder], pending: [], title: "Schedule", body: "A reminder is due.")
            guard let request = plan.requests.first, request.identifier == ReminderPlan.prefix + reminder.id,
                  let trigger = request.trigger as? UNCalendarNotificationTrigger,
                  let next = trigger.nextTriggerDate(), (0..<1).contains(next.timeIntervalSince(reminder.date))
            else { return "incorrect scheduled time" }
            let later = reminder.date.addingTimeInterval(3600)
            guard try await copy.updateReminder(id: reminder.id, label: "Moved", date: later).status == 200,
                  let moved = try await copy.agenda().data.first, moved.label == "Moved", moved.id == reminder.id
            else { return "reminder edit lost" }
            let revised = ReminderPlan(upcoming: [moved], pending: [request], title: "Schedule", body: "A reminder is due.")
            guard revised.requests.count == 1, revised.requests.first?.identifier == request.identifier,
                  let changed = revised.requests.first?.trigger as? UNCalendarNotificationTrigger,
                  let fire = changed.nextTriggerDate(), (0..<1).contains(fire.timeIntervalSince(later))
            else { return "reminder not rescheduled" }
            guard try await copy.completeReminder(id: reminder.id).status == 200,
                  try await copy.reminders(plantId: plant.id).data.isEmpty else { return "pending reminder" }
            let remaining = try await copy.upcomingReminders(after: .now)
            let changes = ReminderPlan(upcoming: remaining.data, pending: revised.requests, title: "Schedule", body: "A reminder is due.")
            guard changes.requests.isEmpty, changes.obsolete == [request.identifier] else { return "stale notification" }
            try await checkAppleReminders()
            guard try await store.load(reason: "Simulator smoke test") == marker else { return "wrong item" }
            try store.remove()
            return try store.exists() ? "item still present" : "restored"
        }

        let file = URL.temporaryDirectory.appending(path: "pairing.png")
        guard let image = SharingQR.image(origin: origin, code: code) else { return "QR generation failed" }
        try CIContext().writePNGRepresentation(of: image, to: file, format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
        guard PairingImage.read(file) == origin + "/#native-pairing=" + code else { return "QR decoding failed" }
        guard let site = try await source.execute(create: "Étage").data.first,
              let plant = try await source.createPlant(siteId: site.id, strain: "Rose", name: "").data.first,
              try await source.recordStage(plantId: plant.id, stage: "growth").status == 201,
              try await source.addEntry(plantId: plant.id, note: "Observation", photo: Data(contentsOf: file)).status == 201,
              try await source.addReminder(plantId: plant.id, label: "Photo", date: .now.addingTimeInterval(3600)).status == 201
        else { return "local records not created" }
        if let error = try await source.backup(archive, restore: false, password: password) { return error }
        try store.save(marker, biometric: false)
        return "saved"
    }
}

private extension SimulatorSmoke {
    func roundTripAndroidBackup() async throws -> String {
        let folder = URL.documentsDirectory
        let sites = Sites(directory: folder.appending(path: "imported"))
        let archive = folder.appending(path: "standalone.cana")
        let password = try String(contentsOf: folder.appending(path: "passphrase"), encoding: .utf8)
        let replacement = try String(contentsOf: folder.appending(path: "replacement"), encoding: .utf8)
        let expected = try String(contentsOf: folder.appending(path: "profile-ids"), encoding: .utf8)
        guard try await sites.backup(archive, restore: true, password: replacement) == "backupInvalid",
              try await sites.execute().data.isEmpty else { return "invalid password changed the profile" }
        if let error = try await sites.backup(archive, restore: true, password: password) { return error }
        guard let site = try await sites.execute().data.first, site.name == "Standalone",
              let plant = try await sites.plants(siteId: site.id).data.first, plant.name == "Flora", plant.strain == "Rose",
              let entry = try await sites.entries(plantId: plant.id).data.first, entry.note == "Café",
              let document = entry.documentId,
              let reminder = try await sites.reminders(plantId: plant.id).data.first,
              reminder.label == "Review", reminder.dueAt == 1_900_000_000_000,
              let item = try await sites.inventory().data.first, item.decimals == 3, item.balance == 2375,
              let movement = try await sites.movements(itemId: item.id).data.first, movement.delta == 2375
        else { return "incomplete Android profile" }
        let ids = [site.id, plant.id, entry.id, document, reminder.id, item.id, movement.id]
        guard ids.joined(separator: "\n") == expected else { return "changed record IDs" }
        let photo = try Data(contentsOf: await sites.fileURL(id: document))
        guard CIImage(data: photo) != nil else { return "unreadable Android photo" }
        let archived = try await sites.browseFolder(nil, archived: true)
        guard archived.data.count == 1, case .document(let file)? = archived.data.first, file.id == document,
              file.title == "Été 🌿", file.description == "Juillet", file.metadataVersion == 1 else {
            return "lost archived file or details from Android"
        }
        let catalog = try await sites.workspace(screen: "archivedStrains")
        guard let restore = catalog.panel?.rows.first, restore.name == plant.strain, restore.screen == "restoreStrain",
              try await sites.workspace(screen: restore.screen, id: restore.id, values: ["confirm": "true"]).status == 200
        else { return "unable to restore the strain archived on Android" }
        let edited = try await sites.updateDocumentInfo(file, title: "Été 🌿", description: "Juillet\nRevue",
                                                        folderId: nil, archived: true)
        guard edited.status == 200 else { return "unable to update archived photo details" }
        guard try await sites.recordStage(plantId: plant.id, stage: "growth").status == 201 else {
            return "unable to update restored plant"
        }
        let output = folder.appending(path: "returned.cana")
        return try await sites.backup(output, restore: false, password: replacement) ?? "ok"
    }
}
