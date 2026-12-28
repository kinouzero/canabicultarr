import SwiftUI

struct ConnectedMonitoringOverview: View {
    let panel: WorkspacePanel
    let rows: [WorkspaceRow]

    private let activity: Set<String> = ["serverWateringCount", "serverMaintenanceCount", "serverTransitionCount"]
    private let periods: Set<String> = ["serverOverviewWeek", "serverOverviewMonth"]

    var body: some View {
        let totals = rows.filter { $0.isOverviewNumber && !activity.contains($0.label) }
        let actions = rows.filter { activity.contains($0.label) }
        let navigation = rows.filter { periods.contains($0.screen) }
        let groups = rows.filter { !$0.isOverviewNumber && !periods.contains($0.screen) }
        let isStage: (WorkspaceRow) -> Bool = { $0.screen.isEmpty && Int($0.detail.isEmpty ? $0.name : $0.detail) != nil }
        if !navigation.isEmpty { MonitoringPeriods(rows: navigation) }
        MonitoringFigures(panel: panel, figures: totals)
        breakdown("stageReport", "leaf", groups.filter(isStage))
        breakdown("activeStrains", "strain", groups.filter { $0.screen == "serverStrain" })
        breakdown("locationReport", "location", groups.filter { $0.screen == "serverDashboardGroup" })
        if !actions.isEmpty {
            MonitoringHeading(title: label("connectedPeriodActivity"), symbol: "report")
            MonitoringFigures(panel: panel, figures: actions)
        }
        let other = groups.filter {
            $0.screen != "serverStrain" && $0.screen != "serverDashboardGroup" && !isStage($0)
        }
        if !other.isEmpty { ConnectedPageRows(panel: panel, rows: other) }
    }

    @ViewBuilder private func breakdown(_ title: String, _ symbol: String, _ group: [WorkspaceRow]) -> some View {
        if !group.isEmpty {
            let counts = group.map { max(0, Int($0.detail.isEmpty ? $0.name : $0.detail) ?? 0) }
            let maximum = Int64(counts.max() ?? 1)
            VStack(alignment: .leading, spacing: 10) {
                MonitoringHeading(title: label(title), symbol: symbol)
                ForEach(group.indices, id: \.self) { i in
                    let row = group[i]
                    let text = row.detail.isEmpty || row.name.isEmpty ? panel.caption(row.label, using: label) : row.name
                    MonitoringLink(row: row) {
                        VStack(alignment: .leading, spacing: 6) {
                            HStack(spacing: 8) {
                                if row.screen == "serverDashboardGroup" {
                                    WebIcon(row.pageIcon, size: 16)
                                        .foregroundStyle(.secondary).accessibilityLabel(label(row.label))
                                }
                                Text(text).font(.subheadline)
                                Spacer(minLength: 0)
                                Text(counts[i], format: .number).font(.subheadline.bold().monospacedDigit())
                                if !row.screen.isEmpty { MonitoringArrow() }
                            }
                            ReportBar(segments: [(.accentColor, Int64(counts[i]))], peak: maximum)
                        }
                        .frame(minHeight: row.screen.isEmpty ? 34 : 44)
                        .contentShape(.rect).accessibilityElement(children: .combine)
                    }
                }
            }
            .padding(12).connectedCard()
        }
    }
}

struct MonitoringFigures: View {
    let panel: WorkspacePanel
    let figures: [WorkspaceRow]
    @Environment(\.dynamicTypeSize) private var size

    var body: some View {
        if !figures.isEmpty {
            let columns = Array(repeating: GridItem(.flexible(), spacing: 10, alignment: .top), count: size.isAccessibilitySize ? 1 : 2)
            LazyVGrid(columns: columns, spacing: 10) {
                ForEach(figures.indices, id: \.self) { index in
                    let row = figures[index]
                    MonitoringLink(row: row) {
                        VStack(alignment: .leading, spacing: 6) {
                            HStack(spacing: 6) {
                                WebIcon(icon(row), size: 15)
                                    .foregroundStyle(row.warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint()))
                                    .accessibilityHidden(true)
                                Text(panel.caption(row.label, using: label))
                                    .fixedSize(horizontal: false, vertical: true)
                                Spacer(minLength: 0)
                                if !row.screen.isEmpty { MonitoringArrow() }
                            }
                            .font(.caption.weight(.medium))
                            Text(value(row)).font(.title3.bold().monospacedDigit())
                                .minimumScaleFactor(0.75)
                            if let at = row.at { MonitoringDate(at: at) }
                        }
                        .frame(maxWidth: .infinity, minHeight: 55, alignment: .leading)
                        .padding(12).connectedCard()
                        .accessibilityElement(children: .combine)
                    }
                }
            }
        }
    }

    private func value(_ row: WorkspaceRow) -> String {
        let number = row.name.isEmpty ? row.detail : row.name
        return row.label == "harvestWeightGrams" ? LocalStage.formattedWeight(number, locale: appLocale) : number
    }

    private func icon(_ row: WorkspaceRow) -> String {
        switch row.label {
        case "minimum": "arrow.down"
        case "maximum": "arrowUp"
        case "serverSampleCount": "hash"
        case "serverOverallMean", "serverMeanDelta": "chart"
        case "latestReading": "clock"
        case "serverPairedIntervals": "link"
        default: row.pageIcon
        }
    }
}
