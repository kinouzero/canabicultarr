package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.CareDose
import app.canabicultarr.engine.CareProduct
import app.canabicultarr.engine.MediaAction
import app.canabicultarr.engine.PhotoTarget
import org.json.JSONObject

@Composable
internal fun CareComposer(plant: PhotoTarget, labels: JSONObject, enabled: Boolean, record: (MediaAction, Boolean) -> Unit) {
    fun label(key: String) = labels.getString(key)
    var kind by remember { mutableStateOf("") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        fun toggle(key: String) { kind = if (key == kind) "" else key }
        if (plant.canMaintain) FilterChip(selected = kind == "maintenance", enabled = enabled,
            onClick = { toggle("maintenance") }, label = { Text(label("maintenance")) })
        if (plant.canWater) FilterChip(selected = kind == "watering", enabled = enabled,
            onClick = { toggle("watering") }, label = { Text(label("watering")) })
    }
    if (kind.isEmpty()) return
    key(kind) {
        var type by remember { mutableStateOf("") }
        var liters by remember { mutableStateOf(plant.waterLiters.orEmpty()) }
        var comment by remember { mutableStateOf("") }
        val choices = remember { mutableStateMapOf<String, CareDose>() }
        if (kind == "maintenance") {
            OutlinedTextField(type, { type = it }, Modifier.fillMaxWidth(), label = { Text(label("careType")) },
                enabled = enabled, singleLine = true)
        } else {
            OutlinedTextField(liters, { liters = it }, Modifier.fillMaxWidth(), label = { Text(label("waterLiters")) },
                enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            Text(label(if (plant.products.isEmpty()) "carePlain" else "careRecipe"), style = MaterialTheme.typography.bodySmall)
            plant.products.forEach { product ->
                key(product.id) {
                    Ingredient(product, choices[product.id], labels, enabled) { selection ->
                        if (selection == null) choices.remove(product.id) else choices[product.id] = selection
                    }
                }
            }
        }
        OutlinedTextField(comment, { comment = it }, Modifier.fillMaxWidth(), label = { Text(label("careComment")) },
            enabled = enabled, maxLines = 4)
        val ready = enabled && if (kind == "maintenance") type.isNotBlank() else choices.isEmpty() || liters.isNotBlank()
        fun action() = MediaAction(kind, plant.id, plant.version, maintenanceType = type.takeIf { kind == "maintenance" },
            liters = liters.takeIf { kind == "watering" }, comment = comment, products = choices.values.toList())
        Button(enabled = ready, onClick = { record(action(), false) }) { Text(label("careSave")) }
        if (plant.canAttach) {
            OutlinedButton(enabled = ready, onClick = { record(action(), true) }) { Text(label("careWithFile")) }
            Text(label("careFileHint"), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Ingredient(
    product: CareProduct, choice: CareDose?, labels: JSONObject, enabled: Boolean, change: (CareDose?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val none = labels.getString("careSkip")
    val place = product.balances.firstOrNull { it.id == choice?.balanceId }
    Box {
        OutlinedButton(enabled = enabled, onClick = { open = true }) { Text(product.name + " · " + (place?.name ?: none)) }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(none) }, onClick = { open = false; change(null) })
            product.balances.forEach { balance ->
                DropdownMenuItem(text = { Text(balance.name) }, onClick = {
                    open = false
                    change(CareDose(product.id, balance.id, choice?.dose ?: product.dose))
                })
            }
        }
    }
    if (choice != null) {
        OutlinedTextField(choice.dose, { change(CareDose(product.id, choice.balanceId, it)) }, Modifier.fillMaxWidth(),
            label = { Text(labels.getString("careDose") + " (" + product.unit + "/L)") },
            enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
    }
}
