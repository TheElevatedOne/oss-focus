package red.elevated.ossfocus.camera

import red.elevated.ossfocus.profile.Recipe
import android.graphics.Bitmap
import android.net.Uri
import android.util.Size

enum class Mode(val label: String, val video: Boolean = false, val scope: String) {
    PRO("Pro", scope = "pro"),
    NIGHT("Night", scope = "night"),
    PORTRAIT("Portrait", scope = "portrait"),
    PHOTO("Photo", scope = "photo"),
    VIDEO("Video", true, "video"),
    HIRES("Hi-Res", scope = "hires"),
    SLOWMO("Slow-mo", true, "slowmo"),
    TIMELAPSE("Time-lapse", true, "timelapse"),
    LONGEXP("Long exposure", scope = "longexp"),
    STREET("Street", scope = "street"),
    PANORAMA("Panorama", scope = "panorama"),
    DOCUMENT("Documents", scope = "document"),
    MOON("Moon", scope = "moon"),
    DUAL("Dual view", true, "dual"),
}

/**
 * The panorama stitched so far, for the band in the viewfinder.
 * [grow]: the side of the upright view the picture grows towards (0 top, 1 right, 2 bottom, 3 left);
 * [fill]: how much of the longest possible sweep is used; [ratio]: that longest sweep over the picture's other side.
 */
/** The kinds of panorama. All but the sweep need the phone's rotation sensor. */
enum class PanoType(val id: String, val label: String, val short: String) {
    SWEEP("sweep", "Panorama", "Sweep"),
    SPHERE("sphere", "Photo Sphere", "Sphere"),
    WIDE("wide", "Wide angle", "Wide"),
    FISHEYE("fisheye", "Fisheye", "Fisheye");

    companion object {
        fun of(id: String): PanoType = entries.firstOrNull { it.id == id } ?: SWEEP
    }
}

/** A place to point the camera at, in the upright viewfinder (0..1 from its left and top; outside it when not in view). */
class PanoDot(val x: Float, val y: Float, val inView: Boolean, val next: Boolean)

/**
 * A frame of a panorama as it hangs in space: its small picture, and where its four corners fall in the upright
 * viewfinder now (x, y pairs, 0..1 across what the camera sees; the picture's own corners in the order top left,
 * top right, bottom right, bottom left).
 */
class PanoShot(val picture: android.graphics.Bitmap, val corners: FloatArray)

/** What the panorama overlay shows while one is being taken. */
class PanoGuide(
    val type: PanoType,
    val running: Boolean,
    /** Sweeps: the side of the viewfinder the strip grows towards (0 up, 1 right, 2 down, 3 left), -1 until the phone has been turned. */
    val grow: Int = -1,
    val fill: Float = 0f,
    val ratio: Float = 4f,
    /** Sweeps: how far the camera has strayed from its line, 0..1 of what the strip allows (negative: the other way), towards [driftSide]. */
    val drift: Float = 0f,
    val driftSide: Int = 0,
    val fast: Boolean = false,
    /** The other kinds: where to point next, and how large the ring in the middle is (a share of the viewfinder's width). */
    val dots: List<PanoDot> = emptyList(),
    val ring: Float = 0.06f,
    /** 0..1: how long the phone has rested on a dot of the time it takes. */
    val hold: Float = 0f,
    val done: Int = 0,
    val total: Int = 0,
    /** What has been put together so far, small. */
    val strip: android.graphics.Bitmap? = null,
    /** The frames taken so far that are in front of the camera now (the kinds taken frame by frame). */
    val shots: List<PanoShot> = emptyList(),
    val note: String? = null,
)

/** What the session was built with; one entry of the fallback chain. */
class Plan(
    val label: String,
    val preview: Size,
    val stillFormat: Int = 0,
    val stillSize: Size? = null,
    val stillMaxRes: Boolean = false,
    val rawSize: Size? = null,
    val rawMaxRes: Boolean = false,
    /** Full size YUV for the app's own multi-frame processing (HDR bracket, night stack). */
    val stackSize: Size? = null,
    val analysis: Size? = null,
    val video: VideoSpec? = null,
    val highSpeed: Boolean = false,
    /** High speed only: keep the frame rate fixed in the idle viewfinder too (some HALs need that). */
    val hsFixed: Boolean = false,
    val extension: Int = -1,
    /** A maker's way found by the feature hunt: its session type and tags go with this layout. */
    val recipe: Recipe? = null,
    /**
     * Video through the app's own drawing (horizon lock, auto framing): the camera streams [preview] into it, and
     * it shows and records a cut of that at the size of [video]. No stream of the camera's goes to the encoder.
     */
    val framed: Boolean = false,
    /** Its frame rate is one the camera does not list and nobody has seen arrive on this phone yet: watched, and left if it does not. */
    val trial: Boolean = false,
) {
    /** What tells this layout from another one of the same name: its sizes, format and rate. */
    fun signature(): String = buildString {
        stillSize?.let { append('s').append(it.width).append('x').append(it.height).append('f').append(stillFormat) }
        if (stillMaxRes) append('m')
        if (framed) append('g').append(preview.width).append('x').append(preview.height)
        recipe?.let { append('q').append(it.id) }
        rawSize?.let { append('r').append(it.width).append('x').append(it.height) }
        stackSize?.let { append('y').append(it.width).append('x').append(it.height) }
        video?.let { v ->
            append('v').append(v.size.width).append('x').append(v.size.height).append('@').append(v.fps)
            v.captureFps?.let { append('c').append(it.toInt()) }
            if (v.hevc) append('h')
            if (v.hdr == Hdr.HLG) append('g') else if (v.hdr != 0L) append('g').append(v.hdr)
        }
        if (analysis != null) append('a')
        if (extension >= 0) append('e').append(extension)
    }

    override fun toString(): String =
        "$label[preview=$preview still=$stillSize fmt=$stillFormat maxRes=$stillMaxRes raw=$rawSize stack=$stackSize " +
            "analysis=$analysis video=${video?.describe()} hs=$highSpeed${if (hsFixed) " fixed" else ""} ext=$extension]"
}

class VideoSpec(
    val size: Size,
    val fps: Int,
    /** Frames captured per second when it differs from the playback rate (time-lapse, slow motion). */
    val captureFps: Double? = null,
    val hevc: Boolean = false,
    val bitrate: Int,
    val audio: Boolean = true,
    /** The 10-bit HDR format ([Hdr]); 0 = standard range. */
    val hdr: Long = 0L,
) {
    val hlg: Boolean get() = hdr == Hdr.HLG
    val tenBit: Boolean get() = hdr != 0L

    fun describe() = "${size.width}x${size.height}@$fps cap=$captureFps hevc=$hevc ${bitrate / 1_000_000}Mbps audio=$audio hdr=${Hdr.name(hdr).ifEmpty { "-" }}"
}

/** The 10-bit HDR video formats, by their values in DynamicRangeProfiles. */
object Hdr {
    const val HLG = 2L
    const val HDR10 = 4L
    const val HDR10_PLUS = 8L

    /** Dolby Vision in 10 bits: the maker's tuning, the reference one, then each as made for a fast viewfinder. */
    private val DOLBY = longArrayOf(64L, 16L, 128L, 32L)

    fun isDolby(p: Long) = p in DOLBY

    /** The Dolby Vision profile to record with among those a camera lists; null when it lists none. */
    fun dolby(listed: Set<Long>): Long? = DOLBY.firstOrNull { it in listed }

    /** The value of the setting that stands for a profile. */
    fun key(p: Long) = when {
        p == HLG -> "hlg"
        p == HDR10 -> "hdr10"
        p == HDR10_PLUS -> "hdr10plus"
        isDolby(p) -> "dolby"
        else -> ""
    }

    fun name(p: Long) = when {
        p == HLG -> "HLG"
        p == HDR10 -> "HDR10"
        p == HDR10_PLUS -> "HDR10+"
        isDolby(p) -> "Dolby Vision"
        else -> ""
    }
}

/** Manual settings of the Pro mode. Null means automatic. */
data class ProValues(
    val iso: Int? = null,
    val shutterNs: Long? = null,
    /** Focus distance in diopters (0 = infinity). */
    val focus: Float? = null,
    val kelvin: Int? = null,
    /** CONTROL_AWB_MODE_* preset used while [kelvin] is null. */
    val awbMode: Int = 1,
)

data class FocusMark(val x: Float, val y: Float, val state: Int, val id: Int, /** The mark goes with what was tapped. */ val follows: Boolean = false) {
    companion object {
        const val SCANNING = 0
        const val OK = 1
        const val FAILED = 2
        const val LOCKED = 3
    }
}

enum class Switching { NONE, LENS, MODE }

data class CamState(
    val ready: Boolean = false,
    val error: String? = null,
    val switching: Switching = Switching.MODE,
    val mode: Mode = Mode.PHOTO,
    val modes: List<Mode> = listOf(Mode.PHOTO, Mode.VIDEO),
    /** The first [stripCount] entries of [modes] sit in the mode bar, the rest behind "More". */
    val stripCount: Int = 2,
    /** Video sizes ("WxH") and frame rates the current camera records at, for the quick chips. */
    val videoSizes: List<String> = emptyList(),
    val videoSize: String = "",
    /** The zoom up to which the camera in use makes the picture itself; past it the app enlarges what it gets. 0: never. */
    val deviceTop: Float = 0f,
    /** Slow motion while it records: the frames a second that really arrive; 0 before that is known. */
    val slowFps: Float = 0f,
    val videoRates: List<Int> = emptyList(),
    /** Those of [videoRates] the camera does not list and this phone has not shown yet: picking one is a trial. */
    val videoTrials: List<Int> = emptyList(),
    val videoRate: Int = 30,
    /** Slow motion choices as "WxH@fps". */
    val slowOptions: List<String> = emptyList(),
    val slowCurrent: String = "",
    /** A timed burst (interval shooting) is running. */
    val interval: Boolean = false,
    /** A long exposure is collecting frames since [longStart] (elapsedRealtime). */
    val longRunning: Boolean = false,
    val longStart: Long = 0,
    val longFrames: Int = 0,
    /** How long the running long exposure takes in all, ms; 0 when it runs until it is stopped. */
    val longTotal: Long = 0,
    /** Stars: Night can collect light for minutes on this camera, and whether that is switched on. */
    val astroAvailable: Boolean = false,
    val astro: Boolean = false,
    /** Night came on by itself because Photo found the scene dark. */
    val nightAuto: Boolean = false,
    /** The quick sliders beside brightness: steps either way, and whether this camera can do them. */
    val shadows: Int = 0,
    val warmth: Int = 0,
    val tuneShadows: Boolean = false,
    val tuneWarmth: Boolean = false,
    /** The sound shutter is listening for a clap. */
    val listening: Boolean = false,
    /** Panorama: the phone is turning faster than the frames can follow. */
    val panoFast: Boolean = false,
    /** The kinds of panorama this phone can take, and the one chosen. */
    val panoTypes: List<PanoType> = listOf(PanoType.SWEEP),
    val panoType: PanoType = PanoType.SWEEP,
    /** Video with the Pro controls (manual exposure, focus and white balance while filming). */
    val proVideo: Boolean = false,
    val snapFocus: Boolean = false,
    val front: Boolean = false,
    val canFlip: Boolean = false,
    val camId: String = "",
    val zoom: Float = 1f,
    val zoomMin: Float = 1f,
    val zoomMax: Float = 1f,
    val stops: List<LensStop> = emptyList(),
    val zoomLocked: Boolean = false,
    val previewSize: Size = Size(1440, 1080),
    val sensorOrientation: Int = 90,
    val hasFlash: Boolean = false,
    val rawAvailable: Boolean = false,
    val hdrAvailable: Boolean = false,
    /** HDR the camera does itself (the automatic setting) and the app's own exposure bracket. */
    val hdrOwn: Boolean = false,
    val hdrBracket: Boolean = false,
    val heicAvailable: Boolean = false,
    /** The camera makes Ultra HDR photos in this mode. */
    val ultraHdrAvailable: Boolean = false,
    /** Photo sizes ("WxH", largest first) worth a quick choice, and the one in use. */
    val photoSizes: List<String> = emptyList(),
    val photoSize: String = "",
    /** Photos of the running session are in Display P3, the wider colours of today's screens. */
    val wideColor: Boolean = false,
    /** The torch has steps of brightness; the camera can brighten dark scenes itself; Pro video can record a flat picture. */
    val torchSteps: Boolean = false,
    val lowLightAvailable: Boolean = false,
    val flatAvailable: Boolean = false,
    /** Makers' effects this camera has keys for in this mode: the place among the controls -> what it is called. */
    val effects: Map<String, String> = emptyMap(),
    /** Sound is being recorded with the video. */
    val recordAudio: Boolean = false,
    /** Photo: the ways of processing there are (setting to name); empty when the phone has only the app's own. */
    val engines: List<Pair<String, String>> = emptyList(),
    /** The maker's extension the running session goes through; -1 = none. */
    val vendor: Int = -1,
    /** That extension takes a strength: what it is called, and the setting's value (-1 = the phone's own). Null = no such control. */
    val strengthName: String? = null,
    val strength: Int = -1,
    /** How far the maker's processing of the last photo is, 0..100; -1 = it does not say. */
    val progress: Int = -1,
    /** 10-bit HDR video can be recorded at the current size; in which formats (setting to name), and the one in use. */
    val videoHdrAvailable: Boolean = false,
    val videoHdrFormats: List<Pair<String, String>> = emptyList(),
    val videoHdrFormat: String = "",
    val aspects: List<String> = listOf("4:3"),
    /** The entry of [aspects] in use, and the name of the sensor's own shape ("3:2") for the entry "full". */
    val aspect: String = "4:3",
    val aspectFull: String = "Full",
    /** The camera can steady video. */
    val stabAvailable: Boolean = false,
    val ev: Int = 0,
    val evMin: Int = 0,
    val evMax: Int = 0,
    val evStep: Float = 0f,
    val isoMin: Int = 0,
    val isoMax: Int = 0,
    val shutterMin: Long = 0,
    val shutterMax: Long = 0,
    val minFocus: Float = 0f,
    val manualWb: Boolean = false,
    val awbModes: List<Int> = emptyList(),
    val pro: ProValues = ProValues(),
    val recording: Boolean = false,
    val paused: Boolean = false,
    val recordStart: Long = 0,
    val capturing: Int = 0,
    val processing: Int = 0,
    val burst: Int = 0,
    val countdown: Int = 0,
    val thumb: Bitmap? = null,
    val lastUri: Uri? = null,
    val lastIsVideo: Boolean = false,
    val aeLocked: Boolean = false,
    val focus: FocusMark? = null,
    val macroAvailable: Boolean = false,
    val macro: Boolean = false,
    /** Zoom of the lens button that is held (the camera stays on that lens), or null. */
    val lensLock: Float? = null,
    /** Cameras the zoom range does not reach, as id to description; [picked] is the one in use, or empty. */
    val cameras: List<Pair<String, String>> = emptyList(),
    val picked: String = "",
    /** Lenses of their own in the zoom range: what "All lenses" takes a photo with. */
    val lensCount: Int = 0,
    val sweeping: Boolean = false,
    /** Dual view: what the second picture can be (key to name), which it is, and the layout ("pip", "split"). */
    val dualSources: List<Pair<String, String>> = emptyList(),
    val dualSource: String = "",
    val dualLayout: String = "pip",
    val infoLine: String = "",
    val engine: String = "",
) {
    /**
     * The mode the screen shows as chosen. Night that came on by itself in the dark is Photo with something added,
     * not another mode: the mode bar and the top bar stay as they were.
     */
    val tab: Mode get() = if (nightAuto && mode == Mode.NIGHT) Mode.PHOTO else mode

    /** What the app enlarges the camera's picture by at this zoom; 1 inside the camera's own range. */
    val enlarge: Float get() = ZoomReach.enlarge(zoom, deviceTop)
}

/** Per-frame numbers for the Pro panel and the debug overlay. */
data class Live(
    val iso: Int = 0,
    val exposureNs: Long = 0,
    val focusDiopters: Float = 0f,
    val aperture: Float = 0f,
    val physicalId: String? = null,
    val afState: Int = 0,
    val aeState: Int = 0,
    val awbState: Int = 0,
    val fps: Float = 0f,
    val frameDurationNs: Long = 0,
    val flashNeeded: Boolean = false,
    /** The faces the camera sees, in the upright viewfinder (0..1). */
    val faces: List<FaceBox> = emptyList(),
    /** The camera is brightening a dark scene by itself (low light boost). */
    val boosting: Boolean = false,
)

/** A face in the upright viewfinder, 0..1 both ways; the eyes where the camera tells them. */
data class FaceBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val eyes: List<Pair<Float, Float>> = emptyList())

sealed class CamEvent {
    data class Toast(val text: String) : CamEvent()
    object Shutter : CamEvent()

    /** One frame of a panorama has been taken: a tick, not the whole shutter. */
    object Tick : CamEvent()
    data class Qr(val text: String) : CamEvent()
    data class ScreenFlash(val on: Boolean) : CamEvent()
    data class IntentResult(val uri: Uri?, val ok: Boolean) : CamEvent()
}
