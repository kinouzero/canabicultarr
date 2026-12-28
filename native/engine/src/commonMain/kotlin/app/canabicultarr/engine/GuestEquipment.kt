package app.canabicultarr.engine

internal val siteEquipmentActions = setOf("assignSite", "enableEquipment", "disableEquipment")

internal fun WorkspaceController.visibleEquipment(site: String, ids: List<String>): Set<String> =
    if (ids.isEmpty()) emptySet() else db.guestEquipmentQueries.visibleEquipment(site, ids).executeAsList().toSet()

/** Rebuild the exact page under the grant transaction. A guest cannot submit hidden or off-page keys. */
internal fun WorkspaceController.guestEquipment(site: String, local: String): RecordResult {
    val target = when {
        local in siteEquipmentActions -> {
            if (id.isNotEmpty()) invalid()
            site
        }
        local.endsWith("Plant") -> {
            val plant = plants.get(id)
            if (plant.siteId != site || plant.stage == "archived") missing()
            id
        }
        else -> {
            checkGuestTarget(site, (if (local.endsWith("Room")) "r" else "z") + id)
            id
        }
    }
    val query = request.copy(screen = local, id = target, save = false, values = emptyMap())
    val page = WorkspaceController(db, query, now, plants, store, checkCancelled).execute()
    val panel = page.panel ?: missing()
    val choices = panel.fields.filterNot { it.key == "confirm" }
    val allowed = visibleEquipment(site, choices.map { it.key.substringBefore(':') })
    val fields = panel.fields.filter { it.key == "confirm" || it.key.substringBefore(':') in allowed }
        .takeIf { allowed.isNotEmpty() }.orEmpty()
    if (request.save) {
        if (fields.isEmpty() || request.values.keys != fields.map { it.key }.toSet()) invalid("equipmentChanged")
        val values = panel.fields.associate { it.key to (request.values[it.key] ?: "false") }
        val write = query.copy(save = true, values = values)
        return WorkspaceController(db, write, now, plants, store, checkCancelled).execute().copy(hasNext = false)
    }
    val rows = panel.rows.mapNotNull {
        when (it.screen) {
            "" -> it
            in equipmentSelectionScreens -> it.copy(screen = monitorScreen(it.screen))
            else -> null
        }
    }
    return RecordResult(200, hasNext = page.hasNext, panel = Panel(
        monitorScreen(panel.title), panel.subject, rows, fields,
        if (fields.isEmpty()) "" else panel.action, searchable = true,
    ))
}
