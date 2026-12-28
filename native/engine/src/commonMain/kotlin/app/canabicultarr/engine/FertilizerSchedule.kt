package app.canabicultarr.engine

import app.canabicultarr.db.Fertilizer_period
import app.canabicultarr.db.Products
import app.canabicultarr.db.Stage_rule
import app.canabicultarr.db.Timings

internal const val MAX_PERIODS = 20
private val periodUnits = mapOf("days" to 3650L, "weeks" to 521L, "percent" to 100L)

internal fun defaultFlush(stage: String) = if (stage == "flowering") 14L else 0L

internal fun Map<String, String>.flushDays(): Long? = get("flushDays")?.takeIf { it.isNotBlank() }?.let {
    it.toLongOrNull()?.takeIf { days -> days in 0..3650 } ?: invalid("invalidFlush")
}

internal fun validPeriod(unit: String, start: Long, end: Long?): Boolean {
    val limit = periodUnits[unit] ?: return false
    return start in 0 until limit && (end == null || end in (start + 1)..limit)
}

private fun Timings.duration(): Long? {
    if (mother == 1L || completed_at != null) return null
    return due_at?.let { (it - started_at).coerceAtLeast(0) } ?: days?.takeIf { it > 0 }?.times(STAGE_DAY_MS)
}

internal fun Timings.flushing(at: Long): Boolean {
    val length = duration() ?: return false
    val flush = flush_days ?: defaultFlush(stage)
    return flush > 0 && at - started_at >= (length - flush * STAGE_DAY_MS).coerceAtLeast(0)
}

internal fun Timings.actions(at: Long, rule: Stage_rule?): List<String> {
    val actions = stageCare(stage, rule)
    return if (flushing(at)) actions - "wateringWithFertilizer" else actions
}

private fun Fertilizer_period.offset(value: Long, duration: Long?): Long? = when (unit) {
    "days" -> value * STAGE_DAY_MS
    "weeks" -> value * 7 * STAGE_DAY_MS
    "percent" -> duration?.let { it * value / 100 }
    else -> null
}

internal fun Timings.activeProducts(
    at: Long, lines: List<Products>, periods: List<Fertilizer_period>,
): Map<String, Products> {
    val elapsed = at - started_at
    val length = duration()
    if (elapsed < 0 || flushing(at) || (length != null && elapsed >= length)) return emptyMap()
    val byPeriod = lines.groupBy { it.period_id }
    val selected = byPeriod[null].orEmpty().associateByTo(mutableMapOf()) { it.item_id }
    // A later start takes precedence. Ties follow creation order, including after a restore.
    val active = periods.mapNotNull { period ->
        val start = period.offset(period.lower_bound, length) ?: return@mapNotNull null
        val end = period.upper_bound?.let { period.offset(it, length) }
        if (elapsed >= start && (end == null || elapsed < end)) start to period else null
    }
    for ((_, period) in active.sortedBy { it.first }) {
        for (line in byPeriod[period.id].orEmpty()) selected[line.item_id] = line
    }
    return selected
}

private fun unitLabel(unit: String) = when (unit) {
    "days" -> "fertilizerDays"
    "weeks" -> "fertilizerWeeks"
    else -> "fertilizerPercent"
}

internal fun periodLinks(stage: String, periods: List<Fertilizer_period>): List<Row> = buildList {
    add(Row("fertilizerPeriodHelp"))
    if (periods.size < MAX_PERIODS) add(link("newFertilizerPeriod", "newFertilizerPeriod", stage))
    else add(Row("fertilizerPeriodLimit"))
    for (period in periods) {
        add(Row(name = period.name, label = if (period.name.isEmpty()) "fertilizerPeriod" else "",
            badge = unitLabel(period.unit), detail = "${period.lower_bound} → ${period.upper_bound ?: "…"}",
            screen = "fertilizerPeriod", id = "$stage~${period.id}"))
    }
}

internal fun WorkspaceController.periodForm(stage: String, period: Fertilizer_period?, rows: List<Row>): Panel {
    val fields = buildList {
        add(Field("name", "fertilizerPeriodName", value = period?.name.orEmpty()))
        add(choice("unit", "fertilizerPeriodUnit", periodUnits.keys.map { Option(it, unitLabel(it)) },
            period?.unit ?: "days", true))
        add(Field("start", "fertilizerPeriodStart", "number", (period?.lower_bound ?: 0L).toString(), required = true))
        add(Field("end", "fertilizerPeriodEnd", "number", period?.upper_bound?.toString().orEmpty()))
        if (period != null) add(Field("remove", "removeFertilizerPeriod", "toggle", "false"))
    }
    val hint = if (period == null) "createPeriodHint" else "editPeriodHint"
    return form(request.screen, fields, rows = rows + Row(hint)) { values ->
        val q = db.wateringQueries
        if (period != null && values["remove"] == "true") {
            q.removePeriod(period.id, stage)
            return@form
        }
        val name = values.getValue("name").let { if (it.isEmpty()) "" else it.label(80) }
        val unit = values.getValue("unit")
        val start = values.getValue("start").toLongOrNull() ?: invalid("invalidFertilizerPeriod")
        val end = values.getValue("end").takeIf { it.isNotEmpty() }?.let {
            it.toLongOrNull() ?: invalid("invalidFertilizerPeriod")
        }
        if (!validPeriod(unit, start, end)) invalid("invalidFertilizerPeriod")
        if (period == null) q.addPeriod(idForRecord(), stage, name, unit, start, end)
        else q.editPeriod(name, unit, start, end, period.id, stage)
    }
}
