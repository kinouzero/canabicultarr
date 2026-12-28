package app.canabicultarr.prototype

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.ActivityDay
import app.canabicultarr.engine.RecordRequest
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.json.JSONObject

internal fun RecordRequest.Workspace.withActivityWindow(
    now: ZonedDateTime, days: Int = id.substringAfterLast(':').toIntOrNull() ?: 0,
): RecordRequest.Workspace {
    if (days != 7 && days != 30) return this
    val first = now.toLocalDate().minusDays(days - 1L)
    return copy(firstDay = first.toString(), dayStarts = first.midnights(days, now.zone))
}

internal fun RecordRequest.Workspace.reportExport(format: String = "") =
    RecordRequest.ExportReport(screen, id, search, firstDay = firstDay, dayStarts = dayStarts, format = format)

@Composable
internal fun DistributionBar(values: List<Long>, palette: List<Color>, peak: Long = values.sum()) {
    val background = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(background),
        horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        values.forEachIndexed { index, count ->
            if (count > 0) Spacer(Modifier.weight(count.toFloat()).fillMaxHeight().background(palette[index]))
        }
        val remaining = peak - values.sum()
        if (remaining > 0) Spacer(Modifier.weight(remaining.toFloat()))
    }
}

@Composable
internal fun DailyActivityEntry(day: ActivityDay, labels: JSONObject) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val locale = LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val names = listOf("activityWaterings", "maintenance", "activityTransitions").map(labels::getString)
    val counts = listOf(day.waterings, day.maintenance, day.transitions)
    val palette = if (colors.surface.luminance() < 0.5f) {
        listOf(Color(0xFF92C9FD), colors.primary, Color(0xFFF0BC87))
    } else listOf(Color(0xFF1E689E), colors.primary, Color(0xFF99571B))
    if (day.day.isEmpty()) {
        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            names.forEachIndexed { index, name ->
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {},
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(name, style = type.labelMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                    Text(numbers.format(counts[index]), style = type.titleLarge, color = palette[index])
                }
            }
        }
        return
    }
    val format = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(LocalDate.parse(day.day).format(format), style = type.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    counts.forEachIndexed { index, count ->
                        val value = numbers.format(count)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Spacer(Modifier.size(8.dp).background(palette[index], CircleShape))
                            Text(value, Modifier.clearAndSetSemantics { contentDescription = names[index] + " · " + value },
                                style = type.labelLarge)
                        }
                    }
                }
            }
            DistributionBar(counts, palette, day.peak)
        }
        Text("›", Modifier.clearAndSetSemantics {}, color = colors.primary, style = type.headlineSmall)
    }
}
