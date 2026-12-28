package app.canabicultarr.engine

import app.canabicultarr.db.Harvests

internal data class HarvestSelection(
    val site: String, val siteName: String, val period: ReportPeriod,
    val strain: String? = null, val strainName: String? = null,
) {
    val subject get() = listOfNotNull(siteName, strainName, period.caption.takeIf { it.isNotEmpty() }).joinToString(" · ")
}

internal fun WorkspaceController.harvestSelection(): HarvestSelection {
    val parts = id.split(':')
    val plants = request.screen == "harvestPlants"
    if (parts.size != (if (plants) 3 else 2) || (plants && term.isNotEmpty())) invalid()
    val site = parts.first()
    val name = siteName(site)
    val period = reportPeriod(parts[1])
    val strain = parts.getOrNull(2)
    val label = strain?.let { db.harvestQueries.siteStrain(it, site).executeAsOneOrNull() ?: missing() }
    return HarvestSelection(site, name, period, strain, label)
}

internal fun Harvests.grams() = checkNotNull(hundredths).formattedStock(2)

internal fun WorkspaceController.harvestOverview(): Row {
    val total = db.harvestQueries.harvests(0, now, id, "", 1, 1, 0).executeAsOneOrNull()
    return Row("harvestReport", detail = total?.grams() ?: "0.00", harvestCount = total?.weighed ?: 0,
        screen = "harvestPeriods", id = id)
}

internal fun WorkspaceController.harvestReport(): Panel {
    when (request.screen) {
        "harvestPeriods" -> return periodMenu("harvestReport", siteName(), "harvestReport", "harvestDates", id)
        "harvestDates" -> return datePicker("openHarvests", "harvestReport", siteName()) { "$id:$it" }
    }
    val selection = harvestSelection()
    val (site, _, period, strain, strainName) = selection
    val queries = db.harvestQueries
    if (strain != null) {
        val plants = queries.harvestPlants(period.start, period.end, site, strain, limit, offset).executeAsList()
        return paged(period.title, selection.subject, plants.map {
            Row("harvestWeightGrams", "${it.name ?: strainName} #${it.id.take(8)}", checkNotNull(it.harvest_weight_grams),
                at = it.started_at, screen = "plant", id = it.id)
        }, search = false)
    }
    val groups = queries.harvests(period.start, period.end, site, term, 0, limit, offset).executeAsList()
    val summary = if (request.page == 1 && groups.isNotEmpty()) {
        val total = queries.harvests(period.start, period.end, site, term, 1, 1, 0).executeAsOne()
        listOf(Row("harvestTotal", detail = total.grams(), harvestCount = total.weighed))
    } else emptyList()
    return paged(period.title, selection.subject, groups.map {
        Row("strain", it.name, it.grams(), harvestCount = it.weighed,
            screen = "harvestPlants", id = "$id:${it.strain_id}")
    }, summary)
}
