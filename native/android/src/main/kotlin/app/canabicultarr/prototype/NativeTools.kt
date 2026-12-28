package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.ImageSample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.text.DateFormat
import java.util.Date

private class Observation(
    val name: String, val note: String, val photo: Bitmap, val result: ImageSample, val saved: Date = Date(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NativeTools(
    labels: JSONObject, startWithLight: Boolean = false, picking: (Boolean) -> Unit = {}, close: () -> Unit,
) {
    BackHandler(onBack = close)
    var tab by rememberSaveable { mutableIntStateOf(if (startWithLight) 1 else 0) }
    var pickerFailed by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    var plant by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<Observation?>(null) }
    val gallery = remember { mutableStateListOf<Observation>() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        picking(false)
        if (uri != null) {
            selected = uri
            preview = null
            note = ""
        }
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = close) { Text("‹  " + labels.getString("back")) }
                Text(labels.getString("nativeTools"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            }
            PrimaryTabRow(selectedTabIndex = tab) {
                listOf("trichomeTool", "lightTool").forEachIndexed { index, key ->
                    Tab(selected = index == tab, onClick = { tab = index }, text = { Text(labels.getString(key)) })
                }
            }
            key(tab) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (tab == 1) {
                        AmbientLight(labels)
                    } else {
                        Text(labels.getString("visualHint"), style = MaterialTheme.typography.bodyMedium)
                        FilledTonalButton(onClick = {
                            pickerFailed = false
                            picking(true)
                            try {
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            } catch (_: ActivityNotFoundException) {
                                picking(false)
                                pickerFailed = true
                            }
                        }) { Text(labels.getString("pickImage")) }
                        if (pickerFailed) Text(labels.getString("photoError"), color = MaterialTheme.colorScheme.error)
                        val current = preview
                        if (current != null) {
                            HeadReport(labels, current.photo, current.result)
                            Text(current.name, style = MaterialTheme.typography.titleMedium)
                            if (current.note.isNotBlank()) Text(current.note)
                        } else selected?.let { uri ->
                            PhotoReadout(labels, uri) { photo, result ->
                                if (gallery.size < 5) {
                                    OutlinedTextField(plant, { plant = it.take(120) }, singleLine = true,
                                        label = { Text(labels.getString("toolPlant")) }, modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(note, { note = it.take(500) }, maxLines = 4,
                                        label = { Text(labels.getString("toolNote")) }, modifier = Modifier.fillMaxWidth())
                                    Button(enabled = plant.isNotBlank(), onClick = {
                                        val entry = Observation(plant.trim(), note.trim(), photo, result)
                                        gallery.add(0, entry)
                                        selected = null
                                        preview = entry
                                    }) { Text(labels.getString("toolSave")) }
                                } else Text(labels.getString("toolFull"))
                            }
                        }
                        Text(labels.getString("toolGallery"), style = MaterialTheme.typography.titleMedium)
                        Text(labels.getString("toolGalleryInfo"), style = MaterialTheme.typography.bodySmall)
                        val date = rememberLocaleFormat { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, it) }
                        gallery.groupBy { it.name }.forEach { (name, entries) ->
                            Text(name, style = MaterialTheme.typography.titleSmall)
                            entries.forEach { entry ->
                                OutlinedCard(Modifier.fillMaxWidth()) {
                                    TextButton({
                                        preview = entry
                                        selected = null
                                        plant = entry.name
                                    }, modifier = Modifier.fillMaxWidth()) {
                                        Image(entry.photo.asImageBitmap(), null, Modifier.size(60.dp))
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(date.format(entry.saved))
                                            Text(labels.getString(entry.result.stage.ifEmpty { "unknownStage" }))
                                            if (entry.note.isNotBlank()) Text(entry.note, maxLines = 2)
                                        }
                                    }
                                    TextButton({
                                        gallery.remove(entry)
                                        if (preview === entry) preview = null
                                    }) { Text(labels.getString("toolForget"), color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoReadout(labels: JSONObject, uri: Uri, save: @Composable (Bitmap, ImageSample) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    var image by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var sample by remember(uri) { mutableStateOf<ImageSample?>(null) }
    var failed by remember(uri) { mutableStateOf(false) }
    LaunchedEffect(uri) {
        try {
            val bytes = withContext(Dispatchers.IO) { resolver.readPhoto(uri) }
            val bitmap = withContext(Dispatchers.Default) { decodeToolPhoto(bytes) }
            image = bitmap
            sample = withContext(Dispatchers.Default) { bitmap.inspectTrichomes() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            failed = true
        } catch (_: RuntimeException) {
            failed = true
        }
    }
    val photo = image
    val result = sample
    if (failed) Text(labels.getString("photoError"), color = MaterialTheme.colorScheme.error)
    else if (photo != null && result != null) {
        HeadReport(labels, photo, result)
        save(photo, result)
    } else LinearProgressIndicator(Modifier.fillMaxWidth())
}

@Composable
private fun HeadReport(labels: JSONObject, photo: Bitmap, result: ImageSample) {
    var markers by remember { mutableStateOf(true) }
    Image(photo.asImageBitmap(), labels.getString("photo"),
        Modifier.fillMaxWidth().heightIn(min = 132.dp, max = 300.dp).clip(MaterialTheme.shapes.medium)
            .drawWithContent {
                drawContent()
                if (markers) {
                    val scale = minOf(size.width / photo.width, size.height / photo.height)
                    val x = (size.width - photo.width * scale) / 2
                    val y = (size.height - photo.height * scale) / 2
                    for (head in result.heads) {
                        val center = Offset(x + head.x * scale, y + head.y * scale)
                        drawCircle(Color.Black, head.radius * scale, center, style = Stroke(2.dp.toPx()))
                        drawCircle(Color(head.rgb or 0xff000000.toInt()), head.radius * scale, center, style = Stroke(1.dp.toPx()))
                    }
                }
            })
    if (result.heads.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(labels.getString("toolMarkers"), modifier = Modifier.weight(1f))
            Switch(markers, { markers = it }, Modifier.semantics { contentDescription = labels.getString("toolMarkers") })
        }
        if (markers) Text(labels.getString("toolLegend"), style = MaterialTheme.typography.bodySmall)
    }
    SampleCard(labels, result)
}

@Composable
private fun SampleCard(labels: JSONObject, sample: ImageSample) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(labels.getString(sample.stage.ifEmpty { "unknownStage" }), style = MaterialTheme.typography.titleLarge)
            if (sample.quality.isNotEmpty()) Text(labels.getString(sample.quality), color = MaterialTheme.colorScheme.primary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CountCell(labels.getString("clearHeads"), sample.clear)
                CountCell(labels.getString("milkyHeads"), sample.milky)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CountCell(labels.getString("amberHeads"), sample.amber)
                CountCell(labels.getString("unknownHeads"), sample.unknown)
            }
            if (sample.issue.isNotEmpty()) Text(labels.getString(sample.issue), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun RowScope.CountCell(label: String, value: Int) {
    Surface(Modifier.weight(1f), color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.small) {
        Column(Modifier.padding(10.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value.toString(), style = MaterialTheme.typography.titleLarge)
        }
    }
}
