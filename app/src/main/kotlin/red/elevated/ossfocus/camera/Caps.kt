package red.elevated.ossfocus.camera

import android.util.Range
import android.util.Size
import red.elevated.ossfocus.profile.Win
import red.elevated.ossfocus.profile.DeviceProfile
import red.elevated.ossfocus.settings.PrefSource

/**
 * What the planner ([Sizes]) needs to know about one camera. [CamInfo] answers from the phone itself; the
 * tests answer from the probe of an exported report, so the choices for any phone can be checked on a PC.
 */
interface CamCaps {
    val id: String
    val isFront: Boolean
    val isLegacy: Boolean
    val manualSensor: Boolean
    val rawCapable: Boolean
    val highSpeedCapable: Boolean
    val tenBit: Boolean
    val megapixels: Float
    val fpsRanges: Array<Range<Int>>
    val eisModes: IntArray
    val oisModes: IntArray
    val sceneModes: IntArray
    val faceModes: IntArray

    /** DynamicRangeProfiles constants the camera lists (Android 13+), empty before. */
    val dynamicRanges: Set<Long>

    /** Output sizes of the ordinary stream map, largest first. */
    fun sizes(format: Int): List<Size>

    /** Sizes only the full-sensor read-out gives (SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION), largest first. */
    fun maxResSizes(format: Int): List<Size>
    fun previewSizes(): List<Size>

    /** Sizes a video encoder can be fed with, largest first. */
    fun recorderSizes(): List<Size>

    /** Shortest frame time of a recorder stream of this size in ns; 0 when the camera does not say. */
    fun recorderFrameNs(size: Size): Long
    fun highSpeedSizes(): List<Size>
    fun highSpeedRanges(size: Size): List<Range<Int>>

    /** Vendor extensions (CameraExtensionCharacteristics.EXTENSION_*), Android 12+. */
    fun extensions(): Set<Int>

    /** Sizes of an extension's still output in [format], largest first; format 0 asks for its viewfinder sizes. */
    fun extensionSizes(extension: Int, format: Int): List<Size>

    /** The sensor's pixel array as the camera reports it (the binned one on many quad sensors). */
    val pixelArray: Size? get() = null

    /** The longest exposure an app may ask for, 0 when the camera does not say. */
    val maxExposureNs: Long get() = 0L

    /** Names of the keys the camera lists, maker's ones included: [kind] is "request", "session" or "characteristics". */
    fun keyNames(kind: String): Set<String> = emptySet()

    /** An int[] characteristic by name (makers keep tables there), null when it is not there. */
    fun ints(key: String): IntArray? = null

    /** What the feature hunt proved on this phone for this camera. */
    val wins: List<Win> get() = emptyList()
}

/** Which video encoders the phone has in hardware. */
interface Encoders {
    fun hevc(size: Size, fps: Int): Boolean

    /** HEVC Main10, which 10-bit HDR video needs. */
    fun hevc10(size: Size, fps: Int): Boolean

    /** An encoder for this HDR format ([Hdr]): HEVC with the profile it needs, or the Dolby Vision encoder. */
    fun hdr(format: Long, size: Size, fps: Int): Boolean = format == Hdr.HLG && hevc10(size, fps)

    /** The highest bitrate the encoder takes; 0 when unknown. */
    fun maxBitrate(hevc: Boolean): Int
}

/** What the planner needs besides the camera: the user's settings and what the rest of the app can do. */
interface PlanCtx {
    /**
     * A frame rate the camera does not list, chosen by hand on this phone before: 1 it arrived, -1 it did not,
     * 0 nobody has tried.
     */
    fun rateTrial(c: CamCaps, size: Size, fps: Int): Int = 0

    /**
     * The maker's way to rates the camera does not list, where this camera lists the keys it needs: a trial goes
     * that way first. Null when there is none, or when it has not helped at this size and rate.
     */
    fun rateRecipe(c: CamCaps, size: Size, fps: Int): red.elevated.ossfocus.profile.Recipe? = null

    /** The largest frame a panorama is made of: larger ones where the frames are kept and put together at the end. */
    val panoFrame: Size get() = Size(1600, 1200)

    val prefs: PrefSource
    val profile: DeviceProfile?
    val mode: Mode

    /** Build.VERSION.SDK_INT. */
    val sdk: Int

    /** Compatibility mode: only what every phone does (binned photos, 1080p at 30 fps in H.264, no HDR formats). */
    val safe: Boolean

    /** Slow motion: the recording session is wanted, not the plain viewfinder. */
    val hsRecord: Boolean

    /** Something reads the small analysis stream (histogram, peaking, QR codes, document outline). */
    val analysisActive: Boolean

    /** The native merge code is loaded. */
    val nativeProc: Boolean

    /** Photos are kept as PNG: the picture before anything is compressed, saved by the app. */
    val lossless: Boolean get() = prefs[red.elevated.ossfocus.settings.P.photoFormat] == "png"
    val encoders: Encoders

    /** Night uses the vendor's extension at the current zoom, not the app's own stack. */
    fun nightExtension(c: CamCaps): Boolean

    /** Photo may go through the maker's [extension] now: the zoom is one it reaches and no lens is held or picked. */
    /** The phone has a rotation sensor good enough to place a panorama's frames by. */
    val panoSensor: Boolean get() = false

    fun extensionHere(c: CamCaps, extension: Int): Boolean = true

    /** The maker's [extension] reaches every lens of the camera: staying in it costs no zoom step. */
    fun extensionEverywhere(c: CamCaps, extension: Int): Boolean = false
}
