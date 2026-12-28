package app.canabicultarr.prototype

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import app.canabicultarr.engine.ImageSample
import app.canabicultarr.engine.inspectImage
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val EDGE = 1280

// Decode near the target size before allocating the analysis buffer, even for panoramic photos.
internal fun decodeToolPhoto(bytes: ByteArray): Bitmap {
    val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val (w, h) = dimensions(info.size.width, info.size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(srgb)
            decoder.setTargetSize(w, h)
        }
    }
    return decodeToolPhotoWithBitmapFactory(bytes, srgb)
}

internal fun decodeToolPhotoWithBitmapFactory(
    bytes: ByteArray, srgb: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB), edge: Int = EDGE,
): Bitmap = decodeScaledPhoto(edge, srgb, { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }) {
    ExifInterface(bytes.inputStream())
}

internal fun decodeFilePreview(path: String, edge: Int): Bitmap =
    decodeScaledPhoto(edge, ColorSpace.get(ColorSpace.Named.SRGB), { BitmapFactory.decodeFile(path, it) }) {
        ExifInterface(path)
    }

private fun decodeScaledPhoto(
    edge: Int, srgb: ColorSpace, decode: (BitmapFactory.Options) -> Bitmap?, metadata: () -> ExifInterface,
): Bitmap {
    require(edge in 1..EDGE)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
    decode(options)
    val (w, h) = dimensions(options.outWidth, options.outHeight, edge)
    val longest = maxOf(options.outWidth, options.outHeight)
    while (longest / options.inSampleSize >= 2 * edge) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    options.inPreferredColorSpace = srgb
    val scaled = requireNotNull(decode(options)).scale(w, h)
    // BitmapFactory does not apply EXIF orientation.
    val orientation = try {
        metadata().getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: IOException) {
        return scaled
    }
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
        ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.setRotate(if (orientation == ExifInterface.ORIENTATION_TRANSPOSE) 90f else -90f)
            matrix.postScale(-1f, 1f)
        }
        else -> return scaled
    }
    return Bitmap.createBitmap(scaled, 0, 0, w, h, matrix, true)
}

private fun dimensions(width: Int, height: Int, edge: Int = EDGE): Pair<Int, Int> {
    require(width in 1..65535 && height in 1..65535)
    val ratio = (edge.toDouble() / maxOf(width, height)).coerceAtMost(1.0)
    return (width * ratio).roundToInt().coerceAtLeast(1) to (height * ratio).roundToInt().coerceAtLeast(1)
}

internal fun Bitmap.fitPhoto(rotation: Int): Bitmap {
    val (w, h) = dimensions(width, height)
    val scaled = scale(w, h)
    if (rotation == 0) return scaled
    val matrix = Matrix().apply { setRotate(rotation.toFloat()) }
    return Bitmap.createBitmap(scaled, 0, 0, w, h, matrix, true)
}

internal fun Bitmap.inspectTrichomes(): ImageSample {
    require(width in 1..EDGE && height in 1..EDGE)
    val rgba = ByteArray(width * height * 4)
    val row = IntArray(width)
    var offset = 0
    // Android exposes ARGB integers. Neither native byte order nor bitmap stride is part of the engine contract.
    for (y in 0 until height) {
        getPixels(row, 0, width, 0, y, width, 1)
        for (pixel in row) {
            rgba[offset++] = (pixel ushr 16).toByte()
            rgba[offset++] = (pixel ushr 8).toByte()
            rgba[offset++] = pixel.toByte()
            rgba[offset++] = (pixel ushr 24).toByte()
        }
    }
    return inspectImage(rgba, width, height, analyzeHeads = true)
}
