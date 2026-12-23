package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import red.elevated.ossfocus.media.Retime

class RetimeTest {
    /** A recording of [seconds] at [fps], in a file whose own time runs [stretch] times slower than life. */
    private fun t(fps: Float, seconds: Float, stretch: Float = 1f, slow: Boolean = true, half: Boolean = false): Retime.Timing? {
        val frames = (fps * seconds).toInt()
        val real = ((frames - 1) * 1e6f / fps).toLong()
        return Retime.timing(frames, (real * stretch).toLong(), real, slow, half)
    }

    @Test
    fun everyFrameThatArrivedPlaysAtThirty() {
        val full = t(240f, 4f)!!
        assertTrue(full.slowed)
        assertEquals(240f, full.realFps, 1f)
        assertEquals(8f, full.factor, 0.05f)
        assertEquals(8.0, full.scale, 0.05)
        // The dim room: 120 or 60 arrive under the name of 240. Slower by what there is, never a slide show.
        assertEquals(4f, t(120f, 4f)!!.factor, 0.05f)
        assertEquals(2f, t(60f, 4f)!!.factor, 0.05f)
        assertEquals(30f, t(60f, 4f)!!.playFps, 0.01f)
    }

    @Test
    fun tooFewFramesASecondStayAtTheirOwnPace() {
        val dark = t(30f, 4f)!!
        assertFalse(dark.slowed)
        assertEquals(1.0, dark.scale, 0.01)
        assertEquals(30f, dark.playFps, 0.5f)
        // Slow motion not wanted: the file keeps the pace of life, with all its frames.
        val keep = t(240f, 4f, slow = false)!!
        assertFalse(keep.slowed)
        assertEquals(1.0, keep.scale, 0.01)
        assertEquals(240f, keep.playFps, 1f)
    }

    @Test
    fun aFileTheRecorderStretchedIsPutRight() {
        // The recorder made 8 times of it although 60 arrived: back to twice, not sixteen times.
        val s = t(60f, 4f, stretch = 8f)!!
        assertEquals(0.25, s.scale, 0.01)
        assertEquals(2f, s.factor, 0.05f)
        // And without slow motion wanted: back to the pace of life.
        assertEquals(0.125, t(60f, 4f, stretch = 8f, slow = false)!!.scale, 0.005)
    }

    @Test
    fun whatCannotBeJudged() {
        assertNull("nine frames are no video", Retime.timing(9, 300_000, 300_000, true))
        assertNull(Retime.timing(100, 0, 0, true))
        // Nobody counted the sensor's time: the file's own is believed.
        val own = Retime.timing(481, 2_000_000, 0, true)!!
        assertEquals(240f, own.realFps, 1f)
        // The test switch: half the pace, whatever arrived.
        val half = t(30f, 4f, half = true)!!
        assertTrue(half.slowed)
        assertEquals(2.0, half.scale, 0.02)
        assertEquals(15f, half.playFps, 0.3f)
    }

    @Test
    fun slowedFramesAreSpacedEvenly() {
        // Shown in this order; the file may hold them in another (frames that lean on later ones), and the
        // camera's own pace wanders.
        val shown = longArrayOf(1000, 5100, 9300, 12900, 17400)
        assertEquals(0L, Retime.newTime(1000, shown, 8.0, 33_333))
        assertEquals(3 * 33_333L, Retime.newTime(12900, shown, 8.0, 33_333))
        assertEquals(4 * 33_333L, Retime.newTime(17400, shown, 8.0, 33_333))
        // Kept at its own pace: time is only multiplied, from the first frame on.
        assertEquals(0L, Retime.newTime(1000, shown, 0.125, 0))
        assertEquals(1025L, Retime.newTime(9200, shown, 0.125, 0))
    }

    @Test
    fun whereItWasTaken() {
        assertEquals(48.1486f to 17.1077f, Retime.parseLocation("+48.1486+017.1077/"))
        assertEquals(-33.9f to -70.6f, Retime.parseLocation("-33.9-070.6"))
        assertNull(Retime.parseLocation(null))
        assertNull(Retime.parseLocation("nowhere"))
        assertNull(Retime.parseLocation("+98.0+017.0/"))
    }
}
