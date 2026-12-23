package red.elevated.ossfocus.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** How a minute or more of starlight is collected: arithmetic only, so that it can be checked without a camera. */
internal object Astro {
    /** One exposure, and how many of them. */
    class Plan(val exposureNs: Long, val iso: Int, val frames: Int) {
        val totalMs: Long get() = exposureNs / 1_000_000L * frames
    }

    const val SECOND = 1_000_000_000L

    /** How bright, of 255, the sky should come out on average. */
    const val TARGET = 46f

    /** The most exposures one picture is made of. */
    const val MOST = 240

    /**
     * The longest exposure in which stars stay points instead of short lines: 16 s for a main camera (26 mm on
     * small film), in proportion less for longer lenses, never more than the sensor allows.
     */
    fun longest(focal35: Float, maxNs: Long): Long {
        val byLens = if (focal35 > 1f) 16.0 * 26.0 / focal35 else 16.0
        return min((byLens.coerceIn(1.0, 20.0) * SECOND).toLong(), maxNs)
    }

    /** The highest gain stars are taken with: what the sensor amplifies itself, but at least 1600 and not above 3200. */
    fun isoCap(isoLow: Int, isoHigh: Int, analog: Int): Int = analog.coerceIn(1600, 3200).coerceIn(isoLow, max(isoLow, isoHigh))

    /** The trial exposure the real ones are set by: a second at most, at the highest gain. */
    fun probe(per: Long, minNs: Long, isoLow: Int, isoHigh: Int, analog: Int): Pair<Long, Int> =
        min(per, SECOND).coerceAtLeast(minNs) to isoCap(isoLow, isoHigh, analog)

    /** A trial exposure brighter than this, of 255, is white all over and says nothing. */
    const val BLOWN = 232f

    /**
     * A trial with a sixteenth of the light of the one before: shorter first, then with less gain. Null when the
     * camera cannot go lower.
     */
    fun dimmer(ns: Long, iso: Int, minNs: Long, isoLow: Int): Pair<Long, Int>? {
        var t = ns
        var g = iso
        var cut = 16.0
        val shorter = (t / cut).toLong().coerceAtLeast(minNs)
        cut /= t.toDouble() / shorter
        t = shorter
        if (cut > 1.01) g = (g / cut).roundToInt().coerceAtLeast(isoLow)
        return if (t == ns && g == iso) null else t to g
    }

    /** A picture's brightness of 255 as light, on a scale where white is 1. */
    fun light(mean: Float): Float = (mean.coerceIn(0f, 255f) / 255f).pow(2.2f)

    /**
     * [probeMean]: how bright (of 255) the trial exposure of [probeNs] at [probeIso] came out. The real exposures
     * are as long as [per] allows, with the gain that brings the sky to [TARGET]; where even the lowest gain is
     * too much the exposure gets shorter. [seconds]: for how long light is collected in all.
     */
    fun plan(seconds: Int, per: Long, minNs: Long, isoLow: Int, isoHigh: Int, analog: Int, probeMean: Float, probeNs: Long, probeIso: Int): Plan {
        val cap = isoCap(isoLow, isoHigh, analog)
        val had = probeNs.toDouble() * probeIso
        val full = per.toDouble() * cap
        // A black trial says nothing but "more": everything the camera has.
        val want = if (probeMean < 1.5f) full else (had * light(TARGET) / light(probeMean)).coerceIn(min(had / 64, full), full)
        var t = per
        var iso = (want / t).roundToInt()
        if (iso < isoLow) {
            iso = isoLow
            t = (want / iso).toLong().coerceIn(min(minNs, per), per)
        }
        iso = iso.coerceIn(isoLow, cap)
        val frames = (seconds * SECOND.toDouble() / t).roundToInt().coerceIn(1, MOST)
        return Plan(t, iso, frames)
    }

    /** "1 minute", "30 seconds". */
    fun name(seconds: Int): String = when {
        seconds % 60 == 0 && seconds >= 120 -> "${seconds / 60} minutes"
        seconds == 60 -> "1 minute"
        else -> "$seconds seconds"
    }

    /** "1 min", "30 s": for a button. */
    fun short(seconds: Int): String = if (seconds % 60 == 0) "${seconds / 60} min" else "$seconds s"
}
