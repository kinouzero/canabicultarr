import SwiftUI

struct ConnectedRecord: View {
    let panel: WorkspacePanel
    let id: String
    @Environment(\.locale) private var locale
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var managing = false
    @State private var showingTraits = false

    private var isPlant: Bool { panel.title == "serverPlant" }
    private var isPlace: Bool { panel.title == "serverLocation" }
    private var placeType: (key: String, icon: String) {
        switch id.split(separator: ":").first {
        case "site": ("serverSite", "building")
        case "room": ("serverRoom", "home")
        case "zone": ("serverZone", "zone")
        default: ("serverLocation", "location")
        }
    }

    var body: some View {
        if isPlace {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    heading
                    placeContents
                }
                .padding(.vertical, 2)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        } else {
            cultivationRecord
        }
    }

    @ViewBuilder private var placeContents: some View {
        let routes = panel.rows.map(\.route)
        let devices = panel.link("serverLocationDevices")
        let fields = panel.rows.filter { $0.screen.isEmpty && $0.label != "serverCode" }
        ConnectedActionBar(routes: routes, showLabels: true)
        ConnectedTagLayout {
            ConnectedTag(title: label(placeType.key), symbol: placeType.icon)
            if let code = panel.rows.first(where: { $0.label == "serverCode" }), !code.detail.isEmpty {
                ConnectedTag(title: code.detail, symbol: "hash")
            }
        }
        if let photos = panel.link("serverLocationPhotos") {
            gallery(photos, thumbnail: photos.thumbnail)
        }
        if !fields.isEmpty { facts(fields) }
        if let channels = panel.link("serverLocationChannels") {
            ConnectedChannelPreview(route: channels.route, devices: devices).id(channels.route)
        } else if let devices { links([devices]) }
        if let plants = panel.link("serverPlantList") {
            RecordPreview(row: plants, title: label("plants"))
        }
    }

    private var cultivationRecord: some View {
        let sections = Dictionary(grouping: panel.rows, by: RecordGroup.group)
        let badges = sections[.badges] ?? []
        let stage = badges.first { $0.label == "currentStage" }
        let info = stage ?? badges.first { $0.label == "serverStrain" }
        let actions = (sections[.actions] ?? []) + (sections[.management] ?? [])
        let routes = actions.map(\.route) + (info?.card?.links ?? [])
        return GeometryReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    heading
                    if let offline = sections[.offline] { facts(offline) }
                    if !routes.isEmpty { ConnectedActionBar(routes: routes, showLabels: true) }
                    tags(badges.filter { $0.label != "currentStage" })
                    if let stage {
                        ConnectedStageProgress(row: stage, panel: panel)
                    }
                    if isPlant, let rows = sections[.metrics] { metrics(rows) }
                    let wide = proxy.size.width >= 580 && !typeSize.isAccessibilitySize
                    let layout = wide ? AnyLayout(HStackLayout(alignment: .top, spacing: 12))
                        : AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
                    layout {
                        if let photos = sections[.cover]?.first {
                            gallery(photos, thumbnail: info?.thumbnail)
                                .frame(width: wide ? proxy.size.width * 0.42 : nil)
                        }
                        VStack(alignment: .leading, spacing: 12) {
                            if !isPlant, let rows = sections[.metrics] { metrics(rows) }
                            if let place = sections[.place]?.first { location(place) }
                            if let card = stage?.card { ConnectedCardDates(card: card, showDue: false) }
                            if let rows = sections[.traits] {
                                DashboardDisclosure(title: label("connectedTraits"), symbol: "strain",
                                                    expanded: $showingTraits, count: nil)
                                if showingTraits { facts(rows) }
                            }
                            if let rows = sections[.notes] { facts(rows) }
                        }
                    }
                    if let rows = sections[.activity] { activity(rows, strain: badges.first { $0.label == "strain" }) }
                    if let rows = sections[.settings] {
                        DashboardDisclosure(title: label("connectedManagement"), symbol: "settings",
                                            expanded: $managing, count: nil)
                        if managing { links(rows) }
                    }
                }
                .padding(.vertical, 2)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    private var heading: some View {
        HStack(spacing: 10) {
            WebIcon(isPlace ? placeType.icon : isPlant ? "leaf" : "strain", size: 20)
                .foregroundStyle(CultivationTint())
                .frame(width: 38, height: 38)
                .background(CultivationTint().opacity(0.1), in: .rect(cornerRadius: 11))
                .accessibilityHidden(true)
            RecordName(name: panel.subject, id: isPlace ? String(id.split(separator: ":").last ?? "") : id,
                       arrow: false)
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private func tags(_ rows: [WorkspaceRow]) -> some View {
        if !rows.isEmpty {
            ConnectedTagLayout {
                ForEach(rows.indices, id: \.self) { index in
                    let row = rows[index]
                    switch row.label {
                    case "serverStrain":
                        ConnectedTag(title: panel.strainStatus(row.badge), symbol: row.badge == "serverArchived"
                                     ? "archive" : "strain", color: row.badge == "serverArchived" ? nil : .green)
                    case "strain":
                        destination(row) {
                            ConnectedTag(title: row.name, symbol: "strain")
                                .accessibilityLabel(label("strain") + " · " + row.name)
                        }
                    case "classification", "seedType":
                        if row.badge.isEmpty {
                            ConnectedTag(title: row.detail, symbol: row.label == "classification" ? "strain" : "seed")
                        } else {
                            ConnectedTrait(key: row.badge)
                        }
                    default:
                        ConnectedTrait(key: row.label)
                    }
                }
            }
        }
    }

    private func gallery(_ row: WorkspaceRow, thumbnail: String?) -> some View {
        NavigationLink(value: row.route) {
            ConnectedCover(thumbnail: thumbnail)
                .frame(height: thumbnail == nil ? 130 : 208)
                .overlay(alignment: .bottomLeading) {
                    Label(label("connectedPhotos"), webIcon: "image", size: 15)
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 10).frame(minHeight: 34)
                        .background(.regularMaterial, in: .rect(cornerRadius: 10))
                        .padding(10)
                }
                .clipShape(.rect(cornerRadius: 14))
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label(row.label))
    }

    private func location(_ row: WorkspaceRow) -> some View {
        destination(row) {
            HStack(spacing: 8) {
                ConnectedLocationTrail(path: row.detail.isEmpty ? label("plantLocation") : row.detail)
                    .frame(maxWidth: .infinity, alignment: .leading)
                if !row.screen.isEmpty { WebIcon("chevronRight", size: 15) }
            }
            .font(.subheadline.weight(.medium))
            .foregroundStyle(CultivationTint())
            .frame(minHeight: row.screen.isEmpty ? 24 : 44)
            .contentShape(.rect)
        }
    }

    private func metrics(_ rows: [WorkspaceRow]) -> some View {
        let count = typeSize.isAccessibilitySize || rows.count < 2 ? 1 : 2
        let columns = Array(repeating: GridItem(.flexible(), spacing: 12), count: count)
        return LazyVGrid(columns: columns, alignment: .leading, spacing: 12) {
            ForEach(rows.indices, id: \.self) { index in
                let row = rows[index]
                destination(row) {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack(spacing: 6) {
                            WebIcon(metricIcon(row), size: 14)
                            Text(metricLabel(row))
                            Spacer(minLength: 0)
                            if !row.screen.isEmpty { WebIcon("chevronRight", size: 14) }
                        }
                        .font(.caption.weight(.medium))
                        .foregroundStyle(row.warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint()))
                        Text(metricValue(row)).font(.subheadline.bold().monospacedDigit())
                            .fixedSize(horizontal: false, vertical: true)
                        if !row.name.isEmpty { Text(row.name).font(.caption).foregroundStyle(.secondary) }
                    }
                    .padding(12)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    .background(row.warning ? AnyShapeStyle(.orange.opacity(0.11)) : AnyShapeStyle(CultivationTint().opacity(0.09)),
                                in: .rect(cornerRadius: 12))
                    .contentShape(.rect)
                    .accessibilityElement(children: .combine)
                }
            }
        }
    }

    private func metricLabel(_ row: WorkspaceRow) -> String {
        switch row.screen {
        case "serverPlantList": label("plants")
        case "serverPlantPots": label("serverTypeContainer")
        default: label(row.label)
        }
    }

    private func metricIcon(_ row: WorkspaceRow) -> String {
        switch row.label {
        case "serverTypeContainer": "pot"
        case "stageSince": "calendar"
        case "stageDue": row.warning ? "warning" : "clock"
        case "stockForStrain": "seed"
        case "thc", "cbd": "percent"
        case "theoreticalYield": "scissors"
        case "harvestWeightGrams": "harvest"
        default: row.connectedIcon
        }
    }

    private func metricValue(_ row: WorkspaceRow) -> String {
        if let at = row.at { return Date(timeIntervalSince1970: Double(at) / 1000).appFormatted(date: .numeric) }
        if row.screen == "serverPlantPots", row.name.isEmpty { return label("serverAssignPot") }
        if row.label == "harvestWeightGrams" { return LocalStage.formattedWeight(row.detail, locale: locale) }
        if ["stockForStrain", "theoreticalYield"].contains(row.label),
           let value = Decimal(string: row.detail, locale: Locale(identifier: "en_US_POSIX")) {
            return value.formatted(.number.locale(locale))
        }
        return row.detail
    }

    private func facts(_ rows: [WorkspaceRow]) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            ForEach(rows.indices, id: \.self) { index in
                let row = rows[index]
                VStack(alignment: .leading, spacing: 4) {
                    Text(label(row.label)).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                    if row.label == "sourceUrl", let url = URL(string: row.detail),
                       let scheme = url.scheme?.lowercased(), ["https", "http"].contains(scheme),
                       url.host != nil, url.user == nil, url.password == nil {
                        Link(destination: url) {
                            Label(row.detail, webIcon: "web")
                        }
                    } else {
                        let text = values(row)
                        if !text.isEmpty { Text(text).textSelection(.enabled) }
                    }
                }
            }
        }
        .font(.subheadline)
        .padding(12)
        .connectedCard()
    }

    private func values(_ row: WorkspaceRow) -> String {
        [row.name, row.detail, row.badge.isEmpty ? "" : panel.caption(row.badge, using: label),
         row.at.map { Date(timeIntervalSince1970: Double($0) / 1000).appFormatted(date: .numeric) } ?? ""]
            .filter { !$0.isEmpty }.joined(separator: " · ")
    }

    @ViewBuilder private func activity(_ rows: [WorkspaceRow], strain: WorkspaceRow?) -> some View {
        let inline = ["serverPlantChannels", "serverPlantDevices", "serverPlantDurations",
                      "serverStrainDurations", "serverPlantHistory"]
        let devices = panel.link("serverPlantDevices")
        links(rows.filter { !inline.contains($0.screen) })
        if let channels = panel.link("serverPlantChannels") {
            ConnectedChannelPreview(route: channels.route, devices: devices).id(channels.route)
        } else if let devices { links([devices]) }
        if let duration = panel.link("serverPlantDurations") ?? panel.link("serverStrainDurations") {
            RecordPreview(row: duration, title: label(isPlant ? "connectedStrainCycle" : duration.screen),
                          strain: strain)
        }
        if let history = panel.link("serverPlantHistory") {
            RecordPreview(row: history, title: label(history.screen))
        }
    }

    private func links(_ rows: [WorkspaceRow]) -> some View {
        ForEach(rows.indices, id: \.self) { index in
            let row = rows[index]
            NavigationLink(value: row.route) {
                HStack(spacing: 10) {
                    WebIcon(row.connectedIcon)
                        .frame(width: 20)
                        .foregroundStyle(CultivationTint())
                    VStack(alignment: .leading, spacing: 4) {
                        Text(panel.caption(row.label, using: label)).font(.subheadline.weight(.semibold))
                        let value = values(row)
                        if !value.isEmpty { Text(value).font(.caption).foregroundStyle(.secondary) }
                    }
                    Spacer(minLength: 0)
                    WebIcon("chevronRight", size: 15).foregroundStyle(.secondary)
                }
                .padding(.horizontal, 12).padding(.vertical, 6)
                .frame(minHeight: 44)
                .background(CultivationTint().opacity(0.09), in: .rect(cornerRadius: 12))
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
        }
    }

    @ViewBuilder private func destination<Content: View>(_ row: WorkspaceRow, @ViewBuilder content: () -> Content) -> some View {
        if row.screen.isEmpty {
            content()
        } else {
            NavigationLink(value: row.route) { content() }.buttonStyle(.plain)
        }
    }
}

// Load only the first page when a section is opened. The full route retains search and pagination.
private struct RecordPreview: View {
    let row: WorkspaceRow
    let title: String
    var strain: WorkspaceRow?
    @Environment(\.connectedSource) private var source
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var expanded = false

    var body: some View {
        if case let .connected(account, _, _, denied) = source {
            DashboardReader(account: account, route: row.route, denied: denied, expanded: expanded) { _ in
                DashboardDisclosure(title: title, symbol: row.pageIcon, expanded: $expanded, count: nil)
            } content: { panel, _ in
                switch row.screen {
                case "serverPlantDurations", "serverStrainDurations":
                    if let strain { ConnectedPageRows(panel: panel, rows: [strain]) }
                    durations(panel)
                case "serverPlantList":
                    let plants = panel.rows.filter { $0.screen == "serverPlant" }
                    if plants.isEmpty { empty("emptyWorkspace", icon: "leaf") }
                    ForEach(plants.prefix(4), id: \.id) { plant in
                        NavigationLink(value: plant.route) {
                            HStack(spacing: 10) {
                                ConnectedCover(thumbnail: plant.thumbnail, compact: true)
                                    .frame(width: 44, height: 44).clipShape(.rect(cornerRadius: 9))
                                VStack(alignment: .leading, spacing: 5) {
                                    RecordName(name: plant.name, id: plant.id, distinguishingSuffix: plant.distinguishingSuffix)
                                    if !plant.badge.isEmpty || plant.card?.stageName != nil {
                                        ConnectedStageProgress(row: plant, panel: panel)
                                    }
                                }
                            }.padding(10).connectedCard()
                        }.buttonStyle(.plain)
                    }
                    viewAll
                default:
                    if panel.rows.isEmpty { empty("emptyJournal", icon: "journal") }
                    else {
                        ConnectedPageRows(panel: panel, rows: Array(panel.rows.prefix(4)))
                        if panel.rows.count > 4 { viewAll }
                    }
                }
            }
            .id(row.route)
        } else {
            NavigationLink(value: row.route) { Label(title, webIcon: row.pageIcon) }
        }
    }

    private var viewAll: some View {
        NavigationLink(value: row.route) {
            Label(label("serverViewAll"), webIcon: "arrow", size: 16)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(CultivationTint())
                .frame(maxWidth: .infinity, minHeight: 44)
                .contentShape(.rect)
        }.buttonStyle(.plain)
    }

    private func empty(_ key: String, icon: String) -> some View {
        Label(label(key), webIcon: icon)
            .font(.subheadline).foregroundStyle(.secondary)
            .padding(12).connectedCard()
    }

    @ViewBuilder private func durations(_ panel: WorkspacePanel) -> some View {
        let stages = panel.rows.filter { $0.label != "stageDuration" }
        if stages.isEmpty {
            empty("emptyWorkspace", icon: "clock")
        } else {
            if row.screen == "serverPlantDurations" {
                Label(label("stageDuration"), webIcon: "clock", size: 14)
                    .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
            }
            let columns = typeSize.isAccessibilitySize ? 1 : 2
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 12), count: columns), spacing: 12) {
                ForEach(stages.indices, id: \.self) { i in
                    let stage = stages[i]
                    if stage.screen.isEmpty {
                        duration(stage, panel)
                    } else {
                        NavigationLink(value: stage.route) { duration(stage, panel) }.buttonStyle(.plain)
                    }
                }
            }
        }
    }

    private func duration(_ stage: WorkspaceRow, _ panel: WorkspacePanel) -> some View {
        let custom = stage.badge == "serverDurationOverride"
        return VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 5) {
                WebIcon(WebIcon.phase(stage.label, custom: panel.stageIcons[stage.label]), size: 14)
                    .accessibilityHidden(true)
                Text(stage.name.isEmpty ? panel.stageNames?[stage.label] ?? label(stage.label) : stage.name)
                    .font(.caption.weight(.semibold)).fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                if !stage.screen.isEmpty { WebIcon("edit", size: 14) }
            }
            .foregroundStyle(CultivationTint())
            HStack(spacing: 6) {
                Text(stage.detail.isEmpty ? label("serverUnlimited") : stage.detail)
                    .font(.subheadline.bold().monospacedDigit())
                if custom { Text(label(stage.badge)).font(.caption2).foregroundStyle(.secondary) }
            }
        }
        .padding(10)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(CultivationTint().opacity(custom ? 0.16 : 0.07), in: .rect(cornerRadius: 12))
        .contentShape(.rect)
        .accessibilityElement(children: .combine)
    }
}
