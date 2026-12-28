package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.Plants

/** A guest receives compact links for the same location groups as the standalone dashboard. */
internal fun WorkspaceController.guestDashboard(site: String): RecordResult {
    if (id.isNotEmpty() || request.save || request.search.isNotEmpty()) invalid()
    val page = plants.list(Plants(site, request.page, filter = "shared", groupByLocation = true, gallery = true), now)
    val visible = page.data.filterIsInstance<Plant>()
    val cards = if (visible.isEmpty()) emptyMap() else
        db.guestDashboardQueries.dashboardCards(site, visible.map { it.id }).executeAsList().associateBy { it.id }
    val subject = siteName(site)
    val counts = StageBreakdown(q.siteStages(now, site).executeAsList().filterNot { it.category == "archived" }).counts
    val rows = buildList {
        add(Row("plants", locationCounts = counts, screen = "guestPlants"))
        add(link("stageDeadlines", "guestStageDeadlines"))
        add(link("guestBatch", "guestBatch"))
        add(link("connectedCalendar", "guestPlanningWeek"))
        add(link("guestReminderSettings", "guestReminderSettings"))
        if (visible.isEmpty()) add(Row("emptyPlants"))
        for ((place, group) in visible.groupBy { PlantLocation(it.room, it.zone) }) {
            val first = group.first()
            val location = cards[first.id] ?: missing()
            val (type, key) = when {
                location.zone_id != null -> "zone" to location.zone_id
                location.room_id != null -> "room" to location.room_id
                else -> "site" to null
            }
            val scope = if (key == null) "site" else "$type:$key"
            val total = first.locationTotal ?: group.size.toLong()
            val name = place.room?.let { placeName(it, place.zone) } ?: subject
            val target = when (type) {
                "room" -> "guestRoom"
                "zone" -> "guestZone"
                else -> "guestLocations"
            }
            add(Row(if (type == "site") "siteLevel" else type, name, total.toString(), screen = target, id = key.orEmpty()))
            add(link("placeChannels", monitorScreen(type + "Channels"), key.orEmpty()))
            for (plant in group) {
                val card = cards[plant.id] ?: missing()
                add(Row(name = plant.title(), detail = card.label.orEmpty(), at = card.due_at, badge = plant.stage,
                    warning = card.due_at?.let { it <= now } == true, screen = "guestPlant", id = plant.id))
            }
            if (total > group.size) add(link("plantGalleryAll", "guestLocationPlants", scope))
        }
    }
    return result(Panel("dashboard", subject, rows)).copy(hasNext = page.hasNext)
}
