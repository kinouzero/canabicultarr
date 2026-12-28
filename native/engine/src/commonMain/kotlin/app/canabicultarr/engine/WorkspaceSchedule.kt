package app.canabicultarr.engine

private fun String.minuteOfDay(): Long {
    if (!matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) invalid("windowInvalid")
    return take(2).toLong() * 60 + takeLast(2).toLong()
}

internal fun Long.clockTime() = (this / 60).toString().padStart(2, '0') + ":" + (this % 60).toString().padStart(2, '0')

/** An offline plan is never a queued hardware command. Store wall times, independent of DST. */
internal fun WorkspaceController.equipmentSchedule(): Panel {
    if (request.screen == "schedules") {
        val assets = q.siteSchedule(id, term, limit, offset).executeAsList()
        return paged("equipmentSchedule", siteName(), assets.map { asset ->
            val start = asset.start_minute
            val end = asset.end_minute
            val badge = when {
                asset.enabled == 0L -> "disabled"
                start == null || end == null -> "noWindow"
                start < end -> "windowToday"
                else -> "windowOvernight"
            }
            val detail = if (start == null || end == null) "" else "${start.clockTime()} – ${end.clockTime()}"
            Row(asset.kind, asset.name, detail, badge = badge, screen = "window", id = asset.id)
        }, if (assets.isEmpty()) listOf(link("addDevice", "newDevice", id)) else emptyList())
    }
    val asset = q.asset(id).executeAsOneOrNull() ?: missing()
    if (asset.kind == "sensor") invalid()
    val schedule = q.windowForAsset(id).executeAsOneOrNull()
    return form("scheduleWindow", listOf(
        Field("start", "windowStart", value = schedule?.start_minute?.clockTime().orEmpty()),
        Field("end", "windowEnd", value = schedule?.end_minute?.clockTime().orEmpty()),
    ), asset.name, listOf(Row(label = "scheduleLocalOnly"), Row(label = "windowHint"))) { values ->
        val start = values.getValue("start")
        val end = values.getValue("end")
        when {
            start.isEmpty() && end.isEmpty() -> q.clearWindow(id)
            start == end -> invalid("windowInvalid")
            else -> q.setWindow(id, start.minuteOfDay(), end.minuteOfDay())
        }
    }
}
