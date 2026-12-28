import SwiftUI

struct ConnectedFactSummary: View {
    let facts: [ConnectedMedia.Fact]
    @Environment(\.locale) private var locale

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(facts.indices, id: \.self) { index in
                let fact = facts[index]
                LabeledContent(label(fact.label), value: fact.text(locale: locale, translate: label))
                    .font(index == 0 ? .headline : .subheadline)
                    .fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
            }
        }
        .padding(.vertical, 6)
    }
}

struct ConnectedPendingStatus: View {
    let total: Int
    let breakdown: [String: Int]

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            LabeledContent(label("pending"), value: total.formatted(.number.locale(appLocale)))
            ForEach(breakdown.keys.sorted(), id: \.self) { key in
                if let count = breakdown[key], count > 0 {
                    LabeledContent(label(key), value: count.formatted(.number.locale(appLocale)))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .monospacedDigit()
    }
}

struct ConnectedCatalogStatus: View {
    let syncedAt, expiresAt: Int64?

    var body: some View {
        if syncedAt != nil || expiresAt != nil {
            VStack(alignment: .leading, spacing: 4) {
                if let syncedAt { timestamp("catalogLastSync", syncedAt) }
                if let expiresAt { timestamp("catalogAccessUntil", expiresAt) }
            }
            .font(.subheadline)
        }
    }

    private func timestamp(_ key: String, _ milliseconds: Int64) -> some View {
        let date = Date(timeIntervalSince1970: Double(milliseconds) / 1000)
        return LabeledContent(label(key)) {
            Text(date, format: .dateTime.day().month().year().hour().minute())
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}

struct ConnectedPlantStatus: View {
    let plant: ConnectedMedia.Plant
    var compact = false

    var body: some View {
        let readOnly = plant.accessLabels.contains("plantReadOnly")
        let access = plant.accessLabels.map(label).joined(separator: " · ")
        VStack(alignment: .leading, spacing: 4) {
            if plant.wateringDue {
                let plan = plant.wateringPlan?.text(translate: label) ?? ""
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(label("connectedWatering") + (plan.isEmpty ? "" : " · " + plan)).fontWeight(.medium)
                        if !compact { Text(label("connectedWateringHint")).font(.caption).foregroundStyle(.secondary) }
                    }
                } icon: {
                    WebIcon("water").foregroundStyle(.blue)
                }
            }
            Label {
                Text(access)
            } icon: {
                WebIcon(readOnly ? "eye" : "shield")
                    .foregroundStyle(CultivationTint())
            }
            .accessibilityLabel(label("plantAllowedActions") + ", " + access)
            if plant.pendingCount > 0 {
                let separator = "\u{00a0}·\u{00a0}"
                let pending = label("pending") + separator + plant.pendingCount.formatted(.number.locale(appLocale))
                let pauseLabel = label("pendingPaused").replacingOccurrences(of: " ", with: "\u{00a0}")
                let paused = plant.pausedCount > 0 ? " (\(pauseLabel)\(separator)\(plant.pausedCount.formatted(.number.locale(appLocale))))" : ""
                Label {
                    Text(pending + paused).monospacedDigit()
                } icon: {
                    WebIcon(plant.pausedCount > 0 ? "pause.circle" : "clock")
                        .foregroundStyle(Color.secondary)
                }
            }
        }
        .font(.subheadline)
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
    }
}
