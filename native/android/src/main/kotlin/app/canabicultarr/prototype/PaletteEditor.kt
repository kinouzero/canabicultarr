package app.canabicultarr.prototype

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PaletteEditor(labels: JSONObject, appearance: NativeAppearance, close: () -> Unit) {
    var draft by rememberSaveable { mutableStateOf(appearance.custom.codes) }
    val darkMode = MaterialTheme.colorScheme.surface.luminance() < .5f
    var dark by rememberSaveable { mutableStateOf(darkMode) }
    val lightTones = remember(draft) { PaletteTones.parse(false, draft.take(3)) }
    val darkTones = remember(draft) { PaletteTones.parse(true, draft.drop(3)) }
    val tones = if (dark) darkTones else lightTones
    val modes = listOf("themeLight", "themeDark")
    AlertDialog(
        onDismissRequest = close,
        title = { Text(labels.getString("paletteEdit")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, key ->
                        SegmentedButton(
                            selected = dark == (index == 1), shape = SegmentedButtonDefaults.itemShape(index, 2),
                            onClick = { dark = index == 1 },
                        ) { Text(labels.getString(key)) }
                    }
                }
                val offset = if (dark) 3 else 0
                key(dark) {
                    listOf("paletteAccent", "paletteCanvas", "paletteSurface").forEachIndexed { index, key ->
                        val code = draft[offset + index]
                        val color = code.paletteColor()
                        val invalid = when {
                            color == null -> labels.getString("paletteInvalid")
                            index != 0 && !color.validBackground(dark) -> labels.getString("paletteContrast")
                            else -> null
                        }
                        OutlinedTextField(
                            value = code, onValueChange = { input ->
                                val next = input.trim().removePrefix("#").take(7)
                                draft = draft.mapIndexed { i, old -> if (i == offset + index) next else old }
                            },
                            modifier = Modifier.fillMaxWidth().semantics { if (invalid != null) error(invalid) },
                            label = { Text(labels.getString(key)) }, prefix = { Text("#") },
                            trailingIcon = {
                                if (color != null) Surface(Modifier.size(28.dp), shape = MaterialTheme.shapes.small,
                                    color = color, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {}
                            },
                            singleLine = true, isError = invalid != null,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters,
                                autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii,
                                imeAction = if (index == 2) ImeAction.Done else ImeAction.Next),
                        )
                    }
                }
                if (tones != null) PalettePreview(labels, tones)
                if (lightTones == null || darkTones == null) {
                    val failed = if (tones == null) dark else !dark
                    val codes = if (failed) draft.drop(3) else draft.take(3)
                    val issue = if (codes.any { it.paletteColor() == null }) "paletteInvalid" else "paletteContrast"
                    Text(labels.getString(modes[if (failed) 1 else 0]) + " · " + labels.getString(issue),
                        color = MaterialTheme.colorScheme.error)
                } else Text(labels.getString("paletteHint"))
                TextButton(onClick = { draft = CustomPalette.default.codes }) { Text(labels.getString("paletteReset")) }
            }
        },
        confirmButton = {
            Button(enabled = lightTones != null && darkTones != null, onClick = {
                if (lightTones != null && darkTones != null) {
                    appearance.savePalette(CustomPalette(lightTones, darkTones))
                    close()
                }
            }) { Text(labels.getString("save")) }
        },
        dismissButton = { TextButton(close) { Text(labels.getString("cancel")) } },
    )
}

@Composable
private fun PalettePreview(labels: JSONObject, tones: PaletteTones) {
    val colors = remember(tones) { tones.scheme() }
    Surface(color = colors.background, contentColor = colors.onBackground, shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(labels.getString("palettePreview"), style = MaterialTheme.typography.labelLarge)
            Surface(color = colors.surface, shape = MaterialTheme.shapes.small) {
                Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(labels.getString("paletteSurface"), Modifier.weight(1f), color = colors.onSurface)
                    Surface(color = colors.primary, contentColor = colors.onPrimary, shape = MaterialTheme.shapes.medium) {
                        Text(labels.getString("paletteAccent"), Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                    }
                }
            }
        }
    }
}
