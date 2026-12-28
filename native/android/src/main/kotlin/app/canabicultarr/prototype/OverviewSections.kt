package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.WorkspaceOption
import org.json.JSONObject

@Composable
internal fun OverviewSections(
    options: List<WorkspaceOption>, labels: JSONObject, value: String, enabled: Boolean, change: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val defaults = options.joinToString(",") { it.value }
    val names = options.associate { it.value to it.displayName(labels) }
    val order = value.ifEmpty { defaults }.split(',')
    fun update(edit: MutableList<String>.() -> Unit) {
        change(order.toMutableList().apply(edit).joinToString(","))
    }

    Text(labels.getString("overviewHint"), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton({ change(defaults) }, enabled = enabled && value != defaults) {
            Text(labels.getString("restoreDefaults"))
        }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        order.forEachIndexed { index, token ->
            val id = token.removePrefix("-")
            val name = names[id] ?: return@forEachIndexed
            val visible = token == id
            key(id) {
                if (index != 0) HorizontalDivider(color = colors.outlineVariant)
                Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).heightIn(min = 48.dp).toggleable(visible, enabled, Role.Switch) {
                        update { this[index] = if (it) id else "-$id" }
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Switch(visible, null, enabled = enabled)
                        Text(name, style = MaterialTheme.typography.titleSmall,
                            color = if (visible) colors.onSurface else colors.onSurfaceVariant)
                    }
                    @Composable fun move(step: Int, label: String, arrow: String) {
                        val target = index + step
                        IconButton({ update { add(target, removeAt(index)) } }, enabled = enabled && target in order.indices) {
                            Text(arrow, Modifier.clearAndSetSemantics {
                                contentDescription = labels.getString(label) + " · " + name
                            }, style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                    move(-1, "moveUp", "↑")
                    move(1, "moveDown", "↓")
                }
            }
        }
    }
}
