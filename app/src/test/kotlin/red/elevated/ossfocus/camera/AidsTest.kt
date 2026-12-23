package red.elevated.ossfocus.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import red.elevated.ossfocus.media.Tones
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The viewfinder aids that are arithmetic: following a tapped thing, the quick sliders, the sound shutter, the shutter sounds. */
class AidsTest {
    private val w = 128
    private val h = 170

    /** A background that does not repeat, and a small thing with a picture of its own laid on it at (ox, oy). */
    private fun frame(ox: Int, oy: Int, thing: Boolean = true, gain: Float = 1f, lift: Float = 0f, shiftBg: Int = 0): ByteArray {
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val bx = x + shiftBg
                var v = 120.0 + 30 * sin(bx * 0.11 + y * 0.05) + 25 * cos(y * 0.19 - bx * 0.03) + 14 * sin((bx + 2 * y) * 0.41)
                val dx = x - ox
                val dy = y - oy
                if (thing && abs(dx) <= 9 && abs(dy) <= 9) v = 128.0 + 70 * sin(dx * 0.9) * cos(dy * 0.7) + 40 * cos((dx - dy) * 0.5)
                out[y * w + x] = (v * gain + lift).toInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    @Test
    fun `a thing that moves is followed`() {
        val t = PatchTracker(w, h)
        assertTrue(t.start(frame(40, 60), 40.5f / w, 60.5f / h))
        for (i in 1..16) {
            val x = 40 + 3 * i
            val y = 60 + 2 * i
            val at = t.track(frame(x, y))
            assertNotNull("frame $i", at)
            assertEquals("x in frame $i", x.toFloat(), at!!.first * w - 0.5f, 2f)
            assertEquals("y in frame $i", y.toFloat(), at.second * h - 0.5f, 2f)
            assertTrue(t.active)
        }
    }

    @Test
    fun `it is followed past a background that moves the other way and a change of brightness`() {
        val t = PatchTracker(w, h)
        assertTrue(t.start(frame(70, 90), 70.5f / w, 90.5f / h))
        for (i in 1..10) {
            val at = t.track(frame(70 - 2 * i, 90 + 3 * i, gain = 1f - 0.04f * i, lift = 2f * i, shiftBg = 4 * i))
            assertNotNull("frame $i (score ${t.score})", at)
            assertEquals((70 - 2 * i).toFloat(), at!!.first * w - 0.5f, 2f)
            assertEquals((90 + 3 * i).toFloat(), at.second * h - 0.5f, 2f)
        }
    }

    @Test
    fun `a thing that is gone is given up after a few frames`() {
        val t = PatchTracker(w, h)
        assertTrue(t.start(frame(60, 80), 60.5f / w, 80.5f / h))
        assertNotNull(t.track(frame(62, 81)))
        var left = 0
        for (i in 1..PatchTracker.LOST_AFTER) {
            assertNull(t.track(frame(0, 0, thing = false, shiftBg = 37)))
            if (t.active) left++
        }
        assertEquals(PatchTracker.LOST_AFTER - 1, left)
        assertFalse(t.active)
        assertNull(t.track(frame(62, 81)))
    }

    @Test
    fun `a plain spot is not followed`() {
        val flat = ByteArray(w * h) { 90 }
        assertFalse(PatchTracker(w, h).start(flat, 0.5f, 0.5f))
        // Nor is a frame too small to hold the square.
        assertFalse(PatchTracker(8, 8).start(ByteArray(64) { (it * 7).toByte() }, 0.5f, 0.5f))
        // A tap in the very corner is taken a little way in.
        val t = PatchTracker(w, h)
        assertTrue(t.start(frame(12, 12), 0f, 0f))
    }

    @Test
    fun `shadows move the dark half and leave black and white alone`() {
        for (s in -Tune.STEPS..Tune.STEPS) {
            assertEquals(0f, Tune.shadows(0f, s), 1e-6f)
            assertEquals(1f, Tune.shadows(1f, s), 1e-6f)
            var last = -1f
            for (i in 0..100) {
                val y = Tune.shadows(i / 100f, s)
                assertTrue("never falling (step $s at $i)", y >= last)
                last = y
            }
        }
        assertEquals(0.37f, Tune.shadows(0.37f, 0), 0f)
        assertTrue(Tune.shadows(0.2f, 4) > 0.26f)
        assertTrue(Tune.shadows(0.2f, -4) < 0.15f)
        // The bright half hardly moves.
        assertEquals(0.9f, Tune.shadows(0.9f, 4), 0.005f)
        assertTrue(Tune.shadows(0.2f, 4) - 0.2f > 5 * (Tune.shadows(0.8f, 4) - 0.8f))
    }

    @Test
    fun `the curve for the camera rises from black to white`() {
        for (s in intArrayOf(-4, 0, 3)) {
            val c = Tune.curve(null, 64, s)
            assertEquals(128, c.size)
            assertEquals(0f, c[0], 0f)
            assertEquals(1f, c[126], 0f)
            assertEquals(1f, c[127], 1e-4f)
            for (i in 1 until 64) {
                assertTrue(c[i * 2] > c[i * 2 - 2])
                assertTrue(c[i * 2 + 1] >= c[i * 2 - 1])
            }
        }
        // The camera's own curve comes back unchanged when the slider is in the middle.
        val own = floatArrayOf(0f, 0f, 0.1f, 0.4f, 0.5f, 0.8f, 1f, 1f)
        val same = Tune.curve(own, 16, 0)
        for (i in 0 until 16) assertEquals(Tune.read(own, same[i * 2]), same[i * 2 + 1], 1e-5f)
        assertEquals(0.6f, Tune.read(own, 0.3f), 1e-5f)
        // No more points than the camera takes, and never fewer than two.
        assertEquals(20, Tune.curve(null, 10, 1).size)
        assertEquals(4, Tune.curve(null, 0, 1).size)
    }

    @Test
    fun `warmth pushes red and blue apart evenly`() {
        assertEquals(1f, Tune.warmth(0), 0f)
        assertEquals(1f, Tune.warmth(3) * Tune.warmth(-3), 1e-5f)
        assertTrue(Tune.warmth(4) in 1.25f..1.36f)
    }

    /** 20 ms at a time: [quietMs] of quiet at [floor], then one block at [peak]. */
    private fun clapAfter(d: SoundTrigger.Detector, from: Long, quietMs: Int, peak: Float, floor: Float = 0.01f): Pair<Boolean, Long> {
        var t = from
        repeat(quietMs / 20) {
            assertFalse(d.feed(floor, t))
            t += 20
        }
        val hit = d.feed(peak, t)
        return hit to t + 20
    }

    @Test
    fun `a clap after quiet takes the photo, a loud place does not`() {
        val d = SoundTrigger.Detector()
        val (hit, t1) = clapAfter(d, 0, 1000, 0.8f)
        assertTrue(hit)
        // Its echo and a second clap right after are not a second photo.
        val (again, t2) = clapAfter(d, t1, 600, 0.9f)
        assertFalse(again)
        val (later, _) = clapAfter(d, t2, 1600, 0.6f)
        assertTrue(later)
        // Steady noise, however loud, has no jump in it.
        val noisy = SoundTrigger.Detector()
        var t = 0L
        repeat(200) {
            assertFalse(noisy.feed(0.5f + 0.05f * (it % 3), t))
            t += 20
        }
        // A voice at talking level over quiet is not loud enough.
        val (talk, _) = clapAfter(SoundTrigger.Detector(), 0, 1000, 0.2f)
        assertFalse(talk)
        // Nothing counts in the first half second.
        val (early, _) = clapAfter(SoundTrigger.Detector(), 0, 200, 0.9f)
        assertFalse(early)
    }

    @Test
    fun `the app's own shutter sounds are short, not clipped, and the same every time`() {
        for ((kind, ms) in listOf("soft" to 40, "click" to 120, "tone" to 110)) {
            val s = Tones.samples(kind)
            assertEquals(44100 * ms / 1000, s.size)
            val peak = s.maxOf { abs(it.toInt()) }
            assertTrue("$kind peak $peak", peak in 3000..32000)
            assertEquals(0, s.first().toInt())
            assertTrue(abs(s.last().toInt()) < 200)
            assertArrayEquals(s, Tones.samples(kind))
        }
        assertTrue(Tones.kinds.first().first == "system")
    }
}
