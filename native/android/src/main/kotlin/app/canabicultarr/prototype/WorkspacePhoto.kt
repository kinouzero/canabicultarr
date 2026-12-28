package app.canabicultarr.prototype

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.TRANSFER_LIMIT
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val imageTypes = arrayOf("image/jpeg", "image/png", "image/webp")

internal class WorkspacePhoto private constructor(val bytes: ByteArray, val preview: Bitmap) {
    companion object {
        fun read(bytes: ByteArray): WorkspacePhoto? {
            if (bytes.size !in 1..TRANSFER_LIMIT) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val mime = bounds.outMimeType ?: return null
            if (mime !in imageTypes || bounds.outWidth.toLong() * bounds.outHeight !in 1L..16_000_000L) {
                return null
            }
            return try {
                WorkspacePhoto(bytes, decodeToolPhoto(bytes))
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun capture(frame: Bitmap, rotation: Int): WorkspacePhoto {
            val photo = frame.fitPhoto(rotation)
            val output = ByteArrayOutputStream()
            check(photo.compress(Bitmap.CompressFormat.JPEG, 90, output) && output.size() in 1..TRANSFER_LIMIT)
            return WorkspacePhoto(output.toByteArray(), photo)
        }
    }
}

// Never save paired image bytes or picker URIs in activity state.
internal class WorkspacePhotoDraft {
    var photo by mutableStateOf<WorkspacePhoto?>(null)
    var filming by mutableStateOf(false)
    var reading by mutableStateOf(false)
    val ready get() = !reading && !filming && photo != null
}

@Composable
internal fun WorkspacePhotoInput(
    draft: WorkspacePhotoDraft, title: String, labels: JSONObject, enabled: Boolean,
    picking: (Boolean) -> Unit, error: (String?) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picking(false)
        if (uri != null) {
            draft.photo = null
            draft.reading = true
            scope.launch {
                try {
                    draft.photo = withContext(Dispatchers.IO) {
                        if (uri.scheme != ContentResolver.SCHEME_CONTENT) null
                        else WorkspacePhoto.read(resolver.readPhoto(uri, TRANSFER_LIMIT))
                    }
                    if (draft.photo == null) error("serverPhotoHint")
                } finally {
                    draft.reading = false
                }
            }
        }
    }
    BackHandler(draft.filming) { draft.filming = false }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(labels.getString("serverPhotoHint"), style = MaterialTheme.typography.bodyMedium)
        if (draft.reading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (draft.filming) {
            val capture = remember { AtomicBoolean(false) }
            CameraPreview<WorkspacePhoto>(analyze = { frame ->
                if (capture.compareAndSet(true, false)) {
                    WorkspacePhoto.capture(frame.toBitmap(), frame.imageInfo.rotationDegrees)
                } else null
            }) { photo ->
                draft.filming = false
                if (photo == null) error("noCamera") else draft.photo = photo
            }
            Button(onClick = { capture.set(true) }) { Text(labels.getString("serverTakePhoto")) }
        } else {
            draft.photo?.let { photo ->
                Image(photo.preview.asImageBitmap(), labels.getString("photo"),
                    Modifier.fillMaxWidth().heightIn(max = 320.dp))
            }
        }
        if (enabled && !draft.reading) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!draft.filming) {
                    OutlinedButton(onClick = {
                        error(null)
                        picking(true)
                        try {
                            choose.launch(imageTypes)
                        } catch (_: ActivityNotFoundException) {
                            picking(false)
                            error("storageUnavailable")
                        } catch (_: SecurityException) {
                            picking(false)
                            error("storageUnavailable")
                        }
                    }) { Text(title) }
                }
                CameraButton(labels, draft.filming) { error(null); draft.filming = it }
                if (!draft.filming && draft.photo != null) {
                    TextButton(onClick = { draft.photo = null; error(null) }) { Text(labels.getString("remove")) }
                }
            }
        }
    }
}

@Composable
private fun CameraButton(labels: JSONObject, filming: Boolean, change: (Boolean) -> Unit) {
    var denied by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        denied = !allowed
        change(allowed)
    }
    Button(onClick = {
        if (filming) change(false) else permission.launch(Manifest.permission.CAMERA)
    }) { Text(labels.getString(if (filming) "stopCamera" else "startCamera")) }
    if (denied) Text(labels.getString("noCamera"), color = MaterialTheme.colorScheme.error)
}
