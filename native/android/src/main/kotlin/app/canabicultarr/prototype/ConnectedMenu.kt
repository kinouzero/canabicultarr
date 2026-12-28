package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.WorkspacePanel
import app.canabicultarr.engine.WorkspaceRow
import org.json.JSONObject

// Only navigate to shortcuts granted by the current workspace, including on a desktop guest connection.
internal fun WorkspacePanel.menuLinks(): List<WorkspaceRow> {
    val prefix = if (title == "guestHome") "guest" else "server"
    return rows.filter { it.screen.startsWith(prefix) }.distinctBy { it.screen to it.id }
}

internal fun WorkspacePanel.dashboardLink(): WorkspaceRow? =
    menuLinks().firstOrNull { it.screen == "serverDashboard" || it.screen == "guestDashboard" }

private enum class Section(val label: String, val icon: String) {
    Culture("connectedCulture", "leaf"),
    Monitoring("serverMonitoring", "monitor"),
    Integrations("serverIntegrations", "plug"),
    Administration("serverAdministration", "shield"),
    Offline("connectedTransfers", "refresh"),
    Other("connectedOther", "layoutGrid"),
}

private fun WorkspaceRow.section() = when (screen) {
    "serverPlants", "serverPlantList", "serverStrains", "serverLocations", "serverReminders",
    "guestOverview", "guestPlants", "guestStrains", "guestLocations", "guestReminders" -> Section.Culture
    "serverMonitoring", "serverJournal", "guestMonitoring", "guestJournalPeriods", "guestPoints" -> Section.Monitoring
    "serverIntegrations" -> Section.Integrations
    "serverSettings", "serverInventory", "serverFiles", "serverCatalogs", "guestFiles", "guestCatalog",
    "guestStageMoves", "guestStock", "guestStockPeriods" -> Section.Administration
    else -> if (screen.startsWith("serverOffline") || screen.startsWith("guestOffline")) Section.Offline else Section.Other
}

private fun WorkspaceRow.icon() = when (screen) {
    "serverPlants", "serverPlantList", "guestPlants" -> "leaf"
    "serverStrains", "guestStrains" -> "strain"
    "serverLocations", "guestLocations" -> "location"
    "serverReminders", "guestReminders" -> "calendar"
    "guestOverview", "guestStockPeriods" -> "chart"
    "guestPoints" -> "sensor"
    "serverJournal", "guestJournalPeriods" -> "journal"
    "serverInventory", "guestStock" -> "inventory"
    "serverFiles", "guestFiles" -> "folder"
    "serverCatalogs", "guestCatalog" -> "library"
    "serverSettings", "guestStageMoves" -> "settings"
    else -> section().icon
}

@Composable
internal fun ConnectedMenu(
    labels: JSONObject, home: WorkspacePanel, current: WorkspaceRoute, tools: ((DeviceTool) -> Unit)?,
    open: (WorkspaceRoute) -> Unit, close: () -> Unit,
) {
    val links = remember(home) { home.menuLinks() }
    val dashboard = home.dashboardLink()
    val account = links.firstOrNull { it.screen == "serverAccount" }
    val inbox = links.firstOrNull { it.screen == "serverInbox" }
    val groups = links.filter { it != dashboard && it != account && it != inbox }.groupBy { it.section() }
    fun visit(row: WorkspaceRow) = open(WorkspaceRoute(row.screen, row.id))
    fun title(row: WorkspaceRow) = labels.optString(row.label, row.name.ifEmpty { row.label })
    if (account == null) DashboardBrand() else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Surface(onClick = { visit(account) }, modifier = Modifier.weight(1f),
                shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WebIcon("user", size = 22.dp, tint = MaterialTheme.colorScheme.primary)
                    Column {
                        if (account.name.isNotBlank()) Text(account.name, style = MaterialTheme.typography.titleSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(labels.getString("serverAccount"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if (inbox != null) DashboardIconButton("bell", title(inbox)) { visit(inbox) }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
    }
    if (account == null && inbox != null) DashboardLink(title(inbox), "bell") { visit(inbox) }
    val root = dashboard?.let { WorkspaceRoute(it.screen, it.id) } ?: WorkspaceRoute("serverHome", "")
    DashboardLink(labels.getString(if (dashboard != null) "dashboard" else "serverHome"), "home", current == root) {
        open(root)
    }
    for (group in Section.entries) {
        if (group == Section.Integrations && tools != null) {
            DashboardGroup(labels, "nativeTools", "tools") {
                DeviceTool.entries.filter { it.deviceTool }.forEach { tool ->
                    DashboardLink(labels.getString(tool.key), tool.icon) { tools(tool) }
                }
            }
        }
        val rows = groups[group] ?: continue
        if (rows.size == 1 && rows.first().label == group.label) {
            val row = rows.first()
            DashboardLink(title(row), row.icon(), current.screen == row.screen) { visit(row) }
        } else {
            DashboardGroup(labels, group.label, group.icon) {
                for (row in rows) DashboardLink(title(row), row.icon(), current.screen == row.screen) { visit(row) }
            }
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text(labels.getString("connectedApp"), Modifier.padding(10.dp),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    DashboardLink(labels.getString("connectedSession"), "shield", onClick = close)
    if (tools != null) DeviceTool.entries.filterNot { it.deviceTool }.forEach { tool ->
        DashboardLink(labels.getString(tool.key), tool.icon) { tools(tool) }
    }
}
