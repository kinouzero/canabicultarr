package app.canabicultarr.engine

import app.canabicultarr.db.SiteStages

internal class StageBreakdown(val rows: List<SiteStages>) {
    val activeSlices = rows.filter { it.category == "active" }.map { StageSlice(it.stage, it.total) }
    val counts = PlantCounts(
        total = rows.sumOf { it.total },
        active = activeSlices.sumOf { it.count },
        planned = count("planned"),
        due = rows.sumOf { it.due },
        maturation = count("maturation"),
        archived = count("archived"),
    )

    private fun count(category: String) = rows.firstOrNull { it.category == category }?.total ?: 0L
}

internal fun WorkspaceController.siteStageBreakdown(): StageBreakdown {
    val stages = q.siteStages(now, id).executeAsList().associateBy { it.stage }
    return StageBreakdown(catalog.keys.mapNotNull(stages::get))
}

internal fun WorkspaceController.stagePlants(size: Long, start: Long) = run {
    val parts = id.split(':', limit = 2)
    if (parts.size != 2 || parts.first().isBlank() || parts.last() !in catalog.keys) invalid()
    val (site, stage) = parts
    siteName(site) to db.stageReportQueries.stagePlants(site, stage, term.removePrefix("#"), size, start)
}

internal fun WorkspaceController.stageReport(): Panel {
    if (request.screen == "stageReport") {
        val site = siteName()
        val stages = siteStageBreakdown()
        // The entire cycle fits in one list (at most MAX_STAGES, including custom stages).
        val rows = stages.rows.map {
            val active = it.category == "active"
            Row(it.stage, if (active) "" else it.total.toString(), screen = "stagePlants", id = "$id:${it.stage}",
                stageShare = if (active) StrainShare(it.total, stages.counts.active) else null)
        }
        return Panel("stageReport", site, rows, canExport = rows.isNotEmpty())
    }

    val (site, query) = stagePlants(limit, offset)
    val rows = query.executeAsList().map { plant ->
        Row(name = "${plant.name ?: plant.strain_name} #${plant.id.take(8)}",
            detail = listOfNotNull(plant.strain_name.takeIf { plant.name != null },
                plant.room?.let { room -> placeName(room, plant.zone) }).joinToString(" · "),
            badge = plant.stage, screen = "plant", id = plant.id)
    }
    return paged("plants", site, rows)
}
