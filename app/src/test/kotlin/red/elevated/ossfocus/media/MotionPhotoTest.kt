package red.elevated.ossfocus.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionPhotoTest {
    @Test
    fun theViewfindersSoftCopyIsCutOutWhereThePhotoStaysSharp() {
        val w = 96
        val h = 128
        val px = IntArray(w * h) { 0xFF336699.toInt() }
        // A band lying flat through the middle, a fifth of the short side to either side.
        val band = TiltShift.Spec(false, 0.5f, 0.5f, 0.2f, 0f)
        TiltShift.fade(px, w, h, band)
        fun alpha(x: Int, y: Int) = px[y * w + x] ushr 24
        assertEquals(0, alpha(48, 64))
        assertEquals(0, alpha(3, 70))
        assertEquals(255, alpha(48, 2))
        assertEquals(255, alpha(90, 125))
        // In between it comes in evenly, the same above and below.
        val mid = alpha(48, 64 - 19 - 14)
        assertTrue("half way: $mid", mid in 100..150)
        assertEquals(mid, alpha(48, 64 + 19 + 13))
        // The colour is left alone.
        assertTrue(px.all { it and 0xFFFFFF == 0x336699 })
        // A circle: sharp in the middle, soft in every corner.
        val round = IntArray(w * h) { 0xFF000000.toInt() }
        TiltShift.fade(round, w, h, TiltShift.Spec(true, 0.5f, 0.5f, 0.2f, 0f))
        assertEquals(0, round[64 * w + 48] ushr 24)
        for ((x, y) in listOf(0 to 0, 95 to 0, 0 to 127, 95 to 127)) assertEquals(255, round[y * w + x] ushr 24)
    }

    /** A JPEG as far as its segments go: start, an EXIF segment, a made-up scan, end. */
    private fun jpeg(): ByteArray {
        val exif = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(20) { it.toByte() }
        val len = exif.size + 2
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + exif +
            byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte())
    }

    @Test
    fun `the clip sits behind the picture and the note says where`() {
        val still = jpeg()
        val clip = ByteArray(5000) { (it * 31).toByte() }
        val out = MediaSaver.motionPhoto(still, clip, 1_234_567)
        // The clip is the file's end, byte for byte.
        assertArrayEquals(clip, out.copyOfRange(out.size - clip.size, out.size))
        // What is before it is a JPEG that ends where a JPEG ends.
        val head = out.copyOfRange(0, out.size - clip.size)
        assertEquals(0xFF.toByte(), head[0])
        assertEquals(0xD8.toByte(), head[1])
        assertEquals(0xFF.toByte(), head[head.size - 2])
        assertEquals(0xD9.toByte(), head[head.size - 1])
        // The EXIF segment is still first, the note comes right after it.
        assertEquals("Exif", String(head, 6, 4, Charsets.US_ASCII))
        val exifEnd = 4 + (((head[4].toInt() and 0xFF) shl 8) or (head[5].toInt() and 0xFF))
        assertEquals(0xFF.toByte(), head[exifEnd])
        assertEquals(0xE1.toByte(), head[exifEnd + 1])
        val noteLen = ((head[exifEnd + 2].toInt() and 0xFF) shl 8) or (head[exifEnd + 3].toInt() and 0xFF)
        val note = String(head, exifEnd + 4, noteLen - 2, Charsets.UTF_8)
        assertTrue(note.startsWith("http://ns.adobe.com/xap/1.0/\u0000"))
        assertTrue(note.contains("GCamera:MotionPhoto=\"1\""))
        assertTrue(note.contains("GCamera:MotionPhotoPresentationTimestampUs=\"1234567\""))
        assertTrue(note.contains("Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"5000\""))
        assertTrue(note.contains("GCamera:MicroVideoOffset=\"5000\""))
        // The rest of the picture is untouched.
        assertArrayEquals(still.copyOfRange(exifEnd, still.size), head.copyOfRange(exifEnd + 2 + noteLen, head.size))
    }

    @Test
    fun `what is no JPEG stays as it is`() {
        val notJpeg = ByteArray(40) { 7 }
        assertSame(notJpeg, MediaSaver.motionPhoto(notJpeg, ByteArray(10), 0))
    }

    @Test
    fun `tilt-shift keeps a band sharp and blurs the rest more with the distance`() {
        val w = 400
        val h = 300
        val band = TiltShift.Spec(false, 0.5f, 0.4f, 0.10f, 0f)
        // Inside the band nothing, at its edge nothing yet, then rising, and all of it a third of the short side out.
        assertEquals(0f, TiltShift.amount(band, 10f, 120f, w, h), 0f)
        assertEquals(0f, TiltShift.amount(band, 390f, 149f, w, h), 0f)
        assertEquals(0.5f, TiltShift.amount(band, 200f, 120f + 30f + 45f, w, h), 0.01f)
        assertEquals(1f, TiltShift.amount(band, 200f, 120f + 30f + 91f, w, h), 0f)
        assertEquals(TiltShift.amount(band, 50f, 60f, w, h), TiltShift.amount(band, 350f, 180f, w, h), 1e-4f)
        // Turned a quarter, the band stands upright: now the distance sideways counts.
        val upright = TiltShift.Spec(false, 0.5f, 0.4f, 0.10f, 90f)
        assertEquals(0f, TiltShift.amount(upright, 200f, 290f, w, h), 1e-4f)
        assertEquals(1f, TiltShift.amount(upright, 60f, 120f, w, h), 0f)
        // A circle: the distance from its middle.
        val circle = TiltShift.Spec(true, 0.25f, 0.5f, 0.2f, 0f)
        assertEquals(0f, TiltShift.amount(circle, 100f + 59f, 150f, w, h), 0f)
        assertEquals(1f, TiltShift.amount(circle, 100f + 151f, 150f, w, h), 0f)
        assertTrue(TiltShift.amount(circle, 100f, 150f + 100f, w, h) in 0.4f..0.5f)
    }

    @Test
    fun `tilt-shift goes into the photo where the viewfinder showed it`() {
        // Upright: as shown.
        var s = TiltShift.forPhoto(false, 0.3f, 0.2f, 16, 10, 0, false)
        assertEquals(0.3f, s.cx, 0f)
        assertEquals(0.2f, s.cy, 0f)
        assertEquals(0.16f, s.width, 1e-6f)
        assertEquals(10f, s.angle, 0f)
        // Left side up: the viewfinder's top is the photo's right, its left the photo's top.
        s = TiltShift.forPhoto(false, 0.3f, 0.2f, 16, 10, 90, false)
        assertEquals(0.8f, s.cx, 1e-6f)
        assertEquals(0.3f, s.cy, 1e-6f)
        assertEquals("flat in the photo stays flat", 10f, s.angle, 0f)
        s = TiltShift.forPhoto(true, 0.3f, 0.2f, 16, 0, 180, false)
        assertEquals(0.7f, s.cx, 1e-6f)
        assertEquals(0.8f, s.cy, 1e-6f)
        s = TiltShift.forPhoto(true, 0.3f, 0.2f, 16, 0, 270, false)
        assertEquals(0.2f, s.cx, 1e-6f)
        assertEquals(0.7f, s.cy, 1e-6f)
        // Saved the other way round than shown (a front camera's true picture): left and right change places.
        s = TiltShift.forPhoto(false, 0.3f, 0.2f, 16, 10, 0, true)
        assertEquals(0.7f, s.cx, 1e-6f)
        assertEquals(-10f, s.angle, 0f)
    }

    @Test
    fun `the blur spreads a point evenly and keeps a flat area as it is`() {
        val w = 40
        val h = 30
        val flat = IntArray(w * h) { 0xFF336699.toInt() }
        TiltShift.blur(flat, w, h, 3)
        assertTrue(flat.all { it == 0xFF336699.toInt() })
        val dot = IntArray(w * h) { 0xFF000000.toInt() }
        dot[15 * w + 20] = 0xFFFFFFFF.toInt()
        TiltShift.blur(dot, w, h, 2)
        fun g(x: Int, y: Int) = (dot[y * w + x] shr 8) and 0xFF
        assertTrue("the middle is the brightest", g(20, 15) >= g(21, 15) && g(21, 15) >= g(23, 15))
        assertEquals("the same to both sides", g(18, 15), g(22, 15))
        assertEquals(g(20, 13), g(20, 17))
        assertEquals(0, g(20, 15 + 5))
        assertEquals(0xFF, dot[0] ushr 24)
    }

    @Test
    fun `a shaken picture is less sharp than a still one of the same scene`() {
        val w = 160
        val h = 120
        val sharp = ByteArray(w * h) { i -> if (((i % w) / 8 + (i / w) / 8) % 2 == 0) 40 else (-56).toByte() }
        // The same, smeared over five samples sideways.
        val shaken = ByteArray(w * h) { i ->
            val x = i % w
            var sum = 0
            for (d in -2..2) sum += sharp[i - x + (x + d).coerceIn(0, w - 1)].toInt() and 0xFF
            (sum / 5).toByte()
        }
        val a = Sharpness.of(sharp, w, h)
        val b = Sharpness.of(shaken, w, h)
        assertTrue("sharp $a, shaken $b", a > b * 1.5)
        assertEquals(0.0, Sharpness.of(ByteArray(w * h) { 90 }, w, h), 0.0)
        assertEquals(0.0, Sharpness.of(ByteArray(4), 2, 2), 0.0)
    }
}
