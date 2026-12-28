package app.canabicultarr.prototype

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.view.ContextThemeWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import app.canabicultarr.engine.NativeUpdate
import app.canabicultarr.engine.checkNativeUpdate
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class NativePage(val key: String) { Appearance("appearance"), About("aboutNative") }

internal enum class NativeLanguage(val id: String, val label: String) {
    System("system", "appLanguageSystem"), English("en", "appLanguageEnglish"), French("fr", "appLanguageFrench");

    fun resolve(system: Locale): Locale = when {
        this == System || system.language == id -> system
        this == French -> Locale.FRANCE
        else -> Locale.US
    }
}

private fun SharedPreferences.language() =
    NativeLanguage.entries.firstOrNull { it.id == getString("language", null) } ?: NativeLanguage.System

internal fun Context.appLabels(locale: Locale = getSharedPreferences("startup", Context.MODE_PRIVATE)
    .language().resolve(resources.configuration.locales[0])): JSONObject {
    val file = if (locale.language == "fr") "fr.json" else "en.json"
    return JSONObject(assets.open(file).bufferedReader().use { it.readText() })
}

internal val appLocale: Locale
    @Composable @ReadOnlyComposable get() = LocalConfiguration.current.locales[0]

@Composable
internal fun <T> rememberLocaleFormat(create: (Locale) -> T): T {
    val locale = appLocale
    return remember(locale) { create(locale) }
}

// Keep the Activity as the composition context. Only Android dialogs and formatters need the override.
@Composable
internal fun localizedContext(): Context {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    return remember(context, config) {
        ContextThemeWrapper(context, 0).apply { applyOverrideConfiguration(config) }
    }
}

internal class NativeAppearance(private val storage: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("startup", Context.MODE_PRIVATE))

    val modes = listOf("themeSystem", "themeLight", "themeDark")
    var mode by mutableStateOf(storage.getString("appearance", null)?.takeIf { it in modes } ?: "themeSystem")
        private set
    var language by mutableStateOf(storage.language())
        private set
    var palette by mutableStateOf(NativePalette.entries.firstOrNull { it.id == storage.getString("palette", null) }
        ?: NativePalette.Botanical)
        private set

    var custom by mutableStateOf(CustomPalette.restore(storage.getString("customPalette", null)))
        private set

    fun savePalette(value: CustomPalette) {
        storage.edit {
            putString("customPalette", value.codes.joinToString(","))
            putString("palette", NativePalette.Custom.id)
        }
        custom = value
        palette = NativePalette.Custom
    }

    fun choose(value: String) {
        if (value == mode || value !in modes) return
        storage.edit { putString("appearance", value) }
        mode = value
    }

    fun chooseLanguage(value: NativeLanguage) {
        storage.edit { putString("language", value.id) }
        language = value
    }

    fun choosePalette(value: NativePalette) {
        storage.edit { putString("palette", value.id) }
        palette = value
    }
}

@Composable
internal fun NativePreferences(
    labels: JSONObject, appearance: NativeAppearance, page: NativePage, close: () -> Unit,
) {
    BackHandler(onBack = close)
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 540.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = close) { Text("‹  " + labels.getString("back")) }
            Text(labels.getString(page.key), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            when (page) {
                NativePage.Appearance -> ThemeOptions(labels, appearance)
                NativePage.About -> AboutNative(labels)
            }
        }
    }
}

@Composable
private fun ThemeOptions(labels: JSONObject, appearance: NativeAppearance) {
    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing) PaletteEditor(labels, appearance) { editing = false }
    ChoiceGroup(appearance.modes, appearance.mode, labels::getString, appearance::choose)
    Text(labels.getString("appLanguage"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    ChoiceGroup(NativeLanguage.entries, appearance.language, { labels.getString(it.label) }, appearance::chooseLanguage)
    Text(labels.getString("appPalette"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    ChoiceGroup(NativePalette.entries, appearance.palette, { labels.getString(it.label) }, appearance::choosePalette) { palette ->
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (dark in listOf(false, true)) {
                Surface(Modifier.size(20.dp), color = palette.accent(dark, appearance.custom),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shape = MaterialTheme.shapes.extraLarge) {}
            }
        }
    }
    OutlinedButton({ editing = true }, Modifier.fillMaxWidth()) { Text(labels.getString("paletteEdit")) }
}

@Composable
private fun <T> ChoiceGroup(
    options: List<T>, current: T, title: (T) -> String, choose: (T) -> Unit, preview: @Composable (T) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { option ->
            val selected = option == current
            Surface(
                selected = selected, onClick = { choose(option) }, modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
                shape = MaterialTheme.shapes.medium,
                color = if (selected) colors.primaryContainer else colors.surface,
                border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
            ) {
                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, onClick = null)
                    Text(title(option), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    preview(option)
                }
            }
        }
    }
}

private const val RELEASES = "https://github.com/kinouzero/canabicultarr/releases"

internal class NativeUpdateCheck(
    private val version: String,
    private val lookup: suspend (String) -> NativeUpdate = ::checkNativeUpdate,
) {
    var checking by mutableStateOf(false)
        private set
    var result by mutableStateOf<NativeUpdate?>(null)
        private set

    suspend fun request() {
        if (checking) return
        checking = true
        result = null
        try {
            result = if (version.isBlank()) NativeUpdate("serverAboutUnknown")
                else withContext(Dispatchers.IO) { lookup(version) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result = NativeUpdate("serverAboutUnavailable")
        } finally {
            checking = false
        }
    }
}

@Composable
private fun AboutNative(labels: JSONObject) {
    val context = LocalContext.current
    val version = remember(context) {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.versionName.orEmpty()
    }
    val updates = remember(version) { NativeUpdateCheck(version) }
    val scope = rememberCoroutineScope()
    var noBrowser by remember { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(painterResource(R.drawable.brand), null, Modifier.size(72.dp).clip(MaterialTheme.shapes.large))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
            Text(labels.getString("nativePreview"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer {
                Text(labels.getString("nativeVersion") + " · " + version.ifBlank { labels.getString("serverAboutUnknown") },
                    style = MaterialTheme.typography.titleMedium)
            }
            Text(labels.getString("nativeComponents"), style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text("Jetpack Compose · Kotlin Multiplatform · SQLDelight · SQLite", style = MaterialTheme.typography.bodyMedium)
            }
            Text(labels.getString("nativeUpdateHint"), style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !updates.checking, onClick = { scope.launch { updates.request() } }) {
                    Text(labels.getString(if (updates.checking) "nativeCheckingUpdate" else "nativeCheckUpdate"))
                }
                OutlinedButton(onClick = {
                    noBrowser = try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, RELEASES.toUri()))
                        false
                    } catch (_: ActivityNotFoundException) {
                        true
                    } catch (_: SecurityException) {
                        true
                    }
                }) { Text(labels.getString("nativeReleases") + "  ↗") }
            }
            updates.result?.let { result ->
                Text(labels.getString(result.status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleSmall)
                result.latest?.let { latest ->
                    SelectionContainer { Text(labels.getString("serverAboutLatest") + " · " + latest) }
                }
            }
            if (noBrowser) {
                Text(labels.getString("noBrowser"), color = MaterialTheme.colorScheme.error)
                SelectionContainer { Text(RELEASES) }
            }
        }
    }
}
