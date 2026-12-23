package red.elevated.ossfocus.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.media.Image
import android.os.SystemClock
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.proc.NativeProc
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Panoramas put together on a sphere (the picture work is in panosphere.cpp).
 *
 * The phone's rotation sensor says where the camera looks for every frame; the lens' focal length says how much
 * of the sphere a frame takes in. Four kinds are built on that:
 *  - a sweep to any side: frames are taken as the camera turns, into a strip of even angles;
 *  - a whole sphere, a flat wide-angle picture and a fisheye: the viewfinder shows dots to point at, and a frame
 *    is taken whenever the phone rests on one.
 *
 * The canvas is fixed to the ground, not to the phone: the horizon comes out level however the phone was held.
 * All calls come from the camera's image thread, apart from [result] and [release] once the frames have stopped.
 */
internal class PanoEngine(
    val type: PanoType,
    private val motion: Motion,
    private val sensorOrientation: Int,
    private val front: Boolean,
    /** The focal length of a frame in units of its width, from the camera's own data. */
    private val focalRel: Float,
    /** What earlier panoramas found that focal length to be off by (1 = nothing known). */
    private val lensKnown: Float,
    /** The camera stamps its frames on the clock the sensors use. */
    private val sameClock: Boolean,
    /** The widest a whole sphere may be, by how much memory the phone has. */
    private val maxRound: Int = MAX_ROUND,
) {
    class Result(val bitmap: Bitmap, val xmp: String?, val what: String)

    private var handle = 0L
    private val camInDevice = PanoMath.cameraInDevice(sensorOrientation, front)
    private var w = 0
    private var h = 0
    private var f = 0f
    private var ref: FloatArray? = null
    private var canvasW = 0
    private var canvasH = 0
    private var canvasF = 0f
    private var cx = 0f
    private var cy = 0f
    private var stampOff = Long.MIN_VALUE
    private val t0 = SystemClock.elapsedRealtime()
    private var thumb: Bitmap? = null
    private var last: FloatArray? = null

    // The first frame, kept until the lens has been checked against how far the picture really moves: an eighth-size
    // copy to compare with, where it looked, and (for the kinds that lay it down at once) the frame itself.
    private var small0: ByteBuffer? = null
    private var m0: FloatArray? = null
    private var first: Array<ByteBuffer>? = null
    private val firstStride = IntArray(3)
    private var lensChecked = false
    private var lensFromPicture = false

    // Sweeps
    private var start: FloatArray? = null
    private var axis: FloatArray? = null
    private var turnOut = 0
    private var lon0 = 0f
    private var lonEnd = 0f
    private var lonLaid = 0f
    private var lonNow = 0f
    private var latNow = 0f
    private var step = 10f
    private var alongPx = 0
    private var fovAlong = 60f
    private var fovAcross = 60f

    // Dots
    private var targets: List<FloatArray> = emptyList()
    private var taken = BooleanArray(0)
    private var holdOn = -1
    private var holdSince = 0L

    /** The dot the camera points at, and since when: the longer it waits there, the less still it has to be. */
    private var aimOn = -1
    private var aimSince = 0L
    private var aimTold = 0L
    private var limitNow = 0f
    private var reach = PanoMath.FISHEYE_REACH

    /** Frames on the canvas. */
    var frames = 0
        private set

    /** Frames looked at. */
    var seen = 0
        private set

    /** Nothing more to add: the strip has reached its end, or every dot is taken. */
    var full = false
        private set

    /** Set when the panorama cannot go on; said to the user. */
    var failed: String? = null
        private set

    /** What the lens was found to be off by, over all frames so far; 1 until it has been measured. */
    var lens = 1f
        private set
    private var lensMeasured = 0

    /** True when the lens was measured well enough for the result to be worth keeping for next time. */
    val lensSure: Boolean get() = lensMeasured >= 5 || lensFromPicture

    /** The focal length in use as a multiple of the camera's own figure, with all that was known and found. */
    val lensTotal: Float get() = if (w > 0 && focalRel > 0f) f * lens / (focalRel * w) else 1f

    @Volatile var guide: PanoGuide = PanoGuide(type, running = true, note = if (type == PanoType.SWEEP) null else "Hold still")
        private set

    @Synchronized
    fun add(img: Image, exposureNs: Long, skewNs: Long) {
        if (failed != null || full) return
        seen++
        if (w == 0) {
            w = img.width
            h = img.height
            f = focalRel * w * lensKnown
            FLog.i(TAG, "${type.label}: frames of ${w}x$h, focal length ${f.roundToInt()} px (${"%.1f".format(PanoMath.fov(w, f))} x ${"%.1f".format(PanoMath.fov(h, f))} degrees)" +
                (if (lensKnown != 1f) ", ${"%.4f".format(lensKnown)} of the camera's own figure as learned" else "") + ", rotation sensor '${motion.name}'")
        }
        val stamp = img.timestamp
        if (stampOff == Long.MIN_VALUE) {
            val real = SystemClock.elapsedRealtimeNanos()
            val mono = System.nanoTime()
            // A camera that does not promise the sensors' clock uses the one that stops in sleep: tell by which is nearer.
            stampOff = if (sameClock || abs(real - stamp) <= abs(mono - stamp)) 0L else real - mono
            if (stampOff != 0L) FLog.i(TAG, "${type.label}: the camera's clock is ${stampOff / 1_000_000} ms behind the sensors', allowed for")
        }
        // The middle of the exposure of the middle row.
        val t = stamp + stampOff + exposureNs / 2 + (if (skewNs > 0) skewNs else 16_000_000L) / 2
        val r = motion.at(t)
        if (r == null || t > motion.newest + 60_000_000L) {
            if (SystemClock.elapsedRealtime() - t0 > 2000 && frames == 0) failed = "The rotation sensor sends nothing"
            return
        }
        val m = PanoMath.mul(r, camInDevice)
        last = m
        val speed = motion.speed()
        if (type == PanoType.SWEEP) sweep(img, m, speed, exposureNs) else dots(img, m, speed, exposureNs)
    }

    // -----------------------------------------------------------------------------------------------------
    // Sweep
    // -----------------------------------------------------------------------------------------------------

    private fun sweep(img: Image, m: FloatArray, speed: Float, exposureNs: Long) {
        val forward = PanoMath.column(m, 2)
        val frame = ref
        if (frame == null) {
            val s = start
            if (s == null) {
                start = m
                m0 = m
                small0 = small(img)
                return
            }
            // Which way is the phone being turned? Decided once it has moved eight degrees: by then the picture has
            // moved far enough to tell the lens' true focal length from it as well.
            val turned = PanoMath.turn(s, m)
            val right = PanoMath.unit(PanoMath.cross(forward, PanoMath.UP), 0.2f)
            val yaw = -PanoMath.dot(turned, PanoMath.UP)
            val pitch = if (right != null) PanoMath.dot(turned, right) else 0f
            if (max(abs(yaw), abs(pitch)) < sin(CHECK_AT * PanoMath.DEG)) return
            checkLens(img, m)
            val level = abs(yaw) >= abs(pitch)
            val about = if (level) (if (yaw > 0) floatArrayOf(0f, 0f, -1f) else PanoMath.UP) else (if (pitch > 0) right!! else floatArrayOf(-right!![0], -right[1], -right[2]))
            // The finished strip lies along its canvas; this is how far it is turned to stand as the scene does.
            turnOut = if (level) (if (yaw > 0) 0 else 180) else (if (pitch > 0) 270 else 90)
            // Which of the frame's sides runs along the sweep: the one that is square to the axis.
            val xAcross = abs(PanoMath.dot(PanoMath.column(m, 0), about)) > abs(PanoMath.dot(PanoMath.column(m, 1), about))
            fovAlong = if (xAcross) PanoMath.fov(h, f) else PanoMath.fov(w, f)
            fovAcross = if (xAcross) PanoMath.fov(w, f) else PanoMath.fov(h, f)
            canvasF = min(f, maxF)
            canvasW = PanoMath.round(canvasF)
            canvasF = canvasW / (2 * PI).toFloat()
            // Room for a hand that does not keep its line: nine degrees either side.
            canvasH = (((fovAcross + 2 * SLACK) * PanoMath.DEG * canvasF).toInt() + 7) / 8 * 8
            cx = canvasW / 2f
            cy = canvasH / 2f
            lon0 = -(180f - fovAlong / 2 - 3f)
            lonEnd = lon0 + (MAX_SWEEP - fovAlong)
            step = fovAlong * 0.28f
            alongPx = (fovAlong * PanoMath.DEG * canvasF).toInt()
            val made = PanoMath.sweepFrame(forward, about, lon0)
            if (made == null) {
                // Looking along the axis it is turned about: no strip that way.
                start = m
                return
            }
            if (!begin(0, false, 0)) return
            axis = about
            ref = made
            FLog.i(TAG, "Sweep ${arrayOf("to the right", "downwards", "to the left", "upwards")[turnOut / 90]}: strip of up to ${canvasW}x$canvasH, " +
                "a frame every ${"%.1f".format(step)} degrees, ${"%.0f".format(MAX_SWEEP)} degrees at most")
            lonLaid = lon0
            lonNow = lon0
            lay(img, PanoMath.mul(PanoMath.transpose(made), m))
            small0 = null
            update(m, speed, exposureNs)
            return
        }
        val q = PanoMath.mul(PanoMath.transpose(frame), m)
        val lon = atan2(q[2], q[8]) / PanoMath.DEG
        latNow = atan2(-q[5], hypot(q[2], q[8])) / PanoMath.DEG
        // Turned back past the start: the angle jumps to the far end. Not part of the strip.
        if (lon > lonEnd + 6f && lonNow < lon0 + 90f) {
            update(m, speed, exposureNs)
            return
        }
        lonNow = lon
        if (lon - lonLaid >= step) {
            lonLaid = lon
            lay(img, q)
        }
        if (lon >= lonEnd) full = true
        update(m, speed, exposureNs)
    }

    // -----------------------------------------------------------------------------------------------------
    // Sphere, wide angle, fisheye
    // -----------------------------------------------------------------------------------------------------

    private fun dots(img: Image, m: FloatArray, speed: Float, exposureNs: Long) {
        val forward = PanoMath.column(m, 2)
        var frame = ref
        if (frame == null) {
            frame = if (type == PanoType.SPHERE) PanoMath.levelFrame(forward) else PanoMath.viewFrame(forward, PanoMath.column(m, 0))
            if (frame == null) {
                guide = PanoGuide(type, running = true, note = "Point the camera at the horizon to begin")
                return
            }
            if (!layout(m)) return
            ref = frame
        }
        // Once the phone has turned a little from the first frame: does the picture move as far as the lens' focal
        // length says it should? If not, the camera's figure is wrong, and everything is laid out again by the picture's.
        val base = m0
        if (frames == 1 && !lensChecked && base != null && PanoMath.angle(PanoMath.column(base, 2), forward) >= CHECK_AT) {
            val kept = first
            if (checkLens(img, m) && kept != null) {
                NativeProc.panoFree(handle)
                handle = 0L
                frames = 0
                if (!layout(base)) return
                taken[0] = true
                lay(kept[0], firstStride[0], kept[1], kept[2], firstStride[1], firstStride[2], PanoMath.mul(PanoMath.transpose(frame), base))
            }
            first = null
            small0 = null
        }
        val q = PanoMath.mul(PanoMath.transpose(frame), m)
        val d = PanoMath.column(q, 2)
        var best = -1
        var bestAngle = 999f
        for (i in targets.indices) {
            if (taken[i]) continue
            val a = PanoMath.angle(d, targets[i])
            if (a < bestAngle) {
                bestAngle = a
                best = i
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (best >= 0 && bestAngle <= CATCH) {
            if (aimOn != best) {
                aimOn = best
                aimSince = now
                aimTold = now
            }
        } else {
            aimOn = -1
        }
        // A hand never holds a phone as still as a tripod: after 0.6 s on the dot the bar comes down, and by
        // about 3 s any frame is taken. A slightly soft frame beats a panorama that never begins.
        val waited = if (aimOn >= 0) now - aimSince else 0L
        val limit = (stillBelow(exposureNs) * (1f + ((waited - PATIENCE_MS).toFloat() / PATIENCE_MS).coerceAtLeast(0f))).coerceAtMost(30f)
        limitNow = limit
        if (aimOn >= 0 && speed > limit && now - aimTold >= 1000) {
            aimTold = now
            FLog.d(TAG, "${type.label}: on dot ${best + 1} for $waited ms, ${"%.1f".format(bestAngle)} degrees off, turning at ${"%.1f".format(speed)} degrees a second (taken under ${"%.1f".format(limit)})")
        }
        if (best >= 0 && bestAngle <= CATCH && speed <= limit) {
            if (holdOn != best) {
                holdOn = best
                holdSince = now
            }
            if (now - holdSince >= HOLD_MS) {
                taken[best] = true
                holdOn = -1
                aimOn = -1
                FLog.d(TAG, "${type.label}: frame ${frames + 1} on dot ${best + 1}, ${"%.1f".format(bestAngle)} degrees off at ${"%.1f".format(speed)} degrees a second (under ${"%.1f".format(limit)}), after $waited ms on it")
                if (frames == 0 && !lensChecked) {
                    // Kept until the lens is checked, which may mean laying this frame a second time.
                    val p = img.planes
                    m0 = m
                    small0 = small(img)
                    first = Array(3) { i -> ByteBuffer.allocateDirect(p[i].buffer.capacity()).apply { put(p[i].buffer.duplicate().apply { clear() }); rewind() } }
                    firstStride[0] = p[0].rowStride
                    firstStride[1] = p[1].rowStride
                    firstStride[2] = p[1].pixelStride
                }
                lay(img, q)
                if (taken.all { it }) full = true
            }
        } else {
            holdOn = -1
        }
        update(m, speed, exposureNs)
    }

    /** Where to point and how large a canvas, from the focal length as it stands. [m]: the camera when the panorama began. */
    private fun layout(m: FloatArray): Boolean {
        // What a frame takes in across and up, the phone held as it is: the picture's x axis stands upright on a
        // phone held upright.
        val upright = abs(PanoMath.dot(PanoMath.column(m, 0), PanoMath.UP)) > abs(PanoMath.dot(PanoMath.column(m, 1), PanoMath.UP))
        val hfov = if (upright) PanoMath.fov(h, f) else PanoMath.fov(w, f)
        val vfov = if (upright) PanoMath.fov(w, f) else PanoMath.fov(h, f)
        val wrap: Boolean
        val proj: Int
        when (type) {
            PanoType.SPHERE -> {
                targets = PanoMath.sphereTargets(hfov, vfov)
                canvasW = min(PanoMath.round(min(f, maxF)), maxRound / 8 * 8)
                canvasH = canvasW / 2
                canvasF = canvasW / (2 * PI).toFloat()
                wrap = true
                proj = 0
            }
            PanoType.WIDE -> {
                targets = PanoMath.wideTargets(hfov, vfov)
                canvasF = min(f, maxF)
                canvasW = 2 * PanoMath.flat(max(PanoMath.WIDE_HALF_X, hfov / 2).coerceAtMost(62f) + 3f, canvasF) / 8 * 8
                canvasH = 2 * PanoMath.flat(max(PanoMath.WIDE_HALF_Y, vfov / 2).coerceAtMost(62f) + 3f, canvasF) / 8 * 8
                wrap = false
                proj = 1
            }
            else -> {
                targets = PanoMath.fisheyeTargets(hfov, vfov)
                // The outermost ring's frames reach half their shorter side beyond it.
                val outer = targets.maxOf { PanoMath.angle(it, floatArrayOf(0f, 0f, 1f)) }
                reach = min(PanoMath.FISHEYE_REACH, outer + min(hfov, vfov) / 2 - 3f)
                canvasF = min(f / 2, maxF * 0.43f)
                val radius = 2 * canvasF * tan(reach / 2 * PanoMath.DEG)
                canvasW = (2 * radius.toInt() + 16) / 8 * 8
                canvasH = canvasW
                wrap = false
                proj = 2
            }
        }
        cx = canvasW / 2f
        cy = canvasH / 2f
        taken = BooleanArray(targets.size)
        holdOn = -1
        // A whole sphere has to close on itself, which a focal length a few percent off does not allow: there the
        // first frames are used to measure it finely.
        if (!begin(proj, wrap, if (type == PanoType.SPHERE) 4 else 0)) return false
        FLog.i(TAG, "${type.label}: ${targets.size} frames to take (one takes in ${"%.0f".format(hfov)} x ${"%.0f".format(vfov)} degrees), canvas ${canvasW}x$canvasH")
        return true
    }

    /** A frame's brightness at an eighth of its size, to tell how far the picture moves. */
    private fun small(img: Image): ByteBuffer? {
        val out = ByteBuffer.allocateDirect((w / 8) * (h / 8))
        val p = img.planes[0]
        return if (NativeProc.panoSmall(p.buffer, p.rowStride, w, h, out) == 0) out else null
    }

    /**
     * Compares how far the picture has moved since the first frame with how far the phone has turned: that gives the
     * focal length without taking the camera's word for it. A phone that reports the lens wrongly (or not at all)
     * is found out here; true when the focal length was changed.
     */
    private fun checkLens(img: Image, m: FloatArray): Boolean {
        if (lensChecked) return false
        lensChecked = true
        val a = small0 ?: return false
        val base = m0 ?: return false
        val b = small(img) ?: return false
        val out = FloatArray(3)
        if (NativeProc.panoShift(a, b, w / 8, h / 8, out) != 0) return false
        val turned = PanoMath.angle(PanoMath.column(base, 2), PanoMath.column(m, 2))
        val moved = hypot(out[0], out[1]) * 8
        if (out[2] < 1.6f || moved < 16f || turned < 3f) {
            FLog.i(TAG, "${type.label}: too little to see in the picture to check the focal length (sure ${"%.2f".format(out[2])}), the camera's figure stands")
            return false
        }
        val found = PanoMath.focalFromShift(moved, turned, if (abs(out[0]) >= abs(out[1])) w else h)
        val off = found / f
        FLog.i(TAG, "${type.label}: the picture moved ${moved.roundToInt()} px while the phone turned ${"%.1f".format(turned)} degrees: focal length ${found.roundToInt()} px by that, " +
            "${f.roundToInt()} px by the camera" + (if (off in LENS_OK) ", close enough" else ": the camera's figure is wrong, the picture's is used"))
        // The picture's word is good to a twentieth or so: it is for finding a camera that reports something else
        // altogether, not for improving on one that is nearly right (the frames themselves do that, far finer).
        if (off in LENS_OK) return false
        f = found
        lensFromPicture = true
        return true
    }

    /** Turning slower than this (degrees a second) smears a frame by less than a pixel and a half. */
    private fun stillBelow(exposureNs: Long): Float {
        if (exposureNs <= 0 || f <= 0) return 5f
        // What smears a frame by two and a half pixels during its exposure; a hand at rest turns at 1 to 4 degrees a second.
        return (2.5f / (exposureNs / 1e9f * f) / PanoMath.DEG).coerceIn(4f, 12f)
    }

    /** Sweeping faster than this smears the frames by more than three pixels. */
    private fun fastAbove(exposureNs: Long): Float {
        if (exposureNs <= 0 || f <= 0) return 45f
        return (3f / (exposureNs / 1e9f * f) / PanoMath.DEG).coerceIn(12f, 70f)
    }

    // -----------------------------------------------------------------------------------------------------

    private fun begin(proj: Int, wrap: Boolean, keep: Int): Boolean {
        // What is taken frame by frame keeps its frames to the end, when all of them are put together at once.
        handle = NativeProc.panoBegin(proj, canvasW, canvasH, canvasF, cx, cy, wrap, keep, lens, type != PanoType.SWEEP)
        if (handle == 0L) {
            FLog.e(TAG, "${type.label}: no canvas of ${canvasW}x$canvasH")
            failed = "Not enough memory for this panorama"
            return false
        }
        return true
    }

    private val info = FloatArray(8)

    /** The finest a canvas may be, pixels a radian: what the widest sphere allowed comes to, with a little to spare for strips. */
    private val maxF = min(MAX_F, maxRound / (2 * PI).toFloat() * 1.37f)

    private fun lay(img: Image, q: FloatArray) {
        val p = img.planes
        val before = frames
        lay(p[0].buffer, p[0].rowStride, p[1].buffer, p[2].buffer, p[1].rowStride, p[1].pixelStride, q)
        if (frames > before && type != PanoType.SWEEP) {
            runCatching { shots += Taken(picture(img), q.copyOf()) }.onFailure { FLog.w(TAG, "${type.label}: no small picture of frame $frames: $it") }
        }
    }

    /** A frame that was taken: its small picture and the camera as it stood. */
    private class Taken(val picture: Bitmap, val q: FloatArray)

    private val shots = ArrayList<Taken>()

    /** The frame at about 280 pixels across, in colour, as the sensor delivered it. */
    private fun picture(img: Image): Bitmap {
        val step = max(1, w / 280)
        val ow = w / step
        val oh = h / step
        val yp = img.planes[0]
        val up = img.planes[1]
        val vp = img.planes[2]
        val yb = yp.buffer
        val ub = up.buffer
        val vb = vp.buffer
        val px = IntArray(ow * oh)
        val ulim = ub.limit() - 1
        val vlim = vb.limit() - 1
        for (j in 0 until oh) {
            val row = j * step
            val yrow = row * yp.rowStride
            val crow = (row / 2) * up.rowStride
            for (i in 0 until ow) {
                val col = i * step
                val y = (yb.get(yrow + col).toInt() and 0xff).toFloat()
                val ci = crow + (col / 2) * up.pixelStride
                val u = (ub.get(min(ci, ulim)).toInt() and 0xff) - 128
                val v = (vb.get(min(ci, vlim)).toInt() and 0xff) - 128
                val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
                val g = (y - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
                val b = (y + 1.772f * u).toInt().coerceIn(0, 255)
                px[j * ow + i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
    }

    private fun lay(y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, uvStride: Int, uvPixel: Int, q: FloatArray) {
        val began = SystemClock.elapsedRealtime()
        val n = NativeProc.panoAdd(handle, y, yStride, u, v, uvStride, uvPixel, w, h, q, f, f, (w - 1) / 2f, (h - 1) / 2f, true, info)
        if (n < 0) {
            FLog.w(TAG, "${type.label}: frame $seen was not taken ($n)")
            return
        }
        frames = n
        lens = info[5]
        if (info[7] != 0f) lensMeasured++
        val took = SystemClock.elapsedRealtime() - began
        if (frames <= 4 || frames % 8 == 0 || info[6] != 0f || took > 400) {
            FLog.d(TAG, "${type.label}: frame $frames laid in $took ms, moved by ${"%.1f".format(info[0])}, ${"%.1f".format(info[1])} px and " +
                "${"%.2f".format(info[2])} degrees to fit (${(info[3] * 100).roundToInt()}% of it on what was there, sure ${"%.1f".format(info[4])})" +
                (if (info[6] != 0f) "; the focal length is ${"%.4f".format(lens)} of what the camera says, canvas laid again" else ""))
        }
        thumb = small()
    }

    /** A small picture of the canvas so far, for the viewfinder. */
    private fun small(): Bitmap? {
        val box = IntArray(4)
        if (type == PanoType.SWEEP) {
            if (NativeProc.panoBounds(handle, false, box) != 1) return null
            val bw = box[2] - box[0] + 1
            val bh = box[3] - box[1] + 1
            val oh = 64
            val ow = (oh.toLong() * bw / bh).toInt().coerceIn(16, 640)
            val px = IntArray(ow * oh)
            if (NativeProc.panoPreview(handle, px, ow, oh, box[0], box[1], box[2], box[3]) != 0) return null
            val flat = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
            // The strip runs to the canvas' right; in the viewfinder it runs to the side the phone is turned to.
            val side = guide.grow.takeIf { it >= 0 } ?: growSide() ?: 1
            if (side == 1 && !front) return flat
            val mx = Matrix()
            if (front) mx.preScale(1f, -1f)
            mx.postRotate(((side + 3) % 4) * 90f)
            return Bitmap.createBitmap(flat, 0, 0, ow, oh, mx, false)
        }
        val ow = if (type == PanoType.SPHERE) 192 else 144
        val oh = (ow.toLong() * canvasH / canvasW).toInt().coerceAtLeast(8)
        val px = IntArray(ow * oh)
        if (NativeProc.panoPreview(handle, px, ow, oh, 0, 0, canvasW - 1, canvasH - 1) != 0) return null
        return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
    }

    /** The side of the viewfinder the strip grows towards: where the picture's own movement points. */
    private fun growSide(): Int? {
        val m = last ?: return null
        val a = axis ?: return null
        val along = PanoMath.apply(PanoMath.transpose(m), PanoMath.cross(a, PanoMath.column(m, 2)))
        return PanoMath.viewSide(along[0], along[1], sensorOrientation, front)
    }

    private fun update(m: FloatArray, speed: Float, exposureNs: Long) {
        val frame = ref ?: return
        if (type == PanoType.SWEEP) {
            val a = axis ?: return
            // Towards the top of the strip is against the axis it is turned about.
            val up = PanoMath.apply(PanoMath.transpose(m), floatArrayOf(-a[0], -a[1], -a[2]))
            val fast = speed > fastAbove(exposureNs)
            guide = PanoGuide(
                type, running = true, grow = growSide() ?: 1,
                // The band in the viewfinder stands for the longest sweep there is; this much of it is taken.
                fill = ((lonNow - lon0 + fovAlong) / MAX_SWEEP).coerceIn(0f, 1f),
                ratio = MAX_SWEEP / (fovAcross + 2 * SLACK),
                drift = (latNow / SLACK).coerceIn(-1f, 1f),
                driftSide = PanoMath.viewSide(up[0], up[1], sensorOrientation, front),
                fast = fast, strip = thumb, done = frames,
                note = when {
                    fast -> "Slow down"
                    abs(latNow) > SLACK * 0.75f -> "Keep the arrow on the line"
                    else -> null
                },
            )
            return
        }
        val q = PanoMath.mul(PanoMath.transpose(frame), m)
        val qt = PanoMath.transpose(q)
        val d = PanoMath.column(q, 2)
        val out = ArrayList<PanoDot>()
        var nearest = -1
        var nearestAngle = 999f
        for (i in targets.indices) {
            if (taken[i]) continue
            val a = PanoMath.angle(d, targets[i])
            if (a < nearestAngle) {
                nearestAngle = a
                nearest = i
            }
        }
        for (i in targets.indices) {
            if (taken[i]) continue
            val a = PanoMath.angle(d, targets[i])
            // Only what is near enough to turn to next; the nearest one always.
            if (a > 80f && i != nearest) continue
            val cam = PanoMath.apply(qt, targets[i])
            val v = PanoMath.toView(cam, f, w, h, sensorOrientation, front)
            val inView = cam[2] > 0.05f && v[0] in 0f..1f && v[1] in 0f..1f
            out += PanoDot(v[0], v[1], inView, i == nearest)
        }
        val across = if (sensorOrientation % 180 == 90) h else w
        val still = speed <= (if (aimOn >= 0 && limitNow > 0f) limitNow else stillBelow(exposureNs))
        // The frames taken hang where they were shot: those in front of the camera, with their corners as seen from here.
        val hung = ArrayList<PanoShot>(shots.size)
        for (s in shots) PanoMath.shotCorners(s.q, q, f, w, h, sensorOrientation, front)?.let { hung += PanoShot(s.picture, it) }
        guide = PanoGuide(
            type, running = true,
            dots = out, shots = hung,
            ring = (tan(CATCH * PanoMath.DEG) * f / across).coerceIn(0.03f, 0.12f),
            hold = if (holdOn >= 0) ((SystemClock.elapsedRealtime() - holdSince).toFloat() / HOLD_MS).coerceIn(0f, 1f) else 0f,
            done = frames, total = targets.size, strip = thumb,
            note = when {
                full -> null
                nearestAngle <= CATCH && !still -> "Hold still"
                frames == 0 && type == PanoType.SPHERE -> "Point at the dot and hold still"
                frames == 0 -> "Hold still"
                else -> "Point at the next dot"
            },
        )
    }

    // -----------------------------------------------------------------------------------------------------
    // Result
    // -----------------------------------------------------------------------------------------------------

    /** The finished picture, upright. Null when there is too little of it. */
    @Synchronized
    fun result(): Result? {
        if (handle == 0L || frames == 0) return null
        // Taken frame by frame, the frames are all still there: they are put together at once, which is far
        // better than the canvas they were laid on one by one. That canvas stays as the way out.
        var oW = canvasW
        var oH = canvasH
        var oF = canvasF
        var oCx = cx
        var oCy = cy
        var composed = false
        if (type != PanoType.SWEEP && frames >= 2) {
            val began = SystemClock.elapsedRealtime()
            val info = FloatArray(16)
            // As fine as the frames are, as far as memory goes.
            val scale = min(f * lens / canvasF, sqrt(0.72f * maxRound * maxRound / (canvasW.toFloat() * canvasH))).coerceIn(1f, 1.6f)
            val rc = try {
                NativeProc.panoCompose(handle, scale, info)
            } catch (t: Throwable) {
                FLog.w(TAG, "${type.label}: putting the frames together failed: $t")
                -9
            }
            if (rc == 0) {
                composed = true
                oW = info[7].toInt()
                oH = info[8].toInt()
                oF = info[9]
                oCx = info[10]
                oCy = info[11]
                FLog.i(
                    TAG,
                    "${type.label}: $frames frames put together at once in ${SystemClock.elapsedRealtime() - began} ms on ${oW}x$oH: ${info[1].toInt()} pairs of frames, " +
                        "${info[2].toInt()} points, ${"%.2f".format(info[3])} px apart before and ${"%.2f".format(info[4])} after, focal length ${"%.4f".format(info[5])} of the camera's, " +
                        "lens bend ${"%.4f".format(info[6])}, brightness steps ${"%.1f".format(info[12])} to ${"%.1f".format(info[13])}",
                )
                // A ring that closes pins the focal length down; a patch of frames does not.
                if (type == PanoType.SPHERE && info[2] >= 200f && frames >= 6) {
                    lens = info[5]
                    lensMeasured = max(lensMeasured, frames - 1)
                }
            } else {
                FLog.w(TAG, "${type.label}: the frames could not be put together at once ($rc): the canvas laid frame by frame is used")
            }
        }
        if (!composed && type == PanoType.SPHERE) {
            val began = SystemClock.elapsedRealtime()
            val settled = NativeProc.panoSettle(handle)
            if (settled > 0f) {
                FLog.i(TAG, "${type.label}: all $frames frames laid again in ${SystemClock.elapsedRealtime() - began} ms, focal length ${"%.4f".format(settled)} of the starting figure (was ${"%.4f".format(lens)})")
                lens = settled
                lensMeasured = max(lensMeasured, frames - 1)
            }
        }
        val box = IntArray(4)
        val whole = type == PanoType.SPHERE && taken.isNotEmpty() && taken.all { it }
        when {
            whole -> {
                box[0] = 0
                box[1] = 0
                box[2] = oW - 1
                box[3] = oH - 1
            }
            type == PanoType.FISHEYE -> {
                // The round picture itself, whatever of it has been taken.
                val radius = (2 * oF * tan(reach / 2 * PanoMath.DEG)).toInt()
                box[0] = (oCx - radius).toInt().coerceAtLeast(0)
                box[1] = (oCy - radius).toInt().coerceAtLeast(0)
                box[2] = (oCx + radius).toInt().coerceAtMost(oW - 1)
                box[3] = (oCy + radius).toInt().coerceAtMost(oH - 1)
            }
            (if (composed) NativeProc.panoComposeBounds(handle, true, box) else NativeProc.panoBounds(handle, true, box)) != 1 -> return null
        }
        var bw = box[2] - box[0] + 1
        var bh = box[3] - box[1] + 1
        if (bw < 64 || bh < 64) return null
        // A strip no longer than a frame and a bit is not a panorama.
        if (type == PanoType.SWEEP && (frames < 3 || bw < alongPx * 5 / 4)) return null
        // Encoders want even sizes.
        bw -= bw % 2
        bh -= bh % 2
        val turn = if (type == PanoType.SWEEP) turnOut else 0
        val quarter = turn == 90 || turn == 270
        val bmp = try {
            Bitmap.createBitmap(if (quarter) bh else bw, if (quarter) bw else bh, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            FLog.e(TAG, "${type.label}: no memory for ${bw}x$bh")
            return null
        }
        val rc = if (composed) NativeProc.panoComposeFinish(handle, bmp, box[0], box[1]) else NativeProc.panoFinish(handle, bmp, box[0], box[1], turn)
        if (rc != 0) {
            FLog.e(TAG, "${type.label}: panoFinish returned $rc")
            bmp.recycle()
            return null
        }
        var xmp: String? = null
        when (type) {
            PanoType.SPHERE -> xmp = gpano(oW, oH, bw, bh, box[0], box[1], frames)
            PanoType.SWEEP -> if (!quarter) {
                // A level strip is a band out of a whole sphere: say where, so viewers can wrap it round.
                val fullW = oW
                val fullH = oW / 2
                val top = if (turn == 0) fullH / 2f - oCy + box[1] else fullH / 2f + oCy - (box[1] + bh - 1)
                if (top >= 0 && top + bh <= fullH) xmp = gpano(fullW, fullH, bw, bh, (fullW - bw) / 2, top.roundToInt(), frames)
            }
            PanoType.FISHEYE -> {
                // Black outside the circle: the corners of the square hold odd ends of the outer frames.
                val c = Canvas(bmp)
                val path = Path()
                path.fillType = Path.FillType.EVEN_ODD
                path.addRect(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), Path.Direction.CW)
                path.addCircle(oCx - box[0], oCy - box[1], 2 * oF * tan(reach / 2 * PanoMath.DEG), Path.Direction.CW)
                c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
            }
            else -> {}
        }
        val what = when (type) {
            PanoType.SWEEP -> "Panorama, $frames frames over ${(lonLaid - lon0 + alongPx / oF / PanoMath.DEG).roundToInt()} degrees"
            PanoType.SPHERE -> if (whole) "Photo Sphere, $frames frames" else "Photo Sphere, $frames of ${targets.size} frames"
            PanoType.WIDE -> "Wide angle, $frames frames"
            PanoType.FISHEYE -> "Fisheye, $frames frames"
        }
        return Result(bmp, xmp, what)
    }

    @Synchronized
    fun release() {
        if (handle != 0L) NativeProc.panoFree(handle)
        handle = 0L
        thumb = null
        shots.clear()
    }

    companion object {
        private const val TAG = "pano"

        /** How far the picture's focal length may differ from the camera's own before the camera is taken to be wrong. */
        private val LENS_OK = 0.85f..1.17f

        /** The lens is checked against the picture once the phone has turned this many degrees. */
        const val CHECK_AT = 8f

        /** A dot counts as pointed at within this many degrees. */
        const val CATCH = 4f

        /** How long on a dot before less stillness is asked for, ms. */
        const val PATIENCE_MS = 600L

        /** The phone has to rest on a dot this long. */
        const val HOLD_MS = 250L

        /** How far a sweep may stray from its line, degrees either side. */
        const val SLACK = 9f

        /** The longest sweep, degrees: short of all the way round, so its end never meets its start. */
        const val MAX_SWEEP = 345f

        /** Canvases are no finer than this many pixels a radian. */
        const val MAX_F = 1300f

        /** A whole sphere is no wider than this. */
        const val MAX_ROUND = 6000

        /**
         * What tells a viewer that a picture is (part of) a sphere of even angles, and which part: the Photo Sphere
         * XMP properties.
         */
        fun gpano(fullW: Int, fullH: Int, w: Int, h: Int, left: Int, top: Int, frames: Int): String =
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                "<rdf:Description rdf:about=\"\" xmlns:GPano=\"http://ns.google.com/photos/1.0/panorama/\"" +
                " GPano:UsePanoramaViewer=\"True\" GPano:ProjectionType=\"equirectangular\"" +
                " GPano:FullPanoWidthPixels=\"$fullW\" GPano:FullPanoHeightPixels=\"$fullH\"" +
                " GPano:CroppedAreaImageWidthPixels=\"$w\" GPano:CroppedAreaImageHeightPixels=\"$h\"" +
                " GPano:CroppedAreaLeftPixels=\"$left\" GPano:CroppedAreaTopPixels=\"$top\"" +
                " GPano:SourcePhotosCount=\"$frames\" GPano:StitchingSoftware=\"OSS Focus\"/>" +
                "</rdf:RDF></x:xmpmeta>"
    }
}
