package app.canabicultarr.engine

internal fun WorkspaceController.siteNotifications(): Panel {
    if (request.page != 1 || term.isNotEmpty()) invalid()
    val site = siteName()
    val preferences = db.siteNotificationsQueries
    val current = preferences.settings(id).executeAsOneOrNull()
    val fields = listOf(
        Field("manual", "siteManualAlerts", "toggle", (current?.manual != 0L).toString()),
        Field("cycle", "siteCycleAlerts", "toggle", (current?.cycle != 0L).toString()),
    )
    return form("localAlerts", fields, site, listOf(Row("siteAlertsHint"))) { values ->
        val manual = values.getValue("manual") == "true"
        val cycle = values.getValue("cycle") == "true"
        if (manual && cycle) preferences.resetPreferences(id)
        else preferences.setPreferences(id, if (manual) 1L else 0L, if (cycle) 1L else 0L)
    }
}
