package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import kotlin.time.Clock

internal const val MAX_STAGES = 32
internal const val LOCAL_STAGE_PREFIX = "local-"

internal class StageCatalog(
    private val db: ProfileDatabase, private val now: Long = Clock.System.now().toEpochMilliseconds(),
) {
    private val custom = db.customStagesQueries.allStages().executeAsList()
    val names = custom.associate { it.id to it.name }
    val keys = PlantSummary.stages.toMutableList().apply {
        // Positions include the built-in stages. The first and last stay fixed.
        custom.forEach { add(it.position.toInt(), it.id) }
    }
    val configurable = keys.dropLast(1)
    val rules by lazy { db.workspaceQueries.rules().executeAsList().associateBy { it.stage } }
    val icons by lazy { keys.associateWith { stageSymbols.getValue(stageIconKey(it, rules[it])) } }
    val options by lazy {
        keys.map { key ->
            val display = names[key]
            Option(key, if (display == null) key else "", display.orEmpty(), icons.getValue(key))
        }
    }

    fun care(key: String) = stageCare(key, rules[key])
    fun except(key: String) = options.filterNot { it.value == key }

    // A profile-specific key has no meaning in another profile. Share just the visible text.
    fun snapshot(key: String) = names[key] ?: key
    private fun title(key: String?) = key?.takeUnless { it in PlantSummary.stages }?.let(::snapshot)

    fun describe(result: RecordResult, picker: Boolean = false, cardMedia: MediaStore? = null): RecordResult {
        val ids = result.data.filterIsInstance<Plant>().map { it.id }
        val covers = if (cardMedia == null || ids.isEmpty()) emptyMap() else {
            cardMedia.coverPaths(db.dashboardQueries.covers(ids, ::CardPhoto).executeAsList())
        }
        val timing = if (ids.isEmpty()) emptyMap() else db.wateringQueries.timings(ids).executeAsList().associateBy { it.id }
        val milestones = if (ids.isEmpty()) emptyMap() else db.dashboardQueries.milestones(ids).executeAsList().associateBy { it.id }
        val pots = if (ids.isEmpty()) emptyMap() else db.repottingQueries.currentPot(ids).executeAsList().associateBy { it.plant_id }
        val records = result.data.map { row ->
            when (row) {
                is Plant -> {
                    val plan = timing[row.id]
                    val pot = pots[row.id]
                    val history = milestones[row.id]
                    val due = plan?.takeIf { it.completed_at == null }?.due_at
                    val actions = plan?.actions(now, rules[row.stage]) ?: care(row.stage)
                    row.copy(stageName = title(row.stage), nextReminderStageName = title(row.nextReminderStage),
                        stageIcon = icons[row.stage].orEmpty(), careActions = actions,
                        wateringHint = plan?.wateringChoice(actions)?.hint.orEmpty(),
                        coverPath = covers[row.id], currentPot = pot?.caption(), canManagePot = row.canManagePot(pot),
                        sownAt = history?.origin_at?.takeIf { history.origin_stage == "sowing" },
                        cuttingTakenAt = history?.origin_at?.takeIf { history.origin_stage == "cutting" },
                        harvestWeightGrams = history?.harvest_weight_grams,
                        stageDueAt = due,
                        stageIndefinite = due == null && (plan?.mother == 1L || row.stage == "cutting"),
                        sameReminderAsStage = due != null && row.nextReminderStage == row.stage && row.nextDueAt == due,
                        lastWatering = plan?.last_watered_at?.takeIf { "wateringPlain" in actions })
                }
                is Stage -> row.copy(stageName = title(row.stage), stageIcon = icons[row.stage].orEmpty())
                is Reminder -> row.copy(reminderStageName = title(row.reminderStage))
                is ScheduledReminder -> if (row.activityKey == "currentStage") {
                    row.copy(label = snapshot(row.label))
                } else row.copy(reminderStageName = title(row.reminderStage))
                else -> row
            }
        }
        return result.copy(data = records, stageOptions = if (picker) options else emptyList())
    }
}

internal fun WorkspaceController.stageEditor(): Panel {
    val stages = db.customStagesQueries
    val create = request.screen == "newStage"
    if (create && catalog.keys.size >= MAX_STAGES) invalid("stageLimit")
    if (!create && id !in catalog.configurable) invalid("stageChanged")
    val custom = create || id in catalog.names
    if (request.screen == "deleteStage") {
        val name = catalog.names[id] ?: invalid()
        if (stages.inUse(id).executeAsOne()) return Panel("deleteStage", name, listOf(Row(label = "stageInUse")))
        return form("deleteStage", emptyList(), name, listOf(Row(label = "deleteStageHint")), "deleteStage") {
            stages.removeRule(id)
            stages.remove(id)
            reorderStages(catalog.keys - id)
        }
    }

    val rule = if (create) null else catalog.rules[id]
    val key = if (create) LOCAL_STAGE_PREFIX + idForRecord() else id
    val fields = buildList {
        if (custom) {
            add(Field("name", "stageName", value = catalog.names[id].orEmpty(), required = true))
            val previous = if (create) "growth" else catalog.keys[catalog.keys.indexOf(id) - 1]
            add(choice("after", "stageAfter", catalog.except(id).filterNot { it.value == "archived" }, previous, true))
        }
        add(choice("icon", "stageIcon", stageSymbols.map { (code, symbol) ->
            Option(code, "stageIcon_$code", icon = symbol)
        }, stageIconKey(key, rule), true))
        if (canConfigureWatering(key)) {
            val care = stageCare(key, rule)
            add(Field("watering", "watering", "toggle", ("wateringPlain" in care).toString()))
            add(Field("waterLiters", "defaultWaterLiters", "number", rule?.water_ml?.decimalAmount().orEmpty()))
            add(Field("flushDays", "flushDays", "number", (rule?.flush_days ?: defaultFlush(key)).toString()))
            add(Field("maintenance", "maintenance", "toggle", ("maintenance" in care).toString()))
        }
        add(Field("days", "ruleDays", "number", (rule?.days ?: 0L).toString()))
        add(Field("reminder", "ruleReminder", value = rule?.reminder.orEmpty()))
        add(choice("next", "stageDestination", catalog.except(id), rule?.next_stage))
    }
    val rows = buildList {
        if (!create && canConfigureWatering(key)) add(link("wateringProducts", "wateringProducts", id))
        if (!create && canRepot(key)) add(link("stageSubstrates", "stageSubstrates", id))
        if (!create) add(link("stagePaths", "stagePaths", id))
        if (custom && !create) add(link("deleteStage", "deleteStage", id))
    }
    return form(if (create) "newStage" else id, fields, rows = rows) { values ->
        val (days, reminder) = values.duration()
        if (custom) {
            val name = values.getValue("name").label(80)
            if (catalog.names.any { (other, title) -> other != key && title.lowercase() == name.lowercase() } ||
                name.startsWith(LOCAL_STAGE_PREFIX) || name.lowercase() in PlantSummary.stages) invalid("workspaceDuplicate")
            val order = (catalog.keys - key).toMutableList()
            val index = order.indexOf(values.getValue("after")) + 1
            order.add(index, key)
            if (create) stages.add(key, name, name.lowercase(), index.toLong())
            else stages.updateStage(name, name.lowercase(), index.toLong(), key)
            reorderStages(order, key)
        }
        q.ruleSave(key, days, values.getValue("next").ifEmpty { null }, reminder,
            values.getValue("icon"), values.careFlag("watering"), values.careFlag("maintenance"),
            values["waterLiters"]?.takeIf { it.isNotEmpty() }?.careUnits(), values.flushDays())
    }
}

private fun WorkspaceController.reorderStages(order: List<String>, edited: String? = null) {
    order.forEachIndexed { index, key ->
        val name = catalog.names[key]
        if (name != null && key != edited && catalog.keys.indexOf(key) != index) {
            db.customStagesQueries.updateStage(name, name.lowercase(), index.toLong(), key)
        }
    }
}
