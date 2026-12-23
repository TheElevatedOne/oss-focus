package red.elevated.ossfocus.media

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Tilt-shift: a band (or a circle) of the picture stays sharp and the rest is blurred, more with the distance
 * from it, which makes a scene seen from above look like a model of itself. Done on the finished picture.
 */
object TiltShift {
    /**
     * [circle]: a circle, else a band. [cx], [cy]: its middle in the upright picture (0..1). [width]: the sharp
     * part's half width as a part of the picture's short side. [angle]: degrees the band is turned clockwise from
     * lying flat.
     */
    class Spec(val circle: Boolean, val cx: Float, val cy: Float, val width: Float, val angle: Float)

    /** How far from the sharp part the blur is at its full strength, as a part of the short side. */
    const val FADE = 0.30f

    /**
     * How much of the blur a point gets, 0..1: nothing inside the sharp part, all of it [FADE] of the short side
     * away from it. [x], [y] in pixels of a picture of [w] x [h].
     */
    fun amount(s: Spec, x: Float, y: Float, w: Int, h: Int): Float {
        val short = min(w, h).toFloat()
        val dx = x - s.cx * w
        val dy = y - s.cy * h
        val d = if (s.circle) {
            hypot(dx, dy)
        } else {
            val r = Math.toRadians(s.angle.toDouble())
            // The distance from the band's middle line, which runs along (cos, sin).
            abs(-dx * sin(r).toFloat() + dy * cos(r).toFloat())
        }
        return ((d - s.width * short) / (FADE * short)).coerceIn(0f, 1f)
    }

    /**
     * For the viewfinder: gives every pixel of a soft copy of the picture as much cover as that point gets blur
     * ([amount]), so that laid over the sharp picture it shows what the photo will look like. ARGB, in place.
     * Done here and not with a mask layer on the screen: a plain picture is all that is left to draw.
     */
    fun fade(px: IntArray, w: Int, h: Int, s: Spec) {
        for (y in 0 until h) {
            for (x in 0 until w) {
                val a = (amount(s, x + 0.5f, y + 0.5f, w, h) * 255f).roundToInt().coerceIn(0, 255)
                val i = y * w + x
                px[i] = (a shl 24) or (px[i] and 0xFFFFFF)
            }
        }
    }

    /** Blurs [bmp] in place outside the sharp part. False when there was no room for it. */
    fun apply(bmp: Bitmap, s: Spec): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 64) return false
        var small: Bitmap? = null
        var mild: Bitmap? = null
        var strong: Bitmap? = null
        return try {
            // An eighth of the size, by halves so that nothing shimmers; the blur is cheap there.
            var cur = bmp
            repeat(3) {
                val next = Bitmap.createScaledBitmap(cur, max(1, cur.width / 2), max(1, cur.height / 2), true)
                if (cur !== bmp) cur.recycle()
                cur = next
            }
            small = cur
            val sw = cur.width
            val sh = cur.height
            val px = IntArray(sw * sh)
            cur.getPixels(px, 0, sw, 0, 0, sw, sh)
            // At full strength about a hundredth of the long side.
            val far = max(2, (max(sw, sh) * 0.011f).roundToInt())
            val near = max(1, far / 3)
            val a = px.copyOf()
            blur(a, sw, sh, near)
            mild = Bitmap.createBitmap(a, sw, sh, Bitmap.Config.ARGB_8888)
            blur(px, sw, sh, far)
            strong = Bitmap.createBitmap(px, sw, sh, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val short = min(w, h).toFloat()
            val up = Matrix().apply { setScale(w.toFloat() / sw, h.toFloat() / sh) }
            // The mild blur comes in over the first half of the way out, the strong one over the second.
            for ((layer, from, to) in listOf(Triple(mild, 0f, FADE / 2), Triple(strong, FADE / 2, FADE))) {
                val pic = BitmapShader(layer, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(up) }
                val r0 = (s.width + from) * short
                val r1 = (s.width + to) * short
                val mask: Shader = if (s.circle) {
                    val stop0 = (r0 / r1).coerceIn(0f, 0.999f)
                    RadialGradient(s.cx * w, s.cy * h, r1, intArrayOf(0, 0, -0x1), floatArrayOf(0f, stop0, 1f), Shader.TileMode.CLAMP)
                } else {
                    // Across the band: clear inside, opaque from r1 outwards, the same on both sides.
                    val rad = Math.toRadians(s.angle.toDouble())
                    val nx = -sin(rad).toFloat()
                    val ny = cos(rad).toFloat()
                    val mx = s.cx * w
                    val my = s.cy * h
                    val k0 = (0.5f - r0 / (2 * r1)).coerceIn(0f, 0.499f)
                    LinearGradient(
                        mx - nx * r1, my - ny * r1, mx + nx * r1, my + ny * r1,
                        intArrayOf(-0x1, 0, 0, -0x1), floatArrayOf(0f, k0, 1f - k0, 1f), Shader.TileMode.CLAMP,
                    )
                }
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                paint.shader = ComposeShader(pic, mask, PorterDuff.Mode.DST_IN)
                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            }
            true
        } catch (t: Throwable) {
            false
        } finally {
            small?.recycle()
            mild?.recycle()
            strong?.recycle()
        }
    }

    /** A box blur of [radius], twice over (which makes it soft at the edges), on ARGB pixels in place. */
    fun blur(px: IntArray, w: Int, h: Int, radius: Int) {
        if (radius < 1 || w < 2 || h < 2) return
        val tmp = IntArray(px.size)
        repeat(2) {
            pass(px, tmp, w, h, radius, 1, w)
            pass(tmp, px, h, w, radius, w, 1)
        }
    }

    /** One direction: [lines] lines of [len] pixels, a pixel apart by [step], a line apart by [lineStep]. */
    private fun pass(src: IntArray, dst: IntArray, len: Int, lines: Int, radius: Int, step: Int, lineStep: Int) {
        val n = 2 * radius + 1
        for (l in 0 until lines) {
            val base = l * lineStep
            var sa = 0
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -radius..radius) {
                val c = src[base + i.coerceIn(0, len - 1) * step]
                sa += c ushr 24
                sr += (c shr 16) and 0xFF
                sg += (c shr 8) and 0xFF
                sb += c and 0xFF
            }
            for (i in 0 until len) {
                dst[base + i * step] = ((sa / n) shl 24) or ((sr / n) shl 16) or ((sg / n) shl 8) or (sb / n)
                val out = src[base + (i - radius).coerceIn(0, len - 1) * step]
                val inn = src[base + (i + radius + 1).coerceIn(0, len - 1) * step]
                sa += (inn ushr 24) - (out ushr 24)
                sr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                sg += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                sb += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }

    /**
     * The spec for a photo from what the viewfinder shows: the point ([vx], [vy], 0..1 in the upright viewfinder)
     * taken into the picture as it is saved for a phone held turned by [orientation]
     * (0, 90, 180, 270: 90 is its left side up). [flipped]: the saved picture is the viewfinder's mirror image.
     */
    fun forPhoto(circle: Boolean, vx: Float, vy: Float, widthPercent: Int, angle: Int, orientation: Int, flipped: Boolean): Spec {
        var x: Float
        val y: Float
        when (((orientation % 360) + 360) % 360) {
            90 -> { x = 1f - vy; y = vx }
            180 -> { x = 1f - vx; y = 1f - vy }
            270 -> { x = vy; y = 1f - vx }
            else -> { x = vx; y = vy }
        }
        // The turn is told in the upright picture already: a band lying flat lies flat however the phone is held.
        var a = angle.toFloat()
        if (flipped) {
            x = 1f - x
            a = -a
        }
        return Spec(circle, x, y, widthPercent.coerceIn(4, 60) / 100f, a)
    }
}
