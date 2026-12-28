package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.canabicultarr.engine.*
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun StrainCatalog(
    engine: AndroidSites, labels: JSONObject, site: String?, showPlants: ((String) -> Unit)? = null, back: () -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf("name") }
    var page by rememberSaveable { mutableIntStateOf(1) }
    var refresh by remember { mutableIntStateOf(0) }
    val query = RecordRequest.Strains(page, search.trim(), includeCovers = true, sort = sort)
    var result by remember(query, refresh) { mutableStateOf<RecordResult?>(null) }
    var selection by rememberSaveable(query, refresh) { mutableStateOf<Map<String, Long>?>(null) }
    var editingBatch by rememberSaveable(query, refresh) { mutableStateOf(false) }
    var batchSaved by remember(query) { mutableStateOf(false) }
    var viewing by rememberSaveable { mutableStateOf<String?>(null) }
    var gallery by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val grid = rememberLazyGridState()
    fun label(key: String) = labels.getString(key)
    BackHandler {
        if (selection != null) selection = null else back()
    }

    LaunchedEffect(query, refresh) {
        if (query.search.isNotEmpty()) delay(220)
        val job = currentCoroutineContext()
        val response = withContext(Dispatchers.IO) {
            engine.execute(query, cancelled = { !job.isActive })
        }
        if (response.error == null && response.data.isEmpty() && page > 1) {
            page--
        } else {
            result = response
        }
    }
    LaunchedEffect(query) { grid.scrollToItem(0) }

    val numbers = rememberLocaleFormat { NumberFormat.getIntegerInstance(it) }
    val strains = result?.data.orEmpty().filterIsInstance<Strain>()
    if (gallery != null) {
        strains.find { it.id == gallery }?.let { strain ->
            FileBrowser(engine, labels, strain = strain, back = { gallery = null; refresh++ })
            return
        }
    }

    val versions = selection
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = DashboardLayout.maxWidth).fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
            if (versions == null) {
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    DashboardIconButton("chevronLeft", label("back"), onClick = back)
                    val count = result?.strainCount?.let { " · " + numbers.format(it) }.orEmpty()
                    Text(label("strains") + count, Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    DashboardIconButton("check", label("selectStrains"), enabled = strains.isNotEmpty()) {
                        focus.clearFocus()
                        batchSaved = false
                        selection = emptyMap()
                    }
                    DashboardIconButton("refresh", label("refresh")) { refresh++ }
                    DashboardIconButton("plus", label("addStrain")) { adding = true }
                }
            } else {
                PageSelectionBar(
                    labels, "selectedStrains", mapOf("editStrains" to "editStrains"), versions.size,
                    checked = strains.isNotEmpty() && strains.all { it.id in versions },
                    togglePage = { all -> selection = if (all) strains.associate { it.id to it.version } else emptyMap() },
                    cancel = { selection = null },
                    open = { focus.clearFocus(); editingBatch = true },
                )
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 618.dp && LocalDensity.current.fontScale <= 1.3f
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DashboardSearch(label("searchStrains"), search, label("clearFilters"),
                        reset = if (search.isEmpty() && sort == "name") null else {
                            { search = ""; sort = "name"; page = 1 }
                        }) {
                        if (it.length <= 120) { search = it; page = 1 }
                    }
                    val options = linkedMapOf("name" to label("sortName"),
                        "recent" to label("sortNewest"), "oldest" to label("sortOldest"))
                    CatalogSort(label("sortStrains"), options, sort, wide) {
                        focus.clearFocus()
                        sort = it
                        page = 1
                    }
                }
            }
            LazyVerticalGrid(
                dashboardCells(), state = grid, modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
                horizontalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                val response = result
                if (response == null) {
                    item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                } else {
                    if (batchSaved) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(label("strainsSaved"), color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    if (response.data.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Text(labels.optString(response.error ?: "emptyStrains", label("storageUnavailable")),
                                    Modifier.padding(16.dp),
                                    color = if (response.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    items(strains, key = { it.id }) { row ->
                        val checked = versions?.containsKey(row.id) == true
                        OutlinedCard(
                            onClick = {
                                focus.clearFocus()
                                if (versions == null) viewing = row.id
                                else selection = if (checked) versions - row.id else versions + (row.id to row.version)
                            },
                            modifier = Modifier.fillMaxWidth().semantics {
                                if (versions != null) {
                                    role = Role.Checkbox
                                    toggleableState = ToggleableState(checked)
                                }
                            },
                            border = BorderStroke(1.dp, if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                            colors = CardDefaults.outlinedCardColors(
                                containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            ),
                        ) {
                            Box {
                                PlantCover(row.coverPath)
                                if (versions == null) Box(Modifier.align(Alignment.BottomStart).padding(8.dp)) {
                                    DashboardIconButton("image", label("strainPhotos")) {
                                        focus.clearFocus()
                                        gallery = row.id
                                    }
                                }
                            }
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    if (versions != null) Checkbox(checked, onCheckedChange = null)
                                    DashboardRecordName(row.name, row.id, Modifier.weight(1f), arrow = versions == null)
                                }
                                StrainBadges(labels, row.traits)
                                StrainMeasurements(labels, row.traits)
                                row.traits.lineage?.let {
                                    Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (versions == null && site != null) {
                                    PlantActionButton("sprout", label("addPlant")) { selected = row.name }
                                }
                            }
                        }
                    }
                    if (page > 1 || response.hasNext) item(span = { GridItemSpan(maxLineSpan) }) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            if (page > 1) TextButton({ page-- }) { Text(label("previous")) }
                            if (response.hasNext) TextButton({ page++ }) { Text(label("next")) }
                        }
                    }
                }
            }
        }
    }
    if (versions != null && editingBatch) {
        StrainEditor(engine, labels, original = null, versions = versions,
            dismiss = { editingBatch = false }, reload = { refresh++ }) {
            batchSaved = true
            refresh++
        }
    }
    selected?.let { name ->
        if (site != null) PlantEditor(engine, labels, site, null, initialStrain = name, dismiss = { selected = null }) {
            selected = null
            back()
        }
    }
    if (adding) {
        StrainEditor(engine, labels, null, dismiss = { adding = false }) {
            adding = false
            search = requireNotNull(it).name
            page = 1
            refresh++
        }
    }
    viewing?.let { id ->
        StrainDialog(engine, labels, id, dismiss = { viewing = null }, showPlants = showPlants) {
            viewing = null
            refresh++
        }
    }
}

@Composable
internal fun StrainBadges(
    labels: JSONObject, traits: StrainTraits, strain: String? = null, open: (() -> Unit)? = null,
) {
    StrainBadges(labels, traits.badges(), strain, open)
}

internal fun StrainTraits.badges() = listOfNotNull(
    classification, "triploid".takeIf { isTriploid }, "f1".takeIf { isF1 }, seedType,
)

@Composable
internal fun StrainBadges(
    labels: JSONObject, tags: List<String>, strain: String? = null, open: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
) {
    if (tags.isEmpty() && strain == null && leading == null && trailing == null) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        leading?.invoke()
        if (strain != null) {
            val action = if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClick = open)
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
                BadgeCaption("strain", strain, action)
            }
        }
        for (tag in tags) {
            val colors = MaterialTheme.colorScheme
            val tone = when (tag) {
                "indica" -> Color(0xFF245697) to Color(0xFFDCEBFF)
                "sativa" -> Color(0xFF922E37) to Color(0xFFFFE1E3)
                "hybrid" -> Color(0xFF704905) to Color(0xFFFFEBBA)
                else -> colors.onSecondaryContainer to colors.secondaryContainer
            }
            val dark = tag in setOf("indica", "sativa", "hybrid") && colors.surface.luminance() < 0.5f
            Surface(
                color = if (dark) tone.first else tone.second, contentColor = if (dark) tone.second else tone.first,
                shape = MaterialTheme.shapes.large,
            ) {
                val icon = when (tag) {
                    "indica", "sativa", "hybrid" -> "strain"
                    "triploid" -> "triploid"
                    "f1" -> "biceps"
                    else -> "seed"
                }
                BadgeCaption(icon, labels.optString("trait_$tag", tag))
            }
        }
        trailing?.invoke()
    }
}

@Composable
internal fun BadgeCaption(icon: String, title: String, modifier: Modifier = Modifier) {
    Row(modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        WebIcon(icon, size = 13.dp)
        Text(title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StrainMeasurements(labels: JSONObject, traits: StrainTraits) {
    val readings = listOfNotNull(
        traits.thc?.let { labels.getString("thc") + " " + it },
        traits.cbd?.let { labels.getString("cbd") + " " + it },
        traits.theoreticalYield?.let { value ->
            val number = value.toBigDecimalOrNull()
            val display = if (number == null) value else NumberFormat.getNumberInstance(appLocale).format(number)
            "$display g/m²"
        },
    )
    if (readings.isNotEmpty()) {
        Text(readings.joinToString("  ·  "), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun StrainDialog(
    engine: AndroidSites, labels: JSONObject, id: String, dismiss: () -> Unit,
    showPlants: ((String) -> Unit)? = null, saved: (Strain) -> Unit,
) {
    val context = LocalContext.current
    var editing by rememberSaveable(id) { mutableStateOf(false) }
    var row by remember(id) { mutableStateOf<Strain?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id) {
        val job = currentCoroutineContext()
        val result = withContext(Dispatchers.IO) {
            engine.execute(RecordRequest.GetStrain(id), cancelled = { !job.isActive })
        }
        error = result.error
        row = result.data.singleOrNull() as? Strain
    }
    val current = row
    if (editing && current != null) {
        StrainEditor(engine, labels, current, dismiss = { editing = false }) { saved(requireNotNull(it)) }
        return
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(current?.name ?: labels.getString("strain"), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (current == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(labels.optString(it, labels.getString("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
                if (current != null) {
                    val traits = current.traits
                    Text("#" + current.id.take(8), style = MaterialTheme.typography.labelMedium)
                    StrainBadges(labels, traits)
                    StrainMeasurements(labels, traits)
                    if (showPlants != null) {
                        FilledTonalButton(onClick = { showPlants(current.id) }) {
                            WebIcon("leaf", size = 18.dp)
                            Text(labels.getString("catalogViewPlants"), Modifier.padding(start = 8.dp))
                        }
                    }
                    val fields = listOf("lineage" to traits.lineage, "aroma" to traits.aroma,
                        "reportedEffects" to traits.reportedEffects, "notes" to traits.notes)
                    traits.sourceUrl?.let { link ->
                        val uri = link.toUri()
                        if (uri.scheme?.lowercase() in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
                            OutlinedButton(onClick = {
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                } catch (_: ActivityNotFoundException) {
                                    error = "noBrowser"
                                } catch (_: SecurityException) {
                                    error = "noBrowser"
                                }
                            }) {
                                Text(labels.getString("sourceUrl") + " · " + uri.host + " ↗",
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    fields.forEach { (key, value) ->
                        if (!value.isNullOrBlank()) {
                            Column {
                                Text(labels.getString(key), style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary)
                                SelectionContainer { Text(value) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button({ editing = true }, enabled = current != null) { Text(labels.getString("edit")) }
        },
        dismissButton = { TextButton(dismiss) { Text(labels.getString("close")) } },
    )
}

@Composable
private fun StrainEditor(
    engine: AndroidSites, labels: JSONObject, original: Strain?, dismiss: () -> Unit,
    versions: Map<String, Long>? = null, reload: () -> Unit = dismiss, saved: (Strain?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val batch = versions != null
    val traits = original?.traits ?: StrainTraits()
    val version = rememberSaveable { original?.version ?: 0L }
    var name by rememberSaveable { mutableStateOf(original?.name.orEmpty()) }
    var genetics by rememberSaveable { mutableStateOf(traits.classification) }
    var seedType by rememberSaveable { mutableStateOf(traits.seedType) }
    var isTriploid by rememberSaveable { mutableStateOf(if (batch) null else traits.isTriploid) }
    var isF1 by rememberSaveable { mutableStateOf(if (batch) null else traits.isF1) }
    var thc by rememberSaveable { mutableStateOf(traits.thc.orEmpty()) }
    var cbd by rememberSaveable { mutableStateOf(traits.cbd.orEmpty()) }
    var expected by rememberSaveable { mutableStateOf(traits.theoreticalYield.orEmpty()) }
    var lineage by rememberSaveable { mutableStateOf(traits.lineage.orEmpty()) }
    var aroma by rememberSaveable { mutableStateOf(traits.aroma.orEmpty()) }
    var effects by rememberSaveable { mutableStateOf(traits.reportedEffects.orEmpty()) }
    var notes by rememberSaveable { mutableStateOf(traits.notes.orEmpty()) }
    var source by rememberSaveable { mutableStateOf(traits.sourceUrl.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    fun label(key: String) = labels.getString(key)
    val defaultChoice = if (batch) StockChoice("keep", label("keepValue")) else StockChoice("", label("unspecified"))
    fun options(vararg values: String) = buildList {
        add(defaultChoice)
        if (batch) add(StockChoice("", label("clearValue")))
        values.forEach { add(StockChoice(it, label("trait_$it"))) }
    }
    fun String.change() = trim().ifBlank { null }
    val changes = if (batch) StrainTraitChanges(
        classification = genetics, seedType = seedType, isTriploid = isTriploid, isF1 = isF1,
        thc = thc.change(), cbd = cbd.change(), theoreticalYield = expected.change(), lineage = lineage.change(),
        aroma = aroma.change(), reportedEffects = effects.change(), sourceUrl = source.change(),
    ) else null
    val conflict = batch && error == "strainBatchConflict"
    val canSave = if (versions == null) name.isNotBlank() else versions.isNotEmpty() && changes != StrainTraitChanges()

    fun submit() {
        if (busy || conflict || !canSave) return
        busy = true
        error = null
        val request = if (versions != null && changes != null) {
            RecordRequest.BatchStrains(versions, changes)
        } else {
            val draft = StrainTraits(
                classification = genetics, seedType = seedType, isTriploid = isTriploid == true, isF1 = isF1 == true,
                thc = thc, cbd = cbd, theoreticalYield = expected, lineage = lineage, aroma = aroma,
                reportedEffects = effects, notes = notes, sourceUrl = source,
            )
            RecordRequest.SaveStrain(name, draft, original?.id, version)
        }
        scope.launch {
            try {
                val job = currentCoroutineContext()
                val response = withContext(Dispatchers.IO) { engine.execute(request, cancelled = { !job.isActive }) }
                val strain = response.data.singleOrNull() as? Strain
                when {
                    batch && response.status == 409 -> error = "strainBatchConflict"
                    response.error != null -> error = response.error
                    response.status !in 200..299 || !batch && strain == null -> error = "storageUnavailable"
                    else -> saved(strain)
                }
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = {
            Text(if (versions != null) label("editStrains") + " · " + versions.size
                else label(if (original == null) "addStrain" else "editStrain"))
        },
        text = {
            Column {
                if (conflict) {
                    Text(label("strainBatchConflict"), color = MaterialTheme.colorScheme.error)
                    return@Column
                }
                PrimaryTabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
                    listOf("overview", if (batch) "fileDescription" else "notes").forEachIndexed { index, key ->
                        Tab(selected = index == tab, onClick = { tab = index }, text = { Text(label(key)) })
                    }
                }
                error?.let { Text(labels.optString(it, label("invalidStrain")), color = MaterialTheme.colorScheme.error) }
                key(tab) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        @Composable
                        fun input(key: String, value: String, onChange: (String) -> Unit) {
                            val keyboard = when (key) {
                                "theoreticalYield" -> KeyboardType.Decimal
                                "sourceUrl" -> KeyboardType.Uri
                                else -> KeyboardType.Text
                            }
                            OutlinedTextField(
                                value, onChange, Modifier.fillMaxWidth(), enabled = !busy,
                                label = { Text(label(key)) }, keyboardOptions = KeyboardOptions(keyboardType = keyboard),
                                singleLine = tab == 0 || key == "sourceUrl",
                                minLines = if (key == "notes") 3 else 1, maxLines = if (tab == 0 || key == "sourceUrl") 1 else 6,
                            )
                        }
                        @Composable
                        fun flag(key: String, checked: Boolean?, change: (Boolean?) -> Unit) {
                            if (batch) {
                                val choices = listOf(defaultChoice, StockChoice("true", label("yes")), StockChoice("false", label("no")))
                                ChoicePicker(label(key), choices, checked?.toString() ?: defaultChoice.id, !busy) {
                                    change(it.toBooleanStrictOrNull())
                                }
                                return
                            }
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked == true, enabled = !busy, role = Role.Switch,
                                    onValueChange = change),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(label(key), Modifier.weight(1f))
                                Switch(checked = checked == true, onCheckedChange = null, enabled = !busy)
                            }
                        }
                        if (batch) Text(label("strainBatchHint"), style = MaterialTheme.typography.bodySmall)
                        if (tab == 0) {
                            if (!batch) input("strain", name) { name = it }
                            ChoicePicker(label("classification"), options("indica", "sativa", "hybrid"), genetics ?: defaultChoice.id, !busy) {
                                genetics = it.takeUnless { value -> value == defaultChoice.id }
                            }
                            flag("trait_triploid", isTriploid) { isTriploid = it }
                            flag("trait_f1", isF1) { isF1 = it }
                            ChoicePicker(label("seedType"), options("feminized", "regular", "auto"), seedType ?: defaultChoice.id, !busy) {
                                seedType = it.takeUnless { value -> value == defaultChoice.id }
                            }
                            input("thc", thc) { thc = it }
                            input("cbd", cbd) { cbd = it }
                            input("theoreticalYield", expected) { expected = it }
                        } else {
                            input("lineage", lineage) { lineage = it }
                            input("aroma", aroma) { aroma = it }
                            input("reportedEffects", effects) { effects = it }
                            input("sourceUrl", source) { source = it }
                            if (!batch) input("notes", notes) { notes = it }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { if (conflict) reload() else submit() }, enabled = !busy && (canSave || conflict)) {
                Text(label(if (conflict) "refresh" else if (busy) "busy" else "save"))
            }
        },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text(label("cancel")) } },
    )
}
