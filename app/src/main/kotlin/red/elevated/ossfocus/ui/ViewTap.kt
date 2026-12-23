package red.elevated.ossfocus.ui

import android.graphics.Bitmap
import android.view.TextureView

/**
 * Reads the viewfinder as it is shown, small: for the things that only need to look at the picture (following a
 * tapped subject, the waveform, the histogram while filming). It costs the camera no stream of its own and so
 * works in every mode, also with the maker's processing and while recording. Main thread only.
 */
class ViewTap {
    var w = 0
        private set
    var h = 0
        private set
    var luma = ByteArray(0)
        private set
    private var bmp: Bitmap? = null
    private var px = IntArray(0)

    fun grab(v: TextureView): Boolean {
        if (!v.isAvailable || v.width <= 0 || v.height <= 0) return false
        val tw = WIDTH
        val th = (tw.toLong() * v.height / v.width).toInt().coerceIn(48, 320)
        var b = bmp
        if (b == null || b.width != tw || b.height != th) {
            b?.recycle()
            b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            bmp = b
            px = IntArray(tw * th)
            luma = ByteArray(tw * th)
            w = tw
            h = th
        }
        try {
            v.getBitmap(b)
            b.getPixels(px, 0, tw, 0, 0, tw, th)
        } catch (_: Exception) {
            return false
        }
        val p = px
        val l = luma
        for (i in p.indices) {
            val c = p[i]
            l[i] = ((77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8).toByte()
        }
        return true
    }

    fun histogram(): IntArray {
        val hg = IntArray(256)
        for (v in luma) hg[v.toInt() and 0xFF]++
        return hg
    }

    /** Brightness across the picture: one column for each column of the picture, dark at the bottom, white at the top. */
    fun waveform(): Bitmap {
        val levels = WAVE_HEIGHT
        val counts = IntArray(w * levels)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val lv = ((luma[row + x].toInt() and 0xFF) * levels) shr 8
                counts[(levels - 1 - lv) * w + x]++
            }
        }
        val out = IntArray(w * levels)
        // A column all at one level is full strength; a level a twelfth of the column reaches is already clear.
        val full = (h / 12).coerceAtLeast(1)
        for (i in out.indices) {
            val c = counts[i]
            out[i] = if (c == 0) 0x59000000 else {
                val a = (90 + 165 * minOf(c, full) / full).coerceAtMost(255)
                (a shl 24) or 0x00B8F5C8
            }
        }
        return Bitmap.createBitmap(out, w, levels, Bitmap.Config.ARGB_8888)
    }

    fun release() {
        bmp?.recycle()
        bmp = null
    }

    companion object {
        const val WIDTH = 128
        const val WAVE_HEIGHT = 64
    }
}
