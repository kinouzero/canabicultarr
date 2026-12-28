package app.canabicultarr.engine

import kotlin.math.abs
import kotlin.math.round

private fun Double.sampleText(unit: String, mean: Boolean = false): String {
    val display = if (mean && abs(this) in 0.001..1e12) round(this * 1000) / 1000 else this
    return display.toString().removeSuffix(".0") + " " + unit
}

internal fun WorkspaceController.guestChannelHistory(site: String): Panel {
    if (request.save || (request.screen != "readingDates" && request.search.isNotEmpty())) invalid()
    val key = id.substringBefore(':')
    val channel = q.channel(key).executeAsOneOrNull() ?: missing()
    val asset = q.asset(channel.asset_id).executeAsOneOrNull() ?: missing()
    if (asset.site_id != site) missing()
    asset.plant_id?.let {
        val plant = plants.get(it)
        if (plant.siteId != site || plant.stage == "archived") missing()
    }
    val subject = "${asset.name} · ${channel.name} (${channel.unit})"
    when (request.screen) {
        "readingPeriods" -> {
            val menu = periodMenu("readingHistory", subject, "readingReport", "readingDates", key)
            return menu.copy(rows = listOf(link("serverTrendDay", "readingReport", "$key:1")) + menu.rows)
        }
        "readingDates" -> return datePicker("viewReadings", "readingReport", subject) { "$key:$it" }
    }
    val period = when (val suffix = id.substringAfter(':', "")) {
        "" -> if (request.screen == "readingReport") invalid() else null
        "1" -> ReportPeriod(suffix, "serverTrendDay", now - STAGE_DAY_MS, now)
        else -> reportPeriod(suffix)
    }
    val start = period?.start ?: 0L
    val end = minOf(now, period?.end ?: now)
    val source = db.guestChannelHistoryQueries
    val samples = source.guestSamples(key, asset.plant_id, start, end, limit, offset).executeAsList()
    val summary = buildList {
        if (request.page != 1) return@buildList
        add(link("choosePeriod", "readingPeriods", key))
        if (samples.isEmpty()) {
            add(Row("serverNoSamples"))
            return@buildList
        }
        val stats = source.guestStats(key, asset.plant_id, start, end).executeAsOne()
        val low = checkNotNull(stats.lowest)
        val high = checkNotNull(stats.highest)
        add(Row("measurements", stats.samples.toString()))
        add(Row("minimum", low.sampleText(channel.unit)))
        add(Row("average", checkNotNull(stats.mean).sampleText(channel.unit, mean = true)))
        add(Row("maximum", high.sampleText(channel.unit)))

        // Aggregate the whole period independently of the visible page. Keep gaps empty.
        val all = period == null || period.id == "all"
        val from = if (all) checkNotNull(stats.first_at) else start
        val to = if (all) checkNotNull(stats.last_at) else checkNotNull(period).end
        val span = to - from + 1
        val count = when (period?.id) {
            "7" -> 7
            "30" -> 30
            else -> minOf(24L, span).toInt()
        }
        // An inclusive sample at "now" belongs to the last hour/day, without shifting earlier boundaries.
        val boundary = if (period?.id in setOf("1", "7", "30")) to else to + 1
        val width = (boundary - from + count - 1) / count
        val means = source.guestTrend(from, boundary, width, key, asset.plant_id, end).executeAsList()
            .associate { it.bucket to it.sample }
        val series = List(count) { index ->
            means[index.toLong()]?.let { if (low == high) 0.5 else ((it - low) / (high - low)).coerceIn(0.0, 1.0) }
        }
        val label = when (period?.id) {
            "1" -> "serverHourlyTrend"
            "7", "30" -> "serverDailyTrend"
            else -> "readingTrend"
        }
        add(Row(label, detail = "${low.sampleText(channel.unit)} – ${high.sampleText(channel.unit)}", readingTrend = series))
        add(Row("serverPeriodStart", at = from))
        add(Row("serverPeriodEnd", at = to))
    }
    val title = listOf(subject, period?.caption.orEmpty()).filter(String::isNotEmpty).joinToString(" · ")
    return paged(period?.title ?: "readingHistory", title, samples.map {
        Row(name = it.reading_value.sampleText(channel.unit), at = it.measured_at,
            badge = if (it.acknowledged_at == null) "" else "acknowledged")
    }, summary, search = false)
}
