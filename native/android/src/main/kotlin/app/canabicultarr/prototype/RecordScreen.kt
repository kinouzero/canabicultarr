package app.canabicultarr.prototype

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun java.math.BigDecimal.formatQuantity(locale: java.util.Locale) = java.text.NumberFormat.getNumberInstance(locale)
    .apply { maximumFractionDigits = 6 }.format(this)

internal fun String.displayHarvestWeight(locale: java.util.Locale) = toBigDecimalOrNull()?.formatQuantity(locale) ?: this

private val plantTabs = mapOf("journal" to "journal", "filesTab" to "folder", "cycle" to "refresh", "reminders" to "bell")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecordScreen(
    engine: AndroidSites, labels: JSONObject, site: String?, plant: String?,
    title: String, workspace: (() -> Unit)? = null, openSuggestions: ((String) -> Unit)? = null,
    showPlants: ((String) -> Unit)? = null, back: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf("journal") }
    var details by rememberSaveable(plant) { mutableStateOf<WorkspaceRoute?>(null) }
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var page by rememberSaveable { mutableIntStateOf(1) }
    var result by remember { mutableStateOf<RecordResult?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var strainOpen by rememberSaveable { mutableStateOf(false) }
    var editingPlant by rememberSaveable { mutableStateOf(false) }
    var summary by remember { mutableStateOf<Plant?>(null) }
    var reminder by rememberSaveable { mutableStateOf<ReminderDraft?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<AtomicBoolean?>(null) }
    val clock = scheduleClock()
    val today = clock.toLocalDate()
    var agenda by rememberSaveable(site) { mutableStateOf(AgendaWindow(today, siteId = site)) }
    var currentStage by rememberSaveable { mutableStateOf<String?>(null) }
    var stageOptions by remember { mutableStateOf(emptyList<WorkspaceOption>()) }
    val ready = pending == null
    val createLabel = when {
        plant == null -> null
        tab == "cycle" -> "recordStage"
        tab == "reminders" -> "addReminder"
        tab == "journal" -> "addEntry"
        else -> null
    }?.let(labels::getString)

    fun run(number: Int, save: RecordRequest? = null, files: List<EntryAttachment> = emptyList()) {
        if (pending != null) return
        error = null
        if (tab == "filesTab" && summary != null) return
        val stop = AtomicBoolean()
        pending = stop
        scope.launch {
            try {
                if (save != null) {
                    val saved = withContext(Dispatchers.IO) {
                        val response = engine.execute(save, files.entryBytes(), stop::get)
                        if (response.error == null) when (save) {
                            is RecordRequest.AddReminder, is RecordRequest.RecordStage,
                            is RecordRequest.UpdateReminder, is RecordRequest.CompleteReminder ->
                                ReminderAlerts.refresh(context)
                            else -> Unit
                        }
                        response
                    }
                    if (saved.error != null) {
                        error = saved.error
                        return@launch
                    }
                    editing = false
                    reminder = null
                    result = null
                    page = 1
                }
                if (plant != null && (summary == null || save != null || number == page)) {
                    val read = withContext(Dispatchers.IO) { engine.execute(RecordRequest.GetPlant(plant), cancelled = stop::get) }
                    if (read.error != null) {
                        error = read.error
                        return@launch
                    }
                    summary = read.data.single() as Plant
                    stageOptions = read.stageOptions
                }
                val request = when {
                    plant == null -> agenda.request(number, clock.zone)
                    tab == "cycle" -> RecordRequest.Stages(plant, number)
                    tab == "reminders" -> RecordRequest.Reminders(plant, number)
                    tab == "filesTab" -> return@launch
                    else -> RecordRequest.Entries(plant, number)
                }
                val response = withContext(Dispatchers.IO) { engine.execute(request, cancelled = stop::get) }
                if (response.error == null) {
                    page = number
                    result = response
                    if (tab == "cycle" && number == 1) {
                        currentStage = (response.data.firstOrNull() as? Stage)?.stage
                    }
                }
                error = response.error
            } finally {
                pending = null
            }
        }
    }

    fun editReminder(id: String, label: String, dueAt: Long) {
        error = null
        reminder = ReminderDraft(id, label, dueAt)
    }

    fun resetPage() {
        result = null
        page = 1
        run(1)
    }

    val scroll = rememberLazyListState()
    LaunchedEffect(tab, page, agenda) { scroll.scrollToItem(0) }

    details?.let {
        LocalWorkspace(engine, labels, it) { removedPlantId ->
            details = null
            if (plant != null && plant == removedPlantId) back()
        }
        return
    }

    LaunchedEffect(if (plant == null) clock.zone to today else null) { run(page) }
    DisposableEffect(Unit) { onDispose { pending?.set(true) } }

    if (strainOpen) {
        summary?.let { record ->
            StrainDialog(engine, labels, record.strainId, dismiss = { strainOpen = false }, showPlants = showPlants) {
                strainOpen = false
                summary = record.copy(strain = it.name, traits = it.traits)
            }
        }
    }
    if (editingPlant && site != null) {
        summary?.let { record ->
            PlantEditor(engine, labels, site, record, dismiss = { editingPlant = false }) {
                summary = it
                editingPlant = false
            }
        }
    }
    val locale = appLocale
    val dates = remember(locale, clock.zone) {
        DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, locale).apply {
            timeZone = java.util.TimeZone.getTimeZone(clock.zone)
        }
    }
    val frame = if (plant == null) Modifier else Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 760.dp)
    Column(Modifier.safeDrawingPadding().then(frame).fillMaxSize().padding(horizontal = DashboardLayout.gap, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            DashboardIconButton("chevronLeft", labels.getString("back"), onClick = back)
            Text(labels.getString(if (plant != null) "serverPlant" else if (site == null) "agenda" else "agendaSite"),
                Modifier.weight(1f).padding(horizontal = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!ready) {
                DashboardIconButton("close", labels.getString("cancel")) { pending?.set(true) }
            } else {
                if (workspace != null) DashboardIconButton("layoutGrid", labels.getString("workspace"), onClick = workspace)
                if (tab != "filesTab") DashboardIconButton("refresh", labels.getString("refresh")) { run(page) }
                if (createLabel != null) {
                    DashboardIconButton("plus", createLabel, tab != "cycle" || result != null) {
                        error = null
                        editing = true
                    }
                }
                if (summary != null) DashboardIconButton("edit", labels.getString("edit")) {
                    error = null
                    editingPlant = true
                }
            }
        }
        if (plant != null) {
            PrimaryScrollableTabRow(selectedTabIndex = plantTabs.keys.indexOf(tab), edgePadding = 0.dp, minTabWidth = 64.dp) {
                plantTabs.forEach { (key, icon) ->
                    Tab(selected = tab == key, enabled = ready, onClick = {
                        if (tab != key) { tab = key; resetPage() }
                    }) {
                        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            WebIcon(icon, size = 16.dp)
                            Text(labels.getString(key), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                    }
                }
            }
        }
        if (!editing) {
            error?.let {
                Text(labels.optString(it, labels.getString("storageUnavailable")),
                    color = MaterialTheme.colorScheme.error)
            }
        }
        @Composable fun PlantHeading() {
            summary?.let { record ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    PlantSummary(record, labels, clock, title, detail = true, showReminder = tab != "reminders",
                        openSuggestions = if (ready) openSuggestions else null,
                        openPot = if (ready) ({ details = WorkspaceRoute("plantPots", record.id) }) else null,
                    ) { strainOpen = true }
                }
            }
        }
        if (tab == "filesTab") {
            summary?.let { record ->
                FileBrowser(engine, labels, plant = record, onPending = { pending = it })
            }
        } else LazyColumn(Modifier.weight(1f), state = scroll, verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
            item {
                if (plant == null) {
                    Text(title, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (site == null) ReminderAlertSwitch(labels)
                    AgendaCalendar(labels, agenda, today, result?.dayCounts.orEmpty(), ready) {
                        if (agenda != it) { agenda = it; resetPage() }
                    }
                } else PlantHeading()
            }
            if (plant != null && tab == "cycle") {
                item {
                    FilledTonalButton(onClick = { details = WorkspaceRoute("lifecycle", plant) }, modifier = Modifier.fillMaxWidth(),
                        enabled = ready && summary != null) {
                        Text(labels.getString("stageActions"))
                    }
                }
            }
            if (result?.data?.isEmpty() == true) {
                item {
                    val empty = when {
                        plant == null && agenda.history -> "emptyAgendaHistory"
                        plant == null && agenda.day != null -> "emptyDay"
                        plant == null || tab == "reminders" -> "emptyReminders"
                        tab == "cycle" -> "emptyCycle"
                        else -> "emptyJournal"
                    }
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(20.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically) {
                            WebIcon(if (plant == null) "calendar" else plantTabs.getValue(tab), tint = MaterialTheme.colorScheme.primary)
                            Text(labels.getString(empty), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            val rows = result?.data.orEmpty()
            itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
                when (row) {
                    is Stage -> StageHistoryRow(row, labels, dates, page == 1 && row.id == result?.data?.firstOrNull()?.id)
                    is Reminder -> ReminderItem(labels, row.label, row.dueAt, clock, ready,
                        reminderStage = row.reminderStage, reminderStageName = row.reminderStageName,
                        edit = { editReminder(row.id, row.label, row.dueAt) }) {
                        run(1, RecordRequest.CompleteReminder(row.id))
                    }
                    is ScheduledReminder -> ReminderItem(labels, row.label, row.dueAt, clock, ready,
                        (if (site == null) row.siteName + " · " else "") + (row.plantName ?: row.strain) + " #" + row.plantId.take(8),
                        reminderStage = row.reminderStage, reminderStageName = row.reminderStageName, activityKey = row.activityKey,
                        edit = { editReminder(row.id, row.label, row.dueAt) }) {
                        run(1, RecordRequest.CompleteReminder(row.id))
                    }
                    is JournalEntry -> {
                        val previous = rows.getOrNull(index - 1) as? JournalEntry
                        JournalHistoryRow(row, previous?.occurredAt, labels, clock.zone, ready) {
                            details = WorkspaceRoute("entryReview", row.id)
                        }
                    }
                    else -> Unit
                }
            }
        }
        if (tab != "filesTab" && (page > 1 || result?.hasNext == true)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.gap, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically) {
                DashboardIconButton("chevronLeft", labels.getString("previous"), ready && page > 1) { run(page - 1) }
                Text(page.toString(), style = MaterialTheme.typography.titleSmall)
                DashboardIconButton("chevronRight", labels.getString("next"), ready && result?.hasNext == true) { run(page + 1) }
            }
        }
    }
    val editorTitle = if (reminder != null) labels.getString("editReminder") else createLabel
    if ((editing || reminder != null) && editorTitle != null) {
        fun dismiss() {
            if (ready) { editing = false; reminder = null; error = null } else pending?.set(true)
        }
        if (reminder != null || (plant != null && (tab == "cycle" || tab == "reminders"))) {
            ScheduleEditor(labels, editorTitle, plant, tab == "cycle", currentStage,
                result?.stageOptions.orEmpty().ifEmpty { stageOptions }, reminder, ready, error, ::dismiss) {
                run(1, it)
            }
        } else if (plant != null) {
            RecordEditor(labels, editorTitle, ready, result, error, ::dismiss) { value, files, care ->
                val request = RecordRequest.AddEntry(plant, value, care = care)
                run(1, if (files.isEmpty()) request else request.copy(files = files.map { it.file }), files)
            }
        }
    }
}

@Composable
private fun StageHistoryRow(row: Stage, labels: JSONObject, dates: DateFormat, current: Boolean) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = { WebIcon(stageIcon(row.stage, row.stageIcon), tint = MaterialTheme.colorScheme.primary) },
            overlineContent = if (current) {
                { Text(labels.getString("currentStage"), color = MaterialTheme.colorScheme.primary) }
            } else null,
            headlineContent = { Text(row.stageName ?: labels.optString(row.stage, row.stage)) },
            supportingContent = {
                Column {
                    row.actionName?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    row.harvestWeightGrams?.let {
                        Text(labels.getString("harvestWeightGrams") + " · " + it.displayHarvestWeight(appLocale),
                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Text(dates.format(Date(row.startedAt)))
                    row.stageDueAt?.let { Text(labels.getString("stageDue") + " · " + dates.format(Date(it))) }
                }
            },
        )
    }
}

private val careDecimal = Regex("[0-9]{1,9}([.][0-9]{1,3})?")

private fun String.careAmount() = trim().replace(',', '.').takeIf { careDecimal.matches(it) }
    ?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it <= 1_000_000.toBigDecimal() }

@Composable
internal fun RecordEditor(
    labels: JSONObject, title: String, ready: Boolean, journal: RecordResult?, error: String?,
    dismiss: () -> Unit, initialKind: String = "localNote", save: (String, List<EntryAttachment>, LocalCare?) -> Unit,
) {
    val requestId = rememberSaveable { java.util.UUID.randomUUID().toString() }
    var kind by rememberSaveable { mutableStateOf(initialKind) }
    // Keep an independent draft for each action. A changed rule must not turn a draft into a note.
    var details by rememberSaveable { mutableStateOf(emptyMap<String, String>()) }
    var lines by rememberSaveable(stateSaver = listSaver<Map<String, List<LocalSupply>>, String>(
        save = { drafts -> drafts.flatMap { (action, rows) ->
            rows.flatMap { listOf(action, it.itemId, it.quantity, it.perLiter.toString()) }
        } },
        restore = { it.chunked(4).groupBy({ row -> row.first() }) { (_, id, amount, dose) ->
            LocalSupply(id, amount, dose.toBoolean())
        } },
    )) { mutableStateOf(emptyMap()) }
    fun selectAction(next: String) {
        // A missing entry is a new draft. Empty values and removed products are intentional edits.
        if (next !in details && (next == "wateringPlain" || next == "wateringWithFertilizer")) {
            details = details + (next to journal?.waterLiters.orEmpty())
            if (next == "wateringWithFertilizer") lines = lines + (next to journal?.wateringProducts.orEmpty())
        }
        kind = next
    }
    LaunchedEffect(initialKind) {
        if (kind == initialKind) selectAction(initialKind)
    }
    val detail = details[kind].orEmpty()
    val supplies = lines[kind].orEmpty()
    fun updateSupplies(rows: List<LocalSupply>) { lines = lines + (kind to rows) }
    val kinds = listOf("localNote") + localCareActions
        .filter { it in journal?.careActions.orEmpty() }
        .sortedByDescending { it == journal?.wateringPreferred }
    val allowed = kind in kinds
    val care = kind != "localNote"
    val items = journal?.careItems.orEmpty()
    val valid = allowed && detail.isNotBlank() &&
        supplies.all { line -> items.any { it.id == line.itemId } && line.quantity.isNotBlank() }
    var value by rememberSaveable { mutableStateOf("") }
    val attachments = rememberEntrySelection(ready)
    AlertDialog(
        onDismissRequest = dismiss, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (kinds.size > 1 || care) {
                    ChoicePicker(labels.getString("localAction"), kinds.map { StockChoice(it, labels.getString(it)) },
                        kind, ready, ::selectAction)
                    if (kind != "maintenance") WateringHint(labels, journal?.wateringHint)
                }
                if (!allowed && ready && error == null) {
                    Text(labels.getString(kind) + " · " + labels.getString("stageCareUnavailable"),
                        color = MaterialTheme.colorScheme.error)
                }
                if (care) {
                    OutlinedTextField(detail, { details = details + (kind to it) }, singleLine = true, enabled = ready,
                        keyboardOptions = KeyboardOptions(keyboardType = if (kind == "maintenance") KeyboardType.Text else KeyboardType.Decimal),
                        label = { Text(labels.getString(if (kind == "maintenance") "careType" else "waterLiters")) })
                    val warning = journal?.wateringWarning.orEmpty()
                    if ((kind == "wateringPlain" && warning == "wateringFlush") ||
                        (kind == "wateringWithFertilizer" && warning == "wateringStockMissing")
                    ) {
                        Text(labels.getString(warning), color = MaterialTheme.colorScheme.error)
                    }
                    if (kind != "wateringPlain" && (items.isNotEmpty() || supplies.isNotEmpty())) {
                        val available = items.filter { item -> supplies.none { it.itemId == item.id } }
                        supplies.forEachIndexed { index, line ->
                            key(line.itemId) {
                                val product = items.find { it.id == line.itemId }
                                Text(product?.name ?: labels.getString("careUnavailable"))
                                fun change(updated: LocalSupply) {
                                    updateSupplies(supplies.toMutableList().apply { set(index, updated) })
                                }
                                if (kind == "wateringWithFertilizer") {
                                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Checkbox(line.perLiter, { change(line.copy(perLiter = it)) }, enabled = ready)
                                        Text(labels.getString("careDose"))
                                    }
                                }
                                OutlinedTextField(line.quantity, { change(line.copy(quantity = it)) },
                                    singleLine = true, enabled = ready,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    label = { Text(labels.getString(if (line.perLiter) "careDose" else "careQuantity")) })
                                if (line.perLiter) {
                                    val liters = detail.careAmount()
                                    val dose = line.quantity.careAmount()
                                    if (liters != null && dose != null) {
                                        val format = java.text.NumberFormat.getNumberInstance(appLocale).apply { maximumFractionDigits = 6 }
                                        Text(labels.getString("careQuantity") + " · " + format.format(liters * dose))
                                    }
                                }
                                TextButton({ updateSupplies(supplies - line) }, enabled = ready) {
                                    Text(labels.getString("careRemove"))
                                }
                            }
                        }
                        if (available.isNotEmpty() && supplies.size < 20) {
                            ChoicePicker(labels.getString("careAdd"), available, null, ready) {
                                updateSupplies(supplies + LocalSupply(it, "", kind == "wateringWithFertilizer"))
                            }
                        }
                        if (journal?.moreCareItems == true) Text(labels.getString("careItemLimit"))
                    }
                }
                OutlinedTextField(
                    value, { value = it }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 5, enabled = ready,
                    label = { Text(labels.getString("note")) }
                )
                EntryFilePicker(labels, attachments, ready)
                error?.let { Text(labels.optString(it, labels.getString("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({
                val action = if (!care) null else LocalCare(requestId, kind, labels.getString(kind), detail,
                    supplies = supplies)
                save(value, attachments.files, action)
            }, enabled = ready && (if (care) valid else value.isNotBlank()) && attachments.ready) {
                Text(labels.getString("save"))
            }
        },
        dismissButton = { TextButton(dismiss) { Text(labels.getString("cancel")) } }
    )
}

internal fun ContentResolver.readPhoto(uri: Uri, limit: Int = MAX_MEDIA_BYTES): ByteArray = try {
    openInputStream(uri)?.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (output.size() + read > limit) return@use byteArrayOf()
            output.write(buffer, 0, read)
        }
        output.toByteArray()
    } ?: byteArrayOf()
} catch (_: IOException) {
    byteArrayOf()
} catch (_: SecurityException) {
    byteArrayOf()
}
