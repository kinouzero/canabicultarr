import Foundation

@MainActor
struct ServerSync {
    let directory: URL
    let store: KeychainStore

    private func comparedDay(_ panel: WorkspacePanel, by key: KeyPath<WorkspaceRow, String>,
                             _ first: String, _ second: String) -> Bool {
        let series = panel.rows.filter { $0.readingTrend != nil }
        guard !panel.canExport, panel.reportAsOf?.isEmpty != false,
              series.map({ $0[keyPath: key] }) == [first, second],
              let high = series[0].readingTrend, let low = series[1].readingTrend,
              high.count == low.count, high.compactMap({ $0 }) == [1], low.compactMap({ $0 }) == [0]
        else { return false }
        return high.firstIndex(of: 1) == low.firstIndex(of: 0)
    }

    private func checkGuestWorkspace(_ account: ServerAccount) async throws -> String {
        func open(_ screen: String, _ id: String = "") async throws -> WorkspacePanel? {
            try await account.workspace(screen: screen, id: id, page: 1, search: "", values: nil).panel
        }
        guard let home = try await open("serverHome"), home.title == "guestHome",
              let plants = home.rows.first(where: { $0.screen == "guestPlants" }),
              let list = try await open(plants.screen, plants.id),
              let add = list.rows.first(where: { $0.screen == "guestNewPlant" }),
              let creation = try await open(add.screen, add.id),
              creation.fields.first(where: { $0.key == "quantity" })?.isCount == true,
              list.rows.filter({ $0.screen == "guestPlant" }).count == 1,
              let plant = list.rows.first(where: { $0.screen == "guestPlant" }) else { return "incorrect guest scope" }

        guard let overview = try await open("guestOverview"), overview.canExport,
              let pdf = try await account.workspace(screen: "guestOverview", id: "", page: 1, search: "",
                  values: nil, exportFormat: "pdf", reportAsOf: overview.reportAsOf).overviewPdf,
              !pdf.pages.isEmpty, pdf.filename.hasSuffix(".pdf"),
              let csv = try await account.workspace(screen: "guestOverview", id: "", page: 1, search: "",
                  values: nil, exportFormat: "csv", reportAsOf: overview.reportAsOf).data.first?.file,
              csv.name.hasSuffix(".csv"), !csv.content.isEmpty,
              let week = try await open("guestPlanningWeek"),
              week.rows.filter({ $0.screen == "guestPlanningDay" }).count == 7
        else { return "incorrect guest reports" }

        guard let batch = list.rows.first(where: { $0.screen == "guestBatch" }),
              let actions = try await open(batch.screen, batch.id),
              let move = actions.rows.first(where: { $0.screen == "guestMove" }),
              let choices = try await account.workspace(screen: move.screen, id: move.id, page: 1, search: "Flora", values: nil).panel,
              let toggle = choices.fields.first(where: { $0.key == "plant_" + plant.id }),
              toggle.label == "plantLabel", toggle.subject == plant.name,
              !choices.selectionReady([:]), choices.selectionReady([toggle.key: "true"]) else { return "incorrect guest batch" }

        // Reopen the parent after each save and leave the sample unchanged for the offline tests.
        for (original, renamed) in [("Flora", "Flora 2"), ("Flora 2", "Flora")] {
            guard let detail = try await open(plant.screen, plant.id),
                  let edit = detail.rows.first(where: { $0.screen == "guestEditPlant" }),
                  let form = try await open(edit.screen, edit.id),
                  form.fields.first(where: { $0.key == "name" })?.value == original else { return "missing guest edit" }
            let values = Dictionary(uniqueKeysWithValues: form.fields.map { ($0.key, form.submittedValue($0, draft: ["name": renamed])) })
            let saved = try await account.workspace(screen: edit.screen, id: edit.id, page: 1, search: "", values: values)
            guard saved.status == 200, saved.panel == nil else { return "guest edit failed" }
        }
        return "ok"
    }

    // Every step starts in a new process. Only Keychain and the normal profile persist.
    func check(_ step: String, link: String? = nil) async throws -> String {
        let source = Sites(directory: directory)
        let account = ServerAccount(store: store, call: ConnectionBridge(directory: directory).call)
        if step == "pair" || step == "journal-pair" {
            guard let link else { return "missing link" }
            guard try await source.execute(create: "Standalone").status == 201 else { return "local setup failed" }
            let origin = try await account.resolve(link, pairing: true)
            let state = try await account.connect(
                input: link, pairing: true, email: "", password: "",
                label: step == "journal-pair" ? "iPhone" : pairingDeviceName(), biometric: false
            )
            guard state.origin == origin, state.sites == ["Remote"], try store.exists() else {
                return state.error ?? "pairing failed"
            }
            if step == "journal-pair" {
                return state.journal?.targets.map(\.name) == ["Remote"] ? "ok" : "incorrect site scope"
            }
            let loaded = try await account.refresh(stock: StockAction(kind: "load"))
            return loaded.stock?.balances?.count == 1 ? "ok" : "missing remote balance"
        }

        let state = try await account.unlock(reason: "Native acceptance test")
        let revoked = step == "revoked" || step == "journal-revoked"
        if !revoked, let error = state.error { return error }
        switch step {
        case "guest-workspace":
            guard state.canUseWorkspace else { return "missing guest workspace grant" }
            return try await checkGuestWorkspace(account)
        case "workspace":
            guard state.canUseWorkspace else { return "missing workspace grant" }
            let home = try await account.workspace(screen: "serverHome", id: "", page: 1, search: "", values: nil)
            guard home.panel?.rows.contains(where: { $0.screen == "serverAccount" }) == true else {
                return "missing account link"
            }
            let mail = try await account.workspace(screen: "serverConnection", id: "mail", page: 1, search: "", values: nil)
            guard mail.panel?.webPath == "/settings/connections/email" else { return "invalid mail destination" }
            // Follow real links and submit the optional fields unchanged on both paired devices.
            func open(_ screen: String, _ id: String = "", search: String = "") async throws -> WorkspacePanel? {
                try await account.workspace(screen: screen, id: id, page: 1, search: search, values: nil).panel
            }
            func confirm(_ action: WorkspaceRow) async throws -> Bool {
                guard let form = try await open(action.screen, action.id),
                      form.fields.count == 1, form.fields.first?.key == "confirm",
                      form.fields.first?.value == "false" else { return false }
                let result = try await account.workspace(screen: action.screen, id: action.id, page: 1, search: "",
                                                         values: ["confirm": "true"])
                return result.status == 200
            }
            guard home.panel?.rows.contains(where: { $0.screen == "serverLocations" }) == true,
                  let site = try await open("serverLocations")?.rows.first(where: { $0.screen == "serverLocation" }),
                  let sitePanel = try await open(site.screen, site.id),
                  let rooms = sitePanel.rows.first(where: { $0.screen == "serverRooms" }),
                  let create = try await open(rooms.screen, rooms.id)?.rows.first(where: { $0.screen == "serverAddRoom" }),
                  let form = try await open(create.screen, create.id) else { return "missing room editor" }
            let name = "Room " + UUID().uuidString
            var values = Dictionary(uniqueKeysWithValues: form.fields.map { ($0.key, $0.value) })
            values["name"] = name
            let saved = try await account.workspace(screen: create.screen, id: create.id, page: 1, search: "", values: values)
            guard saved.status == 200,
                  let room = try await open(rooms.screen, rooms.id, search: name)?.rows.first(where: {
                      $0.screen == "serverLocation" && $0.name == name && $0.detail.hasPrefix("R-")
                  }) else { return "missing saved room or generated code" }

            guard home.panel?.rows.contains(where: { $0.screen == "serverMonitoring" }) == true,
                  let monitoring = try await open("serverMonitoring"),
                  monitoring.rows.contains(where: { $0.screen == "serverChannels" }),
                  monitoring.rows.contains(where: { $0.screen == "serverFavorites" }),
                  let channels = try await open("serverChannels")?.rows.filter({ $0.screen == "serverChannel" }),
                  let example = channels.first(where: { $0.name.hasPrefix("Example channel") }),
                  let reference = channels.first(where: { $0.name.hasPrefix("Reference channel") }),
                  let channel = try await open(example.screen, example.id),
                  let favorites = try await open("serverFavorites") else { return "missing monitoring channels" }

            // The first paired client adds the channel, the second removes it.
            let pinned = favorites.rows.contains { $0.screen == "serverChannel" && $0.id == example.id }
            let action = pinned ? "serverUnpinChannel" : "serverPinChannel"
            guard let favorite = channel.rows.first(where: { $0.screen == action && $0.id == example.id }),
                  try await confirm(favorite), let refreshed = try await open("serverFavorites"),
                  refreshed.rows.filter({ $0.screen == "serverChannel" }).map(\.id) == (pinned ? [] : [example.id])
            else { return "favorite change not saved" }

            guard channel.rows.contains(where: { $0.screen == "serverCompareChannels" && $0.id == example.id }),
                  let pair = try await open("serverCompareChannels", example.id)?.rows.first(where: {
                      $0.screen == "serverCompareDay" && $0.id == example.id + ":" + reference.id
                  }), let comparison = try await open(pair.screen, pair.id),
                  comparedDay(comparison, by: \.name, "Example channel", "Reference channel")
            else { return "incorrect channel comparison" }

            guard channel.rows.contains(where: { $0.screen == "serverTrendDay" && $0.id == example.id }),
                  let trend = try await open("serverTrendDay", example.id), trend.canExport, let cutoff = trend.reportAsOf,
                  let previousLink = trend.rows.first(where: {
                      $0.screen == "serverPreviousDay" && $0.id == example.id + ":" + cutoff
                  }),
                  let previous = try await open(previousLink.screen, previousLink.id),
                  comparedDay(previous, by: \.label, "serverCurrentPeriod", "serverPreviousPeriod"),
                  previous.rows.contains(where: { $0.label == "serverPairedIntervals" && $0.detail == "1" }),
                  previous.rows.contains(where: { $0.label == "serverMeanDelta" && $0.detail == "2 °C" })
            else { return "incorrect previous period" }

            // Only remove the room just added. Each change issues fresh assignment revisions.
            guard let device = channel.rows.first(where: { $0.screen == "serverDevice" }),
                  let places = try await open(device.screen, device.id)?.rows.first(where: { $0.screen == "serverDeviceLocations" }),
                  let original = try await open(places.screen, places.id),
                  original.rows.filter({ $0.screen == "serverLocation" }).map(\.id) == [site.id],
                  let picker = original.rows.first(where: { $0.screen == "serverChooseDeviceLocation" }),
                  let attach = try await open(picker.screen, picker.id, search: name)?.rows.first(where: {
                      $0.screen == "serverAttachLocation" && $0.label == "serverRoom" && $0.name.hasSuffix(name)
                  }), try await confirm(attach) else { return "room assignment failed" }
            guard let updated = try await open(places.screen, places.id),
                  Set(updated.rows.filter({ $0.screen == "serverLocation" }).map(\.id)) == [site.id, room.id],
                  let detach = updated.rows.first(where: { $0.screen == "serverDetachLocation" && $0.name == attach.name }),
                  try await confirm(detach), let restored = try await open(places.screen, places.id),
                  restored.rows.filter({ $0.screen == "serverLocation" }).map(\.id) == [site.id]
            else { return "incorrect device locations after room change" }
            // The iPhone hides these dashboard tiles. The iPad restores them for this account.
            guard let tiles = sitePanel.rows.first(where: { $0.screen == "serverLocationChannels" }),
                  let tilePanel = try await open(tiles.screen, tiles.id),
                  tilePanel.rows.filter({ $0.screen == "serverChannel" }).count == (pinned ? 0 : 2),
                  let toggle = tilePanel.rows.first(where: {
                      $0.screen == (pinned ? "serverResetLocationChannels" : "serverHideLocationChannels")
                  }), try await confirm(toggle),
                  let changed = try await open(tiles.screen, tiles.id),
                  changed.rows.filter({ $0.screen == "serverChannel" }).count == (pinned ? 2 : 0)
            else { return "dashboard tiles did not follow account preferences" }
        case "resources-private":
            let result = try await account.refresh(media: MediaAction(kind: "findFiles"))
            guard result.stock == nil, result.media?.results?.isEmpty == true else { return "private items exposed" }
        case "resources":
            let result = try await account.refresh(media: MediaAction(kind: "findFiles", search: "report"))
            guard result.stock?.enabled == false, result.stock?.sharedStock.first?.name.contains("3.75 kg") == true,
                  let file = result.media?.results?.first else { return "missing shared items" }
            let copy = try await account.refresh(media: MediaAction(kind: "download", ids: [file.id]))
            guard copy.media?.files.first?.id == file.id, copy.media?.partial == false else { return "file unavailable" }
        case "resources-offline", "resources-files-only":
            if step == "resources-files-only" {
                guard state.stock == nil, state.journal?.offline == false else { return "stock access not revoked" }
            } else if state.stock?.sharedStock.count != 1 { return "missing offline stock" }
            guard let file = state.media?.files.first else { return "missing offline file" }
            let copy = try await account.refresh(media: MediaAction(kind: "export", id: file.id))
            guard copy.media?.export?.name.hasSuffix(".pdf") == true else { return "offline export failed" }
        case "plants-private", "plants-read":
            guard !state.canUseWorkspace else { return "unexpected guest workspace access" }
            let result = try await account.refresh(media: MediaAction(kind: "gallery"))
            guard let plants = result.media?.plants else { return "missing plant list" }
            if step == "plants-private" {
                guard plants.isEmpty else { return "unexpected plant access" }
            } else {
                guard let synced = result.media?.catalogSyncedAt, let expires = result.media?.catalogExpiresAt,
                      synced > 0, expires > synced else { return "missing plant catalog dates" }
                guard plants.count == 1, let plant = plants.first, plant.label == "Flora · Remote",
                      !plant.canMaintain, !plant.canWater, !plant.canAttach, !plant.canCopy,
                      plant.accessLabels == ["plantReadOnly"], plant.pendingCount == 0, plant.pausedCount == 0,
                      plant.facts.contains(where: { $0.label == "strain" && $0.value == "Rose" })
                else { return "incorrect plant scope" }
            }
        case "journal-queue":
            guard let journal = state.journal, journal.offline, let site = journal.targets.first,
                  state.pending == 0 else { return "missing offline journal" }
            let note = JournalAction(kind: "add", siteId: site.id, title: "iPhone", body: "Offline")
            let added = try await account.refresh(note)
            guard added.accepted, added.pending == 1 else { return added.issue ?? "journal note not queued" }
        case "journal-reopen":
            guard state.pending == 1, state.pendingBreakdown == ["pendingNotes": 1],
                  state.journal?.offline == true, state.journal?.drafts.map(\.title) == ["iPhone"] else { return "lost offline note" }
        case "journal-resume":
            guard let journal = state.journal, !journal.offline, state.pending == 0,
                  journal.entries.contains(where: { $0.title == "Computer" && $0.body == "Café" })
            else { return "missing computer reply or unsent note" }
        case "journal-read":
            guard state.pending == 0, state.journal?.entries.map(\.title).sorted() == ["Android", "Computer", "iPhone"]
            else { return "incomplete shared journal" }
        case "queue":
            guard state.journal?.offline == true, let site = state.journal?.targets.first,
                  let balance = state.stock?.balances?.first else { return "missing offline cache" }
            let issue = StockAction(kind: "issue", id: balance.id, version: balance.version, quantity: "2.5")
            let queued = try await account.refresh(stock: issue)
            guard queued.accepted, queued.pending == 1 else { return queued.issue ?? "issue not queued" }
            let note = JournalAction(kind: "add", siteId: site.id, title: "Offline note", body: "Observation")
            let added = try await account.refresh(note)
            guard added.accepted, added.pending == 2 else { return added.issue ?? "note not queued" }
        case "reopen":
            guard state.journal?.offline == true, state.pending == 2,
                  state.pendingBreakdown == ["pendingNotes": 1, "pendingStock": 1],
                  state.journal?.drafts.first?.title == "Offline note", state.stock?.drafts.first?.quantity == "2.5"
            else { return "pending changes missing after update" }
        case "receipt":
            guard let balance = state.stock?.balances?.first else { return "missing balance" }
            let receipt = StockAction(kind: "receipt", id: balance.id, version: balance.version, quantity: "7.5")
            let posted = try await account.refresh(stock: receipt)
            guard posted.accepted, posted.pending == 0 else { return posted.issue ?? "receipt failed" }
        case "conflict", "confirm":
            guard state.pending == 1, state.pendingBreakdown == ["pendingStock": 1],
                  let draft = state.stock?.drafts.first, draft.paused,
                  draft.error == "stockChanged", draft.quantity == "2.5", draft.previous == "100",
                  let version = draft.version else { return "expected a paused issue" }
            if step == "confirm" {
                let retry = StockAction(kind: "retry", id: draft.id, version: version, attempts: draft.attempts)
                let interrupted = try await account.refresh(stock: retry)
                guard interrupted.pending == 1 else { return "lost response discarded the issue" }
            }
        case "synced", "disconnect":
            guard state.pending == 0, state.pendingBreakdown.isEmpty, state.stock?.balances?.count == 1,
                  state.journal?.entries.filter({ $0.title == "Offline note" }).count == 1
            else { return "incomplete sync or duplicate note" }
        case "revoked", "journal-revoked":
            guard state.error == "sessionExpired", state.pending == (step == "revoked" ? 2 : 1), state.sites.isEmpty,
                  state.stock == nil, state.journal == nil, state.media == nil
            else { return "unexpected state after revocation" }
            do {
                try await account.disconnect(localOnly: true, confirmPending: false)
                return "discarded pending changes without confirmation"
            } catch let error as ConnectionFailure where error.key == "deviceConflict" {
                guard try store.exists() else { return "session lost before confirmation" }
            }
        default:
            return "unknown step"
        }
        if revoked || step == "disconnect" {
            try await account.disconnect(localOnly: revoked, confirmPending: state.pending > 0)
            guard try !store.exists(), try await source.execute().data.map(\.name) == ["Standalone"]
            else { return "session retained or local data changed" }
        }
        return "ok"
    }

    #if os(macOS)
    static func runDesktop() async throws {
        let arguments = CommandLine.arguments
        guard arguments.count == 4, let id = UUID(uuidString: arguments[2]) else {
            throw ConnectionFailure("invalidArguments")
        }
        let step = arguments[3]
        let store = KeychainStore(service: "app.canabicultarr.acceptance.\(id.uuidString)")
        let directory = URL.temporaryDirectory.appending(path: "cana-sync-\(id.uuidString)")
        if step == "cleanup" {
            try store.remove()
            if FileManager.default.fileExists(atPath: directory.path) {
                try FileManager.default.removeItem(at: directory)
            }
            return
        }
        if step == "pair" {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false,
                                                    attributes: [.posixPermissions: 0o700])
        }
        let sync = ServerSync(directory: directory, store: store)
        let result = try await sync.check(step, link: step == "pair" ? readLine() : nil)
        guard result == "ok" else { throw ConnectionFailure(result) }
    }
    #endif
}
