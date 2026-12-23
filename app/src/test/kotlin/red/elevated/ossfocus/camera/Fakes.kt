package red.elevated.ossfocus.camera

import android.util.Range
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import red.elevated.ossfocus.profile.DeviceProfile
import red.elevated.ossfocus.profile.Win
import red.elevated.ossfocus.settings.Pref
import red.elevated.ossfocus.settings.PrefSource

/** Settings from a map; what is not in it has its default. */
class MapPrefs(vararg set: Pair<Pref<*>, Any>) : PrefSource {
    private val map = HashMap<String, Any>().apply { for ((p, v) in set) put(p.key, v) }

    @Suppress("UNCHECKED_CAST")
    override fun <T> get(p: Pref<T>): T = (map[p.key] as T?) ?: p.def

    operator fun <T : Any> set(p: Pref<T>, v: T) {
        map[p.key] = v
    }
}

/** A phone's video encoders: HEVC up to a width, with or without 10-bit. */
class FakeEncoders(
    private val hevcWidth: Int = 7680, private val tenBit: Boolean = true, private val top: Int = 100_000_000,
    /** The HDR formats besides HLG that the phone encodes. */
    private val formats: Set<Long> = emptySet(),
) : Encoders {
    override fun hdr(format: Long, size: Size, fps: Int) = hevc10(size, fps) && (format == Hdr.HLG || format in formats)

    override fun hevc(size: Size, fps: Int) = size.width <= hevcWidth
    override fun hevc10(size: Size, fps: Int) = tenBit && size.width <= hevcWidth
    override fun maxBitrate(hevc: Boolean) = top
}

class FakeCtx(
    override val prefs: MapPrefs = MapPrefs(),
    override var mode: Mode = Mode.PHOTO,
    override val sdk: Int = 37,
    override var safe: Boolean = false,
    override val profile: DeviceProfile? = null,
    override var hsRecord: Boolean = false,
    override var analysisActive: Boolean = false,
    override val nativeProc: Boolean = true,
    override val encoders: Encoders = FakeEncoders(),
    private val nightByExtension: Boolean = true,
    private val extHere: Boolean = true,
    private val extEverywhere: Boolean = false,
    /** Frame rates tried by hand before, by [Sizes.rateKey]: 1 arrived, -1 did not. */
    private val trials: Map<String, Int> = emptyMap(),
) : PlanCtx {
    override fun rateTrial(c: CamCaps, size: Size, fps: Int) = trials[Sizes.rateKey(c, size, fps)] ?: 0
    override fun extensionHere(c: CamCaps, extension: Int) = extHere
    override fun extensionEverywhere(c: CamCaps, extension: Int) = extEverywhere
    override fun nightExtension(c: CamCaps) = nightByExtension && android.hardware.camera2.CameraExtensionCharacteristics.EXTENSION_NIGHT in Sizes.extensionsOf(this, c)
}

fun size(s: String): Size = s.trim().split(' ')[0].split('x').let { Size(it[0].toInt(), it[1].toInt()) }

private fun List<Size>.bigFirst() = sortedByDescending { it.width.toLong() * it.height }

/** A camera described by hand. Stream sizes as "WxH" lists per ImageFormat value. */
class FakeCaps(
    override val id: String = "0",
    override val isFront: Boolean = false,
    override val isLegacy: Boolean = false,
    override val manualSensor: Boolean = true,
    override val rawCapable: Boolean = false,
    override val highSpeedCapable: Boolean = false,
    override val tenBit: Boolean = false,
    override val megapixels: Float = 12f,
    fps: List<Pair<Int, Int>> = listOf(15 to 30, 30 to 30),
    override val eisModes: IntArray = intArrayOf(0, 1),
    override val oisModes: IntArray = intArrayOf(0),
    override val sceneModes: IntArray = intArrayOf(0),
    override val faceModes: IntArray = intArrayOf(0, 1),
    override val dynamicRanges: Set<Long> = emptySet(),
    private val out: Map<Int, List<String>> = emptyMap(),
    private val maxRes: Map<Int, List<String>> = emptyMap(),
    private val preview: List<String> = listOf("1920x1080", "1440x1080", "1280x720", "640x480"),
    /** Recorder sizes with the shortest frame time in ms. */
    private val recorder: List<Pair<String, Double>> = emptyList(),
    private val highSpeed: Map<String, List<Pair<Int, Int>>> = emptyMap(),
    private val ext: Map<Int, List<String>> = emptyMap(),
    override var wins: List<Win> = emptyList(),
    override val pixelArray: Size? = null,
    private val keys: Map<String, Set<String>> = emptyMap(),
    private val tables: Map<String, IntArray> = emptyMap(),
) : CamCaps {
    override fun keyNames(kind: String) = keys[kind].orEmpty()
    override fun ints(key: String) = tables[key]
    override val fpsRanges: Array<Range<Int>> = fps.map { Range(it.first, it.second) }.toTypedArray()
    override fun sizes(format: Int) = out[format].orEmpty().map(::size).bigFirst()
    override fun maxResSizes(format: Int) = maxRes[format].orEmpty().map(::size).bigFirst()
    override fun previewSizes() = preview.map(::size).bigFirst()
    override fun recorderSizes() = recorder.map { size(it.first) }.bigFirst()
    override fun recorderFrameNs(size: Size) = recorder.firstOrNull { size(it.first) == size }?.let { (it.second * 1_000_000).toLong() } ?: 0L
    override fun highSpeedSizes() = highSpeed.keys.map(::size)
    override fun highSpeedRanges(size: Size) = highSpeed.entries.firstOrNull { size(it.key) == size }?.value.orEmpty().map { Range(it.first, it.second) }
    override fun extensions() = ext.keys
    override fun extensionSizes(extension: Int, format: Int) = ext[extension].orEmpty().map(::size).bigFirst()
}

/** A camera as the fine-tune probe of a real phone recorded it (see tools/probe-fixture). */
class ProbeCaps(override val id: String, private val o: JSONObject) : CamCaps {
    private val ch: JSONObject = o.getJSONObject("characteristics")
    private val streams: JSONObject? = o.optJSONObject("streams")
    private val streamsMax: JSONObject? = o.optJSONObject("streamsMaximumResolution")

    private fun JSONArray?.list(): List<String> = if (this == null) emptyList() else (0 until length()).map { get(it).toString() }

    /** "[0, 1]" as an array, or entries like "18 (HDR)". */
    private fun arr(key: String): IntArray =
        ch.optJSONArray(key).list().mapNotNull { it.trim().split(' ')[0].toIntOrNull() }.toIntArray()

    override var wins: List<Win> = emptyList()
    override val pixelArray: Size? = ch.optString("android.sensor.info.pixelArraySize", "").let { if ('x' in it) size(it) else null }
    override fun keyNames(kind: String): Set<String> = when (kind) {
        "request" -> o.optJSONArray("requestKeys").list().toSet()
        "session" -> o.optJSONArray("sessionKeys").list().toSet()
        "characteristics" -> ch.keys().asSequence().toSet()
        else -> emptySet()
    }
    override fun ints(key: String): IntArray? = if (ch.has(key)) arr(key) else null

    private val caps = arr("android.request.availableCapabilities")
    override val isFront = ch.optString("android.lens.facing").startsWith("0")
    override val isLegacy = ch.optString("android.info.supportedHardwareLevel").startsWith("2")
    override val manualSensor = 1 in caps
    override val rawCapable = 3 in caps
    override val highSpeedCapable = 9 in caps
    override val tenBit = 18 in caps
    override val megapixels = size(ch.optString("android.sensor.info.pixelArraySize", "0x0")).let { it.width.toLong() * it.height / 1_000_000f }
    override val fpsRanges: Array<Range<Int>> = ch.optJSONArray("android.control.aeAvailableTargetFpsRanges").list().map {
        val (a, b) = it.trim('[', ']').split(',').map { n -> n.trim().toInt() }
        Range(a, b)
    }.toTypedArray()
    override val eisModes = arr("android.control.availableVideoStabilizationModes")
    override val oisModes = arr("android.lens.info.availableOpticalStabilization")
    override val sceneModes = arr("android.control.availableSceneModes")
    override val faceModes = arr("android.statistics.info.availableFaceDetectModes")
    override val dynamicRanges: Set<Long> = o.optJSONArray("dynamicRangeProfiles").list().map { it.toLong() }.toSet()

    private fun name(format: Int) = when (format) {
        0x100 -> "JPEG"
        0x23 -> "YUV_420_888"
        0x20 -> "RAW_SENSOR"
        0x22 -> "PRIVATE"
        0x48454946 -> "HEIC"
        else -> "0x" + Integer.toHexString(format)
    }

    private fun entries(map: JSONObject?, format: Int): List<String> {
        val f = map?.optJSONObject("output")?.optJSONObject(name(format)) ?: return emptyList()
        return f.optJSONArray("sizes").list() + f.optJSONArray("highResolutionSizes").list()
    }

    override fun sizes(format: Int) = entries(streams, format).map(::size).distinct().bigFirst()
    override fun maxResSizes(format: Int) = entries(streamsMax, format).map(::size).distinct().bigFirst()
    override fun previewSizes() = sizes(0x22)
    override fun recorderSizes() = streams?.optJSONArray("mediaRecorderSizes").list().map(::size).filter { it.width >= 640 }.distinct().bigFirst()

    override fun recorderFrameNs(size: Size): Long {
        val line = entries(streams, 0x22).firstOrNull { size(it) == size } ?: return 0
        return Regex("minFrame=(\\d+)us").find(line)?.groupValues?.get(1)?.toLong()?.times(1000) ?: 0
    }

    private val hs: Map<Size, List<Range<Int>>> = streams?.optJSONArray("highSpeedVideo").list().associate { line ->
        size(line) to Regex("\\[(\\d+), (\\d+)]").findAll(line).map { Range(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.toList()
    }

    override fun highSpeedSizes() = hs.keys.toList()
    override fun highSpeedRanges(size: Size) = hs[size].orEmpty()

    private val extNames = mapOf("AUTO" to 0, "FACE_RETOUCH" to 1, "BOKEH" to 2, "HDR" to 3, "NIGHT" to 4)

    override fun extensions(): Set<Int> = o.optJSONObject("extensions")?.keys()?.asSequence()?.mapNotNull { extNames[it] }?.toSet().orEmpty()

    override fun extensionSizes(extension: Int, format: Int): List<Size> {
        val e = o.optJSONObject("extensions")?.optJSONObject(extNames.entries.first { it.value == extension }.key) ?: return emptyList()
        return e.optJSONArray(if (format == 0) "previewSizes" else "stillSizes_" + name(format)).list().map(::size).bigFirst()
    }

    companion object {
        /** All cameras of a fixture in src/test/resources/probes. */
        fun load(name: String): Map<String, ProbeCaps> {
            val text = ProbeCaps::class.java.getResourceAsStream("/probes/$name.json")!!.bufferedReader().use { it.readText() }
            val cams = JSONObject(text).getJSONObject("cameras")
            return cams.keys().asSequence().associateWith { ProbeCaps(it, cams.getJSONObject(it)) }
        }
    }
}
