package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.Plant
import app.canabicultarr.engine.RecordRequest
import app.canabicultarr.engine.WorkspaceOption
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal val localCareActions = listOf("wateringPlain", "wateringWithFertilizer", "maintenance")
private val actions = mapOf("move" to "movePlants", "stage" to "recordStage", "reminder" to "addReminder") +
    localCareActions.associateWith { it }

internal data class PlantBatchSelection(val plants: Map<String, Plant> = emptyMap(), val overLimit: Boolean = false) {
    fun set(rows: List<Plant>, selected: Boolean): PlantBatchSelection {
        val page = rows.associateBy { it.id }
        val next = if (selected) plants + page else plants - page.keys
        return if (next.size > 50) copy(overLimit = true) else PlantBatchSelection(next)
    }

    fun refresh(rows: List<Plant>): PlantBatchSelection =
        PlantBatchSelection(plants + rows.filter { it.id in plants }.associateBy { it.id })
}

@Composable
internal fun PlantSelectionBar(
    labels: JSONObject, selected: List<Plant>, checked: Boolean, enabled: Boolean,
    togglePage: (Boolean) -> Unit, cancel: () -> Unit, open: (String) -> Unit,
) {
    val available = actions.filterKeys { kind ->
        kind !in localCareActions || selected.all { kind in it.careActions }
    }
    PageSelectionBar(labels, "selectedPlants", available, selected.size, checked, togglePage, cancel, open, enabled)
}

@Composable
internal fun PageSelectionBar(
    labels: JSONObject, summary: String, commands: Map<String, String>, size: Int, checked: Boolean,
    togglePage: (Boolean) -> Unit, cancel: () -> Unit, open: (String) -> Unit, enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 400.dp * LocalDensity.current.fontScale
        val selectPage = labels.getString("selectPage")
        Row(
            Modifier.fillMaxWidth().padding(horizontal = if (compact) 4.dp else 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = togglePage)
                    .semantics { if (compact) contentDescription = selectPage },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
            ) {
                Checkbox(checked, null, enabled = enabled)
                if (!compact) Text(selectPage, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge)
            }
            Box(Modifier.weight(1f, fill = false)) {
                Button({ expanded = true }, enabled = enabled && size > 0, contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text(labels.getString(summary) + " · $size  ▾")
                }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    commands.forEach { (kind, key) ->
                        DropdownMenuItem(text = { Text(labels.getString(key)) }, onClick = {
                            expanded = false
                            open(kind)
                        })
                    }
                }
            }
            IconButton(onClick = cancel, modifier = Modifier.semantics {
                contentDescription = labels.getString("cancelSelection")
            }) {
                Text("×", style = MaterialTheme.typography.headlineSmall)
            }
        }
    }
}

@Composable
internal fun PlantLocationFields(
    labels: JSONObject, room: String, zone: String, enabled: Boolean,
    roomChanged: (String) -> Unit, zoneChanged: (String) -> Unit,
) {
    val invalid = zone.isNotBlank() && room.isBlank()
    OutlinedTextField(room, roomChanged, Modifier.fillMaxWidth(), singleLine = true,
        enabled = enabled, label = { Text(labels.getString("room")) }, isError = invalid)
    OutlinedTextField(zone, zoneChanged, Modifier.fillMaxWidth(), singleLine = true,
        enabled = enabled, label = { Text(labels.getString("zone")) }, isError = invalid)
    if (invalid) Text(labels.getString("invalidLocation"), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun PlantBatchEditor(
    engine: AndroidSites, labels: JSONObject, site: String, siteName: String, plants: List<Plant>,
    stageOptions: List<WorkspaceOption>, kind: String, dismiss: () -> Unit, saved: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val ids = plants.map { it.id }
    val title = labels.getString(actions.getValue(kind))
    val form = rememberSaveableStateHolder()
    var request by remember { mutableStateOf<RecordRequest.BatchPlants?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val pending = request
    if (pending == null) {
        form.SaveableStateProvider(kind) {
            if (kind == "move") {
                var room by rememberSaveable { mutableStateOf("") }
                var zone by rememberSaveable { mutableStateOf("") }
                AlertDialog(
                    onDismissRequest = dismiss,
                    title = { Text(title) },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(siteName, style = MaterialTheme.typography.titleMedium)
                            Text(labels.getString("toSite"))
                            PlantLocationFields(labels, room, zone, true, { room = it }, { zone = it })
                        }
                    },
                    confirmButton = {
                        Button(enabled = room.isNotBlank() || zone.isBlank(), onClick = {
                            request = RecordRequest.BatchPlants(site, ids, kind, room.trim(), zone.trim())
                        }) { Text(labels.getString("next")) }
                    },
                    dismissButton = { TextButton(dismiss) { Text(labels.getString("cancel")) } },
                )
            } else {
                ScheduleEditor(labels, title, ids.first(), kind == "stage", null, stageOptions, null,
                    true, null, dismiss, reviewBatch = true) { draft ->
                    request = when (draft) {
                        is RecordRequest.RecordStage -> RecordRequest.BatchPlants(site, ids, kind,
                            stage = draft.stage, dueAt = draft.dueAt, label = draft.reminderLabel)
                        is RecordRequest.AddReminder -> RecordRequest.BatchPlants(site, ids, kind,
                            dueAt = draft.dueAt, label = draft.label)
                        else -> null
                    }
                }
            }
        }
        return
    }

    fun back() {
        if (!busy) { error = null; request = null }
    }

    fun confirm() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val job = currentCoroutineContext()
                val response = withContext(Dispatchers.IO) {
                    engine.execute(pending, cancelled = { !job.isActive }).also {
                        if (it.error == null && kind != "move") ReminderAlerts.refresh(context)
                    }
                }
                error = response.error
                if (error == null) saved()
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::back, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(labels.getString("batchConfirm") + " (" + plants.size + ")", style = MaterialTheme.typography.titleMedium)
                val details = listOfNotNull(
                    siteName, pending.room?.takeIf(String::isNotBlank), pending.zone?.takeIf(String::isNotBlank),
                    pending.stage?.let { stage ->
                        stageOptions.find { it.value == stage }?.displayName(labels) ?: labels.optString(stage, stage)
                    },
                    pending.label?.takeIf { kind == "reminder" },
                    pending.dueAt?.let { DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, appLocale).format(Date(it)) },
                )
                Text(details.joinToString("  ›  "), color = MaterialTheme.colorScheme.primary)
                if (kind == "stage") Text(labels.getString("batchStageHint"))
                error?.let { Text(labels.optString(it, labels.getString("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
                HorizontalDivider()
                plants.forEach { Text((it.name ?: it.strain) + "  #" + it.id.take(8)) }
            }
        },
        confirmButton = { Button(::confirm, enabled = !busy) { Text(labels.getString(if (busy) "busy" else "save")) } },
        dismissButton = { TextButton(::back, enabled = !busy) { Text(labels.getString("back")) } },
    )
}
