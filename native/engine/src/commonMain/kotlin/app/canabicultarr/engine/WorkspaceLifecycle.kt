package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.RecordStage

internal fun needsHarvestWeight(source: String?, target: String) = source == "curing" && target == "maturation"

internal fun String.canonicalGrams(): String? = try {
    stockUnits(decimals = 2, wholeDigits = 10).formattedStock(2)
} catch (_: LocalFailure) {
    null
}

internal fun harvestWeightField(required: Boolean) =
    Field("harvestWeightGrams", "harvestWeightGrams", "number", required = required)

internal const val STAGE_DAY_MS = 86_400_000L

internal fun WorkspaceController.lifecycle(): Panel = when (request.screen) {
    "rules" -> {
        val rules = catalog.rules
        val add = if (catalog.keys.size < MAX_STAGES) listOf(link("newStage", "newStage")) else emptyList()
        val mode = db.wateringQueries.mode().executeAsOne()
        val watering = Row("wateringSettings", badge = wateringModes.first { it.value == mode }.label, screen = "wateringSettings")
        Panel("stageSettings", rows = add + watering + catalog.configurable.map { stage ->
            val rule = rules[stage]
            val days = (rule?.days ?: 0).takeIf { it > 0 }
            Row(label = stage, detail = days?.let { "$it · ${rule?.reminder}" }.orEmpty(),
                badge = rule?.next_stage ?: if (days == null) "noDuration" else "stageDuration",
                screen = "rule", id = stage)
        })
    }
    "plantSettings" -> settings(plants.get(id))
    "lifecycle" -> {
        val plant = plants.get(id)
        val rule = q.rule(plant.stage).executeAsOneOrNull()
        val next = rule?.next_stage ?: when (plant.stage) {
            "germination", "cutting" -> "growth"
            "planned" -> "sowing"
            "sowing" -> "germination"
            "growth" -> "flowering"
            "flowering" -> "hanging_drying"
            "hanging_drying" -> "rack_drying"
            "rack_drying" -> "curing"
            "curing" -> "maturation"
            "maturation" -> "archived"
            else -> null
        }
        if (q.origin(id).executeAsOneOrNull()?.mother == 1L) {
            Panel("plantStage", plant.title(), listOf(link("motherHeld", "plantSettings", id)) + repotRows(plant))
        } else form("plantStage", buildList {
            add(choice("stage", "chooseStage", catalog.except(plant.stage), next, true))
            if (plant.stage == "curing") add(harvestWeightField(required = false))
        }, plant.title(), repotRows(plant) + availablePaths(plant), "recordStage") {
            val weight = it["harvestWeightGrams"]?.takeIf(String::isNotEmpty)
            store.changeStage(RecordStage(id, it.getValue("stage"), harvestWeightGrams = weight))
        }
    }
    "cutting" -> {
        val parent = plants.get(id)
        if (parent.stage != "growth") invalid()
        form("newCutting", listOf(
            Field("name", "plantName"), Field("room", "room", value = parent.room.orEmpty()),
            Field("zone", "zone", value = parent.zone.orEmpty()),
        ), parent.title(), action = "newCutting") { values ->
            val child = plants.create(CreatePlant(parent.siteId, parent.strain, values["name"],
                values["room"], values["zone"]), now).data.single()
            q.originSave(child.id, id, null, 0)
            store.changeStage(RecordStage(child.id, "cutting"))
        }
    }
    "family" -> {
        val plant = plants.get(id)
        val parent = q.origin(id).executeAsOneOrNull()?.parent_id?.let {
            Row(label = "parentPlant", name = plants.get(it).title(), screen = "plant", id = it)
        }
        paged("plantFamily", plant.title(), q.children(id, limit, offset).executeAsList().map {
            Row(name = it.title + " #" + it.id.take(8), badge = it.stage, at = it.created_at, screen = "plant", id = it.id)
        }, listOfNotNull(parent), search = false)
    }
    else -> invalid()
}

internal fun Map<String, String>.duration(): Pair<Long, String> {
    val days = getValue("days").ifEmpty { "0" }.toLongOrNull()?.takeIf { it in 0..9999 }
        ?: invalid("stageRuleInvalid")
    val title = getValue("reminder")
    if (days > 0 && title.isEmpty()) invalid("stageRuleInvalid")
    return days to if (title.isEmpty()) "" else title.label()
}

private fun WorkspaceController.settings(plant: Plant): Panel {
    val stage = records.stagesWithDeadlines(id, 1, 0, ::Stage).executeAsOneOrNull() ?: missing()
    if (stage.stage == "archived") return Panel("plantSettings", plant.title(), listOf(Row(label = "archived")))
    val origin = q.origin(id).executeAsOneOrNull()
    val deadline = q.stageDeadline(stage.id, id).executeAsOneOrNull()
    val days = stage.stageDueAt?.let { (it - stage.startedAt + STAGE_DAY_MS - 1) / STAGE_DAY_MS } ?: 0
    val growth = stage.stage == "growth"
    return form("plantSettings", buildList {
        if (growth) add(Field("mother", "keepMother", "toggle", (origin?.mother == 1L).toString()))
        add(Field("days", "ruleDays", "number", days.toString()))
        add(Field("reminder", "ruleReminder", value = deadline?.label.orEmpty()))
    }, plant.title(), if (growth) listOf(Row(label = "motherHint")) else emptyList()) { values ->
        val mother = values["mother"] == "true"
        if (growth && mother != (origin?.mother == 1L)) {
            q.originSave(id, origin?.parent_id, origin?.seed_movement, if (mother) 1 else 0)
        }
        if (mother || values.getValue("days").ifEmpty { "0" }.toLongOrNull() == 0L) {
            if (stage.stageDueAt != null) records.closeStageReminder(now, stage.id, id)
        } else {
            val (count, label) = values.duration()
            val due = if (stage.stageDueAt != null && count == days) stage.stageDueAt else stage.startedAt + count * STAGE_DAY_MS
            if (due !in 1..RecordStore.MAX_TIME) invalid("invalidStageDeadline")
            if (deadline == null) records.insertReminder(stage.id, id, label, due, now)
            else q.setDeadline(label, due, stage.id, id)
        }
    }
}
