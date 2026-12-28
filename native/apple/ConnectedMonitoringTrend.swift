import Charts
import SwiftUI

struct ConnectedMonitoringTrend: View {
    let panel: WorkspacePanel
    let rows: [WorkspaceRow]

    private let metrics: Set<String> = [
        "minimum", "maximum", "serverOverallMean", "serverSampleCount", "latestReading", "serverMeanDelta", "serverPairedIntervals"
    ]

    var body: some View {
        let series = rows.filter { $0.readingTrend != nil }
        let samples = rows.filter { $0.label == "serverBucketMean" }
        let others = rows.filter { $0.readingTrend == nil && $0.label != "serverBucketMean" }
        let isMetric: (WorkspaceRow) -> Bool = { metrics.contains($0.label) && $0.name.isEmpty }
        let figures = others.filter(isMetric)
        let periods = others.filter { $0.screen.hasPrefix("serverCompare") && $0.screen != "serverCompareChannels" }
        let remaining = others.filter { row in
            !isMetric(row) && !periods.contains { $0.route == row.route }
        }
        if !periods.isEmpty { MonitoringPeriods(rows: periods) }
        if !series.isEmpty {
            MonitoringChart(panel: panel, series: series, samples: samples)
        }
        MonitoringFigures(panel: panel, figures: figures)
        if !remaining.isEmpty { ConnectedPageRows(panel: panel, rows: remaining) }
        MonitoringSamples(panel: panel, samples: samples)
    }
}

struct MonitoringPeriods: View {
    let rows: [WorkspaceRow]

    var body: some View {
        let buttons = ForEach(rows.indices, id: \.self) { i in
            let row = rows[i]
            NavigationLink(value: row.route) {
                Label(label(row.label), webIcon: "calendar", size: 15)
                    .font(.subheadline.weight(.semibold))
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 10)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .connectedInput()
            }
            .buttonStyle(.plain)
        }
        if rows.count == 1 {
            buttons
        } else {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { buttons }.fixedSize(horizontal: true, vertical: false)
                VStack(spacing: 6) { buttons }
            }
        }
    }
}

private struct MonitoringChart: View {
    let panel: WorkspacePanel
    let series: [WorkspaceRow]
    let samples: [WorkspaceRow]

    private struct Observation: Identifiable {
        let slot, channel, segment: Int
        let height: Double
        var id: String { "\(channel)-\(slot)" }
    }

    private func title(_ row: WorkspaceRow) -> String {
        row.name.isEmpty ? panel.caption(row.label, using: label) : row.name
    }

    // The server scales all channels together and keeps nil buckets. Break the line across missing intervals.
    private var observations: [Observation] {
        var result: [Observation] = []
        for (index, row) in series.enumerated() {
            var segment = 0
            for (slot, height) in (row.readingTrend ?? []).enumerated() {
                guard let height else { segment += 1; continue }
                result.append(Observation(slot: slot, channel: index, segment: segment, height: height))
            }
        }
        return result
    }

    private func color(_ index: Int) -> Color {
        switch index {
        case 0: .accentColor
        case 1: .orange
        default: .blue
        }
    }

    var body: some View {
        let points = observations
        let last = max(1, (series.first?.readingTrend?.count ?? 1) - 1)
        VStack(alignment: .leading, spacing: 10) {
            ForEach(series.indices, id: \.self) { i in
                let row = series[i]
                HStack(alignment: .top, spacing: 8) {
                    WebIcon(i == 0 ? "circle.fill" : i == 1 ? "square.fill" : "triangle.fill", size: 11)
                        .foregroundStyle(color(i)).accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(title(row)).font(.subheadline.bold())
                        if !row.detail.isEmpty {
                            Text(row.detail).font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                        }
                    }
                }
                .accessibilityElement(children: .combine)
            }
            Chart(points) { point in
                LineMark(x: .value("slot", point.slot), y: .value("height", point.height),
                         series: .value("line", "\(point.channel)-\(point.segment)"))
                    .foregroundStyle(color(point.channel))
                    .lineStyle(StrokeStyle(lineWidth: 2, dash: point.channel == 0 ? [] : point.channel == 1 ? [6, 3] : [2, 2]))
                PointMark(x: .value("slot", point.slot), y: .value("height", point.height))
                    .foregroundStyle(color(point.channel))
                    .symbol(point.channel == 0 ? .circle : point.channel == 1 ? .square : .triangle)
                    .symbolSize(24)
            }
            .chartXScale(domain: 0...last)
            .chartYScale(domain: 0...1)
            .chartYAxis { AxisMarks(values: [0.0, 0.5, 1.0]) { AxisGridLine() } }
            .chartXAxis(.hidden)
            .frame(height: 130)
            .padding(.horizontal, 4)
            // The plotted numbers are relative heights. The accessible readings are in the table below.
            .accessibilityHidden(true)
            if let from = samples.last?.at, let to = samples.first?.at, from != to {
                ViewThatFits(in: .horizontal) {
                    HStack { MonitoringDate(at: from).fixedSize(); Spacer(); MonitoringDate(at: to).fixedSize() }
                    VStack(alignment: .leading, spacing: 4) { MonitoringDate(at: from); MonitoringDate(at: to) }
                }
            }
        }
        .padding(14).connectedCard()
    }
}
