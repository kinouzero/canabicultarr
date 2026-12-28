package app.canabicultarr.prototype

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.Plant
import java.text.DateFormat
import java.time.ZonedDateTime
import java.util.Date
import java.util.TimeZone
import org.json.JSONObject

@Composable
internal fun PlantRecordOverview(
    plant: Plant, labels: JSONObject, clock: ZonedDateTime, showReminder: Boolean,
    openPot: (() -> Unit)?, openStrain: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val locale = appLocale
    val date = remember(locale, clock.zone) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).apply {
            timeZone = TimeZone.getTimeZone(clock.zone)
        }
    }
    fun dateTime(at: Long) = date.format(Date(at))

    val planned = plant.stage == "planned"
    val active = !planned && plant.stage != "archived" && plant.stage != "maturation"
    val started = plant.stageStartedAt?.takeUnless { planned }
    val due = plant.stageDueAt?.takeIf { active && !plant.stageIndefinite }
    val icon = stageIcon(plant.stage, plant.stageIcon)
    val tone = colors.dueAccent(due, clock) ?: colors.primary
    StrainBadges(labels, plant.traits.badges(), plant.strain, openStrain, leading = {
        Surface(color = colors.surfaceContainer, contentColor = tone, shape = MaterialTheme.shapes.large) {
            BadgeCaption(icon, plant.stageName ?: labels.optString(plant.stage, plant.stage))
        }
    }, trailing = {
        if (started != null) {
            Surface(color = colors.surfaceContainer, shape = MaterialTheme.shapes.large) {
                BadgeCaption("clock", labels.stageAge(clock.stageDaySince(started), includeWeek = due != null))
            }
        }
    })

    if (showReminder) plant.nextDueAt?.let { at ->
        RecordReminder(plant, labels, clock, at, if (plant.sameReminderAsStage && due == at) null else dateTime(at))
    }

    val metrics = buildList {
        if (!planned) {
            plant.sownAt?.let { add(RecordMetric("seed", "sownAt", dateTime(it))) }
            plant.cuttingTakenAt?.let { add(RecordMetric("sprout", "cuttingTakenAt", dateTime(it))) }
            if (started != null && started != plant.sownAt && started != plant.cuttingTakenAt) {
                add(RecordMetric(icon, "stageSince", dateTime(started)))
            }
            if (active && plant.stageIndefinite) {
                add(RecordMetric("clock", "stageDue", labels.getString("serverIndefiniteStage")))
            } else if (due != null) {
                val value = listOfNotNull(dateTime(due), labels.overdueLabel(due, clock)).joinToString(" · ")
                add(RecordMetric("clock", "stageDue", value, colors.dueAccent(due, clock)))
            }
        }
        if (plant.canManagePot || plant.currentPot != null) {
            val action = if (plant.currentPot == null) "serverAssignPot" else "serverPlantPots"
            val caption = plant.currentPot?.let { pot ->
                val unit = pot.lastIndexOf(' ')
                if (unit > 0) pot.replaceRange(unit, unit + 1, "\u00A0") else pot
            }
            add(RecordMetric("pot", "currentPot", caption ?: labels.getString(action),
                action = action.takeIf { plant.canManagePot }))
        }
        plant.harvestWeightGrams?.let { add(RecordMetric("harvest", "harvestWeightGrams", it.displayHarvestWeight(locale))) }
        if (!planned) plant.lastWatering?.let { add(RecordMetric("water", "connectedLastWatering", dateTime(it))) }
    }
    if (metrics.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = DashboardLayout.metricColumns(width, metrics.size)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            metrics.chunked(columns).forEach { group ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    group.forEach { metric ->
                        RecordMetricTile(metric, labels, openPot, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
    }
}

private data class RecordMetric(
    val icon: String, val label: String, val value: String, val accent: Color? = null, val action: String? = null,
)

@Composable
private fun RecordReminder(plant: Plant, labels: JSONObject, clock: ZonedDateTime, at: Long, date: String?) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val accent = colors.dueAccent(at, clock) ?: colors.primary
    val source = labels.reminderSource(plant.nextReminderStage, plant.nextReminderStageName)
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WebIcon(if (plant.nextReminderStage == null) "bell" else "calendar", tint = accent)
        Column(Modifier.weight(1f)) {
            Text(source, style = type.labelMedium, color = accent)
            plant.nextReminder?.let { Text(it, style = type.titleSmall) }
            if (date != null) {
                val overdue = labels.overdueLabel(at, clock)
                Text(listOfNotNull(date, overdue).joinToString(" · "), style = type.bodySmall,
                    color = if (overdue == null) colors.onSurfaceVariant else accent)
            }
        }
    }
}

@Composable
private fun RecordMetricTile(metric: RecordMetric, labels: JSONObject, openPot: (() -> Unit)?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val action = metric.action?.let {
        Modifier.clickable(enabled = openPot != null, role = Role.Button, onClickLabel = labels.getString(it)) {
            openPot?.invoke()
        }
    } ?: Modifier
    Surface(modifier, color = colors.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium) {
        Row(action.semantics(mergeDescendants = true) {}.heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    WebIcon(metric.icon, size = 14.dp, tint = colors.onSurfaceVariant)
                    Text(labels.getString(metric.label), style = type.labelMedium, color = colors.onSurfaceVariant)
                }
                Text(metric.value, style = type.titleSmall, color = metric.accent ?: colors.onSurface)
            }
            if (metric.action != null) WebIcon(if (metric.action == "serverAssignPot") "plus" else "edit", tint = colors.primary)
        }
    }
}
