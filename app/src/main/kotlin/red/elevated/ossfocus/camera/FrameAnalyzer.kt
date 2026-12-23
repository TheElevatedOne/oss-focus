package red.elevated.ossfocus.camera

import android.graphics.Bitmap
import android.media.Image
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

class Analysis(
    val histogram: IntArray? = null,
    /** Upright ARGB overlay with focus peaking / zebra pixels, transparent elsewhere. */
    val overlay: Bitmap? = null,
    val seq: Int = 0,
    /** Documents mode: the sheet's corners in the upright view, x0,y0 .. x3,y3 in 0..1. */
    val quad: FloatArray? = null,
)

/** Works on the small YUV stream: histogram, focus peaking, zebra stripes and QR codes. No machine learning. */
class FrameAnalyzer {
    @Volatile var wantHistogram = false
    @Volatile var wantPeaking = false
    @Volatile var wantZebra = false
    @Volatile var wantQr = false
    @Volatile var wantDoc = false
    @Volatile var rotation = 90
    @Volatile var mirror = false
    var onQr: ((String) -> Unit)? = null

    private val _out = MutableStateFlow(Analysis())
    val out: StateFlow<Analysis> = _out
    private var luma = ByteArray(0)
    private var row = ByteArray(0)
    private var pixels = IntArray(0)
    private var lastAt = 0L
    private var seq = 0
    private var lastQrAt = 0L
    private var lastQr = ""
    private var frame = 0
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX, BarcodeFormat.AZTEC),
            ),
        )
    }

    private var small = ByteArray(0)
    private var quad: FloatArray? = null
    private var quadMisses = 0

    val active get() = wantHistogram || wantPeaking || wantZebra || wantQr || wantDoc

    fun clear() {
        _out.value = Analysis(seq = ++seq)
    }

    fun analyze(img: Image) {
        val started = android.os.SystemClock.elapsedRealtime()
        if (started - lastAt < 66) return // 15 analyses a second are plenty
        lastAt = started
        // A stream larger than the aids need (motion photos make it so) is read every second or third sample.
        val k = (img.width + 799) / 800
        val w = img.width / k
        val h = img.height / k
        val plane = img.planes[0]
        val stride = plane.rowStride
        val buf = plane.buffer
        if (luma.size != w * h) luma = ByteArray(w * h)
        val y = luma
        if (k > 1) {
            if (row.size < img.width) row = ByteArray(img.width)
            val line = row
            for (r in 0 until h) {
                buf.position(r * k * stride)
                val n = minOf(img.width, buf.remaining())
                buf.get(line, 0, n)
                var o = r * w
                var i = 0
                for (c in 0 until w) {
                    y[o++] = if (i < n) line[i] else 0
                    i += k
                }
            }
        } else if (stride == w && buf.remaining() >= w * h) {
            buf.get(y, 0, w * h)
        } else {
            for (r in 0 until h) {
                buf.position(r * stride)
                buf.get(y, r * w, minOf(w, buf.remaining()))
            }
        }
        frame++

        var hist: IntArray? = null
        if (wantHistogram) {
            val hg = IntArray(256)
            var i = 0
            val n = w * h
            while (i < n) {
                hg[y[i].toInt() and 0xFF]++
                i += 3
            }
            hist = hg
        }

        var overlay: Bitmap? = null
        if (wantPeaking || wantZebra) {
            val rot = rotation
            val swap = rot == 90 || rot == 270
            val ow = if (swap) h else w
            val oh = if (swap) w else h
            if (pixels.size != ow * oh) pixels = IntArray(ow * oh) else pixels.fill(0)
            val px = pixels
            val peaking = wantPeaking
            val zebra = wantZebra
            val flip = mirror
            val stripe = frame / 2
            for (r in 1 until h - 1) {
                val row = r * w
                for (c in 1 until w - 1) {
                    val v = y[row + c].toInt() and 0xFF
                    var color = 0
                    if (zebra && v >= 250 && ((r + c + stripe) and 7) < 3) color = 0xFFFF2020.toInt()
                    if (peaking) {
                        val gx = (y[row + c + 1].toInt() and 0xFF) - (y[row + c - 1].toInt() and 0xFF)
                        val gy = (y[row + w + c].toInt() and 0xFF) - (y[row - w + c].toInt() and 0xFF)
                        if (abs(gx) + abs(gy) > 56) color = 0xFF20FF40.toInt()
                    }
                    if (color != 0) {
                        // sensor (c, r) -> upright view pixel
                        var ox: Int
                        val oy: Int
                        when (rot) {
                            90 -> { ox = h - 1 - r; oy = c }
                            270 -> { ox = r; oy = w - 1 - c }
                            180 -> { ox = w - 1 - c; oy = h - 1 - r }
                            else -> { ox = c; oy = r }
                        }
                        if (flip) ox = ow - 1 - ox
                        px[oy * ow + ox] = color
                    }
                }
            }
            overlay = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
        }

        if (wantQr) {
            val now = System.currentTimeMillis()
            if (now - lastQrAt > 350) {
                lastQrAt = now
                try {
                    val src = PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false)
                    val text = reader.decodeWithState(BinaryBitmap(HybridBinarizer(src))).text
                    if (!text.isNullOrEmpty() && text != lastQr) {
                        lastQr = text
                        onQr?.invoke(text)
                    }
                } catch (_: Exception) {
                    // nothing in this frame
                } finally {
                    reader.reset()
                }
            }
        } else {
            lastQr = ""
        }
        if (wantDoc) {
            if (frame % 2 == 0) findSheet(y, w, h)
        } else {
            quad = null
        }
        _out.value = Analysis(hist, overlay, ++seq, quad)
    }

    /** Looks for the sheet on a frame shrunk to about 160 pixels and keeps the outline steady between frames. */
    private fun findSheet(y: ByteArray, w: Int, h: Int) {
        val step = maxOf(1, (maxOf(w, h) + 159) / 160)
        val sw = w / step
        val sh = h / step
        if (small.size != sw * sh) small = ByteArray(sw * sh)
        val s = small
        for (r in 0 until sh) {
            val row = r * step * w
            for (c in 0 until sw) s[r * sw + c] = y[row + c * step]
        }
        val found = red.elevated.ossfocus.media.DocScan.find(s, sw, sh)
        if (found == null) {
            if (++quadMisses >= 4) quad = null
            return
        }
        quadMisses = 0
        // sensor frame -> upright view, as for the peaking overlay
        val rot = rotation
        val flip = mirror
        val q = FloatArray(8)
        for (i in 0 until 4) {
            val x = found[i * 2]
            val yy = found[i * 2 + 1]
            var ox: Float
            val oy: Float
            when (rot) {
                90 -> { ox = 1f - yy; oy = x }
                270 -> { ox = yy; oy = 1f - x }
                180 -> { ox = 1f - x; oy = 1f - yy }
                else -> { ox = x; oy = yy }
            }
            if (flip) ox = 1f - ox
            q[i * 2] = ox
            q[i * 2 + 1] = oy
        }
        val old = quad
        if (old != null) {
            // Same corner order only if the sheet did not turn; a jump is taken as it is.
            var d = 0f
            for (i in 0 until 8) d = maxOf(d, abs(q[i] - old[i]))
            if (d < 0.12f) for (i in 0 until 8) q[i] = old[i] * 0.5f + q[i] * 0.5f
        }
        quad = q
    }
}
