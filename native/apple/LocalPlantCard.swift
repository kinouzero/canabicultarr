import SwiftUI

struct LocalPlantCard: View {
    let sites: Sites
    let site: Site
    let plant: Plant
    let showChannels: Bool
    var linkedStrain = true
    let selected: Bool?
    let toggle, refresh: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            NavigationLink {
                RecordBrowser(sites: sites, site: site, plant: plant, plantRemoved: refresh)
            } label: {
                VStack(spacing: 12) {
                    LocalRecordCover(path: plant.coverPath)
                    RecordName(name: plant.name ?? plant.strain, id: plant.id)
                        .padding(.horizontal, 12)
                }
                .contentShape(.rect)
                .accessibilityElement(children: .combine)
            }
            .overlay(alignment: .topLeading) {
                if let selected {
                    Button(action: toggle) {
                        CardSelectionIcon(selected: selected)
                    }
                    .accessibilityLabel((plant.name ?? plant.strain) + " #" + plant.id.prefix(8))
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }

            VStack(alignment: .leading, spacing: 10) {
                ConnectedTagLayout {
                    if linkedStrain {
                        NavigationLink {
                            StrainDetails(sites: sites, id: plant.strainId, site: site)
                        } label: {
                            ConnectedTag(title: plant.strain, symbol: "strain")
                        }
                    }
                    ForEach(plant.traits.badges, id: \.self) { ConnectedTrait(key: "trait_" + $0) }
                }
                ConnectedLocationTrail(path: [site.name, plant.room, plant.zone].compactMap { $0 }.joined(separator: " › "))
                    .font(.caption).foregroundStyle(.secondary)
                ConnectedStageProgress(plant: plant)
                ConnectedCardDates(plant: plant)
                WateringHint(key: plant.wateringHint)
                if let next = plant.nextReminder, let due = plant.nextDueAt {
                    Label(next, webIcon: "bell", size: 14)
                        .font(.caption.weight(.medium))
                    if due != plant.stageDueAt || plant.nextReminderStage == nil {
                        ReminderCaption(date: Date(timeIntervalSince1970: Double(due) / 1000),
                                        stage: plant.nextReminderStage, stageName: plant.nextReminderStageName)
                    }
                }
                if let suggestion = plant.readingSuggestion {
                    ReadingSuggestionButton(sites: sites, plantId: plant.id, suggestion: suggestion, refresh: refresh)
                        .disabled(selected != nil)
                }
                if selected == nil {
                    LocalPlantActions(sites: sites, site: site, plant: plant, refresh: refresh)
                }
                if showChannels {
                    LocalPlantChannels(sites: sites, plantId: plant.id)
                }
            }
            .padding(.horizontal, 12).padding(.bottom, 12)
        }
        .buttonStyle(.plain)
        .connectedCard()
        .selectedCardBorder(selected == true)
    }
}

struct CardSelectionIcon: View {
    let selected: Bool

    var body: some View {
        Image(systemName: selected ? "checkmark.circle.fill" : "circle")
            .font(.title2).foregroundStyle(CultivationTint())
            .frame(width: 36, height: 36)
            .background(CultivationBackground(panel: true), in: .circle)
            .padding(4).contentShape(.rect)
            .padding(4)
    }
}

extension View {
    func selectedCardBorder(_ selected: Bool) -> some View {
        overlay {
            if selected {
                RoundedRectangle(cornerRadius: 16).strokeBorder(CultivationTint(), lineWidth: 2)
                    .allowsHitTesting(false)
            }
        }
    }
}

struct LocalRecordCover: View {
    let path: String?
    @State private var image: CGImage?

    var body: some View {
        DashboardPhoto {
            if let image { CoverImage(image: image) }
            else { ConnectedCover(thumbnail: nil) }
        }
        .task(id: path) {
            image = nil
            guard let path else { return }
            let preview = await LocalPhoto.thumbnail(path: path, pixelLimit: 768)
            if !Task.isCancelled { image = preview }
        }
    }
}

private struct LocalPlantActions: View {
    let sites: Sites
    let site: Site
    let plant: Plant
    let refresh: () -> Void
    @State private var editing = false
    @State private var entry: EntryCareDraft?
    private struct Destination: Identifiable {
        let screen, id: String
    }
    @State private var destination: Destination?
    @State private var job: Task<Void, Never>?
    @State private var error: String?

    var body: some View {
        HStack(spacing: 0) {
            if plant.careActions.contains(where: { $0 == "wateringPlain" || $0 == "wateringWithFertilizer" }) {
                action("watering", "water", .blue) { prepareCare(maintenance: false) }
            }
            if plant.careActions.contains("maintenance") {
                action("serverMaintainPlant", "scissors", .orange) { prepareCare(maintenance: true) }
            }
            if plant.stage != "archived" {
                action("plantStage", "refresh", .green) {
                    destination = Destination(screen: "lifecycle", id: plant.id)
                }
            }
            Spacer(minLength: 0)
            action("editPlant", "edit", .purple) { editing = true }
            action("serverDeletePlant", "trash", .red) {
                // Use the engine's current impact key and its confirmation form.
                prepare {
                    let result = try await sites.workspace(screen: "plant", id: plant.id)
                    guard let link = result.panel?.link("removeLocalPlant") else {
                        throw ConnectionFailure(result.error ?? "plantRemovalChanged")
                    }
                    try Task.checkCancellation()
                    destination = Destination(screen: link.screen, id: link.id)
                }
            }
        }
        .disabled(job != nil)
        .onDisappear { job?.cancel() }
        .sheet(isPresented: $editing) {
            PlantEditor(sites: sites, site: site, plant: plant, saved: refresh)
        }
        .sheet(item: $entry) { draft in
            RecordEditor(sites: sites, plant: plant, draft: draft) {
                entry = nil
                refresh()
            }
        }
        .sheet(item: $destination) { target in
            WorkspaceSheet(source: .local(sites), screen: target.screen, id: target.id, saved: refresh)
        }
        if let error { Text(label(error)).font(.caption).foregroundStyle(.red) }
    }

    private func action(_ title: String, _ icon: String, _ tint: Color, perform: @escaping () -> Void) -> some View {
        Button(action: perform) { PlantCardActionIcon(symbol: icon, tint: tint) }
            .accessibilityLabel(label(title))
            .accessibilityValue((plant.name ?? plant.strain) + " #" + plant.id.prefix(8))
            .help(label(title))
    }

    private func prepareCare(maintenance: Bool) {
        prepare {
            let page = try await sites.entries(plantId: plant.id)
            if let error = page.error { throw ConnectionFailure(error) }
            var draft = EntryCareDraft(page)
            guard let kind = draft.choices.first(where: { choice in
                maintenance ? choice == "maintenance" : choice == "wateringPlain" || choice == "wateringWithFertilizer"
            }) else { throw ConnectionFailure("careUnavailable") }
            draft.kind = kind
            try Task.checkCancellation()
            entry = draft
        }
    }

    private func prepare(_ action: @escaping () async throws -> Void) {
        guard job == nil else { return }
        error = nil
        job = Task {
            defer { job = nil }
            do { try await action() }
            catch {
                if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable" }
            }
        }
    }
}

private struct LocalPlantChannels: View {
    let sites: Sites
    let plantId: String
    @State private var expanded = false
    @State private var result: WorkspaceResult?
    @State private var error: String?
    @State private var revision = 0

    var body: some View {
        let channels = result?.panel?.rows.filter { $0.screen == "channel" } ?? []
        HStack(spacing: 8) {
            WorkspaceButton(sites: sites, screen: "plantMeasurements", id: plantId, title: "channelLayout", symbol: "settings") {
                revision += 1
            }
            .labelStyle(.iconOnly).buttonStyle(ConnectedIconStyle())
            DashboardDisclosure(title: label("channels"), symbol: "sensor", expanded: $expanded,
                                count: result?.hasNext == false ? channels.count : nil)
        }
        .task(id: expanded ? revision : nil) {
            guard expanded else { return }
            error = nil
            do {
                let reply = try await sites.workspace(screen: "plantMeasurements", id: plantId)
                guard !Task.isCancelled else { return }
                guard reply.panel != nil else { throw ConnectionFailure(reply.error ?? "storageUnavailable") }
                result = reply
            } catch {
                if !Task.isCancelled { self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable" }
            }
        }
        if expanded {
            if let error {
                ConnectedRetry(error: error) { revision += 1 }
            } else if let panel = result?.panel {
                if channels.isEmpty {
                    let hidden = panel.rows.contains { $0.label == "serverNoVisibleChannels" }
                    Text(label(hidden ? "serverNoVisibleChannels" : "serverNoPlantChannels"))
                        .font(.caption).foregroundStyle(.secondary)
                } else {
                    PlantChannelTiles(channels: channels, hasNext: result?.hasNext == true) { channel in
                        LocalChannelButton(sites: sites, panel: panel, channel: channel) { revision += 1 }
                    } more: {
                        WorkspaceButton(sites: sites, screen: "plantMeasurements", id: plantId,
                                        title: "serverViewAll", symbol: "arrow") { revision += 1 }
                    }
                }
            } else {
                ProgressView().frame(maxWidth: .infinity)
            }
        }
    }
}

private struct LocalChannelButton: View {
    let sites: Sites
    let panel: WorkspacePanel
    let channel: WorkspaceRow
    let refresh: () -> Void
    @State private var open = false

    var body: some View {
        Button { open = true } label: {
            ConnectedChannelTile(row: channel, panel: panel, compact: true)
        }
        .sheet(isPresented: $open, onDismiss: refresh) {
            WorkspaceSheet(source: .local(sites), screen: channel.screen, id: channel.id)
        }
    }
}
