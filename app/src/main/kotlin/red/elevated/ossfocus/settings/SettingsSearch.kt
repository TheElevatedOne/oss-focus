package red.elevated.ossfocus.settings

import java.text.Normalizer

/** Finding a setting by what is typed. Plain text matching: no index to keep in step with the pages. */
object SettingsSearch {
    /** Shortest text that is searched for; below it the categories are shown. */
    const val MIN = 2

    /**
     * Words people type for a setting that its own title and summary do not hold, by title.
     * Only where the gap is real: the summary of most settings already says it.
     */
    private val more = mapOf(
        "Save location" to "gps geotag position place",
        "Shutter sound" to "mute silent quiet click",
        "Vibrate on shutter" to "haptic feedback",
        "Photo format" to "jpeg jpg heic heif png lossless",
        "Photo size" to "resolution megapixels mp",
        "Video size" to "resolution 4k 8k 1080p uhd",
        "Frame rate" to "fps 60 120 24",
        "Highest frame rate" to "fps",
        "RAW capture" to "dng",
        "Grid" to "rule of thirds lines golden",
        "Level" to "horizon tilt straight",
        "Storage folder" to "save path directory dcim",
        "Volume keys" to "buttons",
        "Zoom control" to "slider wheel",
        "Zoom reach" to "maximum 50x 100x 200x digital far telephoto",
        "Stabilisation" to "stabilization eis ois steady shake",
        "Codec" to "h264 h265 hevc avc",
        "Watermark" to "stamp date time text",
        "Hold to record" to "press and hold button",
        "Night mode engine" to "dark low light",
        "In the dark" to "night automatic low light",
        "Save selfies as previewed" to "mirror flip front",
        "Timed burst" to "interval series",
        "Intervalometer" to "interval timelapse series",
        "Viewing table (LUT)" to "log flat cube look",
        "Focus peaking" to "manual focus edges",
        "Zebra stripes on clipped highlights" to "overexposure clipping",
        "Compatibility mode" to "safe plain basic",
        "Save the report" to "log export file download",
        "Share the report" to "log export send",
        "Verbose log" to "debug",
        "Reset all settings" to "defaults restore factory",
    )

    private val marks = Regex("\\p{Mn}+")
    private val apart = Regex("[^\\p{L}\\p{N}.]+")

    /** Lower case, accents off, everything that is no letter, digit or point a space. */
    fun plain(s: String): String = marks.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase().replace(apart, " ").trim()

    fun words(query: String): List<String> = plain(query).split(' ').filter { it.isNotEmpty() }

    fun active(query: String): Boolean = plain(query).length >= MIN

    /** Every word typed is found somewhere in the title, its extra words or the other [texts] (summary, section). */
    fun matches(query: String, title: String, vararg texts: String?): Boolean {
        val w = words(query)
        if (w.isEmpty()) return false
        val extra = more[title] ?: more.entries.firstOrNull { title.startsWith(it.key + " (") }?.value
        val hay = plain(listOfNotNull(title, extra, *texts).joinToString(" "))
        return w.all { it in hay }
    }
}
