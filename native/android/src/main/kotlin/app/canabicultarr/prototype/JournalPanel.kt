package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.ConnectedJournal
import app.canabicultarr.engine.JournalAction
import app.canabicultarr.engine.JournalItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.json.JSONObject

@Composable
internal fun JournalPanel(
    journal: ConnectedJournal, labels: JSONObject, enabled: Boolean, send: (JournalAction, () -> Unit) -> Unit,
) {
    val date = rememberLocaleFormat { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(it).withZone(ZoneId.systemDefault()) }
    fun timestamp(ms: Long) = date.format(Instant.ofEpochMilli(ms))
    fun label(key: String) = labels.getString(key)
    var discard by remember { mutableStateOf<JournalItem?>(null) }
    HorizontalDivider()
    Text(label("serverJournal"), style = MaterialTheme.typography.titleLarge)
    if (journal.offline) Text(label("offlineJournal"), color = MaterialTheme.colorScheme.primary)
    Text(label("lastSync") + " · " + timestamp(journal.lastSync))
    journal.lastUpload?.let { Text(label("lastUpload") + " · " + timestamp(it)) }
    if (journal.targets.isNotEmpty()) {
        var selected by remember(journal.creatingFirstSite) { mutableStateOf(journal.targets.first().id) }
        var expanded by remember { mutableStateOf(false) }
        var title by remember { mutableStateOf("") }
        var body by remember { mutableStateOf("") }
        val target = journal.targets.find { it.id == selected }
        Box {
            OutlinedButton(enabled = enabled, onClick = { expanded = true }) {
                Text(label(if (journal.creatingFirstSite) "standaloneSource" else "journalSite") + " · " + (target?.name ?: label("siteUnavailable")))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                journal.targets.forEach { site ->
                    DropdownMenuItem(text = { Text(site.name) }, onClick = {
                        selected = site.id
                        expanded = false
                    })
                }
            }
        }
        if (!journal.creatingFirstSite) {
            OutlinedTextField(
                title, { title = it }, Modifier.fillMaxWidth(), enabled = enabled,
                label = { Text(label("noteTitle")) }, singleLine = true,
            )
            OutlinedTextField(
                body, { body = it }, Modifier.fillMaxWidth(), enabled = enabled,
                label = { Text(label("noteBody")) }, minLines = 2, maxLines = 6,
            )
            Button(
                enabled = enabled && target != null && title.isNotBlank() && body.isNotBlank(),
                onClick = {
                    send(JournalAction("add", selected, title, body)) {
                        title = ""
                        body = ""
                    }
                }
            ) { Text(label("queueNote")) }
        }
        if (!journal.offline && target != null) {
            JournalTransferPanel(journal, labels, enabled, target.id, send)
        }
    } else if (!journal.offline) {
        Text(label(if (journal.creatingFirstSite) "transferNoSource" else "transferNoTarget"))
    }
    fun action(kind: String, item: JournalItem) = JournalAction(kind, id = item.id, attempts = item.attempts)
    @Composable fun note(item: JournalItem) {
        HorizontalDivider()
        Text((item.site ?: label("siteUnavailable")) + " · " + timestamp(item.occurredAt), style = MaterialTheme.typography.labelMedium)
        if (item.site != null) {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            Text(item.body)
            item.error?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
        }
        item.retryAt?.let { Text(label("retryAt") + " " + timestamp(it)) }
        if (item.paused) {
            if (item.site != null && item.error != "draftDamaged") {
                OutlinedButton(enabled = enabled, onClick = { send(action("retry", item)) {} }) { Text(label("retry")) }
            }
            TextButton(enabled = enabled, onClick = { discard = item }) {
                Text(label("discard"), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (journal.drafts.isNotEmpty()) Text(label("pendingNotes"), style = MaterialTheme.typography.titleMedium)
    journal.drafts.forEach { note(it) }
    Text(label("recentNotes"), style = MaterialTheme.typography.titleMedium)
    if (journal.entries.isEmpty()) Text(label("emptyServerJournal"))
    journal.entries.forEach { note(it) }
    discard?.let { item ->
        AlertDialog(
            onDismissRequest = { discard = null },
            title = { Text(label("discard")) },
            text = { Text(label("discardWarning")) },
            confirmButton = {
                TextButton(onClick = { discard = null; send(action("discard", item)) {} }) { Text(label("discard")) }
            },
            dismissButton = { TextButton(onClick = { discard = null }) { Text(label("cancel")) } },
        )
    }
}

@Composable
private fun JournalTransferPanel(
    journal: ConnectedJournal, labels: JSONObject, enabled: Boolean, site: String,
    send: (JournalAction, () -> Unit) -> Unit,
) {
    fun label(key: String) = labels.getString(key)
    val plan = journal.transfer?.takeIf { it.siteId == site }
    Text(label("transferTitle"), style = MaterialTheme.typography.titleMedium)
    val creating = journal.creatingFirstSite
    Text(label(if (creating) "transferInitialize" else "transferInfo"))
    val kinds = if (creating) listOf("copyToNewSite") else listOf("copyToLocal", "copyToServer")
    kinds.forEach { kind ->
        OutlinedButton(
            enabled = enabled, modifier = Modifier.fillMaxWidth(),
            onClick = {
                send(JournalAction(kind, site)) {}
            },
        ) { Text(label(kind)) }
    }
    if (plan == null) return
    Text(plan.site + " · " + label(plan.kind), style = MaterialTheme.typography.titleMedium)
    Text(label("transferIncoming") + " · " + plan.incoming)
    Text(label("transferDuplicates") + " · " + plan.duplicates)
    Text(label("transferConflicts") + " · " + plan.conflicts)
    when {
        plan.completed -> Text(label("transferDone"))
        plan.conflicts > 0 -> Text(label("transferBlocked"))
        plan.proof != null -> {
            if (plan.createSite && !creating) Text(label("transferCreate"))
            TransferConfirmation(labels, enabled, plan.proof, creating) { password ->
                send(JournalAction(plan.kind, site, proof = plan.proof, backupPassword = password)) {}
            }
        }
    }
}

@Composable
internal fun TransferConfirmation(
    labels: JSONObject, enabled: Boolean, proof: String?, creatingSite: Boolean = false, confirm: (String) -> Unit,
) {
    var password by remember(proof) { mutableStateOf("") }
    Text(labels.getString("transferReady"))
    OutlinedTextField(
        password, { password = it }, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text(labels.getString("transferPassword")) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
    Button(
        enabled = enabled && password.isNotBlank() && password.length in 12..256,
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            val secret = password
            password = ""
            confirm(secret)
        },
    ) { Text(labels.getString(if (creatingSite) "transferConfirmSite" else "transferConfirm")) }
}
