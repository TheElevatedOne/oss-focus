package red.elevated.ossfocus.camera

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Which part of the camera's picture a video shows, for the two things that move that part about:
 *  - horizon lock: the part is turned against the phone's roll, so the horizon stays level while the phone tilts;
 *  - auto framing: the part goes with the faces the camera reports, slowly, as someone at the camera would.
 *
 * Both only cut out of what the camera delivers, so the camera streams a larger picture than is recorded.
 * Points are in the upright picture (as the viewfinder shows it in the phone's natural position): x to the
 * right and y down, both 0..1. Angles are degrees, clockwise as seen on the screen.
 */
class Framing(private val picW: Float, private val picH: Float) {
    /** How far the lock holds to either side: 0 = off, 180 = all the way round. */
    @Volatile var lockRange = 0f

    /** The picture goes with the faces. */
    @Volatile var follow = false

    /** The cut a view is made with: what turns it, how much closer it is, and where its middle lies. */
    class View(val turn: Float, val zoom: Float, val cx: Float, val cy: Float)

    private var gx = 0f
    private var gy = 1f
    private var haveRoll = false
    private var base = 0
    private var held = false
    private var fx = 0.5f
    private var fy = 0.5f
    private var fz = 1f
    private var tx = 0.5f
    private var ty = 0.5f
    private var tz = 1f
    private var facesAt = 0L
    private var steppedAt = 0L
    private var current = View(0f, 1f, 0.5f, 0.5f)

    private val long = max(picW, picH) / min(picW, picH)

    /**
     * What the gravity sensor says, in the phone's own axes (x to the right of the screen, y to its top). Lying
     * flat there is no roll to speak of: the last one stays.
     */
    @Synchronized
    fun gravity(ax: Float, ay: Float) {
        val n = hypot(ax, ay)
        if (n < 2.5f) return
        val x = -ax / n
        val y = ay / n
        if (!haveRoll) {
            gx = x
            gy = y
            haveRoll = true
        } else {
            // A little smoothing on the direction itself, which has no jump at half a turn as the angle has.
            gx += (x - gx) * 0.35f
            gy += (y - gy) * 0.35f
        }
    }

    /** The phone's roll: 0 upright, 90 with its left side up. */
    @Synchronized
    fun roll(): Float = Math.toDegrees(atan2(gx, gy).toDouble()).toFloat()

    /**
     * The side that counts as up (0, 90, 180 or 270, as the recording will be turned). While a recording runs
     * it is [hold] in place: the picture then stays level to that side however the phone is turned.
     */
    @Synchronized
    fun base(orientation: Int) {
        if (!held) base = ((orientation % 360) + 360) % 360
    }

    @Synchronized
    fun hold(on: Boolean) {
        held = on
    }

    /** Faces as rectangles (left, top, right, bottom) in the upright picture; an empty list when there are none. */
    @Synchronized
    fun faces(boxes: List<FloatArray>, now: Long) {
        if (boxes.isEmpty()) return
        facesAt = now
        var l = 1f
        var t = 1f
        var r = 0f
        var b = 0f
        for (f in boxes) {
            l = min(l, f[0])
            t = min(t, f[1])
            r = max(r, f[2])
            b = max(b, f[3])
        }
        val w = (r - l).coerceAtLeast(0.01f)
        val h = (b - t).coerceAtLeast(0.01f)
        // Head and shoulders of everyone, with air round them: the cut is three faces tall and a good two wide.
        val part = max(h * 3.0f, w * 2.2f).coerceIn(1f / MAX_FOLLOW, 1f)
        val nx = (l + r) / 2
        // The faces sit a little above the middle of the cut.
        val ny = (t + b) / 2 + h * 0.3f
        val nz = 1f / part
        // Small moves are not followed: a face that only nods would make the picture swim.
        if (abs(nx - tx) > 0.04f || abs(ny - ty) > 0.04f || abs(nz - tz) > 0.12f * tz) {
            tx = nx
            ty = ny
            tz = nz
        }
    }

    /** The cut for a frame drawn at [now] (milliseconds, any steady clock). */
    @Synchronized
    fun view(now: Long): View {
        val dt = if (steppedAt == 0L) 0f else ((now - steppedAt).coerceIn(0, 200)) / 1000f
        steppedAt = now
        if (!follow || (facesAt != 0L && now - facesAt > LOST_MS)) {
            tx = 0.5f
            ty = 0.5f
            tz = 1f
        }
        if (follow || fz != 1f || fx != 0.5f || fy != 0.5f) {
            val kp = 1f - exp(-dt / 0.7f)
            val kz = 1f - exp(-dt / 1.0f)
            fx += (tx - fx) * kp
            fy += (ty - fy) * kp
            fz += (tz - fz) * kz
        }
        val range = lockRange
        var turn = 0f
        var zoom = fz
        if (range > 0f && haveRoll) {
            var d = roll() - base
            while (d > 180f) d -= 360f
            while (d <= -180f) d += 360f
            turn = d.coerceIn(-range, range)
            zoom = max(zoom, lockZoom(range, long))
        }
        // Never less than the turn needs, so no corner ever looks past the picture's edge.
        zoom = max(zoom, needed(turn, long))
        val rad = Math.toRadians(turn.toDouble())
        val c = abs(cos(rad)).toFloat()
        val s = abs(sin(rad)).toFloat()
        // Half the room the turned cut takes, as parts of the picture.
        val hx = (c * picW + s * picH) / (2f * zoom * picW)
        val hy = (s * picW + c * picH) / (2f * zoom * picH)
        val cx = fx.coerceIn(min(hx, 0.5f), max(1f - hx, 0.5f))
        val cy = fy.coerceIn(min(hy, 0.5f), max(1f - hy, 0.5f))
        current = View(turn, zoom, cx, cy)
        return current
    }

    /** A point of the view as it is shown (0..1) -> the point of the whole picture that is seen there. */
    @Synchronized
    fun toPicture(vx: Float, vy: Float): Pair<Float, Float> {
        val v = current
        val rad = Math.toRadians(-v.turn.toDouble())
        val dx = (vx - 0.5f) * picW
        val dy = (vy - 0.5f) * picH
        val ox = (dx * cos(rad) - dy * sin(rad)).toFloat() / v.zoom
        val oy = (dx * sin(rad) + dy * cos(rad)).toFloat() / v.zoom
        return (v.cx + ox / picW) to (v.cy + oy / picH)
    }

    /** A point of the whole picture -> where the view shows it (outside 0..1 when it is cut away). */
    @Synchronized
    fun toView(px: Float, py: Float): Pair<Float, Float> {
        val v = current
        val rad = Math.toRadians(v.turn.toDouble())
        val ox = (px - v.cx) * picW * v.zoom
        val oy = (py - v.cy) * picH * v.zoom
        val dx = (ox * cos(rad) - oy * sin(rad)).toFloat()
        val dy = (ox * sin(rad) + oy * cos(rad)).toFloat()
        return (0.5f + dx / picW) to (0.5f + dy / picH)
    }

    companion object {
        /** Auto framing never goes closer than this. */
        const val MAX_FOLLOW = 2f
        private const val LOST_MS = 1500L

        /** How much closer a cut has to be so that it can stand turned by [turn] degrees inside the picture. */
        fun needed(turn: Float, long: Float): Float {
            val rad = Math.toRadians(turn.toDouble())
            return (abs(cos(rad)) + long * abs(sin(rad))).toFloat().coerceAtLeast(1f)
        }

        /** The one cut that is enough for every turn up to [range] degrees: the picture does not breathe as the phone tilts. */
        fun lockZoom(range: Float, long: Float): Float {
            if (range <= 0f) return 1f
            val worst = Math.toDegrees(atan(long.toDouble())).toFloat()
            return if (range >= worst) sqrt(1f + long * long) else needed(range, long)
        }
    }
}
