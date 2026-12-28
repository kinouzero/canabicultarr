package app.canabicultarr.prototype

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject

internal fun galleryDestination(screen: String) = when (screen) {
    "serverPlantList", "serverDashboardPlants", "serverCuttings" -> "serverPlant"
    "serverStrains" -> "serverStrain"
    "serverLocations", "serverRooms", "serverZones" -> "serverLocation"
    else -> null
}

@Composable
internal fun ConnectedHeading(
    pages: ConnectedPages, header: WorkspacePanel?, dashboard: Boolean, back: () -> Unit, menu: (() -> Unit)?,
    controls: @Composable RowScope.() -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DashboardIconButton("chevronLeft", pages.label("back"), onClick = back)
        if (dashboard) {
            Image(painterResource(R.drawable.brand), null, Modifier.size(32.dp).clip(MaterialTheme.shapes.small))
        }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            val title = if (dashboard) stringResource(R.string.app_name) else header?.let { pages.label(it.title) }.orEmpty()
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val subtitle = if (dashboard) pages.label("dashboard") else header?.subject.orEmpty()
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        controls()
        if (menu != null) DashboardIconButton("menu", pages.label("connectedMenu"), onClick = menu)
    }
}

@Composable
internal fun ConnectedCollectionBar(
    pages: ConnectedPages, search: String?, change: (String) -> Unit, links: List<WorkspaceRow>,
    plantMenu: WorkspacePanel?, compact: Boolean?, toggle: () -> Unit, loading: Boolean, refresh: () -> Unit,
) {
    val prepare = links.firstOrNull { it.screen == "serverOfflinePrepare" }
    val batch = links.firstOrNull { it.screen == "serverStrainBatch" }
    val options = plantMenu?.rows.orEmpty().filter { it.screen !in setOf("", "serverPlantList", "serverChooseStrain") }
    val create = links.firstOrNull { it.screen.startsWith("serverAdd") }
        ?: plantMenu?.rows?.firstOrNull { it.screen == "serverChooseStrain" }
    @Composable fun RowScope.field() {
        if (search == null) return
        DashboardSearch(pages.label(if (compact == null) "connectedSites" else "searchWorkspace"), search,
            pages.label("clearFilters"), if (search.isEmpty()) null else { { change("") } }, change = change)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val buttons = 2 + listOfNotNull(prepare, create, batch).size + if (options.isEmpty()) 0 else 1
        val stack = search != null && compact != null && maxWidth < (200 + 52 * buttons).dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (stack) Row(Modifier.fillMaxWidth()) { field() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically) {
                if (!stack) field()
                if (compact != null) {
                    if (prepare != null) DashboardIconButton("download", pages.label(prepare.label), !loading) { pages.go(prepare) }
                    if (batch != null) DashboardIconButton("check", pages.label(batch.label), !loading) { pages.go(batch) }
                    DashboardOptions(pages, options, "check", pages.label("serverDashboardBatch"))
                    DashboardIconButton("refresh", pages.label("refresh"), !loading, refresh)
                    DashboardIconButton(if (compact) "layoutGrid" else "table",
                        pages.label(if (compact) "connectedCards" else "connectedList"), onClick = toggle)
                    if (create != null) DashboardIconButton("plus", pages.label(create.label), !loading) { pages.go(create) }
                }
            }
        }
    }
}

private fun CardLink.route() = WorkspaceRoute(screen, id)

@Composable
internal fun ConnectedRecordCard(
    pages: ConnectedPages, row: WorkspaceRow, panel: WorkspacePanel, compact: Boolean = false, showChannels: Boolean = true,
) {
    val labels = pages.labels
    val id = row.id.substringAfter(':')
    val card = row.card
    val name = row.name.removeSuffix(" · #" + id.take(8))
    OutlinedCard(onClick = { pages.go(row) }, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        if (!compact && row.screen != "guestPlant") ConnectedCover(row.thumbnail)
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (compact && row.thumbnail != null) {
                    Box(Modifier.width(68.dp).clip(MaterialTheme.shapes.small)) { ConnectedCover(row.thumbnail) }
                }
                DashboardRecordName(name, id, Modifier.weight(1f))
            }
            when (row.screen) {
                "serverLocation" -> LocationFacts(pages, row)
                "serverStrain" -> StrainFacts(pages, row)
                else -> {
                    if (card != null) {
                        val link = card.links.firstOrNull { it.screen == "serverStrain" }
                        StrainBadges(labels, card.traits.map { it.removePrefix("trait_") }, card.strain,
                            link?.let { { pages.open(it.route()) } })
                    }
                    val place = card?.location ?: row.detail
                    if (place.isNotBlank()) {
                        val link = card?.links?.firstOrNull { it.screen == "serverLocation" }
                        Row(Modifier.link(pages, link), horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            WebIcon("location", size = 14.dp)
                            Text(place, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    val stage = card?.stageName?.takeIf(String::isNotBlank) ?: panel.stageNames[row.badge] ?: pages.label(row.badge)
                    if (stage.isNotBlank()) {
                        val due = (card?.due ?: row.at).takeUnless { row.badge == "maturation" || row.badge == "archived" }
                        val planned = row.badge == "planned"
                        DashboardStage(labels, pages.clock, stage,
                            card?.since.takeUnless { planned }, due, card?.lastWatering,
                            card?.day.takeUnless { planned }, stageIcon(row.badge, panel.stageIcons[row.badge]))
                    }
                    if (card?.wateringDue == true) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            WebIcon("water", tint = MaterialTheme.colorScheme.error)
                            Text(pages.label("connectedWatering"), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            if (card != null) {
                RecordActions(pages, card.links)
                if (showChannels) card.links.firstOrNull { it.screen == "serverPlantChannels" }?.let {
                    DashboardPlantChannels(pages.labels, it.route(), pages.open, pages.read)
                }
            }
        }
    }
}

private fun Modifier.link(pages: ConnectedPages, link: CardLink?): Modifier =
    if (link == null) this else clickable(role = Role.Button, onClickLabel = pages.label(link.screen)) { pages.open(link.route()) }

@Composable
private fun RecordChip(icon: String, title: String, pages: ConnectedPages, link: CardLink? = null) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.secondaryContainer, contentColor = colors.onSecondaryContainer, shape = MaterialTheme.shapes.large) {
        Row(Modifier.link(pages, link).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            WebIcon(icon, size = 14.dp)
            Text(title, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun LocationFacts(pages: ConnectedPages, row: WorkspaceRow) {
    val icon = when (row.label) {
        "serverSite" -> "building"
        "serverRoom" -> "home"
        else -> "zone"
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        RecordChip(icon, pages.label(row.label), pages)
        if (row.detail.isNotBlank()) RecordChip("hash", row.detail, pages)
    }
    val card = row.card ?: return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable fun count(key: String, value: Int?) {
            if (value == null) return
            Surface(Modifier.weight(1f).widthIn(min = 70.dp), color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.small) {
                Column(Modifier.padding(8.dp).semantics(mergeDescendants = true) {}) {
                    Text(pages.label(key), style = MaterialTheme.typography.labelMedium)
                    Text(value.toString(), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        count("plants", card.plantCount)
        if (row.label == "serverSite") count("serverRooms", card.roomCount)
        if (row.label != "serverZone") count("serverZones", card.zoneCount)
    }
}

@Composable
private fun StrainFacts(pages: ConnectedPages, row: WorkspaceRow) {
    val card = row.card
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (row.badge.isNotBlank()) {
            val archived = row.badge == "serverArchived"
            val link = card?.links?.firstOrNull { it.screen == if (archived) "serverRestoreStrain" else "serverArchiveStrain" }
            RecordChip(if (archived) "archive" else "strain", pages.label(if (archived) "archived" else "strainActive"), pages, link)
        }
        if (card != null) StrainBadges(pages.labels, card.traits.map { it.removePrefix("trait_") })
    }
    if (card == null && row.detail.isNotBlank()) Text(row.detail, style = MaterialTheme.typography.bodySmall)
    if (card == null) return
    @Composable fun fact(title: String, value: String?) {
        if (value != null) Text(pages.label(title) + " · " + value, style = MaterialTheme.typography.labelMedium)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        fact("thc", card.thc)
        fact("cbd", card.cbd)
    }
    fact("theoreticalYield", card.yield)
    fact("stockForStrain", card.seedStock)
}

private val careActions = linkedMapOf(
    "serverWaterPlant" to "water", "serverFertilizePlant" to "water", "serverMaintainPlant" to "scissors",
    "serverPlantActions" to "refresh", "serverChoosePlace" to "plus",
)
private val managementActions = linkedMapOf(
    "serverEditPlant" to "edit", "serverEditStrain" to "edit", "serverDeletePlant" to "trash",
)

@Composable
private fun RecordActions(pages: ConnectedPages, links: List<CardLink>) {
    if (links.none { it.screen in careActions || it.screen in managementActions }) return
    @Composable fun actions(group: Map<String, String>, modifier: Modifier) {
        FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((screen, icon) in group) {
                links.firstOrNull { it.screen == screen }?.let {
                    val label = pages.label(if (screen == "serverChoosePlace") "addPlant" else screen)
                    PlantActionButton(icon, label) { pages.open(it.route()) }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        actions(careActions, Modifier.weight(1f))
        actions(managementActions, Modifier)
    }
}

@Composable
internal fun DashboardPlantChannels(
    labels: JSONObject, route: WorkspaceRoute, open: (WorkspaceRoute) -> Unit,
    read: suspend (RecordRequest.Workspace) -> RecordResult,
) {
    var expanded by rememberSaveable(route) { mutableStateOf(false) }
    var result by remember(route) { mutableStateOf<RecordResult?>(null) }
    var retry by remember(route) { mutableIntStateOf(0) }
    val local = route.screen == "plantMeasurements"
    val channelScreen = if (local) "channel" else "serverChannel"
    val channels = result?.panel?.rows.orEmpty().filter { it.screen == channelScreen }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        DashboardIconButton("settings", labels.getString(if (local) "channelLayout" else route.screen)) { open(route) }
        DashboardDisclosure(labels, labels.getString("channels"), "sensor",
            channels.size.takeIf { result?.hasNext == false && result?.panel != null }?.toString(), expanded) {
            expanded = !expanded
        }
    }
    if (!expanded) return
    LaunchedEffect(route, retry) {
        if (result == null || local) result = read(RecordRequest.Workspace(route.screen, route.id))
    }
    val response = result
    when {
        response == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        response.status != 200 || response.panel == null ->
            ConnectedRetry(labels, response.error ?: "storageUnavailable") { result = null; retry++ }
        channels.isEmpty() -> {
            val hidden = response.panel?.rows.orEmpty().any { it.label == "serverNoVisibleChannels" }
            Text(labels.getString(if (hidden) "serverNoVisibleChannels" else "serverNoPlantChannels"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 2) {
                channels.take(4).forEach { channel ->
                    Box(Modifier.weight(1f).widthIn(min = 122.dp)) {
                        ConnectedChannelTile(channel, labels, compact = true) { open(WorkspaceRoute(channel.screen, channel.id)) }
                    }
                }
            }
        }
    }
    if (channels.size > 4 || response?.hasNext == true) {
        TextButton(onClick = { open(route) }) { Text(labels.getString("serverViewAll")) }
    }
}

@Composable
internal fun ConnectedChannelTile(
    row: WorkspaceRow, labels: JSONObject, compact: Boolean = false, onClick: () -> Unit,
) {
    val parts = row.name.split(" · ", limit = 2)
    val symbol = when (row.detail.substringAfterLast(' ')) {
        "°C", "°F" -> "temperature"
        "lx", "lux" -> "light"
        "W", "kW" -> "power"
        "Wh", "kWh" -> "energy"
        "hPa", "kPa", "mbar" -> "pressure"
        "mS/cm", "µS/cm" -> "conductivity"
        "pH" -> "ph"
        else -> "sensor"
    }
    val status = when (row.badge) {
        "disabled", "serverDisabled" -> "eyeOff"
        "serverStale", "staleReading" -> "clock"
        "waitingForValue", "belowThreshold", "aboveThreshold" -> "warning"
        else -> if (row.warning) "warning" else "check"
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(if (compact) 9.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                WebIcon(symbol, size = 14.dp)
                Text(parts.first(), Modifier.weight(1f), style = type.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                WebIcon("chart", size = 14.dp, tint = colors.primary)
            }
            Text(row.detail.ifEmpty { "—" }, style = if (compact) type.titleMedium else type.titleLarge)
            if (parts.size == 2) Text(parts[1], style = type.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                val caption = labels.optString(row.badge, row.badge)
                WebIcon(status, Modifier.semantics { contentDescription = caption }, size = 14.dp,
                    tint = if (status == "check") colors.primary else colors.error)
                val format = rememberLocaleFormat { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, it) }
                Text(row.at?.let { format.format(Date(it)) } ?: caption, style = type.labelSmall, color = colors.onSurfaceVariant)
            }
        }
    }
}
