import SwiftUI

struct ConnectedMonitoring: View {
    let panel: WorkspacePanel
    let rows: [WorkspaceRow]

    private enum Section {
        case hardware, channels, channel, readings, trend, overview

        init?(_ title: String) {
            switch title {
            case "serverHardware", "serverDevice", "serverSchedule", "serverAutomation": self = .hardware
            case "serverChannels", "serverFavorites": self = .channels
            case "serverChannel": self = .channel
            case "serverReadings": self = .readings
            case "serverTrendDay", "serverTrendWeek", "serverTrendMonth",
                 "serverCompareDay", "serverCompareWeek", "serverCompareMonth",
                 "serverPreviousDay", "serverPreviousWeek", "serverPreviousMonth": self = .trend
            case "serverOverviewWeek", "serverOverviewMonth": self = .overview
            default: return nil
            }
        }
    }

    static func supports(_ panel: WorkspacePanel) -> Bool {
        Section(panel.title) != nil && panel.action.isEmpty && panel.fields.isEmpty
    }

    var body: some View {
        switch Section(panel.title) {
        case .hardware: equipment
        case .channels:
            let channels = rows.filter { $0.screen == "serverChannel" }
            if !channels.isEmpty { ConnectedChannelList(panel: panel, channels: channels) }
            let actions = rows.filter { $0.screen != "serverChannel" }
            if !actions.isEmpty { ConnectedPageRows(panel: panel, rows: actions) }
        case .channel: channel
        case .readings: MonitoringSamples(panel: panel, samples: rows)
        case .trend: ConnectedMonitoringTrend(panel: panel, rows: rows)
        case .overview: ConnectedMonitoringOverview(panel: panel, rows: rows)
        case nil: ConnectedPageRows(panel: panel, rows: rows)
        }
    }

    @ViewBuilder private var equipment: some View {
        let listing = ["serverHardware", "serverAutomation"].contains(panel.title)
        let isDevice: (WorkspaceRow) -> Bool = {
            !$0.name.isEmpty && (listing ? ["serverDevice", "serverSchedule"].contains($0.screen) : $0.screen.isEmpty)
        }
        let devices = rows.filter(isDevice)
        let other = rows.filter { !isDevice($0) }
        let places = other.filter { $0.label == "devicePlace" }
        ForEach(devices.indices, id: \.self) { i in
            let row = devices[i]
            MonitoringLink(row: row) {
                HStack(spacing: 12) {
                    WebIcon(row.equipmentIcon, size: 21)
                        .foregroundStyle(CultivationTint())
                        .frame(width: 44, height: 44)
                        .background(CultivationTint().opacity(0.1), in: .rect(cornerRadius: 12))
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 6) {
                        if row.name != panel.subject {
                            Text(row.name).font(.headline)
                        }
                        ConnectedTagLayout {
                            if !row.label.isEmpty && row.label != row.screen {
                                ConnectedTag(title: panel.caption(row.label, using: label), symbol: row.equipmentIcon)
                            }
                            MonitoringStatus(panel: panel, row: row)
                        }
                        if !row.detail.isEmpty { Text(row.detail).font(.subheadline) }
                        if let at = row.at { MonitoringDate(at: at) }
                        if !listing {
                            ForEach(places.indices, id: \.self) { i in
                                Label(places[i].detail, webIcon: "location", size: 15)
                                    .font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    if !row.screen.isEmpty { MonitoringArrow() }
                }
                .padding(12)
                .connectedCard()
            }
        }
        let actions = other.filter { $0.label != "devicePlace" || devices.isEmpty || listing }
        if !actions.isEmpty { ConnectedPageRows(panel: panel, rows: actions) }
    }

    @ViewBuilder private var channel: some View {
        let periods = rows.filter { $0.screen.hasPrefix("serverTrend") }
        let latest = rows.first { $0.label == "latestReading" }
        let kind = rows.first { $0.label == "measurementKind" }
        let pin = rows.first { ["serverPinChannel", "serverUnpinChannel"].contains($0.screen) }
        if let latest {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Label(kind?.detail ?? label("latestReading"), webIcon: latest.readingIcon, size: 16)
                        .font(.subheadline.weight(.semibold))
                    Spacer(minLength: 0)
                    if let pin {
                        NavigationLink(value: pin.route) {
                            Label(label(pin.label), webIcon: pin.screen == "serverUnpinChannel" ? "starFilled" : "star")
                        }.buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
                    }
                }
                Text(latest.detail.isEmpty ? "—" : latest.detail).font(.title.bold().monospacedDigit())
                ConnectedTagLayout {
                    MonitoringStatus(panel: panel, row: latest)
                    if let at = latest.at { MonitoringDate(at: at) }
                }
            }
            .padding(14).connectedCard()
        }
        if !periods.isEmpty {
            MonitoringHeading(title: label("readingTrend"), symbol: "chart")
            MonitoringPeriods(rows: periods)
        }
        let actions = rows.filter { row in
            if row.screen.hasPrefix("serverTrend") { return false }
            if latest != nil && (["latestReading", "measurementKind"].contains(row.label) || row.route == pin?.route) { return false }
            return true
        }
        if !actions.isEmpty { ConnectedPageRows(panel: panel, rows: actions) }
    }
}

private extension WorkspaceRow {
    var equipmentIcon: String {
        switch label {
        case "humidifier", "dehumidifier": label
        case "otherDevice": "equipment"
        case "serverSchedule": "calendar"
        default: pageIcon
        }
    }
}

struct MonitoringLink<Content: View>: View {
    let row: WorkspaceRow
    @ViewBuilder let content: () -> Content

    var body: some View {
        if row.screen.isEmpty {
            content().textSelection(.enabled)
        } else {
            NavigationLink(value: row.route) { content() }
                .buttonStyle(.plain)
                .accessibilityElement(children: .combine)
        }
    }
}

struct MonitoringHeading: View {
    let title: String
    let symbol: String
    var body: some View {
        Label(title, webIcon: symbol)
            .font(.subheadline.bold()).accessibilityAddTraits(.isHeader)
    }
}

struct MonitoringDate: View {
    let at: Int64
    var body: some View {
        Label(Date(timeIntervalSince1970: Double(at) / 1000).appFormatted(date: .numeric), webIcon: "clock", size: 13)
            .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

struct MonitoringArrow: View {
    var body: some View {
        WebIcon("chevronRight", size: 14).foregroundStyle(.secondary)
            .accessibilityHidden(true)
    }
}

private struct MonitoringStatus: View {
    let panel: WorkspacePanel
    let row: WorkspaceRow

    var body: some View {
        if !row.badge.isEmpty {
            let style = ChannelState(row.badge, warning: row.warning)
            let key = row.badge == "enabled" && row.at != nil ? "serverFresh" : row.badge
            ConnectedTag(title: panel.caption(key, using: label), symbol: style.icon, color: style.color)
        }
    }
}

private struct ChannelState {
    let icon: String
    let color: Color?

    init(_ key: String, warning: Bool = false) {
        (icon, color) = switch key {
        case "enabled", "serverEnabled", "serverActive", "serverFresh", "serverGood": ("check", .green)
        case "serverStale": ("clock", .orange)
        case "waitingForValue": ("warning", .orange)
        case "disabled", "serverDisabled", "serverRetired": ("eyeOff", nil)
        case "maintenance": ("tools", .orange)
        case "serverOn": ("power", .green)
        case "serverOff": ("power", nil)
        default: warning ? ("warning", .orange) : ("help", nil)
        }
    }
}

private struct ConnectedChannelList: View {
    let panel: WorkspacePanel
    let channels: [WorkspaceRow]
    @Environment(\.dynamicTypeSize) private var size
    @State private var status: String?

    private var statuses: [String] {
        ["enabled", "serverStale", "waitingForValue", "disabled"].filter { key in
            channels.contains { $0.badge == key }
        }
    }

    var body: some View {
        let selected = status.flatMap { statuses.contains($0) ? $0 : nil }
        let visible = channels.filter { selected == nil || $0.badge == selected }
        if !statuses.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                MonitoringHeading(title: label("connectedChannelStatus"), symbol: "monitor")
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: size.isAccessibilitySize ? 1 : 2), spacing: 8) {
                    ForEach(statuses, id: \.self) { key in
                        let style = ChannelState(key)
                        let active = key == selected
                        Button {
                            status = active ? nil : key
                        } label: {
                            HStack(spacing: 6) {
                                WebIcon(style.icon, size: 15).foregroundStyle(style.color ?? .secondary)
                                Text(label(key == "enabled" ? "serverFresh" : key))
                                    .fixedSize(horizontal: false, vertical: true)
                                Spacer(minLength: 0)
                                Text(channels.count { $0.badge == key }, format: .number)
                                    .font(.headline.monospacedDigit())
                            }
                            .font(.caption.weight(.medium)).frame(minHeight: 44)
                            .padding(.horizontal, 8)
                            .background(CultivationTint().opacity(active ? 0.18 : 0.05), in: .rect(cornerRadius: 10))
                            .overlay {
                                if active { RoundedRectangle(cornerRadius: 10).strokeBorder(CultivationTint()) }
                            }
                            .contentShape(.rect)
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(active ? .isSelected : [])
                    }
                }
            }
            .padding(12).connectedCard()
        }
        VStack(alignment: .leading, spacing: 6) {
            MonitoringHeading(title: label("connectedLatestReadings"), symbol: "sensor")
            ForEach(visible.indices, id: \.self) { i in
                if i > 0 { Divider() }
                let row = visible[i]
                MonitoringLink(row: row) { channel(row) }
            }
        }
        .padding(12).connectedCard()
    }

    private func channel(_ row: WorkspaceRow) -> some View {
        let parts = row.name.split(separator: " · ", maxSplits: 1)
        let flow = size.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 6)) :
            AnyLayout(HStackLayout(spacing: 12))
        return flow {
            VStack(alignment: .leading, spacing: 4) {
                Label(parts.first.map(String.init) ?? row.name, webIcon: row.readingIcon, size: 15)
                    .font(.subheadline.weight(.semibold))
                if parts.count == 2 {
                    Label(String(parts[1]), webIcon: "equipment", size: 13)
                        .font(.caption).foregroundStyle(.secondary)
                }
                if let at = row.at { MonitoringDate(at: at) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            HStack(spacing: 8) {
                VStack(alignment: size.isAccessibilitySize ? .leading : .trailing, spacing: 5) {
                    if !row.detail.isEmpty {
                        Text(row.detail).font(.headline.monospacedDigit()).minimumScaleFactor(0.8)
                    }
                    MonitoringStatus(panel: panel, row: row)
                }
                MonitoringArrow()
            }
        }
        .padding(.vertical, 6).contentShape(.rect)
    }
}

struct MonitoringSamples: View {
    let panel: WorkspacePanel
    let samples: [WorkspaceRow]

    var body: some View {
        if !samples.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                MonitoringHeading(title: label(samples.first?.label == "serverBucketMean" ? "serverBucketMean" : "readingHistory"), symbol: "clock")
                ForEach(samples.indices, id: \.self) { i in
                    let row = samples[i]
                    if i > 0 { Divider() }
                    let value = Text(row.detail.isEmpty ? row.name : row.detail)
                        .font(.body.weight(.semibold).monospacedDigit())
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 6) {
                            if let at = row.at { MonitoringDate(at: at).fixedSize() }
                            Spacer(minLength: 0)
                            value.fixedSize()
                        }
                        VStack(alignment: .leading, spacing: 6) {
                            if let at = row.at { MonitoringDate(at: at) }
                            value
                        }
                    }
                    .accessibilityElement(children: .combine)
                    if !row.badge.isEmpty { MonitoringStatus(panel: panel, row: row) }
                }
            }
            .padding(12).connectedCard().textSelection(.enabled)
        }
    }
}
