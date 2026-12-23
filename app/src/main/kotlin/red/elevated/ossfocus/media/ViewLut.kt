package red.elevated.ossfocus.media

import android.graphics.Bitmap
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A viewing table: what every colour of the viewfinder is shown as. Only for looking: a flat picture, recorded
 * for grading later, is seen with ordinary contrast while the file stays flat. [data] holds [n] steps a channel,
 * red fastest, then green, then blue, three values (0..1) each: the layout of a .cube file.
 */
class ViewLut(val n: Int, val data: FloatArray, val name: String) {
    /** The table's value at a grid point. */
    fun at(r: Int, g: Int, b: Int): FloatArray {
        val i = ((b * n + g) * n + r) * 3
        return floatArrayOf(data[i], data[i + 1], data[i + 2])
    }

    /** As a picture for the drawing code: the blue steps side by side, each [n] wide (red) and [n] tall (green). */
    fun bitmap(): Bitmap {
        val px = IntArray(n * n * n)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val i = ((b * n + g) * n + r) * 3
            fun c(v: Float) = (v.coerceIn(0f, 1f) * 255f).roundToInt()
            px[g * (n * n) + b * n + r] = (0xFF shl 24) or (c(data[i]) shl 16) or (c(data[i + 1]) shl 8) or c(data[i + 2])
        }
        return Bitmap.createBitmap(px, n * n, n, Bitmap.Config.ARGB_8888)
    }

    /**
     * The colour matrix (4 x 5, as android.graphics.ColorMatrix takes it) that comes closest to the table: for
     * phones whose system cannot draw the table itself. Straight lines only, so curves are evened out.
     */
    fun matrix(): FloatArray {
        // Least squares for out = a r + b g + c b + d, one set for each of the three outputs.
        val ata = Array(4) { DoubleArray(4) }
        val aty = Array(3) { DoubleArray(4) }
        val x = DoubleArray(4)
        x[3] = 1.0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            x[0] = r / (n - 1.0)
            x[1] = g / (n - 1.0)
            x[2] = b / (n - 1.0)
            val i = ((b * n + g) * n + r) * 3
            for (p in 0..3) {
                for (q in 0..3) ata[p][q] += x[p] * x[q]
                for (o in 0..2) aty[o][p] += x[p] * data[i + o]
            }
        }
        val m = FloatArray(20)
        for (o in 0..2) {
            val s = solve(ata.map { it.copyOf() }.toTypedArray(), aty[o].copyOf())
            m[o * 5] = s[0].toFloat()
            m[o * 5 + 1] = s[1].toFloat()
            m[o * 5 + 2] = s[2].toFloat()
            m[o * 5 + 4] = (s[3] * 255.0).toFloat()
        }
        m[18] = 1f
        return m
    }

    private fun solve(a: Array<DoubleArray>, y: DoubleArray): DoubleArray {
        val k = y.size
        for (c in 0 until k) {
            var best = c
            for (r in c + 1 until k) if (kotlin.math.abs(a[r][c]) > kotlin.math.abs(a[best][c])) best = r
            val t = a[c]
            a[c] = a[best]
            a[best] = t
            val ty = y[c]
            y[c] = y[best]
            y[best] = ty
            val d = a[c][c]
            if (kotlin.math.abs(d) < 1e-12) continue
            for (r in c + 1 until k) {
                val f = a[r][c] / d
                for (q in c until k) a[r][q] -= f * a[c][q]
                y[r] -= f * y[c]
            }
        }
        val out = DoubleArray(k)
        for (c in k - 1 downTo 0) {
            var v = y[c]
            for (q in c + 1 until k) v -= a[c][q] * out[q]
            out[c] = if (kotlin.math.abs(a[c][c]) < 1e-12) 0.0 else v / a[c][c]
        }
        return out
    }

    companion object {
        /** The largest table read: 65 steps a channel is what grading programs write at most. */
        const val MAX = 65

        /**
         * Reads a .cube file: LUT_3D_SIZE and the rows of three numbers that follow, or LUT_1D_SIZE (one curve for
         * all colours, made into a small table). Null when it is none or does not hold what it says.
         */
        fun parseCube(text: String, name: String): ViewLut? {
            var n3 = 0
            var n1 = 0
            var lo = floatArrayOf(0f, 0f, 0f)
            var hi = floatArrayOf(1f, 1f, 1f)
            val rows = ArrayList<Float>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"))
                when (parts[0].uppercase()) {
                    "TITLE" -> {}
                    "LUT_3D_SIZE" -> n3 = parts.getOrNull(1)?.toIntOrNull() ?: return null
                    "LUT_1D_SIZE" -> n1 = parts.getOrNull(1)?.toIntOrNull() ?: return null
                    "DOMAIN_MIN" -> lo = parts.drop(1).mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 3 }?.toFloatArray() ?: return null
                    "DOMAIN_MAX" -> hi = parts.drop(1).mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 3 }?.toFloatArray() ?: return null
                    "LUT_3D_INPUT_RANGE", "LUT_1D_INPUT_RANGE" -> {}
                    else -> {
                        if (parts.size < 3) return null
                        for (i in 0..2) rows += parts[i].toFloatOrNull() ?: return null
                        if (rows.size > MAX * MAX * MAX * 3) return null
                    }
                }
            }
            // The values a table gives are shown as they are; only an input range other than 0..1 is not handled.
            if ((0..2).any { lo[it] != 0f || hi[it] != 1f }) return null
            if (n3 in 2..MAX && rows.size == n3 * n3 * n3 * 3) return ViewLut(n3, rows.toFloatArray(), name)
            if (n1 >= 2 && rows.size == n1 * 3) {
                // One curve a channel: read off at 33 steps.
                val n = 33
                val d = FloatArray(n * n * n * 3)
                fun curve(ch: Int, v: Float): Float {
                    val p = v * (n1 - 1)
                    val i = p.toInt().coerceIn(0, n1 - 2)
                    val f = p - i
                    return rows[i * 3 + ch] * (1 - f) + rows[(i + 1) * 3 + ch] * f
                }
                for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
                    val i = ((b * n + g) * n + r) * 3
                    d[i] = curve(0, r / (n - 1f))
                    d[i + 1] = curve(1, g / (n - 1f))
                    d[i + 2] = curve(2, b / (n - 1f))
                }
                return ViewLut(n, d, name)
            }
            return null
        }

        /** The app's flat video profile encodes light x as ln(1 + 30 x) / ln 31. */
        fun flatEncode(x: Float): Float = (ln(1f + FLAT_GAIN * x) / ln(1f + FLAT_GAIN)).coerceIn(0f, 1f)

        const val FLAT_GAIN = 30f

        /** What a value of the flat profile looks like with ordinary (sRGB) contrast. */
        fun flatToNormal(v: Float): Float {
            val x = (((1f + FLAT_GAIN).pow(v.coerceIn(0f, 1f)) - 1f) / FLAT_GAIN).coerceIn(0f, 1f)
            return if (x <= 0.0031308f) x * 12.92f else 1.055f * x.pow(1f / 2.4f) - 0.055f
        }

        /** The table that shows the flat profile with ordinary contrast. */
        fun forFlat(n: Int = 17): ViewLut {
            val d = FloatArray(n * n * n * 3)
            val curve = FloatArray(n) { flatToNormal(it / (n - 1f)) }
            for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
                val i = ((b * n + g) * n + r) * 3
                d[i] = curve[r]
                d[i + 1] = curve[g]
                d[i + 2] = curve[b]
            }
            return ViewLut(n, d, "Flat profile with ordinary contrast")
        }

        /** The file a loaded table is kept in, inside the app's own folder. */
        const val FILE = "view.cube"
    }
}
