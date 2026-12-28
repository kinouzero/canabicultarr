package app.canabicultarr.prototype

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import java.util.Locale

// Match the web presets. In dark mode the web focus color is legible as a text button, too.
private class Swatches(canvas: Long, surface: Long, subtle: Long, border: Long, text: Long, muted: Long, accent: Long) {
    val canvas = Color(canvas)
    val surface = Color(surface)
    val subtle = Color(subtle)
    val border = Color(border)
    val text = Color(text)
    val muted = Color(muted)
    val accent = Color(accent)
}

private val botanicalLight = Swatches(0xFFF6F8F3, 0xFFFFFFFF, 0xFFF0F4E9, 0xFFDCE5D5, 0xFF2A4030, 0xFF617154, 0xFF607B45)
private val botanicalDark = Swatches(0xFF111812, 0xFF1B241D, 0xFF222E24, 0xFF364438, 0xFFE2EADE, 0xFFB1BFAA, 0xFF9BBF7F)

internal enum class NativePalette(
    val id: String, val label: String, private val light: Swatches = botanicalLight, private val dark: Swatches = botanicalDark,
) {
    Botanical("botanical", "paletteBotanical"),
    Ocean("ocean", "paletteOcean",
        Swatches(0xFFF2F7FB, 0xFFFFFFFF, 0xFFEAF2F9, 0xFFD0E0ED, 0xFF203B51, 0xFF526F85, 0xFF256C94),
        Swatches(0xFF0E1922, 0xFF172733, 0xFF203442, 0xFF365165, 0xFFE0EDF5, 0xFFA8C3D4, 0xFF7FBFE2)),
    Terracotta("terracotta", "paletteTerracotta",
        Swatches(0xFFFAF5F1, 0xFFFFFDFB, 0xFFF5EBE3, 0xFFE7D5C9, 0xFF51392F, 0xFF806457, 0xFFA65539),
        Swatches(0xFF211713, 0xFF2D211B, 0xFF3A2B23, 0xFF594237, 0xFFF3E6DC, 0xFFCCB2A0, 0xFFE8AC86)),
    Slate("slate", "paletteSlate",
        Swatches(0xFFF4F5F7, 0xFFFFFFFF, 0xFFECEFF3, 0xFFD8DDE5, 0xFF293443, 0xFF5B697D, 0xFF586681),
        Swatches(0xFF141820, 0xFF1E2530, 0xFF293341, 0xFF3E4B5E, 0xFFE6EBF3, 0xFFB3BFD0, 0xFFA3B8DB)),
    Custom("custom", "paletteCustom");

    private fun swatches(isDark: Boolean) = if (isDark) dark else light

    fun accent(isDark: Boolean, custom: CustomPalette) =
        if (this == Custom) custom.tones(isDark).accent else swatches(isDark).accent

    fun colors(isDark: Boolean, custom: CustomPalette = CustomPalette.default): ColorScheme = with(swatches(isDark)) {
        if (this@NativePalette == Custom) return@with custom.tones(isDark).scheme()
        val base = if (isDark) darkColorScheme() else lightColorScheme()
        val primary = if (isDark) accent else lerp(accent, text, .3f)
        val onAccent = if (isDark) canvas else Color.White
        val container = lerp(subtle, accent, if (isDark) .16f else .09f)
        val secondary = lerp(muted, text, .35f)
        base.copy(
            primary = primary, onPrimary = onAccent, surfaceTint = primary,
            primaryContainer = container, onPrimaryContainer = text,
            secondary = secondary, onSecondary = onAccent, secondaryContainer = subtle, onSecondaryContainer = text,
            tertiary = if (isDark) Color(0xFFA1C8EF) else Color(0xFF356D9D),
            background = canvas, onBackground = text, surface = surface, onSurface = text,
            surfaceContainerLowest = if (isDark) canvas else surface,
            surfaceContainerLow = lerp(surface, subtle, .5f), surfaceContainer = subtle,
            surfaceContainerHigh = lerp(subtle, border, .25f), surfaceContainerHighest = lerp(subtle, border, .5f),
            surfaceVariant = subtle, onSurfaceVariant = secondary, outline = muted, outlineVariant = border,
            inverseSurface = text, inverseOnSurface = canvas, inversePrimary = swatches(!isDark).accent,
            error = if (isDark) Color(0xFFF3A5A0) else Color(0xFFB34545), onError = onAccent,
        )
    }
}

internal class CustomPalette(val light: PaletteTones, val dark: PaletteTones) {
    fun tones(isDark: Boolean) = if (isDark) dark else light
    val codes = light.codes + dark.codes

    companion object {
        val default = CustomPalette(
            PaletteTones.parse(false, botanicalLight.codes())!!,
            PaletteTones.parse(true, botanicalDark.codes())!!,
        )

        fun restore(saved: String?): CustomPalette {
            val codes = saved?.split(',') ?: return default
            if (codes.size != 6) return default
            return CustomPalette(
                PaletteTones.parse(false, codes.take(3)) ?: return default,
                PaletteTones.parse(true, codes.drop(3)) ?: return default,
            )
        }

        private fun Swatches.codes() = listOf(accent, canvas, surface).map {
            "%06X".format(Locale.ROOT, it.toArgb() and 0xffffff)
        }
    }
}

private val hexColor = Regex("[0-9A-Fa-f]{6}")
internal fun String.paletteColor(): Color? =
    if (matches(hexColor)) Color(0xff000000 or toLong(16)) else null

internal fun Color.validBackground(dark: Boolean) = if (dark) luminance() <= .08f else luminance() >= .65f

internal class PaletteTones private constructor(val dark: Boolean, val codes: List<String>) {
    val accent = codes[0].paletteColor()!!
    private val canvas = codes[1].paletteColor()!!
    private val surface = codes[2].paletteColor()!!

    companion object {
        fun parse(dark: Boolean, codes: List<String>): PaletteTones? {
            if (codes.size != 3 || !codes.all { it.matches(hexColor) }) return null
            val tones = PaletteTones(dark, codes.map { it.uppercase(Locale.ROOT) })
            return tones.takeIf {
                it.canvas.validBackground(dark) && it.surface.validBackground(dark)
            }
        }
    }

    fun scheme(): ColorScheme {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        val ink = if (dark) Color.White else Color.Black
        val onAccent = if (dark) Color.Black else Color.White
        val subtle = lerp(surface, ink, .05f)
        val raised = lerp(surface, ink, .10f)
        val selected = lerp(surface, accent, .12f)
        // Keep the entered hue whenever possible, including on selected and raised controls.
        val backgrounds = listOf(canvas, surface, subtle, raised, selected, onAccent).map { it.luminance() + .05f }
        fun readable(source: Color, minimum: Float = 4.5f): Color {
            for (step in 0..15) {
                val candidate = if (step == 0) source else lerp(source, ink, step / 16f)
                val value = candidate.luminance() + .05f
                if (backgrounds.all { maxOf(it, value) / minOf(it, value) >= minimum }) return candidate
            }
            return ink
        }
        val text = readable(lerp(surface, ink, .94f))
        val muted = readable(lerp(surface, ink, .72f))
        val primary = readable(accent)
        return base.copy(
            primary = primary, onPrimary = onAccent, surfaceTint = primary,
            primaryContainer = selected, onPrimaryContainer = text,
            secondary = muted, onSecondary = onAccent, secondaryContainer = subtle, onSecondaryContainer = text,
            tertiary = readable(base.tertiary), onTertiary = onAccent,
            background = canvas, onBackground = text, surface = surface, onSurface = text,
            surfaceContainerLowest = surface, surfaceContainerLow = lerp(surface, subtle, .5f),
            surfaceContainer = subtle, surfaceContainerHigh = lerp(subtle, raised, .5f), surfaceContainerHighest = raised,
            surfaceVariant = subtle, onSurfaceVariant = muted, outline = readable(lerp(surface, ink, .5f), 3f),
            outlineVariant = lerp(surface, ink, .26f), inverseSurface = ink, inverseOnSurface = canvas, inversePrimary = canvas,
            error = readable(base.error), onError = onAccent,
        )
    }
}
