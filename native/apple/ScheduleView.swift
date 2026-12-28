import SwiftUI

struct ReminderCaption: View {
    let date: Date
    let stage: String?
    let stageName: String?

    var body: some View {
        TimelineView(.everyMinute) { _ in
            let days = LocalReminder.daysLate(for: date)
            let title = stageName ?? stage.map(label)
            let source = title.map { label("cycleReminder") + " · " + $0 } ?? label("manualReminder")
            let delay = days.map { $0 == 0 ? label("overdue") : label("daysLate").replacing("{days}", with: $0.formatted(.number.locale(appLocale))) }
            let details = [source, date.appFormatted(), delay]
                .compactMap { $0 }.joined(separator: " · ")
            Label(details, webIcon: days == nil ? "calendar" : "clock")
                .font(.subheadline)
                .foregroundStyle(days == nil ? Color.recordCaption : .red)
                .accessibilityLabel(details)
        }
    }
}

struct LocalScheduleView: View {
    let sites: Sites
    @Environment(ReminderAlerts.self) private var alerts
    var plant: Plant? = nil
    var site: Site? = nil
    var cycle = false
    var changed: () -> Void = {}
    @State private var stages: [LocalStage] = []
    @State private var stageOptions: [WorkspaceOption] = []
    @State private var currentStage: LocalStage?
    @State private var reminders: [LocalReminder] = []
    @State private var query = ScheduleQuery()
    @State private var hasNext = false
    @State private var busy = true
    @State private var editor: ScheduleDraft?
    @State private var error: String?
    @State private var counts: [Date: Int] = [:]
    @State private var countsHistory = false
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.locale) private var locale

    var body: some View {
        GeometryReader { bounds in
            if plant == nil && bounds.size.width >= 780 && !typeSize.isAccessibilitySize {
                HStack(alignment: .top, spacing: 16) {
                    ScrollView { calendarHeader }
                        .frame(width: min(460, bounds.size.width * 0.48))
                    Divider()
                    agenda(inlineCalendar: false)
                }
            } else {
                agenda(inlineCalendar: plant == nil)
            }
        }
        .onChange(of: alerts.navigation.repeatTap) {
            if plant == nil && site == nil { query.revealReminders(editing: editor != nil) }
        }
        .onReceive(NotificationCenter.default.publisher(for: .NSSystemTimeZoneDidChange)) { _ in query.reset() }
        .task(id: query) { await load(query) }
        .sheet(item: $editor) { draft in
            ScheduleEditor(sites: sites, draft: draft) {
                alerts.refresh(changed: draft.replacedReminderID)
                editor = nil
                reloadPlant()
            }
        }
    }

    private var calendarHeader: some View {
        VStack(alignment: .leading, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Label(label(site == nil ? "agenda" : "agendaSite"), webIcon: "calendar")
                    .font(.title2.bold())
                Label(site?.name ?? label("agendaAllSites"), webIcon: "building")
                    .font(.subheadline).foregroundStyle(.secondary)
            }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(.isHeader)
            if site == nil { notificationSettings }
            AgendaCalendar(query: $query, counts: countsHistory == query.history ? counts : [:])
        }
    }

    @ViewBuilder private var notificationSettings: some View {
        Toggle(label("localAlerts"), isOn: Binding(
            get: { alerts.enabled }, set: { alerts.setEnabled($0) }
        )).disabled(alerts.busy)
        if let message = alerts.message {
            Text(label(message)).font(.footnote).foregroundStyle(.secondary)
            if message == "localAlertsDenied" {
                #if os(iOS)
                Button(label("localAlertSettings")) {
                    if let url = URL(string: UIApplication.openNotificationSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                }
                #endif
            }
        }
    }

    private func reloadPlant() {
        changed()
        query.reset()
    }

    @ViewBuilder private func actions(for plant: Plant) -> some View {
        if cycle {
            WorkspaceButton(sites: sites, screen: "lifecycle", id: plant.id,
                            title: "stageActions", symbol: "arrow.triangle.branch", refresh: reloadPlant)
                .buttonStyle(.bordered)
        }
        Button {
            editor = ScheduleDraft(plantId: plant.id, currentStage: cycle ? currentStage : nil,
                                   stageOptions: stageOptions)
        } label: {
            Label(label(cycle ? "recordStage" : "addReminder"),
                  webIcon: cycle ? "refresh" : "plus")
        }
        .buttonStyle(.borderedProminent)
    }

    private func agenda(inlineCalendar: Bool) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            if let plant {
                ViewThatFits(in: .horizontal) {
                    HStack { actions(for: plant) }.fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .trailing) { actions(for: plant) }
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
                .disabled(busy || (cycle && currentStage == nil))
            }
            ScrollViewReader { reader in
                List {
                    if inlineCalendar {
                        calendarHeader.listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 12, trailing: 0))
                    }
                    if plant == nil {
                        HStack {
                            Text(label(query.countLabel)).font(.headline)
                            Spacer()
                            if let selected = query.selectedDay {
                                Button { query.filterByDay = false } label: {
                                    HStack {
                                        Text(selected, style: .date)
                                        Image(systemName: "xmark.circle.fill")
                                    }
                                }
                                .buttonStyle(.borderless)
                                .accessibilityLabel(label("clearFilters") + " · " + selected.appFormatted(date: .long, time: .omitted))
                            }
                        }
                        .id("agenda-details")
                        .listRowInsets(EdgeInsets(top: 8, leading: 0, bottom: 8, trailing: 0))
                    }
                    if let error {
                        Text(label(error)).foregroundStyle(.red)
                    } else if busy {
                        ProgressView()
                    } else if stages.isEmpty && reminders.isEmpty {
                        Text(label(emptyLabel))
                            .foregroundStyle(.secondary)
                    }
                    ForEach(stages) { stage in
                        VStack(alignment: .leading, spacing: 4) {
                            if query.page == 1, stage.id == stages.first?.id {
                                HStack(spacing: 5) {
                                    WebIcon("check").foregroundStyle(.green).accessibilityHidden(true)
                                    Text(label("currentStage"))
                                }.font(.caption.bold())
                            }
                            Text(stageCaption(stage.stageName ?? label(stage.stage), icon: stage.stageIcon)).font(.headline)
                            if let name = stage.actionName, !name.isEmpty {
                                Label(name, systemImage: "arrow.triangle.branch")
                                    .font(.callout).textSelection(.enabled)
                            }
                            if let grams = stage.harvestWeightGrams {
                                let weight = LocalStage.formattedWeight(grams, locale: locale)
                                Label(label("harvestWeightGrams") + " · " + weight, systemImage: "scalemass")
                                    .font(.callout).monospacedDigit().textSelection(.enabled)
                            }
                            Text(Date(timeIntervalSince1970: Double(stage.startedAt) / 1000).appFormatted())
                                .foregroundStyle(.secondary)
                            if let due = stage.stageDueAt {
                                Text(label("stageDue") + " · " + Date(timeIntervalSince1970: Double(due) / 1000).appFormatted())
                            }
                        }
                    }
                    ForEach(reminders) { reminder in
                        if query.history == reminder.isHistory {
                            agendaRow(reminder)
                        }
                    }
                }
                .listStyle(.plain)
                .onChange(of: query.page) {
                    if plant == nil && query.page > 1 { reader.scrollTo("agenda-details", anchor: .top) }
                }
            }
            LocalPager(page: $query.page, hasNext: hasNext) {
                query.revision += 1
                if plant == nil && !query.history && alerts.enabled { alerts.refresh() }
            }.disabled(busy)
        }
    }

    private var emptyLabel: String {
        if query.history { return "emptyAgendaHistory" }
        if cycle { return "emptyCycle" }
        return query.filterByDay ? "emptyDay" : "emptyReminders"
    }

    private func agendaRow(_ reminder: LocalReminder) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            if let activity = reminder.activityKey {
                Text(label(activity)).font(.headline)
                if !reminder.label.isEmpty {
                    Text(reminder.label).font(.callout).textSelection(.enabled)
                }
            } else {
                Text(reminder.label).font(.headline)
            }
            if let siteName = reminder.siteName {
                let plantName = reminder.plantName ?? reminder.strain ?? ""
                let context = site == nil ? "\(siteName) · " : ""
                Text("\(context)\(plantName) #\(reminder.plantId.prefix(8))")
                    .foregroundStyle(.secondary)
            }
            if reminder.isHistory {
                Text(reminder.date.appFormatted())
            } else {
                ReminderCaption(date: reminder.date, stage: reminder.reminderStage, stageName: reminder.reminderStageName)
            }
            if !reminder.isHistory && !query.history {
                HStack {
                    Button(label("edit")) {
                        editor = ScheduleDraft(plantId: reminder.plantId, reminder: reminder)
                    }
                    .accessibilityLabel(label("edit") + " · " + reminder.label)
                    Button(label("complete")) { complete(reminder) }
                        .accessibilityLabel(label("complete") + " · " + reminder.label)
                }
                .buttonStyle(.bordered).disabled(busy)
            }
        }
        .padding(.vertical, 4)
    }

    private func load(_ query: ScheduleQuery) async {
        busy = true
        error = nil
        hasNext = false
        do {
            if cycle, let plant {
                let result = try await sites.stages(plantId: plant.id, page: query.page)
                guard !Task.isCancelled else { return }
                stages = result.data
                stageOptions = result.stageOptions ?? []
                if query.page == 1 { currentStage = stages.first }
                hasNext = result.hasNext
                error = result.error
            } else {
                let result: Page<LocalReminder>
                if let plant {
                    result = try await sites.reminders(plantId: plant.id, page: query.page)
                } else {
                    let calendar = Calendar.current
                    let starts = query.dayStarts(calendar: calendar)
                    result = try await sites.agenda(day: query.selectedDay, page: query.page, calendar: calendar,
                                                    dayStarts: starts, history: query.history, siteId: site?.id)
                    guard !Task.isCancelled, self.query == query else { return }
                    countsHistory = query.history
                    counts = Dictionary(uniqueKeysWithValues: zip(starts.dropLast(), result.dayCounts ?? []))
                }
                guard !Task.isCancelled else { return }
                reminders = result.data
                hasNext = result.hasNext
                error = result.error
            }
        } catch {
            guard !Task.isCancelled else { return }
            counts = [:]
            reminders = []
            stages = []
            self.error = "storageUnavailable"
        }
        busy = false
    }

    private func complete(_ reminder: LocalReminder) {
        guard !busy, !query.history, !reminder.isHistory else { return }
        busy = true
        Task {
            do {
                error = try await sites.completeReminder(id: reminder.id).error
                if error == nil {
                    alerts.refresh(changed: reminder.id)
                    reloadPlant()
                }
            } catch {
                self.error = "storageUnavailable"
            }
            busy = false
        }
    }
}

extension Array where Element == WorkspaceOption {
    func stageTitle(_ value: String, includeIcon: Bool = false) -> String {
        first { $0.value == value }?.title(using: label, includeIcon: includeIcon) ?? label(value)
    }
}

struct StageFields: View {
    var currentStage: String?
    let options: [WorkspaceOption]
    @Binding var value: String
    @Binding var duration: String

    private var choices: [WorkspaceOption] {
        options.isEmpty ? localStageKeys.map { WorkspaceOption(value: $0, label: $0, name: "", icon: "") } : options
    }

    var body: some View {
        Picker(label("chooseStage"), selection: $value) {
            Text(label("chooseStage")).tag("")
            ForEach(choices.filter { $0.value != currentStage }, id: \.value) { option in
                Text(option.title(using: label)).tag(option.value)
            }
        }.pickerStyle(.menu)
            .onChange(of: value) { _, _ in duration = "" }
        if !value.isEmpty && value != "archived" {
            TextField(label("stageDays"), text: $duration).textFieldStyle(.roundedBorder)
            #if os(iOS)
                .keyboardType(.numberPad)
            #endif
            if let due = LocalStage.deadline(days: duration) {
                Text(label("stageDue") + " · " + due.appFormatted()).font(.callout)
            } else if !duration.isEmpty {
                Text(label("invalidStageDays")).foregroundStyle(.red)
            }
        }
    }
}

struct ReminderFields: View {
    @Binding var value: String
    @Binding var date: Date

    var body: some View {
        TextField(label("reminderName"), text: $value).textFieldStyle(.roundedBorder)
        DatePicker(label("dueDate"), selection: $date, displayedComponents: .date)
        DatePicker(label("dueTime"), selection: $date, displayedComponents: .hourAndMinute)
    }
}

private struct ScheduleEditor: View {
    let sites: Sites
    let draft: ScheduleDraft
    private var currentStage: String? { draft.currentStage?.stage }
    private var needsWeight: Bool { currentStage == "curing" && value == "maturation" }
    let saved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var value: String
    @State private var date: Date
    @State private var duration = ""
    @State private var weight = ""
    @State private var error: String?
    @State private var busy = false

    init(sites: Sites, draft: ScheduleDraft, saved: @escaping () -> Void) {
        self.sites = sites
        self.draft = draft
        self.saved = saved
        _value = State(initialValue: draft.reminder?.label ?? "")
        _date = State(initialValue: draft.reminder?.date ?? LocalReminder.suggestedDate())
    }

    var body: some View {
        #if os(macOS)
        form.frame(minWidth: 380)
        #else
        ScrollView { form }
            .scrollBounceBehavior(.basedOnSize)
            .scrollDismissesKeyboard(.interactively)
            .presentationDetents([.medium, .large])
        #endif
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 16) {
            let reminderTitle = draft.reminder == nil ? "addReminder" : "editReminder"
            Text(label(currentStage == nil ? reminderTitle : "recordStage")).font(.title2.bold())
            if let currentStage {
                StageFields(currentStage: currentStage, options: draft.stageOptions, value: $value, duration: $duration)
                    .onChange(of: value) {
                        weight = ""
                        error = nil
                    }
                if needsWeight {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(label("harvestWeightGrams") + " *")
                            .font(.subheadline.weight(.medium)).accessibilityHidden(true)
                        TextField(label("harvestWeightGrams"), text: $weight, prompt: Text(verbatim: ""))
                            .textFieldStyle(.roundedBorder)
                            .accessibilityHint(label("required"))
                            .onChange(of: weight) { error = nil }
                            #if os(iOS)
                            .keyboardType(.decimalPad)
                            #endif
                    }
                }
            } else {
                ReminderFields(value: $value, date: $date)
            }
            if let error { Text(label(error)).foregroundStyle(.red) }
            HStack {
                Button(label("cancel")) { dismiss() }.keyboardShortcut(.cancelAction)
                Spacer()
                Button(label("save"), action: save)
                    .keyboardShortcut(.defaultAction)
                    .disabled(value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                              (needsWeight && weight.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty))
            }
        }
        .disabled(busy)
        .interactiveDismissDisabled(busy)
        .padding(20)
    }

    private func save() {
        guard !busy else { return }
        if currentStage == nil && !LocalReminder.unambiguousMinute(date) {
            error = "invalidDueTime"
            return
        }
        busy = true
        Task {
            defer { busy = false }
            do {
                if currentStage != nil {
                    let due = LocalStage.deadline(days: duration)
                    if !duration.isEmpty && due == nil {
                        error = "invalidStageDays"
                        return
                    }
                    let name = due == nil ? nil : label("stageDue") + " · " + draft.stageOptions.stageTitle(value)
                    error = try await sites.recordStage(plantId: draft.plantId, stage: value,
                                                        deadline: due, reminderLabel: name,
                                                        harvestWeightGrams: needsWeight ? weight : nil).error
                } else if let reminder = draft.reminder {
                    error = try await sites.updateReminder(id: reminder.id, label: value, date: date).error
                } else {
                    error = try await sites.addReminder(plantId: draft.plantId, label: value, date: date).error
                }
                if error == nil { saved() }
            } catch {
                self.error = "storageUnavailable"
            }
        }
    }
}
