package app.canabicultarr.engine

import kotlin.time.Instant
import kotlin.uuid.Uuid

private fun guestReport(screen: String) = "guest" + screen.replaceFirstChar { it.uppercaseChar() }

private val overviewScreens = setOf(
    "overview", "stageReport", "stagePlants", "stageDeadlines", "activeStrains", "strainPlants",
    "locationReport", "locationPlants", "locationDue", "locations", "room", "zone", "roomPlants",
    "sitePlants", "siteChannels", "roomChannels", "zoneChannels", "strains", "strain", "strainMembers",
).associateBy(::guestReport)

// The site always comes from the authenticated host. Composite report IDs are rebuilt here.
private fun WorkspaceController.reportTarget(screen: String, site: String): String {
    when (screen) {
        "overview" -> {
            if (id !in setOf("", "7", "30")) invalid()
            return site
        }
        "stagePlants" -> {
            if (id == "archived" || q.siteStages(now, site).executeAsList().none { it.stage == id }) missing()
            return "$site:$id"
        }
        "strainPlants" -> {
            if (Uuid.parseOrNull(id)?.toString() != id) invalid()
            if (db.strainReportQueries.strainPlants(site, id, "", 1, 0).executeAsOneOrNull() == null) missing()
            return "$site:$id"
        }
        "locationPlants", "locationDue" -> {
            // locationSelection verifies both parent links before reading the plants.
            if (id != "site") {
                val key = id.substringAfter(':', "")
                if (id.substringBefore(':') !in setOf("room", "zone") || Uuid.parseOrNull(key)?.toString() != key) invalid()
            }
            return "$site:$id"
        }
        "room", "roomPlants", "roomChannels", "zone", "zoneChannels" -> {
            if (Uuid.parseOrNull(id)?.toString() != id) invalid()
            val room = if (screen.startsWith("zone")) q.zone(id).executeAsOneOrNull()?.room_id ?: missing() else id
            if (q.room(room).executeAsOneOrNull()?.site_id != site) missing()
            return id
        }
        else -> {
            if (id.isNotEmpty()) invalid()
            return site
        }
    }
}

private fun WorkspaceController.sharedActivity(device: String?, period: String): List<Row> {
    if (device == null) return if (period.isEmpty()) emptyList() else missing()
    if (db.guestHistoryQueries.historySite(device, now).executeAsOneOrNull() != id) missing()
    val size = if (period == "30") 30 else 7
    val counts = db.guestOverviewQueries.sharedActivity(now, "-${2 * size - 1} days", device, id).executeAsList()
    val shared = counts.first().shared_count
    if (shared == 0L) return if (period.isEmpty()) emptyList() else missing()

    // SQLite assigns events to the host's calendar days. UTC only advances civil date labels.
    val today = Instant.parse(counts.first().today + "T00:00:00Z").toEpochMilliseconds()
    val byDay = counts.associateBy { it.activity_day }
    val days = List(2 * size) { offset ->
        val day = Instant.fromEpochMilliseconds(today - offset * STAGE_DAY_MS).toString().substringBefore('T')
        val entry = byDay[day]
        ActivityDay(day, entry?.waterings ?: 0, entry?.maintenance ?: 0, entry?.transitions ?: 0, 0)
    }
    val current = days.take(size)
    val peak = current.maxOf { it.waterings + it.maintenance + it.transitions }
    val other = if (size == 7) 30 else 7
    return buildList {
        add(Row("guestSharedActivity", shared.toString()))
        add(link("dailyActivity$other", "overview", other.toString()))
        fun summary(key: String, window: List<ActivityDay>) {
            add(Row(key, window.last().day + " – " + window.first().day))
            add(Row(dailyActivity = ActivityDay("", window.sumOf { it.waterings }, window.sumOf { it.maintenance },
                window.sumOf { it.transitions }, peak)))
        }
        summary("serverCurrentPeriod", current)
        summary("serverPreviousPeriod", days.drop(size))
        add(Row("dailyActivity$size"))
        current.forEach { add(Row(dailyActivity = it.copy(peak = peak))) }
    }
}

private fun WorkspaceController.sharedSummary(device: String?, period: String): Panel {
    val stages = siteStageBreakdown()
    return Panel("siteOverview", siteName(), listOf(
        Row("locationReport", screen = "locationReport", locationCounts = stages.counts),
        deadlineOverview(),
        activeStrainOverview(stages.counts.active),
        link("strains", "strains"),
        Row("stageReport", screen = "stageReport", stageDistribution = stages.activeSlices),
        link("locations", "locations"),
    ) + sharedActivity(device, period))
}

private fun Row.sharedReportRow(site: String, editPlaces: Boolean): Row? {
    if (badge == "archived" || (screen == "stagePlants" && label == "archived")) return null
    val target = when (screen) {
        "" -> return this
        "plant" -> "guestPlant"
        "readings" -> "guestReadings"
        "stockPlaces" -> "guestStockPlaces"
        "channelLayout" -> "guestChannelLayout"
        "assignSite", "assignRoom", "assignZone" -> guestReport(screen)
        in guestPlaceScreens -> if (editPlaces) guestReport(screen) else return null
        else -> guestReport(screen).takeIf { it in overviewScreens } ?: return null
    }
    val key = when (screen) {
        "locationPlants", "locationDue", "strainPlants", "stagePlants" -> id.removePrefix("$site:")
        else -> id.takeUnless { it == site }.orEmpty()
    }
    val counts = locationCounts?.let { it.copy(total = it.total - it.archived, archived = 0) }
    return copy(screen = target, id = key, locationCounts = counts)
}

/** Reuse the site's read-only queries without exposing the host's layout or unrelated stage definitions. */
internal fun WorkspaceController.guestOverview(
    site: String, device: String? = null, privileges: Set<GuestPrivilege> = emptySet(),
): RecordResult? {
    if (request.screen == "guestDashboard") {
        validateRequest()
        return guestDashboard(site)
    }
    val screen = overviewScreens[request.screen] ?: return null
    validateRequest()
    if (request.save) invalid()
    if (screen in setOf("overview", "stageReport") && (request.page != 1 || request.search.isNotEmpty())) invalid()
    val strainScreen = screen in setOf("strains", "strain", "strainMembers")
    val scoped = request.copy(screen = screen, id = if (strainScreen) id else reportTarget(screen, site))
    val controller = WorkspaceController(db, scoped, now, plants, store, checkCancelled)
    val result = when {
        strainScreen -> controller.result(controller.guestStrains(site, device))
        screen == "overview" -> RecordResult(200, panel = controller.sharedSummary(device, id))
        else -> controller.execute()
    }
    val panel = result.panel ?: missing()
    val links = if (device != null && GuestPrivilege.STRAINS in privileges && screen == "strains")
        listOf(link("addStrain", "guestNewStrain"), link("guestContributions", "guestContributions"))
    else emptyList()
    val rows = links + panel.rows.mapNotNull { it.sharedReportRow(site, GuestPrivilege.PLACES in privileges) }
    val stages = buildSet {
        for (row in rows) {
            add(row.label)
            add(row.badge)
            row.stageDistribution?.forEach { add(it.stage) }
        }
    }
    return RecordResult(200, hasNext = result.hasNext, panel = Panel(
        panel.title, panel.subject, rows, searchable = panel.searchable,
        stageNames = controller.catalog.names.filterKeys { it in stages },
        stageIcons = controller.catalog.icons.filterKeys { it in stages },
    ))
}
