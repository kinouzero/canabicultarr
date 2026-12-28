package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.Workspace
import kotlin.io.encoding.Base64
import kotlin.time.Instant

private val overviewPanels = setOf("guestOverview", "serverOverviewWeek", "serverOverviewMonth")
private val guestHistoryPanels = setOf("guestReadings", "guestReadingReport")

// Export only text and counts that the paired device can read. A peer cannot supply PDF commands,
// filenames, URLs or filesystem paths. Every page goes through the normal live authorization check.
internal suspend fun connectedPanel(
    request: Workspace, now: Long, photo: ByteArray?, read: suspend (Workspace) -> RecordResult,
): RecordResult {
    if (request.screen == "guestOverview" && request.id !in setOf("", "7", "30")) {
        return RecordResult(422, error = "invalidWorkspace")
    }
    val history = request.screen in guestHistoryPanels
    if (!history && request.screen !in overviewPanels) return read(request)
    val query = Workspace(request.screen, request.id)
    if (request.exportFormat.isEmpty()) {
        val result = read(request)
        val panel = result.panel ?: return result
        if (panel.rows.firstOrNull()?.label == "offlineWorkspace") return result
        if (history && panel.rows.none { it.at != null && it.label.isEmpty() }) return result
        return result.copy(panel = panel.copy(canExport = true, reportAsOf = "refresh"))
    }
    if (photo != null || request.exportFormat !in setOf("csv", "pdf") ||
        request.reportLocale !in setOf("en", "fr") ||
        request != query.copy(exportFormat = request.exportFormat, reportAsOf = "refresh", reportLocale = request.reportLocale)
    ) return RecordResult(422, error = "invalidWorkspace")

    val rows = mutableListOf<Row>()
    var first: Panel? = null
    for (page in 1..20) {
        val reply = read(query.copy(page = page))
        if (reply.status != 200 || reply.error != null) return reply
        val panel = reply.panel ?: throw SyncFailure(502)
        if (first == null) first = panel
        if (panel.subject != first.subject) return RecordResult(409, error = "serverChanged")
        rows += panel.rows
        if (!reply.hasNext) break
        if (page == 20) return RecordResult(413, error = "reportTooLarge")
    }
    val panel = checkNotNull(first)
    if (panel.subject.length > 1024 || rows.size > 1100 ||
        rows.any { it.name.length > 1024 || it.detail.length > 1024 || it.label.length > 128 }
    ) return RecordResult(413, error = "reportTooLarge")
    return try {
        val report = ConnectedReport(panel.subject, now, request.exportFormat, history)
        when {
            history -> report.measurements(rows)
            request.screen == "guestOverview" -> report.sharedSite(panel, request.id)
            else -> report.serverSite(rows)
        }
        report.finish()
    } catch (error: LocalFailure) {
        RecordResult(error.status, error = error.code)
    }
}

private class ConnectedReport(
    private val subject: String, private val now: Long, format: String, private val history: Boolean,
) {
    private val csv = if (format == "csv") ReportCsv {} else null
    private val pdf = PdfPages()
    private val title = if (history) "readingHistory" else "siteOverview"

    init { csv?.row("subject", "section", "metric", "name", "value") }

    private fun section(key: String, entries: List<OverviewPdfLine>) {
        if (entries.isEmpty()) return
        if (csv == null) pdf.section(key, entries)
        else for (entry in entries) csv.row(subject, key, entry.label, entry.name, entry.value)
    }

    private fun at(time: Long): String {
        if (time !in -62135596800000L..253402300799999L) throw SyncFailure(502)
        return Instant.fromEpochMilliseconds(time).toString()
    }

    fun measurements(rows: List<Row>) {
        val samples = rows.filter { it.at != null && it.label.isEmpty() }
        val summary = rows.filter { it.label in setOf("measurements", "minimum", "average", "maximum") }
        val count = summary.singleOrNull { it.label == "measurements" }?.name?.toIntOrNull()
        if (samples.isEmpty()) invalid("waitingForValue")
        if (count != samples.size) invalid("serverChanged")
        section("measurements", summary.map { OverviewPdfLine("metric", it.label, value = it.name) })
        section("pdfReadings", samples.map {
            OverviewPdfLine("reading", name = at(checkNotNull(it.at)), value = it.name)
        })
    }

    fun sharedSite(panel: Panel, period: String) {
        for (row in panel.rows) {
            row.locationCounts?.let {
                section("locationReport", listOf(metric("plants", it.total), metric("activePlants", it.active),
                    metric("planned", it.planned), metric("maturation", it.maturation), metric("locationDue", it.due)))
            }
            row.deadlineCounts?.let {
                section("stageDeadlines", listOf(metric("overdue", it.overdue), metric("pdfWeek", it.upcoming)))
            }
            row.activeStrainCount?.let { section("activeStrains", listOf(metric("strains", it))) }
            row.stageDistribution?.let { slices ->
                if (slices.size > 100) throw SyncFailure(502)
                section("stageReport", slices.map {
                    val name = panel.stageNames[it.stage]
                    if (it.stage.length > 128 || (name?.length ?: 0) > 256) throw SyncFailure(502)
                    OverviewPdfLine("metric", if (name == null) it.stage else "", name.orEmpty(), it.count.toString())
                })
            }
        }
        sharedActivity(panel.rows, period)
    }

    private fun sharedActivity(rows: List<Row>, period: String) {
        val samples = rows.mapNotNull { it.dailyActivity }
        if (samples.isEmpty() && period.isEmpty()) return
        val size = if (period == "30") 30 else 7
        val shared = rows.singleOrNull { it.label == "guestSharedActivity" }?.name?.toLongOrNull()
        if (shared == null || shared <= 0 || samples.size != size + 2 ||
            samples.any { it.waterings !in 0..Int.MAX_VALUE.toLong() || it.maintenance !in 0..Int.MAX_VALUE.toLong() ||
                it.transitions !in 0..Int.MAX_VALUE.toLong() }) throw SyncFailure(502)

        val days = samples.drop(2)
        val first = Instant.parseOrNull(days.first().day + "T00:00:00Z")?.toEpochMilliseconds() ?: throw SyncFailure(502)
        fun date(offset: Int) = at(first - offset * STAGE_DAY_MS).take(10)
        if (days.indices.any { days[it].day != date(it) }) throw SyncFailure(502)
        val peak = days.maxOf { it.waterings + it.maintenance + it.transitions }
        fun totals(day: ActivityDay) = listOf(metric("activityWaterings", day.waterings),
            metric("maintenance", day.maintenance), metric("activityTransitions", day.transitions))
        val current = ActivityDay("", days.sumOf { it.waterings }, days.sumOf { it.maintenance },
            days.sumOf { it.transitions }, peak)
        if (samples.first() != current || samples[1].day.isNotEmpty()) throw SyncFailure(502)
        section("guestSharedActivity", listOf(metric("activityPlants", shared),
            OverviewPdfLine("metric", "serverCurrentPeriod", value = date(size - 1) + " – " + date(0)),
            OverviewPdfLine("metric", "serverPreviousPeriod", value = date(size * 2 - 1) + " – " + date(size))))
        section("serverCurrentPeriod", totals(current))
        section("serverPreviousPeriod", totals(samples[1]))
        if (csv == null) pdf.activity(days.map { it.copy(peak = peak) })
        else for (day in days) section("dailyActivity$size", totals(day).map { it.copy(name = day.day) })
    }

    fun serverSite(rows: List<Row>) {
        val metrics = setOf("serverPlantTotal", "serverDashboardActive", "serverDashboardPlanned", "serverDashboardDue",
            "serverWateringDue", "serverLifecycleDue", "serverHarvested", "harvestWeightGrams",
            "serverWateringCount", "serverMaintenanceCount", "serverTransitionCount")
        section(title, rows.filter { it.label in metrics }.map { OverviewPdfLine("metric", it.label, value = it.name) })
        section("stageDeadlines", rows.filter { it.label == "stageDue" && it.at != null }.map {
            OverviewPdfLine("metric", name = it.name, value = at(checkNotNull(it.at)))
        })
        val groups = rows.filter { it.label !in metrics && it.name.isNotEmpty() && it.at == null }
        for ((key, group) in groups.groupBy {
            when (it.screen) {
                "serverDashboardGroup" -> "locationReport"
                "serverStrain" -> "activeStrains"
                else -> "stageReport"
            }
        }) {
            section(key, group.map {
                if (it.detail.isEmpty()) OverviewPdfLine("metric", it.label, value = it.name)
                else OverviewPdfLine("metric", name = it.name, value = it.detail)
            })
        }
    }

    fun finish(): RecordResult {
        val name = "Canabicultarr-" + (if (history) "readings" else "overview") + "-" + at(now).take(10)
        if (csv != null) {
            val file = FileCopy("$name.csv", Base64.encode(csv.bytes()))
            return RecordResult(200, listOf(ExportedDocument(idForRecord(), now, file)))
        }
        val pages = pdf.finish()
        if (pages.isEmpty()) invalid("overviewEmpty")
        return RecordResult(200, overviewPdf = OverviewPdf(subject, now, "$name.pdf", pages, title))
    }
}
