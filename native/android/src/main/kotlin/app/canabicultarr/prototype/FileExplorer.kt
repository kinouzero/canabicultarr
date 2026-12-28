package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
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

private data class FileHistory(val id: String, val name: String, val page: Int = 1) : java.io.Serializable

private data class FileConfirmation(
    val title: String, val prompt: String, val subject: String, val request: RecordRequest,
    val success: String, val destructive: Boolean = false,
)

// Keep the original list and selection while the user browses destinations.
private data class MovingEntry(
    val source: String?, val page: Int, val search: String, val ids: List<String>,
    val name: String? = null, val folderVersion: Long? = null,
) : java.io.Serializable {
    val folderId get() = if (folderVersion != null) ids.single() else null
    val success get() = when {
        folderVersion != null -> "folderUpdated"
        name != null -> "fileMoved"
        else -> "filesMoved"
    }

    fun request(destination: String?, archived: Boolean) = if (folderVersion != null) {
        RecordRequest.SaveFolder(requireNotNull(name), parentId = destination, id = folderId, version = folderVersion)
    } else RecordRequest.MoveDocuments(ids, fromFolderId = source, folderId = destination, archived = archived)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileExplorer(engine: AndroidSites, labels: JSONObject, back: () -> Unit) {
    fun label(key: String) = labels.getString(key)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val list = rememberLazyGridState()
    var folderId by rememberSaveable { mutableStateOf<String?>(null) }
    var page by rememberSaveable { mutableIntStateOf(1) }
    var search by rememberSaveable { mutableStateOf("") }
    var format by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf("newest") }
    var archived by rememberSaveable { mutableStateOf(false) }
    var selection by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var confirmation by remember { mutableStateOf<FileConfirmation?>(null) }
    var history by rememberSaveable { mutableStateOf<FileHistory?>(null) }
    var editing by rememberSaveable { mutableStateOf<FileInfoDraft?>(null) }
    var replacing by rememberSaveable { mutableStateOf<String?>(null) }
    var moving by rememberSaveable { mutableStateOf<MovingEntry?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Folder?>(null) }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<AtomicBoolean?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val move = moving
    val versions = history
    val currentPage = versions?.page ?: page
    val query = if (versions != null) RecordRequest.DocumentVersions(versions.id, versions.page)
        else RecordRequest.BrowseFolder(folderId, page, search.trim(), foldersOnly = move != null,
            archived = archived, format = format, sort = sort)
    var result by remember(query, refresh) { mutableStateOf<RecordResult?>(null) }
    var path by remember(folderId) { mutableStateOf(emptyList<Folder>()) }
    val ready = pending == null
    val loadError = result?.let { if (it.status in 200..299) it.error else it.error ?: "storageUnavailable" }
    val valid = ready && result != null && loadError == null
    val pageFiles = result?.data.orEmpty().filterIsInstance<Document>()
    val pageIds = pageFiles.map { it.id }
    val selected = selection.orEmpty()
    val selecting = selection != null
    val archiveAction = if (archived) "restoreFiles" else "archiveFiles"
    fun selectedLabel(size: Int) = label("selectedFiles") + " · $size"

    fun navigate(id: String?, number: Int = 1, term: String = "", show: FileHistory? = null) {
        focus.clearFocus()
        selection = null
        confirmation = null
        history = show
        folderId = id
        page = number
        search = term
        message = null
        error = null
        preview = null
    }

    fun changePage(number: Int) {
        if (versions == null) navigate(folderId, number, search)
        else navigate(folderId, page, search, versions.copy(page = number))
    }

    val goBack: () -> Unit = {
        val destination = moving
        when {
            pending != null -> pending?.set(true)
            history != null -> navigate(folderId, page, search)
            destination != null -> {
                moving = null
                navigate(destination.source, destination.page, destination.search)
                if (destination.name == null) selection = destination.ids
            }
            selection != null -> selection = null
            folderId != null -> navigate(path.lastOrNull()?.parentId)
            else -> back()
        }
    }

    BackHandler(onBack = goBack)
    DisposableEffect(Unit) { onDispose { pending?.set(true) } }
    suspend fun loadPage(keepPosition: Boolean) {
        val job = currentCoroutineContext()
        val response = withContext(Dispatchers.IO) { engine.execute(query, cancelled = { !job.isActive }) }
        if (response.status in 200..299 && response.data.isEmpty() && currentPage > 1) {
            changePage(currentPage - 1)
        } else {
            // A new subfolder or another change can move files off the restored page.
            selection = selection?.let { ids ->
                val visible = response.data.filterIsInstance<Document>().map { it.id }
                if (visible.isEmpty()) null else ids.filter { it in visible }
            }
            result = response
            path = response.folderPath
            if (!keepPosition) list.scrollToItem(0)
        }
    }
    LaunchedEffect(query, refresh) {
        if (query is RecordRequest.BrowseFolder && query.search.isNotEmpty()) delay(220)
        loadPage(keepPosition = false)
    }

    val saveFile = rememberFileSaver {
        if (it == "copySaved") message = it else error = it
        scope.launch { list.scrollToItem(0) }
    }

    fun perform(
        success: String, operation: (AtomicBoolean) -> RecordResult,
    ) {
        if (pending != null) return
        val stop = AtomicBoolean()
        pending = stop
        message = null
        error = null
        preview = null
        focus.clearFocus()
        scope.launch {
            try {
                val response = withContext(Dispatchers.IO) { operation(stop) }
                if (response.status !in 200..299 || response.error != null) {
                    if (editing != null && response.error == "fileChanged") loadPage(keepPosition = true)
                    error = response.error ?: "storageUnavailable"
                    if (!creating && renaming == null && confirmation == null && editing == null) list.scrollToItem(0)
                    return@launch
                }
                if (editing != null) {
                    // The title or description may no longer match the current search.
                    loadPage(keepPosition = true)
                    editing = null
                    message = success
                    return@launch
                }
                val record = response.data.singleOrNull()
                if (record is ExportedDocument) {
                    saveFile(record.file)
                    return@launch
                }
                if (record is Document && format.isNotEmpty()) {
                    val importedType = if (record.mimeType == "application/pdf") "pdf" else "image"
                    if (format != importedType) format = ""
                }
                if (move != null && creating && record is Folder) {
                    // Enter the new destination, but wait for an explicit move.
                    navigate(record.id)
                } else {
                    if (move != null && !creating) moving = null
                    navigate(folderId)
                }
                creating = false
                renaming = null
                message = success
                refresh++
            } finally {
                pending = null
            }
        }
    }

    fun submit(request: RecordRequest, success: String) {
        perform(success) { engine.execute(request, cancelled = it::get) }
    }

    fun export(file: Document) = submit(RecordRequest.ExportDocument(file.id), "export")

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = replacing
        replacing = null
        if (uri != null) perform(if (target == null) "fileImported" else "fileReplaced") { stop ->
            context.contentResolver.importFile(uri, engine, folderId, target, label("untitledFile"), stop)
        }
    }

    fun pickFile(target: String? = null) {
        focus.clearFocus()
        replacing = target
        try {
            picker.launch(arrayOf("application/pdf", "image/jpeg", "image/png", "image/webp"))
        } catch (_: ActivityNotFoundException) {
            replacing = null
            error = "fileUnavailable"
            scope.launch { list.scrollToItem(0) }
        }
    }

    fun confirm(action: FileConfirmation) {
        focus.clearFocus()
        error = null
        confirmation = action
    }

    fun beginMove(ids: List<String>, name: String? = null, version: Long? = null) {
        moving = MovingEntry(folderId, page, search, ids, name, version)
        navigate(folderId)
    }

    val issue = loadError ?: error
    val inFolder = move == null && versions == null
    val gap = DashboardLayout.gap
    fun newFolder() {
        focus.clearFocus()
        error = null
        creating = true
    }
    fun changeFilter(value: String, kind: String, order: String, archive: Boolean) {
        selection = null
        page = 1
        search = value
        format = kind
        sort = order
        archived = archive
        message = null
        error = null
    }

    LazyVerticalGrid(
        dashboardCells(), state = list,
        modifier = Modifier.safeDrawingPadding().imePadding().fillMaxWidth().wrapContentWidth()
            .widthIn(max = DashboardLayout.maxWidth).fillMaxSize(),
        contentPadding = PaddingValues(gap), verticalArrangement = Arrangement.spacedBy(gap),
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val cancel = !ready || move != null
                val titleKey = when {
                    versions != null -> "fileVersions"
                    move != null -> "movingTo"
                    else -> "fileExplorer"
                }
                FileToolbar(label(titleKey), selecting, cancel, labels, goBack) {
                    if (inFolder) DashboardIconButton("check", label("selectFiles"), valid && pageIds.isNotEmpty()) {
                        focus.clearFocus()
                        message = null
                        error = null
                        selection = emptyList()
                    }
                    DashboardIconButton("refresh", label("refresh"), ready) { error = null; message = null; refresh++ }
                    if (move != null || (inFolder && !archived)) {
                        DashboardIconButton("folder", label("newFolder"), valid, ::newFolder)
                        if (move == null) DashboardIconButton("plus", label("importFile"), valid) { pickFile() }
                    }
                }
                if (versions != null) {
                    Text(versions.name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    return@Column
                }
                if (move != null) {
                    Text(move.name ?: selectedLabel(move.ids.size), style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val allowed = move.source != folderId && path.none { it.id == move.folderId }
                    Button({ submit(move.request(folderId, archived), move.success) }, enabled = valid && allowed,
                        modifier = Modifier.fillMaxWidth()) { Text(label("moveHere")) }
                }
                FileFilters(labels, search, archived, format, sort, moving = move != null, enabled = ready,
                    change = ::changeFilter)
                FolderPath(label("rootFolder"), path, ready) { navigate(it) }
            }
        }
        if (selecting && valid) stickyHeader {
            Surface(color = MaterialTheme.colorScheme.background) {
                PageSelectionBar(
                    labels, "selectedFiles", mapOf("moveFile" to "moveFile", archiveAction to archiveAction),
                    selected.size, checked = selected.size == pageIds.size,
                    togglePage = { selection = if (it) pageIds else emptyList() },
                    cancel = { selection = null },
                    open = {
                        if (it == "moveFile") beginMove(selected)
                        else confirm(FileConfirmation(
                            archiveAction, if (archived) "confirmRestoreFiles" else "confirmArchiveFiles",
                            selectedLabel(selected.size),
                            RecordRequest.SetDocumentsArchived(selected, folderId = folderId, archived = !archived),
                            if (archived) "filesRestored" else "filesArchived",
                        ))
                    },
                )
            }
        }
        if (result == null || (!ready && editing == null)) item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (editing == null) (issue ?: message)?.let { key ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(labels.optString(key, label("storageUnavailable")),
                    color = if (issue == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        }
        if (valid && result?.data?.isEmpty() == true) item(span = { GridItemSpan(maxLineSpan) }) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                val empty = when {
                    versions != null -> "fileChanged"
                    search.isNotBlank() || (move == null && format.isNotEmpty()) -> "noFolderResults"
                    move != null -> "noSubfolders"
                    archived -> "emptyArchivedFiles"
                    else -> "emptyFolder"
                }
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WebIcon(if (empty == "noFolderResults") "search" else "folder", tint = MaterialTheme.colorScheme.primary)
                    Text(label(empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        items(result?.data.orEmpty(), key = { it.id }, contentType = { it is Folder }) { row ->
            when (row) {
                is Folder -> ExplorerFolder(
                    labels, row, enabled = valid && row.id != move?.folderId, picking = move != null || selecting,
                    enter = { navigate(row.id) },
                    rename = { focus.clearFocus(); error = null; renaming = row },
                    remove = { confirm(FileConfirmation(
                        "deleteFolder", "confirmDeleteFolder", row.name,
                        RecordRequest.DeleteFolder(row.id, row.version), "folderDeleted", destructive = true,
                    )) },
                    move = { beginMove(listOf(row.id), row.name, row.version) },
                )
                is Document -> ExplorerDocument(
                    labels, row, valid, checked = selection?.contains(row.id), current = versions?.let { it.id == row.id },
                    toggle = { selection = if (it) selected + row.id else selected - row.id },
                    preview = { focus.clearFocus(); preview = row.id },
                ) {
                    if (versions != null) {
                        TextButton({ export(row) }, enabled = valid) { Text(label("export")) }
                    } else {
                        FileActions(
                            labels, row.name, valid, archived,
                            edit = {
                                focus.clearFocus()
                                message = null
                                error = null
                                editing = FileInfoDraft(row)
                            },
                            export = { export(row) },
                            history = { navigate(folderId, page, search, FileHistory(row.id, row.title ?: row.name)) },
                            move = { beginMove(listOf(row.id), row.name) },
                            replace = { pickFile(row.id) },
                            delete = { confirm(FileConfirmation(
                                "deleteFile", "confirmDeleteFile", row.name,
                                RecordRequest.DeleteDocument(row.id, folderId), "fileDeleted", destructive = true,
                            )) },
                        )
                    }
                }
                else -> Unit
            }
        }
        if (result != null && (currentPage > 1 || result?.hasNext == true)) item(span = { GridItemSpan(maxLineSpan) }) {
            CatalogPager(labels, currentPage, result?.hasNext == true, ready) { changePage(currentPage + it) }
        }
    }

    editing?.let { file ->
        FileInfoDialog(labels, file, ready, error, dismiss = { editing = null; error = null },
            clearError = { error = null }) { title, description ->
            submit(RecordRequest.UpdateDocumentInfo(
                file.id, title, description, file.metadataVersion, folderId = folderId, archived = archived,
            ), "fileInfoSaved")
        }
    }
    if (creating || renaming != null) {
        val folder = renaming
        FolderNameDialog(labels, folder, ready, error, dismiss = { creating = false; renaming = null; error = null }) { name ->
            submit(RecordRequest.SaveFolder(name, folderId, folder?.id, folder?.version),
                if (folder == null) "folderCreated" else "folderUpdated")
        }
    }
    confirmation?.let { action ->
        fun dismiss() {
            if (ready) {
                confirmation = null
                error = null
            }
        }
        AlertDialog(
            onDismissRequest = ::dismiss, title = { Text(label(action.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(action.subject, style = MaterialTheme.typography.titleMedium)
                    Text(label(action.prompt))
                    error?.let { Text(labels.optString(it, label("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button({ submit(action.request, action.success) }, enabled = ready,
                    colors = if (!action.destructive) ButtonDefaults.buttonColors() else
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError)) {
                    Text(label(action.title))
                }
            },
            dismissButton = { TextButton(::dismiss, enabled = ready) { Text(label("cancel")) } },
        )
    }
    pageFiles.find { it.id == preview }?.let { file ->
        DocumentPreviewDialog(file, labels, engine, export = { export(file) }) {
            preview = null
        }
    }
}

private fun ContentResolver.importFile(
    uri: Uri, engine: AndroidSites, folder: String?, target: String?, fallback: String, stop: AtomicBoolean,
): RecordResult {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return RecordResult(400, error = "invalidDocument")
    val bytes = try {
        readPhoto(uri)
    } catch (_: IllegalArgumentException) {
        return RecordResult(400, error = "fileUnavailable")
    }
    if (bytes.isEmpty()) return RecordResult(400, error = "invalidDocument")
    val name = pickedFileName(uri) ?: fallback
    val request = if (target == null) RecordRequest.AddDocument(name, folder)
        else RecordRequest.ReplaceDocument(target, name, folder)
    val result = engine.execute(request, bytes, stop::get)
    return if (result.error == "invalidMedia") result.copy(error = "invalidDocument") else result
}

@Composable
internal fun FileToolbar(
    title: String, selecting: Boolean, cancel: Boolean, labels: JSONObject, goBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 350.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (selecting) WebIcon("folder", tint = MaterialTheme.colorScheme.primary)
                else DashboardIconButton(if (cancel) "close" else "chevronLeft",
                    labels.getString(if (cancel) "cancel" else "back"), onClick = goBack)
                Text(title, Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!selecting && !stacked) actions()
            }
            if (!selecting && stacked) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, content = actions)
        }
    }
}

@Composable
private fun FileFilters(
    labels: JSONObject, search: String, archived: Boolean, format: String, sort: String,
    moving: Boolean, enabled: Boolean, change: (String, String, String, Boolean) -> Unit,
) {
    fun label(key: String) = labels.getString(key)
    val filtered = search.isNotEmpty() || (!moving && (archived || format.isNotEmpty() || sort != "newest"))
    val focus = LocalFocusManager.current
    @Composable fun RowScope.searchField() {
        DashboardSearch(label("searchFolder"), search, label("clearFilters"), enabled = enabled,
            placeholder = label("searchWorkspace"),
            reset = if (!filtered) null else ({
                focus.clearFocus()
                if (moving) change("", format, sort, archived) else change("", "", "newest", false)
            }),
        ) { if (it.length <= 240) change(it, format, sort, archived) }
    }
    @Composable fun RowScope.choices() {
        FileChoice(label("fileFormat"), if (format == "pdf") "pdf" else "image", format, enabled,
            linkedMapOf("" to label("fileAllFormats"), "image" to label("fileImages"), "pdf" to label("filePdf"))) {
            change(search, it, sort, archived)
        }
        FileChoice(label("catalogSort"), "filters", sort, enabled, linkedMapOf(
            "newest" to label("sortNewest"), "oldest" to label("sortOldest"),
            "name" to label("sortName"), "size" to label("sortLargest"),
        )) { change(search, format, it, archived) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val wide = width >= 760.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                searchField()
                if (!moving) {
                    if (wide) choices()
                    FilterChip(selected = archived, enabled = enabled,
                        onClick = { change(search, format, sort, !archived) },
                        leadingIcon = { WebIcon(if (archived) "check" else "archive") },
                        label = { Text(label("archivedFiles")) })
                }
            }
            if (!moving && !wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                choices()
            }
        }
    }
}

@Composable
private fun RowScope.FileChoice(
    title: String, icon: String, value: String, enabled: Boolean, choices: Map<String, String>, select: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f)) {
        OutlinedButton(
            onClick = { focus.clearFocus(); expanded = true }, enabled = enabled, shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = title },
            contentPadding = PaddingValues(horizontal = 10.dp),
        ) {
            WebIcon(icon, size = 16.dp)
            Text(choices.getValue(value), Modifier.weight(1f).padding(horizontal = 6.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            WebIcon("chevron", size = 14.dp)
        }
        CatalogChoices(expanded, { expanded = false }, choices, value, select)
    }
}

@Composable
private fun FolderPath(root: String, path: List<Folder>, enabled: Boolean, navigate: (String?) -> Unit) {
    if (path.isEmpty()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WebIcon("folder", tint = MaterialTheme.colorScheme.primary)
            Text(root, style = MaterialTheme.typography.titleSmall)
        }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton({ navigate(null) }, enabled = enabled) {
            WebIcon("folder")
            Text(root, Modifier.padding(start = 6.dp))
        }
        val state = rememberLazyListState()
        LaunchedEffect(path) { state.scrollToItem(path.lastIndex) }
        LazyRow(Modifier.weight(1f), state = state, verticalAlignment = Alignment.CenterVertically) {
            items(path, key = { it.id }) { folder ->
                WebIcon("chevronRight", size = 14.dp)
                TextButton({ navigate(folder.id) }, enabled = enabled) {
                    Text(folder.name, Modifier.widthIn(max = 160.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ExplorerFolder(
    labels: JSONObject, folder: Folder, enabled: Boolean, picking: Boolean,
    enter: () -> Unit, rename: () -> Unit, remove: () -> Unit, move: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    OutlinedCard(enter, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 60.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WebIcon("folder", size = 22.dp, tint = MaterialTheme.colorScheme.primary)
            Text(folder.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!picking) Box {
                IconButton({ menu = true }, enabled = enabled, modifier = Modifier.semantics {
                    contentDescription = labels.getString("folderActions") + " · " + folder.name
                }) { WebIcon("more") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(labels.getString("renameFolder")) }, { menu = false; rename() })
                    DropdownMenuItem({ Text(labels.getString("moveFile")) }, { menu = false; move() })
                    DropdownMenuItem({ Text(labels.getString("deleteFolder"), color = MaterialTheme.colorScheme.error) },
                        { menu = false; remove() })
                }
            }
            WebIcon("chevronRight")
        }
    }
}

@Composable
internal fun ExplorerDocument(
    labels: JSONObject, file: Document, enabled: Boolean, checked: Boolean?, current: Boolean?,
    toggle: (Boolean) -> Unit, preview: () -> Unit, actions: @Composable () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (current != null) {
                val version = labels.getString("fileVersion") + " " + file.version
                Text(if (current) version + " · " + labels.getString("currentVersion") else version,
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
            }
            val image = file.mimeType.startsWith("image/")
            val open = when {
                checked != null -> Modifier.toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = toggle)
                else -> Modifier.clickable(enabled, role = Role.Button, onClickLabel = labels.getString("filePreview"), onClick = preview)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).then(open).heightIn(min = 48.dp).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (checked != null) Checkbox(checked, null, enabled = enabled)
                    if (image && file.path != null) FilePreview(file.path, labels,
                        Modifier.size(64.dp).clip(MaterialTheme.shapes.small), thumbnail = true)
                    else Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.small) {
                        WebIcon(if (image) "image" else "pdf", Modifier.padding(12.dp), size = 26.dp, tint = MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f)) {
                        val title = file.title ?: file.name
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (title != file.name) Text(file.name, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val size = Formatter.formatShortFileSize(localizedContext(), file.byteCount)
                        val details = file.mimeType.substringAfter('/').uppercase() + " · " + size
                        val date = rememberLocaleFormat { DateFormat.getDateInstance(DateFormat.SHORT, it) }
                        Text(if (current == null) details + " · " + date.format(Date(file.createdAt)) else details,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (checked == null && current == null) actions()
            }
            file.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (current != null) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val locale = appLocale
                val timestamp = remember(file.createdAt, locale) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(file.createdAt))
                }
                Text(timestamp, Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.bodySmall)
                actions()
            }
        }
    }
}

@Composable
private fun FileActions(
    labels: JSONObject, name: String, enabled: Boolean, archived: Boolean,
    edit: () -> Unit, export: () -> Unit, history: () -> Unit, move: () -> Unit, replace: () -> Unit, delete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton({ menu = true }, enabled = enabled, modifier = Modifier.semantics {
            contentDescription = labels.getString("fileActions") + " · " + name
        }) {
            WebIcon("more")
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text(labels.getString("editFileInfo")) }, { menu = false; edit() })
            DropdownMenuItem({ Text(labels.getString("fileVersions")) }, { menu = false; history() })
            DropdownMenuItem({ Text(labels.getString("export")) }, { menu = false; export() })
            DropdownMenuItem({ Text(labels.getString("moveFile")) }, { menu = false; move() })
            if (archived) {
                DropdownMenuItem({ Text(labels.getString("deleteFile"), color = MaterialTheme.colorScheme.error) },
                    { menu = false; delete() })
            } else {
                DropdownMenuItem({ Text(labels.getString("replaceFile")) }, { menu = false; replace() })
            }
        }
    }
}

@Composable
private fun FolderNameDialog(
    labels: JSONObject, folder: Folder?, enabled: Boolean, error: String?, dismiss: () -> Unit, save: (String) -> Unit,
) {
    val focus = remember { FocusRequester() }
    var name by rememberSaveable { mutableStateOf(folder?.name.orEmpty()) }
    val trimmed = name.trim()
    val invalid = trimmed == "." || trimmed == ".." || trimmed.any { it == '/' || it == '\\' || it.isISOControl() }
    val valid = enabled && !invalid && trimmed.isNotEmpty() && trimmed != folder?.name
    AlertDialog(
        onDismissRequest = { if (enabled) dismiss() },
        title = { Text(labels.getString(if (folder == null) "newFolder" else "renameFolder")) },
        text = {
            val issue = if (invalid) "invalidFolderName" else error
            OutlinedTextField(
                name, { if (it.length <= 120) name = it }, Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(labels.getString("folderName")) }, singleLine = true, enabled = enabled, isError = issue != null,
                supportingText = if (issue == null) null else {
                    { Text(labels.optString(issue, labels.getString("storageUnavailable"))) }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) save(trimmed) }),
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { Button({ save(trimmed) }, enabled = valid) { Text(labels.getString("save")) } },
        dismissButton = { TextButton(dismiss, enabled = enabled) { Text(labels.getString("cancel")) } },
    )
}
