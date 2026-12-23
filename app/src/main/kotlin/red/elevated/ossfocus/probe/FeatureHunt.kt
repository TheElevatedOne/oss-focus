package red.elevated.ossfocus.probe

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import red.elevated.ossfocus.camera.CamInfo
import red.elevated.ossfocus.camera.CameraCatalog
import red.elevated.ossfocus.camera.Sizes
import red.elevated.ossfocus.camera.VendorTags
import red.elevated.ossfocus.camera.area
import red.elevated.ossfocus.camera.ratio
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.profile.Recipe
import red.elevated.ossfocus.profile.Win
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Feature hunt: tries every recipe whose keys a camera lists and keeps what works. A photo size counts when
 * the file really has that many pixels and more detail than a scaled-up picture would; a frame rate counts
 * when the frames arrive at that rate. Must run while the viewfinder is closed. Nothing is saved to the gallery.
 */
class FeatureHunt(private val catalog: CameraCatalog) {
    private val thread = HandlerThread("hunt").apply { start() }
    private val h = Handler(thread.looper)
    @Volatile var cancelled = false

    fun run(progress: (String) -> Unit): JSONObject {
        val root = JSONObject().put("recipesKnown", JSONArray(catalog.recipes.map { it.id }))
        try {
            if (Build.VERSION.SDK_INT < 29) return root.put("skipped", "Android 10 or newer is needed to set a maker's keys")
            val listed = runCatching { catalog.manager.cameraIdList.toList() }.getOrDefault(emptyList())
            val hidden = catalog.probeHiddenIds(listed.toSet(), 256)
            val cams = JSONObject()
            val found = LinkedHashMap<String, List<Win>>()
            for (id in listed + hidden) {
                if (cancelled) break
                val o = try {
                    camera(id, id in hidden, found, progress)
                } catch (t: Throwable) {
                    FLog.e(TAG, "hunt on camera $id crashed", t)
                    JSONObject().put("error", t.toString())
                }
                cams.put(id, o)
            }
            root.put("cameras", cams)
            if (cancelled) {
                root.put("cancelled", true)
            } else {
                catalog.won.put(found)
                catalog.applyWins()
                FLog.i(TAG, "Feature hunt done: " + (summary(root).joinToString(" | ").ifEmpty { "nothing to try" }))
            }
        } finally {
            thread.quitSafely()
        }
        return root
    }

    @RequiresApi(29)
    private fun camera(id: String, hidden: Boolean, found: MutableMap<String, List<Win>>, progress: (String) -> Unit): JSONObject {
        val o = JSONObject().put("hidden", hidden)
        val info = try {
            CamInfo(id, catalog.manager.getCameraCharacteristics(id), hidden, catalog.manager)
        } catch (e: Exception) {
            return o.put("error", "characteristics: $e")
        }
        val recipes = catalog.recipes.filter { it.applies(info) }
        o.put("recipes", JSONArray(recipes.map { it.id }))
        if (recipes.isEmpty()) return o
        val tests = JSONArray()
        val wins = ArrayList<Win>()

        // Photo sizes above everything the camera lists.
        val listedTop = maxOf(
            info.sizes(ImageFormat.JPEG).firstOrNull()?.area() ?: 0L,
            if (Build.VERSION.SDK_INT >= 31) info.maxResSizes(ImageFormat.JPEG).firstOrNull()?.area() ?: 0L else 0L,
        )
        val stills = recipes.filter { it.kind == Recipe.STILL }.map { it to it.stillTargets(info, listedTop).take(2) }.filter { it.second.isNotEmpty() }
        val recorder = info.recorderSizes()
        // Besides what the recipe names: the largest size of each shape (the makers' apps record 16:9 only, a 4:3
        // sensor has more to give) at 60 fps, and 720p at 60 and 120.
        val also = ArrayList<Pair<Size, Int>>()
        for (ratio in listOf(16f / 9, 4f / 3)) {
            recorder.filter { kotlin.math.abs(it.ratio() - ratio) / ratio < 0.02f && it.area() <= 4096L * 3072 }.maxByOrNull { it.area() }?.let { also += it to 60 }
        }
        recorder.firstOrNull { it.width == 1280 && it.height == 720 }?.let {
            also += it to 60
            also += it to 120
        }
        val videos = recipes.filter { it.kind == Recipe.VIDEO }.map { r ->
            r to (r.videoTargets(info) + also).distinct().filter { (s, fps) -> s in recorder && !Sizes.listedFps(info, s, fps) }
                .sortedWith(compareBy({ -it.first.area() }, { it.second })).take(7)
        }.filter { it.second.isNotEmpty() }
        if (stills.isEmpty() && videos.isEmpty()) return o.put("note", "nothing above what the camera lists to ask for")

        // A camera that does not open (an id behind another camera, a HAL that went down) is left alone.
        var dead = false
        fun done(t: JSONObject): JSONObject {
            if (t.has("open")) dead = true
            tests.put(t)
            return t
        }

        fun photos(custom: Boolean) {
            for ((r, sizes) in stills) {
                if ((r.sessionType != 0) != custom) continue
                for (size in sizes) {
                    if (cancelled || dead) return
                    progress("Camera $id: ${mp(size)} photo, ${r.maker} way")
                    val t = done(still(id, info, r, size))
                    when (t.optString("verdict")) {
                        "real" -> wins += Win(r, size)
                        "unsure" -> wins += Win(r, size, unsure = true)
                    }
                    // The largest size that works is enough for one recipe.
                    if (t.optString("verdict") == "real") break
                }
            }
        }

        fun rates(custom: Boolean) {
            for ((r, targets) in videos) {
                if ((r.sessionType != 0) != custom) continue
                for ((size, fps) in targets) {
                    if (cancelled || dead) return
                    progress("Camera $id: ${size.width}x${size.height} at $fps fps, ${r.maker} way")
                    val t = video(id, info, r, size, fps)
                    if (t.optBoolean("ok") && !cancelled) {
                        // Would it have worked without the recipe? Only for the report.
                        t.put("plainFps", video(id, info, null, size, fps).optDouble("fps", 0.0))
                        wins += Win(r, size, fps)
                    }
                    done(t)
                }
            }
        }

        if (stills.isNotEmpty()) {
            // What an ordinary photo of this scene measures, to read the numbers below against.
            info.sizes(ImageFormat.JPEG).firstOrNull()?.let { size ->
                progress("Camera $id: an ordinary photo to compare with")
                val ref = still(id, info, null, size)
                o.put("reference", ref)
                if (ref.has("open")) {
                    o.put("tests", tests)
                    return o.put("note", "the camera did not open")
                }
            }
        }
        // Ordinary sessions first: a session type of the maker's is the one thing a camera may take badly.
        photos(custom = false)
        rates(custom = false)
        photos(custom = true)
        rates(custom = true)
        o.put("tests", tests)
        if (dead) o.put("note", "the camera stopped opening")
        if (wins.isNotEmpty()) found[id] = wins
        return o
    }

    private fun mp(s: Size) = "%.0f MP".format(s.area() / 1e6)

    private class Opened(val device: CameraDevice?, val error: AtomicReference<String?>)

    @SuppressLint("MissingPermission")
    private fun open(id: String): Opened {
        val opened = CountDownLatch(1)
        val ref = AtomicReference<CameraDevice?>()
        val err = AtomicReference<String?>()
        try {
            catalog.manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    ref.set(d)
                    opened.countDown()
                }

                override fun onDisconnected(d: CameraDevice) {
                    err.compareAndSet(null, "disconnected")
                    runCatching { d.close() }
                    opened.countDown()
                }

                override fun onError(d: CameraDevice, error: Int) {
                    err.compareAndSet(null, "device error $error")
                    runCatching { d.close() }
                    opened.countDown()
                }
            }, h)
        } catch (e: Exception) {
            err.set("exception: $e")
            return Opened(null, err)
        }
        if (!opened.await(6, TimeUnit.SECONDS)) err.compareAndSet(null, "timeout")
        return Opened(ref.get()?.takeIf { err.get() == null }, err)
    }

    /** A session of the recipe's type with its tags as session parameters; null when the camera says no. */
    @RequiresApi(29)
    private fun session(d: CameraDevice, r: Recipe?, outs: List<OutputConfiguration>, template: Int, o: JSONObject, setup: (CaptureRequest.Builder) -> Unit): CameraCaptureSession? {
        val configured = CountDownLatch(1)
        val ref = AtomicReference<CameraCaptureSession?>()
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                ref.set(s)
                configured.countDown()
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                configured.countDown()
            }
        }
        val t0 = SystemClock.elapsedRealtime()
        val cfg = SessionConfiguration(r?.sessionType ?: SessionConfiguration.SESSION_REGULAR, outs, { h.post(it) }, cb)
        val b = d.createCaptureRequest(template)
        setup(b)
        if (r != null) {
            VendorTags.apply(b, r.sessionTags)
            VendorTags.apply(b, r.requestTags)
        }
        cfg.sessionParameters = b.build()
        d.createCaptureSession(cfg)
        if (!configured.await(8, TimeUnit.SECONDS)) {
            o.put("session", "timeout")
            return null
        }
        val s = ref.get()
        o.put("session", if (s != null) "ok" else "rejected").put("configureMs", SystemClock.elapsedRealtime() - t0)
        return s
    }

    /**
     * One photo of [size] the way [r] says (null: the plain way, for a listed size). The result says what
     * the file holds and whether that is real detail ("verdict": real, unsure, scaled, or failed).
     */
    @RequiresApi(29)
    private fun still(id: String, info: CamInfo, r: Recipe?, size: Size): JSONObject {
        val o = JSONObject().put("kind", Recipe.STILL).put("size", "${size.width}x${size.height}").put("verdict", "failed")
        if (r != null) o.put("recipe", r.id).put("sessionType", r.sessionType)
        val op = open(id)
        val d = op.device ?: return o.put("open", op.error.get() ?: "failed")
        val pvSize = Sizes.preview(info, size.ratio())
        var preview: ImageReader? = null
        var still: ImageReader? = null
        try {
            // The same layout the viewfinder uses: a display stream and the JPEG.
            preview = ImageReader.newInstance(pvSize.width, pvSize.height, ImageFormat.PRIVATE, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            still = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            preview.setOnImageAvailableListener({ rd -> runCatching { rd.acquireLatestImage()?.close() } }, h)
            val gotImage = CountDownLatch(1)
            val jpeg = AtomicReference<ByteArray?>()
            still.setOnImageAvailableListener({ rd ->
                runCatching {
                    rd.acquireNextImage()?.use { img ->
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        jpeg.set(bytes)
                    }
                }.onFailure { FLog.w(TAG, "hunt: the photo could not be read", it) }
                gotImage.countDown()
            }, h)
            val pv = preview.surface
            val st = still.surface
            val s = session(d, r, listOf(OutputConfiguration(pv), OutputConfiguration(st)), CameraDevice.TEMPLATE_PREVIEW, o) {}
                ?: return o

            val frames = CountDownLatch(10)
            val pb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            pb.addTarget(pv)
            if (r != null) {
                VendorTags.apply(pb, r.sessionTags)
                VendorTags.apply(pb, r.requestTags)
            }
            s.setRepeatingRequest(pb.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    frames.countDown()
                }
            }, h)
            val running = frames.await(6, TimeUnit.SECONDS)
            o.put("preview", if (running) "ok" else "stalled")
            if (!running) return o
            // A moment for focus and exposure: the detail measure needs a sharp picture.
            Thread.sleep(900)

            val done = CountDownLatch(1)
            val failure = AtomicReference<String?>()
            val stillResult = AtomicReference<TotalCaptureResult?>()
            val sb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            sb.addTarget(st)
            sb.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            if (r != null) {
                VendorTags.apply(sb, r.sessionTags)
                VendorTags.apply(sb, r.requestTags)
                VendorTags.apply(sb, r.stillTags)
            }
            val t0 = SystemClock.elapsedRealtime()
            s.capture(sb.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    stillResult.set(result)
                    done.countDown()
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, f: CaptureFailure) {
                    failure.set("failed, reason ${f.reason}")
                    done.countDown()
                }
            }, h)
            if (!done.await(15, TimeUnit.SECONDS)) return o.put("capture", "timeout")
            stillResult.get()?.let { told(it, o) }
            failure.get()?.let { return o.put("capture", it) }
            if (!gotImage.await(10, TimeUnit.SECONDS)) return o.put("capture", "result but no image")
            o.put("capture", "ok").put("captureMs", SystemClock.elapsedRealtime() - t0)
            runCatching { s.stopRepeating() }
            runCatching { s.close() }
            val bytes = jpeg.get() ?: return o.put("capture", "image not readable")
            judge(bytes, size, o)
        } catch (t: Throwable) {
            o.put("exception", t.toString())
            FLog.w(TAG, "hunt: photo $size on camera $id" + (r?.let { " (${it.id})" } ?: ""), t)
        } finally {
            op.error.get()?.let { o.put("device", it) }
            runCatching { d.close() }
            Thread.sleep(if (r != null && r.sessionType != 0) 900 else 250)
            runCatching { preview?.close() }
            runCatching { still?.close() }
        }
        FLog.i(TAG, "hunt: camera $id photo ${size.width}x${size.height}" + (r?.let { " (${it.id})" } ?: " (plain)") + " -> " + brief(o))
        return o
    }

    /** What the JPEG holds: its real pixel count, and whether that is detail or a scaled-up picture. */
    private fun judge(bytes: ByteArray, asked: Size, o: JSONObject) {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        o.put("imageBytes", bytes.size).put("jpegSize", "${b.outWidth}x${b.outHeight}")
        if (b.outWidth <= 0 || b.outWidth.toLong() * b.outHeight < asked.area() * 9 / 10) {
            o.put("verdict", "failed").put("why", "the file holds only ${b.outWidth}x${b.outHeight}")
            return
        }
        // The crop with the most in it decides.
        var best = -1f
        var bestTexture = 0f
        runCatching {
            @Suppress("DEPRECATION")
            val dec = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            try {
                val n = minOf(CROP, b.outWidth / 2, b.outHeight / 2) / 32 * 32
                if (n < 128) return@runCatching
                val opt = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                val px = IntArray(n * n)
                val g = FloatArray(n * n)
                for ((fx, fy) in listOf(0.5f to 0.5f, 0.3f to 0.35f, 0.7f to 0.35f, 0.3f to 0.65f, 0.7f to 0.65f)) {
                    val x0 = ((b.outWidth * fx).toInt() - n / 2).coerceIn(0, b.outWidth - n)
                    val y0 = ((b.outHeight * fy).toInt() - n / 2).coerceIn(0, b.outHeight - n)
                    val bmp = dec.decodeRegion(Rect(x0, y0, x0 + n, y0 + n), opt) ?: continue
                    if (bmp.width == n && bmp.height == n) {
                        bmp.getPixels(px, 0, n, 0, 0, n, n)
                        for (i in px.indices) {
                            val p = px[i]
                            g[i] = ((p shr 16 and 255) * 0.299f + (p shr 8 and 255) * 0.587f + (p and 255) * 0.114f)
                        }
                        val t = Detail.texture(g, n, n)
                        if (t > bestTexture) {
                            bestTexture = t
                            best = Detail.ratio(g, n, n)
                        }
                    }
                    bmp.recycle()
                }
            } finally {
                dec.recycle()
            }
        }.onFailure { FLog.w(TAG, "hunt: the photo could not be measured", it) }
        o.put("detail", best.toDouble()).put("texture", bestTexture.toDouble()).put("verdict", Detail.verdict(best))
        when (Detail.verdict(best)) {
            "scaled" -> o.put("why", "the file has the pixels, but no more detail than a scaled-up picture")
            "unsure" -> o.put("why", if (best < 0f) "the scene was too plain to tell real detail from a scaled-up picture" else "it is not clear whether the detail is real")
        }
    }

    /**
     * Video frames of [size] at [fps] the way [r] says (null: the plain way) into a display stream and an
     * encoder stream, as a recording has them. "fps" is what arrived, "ok" whether that is the rate asked for.
     */
    @RequiresApi(29)
    private fun video(id: String, info: CamInfo, r: Recipe?, size: Size, fps: Int): JSONObject {
        val o = JSONObject().put("kind", Recipe.VIDEO).put("size", "${size.width}x${size.height}").put("askedFps", fps).put("ok", false)
        if (r != null) o.put("recipe", r.id).put("sessionType", r.sessionType)
        val op = open(id)
        val d = op.device ?: return o.put("open", op.error.get() ?: "failed")
        val pvSize = Sizes.preview(info, size.ratio())
        var preview: ImageReader? = null
        var rec: ImageReader? = null
        try {
            preview = ImageReader.newInstance(pvSize.width, pvSize.height, ImageFormat.PRIVATE, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            rec = ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 3, HardwareBuffer.USAGE_VIDEO_ENCODE)
            preview.setOnImageAvailableListener({ rd -> runCatching { rd.acquireLatestImage()?.close() } }, h)
            val stamps = ArrayList<Long>()
            val delivered = ArrayList<Long>()
            rec.setOnImageAvailableListener({ rd ->
                runCatching {
                    var img = rd.acquireNextImage()
                    while (img != null) {
                        synchronized(delivered) { delivered += img.timestamp }
                        img.close()
                        img = rd.acquireNextImage()
                    }
                }
            }, h)
            val pv = preview.surface
            val rs = rec.surface
            val range = Range(fps, fps)
            val s = session(d, r, listOf(OutputConfiguration(pv), OutputConfiguration(rs)), CameraDevice.TEMPLATE_RECORD, o) {
                it.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            } ?: return o
            val first = CountDownLatch(1)
            val failed = AtomicInteger()
            val last = AtomicReference<TotalCaptureResult?>()
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            b.addTarget(pv)
            b.addTarget(rs)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            if (r != null) {
                VendorTags.apply(b, r.sessionTags)
                VendorTags.apply(b, r.requestTags)
            }
            s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { synchronized(stamps) { stamps += it } }
                    last.set(result)
                    first.countDown()
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, f: CaptureFailure) {
                    failed.incrementAndGet()
                }
            }, h)
            if (!first.await(6, TimeUnit.SECONDS)) return o.put("frames", "none")
            // Let exposure settle, then count over the last second and a half.
            Thread.sleep(2600)
            runCatching { s.stopRepeating() }
            val sensorFps = rate(synchronized(stamps) { stamps.toList() })
            val arrivedFps = rate(synchronized(delivered) { delivered.toList() })
            runCatching { s.close() }
            last.get()?.let { told(it, o) }
            o.put("fps", round1(sensorFps)).put("deliveredFps", round1(arrivedFps)).put("failedFrames", failed.get())
            o.put("ok", sensorFps >= fps * 0.93 && arrivedFps >= fps * 0.88)
        } catch (t: Throwable) {
            o.put("exception", t.toString())
            FLog.w(TAG, "hunt: video $size@$fps on camera $id" + (r?.let { " (${it.id})" } ?: ""), t)
        } finally {
            op.error.get()?.let { o.put("device", it) }
            runCatching { d.close() }
            Thread.sleep(250)
            runCatching { preview?.close() }
            runCatching { rec?.close() }
        }
        FLog.i(TAG, "hunt: camera $id video ${size.width}x${size.height}@$fps" + (r?.let { " (${it.id})" } ?: " (plain)") + " -> " + brief(o))
        return o
    }

    private fun round1(v: Double) = Math.round(v * 10) / 10.0

    /** What the camera itself says it did: the result keys about the sensor mode and the frame rate. */
    private fun told(result: TotalCaptureResult, o: JSONObject) {
        runCatching {
            val all = DeviceProbe.resultJson(result)
            val keep = JSONObject()
            for (k in all.keys()) if (TOLD.containsMatchIn(k)) keep.put(k, all.get(k))
            if (keep.length() > 0) o.put("result", keep)
        }
    }

    /** Frames per second over the last 1.5 s of [stamps] (sensor time, ns). */
    private fun rate(stamps: List<Long>): Double {
        if (stamps.size < 3) return 0.0
        val sorted = stamps.sorted()
        val end = sorted.last()
        val window = sorted.filter { it >= end - 1_500_000_000L }
        if (window.size < 3) return 0.0
        return (window.size - 1) * 1e9 / (window.last() - window.first()).coerceAtLeast(1)
    }

    private fun brief(o: JSONObject): String = listOf("open", "session", "preview", "capture", "frames", "jpegSize", "detail", "verdict", "fps", "deliveredFps", "ok", "why", "device", "exception")
        .filter { o.has(it) }.joinToString(", ") { "$it=${o.get(it)}" }

    companion object {
        private const val TAG = "hunt"
        private const val CROP = 768
        private val TOLD = Regex("remosaic|qcfa|binning|pixelMode|sensorMode|hfps|smvr|aeTargetFpsRange|frameDuration|videoStabilizationMode|superResolution", RegexOption.IGNORE_CASE)

        /** The result in a few lines a person can read. */
        fun summary(root: JSONObject): List<String> {
            val out = ArrayList<String>()
            root.optString("skipped", "").takeIf { it.isNotEmpty() }?.let { return listOf(it) }
            val cams = root.optJSONObject("cameras") ?: return out
            for (id in cams.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 999 }) {
                val tests = cams.optJSONObject(id)?.optJSONArray("tests") ?: continue
                for (i in 0 until tests.length()) {
                    val t = tests.optJSONObject(i) ?: continue
                    val video = t.optString("kind") == Recipe.VIDEO
                    val what = if (video) "${t.optString("size")} at ${t.optInt("askedFps")} fps" else "${megapixels(t.optString("size"))} photos"
                    val how = when {
                        video && t.optBoolean("ok") -> "works (${t.optDouble("fps")} fps measured)"
                        video && t.has("fps") -> "no, ${t.optDouble("fps")} fps arrived"
                        t.optString("verdict") == "real" -> "works"
                        t.optString("verdict") == "unsure" -> "arrived, but ${t.optString("why")}"
                        t.has("why") -> "no, ${t.optString("why")}"
                        t.has("open") -> "the camera did not open"
                        t.optString("session", "ok") != "ok" -> "no, the camera refused the session"
                        t.optString("preview", "ok") != "ok" || t.optString("frames") == "none" -> "no, no frames arrived"
                        t.has("capture") && t.optString("capture") != "ok" -> "no, the photo did not arrive"
                        else -> "no"
                    }
                    out += "Camera $id: $what, ${t.optString("recipe")}: $how"
                }
            }
            return out
        }

        private fun megapixels(size: String): String = Recipe.parse(size)?.let { "%.0f MP".format(it.width.toLong() * it.height / 1e6) } ?: size
    }
}
