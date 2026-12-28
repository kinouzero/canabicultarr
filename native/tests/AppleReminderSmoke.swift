import Foundation
import UserNotifications

func checkAppleReminders() async throws {
    let directory = URL.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let sites = Sites(directory: directory)
    guard let site = try await sites.execute(create: "Local").data.first,
          let plant = try await sites.createPlant(siteId: site.id, strain: "Rose", name: "Flora").data.first
    else { throw ConnectionFailure("reminder fixture") }

    try await checkStandaloneEquipment(sites, siteID: site.id)
    let due = Date(timeIntervalSince1970: Date.now.timeIntervalSince1970.rounded(.up) + 3600)
    guard let manual = try await sites.addReminder(plantId: plant.id, label: "Manual", date: due).data.first,
          let stage = try await sites.recordStage(plantId: plant.id, stage: "growth", deadline: due.addingTimeInterval(-60),
                                                  reminderLabel: "Stage").data.first,
          ScheduleDraft(plantId: plant.id, currentStage: stage).replacedReminderID == stage.id,
          ScheduleDraft(plantId: plant.id, reminder: manual).replacedReminderID == manual.id,
          ScheduleDraft(plantId: plant.id).replacedReminderID == nil
    else { throw ConnectionFailure("reminder drafts") }

    guard try await sites.plants(siteId: site.id).data.first?.nextReminderStage == "growth",
          try await sites.reminders(plantId: plant.id).data.map(\.reminderStage) == ["growth", nil],
          try await sites.agenda().data.map(\.reminderStage) == ["growth", nil]
    else { throw ConnectionFailure("stage and manual reminder sources") }
    guard try await sites.recordStage(plantId: plant.id, stage: "flowering").status == 201,
          let updated = try await sites.plant(id: plant.id).data.first,
          updated.nextReminder == manual.label, updated.nextReminderStage == nil,
          try await sites.agenda().data.map(\.id) == [manual.id]
    else { throw ConnectionFailure("stage reminder cancellation") }

    try await checkReadingSuggestion(sites, siteID: site.id, plantID: plant.id)
    try await checkRecentReadingRetention(sites, siteID: site.id)

    // One more task is due alongside the manual one. Two later tasks are outside the first page.
    for index in 0...20 {
        let saved = try await sites.addReminder(plantId: plant.id, label: "Task \(index)",
                                                date: due.addingTimeInterval(Double(index * 60)))
        guard saved.status == 201 else { throw ConnectionFailure("reminder creation") }
    }
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = TimeZone(identifier: "Europe/Paris")!
    calendar.firstWeekday = 2
    var query = ScheduleQuery()
    query.anchor = calendar.date(from: DateComponents(year: 2026, month: 3, day: 29))!
    let spring = query.dayStarts(calendar: calendar)
    guard spring.count == 8, spring[7].timeIntervalSince(spring[6]) == 23 * 3600 else {
        throw ConnectionFailure("short calendar day")
    }
    let deadline = spring[6].addingTimeInterval(60)
    guard LocalReminder.daysLate(for: deadline, now: spring[6], calendar: calendar) == nil,
          LocalReminder.daysLate(for: deadline, now: deadline, calendar: calendar) == 0,
          LocalReminder.daysLate(for: deadline, now: spring[7].addingTimeInterval(-1), calendar: calendar) == 0,
          LocalReminder.daysLate(for: deadline, now: spring[7], calendar: calendar) == 1
    else { throw ConnectionFailure("lateness must use local calendar days") }
    let stageDate = Date(timeIntervalSince1970: Double(stage.startedAt) / 1000)
    query.anchor = stageDate
    query.select(stageDate, calendar: calendar)
    query.page = 2
    query.history = true
    let boundaries = query.dayStarts(calendar: calendar)
    guard query.page == 1, query.selectedDay == stageDate,
          let index = boundaries.firstIndex(of: calendar.startOfDay(for: stageDate)) else {
        throw ConnectionFailure("history lost calendar selection")
    }
    let history = try await sites.agenda(day: query.selectedDay, calendar: calendar,
                                         dayStarts: boundaries, history: query.history)
    guard let counts = history.dayCounts, counts.count == 7, counts[index] == history.data.count,
          history.data.allSatisfy(\.isHistory),
          history.data.contains(where: {
              $0.activityKey == "growth" && $0.label.isEmpty && $0.dueAt == stage.startedAt &&
              $0.plantId == plant.id && $0.siteName == "Local" && $0.plantName == "Flora"
          }) else {
        throw ConnectionFailure("activity history lost dates, labels or plant context")
    }
    var previous = query
    previous.shift(-2, calendar: calendar)
    let earlier = try await sites.agenda(dayStarts: previous.dayStarts(calendar: calendar), history: previous.history)
    guard earlier.status == 200, earlier.data.isEmpty, earlier.dayCounts?.reduce(0, +) == 0 else {
        throw ConnectionFailure("history escaped displayed period")
    }
    query.page = 2
    query.history = false
    guard query.page == 1, query.selectedDay == stageDate else { throw ConnectionFailure("planned day reset") }
    query.filterByDay = false
    query.anchor = due
    query.select(due, calendar: calendar)
    query.page = 2
    let start = calendar.startOfDay(for: due)
    let limits = (0...2).map { calendar.date(byAdding: .day, value: $0, to: start)! }
    let grid = try await sites.agenda(day: query.selectedDay, page: query.page, calendar: calendar, dayStarts: limits)
    query.select(due, calendar: calendar)
    guard query.selectedDay == nil, query.page == 1, grid.dayCounts?.reduce(0, +) == 22 else {
        throw ConnectionFailure("calendar reset or totals")
    }
    let first = try await sites.upcomingReminders(after: due.addingTimeInterval(-1))
    let initial = ReminderPlan(upcoming: first.data, pending: [], title: "Schedule", body: "Due")
    let next = try await sites.upcomingReminders(after: due)
    guard first.hasNext, initial.requests.count == 20, !next.hasNext, next.data.count == 20
    else { throw ConnectionFailure("reminder window") }

    try await checkReminderNavigation(sites: sites, identifier: initial.requests[0].identifier, due: due)

    // Only the first delivery has left the system queue.
    let pending = Array(initial.requests.dropFirst())
    let refill = ReminderPlan(upcoming: next.data, pending: pending, title: "Schedule", body: "Due", refilling: true)
    guard refill.obsolete.isEmpty,
          refill.requests.map(\.identifier) == next.data.suffix(2).map({ ReminderPlan.prefix + $0.id })
    else { throw ConnectionFailure("missing or duplicate notifications") }
    let repeated = ReminderPlan(upcoming: next.data, pending: Array(pending.dropFirst()) + refill.requests,
                                title: "Schedule", body: "Due", refilling: true)
    guard repeated.requests.isEmpty, repeated.obsolete.isEmpty else { throw ConnectionFailure("duplicate refill") }
}

private func checkReadingSuggestion(_ sites: Sites, siteID: String, plantID: String) async throws {
    let sensor = ["name": "Probe", "kind": "sensor", "plant": plantID, "enabled": "true"]
    let channel = ["name": "Air", "kind": "temperature", "unit": "°C", "low": "",
                   "high": "25", "rank": "", "enabled": "true"]
    guard try await sites.workspace(screen: "newDevice", id: plantID, values: sensor).status == 200,
          let probe = try await sites.workspace(screen: "plantDevices", id: plantID).panel?.rows
              .first(where: { $0.screen == "device" }),
          try await sites.workspace(screen: "newChannel", id: probe.id, values: channel).status == 200,
          let air = try await sites.workspace(screen: "device", id: probe.id).panel?.rows
              .first(where: { $0.screen == "channel" }),
          try await sites.workspace(screen: "reading", id: air.id, values: ["value": "30"]).status == 200
    else { throw ConnectionFailure("reading suggestion fixture") }

    guard let suggestion = try await sites.plants(siteId: siteID).data.first?.readingSuggestion,
          suggestion.action == "checkReading", suggestion.direction == "aboveThreshold",
          suggestion.channelId == air.id, suggestion.value == "30 °C", suggestion.threshold == "25 °C",
          try await sites.plant(id: plantID).data.first?.readingSuggestion == suggestion,
          let review = try await sites.workspace(screen: "plantSuggestions", id: plantID).panel?.rows.first,
          review.screen == "channel", review.id == air.id, review.at == suggestion.measuredAt,
          let action = try await sites.workspace(screen: review.screen, id: review.id).panel?.rows
              .first(where: { $0.screen == "acknowledge" }),
          try await sites.workspace(screen: action.screen, id: action.id, values: [:]).status == 200,
          let updated = try await sites.plant(id: plantID).data.first,
          updated.readingSuggestion == nil, updated.nextReminder != nil
    else { throw ConnectionFailure("suggestion review should clear only the reading") }
}

private func checkRecentReadingRetention(_ sites: Sites, siteID: String) async throws {
    guard let link = try await sites.workspace(screen: "site", id: siteID).panel?.rows
              .first(where: { $0.screen == "localRetention" }),
          let retention = try await sites.workspace(screen: link.screen, id: link.id).panel
    else { throw ConnectionFailure("missing local retention settings") }

    let previews = retention.rows.filter { $0.screen == "purgeLocalReadings" }
    guard previews.count == 3 else { throw ConnectionFailure("missing retention periods") }
    for row in previews {
        guard let preview = try await sites.workspace(screen: row.screen, id: row.id).panel,
              preview.isDeletion, preview.action.isEmpty, preview.fields.isEmpty,
              row.route.levelsToClose(in: [link.route, row.route], root: "site") == 1
        else { throw ConnectionFailure("recent readings must not be eligible for deletion") }
    }
}

private func checkStandaloneEquipment(_ sites: Sites, siteID: String) async throws {
    // Use a non-sensor fixture: sensors have no schedule on any platform.
    let values = ["name": "Test light", "kind": "light", "plant": "", "enabled": "true"]
    guard let site = try await sites.workspace(screen: "site", id: siteID).panel,
          let devices = site.rows.first(where: { $0.screen == "devices" }),
          let create = try await sites.workspace(screen: devices.screen, id: devices.id).panel?.rows
              .first(where: { $0.screen == "newDevice" }),
          try await sites.workspace(screen: create.screen, id: create.id, values: values).status == 200,
          let light = try await sites.workspace(screen: devices.screen, id: devices.id).panel?.rows
              .first(where: { $0.screen == "device" && $0.name == "Test light" }),
          let device = try await sites.workspace(screen: light.screen, id: light.id).panel,
          device.rows.contains(where: { $0.screen == "newChannel" })
    else { throw ConnectionFailure("standalone equipment unavailable") }

    let hours = ["start": "08:00", "end": "20:00"]
    let schedule = try await sites.workspace(screen: "schedules", id: siteID)
    let window = try await sites.workspace(screen: "window", id: light.id)
    let save = try await sites.workspace(screen: "window", id: light.id, values: hours)
    #if os(iOS)
    guard !site.rows.contains(where: { $0.screen == "schedules" }),
          !device.rows.contains(where: { $0.screen == "window" }),
          schedule.status == 404, window.status == 404, save.status == 404
    else { throw ConnectionFailure("standalone mobile exposed equipment schedules") }
    #elseif os(macOS)
    guard site.rows.contains(where: { $0.screen == "schedules" && $0.id == siteID }),
          device.rows.contains(where: { $0.screen == "window" && $0.id == light.id }),
          schedule.panel?.rows.contains(where: { $0.screen == "window" && $0.id == light.id }) == true,
          window.status == 200, save.status == 200,
          let stored = try await sites.workspace(screen: "window", id: light.id).panel,
          hours.allSatisfy({ key, value in stored.fields.contains { $0.key == key && $0.value == value } })
    else { throw ConnectionFailure("standalone desktop equipment schedule unavailable") }
    #endif
}

private func checkReminderNavigation(sites: Sites, identifier: String, due: Date) async throws {
    let tap = UNNotificationDefaultActionIdentifier
    var navigation = ReminderNavigation()
    navigation.open(identifier: identifier, action: tap, enabled: false)
    navigation.open(identifier: identifier, action: UNNotificationDismissActionIdentifier, enabled: true)
    navigation.open(identifier: "unrelated", action: tap, enabled: true)
    guard !navigation.isPresented, ReminderPlan.presentation(for: identifier, enabled: false).isEmpty,
          ReminderPlan.presentation(for: "unrelated", enabled: false).contains(.banner),
          ReminderPlan.presentation(for: identifier, enabled: true).contains(.banner)
    else { throw ConnectionFailure("disabled or unrelated notification") }

    navigation.open(identifier: identifier, action: tap, enabled: true)
    guard navigation.isPresented, navigation.repeatTap == 0 else { throw ConnectionFailure("open schedule") }

    var query = ScheduleQuery()
    query.page = 2
    guard try await sites.agenda(page: query.page).data.count == 2 else { throw ConnectionFailure("second page") }
    query.day = due.addingTimeInterval(-172800)
    query.filterByDay = true
    query.history = true
    let filtered = query
    guard query.page == 1, try await sites.agenda(day: query.selectedDay).data.isEmpty
    else { throw ConnectionFailure("day filter") }
    navigation.open(identifier: identifier, action: tap, enabled: true)
    query.revealReminders(editing: true)
    guard navigation.repeatTap == 1, query == filtered else { throw ConnectionFailure("interrupted edit") }

    navigation.open(identifier: identifier, action: tap, enabled: true)
    query.revealReminders(editing: false)
    let visible = try await sites.agenda(day: query.selectedDay, page: query.page)
    guard navigation.repeatTap == 2, !query.history, query.selectedDay == nil, visible.data.count == 20,
          visible.data.allSatisfy({ !$0.isHistory }),
          visible.data.contains(where: { ReminderPlan.prefix + $0.id == identifier })
    else { throw ConnectionFailure("reminder still hidden") }
    query.page = 2
    query.revealReminders(editing: false)
    guard query.page == 1 else { throw ConnectionFailure("reminder page not reset") }
}
