import CanabicultarrEngine
import Foundation

struct Site: Decodable, Identifiable, Sendable {
    let id: String
    let name: String
}

struct CareSupply: Decodable, Identifiable, Sendable {
    let id: String
    var quantity = ""
    var perLiter: Bool

    private enum CodingKeys: String, CodingKey {
        case id = "itemId", quantity, perLiter
    }
}

struct CareItem: Decodable, Identifiable, Sendable {
    let id, name: String
}

struct Page<Row: Decodable & Sendable>: Decodable, Sendable {
    let status: Int
    let data: [Row]
    let error: String?
    let hasNext: Bool
    var careItems: [CareItem]?
    var careActions: [String]?
    var moreCareItems: Bool?
    var waterLiters, wateringWarning, wateringPreferred, wateringHint: String?
    var wateringProducts: [CareSupply]?
    var plantCounts: PlantCounts?
    var strainCount: Int64?
    var stageOptions: [WorkspaceOption]?
    var dayCounts: [Int]?
    var panel: WorkspacePanel?
    var overviewPdf: OverviewPdf?
    var folderPath: [LocalFolder]?
    var stockSnapshot: LocalStockSnapshot?
}

struct WorkspaceDocument: Decodable, Sendable {
    let file: ConnectedMedia.Copy
}

typealias WorkspaceResult = Page<WorkspaceDocument>

struct WorkspacePanel: Decodable, Sendable {
    static func isConnected(_ screen: String) -> Bool {
        screen.hasPrefix("server") || screen.hasPrefix("guest")
    }

    static let serverReports: Set<String> = ["serverTrendDay", "serverTrendWeek", "serverTrendMonth",
        "serverOverviewWeek", "serverOverviewMonth", "guestOverview", "guestReadings", "guestReadingReport"]

    let title, subject, action: String
    let searchable, canExport: Bool
    let rows: [WorkspaceRow]
    let fields: [WorkspaceField]
    let stageNames: [String: String]?
    let stageIcons: [String: String]
    var webPath, reportAsOf: String?

    func caption(_ key: String, using translate: (String) -> String) -> String {
        stageCaption(stageNames?[key] ?? translate(key), icon: stageIcons[key])
    }

    var isDeletion: Bool {
        switch title {
        case "deleteStagePath", "deleteStage", "retireCareType", "confirmCareTypeMerge",
             "deleteTemplate", "deleteEventType", "deleteMeasureType", "purgeLocalReadings",
             "serverDeletePlant", "serverDeleteLocation", "serverDeleteFolder", "serverRemoveReminder", "serverRemoveSource",
             "serverRemoveStage", "serverRemoveTransition", "serverRemovePeriod", "serverRemoveDose",
             "guestRemovePoint", "offlineDiscard": true
        default: false
        }
    }

    private var selectionPrefix: String? {
        switch title {
        case "serverMoveBatch", "serverCareBatch", "serverActionBatch", "serverWaterBatch": "plant_"
        case "serverStrainBatch": "strain_"
        // A guest action can also target a single plant, which has no selection controls.
        default: fields.contains { $0.kind == "toggle" && $0.key.hasPrefix("plant_") } ? "plant_" : nil
        }
    }

    var isServerSelection: Bool { selectionPrefix != nil }

    func equipmentSelection(_ draft: [String: String]) -> EquipmentSelection? {
        switch title {
        case "assignEquipment", "detachEquipment", "enableEquipment", "disableEquipment":
            return EquipmentSelection(fields: fields, draft: draft)
        default: return nil
        }
    }

    func submittedValues(_ draft: [String: String]) -> [String: String] {
        var values = equipmentSelection(draft)?.values ?? [:]
        for field in fields { values[field.key] = submittedValue(field, draft: draft) }
        return values
    }

    func draftForNewResults(_ draft: [String: String]) -> [String: String] {
        if let equipment = equipmentSelection(draft) { return equipment.values }
        guard let selectionPrefix else { return draft }
        // Shared edits survive even when a search has no matching records.
        return draft.filter { !$0.key.hasPrefix(selectionPrefix) && $0.key != "confirm" }
    }

    func selectionCount(_ draft: [String: String]) -> Int {
        if let equipment = equipmentSelection(draft) { return equipment.selected.count }
        guard let selectionPrefix else { return 0 }
        return fields.lazy.filter {
            $0.key.hasPrefix(selectionPrefix) && $0.submitted(draft[$0.key]) == "true"
        }.count
    }

    func selectionReady(_ draft: [String: String]) -> Bool {
        if fields.contains(where: {
            ($0.key == "confirm" || $0.key.hasPrefix("review_")) &&
                ($0.kind != "toggle" || $0.submitted(draft[$0.key]) != "true")
        }) {
            return false
        }
        if let equipment = equipmentSelection(draft) {
            return !equipment.page.isEmpty && (1...EquipmentSelection.limit).contains(equipment.selected.count)
        }
        guard let selectionPrefix else { return true }
        return selectionCount(draft) > 0 && (title != "serverStrainBatch" || fields.contains {
            !$0.key.hasPrefix(selectionPrefix) && !submittedValue($0, draft: draft).isEmpty
        })
    }

    func submittedValue(_ field: WorkspaceField, draft: [String: String]) -> String {
        let value = field.submitted(draft[field.key])
        return title == "serverStrainBatch" ? value.trimmingCharacters(in: .whitespacesAndNewlines) : value
    }

    func archivesPlant(screen: String, values: [String: String]) -> Bool {
        switch screen {
        case "guestTransition": values["stage"] == "archived"
        case "guestApplyPath": rows.contains { $0.label == "nextStageTarget" && $0.badge == "archived" }
        default: false
        }
    }

    func visibleFields(screen: String, draft: [String: String]) -> [WorkspaceField] {
        guard screen == "lifecycle" || screen == "guestTransition" else { return fields }
        let target = draft["stage"] ?? fields.first { $0.key == "stage" }?.value
        return target == "maturation" ? fields : fields.filter { $0.key != "harvestWeightGrams" }
    }
}

struct EquipmentSelection {
    static let limit = 50
    let page, selected: Set<String>

    init(fields: [WorkspaceField], draft: [String: String]) {
        page = Set(fields.filter { $0.kind == "toggle" && $0.key != "confirm" }.map(\.key))
        selected = Set(draft.compactMap { key, value in key != "confirm" && value == "true" ? key : nil })
    }

    var hidden: Int { selected.subtracting(page).count }
    var all: Bool { !page.isEmpty && page.isSubset(of: selected) }
    var values: [String: String] { Dictionary(uniqueKeysWithValues: selected.map { ($0, "true") }) }

    func cannotSelect(_ key: String) -> Bool {
        selected.count >= Self.limit && page.contains(key) && !selected.contains(key)
            && changing([key], to: true) == nil
    }

    // Only an explicit selection may replace a stale device:source key.
    func changing(_ keys: Set<String>, to on: Bool) -> [String: String]? {
        guard !keys.isEmpty, keys.isSubset(of: page) else { return nil }
        var result = values
        if on {
            let ids = Set(keys.map { $0.prefix { $0 != ":" } })
            result = result.filter { !ids.contains($0.key.prefix { $0 != ":" }) }
        }
        for key in keys { result[key] = on ? "true" : nil }
        return result.count <= Self.limit ? result : nil
    }
}

// Navigation is derived from the links granted by the current server or shared desktop.
enum ConnectedSection: String, CaseIterable {
    case culture = "connectedCulture"
    case monitoring = "serverMonitoring"
    case integrations = "serverIntegrations"
    case administration = "serverAdministration"
    case account = "serverAccount"
    case offline = "connectedTransfers"
    case other = "connectedOther"

    static func forScreen(_ screen: String) -> Self {
        switch screen {
        case "serverPlants", "serverPlantList", "serverStrains", "serverLocations", "serverReminders",
             "guestOverview", "guestPlants", "guestStrains", "guestLocations", "guestReminders": .culture
        case "serverMonitoring", "serverJournal", "guestMonitoring", "guestJournalPeriods", "guestPoints": .monitoring
        case "serverIntegrations": .integrations
        case "serverSettings", "serverInventory", "serverFiles", "serverCatalogs", "guestFiles", "guestCatalog",
             "guestStageMoves", "guestStock", "guestStockPeriods": .administration
        case "serverAccount", "serverInbox": .account
        case let key where key.hasPrefix("serverOffline") || key.hasPrefix("guestOffline"): .offline
        default: .other
        }
    }
}

enum RecordGroup {
    case offline, actions, management, badges, metrics, cover, place, activity, traits, notes, settings

    static func group(_ row: WorkspaceRow) -> Self {
        switch row.screen {
        case "serverPlantActions", "serverMaintainPlant", "serverTakeCuttings", "serverChoosePlace",
             "serverWaterPlant", "serverFertilizePlant": return .actions
        case "serverEditPlant", "serverDeletePlant", "serverEditStrain", "serverArchiveStrain",
             "serverRestoreStrain": return .management
        case "serverPlantPots": return .metrics
        case "serverPlantPlaces", "serverPlantStrains", "serverMarkMother", "serverEndMother",
             "serverSeedStocks", "serverUnlinkSeedStock": return .settings
        case "serverPlantPhotos", "serverStrainPhotos": return .cover
        case "serverPlantList": return .metrics
        default: break
        }
        switch row.label {
        case "currentStage", "strain", "plantMother", "serverStrain", "classification", "seedType": return .badges
        case "trait_triploid", "trait_f1": return row.badge == "no" ? .traits : .badges
        case "stageSince", "stageDue", "stockForStrain", "serverTypeContainer", "harvestWeightGrams", "thc", "cbd", "theoreticalYield":
            return .metrics
        case "plantLocation": return .place
        case "offlineWorkspace": return .offline
        case "notes": return .notes
        default: return row.screen.isEmpty ? .traits : .activity
        }
    }
}

extension WorkspacePanel {
    func link(_ screen: String) -> WorkspaceRow? {
        rows.first { $0.screen == screen }
    }

    func dashboardPlaces(parent: String) -> [WorkspaceRow] {
        let prefix: String
        if parent.isEmpty { prefix = "site:" }
        else if parent.hasPrefix("site:") { prefix = "room:" }
        else if parent.hasPrefix("room:") { prefix = "zone:" }
        else { return [] }
        return rows.filter { $0.screen == "serverDashboardGroup" && $0.id.hasPrefix(prefix) }
    }

    // A site may grant batch operations on descendants without allowing direct creation here.
    var dashboardCreation: WorkspaceRoute? {
        guard let batch = link("serverPlants"), batch.id.hasPrefix("site:"),
              link("serverLocation")?.id == batch.id else { return nil }
        return WorkspaceRoute(screen: "serverChooseStrain", id: batch.id)
    }

    // Only the links actually granted in each server directory can become menu shortcuts.
    var menuShortcuts: [WorkspaceRow] {
        switch title {
        case "serverMonitoring":
            return ["serverHardware", "serverChannels", "serverAlerts"].compactMap(link)
        case "serverSettings":
            return ["serverUsers", "serverProfiles"].compactMap(link)
        case "serverIntegrations":
            return rows.filter { ["serverSources", "serverBluetooth", "serverDiagnostics"].contains($0.screen) }
        default: return []
        }
    }

    // The server can omit tabs or issue a new revision ID after an edit.
    // Keep the selected section by name, but always use the current route for requests.
    var directoryTabs: [WorkspaceRow] {
        let order: [String]
        switch title {
        case "serverSettings":
            order = ["serverInstance", "serverData", "serverThemes", "serverLifecycle", "serverCatalogs",
                     "serverConnections", "serverNotifications", "serverAbout", "serverUsers", "serverProfiles"]
        case "serverInventory": order = ["serverItems", "serverStorage", "serverInventoryAnalysis", "serverLowStock"]
        case "serverAccount":
            order = ["serverEditAccount", "serverDisplayPreferences", "serverRights", "serverSecurity",
                     "serverPreferences", "serverDevices", "serverDeliveries", "serverNotifications"]
        case "serverCatalogs": order = ["serverTemplates", "serverCareTypes", "serverMeasurementTypes", "serverEventTypes", "serverStorage"]
        default: return []
        }
        let tabs = order.compactMap(link)
        // Keep a conventional list if a server adds an unfamiliar action or extra content.
        guard fields.isEmpty, action.isEmpty, !searchable,
              tabs.count == rows.filter({ !$0.screen.isEmpty }).count,
              rows.allSatisfy({ !$0.screen.isEmpty || (title == "serverAccount" && $0.label == "serverAccountEmail") })
        else { return [] }
        return tabs
    }

    var homeSections: [ConnectedSection: [WorkspaceRow]] {
        let links = rows.filter { !$0.screen.isEmpty && $0.screen != "serverDashboard" }
        return Dictionary(grouping: links) { ConnectedSection.forScreen($0.screen) }
    }
}

struct WorkspaceRoute: Hashable, Sendable, Decodable {
    let screen, id: String

    func shouldLeaveMissingGroup(_ error: String?) -> Bool {
        error == "notFound" && (screen == "guestStagePlants" || screen == "guestStrainPlants")
    }

    func levelsToClose(in path: [WorkspaceRoute], root: String, archived: Bool = false) -> Int {
        let picker: String
        switch screen {
        case "guestTransition", "guestApplyPath":
            let parent = path.dropLast().last?.screen ?? root
            let steps = screen == "guestApplyPath" && parent == "guestTransition" ? 2 : 1
            let target = path.dropLast(steps).last?.screen ?? root
            return archived && target == "guestPlant" ? steps + 1 : steps
        case "serverAddThreshold", "serverAddMissing":
            let parents = path.dropLast().reversed()
            let steps = parents.prefix { $0.screen == "serverNewRule" || $0.screen == "serverChooseRuleChannel" }.count
            return (parents.dropFirst(steps).first?.screen ?? root) == "serverRules" ? steps + 1 : 1
        case "guestRemovePlant": picker = "guestPlant"
        case "guestArchiveStrain", "guestRestoreStrain": picker = "guestEditStrain"
        case "guestOfflineMerge", "guestOfflineRetry", "guestOfflineDiscard": picker = "guestOfflineChange"
        case "serverOfflineMerge", "serverOfflineRetry", "serverOfflineDiscard": picker = "serverOfflineChange"
        case "serverEditReminder", "serverCompleteReminder", "serverRemoveReminder": picker = "serverReminder"
        case "serverNewPeriod", "serverPeriodDose": picker = "serverPeriodPicker"
        case "serverRemovePeriod": picker = "serverPeriodProducts"
        case "serverEditTransition", "serverInsertStage": picker = "serverTransitionTargets"
        case "serverStageDestination": picker = "serverStagePlaces"
        case "serverMoveFolder": picker = "serverFolderPicker"
        case "serverMoveFile": picker = "serverFileDestinations"
        case "serverMovePlant": picker = "serverPlantPlaces"
        case "serverAttachLocation": picker = "serverChooseDeviceLocation"
        case "serverAttachPlantDevice": picker = "serverChoosePlantDevice"
        case "serverEditPlantChannel": picker = "serverChoosePlantChannel"
        case "serverEditLocationChannel": picker = "serverChooseLocationChannel"
        case "serverDeletePlant": picker = "serverPlant"
        case "serverDeleteLocation": picker = "serverLocation"
        case "serverRemoveSource": picker = "serverSource"
        case "serverPairBluetooth": picker = "serverBluetoothResult"
        case "serverReadBluetooth": picker = "serverBluetoothDevice"
        case "serverUnpairBluetooth": picker = "serverBluetoothDevice"
        case "serverActionBatch": picker = "serverChooseBatchAction"
        case "serverRecordStage", "serverWeighPlant", "serverWaterPlant", "serverFertilizePlant", "serverMaintainPlant":
            return 1 + path.dropLast().reversed().prefix {
                $0.screen == "serverPlantActions" || $0.screen == "serverTemplatePicker"
            }.count
        case "serverAddDevice": picker = "serverChooseDevicePlace"
        case "serverPowerSettings", "serverPumpSettings": picker = "serverChooseControl"
        case "serverReceiveStock", "serverIssueStock", "serverTransferStock", "serverCountStock": picker = "serverChooseStockLocation"
        case "serverChangeStrain": picker = "serverPlantStrains"
        case "serverChangePot": picker = "serverPlantPots"
        case "serverLinkSeedStock": picker = "serverSeedStocks"
        case "serverLinkStrainImage": picker = "serverStrainImages"
        case "serverLinkRecordImage": picker = "serverRecordImages"
        case "serverSetCover": picker = "serverChooseCover"
        case "serverAttachEventFile": picker = "serverEventFiles"
        case "entryAttach": picker = "entryLibrary"
        case "locationCover": picker = "locationCovers"
        case "newChannel": picker = "channelTypes"
        case "guestNewChannel": picker = "guestChannelTypes"
        default: return levelsToClose(after: path.dropLast().last?.screen ?? root)
        }
        // A confirmed move can finish several nested folders. Folder creation stays in the picker.
        return 1 + path.dropLast().reversed().prefix { $0.screen == picker }.count
    }

    func levelsToClose(after parent: String) -> Int {
        switch (parent, screen) {
        case ("findWateringProduct", "newWateringProduct"), ("mergeCareType", "retireCareType"): 3
        case ("serverFolders", "serverDeleteFolder"),
             ("serverStrainImages", "serverUploadImage"), ("serverRecordImages", "serverUploadImage"),
             ("guestRestore", "guestRemovePoint"), ("lifecycle", "applyStagePath"), ("lifecycle", "repot"),
             ("plantPots", "changePot"),
             ("stagePath", "deleteStagePath"), ("rule", "deleteStage"), ("careType", "retireCareType"),
             ("template", "deleteTemplate"), ("eventType", "deleteEventType"), ("measureType", "deleteMeasureType"): 2
        default: 1
        }
    }
}

struct StockComparison: Decodable, Sendable {
    let balance: String
    let withdrawnBar, balanceBar: Double
}

struct WorkspaceCard: Decodable, Sendable {
    let traits: [String]
    let links: [WorkspaceRoute]
    let strain, location, stageName: String?
    let since, due, lastWatering: Int64?
    let day: Int?
    let wateringDue: Bool?
    let plantCount, roomCount, zoneCount: Int?
    let seedStock, yield, thc, cbd: String?
}

struct WorkspaceRow: Decodable, Sendable {
    let card: WorkspaceCard?
    let label, name, detail, badge, screen, id: String
    let at, harvestCount, activeStrainCount: Int64?
    let locationCounts: PlantCounts?
    let deadlineCounts: DeadlineCounts?
    let strainShare, stageShare: StrainShare?
    let stageDistribution: [StageSlice]?
    let dailyActivity: ActivityDay?
    let stockComparison: StockComparison?
    let thumbnail: String?
    let readingTrend: [Double?]?
    let warning: Bool

    var route: WorkspaceRoute { WorkspaceRoute(screen: screen, id: id) }

    // Batch-created plants may share a name and a UUID prefix. The server appends the suffix only on collisions.
    var distinguishingSuffix: String {
        guard screen == "serverPlant", id.count == 36, detail.hasSuffix(" · " + id.suffix(8)) else { return "" }
        return "…" + id.suffix(8)
    }

    var locationGallery: PhotoTarget? {
        switch screen {
        case "sitePhotos": .location(.site, id)
        case "roomPhotos": .location(.room, id)
        case "zonePhotos": .location(.zone, id)
        default: nil
        }
    }
}

struct WorkspaceField: Decodable, Sendable {
    let key, label, kind, value, subject: String
    let options: [WorkspaceOption]
    let required: Bool

    var requiresInput: Bool { required || key == "harvestWeightGrams" }

    var isCount: Bool {
        kind == "number" && (label == "batchQuantity" || [
            "order", "days", "flushDays", "start", "end", "alertDays", "amount", "decimal_places",
            "max_age_seconds", "delay_seconds",
        ].contains(key))
    }

    func submitted(_ draft: String?) -> String {
        let text = draft ?? value
        switch kind {
        case "toggle": return text == "true" ? "true" : "false"
        case "number": return text.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: ",", with: ".")
        default: return text
        }
    }
}

struct WorkspaceOption: Decodable, Sendable {
    let value, label, name, icon: String

    func title(using translate: (String) -> String, includeIcon: Bool = true) -> String {
        stageCaption(label.isEmpty ? name : translate(label), icon: includeIcon ? icon : nil)
    }
}

struct OverviewSections {
    struct Item: Identifiable {
        let option: WorkspaceOption
        var visible: Bool
        var id: String { option.value }
    }

    private(set) var items: [Item] = []
    var value: String { items.map { $0.visible ? $0.id : "-" + $0.id }.joined(separator: ",") }

    init(options: [WorkspaceOption], value: String) {
        var remaining = Dictionary(options.map { ($0.value, $0) }, uniquingKeysWith: { first, _ in first })
        for token in value.split(separator: ",") {
            let visible = token.first != "-"
            let id = String(visible ? token : token.dropFirst())
            if let option = remaining.removeValue(forKey: id) {
                items.append(Item(option: option, visible: visible))
            }
        }
        for option in options where remaining.removeValue(forKey: option.value) != nil {
            items.append(Item(option: option, visible: true))
        }
    }

    mutating func setVisible(_ visible: Bool, id: String) {
        guard let index = items.firstIndex(where: { $0.id == id }) else { return }
        items[index].visible = visible
    }

    mutating func move(_ id: String, by offset: Int) {
        guard offset == -1 || offset == 1, let index = items.firstIndex(where: { $0.id == id }),
              items.indices.contains(index + offset) else { return }
        items.swapAt(index, index + offset)
    }
}

func stageCaption(_ title: String, icon: String?) -> String {
    guard let icon, !icon.isEmpty else { return title }
    return icon + " " + title
}

struct PlantCounts: Decodable, Sendable {
    let total, active, planned, due, maturation, archived: Int
}

struct DeadlineCounts: Decodable, Sendable {
    let overdue, upcoming: Int
}

struct StrainShare: Decodable, Sendable {
    let active, total: Int64
}

struct StageSlice: Decodable, Sendable {
    let stage: String
    let count: Int64
}

struct ActivityDay: Decodable, Sendable {
    let day: String
    let waterings, maintenance, transitions, peak: Int64

    func title(locale: Locale) -> String {
        Self.title(day: day, locale: locale)
    }

    static func title(day: String, locale: Locale) -> String {
        // The engine sends a civil date. Keep the same zone on both sides of formatting.
        let iso = Date.ISO8601FormatStyle(timeZone: .gmt).year().month().day()
        guard let date = try? iso.parse(day) else { return day }
        var format = Date.FormatStyle.dateTime.weekday(.abbreviated).day().month(.abbreviated).year().locale(locale)
        format.timeZone = .gmt
        return date.formatted(format)
    }
}

struct ActivityPeriod: Sendable {
    let firstDay: String
    let dayStarts: [Int64]

    init(id: String, now: Date = .now, timeZone: TimeZone = .current) throws {
        let parts = id.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, !parts[0].isEmpty, parts[1] == "7" || parts[1] == "30",
              let count = Int(parts[1]) else { throw ConnectionFailure("invalidDueTime") }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let days = try ((1 - count)...1).map { offset in
            guard let date = calendar.date(byAdding: .day, value: offset, to: now) else {
                throw ConnectionFailure("invalidDueTime")
            }
            return calendar.startOfDay(for: date)
        }
        firstDay = days[0].formatted(Date.ISO8601FormatStyle(timeZone: timeZone).year().month().day())
        dayStarts = days.map { Int64(($0.timeIntervalSince1970 * 1000).rounded()) }
    }

    func apply(to request: inout [String: Any]) {
        request["firstDay"] = firstDay
        request["dayStarts"] = dayStarts
    }
}

struct OverviewPdf: Decodable, Sendable {
    let title, site, filename: String
    let createdAt: Int64
    let pages: [[OverviewPdfLine]]
}

struct OverviewPdfLine: Decodable, Sendable {
    let kind, label, name, value: String
    let bars: [Int]
}

typealias SiteResult = Page<Site>

struct StrainTraits: Codable, Sendable {
    var classification, seedType: String?
    var isTriploid = false
    var isF1 = false
    var thc, cbd, theoreticalYield, lineage, aroma, reportedEffects, notes, sourceUrl: String?

    var badges: [String] {
        [classification, isTriploid ? "triploid" : nil,
         isF1 ? "f1" : nil, seedType].compactMap { $0 }
    }
}

struct StrainTraitChanges: Sendable {
    let traits: StrainTraits
    var isTriploid, isF1: Bool?

    func values(for rows: [LocalStrain]) -> [String: Any] {
        var fields: [String: Any] = [:]
        func add(_ key: String, _ path: KeyPath<StrainTraits, String?>, clearable: Bool = false) {
            guard let text = traits[keyPath: path]?.trimmingCharacters(in: .whitespacesAndNewlines),
                  clearable || !text.isEmpty,
                  rows.contains(where: { ($0.traits[keyPath: path] ?? "") != text }) else { return }
            fields[key] = text
        }
        // Only the two pickers distinguish an explicit clear ("") from an unchanged value (nil).
        add("classification", \.classification, clearable: true)
        add("seedType", \.seedType, clearable: true)
        if let isTriploid, rows.contains(where: { $0.traits.isTriploid != isTriploid }) { fields["isTriploid"] = isTriploid }
        if let isF1, rows.contains(where: { $0.traits.isF1 != isF1 }) { fields["isF1"] = isF1 }
        add("thc", \.thc)
        add("cbd", \.cbd)
        add("theoreticalYield", \.theoreticalYield)
        add("lineage", \.lineage)
        add("aroma", \.aroma)
        add("reportedEffects", \.reportedEffects)
        add("sourceUrl", \.sourceUrl)
        return fields
    }
}

struct LocalStrain: Decodable, Identifiable, Sendable {
    let id, name: String
    let createdAt, version: Int64
    let traits: StrainTraits
    let coverPath: String?
}

struct ReadingSuggestion: Decodable, Equatable, Sendable {
    let action, channelId, channel, value, threshold, direction: String
    let measuredAt: Int64
}

struct Plant: Decodable, Identifiable, Sendable {
    let id, strainId: String
    let traits: StrainTraits
    let name: String?
    let strain: String
    let stage, stageIcon: String
    let careActions: [String]
    let wateringHint: String?
    let stageName, room, zone, nextReminder, nextReminderStage, nextReminderStageName: String?
    let stageStartedAt, nextDueAt: Int64?
    let readingSuggestion: ReadingSuggestion?
    let locationTotal: Int?
    let coverPath: String?
    let stageDueAt, lastWatering: Int64?
    let currentPot: String?
    let canManagePot: Bool
    let sownAt, cuttingTakenAt: Int64?
    let harvestWeightGrams: String?
    let stageIndefinite, sameReminderAsStage: Bool
}

struct PlantLocation: Hashable, Sendable {
    let room, zone: String?

    // An empty object requests the site-level plants. A missing object means all locations.
    var parameters: [String: String] {
        var fields = [String: String]()
        fields["room"] = room
        fields["zone"] = zone
        return fields
    }
}

struct PlantLocationGroup: Identifiable {
    let id: String
    let room, zone: String?
    var plants: [Plant]

    var location: PlantLocation { PlantLocation(room: room, zone: zone) }
    var total: Int { plants.first?.locationTotal ?? plants.count }
    var hasMore: Bool { total > plants.count }

    // The engine orders locations and the cards within each location before pagination.
    static func sections(_ plants: [Plant]) -> [Self] {
        plants.reduce(into: []) { groups, plant in
            if groups.isEmpty || groups.last?.room != plant.room || groups.last?.zone != plant.zone {
                groups.append(Self(id: plant.id, room: plant.room, zone: plant.zone, plants: []))
            }
            groups[groups.count - 1].plants.append(plant)
        }
    }
}

struct PlantBatchSelection {
    private(set) var plants: [Plant] = []
    private(set) var overLimit = false

    func contains(_ plant: Plant) -> Bool { plants.contains { $0.id == plant.id } }

    mutating func set(_ rows: [Plant], selected: Bool) {
        let ids = Set(rows.map(\.id))
        let others = plants.filter { !ids.contains($0.id) }
        overLimit = selected && others.count + rows.count > 50
        guard !overLimit else { return }
        plants = selected ? others + rows : others
    }

    mutating func refresh(_ rows: [Plant]) {
        let current = Dictionary(uniqueKeysWithValues: rows.map { ($0.id, $0) })
        plants = plants.map { current[$0.id] ?? $0 }
        overLimit = false
    }
}

enum BatchCareKind: String, CaseIterable, Sendable {
    case wateringPlain, wateringWithFertilizer, maintenance

    static func shared(by plants: [Plant]) -> [Self] {
        guard !plants.isEmpty else { return [] }
        return allCases.filter { kind in plants.allSatisfy { $0.careActions.contains(kind.rawValue) } }
    }
}

struct EntryFiles: Sendable {
    struct Item: Identifiable, Sendable {
        let id = UUID()
        let name: String
        let data: Data
    }

    // Photos may remove the temporary URL as soon as the transfer callback returns.
    // Keep an open handle so all sizes can be checked before loading any content.
    final class Source: Sendable {
        let name: String
        let size: Int
        private let file: FileHandle
        private let scopedURL: URL?

        init(url: URL) throws {
            let scoped = url.startAccessingSecurityScopedResource()
            do {
                guard url.isFileURL, try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
                    throw ConnectionFailure("entryFilesInvalid")
                }
                let handle = try FileHandle(forReadingFrom: url)
                let length = try handle.seekToEnd()
                guard length > 0 else { throw ConnectionFailure("entryFilesInvalid") }
                guard length <= Sites.maxPhotoBytes else { throw ConnectionFailure("entryFilesLimit") }
                try handle.seek(toOffset: 0)
                name = url.lastPathComponent
                size = Int(length)
                file = handle
                scopedURL = scoped ? url : nil
            } catch {
                if scoped { url.stopAccessingSecurityScopedResource() }
                throw error
            }
        }

        deinit {
            try? file.close()
            scopedURL?.stopAccessingSecurityScopedResource()
        }

        fileprivate func read() throws -> Data {
            guard let data = try file.read(upToCount: size), data.count == size,
                  try file.seekToEnd() == size else { throw ConnectionFailure("entryFilesInvalid") }
            return data
        }
    }

    private(set) var items: [Item] = []
    var remainingCount: Int { 10 - items.count }
    var remainingBytes: Int { Sites.maxPhotoBytes - items.reduce(0) { $0 + $1.data.count } }
    var canAdd: Bool { remainingCount > 0 && remainingBytes > 0 }

    mutating func remove(_ id: UUID) {
        items.removeAll { $0.id == id }
    }

    mutating func append(name: String, data: Data) throws {
        guard remainingCount > 0, data.count <= remainingBytes else { throw ConnectionFailure("entryFilesLimit") }
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !data.isEmpty, (1...160).contains(name.unicodeScalars.count), name != ".", name != "..",
              !name.contains("/"), !name.contains("\\"), name.rangeOfCharacter(from: .controlCharacters) == nil
        else { throw ConnectionFailure("entryFilesInvalid") }
        items.append(Item(name: name, data: data))
    }

    func adding(_ sources: [Source]) throws -> EntryFiles {
        guard sources.count <= remainingCount, sources.reduce(0, { $0 + $1.size }) <= remainingBytes else {
            throw ConnectionFailure("entryFilesLimit")
        }
        var result = self
        for source in sources {
            try Task.checkCancellation()
            try result.append(name: source.name, data: source.read())
        }
        return result
    }
}

struct EntryCareDraft: Identifiable {
    struct Fields {
        var detail = ""
        var supplies: [CareSupply] = []
    }

    let id = UUID()
    let choices: [String]
    let items: [CareItem]
    let moreItems: Bool
    private let wateringWarning: String
    private let nextWatering: String?
    var kind = "localNote"
    private var drafts: [String: Fields] = [:]

    init(_ page: Page<Entry>) {
        choices = Self.choices(page.careActions ?? [], preferred: page.wateringPreferred)
        items = page.careItems ?? []
        moreItems = page.moreCareItems ?? false
        wateringWarning = page.wateringWarning ?? ""
        nextWatering = page.wateringHint
        let liters = page.waterLiters ?? ""
        drafts["wateringPlain"] = Fields(detail: liters)
        drafts["wateringWithFertilizer"] = Fields(detail: liters, supplies: page.wateringProducts ?? [])
    }

    var wateringHint: String? { kind == "maintenance" ? nil : nextWatering }

    var warning: String? {
        if wateringWarning == "wateringFlush" {
            return kind == "wateringPlain" ? wateringWarning : nil
        }
        return kind == "wateringWithFertilizer" && !wateringWarning.isEmpty ? wateringWarning : nil
    }

    var fields: Fields {
        get { drafts[kind] ?? Fields() }
        set { drafts[kind] = newValue }
    }

    static func choices(_ actions: [String], preferred: String? = nil) -> [String] {
        var choices = BatchCareKind.allCases.map(\.rawValue).filter(actions.contains)
        if let preferred, preferred != "maintenance", let index = choices.firstIndex(of: preferred) {
            choices.swapAt(0, index)
        }
        return ["localNote"] + choices
    }
}

enum PlantBatchAction: Sendable {
    case move(room: String, zone: String)
    case stage(String, deadline: Date?, reminderLabel: String?)
    case reminder(label: String, date: Date)
}

struct LocalStage: Decodable, Identifiable, Sendable {
    let id, stage, stageIcon: String
    let stageName: String?
    let startedAt: Int64
    let stageDueAt: Int64?
    let actionName, harvestWeightGrams: String?

    static func formattedWeight(_ grams: String, locale: Locale) -> String {
        guard let value = Decimal(string: grams, locale: Locale(identifier: "en_US_POSIX")) else { return grams }
        return value.formatted(.number.locale(locale).precision(.fractionLength(2)))
    }

    static func deadline(days: String, from now: Date = .now, calendar: Calendar = .current) -> Date? {
        guard let count = Int(days), (1...9999).contains(count),
              let day = calendar.date(byAdding: .day, value: count, to: now),
              let noon = calendar.date(bySettingHour: 12, minute: 0, second: 0, of: day, matchingPolicy: .strict),
              calendar.isDate(day, inSameDayAs: noon),
              LocalReminder.unambiguousMinute(noon, calendar: calendar) else { return nil }
        return noon
    }
}

struct ScheduleDraft: Identifiable {
    let plantId: String
    var reminder: LocalReminder?
    var currentStage: LocalStage?
    var stageOptions: [WorkspaceOption] = []
    var id: String { reminder?.id ?? plantId }

    var replacedReminderID: String? {
        // The engine closes the previous stage deadline using the stage's own ID.
        if let currentStage, currentStage.stageDueAt != nil { return currentStage.id }
        return reminder?.id
    }
}

struct LocalReminder: Decodable, Identifiable, Sendable {
    let id, plantId, label: String
    let dueAt: Int64
    let siteName, plantName, strain, activityKey, reminderStage, reminderStageName: String?
    var isHistory: Bool { activityKey != nil }
    var date: Date { Date(timeIntervalSince1970: Double(dueAt) / 1000) }

    static func daysLate(for due: Date, now: Date = .now, calendar: Calendar = .current) -> Int? {
        guard due <= now else { return nil }
        return calendar.dateComponents([.day], from: calendar.startOfDay(for: due),
                                       to: calendar.startOfDay(for: now)).day
    }

    static func suggestedDate(from now: Date = .now, calendar: Calendar = .current) -> Date {
        var candidate = Date(timeIntervalSince1970: floor(now.timeIntervalSince1970 / 60) * 60 + 3600)
        // Advance on the timeline so both occurrences of a repeated hour are skipped.
        while !unambiguousMinute(candidate, calendar: calendar) {
            candidate.addTimeInterval(60)
        }
        return candidate
    }

    // DatePicker supplies an instant, but a repeated local minute has two possible instants.
    static func unambiguousMinute(_ date: Date, calendar: Calendar = .current) -> Bool {
        let hour = calendar.component(.hour, from: date)
        let minute = calendar.component(.minute, from: date)
        func match(_ policy: Calendar.RepeatedTimePolicy) -> Date? {
            calendar.date(bySettingHour: hour, minute: minute, second: 0, of: date,
                          matchingPolicy: .strict, repeatedTimePolicy: policy)
        }
        guard let first = match(.first) else { return false }
        return first == match(.last)
    }
}

struct Entry: Decodable, Identifiable, Sendable {
    let id: String
    struct Action: Decodable, Sendable {
        let kind: String
        let name, maintenance, liters, weightGrams: String?
        let withFertilizer: Bool?
    }
    let action: Action?
    let note: String
    let occurredAt: Int64
    let documentId: String?
    let photoPath: String?
    let journalTitleKey, journalIcon, journalText: String?
    let attachmentCount: Int64?
    let corrected: Bool?

    var date: Date { Date(timeIntervalSince1970: Double(occurredAt) / 1000) }
}

struct LocalStockItem: Decodable, Identifiable, Sendable {
    let id, name, unit: String
    let decimals: Int
    let balance: Int64
    let kind, place: String?
    let minimum: Int64?

    var low: Bool { minimum.map { balance <= $0 } ?? false }

    static func unitSymbol(_ unit: String) -> String {
        switch unit {
        case "l": "L"
        case "ml": "mL"
        default: unit
        }
    }

    func formatted(_ amount: Int64, signed: Bool = false) -> String {
        let value = NSDecimalNumber(mantissa: amount.magnitude, exponent: -Int16(decimals), isNegative: amount < 0)
        let sign = signed && amount > 0 ? "+" : ""
        let precision = signed ? 0...decimals : decimals...decimals
        let quantity = value.decimalValue.formatted(.number.precision(.fractionLength(precision)).locale(appLocale))
        return sign + quantity + (unit == "piece" ? "" : " " + Self.unitSymbol(unit))
    }
}

struct LocalStockSnapshot: Decodable, Sendable {
    let item: LocalStockItem
    let movementCount: Int64

    // A movement shifts every offset in this newest-first history, even if the net balance is unchanged.
    func accepts(page: Int, after previous: Self?) -> Bool {
        page == 1 || (previous?.item.id == item.id && previous?.movementCount == movementCount)
    }
}

struct LocalStockMovement: Decodable, Identifiable, Sendable {
    let id: String
    let delta, createdAt: Int64
}

enum PhotoTarget: Sendable {
    enum LocationType: String, Sendable { case site, room, zone }

    case plant(String)
    case strain(String)
    case location(LocationType, String)

    var photosOnly: Bool {
        if case .plant = self { return false }
        return true
    }
}

struct PlantFile: Decodable, Identifiable, Sendable {
    let id, name: String
    let path, mimeType: String?
    let byteCount: Int64?
    let createdAt: Int64
    let version: Int64?
    let title, description: String?
    let metadataVersion: Int64

    var displayTitle: String { title ?? name }
    var catalogFormat: String? {
        if mimeType == "application/pdf" { return "pdf" }
        return mimeType?.hasPrefix("image/") == true ? "image" : nil
    }
}

struct LocalFolder: Decodable, Identifiable, Sendable {
    let id, name: String
    let parentId: String?
    let version: Int64
}

enum FolderEntry: Decodable, Identifiable, Sendable {
    case folder(LocalFolder)
    case document(PlantFile)

    var id: String {
        switch self {
        case .folder(let folder): folder.id
        case .document(let file): file.id
        }
    }

    var name: String {
        switch self {
        case .folder(let folder): folder.name
        case .document(let file): file.displayTitle == file.name ? file.name : file.displayTitle + " · " + file.name
        }
    }

    private enum Key: CodingKey { case operation }
    private enum Kind: String, Decodable { case folder, document }

    init(from decoder: Decoder) throws {
        let data = try decoder.container(keyedBy: Key.self)
        switch try data.decode(Kind.self, forKey: .operation) {
        case .folder: self = .folder(try LocalFolder(from: decoder))
        case .document: self = .document(try PlantFile(from: decoder))
        }
    }
}

struct BackupCounts: Decodable, Sendable {
    let sites, plants, documents: Int64
}

struct BackupSchedule: Decodable, Sendable {
    let days: Int
    let archives: [Int64]
    let due: Bool
}

actor Sites {
    static let maxPhotoBytes = 10 * 1024 * 1024
    let directory: URL

    init(directory: URL) {
        self.directory = directory
    }

    func execute(page: Int = 1, create name: String? = nil) throws -> SiteResult {
        let request: [String: Any]
        if let name {
            request = ["operation": "createSite", "name": name]
        } else {
            request = ["operation": "listSites", "page": page, "perPage": 20]
        }
        return try perform(request)
    }

    func workspace(screen: String, id: String = "", page: Int = 1, search: String = "",
                   plantIds: [String] = [], values: [String: String]? = nil,
                   period: ActivityPeriod? = nil) throws -> WorkspaceResult {
        guard !WorkspacePanel.isConnected(screen) else { throw ConnectionFailure("accessDenied") }
        var request: [String: Any] = ["operation": "workspace", "screen": screen, "id": id, "page": page,
                                      "search": search, "save": values != nil, "values": values ?? [:]]
        if BatchCareKind(rawValue: screen) != nil { request["plantIds"] = plantIds }
        if screen == "dailyActivity" { try (period ?? ActivityPeriod(id: id)).apply(to: &request) }
        return try perform(request)
    }

    func inventory(page: Int = 1, search: String = "", lowOnly: Bool = false) throws -> Page<LocalStockItem> {
        try perform(["operation": "listItems", "page": page, "search": search, "lowOnly": lowOnly])
    }

    func createItem(name: String, unit: String, decimals: Int) throws -> Page<LocalStockItem> {
        try perform(["operation": "createItem", "name": name, "unit": unit, "decimals": decimals])
    }

    func stockItem(id: String) throws -> Page<LocalStockItem> {
        try perform(["operation": "getItem", "itemId": id])
    }

    func recordMovement(itemId: String, kind: String, quantity: String) throws -> Page<LocalStockMovement> {
        try perform(["operation": "recordMovement", "itemId": itemId, "kind": kind, "quantity": quantity])
    }

    func movements(itemId: String, page: Int = 1) throws -> Page<LocalStockMovement> {
        try perform(["operation": "listMovements", "itemId": itemId, "page": page])
    }

    func plants(siteId: String, page: Int = 1, search: String = "", filter: String = "all",
                sort: String = "recent", groupByLocation: Bool = false, gallery: Bool = false,
                location: PlantLocation? = nil, strainId: String? = nil, includeCovers: Bool = false) throws -> Page<Plant> {
        var request: [String: Any] = ["operation": "listPlants", "siteId": siteId, "page": page,
                                      "search": search, "filter": filter, "sort": sort,
                                      "groupByLocation": groupByLocation, "gallery": gallery]
        if let location { request["location"] = location.parameters }
        if let strainId { request["strainId"] = strainId }
        if includeCovers { request["includeCovers"] = true }
        return try perform(request)
    }

    func strains(page: Int = 1, search: String = "", sort: String = "name",
                 includeCovers: Bool = false) throws -> Page<LocalStrain> {
        var request: [String: Any] = ["operation": "listStrains", "page": page, "search": search, "sort": sort]
        if includeCovers { request["includeCovers"] = true }
        return try perform(request)
    }

    func strain(id: String) throws -> Page<LocalStrain> {
        try perform(["operation": "getStrain", "id": id])
    }

    func batchStrains(_ rows: [LocalStrain], changes: StrainTraitChanges) throws -> Page<LocalStrain> {
        let versions = rows.reduce(into: [String: Int64]()) { $0[$1.id] = $1.version }
        return try perform(["operation": "batchStrains", "versions": versions, "changes": changes.values(for: rows)])
    }

    func saveStrain(_ original: LocalStrain?, name: String, traits: StrainTraits) throws -> Page<LocalStrain> {
        var request: [String: Any] = [
            "operation": "saveStrain", "version": original?.version ?? 0, "name": name,
            "traits": try JSONSerialization.jsonObject(with: JSONEncoder().encode(traits))
        ]
        request["id"] = original?.id
        return try perform(request)
    }

    func plant(id: String) throws -> Page<Plant> {
        try perform(["operation": "getPlant", "plantId": id])
    }

    func createPlant(siteId: String, strain: String, name: String, room: String = "", zone: String = "",
                     quantity: Int = 1) throws -> Page<Plant> {
        try perform(["operation": "createPlant", "siteId": siteId, "strain": strain, "name": name,
                     "room": room, "zone": zone, "quantity": quantity])
    }

    func updatePlant(id: String, name: String, room: String, zone: String) throws -> Page<Plant> {
        try perform(["operation": "updatePlant", "plantId": id, "name": name, "room": room, "zone": zone])
    }

    func batchPlants(siteId: String, plantIds: [String], action: PlantBatchAction) throws -> Page<Plant> {
        var request: [String: Any] = ["operation": "batchPlants", "siteId": siteId, "plantIds": plantIds]
        switch action {
        case let .move(room, zone):
            request["kind"] = "move"
            request["room"] = room
            request["zone"] = zone
        case let .stage(stage, deadline, reminderLabel):
            request["kind"] = "stage"
            request["stage"] = stage
            request["dueAt"] = deadline.map { Int64(($0.timeIntervalSince1970 * 1000).rounded()) }
            request["label"] = reminderLabel
        case let .reminder(label, date):
            request["kind"] = "reminder"
            request["label"] = label
            request["dueAt"] = Int64((date.timeIntervalSince1970 * 1000).rounded())
        }
        return try perform(request)
    }

    func stages(plantId: String, page: Int = 1) throws -> Page<LocalStage> {
        try perform(["operation": "listStages", "plantId": plantId, "page": page])
    }

    func recordStage(plantId: String, stage: String, deadline: Date? = nil,
                     reminderLabel: String? = nil, harvestWeightGrams: String? = nil) throws -> Page<LocalStage> {
        var request: [String: Any] = ["operation": "recordStage", "plantId": plantId, "stage": stage]
        request["dueAt"] = deadline.map { Int64(($0.timeIntervalSince1970 * 1000).rounded()) }
        request["reminderLabel"] = reminderLabel
        request["harvestWeightGrams"] = harvestWeightGrams
        return try perform(request)
    }

    func reminders(plantId: String, page: Int = 1) throws -> Page<LocalReminder> {
        try perform(["operation": "listReminders", "plantId": plantId, "page": page])
    }

    func agenda(day: Date? = nil, page: Int = 1, calendar: Calendar = .current,
                dayStarts: [Date] = [], history: Bool = false, siteId: String? = nil) throws -> Page<LocalReminder> {
        var request: [String: Any] = ["operation": "listAgenda", "page": page]
        if let siteId { request["siteId"] = siteId }
        if history { request["history"] = true }
        if !dayStarts.isEmpty {
            request["dayStarts"] = dayStarts.map { Int64(($0.timeIntervalSince1970 * 1000).rounded()) }
        }
        if let day {
            guard let interval = calendar.dateInterval(of: .day, for: day) else {
                throw ConnectionFailure("invalidDueTime")
            }
            request["from"] = Int64(interval.start.timeIntervalSince1970 * 1000)
            request["until"] = Int64(interval.end.timeIntervalSince1970 * 1000)
        }
        return try perform(request)
    }

    func upcomingReminders(after date: Date) throws -> Page<LocalReminder> {
        try perform(["operation": "listAgenda", "from": Int64(date.timeIntervalSince1970 * 1000) + 1,
                     "notificationsOnly": true])
    }

    func addReminder(plantId: String, label: String, date: Date) throws -> Page<LocalReminder> {
        try perform(["operation": "addReminder", "plantId": plantId, "label": label,
                     "dueAt": Int64((date.timeIntervalSince1970 * 1000).rounded())])
    }

    func updateReminder(id: String, label: String, date: Date) throws -> Page<LocalReminder> {
        try perform(["operation": "updateReminder", "id": id, "label": label,
                     "dueAt": Int64((date.timeIntervalSince1970 * 1000).rounded())])
    }

    func completeReminder(id: String) throws -> Page<LocalReminder> {
        try perform(["operation": "completeReminder", "id": id])
    }

    func entries(plantId: String, page: Int = 1) throws -> Page<Entry> {
        try perform(["operation": "listEntries", "plantId": plantId, "page": page])
    }

    func addEntry(plantId: String, note: String, photo: Data? = nil, files: EntryFiles = EntryFiles(),
                  care: [String: String]? = nil, supplies: [CareSupply] = []) throws -> Page<Entry> {
        var request: [String: Any] = ["operation": "addEntry", "plantId": plantId, "note": note]
        if let care {
            var action: [String: Any] = care
            action["supplies"] = supplies.map { line -> [String: Any] in
                ["itemId": line.id, "quantity": line.quantity, "perLiter": line.perLiter]
            }
            request["care"] = action
        }
        guard !files.items.isEmpty else { return try perform(request, attachment: photo) }
        guard photo == nil else { throw ConnectionFailure("entryFilesInvalid") }
        var attachment = Data(capacity: Self.maxPhotoBytes - files.remainingBytes)
        request["files"] = files.items.map { item -> [String: Any] in
            attachment.append(item.data)
            return ["name": item.name, "size": item.data.count]
        }
        return try perform(request, attachment: attachment)
    }

    func importSharedDocument(_ url: URL) throws {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let limit = 2 * 1024 * 1024
        guard let data = try handle.read(upToCount: limit + 1), data.count <= limit else {
            throw ConnectionFailure("sharingInvalidFile")
        }
        let result: Page<PlantFile> = try perform(
            ["operation": "addDocument", "name": url.lastPathComponent], attachment: data
        )
        if result.status != 201 { throw ConnectionFailure(result.error == "invalidMedia" ? "sharingInvalidFile" : result.error ?? "storageUnavailable") }
    }

    func browseFolder(_ id: String? = nil, page: Int = 1, search: String = "",
                      foldersOnly: Bool = false, archived: Bool = false, sort: String = "newest",
                      format: String = "") throws -> Page<FolderEntry> {
        var request: [String: Any] = ["operation": "browseFolder", "page": page, "search": search,
                                      "foldersOnly": foldersOnly, "archived": archived, "sort": sort, "format": format]
        request["folderId"] = id
        return try perform(request)
    }

    func saveFolder(_ folder: LocalFolder? = nil, name: String, parentId: String? = nil) throws -> Page<LocalFolder> {
        var request: [String: Any] = ["operation": "saveFolder", "name": name]
        request["parentId"] = parentId
        if let folder {
            request["id"] = folder.id
            request["version"] = folder.version
        }
        return try perform(request)
    }

    func deleteFolder(_ folder: LocalFolder) throws -> Page<LocalFolder> {
        try perform(["operation": "deleteFolder", "id": folder.id, "version": folder.version])
    }

    func moveDocument(id: String, fromFolderId: String?, folderId: String?) throws -> Page<PlantFile> {
        var request = ["operation": "moveDocument", "id": id]
        request["fromFolderId"] = fromFolderId
        request["folderId"] = folderId
        return try perform(request)
    }

    func moveDocuments(ids: [String], fromFolderId: String?, folderId: String?, archived: Bool) throws -> Page<PlantFile> {
        var request: [String: Any] = ["operation": "moveDocuments", "ids": ids, "archived": archived]
        request["fromFolderId"] = fromFolderId
        request["folderId"] = folderId
        return try perform(request)
    }

    func setDocumentsArchived(ids: [String], folderId: String?, archived: Bool) throws -> Page<PlantFile> {
        var request: [String: Any] = ["operation": "setDocumentsArchived", "ids": ids, "archived": archived]
        request["folderId"] = folderId
        return try perform(request)
    }

    func updateDocumentInfo(_ file: PlantFile, title: String, description: String?, folderId: String?,
                            archived: Bool) throws -> Page<PlantFile> {
        var request: [String: Any] = [
            "operation": "updateDocumentInfo", "id": file.id, "metadataVersion": file.metadataVersion,
            "title": title, "archived": archived
        ]
        request["description"] = description
        request["folderId"] = folderId
        return try perform(request)
    }

    func documentVersions(id: String, page: Int = 1) throws -> Page<PlantFile> {
        try perform(["operation": "documentVersions", "id": id, "page": page])
    }

    func deleteDocument(id: String, folderId: String?) throws -> Page<PlantFile> {
        var request = ["operation": "deleteDocument", "id": id]
        request["folderId"] = folderId
        return try perform(request)
    }

    func replaceDocument(id: String, name: String, data: Data, folderId: String?) throws -> Page<PlantFile> {
        var request = ["operation": "replaceDocument", "id": id, "name": name]
        request["folderId"] = folderId
        return try perform(request, attachment: data)
    }

    func addDocument(name: String, data: Data, folderId: String? = nil) throws -> Page<PlantFile> {
        var request = ["operation": "addDocument", "name": name]
        request["folderId"] = folderId
        return try perform(request, attachment: data)
    }

    func files(for target: PhotoTarget, page: Int = 1, photosOnly: Bool = false) throws -> Page<PlantFile> {
        try fileRequest(["operation": "listDocuments", "page": page, "photosOnly": target.photosOnly || photosOnly],
                        target: target)
    }

    func photoLibrary(page: Int = 1, search: String = "", target: PhotoTarget? = nil) throws -> Page<PlantFile> {
        try fileRequest(["operation": "photoLibrary", "page": page, "search": search], target: target)
    }

    func addPhoto(name: String, data: Data, target: PhotoTarget? = nil) throws -> Page<PlantFile> {
        try fileRequest(["operation": "addPhoto", "name": name], target: target, attachment: data)
    }

    func attachPhoto(to target: PhotoTarget, documentId: String) throws -> Page<PlantFile> {
        try fileRequest(["operation": "attachPhoto", "documentId": documentId], target: target)
    }

    private func fileRequest(_ fields: [String: Any], target: PhotoTarget?, attachment: Data? = nil) throws -> Page<PlantFile> {
        var request = fields
        switch target {
        case .plant(let id): request["plantId"] = id
        case .strain(let id): request["strainId"] = id
        case .location(let type, let id):
            request["locationType"] = type.rawValue
            request["locationId"] = id
        case nil: break
        }
        return try perform(request, attachment: attachment)
    }

    func exportDocument(id: String) throws -> ConnectedMedia.Copy {
        try export(["operation": "exportDocument", "id": id])
    }

    func exportReport(screen: String, id: String, search: String, period: ActivityPeriod? = nil) throws -> ConnectedMedia.Copy {
        var request: [String: Any] = ["operation": "exportReport", "screen": screen, "id": id, "search": search]
        if screen == "dailyActivity" { try (period ?? ActivityPeriod(id: id)).apply(to: &request) }
        if screen == "overview" {
            request["format"] = "csv"
            period?.apply(to: &request)
        }
        return try export(request)
    }

    func overviewPdf(screen: String = "overview", id: String, period: ActivityPeriod? = nil) throws -> OverviewPdf {
        var request: [String: Any] = ["operation": "exportReport", "screen": screen, "id": id]
        if screen == "overview" {
            period?.apply(to: &request)
        } else {
            request["format"] = "pdf"
        }
        let result: SiteResult = try perform(request)
        guard result.status == 200, let report = result.overviewPdf else {
            throw ConnectionFailure(result.error ?? "fileUnavailable")
        }
        return report
    }

    private func export(_ request: [String: Any]) throws -> ConnectedMedia.Copy {
        let result: WorkspaceResult = try perform(request)
        guard result.status == 200, let file = result.data.first?.file else {
            throw ConnectionFailure(result.error ?? "fileUnavailable")
        }
        return file
    }

    func openDocument(id: String) throws -> PlantFile {
        let reply: Page<PlantFile> = try perform(["operation": "openDocument", "id": id])
        guard reply.status == 200, let file = reply.data.first, file.id == id, file.path != nil else {
            throw ConnectionFailure(reply.error ?? "fileUnavailable")
        }
        return file
    }

    func fileURL(id: String) throws -> URL {
        guard let path = try openDocument(id: id).path else { throw CocoaError(.fileReadNoSuchFile) }
        return URL(fileURLWithPath: path)
    }

    func backup(_ file: URL, restore: Bool, password: String, previous: Bool = false) throws -> String? {
        try ensureDirectory()
        let operation = restore ? "restore" : (previous ? "previous" : "export")
        return try runBackup(file, operation: operation, password: previous ? "" : password, row: BackupCounts.self).error
    }

    func verifyBackup(_ file: URL, password: String) throws -> BackupCounts {
        let reply = try runBackup(file, operation: "verify", password: password, row: BackupCounts.self)
        guard reply.status == 200, reply.error == nil, let counts = reply.data.first else {
            throw ConnectionFailure(reply.error ?? "backupInvalid")
        }
        return counts
    }

    func schedule(_ operation: String, password: String = "", destination: URL? = nil) throws -> BackupSchedule {
        if operation != "scheduleStatus" { try ensureDirectory() }
        let reply = try runBackup(destination ?? directory, operation: operation, password: password, row: BackupSchedule.self)
        guard reply.status == 200, reply.error == nil, let state = reply.data.first else {
            throw ConnectionFailure(reply.error ?? "storageUnavailable")
        }
        return state
    }

    private func runBackup<Row>(
        _ file: URL, operation: String, password: String, row: Row.Type
    ) throws -> Page<Row> {
        let request = ["operation": operation, "password": password]
        let json = String(decoding: try JSONEncoder().encode(request), as: UTF8.self)
        guard let bytes = cana_v1_backup(directory.path, file.path, json, { _ in Task.isCancelled ? 1 : 0 }, nil)
        else { throw CocoaError(.fileReadUnknown) }
        defer { cana_v1_free(bytes) }
        return try JSONDecoder().decode(Page<Row>.self, from: Data(bytes: bytes, count: strlen(bytes)))
    }

    private func perform<Row>(_ request: [String: Any], attachment: Data? = nil) throws -> Page<Row> {
        try ensureDirectory()
        let json = String(decoding: try JSONSerialization.data(withJSONObject: request), as: UTF8.self)
        let bytes: UnsafeMutablePointer<CChar>?
        if let attachment {
            guard (1...Self.maxPhotoBytes).contains(attachment.count) else {
                return Page(status: 422, data: [], error: "invalidMedia", hasNext: false)
            }
            bytes = attachment.withUnsafeBytes { buffer in
                cana_v1_profile(directory.path, nil, json, buffer.bindMemory(to: UInt8.self).baseAddress,
                                Int32(buffer.count), { _ in Task.isCancelled ? 1 : 0 }, nil)
            }
        } else {
            bytes = cana_v1_execute(directory.path, json, { _ in Task.isCancelled ? 1 : 0 }, nil)
        }
        guard let bytes else { throw CocoaError(.fileReadUnknown) }
        defer { cana_v1_free(bytes) }
        return try JSONDecoder().decode(Page<Row>.self, from: Data(bytes: bytes, count: strlen(bytes)))
    }

    private func ensureDirectory() throws {
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700]
        )
    }
}
