package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.RecordRequest
import app.canabicultarr.engine.RecordResult
import app.canabicultarr.engine.WorkspacePanel
import app.canabicultarr.engine.WorkspaceRow
import java.time.ZonedDateTime
import org.json.JSONObject

/** All nested reads go through the same account, offline cache and access checks as full pages. */
internal class ConnectedPages(
    val labels: JSONObject,
    val clock: ZonedDateTime,
    val open: (WorkspaceRoute) -> Unit,
    val read: suspend (RecordRequest.Workspace) -> RecordResult,
) {
    fun label(key: String) = labels.optString(key, key)
    fun go(row: WorkspaceRow) = open(WorkspaceRoute(row.screen, row.id))
}

private fun WorkspacePanel.link(screen: String) = rows.firstOrNull { it.screen == screen }

private fun WorkspacePanel.children(prefix: String) =
    rows.filter { it.screen == "serverDashboardGroup" && it.id.startsWith(prefix) }.distinctBy { it.id }

@Composable
internal fun ConnectedDashboard(pages: ConnectedPages, panel: WorkspacePanel, home: WorkspacePanel?) {
    val sites = panel.children("site:")
    var selected by rememberSaveable { mutableStateOf("") }
    var showChannels by rememberSaveable { mutableStateOf(true) }
    var choosing by remember { mutableStateOf(false) }
    val site = sites.firstOrNull { it.id == selected } ?: sites.firstOrNull()
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            WebIcon("leaf", tint = colors.primary)
            Text(pages.label("connectedYourPlants"), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            DashboardOptions(pages, panel.rows.filter { it.screen.isNotEmpty() && it.screen != "serverDashboardGroup" })
        }
        if (site == null) {
            if (panel.rows.isNotEmpty()) OutlinedCard(Modifier.fillMaxWidth()) {
                Text(pages.label("serverEmpty"), Modifier.padding(16.dp))
            }
            return@Column
        }
        key(site.id) {
            GroupReader(pages, site, isSite = true, header = { group ->
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f).widthIn(min = 164.dp)) {
                        OutlinedButton(onClick = { choosing = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .semantics { contentDescription = pages.label("connectedSitePicker") },
                            shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 12.dp)) {
                            WebIcon("building")
                            Text(site.name, Modifier.weight(1f).padding(horizontal = 8.dp),
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            WebIcon(if (choosing) "chevron" else "chevronRight")
                        }
                        DropdownMenu(choosing, onDismissRequest = { choosing = false }) {
                            sites.forEach { option ->
                                DropdownMenuItem(text = { Text(option.name) },
                                    leadingIcon = { WebIcon(if (site.id == option.id) "check" else "building") },
                                    onClick = { selected = option.id; choosing = false })
                            }
                        }
                    }
                    if (group != null) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        DashboardIconButton(if (showChannels) "eye" else "eyeOff",
                            pages.label(if (showChannels) "connectedHideChannels" else "connectedShowChannels")) {
                            showChannels = !showChannels
                        }
                        group.link("serverPlanningWeek")?.let {
                            DashboardIconButton("calendar", pages.label("agenda")) { pages.go(it) }
                        }
                        group.link("serverPlants")?.let { batch ->
                            DashboardIconButton("check", pages.label(batch.label)) { pages.go(batch) }
                            // The user may manage descendants without access to the site itself.
                            if (batch.id == site.id && group.link("serverLocation")?.id == site.id) {
                                DashboardIconButton("plus", pages.label("serverPlantBatch")) {
                                    pages.open(WorkspaceRoute("serverChooseStrain", batch.id))
                                }
                            }
                        }
                    }
                }
            }) { group, children ->
                DashboardSummary(pages, group, home?.link("serverStrains"))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    group.link("serverPlantList")?.let { list ->
                        OutlinedButton(onClick = { pages.go(list) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 12.dp)) {
                            WebIcon("search")
                            Text(pages.label("connectedOpenFilters"), Modifier.weight(1f).padding(horizontal = 8.dp))
                            WebIcon("chevronRight")
                        }
                    }
                    DashboardOptions(pages, group.options(site = true))
                }
                GroupBody(pages, group, children, showChannels)
            }
        }
    }
}

@Composable
private fun DashboardSummary(pages: ConnectedPages, group: WorkspacePanel, strains: WorkspaceRow?) {
    val tiles = group.rows.mapNotNull { row ->
        if (row.label == "serverStrains") {
            DashboardMetric(pages.label("strains"), "strain", row.name,
                onClick = strains?.let { { pages.go(it) } })
        } else if (row.screen == "serverDashboardPlants" && row.label != "serverViewAll") {
            val (key, icon) = when (row.label) {
                "serverDashboardPlanned" -> "planned" to "clock"
                "serverDashboardDue" -> "connectedNeedsAction" to "bell"
                else -> row.label to "leaf"
            }
            DashboardMetric(pages.label(key), icon, row.name, row.badge == "serverCurrentFilter") { pages.go(row) }
        } else null
    }
    if (tiles.isNotEmpty()) DashboardMetrics(tiles)
}

private fun WorkspacePanel.options(site: Boolean) = rows.filter { row ->
    when (row.screen) {
        "", "serverPlant", "serverChannel", "serverDashboardGroup" -> false
        "serverDashboardPlants" -> !site && row.label != "serverViewAll"
        "serverPlantList", "serverPlanningWeek", "serverPlants" -> !site
        else -> true
    }
}

@Composable
internal fun DashboardOptions(
    pages: ConnectedPages, options: List<WorkspaceRow>, icon: String = "more", title: String = pages.label("connectedMore"),
) {
    if (options.isEmpty()) return
    var show by remember { mutableStateOf(false) }
    Box {
        DashboardIconButton(icon, title) { show = true }
        DropdownMenu(show, onDismissRequest = { show = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = {
                    Text(listOf(pages.label(option.label), option.name).filter { it.isNotBlank() }.joinToString(" · "))
                }, onClick = { show = false; pages.go(option) })
            }
        }
    }
}

// Keep the first page (metrics, links, direct plants) when appending rooms or zones.
// Only the expected child level may be expanded, even if a server sends a circular link.
@Composable
private fun GroupReader(
    pages: ConnectedPages, place: WorkspaceRow, isSite: Boolean = false, expanded: Boolean = true,
    header: @Composable (WorkspacePanel?) -> Unit,
    content: @Composable (WorkspacePanel, List<WorkspaceRow>) -> Unit,
) {
    var first by remember { mutableStateOf<WorkspacePanel?>(null) }
    var children by remember { mutableStateOf(emptyList<WorkspaceRow>()) }
    var page by remember { mutableIntStateOf(1) }
    var loaded by remember { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    header(first)
    if (!expanded) return
    LaunchedEffect(place.id, page, retry) {
        if (page == loaded) return@LaunchedEffect
        error = null
        val response = pages.read(RecordRequest.Workspace(place.screen, place.id, page))
        val panel = response.panel
        if (response.status != 200 || panel == null) {
            error = response.error ?: "storageUnavailable"
            return@LaunchedEffect
        }
        if (page == 1) first = panel
        val next = when {
            isSite -> panel.children("room:")
            place.id.startsWith("room:") -> panel.children("zone:")
            else -> emptyList()
        }
        val added = next.filterNot { child -> children.any { it.id == child.id } }
        children += added
        more = response.hasNext && added.isNotEmpty()
        loaded = page
    }
    first?.let { content(it, children) }
    when {
        error != null -> ConnectedRetry(pages.labels, error.orEmpty()) { retry++ }
        loaded < page -> LinearProgressIndicator(Modifier.fillMaxWidth())
        more -> OutlinedButton(onClick = { page++ }) {
            WebIcon("plus")
            Text(pages.label("connectedMorePlaces"), Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
internal fun ConnectedRetry(labels: JSONObject, error: String, retry: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(labels.optString(error, labels.getString("storageUnavailable")), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = retry) { Text(labels.getString("retry")) }
    }
}

@Composable
private fun GroupBody(
    pages: ConnectedPages, panel: WorkspacePanel, children: List<WorkspaceRow>, showChannels: Boolean,
) {
    panel.rows.firstOrNull { it.screen.isEmpty() && it.warning }?.let {
        Text(pages.label(it.label), color = MaterialTheme.colorScheme.error)
    }
    val channels = panel.rows.filter { it.screen == "serverChannel" }
    if (showChannels && channels.isNotEmpty()) {
        var expanded by rememberSaveable { mutableStateOf(true) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            panel.link("serverLocationChannels")?.let {
                DashboardIconButton("settings", pages.label(it.label)) { pages.go(it) }
            }
            DashboardDisclosure(pages.labels, pages.label("channels"), "sensor", channels.size.toString(), expanded) {
                expanded = !expanded
            }
        }
        if (expanded) ChannelStrip(pages, channels)
    }
    children.forEachIndexed { index, place ->
        key(place.id) {
            var expanded by rememberSaveable { mutableStateOf(index == 0) }
            GroupReader(pages, place, expanded = expanded, header = { child ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        DashboardDisclosure(pages.labels, place.name, if (place.id.startsWith("room:")) "home" else "zone",
                            null, expanded) { expanded = !expanded }
                    }
                    if (expanded && child != null) DashboardOptions(pages, child.options(site = false))
                }
            }) { child, next -> GroupBody(pages, child, next, showChannels) }
        }
    }
    val plants = panel.rows.filter { it.screen == "serverPlant" }
    if (plants.isNotEmpty()) {
        if (children.isNotEmpty()) panel.rows.firstOrNull { it.label.startsWith("serverDashboardDirect") }?.let {
            Text(pages.label(it.label), style = MaterialTheme.typography.titleSmall)
        }
        val more = panel.rows.firstOrNull { it.screen == "serverDashboardPlants" && it.label == "serverViewAll" }
        ConnectedPlantGallery(pages, plants, more) { ConnectedRecordCard(pages, it, panel, showChannels = showChannels) }
    } else if (children.isEmpty() && channels.isEmpty()) {
        OutlinedCard(Modifier.fillMaxWidth()) {
            Text(pages.label("connectedEmptyGroup"), Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun ChannelStrip(pages: ConnectedPages, channels: List<WorkspaceRow>) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(DashboardLayout.gap)) {
        items(channels.size) { i ->
            Box(Modifier.width(188.dp)) {
                ConnectedChannelTile(channels[i], pages.labels) { pages.go(channels[i]) }
            }
        }
    }
}

@Composable
private fun ConnectedPlantGallery(
    pages: ConnectedPages, plants: List<WorkspaceRow>, more: WorkspaceRow?, card: @Composable (WorkspaceRow) -> Unit,
) {
    DashboardGallery(plants.size + if (more == null) 0 else 1, { i -> plants.getOrNull(i)?.id ?: "more" }) { index ->
        val plant = plants.getOrNull(index)
        if (plant != null) card(plant)
        else if (more != null) OutlinedButton(onClick = { pages.go(more) }) {
            Text(pages.label(more.label))
            WebIcon("arrow")
        }
    }
}

// A shared desktop sends a flat, ordered list. Keep section links and pagination in that order.
internal fun LazyGridScope.dashboardRows(
    pages: ConnectedPages, panel: WorkspacePanel, entry: @Composable (WorkspaceRow) -> Unit,
) {
    var offset = 0
    while (offset < panel.rows.size) {
        val row = panel.rows[offset++]
        if (row.screen !in setOf("guestPlant", "serverPlant", "serverChannel")) {
            item(span = { GridItemSpan(maxLineSpan) }) { entry(row) }
            continue
        }
        val start = offset - 1
        while (panel.rows.getOrNull(offset)?.screen == row.screen) offset++
        val group = panel.rows.subList(start, offset)
        val more = panel.rows.getOrNull(offset)?.takeIf { it.screen == "guestLocationPlants" || it.label == "serverViewAll" }
        if (more != null) offset++
        item(span = { GridItemSpan(maxLineSpan) }) {
            if (row.screen == "serverChannel") ChannelStrip(pages, group)
            else ConnectedPlantGallery(pages, group, more) { plant -> ConnectedRecordCard(pages, plant, panel) }
        }
    }
}
