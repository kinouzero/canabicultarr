package app.canabicultarr.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BleSensorsTest {
    @Test
    fun decodesSignedLittleEndianTemperatureHumidityAndBattery() {
        val samples = mapOf(
            "temperature" to (byteArrayOf(0x85.toByte(), -1) to -1.23),
            "air_humidity" to (byteArrayOf(0x10, 0x27) to 100.0),
            "battery" to (byteArrayOf(0) to 0.0),
        )
        for (channel in bleChannels) {
            val (bytes, expected) = samples.getValue(channel.kind)
            assertEquals(expected, decodeBleValue(channel.characteristic, bytes))
        }
        assertEquals(23.45, decodeBleValue(0x2a6e, byteArrayOf(0x29, 0x09)))
        assertEquals(100.0, decodeBleValue(0x2a19, byteArrayOf(100)))
    }

    @Test
    fun rejectsInvalidLengthsSentinelsAndOtherCharacteristics() {
        assertNull(decodeBleValue(0x2a6e, byteArrayOf(0, -128)))
        assertNull(decodeBleValue(0x2a6f, byteArrayOf(0x11, 0x27)))
        assertNull(decodeBleValue(0x2a6f, byteArrayOf(-1, -1)))
        assertNull(decodeBleValue(0x2a19, byteArrayOf(101)))
        assertNull(decodeBleValue(0x2a19, byteArrayOf(42, 0)))
        assertNull(decodeBleValue(0x2a6e, byteArrayOf(1)))
        assertNull(decodeBleValue(0x2a6f, byteArrayOf(1, 0, 0)))
        assertNull(decodeBleValue(0x1234, byteArrayOf(0, 0)))
    }
}
