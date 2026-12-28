package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class LocationGallery(val screen: String, val id: String, val name: String) {
    val type = screen.removeSuffix("Photos")
}

@Composable
internal fun FileBrowser(
    engine: AndroidSites, labels: JSONObject, plant: Plant? = null, strain: Strain? = null,
    location: LocationGallery? = null,
    onPending: (AtomicBoolean?) -> Unit = {}, back: (() -> Unit)? = null,
) {
    fun label(key: String) = labels.getString(key)
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val grid = rememberLazyGridState()
    var choosing by rememberSaveable { mutableStateOf(false) }
    var photosOnly by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var galleryPage by rememberSaveable { mutableIntStateOf(1) }
    var page by rememberSaveable { mutableIntStateOf(1) }
    var refresh by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<AtomicBoolean?>(null) }
    val ready = pending == null
    val ownerId = plant?.id ?: strain?.id ?: location?.id
    val galleryTitle = location?.screen ?: "strainPhotos".takeIf { strain != null }
    val library = ownerId == null || choosing
    val showPhotos = library || galleryTitle != null || photosOnly
    val query = if (library) {
        RecordRequest.PhotoLibrary(page, search.trim(), plantId = plant?.id, strainId = strain?.id,
            locationType = location?.type, locationId = location?.id)
    } else {
        RecordRequest.Documents(page, plantId = plant?.id, photosOnly = showPhotos, strainId = strain?.id,
            locationType = location?.type, locationId = location?.id)
    }
    var result by remember(query, refresh) { mutableStateOf<RecordResult?>(null) }
    val saveFile = rememberFileSaver {
        message = it
        scope.launch { grid.scrollToItem(0) }
    }

    fun reset(picking: Boolean = false) {
        choosing = picking
        page = 1
        search = ""
        selected = null
        message = null
    }

    fun leave() {
        if (!ready) pending?.set(true)
        else if (choosing) {
            reset()
            page = galleryPage
        } else back?.invoke()
    }
    BackHandler(enabled = choosing || back != null || !ready, onBack = ::leave)
    LaunchedEffect(query, refresh) {
        if (search.isNotBlank() && page == 1) delay(220)
        val job = currentCoroutineContext()
        val response = withContext(Dispatchers.IO) { engine.execute(query, cancelled = { !job.isActive }) }
        if (response.error == null && response.data.isEmpty() && page > 1) {
            page--
        } else {
            result = response
            grid.scrollToItem(0)
        }
    }

    fun perform(operation: (AtomicBoolean) -> RecordResult) {
        if (pending != null) return
        val stop = AtomicBoolean()
        pending = stop
        onPending(stop)
        selected = null
        message = null
        focus.clearFocus()
        scope.launch {
            try {
                val response = withContext(Dispatchers.IO) { operation(stop) }
                val record = response.data.singleOrNull()
                when {
                    response.error != null -> message = response.error
                    record is ExportedDocument -> saveFile(record.file)
                    record is Document -> {
                        reset()
                        photosOnly = true
                        message = if (ownerId == null) "photoImported" else "photoLinked"
                        refresh++
                    }
                    else -> message = "fileUnavailable"
                }
                if (message != null) grid.scrollToItem(0)
            } finally {
                pending = null
                onPending(null)
            }
        }
    }

    DisposableEffect(Unit) { onDispose { pending?.set(true) } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) perform { stop ->
            val bytes = if (uri.scheme == ContentResolver.SCHEME_CONTENT) resolver.readPhoto(uri) else byteArrayOf()
            if (bytes.isEmpty()) RecordResult(400, error = "invalidMedia")
            else {
                val name = resolver.pickedFileName(uri) ?: label("photo")
                val request = RecordRequest.AddPhoto(name, plantId = plant?.id, strainId = strain?.id,
                    locationType = location?.type, locationId = location?.id)
                engine.execute(request, bytes, stop::get)
            }
        }
    }

    fun importPhoto() {
        try {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: ActivityNotFoundException) {
            message = "fileUnavailable"
        }
    }

    fun export(id: String) = perform { engine.execute(RecordRequest.ExportDocument(id), cancelled = it::get) }

    fun open(file: Document) {
        focus.clearFocus()
        selected = file.id
    }

    val files = result?.data.orEmpty().filterIsInstance<Document>()
    val gap = DashboardLayout.gap
    val modifier = if (plant == null) Modifier.safeDrawingPadding().fillMaxWidth().wrapContentWidth()
        .widthIn(max = DashboardLayout.maxWidth).fillMaxSize() else Modifier.fillMaxSize()
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    LazyVerticalGrid(
        if (showPhotos) GridCells.Adaptive(140.dp * fontScale) else dashboardCells(), state = grid,
        modifier = modifier.imePadding(), contentPadding = PaddingValues(horizontal = if (plant == null) gap else 0.dp, vertical = gap),
        horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                @Composable fun actions() {
                    DashboardIconButton("refresh", label("refresh"), ready && result != null) {
                        focus.clearFocus()
                        message = null
                        refresh++
                    }
                    if (!choosing) {
                        if (ownerId != null) DashboardIconButton("library", label("choosePhoto"), ready) {
                            galleryPage = page
                            reset(true)
                        }
                        DashboardIconButton("plus", label("importPhoto"), ready, ::importPhoto)
                    }
                }
                if (library || galleryTitle != null) {
                    FileToolbar(label(if (library) "photoLibrary" else checkNotNull(galleryTitle)),
                        selecting = false, cancel = choosing || !ready, labels, ::leave) { actions() }
                }
                if (ownerId != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DashboardRecordName(location?.name ?: strain?.name ?: plant?.name ?: plant?.strain.orEmpty(),
                            ownerId, Modifier.weight(1f), arrow = false)
                        if (plant != null && !choosing) actions()
                    }
                }
                if (library) {
                    Row(Modifier.fillMaxWidth()) {
                        DashboardSearch(label("searchPhotos"), search, label("clearFilters"),
                            reset = if (search.isEmpty()) null else ({ search = ""; page = 1; message = null }),
                            enabled = ready,
                        ) { if (it.length <= 240) { search = it; page = 1; message = null } }
                    }
                } else if (plant != null) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = photosOnly, enabled = ready, role = Role.Switch,
                            onValueChange = { photosOnly = it; reset() },
                        ),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        WebIcon("image", tint = MaterialTheme.colorScheme.primary)
                        Text(label("photosOnly"), Modifier.weight(1f))
                        Switch(photosOnly, null, enabled = ready)
                    }
                }
                if (result == null || !ready) LinearProgressIndicator(Modifier.fillMaxWidth())
                (result?.error ?: message)?.let { key ->
                    val success = key == "photoImported" || key == "photoLinked" || key == "copySaved"
                    Text(labels.optString(key, label("storageUnavailable")),
                        color = if (success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                }
                if (files.isEmpty() && result != null && result?.error == null) {
                    val empty = when {
                        search.isNotBlank() -> "noMatchingPhotos"
                        location != null -> if (choosing) "noAvailableLocationPhotos" else "noLocationPhotos"
                        strain != null -> if (choosing) "noAvailableStrainPhotos" else "noStrainPhotos"
                        choosing -> "noAvailablePhotos"
                        ownerId == null -> "emptyLibrary"
                        photosOnly -> "noPhotos"
                        else -> "filesEmpty"
                    }
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WebIcon(if (search.isNotBlank()) "search" else if (showPhotos) "image" else "file",
                                tint = MaterialTheme.colorScheme.primary)
                            Text(label(empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        items(files, key = { it.id }) { file ->
            if (showPhotos) GalleryPhoto(file, labels, ready) { open(file) }
            else ExplorerDocument(labels, file, ready, checked = null, current = null, toggle = {}, preview = { open(file) }) {
                DashboardIconButton("download", label("export") + " · " + file.name, ready) { export(file.id) }
            }
        }
        if (page > 1 || result?.hasNext == true) item(span = { GridItemSpan(maxLineSpan) }) {
            CatalogPager(labels, page, result?.hasNext == true, ready && result != null) {
                focus.clearFocus()
                page += it
                message = null
            }
        }
    }
    files.find { it.id == selected }?.let { file ->
        val link = if (!choosing || ownerId == null) null else {
            val action = when {
                location != null -> "linkLocationPhoto"
                strain != null -> "linkStrainPhoto"
                else -> "linkPhoto"
            }
            PhotoLink(label(action)) {
                val request = RecordRequest.AttachPhoto(plantId = plant?.id, documentId = file.id, strainId = strain?.id,
                    locationType = location?.type, locationId = location?.id)
                perform { engine.execute(request, cancelled = it::get) }
            }
        }
        DocumentPreviewDialog(file, labels, engine, export = { export(file.id) }, link = link) { selected = null }
    }
}

@Composable
private fun GalleryPhoto(file: Document, labels: JSONObject, ready: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val preview = rememberPreview(file.path) { decodeFilePreview(checkNotNull(file.path), 384) }
    val date = rememberLocaleFormat { DateFormat.getDateInstance(DateFormat.SHORT, it) }
    val title = file.title ?: file.name
    OutlinedCard(onClick = open, enabled = ready && preview.bitmap != null,
        colors = CardDefaults.outlinedCardColors(disabledContentColor = colors.onSurfaceVariant),
        modifier = Modifier.fillMaxWidth().semantics { onClick(label = labels.getString("filePreview"), action = null) }) {
        Box(Modifier.fillMaxWidth().aspectRatio(4f / 3).background(colors.surfaceContainer),
            contentAlignment = Alignment.Center) {
            when {
                preview.loading -> CircularProgressIndicator(Modifier.size(24.dp))
                preview.bitmap == null -> Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WebIcon("image")
                    Text(labels.getString("missingFile"), style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center)
                }
                else -> {
                    Image(preview.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    Surface(Modifier.align(Alignment.TopEnd).padding(6.dp), shape = MaterialTheme.shapes.small,
                        color = colors.surface.copy(alpha = .92f), contentColor = colors.onSurface, shadowElevation = 1.dp) {
                        WebIcon("expand", Modifier.padding(6.dp), size = 16.dp)
                    }
                }
            }
        }
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            val size = Formatter.formatShortFileSize(localizedContext(), file.byteCount)
            Text(date.format(Date(file.createdAt)) + " · " + size, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal fun String.pickedBaseName() =
    substringAfterLast('/').substringAfterLast('\\').trim()
        .takeIf { it.length in 1..160 && it != "." && it != ".." && it.none(Char::isISOControl) }

internal fun ContentResolver.pickedFileName(uri: Uri): String? = try {
    val cursor = query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    try {
        val index = cursor?.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index == null || index < 0 || !cursor.moveToFirst()) null else cursor.getString(index)?.pickedBaseName()
    } finally {
        cursor?.close()
    }
} catch (_: SecurityException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
