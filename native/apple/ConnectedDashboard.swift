import SwiftUI

extension ServerAccount {
    func dashboardPage(_ screen: String, id: String = "", page: Int = 1) throws -> WorkspaceResult {
        let response = try workspace(screen: screen, id: id, page: page, search: "", values: nil)
        guard response.status == 200, response.panel != nil else {
            throw ConnectionFailure(response.error ?? "invalidServerResponse")
        }
        return response
    }
}

// Read only the chosen site and expanded branches. Keep earlier groups visible during pagination.
struct DashboardReader<Header: View, Content: View>: View {
    let account: ServerAccount
    let route: WorkspaceRoute
    let denied: (String) -> Void
    var expanded = true
    var pinnedSite: WorkspaceRow?
    var spacing: CGFloat = 12
    @ViewBuilder let header: (WorkspacePanel?) -> Header
    @ViewBuilder let content: (WorkspacePanel, [WorkspaceRow]) -> Content

    @State private var first: WorkspacePanel?
    @State private var places: [WorkspaceRow] = []
    @State private var loaded = 0
    @State private var page = 1
    @State private var more = false
    @State private var error: String?
    @State private var retry = 0

    var body: some View {
        VStack(alignment: .leading, spacing: spacing) {
            header(first)
            if expanded {
                if let first {
                    if more, let pinnedSite, !places.contains(where: { $0.id == pinnedSite.id }) {
                        content(first, [pinnedSite] + places)
                    } else {
                        content(first, places)
                    }
                }
                if let error {
                    ConnectedRetry(error: error) { retry += 1 }
                } else if page > loaded {
                    ProgressView().accessibilityLabel(label("busy")).frame(maxWidth: .infinity, minHeight: 44)
                } else if more {
                    Button { page += 1 } label: {
                        Label(label(route.screen == "serverDashboard" ? "connectedMoreSites" : "connectedMorePlaces"),
                              webIcon: "plus")
                    }.buttonStyle(.bordered)
                }
            }
        }
        .task(id: [page, retry, expanded ? 1 : 0]) {
            guard expanded, page > loaded else { return }
            error = nil
            do {
                let response = try await account.dashboardPage(route.screen, id: route.id, page: page)
                guard !Task.isCancelled, let panel = response.panel else { return }
                if page == 1 { first = panel }
                let rows = panel.dashboardPlaces(parent: route.id)
                var seen = Set(places.map(\.id))
                places.append(contentsOf: rows.filter { seen.insert($0.id).inserted })
                more = response.hasNext && !rows.isEmpty
                loaded = page
            } catch {
                guard !Task.isCancelled else { return }
                if let failure = error as? ConnectionFailure, failure.lostWorkspaceAccess { denied(failure.key); return }
                self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
            }
        }
    }
}

struct ConnectedDashboard: View {
    let account: ServerAccount
    let home: WorkspacePanel
    let revision: Int
    @Binding var selectedSite: WorkspaceRow?
    let refresh: () -> Void
    let denied: (String) -> Void
    @State private var showChannels = true

    var body: some View {
        DashboardReader(account: account, route: WorkspaceRoute(screen: "serverDashboard", id: ""),
                        denied: denied, pinnedSite: selectedSite, header: { _ in EmptyView() }) { panel, sites in
            if let site = sites.first(where: { $0.id == selectedSite?.id }) ?? sites.first {
                HStack(spacing: 8) {
                    Label(label("connectedYourPlants"), webIcon: "leaf")
                        .font(.headline).accessibilityAddTraits(.isHeader)
                    Spacer(minLength: 0)
                    Menu {
                        if let all = home.link("serverDashboard") {
                            NavigationLink(value: all.route) {
                                Label(label("connectedSites"), webIcon: "building")
                            }
                        }
                        ForEach(panel.rows.filter { ["serverPlanningWeek", "serverOverviewWeek"].contains($0.screen) },
                                id: \.route) { row in
                            NavigationLink(value: row.route) { Label(label(row.label), webIcon: row.connectedIcon) }
                        }
                    } label: {
                        Label(label("connectedAllSites"), webIcon: "building")
                            .font(.caption.weight(.medium))
                    }.menuStyle(.button).buttonStyle(.plain).foregroundStyle(CultivationTint())
                }
                DashboardReader(account: account, route: site.route, denied: denied) { group in
                    siteBar(site, sites: sites, panel: group)
                } content: { group, rooms in
                    DashboardSummary(panel: group, strains: home.link("serverStrains"))
                    DashboardContent(account: account, panel: group, places: rooms, level: 0,
                                     showChannels: showChannels, denied: denied)
                }
                .id(site.id)
            } else {
                ContentUnavailableView {
                    Label(label("serverEmpty"), webIcon: "building")
                } actions: {
                    Button(action: refresh) { Label(label("refresh"), webIcon: "refresh") }
                    if let locations = home.link("serverLocations") {
                        NavigationLink(label(locations.label), value: locations.route)
                    }
                }
            }
        }
        .id(revision)
    }

    private func siteBar(_ site: WorkspaceRow, sites: [WorkspaceRow], panel: WorkspacePanel?) -> some View {
        DashboardSiteBar(name: site.name) { stacked in
            Menu {
                ForEach(sites, id: \.id) { option in
                    Button { selectedSite = option } label: {
                        Label(option.name, webIcon: option.id == site.id ? "check" : "building")
                    }
                }
            } label: {
                DashboardSiteName(name: site.name, stacked: stacked, selectable: true)
            }
            .menuStyle(.button).menuIndicator(.hidden).buttonStyle(.plain)
            .accessibilityLabel(label("connectedSitePicker")).accessibilityValue(site.name)
            HStack(spacing: 8) {
                Button { showChannels.toggle() } label: {
                    Label(label(showChannels ? "connectedHideChannels" : "connectedShowChannels"),
                          webIcon: showChannels ? "eye" : "eyeOff")
                }
                if let planning = panel?.link("serverPlanningWeek") {
                    NavigationLink(value: planning.route) { Label(label("agenda"), webIcon: "calendar") }
                }
                if let batch = panel?.link("serverPlants") {
                    NavigationLink(value: batch.route) { Label(label(batch.label), webIcon: "check") }
                }
                Button(action: refresh) { Label(label("refresh"), webIcon: "refresh") }
                if let create = panel?.dashboardCreation {
                    NavigationLink(value: create) { Label(label("serverPlantBatch"), webIcon: "plus") }
                }
            }
            .labelStyle(.iconOnly).buttonStyle(ConnectedIconStyle())
        }
        .connectedSiteMenu(panel)
    }
}

private struct DashboardSummary: View {
    let panel: WorkspacePanel
    let strains: WorkspaceRow?

    var body: some View {
        let filters = panel.rows.filter { $0.screen == "serverDashboardPlants" && $0.label != "serverViewAll" }
        let count = panel.rows.first { $0.label == "serverStrains" }
        DashboardMetrics(count: filters.count + (count == nil ? 0 : 1)) {
            ForEach(filters, id: \.route) { row in
                NavigationLink(value: row.route) { tile(row) }.buttonStyle(.plain)
            }
            if let count {
                if let strains {
                    NavigationLink(value: strains.route) { tile(count) }.buttonStyle(.plain)
                } else { tile(count) }
            }
        }
    }

    private func tile(_ row: WorkspaceRow) -> some View {
        let (key, icon, color): (String, String, Color?) = switch row.label {
        case "serverDashboardPlanned": (row.label, "clock", .blue)
        case "serverDashboardDue": ("connectedNeedsAction", "bell", .orange)
        case "serverStrains": ("strains", "strain", .teal)
        default: (row.label, "leaf", nil)
        }
        let selected = row.badge == "serverCurrentFilter"
        return DashboardMetric(title: label(key), icon: icon, color: color, value: row.name, selected: selected)
    }
}

struct DashboardMetric: View {
    @Environment(\.nativePalette) private var palette
    @Environment(\.colorScheme) private var scheme
    let title: String
    let icon: String
    let color: Color?
    let value: String
    let selected: Bool
    @Environment(\.dynamicTypeSize) private var size

    var body: some View {
        let tint = color ?? palette.colors(scheme).accent
        HStack(spacing: 9) {
            WebIcon(icon, size: 19)
                .foregroundStyle(selected ? AnyShapeStyle(CultivationBackground(panel: true)) : AnyShapeStyle(tint))
                .frame(width: 32, height: 32)
                .background(selected ? AnyShapeStyle(CultivationTint()) : AnyShapeStyle(tint.opacity(0.12)),
                            in: .rect(cornerRadius: 10))
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.caption.weight(.medium)).foregroundStyle(.secondary)
                    .minimumScaleFactor(0.8).lineLimit(size.isAccessibilitySize ? nil : 2)
                Text(value).font(.title3.bold().monospacedDigit())
            }
            .multilineTextAlignment(.leading)
        }
        .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
        .padding(10)
        .background(CultivationTint().opacity(selected ? 0.06 : 0))
        .background(CultivationBackground(panel: true))
        .clipShape(.rect(cornerRadius: 15))
        .overlay(RoundedRectangle(cornerRadius: 15).strokeBorder(CultivationTint().opacity(selected ? 0.8 : 0.2)))
        .contentShape(.rect)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

private struct DashboardContent: View {
    let account: ServerAccount
    let panel: WorkspacePanel
    let places: [WorkspaceRow]
    let level: Int
    let showChannels: Bool
    let denied: (String) -> Void
    @State private var channelsExpanded = true

    var body: some View {
        let channels = panel.rows.filter { $0.screen == "serverChannel" }
        let plants = panel.rows.filter { $0.screen == "serverPlant" }
        VStack(alignment: .leading, spacing: 12) {
            if let warning = panel.rows.first(where: { $0.warning && $0.screen.isEmpty }) {
                Label(label(warning.label), webIcon: "wifi.slash").font(.caption)
            }
            if level == 0 { controls }
            if showChannels && !channels.isEmpty {
                HStack(spacing: 8) {
                    if let settings = panel.link("serverLocationChannels") {
                        NavigationLink(value: settings.route) {
                            Label(label(settings.label), webIcon: "settings")
                        }.buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
                    }
                    DashboardDisclosure(title: label("channels"), symbol: "sensor",
                                        expanded: $channelsExpanded, count: channels.count)
                }
                if channelsExpanded {
                    ScrollView(.horizontal, showsIndicators: false) {
                        LazyHStack(alignment: .top, spacing: 12) {
                            ForEach(channels, id: \.id) { row in
                                NavigationLink(value: row.route) {
                                    ConnectedChannelTile(row: row, panel: panel).frame(width: 188)
                                }.buttonStyle(.plain)
                            }
                        }
                    }
                }
            }
            ForEach(places, id: \.id) { place in
                DashboardBranch(account: account, place: place, level: level + 1,
                                showChannels: showChannels, denied: denied,
                                expanded: place.id == places.first?.id)
            }
            if !plants.isEmpty {
                if !places.isEmpty, let direct = panel.rows.first(where: { $0.label.hasPrefix("serverDashboardDirect") }) {
                    Text(label(direct.label)).font(.subheadline.weight(.semibold)).foregroundStyle(.secondary)
                }
                ScrollView(.horizontal) {
                    // The server caps each row at ten plants. Measure all ten so a taller
                    // card (wrapped tags or expanded channels) is never clipped by the first.
                    HStack(alignment: .top, spacing: DashboardLayout.gap) {
                        ForEach(plants, id: \.id) { row in
                            ConnectedPlantCard(row: row, panel: panel)
                                .dashboardCardWidth()
                        }
                        if let all = panel.rows.first(where: { $0.label == "serverViewAll" }) {
                            NavigationLink(value: all.route) {
                                Label(label(all.label), webIcon: "arrow")
                                    .padding().frame(minHeight: 140).cultivationPanel()
                            }.buttonStyle(.plain)
                        }
                    }
                    .scrollTargetLayout()
                }
                .scrollTargetBehavior(.viewAligned(limitBehavior: .always))
                .scrollIndicatorsFlash(onAppear: plants.count > 1)
            } else if places.isEmpty && channels.isEmpty {
                Label(label("connectedEmptyGroup"), webIcon: "leaf")
                    .font(.subheadline).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading).cultivationPanel()
            }
        }
    }

    private var controls: some View {
        HStack(spacing: 8) {
            if let list = panel.link("serverPlantList") {
                NavigationLink(value: list.route) {
                    HStack {
                        WebIcon("search")
                        Text(label("connectedOpenFilters")).lineLimit(1)
                        Spacer(minLength: 0)
                        WebIcon("chevronRight", size: 15)
                    }
                    .font(.subheadline).foregroundStyle(.secondary)
                    .padding(.horizontal, 12).frame(minHeight: 40)
                    .background(CultivationBackground(panel: true), in: .rect(cornerRadius: 11))
                    .overlay(RoundedRectangle(cornerRadius: 11).strokeBorder(CultivationTint().opacity(0.28)))
                }.buttonStyle(.plain)
            }
            DashboardOptions(panel: panel, site: true)
        }
    }
}

private struct DashboardOptions: View {
    let panel: WorkspacePanel
    var site = false

    private var actions: [WorkspaceRow] {
        panel.rows.filter { row in
            switch row.screen {
            case "", "serverPlant", "serverChannel", "serverDashboardGroup": false
            case "serverDashboardPlants": !site && row.label != "serverViewAll"
            case "serverPlantList", "serverPlanningWeek", "serverPlants": !site
            default: true
            }
        }
    }

    var body: some View {
        let options = actions
        if !options.isEmpty {
            Menu {
                ForEach(options, id: \.route) { row in
                    NavigationLink(value: row.route) {
                        Label(label(row.label) + (row.name.isEmpty ? "" : " · " + row.name),
                              webIcon: row.connectedIcon)
                    }
                }
            } label: {
                Label(label("connectedMore"), webIcon: "more")
            }
            .menuStyle(.button).menuIndicator(.hidden)
            .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
        }
    }
}

private struct DashboardBranch: View {
    let account: ServerAccount
    let place: WorkspaceRow
    let level: Int
    let showChannels: Bool
    let denied: (String) -> Void
    @State var expanded: Bool

    var body: some View {
        DashboardReader(account: account, route: place.route, denied: denied, expanded: expanded) { panel in
            HStack(spacing: 8) {
                DashboardDisclosure(title: place.name, symbol: level == 1 ? "home" : "zone",
                                    expanded: $expanded, count: nil)
                if let panel, expanded { DashboardOptions(panel: panel) }
            }
        } content: { panel, groups in
            DashboardContent(account: account, panel: panel, places: groups, level: level,
                             showChannels: showChannels, denied: denied)
        }
    }
}

struct DashboardDisclosure: View {
    @Environment(\.dynamicTypeSize) private var size
    let title: String
    let symbol: String
    @Binding var expanded: Bool
    let count: Int?

    var body: some View {
        Button { expanded.toggle() } label: {
            HStack(spacing: 9) {
                WebIcon(symbol).frame(width: 24, height: 24)
                    .foregroundStyle(CultivationTint())
                Text(title).lineLimit(size.isAccessibilitySize ? nil : 2).font(.subheadline.weight(.semibold))
                if let count { Text(count, format: .number).font(.caption.monospacedDigit()).foregroundStyle(.secondary) }
                Spacer(minLength: 0)
                WebIcon(expanded ? "chevron" : "chevronRight", size: 16)
            }
            .padding(.horizontal, 12)
            .frame(minHeight: 40)
            .background(CultivationTint().opacity(count == nil ? 0.1 : 0.04), in: .rect(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(CultivationTint().opacity(0.24)))
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityValue(label(expanded ? "connectedExpanded" : "connectedCollapsed"))
    }
}
