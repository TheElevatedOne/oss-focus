package red.elevated.ossfocus.camera

import android.util.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RateMeterTest {
    private fun run(m: RateMeter, fps: Float, frames: Int, start: Long = 1_000_000_000L): Int {
        var told = 0
        for (i in 0 until frames) if (m.frame(start + (i * 1e9 / fps).toLong())) told++
        return told
    }

    @Test
    fun theRateComesFromTheSensorsTimestamps() {
        for (fps in listOf(30f, 60f, 120f, 240f)) {
            val m = RateMeter()
            assertEquals("told once", 1, run(m, fps, 200))
            assertEquals(fps, m.fps, fps * 0.01f)
        }
    }

    @Test
    fun theFirstFramesDoNotCount() {
        // A session that crawls for its first frames and then runs at 120.
        val m = RateMeter()
        var t = 0L
        for (i in 0 until 10) {
            t += 100_000_000L
            assertFalse(m.frame(t))
        }
        var told = false
        for (i in 0 until 60) {
            t += 8_333_333L
            told = m.frame(t) || told
        }
        assertTrue(told)
        assertEquals(120f, m.fps, 1f)
    }

    @Test
    fun tooFewFramesAreNoAnswer() {
        val m = RateMeter()
        assertEquals(0, run(m, 120f, 45))
        assertFalse(m.known)
        // A timestamp twice (two results of one frame) is one frame.
        val d = RateMeter(skip = 0, count = 2)
        assertFalse(d.frame(10))
        assertFalse(d.frame(10))
        assertFalse(d.frame(20))
        assertTrue(d.frame(30))
        d.reset()
        assertFalse(d.known)
    }

    @Test
    fun aRateTheCameraDoesNotListIsAskedForAsItIs() {
        val listed = listOf(Range(14, 30), Range(24, 24), Range(30, 30), Range(60, 60))
        // Listed: the camera's own range, fixed or with room below.
        assertEquals(Range(60, 60), Sizes.aeRange(listed, 60, fixed = true, unlisted = true))
        assertEquals(Range(14, 30), Sizes.aeRange(listed, 30, fixed = false, unlisted = true))
        assertEquals(Range(30, 30), Sizes.aeRange(listed, 30, fixed = true, unlisted = false))
        // Not listed, but found or on trial: asked for exactly. The nearest listed one below would be 60 fps under another name.
        assertEquals(Range(120, 120), Sizes.aeRange(listed, 120, fixed = true, unlisted = true))
        // Not listed and nobody said it works: the highest the camera lists below it.
        assertEquals(Range(60, 60), Sizes.aeRange(listed, 120, fixed = true, unlisted = false))
        // Cameras that count in thousandths.
        val legacy = listOf(Range(15000, 30000), Range(30000, 30000))
        assertEquals(Range(30000, 30000), Sizes.aeRange(legacy, 30, fixed = true, unlisted = false))
        assertEquals(Range(60000, 60000), Sizes.aeRange(legacy, 60, fixed = true, unlisted = true))
        assertNull(Sizes.aeRange(emptyList(), 30, fixed = true, unlisted = true))
    }
}
