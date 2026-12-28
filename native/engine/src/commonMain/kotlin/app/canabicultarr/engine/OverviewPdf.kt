package app.canabicultarr.engine

import app.canabicultarr.db.Local_channels
import kotlin.time.Instant
import kotlinx.serialization.Serializable

@Serializable
data class OverviewPdf(
    val site: String, val createdAt: Long, val filename: String, val pages: List<List<OverviewPdfLine>>,
    val title: String = "siteOverview",
)

@Serializable
data class OverviewPdfLine(
    val kind: String, val label: String = "", val name: String = "", val value: String = "",
    val bars: List<Int> = emptyList(),
)

private const val PAGE_LINES = 23
private const val MAX_LINES = 500

// Keep small sections together and repeat the context when a chart spans multiple pages.
internal class PdfPages(private val lineLimit: Int? = MAX_LINES) {
    private val pages = mutableListOf<MutableList<OverviewPdfLine>>()
    private var lines = 0

    fun finish(): List<List<OverviewPdfLine>> {
        // Avoid leaving a single short section on the last sheet.
        if (pages.size > 1) {
            val last = pages.last()
            val previous = pages[pages.lastIndex - 1]
            while (last.size < 8) {
                val split = previous.indexOfLast { it.kind == "heading" }
                if (split < 8 || previous.size - split > 11 || previous[split].label == last.first().label) break
                val section = previous.subList(split, previous.size)
                last.addAll(0, section)
                section.clear()
            }
        }
        return pages
    }

    fun section(
        label: String, content: List<OverviewPdfLine>, legend: Boolean = false, name: String = "",
        split: Boolean = false,
    ) {
        val header = listOf(OverviewPdfLine("heading", label, name)) +
            if (legend) listOf(OverviewPdfLine("legend")) else emptyList()
        val capacity = PAGE_LINES - header.size
        // A split activity chart needs space for its three totals and at least three dates.
        val minimum = if (!split && content.size <= capacity) content.size else if (legend) 6 else minOf(3, content.size)
        if (pages.isEmpty() || pages.last().size + minimum > capacity) pages.add(mutableListOf())
        var start = 0
        while (start < content.size) {
            val page = pages.last()
            var end = minOf(content.size, start + capacity - page.size)
            if (split && content.size - end in 1..4 && end - start >= 10) end = content.size - 5
            lines += header.size + end - start
            if (lineLimit != null && lines > lineLimit) invalid("pdfTooLarge")
            page.addAll(header)
            page.addAll(content.subList(start, end))
            start = end
            if (start < content.size) pages.add(mutableListOf())
        }
    }
}

internal fun metric(label: String, value: Long) = OverviewPdfLine("metric", label, value = value.toString())

// Cumulative rounding keeps the stacked segments within one chart width.
private fun widths(maximum: Long, vararg values: Long): List<Int> {
    var total = 0L
    var previous = 0
    return values.map {
        total += it
        val end = if (maximum == 0L) 0 else (total * 1000 / maximum).toInt()
        (end - previous).also { previous = end }
    }
}

private fun bar(count: Long, total: Long, label: String = "", name: String = "") =
    OverviewPdfLine("bar", label, name, count.toString(), widths(total, count))

private fun channelRows(label: String, channels: List<Local_channels>) = buildList {
    add(metric(label, channels.size.toLong()))
    for (channel in channels) {
        val name = listOf(channel.asset, channel.name, channel.unit).filter { it.isNotBlank() }.joinToString(" · ")
        val value = channel.value_
        if (value == null) add(OverviewPdfLine("metric", "serverReadingsMissing", name, "—"))
        else add(OverviewPdfLine("metric", name = name, value = value.toString().removeSuffix(".0")))
    }
}

internal fun PdfPages.activity(days: List<ActivityDay>) {
    val content = buildList {
        add(metric("activityWaterings", days.sumOf { it.waterings }))
        add(metric("maintenance", days.sumOf { it.maintenance }))
        add(metric("activityTransitions", days.sumOf { it.transitions }))
        for (day in days) {
            val values = listOf(day.waterings, day.maintenance, day.transitions)
            add(OverviewPdfLine("day", name = day.day, value = values.joinToString(" / "),
                bars = widths(day.peak, day.waterings, day.maintenance, day.transitions)))
        }
    }
    section("dailyActivity" + days.size, content, legend = true)
}

// Both exports take their order, scope and hidden sections from the same saved layout.
internal fun WorkspaceController.overviewContent(
    limit: Long, section: (String, List<OverviewPdfLine>) -> Unit, activity: (List<ActivityDay>) -> Unit,
): String {
    if (term.isNotEmpty()) invalid()
    val panel = overview()
    if (!panel.canExport) invalid("overviewEmpty")
    val hasActivity = panel.rows.any { it.screen == "sitePeriods" }
    if (!hasActivity && (request.firstDay.isNotEmpty() || request.dayStarts.isNotEmpty())) invalid()
    for (row in panel.rows) {
        checkCancelled()
        val key = row.label
        when (key) {
            "locationReport" -> {
                val counts = checkNotNull(row.locationCounts)
                val lines = listOf(metric("plants", counts.total), metric("activePlants", counts.active),
                    metric("planned", counts.planned), metric("maturation", counts.maturation),
                    metric("archived", counts.archived), metric("locationDue", counts.due))
                val groups = db.locationReportQueries.locationGroups(now, id, "", limit, 0).executeAsList()
                section(key, lines + groups.map {
                    val room = it.room
                    if (room == null) bar(it.total, counts.total, label = "sitePlants")
                    else bar(it.total, counts.total, name = placeName(room, it.zone))
                })
            }
            "stageDeadlines" -> {
                val counts = checkNotNull(row.deadlineCounts)
                section(key, listOf(metric("overdue", counts.overdue), metric("pdfWeek", counts.upcoming)))
            }
            "harvestReport" -> section(key, listOf(metric("pdfWeighed", checkNotNull(row.harvestCount)),
                OverviewPdfLine("metric", "harvestWeightGrams", value = row.detail)))
            "activeStrains" -> {
                val strains = db.strainReportQueries.activeStrains(id, "", limit, 0).executeAsList()
                section(key, listOf(metric("strains", checkNotNull(row.activeStrainCount))) +
                    strains.map { bar(it.active, it.plants, name = it.name) })
            }
            "stageReport" -> {
                val slices = checkNotNull(row.stageDistribution)
                val active = slices.sumOf { it.count }
                section(key, listOf(metric("activePlants", active)) + slices.map {
                    val custom = catalog.names[it.stage]
                    if (custom == null) bar(it.count, active, label = it.stage)
                    else bar(it.count, active, name = custom)
                })
            }
            "journal" -> section(key, listOf(OverviewPdfLine("metric", "activityEntries", value = row.name)))
            "activityReport" -> activity(activityDays(id, (request.dayStarts.size - 1).toString()))
            "locations" -> {
                val counts = db.siteQueries.siteLocationCounts(id).executeAsOne()
                section(key, listOf(metric("pdfRooms", counts.rooms), metric("zonesList", counts.zones)))
            }
            "measurements" -> {
                val counts = db.siteQueries.siteChannelCounts(id).executeAsOne()
                section(key, listOf(metric("channels", counts.channels), metric("pdfMeasured", counts.measured)))
            }
            "readingSuggestions" -> section(key, channelRows("pdfChecks",
                db.suggestionsQueries.suggestions(id, now - READING_FRESHNESS_MS, now, "", limit, 0).executeAsList()))
            "alerts" -> section(key, channelRows("pdfOpenAlerts",
                db.channelAlertsQueries.openAlerts(id, now, "", limit, 0).executeAsList().map {
                    val channel = it.asChannel()
                    if (it.missing_at != null && it.missing_at <= now) channel.copy(value_ = null) else channel
                }))
        }
    }
    return panel.subject
}

internal fun WorkspaceController.exportOverviewPdf(): RecordResult {
    val pages = PdfPages()
    val site = overviewContent(MAX_LINES + 1L, { key, lines -> pages.section(key, lines) }, pages::activity)
    checkCancelled()
    val date = Instant.fromEpochMilliseconds(now).toString().take(10)
    val pdf = OverviewPdf(site, now, "Canabicultarr-overview-" + date + ".pdf", pages.finish())
    return RecordResult(200, overviewPdf = pdf)
}
