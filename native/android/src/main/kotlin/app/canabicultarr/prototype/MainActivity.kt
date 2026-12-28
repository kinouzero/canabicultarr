package app.canabicultarr.prototype

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.Site
import app.canabicultarr.engine.SiteRequest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : FragmentActivity() {
    private var backupChecks: Job? = null

    override fun onResume() {
        super.onResume()
        ReminderAlerts.refresh(applicationContext)
        backupChecks = lifecycleScope.launch(Dispatchers.IO) {
            val engine = AndroidSites(applicationContext)
            while (isActive) {
                engine.scheduledBackup("scheduleTick") { !isActive }
                delay(15 * 60_000L)
            }
        }
    }

    override fun onPause() {
        backupChecks?.cancel()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val engine = AndroidSites(this)
        setContent {
            val appearance = remember { NativeAppearance(applicationContext) }
            val system = LocalConfiguration.current
            val selectedLocale = appearance.language.resolve(system.locales[0])
            val labels = remember(selectedLocale) { appLabels(selectedLocale) }
            val configuration = remember(system, selectedLocale) {
                if (selectedLocale == system.locales[0]) system else Configuration(system).apply { setLocale(selectedLocale) }
            }
            val dark = when (appearance.mode) {
                "themeLight" -> false
                "themeDark" -> true
                else -> isSystemInDarkTheme()
            }
            LaunchedEffect(dark) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val colors = remember(dark, appearance.palette, appearance.custom) {
                appearance.palette.colors(dark, appearance.custom)
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                MaterialTheme(colorScheme = colors) {
                    Surface(Modifier.fillMaxSize(), color = colors.background) {
                        OfflineProfile(engine, labels, appearance, intent.action == OPEN_SCHEDULE)
                    }
                }
            }
        }
    }
}

private enum class Mode { Choose, Local, Server }

@Composable
private fun ModePicker(labels: JSONObject, engine: AndroidSites, restored: () -> Unit, select: (Mode) -> Unit) {
    var backup by rememberSaveable { mutableStateOf(false) }
    if (backup) BackupDialog(engine, labels, restored) { backup = false }
    LazyColumn(
        Modifier.safeDrawingPadding().fillMaxWidth(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Image(painterResource(R.drawable.brand), null, Modifier.size(64.dp).clip(MaterialTheme.shapes.medium))
            Spacer(Modifier.height(16.dp))
            Text(labels.getString("modeTitle"), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium)
        }
        fun option(mode: Mode, title: String, help: String) = item {
            OutlinedCard(onClick = { select(mode) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(labels.getString(title), style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary)
                    Text(labels.getString(help), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        option(Mode.Local, "modeLocal", "modeLocalHelp")
        option(Mode.Server, "server", "modeServerHelp")
        item {
            OutlinedButton(onClick = { backup = true }) { Text(labels.getString("backupOpen")) }
        }
        item {
            Text(labels.getString("modeHint"), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun OfflineProfile(engine: AndroidSites, labels: JSONObject, appearance: NativeAppearance, openSchedule: Boolean) {
    val context = LocalContext.current
    val settings = remember { context.getSharedPreferences("startup", Context.MODE_PRIVATE) }
    fun rememberServer(value: Boolean) {
        settings.edit { putBoolean("openServer", value) }
    }
    var mode by rememberSaveable {
        mutableStateOf(when {
            openSchedule && engine.exists() -> Mode.Local
            settings.getBoolean("openServer", false) -> Mode.Server
            engine.exists() -> Mode.Local
            else -> Mode.Choose
        })
    }
    if (mode == Mode.Choose) {
        ModePicker(labels, engine, { rememberServer(false) }) {
            if (it == Mode.Local) rememberServer(false)
            mode = it
        }
        return
    }
    if (mode == Mode.Server) {
        ConnectionScreen(labels, appearance, ::rememberServer) { mode = Mode.Choose }
        return
    }
    var agenda by rememberSaveable { mutableStateOf(openSchedule) }
    var siteId by rememberSaveable { mutableStateOf<String?>(null) }
    var siteName by rememberSaveable { mutableStateOf("") }
    var plantId by rememberSaveable { mutableStateOf<String?>(null) }
    var strainFilter by rememberSaveable { mutableStateOf<String?>(null) }
    val navigation = rememberSaveableStateHolder()
    val site = siteId
    val plant = plantId
    var workspace by rememberSaveable { mutableStateOf<WorkspaceRoute?>(null) }
    workspace?.let { route ->
        LocalWorkspace(engine, labels, route) { removedPlantId ->
            workspace = null
            if (plant != null && plant == removedPlantId) {
                navigation.removeState(plant)
                plantId = null
            }
        }
        return
    }
    fun openWorkspace() {
        workspace = when {
            plant != null -> WorkspaceRoute("plant", plant)
            site != null -> WorkspaceRoute("site", site)
            else -> WorkspaceRoute("home", "")
        }
    }
    fun openSuggestions(id: String) { workspace = WorkspaceRoute("plantSuggestions", id) }
    if (agenda) {
        BackHandler { agenda = false }
        RecordScreen(engine, labels, site, null, if (site == null) labels.getString("agendaAllSites") else siteName) {
            agenda = false
        }
        return
    }
    if (site == null) {
        navigation.SaveableStateProvider("sites") {
            SitesScreen(engine, labels, appearance, { mode = Mode.Choose }, { agenda = true }, ::openWorkspace) {
                siteName = it.name
                siteId = it.id
            }
        }
        return
    }
    val dashboardKey = strainFilter?.let { "$site/$it" } ?: site
    fun back() {
        navigation.removeState(plant ?: dashboardKey)
        when {
            plant != null -> plantId = null
            strainFilter != null -> strainFilter = null
            else -> siteId = null
        }
    }
    fun showPlants(id: String) {
        if (plant != null) back()
        if (id != strainFilter) navigation.removeState(dashboardKey)
        strainFilter = id
    }
    BackHandler { back() }
    navigation.SaveableStateProvider(plant ?: dashboardKey) {
        if (plant == null) {
            PlantDashboard(engine, labels, site, siteName, ::back, { agenda = true }, { workspace = it },
                ::openSuggestions, strainFilter, ::showPlants) { plantId = it.id }
        } else {
            RecordScreen(engine, labels, site, plant, siteName, ::openWorkspace, ::openSuggestions, ::showPlants, ::back)
        }
    }
}

@Composable
private fun SitesScreen(
    engine: AndroidSites, labels: JSONObject, appearance: NativeAppearance, settings: () -> Unit, schedule: () -> Unit,
    workspace: () -> Unit, select: (Site) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var adding by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(1) }
    var hasNext by remember { mutableStateOf(false) }
    var sites by remember { mutableStateOf(emptyList<Site>()) }
    var pending by remember { mutableStateOf<AtomicBoolean?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val ready = pending == null

    fun load(requested: Int, create: String? = null) {
        if (pending != null) return
        val stop = AtomicBoolean()
        pending = stop
        message = "busy"
        scope.launch {
            try {
                if (create != null) {
                    val result = withContext(Dispatchers.IO) {
                        engine.execute(SiteRequest.Create(create), stop::get)
                    }
                    if (result.error != null) {
                        message = result.error
                        return@launch
                    }
                    name = ""
                    adding = false
                }
                val result = withContext(Dispatchers.IO) {
                    engine.execute(SiteRequest.ListPage(requested), stop::get)
                }
                if (result.error == null) {
                    page = requested
                    sites = result.data
                    hasNext = result.hasNext
                }
                message = result.error ?: when {
                    create != null -> "created"
                    sites.isEmpty() -> "empty"
                    else -> null
                }
            } finally {
                pending = null
            }
        }
    }

    var preferences by rememberSaveable { mutableStateOf<NativePage?>(null) }
    preferences?.let {
        NativePreferences(labels, appearance, it) { preferences = null }
        return
    }

    var catalog by rememberSaveable { mutableStateOf(false) }
    if (catalog) {
        StrainCatalog(engine, labels, null) { catalog = false }
        return
    }

    var files by rememberSaveable { mutableStateOf(false) }
    if (files) {
        FileExplorer(engine, labels) { files = false }
        return
    }

    var library by rememberSaveable { mutableStateOf(false) }
    if (library) {
        FileBrowser(engine, labels, back = { library = false })
        return
    }

    var tools by rememberSaveable { mutableStateOf(false) }
    var light by rememberSaveable { mutableStateOf(false) }
    if (tools || light) {
        NativeTools(labels, startWithLight = light) { tools = false; light = false }
        return
    }

    var sensors by rememberSaveable { mutableStateOf(false) }
    if (sensors) {
        SensorScreen(labels) { sensors = false }
        return
    }

    var inventory by rememberSaveable { mutableStateOf(false) }
    if (inventory) {
        StockBrowser(engine, labels) { inventory = false }
        return
    }

    LaunchedEffect(Unit) { load(page) }
    DisposableEffect(Unit) { onDispose { pending?.set(true) } }

    DashboardFrame(enabled = ready, menu = { dismiss ->
        @Composable fun link(key: String, icon: String, onClick: () -> Unit) {
            DashboardLink(labels.getString(key), icon) { dismiss(); onClick() }
        }
        DashboardBrand()
        DashboardLink(labels.getString("title"), "building", active = true, onClick = dismiss)
        DashboardGroup(labels, "connectedCulture", "leaf") {
            link("strains", "strain") { catalog = true }
            link("agenda", "calendar", schedule)
        }
        DashboardGroup(labels, "nativeTools", "tools") {
            link("trichomeTool", "microscope") { tools = true }
            link("lightTool", "sun") { light = true }
            link("bleOpen", "bluetooth") { sensors = true }
        }
        DashboardGroup(labels, "serverAdministration", "shield") {
            link("fileExplorer", "folder") { files = true }
            link("photoLibrary", "image") { library = true }
            link("inventory", "inventory") { inventory = true }
            link("workspace", "layoutGrid", workspace)
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        link("appearance", "palette") { preferences = NativePage.Appearance }
        link("aboutNative", "info") { preferences = NativePage.About }
    }) { menu ->
        LazyColumn(
            Modifier.widthIn(max = 820.dp).fillMaxSize(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (menu != null) DashboardIconButton("menu", labels.getString("connectedMenu"), onClick = menu)
                    Text(labels.getString("title"), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    DashboardIconButton("settings", labels.getString("modeSettings"), enabled = ready, onClick = settings)
                }
                Text(labels.getString("hint"), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (sites.isNotEmpty() && !adding) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        DashboardIconButton("refresh", labels.getString("refresh"), enabled = ready) { load(page) }
                        DashboardIconButton("plus", labels.getString("create"), enabled = ready) { adding = true }
                    }
                }
            }
            if (adding || sites.isEmpty() || message != null) item {
                if (adding || sites.isEmpty()) {
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, singleLine = true,
                        label = { Text(labels.getString("name")) }, enabled = ready,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { if (ready) load(page, name) else pending?.set(true) }) {
                            Text(labels.getString(if (ready) "create" else "cancel"))
                        }
                        if (sites.isNotEmpty() && ready) TextButton({ adding = false; name = ""; message = null }) {
                            Text(labels.getString("cancel"))
                        }
                    }
                }
                message?.let { Text(labels.optString(it, labels.getString("storageUnavailable"))) }
            }
            items(sites, key = { it.id }) { site ->
                OutlinedCard(onClick = { select(site) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        WebIcon("building", size = 22.dp, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(site.name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            Text("#" + site.id.take(8), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium)
                        }
                        WebIcon("arrow", tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            if (page > 1 || hasNext) item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for ((key, step) in listOf("previous" to -1, "next" to 1)) {
                        val enabled = ready && (step == -1 && page > 1 || step == 1 && hasNext)
                        TextButton(onClick = { load(page + step) }, enabled = enabled) {
                            Text(labels.getString(key))
                        }
                    }
                }
            }
        }
    }
}
