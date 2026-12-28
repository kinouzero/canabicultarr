package app.canabicultarr.engine

import kotlin.math.*

// Keep geometry, thresholds and confidence labels in sync with frontend/src/lib/trichome-analysis.ts.
private val directions = List(24) { i -> cos(i * PI / 12) to sin(i * PI / 12) }
private data class Circle(val x: Int, val y: Int, val radius: Int, val score: Int)

private class Plane(data: ByteArray, width: Int, height: Int, val scale: Int) {
    val w = width / scale
    val h = height / scale
    var clipped = 0
    var blurry = false
    val gray = IntArray(w * h)

    init {
        for (y in 0 until h) for (x in 0 until w) {
            var total = 0.0
            for (dy in 0 until scale) {
                var i = ((y * scale + dy) * width + x * scale) * 4
                repeat(scale) {
                    total += (data.channel(i) * 0.299 + data.channel(i + 1) * 0.587 +
                        data.channel(i + 2) * 0.114) * data.channel(i + 3) / 255
                    i += 4
                }
            }
            val value = total / (scale * scale)
            gray[y * w + x] = value.toInt()
            if (value < 18 || value > 245) clipped++
        }
    }

    private inline fun gradient(i: Int, visit: (Int, Int, Double) -> Unit) {
        val a = gray[i + w + 1] - gray[i - w - 1]
        val b = gray[i - w + 1] - gray[i + w - 1]
        val gx = a + b + 2 * (gray[i + 1] - gray[i - 1])
        val gy = a - b + 2 * (gray[i + w] - gray[i - w])
        visit(gx, gy, sqrt((gx * gx + gy * gy).toDouble()))
    }

    fun circles(): List<Circle> {
        val stride = (w + 1) / 2
        val votes = IntArray(stride * ((h + 1) / 2))
        var edges = 0
        var sharp = 0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            gradient(i) { gx, gy, magnitude ->
                if (magnitude < 96) return@gradient
                edges++
                val laplacian = 4 * gray[i] - gray[i - 1] - gray[i + 1] - gray[i - w] - gray[i + w]
                if (abs(laplacian) > 20) sharp++
                for (radius in 5..10) {
                    val cx = x + radius * gx / magnitude
                    val cy = y + radius * gy / magnitude
                    if (cx >= 5 && cy >= 5 && cx < w - 5 && cy < h - 5) {
                        votes[cy.toInt() / 2 * stride + cx.toInt() / 2]++
                    }
                }
            }
        }
        blurry = sharp < 20 || sharp < edges * 0.08
        val peaks = votes.indices.filter { i ->
            votes[i] >= 28 && votes[i] > votes[i - 1] && votes[i] >= votes[i + 1] &&
                votes[i] > votes[i - stride] && votes[i] >= votes[i + stride]
        }
        return peaks.sortedByDescending { votes[it] }.take(1024).mapNotNull { peak ->
            val x = peak % stride * 2
            val y = peak / stride * 2
            var best: Circle? = null
            for (cx in x..x + 1) for (cy in y..y + 1) {
                val fit = fit(cx, cy) ?: continue
                if (best == null || fit.score > best.score) best = fit
            }
            best
        }
    }

    private fun fit(x: Int, y: Int): Circle? {
        var best: Circle? = null
        val smallest = if (scale == 1) 5 else 6
        for (radius in smallest..10) {
            if (x < radius + 2 || y < radius + 2 || x >= w - radius - 2 || y >= h - radius - 2) break
            var score = 0
            var support = 0
            for ((dx, dy) in directions) {
                fun index(r: Int) = (y + (dy * r).roundToInt()) * w + x + (dx * r).roundToInt()
                val edge = index(radius)
                val difference = max(gray[index(radius - 1)], gray[edge]) - gray[index(radius + 1)]
                if (difference < 24) continue
                gradient(edge) { gx, gy, magnitude ->
                    if (gx * dx + gy * dy < -0.9 * magnitude) {
                        support++
                        score += min(difference, 80)
                    }
                }
            }
            if (support >= 16 && (best == null || score > best.score)) {
                best = Circle(x * scale + scale / 2, y * scale + scale / 2, radius * scale, score)
            }
        }
        return best
    }
}

private enum class Appearance(val rgb: Int) {
    CLEAR(0x61CAFA), MILKY(0xFFFFFF), AMBER(0xF5AE3D), UNKNOWN(0xDC92FD),
}

private fun Circle.classify(data: ByteArray, width: Int): Appearance {
    var amber = 0
    var milky = 0
    var clear = 0
    for ((dx, dy) in directions) {
        fun offset(f: Double) = ((y + (dy * (radius * f)).roundToInt()) * width + x + (dx * (radius * f)).roundToInt()) * 4
        val i = offset(0.5)
        val r = data.channel(i)
        val g = data.channel(i + 1)
        val b = data.channel(i + 2)
        val high = maxOf(r, g, b)
        val low = minOf(r, g, b)
        if (data.channel(i + 3) < 240 || low > 245 || high < 35) continue
        val outer = offset(1.2)
        val rim = maxOf(data.channel(offset(0.8) + 1), data.channel(offset(0.9) + 1),
            data.channel(offset(1.0) + 1), data.channel(offset(1.1) + 1))
        val distance = abs(r - data.channel(outer)) + abs(g - data.channel(outer + 1)) + abs(b - data.channel(outer + 2))
        when {
            distance < 90 && rim - g > 25 -> clear++
            r > 100 && r - g > 15 && g - b > 12 && g >= r * 0.45 && b < r * 0.75 -> amber++
            low >= 135 && high - low <= high * 0.22 -> milky++
        }
    }
    return when {
        amber >= 14 -> Appearance.AMBER
        milky >= 14 -> Appearance.MILKY
        clear >= 12 -> Appearance.CLEAR
        else -> Appearance.UNKNOWN
    }
}

internal fun inspectShapes(data: ByteArray, width: Int, height: Int): ImageSample {
    val candidates = mutableListOf<Circle>()
    val heads = mutableListOf<ImageMarker>()
    val counts = IntArray(Appearance.entries.size)
    fun insufficient(issue: String) = ImageSample(issue = issue, quality = "photoInsufficient",
        clear = counts[0], milky = counts[1], amber = counts[2], unknown = counts[3], heads = heads)
    for (scale in listOf(1, 2, 4)) {
        val plane = Plane(data, width, height, scale)
        if (scale == 1 && plane.clipped > width * height * 0.65) return insufficient("photoExposure")
        candidates += plane.circles()
        if (scale == 1 && plane.blurry) return insufficient("photoBlur")
    }
    for (candidate in candidates.sortedByDescending { it.score }) {
        if (heads.any {
            val dx = it.x - candidate.x
            val dy = it.y - candidate.y
            val limit = 0.8 * (it.radius + candidate.radius)
            dx * dx + dy * dy < limit * limit
        }) continue
        val appearance = candidate.classify(data, width)
        heads.add(ImageMarker(candidate.x, candidate.y, candidate.radius, appearance.rgb))
        counts[appearance.ordinal]++
        if (heads.size == 256) break
    }
    if (heads.size < 6) return insufficient("photoFew")
    val known = heads.size - counts[3]
    if (known < 6 || known * 3 < heads.size * 2) return insufficient("photoUncertain")
    val stage = when {
        counts[0] >= known * 0.6 -> "photoClear"
        counts[1] >= known * 0.6 -> "photoMilky"
        counts[2] >= known * 0.6 -> "photoAmber"
        else -> return insufficient("photoUncertain")
    }
    return ImageSample(clear = counts[0], milky = counts[1], amber = counts[2], unknown = counts[3], stage = stage,
        quality = if (known >= 18 && known >= heads.size * 0.8) "photoGood" else "photoLimited", heads = heads)
}
