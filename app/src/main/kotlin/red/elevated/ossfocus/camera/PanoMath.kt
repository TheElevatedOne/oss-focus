package red.elevated.ossfocus.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The geometry of panoramas: where the camera looks, and where the frames of each kind of panorama belong.
 * Rotations are nine numbers, row by row. Plain arithmetic throughout, so the unit tests run it as it is.
 *
 * Three sets of axes are in play:
 *  - the world's, as the phone's rotation sensor has it: z points up, x and y lie level;
 *  - the camera's: x to the right of the picture as the sensor delivers it, y down, z out of the lens;
 *  - the canvas': like a camera's, fixed when the panorama starts.
 */
internal object PanoMath {
    const val DEG = (PI / 180).toFloat()
    val UP = floatArrayOf(0f, 0f, 1f)

    fun identity() = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val o = FloatArray(9)
        for (r in 0..2) for (c in 0..2) o[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
        return o
    }

    fun transpose(a: FloatArray) = floatArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])

    fun apply(a: FloatArray, v: FloatArray) = floatArrayOf(
        a[0] * v[0] + a[1] * v[1] + a[2] * v[2],
        a[3] * v[0] + a[4] * v[1] + a[5] * v[2],
        a[6] * v[0] + a[7] * v[1] + a[8] * v[2],
    )

    fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    /** The same direction at length one, or null for a vector too short to have one. */
    fun unit(a: FloatArray, least: Float = 1e-4f): FloatArray? {
        val n = sqrt(dot(a, a))
        return if (n < least) null else floatArrayOf(a[0] / n, a[1] / n, a[2] / n)
    }

    /** The matrix whose columns are [x], [y] and [z]. */
    fun columns(x: FloatArray, y: FloatArray, z: FloatArray) = floatArrayOf(x[0], y[0], z[0], x[1], y[1], z[1], x[2], y[2], z[2])

    fun column(m: FloatArray, i: Int) = floatArrayOf(m[i], m[3 + i], m[6 + i])

    /** Degrees between two directions of length one. */
    fun angle(a: FloatArray, b: FloatArray) = acos(dot(a, b).coerceIn(-1f, 1f)) / DEG

    /** Phone to world from a rotation sensor's quaternion. */
    fun fromQuaternion(x: Float, y: Float, z: Float, w: Float) = floatArrayOf(
        1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
        2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
        2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
    )

    /**
     * The camera's axes in the phone's own (x to the right of the screen, y to its top, z out of it towards the
     * user). [sensorOrientation] is what the camera reports: how far the delivered picture has to be turned
     * clockwise to stand upright on a phone held upright.
     */
    fun cameraInDevice(sensorOrientation: Int, front: Boolean): FloatArray {
        // Unturned: a back camera's picture has the phone's right on its right and looks out of the back; a
        // front camera sees the phone's right on its left.
        val x0 = if (front) floatArrayOf(-1f, 0f, 0f) else floatArrayOf(1f, 0f, 0f)
        val y0 = floatArrayOf(0f, -1f, 0f)
        val z = if (front) floatArrayOf(0f, 0f, 1f) else floatArrayOf(0f, 0f, -1f)
        val a = (((sensorOrientation % 360) + 360) % 360) * DEG
        val c = cos(a)
        val s = sin(a)
        val x = floatArrayOf(c * x0[0] + s * y0[0], c * x0[1] + s * y0[1], 0f)
        val y = floatArrayOf(-s * x0[0] + c * y0[0], -s * x0[1] + c * y0[1], 0f)
        return columns(x, y, z)
    }

    /** A direction on the canvas' sphere: [lon] to the right, [lat] upwards, both in degrees. */
    fun direction(lon: Float, lat: Float): FloatArray {
        val cl = cos(lat * DEG)
        return floatArrayOf(sin(lon * DEG) * cl, -sin(lat * DEG), cos(lon * DEG) * cl)
    }

    /**
     * Canvas axes level with the ground, looking where [forward] looks: for a whole sphere, whose horizon has to
     * run straight through the middle. Null when the camera looks so steeply up or down that it has no heading.
     */
    fun levelFrame(forward: FloatArray): FloatArray? {
        val ahead = unit(floatArrayOf(forward[0], forward[1], 0f), 0.2f) ?: return null
        return columns(cross(ahead, UP), floatArrayOf(0f, 0f, -1f), ahead)
    }

    /**
     * Canvas axes looking exactly where [forward] looks, with the horizon level: for pictures built around what
     * the camera points at. [right] is the camera's own, used when it looks straight up or down.
     */
    fun viewFrame(forward: FloatArray, right: FloatArray): FloatArray {
        val x = unit(cross(forward, UP), 0.2f) ?: unit(right) ?: floatArrayOf(1f, 0f, 0f)
        return columns(x, cross(forward, x), forward)
    }

    /**
     * Canvas axes for a strip: the camera turns about [axis] (right-hand rule), and where it looks now comes to
     * lie [lon0] degrees along the strip. Turning on moves it towards larger angles, to the canvas' right.
     */
    fun sweepFrame(forward: FloatArray, axis: FloatArray, lon0: Float): FloatArray? {
        val y = unit(axis) ?: return null
        val along = dot(forward, y)
        val z0 = unit(floatArrayOf(forward[0] - along * y[0], forward[1] - along * y[1], forward[2] - along * y[2]), 0.2f) ?: return null
        val x0 = cross(y, z0)
        val c = cos(lon0 * DEG)
        val s = sin(lon0 * DEG)
        val z = floatArrayOf(z0[0] * c - x0[0] * s, z0[1] * c - x0[1] * s, z0[2] * c - x0[2] * s)
        return columns(cross(y, z), y, z)
    }

    /**
     * How the camera has turned from [from] to [to] (both camera to world): the axis it turned about, in the
     * world's axes, as long as the sine of the angle. Good for small turns, which is all it is used for.
     */
    fun turn(from: FloatArray, to: FloatArray): FloatArray {
        val r = mul(to, transpose(from))
        return floatArrayOf((r[7] - r[5]) / 2, (r[2] - r[6]) / 2, (r[3] - r[1]) / 2)
    }

    /** The full angle of view of [pixels] behind a lens of focal length [f] pixels, in degrees. */
    fun fov(pixels: Int, f: Float) = 2 * atan(pixels / (2 * f)) / DEG

    /**
     * Where to point for a whole sphere: rings of frames level with the ground and above and below it, and one
     * frame each straight up and straight down. [hfov] and [vfov]: what one frame takes in, the phone held as it is.
     */
    fun sphereTargets(hfov: Float, vfov: Float): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        val cap = min(hfov, vfov) / 2
        val rows = ArrayList<Float>()
        rows += 0f
        // Rings until what the highest one takes in reaches well into the frame that looks straight up.
        var lat = 0f
        while (lat + vfov * 0.4f < 90 - cap * 0.7f && rows.size < 9) {
            lat += vfov * 0.62f
            if (lat > 80f) break
            rows += lat
            rows += -lat
        }
        for ((k, r) in rows.withIndex()) {
            val n = max(3, ceil(360 * cos(r * DEG) / (hfov * 0.62f)).toInt())
            // Every other ring is set off by half a step, so the joins do not line up.
            val off = if (k == 0) 0f else 180f / n
            for (i in 0 until n) {
                val lon = i * 360f / n + off
                out += direction(if (lon > 180) lon - 360 else lon, r)
            }
        }
        out += direction(0f, 90f)
        out += direction(0f, -90f)
        return out
    }

    /** Where to point for a flat wide-angle picture: the middle first, then around it. Half angles it reaches: 55 by 50 degrees. */
    fun wideTargets(hfov: Float, vfov: Float): List<FloatArray> {
        val ox = (WIDE_HALF_X - hfov / 2).coerceAtMost(hfov * 0.62f)
        val oy = (WIDE_HALF_Y - vfov / 2).coerceAtMost(vfov * 0.62f)
        val xs = if (ox > 7f) listOf(0f, -ox, ox) else listOf(0f)
        val ys = if (oy > 7f) listOf(0f, oy, -oy) else listOf(0f)
        val out = ArrayList<FloatArray>()
        for (y in ys) for (x in xs) out += direction(x, y)
        return out
    }

    /** Where to point for a fisheye picture: the middle, then one or two rings around it. */
    fun fisheyeTargets(hfov: Float, vfov: Float): List<FloatArray> {
        val least = min(hfov, vfov)
        val out = ArrayList<FloatArray>()
        out += floatArrayOf(0f, 0f, 1f)
        var r = least * 0.65f
        while (r + least / 2 <= FISHEYE_REACH + least * 0.25f && out.size < 60) {
            val n = max(4, ceil(360 * sin(r * DEG) / (least * 0.62f)).toInt())
            for (i in 0 until n) {
                val a = (i * 360f / n) * DEG
                // Rings start at the top and go round to the right.
                out += floatArrayOf(sin(r * DEG) * sin(a), -sin(r * DEG) * cos(a), cos(r * DEG))
            }
            r += least * 0.65f
        }
        return out
    }

    /** Half the angle a wide-angle picture takes in, across and up. */
    const val WIDE_HALF_X = 55f
    const val WIDE_HALF_Y = 50f

    /** How far from its middle a fisheye picture reaches, in degrees. */
    const val FISHEYE_REACH = 105f

    /**
     * Where a direction given in the camera's axes falls in the upright viewfinder (0..1 both ways, x to the
     * right). Behind the camera the point is not in view: then only the direction from the middle is right, put
     * far outside. [w] x [h]: the frame as the sensor delivers it; [f]: its focal length in pixels.
     */
    fun toView(d: FloatArray, f: Float, w: Int, h: Int, sensorOrientation: Int, front: Boolean): FloatArray {
        val u: Float
        val v: Float
        if (d[2] > 0.05f) {
            u = 0.5f + f * d[0] / d[2] / w
            v = 0.5f + f * d[1] / d[2] / h
        } else {
            val n = max(sqrt(d[0] * d[0] + d[1] * d[1]), 1e-4f)
            u = 0.5f + 40f * d[0] / n
            v = 0.5f + 40f * d[1] / n
        }
        val nx: Float
        val ny: Float
        when (((sensorOrientation % 360) + 360) % 360) {
            90 -> { nx = 1f - v; ny = u }
            270 -> { nx = v; ny = 1f - u }
            180 -> { nx = 1f - u; ny = 1f - v }
            else -> { nx = u; ny = v }
        }
        return floatArrayOf(if (front) 1f - nx else nx, ny)
    }

    /**
     * The share of the viewfinder's width and height the live picture takes while a panorama is taken frame by
     * frame: the rest is the space the frames hang in.
     */
    const val SPACE_VIEW = 0.5f

    /**
     * Where the corners of a frame taken earlier fall in the upright viewfinder now: x, y pairs for the frame's
     * top left, top right, bottom right and bottom left as the sensor delivered it. [shot] and [now]: the camera
     * then and now (camera axes to the panorama's). Null when any of it lies behind the camera or far off to the side.
     */
    fun shotCorners(shot: FloatArray, now: FloatArray, f: Float, w: Int, h: Int, sensorOrientation: Int, front: Boolean): FloatArray? {
        val back = mul(transpose(now), shot)
        val out = FloatArray(8)
        val hx = w / 2f / f
        val hy = h / 2f / f
        val sx = floatArrayOf(-hx, hx, hx, -hx)
        val sy = floatArrayOf(-hy, -hy, hy, hy)
        for (i in 0 until 4) {
            val d = apply(back, floatArrayOf(sx[i], sy[i], 1f))
            // Near the edge of what a flat view can show the corner runs off to infinity.
            if (d[2] <= 0.2f * sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])) return null
            val v = toView(d, f, w, h, sensorOrientation, front)
            out[i * 2] = v[0]
            out[i * 2 + 1] = v[1]
        }
        return out
    }

    /** The side of the upright viewfinder a movement in the camera's picture ([dx] right, [dy] down) goes to: 0 up, 1 right, 2 down, 3 left. */
    fun viewSide(dx: Float, dy: Float, sensorOrientation: Int, front: Boolean): Int {
        var vx: Float
        val vy: Float
        when (((sensorOrientation % 360) + 360) % 360) {
            90 -> { vx = -dy; vy = dx }
            270 -> { vx = dy; vy = -dx }
            180 -> { vx = -dx; vy = -dy }
            else -> { vx = dx; vy = dy }
        }
        if (front) vx = -vx
        return if (abs(vx) >= abs(vy)) (if (vx > 0) 1 else 3) else (if (vy > 0) 2 else 0)
    }

    /**
     * The focal length (pixels) that explains a picture moving [shift] pixels while the camera turned [degrees].
     * The middle of a picture moves by the focal length times the tangent of the turn, its edges by more; the
     * comparison (panoShift) finds the mean over the middle half of a frame [extent] pixels across, as far as the
     * second frame still shows it. Solved for by halving, as that mean only grows with the focal length.
     */
    fun focalFromShift(shift: Float, degrees: Float, extent: Int): Float {
        val t = degrees * DEG
        fun mean(f: Float): Float {
            // The middle half of the first frame, in its pixels from the middle, less what has left the second one.
            val lo = max(-extent / 4f, f * tan(atan(-extent / 2f / f) + t))
            val hi = extent / 4f
            if (hi <= lo) return Float.MAX_VALUE
            var sum = 0f
            val n = 32
            for (i in 0 until n) {
                val x = lo + (hi - lo) * (i + 0.5f) / n
                sum += x - f * tan(atan(x / f) - t)
            }
            return sum / n
        }
        var lo = extent * 0.15f
        var hi = extent * 8f
        repeat(40) {
            val mid = (lo + hi) / 2
            if (mean(mid) < shift) lo = mid else hi = mid
        }
        return (lo + hi) / 2
    }

    /** The size of a canvas of even angles for one frame swept all the way round, [f] pixels per radian. */
    fun round(f: Float): Int = ((2 * PI * f / 8).toInt() * 8).coerceAtLeast(64)

    /** How far a flat canvas reaches from its middle for [half] degrees, [f] pixels focal length. */
    fun flat(half: Float, f: Float): Int = (f * tan(half * DEG)).toInt()
}
