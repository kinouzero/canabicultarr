package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.UpdatePlant

private val reminderScreens = setOf("guestReminders", "guestReminderSettings", "guestReminderSources")
private val reminderWindows = listOf(
    Option("-1", "disabled"), Option("0", "guestOverdue"), Option("24", "guestDay"),
    Option("72", "guestThreeDays"), Option("168", "guestWeek"),
)

internal fun WorkspaceController.guestReminders(site: String, device: String): RecordResult? {
    guestPlanning(site, device)?.let { return it }
    val grants = db.sharingQueries
    val screen = request.screen
    if (screen !in reminderScreens && screen !in setOf("guestPoints", "guestSavePoint",
            "guestRestore", "guestRemovePoint")) return null
    validateRequest()
    if (screen in reminderScreens) {
        if (id.isNotEmpty()) invalid()
        val hours = grants.reminderHours(device).executeAsOne()
        val sources = db.guestPermissionsQueries.reminderScope(device).executeAsOneOrNull()
        val manual = sources?.manual ?: 1L
        val cycle = sources?.cycle ?: 1L
        if (screen == "guestReminderSources") {
            val fields = listOf(
                Field("manual", "siteManualAlerts", "toggle", (manual == 1L).toString()),
                Field("cycle", "siteCycleAlerts", "toggle", (cycle == 1L).toString()),
            )
            return result(form("localAlerts", fields, siteName(site), listOf(Row("guestInApp"))) {
                db.guestPermissionsQueries.setReminderScope(device,
                    if (it["manual"] == "true") 1 else 0, if (it["cycle"] == "true") 1 else 0)
            })
        }
        if (screen == "guestReminderSettings") {
            val window = choice("window", "guestWindowLength", reminderWindows, hours.toString(), true)
            return result(form("guestReminderSettings", listOf(window), siteName(site), listOf(
                Row("guestInApp"), link("localAlerts", "guestReminderSources"),
            )) {
                grants.setReminderHours(it.getValue("window").toLong(), device)
            })
        }
        val links = listOf(link("connectedCalendar", "guestPlanningWeek"), link("guestReminderSettings", "guestReminderSettings"))
        if (hours < 0 || (manual == 0L && cycle == 0L)) return result(Panel("guestReminders", siteName(site), links + Row("disabled")))
        val rows = grants.upcoming(site, now + hours * 3_600_000, manual, cycle, term, limit, offset).executeAsList().map {
            Row(name = it.title, detail = it.label, at = it.due_at, warning = it.due_at < now, badge = it.stage,
                screen = "guestPlant", id = it.plant_id)
        }
        return result(paged("guestReminders", siteName(site), rows, links))
    }

    if (screen == "guestPoints") {
        if (id.isNotEmpty()) invalid()
        val rows = grants.restorePoints(device, site, term, limit, offset).executeAsList().map {
            Row(name = it.title, at = it.saved_at, screen = "guestRestore", id = it.plant_id)
        }
        return result(paged("guestPoints", siteName(site), rows, listOf(Row("guestPointHint"))))
    }

    val plant = plants.get(id).takeIf { it.siteId == site && it.stage != "archived" } ?: missing()
    val point = grants.restorePoint(device, id).executeAsOneOrNull()
    if (screen != "guestSavePoint" && point == null) missing()
    val rows = buildList {
        add(Row("guestPointHint"))
        add(Row("guestCurrent", plant.title(), placeName(plant.room.orEmpty(), plant.zone)))
        if (point != null) {
            add(Row("guestSaved", point.name ?: plant.strain, placeName(point.room.orEmpty(), point.zone), point.saved_at))
            if (screen == "guestRestore") add(link("guestRemovePoint", "guestRemovePoint", id))
        }
    }
    return result(form(screen, listOf(Field("confirm", "guestConfirm", "toggle", "false")),
        plant.title(), rows, screen) { values ->
        if (values["confirm"] != "true") invalid()
        when (screen) {
            "guestSavePoint" -> grants.savePoint(device, id, plant.name, plant.room, plant.zone, now)
            "guestRemovePoint" -> grants.removePoint(device, id)
            else -> {
                val saved = point ?: missing()
                plants.update(UpdatePlant(id, saved.name, saved.room, saved.zone), now)
            }
        }
    })
}
