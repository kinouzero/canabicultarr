import SwiftUI

enum DashboardLayout {
    static let maxWidth: CGFloat = 1220
    static let sidebarThreshold: CGFloat = 936
    static let sidebarWidth: CGFloat = 240
    static let gap: CGFloat = 12
    static let minimumCardWidth: CGFloat = 300

    @MainActor static var phone: Bool {
        #if os(iOS)
        UIDevice.current.userInterfaceIdiom == .phone
        #else
        false
        #endif
    }

    static func cardWidth(in width: CGFloat) -> CGFloat {
        let count = max(1, ((width + gap) / (minimumCardWidth + gap)).rounded(.down))
        return (width - (count - 1) * gap) / count
    }
}

extension View {
    /// Measure the actual row after sidebar, window insets and page padding.
    func dashboardCardWidth() -> some View {
        let phone = DashboardLayout.phone
        return containerRelativeFrame(.horizontal) { width, _ in
            phone ? width : DashboardLayout.cardWidth(in: width)
        }
    }
}

struct DashboardSiteBar<Content: View>: View {
    let name: String
    @ViewBuilder let content: (Bool) -> Content
    @Environment(\.dynamicTypeSize) private var size
    @State private var narrow = false

    var body: some View {
        let stacked = size.isAccessibilitySize || narrow
        let layout = stacked ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                             : AnyLayout(HStackLayout(spacing: 8))
        let minimum: CGFloat = name.count > 9 || size > .xLarge ? 500 : 340
        layout { content(stacked) }
            .onGeometryChange(for: Bool.self) { $0.size.width < minimum } action: { narrow = $0 }
    }
}

struct DashboardMetrics<Content: View>: View {
    let count: Int
    @ViewBuilder let content: () -> Content
    @Environment(\.dynamicTypeSize) private var size
    @State private var capacity = 2

    var body: some View {
        let columns = size.isAccessibilitySize ? 1 : columnCount
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: DashboardLayout.gap), count: columns),
                  spacing: DashboardLayout.gap, content: content)
            .onGeometryChange(for: Int.self) { proxy in
                Int((proxy.size.width + DashboardLayout.gap) / 152)
            } action: { capacity = $0 }
    }

    private var columnCount: Int {
        if capacity >= count { return max(1, count) }
        if count == 6 && capacity >= 3 { return 3 }
        return 2
    }
}

struct DashboardSiteName: View {
    let name: String
    let stacked: Bool
    var selectable = false

    var body: some View {
        HStack(spacing: 8) {
            WebIcon("building", size: 17)
            Text(name)
                .font(.subheadline.weight(.semibold)).minimumScaleFactor(0.88)
                .lineLimit(stacked ? 2 : 1)
                .frame(maxWidth: .infinity, alignment: .leading)
            if selectable { WebIcon("chevron", size: 15) }
        }
        .foregroundStyle(Color.primary)
        .padding(.horizontal, 10).frame(minHeight: 40)
        .background(CultivationBackground(panel: true), in: .rect(cornerRadius: 11))
        .overlay(RoundedRectangle(cornerRadius: 11).strokeBorder(CultivationTint().opacity(0.55)))
    }
}

struct DashboardGrid<Content: View>: View {
    var compact = false
    @ViewBuilder let content: () -> Content
    @Environment(\.dynamicTypeSize) private var size

    var body: some View {
        let single = compact || DashboardLayout.phone || size.isAccessibilitySize
        let column: GridItem.Size = single ? .flexible() : .adaptive(minimum: DashboardLayout.minimumCardWidth)
        LazyVGrid(columns: [GridItem(column, spacing: DashboardLayout.gap, alignment: .top)],
                  spacing: DashboardLayout.gap, content: content)
    }
}
