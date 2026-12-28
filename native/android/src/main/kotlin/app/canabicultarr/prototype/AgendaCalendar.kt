package app.canabicultarr.prototype

import android.app.DatePickerDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.RecordRequest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale
import org.json.JSONObject

// Resolve each local midnight separately, including across daylight saving changes.
internal fun LocalDate.midnights(days: Int, zone: ZoneId) =
    (0..days).map { plusDays(it.toLong()).atStartOfDay(zone).toInstant().toEpochMilli() }

internal data class AgendaWindow(
    val anchor: LocalDate, val monthly: Boolean = false, val day: LocalDate? = null, val history: Boolean = false,
    val siteId: String? = null,
) : java.io.Serializable {
    private val first = if (monthly) anchor.withDayOfMonth(1) else anchor
    val start: LocalDate = first.minusDays(first.dayOfWeek.value - 1L)
    val weeks = if (monthly) (first.dayOfWeek.value - 1 + first.lengthOfMonth() + 6) / 7 else 1
    val selectedDayIndex: Int? get() = day?.let { (it.toEpochDay() - start.toEpochDay()).toInt() }

    fun shift(by: Long) = copy(anchor = if (monthly) anchor.plusMonths(by) else anchor.plusWeeks(by), day = null)
    fun select(date: LocalDate) = copy(day = date.takeUnless { day == it })
    fun dayStarts(zone: ZoneId) = start.midnights(weeks * 7, zone)

    fun request(page: Int, zone: ZoneId): RecordRequest.Agenda {
        fun midnight(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return RecordRequest.Agenda(
            from = day?.let(::midnight)?.coerceAtLeast(0L), until = day?.plusDays(1)?.let(::midnight), page = page,
            dayStarts = dayStarts(zone), history = history, siteId = siteId,
        )
    }

    fun title(locale: Locale): String {
        if (monthly) return anchor.format(DateTimeFormatter.ofPattern("LLLL yyyy", locale))
        val end = start.plusDays(6)
        fun LocalDate.formatWith(pattern: String) = format(DateTimeFormatter.ofPattern(pattern, locale))
        val left = when {
            start.year != end.year -> "d MMM yyyy"
            start.month != end.month -> "d MMM"
            else -> "d"
        }
        return start.formatWith(left) + " – " + end.formatWith("d MMM yyyy")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgendaCalendar(
    labels: JSONObject, window: AgendaWindow, today: LocalDate, counts: List<Long>,
    enabled: Boolean, deadlinesOnly: Boolean = false, change: (AgendaWindow) -> Unit,
) {
    val context = localizedContext()
    val earliest = Instant.EPOCH.atZone(ZoneId.systemDefault()).toLocalDate()
    val locale = LocalConfiguration.current.locales[0]
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val fullDate = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale) }
    val title = remember(window, locale) { window.title(locale) }
    val countLabel = labels.getString(when {
        deadlinesOnly -> "connectedDayCount"
        window.history -> "agendaActivityCount"
        else -> "pendingCount"
    })

    if (!deadlinesOnly) PrimaryTabRow(selectedTabIndex = if (window.history) 1 else 0) {
        listOf("agendaPlanned", "agendaHistory").forEachIndexed { index, key ->
            val history = index == 1
            Tab(selected = window.history == history, enabled = enabled,
                onClick = { change(window.copy(history = history)) },
                text = { Text(labels.getString(key), textAlign = TextAlign.Center) })
        }
    }

    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        SingleChoiceSegmentedButtonRow(Modifier.semantics { contentDescription = labels.getString("calendarView") }) {
            listOf("week", "month").forEachIndexed { index, key ->
                val monthly = index == 1
                SegmentedButton(
                    selected = monthly == window.monthly,
                    onClick = { change(window.copy(anchor = window.day ?: window.anchor, monthly = monthly)) },
                    shape = SegmentedButtonDefaults.itemShape(index, 2), enabled = enabled,
                ) { Text(labels.getString(key)) }
            }
        }
        TextButton({ change(window.copy(anchor = today, day = today)) }, enabled = enabled) {
            Text(labels.getString("today"))
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        @Composable fun arrow(key: String, symbol: String, shift: Long) {
            IconButton({ change(window.shift(shift)) }, enabled = enabled && (shift > 0 || window.start > earliest),
                modifier = Modifier.semantics { contentDescription = labels.getString(key) }) {
                Text(symbol, style = type.headlineSmall)
            }
        }
        arrow("previousPeriod", "‹", -1)
        TextButton(onClick = {
            val current = window.day ?: window.anchor
            DatePickerDialog(context, { _, y, m, d ->
                val date = LocalDate.of(y, m + 1, d)
                change(window.copy(anchor = date, day = date))
            }, current.year, current.monthValue - 1, current.dayOfMonth).apply { datePicker.minDate = 0L }.show()
        }, enabled = enabled, contentPadding = PaddingValues(horizontal = 2.dp), modifier = Modifier.weight(1f).semantics {
            heading()
            contentDescription = labels.getString("chooseDay") + " · " + title
        }) { Text("$title\u00a0▾", style = type.titleSmall, textAlign = TextAlign.Center) }
        arrow("nextPeriod", "›", 1)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth.value / LocalDensity.current.fontScale < 320f
        val weekday = if (narrow) TextStyle.NARROW else TextStyle.SHORT
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(7) { index ->
                    Text(window.start.plusDays(index.toLong()).dayOfWeek.getDisplayName(weekday, locale),
                        Modifier.weight(1f), textAlign = TextAlign.Center, style = type.labelSmall,
                        color = colors.onSurfaceVariant)
                }
            }
            repeat(window.weeks) { week ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    repeat(7) { index ->
                        val offset = week * 7 + index
                        val date = window.start.plusDays(offset.toLong())
                        val count = counts.getOrNull(offset)
                        val active = window.day == date
                        val outside = window.monthly && date.month != window.anchor.month
                        val description = listOfNotNull(
                            date.format(fullDate), labels.getString("today").takeIf { date == today },
                            count?.let { countLabel + " · " + it },
                        ).joinToString(", ")
                        Surface(
                            selected = active, onClick = { change(window.select(date)) }, enabled = enabled && date >= earliest,
                            modifier = Modifier.weight(1f).semantics {
                                role = Role.Button
                                contentDescription = description
                            },
                            shape = MaterialTheme.shapes.small,
                            color = when {
                                active -> colors.primary
                                outside -> colors.surface
                                else -> colors.surfaceContainer
                            },
                            border = if (!active && date == today) BorderStroke(2.dp, colors.primary) else null,
                        ) {
                            Column(Modifier.heightIn(min = 52.dp).padding(vertical = 3.dp).clearAndSetSemantics {},
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center) {
                                Text(date.dayOfMonth.toString(), style = type.titleSmall,
                                    color = if (!active && outside) colors.onSurfaceVariant else LocalContentColor.current)
                                if (count != null && count > 0) {
                                    val tint = if (!window.history && date < today) colors.errorContainer else colors.primaryContainer
                                    Surface(shape = MaterialTheme.shapes.large, color = tint) {
                                        Text(if (count > 99) "99+" else count.toString(),
                                            Modifier.padding(horizontal = 4.dp), style = type.labelSmall)
                                    }
                                } else {
                                    Spacer(Modifier.height(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        val dayText = when {
            window.day != null -> window.day.format(fullDate)
            deadlinesOnly || window.history -> countLabel + " · " + if (counts.isEmpty()) "—" else counts.sum().toString()
            else -> labels.getString("allDays")
        }
        Text(dayText, Modifier.padding(vertical = 12.dp), style = type.titleSmall)
        if (window.day != null) {
            TextButton({ change(window.copy(day = null)) }, enabled = enabled) { Text(labels.getString("allDays")) }
        }
    }
    HorizontalDivider()
}
