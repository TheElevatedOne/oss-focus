package red.elevated.ossfocus.camera

import org.junit.Assert.assertTrue
import org.junit.Test
import red.elevated.ossfocus.probe.Detail
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class DetailTest {
    private val n = 512

    /** A scene with detail at every scale: random patches of several sizes on top of each other. */
    private fun scene(seed: Long, blurs: Int): FloatArray {
        val r = Random(seed)
        var g = FloatArray(n * n) { 128f }
        // Busy in some places, smooth in others, as a photo is.
        val mcols = n / 64 + 1
        val mask = FloatArray(mcols * mcols) { r.nextFloat() }
        var cell = 64
        var amp = 40f
        while (cell >= 1) {
            val cols = n / cell + 1
            val v = FloatArray(cols * cols) { (r.nextFloat() - 0.5f) * 2f * amp }
            for (y in 0 until n) for (x in 0 until n) {
                val k = if (cell >= 16) 1f else mask[(y / 64) * mcols + x / 64].let { it * it * 2f }
                g[y * n + x] += v[(y / cell) * cols + x / cell] * k
            }
            cell /= 2
            amp *= 0.75f
        }
        // Things with edges, as a photo has them: a few bright and dark boxes.
        repeat(14) {
            val x0 = r.nextInt(n - 40)
            val y0 = r.nextInt(n - 40)
            val bw = 8 + r.nextInt(60)
            val bh = 8 + r.nextInt(60)
            val v = (r.nextFloat() - 0.5f) * 140f
            for (y in y0 until min(n, y0 + bh)) for (x in x0 until min(n, x0 + bw)) g[y * n + x] += v
        }
        repeat(blurs) { g = blur(g, n) }
        return g
    }

    /** What a camera file holds: whole numbers 0..255 with a little compression noise. */
    private fun stored(g: FloatArray, seed: Long, noise: Float = 0.8f): FloatArray {
        val r = Random(seed * 31 + 7)
        return FloatArray(g.size) { min(255f, max(0f, (g[it] + r.nextGaussian().toFloat() * noise).roundToInt().toFloat())) }
    }

    private fun blur(g: FloatArray, n: Int): FloatArray {
        val o = g.copyOf()
        for (y in 1 until n - 1) for (x in 1 until n - 1) {
            o[y * n + x] = (g[y * n + x] * 4 + g[y * n + x - 1] + g[y * n + x + 1] + g[(y - 1) * n + x] + g[(y + 1) * n + x]) / 8f
        }
        return o
    }

    private fun down(g: FloatArray, n: Int): FloatArray {
        val m = n / 2
        return FloatArray(m * m) { i ->
            val x = i % m * 2
            val y = i / m * 2
            (g[y * n + x] + g[y * n + x + 1] + g[(y + 1) * n + x] + g[(y + 1) * n + x + 1]) / 4f
        }
    }

    private fun lanczos(x: Float, a: Int): Float {
        if (abs(x) < 1e-6f) return 1f
        if (abs(x) >= a) return 0f
        val px = PI.toFloat() * x
        return a * sin(px) * sin(px / a) / (px * px)
    }

    /** Twice the size with a kernel of [taps] pixels reach (1 = bilinear, 2 and 3 = Lanczos), then sharpened. */
    private fun up(g: FloatArray, m: Int, taps: Int, sharpen: Float): FloatArray {
        val n = m * 2
        val tmp = FloatArray(n * m)
        fun weight(d: Float) = if (taps == 1) max(0f, 1f - abs(d)) else lanczos(d, taps)
        for (y in 0 until m) for (x in 0 until n) {
            val f = (x + 0.5f) / 2f - 0.5f
            val x0 = kotlin.math.floor(f).toInt()
            var s = 0f
            var ws = 0f
            for (k in x0 - taps + 1..x0 + taps) {
                val wgt = weight(f - k)
                s += g[y * m + k.coerceIn(0, m - 1)] * wgt
                ws += wgt
            }
            tmp[y * n + x] = s / ws
        }
        val o = FloatArray(n * n)
        for (y in 0 until n) {
            val f = (y + 0.5f) / 2f - 0.5f
            val y0 = kotlin.math.floor(f).toInt()
            for (x in 0 until n) {
                var s = 0f
                var ws = 0f
                for (k in y0 - taps + 1..y0 + taps) {
                    val wgt = weight(f - k)
                    s += tmp[k.coerceIn(0, m - 1) * n + x] * wgt
                    ws += wgt
                }
                o[y * n + x] = s / ws
            }
        }
        if (sharpen <= 0f) return o
        val soft = blur(o, n)
        return FloatArray(n * n) { o[it] + (o[it] - soft[it]) * sharpen }
    }

    @Test
    fun realDetailIsToldFromScaledUp() {
        var lowestReal = 9f
        var highestFake = 0f
        for (seed in 1L..4L) {
            val line = StringBuilder("detail seed $seed:")
            for (blurs in 0..2) {
                val r = Detail.ratio(stored(scene(seed, blurs), seed), n, n)
                line.append(" real/blur$blurs %.2f".format(r))
                if (blurs == 1) line.append(" (texture %.1f)".format(Detail.texture(stored(scene(seed, blurs), seed), n, n)))
                if (blurs < 2) lowestReal = min(lowestReal, r)
            }
            val small = down(scene(seed, 1), n)
            for (taps in 1..3) for (sharpen in listOf(0f, 2f)) {
                val r = Detail.ratio(stored(up(small, n / 2, taps, sharpen), seed), n, n)
                line.append(" up$taps/s${sharpen.toInt()} %.2f".format(r))
                highestFake = max(highestFake, r)
            }
            println(line)
        }
        println("detail: lowest real %.3f, highest scaled-up %.3f, limits %.2f / %.2f".format(lowestReal, highestFake, Detail.UPSCALED, Detail.REAL))
        assertTrue("real $lowestReal", lowestReal >= Detail.REAL * 1.2f)
        assertTrue("scaled $highestFake", highestFake >= 0f && highestFake < Detail.UPSCALED * 0.8f)
        assertTrue(Detail.verdict(lowestReal) == "real" && Detail.verdict(highestFake) == "scaled" && Detail.verdict(0.25f) == "unsure")
    }

    @Test
    fun plainSceneGivesNoVerdict() {
        assertTrue(Detail.ratio(stored(FloatArray(256 * 256) { 90f }, 3), 256, 256) < 0f)
    }
}
