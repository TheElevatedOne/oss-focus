package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Test
import red.elevated.ossfocus.media.DngWriter

/** The colour pattern written for sensors that keep groups of pixels under one filter. */
class DngPatternTest {
    private fun pattern(qx: Int, qy: Int): String {
        val colours = "RGGB" // the 2x2 colours of an RGGB sensor, by place
        return (0 until 2 * qy).joinToString("/") { r -> (0 until 2 * qx).joinToString("") { c -> colours[DngWriter.cell(r, c, qx, qy)].toString() } }
    }

    @Test
    fun theUsualPatternStaysAsItIs() {
        assertEquals("RG/GB", pattern(1, 1))
    }

    @Test
    fun quadBayerRepeatsEveryFourPixels() {
        assertEquals("RRGG/RRGG/GGBB/GGBB", pattern(2, 2))
    }

    @Test
    fun nonaBayerRepeatsEverySixPixels() {
        assertEquals("RRRGGG/RRRGGG/RRRGGG/GGGBBB/GGGBBB/GGGBBB", pattern(3, 3))
    }

    @Test
    fun thePatternGoesOnPastOneRepeat() {
        // Pixel 4 of a quad sensor starts the next repeat, pixel 6 is green again.
        assertEquals(0, DngWriter.cell(4, 4, 2, 2))
        assertEquals(1, DngWriter.cell(4, 6, 2, 2))
        assertEquals(3, DngWriter.cell(7, 7, 2, 2))
    }
}
