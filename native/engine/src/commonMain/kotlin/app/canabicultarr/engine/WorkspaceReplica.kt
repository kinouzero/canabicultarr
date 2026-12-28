package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.Workspace
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// The API checks the same list in WorkspaceReceipts. Never defer live commands or account changes.
internal val offlineEditors = setOf(
    "serverEditPlant", "serverPlantDuration", "serverChangePot", "serverChangeStrain", "serverMovePlant", "serverPlantBatch",
    "serverMoveBatch", "serverCareBatch", "serverActionBatch", "serverWaterBatch", "serverTakeCuttings",
    "serverMarkMother", "serverEndMother", "serverDeletePlant", "serverCorrectEvent",
    "serverAttachEventFile", "serverMaintainPlant", "serverRecordStage", "serverWeighPlant",
    "serverWaterPlant", "serverFertilizePlant", "serverEditPlantChannel", "serverHidePlantChannels",
    "serverResetPlantChannels", "serverAttachPlantDevice", "serverDetachPlantDevice", "serverAddStrain",
    "serverEditStrain", "serverStrainDuration", "serverArchiveStrain", "serverRestoreStrain",
    "serverStrainBatch", "serverLinkSeedStock", "serverUnlinkSeedStock", "serverLifecycle", "serverStage",
    "serverStageOptions", "serverStageDestination", "serverEditTransition", "serverRemoveTransition",
    "serverInsertStage", "serverRemoveStage", "serverNewPeriod", "serverEditPeriod", "serverRemovePeriod",
    "serverPeriodDose", "serverRemoveDose", "serverAddItem", "serverEditItem", "serverReceiveStock",
    "serverIssueStock", "serverTransferStock", "serverCountStock", "serverAddFolder", "serverRenameFolder",
    "serverMoveFolder", "serverDeleteFolder", "serverEditFile", "serverMoveFile", "serverArchiveFile",
    "serverRestoreFile", "serverAddSite", "serverEditSite", "serverAddRoom", "serverEditRoom",
    "serverAddZone", "serverEditZone", "serverDeleteLocation", "serverAddTemplate", "serverEditTemplate",
    "serverAddCare", "serverEditCare", "serverRemoveCare", "serverAddStorage", "serverEditStorage",
    "serverAddMeasurement", "serverEditMeasurement", "serverAddEvent", "serverEditEvent", "serverPlanTask",
    "serverCompleteTask", "serverPostponeTask", "serverCancelTask", "serverSnooze", "serverAddReminder",
    "serverEditReminder", "serverCompleteReminder", "serverRemoveReminder",
)

private val offlineLists = setOf(
    "serverHome", "serverDashboard", "serverDashboardGroup", "serverDashboardPlants",
    "serverPlants", "serverPlant", "serverPlantList", "serverPlantActions", "serverPlantPlaces",
    "serverPlantStrains", "serverPlantPots", "serverPlantDurations", "serverPlantHistory", "serverPlantDevices",
    "serverPlantChannels", "serverPlantReminders", "serverReminders", "serverReminder",
    "serverDue", "serverPlanningUpcoming", "serverPlanningDay", "serverPlanningWeek", "serverPlanningMonth",
    "serverChooseStrain", "serverChoosePlace", "serverMovePlace", "serverCuttings", "serverTemplatePicker",
    "serverStrains", "serverStrain", "serverStrainDurations", "serverSeedStocks", "serverTemplates",
    "serverSettings", "serverCatalogs", "serverCareTypes", "serverEventTypes", "serverMeasurementTypes",
    "serverStageSummary", "serverStagePlaces", "serverStagePeriods", "serverPeriodProducts",
    "serverPeriodPicker", "serverTransitionTargets", "serverInventory", "serverItem", "serverStorage",
    "serverStockBalances", "serverStockMovement", "serverStockMovements", "serverChooseStockLocation",
    "serverFiles", "serverArchivedFiles", "serverFolders", "serverFile", "serverFileDestinations", "serverFolderPicker",
    "serverLocations", "serverLocation", "serverRooms", "serverZones", "serverItems", "serverLowStock",
    "serverChooseBatchAction", "serverEventFiles", "serverCleanCare", "serverInventoryAnalysis",
    "serverJournal", "serverJournalFilters", "serverJournalEvent", "serverOverviewWeek", "serverOverviewMonth",
    "serverHardware", "serverDevice", "serverTasks", "serverTask", "serverMonitoring",
)

internal val JournalAccess.workspaceRevision: String
    get() = digest("$version/$fileVersion/$guestWorkspace/$workspaceEnabled")

internal fun Workspace.readOnly() = copy(save = false, values = emptyMap())
internal fun Workspace.pageKey() = digest(Json.encodeToString(readOnly()))

@Serializable
internal class OfflinePage(val query: Workspace, val panel: Panel, val more: Boolean = false) {
    fun result() = RecordResult(200, hasNext = more, panel = panel)
}

@Serializable
internal class Submission(
    val request: Workspace, val title: String, val subject: String, val original: List<Field>, val baseline: String,
)

internal class WorkspaceReplica(val cache: PairedCache, val access: JournalAccess) {
    val sync = cache.sync
    val db = sync.workspace
    val scope = cache.scope
    val revision = access.workspaceRevision
    val guest = access.guestWorkspace
    val prefix = if (guest) "guestOffline" else "serverOffline"
    private val server = cache.server
    private val changes = WorkspaceChanges(this)

    private fun eligible(screen: String) = if (guest) {
        screen == "serverHome" || (screen.startsWith("guest") && !screen.startsWith(prefix))
    } else screen in offlineEditors || screen in offlineLists

    private fun context(key: String, at: Long, until: Long) = "$scope/page/$revision/$key/$at/$until"

    fun load(query: Workspace) = byKey(query.pageKey())?.takeIf { it.query == query.readOnly() }

    private fun byKey(key: String): OfflinePage? {
        val entry = db.page(scope, key, revision, sync.now()).executeAsOneOrNull() ?: return null
        return try {
            val bytes = cache.vault.open(context(key, entry.saved_at, entry.expires_at), entry.content)
            Json.decodeFromString<OfflinePage>(bytes.decodeToString()).takeIf { it.query.pageKey() == key }
        } catch (_: IllegalArgumentException) {
            db.deletePage(scope, key)
            null
        } catch (_: SyncFailure) {
            db.deletePage(scope, key)
            null
        }
    }

    private fun remember(query: Workspace, result: RecordResult) {
        val panel = result.panel ?: return
        val now = sync.now()
        val until = minOf(now + 86_400_000, Instant.parse(access.expiresAt).toEpochMilliseconds())
        val key = query.pageKey()
        val data = Json.encodeToString(OfflinePage(query, panel, result.hasNext)).encodeToByteArray()
        if (data.size > 512 * 1024 || until <= now || (!guest && panel.fields.isNotEmpty() && query.screen !in offlineEditors)) {
            db.deletePage(scope, key)
            return
        }
        val payload = cache.vault.seal(context(key, now, until), data)
        db.transaction {
            if (cache.current("journal")?.directory_version != access.version) return@transaction
            val listed = query.screen != "serverHome" && query == Workspace(query.screen, query.id)
            db.putPage(scope, key, revision, now, until, if (panel.fields.isEmpty()) 0 else 1, if (listed) 1 else 0, payload)
            db.trimPages(scope)
        }
    }

    suspend fun remote(query: Workspace, photo: ByteArray? = null, operation: String? = null,
        original: String? = null, occurredAt: Long? = null) =
        if (guest) server.guestWorkspace(query, access.version, photo, operation, original, occurredAt)
        else server.workspace(query, photo, operation, occurredAt)

    suspend fun fresh(query: Workspace): RecordResult {
        try {
            return remote(query).also { result ->
                if (result.status == 200 && result.error == null) remember(query, result)
                else db.deletePage(scope, query.pageKey())
            }
        } catch (failure: SyncFailure) {
            if (failure.status in listOf(404, 409, 410, 422)) db.deletePage(scope, query.pageKey())
            throw failure
        }
    }

    fun available() = db.available(scope, revision, sync.now()).executeAsOne() || db.size(scope).executeAsOne() > 0

    // Rotate through the oldest pages rather than fetching the entire remote workspace on every refresh.
    suspend fun reconcile() {
        val now = sync.now()
        for (key in db.stalePages(scope, revision, now - 60_000, now).executeAsList()) {
            val page = byKey(key) ?: continue
            try {
                fresh(page.query)
            } catch (failure: SyncFailure) {
                if (failure.status !in listOf(404, 409, 410, 422)) throw failure
            }
        }
    }

    private fun library(page: Int): RecordResult {
        val keys = db.library(scope, revision, sync.now(), 15L * (page - 1)).executeAsList()
        val rows = keys.take(15).mapNotNull { key ->
            val saved = byKey(key) ?: return@mapNotNull null
            val q = saved.query
            Row(saved.panel.title, saved.panel.subject, screen = q.screen, id = q.id)
        }
        return RecordResult(200, hasNext = keys.size > 15, panel = Panel("offlineLibrary",
            rows = rows.ifEmpty { listOf(Row("offlinePageMissing")) }))
    }

    suspend fun open(query: Workspace, photo: ByteArray?): RecordResult {
        if (query.screen.startsWith(prefix)) {
            if (photo != null) return invalidForm()
            if (query.screen == prefix + "Library" && query.page in 1..8 &&
                query == Workspace(query.screen, page = query.page)
            ) return library(query.page)
            return changes.manage(query)
        }
        if (photo != null || !eligible(query.screen) || query.exportFormat.isNotEmpty() ||
            query.reportLocale.isNotEmpty() || query.reportAsOf.isNotEmpty()
        ) return remote(query, photo)
        if (query.save) {
            val page = load(query)
            if (page == null || !guest && query.screen !in offlineEditors) {
                return remote(query)
            }
            return changes.submit(query, page)
        }
        var offline = false
        val result = try {
            fresh(query)
        } catch (failure: SyncFailure) {
            if (!failure.unavailable && failure.status != 429) throw failure
            offline = true
            load(query)?.result() ?: if (query == Workspace("serverHome") && available()) {
                RecordResult(200, panel = Panel(if (guest) "guestHome" else "serverHome"))
            } else {
                if (failure.status == 429) throw failure
                return RecordResult(failure.status, error = "offlinePageMissing")
            }
        }
        val panel = result.panel ?: return result
        val pending = db.size(scope).executeAsOne()
        val rows = buildList {
            if (offline) add(Row("offlineWorkspace", warning = true))
            if (query == Workspace("serverHome") && (offline || panel.rows.any { eligible(it.screen) })) {
                add(link("offlineLibrary", prefix + "Library"))
            }
            if (pending > 0L) add(Row("offlineQueue", pending.toString(), screen = prefix + "Queue", warning = true))
            if (!offline && panel.rows.any { canPrepare(it) }) {
                add(Row("offlinePrepare", screen = prefix + "Prepare", id = query.pageKey()))
            }
            addAll(if (offline) panel.rows.filter { it.screen.isEmpty() || eligible(it.screen) } else panel.rows)
        }
        return result.copy(panel = if (offline) panel.copy(rows = rows, canExport = false, webPath = "", reportAsOf = "")
            else panel.copy(rows = rows))
    }

    private fun canPrepare(row: Row) = row.screen.isNotEmpty() && eligible(row.screen) &&
        (guest || row.screen in offlineEditors || row.screen in setOf("serverPlant", "serverStrain", "serverItem",
            "serverFile", "serverReminder", "serverStageSummary", "serverPlantActions"))

    suspend fun prepare(key: String, number: Int): RecordResult {
        val page = byKey(key) ?: throw SyncFailure(409)
        val linked = page.panel.rows.filter(::canPrepare).map { Workspace(it.screen, it.id) }.distinct()
        val ready = mutableListOf<Row>()
        for (next in linked.drop((number - 1) * 10).take(10)) {
            try {
                val panel = fresh(next).panel ?: continue
                if (load(next) != null) ready += Row(panel.title, panel.subject, screen = next.screen, id = next.id)
            } catch (failure: SyncFailure) {
                if (failure.status !in listOf(404, 409, 410, 422)) throw failure
            }
        }
        val count = Row("offlineReady", ready.size.toString())
        return RecordResult(200, hasNext = number * 10 < linked.size,
            panel = Panel("offlinePrepare", page.panel.subject, listOf(count) + ready))
    }

    suspend fun flush() = changes.flush()
}

internal fun invalidForm() = RecordResult(422, error = "invalidWorkspace")
