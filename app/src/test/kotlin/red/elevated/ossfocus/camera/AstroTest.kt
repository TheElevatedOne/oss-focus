package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The arithmetic of the stars mode: how long one exposure may be, at what gain, and how many. */
class AstroTest {
    private val s = Astro.SECOND

    @Test
    fun `a main camera gets sixteen seconds, a tele lens less, and never more than the sensor allows`() {
        assertEquals(16 * s, Astro.longest(26f, 32 * s))
        assertEquals(16 * s, Astro.longest(0f, 32 * s)) // lens unknown: taken as a main camera
        assertEquals((16.0 * 26 / 120 * s).toLong(), Astro.longest(120f, 32 * s))
        assertEquals(20 * s, Astro.longest(13f, 32 * s)) // an ultra wide could go longer; 20 s is the limit
        assertEquals(4 * s, Astro.longest(26f, 4 * s))
        assertEquals(1 * s, Astro.longest(600f, 32 * s)) // not below a second
    }

    @Test
    fun `the gain stays within what the sensor amplifies itself, between 1600 and 3200`() {
        assertEquals(1600, Astro.isoCap(100, 6400, 800))
        assertEquals(3200, Astro.isoCap(100, 12800, 6400))
        assertEquals(2000, Astro.isoCap(100, 6400, 2000))
        assertEquals(800, Astro.isoCap(50, 800, 800)) // a sensor that ends at 800
    }

    @Test
    fun `a black trial exposure asks for all the camera has`() {
        val p = Astro.plan(120, 16 * s, 100_000, 100, 6400, 3200, 0.4f, 1 * s, 3200)
        assertEquals(16 * s, p.exposureNs)
        assertEquals(3200, p.iso)
        assertEquals(8, p.frames) // 120 s / 16 s
    }

    @Test
    fun `the gain follows the trial exposure`() {
        // One second at ISO 3200 already gives the wanted brightness: sixteen seconds need a sixteenth of the gain.
        val p = Astro.plan(60, 16 * s, 100_000, 100, 6400, 3200, Astro.TARGET, 1 * s, 3200)
        assertEquals(16 * s, p.exposureNs)
        assertEquals(200, p.iso)
        assertEquals(4, p.frames)
        // Four times too dark (in light, not in picture values): four times the gain.
        val dark = Astro.plan(60, 16 * s, 100_000, 100, 6400, 3200, 255f * Math.pow((Astro.light(Astro.TARGET) / 4).toDouble(), 1 / 2.2).toFloat(), 1 * s, 3200)
        assertEquals(800.0, dark.iso.toDouble(), 8.0)
    }

    @Test
    fun `a sky too bright for the lowest gain gets shorter exposures, and more of them`() {
        // A city at dusk: one second at ISO 1600 is far too bright.
        val p = Astro.plan(30, 16 * s, 100_000, 100, 6400, 1600, 200f, 1 * s, 1600)
        assertEquals(100, p.iso)
        assertTrue("shorter than a second: ${p.exposureNs}", p.exposureNs < s)
        assertTrue(p.frames > 30)
        assertTrue(p.frames <= Astro.MOST)
        // The light collected in one exposure is what the trial said was wanted.
        val want = 1.0 * s * 1600 * Astro.light(Astro.TARGET) / Astro.light(200f)
        assertEquals(want, p.exposureNs.toDouble() * p.iso, want * 0.02)
    }

    @Test
    fun `a sensor that ends at one second still collects its minute`() {
        val p = Astro.plan(60, Astro.longest(26f, 1 * s), 100_000, 100, 3200, 1600, 1f, 1 * s, 1600)
        assertEquals(1 * s, p.exposureNs)
        assertEquals(60, p.frames)
        assertEquals(60_000L, p.totalMs)
        val long = Astro.plan(900, 1 * s, 100_000, 100, 3200, 1600, 1f, 1 * s, 1600)
        assertEquals(Astro.MOST, long.frames)
    }

    @Test
    fun `a white trial exposure is tried again with a sixteenth of the light`() {
        assertEquals(62_500_000L to 3200, Astro.dimmer(1 * s, 3200, 100_000, 100))
        // No shorter than the sensor goes: the rest comes off the gain.
        assertEquals(250_000_000L to 800, Astro.dimmer(1 * s, 3200, 250_000_000, 100))
        assertEquals(1 * s to 200, Astro.dimmer(1 * s, 3200, 1 * s, 100))
        // Nothing left to take off.
        assertEquals(null, Astro.dimmer(1 * s, 100, 1 * s, 100))
        assertTrue(Astro.BLOWN < 255f && Astro.BLOWN > Astro.TARGET)
    }

    @Test
    fun `names of the time`() {
        assertEquals("30 seconds", Astro.name(30))
        assertEquals("1 minute", Astro.name(60))
        assertEquals("4 minutes", Astro.name(240))
        assertEquals("30 s", Astro.short(30))
        assertEquals("2 min", Astro.short(120))
    }
}
