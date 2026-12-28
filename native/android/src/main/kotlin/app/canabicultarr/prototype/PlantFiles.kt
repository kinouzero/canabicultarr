package app.canabicultarr.prototype

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.Document
import app.canabicultarr.engine.RecordRequest
import java.io.File
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class PhotoLink(val label: String, val confirm: () -> Unit)

@Composable
internal fun DocumentPreviewDialog(
    file: Document, labels: JSONObject, engine: AndroidSites? = null,
    export: (() -> Unit)? = null, link: PhotoLink? = null, close: () -> Unit,
) {
    // Mixed attachment lists and PDFs defer opening their private file until a tap.
    val opened by produceState<Document?>(file.takeIf { it.path != null || engine == null }, file) {
        if (engine != null && file.path == null) {
            val job = currentCoroutineContext()
            val response = withContext(Dispatchers.IO) {
                engine.execute(RecordRequest.OpenDocument(file.id), cancelled = { !job.isActive })
            }
            value = response.data.singleOrNull() as? Document ?: file
        }
    }
    val path = opened?.path
    val photo = if (path != null && file.mimeType.startsWith("image/")) {
        rememberPreview(path) { decodeFilePreview(path, 1280) }
    } else null
    AlertDialog(
        onDismissRequest = close,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.title ?: file.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (link != null && export != null) {
                    DashboardIconButton("download", labels.getString("export"), path != null, export)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (file.title != null && file.title != file.name) {
                    Text(file.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                when {
                    opened == null || photo?.loading == true -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    photo?.bitmap != null -> Box(
                        Modifier.fillMaxWidth().heightIn(max = 300.dp), contentAlignment = Alignment.Center,
                    ) {
                        val image = photo.bitmap
                        Image(image.asImageBitmap(), labels.getString("photo"),
                            Modifier.aspectRatio(image.width.toFloat() / image.height), contentScale = ContentScale.Fit)
                    }
                    path != null && file.mimeType == "application/pdf" -> PdfPreview(path, labels)
                    else -> Text(labels.getString("fileUnavailable"))
                }
            }
        },
        confirmButton = {
            when {
                link != null -> Button(link.confirm, enabled = photo?.bitmap != null) { Text(link.label) }
                export != null -> Button(export, enabled = path != null) { Text(labels.getString("export")) }
                else -> TextButton(close) { Text(labels.getString("close")) }
            }
        },
        dismissButton = if (export == null && link == null) null else { {
            TextButton(close) { Text(labels.getString("close")) }
        } },
    )
}

@Composable
private fun PdfPreview(path: String, labels: JSONObject) {
    var index by remember(path) { mutableIntStateOf(0) }
    var count by remember(path) { mutableIntStateOf(0) }
    var image by remember(path, index) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(path, index) { mutableStateOf(false) }
    LaunchedEffect(path, index) {
        val page = index
        val rendered = withContext(Dispatchers.IO) {
            try {
                renderJournalPage(path, page)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                // Password-protected and malformed documents cannot be rendered.
                null
            }
        }
        if (rendered == null) failed = true else {
            image = rendered.first
            count = rendered.second
        }
    }
    Column(Modifier.fillMaxWidth().height(340.dp)) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            val bitmap = image
            when {
                failed -> Text(labels.getString("fileUnavailable"))
                bitmap == null -> CircularProgressIndicator()
                else -> Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
        if (count > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton({ index-- }, enabled = index > 0) { Text(labels.getString("previous")) }
            Text("${index + 1} / $count")
            TextButton({ index++ }, enabled = index + 1 < count) { Text(labels.getString("next")) }
        }
    }
}

// Keep the private file in the app and decode only the requested page at preview resolution.
internal fun renderJournalPage(path: String, index: Int): Pair<Bitmap, Int> =
    ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            renderer.openPage(index).use { page ->
                require(page.width > 0 && page.height > 0)
                val edge = maxOf(page.width, page.height)
                fun scaled(size: Int) = (1280L * size / edge).toInt().coerceAtLeast(1)
                val bitmap = createBitmap(scaled(page.width), scaled(page.height))
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap to renderer.pageCount
            }
        }
    }

@Composable
internal fun FilePreview(path: String?, labels: JSONObject, modifier: Modifier, thumbnail: Boolean = false) {
    PhotoPreview(path, labels, modifier, thumbnail) {
        decodeFilePreview(checkNotNull(path), if (thumbnail) 384 else 1280)
    }
}

@Composable
internal fun PhotoPreview(
    source: Any?, labels: JSONObject, modifier: Modifier, thumbnail: Boolean = false, decode: () -> Bitmap,
) {
    key(thumbnail) {
        PreviewFrame(source, modifier, decode) { bitmap ->
            if (bitmap == null) Text(labels.getString("missingFile"), Modifier.padding(12.dp))
            else Image(bitmap.asImageBitmap(), labels.getString("photo"), Modifier.fillMaxSize(),
                contentScale = if (thumbnail) ContentScale.Crop else ContentScale.Fit)
        }
    }
}

@Composable
internal fun PlantCover(path: String?) = DashboardCover(path, resizeToFit = true) { edge ->
    decodeFilePreview(checkNotNull(path), edge)
}

@Composable
internal fun ConnectedCover(jpeg: String?) = DashboardCover(jpeg) {
    decodeToolPhoto(Base64.decode(checkNotNull(jpeg)))
}

@Composable
private fun DashboardCover(source: String?, resizeToFit: Boolean = false, decode: (Int) -> Bitmap) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = minOf(256.dp, maxWidth / 1.6f)
        val frame = Modifier.fillMaxWidth().height(height).background(MaterialTheme.colorScheme.surfaceContainer)
        // Re-decode local covers only when resizing changes the required resolution tier.
        val edge = if (resizeToFit) ((constraints.maxWidth - 1) / 256 + 1).coerceIn(1, 4) * 256 else 1024
        PreviewFrame(source?.let { it to edge }, frame, { decode(edge) }) { bitmap ->
            if (bitmap == null) {
                Icon(painterResource(R.drawable.brand_monochrome), null, Modifier.size(84.dp),
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
            } else {
                val photo = bitmap.asImageBitmap()
                val portrait = bitmap.height >= bitmap.width
                if (portrait) {
                    // Android 11 and older ignore Compose blur. Upscale a tiny sample for a soft backdrop.
                    val backdrop = if (Build.VERSION.SDK_INT >= 31) photo else remember(bitmap) {
                        bitmap.scale(6, 6).asImageBitmap()
                    }
                    Image(backdrop, null, Modifier.fillMaxSize().blur(18.dp), contentScale = ContentScale.Crop, alpha = 0.55f)
                }
                Image(photo, null, Modifier.fillMaxSize(), contentScale = if (portrait) ContentScale.Fit else ContentScale.Crop)
            }
        }
    }
}

internal class PreviewImage(val bitmap: Bitmap?, val loading: Boolean = false)

@Composable
private fun PreviewFrame(
    source: Any?, modifier: Modifier, decode: () -> Bitmap, content: @Composable (Bitmap?) -> Unit,
) {
    val preview = rememberPreview(source, decode)
    Box(modifier, contentAlignment = Alignment.Center) {
        if (preview.loading) CircularProgressIndicator(Modifier.size(24.dp)) else content(preview.bitmap)
    }
}

@Composable
internal fun rememberPreview(source: Any?, decode: () -> Bitmap): PreviewImage {
    var image by remember(source) { mutableStateOf(PreviewImage(null, loading = source != null)) }
    LaunchedEffect(source) {
        if (source == null) return@LaunchedEffect
        val bitmap = withContext(Dispatchers.IO) {
            try {
                decode()
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IOException) {
                null
            }
        }
        image = PreviewImage(bitmap)
    }
    return image
}
