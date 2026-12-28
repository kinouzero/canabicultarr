import Foundation
import UserNotifications

@main
enum AppleSmoke {
    private static func checkConnectedPlants() {
        let plants = (0..<22).map { index -> ConnectedMedia.Plant in
            let category = index < 20 ? "active" : (index == 20 ? "planned" : "maturation")
            let deadline: (time: Int64?, group: String?) = switch index {
            case 19: (1_000, "filterStageDue")
            case 10: (1_900, "connectedWeek")
            case 0: (2_000, "connectedWeek")
            case 1: (900_000_000, "connectedLater")
            default: (nil, nil)
            }
            let canWater = index == 2 || index == 10
            var facts: [ConnectedMedia.Fact] = [
                .init(label: "plantLocation", value: index < 21 ? "Home › East" : "Home › West", terms: [], time: nil),
                .init(label: "strain", value: index == 21 ? "Alpine" : "Hill", terms: [], time: nil)
            ]
            if index == 19 {
                facts.append(.init(label: "nextStageAction", value: nil, terms: ["plantEvent_harvest"], time: nil))
            } else if index == 10 {
                facts.append(.init(label: "nextStageAction", value: "Review #2", terms: [], time: nil))
                facts.append(.init(label: "nextStageTarget", value: "Custom", terms: ["stageWeightRequired"], time: nil))
            }
            if canWater || index == 0 {
                let plan = index == 10 ? "plantWithFertilizer" : "plantWithoutFertilizer"
                facts.append(.init(label: "plannedWatering", value: nil, terms: [plan], time: nil))
            }
            return ConnectedMedia.Plant(
                id: String(format: "00000000-0000-0000-0000-0000%08x", index), label: "Rose",
                version: 1, canMaintain: false, canWater: canWater, canAttach: false, canCopy: false,
                accessLabels: [canWater ? "watering" : "plantReadOnly"], pendingCount: 0, pausedCount: 0,
                category: category, stageDueAt: deadline.time, isStageDue: index == 19,
                scheduleGroup: deadline.group, wateringDue: canWater,
                facts: facts, waterLiters: nil, products: [],
                strainId: index == 21 ? nil : "hill",
                locationId: index == 19 || index == 10 ? "east" : "east-zone"
            )
        }
        func translate(_ key: String) -> String { "[\(key)]" }
        precondition(plants[19].nextAction?.text(translate: translate) == "[plantEvent_harvest]")
        precondition(plants[10].nextAction?.text(translate: translate) == "Review #2")
        precondition(plants[10].detailFacts.last?.text(translate: translate) == "Custom · [stageWeightRequired]")
        precondition(plants[10].wateringPlan?.text(translate: translate) == "[plantWithFertilizer]")
        precondition(plants[2].wateringPlan?.text(translate: translate) == "[plantWithoutFertilizer]")
        precondition(plants[0].nextAction == nil && plants[0].wateringPlan == nil)
        precondition(plants[0].detailFacts.allSatisfy { $0.label != "plannedWatering" })
        var query = ConnectedPlantQuery(page: 2)
        let second = query.results(in: plants.reversed())
        precondition(second.number == 2 && second.total == 22 && second.items.map(\.id) == plants.suffix(2).map(\.id))
        query.search = " EAST "
        let east = query.results(in: plants)
        precondition(east.number == 1 && east.pages == 2 && east.items.count == 20)
        precondition(east.counts == [.all: 21, .active: 20, .planned: 1, .due: 1, .week: 2, .later: 1, .watering: 2])
        query.page = 2
        query.toggle(.week)
        let week = query.results(in: plants)
        precondition(query.page == 1 && query.byDeadline && week.counts == east.counts)
        precondition(week.items.map(\.id) == [plants[10].id, plants[0].id])
        query.toggle(.later)
        precondition(query.results(in: plants).items.map(\.id) == [plants[1].id])
        query.byDeadline = false
        query.toggle(.watering)
        precondition(query.results(in: plants).items.map(\.id) == [plants[2].id, plants[10].id])
        query.toggle(.watering)
        precondition(query.filter == .all && query.results(in: plants).total == east.total)
        query.filter = .due
        precondition(query.results(in: plants).items.map(\.id) == [plants[19].id])
        query.filter = .all
        query.byDeadline = true
        precondition(query.results(in: plants).items.prefix(5).map(\.id) == [19, 10, 0, 1, 2].map { plants[$0].id })
        for term in ["aLpInE", "#00000015", "# 00000015", "00000015"] {
            query.search = term
            let result = query.results(in: plants)
            precondition(result.items.map(\.id) == [plants[21].id] && result.counts == [.all: 1, .maturation: 1])
        }
        precondition(query.results(in: Array(plants.dropLast())).items.isEmpty)

        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        calendar.firstWeekday = 2
        let day = Date(timeIntervalSince1970: 0)
        query = ConnectedPlantQuery(schedule: ScheduleQuery(anchor: day))
        func grid() -> ConnectedPage<ConnectedMedia.Plant, ConnectedPlantQuery.Filter> {
            query.results(in: plants, calendar: calendar)
        }
        let period = grid()
        precondition(period.total == 3 && period.dayCounts?[day] == 3 && period.counts == second.counts)
        query.page = 2
        let empty = day.addingTimeInterval(86_400)
        query.schedule?.select(empty, calendar: calendar)
        precondition(query.page == 1 && grid().total == 0 && grid().dayCounts == period.dayCounts)
        query.schedule?.select(empty, calendar: calendar)
        precondition(grid().total == period.total)
        query.toggle(.week)
        precondition(grid().dayCounts?[day] == 2 && grid().counts == period.counts)
        query.search = "#0000000a"
        precondition(grid().dayCounts?[day] == 1)
        query.search = ""
        query.toggle(.watering)
        precondition(query.schedule == nil && grid().dayCounts == nil && grid().total == 2)
        query = ConnectedPlantQuery()
        precondition(query.results(in: [plants[2]]).dayCounts == nil)

        let strain = ConnectedPlantQuery.Scope(kind: .strain, id: "hill")
        let room = ConnectedPlantQuery.Scope(kind: .location, id: "east")
        let scoped = plants.filter(room.matches)
        precondition(room.hasPlants(in: scoped, excluding: plants[10].id))
        precondition(!room.hasPlants(in: [plants[10], plants[10], plants[0]], excluding: plants[10].id))
        precondition(strain.hasPlants(in: [plants[10], plants[0]], excluding: plants[10].id))
        precondition(!strain.hasPlants(in: nil))
        query.page = 2
        let hill = query.results(in: plants.filter(strain.matches))
        precondition(hill.total == 21 && hill.items.map(\.id) == [plants[20].id])
        query.schedule = ScheduleQuery(anchor: day)
        query.search = "East"
        let assigned = query.results(in: scoped, calendar: calendar)
        precondition(assigned.dayCounts?[day] == 2 && assigned.counts == [.all: 2, .active: 2, .due: 1, .week: 1, .watering: 1])
        query.toggle(.watering)
        precondition(query.results(in: scoped).items.map(\.id) == [plants[10].id])
        query.search = "Alpine"
        precondition(query.results(in: plants.filter(strain.matches)).counts.isEmpty)
    }

    private static func checkConnectedDirectory() {
        func fact(_ key: String, _ value: String? = nil, terms: [String] = []) -> ConnectedMedia.Fact {
            .init(label: key, value: value, terms: terms, time: nil)
        }
        let strains = (0..<22).map { index -> ConnectedMedia.Entry in
            let id = String(format: "ae0000%02x-0000-0000-0000-0000%08x", index, index)
            let traits = index < 20 ? ["trait_indica", "trait_regular"] : ["trait_hybrid", "trait_triploid", "trait_f1", "trait_auto"]
            return .init(id: id, name: index == 21 ? "Alpine" : "Rose", facts: [
                fact("catalogReference", "#" + id.prefix(8)), fact("plantTraits", terms: traits),
                fact("catalogParents", index < 20 ? "East" : "Violet"),
                fact("catalogPlants", index == 20 ? "12" : index == 0 ? "0" : "2")
            ])
        }
        var query = ConnectedDirectoryQuery(page: 2)
        let second = query.results(in: strains.reversed(), kind: .strain)
        precondition(second.total == 22 && second.pages == 2 && second.items.map(\.id) == [strains[19].id, strains[20].id])
        query.mostPlants = true
        let most = query.results(in: strains.reversed(), kind: .strain)
        precondition(most.number == 1 && most.items.count == 20)
        precondition(most.items.prefix(3).map(\.id) == [strains[20].id, strains[21].id, strains[1].id])
        query.page = 2
        query.search = "  vIoLeT "
        query.filter = "trait_f1"
        let parents = query.results(in: strains, kind: .strain)
        precondition(parents.number == 1 && parents.total == 2)
        precondition(parents.counts == ["filterAll": 2, "catalogWithPlants": 2, "trait_hybrid": 2,
                                       "trait_f1": 2, "trait_triploid": 2, "trait_auto": 2])
        for term in ["aLpInE", "#AE000015", "00000015", "# " + strains[21].id.uppercased()] {
            query.search = term
            precondition(query.results(in: strains, kind: .strain).items.map(\.id) == [strains[21].id])
        }
        precondition(query.results(in: Array(strains.dropLast()), kind: .strain).items.isEmpty)
        query.search = "rose"
        query.filter = "catalogNoPlants"
        let unused = query.results(in: strains, kind: .strain)
        precondition(unused.items.map(\.id) == [strains[0].id] && unused.counts["catalogWithPlants"] == 20)

        let locations = ["journalSite", "catalogRoom", "catalogZone"].enumerated().map { index, kind in
            ConnectedMedia.Entry(id: strains[index].id, name: ["Home", "Home › East", "Home › East › Top"][index], facts: [
                fact("catalogKind", terms: [kind]), fact("catalogReference", "LOC-\(index)"),
                fact("catalogDirectPlants", index == 2 ? "12" : "0")
            ])
        }
        let media = ConnectedMedia(
            transfer: nil, imports: nil, strains: strains, locations: locations, plants: nil,
            catalogSyncedAt: nil, catalogExpiresAt: nil, truncated: false, partial: false,
            uploads: [], careDrafts: [], files: [], results: nil, export: nil
        )
        let sharedID = strains[2].id
        precondition(media.entry(.strain, id: sharedID)?.reference == strains[2].reference)
        precondition(media.entry(.location, id: sharedID)?.reference == "LOC-2")
        precondition(media.entry(.location, id: strains[3].id) == nil)
        precondition(media.entry(.strain, id: strains[0].name) == nil)
        precondition(media.entry(.location, id: nil) == nil)

        query = ConnectedDirectoryQuery(page: 2, search: "eAsT")
        query.filter = "catalogRoom"
        let rooms = query.results(in: locations, kind: .location)
        precondition(rooms.items.map(\.id) == [locations[1].id] && rooms.items[0].plants == 0)
        precondition(rooms.counts == ["filterAll": 2, "catalogRoom": 1, "catalogZone": 1,
                                     "catalogNoPlants": 1, "catalogWithPlants": 1])
        query.filter = "catalogWithPlants"
        query.search = "#loc-2"
        let zone = query.results(in: locations, kind: .location)
        precondition(zone.total == 1 && zone.items[0].reference == "LOC-2" && zone.items[0].plants == 12)
    }

    private static func checkDashboardGroups(sites: Sites) async throws {
        let id = try await sites.execute(create: "Dashboard groups").data[0].id
        _ = try await sites.createPlant(siteId: id, strain: "Rose", name: "Alpha")
        _ = try await sites.createPlant(siteId: id, strain: "Rose", name: "Bravo", room: "North")
        _ = try await sites.createPlant(siteId: id, strain: "Rose", name: "Charlie", room: "South", zone: "Bench")
        _ = try await sites.createPlant(siteId: id, strain: "Rose", name: "Delta", room: "North", zone: "Bench", quantity: 21)
        let flat = try await sites.plants(siteId: id, sort: "name")
        precondition(flat.data.first?.name == "Alpha")
        let first = try await sites.plants(siteId: id, sort: "name", groupByLocation: true)
        let last = try await sites.plants(siteId: id, page: 2, sort: "name", groupByLocation: true)
        precondition(first.hasNext && !last.hasNext && first.plantCounts?.total == 24)
        precondition(PlantLocationGroup.sections(first.data).map { $0.plants.count } == [20])
        let groups = PlantLocationGroup.sections(last.data)
        precondition(groups.map(\.room) == ["North", "North", "South", nil])
        precondition(groups.map(\.zone) == ["Bench", nil, "Bench", nil])
        precondition(groups.flatMap(\.plants).map(\.id) == last.data.map(\.id))
        precondition(Set((first.data + last.data).map(\.id)).count == 24)
        let filtered = try await sites.plants(siteId: id, search: "South", filter: "planned", groupByLocation: true)
        precondition(filtered.data.map(\.name) == ["Charlie"])

        var selection = PlantBatchSelection()
        selection.set(first.data, selected: true)
        selection.set(last.data, selected: true)
        selection.set([first.data[0]], selected: true)
        precondition(selection.plants.count == 24)
        selection.set(first.data, selected: false)
        precondition(selection.plants.map(\.id) == last.data.map(\.id))
        selection.set(first.data, selected: true)
        let extra = try await sites.createPlant(siteId: id, strain: "Rose", name: "Mix", quantity: 27)
        selection.set(extra.data, selected: true)
        precondition(selection.overLimit && selection.plants.count == 24)
        selection.set(Array(extra.data.prefix(26)), selected: true)
        precondition(!selection.overLimit && selection.plants.count == 50)

        _ = try await sites.createPlant(siteId: id, strain: "Rose", name: "Echo", room: "East", quantity: 10)
        _ = try await sites.createPlant(siteId: id, strain: "Rose", name: "Foxtrot", room: "West")
        let gallery = try await sites.plants(siteId: id, sort: "name", groupByLocation: true, gallery: true)
        let tail = try await sites.plants(siteId: id, page: 2, sort: "name", groupByLocation: true, gallery: true)
        let rows = PlantLocationGroup.sections(gallery.data)
        precondition(gallery.hasNext && !tail.hasNext && gallery.plantCounts?.total == 62)
        precondition(rows.map(\.total) == [10, 21, 1, 1, 1] && rows.filter(\.hasMore).count == 1)
        precondition(rows[1].plants.count == 10 && rows[1].hasMore)
        let unassigned = PlantLocationGroup.sections(tail.data)
        precondition(unassigned.count == 1 && unassigned[0].total == 28 && unassigned[0].plants.count == 10)

        let bench = rows[1].location
        let full = try await sites.plants(siteId: id, sort: "name", location: bench)
        let second = try await sites.plants(siteId: id, page: 2, sort: "name", location: bench)
        precondition(full.hasNext && full.data.count == 20 && !second.hasNext && second.data.count == 1)
        precondition(full.data.prefix(10).map(\.id) == rows[1].plants.map(\.id))
        precondition((full.data + second.data).allSatisfy { $0.room == "North" && $0.zone == "Bench" })
        let roomOnly = try await sites.plants(siteId: id, location: rows[2].location)
        precondition(roomOnly.data.map(\.name) == ["Bravo"])
        let siteOnly = try await sites.plants(siteId: id, search: "Mix", filter: "planned", location: unassigned[0].location)
        precondition(siteOnly.hasNext && siteOnly.data.allSatisfy { $0.room == nil && $0.name?.hasPrefix("Mix ") == true })
        var visible = PlantBatchSelection()
        visible.set(gallery.data, selected: true)
        visible.set(tail.data, selected: true)
        precondition(visible.plants.count == 33 && !visible.contains(second.data[0]))

        let related = try await sites.createPlant(siteId: id, strain: "Rose Gold", name: "Delta",
                                                   room: "North", zone: "Bench", quantity: 2)
        let scoped = try await sites.plants(siteId: id, page: 2, sort: "name", location: bench,
                                            strainId: full.data[0].strainId)
        precondition(scoped.data.map(\.id) == second.data.map(\.id) && scoped.plantCounts?.total == 62)
        let linked = try await sites.plants(siteId: id, search: "Delta", filter: "planned",
                                            strainId: related.data[0].strainId)
        precondition(linked.plantCounts?.planned == 2 && Set(linked.data.map(\.id)) == Set(related.data.map(\.id)))
    }

    private static func checkStockPlaces(sites: Sites, item: LocalStockItem) async throws {
        let created = try await sites.workspace(screen: "newPlace", values: ["name": "Réserve"])
        precondition(created.status == 200)
        let locations = try await sites.workspace(screen: "stockPlaces", id: item.id)
        guard let move = locations.panel?.rows.first(where: { $0.screen == "stockMove" }) else {
            preconditionFailure("Missing stock transfer")
        }
        let form = try await sites.workspace(screen: move.screen, id: move.id)
        guard let fields = form.panel?.fields,
              let source = fields.first(where: { $0.key == "source" })?.options.first(where: { $0.value == "@base" }),
              let target = fields.first(where: { $0.key == "target" })?.options.first(where: { $0.name.hasPrefix("Réserve · ") }),
              let quantity = fields.first(where: { $0.key == "quantity" }) else {
            preconditionFailure("Missing storage options")
        }
        let transfer = try await sites.workspace(screen: move.screen, id: move.id, values: [
            "source": source.value, "target": target.value, "quantity": quantity.submitted("0,375"),
        ])
        precondition(transfer.status == 200 && transfer.panel == nil)
        let reopened = Sites(directory: sites.directory)
        let balance = try await reopened.stockItem(id: item.id)
        let split = try await reopened.workspace(screen: "stockPlaces", id: item.id)
        precondition(balance.data.first?.balance == item.balance)
        precondition(split.panel?.rows.contains { $0.name == "Réserve" && $0.detail.contains("0.375") } == true)

        try await configure(reopened, "item", item.id, ["location": target.value, "minimum": "1,375"])
        let filtered = try await reopened.inventory(search: "Réserve", lowOnly: true)
        let selected = try await reopened.stockItem(id: item.id).data.first
        precondition(filtered.data.map(\.id) == [item.id] && filtered.data[0].low)
        precondition(selected?.place == "Réserve" && selected?.minimum == item.balance && selected?.low == true)
        for _ in 0..<10 {
            for kind in ["receipt", "issue"] {
                let move = try await reopened.recordMovement(itemId: item.id, kind: kind, quantity: "0,001")
                precondition(move.status == 201)
            }
        }
        let first = try await reopened.movements(itemId: item.id)
        let history = first.stockSnapshot!
        let second = try await reopened.movements(itemId: item.id, page: 2)
        precondition(first.hasNext && !second.data.isEmpty && history.item.low && history.item.balance == item.balance)
        precondition(second.stockSnapshot?.accepts(page: 2, after: history) == true)
        let receipt = try await reopened.recordMovement(itemId: item.id, kind: "receipt", quantity: "0,001")
        let cleared = try await reopened.inventory(search: item.name, lowOnly: true)
        precondition(receipt.status == 201 && cleared.status == 200 && cleared.data.isEmpty)
        let refreshed = try await reopened.workspace(screen: "stockMovements", id: item.id, page: 2).stockSnapshot!
        precondition(refreshed.movementCount == history.movementCount + 1 && !refreshed.item.low)
        precondition(!refreshed.accepts(page: 2, after: history) && refreshed.accepts(page: 1, after: history))
    }

    private static func checkStrainBatch(sites: Sites) async throws {
        let first = try await sites.saveStrain(nil, name: "Batch A", traits: StrainTraits(
            classification: "sativa", seedType: "auto", isTriploid: true, isF1: true,
            thc: "1", aroma: "Fruit", notes: "First")).data[0]
        let second = try await sites.saveStrain(nil, name: "Batch B", traits: StrainTraits(
            classification: "indica", seedType: "regular", thc: "2", aroma: "Spice", notes: "Second")).data[0]
        let rows = [first, second]
        let newest = try await sites.strains(search: "Batch ", sort: "recent")
        let oldest = try await sites.strains(search: "Batch ", sort: "oldest")
        precondition(newest.strainCount == 2 && oldest.strainCount == 2)
        precondition(oldest.data.map(\.id) == [first.id, second.id])
        precondition(newest.data.first?.id == (first.createdAt == second.createdAt ? first.id : second.id))
        let noop = StrainTraitChanges(traits: StrainTraits(aroma: "  ", notes: "Ignored"))
        precondition(noop.values(for: rows).isEmpty)
        let patch = StrainTraitChanges(traits: StrainTraits(
            classification: "", cbd: " 3 ", aroma: "  ", notes: "Ignored"), isTriploid: false)
        let reply = try await sites.batchStrains(rows, changes: patch)
        precondition(reply.status == 200)
        let opened = Sites(directory: sites.directory)
        let a = try await opened.strain(id: first.id).data[0]
        let b = try await opened.strain(id: second.id).data[0]
        precondition(a.traits.classification == nil && b.traits.classification == nil)
        precondition(!a.traits.isTriploid && !b.traits.isTriploid && a.traits.isF1 && !b.traits.isF1)
        precondition(a.traits.seedType == "auto" && b.traits.seedType == "regular")
        precondition(a.traits.cbd == "3" && b.traits.cbd == "3" && patch.values(for: [a, b]).isEmpty)
        precondition(a.traits.aroma == "Fruit" && b.traits.aroma == "Spice")
        precondition(a.traits.notes == "First" && b.traits.notes == "Second")
        let conflict = try await opened.batchStrains([a, second], changes: StrainTraitChanges(
            traits: StrainTraits(seedType: ""), isF1: true))
        let unchanged = try await sites.strain(id: first.id).data[0]
        precondition(conflict.error == "strainBatchConflict" && unchanged.version == a.version)
        precondition(unchanged.traits.seedType == "auto")
    }

    private static func checkFileInfo(sites: Sites, photo: Data) async throws {
        let folder = try await sites.saveFolder(name: "Details").data[0]
        let file = try await sites.addDocument(name: "Original.png", data: photo, folderId: folder.id).data[0]
        precondition(file.displayTitle == file.name)
        let before = try await sites.exportDocument(id: file.id)
        let details = "Morning\nClose-up"
        let changed = try await sites.updateDocumentInfo(file, title: "Résumé", description: details,
                                                         folderId: folder.id, archived: false)
        precondition(changed.status == 200 && changed.data[0].metadataVersion > file.metadataVersion)
        let stale = try await sites.updateDocumentInfo(file, title: "Stale", description: nil,
                                                       folderId: folder.id, archived: false)
        precondition(stale.error == "fileChanged")
        let reopened = Sites(directory: sites.directory)
        let contents = try await reopened.browseFolder(folder.id)
        guard case .document(let updated) = contents.data[0] else { preconditionFailure("Missing file") }
        precondition(updated.name == file.name && updated.displayTitle == "Résumé" && updated.description == details)
        let after = try await reopened.exportDocument(id: updated.id)
        precondition(after.name == before.name && after.content == photo)
        let archive = try await reopened.setDocumentsArchived(ids: [file.id], folderId: folder.id, archived: true)
        precondition(archive.status == 200)
        let archived = try await reopened.browseFolder(folder.id, archived: true)
        guard case .document(let target) = archived.data[0] else { preconditionFailure("Missing archived file") }
        let cleared = try await reopened.updateDocumentInfo(target, title: "Archived", description: nil,
                                                            folderId: folder.id, archived: true)
        precondition(cleared.status == 200 && cleared.data[0].displayTitle == "Archived" && cleared.data[0].description == nil)
    }

    private static func checkFileVersions(sites: Sites, photo: Data) async throws {
        let folder = try await sites.saveFolder(name: "Versions").data[0]
        let original = try await sites.addDocument(name: "First.png", data: photo, folderId: folder.id).data[0]
        let replacement = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNgYAAAAAMAASsJTYQAAAAASUVORK5CYII=")!
        let replaced = try await sites.replaceDocument(id: original.id, name: "Second.png", data: replacement,
                                                       folderId: folder.id)
        precondition(replaced.status == 201 && replaced.data.count == 1)
        let current = replaced.data[0]
        precondition(current.id != original.id)
        let reopened = Sites(directory: sites.directory)
        let visible = try await reopened.browseFolder(folder.id)
        precondition(visible.data.map(\.id) == [current.id])
        let history = try await reopened.documentVersions(id: current.id)
        precondition(history.data.map(\.id) == [current.id, original.id])
        precondition(history.data.map(\.version) == [2, 1] && history.data.allSatisfy { $0.path != nil })
        let first = try await reopened.exportDocument(id: original.id)
        let second = try await reopened.exportDocument(id: current.id)
        precondition(first.content == photo && second.content == replacement)

        let active = try await reopened.deleteDocument(id: current.id, folderId: folder.id)
        precondition(active.status >= 400)
        let archived = try await reopened.setDocumentsArchived(ids: [current.id], folderId: folder.id, archived: true)
        precondition(archived.status == 200)
        let removed = try await reopened.deleteDocument(id: current.id, folderId: folder.id)
        let remaining = try await reopened.browseFolder(folder.id, archived: true)
        precondition(removed.status == 200 && remaining.status == 200 && remaining.data.isEmpty)
    }

    private static func checkFileExplorer(sites: Sites, photo: Data) async throws {
        let root = try await sites.saveFolder(name: "Pictures").data[0]
        let nested = try await sites.saveFolder(name: "Pictures", parentId: root.id).data[0]
        let imported = try await sites.addDocument(name: "Detail.png", data: photo, folderId: root.id)
        precondition(imported.status == 201)
        let file = imported.data[0]
        let opened = Sites(directory: sites.directory)
        let mixed = try await opened.browseFolder(root.id)
        precondition(mixed.data.map(\.id) == [nested.id, file.id])
        guard case .document(let image) = mixed.data[1] else { preconditionFailure("Missing photo") }
        precondition(image.path != nil && image.byteCount == Int64(photo.count) && file.catalogFormat == "image")
        let folders = try await opened.browseFolder(root.id, search: "pict", foldersOnly: true)
        precondition(folders.data.map(\.id) == [nested.id])
        let moved = try await opened.moveDocument(id: file.id, fromFolderId: root.id, folderId: nested.id)
        let contents = try await opened.browseFolder(nested.id, search: "detail")
        precondition(moved.status == 200 && contents.data.map(\.id) == [file.id])
        precondition(contents.folderPath?.map(\.id) == [root.id, nested.id])
        let protected = try await opened.deleteFolder(nested)
        precondition(protected.error == "folderNotEmpty")
        let relocated = try await opened.saveFolder(nested, name: "Closeups").data[0]
        precondition(relocated.parentId == nil && relocated.version > nested.version)
        let removed = try await opened.deleteFolder(root)
        let saved = try await opened.exportDocument(id: file.id)
        precondition(removed.status == 200 && saved.content == photo)

        let second = try await opened.addDocument(name: "Other.png", data: photo, folderId: relocated.id)
        let ids = [file.id, second.data[0].id]
        let destination = try await opened.saveFolder(name: "Review", parentId: relocated.id).data[0]
        let archive = try await opened.setDocumentsArchived(ids: ids, folderId: relocated.id, archived: true)
        let active = try await opened.browseFolder(relocated.id)
        let archived = try await opened.browseFolder(relocated.id, archived: true)
        precondition(archive.status == 200 && active.data.map(\.id) == [destination.id])
        precondition(archived.data.first?.id == destination.id && archived.data.dropFirst().map(\.id).sorted() == ids.sorted())
        let stale = try await opened.moveDocuments(ids: ids, fromFolderId: relocated.id,
                                                  folderId: destination.id, archived: false)
        precondition(stale.error == "batchChanged")
        let batch = try await opened.moveDocuments(ids: ids, fromFolderId: relocated.id,
                                                  folderId: destination.id, archived: true)
        let restored = try await opened.setDocumentsArchived(ids: ids, folderId: destination.id, archived: false)
        let current = try await sites.browseFolder(destination.id)
        precondition(batch.status == 200 && restored.status == 200 && current.data.map(\.id).sorted() == ids.sorted())

        let pdf = Data("%PDF-1.6\n%%EOF".utf8)
        let report = try await sites.addDocument(name: "Plan", data: pdf, folderId: destination.id).data[0]
        let images = try await opened.browseFolder(destination.id, sort: "name", format: "image")
        let reports = try await opened.browseFolder(destination.id, format: "pdf")
        precondition(images.data.map(\.id) == ids && reports.data.map(\.id) == [report.id])
        let preview = try await opened.openDocument(id: report.id)
        precondition(report.catalogFormat == "pdf" && preview.path != nil)
        let replacement = try await sites.replaceDocument(id: report.id, name: "Plan", data: photo,
                                                          folderId: destination.id)
        let remaining = try await opened.browseFolder(destination.id, format: "pdf")
        precondition(replacement.data.first?.catalogFormat == "image" && remaining.data.isEmpty)
    }

    private static func checkEntrySelection(in directory: URL, photo: Data) throws -> EntryFiles {
        let pdf = Data("%PDF-1.6\n%%EOF".utf8)
        let url = directory.appending(path: "Record.pdf")
        try pdf.write(to: url)
        var selection = try EntryFiles().adding([EntryFiles.Source(url: url)])
        try selection.append(name: "Rose.png", data: photo)
        let expected = selection.items.map(\.id)
        try selection.append(name: "Rose.png", data: photo)
        selection.remove(selection.items.last!.id)
        precondition(selection.items.map(\.id) == expected)
        let full = try FileHandle(forWritingTo: url)
        try full.truncate(atOffset: UInt64(selection.remainingBytes + 1))
        try full.close()
        let excess = try EntryFiles.Source(url: url)
        do {
            _ = try selection.adding([excess])
            preconditionFailure("Attachments exceed 10 MiB")
        } catch let failure as ConnectionFailure { precondition(failure.key == "entryFilesLimit") }
        precondition(selection.items.map(\.data) == [pdf, photo])
        var ten = selection
        for _ in 2..<10 { try ten.append(name: "More.png", data: photo) }
        precondition(!ten.canAdd)
        do {
            try ten.append(name: "Extra.png", data: photo)
            preconditionFailure("Too many attachments")
        } catch let failure as ConnectionFailure { precondition(failure.key == "entryFilesLimit") }
        return selection
    }

    private static func checkEntryFiles(sites: Sites, photo: Data) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        _ = try await sites.recordStage(plantId: plant.id, stage: "growth")
        var files = try checkEntrySelection(in: sites.directory, photo: photo)
        let care = ["requestId": UUID().uuidString.lowercased(), "kind": "wateringPlain", "title": "Water", "detail": "1"]
        let saved = try await sites.addEntry(plantId: plant.id, note: "", files: files, care: care)
        precondition(saved.status == 201 && saved.data.first?.id == care["requestId"])
        let same = try await sites.addEntry(plantId: plant.id, note: "", files: files, care: care)
        precondition(same.status == 201 && same.data.first?.id == saved.data[0].id)
        let reopened = Sites(directory: sites.directory)
        let review = try await reopened.workspace(screen: "entryReview", id: saved.data[0].id).panel!
        let linked = review.rows.filter { $0.screen == "entryFile" }
        precondition(linked.count == 2 && linked.first { $0.name == "Rose.png" }?.id == saved.data[0].documentId)
        for item in files.items {
            let id = linked.first { $0.name == item.name }!.id
            let bytes = try await reopened.exportDocument(id: id).content
            precondition(bytes == item.data)
        }
        files.remove(files.items[0].id)
        let conflict = try await reopened.addEntry(plantId: plant.id, note: "", files: files, care: care)
        precondition(conflict.error == "careConflict")
    }

    private static func checkPhotoLibrary(sites: Sites, plant: Plant, photo: Data) async throws {
        let added = try await sites.addPhoto(name: "Morning.png", data: photo)
        precondition(added.status == 201)
        let photoInfo = try await sites.updateDocumentInfo(added.data[0], title: "Dawn",
                                                           description: "Sunrise", folderId: nil, archived: false)
        precondition(photoInfo.status == 200)
        let available = try await sites.photoLibrary(search: "sunrise", target: .plant(plant.id))
        precondition(available.data.map(\.id) == [added.data[0].id] && available.data[0].path != nil)
        precondition(available.data[0].displayTitle == "Dawn" && available.data[0].byteCount == Int64(photo.count))
        for _ in 0..<2 {
            let link = try await sites.attachPhoto(to: .plant(plant.id), documentId: added.data[0].id)
            precondition(link.status == 200 && link.data[0].id == added.data[0].id)
        }
        let direct = try await sites.addPhoto(name: "Evening.png", data: photo, target: .plant(plant.id))
        precondition(direct.status == 201)
        let opened = Sites(directory: sites.directory)
        let library = try await opened.photoLibrary(search: plant.strain)
        let files = try await opened.files(for: .plant(plant.id), photosOnly: true)
        let remaining = try await opened.photoLibrary(target: .plant(plant.id))
        let journal = try await opened.entries(plantId: plant.id)
        precondition(library.data.count == 3 && files.data.map(\.id).sorted() == library.data.map(\.id).sorted())
        precondition(remaining.data.isEmpty && journal.data.count == 1)

        let strain = PhotoTarget.strain(plant.strainId)
        let catalog = try await sites.addPhoto(name: "Catalog.png", data: photo, target: strain)
        precondition(catalog.status == 201)
        let candidates = try await sites.photoLibrary(search: "morning", target: strain)
        precondition(candidates.data.map(\.id) == [added.data[0].id])
        let association = try await sites.attachPhoto(to: strain, documentId: added.data[0].id)
        precondition(association.status == 200)
        let gallery = try await opened.files(for: strain)
        let cards = try await opened.strains(search: "#" + plant.strainId, includeCovers: true)
        let picker = try await opened.strains(search: "#" + plant.strainId)
        precondition(cards.data.first?.coverPath != nil && cards.data.first?.coverPath == gallery.data.first?.path)
        precondition(picker.data.first?.id == plant.strainId && picker.data.first?.coverPath == nil)
        let inherited = try await opened.files(for: .plant(plant.id), photosOnly: true)
        let excluded = try await opened.photoLibrary(search: "morning", target: strain)
        precondition(gallery.data.map(\.id).sorted() == [added.data[0].id, catalog.data[0].id].sorted())
        precondition(gallery.data.allSatisfy { $0.path != nil } && excluded.data.isEmpty)
        precondition(gallery.data.first { $0.id == added.data[0].id }?.displayTitle == "Dawn")
        precondition(inherited.data.count == 4 && inherited.data.contains { $0.id == catalog.data[0].id })
    }

    private static func checkLocationPhotos(sites: Sites, photo: Data) async throws {
        let id = try await sites.execute(create: "Garden").data[0].id
        let plant = try await sites.createPlant(siteId: id, strain: "Rose", name: "Flora",
                                                room: "North", zone: "Bench").data[0]
        let locations = try await sites.workspace(screen: "locations", id: id).panel!
        let roomId = locations.rows.first { $0.screen == "room" }!.id
        let room = try await sites.workspace(screen: "room", id: roomId).panel!
        let zoneId = room.rows.first { $0.screen == "zone" }!.id
        let zone = try await sites.workspace(screen: "zone", id: zoneId).panel!
        let siteGallery = locations.rows.first { $0.screen == "sitePhotos" }!.locationGallery!
        let roomGallery = room.rows.first { $0.screen == "roomPhotos" }!.locationGallery!
        let zoneGallery = zone.rows.first { $0.screen == "zonePhotos" }!.locationGallery!

        let added = try await sites.addPhoto(name: "Garden.png", data: photo, target: siteGallery)
        precondition(added.status == 201)
        let fileId = added.data[0].id
        let available = try await sites.photoLibrary(search: "Garden", target: roomGallery)
        precondition(available.data.map(\.id) == [fileId])
        let linked = try await sites.attachPhoto(to: roomGallery, documentId: fileId)
        precondition(linked.status == 200)
        let opened = Sites(directory: sites.directory)
        for gallery in [siteGallery, roomGallery] {
            let files = try await opened.files(for: gallery)
            let excluded = try await opened.photoLibrary(target: gallery)
            precondition(files.data.map(\.id) == [fileId] && files.data[0].path != nil)
            precondition(excluded.status == 200 && excluded.data.isEmpty)
        }
        let other = try await opened.files(for: zoneGallery)
        let plantFiles = try await opened.files(for: .plant(plant.id))
        let copy = try await opened.exportDocument(id: fileId)
        precondition(other.status == 200 && other.data.isEmpty && plantFiles.data.isEmpty && copy.content == photo)
    }

    private static func checkCustomStages(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        let rules = try await sites.workspace(screen: "rules")
        let create = rules.panel!.rows.first { $0.screen == "newStage" }!.route
        let fields = try await sites.workspace(screen: create.screen, id: create.id).panel!.fields
        let symbol = fields.first { $0.key == "icon" }!.options.first { $0.value == "journal" }!
        precondition(!symbol.icon.isEmpty && symbol.title(using: { _ in "Log" }) == symbol.icon + " Log")
        for key in ["watering", "maintenance"] {
            precondition(fields.first { $0.key == key }?.value == "false")
        }
        let name = "Suivi · équipe A"
        let created = try await sites.workspace(screen: create.screen, id: create.id, values: [
            "name": name, "after": "growth", "days": "2", "reminder": "Review", "next": "flowering",
            "icon": symbol.value, "watering": "false", "maintenance": "true", "waterLiters": "", "flushDays": "",
        ])
        precondition(created.status == 200 && created.panel == nil)
        let plants = try await sites.plants(siteId: site.id)
        let options = plants.stageOptions!
        let index = options.firstIndex { $0.value == "growth" }!
        let custom = options[index + 1]
        precondition(custom.title(using: { _ in "Translated" }) == symbol.icon + " " + name)
        precondition(custom.title(using: { _ in "Translated" }, includeIcon: false) == name)
        precondition(options[index + 2].value == "flowering")
        let rule = try await sites.workspace(screen: "rule", id: custom.value).panel!
        precondition(rule.stageNames?[rule.title] == name)
        precondition(rule.caption(rule.title, using: { _ in "Translated" }) == symbol.icon + " " + name)
        let deletion = rule.rows.first { $0.screen == "deleteStage" }!.route
        let confirmation = try await sites.workspace(screen: deletion.screen, id: deletion.id).panel!
        precondition(confirmation.action == "deleteStage" && deletion.levelsToClose(after: "rule") == 2)

        let changed = try await sites.batchPlants(siteId: site.id, plantIds: [plant.id],
                                                 action: .stage(custom.value, deadline: nil, reminderLabel: nil))
        precondition(changed.status == 200)
        let updated = try await sites.plant(id: plant.id)
        let history = try await sites.stages(plantId: plant.id)
        precondition(updated.stageOptions?.map(\.value) == options.map(\.value))
        precondition(history.stageOptions?.map(\.value) == options.map(\.value))
        precondition(updated.data[0].stageName == name && updated.data[0].nextReminderStageName == name)
        precondition(updated.data[0].stageIcon == symbol.icon && history.data[0].stageIcon == symbol.icon)
        precondition(history.data[0].stageName == name)
        let reminders = try await sites.reminders(plantId: plant.id)
        let agenda = try await sites.agenda()
        precondition(reminders.data.first?.reminderStageName == name && agenda.data.first?.reminderStageName == name)
        let blocked = try await sites.workspace(screen: deletion.screen, id: deletion.id).panel!
        precondition(blocked.action.isEmpty && blocked.rows.contains { $0.label == "stageInUse" })

        let entries = try await sites.entries(plantId: plant.id)
        precondition(entries.careActions == ["maintenance"] && updated.data[0].careActions == entries.careActions)
        precondition(EntryCareDraft.choices(entries.careActions!) == ["localNote", "maintenance"])
        precondition(EntryCareDraft.choices([]) == ["localNote"])
        let second = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Belle").data[0]
        let mixed = try await sites.plants(siteId: site.id)
        precondition(BatchCareKind.shared(by: mixed.data).isEmpty)
        _ = try await sites.recordStage(plantId: second.id, stage: "growth")
        let eligible = try await sites.plants(siteId: site.id)
        precondition(BatchCareKind.shared(by: eligible.data) == [.maintenance])
        precondition(BatchCareKind.shared(by: eligible.data.filter { $0.id == second.id }) == BatchCareKind.allCases)
        precondition(BatchCareKind.shared(by: []).isEmpty)

        var draft = EntryCareDraft(try await sites.entries(plantId: second.id))
        draft.kind = "maintenance"
        draft.fields.detail = "Review"
        draft.fields.supplies.append(CareSupply(id: "A", quantity: "1", perLiter: false))
        draft.kind = "wateringPlain"
        precondition(draft.fields.detail.isEmpty && draft.fields.supplies.isEmpty)
        draft.fields.detail = "2"
        draft.kind = "maintenance"
        precondition(draft.fields.detail == "Review" && draft.fields.supplies.first?.id == "A")
    }

    private static func configure(_ sites: Sites, _ screen: String, _ id: String, _ edits: [String: String]) async throws {
        let form = try await sites.workspace(screen: screen, id: id).panel!
        let values = Dictionary(uniqueKeysWithValues: form.fields.map { ($0.key, $0.submitted(edits[$0.key])) })
        let saved = try await sites.workspace(screen: screen, id: id, values: values)
        precondition(saved.status == 200 && saved.panel == nil, saved.error ?? screen)
    }

    private static func checkWateringDefaults(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        _ = try await sites.recordStage(plantId: plant.id, stage: "growth")
        let item = try await sites.createItem(name: "Supply", unit: "mL", decimals: 3).data[0]
        _ = try await sites.recordMovement(itemId: item.id, kind: "receipt", quantity: "1")

        try await configure(sites, "item", item.id, ["kind": "stockFertilizer"])
        try await configure(sites, "rule", "growth", ["waterLiters": "1,5"])
        let matches = try await sites.workspace(screen: "findWateringProduct", id: "growth").panel!
        let target = matches.rows.first { $0.screen == "newWateringProduct" }!.route
        precondition(target.levelsToClose(after: "findWateringProduct") == 3)
        precondition(target.levelsToClose(after: "wateringProducts") == 1)
        try await configure(sites, target.screen, target.id, ["dose": "0,25"])

        let page = try await sites.entries(plantId: plant.id)
        var draft = EntryCareDraft(page)
        precondition(draft.kind == "localNote" && draft.fields.supplies.isEmpty)
        draft.kind = "wateringPlain"
        precondition(draft.fields.detail == "1.5" && draft.fields.supplies.isEmpty)
        draft.fields.detail = ""
        draft.kind = "wateringWithFertilizer"
        guard let line = draft.fields.supplies.first else { preconditionFailure("Missing product") }
        precondition(line.id == item.id && line.quantity == "0.25" && line.perLiter)
        precondition(draft.fields.detail == "1.5" && draft.warning == nil)
        draft.fields.detail = "2"
        draft.fields.supplies[0].quantity = "0,5"
        draft.kind = "wateringPlain"
        precondition(draft.fields.detail.isEmpty && draft.fields.supplies.isEmpty)
        draft.kind = "wateringWithFertilizer"
        precondition(draft.fields.detail == "2" && draft.fields.supplies[0].quantity == "0,5")
        draft.fields.supplies.removeAll()
        draft.kind = "maintenance"
        precondition(draft.fields.detail.isEmpty && draft.fields.supplies.isEmpty)
        draft.kind = "wateringWithFertilizer"
        precondition(draft.fields.supplies.isEmpty)

        let batch = try await sites.workspace(screen: "wateringWithFertilizer", id: site.id, plantIds: [plant.id]).panel!
        let volume = batch.fields.first { $0.label == "batchVolume" }!
        precondition(volume.submitted(nil) == "1.5" && volume.submitted("") == "")
        precondition(batch.fields.contains { $0.subject.contains(item.name) && $0.submitted(nil) == "0.25" })

        var fresh = EntryCareDraft(page)
        fresh.kind = "wateringWithFertilizer"
        precondition(fresh.id != draft.id && fresh.fields.detail == "1.5" && fresh.fields.supplies.count == 1)
        _ = try await sites.recordMovement(itemId: item.id, kind: "issue", quantity: "1")
        var unavailable = EntryCareDraft(try await sites.entries(plantId: plant.id))
        precondition(unavailable.warning == nil)
        unavailable.kind = "wateringWithFertilizer"
        precondition(unavailable.warning != nil && unavailable.fields.supplies.isEmpty)
        unavailable.kind = "wateringPlain"
        precondition(unavailable.warning == nil)
    }

    private static func checkWateringPeriods(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let item = try await sites.createItem(name: "Supply", unit: "mL", decimals: 3).data[0]
        _ = try await sites.recordMovement(itemId: item.id, kind: "receipt", quantity: "10")
        try await configure(sites, "item", item.id, ["kind": "stockFertilizer"])
        try await configure(sites, "rule", "growth", [
            "days": "2", "reminder": "Review", "flushDays": "2", "waterLiters": "1",
        ])

        let links = try await sites.workspace(screen: "wateringProducts", id: "growth").panel!.rows
        let create = links.first { $0.screen == "newFertilizerPeriod" }!.route
        precondition(create.levelsToClose(after: "wateringProducts") == 1)
        try await configure(sites, create.screen, create.id, ["unit": "days", "start": "0", "end": "5", "name": "First"])
        let updated = try await sites.workspace(screen: "wateringProducts", id: "growth").panel!.rows
        let period = updated.first { $0.screen == "fertilizerPeriod" }!.route
        let form = try await sites.workspace(screen: period.screen, id: period.id).panel!
        let start = form.fields.first { $0.key == "start" }!
        precondition(start.isCount && start.submitted(nil) == "0")
        let add = form.rows.first { $0.screen == "newWateringProduct" }!.route
        precondition(add.levelsToClose(after: period.screen) == 1)
        let hits = try await sites.workspace(screen: "findWateringProduct", id: add.id).panel!.rows
        let product = hits.first { $0.screen == "newWateringProduct" }!.route
        precondition(product.levelsToClose(after: "findWateringProduct") == 3)
        try await configure(sites, product.screen, product.id, ["dose": "0,25"])

        let plain = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        _ = try await sites.recordStage(plantId: plain.id, stage: "growth")
        var draft = EntryCareDraft(try await sites.entries(plantId: plain.id))
        precondition(draft.warning == nil && !draft.choices.contains("wateringWithFertilizer"))
        draft.kind = "wateringPlain"
        precondition(draft.choices.contains(draft.kind) && draft.warning == "wateringFlush")
        precondition(draft.wateringHint?.isEmpty != false)
        precondition(draft.fields.detail == "1" && draft.fields.supplies.isEmpty)
        draft.kind = "maintenance"
        precondition(draft.warning == nil)

        let other = try await sites.createPlant(siteId: site.id, strain: "Daisy", name: "Belle").data[0]
        try await configure(sites, "strainRule", "\(other.strainId):growth", [
            "days": "2", "reminder": "Review", "flushDays": "0",
        ])
        _ = try await sites.recordStage(plantId: other.id, stage: "growth")
        var active = EntryCareDraft(try await sites.entries(plantId: other.id))
        active.kind = "wateringWithFertilizer"
        precondition(active.choices.contains(active.kind) && active.warning == nil)
        precondition(active.fields.supplies.first?.id == item.id && active.fields.supplies.first?.quantity == "0.25")
    }

    private static func checkWateringPreference(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        _ = try await sites.recordStage(plantId: plant.id, stage: "growth")
        let plainFirst = ["localNote", "wateringPlain", "wateringWithFertilizer", "maintenance"]
        let fertilizerFirst = ["localNote", "wateringWithFertilizer", "wateringPlain", "maintenance"]
        let initial = EntryCareDraft(try await sites.entries(plantId: plant.id))
        precondition(initial.kind == "localNote" && initial.choices == plainFirst && initial.wateringHint?.isEmpty != false)
        precondition(EntryCareDraft.choices(["wateringPlain"], preferred: "wateringWithFertilizer") == ["localNote", "wateringPlain"])
        let care = ["requestId": UUID().uuidString.lowercased(), "kind": "wateringPlain",
                    "title": "Water", "detail": "1"]
        let saved = try await sites.addEntry(plantId: plant.id, note: "", photo: nil, care: care)
        precondition(saved.status == 201)
        var draft = EntryCareDraft(try await sites.entries(plantId: plant.id))
        precondition(draft.kind == "localNote" && draft.choices == fertilizerFirst)
        precondition(draft.wateringHint == "wateringNextFertilizer")
        let card = try await sites.plants(siteId: site.id).data[0]
        let detail = try await sites.plant(id: plant.id).data[0]
        precondition(card.wateringHint == draft.wateringHint && detail.wateringHint == draft.wateringHint)
        draft.kind = "maintenance"
        precondition(draft.wateringHint == nil)
        draft.kind = "wateringPlain"
        draft.fields.detail = "2"
        for mode in ["water", "fertilizer"] {
            try await configure(sites, "wateringSettings", "", ["mode": mode])
            let fresh = EntryCareDraft(try await sites.entries(plantId: plant.id))
            precondition(fresh.wateringHint?.isEmpty != false && fresh.kind == "localNote")
            precondition(fresh.choices == (mode == "water" ? plainFirst : fertilizerFirst))
        }
        precondition(draft.kind == "wateringPlain" && draft.fields.detail == "2")
    }

    private static func checkRepot(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        _ = try await sites.recordStage(plantId: plant.id, stage: "growth")
        let small = try await sites.createItem(name: "Small", unit: "pc", decimals: 0).data[0]
        let large = try await sites.createItem(name: "Large", unit: "pc", decimals: 0).data[0]
        for item in [small, large] {
            try await configure(sites, "item", item.id, ["kind": "stockPot"])
            try await configure(sites, "potCapacity", item.id, ["liters": item.id == small.id ? "1" : "3,5"])
            _ = try await sites.recordMovement(itemId: item.id, kind: "receipt", quantity: "1")
        }
        let soil = try await sites.createItem(name: "Mix", unit: "L", decimals: 2).data[0]
        try await configure(sites, "item", soil.id, ["kind": "stockSoil"])
        _ = try await sites.recordMovement(itemId: soil.id, kind: "receipt", quantity: "5")

        func route(from screen: String) async throws -> WorkspaceRoute {
            let result = try await sites.workspace(screen: screen, id: plant.id)
            guard let route = result.panel?.rows.first(where: { $0.screen == "repot" })?.route else {
                preconditionFailure("Missing repot action")
            }
            return route
        }
        let first = try await route(from: "plant")
        precondition(first.levelsToClose(after: "plant") == 1)
        try await configure(sites, first.screen, first.id, [
            "caption": "First pot", "pot": small.id, "soil": soil.id, "quantity": "0,75",
        ])
        let unchanged = try await sites.plant(id: plant.id).data[0]
        let consumed = try await sites.stockItem(id: small.id).data[0]
        precondition(unchanged.stage == "growth" && consumed.balance == 0)
        let expired = try await sites.workspace(screen: first.screen, id: first.id)
        precondition(expired.error == "repotChanged")
        let defaults = try await sites.workspace(screen: "stageSubstrates", id: "growth")
        guard let preset = defaults.panel?.rows.first(where: { $0.screen == "stageSubstrate" }) else {
            preconditionFailure("Missing substrate default")
        }
        try await configure(sites, preset.screen, preset.id, ["quantity": "2,5"])
        let next = try await route(from: "lifecycle")
        precondition(next.levelsToClose(after: "lifecycle") == 2 && next.id != first.id)
        let form = try await sites.workspace(screen: next.screen, id: next.id).panel!
        let amount = form.fields.first { $0.key == "soil:" + soil.id }
        precondition(amount?.value == "2.50" && amount?.subject.contains(soil.name) == true)
        try await configure(sites, next.screen, next.id, [
            "caption": "Replacement", "stage": "flowering", "pot": large.id, "previous": "return",
            "soil:" + soil.id: "2",
        ])
        let current = try await sites.plant(id: plant.id).data[0]
        let returned = try await sites.stockItem(id: small.id).data[0]
        let replacement = try await sites.stockItem(id: large.id).data[0]
        let remaining = try await sites.stockItem(id: soil.id).data[0]
        precondition(current.stage == "flowering" && returned.balance == 1 && replacement.balance == 0)
        precondition(remaining.balance == 225)
    }

    private static func checkMeasurementTypes(sites: Sites) async throws {
        try await configure(sites, "newMeasureType", "", ["name": "Room temperature", "code": "room_temp",
            "unit": "°C", "nature": "temperature", "decimal_places": "2"])
        let rows = try await sites.workspace(screen: "measureTypes").panel!.rows
        let type = rows.first { $0.screen == "measureType" }!
        precondition(type.detail.contains("room_temp") && type.detail.contains("°C"))
        let edit = try await sites.workspace(screen: type.screen, id: type.id).panel!
        let remove = edit.rows.first { $0.screen == "deleteMeasureType" }!.route
        let confirmation = try await sites.workspace(screen: remove.screen, id: remove.id).panel!
        precondition(confirmation.isDeletion && remove.levelsToClose(after: type.screen) == 2)
        try await configure(sites, remove.screen, remove.id, ["confirm": "true"])
        let remaining = try await sites.workspace(screen: "measureTypes").panel!.rows
        precondition(!remaining.contains { $0.screen == "measureType" })
    }

    private static func checkCareTypes(sites: Sites) async throws {
        for name in ["Inspection", "Review"] {
            try await configure(sites, "newCareType", "", ["name": name])
        }
        let types = try await sites.workspace(screen: "careTypes").panel!.rows.filter { $0.screen == "careType" }
        precondition(types.count == 2)
        let picker = try await sites.workspace(screen: "mergeCareType", id: types[0].id).panel!
        let merge = picker.rows[0].route
        let confirmation = try await sites.workspace(screen: merge.screen, id: merge.id).panel!
        precondition(confirmation.isDeletion && merge.levelsToClose(after: "mergeCareType") == 3)
        try await configure(sites, merge.screen, merge.id, [:])
        let target = try await sites.workspace(screen: "careType", id: types[1].id).panel!
        let remove = target.rows.first { $0.screen == "retireCareType" }!.route
        precondition(remove.levelsToClose(after: "careType") == 2)
        try await configure(sites, remove.screen, remove.id, [:])
        let cleared = try await sites.workspace(screen: "careTypes").panel!
        precondition(!cleared.rows.contains { $0.screen == "careType" })
    }

    private static func checkStageActions(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        let manual = try await sites.recordStage(plantId: plant.id, stage: "growth")
        precondition(manual.status == 201 && manual.data[0].actionName == nil)
        let name = "Review · prêt"
        let paths = try await sites.workspace(screen: "stagePaths", id: "growth")
        guard let create = paths.panel?.rows.first(where: { $0.screen == "newStagePath" })?.route else {
            preconditionFailure("Missing action editor")
        }
        let created = try await sites.workspace(screen: create.screen, id: create.id, values: [
            "name": name, "target": "flowering", "order": "1", "requiresHarvestWeight": "false",
        ])
        precondition(created.status == 200 && create.levelsToClose(after: "stagePaths") == 1)
        let cycle = try await sites.workspace(screen: "lifecycle", id: plant.id)
        guard let action = cycle.panel?.rows.first(where: { $0.name == name && $0.screen == "applyStagePath" }) else {
            preconditionFailure("Missing named transition")
        }
        precondition(action.badge == "flowering" && action.route.levelsToClose(after: "lifecycle") == 2)
        let confirmation = try await sites.workspace(screen: action.screen, id: action.id)
        precondition(confirmation.panel?.fields.isEmpty == true && confirmation.panel?.action == "applyStagePath")
        let before = try await sites.plant(id: plant.id)
        precondition(before.data[0].stage == "growth")
        let applied = try await sites.workspace(screen: action.screen, id: action.id, values: [:])
        precondition(applied.status == 200 && applied.panel == nil)

        let configured = try await sites.workspace(screen: "stagePaths", id: "growth")
        guard let edit = configured.panel?.rows.first(where: { $0.screen == "stagePath" }) else {
            preconditionFailure("Missing configured action")
        }
        let editor = try await sites.workspace(screen: edit.screen, id: edit.id)
        guard let delete = editor.panel?.rows.first(where: { $0.screen == "deleteStagePath" }) else {
            preconditionFailure("Missing action removal")
        }
        let deleted = try await sites.workspace(screen: delete.screen, id: delete.id, values: [:])
        precondition(deleted.status == 200 && delete.route.levelsToClose(after: edit.screen) == 2)
        let reopened = Sites(directory: sites.directory)
        let history = try await reopened.stages(plantId: plant.id)
        precondition(history.data.map(\.stage) == ["flowering", "growth", "planned"])
        precondition(history.data.compactMap(\.actionName) == [name])
    }

    private static func checkHarvestWeight(sites: Sites) async throws {
        let site = try await sites.execute(create: "Garden").data[0]
        let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Alba").data[0]
        _ = try await sites.recordStage(plantId: plant.id, stage: "curing")
        let cycle = try await sites.workspace(screen: "lifecycle", id: plant.id).panel!
        let weight = "harvestWeightGrams"
        for screen in ["lifecycle", "guestTransition"] {
            let entry = cycle.visibleFields(screen: screen, draft: [:]).first { $0.key == weight }
            precondition(entry?.requiresInput == true && entry?.submitted("12,75") == "12.75")
            let other = cycle.visibleFields(screen: screen, draft: ["stage": "archived"])
            precondition(!other.contains { $0.key == weight })
        }
        let missing = try await sites.recordStage(plantId: plant.id, stage: "maturation")
        precondition(missing.status == 422 && missing.error == "stageWeightRequired")
        let saved = try await sites.recordStage(plantId: plant.id, stage: "maturation", harvestWeightGrams: "12,7")
        precondition(saved.status == 201 && saved.data.first?.harvestWeightGrams == "12.70")
        _ = try await sites.recordStage(plantId: plant.id, stage: "archived")
        let history = try await Sites(directory: sites.directory).stages(plantId: plant.id)
        precondition(history.data.map(\.stage) == ["archived", "maturation", "curing", "planned"])
        precondition(history.data.compactMap(\.harvestWeightGrams) == ["12.70"])
        let summary = try await sites.workspace(screen: "plant", id: plant.id)
        guard let grams = summary.panel?.rows.first(where: { $0.label == weight })?.detail else {
            preconditionFailure("Missing harvest weight on the archived plant")
        }
        precondition(grams == "12.70" && LocalStage.formattedWeight(grams, locale: Locale(identifier: "fr_FR")) == "12,70")
        let period = try ActivityPeriod(id: "\(site.id):7")
        let csv = try await sites.exportReport(screen: "overview", id: site.id, search: "", period: period)
        let days = String(decoding: csv.content, as: UTF8.self).split(whereSeparator: \.isNewline).filter { $0.contains("waterings") }
        precondition(csv.name.hasSuffix(".csv") && days.count == 7 && days[0].contains(period.firstDay))
    }

    private static func checkSchedule(sites: Sites, siteId: String, plant: Plant, directory: URL) async throws {
        let changed = try await sites.recordStage(plantId: plant.id, stage: "growth")
        precondition(changed.status == 201)
        let opened = Sites(directory: directory)
        let history = try await opened.stages(plantId: plant.id)
        precondition(history.data.map(\.stage) == ["growth", "planned"])

        // Paris switches to summer time on March 29. Midnight to midnight spans 23 hours.
        var paris = Calendar(identifier: .gregorian)
        paris.timeZone = TimeZone(identifier: "Europe/Paris")!
        let start = paris.date(from: DateComponents(year: 2026, month: 3, day: 29))!
        let next = start.addingTimeInterval(23 * 3600)
        let beforeChange = paris.date(from: DateComponents(year: 2026, month: 3, day: 28, hour: 12))!
        let afterChange = LocalStage.deadline(days: "1", from: beforeChange, calendar: paris)
        precondition(afterChange == beforeChange.addingTimeInterval(23 * 3600))
        precondition(LocalStage.deadline(days: "0") == nil)
        let repeated = paris.date(from: DateComponents(year: 2026, month: 10, day: 25, hour: 2, minute: 30))!
        precondition(!LocalReminder.unambiguousMinute(repeated, calendar: paris))
        precondition(LocalReminder.unambiguousMinute(start.addingTimeInterval(2 * 3600), calendar: paris))
        let spring = start.addingTimeInterval(90 * 60)
        precondition(LocalReminder.suggestedDate(from: spring, calendar: paris) == spring.addingTimeInterval(3600))
        let afterOverlap = paris.date(from: DateComponents(year: 2026, month: 10, day: 25, hour: 3))!
        for minutes in [90, 150] {
            let opened = afterOverlap.addingTimeInterval(Double(-minutes * 60))
            precondition(LocalReminder.suggestedDate(from: opened, calendar: paris) == afterOverlap)
        }
        precondition(LocalReminder.suggestedDate(from: start.addingTimeInterval(-12), calendar: paris)
                     == start.addingTimeInterval(59 * 60))
        let tomorrow = try await sites.addReminder(plantId: plant.id, label: "Later", date: next)
        let today = try await sites.addReminder(plantId: plant.id, label: "Today", date: start)
        let filtered = try await opened.agenda(day: start, calendar: paris)
        precondition(filtered.data.map(\.label) == ["Today"])
        precondition(filtered.data.first?.siteName == "Étage" && filtered.data.first?.plantName == "Flora")
        let before = try await sites.upcomingReminders(after: start.addingTimeInterval(-1))
        let plan = ReminderPlan(upcoming: before.data, pending: [], title: "Schedule", body: "A reminder is due.")
        precondition(plan.requests.map(\.identifier) == [today, tomorrow].map { "schedule." + $0.data[0].id })
        let trigger = plan.requests[1].trigger as! UNCalendarNotificationTrigger
        precondition(!trigger.repeats && trigger.dateComponents.date == next && trigger.dateComponents.timeZone == .gmt)
        precondition(plan.requests[0].content.body == "A reminder is due.")
        let mute = try await sites.workspace(screen: "siteNotifications", id: siteId,
                                             values: ["manual": "false", "cycle": "true"])
        precondition(mute.status == 200)
        let muted = try await opened.upcomingReminders(after: start.addingTimeInterval(-1))
        let visible = try await opened.agenda(day: start, calendar: paris)
        precondition(muted.error == nil && muted.data.isEmpty && visible.data.map(\.id) == [today.data[0].id])
        let paused = ReminderPlan(upcoming: muted.data, pending: plan.requests, title: "Schedule", body: "A reminder is due.")
        precondition(Set(paused.obsolete) == Set(plan.requests.map(\.identifier)) && paused.requests.isEmpty)
        let resume = try await sites.workspace(screen: "siteNotifications", id: siteId,
                                               values: ["manual": "true", "cycle": "true"])
        precondition(resume.status == 200)
        let future = try await opened.upcomingReminders(after: start)
        precondition(future.data.map(\.id) == [tomorrow.data[0].id])
        let done = try await opened.completeReminder(id: today.data[0].id)
        precondition(done.status == 200)
        let pending = try await sites.reminders(plantId: plant.id)
        precondition(pending.data.map(\.id) == [tomorrow.data[0].id])
        let other = UNNotificationRequest(identifier: "other", content: UNMutableNotificationContent(), trigger: nil)
        let updated = ReminderPlan(upcoming: pending.data, pending: plan.requests + [other],
                                   title: "Schedule", body: "A reminder is due.")
        precondition(updated.obsolete == [plan.requests[0].identifier] && updated.requests.isEmpty)
        let moved = try await opened.updateReminder(id: tomorrow.data[0].id, label: "Moved", date: start)
        let oldDay = try await sites.agenda(day: next, calendar: paris)
        let newDay = try await sites.agenda(day: start, calendar: paris)
        precondition(moved.status == 200 && oldDay.data.isEmpty && newDay.data.map(\.label) == ["Moved"])
        let changes = ReminderPlan(upcoming: newDay.data, pending: [plan.requests[1]], title: "Schedule", body: "A reminder is due.")
        precondition(changes.requests.count == 1 && changes.requests.first?.identifier == plan.requests[1].identifier)
        precondition((changes.requests.first?.trigger as? UNCalendarNotificationTrigger)?.dateComponents.date == start)
    }

    private static func checkBackupVerification(source: Sites, archive: URL, password: String) async throws {
        let active = Sites(directory: source.directory.appending(path: "active"))
        let original = try await active.execute(create: "Local only").data[0]
        let bytes = try Data(contentsOf: archive)
        do {
            _ = try await active.verifyBackup(archive, password: password + "-wrong")
            preconditionFailure("An incorrect password cannot verify an encrypted archive")
        } catch let failure as ConnectionFailure {
            precondition(failure.key == "backupInvalid")
        }
        let encrypted = try await active.verifyBackup(archive, password: password)
        precondition(encrypted.sites == 1 && encrypted.plants == 1 && encrypted.documents == 1)
        let unchanged = try Data(contentsOf: archive)
        precondition(unchanged == bytes)

        let plain = source.directory.appending(path: "plain.cana")
        let error = try await source.backup(plain, restore: false, password: "")
        precondition(error == nil, error ?? "")
        let verified = try await active.verifyBackup(plain, password: "")
        precondition(verified.sites == 1 && verified.plants == 1 && verified.documents == 1)
        let current = try await active.execute()
        precondition(current.data.map(\.id) == [original.id])
        let plants = try await active.plants(siteId: original.id)
        precondition(plants.status == 200 && plants.data.isEmpty)
    }

    static func main() async throws {
        if CommandLine.arguments.dropFirst().first == "--phone-host" {
            try await AppleSharingSmoke.servePhones()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--sync" {
            do { try await ServerSync.runDesktop() }
            catch {
                print((error as? ConnectionFailure)?.key ?? "Test operation failed")
                exit(EXIT_FAILURE)
            }
            return
        }
        let channels = BleChannel.supported
        precondition(channels.map(\.kind) == ["temperature", "air_humidity", "battery"])
        precondition(channels[0].decode(Data([0x85, 0xff])) == -1.23)
        precondition(channels[1].decode(Data([0xff, 0xff])) == nil)
        precondition(channels[2].decode(Data([52])) == 52)
        precondition(channels[2].decode(Data([52, 0])) == nil)

        if try AppleSharingSmoke.handleGatewayCommand() { return }
        checkConnectedPlants()
        checkConnectedDirectory()
        let directory = FileManager.default.temporaryDirectory.appending(path: "Café-\(UUID())")
        defer { try? FileManager.default.removeItem(at: directory) }
        let sites = Sites(directory: directory)
        let canceled = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await sites.execute(create: "Canceled")
        }
        let result = try await canceled.value
        precondition(result.error == "cancelled")
        let inventory = try await sites.inventory()
        precondition(inventory.status == 200 && inventory.data.isEmpty)
        let savedItem = try await sites.createItem(name: "Roll", unit: "m", decimals: 3)
        precondition(savedItem.status == 201)
        let item = savedItem.data[0]
        let received = try await sites.recordMovement(itemId: item.id, kind: "receipt", quantity: "2,375")
        precondition(received.status == 201 && received.data[0].delta == 2375)
        let balance = try await Sites(directory: directory).stockItem(id: item.id)
        precondition(balance.data.first?.balance == 2375)
        precondition(item.formatted(375, signed: true).hasPrefix("+0"))
        precondition(item.formatted(-1000, signed: true) == "-1 m")
        let added = try await sites.execute(create: " Étage ")
        let duplicate = try await sites.execute(create: "étage")
        let reopened = try await Sites(directory: directory).execute()
        precondition(added.status == 201 && duplicate.error == "locations.errors.nameTaken")
        precondition(reopened.data.count == 1 && reopened.data[0].name == "Étage")
        precondition(reopened.data[0].id == added.data[0].id)
        let site = reopened.data[0]
        let created = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Flora")
        precondition(created.status == 201)
        try await checkSchedule(sites: sites, siteId: site.id, plant: created.data[0], directory: directory)
        try await checkMeasurementTypes(sites: Sites(directory: directory.appending(path: "measure-types")))
        try await checkCareTypes(sites: Sites(directory: directory.appending(path: "care-types")))
        try await checkStageActions(sites: Sites(directory: directory.appending(path: "cycle")))
        try await checkHarvestWeight(sites: Sites(directory: directory.appending(path: "harvest")))
        try await checkRepot(sites: Sites(directory: directory.appending(path: "repot")))
        try await checkCustomStages(sites: Sites(directory: directory.appending(path: "custom-stages")))
        try await checkWateringDefaults(sites: Sites(directory: directory.appending(path: "watering-defaults")))
        try await checkWateringPeriods(sites: Sites(directory: directory.appending(path: "watering-periods")))
        try await checkWateringPreference(sites: Sites(directory: directory.appending(path: "watering-mode")))
        let photo = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")!
        try await checkEntryFiles(sites: Sites(directory: directory.appending(path: "entry-files")), photo: photo)
        let addedEntry = try await sites.addEntry(plantId: created.data[0].id, note: "Observation", photo: photo)
        precondition(addedEntry.status == 201, addedEntry.error ?? "Missing result")
        let restarted = Sites(directory: directory)
        let plants = try await restarted.plants(siteId: site.id)
        precondition(plants.data[0].name == "Flora")
        let history = try await restarted.entries(plantId: plants.data[0].id)
        precondition(history.data[0].id == addedEntry.data[0].id)
        let url = try await restarted.fileURL(id: history.data[0].documentId!)
        precondition(url.path == history.data[0].photoPath)
        let saved = try Data(contentsOf: url)
        precondition(saved == photo)
        let archive = directory.appending(path: "profile.cana")
        let password = "Étoile-\(UUID())"
        let exported = try await sites.backup(archive, restore: false, password: password)
        precondition(exported == nil, exported ?? "")
        try await checkBackupVerification(source: sites, archive: archive, password: password)
        let target = Sites(directory: directory.appending(path: "restored"))
        let restored = try await target.backup(archive, restore: true, password: password)
        precondition(restored == nil, restored ?? "")
        let copied = try await target.entries(plantId: plants.data[0].id)
        precondition(copied.data.first?.id == history.data[0].id)
        let copiedFile = try await target.fileURL(id: copied.data[0].documentId!)
        let copiedBytes = try Data(contentsOf: copiedFile)
        precondition(copiedBytes == photo)
        let documents = try await target.files(for: .plant(plants.data[0].id))
        precondition(documents.data.count == 1 && documents.data[0].id == copied.data[0].documentId)
        let photos = try await target.files(for: .plant(plants.data[0].id), photosOnly: true)
        precondition(photos.data.count == 1 && photos.data[0].path == copiedFile.path)
        let exportFile = try await target.exportDocument(id: documents.data[0].id)
        precondition(exportFile.content == photo && exportFile.name.hasSuffix(".png"))
        // A restored dashboard must resolve media in the new profile, never the source directory.
        let dashboard = try await target.plants(siteId: site.id, groupByLocation: true, gallery: true, includeCovers: true)
        precondition(dashboard.data.first?.coverPath == copiedFile.path)
        precondition(plants.data[0].coverPath == nil)
        try await checkPhotoLibrary(sites: target, plant: plants.data[0], photo: photo)
        try await checkLocationPhotos(sites: Sites(directory: directory.appending(path: "galleries")), photo: photo)
        try await checkFileExplorer(sites: target, photo: photo)
        try await checkFileVersions(sites: target, photo: photo)
        try await checkFileInfo(sites: target, photo: photo)
        try await checkStrainBatch(sites: target)
        try await checkDashboardGroups(sites: target)
        let due = LocalStage.deadline(days: "2")!
        let timed = try await target.recordStage(plantId: plants.data[0].id, stage: "custom",
                                                 deadline: due, reminderLabel: "Check")
        let updatedStages = try await target.stages(plantId: plants.data[0].id)
        precondition(timed.status == 201 && updatedStages.data[0].stageDueAt == Int64(due.timeIntervalSince1970 * 1000))
        let active = try await target.recordStage(plantId: plants.data[0].id, stage: "growth")
        precondition(active.status == 201)
        let second = try await target.createItem(name: "Supply", unit: "ml", decimals: 2).data[0]
        _ = try await target.recordMovement(itemId: second.id, kind: "receipt", quantity: "3")
        let care = ["requestId": UUID().uuidString.lowercased(), "kind": "wateringWithFertilizer",
                    "title": "Water", "detail": "1,5"]
        let supplies = [CareSupply(id: item.id, quantity: "1", perLiter: false),
                        CareSupply(id: second.id, quantity: "2", perLiter: true)]
        let careResult = try await target.addEntry(plantId: plants.data[0].id, note: "", photo: nil,
                                               care: care, supplies: supplies)
        precondition(careResult.status == 201, careResult.error ?? "Missing care entry")
        let remaining = try await target.stockItem(id: item.id)
        let empty = try await target.stockItem(id: second.id)
        precondition(remaining.data[0].balance == 1375 && empty.data[0].balance == 0)
        let report = try await target.workspace(screen: "stockReport", id: "all", search: item.name)
        precondition(report.panel?.canExport == true)
        let csv = try await target.exportReport(screen: "stockReport", id: "all", search: item.name)
        let rows = String(decoding: csv.content, as: UTF8.self)
        precondition(csv.name.hasSuffix(".csv") && rows.contains(item.name) && !rows.contains(second.name))
        try await checkStockPlaces(sites: target, item: remaining.data[0])
        try await checkAppleReminders()
        try await AppleConnectionSmoke.run(in: directory)
        try await AppleSharingSmoke.run(sites: sites, site: site)
        print("Swift passed: BLE values, UTF-8, cancellation, duplicates, site, plant, stages, local calendar, notification scheduling and cancellation, entry, photo and reopening")
    }
}
