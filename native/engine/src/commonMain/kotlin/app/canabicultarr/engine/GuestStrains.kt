package app.canabicultarr.engine

import kotlin.uuid.Uuid

/** Unlike the active-strain report, the shared catalog includes planned and maturing plants. */
internal fun WorkspaceController.guestStrains(site: String, device: String?): Panel {
    val queries = db.guestStrainsQueries
    if (request.screen == "strains") {
        if (id.isNotEmpty()) invalid()
        val rows = queries.visibleStrains(site, term.removePrefix("#"), limit, offset).executeAsList()
        return paged("strains", siteName(site), rows.map { Row(name = it.name, screen = "strain", id = it.id) })
    }
    if (Uuid.parseOrNull(id)?.toString() != id) invalid()
    if (request.screen == "strainMembers") {
        val rows = queries.visibleMembers(site, id, term.removePrefix("#"), limit, offset).executeAsList()
        return paged("plants", rows.firstOrNull()?.strain_name ?: siteName(site), rows.map {
            Row(name = "${it.name ?: it.strain_name} #${it.id.take(8)}",
                detail = it.room?.let { room -> placeName(room, it.zone) }.orEmpty(),
                badge = it.stage, screen = "plant", id = it.id)
        })
    }
    if (request.screen != "strain" || request.search.isNotEmpty() || request.page != 1) invalid()
    val strain = queries.visibleStrain(id, site).executeAsOneOrNull() ?: missing()
    val traits = decodeTraits(strain.traits)
    val rules = db.stagePlanQueries.strainRules(id).executeAsList().associateBy { it.stage }
    return Panel("serverStrain", strain.name, buildList {
        add(link("plants", "strainMembers", id))
        // Both the strain and the seed item must be shared before exposing their link.
        val seed = if (device == null) null else q.seedLink(id).executeAsOneOrNull()
        if (device != null && seed != null) {
            val item = db.sharingQueries.sharedItems(device, ::StockItem).executeAsList().singleOrNull { it.id == seed }
            if (item != null) {
                val managed = item.supportsStockSync() && item.id in db.sharingQueries.managedItems(device).executeAsList()
                add(Row("stockForStrain", item.choice().name, screen = if (managed) "stockPlaces" else "",
                    id = if (managed) item.id else ""))
            }
        }
        // Never project private notes, external URLs or reminder text.
        traits.classification?.let { add(Row("classification", badge = "trait_$it")) }
        add(Row("trait_triploid", badge = if (traits.isTriploid) "yes" else "no"))
        add(Row("trait_f1", badge = if (traits.isF1) "yes" else "no"))
        traits.seedType?.let { add(Row("seedType", badge = "trait_$it")) }
        traits.thc?.let { add(Row("thc", detail = it)) }
        traits.cbd?.let { add(Row("cbd", detail = it)) }
        traits.theoreticalYield?.let { add(Row("theoreticalYield", detail = it)) }
        traits.lineage?.let { add(Row("lineage", detail = it)) }
        traits.aroma?.let { add(Row("aroma", detail = it)) }
        traits.reportedEffects?.let { add(Row("reportedEffects", detail = it)) }
        add(Row("serverStrainDurations"))
        for (stage in catalog.configurable) {
            val days = rules[stage]?.days
            if (stage !in PlantSummary.stages && days == null) continue
            val duration = days ?: catalog.rules[stage]?.days ?: 0L
            add(Row(stage, detail = duration.takeIf { it > 0 }?.toString().orEmpty(), badge = when {
                duration == 0L -> "noDuration"
                days == null -> "inheritedDays"
                else -> "stageDuration"
            }))
        }
    })
}
