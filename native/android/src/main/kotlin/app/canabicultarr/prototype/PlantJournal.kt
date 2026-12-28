package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.JournalEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.json.JSONObject

@Composable
internal fun JournalHistoryRow(
    entry: JournalEntry, previousAt: Long?, labels: JSONObject, zone: ZoneId, ready: Boolean, open: () -> Unit,
) {
    val locale = appLocale
    val date = Instant.ofEpochMilli(entry.occurredAt).atZone(zone)
    val day = remember(locale, date.toLocalDate()) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(date)
    }
    val time = remember(locale, date) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(date)
    }
    val previousDay = previousAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val tint = colors.actionTint(entry.journalIcon)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (previousDay != date.toLocalDate()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WebIcon("calendar", size = 15.dp, tint = colors.onSurfaceVariant)
                Text(day, Modifier.semantics { heading() }, style = type.labelLarge, color = colors.onSurfaceVariant)
                HorizontalDivider(Modifier.weight(1f))
            }
        }
        OutlinedCard(onClick = open, enabled = ready, modifier = Modifier.fillMaxWidth().semantics {
            onClick(label = labels.getString("plantHistory"), action = null)
        }) {
            Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(color = tint.copy(alpha = .1f), shape = CircleShape) {
                    WebIcon(entry.journalIcon, Modifier.padding(8.dp), size = 16.dp, tint = tint)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(labels.getString(entry.journalTitleKey), Modifier.weight(1f), style = type.titleSmall)
                        Text(time, Modifier.clearAndSetSemantics { contentDescription = "$day, $time" },
                            style = type.labelMedium, color = colors.onSurfaceVariant)
                        WebIcon("chevronRight", size = 16.dp, tint = colors.onSurfaceVariant)
                    }
                    val text = entry.journalText ?: entry.note
                    if (text.isNotBlank()) {
                        Text(text, style = type.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    }
                    if (entry.corrected || entry.attachmentCount > 0) JournalMetadata(entry, labels)
                }
            }
        }
    }
}

@Composable
private fun JournalMetadata(entry: JournalEntry, labels: JSONObject) {
    val colors = MaterialTheme.colorScheme
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val photo = entry.photoPath
        if (photo != null) {
            FilePreview(photo, labels, Modifier.size(48.dp).clip(MaterialTheme.shapes.small), thumbnail = true)
        } else if (entry.documentId != null) {
            Text(labels.getString("missingFile"), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (entry.attachmentCount > 0) {
            Surface(Modifier.align(Alignment.CenterVertically), shape = MaterialTheme.shapes.large,
                color = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant) {
                BadgeCaption("folder", labels.getString("filesTab") + " · " + entry.attachmentCount)
            }
        }
        if (entry.corrected) {
            Surface(Modifier.align(Alignment.CenterVertically), shape = MaterialTheme.shapes.large,
                color = colors.surfaceContainerHigh, contentColor = colors.primary) {
                BadgeCaption("edit", labels.getString("serverHistoryCorrected"))
            }
        }
    }
}
