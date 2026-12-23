package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import android.util.SizeF
import red.elevated.ossfocus.profile.Win
import kotlin.math.sqrt

/** Parsed, null-safe view of one camera's characteristics. Built once and cached by [CameraCatalog]. */
class CamInfo(
    override val id: String, val chars: CameraCharacteristics, val hidden: Boolean, private val manager: CameraManager? = null,
) : CamCaps {
    val facing: Int = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraMetadata.LENS_FACING_BACK
    override val isFront get() = facing == CameraMetadata.LENS_FACING_FRONT
    val level: Int = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    override val isLegacy get() = level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    val caps: Set<Int> = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()

    fun has(cap: Int) = cap in caps

    val backwardCompatible = caps.isEmpty() || has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
    override val manualSensor = has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val manualPost = has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
    override val rawCapable = has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    override val highSpeedCapable = has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)
    val isLogical = Build.VERSION.SDK_INT >= 28 &&
        has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
    val physicalIds: Set<String> =
        if (Build.VERSION.SDK_INT >= 28) runCatching { chars.physicalCameraIds }.getOrDefault(emptySet()) else emptySet()
    val ultraHighRes = Build.VERSION.SDK_INT >= 31 &&
        has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)
    override val tenBit = Build.VERSION.SDK_INT >= 33 &&
        has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)
    val isMono = (Build.VERSION.SDK_INT >= 28 && has(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME)) ||
        (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0) >= 5

    val orientation: Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
    override val pixelArray: Size = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        ?: Size(activeArray.width(), activeArray.height())
    val sensorSize: SizeF? = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val focalLengths: FloatArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: FloatArray(0)
    val apertures: FloatArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: FloatArray(0)
    val focal: Float = focalLengths.firstOrNull() ?: 0f

    /** 35 mm equivalent focal length, 0 when the HAL does not report enough to compute it. */
    val eqFocal: Float = run {
        val s = sensorSize ?: return@run 0f
        val diag = sqrt(s.width * s.width + s.height * s.height)
        if (diag <= 0f || focal <= 0f) 0f else focal * 43.267f / diag
    }
    override val megapixels: Float = pixelArray.width.toLong() * pixelArray.height / 1_000_000f

    @Volatile override var wins: List<Win> = emptyList()

    private val names = HashMap<String, Set<String>>()

    override fun keyNames(kind: String): Set<String> = synchronized(names) {
        names.getOrPut(kind) {
            runCatching {
                when (kind) {
                    "request" -> chars.availableCaptureRequestKeys.map { it.name }
                    "session" -> if (Build.VERSION.SDK_INT >= 28) chars.availableSessionKeys?.map { it.name }.orEmpty() else emptyList()
                    "characteristics" -> chars.keys.map { it.name }
                    else -> emptyList()
                }.toSet()
            }.getOrDefault(emptySet())
        }
    }

    override fun ints(key: String): IntArray? =
        if (Build.VERSION.SDK_INT < 29 || key !in keyNames("characteristics")) null
        else runCatching { chars.get(CameraCharacteristics.Key(key, IntArray::class.java)) }.getOrNull()

    val minFocusDistance: Float = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val afModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
    val hasAf = afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF && it != CameraMetadata.CONTROL_AF_MODE_EDOF }
    val manualFocus = minFocusDistance > 0f && afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF) &&
        (manualSensor || level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL || level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3)
    val aeModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: IntArray(0)

    /** The stream formats the camera puts out in Display P3 at standard range (Android 14); empty = no wide colour. */
    val p3Formats: Set<Int> by lazy {
        if (Build.VERSION.SDK_INT < 34) return@lazy emptySet()
        runCatching {
            val p = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES) ?: return@runCatching emptySet<Int>()
            val p3 = android.graphics.ColorSpace.Named.DISPLAY_P3
            p.getSupportedImageFormatsForColorSpace(p3)
                .filter { f -> p.getSupportedDynamicRangeProfiles(p3, f).contains(android.hardware.camera2.params.DynamicRangeProfiles.STANDARD) }.toSet()
        }.getOrDefault(emptySet())
    }

    /** Steps of brightness the torch has (Android 15); 1 = only on and off. */
    val torchMax: Int = if (Build.VERSION.SDK_INT >= 35) chars.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL) ?: 1 else 1

    /** The camera can brighten a dark viewfinder and video by itself (Android 15). */
    val lowLightBoost: Boolean = Build.VERSION.SDK_INT >= 35 && aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY)

    /** Points a tone curve of the app's own may have; 0 = the camera takes none. */
    val curvePoints: Int =
        if (chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true) {
            chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        } else {
            0
        }
    val awbModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
    val maxAfRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    val hasFlash: Boolean = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
    /** Frames are stamped on the clock the motion sensors use, so the two can be matched to the millisecond. */
    val realtimeStamps: Boolean =
        chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    val aeLock: Boolean = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false
    val awbLock: Boolean = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false

    val hasZoomRatio: Boolean
    val zoomMin: Float
    val zoomMax: Float

    init {
        val r: Range<Float>? =
            if (Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
        if (r != null && r.upper > 0f) {
            hasZoomRatio = true
            zoomMin = r.lower
            zoomMax = r.upper
        } else {
            hasZoomRatio = false
            zoomMin = 1f
            zoomMax = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtLeast(1f)
        }
    }

    val isoRange: Range<Int>? = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val maxAnalogIso: Int = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: (isoRange?.upper ?: 800)
    val exposureRange: Range<Long>? = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    override val maxExposureNs: Long get() = exposureRange?.upper ?: 0L
    val evRange: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    override val fpsRanges: Array<Range<Int>> = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
    override val oisModes: IntArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
    override val eisModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
    val nrModes: IntArray = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
    val edgeModes: IntArray = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
    val antibandingModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)

    val map: StreamConfigurationMap? = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    val maxResMap: StreamConfigurationMap? =
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching { chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) }.getOrNull()
        } else {
            null
        }

    /** Output sizes of the default-mode stream map, including the slow "high resolution" ones. */
    override fun sizes(format: Int): List<Size> {
        val m = map ?: return emptyList()
        if (!runCatching { m.isOutputSupportedFor(format) }.getOrDefault(false)) return emptyList()
        val out = LinkedHashSet<Size>()
        runCatching { m.getOutputSizes(format) }.getOrNull()?.let { out += it }
        runCatching { m.getHighResolutionOutputSizes(format) }.getOrNull()?.let { out += it }
        return out.sortedByDescending { it.width.toLong() * it.height }
    }

    /** Sizes only reachable in SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION (API 31+). */
    override fun maxResSizes(format: Int): List<Size> {
        val m = maxResMap ?: return emptyList()
        if (!runCatching { m.isOutputSupportedFor(format) }.getOrDefault(false)) return emptyList()
        val out = LinkedHashSet<Size>()
        runCatching { m.getOutputSizes(format) }.getOrNull()?.let { out += it }
        runCatching { m.getHighResolutionOutputSizes(format) }.getOrNull()?.let { out += it }
        return out.sortedByDescending { it.width.toLong() * it.height }
    }

    override fun previewSizes(): List<Size> {
        val m = map ?: return emptyList()
        return runCatching { m.getOutputSizes(android.graphics.SurfaceTexture::class.java) }.getOrNull()
            ?.sortedByDescending { it.width.toLong() * it.height }.orEmpty()
    }

    val heic: Boolean get() = Build.VERSION.SDK_INT >= 29 && sizes(ImageFormat.HEIC).isNotEmpty()

    override val sceneModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
    override val faceModes: IntArray = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: IntArray(0)
    override val dynamicRanges: Set<Long> =
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles }.getOrNull().orEmpty()
        } else {
            emptySet()
        }

    override fun recorderSizes(): List<Size> {
        val m = map ?: return emptyList()
        return runCatching { m.getOutputSizes(MediaRecorder::class.java) }.getOrNull()
            ?.filter { it.width >= 640 }?.sortedByDescending { it.width.toLong() * it.height }.orEmpty()
    }

    override fun recorderFrameNs(size: Size): Long =
        runCatching { map?.getOutputMinFrameDuration(MediaRecorder::class.java, size) }.getOrNull() ?: 0L

    override fun highSpeedSizes(): List<Size> = runCatching { map?.highSpeedVideoSizes }.getOrNull()?.toList().orEmpty()

    override fun highSpeedRanges(size: Size): List<Range<Int>> =
        runCatching { map?.getHighSpeedVideoFpsRangesFor(size) }.getOrNull()?.toList().orEmpty()

    private val extChars: CameraExtensionCharacteristics? by lazy {
        if (Build.VERSION.SDK_INT >= 31) runCatching { manager?.getCameraExtensionCharacteristics(id) }.getOrNull() else null
    }
    private val extList: Set<Int> by lazy {
        if (Build.VERSION.SDK_INT >= 31) runCatching { extChars?.supportedExtensions?.toSet() }.getOrNull().orEmpty() else emptySet()
    }

    override fun extensions(): Set<Int> = extList

    /**
     * Asked once and kept: on some phones this call goes into the maker's extension service and takes seconds
     * (2 to 4.6 s each on a Xiaomi 15T Pro), and the planner asks it on every zoom step.
     */
    private val extSizes = HashMap<Long, List<Size>>()

    override fun extensionSizes(extension: Int, format: Int): List<Size> {
        if (Build.VERSION.SDK_INT < 31) return emptyList()
        val key = (extension.toLong() shl 32) or (format.toLong() and 0xffffffffL)
        synchronized(extSizes) {
            extSizes[key]?.let { return it }
            val e = extChars
            val t0 = android.os.SystemClock.elapsedRealtime()
            val list = if (e == null) emptyList() else runCatching {
                if (format == 0) e.getExtensionSupportedSizes(extension, SurfaceTexture::class.java) else e.getExtensionSupportedSizes(extension, format)
            }.getOrNull()?.sortedByDescending { it.width.toLong() * it.height }.orEmpty()
            val ms = android.os.SystemClock.elapsedRealtime() - t0
            if (ms > 200) red.elevated.ossfocus.log.FLog.d("caminfo", "Camera $id: sizes of extension $extension in format $format took $ms ms to ask (kept from now on)")
            extSizes[key] = list
            return list
        }
    }

    /** Everything the planner asks about the maker's extensions, asked ahead of time and away from the camera thread. */
    fun warmExtensions() {
        for (e in extensions()) {
            extensionSizes(e, android.graphics.ImageFormat.JPEG)
            extensionSizes(e, 0)
        }
    }

    fun describe(): String =
        "cam $id ${if (isFront) "front" else if (facing == CameraMetadata.LENS_FACING_BACK) "back" else "ext"}" +
            " lvl=$level ${"%.1f".format(megapixels)}MP f=${"%.2f".format(focal)}mm eq=${"%.0f".format(eqFocal)}mm" +
            " zoom=$zoomMin..$zoomMax logical=$isLogical phys=$physicalIds raw=$rawCapable manual=$manualSensor" +
            (if (hidden) " HIDDEN" else "")
}

fun Size.area(): Long = width.toLong() * height
fun Size.ratio(): Float = width.toFloat() / height
