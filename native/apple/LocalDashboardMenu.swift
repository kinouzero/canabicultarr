import SwiftUI

struct LocalDashboardPage: Identifiable {
    let screen, siteID: String
    var id: String { screen }
}

struct LocalDashboardMenu: View {
    let site: Site
    let dashboard: () -> Void
    @Binding var page: LocalDashboardPage?
    @Binding var strains: Bool
    @State private var expanded: Set<String> = [ConnectedSection.culture.rawValue]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                ConnectedBrand().padding(.horizontal, 8)
                Divider()
                Button(action: dashboard) {
                    DashboardMenuLabel(title: label("dashboard"), icon: "home", selected: true)
                }
                .accessibilityAddTraits(.isSelected)
                VStack(spacing: 4) {
                    group(.culture, icon: "leaf") {
                        Button { strains = true } label: {
                            DashboardMenuLabel(title: label("strains"), icon: "strain")
                        }
                        link("locations", "location")
                        link("overview", "chart")
                    }
                    group(.monitoring, icon: "monitor") {
                        link("devices", "equipment")
                        link("measurements", "sensor")
                        link("alerts", "bell")
                        link("journal", "journal", screen: "journalPeriods")
                    }
                    group(.administration, icon: "shield") {
                        link("inventory", "inventory", screen: "stock", global: true)
                        link("stageSettings", "settings", screen: "rules", global: true)
                    }
                }
                Divider()
                link("workspace", "layoutGrid", screen: "site")
            }
            .padding(12)
        }
        .buttonStyle(.plain)
        .frame(width: DashboardLayout.sidebarWidth)
        .background(CultivationBackground(panel: true))
    }

    private func group(_ section: ConnectedSection, icon: String, @ViewBuilder links: () -> some View) -> some View {
        DashboardMenuGroup(key: section.rawValue, icon: icon, expanded: $expanded, children: links())
    }

    private func link(_ key: String, _ icon: String, screen: String? = nil, global: Bool = false) -> some View {
        Button {
            page = LocalDashboardPage(screen: screen ?? key, siteID: global ? "" : site.id)
        } label: {
            DashboardMenuLabel(title: label(key), icon: icon)
        }
    }
}
