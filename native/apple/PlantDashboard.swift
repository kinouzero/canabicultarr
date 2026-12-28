import SwiftUI

extension Color {
    static let recordCaption = Color.primary.opacity(0.76)
}

struct CultivationTint: ShapeStyle {
    func resolve(in environment: EnvironmentValues) -> Color {
        environment.nativePalette.colors(environment.colorScheme).accent
    }
}

struct CultivationBackground: ShapeStyle {
    var panel = false

    func resolve(in environment: EnvironmentValues) -> Color {
        let colors = environment.nativePalette.colors(environment.colorScheme)
        return panel ? colors.surface : colors.canvas
    }
}

extension View {
    func cultivationPanel(selected: Bool = false) -> some View {
        let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)
        return padding(14)
            .background(CultivationTint().opacity(selected ? 0.12 : 0.04), in: shape)
            .background(CultivationBackground(panel: true), in: shape)
            .overlay(shape.strokeBorder(CultivationTint().opacity(selected ? 0.8 : 0.2)).allowsHitTesting(false))
            .contentShape(shape)
    }
}

private struct PlantCriteria: Equatable {
    var search = ""
    var filter = "all"
    var sort = "recent"
    var groupByLocation = true { didSet { page = 1 } }
    var page = 1
    var revision = 0
    var location: PlantLocation?
    var galleryPage = 1

    var gallery: Bool { groupByLocation && location == nil }
    var filtered: Bool { !search.isEmpty || filter != "all" }

    mutating func show(_ place: PlantLocation) {
        galleryPage = page
        location = place
        page = 1
    }

    mutating func backToGallery() {
        location = nil
        page = galleryPage
    }

    mutating func clearFilters() {
        search = ""
        filter = "all"
        sort = "recent"
        page = 1
    }

    var selectionScope: Self {
        var scope = self
        scope.page = 1
        return scope
    }
}

struct PlantDashboard: View {
    let sites: Sites
    let site: Site
    var strain: LocalStrain?
    @Environment(\.scenePhase) private var phase
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var wide = false
    @State private var fitsSidebar = false
    private var sidebar: Bool { strain == nil && fitsSidebar && !typeSize.isAccessibilitySize }
    @State private var page: LocalDashboardPage?
    @State private var showingStrains = false
    @State private var showChannels = true
    @State private var criteria = PlantCriteria()
    @State private var collapsedLocations = Set<PlantLocation>()
    @State private var plants: [Plant] = []
    @State private var stageOptions: [WorkspaceOption] = []
    @State private var counts: PlantCounts?
    @State private var hasNext = false
    @State private var editing = false
    @State private var selection: PlantBatchSelection?
    @State private var batch: PlantBatchDraft?
    @State private var care: BatchCareDraft?
    @State private var error: String?
    @State private var busy = true

    var body: some View {
        let phone = DashboardLayout.phone
        ScrollViewReader { reader in
            HStack(spacing: 0) {
                if sidebar {
                    LocalDashboardMenu(site: site, dashboard: {
                        reader.scrollTo("top", anchor: .top)
                    }, page: $page, strains: $showingStrains)
                    Divider()
                }
                dashboard(reader)
            }
        }
        .navigationDestination(isPresented: $showingStrains) {
            StrainCatalog(sites: sites, site: site)
        }
        .sheet(item: $page, onDismiss: { criteria.revision += 1 }) { page in
            WorkspaceSheet(source: .local(sites), screen: page.screen, id: page.siteID)
        }
        .background(CultivationBackground())
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width in
            wide = !phone && width >= 640
            fitsSidebar = !phone && width >= DashboardLayout.sidebarThreshold
        }
    }

    private func dashboard(_ reader: ScrollViewProxy) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                heading.id("top")
                if let counts {
                    metrics(counts)
                }
                filters
                if let location = criteria.location {
                    Button { criteria.backToGallery() } label: {
                        Label(label("plantGalleryBack"), webIcon: "chevronLeft")
                    }
                    .buttonStyle(.bordered)
                    Label(locationName(location), webIcon: locationIcon(location))
                        .font(.headline).accessibilityAddTraits(.isHeader)
                }
                if busy {
                    ProgressView().frame(maxWidth: .infinity)
                } else if let error {
                    ContentUnavailableView {
                        Label(label(error), webIcon: "warning", size: 40)
                    }
                } else if plants.isEmpty {
                    let narrowed = criteria.filtered || criteria.location != nil
                    ContentUnavailableView {
                        Label(label(narrowed ? "noMatches" : "emptyPlants"), webIcon: narrowed ? "search" : "leaf", size: 40)
                    }
                } else {
                    cards
                }
                if !busy && (criteria.page > 1 || hasNext) {
                    HStack {
                        Button(label("previous")) { criteria.page -= 1 }.disabled(criteria.page == 1)
                        Spacer()
                        Text(criteria.page, format: .number).monospacedDigit()
                        Spacer()
                        Button(label("next")) { criteria.page += 1 }.disabled(!hasNext)
                    }.buttonStyle(.bordered)
                }
            }
            .padding(16)
            .frame(maxWidth: DashboardLayout.maxWidth)
            .frame(maxWidth: .infinity)
        }
        .onChange(of: criteria.page) { reader.scrollTo("top", anchor: .top) }
        .onChange(of: criteria.location) { reader.scrollTo("top", anchor: .top) }
        .scrollDismissesKeyboard(.interactively)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if let selection {
                let selected = selection.plants
                let all = !plants.isEmpty && plants.allSatisfy(selection.contains)
                VStack(spacing: 0) {
                    if selection.overLimit {
                        Text(label("batchPlantLimit")).foregroundStyle(.red)
                            .padding(8).frame(maxWidth: .infinity).background(.regularMaterial)
                    }
                    PlantBatchBar(plants: selected, all: all) {
                        self.selection?.set(plants, selected: !all)
                    } cancel: {
                        self.selection = nil
                    } choose: { kind in
                        batch = PlantBatchDraft(kind: kind, plants: selected, stageOptions: stageOptions)
                    } chooseCare: { kind in
                        care = BatchCareDraft(kind: kind, plantIds: selected.map(\.id))
                    }
                    .disabled(busy || error != nil)
                }
            }
        }
        .onChange(of: criteria.selectionScope) { selection = nil }
        .onChange(of: site.id) {
            collapsedLocations.removeAll()
            selection = nil
            batch = nil
            care = nil
            criteria = PlantCriteria(revision: criteria.revision + 1)
        }
        .navigationTitle(label(strain == nil ? "dashboard" : "plants"))
        .toolbar {
            if strain == nil && !sidebar {
                Button { page = LocalDashboardPage(screen: "site", siteID: site.id) } label: {
                    Label(label("workspace"), webIcon: "layoutGrid")
                }.help(label("workspace"))
                Button { showingStrains = true } label: {
                    Label(label("strains"), webIcon: "strain")
                }.help(label("strains"))
            }
        }
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .sheet(isPresented: $editing) {
            PlantEditor(sites: sites, site: site, strain: strain?.name ?? "", location: criteria.location) {
                criteria.clearFilters()
                criteria.revision += 1
            }
        }
        .sheet(item: $batch) { draft in
            PlantBatchEditor(sites: sites, site: site, draft: draft) {
                selection = nil
                criteria.revision += 1
            }
        }
        .sheet(item: $care) { draft in
            WorkspaceSheet(source: .local(sites), screen: draft.kind.rawValue, id: site.id, plantIds: draft.plantIds) {
                selection = nil
                criteria.revision += 1
            }
        }
        .onChange(of: phase) {
            if phase == .active && batch == nil && care == nil { criteria.revision += 1 }
        }
        .task(id: criteria) { await load(criteria) }
    }

    private var heading: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let strain {
                Label(strain.name, webIcon: "strain")
                    .font(.headline).accessibilityAddTraits(.isHeader)
            } else if wide {
                HStack {
                    Label(label("connectedYourPlants"), webIcon: "leaf")
                        .font(.headline).accessibilityAddTraits(.isHeader)
                    Spacer()
                    #if os(macOS)
                    SharingButton(sites: sites, site: site)
                    #endif
                }
            }
            DashboardSiteBar(name: site.name) { stacked in
                DashboardSiteName(name: site.name, stacked: stacked)
                    .accessibilityAddTraits(.isHeader)
                HStack(spacing: 8) {
                    Button { showChannels.toggle() } label: {
                        Label(label(showChannels ? "connectedHideChannels" : "connectedShowChannels"),
                              webIcon: showChannels ? "eye" : "eyeOff")
                    }
                    .help(label(showChannels ? "connectedHideChannels" : "connectedShowChannels"))
                    if strain == nil {
                        NavigationLink {
                            LocalScheduleView(sites: sites, site: site, changed: { criteria.revision += 1 })
                                .padding(16)
                                .frame(maxWidth: 1120)
                        } label: {
                            Label(label("agendaSite"), webIcon: "calendar")
                        }.help(label("agendaSite"))
                    }
                    Button { selection = selection == nil ? PlantBatchSelection() : nil } label: {
                        Label(label(selection == nil ? "selectPlants" : "cancelSelection"),
                              webIcon: selection == nil ? "check" : "close")
                    }
                    .help(label(selection == nil ? "selectPlants" : "cancelSelection"))
                    .disabled(busy || plants.isEmpty)
                    Button { criteria.revision += 1 } label: {
                        Label(label("refresh"), webIcon: "refresh")
                    }.help(label("refresh"))
                    Button { editing = true } label: {
                        Label(label("addPlant"), webIcon: "plus")
                    }
                    .help(label("addPlant"))
                    .keyboardShortcut("n")
                }
                .buttonStyle(ConnectedIconStyle()).labelStyle(.iconOnly)
            }
            #if os(macOS)
            if !wide && strain == nil { SharingButton(sites: sites, site: site) }
            #endif
        }
    }

    private func metrics(_ totals: PlantCounts) -> some View {
        DashboardMetrics(count: 6) {
            metric("all", "filterAll", "layoutGrid", totals.total)
            metric("active", "filterActive", "leaf", totals.active)
            metric("planned", "planned", "clock", totals.planned, color: .blue)
            metric("due", "filterDue", "bell", totals.due, color: .orange)
            metric("maturation", "maturation", "hourglass", totals.maturation, color: .teal)
            metric("archived", "archived", "archive", totals.archived, color: .secondary)
        }
        .accessibilityLabel(label("filterPlants"))
    }

    private func metric(_ key: String, _ title: String, _ symbol: String, _ count: Int, color: Color? = nil) -> some View {
        let selected = criteria.filter == key
        return Button {
            criteria.filter = selected ? "all" : key
            criteria.page = 1
        } label: {
            DashboardMetric(title: label(title), icon: symbol, color: color,
                            value: count.formatted(.number.locale(appLocale)), selected: selected)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label(title))
        .accessibilityValue(count.formatted(.number.locale(appLocale)))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private var filters: some View {
        HStack(spacing: 8) {
            CatalogSearch(text: $criteria.search, prompt: "searchPlants", showsClear: false)
                .font(.subheadline)
                .onChange(of: criteria.search) { criteria.page = 1 }
            if criteria.location == nil {
                Toggle(isOn: $criteria.groupByLocation) {
                    Label(label("groupByLocation"), systemImage: criteria.groupByLocation ? "rectangle.3.group.fill" : "rectangle.3.group")
                }
                .toggleStyle(.button)
                .labelStyle(.iconOnly)
                .help(label("groupByLocation"))
            }
            CatalogMenu(title: "sortPlants", value: $criteria.sort, expanded: wide && !typeSize.isAccessibilitySize,
                        choices: [("recent", "sortRecent"), ("name", "sortName"), ("due", "sortDue")])
                .onChange(of: criteria.sort) { criteria.page = 1 }
            if criteria.filtered || criteria.sort != "recent" {
                Button { criteria.clearFilters() } label: {
                    Label(label("clearFilters"), systemImage: "arrow.uturn.backward")
                }.labelStyle(.iconOnly).help(label("clearFilters"))
            }
        }
        .buttonStyle(ConnectedIconStyle())
    }

    @ViewBuilder private var cards: some View {
        if criteria.gallery {
            LazyVStack(alignment: .leading, spacing: 12) {
                ForEach(PlantLocationGroup.sections(plants)) { group in
                    let expanded = selection != nil || !collapsedLocations.contains(group.location)
                    VStack(spacing: 12) {
                        DashboardDisclosure(title: locationName(group.location),
                                            symbol: locationIcon(group.location),
                                            expanded: Binding(get: { expanded }, set: { value in
                                                if value { collapsedLocations.remove(group.location) }
                                                else { collapsedLocations.insert(group.location) }
                                            }), count: group.total)
                            .disabled(selection != nil)
                            .accessibilityHint(selection == nil ? label(expanded ? "collapse" : "expand") : "")
                            .accessibilityAddTraits(.isHeader)
                        if expanded { galleryRow(group) }
                    }
                }
            }
        } else {
            DashboardGrid {
                ForEach(plants) { plant in card(plant) }
            }
        }
    }

    private func galleryRow(_ group: PlantLocationGroup) -> some View {
        return ScrollView(.horizontal) {
            HStack(alignment: .top, spacing: DashboardLayout.gap) {
                ForEach(group.plants) { plant in
                    card(plant).dashboardCardWidth()
                }
                if group.hasMore {
                    Button { criteria.show(group.location) } label: {
                        VStack(spacing: 8) {
                            WebIcon("arrow").font(.title2)
                            Text(label("plantGalleryAll")).font(.headline)
                            Text(group.total, format: .number).monospacedDigit()
                        }
                        .frame(minWidth: 96, minHeight: 88)
                        .cultivationPanel()
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(label("plantGalleryAll") + " · " + locationName(group.location))
                    .accessibilityValue(group.total.formatted(.number.locale(appLocale)))
                }
            }
            .scrollTargetLayout()
        }
        .scrollTargetBehavior(.viewAligned(limitBehavior: .always))
        .scrollIndicatorsFlash(onAppear: group.total > 1)
    }

    private func locationName(_ location: PlantLocation) -> String {
        location.room.map { $0 + " › " + (location.zone ?? label("noZone")) } ?? label("siteLevel")
    }

    private func locationIcon(_ location: PlantLocation) -> String {
        location.room == nil ? "building" : location.zone == nil ? "home" : "zone"
    }

    private func card(_ plant: Plant) -> some View {
        LocalPlantCard(sites: sites, site: site, plant: plant, showChannels: showChannels,
                       linkedStrain: strain == nil, selected: selection?.contains(plant), toggle: {
            let selected = selection?.contains(plant) == true
            selection?.set([plant], selected: !selected)
        }, refresh: { criteria.revision += 1 })
    }

    private func load(_ query: PlantCriteria) async {
        busy = true
        defer { if !Task.isCancelled { busy = false } }
        error = nil
        do {
            if !query.search.isEmpty { try await Task.sleep(for: .milliseconds(220)) }
            let result = try await sites.plants(siteId: site.id, page: query.page, search: query.search,
                                                filter: query.filter, sort: query.sort,
                                                groupByLocation: query.gallery, gallery: query.gallery,
                                                location: query.location, strainId: strain?.id, includeCovers: true)
            guard !Task.isCancelled else { return }
            if result.error == nil && result.data.isEmpty && query.page > 1 {
                criteria.page -= 1
                return
            }
            plants = result.data
            selection?.refresh(plants)
            stageOptions = result.stageOptions ?? []
            counts = result.plantCounts
            hasNext = result.hasNext
            error = result.error
        } catch {
            if !Task.isCancelled { self.error = "storageUnavailable" }
        }
    }
}

struct ReadingSuggestionButton: View {
    let sites: Sites
    let plantId: String
    let suggestion: ReadingSuggestion
    let refresh: () -> Void
    @State private var open = false

    var body: some View {
        let date = Date(timeIntervalSince1970: Double(suggestion.measuredAt) / 1000)
        let direction = label(suggestion.direction)
        Button { open = true } label: {
            HStack(spacing: 8) {
                WebIcon("warning").foregroundStyle(.orange)
                VStack(alignment: .leading, spacing: 3) {
                    Text(label(suggestion.action)).font(.callout.weight(.medium))
                    Text(suggestion.value + " · " + direction + " " + suggestion.threshold)
                        .font(.subheadline.monospacedDigit())
                    Text(suggestion.channel + " · " + date.appFormatted())
                        .font(.caption).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle)
                }
                Spacer(minLength: 0)
                WebIcon("chevronRight", size: 15).foregroundStyle(.secondary)
            }
            .multilineTextAlignment(.leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(label("readingSuggestions"))
        .sheet(isPresented: $open, onDismiss: refresh) {
            WorkspaceSheet(source: .local(sites), screen: "plantSuggestions", id: plantId)
        }
    }
}

struct WateringHint: View {
    let key: String?

    var body: some View {
        if let key, !key.isEmpty {
            Label(label(key), webIcon: "water")
                .font(.subheadline)
                .foregroundStyle(Color.recordCaption)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

struct PlantSummary: View {
    let sites: Sites
    let plant: Plant
    let site: Site
    let showReminder: Bool
    let refresh: () -> Void
    @State private var choosingPot = false
    @Environment(\.dynamicTypeSize) private var typeSize

    private var stageIcon: String { WebIcon.phase(plant.stage, custom: plant.stageIcon) }

    var body: some View {
        let timing = CardTiming(plant)
        let sharedDeadline = plant.sameReminderAsStage && timing.due != nil
        VStack(alignment: .leading, spacing: 8) {
            RecordName(name: plant.name ?? plant.strain, id: plant.id, arrow: false)
                .textSelection(.enabled)
            ConnectedTagLayout {
                ConnectedTag(title: plant.stageName ?? label(plant.stage), symbol: stageIcon, color: timing.delayColor)
                if let name = plant.name, name != plant.strain {
                    ConnectedTag(title: plant.strain, symbol: "strain")
                }
                ForEach(plant.traits.badges, id: \.self) { ConnectedTrait(key: "trait_" + $0) }
                if plant.stage != "planned", let day = timing.day {
                    ConnectedTag(title: timing.ageLabel(day), symbol: "clock", color: timing.delayColor)
                }
            }
            if showReminder, !sharedDeadline, let next = plant.nextReminder, let due = plant.nextDueAt {
                VStack(alignment: .leading, spacing: 3) {
                    Text(next).font(.subheadline.weight(.semibold))
                    ReminderCaption(date: Date(timeIntervalSince1970: Double(due) / 1000),
                                    stage: plant.nextReminderStage, stageName: plant.nextReminderStageName)
                }
                .accessibilityElement(children: .combine)
            }
            if plant.stage != "planned" {
                LazyVGrid(columns: [GridItem(typeSize.isAccessibilitySize ? .flexible() : .adaptive(minimum: 252),
                                             spacing: 12)], alignment: .leading, spacing: 6) {
                    if let sown = plant.sownAt {
                        date("sownAt", "seed", sown)
                    } else if let taken = plant.cuttingTakenAt {
                        date("cuttingTakenAt", "sprout", taken)
                    }
                    if let since = timing.since, since != plant.sownAt && since != plant.cuttingTakenAt {
                        date("stageSince", stageIcon, since)
                    }
                    if let due = timing.due {
                        date("stageDue", "clock", due, tint: timing.delayColor,
                             reminder: showReminder && sharedDeadline ? plant.nextReminder : nil)
                    } else if plant.stageIndefinite && !["maturation", "archived"].contains(plant.stage) {
                        metric("stageDue", "clock", label("serverIndefiniteStage"))
                    }
                    if plant.canManagePot {
                        potAction
                    } else if let pot = plant.currentPot {
                        metric("currentPot", "pot", pot)
                    }
                    if let weight = plant.harvestWeightGrams {
                        metric("harvestWeightGrams", "harvest", LocalStage.formattedWeight(weight, locale: appLocale))
                    }
                    if let watered = timing.lastWatering {
                        date("connectedLastWatering", "water", watered)
                    }
                }
            }
            ConnectedLocationTrail(path: [site.name, plant.room, plant.zone].compactMap { $0 }.joined(separator: " › "))
                .font(.caption).foregroundStyle(Color.recordCaption)
            WateringHint(key: plant.wateringHint)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func date(_ key: String, _ symbol: String, _ at: Int64, tint: Color? = nil,
                      reminder: String? = nil) -> some View {
        metric(key, symbol, Date(timeIntervalSince1970: Double(at) / 1000).appFormatted(date: .numeric),
               tint: tint, reminder: reminder)
    }

    private func metric(_ key: String, _ symbol: String, _ value: String, tint: Color? = nil,
                        reminder: String? = nil) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            PlantMetricLine(key: key, symbol: symbol, value: value, tint: tint)
            if let reminder {
                Text(label("cycleReminder") + " · " + reminder).font(.caption.weight(.medium))
                    .accessibilityLabel(label("nextReminder") + " · " + reminder)
            }
        }
        .textSelection(.enabled)
        .padding(.horizontal, 12).padding(.vertical, 8)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(CultivationTint().opacity(0.09), in: .rect(cornerRadius: 12))
    }

    private var potAction: some View {
        let action = plant.currentPot == nil ? "serverAssignPot" : "serverPlantPots"
        return Button { choosingPot = true } label: {
            HStack(spacing: 8) {
                WebIcon("pot").foregroundStyle(CultivationTint())
                VStack(alignment: .leading, spacing: 2) {
                    if let pot = plant.currentPot {
                        Text(label("currentPot")).font(.caption).foregroundStyle(Color.recordCaption)
                        Text(pot).lineLimit(2).truncationMode(.middle).multilineTextAlignment(.leading)
                    } else {
                        Text(label(action))
                    }
                }
                .font(.subheadline.weight(.semibold))
                Spacer(minLength: 0)
                WebIcon(plant.currentPot == nil ? "plus" : "edit", size: 16)
                    .foregroundStyle(CultivationTint())
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .frame(minHeight: 44)
            .background(CultivationTint().opacity(0.09), in: .rect(cornerRadius: 12))
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .help(label(action))
        .accessibilityLabel(label(action))
        .accessibilityValue(plant.currentPot ?? "")
        .sheet(isPresented: $choosingPot, onDismiss: refresh) {
            WorkspaceSheet(source: .local(sites), screen: "plantPots", id: plant.id)
        }
    }
}

struct PlantEditor: View {
    let sites: Sites
    let site: Site
    let plant: Plant?
    let saved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var strain = ""
    @State private var name: String
    @State private var room: String
    @State private var zone: String
    @State private var quantity = 1
    @State private var busy = false
    @State private var error: String?

    init(sites: Sites, site: Site, plant: Plant? = nil, strain: String = "", location: PlantLocation? = nil,
         saved: @escaping () -> Void) {
        self.sites = sites
        self.site = site
        self.plant = plant
        self.saved = saved
        _strain = State(initialValue: strain)
        _name = State(initialValue: plant?.name ?? "")
        _room = State(initialValue: plant?.room ?? location?.room ?? "")
        _zone = State(initialValue: plant?.zone ?? location?.zone ?? "")
    }

    private var missingRoom: Bool {
        !zone.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            room.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if let plant {
                        LabeledContent(label("strain"), value: plant.strain)
                    } else {
                        TextField(label("strain"), text: $strain)
                        NavigationLink {
                            StrainCatalog(sites: sites, select: { strain = $0.name })
                        } label: {
                            Label(label("searchStrains"), webIcon: "search")
                        }
                    }
                    TextField(label("plantName"), text: $name)
                    if plant == nil {
                        Stepper(value: $quantity, in: 1...50) {
                            LabeledContent(label("batchQuantity"), value: quantity.formatted(.number.locale(appLocale)))
                        }
                    }
                }
                Section(label("plantLocation")) {
                    Label(site.name, webIcon: "building")
                    TextField(label("room"), text: $room)
                    TextField(label("zone"), text: $zone)
                    if missingRoom { Text(label("invalidLocation")).foregroundStyle(.red) }
                }
                if let error { Text(label(error)).foregroundStyle(.red) }
            }
            .formStyle(.grouped)
            .disabled(busy)
            .navigationTitle(label(plant == nil ? "addPlant" : "editPlant"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("cancel")) { dismiss() }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(label("save")) { Task { await save() } }
                        .disabled(busy || missingRoom ||
                                  (plant == nil && strain.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty))
                }
            }
        }
        .interactiveDismissDisabled(busy)
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 420)
        #endif
    }

    private func save() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            if let plant {
                error = try await sites.updatePlant(id: plant.id, name: name, room: room, zone: zone).error
            } else {
                error = try await sites.createPlant(siteId: site.id, strain: strain, name: name, room: room,
                                                    zone: zone, quantity: quantity).error
            }
            if error == nil {
                saved()
                dismiss()
            }
        } catch {
            self.error = "storageUnavailable"
        }
    }
}
