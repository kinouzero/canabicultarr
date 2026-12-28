package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.Document
import org.json.JSONObject

// Keep the original revision across rotation, even if a newer record loads underneath the editor.
internal class FileInfoDraft(file: Document) : java.io.Serializable {
    val id = file.id
    val name = file.name
    val title = file.title ?: name
    val description = file.description.orEmpty()
    val metadataVersion = file.metadataVersion
}

@Composable
internal fun FileInfoDialog(
    labels: JSONObject, file: FileInfoDraft, ready: Boolean, error: String?,
    dismiss: () -> Unit, clearError: () -> Unit, save: (String, String?) -> Unit,
) {
    fun label(key: String) = labels.getString(key)
    var title by rememberSaveable(file.id) { mutableStateOf(file.title) }
    var description by rememberSaveable(file.id) { mutableStateOf(file.description) }
    val name = title.trim()
    val note = description.trim()
    val titleLength = name.codePointCount(0, name.length)
    val noteLength = note.codePointCount(0, note.length)
    val titleInvalid = titleLength !in 1..160 || name.any { it.isISOControl() }
    val noteInvalid = noteLength > 2000 || note.any { it.isISOControl() && it !in "\r\n\t" }
    val editable = ready && error != "fileChanged"
    val changed = name != file.title || note != file.description
    val valid = editable && changed && !titleInvalid && !noteInvalid

    AlertDialog(
        onDismissRequest = { if (ready) dismiss() },
        title = { Text(label("editFileInfo")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.name, style = MaterialTheme.typography.bodyMedium)
                if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let {
                    Text(labels.optString(it, label("storageUnavailable")), color = MaterialTheme.colorScheme.error)
                }
                OutlinedTextField(
                    title, { title = it; clearError() }, Modifier.fillMaxWidth(),
                    label = { Text(label("fileTitle")) }, singleLine = true,
                    enabled = editable, isError = titleInvalid,
                    supportingText = { Text(if (titleInvalid) label("fileTitleInvalid") else "$titleLength / 160") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )
                OutlinedTextField(
                    description, { description = it; clearError() }, Modifier.fillMaxWidth(),
                    label = { Text(label("fileDescription")) }, minLines = 2, maxLines = 5,
                    enabled = editable, isError = noteInvalid,
                    supportingText = { Text(if (noteInvalid) label("fileDescriptionInvalid") else "$noteLength / 2000") },
                )
            }
        },
        confirmButton = {
            Button({ save(name, note.ifEmpty { null }) }, enabled = valid) { Text(label("save")) }
        },
        dismissButton = { TextButton(dismiss, enabled = ready) { Text(label("cancel")) } },
    )
}
