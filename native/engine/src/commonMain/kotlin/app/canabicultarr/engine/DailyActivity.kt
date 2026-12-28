package app.canabicultarr.engine

import app.cash.sqldelight.db.QueryResult
import kotlin.time.Instant
import kotlinx.serialization.json.Json

private const val HOUR_MS = 3_600_000L

// Use UTC only to advance ISO date labels. The client supplies each actual local midnight.
private fun dateAnchor(day: String): Long {
    if (day.length != 10) invalid()
    return Instant.parseOrNull(day + "T00:00:00Z")?.toEpochMilliseconds() ?: invalid()
}

private fun validateDay(anchor: Long, from: Long, until: Long) {
    val margin = 15 * HOUR_MS
    val next = anchor + STAGE_DAY_MS
    if (from !in anchor - margin..anchor + margin || until !in next - margin..next + margin ||
        until - from !in 20 * HOUR_MS..28 * HOUR_MS) invalid()
}

internal fun WorkspaceController.activityPeriod(): ReportPeriod {
    if (request.screen != "activityDay") return reportPeriod(id.substringAfter(':', ""))
    val parts = id.split(':')
    if (parts.size != 4) invalid()
    val day = parts[1]
    val start = parts[2].toLongOrNull() ?: invalid()
    val end = parts[3].toLongOrNull() ?: invalid()
    validateDay(dateAnchor(day), start, end)
    if (start > now) invalid()
    return ReportPeriod(id, "activityDay", start, minOf(now, end - 1), day)
}

private class DailyCounts {
    var waterings = 0L
    var maintenance = 0L
    var transitions = 0L

    fun record(source: String, watering: String?, serverAction: String?) {
        when {
            source == "stage" -> transitions++
            watering != null -> waterings++
            serverAction == null -> maintenance++ // The query excludes plain journal notes.
            else -> {
                val action = Json.decodeFromString<PlantAction>(serverAction)
                when (action.kind) {
                    "watered" -> waterings++
                    "maintained" -> maintenance++
                    "created", "updated" -> Unit
                    else -> if (action.changedStage) transitions++
                }
            }
        }
    }
}

internal fun WorkspaceController.activityDays(
    site: String = id.substringBefore(':'), period: String = id.substringAfter(':', ""),
): List<ActivityDay> {
    val size = when (period) {
        "7" -> 7
        "30" -> 30
        else -> invalid()
    }
    val starts = request.dayStarts
    if (starts.size != size + 1 || starts[size - 1] > now || request.page != 1 || term.isNotEmpty()) invalid()
    val anchor = dateAnchor(request.firstDay)
    for (i in 0 until size) validateDay(anchor + i * STAGE_DAY_MS, starts[i], starts[i + 1])
    val days = List(size) { DailyCounts() }
    // Read only the action metadata and keep one accumulator per day, independent of history size.
    db.activityQueries.dailyEvents(site, starts.first(), minOf(now + 1, starts.last())).execute { cursor ->
        while (cursor.next().value) {
            checkCancelled()
            val index = starts.binarySearch(checkNotNull(cursor.getLong(0)))
            val day = days[if (index >= 0) index else -index - 2]
            day.record(checkNotNull(cursor.getString(3)), cursor.getString(1), cursor.getString(2))
        }
        QueryResult.Value(Unit)
    }.value
    val peak = days.maxOf { it.waterings + it.maintenance + it.transitions }
    return days.mapIndexed { i, counts ->
        val day = Instant.fromEpochMilliseconds(anchor + i * STAGE_DAY_MS).toString().substringBefore('T')
        ActivityDay(day, counts.waterings, counts.maintenance, counts.transitions, peak)
    }
}

internal fun WorkspaceController.dailyActivity(): Panel {
    val site = id.substringBefore(':')
    val name = siteName(site)
    val days = activityDays()
    val summary = ActivityDay("", days.sumOf { it.waterings }, days.sumOf { it.maintenance },
        days.sumOf { it.transitions }, days.first().peak)
    val starts = request.dayStarts
    val rows = buildList {
        add(Row("dailyActivity", dailyActivity = summary))
        for (i in days.indices.reversed()) {
            val day = days[i]
            add(Row(screen = "activityDay", id = "$site:${day.day}:${starts[i]}:${starts[i + 1]}", dailyActivity = day))
        }
    }
    return Panel("dailyActivity" + days.size, name, rows, canExport = true)
}
