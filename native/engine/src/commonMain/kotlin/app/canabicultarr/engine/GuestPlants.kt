package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.BatchPlants
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Plants
import app.canabicultarr.engine.RecordRequest.UpdatePlant

private val careScreens = mapOf(
    "guestWater" to "wateringPlain", "guestFertilize" to "wateringWithFertilizer", "guestMaintain" to "maintenance",
)
private val batchScreens = mapOf("guestMove" to "movePlants", "guestTransition" to "stageTransition") + careScreens

private fun placement(plant: Plant? = null) = listOf(
    Field("room", "room", value = plant?.room.orEmpty()), Field("zone", "zone", value = plant?.zone.orEmpty()),
)

private fun WorkspaceController.plantEditor(
    site: String, plant: Plant?, device: String, privileges: Set<GuestPrivilege>,
): Panel {
    val fields = buildList {
        if (plant == null) add(Field("strain", "strain", required = true))
        add(Field("name", "plantName", value = plant?.name.orEmpty()))
        if (plant == null) add(Field("quantity", "batchQuantity", "number", "1", required = true))
        addAll(placement(plant))
    }
    return form(if (plant == null) "addPlant" else "editPlant", fields, plant?.title() ?: siteName(site)) { v ->
        if (plant == null) {
            val title = v.getValue("strain").label()
            val newStrain = GuestPrivilege.STRAINS in privileges && records.strainByKey(title.lowercase()).executeAsOneOrNull() == null
            val created = plants.create(CreatePlant(site, title, v["name"], v["room"], v["zone"],
                v.getValue("quantity").toIntOrNull() ?: invalid("invalidBatch")), now).data.filterIsInstance<Plant>()
            if (newStrain) claimStrain(device, created.first().strainId)
            if (GuestPrivilege.REMOVAL in privileges) {
                for (p in created) db.guestPermissionsQueries.ownPlant(p.id, device, plantRemovalLink(plants.get(p.id)).id)
            }
        } else {
            plants.update(UpdatePlant(plant.id, v["name"], v["room"], v["zone"]), now)
        }
    }
}

private fun WorkspaceController.pageOfPlants(site: String) = plants.list(Plants(site, request.page, request.search, filter = "shared"), now)

private fun WorkspaceController.selection(site: String, selected: Plant?): Pair<List<Field>, Boolean> {
    if (selected != null) return emptyList<Field>() to false
    val page = pageOfPlants(site)
    val fields = page.data.filterIsInstance<Plant>().map {
        Field("plant_" + it.id, "plantLabel", "toggle", "false", subject = it.title())
    }
    return fields to page.hasNext
}

private fun WorkspaceController.batchAction(
    site: String, device: String, managed: Set<String>, plant: Plant?, attachment: String?,
): RecordResult {
    val (fields, next) = selection(site, plant)
    val ids = if (plant != null) listOf(plant.id) else fields.map { it.key.removePrefix("plant_") }
    val kind = careScreens[request.screen]
    if (plant == null && !request.save && ids.isEmpty()) {
        return RecordResult(200, hasNext = next, panel = Panel("selectPlants", siteName(site), searchable = true))
    }
    if (kind != null) {
        // A single plant uses the standard care editor. A batch editor builds its common fields
        // from the eligible plants on the current page and rechecks the exact selection on save.
        val eligible = db.wateringQueries.timings(ids).executeAsList()
            .filter { kind in it.actions(now, catalog.rules[it.stage]) }.map { it.id }.toSet()
        val toggles = fields.filter { it.key.removePrefix("plant_") in eligible }
        val checked = if (plant != null) ids else toggles.filter { request.values[it.key] == "true" }
            .map { it.key.removePrefix("plant_") }
        if (eligible.isEmpty() || (request.save && checked.isEmpty())) {
            if (request.save || plant != null) invalid("batchCareIneligible")
            return RecordResult(200, hasNext = next, panel = Panel(kind, siteName(site),
                listOf(Row("batchCareIneligible")), searchable = true))
        }
        val keys = toggles.map { it.key }.toSet()
        if (request.save && keys.any { request.values[it] !in setOf("false", "true") }) invalid("batchChanged")
        val templates = if (plant != null && canReadHistory(device, plant.id)) guestTemplateOptions() else emptyList()
        var values = request.values - keys
        if (request.save && "template" in values) {
            if (plant == null || templates.isEmpty()) missing()
            val key = values.getValue("template")
            values = values - "template"
            if (key.isNotEmpty()) {
                val comment = guestComment(site, device, plant.id, key, "", values["note"].orEmpty())
                values = values + ("note" to comment)
            }
        }
        val scoped = request.copy(screen = kind, id = site, plantIds = if (request.save) checked else eligible.toList(),
            values = values)
        val care = WorkspaceController(db, scoped, now, plants, store, checkCancelled)
        val panel = care.batchCare(managed, usePresets = plant != null, attachment = attachment)
        if (!request.save && templates.isNotEmpty() && panel.fields.isNotEmpty()) {
            return care.result(panel.copy(fields = panel.fields + choice("template", "chooseTemplate", templates)))
        }
        if (plant != null || request.save) return care.result(panel)
        val hints = panel.rows.filter { it.label.isNotEmpty() && it.label != "selectedPlants" }
        return RecordResult(200, hasNext = next, panel = panel.copy(
            fields = if (panel.fields.isEmpty()) emptyList() else toggles + panel.fields, rows = hints, searchable = true))
    }
    val moving = request.screen == "guestMove"
    val parameters = if (moving) placement() else listOf(choice("stage", "chooseStage", catalog.options, required = true))
    val panel = form(batchScreens.getValue(request.screen), fields + parameters, plant?.title() ?: siteName(site)) { v ->
        val checked = if (plant != null) ids else ids.filter { v["plant_$it"] == "true" }
        if (checked.isEmpty()) invalid("batchChanged")
        store.batch(BatchPlants(site, checked, if (moving) "move" else "stage", v["room"], v["zone"], v["stage"]))
    }
    return result(panel.copy(searchable = plant == null)).copy(hasNext = !request.save && next)
}

private val stageScreens = mapOf(
    "guestTransition" to "lifecycle", "guestApplyPath" to "applyStagePath",
    "guestPlantSettings" to "plantSettings", "guestCutting" to "cutting",
    "guestRepot" to "repot", "guestReturnPot" to "returnPot",
)

private fun WorkspaceController.guestRepotRows(plant: Plant, device: String, managed: Set<String>) =
    if (guestRepotStock(plant, device, managed) == null) emptyList() else repotRows(plant, guest = true)

private fun WorkspaceController.plantStage(plant: Plant, device: String, managed: Set<String>): RecordResult {
    val scoped = request.copy(screen = stageScreens.getValue(request.screen))
    val controller = WorkspaceController(db, scoped, now, plants, store, checkCancelled)
    if (scoped.screen == "repot" || scoped.screen == "returnPot") {
        controller.validateRequest()
        if (request.page != 1 || request.search.isNotEmpty()) invalid()
        val stock = guestRepotStock(plant, device, managed) ?: missing()
        return controller.result(controller.repot(stock))
    }
    val result = controller.execute()
    val panel = result.panel ?: return result
    if (scoped.screen != "lifecycle") return result
    // Replace standalone pot details and actions with the device's authorized inventory only.
    val rows = guestRepotRows(plant, device, managed) + panel.rows.mapNotNull { row ->
        when {
            row.label == "currentStage" -> row
            row.screen == "applyStagePath" -> row.copy(screen = "guestApplyPath")
            row.screen == "plantSettings" -> row.copy(screen = "guestPlantSettings")
            else -> null
        }
    }
    return result.copy(panel = panel.copy(rows = rows))
}

internal fun WorkspaceController.guestPlants(
    site: String, device: String, managed: Set<String>, attachment: String? = null,
    privileges: Set<GuestPrivilege> = emptySet(),
): RecordResult? {
    if (request.screen !in batchScreens && request.screen !in stageScreens && request.screen !in setOf(
            "guestPlants", "guestPlant", "guestNewPlant", "guestEditPlant", "guestBatch",
        )) return null
    val plantId = when (request.screen) {
        "guestApplyPath", "guestRepot", "guestReturnPot" -> id.substringBefore(':')
        else -> id
    }
    val plant = if (plantId.isEmpty()) null else plants.get(plantId).takeIf { it.siteId == site && it.stage != "archived" } ?: missing()
    if (plant != null && request.screen in stageScreens) return plantStage(plant, device, managed)
    if (request.screen in batchScreens) return batchAction(site, device, managed, plant, attachment)
    return when (request.screen) {
        "guestPlants" -> {
            if (plant != null || request.save) invalid()
            val page = pageOfPlants(site)
            val rows = buildList {
                add(link("addPlant", "guestNewPlant"))
                add(link("guestBatch", "guestBatch"))
                for (p in page.data.filterIsInstance<Plant>()) {
                    add(Row(name = p.title(), detail = listOfNotNull(p.room, p.zone).joinToString(" › "),
                        badge = p.stage, screen = "guestPlant", id = p.id))
                }
            }
            result(Panel("plants", siteName(site), rows, searchable = true)).copy(hasNext = page.hasNext)
        }
        "guestNewPlant" -> {
            if (plant != null) invalid()
            result(plantEditor(site, null, device, privileges))
        }
        "guestEditPlant" -> result(plantEditor(site, plant ?: invalid(), device, privileges))
        "guestBatch" -> result(Panel("guestBatch", siteName(site), batchScreens.map { (screen, label) -> link(label, screen) }))
        else -> {
            if (plant == null) invalid()
            val actions = db.wateringQueries.timings(listOf(id)).executeAsOneOrNull()?.actions(now, catalog.rules[plant.stage]).orEmpty()
            result(Panel("plantLabel", plant.title(), buildList {
                add(Row("strain", plant.strain, listOfNotNull(plant.room, plant.zone).joinToString(" › "),
                    badge = plant.stage, screen = "guestStrain", id = plant.strainId))
                plant.stageStartedAt?.let { add(Row("stageSince", at = it)) }
                val current = db.guestDashboardQueries.dashboardCards(site, listOf(id)).executeAsOne()
                current.due_at?.let { add(Row("nextReminder", detail = current.label.orEmpty(), at = it, warning = it <= now)) }
                add(link("editPlant", "guestEditPlant", id))
                if (canReadHistory(device, id)) {
                    records.latestHarvestWeight(id).executeAsOneOrNull()?.let { add(Row("harvestWeightGrams", detail = it)) }
                    add(link("plantHistory", "guestPlantHistoryPeriods", id))
                    add(link("useTemplate", "guestUseTemplate", id))
                    if (q.presets("templates", "", 1, 0).executeAsOneOrNull() != null) {
                        add(link("templatePreviews", "guestTemplatePreviews", id))
                    }
                }
                add(link("guestSavePoint", "guestSavePoint", id))
                for ((screen, label) in careScreens) if (label in actions) add(link(label, screen, id))
                add(link("stageTransition", "guestTransition", id))
                addAll(guestRepotRows(plant, device, managed))
                add(link("plantSettings", "guestPlantSettings", id))
                if (plant.stage == "growth") add(link("newCutting", "guestCutting", id))
                add(link("devices", "guestPlantDevices", id))
                add(link("measurements", "guestPlantMeasurements", id))
                add(link("readingSuggestions", "guestPlantSuggestions", id))
                if (GuestPrivilege.REMOVAL in privileges) guestRemoval(site, device, plant)?.let { add(it) }
            }))
        }
    }
}
