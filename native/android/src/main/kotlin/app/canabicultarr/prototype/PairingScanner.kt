package app.canabicultarr.prototype

import androidx.camera.core.ImageProxy
import androidx.compose.runtime.*
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

@Composable
internal fun PairingScanner(onResult: (String?) -> Unit) {
    val reader = remember { QRCodeReader() }
    CameraPreview(analyze = { frame -> readCode(reader, frame) }, onResult = onResult)
}

// Decode only the luminance plane. Camera frames stay in memory and never leave the device.
private fun readCode(reader: QRCodeReader, frame: ImageProxy): String? {
    val y = frame.planes.firstOrNull() ?: return null
    if (y.pixelStride != 1 || y.rowStride < frame.width) return null
    val buffer = y.buffer.duplicate()
    val size = (frame.height - 1) * y.rowStride + frame.width
    if (buffer.remaining() < size) return null
    val data = ByteArray(y.rowStride * frame.height)
    buffer.get(data, 0, size)
    val pixels = PlanarYUVLuminanceSource(data, y.rowStride, frame.height, 0, 0, frame.width, frame.height, false)
    return try {
        reader.decode(BinaryBitmap(HybridBinarizer(pixels))).text
    } catch (_: ReaderException) {
        null
    } finally {
        reader.reset()
    }
}
