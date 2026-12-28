import SwiftUI

struct ConnectedTabs {
    let parent: WorkspacePanel
    let links: [WorkspaceRow]
    let current: WorkspaceRoute
    let select: (String) -> Void

    var title: String { label(parent.title == "serverSettings" ? "connectedSettings" : parent.title) }

    func title(for row: WorkspaceRow) -> String {
        switch row.screen {
        case "serverItems": label("connectedItemList")
        case "serverInventoryAnalysis": label("connectedAnalysis")
        case "serverData": label("connectedData")
        case "serverThemes": label("connectedThemes")
        case "serverEditAccount": label("connectedProfile")
        case "serverDisplayPreferences": label("connectedAccountPreferences")
        case "serverRights": label("connectedAccess")
        case "serverSecurity": label("connectedSecurity")
        default: parent.caption(row.label, using: label)
        }
    }
}

struct ConnectedTabBar: View {
    let tabs: ConnectedTabs
    let dirty: Bool
    @State private var pending: String?

    var body: some View {
        ScrollViewReader { reader in
            ScrollView(.horizontal) {
                HStack(spacing: 4) {
                    ForEach(tabs.links, id: \.screen) { row in
                        let selected = tabs.current == row.route
                        Button {
                            guard !selected else { return }
                            if dirty { pending = row.screen } else { tabs.select(row.screen) }
                        } label: {
                            Label(tabs.title(for: row), webIcon: row.pageIcon)
                                .font(.subheadline.weight(selected ? .semibold : .medium))
                                .fixedSize()
                                .padding(.horizontal, 10)
                                .frame(minHeight: 44)
                                .foregroundStyle(selected ? AnyShapeStyle(CultivationTint()) : AnyShapeStyle(.primary))
                                .overlay(alignment: .bottom) {
                                    if selected { Capsule().fill(CultivationTint()).frame(height: 3) }
                                }
                                .contentShape(.rect)
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(selected ? .isSelected : [])
                        .accessibilityIdentifier("connected.tab." + row.screen)
                    }
                }
            }
            .scrollIndicators(.hidden)
            .overlay(alignment: .bottom) { Divider() }
            .onAppear { reader.scrollTo(tabs.current.screen) }
        }
        .alert(label("connectedDiscardChanges"), isPresented: Binding(
            get: { pending != nil }, set: { if !$0 { pending = nil } }
        ), presenting: pending) { next in
            Button(label("cancel"), role: .cancel) {}
            Button(label("connectedDiscard"), role: .destructive) { tabs.select(next) }
        }
    }
}

struct ConnectedProfileHeading: View {
    let account: WorkspacePanel

    var body: some View {
        HStack(spacing: 12) {
            let initials = account.subject.split(whereSeparator: \.isWhitespace).prefix(2).compactMap(\.first)
            Text(String(initials).uppercased())
                .font(.headline).foregroundStyle(CultivationTint())
                .frame(width: 46, height: 46)
                .background(CultivationTint().opacity(0.13), in: Circle())
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 5) {
                Text(account.subject).font(.headline)
                if let email = account.rows.first(where: { $0.label == "serverAccountEmail" }) {
                    Text(email.name).font(.subheadline).textSelection(.enabled).foregroundStyle(.secondary)
                    if !email.badge.isEmpty {
                        let verified = email.badge == "serverVerified"
                        ConnectedTag(title: label(email.badge), symbol: verified ? "check" : "mail",
                                     color: verified ? .green : .orange)
                    }
                }
            }
        }
        .padding(12)
        .connectedCard()
    }
}
