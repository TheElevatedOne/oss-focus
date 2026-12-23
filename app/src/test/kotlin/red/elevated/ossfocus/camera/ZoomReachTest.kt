package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomReachTest {
    @Test
    fun howFarTheZoomGoes() {
        // klimt: the camera zooms to 10, its 5x lens on its own to 50.
        assertEquals(10f, ZoomReach.top(10f, 50f, "camera", true), 0f)
        assertEquals(50f, ZoomReach.top(10f, 50f, "lens", true), 0f)
        assertEquals(100f, ZoomReach.top(10f, 50f, "100", true), 0f)
        assertEquals(200f, ZoomReach.top(10f, 50f, "200", true), 0f)
        // A video cannot be enlarged afterwards: it ends where the lens does.
        assertEquals(50f, ZoomReach.top(10f, 50f, "100", false), 0f)
        // No lens of its own to go on with: the app enlarges from the camera's own limit, eight times at most.
        assertEquals(64f, ZoomReach.top(8f, 0f, "100", true), 0f)
        assertEquals(8f, ZoomReach.top(8f, 0f, "lens", true), 0f)
        assertEquals(8f, ZoomReach.top(1f, 0f, "100", true), 0f)
        // A lens that reaches further than the number asked for: the number holds, but never less than the camera does itself.
        assertEquals(100f, ZoomReach.top(30f, 300f, "100", true), 0f)
        assertEquals(120f, ZoomReach.top(120f, 0f, "100", true), 0f)
        // A setting nobody knows is the lens limit.
        assertEquals(50f, ZoomReach.top(10f, 50f, "far", true), 0f)
    }

    @Test
    fun whenTheLongLensTakesOver() {
        assertFalse(ZoomReach.far(9.9f, 10f, 50f, false))
        assertFalse(ZoomReach.far(10f, 10f, 50f, false))
        assertTrue(ZoomReach.far(10.2f, 10f, 50f, false))
        // On it, it stays until the zoom is clearly back inside the camera's own range.
        assertTrue(ZoomReach.far(9f, 10f, 50f, true))
        assertTrue(ZoomReach.far(8f, 10f, 50f, true))
        assertFalse(ZoomReach.far(7.9f, 10f, 50f, true))
        // Without a lens that reaches further there is nothing to take over.
        assertFalse(ZoomReach.far(30f, 10f, 0f, false))
        assertFalse(ZoomReach.far(30f, 10f, 10f, true))
    }

    @Test
    fun whatTheAppEnlargesItself() {
        assertEquals(1f, ZoomReach.enlarge(30f, 50f), 0f)
        assertEquals(1f, ZoomReach.enlarge(50f, 50f), 0f)
        assertEquals(2f, ZoomReach.enlarge(100f, 50f), 1e-4f)
        assertEquals(1.2f, ZoomReach.enlarge(12f, 10f), 1e-4f)
        assertEquals(1f, ZoomReach.enlarge(12f, 0f), 0f)
        // A touch on the enlarged view lies nearer the middle of the picture the camera delivers.
        assertEquals(0.5f, ZoomReach.toPicture(0.5f, 4f), 0f)
        assertEquals(0.625f, ZoomReach.toPicture(1f, 4f), 1e-5f)
        assertEquals(0.375f, ZoomReach.toPicture(0f, 4f), 1e-5f)
        assertEquals(0.3f, ZoomReach.toPicture(0.3f, 1f), 0f)
    }
}
