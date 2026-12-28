package app.canabicultarr.prototype

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import org.json.JSONObject

internal data class PlantDirectoryLink(val entry: DirectoryEntry, val location: Boolean) {
    val strainId: String? get() = entry.id.takeUnless { location }
    val locationId: String? get() = entry.id.takeIf { location }

    fun hasPlants(plants: List<PhotoTarget>?, excluding: String? = null) = plants.orEmpty().any { plant ->
        plant.id != excluding && (if (location) plant.locationId else plant.strainId) == entry.id
    }

    fun refreshed(media: ConnectedMedia): PlantDirectoryLink? {
        val entries = if (location) media.locations else media.strains
        val current = entries.firstOrNull { it.id == entry.id } ?: return null
        return if (hasPlants(media.plants)) copy(entry = current) else null
    }
}

internal fun PhotoTarget.directoryLinks(media: ConnectedMedia): List<PlantDirectoryLink> = buildList {
    if (strainId != null) {
        media.strains.firstOrNull { it.id == strainId }?.let { add(PlantDirectoryLink(it, location = false)) }
    }
    if (locationId != null) {
        media.locations.firstOrNull { it.id == locationId }?.let { add(PlantDirectoryLink(it, location = true)) }
    }
}

@Composable
internal fun ConnectedPlantPicker(
    plants: List<PhotoTarget>, current: PhotoTarget?, labels: JSONObject, date: DateTimeFormatter,
    ready: Boolean, link: PlantDirectoryLink?, clearLink: () -> Unit, select: (String) -> Unit,
) {
    var changing by remember(current?.id) { mutableStateOf(false) }
    val browsing = changing || link != null
    val browser = remember(link?.strainId, link?.locationId) { BrowserState("searchPlants", plants = true) }
    val focus = LocalFocusManager.current
    fun label(key: String) = labels.getString(key)
    fun close() {
        focus.clearFocus()
        changing = false
        clearLink()
    }
    fun showAll() {
        focus.clearFocus()
        changing = current != null
        clearLink()
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label("plants"), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        if (current != null) {
            OutlinedButton(onClick = { if (browsing) close() else changing = true }, enabled = ready) {
                Text(label(if (browsing) "cancel" else "changePlant"))
            }
        }
    }
    if (current != null && current.facts.isEmpty()) Text(current.label, style = MaterialTheme.typography.titleSmall)
    if (current != null && !browsing) return
    BackHandler(enabled = browsing && ready, onBack = ::close)

    if (link != null) {
        val entry = link.entry
        val kind = if (link.location) {
            entry.facts.firstOrNull { it.label == "catalogKind" }?.terms?.firstOrNull() ?: "plantLocation"
        } else "strain"
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label(kind) + " · " + entry.reference, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                Text(entry.name, style = MaterialTheme.typography.titleSmall)
            }
            TextButton(onClick = ::showAll, enabled = ready) { Text(label("catalogAllPlants")) }
        }
    }

    val window = browser.calendar
    val clock = if (window != null) scheduleClock() else null
    val result = remember(plants, link, browser.search, browser.filter, browser.sort, browser.page, window, clock?.zone) {
        connectedPlantPage(plants, browser.search, browser.filter, browser.sort, browser.page,
            dayStarts = if (window != null && clock != null) window.dayStarts(clock.zone) else emptyList(),
            selectedDay = window?.selectedDayIndex, strainId = link?.strainId, locationId = link?.locationId)
    }
    LaunchedEffect(result.hasCalendar) {
        if (!result.hasCalendar && window != null) browser.showPeriod(null)
    }
    val counts = result.counts
    val filters = linkedMapOf(
        "all" to label("filterAll") + " · " + counts.total,
        "active" to label("filterActive") + " · " + counts.active,
        "planned" to label("planned") + " · " + counts.planned,
        "maturation" to label("maturation") + " · " + counts.maturation,
        "due" to label("filterStageDue") + " · " + counts.due,
    )
    val picker = remember { BringIntoViewRequester() }
    LaunchedEffect(link) { if (link != null) picker.bringIntoView() }
    BrowserResults(browser, filters, result.total, result.page, result.pages, labels, ready,
        modifier = Modifier.bringIntoViewRequester(picker), scheduleCounts = result.scheduleCounts, onReset = ::showAll,
        calendar = {
            if (result.hasCalendar && browser.filter != "watering") {
                FilterChip(selected = window != null, enabled = ready, onClick = {
                    focus.clearFocus()
                    browser.showPeriod(if (window == null) AgendaWindow(LocalDate.now()) else null)
                }, label = { Text(label("connectedCalendar")) },
                    trailingIcon = { Text(if (window == null) "›" else "⌄", Modifier.clearAndSetSemantics {}) })
                if (window != null && clock != null) {
                    Text(label("connectedCalendarHint"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column {
                        AgendaCalendar(labels, window, clock.toLocalDate(), result.dayCounts, ready,
                            deadlinesOnly = true, change = browser::showPeriod)
                    }
                }
            }
        },
    ) {
        items(result.items, key = { it.id }) { plant ->
            ConnectedPlantItem(plant, current?.id == plant.id, labels, date, ready) {
                close()
                select(plant.id)
            }
        }
    }
}

@Composable
internal fun ConnectedDirectoryPicker(
    title: String, entries: List<DirectoryEntry>, current: DirectoryEntry?, labels: JSONObject,
    ready: Boolean, locations: Boolean, select: (String) -> Unit,
) {
    val browser = remember { BrowserState(if (locations) "catalogSearchLocation" else "catalogSearchStrain") }
    var expanded by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun close() {
        focus.clearFocus()
        expanded = false
    }

    OutlinedButton(
        enabled = ready, modifier = Modifier.fillMaxWidth(),
        onClick = { if (expanded) close() else expanded = true },
    ) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.width(8.dp))
        Text(current?.name ?: entries.size.toString(), Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(if (expanded) labels.getString("cancel") else "›")
    }
    if (!expanded) return
    BackHandler(enabled = ready, onBack = ::close)
    val result = remember(entries, browser.search, browser.filter, browser.sort, browser.page) {
        connectedDirectoryPage(entries, locations, browser.search, browser.filter, browser.sort == "count", browser.page)
    }
    val filters = result.counts.mapValues { (key, count) ->
        labels.getString(if (locations && key == "filterAll") "catalogAllLocations" else key) + " · " + count
    }
    val countLabel = labels.getString(if (locations) "catalogDirectPlants" else "catalogPlants")
    BrowserResults(browser, filters, result.total, result.page, result.pages, labels, ready) {
        items(result.items, key = { it.id }) { entry ->
            BrowserItem(entry.name, entry.id == current?.id, ready, onClick = {
                close()
                select(entry.id)
            }) {
                val terms = entry.facts.firstOrNull { it.label == "catalogKind" || it.label == "plantTraits" }?.terms
                if (!terms.isNullOrEmpty()) Text(terms.joinToString(" · ", transform = labels::getString))
                Text(entry.reference + " · " + countLabel + " · " + entry.plantCount)
            }
        }
    }
}

private class BrowserState(val searchKey: String, val plants: Boolean = false) {
    val all = if (plants) "all" else "filterAll"
    var search by mutableStateOf("")
    var filter by mutableStateOf(all)
    var sort by mutableStateOf("name")
    var page by mutableIntStateOf(1)
    var calendar by mutableStateOf<AgendaWindow?>(null)
        private set

    fun showPeriod(window: AgendaWindow?) {
        calendar = window
        page = 1
    }

    fun chooseFilter(value: String) {
        filter = value
        if (value == "watering") calendar = null
        if (value == "due" || value == "week" || value == "later") sort = "due"
        page = 1
    }
}

private val deadlineLabels = linkedMapOf(
    "due" to "filterStageDue", "week" to "connectedWeek",
    "later" to "connectedLater", "watering" to "connectedWatering",
)

@Composable
private fun DeadlineFilters(
    browser: BrowserState, labels: JSONObject, counts: Map<String, Int>, ready: Boolean,
) {
    val focus = LocalFocusManager.current
    Column {
        Text(labels.getString("connectedDeadlines"), Modifier.semantics { heading() },
            style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            deadlineLabels.forEach { (value, key) ->
                val selected = browser.filter == value
                FilterChip(
                    selected = selected, enabled = ready,
                    onClick = {
                        focus.clearFocus()
                        browser.chooseFilter(if (selected) browser.all else value)
                    },
                    label = { Text(labels.getString(key) + " · " + (counts[key] ?: 0)) },
                )
            }
        }
        if ((counts["connectedWatering"] ?: 0) > 0) {
            Text(labels.getString("connectedWateringHint"), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BrowserResults(
    browser: BrowserState, filters: Map<String, String>, total: Int, page: Int, pages: Int,
    labels: JSONObject, ready: Boolean, modifier: Modifier = Modifier,
    scheduleCounts: Map<String, Int> = emptyMap(), onReset: () -> Unit = {},
    calendar: @Composable () -> Unit = {}, rows: LazyListScope.() -> Unit,
) {
    val focus = LocalFocusManager.current
    fun label(key: String) = labels.getString(key)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            browser.search, { if (it.length <= 240) { browser.search = it; browser.page = 1 } }, Modifier.fillMaxWidth(),
            label = { Text(label(browser.searchKey), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true, enabled = ready, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        )
        if (scheduleCounts.isNotEmpty()) DeadlineFilters(browser, labels, scheduleCounts, ready)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val choices = if (browser.filter in filters) filters else {
                val key = deadlineLabels.getValue(browser.filter)
                filters + (browser.filter to (label(key) + " · " + (scheduleCounts[key] ?: 0)))
            }
            PlantMenu(label(if (browser.plants) "filterPlants" else "catalogFilter"), browser.filter, choices, ready,
                browser::chooseFilter)
            PlantMenu(label(if (browser.plants) "sortPlants" else "catalogSort"), browser.sort, linkedMapOf(
                "name" to label("sortName"),
                if (browser.plants) "due" to label("stageDue") else "count" to label("catalogMostPlants"),
            ), ready) { browser.sort = it; browser.page = 1 }
            if (browser.search.isNotEmpty() || browser.sort != "name" || browser.filter != browser.all ||
                page > 1 || browser.calendar != null) {
                TextButton(onClick = {
                    focus.clearFocus()
                    browser.search = ""
                    browser.filter = browser.all
                    browser.sort = "name"
                    browser.showPeriod(null)
                    onReset()
                }, enabled = ready) { Text(label("clearFilters")) }
            }
        }
        calendar()
        if (total == 0) {
            Text(label(if (browser.plants) "noMatches" else "catalogNoMatches"))
            return@Column
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label("connectedMatches").replace("{count}", total.toString())
                .replace("{page}", page.toString()).replace("{pages}", pages.toString()),
                Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelMedium)
            if (pages > 1) {
                Row {
                    TextButton({ browser.page = page - 1 }, enabled = ready && page > 1) { Text(label("previous")) }
                    TextButton({ browser.page = page + 1 }, enabled = ready && page < pages) { Text(label("next")) }
                }
            }
        }
        key(browser, browser.search, browser.filter, browser.sort, browser.calendar, page) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 288.dp), content = rows)
        }
    }
}

private fun PlantFact.labelText(labels: JSONObject) =
    (listOfNotNull(value) + terms.map(labels::getString)).joinToString(" · ")

@Composable
private fun ConnectedPlantItem(
    plant: PhotoTarget, selected: Boolean, labels: JSONObject, date: DateTimeFormatter,
    ready: Boolean, onClick: () -> Unit,
) {
    fun fact(key: String) = plant.facts.firstOrNull { it.label == key }
    val colors = MaterialTheme.colorScheme
    val name = fact("photoTarget")?.value ?: plant.label
    val details = listOfNotNull(fact("strain")?.value, fact("currentStage")?.labelText(labels))
    val location = fact("plantLocation")?.value
    BrowserItem(name, selected, ready, onClick) {
        if (details.isNotEmpty()) Text(details.joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (location != null) Text(location, maxLines = 2, overflow = TextOverflow.Ellipsis)
        fact("nextStageAction")?.let { action ->
            Text(labels.getString(action.label) + " · " + action.labelText(labels),
                style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        plant.stageDueAt?.let { due ->
            val title = labels.getString(plant.scheduleGroup ?: "stageDue")
            Text(title + " · " + date.format(Instant.ofEpochMilli(due)),
                color = if (plant.isStageDue) colors.error else colors.onSurfaceVariant)
        }
        PlantAccess(plant, labels, compact = true)
    }
}

@Composable
internal fun PlantAccess(plant: PhotoTarget, labels: JSONObject, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val keys = plant.accessLabels
    val actions = keys.joinToString(" · ", transform = labels::getString)
    val readOnly = "plantReadOnly" in keys
    val prefix = if (compact || readOnly) "" else labels.getString("plantAllowedActions") + " · "
    Column {
        if (plant.wateringDue) {
            val plan = if (compact) plant.facts.firstOrNull { it.label == "plannedWatering" }?.labelText(labels) else null
            Text(listOfNotNull(labels.getString("connectedWatering"), plan).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium, color = colors.error)
            if (!compact) Text(labels.getString("connectedWateringHint"),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Text(prefix + actions, style = MaterialTheme.typography.labelMedium,
            color = if (readOnly) colors.onSurfaceVariant else colors.primary)
        if (plant.pendingCount > 0) {
            val status = buildString {
                append(labels.getString("pending")).append(" · ").append(plant.pendingCount)
                if (plant.pausedCount > 0) append(" (").append(labels.getString("pendingPaused"))
                    .append(" · ").append(plant.pausedCount).append(")")
            }
            Text(status,
                style = MaterialTheme.typography.labelMedium,
                color = if (plant.pausedCount > 0) colors.error else colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun BrowserItem(
    name: String, selected: Boolean, ready: Boolean, onClick: () -> Unit, details: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Column(content = details) },
        trailingContent = { Text(if (selected) "✓" else "›") },
        colors = ListItemDefaults.colors(containerColor = if (selected) colors.primaryContainer else colors.surfaceContainerLow),
        modifier = Modifier.selectable(selected, enabled = ready, role = Role.Button, onClick = onClick),
    )
    HorizontalDivider()
}
