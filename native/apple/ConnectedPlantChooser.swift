import SwiftUI

struct ConnectedDirectoryChooser: View {
    let kind: ConnectedDirectoryQuery.Kind
    let entries: [ConnectedMedia.Entry]
    @Binding var selected: String?
    @State private var query = ConnectedDirectoryQuery()

    var body: some View {
        let page = query.results(in: entries, kind: kind)
        ConnectedChooser(title: kind.rawValue, prompt: kind.prompt, emptyKey: "catalogNoMatches",
                         page: page, selected: $selected, search: $query.search, number: $query.page,
                         clear: { query = ConnectedDirectoryQuery() }, shortcuts: { EmptyView() }) {
            Picker(label("catalogFilter"), selection: $query.filter) {
                ForEach(kind.filters, id: \.self) { key in
                    let title = kind == .location && key == "filterAll" ? "catalogAllLocations" : key
                    Text(label(title) + " · " + page.counts[key, default: 0].formatted(.number.locale(appLocale))).tag(key)
                }
            }.pickerStyle(.menu).labelsHidden()
            Picker(label("catalogSort"), selection: $query.mostPlants) {
                Text(label("sortName")).tag(false)
                Text(label("catalogMostPlants")).tag(true)
            }.pickerStyle(.menu).labelsHidden()
        } summary: { entry in
            Text(entry.name).font(.headline).fixedSize(horizontal: false, vertical: true)
            Text(entry.reference).font(.caption.monospaced()).foregroundStyle(.secondary)
            if !entry.terms.isEmpty {
                Text(entry.terms.map(label).joined(separator: " · ")).font(.subheadline)
            }
            Text(label(kind.countLabel) + " · " + entry.plants.formatted(.number.locale(appLocale))).font(.subheadline.monospacedDigit())
        }
    }
}

struct ConnectedPlantChooser: View {
    let media: ConnectedMedia
    @Binding var selected: String?
    @Binding var scope: ConnectedPlantQuery.Scope?
    @Environment(\.locale) private var locale
    @State private var query = ConnectedPlantQuery()

    var body: some View {
        let visible = media.plants ?? []
        let plants = scope.map { visible.filter($0.matches) } ?? visible
        let page = query.results(in: plants)
        let showDeadlines = plants.contains { $0.scheduleGroup != nil || $0.wateringDue }
        ConnectedChooser(title: "plants", prompt: "searchPlants", emptyKey: "noMatches",
                         page: page, selected: $selected, search: $query.search, number: $query.page,
                         clear: clearFilters, scrollControls: scope != nil) {
            if let scope, let entry = scope.entry(in: media) {
                scopeCaption(scope.kind, entry)
            }
            if showDeadlines {
                deadlines(page.counts)
            }
            if let counts = page.dayCounts {
                calendar(counts)
            }
        } filters: {
            Picker(label("filterPlants"), selection: $query.filter) {
                ForEach(ConnectedPlantQuery.Filter.allCases, id: \.self) { filter in
                    if showDeadlines || ![.week, .later, .watering].contains(filter) || query.filter == filter {
                        Text(label(filter.rawValue) + " · " + page.counts[filter, default: 0].formatted(.number.locale(appLocale))).tag(filter)
                    }
                }
            }.pickerStyle(.menu).labelsHidden()
            Picker(label("sortPlants"), selection: $query.byDeadline) {
                Text(label("sortName")).tag(false)
                Text(label("stageDue")).tag(true)
            }.pickerStyle(.menu).labelsHidden()
        } summary: { plant in
            Text(plant.label).font(.headline).lineLimit(3)
            Text("#" + plant.id.prefix(8)).font(.caption.monospaced()).foregroundStyle(.secondary)
            let action = plant.nextAction?.text(translate: label) ?? ""
            if plant.stageDueAt != nil || !action.isEmpty {
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        if !action.isEmpty {
                            Text(action).fontWeight(.medium)
                        }
                        if let due = plant.stageDueAt {
                            let time = Date(timeIntervalSince1970: Double(due) / 1000)
                            let date = time.formatted(.dateTime.day().month().year().hour().minute().locale(locale))
                            Text(label(plant.isStageDue ? "filterStageDue" : "stageDue") + " · " + date)
                        }
                    }
                } icon: {
                    let icon = plant.nextAction?.terms.first.map { WebIcon.action($0) }
                    WebIcon(icon ?? (plant.isStageDue ? "warning" : "calendar"))
                        .foregroundStyle(Color.secondary)
                }
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            }
            ConnectedPlantStatus(plant: plant, compact: true)
        }
        .onReceive(NotificationCenter.default.publisher(for: .NSSystemTimeZoneDidChange)) { _ in
            query.schedule?.reset()
        }
    }

    private func clearFilters() {
        query = ConnectedPlantQuery()
        scope = nil
    }

    private func scopeCaption(_ kind: ConnectedDirectoryQuery.Kind, _ entry: ConnectedMedia.Entry) -> some View {
        let caption = VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 5) {
                WebIcon(kind == .strain ? "strain" : "location", size: 16)
                    .accessibilityHidden(true)
                Text(label(kind.rawValue) + " · " + entry.reference)
            }
            .font(.subheadline).foregroundStyle(.secondary)
            Text(entry.name).font(.headline).fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityElement(children: .combine)
        let clear = Button(label("catalogAllPlants"), action: clearFilters)
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { caption; clear }.fixedSize()
            VStack(alignment: .leading, spacing: 6) { caption; clear }
        }
        .fixedSize(horizontal: false, vertical: true)
        .controlSize(.regular)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder private func calendar(_ counts: [Date: Int]) -> some View {
        Toggle(isOn: Binding(
            get: { query.schedule != nil },
            set: { query.schedule = $0 ? ScheduleQuery() : nil }
        )) {
            HStack {
                Label(label("connectedCalendar"), webIcon: "calendar").font(.headline)
                Spacer()
                WebIcon(query.schedule == nil ? "chevronRight" : "chevron", size: 16)
                    .accessibilityHidden(true)
            }
        }
        .toggleStyle(.button)
        if let schedule = Binding($query.schedule) {
            VStack(alignment: .leading, spacing: 8) {
                Text(label("connectedCalendarHint"))
                    .font(.footnote).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                AgendaCalendar(query: schedule, counts: counts, stageDeadlinesOnly: true)
            }
            .controlSize(.regular)
            #if os(iOS)
            .padding(.bottom, 16)
            #endif
        }
    }

    private func deadlines(_ counts: [ConnectedPlantQuery.Filter: Int]) -> some View {
        let shape = Capsule(style: .circular)
        let buttons = ForEach(ConnectedPlantQuery.Filter.shortcuts, id: \.self) { shortcut in
            let selected = query.filter == shortcut
            let count = counts[shortcut, default: 0].formatted(.number.locale(appLocale))
            Button {
                query.toggle(shortcut)
            } label: {
                HStack(spacing: 5) {
                    if selected { WebIcon("check", size: 15) }
                    Text(label(shortcut.rawValue)).fixedSize(horizontal: false, vertical: true)
                    Text(count).bold().monospacedDigit()
                }
                .font(.subheadline)
                .padding(.horizontal, 8).padding(.vertical, 6)
                .frame(maxWidth: .infinity)
                .background(CultivationTint().opacity(selected ? 0.22 : 0.07), in: shape)
                .overlay(shape.strokeBorder(CultivationTint().opacity(selected ? 0.8 : 0.2)))
                #if os(iOS)
                .frame(minHeight: 44)
                #endif
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(label(shortcut.rawValue))
            .accessibilityValue(count)
            .accessibilityAddTraits(selected ? .isSelected : [])
        }
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: 6) { buttons }.fixedSize(horizontal: true, vertical: false)
            LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 6) { buttons }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(label("connectedDeadlines"))
    }
}

private struct ConnectedChooser<Item: Identifiable, Filter: Hashable, Shortcuts: View, Filters: View, Summary: View>: View where Item.ID == String {
    let title, prompt, emptyKey: String
    let page: ConnectedPage<Item, Filter>
    @Binding var selected: String?
    @Binding var search: String
    @Binding var number: Int
    let clear: () -> Void
    var scrollControls = false
    @ViewBuilder let shortcuts: () -> Shortcuts
    @ViewBuilder let filters: () -> Filters
    @ViewBuilder let summary: (Item) -> Summary
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let inlineControls = scrollControls || page.dayCounts?.isEmpty == false
        NavigationStack {
            VStack(spacing: 0) {
                if !inlineControls { controls.padding(12) }
                List {
                    if inlineControls {
                        controls.listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 12, trailing: 12))
                    }
                    if page.items.isEmpty {
                        ContentUnavailableView {
                            Label(label(emptyKey), webIcon: "search", size: 40)
                        }.listRowSeparator(.hidden)
                    }
                    ForEach(page.items) { item in
                        Button {
                            selected = item.id
                            dismiss()
                        } label: {
                            row(item)
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(selected == item.id ? .isSelected : [])
                    }
                }
                .listStyle(.plain)
                .scrollDismissesKeyboard(.interactively)
                .id(page.number)
            }
            .navigationTitle(label(title))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("cancel")) { dismiss() }
                }
                if selected != nil {
                    ToolbarItem(placement: .confirmationAction) {
                        Button {
                            selected = nil
                            dismiss()
                        } label: {
                            Label(label("cancelSelection"), webIcon: "close")
                        }
                        .help(label("cancelSelection"))
                    }
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 430, idealWidth: 520, minHeight: 470, idealHeight: 600)
        #endif
    }

    private var controls: some View {
        VStack(spacing: 10) {
            HStack(spacing: 8) {
                TextField(label(prompt), text: $search)
                    .textFieldStyle(.roundedBorder)
                    .autocorrectionDisabled()
                Button(action: clear) {
                    Label(label("clearFilters"), webIcon: "refresh")
                }
                .labelStyle(.iconOnly)
                .help(label("clearFilters"))
            }
            shortcuts()
            ViewThatFits(in: .horizontal) {
                HStack { filters() }.fixedSize(horizontal: true, vertical: false)
                VStack { filters() }
            }
            HStack(spacing: 8) {
                if page.pages > 1 {
                    Button { number = page.number - 1 } label: {
                        Label(label("previous"), webIcon: "chevronLeft")
                    }.disabled(page.number == 1).help(label("previous"))
                }
                Text(label("connectedMatches").replacing("{count}", with: page.total.formatted(.number.locale(appLocale)))
                    .replacing("{page}", with: page.number.formatted(.number.locale(appLocale)))
                    .replacing("{pages}", with: page.pages.formatted(.number.locale(appLocale))))
                    .font(.subheadline.monospacedDigit()).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity)
                if page.pages > 1 {
                    Button { number = page.number + 1 } label: {
                        Label(label("next"), webIcon: "chevronRight")
                    }.disabled(page.number == page.pages).help(label("next"))
                }
            }.labelStyle(.iconOnly)
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
    }

    private func row(_ item: Item) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                summary(item)
            }
            Spacer(minLength: 0)
            Circle()
                .strokeBorder(CultivationTint(), lineWidth: 1.5)
                .frame(width: 20, height: 20)
                .overlay { if selected == item.id { WebIcon("check", size: 14).foregroundStyle(CultivationTint()) } }
                .accessibilityHidden(true)
        }
        .padding(.vertical, 6)
        .contentShape(Rectangle())
    }
}
