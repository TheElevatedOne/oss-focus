package red.elevated.ossfocus.camera

import kotlin.math.pow

/** The two quick sliders beside brightness: shadows and warmth. Arithmetic only. */
internal object Tune {
    /** Each slider goes this many steps either way. */
    const val STEPS = 4

    /**
     * Shadows up ([steps] above 0) or down: a picture value 0..1, as it comes out of the camera's own curve,
     * moved. Black and white stay where they are and the bright half hardly moves.
     */
    fun shadows(y: Float, steps: Int): Float {
        val v = y.coerceIn(0f, 1f)
        if (steps == 0) return v
        val g = if (steps > 0) 1f + 0.12f * steps else 1f / (1f - 0.12f * steps)
        val k = (1f - v) * (1f - v)
        return (v + (v.pow(1f / g) - v) * k).coerceIn(0f, 1f)
    }

    /** Light 0..1 as the picture value sRGB gives it: the curve used where the camera does not tell its own. */
    fun srgb(x: Float): Float = if (x <= 0.0031308f) 12.92f * x else 1.055f * x.pow(1f / 2.4f) - 0.055f

    /** Reads a curve given as in, out pairs at [x]. */
    fun read(curve: FloatArray, x: Float): Float {
        val n = curve.size / 2
        if (n == 0) return x
        if (x <= curve[0]) return curve[1]
        for (i in 1 until n) {
            val x1 = curve[i * 2]
            if (x <= x1) {
                val x0 = curve[i * 2 - 2]
                val t = if (x1 > x0) (x - x0) / (x1 - x0) else 0f
                return curve[i * 2 - 1] + (curve[i * 2 + 1] - curve[i * 2 - 1]) * t
            }
        }
        return curve[n * 2 - 1]
    }

    /**
     * The curve handed to the camera, as in, out pairs: [base] (the camera's own, or null for plain sRGB) with
     * the shadows moved. The points lie closer together in the dark, where the curve is steep.
     */
    fun curve(base: FloatArray?, points: Int, steps: Int): FloatArray {
        val n = points.coerceIn(2, 64)
        val out = FloatArray(n * 2)
        var last = 0f
        for (i in 0 until n) {
            val t = i / (n - 1f)
            val x = t * t
            val y = shadows(if (base != null && base.size >= 4) read(base, x) else srgb(x), steps)
            // Never falling: a camera refuses a curve that goes back down.
            last = if (i == 0) y else maxOf(last, y)
            out[i * 2] = x
            out[i * 2 + 1] = last
        }
        return out
    }

    /** Warmth: what red is multiplied and blue divided by. */
    fun warmth(steps: Int): Float = 1.07f.pow(steps)
}
