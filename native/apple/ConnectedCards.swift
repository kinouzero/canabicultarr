import SwiftUI

extension View {
    func connectedCard() -> some View {
        let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)
        return frame(maxWidth: .infinity, alignment: .leading)
            .multilineTextAlignment(.leading)
            .foregroundStyle(.primary)
            .background(CultivationBackground(panel: true))
            .clipShape(shape)
            .overlay(shape.strokeBorder(CultivationTint().opacity(0.22)).allowsHitTesting(false))
            .contentShape(shape)
    }
}

struct RecordName: View {
    let name: String
    let id: String
    var arrow = true
    var distinguishingSuffix = ""
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let reference = "#" + id.prefix(8)
        let suffix = " · " + reference
        let title = name.hasSuffix(suffix) ? String(name.dropLast(suffix.count)) : name
        let flow = typeSize.isAccessibilitySize || !distinguishingSuffix.isEmpty
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 3))
            : AnyLayout(HStackLayout(alignment: .firstTextBaseline, spacing: 6))
        HStack(spacing: 6) {
            flow {
                Text(title).font(.headline).lineLimit(typeSize.isAccessibilitySize || !arrow ? nil : 1)
                Text(reference + distinguishingSuffix).font(.caption.monospaced())
                    .foregroundStyle(Color.recordCaption).fixedSize()
            }
            Spacer(minLength: 0)
            if arrow {
                WebIcon("arrow", size: 16).foregroundStyle(CultivationTint())
                    .accessibilityHidden(true)
            }
        }
    }
}

extension WorkspacePanel {
    func strainStatus(_ badge: String) -> String {
        switch badge {
        case "serverActive": label("strainActive")
        case "serverArchived": label("archived")
        default: caption(badge, using: label)
        }
    }
}

extension EnvironmentValues {
    @Entry var connectedSource: WorkspaceSource? = nil
}

struct ConnectedLocationTrail: View {
    let path: String

    var body: some View {
        let names = path.components(separatedBy: " › ")
        ConnectedTagLayout {
            ForEach(names.indices, id: \.self) { i in
                HStack(spacing: 4) {
                    if i > 0 { WebIcon("chevronRight", size: 12) }
                    WebIcon(i == 0 ? "building" : i == 1 ? "home" : "zone", size: 14)
                    Text(names[i]).fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(path)
    }
}

struct ConnectedChannelPreview: View {
    let route: WorkspaceRoute
    var devices: WorkspaceRow?
    @Environment(\.connectedSource) private var source
    @State private var expanded = false

    var body: some View {
        if case let .connected(account, _, _, denied) = source {
            DashboardReader(account: account, route: route, denied: denied, expanded: expanded) { panel in
                let visible = panel?.rows.filter { $0.screen == "serverChannel" }.count
                HStack(spacing: 8) {
                    NavigationLink(value: route) {
                        Label(label(route.screen), webIcon: "settings")
                    }.labelStyle(.iconOnly).buttonStyle(ConnectedIconStyle())
                    DashboardDisclosure(title: label(devices == nil ? "channels" : "connectedChannelDevices"),
                                        symbol: "sensor", expanded: $expanded,
                                        count: visible.flatMap { $0 < 20 ? $0 : nil })
                }
                if expanded, let devices {
                    NavigationLink(value: devices.route) {
                        HStack(spacing: 8) {
                            Label(label(devices.screen), webIcon: "equipment")
                            Spacer(minLength: 0)
                            WebIcon("chevronRight", size: 15)
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(CultivationTint())
                        .frame(minHeight: 44).contentShape(.rect)
                    }.buttonStyle(.plain)
                }
            } content: { panel, _ in
                let channels = panel.rows.filter { $0.screen == "serverChannel" }
                if channels.isEmpty {
                    let hints = ["serverNoVisibleChannels", "serverNoPlantChannels", "serverNoLocationChannels", "serverNoVisibleTiles"]
                    let hint = panel.rows.first { hints.contains($0.label) }
                    Text(label(hint?.label ?? "emptyWorkspace")).font(.caption).foregroundStyle(.secondary)
                } else {
                    PlantChannelTiles(channels: channels) { channel in
                        NavigationLink(value: channel.route) {
                            ConnectedChannelTile(row: channel, panel: panel, compact: true)
                        }
                    } more: {
                        NavigationLink(value: route) { Label(label("serverViewAll"), webIcon: "arrow", size: 15) }
                    }
                }
            }
        }
    }
}

struct PlantChannelTiles<Tile: View, More: View>: View {
    let channels: [WorkspaceRow]
    var hasNext = false
    @ViewBuilder let tile: (WorkspaceRow) -> Tile
    @ViewBuilder let more: () -> More
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var showingAll = false

    var body: some View {
        let column = typeSize.isAccessibilitySize ? GridItem.Size.flexible() : .adaptive(minimum: 124)
        LazyVGrid(columns: [GridItem(column, spacing: 8, alignment: .top)], spacing: 8) {
            ForEach(channels.prefix(showingAll ? channels.count : 4), id: \.id, content: tile)
        }
        .buttonStyle(.plain)
        if channels.count > 4 || hasNext {
            HStack(spacing: 10) {
                if channels.count > 4 {
                    Button { showingAll.toggle() } label: {
                        Label(label(showingAll ? "collapse" : "expand"),
                              webIcon: showingAll ? "chevron" : "chevronRight", size: 15)
                    }
                }
                Spacer(minLength: 0)
                more()
            }
            .buttonStyle(.plain).font(.subheadline)
            .foregroundStyle(CultivationTint()).frame(minHeight: 44)
        }
    }
}

private struct ConnectedPhotoCard<Body: View>: View {
    let row: WorkspaceRow
    let compact: Bool
    @ViewBuilder let content: () -> Body
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            NavigationLink(value: row.route) {
                VStack(spacing: 12) {
                    if !compact {
                        DashboardPhoto {
                            if let thumbnail = row.thumbnail {
                                WorkspaceThumbnail(encoded: thumbnail, presentation: .gallery)
                            } else {
                                ConnectedCover(thumbnail: nil)
                            }
                        }
                    }
                    HStack(spacing: 8) {
                        if compact && !typeSize.isAccessibilitySize {
                            ConnectedCover(thumbnail: row.thumbnail, compact: true)
                                .frame(width: 44, height: 44)
                                .clipShape(.rect(cornerRadius: 10))
                        }
                        RecordName(name: row.name, id: row.screen == "serverLocation" ? String(row.id.split(separator: ":").last ?? "") : row.id,
                                   distinguishingSuffix: row.distinguishingSuffix)
                    }
                    .padding(.horizontal, 12)
                }
                .padding(.top, compact ? 12 : 0)
                .contentShape(.rect)
                .accessibilityElement(children: .combine)
            }
            VStack(alignment: .leading, spacing: 10) {
                content()
                if let card = row.card {
                    ConnectedActionBar(routes: card.links)
                    if let route = card.links.first(where: { $0.screen == "serverPlantChannels" }) {
                        ConnectedChannelPreview(route: route).id(route)
                    }
                }
            }
            .padding(.horizontal, 12).padding(.bottom, 12)
        }
        .buttonStyle(.plain)
        .connectedCard()
    }
}

struct ConnectedPlaceCard: View {
    let row: WorkspaceRow
    let compact: Bool

    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        ConnectedPhotoCard(row: row, compact: compact) {
            ConnectedTagLayout {
                ConnectedTag(title: label(row.label), symbol: row.pageIcon)
                if !row.detail.isEmpty { ConnectedTag(title: row.detail, symbol: "hash") }
            }
            if let card = row.card, card.plantCount != nil || card.roomCount != nil || card.zoneCount != nil {
                let layout = typeSize.isAccessibilitySize
                    ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                    : AnyLayout(HStackLayout(alignment: .top, spacing: 8))
                layout {
                    if let count = card.plantCount { countLabel("plants", count, "leaf") }
                    if row.label == "serverSite", let count = card.roomCount { countLabel("serverRooms", count, "home") }
                    if row.label != "serverZone", let count = card.zoneCount { countLabel("serverZones", count, "zone") }
                }
            }
        }
    }

    private func countLabel(_ key: String, _ count: Int, _ icon: String) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Label(label(key), webIcon: icon, size: 14).foregroundStyle(.secondary).font(.caption)
            Text(count, format: .number).font(.headline.monospacedDigit())
        }
        .padding(9)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(CultivationTint().opacity(0.08), in: .rect(cornerRadius: 10))
        .accessibilityElement(children: .combine)
    }
}

struct ConnectedStrainCard: View {
    let row: WorkspaceRow
    let panel: WorkspacePanel
    var compact = false

    var body: some View {
        ConnectedPhotoCard(row: row, compact: compact) {
            ConnectedTagLayout {
                if !row.badge.isEmpty {
                    let archived = row.badge == "serverArchived"
                    let status = ConnectedTag(title: panel.strainStatus(row.badge), symbol: archived ? "archive" : "strain",
                                              color: archived ? nil : .green)
                    if let route = row.card?.links.first(where: { $0.screen == (archived ? "serverRestoreStrain" : "serverArchiveStrain") }) {
                        NavigationLink(value: route) { status }.accessibilityHint(label(route.screen))
                    } else { status }
                }
                ForEach(row.card?.traits ?? [], id: \.self) { ConnectedTrait(key: $0) }
            }
            if let card = row.card {
                StrainMetrics(thc: card.thc, cbd: card.cbd, theoreticalYield: card.yield, seedStock: card.seedStock)
            }
        }
    }
}

struct StrainMetrics: View {
    let thc, cbd, theoreticalYield: String?
    var seedStock: String?

    var body: some View {
        if thc != nil || cbd != nil {
            ConnectedTagLayout {
                if let thc { fact("thc", value: thc) }
                if let cbd { fact("cbd", value: cbd) }
            }
        }
        if theoreticalYield != nil || seedStock != nil {
            VStack(alignment: .leading, spacing: 6) {
                if let theoreticalYield {
                    metric("theoreticalYield", symbol: "scissors", value: theoreticalYield)
                }
                if let stock = seedStock {
                    metric("stockForStrain", symbol: "seed", value: stock)
                }
            }
            .padding(9)
            .background(CultivationTint().opacity(0.07), in: .rect(cornerRadius: 10))
        }
    }

    private func fact(_ key: String, value: String) -> some View {
        Text(label(key) + " · " + value)
            .font(.caption.weight(.medium)).foregroundStyle(.secondary)
            .padding(.trailing, 6)
    }

    private func metric(_ key: String, symbol: String, value: String) -> some View {
        let amount = Decimal(string: value, locale: Locale(identifier: "en_US_POSIX"))
        return LabeledContent {
            Text(amount?.formatted(.number.locale(appLocale)) ?? value).fontWeight(.semibold).monospacedDigit()
                .foregroundStyle(.primary)
        } label: {
            HStack(spacing: 5) {
                WebIcon(symbol, size: 14).foregroundStyle(CultivationTint()).accessibilityHidden(true)
                Text(label(key)).foregroundStyle(.secondary)
            }
        }
        .font(.caption)
    }
}

struct ConnectedPlantCard: View {
    let row: WorkspaceRow
    let panel: WorkspacePanel
    var compact = false

    var body: some View {
        let card = row.card
        // Older connected servers combine the strain and location into one caption.
        let caption = card == nil ? row.detail.split(separator: " · ", maxSplits: 1) : []
        let split = caption.count == 2 && !row.badge.isEmpty
        let strain = card?.strain ?? (split ? String(caption[0]) : "")
        let location = card?.location ?? (split ? String(caption[1]) : row.detail)
        ConnectedPhotoCard(row: row, compact: compact) {
            if !strain.isEmpty || card?.traits.isEmpty == false {
                ConnectedTagLayout {
                    if !strain.isEmpty {
                        reference("serverStrain") { ConnectedTag(title: strain, symbol: "strain") }
                    }
                    ForEach(card?.traits ?? [], id: \.self) { ConnectedTrait(key: $0) }
                }
            }
            if !location.isEmpty {
                reference("serverLocation") {
                    ConnectedLocationTrail(path: location)
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            if !row.badge.isEmpty || card?.stageName?.isEmpty == false {
                ConnectedStageProgress(row: row, panel: panel)
            }
            if let card {
                ConnectedCardDates(card: card, showDue: !["archived", "maturation"].contains(row.badge))
            }
        }
    }

    @ViewBuilder private func reference<Content: View>(_ screen: String, @ViewBuilder content: () -> Content) -> some View {
        if let route = row.card?.links.first(where: { $0.screen == screen }) {
            NavigationLink(value: route, label: content)
        } else {
            content()
        }
    }
}

struct ConnectedChannelTile: View {
    let row: WorkspaceRow
    let panel: WorkspacePanel
    var compact = false
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let parts = row.name.split(separator: " · ", maxSplits: 1)
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                WebIcon(row.readingIcon, size: 14).foregroundStyle(.secondary).accessibilityHidden(true)
                Text(parts.first.map(String.init) ?? row.name)
                    .lineLimit(typeSize.isAccessibilitySize ? nil : 1)
                Spacer(minLength: 0)
                WebIcon("chart", size: 14).foregroundStyle(CultivationTint())
                    .accessibilityHidden(true)
            }
            .font(.caption.weight(.medium))
            Text(row.detail.isEmpty ? "—" : row.detail)
                .font((compact ? Font.headline : .title3).bold().monospacedDigit())
                .lineLimit(typeSize.isAccessibilitySize ? nil : 2)
                .minimumScaleFactor(0.85)
                .accessibilityHidden(row.detail.isEmpty)
            if parts.count == 2 {
                Text(parts[1]).font(.caption).foregroundStyle(.secondary)
                    .lineLimit(typeSize.isAccessibilitySize ? nil : 1)
            }
            HStack(spacing: 5) {
                WebIcon(statusIcon, size: 13)
                    .foregroundStyle(row.warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint()))
                    .accessibilityHidden(true)
                if let at = row.at {
                    let date = Date(timeIntervalSince1970: Double(at) / 1000)
                    Text(date.appFormatted(date: .numeric))
                        .monospacedDigit().foregroundStyle(.secondary)
                        .accessibilityLabel(panel.caption(row.badge, using: label) + " · " + date.appFormatted())
                } else {
                    Text(panel.caption(row.badge, using: label)).foregroundStyle(.secondary)
                }
            }
            .font(compact ? .caption2 : .caption)
        }
        .padding(compact ? 9 : 12)
        .connectedCard()
        .accessibilityElement(children: .combine)
    }

    private var statusIcon: String {
        switch row.badge {
        case "disabled", "serverDisabled": "eyeOff"
        case "serverStale": "clock"
        case "waitingForValue": "warning"
        default: row.warning ? "warning" : "check"
        }
    }
}

extension WorkspaceRow {
    var readingIcon: String {
        // A percentage alone cannot distinguish humidity, battery level or another channel.
        switch detail.split(whereSeparator: \.isWhitespace).last {
        case "°C", "°F": "temperature"
        case "lx", "lux": "light"
        case "W", "kW": "power"
        case "Wh", "kWh": "energy"
        case "hPa", "kPa", "mbar": "pressure"
        case "mS/cm", "µS/cm": "conductivity"
        case "pH": "ph"
        default: "sensor"
        }
    }
}
