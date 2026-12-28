package app.canabicultarr.prototype

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.BackupTotals
import app.canabicultarr.engine.BackupSchedule
import java.text.DateFormat
import java.util.Date
import app.canabicultarr.engine.LocalResult
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.NumberFormat
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject

internal enum class BackupAction { Export, Previous, Scheduled, Verify, Restore }

@Composable
internal fun BackupDialog(engine: AndroidSites, labels: JSONObject, restored: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    // Never persist passwords in saved state or silently switch to plaintext after recreation.
    var exportMode by remember { mutableStateOf<BackupAction?>(null) }
    var verified by remember { mutableStateOf<BackupTotals?>(null) }

    var schedule by remember { mutableStateOf<BackupSchedule?>(null) }
    var selected by remember { mutableStateOf<Long?>(null) }

    fun configure(operation: String) {
        if (job != null) return
        val secret = password
        message = "busy"
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    engine.scheduledBackup(operation, secret) { !isActive }
                }
                schedule = result.data.singleOrNull() ?: schedule
                message = result.error ?: when (operation) {
                    "scheduleStatus" -> ""
                    "scheduleOff" -> "backupScheduleStopped"
                    "scheduleTick" -> "backupSaved"
                    else -> "backupScheduleEnabled"
                }
                if (operation != "scheduleStatus" && result.error == null) password = ""
            } catch (_: CancellationException) {
                message = "cancelled"
            } finally {
                job = null
            }
        }
    }
    LaunchedEffect(engine) { configure("scheduleStatus") }

    fun run(action: BackupAction?, uri: Uri?) {
        exportMode = null
        if (uri == null || job != null) return
        if (action == null) {
            message = "cancelled"
            return
        }
        message = "busy"
        val secret = if (action == BackupAction.Export || action == BackupAction.Verify || action == BackupAction.Restore) password else ""
        val date = selected
        selected = null
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val scratch = File(context.cacheDir, "${UUID.randomUUID()}.cana")
                    try {
                        transferBackup(engine, context.contentResolver, scratch, uri, action, secret, date).also {
                            if (action == BackupAction.Restore && it.status == 200 && it.error == null) {
                                ReminderAlerts.refresh(context, clearDelivered = true)
                            }
                        }
                    } finally {
                        scratch.delete()
                    }
                }
                if (result.status != 200 || result.error != null) {
                    message = result.error ?: "storageUnavailable"
                } else {
                    password = ""
                    when (action) {
                        BackupAction.Verify -> {
                            verified = result.data.singleOrNull()
                            message = if (verified == null) "backupInvalid" else ""
                        }
                        BackupAction.Restore -> {
                            message = "backupRestored"
                            restored()
                        }
                        else -> message = "backupSaved"
                    }
                }
            } catch (_: IOException) {
                message = "storageUnavailable"
            } catch (_: SecurityException) {
                message = "storageUnavailable"
            } catch (_: CancellationException) {
                message = "cancelled"
            } finally {
                job = null
            }
        }
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        run(exportMode, it)
    }
    // Distinct launchers keep a verification read-only even when the activity is recreated in the picker.
    val verify = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { run(BackupAction.Verify, it) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { run(BackupAction.Restore, it) }
    verified?.let { totals ->
        val numbers = rememberLocaleFormat { NumberFormat.getIntegerInstance(it) }
        AlertDialog(
            onDismissRequest = { verified = null },
            title = { Text(labels.getString("backupVerified")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((key, count) in listOf(
                        "backupStatsSites" to totals.sites, "backupStatsPlants" to totals.plants,
                        "backupStatsDocuments" to totals.documents,
                    )) {
                        Text(labels.getString(key) + " · " + numbers.format(count))
                    }
                }
            },
            confirmButton = { TextButton({ verified = null }) { Text(labels.getString("close")) } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { if (job == null) close() },
        title = { Text(labels.getString("backupTitle")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(labels.getString("backupInfo"))
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), enabled = job == null,
                    label = { Text(labels.getString("backupPassword")) },
                    visualTransformation = PasswordVisualTransformation(),
                )
                Text(labels.getString("backupHint"))
                Text(labels.getString("backupWarning"))
                Button(onClick = {
                    if (password.isNotEmpty() && (password.isBlank() || password.length !in 12..256)) {
                        message = "backupPasswordLength"
                    } else {
                        exportMode = BackupAction.Export
                        save.launch("Canabicultarr.cana")
                    }
                }, modifier = Modifier.fillMaxWidth(), enabled = job == null) {
                    Text(labels.getString("backupExport"))
                }
                if (remember(engine) { engine.hasTransferBackup() }) {
                    OutlinedButton(onClick = {
                        exportMode = BackupAction.Previous
                        save.launch("Canabicultarr-before-transfer.cana")
                    }, modifier = Modifier.fillMaxWidth(), enabled = job == null) {
                        Text(labels.getString("backupPrevious"))
                    }
                }
                HorizontalDivider()
                Text(labels.getString("serverBackupSchedule"), style = MaterialTheme.typography.titleMedium)
                Text(labels.getString("backupScheduleHelp"))
                val state = schedule
                @Composable
                fun option(label: String, action: String) {
                    OutlinedButton(onClick = { configure(action) }, modifier = Modifier.fillMaxWidth(), enabled = job == null) {
                        Text(labels.getString(label))
                    }
                }
                if (state == null) {
                    option("backupScheduleRetry", "scheduleStatus")
                } else {
                    if (state.days == 0) {
                        option("serverBackupDaily", "scheduleDaily")
                        option("serverBackupWeekly", "scheduleWeekly")
                    } else {
                        Text(labels.getString(if (state.days == 1) "serverBackupDaily" else "serverBackupWeekly"))
                        if (state.due) {
                            Text(labels.getString("backupScheduleDue"))
                            option("backupScheduleRetry", "scheduleTick")
                        }
                        option("backupScheduleStop", "scheduleOff")
                    }
                    val date = rememberLocaleFormat { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, it) }
                    for (at in state.archives) {
                        OutlinedButton(onClick = {
                            selected = at
                            exportMode = BackupAction.Scheduled
                            save.launch("Canabicultarr-$at.cana")
                        }, modifier = Modifier.fillMaxWidth(), enabled = job == null) {
                            Text(labels.getString("backupScheduleCopy") + " · " + date.format(Date(at)))
                        }
                    }
                }
                HorizontalDivider()
                Text(labels.getString("backupVerifyHint"))
                OutlinedButton(onClick = { verify.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(), enabled = job == null) {
                    Text(labels.getString("backupVerify"))
                }
                OutlinedButton(onClick = { open.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(), enabled = job == null) {
                    Text(labels.getString("backupRestore"))
                }
            }
        },
        confirmButton = {
            if (message.isNotEmpty()) Text(labels.getString(message))
            TextButton(onClick = { job?.cancel() ?: close() }) {
                Text(labels.getString(if (job == null) "close" else "cancel"))
            }
        },
    )
}

internal suspend fun transferBackup(
    engine: AndroidSites, resolver: ContentResolver, scratch: File, uri: Uri, action: BackupAction, password: String,
    archivedAt: Long? = null,
): LocalResult<BackupTotals> {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return LocalResult(400, error = "storageUnavailable")
    val context = currentCoroutineContext()
    context.ensureActive()
    if (action == BackupAction.Verify || action == BackupAction.Restore) {
        // Document providers may not expose a path, size, or seekable stream.
        val copied = resolver.openInputStream(uri)?.use { input ->
            scratch.outputStream().use { output -> input.copyArchiveTo(output) }
        } ?: return LocalResult(500, error = "storageUnavailable")
        if (!copied) return LocalResult(413, error = "backupTooLarge")
        context.ensureActive()
        return if (action == BackupAction.Verify) engine.verifyBackup(scratch, password) { !context.isActive }
        else engine.backup(scratch, restore = true, password = password) { !context.isActive }
    }
    val result = if (action == BackupAction.Scheduled) {
        if (archivedAt == null) return LocalResult(400, error = "cancelled")
        val copy = engine.scheduledBackup("scheduleCopy:$archivedAt", destination = scratch) { !context.isActive }
        LocalResult<BackupTotals>(copy.status, error = copy.error)
    } else engine.backup(scratch, false, password, action == BackupAction.Previous) { !context.isActive }
    if (result.status == 200 && result.error == null) {
        context.ensureActive()
        val copied = resolver.openOutputStream(uri, "wt")?.use { output ->
            scratch.inputStream().use { input -> input.copyArchiveTo(output) }
        } ?: return LocalResult(500, error = "storageUnavailable")
        if (!copied) return LocalResult(413, error = "backupTooLarge")
    }
    return result
}

internal suspend fun InputStream.copyArchiveTo(output: OutputStream): Boolean {
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        context.ensureActive()
        val length = read(buffer)
        context.ensureActive()
        if (length < 0) return true
        if (length == 0) throw IOException("Empty read from document provider")
        total += length
        if (total > 8L * 1024 * 1024 * 1024) return false
        output.write(buffer, 0, length)
    }
}
