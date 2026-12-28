package app.canabicultarr.prototype

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import app.canabicultarr.engine.NativeUpdate
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private suspend fun checkManualUpdate() = coroutineScope {
    val versions = ConcurrentLinkedQueue<String>()
    val reply = CompletableDeferred<NativeUpdate>()
    val updates = NativeUpdateCheck("1.0.0") { version ->
        versions.add(version)
        if (versions.size > 1) throw java.io.IOException()
        reply.await()
    }
    check(versions.isEmpty() && !updates.checking && updates.result == null)
    val first = launch(start = CoroutineStart.UNDISPATCHED) { updates.request() }
    check(updates.checking)
    updates.request()
    val available = NativeUpdate("serverAboutAvailable", "1.1.0")
    reply.complete(available)
    first.join()
    check(!updates.checking && updates.result == available && versions.toList() == listOf("1.0.0"))
    updates.request()
    check(!updates.checking && updates.result == NativeUpdate("serverAboutUnavailable"))
    val missing = NativeUpdateCheck("") { error("Unexpected lookup") }
    missing.request()
    check(missing.result == NativeUpdate("serverAboutUnknown"))
}

internal suspend fun checkNativePreferences(context: Context) {
    checkManualUpdate()
    check(CustomPalette.default.codes == listOf("607B45", "F6F8F3", "FFFFFF", "9BBF7F", "111812", "1B241D"))
    val custom = CustomPalette(
        checkNotNull(PaletteTones.parse(false, listOf("ffffff", "D4D4D4", "FFF2E5"))),
        checkNotNull(PaletteTones.parse(true, listOf("000000", "4F4F4F", "121621"))),
    )
    check(PaletteTones.parse(false, listOf("DDDDDD", "D2D2D2", "FFFFFF")) == null)
    check(PaletteTones.parse(true, listOf("FFFFFF", "000000", "515151")) == null)
    for (invalid in listOf("abcf", "+00123", "ABCDEX", "12345678")) {
        check(PaletteTones.parse(false, listOf(invalid, "FFFFFF", "FFFFFF")) == null)
    }
    val preferences = "appearance-instrumentation"
    val system = context.resources.configuration.locales[0]
    val processLocale = Locale.getDefault()
    val storage = context.getSharedPreferences(preferences, Context.MODE_PRIVATE)
    try {
        check(storage.edit().clear().putBoolean("openServer", true).commit())
        val initial = NativeAppearance(storage)
        check(initial.language.resolve(system) == system)
        check(initial.palette == NativePalette.Botanical && initial.mode == "themeSystem")
        initial.chooseLanguage(NativeLanguage.French)
        initial.choosePalette(NativePalette.Ocean)
        initial.choose("themeDark")

        val restored = NativeAppearance(storage)
        check(restored.palette == NativePalette.Ocean && restored.mode == "themeDark")
        val french = restored.language.resolve(Locale.US)
        check("1.5".displayHarvestWeight(french) == "1,5")
        restored.chooseLanguage(NativeLanguage.English)
        val english = NativeAppearance(storage).language.resolve(Locale.FRANCE)
        check("1.5".displayHarvestWeight(english) == "1.5")
        check(context.appLabels(english).getString("modeTitle") != context.appLabels(french).getString("modeTitle"))
        restored.chooseLanguage(NativeLanguage.System)
        check(NativeAppearance(storage).language.resolve(Locale.CANADA_FRENCH) == Locale.CANADA_FRENCH)
        restored.savePalette(custom)
        check(restored.palette == NativePalette.Custom && restored.custom.light.accent == Color.White)
        val edited = NativeAppearance(storage)
        check(edited.palette == NativePalette.Custom && edited.custom.codes == custom.codes)
        edited.choosePalette(NativePalette.Terracotta)
        val preset = NativeAppearance(storage)
        check(preset.palette == NativePalette.Terracotta && preset.custom.codes == custom.codes)
        preset.choosePalette(NativePalette.Custom)
        check(preset.palette.colors(true, preset.custom).surface.toArgb() == Color(0xFF121621).toArgb())
        check(storage.edit().putString("customPalette", "broken").commit())
        check(NativeAppearance(storage).custom.codes == CustomPalette.default.codes)
        check(storage.getBoolean("openServer", false))
        check(Locale.getDefault() == processLocale && context.resources.configuration.locales[0] == system)
    } finally {
        context.deleteSharedPreferences(preferences)
    }

    fun readable(text: Color, background: Color) {
        val a = text.luminance() + .05f
        val b = background.luminance() + .05f
        check(maxOf(a, b) / minOf(a, b) >= 4.5f)
    }
    for (dark in listOf(false, true)) {
        with(NativePalette.Custom.colors(dark, custom)) {
            for (canvas in listOf(background, surface, surfaceContainerHighest, primaryContainer)) {
                readable(primary, canvas)
                readable(onSurface, canvas)
                readable(onSurfaceVariant, canvas)
                readable(error, canvas)
            }
            readable(onPrimary, primary)
            check(primary != custom.tones(dark).accent)
        }
    }
    for (palette in NativePalette.entries) for (dark in listOf(false, true)) {
        with(palette.colors(dark)) {
            readable(onBackground, background)
            readable(onSurface, surface)
            readable(onSurfaceVariant, surfaceContainer)
            readable(primary, surface)
            readable(onPrimary, primary)
            readable(onPrimaryContainer, primaryContainer)
        }
    }
}
