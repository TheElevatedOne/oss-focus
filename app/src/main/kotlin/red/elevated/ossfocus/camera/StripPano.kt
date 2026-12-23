package red.elevated.ossfocus.camera

import android.graphics.Bitmap
import android.media.Image
import red.elevated.ossfocus.log.FLog
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Sweep panorama. Every frame is located against a key frame by comparing brightness profiles (the mean of
 * each row and of each column), which gives the shift along the sweep and the drift across it. The middle
 * part of each frame is then pasted where it belongs on a long canvas, with a soft seam.
 *
 * Works in sensor coordinates; the direction of the sweep (either way, along either axis) is taken from the
 * first clear movement. All calls come from one thread.
 */
internal class StripPano {
    private var w = 0
    private var h = 0
    private var y = ByteArray(0)
    private var u = ByteArray(0)
    private var v = ByteArray(0)
    private var yStride = 0
    private var uvStride = 0
    private var uvPixel = 1

    /** Sweep along the sensor's rows axis (true) or columns axis (false); 0 until decided. */
    private var alongRows = true
    private var dir = 0
    private var len = 0 // frame length along the sweep
    private var across = 0 // frame length across it
    private var maxLen = 0
    private var origin = 0
    private var canvas: IntArray? = null
    private var first: IntArray? = null

    private var keyRows = IntArray(0)
    private var keyCols = IntArray(0)
    private var keyPos = 0
    private var keyDrift = 0
    private var pos = 0
    private var drift = 0
    private var lastPos = 0
    private var edge = 0
    private var minDrift = 0
    private var maxDrift = 0
    private var reach = 0 // furthest scene coordinate covered, in the sweep direction

    var frames = 0
        private set
    var pasted = 0
        private set

    /** The sweep is faster than the frames can follow. */
    @Volatile var tooFast = false
        private set

    /** No room left on the canvas. */
    @Volatile var full = false
        private set

    val started: Boolean get() = dir != 0

    private fun load(img: Image) {
        val p = img.planes
        fun grab(plane: Image.Plane, old: ByteArray): ByteArray {
            val b = plane.buffer
            val n = b.remaining()
            val out = if (old.size >= n) old else ByteArray(n)
            b.get(out, 0, n)
            return out
        }
        y = grab(p[0], y)
        u = grab(p[1], u)
        v = grab(p[2], v)
        yStride = p[0].rowStride
        uvStride = p[1].rowStride
        uvPixel = p[1].pixelStride
    }

    private fun rowProfile(): IntArray {
        val out = IntArray(h)
        for (r in 0 until h) {
            var s = 0
            var i = r * yStride
            val end = i + w
            while (i < end) {
                s += y[i].toInt() and 0xFF
                i += 4
            }
            out[r] = s * 16 / (w / 4)
        }
        return out
    }

    private fun colProfile(): IntArray {
        val out = IntArray(w)
        var r = 0
        var n = 0
        while (r < h) {
            val base = r * yStride
            for (c in 0 until w) out[c] += y[base + c].toInt() and 0xFF
            n++
            r += 4
        }
        for (c in 0 until w) out[c] = out[c] * 16 / n
        return out
    }

    /** The s for which cur[i] matches key[i + s] best. */
    private fun shift(key: IntArray, cur: IntArray, maxS: Int): Int {
        val n = cur.size
        var best = 0
        var bestCost = Long.MAX_VALUE
        for (s in -maxS..maxS) {
            val from = max(0, -s)
            val to = min(n, n - s)
            val span = to - from
            if (span < n / 3) continue
            var sum = 0L
            var i = from
            while (i < to) {
                sum += abs(cur[i] - key[i + s])
                i += 2
            }
            // A slight preference for small shifts keeps flat scenes from jumping.
            val cost = sum * 2000 / span + abs(s)
            if (cost < bestCost) {
                bestCost = cost
                best = s
            }
        }
        return best
    }

    private fun argb(r: Int, c: Int): Int {
        val yy = y[r * yStride + c].toInt() and 0xFF
        val ci = (r shr 1) * uvStride + (c shr 1) * uvPixel
        val cb = (u[ci].toInt() and 0xFF) - 128
        val cr = (v[ci].toInt() and 0xFF) - 128
        var red = yy + (1436 * cr shr 10)
        var green = yy - (352 * cb + 731 * cr shr 10)
        var blue = yy + (1815 * cb shr 10)
        if (red < 0) red = 0 else if (red > 255) red = 255
        if (green < 0) green = 0 else if (green > 255) green = 255
        if (blue < 0) blue = 0 else if (blue > 255) blue = 255
        return (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    }

    private fun mix(a: Int, b: Int, t: Int): Int { // t = 0..256 share of b
        val s = 256 - t
        val r = ((a shr 16 and 0xFF) * s + (b shr 16 and 0xFF) * t) shr 8
        val g = ((a shr 8 and 0xFF) * s + (b shr 8 and 0xFF) * t) shr 8
        val bl = ((a and 0xFF) * s + (b and 0xFF) * t) shr 8
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    /**
     * Writes scene lines [from, to) of the current frame onto the canvas. Lines inside the feather zone
     * [blendFrom, blendTo) fade from the old content to the new one in the direction of the sweep.
     */
    private fun paste(from: Int, to: Int, blendFrom: Int, blendTo: Int) {
        val cv = canvas ?: return
        val a = max(from, max(pos, origin))
        val b = min(to, min(pos + len, origin + maxLen))
        val cw = if (alongRows) w else maxLen
        for (line in a until b) {
            val k = line - origin
            val f = line - pos
            var t = 256
            if (blendTo > blendFrom && line >= blendFrom && line < blendTo) {
                t = (line - blendFrom + 1) * 256 / (blendTo - blendFrom + 1)
                if (dir < 0) t = 256 - t
            }
            for (j in 0 until across) {
                val src = j - drift
                if (src < 0 || src >= across) continue
                val px = if (alongRows) argb(f, src) else argb(src, f)
                val idx = if (alongRows) k * cw + j else j * cw + k
                cv[idx] = if (t >= 256) px else mix(cv[idx], px, t)
            }
        }
    }

    fun add(img: Image) {
        if (full) return
        if (frames == 0) {
            w = img.width
            h = img.height
        } else if (img.width != w || img.height != h) {
            return
        }
        load(img)
        frames++
        val rows = rowProfile()
        val cols = colProfile()
        if (frames == 1) {
            keyRows = rows
            keyCols = cols
            val f = IntArray(w * h)
            for (r in 0 until h) for (c in 0 until w) f[r * w + c] = argb(r, c)
            first = f
            return
        }
        if (dir == 0) {
            // Which way is the phone turning?
            val sr = shift(keyRows, rows, h * 2 / 5)
            val sc = shift(keyCols, cols, w * 2 / 5)
            val byRows = abs(sr) * w >= abs(sc) * h
            val s = if (byRows) sr else sc
            val need = (if (byRows) h else w) / 10
            if (abs(s) < need) return
            alongRows = byRows
            dir = if (s > 0) 1 else -1
            len = if (byRows) h else w
            across = if (byRows) w else h
            maxLen = len * 5
            origin = if (dir > 0) 0 else len - maxLen
            val cv = IntArray(maxLen * across)
            canvas = cv
            // The first frame goes down whole.
            val f = first!!
            val cw = if (alongRows) w else maxLen
            for (line in 0 until len) {
                val k = line - origin
                for (j in 0 until across) {
                    if (alongRows) cv[k * cw + j] = f[line * w + j] else cv[j * cw + k] = f[j * w + line]
                }
            }
            first = null
            edge = len / 2
            reach = if (dir > 0) len else 0
            pasted = 1
            FLog.i(TAG, "Sweep along the sensor's ${if (byRows) "rows" else "columns"} axis, direction $dir, frame $frames, ${w}x$h")
        }
        val key = if (alongRows) keyRows else keyCols
        val cur = if (alongRows) rows else cols
        val keyX = if (alongRows) keyCols else keyRows
        val curX = if (alongRows) cols else rows
        val s = shift(key, cur, len * 2 / 5)
        val t = shift(keyX, curX, across / 10)
        pos = keyPos + s
        drift = keyDrift + t
        tooFast = abs(pos - lastPos) > len / 7
        lastPos = pos
        if (abs(s) > len / 8) {
            keyRows = rows
            keyCols = cols
            keyPos = pos
            keyDrift = drift
        }
        val centre = pos + len / 2
        val step = len / 14
        val feather = len / 24
        if (dir > 0 && centre - edge >= step) {
            paste(edge - feather, pos + len, edge - feather, edge)
            edge = centre
            reach = max(reach, pos + len)
            noteDrift()
        } else if (dir < 0 && edge - centre >= step) {
            paste(pos, edge + feather, edge, edge + feather)
            edge = centre
            reach = min(reach, pos)
            noteDrift()
        }
        if (dir > 0 && pos + len + step >= origin + maxLen) full = true
        if (dir < 0 && pos - step <= origin) full = true
    }

    private fun noteDrift() {
        pasted++
        minDrift = min(minDrift, drift)
        maxDrift = max(maxDrift, drift)
    }

    /** The stitched picture in sensor orientation, or null when the phone never moved far enough. */
    /** Covered share of the longest sweep. */
    val fill: Float get() = if (maxLen == 0 || dir == 0) 0f else (abs(reach - (if (dir > 0) 0 else len)).toFloat() / maxLen).coerceIn(0f, 1f)

    /** Longest sweep over the frame's other side: the shape of a full panorama. */
    val ratio: Float get() = if (across == 0) 4f else maxLen.toFloat() / across

    /** The side of the sensor frame the picture grows towards: 0 top, 1 right, 2 bottom, 3 left. */
    val growSide: Int get() = if (alongRows) (if (dir > 0) 2 else 0) else (if (dir > 0) 1 else 3)

    /** A small picture of what is stitched so far, in sensor orientation, for the viewfinder. */
    fun preview(target: Int = 72): Bitmap? {
        val cv = canvas ?: return null
        val a = ((if (dir > 0) 0 else reach) - origin).coerceIn(0, maxLen)
        val b = ((if (dir > 0) reach else len) - origin).coerceIn(a, maxLen)
        val step = max(1, across / target)
        val n = (b - a) / step
        val m = across / step
        if (n < 2 || m < 2) return null
        val px = IntArray(n * m)
        return if (alongRows) {
            for (i in 0 until n) {
                val row = (a + i * step) * w
                for (j in 0 until m) px[i * m + j] = cv[row + j * step]
            }
            Bitmap.createBitmap(px, m, n, Bitmap.Config.ARGB_8888)
        } else {
            for (j in 0 until m) {
                val row = j * step * maxLen + a
                for (i in 0 until n) px[j * n + i] = cv[row + i * step]
            }
            Bitmap.createBitmap(px, n, m, Bitmap.Config.ARGB_8888)
        }
    }

    fun result(): Bitmap? {
        val cv = canvas ?: return null
        if (pasted < 3) return null
        val from = (if (dir > 0) 0 else reach) - origin
        val to = (if (dir > 0) reach else len) - origin
        val a = from.coerceIn(0, maxLen)
        val b = to.coerceIn(a, maxLen)
        // Only the band every frame covered, so no black wedges remain.
        val lo = maxDrift.coerceIn(0, across / 3)
        val hi = (across + minDrift).coerceIn(across * 2 / 3, across)
        if (b - a < len) return null
        FLog.i(TAG, "Panorama: $frames frames, $pasted strips, sweep ${b - a} px, band $lo..$hi of $across")
        return if (alongRows) {
            Bitmap.createBitmap(cv, a * w + lo, w, hi - lo, b - a, Bitmap.Config.ARGB_8888)
        } else {
            Bitmap.createBitmap(cv, lo * maxLen + a, maxLen, b - a, hi - lo, Bitmap.Config.ARGB_8888)
        }
    }

    fun release() {
        canvas = null
        first = null
    }

    private companion object {
        const val TAG = "pano"
    }
}
