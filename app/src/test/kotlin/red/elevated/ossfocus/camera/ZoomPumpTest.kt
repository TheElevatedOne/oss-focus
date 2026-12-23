package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomPumpTest {
    @Test
    fun theFirstValueGoesOutAtOnce() {
        val p = ZoomPump(80)
        assertTrue(p.changed(1000))
        assertEquals(-1L, p.wait(1000))
    }

    @Test
    fun whatComesWhileOneIsOnItsWayWaitsAndOnlyTheNewestIsSent() {
        val p = ZoomPump(80)
        assertTrue(p.changed(1000))
        // A finger on the slider: a value every few milliseconds.
        var sent = 1
        for (t in 1004L..1060L step 4) if (p.changed(t)) sent++
        assertEquals("nothing more went to the camera", 1, sent)
        assertEquals(20L, p.wait(1060))
        // The first frame of the request shows: the value that waited goes out, once.
        assertTrue(p.arrived(1066))
        assertFalse(p.arrived(1070))
        assertEquals(-1L, p.wait(1070))
    }

    @Test
    fun withoutAFrameTheTimeDecides() {
        val p = ZoomPump(80)
        assertTrue(p.changed(0))
        assertFalse(p.changed(30))
        assertFalse(p.due(60))
        assertTrue(p.due(81))
        assertFalse("sent once", p.due(82))
        // And a value after the time is up needs no frame at all.
        assertTrue(p.changed(200))
    }

    @Test
    fun aSlowDragIsNotHeldBack() {
        val p = ZoomPump(80)
        assertTrue(p.changed(0))
        assertFalse(p.arrived(33))
        assertTrue(p.changed(40))
        assertFalse(p.arrived(70))
        assertTrue(p.changed(75))
    }

    @Test
    fun aNewSessionForgetsWhatWasOnItsWay() {
        val p = ZoomPump(80)
        assertTrue(p.changed(0))
        assertFalse(p.changed(10))
        p.reset()
        assertEquals(-1L, p.wait(20))
        assertFalse(p.due(500))
        assertTrue(p.changed(20))
    }

    @Test
    fun aDragOfFourSecondsSendsNoMoreThanOneRequestAFrame() {
        val p = ZoomPump(80)
        var sent = 0
        var flying = -1L
        // Touch events at 120 a second, frames at 30 a second arriving 50 ms after their request.
        for (t in 0L until 4000L) {
            if (t % 8 == 0L && p.changed(t)) {
                sent++
                flying = t
            }
            if (flying >= 0 && t - flying == 50L) {
                flying = -1
                if (p.arrived(t)) {
                    sent++
                    flying = t
                }
            }
        }
        assertTrue("$sent requests in 4 s", sent in 60..82)
    }
}
