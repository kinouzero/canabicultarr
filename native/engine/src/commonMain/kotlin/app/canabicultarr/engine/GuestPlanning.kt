package app.canabicultarr.engine

import kotlin.time.Instant

// Leave room for adjacent months and UTC conversion inside SQLite's supported years.
private val selectableDates = "0002-01-01".."9998-12-31"

private fun anchor(day: String): Long =
    Instant.parseOrNull(day + "T00:00:00Z")?.toEpochMilliseconds() ?: invalid()

internal fun WorkspaceController.guestPlanning(site: String, device: String): RecordResult? {
    val screen = request.screen
    val span = when (screen) {
        "guestPlanningWeek" -> "week"
        "guestPlanningMonth" -> "month"
        "guestPlanningDay" -> "day"
        else -> return null
    }
    validateRequest()
    val daily = span == "day"
    if (request.save || (!daily && (request.page != 1 || request.search.isNotEmpty()))) invalid()
    if (db.guestHistoryQueries.historySite(device, now).executeAsOneOrNull() != site) missing()
    if (id.isNotEmpty()) {
        if (id.length != 10 || id !in selectableDates) invalid()
        anchor(id)
    }
    val sql = db.guestPlanningQueries
    val step = if (span == "week") "7 days" else "1 $span"
    val (selected, first, previous, next, start, end) =
        sql.planningWindow(id, now, span, "-$step", "+$step").executeAsOne()
    val controls = buildList {
        if (previous in selectableDates) add(link("previousPeriod", screen, previous))
        add(link("today", screen))
        if (next in selectableDates) add(link("nextPeriod", screen, next))
        if (span != "week") add(link("week", "guestPlanningWeek", selected))
        if (span != "month") add(link("month", "guestPlanningMonth", selected))
    }
    val subject = siteName(site) + " · " + if (span == "month") first.take(7) else first
    if (!daily) {
        val totals = sql.planningDays(site, start, end).executeAsList().associate { it.due_day to it.total }
        // UTC only advances civil date labels. All actual deadlines use the host's local bounds.
        val days = (anchor(first) until anchor(next) step STAGE_DAY_MS).mapNotNull { midnight ->
            val day = Instant.fromEpochMilliseconds(midnight).toString().substringBefore('T')
            if (day in selectableDates) Row("connectedDayCount", day, (totals[day] ?: 0L).toString(),
                screen = "guestPlanningDay", id = day) else null
        }
        return RecordResult(200, panel = Panel(if (span == "month") "serverPlanningMonth" else "serverPlanningWeek",
            subject, controls + days))
    }
    val rows = sql.planningEntries(site, start, end, term.removePrefix("#"), limit, offset).executeAsList()
    val entries = rows.take(RECORD_PAGE_SIZE.toInt()).map {
        Row(name = it.title + " #" + it.id.take(8), detail = it.label, at = it.due_at,
            badge = it.stage, warning = it.due_at <= now, screen = "guestPlant", id = it.id)
    }
    val stages = entries.mapTo(mutableSetOf()) { it.badge }
    return RecordResult(200, hasNext = rows.size > RECORD_PAGE_SIZE,
        panel = Panel("serverPlanningDay", subject, controls + entries, searchable = true,
            stageNames = catalog.names.filterKeys { it in stages }, stageIcons = catalog.icons.filterKeys { it in stages }))
}
