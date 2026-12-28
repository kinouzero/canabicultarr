package app.canabicultarr.engine

internal fun WorkspaceController.activeStrainOverview(active: Long): Row {
    val top = if (active == 0L) null else db.strainReportQueries.activeStrains(id, "", 1, 0).executeAsOneOrNull()
    return Row("activeStrains", top?.name.orEmpty(), activeStrainCount = top?.strains ?: 0,
        screen = "activeStrains", id = id)
}

internal data class SiteStrain(val site: String, val siteName: String, val strain: String, val name: String)

internal fun WorkspaceController.selectedStrain(): SiteStrain {
    val parts = id.split(':')
    if (parts.size != 2 || parts.any { it.isEmpty() }) invalid()
    val (site, strain) = parts
    val name = db.harvestQueries.siteStrain(strain, site).executeAsOneOrNull() ?: missing()
    return SiteStrain(site, siteName(site), strain, name)
}

internal fun WorkspaceController.activePlants(selection: SiteStrain, size: Long, start: Long) =
    db.strainReportQueries.strainPlants(selection.site, selection.strain, term.removePrefix("#"), size, start)

internal fun WorkspaceController.strainReport(): Panel {
    if (request.screen == "activeStrains") {
        val site = siteName()
        val groups = db.strainReportQueries.activeStrains(id, term, limit, offset).executeAsList()
        return paged("activeStrains", site, groups.map {
            Row(name = it.name, strainShare = StrainShare(it.active, it.plants),
                screen = "strainPlants", id = "$id:${it.id}")
        })
    }

    val selection = selectedStrain()
    val rows = activePlants(selection, limit, offset).executeAsList().map {
        Row(name = "${it.name ?: selection.name} #${it.id.take(8)}",
            detail = it.room?.let { room -> placeName(room, it.zone) }.orEmpty(),
            badge = it.stage, screen = "plant", id = it.id)
    }
    return paged("activePlants", "${selection.siteName} › ${selection.name}", rows)
}
