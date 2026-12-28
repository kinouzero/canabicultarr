package app.canabicultarr.engine

import kotlin.math.hypot
import kotlin.test.*

class ImageSampleTest {
    @Test fun invalidShapesAndExposureNeverProduceAConfidentReading() {
        for (size in listOf(0, -1, 1281, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { inspectImage(byteArrayOf(), size, size, true) }
        }
        assertFailsWith<IllegalArgumentException> { inspectImage(ByteArray(15), 2, 2, false) }
        for (shade in listOf(0, 128, 255)) {
            assertFailsWith<IllegalArgumentException> { inspectImage(ByteArray(400) { shade.toByte() }, 10, 10, false) }
        }
        assertEquals("photoExposure", inspectImage(ByteArray(64), 4, 4, true).issue)
        assertEquals("photoBlur", inspectImage(ByteArray(64) { 120 }, 4, 4, true).issue)
    }

    @Test fun referenceEstimatesRejectBadSignalsAndOverflow() {
        assertEquals(125.0, estimateLight(0.25, 0.5, 250.0))
        assertEquals(30.0, estimateLight(0.25, 0.5, 60.0))
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 0.0)) {
            assertTrue(estimateLight(0.2, invalid, 1.0).isNaN())
            assertTrue(estimateLight(0.2, 0.1, invalid).isNaN())
        }
        assertTrue(estimateLight(0.5, 0.01, Double.MAX_VALUE).isNaN())
    }

    // Same synthetic targets as the browser tests, with no camera or photo library dependency.
    private fun targets(radius: Int, kinds: List<String>): ImageSample {
        val cell = radius * 2 + 20
        val width = cell * 3
        val height = cell * ((kinds.size + 2) / 3)
        val data = ByteArray(width * height * 4)
        val background = intArrayOf(36, 75, 47)
        val milky = intArrayOf(215, 218, 210)
        val amber = intArrayOf(205, 142, 63)
        for (y in 0 until height) for (x in 0 until width) {
            val distance = hypot(x % cell - cell / 2.0, y % cell - cell / 2.0)
            val kind = kinds.getOrNull(y / cell * 3 + x / cell)
            val rgb = when {
                distance > radius -> background
                kind == "amber" -> amber
                kind == "milky" || kind == "clear" && distance > radius - 3 -> milky
                else -> background
            }
            val i = (width * y + x) * 4
            for (c in 0..2) data[i + c] = rgb[c].toByte()
            data[i + 3] = -1
        }
        return inspectImage(data, width, height, true)
    }

    @Test fun matchingScalesAreDeduplicatedAndMixedSamplesAreNotClassified() {
        for ((radius, kind, expected) in listOf(Triple(7, "clear", "photoClear"),
            Triple(14, "milky", "photoMilky"), Triple(30, "amber", "photoAmber"))) {
            val sample = targets(radius, List(9) { kind })
            assertEquals(expected, sample.stage, sample.toString())
            assertEquals("photoLimited", sample.quality)
            assertEquals(9, sample.milky + sample.amber + sample.clear)
            assertEquals(9, sample.heads.size)
            val cell = radius * 2 + 20
            val centers = sample.heads.map { it.x / cell to it.y / cell }.toSet()
            assertEquals(9, centers.size)
            assertTrue(sample.heads.all {
                it.x in it.radius until cell * 3 - it.radius && it.y in it.radius until cell * 3 - it.radius
            })
        }
        assertEquals("photoGood", targets(14, List(18) { "milky" }).quality)
        val sparse = targets(14, List(4) { "milky" })
        assertEquals("photoFew", sparse.issue)
        assertEquals(4, sparse.heads.size)
        val mixed = targets(14, List(6) { "clear" } + List(5) { "milky" })
        assertEquals("photoUncertain", mixed.issue)
        assertTrue(mixed.stage.isEmpty())
        assertEquals(listOf(5, 6), mixed.heads.groupingBy { it.rgb }.eachCount().values.sorted())
    }
}
