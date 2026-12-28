package app.canabicultarr.engine

import kotlin.uuid.Uuid

private val guestPresetKinds = mapOf(
    "guestTemplates" to "templates", "guestMeasureTypes" to "measureTypes",
    "guestCareTypes" to "careTypes", "guestEventTypes" to "eventTypes",
)

/** Project the host's catalog without exposing editors, product mappings or plant data. */
internal fun WorkspaceController.guestCatalog(siteId: String, author: String? = null): RecordResult? {
    val screen = request.screen
    val kind = guestPresetKinds[screen]
    if (kind == null && screen !in setOf("guestCatalog", "guestRules", "guestRule", "guestStagePaths", "guestTemplate")) return null
    validateRequest()
    if (request.save) invalid()
    if (kind == null && screen != "guestStagePaths" && (request.page != 1 || request.search.isNotEmpty())) invalid()
    when (screen) {
        "guestRule", "guestStagePaths" -> if (id !in catalog.configurable) missing()
        "guestTemplate" -> if (Uuid.parseOrNull(id) == null) invalid()
        else -> if (id.isNotEmpty()) invalid()
    }

    val site = siteName(siteId)
    return result(when (screen) {
        "guestCatalog" -> Panel("guestCatalog", site, listOf(link("stageSettings", "guestRules")) +
            guestPresetKinds.map { (target, title) -> link(title, target) })
        "guestRules" -> {
            val mode = db.wateringQueries.mode().executeAsOne()
            Panel("stageSettings", site, listOf(Row("wateringMode", badge = wateringModes.first { it.value == mode }.label)) +
                catalog.configurable.map { stage ->
                    val rule = catalog.rules[stage]
                    val days = rule?.days?.takeIf { it > 0 }
                    Row(stage, detail = days?.toString().orEmpty(),
                        badge = rule?.next_stage ?: if (days == null) "noDuration" else "stageDuration",
                        screen = "guestRule", id = stage)
                })
        }
        "guestRule" -> guestRule(siteId, site)
        "guestStagePaths" -> paged("stagePaths", site, db.stagePathsQueries.paths(id, term, limit, offset).executeAsList().map {
            val weight = it.requires_harvest_weight == 1L || needsHarvestWeight(id, it.target)
            Row(if (weight) "requiresHarvestWeight" else "", name = it.name, badge = it.target)
        }, listOf(Row("currentStage", badge = id)))
        "guestTemplate" -> {
            val template = q.preset(id, "templates").executeAsOneOrNull() ?: missing()
            Panel("templates", template.name, listOf(Row("templateText", detail = template.body)))
        }
        else -> {
            val category = checkNotNull(kind)
            guestDefinitions(category, site, author)
        }
    })
}

private fun WorkspaceController.guestRule(siteId: String, site: String): Panel {
    val rule = catalog.rules[id]
    val destination = db.stagePlanQueries.stageDestinations(siteId).executeAsList().firstOrNull { it.stage == id }
    return Panel("stageSettings", site, buildList {
        add(Row("currentStage", badge = id))
        val days = rule?.days?.takeIf { it > 0 }
        add(if (days == null) Row("noDuration") else Row("ruleDays", detail = days.toString()))
        rule?.reminder?.takeIf { it.isNotBlank() }?.let { add(Row("ruleReminder", detail = it)) }
        rule?.next_stage?.let { add(Row("stageDestination", badge = it)) }
        if (destination == null) {
            add(Row("stageMoves", badge = "keepLocation"))
        } else {
            if (q.room(destination.room_id).executeAsOneOrNull()?.site_id != siteId) missing()
            destination.zone_id?.let { if (q.zone(it).executeAsOneOrNull()?.room_id != destination.room_id) missing() }
            add(Row("stageMoves", name = placeName(destination.room, destination.zone)))
        }
        if (canConfigureWatering(id)) {
            val care = catalog.care(id)
            add(Row("watering", badge = if ("wateringPlain" in care) "enabled" else "disabled"))
            rule?.water_ml?.let { add(Row("defaultWaterLiters", detail = it.decimalAmount())) }
            add(Row("defaultFlushDays", detail = (rule?.flush_days ?: defaultFlush(id)).toString()))
            add(Row("maintenance", badge = if ("maintenance" in care) "enabled" else "disabled"))
        }
        add(link("stagePaths", "guestStagePaths", id))
    })
}
