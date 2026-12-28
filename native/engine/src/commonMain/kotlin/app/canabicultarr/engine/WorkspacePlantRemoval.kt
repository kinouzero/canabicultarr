package app.canabicultarr.engine

import app.canabicultarr.db.Impact

private fun Plant.removalKey(impact: Impact) = "$id:" + digest("$this/$impact").take(24)

internal fun WorkspaceController.plantRemovalLink(plant: Plant): Row {
    val impact = db.plantRemovalQueries.impact(plant.id).executeAsOne()
    return Row("serverDeletePlant", screen = "removeLocalPlant", id = plant.removalKey(impact), warning = true)
}

internal fun WorkspaceController.removeLocalPlant(): Panel {
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    val key = id.substringBefore(':')
    val plant = plants.get(key)
    val removal = db.plantRemovalQueries
    val impact = removal.impact(key).executeAsOne()
    if (id != plant.removalKey(impact)) throw LocalFailure(409, "plantRemovalChanged")
    if (impact.has_children) {
        if (request.save) throw LocalFailure(409, "plantRemovalFamily")
        return Panel("serverDeletePlant", plant.title(), listOf(
            Row("plantRemovalFamily", warning = true), link("plantFamily", "family", key),
        ))
    }
    val rows = listOf(
        Row("serverDeletePlantWarning", warning = true),
        Row("journal", detail = impact.entries.toString()),
        Row("reminders", detail = impact.reminders.toString()),
        Row("devices", detail = impact.devices.toString()),
        Row("plantRemovalKept"),
    )
    return form("serverDeletePlant", listOf(Field("confirm", "guestConfirm", "toggle", "false")),
        plant.title(), rows, "serverDeletePlant") { values ->
        if (values["confirm"] != "true") invalid()
        // RecordStore runs the revision check and all related writes in one transaction.
        with(removal) {
            invalidatePlantAccess(plant.siteId)
            invalidateFileAccess(key)
            dropFileGrants(key)
            detachReadings(key)
            detachEquipment(key)
            clearTiles("plant:$key")
            checkCancelled()
            dropSubstrateLinks(key)
            dropRepots(key)
            dropOrigin(key)
            dropPlacement(key)
            dropReminders(key)
            dropStages(key)
            dropLinks(key)
            dropCorrections(key)
            dropEntries(key)
            dropPlant(key)
        }
    }
}
