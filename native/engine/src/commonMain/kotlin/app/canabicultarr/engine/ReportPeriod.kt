package app.canabicultarr.engine

import kotlin.time.Instant

private val reportPeriods = mapOf("7" to "stockLast7", "30" to "stockLast30", "90" to "stockLast90", "all" to "stockAllTime")

internal data class ReportPeriod(
    val id: String, val title: String, val start: Long, val end: Long, val caption: String = "",
)

private val reportDateInput = Regex("""(\d{4}-\d\d-\d\d)(?:(?:\s+|\.\.)(\d{4}-\d\d-\d\d))?""")

private fun calendarPeriod(input: String): ReportPeriod? {
    val (first, second) = reportDateInput.matchEntire(input)?.destructured ?: return null
    val last = second.ifEmpty { first }
    val start = Instant.parseOrNull("${first}T00:00:00Z")?.toEpochMilliseconds() ?: return null
    val end = Instant.parseOrNull("${last}T23:59:59.999Z")?.toEpochMilliseconds() ?: return null
    if (start > end) return null
    val caption = if (first == last) "$first UTC" else "$first → $last UTC"
    return ReportPeriod("$first..$last", "stockDates", start, end, caption)
}

internal fun WorkspaceController.reportPeriod(key: String): ReportPeriod {
    val title = reportPeriods[key] ?: return calendarPeriod(key) ?: invalid("stockDatesInvalid")
    val start = if (key == "all") 0L else now - key.toLong() * STAGE_DAY_MS
    return ReportPeriod(key, title, start, now)
}

internal fun periodMenu(title: String, subject: String, screen: String, dates: String, id: String = ""): Panel {
    val prefix = if (id.isEmpty()) "" else "$id:"
    return Panel(title, subject, rows = reportPeriods.map { (period, label) ->
        link(label, screen, prefix + period)
    } + link("stockDates", dates, id))
}

internal fun WorkspaceController.datePicker(
    action: String, screen: String, subject: String = "", key: (String) -> String = { it },
): Panel {
    fun day(at: Long) = Instant.fromEpochMilliseconds(at).toString().substringBefore('T')
    val period = calendarPeriod(term)
    return Panel("stockDates", subject, searchable = true, rows = buildList {
        add(Row(label = "stockDatesHint", detail = "${day(now - 6 * STAGE_DAY_MS)} ${day(now)}"))
        if (period != null) {
            add(Row(label = action, name = period.caption, screen = screen, id = key(period.id)))
        } else if (term.isNotEmpty()) {
            add(Row(label = "stockDatesInvalid", warning = true))
        }
    })
}
