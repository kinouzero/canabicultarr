import SwiftUI

enum PlantBatchKind: String, CaseIterable {
    case move = "movePlants"
    case stage = "recordStage"
    case reminder = "addReminder"

    var symbol: String {
        switch self {
        case .move: "location"
        case .stage: "refresh"
        case .reminder: "bell"
        }
    }
}

struct PlantBatchDraft: Identifiable {
    let id = UUID()
    let kind: PlantBatchKind
    let plants: [Plant]
    let stageOptions: [WorkspaceOption]
}

struct BatchCareDraft: Identifiable {
    let kind: BatchCareKind
    let plantIds: [String]
    var id: String { kind.rawValue }
}

private extension BatchCareKind {
    var symbol: String {
        switch self {
        case .wateringPlain: "water"
        case .wateringWithFertilizer: "ph"
        case .maintenance: "scissors"
        }
    }
}

struct BatchSelectionControls: View {
    let count: Int
    let all: Bool
    let countLabel: String
    let togglePage, cancel: () -> Void

    var body: some View {
        HStack {
            Button(action: togglePage) {
                Label(label("selectPage"), systemImage: all ? "checkmark.square.fill" : "square")
            }
            .help(label("selectPage"))
            .accessibilityAddTraits(all ? .isSelected : [])
            Text(count, format: .number).font(.headline).monospacedDigit()
                .accessibilityLabel(label(countLabel))
                .accessibilityValue(count.formatted(.number.locale(appLocale)))
            Button(action: cancel) {
                Label(label("cancelSelection"), webIcon: "close")
            }.labelStyle(.iconOnly).help(label("cancelSelection"))
        }
    }
}

struct PlantBatchBar: View {
    let plants: [Plant]
    let all: Bool
    let togglePage, cancel: () -> Void
    let choose: (PlantBatchKind) -> Void
    let chooseCare: (BatchCareKind) -> Void

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                selection
                actions
            }.fixedSize(horizontal: true, vertical: false)
            VStack(spacing: 8) {
                selection
                actions.labelStyle(.iconOnly)
            }
        }
        .buttonStyle(.bordered)
        .controlSize(.large)
        .padding(10)
        .frame(maxWidth: .infinity)
        .background(.regularMaterial)
    }

    private var selection: some View {
        BatchSelectionControls(count: plants.count, all: all, countLabel: "selectedPlants", togglePage: togglePage, cancel: cancel)
    }

    private var actions: some View {
        let care = BatchCareKind.shared(by: plants)
        return HStack {
            if care.count == 1, let kind = care.first {
                Button { chooseCare(kind) } label: {
                    Label(label(kind.rawValue), webIcon: kind.symbol)
                }
                .help(label(kind.rawValue))
            } else if !care.isEmpty {
                Menu {
                    ForEach(care, id: \.self) { kind in
                        Button { chooseCare(kind) } label: {
                            Label(label(kind.rawValue), webIcon: kind.symbol).labelStyle(.titleAndIcon)
                        }
                    }
                } label: {
                    Label(label("careAction"), webIcon: "water")
                }
                .help(label("careAction"))
            }
            ForEach(PlantBatchKind.allCases, id: \.self) { kind in
                Button { choose(kind) } label: {
                    Label(label(kind.rawValue), webIcon: kind.symbol)
                }
                .help(label(kind.rawValue))
            }
        }.disabled(plants.isEmpty)
    }
}

struct PlantBatchEditor: View {
    let sites: Sites
    let site: Site
    let draft: PlantBatchDraft
    let saved: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(ReminderAlerts.self) private var alerts
    @State private var room = ""
    @State private var zone = ""
    @State private var value = ""
    @State private var duration = ""
    @State private var date = LocalReminder.suggestedDate()
    @State private var confirming = false
    @State private var busy = false
    @State private var error: String?

    private var validation: String? {
        switch draft.kind {
        case .move:
            if room.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
                !zone.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "invalidLocation" }
        case .stage:
            if !duration.isEmpty && LocalStage.deadline(days: duration) == nil { return "invalidStageDays" }
        case .reminder:
            if !LocalReminder.unambiguousMinute(date) { return "invalidDueTime" }
        }
        return nil
    }

    private var summary: String {
        switch draft.kind {
        case .move:
            return [site.name, room, zone].map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                .filter { !$0.isEmpty }.joined(separator: " › ")
        case .stage:
            return draft.stageOptions.stageTitle(value, includeIcon: true) +
                (LocalStage.deadline(days: duration).map { " · " + $0.appFormatted() } ?? "")
        case .reminder:
            return value + " · " + date.appFormatted()
        }
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Label(site.name, webIcon: "building")
                    DisclosureGroup(label("selectedPlants") + " · " + draft.plants.count.formatted(.number.locale(appLocale))) {
                        ForEach(draft.plants) { plant in
                            LabeledContent(plant.name ?? plant.strain, value: "#" + plant.id.prefix(8))
                        }
                    }
                }
                Section {
                    switch draft.kind {
                    case .move:
                        TextField(label("room"), text: $room)
                        TextField(label("zone"), text: $zone)
                        Text(label("toSite")).font(.callout).foregroundStyle(.secondary)
                    case .stage:
                        StageFields(options: draft.stageOptions, value: $value, duration: $duration)
                        Text(label("batchStageHint")).font(.callout).foregroundStyle(.secondary)
                    case .reminder:
                        ReminderFields(value: $value, date: $date)
                    }
                    if let validation, draft.kind != .stage { Text(label(validation)).foregroundStyle(.red) }
                    if let error { Text(label(error)).foregroundStyle(.red) }
                }
            }
            .formStyle(.grouped)
            .disabled(busy)
            .navigationTitle(label(draft.kind.rawValue))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(label("cancel")) { dismiss() }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(label("save")) { confirming = true }
                        .disabled(busy || draft.plants.isEmpty || validation != nil ||
                                  (draft.kind != .move && value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty))
                }
            }
            .alert(label("batchConfirm"), isPresented: $confirming) {
                Button(label("cancel"), role: .cancel) {}
                Button(label("save")) { Task { await save() } }
            } message: {
                Text(label("selectedPlants") + " · " + draft.plants.count.formatted(.number.locale(appLocale)) +
                     "\n" + label(draft.kind.rawValue) + " · " + summary)
            }
        }
        .interactiveDismissDisabled(busy)
        #if os(macOS)
        .frame(minWidth: 430, minHeight: 420)
        #endif
    }

    private func save() async {
        guard !busy, validation == nil else { return }
        busy = true
        defer { busy = false }
        let action: PlantBatchAction
        switch draft.kind {
        case .move: action = .move(room: room, zone: zone)
        case .stage:
            let due = LocalStage.deadline(days: duration)
            let name = due == nil ? nil : label("stageDue") + " · " + draft.stageOptions.stageTitle(value)
            action = .stage(value, deadline: due, reminderLabel: name)
        case .reminder: action = .reminder(label: value, date: date)
        }
        do {
            let result = try await sites.batchPlants(siteId: site.id, plantIds: draft.plants.map(\.id), action: action)
            guard result.status == 200, result.error == nil else {
                error = result.error ?? "batchChanged"
                return
            }
            if draft.kind != .move { alerts.refresh() }
            saved()
            dismiss()
        } catch {
            self.error = "storageUnavailable"
        }
    }
}
