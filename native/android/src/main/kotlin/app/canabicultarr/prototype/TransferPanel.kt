package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.io.encoding.Base64
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
internal fun rememberFileSaver(
    picking: (Boolean) -> Unit = {}, mimeType: String = "application/octet-stream", message: (String) -> Unit,
): (FileCopy) -> Unit {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<FileCopy?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mimeType)) { uri ->
        picking(false)
        val copy = pending
        pending = null
        if (uri != null && copy != null) {
            scope.launch {
                message(withContext(Dispatchers.IO) {
                    try {
                        checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(Base64.decode(copy.content)) }
                        "copySaved"
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        "storageUnavailable"
                    }
                })
            }
        }
    }
    return { copy ->
        pending = copy
        picking(true)
        try {
            save.launch(copy.name)
        } catch (failure: RuntimeException) {
            pending = null
            picking(false)
            if (failure !is ActivityNotFoundException && failure !is SecurityException) throw failure
            message("storageUnavailable")
        }
    }
}

@Composable
internal fun TransferPanel(
    media: ConnectedMedia, labels: JSONObject, enabled: Boolean, picking: (Boolean) -> Unit,
    submit: (MediaAction, ByteArray?, () -> Unit) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val date = rememberLocaleFormat { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(it).withZone(ZoneId.systemDefault()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var linked by remember { mutableStateOf<PlantDirectoryLink?>(null) }
    val currentLink = remember(media, linked) { linked?.refreshed(media) }
    var target by remember { mutableStateOf<MediaAction?>(null) }
    var search by remember { mutableStateOf("") }
    var ids by remember(media.results) { mutableStateOf(emptySet<String>()) }
    var confirmation by remember { mutableStateOf<MediaAction?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }
    val ready = enabled && !reading
    fun label(key: String) = labels.getString(key)
    fun send(action: MediaAction, data: ByteArray?) = submit(action, data) {
        if (action.kind == "watering" || action.kind == "maintenance") selected = null
    }
    fun choose(launch: () -> Unit) {
        message = null
        picking(true)
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            picking(false)
            message = "storageUnavailable"
        }
    }

    val photo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picking(false)
        val action = target
        target = null
        if (uri != null && action != null) {
            reading = true
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { resolver.readPhoto(uri, TRANSFER_LIMIT) }
                reading = false
                if (bytes.isEmpty()) message = if (action.kind == "addPhoto") "photoHint" else "careFileHint"
                else send(action, bytes)
            }
        }
    }
    fun attach(action: MediaAction) {
        val images = arrayOf("image/jpeg", "image/png", "image/webp")
        target = action
        choose { photo.launch(if (action.kind == "addPhoto") images else images + "application/pdf") }
    }
    val save = rememberFileSaver(picking) { message = it }
    LaunchedEffect(media) {
        message = null
        linked = currentLink
        if (selected != null && media.plants.orEmpty().none { it.id == selected }) selected = null
        media.export?.let(save)
    }

    HorizontalDivider()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = ready, onClick = { send(MediaAction("gallery"), null) }) { Text(label("loadPlants")) }
        OutlinedButton(enabled = ready, onClick = { send(MediaAction("findFiles", search = search), null) }) {
            Text(label("offlineFiles"))
        }
    }
    message?.let { Text(label(it)) }
    media.overview?.let { overview ->
        var expanded by remember { mutableStateOf(false) }
        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { expanded = !expanded }) {
            Text(label("connectedDashboard"), Modifier.weight(1f))
            Text(label(if (expanded) "collapse" else "expand"))
        }
        if (expanded) {
            PlantSummaryCard(overview.summary, labels, date) {
                Text(label("connectedWateringHint"), style = MaterialTheme.typography.bodySmall)
                overview.priorities.forEach { item ->
                    val reason = item.reason
                    val parts = listOfNotNull(label(reason.label), reason.value,
                        reason.time?.let { date.format(Instant.ofEpochMilli(it)) }) + reason.terms.map(::label)
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = ready, onClick = {
                        linked = null
                        selected = item.id
                        expanded = false
                    }) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(item.label)
                            Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (overview.remaining > 0) Text(label("connectedMoreDue"))
            }
        }
    }
    media.imports?.let { options ->
        val plan = media.transfer?.takeIf { it.locationId != null }
        var source by remember { mutableStateOf(plan?.id) }
        var location by remember { mutableStateOf(plan?.locationId) }
        var strain by remember { mutableStateOf(plan?.strainId) }
        Text(label("copyNewPlant"), style = MaterialTheme.typography.titleMedium)
        Text(label("plantUploadInfo"))
        if (options.truncated) Text(label("plantUploadLimit"))
        ChoicePicker(label("plantSource"), options.plants, source, ready) { source = it }
        ChoicePicker(label("plantDestination"), options.locations, location, ready) { location = it }
        ChoicePicker(label("plantStrain"), options.strains, strain, ready) { strain = it }
        val valid = options.plants.any { it.id == source } && options.locations.any { it.id == location } &&
            options.strains.any { it.id == strain }
        OutlinedButton(enabled = ready && valid, modifier = Modifier.fillMaxWidth(), onClick = {
            send(MediaAction("copyNewPlant", id = source, locationId = location, strainId = strain), null)
        }) { Text(label("plantUploadPreview")) }
        if (plan != null && plan.id == source && plan.locationId == location && plan.strainId == strain) {
            PlantPreview(plan, labels, ready) { send(it, null) }
        }
        HorizontalDivider()
    }
    if (media.strains.isNotEmpty() || media.locations.isNotEmpty()) {
        Text(label("catalogBrowse"), style = MaterialTheme.typography.titleMedium)
        DirectoryPicker(label("strain"), media.strains, labels, date, ready, false, media.plants) { linked = it }
        DirectoryPicker(label("plantLocation"), media.locations, labels, date, ready, true, media.plants) { linked = it }
        HorizontalDivider()
    }
    if (media.catalogSyncedAt != null || media.catalogExpiresAt != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            fun timestamp(key: String, ms: Long) = label(key) + " · " + date.format(Instant.ofEpochMilli(ms))
            media.catalogSyncedAt?.let { Text(timestamp("catalogLastSync", it), style = MaterialTheme.typography.bodySmall) }
            media.catalogExpiresAt?.let { Text(timestamp("catalogAccessUntil", it), style = MaterialTheme.typography.bodySmall) }
        }
    }
    media.plants?.let { plants ->
        if (plants.isEmpty()) Text(label("galleryEmpty")) else {
            val current = plants.find { it.id == selected }
            ConnectedPlantPicker(plants, current, labels, date, ready, currentLink, clearLink = { linked = null }) {
                selected = it
            }
            if (current != null) {
                if (current.facts.isNotEmpty()) {
                    PlantSummaryCard(current.facts, labels, date, current.scheduleGroup)
                }
                PlantDirectoryDetails(current, media, labels, date, ready) { linked = it }
                PlantAccess(current, labels)
                if (current.canCopy) {
                    val plan = media.transfer?.takeIf { it.locationId == null && it.id == current.id && it.version == current.version }
                    OutlinedButton(enabled = ready, modifier = Modifier.fillMaxWidth(), onClick = {
                        send(MediaAction("copyPlant", current.id, current.version), null)
                    }) { Text(label("plantTransfer")) }
                    if (plan != null) PlantPreview(plan, labels, ready) { send(it, null) }
                }
                if (current.canMaintain || current.canWater) {
                    key(current.id, current.version, current.products.map { it.id }) {
                        CareComposer(current, labels, ready) { action, file ->
                            if (file) attach(action) else send(action, null)
                        }
                    }
                }
                if (current.canAttach) {
                    Text(label("photoHint"), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(enabled = ready, onClick = {
                        attach(MediaAction("addPhoto", current.id, current.version))
                    }) { Text(label("attach")) }
                }
            }
        }
        if (media.truncated) Text(label("galleryTruncated"))
    }
    if (media.careDrafts.isNotEmpty()) Text(label("pendingCare"), style = MaterialTheme.typography.titleMedium)
    media.careDrafts.forEach { row ->
        Text(row.label ?: label("careUnknown"))
        Text(date.format(Instant.ofEpochMilli(row.createdAt)), style = MaterialTheme.typography.labelMedium)
        row.kind?.let { Text(label(it)) }
        row.detail?.takeIf { it.isNotBlank() }?.let { Text(it) }
        if (row.attached) Text(label("careAttached"))
        row.error?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
        row.retryAt?.let { Text(label("retryAt") + " " + date.format(Instant.ofEpochMilli(it))) }
        if (row.paused) {
            if (row.version != null) OutlinedButton(enabled = ready, onClick = {
                confirmation = MediaAction("retryCare", row.id, row.version, row.attempts)
            }) { Text(label("retryCare")) }
            TextButton(enabled = ready, onClick = {
                confirmation = MediaAction("discardCare", row.id, attempts = row.attempts)
            }) { Text(label("discardCare"), color = MaterialTheme.colorScheme.error) }
        }
    }
    if (media.uploads.isNotEmpty()) Text(label("pendingPhotos"), style = MaterialTheme.typography.titleMedium)
    media.uploads.forEach { row ->
        Text(row.label ?: label("photoUnavailable"))
        Text(date.format(Instant.ofEpochMilli(row.createdAt)), style = MaterialTheme.typography.labelMedium)
        row.error?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
        row.retryAt?.let { Text(label("retryAt") + " " + date.format(Instant.ofEpochMilli(it))) }
        if (row.paused) {
            if (row.version != null) {
                OutlinedButton(enabled = ready, onClick = {
                    confirmation = MediaAction("retryPhoto", row.id, row.version, row.attempts)
                }) { Text(label("retryPhoto")) }
            }
            TextButton(enabled = ready, onClick = {
                confirmation = MediaAction("discardPhoto", row.id, attempts = row.attempts)
            }) { Text(label("discardPhoto"), color = MaterialTheme.colorScheme.error) }
        }
    }
    if (media.files.isNotEmpty()) {
        Text(label("offlineFiles"), style = MaterialTheme.typography.titleMedium)
        if (!media.partial) Text(label("exportHint"), style = MaterialTheme.typography.bodySmall)
        media.files.forEach { file ->
            Text(file.label)
            if (!media.partial) OutlinedButton(enabled = ready, onClick = {
                send(MediaAction("export", file.id), null)
            }) { Text(label("export")) }
        }
        if (media.partial) Button(enabled = ready, onClick = { send(MediaAction("resume"), null) }) {
            Text(label("resume"))
        }
        TextButton(enabled = ready, onClick = { confirmation = MediaAction("clearFiles") }) {
            Text(label("clearFiles"), color = MaterialTheme.colorScheme.error)
        }
    }
    media.results?.let { files ->
        OutlinedTextField(search, { search = it.take(120) }, enabled = ready, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text(label("fileSearch")) })
        OutlinedButton(enabled = ready, onClick = { send(MediaAction("findFiles", search = search), null) }) {
            Text(label("findFiles"))
        }
        Text(label(if (files.isEmpty()) "filesEmpty" else "filesHint"))
        files.forEach { file ->
            val checked = file.id in ids
            val allowed = ready && (checked || ids.size < 4)
            Row(
                Modifier.fillMaxWidth().toggleable(checked, allowed, Role.Checkbox) {
                    ids = if (it) ids + file.id else ids - file.id
                }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Checkbox(checked, onCheckedChange = null, enabled = allowed)
                Text(file.label)
            }
        }
        if (files.isNotEmpty()) Button(enabled = ready && ids.isNotEmpty(), onClick = {
            send(MediaAction("download", ids = ids.toList()), null)
        }) { Text(label("download") + " · " + ids.size) }
    }
    confirmation?.let { action ->
        val plant = media.uploads.find { it.id == action.id }
        val care = media.careDrafts.find { it.id == action.id }
        AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(label(action.kind)) },
            text = { Text(listOfNotNull(label(action.kind + "Warning"), plant?.label ?: care?.label, care?.detail).joinToString("\n")) },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text(label("cancel")) } },
            confirmButton = { Button(onClick = { confirmation = null; send(action, null) }) { Text(label(action.kind)) } })
    }
}

@Composable
private fun PlantPreview(plan: PlantTransfer, labels: JSONObject, ready: Boolean, send: (MediaAction) -> Unit) {
    fun label(key: String) = labels.getString(key)
    val upload = plan.locationId != null
    Text(plan.site + " · " + plan.strain, style = MaterialTheme.typography.titleMedium)
    if (!upload) Text(label("plantTransferInfo"))
    Text(label("plantTransferStages") + " · " + plan.stages)
    Text(label("plantTransferIncoming") + " · " + plan.incoming)
    Text(label("transferDuplicates") + " · " + plan.duplicates)
    if (plan.attachments > 0) {
        Text(label("plantAttachments") + " · " + plan.attachments)
        Text(label("plantTransferSize") + " · " + (plan.fileBytes + 1023) / 1024)
    }
    if (plan.excluded > 0) Text(label("plantAttachmentsExcluded") + " · " + plan.excluded)
    when {
        plan.completed -> Text(label("transferDone"))
        plan.conflict -> Text(label(if (upload) "plantUploadBlocked" else "plantTransferBlocked"),
            color = MaterialTheme.colorScheme.error)
        plan.proof != null -> {
            if (plan.createSite) Text(label("transferCreate"))
            if (!upload && plan.createPlant) Text(label("plantTransferNew"))
            TransferConfirmation(labels, ready, plan.proof) { secret ->
                send(MediaAction(if (upload) "copyNewPlant" else "copyPlant", plan.id, plan.version,
                    proof = plan.proof, backupPassword = secret, locationId = plan.locationId, strainId = plan.strainId))
            }
        }
    }
}

@Composable
private fun DirectoryPicker(
    title: String, entries: List<DirectoryEntry>, labels: JSONObject, date: DateTimeFormatter,
    ready: Boolean, locations: Boolean, plants: List<PhotoTarget>?, browse: (PlantDirectoryLink) -> Unit,
) {
    if (entries.isEmpty()) return
    var selected by remember { mutableStateOf<String?>(null) }
    val current = entries.firstOrNull { it.id == selected }
    LaunchedEffect(current?.id) { if (current == null) selected = null }
    ConnectedDirectoryPicker(title, entries, current, labels, ready, locations) { selected = it }
    if (current != null) {
        DirectorySummary(PlantDirectoryLink(current, locations), plants, labels, date, ready, browse)
    }
}

@Composable
private fun PlantDirectoryDetails(
    plant: PhotoTarget, media: ConnectedMedia, labels: JSONObject, date: DateTimeFormatter, ready: Boolean,
    browse: (PlantDirectoryLink) -> Unit,
) {
    val links = remember(plant.strainId, plant.locationId, media.strains, media.locations) { plant.directoryLinks(media) }
    if (links.isEmpty()) return
    var expanded by remember(plant.id, plant.version, links, media.catalogSyncedAt) { mutableStateOf<PlantDirectoryLink?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        links.forEach { link ->
            val open = expanded == link
            val title = labels.getString(if (link.location) "catalogPlantLocation" else "catalogPlantStrain")
            FilterChip(
                selected = open,
                onClick = { expanded = if (open) null else link },
                label = { Text(title) },
                trailingIcon = { Text(if (open) "⌄" else "›", Modifier.clearAndSetSemantics {}) },
                modifier = Modifier.semantics {
                    if (open) collapse { expanded = null; true } else expand { expanded = link; true }
                },
            )
        }
    }
    expanded?.let { DirectorySummary(it, media.plants, labels, date, ready, browse, plant.id) }
}

@Composable
private fun DirectorySummary(
    link: PlantDirectoryLink, plants: List<PhotoTarget>?, labels: JSONObject, date: DateTimeFormatter,
    ready: Boolean, browse: (PlantDirectoryLink) -> Unit, currentPlantId: String? = null,
) {
    val title = if (currentPlantId != null) link.entry.name else null
    PlantSummaryCard(link.entry.facts, labels, date, title = title) {
        if (remember(link, plants, currentPlantId) { link.hasPlants(plants, excluding = currentPlantId) }) {
            FilledTonalButton(onClick = { browse(link) }, enabled = ready) {
                Text(labels.getString(if (link.location) "catalogViewDirectPlants" else "catalogViewPlants"))
            }
        }
    }
}

@Composable
private fun PlantSummaryCard(
    facts: List<PlantFact>, labels: JSONObject, date: DateTimeFormatter, scheduleGroup: String? = null,
    title: String? = null, footer: @Composable () -> Unit = {},
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            facts.forEachIndexed { index, fact ->
                val time = fact.time?.let { date.format(Instant.ofEpochMilli(it)) }
                val group = if (fact.label == "stageDue") scheduleGroup?.let(labels::getString) else null
                val parts = listOfNotNull(fact.value, time, group) + fact.terms.map(labels::getString)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(labels.getString(fact.label), Modifier.weight(0.42f),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(parts.joinToString(" · "), Modifier.weight(0.58f),
                        style = if (index == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
                }
            }
            footer()
        }
    }
}
