package red.elevated.ossfocus.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewLutTest {
    @Test
    fun `the flat profile and its viewing curve undo each other up to the screen's own curve`() {
        // Encoded flat and seen through the table, light comes out as sRGB would show it.
        for (x in listOf(0f, 0.01f, 0.18f, 0.5f, 1f)) {
            val srgb = if (x <= 0.0031308f) x * 12.92f else 1.055f * Math.pow(x.toDouble(), 1 / 2.4).toFloat() - 0.055f
            assertEquals("light $x", srgb, ViewLut.flatToNormal(ViewLut.flatEncode(x)), 0.002f)
        }
        // Middle grey sits higher in the flat picture than on an ordinary screen: that is what "flat" is.
        assertTrue(ViewLut.flatEncode(0.18f) > 0.52f)
        val lut = ViewLut.forFlat(17)
        assertEquals(17, lut.n)
        assertEquals(17 * 17 * 17 * 3, lut.data.size)
        // Grey stays grey, black black and white white.
        for (i in listOf(0, 5, 16)) {
            val c = lut.at(i, i, i)
            assertEquals(c[0], c[1], 0f)
            assertEquals(c[1], c[2], 0f)
        }
        assertEquals(0f, lut.at(0, 0, 0)[0], 0f)
        assertEquals(1f, lut.at(16, 16, 16)[0], 1e-4f)
        // Red steps along the first index.
        assertTrue(lut.at(8, 0, 0)[0] > 0.3f && lut.at(8, 0, 0)[1] == 0f && lut.at(0, 8, 0)[1] > 0.3f && lut.at(0, 0, 8)[2] > 0.3f)
    }

    @Test
    fun `a cube file is read as written`() {
        val text = buildString {
            append("# made for a test\nTITLE \"swap\"\nLUT_3D_SIZE 2\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n\n")
            // Red and blue change places.
            for (b in 0..1) for (g in 0..1) for (r in 0..1) append("$b.0 $g.0 $r.0\n")
        }
        val lut = ViewLut.parseCube(text, "swap")
        assertNotNull(lut)
        assertEquals(2, lut!!.n)
        assertEquals(listOf(0f, 0f, 1f), lut.at(1, 0, 0).toList())
        assertEquals(listOf(1f, 0f, 0f), lut.at(0, 0, 1).toList())
        assertEquals(listOf(0f, 1f, 0f), lut.at(0, 1, 0).toList())
        // The nearest colour matrix says the same thing here, exactly: such a table is a straight change.
        val m = lut.matrix()
        assertEquals(0f, m[0], 1e-4f)
        assertEquals(1f, m[2], 1e-4f)
        assertEquals(1f, m[6], 1e-4f)
        assertEquals(1f, m[10], 1e-4f)
        assertEquals(0f, m[12], 1e-4f)
        assertEquals(0f, m[4], 1e-2f)
        assertEquals(1f, m[18], 0f)
    }

    @Test
    fun `a single curve becomes a table and nonsense is refused`() {
        val one = "LUT_1D_SIZE 3\n0 0 0\n0.25 0.5 0.75\n1 1 1\n"
        val lut = ViewLut.parseCube(one, "curve")
        assertNotNull(lut)
        assertEquals(33, lut!!.n)
        // Half way in: the curve's middle row.
        val c = lut.at(16, 16, 16)
        assertEquals(0.25f, c[0], 1e-4f)
        assertEquals(0.5f, c[1], 1e-4f)
        assertEquals(0.75f, c[2], 1e-4f)
        assertNull(ViewLut.parseCube("hello world", "x"))
        assertNull(ViewLut.parseCube("LUT_3D_SIZE 2\n0 0 0\n1 1 1\n", "too few rows"))
        assertNull(ViewLut.parseCube("LUT_3D_SIZE 900\n", "too large"))
        assertNull(ViewLut.parseCube("LUT_3D_SIZE 2\nDOMAIN_MAX 2 2 2\n" + "0 0 0\n".repeat(8), "another input range"))
    }

    @Test
    fun `the matrix that stands in for the flat table takes the lifted middle down`() {
        val m = ViewLut.forFlat().matrix()
        // The flat curve is close to a straight line that starts below zero: about the same slope, everything darker.
        for (o in 0..2) {
            assertTrue("slope ${m[o * 5 + o]}", m[o * 5 + o] > 0.85f && m[o * 5 + o] < 1.1f)
            assertTrue("start ${m[o * 5 + 4]}", m[o * 5 + 4] < 0f)
            for (q in 0..2) if (q != o) assertEquals(0f, m[o * 5 + q], 1e-3f)
            // Middle grey of the flat picture comes out near where a screen shows middle grey.
            val grey = m[o * 5 + o] * ViewLut.flatEncode(0.18f) + m[o * 5 + 4] / 255f
            assertEquals(0.46f, grey, 0.05f)
        }
    }
}
