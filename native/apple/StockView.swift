import SwiftUI

struct StockView: View {
    let stock: ConnectedStock
    let send: (StockAction, @escaping @MainActor () -> Void) -> Void
    @State private var selected: String?
    @State private var localItem: String?
    @State private var location: String?
    @State private var locationName = ""
    @State private var quantity = ""
    @State private var backupPassword = ""
    @State private var confirmation: StockAction?

    var body: some View {
        let reported = Set(stock.availability?.items.map(\.id) ?? [])
        let remaining = stock.sharedStock.filter { !reported.contains($0.id) }
        if !remaining.isEmpty {
            Section(label("sharedBalances")) {
                ForEach(remaining) { Text($0.name) }
            }
        }
        if let report = stock.availability {
            Section { StockAvailabilityView(report: report, readOnly: Set(stock.sharedStock.map(\.id))) }
        }
        if stock.enabled {
            Section {
                if let balances = stock.balances {
                    if balances.isEmpty {
                        StockEmpty(key: "emptyBalances")
                    } else {
                        composer(balances)
                    }
                    if stock.truncated { Text(label("stockLimit")).font(.footnote) }
                } else {
                    Button(label("loadStock")) { send(StockAction(kind: "load")) {} }
                }
            } header: {
                Text(label("serverStock"))
            }
            if stock.canCopy, let target = stock.balances?.first(where: { $0.id == selected }) {
                transfer(target)
            }
            if let plan = stock.transfer, plan.kind == "copyNewStock", plan.completed {
                Label(label("transferDone"), webIcon: "check")
            }
            if !stock.localItems.isEmpty { importSection }
        }
        if !stock.drafts.isEmpty {
            Section(label("pendingStock")) {
                ForEach(stock.drafts) { draft in
                    VStack(alignment: .leading, spacing: 6) {
                        if let name = draft.label, let kind = draft.kind, let amount = draft.quantity, let previous = draft.previous {
                            Text(name).font(.headline)
                            Text(label(kind == "issue" ? "stockOut" : "stockIn") + " · " + amount)
                            Text(label("stockPrevious") + " · " + previous).foregroundStyle(.secondary)
                        }
                        if let error = draft.error { Text(label(error)).foregroundStyle(.secondary) }
                        if draft.paused {
                            if let version = draft.version {
                                Button(label("retryStock")) {
                                    confirmation = StockAction(kind: "retry", id: draft.id, version: version, attempts: draft.attempts)
                                }
                            }
                            Button(label("discardStock"), role: .destructive) {
                                confirmation = StockAction(kind: "discard", id: draft.id, attempts: draft.attempts)
                            }
                        }
                    }
                    .buttonStyle(.borderless)
                }
            }
            .alert(label("pendingStock"), isPresented: Binding(
                get: { confirmation != nil }, set: { if !$0 { confirmation = nil } }
            ), presenting: confirmation) { action in
                Button(label("cancel"), role: .cancel) {}
                Button(label(action.kind == "retry" ? "retryStock" : "discardStock"),
                       role: action.kind == "discard" ? .destructive : nil) { send(action) {} }
            } message: { action in
                Text(label(action.kind == "retry" ? "retryStockWarning" : "discardStockWarning"))
            }
        }
    }

    private func transfer(_ target: ConnectedStock.Balance) -> some View {
        Section(label("stockTransferTitle")) {
            Text(label("stockTransferInfo")).font(.callout)
            Button {
                backupPassword = ""
                send(StockAction(kind: "copyToLocal", id: target.id, version: target.version)) {}
            } label: {
                Label(label("stockTransferPreview"), systemImage: "doc.text.magnifyingglass")
            }
            .buttonStyle(.bordered)
            if stock.canUpload {
                Text(label("stockUploadInfo")).font(.callout)
                Button {
                    backupPassword = ""
                    send(StockAction(kind: "copyToServer", id: target.id, version: target.version)) {}
                } label: {
                    Label(label("stockUploadPreview"), systemImage: "icloud.and.arrow.up")
                }
                .buttonStyle(.bordered)
            }
            if let plan = stock.transfer, plan.kind != "copyNewStock", plan.id == target.id {
                report(plan)
            }
        }
    }

    private var importSection: some View {
        let first = stock.importLocations.isEmpty
        let name = locationName.trimmingCharacters(in: .whitespacesAndNewlines)
        let ready = first ? !name.isEmpty : stock.importLocations.contains { $0.id == location }
        return Section(label("copyNewStock")) {
            Text(label(first ? "stockImportFirst" : "stockImportInfo")).font(.callout)
            if stock.importsTruncated { Text(label("stockImportLimit")).font(.footnote) }
            choice("stockImportSource", stock.localItems, $localItem)
            if first {
                TextField(label("stockImportLocation"), text: $locationName)
                    .onChange(of: locationName) { _, _ in backupPassword = "" }
            } else {
                choice("stockImportLocation", stock.importLocations, $location)
            }
            Button {
                backupPassword = ""
                send(StockAction(kind: "copyNewStock", id: localItem, locationId: first ? nil : location,
                                 locationName: first ? name : nil)) {}
            } label: {
                Label(label("stockUploadPreview"), systemImage: "icloud.and.arrow.up")
            }
            .buttonStyle(.bordered)
            .disabled(!ready || !stock.localItems.contains { $0.id == localItem })
            if let plan = stock.transfer, plan.kind == "copyNewStock", !plan.completed,
               plan.id == localItem, (first ? plan.locationName == name : plan.locationId == location) {
                report(plan)
            }
        }
    }

    private func choice(_ key: String, _ choices: [ConnectedStock.Choice], _ selection: Binding<String?>) -> some View {
        Picker(label(key), selection: selection) {
            Text("—").tag(String?.none)
            ForEach(choices) { row in Text(row.name).tag(Optional(row.id)) }
        }
        .onChange(of: selection.wrappedValue) { _, _ in backupPassword = "" }
    }

    @ViewBuilder private func report(_ plan: ConnectedStock.Transfer) -> some View {
        let creating = plan.kind == "copyNewStock"
        let upload = plan.kind == "copyToServer"
        if !creating { Text(label(plan.kind)).font(.headline) }
        if let projection = plan.projection {
            LabeledContent(label("balance"), value: projection)
        }
        LabeledContent(label("stockTransferIncoming"), value: String(plan.incoming))
        LabeledContent(label("stockTransferDuplicates"), value: String(plan.duplicates))
        if plan.completed {
            Label(label("transferDone"), webIcon: "check")
        } else if plan.conflict {
            Text(label(creating ? "stockImportConflict" : upload ? "stockUploadBlocked" : "stockTransferBlocked"))
        } else if let proof = plan.proof {
            if plan.createItem && !creating { Text(label("stockTransferNew")) }
            TransferConfirmation(password: $backupPassword) { secret in
                send(StockAction(kind: plan.kind, id: plan.id, version: plan.version,
                                 proof: proof, backupPassword: secret, locationId: plan.locationId, locationName: plan.locationName)) {}
            }
        } else {
            Text(label(upload ? "stockTransferMatched" : "stockTransferCurrent"))
        }
    }

    @ViewBuilder private func composer(_ balances: [ConnectedStock.Balance]) -> some View {
        let target = balances.first { $0.id == selected }
        Picker(label("stockTarget"), selection: $selected) {
            Text("—").tag(String?.none)
            ForEach(balances) { item in Text(item.label).tag(Optional(item.id)) }
        }
        .onChange(of: selected) { _, _ in
            quantity = ""
            backupPassword = ""
        }
        .onChange(of: stock.transfer?.proof) { _, _ in backupPassword = "" }
        if let target {
            Text(target.label).font(.callout)
            TextField(label("quantity"), text: $quantity)
                #if os(iOS)
                .keyboardType(.decimalPad)
                #endif
            HStack {
                ForEach(["issue", "receipt"], id: \.self) { kind in
                    Button(label(kind == "issue" ? "stockOut" : "stockIn")) {
                        send(StockAction(kind: kind, id: target.id, version: target.version, quantity: quantity)) {
                            quantity = ""
                            selected = nil
                        }
                    }
                }
            }
            .buttonStyle(.bordered)
            .disabled(quantity.isEmpty)
            Text(label("stockHint")).font(.footnote).foregroundStyle(.secondary)
        }
    }
}

private struct StockAvailabilityView: View {
    let report: ConnectedStock.Availability
    let readOnly: Set<String>
    @State private var search = ""
    @State private var depleted = false
    @State private var page = 1

    var body: some View {
        let term = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let rows = report.items.filter {
            (!depleted || $0.depleted) && (term.isEmpty || $0.title.localizedCaseInsensitiveContains(term)
                || $0.breakdown.localizedCaseInsensitiveContains(term))
        }
        let pages = max(1, (rows.count + 9) / 10)
        let current = min(page, pages)
        DisclosureGroup {
            Text(label("stockVisibleScope")).font(.footnote).foregroundStyle(.secondary)
            LabeledContent(label("stockVisibleItems"), value: report.items.count.formatted(.number.locale(appLocale)))
            LabeledContent(label("storagePlaces"), value: report.locationCount.formatted(.number.locale(appLocale)))
            Toggle(label("stockDepleted") + " · " + report.depletedCount.formatted(.number.locale(appLocale)), isOn: $depleted)
                .onChange(of: depleted) { _, _ in page = 1 }
            TextField(label("stockSearch"), text: $search)
                .onChange(of: search) { _, _ in page = 1 }
            if rows.isEmpty {
                StockEmpty(key: "catalogNoMatches")
            } else {
                Text(label("connectedMatches").replacing("{count}", with: rows.count.formatted(.number.locale(appLocale)))
                    .replacing("{page}", with: current.formatted(.number.locale(appLocale))).replacing("{pages}", with: pages.formatted(.number.locale(appLocale))))
                    .font(.caption.monospacedDigit())
                if pages > 1 {
                    HStack {
                        Button(label("previous")) { page = current - 1 }.disabled(current == 1)
                        Button(label("next")) { page = current + 1 }.disabled(current == pages)
                    }.buttonStyle(.bordered)
                }
                ForEach(rows.dropFirst((current - 1) * 10).prefix(10)) { row in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(row.title).font(.headline)
                        if readOnly.contains(row.id) {
                            Label(label("plantReadOnly"), systemImage: "lock").font(.caption)
                        }
                        Text(row.breakdown).font(.subheadline).foregroundStyle(.secondary)
                    }
                    .textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
        } label: {
            Label(label("stockReport"), webIcon: "chart")
        }
    }
}

struct StockEmpty: View {
    let key: String
    var icon = "inventory"

    var body: some View {
        ContentUnavailableView { Label(label(key), webIcon: icon, size: 36) }
            .connectedCard()
    }
}

private struct StockQuery: Equatable {
    var search = "" { didSet { page = 1 } }
    var lowOnly = false { didSet { page = 1 } }
    var page = 1
    var revision = 0
}

struct LocalStockView: View {
    let sites: Sites
    @State private var query: StockQuery
    @State private var result: Page<LocalStockItem>?
    @State private var busy = true
    @State private var creating = false
    @State private var recording: LocalStockItem?

    init(sites: Sites, lowOnly: Bool = false) {
        self.sites = sites
        _query = State(initialValue: StockQuery(lowOnly: lowOnly))
    }

    var body: some View {
        VStack(spacing: 12) {
            HStack(spacing: 8) {
                CatalogSearch(text: $query.search).help(label("stockSearch"))
                Toggle(isOn: $query.lowOnly) {
                    Label(label("lowStock"), webIcon: "warning")
                        .frame(minWidth: 40, minHeight: 40)
                        .background(query.lowOnly ? Color.orange.opacity(0.35) : Color.clear,
                                    in: .rect(cornerRadius: 11))
                }
                .toggleStyle(.button).help(label("lowStock"))
                WorkspaceButton(sites: sites, screen: "stockPeriods", title: "stockReport", symbol: "chart", refresh: reload)
            }
            .labelStyle(.iconOnly)
            .buttonStyle(ConnectedIconStyle())
            ScrollView {
                if busy {
                    ProgressView(label("busy"))
                } else if let result, result.error == nil {
                    if result.data.isEmpty {
                        StockEmpty(key: !query.search.isEmpty || query.lowOnly ? "catalogNoMatches" : "emptyStock")
                    } else {
                        DashboardGrid {
                            ForEach(result.data) { item in card(item) }
                        }
                    }
                } else {
                    ConnectedRetry(error: result?.error ?? "storageUnavailable", retry: reload)
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .id(query.page)
            LocalPager(page: $query.page, hasNext: result?.hasNext == true, refresh: reload).disabled(busy)
        }
        .padding(16)
        .frame(maxWidth: DashboardLayout.maxWidth)
        .frame(maxWidth: .infinity)
        .background(CultivationBackground())
        .navigationTitle(label("inventory"))
        .toolbar {
            WorkspaceButton(sites: sites, screen: "places", title: "storagePlaces", symbol: "box", refresh: reload)
            Button { creating = true } label: {
                Label(label("createItem"), webIcon: "plus")
            }.help(label("createItem")).disabled(busy)
        }
        .sheet(isPresented: $creating) {
            LocalStockEditor(sites: sites, item: nil) {
                creating = false
                query = StockQuery(revision: query.revision + 1)
            }
        }
        .sheet(item: $recording) { item in
            LocalStockEditor(sites: sites, item: item) {
                recording = nil
                reload()
            }
        }
        .task(id: query) { await load(query) }
    }

    private func card(_ item: LocalStockItem) -> some View {
        VStack(spacing: 12) {
            NavigationLink {
                LocalStockDetails(sites: sites, id: item.id)
            } label: {
                item.summary(linked: true)
            }
            .accessibilityElement(children: .combine)
            StockActions(sites: sites, item: item, compact: true, record: { recording = item }, reload: reload)
        }
        .buttonStyle(.plain)
        .padding(12)
        .connectedCard()
    }

    private func reload() { query.revision += 1 }

    private func load(_ query: StockQuery) async {
        busy = true
        do {
            if !query.search.isEmpty { try await Task.sleep(for: .milliseconds(220)) }
            let reply = try await sites.inventory(page: query.page, search: query.search, lowOnly: query.lowOnly)
            guard !Task.isCancelled else { return }
            if reply.error == nil && reply.data.isEmpty && query.page > 1 {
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

private extension LocalStockItem {
    func summary(linked: Bool) -> StockSummary {
        StockSummary(name: name, type: kind ?? "stockGeneral", amount: formatted(balance), warning: low,
                     place: place, minimum: minimum.map { formatted($0) }, linked: linked)
    }
}

private struct StockActions: View {
    let sites: Sites
    let item: LocalStockItem
    let compact: Bool
    let record, reload: () -> Void

    var body: some View {
        let movement = Button(action: record) {
            Label(label("serverStockMovement"), webIcon: "inventory")
                .padding(.horizontal, compact ? 0 : 12)
        }
        .accessibilityValue(item.name)
        .help(label("moveStock"))
        HStack(spacing: 8) {
            if compact {
                movement.labelStyle(.iconOnly)
            } else {
                movement
            }
            Spacer(minLength: 0)
            WorkspaceButton(sites: sites, screen: "stockPlaces", id: item.id, title: "stockByLocation",
                            symbol: "location", refresh: reload)
                .labelStyle(.iconOnly).accessibilityValue(item.name)
            WorkspaceButton(sites: sites, screen: "item", id: item.id, title: "serverEditItem",
                            symbol: "edit", refresh: reload)
                .labelStyle(.iconOnly).accessibilityValue(item.name)
        }
        .buttonStyle(ConnectedIconStyle())
    }
}

private struct LocalStockDetails: View {
    let sites: Sites
    let id: String
    private var item: LocalStockItem? { movements?.stockSnapshot?.item }
    @State private var recording = false
    @State private var movements: Page<LocalStockMovement>?
    @State private var page = 1
    @State private var revision = 0
    @State private var loading = true
    @State private var error: String?

    var body: some View {
        VStack(spacing: 12) {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 12) {
                    if let item {
                        VStack(spacing: 12) {
                            item.summary(linked: false)
                            StockActions(sites: sites, item: item, compact: false, record: { recording = true }, reload: reload)
                                .disabled(loading)
                        }
                        .padding(12).connectedCard()
                        Label(label("serverStockMovements"), webIcon: "journal")
                            .font(.headline).accessibilityAddTraits(.isHeader)
                    }
                    if loading {
                        ProgressView(label("busy"))
                    } else if let error {
                        ConnectedRetry(error: error, retry: reload)
                    } else if let item, let movements {
                        if movements.data.isEmpty {
                            StockEmpty(key: "emptyMovements", icon: "journal")
                        }
                        ForEach(movements.data) { row in
                            let incoming = row.delta > 0
                            let date = Date(timeIntervalSince1970: Double(row.createdAt) / 1000)
                            VStack(alignment: .leading, spacing: 6) {
                                HStack {
                                    Label {
                                        Text(label(incoming ? "stockIn" : "stockOut"))
                                    } icon: {
                                        WebIcon(incoming ? "plus" : "arrowUp")
                                            .foregroundStyle(incoming ? Color.green : .orange)
                                    }
                                    Spacer(minLength: 0)
                                    Text(item.formatted(row.delta, signed: true))
                                        .font(.headline.monospacedDigit())
                                }
                                .accessibilityElement(children: .combine)
                                Label(date.appFormatted(), webIcon: "clock", size: 14)
                                    .font(.caption.monospacedDigit()).foregroundStyle(Color.primary.opacity(0.76))
                            }
                            .padding(12).connectedCard()
                        }
                    }
                }
            }
            .id(page)
            LocalPager(page: $page, hasNext: movements?.hasNext == true, refresh: reload).disabled(loading)
        }
        .padding(16)
        .frame(maxWidth: 780)
        .frame(maxWidth: .infinity)
        .background(CultivationBackground())
        .navigationTitle(label("serverItem"))
        .sheet(isPresented: $recording) {
            if let item {
                LocalStockEditor(sites: sites, item: item) {
                    recording = false
                    page = 1
                    reload()
                }
            }
        }
        .task(id: "\(page)-\(revision)") { await load() }
    }

    private func reload() { revision += 1 }

    private func load() async {
        loading = true
        error = nil
        let requestedPage = page
        do {
            let reply = try await sites.movements(itemId: id, page: requestedPage)
            guard !Task.isCancelled, page == requestedPage else { return }
            guard reply.status == 200, let snapshot = reply.stockSnapshot, snapshot.item.id == id else {
                movements = nil
                error = reply.error ?? "storageUnavailable"
                loading = false
                return
            }
            guard snapshot.accepts(page: requestedPage, after: movements?.stockSnapshot) else {
                page = 1
                return
            }
            movements = reply
        } catch {
            guard !Task.isCancelled, page == requestedPage else { return }
            movements = nil
            self.error = "storageUnavailable"
        }
        loading = false
    }
}

private struct LocalStockEditor: View {
    let sites: Sites
    let item: LocalStockItem?
    @State private var name = ""
    @State private var unit = "piece"
    @State private var decimals = 0
    let saved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var kind = "receipt"
    @State private var quantity = ""
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                if let item {
                    Section {
                        LabeledContent(label("balance"), value: item.formatted(item.balance)).monospacedDigit()
                        Picker(label("movement"), selection: $kind) {
                            Label(label("stockIn"), webIcon: "plus").tag("receipt")
                            Label(label("stockOut"), webIcon: "arrowUp").tag("issue")
                        }.pickerStyle(.segmented)
                        let unit = item.unit == "piece" ? label("stockPiece") : LocalStockItem.unitSymbol(item.unit)
                        TextField(label("quantity") + " · " + unit, text: $quantity)
                            #if os(iOS)
                            .keyboardType(item.decimals == 0 ? .numberPad : .decimalPad)
                            #endif
                    } header: {
                        Text(item.name).textCase(nil)
                    }
                } else {
                    TextField(label("itemName"), text: $name)
                    Picker(label("unit"), selection: $unit) {
                        Text(label("stockPiece")).tag("piece")
                        ForEach(["g", "kg", "ml", "l", "m"], id: \.self) { Text(LocalStockItem.unitSymbol($0)) }
                    }
                    .onChange(of: unit) { _, value in decimals = value == "piece" ? 0 : 3 }
                    if unit != "piece" {
                        Picker(label("decimalPlaces"), selection: $decimals) {
                            ForEach(0...3, id: \.self) { Text(String($0)) }
                        }.pickerStyle(.segmented)
                    }
                }
                if let error { Label(label(error), webIcon: "warning").foregroundStyle(.red) }
            }
            .formStyle(.grouped)
            .navigationTitle(label(item == nil ? "createItem" : "serverStockMovement"))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("cancel"), role: .cancel) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(action: submit) {
                        Label(label(item == nil ? "createItem" : "moveStock"), webIcon: "check")
                    }
                    .labelStyle(.iconOnly)
                    .help(label(item == nil ? "createItem" : "moveStock"))
                    .disabled((item == nil ? name : quantity).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
        .onChange(of: name) { _, _ in error = nil }
        .onChange(of: kind) { _, _ in error = nil }
        .onChange(of: quantity) { _, _ in error = nil }
        .disabled(busy)
        .interactiveDismissDisabled(busy)
        #if os(macOS)
        .frame(minWidth: 420, idealWidth: 500, minHeight: 300, idealHeight: 380)
        #else
        .presentationDetents([.medium, .large])
        #endif
    }

    private func submit() {
        guard !busy else { return }
        busy = true
        Task {
            defer { busy = false }
            do {
                if let item {
                    let result = try await sites.recordMovement(itemId: item.id, kind: kind, quantity: quantity)
                    error = result.status == 201 ? nil : (result.error ?? "storageUnavailable")
                } else {
                    let result = try await sites.createItem(name: name, unit: unit, decimals: decimals)
                    error = result.status == 201 ? nil : (result.error ?? "storageUnavailable")
                }
                if error == nil { saved() }
            } catch {
                self.error = "storageUnavailable"
            }
        }
    }
}
