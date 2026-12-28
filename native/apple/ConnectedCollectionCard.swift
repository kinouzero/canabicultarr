import SwiftUI

struct ConnectedCollectionCard: View {
    let panel: WorkspacePanel
    let row: WorkspaceRow
    @Environment(\.dynamicTypeSize) private var size

    private var caption: String { row.label.isEmpty ? "" : panel.caption(row.label, using: label) }
    private var isUser: Bool { row.screen == "serverUser" }
    private var isDocument: Bool { row.screen == "serverFile" }
    private var showType: Bool {
        !row.name.isEmpty && !caption.isEmpty && row.label != row.screen && row.label != "serverFolder"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 9) {
            if row.screen == "serverItem" {
                stock
            } else {
                let flow = size.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                    : AnyLayout(HStackLayout(alignment: .center, spacing: 12))
                flow {
                    if !showType || row.thumbnail != nil { leading }
                    VStack(alignment: .leading, spacing: 6) {
                        if showType || !row.badge.isEmpty {
                            ConnectedTagLayout {
                                if showType { ConnectedTag(title: caption, symbol: row.pageIcon) }
                                badge
                            }
                        }
                        if !row.name.isEmpty || !caption.isEmpty {
                            Text(row.name.isEmpty ? caption : row.name)
                                .font(.subheadline.weight(.semibold))
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        if row.at != nil { timestamp }
                        if !row.detail.isEmpty && row.detail != row.name {
                            Text(row.detail)
                                .font(.footnote).foregroundStyle(.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    if !size.isAccessibilitySize { arrow }
                }
            }
        }
        .padding(12)
        .connectedCard()
    }

    @ViewBuilder private var leading: some View {
        if let thumbnail = row.thumbnail {
            WorkspaceThumbnail(encoded: thumbnail)
        } else {
            ZStack {
                if isUser {
                    Text(String(row.name.split(whereSeparator: \.isWhitespace).prefix(2).compactMap(\.first)).uppercased())
                        .font(.subheadline.bold()).lineLimit(1).minimumScaleFactor(0.7)
                } else {
                    WebIcon(icon, size: 20)
                }
            }
            .foregroundStyle(CultivationTint())
            .frame(width: 40, height: 40)
            .background(CultivationTint().opacity(0.11), in: .rect(cornerRadius: isUser ? 20 : 10))
            .accessibilityHidden(true)
        }
    }

    private var icon: String {
        if panel.title == "serverStorage" { return "box" }
        guard isDocument else { return row.pageIcon }
        switch (row.detail as NSString).pathExtension.lowercased() {
        case "pdf": return "pdf"
        case "jpg", "jpeg", "png", "webp", "heic", "gif": return "image"
        case "csv", "xlsx": return "table"
        case "mov", "mp4": return "film"
        default: return "file"
        }
    }

    @ViewBuilder private var arrow: some View {
        if !row.screen.isEmpty {
            WebIcon(row.screen.hasPrefix("serverEdit") ? "edit" : "arrow", size: 16)
                .foregroundStyle(CultivationTint())
                .accessibilityHidden(true)
        }
    }

    @ViewBuilder private var badge: some View {
        if !row.badge.isEmpty {
            let enabled = ["serverEnabled", "serverActive", "serverSet"].contains(row.badge)
            ConnectedTag(title: panel.caption(row.badge, using: label),
                         symbol: row.warning ? "warning" : enabled ? "check" : "circle.fill",
                         color: row.warning ? .orange : enabled ? .green : nil)
        }
    }

    @ViewBuilder private var timestamp: some View {
        if let at = row.at {
            Label(Date(timeIntervalSince1970: Double(at) / 1000).appFormatted(date: .numeric), webIcon: "clock", size: 14)
                .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
        }
    }

    // The inventory API formats the unit and precision, with an optional SKU before the final separator.
    private var stock: some View {
        let separator = row.detail.range(of: " · ", options: .backwards)
        let amount = separator.map { String(row.detail[$0.upperBound...]) } ?? row.detail
        return StockSummary(name: row.name, type: row.label, amount: amount, warning: row.warning,
                            archived: row.badge == "serverArchived",
                            reference: separator.map { String(row.detail[..<$0.lowerBound]) })
    }
}

struct StockSummary: View {
    let name, type, amount: String
    let warning: Bool
    var archived = false
    var reference, place, minimum: String?
    var linked = true

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                ConnectedTagLayout {
                    ConnectedTag(title: label(type), symbol: WebIcon.stock(type))
                    if archived {
                        ConnectedTag(title: label("serverArchived"), symbol: "archive")
                    } else if warning {
                        ConnectedTag(title: label("lowStock"), symbol: "warning", color: .orange)
                    }
                }
                Spacer(minLength: 0)
                if linked { WebIcon("arrow", size: 16).foregroundStyle(CultivationTint()) }
            }
            Text(name).font(.headline).fixedSize(horizontal: false, vertical: true)
            if let reference {
                Label(reference, webIcon: "hash", size: 14).font(.footnote).foregroundStyle(Color.primary.opacity(0.76))
            }
            if let place {
                Label(place, webIcon: "location", size: 14).font(.footnote).foregroundStyle(Color.primary.opacity(0.76))
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(label("stockPreferred") + " " + place)
            }
            if !amount.isEmpty { StockAmount(amount: amount, warning: warning, minimum: minimum) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(.rect)
    }
}

private struct StockAmount: View {
    let amount: String
    let warning: Bool
    var minimum: String?

    var body: some View {
        VStack(alignment: .trailing, spacing: 6) {
            HStack {
                Text(label("balance")).font(.subheadline)
                Spacer(minLength: 0)
                Text(amount).font(.title3.bold()).layoutPriority(1)
            }
            .accessibilityElement(children: .combine)
            if let minimum {
                HStack {
                    Label(label("stockMinimum"), webIcon: warning ? "warning" : "bell", size: 14)
                    Spacer(minLength: 0)
                    Text(minimum).layoutPriority(1)
                }
                .font(.caption).foregroundStyle(Color.primary.opacity(0.76))
                .accessibilityElement(children: .combine)
            }
        }
        .monospacedDigit()
        .frame(maxWidth: .infinity, alignment: .trailing)
        .padding(10)
        .background((warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint())).opacity(0.1),
                    in: .rect(cornerRadius: 10))
    }
}

struct ConnectedStockRecord: View {
    let panel: WorkspacePanel
    @State private var choosingMove = false

    var body: some View {
        let type = panel.rows.first { $0.label == "serverItemType" }
        let unit = panel.rows.first { $0.label == "serverStockUnit" }
        let quantity = panel.rows.first { $0.label == "serverStockQuantity" }
        let threshold = panel.rows.first { $0.label == "serverStockThreshold" }
        let moves = panel.rows.filter { $0.screen == "serverChooseStockLocation" }
        let other = panel.rows.filter {
            !["serverItemType", "serverStockUnit", "serverStockQuantity", "serverStockThreshold"].contains($0.label) &&
                !["serverChooseStockLocation", "serverEditItem"].contains($0.screen)
        }
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                ConnectedTagLayout {
                    if let type { ConnectedTag(title: label(type.badge), symbol: type.pageIcon) }
                    if let unit { ConnectedTag(title: label(unit.badge), symbol: "ruler") }
                    if quantity?.warning == true {
                        ConnectedTag(title: label("lowStock"), symbol: "warning", color: .orange)
                    }
                }
                Spacer(minLength: 0)
                if let edit = panel.link("serverEditItem") {
                    NavigationLink(value: edit.route) {
                        Label(label(edit.label), webIcon: "edit")
                    }
                    .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
                }
            }
            if let quantity {
                if !quantity.badge.isEmpty {
                    Label(label(quantity.badge), webIcon: quantity.badge == "serverArchived" ? "archive" : "location", size: 15)
                        .font(.footnote.weight(.medium))
                }
                StockAmount(amount: quantity.detail, warning: quantity.warning, minimum: threshold?.detail)
            }
        }
        .padding(12)
        .connectedCard()
        if !moves.isEmpty {
            DashboardDisclosure(title: label("serverStockMovement"), symbol: "inventory",
                                expanded: $choosingMove, count: nil)
            if choosingMove { ConnectedPageRows(panel: panel, rows: moves) }
        }
        if !other.isEmpty { ConnectedPageRows(panel: panel, rows: other) }
    }
}
