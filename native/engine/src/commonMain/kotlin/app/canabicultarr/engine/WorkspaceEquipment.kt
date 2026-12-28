package app.canabicultarr.engine

internal const val EQUIPMENT_LIMIT = 50
internal val equipmentSelectionScreens = setOf(
    "assignSite", "assignRoom", "assignZone", "assignPlant", "detachRoom", "detachZone", "detachPlant",
    "enableEquipment", "disableEquipment",
)

private fun selectionKey(device: String, plant: String?, zone: String?, room: String?, site: String) =
    device + ":" + (plant ?: zone ?: room ?: site)

internal fun WorkspaceController.assignEquipment(): Panel {
    val detach = request.screen.startsWith("detach")
    val plant = if (request.screen.endsWith("Plant")) plants.get(id) else null
    if (plant?.stage == "archived") invalid("invalidLocation")
    val zone = if (request.screen.endsWith("Zone")) q.zone(id).executeAsOneOrNull() ?: missing() else null
    val room = if (zone != null || request.screen.endsWith("Room"))
        q.room(zone?.room_id ?: id).executeAsOneOrNull() ?: missing() else null
    val site = plant?.siteId ?: room?.site_id ?: id
    val name = siteName(site)
    val target = plant?.title() ?: room?.let { placeName(it.name, zone?.name) } ?: name
    val assignments = db.deviceAssignmentQueries
    val enabled = when (request.screen) {
        "enableEquipment" -> 1L
        "disableEquipment" -> 0L
        else -> null
    }
    val title = when {
        enabled != null -> request.screen
        detach -> "detachEquipment"
        else -> "assignEquipment"
    }
    val links = if (request.screen.startsWith("assign") && request.screen != "assignSite" &&
        assignments.assigned(site, "", plant?.id, room?.id, zone?.id, 1, 0).executeAsOneOrNull() != null
    ) listOf(link("detachEquipment", "detach" + request.screen.removePrefix("assign"), id)) else emptyList()

    val choices = if (detach) {
        visiblePage(assignments.assigned(site, term, plant?.id, room?.id, zone?.id, limit, offset).executeAsList()).map {
            Field(it.id, it.kind, "toggle", "false", subject = "${it.name} #${it.id.take(8)}")
        }
    } else {
        val state = enabled?.let { 1L - it } ?: -1L
        visiblePage(assignments.candidates(site, term, state, plant?.id, room?.id, zone?.id, limit, offset).executeAsList()).map {
            val source = it.plant_name ?: it.room?.let { roomName -> placeName(roomName, it.zone) } ?: name
            val key = selectionKey(it.id, it.plant_id, it.zone_id, it.room_id, site)
            Field(key, it.kind, "toggle", "false", subject = "${it.name} #${it.id.take(8)} · $source")
        }
    }
    if (choices.isEmpty()) {
        val empty = when {
            enabled != null -> "noMatchingEquipment"
            detach -> "noEquipmentToDetach"
            else -> "noEquipmentToAssign"
        }
        return Panel(title, target, links + Row(empty), searchable = true)
    }
    val hint = when {
        enabled != null -> Row("equipmentRegistryHint")
        detach -> Row("detachEquipmentHint", name = name)
        else -> Row("assignmentHint", name = target)
    }
    val confirm = detach || enabled != null
    val fields = if (confirm) choices + Field("confirm", "serverConfirm", "toggle", "false") else choices
    // A previous page contributes checked keys only. Validate their identity and source in the same write transaction.
    val extra = request.values.keys - fields.map { it.key }.toSet()
    if ("confirm" in extra || extra.any { request.values[it] != "true" }) invalid("equipmentChanged")
    val submitted = fields + extra.map { Field(it, "devices", "toggle", "false") }
    val action = if (confirm) title else "assignSelection"
    return form(title, submitted, target, links + hint, action) { values ->
        if (confirm && values["confirm"] != "true") invalid()
        val selected = values.filter { (key, value) -> key != "confirm" && value == "true" }.keys
        if (selected.isEmpty()) invalid("chooseEquipment")
        if (selected.size > EQUIPMENT_LIMIT) invalid("equipmentSelectionLimit")
        val ids = selected.map { it.substringBefore(':') }
        val assets = assignments.selectedEquipment(site, ids).executeAsList()
        if (assets.size != selected.size) invalid("equipmentChanged")
        for (asset in assets) {
            val current = selectionKey(asset.id, asset.plant_id, asset.zone_id, asset.room_id, site)
            val attached = asset.plant_id == plant?.id && asset.room_id == room?.id && asset.zone_id == zone?.id
            val eligible = when {
                detach -> attached && asset.id in selected
                enabled != null -> asset.enabled != enabled && current in selected
                else -> !attached && current in selected
            }
            if (!eligible) invalid("equipmentChanged")
        }
        checkCancelled()
        if (enabled != null) {
            assignments.setEnabled(enabled, site, ids)
        } else {
            for (deviceId in ids) {
                checkCancelled()
                q.removePlace(deviceId)
                assignments.assignPlant(if (detach) null else plant?.id, site, deviceId)
                if (!detach && room != null) q.assignPlace(deviceId, room.id, zone?.id)
            }
        }
    }.copy(searchable = true)
}
