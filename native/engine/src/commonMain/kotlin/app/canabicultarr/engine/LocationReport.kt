package app.canabicultarr.engine

internal data class LocationSelection(
    val site: String, val siteName: String, val room: String?, val zone: String?,
) {
    val subject get() = listOfNotNull(siteName, room, zone).joinToString(" › ")
}

// Resolve the current names from stable IDs and verify the entire parent chain.
internal fun WorkspaceController.locationSelection(): LocationSelection {
    val parts = id.split(':')
    val site = parts.first()
    val name = siteName(site)
    if (parts.size == 2 && parts[1] == "site") return LocationSelection(site, name, null, null)
    if (parts.size != 3 || parts[1] !in setOf("zone", "room") || parts[2].isEmpty()) invalid()
    val zone = if (parts[1] == "zone") q.zone(parts[2]).executeAsOneOrNull() ?: missing() else null
    val room = q.room(zone?.room_id ?: parts[2]).executeAsOneOrNull() ?: missing()
    if (room.site_id != site) missing()
    return LocationSelection(site, name, room.name, zone?.name)
}

internal fun WorkspaceController.plantsAtLocation(place: LocationSelection, size: Long, start: Long) =
    db.locationReportQueries.locationPlants(place.site, place.room, place.zone,
        if (request.screen == "locationDue") 1 else 0, now, term.removePrefix("#"), size, start)

internal fun WorkspaceController.locationReport(): Panel {
    if (request.screen == "locationReport") {
        val site = siteName()
        val groups = db.locationReportQueries.locationGroups(now, id, term, limit, offset).executeAsList()
        return paged("locationReport", site, groups.map {
            val counts = PlantCounts(it.total, it.active, it.planned, it.due, it.maturation, it.archived)
            val (label, key) = when {
                it.zone_id != null -> "zone" to "zone:${it.zone_id}"
                it.room_id != null -> "noZone" to "room:${it.room_id}"
                else -> "siteLevel" to "site"
            }
            Row(label, it.room?.let { room -> placeName(room, it.zone) } ?: site,
                screen = "locationPlants", id = "$id:$key", locationCounts = counts)
        })
    }

    val place = locationSelection()
    val dueOnly = request.screen == "locationDue"
    val rows = plantsAtLocation(place, limit, offset).executeAsList().map {
        val strain = it.strain_name.takeIf { strain -> it.name != null && it.name != strain }
        Row(name = "${it.name ?: it.strain_name} #${it.id.take(8)}",
            detail = listOfNotNull(strain, it.label).joinToString(" · "), at = it.due_at,
            badge = it.stage, screen = "plant", id = it.id, warning = it.due_at != null && it.due_at <= now)
    }
    val links = if (dueOnly || term.isNotEmpty() || request.page != 1 || rows.none { it.warning }) emptyList()
        else listOf(link("locationDue", "locationDue", id))
    return paged(if (dueOnly) "locationDue" else "plants", place.subject, rows, links)
}
