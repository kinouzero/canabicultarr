package app.canabicultarr.engine

import kotlinx.serialization.Serializable

@Serializable
data class BleChannel(val service: Int, val characteristic: Int, val kind: String, val unit: String)

// Match the server relay's standard GATT channels. Only these read-only characteristics are queried.
val bleChannels = listOf(
    BleChannel(0x181a, 0x2a6e, "temperature", "°C"),
    BleChannel(0x181a, 0x2a6f, "air_humidity", "%"),
    BleChannel(0x180f, 0x2a19, "battery", "%"),
)

fun decodeBleValue(characteristic: Int, bytes: ByteArray): Double? {
    if (characteristic == 0x2a19) {
        return bytes.singleOrNull()?.toInt()?.takeIf { it in 0..100 }?.toDouble()
    }
    if (bytes.size != 2) return null
    val word = (bytes[0].toInt() and 0xff) or ((bytes[1].toInt() and 0xff) shl 8)
    return when (characteristic) {
        0x2a6e -> word.toShort().toInt().takeIf { it >= -27315 }?.div(100.0)
        0x2a6f -> word.takeIf { it <= 10000 }?.div(100.0)
        else -> null
    }
}
