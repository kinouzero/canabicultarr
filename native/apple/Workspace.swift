import SwiftUI
import UniformTypeIdentifiers

private extension WorkspacePanel {
    var heading: String { caption(title, using: label) }
}

struct WorkspaceButton: View {
    let sites: Sites
    let screen: String
    var id = ""
    var title = "workspace"
    var symbol = "layoutGrid"
    var removedPlant: Binding<String?>? = nil
    let refresh: () -> Void
    @State private var open = false

    var body: some View {
        Button { open = true } label: {
            Label(label(title), webIcon: symbol)
        }
        .help(label(title))
        .sheet(isPresented: $open, onDismiss: refresh) {
            WorkspaceSheet(source: .local(sites), screen: screen, id: id, removedPlant: removedPlant)
        }
    }
}

enum WorkspaceSource {
    case local(Sites)
    case connected(ServerAccount, origin: String, changed: () -> Void, denied: (String) -> Void)
}

struct WorkspaceSheet: View {
    let source: WorkspaceSource
    let screen, id: String
    var plantIds: [String] = []
    var removedPlant: Binding<String?>? = nil
    var saved: () -> Void = {}
    @State private var path: [WorkspaceRoute] = []
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack(path: $path) {
            WorkspaceScreen(source: source, screen: screen, id: id, root: true, plantIds: plantIds) { _ in
                saved()
                dismiss()
            }
            .workspaceDestinations(source: source, path: $path, root: screen, removedPlant: removedPlant) {
                dismiss()
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, idealWidth: 580, minHeight: 420, idealHeight: 610)
        #endif
    }
}

extension View {
    func workspaceDestinations(source: WorkspaceSource, path: Binding<[WorkspaceRoute]>, root: String,
                               removedPlant: Binding<String?>? = nil, close: @escaping () -> Void) -> some View {
        navigationDestination(for: WorkspaceRoute.self) { route in
            // A writer's home link opens the plant collection, with its granted batch tools in the header.
            let plantDirectory = route.screen == "serverPlants" && route.id.isEmpty && path.wrappedValue.first == route
            WorkspaceScreen(source: source, screen: plantDirectory ? "serverPlantList" : route.screen, id: route.id,
                            includePlantMenu: plantDirectory) { archived in
                guard path.wrappedValue.last == route else { return }
                if case .local = source, route.screen == "removeLocalPlant" {
                    removedPlant?.wrappedValue = String(route.id.prefix { $0 != ":" })
                    close()
                    return
                }
                let levels = route.levelsToClose(in: path.wrappedValue, root: root, archived: archived)
                if levels > path.wrappedValue.count { close() }
                else { path.wrappedValue.removeLast(levels) }
            }
            .id(route)
        }
    }
}

private struct WorkspaceQuery: Equatable {
    var search = "" { didSet { page = 1 } }
    var page = 1
    var revision = 0
}

private struct WorkspaceScreen: View {
    let source: WorkspaceSource
    let screen, id: String
    var root = false
    var plantIds: [String] = []
    var includePlantMenu = false
    var tabs: ConnectedTabs?
    @State private var selectedTab: String?
    @State private var tabSaved = false
    let saved: (_ archived: Bool) -> Void
    @State private var plantMenu: [WorkspaceRow] = []
    @AppStorage("connectedCompactPlaces") private var compactPlaces = false
    @AppStorage("connectedCompactPlants") private var compactPlants = false
    @AppStorage("connectedCompactStrains") private var compactStrains = false
    @State private var confirming = false
    @Environment(\.dismiss) private var dismiss
    @Environment(\.locale) private var locale
    @Environment(ReminderAlerts.self) private var alerts
    @State private var query = WorkspaceQuery()
    @State private var panel: WorkspacePanel?
    @State private var stockSnapshot: LocalStockSnapshot?
    @State private var hasNext = false
    @State private var loading = true
    @State private var saving = false
    @State private var loadError: String?
    @State private var saveError: String?
    @Environment(\.openURL) private var openURL
    @State private var browserFailed = false
    @State private var appliedQuery: WorkspaceQuery?
    @State private var displayedPeriod: ActivityPeriod?
    @State private var report: ConnectedMedia.Copy?
    @State private var exportType: UTType = .commaSeparatedText
    @State private var exporting = false
    @State private var exportJob: Task<Void, Never>?
    @State private var exportMessage: String?
    @State private var draft: [String: String] = [:]
    @State private var photo: WorkspacePhoto?

    private func compactMode(for panel: WorkspacePanel) -> Binding<Bool> {
        if panel.isPlaceList { return $compactPlaces }
        return screen == "serverStrains" ? $compactStrains : $compactPlants
    }

    private func isRecord(_ panel: WorkspacePanel) -> Bool {
        ["serverPlant", "serverStrain", "serverLocation"].contains(screen) && panel.fields.isEmpty && !panel.rows.isEmpty
    }

    private var showsDashboard: Bool { screen == "guestDashboard" || screen == "serverDashboardGroup" }
    private var isDeletion: Bool { screen == "removeLocalPlant" || panel?.isDeletion == true }

    var body: some View {
        if case let .local(sites) = source, screen == "stock" || screen == "stockLow" {
            LocalStockView(sites: sites, lowOnly: screen == "stockLow")
                .toolbar {
                    if root {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(label("close")) { dismiss() }
                        }
                    }
                }
        } else {
            workspace
        }
    }

    private var workspace: some View {
        Group {
            if let panel, loadError == nil, case .connected = source, tabs == nil,
               let active = panel.directoryTabs.first(where: { $0.screen == selectedTab }) ?? panel.directoryTabs.first {
                let bar = ConnectedTabs(parent: panel, links: panel.directoryTabs, current: active.route) { selection in
                    tabSaved = false
                    selectedTab = selection
                }
                VStack(spacing: 0) {
                    if tabSaved {
                        Label(label("connectedTabSaved"), webIcon: "check")
                            .foregroundStyle(CultivationTint()).font(.subheadline)
                            .task {
                                try? await Task.sleep(for: .seconds(3))
                                if !Task.isCancelled { tabSaved = false }
                            }
                    }
                    WorkspaceScreen(source: source, screen: active.screen, id: active.id, tabs: bar) { _ in
                        selectedTab = active.screen
                        self.panel = nil
                        tabSaved = true
                        query.revision += 1
                    }
                    .id(active.route)
                }
            } else {
                page
            }
        }
        .task(id: query) { await load(query) }
    }

    private var page: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let tabs {
                ConnectedTabBar(tabs: tabs, dirty: panel?.fields.contains {
                    draft[$0.key] != nil && draft[$0.key] != $0.value
                } == true)
            }
            if let panel {
                if !panel.subject.isEmpty && !isDeletion && !isRecord(panel) && !panel.hasCalendar {
                    Text(panel.subject).font(.headline).lineLimit(2).accessibilityAddTraits(.isHeader)
                }
                if panel.searchable {
                    if screen.hasPrefix("server") {
                        ConnectedPageControls(panel: panel, plantMenu: plantMenu,
                                              compact: compactMode(for: panel),
                                              search: $query.search, reload: { query.revision += 1 })
                    } else {
                        CatalogSearch(text: $query.search)
                    }
                }
                if let exportMessage {
                    Text(label(exportMessage))
                        .font(.callout)
                        .foregroundStyle(exportMessage == "copySaved" ? Color.secondary : Color.red)
                }
            }
            if let loadError {
                ContentUnavailableView {
                    Label(label(loadError), webIcon: "warning")
                } actions: {
                    Button(label("retry")) { query.revision += 1 }
                }
            } else if loading || query != appliedQuery {
                ProgressView(label("busy")).frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if let panel {
                if case .local = source, let equipment = panel.equipmentSelection(draft) {
                    equipmentBar(equipment)
                }
                if isRecord(panel) {
                    ConnectedRecord(panel: panel, id: id)
                } else if panel.hasCalendar {
                    ConnectedCalendar(panel: panel)
                } else {
                    contents(panel)
                }
                if !panel.action.isEmpty { submit(panel) }
                if hasNext || query.page > 1 {
                    LocalPager(page: $query.page, hasNext: hasNext) { query.revision += 1 }
                }
                if browserFailed { Text(label("noBrowser")).foregroundStyle(.red) }
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, tabs == nil ? 12 : 0)
        .padding(.bottom, 12)
        .frame(maxWidth: showsDashboard || panel?.offersGallery == true || panel?.isStockList == true ? DashboardLayout.maxWidth : 780)
        .frame(maxWidth: .infinity)
        .background {
            if case .connected = source { Rectangle().fill(CultivationBackground()).ignoresSafeArea() }
        }
        .navigationTitle(tabs?.title ?? panel?.heading ?? label("workspace"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .toolbar {
            if case let .connected(_, origin, _, _) = source {
                ToolbarItem(placement: .primaryAction) { ConnectedMenuButton() }
                if let panel, let url = workspaceURL(origin: origin, path: panel.webPath), loadError == nil {
                    ToolbarItem(placement: .primaryAction) {
                        Button {
                            openURL(url) { success in browserFailed = !success }
                        } label: { Label(label("serverOpenWeb"), webIcon: "externalLink") }
                        .help(label("serverOpenWeb"))
                    }
                }
            }
            #if os(iOS)
            if screen == "dailyActivity" || screen == "overview" || isReadingHistory, let panel {
                ToolbarItem(placement: .principal) {
                    Text(panel.heading).font(.headline).lineLimit(1).minimumScaleFactor(0.75)
                        .accessibilityAddTraits(.isHeader)
                }
            }
            #endif
            if let panel, panel.canExport && loadError == nil {
                ToolbarItem(placement: .primaryAction) {
                    if saving {
                        ProgressView().controlSize(.small).accessibilityLabel(label("busy"))
                    } else {
                        exportControl(panel)
                            .disabled(loading || appliedQuery != query)
                    }
                }
            }
            if root {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("close")) { dismiss() }
                }
            }
        }
        .disabled(saving)
        .interactiveDismissDisabled(saving)
        .navigationBarBackButtonHidden(saving)
        .saveFile(report, exporting: $exporting, type: exportType) {
            exportMessage = $0
        }
        .onDisappear {
            exportJob?.cancel()
            if case .local = source, panel?.equipmentSelection(draft) != nil {
                draft.removeAll()
                saveError = nil
            }
        }
        .onChange(of: exporting) { if !exporting { report = nil } }
    }

    private var isReadingHistory: Bool {
        screen == "readings" || screen == "readingReport" || WorkspacePanel.serverReports.contains(screen)
    }

    @ViewBuilder private func exportFormats(days: Int? = nil) -> some View {
        Button { exportReport(.commaSeparatedText, days: days) } label: {
            Label(label("exportCsv"), webIcon: "table")
        }
        Button { exportReport(.pdf, days: days) } label: {
            Label(label("exportPdf"), webIcon: "pdf")
        }
    }

    @ViewBuilder private func exportControl(_ panel: WorkspacePanel) -> some View {
        let formats = isReadingHistory || screen == "overview"
        let title = label(formats ? "exportReportMenu" : "exportCsv")
        let icon = Label(title, systemImage: "square.and.arrow.up")
        if screen == "serverFile" {
            Button { exportReport(.data) } label: {
                Label(label("export"), webIcon: "download")
            }.help(label("export"))
        } else if formats {
            Menu {
                if screen == "overview" && panel.rows.contains(where: { $0.screen == "sitePeriods" }) {
                    ForEach([7, 30], id: \.self) { days in
                        Section(label("dailyActivity\(days)")) { exportFormats(days: days) }
                    }
                } else {
                    exportFormats()
                }
            } label: { icon }
            .help(title)
        } else {
            Button { exportReport(.commaSeparatedText) } label: { icon }.help(title)
        }
    }

    private func exportReport(_ type: UTType, days: Int? = nil) {
        guard !saving, !loading, !exporting, appliedQuery == query, let panel, panel.canExport else { return }
        saving = true
        exportMessage = nil
        exportJob = Task {
            defer {
                saving = false
                exportJob = nil
            }
            do {
                let copy: ConnectedMedia.Copy
                switch source {
                case let .local(sites):
                    let period = try days.map { try ActivityPeriod(id: "\(id):\($0)") } ?? displayedPeriod
                    if type == .pdf {
                        let pdf = try await sites.overviewPdf(screen: screen, id: id, period: period)
                        copy = try await pdf.render(locale: locale)
                    } else {
                        copy = try await sites.exportReport(screen: screen, id: id, search: query.search, period: period)
                    }
                case let .connected(account, _, _, _):
                    let result = try await account.workspace(screen: screen, id: id, page: 1, search: "", values: nil,
                                                             exportFormat: screen == "serverFile" ? "file" : type == .pdf ? "pdf" : "csv",
                                                             reportAsOf: panel.reportAsOf)
                    if type == .pdf, let pdf = result.overviewPdf {
                        copy = try await pdf.render(locale: locale)
                    } else {
                        guard let file = result.data.first?.file else { throw ConnectionFailure("fileUnavailable") }
                        copy = file
                    }
                }
                guard !Task.isCancelled else { return }
                report = copy
                exportType = type
                exporting = true
            } catch let failure as ConnectionFailure {
                if failure.lostWorkspaceAccess, case let .connected(_, _, _, denied) = source { denied(failure.key) }
                else { exportMessage = failure.key }
            } catch { exportMessage = "storageUnavailable" }
        }
    }

    private func contents(_ panel: WorkspacePanel) -> some View {
        let headerActions = Set(panel.headerLinks.map(\.route))
        let showsProfile = tabs?.parent.title == "serverAccount" && tabs?.current == tabs?.links.first?.route
        let rows = panel.rows.filter { row in
            !headerActions.contains(row.route) && !(showsProfile && row.label == "serverAccountEmail")
        }
        let grouped = screen.hasPrefix("server") && !["serverDashboardGroup", "serverChannels", "serverFavorites",
            "serverPlantChannels", "serverLocationChannels"].contains(screen) && !panel.offersGallery &&
            !isDeletion && rows.allSatisfy { $0.readingTrend == nil }

        let fieldsAfterRows = panel.isServerSelection || screen == "changePot" || screen == "serverChangePot"
        let noMatches = panel.searchable && panel.rows.allSatisfy {
            $0.label != "serverNoFavorites" && !$0.screen.isEmpty && $0.name.isEmpty && $0.detail.isEmpty && $0.at == nil &&
                $0.badge.isEmpty && $0.locationCounts == nil && $0.deadlineCounts == nil &&
                $0.activeStrainCount == nil && $0.strainShare == nil &&
                $0.stageDistribution == nil && $0.stageShare == nil && $0.dailyActivity == nil
        }
        return ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                if isDeletion && !panel.subject.isEmpty {
                    Text(panel.subject).font(.headline)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                }
                if showsProfile, let tabs {
                    ConnectedProfileHeading(account: tabs.parent)
                }
                if !fieldsAfterRows { editors(panel) }
                if panel.title == "serverItem" {
                    ConnectedStockRecord(panel: panel)
                } else if ConnectedMonitoring.supports(panel) {
                    ConnectedMonitoring(panel: panel, rows: rows)
                } else if grouped {
                    ConnectedPageRows(panel: panel, rows: rows)
                } else {
                    ForEach(rows.indices, id: \.self) { index in
                        let row = rows[index]
                        let entry = WorkspaceEntry(row: row, panel: panel)
                        if showsDashboard
                            && ["guestPlant", "serverPlant", "serverChannel"].contains(row.screen) {
                            if index == 0 || rows[index - 1].screen != row.screen {
                                ScrollView(.horizontal) {
                                    HStack(alignment: .top, spacing: DashboardLayout.gap) {
                                        ForEach(rows.indices.dropFirst(index).prefix { rows[$0].screen == row.screen }, id: \.self) { position in
                                            let card = rows[position]
                                            if card.screen == "serverPlant" {
                                                ConnectedPlantCard(row: card, panel: panel)
                                                    .dashboardCardWidth()
                                            } else {
                                                NavigationLink(value: card.route) {
                                                    if card.screen == "serverChannel" {
                                                        ConnectedChannelTile(row: card, panel: panel).frame(width: 196)
                                                    } else {
                                                        WorkspaceEntry(row: card, panel: panel).dashboardCardWidth()
                                                    }
                                                }.buttonStyle(.plain)
                                            }
                                        }
                                    }
                                    .scrollTargetLayout()
                                    .padding(.bottom, 6)
                                }
                                .scrollTargetBehavior(.viewAligned)
                            }
                        } else if row.screen.isEmpty || !plantIds.isEmpty {
                            entry.textSelection(.enabled)
                        } else if row.screen == "entryFile" {
                            if case let .local(sites) = source,
                               ["entryReview", "locations", "room", "zone", "locationCovers", "locationCover"].contains(screen),
                               UUID(uuidString: row.id) != nil {
                                JournalAttachment(sites: sites, row: row, panel: panel).id(row.id)
                            } else {
                                entry.textSelection(.enabled)
                            }
                        } else if case let .local(sites) = source, let target = row.locationGallery {
                            NavigationLink {
                                PhotoLibrary(sites: sites, mode: .files(target, name: panel.subject))
                                    .padding(16)
                                    .navigationTitle(label(row.label))
                                    #if os(iOS)
                                    .navigationBarTitleDisplayMode(.inline)
                                    #endif
                            } label: {
                                entry
                            }.buttonStyle(.plain)
                        } else if row.screen == panel.galleryDestination {
                            // Keep actions and headings outside the grid in their original order.
                            if index == 0 || rows[index - 1].screen != row.screen {
                                let group = rows[index...].prefix { $0.screen == row.screen }
                                gallery(group, panel: panel)
                            }
                        } else {
                            NavigationLink(value: row.route) {
                                if row.screen == "serverChannel" &&
                                    ["serverChannels", "serverFavorites", "serverPlantChannels", "serverLocationChannels"].contains(screen) {
                                    ConnectedChannelTile(row: row, panel: panel)
                                } else {
                                    entry
                                }
                            }.buttonStyle(.plain)
                        }
                    }
                }
                if fieldsAfterRows { editors(panel) }
                if (rows.isEmpty || noMatches) && panel.fields.isEmpty && panel.action.isEmpty {
                    if panel.isStockList {
                        StockEmpty(key: !query.search.isEmpty || screen == "serverLowStock" ? "catalogNoMatches" : "emptyStock")
                    } else if ["serverStockMovements", "stockMovements", "stockTransfers"].contains(screen) {
                        StockEmpty(key: "emptyMovements", icon: "journal")
                    } else {
                        ContentUnavailableView {
                            Label(label("emptyWorkspace"), webIcon: panel.offersGallery ? "leaf" : "tray", size: 40)
                        }.connectedCard()
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 2)
        }
        .scrollDismissesKeyboard(.interactively)
        .id(query.page)
    }

    private func gallery(_ rows: ArraySlice<WorkspaceRow>, panel: WorkspacePanel) -> some View {
        let compact = compactMode(for: panel).wrappedValue
        return DashboardGrid(compact: compact) {
            ForEach(rows.indices, id: \.self) { index in
                let row = rows[index]
                switch row.screen {
                case "serverLocation": ConnectedPlaceCard(row: row, compact: compact)
                case "serverStrain": ConnectedStrainCard(row: row, panel: panel, compact: compact)
                default: ConnectedPlantCard(row: row, panel: panel, compact: compact)
                }
            }
        }
    }

    private func equipmentBar(_ selection: EquipmentSelection) -> some View {
        let next = selection.changing(selection.page, to: !selection.all)
        return VStack(alignment: .leading, spacing: 6) {
            HStack {
                LabeledContent(label("selectedEquipment"), value: selection.selected.count.formatted(.number.locale(locale)))
                    .font(.subheadline.weight(.semibold))
                Button {
                    if let next { draft = next; saveError = nil }
                } label: {
                    Label(label("selectPage"), systemImage: selection.all ? "checkmark.square.fill" : "square")
                }
                .help(label("selectPage"))
                .accessibilityAddTraits(selection.all ? .isSelected : [])
                .disabled(next == nil)
                Button {
                    draft.removeAll()
                    saveError = nil
                } label: {
                    Label(label("clearEquipmentSelection"), webIcon: "close")
                }
                .help(label("clearEquipmentSelection"))
                .disabled(selection.selected.isEmpty)
            }
            .labelStyle(.iconOnly)
            .buttonStyle(.bordered)
            .controlSize(.large)
            if selection.hidden > 0 {
                LabeledContent(label("equipmentHiddenSelection"), value: selection.hidden.formatted(.number.locale(locale)))
                    .font(.callout).foregroundStyle(.secondary)
            }
            if selection.selected.count >= EquipmentSelection.limit || (!selection.page.isEmpty && next == nil) {
                Label(label("equipmentSelectionLimit"), webIcon: "warning")
                    .font(.callout).fixedSize(horizontal: false, vertical: true)
            }
        }
        .monospacedDigit()
    }

    @ViewBuilder private func editors(_ panel: WorkspacePanel) -> some View {
        if !panel.fields.isEmpty {
            let fields = panel.visibleFields(screen: screen, draft: draft)
            if screen == "serverInstance" {
                let identity = fields.filter { ["siteTitle", "siteSubtitle"].contains($0.key) }
                let dates = fields.filter { !["siteTitle", "siteSubtitle"].contains($0.key) }
                settingFields(identity, panel: panel, title: "connectedIdentity", icon: "building.2")
                settingFields(dates, panel: panel, title: "connectedDateTime", icon: "calendar.badge.clock")
            } else {
                fieldGroup(fields, panel: panel).cultivationPanel()
            }
        }
    }

    @ViewBuilder private func settingFields(_ fields: [WorkspaceField], panel: WorkspacePanel,
                                            title: String, icon: String) -> some View {
        if !fields.isEmpty {
            VStack(alignment: .leading, spacing: 12) {
                Label(label(title), systemImage: icon)
                    .font(.subheadline.bold()).foregroundStyle(CultivationTint()).accessibilityAddTraits(.isHeader)
                fieldGroup(fields, panel: panel)
            }
            .padding(12)
            .connectedCard()
        }
    }

    private func fieldGroup(_ fields: [WorkspaceField], panel: WorkspacePanel) -> some View {
        let equipment = panel.equipmentSelection(draft)
        return VStack(alignment: .leading, spacing: 12) {
            ForEach(fields, id: \.key) { field in
                if field.kind == "photo" {
                    if case .connected = source, screen == "serverUploadImage" {
                        WorkspacePhotoPicker(photo: $photo)
                            .onChange(of: photo?.data) { saveError = nil }
                    }
                } else {
                    WorkspaceControl(field: field, value: Binding(
                        get: { draft[field.key] ?? field.value },
                        set: { value in
                            if (screen == "lifecycle" || screen == "guestTransition"),
                               field.key == "stage", value != "maturation" {
                                draft["harvestWeightGrams"] = nil
                            }
                            if let equipment, equipment.page.contains(field.key) {
                                guard let next = equipment.changing([field.key], to: value == "true") else { return }
                                draft = next
                            } else {
                                draft[field.key] = value
                            }
                            saveError = nil
                        }
                    ))
                    .disabled(equipment?.cannotSelect(field.key) == true)
                }
            }
        }
    }

    private func submit(_ panel: WorkspacePanel) -> some View {
        let action = screen == "serverStrainBatch"
            ? label("editStrains") + " (\(panel.selectionCount(draft).formatted(.number.locale(appLocale))))" : label(panel.action)
        let missing = panel.visibleFields(screen: screen, draft: draft).contains {
            if $0.kind == "photo" { return photo == nil }
            return $0.requiresInput && $0.submitted(draft[$0.key]).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
        return VStack(alignment: .leading, spacing: 8) {
            if let saveError {
                Label(label(saveError), webIcon: "warning")
                    .foregroundStyle(.red).font(.callout)
            }
            Button(role: isDeletion ? .destructive : nil) {
                if plantIds.isEmpty { submitOnce(panel) }
                else { confirming = true }
            } label: {
                Label(action, webIcon: isDeletion ? "trash" : "check").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .keyboardShortcut(isDeletion ? nil : KeyboardShortcut("s"))
            .disabled(missing || !panel.selectionReady(draft))
            .alert(label("batchConfirm"), isPresented: $confirming) {
                Button(label("cancel"), role: .cancel) {}
                Button(label(panel.action)) { submitOnce(panel) }
            } message: {
                Text(panel.heading + " · " + label("selectedPlants") + " · " + plantIds.count.formatted(.number.locale(appLocale)))
            }
        }
    }

    private func submitOnce(_ panel: WorkspacePanel) {
        guard !saving, !loading, loadError == nil, appliedQuery == query, panel.selectionReady(draft) else { return }
        saving = true
        Task { await save(panel) }
    }

    private func request(_ query: WorkspaceQuery, values: [String: String]? = nil,
                         period: ActivityPeriod? = nil) async throws -> WorkspaceResult {
        switch source {
        case let .local(sites):
            return try await sites.workspace(screen: screen, id: id, page: query.page, search: query.search,
                                             plantIds: plantIds, values: values, period: period)
        case let .connected(account, _, _, denied):
            do {
                if includePlantMenu && values == nil && (plantMenu.isEmpty || appliedQuery?.revision != query.revision) {
                    let menu = try await account.dashboardPage("serverPlants")
                    try Task.checkCancellation()
                    plantMenu = menu.panel?.rows ?? []
                }
                return try await account.workspace(screen: screen, id: id, page: query.page,
                                                   search: query.search, values: values,
                                                   photo: values == nil ? nil : photo?.data)
            } catch let failure as ConnectionFailure {
                if failure.lostWorkspaceAccess { denied(failure.key) }
                throw failure
            }
        }
    }

    private func load(_ query: WorkspaceQuery) async {
        loading = true
        browserFailed = false
        if let panel, query != appliedQuery {
            draft = panel.draftForNewResults(draft)
            saveError = nil
        }
        loadError = nil
        exportMessage = nil
        defer { if !Task.isCancelled { loading = false } }
        do {
            if !query.search.isEmpty { try await Task.sleep(for: .milliseconds(220)) }
            let period = screen == "dailyActivity" ? try ActivityPeriod(id: id) : nil
            let result = try await request(query, period: period)
            guard !Task.isCancelled else { return }
            guard result.status == 200, result.error == nil, let next = result.panel else {
                loadError = result.error ?? "storageUnavailable"
                return
            }
            if let snapshot = result.stockSnapshot {
                guard snapshot.accepts(page: query.page, after: stockSnapshot) else {
                    self.query.page = 1
                    return
                }
                stockSnapshot = snapshot
            }
            if query.page > 1 && next.rows.isEmpty && next.fields.isEmpty && !result.hasNext {
                self.query.page -= 1
                return
            }
            let guestCare = ["guestWater", "guestFertilize", "guestMaintain"].contains(screen)
            if (!plantIds.isEmpty || screen == "repot" || guestCare), draft["caption"] == nil,
               next.fields.contains(where: { $0.key == "caption" && $0.value.isEmpty }) {
                draft["caption"] = label(guestCare ? next.title : screen)
            }
            panel = next
            appliedQuery = query
            displayedPeriod = period
            hasNext = result.hasNext
        } catch {
            if !Task.isCancelled {
                let key = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
                // The host removes a report group when its last plant leaves it.
                if !root, WorkspaceRoute(screen: screen, id: id).shouldLeaveMissingGroup(key) {
                    dismiss()
                    return
                }
                // Keep search available so an invalid filter can be corrected in place.
                if panel?.searchable != true { panel = nil }
                loadError = key
            }
        }
    }

    private func save(_ panel: WorkspacePanel) async {
        let values = panel.submittedValues(draft)
        do {
            let result = try await request(query, values: values)
            if result.status == 200 && result.error == nil && result.panel == nil {
                switch source {
                case .local: alerts.refresh()
                case let .connected(_, _, changed, _): changed()
                }
                saved(panel.archivesPlant(screen: screen, values: values))
                return
            }
            saveError = result.error ?? "invalidWorkspace"
        } catch {
            saveError = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
        }
        saving = false
    }
}

private struct WorkspaceControl: View {
    let field: WorkspaceField
    @Binding var value: String
    @Environment(\.connectedSource) private var connectedSource
    @ScaledMetric(relativeTo: .body) private var notesHeight = 120.0
    private var title: String {
        let subject = field.subject.isEmpty ? "" : field.subject + " · "
        return subject + label(field.label) + (field.requiresInput ? " *" : "")
    }
    private var hint: String { field.requiresInput ? label("required") : "" }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if field.kind == "sections" {
                OverviewSectionEditor(options: field.options, value: $value)
            } else if field.kind == "toggle" {
                Toggle(title, isOn: Binding(
                    get: { value == "true" }, set: { value = $0 ? "true" : "false" }
                ))
                .toggleStyle(.switch).accessibilityHint(hint)
            } else {
                Text(title).font(.subheadline.weight(.medium))
                    .fixedSize(horizontal: false, vertical: true).accessibilityHidden(true)
                if connectedSource != nil && field.kind != "notes" {
                    input.textFieldStyle(.plain)
                        .padding(.horizontal, 10).frame(maxWidth: .infinity, minHeight: 42, alignment: .leading)
                        .connectedInput()
                        .accessibilityHint(hint)
                } else {
                    input.accessibilityHint(hint)
                }
            }
        }
        .textFieldStyle(.roundedBorder)
        .controlSize(.large)
    }

    @ViewBuilder private var input: some View {
        switch field.kind {
        case "choice":
            Picker(title, selection: $value) {
                if !field.options.contains(where: { $0.value.isEmpty }) && (!field.required || value.isEmpty) {
                    let keep = field.label == "repotStage" || field.label == "newPot"
                    Text(label(keep ? "keepValue" : "unspecified")).tag("").disabled(field.required)
                }
                ForEach(field.options, id: \.value) { option in
                    Text(option.title(using: label)).tag(option.value)
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
            .frame(maxWidth: .infinity, alignment: .leading)
        case "password":
            SecureField(title, text: $value)
        case "notes":
            TextEditor(text: $value)
                .font(.body)
                .scrollContentBackground(.hidden)
                .padding(6)
                .frame(height: notesHeight)
                .background(.background, in: .rect(cornerRadius: 8))
                .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(.secondary.opacity(0.35))
                    .allowsHitTesting(false))
                .accessibilityLabel(label(field.label))
        case "number":
            HStack {
                TextField(title, text: $value, prompt: Text(verbatim: ""))
                    #if os(iOS)
                    .keyboardType(field.isCount ? .numberPad : .decimalPad)
                    #endif
                if !field.isCount && !["quantity", "stockMinimum", "defaultWaterLiters", "batchVolume",
                                      "careDose", "careQuantity", "substrateQuantity", "potCapacityLiters",
                                      "harvestWeightGrams", "serverMoistureThreshold"].contains(field.label) {
                    Button {
                        if value.hasPrefix("-") { value.removeFirst() } else { value = "-" + value }
                    } label: {
                        Label(label("changeSign"), systemImage: "plus.forwardslash.minus")
                    }
                    .labelStyle(.iconOnly).buttonStyle(.bordered).help(label("changeSign"))
                }
            }
        default:
            TextField(title, text: $value, prompt: Text(verbatim: ""))
        }
    }
}

private struct OverviewSectionEditor: View {
    let options: [WorkspaceOption]
    @Binding var value: String
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let sections = OverviewSections(options: options, value: value)
        let defaults = options.map(\.value).joined(separator: ",")
        let layout = typeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 6))
            : AnyLayout(HStackLayout(spacing: 10))
        VStack(alignment: .leading, spacing: 8) {
            Text(label("overviewHint")).font(.subheadline).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            Button { value = defaults } label: {
                Label(label("restoreDefaults"), systemImage: "arrow.counterclockwise")
            }
            .disabled(value == defaults)
            ForEach(sections.items) { item in
                let name = item.option.title(using: label)
                Divider()
                layout {
                    Text(name).font(.body.weight(.medium))
                        .foregroundStyle(item.visible ? .primary : .secondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .accessibilityHidden(true)
                    HStack(spacing: 8) {
                        Toggle(name, isOn: Binding(get: { item.visible }, set: { visible in
                            update { $0.setVisible(visible, id: item.id) }
                        }))
                        .labelsHidden()
                        .toggleStyle(.switch)
                        moveButton(item, by: -1).disabled(item.id == sections.items.first?.id)
                        moveButton(item, by: 1).disabled(item.id == sections.items.last?.id)
                    }
                    .fixedSize()
                }
            }
        }
        .controlSize(.regular)
    }

    private func moveButton(_ item: OverviewSections.Item, by offset: Int) -> some View {
        let title = label(offset < 0 ? "moveUp" : "moveDown") + " · " + item.option.title(using: label)
        return Button {
            update { $0.move(item.id, by: offset) }
        } label: {
            Label(title, systemImage: offset < 0 ? "arrow.up" : "arrow.down")
        }
        .labelStyle(.iconOnly)
        .buttonStyle(.bordered)
        .help(title)
    }

    private func update(_ change: (inout OverviewSections) -> Void) {
        var sections = OverviewSections(options: options, value: value)
        change(&sections)
        value = sections.value
    }
}

struct ReportBar: View {
    let segments: [(color: Color, count: Int64)]
    let peak: Int64

    var body: some View {
        GeometryReader { bounds in
            HStack(spacing: 0) {
                ForEach(segments.indices, id: \.self) { index in
                    let segment = segments[index]
                    segment.color.frame(width: bounds.size.width * CGFloat(segment.count) / CGFloat(max(1, peak)))
                }
            }
        }
        .frame(height: 8)
        .background(.quaternary)
        .clipShape(Capsule())
        .accessibilityHidden(true)
    }
}

private struct ReadingTrend: View {
    let values: [Double?]

    var body: some View {
        HStack(alignment: .bottom, spacing: 1) {
            ForEach(values.indices, id: \.self) { index in
                let value = values[index]
                RoundedRectangle(cornerRadius: 2)
                    .fill(CultivationTint())
                    .frame(maxWidth: 16)
                    .frame(height: value.map { 2 + 46 * CGFloat(min(1, max(0, $0))) } ?? 0)
                    .frame(maxWidth: .infinity)
            }
        }
        .frame(height: 48, alignment: .bottom)
        .accessibilityHidden(true)
    }
}

private struct DailyActivitySummary: View {
    let activity: ActivityDay
    @Environment(\.locale) private var locale

    private var categories: [(key: String, icon: String, color: Color, count: Int64)] {
        [("activityWaterings", "drop.fill", .blue, activity.waterings),
         ("maintenance", "wrench.fill", .orange, activity.maintenance),
         ("activityTransitions", "arrow.triangle.branch", .green, activity.transitions)]
    }

    var body: some View {
        if activity.day.isEmpty {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 16) { values }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 6) { values }
            }
            .font(.subheadline)
        } else {
            let title = Text(activity.title(locale: locale)).font(.subheadline.weight(.medium))
            ViewThatFits(in: .horizontal) {
                HStack {
                    title
                    Spacer(minLength: 8)
                    HStack(spacing: 10) { values }
                }
                VStack(alignment: .leading, spacing: 5) {
                    title
                    HStack(spacing: 10) { values }
                }
            }
            .font(.caption)
            ReportBar(segments: categories.map { ($0.color, $0.count) }, peak: activity.peak)
        }
    }

    private var values: some View {
        ForEach(categories, id: \.key) { category in
            HStack(spacing: 4) {
                Image(systemName: category.icon).foregroundStyle(category.color)
                if activity.day.isEmpty { Text(label(category.key)) }
                Text(category.count, format: .number.locale(locale)).bold().monospacedDigit().fixedSize()
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(label(category.key))
            .accessibilityValue(Text(category.count, format: .number.locale(locale)))
        }
    }
}

private struct JournalAttachment: View {
    let sites: Sites
    let row: WorkspaceRow
    let panel: WorkspacePanel
    @State private var opening = false
    @State private var preview: PlantFile?
    @State private var download: PlantFile?
    @State private var error: String?
    @State private var notice: String?

    var body: some View {
        VStack(alignment: .leading) {
            Button { opening = true } label: { WorkspaceEntry(row: row, panel: panel) }
                .buttonStyle(.plain)
                .disabled(opening || download != nil)
            if opening || download != nil { ProgressView() }
            if let error { Text(label(error)).foregroundStyle(.red) }
            if let notice { Text(label(notice)).foregroundStyle(.secondary) }
        }
        .task(id: opening) {
            guard opening else { return }
            defer { opening = false }
            error = nil
            notice = nil
            do {
                let file = try await sites.openDocument(id: row.id)
                try Task.checkCancellation()
                preview = file
            } catch {
                if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "fileUnavailable" }
            }
        }
        .modifier(FilePreview(sites: sites, preview: $preview, download: $download, error: $error, notice: $notice))
    }
}

private struct WorkspaceEntry: View {
    let row: WorkspaceRow
    let panel: WorkspacePanel
    @Environment(\.locale) private var locale
    @ScaledMetric(relativeTo: .caption) private var legendWidth: CGFloat = 118

    private var isOverdue: Bool { row.warning && row.screen == "plant" && row.at != nil }

    private var symbol: String {
        if row.warning { return "warning" }
        if row.locationGallery != nil { return "image" }
        switch row.screen {
        case "entryFile", "entryAttach": return row.detail == "application/pdf" ? "pdf" : "image"
        case "entryLibrary": return "paperclip"
        case "entryReview": return "book"
        case "serverUploadImage": return "photo.badge.plus"
        case "serverStrainImages", "serverStrainPhotos", "serverRecordImages", "serverPlantPhotos",
             "serverLocationPhotos": return "image"
        case "stock", "item": return "inventory"
        case "plantPots", "changePot": return "pot"
        case "stockMove": return "arrow.left.arrow.right"
        case "stockTransfers": return "clock"
        case "stockPlaces", "stockAt": return "location"
        case "stockReport": return "chart"
        case "harvestPeriods": return "scalemass"
        case "harvestReport": return "calendar"
        case "activeStrains": return "chart"
        case "stageReport": return "chart"
        case "dailyActivity": return "chart.bar.doc.horizontal"
        case "overviewLayout": return "slider.horizontal.3"
        case "stagePlants", "strainPlants", "harvestPlants", "stockStrains", "seedLink": return "leaf"
        case "room": return "home"
        case "zone": return "zone"
        case "locationReport", "locationPlants", "locations", "places", "place": return "location"
        case "locationDue": return "clock"
        case "stageDeadlines": return "calendar"
        case "devices", "plantDevices", "device": return "sensor"
        case "channel", "measurements", "readings": return "chart"
        case "alerts", "siteNotifications", "channelAlertPolicy", "serverRules", "serverRule": return "bell"
        case "serverChooseRuleChannel", "serverNewRule", "serverAddThreshold", "serverAddMissing": return "plus"
        case "readingSuggestions", "plantSuggestions": return "lightbulb"
        case "overview": return "chart"
        case "journal", "plantHistory": return "clock"
        case "rules", "rule", "plantSettings": return "slider.horizontal.3"
        case "lifecycle": return "refresh"
        case "potCapacity": return "cylinder"
        case "returnPot": return "arrow.uturn.backward.circle"
        case "stageSubstrates", "stageSubstrate": return "square.3.layers.3d"
        case "stagePaths", "stagePath", "applyStagePath": return "arrow.triangle.branch"
        case "wateringSettings": return "water"
        case "wateringProducts", "wateringProduct": return "ph"
        case "newFertilizerPeriod": return "calendar.badge.plus"
        case "fertilizerPeriod": return "calendar"
        case "newStage", "newStagePath", "newWateringProduct": return "plus"
        case "findWateringProduct": return "search"
        case "deleteStage", "deleteStagePath", "retireCareType", "deleteTemplate", "deleteEventType", "deleteMeasureType": return "trash"
        case "mergeCareType": return "arrow.triangle.merge"
        case "cutting": return "scissors"
        case "family": return "point.3.connected.trianglepath.dotted"
        case "eventTypes", "eventType": return "calendar"
        case "measureTypes", "measureType": return "ruler"
        case "careTypes", "careType": return "tools"
        case "plant", "roomPlants": return "leaf"
        case "templates", "template", "useTemplate": return "message"
        case "newPlace", "newTemplate", "newRoom", "newZone", "newDevice", "newChannel", "reading",
             "newEventType", "newCareType", "newMeasureType": return "plus"
        default:
            if row.screen.hasPrefix("server") { return row.connectedIcon }
            return row.at == nil ? "layoutGrid" : "clock"
        }
    }

    var body: some View {
        HStack(spacing: 12) {
            if let thumbnail = row.thumbnail {
                WorkspaceThumbnail(encoded: thumbnail)
            } else if row.screen == "repot" && !row.warning {
                WebIcon("pot").frame(width: 26)
            } else if row.warning || (row.dailyActivity == nil && !row.screen.isEmpty && (panel.stageIcons[row.label] ?? "").isEmpty) {
                WebIcon(symbol, decorative: !row.warning).frame(width: 26)
                    .foregroundStyle(row.warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint()))
                    .accessibilityLabel(label("warning")).accessibilityHidden(!row.warning || isOverdue)
            }
            VStack(alignment: .leading, spacing: 5) {
                if row.dailyActivity == nil { heading }
                if let activity = row.dailyActivity {
                    DailyActivitySummary(activity: activity)
                } else if let stock = row.stockComparison {
                    stockBar("stockPeriodWithdrawn", row.detail, stock.withdrawnBar, .blue)
                    stockBar("stockCurrentBalance", stock.balance, stock.balanceBar, CultivationTint())
                } else if let counts = row.locationCounts {
                    locationSummary(counts)
                } else if let counts = row.deadlineCounts {
                    deadlineSummary(counts)
                } else if let slices = row.stageDistribution {
                    stageSummary(slices)
                } else if let share = row.strainShare ?? row.stageShare {
                    activePlantShare(share)
                } else if let count = row.harvestCount {
                    harvestSummary(count)
                } else if !row.detail.isEmpty {
                    let detail = row.label == "harvestWeightGrams" ? LocalStage.formattedWeight(row.detail, locale: locale) : row.detail
                    Text(detail).font(.callout).foregroundStyle(.secondary)
                }
                if let trend = row.readingTrend, (1...32).contains(trend.count) {
                    ReadingTrend(values: trend)
                }
                if !row.badge.isEmpty || row.at != nil {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 8) { metadata }.fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 5) { metadata }
                    }
                    .font(.caption)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .multilineTextAlignment(.leading)
            .fixedSize(horizontal: false, vertical: true)
            if !row.screen.isEmpty {
                WebIcon("chevronRight", size: 15).foregroundStyle(.secondary)
                    .accessibilityHidden(true)
            }
        }
        .cultivationPanel()
    }

    @ViewBuilder private var heading: some View {
        let stageCount = row.screen == "stagePlants" ? Int64(row.name) : nil
        if let count = row.activeStrainCount ?? stageCount {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(panel.caption(row.label, using: label))
                Text(count, format: .number.locale(locale)).monospacedDigit().foregroundStyle(CultivationTint())
            }
            .font(.headline)
            .accessibilityElement(children: .combine)
            if row.activeStrainCount != nil && !row.name.isEmpty {
                Text(label("topStrain") + " · " + row.name).font(.subheadline).foregroundStyle(.secondary)
            }
        } else {
            if !row.label.isEmpty {
                Text(panel.caption(row.label, using: label)).font(row.name.isEmpty ? .headline : .subheadline)
            }
            if !row.name.isEmpty { Text(row.name).font(.headline) }
        }
    }

    private func stockBar(_ key: String, _ amount: String, _ fraction: Double, _ tint: some ShapeStyle) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(label(key) + " · " + amount).font(.subheadline.monospacedDigit())
            ProgressView(value: fraction).progressViewStyle(.linear).tint(tint).accessibilityHidden(true)
        }
    }

    private func activePlantShare(_ share: StrainShare) -> some View {
        let fraction = share.total > 0 ? Double(share.active) / Double(share.total) : 0
        let counts = share.active.formatted(.number.locale(locale)) + " / " + share.total.formatted(.number.locale(locale))
        return ProgressView(value: fraction) {
            Text(label("activePlants")).foregroundStyle(.secondary)
        } currentValueLabel: {
            Text(counts).fontWeight(.semibold).monospacedDigit()
        }
        .progressViewStyle(.linear)
        .tint(CultivationTint())
        .accessibilityValue(counts + " · " + fraction.formatted(.percent.locale(locale)))
    }

    @ViewBuilder private func stageSummary(_ slices: [StageSlice]) -> some View {
        let total = slices.reduce(0) { $0 + $1.count }
        if total > 0 {
            let segments = Array(slices.enumerated())
            let colors: [Color] = [.indigo, .green, .orange, .blue, .pink, .teal, .purple, .brown]
            metric("activePlants", Int(total))
            ReportBar(segments: segments.map { (colors[$0.offset % colors.count], $0.element.count) }, peak: total)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: min(legendWidth, 172)), alignment: .leading)], spacing: 5) {
                ForEach(segments, id: \.element.stage) { index, slice in
                    let name = panel.stageNames?[slice.stage] ?? label(slice.stage)
                    HStack(spacing: 5) {
                        Circle().fill(colors[index % colors.count]).frame(width: 8, height: 8)
                        Text(name).fixedSize(horizontal: false, vertical: true)
                        Text(slice.count, format: .number.locale(locale)).bold().monospacedDigit().fixedSize()
                    }
                    .accessibilityElement(children: .combine)
                }
            }
            .font(.caption)
        } else {
            Text(label("noActivePlants")).font(.subheadline).foregroundStyle(.secondary)
        }
    }

    private func locationSummary(_ counts: PlantCounts) -> some View {
        let total = metric("plants", counts.total)
        let active = metric("filterActive", counts.active)
        let planned = metric("planned", counts.planned)
        let due = metric("locationDue", counts.due, warning: counts.due > 0)
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { total; active; planned; due }
                .fixedSize(horizontal: true, vertical: false)
            Grid(alignment: .leading, horizontalSpacing: 16, verticalSpacing: 6) {
                GridRow { total; active }
                GridRow { planned; due }
            }
            .fixedSize(horizontal: true, vertical: false)
            VStack(alignment: .leading, spacing: 6) { total; active; planned; due }
        }
    }

    private func deadlineSummary(_ counts: DeadlineCounts) -> some View {
        let overdue = metric("overdue", counts.overdue, warning: counts.overdue > 0)
        let upcoming = metric("connectedWeek", counts.upcoming)
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { overdue; upcoming }.fixedSize(horizontal: true, vertical: false)
            VStack(alignment: .leading, spacing: 6) { overdue; upcoming }
        }
    }

    private func metric(_ title: String, _ count: Int, warning: Bool = false) -> some View {
        let value = count.formatted(.number.locale(locale))
        return HStack(spacing: 5) {
            Text(label(title)).font(.caption).foregroundStyle(warning ? .primary : .secondary)
            Text(value).font(.subheadline.bold().monospacedDigit())
                .foregroundStyle(warning ? AnyShapeStyle(.primary) : AnyShapeStyle(CultivationTint()))
            if warning { WebIcon("clock").foregroundStyle(.orange) }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(label(title))
        .accessibilityValue(value)
    }

    private func harvestSummary(_ count: Int64) -> some View {
        let weight = LocalStage.formattedWeight(row.detail, locale: locale)
        let grams = Text(weight + "\u{00a0}" + UnitMass.grams.symbol)
            .font(.subheadline.weight(.semibold).monospacedDigit())
            .foregroundStyle(CultivationTint())
        let quantity = Text(count.formatted(.number.locale(locale)) + " " + label(count == 1 ? "harvestedPlant" : "harvestedPlants"))
            .font(.subheadline).foregroundStyle(.secondary)
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { grams; quantity }.fixedSize(horizontal: true, vertical: false)
            VStack(alignment: .leading, spacing: 5) { grams; quantity }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var metadata: some View {
        if !row.badge.isEmpty || isOverdue {
            let badge = row.badge.isEmpty ? "" : panel.caption(row.badge, using: label)
            let status = isOverdue ? label("overdue") : ""
            Text([status, badge].filter { !$0.isEmpty }.joined(separator: " · ")).fontWeight(.semibold)
                .padding(.horizontal, 8).padding(.vertical, 4)
                .background(row.warning ? AnyShapeStyle(.orange.opacity(0.18)) : AnyShapeStyle(CultivationTint().opacity(0.12)),
                            in: Capsule())
        }
        if let at = row.at {
            Text(Date(timeIntervalSince1970: Double(at) / 1000), format: .dateTime.day().month().year().hour().minute().locale(locale))
                .foregroundStyle(.secondary)
        }
    }
}
