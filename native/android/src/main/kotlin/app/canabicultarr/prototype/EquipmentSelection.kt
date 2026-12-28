package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.WorkspaceField
import org.json.JSONObject

internal val localEquipmentScreens = setOf(
    "assignPlant", "assignRoom", "assignZone", "assignSite", "detachPlant", "detachRoom", "detachZone",
    "enableEquipment", "disableEquipment",
)

private const val EQUIPMENT_LIMIT = 50

private fun WorkspaceField.isDevice() = kind == "toggle" && key != "confirm"

internal data class EquipmentSelection(
    val keys: Set<String> = emptySet(), val confirmed: Boolean = false, val overLimit: Boolean = false,
) : java.io.Serializable {
    fun checked(key: String) = if (key == "confirm") confirmed else key in keys

    fun resetConfirmation() = copy(confirmed = false, overLimit = false)

    fun canToggle(key: String) = key == "confirm" || checked(key) || keys.size < EQUIPMENT_LIMIT ||
        keys.any { it.substringBefore(':') == key.substringBefore(':') }

    fun change(key: String, checked: Boolean) = if (key == "confirm") copy(confirmed = checked)
        else select(setOf(key), checked)

    fun page(fields: List<WorkspaceField>, checked: Boolean) =
        select(fields.filter { it.isDevice() }.map { it.key }.toSet(), checked)

    private fun select(visible: Set<String>, checked: Boolean): EquipmentSelection {
        if (!checked) return EquipmentSelection(keys - visible)
        // Keep the original source token until the user explicitly selects that device again.
        val devices = visible.mapTo(mutableSetOf()) { it.substringBefore(':') }
        val next = keys.filterTo(mutableSetOf()) { it.substringBefore(':') !in devices } + visible
        return if (next.size > EQUIPMENT_LIMIT) copy(confirmed = false, overLimit = true) else EquipmentSelection(next)
    }

    fun ready(fields: List<WorkspaceField>) = !overLimit && keys.size in 1..EQUIPMENT_LIMIT &&
        fields.any { it.isDevice() } && (confirmed || fields.none { it.key == "confirm" })

    fun values(fields: List<WorkspaceField>) = buildMap {
        for (field in fields) put(field.key, checked(field.key).toString())
        for (key in this@EquipmentSelection.keys) put(key, "true")
    }
}

@Composable
internal fun EquipmentSelectionBar(
    labels: JSONObject, selection: EquipmentSelection, fields: List<WorkspaceField>, enabled: Boolean,
    update: (EquipmentSelection) -> Unit,
) {
    val visible = fields.filter { it.isDevice() }
    val onPage = visible.count { selection.checked(it.key) }
    val hidden = selection.keys.size - onPage
    val checked = visible.isNotEmpty() && onPage == visible.size
    val canSelectPage = enabled && visible.isNotEmpty() && (checked || !selection.page(fields, true).overLimit)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(labels.getString("selectedEquipment") + " · ${selection.keys.size} / $EQUIPMENT_LIMIT",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall)
        if (hidden > 0) Text(labels.getString("equipmentHiddenSelection") + " · $hidden",
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        if (selection.overLimit || selection.keys.size == EQUIPMENT_LIMIT || (enabled && visible.isNotEmpty() && !canSelectPage)) Text(labels.getString("equipmentSelectionLimit"),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Row(
                Modifier.heightIn(min = 48.dp).toggleable(checked, canSelectPage, Role.Checkbox) {
                    update(selection.page(fields, it))
                },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(checked, null, enabled = canSelectPage)
                Text(labels.getString("selectPage"), style = MaterialTheme.typography.labelLarge)
            }
            TextButton(onClick = { update(EquipmentSelection()) }, enabled = enabled && selection.keys.isNotEmpty()) {
                Text(labels.getString("clearEquipmentSelection"))
            }
        }
    }
}
