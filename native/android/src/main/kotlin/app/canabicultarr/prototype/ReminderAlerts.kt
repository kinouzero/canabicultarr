package app.canabicultarr.prototype

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.RecordRequest
import app.canabicultarr.engine.ScheduledReminder
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

private const val DUE = "app.canabicultarr.prototype.REMINDER_DUE"
internal const val OPEN_SCHEDULE = "app.canabicultarr.prototype.OPEN_SCHEDULE"

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            DUE, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Unit
            else -> return
        }
        val pending = goAsync()
        ReminderAlerts.refresh(context, finished = pending::finish)
    }
}

internal object ReminderAlerts {
    private const val CHANNEL = "local-reminders"
    private const val ALERT = 1
    private const val FIRST_DUE = "firstDue"
    private val worker = Executors.newSingleThreadExecutor()
    enum class Status { Off, Enabled, Blocked, Failed }
    val status = MutableStateFlow(Status.Off)

    fun refresh(context: Context, enable: Boolean? = null, clearDelivered: Boolean = false, finished: () -> Unit = {}) {
        val app = context.applicationContext
        worker.execute {
            try {
                status.value = update(app, enable, clearDelivered)
            } catch (_: SecurityException) {
                status.value = Status.Blocked
            } catch (_: IllegalStateException) {
                status.value = Status.Failed
            } finally {
                finished()
            }
        }
    }

    // One alarm covers the whole local profile. Recheck SQLite after sleep, reboot or a stale broadcast.
    private fun update(app: Context, enable: Boolean?, clearDelivered: Boolean): Status {
        val settings = app.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        val enabled = enable ?: settings.getBoolean("enabled", false)
        if (!enabled && enable == null) return Status.Off
        val alarms = checkNotNull(app.getSystemService(AlarmManager::class.java))
        val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val trigger = PendingIntent.getBroadcast(app, 0, Intent(app, ReminderReceiver::class.java).setAction(DUE), PendingIntent.FLAG_IMMUTABLE)
        if (enable != null) settings.edit(commit = true) { putBoolean("enabled", enable) }
        val engine = AndroidSites(app)
        if (!enabled || !engine.exists() || !notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE ||
            (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
            alarms.cancel(trigger)
            notifications.cancel(ALERT)
            settings.edit(commit = true) { remove("next") }
            return when {
                !enabled -> Status.Off
                !engine.exists() -> Status.Failed
                else -> Status.Blocked
            }
        }

        val labels = app.appLabels()
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL, labels.getString("reminders"), NotificationManager.IMPORTANCE_DEFAULT,
        ))
        val now = System.currentTimeMillis()
        val previous = settings.getLong("next", 0)
        // The visible notification can cover several deliveries. Never repost one the user dismissed.
        val active = notifications.activeNotifications.firstOrNull { it.id == ALERT }?.notification
        val firstDue = active?.extras?.getLong(FIRST_DUE) ?: 0L
        val delivered = if (active != null && !clearDelivered && firstDue in 1..now) {
            val remaining = engine.execute(RecordRequest.Agenda(
                firstDue, minOf(active.`when`, now) + 1, notificationsOnly = true,
            ))
            if (remaining.error != null) return Status.Failed
            remaining.data.isNotEmpty()
        } else false
        if (active != null && !delivered) notifications.cancel(ALERT)
        if (previous in 1..now) {
            val due = engine.execute(RecordRequest.Agenda(previous, now + 1, notificationsOnly = true))
            if (due.error != null) return Status.Failed
            if (due.data.isNotEmpty()) {
                val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java).setAction(OPEN_SCHEDULE), PendingIntent.FLAG_IMMUTABLE)
                val notice = Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_reminder)
                    .setWhen(now)
                    .addExtras(Bundle().apply { putLong(FIRST_DUE, if (delivered) minOf(firstDue, previous) else previous) })
                    .setContentTitle(labels.getString("agenda"))
                    .setContentText(labels.getString("localAlertBody"))
                    .setContentIntent(open).setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_REMINDER)
                    .build()
                notifications.notify(ALERT, notice)
            }
            settings.edit(commit = true) { remove("next") }
        }
        val agenda = engine.execute(RecordRequest.Agenda(from = now + 1, notificationsOnly = true))
        if (agenda.error != null) return Status.Failed
        val next = (agenda.data.firstOrNull() as? ScheduledReminder)?.dueAt
        if (next == null) alarms.cancel(trigger)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, trigger)
        settings.edit(commit = true) { putLong("next", next ?: 0) }
        return Status.Enabled
    }
}

@Composable
internal fun ReminderAlertSwitch(labels: JSONObject) {
    val context = LocalContext.current
    val status by ReminderAlerts.status.collectAsState()
    // The switch reflects the saved choice, even when Android blocks delivery.
    val on = status != ReminderAlerts.Status.Off
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        ReminderAlerts.refresh(context, enable = true)
    }
    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch) { enable ->
        if (enable && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            ReminderAlerts.refresh(context, enable)
        }
    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(labels.getString("localAlerts"), Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = null)
    }
    if (status == ReminderAlerts.Status.Blocked) {
        Text(labels.getString("localAlertsDenied"), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text(labels.getString("localAlertSettings")) }
    } else if (status == ReminderAlerts.Status.Failed) {
        Text(labels.getString("localAlertsError"), color = MaterialTheme.colorScheme.error)
    }
}
