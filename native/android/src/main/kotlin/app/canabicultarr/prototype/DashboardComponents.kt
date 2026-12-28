package app.canabicultarr.prototype

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.time.Instant
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Date
import org.json.JSONObject

@Composable
internal fun dashboardCells(): GridCells =
    if (LocalConfiguration.current.smallestScreenWidthDp < 600 || LocalDensity.current.fontScale > 1.3f) GridCells.Fixed(1)
    else GridCells.Adaptive(DashboardLayout.minimumCardWidth)

@Composable
internal fun RowScope.DashboardSearch(
    title: String, search: String, clear: String, reset: (() -> Unit)?, placeholder: String = title,
    enabled: Boolean = true, change: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        search, change, Modifier.weight(1f).semantics { contentDescription = title }, singleLine = true, enabled = enabled,
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) },
        shape = MaterialTheme.shapes.medium, leadingIcon = { WebIcon("search") },
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            unfocusedContainerColor = MaterialTheme.colorScheme.surface, focusedContainerColor = MaterialTheme.colorScheme.surface),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        trailingIcon = if (reset == null) null else {
            { IconButton(onClick = reset, enabled = enabled, modifier = Modifier.semantics { contentDescription = clear }) { WebIcon("close") } }
        },
    )
}

@Composable
internal fun CatalogPager(labels: JSONObject, page: Int, hasNext: Boolean, enabled: Boolean, turn: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        DashboardIconButton("chevronLeft", labels.getString("previous"), enabled && page > 1) { turn(-1) }
        Text(page.toString(), Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelLarge)
        DashboardIconButton("chevronRight", labels.getString("next"), enabled && hasNext) { turn(1) }
    }
}

@Composable
internal fun CatalogSort(
    title: String, values: Map<String, String>, selected: String, wide: Boolean, choose: (String) -> Unit,
) {
    Box(Modifier.semantics { stateDescription = values.getValue(selected) }) {
        var expanded by remember { mutableStateOf(false) }
        if (wide) {
            FilledTonalButton({ expanded = true }, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.semantics { contentDescription = title }) {
                WebIcon("filters")
                Text(values.getValue(selected), Modifier.padding(horizontal = 8.dp))
                WebIcon("chevron", size = 14.dp)
            }
        } else DashboardIconButton("filters", title) { expanded = true }
        CatalogChoices(expanded, { expanded = false }, values, selected, choose)
    }
}

@Composable
internal fun CatalogChoices(
    expanded: Boolean, dismiss: () -> Unit, values: Map<String, String>, selected: String, choose: (String) -> Unit,
) {
    DropdownMenu(expanded, dismiss) {
        values.forEach { (key, text) ->
            DropdownMenuItem(text = { Text(text) },
                modifier = Modifier.semantics { this.selected = key == selected },
                onClick = { dismiss(); choose(key) },
                trailingIcon = if (key == selected) { { WebIcon("check") } } else null)
        }
    }
}

internal val ColorScheme.warningTint: Color
    get() = if (surface.luminance() < .5f) Color(0xFFFFB776) else Color(0xFFA1440F)

// As on the web, urgency uses elapsed time, independently of local calendar boundaries.
internal fun isUrgent(dueAt: Long, clock: ZonedDateTime) =
    ChronoUnit.DAYS.between(Instant.ofEpochMilli(dueAt), clock.toInstant()) >= 3

internal fun ColorScheme.dueAccent(dueAt: Long?, clock: ZonedDateTime): Color? = when {
    dueAt == null || Instant.ofEpochMilli(dueAt).isAfter(clock.toInstant()) -> null
    isUrgent(dueAt, clock) -> error
    else -> warningTint
}

internal fun ColorScheme.actionTint(icon: String) = when (icon) {
    "water" -> tertiary
    "scissors" -> warningTint
    "edit" -> if (surface.luminance() < .5f) Color(0xFFDEAAF8) else Color(0xFF852CA9)
    "trash", "archive" -> error
    else -> primary
}

@Composable
internal fun PlantActionButton(icon: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val tint = MaterialTheme.colorScheme.actionTint(icon).copy(alpha = if (enabled) 1f else .38f)
    IconButton(onClick = onClick, enabled = enabled, shape = MaterialTheme.shapes.medium,
        modifier = Modifier.semantics { contentDescription = label }) {
        Surface(color = tint.copy(alpha = .09f), shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, tint.copy(alpha = .32f))) {
            WebIcon(icon, Modifier.padding(10.dp), size = 20.dp, tint = tint)
        }
    }
}

internal data class DashboardMetric(
    val title: String, val icon: String, val value: String, val selected: Boolean = false,
    val onClick: (() -> Unit)? = null,
)

@Composable
internal fun DashboardMetrics(metrics: List<DashboardMetric>) {
    if (metrics.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val gap = DashboardLayout.gap
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = DashboardLayout.metricColumns(width, metrics.size)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            metrics.chunked(columns).forEach { group ->
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    group.forEach { metric ->
                        val active = metric.selected
                        val tint = when (metric.icon) {
                            "clock" -> colors.tertiary
                            "bell" -> colors.error
                            "archive" -> colors.secondary
                            else -> colors.primary
                        }
                        val action = metric.onClick?.let { Modifier.clickable(role = Role.Button, onClick = it) } ?: Modifier
                        Surface(
                            Modifier.weight(1f).fillMaxHeight().heightIn(min = 68.dp),
                            color = if (active) colors.primaryContainer else colors.surface,
                            border = BorderStroke(1.dp, if (active) colors.primary else colors.outlineVariant),
                            shape = MaterialTheme.shapes.large,
                        ) {
                            Row(action.semantics(mergeDescendants = true) { selected = active }.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                Box(Modifier.size(32.dp).background(if (active) colors.primary else tint.copy(alpha = .12f),
                                    MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
                                    WebIcon(metric.icon, tint = if (active) colors.onPrimary else tint)
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(metric.title, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                    Text(metric.value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
internal fun DashboardRecordName(name: String, id: String, modifier: Modifier = Modifier, arrow: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (id.isNotBlank()) Text("#" + id.take(8), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (arrow) WebIcon("arrow", tint = colors.primary)
    }
}

@Composable
internal fun DashboardDisclosure(
    labels: JSONObject, title: String, icon: String, count: String?, expanded: Boolean, toggle: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (toggle == null) Modifier else Modifier.clickable(
        role = Role.Button, onClickLabel = labels.getString(if (expanded) "collapse" else "expand"), onClick = toggle,
    ).semantics {
        if (expanded) collapse { toggle(); true } else expand { toggle(); true }
    }
    Surface(modifier = Modifier.fillMaxWidth(), color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant), shape = MaterialTheme.shapes.medium) {
        Row(action.semantics(mergeDescendants = true) { heading() }
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            WebIcon(icon, tint = colors.primary)
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall)
                if (count != null) Text(count, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
            WebIcon("chevronRight", Modifier.rotate(if (expanded) 90f else 0f), size = 16.dp,
                tint = if (toggle == null) colors.outline else colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun DashboardGallery(count: Int, key: (Int) -> String, content: @Composable (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val phone = LocalConfiguration.current.smallestScreenWidthDp < 600
        val density = LocalDensity.current
        val width = if (phone || density.fontScale > 1.3f) maxWidth else DashboardLayout.cardWidth(maxWidth)
        val pages = rememberPagerState { count }
        // Anchor swipes to the tallest measured card but allow it to shrink after its channels close.
        val heights = remember(List(count, key), width, density) { mutableStateMapOf<Int, Int>() }
        val tallest = heights.values.maxOrNull() ?: 0
        HorizontalPager(
            modifier = Modifier.fillMaxWidth().heightIn(min = with(density) { tallest.toDp() }),
            state = pages, pageSize = PageSize.Fixed(width), pageSpacing = DashboardLayout.gap,
            verticalAlignment = Alignment.Top, key = key,
        ) { index ->
            Box(Modifier.fillMaxWidth().onSizeChanged { heights[index] = it.height }) { content(index) }
        }
    }
}

// The engine uses stage symbols so clients without the vector catalog can still display them.
private val iconNames = mapOf(
    "🌰" to "seed", "🌱" to "sprout", "🌿" to "leaf", "🌸" to "flower", "🪴" to "pot",
    "✂️" to "scissors", "🧺" to "harvest", "👕" to "hanger", "🗄️" to "rack", "🫙" to "jar",
    "⏳" to "hourglass", "📦" to "archive", "🕒" to "clock", "💧" to "water", "💦" to "humidity",
    "💡" to "light", "🌀" to "fan", "🚰" to "pump", "📡" to "sensor", "🗃️" to "box",
    "📷" to "camera", "📓" to "journal", "💬" to "message", "🔔" to "bell", "🔄" to "refresh", "➡️" to "arrow",
)

internal fun stageIcon(key: String, custom: String? = null) =
    iconNames[custom] ?: custom?.takeIf { it in iconNames.values } ?: when (key) {
        "planned" -> "clock"
        "sowing" -> "seed"
        "germination", "cutting" -> "sprout"
        "growth" -> "leaf"
        "flowering" -> "flower"
        "hanging_drying" -> "hanger"
        "rack_drying" -> "rack"
        "curing" -> "jar"
        "maturation" -> "hourglass"
        "archived" -> "archive"
        "flush" -> "water"
        else -> "refresh"
    }

internal fun ZonedDateTime.stageDaySince(started: Long): Long =
    ChronoUnit.DAYS.between(Instant.ofEpochMilli(started).atZone(zone).toLocalDate(), toLocalDate()).coerceAtLeast(0) + 1

internal fun JSONObject.stageAge(day: Long, includeWeek: Boolean): String =
    getString(if (includeWeek) "connectedStageAge" else "connectedStageDay")
        .replace("{week}", ((day - 1) / 7 + 1).toString()).replace("{day}", day.toString())

@Composable
internal fun DashboardStage(
    labels: JSONObject, clock: ZonedDateTime, title: String, started: Long?, due: Long?, lastWatering: Long?,
    stageDay: Int? = null, icon: String? = null,
) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val overdue = due?.let { labels.overdueLabel(it, clock) }
    val day = stageDay?.toLong() ?: started?.let(clock::stageDaySince)
    val duration = if (started != null && due != null && due > started)
        Math.round((due.toDouble() - started) / 86_400_000).takeIf { it > 0 } else null
    val accent = colors.dueAccent(due, clock) ?: colors.primary
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) WebIcon(icon, size = 16.dp, tint = accent)
            Text(title, style = type.titleSmall, color = accent)
        }
        if (day != null) {
            val age = labels.stageAge(day, includeWeek = duration != null)
            Text(if (duration == null) age else "$age / $duration", style = type.labelMedium)
        }
    }
    if (day != null && duration != null) {
        LinearProgressIndicator(progress = { (day.toFloat() / duration).coerceAtMost(1f) },
            modifier = Modifier.fillMaxWidth(), color = accent)
    }
    if (due != null || lastWatering != null) {
        val date = rememberLocaleFormat { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, it) }
        Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, MaterialTheme.shapes.small).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            @Composable fun line(icon: String, title: String, at: Long, late: Boolean = false) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        WebIcon(icon, size = 14.dp, tint = colors.onSurfaceVariant)
                        Text(title, style = type.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Text(date.format(Date(at)), style = type.labelMedium, color = if (late) accent else colors.onSurface)
                }
            }
            if (due != null) line("calendar", overdue ?: labels.getString("stageDue"), due, overdue != null)
            lastWatering?.let { line("water", labels.getString("connectedLastWatering"), it) }
        }
    }
}
