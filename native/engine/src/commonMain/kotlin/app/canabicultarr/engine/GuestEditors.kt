package app.canabicultarr.engine

internal val guestPlaceScreens = setOf("newRoom", "newZone", "editRoom", "editZone", "stageMoves", "moveTargets", "moveTarget")
private val stockScreens = setOf("item", "stockIdentity", "potCapacity")
private val historyScreens = setOf("entryReview", "entryCorrect")
private val editScreens = (guestPlaceScreens + stockScreens + historyScreens).associateBy(::monitorScreen)

/** Each delegated editor runs in the same transaction that checks the device and its resource grants. */
internal fun WorkspaceController.guestEditors(
    site: String, device: String, managed: Set<String>, privileges: Set<GuestPrivilege>,
): RecordResult? {
    val local = editScreens[request.screen] ?: return if (GuestPrivilege.PRESETS in privileges)
        guestPresetEditor(device) else null
    if (local != "moveTargets" && (request.page != 1 || request.search.isNotEmpty())) invalid()
    val key = when (local) {
        in guestPlaceScreens -> {
            if (GuestPrivilege.PLACES !in privileges) missing()
            when (local) {
                "newRoom", "stageMoves" -> site.also { if (id.isNotEmpty()) invalid() }
                "newZone", "editRoom" -> id.also { checkGuestTarget(site, "r$id") }
                "editZone" -> id.also { checkGuestTarget(site, "z$id") }
                "moveTargets" -> "$site:$id".also { if (':' in id) invalid() }
                else -> {
                    if (id.count { it == ':' } != 1) invalid()
                    checkGuestTarget(site, id.substringAfter(':'))
                    "$site:$id"
                }
            }
        }
        in stockScreens -> {
            if (GuestPrivilege.STOCK !in privileges || id.substringBefore(':') !in managed) missing()
            if (local != "stockIdentity" && ':' in id) invalid()
            id
        }
        else -> {
            if (GuestPrivilege.CORRECTIONS !in privileges) missing()
            val entry = db.journalReviewQueries.entry(id.substringBefore(':')).executeAsOneOrNull() ?: missing()
            if (entry.server_action != null || !canReadHistory(device, entry.plant_id)) missing()
            if (local == "entryReview") {
                if (id != entry.id || request.save) invalid()
                return result(Panel("plantHistory", entry.subject, listOf(
                    Row("journal", detail = entry.note, at = entry.occurred_at),
                    link("serverCorrectEvent", "guestEntryCorrect", "$id:${entry.revision ?: 0L}"),
                )))
            }
            id
        }
    }
    val scoped = request.copy(screen = local, id = key)
    val output = WorkspaceController(db, scoped, now, plants, store, checkCancelled).execute()
    val panel = output.panel ?: return output
    val rows = panel.rows.mapNotNull { row ->
        when (row.screen) {
            "" -> row
            "moveTargets", "moveTarget" -> row.copy(screen = monitorScreen(row.screen), id = row.id.removePrefix("$site:"))
            "stockPlaces", "stockMovements", "stockIdentity", "potCapacity" -> row.copy(screen = monitorScreen(row.screen))
            else -> null
        }
    }
    return output.copy(panel = panel.copy(rows = rows, canExport = false))
}
