package app.canabicultarr.prototype

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.text.DateFormat
import java.text.NumberFormat
import java.time.ZonedDateTime
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// A place with two null fields means plants directly on the site, distinct from an unfiltered list.
internal data class PlantGalleryPlace(val room: String?, val zone: String?) : java.io.Serializable {
    val location get() = PlantLocation(room, zone)
}

internal fun List<Plant>.galleryByPlace() = groupBy { PlantGalleryPlace(it.room, it.zone) }

@Composable
internal fun PlantDashboard(
    engine: AndroidSites, labels: JSONObject, site: String, title: String, back: () -> Unit, schedule: () -> Unit,
    workspace: (WorkspaceRoute) -> Unit, openSuggestions: (String) -> Unit,
    strainFilter: String?, showPlants: (String) -> Unit, select: (Plant) -> Unit,
) {
    fun label(key: String) = labels.getString(key)
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("all") }
    var sort by rememberSaveable { mutableStateOf("recent") }
    var grouped by rememberSaveable { mutableStateOf(true) }
    var place by rememberSaveable { mutableStateOf<PlantGalleryPlace?>(null) }
    var collapsed by rememberSaveable(site) { mutableStateOf(emptySet<PlantGalleryPlace>()) }
    val gallery = grouped && place == null
    val rootPage = rememberSaveable(search, filter, sort, grouped) { mutableIntStateOf(1) }
    var page by (if (place == null) rootPage else rememberSaveable { mutableIntStateOf(1) })
    var refresh by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<RecordResult?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var previousSearch by remember { mutableStateOf(search) }
    var catalog by rememberSaveable { mutableStateOf(false) }
    val rootGrid = rememberLazyGridState()
    val grid = if (place == null) rootGrid else rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    if (catalog) {
        StrainCatalog(engine, labels, site, showPlants = { id ->
            catalog = false
            showPlants(id)
        }) { catalog = false; refresh++ }
        return
    }
    val clock = scheduleClock()
    val query = RecordRequest.Plants(site, page, search.trim(), filter, sort,
        groupByLocation = gallery, gallery = gallery, location = place?.location, includeCovers = true, strainId = strainFilter)
    var loaded by remember { mutableStateOf<RecordRequest.Plants?>(null) }
    val response = result.takeIf { loaded == query }
    val plants = response?.data.orEmpty().filterIsInstance<Plant>()
    var strainName by rememberSaveable(strainFilter) { mutableStateOf("") }
    val scopeKey = query.copy(page = 1, search = search)
    var selection by remember(scopeKey, refresh) { mutableStateOf<PlantBatchSelection?>(null) }
    val selecting = selection != null
    var batch by remember(query, refresh) { mutableStateOf<String?>(null) }
    fun clearSelection() {
        batch = null
        selection = null
    }
    fun leave() {
        focus.clearFocus()
        if (place == null) back() else place = null
    }
    BackHandler(enabled = place != null && !selecting, onBack = ::leave)
    BackHandler(enabled = selecting) { clearSelection() }
    val selected = selection?.plants.orEmpty()
    batch?.let { kind ->
        val close = { batch = null }
        val complete = { clearSelection(); refresh += 1 }
        if (kind in localCareActions) {
            WorkspaceBatch(engine, labels, kind, site, selected.keys.toList(), close, complete)
            return
        }
        PlantBatchEditor(engine, labels, site, title, selected.values.toList(), response?.stageOptions.orEmpty(), kind, close, complete)
    }
    LaunchedEffect(query, refresh, clock.toEpochSecond() / 60) {
        if (batch != null) return@LaunchedEffect
        if (previousSearch != query.search) {
            delay(220)
            previousSearch = query.search
        }
        val job = currentCoroutineContext()
        val rows = withContext(Dispatchers.IO) { engine.execute(query, cancelled = { !job.isActive }) }
        if (batch != null) return@LaunchedEffect
        if (rows.error == null && rows.data.isEmpty() && page > 1) {
            page--
        } else {
            val visible = rows.data.filterIsInstance<Plant>()
            if (strainFilter != null) {
                visible.firstOrNull()?.let { strainName = it.strain }
                if (strainName.isEmpty() && rows.error == null) {
                    val strain = withContext(Dispatchers.IO) {
                        engine.execute(RecordRequest.GetStrain(strainFilter), cancelled = { !job.isActive })
                    }
                    strainName = (strain.data.singleOrNull() as? Strain)?.name.orEmpty()
                }
            }
            selection = selection?.refresh(visible)
            result = rows
            loaded = query
        }
    }

    fun goTo(number: Int) {
        page = number
        focus.clearFocus()
        scope.launch { grid.scrollToItem(0) }
    }
    fun reset() {
        search = ""
        filter = "all"
        sort = "recent"
        goTo(1)
    }
    if (creating) {
        PlantEditor(engine, labels, site, null, initialStrain = strainName, dismiss = { creating = false }) {
            creating = false
            if (strainFilter != null && it.strainId != strainFilter) back()
            place = null
            rootPage.intValue = 1
            reset()
            refresh++
        }
    }

    var strainId by rememberSaveable { mutableStateOf<String?>(null) }
    strainId?.let { id ->
        StrainDialog(engine, labels, id, dismiss = { strainId = null },
            showPlants = showPlants.takeUnless { id == strainFilter }) { strainId = null; refresh++ }
    }
    var showChannels by rememberSaveable { mutableStateOf(true) }
    LocalDashboardFrame(labels, site, workspace, strains = { catalog = true }, dashboard = {
        if (strainFilter != null) back() else {
            place = null
            scope.launch { rootGrid.scrollToItem(0) }
        }
    }, enabled = !selecting) { menu ->
        Column(Modifier.fillMaxSize()) {
            if (selecting) {
                PlantSelectionBar(labels, selected.values.toList(), plants.isNotEmpty() && plants.all { it.id in selected },
                    enabled = response?.status == 200,
                    togglePage = { enabled -> selection = selection?.set(plants, enabled) },
                    cancel = ::clearSelection, open = { batch = it })
                if (selection?.overLimit == true) {
                    Text(label("batchPlantLimit"), Modifier.padding(horizontal = 16.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    }, color = MaterialTheme.colorScheme.error)
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DashboardIconButton("chevronLeft", label(if (place == null) "back" else "plantGalleryBack"), onClick = ::leave)
                    if (menu != null) {
                        Image(painterResource(R.drawable.brand), null, Modifier.size(32.dp).clip(MaterialTheme.shapes.small))
                    } else WebIcon("leaf", tint = MaterialTheme.colorScheme.primary)
                    Text(label(if (menu == null) "connectedYourPlants" else "dashboard"),
                        Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    if (menu != null) DashboardIconButton("menu", label("connectedMenu"), onClick = menu)
                }
            }
            LazyVerticalGrid(
                dashboardCells(), state = grid, modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
                        if (!selecting) PlantSiteBar(title) {
                            DashboardIconButton(if (showChannels) "eye" else "eyeOff",
                                label(if (showChannels) "connectedHideChannels" else "connectedShowChannels")) {
                                showChannels = !showChannels
                            }
                            DashboardIconButton("calendar", label("agenda"), onClick = schedule)
                            DashboardIconButton("check", label("selectPlants"), enabled = plants.isNotEmpty()) {
                                focus.clearFocus()
                                selection = PlantBatchSelection()
                            }
                            DashboardIconButton("refresh", label("refresh")) { refresh++ }
                            DashboardIconButton("plus", label("addPlant")) { creating = true }
                        }
                        if (strainFilter != null) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WebIcon("strain", tint = MaterialTheme.colorScheme.primary)
                                Text(strainName, Modifier.weight(1f).semantics { heading() },
                                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                TextButton(onClick = back, enabled = !selecting) { Text(label("catalogAllPlants")) }
                            }
                        }
                        DashboardPlantMetrics(labels, result?.plantCounts, filter) { filter = it; goTo(1) }
                        place?.let { PlantLocationHeading(labels, it) }
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val wide = maxWidth >= 618.dp && LocalDensity.current.fontScale <= 1.3f
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                DashboardSearch(label("searchPlants"), search, label("clearFilters"),
                                    placeholder = label(if (wide) "searchPlants" else "connectedOpenFilters"),
                                    reset = if (search.isNotEmpty() || sort != "recent" || filter != "all") ::reset else null) {
                                    if (it.length <= 240) { search = it; page = 1 }
                                }
                                if (place == null) FilledTonalIconToggleButton(grouped, enabled = !selecting,
                                    modifier = Modifier.semantics { contentDescription = label("groupByLocation") },
                                    shape = MaterialTheme.shapes.medium, onCheckedChange = {
                                        grouped = it
                                        goTo(1)
                                    }) { WebIcon("location") }
                                val options = linkedMapOf("recent" to label("sortRecent"),
                                    "name" to label("sortName"), "due" to label("sortDue"))
                                CatalogSort(label("sortPlants"), options, sort, wide) { sort = it; goTo(1) }
                            }
                        }
                    }
                }
                if (response == null) {
                    item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                } else if (response.data.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        val empty = if (strainFilter == null && search.isBlank() && filter == "all") "emptyPlants" else "noMatches"
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Text(labels.optString(response.error ?: empty, label("storageUnavailable")), Modifier.padding(16.dp),
                                color = if (response.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        }
                    }
                } else {
                    val card: @Composable (Plant, Modifier) -> Unit = { row, modifier ->
                        val marked = row.id in selected
                        val colors = MaterialTheme.colorScheme
                        OutlinedCard(onClick = {
                            if (selecting) selection = selection?.set(listOf(row), !marked) else select(row)
                        }, modifier = modifier,
                            border = BorderStroke(1.dp, if (marked) colors.primary else colors.outlineVariant),
                            colors = CardDefaults.outlinedCardColors(
                                containerColor = if (marked) colors.primaryContainer else colors.surface,
                            ),
                        ) {
                            PlantCover(row.coverPath)
                            PlantSummary(row, labels, clock, siteName = title,
                                openSuggestions = if (selecting) null else openSuggestions,
                                openStrain = if (selecting) null else { { strainId = row.strainId } },
                                marked = if (selecting) marked else null, mark = { enabled ->
                                    selection = selection?.set(listOf(row), enabled)
                                })
                            if (!selecting) LocalPlantControls(engine, labels, row, showChannels, workspace) { refresh++ }
                        }
                    }
                    if (gallery) {
                        plants.galleryByPlace().forEach { (target, group) ->
                            item(key = target, span = { GridItemSpan(maxLineSpan) }) {
                                fun toggle() {
                                    collapsed = if (target in collapsed) collapsed - target else collapsed + target
                                }
                                PlantGallery(labels, target, group, card, expanded = selecting || target !in collapsed,
                                    toggle = if (selecting) null else ::toggle) {
                                    focus.clearFocus()
                                    place = target
                                }
                            }
                        }
                    } else {
                        items(plants, key = { it.id }) { row -> card(row, Modifier.fillMaxWidth()) }
                    }
                }
                if (page > 1 || response?.hasNext == true) item(span = { GridItemSpan(maxLineSpan) }) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        if (page > 1) TextButton({ goTo(page - 1) }) { Text(label("previous")) }
                        if (response?.hasNext == true) TextButton({ goTo(page + 1) }) { Text(label("next")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlantGallery(
    labels: JSONObject, place: PlantGalleryPlace, plants: List<Plant>, card: @Composable (Plant, Modifier) -> Unit,
    expanded: Boolean, toggle: (() -> Unit)?, open: () -> Unit,
) {
    val count = plants.first().locationTotal ?: plants.size.toLong()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PlantLocationHeading(labels, place, count, expanded, toggle)
        if (expanded) {
            DashboardGallery(plants.size + if (count > plants.size) 1 else 0,
                key = { plants.getOrNull(it)?.id ?: "more" }) { page ->
                val plant = plants.getOrNull(page)
                if (plant != null) card(plant, Modifier.fillMaxWidth())
                else Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                    FilledTonalButton(onClick = open, enabled = toggle != null) {
                        Text(labels.getString("plantGalleryAll") + " ($count)")
                        WebIcon("arrow")
                    }
                }
            }
        }
    }
}

@Composable
private fun PlantLocationHeading(
    labels: JSONObject, place: PlantGalleryPlace, count: Long? = null, expanded: Boolean = true, toggle: (() -> Unit)? = null,
) {
    val (room, zone) = place
    val title = if (room == null) labels.getString("siteLevel") else room + "  ›  " + (zone ?: labels.getString("noZone"))
    val icon = if (zone != null) "zone" else if (room != null) "home" else "building"
    if (count == null) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            WebIcon(icon, tint = MaterialTheme.colorScheme.primary)
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        }
    } else DashboardDisclosure(labels, title, icon, count.toString(), expanded, toggle)
}

@Composable
private fun PlantSiteBar(name: String, actions: @Composable RowScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val stack = maxWidth < 350.dp || (maxWidth < 500.dp && (name.length > 9 || scale > 1.15f))
        @Composable fun site(modifier: Modifier) {
            val colors = MaterialTheme.colorScheme
            Surface(modifier, shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, colors.primary.copy(alpha = .55f))) {
                Row(Modifier.heightIn(min = 44.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WebIcon("building")
                    Text(name, Modifier.semantics { heading() }, maxLines = if (stack) 2 else 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
        if (stack) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                site(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, content = actions)
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                site(Modifier.weight(1f))
                Spacer(Modifier.width(6.dp))
                actions()
            }
        }
    }
}

@Composable
private fun DashboardPlantMetrics(labels: JSONObject, counts: PlantCounts?, filter: String, choose: (String) -> Unit) {
    val number = rememberLocaleFormat { NumberFormat.getIntegerInstance(it) }
    fun metric(key: String, title: String, icon: String, count: Long?) =
        DashboardMetric(labels.getString(title), icon, count?.let { number.format(it) } ?: "–", filter == key) {
            choose(if (key == filter) "all" else key)
        }
    DashboardMetrics(listOf(
        metric("all", "filterAll", "layoutGrid", counts?.total), metric("active", "filterActive", "leaf", counts?.active),
        metric("planned", "planned", "clock", counts?.planned), metric("due", "filterDue", "bell", counts?.due),
        metric("maturation", "maturation", "hourglass", counts?.maturation),
        metric("archived", "archived", "archive", counts?.archived),
    ))
}

@Composable
internal fun PlantMenu(
    name: String, selected: String, values: Map<String, String>, enabled: Boolean = true, choose: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            { expanded = true }, enabled = enabled,
            modifier = Modifier.semantics { contentDescription = name; stateDescription = values.getValue(selected) },
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) { Text(values.getValue(selected) + "  ▾") }
        CatalogChoices(expanded, { expanded = false }, values, selected, choose)
    }
}

@Composable
internal fun PlantMetrics(labels: JSONObject, counts: PlantCounts) {
    MetricGrid(labels, listOf(
        Triple("all", "plants", counts.total), Triple("active", "filterActive", counts.active),
        Triple("planned", "planned", counts.planned), Triple("due", "locationDue", counts.due),
    ))
}

@Composable
internal fun StageDeadlineMetrics(labels: JSONObject, counts: DeadlineCounts) {
    MetricGrid(labels, listOf(
        Triple("due", "overdue", counts.overdue), Triple("upcoming", "connectedWeek", counts.upcoming),
    ))
}

@Composable
private fun MetricGrid(labels: JSONObject, metrics: List<Triple<String, String, Long>>) {
    val number = rememberLocaleFormat { NumberFormat.getIntegerInstance(it) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = when {
            width >= 500.dp -> 4
            width >= 240.dp -> 2
            else -> 1
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            metrics.chunked(columns).forEach { group ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.height(IntrinsicSize.Min)) {
                    group.forEach { (key, title, count) ->
                        val palette = MaterialTheme.colorScheme
                        val due = key == "due" && count > 0
                        val tint = if (due) palette.errorContainer else palette.surfaceContainer
                        Row(Modifier.weight(1f).fillMaxHeight().background(tint, MaterialTheme.shapes.small)
                            .padding(horizontal = 10.dp, vertical = 6.dp).semantics(mergeDescendants = true) {},
                            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(labels.getString(title), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                                color = if (due) palette.onErrorContainer else palette.onSurfaceVariant)
                            Text(number.format(count), style = MaterialTheme.typography.titleSmall,
                                color = if (due) palette.onErrorContainer else palette.primary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlantSummary(
    plant: Plant, labels: JSONObject, clock: ZonedDateTime, siteName: String,
    marked: Boolean? = null, mark: (Boolean) -> Unit = {}, detail: Boolean = false, showReminder: Boolean = true,
    openSuggestions: ((String) -> Unit)? = null, openPot: (() -> Unit)? = null, openStrain: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(DashboardLayout.gap), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (marked != null) {
                Checkbox(marked, mark, modifier = Modifier.semantics {
                    contentDescription = (plant.name ?: plant.strain) + " #" + plant.id.take(8)
                })
            }
            DashboardRecordName(plant.name ?: plant.strain, plant.id, Modifier.weight(1f), arrow = !detail && marked == null)
        }
        if (detail) {
            PlantRecordOverview(plant, labels, clock, showReminder, openPot, openStrain)
        } else StrainBadges(labels, plant.traits, plant.strain, openStrain)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            WebIcon("location", size = 14.dp, tint = colors.onSurfaceVariant)
            Text(listOfNotNull(siteName, plant.room, plant.zone).joinToString("  ›  "),
                style = type.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!detail) {
            DashboardStage(labels, clock, plant.stageName ?: labels.optString(plant.stage, plant.stage),
                plant.stageStartedAt?.takeUnless { plant.stage == "planned" }, plant.stageDueAt, plant.lastWatering,
                icon = stageIcon(plant.stage, plant.stageIcon))
        }
        if (plant.wateringHint.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                WebIcon("water", size = 15.dp, tint = colors.tertiary)
                WateringHint(labels, plant.wateringHint)
            }
        }
        if (!detail && showReminder) plant.nextDueAt?.let {
            if (plant.sameReminderAsStage && plant.stageDueAt != null) {
                plant.nextReminder?.let { title ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        WebIcon("bell", size = 15.dp, tint = colors.onSurfaceVariant)
                        Text(labels.getString("nextReminder") + " · " + title, style = type.bodySmall)
                    }
                }
                return@let
            }
            val overdue = labels.overdueLabel(it, clock)
            HorizontalDivider()
            Text((overdue ?: labels.getString("nextReminder")) + " · " +
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, appLocale).format(Date(it)),
                style = type.labelMedium, color = colors.dueAccent(it, clock) ?: colors.primary)
            Column {
                plant.nextReminder?.let { label -> Text(label, style = type.bodyMedium) }
                Text(labels.reminderSource(plant.nextReminderStage, plant.nextReminderStageName), style = type.labelMedium,
                    color = colors.onSurfaceVariant)
            }
        }
        plant.readingSuggestion?.let { suggestion ->
            ReadingHint(labels, suggestion, openSuggestions?.let { open -> { open(plant.id) } })
        }
    }
}

@Composable
internal fun WateringHint(labels: JSONObject, key: String?) {
    if (!key.isNullOrBlank()) {
        Text(labels.getString(key), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun ReadingHint(labels: JSONObject, suggestion: ReadingSuggestion, open: (() -> Unit)?) {
    val type = MaterialTheme.typography
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, appLocale).format(Date(suggestion.measuredAt))
    Surface(
        onClick = { open?.invoke() }, enabled = open != null,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Button },
        color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.small,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(labels.getString(suggestion.action), style = type.labelLarge)
                Text(suggestion.value + " · " + labels.getString(suggestion.direction) + " " + suggestion.threshold,
                    style = type.bodySmall)
                Text(time + " · " + suggestion.channel, style = type.labelSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            if (open != null) Text("›", Modifier.clearAndSetSemantics {}, style = type.titleLarge)
        }
    }
}

@Composable
internal fun PlantEditor(
    engine: AndroidSites, labels: JSONObject, site: String, plant: Plant?, initialStrain: String = "",
    dismiss: () -> Unit, onSaved: (Plant) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var strain by rememberSaveable { mutableStateOf(plant?.strain ?: initialStrain) }
    var name by rememberSaveable { mutableStateOf(plant?.name.orEmpty()) }
    var room by rememberSaveable { mutableStateOf(plant?.room.orEmpty()) }
    var zone by rememberSaveable { mutableStateOf(plant?.zone.orEmpty()) }
    var quantity by rememberSaveable { mutableStateOf("1") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val count = quantity.toIntOrNull()
    val badZone = zone.isNotBlank() && room.isBlank()
    fun label(key: String) = labels.getString(key)

    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(label(if (plant == null) "addPlant" else "editPlant")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (plant == null) {
                    StrainInput(engine, labels, strain, !busy) { strain = it }
                } else Text(plant.strain, color = MaterialTheme.colorScheme.primary)
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(),
                    singleLine = true, enabled = !busy, label = { Text(label("plantName")) })
                if (plant == null) {
                    OutlinedTextField(quantity, { quantity = it }, Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true, enabled = !busy, label = { Text(label("batchQuantity")) },
                        isError = count !in 1..50)
                    if (count !in 1..50) Text(label("invalidBatch"), color = MaterialTheme.colorScheme.error)
                }
                Text(label("plantLocation"), style = MaterialTheme.typography.titleSmall)
                PlantLocationFields(labels, room, zone, !busy, { room = it }, { zone = it })
                error?.let { Text(labels.optString(it, label("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(enabled = !busy && !badZone && strain.isNotBlank() && count in 1..50, onClick = {
                if (!busy) {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val request = if (plant == null) RecordRequest.CreatePlant(site, strain, name, room, zone, checkNotNull(count))
                                else RecordRequest.UpdatePlant(plant.id, name, room, zone)
                            val job = currentCoroutineContext()
                            val result = withContext(Dispatchers.IO) { engine.execute(request, cancelled = { !job.isActive }) }
                            error = result.error
                            if (result.error == null) onSaved(result.data.first() as Plant)
                        } finally {
                            busy = false
                        }
                    }
                }
            }) { Text(label(if (busy) "busy" else "save")) }
        },
        dismissButton = { TextButton(dismiss, enabled = !busy) { Text(label("cancel")) } },
    )
}

@Composable
private fun StrainInput(engine: AndroidSites, labels: JSONObject, value: String, enabled: Boolean, change: (String) -> Unit) {
    var suggestions by remember(value) { mutableStateOf(emptyList<StockChoice>()) }
    LaunchedEffect(value, enabled) {
        if (!enabled) return@LaunchedEffect
        if (value.isNotBlank()) delay(220)
        val job = currentCoroutineContext()
        val result = withContext(Dispatchers.IO) {
            engine.execute(RecordRequest.Strains(search = value.trim()), cancelled = { !job.isActive })
        }
        val matches = result.data.filterIsInstance<Strain>()
        if (matches.none { it.name.equals(value.trim(), ignoreCase = true) }) {
            suggestions = matches.map { StockChoice(it.name, it.name) }
        }
    }
    OutlinedTextField(value, change, Modifier.fillMaxWidth(),
        singleLine = true, enabled = enabled, label = { Text(labels.getString("strain")) })
    if (suggestions.isNotEmpty()) {
        ChoicePicker(labels.getString("strains"), suggestions, null, enabled, change)
    }
}
