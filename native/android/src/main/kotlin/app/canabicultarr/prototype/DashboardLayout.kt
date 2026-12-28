package app.canabicultarr.prototype

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal object DashboardLayout {
    val gap = 12.dp
    val maxWidth = 1220.dp
    val minimumCardWidth = 300.dp
    val sidebarWidth = 240.dp
    val sidebarThreshold = 936.dp

    // Measure the usable row after navigation and content padding, including split-screen windows.
    fun cardWidth(width: Dp): Dp {
        val count = ((width + gap) / (minimumCardWidth + gap)).toInt().coerceAtLeast(1)
        return (width - gap * (count - 1)) / count
    }

    fun metricColumns(width: Dp, count: Int): Int {
        val capacity = ((width + gap) / 152.dp).toInt()
        return when {
            capacity >= count -> count.coerceAtLeast(1)
            count == 6 && capacity >= 3 -> 3
            capacity < 2 -> 1
            else -> 2
        }
    }
}

@Composable
internal fun WebIcon(
    name: String, modifier: Modifier = Modifier, size: Dp = 18.dp, tint: Color = LocalContentColor.current,
) {
    Icon(painterResource(webDrawable(name)), contentDescription = null, modifier.size(size), tint)
}

@Composable
internal fun DashboardIconButton(icon: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    IconButton(onClick = onClick, enabled = enabled, shape = MaterialTheme.shapes.medium) {
        Surface(
            color = colors.surfaceContainerHigh, shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Icon(painterResource(webDrawable(icon)), label, Modifier.size(40.dp).padding(10.dp),
                tint = colors.onSurface.copy(alpha = if (enabled) 1f else .38f))
        }
    }
}
