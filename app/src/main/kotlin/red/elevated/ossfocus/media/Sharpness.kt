package red.elevated.ossfocus.media

import android.graphics.BitmapFactory

/** How sharp a picture is, as one number: for choosing the least shaken of several exposures of one scene. */
object Sharpness {
    /**
     * The mean squared step between neighbouring samples of [luma] ([w] x [h], one byte each), left to right and
     * top to bottom. Blur and shake lower it; the same scene is needed for two values to be compared.
     */
    fun of(luma: ByteArray, w: Int, h: Int): Double {
        if (w < 3 || h < 3 || luma.size < w * h) return 0.0
        var sum = 0L
        for (y in 1 until h - 1) {
            var i = y * w + 1
            val end = y * w + w - 1
            while (i < end) {
                val c = luma[i].toInt() and 0xFF
                val dx = (luma[i + 1].toInt() and 0xFF) - c
                val dy = (luma[i + w].toInt() and 0xFF) - c
                sum += dx * dx + dy * dy
                i++
            }
        }
        return sum.toDouble() / ((w - 2).toLong() * (h - 2))
    }

    /** The same for a JPEG file, read at about a megapixel. 0 when it cannot be read. */
    fun ofJpeg(jpeg: ByteArray): Double = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= 1000) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
        if (bmp == null) {
            0.0
        } else {
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            val luma = ByteArray(w * h)
            // Green stands in for brightness.
            for (i in px.indices) luma[i] = (px[i] shr 8).toByte()
            of(luma, w, h)
        }
    } catch (t: Throwable) {
        0.0
    }
}
