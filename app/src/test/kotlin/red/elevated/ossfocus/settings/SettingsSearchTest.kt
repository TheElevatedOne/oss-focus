package red.elevated.ossfocus.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchTest {
    @Test
    fun aSettingIsFoundByItsTitleSummaryOrSection() {
        assertTrue(SettingsSearch.matches("grid", "Grid"))
        assertTrue(SettingsSearch.matches("GRID", "Grid"))
        assertTrue("part of a word is enough while typing", SettingsSearch.matches("sharp", "Sharpening"))
        assertTrue(SettingsSearch.matches("coordinates", "Save location", "Adds GPS coordinates to photos and videos"))
        assertTrue("the section counts", SettingsSearch.matches("burst", "Number of photos", "10", "Timed burst"))
        assertFalse(SettingsSearch.matches("grid", "Level", "Shows when the phone is straight"))
    }

    @Test
    fun everyWordHasToBeThereInAnyOrder() {
        assertTrue(SettingsSearch.matches("sound shutter", "Shutter sound"))
        assertTrue(SettingsSearch.matches("hdr video", "10-bit HDR video"))
        assertFalse(SettingsSearch.matches("hdr photo", "10-bit HDR video"))
        assertTrue(SettingsSearch.matches("10 bit", "10-bit HDR video"))
    }

    @Test
    fun wordsPeopleTypeForIt() {
        assertTrue(SettingsSearch.matches("gps", "Save location"))
        assertTrue(SettingsSearch.matches("fps", "Frame rate"))
        assertTrue(SettingsSearch.matches("dng", "RAW capture"))
        assertTrue(SettingsSearch.matches("png", "Photo format"))
        assertTrue("a title that names the camera after it", SettingsSearch.matches("resolution", "Photo size (camera 0)"))
        assertTrue(SettingsSearch.matches("h.265", "Codec", "HEVC / H.265 (smaller files)"))
        assertFalse(SettingsSearch.matches("gps", "Grid"))
    }

    @Test
    fun whatIsTypedIsReadLeniently() {
        assertEquals("stabilisation", SettingsSearch.plain("  Stabilisation! "))
        assertEquals("cafe 4k", SettingsSearch.plain("Café – 4K"))
        assertFalse("one letter is no search yet", SettingsSearch.active("g"))
        assertFalse(SettingsSearch.active("  "))
        assertTrue(SettingsSearch.active("gr"))
        assertFalse("nothing typed finds nothing", SettingsSearch.matches("", "Grid"))
    }
}
