package red.elevated.ossfocus.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import red.elevated.ossfocus.log.FLog

sealed class Pref<T>(val key: String, val def: T)

/** Reading settings, which is all the planner needs; the tests answer from a map. */
interface PrefSource {
    operator fun <T> get(p: Pref<T>): T
}
class BoolPref(key: String, def: Boolean) : Pref<Boolean>(key, def)
class IntPref(key: String, def: Int) : Pref<Int>(key, def)
class FloatPref(key: String, def: Float) : Pref<Float>(key, def)
class StrPref(key: String, def: String) : Pref<String>(key, def)

/** Every persistent setting of the app. */
object P {
    // General
    val compatMode = BoolPref("compat_mode", false)
    val grid = StrPref("grid", "off") // off, thirds, golden, square, diagonal
    val level = BoolPref("level", false)
    val shutterSound = BoolPref("shutter_sound", true)

    /** Which shutter sound: system (the phone's own) or one the app makes itself (soft, click, tone). */
    val shutterTone = StrPref("shutter_tone", "system")

    /** A clap or a loud word takes the photo. */
    val soundShutter = BoolPref("sound_shutter", false)

    /** Focus and exposure go with the thing that was tapped as it moves. */
    val trackFocus = BoolPref("track_focus", true)
    val waveform = BoolPref("waveform", false)

    /** A second shutter button that can be put anywhere; its place in thousandths of the screen. */
    val floatShutter = BoolPref("float_shutter", false)
    val floatX = IntPref("float_x", 840)
    val floatY = IntPref("float_y", 520)

    /** Opened with the top of the phone covered (a pocket): the screen takes no touches until it is uncovered. */
    val pocketMode = BoolPref("pocket_mode", true)
    val haptics = BoolPref("haptics", true)
    val location = BoolPref("location", false)
    val volumeKeys = StrPref("volume_keys", "shutter") // shutter, zoom, ev, none
    /** What a swipe along the lens buttons brings up: "slider" (fixed bar, the finger moves its head) or "dial" (a wheel turning under a fixed head). */
    val zoomSlide = StrPref("zoom_slide", "slider")
    val maxBrightness = BoolPref("max_brightness", false)
    val keepMode = BoolPref("keep_mode", true)
    val lastMode = StrPref("last_mode", "PHOTO")
    val lastFacingFront = BoolPref("last_facing_front", false)
    val mirrorFront = BoolPref("mirror_front", true)
    val timer = IntPref("timer", 0)
    val touchShutter = BoolPref("touch_shutter", false)
    val folder = StrPref("folder", "OSSFocus")
    val longPress = StrPref("long_press", "burst") // burst, video, none
    val focusHold = IntPref("focus_hold_s", 4)

    // Photo
    /** 4:3, 16:9, 1:1, or full: the sensor's own shape, which is where the most pixels are. */
    val aspect = StrPref("aspect", "full")
    val photoFormat = StrPref("photo_format", "jpeg") // jpeg, heic, png (lossless, written by the app)
    val jpegQuality = IntPref("jpeg_quality", 95)
    val flash = StrPref("flash", "off") // off, auto, on, torch
    /** Until test build 9: HDR on or off. Read once to fill [hdrMode]. */
    val hdr = BoolPref("hdr", false)

    /** auto = the phone's own HDR where its camera has one; on = the app's exposure bracket; off. */
    val hdrMode = StrPref("hdr_mode", "auto")

    /** Photos as Ultra HDR JPEG (a normal JPEG with a gain map) where the camera offers it. */
    val ultraHdr = BoolPref("ultra_hdr", true)
    val wideColor = BoolPref("wide_color", true)

    /** The phone maker's own processing through the camera extensions (night, bokeh, HDR, auto). */
    val vendorProcessing = BoolPref("vendor_processing", true)

    /** Photo: auto (the maker's where it costs nothing), app, phone (automatic), phone-hdr, phone-retouch. */
    val photoEngine = StrPref("photo_engine", "auto")

    /** How strong the maker's background blur and face retouch are, 0..100; -1 = as the phone has it. */
    val bokehStrength = IntPref("bokeh_strength", -1)
    val retouchStrength = IntPref("retouch_strength", -1)

    /** What "automatic" favours when both cannot be had: pixels (the full sensor) or processing (the binned size). */
    val photoPriority = StrPref("photo_priority", "pixels")
    val hdrStops = IntPref("hdr_stops", 2)
    val zsl = BoolPref("zsl", true)
    val noiseReduction = StrPref("noise_reduction", "auto") // auto, off, fast, hq, minimal
    val edge = StrPref("edge", "auto") // auto, off, fast, hq
    val antibanding = StrPref("antibanding", "auto") // auto, 50, 60, off
    val focusBeforeCapture = BoolPref("focus_before_capture", false)
    val burstLimit = IntPref("burst_limit", 30)
    val nightEngine = StrPref("night_engine", "auto") // auto, vendor, stack
    val nightFrames = IntPref("night_frames", 8)

    /** In the dark Photo goes over to Night: auto (by itself, and back), offer (one tap), off. */
    val motionPhoto = BoolPref("motion_photo", false)
    val tiltShift = StrPref("tilt_shift", "off")
    val tiltWidth = IntPref("tilt_width", 16)
    val tiltAngle = IntPref("tilt_angle", 0)
    val horizonLock = StrPref("horizon_lock", "off")
    val autoFrame = BoolPref("auto_frame", false)
    val bestOf = BoolPref("best_of_three", false)
    val autoNight = StrPref("auto_night", "auto")

    /** Night → Stars: minutes of long exposures laid on each other, and for how long. */
    val astro = BoolPref("astro", false)
    val astroSeconds = IntPref("astro_seconds", 60)
    val qrScan = BoolPref("qr_scan", false)
    val screenFlash = BoolPref("screen_flash", true)

    // RAW
    val raw = StrPref("raw", "off") // off, both, only
    val dngWriter = StrPref("dng_writer", "auto") // auto, system, own
    val rawZoom = StrPref("raw_zoom", "full") // full, tag, crop
    val rawStack = IntPref("raw_stack", 0) // 0 = single frame

    // Assist overlays
    val histogram = BoolPref("histogram", false)
    val faces = BoolPref("faces", true)
    val peaking = BoolPref("peaking", false)
    val zebra = BoolPref("zebra", false)

    // Video
    val videoFps = IntPref("video_fps", 0) // 0 = the highest the size allows
    val videoCodec = StrPref("video_codec", "auto") // auto (HEVC where the phone encodes it in hardware), h264, hevc
    val videoBitrate = StrPref("video_bitrate", "max") // low, auto (standard), high, max
    val videoStab = StrPref("video_stab", "auto") // auto (the best the camera has), off, on, preview
    val videoHdr = BoolPref("video_hdr", true)

    /** The shape "automatic" picks the largest video size of: 16:9, or 4:3 (the whole sensor). */
    val videoAspect = StrPref("video_aspect", "16:9")

    /** What "automatic" favours for video: size (the largest picture, then its top rate) or rate. */
    val videoPriority = StrPref("video_priority", "size")

    // Limits: caps on what "automatic" may pick. 0 = no limit.
    val limitPhotoMp = IntPref("limit_photo_mp", 0)

    /** The most pixels a panorama may have for a full turn (a whole sphere's width). */
    val limitPano = IntPref("limit_pano", 0)
    val superFrames = IntPref("super_frames", 8)
    val limitVideoWidth = IntPref("limit_video_width", 0)
    val limitFps = IntPref("limit_fps", 0)
    val videoAudio = BoolPref("video_audio", true)
    val audioSource = StrPref("audio_source", "camcorder") // camcorder, mic, unprocessed
    val micDevice = StrPref("mic_device", "auto") // auto, phone, external
    val micDirection = StrPref("mic_direction", "auto") // auto, scene (away from the user), user
    val audioZoom = BoolPref("audio_zoom", true)

    /** Torch brightness in percent where the phone has steps; 0 = the phone's own. */
    val torchLevel = IntPref("torch_level", 0)
    val lowLight = BoolPref("low_light", false)
    val videoProfile = StrPref("video_profile", "standard") // standard, flat
    val viewLut = StrPref("view_lut", "flat") // off, flat (only while the flat profile records), file
    val viewLutName = StrPref("view_lut_name", "")
    val slowmoPlayback = BoolPref("slowmo_playback", true)
    val timelapseSpeed = IntPref("timelapse_speed", 10)

    // Mode bar: what is in it and in which order; everything else sits behind "More"
    val modeStrip = StrPref("mode_strip", "PHOTO,VIDEO,PRO,NIGHT,PORTRAIT,LONGEXP")
    val modeMore = StrPref("mode_more", "DOCUMENT,PANORAMA,HIRES,SLOWMO,TIMELAPSE,STREET,MOON")

    /**
     * What sits on the top bar per kind of mode, as "left side|right side" in order; everything else is in
     * the menu behind the arrow in the middle.
     */
    val quickBarPhoto = StrPref("quick_bar_photo", "flash,hdr,timer|size,raw,snap")
    val quickBarPro = StrPref("quick_bar_pro", "flash,timer|size,raw")
    val quickBarVideo = StrPref("quick_bar_video", "flash,stab,dualswap,dualcorner|shape,vsize,fps,speed,slow,duallayout,dualsource")
    val docFilter = StrPref("doc_filter", "orig") // orig, bw, enhance
    // Looks, watermark, interval shooting
    val look = StrPref("look", "none")
    val lookStrength = IntPref("look_strength", 100)
    val watermark = StrPref("watermark", "off") // off, corner, frame
    val timedBurst = BoolPref("timed_burst", false)
    val allLenses = BoolPref("all_lenses", false)
    val videoHdrFormat = StrPref("video_hdr_format", "auto") // auto (the first the phone has), dolby, hlg, hdr10plus, hdr10
    val dualLayout = StrPref("dual_layout", "pip") // pip, split
    val dualSource = StrPref("dual_source", "") // "" = the first there is; "other" = the camera on the other side; "lens:<id>"
    val timedCount = IntPref("timed_count", 10) // 0 = until stopped
    val timedInterval = IntPref("timed_interval", 2) // seconds
    /** Intervalometer: the next photo starts [ivGap] seconds after the previous exposure has ended. */
    val intervalometer = BoolPref("intervalometer", false)
    val ivCount = IntPref("iv_count", 10) // 0 = until stopped
    val ivGap = IntPref("iv_gap", 2) // seconds
    val metering = StrPref("metering", "center") // center, average, spot
    val distortion = BoolPref("distortion_correction", true)
    val defaultZoom = StrPref("default_zoom", "1")
    val videoAutoFps = BoolPref("video_auto_fps", false)
    val holdRecord = BoolPref("hold_record", true)
    val panoType = StrPref("pano_type", "sweep") // sweep, sphere, wide, fisheye
    val longType = StrPref("long_type", "trails") // trails, paint, smooth
    val longSeconds = IntPref("long_seconds", 8) // 0 = until stopped
    val streetSnap = BoolPref("street_snap", false)
    val slowmoChoice = StrPref("slowmo_choice", "auto") // auto or WxH@fps
    val teleprompter = BoolPref("teleprompter", false)
    val teleText = StrPref("tele_text", "")
    val teleSpeed = IntPref("tele_speed", 3)
    val teleSize = IntPref("tele_size", 22)
    // Fine tune
    val useProfile = BoolPref("ft_use_profile", true)
    val hiddenCameras = BoolPref("ft_hidden_cameras", true)
    val vendorTags = BoolPref("ft_vendor_tags", true)
    val debugOverlay = BoolPref("ft_debug_overlay", false)
    val verboseLog = BoolPref("ft_verbose_log", false)
    val forcedCamera = StrPref("ft_forced_camera", "") // "" = automatic lens selection

    /** Ask the camera whether it supports a session layout before trying it. */
    val supportCheck = BoolPref("ft_support_check", true)
    val keepOpen = BoolPref("ft_keep_open", true)
    val dualTry = BoolPref("ft_dual_try", false)
    val huntUnsure = BoolPref("ft_hunt_unsure", false)

    /** For trying out what the app does in the dark (Night coming on in Photo) while it is light. */
    val pretendDark = BoolPref("ft_pretend_dark", false)

    /** How far the zoom goes: camera (its own range), lens (the longest lens on its own), or a factor the app enlarges up to. */
    val zoomReach = StrPref("zoom_reach", "100")

    /** For trying out the slowing down of a recording where the camera has no high speed mode: any video, at half its pace. */
    val pretendSlow = BoolPref("ft_pretend_slow", false)

    /** A maker's effect by its place among the controls ("blur", "beauty"): 0 = off, else its strength up to 100. */
    fun effect(slot: String) = IntPref("effect.$slot", 0)

    fun photoSize(camId: String) = StrPref("photo_size.$camId", "auto")
    fun videoSize(camId: String) = StrPref("video_size.$camId", "auto")
    fun proPreset(slot: Int) = StrPref("pro_preset.$slot", "")
}

class Prefs(ctx: Context) : PrefSource {
    private val sp: SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    init {
        // HDR was a switch; it now has the phone's own HDR as its automatic setting.
        if (sp.contains(P.hdr.key) && !sp.contains(P.hdrMode.key)) {
            val on = runCatching { sp.getBoolean(P.hdr.key, false) }.getOrDefault(false)
            sp.edit().putString(P.hdrMode.key, if (on) "on" else P.hdrMode.def).remove(P.hdr.key).apply()
        }
    }
    private val _rev = MutableStateFlow(0)

    /** Bumped on every write; Compose screens read it to recompose. */
    val rev: StateFlow<Int> = _rev
    private val listeners = mutableListOf<(String) -> Unit>()

    /** Snapshot state touched by every read, so any composable that reads a setting recomposes when one changes. */
    private val tick = mutableIntStateOf(0)

    fun onChange(l: (String) -> Unit) {
        synchronized(listeners) { listeners += l }
    }

    @Suppress("UNCHECKED_CAST")
    override operator fun <T> get(p: Pref<T>): T = try {
        tick.intValue
        when (p) {
            is BoolPref -> sp.getBoolean(p.key, p.def)
            is IntPref -> sp.getInt(p.key, p.def)
            is FloatPref -> sp.getFloat(p.key, p.def)
            is StrPref -> sp.getString(p.key, p.def) ?: p.def
        } as T
    } catch (_: ClassCastException) {
        p.def
    }

    operator fun <T> set(p: Pref<T>, v: T) {
        val e = sp.edit()
        when (p) {
            is BoolPref -> e.putBoolean(p.key, v as Boolean)
            is IntPref -> e.putInt(p.key, v as Int)
            is FloatPref -> e.putFloat(p.key, v as Float)
            is StrPref -> e.putString(p.key, v as String)
        }
        e.apply()
        FLog.i("prefs", "${p.key} = $v")
        _rev.value++
        tick.intValue++
        synchronized(listeners) { listeners.toList() }.forEach { it(p.key) }
    }

    fun reset() {
        FLog.i("prefs", "All settings reset to their defaults")
        sp.edit().clear().apply()
        _rev.value++
        tick.intValue++
        synchronized(listeners) { listeners.toList() }.forEach { it("*") }
    }

    fun dump(): JSONObject = JSONObject().apply { sp.all.toSortedMap().forEach { (k, v) -> put(k, v) } }
}
