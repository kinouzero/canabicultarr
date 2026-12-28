import SwiftUI

extension EnvironmentValues {
    @Entry var connectedMenu: Binding<Bool>? = nil
    @Entry var connectedSidebarVisible = false
    @Entry var connectedSiteRoutes: Binding<[WorkspaceRoute]>? = nil
}

extension View {
    func connectedDrawer(isPresented: Binding<Bool>, home: WorkspacePanel?, state: ConnectionState?,
                         appearance: Binding<NativeAppearance>, current: WorkspaceRoute?,
                         companion: ConnectionSection? = nil, signOut: @escaping () -> Void,
                         dashboard: @escaping () -> Void,
                         open: @escaping (WorkspaceRoute) -> Void,
                         section: @escaping (ConnectionSection) -> Void) -> some View {
        modifier(ConnectedDrawer(isPresented: isPresented, home: home, state: state, appearance: appearance,
                                 current: current, companion: companion, signOut: signOut, dashboard: dashboard,
                                 open: open, section: section))
    }

    // Use the links already returned for this site. Never infer a route from its name or the account role.
    func connectedSiteMenu(_ panel: WorkspacePanel?) -> some View {
        modifier(SiteMenuLinks(routes: ["serverOverviewWeek", "serverPlanningWeek"].compactMap { panel?.link($0)?.route }))
    }
}

private struct SiteMenuLinks: ViewModifier {
    let routes: [WorkspaceRoute]
    @Environment(\.connectedSiteRoutes) private var selection

    func body(content: Content) -> some View {
        content.onChange(of: routes, initial: true) { _, value in
            if selection?.wrappedValue != value { selection?.wrappedValue = value }
        }
    }
}

struct ConnectedMenuButton: View {
    @Environment(\.connectedMenu) private var menu
    @Environment(\.connectedSidebarVisible) private var sidebar

    var body: some View {
        if let menu, !sidebar {
            Button { menu.wrappedValue = true } label: {
                Label(label("connectedMenu"), webIcon: "menu")
            }
        }
    }
}

struct ConnectedBrand: View {
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        HStack(spacing: 8) {
            Image.appLogo(scheme)
                .resizable().scaledToFit().frame(width: 40, height: 40)
                .clipShape(.rect(cornerRadius: 10)).accessibilityHidden(true)
            Text(verbatim: "Canabicultarr").font(.headline).tracking(-0.4)
                .lineLimit(1).minimumScaleFactor(0.7)
                .accessibilityAddTraits(.isHeader)
        }
    }
}

private struct ConnectedDrawer: ViewModifier {
    @Binding var isPresented: Bool
    let home: WorkspacePanel?
    let state: ConnectionState?
    @Binding var appearance: NativeAppearance
    let current: WorkspaceRoute?
    let companion: ConnectionSection?
    let signOut: () -> Void
    let dashboard: () -> Void
    let open: (WorkspaceRoute) -> Void
    let section: (ConnectionSection) -> Void
    @State private var expanded: Set<String> = [ConnectedSection.culture.rawValue]
    @State private var siteRoutes: [WorkspaceRoute] = []
    @State private var searching = false
    @State private var fitsSidebar = false
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var directories: [String: [WorkspaceRow]] = [:]
    @AppStorage("connectedQuickAccess") private var saved = "serverDashboard,serverPlants,serverChannels"
    @Environment(\.connectedSource) private var source
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var available: Bool { state?.canUseWorkspace == true && home != nil }

    private var sidebar: Bool {
        fitsSidebar && !typeSize.isAccessibilitySize && available && home?.link("serverDashboard") != nil
    }

    private var pages: [ConnectedShortcut] {
        guard available, let home else { return [] }
        var result: [ConnectedShortcut] = []
        if let page = home.link("serverDashboard") {
            result.append(ConnectedShortcut(row: page, parent: .account))
        }
        let groups = home.homeSections
        for group in [ConnectedSection.culture, .monitoring, .integrations, .administration, .account] {
            for row in groups[group] ?? [] {
                result.append(ConnectedShortcut(row: row, parent: group))
                for child in directories[row.screen] ?? [] {
                    result.append(ConnectedShortcut(row: child, parent: group))
                }
            }
            if group == .culture { result += siteRoutes.map(ConnectedShortcut.init(siteRoute:)) }
        }
        return result
    }

    private var targets: [WorkspaceRoute] {
        guard available, let home else { return [] }
        let screens = ["serverMonitoring", "serverSettings", "serverIntegrations"]
        return screens.compactMap { screen in
            guard let page = home.link(screen) else { return nil }
            let need = searching || ((sidebar || isPresented) && expanded.contains(ConnectedSection.forScreen(screen).rawValue))
                || (screen == "serverMonitoring" && home.link("serverDashboard") != nil)
            return need ? page.route : nil
        }
    }

    private func loadDirectories(_ targets: [WorkspaceRoute]) async {
        guard case let .connected(account, _, _, denied) = source else { return }
        for route in targets where directories[route.screen] == nil {
            do {
                let response = try await account.dashboardPage(route.screen, id: route.id)
                guard !Task.isCancelled else { return }
                directories[route.screen] = response.panel?.menuShortcuts
            } catch {
                guard !Task.isCancelled else { return }
                // The original directory link stays accessible when its shortcuts cannot be loaded.
                if let failure = error as? ConnectionFailure, failure.lostWorkspaceAccess { denied(failure.key); return }
            }
        }
    }

    private func select(_ route: WorkspaceRoute) {
        isPresented = false
        searching = false
        if route.screen == "serverDashboard" { dashboard() }
        else { open(route) }
    }

    private func destinations(_ home: WorkspacePanel, _ state: ConnectionState) -> some View {
        ScrollView {
            ConnectedDestinations(home: home, state: state, appearance: $appearance, expanded: $expanded,
                current: current, companion: companion, siteRoutes: siteRoutes, directories: directories,
                signOut: { isPresented = false; signOut() },
                search: { isPresented = false; searching = true },
                dashboard: { isPresented = false; dashboard() },
                open: { isPresented = false; open($0) }, section: { isPresented = false; section($0) })
                .padding(.horizontal, 12).padding(.bottom, 12)
        }
    }

    func body(content: Content) -> some View {
        let pages = self.pages
        let favorites = saved.split(separator: ",").compactMap { key in pages.first { $0.id == key } }
        let targets = self.targets
        let showingDrawer = available && isPresented && !sidebar
        HStack(spacing: 0) {
            if sidebar, let home, let state {
                destinations(home, state)
                    .padding(.top, 12)
                    .frame(width: DashboardLayout.sidebarWidth)
                    .background(CultivationBackground(panel: true))
                Divider()
            }
            VStack(spacing: 0) {
                content
                #if os(iOS)
                if !sidebar, available, companion == nil, home?.link("serverDashboard") != nil,
                   current == nil || pages.contains(where: { $0.route == current }) {
                    ConnectedShortcutBar(pages: favorites, current: current, open: select, search: { searching = true })
                }
                #endif
            }
        }
        .onGeometryChange(for: Bool.self) { $0.size.width >= DashboardLayout.sidebarThreshold } action: {
            fitsSidebar = $0
        }
        .onChange(of: sidebar) { if sidebar { isPresented = false } }
        .environment(\.connectedSidebarVisible, sidebar)
        .environment(\.connectedSiteRoutes, $siteRoutes)
        .task(id: targets) { await loadDirectories(targets) }
        .sheet(isPresented: $searching) {
            if available {
                ConnectedQuickSearch(pages: pages, favorites: favorites, saved: $saved, open: select)
                    #if os(macOS)
                    .frame(minWidth: 450, minHeight: 420)
                    #else
                    .presentationDetents([.large])
                    #endif
            }
        }
        .disabled(showingDrawer)
        .accessibilityHidden(showingDrawer)
        .overlay(alignment: .leading) {
            if showingDrawer, let state, let home {
                Color.black.opacity(0.38).ignoresSafeArea()
                    .onTapGesture { isPresented = false }
                    .accessibilityHidden(true)
                    .transition(.opacity)
                GeometryReader { proxy in
                    VStack(spacing: 0) {
                        HStack {
                            Button { isPresented = false; dashboard() } label: { ConnectedBrand() }
                                .buttonStyle(.plain)
                            Spacer(minLength: 0)
                            Button { isPresented = false } label: {
                                Label(label("close"), webIcon: "close")
                            }
                            .keyboardShortcut(.cancelAction)
                            .labelStyle(.iconOnly)
                            .buttonStyle(ConnectedIconStyle())
                        }
                        .padding(.horizontal, 16).padding(.vertical, 12)
                        destinations(home, state)
                    }
                    .frame(width: min(proxy.size.width * 0.86, 320))
                    .background(CultivationBackground(panel: true))
                    .accessibilityAddTraits(.isModal)
                    .accessibilityAction(.escape) { isPresented = false }
                }
                .transition(reduceMotion ? .opacity : .move(edge: .leading))
            }
        }
        .animation(reduceMotion ? nil : .easeOut(duration: 0.2), value: isPresented)
        .onChange(of: available) { _, enabled in
            if !enabled {
                isPresented = false
                searching = false
                siteRoutes.removeAll()
                directories.removeAll()
            }
        }
    }
}

struct ConnectedDestinations: View {
    let home: WorkspacePanel?
    let state: ConnectionState
    @Environment(\.connectedSidebarVisible) private var sidebar
    @Binding var appearance: NativeAppearance
    @Binding var expanded: Set<String>
    var current: WorkspaceRoute?
    var companion: ConnectionSection?
    var siteRoutes: [WorkspaceRoute] = []
    var directories: [String: [WorkspaceRow]] = [:]
    var signOut: (() -> Void)?
    var search: (() -> Void)?
    var dashboard: (() -> Void)?
    let open: (WorkspaceRoute) -> Void
    let section: (ConnectionSection) -> Void

    var body: some View {
        let groups = home?.homeSections ?? [:]
        VStack(alignment: .leading, spacing: 12) {
            if let profile = home?.link("serverAccount") { account(profile) }
            if let search {
                Button(action: search) {
                    Label(label("searchWorkspace"), webIcon: "search")
                        .foregroundStyle(.secondary).font(.subheadline)
                        .padding(.horizontal, 12).frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                        .connectedInput()
                }
                .accessibilityIdentifier("connected.drawer.search")
                .keyboardShortcut("k", modifiers: .command)
            }
            if let dashboard {
                heading("connectedMenu")
                entry(label(home?.link("serverDashboard") != nil ? "dashboard" : "serverHome"),
                      "home", selected: current == nil && companion == nil, perform: dashboard)
            }
            VStack(spacing: 4) {
                if let rows = groups[.culture] {
                    group(.culture, "leaf", rows, routes: siteRoutes)
                }
                if let rows = groups[.monitoring] {
                    group(.monitoring, "monitor", rows)
                }
                expandable("nativeTools", "tools", selected: companion == .tools || companion == .light || companion == .sensors) {
                    tool(.tools, "microscope", title: label("trichomeTool"))
                    tool(.light, "sun")
                    tool(.sensors, "bluetooth")
                }
                if let rows = groups[.integrations] {
                    group(.integrations, "plug", rows)
                }
                if let rows = groups[.administration] {
                    group(.administration, "shield", rows)
                }
                if let rows = groups[.other] { group(.other, "layoutGrid", rows) }
            }
            Divider()
            heading("connectedApp")
            VStack(spacing: 4) {
                if groups[.offline] != nil || state.media != nil || state.stock != nil || state.journal != nil {
                    expandable("connectedTransfers", "refresh") {
                        if let rows = groups[.offline] { links(rows, group: .offline) }
                        if state.media != nil {
                            tool(.plants, "leaf")
                            tool(.files, "folder")
                        }
                        if state.stock != nil { tool(.inventory, "inventory") }
                        if state.journal != nil { tool(.journal, "journal") }
                    }
                }
                tool(.connection, "shield")
                HStack(spacing: 8) {
                    tool(.about, "info")
                    AppearanceMenu(appearance: $appearance)
                        .menuStyle(.button).menuIndicator(.hidden)
                        .labelStyle(.iconOnly).buttonStyle(ConnectedIconStyle())
                    if sidebar { logout }
                }
            }
        }
        .buttonStyle(.plain)
    }

    private func tool(_ page: ConnectionSection, _ icon: String, title: String? = nil) -> some View {
        entry(title ?? label(page.rawValue), icon, selected: companion == page) { section(page) }
    }

    private func account(_ profile: WorkspaceRow) -> some View {
        let initials = profile.name.split(whereSeparator: \.isWhitespace).prefix(2).compactMap(\.first)
        return HStack(spacing: 8) {
            Button { open(profile.route) } label: {
                HStack(spacing: 10) {
                    ZStack {
                        Circle().fill(CultivationTint().opacity(0.14))
                        if initials.isEmpty { WebIcon("user") }
                        else { Text(String(initials).uppercased()).font(.subheadline.bold()).minimumScaleFactor(0.6) }
                    }
                    .foregroundStyle(CultivationTint())
                    .frame(width: 40, height: 40).accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 2) {
                        if !profile.name.isEmpty { Text(profile.name).font(.subheadline.bold()).lineLimit(1) }
                        Text(label("serverAccount")).font(.caption).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                .contentShape(.rect)
            }
            .accessibilityIdentifier("connected.drawer.account")
            .accessibilityLabel(label("serverAccount"))
            .accessibilityValue(profile.name)
            if let inbox = home?.link("serverInbox") {
                Button { open(inbox.route) } label: { Label(label(inbox.label), webIcon: "bell") }
                    .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
            }
            if !sidebar { logout }
        }
        .padding(8)
        .background(CultivationTint().opacity(0.06), in: .rect(cornerRadius: 12))
    }

    @ViewBuilder private var logout: some View {
        if let signOut {
            Button(action: signOut) { Label(label("disconnect"), webIcon: "logout") }
                .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
                .help(label("disconnect"))
        }
    }

    private func heading(_ key: String) -> some View {
        Text(label(key)).font(.caption2.bold()).tracking(1.3).textCase(.uppercase)
            .foregroundStyle(.secondary).padding(.horizontal, 12)
            .accessibilityAddTraits(.isHeader)
    }

    private func group(_ group: ConnectedSection, _ icon: String, _ rows: [WorkspaceRow],
                       routes: [WorkspaceRoute] = []) -> some View {
        let links = rows.sorted { priority($0) < priority($1) }.flatMap { row in
            [row] + (directories[row.screen] ?? [])
        }
        let selected = links.contains { ConnectedShortcut(row: $0, parent: group).matches(current) }
            || routes.contains { $0 == current }
        return expandable(group.rawValue, icon, selected: selected) {
            self.links(links, group: group)
            ForEach(routes, id: \.self) { route in
                let link = ConnectedShortcut(siteRoute: route)
                entry(link.title, link.icon, selected: route == current) { open(route) }
            }
        }
    }

    private func priority(_ row: WorkspaceRow) -> Int {
        switch row.screen {
        case "serverPlants", "serverPlantList", "guestPlants", "serverSettings", "serverMonitoring": 0
        case "serverStrains", "guestStrains", "serverInventory": 1
        case "serverLocations", "guestLocations", "serverFiles": 2
        default: 3
        }
    }

    private func links(_ rows: [WorkspaceRow], group: ConnectedSection) -> some View {
        ForEach(rows, id: \.route) { row in
            let link = ConnectedShortcut(row: row, parent: group)
            entry(link.title, link.icon, selected: link.matches(current)) { open(link.route) }
                .accessibilityIdentifier("connected.drawer." + link.id)
        }
    }

    private func expandable<Children: View>(_ key: String, _ icon: String, selected: Bool = false,
                                             @ViewBuilder children: () -> Children) -> some View {
        DashboardMenuGroup(key: key, icon: icon, selected: selected, expanded: $expanded, children: children())
    }

    private func entry(_ title: String, _ icon: String, selected: Bool = false,
                       perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            DashboardMenuLabel(title: title, icon: icon, selected: selected)
        }
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

struct DashboardMenuGroup<Children: View>: View {
    let key, icon: String
    var selected = false
    @Binding var expanded: Set<String>
    let children: Children

    var body: some View {
        let visible = expanded.contains(key)
        VStack(spacing: 4) {
            Button {
                if visible { expanded.remove(key) } else { expanded.insert(key) }
            } label: {
                DashboardMenuLabel(title: label(key), icon: icon, selected: selected, disclosure: visible)
            }
            .accessibilityAddTraits(selected ? .isSelected : [])
            .accessibilityValue(label(visible ? "connectedExpanded" : "connectedCollapsed"))
            if visible {
                VStack(spacing: 0) { children }
                    .padding(.leading, 8)
                    .overlay(alignment: .leading) { Rectangle().fill(CultivationTint().opacity(0.2)).frame(width: 1) }
                    .padding(.leading, 20)
            }
        }
    }
}

struct DashboardMenuLabel: View {
    let title: String
    let icon: String
    var selected = false
    var disclosure: Bool? = nil

    var body: some View {
        HStack(spacing: 12) {
            WebIcon(icon).frame(width: 20).accessibilityHidden(true)
            Text(title).fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            if let disclosure {
                WebIcon(disclosure ? "chevron" : "chevronRight", size: 14)
                    .accessibilityHidden(true)
            } else if selected {
                Circle().frame(width: 7, height: 7)
            }
        }
        .foregroundStyle(selected && disclosure == nil ? AnyShapeStyle(CultivationBackground(panel: true)) : AnyShapeStyle(.primary))
        .font(.subheadline.weight(selected || disclosure != nil ? .semibold : .medium))
        .multilineTextAlignment(.leading)
        .padding(.horizontal, 12).padding(.vertical, 6)
        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
        .background(CultivationTint().opacity(selected ? (disclosure == nil ? 1 : 0.1) : 0), in: .rect(cornerRadius: 11))
        .contentShape(.rect)
    }
}
