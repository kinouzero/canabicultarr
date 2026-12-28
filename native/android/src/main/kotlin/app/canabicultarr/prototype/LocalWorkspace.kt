package app.canabicultarr.prototype

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.io.IOException
import java.text.DateFormat
import java.text.NumberFormat
import java.time.ZonedDateTime
import java.util.Date
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val localPreviewScreens = setOf("entryReview", "locations", "room", "zone", "locationCovers", "locationCover")
private val locationPhotoScreens = setOf("sitePhotos", "roomPhotos", "zonePhotos")
private val integerFields = setOf("order", "days", "flushDays", "start", "end", "alertDays", "amount")
private val unsignedFields = integerFields + setOf(
    "quantity", "minimum", "waterLiters", "dose", "detail", "liters", "soil", "harvestWeightGrams",
)
private val destructiveActions = setOf(
    "serverDeletePlant", "serverDeleteLocation", "serverDeleteFolder", "serverRemoveReminder", "serverRemoveSource",
    "serverRemoveStage", "serverRemoveTransition", "serverRemovePeriod", "serverRemoveDose",
    "guestRemovePlant", "guestRemovePoint", "guestOfflineDiscard", "serverOfflineDiscard",
)

private val deletionScreens = setOf("deleteStagePath", "deleteStage", "retireCareType", "deleteTemplate", "deleteEventType", "deleteMeasureType")

internal fun String.withStageIcon(icon: String?) = if (icon.isNullOrBlank()) this else "$icon $this"
internal fun WorkspaceOption.plainName(labels: JSONObject) = name.ifEmpty { labels.optString(label, label) }
internal fun WorkspaceOption.displayName(labels: JSONObject) = plainName(labels).withStageIcon(icon)

private fun WorkspacePanel.stageName(key: String, labels: JSONObject) = stageNames[key] ?: labels.optString(key, key)

private fun WorkspacePanel.stageLabel(key: String, labels: JSONObject) =
    stageName(key, labels).withStageIcon(stageIcons[key])

// Both connections open serverHome. Desktop returns a guestHome panel without web shortcuts.
internal fun WorkspacePanel.guestPage(screen: String) =
    screen.startsWith("guest") || (screen == "serverHome" && title == "guestHome")

internal fun List<WorkspaceField>.confirmationReady(edits: Map<String, String>) = all {
    (it.key != "confirm" && !it.key.startsWith("review_")) || (it.kind == "toggle" && (edits[it.key] ?: it.value) == "true")
}

internal fun RecordRequest.Workspace.archivesGuestPlant(panel: WorkspacePanel?) = id.isNotEmpty() && when (screen) {
    "guestTransition" -> values["stage"] == "archived"
    "guestApplyPath" -> panel?.rows?.any { it.label == "nextStageTarget" && it.badge == "archived" } == true
    else -> false
}

internal enum class ServerBatch(private val prefix: String) {
    PLANTS("plant_"), STRAINS("strain_");

    fun selects(key: String) = key.startsWith(prefix)

    fun ready(fields: List<WorkspaceField>, selected: Set<String>, edits: Map<String, String>): Boolean {
        if (selected.isEmpty() || fields.none { selects(it.key) && it.key in selected }) return false
        // An explicit "false" changes a trait. An empty choice means keep its current value.
        return this != STRAINS || (selected.size <= 100 && fields.any {
            !selects(it.key) && !edits[it.key].isNullOrBlank()
        })
    }

    companion object {
        fun forScreen(screen: String, id: String = "") = when (screen) {
            "serverMoveBatch", "serverCareBatch", "serverActionBatch", "serverWaterBatch" -> PLANTS
            "guestMove", "guestTransition", "guestWater", "guestFertilize", "guestMaintain" -> if (id.isEmpty()) PLANTS else null
            "serverStrainBatch" -> STRAINS
            else -> null
        }
    }
}

internal fun WorkspacePanel.lifecycleFields(edits: Map<String, String>): List<WorkspaceField> {
    val target = edits["stage"] ?: fields.firstOrNull { it.key == "stage" }?.value
    return fields.mapNotNull { field ->
        when {
            field.key != "harvestWeightGrams" -> field
            target == "maturation" -> field.copy(required = true)
            else -> null
        }
    }
}

internal data class WorkspaceRoute(val screen: String, val id: String, val locationName: String? = null) : java.io.Serializable

internal fun List<WorkspaceRoute>.completedSelectionLevels(archived: Boolean = false): Int {
    val pickers = when (last().screen) {
        "entryAttach" -> setOf("entryLibrary")
        "changePot" -> setOf("plantPots")
        "locationCover" -> setOf("locationCovers")
        "newChannel" -> setOf("channelTypes")
        "guestNewChannel" -> setOf("guestChannelTypes")
        "guestRemovePoint" -> setOf("guestRestore")
        "guestRemovePlant" -> setOf("guestPlant", "guestStagePlants", "guestStrainPlants")
        "guestArchiveStrain", "guestRestoreStrain" -> setOf("guestEditStrain")
        "guestOfflineMerge", "guestOfflineRetry", "guestOfflineDiscard" -> setOf("guestOfflineChange")
        "serverOfflineMerge", "serverOfflineRetry", "serverOfflineDiscard" -> setOf("serverOfflineChange")
        "serverEditReminder", "serverCompleteReminder", "serverRemoveReminder" -> setOf("serverReminder")
        "serverNewPeriod", "serverPeriodDose" -> setOf("serverPeriodPicker")
        "serverRemovePeriod" -> setOf("serverPeriodProducts")
        "serverEditTransition", "serverInsertStage" -> setOf("serverTransitionTargets")
        "serverStageDestination" -> setOf("serverStagePlaces")
        "serverMoveFolder" -> setOf("serverFolderPicker")
        "serverDeleteFolder" -> return if (getOrNull(lastIndex - 1)?.screen == "serverFolders") 2 else 1
        "guestTransition", "guestApplyPath" -> if (archived) {
            // The former stage and strain can disappear from the report with their last plant.
            setOf("guestTransition", "guestPlant", "guestStagePlants", "guestStrainPlants")
        } else setOf("guestTransition")
        "serverAddThreshold", "serverAddMissing" -> {
            val rules = indexOfLast { it.screen == "serverRules" }
            return if (rules >= 0) lastIndex - rules else 1
        }
        "serverMoveFile" -> setOf("serverFileDestinations")
        "serverMovePlant" -> setOf("serverPlantPlaces")
        "serverAttachLocation" -> setOf("serverChooseDeviceLocation")
        "serverAttachPlantDevice" -> setOf("serverChoosePlantDevice")
        "serverEditPlantChannel" -> setOf("serverChoosePlantChannel")
        "serverEditLocationChannel" -> setOf("serverChooseLocationChannel")
        "serverDeletePlant" -> setOf("serverPlant")
        "serverDeleteLocation" -> setOf("serverLocation")
        "serverRemoveSource" -> setOf("serverSource")
        "serverPairBluetooth" -> setOf("serverBluetoothResult")
        "serverReadBluetooth" -> setOf("serverBluetoothDevice")
        "serverUnpairBluetooth" -> setOf("serverBluetoothDevice")
        "serverActionBatch" -> setOf("serverChooseBatchAction")
        "serverRecordStage", "serverWeighPlant", "serverWaterPlant", "serverFertilizePlant", "serverMaintainPlant" ->
            setOf("serverPlantActions", "serverTemplatePicker")
        "serverAddDevice" -> setOf("serverChooseDevicePlace")
        "serverPowerSettings", "serverPumpSettings" -> setOf("serverChooseControl")
        "serverReceiveStock", "serverIssueStock", "serverTransferStock", "serverCountStock" -> setOf("serverChooseStockLocation")
        "serverChangeStrain" -> setOf("serverPlantStrains")
        "serverChangePot" -> setOf("serverPlantPots")
        "serverLinkSeedStock" -> setOf("serverSeedStocks")
        "serverLinkStrainImage" -> setOf("serverStrainImages")
        "serverLinkRecordImage" -> setOf("serverRecordImages")
        "serverSetCover" -> setOf("serverChooseCover")
        "serverAttachEventFile" -> setOf("serverEventFiles")
        "serverUploadImage" -> setOf("serverStrainImages", "serverRecordImages")
        else -> return 1
    }
    // A move completes all nested destinations. Creating a folder leaves its picker open.
    return 1 + asReversed().asSequence().drop(1).takeWhile { it.screen in pickers }.count()
}

private sealed interface WorkspaceSource {
    class Local(val engine: AndroidSites) : WorkspaceSource
    class Connected(
        val connection: AndroidConnection, val picking: (Boolean) -> Unit, val openWeb: (String) -> String?,
        val denied: (String) -> Unit, val tools: ((DeviceTool) -> Unit)?, val changed: () -> Unit,
    ) : WorkspaceSource
}

@Composable
internal fun LocalWorkspace(
    engine: AndroidSites, labels: JSONObject, root: WorkspaceRoute, close: (removedPlantId: String?) -> Unit,
) = WorkspaceNavigation(WorkspaceSource.Local(engine), labels, root, close)

@Composable
internal fun ConnectedWorkspace(
    connection: AndroidConnection, labels: JSONObject, picking: (Boolean) -> Unit, openWeb: (String) -> String?,
    denied: (String) -> Unit, tools: ((DeviceTool) -> Unit)? = null, close: (Boolean) -> Unit,
) {
    var changed by remember { mutableStateOf(false) }
    // Keep parent drafts in the navigation stack, never in the activity's persisted state.
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        val source = WorkspaceSource.Connected(connection, picking, openWeb, denied, tools) { changed = true }
        WorkspaceNavigation(source, labels, WorkspaceRoute("serverHome", "")) { close(changed) }
    }
}

@Composable
private fun WorkspaceNavigation(
    source: WorkspaceSource, labels: JSONObject, root: WorkspaceRoute, close: (removedPlantId: String?) -> Unit,
) {
    var path by rememberSaveable { mutableStateOf(listOf(root)) }
    val state = rememberSaveableStateHolder()
    val depth = path.size
    val route = path.last()
    fun pop(steps: Int) {
        if (depth != path.size) return
        if (steps >= depth) return close(null)
        repeat(steps) { state.removeState(depth - it) }
        path = path.dropLast(steps)
    }
    var home by remember { mutableStateOf<WorkspacePanel?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun openMenuRoute(target: WorkspaceRoute) {
        if (busy || depth != path.size || target == route) return
        val index = path.indexOf(target)
        if (index >= 0) pop(path.lastIndex - index)
        else path = path + target
    }

    @Composable fun page(menu: (() -> Unit)?) {
        state.SaveableStateProvider(depth) {
            WorkspacePage(source, labels, route, menu = menu, home = home, busy = { busy = it },
                onHome = { panel ->
                    home = panel
                    panel.dashboardLink()?.let { link ->
                        state.removeState(depth)
                        path = listOf(WorkspaceRoute(link.screen, link.id))
                    }
                },
                open = { if (depth == path.size) path = path + it },
                back = { pop(1) },
                saved = completed@{ archived ->
                    if (source is WorkspaceSource.Local && route.screen == "removeLocalPlant" && route.id.isNotEmpty()) {
                        // A family link can lead to another plant than the one under this workspace.
                        return@completed close(route.id.substringBefore(':'))
                    }
                    // Show the newly selected first section instead of restoring the editor link's scroll position.
                    if (route.screen == "overviewLayout") state.removeState(depth - 1)
                    // Successful confirmations invalidate the previous editor and its draft.
                    val steps = when {
                        route.screen == "retireCareType" && path.getOrNull(depth - 2)?.screen == "mergeCareType" -> 3
                        route.screen == "applyStagePath" || route.screen in deletionScreens -> 2
                        route.screen == "repot" && path.getOrNull(depth - 2)?.screen == "lifecycle" -> 2
                        // A product can also be chosen through a paginated search inside the editor.
                        route.screen == "newWateringProduct" -> depth - path.indexOfLast {
                            it.screen == "wateringProducts" || it.screen == "fertilizerPeriod"
                        } - 1
                        else -> path.completedSelectionLevels(archived)
                    }
                    pop(steps)
                },
            )
        }
    }
    if (source is WorkspaceSource.Connected) {
        DashboardFrame(enabled = home != null, menu = { dismiss ->
            home?.let { panel ->
                ConnectedMenu(labels, panel, route,
                    tools = source.tools?.let { tool -> { if (!busy) { dismiss(); tool(it) } } },
                    open = { dismiss(); openMenuRoute(it) },
                    close = { if (!busy) { dismiss(); close(null) } },
                )
            }
        }) { menu -> page(menu) }
    } else page(null)
}

@Composable
internal fun WorkspaceBatch(
    engine: AndroidSites, labels: JSONObject, kind: String, site: String, ids: List<String>,
    close: () -> Unit, complete: () -> Unit,
) {
    WorkspacePage(WorkspaceSource.Local(engine), labels, WorkspaceRoute(kind, site),
        back = close, saved = { complete() }, plantIds = ids)
}

@Composable
private fun WorkspacePage(
    source: WorkspaceSource, labels: JSONObject, route: WorkspaceRoute,
    open: ((WorkspaceRoute) -> Unit)? = null, back: () -> Unit, saved: (Boolean) -> Unit = { back() },
    plantIds: List<String> = emptyList(),
    menu: (() -> Unit)? = null, home: WorkspacePanel? = null, busy: (Boolean) -> Unit = {},
    onHome: (WorkspacePanel) -> Unit = {},
) {
    if (source is WorkspaceSource.Local && route.locationName != null) {
        FileBrowser(source.engine, labels, location = LocationGallery(route.screen, route.id, route.locationName), back = back)
        return
    }
    fun label(key: String) = labels.optString(key, key)
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val grid = rememberLazyGridState()
    var page by rememberSaveable { mutableIntStateOf(1) }
    var search by rememberSaveable { mutableStateOf("") }
    var lastSearch by remember { mutableStateOf(search.trim()) }
    var edits by rememberSaveable {
        val prefillCaption = plantIds.isNotEmpty() || route.screen == "repot"
        mutableStateOf(if (prefillCaption) mapOf("caption" to label(route.screen)) else emptyMap())
    }
    var showErrors by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(saving) { busy(saving) }
    var compact by rememberSaveable { mutableStateOf(false) }
    var findSite by rememberSaveable { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var lastPanel by remember { mutableStateOf<WorkspacePanel?>(null) }
    val daily = route.screen == "dailyActivity"
    // Load the permitted plant actions once before following the list link. Never send
    // restored search terms or a page number to the unpaginated action directory.
    var plantMenu by remember { mutableStateOf<WorkspacePanel?>(null) }
    val plantList = plantMenu?.rows?.firstOrNull { it.screen == "serverPlantList" }
    val baseQuery = when {
        plantList != null -> RecordRequest.Workspace(plantList.screen, plantList.id, page, search.trim())
        route.screen == "serverPlants" -> RecordRequest.Workspace(route.screen, route.id)
        else -> RecordRequest.Workspace(route.screen, route.id, page, search.trim(), plantIds = plantIds)
    }
    val query = if (daily) baseQuery.withActivityWindow(scheduleClock()) else baseQuery
    val batch = ServerBatch.forScreen(route.screen, route.id)
    // Local equipment selections follow the destination. Connected batches remain page-specific.
    val equipment = if (source is WorkspaceSource.Local && route.screen in localEquipmentScreens) {
        rememberSaveable(route) { mutableStateOf(EquipmentSelection()) }
    } else null
    var selected by remember(query, retry) { mutableStateOf(emptySet<String>()) }
    fun valueOf(field: WorkspaceField): String = when {
        equipment != null -> equipment.value.checked(field.key).toString()
        batch?.selects(field.key) == true -> (field.key in selected).toString()
        else -> edits[field.key] ?: field.value
    }
    var saveError by remember(query, retry) { mutableStateOf<String?>(null) }
    var entryFile by remember(query) { mutableStateOf<Document?>(null) }
    val locale = LocalConfiguration.current.locales[0]
    val picking: (Boolean) -> Unit = (source as? WorkspaceSource.Connected)?.picking ?: {}
    val savePdf = rememberFileSaver(picking, "application/pdf") { saveError = it }
    val saveFile = rememberFileSaver(picking) { saveError = it }
    val saveCsv = rememberFileSaver(picking, "text/csv") { saveError = it }
    var result by remember(query, retry) { mutableStateOf<RecordResult?>(null) }
    val panel = result?.panel
    val guest = panel?.guestPage(route.screen) == true
    val serverReport = if (source is WorkspaceSource.Connected) panel?.connectedReport(query, locale.language) else null
    val lifecycle = route.screen == "lifecycle" || route.screen == "guestTransition" && route.id.isNotEmpty()
    val fields = if (lifecycle) panel?.lifecycleFields(edits).orEmpty() else panel?.fields.orEmpty()
    val reviewPot = route.screen == "changePot" || route.screen == "serverChangePot"
    val upload = if (source is WorkspaceSource.Connected && route.screen == "serverUploadImage") {
        remember(query) { WorkspacePhotoDraft() }
    } else null
    val header = panel ?: lastPanel
    val error = saveError ?: result?.let { it.error ?: if (it.panel == null) "storageUnavailable" else null }
    val loading = result == null

    suspend fun execute(request: RecordRequest): RecordResult = when (source) {
        is WorkspaceSource.Local -> {
            val job = currentCoroutineContext()
            withContext(Dispatchers.IO) {
                source.engine.execute(request, cancelled = { !job.isActive }).also {
                    if (request is RecordRequest.Workspace && request.save && it.status == 200 && it.error == null) {
                        ReminderAlerts.refresh(context)
                    }
                }
            }
        }
        is WorkspaceSource.Connected -> {
            require(request is RecordRequest.Workspace &&
                (request.screen.startsWith("server") || request.screen.startsWith("guest")))
            val response = try {
                val photo = if (request.save) upload?.photo?.bytes else null
                withContext(Dispatchers.IO) { source.connection.workspace(request, photo) }
            } catch (failure: Exception) {
                RecordResult(500, error = AndroidConnection.error(failure))
            }
            if (response.status in setOf(401, 403, 419) ||
                response.error in setOf("sessionExpired", "accessDenied", "pairAgain", "keychainError", "unlockFailed")) {
                source.denied(response.error ?: "accessDenied")
            } else if (request.save && response.status == 200 && response.error == null) {
                source.changed()
            }
            response
        }
    }

    BackHandler { if (!saving) back() }
    LaunchedEffect(query, retry) {
        if (equipment != null) equipment.value = equipment.value.resetConfirmation()
        if (batch != null) edits = edits - "confirm"
        if (query.search.isNotEmpty() && query.search != lastSearch) delay(220)
        lastSearch = query.search
        val response = execute(query)
        if (route.screen == "serverHome") response.panel?.let(onHome)
        if (query.screen == "serverPlants" && response.panel?.rows?.any { it.screen == "serverPlantList" } == true) {
            plantMenu = response.panel
            return@LaunchedEffect
        }
        // Selection panels may consist entirely of editable fields, even on the last page.
        val emptyPage = response.panel?.let { it.fields.isEmpty() && it.rows.isEmpty() }
        if (emptyPage == true && query.page > 1 && !response.hasNext) page--
        else {
            result = response
            response.panel?.let { lastPanel = it }
        }
    }

    fun go(pageNumber: Int) {
        if (equipment != null) equipment.value = equipment.value.resetConfirmation()
        page = pageNumber
        scope.launch { grid.scrollToItem(0) }
    }

    fun perform(request: RecordRequest) {
        if (saving || loading) return
        focus.clearFocus()
        saving = true
        saveError = null
        scope.launch {
            try {
                val response = execute(request)
                when {
                    response.status != 200 || response.error != null -> saveError = response.error ?: "storageUnavailable"
                    request is RecordRequest.OpenDocument -> {
                        val file = response.data.singleOrNull() as? Document
                        if (file == null || file.id != request.id || file.path == null) saveError = "fileUnavailable"
                        else entryFile = file
                    }
                    request is RecordRequest.ExportReport ||
                        (request is RecordRequest.Workspace && request.exportFormat.isNotEmpty()) -> {
                        val pdf = response.overviewPdf
                        val file = (response.data.singleOrNull() as? ExportedDocument)?.file
                        when {
                            pdf != null ->
                                savePdf(withContext(Dispatchers.IO) { pdf.render(labels, locale) })
                            file == null -> saveError = "fileUnavailable"
                            request is RecordRequest.Workspace && request.exportFormat == "file" -> saveFile(file)
                            request is RecordRequest.Workspace && request.exportFormat == "pdf" -> savePdf(file)
                            else -> saveCsv(file)
                        }
                    }
                    else -> saved(request is RecordRequest.Workspace && request.archivesGuestPlant(panel))
                }
            } catch (_: IOException) {
                saveError = "storageUnavailable"
            } finally {
                saving = false
            }
        }
    }

    if (source is WorkspaceSource.Local && route.screen in localPreviewScreens) {
        entryFile?.let { file -> DocumentPreviewDialog(file, labels) { entryFile = null } }
    }

    fun canSubmit(): Boolean {
        if (saving || loading || upload?.ready == false) return false
        if ((batch != null || equipment != null) && (page != query.page || search.trim() != query.search)) return false
        if (equipment != null) return equipment.value.ready(fields)
        if (reviewPot && fields.any { it.key == "previous" && valueOf(it).isBlank() }) return false
        return fields.confirmationReady(edits) && (batch == null || batch.ready(fields, selected, edits))
    }

    fun submit(form: WorkspacePanel) {
        if (!canSubmit()) return
        val values = equipment?.value?.values(form.fields) ?: form.fields.associate { field ->
            val raw = if (batch == ServerBatch.STRAINS) valueOf(field).trim() else valueOf(field)
            field.key to when (field.kind) {
                "number" -> raw.trim().replace(',', '.')
                "toggle" -> (raw == "true").toString()
                else -> raw
            }
        }
        val invalid = fields.indexOfFirst { it.kind != "photo" && it.invalid(values.getValue(it.key)) }
        if (invalid >= 0) {
            showErrors = true
            saveError = "invalidWorkspace"
            val heading = if (form.searchable) 0 else 1
            val summary = if (reviewPot) form.rows.size else 0
            scope.launch { grid.animateScrollToItem(heading + summary + invalid) }
            return
        }
        perform(query.copy(save = true, values = values))
    }

    val gallery = galleryDestination(query.screen)
    val headerLinks = if (gallery == null) emptyList() else header?.rows.orEmpty().filter {
        it.screen in setOf("serverStrainBatch", "serverAddStrain", "serverAddSite", "serverAddRoom",
            "serverAddZone", "serverOfflinePrepare")
    }
    val rows = if (headerLinks.isEmpty()) panel?.rows.orEmpty() else panel?.rows.orEmpty() - headerLinks
    val dashboard = route.screen == "serverDashboard"
    val wide = gallery != null || dashboard || route.screen in setOf("serverDashboardGroup", "guestDashboard")
    val connected = if (source is WorkspaceSource.Connected && open != null) {
        ConnectedPages(labels, if (wide) scheduleClock() else ZonedDateTime.now(), { next ->
            if (next.screen.startsWith(if (guest) "guest" else "server")) {
                focus.clearFocus()
                open(next)
            }
        }, ::execute)
    } else null
    val insets = if (source is WorkspaceSource.Connected) Modifier else Modifier.safeDrawingPadding().imePadding()
    Box(Modifier.fillMaxSize().then(insets), contentAlignment = Alignment.TopCenter) {
        @Composable fun WorkspaceHeading(panel: WorkspacePanel) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(panel.stageLabel(panel.title, labels), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall)
                if (panel.subject.isNotBlank()) Text(panel.subject, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Column(Modifier.widthIn(max = if (wide) DashboardLayout.maxWidth else 820.dp).fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
            if (connected != null && (dashboard || gallery != null)) {
                ConnectedHeading(connected, header, dashboard, back, menu) {
                    if (dashboard) {
                        if (header?.searchable == true) {
                            DashboardIconButton("search", label("connectedSites")) {
                                if (findSite) { search = ""; go(1) }
                                findSite = !findSite
                            }
                        }
                        DashboardIconButton("refresh", label("refresh"), enabled = !loading) { retry++ }
                    }
                }
                if (gallery != null || findSite) {
                    ConnectedCollectionBar(connected, if (header?.searchable == true) search else null,
                        change = { if (it.length <= 120) { search = it; go(1) } },
                        links = headerLinks, plantMenu = plantMenu, compact = if (dashboard) null else compact,
                        toggle = { compact = !compact }, loading = loading,
                        refresh = { plantMenu = null; retry++ })
                }
            } else FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (menu != null) DashboardIconButton("menu", label("connectedMenu"), enabled = !saving) { menu() }
                    TextButton(onClick = back, enabled = !saving) {
                        WebIcon("arrowLeft")
                        Spacer(Modifier.width(6.dp))
                        Text(label("back"))
                    }
                }
                if (panel != null && panel.action.isNotEmpty()) {
                    // A purge refreshes the retention list directly, without skipping its parent like a deleted editor.
                    val destructive = route.screen in deletionScreens || route.screen == "removeLocalPlant" ||
                        route.screen in destructiveActions || route.screen == "purgeLocalReadings" || panel.title == "purgeLocalReadings"
                    val colors = if (destructive) ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError,
                    ) else ButtonDefaults.buttonColors()
                    Button({ submit(panel) }, enabled = canSubmit(), colors = colors) {
                        Text(if (batch == ServerBatch.STRAINS) "${label("editStrains")} (${selected.size})" else label(panel.action))
                    }
                } else if (panel?.canExport == true && (source is WorkspaceSource.Local || serverReport != null)) {
                    ReportButton(panel, query, labels, !saving, serverReport) { perform(it) }
                } else if (error != null && error != "copySaved") {
                    TextButton({ retry++ }) { Text(label("retry")) }
                }
            }
            if (header?.searchable == true && !dashboard && gallery == null) {
                WorkspaceHeading(header)
                OutlinedTextField(
                    search, { if (it.length <= 240) { search = it; go(1) } }, Modifier.fillMaxWidth(),
                    label = { Text(label("searchWorkspace")) }, singleLine = true, enabled = !saving,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    trailingIcon = if (search.isEmpty()) null else {
                        { TextButton({ search = ""; go(1) }, enabled = !saving) { Text(label("clearFilters")) } }
                    },
                )
            }
            if (error != null) {
                Text(labels.optString(error, label("storageUnavailable")),
                    color = if (error == "copySaved") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (loading || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel != null) LazyVerticalGrid(
                when {
                    daily || dashboard || (gallery != null && compact) -> GridCells.Fixed(1)
                    wide -> dashboardCells()
                    else -> GridCells.Adaptive(320.dp)
                },
                state = grid, modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (!panel.searchable && !dashboard && gallery == null) item(span = { GridItemSpan(maxLineSpan) }) { WorkspaceHeading(panel) }
                if (equipment != null) item(span = { GridItemSpan(maxLineSpan) }) {
                    EquipmentSelectionBar(labels, equipment.value, fields, !saving && !loading && search.trim() == query.search) {
                        saveError = null
                        equipment.value = it
                    }
                }
                val entry: @Composable (WorkspaceRow) -> Unit = { row ->
                    if (open != null && row.screen.isNotEmpty() &&
                        (source is WorkspaceSource.Local || row.screen.startsWith(if (guest) "guest" else "server"))) {
                        OutlinedCard(onClick = {
                            focus.clearFocus()
                            if (source is WorkspaceSource.Local && route.screen in localPreviewScreens && row.screen == "entryFile") {
                                perform(RecordRequest.OpenDocument(row.id))
                            } else {
                                val location = panel.subject.takeIf { row.screen in locationPhotoScreens }
                                if (equipment != null) equipment.value = EquipmentSelection()
                                open(WorkspaceRoute(row.screen, row.id, location))
                            }
                        }, enabled = !saving) { WorkspaceEntry(row, labels, panel) }
                    } else {
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                            WorkspaceEntry(row, labels, panel)
                        }
                    }
                }
                if (reviewPot) items(panel.rows) { row -> entry(row) }
                items(fields, key = { it.key }, span = { GridItemSpan(maxLineSpan) }) { field ->
                    if (field.kind == "photo" && upload != null && source is WorkspaceSource.Connected) {
                        WorkspacePhotoInput(upload, label(field.label), labels, !saving, source.picking) { saveError = it }
                        return@items
                    }
                    val value = valueOf(field)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (field.subject.isNotBlank()) Text(field.subject, style = MaterialTheme.typography.titleSmall)
                        val editable = !saving && (equipment == null ||
                            (!loading && search.trim() == query.search && equipment.value.canToggle(field.key)))
                        WorkspaceInput(field, labels, value, editable, showErrors && field.invalid(value)) {
                            saveError = null
                            if (equipment != null) {
                                equipment.value = equipment.value.change(field.key, it == "true")
                                return@WorkspaceInput
                            }
                            if (batch?.selects(field.key) == true) {
                                selected = if (it == "true") selected + field.key else selected - field.key
                                return@WorkspaceInput
                            }
                            val changed = edits + (field.key to it)
                            edits = if (lifecycle && field.key == "stage" && it != "maturation") {
                                changed - "harvestWeightGrams"
                            } else changed
                        }
                    }
                }
                if ((rows.isEmpty() || (gallery != null && rows.none { it.screen == gallery })) &&
                    panel.fields.isEmpty() && panel.action.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        OutlinedCard(Modifier.fillMaxWidth()) { Text(label("emptyWorkspace"), Modifier.padding(16.dp)) }
                    }
                }
                when {
                    connected != null && dashboard -> item(span = { GridItemSpan(maxLineSpan) }) {
                        ConnectedDashboard(connected, panel, home)
                    }
                    connected != null && gallery != null -> {
                        items(rows, span = { GridItemSpan(if (it.screen == gallery) 1 else maxLineSpan) }) { row ->
                            if (row.screen == gallery) ConnectedRecordCard(connected, row, panel, compact)
                            else entry(row)
                        }
                    }
                    connected != null && route.screen in setOf("guestDashboard", "serverDashboardGroup") ->
                        dashboardRows(connected, panel, entry)
                    connected != null && route.screen in setOf("serverChannels", "serverPlantChannels",
                            "serverLocationChannels", "serverFavorites") -> items(panel.rows) { row ->
                        if (row.screen == "serverChannel") ConnectedChannelTile(row, labels) { connected.go(row) }
                        else entry(row)
                    }
                    !reviewPot -> items(panel.rows) { row -> entry(row) }
                }
                if (page > 1 || result?.hasNext == true) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            TextButton({ go(page - 1) }, enabled = !saving && page > 1) { Text(label("previous")) }
                            Text(page.toString())
                            TextButton({ go(page + 1) }, enabled = !saving && result?.hasNext == true) { Text(label("next")) }
                        }
                    }
                }
                if (source is WorkspaceSource.Connected && !guest && panel.webPath.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        var webError by remember(panel.webPath) { mutableStateOf<String?>(null) }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedButton(onClick = { webError = source.openWeb(panel.webPath) },
                                modifier = Modifier.fillMaxWidth(), enabled = !saving) { Text(label("serverOpenWeb")) }
                            webError?.let {
                                Text(label(it), color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun WorkspacePanel.connectedReport(query: RecordRequest.Workspace, language: String): RecordRequest.Workspace? {
    if (!canExport || reportAsOf.isBlank() || query.screen !in setOf("serverFile", "serverTrendDay", "serverTrendWeek", "serverTrendMonth",
        "serverOverviewWeek", "serverOverviewMonth", "guestOverview", "guestReadings", "guestReadingReport",
    )) {
        return null
    }
    val format = if (query.screen == "serverFile") "file" else "csv"
    return RecordRequest.Workspace(query.screen, query.id, exportFormat = format, reportAsOf = reportAsOf,
        reportLocale = if (language == "fr") "fr" else "en")
}

@Composable
private fun ReportButton(
    panel: WorkspacePanel, query: RecordRequest.Workspace, labels: JSONObject, enabled: Boolean,
    serverReport: RecordRequest.Workspace?, export: (RecordRequest) -> Unit,
) {
    if (serverReport?.exportFormat == "file") {
        FilledTonalButton(onClick = { export(serverReport) }, enabled = enabled) { Text(labels.getString("export")) }
        return
    }
    val formats = serverReport != null || query.screen in setOf("overview", "readings", "readingReport")
    val button = if (formats) "exportReportMenu" else "exportCsv"
    val periods = query.screen == "overview" && panel.rows.any { it.screen == "sitePeriods" }
    var expanded by remember { mutableStateOf(false) }
    Box {
        FilledTonalButton(onClick = {
            if (formats) expanded = true else export(query.reportExport())
        }, enabled = enabled) { Text(labels.getString(button)) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for ((format, key) in listOf("pdf" to "exportPdf", "csv" to "exportCsv")) {
                for (days in if (periods) listOf(7, 30) else listOf(null)) {
                    val label = labels.getString(key) + (days?.let { " · " + labels.getString("stockLast$it") } ?: "")
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        expanded = false
                        val selection = if (days == null) query else query.withActivityWindow(ZonedDateTime.now(), days)
                        export(serverReport?.copy(exportFormat = format) ?: selection.reportExport(format))
                    })
                }
            }
        }
    }
}

@Composable
private fun WorkspaceSummary(value: String, description: String) {
    val colors = MaterialTheme.colorScheme
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(color = colors.primaryContainer, shape = MaterialTheme.shapes.large) {
            Text(value, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
        }
        if (description.isNotEmpty()) {
            Text(description, Modifier.align(Alignment.CenterVertically),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun StageDistribution(stages: List<StageSlice>, labels: JSONObject, panel: WorkspacePanel) {
    val colors = MaterialTheme.colorScheme
    val active = stages.filter { it.count > 0 }
    if (active.isEmpty()) {
        Text(labels.getString("noActivePlants"), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        return
    }
    val numbers = rememberLocaleFormat { NumberFormat.getIntegerInstance(it) }
    WorkspaceSummary(numbers.format(active.sumOf { it.count }), labels.getString("activePlants"))
    val lightness = if (colors.surface.luminance() < 0.5f) 0.70f else 0.34f
    // Separate neighboring hues even when the cycle includes custom stages.
    val palette = active.indices.map { Color.hsl((148f + 137.5f * it) % 360f, 0.48f, lightness) }
    DistributionBar(active.map { it.count }, palette)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        active.forEachIndexed { index, slice ->
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(8.dp).background(palette[index], CircleShape))
                Text(panel.stageName(slice.stage, labels) + "\u00a0·\u00a0" + numbers.format(slice.count),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ActivePlantShare(share: StrainShare, labels: JSONObject) {
    val numbers = rememberLocaleFormat { NumberFormat.getIntegerInstance(it) }
    val counts = numbers.format(share.active) + " / " + numbers.format(share.total)
    val fraction = if (share.total > 0) (share.active.toFloat() / share.total).coerceIn(0f, 1f) else 0f
    Text(labels.getString("activePlants") + " · " + counts,
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun ReadingTrend(samples: List<Double?>, color: Color) {
    if (samples.isEmpty()) return
    // The adjacent text describes the range and values. Keep each gap in its original time slot.
    Canvas(Modifier.fillMaxWidth().height(56.dp)) {
        val step = size.width / samples.size
        val width = minOf(step * 0.75f, 20.dp.toPx())
        samples.forEachIndexed { index, sample ->
            if (sample != null) {
                val height = maxOf(2.dp.toPx(), size.height * sample.toFloat())
                val left = (index + 0.5f) * step - width / 2
                drawRect(color, Offset(left, size.height - height), Size(width, height))
            }
        }
    }
}

@Composable
private fun WorkspaceEntry(row: WorkspaceRow, labels: JSONObject, panel: WorkspacePanel) {
    row.dailyActivity?.let {
        DailyActivityEntry(it, labels)
        return
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val accent = if (row.warning) colors.error else colors.primary
    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        row.thumbnail?.let { jpeg ->
            PhotoPreview(jpeg, labels, Modifier.size(64.dp), thumbnail = true) {
                decodeToolPhoto(Base64.decode(jpeg))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val strainCount = row.activeStrainCount
            if (row.label.isNotEmpty()) {
                Text(panel.stageLabel(row.label, labels), color = accent,
                    style = if (row.name.isEmpty() || strainCount != null) type.titleMedium else type.labelLarge)
            }
            if (strainCount != null) {
                val mostCommon = if (row.name.isBlank()) "" else labels.getString("topStrain") + " · " + row.name
                WorkspaceSummary(NumberFormat.getIntegerInstance(appLocale).format(strainCount), mostCommon)
            } else if (row.name.isNotEmpty()) {
                Text(row.name, style = type.titleMedium)
            }
            row.stageDistribution?.let { StageDistribution(it, labels, panel) }
            (row.strainShare ?: row.stageShare)?.let { ActivePlantShare(it, labels) }
            row.locationCounts?.let { PlantMetrics(labels, it) }
            row.deadlineCounts?.let { StageDeadlineMetrics(labels, it) }
            val count = row.harvestCount
            if (count != null) {
                val unit = labels.getString(if (count == 1L) "harvestedPlant" else "harvestedPlants")
                WorkspaceSummary(row.detail.displayHarvestWeight(appLocale) + "\u00a0g", NumberFormat.getIntegerInstance(appLocale).format(count) + " " + unit)
            } else if (row.stockComparison != null) {
                val stock = requireNotNull(row.stockComparison)
                Text(labels.getString("stockPeriodWithdrawn") + " · " + row.detail, style = type.bodyMedium)
                LinearProgressIndicator(
                    progress = { stock.withdrawnBar.toFloat() }, color = colors.tertiary,
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                )
                Text(labels.getString("stockCurrentBalance") + " · " + stock.balance, style = type.bodyMedium)
                LinearProgressIndicator(
                    progress = { stock.balanceBar.toFloat() },
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                )
            } else if (row.detail.isNotEmpty()) {
                val detail = if (row.label == "harvestWeightGrams") row.detail.displayHarvestWeight(appLocale) else row.detail
                Text(detail, style = type.bodyMedium, color = colors.onSurfaceVariant)
            }
            row.readingTrend?.let { ReadingTrend(it, accent) }
            if (row.at != null || row.badge.isNotEmpty() || row.warning) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (row.badge.isNotEmpty() || row.warning) {
                        val badge = panel.stageLabel(row.badge, labels)
                        Surface(color = if (row.warning) colors.errorContainer else colors.primaryContainer,
                            shape = MaterialTheme.shapes.large) {
                            val warning = when {
                                !row.warning -> ""
                                row.screen == "plant" && row.at != null -> labels.getString("overdue")
                                else -> labels.getString("warning")
                            }
                            Text(listOf(warning, badge).filter(String::isNotEmpty).joinToString(" · "),
                                Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = type.labelMedium)
                        }
                    }
                    row.at?.let {
                        Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, appLocale).format(Date(it)),
                            Modifier.align(Alignment.CenterVertically), style = type.labelMedium, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
        if (row.screen.isNotEmpty()) Text("›", Modifier.clearAndSetSemantics {}, color = accent, style = type.headlineSmall)
    }
}

private fun WorkspaceField.invalid(raw: String): Boolean {
    val value = raw.trim()
    return if (value.isEmpty()) required else when (kind) {
        "number" -> value.replace(',', '.').toBigDecimalOrNull() == null
        "choice" -> options.none { it.value == raw }
        else -> false
    }
}

@Composable
private fun WorkspaceInput(
    field: WorkspaceField, labels: JSONObject, value: String, enabled: Boolean, invalid: Boolean, change: (String) -> Unit,
) {
    val title = labels.optString(field.label, field.label) + if (field.required) " · " + labels.getString("required") else ""
    when (field.kind) {
        "sections" -> OverviewSections(field.options, labels, value, enabled, change)
        "toggle" -> {
            val checked = value == "true"
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled, Role.Switch) { change(it.toString()) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, Modifier.weight(1f))
                Switch(checked, null, enabled = enabled)
            }
        }
        "choice" -> {
            val choices = remember(field, labels) {
                buildList {
                    if (!field.required && field.options.none { it.value.isEmpty() }) {
                        val emptyLabel = when (field.label) {
                            "repotStage", "newPot" -> "keepValue"
                            else -> "unspecified"
                        }
                        add(StockChoice("", labels.getString(emptyLabel)))
                    }
                    field.options.forEach {
                        add(StockChoice(it.value, it.displayName(labels)))
                    }
                }
            }
            ChoicePicker(title, choices, value, enabled && choices.isNotEmpty(), change)
            if (invalid) Text(labels.getString("required"), color = MaterialTheme.colorScheme.error)
        }
        else -> {
            val number = field.kind == "number"
            val signedNumber = number && field.key.substringBefore(':') !in unsignedFields
            val notes = field.kind == "notes"
            OutlinedTextField(
                value, change, Modifier.fillMaxWidth(), label = { Text(title) }, enabled = enabled, isError = invalid,
                singleLine = !notes, minLines = if (notes) 4 else 1, maxLines = if (notes) 10 else 1,
                keyboardOptions = KeyboardOptions(keyboardType = when {
                    !number -> KeyboardType.Text
                    field.key in integerFields -> KeyboardType.Number
                    else -> KeyboardType.Decimal
                }),
                trailingIcon = if (!signedNumber) null else {
                    {
                        IconButton({ change(if (value.startsWith("-")) value.drop(1) else "-" + value.removePrefix("+")) },
                            enabled = enabled, modifier = Modifier.semantics { contentDescription = labels.getString("changeSign") }) {
                            Text("±", style = MaterialTheme.typography.titleLarge)
                        }
                    }
                },
            )
        }
    }
}
