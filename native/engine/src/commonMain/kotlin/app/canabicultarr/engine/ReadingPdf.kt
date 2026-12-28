package app.canabicultarr.engine

import app.canabicultarr.db.HistoryData
import kotlin.math.roundToInt
import kotlin.time.Instant

private const val PDF_READING_LIMIT = 500

// Each plotted point represents one recorded value, oldest first, irrespective of sampling interval.
private fun List<HistoryData>.trend(): List<Int> {
    val low = minOf { it.value_ }
    val span = maxOf { it.value_ } - low
    return asReversed().map {
        if (span == 0.0) 500 else ((it.value_ - low) / span * 1000).roundToInt().coerceIn(0, 1000)
    }
}

internal fun WorkspaceController.exportReadingPdf(): RecordResult {
    if (term.isNotEmpty()) invalid()
    val scope = readingScope()
    val key = scope.channel.id
    val readings = q.historyData(key, scope.from, scope.until, PDF_READING_LIMIT + 1L, 0).executeAsList()
    if (readings.isEmpty()) invalid("waitingForValue")
    if (readings.size > PDF_READING_LIMIT) invalid("pdfReadingsLimit")
    checkCancelled()
    val stats = q.stats(key, scope.from, scope.until).executeAsOne()
    val summary = buildList {
        for ((key, value) in stats.readingValues()) add(OverviewPdfLine("metric", key, value = value))
        if (readings.size > 1) add(OverviewPdfLine("trend", "pdfReadingTrend", bars = readings.trend()))
    }
    // Here the limit counts samples, not repeated headings or summary lines.
    val pages = PdfPages(lineLimit = null)
    pages.section(scope.period?.title ?: "stockAllTime", summary, name = scope.period?.caption.orEmpty())
    val rows = readings.map { reading ->
        checkCancelled()
        val timestamp = Instant.fromEpochMilliseconds(reading.measured_at).toString().removeSuffix("Z").replace('T', ' ')
        val plant = (reading.plant_id ?: reading.former_plant_id)?.let { " · #" + it.take(8) }.orEmpty()
        val badge = if (reading.acknowledged_at != null) "acknowledged" else ""
        OverviewPdfLine("reading", badge, timestamp + plant, reading.value_.toString().removeSuffix(".0"))
    }
    pages.section("pdfReadings", rows, name = scope.channel.unit, split = true)
    val date = Instant.fromEpochMilliseconds(now).toString().take(10)
    val pdf = OverviewPdf(scope.subject, now, "Canabicultarr-readings-" + date + ".pdf", pages.finish(), "readingHistory")
    return RecordResult(200, overviewPdf = pdf)
}
