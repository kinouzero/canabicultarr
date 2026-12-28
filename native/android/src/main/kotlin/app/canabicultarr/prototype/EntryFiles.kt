package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.canabicultarr.engine.EntryFile
import app.canabicultarr.engine.MAX_MEDIA_BYTES
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val MAX_FILES = 10
private val formats = arrayOf("image/jpeg", "image/png", "image/webp", "application/pdf")

internal class EntryAttachment(val uri: Uri, name: String, val pdf: Boolean, val bytes: ByteArray) {
    val file = EntryFile(name = name, size = bytes.size)
}

internal fun List<EntryAttachment>.entryBytes(): ByteArray? {
    if (isEmpty()) return null
    if (size == 1) return first().bytes
    val output = ByteArray(sumOf { it.bytes.size })
    var offset = 0
    for (part in this) {
        part.bytes.copyInto(output, offset)
        offset += part.bytes.size
    }
    return output
}

internal class EntrySource(val uri: Uri, val name: String, val size: Long?, val pdf: Boolean)

private fun ContentResolver.entrySource(uri: Uri): EntrySource {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val type = requireNotNull(getType(uri))
    require(type in formats)
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return requireNotNull(query(uri, columns, null, null, null)).use { cursor ->
        require(cursor.moveToFirst())
        val name = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))?.pickedBaseName()
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        val size = if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else null
        EntrySource(uri, requireNotNull(name), size, type == "application/pdf")
    }
}

private class TooLarge : IOException()

// Size can be missing or stale, especially for cloud providers. Bound the stream as well.
internal fun readEntryFiles(
    sources: List<EntrySource>, existing: List<EntryAttachment>, open: (Uri) -> InputStream?,
): List<EntryAttachment> {
    if (sources.size + existing.size > MAX_FILES) throw TooLarge()
    var remaining = MAX_MEDIA_BYTES - existing.sumOf { it.bytes.size }
    for (source in sources) {
        val size = source.size ?: continue
        require(size > 0L)
        if (size > remaining) throw TooLarge()
        remaining -= size.toInt()
    }
    return sources.map { source ->
        val declared = source.size?.toInt()
        val limit = declared ?: remaining
        if (limit == 0) throw TooLarge()
        val bytes = requireNotNull(open(source.uri)).use { stream ->
            val output = ByteArrayOutputStream(declared ?: minOf(limit, 8192))
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
                if (count < 0) break
                require(count > 0)
                if (output.size() + count > limit) throw TooLarge()
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        require(bytes.isNotEmpty() && (declared == null || bytes.size == declared))
        if (declared == null) remaining -= bytes.size
        EntryAttachment(source.uri, source.name, source.pdf, bytes)
    }
}

internal data class EntryChoice(
    val uri: Uri, val name: String = "", val attachment: EntryAttachment? = null, val error: String? = null,
)

internal class EntrySelection(restored: List<EntryChoice> = emptyList()) {
    // Restore individually so a revoked document grant never discards the other attachments.
    private var queue by mutableStateOf(restored.map { listOf(it) })
    var rows by mutableStateOf(emptyList<EntryChoice>())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    val next get() = queue.firstOrNull()
    val ready get() = next == null && rows.none { it.error != null }
    val files get() = rows.mapNotNull { it.attachment }
    private val choices get() = rows + queue.flatten()

    // Only the URI and last known display name belong in Android's saved state, never the bytes.
    fun snapshot() = choices.flatMap { listOf(it.uri.toString(), it.name) }

    companion object {
        fun restore(saved: List<String>) = EntrySelection(saved.chunked(2).map { (uri, name) ->
            EntryChoice(uri.toUri(), name)
        })
    }

    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val current = choices
        if (uris.size > MAX_FILES) {
            error = "entryFilesLimit"
            return
        }
        val additions = uris.distinct().filter { uri -> current.none { it.uri == uri } }
        if (additions.size + current.size > MAX_FILES) {
            error = "entryFilesLimit"
            return
        }
        error = null
        if (additions.isNotEmpty()) queue = queue + listOf(additions.map { EntryChoice(it) })
    }

    fun pickerFailed() {
        error = "fileUnavailable"
    }

    fun remove(row: EntryChoice) {
        rows = rows - row
        error = null
    }

    suspend fun load(read: suspend (List<Uri>, List<EntryAttachment>) -> List<EntryAttachment>) {
        val batch = next ?: return
        val failure = try {
            val loaded = read(batch.map { it.uri }, files)
            rows = rows + loaded.map { EntryChoice(it.uri, it.file.name, it) }
            null
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: TooLarge) {
            "entryFilesLimit"
        } catch (_: IOException) {
            "entryFilesInvalid"
        } catch (_: RuntimeException) {
            "entryFilesInvalid"
        }
        if (failure != null) {
            if (batch.size > 1 && failure != "entryFilesLimit") {
                // Isolate an unreadable document without accepting an oversized selection.
                queue = batch.map { listOf(it) } + queue.drop(1)
                return
            }
            rows = rows + batch.map { it.copy(error = failure) }
        }
        queue = queue.drop(1)
    }
}

@Composable
internal fun rememberEntrySelection(enabled: Boolean): EntrySelection {
    val selection = rememberSaveable(saver = listSaver<EntrySelection, String>(
        save = { it.snapshot() }, restore = { EntrySelection.restore(it) },
    )) { EntrySelection() }
    val resolver = LocalContext.current.contentResolver
    LaunchedEffect(selection.next, enabled) {
        if (enabled) selection.load { uris, existing ->
            withContext(Dispatchers.IO) {
                readEntryFiles(uris.map(resolver::entrySource), existing, resolver::openInputStream)
            }
        }
    }
    return selection
}

@Composable
internal fun EntryFilePicker(labels: JSONObject, selection: EntrySelection, enabled: Boolean) {
    val context = LocalContext.current
    val ready = enabled && selection.next == null
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        // A result may arrive before the restored form and its previous attachments have loaded.
        selection.add(it)
    }
    Text(labels.getString("entryFilesHint"), style = MaterialTheme.typography.bodySmall)
    selection.rows.forEachIndexed { index, row ->
        key(row.uri) {
            val attachment = row.attachment
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (attachment != null) {
                    if (attachment.pdf) Text("PDF", color = MaterialTheme.colorScheme.primary)
                    else PhotoPreview(attachment, labels, Modifier.size(56.dp), thumbnail = true) {
                        decodeToolPhotoWithBitmapFactory(attachment.bytes, edge = 240)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(row.name.ifEmpty { "#" + (index + 1) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (attachment != null) {
                        Text(Formatter.formatShortFileSize(context, attachment.bytes.size.toLong()),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    row.error?.let { Text(labels.getString(it), color = MaterialTheme.colorScheme.error) }
                    TextButton({ selection.remove(row) }, enabled = ready) {
                        Text(labels.getString("entryRemoveFile"))
                    }
                }
            }
        }
    }
    selection.error?.let { Text(labels.getString(it), color = MaterialTheme.colorScheme.error) }
    if (selection.next != null) Text(labels.getString("busy"))
    OutlinedButton({
        try {
            picker.launch(formats)
        } catch (_: ActivityNotFoundException) {
            selection.pickerFailed()
        }
    }, enabled = ready && selection.rows.size < MAX_FILES) {
        Text(labels.getString("entryAddFiles") + " (" + selection.rows.size + "/" + MAX_FILES + ")")
    }
}
