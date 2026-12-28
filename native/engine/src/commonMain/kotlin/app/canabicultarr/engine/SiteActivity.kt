package app.canabicultarr.engine

internal fun WorkspaceController.siteReport(): Panel {
    val site = id.substringBefore(':')
    val title = siteName(site)
    when (request.screen) {
        "sitePeriods" -> {
            val menu = periodMenu("activityReport", title, "siteActivity", "siteDates", site)
            val charts = listOf(7, 30).map { link("dailyActivity$it", "dailyActivity", "$site:$it") }
            return menu.copy(rows = charts + menu.rows)
        }
        "siteDates" -> return datePicker("openActivities", "siteActivity", title) { "$site:$it" }
    }
    val period = activityPeriod()
    val activity = db.activityQueries
    val summary = if (request.page == 1) {
        val totals = activity.siteTotals(site, period.start, period.end).executeAsOne()
        listOf(
            Row("agendaActivityCount", totals.total.toString()),
            Row("activityPlants", totals.plants.toString()),
            Row("activityEntries", totals.entries.toString()),
            Row("activityStages", totals.stages.toString()),
            Row("activityTasks", totals.completed.toString()),
        )
    } else emptyList()
    val rows = activity.history(period.start, period.end + 1, site, limit, offset, ::historicalActivity)
        .executeAsList().map {
            val name = (it.plantName ?: it.strain) + " #" + it.plantId.take(8)
            val detail = if (it.activityKey == "currentStage") catalog.snapshot(it.label) else it.label
            Row(checkNotNull(it.activityKey), name, detail, it.dueAt, screen = "plant", id = it.plantId)
        }
    val subject = listOf(title, period.caption).filter(String::isNotEmpty).joinToString(" · ")
    return paged(period.title, subject, rows, summary, search = false)
}
