import SwiftUI

struct ConnectedShortcut: Identifiable {
    let route: WorkspaceRoute
    let title, section, icon: String

    // Persist only page names. Rebuild routes from the current server's permissions and selected site.
    var id: String {
        switch route.screen {
        case "serverPlantList": "serverPlants"
        case "serverSources": "serverSources." + route.id
        default: route.screen
        }
    }

    var collection: (screen: String, record: String)? {
        switch id {
        case "serverPlants": ("serverPlantList", "serverPlant")
        case "serverStrains": ("serverStrains", "serverStrain")
        case "serverHardware": ("serverHardware", "serverDevice")
        default: nil
        }
    }

    func matches(_ current: WorkspaceRoute?) -> Bool {
        if route.screen == "serverDashboard" { return current == nil }
        guard let current else { return false }
        if current == route { return true }
        switch current.screen {
        case "serverPlant", "serverPlantList", "serverDashboardPlants", "serverChooseStrain": return id == "serverPlants"
        case "serverStrain": return id == "serverStrains"
        case "serverLocation", "serverRooms", "serverZones": return id == "serverLocations"
        case "serverDevice": return id == "serverHardware"
        case "serverChannel": return id == "serverChannels"
        default: return false
        }
    }

    init(row: WorkspaceRow, parent: ConnectedSection) {
        route = row.route
        icon = row.pageIcon
        section = parent == .account ? "" : label(parent.rawValue)
        let key = switch row.screen {
        case "serverDashboard": "dashboard"
        case "serverPlants", "serverPlantList": "plants"
        case "serverLocations": "sites"
        case "serverReminders": "reminders"
        case "serverJournal": "journal"
        case "serverMonitoring": "connectedMonitoring"
        case "serverChannels": "measurements"
        case "serverIntegrations": "overview"
        case "serverSettings": "modeSettings"
        default: row.label
        }
        title = row.screen == "serverSources" && !row.name.isEmpty ? row.name : label(key)
    }

    init(siteRoute: WorkspaceRoute) {
        route = siteRoute
        section = label("connectedCulture")
        let overview = route.screen == "serverOverviewWeek"
        title = label(overview ? "overview" : "agenda")
        icon = overview ? "chart" : "calendar"
    }
}

struct ConnectedShortcutBar: View {
    let pages: [ConnectedShortcut]
    let current: WorkspaceRoute?
    let open: (WorkspaceRoute) -> Void
    let search: () -> Void
    @Environment(\.dynamicTypeSize) private var size

    var body: some View {
        HStack(spacing: 4) {
            ForEach(pages) { page in
                let title = page.id == "serverDashboard" ? label("connectedHome") : page.title
                shortcut(title, icon: page.icon, selected: page.matches(current)) { open(page.route) }
                    .accessibilityIdentifier("connected.quick." + page.id)
            }
            shortcut(label("searchWorkspace"), icon: "search", selected: false, perform: search)
                .accessibilityIdentifier("connected.quick.search")
                .keyboardShortcut("k", modifiers: .command)
        }
        .padding(.horizontal, 8).padding(.vertical, 5)
        .background(CultivationBackground(panel: true))
        .overlay(alignment: .top) { Divider() }
    }

    private func shortcut(_ title: String, icon: String, selected: Bool, perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            VStack(spacing: 4) {
                WebIcon(icon).frame(height: 22)
                if !size.isAccessibilitySize {
                    Text(title).font(.caption2.weight(.medium)).lineLimit(1).minimumScaleFactor(0.75)
                }
            }
            .foregroundStyle(selected ? AnyShapeStyle(CultivationTint()) : AnyShapeStyle(.primary))
            .frame(maxWidth: .infinity, minHeight: 50)
            .background(CultivationTint().opacity(selected ? 0.12 : 0), in: .rect(cornerRadius: 11))
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

struct ConnectedQuickSearch: View {
    let pages: [ConnectedShortcut]
    let favorites: [ConnectedShortcut]
    @Binding var saved: String
    let open: (WorkspaceRoute) -> Void
    @Environment(\.connectedSource) private var source
    @Environment(\.dismiss) private var dismiss
    @FocusState private var focused: Bool
    @State private var search = ""
    @State private var records: [WorkspaceRow] = []
    @State private var partial = false
    @State private var searching = false

    private var term: String { search.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var ids: [String] { favorites.map(\.id) }
    private var matches: [ConnectedShortcut] {
        if term.isEmpty { return favorites + pages.filter { !ids.contains($0.id) } }
        return pages.filter { ($0.title + " " + $0.section).localizedStandardContains(term) }
    }

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Label(label("searchWorkspace"), webIcon: "search")
                    .font(.headline).accessibilityAddTraits(.isHeader)
                Spacer()
                Button { dismiss() } label: { Label(label("close"), webIcon: "close") }
                    .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
                    .keyboardShortcut(.cancelAction)
            }
            HStack {
                TextField(label("connectedQuickSearch"), text: $search)
                    .textFieldStyle(.plain).focused($focused)
                    .accessibilityIdentifier("connected.search.query")
                    .onSubmit {
                        if let route = records.first?.route ?? matches.first?.route { open(route) }
                    }
                if !search.isEmpty {
                    Button { search = ""; focused = true } label: {
                        Label(label("clearValue"), webIcon: "close")
                    }.buttonStyle(.plain).labelStyle(.iconOnly)
                }
            }
            .padding(.horizontal, 12).frame(minHeight: 44).connectedInput()
            if term.isEmpty {
                Text(label("connectedShortcutHint")).font(.footnote).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            ScrollView {
                LazyVStack(spacing: 2) {
                    if searching { ProgressView(label("busy")).controlSize(.small) }
                    if partial { Text(label("connectedSearchPartial")).font(.caption).foregroundStyle(.secondary) }
                    if matches.isEmpty && records.isEmpty && !searching { Text(label("emptyWorkspace")) }
                    ForEach(records, id: \.route) { row in
                        let parent = pages.first { $0.collection?.record == row.screen }
                        result(row.name, section: parent?.title ?? label(row.label), icon: row.pageIcon, route: row.route)
                    }
                    ForEach(matches) { page in
                        HStack(spacing: 4) {
                            result(page.title, section: page.section, icon: page.icon, route: page.route)
                                .accessibilityIdentifier("connected.search.page." + page.id)
                            pin(page)
                        }
                    }
                }
            }
        }
        .padding(16)
        .background(CultivationBackground(panel: true))
        .onAppear { focused = true }
        .task(id: [term] + pages.compactMap { $0.collection?.screen }) { await findRecords(term) }
    }

    private func result(_ title: String, section: String, icon: String, route: WorkspaceRoute) -> some View {
        Button { open(route) } label: {
            HStack(spacing: 12) {
                WebIcon(icon).foregroundStyle(CultivationTint()).frame(width: 20)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.subheadline.weight(.medium))
                    if !section.isEmpty { Text(section).font(.caption).foregroundStyle(.secondary) }
                }
            }
            .multilineTextAlignment(.leading)
            .frame(maxWidth: .infinity, minHeight: 46, alignment: .leading)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
    }

    private func pin(_ page: ConnectedShortcut) -> some View {
        let pinned = ids.contains(page.id)
        return Button {
            saved = (pinned ? ids.filter { $0 != page.id } : ids + [page.id]).joined(separator: ",")
        } label: {
            WebIcon(pinned ? "starFilled" : "star")
                .foregroundStyle(pinned ? AnyShapeStyle(CultivationTint()) : AnyShapeStyle(.secondary))
                .frame(width: 44, height: 44).contentShape(.rect)
        }
        .buttonStyle(.plain)
        .disabled(!pinned && ids.count >= 3)
        .accessibilityLabel(label(pinned ? "serverUnpinChannel" : "serverPinChannel") + " " + page.title)
        .accessibilityIdentifier("connected.search.pin." + page.id)
    }

    private func findRecords(_ value: String) async {
        records = []
        partial = false
        searching = false
        guard value.count >= 2, value.utf16.count <= 120, case let .connected(account, _, _, denied) = source else { return }
        searching = true
        do {
            try await Task.sleep(for: .milliseconds(300))
            for collection in pages.compactMap(\.collection) {
                try Task.checkCancellation()
                let result = try await account.workspace(screen: collection.screen, id: "", page: 1, search: value, values: nil)
                try Task.checkCancellation()
                guard result.status == 200, let panel = result.panel else { partial = true; continue }
                records += panel.rows.lazy.filter { $0.screen == collection.record && !$0.name.isEmpty }.prefix(4)
            }
        } catch {
            guard !Task.isCancelled else { return }
            if let error = error as? ConnectionFailure, error.lostWorkspaceAccess { denied(error.key); return }
            partial = true
        }
        searching = false
    }
}
