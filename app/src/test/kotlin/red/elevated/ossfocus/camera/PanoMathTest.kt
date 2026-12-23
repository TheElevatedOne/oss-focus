package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import red.elevated.ossfocus.media.MediaSaver
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** The geometry panoramas are placed by: a mistake in a sign here puts every frame on the wrong side. */
class PanoMathTest {
    private val east = floatArrayOf(1f, 0f, 0f)
    private val north = floatArrayOf(0f, 1f, 0f)
    private val up = floatArrayOf(0f, 0f, 1f)
    private val down = floatArrayOf(0f, 0f, -1f)

    private fun near(a: FloatArray, b: FloatArray, eps: Float = 1e-4f) = a.indices.all { abs(a[it] - b[it]) < eps }

    private fun det(m: FloatArray) =
        m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    /** Phone to world for a phone held upright, its back looking along the level direction [heading] degrees right of north, tipped up by [pitch]. */
    private fun upright(heading: Float, pitch: Float = 0f): FloatArray {
        val h = heading * PanoMath.DEG
        val p = pitch * PanoMath.DEG
        val ahead = floatArrayOf(sin(h) * cos(p), cos(h) * cos(p), sin(p))
        val right = floatArrayOf(cos(h), -sin(h), 0f)
        // The phone's axes in the world's: x to its right, y to its top, z out of the screen (against where the back looks).
        val top = PanoMath.cross(floatArrayOf(-ahead[0], -ahead[1], -ahead[2]), right)
        return PanoMath.columns(right, top, floatArrayOf(-ahead[0], -ahead[1], -ahead[2]))
    }

    private fun backCamera(heading: Float, pitch: Float = 0f) = PanoMath.mul(upright(heading, pitch), PanoMath.cameraInDevice(90, false))

    @Test
    fun cameraAxesAreAProperTurnForEveryMounting() {
        for (o in intArrayOf(0, 90, 180, 270)) {
            for (front in booleanArrayOf(false, true)) {
                val c = PanoMath.cameraInDevice(o, front)
                assertEquals("mounting $o front=$front", 1f, det(c), 1e-5f)
                assertTrue(near(PanoMath.mul(c, PanoMath.transpose(c)), PanoMath.identity()))
                // A back camera looks out of the back, a front one out of the screen.
                assertEquals(if (front) 1f else -1f, PanoMath.column(c, 2)[2], 1e-6f)
            }
        }
        // The usual phone: the picture's right is the phone's bottom, its bottom the phone's left.
        val back = PanoMath.cameraInDevice(90, false)
        assertTrue(near(PanoMath.column(back, 0), floatArrayOf(0f, -1f, 0f)))
        assertTrue(near(PanoMath.column(back, 1), floatArrayOf(-1f, 0f, 0f)))
        val front = PanoMath.cameraInDevice(270, true)
        assertTrue(near(PanoMath.column(front, 0), floatArrayOf(0f, 1f, 0f)))
        assertTrue(near(PanoMath.column(front, 1), floatArrayOf(-1f, 0f, 0f)))
    }

    @Test
    fun quaternionGivesTheMatrixAndroidGives() {
        // A quarter turn about the vertical: what was east points north.
        val s = sin(45 * PanoMath.DEG)
        val r = PanoMath.fromQuaternion(0f, 0f, s, s)
        assertTrue(near(PanoMath.apply(r, east), north))
        assertTrue(near(PanoMath.apply(r, up), up))
        assertEquals(1f, det(r), 1e-5f)
    }

    @Test
    fun anUprightPhoneLooksWhereItsBackPoints() {
        val m = backCamera(0f)
        assertTrue(near(PanoMath.column(m, 2), north))
        // Held upright, the sensor lies on its side: the picture's right is the ground.
        assertTrue(near(PanoMath.column(m, 0), down))
        val tipped = backCamera(30f, 20f)
        assertEquals(20f, 90 - PanoMath.angle(PanoMath.column(tipped, 2), up), 1e-3f)
    }

    @Test
    fun whatIsToTheRightShowsOnTheRight() {
        val m = backCamera(0f)
        val f = 1000f
        fun view(world: FloatArray, front: Boolean = false, cam: FloatArray = m) =
            PanoMath.toView(PanoMath.apply(PanoMath.transpose(cam), world), f, 1600, 1200, if (front) 270 else 90, front)
        val ahead = view(north)
        assertEquals(0.5f, ahead[0], 1e-3f)
        assertEquals(0.5f, ahead[1], 1e-3f)
        val right = view(floatArrayOf(0.1f, 1f, 0f))
        assertTrue("east of north is to the right", right[0] > 0.55f && abs(right[1] - 0.5f) < 1e-3f)
        val above = view(floatArrayOf(0f, 1f, 0.1f))
        assertTrue("above the horizon is higher up", above[1] < 0.45f && abs(above[0] - 0.5f) < 1e-3f)
        // Ten percent to the side is a tenth of the focal length: 100 of 1200 pixels across the upright view.
        assertEquals(0.5f + 100f / 1200f, right[0], 2e-3f)
        // Behind the camera nothing is in view, but the way to turn is still told.
        val behind = view(floatArrayOf(0.5f, -1f, 0f))
        assertTrue(behind[0] > 1f)

        // A front camera looking north: the screen is a mirror, so what lies east shows on the side the user has east.
        val phone = PanoMath.columns(floatArrayOf(-1f, 0f, 0f), up, north)
        val selfie = PanoMath.mul(phone, PanoMath.cameraInDevice(270, true))
        assertTrue(near(PanoMath.column(selfie, 2), north))
        val mirrored = view(floatArrayOf(0.1f, 1f, 0f), true, selfie)
        assertTrue("mirrored: east is on the left of the screen", mirrored[0] < 0.45f)
        assertTrue(view(floatArrayOf(0f, 1f, 0.1f), true, selfie)[1] < 0.45f)
    }

    @Test
    fun aSweepRunsAlongItsCanvasWhicheverWayItGoes() {
        fun lon(frame: FloatArray, cam: FloatArray): Float {
            val q = PanoMath.mul(PanoMath.transpose(frame), cam)
            return atan2(q[2], q[8]) / PanoMath.DEG
        }
        fun lat(frame: FloatArray, cam: FloatArray): Float {
            val q = PanoMath.mul(PanoMath.transpose(frame), cam)
            return atan2(-q[5], hypot(q[2], q[8])) / PanoMath.DEG
        }
        val start = backCamera(0f)
        // To the right: about the downward axis.
        val toRight = PanoMath.sweepFrame(PanoMath.column(start, 2), down, -150f)!!
        assertEquals(1f, det(toRight), 1e-4f)
        assertEquals(-150f, lon(toRight, start), 1e-2f)
        assertEquals(-140f, lon(toRight, backCamera(10f)), 1e-2f)
        assertEquals(5f, lat(toRight, backCamera(10f, 5f)), 1e-2f)
        // To the left: the strip still grows to the canvas' right, upside down, to be turned at the end.
        val toLeft = PanoMath.sweepFrame(PanoMath.column(start, 2), up, -150f)!!
        assertEquals(-140f, lon(toLeft, backCamera(-10f)), 1e-2f)
        assertEquals(-5f, lat(toLeft, backCamera(-10f, 5f)), 1e-2f)
        // Upwards: about the axis to the right.
        val upwards = PanoMath.sweepFrame(PanoMath.column(start, 2), east, -150f)!!
        assertEquals(-130f, lon(upwards, backCamera(0f, 20f)), 1e-2f)
        // Past straight up it simply goes on.
        assertEquals(-150f + 120f, lon(upwards, PanoMath.mul(upright(180f, 60f), PanoMath.cameraInDevice(90, false))), 1e-2f)
        // Looking along the axis there is no strip.
        assertNull(PanoMath.sweepFrame(up, up, 0f))
    }

    @Test
    fun theFirstMovementTellsTheSide() {
        val start = backCamera(20f)
        val right = PanoMath.unit(PanoMath.cross(PanoMath.column(start, 2), up))!!
        fun yaw(to: FloatArray) = -PanoMath.dot(PanoMath.turn(start, to), up)
        fun pitch(to: FloatArray) = PanoMath.dot(PanoMath.turn(start, to), right)
        assertEquals(sin(5 * PanoMath.DEG), yaw(backCamera(25f)), 1e-3f)
        assertEquals(-sin(5 * PanoMath.DEG), yaw(backCamera(15f)), 1e-3f)
        assertEquals(sin(5 * PanoMath.DEG), pitch(backCamera(20f, 5f)), 1e-3f)
        assertEquals(-sin(5 * PanoMath.DEG), pitch(backCamera(20f, -5f)), 1e-3f)
        assertEquals(0f, pitch(backCamera(25f)), 1e-3f)

        // The side of the viewfinder the picture moves to: a turn to the right shows on the right, phone upright.
        val cam = backCamera(25f)
        fun side(axis: FloatArray): Int {
            val along = PanoMath.apply(PanoMath.transpose(cam), PanoMath.cross(axis, PanoMath.column(cam, 2)))
            return PanoMath.viewSide(along[0], along[1], 90, false)
        }
        assertEquals(1, side(down))
        assertEquals(3, side(up))
        assertEquals(0, side(right))
        assertEquals(2, side(floatArrayOf(-right[0], -right[1], -right[2])))
    }

    /** True when [d] lies inside the frame a level camera pointed at [target] takes in (straight up or down: inside its inner circle). */
    private fun covers(target: FloatArray, d: FloatArray, hfov: Float, vfov: Float): Boolean {
        if (abs(target[1]) > 0.999f) return PanoMath.angle(target, d) <= minOf(hfov, vfov) / 2 * 0.97f
        // Canvas axes: y is down. A level camera's right is level too.
        val downward = floatArrayOf(0f, 1f, 0f)
        val right = PanoMath.unit(PanoMath.cross(downward, target))!!
        val below = PanoMath.cross(target, right)
        val z = PanoMath.dot(d, target)
        if (z <= 0.05f) return false
        val ax = atan(PanoMath.dot(d, right) / z) / PanoMath.DEG
        val ay = atan(PanoMath.dot(d, below) / z) / PanoMath.DEG
        return abs(ax) <= hfov / 2 * 0.97f && abs(ay) <= vfov / 2 * 0.97f
    }

    @Test
    fun theDotsOfASphereLeaveNoHole() {
        for ((hfov, vfov) in listOf(59f to 74.5f, 74.5f to 59f, 92f to 108f, 38f to 50f, 108f to 92f)) {
            val targets = PanoMath.sphereTargets(hfov, vfov)
            assertTrue("too many frames for $hfov x $vfov: ${targets.size}", targets.size <= 70)
            for (t in targets) assertEquals(1f, PanoMath.dot(t, t), 1e-4f)
            var holes = 0
            var lat = -90f
            while (lat <= 90f) {
                var lon = -180f
                while (lon < 180f) {
                    val d = PanoMath.direction(lon, lat)
                    if (targets.none { covers(it, d, hfov, vfov) }) holes++
                    lon += 3f
                }
                lat += 3f
            }
            assertEquals("holes in a sphere of ${targets.size} frames of $hfov x $vfov", 0, holes)
        }
        // The usual phone held upright: ten around the horizon, seven above and below, two caps.
        assertEquals(26, PanoMath.sphereTargets(59f, 74.5f).size)
    }

    @Test
    fun wideAngleAndFisheyeStartInTheMiddle() {
        val wide = PanoMath.wideTargets(59f, 74.5f)
        assertEquals(9, wide.size)
        assertTrue(near(wide[0], floatArrayOf(0f, 0f, 1f)))
        // Everything asked for is taken in: the corners of the picture's reach lie inside some frame.
        for (lon in listOf(-PanoMath.WIDE_HALF_X + 2, 0f, PanoMath.WIDE_HALF_X - 2)) {
            for (lat in listOf(-PanoMath.WIDE_HALF_Y + 12, 0f, PanoMath.WIDE_HALF_Y - 12)) {
                val d = PanoMath.direction(lon, lat)
                assertTrue("wide angle misses $lon, $lat", wide.any { covers(it, d, 59f, 74.5f) })
            }
        }
        // A lens that takes in nearly all of it by itself needs no round.
        assertEquals(1, PanoMath.wideTargets(100f, 90f).size)

        val fish = PanoMath.fisheyeTargets(59f, 74.5f)
        assertTrue(near(fish[0], floatArrayOf(0f, 0f, 1f)))
        assertEquals(18, fish.size)
        // Within 95 degrees of the middle no direction is further than half a frame's short side from a dot.
        var worst = 0f
        var r = 0f
        while (r <= 95f) {
            var a = 0f
            while (a < 360f) {
                val d = floatArrayOf(sin(r * PanoMath.DEG) * sin(a * PanoMath.DEG), -sin(r * PanoMath.DEG) * cos(a * PanoMath.DEG), cos(r * PanoMath.DEG))
                worst = maxOf(worst, fish.minOf { PanoMath.angle(it, d) })
                a += 5f
            }
            r += 5f
        }
        assertTrue("fisheye leaves a gap of $worst degrees", worst <= 29.5f)
    }

    @Test
    fun thePictureTellsTheFocalLength() {
        // What two whole frames of [extent] pixels show to have moved, on average, behind a lens of focal length f.
        fun moved(f: Float, degrees: Float, extent: Int): Float {
            val t = degrees * PanoMath.DEG
            val lo = maxOf(-extent / 4f, f * kotlin.math.tan(atan(-extent / 2f / f) + t))
            val hi = extent / 4f
            var sum = 0.0
            val n = 2000
            for (i in 0 until n) {
                val x = lo + (hi - lo) * (i + 0.5f) / n
                sum += x - f * kotlin.math.tan(atan(x / f) - t)
            }
            return (sum / n).toFloat()
        }
        for (f in listOf(400f, 520f, 1052f, 2400f)) {
            for (deg in listOf(8f, 10f, 14f)) {
                val found = PanoMath.focalFromShift(moved(f, deg, 1280), deg, 1280)
                assertEquals("focal length $f after $deg degrees", f, found, f * 0.004f)
            }
        }
        // The middle of a picture alone would say f = shift / tan(turn); the rest moves more, so that reads too long.
        val naive = moved(520f, 8f, 1280) / kotlin.math.tan(8 * PanoMath.DEG)
        assertTrue(naive > 520f * 1.02f)
        // What the emulator's camera claims against what its picture shows: a factor of two is found as such.
        assertEquals(2.2f, PanoMath.focalFromShift(moved(1100f, 8f, 1280), 8f, 1280) / 500f, 0.02f)
    }

    @Test
    fun aSlowTurnIsMeasuredAndRestIsRest() {
        // A phone held any way up, turning slowly about an axis that is none of the sensor's own: what a hand does.
        val n0 = kotlin.math.sqrt(0.41f * 0.41f + 0.32f * 0.32f + 0.55f * 0.55f + 0.652f * 0.652f)
        val b = floatArrayOf(0.41f / n0, -0.32f / n0, 0.55f / n0, 0.652f / n0)
        val axis = floatArrayOf(0.6f, 0.64f, 0.48f)
        for (rate in listOf(0.3f, 1f, 2.2f, 6f)) {
            val track = Motion.Track()
            for (i in 0..60) {
                val half = rate * i * 0.005f * PanoMath.DEG / 2
                val s = sin(half)
                val r = floatArrayOf(axis[0] * s, axis[1] * s, axis[2] * s, cos(half))
                // b * r
                track.add(
                    1_000_000_000L + i * 5_000_000L,
                    b[3] * r[0] + b[0] * r[3] + b[1] * r[2] - b[2] * r[1],
                    b[3] * r[1] - b[0] * r[2] + b[1] * r[3] + b[2] * r[0],
                    b[3] * r[2] + b[0] * r[1] - b[1] * r[0] + b[2] * r[3],
                    b[3] * r[3] - b[0] * r[0] - b[1] * r[1] - b[2] * r[2],
                )
            }
            assertEquals("turning at $rate degrees a second", rate, track.speed(), rate * 0.05f + 0.03f)
        }
        // At rest, the reading flickering in its last digit as a sensor's does: still at rest, not "2 degrees a second".
        val rest = Motion.Track()
        for (i in 0..60) {
            val up = if (i % 2 == 0) Math.ulp(b[0]) else 0f
            rest.add(1_000_000_000L + i * 5_000_000L, b[0] + up, b[1] - up, b[2] + up, b[3])
        }
        assertTrue("at rest reads ${rest.speed()} degrees a second", rest.speed() < 0.05f)
    }

    @Test
    fun theSensorsReadingsAreReadBetween() {
        val track = Motion.Track()
        assertNull(track.at(5))
        // Turning about the vertical at 100 degrees a second, a reading every 5 ms.
        for (i in 0..40) {
            val half = i * 0.5f * PanoMath.DEG / 2
            track.add(1_000_000_000L + i * 5_000_000L, 0f, 0f, sin(half), cos(half))
        }
        assertEquals(100f, track.speed(), 1f)
        // Half way between two readings lies half way between their turns.
        val r = track.at(1_000_000_000L + 22_500_000L)!!
        assertEquals(2.25f, atan2(r[3], r[0]) / PanoMath.DEG, 1e-2f)
        // Outside what is kept: the nearest end.
        assertEquals(0f, atan2(track.at(5)!![3], track.at(5)!![0]) / PanoMath.DEG, 1e-3f)
        assertEquals(20f, atan2(track.at(Long.MAX_VALUE)!![3], track.at(Long.MAX_VALUE)!![0]) / PanoMath.DEG, 1e-2f)
        // A reading from the past is dropped, not sorted in.
        track.add(1_000_000_000L, 0f, 0f, 1f, 0f)
        assertEquals(1_000_000_000L + 200_000_000L, track.newest)
        // More readings than it keeps: the oldest go.
        for (i in 41..700) track.add(1_000_000_000L + i * 5_000_000L, 0f, 0f, 0f, 1f)
        assertNotNull(track.at(1_000_000_000L + 3_400_000_000L))
        assertEquals(0f, track.speed(), 1e-3f)
        // The same turn written with the opposite sign is still the same turn.
        val flip = Motion.Track()
        flip.add(10, 0f, 0f, sin(0.1f), cos(0.1f))
        flip.add(20, 0f, 0f, -sin(0.1f), -cos(0.1f))
        val mid = flip.quaternion(15)!!
        assertEquals(1f, abs(mid[2] * sin(0.1f) + mid[3] * cos(0.1f)), 1e-4f)
    }

    @Test
    fun theSphereNoteGoesInAfterTheExif() {
        // Start marker, an EXIF segment of six bytes, then picture data.
        val exif = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, 8, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)
        val rest = byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0, 2, 0xFF.toByte(), 0xD9.toByte())
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + exif + rest
        val xmp = PanoEngine.gpano(6000, 3000, 6000, 2000, 0, 500, 26)
        val out = MediaSaver.withXmp(jpeg, xmp)
        val at = 2 + exif.size
        assertTrue(out.copyOfRange(0, at).contentEquals(jpeg.copyOfRange(0, at)))
        assertEquals(0xFF.toByte(), out[at])
        assertEquals(0xE1.toByte(), out[at + 1])
        val length = ((out[at + 2].toInt() and 0xFF) shl 8) or (out[at + 3].toInt() and 0xFF)
        assertEquals(out.size - jpeg.size - 2, length)
        val text = String(out, at + 4, length - 2, Charsets.UTF_8)
        assertTrue(text.startsWith("http://ns.adobe.com/xap/1.0/\u0000<?xpacket begin="))
        assertTrue(text.contains("GPano:ProjectionType=\"equirectangular\"") && text.contains("GPano:CroppedAreaTopPixels=\"500\""))
        assertTrue(text.endsWith("<?xpacket end=\"w\"?>"))
        assertTrue(out.copyOfRange(at + 2 + length, out.size).contentEquals(rest))
        // Without an EXIF segment it goes right after the start; what is no JPEG is left alone.
        val bare = MediaSaver.withXmp(byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + rest, xmp)
        assertEquals(0xE1.toByte(), bare[3])
        assertFalse(MediaSaver.withXmp(byteArrayOf(1, 2, 3, 4), xmp).size != 4)
    }
}
