import CanabicultarrEngine
import Foundation
import Observation
#if os(iOS)
import UIKit
#else
import SystemConfiguration
#endif

enum NativeLanguage: String, CaseIterable {
    case system, fr, en

    var title: String {
        switch self {
        case .system: "appLanguageSystem"
        case .fr: "appLanguageFrench"
        case .en: "appLanguageEnglish"
        }
    }

    private static let systemCode = Locale.preferredLanguages.first?.hasPrefix("fr") == true ? "fr" : "en"

    var code: String { self == .system ? Self.systemCode : rawValue }

    var locale: Locale {
        switch self {
        case .system: .autoupdatingCurrent
        case .fr: Locale(identifier: "fr_FR")
        case .en: Locale(identifier: "en_US")
        }
    }
}

// Observe reads even inside label() and existing sheets without recreating their navigation or session.
@Observable
final class LanguagePreference: Sendable {
    static let shared = LanguagePreference()
    private let key: String

    init(key: String = "nativeLanguage") { self.key = key }

    var selection: NativeLanguage {
        get {
            access(keyPath: \.selection)
            return NativeLanguage(rawValue: UserDefaults.standard.string(forKey: key) ?? "") ?? .system
        }
        set {
            withMutation(keyPath: \.selection) { UserDefaults.standard.set(newValue.rawValue, forKey: key) }
        }
    }
}

var appLanguage: String { LanguagePreference.shared.selection.code }
var appLocale: Locale { LanguagePreference.shared.selection.locale }

extension Date {
    func appFormatted(date: FormatStyle.DateStyle = .abbreviated, time: FormatStyle.TimeStyle = .shortened) -> String {
        formatted(FormatStyle(date: date, time: time, locale: appLocale))
    }
}

// Resolving ProcessInfo.hostName can block the pairing form without a network.
@MainActor
func pairingDeviceName() -> String {
    #if os(iOS)
    let name = UIDevice.current.name
    let fallback = UIDevice.current.model
    #else
    let name = SCDynamicStoreCopyLocalHostName(nil) as String? ?? ""
    let fallback = "Mac"
    #endif
    let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
    return (1...80).contains(trimmed.utf16.count) ? trimmed : fallback
}

func workspaceURL(origin: String, path: String?) -> URL? {
    guard let path, path.range(of: #"\A(?:/[a-z-]+)+(?:/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})?\z"#, options: .regularExpression) != nil,
          origin.range(of: #"\Ahttps://(?:[a-zA-Z0-9._-]+|\[[0-9a-fA-F:]+\])(?::[0-9]{1,5})?/?\z"#,
                       options: .regularExpression) != nil,
          var components = URLComponents(string: origin), (1...65535).contains(components.port ?? 443) else { return nil }
    components.path = path
    return components.url
}

struct ConnectionState: Decodable, Sendable {
    let origin: String
    let expiresAt: String
    let sites: [String]
    let pending: Int
    let pendingBreakdown: [String: Int]
    let truncated: Bool
    let error: String?
    let issue: String?
    let accepted: Bool
    let journal: ConnectedJournal?
    let media: ConnectedMedia?
    let stock: ConnectedStock?
    let workspaceEnabled: Bool?

    var canUseWorkspace: Bool { workspaceEnabled == true && error == nil }
}

struct StockAction: Encodable, Sendable {
    let kind: String
    var id: String?
    var version: Int64?
    var quantity: String?
    var attempts: Int64?
    var proof, backupPassword, locationId, locationName: String?
}

struct ConnectedStock: Decodable, Sendable {
    struct Choice: Decodable, Identifiable, Sendable {
        let id, name: String
    }

    struct Balance: Decodable, Identifiable, Sendable {
        let id, label: String
        let version: Int64
    }

    struct Availability: Decodable, Sendable {
        struct Item: Decodable, Identifiable, Sendable {
            let id, title, breakdown: String
            let depleted: Bool
        }

        let items: [Item]
        let depletedCount, locationCount: Int
    }

    struct Draft: Decodable, Identifiable, Sendable {
        let id: String
        let attempts: Int64
        let paused: Bool
        let label, kind, quantity, previous, error: String?
        let version: Int64?
    }

    struct Transfer: Decodable, Sendable {
        let kind, id: String
        let projection: String?
        let version: Int64
        let incoming, duplicates: Int
        let conflict, createItem, completed: Bool
        let proof, locationId, locationName: String?
    }

    let sharedStock, localItems, importLocations: [Choice]
    let importsTruncated: Bool
    let enabled, truncated, canCopy, canUpload: Bool
    let transfer: Transfer?
    let balances: [Balance]?
    let availability: Availability?
    let drafts: [Draft]
}

struct MediaAction: Encodable, Sendable {
    let kind: String
    var id: String?
    var version, attempts: Int64?
    var search: String?
    var ids: [String] = []
    var maintenanceType, liters, comment: String?
    var proof, backupPassword, locationId, strainId: String?
    var products: [Dose] = []

    struct Dose: Encodable, Sendable {
        let itemId, balanceId, dose: String
    }
}

struct ConnectedMedia: Decodable, Sendable {
    struct Entry: Decodable, Identifiable, Sendable {
        let id, name: String
        let facts: [Fact]

        var reference: String {
            facts.first { $0.label == "catalogReference" }?.value ?? "#" + String(id.prefix(8))
        }
    }

    struct Fact: Decodable, Sendable {
        let label: String
        let value: String?
        let terms: [String]
        let time: Int64?

        func text(locale: Locale = appLocale, translate: (String) -> String) -> String {
            let date = time.map {
                Date(timeIntervalSince1970: Double($0) / 1000)
                    .formatted(.dateTime.day().month().year().hour().minute().locale(locale))
            }
            return ([value, date].compactMap { $0 } + terms.map(translate)).joined(separator: " · ")
        }
    }

    struct Plant: Decodable, Identifiable, Sendable {
        let id, label: String
        let version: Int64
        let canMaintain, canWater, canAttach, canCopy: Bool
        let accessLabels: [String]
        let pendingCount, pausedCount: Int
        let category: String
        let stageDueAt: Int64?
        let isStageDue: Bool
        let scheduleGroup: String?
        let wateringDue: Bool
        let facts: [Fact]
        let waterLiters: String?
        let products: [Product]
        let strainId, locationId: String?

        var nextAction: Fact? { facts.first { $0.label == "nextStageAction" } }

        var wateringPlan: Fact? {
            wateringDue ? facts.first { $0.label == "plannedWatering" } : nil
        }

        var detailFacts: [Fact] { facts.filter { $0.label != "plannedWatering" } }
    }

    struct Product: Decodable, Identifiable, Sendable {
        let id, name, dose, unit: String
        let balances: [Balance]
    }

    struct Balance: Decodable, Identifiable, Sendable {
        let id, name: String
    }

    struct Care: Decodable, Identifiable, Sendable {
        let id: String
        let label, kind, detail, error: String?
        let version: Int64?
        let createdAt, attempts: Int64
        let retryAt: Int64?
        let paused, attached: Bool
    }

    struct Upload: Decodable, Identifiable, Sendable {
        let id: String
        let label, error: String?
        let version, retryAt: Int64?
        let createdAt, attempts: Int64
        let paused: Bool
    }

    struct File: Decodable, Identifiable, Sendable {
        let id, label: String
    }

    struct Copy: Decodable, Sendable {
        enum CodingKeys: String, CodingKey { case name, content }
        let id = UUID()
        let name: String
        let content: Data
    }

    struct Imports: Decodable, Sendable {
        let plants, locations, strains: [ConnectedStock.Choice]
        let truncated: Bool
    }

    struct Transfer: Decodable, Sendable {
        let locationId, strainId: String?
        let attachments: Int?
        let fileBytes: Int?
        let excluded: Int?
        let id, site, strain: String
        let version: Int64
        let incoming, duplicates, stages: Int
        let createSite, createPlant, conflict, completed: Bool
        let proof: String?
    }

    let transfer: Transfer?
    let imports: Imports?
    let strains, locations: [Entry]
    let plants: [Plant]?
    struct Overview: Decodable, Sendable {
        struct Priority: Decodable, Sendable, Identifiable {
            let id, label: String
            let reason: Fact
        }
        let summary: [Fact]
        let priorities: [Priority]
        let remaining: Int
    }

    var overview: Overview?
    let catalogSyncedAt, catalogExpiresAt: Int64?
    let truncated, partial: Bool
    let uploads: [Upload]
    let careDrafts: [Care]
    let files: [File]
    let results: [File]?
    let export: Copy?

    func entry(_ kind: ConnectedDirectoryQuery.Kind, id: String?) -> Entry? {
        guard let id, !id.isEmpty else { return nil }
        return (kind == .strain ? strains : locations).first { $0.id == id }
    }
}

private func connectedSearchTerm(_ search: String) -> String {
    let term = search.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    return term.hasPrefix("#") ? term.dropFirst().trimmingCharacters(in: .whitespacesAndNewlines) : term
}

struct ConnectedPage<Item, Filter: Hashable> {
    let items: [Item]
    let counts: [Filter: Int]
    let dayCounts: [Date: Int]?
    let number, pages, total: Int

    init<Match>(_ matches: [Match], page: Int, counts: [Filter: Int], dayCounts: [Date: Int]? = nil,
                row: (Match) -> Item) {
        let size = 20
        self.counts = counts
        self.dayCounts = dayCounts
        total = matches.count
        pages = max(1, (total + size - 1) / size)
        number = min(max(1, page), pages)
        items = matches.dropFirst((number - 1) * size).prefix(size).map(row)
    }
}

struct ConnectedDirectoryQuery {
    enum Kind: String, Identifiable {
        case strain, location = "plantLocation"

        var id: String { rawValue }
        var prompt: String { self == .strain ? "catalogSearchStrain" : "catalogSearchLocation" }
        var countLabel: String { self == .strain ? "catalogPlants" : "catalogDirectPlants" }

        var filters: [String] {
            let categories = self == .strain
                ? ["trait_indica", "trait_sativa", "trait_hybrid", "trait_triploid", "trait_f1",
                   "trait_feminized", "trait_regular", "trait_auto"]
                : ["journalSite", "catalogRoom", "catalogZone"]
            return ["filterAll", "catalogWithPlants", "catalogNoPlants"] + categories
        }
    }

    struct Result: Identifiable {
        let id, name, reference: String
        let plants: Int
        let terms: [String]
    }

    var page = 1
    var search = "" { didSet { page = 1 } }
    var filter = "filterAll" { didSet { page = 1 } }
    var mostPlants = false { didSet { page = 1 } }

    func results(in entries: [ConnectedMedia.Entry], kind: Kind) -> ConnectedPage<Result, String> {
        let term = connectedSearchTerm(search)
        let category = kind == .strain ? "plantTraits" : "catalogKind"
        var counts: [String: Int] = [:]
        var matches: [(result: Result, name: String)] = []
        for entry in entries {
            let name = entry.name.lowercased()
            let reference = entry.reference
            guard term.isEmpty || name.contains(term) || entry.id.lowercased().contains(term) ||
                    reference.lowercased().contains(term) || entry.facts.contains(where: {
                        $0.label == "catalogParents" && $0.value?.lowercased().contains(term) == true
                    }) else { continue }
            let plants = entry.facts.first { $0.label == kind.countLabel }?.value.flatMap { Int($0) } ?? 0
            let terms = entry.facts.first { $0.label == category }?.terms ?? []
            let occupancy = plants > 0 ? "catalogWithPlants" : "catalogNoPlants"
            counts["filterAll", default: 0] += 1
            counts[occupancy, default: 0] += 1
            for key in terms { counts[key, default: 0] += 1 }
            if filter == "filterAll" || filter == occupancy || terms.contains(filter) {
                let row = Result(id: entry.id, name: entry.name, reference: reference, plants: plants, terms: terms)
                matches.append((row, name))
            }
        }
        matches.sort {
            if mostPlants && $0.result.plants != $1.result.plants { return $0.result.plants > $1.result.plants }
            return $0.name == $1.name ? $0.result.id < $1.result.id : $0.name < $1.name
        }
        return ConnectedPage(matches, page: page, counts: counts) { $0.result }
    }
}

struct ConnectedPlantQuery {
    struct Scope {
        let kind: ConnectedDirectoryQuery.Kind
        let id: String

        func matches(_ plant: ConnectedMedia.Plant) -> Bool {
            (kind == .strain ? plant.strainId : plant.locationId) == id
        }

        func hasPlants(in plants: [ConnectedMedia.Plant]?, excluding plantID: String? = nil) -> Bool {
            plants?.contains { $0.id != plantID && matches($0) } == true
        }

        func entry(in media: ConnectedMedia) -> ConnectedMedia.Entry? {
            guard hasPlants(in: media.plants) else { return nil }
            return media.entry(kind, id: id)
        }
    }

    enum Filter: String, CaseIterable {
        case all = "filterAll", active = "filterActive", planned, maturation, due = "filterStageDue"
        case week = "connectedWeek", later = "connectedLater", watering = "connectedWatering"

        static let shortcuts: [Self] = [.due, .week, .later, .watering]
    }

    var page = 1
    var search = "" { didSet { page = 1 } }
    var filter = Filter.all {
        didSet {
            page = 1
            if filter == .watering { schedule = nil }
            if filter == .due || filter == .week || filter == .later { byDeadline = true }
        }
    }
    var byDeadline = false { didSet { page = 1 } }
    var schedule: ScheduleQuery? { didSet { page = 1 } }

    mutating func toggle(_ shortcut: Filter) {
        filter = filter == shortcut ? .all : shortcut
    }

    func results(in plants: [ConnectedMedia.Plant], calendar: Calendar = .current) -> ConnectedPage<ConnectedMedia.Plant, Filter> {
        let term = connectedSearchTerm(search)
        let available = filter != .watering && plants.contains { $0.scheduleGroup != nil && $0.stageDueAt != nil }
        let starts = available ? schedule?.dayStarts(calendar: calendar) ?? [] : []
        var days = Dictionary(uniqueKeysWithValues: starts.dropLast().map { ($0, 0) })
        let selected = schedule?.selectedDay.map { calendar.startOfDay(for: $0) }
        var counts: [Filter: Int] = [:]
        var matches: [(plant: ConnectedMedia.Plant, name: String)] = []
        for plant in plants {
            let name = plant.label.lowercased()
            guard term.isEmpty || name.contains(term) || plant.id.lowercased().contains(term) ||
                    plant.facts.contains(where: {
                        ($0.label == "strain" || $0.label == "plantLocation") && $0.value?.lowercased().contains(term) == true
                    }) else { continue }
            counts[.all, default: 0] += 1
            let category: Filter? = switch plant.category {
            case "active": .active
            case "planned": .planned
            case "maturation": .maturation
            default: nil
            }
            if let category { counts[category, default: 0] += 1 }
            let deadline = plant.scheduleGroup.flatMap(Filter.init(rawValue:))
            if let deadline { counts[deadline, default: 0] += 1 }
            if plant.wateringDue { counts[.watering, default: 0] += 1 }
            guard filter == .all || filter == category || filter == deadline ||
                    (filter == .watering && plant.wateringDue) else { continue }
            if !days.isEmpty {
                guard deadline != nil, let due = plant.stageDueAt else { continue }
                let day = calendar.startOfDay(for: Date(timeIntervalSince1970: Double(due) / 1000))
                guard days[day] != nil else { continue }
                days[day, default: 0] += 1
                if let selected, day != selected { continue }
            }
            matches.append((plant, name))
        }
        matches.sort {
            if byDeadline && $0.plant.stageDueAt != $1.plant.stageDueAt {
                return ($0.plant.stageDueAt ?? Int64.max) < ($1.plant.stageDueAt ?? Int64.max)
            }
            return $0.name == $1.name ? $0.plant.id < $1.plant.id : $0.name < $1.name
        }
        return ConnectedPage(matches, page: page, counts: counts, dayCounts: available ? days : nil) { $0.plant }
    }
}

struct ConnectedJournal: Decodable, Sendable {
    struct Site: Decodable, Identifiable, Sendable {
        let id, name: String
    }

    struct Item: Decodable, Identifiable, Sendable {
        let id, title, body: String
        let site, error: String?
        let occurredAt, attempts: Int64
        let retryAt: Int64?
        let paused: Bool

        func action(_ kind: String) -> JournalAction {
            JournalAction(kind: kind, id: id, attempts: attempts)
        }
    }

    let lastSync: Int64
    let lastUpload: Int64?
    let offline: Bool
    let targets: [Site]
    let drafts, entries: [Item]
    let transfer: Transfer?
    let creatingFirstSite: Bool

    struct Transfer: Decodable, Sendable {
        let kind, siteId, site: String
        let incoming, duplicates, conflicts: Int
        let createSite, completed: Bool
        let proof: String?
    }
}

struct JournalAction: Encodable, Sendable {
    let kind: String
    var siteId, title, body, id: String?
    var attempts: Int64?
    var proof, backupPassword: String?
}

struct ConnectionFailure: Error {
    let key: String
    init(_ key: String) { self.key = key }

    var lostWorkspaceAccess: Bool {
        ["sessionExpired", "accessDenied", "unlockFailed", "pairAgain", "keychainError"].contains(key)
    }
}

struct ServerWorkspaceRequest: Encodable, Sendable {
    let screen, id: String
    let page: Int
    let search: String
    let save: Bool
    let values: [String: String]
    let exportFormat, reportAsOf, reportLocale: String?
}

struct ConnectionCommand: Encodable, Sendable {
    let operation: String
    var address: String?
    var link: String?
    var email: String?
    var password: String?
    var label: String?
    var session: String?
    var localOnly = false
    var confirmPending = false
    var journal: JournalAction?
    var media: MediaAction?
    var stock: StockAction?
    var workspace: ServerWorkspaceRequest?
    var photo: Data?

    // Attachment bytes travel separately from the size-limited JSON command.
    private enum CodingKeys: String, CodingKey {
        case operation, address, link, email, password, label, session, localOnly, confirmPending, journal, media, stock, workspace
    }
}

struct ConnectionReply: Decodable, Sendable {
    var origin: String? = nil
    var session: String? = nil
    var state: ConnectionState? = nil
    var record: WorkspaceResult? = nil
    var error: String? = nil
}

struct NativeUpdate: Decodable, Sendable {
    enum Status: String, Decodable, Sendable {
        case available = "serverAboutAvailable"
        case current = "serverAboutCurrent"
        case unknown = "serverAboutUnknown"
        case noRelease = "serverAboutNoRelease"
        case inaccessible = "serverAboutInaccessible"
        case limited = "serverAboutLimited"
        case unavailable = "serverAboutUnavailable"
    }

    let status: Status
    let latest: String?

    private static func fetch(_ installed: String) -> Data? {
        guard let output = cana_v1_check_update(installed) else { return nil }
        defer { cana_v1_free(output) }
        return Data(bytes: output, count: strlen(output))
    }

    static func check(installed: String, request: @escaping @Sendable (String) -> Data? = fetch) async -> Self {
        guard !installed.isEmpty else { return Self(status: .unknown, latest: nil) }
        return await Task.detached(priority: .userInitiated) {
            guard let data = request(installed),
                  let update = try? JSONDecoder().decode(Self.self, from: data)
            else { return Self(status: .unavailable, latest: nil) }
            return update
        }.value
    }
}

protocol SessionStore: Sendable {
    func exists() throws -> Bool
    func save(_ credential: Data, biometric: Bool) throws
    func load(reason: String) async throws -> Data
    func remove() throws
}

struct ConnectionBridge: Sendable {
    let directory: URL

    func call(_ command: ConnectionCommand) throws -> ConnectionReply {
        if command.operation == "refresh" || command.operation == "disconnect" {
            try FileManager.default.createDirectory(
                at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700]
            )
        }
        let input = String(decoding: try JSONEncoder().encode(command), as: UTF8.self)
        let buffer: UnsafeMutablePointer<CChar>?
        if let photo = command.photo {
            guard (1...2_097_152).contains(photo.count) else { throw ConnectionFailure("photoHint") }
            buffer = photo.withUnsafeBytes { bytes in
                cana_v1_connection_photo(directory.path, input, bytes.bindMemory(to: UInt8.self).baseAddress, Int32(bytes.count))
            }
        } else {
            buffer = cana_v1_connection(directory.path, input)
        }
        guard let output = buffer else {
            throw ConnectionFailure("storageUnavailable")
        }
        let count = strlen(output)
        defer {
            memset_s(output, count, 0, count)
            cana_v1_free(output)
        }
        return try JSONDecoder().decode(ConnectionReply.self, from: Data(bytes: output, count: count))
    }
}

// One actor per presentation. The view only receives nonsecret account state.
actor ServerAccount {
    private let store: any SessionStore
    private let call: @Sendable (ConnectionCommand) throws -> ConnectionReply
    private var session: String?
    private var workspaceEnabled = false

    init(store: any SessionStore, call: @escaping @Sendable (ConnectionCommand) throws -> ConnectionReply) {
        self.store = store
        self.call = call
    }

    private func request(_ command: ConnectionCommand) throws -> ConnectionReply {
        let reply = try call(command)
        if let key = reply.error { throw ConnectionFailure(key) }
        return reply
    }

    func saved() throws -> Bool { try store.exists() }

    func resolve(_ input: String, pairing: Bool) throws -> String {
        let preview = try request(ConnectionCommand(
            operation: "resolve", address: pairing ? nil : input, link: pairing ? input : nil
        ))
        guard let origin = preview.origin else { throw ConnectionFailure("invalidLink") }
        return origin
    }

    func connect(input: String, pairing: Bool, email: String, password: String, label: String, biometric: Bool) throws -> ConnectionState {
        guard session == nil, try !store.exists() else { throw ConnectionFailure("deviceConflict") }
        try Task.checkCancellation()
        let reply = try request(ConnectionCommand(
            operation: "connect", address: pairing ? nil : input, link: pairing ? input : nil,
            email: pairing ? nil : email, password: pairing ? nil : password, label: label
        ))
        guard let credential = reply.session else { throw ConnectionFailure("invalidServerResponse") }
        do {
            try Task.checkCancellation()
            try store.save(Data(credential.utf8), biometric: biometric)
        } catch {
            // The token already exists on the server. Revoke it even if the screen was closed.
            do {
                _ = try request(ConnectionCommand(operation: "revokeUnstored", session: credential))
            } catch {
                throw ConnectionFailure("unsavedConnection")
            }
            throw error
        }
        session = credential
        return try refresh()
    }

    func unlock(reason: String) async throws -> ConnectionState {
        let data = try await store.load(reason: reason)
        try Task.checkCancellation()
        guard let credential = String(data: data, encoding: .utf8), !credential.isEmpty else {
            throw ConnectionFailure("unlockFailed")
        }
        session = credential
        return try refresh()
    }

    func refresh(_ journal: JournalAction? = nil, media: MediaAction? = nil, photo: Data? = nil, stock: StockAction? = nil) throws -> ConnectionState {
        try Task.checkCancellation()
        guard let session else { throw ConnectionFailure("unlockFailed") }
        workspaceEnabled = false
        let command = ConnectionCommand(operation: "refresh", session: session, journal: journal, media: media, stock: stock, photo: photo)
        guard let state = try request(command).state else {
            throw ConnectionFailure("invalidServerResponse")
        }
        workspaceEnabled = state.canUseWorkspace
        return state
    }

    func workspace(screen: String, id: String, page: Int, search: String, values: [String: String]?,
                   photo: Data? = nil, exportFormat: String? = nil, reportAsOf: String? = nil) throws -> WorkspaceResult {
        try Task.checkCancellation()
        guard let session else { throw ConnectionFailure("unlockFailed") }
        guard workspaceEnabled else { throw ConnectionFailure("accessDenied") }
        guard WorkspacePanel.isConnected(screen) else { throw ConnectionFailure("invalidRequest") }
        if screen == "serverUploadImage", let values {
            guard values == ["photo": ""], let photo, (1...2_097_152).contains(photo.count)
            else { throw ConnectionFailure("photoHint") }
        } else if photo != nil {
            throw ConnectionFailure("invalidRequest")
        }
        if exportFormat != nil || reportAsOf != nil {
            let file = screen == "serverFile" && exportFormat == "file" && !id.isEmpty
            let report = WorkspacePanel.serverReports.contains(screen) && (exportFormat == "csv" || exportFormat == "pdf")
            guard file || report, !id.isEmpty || reportAsOf == "refresh",
                  page == 1, search.isEmpty, values == nil, reportAsOf?.isEmpty == false
            else { throw ConnectionFailure("invalidRequest") }
        }
        let query = ServerWorkspaceRequest(screen: screen, id: id, page: page, search: search,
                                           save: values != nil, values: values ?? [:], exportFormat: exportFormat,
                                           reportAsOf: reportAsOf, reportLocale: exportFormat == nil ? nil : appLanguage)
        do {
            let command = ConnectionCommand(operation: "workspace", session: session, workspace: query, photo: photo)
            guard let result = try request(command).record else { throw ConnectionFailure("invalidServerResponse") }
            if result.status == 401 || result.status == 419 { throw ConnectionFailure("sessionExpired") }
            if result.status == 403 { throw ConnectionFailure("accessDenied") }
            if let error = result.error { throw ConnectionFailure(error) }
            if let exportFormat {
                if exportFormat == "pdf", reportAsOf == "refresh", let pdf = result.overviewPdf {
                    guard result.status == 200, result.panel == nil, result.data.isEmpty, !pdf.pages.isEmpty
                    else { throw ConnectionFailure("fileUnavailable") }
                    return result
                }
                guard result.status == 200, result.panel == nil, result.data.count == 1,
                      let file = result.data.first?.file, !file.content.isEmpty
                else { throw ConnectionFailure("fileUnavailable") }
                if exportFormat == "file" {
                    let allowed = ["jpg", "png", "webp", "pdf", "txt", "csv"]
                    guard allowed.contains(where: { file.name == "Canabicultarr-\(id).\($0)" })
                    else { throw ConnectionFailure("fileUnavailable") }
                } else if !file.name.hasSuffix("." + exportFormat) {
                    throw ConnectionFailure("fileUnavailable")
                }
            } else if let panel = result.panel {
                let guest = screen.hasPrefix("guest") || (screen == "serverHome" && panel.title == "guestHome")
                let prefix = guest ? "guest" : "server"
                guard !guest || panel.webPath?.isEmpty != false,
                      !panel.canExport || ((screen == "serverFile" || WorkspacePanel.serverReports.contains(screen)) && panel.reportAsOf?.isEmpty == false),
                      panel.rows.allSatisfy({ $0.screen.isEmpty || $0.screen.hasPrefix(prefix) })
                else { throw ConnectionFailure("invalidServerResponse") }
            }
            return result
        } catch let failure as ConnectionFailure {
            if failure.lostWorkspaceAccess { workspaceEnabled = false }
            throw failure
        }
    }

    func disconnect(localOnly: Bool, confirmPending: Bool) throws {
        if let session {
            _ = try request(ConnectionCommand(
                operation: "disconnect", session: session, localOnly: localOnly, confirmPending: confirmPending
            ))
        } else if !localOnly {
            throw ConnectionFailure("unlockFailed")
        }
        try store.remove()
        lock()
    }

    func lock() {
        workspaceEnabled = false
        session = nil
    }
}
