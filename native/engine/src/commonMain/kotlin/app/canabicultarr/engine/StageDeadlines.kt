package app.canabicultarr.engine

private val WorkspaceController.deadlineHorizon get() = now + 7 * STAGE_DAY_MS

internal fun WorkspaceController.deadlineOverview(): Row {
    val counts = db.stageDeadlinesQueries.deadlineSummary(now, id, deadlineHorizon, ::DeadlineCounts).executeAsOne()
    return Row("stageDeadlines", screen = "stageDeadlines", id = id, deadlineCounts = counts)
}

internal fun WorkspaceController.stageDeadlineRows(size: Long, start: Long) =
    db.stageDeadlinesQueries.stageDeadlines(id, deadlineHorizon, term.removePrefix("#"), size, start)

internal fun WorkspaceController.stageDeadlines(): Panel {
    val site = siteName()
    val rows = stageDeadlineRows(limit, offset).executeAsList().map { entry ->
        val location = entry.room?.let { placeName(it, entry.zone) }
        val strain = entry.strain.takeIf { entry.name != null && entry.name != it }
        Row(name = "${entry.name ?: entry.strain} #${entry.id.take(8)}",
            detail = listOfNotNull(entry.label, strain, location).joinToString(" · "),
            at = entry.due_at, warning = entry.due_at <= now, badge = entry.stage,
            screen = "plant", id = entry.id)
    }
    return paged("stageDeadlines", site, rows)
}
