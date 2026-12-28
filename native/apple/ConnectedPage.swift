import SwiftUI

extension WorkspacePanel {
    var isStockList: Bool { ["serverItems", "serverLowStock"].contains(title) }

    var isPlaceList: Bool { ["serverLocations", "serverRooms", "serverZones"].contains(title) }

    var galleryDestination: String? {
        switch title {
        case "serverPlantList", "serverDashboardPlants", "serverCuttings": "serverPlant"
        case "serverStrains": "serverStrain"
        default: isPlaceList ? "serverLocation" : nil
        }
    }

    var offersGallery: Bool { galleryDestination != nil }

    var hasCalendar: Bool {
        ["serverPlanningWeek", "serverPlanningMonth"].contains(title)
            && rows.contains { $0.screen == "serverPlanningDay" && !$0.name.isEmpty }
    }

    var headerLinks: [WorkspaceRow] {
        guard searchable else { return [] }
        let keys: [String]
        switch title {
        case "serverStrains": keys = ["serverStrainBatch", "serverAddStrain"]
        case "serverLocations": keys = ["serverAddSite"]
        case "serverRooms": keys = ["serverAddRoom"]
        case "serverZones": keys = ["serverAddZone"]
        case "serverHardware": keys = ["serverChooseDevicePlace", "serverAddDevice"]
        case "serverItems", "serverLowStock": keys = ["serverAddItem"]
        case "serverStorage": keys = ["serverAddStorage"]
        case "serverFolders": keys = ["serverAddFolder"]
        case "serverRules": keys = ["serverChooseRuleChannel"]
        case "serverTemplates": keys = ["serverAddTemplate"]
        case "serverCareTypes": keys = ["serverAddCare"]
        case "serverEventTypes": keys = ["serverAddEvent"]
        case "serverMeasurementTypes": keys = ["serverAddMeasurement"]
        case "serverJournal": keys = ["serverJournalFilters"]
        default: keys = []
        }
        return keys.compactMap(link)
    }

    var isDirectory: Bool {
        ["serverInventory", "serverSettings", "serverCatalogs", "serverMonitoring", "serverIntegrations",
         "serverConnections", "serverAccount", "serverPlants", "serverPlantActions", "serverSecurity",
         "serverAdministration", "serverLocation", "serverItem", "serverDevice"].contains(title)
    }
}

struct CatalogSearch: View {
    @Binding var text: String
    var prompt = "searchWorkspace"
    var showsClear = true

    var body: some View {
        HStack(spacing: 8) {
            WebIcon("search").foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(label(prompt), text: $text)
                .textFieldStyle(.plain)
                .autocorrectionDisabled()
            if showsClear && !text.isEmpty {
                Button { text = "" } label: {
                    Label(label("clearFilters"), webIcon: "close")
                }.buttonStyle(.plain).labelStyle(.iconOnly).foregroundStyle(.secondary).help(label("clearFilters"))
            }
        }
        .padding(.horizontal, 12).frame(minHeight: 40)
        .connectedInput()
    }
}

struct CatalogMenu: View {
    let title: String
    @Binding var value: String
    let expanded: Bool
    let choices: [(key: String, label: String)]
    var icon: String?

    var body: some View {
        let name = label(choices.first { $0.key == value }?.label ?? title)
        Menu {
            Picker(label(title), selection: $value) {
                ForEach(choices, id: \.key) { choice in
                    Text(label(choice.label)).tag(choice.key)
                }
            }
        } label: {
            HStack(spacing: 6) {
                if let icon {
                    WebIcon(icon)
                } else {
                    Image(systemName: "arrow.up.arrow.down")
                }
                if expanded {
                    Text(name).font(.subheadline).lineLimit(1)
                    WebIcon("chevron", size: 14)
                }
            }
            .padding(.horizontal, expanded ? 10 : 0)
            .frame(minWidth: 40, minHeight: 40)
            .background(CultivationTint().opacity(value == choices.first?.key ? 0 : 0.18),
                        in: .rect(cornerRadius: 11))
        }
        .menuStyle(.button).menuIndicator(.hidden)
        .accessibilityLabel(label(title)).accessibilityValue(name)
        .help(label(title))
    }
}

struct ConnectedPageControls: View {
    let panel: WorkspacePanel
    let plantMenu: [WorkspaceRow]
    @Binding var compact: Bool
    @Binding var search: String
    let reload: () -> Void
    @Environment(\.dynamicTypeSize) private var size

    @State private var narrow = true

    private var batches: [WorkspaceRow] {
        plantMenu.filter { !["serverChooseStrain", "serverPlantList", ""].contains($0.screen) }
    }

    var body: some View {
        let links = panel.headerLinks + plantMenu.filter { $0.screen == "serverChooseStrain" }
        let actions = links.count + (batches.isEmpty ? 0 : 1) + (panel.offersGallery ? 1 : 0)
        let stacked = size.isAccessibilitySize || (narrow && actions > 2)
        let layout = stacked ? AnyLayout(VStackLayout(alignment: .trailing, spacing: 8)) : AnyLayout(HStackLayout(spacing: 8))
        layout {
            CatalogSearch(text: $search)
            HStack(spacing: 8) {
                if stacked {
                    Spacer(minLength: 0)
                }
                if !batches.isEmpty {
                    Menu {
                        ForEach(batches, id: \.route) { row in
                            NavigationLink(value: row.route) { Label(label(row.label), webIcon: row.connectedIcon) }
                        }
                    } label: {
                        Label(label("serverDashboardBatch"), webIcon: "check")
                    }
                    .menuStyle(.button).menuIndicator(.hidden)
                }
                ForEach(links.filter { $0.screen == "serverStrainBatch" }, id: \.route) { row in
                    NavigationLink(value: row.route) { Label(label(row.label), webIcon: "check") }
                }
                Button(action: reload) { Label(label("refresh"), webIcon: "refresh") }
                if panel.offersGallery {
                    Button { compact.toggle() } label: {
                        Label(label(compact ? "connectedCards" : "connectedList"),
                              webIcon: compact ? "layoutGrid" : "table")
                    }
                }
                ForEach(links.filter { $0.screen != "serverStrainBatch" }, id: \.route) { row in
                    NavigationLink(value: row.route) {
                        Label(label(row.label), webIcon: row.screen == "serverJournalFilters" ? "filters" : "plus")
                    }
                }
            }
            .labelStyle(.iconOnly)
            .buttonStyle(ConnectedIconStyle())
        }
        .onGeometryChange(for: Bool.self) { $0.size.width < 540 } action: { narrow = $0 }
    }
}

extension View {
    func connectedInput() -> some View {
        background(CultivationBackground(panel: true), in: .rect(cornerRadius: 11))
            .overlay(RoundedRectangle(cornerRadius: 11).strokeBorder(CultivationTint().opacity(0.35))
                .allowsHitTesting(false))
            .contentShape(.rect)
    }
}

extension WorkspaceRow {
    var pageIcon: String {
        switch label == "serverItemType" ? badge : label {
        case "serverSite": "building"
        case "serverRoom", "serverRooms": "home"
        case "serverZone", "serverZones": "zone"
        case "serverAccountEmail", "serverMail": "mail"
        case "serverPlantTotal", "serverDashboardActive": "leaf"
        case "serverDashboardDue", "serverLifecycleDue": "bell"
        case "serverDashboardPlanned": "clock"
        case "serverWateringDue", "serverWateringCount", "serverWaterPlain", "serverWaterFertilized": "water"
        case "serverHarvested", "harvestWeightGrams": "harvest"
        case "serverMaintenanceCount", "maintenance": "scissors"
        case "serverTransitionCount": "refresh"
        case let type where type.hasPrefix("serverType"): WebIcon.stock(type)
        case "serverObservation": "eye"
        case "serverNote": "file"
        case "serverIncident": "warning"
        case "serverMaintenance": "scissors"
        case "serverTimeZone": "web"
        case "serverStockThreshold": "bell"
        case "serverStockDose": "water"
        case "serverStockCapacity": "pot"
        case "serverDescription": "text.alignleft"
        case "serverSku": "barcode"
        case "serverReceiveStock", "stockIn": "plus"
        case "serverIssueStock", "stockOut": "arrowUp"
        case "serverTransferStock": "arrow"
        case "serverCountStock": "check"
        case "pump": "pump"
        case "light": "light"
        case "fan": "fan"
        case "outlet": "socket"
        case "humidifier": "humidifier"
        case "dehumidifier": "dehumidifier"
        case "otherDevice": "equipment"
        case "sensor": "sensor"
        default: destinationIcon
        }
    }

    private var destinationIcon: String {
        switch screen {
        case "serverItems", "serverItem", "serverStockBalances": "inventory"
        case "serverStorage": "box"
        case "serverInstance": "settings"
        case "serverData": "database"
        case "serverPreferences", "serverNotifications": "notification"
        case "serverDeliveries": "paperplane"
        case "serverRights": "shield"
        case "serverArchivedFiles": "archive"
        case "serverCareTypes": "scissors"
        case "serverMeasurementTypes": "sensor"
        case "serverEventTypes": "journal"
        case "serverLowStock", "serverAlert": "warning"
        case "serverInventoryAnalysis", "serverOverviewMonth", "serverReadings": "chart"
        case "serverStockMovements", "serverStockMovement", "serverChooseStockLocation": "arrow.left.arrow.right"
        case "serverUsers", "serverProfileUsers": "users"
        case "serverProfiles": "shield"
        case "serverUser", "serverProfile", "serverEditAccount": "user"
        case "serverDisplayPreferences", "serverTheme", "serverThemes": "palette"
        case "serverConnections", "serverConnection": "plug"
        case "serverDevices", "serverLocationDevices": "device"
        case "serverSecurity": "shield"
        case "serverPasskeys": "key"
        case "serverBackups": "database"
        case "serverLifecycle", "serverRecordStage", "serverStage": "refresh"
        case "serverFolders", "serverFolder": "folder"
        case "serverFile": "file"
        case "serverTemplates": "message"
        case "serverLocationPhotos": "image"
        case "serverAbout", "serverInstanceStatus": "info"
        case "serverPlanningUpcoming", "serverPlanningDay", "serverPlanningMonth": "calendar"
        case "serverWaterPlant", "serverFertilizePlant": "water"
        case "serverJournalEvent": "journal"
        case "serverHomeAssistant": "homeassistant"
        case "serverHomebridge": "homebridge"
        case "serverBluetooth": "bluetooth"
        case "serverSources":
            switch id {
            case "home_assistant": "homeassistant"
            case "homebridge": "homebridge"
            case "mqtt", "http": "plug"
            default: connectedIcon
            }
        case let name where name.hasPrefix("serverDelete") || name.hasPrefix("serverRemove"): "trash"
        case let name where name.hasPrefix("serverAdd"): "plus"
        case let name where name.hasPrefix("serverEdit"): "edit"
        default: connectedIcon
        }
    }

    var isOverviewNumber: Bool {
        ["serverPlantTotal", "serverDashboardActive", "serverDashboardPlanned", "serverDashboardDue",
         "serverLifecycleDue", "serverWateringDue", "serverHarvested", "harvestWeightGrams",
         "serverWateringCount", "serverMaintenanceCount", "serverTransitionCount"].contains(label)
    }
}

struct ConnectedPageRows: View {
    let panel: WorkspacePanel
    let rows: [WorkspaceRow]
    @Environment(\.dynamicTypeSize) private var size
    @Environment(\.locale) private var locale

    private var separateCards: Bool {
        panel.isStockList || ["serverStorage", "serverJournal", "serverUsers", "serverProfiles",
         "serverProfileUsers", "serverReminders", "serverAlerts", "serverInbox", "serverDeliveries",
         "serverFiles", "serverFolders", "serverArchivedFiles", "serverSources", "serverIntegrations"].contains(panel.title)
    }
    private var timeline: Bool {
        ["serverPlantHistory", "serverJournal", "serverStockMovements", "serverInbox", "serverPlanningDay",
         "serverPlanningUpcoming", "serverReminders", "serverAlerts"].contains(panel.title)
    }

    var body: some View {
        let isShortcut: (WorkspaceRow) -> Bool = {
            panel.isDirectory && !$0.screen.isEmpty && $0.name.isEmpty && $0.at == nil && $0.thumbnail == nil
        }
        let shortcuts = rows.filter(isShortcut)
        let list = rows.filter { !isShortcut($0) }
        let columns = Array(repeating: GridItem(.flexible(), spacing: 12, alignment: .top), count: size.isAccessibilitySize ? 1 : 2)
        VStack(alignment: .leading, spacing: 12) {
            if !shortcuts.isEmpty { tiles(shortcuts, columns: columns) }
            if separateCards && !list.isEmpty {
                LazyVGrid(columns: [GridItem(size.isAccessibilitySize ? .flexible() : .adaptive(minimum: 294), spacing: 12, alignment: .top)], spacing: 12) {
                    ForEach(list.indices, id: \.self) { i in
                        let row = list[i]
                        linked(row) {
                            ConnectedCollectionCard(panel: panel, row: row)
                        }
                    }
                }
            } else if !list.isEmpty {
                VStack(spacing: 0) {
                    ForEach(list.indices, id: \.self) { i in
                        if i > 0 { Divider().padding(.leading, timeline ? 44 : 0) }
                        let row = list[i]
                        linked(row) {
                            line(row)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .connectedCard()
            }
        }
    }

    @ViewBuilder private func linked<Content: View>(_ row: WorkspaceRow, @ViewBuilder content: () -> Content) -> some View {
        if row.screen.isEmpty {
            content().textSelection(.enabled)
        } else {
            NavigationLink(value: row.route) { content() }
                .buttonStyle(.plain)
                .accessibilityElement(children: .combine)
        }
    }

    private func tiles(_ items: [WorkspaceRow], columns: [GridItem]) -> some View {
        LazyVGrid(columns: columns, alignment: .leading, spacing: 12) {
            ForEach(items.indices, id: \.self) { index in
                let row = items[index]
                linked(row) {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack(spacing: 6) {
                            glyph(row)
                            Spacer(minLength: 0)
                            if !row.screen.isEmpty { arrow }
                        }
                        Text(panel.caption(row.label, using: label))
                            .font(.subheadline.weight(.semibold))
                            .fixedSize(horizontal: false, vertical: true)
                        metadata(row)
                    }
                    .frame(maxWidth: .infinity, minHeight: 64, alignment: .topLeading)
                    .padding(12)
                    .connectedCard()
                }
            }
        }
    }

    private func glyph(_ row: WorkspaceRow) -> some View {
        let destructive = row.pageIcon == "trash"
        let accent = destructive ? AnyShapeStyle(.red) : row.warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint())
        return WebIcon(row.pageIcon, size: 17)
            .frame(width: 32, height: 32)
            .foregroundStyle(accent)
            .background(accent.opacity(0.12), in: .rect(cornerRadius: timeline ? 16 : 10))
            .accessibilityHidden(true)
    }

    private var arrow: some View {
        WebIcon("chevronRight", size: 14).foregroundStyle(.secondary)
            .accessibilityHidden(true)
    }

    private func line(_ row: WorkspaceRow) -> some View {
        let caption = row.label.isEmpty ? "" : panel.caption(row.label, using: label)
        return HStack(spacing: 12) {
            if let thumbnail = row.thumbnail {
                WorkspaceThumbnail(encoded: thumbnail)
            } else if !row.screen.isEmpty || timeline || row.warning {
                glyph(row)
            }
            VStack(alignment: .leading, spacing: 5) {
                if !row.name.isEmpty && !row.label.isEmpty && row.label != row.screen {
                    Text(caption).font(.caption.weight(.medium)).foregroundStyle(.secondary)
                }
                if !row.name.isEmpty || !caption.isEmpty {
                    Text(row.name.isEmpty ? caption : row.name)
                        .font(.subheadline.weight(row.screen.isEmpty ? .medium : .semibold))
                        .fixedSize(horizontal: false, vertical: true)
                }
                metadata(row)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if !row.screen.isEmpty { arrow }
        }
        .padding(.vertical, 10)
        .frame(minHeight: row.screen.isEmpty ? 36 : 52)
        .contentShape(.rect)
    }

    @ViewBuilder private func metadata(_ row: WorkspaceRow) -> some View {
        if !row.detail.isEmpty {
            Text(row.label == "harvestWeightGrams" ? LocalStage.formattedWeight(row.detail, locale: locale) : row.detail)
                .font(.subheadline).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        if !row.badge.isEmpty || row.at != nil {
            ConnectedTagLayout {
                if !row.badge.isEmpty {
                    ConnectedTag(title: panel.caption(row.badge, using: label),
                                 symbol: row.warning ? "warning" : "circle.fill",
                                 color: row.warning ? .orange : nil)
                }
                if let at = row.at {
                    Label(Date(timeIntervalSince1970: Double(at) / 1000).appFormatted(date: .numeric), webIcon: "clock", size: 13)
                        .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                }
            }
        }
    }
}
