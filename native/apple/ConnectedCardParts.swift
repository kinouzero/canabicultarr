import SwiftUI

struct ConnectedCover: View {
    let thumbnail: String?
    var compact = false

    var body: some View {
        Rectangle().fill(CultivationTint().opacity(0.08))
            .overlay {
                if let thumbnail {
                    WorkspaceThumbnail(encoded: thumbnail, presentation: .cover)
                } else {
                    Rectangle().fill(CultivationTint().opacity(0.55))
                        .mask {
                            Image.appLogo(.light).resizable().scaledToFit()
                                .contrast(1.2).colorInvert().luminanceToAlpha()
                                #if os(macOS)
                                .drawingGroup()
                                #endif
                        }
                        .padding(compact ? 6 : 20)
                }
            }
            .accessibilityHidden(true)
    }
}

// Intrinsic tag widths keep the same order when the available width or text size changes.
struct ConnectedTagLayout: Layout {
    private let gap: CGFloat = 5

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        arrange(subviews, width: proposal.width ?? .infinity)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        _ = arrange(subviews, width: bounds.width, origin: bounds.origin)
    }

    private func arrange(_ items: Subviews, width: CGFloat, origin: CGPoint? = nil) -> CGSize {
        var x = CGFloat.zero, y = CGFloat.zero, height = CGFloat.zero, widest = CGFloat.zero
        for item in items {
            let ideal = item.sizeThatFits(.unspecified)
            let size = ideal.width > width ? item.sizeThatFits(.init(width: width, height: nil)) : ideal
            if x > 0 && x + size.width > width {
                x = 0
                y += height + gap
                height = 0
            }
            if let origin {
                item.place(at: .init(x: origin.x + x, y: origin.y + y), anchor: .topLeading, proposal: .init(size))
            }
            height = max(height, size.height)
            widest = max(widest, x + size.width)
            x += size.width + gap
        }
        return CGSize(width: widest, height: y + height)
    }
}

struct ConnectedTag: View {
    let title: String
    let symbol: String
    var color: Color?
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let tint = color ?? .secondary
        HStack(spacing: 4) {
            WebIcon(symbol, size: 12).accessibilityHidden(true)
            Text(title).lineLimit(typeSize.isAccessibilitySize ? nil : 1)
        }
        .font(.caption.weight(.semibold))
        .foregroundStyle(.primary)
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(tint.opacity(color == nil ? 0.08 : 0.16), in: Capsule())
        .overlay(Capsule().strokeBorder(tint.opacity(color == nil ? 0.24 : 0.48)))
    }
}

struct ConnectedTrait: View {
    let key: String

    var body: some View {
        let (symbol, tint): (String, Color?) = switch key {
        case "trait_sativa": ("strain", .red)
        case "trait_indica": ("strain", .blue)
        case "trait_hybrid": ("strain", .yellow)
        case "trait_triploid": ("triploid", nil)
        case "trait_f1": ("biceps", nil)
        case "plantMother": ("leaf", nil)
        case "cutting": ("sprout", nil)
        default: ("seed", nil)
        }
        ConnectedTag(title: label(key), symbol: symbol, color: tint)
    }
}

struct ConnectedStageProgress: View {
    @Environment(\.nativePalette) private var palette
    @Environment(\.colorScheme) private var scheme
    let title: String
    let badge: String
    private let timing: CardTiming
    let customIcon: String?

    init(row: WorkspaceRow, panel: WorkspacePanel) {
        badge = row.badge
        timing = CardTiming(row.card)
        customIcon = panel.stageIcons[row.badge]
        title = row.card?.stageName ?? panel.stageNames?[row.badge] ?? (row.badge.isEmpty ? row.name : label(row.badge))
    }

    init(plant: Plant) {
        badge = plant.stage
        customIcon = plant.stageIcon
        title = plant.stageName ?? label(plant.stage)
        timing = CardTiming(plant)
    }

    var body: some View {
        let day = badge == "planned" ? nil : timing.day.map { max(1, $0) }
        let color = timing.delayColor
        VStack(alignment: .leading, spacing: 6) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 6) {
                    stage.fixedSize()
                    Spacer(minLength: 0)
                    if let day { age(day).fixedSize() }
                }
                VStack(alignment: .leading, spacing: 4) {
                    stage
                    if let day { age(day) }
                }
            }
            .foregroundStyle(color ?? .primary)
            if let day, let days = timing.duration {
                ProgressView(value: Double(min(day, days)), total: Double(days))
                    .accessibilityLabel(title)
                    .tint(color ?? palette.colors(scheme).accent)
            }
        }
    }

    private var stage: some View {
        HStack(spacing: 6) {
            WebIcon(WebIcon.phase(badge, custom: customIcon), size: 16)
                .foregroundStyle(timing.delayColor ?? palette.colors(scheme).accent)
                .accessibilityHidden(true)
            Text(title)
        }.font(.subheadline.weight(.semibold))
    }

    private func age(_ day: Int) -> some View {
        let age = timing.ageLabel(day)
        let duration = timing.duration.map { " / \($0)" } ?? ""
        return Text(age + duration).font(.caption.weight(.medium).monospacedDigit())
    }
}

struct CardTiming {
    let since, due, lastWatering: Int64?
    let day: Int?
    let wateringDue: Bool

    init(_ card: WorkspaceCard?) {
        since = card?.since
        due = card?.due
        lastWatering = card?.lastWatering
        day = card?.day
        wateringDue = card?.wateringDue == true
    }

    init(_ plant: Plant) {
        since = plant.stageStartedAt
        due = ["planned", "archived", "maturation"].contains(plant.stage) || plant.stageIndefinite ? nil : plant.stageDueAt
        lastWatering = plant.lastWatering
        day = since.map { milliseconds in
            let calendar = Calendar.autoupdatingCurrent
            let start = Date(timeIntervalSince1970: Double(milliseconds) / 1000)
            let days = calendar.dateComponents([.day], from: calendar.startOfDay(for: start),
                                               to: calendar.startOfDay(for: .now)).day ?? 0
            return max(1, days + 1)
        }
        wateringDue = false
    }

    func ageLabel(_ day: Int) -> String {
        label(due == nil ? "connectedStageDay" : "connectedStageAge")
            .replacingOccurrences(of: "{week}", with: String((day - 1) / 7 + 1))
            .replacingOccurrences(of: "{day}", with: String(day))
    }

    var duration: Int? {
        guard let since, let due, due > since else { return nil }
        // Match the web client's rounding across daylight saving changes.
        let days = Int(((Double(due) - Double(since)) / 86_400_000).rounded())
        return days > 0 ? days : nil
    }

    var delayColor: Color? {
        guard let due else { return nil }
        let elapsed = Date.now.timeIntervalSince1970 - Double(due) / 1000
        guard elapsed > 0 else { return nil }
        return elapsed >= 3 * 86_400 ? .red : .orange
    }
}

struct ConnectedCardDates: View {
    private let card: CardTiming
    let showDue: Bool

    init(card: WorkspaceCard, showDue: Bool = true) {
        self.card = CardTiming(card)
        self.showDue = showDue
    }

    init(plant: Plant) {
        card = CardTiming(plant)
        showDue = !["archived", "maturation"].contains(plant.stage)
    }

    var body: some View {
        if showDue && card.due != nil || card.lastWatering != nil || card.wateringDue {
            VStack(alignment: .leading, spacing: 6) {
                if card.wateringDue {
                    ConnectedTag(title: label("connectedWatering"), symbol: "water", color: .orange)
                }
                if showDue, let due = card.due {
                    line(card.delayColor == nil ? "stageDue" : "overdue", at: due,
                         symbol: "calendar", tint: card.delayColor)
                }
                if let at = card.lastWatering {
                    line("connectedLastWatering", at: at, symbol: "clock")
                }
            }
            .padding(9)
            .background(CultivationTint().opacity(0.07), in: .rect(cornerRadius: 10))
        }
    }

    private func line(_ key: String, at: Int64, symbol: String, tint: Color? = nil) -> some View {
        PlantMetricLine(key: key, symbol: symbol,
                        value: Date(timeIntervalSince1970: Double(at) / 1000).appFormatted(date: .numeric), tint: tint)
    }
}

struct PlantMetricLine: View {
    let key, symbol, value: String
    var tint: Color?

    var body: some View {
        let title = HStack(spacing: 5) {
            WebIcon(symbol, size: 14).foregroundStyle(tint ?? .recordCaption).accessibilityHidden(true)
            Text(label(key)).foregroundStyle(Color.recordCaption)
        }
        let value = Text(value).fontWeight(.semibold).monospacedDigit()
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 6) { title.fixedSize(); Spacer(minLength: 0); value.fixedSize() }
            VStack(alignment: .leading, spacing: 2) { title; value }
        }
        .font(.caption)
        .accessibilityElement(children: .combine)
    }
}

struct ConnectedActionBar: View {
    let routes: [WorkspaceRoute]
    var showLabels = false

    var body: some View {
        let care = links(["serverWaterPlant", "serverFertilizePlant", "serverMaintainPlant", "serverPlantActions",
                          "serverTakeCuttings", "serverChoosePlace", "serverRooms", "serverZones"])
        let management = links(["serverEditPlant", "serverEditStrain", "serverDeletePlant", "serverArchiveStrain",
                                "serverRestoreStrain", "serverEditSite", "serverEditRoom", "serverEditZone",
                                "serverDeleteLocation"])
        if !care.isEmpty || !management.isEmpty {
            ViewThatFits(in: .horizontal) {
                if showLabels {
                    HStack(spacing: 0) {
                        group(care, expanded: true)
                        Spacer(minLength: 0)
                        group(management, expanded: true)
                    }
                }
                HStack(spacing: 0) {
                    group(care)
                    Spacer(minLength: 0)
                    group(management)
                }
                VStack(spacing: 4) {
                    group(care).frame(maxWidth: .infinity, alignment: .leading)
                    group(management).frame(maxWidth: .infinity, alignment: .trailing)
                }
            }
            .buttonStyle(.plain)
            .frame(maxWidth: .infinity)
        }
    }

    private func links(_ screens: [String]) -> [WorkspaceRoute] {
        screens.compactMap { screen in routes.first { $0.screen == screen } }
    }

    private func group(_ items: [WorkspaceRoute], expanded: Bool = false) -> some View {
        HStack(spacing: 0) {
            ForEach(items, id: \.self) { route in
                let (symbol, tint) = style(route.screen)
                let title = label(route.screen == "serverChoosePlace" ? "addPlant" : route.screen)
                NavigationLink(value: route) {
                    PlantCardActionIcon(symbol: symbol, tint: tint, title: expanded ? title : nil)
                }
                .accessibilityLabel(title)
                .help(title)
            }
        }
    }

    private func style(_ screen: String) -> (String, Color) {
        switch screen {
        case "serverWaterPlant", "serverFertilizePlant": ("water", .blue)
        case "serverMaintainPlant": ("scissors", .orange)
        case "serverPlantActions": ("refresh", .green)
        case "serverTakeCuttings": ("sprout", .green)
        case "serverChoosePlace": ("leaf", .green)
        case "serverArchiveStrain": ("archive", .orange)
        case "serverRestoreStrain": ("refresh", .green)
        case "serverRooms": ("home", .green)
        case "serverZones": ("zone", .green)
        case "serverDeletePlant", "serverDeleteLocation": ("trash", .red)
        default: ("edit", .purple)
        }
    }
}

struct PlantCardActionIcon: View {
    let symbol: String
    let tint: Color
    var title: String? = nil

    var body: some View {
        HStack(spacing: 6) {
            WebIcon(symbol).foregroundStyle(tint)
            if let title { Text(title).font(.subheadline.weight(.medium)) }
        }
        .fixedSize()
        .padding(.horizontal, title == nil ? 0 : 10)
        .frame(minWidth: 38, minHeight: 38)
        .background(tint.opacity(0.14), in: .rect(cornerRadius: 11))
        .overlay(RoundedRectangle(cornerRadius: 11).strokeBorder(tint.opacity(0.32)))
        .padding(3)
        .contentShape(.rect)
    }
}
