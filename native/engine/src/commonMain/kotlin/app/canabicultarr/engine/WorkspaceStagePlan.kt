package app.canabicultarr.engine

private fun WorkspaceController.stageKey() = id.substringAfter(':', "").substringBefore(':')
    .takeIf { it in catalog.configurable } ?: invalid()

internal fun WorkspaceController.strainPlan(): Panel {
    if (request.screen == "strainDurations") {
        return paged("strainDurations", "", records.strains(term, "name", limit, offset, ::localStrain).executeAsList().map {
            Row(name = it.name, screen = "strainPlan", id = it.id)
        })
    }
    val strain = db.localStrainById(id.substringBefore(':'))
    val plans = db.stagePlanQueries
    val overrides = plans.strainRules(strain.id).executeAsList().associateBy { it.stage }
    val defaults = q.rules().executeAsList().associateBy { it.stage }
    if (request.screen == "strainPlan") {
        return Panel("strainDurations", strain.name, catalog.configurable.map { stage ->
            val custom = overrides[stage]
            val days = custom?.days ?: defaults[stage]?.days ?: 0L
            Row(stage, detail = if (days > 0) days.toString() else "",
                badge = if (custom?.days == null) "inheritedDays" else if (days > 0) "stageDuration" else "noDuration",
                screen = "strainRule", id = "${strain.id}:$stage")
        })
    }
    val stage = stageKey()
    val custom = overrides[stage]
    val inherited = defaults[stage]
    return form(stage, buildList {
        add(Field("days", "strainDays", "number", custom?.days?.toString().orEmpty()))
        add(Field("reminder", "ruleReminder", value = custom?.reminder ?: inherited?.reminder.orEmpty()))
        if (canConfigureWatering(stage)) {
            add(Field("flushDays", "strainFlushDays", "number", custom?.flush_days?.toString().orEmpty()))
        }
    }, strain.name, buildList {
        add(Row(label = "inheritedDays", badge = if ((inherited?.days ?: 0) > 0) "stageDuration" else "noDuration",
            detail = inherited?.days?.takeIf { it > 0 }?.toString().orEmpty()))
        if (canConfigureWatering(stage)) {
            add(Row(label = "defaultFlushDays", detail = (inherited?.flush_days ?: defaultFlush(stage)).toString()))
        }
        add(Row("inheritHint"))
    }) { values ->
        plans.removeOverride(strain.id, stage)
        val duration = if (values.getValue("days").isEmpty()) null else values.duration()
        val flush = values.flushDays()
        if (duration != null || flush != null) {
            plans.insertOverride(strain.id, stage, duration?.first, duration?.second, flush)
        }
    }
}

internal fun placeName(room: String, zone: String?) = listOfNotNull(room, zone).joinToString(" › ")

internal fun WorkspaceController.stageMoves(): Panel {
    val site = id.substringBefore(':')
    val title = siteName(site)
    val plans = db.stagePlanQueries
    val targets = plans.stageDestinations(site).executeAsList().associateBy { it.stage }
    if (request.screen == "stageMoves") {
        return Panel("stageMoves", title, catalog.configurable.map { stage ->
            val destination = targets[stage]
            Row(stage, detail = destination?.let { placeName(it.room, it.zone) }.orEmpty(),
                badge = if (destination == null) "keepLocation" else "",
                screen = "moveTargets", id = "$site:$stage")
        })
    }
    val stage = stageKey()
    return chooseLocation(site, stage, title, "moveTargets", "moveTarget", stage in targets, "keepLocation",
        "stageMoves", "moveFutureHint") { room, zone ->
        plans.removeDestination(site, stage)
        if (room != null) plans.insertDestination(site, stage, room, zone)
    }
}

internal fun WorkspaceController.chooseLocation(
    site: String, heading: String, subject: String, browse: String, confirm: String, canClear: Boolean,
    clearLabel: String, selectedLabel: String, hint: String, apply: (String?, String?) -> Unit,
): Panel {
    if (request.screen == browse) {
        val clear = if (canClear) listOf(link(clearLabel, confirm, "$id:clear")) else emptyList()
        val targets = db.stagePlanQueries.availableTargets(site, term, limit, offset).executeAsList()
        return paged(heading, subject, targets.map {
            val target = it.zone_id?.let { zone -> "z$zone" } ?: "r${it.room_id}"
            Row(if (it.zone_id == null) "room" else "zone", placeName(it.room, it.zone),
                screen = confirm, id = "$id:$target")
        }, clear)
    }
    val key = id.substringAfterLast(':')
    val zone = if (key.startsWith("z")) q.zone(key.drop(1)).executeAsOneOrNull() ?: missing() else null
    val room = when {
        key == "clear" && canClear -> null
        zone != null -> q.room(zone.room_id).executeAsOne()
        key.startsWith("r") -> q.room(key.drop(1)).executeAsOneOrNull() ?: missing()
        else -> invalid()
    }
    if (room != null && room.site_id != site) invalid("invalidLocation")
    return form(heading, emptyList(), subject, listOf(
        if (room == null) Row(clearLabel) else Row(selectedLabel, placeName(room.name, zone?.name)),
        Row(hint),
    ), action = "workspaceAction") { apply(room?.id, zone?.id) }
}
