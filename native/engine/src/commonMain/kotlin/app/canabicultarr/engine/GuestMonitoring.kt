package app.canabicultarr.engine

import kotlin.uuid.Uuid

private val siteMonitoring = mapOf(
    "devices" to "devices", "schedules" to "equipmentSchedule", "measurements" to "measurements",
    "favoriteChannels" to "favoriteChannels", "comparisons" to "comparisons",
    "staleMeasurements" to "staleMeasurements", "readingSuggestions" to "readingSuggestions", "alerts" to "alerts",
)
private val deviceMonitoring = setOf("device", "editDevice", "window", "channelTypes", "newChannel", "assetTargets", "assetTarget")
private val plantMonitoring = setOf("plantDevices", "plantMeasurements", "plantSuggestions")
private val channelMonitoring = setOf(
    "channel", "reading", "readings", "readingPeriods", "readingDates", "readingReport", "compare",
    "alertEpisodes", "alertEpisode", "acknowledge", "channelAlertPolicy",
)
internal fun monitorScreen(local: String) = "guest" + local.replaceFirstChar { it.uppercaseChar() }
private val monitoringScreens = (siteMonitoring.keys + "newDevice" + deviceMonitoring + channelMonitoring +
    plantMonitoring + channelLayoutScreens + equipmentSelectionScreens)
    .associateBy(::monitorScreen)

/** Called in the same transaction that checks the host's grant. Never accept a site from the guest. */
internal fun WorkspaceController.guestMonitoring(siteId: String, sharePlants: Boolean): RecordResult? {
    val menu = request.screen == "guestMonitoring"
    val local = if (menu) "" else monitoringScreens[request.screen] ?: return null
    if (!sharePlants) missing()
    validateRequest()
    if (local in equipmentSelectionScreens) return guestEquipment(siteId, local)
    if (request.save && (request.page != 1 || request.search.isNotEmpty())) invalid()
    if (menu) {
        if (id.isNotEmpty() || request.save || request.search.isNotEmpty() || request.page != 1) invalid()
        return RecordResult(200, panel = Panel("serverMonitoring", siteName(siteId),
            siteMonitoring.map { (screen, label) -> link(label, monitorScreen(screen)) }))
    }

    val localId = if (local in channelLayoutScreens) {
        id
    } else if (local in plantMonitoring || (local == "newDevice" && id.isNotEmpty())) {
        val plant = plants.get(id)
        if (plant.siteId != siteId || plant.stage == "archived") missing()
        if (local == "newDevice" && q.siteName(id).executeAsOneOrNull() != null) invalid()
        id
    } else if (local in siteMonitoring || local == "newDevice") {
        if (id.isNotEmpty()) invalid()
        siteId
    } else {
        val key = id.substringBefore(':')
        if (Uuid.parseOrNull(key) == null) invalid()
        val compound = local in setOf("assetTarget", "readingReport", "acknowledge", "alertEpisode") ||
            (local == "newChannel" && ':' in id)
        if (id.count { it == ':' } != (if (compound) 1 else 0)) invalid()
        val device = if (local in deviceMonitoring) key else q.channel(key).executeAsOneOrNull()?.asset_id ?: missing()
        if (device !in visibleEquipment(siteId, listOf(device))) missing()
        if (local == "assetTarget") checkGuestTarget(siteId, id.substringAfter(':'))
        id
    }
    val scoped = request.copy(screen = local, id = localId)
    val result = WorkspaceController(db, scoped, now, plants, store, checkCancelled, deviceSchedules = true).run {
        when (local) {
            "alertEpisodes", "alertEpisode" -> result(alertHistory(currentOnly = true))
            "comparisons" -> result(comparisonGroups(shared = true))
            in channelLayoutScreens -> result(channelLayout(siteId))
            "readings", "readingPeriods", "readingDates", "readingReport" -> result(guestChannelHistory(siteId))
            else -> execute()
        }
    }
    val panel = result.panel ?: return result
    val devices = visibleEquipment(siteId, panel.rows.filter { it.screen == "device" || it.screen == "window" }.map { it.id })
    val channelIds = panel.rows.filter { it.screen == "channel" || it.screen == "readings" }.map { it.id }
    val channels = if (channelIds.isEmpty()) emptySet()
        else db.guestEquipmentQueries.visibleChannels(siteId, channelIds).executeAsList().toSet()
    val rows = panel.rows.mapNotNull { row ->
        when {
            (row.screen == "device" || row.screen == "window") && row.id !in devices -> null
            (row.screen == "channel" || row.screen == "readings") && row.id !in channels -> null
            row.screen.isEmpty() -> row
            row.screen == "plant" -> row.copy(screen = "", id = "")
            monitorScreen(row.screen) in monitoringScreens -> row.copy(
                screen = monitorScreen(row.screen),
                id = if (row.screen in siteMonitoring || row.screen in siteEquipmentActions ||
                    (row.screen == "newDevice" && local != "plantDevices")) "" else row.id,
            )
            else -> null
        }
    }
    // Do not forward the standalone profile's stage catalog, global navigation or file export actions.
    return RecordResult(200, hasNext = result.hasNext,
        panel = Panel(panel.title, panel.subject, rows, panel.fields, panel.action, panel.searchable))
}

internal fun WorkspaceController.checkGuestTarget(siteId: String, target: String) {
    if (target == "clear") return
    val key = target.drop(1)
    if (Uuid.parseOrNull(key) == null) invalid()
    val room = when (target.first()) {
        'r' -> key
        'z' -> q.zone(key).executeAsOneOrNull()?.room_id ?: missing()
        else -> invalid()
    }
    if (q.room(room).executeAsOneOrNull()?.site_id != siteId) missing()
}
