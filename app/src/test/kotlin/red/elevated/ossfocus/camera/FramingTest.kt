package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class FramingTest {
    private val w = 1080f
    private val h = 1920f
    private val g = 9.81f

    /** The phone rolled clockwise by [deg], as its gravity sensor reports it. */
    private fun tilt(f: Framing, deg: Float) {
        val r = Math.toRadians(deg.toDouble())
        repeat(30) { f.gravity((-g * sin(r)).toFloat(), (g * cos(r)).toFloat()) }
    }

    /** Every corner of what is shown lies inside the camera's picture. */
    private fun inside(f: Framing, what: String) {
        for ((x, y) in listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.5f to 0.5f)) {
            val (px, py) = f.toPicture(x, y)
            assertTrue("$what: corner $x,$y looks at $px,$py", px >= -0.002f && px <= 1.002f && py >= -0.002f && py <= 1.002f)
        }
    }

    @Test
    fun `the cut for a turn`() {
        val a = 16f / 9f
        assertEquals(1f, Framing.needed(0f, a), 1e-5f)
        assertEquals(a, Framing.needed(90f, a), 1e-4f)
        assertEquals(1f, Framing.needed(180f, a), 1e-4f)
        assertEquals(1.426f, Framing.lockZoom(15f, a), 0.002f)
        assertEquals(1.964f, Framing.lockZoom(45f, a), 0.002f)
        // All the way round: the worst angle is where the long side stands along the diagonal.
        assertEquals(sqrt(1f + a * a), Framing.lockZoom(180f, a), 1e-4f)
        assertEquals(sqrt(1f + a * a), Framing.lockZoom(75f, a), 1e-4f)
        assertEquals(1f, Framing.lockZoom(0f, a), 0f)
        for (d in 0..180 step 3) assertTrue(Framing.needed(d.toFloat(), a) <= Framing.lockZoom(180f, a) + 1e-4f)
    }

    @Test
    fun `the roll is read as the platform reads it`() {
        val f = Framing(w, h)
        tilt(f, 0f)
        assertEquals(0f, f.roll(), 0.5f)
        tilt(f, 90f)
        assertEquals(90f, f.roll(), 0.5f)
        tilt(f, -30f)
        assertEquals(-30f, f.roll(), 0.5f)
        // Lying flat says nothing: the last roll stays.
        f.gravity(0.3f, -0.2f)
        assertEquals(-30f, f.roll(), 0.5f)
    }

    @Test
    fun `the horizon is held inside the range and no corner leaves the picture`() {
        val f = Framing(w, h)
        f.lockRange = 45f
        var now = 1000L
        for (deg in listOf(0f, 10f, -25f, 44f, 60f, -80f)) {
            tilt(f, deg)
            val v = f.view(now)
            now += 33
            assertEquals("turn at $deg", deg.coerceIn(-45f, 45f), v.turn, 0.6f)
            assertEquals("the cut does not breathe", Framing.lockZoom(45f, h / w), v.zoom, 1e-3f)
            inside(f, "tilted $deg")
        }
        // Off: the whole picture, whatever the phone does.
        f.lockRange = 0f
        tilt(f, 30f)
        val v = f.view(now)
        assertEquals(0f, v.turn, 0f)
        assertEquals(1f, v.zoom, 1e-5f)
    }

    @Test
    fun `all the way round, from the side that was up when the recording began`() {
        val f = Framing(w, h)
        f.lockRange = 180f
        f.base(90)
        f.hold(true)
        var now = 0L
        for (deg in -180..180 step 15) {
            tilt(f, deg.toFloat())
            // Turning the phone does not change which side counts as up while it is held.
            f.base(0)
            val v = f.view(now)
            now += 33
            var want = deg - 90f
            while (want > 180f) want -= 360f
            while (want <= -180f) want += 360f
            assertTrue("turn at $deg: ${v.turn} for $want", abs(v.turn - want) < 0.6f || abs(abs(v.turn - want) - 360f) < 0.6f)
            inside(f, "rolled $deg")
        }
        f.hold(false)
        f.base(0)
        tilt(f, 0f)
        assertEquals(0f, f.view(now).turn, 0.6f)
    }

    @Test
    fun `a point goes to the picture and back`() {
        val f = Framing(w, h)
        f.lockRange = 45f
        tilt(f, 20f)
        f.view(0)
        for ((x, y) in listOf(0.1f to 0.2f, 0.5f to 0.5f, 0.9f to 0.75f)) {
            val (px, py) = f.toPicture(x, y)
            val (bx, by) = f.toView(px, py)
            assertEquals(x, bx, 1e-4f)
            assertEquals(y, by, 1e-4f)
        }
        // The middle of the view is the middle of the picture, and a level cut of 2x shows its middle half.
        val (cx, cy) = f.toPicture(0.5f, 0.5f)
        assertEquals(0.5f, cx, 1e-4f)
        assertEquals(0.5f, cy, 1e-4f)
        // The phone rolled clockwise: what is level in the world runs uphill to the right in the picture, so the
        // right edge of the level view looks higher up in the picture than its left edge.
        val left = f.toPicture(0f, 0.5f)
        val right = f.toPicture(1f, 0.5f)
        assertTrue("left ${left.second}, right ${right.second}", right.second < left.second)
    }

    @Test
    fun `the picture goes to a face slowly and comes back when it is gone`() {
        val f = Framing(w, h)
        f.follow = true
        var now = 0L
        f.view(now)
        val face = floatArrayOf(0.62f, 0.20f, 0.78f, 0.29f)
        var last = f.view(now)
        repeat(20) {
            now += 33
            f.faces(listOf(face), now)
            val v = f.view(now)
            // No jump: at most a few hundredths of the picture a frame.
            assertTrue(abs(v.cx - last.cx) < 0.03f && abs(v.cy - last.cy) < 0.03f && abs(v.zoom - last.zoom) < 0.08f)
            last = v
            inside(f, "following")
        }
        assertTrue("on its way after two thirds of a second: ${last.cx}", last.cx > 0.55f && last.zoom > 1.2f)
        repeat(150) {
            now += 33
            f.faces(listOf(face), now)
            last = f.view(now)
        }
        assertEquals(Framing.MAX_FOLLOW, last.zoom, 0.05f)
        // The face is in the cut, above its middle.
        val (fx, fy) = f.toView(0.70f, 0.245f)
        assertTrue("face shown at $fx,$fy", fx in 0.3f..0.7f && fy in 0.15f..0.5f)
        inside(f, "settled")
        // A nod is not followed.
        val before = f.view(now)
        f.faces(listOf(floatArrayOf(0.63f, 0.21f, 0.79f, 0.30f)), now)
        repeat(30) {
            now += 33
            f.faces(listOf(floatArrayOf(0.63f, 0.21f, 0.79f, 0.30f)), now)
        }
        val after = f.view(now)
        assertEquals(before.cx, after.cx, 0.01f)
        // Nobody there any more: back to the whole picture.
        repeat(200) {
            now += 33
            last = f.view(now)
        }
        assertEquals(1f, last.zoom, 0.03f)
        assertEquals(0.5f, last.cx, 0.02f)
    }

    @Test
    fun `level and followed at once never shows past the edge`() {
        val f = Framing(w, h)
        f.lockRange = 180f
        f.follow = true
        var now = 0L
        for (i in 0..400) {
            now += 33
            tilt(f, (i * 7 % 360 - 180).toFloat())
            f.faces(listOf(floatArrayOf(0.02f, 0.02f, 0.12f, 0.09f)), now)
            f.view(now)
            inside(f, "frame $i")
        }
    }
}
