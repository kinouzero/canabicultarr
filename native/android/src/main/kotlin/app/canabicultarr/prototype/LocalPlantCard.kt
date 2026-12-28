package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private suspend fun AndroidSites.dashboardRead(query: RecordRequest): RecordResult = withContext(Dispatchers.IO) {
    val job = currentCoroutineContext()
    execute(query, cancelled = { !job.isActive })
}

@Composable
internal fun LocalPlantControls(
    engine: AndroidSites, labels: JSONObject, plant: Plant, showChannels: Boolean, open: (WorkspaceRoute) -> Unit,
    refresh: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable(plant.id) { mutableStateOf(false) }
    var care by rememberSaveable(plant.id) { mutableStateOf<String?>(null) }
    var checking by remember(plant.id) { mutableStateOf(false) }
    var error by remember(plant.id) { mutableStateOf<String?>(null) }
    if (editing) {
        PlantEditor(engine, labels, plant.siteId, plant, dismiss = { editing = false }) {
            editing = false
            refresh()
        }
    }
    care?.let { kind ->
        PlantCareEditor(engine, labels, plant, kind, dismiss = { care = null }) {
            care = null
            refresh()
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            if ("wateringPlain" in plant.careActions) {
                PlantActionButton("water", labels.getString("watering"), !checking) { care = "watering" }
            }
            if ("maintenance" in plant.careActions) {
                PlantActionButton("scissors", labels.getString("serverMaintainPlant"), !checking) { care = "maintenance" }
            }
            if (plant.stage != "archived") {
                PlantActionButton("refresh", labels.getString("plantStage"), !checking) {
                    open(WorkspaceRoute("lifecycle", plant.id))
                }
            }
            Spacer(Modifier.weight(1f))
            PlantActionButton("edit", labels.getString("editPlant"), !checking) { editing = true }
            PlantActionButton("trash", labels.getString("serverDeletePlant"), !checking) {
                // Use the current impact key and the same confirmation screen as the plant record.
                checking = true
                error = null
                scope.launch {
                    try {
                        val page = engine.dashboardRead(RecordRequest.Workspace("plant", plant.id))
                        val link = page.panel?.rows?.find { it.screen == "removeLocalPlant" }
                        if (link != null) open(WorkspaceRoute(link.screen, link.id))
                        else error = page.error ?: "plantRemovalChanged"
                    } finally {
                        checking = false
                    }
                }
            }
        }
        error?.let { Text(labels.getString(it), color = MaterialTheme.colorScheme.error) }
        if (showChannels) DashboardPlantChannels(labels, WorkspaceRoute("plantMeasurements", plant.id), open) {
            engine.dashboardRead(it)
        }
    }
}

@Composable
private fun PlantCareEditor(
    engine: AndroidSites, labels: JSONObject, plant: Plant, action: String, dismiss: () -> Unit, saved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var journal by remember(plant.id) { mutableStateOf<RecordResult?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(plant.id) { journal = engine.dashboardRead(RecordRequest.Entries(plant.id)) }
    val page = journal
    if (page == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val kind = if (action == "maintenance") "maintenance" else {
        val choices = page.careActions.filter { it == "wateringPlain" || it == "wateringWithFertilizer" }
        choices.find { it == page.wateringPreferred } ?: choices.firstOrNull()
    }
    if (page.error != null || kind == null || kind !in page.careActions) {
        AlertDialog(onDismissRequest = dismiss, text = { Text(labels.getString(page.error ?: "stageCareUnavailable")) },
            confirmButton = { TextButton(dismiss) { Text(labels.getString("cancel")) } })
        return
    }
    RecordEditor(labels, labels.getString("addEntry"), !busy, page, error, { if (!busy) dismiss() }, kind) { note, files, care ->
        if (busy) return@RecordEditor
        busy = true
        error = null
        scope.launch {
            try {
                val request = RecordRequest.AddEntry(plant.id, note, care = care, files = files.map { it.file })
                val job = currentCoroutineContext()
                val response = withContext(Dispatchers.IO) { engine.execute(request, files.entryBytes()) { !job.isActive } }
                if (response.error == null) saved() else error = response.error
            } finally {
                busy = false
            }
        }
    }
}
