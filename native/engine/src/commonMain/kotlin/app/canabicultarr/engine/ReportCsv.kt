package app.canabicultarr.engine

import app.cash.sqldelight.ExecutableQuery
import app.cash.sqldelight.db.QueryResult
import kotlin.io.encoding.Base64
import kotlin.time.Instant
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString

private const val ROW_LIMIT = 10_000
private const val BYTE_LIMIT = 4 * 1024 * 1024
private const val BATCH_SIZE = 256L

private fun utc(at: Long) = Instant.fromEpochMilliseconds(at).toString()

private val searchableExporters: Map<String, WorkspaceController.(ReportCsv) -> Unit> = mapOf(
    "activeStrains" to WorkspaceController::exportActiveStrains,
    "strainPlants" to WorkspaceController::exportStrainPlants,
    "stagePlants" to WorkspaceController::exportStagePlants,
    "stageDeadlines" to WorkspaceController::exportStageDeadlines,
    "locationReport" to WorkspaceController::exportLocations,
    "locationPlants" to WorkspaceController::exportLocations,
    "locationDue" to WorkspaceController::exportLocations,
    "harvestReport" to WorkspaceController::exportHarvests,
    "stockReport" to WorkspaceController::exportStock,
)

private val exporters = searchableExporters + mapOf(
    "overview" to WorkspaceController::exportOverviewCsv,
    "stageReport" to WorkspaceController::exportStages,
    "dailyActivity" to WorkspaceController::exportDailyActivity,
    "activityDay" to WorkspaceController::exportActivity,
    "siteActivity" to WorkspaceController::exportActivity,
    "harvestPlants" to WorkspaceController::exportHarvests,
    "readings" to WorkspaceController::exportReadings,
    "readingReport" to WorkspaceController::exportReadings,
    "stockWithdrawals" to WorkspaceController::exportWithdrawals,
)

internal fun WorkspaceController.exportAvailable() = request.screen in exporters

internal fun WorkspaceController.exportReport(format: String): RecordResult {
    validateRequest(exporting = true)
    if (request.screen == "overview" && (format.isEmpty() || format == "pdf")) return exportOverviewPdf()
    if (format == "pdf" && request.screen in setOf("readings", "readingReport")) return exportReadingPdf()
    if (format.isNotEmpty() && format != "csv") invalid()
    val export = exporters[request.screen] ?: invalid()
    if (term.isNotEmpty() && request.screen !in searchableExporters) invalid()
    val csv = ReportCsv(checkCancelled)
    export(csv)
    checkCancelled()
    val filename = "Canabicultarr-" + request.screen + "-" + utc(now).take(10) + ".csv"
    val copy = FileCopy(filename, Base64.encode(csv.bytes()))
    return RecordResult(200, listOf(ExportedDocument(idForRecord(), now, copy)))
}

// Keep the JSON bridge payload bounded. The caller only receives a complete file.
internal class ReportCsv(private val checkCancelled: () -> Unit) {
    private val output = Buffer().apply { writeString("\uFEFF") }

    fun row(vararg fields: String?) {
        checkCancelled()
        for ((index, field) in fields.withIndex()) {
            if (index != 0) output.writeString(",")
            val text = field.orEmpty()
            output.writeString("\"")
            // CSV quoting alone does not prevent spreadsheet formulas.
            val first = text.firstOrNull { !it.isWhitespace() && it > ' ' && it != '\uFEFF' }
            val negativeNumber = first == '-' && text.toDoubleOrNull()?.isFinite() == true
            if (first != null && first in "=+-@＝＋－＠" && !negativeNumber) {
                output.writeString("'")
            }
            output.writeString(text.replace("\"", "\"\""))
            output.writeString("\"")
        }
        output.writeString("\r\n")
        if (output.size > BYTE_LIMIT) invalid("reportTooLarge")
    }

    fun <T> batches(load: (Long, Long) -> List<T>, write: (List<T>) -> Unit) {
        var offset = 0L
        while (true) {
            checkCancelled()
            val rows = load(BATCH_SIZE, offset)
            if (offset + rows.size > ROW_LIMIT) invalid("reportTooLarge")
            if (rows.isNotEmpty()) write(rows)
            if (rows.size < BATCH_SIZE) return
            offset += rows.size
        }
    }

    fun bytes() = output.readByteArray()
}

// A single cursor avoids grouping the whole site again for each page of the export.
private fun <T : Any> ReportCsv.stream(query: ExecutableQuery<T>, write: (T) -> Unit) {
    query.execute { cursor ->
        var count = 0
        while (cursor.next().value) {
            if (++count > ROW_LIMIT) invalid("reportTooLarge")
            write(query.mapper(cursor))
        }
        QueryResult.Value(Unit)
    }.value
}

private fun WorkspaceController.exportOverviewCsv(csv: ReportCsv) {
    val site = siteName()
    csv.row("site", "section", "metric", "name", "day", "value")
    var count = 0
    fun metric(section: String, key: String, value: String, name: String = "", day: String = "") {
        if (++count > ROW_LIMIT) invalid("reportTooLarge")
        csv.row(site, section, key, name, day, value)
    }
    overviewContent(ROW_LIMIT + 1L, { key, lines ->
        for (line in lines) metric(key, line.label, line.value, line.name)
    }, { days ->
        for (day in days) {
            metric("activityReport", "waterings", day.waterings.toString(), day = day.day)
            metric("activityReport", "maintenance", day.maintenance.toString(), day = day.day)
            metric("activityReport", "transitions", day.transitions.toString(), day = day.day)
        }
    })
}

private fun WorkspaceController.exportActiveStrains(csv: ReportCsv) {
    siteName()
    csv.row("strain_id", "strain", "active_plants", "site_active_plants")
    csv.stream(db.strainReportQueries.activeStrains(id, term, ROW_LIMIT + 1L, 0)) { row ->
        csv.row(row.id, row.name, row.active.toString(), row.plants.toString())
    }
}

private fun WorkspaceController.exportStrainPlants(csv: ReportCsv) {
    val selection = selectedStrain()
    csv.row("plant_id", "plant", "strain", "stage", "room", "zone")
    csv.stream(activePlants(selection, ROW_LIMIT + 1L, 0)) { row ->
        csv.row(row.id, row.name ?: selection.name, selection.name, row.stage, row.room, row.zone)
    }
}

private fun WorkspaceController.exportStages(csv: ReportCsv) {
    siteName()
    val stages = siteStageBreakdown()
    csv.row("stage", "plants", "active_plants", "site_active_plants")
    for (row in stages.rows) {
        val active = if (row.category == "active") row.total else 0L
        csv.row(catalog.snapshot(row.stage), row.total.toString(), active.toString(), stages.counts.active.toString())
    }
}

private fun WorkspaceController.exportStagePlants(csv: ReportCsv) {
    val (_, query) = stagePlants(ROW_LIMIT + 1L, 0)
    csv.row("plant_id", "plant", "strain", "stage", "room", "zone")
    csv.stream(query) { row ->
        csv.row(row.id, row.name ?: row.strain_name, row.strain_name, catalog.snapshot(row.stage), row.room, row.zone)
    }
}

private fun WorkspaceController.exportStageDeadlines(csv: ReportCsv) {
    val site = siteName()
    csv.row("site", "room", "zone", "plant_id", "plant", "strain", "stage", "action", "stage_due_at_utc", "overdue")
    csv.stream(stageDeadlineRows(ROW_LIMIT + 1L, 0)) { row ->
        csv.row(site, row.room, row.zone, row.id, row.name ?: row.strain, row.strain, row.stage, row.label,
            utc(row.due_at), (row.due_at <= now).toString())
    }
}

private fun WorkspaceController.exportLocations(csv: ReportCsv) {
    val limit = ROW_LIMIT + 1L
    if (request.screen == "locationReport") {
        val site = siteName()
        csv.row("site", "room", "zone", "plants", "active", "planned", "plants_due", "maturation", "archived")
        csv.stream(db.locationReportQueries.locationGroups(now, id, term, limit, 0)) { row ->
            csv.row(site, row.room, row.zone, row.total.toString(), row.active.toString(), row.planned.toString(),
                row.due.toString(), row.maturation.toString(), row.archived.toString())
        }
    } else {
        val place = locationSelection()
        csv.row("site", "room", "zone", "plant_id", "plant", "strain", "stage", "next_action", "due_at_utc")
        csv.stream(plantsAtLocation(place, limit, 0)) { row ->
            csv.row(place.siteName, place.room, place.zone, row.id, row.name ?: row.strain_name, row.strain_name,
                row.stage, row.label, row.due_at?.let(::utc))
        }
    }
}

private fun WorkspaceController.exportHarvests(csv: ReportCsv) {
    val (site, name, period, strain, strainName) = harvestSelection()
    val queries = db.harvestQueries
    val limit = ROW_LIMIT + 1L
    if (strain == null) {
        csv.row("site", "period", "strain_id", "strain", "plants_weighed", "harvest_weight_grams")
        csv.stream(queries.harvests(period.start, period.end, site, term, 0, limit, 0)) { row ->
            csv.row(name, period.id, row.strain_id, row.name, row.weighed.toString(), row.grams())
        }
    } else {
        csv.row("site", "strain", "plant_id", "plant", "weighed_at_utc", "harvest_weight_grams")
        csv.stream(queries.harvestPlants(period.start, period.end, site, strain, limit, 0)) { row ->
            csv.row(name, strainName, row.id, row.name ?: strainName, utc(row.started_at), row.harvest_weight_grams)
        }
    }
}

private fun WorkspaceController.exportDailyActivity(csv: ReportCsv) {
    siteName(id.substringBefore(':'))
    csv.row("day", "waterings", "maintenance", "transitions")
    for (day in activityDays()) {
        csv.row(day.day, day.waterings.toString(), day.maintenance.toString(), day.transitions.toString())
    }
}

private fun WorkspaceController.exportActivity(csv: ReportCsv) {
    val site = id.substringBefore(':')
    siteName(site)
    val period = activityPeriod()
    csv.row("occurred_at_utc", "site", "plant_id", "plant", "strain", "activity", "detail")
    csv.batches({ n, off ->
        db.activityQueries.history(period.start, period.end + 1, site, n, off, ::historicalActivity).executeAsList()
    }) { rows ->
        for (r in rows) csv.row(utc(r.dueAt), r.siteName, r.plantId, r.plantName ?: r.strain, r.strain, r.activityKey, r.label)
    }
}

private fun WorkspaceController.exportReadings(csv: ReportCsv) {
    val scope = readingScope()
    csv.row("measured_at_utc", "device", "channel", "plant_id", "value", "unit", "source", "quality", "acknowledged_at_utc")
    csv.batches({ n, off ->
        q.historyData(scope.channel.id, scope.from, scope.until, n, off).executeAsList()
    }) { rows ->
        for (r in rows) {
            csv.row(utc(r.measured_at), scope.device.name, scope.channel.name, r.plant_id ?: r.former_plant_id, r.value_.toString(), scope.channel.unit,
                r.source, r.quality, r.acknowledged_at?.let(::utc))
        }
    }
}

private fun WorkspaceController.exportStock(csv: ReportCsv) {
    val period = reportPeriod(id.ifEmpty { "all" })
    csv.row("item_id", "item", "type", "storage", "unit", "current_balance", "used_in_period", "minimum")
    csv.batches({ n, off -> q.items(term, n, off).executeAsList() }) { items ->
        val usage = stockUsage(items.map { it.id }, period)
        for (item in items) {
            val digits = item.decimals.toInt()
            csv.row(item.id, item.name, item.kind ?: "stockGeneral", item.place, item.unit,
                item.balance.formattedStock(digits), (usage[item.id] ?: 0L).formattedStock(digits),
                item.minimum?.formattedStock(digits))
        }
    }
}

private fun WorkspaceController.exportWithdrawals(csv: ReportCsv) {
    val period = reportPeriod(id.substringBefore(':'))
    val itemId = id.substringAfter(':', "").ifEmpty { invalid() }
    val item = records.item(itemId, ::StockItem).executeAsOneOrNull() ?: missing()
    csv.row("occurred_at_utc", "item_id", "item", "quantity", "unit", "reason", "detail")
    csv.batches({ n, off -> withdrawalRows(period, item, n, off) }) { rows ->
        for (r in rows) csv.row(utc(r.at), item.id, item.name, r.quantity, item.unit, r.reason, r.detail)
    }
}
