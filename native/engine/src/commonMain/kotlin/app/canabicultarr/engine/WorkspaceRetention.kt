package app.canabicultarr.engine

import app.canabicultarr.db.OldReadings

private val retentionPeriods = mapOf(30 to "keepReadings30", 90 to "keepReadings90", 365 to "keepReadings365")

private class RetentionPreview(val days: Int, val asOf: Long) {
    val cutoff = asOf - days * STAGE_DAY_MS
    var count = 0L
    var receipts = 0L
    private var revision = ""

    fun include(rows: List<OldReadings>) {
        if (rows.isEmpty()) return
        count += rows.size
        receipts += rows.count { it.acknowledged_at != null }
        revision = digest(revision + rows.joinToString { "${it.id}:${it.measured_at}:${it.acknowledged_at}" })
    }

    fun key(site: String) = "$site:$asOf:$days:${revision.take(24)}"
}

// The preview and confirmation use the same fixed time, even across a day boundary.
private fun WorkspaceController.retentionScan(site: String, asOf: Long, purgeBefore: Long? = null): List<RetentionPreview> {
    val queries = db.readingRetentionQueries
    val previews = retentionPeriods.keys.map { RetentionPreview(it, asOf) }
    var cursor = 0L
    while (true) {
        checkCancelled()
        val rows = queries.oldReadings(cursor, purgeBefore ?: previews.first().cutoff, site).executeAsList()
        if (rows.isEmpty()) break
        cursor = rows.last().position
        if (purgeBefore == null) {
            for (preview in previews) preview.include(rows.filter { it.measured_at < preview.cutoff })
        } else {
            val ids = rows.map { it.id }
            queries.clearReceipts(ids)
            check(queries.clearReadings(ids).value == ids.size.toLong())
        }
    }
    return previews
}

internal fun WorkspaceController.localRetention(): Panel {
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    if (request.screen == "localRetention") {
        if (request.save) invalid()
        return Panel("serverData", siteName(), listOf(Row("localRetentionHint")) + retentionScan(id, now).map {
            Row(retentionPeriods.getValue(it.days), detail = it.count.toString(), screen = "purgeLocalReadings", id = it.key(id))
        })
    }

    val site = id.substringBefore(':')
    val asOf = id.substringAfter(':').substringBefore(':').toLongOrNull() ?: invalid()
    val name = siteName(site)
    if (asOf !in (now - 15 * 60_000)..now) throw LocalFailure(409, "retentionChanged")
    val preview = retentionScan(site, asOf).singleOrNull { it.key(site) == id }
        ?: throw LocalFailure(409, "retentionChanged")
    val rows = listOf(
        Row("readingsBefore", at = preview.cutoff),
        Row("retentionCount", detail = preview.count.toString()),
        Row("retentionReceipts", detail = preview.receipts.toString()),
    )
    if (preview.count == 0L) {
        if (request.save) invalid()
        return Panel("purgeLocalReadings", name, rows + Row("nothingToPurge"))
    }
    return form("purgeLocalReadings", listOf(Field("confirm", "guestConfirm", "toggle", "false")),
        name, rows + Row("retentionWarning", warning = true), "purgeLocalReadings") { values ->
        if (values["confirm"] != "true") invalid()
        // RecordStore keeps revalidation, receipt removal and reading removal in one transaction.
        retentionScan(site, asOf, preview.cutoff)
    }
}
