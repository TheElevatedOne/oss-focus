package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.flow.update
import red.elevated.ossfocus.profile.Recipe
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.media.DngWriter
import red.elevated.ossfocus.media.Finish
import red.elevated.ossfocus.media.Looks
import red.elevated.ossfocus.media.MediaSaver
import red.elevated.ossfocus.media.Sharpness
import red.elevated.ossfocus.media.RawCrop
import red.elevated.ossfocus.media.RawFrame
import red.elevated.ossfocus.proc.NativeProc
import red.elevated.ossfocus.settings.P
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Everything that happens after the shutter is pressed in a photo mode: flash metering, single shots, bursts,
 * exposure brackets, night and RAW stacks, vendor extension captures, and writing the results.
 * Capture logic runs on the camera thread, images arrive on the io thread, merging runs on its own thread.
 */
internal class StillPipeline(private val ctl: CameraController) {
    private val prefs = ctl.prefs
    private val h = ctl.h
    private val proc = Executors.newSingleThreadExecutor { r -> Thread(r, "cam-proc") }

    /** What to do with the next image of the JPEG/HEIC reader. */
    private class Shot(
        val name: String,
        val heic: Boolean,
        val rotation: Int,
        val mirror: Boolean,
        val save: Boolean,
        val raw: Boolean,
    ) {
        /** What the app enlarges the picture by (zoom past the camera's own reach), as it was when the shutter was pressed. */
        var enlarge: Float = 1f

        /** Tilt-shift as it was set when the shutter was pressed; null without. */
        var tilt: red.elevated.ossfocus.media.TiltShift.Spec? = null

        /** Motion photo: the wait for this photo's clip. */
        @Volatile var ticket: MotionRing.Ticket? = null

        /** One of several exposures of which only the sharpest is kept. */
        var pick: Pick? = null

        /** What the camera reported about this exposure, once it has. */
        @Volatile var result: TotalCaptureResult? = null

        /** When the shot was asked for; every later log line of the shot says how long after that it is. */
        val t0: Long = SystemClock.elapsedRealtime()
        fun age(): Long = SystemClock.elapsedRealtime() - t0
    }

    /** Several exposures of one press: the sharpest is the photo, the others are let go. */
    private class Pick(val count: Int) {
        var first: Shot? = null
        private val got = ArrayList<Pair<ByteArray, Double>>()
        private var missing = 0
        private var given = false

        /**
         * One exposure arrived, or with null failed. The sharpest of them once every one has come or failed, null
         * before that (and when none came at all).
         */
        @Synchronized
        fun add(bytes: ByteArray?): ByteArray? {
            if (bytes != null) got += bytes to Sharpness.ofJpeg(bytes) else missing++
            if (given || got.size + missing < count || got.isEmpty()) return null
            given = true
            return got.maxByOrNull { it.second }?.first
        }

        @Synchronized
        fun scores(): String = got.joinToString(", ") { "%.1f".format(it.second) }
    }

    private class Job(val kind: Int, val count: Int, val shot: Shot) {
        val frames = ArrayList<ByteBuffer>()
        val results = ArrayList<TotalCaptureResult>()
        var failed = 0
        var w = 0
        var h = 0
        var stride = 0
        var rel = FloatArray(0)
        var iso = 0
        var tone = 1f
        var label = ""
        var done = false
        var started = 0
        val name: String get() = when (kind) {
            HDR -> "HDR bracket"
            RAW -> "RAW stack"
            else -> label.ifEmpty { "night stack" }
        }
    }

    private val shots = ConcurrentLinkedQueue<Shot>()
    private val rawLock = Any()
    private val rawImages = LinkedHashMap<Long, Image>()
    private val rawResults = LinkedHashMap<Long, Pair<TotalCaptureResult, Shot>>()

    @Volatile private var job: Job? = null
    private var stage = IDLE
    private var stageSince = 0L
    private var stageThen: (() -> Unit)? = null
    private var lastAe = 0
    private var lastAf = 0
    private var burst = false
    private var burstCount = 0
    private var countdownLeft = 0
    private var seqActive = false
    private var seqGap = false
    private var seqShotAt = 0L
    private var seqFreeAt = 0L

    /** When the last photo's exposure was reported finished (any capture path). */
    @Volatile private var lastResultAt = 0L
    private var seqTaken = 0

    /** Frames flowing into one long exposure until its time is up or the shutter is pressed again. */
    private class Stream(
        val shot: Shot, val lighten: Boolean, val limitMs: Long, val label: String,
        /** A sweep put together from the picture alone, for phones without a rotation sensor. */
        val pano: StripPano? = null,
        /** A panorama laid on a sphere by the rotation sensor. */
        val sphere: PanoEngine? = null,
    ) {
        var shown = -1
        var view: Bitmap? = null
        var grow = -1
        @Volatile var exposureNs = 0L
        @Volatile var skewNs = 0L

        /** Under what this lens' measured focal length is kept. */
        var lensKey: String? = null
        var acc: ByteBuffer? = null
        var tmp: ByteBuffer? = null
        var w = 0
        var h = 0
        var n = 0
        var failed = 0
        @Volatile var result: TotalCaptureResult? = null
        var done = false
        val t0: Long = SystemClock.elapsedRealtime()
        fun age(): Long = SystemClock.elapsedRealtime() - t0
    }

    @Volatile private var stream: Stream? = null

    /** Stars: long exposures one after the other, each laid on the first as soon as it has arrived. */
    private class AstroRun(val shot: Shot, val seconds: Int, val per: Long) {
        var probeNs = 0L
        var probeIso = 0
        @Volatile var plan: Astro.Plan? = null
        var handle = 0L
        var buf: ByteBuffer? = null
        var w = 0
        var h = 0
        @Volatile var asked = 0
        /** Frames and failures that came back, trials included. */
        @Volatile var arrived = 0
        var trials = 0
        /** When the first real exposure was asked for: the time the user waits counts from here. */
        @Volatile var startedAt = 0L
        var sounded = false
        @Volatile var got = 0
        @Volatile var failed = 0
        @Volatile var result: TotalCaptureResult? = null
        @Volatile var stopping = false
        var done = false
        val t0: Long = SystemClock.elapsedRealtime()
        fun age(): Long = SystemClock.elapsedRealtime() - t0
    }

    @Volatile private var astro: AstroRun? = null
    @Volatile private var quietUntil = 0L

    // =====================================================================================================
    // Shutter
    // =====================================================================================================

    fun onShutter() {
        val p = ctl.plan
        if (p == null) {
            FLog.d(TAG, "Shutter ignored: no session yet")
            return
        }
        if (p.video != null || p.label == Sizes.SLOWMO_VIEW) {
            FLog.i(TAG, "Shutter in ${ctl.mode}: record button (recording=${ctl.isRecording})")
            ctl.toggleRecording()
            return
        }
        stream?.let { st ->
            FLog.i(TAG, "Shutter: ${st.label} stopped by hand after ${st.age()} ms, ${st.n} frames")
            ctl.io.post { finishStream(st) }
            return
        }
        astro?.let { a ->
            stopAstro(a)
            return
        }
        if (seqActive) {
            stopSequence("shutter pressed")
            return
        }
        if (countdownLeft > 0) {
            FLog.i(TAG, "Shutter: countdown cancelled at $countdownLeft s")
            cancelCountdown()
            return
        }
        if (!ctl.state.value.ready) {
            FLog.d(TAG, "Shutter ignored: viewfinder not ready (switching=${ctl.state.value.switching})")
            return
        }
        val timer = prefs[P.timer]
        FLog.i(TAG, "Shutter in ${ctl.mode} on plan '${p.label}'" + if (timer > 0) ", timer $timer s" else "")
        if (timer > 0) startCountdown(timer) else begin()
    }

    /** One photo, or the first of a timed burst. */
    private fun begin() {
        val p = ctl.plan
        val series = p != null && p.video == null && !ctl.intentMode && ctl.mode != Mode.LONGEXP && ctl.mode != Mode.PANORAMA
        when {
            series && prefs[P.intervalometer] -> startSequence(gap = true)
            series && prefs[P.timedBurst] -> startSequence(gap = false)
            series && ctl.sweepWanted() -> ctl.startSweep()
            else -> capture()
        }
    }

    /** For the all-lenses sweep: one photo now, and whether the last one is still on its way. */
    internal fun captureNow() = capture()
    internal fun busyNow(): Boolean = busy()

    private val seqTick = object : Runnable {
        override fun run() {
            if (!seqActive) return
            if (ctl.plan == null || !ctl.state.value.ready) {
                stopSequence("camera not ready")
                return
            }
            if (seqGap) {
                // Intervalometer: one exposure after the other, however long each takes (15 s under the stars),
                // with the chosen pause counted from the end of the exposure; never before the picture is stored.
                val st = ctl.state.value
                if (busy() || st.capturing > 0 || st.processing > 0) {
                    seqFreeAt = 0L
                    h.postDelayed(this, 100)
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (seqFreeAt == 0L) seqFreeAt = now
                if (seqTaken > 0) {
                    val limit = prefs[P.ivCount]
                    if (limit in 1..seqTaken) {
                        stopSequence("all $limit photos taken")
                        return
                    }
                    val since = if (lastResultAt > seqShotAt) lastResultAt else seqFreeAt
                    val left = prefs[P.ivGap].coerceIn(0, 3600) * 1000L - (now - since)
                    if (left > 0) {
                        h.postDelayed(this, minOf(left, 100L))
                        return
                    }
                }
                seqTaken++
                seqShotAt = now
                seqFreeAt = 0L
                FLog.i(TAG, "Intervalometer: photo $seqTaken" + prefs[P.ivCount].let { if (it > 0) " of $it" else "" })
                ctl._state.update { it.copy(burst = seqTaken) }
                capture()
                h.postDelayed(this, 200)
                return
            }
            if (busy()) {
                h.postDelayed(this, 150)
                return
            }
            seqTaken++
            ctl._state.update { it.copy(burst = seqTaken) }
            capture()
            val limit = prefs[P.timedCount]
            if (limit in 1..seqTaken) {
                stopSequence("all $limit photos taken")
                return
            }
            h.postDelayed(this, prefs[P.timedInterval].coerceIn(1, 3600) * 1000L)
        }
    }

    private fun startSequence(gap: Boolean) {
        if (gap) {
            FLog.i(TAG, "Intervalometer: ${prefs[P.ivCount].let { if (it <= 0) "until stopped" else "$it photos" }}, ${prefs[P.ivGap]} s after each exposure")
        } else {
            FLog.i(TAG, "Timed burst: ${prefs[P.timedCount].let { if (it <= 0) "until stopped" else "$it photos" }}, one every ${prefs[P.timedInterval]} s")
        }
        seqGap = gap
        seqShotAt = 0L
        seqFreeAt = 0L
        seqActive = true
        seqTaken = 0
        ctl._state.update { it.copy(interval = true, burst = 0) }
        seqTick.run()
    }

    private fun stopSequence(why: String) {
        if (!seqActive) return
        FLog.i(TAG, "${if (seqGap) "Intervalometer" else "Timed burst"} ended after $seqTaken photos: $why")
        seqActive = false
        h.removeCallbacks(seqTick)
        ctl._state.update { it.copy(interval = false) }
        h.postDelayed({ if (!seqActive && !burst) ctl._state.update { it.copy(burst = 0) } }, 1500)
    }

    fun onHold(start: Boolean) {
        val p = ctl.plan ?: return
        if (!start) {
            if (burst) {
                burst = false
                FLog.i(TAG, "Burst ended after $burstCount shots")
                h.postDelayed({ ctl._state.update { it.copy(burst = 0) } }, 800)
            }
            return
        }
        if (p.video != null || prefs[P.longPress] != "burst" || countdownLeft > 0) return
        if (p.stillSize == null || p.stackSize != null || p.extension >= 0 || p.stillMaxRes || job != null) return
        // A burst of plain pixels would fill the memory long before a PNG of them is written.
        if (p.stillFormat == ImageFormat.YUV_420_888) return
        if (!ctl.state.value.ready || ctl.intentMode) return
        FLog.i(TAG, "Burst started (limit ${prefs[P.burstLimit].coerceIn(2, 200)})")
        burst = true
        burstCount = 0
        maybeBurst()
    }

    private fun maybeBurst() {
        if (!burst) return
        if (burstCount >= prefs[P.burstLimit].coerceIn(2, 200)) {
            onHold(false)
            return
        }
        if (ctl.state.value.capturing >= 3) return // the reader holds six images; never queue more than we can save
        burstCount++
        ctl._state.update { it.copy(burst = burstCount) }
        fire(flashFired = false, suffix = "_BURST%03d".format(burstCount), allowRaw = false)
    }

    private val tick = object : Runnable {
        override fun run() {
            countdownLeft--
            ctl._state.update { it.copy(countdown = countdownLeft) }
            if (countdownLeft > 0) h.postDelayed(this, 1000) else begin()
        }
    }

    private fun startCountdown(seconds: Int) {
        countdownLeft = seconds
        ctl._state.update { it.copy(countdown = seconds) }
        h.postDelayed(tick, 1000)
    }

    fun cancelCountdown() {
        h.removeCallbacks(tick)
        countdownLeft = 0
        ctl._state.update { it.copy(countdown = 0) }
    }

    private fun busy(): Boolean = job != null || stream != null || astro != null || stage != IDLE || ctl.state.value.capturing >= 4

    private fun capture() {
        val p = ctl.plan ?: return
        if (busy()) {
            FLog.d(TAG, "Capture ignored, still busy: stack job=${job != null} waiting stage=${STAGES[stage]} unsaved shots=${ctl.state.value.capturing}")
            return
        }
        when {
            ctl.ext != null -> {
                FLog.i(TAG, "Capture path: vendor extension")
                captureExtension()
            }
            p.stackSize != null && (ctl.mode == Mode.LONGEXP || ctl.mode == Mode.PANORAMA) -> {
                FLog.i(TAG, "Capture path: ${if (ctl.mode == Mode.PANORAMA) "panorama sweep" else "long exposure"}")
                captureLong()
            }
            p.stackSize != null && ctl.mode == Mode.PHOTO -> {
                FLog.i(TAG, "Capture path: HDR bracket")
                captureBracket()
            }
            p.label == Sizes.SUPER -> {
                FLog.i(TAG, "Capture path: super resolution from several frames")
                captureSuper()
            }
            p.stackSize != null && ctl.mode == Mode.HIRES -> {
                FLog.i(TAG, "Capture path: one full size frame, encoded by the app")
                captureSingleYuv()
            }
            p.stackSize != null && ctl.cam?.let { ctl.astroOn(it) } == true -> {
                FLog.i(TAG, "Capture path: stars, long exposures laid on each other")
                captureAstro()
            }
            p.stackSize != null -> {
                FLog.i(TAG, "Capture path: own night stack")
                captureNightStack()
            }
            p.rawSize != null && !p.rawMaxRes && prefs[P.rawStack] >= 2 && NativeProc.available -> {
                FLog.i(TAG, "Capture path: RAW stack")
                captureRawStack()
            }
            p.stillSize != null -> captureSingle()
            else -> FLog.w(TAG, "Capture: plan '${p.label}' has no still stream")
        }
    }

    // =====================================================================================================
    // 3A helpers
    // =====================================================================================================

    fun onPreviewState(af: Int, ae: Int) {
        lastAf = af
        lastAe = ae
        if (stage == IDLE) return
        val waited = SystemClock.elapsedRealtime() - stageSince
        when (stage) {
            WAIT_PRECAPTURE -> if (ae == CameraMetadata.CONTROL_AE_STATE_PRECAPTURE ||
                ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED || waited > 1000
            ) {
                FLog.d(TAG, "Flash metering runs after $waited ms (ae=${Dbg.aeState(ae)}${if (waited > 1000) ", timed out" else ""})")
                stage = WAIT_CONVERGED
                stageSince = SystemClock.elapsedRealtime()
            }
            WAIT_CONVERGED -> if (ae != CameraMetadata.CONTROL_AE_STATE_PRECAPTURE || waited > 3000) stageDone()
            WAIT_AF -> if (af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED || waited > 1500
            ) {
                stageDone()
            }
        }
    }

    private fun stageDone() {
        FLog.d(
            TAG,
            "Waiting for ${STAGES[stage]} ended after ${SystemClock.elapsedRealtime() - stageSince} ms: af=${Dbg.afState(lastAf)} ae=${Dbg.aeState(lastAe)}",
        )
        stage = IDLE
        val then = stageThen
        stageThen = null
        then?.invoke()
    }

    private fun trigger(key: CaptureRequest.Key<Int>, value: Int): Boolean {
        val d = ctl.device ?: return false
        val s = ctl.session ?: return false
        val c = ctl.cam ?: return false
        val p = ctl.plan ?: return false
        return try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ctl.previewSurface!!)
            ctl.applyCommon(b, c, p, forStill = false)
            b.set(key, value)
            val req = b.build()
            FLog.d(TAG, "Trigger: " + Dbg.request(req, zoom = false))
            s.capture(req, null, h)
            true
        } catch (e: Exception) {
            FLog.w(TAG, "Trigger ${key.name}=$value failed", e)
            false
        }
    }

    private fun waitFor(newStage: Int, then: () -> Unit) {
        stage = newStage
        stageSince = SystemClock.elapsedRealtime()
        stageThen = then
    }

    // =====================================================================================================
    // Single shot / burst
    // =====================================================================================================

    private fun captureSingle() {
        val c = ctl.cam ?: return
        val manual = ctl.manualExposure(c)
        val flash = if (c.hasFlash) prefs[P.flash] else "off"
        val needFlash = !manual && !c.isLegacy &&
            (flash == "on" || (flash == "auto" && lastAe == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED))
        val screenFlash = c.isFront && !c.hasFlash && prefs[P.flash] == "on" && prefs[P.screenFlash]
        val afContinuous = c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) && ctl.pro.focus == null
        FLog.i(
            TAG,
            "Capture path: single shot (flash setting=$flash, flash metering=$needFlash, screen flash=$screenFlash, manual exposure=$manual, " +
                "af=${Dbg.afState(lastAf)} ae=${Dbg.aeState(lastAe)}, focus first=${prefs[P.focusBeforeCapture]})",
        )
        when {
            needFlash && trigger(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START) ->
                waitFor(WAIT_PRECAPTURE) { fire(flashFired = true) }
            screenFlash -> {
                ctl.emit(CamEvent.ScreenFlash(true))
                stage = WAIT_SCREEN
                h.postDelayed({
                    stage = IDLE
                    fire(flashFired = false, screenFlash = true)
                }, 400)
            }
            prefs[P.focusBeforeCapture] && afContinuous && lastAf != CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED &&
                lastAf != CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED &&
                trigger(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START) ->
                waitFor(WAIT_AF) { fireBest(afLocked = true) }
            else -> fireBest(afLocked = false)
        }
    }

    /** A plain photo, or three exposures of it back to back with only the sharpest kept. */
    private fun fireBest(afLocked: Boolean) {
        val plain = ctl.mode == Mode.PHOTO && !burst && !ctl.intentMode && ctl.rawReader == null && ctl.plan?.stillFormat == ImageFormat.JPEG &&
            ctl.plan?.stillMaxRes != true && ctl.cam?.let { ctl.manualExposure(it) } != true
        if (!prefs[P.bestOf] || !plain || (ctl.stillReader?.maxImages ?: 0) < BEST_OF + 1) {
            fire(flashFired = false, afLocked = afLocked)
            return
        }
        FLog.i(TAG, "Sharpest of $BEST_OF: $BEST_OF exposures back to back")
        val pick = Pick(BEST_OF)
        repeat(BEST_OF) { i -> fire(flashFired = false, afLocked = afLocked && i == BEST_OF - 1, pick = pick) }
    }

    private fun shotFor(c: CamInfo, p: Plan, suffix: String, raw: Boolean): Shot = Shot(
        name = ctl.saver.name("IMG", suffix),
        heic = p.stillFormat == ImageFormat.HEIC,
        rotation = ctl.jpegOrientation(c),
        mirror = c.isFront && prefs[P.mirrorFront],
        save = !(raw && prefs[P.raw] == "only"),
        raw = raw,
    ).also {
        it.tilt = tiltNow(c)
        it.enlarge = ctl.enlargeNow()
    }

    /** Tilt-shift for a photo taken now: round the tapped spot, or the middle. Only in Photo. */
    private fun tiltNow(c: CamInfo): red.elevated.ossfocus.media.TiltShift.Spec? {
        val kind = prefs[P.tiltShift]
        if (kind == "off" || ctl.mode != Mode.PHOTO || burst) return null
        val at = ctl.state.value.focus
        return red.elevated.ossfocus.media.TiltShift.forPhoto(
            kind == "circle", at?.x ?: 0.5f, at?.y ?: 0.5f, prefs[P.tiltWidth], prefs[P.tiltAngle], ctl.deviceOrientation,
            flipped = c.isFront && !prefs[P.mirrorFront],
        )
    }

    private fun stillBuilder(d: CameraDevice, c: CamInfo, p: Plan, shot: Shot): CaptureRequest.Builder {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        ctl.applyCommon(b, c, p, forStill = true)
        b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
        b.set(CaptureRequest.JPEG_ORIENTATION, shot.rotation)
        b.set(CaptureRequest.JPEG_QUALITY, prefs[P.jpegQuality].coerceIn(50, 100).toByte())
        if (prefs[P.location]) ctl.location.current()?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
        val nr = when (prefs[P.noiseReduction]) {
            "off" -> CameraMetadata.NOISE_REDUCTION_MODE_OFF
            "fast" -> CameraMetadata.NOISE_REDUCTION_MODE_FAST
            "minimal" -> CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
            else -> CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
        }
        if (c.nrModes.contains(nr)) b.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)
        val edge = when (prefs[P.edge]) {
            "off" -> CameraMetadata.EDGE_MODE_OFF
            "fast" -> CameraMetadata.EDGE_MODE_FAST
            else -> CameraMetadata.EDGE_MODE_HIGH_QUALITY
        }
        if (c.edgeModes.contains(edge)) b.set(CaptureRequest.EDGE_MODE, edge)
        if (p.stillMaxRes && Build.VERSION.SDK_INT >= 31) {
            b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        }
        b.setTag(shot)
        return b
    }

    private fun addCapturing(n: Int) = ctl._state.update { it.copy(capturing = max(0, it.capturing + n)) }

    private fun fire(
        flashFired: Boolean, suffix: String = "", allowRaw: Boolean = true, screenFlash: Boolean = false, afLocked: Boolean = false,
        pick: Pick? = null,
    ) {
        val d = ctl.device
        val s = ctl.session
        val c = ctl.cam
        val p = ctl.plan
        val reader = ctl.stillReader
        if (d == null || s == null || c == null || p == null || reader == null) {
            FLog.w(TAG, "Shot dropped, camera not ready: device=${d != null} session=${s != null} plan=${p?.label} still stream=${reader != null}")
            if (screenFlash) ctl.emit(CamEvent.ScreenFlash(false))
            return
        }
        val rawReader = ctl.rawReader
        val raw = allowRaw && rawReader != null && (p.rawMaxRes == p.stillMaxRes)
        val shot = pick?.first?.let { f -> Shot(f.name, f.heic, f.rotation, f.mirror, f.save, false).also { it.enlarge = f.enlarge } } ?: shotFor(c, p, suffix + modeSuffix(p), raw)
        if (pick != null) {
            shot.pick = pick
            if (pick.first == null) pick.first = shot
        }
        val leads = pick == null || pick.first === shot
        // The phone's own HDR, where its camera has one: only for a plain automatic photo.
        val ownHdr = ctl.mode == Mode.PHOTO && prefs[P.hdrMode] == "auto" && !flashFired && !screenFlash && !burst &&
            !ctl.manualExposure(c) && !p.stillMaxRes && Sizes.sceneHdr(ctl, c) && !ctl.learned.skip("scenehdr:${c.id}") &&
            // The phone's HDR is something it does to its own JPEG.
            p.stillFormat != ImageFormat.YUV_420_888
        try {
            val b = stillBuilder(d, c, p, shot)
            b.addTarget(reader.surface)
            if (raw) b.addTarget(rawReader!!.surface)
            if (ownHdr) {
                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
                b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_HDR)
            }
            // Not with the phone's HDR: that wants its own exposures, not a frame from before the press.
            if (prefs[P.zsl] && !flashFired && !ownHdr && !ctl.manualExposure(c) && !p.stillMaxRes && ctl.profile?.isDisabled("zsl") != true) {
                b.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
            }
            shots.add(shot)
            addCapturing(1)
            val req = b.build()
            FLog.d(
                TAG,
                "Shot ${shot.name} -> ${Dbg.format(p.stillFormat)} ${Dbg.size(p.stillSize)}${if (raw) " + RAW ${Dbg.size(p.rawSize)}" else ""}: " + Dbg.request(req),
            )
            s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    FLog.d(TAG, "Shot ${shot.name}: exposure started after ${shot.age()} ms (frame $frameNumber)")
                    if (leads) {
                        ctl.playShutter()
                        // A motion photo's clip is the time round this moment.
                        if (!burst && !ctl.intentMode) shot.ticket = ctl.motionRing?.mark(timestamp, shot.rotation)
                    }
                }

                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    lastResultAt = SystemClock.elapsedRealtime()
                    shot.result = result
                    FLog.d(TAG, "Shot ${shot.name}: result after ${shot.age()} ms, " + Dbg.result(result))
                    if (FLog.verbose) FLog.v(TAG, "still result: " + red.elevated.ossfocus.probe.DeviceProbe.resultJson(result))
                    if (raw) rawResult(result, shot)
                    afterShot(flashFired, screenFlash, afLocked)
                    maybeBurst()
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    FLog.w(
                        TAG,
                        "Shot ${shot.name} failed after ${shot.age()} ms: ${Dbg.failure(failure.reason)}, frame ${failure.frameNumber}, " +
                            "image was captured=${failure.wasImageCaptured()}",
                    )
                    shots.remove(shot)
                    addCapturing(-1)
                    afterShot(flashFired, screenFlash, afLocked)
                    if (pick != null) {
                        // The others of the three still count: the sharpest of those that came is the photo.
                        val best = pick.add(null)
                        val first = pick.first
                        if (best != null && first != null) {
                            addCapturing(1)
                            ctl.io.post { finishStill(best, first) }
                        }
                        return
                    }
                    ctl.experimentFailed("the photo request failed")
                    if (ownHdr) {
                        // The phone's HDR is not used on this camera any more, and the photo is taken again without it.
                        ctl.featureFailed("scenehdr")
                        FLog.i(TAG, "Shot ${shot.name}: taking it again without the phone's HDR")
                        h.post { fire(flashFired = false, suffix = suffix, allowRaw = allowRaw) }
                    } else {
                        if (!burst) ctl.toast("Capture failed")
                        ctl.stillFailed()
                    }
                }
            }, h)
        } catch (e: Exception) {
            FLog.e(TAG, "Shot ${shot.name} could not be sent to the camera", e)
            if (shots.remove(shot)) addCapturing(-1)
            afterShot(flashFired, screenFlash, afLocked)
        }
    }

    private fun modeSuffix(p: Plan) = when {
        ctl.sweepTag != null -> ctl.sweepTag.orEmpty()
        ctl.mode == Mode.HIRES -> "_HIRES"
        ctl.mode == Mode.DOCUMENT -> "_DOC"
        ctl.mode == Mode.MOON -> "_MOON"
        else -> ""
    }

    private fun afterShot(flashFired: Boolean, screenFlash: Boolean, afLocked: Boolean) {
        if (screenFlash) ctl.emit(CamEvent.ScreenFlash(false))
        if (flashFired) trigger(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
        if (afLocked) trigger(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
    }

    fun videoSnapshot() {
        val d = ctl.device ?: return
        val s = ctl.session ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stillReader ?: return
        if (p.video == null || ctl.state.value.capturing >= 2) return
        val shot = shotFor(c, p, "", false)
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_VIDEO_SNAPSHOT)
            ctl.applyCommon(b, c, p, forStill = false)
            b.set(CaptureRequest.JPEG_ORIENTATION, shot.rotation)
            b.set(CaptureRequest.JPEG_QUALITY, prefs[P.jpegQuality].coerceIn(50, 100).toByte())
            b.addTarget(reader.surface)
            shots.add(shot)
            addCapturing(1)
            FLog.i(TAG, "Photo while recording: ${shot.name} ${Dbg.size(p.stillSize)}")
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    FLog.d(TAG, "Shot ${shot.name}: result after ${shot.age()} ms, " + Dbg.result(result))
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    FLog.w(TAG, "Photo while recording ${shot.name} failed: ${Dbg.failure(failure.reason)}")
                    shots.remove(shot)
                    addCapturing(-1)
                }
            }, h)
            ctl.emit(CamEvent.Shutter)
        } catch (e: Exception) {
            FLog.w(TAG, "Photo while recording could not be sent to the camera", e)
            if (shots.remove(shot)) addCapturing(-1)
        }
    }

    private fun captureExtension() {
        if (Build.VERSION.SDK_INT < 31) return
        val d = ctl.device ?: return
        val e = ctl.ext ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stillReader ?: return
        val shot = shotFor(c, p, if (ctl.mode == Mode.NIGHT) "_NIGHT" else "_PORTRAIT", false)
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(reader.surface)
            ctl.postReader?.let { b.addTarget(it.surface) }
            b.set(CaptureRequest.JPEG_ORIENTATION, shot.rotation)
            b.set(CaptureRequest.JPEG_QUALITY, prefs[P.jpegQuality].coerceIn(50, 100).toByte())
            ctl.applyExtension(b, c, p, forStill = true)
            postRotation = shot.rotation
            if (Build.VERSION.SDK_INT >= 34) {
                runCatching { e.realtimeStillCaptureLatency }.getOrNull()?.let {
                    FLog.d(TAG, "Shot ${shot.name}: the phone expects ${it.captureLatency} ms of taking and ${it.processingLatency} ms of processing")
                }
            }
            // One "Processing" mark per shot, from the moment the frames are in until the sequence is over.
            var marked = false
            fun mark(on: Boolean) {
                if (on == marked) return
                marked = on
                ctl._state.update { it.copy(processing = max(0, it.processing + if (on) 1 else -1), progress = -1) }
            }
            shots.add(shot)
            addCapturing(1)
            val req = b.build()
            FLog.d(TAG, "Shot ${shot.name} -> ${Dbg.extension(p.extension)} extension, JPEG ${Dbg.size(p.stillSize)}: " + Dbg.request(req))
            e.capture(req, ctl.camExecutor, object : CameraExtensionSession.ExtensionCaptureCallback() {
                override fun onCaptureStarted(session: CameraExtensionSession, request: CaptureRequest, timestamp: Long) {
                    FLog.d(TAG, "Shot ${shot.name}: extension capture started after ${shot.age()} ms")
                    ctl.playShutter()
                }

                override fun onCaptureProcessStarted(session: CameraExtensionSession, request: CaptureRequest) {
                    FLog.d(TAG, "Shot ${shot.name}: frames taken, vendor processing started after ${shot.age()} ms")
                    mark(true)
                }

                override fun onCaptureProcessProgressed(session: CameraExtensionSession, request: CaptureRequest, progress: Int) {
                    ctl._state.update { it.copy(progress = progress.coerceIn(0, 100)) }
                }

                override fun onCaptureSequenceCompleted(session: CameraExtensionSession, sequenceId: Int) {
                    FLog.d(TAG, "Shot ${shot.name}: extension capture complete after ${shot.age()} ms")
                    mark(false)
                }

                override fun onCaptureSequenceAborted(session: CameraExtensionSession, sequenceId: Int) {
                    FLog.w(TAG, "Shot ${shot.name}: extension capture aborted after ${shot.age()} ms")
                    mark(false)
                }

                override fun onCaptureFailed(session: CameraExtensionSession, request: CaptureRequest) {
                    FLog.w(TAG, "Shot ${shot.name}: extension capture failed after ${shot.age()} ms")
                    mark(false)
                    shots.remove(shot)
                    addCapturing(-1)
                    ctl.toast("Capture failed")
                }
            })
        } catch (ex: Exception) {
            FLog.e(TAG, "Extension capture could not be sent to the camera", ex)
            if (shots.remove(shot)) addCapturing(-1)
        }
    }

    // =====================================================================================================
    // Multi-frame captures
    // =====================================================================================================

    private fun baseExposure(): Pair<Long, Int>? {
        val r = ctl.lastResult ?: return null
        val t = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        return if (t > 0 && iso > 0) t to iso else null
    }

    private fun setManual(b: CaptureRequest.Builder, t: Long, iso: Int) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(t, 33_333_333L))
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
    }

    private fun jobCallback(j: Job) = object : CameraCaptureSession.CaptureCallback() {
        private var first = true

        override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            j.started++
            FLog.d(TAG, "${j.name}: exposure ${j.started}/${j.count} started after ${j.shot.age()} ms (frame $frameNumber)")
            if (first) {
                first = false
                ctl.playShutter()
            }
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResultAt = SystemClock.elapsedRealtime()
            val n = synchronized(j) {
                j.results += result
                j.results.size
            }
            FLog.d(TAG, "${j.name}: result $n/${j.count} after ${j.shot.age()} ms, " + Dbg.result(result))
        }

        override fun onCaptureSequenceCompleted(s: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
            FLog.d(TAG, "${j.name}: all exposures done after ${j.shot.age()} ms (last frame $frameNumber)")
        }

        override fun onCaptureSequenceAborted(s: CameraCaptureSession, sequenceId: Int) {
            FLog.w(TAG, "${j.name}: capture sequence aborted after ${j.shot.age()} ms")
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            FLog.w(TAG, "${j.name}: frame ${failure.frameNumber} failed, ${Dbg.failure(failure.reason)}")
            val finish = synchronized(j) {
                j.failed++
                j.frames.size + j.failed >= j.count
            }
            if (finish) ctl.io.post { finishJob(j) }
        }
    }

    private fun submit(j: Job, requests: List<CaptureRequest>) {
        val s = ctl.session ?: return
        try {
            job = j
            addCapturing(1)
            FLog.i(TAG, "${j.name}: ${requests.size} frames for ${j.shot.name}")
            requests.distinct().forEachIndexed { i, r -> FLog.d(TAG, "  request ${i + 1}: " + Dbg.request(r)) }
            s.captureBurst(requests, jobCallback(j), h)
            // Never leave the shutter blocked if the HAL drops frames without telling us.
            h.postDelayed({ if (job === j && !j.done) ctl.io.post { finishJob(j, force = true) } }, 20_000)
        } catch (e: Exception) {
            FLog.e(TAG, "captureBurst failed", e)
            job = null
            addCapturing(-1)
            ctl.toast("Capture failed")
        }
    }

    /** HDR: three exposures around the metered one, fused in native code. */
    private fun captureBracket() {
        val d = ctl.device ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stackReader ?: return
        val base = baseExposure()
        val isoR = c.isoRange
        val expR = c.exposureRange
        if (base == null || isoR == null || expR == null) {
            FLog.w(TAG, "HDR not possible: metered exposure=$base iso range=$isoR exposure range=$expR")
            ctl.toast("HDR needs manual exposure control")
            return
        }
        val (t0, iso0) = base
        // A bracket only helps when the scene has more range than the sensor. In dim light the sensor is the
        // limit, a long bright frame just smears, and the fused result turns flat: merge equal frames instead.
        if (iso0 >= max(isoR.lower * 16, 1600) || (t0 >= 30_000_000L && iso0 >= max(isoR.lower * 8, 800))) {
            captureDenoiseStack(d, c, p, reader, t0, iso0)
            return
        }
        val f = 2.0.pow(prefs[P.hdrStops].coerceIn(1, 3))
        // Dark frame: shorter exposure, then lower gain.
        var tU = (t0 / f).toLong().coerceAtLeast(expR.lower)
        var isoU = (iso0 * (t0 / f) / tU).toInt().coerceIn(isoR.lower, isoR.upper)
        // Bright frame: longer exposure up to 1/25 s, the rest as gain.
        val tO = min((t0 * f).toLong(), max(t0, 40_000_000L)).coerceAtMost(expR.upper) // hand-holdable
        val isoO = (iso0 * f * t0 / tO).toInt().coerceIn(isoR.lower, isoR.upper)
        if (tU <= 0) tU = t0
        if (isoU <= 0) isoU = iso0
        val e0 = t0.toDouble() * iso0
        val shot = shotFor(c, p, "_HDR", false)
        val j = Job(HDR, 3, shot)
        j.rel = floatArrayOf((tU.toDouble() * isoU / e0).toFloat(), 1f, (tO.toDouble() * isoO / e0).toFloat())
        j.iso = iso0
        FLog.i(TAG, "HDR bracket: base ${t0 / 1000}us ISO$iso0, under ${tU / 1000}us ISO$isoU, over ${tO / 1000}us ISO$isoO")
        try {
            val reqs = listOf(tU to isoU, t0 to iso0, tO to isoO).map { (t, iso) ->
                val b = stillBuilder(d, c, p, shot)
                setManual(b, t, iso)
                if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                b.addTarget(reader.surface)
                b.build()
            }
            submit(j, reqs)
        } catch (e: Exception) {
            FLog.e(TAG, "HDR bracket failed", e)
        }
    }

    /** Low light with HDR switched on: four frames of the metered exposure, merged for less noise. */
    private fun captureDenoiseStack(d: CameraDevice, c: CamInfo, p: Plan, reader: ImageReader, t0: Long, iso0: Int) {
        val shot = shotFor(c, p, "_MF", false)
        val j = Job(NIGHT, 4, shot)
        j.iso = iso0
        j.tone = 0f
        j.label = "Multi-frame noise reduction"
        FLog.i(TAG, "HDR skipped in low light (${t0 / 1000}us ISO$iso0): 4 frame merge instead")
        try {
            val b = stillBuilder(d, c, p, shot)
            setManual(b, t0, iso0)
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            b.addTarget(reader.surface)
            val req = b.build()
            submit(j, List(4) { req })
        } catch (e: Exception) {
            FLog.e(TAG, "Multi-frame capture failed", e)
        }
    }

    /** Night: N frames of the same exposure, shifted towards a longer shutter and lower gain, merged natively. */
    /** One full size YUV frame turned into a JPEG here: for sizes the camera does not hand out as JPEG. */
    private fun captureSingleYuv() {
        val d = ctl.device ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stackReader ?: return
        val shot = shotFor(c, p, "_HIRES", false)
        val j = Job(NIGHT, 1, shot)
        j.label = "Full sensor frame"
        j.iso = baseExposure()?.second ?: 100
        try {
            val b = stillBuilder(d, c, p, shot)
            b.addTarget(reader.surface)
            submit(j, listOf(b.build()))
        } catch (e: Exception) {
            FLog.e(TAG, "Full size frame failed", e)
        }
    }

    /**
     * Hi-Res where the camera gives nothing larger: a burst of full size frames, placed by the app on a grid of
     * twice the size. Short exposures, since blur within a frame cannot be undone, and the frames as plain as
     * the camera gives them: its smoothing takes the fine detail the merge is after, its sharpening adds edges
     * that are not there.
     */
    private fun captureSuper() {
        val d = ctl.device ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stackReader ?: return
        val size = p.stackSize ?: return
        if (!NativeProc.available) {
            ctl.toast("Native processing is not available")
            return
        }
        // Frames and result live in the app's memory together: as many frames as fit beside the result.
        val frame = size.width.toLong() * size.height * 3 / 2
        val rt = Runtime.getRuntime()
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val fit = ((free - frame * 4 - 64L * 1024 * 1024) / frame).toInt()
        val n = min(prefs[P.superFrames].coerceIn(2, 12), fit)
        if (n < 2) {
            FLog.w(TAG, "Super resolution: ${free / 1048576} MB free is too little for ${size.width * 2}x${size.height * 2}, one frame instead")
            ctl.toast("Not enough memory for the large size here")
            captureSingleYuv()
            return
        }
        val shot = shotFor(c, p, "_HIRES", false)
        val j = Job(SUPER, n, shot)
        j.label = "Super resolution"
        val base = baseExposure()
        val isoR = c.isoRange
        val expR = c.exposureRange
        var manual: Pair<Long, Int>? = null
        if (c.manualSensor && base != null && isoR != null && expR != null) {
            val (t0, iso0) = base
            val e = t0.toDouble() * iso0
            // 1/60 s at most, paid for with gain as far as the sensor's own gain goes.
            val top = min(isoR.upper, max(c.maxAnalogIso, iso0))
            var t = min(t0, 16_666_666L)
            var iso = (e / t).toInt()
            if (iso > top) {
                iso = top
                t = (e / iso).toLong()
            }
            t = t.coerceIn(expR.lower, expR.upper)
            iso = iso.coerceIn(isoR.lower, isoR.upper)
            manual = t to iso
            j.iso = iso
            FLog.i(TAG, "Super resolution x$n (${fit} would fit): metered ${t0 / 1000}us ISO$iso0 -> ${t / 1000}us ISO$iso")
        } else {
            j.iso = base?.second ?: 200
            FLog.i(TAG, "Super resolution x$n (${fit} would fit) with auto exposure (no manual sensor control)")
        }
        try {
            val b = stillBuilder(d, c, p, shot)
            manual?.let { setManual(b, it.first, it.second) } ?: run { if (c.aeLock) b.set(CaptureRequest.CONTROL_AE_LOCK, true) }
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            if (c.edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            val nr = listOf(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_FAST).firstOrNull { c.nrModes.contains(it) }
            if (nr != null) b.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)
            b.addTarget(reader.surface)
            val req = b.build()
            submit(j, List(n) { req })
        } catch (e: Exception) {
            FLog.e(TAG, "Super resolution burst failed", e)
            ctl.toast("Capture failed")
        }
    }

    private fun captureNightStack() {
        val d = ctl.device ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stackReader ?: return
        if (!NativeProc.available) {
            ctl.toast("Native processing is not available")
            return
        }
        val n = prefs[P.nightFrames].coerceIn(2, 12)
        val shot = shotFor(c, p, "_NIGHT", false)
        val j = Job(NIGHT, n, shot)
        val base = baseExposure()
        val isoR = c.isoRange
        val expR = c.exposureRange
        var manual: Pair<Long, Int>? = null
        if (c.manualSensor && base != null && isoR != null && expR != null) {
            val (t0, iso0) = base
            val e = t0.toDouble() * iso0
            // Trade gain for time, but stay hand-holdable (1/8 s).
            val floorIso = max(isoR.lower * 2, 100)
            var t = t0
            if (iso0 > floorIso) t = min((e / floorIso).toLong(), max(t0, 125_000_000L))
            t = t.coerceIn(expR.lower, expR.upper)
            var iso = (e / t).toInt().coerceIn(isoR.lower, isoR.upper)
            // Scene so dark that auto exposure ran out: give it half a stop more light.
            if (iso0 >= c.maxAnalogIso && t >= 60_000_000L) {
                t = min((t * 1.5).toLong(), 180_000_000L).coerceAtMost(expR.upper)
                iso = iso.coerceAtMost(isoR.upper)
            }
            manual = t to iso
            j.iso = iso
            FLog.i(TAG, "Night stack x$n: metered ${t0 / 1000}us ISO$iso0 -> ${t / 1000}us ISO$iso")
        } else {
            j.iso = base?.second ?: 800
            FLog.i(TAG, "Night stack x$n with auto exposure (no manual sensor control)")
        }
        try {
            val b = stillBuilder(d, c, p, shot)
            manual?.let { setManual(b, it.first, it.second) } ?: run { if (c.aeLock) b.set(CaptureRequest.CONTROL_AE_LOCK, true) }
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            b.addTarget(reader.surface)
            val req = b.build()
            submit(j, List(n) { req })
        } catch (e: Exception) {
            FLog.e(TAG, "Night stack failed", e)
        }
    }

    // =====================================================================================================
    // Stars
    // =====================================================================================================

    /**
     * Minutes of light from a phone that stands still: a short trial exposure tells how bright the sky is, then
     * exposures as long as stars stay points follow one after the other, each laid on the first when it arrives
     * (the sky turns meanwhile; the ground does not). Pressing the shutter again stops and keeps what there is.
     */
    private fun captureAstro() {
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val expR = c.exposureRange
        val isoR = c.isoRange
        if (!NativeProc.available || expR == null || isoR == null || ctl.stackReader == null) {
            ctl.toast("Stars need exposures set by the app, which this camera does not allow")
            return
        }
        // Zoomed in, the stars cross the picture's pixels faster.
        val per = Astro.longest(c.eqFocal * ctl.deviceZoom(c), expR.upper)
        val a = AstroRun(shotFor(c, p, "_STARS", false), prefs[P.astroSeconds].coerceIn(10, 900), per)
        val (pt, piso) = Astro.probe(per, expR.lower, isoR.lower, isoR.upper, c.maxAnalogIso)
        a.probeNs = pt
        a.probeIso = piso
        astro = a
        addCapturing(1)
        ctl._state.update { it.copy(longRunning = true, longStart = a.t0, longFrames = 0, longTotal = a.seconds * 1000L) }
        FLog.i(
            TAG,
            "Stars ${a.shot.name}: ${a.seconds} s of light wanted; one exposure may take ${per / 1_000_000} ms (lens ${"%.0f".format(c.eqFocal * ctl.deviceZoom(c))} mm, " +
                "sensor up to ${expR.upper / 1_000_000} ms); trial exposure ${pt / 1_000_000} ms at ISO $piso",
        )
        if (!astroShot(a, pt, piso)) ctl.io.post { finishAstro(a, "the trial exposure could not be asked for") }
    }

    /** Asks for one exposure of the stars sequence. */
    private fun astroShot(a: AstroRun, t: Long, iso: Int): Boolean {
        val d = ctl.device ?: return false
        val s = ctl.session ?: return false
        val c = ctl.cam ?: return false
        val p = ctl.plan ?: return false
        val reader = ctl.stackReader ?: return false
        if (a.done || a.stopping) return false
        return try {
            val b = stillBuilder(d, c, p, a.shot)
            setManual(b, t, iso)
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            b.addTarget(reader.surface)
            val nr = a.asked + 1
            val real = a.plan != null
            val what = if (real) "exposure ${nr - a.trials}" else "trial exposure $nr"
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    FLog.d(TAG, "Stars: $what started after ${a.age()} ms (frame $frameNumber)")
                    if (real && !a.sounded) {
                        a.sounded = true
                        ctl.playShutter()
                    }
                }

                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    lastResultAt = SystemClock.elapsedRealtime()
                    if (real) a.result = result
                    FLog.d(TAG, "Stars: result of $what after ${a.age()} ms, " + Dbg.result(result))
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    FLog.w(TAG, "Stars: $what failed, ${Dbg.failure(failure.reason)}")
                    a.arrived++
                    if (real) a.failed++
                    ctl.io.post { if (real) astroNext(a) else finishAstro(a, "the trial exposure failed") }
                }
            }, h)
            a.asked = nr
            if (real && a.startedAt == 0L) a.startedAt = SystemClock.elapsedRealtime()
            // An exposure the camera never delivers must not hold the shutter for ever.
            h.postDelayed({
                if (astro === a && !a.done && a.asked == nr && a.arrived < nr) ctl.io.post { finishAstro(a, "$what did not arrive") }
            }, t / 1_000_000 + 20_000)
            true
        } catch (e: Exception) {
            FLog.e(TAG, "Stars: exposure could not be asked for", e)
            false
        }
    }

    /** On the image thread: the next exposure, or the end. */
    private fun astroNext(a: AstroRun) {
        if (a.done) return
        val plan = a.plan
        // The time asked for is the time waited: another exposure only while at least half of it still fits.
        val spent = if (a.startedAt > 0L) SystemClock.elapsedRealtime() - a.startedAt else 0L
        val timeUp = plan != null && a.got >= 1 && spent + plan.exposureNs / 2_000_000L >= a.seconds * 1000L
        if (plan == null || a.stopping || a.got + a.failed >= plan.frames || a.failed >= 3 || timeUp) {
            finishAstro(
                a,
                when {
                    a.stopping -> "stopped by hand"
                    plan == null -> "no trial exposure"
                    a.failed >= 3 -> "three exposures failed"
                    timeUp -> "the time is up"
                    else -> "all exposures taken"
                },
            )
            return
        }
        h.post { if (!astroShot(a, plan.exposureNs, plan.iso)) ctl.io.post { finishAstro(a, "the next exposure could not be asked for") } }
    }

    private fun lumaMean(img: Image): Float {
        val pl = img.planes[0]
        val buf = pl.buffer
        val stride = pl.rowStride
        val stepX = max(1, img.width / 160)
        val stepY = max(1, img.height / 120)
        var sum = 0L
        var n = 0
        var y = 0
        while (y < img.height) {
            var i = y * stride
            val end = min(i + img.width, buf.limit())
            while (i < end) {
                sum += buf.get(i).toInt() and 0xFF
                n++
                i += stepX
            }
            y += stepY
        }
        return if (n > 0) sum.toFloat() / n else 0f
    }

    /** A frame of the stars sequence: the trial sets the exposure, every later one goes on the stack. */
    private fun onAstroImage(a: AstroRun, reader: ImageReader) {
        val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        var again = false
        try {
            if (a.done) return
            a.arrived++
            val c = ctl.cam
            val expR = c?.exposureRange
            val isoR = c?.isoRange
            if (a.plan == null) {
                if (c != null && expR != null && isoR != null) {
                    val mean = lumaMean(img)
                    a.trials++
                    val next = Astro.dimmer(a.probeNs, a.probeIso, expR.lower, isoR.lower)
                    if (mean > Astro.BLOWN && a.trials < 3 && next != null) {
                        // All white says nothing about how much less it has to be: once more with a sixteenth of the light.
                        FLog.i(TAG, "Stars: the trial exposure of ${a.probeNs / 1_000_000} ms at ISO ${a.probeIso} came out white (${"%.0f".format(mean)} of 255); trying ${next.first / 1_000_000.0} ms at ISO ${next.second}")
                        a.probeNs = next.first
                        a.probeIso = next.second
                        again = true
                    } else {
                        val plan = Astro.plan(a.seconds, a.per, expR.lower, isoR.lower, isoR.upper, c.maxAnalogIso, mean, a.probeNs, a.probeIso)
                        FLog.i(
                            TAG,
                            "Stars: the trial exposure came out at ${"%.1f".format(mean)} of 255: up to ${plan.frames} exposures of ${plan.exposureNs / 1_000_000} ms at ISO ${plan.iso} " +
                                "in ${a.seconds} s",
                        )
                        ctl._state.update { it.copy(longStart = SystemClock.elapsedRealtime(), longTotal = a.seconds * 1000L) }
                        a.plan = plan
                    }
                }
            } else {
            val w = img.width
            val hh = img.height
            val t0 = SystemClock.elapsedRealtime()
            val buf = a.buf ?: ByteBuffer.allocateDirect(w * hh * 3 / 2).also { a.buf = it }
            val pl = img.planes
            var n = -1
            if (NativeProc.packNv21(pl[0].buffer, pl[1].buffer, pl[2].buffer, w, hh, pl[0].rowStride, pl[1].rowStride, pl[1].pixelStride, buf) == 0) {
                if (a.handle == 0L) {
                    a.w = w
                    a.h = hh
                    val iso = a.plan?.iso ?: 800
                    a.handle = NativeProc.stackBegin(buf, w, hh, (1.5f + iso / 500f).coerceIn(1.5f, 10f))
                    if (a.handle != 0L) n = 1
                } else if (w == a.w && hh == a.h) {
                    n = NativeProc.stackAdd(a.handle, buf)
                }
            }
            if (n > 0) a.got = n else a.failed++
            FLog.d(TAG, "Stars: exposure ${a.got + a.failed} ${if (n > 0) "laid on the stack" else "could not be used"} in ${SystemClock.elapsedRealtime() - t0} ms, ${a.age()} ms in")
            // No tick here: the phone must not be shaken while it collects light.
            ctl._state.update { it.copy(longFrames = a.got) }
            }
        } catch (t: Throwable) {
            a.failed++
            FLog.e(TAG, "Stars: frame could not be added", t)
        } finally {
            img.close()
        }
        when {
            again -> h.post { if (!astroShot(a, a.probeNs, a.probeIso)) ctl.io.post { finishAstro(a, "the trial exposure could not be asked for") } }
            a.plan == null -> finishAstro(a, "the trial exposure could not be read")
            else -> astroNext(a)
        }
    }

    private fun stopAstro(a: AstroRun) {
        if (a.stopping) return
        a.stopping = true
        FLog.i(TAG, "Shutter: stars stopped by hand after ${a.age()} ms with ${a.got} of ${a.plan?.frames ?: "?"} exposures")
        // The exposure under way is given up; what arrived before is the picture.
        try {
            ctl.session?.abortCaptures()
        } catch (e: Exception) {
            FLog.w(TAG, "Stars: the running exposure could not be stopped", e)
        }
        ctl.io.post { finishAstro(a, "stopped by hand") }
    }

    private fun finishAstro(a: AstroRun, why: String) {
        synchronized(a) {
            if (a.done) return
            a.done = true
        }
        astro = null
        quietUntil = SystemClock.elapsedRealtime() + 2500
        val plan = a.plan
        FLog.i(TAG, "Stars ${a.shot.name}: ${a.got} of ${plan?.frames ?: 0} exposures in ${a.age()} ms, ${a.failed} failed ($why)")
        ctl._state.update { it.copy(longRunning = false, longTotal = 0) }
        addCapturing(-1)
        // The viewfinder comes back (after a stop it has to be asked for again).
        h.post { ctl.updateRepeating() }
        if (a.handle == 0L || a.got == 0) {
            if (a.handle != 0L) NativeProc.stackFree(a.handle)
            a.handle = 0
            a.buf = null
            ctl.toast("No picture: no exposure was finished")
            return
        }
        ctl._state.update { it.copy(processing = it.processing + 1) }
        proc.execute {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val out = a.buf ?: ByteBuffer.allocateDirect(a.w * a.h * 3 / 2)
                val rc = NativeProc.stackFinish(a.handle, out, 0f)
                if (rc != 0) throw IllegalStateException("native stack returned $rc")
                val each = (plan?.exposureNs ?: 0L) / 1e9
                encodeAndSave(out, a.w, a.h, a.shot, a.result, "Stars, ${a.got} exposures of ${"%.1f".format(each)} s at ISO ${plan?.iso ?: 0}")
            } catch (t: Throwable) {
                FLog.e(TAG, "Stars: processing failed", t)
                ctl.toast("Processing failed")
            } finally {
                NativeProc.stackFree(a.handle)
                a.handle = 0
                a.buf = null
                ctl._state.update { it.copy(processing = max(0, it.processing - 1)) }
                FLog.i(TAG, "Stars ${a.shot.name}: put together in ${SystemClock.elapsedRealtime() - t0} ms, ${a.shot.age()} ms after the shutter")
            }
        }
    }

    /** RAW stack: N Bayer frames merged into one DNG with less noise. */
    private fun captureRawStack() {
        val d = ctl.device ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.rawReader ?: return
        val n = prefs[P.rawStack].coerceIn(2, 12)
        val shot = shotFor(c, p, "_STACK", true)
        val j = Job(RAW, n, shot)
        try {
            val b = stillBuilder(d, c, p, shot)
            if (!ctl.manualExposure(c)) {
                val base = baseExposure()
                if (c.manualSensor && base != null) setManual(b, base.first, base.second) else if (c.aeLock) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
            }
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            b.addTarget(reader.surface)
            val req = b.build()
            submit(j, List(n) { req })
        } catch (e: Exception) {
            FLog.e(TAG, "RAW stack failed", e)
        }
    }

    // =====================================================================================================
    // Image arrival (io thread)
    // =====================================================================================================

    /** Which way up the next early picture of a maker's extension is. */
    @Volatile private var postRotation = 0

    /** The small early picture of a maker's extension: shown in the gallery button until the real photo is saved. */
    fun onPostview(reader: ImageReader) {
        val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        try {
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            var small = MediaSaver.thumbFromJpeg(bytes) ?: return
            // Without a note of its own on which way is up, it lies as the sensor does.
            val noted = runCatching {
                androidx.exifinterface.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                    .getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 0)
            }.getOrDefault(0)
            if (noted == 0 && postRotation != 0) {
                val m = android.graphics.Matrix().apply { postRotate(postRotation.toFloat()) }
                small = android.graphics.Bitmap.createBitmap(small, 0, 0, small.width, small.height, m, true)
            }
            FLog.d(TAG, "Postview ${img.width}x${img.height}, ${bytes.size / 1024} kB")
            ctl._state.update { it.copy(thumb = small) }
        } catch (t: Throwable) {
            FLog.w(TAG, "Postview could not be read: $t")
        } finally {
            img.close()
        }
    }

    fun onStillImage(reader: ImageReader) {
        val img = runCatching { reader.acquireNextImage() }
            .onFailure { FLog.w(TAG, "Still image could not be taken from the reader: $it") }.getOrNull() ?: return
        if (img.format == ImageFormat.YUV_420_888) {
            onPlainImage(img)
            return
        }
        val bytes: ByteArray
        val what = "${Dbg.format(img.format)} ${img.width}x${img.height}"
        try {
            val buf = img.planes[0].buffer
            bytes = ByteArray(buf.remaining())
            buf.get(bytes)
        } catch (t: Throwable) {
            FLog.e(TAG, "Cannot read still image $what", t)
            addCapturing(-1)
            return
        } finally {
            img.close()
        }
        val pending = shots.poll()
        if (pending == null) FLog.w(TAG, "Still image $what arrived without a shot waiting for it")
        val shot = pending ?: Shot(ctl.saver.name("IMG"), false, 0, false, true, false)
        FLog.i(
            TAG,
            "Shot ${shot.name}: image $what, ${bytes.size / 1024} kB, ${shot.age()} ms after the shutter" +
                (if (!shot.save) " (not saved: RAW only)" else "") + (if (ctl.intentMode) " (for another app)" else ""),
        )
        val group = shot.pick
        if (group != null) {
            val best = group.add(bytes)
            val first = group.first
            if (best == null || first == null) {
                addCapturing(-1)
                return
            }
            FLog.i(TAG, "Shot ${first.name}: sharpest of ${group.count} kept (sharpness ${group.scores()}), ${first.age()} ms after the shutter")
            finishStill(best, first)
            return
        }
        finishStill(bytes, shot)
    }

    /**
     * A photo that arrives as plain pixels, to be kept as PNG. They are copied out of the camera's buffer here,
     * which then is free for the next photo; the file is written on the processing thread.
     */
    private fun onPlainImage(img: Image) {
        val w = img.width
        val hh = img.height
        val buf: ByteBuffer
        try {
            buf = ByteBuffer.allocateDirect(w * hh * 3 / 2)
            val pl = img.planes
            val rc = NativeProc.packNv21(pl[0].buffer, pl[1].buffer, pl[2].buffer, w, hh, pl[0].rowStride, pl[1].rowStride, pl[1].pixelStride, buf)
            if (rc != 0) throw IllegalStateException("packNv21 returned $rc")
        } catch (t: Throwable) {
            FLog.e(TAG, "Cannot read still image YUV ${w}x$hh", t)
            shots.poll()
            addCapturing(-1)
            ctl.toast("Could not save the photo")
            return
        } finally {
            img.close()
        }
        val pending = shots.poll()
        if (pending == null) FLog.w(TAG, "Still image YUV ${w}x$hh arrived without a shot waiting for it")
        val shot = pending ?: Shot(ctl.saver.name("IMG"), false, 0, false, true, false)
        FLog.i(TAG, "Shot ${shot.name}: image YUV ${w}x$hh, plain pixels, ${shot.age()} ms after the shutter")
        proc.execute {
            try {
                if (!savePng(buf, null, w, hh, shot, shot.result ?: ctl.lastResult, "Kept without compression")) ctl.toast("Could not save the photo")
            } catch (t: Throwable) {
                FLog.e(TAG, "Shot ${shot.name}: the PNG could not be made", t)
                ctl.toast("Could not save the photo")
            } finally {
                addCapturing(-1)
                h.post { maybeBurst() }
            }
        }
    }

    /** What the app holds as pixels is saved as PNG: that is the format, and the picture is not too large to hold uncompressed. */
    private fun pngFor(w: Int, hh: Int): Boolean = Sizes.png(prefs) && !ctl.intentMode && w.toLong() * hh <= Sizes.PNG_MAX_AREA

    /**
     * NV21 pixels ([buf] or [arr]) to a saved PNG: turned upright, with look, watermark, tilt-shift or the page
     * cut-out drawn on the pixels themselves, and nothing compressed away. False when it could not be done.
     */
    private fun savePng(buf: ByteBuffer?, arr: ByteArray?, w: Int, hh: Int, shot: Shot, result: TotalCaptureResult?, comment: String): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val turned = shot.rotation % 180 != 0
        var bmp: Bitmap? = null
        try {
            var pic = Bitmap.createBitmap(if (turned) hh else w, if (turned) w else hh, Bitmap.Config.ARGB_8888)
            bmp = pic
            val rc = when {
                buf != null -> NativeProc.nv21ToBitmap(buf, w, hh, pic, shot.rotation, shot.mirror)
                arr != null -> NativeProc.nv21ArrayToBitmap(arr, w, hh, pic, shot.rotation, shot.mirror)
                else -> -9
            }
            if (rc != 0) throw IllegalStateException("the pixels could not be laid out (rc $rc)")
            val doc = if (shot.name.endsWith("_DOC")) prefs[P.docFilter] else null
            val look = if (doc != null) null else Looks.matrixFor(prefs[P.look], prefs[P.lookStrength])
            val mark = if (doc != null) "off" else prefs[P.watermark]
            val tilt = if (doc != null) null else shot.tilt
            val en = if (doc != null) 1f else shot.enlarge
            if (look != null || mark != "off" || doc != null || tilt != null || en > 1f) {
                val info = Finish.Info(
                    result?.get(CaptureResult.SENSOR_EXPOSURE_TIME), result?.get(CaptureResult.SENSOR_SENSITIVITY),
                    result?.get(CaptureResult.LENS_APERTURE),
                )
                val done = Finish.onPixels(pic, look, mark, info, doc, tilt, en)
                if (done != null) {
                    pic.recycle()
                    pic = done
                    bmp = done
                } else {
                    ctl.toast(if (doc != null) "The page could not be cut out: the whole photo is saved" else "Too large for a look, watermark or tilt-shift here: saved without")
                }
            }
            pic.setHasAlpha(false)
            return storePng(pic, shot, result, comment, t0)
        } catch (t: Throwable) {
            FLog.e(TAG, "${shot.name}: ${w}x$hh could not be made into a PNG", t)
            return false
        } finally {
            bmp?.recycle()
        }
    }

    /** An upright picture into the gallery as PNG; it stays the caller's. */
    private fun storePng(pic: Bitmap, shot: Shot, result: TotalCaptureResult?, comment: String, t0: Long): Boolean {
        // Shown at once: writing a PNG of a whole photo takes a moment.
        MediaSaver.thumbOf(pic)?.let { t -> ctl._state.update { it.copy(thumb = t) } }
        val exif = MediaSaver.ExifData(
            rotation = 0,
            exposureNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = result?.get(CaptureResult.SENSOR_SENSITIVITY),
            aperture = result?.get(CaptureResult.LENS_APERTURE),
            focalMm = result?.get(CaptureResult.LENS_FOCAL_LENGTH),
            location = if (prefs[P.location]) ctl.location.current() else null,
            comment = comment,
        )
        val uri = ctl.saver.savePng(pic, shot.name + ".png", exif) ?: return false
        FLog.i(TAG, "Shot ${shot.name}: PNG ${pic.width}x${pic.height}, nothing compressed away, ${SystemClock.elapsedRealtime() - t0} ms to make, ${shot.age()} ms after the shutter")
        ctl._state.update { it.copy(lastUri = uri, lastIsVideo = false) }
        return true
    }

    /**
     * A picture the app drew itself (a panorama); [bmp] is used up. PNG where that is the format and nothing has
     * to ride along that only a JPEG carries (what makes a viewer show a sphere as one).
     */
    private fun storeDrawn(bmp: Bitmap, shot: Shot, rotation: Int, mirror: Boolean, result: TotalCaptureResult?, comment: String, xmp: String? = null) {
        var pic = bmp
        var rot = rotation
        var flip = mirror
        try {
            if (xmp == null && pngFor(pic.width, pic.height)) {
                if (rot != 0 || flip) {
                    val m = Matrix().apply { postRotate(rot.toFloat()); if (flip) postScale(-1f, 1f) }
                    val up = Bitmap.createBitmap(pic, 0, 0, pic.width, pic.height, m, false)
                    if (up !== pic) {
                        pic.recycle()
                        pic = up
                    }
                    rot = 0
                    flip = false
                }
                pic.setHasAlpha(false)
                if (storePng(pic, shot, result, comment, SystemClock.elapsedRealtime())) return
            }
            val bos = ByteArrayOutputStream(pic.width * pic.height / 4)
            pic.compress(Bitmap.CompressFormat.JPEG, prefs[P.jpegQuality].coerceIn(50, 100), bos)
            store(bos.toByteArray(), shot, rot, flip, result, comment, xmp)
        } finally {
            pic.recycle()
        }
    }

    /** A photo as the camera made it: looks and watermark put on, saved, and shown in the corner. */
    private fun finishStill(bytes: ByteArray, shot: Shot) {
        if (ctl.plan?.label == "hires-hidden" || ctl.plan?.recipe?.kind == Recipe.STILL) {
            // Did the camera really fill the unlisted size, or scale a normal frame up?
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            FLog.i(TAG, "Shot ${shot.name}: the JPEG itself is ${o.outWidth}x${o.outHeight} (${o.outMimeType})")
            val want = ctl.plan?.stillSize
            if (want != null && o.outWidth > 0 && o.outWidth.toLong() * o.outHeight < want.width.toLong() * want.height * 9 / 10) {
                ctl.experimentFailed("the JPEG holds only ${o.outWidth}x${o.outHeight}")
            }
        }
        try {
            if (ctl.intentMode) {
                deliverToIntent(bytes, shot)
                return
            }
            var uri: Uri? = null
            var shown = bytes
            if (shot.save) {
                // Looks and watermarks need the pixels; HEIC files are kept as the camera made them.
                val doc = if (shot.name.endsWith("_DOC")) prefs[P.docFilter] else null
                val look = if (shot.heic || doc != null) null else Looks.matrixFor(prefs[P.look], prefs[P.lookStrength])
                val mark = if (shot.heic || doc != null) "off" else prefs[P.watermark]
                val tilt = if (shot.heic || doc != null) null else shot.tilt
                // Enlarging needs the pixels too; a HEIC file stays as the camera made it.
                val en = if (shot.heic || doc != null) 1f else shot.enlarge
                val finished = if (look != null || mark != "off" || doc != null || tilt != null || en > 1f) {
                    Finish.apply(bytes, null, shot.mirror, look, mark, null, prefs[P.jpegQuality], doc, tilt, en)
                } else {
                    null
                }
                if (finished == null && en > 1f && look == null && mark == "off" && tilt == null) {
                    ctl.toast("Too large to enlarge here: saved as the lens saw it")
                } else if (finished == null && (look != null || mark != "off" || doc != null || tilt != null)) {
                    ctl.toast(if (doc != null) "The page could not be cut out: the whole photo is saved" else "Too large for a look, watermark or tilt-shift here: saved without")
                }
                val ticket = shot.ticket
                if (ticket != null && !shot.heic && doc == null) {
                    // A motion photo: the picture is shown at once, the file is written when its clip is there.
                    val still = when {
                        finished != null -> ctl.saver.copyExif(finished, bytes)
                        shot.mirror -> ctl.saver.mirrorInPlace(bytes)
                        else -> bytes
                    }
                    MediaSaver.thumbFromJpeg(finished ?: bytes)?.let { t -> ctl._state.update { it.copy(thumb = t) } }
                    ticket.await { mp4, presentUs ->
                        proc.execute {
                            val file = if (mp4 != null) MediaSaver.motionPhoto(still, mp4, presentUs) else still
                            val moving = file !== still
                            val saved = ctl.saver.saveBytes(file, shot.name + (if (moving) "_MP" else "") + ".jpg", "image/jpeg")
                            FLog.i(
                                TAG,
                                "Shot ${shot.name}: " + (if (moving) "motion photo, clip of ${mp4!!.size / 1024} kB behind the picture" else "saved without a clip") +
                                    ", ${shot.age()} ms after the shutter",
                            )
                            if (saved == null) ctl.toast("Could not save the photo")
                            else ctl._state.update { it.copy(lastUri = saved, lastIsVideo = false) }
                        }
                    }
                    return
                }
                uri = when {
                    finished != null -> {
                        shown = finished
                        ctl.saver.saveJpegCopyExif(finished, bytes, shot.name + ".jpg")
                    }
                    shot.heic -> ctl.saver.saveBytes(bytes, shot.name + ".heic", "image/heic")
                    else -> ctl.saver.saveBytes(if (shot.mirror) ctl.saver.mirrorInPlace(bytes) else bytes, shot.name + ".jpg", "image/jpeg")
                }
                if (uri == null) ctl.toast("Could not save the photo")
            }
            val thumb = if (shot.heic) uri?.let { ctl.saver.thumbnail(it) } else MediaSaver.thumbFromJpeg(shown)
            ctl._state.update { it.copy(thumb = thumb ?: it.thumb, lastUri = uri ?: it.lastUri, lastIsVideo = if (uri != null) false else it.lastIsVideo) }
        } finally {
            addCapturing(-1)
            h.post { maybeBurst() }
        }
    }

    private fun deliverToIntent(bytes: ByteArray, shot: Shot) {
        val target = ctl.intentTarget
        var ok = false
        var uri: Uri? = target
        try {
            if (target != null) {
                ctl.app.contentResolver.openOutputStream(target)?.use {
                    it.write(bytes)
                    ok = true
                }
            } else {
                uri = ctl.saver.saveBytes(bytes, shot.name + ".jpg", "image/jpeg")
                ok = uri != null
            }
        } catch (t: Throwable) {
            FLog.e(TAG, "Cannot hand the picture to the calling app", t)
        }
        FLog.i(TAG, "Picture for the calling app: ${if (ok) "written" else "FAILED"} (${if (target != null) "to the place it asked for" else "to the gallery"})")
        ctl.emit(CamEvent.IntentResult(uri, ok))
    }

    fun onRawImage(reader: ImageReader) {
        val img = runCatching { reader.acquireNextImage() }
            .onFailure { FLog.w(TAG, "RAW image could not be taken from the reader: $it") }.getOrNull() ?: return
        val j = job
        if (j != null && j.kind == RAW && !j.done) {
            try {
                val plane = img.planes[0]
                val src = plane.buffer
                val copy = ByteBuffer.allocateDirect(src.remaining())
                copy.put(src)
                copy.rewind()
                val finish = synchronized(j) {
                    j.w = img.width
                    ctl.plan?.takeIf { it.label.startsWith("hires-hidden") }?.stackSize?.let { want ->
                        if (img.width.toLong() * img.height < want.width.toLong() * want.height * 9 / 10) {
                            ctl.experimentFailed("the frame holds only ${img.width}x${img.height}")
                        }
                    }
                    j.h = img.height
                    j.stride = plane.rowStride
                    j.frames += copy
                    j.frames.size + j.failed >= j.count
                }
                FLog.d(TAG, "${j.name}: RAW frame ${j.frames.size}/${j.count} ${img.width}x${img.height} stride ${plane.rowStride}, ${j.shot.age()} ms")
                if (finish) finishJob(j)
            } catch (t: Throwable) {
                FLog.e(TAG, "RAW frame copy failed", t)
                val finish = synchronized(j) {
                    j.failed++
                    j.frames.size + j.failed >= j.count
                }
                if (finish) finishJob(j)
            } finally {
                img.close()
            }
            return
        }
        FLog.d(TAG, "RAW image ${img.width}x${img.height} ts=${img.timestamp}")
        synchronized(rawLock) {
            rawImages[img.timestamp] = img
            while (rawImages.size > 3) {
                val first = rawImages.keys.first()
                FLog.w(TAG, "RAW image ts=$first dropped: no capture result with that timestamp came (${rawResults.size} results waiting)")
                rawImages.remove(first)?.close()
            }
        }
        matchRaw()
    }

    private fun rawResult(result: TotalCaptureResult, shot: Shot) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
        if (ts == null) {
            FLog.w(TAG, "Shot ${shot.name}: result has no sensor timestamp, the RAW frame cannot be matched")
            return
        }
        synchronized(rawLock) {
            rawResults[ts] = result to shot
            while (rawResults.size > 8) rawResults.remove(rawResults.keys.first())
        }
        ctl.io.post { matchRaw() }
    }

    private fun matchRaw() {
        while (true) {
            var img: Image? = null
            var pair: Pair<TotalCaptureResult, Shot>? = null
            synchronized(rawLock) {
                val ts = rawImages.keys.firstOrNull { it in rawResults }
                if (ts != null) {
                    img = rawImages.remove(ts)
                    pair = rawResults.remove(ts)
                }
            }
            val i = img ?: return
            val (result, shot) = pair ?: return
            try {
                FLog.d(TAG, "Shot ${shot.name}: RAW frame matched after ${shot.age()} ms")
                val uri = saveDng(null, i, result, shot, 1)
                if (uri != null && !shot.save) ctl._state.update { it.copy(lastUri = uri, lastIsVideo = false) }
                if (uri == null) ctl.toast("Could not save the RAW file")
            } finally {
                i.close()
            }
        }
    }

    fun onStackImage(reader: ImageReader) {
        astro?.let { a ->
            onAstroImage(a, reader)
            return
        }
        val st = stream
        if (st != null) {
            val latest = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
            try {
                val pano = st.pano
                val sphere = st.sphere
                if (st.done) {
                    // already finished, frame not needed
                } else if (sphere != null) {
                    val before = sphere.frames
                    sphere.add(latest, st.exposureNs, st.skewNs)
                    st.n = sphere.frames
                    val g = sphere.guide
                    ctl._pano.value = g
                    if (st.n != before) {
                        ctl.frameTaken()
                        ctl._state.update { it.copy(longFrames = st.n, panoFast = g.fast) }
                    } else if (ctl._state.value.panoFast != g.fast) {
                        ctl._state.update { it.copy(panoFast = g.fast) }
                    }
                } else if (pano != null) {
                    pano.add(latest)
                    st.n = pano.frames
                    if (st.n <= 3 || st.n % 30 == 0) FLog.d(TAG, "${st.label}: frame ${st.n}, ${pano.pasted} strips, ${st.age()} ms in")
                    if (pano.pasted != st.shown && pano.started) {
                        st.shown = pano.pasted
                        pano.preview()?.let { small ->
                            // sensor frame -> upright view
                            val turn = (((ctl.cam?.orientation ?: 90) % 360) + 360) % 360
                            st.view = if (turn == 0) small else Bitmap.createBitmap(small, 0, 0, small.width, small.height, Matrix().apply { postRotate(turn.toFloat()) }, false)
                            st.grow = (pano.growSide + turn / 90) % 4
                        }
                    }
                    ctl._pano.value = PanoGuide(
                        PanoType.SWEEP, running = true, grow = if (st.view != null) st.grow else -1, fill = pano.fill, ratio = pano.ratio,
                        fast = pano.tooFast, strip = st.view, done = pano.pasted, note = if (pano.tooFast) "Slow down" else null,
                    )
                    val s = ctl._state.value
                    if (s.longFrames != pano.pasted || s.panoFast != pano.tooFast) ctl._state.update { it.copy(longFrames = pano.pasted, panoFast = pano.tooFast) }
                } else {
                    foldFrame(st, latest)
                }
            } catch (t: Throwable) {
                st.failed++
                FLog.e(TAG, "${st.label}: frame could not be added", t)
            } finally {
                latest.close()
            }
            if (!st.done && (st.age() >= st.limitMs || st.pano?.full == true || st.sphere?.full == true || st.sphere?.failed != null)) finishStream(st)
            return
        }
        val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return
        val j = job
        if (j == null && SystemClock.elapsedRealtime() < quietUntil) {
            img.close() // frames still on their way after a long exposure ended
            return
        }
        if (j == null || j.kind == RAW || j.done) {
            FLog.w(TAG, "Stack frame ${img.width}x${img.height} dropped: ${if (j == null) "no job" else if (j.done) "job already finished" else "job is a RAW stack"}")
            img.close()
            return
        }
        var ok = false
        try {
            val w = img.width
            val hh = img.height
            val t0 = SystemClock.elapsedRealtime()
            val out = ByteBuffer.allocateDirect(w * hh * 3 / 2)
            val pl = img.planes
            val rc = NativeProc.packNv21(pl[0].buffer, pl[1].buffer, pl[2].buffer, w, hh, pl[0].rowStride, pl[1].rowStride, pl[1].pixelStride, out)
            if (rc == 0) {
                val n = synchronized(j) {
                    j.w = w
                    j.h = hh
                    j.frames += out
                    j.frames.size
                }
                ok = true
                FLog.d(
                    TAG,
                    "${j.name}: frame $n/${j.count} ${w}x$hh copied in ${SystemClock.elapsedRealtime() - t0} ms " +
                        "(row stride ${pl[0].rowStride}, chroma stride ${pl[1].rowStride}/${pl[1].pixelStride}), ${j.shot.age()} ms",
                )
            } else {
                FLog.w(TAG, "packNv21 returned $rc")
            }
        } catch (t: Throwable) {
            FLog.e(TAG, "Stack frame copy failed", t)
        } finally {
            img.close()
        }
        val finish = synchronized(j) {
            if (!ok) j.failed++
            j.frames.size + j.failed >= j.count
        }
        if (finish) finishJob(j)
    }

    // =====================================================================================================
    // Processing
    // =====================================================================================================

    private fun finishJob(j: Job, force: Boolean = false) {
        synchronized(j) {
            if (j.done) return
            j.done = true
        }
        if (force) FLog.w(TAG, "${j.name} timed out with ${j.frames.size}/${j.count} frames")
        FLog.i(
            TAG,
            "${j.name}: ${j.frames.size}/${j.count} frames in ${j.shot.age()} ms, ${j.failed} failed, ${j.results.size} results" +
                if (j.frames.isEmpty()) " - nothing to process" else ", processing",
        )
        addCapturing(-1)
        if (j.frames.isEmpty()) {
            job = null
            ctl.toast("Capture failed")
            ctl.experimentFailed("no frame arrived")
            return
        }
        ctl._state.update { it.copy(processing = it.processing + 1) }
        proc.execute {
            val t0 = SystemClock.elapsedRealtime()
            try {
                if (j.kind == RAW) processRaw(j) else processYuv(j)
            } catch (t: Throwable) {
                FLog.e(TAG, "${j.name}: processing failed", t)
                ctl.toast("Processing failed")
            } finally {
                j.frames.clear()
                job = null
                ctl._state.update { it.copy(processing = max(0, it.processing - 1)) }
                FLog.i(TAG, "${j.name} ${j.shot.name}: processed in ${SystemClock.elapsedRealtime() - t0} ms, ${j.shot.age()} ms after the shutter")
            }
        }
    }

    /** Super resolution: the frames become one picture of twice the size; a plain merge if that does not work out. */
    private fun processSuper(j: Job) {
        val w = j.w
        val hh = j.h
        var frames: Array<ByteBuffer>? = synchronized(j) { j.frames.toTypedArray() }
        val result = synchronized(j) { j.results.firstOrNull() }
        val count = frames!!.size
        // The frames were asked for with little noise reduction: more noise per frame than a night stack sees.
        val sigma = (1f + j.iso / 300f).coerceIn(1f, 8f)
        val t0 = SystemClock.elapsedRealtime()
        val big = if (count >= 2) try {
            ByteArray(w * 2 * hh * 2 * 3 / 2)
        } catch (e: OutOfMemoryError) {
            FLog.w(TAG, "${j.name}: no memory for ${w * 2}x${hh * 2}")
            null
        } else null
        val rc = if (big != null) NativeProc.superNv21(frames, w, hh, 0, sigma, big) else -9
        // Frames that went into the picture, and how many of the four places between the pixels they filled.
        val used = if (rc > 0) rc and 0xff else 0
        val places = if (rc > 0) rc shr 8 else 0
        if (big != null && used >= SUPER_MIN) {
            FLog.i(
                TAG,
                "${j.name}: $used of $count frames of ${w}x$hh -> ${w * 2}x${hh * 2}, $places of 4 places between the pixels filled, " +
                    "sigma ${"%.1f".format(sigma)}: ${SystemClock.elapsedRealtime() - t0} ms",
            )
            if (places <= 1) ctl.toast("The phone stood still: this photo is cleaner, not finer")
            // The frames are done with: their memory is what the JPEG encoder needs now.
            frames = null
            synchronized(j) { j.frames.clear() }
            encodeAndSave(big, w * 2, hh * 2, j.shot, result, "Super resolution, $used of $count frames, $places of 4 places")
            return
        }
        // One or two frames would be an enlargement and nothing more: the normal size is the honest one.
        FLog.w(TAG, "${j.name}: super resolution not possible (rc $rc: $used of $count frames usable), plain merge at ${w}x$hh")
        if (rc > 0) ctl.toast("Too much moved between the frames: saved at the normal size")
        val f = frames ?: return
        val out = if (f.size == 1) f[0] else ByteBuffer.allocateDirect(w * hh * 3 / 2)
        if (f.size > 1 && NativeProc.mergeNv21(f, w, hh, 0, sigma, 0f, out) != 0) throw IllegalStateException("native merge failed")
        encodeAndSave(out, w, hh, j.shot, result, "Stack, $count frames")
    }

    private fun processYuv(j: Job) {
        if (j.kind == SUPER) {
            processSuper(j)
            return
        }
        val w = j.w
        val hh = j.h
        val frames = synchronized(j) { j.frames.toTypedArray() }
        val result = synchronized(j) { j.results.firstOrNull() }
        val size = w * hh * 3 / 2
        // A single frame is saved as it is; no second copy of what can be 75 MB.
        val out = if (frames.size == 1) frames[0] else ByteBuffer.allocateDirect(size)
        val tMerge = SystemClock.elapsedRealtime()
        val how = when {
            frames.size == 1 -> "single frame kept"
            j.kind == HDR && frames.size == j.count -> "exposure fusion, relative exposures ${j.rel.joinToString { "%.2f".format(it) }}"
            j.kind == HDR -> "frame missing, middle frame kept"
            else -> "merge, sigma ${"%.1f".format((1.5f + j.iso / 500f).coerceIn(1.5f, 10f))} tone ${j.tone} (ISO ${j.iso})"
        }
        val rc = when {
            frames.size == 1 -> 0
            j.kind == HDR && frames.size == j.count -> NativeProc.fuseNv21(frames, w, hh, 1, j.rel, out)
            j.kind == HDR -> {
                // A frame went missing: keep the best single one rather than fusing the wrong pair.
                out.put(frames[min(1, frames.size - 1)].duplicate().apply { rewind() })
                0
            }
            else -> {
                val sigma = (1.5f + j.iso / 500f).coerceIn(1.5f, 10f)
                NativeProc.mergeNv21(frames, w, hh, 0, sigma, j.tone, out)
            }
        }
        if (rc != 0) throw IllegalStateException("native merge returned $rc")
        FLog.d(TAG, "${j.name}: ${frames.size} x ${w}x$hh, $how: ${SystemClock.elapsedRealtime() - tMerge} ms")
        encodeAndSave(out, w, hh, j.shot, result, (if (j.kind == HDR) "HDR bracket" else j.label.ifEmpty { "Night stack" }) + ", ${frames.size} frames")
    }

    private fun encodeAndSave(out: ByteBuffer, w: Int, hh: Int, shot: Shot, result: TotalCaptureResult?, comment: String) {
        if (out.isDirect && pngFor(w, hh) && savePng(out, null, w, hh, shot, result, comment)) return
        val nv21 = ByteArray(w * hh * 3 / 2)
        out.rewind()
        out.get(nv21)
        encodeAndSave(nv21, w, hh, shot, result, comment, png = !out.isDirect)
    }

    /** NV21 pixels to a saved picture: look, watermark, EXIF, thumbnail. A PNG where that is the format, else a JPEG. */
    private fun encodeAndSave(nv21: ByteArray, w: Int, hh: Int, shot: Shot, result: TotalCaptureResult?, comment: String, png: Boolean = true) {
        if (png && pngFor(w, hh) && savePng(null, nv21, w, hh, shot, result, comment)) return
        val size = w * hh * 3 / 2
        val tJpeg = SystemClock.elapsedRealtime()
        val bos = ByteArrayOutputStream(size / 6)
        val quality = prefs[P.jpegQuality].coerceIn(50, 100)
        YuvImage(nv21, ImageFormat.NV21, w, hh, null).compressToJpeg(Rect(0, 0, w, hh), quality, bos)
        var jpeg = bos.toByteArray()
        FLog.d(TAG, "${shot.name}: JPEG ${w}x$hh ${jpeg.size / 1024} kB in ${SystemClock.elapsedRealtime() - tJpeg} ms")
        var rotation = shot.rotation
        var mirror = shot.mirror
        val look = Looks.matrixFor(prefs[P.look], prefs[P.lookStrength])
        val mark = prefs[P.watermark]
        val tilt = shot.tilt
        if (look != null || mark != "off" || tilt != null || shot.enlarge > 1f) {
            val info = Finish.Info(
                result?.get(CaptureResult.SENSOR_EXPOSURE_TIME), result?.get(CaptureResult.SENSOR_SENSITIVITY),
                result?.get(CaptureResult.LENS_APERTURE),
            )
            Finish.apply(jpeg, rotation, mirror, look, mark, info, quality, tilt = tilt, enlarge = shot.enlarge)?.let {
                jpeg = it
                rotation = 0
                mirror = false
            }
        }
        store(jpeg, shot, rotation, mirror, result, comment)
    }

    /** A sweep smears what a camera at rest would not: where the scene is dim, a quarter of the exposure time at four times the gain. */
    private fun shortExposure(b: CaptureRequest.Builder, c: CamInfo, floorNs: Long = 4_000_000L): Boolean {
        val r = ctl.lastResult ?: return false
        val range = c.isoRange ?: return false
        val t = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return false
        var iso = (r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return false).toLong()
        // Gain the camera adds after the sensor counts too, or the strip comes out darker than the viewfinder.
        if (Build.VERSION.SDK_INT >= 24) iso = iso * (r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100
        if (!c.manualSensor || t <= floorNs + 1_000_000L || iso <= 0) return false
        val ceiling = min(range.upper, max(c.maxAnalogIso, 1600)).toLong()
        if (iso >= ceiling) return false
        val gain = min(min(4f, t.toFloat() / floorNs), ceiling.toFloat() / iso)
        if (gain < 1.3f) return false
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, (t / gain).toLong())
        b.set(CaptureRequest.SENSOR_SENSITIVITY, (iso * gain).toInt().coerceIn(range.lower, range.upper))
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
        return true
    }

    private fun store(jpeg: ByteArray, shot: Shot, rotation: Int, mirror: Boolean, result: TotalCaptureResult?, comment: String, xmp: String? = null) {
        val exif = MediaSaver.ExifData(
            rotation = rotation,
            mirror = mirror,
            exposureNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = result?.get(CaptureResult.SENSOR_SENSITIVITY),
            aperture = result?.get(CaptureResult.LENS_APERTURE),
            focalMm = result?.get(CaptureResult.LENS_FOCAL_LENGTH),
            location = if (prefs[P.location]) ctl.location.current() else null,
            comment = comment,
            xmp = xmp,
        )
        val uri = ctl.saver.saveJpegWithExif(jpeg, shot.name + ".jpg", exif)
        if (uri == null) {
            ctl.toast("Could not save the photo")
            return
        }
        val thumb = ctl.saver.thumbnail(uri) ?: MediaSaver.thumbFromJpeg(jpeg)
        ctl._state.update { it.copy(thumb = thumb ?: it.thumb, lastUri = uri, lastIsVideo = false) }
    }

    // =====================================================================================================
    // Long exposure
    // =====================================================================================================

    /**
     * Full size frames run into a running result for as long as the exposure lasts: the brightest value of
     * every pixel for light trails and light painting, the mean for smooth water and moving crowds.
     */
    private fun captureLong() {
        val d = ctl.device ?: return
        val s = ctl.session ?: return
        val c = ctl.cam ?: return
        val p = ctl.plan ?: return
        val reader = ctl.stackReader ?: return
        val view = ctl.previewSurface ?: return
        if (!NativeProc.available) {
            ctl.toast("Native processing is not available")
            return
        }
        val sweep = ctl.mode == Mode.PANORAMA
        val kind = if (sweep) ctl.panoType() else PanoType.SWEEP
        val type = prefs[P.longType]
        // A sweep is over in a minute and a half; going from dot to dot takes as long as it takes.
        val secs = if (!sweep) prefs[P.longSeconds] else if (kind == PanoType.SWEEP) 90 else 1200
        val label = when {
            sweep -> kind.label.lowercase()
            type == "smooth" -> "smooth long exposure"
            type == "paint" -> "light painting"
            else -> "light trails"
        }
        val size = p.stackSize
        val engine = if (sweep && size != null && ctl.panoBySensor()) {
            PanoEngine(kind, ctl.motion, c.orientation, c.isFront, ctl.focalRel(c, size), ctl.learned.value(ctl.lensKey(c)) ?: 1f, c.realtimeStamps, ctl.panoRound())
        } else {
            null
        }
        val suffix = when {
            !sweep -> "_LONG"
            kind == PanoType.SPHERE -> "_SPHERE"
            kind == PanoType.WIDE -> "_WIDE"
            kind == PanoType.FISHEYE -> "_FISHEYE"
            else -> "_PANO"
        }
        val st = Stream(
            shotFor(c, p, suffix, false), type != "smooth", if (secs <= 0) 900_000L else secs * 1000L, label,
            if (sweep && engine == null) StripPano() else null, engine,
        )
        if (engine != null) st.lensKey = ctl.lensKey(c)
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            ctl.applyCommon(b, c, p, forStill = false)
            // One exposure and one colour balance for the whole run, or the result flickers.
            if (c.aeLock) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
            if (c.awbLock) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            // A sweep smears what a camera at rest would not.
            if (sweep && kind == PanoType.SWEEP && shortExposure(b, c)) FLog.i(TAG, "$label: exposure shortened for the sweep, gain raised to match")
            // Frame by frame from the hand: no longer than 1/60 s where the sensor's gain can make up for it.
            if (sweep && kind != PanoType.SWEEP && shortExposure(b, c, 16_600_000L)) FLog.i(TAG, "$label: exposure shortened towards 1/60 s for frames from the hand, gain raised to match")
            b.addTarget(view)
            b.addTarget(reader.surface)
            val req = b.build()
            FLog.i(TAG, "$label for ${if (secs <= 0) "as long as wanted" else "$secs s"} -> ${st.shot.name}: " + Dbg.request(req))
            if (engine != null) ctl.motion.start()
            stream = st
            addCapturing(1)
            if (sweep) ctl._pano.value = PanoGuide(kind, running = true, note = if (kind == PanoType.SWEEP) null else "Hold still")
            ctl._state.update { it.copy(longRunning = true, longStart = st.t0, longFrames = 0) }
            s.setRepeatingRequest(
                req,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        if (st.result == null) st.result = result
                        st.exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        st.skewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
                        // The viewfinder's own bookkeeping (frame counter, live numbers) keeps running.
                        ctl.previewCallback.onCaptureCompleted(s, request, result)
                    }
                },
                h,
            )
            // Ends on time even when the frames stop coming.
            h.postDelayed({ if (stream === st) ctl.io.post { finishStream(st) } }, st.limitMs + 400)
        } catch (e: Exception) {
            FLog.e(TAG, "$label could not start", e)
            if (stream === st) {
                stream = null
                addCapturing(-1)
                ctl._state.update { it.copy(longRunning = false) }
            }
            ctl.toast("Long exposure failed")
        }
    }

    private fun foldFrame(st: Stream, img: Image) {
        val w = img.width
        val hh = img.height
        val size = w * hh * 3 / 2
        if (st.acc == null) {
            st.w = w
            st.h = hh
            st.acc = ByteBuffer.allocateDirect(if (st.lighten) size else size * 2)
            st.tmp = ByteBuffer.allocateDirect(size)
        }
        if (w != st.w || hh != st.h) return
        val t0 = SystemClock.elapsedRealtime()
        val pl = img.planes
        var rc = NativeProc.packNv21(pl[0].buffer, pl[1].buffer, pl[2].buffer, w, hh, pl[0].rowStride, pl[1].rowStride, pl[1].pixelStride, st.tmp!!)
        if (rc == 0) rc = NativeProc.longAdd(st.acc!!, st.tmp!!, w, hh, if (st.lighten) 0 else 1, st.n)
        if (rc != 0) {
            st.failed++
            FLog.w(TAG, "${st.label}: frame rejected ($rc)")
            return
        }
        st.n++
        if (st.n <= 3 || st.n % 20 == 0) FLog.d(TAG, "${st.label}: frame ${st.n} ${w}x$hh added in ${SystemClock.elapsedRealtime() - t0} ms, ${st.age()} ms in")
        ctl._state.update { it.copy(longFrames = st.n) }
    }

    /** Runs on the image thread, like the frames themselves. */
    private fun finishStream(st: Stream) {
        if (st.done) return
        st.done = true
        quietUntil = SystemClock.elapsedRealtime() + 2000
        stream = null
        FLog.i(TAG, "${st.label}: ${st.n} frames in ${st.age()} ms, ${st.failed} failed")
        h.post { ctl.updateRepeating() }
        addCapturing(-1)
        ctl._pano.value = null
        ctl._state.update { it.copy(longRunning = false, panoFast = false) }
        val acc = st.acc
        val pano = st.pano
        val sphere = st.sphere
        if (sphere != null) ctl.motion.stop()
        if (st.n == 0 || (acc == null && pano == null && sphere == null)) {
            pano?.release()
            sphere?.release()
            ctl.toast(
                when {
                    sphere?.failed != null -> sphere.failed!!
                    sphere != null && sphere.type == PanoType.SWEEP -> "No panorama: turn the phone to one side after pressing the shutter"
                    sphere != null -> "No panorama: hold the phone still on a dot until it is taken"
                    else -> "No picture: the camera sent no frames"
                },
            )
            return
        }
        ctl._state.update { it.copy(processing = it.processing + 1) }
        proc.execute {
            try {
                if (sphere != null) {
                    val began = SystemClock.elapsedRealtime()
                    val r = sphere.result()
                    // What the frames said about the lens is kept for the next panorama through it.
                    val key = st.lensKey
                    if (key != null && sphere.lensSure) {
                        val known = sphere.lensTotal
                        if (known in 0.3f..3.5f && kotlin.math.abs(known - (ctl.learned.value(key) ?: 1f)) > 0.001f) {
                            ctl.learned.measured(key, known)
                            FLog.i(TAG, "${st.shot.name}: this lens' focal length is ${"%.4f".format(known)} of what the camera reports, remembered")
                        }
                    }
                    sphere.release()
                    if (r == null) {
                        ctl.toast(if (sphere.type == PanoType.SWEEP) "Panorama too short: turn the phone further" else "Panorama could not be put together")
                        return@execute
                    }
                    val bmp = r.bitmap
                    FLog.i(TAG, "${st.shot.name}: ${r.what}, ${bmp.width}x${bmp.height}, put together in ${SystemClock.elapsedRealtime() - began} ms")
                    // Already upright and the right way round: the canvas is fixed to the ground, not to the phone.
                    storeDrawn(bmp, st.shot, 0, false, st.result, r.what, r.xmp)
                    return@execute
                }
                if (pano != null) {
                    val bmp = pano.result()
                    pano.release()
                    if (bmp == null) {
                        ctl.toast("Panorama too short: turn the phone further")
                        return@execute
                    }
                    FLog.i(TAG, "${st.shot.name}: panorama ${bmp.width}x${bmp.height}")
                    storeDrawn(bmp, st.shot, st.shot.rotation, st.shot.mirror, st.result, "Panorama, ${pano.frames} frames")
                    return@execute
                }
                acc!!
                val size = st.w * st.h * 3 / 2
                val out = if (st.lighten) {
                    acc
                } else {
                    ByteBuffer.allocateDirect(size).also { o ->
                        val rc = NativeProc.longMean(acc, o, size)
                        if (rc != 0) throw IllegalStateException("longMean returned $rc")
                    }
                }
                encodeAndSave(out, st.w, st.h, st.shot, st.result, "Long exposure (${st.label}), ${st.n} frames, ${st.age() / 1000} s")
            } catch (t: Throwable) {
                FLog.e(TAG, "${st.label}: processing failed", t)
                ctl.toast("Processing failed")
            } finally {
                st.acc = null
                st.tmp = null
                ctl._state.update { it.copy(processing = max(0, it.processing - 1)) }
            }
        }
    }

    private fun processRaw(j: Job) {
        val c = ctl.cam ?: return
        val frames = synchronized(j) { j.frames.toTypedArray() }
        val result = synchronized(j) { j.results.minByOrNull { it.get(CaptureResult.SENSOR_TIMESTAMP) ?: Long.MAX_VALUE } }
            ?: throw IllegalStateException("no capture result for the RAW stack")
        val chars = physicalChars(result) ?: c.chars
        if (frames.size == 1) {
            saveDng(RawFrame(frames[0], j.w, j.h, j.stride), null, result, j.shot, 1)
            return
        }
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val dyn = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = when {
            dyn != null && dyn.size >= 4 -> dyn.average().toInt()
            pattern != null -> (0 until 4).sumOf { pattern.getOffsetForIndex(it and 1, it shr 1) } / 4
            else -> 64
        }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val np = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val s = np?.map { it.first }?.average()?.toFloat() ?: 2e-4f
        val o = np?.map { it.second }?.average()?.toFloat() ?: 1e-6f
        // Averaging gains precision; keep it by scaling into the unused top bits.
        val scale = when {
            white * 4 <= 65535 -> 4
            white * 2 <= 65535 -> 2
            else -> 1
        }
        val out = ByteBuffer.allocateDirect(j.stride * j.h)
        val tMerge = SystemClock.elapsedRealtime()
        val rc = NativeProc.mergeRaw16(frames, j.w, j.h, j.stride, 0, black, white, s, o, scale, out, j.stride)
        if (rc != 0) throw IllegalStateException("native RAW merge returned $rc")
        FLog.i(
            TAG,
            "RAW stack: ${frames.size} frames ${j.w}x${j.h} merged in ${SystemClock.elapsedRealtime() - tMerge} ms, black $black white $white " +
                "scale $scale noise S=$s O=$o (${if (np == null) "defaults" else "from the camera"})",
        )
        val uri = saveDng(RawFrame(out, j.w, j.h, j.stride), null, result, j.shot, scale)
        if (uri == null) ctl.toast("Could not save the RAW file")
        else ctl._state.update { it.copy(lastUri = uri, lastIsVideo = false) }
    }

    /** A logical camera delivers RAW from whichever lens is active; the DNG must describe that sensor. */
    private fun physicalChars(result: CaptureResult): CameraCharacteristics? {
        if (Build.VERSION.SDK_INT < 29) return null
        // A held lens delivers the frame whatever lens the camera would have picked itself.
        val id = ctl.heldVia() ?: result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: return null
        return ctl.catalog.info(id)?.chars
    }

    /** What the held lens itself reported for this frame, where the camera passes it on. */
    private fun physicalResult(result: TotalCaptureResult): CaptureResult? {
        val id = ctl.heldVia() ?: return null
        return if (Build.VERSION.SDK_INT >= 31) result.physicalCameraTotalResults[id] else null
    }

    /** The framing the user saw, inside the active array of the sensor that produced the RAW frame. */
    private fun zoomRect(result: CaptureResult, chars: CameraCharacteristics, maxRes: Boolean): Rect? {
        val c = ctl.cam ?: return null
        val p = ctl.plan ?: return null
        val active = DngWriter.activeArray(chars, maxRes) ?: return null
        var rect: Rect? = null
        val physicalId = if (Build.VERSION.SDK_INT >= 29) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
        if (Build.VERSION.SDK_INT >= 35 && physicalId != null) {
            rect = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_SENSOR_CROP_REGION)?.let { Rect(it) }
        }
        if (rect == null) {
            val f: Float = if (physicalId != null && c.isLogical) {
                val phys = ctl.catalog.info(physicalId)
                if (phys != null && phys.eqFocal > 0f && c.eqFocal > 0f) ctl.deviceZoom(c) * c.eqFocal / phys.eqFocal else ctl.deviceZoom(c)
            } else {
                ctl.deviceZoom(c)
            }
            if (f < 1.02f) return aspectCrop(Rect(active), p)?.takeIf { it != active }
            val w = (active.width() / f).toInt()
            val hh = (active.height() / f).toInt()
            val l = active.left + (active.width() - w) / 2
            val t = active.top + (active.height() - hh) / 2
            rect = Rect(l, t, l + w, t + hh)
        }
        return aspectCrop(rect, p)
    }

    private fun aspectCrop(r: Rect, p: Plan): Rect? {
        val s = p.stillSize ?: return r
        val want = s.ratio()
        val have = r.width().toFloat() / r.height()
        return when {
            want > have * 1.02f -> {
                val nh = (r.width() / want).toInt()
                Rect(r.left, r.top + (r.height() - nh) / 2, r.right, r.top + (r.height() - nh) / 2 + nh)
            }
            want < have / 1.02f -> {
                val nw = (r.height() * want).toInt()
                Rect(r.left + (r.width() - nw) / 2, r.top, r.left + (r.width() - nw) / 2 + nw, r.bottom)
            }
            else -> r
        }
    }

    private fun saveDng(frame: RawFrame?, image: Image?, logical: TotalCaptureResult, shot: Shot, levelScale: Int): Uri? {
        val c = ctl.cam ?: return null
        val result: CaptureResult = physicalResult(logical) ?: logical
        val chars = physicalChars(logical) ?: c.chars
        val cropMode = when (prefs[P.rawZoom]) {
            "tag" -> RawCrop.TAG
            "crop" -> RawCrop.CROP
            else -> RawCrop.FULL
        }
        val fw = frame?.width ?: image!!.width
        val fh = frame?.height ?: image!!.height
        val zoom = if (cropMode == RawCrop.FULL) null else zoomRect(result, chars, DngWriter.isMaxRes(chars, fw, fh))
        val writer = prefs[P.dngWriter]
        // The system's writer knows the usual colour pattern only.
        val grouped = DngWriter.groups(chars, result, fw, fh) != null
        // A phone whose data the system's writer has refused twice (a tag it wants is missing) is not asked again.
        val refused = "dngcreator:${c.id}"
        val own = image == null || writer == "own" || grouped || (writer == "auto" && (zoom != null || levelScale != 1)) ||
            (writer == "auto" && ctl.learned.skip(refused))
        val name = shot.name + ".dng"
        FLog.d(
            TAG,
            "DNG $name: ${if (own) "built-in writer" else "DngCreator"} (setting '$writer'), zoom handling $cropMode, crop ${zoom?.toShortString() ?: "none"}, " +
                "level scale $levelScale, sensor of camera ${if (chars === c.chars) c.id else "behind ${c.id} (physical)"}",
        )
        fun ownWrite(): Uri? = ctl.saver.saveStream(name, "image/x-adobe-dng") { os ->
            val f = frame ?: RawFrame(image!!.planes[0].buffer, image.width, image.height, image.planes[0].rowStride)
            DngWriter.write(os, f, DngWriter.Params(chars, result, shot.rotation, cropMode, zoom, levelScale))
        }
        if (own) return ownWrite()
        val uri = ctl.saver.saveStream(name, "image/x-adobe-dng", attempt = true) { os ->
            DngCreator(chars, result).use { dc ->
                dc.setOrientation(MediaSaver.orientationTag(shot.rotation, false))
                if (prefs[P.location]) ctl.location.current()?.let { dc.setLocation(it) }
                dc.writeImage(os, image!!)
            }
        }
        if (uri != null) return uri
        ctl.learned.failed(refused)
        FLog.w(TAG, "DngCreator failed, using the built-in writer" + if (ctl.learned.skip(refused)) " (from now on without asking it first)" else "")
        return ownWrite()
    }

    /** The camera is closing: drop everything that has not reached the processing stage. */
    fun abort() {
        if (shots.isNotEmpty() || (job != null && job?.done == false) || stage != IDLE) {
            FLog.w(TAG, "Camera closing: dropped ${shots.size} unsaved shot(s), stack job=${job?.name}, waiting stage=${STAGES[stage]}")
        }
        cancelCountdown()
        burst = false
        if (seqActive) stopSequence("camera closing")
        stream?.let { st ->
            // What was collected so far is still a picture.
            ctl.io.post { finishStream(st) }
        }
        astro?.let { a -> ctl.io.post { finishAstro(a, "camera closing") } }
        stage = IDLE
        stageThen = null
        shots.clear()
        val j = job
        if (j != null && !j.done) {
            synchronized(j) { j.done = true }
            j.frames.clear()
            job = null
        }
        synchronized(rawLock) {
            rawImages.values.forEach { runCatching { it.close() } }
            rawImages.clear()
            rawResults.clear()
        }
    }

    companion object {
        private const val TAG = "still"
        private const val BEST_OF = 3
        private const val IDLE = 0
        private const val WAIT_PRECAPTURE = 1
        private const val WAIT_CONVERGED = 2
        private const val WAIT_AF = 3
        private const val WAIT_SCREEN = 4
        private val STAGES = arrayOf("nothing", "flash metering to start", "exposure to settle", "focus", "screen flash")
        private const val HDR = 0
        private const val NIGHT = 1
        private const val RAW = 2
        private const val SUPER = 3

        /** Fewer usable frames than this and Hi-Res saves the normal size. */
        private const val SUPER_MIN = 3
    }
}
