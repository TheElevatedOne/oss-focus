package red.elevated.ossfocus.probe

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import red.elevated.ossfocus.camera.CamInfo
import red.elevated.ossfocus.camera.CameraCatalog
import red.elevated.ossfocus.camera.area
import red.elevated.ossfocus.log.FLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Active probe: opens every camera (hidden ids included) and tries the stream layouts the app relies on,
 * timing each step and dumping one full capture result with its vendor tags. Must run while the viewfinder
 * is closed. Nothing is saved to the gallery.
 */
class ActiveProbe(private val catalog: CameraCatalog) {
    private val thread = HandlerThread("probe").apply { start() }
    private val h = Handler(thread.looper)
    @Volatile var cancelled = false

    fun run(progress: (String) -> Unit): JSONObject {
        val root = JSONObject()
        try {
            val listed = runCatching { catalog.manager.cameraIdList.toList() }.getOrDefault(emptyList())
            val hidden = catalog.probeHiddenIds(listed.toSet(), 256)
            for (id in listed + hidden) {
                if (cancelled) break
                progress("Testing camera $id")
                val t0 = SystemClock.elapsedRealtime()
                val o = try {
                    camera(id, id in hidden, progress)
                } catch (t: Throwable) {
                    FLog.e(TAG, "probe of camera $id crashed", t)
                    JSONObject().put("error", t.toString())
                }
                o.put("totalMs", SystemClock.elapsedRealtime() - t0)
                root.put(id, o)
            }
        } finally {
            thread.quitSafely()
        }
        return root
    }

    @SuppressLint("MissingPermission")
    private fun camera(id: String, hidden: Boolean, progress: (String) -> Unit): JSONObject {
        val o = JSONObject().put("hidden", hidden)
        val info = try {
            CamInfo(id, catalog.manager.getCameraCharacteristics(id), hidden, catalog.manager)
        } catch (e: Exception) {
            return o.put("error", "characteristics: $e")
        }
        val opened = CountDownLatch(1)
        val devRef = AtomicReference<CameraDevice?>()
        val err = AtomicReference<String?>()
        val t0 = SystemClock.elapsedRealtime()
        try {
            catalog.manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    devRef.set(d)
                    opened.countDown()
                }

                override fun onDisconnected(d: CameraDevice) {
                    err.compareAndSet(null, "disconnected")
                    d.close()
                    opened.countDown()
                }

                override fun onError(d: CameraDevice, error: Int) {
                    err.compareAndSet(null, "error $error")
                    d.close()
                    opened.countDown()
                }
            }, h)
        } catch (e: Exception) {
            return o.put("open", "exception: $e")
        }
        if (!opened.await(6, TimeUnit.SECONDS)) return o.put("open", "timeout")
        val d = devRef.get() ?: return o.put("open", err.get() ?: "failed")
        o.put("openMs", SystemClock.elapsedRealtime() - t0)
        try {
            val small = info.sizes(ImageFormat.YUV_420_888).filter { it.width in 320..1280 }.minByOrNull { it.area() }
                ?: info.sizes(ImageFormat.YUV_420_888).lastOrNull()
            if (small == null) return o.put("streams", "no YUV sizes")
            val tests = JSONArray()
            info.sizes(ImageFormat.JPEG).firstOrNull()?.let {
                progress("Camera $id: JPEG $it")
                tests.put(test(d, info, "preview+jpeg", small, ImageFormat.JPEG, it, false, dumpResult = true))
            }
            if (info.rawCapable && !cancelled) {
                info.sizes(ImageFormat.RAW_SENSOR).firstOrNull()?.let {
                    progress("Camera $id: RAW $it")
                    tests.put(test(d, info, "preview+raw", small, ImageFormat.RAW_SENSOR, it, false))
                }
            }
            if (!cancelled) {
                info.sizes(ImageFormat.YUV_420_888).firstOrNull()?.let {
                    progress("Camera $id: YUV $it")
                    tests.put(test(d, info, "preview+yuv-max", small, ImageFormat.YUV_420_888, it, false))
                }
            }
            if (Build.VERSION.SDK_INT >= 31 && !cancelled) {
                info.maxResSizes(ImageFormat.JPEG).firstOrNull()?.let {
                    progress("Camera $id: full sensor JPEG $it")
                    tests.put(test(d, info, "preview+jpeg-maxres", small, ImageFormat.JPEG, it, true))
                }
                info.maxResSizes(ImageFormat.RAW_SENSOR).firstOrNull()?.let {
                    progress("Camera $id: full sensor RAW $it")
                    tests.put(test(d, info, "preview+raw-maxres", small, ImageFormat.RAW_SENSOR, it, true))
                }
            }
            // Sizes the camera does not list. A sensor that reports a quarter of its pixels (four under one colour
            // filter) reads out twice the width and height in full; the phone maker's own camera can ask for that.
            val pa = info.chars.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            if (pa != null && !cancelled && pa.width.toLong() * pa.height * 4 <= 210_000_000L) {
                val full = Size(pa.width * 2, pa.height * 2)
                if (full !in info.sizes(ImageFormat.JPEG) && full !in info.maxResSizes(ImageFormat.JPEG)) {
                    for ((fmt, name) in listOf(ImageFormat.JPEG to "jpeg", ImageFormat.YUV_420_888 to "yuv", ImageFormat.RAW_SENSOR to "raw")) {
                        if (cancelled) break
                        progress("Camera $id: unlisted $full as $name")
                        tests.put(test(d, info, "preview+$name-unlisted", small, fmt, full, false))
                    }
                }
            }
            o.put("tests", tests)
        } finally {
            val tc = SystemClock.elapsedRealtime()
            runCatching { d.close() }
            o.put("closeMs", SystemClock.elapsedRealtime() - tc)
            Thread.sleep(150)
        }
        return o
    }

    private fun test(
        d: CameraDevice, info: CamInfo, name: String, small: Size, format: Int, size: Size, maxRes: Boolean, dumpResult: Boolean = false,
    ): JSONObject {
        val o = JSONObject().put("name", name).put("size", size.toString())
        val preview = ImageReader.newInstance(small.width, small.height, ImageFormat.YUV_420_888, 2)
        val still = ImageReader.newInstance(size.width, size.height, format, 2)
        try {
            preview.setOnImageAvailableListener({ r -> runCatching { r.acquireLatestImage()?.close() } }, h)
            val gotImage = CountDownLatch(1)
            val imageBytes = AtomicReference<Int?>()
            still.setOnImageAvailableListener({ r ->
                runCatching {
                    r.acquireNextImage()?.use { img ->
                        val buf = img.planes[0].buffer
                        imageBytes.set(buf.remaining())
                        if (format == ImageFormat.JPEG && name.endsWith("unlisted")) {
                            // What the file really holds: the full sensor, or a smaller picture in a big wrapper.
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            val opt = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opt)
                            o.put("jpegSize", "${opt.outWidth}x${opt.outHeight}")
                        }
                    }
                }
                gotImage.countDown()
            }, h)
            val configured = CountDownLatch(1)
            val sessRef = AtomicReference<CameraCaptureSession?>()
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessRef.set(s)
                    configured.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    configured.countDown()
                }
            }
            val t0 = SystemClock.elapsedRealtime()
            val stillOut = OutputConfiguration(still.surface)
            if (maxRes && Build.VERSION.SDK_INT >= 31) stillOut.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            val outs = listOf(OutputConfiguration(preview.surface), stillOut)
            if (Build.VERSION.SDK_INT >= 28) {
                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, { h.post(it) }, cb))
            } else {
                @Suppress("DEPRECATION")
                d.createCaptureSessionByOutputConfigurations(outs, cb, h)
            }
            if (!configured.await(8, TimeUnit.SECONDS)) return o.put("session", "timeout")
            val s = sessRef.get() ?: return o.put("session", "rejected")
            o.put("session", "ok").put("configureMs", SystemClock.elapsedRealtime() - t0)

            // Preview: time to first frame, then let 3A settle a little.
            val frames = CountDownLatch(8)
            val firstAt = AtomicReference<Long?>()
            val lastResult = AtomicReference<TotalCaptureResult?>()
            val pb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            pb.addTarget(preview.surface)
            val t1 = SystemClock.elapsedRealtime()
            s.setRepeatingRequest(pb.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    firstAt.compareAndSet(null, SystemClock.elapsedRealtime() - t1)
                    lastResult.set(result)
                    frames.countDown()
                }
            }, h)
            val previewOk = frames.await(6, TimeUnit.SECONDS)
            o.put("preview", if (previewOk) "ok" else "stalled").put("firstFrameMs", firstAt.get() ?: JSONObject.NULL)
            if (dumpResult) lastResult.get()?.let { o.put("previewResult", DeviceProbe.resultJson(it)) }

            // Still.
            val done = CountDownLatch(1)
            val failure = AtomicReference<String?>()
            val stillResult = AtomicReference<TotalCaptureResult?>()
            val sb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            sb.addTarget(still.surface)
            if (maxRes && Build.VERSION.SDK_INT >= 31) {
                sb.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            val t2 = SystemClock.elapsedRealtime()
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
            if (!done.await(12, TimeUnit.SECONDS)) {
                o.put("capture", "timeout")
            } else if (failure.get() != null) {
                o.put("capture", failure.get())
            } else {
                val got = gotImage.await(8, TimeUnit.SECONDS)
                o.put("capture", if (got) "ok" else "result but no image")
                o.put("captureMs", SystemClock.elapsedRealtime() - t2)
                imageBytes.get()?.let { o.put("imageBytes", it) }
                if (dumpResult || maxRes) stillResult.get()?.let { o.put("stillResult", DeviceProbe.resultJson(it)) }
            }
            runCatching { s.stopRepeating() }
            runCatching { s.close() }
        } catch (t: Throwable) {
            o.put("exception", t.toString())
            FLog.w(TAG, "test $name on camera ${info.id}", t)
        } finally {
            Thread.sleep(120)
            runCatching { preview.close() }
            runCatching { still.close() }
        }
        return o
    }

    companion object {
        private const val TAG = "probe"
    }
}
