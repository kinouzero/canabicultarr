import SwiftUI
import ImageIO

struct LocalPager: View {
    @Binding var page: Int
    let hasNext: Bool
    let refresh: () -> Void

    var body: some View {
        HStack {
            if page > 1 || hasNext {
                Button { page -= 1 } label: {
                    Label(label("previous"), webIcon: "chevronLeft")
                }.disabled(page == 1).help(label("previous"))
                Text(page, format: .number).font(.headline).monospacedDigit()
                Button { page += 1 } label: {
                    Label(label("next"), webIcon: "chevronRight")
                }.disabled(!hasNext).help(label("next"))
            }
            Spacer()
            Button(action: refresh) {
                Label(label("refresh"), webIcon: "refresh")
            }.help(label("refresh"))
        }
        .buttonStyle(.bordered)
        .labelStyle(.iconOnly)
        .controlSize(.large)
    }
}

struct RecordBrowser: View {
    let sites: Sites
    let site: Site
    @State var plant: Plant
    let plantRemoved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var removedPlant: String?
    @State private var tab = "journal"
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var showingSummary = false
    @State private var editing = false
    @State private var revision = 0
    @State private var workspaceRevision = 0
    @State private var error: String?

    private var tabs: some View {
        Picker(label("plants"), selection: $tab) {
            ForEach(["journal", "filesTab", "cycle", "reminders"], id: \.self) { key in
                Text(label(key)).tag(key)
            }
        }
    }

    private func refreshWorkspace() {
        revision += 1
        workspaceRevision += 1
    }

    private var summary: some View {
        VStack(alignment: .leading, spacing: 8) {
            PlantSummary(sites: sites, plant: plant, site: site, showReminder: tab != "reminders",
                         refresh: refreshWorkspace)
            if let suggestion = plant.readingSuggestion {
                Divider()
                ReadingSuggestionButton(sites: sites, plantId: plant.id, suggestion: suggestion) {
                    revision += 1
                }
            }
        }
        .cultivationPanel()
    }

    var body: some View {
        GeometryReader { bounds in
            VStack(alignment: .leading, spacing: 12) {
                ViewThatFits(in: .vertical) {
                    if bounds.size.height >= 500 && !typeSize.isAccessibilitySize {
                        summary.fixedSize(horizontal: false, vertical: true)
                    }
                    Button { showingSummary = true } label: {
                        Label(plant.name ?? plant.strain, webIcon: "info")
                            .font(.headline).lineLimit(1)
                    }
                }
                .layoutPriority(1)
                if let error { Text(label(error)).foregroundStyle(.red) }
                if bounds.size.width < 420 || typeSize.isAccessibilitySize {
                    tabs.pickerStyle(.menu)
                } else {
                    tabs.pickerStyle(.segmented)
                }
                Group {
                    if tab == "cycle" || tab == "reminders" {
                        LocalScheduleView(sites: sites, plant: plant, cycle: tab == "cycle", changed: { revision += 1 })
                    } else if tab == "filesTab" {
                        PhotoLibrary(sites: sites, mode: .files(.plant(plant.id), name: plant.name ?? plant.strain))
                    } else {
                        RecordList(sites: sites, plant: plant) { revision += 1 }
                    }
                }
                .id("\(tab)-\(workspaceRevision)")
                .frame(minHeight: min(174, bounds.size.height / 3))
            }
        }
        .padding(16)
        .frame(maxWidth: 760)
        .navigationTitle(label("plants"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .toolbar {
            WorkspaceButton(sites: sites, screen: "plant", id: plant.id, removedPlant: $removedPlant) {
                if let id = removedPlant {
                    removedPlant = nil
                    plantRemoved()
                    if id == plant.id {
                        dismiss()
                        return
                    }
                }
                refreshWorkspace()
            }
            NavigationLink {
                StrainDetails(sites: sites, id: plant.strainId, site: site)
            } label: {
                Label(label("strain"), webIcon: "strain")
            }.help(plant.strain)
            Button { editing = true } label: {
                Label(label("editPlant"), webIcon: "edit")
            }
            .help(label("editPlant"))
        }
        .sheet(isPresented: $showingSummary) {
            ScrollView {
                VStack(alignment: .trailing) {
                    Button(label("back")) { showingSummary = false }
                    summary
                }.padding(16)
            }
            #if os(macOS)
            .frame(width: 440, height: 300)
            #endif
        }
        .sheet(isPresented: $editing) {
            PlantEditor(sites: sites, site: site, plant: plant) { revision += 1 }
        }
        .task(id: revision) {
            do {
                let current = try await sites.plant(id: plant.id)
                guard !Task.isCancelled else { return }
                if let replacement = current.data.first { plant = replacement }
                error = current.error
            } catch {
                if !Task.isCancelled { self.error = "storageUnavailable" }
            }
        }
    }
}

private struct RecordList: View {
    let sites: Sites
    let plant: Plant
    let changed: () -> Void
    @State private var result: Page<Entry>?
    @State private var editing: EntryCareDraft?
    @State private var review: Entry?
    @State private var page = 1
    @State private var busy = true
    @State private var error: String?
    @State private var refresh = UUID()

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                LocalPager(page: $page, hasNext: result?.hasNext ?? false) { refresh = UUID() }
                    .disabled(busy)
                    .layoutPriority(1)
                Button {
                    if let result { editing = EntryCareDraft(result) }
                } label: {
                    ViewThatFits(in: .horizontal) {
                        Label(label("addEntry"), webIcon: "plus").fixedSize()
                        WebIcon("plus")
                    }
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .accessibilityLabel(label("addEntry"))
                .help(label("addEntry"))
                .disabled(busy || result == nil || error != nil)
            }
            ScrollView {
                if let error {
                    Text(label(error)).foregroundStyle(.red)
                } else if busy {
                    ProgressView().accessibilityLabel(label("busy"))
                } else if let result, result.data.isEmpty {
                    Label(label("emptyJournal"), webIcon: "journal")
                        .font(.subheadline)
                        .foregroundStyle(Color.recordCaption)
                        .padding(12).connectedCard()
                } else if let result {
                    records(result.data)
                }
            }
            .id(page)
        }
        .sheet(item: $review, onDismiss: { refresh = UUID() }) { entry in
            WorkspaceSheet(source: .local(sites), screen: "entryReview", id: entry.id)
        }
        .sheet(item: $editing) { draft in
            RecordEditor(sites: sites, plant: plant, draft: draft) {
                editing = nil
                busy = true
                page = 1
                refresh = UUID()
                changed()
            }
        }
        .task(id: "\(page)-\(refresh)") {
            busy = true
            error = nil
            result = nil
            do {
                let result = try await sites.entries(plantId: plant.id, page: page)
                guard !Task.isCancelled else { return }
                self.result = result
                error = result.error
            } catch {
                guard !Task.isCancelled else { return }
                self.error = "storageUnavailable"
            }
            busy = false
        }
    }

    private func records(_ entries: [Entry]) -> some View {
        let calendar = Calendar.autoupdatingCurrent
        let days = Dictionary(grouping: entries) { calendar.startOfDay(for: $0.date) }
        return LazyVStack(alignment: .leading, spacing: 8) {
            ForEach(days.keys.sorted(by: >), id: \.self) { day in
                Label(day.appFormatted(date: .complete, time: .omitted), webIcon: "calendar", size: 15)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(CultivationTint())
                    .padding(.top, 4)
                    .accessibilityAddTraits(.isHeader)
                ForEach(days[day] ?? []) { entry in
                    Button { review = entry } label: {
                        JournalEvent(entry: entry)
                    }
                    .buttonStyle(.plain)
                    .help(label("plantHistory"))
                }
            }
        }
    }
}

private struct JournalEvent: View {
    let entry: Entry

    var body: some View {
        let text = entry.journalText ?? entry.note
        let files = entry.attachmentCount ?? (entry.documentId == nil ? 0 : 1)
        HStack(alignment: .top, spacing: 10) {
            WebIcon(entry.journalIcon ?? "journal", size: 17)
                .foregroundStyle(CultivationTint())
                .frame(width: 32, height: 32)
                .background(CultivationTint().opacity(0.12), in: Circle())
            VStack(alignment: .leading, spacing: 5) {
                heading
                if !text.isEmpty {
                    Text(text).font(.subheadline)
                        .foregroundStyle(Color.recordCaption)
                        .textSelection(.enabled)
                }
                if entry.corrected == true || files > 0 {
                    ConnectedTagLayout {
                        if entry.corrected == true {
                            ConnectedTag(title: label("serverHistoryCorrected"), symbol: "edit")
                        }
                        if files > 0 {
                            Label(files.formatted(.number.locale(appLocale)), systemImage: "paperclip")
                                .font(.caption.weight(.medium))
                                .accessibilityLabel(label("filesTab"))
                                .accessibilityValue(files.formatted(.number.locale(appLocale)))
                        }
                    }
                }
                if let path = entry.photoPath {
                    LocalPhoto(path: path, pixelLimit: 160)
                        .frame(width: 52, height: 44)
                        .clipShape(.rect(cornerRadius: 8))
                } else if entry.documentId != nil {
                    Label(label("missingFile"), webIcon: "warning", size: 14)
                        .font(.caption).foregroundStyle(Color.recordCaption)
                }
            }
        }
        .padding(10)
        .connectedCard()
    }

    private var heading: some View {
        let title = Text(entry.journalTitleKey.map(label) ?? entry.action?.summary ?? label("plantEvent_commented"))
            .font(.subheadline.weight(.semibold))
        let time = Label(entry.date.appFormatted(date: .omitted), webIcon: "clock", size: 13)
            .font(.caption.monospacedDigit())
            .foregroundStyle(Color.recordCaption)
        return HStack(spacing: 6) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 6) { title.fixedSize(); Spacer(minLength: 0); time.fixedSize() }
                VStack(alignment: .leading, spacing: 3) { title; time }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            WebIcon("chevronRight", size: 14).foregroundStyle(CultivationTint())
        }
    }
}

struct LocalPhoto: View {
    let path: String?
    var pixelLimit = 1024
    var onReady: ((Bool) -> Void)?
    @State private var image: CGImage?
    @State private var missing = false

    static func thumbnail(path: String, pixelLimit: Int) async -> CGImage? {
        let url = URL(fileURLWithPath: path)
        return await Task.detached(priority: .utility) { [pixelLimit] () -> CGImage? in
            guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: pixelLimit,
                kCGImageSourceShouldCacheImmediately: true
            ]
            return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        }.value
    }

    var body: some View {
        Group {
            if let image {
                Image(image, scale: 1, label: Text(label("photo")))
                    .resizable().scaledToFit()
            } else if missing || path == nil {
                ViewThatFits(in: .vertical) {
                    VStack(spacing: 6) {
                        WebIcon("image")
                        Text(label("missingFile")).font(.caption).multilineTextAlignment(.center)
                    }
                    .padding(8)
                    WebIcon("warning")
                }
                .foregroundStyle(Color.primary.opacity(0.76))
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(label("missingFile"))
            } else {
                ProgressView().accessibilityLabel(label("busy"))
            }
        }
        .task(id: path) {
            image = nil
            missing = false
            onReady?(false)
            guard let path else { return }
            let thumbnail = await Self.thumbnail(path: path, pixelLimit: pixelLimit)
            guard !Task.isCancelled else { return }
            image = thumbnail
            missing = thumbnail == nil
            onReady?(image != nil)
        }
    }
}

struct RecordEditor: View {
    let sites: Sites
    let plant: Plant
    @State var draft: EntryCareDraft
    let saved: () -> Void
    private var kind: String { draft.kind }
    @Environment(\.dismiss) private var dismiss
    @State private var value = ""
    @State private var error: String?
    @State private var files = EntryFiles()
    @State private var job: Task<Void, Never>?
    @State private var saving = false

    var body: some View {
        ScrollView {
            fields
        }
        .frame(minWidth: 300, idealWidth: 420, idealHeight: 480)
        .interactiveDismissDisabled(saving)
        .onDisappear { job?.cancel() }
    }

    private var fields: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(label("addEntry"), systemImage: "text.badge.plus").font(.title2.bold())
            careFields.disabled(job != nil)
            TextField(label("note"), text: $value, axis: .vertical).lineLimit(3...6)
                .disabled(job != nil)
            EntryFilePicker(files: $files, job: $job, error: $error)
            if let error { Text(label(error)).foregroundStyle(.red) }
            HStack {
                if job != nil { ProgressView() }
                Spacer()
                Button(label("cancel")) { job?.cancel(); dismiss() }
                    .disabled(saving)
                Button(label("save")) { save() }
                    .buttonStyle(.borderedProminent)
                    .disabled(job != nil || !canSave)
            }
        }
        .textFieldStyle(.roundedBorder)
        .padding(20)
    }

    private var canSave: Bool {
        guard draft.choices.contains(kind) else { return false }
        let input = kind == "localNote" ? value : draft.fields.detail
        return !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            draft.fields.supplies.allSatisfy { !$0.quantity.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    }

    @ViewBuilder private var careFields: some View {
        let choices = draft.choices
        if choices.count == 1 && kind == "localNote" {
            Label(label("localNote"), systemImage: "note.text")
        } else {
            Picker(label("localAction"), selection: $draft.kind) {
                if !choices.contains(kind) { Text(label(kind)).tag(kind).disabled(true) }
                ForEach(choices, id: \.self) { key in
                    Text(label(key)).tag(key)
                }
            }
            if !choices.contains(kind) { Text(label("careUnavailable")).foregroundStyle(.red) }
        }
        WateringHint(key: draft.wateringHint)
        if kind != "localNote" {
            if let warning = draft.warning {
                Label(label(warning), webIcon: "warning")
                    .font(.callout).fixedSize(horizontal: false, vertical: true)
            }
            if kind == "maintenance" {
                TextField(label("careType"), text: $draft.fields.detail)
            } else {
                amountField("waterLiters", value: $draft.fields.detail)
            }
            if kind != "wateringPlain" && !draft.items.isEmpty {
                supplyFields.id(kind)
            }
        }
    }

    private func amountField(_ key: String, value: Binding<String>, showTitle: Bool = true) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            if showTitle { Text(label(key)).font(.subheadline.weight(.medium)).accessibilityHidden(true) }
            TextField(label(key), text: value, prompt: Text(verbatim: ""))
                #if os(iOS)
                .keyboardType(.decimalPad)
                #endif
        }
    }

    @ViewBuilder private var supplyFields: some View {
        let items = draft.items
        let supplies = draft.fields.supplies
        let available = items.filter { item in !supplies.contains { $0.id == item.id } }
        ForEach($draft.fields.supplies) { $line in
            VStack(alignment: .leading, spacing: 6) {
                Text(items.first { $0.id == line.id }?.name ?? label("careUnavailable")).bold()
                if kind == "wateringWithFertilizer" {
                    Toggle(label("careDose"), isOn: $line.perLiter)
                }
                amountField(line.perLiter ? "careDose" : "careQuantity", value: $line.quantity, showTitle: !line.perLiter)
                if line.perLiter, let liters = amount(draft.fields.detail), let dose = amount(line.quantity) {
                    Text(label("careQuantity") + " · " + (liters * dose).formatted(.number.locale(appLocale))).font(.caption)
                }
                Button(label("careRemove"), role: .destructive) {
                    let id = line.id
                    draft.fields.supplies.removeAll { $0.id == id }
                }
            }
        }
        if supplies.count < 20 && !available.isEmpty {
            Menu(label("careAdd")) {
                ForEach(available) { choice in
                    Button(choice.name) {
                        draft.fields.supplies.append(CareSupply(id: choice.id, perLiter: kind == "wateringWithFertilizer"))
                    }
                }
            }
        }
        if draft.moreItems { Text(label("careItemLimit")).font(.caption) }
    }

    private func amount(_ text: String) -> Decimal? {
        let input = text.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: ",", with: ".")
        guard input.range(of: #"^[0-9]{1,9}(\.[0-9]{1,3})?$"#, options: .regularExpression) != nil,
              let value = Decimal(string: input, locale: Locale(identifier: "en_US_POSIX")),
              value > 0, value <= 1_000_000 else { return nil }
        return value
    }

    private func save() {
        guard canSave, job == nil else { return }
        saving = true
        job = Task {
            defer {
                saving = false
                job = nil
            }
            do {
                let care = ["requestId": draft.id.uuidString.lowercased(), "kind": kind,
                            "title": label(kind), "detail": draft.fields.detail]
                error = try await sites.addEntry(plantId: plant.id, note: value, files: files,
                                                 care: kind == "localNote" ? nil : care, supplies: draft.fields.supplies).error
                if error == "invalidMedia" && !files.items.isEmpty { error = "entryFilesInvalid" }
                if error == nil { saved() }
            } catch {
                self.error = "storageUnavailable"
            }
        }
    }
}

private extension Entry.Action {
    var summary: String {
        let key = "plantEvent_" + kind
        let title = name ?? (label(key) == key ? kind : label(key))
        let volume = liters.flatMap { Decimal(string: $0) }.map { $0.formatted(.number.locale(appLocale)) + " L" }
        let fertilizer = withFertilizer.map { label($0 ? "plantWithFertilizer" : "plantWithoutFertilizer") }
        let weight = weightGrams.flatMap { Decimal(string: $0) }.map { $0.formatted(.number.locale(appLocale)) + " g" }
        return [title, maintenance, volume, fertilizer, weight].compactMap { $0 }.joined(separator: " · ")
    }
}
