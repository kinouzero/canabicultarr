import SwiftUI

struct TraitBadges: View {
    let traits: StrainTraits

    var body: some View {
        let badges = traits.badges
        if !badges.isEmpty {
            ConnectedTagLayout {
                ForEach(badges, id: \.self) { ConnectedTrait(key: "trait_" + $0) }
            }
        }
    }
}

private struct StrainQuery: Equatable {
    var search = "" { didSet { page = 1 } }
    var sort = "name" { didSet { page = 1 } }
    var page = 1
    var revision = 0
}

private struct StrainBatch: Identifiable {
    let id = UUID()
    let rows: [LocalStrain]
}

struct StrainCatalog: View {
    let sites: Sites
    var site: Site?
    var select: ((LocalStrain) -> Void)?
    @Environment(\.dismiss) private var dismiss
    @State private var result: Page<LocalStrain>?
    @State private var query = StrainQuery()
    @State private var creating = false
    @State private var editing: LocalStrain?
    @State private var creatingPlant: LocalStrain?
    @State private var busy = true
    @State private var selection: Set<String>?
    @State private var batch: StrainBatch?
    @State private var saved = false
    @FocusState private var searching: Bool
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var wide = false

    var body: some View {
        VStack(spacing: 12) {
            HStack(spacing: 8) {
                CatalogSearch(text: $query.search, prompt: "searchStrains", showsClear: query.sort == "name")
                    .focused($searching).onSubmit { searching = false }
                CatalogMenu(title: "sortStrains", value: $query.sort, expanded: wide && !typeSize.isAccessibilitySize,
                            choices: [("name", "sortName"), ("recent", "sortNewest"), ("oldest", "sortOldest")])
                if query.sort != "name" {
                    Button { query = StrainQuery(revision: query.revision) } label: {
                        Label(label("clearFilters"), systemImage: "arrow.uturn.backward")
                    }.labelStyle(.iconOnly).help(label("clearFilters"))
                }
            }
            .buttonStyle(ConnectedIconStyle())
            .onGeometryChange(for: Bool.self) { $0.size.width >= 580 } action: { wide = $0 }
            if saved && !busy && result != nil && result?.error == nil {
                Label(label("strainsSaved"), webIcon: "check").foregroundStyle(CultivationTint())
            }
            ScrollView {
                if busy {
                    ProgressView().accessibilityLabel(label("busy"))
                } else if let result, result.error == nil {
                    if result.data.isEmpty {
                        ContentUnavailableView {
                            Label(label(query.search.isEmpty ? "emptyStrains" : "noMatches"), webIcon: "strain", size: 40)
                        }
                    }
                    DashboardGrid {
                        ForEach(result.data) { strain in card(strain) }
                    }.buttonStyle(.plain)
                } else {
                    ContentUnavailableView {
                        Label(label(result?.error ?? "storageUnavailable"), webIcon: "warning", size: 40)
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .id(query.page)
            if let selection, let rows = result?.data {
                selectionBar(selection, rows: rows)
            }
            HStack(spacing: 8) {
                if !busy, let count = result?.strainCount {
                    Label(count.formatted(.number.locale(appLocale)), webIcon: "strain", size: 16)
                        .font(.subheadline.weight(.semibold)).monospacedDigit()
                        .accessibilityElement(children: .ignore)
                        .accessibilityLabel(label("strains"))
                        .accessibilityValue(count.formatted(.number.locale(appLocale)))
                        .help(label("strains"))
                }
                LocalPager(page: $query.page, hasNext: result?.hasNext == true) {
                    saved = false
                    query.revision += 1
                }
                .disabled(busy)
            }
        }
        .padding(16)
        .frame(maxWidth: DashboardLayout.maxWidth)
        .navigationTitle(label("strains"))
        .toolbar {
            if select == nil && selection == nil {
                Button {
                    searching = false
                    saved = false
                    selection = []
                } label: {
                    Label(label("selectStrains"), webIcon: "check")
                }.help(label("selectStrains")).disabled(busy || result?.data.isEmpty != false)
            }
            Button { creating = true } label: {
                Label(label("addStrain"), webIcon: "plus")
            }.help(label("addStrain")).disabled(busy || selection != nil)
        }
        .sheet(isPresented: $creating) {
            StrainEditor(sites: sites) {
                saved = false
                query = StrainQuery(revision: query.revision + 1)
            }
        }
        .sheet(item: $editing) { strain in
            StrainEditor(sites: sites, original: strain) { query.revision += 1 }
        }
        .sheet(item: $creatingPlant) { strain in
            if let site {
                PlantEditor(sites: sites, site: site, strain: strain.name) {}
            }
        }
        .sheet(item: $batch) { draft in
            StrainEditor(sites: sites, batch: draft, reload: { refreshBatch(saved: false) }) {
                refreshBatch(saved: true)
            }
        }
        .onChange(of: query) { before, after in
            selection = nil
            if before.revision == after.revision { saved = false }
        }
        .task(id: query) { await load(query) }
    }

    @ViewBuilder private func card(_ strain: LocalStrain) -> some View {
        let checked = selection?.contains(strain.id) == true
        let summary = StrainSummary(strain: strain, linked: select == nil)
            .padding(DashboardLayout.gap)
            .contentShape(.rect)
        if let select {
            Button {
                select(strain)
                dismiss()
            } label: { summary.connectedCard() }
        } else if selection != nil {
            Button {
                if checked { selection?.remove(strain.id) } else { selection?.insert(strain.id) }
            } label: {
                VStack(spacing: 0) {
                    LocalRecordCover(path: strain.coverPath)
                    summary
                }
                .connectedCard()
                .overlay(alignment: .topLeading) {
                    CardSelectionIcon(selected: checked).accessibilityHidden(true)
                }
                .selectedCardBorder(checked)
            }
            .accessibilityAddTraits(checked ? .isSelected : [])
        } else {
            VStack(spacing: 0) {
                NavigationLink {
                    StrainDetails(sites: sites, id: strain.id, site: site)
                } label: {
                    VStack(spacing: 0) {
                        LocalRecordCover(path: strain.coverPath)
                        summary
                    }
                    .contentShape(.rect)
                }
                .overlay(alignment: .topLeading) {
                    StrainPhotoLink(sites: sites, strain: strain)
                }
                HStack(spacing: 0) {
                    if site != nil {
                        Button { creatingPlant = strain } label: {
                            PlantCardActionIcon(symbol: "sprout", tint: .green)
                        }
                        .accessibilityLabel(label("addPlant")).accessibilityValue(strain.name)
                        .help(label("addPlant"))
                    }
                    Spacer(minLength: 0)
                    Button { editing = strain } label: {
                        PlantCardActionIcon(symbol: "edit", tint: .purple)
                    }
                    .accessibilityLabel(label("editStrain")).accessibilityValue(strain.name)
                    .help(label("editStrain"))
                }
                .padding([.horizontal, .bottom], DashboardLayout.gap)
            }
            .connectedCard()
        }
    }

    private func selectionBar(_ ids: Set<String>, rows: [LocalStrain]) -> some View {
        let all = ids.count == rows.count
        let actions = HStack(spacing: 12) {
            BatchSelectionControls(count: ids.count, all: all, countLabel: "selectedStrains") {
                selection = all ? [] : Set(rows.map(\.id))
            } cancel: {
                selection = nil
            }
            Spacer(minLength: 0)
            Button {
                searching = false
                batch = StrainBatch(rows: rows.filter { ids.contains($0.id) })
            } label: {
                Label(label("editStrains"), webIcon: "edit")
            }.help(label("editStrains")).disabled(ids.isEmpty)
        }
        return ViewThatFits(in: .horizontal) {
            actions.fixedSize(horizontal: true, vertical: false)
            actions.labelStyle(.iconOnly)
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .disabled(busy)
    }

    private func refreshBatch(saved: Bool) {
        selection = nil
        self.saved = saved
        query.revision += 1
    }

    private func load(_ query: StrainQuery) async {
        busy = true
        do {
            if !query.search.isEmpty { try await Task.sleep(for: .milliseconds(220)) }
            let reply = try await sites.strains(page: query.page, search: query.search, sort: query.sort,
                                                includeCovers: select == nil)
            guard !Task.isCancelled else { return }
            if reply.error == nil, reply.data.isEmpty, query.page > 1 {
                self.query.page -= 1
                return
            }
            result = reply
        } catch {
            guard !Task.isCancelled else { return }
            result = nil
        }
        busy = false
    }
}

private struct StrainSummary: View {
    let strain: LocalStrain
    var linked = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            RecordName(name: strain.name, id: strain.id, arrow: linked)
            TraitBadges(traits: strain.traits)
            if linked, let lineage = strain.traits.lineage {
                Text(lineage).font(.caption).foregroundStyle(.secondary).lineLimit(2)
            }
            StrainMetrics(thc: strain.traits.thc, cbd: strain.traits.cbd, theoreticalYield: strain.traits.theoreticalYield)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct StrainPhotoLink: View {
    let sites: Sites
    let strain: LocalStrain

    var body: some View {
        NavigationLink {
            PhotoLibrary(sites: sites, mode: .files(.strain(strain.id), name: strain.name))
                .padding(16)
                .frame(maxWidth: 1120)
                .navigationTitle(label("strainPhotos"))
        } label: {
            Label(label("strainPhotos"), webIcon: "image")
                .labelStyle(.iconOnly)
                .frame(width: 38, height: 38)
                .background(CultivationBackground(panel: true), in: .rect(cornerRadius: 11))
                .frame(width: 44, height: 44)
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityValue(strain.name)
        .help(label("strainPhotos"))
        .padding(6)
    }
}

struct StrainDetails: View {
    let sites: Sites
    let id: String
    var site: Site?
    @State private var strain: LocalStrain?
    @State private var coverPath: String?
    @State private var coverError: String?
    @State private var error: String?
    @State private var editing = false
    @State private var creatingPlant = false
    @State private var revision = 0

    var body: some View {
        ScrollView {
            if let error {
                ContentUnavailableView {
                    Label(label(error), webIcon: "warning", size: 40)
                }
                Button(label("refresh")) { revision += 1 }
            } else if let strain {
                VStack(alignment: .leading, spacing: DashboardLayout.gap) {
                    VStack(spacing: 0) {
                        LocalRecordCover(path: coverPath)
                            .overlay(alignment: .bottomLeading) {
                                StrainPhotoLink(sites: sites, strain: strain)
                            }
                            .task(id: strain.id) { await loadCover() }
                        if let coverError {
                            Label(label(coverError), webIcon: "warning")
                                .font(.caption).foregroundStyle(.secondary)
                                .padding([.top, .horizontal], DashboardLayout.gap)
                        }
                        StrainSummary(strain: strain).padding(DashboardLayout.gap)
                    }
                    .connectedCard()
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 8) { actions(strain) }.fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 8) { actions(strain) }
                    }
                    .controlSize(.large)
                    section("lineage", strain.traits.lineage)
                    section("aroma", strain.traits.aroma)
                    section("reportedEffects", strain.traits.reportedEffects)
                    section("notes", strain.traits.notes)
                    if let source = strain.traits.sourceUrl, let url = URL(string: source),
                       let scheme = url.scheme?.lowercased(), ["https", "http"].contains(scheme),
                       url.host != nil, url.user == nil, url.password == nil {
                        Link(destination: url) {
                            Label(source, webIcon: "externalLink")
                        }
                    }
                }
                .padding(16)
                .textSelection(.enabled)
                .frame(maxWidth: 760)
            } else {
                ProgressView()
            }
        }
        .navigationTitle(label("strain"))
        .toolbar {
            Button { editing = true } label: {
                Label(label("editStrain"), webIcon: "edit")
            }.disabled(strain == nil).help(label("editStrain"))
        }
        .sheet(isPresented: $editing) {
            if let strain {
                StrainEditor(sites: sites, original: strain) { revision += 1 }
            }
        }
        .sheet(isPresented: $creatingPlant) {
            if let strain, let site {
                PlantEditor(sites: sites, site: site, strain: strain.name) {}
            }
        }
        .task(id: revision) {
            do {
                let reply = try await sites.strain(id: id)
                guard !Task.isCancelled else { return }
                strain = reply.data.first
                error = reply.error ?? (strain == nil ? "notFound" : nil)
            } catch {
                if !Task.isCancelled { self.error = "storageUnavailable" }
            }
        }
    }

    @ViewBuilder private func actions(_ strain: LocalStrain) -> some View {
        NavigationLink {
            if let site {
                PlantDashboard(sites: sites, site: site, strain: strain)
            } else {
                StrainSites(sites: sites, strain: strain)
            }
        } label: {
            Label(label("catalogViewPlants"), webIcon: "leaf")
        }
        .buttonStyle(.bordered)
        if site != nil {
            Button { creatingPlant = true } label: {
                Label(label("addPlant"), webIcon: "plus")
            }.buttonStyle(.borderedProminent)
        }
    }

    private func loadCover() async {
        do {
            let gallery = try await sites.files(for: .strain(id))
            guard !Task.isCancelled else { return }
            coverPath = gallery.data.first?.path
            coverError = gallery.error
        } catch {
            guard !Task.isCancelled else { return }
            coverPath = nil
            coverError = "storageUnavailable"
        }
    }

    @ViewBuilder private func section(_ key: String, _ value: String?) -> some View {
        if let value, !value.isEmpty {
            VStack(alignment: .leading, spacing: 5) {
                Text(label(key)).font(.headline).foregroundStyle(CultivationTint())
                Text(value)
            }
        }
    }
}

private struct StrainSites: View {
    let sites: Sites
    let strain: LocalStrain
    @State private var page = 1
    @State private var revision = 0
    @State private var result: SiteResult?
    @State private var error: String?

    var body: some View {
        VStack(spacing: DashboardLayout.gap) {
            ScrollView {
                if let error {
                    Label(label(error), webIcon: "warning")
                } else if let result {
                    if result.data.isEmpty {
                        ContentUnavailableView { Label(label("empty"), webIcon: "building", size: 40) }
                    }
                    DashboardGrid {
                        ForEach(result.data) { site in
                            LocalSiteLink(sites: sites, site: site, strain: strain)
                        }
                    }.buttonStyle(.plain)
                } else {
                    ProgressView(label("busy"))
                }
            }
            .id(page)
            LocalPager(page: $page, hasNext: result?.hasNext == true) { revision += 1 }
                .disabled(result == nil && error == nil)
        }
        .padding(16)
        .frame(maxWidth: DashboardLayout.maxWidth)
        .navigationTitle(label("connectedSitePicker"))
        .task(id: [page, revision]) {
            result = nil
            error = nil
            do {
                let response = try await sites.execute(page: page)
                guard !Task.isCancelled else { return }
                result = response
                error = response.error
            } catch {
                if !Task.isCancelled { self.error = "storageUnavailable" }
            }
        }
    }
}

private struct StrainEditor: View {
    let sites: Sites
    let original: LocalStrain?
    let batch: StrainBatch?
    let reload: (() -> Void)?
    let saved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name: String
    @State private var traits: StrainTraits
    @State private var triploid: Bool?
    @State private var f1: Bool?
    @State private var busy = false
    @State private var error: String?

    init(sites: Sites, original: LocalStrain? = nil, batch: StrainBatch? = nil, reload: (() -> Void)? = nil,
         saved: @escaping () -> Void) {
        self.sites = sites
        self.original = original
        self.batch = batch
        self.reload = reload
        self.saved = saved
        _name = State(initialValue: original?.name ?? "")
        _traits = State(initialValue: original?.traits ?? StrainTraits())
    }

    private var changes: StrainTraitChanges {
        StrainTraitChanges(traits: traits, isTriploid: triploid, isF1: f1)
    }

    private var canSave: Bool {
        guard !busy, error != "strainBatchConflict" else { return false }
        if let batch { return !changes.values(for: batch.rows).isEmpty }
        return !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        NavigationStack {
            Form {
                if let batch {
                    Section {
                        DisclosureGroup(label("selectedStrains") + " · " + batch.rows.count.formatted(.number.locale(appLocale))) {
                            ForEach(batch.rows) { row in
                                LabeledContent(row.name, value: "#" + row.id.prefix(8))
                            }
                        }
                        Text(label("strainBatchHint")).font(.callout).foregroundStyle(.secondary)
                    }
                }
                Section {
                    if batch == nil { TextField(label("strain"), text: $name) }
                    options("classification", $traits.classification, ["indica", "sativa", "hybrid"])
                    if batch == nil {
                        Toggle(label("trait_triploid"), isOn: $traits.isTriploid)
                        Toggle(label("trait_f1"), isOn: $traits.isF1)
                    } else {
                        flag("trait_triploid", $triploid)
                        flag("trait_f1", $f1)
                    }
                    options("seedType", $traits.seedType, ["feminized", "regular", "auto"])
                }
                Section {
                    field("thc", $traits.thc)
                    field("cbd", $traits.cbd)
                    field("theoreticalYield", $traits.theoreticalYield)
                        #if os(iOS)
                        .keyboardType(.decimalPad)
                        #endif
                }
                Section {
                    field("lineage", $traits.lineage, lines: 2)
                    field("aroma", $traits.aroma, lines: 3)
                    field("reportedEffects", $traits.reportedEffects, lines: 3)
                    field("sourceUrl", $traits.sourceUrl)
                        .autocorrectionDisabled()
                        #if os(iOS)
                        .textInputAutocapitalization(.never)
                        .keyboardType(.URL)
                        #endif
                    if batch == nil { field("notes", $traits.notes, lines: 6) }
                }
            }
            .formStyle(.grouped)
            .disabled(busy || error == "strainBatchConflict")
            .safeAreaInset(edge: .bottom) {
                if let error {
                    VStack(spacing: 8) {
                        Label(label(error), webIcon: "warning").foregroundStyle(.red)
                        if error == "strainBatchConflict", let reload {
                            Button { reload(); dismiss() } label: {
                                Label(label("refresh"), webIcon: "refresh")
                            }.buttonStyle(.bordered)
                        }
                    }
                    .padding(12)
                    .frame(maxWidth: .infinity)
                    .background(.regularMaterial)
                }
            }
            .navigationTitle(label(batch != nil ? "editStrains" : (original == nil ? "addStrain" : "editStrain")))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("cancel")) { dismiss() }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(label("save")) { save() }.disabled(!canSave)
                }
            }
        }
        .interactiveDismissDisabled(busy)
        #if os(macOS)
        .frame(minWidth: 450, idealWidth: 520, minHeight: 450, idealHeight: 680)
        #endif
    }

    private func options(_ key: String, _ selection: Binding<String?>, _ values: [String]) -> some View {
        Picker(label(key), selection: selection) {
            Text(label(batch == nil ? "unspecified" : "keepValue")).tag(String?.none)
            ForEach(values, id: \.self) { value in Text(label("trait_" + value)).tag(Optional(value)) }
            if batch != nil { Text(label("clearValue")).tag(Optional("")) }
        }
    }

    private func flag(_ key: String, _ selection: Binding<Bool?>) -> some View {
        Picker(label(key), selection: selection) {
            Text(label("keepValue")).tag(Bool?.none)
            Text(label("yes")).tag(Optional(true))
            Text(label("no")).tag(Optional(false))
        }
    }

    private func field(_ key: String, _ value: Binding<String?>, lines: Int = 1) -> some View {
        let binding = Binding(get: { value.wrappedValue ?? "" }, set: { value.wrappedValue = $0.isEmpty ? nil : $0 })
        return VStack(alignment: .leading, spacing: 4) {
            Text(label(key)).font(.caption).foregroundStyle(.secondary)
            TextField(batch == nil ? "" : label("keepValue"), text: binding, axis: lines > 1 ? .vertical : .horizontal)
                .accessibilityLabel(label(key))
                .lineLimit(1...lines)
        }
    }

    private func save() {
        guard canSave else { return }
        busy = true
        error = nil
        Task {
            defer { busy = false }
            do {
                let reply: Page<LocalStrain>
                if let batch {
                    reply = try await sites.batchStrains(batch.rows, changes: changes)
                } else {
                    reply = try await sites.saveStrain(original, name: name, traits: traits)
                }
                guard (200..<300).contains(reply.status), reply.error == nil else {
                    error = reply.error ?? "storageUnavailable"
                    return
                }
                saved()
                dismiss()
            } catch {
                self.error = "storageUnavailable"
            }
        }
    }
}
