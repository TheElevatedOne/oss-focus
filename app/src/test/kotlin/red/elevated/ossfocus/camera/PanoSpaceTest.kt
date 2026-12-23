package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

class PanoSpaceTest {
    private val id = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** The camera turned by [deg] about its own upright axis (y down): its picture then shows what lay to the right. */
    private fun yaw(deg: Float): FloatArray {
        val a = deg * PanoMath.DEG
        return floatArrayOf(cos(a), 0f, sin(a), 0f, 1f, 0f, -sin(a), 0f, cos(a))
    }

    @Test
    fun aFrameJustTakenFillsTheView() {
        val c = PanoMath.shotCorners(id, id, 1000f, 1600, 1200, 0, false)!!
        assertEquals(listOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), c.toList().map { Math.round(it * 1000) / 1000f })
        // A sensor mounted a quarter turn round (every phone's): the frame's top left is the view's top right.
        val p = PanoMath.shotCorners(id, id, 1000f, 1600, 1200, 90, false)!!
        assertEquals(listOf(1f, 0f, 1f, 1f, 0f, 1f, 0f, 0f), p.toList().map { Math.round(it * 1000) / 1000f })
    }

    @Test
    fun itStaysWhereItWasShotWhenThePhoneTurns() {
        val f = 1000f
        // The phone has turned 20 degrees to the right since: the frame hangs to the left, its edges where the
        // directions they were shot in fall now.
        val c = PanoMath.shotCorners(id, yaw(20f), f, 1600, 1200, 0, false)!!
        val half = atan(800f / f)
        assertEquals(0.5f + f * tan(half - 20f * PanoMath.DEG) / 1600, c[2], 0.002f)
        assertEquals(0.5f + f * tan(-half - 20f * PanoMath.DEG) / 1600, c[0], 0.002f)
        assertEquals(c[2], c[4], 1e-5f)
        assertEquals(c[0], c[6], 1e-5f)
        assertTrue("the edge further from the middle of the view is drawn longer", (c[7] - c[1]) > (c[5] - c[3]))
        val mid = (c[0] + c[2]) / 2
        // Turned back: where it was.
        assertEquals(0f, PanoMath.shotCorners(yaw(20f), yaw(20f), f, 1600, 1200, 0, false)!![0], 1e-4f)
        // The front camera's view is a mirror.
        val m = PanoMath.shotCorners(id, yaw(20f), f, 1600, 1200, 0, true)!!
        assertEquals(1f - mid, (m[0] + m[2]) / 2, 1e-4f)
    }

    @Test
    fun whatLiesBehindOrFarToTheSideIsNotDrawn() {
        assertNull(PanoMath.shotCorners(id, yaw(180f), 1000f, 1600, 1200, 0, false))
        assertNull(PanoMath.shotCorners(id, yaw(95f), 1000f, 1600, 1200, 0, false))
        assertNotNull(PanoMath.shotCorners(id, yaw(35f), 1000f, 1600, 1200, 0, false))
    }

    @Test
    fun aTouchOnTheSmallLiveViewIsAPointOfThePicture() {
        // The live view takes the middle half: its corner is the picture's corner, the screen's corner is outside it.
        assertEquals(0f, ZoomReach.toPicture(0.25f, PanoMath.SPACE_VIEW), 1e-5f)
        assertEquals(1f, ZoomReach.toPicture(0.75f, PanoMath.SPACE_VIEW), 1e-5f)
        assertEquals(0.5f, ZoomReach.toPicture(0.5f, PanoMath.SPACE_VIEW), 0f)
        assertEquals(0f, ZoomReach.toPicture(0.1f, PanoMath.SPACE_VIEW), 0f)
    }
}
