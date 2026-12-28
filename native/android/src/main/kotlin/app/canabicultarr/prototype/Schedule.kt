package app.canabicultarr.prototype

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat.is24HourFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.canabicultarr.engine.RecordRequest
import app.canabicultarr.engine.WorkspaceOption
import java.text.DateFormat
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Date
import org.json.JSONArray
import org.json.JSONObject

internal fun defaultReminderTime(now: ZonedDateTime = ZonedDateTime.now()): LocalDateTime {
    val target = now.plusHours(1).withSecond(0).withNano(0).toLocalDateTime()
    // A repeated hour ends at the wall time just before the clock moves back.
    return now.zone.rules.getTransition(target)?.dateTimeBefore ?: target
}

@Composable
private fun DateButton(label: String, day: LocalDate?, enabled: Boolean, change: (LocalDate) -> Unit) {
    val context = localizedContext()
    val current = day ?: LocalDate.now()
    OutlinedButton(enabled = enabled, onClick = {
        DatePickerDialog(context, { _, y, m, d -> change(LocalDate.of(y, m + 1, d)) },
            current.year, current.monthValue - 1, current.dayOfMonth).show()
    }) {
        Text(listOfNotNull(label, day?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(appLocale))).joinToString(" · "))
    }
}

@Composable
internal fun scheduleClock(): ZonedDateTime {
    val context = LocalContext.current
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                now = ZonedDateTime.now()
            }
        }
        val events = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, events, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return now
}

internal fun JSONObject.reminderSource(stage: String?, stageName: String?): String =
    if (stage == null) getString("manualReminder")
    else getString("cycleReminder") + " · " + (stageName ?: optString(stage, stage))

internal fun JSONObject.overdueLabel(dueAt: Long, clock: ZonedDateTime): String? {
    val due = Instant.ofEpochMilli(dueAt)
    if (due.isAfter(clock.toInstant())) return null
    val days = ChronoUnit.DAYS.between(due.atZone(clock.zone).toLocalDate(), clock.toLocalDate())
    return if (days > 0) getString("daysLate").replace("{days}", days.toString()) else getString("overdue")
}

internal data class ReminderDraft(val id: String, val label: String, val dueAt: Long) : java.io.Serializable

@Composable
internal fun ReminderItem(
    labels: JSONObject, name: String, dueAt: Long, clock: ZonedDateTime, ready: Boolean, details: String? = null,
    reminderStage: String?, reminderStageName: String?, activityKey: String? = null, edit: () -> Unit, complete: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val activity = activityKey?.let { labels.optString(it, it) }
        Text(activity ?: name, style = MaterialTheme.typography.titleMedium)
        if (activity != null && name.isNotBlank() && name != activity) Text(name, style = MaterialTheme.typography.bodyMedium)
        if (details != null) Text(details, style = MaterialTheme.typography.bodyMedium)
        val source = if (activity == null) labels.reminderSource(reminderStage, reminderStageName) else null
        if (source != null) Text(source, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        val overdue = if (activity == null) labels.overdueLabel(dueAt, clock) else null
        val date = DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, appLocale).apply {
            timeZone = java.util.TimeZone.getTimeZone(clock.zone)
        }.format(Date(dueAt))
        Text(listOfNotNull(overdue, date).joinToString(" · "),
            color = MaterialTheme.colorScheme.dueAccent(dueAt.takeIf { activity == null }, clock)
                ?: MaterialTheme.colorScheme.onSurfaceVariant)
        if (activity == null) FlowRow {
            for ((key, onClick) in listOf("edit" to edit, "complete" to complete)) {
                val action = labels.getString(key)
                TextButton(onClick = onClick, enabled = ready, modifier = Modifier.semantics {
                    contentDescription = listOfNotNull(action, name, source, details).joinToString(" · ")
                }) { Text(action) }
            }
        }
    }
}

@Composable
internal fun ScheduleEditor(
    labels: JSONObject, title: String, plant: String?, cycle: Boolean, currentStage: String?,
    stageOptions: List<WorkspaceOption>, reminder: ReminderDraft?,
    ready: Boolean, error: String?, dismiss: () -> Unit, reviewBatch: Boolean = false, save: (RecordRequest) -> Unit,
) {
    val context = localizedContext()
    val stages = remember(cycle, stageOptions, context) {
        when {
            !cycle -> emptyMap()
            stageOptions.isNotEmpty() -> stageOptions.associateBy { it.value }
            else -> {
                val ids = context.assets.open("stages.json").bufferedReader().use { JSONArray(it.readText()) }
                List(ids.length(), ids::getString).associateWith { WorkspaceOption(it, label = it) }
            }
        }
    }
    var value by rememberSaveable { mutableStateOf(reminder?.label.orEmpty()) }
    var time by rememberSaveable {
        mutableStateOf(reminder?.let { Instant.ofEpochMilli(it.dueAt).atZone(ZoneId.systemDefault()).toLocalDateTime() }
            ?: defaultReminderTime())
    }
    val offset = ZoneId.systemDefault().rules.getValidOffsets(time).singleOrNull()
    var duration by rememberSaveable { mutableStateOf("") }
    val timedStage = cycle && value.isNotEmpty() && value != "archived"
    val days = duration.toIntOrNull()?.takeIf { it in 1..9999 }
    val deadline = if (timedStage && days != null) {
        val noon = LocalDate.now().plusDays(days.toLong()).atTime(LocalTime.NOON)
        ZoneId.systemDefault().rules.getValidOffsets(noon).singleOrNull()?.let { noon.toInstant(it).toEpochMilli() }
    } else null
    val invalidDays = timedStage && duration.isNotEmpty() && deadline == null
    val needsWeight = cycle && !reviewBatch && currentStage == "curing" && value == "maturation"
    var weight by rememberSaveable(plant, needsWeight) { mutableStateOf("") }
    val request = when {
        value.isBlank() || invalidDays || (needsWeight && weight.isBlank()) -> null
        cycle && (value == currentStage || value !in stages) -> null
        cycle -> RecordRequest.RecordStage(checkNotNull(plant), value, dueAt = deadline,
            reminderLabel = deadline?.let { labels.getString("stageDue") + " · " + stages.getValue(value).plainName(labels) },
            harvestWeightGrams = weight.takeIf { needsWeight })
        offset == null -> null
        reminder != null -> RecordRequest.UpdateReminder(reminder.id, value, time.toInstant(offset).toEpochMilli())
        else -> RecordRequest.AddReminder(checkNotNull(plant), value, time.toInstant(offset).toEpochMilli())
    }
    AlertDialog(
        onDismissRequest = dismiss, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (cycle) {
                    currentStage?.let {
                        Text(labels.getString("currentStage") + " · " + (stages[it]?.displayName(labels) ?: labels.optString(it, it)))
                    }
                    stages.forEach { (stage, option) ->
                        val enabled = ready && stage != currentStage
                        Row(Modifier.fillMaxWidth().selectable(value == stage, enabled, Role.RadioButton) {
                            if (value != stage) duration = ""
                            value = stage
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = value == stage, onClick = null, enabled = enabled)
                            Text(option.displayName(labels), Modifier.padding(start = 12.dp),
                                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
                        }
                    }
                    if (needsWeight) {
                        val field = remember { BringIntoViewRequester() }
                        OutlinedTextField(weight, { weight = it.trim() }, Modifier.fillMaxWidth().bringIntoViewRequester(field),
                            singleLine = true, enabled = ready,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            label = { Text(labels.getString("harvestWeightGrams") + " · " + labels.getString("required")) })
                        LaunchedEffect(field) { field.bringIntoView() }
                    }
                    if (timedStage) {
                        OutlinedTextField(duration, { duration = it.trim() }, singleLine = true, enabled = ready,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            label = { Text(labels.getString("stageDays")) }, isError = invalidDays)
                        if (invalidDays) Text(labels.getString("invalidStageDays"), color = MaterialTheme.colorScheme.error)
                        if (deadline != null) Text(labels.getString("stageDue") + " · " +
                            DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, appLocale).format(Date(deadline)))
                    }
                } else {
                    OutlinedTextField(value, { value = it }, singleLine = true, enabled = ready,
                        label = { Text(labels.getString("reminderName")) })
                    DateButton(labels.getString("dueDate"), time.toLocalDate(), ready) { time = it.atTime(time.toLocalTime()) }
                    OutlinedButton(enabled = ready, onClick = {
                        TimePickerDialog(context, { _, hour, minute -> time = time.withHour(hour).withMinute(minute) },
                            time.hour, time.minute, is24HourFormat(context)).show()
                    }) {
                        Text(labels.getString("dueTime") + " · " + time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(appLocale)))
                    }
                    if (offset == null) Text(labels.getString("invalidDueTime"), color = MaterialTheme.colorScheme.error)
                }
                error?.let { Text(labels.optString(it, labels.getString("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({ request?.let(save) }, enabled = ready && request != null) {
                Text(labels.getString(if (reviewBatch) "next" else "save"))
            }
        },
        dismissButton = { TextButton(dismiss) { Text(labels.getString("cancel")) } },
    )
}
