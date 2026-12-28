import SwiftUI

enum ConnectionSection: String {
    case tools = "nativeTools"
    case light = "lightTool"
    case sensors = "bleTitle"
    case about = "aboutNative"
    case connection = "connectedSession"
    case plants = "connectedPlantCopies"
    case files = "offlineFiles"
    case inventory = "connectedStockCopies"
    case journal = "connectedJournalCopies"
}

struct ConnectedHome: View {
    let account: ServerAccount
    let state: ConnectionState
    @Binding var appearance: NativeAppearance
    let revision: Int
    let busy: Bool
    let open: (WorkspaceRoute) -> Void
    let section: (ConnectionSection) -> Void
    let refresh: () -> Void
    let denied: (String) -> Void

    @Binding var home: WorkspacePanel?
    @Binding var showMenu: Bool
    @Environment(\.connectedSiteRoutes) private var siteRoutes
    @Environment(\.connectedSidebarVisible) private var sidebar
    @State private var expanded: Set<String> = [ConnectedSection.culture.rawValue]
    @State private var error: String?
    @State private var loaded: Int?
    @State private var selectedSite: WorkspaceRow?

    private var dashboard: WorkspaceRow? { home?.link("serverDashboard") }

    var body: some View {
        VStack(spacing: 0) {
            header
            if dashboard == nil && (home != nil || error != nil || !state.canUseWorkspace) {
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        if let home, !home.subject.isEmpty {
                            Label(home.subject, webIcon: "building").font(.headline)
                        }
                        status
                        if let error { ConnectedRetry(error: error, retry: refresh) }
                        ConnectedDestinations(home: home, state: state, appearance: $appearance, expanded: $expanded,
                                              open: open, section: section)
                    }
                    .padding(16)
                    .frame(maxWidth: 620)
                    .frame(maxWidth: .infinity)
                }
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        status
                        if let home, dashboard != nil {
                            ConnectedDashboard(account: account, home: home, revision: revision,
                                               selectedSite: $selectedSite, refresh: refresh, denied: denied)
                        } else {
                            ProgressView(label("busy")).frame(maxWidth: .infinity).padding(.top, 40)
                        }
                    }
                    .padding(16)
                    .frame(maxWidth: DashboardLayout.maxWidth, alignment: .leading)
                    .frame(maxWidth: .infinity)
                }
            }
        }
        .background(CultivationBackground())
        .disabled(busy)
        #if os(iOS)
        .toolbar(.hidden, for: .navigationBar)
        #endif
        .task(id: revision) { await loadHome() }
    }

    @ViewBuilder private var status: some View {
        if let issue = state.issue {
            Label(label(issue), webIcon: "warning")
                .font(.subheadline).foregroundStyle(.secondary)
        }
        if home?.rows.contains(where: { $0.label == "offlineWorkspace" }) == true {
            Label(label("offlineWorkspace"), webIcon: "wifi.slash").font(.callout)
        }
        if state.pending > 0 {
            Button {
                section(.connection)
            } label: {
                Label(label("pending") + " · \(state.pending)", webIcon: "refresh")
                    .font(.subheadline.weight(.medium))
            }
        }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                if dashboard != nil { ConnectedMenuButton() }
                ConnectedBrand()
                Spacer(minLength: 0)
                if busy {
                    ProgressView().accessibilityLabel(label("busy"))
                }
            }
            .labelStyle(.iconOnly)
            .buttonStyle(ConnectedIconStyle())
            if sidebar {
                breadcrumb
            } else if dashboard != nil {
                Button { showMenu = true } label: {
                    HStack(spacing: 6) {
                        breadcrumb
                        WebIcon("chevronRight", size: 13)
                    }
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(CultivationTint())
                    .frame(minHeight: 28)
                    .contentShape(.rect)
                }
                .buttonStyle(.plain)
                .padding(.leading, 50)
            }
        }
        .padding(.horizontal, 16).padding(.top, 12)
        .padding(.bottom, sidebar ? 12 : 0)
        .background(CultivationBackground(panel: sidebar))
        .overlay(alignment: .bottom) { if sidebar { Divider() } }
    }

    private var breadcrumb: some View {
        Label(label("dashboard"), webIcon: "home", size: 14)
            .labelStyle(.titleAndIcon)
            .font(.caption.weight(.semibold))
            .foregroundStyle(CultivationTint())
    }

    private func loadHome() async {
        guard loaded != revision else { return }
        siteRoutes?.wrappedValue = []
        guard state.canUseWorkspace else { home = nil; return }
        error = nil
        do {
            let response = try await account.dashboardPage("serverHome")
            try Task.checkCancellation()
            home = response.panel
            loaded = revision
        } catch {
            guard !Task.isCancelled else { return }
            if let failure = error as? ConnectionFailure, failure.lostWorkspaceAccess { denied(failure.key); return }
            home = nil
            self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
        }
    }
}

extension WorkspaceRow {
    var connectedIcon: String {
        switch screen {
        case "serverDashboard": "home"
        case "serverPlants", "serverPlantList", "serverPlant", "guestPlants": "leaf"
        case "serverDashboardPlants": "table"
        case "serverPlantHistory": "clock"
        case "serverPlantDevices", "serverHardware", "serverDevice": "device"
        case "serverChannels": "chart"
        case "serverPlantChannels", "serverChannel": "sensor"
        case "serverPlantReminders", "serverAlerts": "bell"
        case "serverPlantDurations", "serverStrainDurations": "clock"
        case "serverPlantPlaces": "location"
        case "serverPlantPots", "serverChangePot": "pot"
        case "serverPlantStrains", "serverStrain": "strain"
        case "serverChooseStrain", "serverAddStrain": "plus"
        case "serverTakeCuttings", "serverCuttings": "sprout"
        case "serverEditStrain", "serverEditPlant": "edit"
        case "serverPlantPhotos", "serverStrainPhotos": "image"
        case "serverMaintainPlant", "serverCareBatch": "scissors"
        case "serverPlantActions": "refresh"
        case "serverWaterBatch": "water"
        case "serverMovePlace": "arrow.right.arrow.left"
        case "serverChooseBatchAction": "refresh"
        case "serverTemplatePicker": "message"
        case "serverDeletePlant": "trash"
        case "serverArchiveStrain": "archive"
        case "serverRestoreStrain": "arrow.uturn.left"
        case "serverItem": "inventory"
        case "serverFavorites": "star"
        case "serverEquipmentDue": "calendar"
        case "serverAutomation": "clock"
        case "serverRules": "list.bullet.rectangle"
        case "serverDiagnostics": "diagnostics"
        case "serverSources": "diagnostics"
        case "serverStrains", "guestStrains": "strain"
        case "serverLocations", "serverLocation", "guestLocations": "location"
        case "serverJournal", "guestJournalPeriods": "journal"
        case "serverMonitoring", "guestMonitoring": "monitor"
        case "serverReminders", "guestReminders": "calendar"
        case "serverInventory", "guestStock": "inventory"
        case "serverCatalogs", "guestCatalog": "library"
        case "serverFiles", "guestFiles": "folder"
        case "serverIntegrations": "plug"
        case "serverSettings": "settings"
        case "serverAccount": "user"
        case "serverInbox": "bell"
        case "serverPlanningWeek": "calendar"
        case "serverOverviewWeek", "guestOverview": "chart"
        case "serverLocationChannels", "guestPoints": "sensor"
        case "guestDashboard": "layoutGrid"
        case "serverOfflineLibrary", "guestOfflineLibrary": "database"
        case "serverOfflineQueue", "guestOfflineQueue": "refresh"
        default: "table"
        }
    }
}

struct ConnectedIconStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.medium))
            .foregroundStyle(Color.primary)
            .frame(minWidth: 40, minHeight: 40)
            .background(CultivationTint().opacity(configuration.isPressed ? 0.24 : 0.11), in: .rect(cornerRadius: 11))
            .contentShape(.rect)
    }
}

struct ConnectedRetry: View {
    let error: String
    let retry: () -> Void

    var body: some View {
        VStack(spacing: 12) {
            Label(label(error), webIcon: "warning")
                .font(.callout).multilineTextAlignment(.center)
            Button(action: retry) {
                Label(label("retry"), webIcon: "refresh")
            }.buttonStyle(.bordered)
        }
        .frame(maxWidth: .infinity)
        .cultivationPanel()
    }
}
