package red.elevated.ossfocus.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Follows a small square of the viewfinder from frame to frame by its picture alone: the square as it looked is
 * searched for round where it last was. No learning, no model; brightness changes do not matter (the comparison
 * takes the mean out and scales the contrast), a thing that turns or grows slowly is kept by letting the stored
 * square take on a little of each good match.
 */
class PatchTracker(private val w: Int, private val h: Int) {
    /** Half the square's side, and how far it is searched for in one step. */
    val half: Int = (min(w, h) * 0.085f).roundToInt().coerceIn(4, 14)
    private val reach: Int = (min(w, h) * 0.12f).roundToInt().coerceIn(6, 20)
    private val side = 2 * half + 1
    private val tpl = FloatArray(side * side)
    private var tplNorm = 0f
    private val cur = FloatArray(side * side)
    private var cx = 0
    private var cy = 0
    private var misses = 0

    var active = false
        private set

    /** How well the last match fitted, -1..1. */
    var score = 0f
        private set

    private fun fits() = w >= side + 2 && h >= side + 2

    /** Cuts the square round (x, y) out, takes its mean off, and returns its contrast (root of the summed squares). */
    private fun cut(luma: ByteArray, x: Int, y: Int, out: FloatArray): Float {
        var sum = 0f
        var k = 0
        for (j in -half..half) {
            val row = (y + j) * w
            for (i in -half..half) {
                val v = (luma[row + x + i].toInt() and 0xFF).toFloat()
                out[k++] = v
                sum += v
            }
        }
        val mean = sum / out.size
        var sq = 0f
        for (i in out.indices) {
            out[i] -= mean
            sq += out[i] * out[i]
        }
        return sqrt(sq)
    }

    /** Starts at (nx, ny), both 0..1. False where the picture is too plain there to be told from what lies beside it. */
    fun start(luma: ByteArray, nx: Float, ny: Float): Boolean {
        active = false
        if (!fits() || luma.size < w * h) return false
        cx = (nx * w).roundToInt().coerceIn(half, w - 1 - half)
        cy = (ny * h).roundToInt().coerceIn(half, h - 1 - half)
        tplNorm = cut(luma, cx, cy, tpl)
        // Less than about three grey levels of contrast a pixel is noise.
        if (tplNorm < 3f * side) return false
        misses = 0
        score = 1f
        active = true
        return true
    }

    private fun match(luma: ByteArray, x: Int, y: Int): Float {
        val n = cut(luma, x, y, cur)
        if (n < 1e-3f || tplNorm < 1e-3f) return -1f
        var dot = 0f
        for (i in tpl.indices) dot += tpl[i] * cur[i]
        return dot / (n * tplNorm)
    }

    /**
     * The square's middle in this frame, 0..1, or null while it is not seen. After half a dozen frames without it
     * [active] turns false: it is lost.
     */
    fun track(luma: ByteArray): Pair<Float, Float>? {
        if (!active || luma.size < w * h) return null
        var best = -2f
        var bx = cx
        var by = cy
        // Every second place first, then the places round the best of those.
        var dy = -reach
        while (dy <= reach) {
            val y = cy + dy
            if (y >= half && y <= h - 1 - half) {
                var dx = -reach
                while (dx <= reach) {
                    val x = cx + dx
                    if (x >= half && x <= w - 1 - half) {
                        val s = match(luma, x, y)
                        if (s > best) {
                            best = s
                            bx = x
                            by = y
                        }
                    }
                    dx += 2
                }
            }
            dy += 2
        }
        val mx = bx
        val my = by
        for (j in -1..1) {
            for (i in -1..1) {
                if (i == 0 && j == 0) continue
                val x = mx + i
                val y = my + j
                if (x < half || y < half || x > w - 1 - half || y > h - 1 - half) continue
                val s = match(luma, x, y)
                if (s > best) {
                    best = s
                    bx = x
                    by = y
                }
            }
        }
        score = best
        if (best < SEEN) {
            if (++misses >= LOST_AFTER) active = false
            return null
        }
        misses = 0
        cx = bx
        cy = by
        if (best >= SURE) {
            // The stored square takes on a tenth of what it looks like now.
            cut(luma, cx, cy, cur)
            var sq = 0f
            for (i in tpl.indices) {
                tpl[i] = tpl[i] * 0.9f + cur[i] * 0.1f
                sq += tpl[i] * tpl[i]
            }
            tplNorm = max(sqrt(sq), 1e-3f)
        }
        return (cx + 0.5f) / w to (cy + 0.5f) / h
    }

    companion object {
        const val SEEN = 0.5f
        const val SURE = 0.72f
        const val LOST_AFTER = 6
    }
}
