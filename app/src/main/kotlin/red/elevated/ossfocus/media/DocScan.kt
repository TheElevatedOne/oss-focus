package red.elevated.ossfocus.media

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Build
import red.elevated.ossfocus.log.FLog
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Documents mode: finds the sheet (or any flat, rectangular thing that stands out from what it lies on),
 * straightens it and cleans it up. Plain image processing: a brightness split, the largest connected area,
 * its four corners.
 */
object DocScan {
    private const val TAG = "doc"

    /**
     * @param luma brightness, one byte a pixel, [w] x [h]
     * @return the corners as x0,y0 .. x3,y3 in 0..1, clockwise from the top left one, or null when nothing stands out
     */
    fun find(luma: ByteArray, w: Int, h: Int): FloatArray? {
        if (w < 16 || h < 16 || luma.size < w * h) return null
        val n = w * h
        // 3x3 box blur so that text and texture do not break the sheet apart
        val y = IntArray(n)
        for (r in 0 until h) {
            val r0 = max(0, r - 1) * w
            val r1 = r * w
            val r2 = min(h - 1, r + 1) * w
            for (c in 0 until w) {
                val c0 = max(0, c - 1)
                val c2 = min(w - 1, c + 1)
                var s = 0
                s += (luma[r0 + c0].toInt() and 0xFF) + (luma[r0 + c].toInt() and 0xFF) + (luma[r0 + c2].toInt() and 0xFF)
                s += (luma[r1 + c0].toInt() and 0xFF) + (luma[r1 + c].toInt() and 0xFF) + (luma[r1 + c2].toInt() and 0xFF)
                s += (luma[r2 + c0].toInt() and 0xFF) + (luma[r2 + c].toInt() and 0xFF) + (luma[r2 + c2].toInt() and 0xFF)
                y[r1 + c] = s / 9
            }
        }
        // Otsu: the threshold that separates the two brightness groups best
        val hist = IntArray(256)
        for (i in 0 until n) hist[y[i]]++
        var sumAll = 0L
        for (i in 0..255) sumAll += i.toLong() * hist[i]
        var wB = 0L
        var sumB = 0L
        var best = -1.0
        var thr = 127
        var meanLo = 0.0
        var meanHi = 0.0
        for (t in 0..254) {
            wB += hist[t]
            if (wB == 0L) continue
            val wF = n - wB
            if (wF == 0L) break
            sumB += t.toLong() * hist[t]
            val mB = sumB.toDouble() / wB
            val mF = (sumAll - sumB).toDouble() / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) {
                best = between
                thr = t
                meanLo = mB
                meanHi = mF
            }
        }
        if (meanHi - meanLo < 28) return null // flat scene, nothing stands out

        // What the frame's edge mostly shows is the table; the sheet is the other group.
        var edgeBright = 0
        var edge = 0
        for (c in 0 until w) {
            if (y[c] > thr) edgeBright++
            if (y[(h - 1) * w + c] > thr) edgeBright++
            edge += 2
        }
        for (r in 0 until h) {
            if (y[r * w] > thr) edgeBright++
            if (y[r * w + w - 1] > thr) edgeBright++
            edge += 2
        }
        val sheetBright = edgeBright * 2 < edge

        // Largest connected area of the sheet's group
        val label = IntArray(n)
        val queue = IntArray(n)
        var bestLabel = 0
        var bestCount = 0
        var next = 0
        for (start in 0 until n) {
            if (label[start] != 0 || (y[start] > thr) != sheetBright) continue
            next++
            var head = 0
            var tail = 0
            queue[tail++] = start
            label[start] = next
            while (head < tail) {
                val p = queue[head++]
                val pc = p % w
                if (pc > 0) {
                    val q = p - 1
                    if (label[q] == 0 && (y[q] > thr) == sheetBright) { label[q] = next; queue[tail++] = q }
                }
                if (pc < w - 1) {
                    val q = p + 1
                    if (label[q] == 0 && (y[q] > thr) == sheetBright) { label[q] = next; queue[tail++] = q }
                }
                if (p >= w) {
                    val q = p - w
                    if (label[q] == 0 && (y[q] > thr) == sheetBright) { label[q] = next; queue[tail++] = q }
                }
                if (p < n - w) {
                    val q = p + w
                    if (label[q] == 0 && (y[q] > thr) == sheetBright) { label[q] = next; queue[tail++] = q }
                }
            }
            if (tail > bestCount) {
                bestCount = tail
                bestLabel = next
            }
        }
        if (bestCount < n * 0.06) return null

        // Corners: the points furthest out along the diagonals, or along the axes for a sheet lying at 45 degrees;
        // the right set spans the larger area.
        var tl = 0; var tlV = Int.MAX_VALUE
        var br = 0; var brV = Int.MIN_VALUE
        var tr = 0; var trV = Int.MIN_VALUE
        var bl = 0; var blV = Int.MAX_VALUE
        var top = 0; var topV = Int.MAX_VALUE
        var bottom = 0; var bottomV = Int.MIN_VALUE
        var left = 0; var leftV = Int.MAX_VALUE
        var right = 0; var rightV = Int.MIN_VALUE
        for (p in 0 until n) {
            if (label[p] != bestLabel) continue
            val px = p % w
            val py = p / w
            val s = px + py
            val d = px - py
            if (s < tlV) { tlV = s; tl = p }
            if (s > brV) { brV = s; br = p }
            if (d > trV) { trV = d; tr = p }
            if (d < blV) { blV = d; bl = p }
            if (py < topV) { topV = py; top = p }
            if (py > bottomV) { bottomV = py; bottom = p }
            if (px < leftV) { leftV = px; left = p }
            if (px > rightV) { rightV = px; right = p }
        }
        fun pts(a: Int, b: Int, c: Int, d: Int) = floatArrayOf(
            (a % w).toFloat(), (a / w).toFloat(), (b % w).toFloat(), (b / w).toFloat(),
            (c % w).toFloat(), (c / w).toFloat(), (d % w).toFloat(), (d / w).toFloat(),
        )
        val q1 = pts(tl, tr, br, bl)
        val q2 = pts(left, top, right, bottom)
        val a1 = area(q1)
        val a2 = area(q2)
        val q = if (a2 > a1 * 1.15f) q2 else q1
        val qa = if (q === q2) a2 else a1
        if (qa < n * 0.06f || !convex(q)) return null
        // The area must fill its outline (text leaves holes, hence the loose limit); an L shape or clutter does not.
        val fill = bestCount / qa
        if (fill < 0.55f || fill > 1.35f) return null
        for (i in 0 until 4) {
            q[i * 2] = ((q[i * 2] + 0.5f) / w).coerceIn(0f, 1f)
            q[i * 2 + 1] = ((q[i * 2 + 1] + 0.5f) / h).coerceIn(0f, 1f)
        }
        return q
    }

    private fun area(q: FloatArray): Float {
        var s = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            s += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1]
        }
        return abs(s) / 2f
    }

    private fun convex(q: FloatArray): Boolean {
        var sign = 0
        for (i in 0 until 4) {
            val a = i
            val b = (i + 1) % 4
            val c = (i + 2) % 4
            val cross = (q[b * 2] - q[a * 2]) * (q[c * 2 + 1] - q[b * 2 + 1]) - (q[b * 2 + 1] - q[a * 2 + 1]) * (q[c * 2] - q[b * 2])
            val s = if (cross > 0) 1 else if (cross < 0) -1 else 0
            if (s == 0) return false
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    /** Brightness of a bitmap scaled down so that its longer side is about [long] pixels. */
    fun find(src: Bitmap, long: Int = 420): FloatArray? {
        val scale = long.toFloat() / max(src.width, src.height)
        val w = max(16, (src.width * scale).roundToInt())
        val h = max(16, (src.height * scale).roundToInt())
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()
        val luma = ByteArray(w * h)
        for (i in px.indices) {
            val p = px[i]
            luma[i] = ((((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8).toByte()
        }
        return find(luma, w, h)
    }

    /**
     * Cuts the sheet out of [src] and lays it flat. [quad] as from [find]; null keeps the whole picture.
     * [filter]: "orig", "bw" (grey, paper turned white) or "enhance" (colour, paper turned white).
     */
    fun flatten(src: Bitmap, quad: FloatArray?, filter: String): Bitmap {
        val t0 = System.nanoTime()
        val sw = src.width.toFloat()
        val sh = src.height.toFloat()
        val q = quad?.let { FloatArray(8) { i -> it[i] * if (i % 2 == 0) sw else sh } }
            ?: floatArrayOf(0f, 0f, sw, 0f, sw, sh, 0f, sh)
        val topLen = hypot(q[2] - q[0], q[3] - q[1])
        val bottomLen = hypot(q[4] - q[6], q[5] - q[7])
        val leftLen = hypot(q[6] - q[0], q[7] - q[1])
        val rightLen = hypot(q[4] - q[2], q[5] - q[3])
        var w = max(topLen, bottomLen)
        var h = max(leftLen, rightLen)
        val limit = 3600f
        if (max(w, h) > limit) {
            val k = limit / max(w, h)
            w *= k
            h *= k
        }
        val ow = max(32, w.roundToInt())
        val oh = max(32, h.roundToInt())
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val m = Matrix()
        m.setPolyToPoly(q, 0, floatArrayOf(0f, 0f, ow.toFloat(), 0f, ow.toFloat(), oh.toFloat(), 0f, oh.toFloat()), 0, 4)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        when (filter) {
            "bw" -> paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            "enhance" -> paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.15f) })
        }
        canvas.drawBitmap(src, m, paint)
        if (filter == "bw" || filter == "enhance") whiten(out, canvas, strong = filter == "bw")
        FLog.d(TAG, "Sheet ${ow}x$oh from ${src.width}x${src.height} (outline ${quad != null}, $filter) in ${(System.nanoTime() - t0) / 1_000_000} ms")
        return out
    }

    /**
     * Divides the page by its own blurred background, so uneven light and shadows turn into even white paper,
     * then stretches the contrast.
     */
    private fun whiten(page: Bitmap, canvas: Canvas, strong: Boolean) {
        if (Build.VERSION.SDK_INT >= 29) {
            // Background = the page shrunk to a few dozen pixels (text disappears, light stays) and brightened a little.
            val bw = max(8, page.width / 48)
            val bh = max(8, page.height / 48)
            val tiny = Bitmap.createScaledBitmap(page, bw, bh, true)
            val px = IntArray(bw * bh)
            tiny.getPixels(px, 0, bw, 0, 0, bw, bh)
            // Local maximum over 3x3: ink that survived the shrinking is pushed out by the paper around it.
            val bg = IntArray(bw * bh)
            for (r in 0 until bh) for (c in 0 until bw) {
                var mr = 0; var mg = 0; var mb = 0
                for (dr in -1..1) for (dc in -1..1) {
                    val p = px[(r + dr).coerceIn(0, bh - 1) * bw + (c + dc).coerceIn(0, bw - 1)]
                    mr = max(mr, (p shr 16) and 0xFF); mg = max(mg, (p shr 8) and 0xFF); mb = max(mb, p and 0xFF)
                }
                // Colour dodge computes page / (1 - source): the source is the inverted background.
                val ir = 255 - max(mr, 40); val ig = 255 - max(mg, 40); val ib = 255 - max(mb, 40)
                bg[r * bw + c] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
            tiny.setPixels(bg, 0, bw, 0, 0, bw, bh)
            val dodge = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.COLOR_DODGE }
            val m = Matrix().apply { setScale(page.width.toFloat() / bw, page.height.toFloat() / bh) }
            canvas.drawBitmap(tiny, m, dodge)
            tiny.recycle()
        }
        // Contrast around the paper white: ink darker, paper stays white. Row by row, no second copy of the page.
        val k = if (strong) 1.7f else 1.3f
        val pivot = if (Build.VERSION.SDK_INT >= 29) 235f else 150f
        val lut = IntArray(256) { (k * (it - pivot) + pivot).roundToInt().coerceIn(0, 255) }
        val w = page.width
        val rows = 64
        val buf = IntArray(w * rows)
        var top = 0
        while (top < page.height) {
            val n = min(rows, page.height - top)
            page.getPixels(buf, 0, w, 0, top, w, n)
            for (i in 0 until w * n) {
                val p = buf[i]
                buf[i] = (0xFF shl 24) or (lut[(p shr 16) and 0xFF] shl 16) or (lut[(p shr 8) and 0xFF] shl 8) or lut[p and 0xFF]
            }
            page.setPixels(buf, 0, w, 0, top, w, n)
            top += n
        }
    }
}
