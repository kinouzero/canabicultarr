package app.canabicultarr.engine

import kotlinx.serialization.Serializable

@Serializable
data class ImageMarker(val x: Int, val y: Int, val radius: Int, val rgb: Int)

@Serializable
data class ImageSample(
    val level: Double = 0.0, val issue: String = "",
    val clear: Int = 0, val milky: Int = 0, val amber: Int = 0, val unknown: Int = 0,
    val stage: String = "", val quality: String = "",
    val heads: List<ImageMarker> = emptyList(),
)

internal fun validImageSize(width: Int, height: Int, size: Int) =
    width in 1..1280 && height in 1..1280 && size == width * height * 4

/** Analyze a bounded, row-major RGBA8 buffer without accessing a profile or retaining the image. */
fun inspectImage(rgba: ByteArray, width: Int, height: Int, analyzeHeads: Boolean): ImageSample {
    require(analyzeHeads) { "Ambient light requires a sensor" }
    require(validImageSize(width, height, rgba.size))
    return inspectShapes(rgba, width, height)
}

/** Estimate PPFD only from illuminance and a paired reference under the same light source. */
fun estimateLight(signal: Double, baseline: Double, reference: Double): Double {
    if (!signal.isFinite() || signal < 0 || !baseline.isFinite() || baseline <= 0 ||
        !reference.isFinite() || reference <= 0) return Double.NaN
    val value = reference * (signal / baseline)
    return if (value.isFinite()) value else Double.NaN
}

internal fun ByteArray.channel(index: Int) = this[index].toInt() and 255
