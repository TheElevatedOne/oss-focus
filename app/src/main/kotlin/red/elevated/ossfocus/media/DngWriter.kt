package red.elevated.ossfocus.media

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.util.Rational
import android.util.Size
import red.elevated.ossfocus.log.FLog
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A RAW_SENSOR frame: 16 bit little endian samples, [rowStride] bytes per row. */
class RawFrame(val data: ByteBuffer, val width: Int, val height: Int, val rowStride: Int)

enum class RawCrop { FULL, TAG, CROP }

/**
 * Minimal DNG 1.4 writer (uncompressed CFA). Unlike android.hardware.camera2.DngCreator it can
 *  - mark the zoomed framing with DefaultCropOrigin/Size while keeping the whole sensor (TAG), or
 *  - store only the zoomed part of the sensor, with the lens shading map resampled to match (CROP),
 *  - write frames whose levels were rescaled by the multi-frame merge,
 *  - describe full size frames of sensors that keep groups of pixels under one colour filter (quad Bayer).
 */
object DngWriter {
    private const val TAG = "dng"

    class Params(
        val chars: CameraCharacteristics,
        val result: CaptureResult,
        /** Clockwise rotation needed to show the image upright: 0, 90, 180, 270. */
        val rotation: Int,
        val crop: RawCrop = RawCrop.FULL,
        /** Framing the user saw, in active array coordinates. Null = whole sensor. */
        val zoomRect: Rect? = null,
        /** Factor the merge applied to sample values (black and white level move with it). */
        val levelScale: Int = 1,
        val software: String = "OSS Focus",
        val timeMs: Long = System.currentTimeMillis(),
    )

    /** A frame of the sensor's full read-out (not binned): told by its size, as the system's own writer does. */
    fun isMaxRes(c: CameraCharacteristics, w: Int, h: Int): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        val std = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (std != null && std.width == w && std.height == h) return false
        val full = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
        val pre = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION)
        return (full != null && full.width == w && full.height == h) || (pre != null && pre.width() == w && pre.height() == h)
    }

    /** The active array the coordinates of a frame are measured in: the full read-out has its own. */
    fun activeArray(c: CameraCharacteristics, maxRes: Boolean): Rect? =
        (if (maxRes && Build.VERSION.SDK_INT >= 31) c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION) else null)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

    /**
     * Pixels in a row and in a column that share one colour filter in this frame, or null for the usual one:
     * some sensors hand out their full read-out as it is (2x2 groups, "quad Bayer", or 3x3) and say so.
     */
    fun groups(c: CameraCharacteristics, r: CaptureResult, w: Int, h: Int): Size? {
        // Binned frames always have the usual pattern, whatever a camera says about them.
        if (Build.VERSION.SDK_INT < 31 || !isMaxRes(c, w, h) || r.get(CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED) != true) return null
        val g = c.get(CameraCharacteristics.SENSOR_INFO_BINNING_FACTOR) ?: return null
        return if (g.width in 1..4 && g.height in 1..4 && g.width * g.height > 1) g else null
    }

    /**
     * The place within the 2x2 colours (0 top left .. 3 bottom right) of the pixel at [row], [col], where
     * [qx] x [qy] pixels share one colour filter. 1 x 1 is the usual pattern.
     */
    internal fun cell(row: Int, col: Int, qx: Int, qy: Int): Int = ((row / qy) and 1) * 2 + ((col / qx) and 1)

    fun write(out: OutputStream, frame: RawFrame, p: Params) {
        val c = p.chars
        val r = p.result
        val cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val mono = cfa >= 5
        val maxRes = isMaxRes(c, frame.width, frame.height)
        val group = if (mono) null else groups(c, r, frame.width, frame.height)
        val qx = group?.width ?: 1
        val qy = group?.height ?: 1
        // The colour pattern repeats after this many pixels; [cell] is the place within the 2x2 colours.
        val repX = 2 * qx
        val repY = 2 * qy
        fun cell(row: Int, col: Int) = cell(row, col, qx, qy)
        if (maxRes || group != null) {
            FLog.i(TAG, "Full read-out frame ${frame.width}x${frame.height}: max-res arrays $maxRes, colour groups ${qx}x$qy")
        }
        // CFA colour (0 R, 1 G, 2 B) at (row, col) of the 2x2 cell, and the Android channel index (R, Geven, Godd, B).
        val cfaColors: ByteArray
        val cfaChannel: IntArray
        when (cfa) {
            1 -> { cfaColors = byteArrayOf(1, 0, 2, 1); cfaChannel = intArrayOf(1, 0, 3, 2) } // GRBG
            2 -> { cfaColors = byteArrayOf(1, 2, 0, 1); cfaChannel = intArrayOf(1, 3, 0, 2) } // GBRG
            3 -> { cfaColors = byteArrayOf(2, 1, 1, 0); cfaChannel = intArrayOf(3, 1, 2, 0) } // BGGR
            else -> { cfaColors = byteArrayOf(0, 1, 1, 2); cfaChannel = intArrayOf(0, 1, 2, 3) } // RGGB
        }

        // Where the active area sits inside the delivered frame.
        val active = activeArray(c, maxRes) ?: Rect(0, 0, frame.width, frame.height)
        val pre: Rect
        val pixelArray: Size?
        if (maxRes && Build.VERSION.SDK_INT >= 31) {
            pre = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION) ?: active
            pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
        } else {
            pre = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE) ?: active
            pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        }
        val activeInFrame: Rect = when {
            pixelArray != null && pixelArray.width == frame.width && pixelArray.height == frame.height &&
                pre.right <= frame.width && pre.bottom <= frame.height -> Rect(pre)
            else -> Rect(0, 0, frame.width, frame.height)
        }
        // The zoom rectangle, moved from active array coordinates into frame coordinates.
        var zoom: Rect? = null
        if (p.zoomRect != null && p.crop != RawCrop.FULL && active.width() > 0 && active.height() > 0) {
            val sx = activeInFrame.width().toFloat() / active.width()
            val sy = activeInFrame.height().toFloat() / active.height()
            val z = Rect(
                activeInFrame.left + ((p.zoomRect.left - active.left) * sx).roundToInt(),
                activeInFrame.top + ((p.zoomRect.top - active.top) * sy).roundToInt(),
                activeInFrame.left + ((p.zoomRect.right - active.left) * sx).roundToInt(),
                activeInFrame.top + ((p.zoomRect.bottom - active.top) * sy).roundToInt(),
            )
            if (z.intersect(activeInFrame) && z.width() >= 64 && z.height() >= 64) zoom = z
        }

        // Which part of the frame is stored.
        val stored: Rect
        if (p.crop == RawCrop.CROP && zoom != null) {
            val m = 16 // room for the demosaic filter of the raw converter
            // The cut starts and ends on whole colour patterns, so the pattern of the file stays that of the sensor.
            val l = max(activeInFrame.left, zoom.left - m) / repX * repX
            val t = max(activeInFrame.top, zoom.top - m) / repY * repY
            val rgt = min(activeInFrame.right, zoom.right + m)
            val btm = min(activeInFrame.bottom, zoom.bottom + m)
            stored = Rect(l, t, l + (rgt - l) / repX * repX, t + (btm - t) / repY * repY)
        } else {
            stored = Rect(0, 0, frame.width, frame.height)
        }
        val w = stored.width()
        val h = stored.height()
        val hardCrop = p.crop == RawCrop.CROP && zoom != null

        val ifd = Ifd()
        ifd.long(254, 0) // NewSubFileType: main image
        ifd.long(256, w)
        ifd.long(257, h)
        ifd.short(258, 16)
        ifd.short(259, 1) // uncompressed
        ifd.short(262, if (mono) 34892 else 32803) // LinearRaw / CFA
        ifd.ascii(271, Build.MANUFACTURER)
        ifd.ascii(272, Build.MODEL)
        ifd.long(273, 0) // StripOffsets, patched below
        ifd.short(274, when (p.rotation) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 })
        ifd.short(277, 1)
        ifd.long(278, h)
        ifd.long(279, w * h * 2)
        ifd.short(284, 1)
        ifd.ascii(305, p.software)
        ifd.ascii(306, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(p.timeMs)))
        if (!mono) {
            ifd.short(33421, repY, repX)
            ifd.bytes(33422, ByteArray(repY * repX) { cfaColors[cell(it / repX, it % repX)] })
            ifd.short(50711, 1) // CFALayout: rectangular
        }
        ifd.long(34665, 0) // Exif IFD, patched below
        ifd.bytes(50706, byteArrayOf(1, 4, 0, 0))
        ifd.bytes(50707, byteArrayOf(1, 1, 0, 0))
        ifd.ascii(50708, "${Build.MANUFACTURER} ${Build.MODEL}")

        // Levels.
        val dynBlack = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val black = FloatArray(4) { pos ->
            val v = when {
                dynBlack != null && dynBlack.size >= 4 -> dynBlack[if (mono) 0 else cfaChannel[pos]]
                pattern != null -> pattern.getOffsetForIndex(pos and 1, pos shr 1).toFloat()
                else -> 64f
            }
            v * p.levelScale
        }
        val white = ((r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toLong() * p.levelScale).coerceAtMost(65535)
        if (mono) {
            ifd.rational(50714, longArrayOf((black[0] * 256).toLong(), 256))
        } else {
            ifd.short(50713, repY, repX)
            ifd.rational(50714, LongArray(repY * repX * 2) { if (it % 2 == 0) (black[cell(it / 2 / repX, it / 2 % repX)] * 256).toLong() else 256 })
        }
        ifd.long(50717, white.toInt())
        ifd.rational(50718, longArrayOf(1, 1, 1, 1)) // DefaultScale

        // Framing.
        val areaLeft: Int
        val areaTop: Int
        val areaW: Int
        val areaH: Int
        if (hardCrop) {
            areaLeft = 0; areaTop = 0; areaW = w; areaH = h
        } else {
            areaLeft = activeInFrame.left; areaTop = activeInFrame.top
            areaW = activeInFrame.width(); areaH = activeInFrame.height()
            if (activeInFrame.left != 0 || activeInFrame.top != 0 || areaW != w || areaH != h) {
                ifd.long(50829, activeInFrame.top, activeInFrame.left, activeInFrame.bottom, activeInFrame.right)
            }
        }
        val cropRect: Rect = if (zoom != null) {
            // relative to the active area (soft crop) or to the stored pixels (hard crop)
            val ox = if (hardCrop) stored.left else activeInFrame.left
            val oy = if (hardCrop) stored.top else activeInFrame.top
            Rect(zoom.left - ox, zoom.top - oy, zoom.right - ox, zoom.bottom - oy)
        } else {
            val m = if (areaW > 64 && areaH > 64) 8 else 0
            Rect(m, m, areaW - m, areaH - m)
        }
        ifd.long(50719, cropRect.left, cropRect.top)
        ifd.long(50720, cropRect.width(), cropRect.height())

        // Colour.
        if (!mono) {
            c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { ifd.srational(50721, matrix(it)) }
            c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.let { ifd.srational(50722, matrix(it)) }
            c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)?.let { ifd.srational(50723, matrix(it)) }
            c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)?.let { ifd.srational(50724, matrix(it)) }
            c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.let { ifd.srational(50964, matrix(it)) }
            c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.let { ifd.srational(50965, matrix(it)) }
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.let { ifd.short(50778, it) }
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.let { ifd.short(50779, it.toInt()) }
            val neutral: Array<Rational>? = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
            if (neutral != null && neutral.size >= 3) {
                ifd.rational(50728, LongArray(6) { i ->
                    val q = neutral[i / 2]
                    if (i % 2 == 0) q.numerator.toLong().coerceAtLeast(1) else q.denominator.toLong().coerceAtLeast(1)
                })
            } else {
                ifd.rational(50728, longArrayOf(1, 2, 1, 1, 1, 2))
            }
        }

        // Noise model, one (S, O) pair per colour plane.
        r.get(CaptureResult.SENSOR_NOISE_PROFILE)?.let { np ->
            if (mono && np.isNotEmpty()) {
                ifd.doubles(51041, doubleArrayOf(np[0].first, np[0].second))
            } else if (np.size >= 4) {
                val s = DoubleArray(3)
                val o = DoubleArray(3)
                val n = IntArray(3)
                for (pos in 0 until 4) {
                    val col = cfaColors[pos].toInt()
                    s[col] += np[pos].first; o[col] += np[pos].second; n[col]++
                }
                ifd.doubles(51041, DoubleArray(6) { i -> (if (i % 2 == 0) s[i / 2] else o[i / 2]) / max(1, n[i / 2]) })
            }
        }

        // Lens shading as GainMap opcodes (applied by the raw converter, the samples stay untouched).
        if (!mono) {
            runCatching { gainMaps(r, cfaChannel, areaW, areaH, activeInFrame, stored, hardCrop, qx, qy) }
                .onFailure { FLog.w(TAG, "No gain map", it) }
                .getOrNull()?.let { ifd.undefined(51009, it) }
        }

        // Exif.
        val exif = Ifd()
        exif.undefined(36864, "0230".toByteArray(Charsets.US_ASCII))
        r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exif.rational(33434, longArrayOf(it / 1000, 1_000_000)) }
        r.get(CaptureResult.LENS_APERTURE)?.let { exif.rational(33437, longArrayOf((it * 100).toLong(), 100)) }
        r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso ->
            val boost = r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
            exif.short(34855, (iso.toLong() * boost / 100).coerceIn(1, 65535).toInt())
        }
        r.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { exif.rational(37386, longArrayOf((it * 1000).toLong(), 1000)) }
        exif.ascii(36867, SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(p.timeMs)))

        // Layout: header, IFD0 (+data), Exif IFD (+data), pixels.
        val ifd0Size = ifd.size()
        val exifOffset = 8 + ifd0Size
        val pixelOffset = exifOffset + exif.size()
        ifd.long(34665, exifOffset)
        ifd.long(273, pixelOffset)
        val head = ByteBuffer.allocate(pixelOffset).order(ByteOrder.LITTLE_ENDIAN)
        head.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        ifd.writeTo(head, 8)
        exif.writeTo(head, exifOffset)
        out.write(head.array(), 0, pixelOffset)

        // Pixels, row by row (the source may be padded and is little endian already).
        val src = frame.data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val rowBytes = w * 2
        val rows = max(1, min(h, (1 shl 20) / rowBytes))
        val chunk = ByteArray(rows * rowBytes)
        var y = 0
        while (y < h) {
            val n = min(rows, h - y)
            for (i in 0 until n) {
                src.position((stored.top + y + i) * frame.rowStride + stored.left * 2)
                src.get(chunk, i * rowBytes, rowBytes)
            }
            out.write(chunk, 0, n * rowBytes)
            y += n
        }
        out.flush()
        FLog.i(TAG, "DNG ${w}x$h crop=${p.crop} zoom=$zoom active=$activeInFrame levelScale=${p.levelScale}")
    }

    private fun matrix(t: ColorSpaceTransform): LongArray {
        val q = arrayOfNulls<Rational>(9)
        t.copyElements(q, 0)
        return LongArray(18) { i ->
            val e = q[i / 2]!!
            if (i % 2 == 0) e.numerator.toLong() else e.denominator.toLong().let { if (it == 0L) 1 else it }
        }
    }

    /** OpcodeList2 with one GainMap per place of the colour pattern ([qx] x [qy] pixels share a filter). Always big endian. */
    private fun gainMaps(
        r: CaptureResult, cfaChannel: IntArray, areaW: Int, areaH: Int, activeInFrame: Rect, stored: Rect, hardCrop: Boolean,
        qx: Int, qy: Int,
    ): ByteArray? {
        val map = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) ?: return null
        val mw = map.columnCount
        val mh = map.rowCount
        if (mw < 2 || mh < 2) return null
        // Part of the active area that the stored pixels cover, 0..1.
        val u0: Float
        val v0: Float
        val u1: Float
        val v1: Float
        if (hardCrop) {
            u0 = (stored.left - activeInFrame.left).toFloat() / activeInFrame.width()
            v0 = (stored.top - activeInFrame.top).toFloat() / activeInFrame.height()
            u1 = (stored.right - activeInFrame.left).toFloat() / activeInFrame.width()
            v1 = (stored.bottom - activeInFrame.top).toFloat() / activeInFrame.height()
        } else {
            u0 = 0f; v0 = 0f; u1 = 1f; v1 = 1f
        }
        fun sample(ch: Int, u: Float, v: Float): Float {
            val fx = (u.coerceIn(0f, 1f)) * (mw - 1)
            val fy = (v.coerceIn(0f, 1f)) * (mh - 1)
            val x0 = fx.toInt().coerceAtMost(mw - 2)
            val y0 = fy.toInt().coerceAtMost(mh - 2)
            val ax = fx - x0
            val ay = fy - y0
            val a = map.getGainFactor(ch, x0, y0) * (1 - ax) + map.getGainFactor(ch, x0 + 1, y0) * ax
            val b = map.getGainFactor(ch, x0, y0 + 1) * (1 - ax) + map.getGainFactor(ch, x0 + 1, y0 + 1) * ax
            return a * (1 - ay) + b * ay
        }
        val perOp = 76 + mw * mh * 4
        val repX = 2 * qx
        val repY = 2 * qy
        val buf = ByteBuffer.allocate(4 + repX * repY * (16 + perOp)).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(repX * repY)
        for (place in 0 until repX * repY) {
            val top = place / repX
            val left = place % repX
            val pos = cell(top, left, qx, qy)
            buf.putInt(9) // GainMap
            buf.putInt(0x01030000)
            buf.putInt(1) // optional: a reader that cannot apply it may skip it
            buf.putInt(perOp)
            buf.putInt(top).putInt(left).putInt(areaH).putInt(areaW)
            buf.putInt(0).putInt(1) // plane, planes
            buf.putInt(repY).putInt(repX) // row pitch, column pitch
            buf.putInt(mh).putInt(mw)
            buf.putDouble(1.0 / (mh - 1)).putDouble(1.0 / (mw - 1))
            buf.putDouble(0.0).putDouble(0.0)
            buf.putInt(1)
            for (y in 0 until mh) {
                for (x in 0 until mw) {
                    val u = u0 + (u1 - u0) * x / (mw - 1)
                    val v = v0 + (v1 - v0) * y / (mh - 1)
                    buf.putFloat(sample(cfaChannel[pos], u, v))
                }
            }
        }
        return buf.array()
    }

    /** One TIFF directory. Values are little endian. */
    private class Ifd {
        private class Entry(val type: Int, val count: Int, val data: ByteArray)

        private val entries = TreeMap<Int, Entry>()

        private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

        fun short(tag: Int, vararg v: Int) {
            val b = le(v.size * 2)
            v.forEach { b.putShort(it.toShort()) }
            entries[tag] = Entry(3, v.size, b.array())
        }

        fun long(tag: Int, vararg v: Int) {
            val b = le(v.size * 4)
            v.forEach { b.putInt(it) }
            entries[tag] = Entry(4, v.size, b.array())
        }

        fun ascii(tag: Int, s: String) {
            val bytes = s.toByteArray(Charsets.US_ASCII) + 0
            entries[tag] = Entry(2, bytes.size, bytes)
        }

        fun bytes(tag: Int, v: ByteArray) {
            entries[tag] = Entry(1, v.size, v)
        }

        fun undefined(tag: Int, v: ByteArray) {
            entries[tag] = Entry(7, v.size, v)
        }

        /** [v] holds numerator, denominator pairs. */
        fun rational(tag: Int, v: LongArray) {
            val b = le(v.size * 4)
            v.forEach { b.putInt(it.coerceIn(0, 0xFFFFFFFFL).toInt()) }
            entries[tag] = Entry(5, v.size / 2, b.array())
        }

        fun srational(tag: Int, v: LongArray) {
            val b = le(v.size * 4)
            v.forEach { b.putInt(it.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()) }
            entries[tag] = Entry(10, v.size / 2, b.array())
        }

        fun doubles(tag: Int, v: DoubleArray) {
            val b = le(v.size * 8)
            v.forEach { b.putDouble(it) }
            entries[tag] = Entry(12, v.size, b.array())
        }

        private fun pad(n: Int) = (n + 1) and 1.inv()

        fun size(): Int = 2 + entries.size * 12 + 4 + entries.values.sumOf { if (it.data.size > 4) pad(it.data.size) else 0 }

        fun writeTo(out: ByteBuffer, offset: Int) {
            out.position(offset)
            out.putShort(entries.size.toShort())
            var dataAt = offset + 2 + entries.size * 12 + 4
            for ((tag, e) in entries) {
                out.putShort(tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
                if (e.data.size > 4) {
                    out.putInt(dataAt)
                    val back = out.position()
                    out.position(dataAt)
                    out.put(e.data)
                    out.position(back)
                    dataAt += pad(e.data.size)
                } else {
                    out.put(e.data)
                    repeat(4 - e.data.size) { out.put(0) }
                }
            }
            out.putInt(0) // no next IFD
        }
    }
}
