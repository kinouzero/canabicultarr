package app.canabicultarr.prototype

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun DashboardFrame(
    enabled: Boolean,
    menu: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
    content: @Composable (openMenu: (() -> Unit)?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val drawer = remember { DrawerState(DrawerValue.Closed) }
    fun dismiss() { scope.launch { drawer.close() } }
    fun show() {
        focus.clearFocus()
        scope.launch { drawer.open() }
    }
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        val pinned = maxWidth >= DashboardLayout.sidebarThreshold && LocalDensity.current.fontScale <= 1.3f
        val visible = pinned && enabled
        LaunchedEffect(pinned, enabled) {
            if (pinned || !enabled) drawer.snapTo(DrawerValue.Closed)
        }
        // Keep the content at one composition position when a split screen crosses the breakpoint.
        ModalNavigationDrawer(
            drawerState = drawer,
            gesturesEnabled = !pinned && enabled && drawer.isOpen,
            drawerContent = {
                // The drawer needs a nonzero closed anchor even while the server is loading its links.
                ModalDrawerSheet(
                    drawerContainerColor = colors.surface, windowInsets = WindowInsets(0),
                    modifier = Modifier.width(320.dp),
                ) {
                    if (!pinned && enabled) MenuColumn { menu(::dismiss) }
                }
            },
        ) {
            Row(Modifier.fillMaxSize()) {
                if (visible) {
                    Surface(Modifier.width(DashboardLayout.sidebarWidth).fillMaxHeight(), color = colors.surface) {
                        MenuColumn { menu { focus.clearFocus() } }
                    }
                    VerticalDivider(color = colors.outlineVariant)
                }
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = DashboardLayout.maxWidth).fillMaxSize()) {
                        content(if (!pinned && enabled) ::show else null)
                    }
                }
            }
        }
        BackHandler(drawer.isOpen, ::dismiss)
    }
}

@Composable
private fun MenuColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), content = content,
    )
}

@Composable
internal fun DashboardBrand() {
    Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.brand), null, Modifier.size(36.dp).clip(MaterialTheme.shapes.small))
        Text(stringResource(R.string.app_name), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
}

@Composable
internal fun DashboardLink(
    title: String, icon: String, active: Boolean = false, expanded: Boolean? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (active) colors.onPrimary else colors.onSurface
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(if (active) colors.primary else colors.surface)
            .semantics { if (active) selected = true }
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        WebIcon(icon, tint = tint)
        Text(title, Modifier.weight(1f), color = tint,
            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        if (expanded != null) {
            WebIcon(if (expanded) "chevron" else "chevronRight", size = 16.dp, tint = tint)
        } else if (active) {
            Box(Modifier.size(6.dp).background(tint, MaterialTheme.shapes.large))
        }
    }
}

@Composable
internal fun DashboardGroup(labels: JSONObject, key: String, icon: String, contents: @Composable () -> Unit) {
    var expanded by rememberSaveable(key) { mutableStateOf(key == "connectedCulture") }
    val state = labels.getString(if (expanded) "connectedExpanded" else "connectedCollapsed")
    Box(Modifier.semantics(mergeDescendants = true) { stateDescription = state }) {
        DashboardLink(labels.getString(key), icon, expanded = expanded) { expanded = !expanded }
    }
    if (expanded) {
        Row(Modifier.padding(start = 16.dp).height(IntrinsicSize.Min)) {
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.padding(start = 8.dp)) { contents() }
        }
    }
}

@Composable
internal fun LocalDashboardFrame(
    labels: JSONObject, site: String, open: (WorkspaceRoute) -> Unit, strains: () -> Unit,
    dashboard: () -> Unit, enabled: Boolean, content: @Composable (menu: (() -> Unit)?) -> Unit,
) {
    DashboardFrame(enabled, menu = { dismiss ->
        @Composable fun link(key: String, icon: String, screen: String = key, id: String = site) {
            DashboardLink(labels.getString(key), icon) { dismiss(); open(WorkspaceRoute(screen, id)) }
        }
        DashboardBrand()
        DashboardLink(labels.getString("dashboard"), "home", active = true) { dismiss(); dashboard() }
        DashboardGroup(labels, "connectedCulture", "leaf") {
            DashboardLink(labels.getString("strains"), "strain") { dismiss(); strains() }
            link("locations", "location")
            link("siteOverview", "chart", "overview")
        }
        DashboardGroup(labels, "serverMonitoring", "monitor") {
            link("devices", "equipment")
            link("measurements", "sensor")
            link("alerts", "bell")
            link("journal", "journal", "journalPeriods")
        }
        DashboardGroup(labels, "serverAdministration", "shield") {
            link("inventory", "inventory", "stock", "")
            link("stageSettings", "settings", "rules", "")
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        link("workspace", "layoutGrid", "site")
    }, content = content)
}
