package red.elevated.ossfocus.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraExtensionSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaActionSound
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.media.GlCompositor
import red.elevated.ossfocus.media.MediaSaver
import red.elevated.ossfocus.media.Retime
import red.elevated.ossfocus.proc.NativeProc
import red.elevated.ossfocus.profile.DeviceProfile
import red.elevated.ossfocus.profile.Recipe
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import red.elevated.ossfocus.settings.StrPref
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Owns the camera: device and session lifecycle, the repeating preview request, zoom and lens switching,
 * focus/exposure control and video. Still capture lives in [StillPipeline]. Everything camera related runs
 * on one handler thread; the UI talks to it through the public methods and observes [state], [live], [events].
 */
class CameraController(val app: Context, override val prefs: Prefs) : PlanCtx {
    val catalog = CameraCatalog(app)
    val saver = MediaSaver(app, prefs)
    val analyzer = FrameAnalyzer()
    internal val location = LocationHelper(app)
    private val recorder = VideoRecorder(app, saver, prefs)
    private val dual = DualEngine(this, recorder)

    /** Dual view: the two pictures have changed places; the corner of the small one. */
    private var dualSwapped = false
    private var dualCorner = 1
    private val sound = MediaActionSound()

    private val camThread = HandlerThread("cam").apply { start() }
    internal val h = Handler(camThread.looper)
    private val ioThread = HandlerThread("cam-io").apply { start() }
    internal val io = Handler(ioThread.looper)
    private val anThread = HandlerThread("cam-analysis").apply { start() }
    private val an = Handler(anThread.looper)
    internal val camExecutor = Executor { h.post(it) }

    internal val _state = MutableStateFlow(CamState())
    val state: StateFlow<CamState> = _state
    private val _live = MutableStateFlow(Live())
    val live: StateFlow<Live> = _live
    internal val _pano = MutableStateFlow<PanoGuide?>(null)

    /** What the panorama overlay shows; changes with every frame while a panorama is taken. */
    val panoGuide: StateFlow<PanoGuide?> = _pano

    /** Which way the phone is turned: panoramas place their frames by it. */
    internal val motion = Motion(app)
    private val _events = MutableSharedFlow<CamEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<CamEvent> = _events

    // ---- camera thread state ----
    private var resumed = false
    private var loaded = false
    private var texture: SurfaceTexture? = null
    internal var previewSurface: Surface? = null

    /**
     * Horizon lock and auto framing: the drawing that stands between the camera and the screen and encoder, the
     * surface the camera streams into it, and what steers the cut it shows.
     */
    private var stage: red.elevated.ossfocus.media.GlCompositor? = null
    private var stageInput: Surface? = null
    @Volatile internal var framing: Framing? = null
    private var gravityOn = false
    private val gravityListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            framing?.gravity(e.values[0], e.values[1])
        }

        override fun onAccuracyChanged(s: android.hardware.Sensor?, accuracy: Int) {}
    }

    /** Where the camera's viewfinder stream goes: the screen itself, or the drawing while that stands between. */
    private val viewTarget: Surface? get() = stageInput ?: previewSurface

    private fun gravity(on: Boolean) {
        if (on == gravityOn) return
        val sm = app.getSystemService(android.hardware.SensorManager::class.java) ?: return
        if (on) {
            val s = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
            if (s == null) {
                FLog.w(TAG, "No gravity sensor: the horizon cannot be held level")
                return
            }
            sm.registerListener(gravityListener, s, android.hardware.SensorManager.SENSOR_DELAY_GAME, h)
        } else {
            sm.unregisterListener(gravityListener)
        }
        gravityOn = on
    }

    /** The drawing for a framed plan: null when it does not start (the plan is then given up). */
    private fun startStage(c: CamInfo, p: Plan, screen: Surface, canvas: Size): Surface? {
        val g = red.elevated.ossfocus.media.GlCompositor()
        val f = Framing(canvas.width.toFloat(), canvas.height.toFloat())
        f.lockRange = Sizes.lockRange(prefs)
        f.follow = prefs[P.autoFrame]
        f.base(deviceOrientation)
        g.viewOf = {
            val v = f.view(SystemClock.elapsedRealtime())
            val rad = Math.toRadians(v.turn.toDouble())
            floatArrayOf(kotlin.math.cos(rad).toFloat(), kotlin.math.sin(rad).toFloat(), v.zoom, v.cx, v.cy)
        }
        g.mirrorEncoder = c.isFront
        val input = g.startSingle(screen, canvas, p.preview, c.orientation % 180 != 0)
        if (input == null) {
            g.close()
            return null
        }
        stage = g
        stageInput = input
        framing = f
        if (f.lockRange > 0f) gravity(true)
        FLog.i(
            TAG,
            "Plan '${p.label}': camera ${Dbg.size(p.preview)} into the app's drawing, shown and recorded as ${canvas.width}x${canvas.height} upright; " +
                "horizon lock ${if (f.lockRange > 0f) "up to ${f.lockRange.toInt()} degrees, cut ${"%.2f".format(Framing.lockZoom(f.lockRange, canvas.height.toFloat() / canvas.width))}x" else "off"}, " +
                "auto framing ${if (f.follow) "on" else "off"}",
        )
        return input
    }

    /** [later]: a camera may still be streaming into it; the screen is let go at once, the rest when that session is gone. */
    private fun dropStage(later: Boolean) {
        val g = stage ?: return
        stage = null
        stageInput = null
        framing = null
        gravity(false)
        if (later) {
            g.letGo()
            retired += AutoCloseable { g.close() }
        } else {
            g.close()
        }
    }

    /** How a framed recording has to be turned for playing: the drawing delivers the upright view lying on its left side. */
    private fun framedTurn(c: CamInfo): Int {
        val lying = if (c.orientation % 180 != 0) 90 else 0
        // A front camera's view is a mirror view on the screen and is recorded the right way round.
        return if (c.isFront) (lying - deviceOrientation + 360) % 360 else (lying + deviceOrientation) % 360
    }
    internal var device: CameraDevice? = null
    internal var session: CameraCaptureSession? = null
    internal var ext: CameraExtensionSession? = null
    internal var cam: CamInfo? = null
    private var zoomDevice: ZoomDevice? = null
    private var plans: List<Plan> = emptyList()
    internal var plan: Plan? = null
    internal var gen = 0
    override var mode = Mode.PHOTO
    private var loadedOnce = false
    private var snapStreet = true
    private var snapMoon = false
    internal var proVideo = false
    private val proActive get() = mode == Mode.PRO || (mode == Mode.VIDEO && proVideo)
    private var front = false
    internal var zoom = prefs[P.defaultZoom].toFloatOrNull()?.coerceIn(1f, 3f) ?: 1f
    private var pendingZoom: Float? = null
    private var macro = false

    /** A camera from the camera list: one that the zoom range does not reach. */
    private var pickId: String? = null

    /** The lens button that is held: the camera stays on that lens whatever the zoom. */
    private var lockStop: LensStop? = null

    /** Set while the held lens runs through the camera that contains it, with every stream bound to the lens. */
    private var lockVia: String? = null

    /**
     * RAW in Photo and Pro: the lens the zoom is on, used the way a held one is but without the hold (the buttons
     * and the slider go on as ever, and crossing into another lens starts the camera on that one). With a RAW
     * stream in the session a camera of several lenses stays on its main one whatever the zoom. Null on the main lens.
     */
    private var rawStop: LensStop? = null

    /** Lenses that gave no RAW when asked this way. */
    private val rawNo = HashSet<String>()

    /**
     * Past the zoom a camera of several lenses does itself, its longest lens runs as a camera of its own (it has
     * a digital zoom of its own on top of its glass). On while that is so; the stop it runs on.
     */
    private var farOn = false
    private var farStop: LensStop? = null

    /** The zoom up to which the camera in use makes the picture; past it the app enlarges. 0: no enlarging now. */
    private var deviceTop = 0f

    /** Lenses that do not open as a camera of their own, and lenses that cannot be held at all, in this run. */
    private val noOpen = HashSet<String>()
    private val noLock = HashSet<String>()
    internal var stillReader: ImageReader? = null
    internal var rawReader: ImageReader? = null
    internal var stackReader: ImageReader? = null
    private var analysisReader: ImageReader? = null

    /** Motion photos: the last moments of the viewfinder, kept while a Photo session with the small stream runs. */
    @Volatile internal var motionRing: MotionRing? = null
    internal var lastResult: TotalCaptureResult? = null
    private var lastGains: RggbChannelVector? = null
    private var lastTransform: ColorSpaceTransform? = null
    private var ev = 0
    private var aeLock = false
    internal var pro = ProValues()
    private var afRegion: MeteringRectangle? = null
    private var aeRegion: MeteringRectangle? = null
    private var tapActive = false
    private var tapLock = false
    private var focusSeq = 0
    internal var deviceOrientation = 0
    private var frames = 0
    private var fpsFrames = 0
    private var fpsSince = 0L

    /** A frame rate from the feature hunt is measured once more in real use: seconds counted, and whether it is settled. */
    private val rateMeter = RateMeter()
    private var rateSettled = false

    /** A verdict that would restart the camera, reached while a recording runs: it waits for the recording's end. */
    private var rateHeld: (() -> Unit)? = null
    private var lastLiveAt = 0L
    private var retries = 0

    // ---- log bookkeeping (camera thread) ----
    private var totalFrames = 0L
    private var failedFrames = 0
    private var lostBuffers = 0
    private var lastFrameAt = 0L
    private var lastStatsAt = 0L
    private var statsFrames = 0
    private var lastRepeating = ""
    private var lastPhysical: String? = null
    private var lastAf = -1
    private var lastAe = -1
    private var lastVerboseAt = 0L
    private var extResult: TotalCaptureResult? = null

    /** The small early picture of a maker's extension, where it hands one out. */
    internal var postReader: ImageReader? = null
    private var tapAt = 0L
    private var recordStartedAt = 0L

    /** Slow motion: the frames that arrived while recording, and the sensor's time of the first and the last. */
    private var recFrames = 0
    private var recFirstNs = 0L
    private var recLastNs = 0L
    private val recordButton = RecordButton()

    /** Ends a recording that was let go before it had anything in it. */
    private val lateStop = Runnable {
        if (recordingActive) {
            FLog.i(TAG, "Record button: the clip is long enough now, stopping")
            toggleRecording()
        }
    }
    private val zoomSettled = Runnable {
        logZoom()
        if (recordingActive) audioZoom()
    }

    /** How loud the sound of the running recording is, 0..1. */
    private val _audio = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audio
    private val audioPoll: Runnable = object : Runnable {
        override fun run() {
            if (!recordingActive) {
                _audio.value = 0f
                return
            }
            _audio.value = recorder.level()
            h.postDelayed(this, 120)
        }
    }

    /** The microphones follow the zoom where the phone can narrow what they hear. */
    private fun audioZoom() {
        if (!prefs[P.audioZoom]) return
        val st = _state.value
        val top = max(st.zoomMax, 2f)
        // -1 = as wide as it goes, 0 = as the phone has it at 1x, 1 = as narrow as it goes.
        val f = if (zoom >= 1f) ln(zoom.toDouble()) / ln(top.toDouble()) else -(1f - zoom) / (1f - min(st.zoomMin, 0.5f)).toDouble()
        recorder.audioZoom(f.toFloat().coerceIn(-1f, 1f))
    }
    private val stall = StallWatch()

    /** Plans that produced no frames or took the camera down, as "cameraId:label"; skipped until the app restarts. */
    private val badPlans = HashSet<String>()
    private var sessionStart = 0L
    private val watchdog = Runnable { onNoFrames() }

    /** The active test or the feature hunt has the cameras: what happens to them then is its doing. */
    @Volatile var probing = false

    /** The camera service lost the camera (HAL restart) and it came back: open it again. */
    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(id: String) {
            // Opening a camera makes it "unavailable" too: that one is ours.
            if (id == opening) return
            if (id == cam?.id && device == null && resumed && !probing && !dual.running) FLog.w(TAG, "Camera $id became unavailable (another app or the camera service took it)")
        }

        override fun onCameraAvailable(id: String) {
            if (resumed && !probing && device == null && _state.value.error != null && id == cam?.id) {
                FLog.i(TAG, "Camera $id is available again")
                retries = 0
                restart(Switching.MODE, "camera $id is available again")
            }
        }
    }
    private var recordingActive = false

    /** The camera this app is opening right now, until it is open or the attempt has failed. */
    private var opening: String? = null

    /** Slow motion: the high speed recording session is wanted or running (the viewfinder is a plain session). */
    override var hsRecord = false
        private set

    /** Set just before a restart that must keep [hsRecord]; every other way of closing the camera clears it. */
    private var hsKeep = false
    private var zoomAnim: Runnable? = null
    /** The 10-bit HDR format of the running session's viewfinder and encoder streams; 0 = standard range. */
    private var hdrProfile = 0L
    private val extSupport = HashMap<String, Set<Int>>()
    internal val still = StillPipeline(this)

    /** Buffer size the viewfinder surface must keep; see [createSession]. */
    val bufferLock = Any()
    @Volatile var bufferSize: Size? = null

    /** Set by the activity when another app asked for a picture or a video. */
    @Volatile var intentTarget: Uri? = null
    @Volatile var intentMode = false

    init {
        runCatching {
            sound.load(MediaActionSound.SHUTTER_CLICK)
            sound.load(MediaActionSound.START_VIDEO_RECORDING)
            sound.load(MediaActionSound.STOP_VIDEO_RECORDING)
        }
        analyzer.onQr = { emit(CamEvent.Qr(it)) }
        analyzer.wantHistogram = prefs[P.histogram]
        analyzer.wantPeaking = prefs[P.peaking]
        analyzer.wantZebra = prefs[P.zebra]
        analyzer.wantQr = prefs[P.qrScan]
        prefs.onChange { key -> h.post { onPrefChanged(key) } }
    }

    // =====================================================================================================
    // Public API (any thread)
    // =====================================================================================================

    fun onResume() = h.post {
        FLog.i(TAG, "Resume: viewfinder surface=${texture != null} catalog loaded=$loaded permission=${hasPermission()} intent mode=$intentMode")
        resumed = true
        stall.start()
        if (!loaded) loadCatalog()
        runCatching { catalog.manager.registerAvailabilityCallback(availability, h) }
            .onFailure { FLog.w(TAG, "registerAvailabilityCallback failed: $it") }
        if (prefs[P.location]) location.start()
        restart(Switching.MODE, "activity resumed")
        syncSound()
    }

    fun onPause() = h.post {
        FLog.i(TAG, "Pause: recording=$recordingActive capturing=${_state.value.capturing} processing=${_state.value.processing}")
        stall.stop()
        resumed = false
        syncSound()
        _screenDark.value = false
        runCatching { catalog.manager.unregisterAvailabilityCallback(availability) }
        location.stop()
        still.cancelCountdown()
        endSweep("the app went to the background")
        closeCamera()
    }

    fun setTexture(t: SurfaceTexture?) = h.post {
        if (texture === t) return@post
        FLog.i(TAG, if (t == null) "Viewfinder surface is gone" else "Viewfinder surface is there" + if (texture != null) " (replaces the old one)" else "")
        val old = texture
        texture = t
        if (t == null) {
            closeCamera()
        }
        runCatching { previewSurface?.release() }
        previewSurface = null
        // The view hands the texture over on destruction; it is ours to release once the camera let go of it.
        runCatching { old?.release() }
        if (t != null) restart(Switching.MODE, "viewfinder surface is there")
    }

    /** Re-reads cameras and the device profile (compatibility mode or fine-tune switches changed). */
    fun reload() = h.post {
        FLog.i(TAG, "Reload of cameras and profile asked for")
        loadCatalog()
        restart(Switching.MODE, "cameras and profile re-read")
    }

    /** Pro controls while filming: Video mode with manual exposure, focus and white balance. */
    fun setProVideo(on: Boolean) = h.post {
        if (recordingActive || on == proVideo) return@post
        val target = if (on) Mode.VIDEO else Mode.PRO
        if (target !in _state.value.modes) return@post
        FLog.i(TAG, "Pro video ${if (on) "on" else "off"}: mode $mode -> $target")
        mode = target
        proVideo = on
        prefs[P.lastMode] = (if (on) Mode.PRO else target).name
        clearTap()
        restart(Switching.MODE, "pro video $on")
    }

    fun setMode(m: Mode) = h.post { changeMode(m, byHand = true) }

    /** Night came on by itself (Photo in the dark); Photo was chosen by hand in the dark and stays until it was light once. */
    private var nightAuto = false
    private var nightDeclined = false
    private var darkSince = 0L
    private var lightSince = 0L

    /** The moon offered in a dark scene was tapped: Night for this scene, on the Photo tab, gone when it is light again. */
    fun nightHere() = h.post {
        if (mode == Mode.PHOTO) changeMode(Mode.NIGHT, byHand = false)
    }

    private fun changeMode(m: Mode, byHand: Boolean) {
        if (m == mode && m == Mode.NIGHT && byHand && nightAuto) {
            // Night chosen by hand while it was on by itself: it is the mode now, and stays when it gets light.
            FLog.i(TAG, "Night, on by itself so far, chosen by hand: it stays")
            nightAuto = false
            prefs[P.lastMode] = m.name
            _state.update { it.copy(nightAuto = false) }
            return
        }
        if (m == mode && proVideo && !recordingActive) {
            // Plain Video chosen while the Pro controls were on.
            proVideo = false
            _state.update { it.copy(proVideo = false) }
            updateRepeating()
            return
        }
        if (m == mode) return
        if (recordingActive || m !in _state.value.modes) {
            FLog.d(TAG, "Mode $m not taken: recording=$recordingActive, offered=${_state.value.modes}")
            return
        }
        FLog.i(TAG, "Mode $mode -> $m" + if (byHand) "" else if (m == Mode.NIGHT) " by itself: the scene is dark" else " by itself: it is light again")
        if (byHand) {
            nightDeclined = nightAuto && m == Mode.PHOTO
            prefs[P.lastMode] = m.name
        }
        nightAuto = !byHand && m == Mode.NIGHT
        darkSince = 0
        lightSince = 0
        // The quick sliders belong to the scene they were set for.
        shadows = 0
        warmth = 0
        mode = m
        snapStreet = m == Mode.STREET
        snapMoon = m == Mode.MOON
        proVideo = false
        clearTap()
        restart(Switching.MODE, "mode $m")
        syncSound()
    }

    /**
     * Photo in the dark goes over to Night, and Night that came on this way goes back when it is light again.
     * Both only after the light has stayed that way for a moment, and never in the middle of a photo.
     */
    private fun watchLight(iso: Int, exposureNs: Long) {
        if (iso <= 0 || exposureNs <= 0 || intentMode || recordingActive) return
        // Coming on by itself is a setting; going off again belongs to every Night that is not the mode itself.
        val auto = prefs[P.autoNight] == "auto"
        val st = _state.value
        val now = SystemClock.elapsedRealtime()
        // "Pretend it is dark" (Device support): to see what the dark does, in daylight.
        val pretend = prefs[P.pretendDark]
        val dark = pretend || (iso >= 1600 && exposureNs >= 30_000_000L)
        val light = !pretend && (iso <= 640 || exposureNs <= 12_000_000L)
        val idle = st.ready && st.capturing == 0 && st.processing == 0 && !st.longRunning && st.countdown == 0 && !st.interval && st.focus == null
        when {
            auto && mode == Mode.PHOTO && Mode.NIGHT in st.modes -> {
                if (light) nightDeclined = false
                if (!dark || nightDeclined) {
                    darkSince = 0
                    return
                }
                if (darkSince == 0L) darkSince = now
                if (idle && now - darkSince >= 1200) changeMode(Mode.NIGHT, byHand = false)
            }
            mode == Mode.NIGHT && nightAuto && Mode.PHOTO in st.modes && !st.astro -> {
                if (!light) {
                    lightSince = 0
                    return
                }
                if (lightSince == 0L) lightSince = now
                if (idle && now - lightSince >= 2500) changeMode(Mode.PHOTO, byHand = false)
            }
        }
    }

    /** "Default focal length": the zoom the back camera starts at. */
    private fun startZoom(): Float = prefs[P.defaultZoom].toFloatOrNull()?.coerceIn(1f, 3f) ?: 1f

    fun flip() = h.post {
        if (recordingActive || !_state.value.canFlip) {
            FLog.d(TAG, "Flip not taken: recording=$recordingActive canFlip=${_state.value.canFlip}")
            return@post
        }
        front = !front
        FLog.i(TAG, "Flip to the ${if (front) "front" else "back"} camera")
        prefs[P.lastFacingFront] = front
        zoom = if (front) 1f else startZoom()
        macro = false
        pickId = null
        lockStop = null
        clearTap()
        restart(Switching.MODE, "flip")
    }

    /** To the front or the back camera, whichever is not already in use (a launcher shortcut). */
    fun face(wantFront: Boolean) = h.post {
        if (front == wantFront || recordingActive) return@post
        front = wantFront
        FLog.i(TAG, "To the ${if (front) "front" else "back"} camera")
        prefs[P.lastFacingFront] = front
        zoom = if (front) 1f else startZoom()
        macro = false
        pickId = null
        lockStop = null
        clearTap()
        if (resumed) restart(Switching.MODE, "camera side chosen")
    }

    fun setMacro(on: Boolean) = h.post {
        if (recordingActive || macro == on) return@post
        FLog.i(TAG, "Macro ${if (on) "on" else "off"}")
        macro = on
        if (on) {
            pickId = null
            lockStop = null
        }
        restart(Switching.LENS, "macro ${if (on) "on" else "off"}")
    }

    /**
     * A camera from the list of those the zoom range does not reach (black and white, a second macro,
     * something plugged in); empty goes back to the lenses.
     */
    fun pickCamera(id: String) = h.post {
        val v = id.takeIf { it.isNotEmpty() }
        if (recordingActive || sweep != null || pickId == v) return@post
        FLog.i(TAG, "Camera list: ${v?.let { "camera $it" } ?: "back to the zoom range"}")
        pickId = v
        macro = false
        lockStop = null
        if (v == null) zoom = if (front) 1f else startZoom()
        clearTap()
        restart(Switching.LENS, "camera list")
    }

    /** A lens button held down: stay on that lens whatever the zoom. Held again, or another button pressed: let go. */
    fun lockLens(stop: LensStop) = h.post {
        if (recordingActive || sweep != null) return@post
        val cur = lockStop
        val id = stop.camId
        when {
            cur != null && abs(cur.zoom - stop.zoom) < 0.01f -> {
                FLog.i(TAG, "Lens lock on ${stop.label}x released")
                lockStop = null
                toast("Lens released")
            }
            id == null || stop.fixedText -> {
                toast("No lens of its own behind this button")
                return@post
            }
            id in noLock -> {
                toast("This phone does not let the app hold that lens")
                return@post
            }
            else -> {
                FLog.i(TAG, "Lens lock: ${stop.label}x stays on camera $id, which shows all it sees at ${stop.base}x")
                lockStop = stop
                zoom = stop.zoom
                toast("Lens held: zoom stays on it. Hold again to let go")
            }
        }
        pickId = null
        macro = false
        clearTap()
        restart(Switching.LENS, "lens lock")
    }

    /** The lens a held button runs on through its camera, for what has to know the sensor (RAW). */
    internal fun heldVia(): String? = lockVia

    /** [gesture] = pinch or slider; a little hysteresis then keeps the lens from flapping at a boundary. */
    fun setZoom(z: Float, gesture: Boolean = true) {
        // Only the newest value counts: a camera thread that is busy finds one zoom waiting, not a row of them.
        if (zoomAsk.getAndSet(Pair(z, gesture)) != null) return
        h.post {
            val (v, g) = zoomAsk.getAndSet(null) ?: return@post
            if (sweep != null || panoRunning()) return@post
            cancelZoomAnim()
            applyZoom(v, g)
        }
    }

    private val zoomAsk = java.util.concurrent.atomic.AtomicReference<Pair<Float, Boolean>?>(null)

    /** One zoom request to the camera at a time. */
    private val pump = ZoomPump()
    private var zoomSent: CaptureRequest? = null
    private val pumpTick = Runnable { pumpDue() }

    private fun pumpDue() {
        val now = SystemClock.elapsedRealtime()
        if (pump.due(now)) updateRepeating() else pump.wait(now).takeIf { it >= 0 }?.let { h.postDelayed(pumpTick, it + 1) }
    }

    /** The zoom moved: tell the camera, unless the request before this one has not shown a frame yet. */
    private fun zoomRequest() {
        val now = SystemClock.elapsedRealtime()
        if (pump.changed(now)) {
            updateRepeating()
        } else {
            h.removeCallbacks(pumpTick)
            h.postDelayed(pumpTick, pump.wait(now) + 1)
        }
    }

    /**
     * A lens button. With a default focal length set, the main lens' button goes there (Xiaomi's "default focal
     * length"); pressed again it gives the whole lens.
     */
    fun lensButton(target: Float) {
        val held = lockStop
        if (held != null && abs(held.zoom - target) > 0.01f) {
            // Another lens asked for: the held one is let go. While recording the lens stays, the zoom moves.
            h.post {
                if (sweep != null) return@post
                if (recordingActive || lockStop == null) {
                    zoomTo(target)
                    return@post
                }
                FLog.i(TAG, "Lens lock on ${held.label}x released by the ${"%.1f".format(target)}x button")
                lockStop = null
                zoom = target
                restart(Switching.LENS, "lens lock released")
            }
            return
        }
        val def = startZoom()
        val main = abs(target - 1f) < 0.01f && def > 1.01f && !front && mode != Mode.STREET && mode != Mode.MOON
        zoomTo(if (main && abs(zoom - def) > 0.02f) def else target)
    }

    /** Animated zoom to a lens button. */
    fun zoomTo(target: Float) = h.post {
        if (sweep != null || panoRunning()) return@post
        cancelZoomAnim()
        val g = group() ?: return@post
        val cur = zoomDevice
        FLog.d(TAG, "Zoom button ${"%.2f".format(target)}x (now ${"%.2f".format(zoom)}x on camera ${cur?.cam?.id})")
        if (cur == null || g.resolve(target) !== cur || _state.value.zoomLocked) {
            applyZoom(target, false)
            return@post
        }
        val from = zoom
        val steps = 10
        var i = 0
        val r = object : Runnable {
            override fun run() {
                i++
                val t = i.toFloat() / steps
                val e = 1f - (1f - t) * (1f - t)
                // interpolate in log space: equal steps look equal
                applyZoom(from * (target / from).pow(e), false)
                if (i < steps) h.postDelayed(this, 16) else zoomAnim = null
            }
        }
        zoomAnim = r
        h.post(r)
    }

    fun focusAt(nx: Float, ny: Float, lock: Boolean) = h.post { startTapFocus(nx, ny, lock) }

    private var following = false
    private var lastFollowAt = 0L

    /** The viewfinder saw the tapped thing move: focus and exposure go with it. */
    fun followFocus(nx: Float, ny: Float) = h.post {
        val c = cam ?: return@post
        val mark = _state.value.focus ?: return@post
        if (!tapActive || tapLock || mark.state == FocusMark.SCANNING || mark.state == FocusMark.FAILED) return@post
        val x = nx.coerceIn(0.02f, 0.98f)
        val y = ny.coerceIn(0.02f, 0.98f)
        if (!following) {
            following = true
            FLog.i(TAG, "Focus follows what was tapped, from ${"%.2f".format(mark.x)},${"%.2f".format(mark.y)}")
        }
        // The spot stays for as long as the thing is seen.
        h.removeCallbacks(tapReset)
        _state.update { it.copy(focus = mark.copy(x = x, y = y, follows = true)) }
        val now = SystemClock.elapsedRealtime()
        // The camera is told four times a second at most.
        if (now - lastFollowAt < 250) return@post
        lastFollowAt = now
        afRegion = regionAt(c, x, y, 0.12f)
        aeRegion = regionAt(c, x, y, 0.18f)
        updateRepeating()
    }

    /** What was followed is no longer seen: back to the camera's own choice. */
    fun followLost() = h.post {
        if (!following) return@post
        FLog.i(TAG, "Focus: what was followed is no longer seen")
        clearTap()
        updateRepeating()
    }

    // The quick sliders beside brightness.
    private var shadows = 0
    private var warmth = 0
    private var warmBase: RggbChannelVector? = null
    private var curveBase: Array<FloatArray>? = null
    private var lastCurve: android.hardware.camera2.params.TonemapCurve? = null

    private fun tuneShadowsOk(c: CamInfo) = c.curvePoints >= 8 && c.manualPost && !compat
    private fun tuneWarmthOk(c: CamInfo) = c.manualPost && c.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF) && !compat

    /** Shadows and warmth, each in steps of -4..4; 0 leaves the camera alone. */
    fun setTune(shadowSteps: Int, warmSteps: Int) = h.post {
        val c = cam ?: return@post
        val s = if (tuneShadowsOk(c)) shadowSteps.coerceIn(-Tune.STEPS, Tune.STEPS) else 0
        var w = if (tuneWarmthOk(c)) warmSteps.coerceIn(-Tune.STEPS, Tune.STEPS) else 0
        if (s != 0 && shadows == 0) {
            // The camera's own curve as it is right now is what gets bent; plain sRGB where it does not tell.
            curveBase = lastCurve?.let { tc ->
                runCatching {
                    Array(3) { ch -> FloatArray(tc.getPointCount(ch) * 2).also { tc.copyColorCurve(ch, it, 0) } }
                }.getOrNull()
            }
            FLog.i(TAG, "Shadows slider: starting from ${if (curveBase != null) "the camera's own curve (${curveBase!![1].size / 2} points)" else "a plain sRGB curve"}")
        }
        if (w != 0 && warmth == 0) {
            warmBase = lastGains
            if (warmBase == null) {
                FLog.i(TAG, "Warmth slider: the camera has not told its white balance yet")
                w = 0
            } else {
                FLog.i(TAG, "Warmth slider: starting from the camera's white balance $warmBase")
            }
        }
        if (s == shadows && w == warmth) return@post
        shadows = s
        warmth = w
        FLog.d(TAG, "Quick sliders: shadows $s, warmth $w")
        _state.update { it.copy(shadows = s, warmth = w) }
        updateRepeating()
    }

    private fun tuneCurve(c: CamInfo): android.hardware.camera2.params.TonemapCurve {
        val base = curveBase
        val ch = Array(3) { Tune.curve(base?.getOrNull(it), c.curvePoints, shadows) }
        return android.hardware.camera2.params.TonemapCurve(ch[0], ch[1], ch[2])
    }

    // The sound shutter.
    private val soundTrigger = SoundTrigger { h.post { onLoudSound() } }

    private fun soundWanted(): Boolean = resumed && prefs[P.soundShutter] && !mode.video && mode != Mode.DUAL && mode != Mode.PANORAMA && !recordingActive &&
        !intentMode && app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun syncSound() {
        val want = soundWanted()
        if (want && !soundTrigger.running) soundTrigger.start() else if (!want && soundTrigger.running) soundTrigger.stop()
        val on = want && soundTrigger.running
        if (_state.value.listening != on) _state.update { it.copy(listening = on) }
    }

    private fun onLoudSound() {
        val st = _state.value
        if (!soundWanted() || !st.ready || st.capturing > 0 || st.longRunning || st.countdown > 0 || st.interval || sweep != null) return
        FLog.i(TAG, "Sound shutter: photo")
        soundTrigger.quietUntil = SystemClock.elapsedRealtime() + 2500
        still.onShutter()
    }

    /** The screen is dark on purpose (filming with the screen off) until it is tapped twice. */
    private val _screenDark = MutableStateFlow(false)
    val screenDark: StateFlow<Boolean> = _screenDark
    fun setScreenDark(on: Boolean) {
        if (_screenDark.value != on) FLog.i(TAG, "Screen ${if (on) "dark on purpose: tap twice to bring it back" else "back on"}")
        _screenDark.value = on
    }

    fun clearFocus() = h.post {
        FLog.d(TAG, "Focus and exposure lock cleared by the user")
        clearTap()
        aeLock = false
        _state.update { it.copy(aeLocked = false) }
        updateRepeating()
    }

    fun setEv(v: Int) = h.post {
        val c = cam ?: return@post
        ev = v.coerceIn(c.evRange.lower, c.evRange.upper)
        FLog.d(TAG, "Exposure compensation $ev steps (${"%.2f".format(ev * c.evStep)} EV)")
        _state.update { it.copy(ev = ev) }
        updateRepeating()
    }

    fun setPro(p: ProValues) = h.post {
        FLog.d(TAG, "Pro values: $p")
        pro = p
        _state.update { it.copy(pro = p) }
        updateRepeating()
    }

    /** Seeds the manual exposure from what auto exposure is using right now. */
    fun proExposureFromAuto(): Pair<Int, Long>? {
        val r = lastResult ?: return null
        val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        val t = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        return iso to t
    }

    fun setDeviceOrientation(deg: Int) {
        deviceOrientation = deg
        framing?.base(deg)
    }

    fun shutter() = h.post { press() }

    private fun press() {
        when {
            sweep != null -> endSweep("stopped with the shutter")
            mode == Mode.DUAL -> toggleRecording()
            else -> still.onShutter()
        }
    }

    /** Where a recording begins the moment the button goes down: an ordinary recording on a session that already runs. */
    private fun recordsAtOnce(): Boolean {
        if (!prefs[P.holdRecord] || hsRecord) return false
        if (mode == Mode.DUAL) return true
        val p = plan ?: return false
        return mode == Mode.VIDEO && p.video != null && !p.highSpeed
    }

    /**
     * The record button went down (the one on the screen, the movable one once it is held, or a key). Held, it
     * films for as long as it is held, so the recording begins here and not when the finger lifts.
     */
    fun recordDown() = h.post {
        if (recordButton.down(recordingActive, recordsAtOnce()) != RecordButton.Do.START) return@post
        toggleRecording()
        recordButton.began(recordingActive)
        FLog.i(TAG, "Record button down in $mode: " + if (recordingActive) "recording from the press on" else "nothing started")
    }

    /** ...and came up again; [held]: it was down for longer than a tap. */
    fun recordUp(held: Boolean) = h.post {
        when (recordButton.up(recordingActive, held)) {
            RecordButton.Do.START -> press()
            RecordButton.Do.KEEP -> FLog.i(TAG, "Record button: a tap, the recording stays on until the next one")
            RecordButton.Do.STOP -> {
                val ran = SystemClock.elapsedRealtime() - _state.value.recordStart
                val wait = RecordButton.wait(ran)
                h.removeCallbacks(lateStop)
                if (wait <= 0) {
                    FLog.i(TAG, "Record button let go${if (held) " after a hold" else ""}, $ran ms recorded: stopping")
                    toggleRecording()
                } else {
                    FLog.i(TAG, "Record button let go${if (held) " after a hold" else ""}, only $ran ms recorded: stopping in $wait ms")
                    h.postDelayed(lateStop, wait)
                }
            }
            RecordButton.Do.NOTHING -> {}
        }
    }
    fun shutterHold(start: Boolean) = h.post { still.onHold(start) }
    fun cancelCountdown() = h.post { still.cancelCountdown() }
    fun snapshot() = h.post { if (mode == Mode.DUAL) dualShot() else still.videoSnapshot() }

    fun pauseResume() = h.post {
        if (!recordingActive) return@post
        val paused = _state.value.paused
        val ok = if (paused) recorder.resume() else recorder.pause()
        FLog.i(TAG, "Recording ${if (paused) "resume" else "pause"}: ${if (ok) "ok" else "FAILED"}")
        if (ok) _state.update { it.copy(paused = !paused) }
    }

    fun release() {
        h.post {
            FLog.i(TAG, "Controller released")
            stall.stop()
            closeCamera()
            runCatching { sound.release() }
        }
        camThread.quitSafely()
        ioThread.quitSafely()
        anThread.quitSafely()
    }

    // =====================================================================================================
    // Catalog / state
    // =====================================================================================================

    internal fun emit(e: CamEvent) {
        _events.tryEmit(e)
    }

    internal fun toast(s: String) {
        FLog.i(TAG, "Message shown to the user: $s")
        emit(CamEvent.Toast(s))
    }

    /** One place for the full-screen error, so that every one of them is in the log. */
    private fun fail(text: String) {
        FLog.e(TAG, "Error shown to the user: $text")
        _state.update { it.copy(error = text) }
    }

    override val profile: DeviceProfile? get() = catalog.profile
    internal val compat get() = prefs[P.compatMode]
    override val sdk: Int get() = Build.VERSION.SDK_INT
    override val safe: Boolean get() = prefs[P.compatMode]
    override val analysisActive: Boolean get() = analyzer.active
    override val nativeProc: Boolean get() = NativeProc.available

    /** Frames that are kept to the end may be larger, where the phone has the memory for some thirty of them. */
    override val panoFrame: Size get() = if (panoType() != PanoType.SWEEP && panoRound() >= 6000) Size(2048, 1536) else Size(1600, 1200)

    /** Not for a photo another app asked for: that one expects a JPEG. */
    override val lossless: Boolean get() = prefs[P.photoFormat] == "png" && !intentMode
    override val encoders: Encoders get() = DeviceEncoders

    /** Dead ends found on this phone, kept across starts. */
    val learned = Learned(app)

    private fun loadCatalog() {
        val compat = prefs[P.compatMode]
        val t0 = SystemClock.elapsedRealtime()
        FLog.i(
            TAG,
            "Reading cameras: compatibility mode=$compat, use profile=${prefs[P.useProfile]}, probe hidden ids=${prefs[P.hiddenCameras]}, " +
                "vendor tags=${prefs[P.vendorTags]}, forced camera='${prefs[P.forcedCamera]}'",
        )
        catalog.unsureToo = prefs[P.huntUnsure]
        catalog.load(compat, prefs[P.useProfile], prefs[P.hiddenCameras])
        extSupport.clear()
        loaded = true
        // What the maker's extensions offer is slow to ask on some phones: ask it now, on a thread of its own.
        if (!compat) {
            val cams = listOfNotNull(catalog.back, catalog.front).flatMap { g -> g.devices.map { it.cam } }.distinctBy { it.id }
            Thread({ cams.forEach { c -> runCatching { (c as? CamInfo)?.warmExtensions() } } }, "cam-warm").apply { isDaemon = true }.start()
        }
        front = prefs[P.lastFacingFront] && catalog.front != null
        if (front && !loadedOnce) zoom = 1f
        loadedOnce = true
        if (catalog.back == null && catalog.front != null) front = true
        if (prefs[P.keepMode] && !intentMode) {
            mode = runCatching { Mode.valueOf(prefs[P.lastMode]) }.getOrDefault(Mode.PHOTO)
        }
        FLog.i(
            TAG,
            "Cameras read in ${SystemClock.elapsedRealtime() - t0} ms: back=${catalog.back != null} front=${catalog.front != null}, " +
                "profile=${profile?.let { "'${it.name}' from ${it.source}" } ?: "none"}, native processing=${NativeProc.available}, " +
                "start with the ${if (front) "front" else "back"} camera in $mode",
        )
    }

    private fun group(): FacingGroup? = (if (front) catalog.front else catalog.back) ?: catalog.back ?: catalog.front

    /** The vendor extensions in use on this camera: none when the user or the profile switched them off. */
    internal fun extensions(c: CamCaps): Set<Int> {
        val set = Sizes.extensionsOf(this, c)
        if (extSupport.put(c.id, set) != set) {
            FLog.i(TAG, "Vendor extensions of camera ${c.id}: " + if (set.isEmpty()) "none" else set.joinToString { Dbg.extension(it) })
        }
        return set
    }

    private fun hasPermission() = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    internal fun hdrPossible(c: CamCaps) = Sizes.hdrPossible(this, c)

    private fun stackPossible(c: CamCaps) = NativeProc.available && c.sizes(ImageFormat.YUV_420_888).isNotEmpty()

    /** Set while the planner is asked about a zoom other than the present one. */
    private var askZoom: Float? = null

    override fun nightExtension(c: CamCaps): Boolean = nightExtension(c, askZoom ?: zoom)

    /** The request keys a maker's extension takes (Android 13); none before that. */
    private val extKeyCache = HashMap<String, Set<CaptureRequest.Key<*>>>()

    internal fun extKeys(c: CamCaps, e: Int): Set<CaptureRequest.Key<*>> {
        if (Build.VERSION.SDK_INT < 33 || e < 0) return emptySet()
        return extKeyCache.getOrPut("${c.id}:$e") {
            runCatching { catalog.manager.getCameraExtensionCharacteristics(c.id).getAvailableCaptureRequestKeys(e).toSet() }.getOrDefault(emptySet())
        }
    }

    /** The zoom range a maker's extension says it has (Android 15); null when it does not say. */
    private val extRangeCache = HashMap<String, Range<Float>?>()

    private fun extZoomRange(c: CamCaps, e: Int): Range<Float>? {
        if (Build.VERSION.SDK_INT < 35) return null
        return extRangeCache.getOrPut("${c.id}:$e") {
            runCatching { catalog.manager.getCameraExtensionCharacteristics(c.id).get(e, CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) }.getOrNull()
        }
    }

    override fun extensionEverywhere(c: CamCaps, extension: Int): Boolean {
        val g = group() ?: return false
        // Lenses that are cameras of their own are left by another session in any case.
        if (g.devices.size != 1 || g.primary.cam.id != c.id) return false
        val r = extZoomRange(c, extension) ?: return false
        val top = g.stops.maxOfOrNull { it.zoom } ?: 1f
        return r.lower <= g.minZoom + 0.01f && r.upper >= top - 0.01f
    }

    override fun extensionHere(c: CamCaps, extension: Int): Boolean {
        // A lens held or picked, the close-up lens and the round of all lenses are the app's own business.
        if (lockStop != null || pickId != null || sweep != null || macro) return false
        if (extensionEverywhere(c, extension)) return true
        val g = group() ?: return true
        val z = askZoom ?: zoom
        val w = mainLensWindow(g)
        return z >= w.start - 0.005f && z <= w.endInclusive + 0.005f
    }

    /** The maker's extension the mode would go through at zoom [z]; -1 = the app's own way. */
    private fun extensionAt(c: CamCaps, z: Float): Int {
        askZoom = z
        try {
            return Sizes.photoExtension(this, c, mode)
        } finally {
            askZoom = null
        }
    }

    /** NIGHT uses the vendor extension when there is one and the user did not force the app's own stack. */
    internal fun nightExtension(c: CamCaps, z: Float): Boolean {
        // Stars are the app's own long stack.
        if (prefs[P.astro] && astroPossible(c)) return false
        val engine = prefs[P.nightEngine]
        if (engine == "stack" && stackPossible(c)) return false
        if (Build.VERSION.SDK_INT < 31 || CameraExtensionCharacteristics.EXTENSION_NIGHT !in extensions(c)) return false
        // The vendor's night mode knows the main lens only; on the others the app's own stack takes the photo.
        return !nightNeedsStack(z)
    }

    /**
     * Stars: minutes of long exposures laid on each other, for a phone that stands still. Needs exposures of a
     * second or more set by the app, and the app's own stack.
     */
    internal fun astroPossible(c: CamCaps): Boolean = stackPossible(c) && c.manualSensor && c.maxExposureNs >= Astro.SECOND && !compat

    internal fun astroOn(c: CamCaps): Boolean = mode == Mode.NIGHT && prefs[P.astro] && astroPossible(c)

    /** Night at this zoom lies outside what the vendor extension covers, and the app can stack there itself. */
    private fun nightNeedsStack(z: Float): Boolean {
        val g = group() ?: return false
        if (!stackPossible(g.primary.cam)) return false
        val w = mainLensWindow(g)
        return z < w.start - 0.005f || z > w.endInclusive + 0.005f
    }

    /** The HDR formats Video can record at the size and rate now set. */
    private fun hdrChoices(c: CamCaps): List<Long> {
        if (mode != Mode.VIDEO) return emptyList()
        val size = Sizes.video(this, c) ?: return emptyList()
        return Sizes.hdrFormats(this, c, size, Sizes.videoRate(this, c, size))
    }

    private fun availableModes(g: FacingGroup): List<Mode> {
        val c = g.primary.cam
        val out = ArrayList<Mode>()
        out += Mode.PRO
        if (stackPossible(c) || (Build.VERSION.SDK_INT >= 31 && CameraExtensionCharacteristics.EXTENSION_NIGHT in extensions(c))) out += Mode.NIGHT
        if (Build.VERSION.SDK_INT >= 31 && CameraExtensionCharacteristics.EXTENSION_BOKEH in extensions(c)) out += Mode.PORTRAIT
        out += Mode.PHOTO
        out += Mode.VIDEO
        val std = Sizes.still(this, c, ImageFormat.JPEG, false, Mode.PHOTO)
        val hi = Sizes.still(this, c, ImageFormat.JPEG, true, Mode.HIRES)
        if ((std != null && hi != null && hi.size.area() > std.size.area() * 14 / 10) || Sizes.superFor(this, c) != null) out += Mode.HIRES
        if ((c.highSpeedCapable && Sizes.highSpeed(c) != null) || prefs[P.pretendSlow]) out += Mode.SLOWMO
        out += Mode.TIMELAPSE
        if (!c.isFront) {
            out += Mode.DOCUMENT
            out += Mode.MOON
        }
        if (stackPossible(c)) out += Mode.LONGEXP
        if (stackPossible(c)) out += Mode.PANORAMA
        out += Mode.STREET
        if (!compat && !intentMode && dualSources(g).isNotEmpty()) out += Mode.DUAL
        FLog.d(
            TAG,
            "Modes on camera ${c.id}: $out (own stack possible=${stackPossible(c)}, photo ${Dbg.size(std?.size)} vs full resolution " +
                "${Dbg.size(hi?.size)}, high speed capable=${c.highSpeedCapable})",
        )
        return out
    }

    /** The offered modes in the user's order: the mode bar first, then what sits behind "More". */
    private fun orderModes(avail: List<Mode>): Pair<List<Mode>, Int> {
        fun parse(p: StrPref) = prefs[p].split(',').mapNotNull { n -> Mode.entries.firstOrNull { it.name == n.trim() } }
        val strip = parse(P.modeStrip).distinct().filter { it in avail }.ifEmpty { listOf(Mode.PHOTO).filter { it in avail } }
        val rest = (parse(P.modeMore) + avail).distinct().filter { it in avail && it !in strip }
        return (strip + rest) to strip.size
    }

    /** Lens buttons of the zoom strip; Street mode shows classic focal lengths instead. */
    private fun stopsFor(g: FacingGroup, w: ClosedFloatingPointRange<Float>): List<LensStop> {
        if (mode == Mode.HIRES) {
            // The full sensor read-out exists on the real lenses only, not on in-between crops.
            val real = stopsIn(g, w).filter { it.kind == LensKind.MAIN || it.kind == LensKind.TELE }
            return real.ifEmpty { stopsIn(g, w) }
        }
        if (mode != Mode.STREET) return stopsIn(g, w)
        val eq = g.primary.cam.eqFocal.takeIf { it > 10f } ?: 24f
        val out = listOf(28, 35, 50, 75, 135).map { it to it / eq }
            .filter { it.second >= w.start - 0.005f && it.second <= w.endInclusive + 0.005f }
            .map { LensStop(it.second, LensKind.PRESET, it.first.toString()) }
        return out.ifEmpty { stopsIn(g, w) }
    }

    /** The sizes offered next to the current one: the same shape (16:9 or the sensor's 4:3). */
    private fun videoChoices(c: CamInfo): List<String> {
        val cur = Sizes.video(this, c)
        val list = if (cur != null && Sizes.is43(cur)) Sizes.video43(c) else Sizes.video169(c)
        return list.map { "${it.width}x${it.height}" }
    }

    /** 16:9 <-> 4:3 (the whole sensor). A size picked by hand moves to the one of about the same width. */
    fun toggleVideoAspect() = h.post {
        val c = cam ?: return@post
        if (recordingActive) return@post
        val cur = Sizes.video(this, c) ?: return@post
        val to43 = !Sizes.is43(cur)
        val other = if (to43) Sizes.video43(c) else Sizes.video169(c)
        if (other.isEmpty()) return@post
        if (prefs[P.videoSize(c.id)] != "auto") {
            val pick = other.minWithOrNull(compareBy<Size> { abs(it.width - cur.width) }.thenByDescending { it.width }) ?: return@post
            prefs[P.videoSize(c.id)] = "${pick.width}x${pick.height}"
        }
        FLog.i(TAG, "Video shape: ${if (to43) "4:3" else "16:9"} (was $cur)")
        prefs[P.videoAspect] = if (to43) "4:3" else "16:9"
    }

    // =====================================================================================================
    // Open / close
    // =====================================================================================================

    /** A plain session: one that can follow another on a camera that stays open. */
    private fun softOk(p: Plan?) = p != null && p.extension < 0 && !p.highSpeed && p.recipe?.sessionType == null

    /** The camera in use runs well and may go on with another session. */
    private fun canKeep(): Boolean {
        val d = device ?: return false
        return prefs[P.keepOpen] && !compat && resumed && texture != null && session != null && frames > 0 && softOk(plan) &&
            !learned.skip("keep:${d.id}") && hasPermission()
    }

    /** What a session that is winding down on a camera that stays open still streams into. */
    private val retired = ArrayList<AutoCloseable>()
    private val dropRetired = Runnable {
        if (retired.isNotEmpty()) FLog.d(TAG, "Releasing ${retired.size} surface(s) of the session before")
        retired.forEach { r -> runCatching { r.close() } }
        retired.clear()
    }

    private fun retire() {
        dropStage(later = true)
        motionRing?.close()
        motionRing = null
        for (r in listOf(stillReader, rawReader, stackReader, analysisReader)) r?.let { retired += it }
        stillReader = null
        rawReader = null
        stackReader = null
        analysisReader = null
        recorder.detachSurface()?.let { s -> retired += AutoCloseable { s.release() } }
        h.removeCallbacks(dropRetired)
        h.postDelayed(dropRetired, 4000)
    }

    /** True for a session made on a camera that was kept open. */
    private var softSession = false

    /**
     * A session on a camera that was kept open did not start: open the camera afresh, and after the second
     * time leave it at that for this camera.
     */
    private fun softFailed(why: String): Boolean {
        if (!softSession) return false
        val id = cam?.id ?: return false
        FLog.w(TAG, "The session on camera $id, which was kept open, did not start ($why): opening the camera afresh")
        softSession = false
        learned.failed("keep:$id")
        closeCamera()
        h.post { if (resumed && device == null) restart(Switching.MODE, "fresh camera after a session that did not start") }
        return true
    }

    internal fun restart(kind: Switching, why: String) {
        FLog.i(TAG, "Restart ($kind): $why")
        _state.update { it.copy(switching = kind, ready = false) }
        // Only the session changes on the same camera: opening it again would cost time and a dark moment.
        closeCamera(canKeep())
        if (!resumed || texture == null) {
            FLog.d(TAG, "Camera stays closed: resumed=$resumed viewfinder surface=${texture != null}")
            return
        }
        if (!hasPermission()) {
            fail("Camera permission is needed")
            return
        }
        openCamera()
    }

    /** The zoom may go past what the camera does itself: in the modes that take a plain picture or video, with nothing held or picked. */
    private fun reachOn(): Boolean =
        !compat && !intentMode && (mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.MOON || mode == Mode.STREET || mode == Mode.VIDEO) &&
            lockStop == null && pickId == null && !macro && sweep == null && prefs[P.forcedCamera].isEmpty() && prefs[P.zoomReach] != ZoomReach.CAMERA

    /** The longest lens, where it opens as a camera of its own. */
    private fun farLens(g: FacingGroup): LensStop? {
        val s = g.stops.filter { it.camId != null && !it.fixedText && it.kind == LensKind.TELE }.maxByOrNull { it.base } ?: return null
        val id = s.camId ?: return null
        if (id == g.primary.cam.id || id in noOpen || id in noLock || learned.skip("open:$id")) return null
        val lens = catalog.info(id) ?: return null
        return s.takeIf { lens.backwardCompatible && lens.map != null }
    }

    private fun lensTop(g: FacingGroup): Float = farLens(g)?.let { s -> s.base * (catalog.info(s.camId ?: "")?.zoomMax ?: 1f) } ?: 0f

    /** The top of the zoom range, given what the cameras do themselves ([cameraTop]) in a session on plan [p]. */
    private fun reachTop(g: FacingGroup, cameraTop: Float, p: Plan?): Float {
        if (!reachOn() || cameraTop < min(g.maxZoom, 100f) - 0.01f) return cameraTop
        if (p != null && (p.highSpeed || p.label == Sizes.SLOWMO_VIEW || (p.extension >= 0 && mode != Mode.PHOTO))) return cameraTop
        return ZoomReach.top(cameraTop, lensTop(g), prefs[P.zoomReach], photo = !mode.video)
    }

    /** At zoom [z] the longest lens is to run as a camera of its own. */
    private fun farWanted(g: FacingGroup, z: Float): Boolean {
        if (!reachOn()) return false
        // RAW goes with the lens anyway, and the maker's processing knows its own lenses only.
        if (rawFollows(g) && rawLens(g, z) != null) return false
        if (mode == Mode.PHOTO && extensionAt(g.primary.cam, z) >= 0) return false
        return ZoomReach.far(z, g.primary.maxDisplay, lensTop(g), farOn)
    }

    /** The zoom has come to rest on the other side of where the longest lens takes over. */
    private val farSwitch = Runnable {
        val g = group() ?: return@Runnable
        if (recordingActive || sweep != null || device == null) return@Runnable
        if (farWanted(g, zoom) == farOn) return@Runnable
        if (!_state.value.ready) {
            pendingZoom = zoom
            return@Runnable
        }
        FLog.i(TAG, "Zoom ${"%.1f".format(zoom)}x: ${if (farOn) "back inside what camera ${g.primary.cam.id} zooms to itself" else "past what camera ${g.primary.cam.id} zooms to (${g.primary.maxDisplay}x): its longest lens goes on alone"}")
        restart(Switching.LENS, "zoom reach")
    }

    /** What the app enlarges the camera's picture by right now; 1 inside the camera's own range. */
    internal fun enlargeNow(): Float = ZoomReach.enlarge(zoom, deviceTop)

    /** RAW is wanted where a camera of several lenses would keep it on its main one: the zoom then picks the lens. */
    private fun rawFollows(g: FacingGroup): Boolean =
        !compat && !intentMode && (mode == Mode.PHOTO || mode == Mode.PRO) && prefs[P.raw] != "off" && g.primary.cam.rawCapable &&
            g.primary.cam.physicalIds.isNotEmpty() && lockStop == null && pickId == null && !macro && sweep == null && prefs[P.forcedCamera].isEmpty()

    /** The lens RAW has to come from at zoom [z]; null on the main lens, and for a lens that has no RAW to give. */
    private fun rawLens(g: FacingGroup, z: Float): LensStop? {
        val stop = lensAt(g.stops, z) ?: return null
        val id = stop.camId ?: return null
        if (id in rawNo || id in noLock || learned.skip("rawlens:$id")) return null
        val lens = catalog.info(id) ?: return null
        return stop.takeIf { lens.rawCapable && lens.sizes(ImageFormat.RAW_SENSOR).isNotEmpty() }
    }

    /** The zoom has come to rest in another lens' stretch while RAW is on. */
    private val rawSwitch = Runnable {
        val g = group() ?: return@Runnable
        if (recordingActive || sweep != null || device == null || (rawStop == null && !rawFollows(g))) return@Runnable
        val want = rawLens(g, zoom)
        if (want?.camId == rawStop?.camId) return@Runnable
        if (!_state.value.ready) {
            // Asked again as soon as the viewfinder runs.
            pendingZoom = zoom
            return@Runnable
        }
        FLog.i(TAG, "RAW at ${"%.2f".format(zoom)}x: lens ${rawStop?.let { "${it.camId} (${it.label}x)" } ?: "main"} -> ${want?.let { "${it.camId} (${it.label}x)" } ?: "main"}")
        restart(Switching.LENS, "RAW follows the lens")
    }

    /** The lens the zoom is on gives no RAW (not on its own, not through its camera): the main lens does it from now on. */
    private fun rawRefused(why: String) {
        val stop = rawStop ?: return
        val id = stop.camId ?: return
        FLog.w(TAG, "RAW from lens $id (${stop.label}x) is not to be had ($why): the main lens is used at this zoom from now on")
        rawNo += id
        repeat(2) { learned.failed("rawlens:$id") }
        rawStop = null
        lockVia = null
        toast("This phone gives no RAW from the ${stop.label}× lens: the main lens is used")
        restart(Switching.LENS, "no RAW from this lens")
    }

    private fun resolveCamera(g: FacingGroup): ZoomDevice {
        lockVia = null
        val forced = prefs[P.forcedCamera]
        if (!compat && forced.isNotEmpty()) {
            catalog.info(forced)?.let { return ZoomDevice(it, 1f) }
        }
        if (macro && g.macro != null) return ZoomDevice(g.macro, 1f)
        pickId?.let { id ->
            g.lenses.firstOrNull { it.cam.id == id && it.reach == Reach.PICK }?.let { return ZoomDevice(it.cam, 1f) }
            pickId = null
        }
        val wantsExt = when (mode) {
            Mode.PORTRAIT -> CameraExtensionCharacteristics.EXTENSION_BOKEH
            Mode.NIGHT -> if (nightExtension(g.primary.cam)) CameraExtensionCharacteristics.EXTENSION_NIGHT else -1
            Mode.PHOTO -> Sizes.photoExtension(this, g.primary.cam, mode)
            else -> -1
        }
        // A held lens: as a camera of its own where the phone lets it be opened, otherwise through the camera
        // that contains it. The phone's own night and portrait, and slow motion, choose their lens themselves.
        rawStop = null
        val lock = lockStop ?: if (wantsExt < 0 && rawFollows(g)) rawLens(g, zoom) else null
        // Not held: RAW goes with the lens of the zoom.
        val byRaw = lockStop == null && lock != null
        val lockCam = lock?.camId
        if (lock != null && lockCam != null && wantsExt < 0 && mode != Mode.SLOWMO) {
            val lens = catalog.info(lockCam)
            val inside = lockCam in g.primary.cam.physicalIds
            when {
                lens == null -> if (!byRaw) lockStop = null
                lens.backwardCompatible && lens.map != null && !(inside && (lockCam in noOpen || learned.skip("open:$lockCam"))) -> {
                    if (byRaw) rawStop = lock
                    return ZoomDevice(lens, lock.base)
                }
                inside && Build.VERSION.SDK_INT >= 28 -> {
                    lockVia = lockCam
                    if (byRaw) rawStop = lock
                    return g.primary
                }
                byRaw -> rawNo += lockCam
                else -> {
                    noLock += lockCam
                    lockStop = null
                }
            }
        }
        farStop = null
        if (lock == null && wantsExt < 0 && farWanted(g, zoom)) {
            val far = farLens(g)
            val lens = far?.camId?.let { catalog.info(it) }
            if (far != null && lens != null) {
                farOn = true
                farStop = far
                return ZoomDevice(lens, far.base)
            }
        }
        farOn = false
        val byZoom = g.resolve(zoom)
        if (mode == Mode.SLOWMO && !byZoom.cam.highSpeedCapable) return g.primary
        if (wantsExt >= 0 && wantsExt !in extensions(byZoom.cam)) return g.primary
        return byZoom
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val g = group()
        if (g == null) {
            closeCamera()
            fail("No camera found")
            return
        }
        val (modes, stripCount) = orderModes(availableModes(g))
        if (mode !in modes) {
            FLog.w(TAG, "Mode $mode is not offered by this camera, using PHOTO")
            mode = Mode.PHOTO
        }
        if (mode == Mode.DUAL) {
            openDual(g, modes, stripCount)
            return
        }
        zoom = zoom.coerceIn(g.minZoom, reachTop(g, min(g.maxZoom, 100f), null).coerceAtLeast(g.maxZoom))
        var zd = resolveCamera(g)
        var pl = plansFor(zd.cam)
        // A forced, picked, macro or held camera is outside the zoom map: its own range, 1x = its native view.
        val solo = g.devices.none { it === zd }
        if (solo) {
            // The longest lens on its own for the far end of the zoom: the app enlarges past what it does itself.
            val top = if (farStop != null) reachTop(g, min(g.maxZoom, 100f), pl.firstOrNull()).coerceAtLeast(zd.maxDisplay) else zd.maxDisplay
            zoom = zoom.coerceIn(zd.minDisplay, top)
        } else {
            // Slow motion and the vendor's night / portrait run on the main lens only.
            val w = zoomWindow(g, pl.firstOrNull()).let { it.start..reachTop(g, it.endInclusive, pl.firstOrNull()) }
            if (zoom !in w) {
                FLog.d(TAG, "Zoom $zoom is outside $w of plan '${pl.firstOrNull()?.label}': back to the main lens")
                zoom = 1f.coerceIn(w.start, w.endInclusive)
                zd = resolveCamera(g)
                pl = plansFor(zd.cam)
            }
            if (mode == Mode.MOON && snapMoon) {
                // Start on the longest lens, doubled: the moon is small.
                snapMoon = false
                val w = zoomWindow(g, pl.firstOrNull())
                val far = (stopsIn(g, w).maxOfOrNull { it.zoom } ?: 1f) * 2f
                val z = far.coerceIn(w.start, w.endInclusive)
                if (kotlin.math.abs(z - zoom) > 0.01f) {
                    zoom = z
                    zd = resolveCamera(g)
                    pl = plansFor(zd.cam)
                }
            }
            if (mode == Mode.STREET && snapStreet) {
                // Street works in classic focal lengths: start on the nearest one.
                snapStreet = false
                val near = stopsFor(g, zoomWindow(g, pl.firstOrNull())).filter { it.fixedText }.minByOrNull { kotlin.math.abs(it.zoom - zoom) }
                if (near != null && kotlin.math.abs(near.zoom - zoom) > 0.01f) {
                    zoom = near.zoom
                    zd = resolveCamera(g)
                    pl = plansFor(zd.cam)
                }
            }
        }
        if (lockVia != null) zoom = zoom.coerceAtLeast(lockFloor())
        // The held button, if it is this camera that it holds.
        val held = lockStop?.takeIf { lockVia != null || (solo && it.camId == zd.cam.id) }
        // A lens open as a camera of its own only because RAW goes with the zoom.
        val roam = solo && (rawStop != null || farStop != null)
        // Where the range ends for this session, and up to where this camera makes the picture itself.
        val reach = if (solo && !roam) zd.maxDisplay else reachTop(g, if (roam) min(g.maxZoom, 100f) else zoomWindow(g, pl.firstOrNull()).endInclusive, pl.firstOrNull())
        deviceTop = if (reach > zd.maxDisplay + 0.001f && !mode.video) zd.maxDisplay else 0f
        if (farStop != null) FLog.i(TAG, "Zoom ${"%.1f".format(zoom)}x: lens ${farStop?.camId} (${farStop?.label}x) runs as a camera of its own up to ${zd.maxDisplay}x" + if (reach > zd.maxDisplay + 0.001f) ", the app enlarges from there to ${reach}x" else "")
        if (rawStop != null) FLog.i(TAG, "RAW at ${"%.2f".format(zoom)}x comes from lens ${rawStop?.camId} (${rawStop?.label}x), " + if (lockVia != null) "through camera ${zd.cam.id}" else "open as a camera of its own")
        zoomDevice = zd
        val c = zd.cam
        cam = c
        group = g
        soloCamera = solo
        plans = pl
        ev = ev.coerceIn(c.evRange.lower, c.evRange.upper)
        analyzer.rotation = c.orientation
        analyzer.mirror = c.isFront
        val extOnly = plans.firstOrNull()?.extension ?: -1
        _state.update {
            it.copy(
                error = null, mode = mode, modes = modes, stripCount = stripCount, front = c.isFront,
                videoSizes = videoChoices(c),
                videoSize = Sizes.video(this, c)?.let { "${it.width}x${it.height}" } ?: "",
                videoRates = Sizes.video(this, c)?.let { Sizes.videoRates(this, c, it) } ?: listOf(30),
                videoTrials = Sizes.video(this, c)?.let { Sizes.videoTrials(this, c, it) }.orEmpty(),
                videoRate = pl.firstOrNull()?.video?.fps ?: 30,
                slowOptions = Sizes.highSpeedOptions(c).filter { it.third }.map { "${it.first.width}x${it.first.height}@${it.second}" }.distinct(),
                slowCurrent = hsPlans(c).firstOrNull()?.video?.let { "${it.size.width}x${it.size.height}@${it.captureFps?.toInt()}" } ?: "",
                snapFocus = mode == Mode.STREET && prefs[P.streetSnap] && c.manualFocus,
                canFlip = catalog.back != null && catalog.front != null, camId = c.id,
                zoom = zoom,
                // A lens RAW is on for the moment stays part of the whole range: the zoom leads out of it again.
                zoomMin = if (roam) g.minZoom else if (solo) zd.minDisplay else max(zoomWindow(g, pl.firstOrNull()).start, lockFloor()),
                zoomMax = reach, deviceTop = deviceTop,
                // The buttons stay while a lens is held: another one lets go of it.
                stops = if (solo && held == null && !roam) emptyList() else if (solo) stopsFor(g, g.minZoom..g.maxZoom) else stopsFor(g, zoomWindow(g, pl.firstOrNull())),
                lensLock = held?.zoom,
                cameras = g.extras.map { it.cam.id to it.short },
                picked = pickId?.takeIf { it == c.id }.orEmpty(),
                lensCount = if (solo && !roam) 0 else stopsFor(g, zoomWindow(g, pl.firstOrNull())).count { it.kind != LensKind.PRESET && !it.fixedText },
                zoomLocked = extOnly >= 0 && !extZoomSupported(c, extOnly),
                sensorOrientation = c.orientation,
                hasFlash = c.hasFlash,
                // The size Hi-Res builds from several frames has no RAW counterpart.
                rawAvailable = c.rawCapable && c.sizes(ImageFormat.RAW_SENSOR).isNotEmpty() &&
                    (mode == Mode.PHOTO || mode == Mode.PRO || (mode == Mode.HIRES && !Sizes.superActive(this, c, mode))),
                hdrAvailable = mode == Mode.PHOTO && (hdrPossible(c) || Sizes.sceneHdr(this, c)),
                hdrOwn = mode == Mode.PHOTO && Sizes.sceneHdr(this, c) && !learned.skip("scenehdr:${c.id}"),
                hdrBracket = mode == Mode.PHOTO && hdrPossible(c),
                heicAvailable = c.heic,
                ultraHdrAvailable = Sizes.ultraHdrListed(this, c) && pl.any { it.stillFormat == Sizes.JPEG_R || it.stillFormat == ImageFormat.JPEG } &&
                    (mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.STREET || mode == Mode.MOON || mode == Mode.HIRES),
                photoSizes = if (Sizes.sizeChoiceMode(mode)) Sizes.stillChoices(this, c, mode).map { "${it.width}x${it.height}" } else emptyList(),
                photoSize = pl.firstOrNull()?.stillSize?.let { "${it.width}x${it.height}" } ?: "",
                engines = if (mode == Mode.PHOTO && !solo && !intentMode) Sizes.engines(this, g.primary.cam) else emptyList(),
                torchSteps = c.hasFlash && c.torchMax > 1, lowLightAvailable = c.lowLightBoost && !compat,
                flatAvailable = c.curvePoints >= 8 && c.manualPost && !compat,
                effects = if (compat || !prefs[P.vendorTags]) emptyMap() else effectsFor(c).associate { it.slot to it.maker },
                tuneShadows = tuneShadowsOk(c), tuneWarmth = tuneWarmthOk(c), shadows = shadows, warmth = warmth,
                videoHdrAvailable = hdrChoices(c).isNotEmpty(),
                videoHdrFormats = hdrChoices(c).map { Hdr.key(it) to Hdr.name(it) },
                videoHdrFormat = Sizes.video(this, c)?.let { Sizes.hdrFor(this, c, it, Sizes.videoRate(this, c, it)) }?.let { Hdr.key(it) } ?: "",
                aspects = Sizes.aspects(this, c, mode),
                panoTypes = panoTypes(),
                panoType = panoType(),
                astroAvailable = mode == Mode.NIGHT && astroPossible(c), astro = astroOn(c), nightAuto = nightAuto && mode == Mode.NIGHT,
                aspect = Sizes.aspectShown(this, c, mode),
                aspectFull = Sizes.fullName(this, c, mode),
                stabAvailable = c.eisModes.any { it != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF } ||
                    c.oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON),
                ev = ev, evMin = c.evRange.lower, evMax = c.evRange.upper, evStep = c.evStep,
                isoMin = if (c.manualSensor) c.isoRange?.lower ?: 0 else 0,
                isoMax = if (c.manualSensor) c.isoRange?.upper ?: 0 else 0,
                shutterMin = if (c.manualSensor) c.exposureRange?.lower ?: 0 else 0,
                shutterMax = if (c.manualSensor) c.exposureRange?.upper ?: 0 else 0,
                minFocus = if (c.manualFocus) c.minFocusDistance else 0f,
                manualWb = c.manualPost && c.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF),
                awbModes = c.awbModes.toList(),
                macroAvailable = g.macro != null, macro = macro && g.macro != null,
                pro = pro,
                proVideo = proVideo,
            )
        }
        val myGen = gen
        FLog.i(
            TAG,
            "Opening camera ${c.id} for $mode zoom=$zoom (base ${zd.base}), ${plans.size} plan(s), " +
                "outside the zoom map=$solo macro=$macro high speed recording=$hsRecord attempt=${retries + 1}",
        )
        plans.forEachIndexed { i, q -> FLog.d(TAG, "  plan ${i + 1}: $q") }
        if (badPlans.isNotEmpty()) FLog.d(TAG, "  plans skipped since they failed before: $badPlans")
        val t0 = SystemClock.elapsedRealtime()
        framesAtOpen = totalFrames
        softSession = false
        val kept = device
        if (kept != null) {
            if (kept.id == c.id && plans.all { softOk(it) }) {
                FLog.i(TAG, "Camera ${c.id} stays open: only the session changes")
                softSession = true
                retries = 0
                createSession(0)
                return
            }
            FLog.d(TAG, "Camera ${kept.id} is closed after all: " + if (kept.id != c.id) "camera ${c.id} is next" else "the next session wants a fresh camera")
            device = null
            runCatching { kept.close() }
            dropRetired.run()
            FLog.d(TAG, "Camera ${kept.id} closed in ${SystemClock.elapsedRealtime() - t0} ms")
        }
        try {
            opening = c.id
            catalog.manager.openCamera(c.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (opening == c.id) opening = null
                    if (myGen != gen) {
                        d.close()
                        return
                    }
                    FLog.i(TAG, "Camera ${c.id} opened in ${SystemClock.elapsedRealtime() - t0} ms")
                    device = d
                    retries = 0
                    createSession(0)
                }

                override fun onClosed(d: CameraDevice) {
                    FLog.d(TAG, "Camera ${c.id} reports that it is closed")
                }

                override fun onDisconnected(d: CameraDevice) {
                    if (opening == c.id) opening = null
                    // A camera that stayed open over several sessions is still this one.
                    val current = myGen == gen || d === device
                    FLog.w(TAG, "Camera ${c.id} disconnected (taken by another app, or the service dropped it); current=$current")
                    if (current) closeCamera() else d.close()
                }

                override fun onError(d: CameraDevice, error: Int) {
                    if (opening == c.id) opening = null
                    FLog.e(
                        TAG,
                        "Camera ${d.id} error $error ${Dbg.deviceError(error)}: plan='${plan?.label}' frames=$frames, " +
                            "${if (sessionStart != 0L) SystemClock.elapsedRealtime() - sessionStart else -1} ms after the session was started, " +
                            "retries so far=$retries, current=${myGen == gen}",
                    )
                    if (myGen != gen && d !== device) {
                        d.close()
                        return
                    }
                    if (frames == 0 && softFailed("camera error $error")) return
                    if (frames == 0 && totalFrames == framesAtOpen && lensDidNotOpen(c, "error $error")) return
                    // A session that never delivered a frame took the camera down: do not try it again.
                    val culprit = if (frames == 0 && sessionStart != 0L) plan else null
                    if (culprit != null && markBad(c, culprit)) retries = 0
                    closeCamera()
                    if (retries++ < 3 && resumed) {
                        FLog.i(TAG, "Trying again in 800 ms (attempt $retries of 3)")
                        h.postDelayed({ if (resumed && device == null) restart(Switching.MODE, "retry after camera error $error") }, 800)
                    } else {
                        fail("Camera error $error")
                    }
                }
            }, h)
        } catch (e: Exception) {
            opening = null
            if (lensDidNotOpen(c, "openCamera: $e")) return
            // Typically the camera service is restarting after a HAL crash; [availability] reopens it as well.
            FLog.e(
                TAG,
                "openCamera(${c.id}) failed after ${SystemClock.elapsedRealtime() - t0} ms: $e" +
                    (if (e is CameraAccessException) " [${Dbg.accessReason(e)}]" else "") + ", retries so far=$retries",
            )
            if (retries++ < 6 && resumed) {
                FLog.i(TAG, "Trying again in 1 s (attempt $retries of 6)")
                h.postDelayed({ if (resumed && device == null) restart(Switching.MODE, "retry after openCamera failed") }, 1000)
            } else {
                fail(if (e is CameraAccessException) "Camera is not available (${e.reason})" else "Cannot open camera: ${e.message}")
            }
        }
    }

    private var group: FacingGroup? = null
    private var soloCamera = false
    private var framesAtOpen = 0L

    /** The lowest zoom of a lens that is held through its camera: below it the lens has nothing more to show. */
    private fun lockFloor(): Float = if (lockVia != null) lockStop?.base ?: 0f else 0f

    /**
     * A held lens did not open as a camera of its own (many phones keep their lenses to themselves): go
     * through the camera that contains it. True when that is what happened and the camera is starting again.
     */
    private fun lensDidNotOpen(c: CamInfo, why: String): Boolean {
        val lock = lockStop ?: rawStop ?: farStop ?: return false
        if (lock.camId != c.id || lockVia != null || !soloCamera || c.id !in (group?.primary?.cam?.physicalIds ?: emptySet())) return false
        FLog.i(TAG, "Camera ${c.id} does not open on its own ($why): holding the lens through camera ${group?.primary?.cam?.id}")
        noOpen += c.id
        repeat(2) { learned.failed("open:${c.id}") }
        closeCamera()
        h.post { if (resumed && device == null) restart(Switching.LENS, "held lens through its camera") }
        return true
    }

    /** The held lens does not run through its camera either: let go of it and say so. */
    private fun lockFailed(why: String) {
        if (rawStop != null) {
            rawRefused(why)
            return
        }
        val id = lockVia ?: return
        FLog.w(TAG, "Lens $id cannot be held through camera ${cam?.id} ($why): lock released")
        noLock += id
        lockStop = null
        lockVia = null
        toast("This phone does not let the app hold that lens")
        restart(Switching.LENS, "lens lock not possible")
    }

    /** Display zoom range of a plan: everything, or only the main lens for high speed and vendor extensions. */
    private fun zoomWindow(g: FacingGroup, p: Plan?): ClosedFloatingPointRange<Float> {
        val top = min(g.maxZoom, 100f)
        if (p == null || (!p.highSpeed && p.extension < 0 && p.label != Sizes.SLOWMO_VIEW)) return g.minZoom..top
        // Night and Photo: every lens is offered; leaving the main lens swaps the maker's extension for the app's own way.
        if (p.extension >= 0 && (mode == Mode.PHOTO || (mode == Mode.NIGHT && stackPossible(g.primary.cam)))) return g.minZoom..top
        return mainLensWindow(g)
    }

    /** What the vendor's extensions and slow motion cover: the main lens, up to where the telephoto starts. */
    private fun mainLensWindow(g: FacingGroup): ClosedFloatingPointRange<Float> {
        val top = min(g.maxZoom, 100f)
        val lo = 1f.coerceIn(g.minZoom, top)
        val tele = g.stops.firstOrNull { it.kind == LensKind.TELE && it.zoom > lo + 0.05f }?.zoom
        val hi = if (tele != null) min(top, tele - 0.1f) else top
        return lo..max(lo, hi)
    }

    private fun stopsIn(g: FacingGroup, w: ClosedFloatingPointRange<Float>): List<LensStop> =
        g.stops.filter { it.zoom >= w.start - 0.005f && it.zoom <= w.endInclusive + 0.005f }

    private fun planKey(c: CamInfo, p: Plan) = "${c.id}:${p.label}:${p.signature()}"

    private fun dead(c: CamInfo, p: Plan): Boolean = planKey(c, p).let { it in badPlans || learned.skip(it) }

    private fun usable(c: CamInfo, all: List<Plan>): List<Plan> = all.filterNot { dead(c, it) }.ifEmpty { all.takeLast(1) }

    /** High speed recording sessions that have not failed on this camera. */
    internal fun hsPlans(c: CamInfo): List<Plan> = Sizes.highSpeedPlans(this, c).filterNot { dead(c, it) }

    private fun plansFor(c: CamInfo): List<Plan> {
        if (hsRecord) {
            val hs = if (mode == Mode.SLOWMO) hsPlans(c) else emptyList()
            if (hs.isNotEmpty()) return hs
            hsRecord = false
            if (mode == Mode.SLOWMO) toast("Slow motion does not work on this camera")
        }
        analyzer.wantDoc = mode == Mode.DOCUMENT
        return usable(c, Sizes.plans(this, c, mode))
    }

    /** An experimental plan (a size the camera does not list) did not deliver: on to the next one. */
    /** The rate the feature hunt found has to arrive in the real session too; the first seconds are left to settle. */
    private fun checkWonRate(fps: Float) {
        val p = plan ?: return
        val v = p.video ?: return
        if (rateSettled) return
        rateSettled = true
        if (p.recipe == null && !p.trial) return
        // Whatever the verdict asks for that starts the camera again waits while a recording runs: a recording is never cut short for it.
        fun later(what: () -> Unit) {
            if (recordingActive) {
                FLog.i(TAG, "Plan '${p.label}': the camera is recording, what follows from this waits for its end")
                rateHeld = what
            } else {
                what()
            }
        }
        val c = cam
        if (p.trial && c != null) {
            // A rate the camera does not list, chosen by hand for the first time on this phone.
            val key = Sizes.rateKey(c, v.size, v.fps)
            if (fps >= v.fps * 0.9f) {
                learned.measured(key, fps)
                FLog.i(TAG, "Plan '${p.label}': %.1f of %d fps arrive although the camera does not list the rate: kept".format(fps, v.fps))
                toast("${v.fps} fps works here")
                h.post { publishRates() }
            } else if (v.hdr != 0L) {
                // It may be the 10-bit format that does not go at this rate: the same rate without it comes next.
                later { experimentFailed("%.0f fps arrive instead of %d in HDR".format(fps, v.fps), tell = false) }
            } else if (p.recipe != null) {
                // Said twice: a single failure counts as chance elsewhere, this one was measured.
                learned.failed("$key:way")
                learned.failed("$key:way")
                FLog.w(TAG, "Plan '${p.label}': %.0f of %d fps arrive the ${p.recipe.maker} way '${p.recipe.id}'; once more without it".format(fps, v.fps))
                later { h.post { restart(Switching.MODE, "frame rate on trial, without the maker's key") } }
            } else {
                learned.failed(key)
                learned.failed(key)
                later { experimentFailed("%.0f fps arrive instead of %d".format(fps, v.fps)) }
            }
            return
        }
        if (fps < v.fps * 0.8f) {
            later { experimentFailed("%.0f fps arrive instead of %d".format(fps, v.fps)) }
        } else {
            FLog.i(TAG, "Plan '${p.label}': %.1f fps arrive, as the feature hunt found".format(fps))
        }
    }

    /** The rate chip's choices, after a trial has turned out. */
    private fun publishRates() {
        val c = cam ?: return
        val size = Sizes.video(this, c) ?: return
        _state.update { it.copy(videoRates = Sizes.videoRates(this, c, size), videoTrials = Sizes.videoTrials(this, c, size)) }
    }

    override fun rateRecipe(c: CamCaps, size: Size, fps: Int): Recipe? {
        if (learned.skip(Sizes.rateKey(c, size, fps) + ":way")) return null
        // An ordinary session only: a session type of the maker's own is for the feature hunt to try.
        return catalog.recipes.firstOrNull { it.kind == Recipe.VIDEO && it.sessionType == null && it.sessionTags.isNotEmpty() && it.applies(c) }
    }

    override fun rateTrial(c: CamCaps, size: Size, fps: Int): Int {
        val key = Sizes.rateKey(c, size, fps)
        return when {
            (learned.value(key) ?: 0f) >= fps * 0.9f -> 1
            learned.skip(key) -> -1
            else -> 0
        }
    }

    internal fun experimentFailed(why: String, tell: Boolean = true) = h.post {
        val c = cam ?: return@post
        val p = plan ?: return@post
        if (!p.label.startsWith("hires-hidden") && p.recipe == null && !p.trial) return@post
        FLog.w(TAG, "Plan '${p.label}' dropped: $why")
        // What the feature hunt found did not hold in real use: forgotten until the hunt runs again.
        val v = p.video
        p.recipe?.let { r ->
            c.wins.firstOrNull { w -> w.recipe === r && if (v != null) !w.still && w.size == v.size && w.fps == v.fps else w.still && w.size == p.stillSize }
                ?.let { catalog.dropWin(c, it) }
        }
        if (markBad(c, p)) {
            if (tell) toast(
                when {
                    v != null && p.trial -> "${v.fps} fps does not arrive on this phone at this size"
                    v != null -> "This frame rate did not hold, back to the listed ones"
                    else -> "The full sensor size did not arrive this way, trying the next"
                },
            )
            restart(Switching.MODE, "experimental plan failed")
        }
    }

    /** False when [p] is the last resort and has to stay. */
    private fun markBad(c: CamInfo, p: Plan): Boolean {
        if (!p.highSpeed && plans.lastOrNull() === p) return false
        badPlans += planKey(c, p)
        learned.failed(planKey(c, p))
        FLog.w(TAG, "Plan '${p.label}' on camera ${c.id} is skipped from now on")
        return true
    }

    /** A photo request failed on a layout that goes beyond the plain JPEG (Ultra HDR, the full sensor): leave it. */
    internal fun stillFailed() = h.post {
        val c = cam ?: return@post
        val p = plan ?: return@post
        if (p.stillFormat != Sizes.JPEG_R && !p.stillMaxRes) return@post
        if (markBad(c, p)) {
            toast(if (p.stillMaxRes) "The full sensor size failed, using the next size" else "Ultra HDR failed here, using JPEG")
            restart(Switching.MODE, "photo request failed on plan '${p.label}'")
        }
    }

    /** Forgets what did not work on this phone, so that everything is tried again. */
    /** The feature hunt ran, or the choice about its unconfirmed finds changed. */
    fun winsChanged() = h.post {
        catalog.unsureToo = prefs[P.huntUnsure]
        catalog.applyWins()
        if (resumed) restart(Switching.MODE, "feature hunt results changed")
    }

    fun checkAgain() = h.post {
        badPlans.clear()
        learned.clear()
        catalog.unsureToo = prefs[P.huntUnsure]
        catalog.applyWins()
        if (resumed) restart(Switching.MODE, "everything is tried again")
    }

    /** A feature of the camera failed when it was used (e.g. "scenehdr"): not used again on this camera. */
    internal fun featureFailed(feature: String) = h.post {
        val c = cam ?: return@post
        // Counted twice at once: a failed photo is too dear to try the same thing again.
        learned.failed("$feature:${c.id}")
        learned.failed("$feature:${c.id}")
        FLog.w(TAG, "'$feature' is not used on camera ${c.id} any more")
        _state.update { it.copy(hdrOwn = it.hdrOwn && feature != "scenehdr") }
    }

    private fun onNoFrames() {
        val c = cam ?: return
        val p = plan ?: return
        if (device == null || frames > 0) return
        FLog.w(TAG, "No frame ${SystemClock.elapsedRealtime() - sessionStart} ms after starting plan '${p.label}'")
        if (wideActive) {
            // The colours first: everything else about the layout has worked before.
            noWide += c.id
            learned.failed("p3:${c.id}")
            learned.failed("p3:${c.id}")
            wideActive = false
            restart(Switching.MODE, "plan '${p.label}' gave no frames in Display P3")
            return
        }
        if (softFailed("no frames")) return
        if (lockVia != null) {
            lockFailed("no frames")
            return
        }
        if (lensDidNotOpen(c, "no frames")) return
        if (!markBad(c, p)) return
        if (p.highSpeed) {
            // Next rate, or back to the viewfinder when none is left (see plansFor).
            if (hsPlans(c).isNotEmpty()) toast("${p.video?.captureFps?.toInt()} fps did not start, trying a lower rate")
            hsKeep = true
        }
        restart(Switching.MODE, "plan '${p.label}' gave no frames")
    }

    // =====================================================================================================
    // Dual view
    // =====================================================================================================

    /** What can be the second picture beside the camera of this side: the other side, or another of its lenses. */
    internal fun dualSources(g: FacingGroup): List<DualSource> {
        val main = g.primary.cam
        val out = ArrayList<DualSource>()
        val other = (if (g.front) catalog.back else catalog.front)?.primary?.cam
        if (other != null && other.id != main.id) {
            // Phones say which cameras run together; the fine-tune switch tries it where they say nothing.
            val promised = Build.VERSION.SDK_INT >= 30 &&
                runCatching { catalog.manager.concurrentCameraIds.any { main.id in it && other.id in it } }.getOrDefault(false)
            if (promised || prefs[P.dualTry]) out += DualSource("other", if (g.front) "Back" else "Front", other, null)
        }
        if (Build.VERSION.SDK_INT >= 28 && main.physicalIds.size >= 2) {
            val first = g.stops.firstOrNull { abs(it.zoom - 1f) < 0.01f }?.camId
            if (first != null) {
                for (l in g.lenses) {
                    if (l.behind == main.id && l.reach == Reach.ZOOM && l.cam.id != first) {
                        out += DualSource("lens:${l.cam.id}", if (l.role == Role.MAIN) "Main" else "${l.role.label} ${LensStop(l.ratio, LensKind.MAIN).label}×", main, l.cam.id)
                    }
                }
            }
        }
        return out
    }

    private fun openDual(g: FacingGroup, modes: List<Mode>, stripCount: Int) {
        val tex = texture ?: return
        closeCamera()
        val sources = dualSources(g)
        val src = sources.firstOrNull { it.key == prefs[P.dualSource] } ?: sources.firstOrNull()
        if (src == null) {
            mode = Mode.PHOTO
            h.post { if (resumed && device == null) restart(Switching.MODE, "nothing for a dual view") }
            return
        }
        val main = g.primary
        val layout = if (prefs[P.dualLayout] == "split") GlCompositor.SPLIT else GlCompositor.PIP
        val canvas = dual.canvasFor(main.cam, layout)
        zoomDevice = main
        cam = main.cam
        group = g
        soloCamera = false
        plans = emptyList()
        plan = null
        lockVia = null
        // Two lenses of one camera each show all they see; with two cameras the first one zooms.
        val fixed = src.lens != null
        zoom = if (fixed) 1f else zoom.coerceIn(main.minDisplay, main.maxDisplay)
        val first = g.stops.firstOrNull { abs(it.zoom - 1f) < 0.01f }?.camId
        val ps: Surface
        synchronized(bufferLock) {
            bufferSize = canvas
            tex.setDefaultBufferSize(canvas.width, canvas.height)
            ps = previewSurface ?: Surface(tex).also { previewSurface = it }
        }
        _state.update { old ->
            CamState(
                switching = old.switching, mode = mode, modes = modes, stripCount = stripCount, front = g.front,
                canFlip = catalog.back != null && catalog.front != null, camId = main.cam.id,
                zoom = zoom, zoomMin = if (fixed) 1f else main.minDisplay, zoomMax = if (fixed) 1f else main.maxDisplay,
                stops = if (fixed) emptyList() else g.stops.filter { it.zoom >= main.minDisplay - 0.005f && it.zoom <= main.maxDisplay + 0.005f },
                zoomLocked = fixed, previewSize = Size(canvas.height, canvas.width), sensorOrientation = 90,
                thumb = old.thumb, lastUri = old.lastUri, lastIsVideo = old.lastIsVideo, processing = old.processing,
                videoRates = listOf(30), videoRate = 30,
                infoLine = "${canvas.width}x${canvas.height} · " + if (fixed) "two lenses" else "two cameras", engine = "",
                dualSources = sources.map { it.key to it.label }, dualSource = src.key, dualLayout = if (layout == GlCompositor.SPLIT) "split" else "pip",
            )
        }
        FLog.i(TAG, "Opening the dual view: camera ${main.cam.id} with ${src.key} (${src.label}), layout ${prefs[P.dualLayout]}, zoom $zoom")
        dual.setLayout(layout, dualSwapped, dualCorner)
        dual.start(ps, main.cam, src, first, layout, dualSwapped)
    }

    internal fun dualReady() {
        if (mode != Mode.DUAL) return
        _state.update { it.copy(ready = true, switching = Switching.NONE) }
    }

    internal fun dualRecording(on: Boolean, uri: Uri?) {
        recordingActive = on
        if (prefs[P.shutterSound]) runCatching { sound.play(if (on) MediaActionSound.START_VIDEO_RECORDING else MediaActionSound.STOP_VIDEO_RECORDING) }
        _state.update { it.copy(recording = on, paused = false, recordStart = if (on) SystemClock.elapsedRealtime() else it.recordStart) }
        if (on) return
        if (uri != null) {
            io.post {
                val thumb = saver.thumbnail(uri)
                _state.update { it.copy(thumb = thumb ?: it.thumb, lastUri = uri, lastIsVideo = true) }
            }
        } else {
            toast("Video was not saved")
        }
    }

    internal fun dualCapturing(n: Int) = _state.update { it.copy(capturing = max(0, it.capturing + n)) }

    internal fun dualSaved(uri: Uri, thumb: android.graphics.Bitmap?) {
        _state.update { it.copy(thumb = thumb ?: it.thumb, lastUri = uri, lastIsVideo = false) }
    }

    /** The two cameras did not run together: say so and go back to one. */
    internal fun dualFailed(why: String) = h.post {
        if (mode != Mode.DUAL) return@post
        toast("This phone does not run these two cameras together")
        FLog.w(TAG, "Dual view given up ($why): back to Photo")
        mode = Mode.PHOTO
        prefs[P.lastMode] = mode.name
        restart(Switching.MODE, "dual view not possible")
    }

    /** Dual view: the two pictures change places. */
    fun dualSwap() = h.post {
        if (mode != Mode.DUAL) return@post
        dualSwapped = !dualSwapped
        dual.setLayout(if (prefs[P.dualLayout] == "split") GlCompositor.SPLIT else GlCompositor.PIP, dualSwapped, dualCorner)
    }

    /** Dual view: the small picture moves to the next corner. */
    fun dualNextCorner() = h.post {
        if (mode != Mode.DUAL) return@post
        dualCorner = (dualCorner + 1) % 4
        dual.setLayout(if (prefs[P.dualLayout] == "split") GlCompositor.SPLIT else GlCompositor.PIP, dualSwapped, dualCorner)
    }

    /** Dual view: a photo of both pictures as they are shown. */
    fun dualPhoto() = h.post { dualShot() }

    private fun dualShot() {
        if (mode != Mode.DUAL || !_state.value.ready) return
        playShutter()
        dual.photo()
    }

    /** [keep]: the camera itself stays open for the session that follows; everything else is wound down. */
    internal fun closeCamera(keep: Boolean = false) {
        if (dual.running) {
            dual.stop()
            recordingActive = false
        }
        if (device != null || session != null || ext != null) {
            FLog.d(
                TAG,
                "${if (keep) "Ending the session on" else "Closing"} camera ${device?.id}: plan='${plan?.label}' frames=$frames (all sessions $totalFrames) failed=$failedFrames " +
                    "lost buffers=$lostBuffers, session lived ${if (sessionStart != 0L) SystemClock.elapsedRealtime() - sessionStart else 0} ms, " +
                    "recording=$recordingActive capturing=${_state.value.capturing}",
            )
        }
        gen++
        h.removeCallbacks(zoomSettled)
        failedFrames = 0
        lostBuffers = 0
        lastFrameAt = 0L
        lastRepeating = ""
        zoomSent = null
        pump.reset()
        h.removeCallbacks(pumpTick)
        lastPhysical = null
        lastAf = -1
        lastAe = -1
        extResult = null
        cancelZoomAnim()
        if (recordingActive) stopRecording(silent = hsKeep, fromClose = true)
        if (!hsKeep) hsRecord = false
        hsKeep = false
        still.abort()
        val d = device
        val old = session
        if (!keep) device = null
        session = null
        val e = ext
        ext = null
        lastResult = null
        frames = 0
        sessionStart = 0L
        _live.value = Live()
        h.removeCallbacks(watchdog)
        if (Build.VERSION.SDK_INT >= 31) runCatching { e?.close() }
        if (keep && d != null) {
            // The session ends when the next one is configured; until then its streams keep their surfaces.
            runCatching { old?.stopRepeating() }
            retire()
        } else {
            if (d != null) {
                val t0 = SystemClock.elapsedRealtime()
                runCatching { d.close() }
                FLog.d(TAG, "Camera ${d.id} closed in ${SystemClock.elapsedRealtime() - t0} ms")
            }
            h.removeCallbacks(dropRetired)
            dropRetired.run()
            releaseReaders()
            recorder.releaseSurface()
        }
        analyzer.clear()
        _pano.value = null
        _state.update { it.copy(ready = false, recording = false, paused = false, capturing = 0, burst = 0, focus = null, interval = false, longRunning = false, panoFast = false) }
    }

    private fun releaseReaders() {
        dropStage(later = false)
        motionRing?.close()
        motionRing = null
        for (r in listOf(stillReader, rawReader, stackReader, analysisReader, postReader)) runCatching { r?.close() }
        postReader = null
        stillReader = null
        rawReader = null
        stackReader = null
        analysisReader = null
    }

    // =====================================================================================================
    // Session
    // =====================================================================================================

    private fun createSession(idx: Int) {
        val d = device ?: return
        val c = cam ?: return
        val tex = texture ?: return
        if (idx >= plans.size && hsRecord) {
            // Every remaining high speed configuration was refused: back to the viewfinder.
            FLog.w(TAG, "Every high speed plan was refused on camera ${c.id}: back to the viewfinder session")
            for (q in plans) badPlans += planKey(c, q)
            hsKeep = true
            restart(Switching.MODE, "no high speed plan left")
            return
        }
        if (idx >= plans.size && lensDidNotOpen(c, "no session configuration worked")) return
        if (idx >= plans.size && pickId == c.id) {
            // A camera from the list that turns out not to work: back to the lenses instead of an error screen.
            FLog.w(TAG, "Camera ${c.id} from the camera list rejected every stream configuration: back to the zoom range")
            toast("Camera ${c.id} does not work with this app")
            pickId = null
            restart(Switching.LENS, "picked camera unusable")
            return
        }
        if (idx >= plans.size) {
            FLog.e(TAG, "No session configuration worked on camera ${c.id}")
            fail("This camera rejected every stream configuration")
            return
        }
        val p = plans[idx]
        plan = p
        wideActive = false
        releaseReaders()
        recorder.releaseSurface()
        FLog.i(TAG, "Session plan ${idx + 1}/${plans.size}: $p")
        val myGen = gen
        frames = 0
        sessionStart = SystemClock.elapsedRealtime()
        h.removeCallbacks(watchdog)
        // The last plan gets all the time there is; one with a way back is given up sooner.
        h.postDelayed(watchdog, if (p.highSpeed) 3000L else if (idx < plans.size - 1) 5000L else 8000L)
        try {
            // TextureView resets the buffer size to the view size whenever it is laid out. The view re-applies
            // [bufferSize] after that (PreviewTextureView); the lock keeps the two from interleaving while the
            // camera reads the surface size during configuration.
            synchronized(bufferLock) {
            // Horizon lock and auto framing: the camera streams into a drawing that shows and records a cut of it.
            val canvas = if (p.framed && p.video != null) {
                if (c.orientation % 180 != 0) Size(p.video.size.height, p.video.size.width) else p.video.size
            } else {
                null
            }
            val shown = canvas ?: p.preview
            bufferSize = shown
            tex.setDefaultBufferSize(shown.width, shown.height)
            val screen = previewSurface ?: Surface(tex).also { previewSurface = it }
            val ps = if (canvas == null) {
                screen
            } else {
                startStage(c, p, screen, canvas) ?: run {
                    FLog.w(TAG, "Plan '${p.label}': the drawing for horizon lock and framing did not start")
                    badPlans += planKey(c, p)
                    h.removeCallbacks(watchdog)
                    createSession(idx + 1)
                    return
                }
            }
            _state.update {
                it.copy(
                    previewSize = p.preview, infoLine = Sizes.infoLine(this, c, p) + if (wideColor(c, p)) " · P3" else "", engine = Sizes.engine(this, p),
                    zoomLocked = p.extension >= 0 && !extZoomSupported(c, p.extension),
                    vendor = p.extension, progress = -1, wideColor = wideColor(c, p),
                    strengthName = if (p.extension >= 0) strengthName(c, p.extension) else null,
                    strength = if (p.extension >= 0) prefs[strengthPref(p.extension)] else -1,
                )
            }
            if (rawStop != null && p.rawSize == null) {
                // The lens runs, but only on a layout without RAW: not what it was opened for.
                h.post { if (myGen == gen) rawRefused("only plan '${p.label}' without RAW worked there") }
            }
            val g = group
            if (g != null && !soloCamera) {
                // A fallback plan can allow more lenses than the one that was tried first.
                val w = zoomWindow(g, p)
                val reach = reachTop(g, w.endInclusive, p)
                deviceTop = if (reach > (zoomDevice?.maxDisplay ?: reach) + 0.001f && !mode.video) zoomDevice?.maxDisplay ?: 0f else 0f
                _state.update { it.copy(zoomMin = max(w.start, lockFloor()), zoomMax = reach, deviceTop = deviceTop, stops = stopsFor(g, w)) }
            }
            if (p.extension >= 0) {
                createExtensionSession(d, c, p, ps, idx, myGen)
                return
            }
            val outs = ArrayList<OutputConfiguration>()
            val streams = ArrayList<String>()
            hdrProfile = if (Build.VERSION.SDK_INT >= 33) p.video?.hdr ?: 0L else 0L
            outs += OutputConfiguration(ps).also { if (hdrProfile != 0L && Build.VERSION.SDK_INT >= 33) it.dynamicRangeProfile = hdrProfile }
            streams += "viewfinder ${Dbg.size(p.preview)}" + if (hdrProfile != 0L) " ${Hdr.name(hdrProfile)} (profile $hdrProfile)" else ""
            if (p.stillSize != null) {
                val r = ImageReader.newInstance(p.stillSize.width, p.stillSize.height, p.stillFormat, 6)
                r.setOnImageAvailableListener({ still.onStillImage(it) }, io)
                stillReader = r
                outs += maxRes(OutputConfiguration(r.surface), p.stillMaxRes)
                streams += "still ${Dbg.format(p.stillFormat)} ${Dbg.size(p.stillSize)}" + if (p.stillMaxRes) " max-res" else ""
            }
            if (p.rawSize != null) {
                val r = ImageReader.newInstance(p.rawSize.width, p.rawSize.height, ImageFormat.RAW_SENSOR, 4)
                r.setOnImageAvailableListener({ still.onRawImage(it) }, io)
                rawReader = r
                outs += maxRes(OutputConfiguration(r.surface), p.rawMaxRes)
                streams += "raw ${Dbg.size(p.rawSize)}" + if (p.rawMaxRes) " max-res" else ""
            }
            if (p.stackSize != null) {
                val r = ImageReader.newInstance(p.stackSize.width, p.stackSize.height, ImageFormat.YUV_420_888, 3)
                r.setOnImageAvailableListener({ still.onStackImage(it) }, io)
                stackReader = r
                outs += OutputConfiguration(r.surface)
                streams += "stack YUV ${Dbg.size(p.stackSize)}"
            }
            if (p.analysis != null) {
                val r = ImageReader.newInstance(p.analysis.width, p.analysis.height, ImageFormat.YUV_420_888, 2)
                val ring = if (Sizes.motionOn(this, mode) && p.stillFormat == ImageFormat.JPEG && p.extension < 0 && MotionRing.fits(p.analysis)) {
                    MotionRing(p.analysis, app.cacheDir).takeIf { it.start() }
                } else {
                    null
                }
                motionRing = ring
                r.setOnImageAvailableListener({ reader ->
                    val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    try {
                        ring?.feed(img)
                        if (analyzer.active) analyzer.analyze(img)
                    } catch (t: Throwable) {
                        FLog.v(TAG, "analysis: $t")
                    } finally {
                        img.close()
                    }
                }, an)
                analysisReader = r
                outs += OutputConfiguration(r.surface)
                streams += "analysis YUV ${Dbg.size(p.analysis)}"
            }
            if (p.video != null) {
                val rs = recorder.prepareSurface(p.video)
                if (p.framed) {
                    streams += "(encoder ${p.video.describe()} fed by the drawing)"
                } else {
                    outs += OutputConfiguration(rs).also { if (hdrProfile != 0L && Build.VERSION.SDK_INT >= 33) it.dynamicRangeProfile = hdrProfile }
                    streams += "encoder ${p.video.describe()}"
                }
            }
            val via = lockVia?.takeIf { Build.VERSION.SDK_INT >= 28 && !p.highSpeed }
            if (via != null && Build.VERSION.SDK_INT >= 28) {
                // Every stream from the held lens: the camera no longer picks the lens by zoom.
                outs.forEach { it.setPhysicalCameraId(via) }
                streams += "all from lens $via"
            }
            FLog.i(TAG, "${if (p.highSpeed) "High speed" else "Regular"} session with ${streams.size} stream(s): " + streams.joinToString("; "))
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (myGen != gen) return
                    FLog.d(TAG, "Session configured in ${SystemClock.elapsedRealtime() - sessionStart} ms")
                    session = s
                    frames = 0
                    if (p.highSpeed && !startRecording(fromSession = true)) {
                        FLog.w(TAG, "The recorder did not start on high speed plan '${p.label}'")
                        badPlans += planKey(c, p)
                        hsKeep = true
                        restart(Switching.MODE, "recorder did not start on '${p.label}'")
                        return
                    }
                    fpsSince = 0
                    rateMeter.reset()
                    rateSettled = false
                    rateHeld = null
                    updateRepeating()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (myGen != gen) return
                    FLog.w(
                        TAG,
                        "Session plan ${idx + 1} rejected by the camera after ${SystemClock.elapsedRealtime() - sessionStart} ms: ${p.label} " +
                            "(${streams.joinToString("; ")})",
                    )
                    if (wideActive) {
                        wideFailed(c, idx, "session refused")
                        return
                    }
                    if (softFailed("session refused")) return
                    if (via != null) {
                        lockFailed("session refused")
                        return
                    }
                    if (idx < plans.size - 1) {
                        badPlans += planKey(c, p)
                        learned.failed(planKey(c, p))
                    }
                    createSession(idx + 1)
                }

                override fun onActive(s: CameraCaptureSession) {
                    if (myGen == gen) FLog.d(TAG, "Session is processing requests")
                }

                override fun onReady(s: CameraCaptureSession) {
                    if (myGen == gen) FLog.d(TAG, "Session is idle (no request pending)")
                }

                override fun onClosed(s: CameraCaptureSession) {
                    FLog.d(TAG, "Session of plan '${p.label}' is closed")
                    // On a camera that stays open this is the session before: its surfaces are free now.
                    if (s !== session && device != null) {
                        h.removeCallbacks(dropRetired)
                        dropRetired.run()
                    }
                }
            }
            // Fetch the record template while the HAL is idle; asking for it right after a high speed
            // configuration has been seen to block for seconds (MT6991).
            if (p.highSpeed) runCatching { FLog.timed(TAG, "createCaptureRequest(RECORD) ahead of the high speed session") { d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD) } }
            if (Build.VERSION.SDK_INT >= 28) {
                val type = if (p.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else p.recipe?.sessionType ?: SessionConfiguration.SESSION_REGULAR
                if (p.recipe != null) FLog.i(TAG, "Plan '${p.label}' goes the ${p.recipe.maker} way '${p.recipe.id}' (session type $type)")
                val cfg = SessionConfiguration(type, outs, camExecutor, cb)
                wideActive = wideColor(c, p)
                if (wideActive && Build.VERSION.SDK_INT >= 34) {
                    cfg.setColorSpace(android.graphics.ColorSpace.Named.DISPLAY_P3)
                    streams += "all in Display P3"
                    FLog.i(TAG, "Plan '${p.label}': every stream in Display P3 (the camera does ${c.p3Formats.sorted().joinToString { Dbg.format(it) }} in it)")
                }
                // High speed sessions get no session parameters: the HAL picks the sensor mode from the streams,
                // and extra keys there have been seen to stall it (MT6991).
                if (!p.highSpeed) runCatching {
                    val b = d.createCaptureRequest(if (p.video != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                    applyCommon(b, c, p, forStill = false)
                    applySessionTags(b)
                    p.recipe?.let { VendorTags.apply(b, it.sessionTags) }
                    val params = b.build()
                    cfg.sessionParameters = params
                    FLog.d(TAG, "Session parameters: " + Dbg.request(params))
                }.onFailure { FLog.w(TAG, "Session parameters were not set", it) }
                // Ask before trying: a layout the camera says no to costs nothing this way.
                if (Build.VERSION.SDK_INT >= 29 && !p.highSpeed && p.recipe == null && idx < plans.size - 1 && !compat && prefs[P.supportCheck]) {
                    val answer = runCatching { d.isSessionConfigurationSupported(cfg) }
                    if (answer.getOrNull() == false && wideActive) {
                        wideFailed(c, idx, "the camera says it cannot do plan '${p.label}' that way")
                        return
                    }
                    if (answer.getOrNull() == false && via != null) {
                        lockFailed("the camera says it cannot")
                        return
                    }
                    if (answer.getOrNull() == false) {
                        FLog.i(TAG, "The camera says it cannot do plan '${p.label}' (${streams.joinToString("; ")}): on to the next")
                        badPlans += planKey(c, p)
                        learned.failed(planKey(c, p))
                        createSession(idx + 1)
                        return
                    }
                    answer.exceptionOrNull()?.let { FLog.d(TAG, "The camera does not say whether it can do plan '${p.label}': $it") }
                }
                FLog.timed(TAG, "createCaptureSession") { d.createCaptureSession(cfg) }
            } else if (p.highSpeed) {
                @Suppress("DEPRECATION")
                d.createConstrainedHighSpeedCaptureSession(outs.mapNotNull { it.surface }, cb, h)
            } else {
                @Suppress("DEPRECATION")
                d.createCaptureSessionByOutputConfigurations(outs, cb, h)
            }
            }
        } catch (e: Throwable) {
            FLog.w(TAG, "Session plan ${idx + 1} failed after ${SystemClock.elapsedRealtime() - sessionStart} ms: ${p.label}", e)
            if (myGen == gen && device != null && softFailed("session failed: $e")) return
            if (myGen == gen && device != null && lockVia != null) lockFailed("session failed: $e")
            else if (myGen == gen && device != null) createSession(idx + 1)
        }
    }

    private fun maxRes(o: OutputConfiguration, on: Boolean): OutputConfiguration {
        if (on && Build.VERSION.SDK_INT >= 31) o.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        return o
    }

    private fun extZoomSupported(c: CamInfo, e: Int): Boolean = Build.VERSION.SDK_INT >= 33 && CaptureRequest.CONTROL_ZOOM_RATIO in extKeys(c, e)

    /** What the maker's strength control is called for an extension; null where it has none worth showing. */
    private fun strengthName(c: CamInfo, e: Int): String? {
        if (Build.VERSION.SDK_INT < 34 || CaptureRequest.EXTENSION_STRENGTH !in extKeys(c, e)) return null
        return when (e) {
            CameraExtensionCharacteristics.EXTENSION_BOKEH -> "Blur"
            CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "Retouch"
            else -> null
        }
    }

    private fun strengthPref(e: Int) = if (e == CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH) P.retouchStrength else P.bokehStrength

    /** Sets the maker's strength control (blur, retouch), 0..100, or hands it back to the phone with -1. */
    fun setStrength(v: Int) = h.post {
        val e = plan?.extension ?: return@post
        if (e < 0) return@post
        prefs[strengthPref(e)] = v.coerceIn(-1, 100)
        _state.update { it.copy(strength = v.coerceIn(-1, 100)) }
        updateRepeating()
    }

    /**
     * What a request in a maker's extension session may carry: only the keys the extension says it takes.
     * Zoom, exposure compensation, flash, the touched spot and the strength of the effect.
     */
    internal fun applyExtension(b: CaptureRequest.Builder, c: CamInfo, p: Plan, forStill: Boolean) {
        val keys = extKeys(c, p.extension)
        if (extZoomSupported(c, p.extension)) applyZoomTo(b, c)
        if (CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION in keys && (c.evRange.upper != 0 || c.evRange.lower != 0)) {
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        }
        if (c.hasFlash && CaptureRequest.CONTROL_AE_MODE in keys && CaptureRequest.FLASH_MODE in keys) {
            // The maker's night mode gathers light over time: a flash would only spoil it. The torch stays a choice.
            val flash = prefs[P.flash].let { if (p.extension == CameraExtensionCharacteristics.EXTENSION_NIGHT && it != "torch") "off" else it }
            val aeMode = when {
                flash == "auto" && c.aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH) -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                flash == "on" && c.aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH) -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.FLASH_MODE, if (flash == "torch") CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        }
        if (tapActive) {
            if (CaptureRequest.CONTROL_AF_MODE in keys && c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            }
            afRegion?.let { if (c.maxAfRegions > 0 && CaptureRequest.CONTROL_AF_REGIONS in keys) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
            aeRegion?.let { if (c.maxAeRegions > 0 && CaptureRequest.CONTROL_AE_REGIONS in keys) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
        }
        if (Build.VERSION.SDK_INT >= 34 && strengthName(c, p.extension) != null) {
            prefs[strengthPref(p.extension)].let { if (it >= 0) b.set(CaptureRequest.EXTENSION_STRENGTH, it.coerceIn(0, 100)) }
        }
        if (forStill && prefs[P.location] && CaptureRequest.JPEG_GPS_LOCATION in keys) location.current()?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
    }

    private fun createExtensionSession(d: CameraDevice, c: CamInfo, p: Plan, ps: Surface, idx: Int, myGen: Int) {
        if (Build.VERSION.SDK_INT < 31 || p.stillSize == null) {
            FLog.w(TAG, "Extension plan '${p.label}' cannot be used (API ${Build.VERSION.SDK_INT}, still size ${p.stillSize})")
            createSession(idx + 1)
            return
        }
        FLog.i(
            TAG,
            "Vendor extension session ${Dbg.extension(p.extension)}: viewfinder ${Dbg.size(p.preview)}; still JPEG ${Dbg.size(p.stillSize)}; " +
                "zoom ${if (extZoomSupported(c, p.extension)) "supported" else "not supported"}",
        )
        val r = ImageReader.newInstance(p.stillSize.width, p.stillSize.height, ImageFormat.JPEG, 3)
        r.setOnImageAvailableListener({ still.onStillImage(it) }, io)
        stillReader = r
        // A quick small picture ahead of the finished one, where the maker's processing hands one out (Android 14).
        var postview: OutputConfiguration? = null
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                val ec = catalog.manager.getCameraExtensionCharacteristics(c.id)
                if (ec.isPostviewAvailable(p.extension)) {
                    val sizes = ec.getPostviewSupportedSizes(p.extension, p.stillSize, ImageFormat.JPEG)
                    val size = sizes.filter { it.width <= 2048 && it.height <= 2048 }.maxByOrNull { it.width.toLong() * it.height }
                        ?: sizes.minByOrNull { it.width.toLong() * it.height }
                    if (size != null) {
                        val pr = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
                        pr.setOnImageAvailableListener({ still.onPostview(it) }, io)
                        postReader = pr
                        postview = OutputConfiguration(pr.surface)
                        FLog.i(TAG, "Postview of ${Dbg.extension(p.extension)}: JPEG ${Dbg.size(size)}")
                    }
                }
                FLog.d(
                    TAG,
                    "${Dbg.extension(p.extension)}: progress reports ${if (ec.isCaptureProcessProgressAvailable(p.extension)) "yes" else "no"}, " +
                        "expected time for this size ${runCatching { ec.getEstimatedCaptureLatencyRangeMillis(p.extension, p.stillSize, ImageFormat.JPEG) }.getOrNull() ?: "not said"} ms, " +
                        "zoom range ${extZoomRange(c, p.extension) ?: "not said"}",
                )
            }.onFailure { FLog.w(TAG, "Postview of ${Dbg.extension(p.extension)} could not be set up: $it") }
        }
        val cfg = ExtensionSessionConfiguration(
            p.extension,
            listOf(OutputConfiguration(ps), OutputConfiguration(r.surface)),
            camExecutor,
            object : CameraExtensionSession.StateCallback() {
                override fun onConfigured(s: CameraExtensionSession) {
                    if (myGen != gen) {
                        runCatching { s.close() }
                        return
                    }
                    FLog.d(TAG, "Extension session configured in ${SystemClock.elapsedRealtime() - sessionStart} ms")
                    ext = s
                    frames = 0
                    updateRepeating()
                }

                override fun onConfigureFailed(s: CameraExtensionSession) {
                    if (myGen != gen) return
                    FLog.w(
                        TAG,
                        "Extension ${Dbg.extension(p.extension)} rejected on camera ${c.id} after ${SystemClock.elapsedRealtime() - sessionStart} ms",
                    )
                    createSession(idx + 1)
                }

                override fun onClosed(s: CameraExtensionSession) {
                    FLog.d(TAG, "Extension session ${Dbg.extension(p.extension)} is closed")
                }
            },
        )
        if (Build.VERSION.SDK_INT >= 34) postview?.let { cfg.postviewOutputConfiguration = it }
        FLog.timed(TAG, "createExtensionSession") { d.createExtensionSession(cfg) }
    }

    // =====================================================================================================
    // Requests
    // =====================================================================================================

    /**
     * A high speed session hands its capture callbacks the plain session it wraps, not itself, so comparing with
     * [session] would throw every result away (no frame count, black viewfinder, "no frames" although it records).
     */
    private var hsSeen = 0

    private fun mine(s: CameraCaptureSession) = s === session || session is CameraConstrainedHighSpeedCaptureSession

    internal val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            // The first frame of the newest request: a zoom value that waited behind it can go out.
            if (request === zoomSent && mine(s)) {
                zoomSent = null
                if (pump.arrived(SystemClock.elapsedRealtime())) {
                    h.removeCallbacks(pumpTick)
                    updateRepeating()
                }
            }
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (!mine(s)) return
            // High speed: up to 240 results a second; every frame is counted, one in eight is looked at.
            if (session is CameraConstrainedHighSpeedCaptureSession && (hsSeen++ and 7) != 0) {
                onFrame()
                return
            }
            onPreviewResult(result)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (!mine(s)) return
            failedFrames++
            if (failedFrames <= 5 || failedFrames % 100 == 0) {
                FLog.w(TAG, "Viewfinder frame ${failure.frameNumber} failed: ${Dbg.failure(failure.reason)} ($failedFrames so far in this session)")
            }
        }

        override fun onCaptureBufferLost(s: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            if (!mine(s)) return
            lostBuffers++
            if (lostBuffers <= 5 || lostBuffers % 100 == 0) {
                FLog.w(TAG, "Frame $frameNumber: buffer for the ${surfaceName(target)} stream was lost ($lostBuffers so far in this session)")
            }
        }

        override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
            if (s === session) FLog.d(TAG, "Repeating sequence $sequenceId aborted")
        }
    }

    private fun surfaceName(s: Surface): String = when {
        s === previewSurface || s === stageInput -> "viewfinder"
        s === recorder.surface -> "encoder"
        s === analysisReader?.surface -> "analysis"
        s === stillReader?.surface -> "still"
        s === rawReader?.surface -> "raw"
        s === stackReader?.surface -> "stack"
        else -> "unknown"
    }

    /** Logs the repeating request when it differs from the one before (zoom aside: that has its own line). */
    private fun logRepeating(what: String, req: CaptureRequest) {
        val text = what + ": " + Dbg.request(req, zoom = false)
        if (text == lastRepeating) return
        lastRepeating = text
        FLog.d(TAG, "Repeating request, $text")
    }

    /** (Re)sends the repeating request with the current settings. Cheap; called on every control change. */
    internal fun updateRepeating() {
        val d = device ?: return
        val c = cam ?: return
        val p = plan ?: return
        val ps = viewTarget ?: return
        try {
            val e = ext
            if (e != null && Build.VERSION.SDK_INT >= 31) {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(ps)
                applyExtension(b, c, p, forStill = false)
                val req = b.build()
                logRepeating("extension ${Dbg.extension(p.extension)} -> viewfinder", req)
                e.setRepeatingRequest(req, camExecutor, object : CameraExtensionSession.ExtensionCaptureCallback() {
                    override fun onCaptureStarted(s: CameraExtensionSession, request: CaptureRequest, timestamp: Long) {
                        if (s === ext) onFrame()
                    }

                    override fun onCaptureResultAvailable(s: CameraExtensionSession, request: CaptureRequest, result: TotalCaptureResult) {
                        if (s !== ext) return
                        extResult = result
                        result.get(CaptureResult.CONTROL_AF_STATE)?.let { trackTapFocus(it, result) }
                        // Where the maker's night mode tells its exposure, Night that came on by itself can also go back.
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                        val t = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        if (iso != null && t != null) h.post { if (s === ext) watchLight(iso, t) }
                    }

                    override fun onCaptureFailed(s: CameraExtensionSession, request: CaptureRequest) {
                        if (s !== ext) return
                        failedFrames++
                        if (failedFrames <= 5 || failedFrames % 100 == 0) FLog.w(TAG, "Extension viewfinder frame failed ($failedFrames so far in this session)")
                    }

                    override fun onCaptureSequenceAborted(s: CameraExtensionSession, sequenceId: Int) {
                        if (s === ext) FLog.d(TAG, "Extension repeating sequence $sequenceId aborted")
                    }
                })
                return
            }
            val s = session ?: return
            val b = d.createCaptureRequest(if (p.video != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            if (!p.highSpeed) analysisReader?.let { b.addTarget(it.surface) }
            if (recordingActive && !p.framed) recorder.surface?.let { b.addTarget(it) }
            applyCommon(b, c, p, forStill = false)
            val req = b.build()
            val targets = "viewfinder" + (if (!p.highSpeed && analysisReader != null) "+analysis" else "") +
                (if (recordingActive && !p.framed && recorder.surface != null) "+encoder" else "")
            if (p.highSpeed && s is CameraConstrainedHighSpeedCaptureSession) {
                val list = FLog.timed(TAG, "createHighSpeedRequestList") { s.createHighSpeedRequestList(req) }
                logRepeating("high speed burst of ${list.size} (RECORD) -> $targets", req)
                s.setRepeatingBurst(list, previewCallback, h)
            } else {
                logRepeating("${if (p.video != null) "RECORD" else "PREVIEW"} -> $targets", req)
                zoomSent = req
                s.setRepeatingRequest(req, previewCallback, h)
            }
        } catch (e: Exception) {
            FLog.w(TAG, "setRepeatingRequest failed on plan '${p.label}'", e)
        }
    }

    private fun applySessionTags(b: CaptureRequest.Builder) {
        if (compat || !prefs[P.vendorTags]) return
        profile?.sessionTags(mode.scope)?.let { VendorTags.apply(b, it) }
    }

    /**
     * Every kind of panorama needs the rotation sensor, except the plain sweep, which can go by the picture alone.
     * In compatibility mode it is left out as well: one thing fewer that a phone can get wrong.
     */
    internal fun panoBySensor(): Boolean = motion.available && NativeProc.available && !compat

    override val panoSensor: Boolean get() = motion.available && NativeProc.available

    /** A panorama is being taken: its frames are placed by the lens as it is, so the zoom stays where it is. */
    private fun panoRunning(): Boolean = mode == Mode.PANORAMA && _state.value.longRunning

    /** How wide a whole sphere may be on this phone: its canvas and the finished picture are in memory together. */
    internal fun panoRound(): Int {
        val info = android.app.ActivityManager.MemoryInfo()
        runCatching { (app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(info) }
        val gb = info.totalMem / (1024f * 1024f * 1024f)
        val room = when {
            gb >= 7f -> 6000
            gb >= 3.5f -> 4800
            else -> 3600
        }
        val limit = prefs[P.limitPano]
        return if (limit > 0) minOf(room, limit) else room
    }

    private fun panoTypes(): List<PanoType> = if (panoBySensor()) PanoType.entries else listOf(PanoType.SWEEP)

    internal fun panoType(): PanoType = PanoType.of(prefs[P.panoType]).takeIf { it in panoTypes() } ?: PanoType.SWEEP

    fun setPanoType(t: PanoType) {
        if (_state.value.longRunning) return
        val before = panoFrame
        prefs[P.panoType] = t.id
        val p = plan
        _state.update { it.copy(panoType = panoType(), engine = if (p != null) Sizes.engine(this, p) else it.engine) }
        // A sweep is laid while the phone turns and wants small frames; the other kinds get larger ones.
        if (mode == Mode.PANORAMA && panoFrame != before && device != null) h.post { restart(Switching.MODE, "panorama frames of ${panoFrame.width}x${panoFrame.height}") }
    }

    /**
     * The focal length of a stream of [size] in units of its width, at the present zoom: from the lens' calibration
     * where the camera has one, else from its focal length and the size of its sensor. Good to a few percent.
     */
    internal fun focalRel(c: CamInfo, size: Size): Float {
        val a = c.activeArray
        var px = 0f
        if (Build.VERSION.SDK_INT >= 28) {
            c.chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.let { if (it.size >= 2 && it[0] > 0f && it[0].isFinite()) px = it[0] }
        }
        val sensor = c.sensorSize
        if (px <= 0f && c.focal > 0f && sensor != null && sensor.width > 0f) px = c.focal / sensor.width * c.pixelArray.width
        // Nothing to go by: a phone's main lens takes in about 68 degrees along the sensor's long side.
        if (px <= 0f) px = a.width() * 0.74f
        // The stream is cut from the middle of the sensor to its own shape, and from that by the zoom.
        val sensorRatio = a.width().toFloat() / a.height().coerceAtLeast(1)
        val ratio = size.width.toFloat() / size.height
        val across = if (ratio >= sensorRatio) a.width().toFloat() else a.height() * ratio
        return px / across.coerceAtLeast(1f) * deviceZoom(c)
    }

    /** Under what a lens' measured focal length is remembered: per camera and zoom, as each is another lens or crop. */
    internal fun lensKey(c: CamInfo): String = "lens:${c.id}:${Math.round(deviceZoom(c) * 10)}"

    internal fun deviceZoom(c: CamInfo): Float {
        val base = zoomDevice?.base ?: 1f
        return (zoom / base).coerceIn(c.zoomMin, c.zoomMax)
    }

    internal fun cropRegion(c: CamInfo, z: Float): Rect {
        val a = c.activeArray
        val w = (a.width() / z).toInt()
        val hh = (a.height() / z).toInt()
        val l = a.left + (a.width() - w) / 2
        val t = a.top + (a.height() - hh) / 2
        return Rect(l, t, l + w, t + hh)
    }

    internal fun applyZoomTo(b: CaptureRequest.Builder, c: CamInfo) {
        val z = deviceZoom(c)
        if (c.hasZoomRatio && Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else if (z > 1.001f) {
            b.set(CaptureRequest.SCALER_CROP_REGION, cropRegion(c, z))
        }
    }

    internal fun manualExposure(c: CamInfo) = proActive && c.manualSensor && pro.iso != null && pro.shutterNs != null

    private fun fpsRange(c: CamInfo, fps: Int, fixed: Boolean, unlisted: Boolean = false): Range<Int>? =
        Sizes.aeRange(c.fpsRanges.toList(), fps, fixed, unlisted)

    /** What was last written to the log about each effect, so that it is said once and not with every request. */
    private val effectTold = HashMap<String, String>()

    /** The makers' effects (background blur in video, skin smoothing) this camera lists the keys for, in this mode: one a place. */
    internal fun effectsFor(c: CamInfo): List<Recipe> {
        val scope = when {
            mode == Mode.VIDEO -> "video"
            mode == Mode.PORTRAIT -> "portrait"
            mode == Mode.PHOTO -> "photo"
            else -> return emptyList()
        }
        return catalog.recipes.filter {
            it.kind == Recipe.EFFECT && scope in it.modes && (it.facing.isEmpty() || (it.facing == "front") == c.isFront) && it.applies(c)
        }.distinctBy { it.slot }
    }

    /** A flat tone curve for grading afterwards: logarithmic, so highlights are held back and shadows are not crushed. */
    private fun flatCurve(points: Int): android.hardware.camera2.params.TonemapCurve {
        val n = points.coerceIn(2, 64)
        val a = FloatArray(n * 2)
        for (i in 0 until n) {
            val x = i / (n - 1f)
            a[i * 2] = x
            a[i * 2 + 1] = red.elevated.ossfocus.media.ViewLut.flatEncode(x)
        }
        return android.hardware.camera2.params.TonemapCurve(a, a, a)
    }

    /** Pro video records the flat picture: asked for, the camera takes a curve, and the video is not an HDR one. */
    private fun flatActive(c: CamInfo, p: Plan) =
        proActive && p.video != null && !p.video.tenBit && !p.highSpeed && c.curvePoints >= 8 && prefs[P.videoProfile] == "flat"

    /** The camera finds faces and the setting wants them marked: in the viewfinder, not in the fast or the document modes. */
    private fun faceMode(c: CamInfo): Int {
        if (compat || !prefs[P.faces] || mode == Mode.DOCUMENT || mode == Mode.MOON || mode == Mode.PANORAMA || mode == Mode.LONGEXP) return 0
        return when {
            c.faceModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL) -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
            c.faceModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
            else -> 0
        }
    }

    /** Cameras whose wide colour did not work in this run of the app. */
    private val noWide = HashSet<String>()
    private var wideActive = false

    /**
     * The photo of this layout can be in Display P3: asked for, the camera's own file is what gets saved (frames
     * the app merges itself carry no note of their colours), and the camera does every stream of the layout in it.
     */
    private fun wideColor(c: CamInfo, p: Plan): Boolean {
        if (Build.VERSION.SDK_INT < 34 || compat || !prefs[P.wideColor] || c.id in noWide || learned.skip("p3:${c.id}")) return false
        if (p.video != null || p.highSpeed || p.extension >= 0 || p.stackSize != null || p.stillSize == null || p.recipe != null) return false
        // Plain pixels for a PNG are taken in standard colours: the file says nothing else about them.
        if (p.stillFormat == ImageFormat.YUV_420_888) return false
        val f = c.p3Formats
        if (ImageFormat.PRIVATE !in f || p.stillFormat !in f) return false
        if (p.rawSize != null && ImageFormat.RAW_SENSOR !in f) return false
        if (p.analysis != null && ImageFormat.YUV_420_888 !in f) return false
        return true
    }

    /** Wide colour did not work with this camera: the same layout once more without it, and not again. */
    private fun wideFailed(c: CamInfo, idx: Int, why: String) {
        FLog.w(TAG, "Display P3 on camera ${c.id}: $why. The same layout without it")
        noWide += c.id
        learned.failed("p3:${c.id}")
        learned.failed("p3:${c.id}")
        wideActive = false
        createSession(idx)
    }

    /** Faces are asked for in the running session. */
    private var faceMarks = false
    private var facesSeen = 0

    /** Everything a preview frame and a still frame have in common. */
    internal fun applyCommon(b: CaptureRequest.Builder, c: CamInfo, p: Plan, forStill: Boolean) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        applyZoomTo(b, c)
        faceMode(c).let {
            faceMarks = it != 0 && !p.highSpeed
            if (faceMarks) b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it)
        }
        if (p.highSpeed) {
            // Constrained high speed: the template plus the few controls such sessions honour.
            val v = p.video ?: return
            if (c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (c.hasFlash) {
                b.set(CaptureRequest.FLASH_MODE, if (prefs[P.flash] != "off") CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
            }
            if (ev != 0) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            Sizes.highSpeedRange(c, v.size, v.captureFps?.toInt() ?: v.fps, recordingActive || p.hsFixed)
                ?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            // Filtering the mains' flicker means exposures of 1/100 or 1/120 s, which caps the frame rate there.
            if (prefs[P.antibanding] == "auto" && c.antibandingModes.contains(CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF)) {
                b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF)
            }
            return
        }

        // Focus
        val manualFocus = proActive && pro.focus != null && c.manualFocus
        // The moon is at infinity: no hunting on a dark sky.
        // So are the stars.
        val far = mode == Mode.MOON || astroOn(c)
        val snap = ((mode == Mode.STREET && prefs[P.streetSnap]) || far) && c.manualFocus && !tapActive
        when {
            snap -> {
                // Zone focus: everything from a couple of metres to infinity is sharp, no focusing delay.
                val hyper = c.chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE)?.takeIf { it > 0f } ?: 0.4f
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, if (far) 0f else hyper.coerceIn(0f, c.minFocusDistance))
            }
            manualFocus -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, pro.focus!!.coerceIn(0f, c.minFocusDistance))
            }
            // Following a thing that moves: the camera keeps focusing by itself, on the spot it is given.
            tapActive && !following && c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            p.video != null && c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        }
        if (tapActive) {
            afRegion?.let { if (c.maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
            aeRegion?.let { if (c.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
        } else if (c.maxAeRegions > 0) {
            // Metering preference: the phone's own pattern, the whole frame, or a small spot in the middle.
            // The moon: a small bright disc on black, so only the very middle is measured.
            when (if (mode == Mode.MOON) "moon" else prefs[P.metering]) {
                "moon" -> b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(regionAt(c, 0.5f, 0.5f, 0.04f)))
                "spot" -> b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(regionAt(c, 0.5f, 0.5f, 0.08f)))
                "average" -> b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(regionAt(c, 0.5f, 0.5f, 1f)))
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val modes = c.chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
            if (modes != null && modes.size > 1) {
                val want = when {
                    !prefs[P.distortion] -> CameraMetadata.DISTORTION_CORRECTION_MODE_OFF
                    forStill -> CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                    else -> CameraMetadata.DISTORTION_CORRECTION_MODE_FAST
                }
                if (modes.contains(want)) b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, want)
            }
        }

        // Exposure
        val flash = if (c.hasFlash) prefs[P.flash] else "off"
        val torch = c.hasFlash && (flash == "torch" || (p.video != null && flash != "off"))
        if (manualExposure(c)) {
            var iso = pro.iso!!
            var t = pro.shutterNs!!
            c.isoRange?.let { iso = iso.coerceIn(it.lower, it.upper) }
            c.exposureRange?.let { t = t.coerceIn(it.lower, it.upper) }
            if (!forStill && t > PREVIEW_MAX_EXPOSURE) {
                // Keep the viewfinder fluid: shorter exposure, the missing light added as gain where possible.
                val gain = t.toDouble() / PREVIEW_MAX_EXPOSURE
                iso = (iso * gain).toInt().coerceAtMost(c.isoRange?.upper ?: iso)
                t = PREVIEW_MAX_EXPOSURE
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(t, 33_333_333L))
            b.set(CaptureRequest.FLASH_MODE, if (torch || (forStill && flash == "on")) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        } else {
            val aeMode = when {
                // The camera's own brightening of dark scenes, for the viewfinder and video; it may slow the frame rate.
                !forStill && !torch && c.lowLightBoost && prefs[P.lowLight] && Build.VERSION.SDK_INT >= 35 ->
                    CameraMetadata.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY
                torch || p.video != null -> CameraMetadata.CONTROL_AE_MODE_ON
                flash == "auto" && c.aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH) -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                flash == "on" && c.aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH) -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.FLASH_MODE, if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
            if (c.evRange.upper != 0 || c.evRange.lower != 0) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            if (c.aeLock) b.set(CaptureRequest.CONTROL_AE_LOCK, aeLock)
        }
        // Torch brightness, where the phone has steps of it.
        if (Build.VERSION.SDK_INT >= 35 && c.torchMax > 1 && prefs[P.torchLevel] > 0 && b.get(CaptureRequest.FLASH_MODE) == CameraMetadata.FLASH_MODE_TORCH) {
            b.set(CaptureRequest.FLASH_STRENGTH_LEVEL, ((c.torchMax * prefs[P.torchLevel] + 99) / 100).coerceIn(1, c.torchMax))
        }
        if (flatActive(c, p)) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, flatCurve(c.curvePoints))
        } else if (shadows != 0 && tuneShadowsOk(c)) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, tuneCurve(c))
        }
        when (prefs[P.antibanding]) {
            "50" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
            "60" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
            "off" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF
            else -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
        }.let { if (c.antibandingModes.contains(it)) b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it) }

        // White balance
        val kelvin = if (proActive) pro.kelvin else null
        if (kelvin != null && c.manualPost && c.awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, WhiteBalance.gains(kelvin, c.chars))
            lastTransform?.let { b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
        } else if (!proActive && warmth != 0 && warmBase != null && tuneWarmthOk(c)) {
            // The warmth slider: the white balance the camera had found, with red and blue pushed apart.
            val g = warmBase!!
            val f = Tune.warmth(warmth)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g.red * f, g.greenEven, g.greenOdd, g.blue / f))
            lastTransform?.let { b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
        } else {
            val awb = if (proActive && c.awbModes.contains(pro.awbMode)) pro.awbMode else CameraMetadata.CONTROL_AWB_MODE_AUTO
            b.set(CaptureRequest.CONTROL_AWB_MODE, awb)
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, aeLock)
        }

        // Frame rate and stabilisation
        val v = p.video
        if (v != null) {
            val sensorFps = v.captureFps?.takeIf { p.highSpeed }?.toInt() ?: (if (mode == Mode.TIMELAPSE) 30 else v.fps)
            // Auto frame rate lets exposure drop the rate in dim light instead of raising the gain.
            // A plan with a rate above what the camera lists is only made where that rate was found or is on trial.
            val range = fpsRange(c, sensorFps, fixed = (recordingActive && !prefs[P.videoAutoFps]) || sensorFps > 30, unlisted = !p.highSpeed && mode == Mode.VIDEO)
            range?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (!p.highSpeed) {
                // Automatic: the strongest the camera has, which is the one that steadies the viewfinder too.
                // Android only promises viewfinder stabilisation up to 1920x1440; above that the plain one is used.
                val stab = prefs[P.videoStab].let { if (it == "auto") (if (v.size.width <= 1920 && v.size.height <= 1440) "preview" else "on") else it }
                when (stab) {
                    "off" -> {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                        if (c.oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
                            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                        }
                    }
                    "preview" -> if (Build.VERSION.SDK_INT >= 33 && c.eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
                    } else if (c.eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    }
                    else -> if (c.eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    } else if (c.oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                }
            }
        } else {
            if (!manualExposure(c)) fpsRange(c, 30, fixed = false)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (c.oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
        }
        if (p.rawSize != null) {
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        // Session keys go into every request with the value the session was made with: a request that
        // leaves one out makes the camera set the session up again, without it.
        if (!compat && prefs[P.vendorTags]) {
            profile?.sessionTags(mode.scope)?.let { VendorTags.apply(b, it) }
            profile?.requestTags(mode.scope)?.let { VendorTags.apply(b, it) }
            if (forStill) profile?.stillTags(mode.scope)?.let { VendorTags.apply(b, it) }
        }
        // Makers' effects that are switched on: their keys ride on every request.
        if (!compat && prefs[P.vendorTags] && !p.highSpeed && p.extension < 0) {
            for (r in effectsFor(c)) {
                val strength = prefs[P.effect(r.slot)]
                if (strength <= 0) continue
                val told = VendorTags.applyTold(b, r.effectTags(strength))
                val line = "${r.id} at $strength: " + told.joinToString(", ")
                if (!forStill && effectTold[r.slot] != line) {
                    effectTold[r.slot] = line
                    FLog.i(TAG, "Maker's effect $line")
                }
            }
        }
        p.recipe?.let {
            VendorTags.apply(b, it.sessionTags)
            VendorTags.apply(b, it.requestTags)
            if (forStill) VendorTags.apply(b, it.stillTags)
        }
    }

    // =====================================================================================================
    // Preview results
    // =====================================================================================================

    private fun onFrame() {
        frames++
        totalFrames++
        statsFrames++
        val now = SystemClock.elapsedRealtime()
        if (frames == 1) {
            FLog.i(TAG, "First frame after ${now - sessionStart} ms (plan '${plan?.label}')")
            lastStatsAt = now
            statsFrames = 0
            h.removeCallbacks(watchdog)
            _state.update { it.copy(ready = true, switching = Switching.NONE) }
            pendingZoom?.let {
                pendingZoom = null
                applyZoom(it, true)
            }
        } else if (lastFrameAt != 0L && now - lastFrameAt > STALL_MS) {
            // A multi-frame capture holds the sensor: the gap is expected then.
            val busy = _state.value.capturing > 0
            val text = "Viewfinder had no frame for ${now - lastFrameAt} ms (frame $frames, capturing=${_state.value.capturing})"
            if (busy) FLog.d(TAG, text) else FLog.w(TAG, text)
        }
        lastFrameAt = now
        if (now - lastStatsAt >= STATS_MS) {
            val fps = statsFrames * 1000f / (now - lastStatsAt)
            lastStatsAt = now
            statsFrames = 0
            val r = lastResult ?: extResult
            FLog.d(
                TAG,
                "Viewfinder ${"%.1f".format(fps)} fps, zoom ${"%.2f".format(zoom)}x, " + (r?.let { Dbg.result(it) } ?: "no result metadata") +
                    " | frames=$frames failed=$failedFrames lost=$lostBuffers",
            )
        }
    }

    /** The focus mark follows the scan a tap began. */
    private fun trackTapFocus(af: Int, r: CaptureResult) {
        val mark = _state.value.focus
        if (mark == null || mark.state != FocusMark.SCANNING || mark.id != focusSeq) return
        when (af) {
            CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> {
                FLog.i(TAG, "Tap focus: in focus after ${SystemClock.elapsedRealtime() - tapAt} ms at ${r.get(CaptureResult.LENS_FOCUS_DISTANCE)} dpt")
                _state.update { it.copy(focus = mark.copy(state = if (tapLock) FocusMark.LOCKED else FocusMark.OK)) }
            }
            CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> {
                FLog.i(TAG, "Tap focus: could not focus (${SystemClock.elapsedRealtime() - tapAt} ms)")
                _state.update { it.copy(focus = mark.copy(state = FocusMark.FAILED)) }
            }
        }
    }

    private fun onPreviewResult(r: TotalCaptureResult) {
        lastResult = r
        onFrame()
        if (r.get(CaptureResult.CONTROL_AWB_MODE) != CameraMetadata.CONTROL_AWB_MODE_OFF) {
            r.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { lastGains = it }
            r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastTransform = it }
        }
        if (r.get(CaptureResult.TONEMAP_MODE) != CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) r.get(CaptureResult.TONEMAP_CURVE)?.let { lastCurve = it }
        val af = r.get(CaptureResult.CONTROL_AF_STATE) ?: 0
        val ae = r.get(CaptureResult.CONTROL_AE_STATE) ?: 0
        if (af != lastAf || ae != lastAe) {
            // Focus and exposure state changes: always while the user or a capture waits for them, else only when verbose.
            if (lastAf >= 0 && (tapActive || _state.value.capturing > 0 || FLog.verbose)) {
                FLog.d(TAG, "3A: af ${Dbg.afState(lastAf)} -> ${Dbg.afState(af)}, ae ${Dbg.aeState(lastAe)} -> ${Dbg.aeState(ae)} (frame ${r.frameNumber})")
            }
            lastAf = af
            lastAe = ae
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val phys = r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            if (phys != lastPhysical) {
                FLog.i(TAG, "Lens behind camera ${cam?.id}: ${lastPhysical ?: "?"} -> $phys at ${"%.2f".format(zoom)}x")
                lastPhysical = phys
            }
        }
        if (FLog.verbose && SystemClock.elapsedRealtime() - lastVerboseAt >= 250) {
            lastVerboseAt = SystemClock.elapsedRealtime()
            FLog.v(TAG, "Viewfinder " + Dbg.result(r))
        }
        still.onPreviewState(af, ae)
        trackTapFocus(af, r)
        if (!rateSettled) {
            val ts = r.get(CaptureResult.SENSOR_TIMESTAMP)
            if (ts != null && rateMeter.frame(ts)) checkWonRate(rateMeter.fps)
        }
        if (recordingActive && mode == Mode.SLOWMO) {
            val ts = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            if (ts > recLastNs) {
                if (recFirstNs == 0L) recFirstNs = ts
                recLastNs = ts
                recFrames++
                if (recFrames % 60 == 0) {
                    val fps = (recFrames - 1) * 1e9f / (recLastNs - recFirstNs).coerceAtLeast(1)
                    _state.update { it.copy(slowFps = fps) }
                }
            }
        }
        fpsFrames++
        val now = SystemClock.elapsedRealtime()
        if (fpsSince == 0L) {
            fpsSince = now
            fpsFrames = 0
        }
        if (now - lastLiveAt >= 150) {
            lastLiveAt = now
            val fps = if (now - fpsSince >= 1000) {
                val f = fpsFrames * 1000f / (now - fpsSince)
                fpsSince = now
                fpsFrames = 0
                f
            } else {
                _live.value.fps
            }
            _live.value = Live(
                iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0,
                focusDiopters = r.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                aperture = r.get(CaptureResult.LENS_APERTURE) ?: 0f,
                physicalId = if (Build.VERSION.SDK_INT >= 29) r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null,
                afState = af, aeState = ae,
                awbState = r.get(CaptureResult.CONTROL_AWB_STATE) ?: 0,
                fps = fps,
                frameDurationNs = r.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0,
                flashNeeded = ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED,
                faces = (cam?.let { facesOf(it, r) } ?: emptyList()).also {
                    if (it.size != facesSeen) {
                        FLog.d(TAG, "Faces in view: ${it.size}" + (it.firstOrNull()?.let { f -> ", the first at %.2f,%.2f to %.2f,%.2f with ${f.eyes.size} eye(s) told".format(f.left, f.top, f.right, f.bottom) } ?: ""))
                        facesSeen = it.size
                    }
                },
                boosting = Build.VERSION.SDK_INT >= 35 && r.get(CaptureResult.CONTROL_LOW_LIGHT_BOOST_STATE) == CameraMetadata.CONTROL_LOW_LIGHT_BOOST_STATE_ACTIVE,
            )
            watchLight(_live.value.iso, _live.value.exposureNs)
        }
    }

    // =====================================================================================================
    // Zoom
    // =====================================================================================================

    private fun cancelZoomAnim() {
        zoomAnim?.let { h.removeCallbacks(it) }
        zoomAnim = null
    }

    private fun applyZoom(zIn: Float, gesture: Boolean) {
        val g = group() ?: return
        val cur = zoomDevice ?: return
        val st = _state.value
        if (st.zoomLocked) return
        if (mode == Mode.DUAL) {
            // The first camera zooms within its own range; no other camera takes over here.
            val z = zIn.coerceIn(st.zoomMin, st.zoomMax)
            if (abs(z - zoom) < 0.0005f) return
            zoom = z
            _state.update { it.copy(zoom = z) }
            dual.zoomChanged()
            return
        }
        val solo = g.devices.none { it === cur }
        var z = zIn.coerceIn(st.zoomMin, st.zoomMax)
        if ((mode == Mode.NIGHT || mode == Mode.PHOTO) && !recordingActive && sweep == null) {
            // Crossing between the lens the maker's extension knows and the others (the app's own way) needs another session.
            val p = plan
            val pc = g.primary.cam
            val vendor = p != null && p.extension >= 0
            // Back to the extension only when it was the lens that ruled it out, not a failed attempt.
            val change = p != null && if (vendor) extensionAt(pc, z) < 0 else (extensionAt(pc, z) >= 0 && extensionAt(pc, zoom) < 0)
            if (change) {
                zoom = z
                _state.update { it.copy(zoom = z) }
                h.removeCallbacks(engineSwitch)
                h.postDelayed(engineSwitch, 280)
                return
            }
        }
        if (rawStop != null || rawFollows(g)) {
            // RAW comes from the lens the zoom is on: into another lens' stretch means the camera starts on that one.
            val has = rawStop
            var want = rawLens(g, z)
            val hasBase = has?.base ?: 1f
            val wantBase = want?.base ?: 1f
            // While pinching, only move up to the next lens once clearly past its start.
            if (gesture && want?.camId != has?.camId && wantBase > hasBase && z < wantBase * 1.04f) want = has
            if (want?.camId != has?.camId) {
                if (abs(z - zoom) < 0.0005f) return
                zoom = z
                _state.update { it.copy(zoom = z) }
                // The picture follows as far as this lens goes; the rest comes with the other one.
                zoomRequest()
                h.removeCallbacks(rawSwitch)
                h.postDelayed(rawSwitch, 280)
                return
            }
            h.removeCallbacks(rawSwitch)
        }
        if (reachOn() && !recordingActive) {
            // Past what the camera zooms to itself its longest lens takes over, and hands back on the way down.
            if (farWanted(g, z) != farOn) {
                if (abs(z - zoom) < 0.0005f) return
                zoom = z
                _state.update { it.copy(zoom = z) }
                // Until the other camera runs the app enlarges what this one shows.
                zoomRequest()
                h.removeCallbacks(farSwitch)
                h.postDelayed(farSwitch, 280)
                return
            }
            h.removeCallbacks(farSwitch)
        }
        val inExtension = (plan?.extension ?: -1) >= 0 || (mode == Mode.NIGHT && plan == null)
        if (!solo && lockVia == null && !recordingActive && mode != Mode.PORTRAIT && !inExtension) {
            var target = g.resolve(z)
            // While pinching, only move up to the next lens once clearly past its start.
            if (gesture && target !== cur && target.base > cur.base && z < target.base * 1.04f && z <= cur.maxDisplay) target = cur
            if (mode == Mode.SLOWMO && !target.cam.highSpeedCapable) target = cur
            if (target !== cur) {
                zoom = z
                _state.update { it.copy(zoom = z) }
                if (device == null || !st.ready) {
                    FLog.d(TAG, "Zoom ${"%.2f".format(z)}x needs camera ${target.cam.id}; kept until the viewfinder runs")
                    pendingZoom = z
                    return
                }
                FLog.i(TAG, "Zoom ${"%.2f".format(z)}x: camera ${cur.cam.id} -> ${target.cam.id} (starts at ${target.base}x)")
                restart(Switching.LENS, "zoom needs camera ${target.cam.id}")
                return
            }
        }
        // Past this camera's own range the app enlarges (photos only, and never into a running recording).
        z = z.coerceIn(cur.minDisplay, if (deviceTop > 0f && !recordingActive) max(cur.maxDisplay, st.zoomMax) else cur.maxDisplay)
        if (abs(z - zoom) < 0.0005f) return
        zoom = z
        _state.update { it.copy(zoom = z) }
        zoomRequest()
        h.removeCallbacks(zoomSettled)
        h.postDelayed(zoomSettled, 400)
    }

    /** Runs once the zoom has settled on the other side of what the maker's extension reaches (Night, Photo). */
    private val engineSwitch = Runnable {
        if ((mode != Mode.NIGHT && mode != Mode.PHOTO) || recordingActive || device == null || sweep != null) return@Runnable
        val vendor = (plan?.extension ?: -1) >= 0
        val want = group()?.let { extensionAt(it.primary.cam, zoom) >= 0 } ?: return@Runnable
        if (vendor == want) return@Runnable
        FLog.i(TAG, "$mode at ${"%.2f".format(zoom)}x: ${if (vendor) "the maker's extension -> the app's own way (not a lens it reaches)" else "the app's own way -> the maker's extension"}")
        restart(Switching.LENS, "processing for this lens")
    }

    // =====================================================================================================
    // All lenses at once
    // =====================================================================================================

    private var sweep: ArrayDeque<LensStop>? = null
    private var sweepStop: LensStop? = null
    private var sweepHome = 1f
    private var sweepTaken = 0
    private var sweepAt = 0L
    private var sweepFired = false

    /** File name mark of the lens a sweep is on. */
    internal var sweepTag: String? = null

    /** The round of all lenses began in a maker's extension session and returns to it. */
    private var sweepFromExtension = false

    private fun sweepStops(): List<LensStop> = _state.value.stops.filter { it.kind != LensKind.PRESET && !it.fixedText }

    /** One press, one photo from every lens: wanted, and possible right now? */
    internal fun sweepWanted(): Boolean =
        prefs[P.allLenses] && mode == Mode.PHOTO && !intentMode && lockStop == null && rawStop == null && pickId == null && !macro && !soloCamera &&
            sweep == null && sweepStops().size >= 2

    internal fun startSweep() {
        val stops = sweepStops()
        FLog.i(TAG, "All lenses: ${stops.joinToString { it.label + "x" }}, then back to ${"%.2f".format(zoom)}x")
        sweepHome = zoom
        sweepTaken = 0
        sweep = ArrayDeque(stops)
        _state.update { it.copy(sweeping = true) }
        // The maker's extension knows one lens: the round is the app's own, and so is the session it needs.
        sweepFromExtension = (plan?.extension ?: -1) >= 0
        if (sweepFromExtension) restart(Switching.LENS, "all lenses: the app's own way for each of them")
        sweepNext()
    }

    private fun sweepNext() {
        val q = sweep ?: return
        val stop = q.removeFirstOrNull()
        if (stop == null) {
            endSweep("done")
            return
        }
        sweepStop = stop
        sweepTag = when (stop.kind) {
            LensKind.ULTRAWIDE -> "_UW"
            LensKind.TELE -> "_T" + stop.label.replace(".", "")
            else -> "_W"
        }
        sweepFired = false
        sweepAt = SystemClock.elapsedRealtime()
        cancelZoomAnim()
        applyZoom(stop.zoom, false)
        h.removeCallbacks(sweepPoll)
        h.postDelayed(sweepPoll, 150)
    }

    private val sweepPoll: Runnable = object : Runnable {
        override fun run() {
            if (sweep == null) return
            val now = SystemClock.elapsedRealtime()
            val waited = now - sweepAt
            val st = _state.value
            if (!resumed || st.error != null || waited > 12_000) {
                endSweep("given up after $waited ms on ${sweepStop?.label}x (viewfinder ready=${st.ready})")
                return
            }
            if (!sweepFired) {
                // The lens is there once the viewfinder runs on it and the exposure has settled.
                val r = lastResult
                val ae = r?.get(CaptureResult.CONTROL_AE_STATE)
                val settled = ae == null || ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED || ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    ae == CameraMetadata.CONTROL_AE_STATE_LOCKED
                val want = sweepStop?.camId
                val active = if (Build.VERSION.SDK_INT >= 29) r?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
                val onLens = want == null || active == null || active == want || cam?.id == want
                if (st.ready && frames >= 6 && r != null && ((settled && onLens && waited >= 450) || waited >= 1800)) {
                    sweepFired = true
                    sweepAt = now
                    FLog.i(TAG, "All lenses: ${sweepStop?.label}x after $waited ms (exposure settled=$settled, lens in use=${active ?: cam?.id}, wanted=$want)")
                    still.captureNow()
                }
            } else if (waited >= 250 && !still.busyNow() && st.capturing == 0) {
                sweepTaken++
                sweepNext()
                return
            }
            h.postDelayed(this, 100)
        }
    }

    private fun endSweep(why: String) {
        if (sweep == null) return
        FLog.i(TAG, "All lenses: $why, $sweepTaken photo(s)")
        sweep = null
        sweepStop = null
        sweepTag = null
        h.removeCallbacks(sweepPoll)
        _state.update { it.copy(sweeping = false) }
        if (resumed) applyZoom(sweepHome, false) else zoom = sweepHome
        if (sweepFromExtension && resumed && (plan?.extension ?: -1) < 0) {
            sweepFromExtension = false
            restart(Switching.LENS, "all lenses done: back to the phone's processing")
        }
        if (sweepTaken > 0) toast("$sweepTaken photos, one from each lens")
    }

    private fun logZoom() {
        val c = cam ?: return
        FLog.d(
            TAG,
            "Zoom now ${"%.2f".format(zoom)}x: camera ${c.id} at ratio ${"%.2f".format(deviceZoom(c))}" +
                (if (c.hasZoomRatio && Build.VERSION.SDK_INT >= 30) "" else " (crop region)") + (lastPhysical?.let { ", lens $it" } ?: ""),
        )
    }

    // =====================================================================================================
    // Touch focus / metering
    // =====================================================================================================

    /** A point in the coordinates the camera reports faces in -> view point (0..1, upright preview): [regionAt] backwards. */
    private fun viewPoint(c: CamInfo, x: Int, y: Int): Pair<Float, Float> {
        val a = c.activeArray
        val area = if (c.hasZoomRatio && Build.VERSION.SDK_INT >= 30) a else cropRegion(c, deviceZoom(c))
        var u = if (area.width() > 0) (x - area.left).toFloat() / area.width() else 0.5f
        var v = if (area.height() > 0) (y - area.top).toFloat() / area.height() else 0.5f
        val p = plan
        if (p != null && a.height() > 0) {
            val sensorRatio = a.width().toFloat() / a.height()
            val viewRatio = p.preview.ratio()
            if (viewRatio > sensorRatio) v = 0.5f + (v - 0.5f) * (viewRatio / sensorRatio)
            else u = 0.5f + (u - 0.5f) * (sensorRatio / viewRatio)
        }
        val nx: Float
        val ny: Float
        when (c.orientation) {
            90 -> { ny = u; nx = 1f - v }
            270 -> { ny = 1f - u; nx = v }
            180 -> { nx = 1f - u; ny = 1f - v }
            else -> { nx = u; ny = v }
        }
        return (if (c.isFront) 1f - nx else nx) to ny
    }

    /** The faces of a frame as boxes in the viewfinder; those the camera is unsure of are left out. */
    private fun facesOf(c: CamInfo, r: CaptureResult): List<FaceBox> {
        if (!faceMarks) return emptyList()
        val faces = r.get(CaptureResult.STATISTICS_FACES) ?: return emptyList()
        val out = ArrayList<FaceBox>(faces.size)
        for (f in faces) {
            if (f.score < 50) continue
            val b = f.bounds
            val p1 = viewPoint(c, b.left, b.top)
            val p2 = viewPoint(c, b.right, b.bottom)
            val l = min(p1.first, p2.first)
            val t = min(p1.second, p2.second)
            val rr = max(p1.first, p2.first)
            val bb = max(p1.second, p2.second)
            if (rr <= 0f || bb <= 0f || l >= 1f || t >= 1f) continue
            val eyes = listOfNotNull(f.leftEyePosition, f.rightEyePosition).map { viewPoint(c, it.x, it.y) }
            out += FaceBox(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), rr.coerceIn(0f, 1f), bb.coerceIn(0f, 1f), eyes)
            if (out.size >= 8) break
        }
        val f = framing
        if (f != null && plan?.framed == true) {
            // Auto framing goes by where the faces are in the whole picture; the marks go where the cut shows them.
            f.faces(out.map { floatArrayOf(it.left, it.top, it.right, it.bottom) }, SystemClock.elapsedRealtime())
            return out.mapNotNull { b ->
                val corners = listOf(f.toView(b.left, b.top), f.toView(b.right, b.top), f.toView(b.left, b.bottom), f.toView(b.right, b.bottom))
                val l = corners.minOf { it.first }
                val t = corners.minOf { it.second }
                val r = corners.maxOf { it.first }
                val bt = corners.maxOf { it.second }
                if (r <= 0f || bt <= 0f || l >= 1f || t >= 1f) null
                else FaceBox(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), bt.coerceIn(0f, 1f), b.eyes.map { f.toView(it.first, it.second) })
            }
        }
        return out
    }

    /** View point (0..1, upright preview) -> rectangle in the coordinates metering regions use. */
    private fun regionAt(c: CamInfo, vx: Float, vy: Float, sizeFrac: Float): MeteringRectangle {
        // A framed view shows a cut of the picture: the point is taken back into the whole of it first.
        val whole = if (plan?.framed == true) framing?.toPicture(vx, vy) else null
        // An enlarged view shows the middle of the picture: the point is taken back into the whole of it too.
        val en = if (mode == Mode.PANORAMA && _state.value.panoType != PanoType.SWEEP) PanoMath.SPACE_VIEW else enlargeNow()
        val nxIn = ZoomReach.toPicture(whole?.first?.coerceIn(0f, 1f) ?: vx, en)
        val ny = ZoomReach.toPicture(whole?.second?.coerceIn(0f, 1f) ?: vy, en)
        val nx = if (c.isFront) 1f - nxIn else nxIn
        var u: Float
        var v: Float
        when (c.orientation) {
            90 -> { u = ny; v = 1f - nx }
            270 -> { u = 1f - ny; v = nx }
            180 -> { u = 1f - nx; v = 1f - ny }
            else -> { u = nx; v = ny }
        }
        // The preview may be a centre crop of the sensor (16:9 on a 4:3 sensor, or the other way round).
        val p = plan
        val a = c.activeArray
        if (p != null && a.height() > 0) {
            val sensorRatio = a.width().toFloat() / a.height()
            val viewRatio = p.preview.ratio()
            if (viewRatio > sensorRatio) v = 0.5f + (v - 0.5f) * (sensorRatio / viewRatio)
            else u = 0.5f + (u - 0.5f) * (viewRatio / sensorRatio)
        }
        // With CONTROL_ZOOM_RATIO the whole active array is the zoomed view; with a crop region it is the crop.
        val area = if (c.hasZoomRatio && Build.VERSION.SDK_INT >= 30) a else cropRegion(c, deviceZoom(c))
        val w = (area.width() * sizeFrac).toInt()
        val hh = (area.width() * sizeFrac).toInt().coerceAtMost(area.height())
        val x = (area.left + u * area.width() - w / 2f).toInt().coerceIn(area.left, area.right - w)
        val y = (area.top + v * area.height() - hh / 2f).toInt().coerceIn(area.top, area.bottom - hh)
        return MeteringRectangle(x, y, w, hh, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    private val tapReset = Runnable {
        if (!tapLock) {
            FLog.d(TAG, "Tap focus released after the hold time")
            clearTap()
            updateRepeating()
        }
    }

    private fun clearTap() {
        h.removeCallbacks(tapReset)
        tapActive = false
        tapLock = false
        following = false
        afRegion = null
        aeRegion = null
        _state.update { it.copy(focus = null) }
    }

    private fun startTapFocus(nx: Float, ny: Float, lock: Boolean) {
        val d = device ?: return
        val c = cam ?: return
        val p = plan ?: return
        val s = session
        if (s == null || p.highSpeed) {
            val e = ext
            val keys = extKeys(c, p.extension)
            if (e == null || p.highSpeed || CaptureRequest.CONTROL_AF_TRIGGER !in keys || CaptureRequest.CONTROL_AF_REGIONS !in keys || c.maxAfRegions <= 0) {
                FLog.d(TAG, "Tap ignored: ${if (p.highSpeed) "high speed session" else "the maker's extension takes no focus spot"}")
                return
            }
            // The spot rides on the viewfinder request; the scan is started by one request aimed at the viewfinder.
            tapAt = SystemClock.elapsedRealtime()
            h.removeCallbacks(tapReset)
            afRegion = regionAt(c, nx, ny, 0.12f)
            aeRegion = regionAt(c, nx, ny, 0.18f)
            tapActive = true
            tapLock = lock
            focusSeq++
            val seq = focusSeq
            FLog.i(TAG, "Tap at ${"%.2f".format(nx)},${"%.2f".format(ny)} lock=$lock in the ${Dbg.extension(p.extension)} extension: af region ${afRegion?.rect?.toShortString()}")
            _state.update { it.copy(focus = FocusMark(nx, ny, FocusMark.SCANNING, focusSeq)) }
            updateRepeating()
            try {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(viewTarget!!)
                applyExtension(b, c, p, forStill = false)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                if (Build.VERSION.SDK_INT >= 31) e.capture(b.build(), camExecutor, object : CameraExtensionSession.ExtensionCaptureCallback() {})
            } catch (ex: Exception) {
                FLog.w(TAG, "The focus scan could not be started in the extension session", ex)
            }
            // Not every extension reports how the scan went: the mark settles by itself then.
            h.postDelayed({
                val mark = _state.value.focus
                if (mark != null && mark.id == seq && mark.state == FocusMark.SCANNING) {
                    _state.update { it.copy(focus = mark.copy(state = if (tapLock) FocusMark.LOCKED else FocusMark.OK)) }
                }
            }, 1800)
            if (!lock) h.postDelayed(tapReset, prefs[P.focusHold].coerceIn(1, 30) * 1000L)
            return
        }
        tapAt = SystemClock.elapsedRealtime()
        h.removeCallbacks(tapReset)
        afRegion = regionAt(c, nx, ny, 0.12f)
        aeRegion = regionAt(c, nx, ny, 0.18f)
        tapActive = true
        tapLock = lock
        aeLock = lock && c.aeLock
        focusSeq++
        val manualFocus = proActive && pro.focus != null
        val canAf = c.hasAf && !manualFocus && c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)
        FLog.i(
            TAG,
            "Tap at ${"%.2f".format(nx)},${"%.2f".format(ny)} lock=$lock: focus ${if (canAf) "scan" else "not possible (fixed or manual)"}, " +
                "af region ${afRegion?.rect?.toShortString()} (max ${c.maxAfRegions}), ae region ${aeRegion?.rect?.toShortString()} (max ${c.maxAeRegions})",
        )
        _state.update {
            it.copy(focus = FocusMark(nx, ny, if (canAf) FocusMark.SCANNING else if (lock) FocusMark.LOCKED else FocusMark.OK, focusSeq), aeLocked = aeLock)
        }
        updateRepeating()
        if (canAf) {
            try {
                val b = d.createCaptureRequest(if (p.video != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(viewTarget!!)
                if (recordingActive) recorder.surface?.let { b.addTarget(it) }
                applyCommon(b, c, p, forStill = false)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(), null, h)
            } catch (e: Exception) {
                FLog.w(TAG, "AF trigger failed", e)
            }
        }
        if (!lock) h.postDelayed(tapReset, prefs[P.focusHold].coerceIn(1, 30) * 1000L)
    }

    // =====================================================================================================
    // Video
    // =====================================================================================================

    internal val isRecording get() = recordingActive

    internal fun jpegOrientation(c: CamInfo): Int {
        val o = deviceOrientation
        return if (c.isFront) (c.orientation - o + 360) % 360 else (c.orientation + o) % 360
    }

    internal fun toggleRecording() {
        if (mode == Mode.DUAL) {
            if (_state.value.ready || dual.recording) dual.toggleRecording()
            return
        }
        when {
            recordingActive -> stopRecording()
            hsRecord -> FLog.d(TAG, "Record button ignored: the high speed session is still starting")
            plan?.label == Sizes.SLOWMO_VIEW -> startHighSpeed()
            else -> startRecording()
        }
    }

    /** Slow motion: swap the viewfinder session for the high speed one; recording starts when it is configured. */
    private fun startHighSpeed() {
        val c = cam ?: return
        if (!_state.value.ready) {
            FLog.d(TAG, "Slow motion not started: viewfinder not ready")
            return
        }
        if (hsPlans(c).isEmpty()) {
            toast("Slow motion does not work on this camera")
            return
        }
        FLog.i(TAG, "Slow motion: building the high speed session, plans left: ${hsPlans(c).joinToString { it.label }}")
        hsRecord = true
        hsKeep = true
        restart(Switching.MODE, "high speed recording")
    }

    private fun startRecording(fromSession: Boolean = false): Boolean {
        val c = cam ?: return false
        val p = plan ?: return false
        val spec = p.video ?: return false
        if (session == null || (!fromSession && !_state.value.ready)) {
            FLog.w(TAG, "Recording not started: session=${session != null} viewfinder ready=${_state.value.ready}")
            return false
        }
        val audio = spec.audio && prefs[P.videoAudio] &&
            app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (prefs[P.shutterSound]) runCatching { sound.play(MediaActionSound.START_VIDEO_RECORDING) }
        val loc = if (prefs[P.location]) location.current() else null
        if (!recorder.start(spec, audio, if (p.framed) framedTurn(c) else jpegOrientation(c), loc, intentTarget)) {
            // Not with this size, rate or codec: the next layout is ready for the next press.
            if (!p.highSpeed && markBad(c, p)) {
                toast("Recording could not start that way. Try again: the next setting is used")
                restart(Switching.MODE, "the recorder did not start on plan '${p.label}'")
            } else {
                toast("Recording could not start")
            }
            return false
        }
        recordingActive = true
        recordStartedAt = SystemClock.elapsedRealtime()
        recFrames = 0
        recFirstNs = 0L
        recLastNs = 0L
        if (p.framed) {
            // The side that is up now stays up for the whole recording, and the drawing feeds the encoder.
            framing?.base(deviceOrientation)
            framing?.hold(true)
            stage?.setEncoder(recorder.surface, spec.size.width, spec.size.height, turned = c.orientation % 180 != 0)
        }
        FLog.i(
            TAG,
            "Recording started on plan '${p.label}': ${spec.describe()}, audio=$audio (wanted=${spec.audio && prefs[P.videoAudio]}), " +
                "rotation ${jpegOrientation(c)}, for another app=${intentTarget != null}",
        )
        if (!fromSession) updateRepeating()
        _state.update { it.copy(recording = true, paused = false, recordStart = SystemClock.elapsedRealtime(), recordAudio = audio) }
        syncSound()
        h.removeCallbacks(audioPoll)
        if (audio) {
            audioZoom()
            h.postDelayed(audioPoll, 200)
        }
        return true
    }

    /** [silent]: a failed high speed attempt that is retried; nothing is reported. */
    private fun stopRecording(silent: Boolean = false, fromClose: Boolean = false) {
        if (!recordingActive) return
        recordingActive = false
        val highSpeed = plan?.highSpeed == true
        // Nothing consumes the encoder surface once the recorder is gone: stop feeding it first.
        if (highSpeed && !fromClose) runCatching { session?.stopRepeating() }
        if (plan?.framed == true) {
            // The drawing lets go of the encoder before the recorder closes it.
            stage?.detachEncoder()
            framing?.hold(false)
            framing?.base(deviceOrientation)
        }
        val uri = recorder.stop()
        FLog.i(
            TAG,
            "Recording stopped after ${SystemClock.elapsedRealtime() - recordStartedAt} ms: ${uri ?: "nothing saved"}" +
                (if (silent) " (failed high speed attempt, not reported)" else "") + (if (fromClose) " (camera is closing)" else ""),
        )
        _state.update { it.copy(recording = false, paused = false, slowFps = 0f) }
        val slowJob = if (mode == Mode.SLOWMO && uri != null && !silent && !intentMode) {
            SlowJob(
                uri, (recLastNs - recFirstNs) / 1000, recFrames, prefs[P.slowmoPlayback], prefs[P.pretendSlow] && !highSpeed,
                plan?.video?.captureFps?.toInt()?.takeIf { highSpeed } ?: 0,
            )
        } else {
            null
        }
        rateHeld?.let { held ->
            // The frame rate turned out not to arrive while this was being recorded: now the camera may start again.
            rateHeld = null
            if (!fromClose) h.post { held() }
        }
        if (silent) return
        if (prefs[P.shutterSound]) runCatching { sound.play(MediaActionSound.STOP_VIDEO_RECORDING) }
        if (highSpeed) {
            // Back to the plain viewfinder session.
            if (!fromClose && device != null) h.post { if (resumed && !recordingActive) restart(Switching.MODE, "high speed recording ended") }
        } else if (device != null && !fromClose) {
            updateRepeating()
        }
        if (intentMode) {
            emit(CamEvent.IntentResult(uri, uri != null))
        } else if (slowJob != null) {
            io.post {
                val done = slowDown(slowJob)
                if (done != null) {
                    val thumb = saver.thumbnail(done)
                    _state.update { it.copy(thumb = thumb ?: it.thumb, lastUri = done, lastIsVideo = true) }
                }
            }
        } else if (uri != null) {
            io.post {
                val thumb = saver.thumbnail(uri)
                _state.update { it.copy(thumb = thumb ?: it.thumb, lastUri = uri, lastIsVideo = true) }
            }
        } else {
            toast("Video was not saved")
        }
    }

    /** A slow motion recording as it left the recorder, with what the camera delivered while it ran. */
    private class SlowJob(val uri: Uri, val spanUs: Long, val results: Int, val slow: Boolean, val half: Boolean, val asked: Int)

    /**
     * Slow motion from what really arrived (media/Retime): the recording, made at the pace of life, is written
     * again with its time stretched so that each of its frames plays at 30 a second. The file to show, or null
     * when there was nothing worth keeping.
     */
    private fun slowDown(j: SlowJob): Uri? {
        val c = Retime.count(app, j.uri)
        if (c == null) {
            FLog.w(TAG, "Slow motion: the recording could not be read back, it stays as the recorder wrote it")
            return j.uri
        }
        val t = Retime.timing(c.frames, c.lastUs - c.firstUs, j.spanUs, j.slow, j.half)
        FLog.i(
            TAG,
            "Slow motion: ${c.frames} frames in the file over ${(c.lastUs - c.firstUs) / 1000} ms of its time, ${j.results} from the camera over ${j.spanUs / 1000} ms" +
                (if (j.asked > 0) ", ${j.asked} fps asked for" else "") +
                (t?.let { ": ${"%.1f".format(it.realFps)} fps arrived, plays at ${"%.1f".format(it.playFps)} (${"%.1f".format(it.factor)} times slower), time x ${"%.3f".format(it.scale)}" } ?: ": too little to keep"),
        )
        if (t == null) {
            saver.delete(j.uri)
            toast("Nothing was recorded: too few frames arrived")
            return null
        }
        var out = j.uri
        if (kotlin.math.abs(t.scale - 1.0) > 0.02) {
            val name = saver.name("VID", if (t.slowed) "_SLOW" else "") + ".mp4"
            val p = saver.create(name, "video/mp4", true)
            val fd = p?.let { saver.descriptor(it) }
            if (p == null || fd == null) {
                p?.let { saver.discard(it) }
                FLog.w(TAG, "Slow motion: no place for the slowed file, the recording stays as it is")
            } else {
                val n = try {
                    // Slowed, the frames are spaced evenly: the camera's own pace wanders, most of all in dim light.
                    Retime.copy(app, j.uri, fd.fileDescriptor, c.shown, t.scale, if (t.slowed) (1e6f / t.playFps).toLong() else 0L, t.playFps, if (t.slowed) t.realFps else null)
                } finally {
                    runCatching { fd.close() }
                }
                if (n == c.frames) {
                    saver.publish(p)
                    saver.delete(j.uri)
                    out = p.uri
                } else {
                    saver.discard(p)
                    FLog.w(TAG, "Slow motion: only $n of ${c.frames} frames written, the recording stays as it is")
                }
            }
        }
        when {
            j.half -> toast("Test: plays at half its pace")
            j.slow && !t.slowed -> toast("Too dark for slow motion: %.0f frames a second arrived. Saved at normal speed".format(t.realFps))
            j.slow && j.asked > 0 && t.realFps < j.asked * 0.8f -> toast("%.0f of %d frames a second arrived: %.0f times slower".format(t.realFps, j.asked, t.factor))
        }
        return out
    }

    /** A frame of a panorama made of single frames has been taken. */
    internal fun frameTaken() = emit(CamEvent.Tick)

    internal fun playShutter() {
        if (prefs[P.shutterSound]) {
            val tone = prefs[P.shutterTone]
            if (tone == "system") runCatching { sound.play(MediaActionSound.SHUTTER_CLICK) } else red.elevated.ossfocus.media.Tones.play(tone)
        }
        // The camera's own sound must not take the next photo.
        soundTrigger.quietUntil = maxOf(soundTrigger.quietUntil, SystemClock.elapsedRealtime() + 1200)
        emit(CamEvent.Shutter)
    }

    // =====================================================================================================
    // Preferences
    // =====================================================================================================

    private fun onPrefChanged(key: String) {
        analyzer.wantHistogram = prefs[P.histogram]
        analyzer.wantPeaking = prefs[P.peaking]
        analyzer.wantZebra = prefs[P.zebra]
        analyzer.wantQr = prefs[P.qrScan]
        FLog.verbose = prefs[P.verboseLog]
        when {
            key == P.modeStrip.key || key == P.modeMore.key -> group?.let { g ->
                val (modes, n) = orderModes(availableModes(g))
                _state.update { it.copy(modes = modes, stripCount = n) }
            }
            key == P.defaultZoom.key -> {
                // Takes effect at once when the main lens is in use.
                val def = startZoom()
                if (!front && zoom < 3.05f && mode != Mode.STREET && mode != Mode.MOON) zoomTo(def)
            }
            key == P.soundShutter.key -> syncSound()
            key == P.streetSnap.key -> {
                _state.update { it.copy(snapFocus = mode == Mode.STREET && prefs[P.streetSnap] && cam?.manualFocus == true) }
                updateRepeating()
            }
            key == P.location.key -> if (prefs[P.location] && resumed) location.start() else location.stop()
            key == P.look.key || key == P.watermark.key -> {
                // A look or watermark is drawn by the app and Ultra HDR is not: the layout changes with the first of them.
                val c = cam
                if (c != null && resumed && !recordingActive && !mode.video && !hsRecord &&
                    usable(c, Sizes.plans(this, c, mode)).firstOrNull()?.signature() != plans.firstOrNull()?.signature()
                ) {
                    restart(Switching.LENS, "setting '$key' changes the photo format")
                }
            }
            // The format only counts while HDR video is on.
            key == P.videoHdrFormat.key && !prefs[P.videoHdr] -> {}
            key in REPEATING_KEYS -> {
                FLog.d(TAG, "Setting '$key' changed: sending the repeating request again")
                updateRepeating()
            }
            key in RELOAD_KEYS || key == "*" -> {
                loadCatalog()
                if (resumed) restart(Switching.MODE, "setting '$key' changed")
            }
            key.startsWith("effect.") -> {
                FLog.i(TAG, "Maker's effect '${key.removePrefix("effect.")}' set to ${prefs[P.effect(key.removePrefix("effect."))]}")
                updateRepeating()
            }
            key in SESSION_KEYS || key.startsWith("photo_size.") || key.startsWith("video_size.") ->
                if (resumed && !recordingActive) restart(Switching.MODE, "setting '$key' changed")
                else FLog.d(TAG, "Setting '$key' changed: applies with the next session (resumed=$resumed recording=$recordingActive)")
            key in ANALYSIS_KEYS -> {
                // The small YUV stream only exists while something needs it.
                val need = analyzer.active
                val have = plan?.analysis != null
                if (need != have && resumed && !recordingActive) restart(Switching.LENS, "analysis stream ${if (need) "needed" else "no longer needed"} ('$key')")
                else if (!need) analyzer.clear()
            }
        }
    }

    /** Loads the newest item of our folder for the gallery button. */
    fun loadLastMedia() = io.post {
        if (_state.value.lastUri != null) return@post
        val last = saver.latest() ?: return@post
        val thumb = saver.thumbnail(last.first)
        _state.update { if (it.lastUri == null) it.copy(thumb = thumb, lastUri = last.first, lastIsVideo = last.second) else it }
    }

    /** Writes a state line into the log; called before a report is exported. */
    fun logState(why: String) = h.post {
        val st = _state.value
        FLog.i(
            TAG,
            "State ($why): resumed=$resumed camera=${cam?.id} device open=${device != null} session=${session != null} extension=${ext != null} " +
                "mode=$mode plan='${plan?.label}' zoom=$zoom ready=${st.ready} switching=${st.switching} error=${st.error} recording=$recordingActive " +
                "capturing=${st.capturing} processing=${st.processing} frames=$frames failed=$failedFrames lost=$lostBuffers skipped plans=$badPlans",
        )
    }

    /**
     * Notices when the camera thread is stuck inside a call (seen: 9 s in createCaptureRequest on MT6991) and logs
     * where. A second thread asks the camera thread for a sign of life twice a second.
     */
    private inner class StallWatch {
        private var thread: Thread? = null

        @Volatile private var alive = 0L

        fun start() {
            if (thread != null) return
            alive = SystemClock.elapsedRealtime()
            thread = Thread({ loop() }, "cam-watch").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            thread?.interrupt()
            thread = null
        }

        private fun loop() {
            var stuckSince = 0L
            while (true) {
                h.post { alive = SystemClock.elapsedRealtime() }
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    return
                }
                val seen = alive
                val late = SystemClock.elapsedRealtime() - seen
                if (stuckSince == 0L && late > 1500) {
                    stuckSince = seen
                    FLog.w(TAG, "Camera thread has not answered for $late ms. It is in:\n" + camThread.stackTrace.take(16).joinToString("\n") { "    at $it" })
                } else if (stuckSince != 0L && seen > stuckSince) {
                    FLog.w(TAG, "Camera thread answers again; it was stuck for about ${seen - stuckSince} ms")
                    stuckSince = 0L
                }
            }
        }
    }

    companion object {
        private const val TAG = "cam"
        private const val PREVIEW_MAX_EXPOSURE = 100_000_000L // 1/10 s
        private const val STALL_MS = 700L
        private const val STATS_MS = 5000L

        private val REPEATING_KEYS = setOf(
            P.flash.key, P.antibanding.key, P.videoStab.key, P.metering.key, P.distortion.key, P.videoAutoFps.key, P.faces.key,
            P.torchLevel.key, P.lowLight.key, P.videoProfile.key,
        )
        private val RELOAD_KEYS = setOf(P.compatMode.key, P.useProfile.key, P.hiddenCameras.key, P.forcedCamera.key)
        private val SESSION_KEYS = setOf(
            P.aspect.key, P.photoFormat.key, P.raw.key, P.hdrMode.key, P.nightEngine.key, P.rawStack.key,
            P.videoFps.key, P.videoCodec.key, P.videoBitrate.key, P.videoHdr.key, P.videoAudio.key,
            P.ultraHdr.key, P.vendorProcessing.key, P.photoPriority.key, P.videoPriority.key, P.videoAspect.key,
            P.limitPhotoMp.key, P.limitVideoWidth.key, P.limitFps.key,
            P.slowmoPlayback.key, P.timelapseSpeed.key, P.vendorTags.key, P.slowmoChoice.key,
            P.dualLayout.key, P.dualSource.key, P.dualTry.key, P.videoHdrFormat.key, P.photoEngine.key, P.wideColor.key,
            P.astro.key, P.motionPhoto.key, P.horizonLock.key, P.autoFrame.key, P.zoomReach.key, P.pretendSlow.key,
        )
        private val ANALYSIS_KEYS = setOf(P.histogram.key, P.peaking.key, P.zebra.key, P.qrScan.key)
    }
}
