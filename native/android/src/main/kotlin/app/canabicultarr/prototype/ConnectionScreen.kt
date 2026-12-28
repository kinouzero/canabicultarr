package app.canabicultarr.prototype

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.canabicultarr.engine.AndroidConnection
import app.canabicultarr.engine.ConnectionState
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.crypto.Cipher
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import org.json.JSONObject

private val serverPagePath = Regex("(?:/[a-z-]+)+(?:/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})?")

internal fun serverPageAddress(origin: String, path: String): String? {
    if (!serverPagePath.matches(path)) return null
    return AndroidConnection.address(origin, pairing = false)?.plus(path)
}

private fun FragmentActivity.openServerPage(origin: String, path: String): String? {
    val address = serverPageAddress(origin, path) ?: return "invalidLink"
    return try {
        startActivity(Intent(Intent.ACTION_VIEW, address.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
        null
    } catch (_: ActivityNotFoundException) {
        "noBrowser"
    } catch (_: SecurityException) {
        "noBrowser"
    }
}

internal enum class DeviceTool(val key: String, val icon: String, val deviceTool: Boolean = true) {
    Trichome("trichomeTool", "microscope"), Light("lightTool", "sun"), Sensors("bleOpen", "bluetooth"),
    Appearance(NativePage.Appearance.key, "palette", false), About(NativePage.About.key, "info", false),
}

@Composable
internal fun ConnectionScreen(
    labels: JSONObject, appearance: NativeAppearance, rememberServer: (Boolean) -> Unit, back: () -> Unit,
) {
    val activity = LocalActivity.current as FragmentActivity
    val connection = remember { AndroidConnection(activity) }
    val scope = rememberCoroutineScope()
    var tool by remember { mutableStateOf<DeviceTool?>(null) }
    var workspaceOpen by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(connection.saved()) }
    var state by remember { mutableStateOf<ConnectionState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmLocalOnly by remember { mutableStateOf<Boolean?>(null) }

    fun perform(enter: Boolean = false, block: suspend () -> ConnectionState?) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                val updated = block()
                state = updated
                if (enter && updated?.workspaceEnabled == true && updated.error == null && updated.issue == null) {
                    workspaceOpen = true
                }
                if (state != null || !connection.saved()) rememberServer(state != null)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                message = AndroidConnection.error(failure)
                state = null
            } finally {
                saved = connection.saved()
                busy = false
            }
        }
    }

    fun unlock() = perform(enter = true) {
        val cipher = withContext(Dispatchers.IO) { connection.unlockCipher() }
        val authorized = if (connection.locked()) {
            activity.authorize(cipher, labels) ?: run {
                message = "unlockFailed"
                return@perform null
            }
        } else cipher
        withContext(Dispatchers.IO) { connection.restore(authorized) }
    }

    LaunchedEffect(Unit) { if (saved) unlock() else rememberServer(false) }
    BackHandler { if (!busy) back() }
    DisposableEffect(activity) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val wasProtected = activity.window.attributes.flags and flag != 0
        activity.window.addFlags(flag)
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !picking && (saved || busy)) back()
        }
        activity.lifecycle.addObserver(listener)
        onDispose {
            activity.lifecycle.removeObserver(listener)
            if (!wasProtected) activity.window.clearFlags(flag)
        }
    }

    Column(
        Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = back, enabled = !busy) { Text(labels.getString("modeServerReturn")) }
            Box {
                var expanded by remember { mutableStateOf(false) }
                OutlinedButton(onClick = { expanded = true }, enabled = !busy) { Text(labels.getString("nativeTools")) }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DeviceTool.entries.forEach { option ->
                        DropdownMenuItem(text = { Text(labels.getString(option.key)) }, onClick = {
                            expanded = false
                            tool = option
                        })
                    }
                }
            }
        }
        Text(labels.getString(if (saved) "connectedSites" else "server"), style = MaterialTheme.typography.headlineSmall)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        (message ?: state?.error ?: state?.issue)?.let {
            Text(labels.getString(it), color = MaterialTheme.colorScheme.error)
        }
        val profile = state
        if (!saved) {
            ConnectionForm(labels, !busy, toolsOpen = tool != null) { input, pairing, email, password, label, lock ->
                perform(enter = true) {
                    val cipher = if (lock) {
                        val prepared = withContext(Dispatchers.IO) { connection.enrollmentCipher() }
                        activity.authorize(prepared, labels) ?: run {
                            message = "unlockFailed"
                            return@perform null
                        }
                    } else null
                    withContext(Dispatchers.IO) { connection.connect(input, pairing, email, password, label, cipher) }
                }
            }
        } else if (profile == null) {
            if (!busy) {
                Button(onClick = ::unlock) { Text(labels.getString("unlock")) }
                TextButton(onClick = { confirmLocalOnly = true }) { Text(labels.getString("forget")) }
            }
        } else {
            ConnectionSummary(profile, labels)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = {
                    perform { withContext(Dispatchers.IO) { connection.refresh() } }
                }) { Text(labels.getString("refresh")) }
                OutlinedButton(enabled = !busy, onClick = { confirmLocalOnly = false }) {
                    Text(labels.getString("disconnect"))
                }
            }
            if (profile.error != null) {
                TextButton(enabled = !busy, onClick = { confirmLocalOnly = true }) { Text(labels.getString("forget")) }
            } else {
                if (profile.workspaceEnabled) {
                    Button(enabled = !busy, onClick = { workspaceOpen = true }) {
                        Text(labels.getString("connectedWorkspace"))
                    }
                }
                profile.media?.let { media ->
                    TransferPanel(media, labels, !busy, { picking = it }) { action, bytes, accepted ->
                        perform {
                            withContext(Dispatchers.IO) { connection.refresh(media = action, photo = bytes) }.also {
                                if (it.accepted) accepted()
                            }
                        }
                    }
                }
                profile.stock?.let { stock ->
                    StockPanel(stock, labels, !busy) { action, accepted ->
                        perform {
                            withContext(Dispatchers.IO) { connection.refresh(stock = action) }.also {
                                if (it.accepted) accepted()
                            }
                        }
                    }
                }
                profile.journal?.let { journal ->
                    JournalPanel(journal, labels, !busy) { action, accepted ->
                        perform {
                            withContext(Dispatchers.IO) { connection.refresh(action) }.also {
                                if (it.accepted) accepted()
                            }
                        }
                    }
                }
                Text(labels.getString("connectedSites"), style = MaterialTheme.typography.titleMedium)
                if (profile.sites.isEmpty()) Text(labels.getString("serverEmpty"))
                if (profile.truncated) Text(labels.getString("truncatedSites"))
                profile.sites.forEach { name ->
                    HorizontalDivider()
                    Text(name, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }

    // Keep the connection panels in composition so their drafts survive a tool visit.
    val origin = state?.takeIf { it.workspaceEnabled && it.error == null }?.origin
    if (workspaceOpen && origin != null) {
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                ConnectedWorkspace(connection, labels, picking = { picking = it }, tools = { tool = it },
                    openWeb = { activity.openServerPage(origin, it) }, denied = { error ->
                        workspaceOpen = false
                        state = null
                        message = error
                    }) { changed ->
                    workspaceOpen = false
                    if (changed) perform { withContext(Dispatchers.IO) { connection.refresh() } }
                }
            }
        }
    }
    tool?.let { selected ->
        val close: () -> Unit = { tool = null }
        Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                when (selected) {
                    DeviceTool.Trichome, DeviceTool.Light ->
                        NativeTools(labels, startWithLight = selected == DeviceTool.Light, picking = { picking = it }, close = close)
                    DeviceTool.Sensors -> SensorScreen(labels, close)
                    DeviceTool.Appearance -> NativePreferences(labels, appearance, NativePage.Appearance, close)
                    DeviceTool.About -> NativePreferences(labels, appearance, NativePage.About, close)
                }
            }
        }
    }

    confirmLocalOnly?.let { localOnly ->
        val title = labels.getString(if (localOnly) "forget" else "disconnect")
        val pending = state?.pending
        AlertDialog(
            onDismissRequest = { confirmLocalOnly = null },
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(labels.getString(if (localOnly) "forgetWarning" else "disconnectWarning"))
                    if (pending == null || pending > 0) Text(labels.getString("pendingWarning"))
                }
            },
            dismissButton = { TextButton(onClick = { confirmLocalOnly = null }) { Text(labels.getString("cancel")) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmLocalOnly = null
                    perform {
                        withContext(Dispatchers.IO) { connection.disconnect(localOnly, pending == null || pending > 0) }
                        null
                    }
                }) { Text(title) }
            }
        )
    }
}

@Composable
internal fun ConnectionSummary(profile: ConnectionState, labels: JSONObject) {
    val expiry = OffsetDateTime.parse(profile.expiresAt).atZoneSameInstant(java.time.ZoneId.systemDefault())
    Text(profile.origin, style = MaterialTheme.typography.titleMedium)
    Text(labels.getString("expiry") + " · " + expiry.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(appLocale)))
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(labels.getString("pending") + " · " + profile.pending, style = MaterialTheme.typography.titleSmall)
        if (profile.pendingBreakdown.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                profile.pendingBreakdown.forEach { (key, count) ->
                    Text(labels.getString(key) + " · " + count,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ConnectionForm(
    labels: JSONObject, enabled: Boolean, toolsOpen: Boolean,
    submit: (String, Boolean, String, String, String, Boolean) -> Unit,
) {
    val activity = LocalActivity.current as FragmentActivity
    val canLock = remember {
        BiometricManager.from(activity).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }
    var pairing by remember { mutableStateOf(true) }
    var input by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var label by remember { mutableStateOf(Build.MODEL.take(80)) }
    var lock by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        scanning = allowed
        error = if (allowed) null else "cameraDenied"
    }
    val server = remember(input, pairing) { AndroidConnection.address(input, pairing) }

    Text(labels.getString("serverHelp"))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(true, false).forEach { mode ->
            FilterChip(selected = pairing == mode, enabled = enabled, onClick = {
                pairing = mode
                input = ""
                password = ""
                scanning = false
                error = null
            }, label = { Text(labels.getString(if (mode) "pairMode" else "loginMode")) })
        }
    }
    if (pairing) {
        Text(labels.getString("pairHelp"), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(enabled = enabled, onClick = {
            if (scanning) scanning = false else camera.launch(Manifest.permission.CAMERA)
        }) { Text(labels.getString(if (scanning) "closeScanner" else "scan")) }
        if (scanning && !toolsOpen) PairingScanner { link ->
            scanning = false
            input = link.orEmpty().take(512)
            error = if (link == null) "cameraDenied" else null
        }
        OutlinedTextField(
            input, { input = it.take(512); error = null }, enabled = enabled, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text(labels.getString("link")) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
    } else {
        OutlinedTextField(
            input, { input = it.take(320); error = null }, enabled = enabled, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text(labels.getString("origin")) },
            placeholder = { Text("https://") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
        )
        TextButton(enabled = enabled && server != null, onClick = {
            if (server != null) error = activity.openServerPage(server, "/account/security")
        }) { Text(labels.getString("openBrowser")) }
        OutlinedTextField(
            email, { email = it.take(254) }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(labels.getString("email")) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
        )
        OutlinedTextField(
            password, { password = it }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(labels.getString("password")) }, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
    }
    (error ?: if (input.isNotEmpty() && server == null) "invalidLink" else null)?.let {
        Text(labels.getString(it), color = MaterialTheme.colorScheme.error)
    }
    if (server != null) {
        Text(labels.getString("reviewServer"), style = MaterialTheme.typography.labelLarge)
        Text(server, color = MaterialTheme.colorScheme.primary)
    }
    OutlinedTextField(
        label, { label = it.take(80) }, enabled = enabled, singleLine = true,
        modifier = Modifier.fillMaxWidth(), label = { Text(labels.getString("deviceLabel")) },
    )
    if (canLock) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(labels.getString("biometricLock"), modifier = Modifier.weight(1f))
        Switch(checked = lock, enabled = enabled, onCheckedChange = { lock = it })
    }
    Button(
        enabled = enabled && !scanning && server != null && label.isNotBlank() &&
            (pairing || email.isNotBlank() && password.length in 1..128),
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            submit(input, pairing, email, password, label, lock)
            password = ""
            if (pairing) input = ""
        }
    ) { Text(labels.getString(if (pairing) "connect" else "signIn")) }
}

private suspend fun FragmentActivity.authorize(cipher: Cipher, labels: JSONObject): Cipher? =
    suspendCancellableCoroutine { continuation ->
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (continuation.isActive) continuation.resume(result.cryptoObject?.cipher)
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (continuation.isActive) continuation.resume(null)
                }
            })
        val options = BiometricPrompt.PromptInfo.Builder()
            .setTitle(labels.getString("biometricLock"))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText(labels.getString("cancel"))
            .build()
        continuation.invokeOnCancellation { prompt.cancelAuthentication() }
        prompt.authenticate(options, BiometricPrompt.CryptoObject(cipher))
    }
