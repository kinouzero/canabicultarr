import CoreImage
import Foundation
import Observation

private final class FixtureStore: SessionStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    private let reject: Bool

    init(reject: Bool = false) { self.reject = reject }
    func exists() -> Bool { lock.withLock { data != nil } }
    func save(_ credential: Data, biometric: Bool) throws {
        if reject { throw ConnectionFailure("keychainError") }
        lock.withLock { data = credential }
    }
    func load(reason: String) async throws -> Data {
        guard let data = lock.withLock({ self.data }) else { throw ConnectionFailure("unlockFailed") }
        return data
    }
    func remove() { lock.withLock { data = nil } }
}

enum AppleConnectionSmoke {
    private static func checkLanguage() {
        let key = "testLanguage." + UUID().uuidString
        let changed = key + ".changed"
        defer {
            UserDefaults.standard.removeObject(forKey: key)
            UserDefaults.standard.removeObject(forKey: changed)
        }
        let preference = LanguagePreference(key: key)
        precondition(preference.selection == .system)
        let systemLanguages = Locale.preferredLanguages
        let initial = withObservationTracking {
            preference.selection.code
        } onChange: {
            UserDefaults.standard.set(true, forKey: changed)
        }
        preference.selection = .fr
        precondition(UserDefaults.standard.bool(forKey: changed))
        let reopened = LanguagePreference(key: key)
        precondition(reopened.selection.code == "fr" && reopened.selection.locale.decimalSeparator == ",")
        reopened.selection = .en
        precondition(preference.selection.code == "en" && preference.selection.locale.decimalSeparator == ".")
        reopened.selection = .system
        precondition(preference.selection.code == initial && Locale.preferredLanguages == systemLanguages)
        UserDefaults.standard.set("unknown", forKey: key)
        precondition(preference.selection == .system)
    }

    private static func checkPalette() {
        let defaults = CustomPalette()
        precondition(defaults.rawValue == "#607B45,#F6F8F3,#FFFFFF,#9BBF7F,#111812,#1B241D")
        var draft = defaults
        for invalid in ["", "#abc", "#00000G", "#FFABCDEF", "+00000"] {
            draft.light.accent = invalid
            precondition(draft.light.issue(dark: false) == "paletteInvalid")
            precondition(CustomPalette(rawValue: draft.rawValue) == nil)
        }
        draft.light = PaletteSwatches(accent: "ffffff", canvas: "#D2D2D2", surface: "#FFFFFF")
        draft.dark = PaletteSwatches(accent: "#000000", canvas: "#111812", surface: "#505050")
        precondition(draft.light.issue(dark: false) == "paletteContrast")
        precondition(draft.dark.issue(dark: true) == "paletteContrast")
        draft.light.canvas = "#D3D3D3"
        draft.dark.surface = "#4F4F4F"
        guard let reopened = CustomPalette(rawValue: draft.rawValue) else { preconditionFailure("Valid colors") }
        precondition(reopened.light.accent == "#FFFFFF" && reopened.dark.accent == "#000000")
        for dark in [false, true] {
            let mode = dark ? reopened.dark : reopened.light
            guard let colors = mode.resolved(dark: dark) else { preconditionFailure("Valid contrast") }
            precondition(colors.accent.contrast(with: colors.canvas) >= 4.5)
            precondition(colors.accent.contrast(with: colors.surface) >= 4.5)
            precondition(colors.accent.contrast(with: colors.surface.blended(with: colors.accent, amount: 0.12)) >= 4.5)
            precondition(colors.accent.hex != mode.accent)
        }
        precondition(CustomPalette(rawValue: defaults.rawValue) == defaults)
        precondition(CustomPalette(rawValue: defaults.rawValue + ",#FFFFFF") == nil)
    }

    private static func checkUpdates() async {
        let available = await NativeUpdate.check(installed: "0.2.0") { installed in
            precondition(!Thread.isMainThread && installed == "0.2.0")
            return Data(#"{"status":"serverAboutAvailable","latest":"0.3.0"}"#.utf8)
        }
        precondition(available.status == .available && available.latest == "0.3.0")
        let limited = await NativeUpdate.check(installed: "0.2.0") { _ in
            Data(#"{"status":"serverAboutLimited"}"#.utf8)
        }
        precondition(limited.status == .limited && limited.latest == nil)
        let missing = await NativeUpdate.check(installed: "") { _ in preconditionFailure("Missing version") }
        precondition(missing.status == .unknown)
        for response: String? in [nil, "invalid", #"{"status":"untrusted"}"#] {
            let failed = await NativeUpdate.check(installed: "0.2.0") { _ in response.map { Data($0.utf8) } }
            precondition(failed.status == .unavailable && failed.latest == nil)
        }
    }

    static func run(in directory: URL) async throws {
        checkLanguage()
        checkPalette()
        await checkUpdates()
        let suggestedName = await pairingDeviceName()
        precondition((1...80).contains(suggestedName.utf16.count))
        let local = directory.appending(path: "profile.sqlite")
        let before = try Data(contentsOf: local)
        let bridge = ConnectionBridge(directory: directory)
        let address = "https://server.example.test:8443"
        let link = address + "/#native-pairing=" + String(repeating: "a", count: 43)
        let file = "/files/document/abcdef01-1111-2222-3333-444444444444"
        precondition(workspaceURL(origin: address, path: file)?.absoluteString == address + file)
        precondition(workspaceURL(origin: address, path: file + "/more") == nil)
        let path = "/account/security"
        precondition(workspaceURL(origin: address + "/", path: path)?.absoluteString == address + path)
        for invalid in ["", "/", "//host", "/admin/../path", "/path?test", "/path#test",
                        "/one/%2f", "/Path", "/path/", "/path\n", "/profilé"] {
            precondition(workspaceURL(origin: address, path: invalid) == nil)
        }
        for invalid in [link, address + path, "http://host", "https://user:pass@host", "https://host:65536"] {
            precondition(workspaceURL(origin: invalid, path: path) == nil)
        }
        let store = FixtureStore()
        let account = ServerAccount(store: store, call: bridge.call)
        let url = directory.appending(path: "pairing.png")
        let image = SharingQR.image(origin: address, code: String(repeating: "a", count: 43))!
        let context = CIContext()
        let rgb = CGColorSpaceCreateDeviceRGB()
        try context.writePNGRepresentation(of: image, to: url, format: .RGBA8, colorSpace: rgb)
        let code = PairingImage.read(url)
        precondition(code == link && PairingImage.read(local) == nil)
        let second = SharingQR.image(origin: address, code: String(repeating: "b", count: 43))!
        let combined = second.transformed(by: CGAffineTransform(translationX: image.extent.width, y: 0))
            .composited(over: image)
        let ambiguous = directory.appending(path: "two-codes.png")
        try context.writePNGRepresentation(of: combined, to: ambiguous, format: .RGBA8, colorSpace: rgb)
        precondition(PairingImage.read(ambiguous) == nil, "A QR image must identify exactly one invitation")
        let resolved = try await account.resolve(link, pairing: true)
        precondition(resolved == address)
        for invalid in [link.replacingOccurrences(of: "native-", with: "mobile-"), "http://host", address + "/path"] {
            do {
                _ = try await account.resolve(invalid, pairing: invalid.contains("pairing"))
                preconditionFailure("Accepted an invalid destination")
            } catch let error as ConnectionFailure { precondition(error.key == "invalidLink") }
        }
        let expired = """
        {"origin":"\(address)","installationId":"\(UUID())","accountId":"\(UUID())","deviceId":"\(UUID())",
         "expiresAt":"2020-01-01T00:00:00Z","token":"\(String(repeating: "a", count: 64))"}
        """
        try store.save(Data(expired.utf8), biometric: false)
        let state = try await account.unlock(reason: "test")
        precondition(state.sites.isEmpty && state.error == "sessionExpired" && state.pending == 0)
        await account.lock()
        do {
            _ = try await account.refresh()
            preconditionFailure("Locked profile returned data")
        } catch let error as ConnectionFailure { precondition(error.key == "unlockFailed") }
        _ = try await account.unlock(reason: "test")
        try await account.disconnect(localOnly: false, confirmPending: false)
        try await checkConnectedWorkspace()
        try checkSelectionDraft()
        try checkStrainBatch()
        try checkServerConfirmation()
        try checkConnectedNavigation()
        checkEquipmentSelection()
        try checkReturnAfterSave()
        let after = try Data(contentsOf: local)
        precondition(!store.exists() && before == after)

        let receipt = FixtureStore()
        let rejected = ServerAccount(store: FixtureStore(reject: true)) { command in
            if command.operation == "connect" {
                precondition(command.link == link && command.email == nil && command.password == nil)
                return ConnectionReply(session: "disposable")
            }
            precondition(command.operation == "revokeUnstored" && command.session == "disposable")
            try receipt.save(Data(), biometric: false)
            return ConnectionReply()
        }
        do {
            _ = try await rejected.connect(input: link, pairing: true, email: "", password: "", label: "Mac", biometric: false)
            preconditionFailure("Unexpected keychain write")
        } catch let error as ConnectionFailure { precondition(error.key == "keychainError" && receipt.exists()) }
        print("Swift passed: QR image, origin check, expiration, lock, profile isolation, connected workspace, sign-out and failed-save revocation")
    }

    private static func checkReturnAfterSave() throws {
        func destination(_ screens: String..., archived: Bool = false) -> String {
            let path = screens.map { WorkspaceRoute(screen: $0, id: "") }
            let count = path.last!.levelsToClose(in: path, root: "serverHome", archived: archived)
            return path.dropLast(count).last?.screen ?? "serverHome"
        }
        precondition(destination("serverFile", "serverFileDestinations", "serverFileDestinations", "serverMoveFile") == "serverFile")
        precondition(destination("serverFile", "serverFileDestinations", "serverAddFolder") == "serverFileDestinations")
        precondition(destination("serverPlant", "serverPlantPlaces", "serverMovePlant") == "serverPlant")
        precondition(destination("serverPlant", "serverPlantStrains", "serverChangeStrain") == "serverPlant")
        precondition(destination("serverDeviceLocations", "serverChooseDeviceLocation", "serverAttachLocation") == "serverDeviceLocations")
        precondition(destination("serverPlantDevices", "serverChoosePlantDevice", "serverAttachPlantDevice") == "serverPlantDevices")
        precondition(destination("serverPlantChannels", "serverChoosePlantChannel", "serverEditPlantChannel") == "serverPlantChannels")
        precondition(destination("serverDevice", "serverDeviceLocations", "serverDetachLocation") == "serverDeviceLocations")
        precondition(destination("serverPlant", "serverPlantDevices", "serverDetachPlantDevice") == "serverPlantDevices")
        precondition(destination("serverPlant", "serverPlantChannels", "serverResetPlantChannels") == "serverPlantChannels")
        precondition(destination("serverPlant", "serverPlantChannels", "serverHidePlantChannels") == "serverPlantChannels")
        precondition(destination("serverStrain", "serverSeedStocks", "serverLinkSeedStock") == "serverStrain")
        precondition(destination("serverStrains", "serverStrain", "serverUnlinkSeedStock") == "serverStrain")
        precondition(destination("serverStrain", "serverStrainPhotos", "serverStrainImages",
                                 "serverLinkStrainImage") == "serverStrainPhotos")
        precondition(destination("serverStrainPhotos", "serverUploadImage") == "serverStrainPhotos")
        precondition(destination("serverStrainPhotos", "serverStrainImages", "serverUploadImage") == "serverStrainPhotos")
        for gallery in ["serverPlantPhotos", "serverLocationPhotos"] {
            precondition(destination(gallery, "serverUploadImage") == gallery)
            precondition(destination(gallery, "serverRecordImages", "serverUploadImage") == gallery)
            precondition(destination(gallery, "serverRecordImages", "serverLinkRecordImage") == gallery)
        }
        for action in ["serverAddThreshold", "serverAddMissing"] {
            precondition(destination("serverRules", "serverChooseRuleChannel", "serverNewRule", action) == "serverRules")
            precondition(destination("serverChannel", "serverRules", "serverNewRule", action) == "serverRules")
            precondition(destination("serverChannel", "serverNewRule", action) == "serverNewRule")
        }
        precondition(destination("serverStrains", "serverAddStrain") == "serverStrains")
        precondition(destination("serverRooms", "serverAddRoom") == "serverRooms")
        precondition(destination("guestPoints", "guestRestore", "guestRemovePoint") == "guestPoints")
        precondition(destination("guestPlants", "guestPlant", "guestRemovePlant") == "guestPlants")
        precondition(destination("guestContributions", "guestEditStrain", "guestArchiveStrain") == "guestContributions")
        precondition(destination("serverPlant", "serverTemplatePicker", "serverPlantActions", "serverMaintainPlant") == "serverPlant")
        precondition(destination("serverStagePeriods", "serverPeriodProducts", "serverRemovePeriod") == "serverStagePeriods")
        precondition(destination("serverFolders", "serverFolders", "serverDeleteFolder") == "serverFolders")
        precondition(destination("serverFolders", "serverFolderPicker", "serverFolderPicker", "serverMoveFolder") == "serverFolders")
        precondition(destination("serverPlantReminders", "serverReminder", "serverRemoveReminder") == "serverPlantReminders")
        for host in ["server", "guest"] {
            for action in ["Merge", "Retry", "Discard"] {
                let queue = host + "OfflineQueue"
                precondition(destination(queue, host + "OfflineChange", host + "Offline" + action) == queue)
            }
        }
        let path = """
        {"title":"stageActions","subject":"Sample","action":"applyStagePath","searchable":false,
         "canExport":false,"stageIcons":{},"fields":[],"rows":[
          {"label":"nextStageTarget","badge":"archived","name":"","screen":"","id":"","detail":"","warning":false}]}
        """
        let panel = try JSONDecoder().decode(WorkspacePanel.self, from: Data(path.utf8))
        let archived = panel.archivesPlant(screen: "guestApplyPath", values: [:])
        precondition(destination("guestPlants", "guestPlant", "guestTransition", "guestApplyPath",
                                 archived: archived) == "guestPlants")
        precondition(destination("guestReminders", "guestPlant", "guestTransition", "guestApplyPath") == "guestPlant")
        let direct = panel.archivesPlant(screen: "guestTransition", values: ["stage": "archived"])
        precondition(destination("guestReminders", "guestPlant", "guestTransition", archived: direct) == "guestReminders")
        precondition(!panel.archivesPlant(screen: "guestTransition", values: ["stage": "growth"]))
        precondition(destination("guestPlants", "guestBatch", "guestTransition", archived: true) == "guestBatch")
        for group in ["guestStagePlants", "guestStrainPlants"] {
            let target = destination(group, "guestPlant", "guestTransition", archived: true)
            let route = WorkspaceRoute(screen: target, id: "group")
            precondition(route.shouldLeaveMissingGroup("notFound"))
            precondition(!route.shouldLeaveMissingGroup(nil) && !route.shouldLeaveMissingGroup("serverUnavailable"))
        }
        precondition(!WorkspaceRoute(screen: "guestPlants", id: "").shouldLeaveMissingGroup("notFound"))
    }

    private static func checkServerConfirmation() throws {
        let form = """
        {"title":"serverMoveFile","subject":"Sample","action":"serverMoveFile","searchable":false,
         "canExport":false,"stageIcons":{},"rows":[],"fields":[{"key":"confirm","label":"serverConfirm",
          "subject":"","kind":"toggle","value":"false","options":[],"required":false}]}
        """
        for screen in ["serverMoveFile", "guestEditPlant"] {
            let fixture = form.replacingOccurrences(of: "serverMoveFile", with: screen)
            let panel = try JSONDecoder().decode(WorkspacePanel.self, from: Data(fixture.utf8))
            precondition(!panel.selectionReady([:]))
            precondition(panel.selectionReady(["confirm": "true"]))
            precondition(!panel.selectionReady(["confirm": "false"]))
            let review = fixture.replacingOccurrences(of: "\"confirm\"", with: "\"review_current\"")
            let merge = try JSONDecoder().decode(WorkspacePanel.self, from: Data(review.utf8))
            precondition(!merge.selectionReady(["review_previous": "true"]))
            precondition(merge.selectionReady(["review_current": "true"]))
        }
    }

    private static func checkConnectedNavigation() throws {
        func panel(_ links: [(String, String)], title: String = "serverHome") throws -> WorkspacePanel {
            let rows: [[String: Any]] = links.map { screen, id in
                ["screen": screen, "id": id, "label": screen, "name": "North",
                 "badge": "", "warning": false, "detail": ""]
            }
            let payload: [String: Any] = ["rows": rows, "fields": [], "stageIcons": [:], "subject": "",
                                          "title": title, "action": "", "searchable": false, "canExport": false]
            return try JSONDecoder().decode(WorkspacePanel.self, from: JSONSerialization.data(withJSONObject: payload))
        }

        let inventory = try panel([("serverInventoryAnalysis", "30"), ("serverItems", "")], title: "serverInventory")
        precondition(inventory.directoryTabs.map(\.screen) == ["serverItems", "serverInventoryAnalysis"])
        precondition(inventory.directoryTabs.last?.id == "30")
        let settings = try panel([("serverUsers", ""), ("serverInstance", "12")], title: "serverSettings")
        precondition(settings.directoryTabs.first?.route == WorkspaceRoute(screen: "serverInstance", id: "12"))
        let extra = try panel([("serverItems", ""), ("unknown", "")], title: "serverInventory")
        precondition(extra.directoryTabs.isEmpty)
        let monitoring = try panel([("serverAlerts", ""), ("serverRules", ""), ("serverHardware", "")], title: "serverMonitoring")
        precondition(monitoring.menuShortcuts.map(\.screen) == ["serverHardware", "serverAlerts"])
        let sources = try panel([("serverSources", "mqtt"), ("serverConnections", "")], title: "serverIntegrations")
        precondition(sources.menuShortcuts.map(\.id) == ["mqtt"])
        let batch = Data(#"{"screen":"serverPlant","id":"11aa22bb-0000-4000-8000-000000000001","label":"","name":"Trial · #11aa22bb","badge":"","warning":false,"detail":"West · 00000001"}"#.utf8)
        let duplicate = try JSONDecoder().decode(WorkspaceRow.self, from: batch)
        precondition(duplicate.distinguishingSuffix == "…00000001")
        let limited = try panel([("serverPlantList", ""), ("serverAccount", ""), ("serverOfflineQueue", ""), ("", "")])
        precondition(limited.link("serverDashboard") == nil && limited.homeSections.count == 3)
        precondition(limited.homeSections[.culture]?.map(\.screen) == ["serverPlantList"])
        precondition(limited.homeSections[.offline]?.first?.screen == "serverOfflineQueue")
        precondition(limited.homeSections[.administration] == nil)
        let home = try panel([("serverDashboard", ""), ("serverInventory", ""), ("serverMonitoring", "")])
        precondition(home.homeSections.count == 2 && home.homeSections[.other] == nil)
        let guest = try panel([("guestPlants", ""), ("guestJournalPeriods", ""), ("guestStock", "")])
        precondition(guest.homeSections[.culture]?.first?.screen == "guestPlants")
        precondition(guest.homeSections[.monitoring]?.first?.screen == "guestJournalPeriods")
        precondition(guest.homeSections[.administration]?.first?.screen == "guestStock")

        let partial = try panel([("serverPlants", "site:a"), ("serverLocation", "site:b")])
        let reader = try panel([("serverPlantList", "site:a"), ("serverLocation", "site:a")])
        let writer = try panel([("serverPlants", "site:a"), ("serverLocation", "site:a")])
        precondition(partial.dashboardCreation == nil && reader.dashboardCreation == nil)
        precondition(writer.dashboardCreation == WorkspaceRoute(screen: "serverChooseStrain", id: "site:a"))

        let record = try panel([("serverPlantActions", "plant"), ("serverPlantHistory", "plant"),
                                ("serverDeletePlant", "plant:2"), ("serverArchiveStrain", "strain:3"),
                                ("serverStrainDurations", "strain")])
        let groups = Dictionary(grouping: record.rows, by: RecordGroup.group)
        precondition(groups[.actions]?.map(\.screen) == ["serverPlantActions"])
        precondition(groups[.activity]?.map(\.screen) == ["serverPlantHistory", "serverStrainDurations"])
        precondition(groups[.management]?.map(\.screen) == ["serverDeletePlant", "serverArchiveStrain"])

        // Identical place names, mixed rows and back-links must not alter the tree.
        let places = try panel([("serverDashboardGroup", "site:a"), ("serverDashboardGroup", "site:b"),
                                ("serverDashboardGroup", "room:a"), ("serverDashboardGroup", "zone:a"),
                                ("serverLocationChannels", "room:a")])
        precondition(places.dashboardPlaces(parent: "").map(\.id) == ["site:a", "site:b"])
        precondition(places.dashboardPlaces(parent: "site:a").map(\.id) == ["room:a"])
        precondition(places.dashboardPlaces(parent: "room:a").map(\.id) == ["zone:a"])
        precondition(places.dashboardPlaces(parent: "zone:a").isEmpty)
    }

    private static func checkEquipmentSelection() {
        func panel(_ title: String, _ keys: [String]) -> WorkspacePanel {
            let confirm = !keys.isEmpty && ["detachEquipment", "disableEquipment"].contains(title)
            let fields = (keys + (confirm ? ["confirm"] : [])).map {
                WorkspaceField(key: $0, label: "sensor", kind: "toggle", value: "false",
                               subject: "", options: [], required: false)
            }
            return WorkspacePanel(title: title, subject: "", action: title, searchable: true, canExport: false,
                                  rows: [], fields: fields, stageNames: nil, stageIcons: [:])
        }
        for title in ["assignEquipment", "detachEquipment", "enableEquipment", "disableEquipment"] {
            let first = panel(title, ["a", "b"])
            let second = panel(title, ["c", "d"])
            let empty = panel(title, [])
            precondition(!first.selectionReady(["confirm": "true"]))
            let retained = first.draftForNewResults(["a": "true", "b": "false", "confirm": "true"])
            precondition(retained == ["a": "true"] && !empty.selectionReady(retained))
            precondition(empty.draftForNewResults(retained) == retained)
            let selection = second.equipmentSelection(retained)!
            precondition(selection.hidden == 1 && !selection.all)
            let page = selection.changing(selection.page, to: true)!
            precondition(second.selectionCount(page) == 3)
            let selected = second.equipmentSelection(page)!
            precondition(selected.all && selected.changing(selected.page, to: false) == retained)
            let confirmed = page.merging(["confirm": "true"]) { _, new in new }
            precondition(second.selectionReady(confirmed) && second.selectionCount(confirmed) == 3)
            let edited = second.equipmentSelection(confirmed)!.changing(["c"], to: false)!
            precondition(edited == ["a": "true", "d": "true"])
            let needsConfirmation = second.fields.contains { $0.key == "confirm" }
            precondition(second.selectionReady(edited) == !needsConfirmation)
            var submitted = ["a": "true", "c": "false", "d": "true"]
            if needsConfirmation { submitted["confirm"] = "false" }
            precondition(second.submittedValues(edited) == submitted)
        }

        let moved = panel("assignEquipment", ["a:new"])
        let stale = ["a:old": "true"]
        precondition(moved.submittedValues(stale) == ["a:old": "true", "a:new": "false"])
        precondition(moved.equipmentSelection(stale)!.changing(["a:new"], to: true) == ["a:new": "true"])
        var full = Dictionary(uniqueKeysWithValues: (1...50).map { (String($0), "true") })
        let selection = moved.equipmentSelection(full)!
        precondition(moved.selectionReady(full) && selection.cannotSelect("a:new"))
        precondition(selection.changing(selection.page, to: true) == nil)
        full["a:new"] = "true"
        precondition(!moved.selectionReady(full))
    }

    private static func checkSelectionDraft() throws {
        let form = """
        {"title":"serverCareBatch","subject":"","action":"serverCareBatch","searchable":true,
         "canExport":false,"stageIcons":{},"rows":[],"fields":[{"key":"plant_current_1",
           "label":"serverSelected","subject":"Sample","kind":"toggle","value":"false","options":[],"required":false}]}
        """
        let guest = form.replacingOccurrences(of: "serverCareBatch", with: "maintenance")
            .replacingOccurrences(of: "serverSelected", with: "plantLabel")
        for fixture in [form, guest] {
            let panel = try JSONDecoder().decode(WorkspacePanel.self, from: Data(fixture.utf8))
            let common = ["careType": "Inspection", "comment": "Review"]
            var draft = common
            draft["plant_previous_1"] = "true"
            precondition(!panel.selectionReady(draft))
            draft["plant_current_1"] = "true"
            precondition(panel.selectionReady(draft))
            let retained = panel.draftForNewResults(draft)
            precondition(retained == common && !panel.selectionReady(retained))
        }
    }

    private static func checkStrainBatch() throws {
        let form = """
        {"title":"serverStrainBatch","subject":"","action":"serverStrainBatch","searchable":true,
         "canExport":false,"stageIcons":{},"rows":[],"fields":[
          {"key":"is_f1","label":"trait_f1","subject":"","kind":"choice","value":"","options":[],"required":false},
          {"key":"seed_type","label":"seedType","subject":"","kind":"choice","value":"","options":[],"required":false},
          {"key":"lineage","label":"lineage","subject":"","kind":"notes","value":"","options":[],"required":false},
          {"key":"strain_current_1","label":"serverSelected","subject":"Sample","kind":"toggle",
           "value":"false","options":[],"required":false}]}
        """
        let panel = try JSONDecoder().decode(WorkspacePanel.self, from: Data(form.utf8))
        var draft = ["strain_current_1": "true", "lineage": "  "]
        precondition(!panel.selectionReady(draft))
        draft["is_f1"] = "false"
        precondition(panel.selectionReady(draft) && panel.submittedValue(panel.fields[0], draft: draft) == "false")
        draft["is_f1"] = ""
        precondition(!panel.selectionReady(draft))
        draft["seed_type"] = "clear"
        precondition(panel.selectionReady(draft))
        draft["lineage"] = "  Example  "
        precondition(panel.submittedValue(panel.fields[2], draft: draft) == "Example")
        var retained = panel.draftForNewResults(draft)
        precondition(retained["strain_current_1"] == nil && retained["seed_type"] == "clear")
        retained["strain_previous_1"] = "true"
        precondition(!panel.selectionReady(retained))
    }

    private static func checkConnectedWorkspace() async throws {
        let properties = """
        "origin":"https://server.example.test","expiresAt":"2030-01-01T00:00:00Z","sites":[],
        "pending":0,"pendingBreakdown":{},"truncated":false,"accepted":false
        """
        let legacy = try JSONDecoder().decode(ConnectionState.self, from: Data("{\(properties)}".utf8))
        precondition(!legacy.canUseWorkspace)
        let offline = """
        {\(properties),"workspaceEnabled":true,
         "journal":{"offline":true,"lastSync":1,"targets":[],"drafts":[],"entries":[],"creatingFirstSite":false}}
        """
        let cached = try JSONDecoder().decode(ConnectionState.self, from: Data(offline.utf8))
        precondition(cached.canUseWorkspace)
        let revoked = try JSONDecoder().decode(ConnectionState.self, from: Data("{\(properties),\"workspaceEnabled\":true,\"error\":\"accessDenied\"}".utf8))
        precondition(!revoked.canUseWorkspace)
        precondition(ConnectionFailure("keychainError").lostWorkspaceAccess)
        precondition(!ConnectionFailure("serverUnavailable").lostWorkspaceAccess)
        let store = FixtureStore()
        try store.save(Data("disposable".utf8), biometric: false)
        let asOf = "2026-03-01T10:12:34.120056Z"
        let sensor = UUID().uuidString
        let account = ServerAccount(store: store) { command in
            precondition(command.session == "disposable")
            if command.operation == "refresh" {
                let profile = "{\(properties),\"workspaceEnabled\":true}"
                return try ConnectionReply(state: JSONDecoder().decode(ConnectionState.self, from: Data(profile.utf8)))
            }
            precondition(command.operation == "workspace")
            let bytes = try JSONEncoder().encode(command)
            let request = try JSONSerialization.jsonObject(with: bytes) as! [String: Any]
            let query = request["workspace"] as! [String: Any]
            switch query["screen"] as! String {
            case "serverHome":
                precondition(query["page"] as? Int == 2 && query["search"] as? String == "east")
                precondition(query["save"] as? Bool == false)
                let reply = """
                {"record":{"status":200,"data":[],"hasNext":true,"panel":{
                "title":"connectedWorkspace","subject":"East","action":"","fields":[],
                "rows":[{"label":"readingTrend","name":"East","detail":"0–1","screen":"","id":"",
                         "warning":false,"badge":"","readingTrend":[0,null,0.5,1]}],
                "searchable":true,"canExport":false,"stageIcons":{}}}}
                """
                return try JSONDecoder().decode(ConnectionReply.self, from: Data(reply.utf8))
            case "guestMove":
                precondition(query["page"] as? Int == 2 && query["search"] as? String == "east")
                precondition(query["save"] as? Bool == true)
                precondition(query["values"] as? [String: String] == ["plant_one": "true", "zone": "West"])
                return ConnectionReply(record: WorkspaceResult(status: 200, data: [], error: nil, hasNext: false))
            case "guestPlants":
                let target = query["id"] as! String
                let screen = target == "server" ? "serverAccount" : "guestPlant"
                let path = target == "web" ? "/account/security" : ""
                let reply = """
                {"record":{"status":200,"data":[],"hasNext":false,"panel":{
                "title":"guestPlants","subject":"East","action":"","fields":[],"webPath":"\(path)",
                "rows":[{"label":"","name":"Flora","detail":"","screen":"\(screen)","id":"one","warning":false,"badge":""}],
                "searchable":true,"canExport":false,"stageIcons":{}}}}
                """
                return try JSONDecoder().decode(ConnectionReply.self, from: Data(reply.utf8))
            case "serverTrendWeek", "serverBogusReport":
                if let format = query["exportFormat"] as? String {
                    precondition(query["id"] as? String == sensor && query["reportAsOf"] as? String == asOf)
                    precondition(query["page"] as? Int == 1 && query["search"] as? String == "")
                    precondition(query["save"] as? Bool == false && query["values"] as? [String: String] == [:])
                    precondition(query["reportLocale"] as? String == appLanguage)
                    let reply = """
                    {"record":{"status":200,"hasNext":false,"data":[{"operation":"exportedDocument","id":"copy",
                    "createdAt":0,"file":{"name":"readings.\(format)","content":"AQID"}}]}}
                    """
                    return try JSONDecoder().decode(ConnectionReply.self, from: Data(reply.utf8))
                }
                let reply = """
                {"record":{"status":200,"data":[],"hasNext":false,"panel":{
                "title":"serverTrendWeek","subject":"","action":"","rows":[],"fields":[],"searchable":false,
                "canExport":true,"reportAsOf":"\(asOf)","stageIcons":{}}}}
                """
                return try JSONDecoder().decode(ConnectionReply.self, from: Data(reply.utf8))
            case "serverEdit":
                precondition(query["save"] as? Bool == true && query["id"] as? String == "room")
                precondition(query["values"] as? [String: String] == ["name": "North"])
                return ConnectionReply(record: WorkspaceResult(status: 200, data: [], error: nil, hasNext: false))
            case "serverUploadImage":
                precondition(query["save"] as? Bool == true && query["id"] as? String == "strain")
                precondition(query["values"] as? [String: String] == ["photo": ""])
                precondition(request["photo"] == nil && command.photo == Data([1, 2, 3]))
                return ConnectionReply(record: WorkspaceResult(status: 200, data: [], error: nil, hasNext: false))
            case "serverDenied":
                return ConnectionReply(record: WorkspaceResult(status: 403, data: [], error: "accessDenied", hasNext: false))
            default: preconditionFailure("Unexpected workspace call")
            }
        }
        let profile = try await account.unlock(reason: "test")
        precondition(profile.canUseWorkspace)
        let page = try await account.workspace(screen: "serverHome", id: "", page: 2, search: "east", values: nil)
        precondition(page.panel?.subject == "East" && page.hasNext)
        precondition(page.panel?.rows.first?.readingTrend == [0, nil, 0.5, 1])
        let guest = try await account.workspace(screen: "guestPlants", id: "", page: 1, search: "", values: nil)
        precondition(guest.panel?.rows.first?.screen == "guestPlant")
        let moved = try await account.workspace(screen: "guestMove", id: "", page: 2, search: "east",
                                                 values: ["plant_one": "true", "zone": "West"])
        precondition(moved.status == 200)
        for invalid in ["server", "web"] {
            do {
                _ = try await account.workspace(screen: "guestPlants", id: invalid, page: 1, search: "", values: nil)
                preconditionFailure("A desktop guest received an unrelated action")
            } catch let error as ConnectionFailure { precondition(error.key == "invalidServerResponse") }
        }
        let trend = try await account.workspace(screen: "serverTrendWeek", id: sensor, page: 1, search: "", values: nil)
        precondition(trend.panel?.canExport == true && trend.panel?.reportAsOf == asOf)
        for format in ["csv", "pdf"] {
            let copy = try await account.workspace(screen: "serverTrendWeek", id: sensor, page: 1, search: "",
                                                   values: nil, exportFormat: format, reportAsOf: trend.panel?.reportAsOf)
            precondition(copy.data.first?.file.name == "readings.\(format)" && copy.data.first?.file.content == Data([1, 2, 3]))
        }
        do {
            _ = try await account.workspace(screen: "serverBogusReport", id: sensor, page: 1, search: "", values: nil)
            preconditionFailure("An unrelated panel enabled exports")
        } catch let error as ConnectionFailure { precondition(error.key == "invalidServerResponse") }
        do {
            _ = try await account.workspace(screen: "serverTrendWeek", id: sensor, page: 1, search: "", values: nil,
                                            exportFormat: "pdf")
            preconditionFailure("An export without a report timestamp reached the engine")
        } catch let error as ConnectionFailure { precondition(error.key == "invalidRequest") }
        let saved = try await account.workspace(screen: "serverEdit", id: "room", page: 1, search: "", values: ["name": "North"])
        precondition(saved.status == 200 && saved.panel == nil)
        let uploaded = try await account.workspace(screen: "serverUploadImage", id: "strain", page: 1,
                                                   search: "", values: ["photo": ""], photo: Data([1, 2, 3]))
        precondition(uploaded.status == 200)
        for invalid in [Data(), Data(count: 2_097_153)] {
            do {
                _ = try await account.workspace(screen: "serverUploadImage", id: "strain", page: 1,
                                                search: "", values: ["photo": ""], photo: invalid)
                preconditionFailure("An invalid photo reached the bridge")
            } catch let error as ConnectionFailure { precondition(error.key == "photoHint") }
        }
        for (screen, key) in [("home", "invalidRequest"), ("serverDenied", "accessDenied"),
                              ("serverHome", "accessDenied"), ("serverHome", "unlockFailed")] {
            if key == "unlockFailed" { await account.lock() }
            do {
                _ = try await account.workspace(screen: screen, id: "", page: 1, search: "", values: nil)
                preconditionFailure("An unauthorized workspace request succeeded")
            } catch let error as ConnectionFailure { precondition(error.key == key) }
        }
    }
}
