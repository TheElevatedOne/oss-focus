package red.elevated.ossfocus.probe

import kotlin.math.abs

/**
 * Tells a picture that really holds its pixel count from one that was scaled up. Scaling up adds pixels but
 * nothing at the finest scale, so the detail there (pixel-to-pixel patterns) is measured against the same
 * measure on the picture at half size.
 */
object Detail {
    /** Below this the picture is taken for a scaled-up one, from [REAL] on for one that holds its pixels. */
    const val UPSCALED = 0.20f
    const val REAL = 0.33f

    /** The busiest parts need at least this much more fine detail than the plainest, or the scene cannot tell. */
    const val PLAIN = 1.5f
    private const val BLOCK = 16

    /**
     * [g]: brightness 0..255, [w] x [h]. Returns fine detail at full size / at half size, or -1 when the
     * crop cannot tell (a wall, the sky, a covered lens). The busiest fifth of the crop is measured against
     * the plainest fifth, so noise and compression, which are everywhere alike, drop out.
     */
    fun ratio(g: FloatArray, w: Int, h: Int): Float {
        val m = measure(g, w, h) ?: return -1f
        val spread = m[1] - m[3]
        return when {
            spread >= PLAIN -> ((m[0] - m[2]) / spread).coerceAtLeast(0f)
            // The same detail all over, and a lot of it: noise is small against it.
            m[1] >= PLAIN * 4 -> m[0] / m[1]
            else -> -1f
        }
    }

    /** How much more fine detail the busiest parts have than the plainest, at half size: [ratio] needs [PLAIN]. */
    fun texture(g: FloatArray, w: Int, h: Int): Float = measure(g, w, h)?.let { it[1] - it[3] } ?: 0f

    /** "real", "scaled" or "unsure" for a value of [ratio]. */
    fun verdict(r: Float): String = when {
        r < 0f -> "unsure"
        r < UPSCALED -> "scaled"
        r >= REAL -> "real"
        else -> "unsure"
    }

    /** Fine detail at full and at half size over the busiest fifth of the crop, then both over the plainest fifth. */
    private fun measure(g: FloatArray, w: Int, h: Int): FloatArray? {
        val w1 = w / 2
        val h1 = h / 2
        val bw = w1 / BLOCK
        val bh = h1 / BLOCK
        if (bw < 2 || bh < 2) return null
        val full = fine(g, w, h)
        val small = fine(half(g, w, w1, h1), w1, h1)
        val e1 = FloatArray(bw * bh)
        val e2 = FloatArray(bw * bh)
        for (by in 0 until bh) {
            for (bx in 0 until bw) {
                var s2 = 0f
                for (y in by * BLOCK until (by + 1) * BLOCK) for (x in bx * BLOCK until (bx + 1) * BLOCK) s2 += small[y * w1 + x]
                var s1 = 0f
                for (y in by * BLOCK * 2 until (by + 1) * BLOCK * 2) for (x in bx * BLOCK * 2 until (bx + 1) * BLOCK * 2) s1 += full[y * w + x]
                e2[by * bw + bx] = s2 / (BLOCK * BLOCK)
                e1[by * bw + bx] = s1 / (BLOCK * BLOCK * 4)
            }
        }
        val order = e2.indices.sortedByDescending { e2[it] }
        val k = maxOf(1, e2.size / 5)
        val top = order.take(k)
        val low = order.takeLast(k)
        return floatArrayOf(
            top.map { e1[it] }.average().toFloat(), top.map { e2[it] }.average().toFloat(),
            low.map { e1[it] }.average().toFloat(), low.map { e2[it] }.average().toFloat(),
        )
    }

    /**
     * Strength of the finest patterns at every pixel: the sixth difference along rows and columns, which lets
     * through what changes from one pixel to the next and almost nothing slower than every second pixel.
     */
    private fun fine(g: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 3 until h - 3) {
            for (x in 3 until w - 3) {
                val i = y * w + x
                val hx = g[i - 3] - 6 * g[i - 2] + 15 * g[i - 1] - 20 * g[i] + 15 * g[i + 1] - 6 * g[i + 2] + g[i + 3]
                val hy = g[i - 3 * w] - 6 * g[i - 2 * w] + 15 * g[i - w] - 20 * g[i] + 15 * g[i + w] - 6 * g[i + 2 * w] + g[i + 3 * w]
                out[i] = (abs(hx) + abs(hy)) / 128f
            }
        }
        return out
    }

    private fun half(g: FloatArray, stride: Int, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val r0 = 2 * y * stride
            val r1 = r0 + stride
            for (x in 0 until w) out[y * w + x] = (g[r0 + 2 * x] + g[r0 + 2 * x + 1] + g[r1 + 2 * x] + g[r1 + 2 * x + 1]) * 0.25f
        }
        return out
    }
}
