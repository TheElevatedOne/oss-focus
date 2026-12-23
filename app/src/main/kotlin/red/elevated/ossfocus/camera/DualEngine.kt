package red.elevated.ossfocus.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.media.GlCompositor
import red.elevated.ossfocus.media.MediaSaver
import red.elevated.ossfocus.settings.P
import java.io.ByteArrayOutputStream

/** Where the second picture of a dual view comes from. [lens]: a lens of the main camera, else a camera of its own. */
class DualSource(val key: String, val label: String, val cam: CamInfo, val lens: String?)

/**
 * Dual view: two cameras at once (back and front, or two lenses of the back camera), drawn into one picture
 * by [GlCompositor]. It runs beside the ordinary camera path, which is closed meanwhile: two plain
 * viewfinder streams, automatic exposure and focus, and the zoom of the first camera.
 */
internal class DualEngine(private val ctl: CameraController, private val recorder: VideoRecorder) {
    private var gl: GlCompositor? = null
    private var devA: CameraDevice? = null
    private var devB: CameraDevice? = null
    private var sessA: CameraCaptureSession? = null
    private var sessB: CameraCaptureSession? = null
    private var surfA: Surface? = null
    private var camA: CamInfo? = null
    private var gen = 0
    private var startedAt = 0L
    private var shown = false

    /** Upright size of the composed picture. */
    var canvas = Size(1080, 1440)
        private set
    var running = false
        private set
    var recording = false
        private set

    private val watchdog = Runnable {
        if (running && !shown) fail("no picture after ${SystemClock.elapsedRealtime() - startedAt} ms")
    }

    /** The viewfinder size a camera gives two of at once: 4:3 up to 1440x1080, which every level promises. */
    fun pick(c: CamInfo): Size? {
        val all = c.previewSizes().filter { it.width <= 1920 && it.height <= 1440 }
        val four = all.filter { kotlin.math.abs(it.width * 3 - it.height * 4) <= it.height / 50 && it.height <= 1080 }
        return four.maxByOrNull { it.area() } ?: all.filter { it.height <= 1080 }.maxByOrNull { it.area() } ?: all.maxByOrNull { it.area() }
    }

    /** The composed size for a layout: the first camera's shape for picture-in-picture, 9:16 for the split view. */
    fun canvasFor(main: CamInfo, layout: Int): Size {
        if (layout == GlCompositor.SPLIT) return Size(1080, 1920)
        val s = pick(main) ?: Size(1440, 1080)
        val long = maxOf(s.width, s.height)
        val short = minOf(s.width, s.height)
        // Even numbers: video encoders ask for them.
        return Size(1080, (1080L * long / short).toInt() / 2 * 2)
    }

    @SuppressLint("MissingPermission")
    fun start(screen: Surface, main: CamInfo, second: DualSource, mainLens: String?, layout: Int, swapped: Boolean) {
        stop()
        val my = ++gen
        val sizeA = pick(main)
        val sizeB = pick(second.cam)
        if (sizeA == null || sizeB == null) {
            ctl.h.post { fail("no viewfinder size on camera ${if (sizeA == null) main.id else second.cam.id}") }
            return
        }
        canvas = canvasFor(main, layout)
        camA = main
        running = true
        shown = false
        startedAt = SystemClock.elapsedRealtime()
        val g = GlCompositor()
        g.layout = layout
        g.swapped = swapped
        gl = g
        FLog.i(
            TAG,
            "Dual view: camera ${main.id} ${Dbg.size(sizeA)} with " + (second.lens?.let { "its lenses ${mainLens ?: "?"} and $it" } ?: "camera ${second.cam.id} ${Dbg.size(sizeB)}") +
                ", composed ${canvas.width}x${canvas.height}, ${if (layout == GlCompositor.SPLIT) "split" else "picture in picture"}",
        )
        g.onFrames = { a, b ->
            if (!shown && a > 0 && b > 0) {
                shown = true
                ctl.h.post {
                    if (my == gen && running) {
                        FLog.i(TAG, "Dual view shows both pictures after ${SystemClock.elapsedRealtime() - startedAt} ms")
                        ctl.h.removeCallbacks(watchdog)
                        ctl.dualReady()
                    }
                }
            }
        }
        g.start(
            screen, canvas, sizeA, main.orientation % 180 != 0, sizeB, second.cam.orientation % 180 != 0,
            ready = { sa, sb -> ctl.h.post { if (my == gen && running) open(my, main, second, mainLens, sa, sb) } },
            failed = { t -> ctl.h.post { if (my == gen) fail("drawing did not start: $t") } },
        )
        ctl.h.postDelayed(watchdog, 9000)
    }

    @SuppressLint("MissingPermission")
    private fun open(my: Int, main: CamInfo, second: DualSource, mainLens: String?, sa: Surface, sb: Surface) {
        surfA = sa
        val manager = ctl.catalog.manager
        fun opener(c: CamInfo, then: (CameraDevice) -> Unit) = object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (my != gen || !running) {
                    d.close()
                    return
                }
                FLog.d(TAG, "Dual view: camera ${c.id} is open")
                then(d)
            }

            override fun onDisconnected(d: CameraDevice) {
                d.close()
                if (my == gen) fail("camera ${c.id} was taken away")
            }

            override fun onError(d: CameraDevice, error: Int) {
                d.close()
                if (my == gen) fail("camera ${c.id} error $error ${Dbg.deviceError(error)}")
            }
        }
        try {
            if (second.lens != null) {
                // Two lenses of one camera: one session, each stream bound to its lens.
                manager.openCamera(main.id, opener(main) { d ->
                    devA = d
                    session(my, d, main, listOf(sa to mainLens, sb to second.lens), zoom = false) { sessA = it }
                }, ctl.h)
            } else {
                // Both cameras are opened before either is configured, as running two at once asks for.
                manager.openCamera(main.id, opener(main) { da ->
                    devA = da
                    manager.openCamera(second.cam.id, opener(second.cam) { db ->
                        devB = db
                        session(my, da, main, listOf(sa to null), zoom = true) { sessA = it }
                        session(my, db, second.cam, listOf(sb to null), zoom = false) { sessB = it }
                    }, ctl.h)
                }, ctl.h)
            }
        } catch (e: Exception) {
            fail("cameras did not open: $e")
        }
    }

    private fun session(
        my: Int, d: CameraDevice, c: CamInfo, outs: List<Pair<Surface, String?>>, zoom: Boolean, done: (CameraCaptureSession) -> Unit,
    ) {
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (my != gen || !running) return
                done(s)
                runCatching { s.setRepeatingRequest(request(d, c, outs.map { it.first }, zoom), null, ctl.h) }
                    .onFailure { fail("camera ${c.id} did not start streaming: $it") }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (my == gen) fail("camera ${c.id} refused the streams")
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                val cfgs = outs.map { (surface, lens) -> OutputConfiguration(surface).also { o -> if (lens != null) o.setPhysicalCameraId(lens) } }
                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, cfgs, ctl.camExecutor, cb))
            } else {
                @Suppress("DEPRECATION")
                d.createCaptureSession(outs.map { it.first }, cb, ctl.h)
            }
        } catch (e: Exception) {
            fail("camera ${c.id} session: $e")
        }
    }

    private fun request(d: CameraDevice, c: CamInfo, targets: List<Surface>, zoom: Boolean): CaptureRequest {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        targets.forEach { b.addTarget(it) }
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        if (zoom) ctl.applyZoomTo(b, c)
        return b.build()
    }

    /** The zoom of the first camera moved. */
    fun zoomChanged() {
        val s = sessA ?: return
        val d = devA ?: return
        val c = camA ?: return
        val t = surfA ?: return
        if (devB == null) return // two lenses of one camera keep their whole view
        runCatching { s.setRepeatingRequest(request(d, c, listOf(t), true), null, ctl.h) }
    }

    fun setLayout(layout: Int, swapped: Boolean, corner: Int) {
        gl?.let {
            it.layout = layout
            it.swapped = swapped
            it.corner = corner
        }
    }

    fun toggleRecording() {
        if (recording) stopRecording() else startRecording()
    }

    private fun startRecording() {
        val g = gl ?: return
        if (!running || !shown) return
        val prefs = ctl.prefs
        // Lying on its side, as a camera would deliver it: the size every encoder knows.
        val size = Size(canvas.height, canvas.width)
        val hevc = prefs[P.videoCodec] == "hevc"
        val spec = VideoSpec(size, 30, hevc = hevc, bitrate = VideoRecorder.bitrate(size.width, size.height, 30, hevc, prefs[P.videoBitrate]))
        val audio = prefs[P.videoAudio] && ctl.app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val surface = try {
            recorder.prepareSurface(spec)
        } catch (t: Throwable) {
            ctl.toast("Recording could not start")
            return
        }
        val turn = (90 + ctl.deviceOrientation) % 360
        if (!recorder.start(spec, audio, turn, if (prefs[P.location]) ctl.location.current() else null, null)) {
            recorder.releaseSurface()
            ctl.toast("Recording could not start")
            return
        }
        g.setEncoder(surface, size.width, size.height, turned = true)
        recording = true
        FLog.i(TAG, "Dual view recording: ${spec.describe()}, audio=$audio, turned by $turn")
        ctl.dualRecording(true, null)
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        // The drawing lets go of the encoder before the recorder closes it.
        gl?.detachEncoder()
        val uri = recorder.stop()
        recorder.releaseSurface()
        FLog.i(TAG, "Dual view recording stopped: ${uri ?: "nothing saved"}")
        ctl.dualRecording(false, uri)
    }

    /** One composed frame as a photo. */
    fun photo() {
        val g = gl ?: return
        if (!running || !shown) return
        val turn = ctl.deviceOrientation
        val name = ctl.saver.name("IMG", "_DUAL")
        val quality = ctl.prefs[P.jpegQuality].coerceIn(50, 100)
        ctl.dualCapturing(1)
        g.photo { bmp ->
            ctl.io.post {
                try {
                    if (bmp == null) {
                        ctl.toast("No picture to save yet")
                        return@post
                    }
                    val up = if (turn != 0) {
                        Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(turn.toFloat()) }, true).also { if (it !== bmp) bmp.recycle() }
                    } else {
                        bmp
                    }
                    if (Sizes.png(ctl.prefs) && up.width.toLong() * up.height <= Sizes.PNG_MAX_AREA) {
                        // The picture as it was drawn, nothing compressed away.
                        up.setHasAlpha(false)
                        val small = MediaSaver.thumbOf(up)
                        val kept = ctl.saver.savePng(
                            up, "$name.png",
                            MediaSaver.ExifData(rotation = 0, location = if (ctl.prefs[P.location]) ctl.location.current() else null, comment = "Dual view"),
                        )
                        up.recycle()
                        FLog.i(TAG, "Dual view photo $name as PNG -> ${kept ?: "not saved"}")
                        if (kept == null) ctl.toast("Could not save the photo") else ctl.dualSaved(kept, small)
                        return@post
                    }
                    val bos = ByteArrayOutputStream(up.width * up.height / 4)
                    up.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                    up.recycle()
                    val jpeg = bos.toByteArray()
                    val exif = MediaSaver.ExifData(rotation = 0, location = if (ctl.prefs[P.location]) ctl.location.current() else null, comment = "Dual view")
                    val uri = ctl.saver.saveJpegWithExif(jpeg, "$name.jpg", exif)
                    FLog.i(TAG, "Dual view photo $name: ${jpeg.size / 1024} kB -> ${uri ?: "not saved"}")
                    if (uri == null) ctl.toast("Could not save the photo") else ctl.dualSaved(uri, MediaSaver.thumbFromJpeg(jpeg))
                } catch (t: Throwable) {
                    FLog.e(TAG, "Dual view photo failed", t)
                    ctl.toast("Could not save the photo")
                } finally {
                    ctl.dualCapturing(-1)
                }
            }
        }
    }

    private fun fail(why: String) {
        if (!running) return
        FLog.w(TAG, "Dual view ended: $why")
        stop()
        ctl.dualFailed(why)
    }

    /** Ends everything: recording, both cameras, the drawing. */
    fun stop() {
        gen++
        ctl.h.removeCallbacks(watchdog)
        if (recording) stopRecording()
        val had = running
        running = false
        shown = false
        runCatching { sessA?.close() }
        runCatching { sessB?.close() }
        runCatching { devA?.close() }
        runCatching { devB?.close() }
        sessA = null
        sessB = null
        devA = null
        devB = null
        surfA = null
        camA = null
        gl?.close()
        gl = null
        if (had) FLog.d(TAG, "Dual view closed")
    }

    companion object {
        private const val TAG = "dual"
    }
}
