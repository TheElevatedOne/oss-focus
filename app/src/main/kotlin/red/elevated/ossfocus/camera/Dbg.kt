package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.os.Build
import android.util.Size

/** Readable names for the numbers Camera2 hands out, and one-line summaries of requests and results, for the log. */
internal object Dbg {
    private fun pick(v: Int?, vararg names: String): String = when {
        v == null -> "-"
        v in names.indices -> names[v]
        else -> "?$v"
    }

    fun afState(v: Int?) = pick(v, "INACTIVE", "PASSIVE_SCAN", "PASSIVE_FOCUSED", "ACTIVE_SCAN", "FOCUSED_LOCKED", "NOT_FOCUSED_LOCKED", "PASSIVE_UNFOCUSED")
    fun aeState(v: Int?) = pick(v, "INACTIVE", "SEARCHING", "CONVERGED", "LOCKED", "FLASH_REQUIRED", "PRECAPTURE")
    fun awbState(v: Int?) = pick(v, "INACTIVE", "SEARCHING", "CONVERGED", "LOCKED")
    fun afMode(v: Int?) = pick(v, "OFF", "AUTO", "MACRO", "CONT_VIDEO", "CONT_PICTURE", "EDOF")
    fun aeMode(v: Int?) = pick(v, "OFF", "ON", "AUTO_FLASH", "ALWAYS_FLASH", "AUTO_FLASH_REDEYE", "EXTERNAL_FLASH", "LOW_LIGHT_BOOST")
    fun awbMode(v: Int?) = pick(v, "OFF", "AUTO", "INCANDESCENT", "FLUORESCENT", "WARM_FLUORESCENT", "DAYLIGHT", "CLOUDY", "TWILIGHT", "SHADE")
    fun flashMode(v: Int?) = pick(v, "OFF", "SINGLE", "TORCH")
    fun flashState(v: Int?) = pick(v, "UNAVAILABLE", "CHARGING", "READY", "FIRED", "PARTIAL")
    fun lensState(v: Int?) = pick(v, "STILL", "MOVING")
    fun stab(v: Int?) = pick(v, "OFF", "ON", "PREVIEW")
    fun antibanding(v: Int?) = pick(v, "OFF", "50HZ", "60HZ", "AUTO")
    fun quality(v: Int?) = pick(v, "OFF", "FAST", "HIGH_QUALITY", "MINIMAL", "ZSL")
    fun intent(v: Int?) = pick(v, "CUSTOM", "PREVIEW", "STILL", "RECORD", "SNAPSHOT", "ZSL", "MANUAL", "MOTION_TRACKING")
    fun trigger(v: Int?) = pick(v, "IDLE", "START", "CANCEL")
    fun template(v: Int) = pick(v, "?0", "PREVIEW", "STILL", "RECORD", "SNAPSHOT", "ZSL", "MANUAL")
    fun extension(v: Int) = pick(v, "AUTOMATIC", "FACE_RETOUCH", "BOKEH", "HDR", "NIGHT", "EYES_FREE_VIDEO")

    /** CameraDevice.StateCallback.onError codes. */
    fun deviceError(v: Int) = pick(v, "?0", "CAMERA_IN_USE", "MAX_CAMERAS_IN_USE", "CAMERA_DISABLED", "CAMERA_DEVICE (fatal HAL error)", "CAMERA_SERVICE (service died)")

    fun accessReason(e: CameraAccessException) = when (e.reason) {
        CameraAccessException.CAMERA_DISABLED -> "CAMERA_DISABLED"
        CameraAccessException.CAMERA_DISCONNECTED -> "CAMERA_DISCONNECTED"
        CameraAccessException.CAMERA_ERROR -> "CAMERA_ERROR"
        CameraAccessException.CAMERA_IN_USE -> "CAMERA_IN_USE"
        CameraAccessException.MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
        else -> "reason ${e.reason}"
    }

    /** CaptureFailure reasons. */
    fun failure(v: Int) = pick(v, "ERROR (frame dropped by the HAL)", "FLUSHED (session closed or aborted)")

    fun format(v: Int) = when (v) {
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.HEIC -> "HEIC"
        Sizes.JPEG_R -> "Ultra HDR JPEG"
        ImageFormat.YUV_420_888 -> "YUV"
        ImageFormat.RAW_SENSOR -> "RAW16"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        ImageFormat.PRIVATE -> "PRIVATE"
        0 -> "-"
        else -> "fmt$v"
    }

    fun size(s: Size?) = if (s == null) "-" else "${s.width}x${s.height}"

    /** 1/50s, 0.5s */
    fun exposure(ns: Long?): String = when {
        ns == null || ns <= 0 -> "-"
        ns >= 250_000_000L -> "%.2fs".format(ns / 1e9)
        else -> "1/" + Math.round(1e9 / ns) + "s"
    }

    fun trim(level: Int) = when (level) {
        5 -> "RUNNING_MODERATE"
        10 -> "RUNNING_LOW"
        15 -> "RUNNING_CRITICAL"
        20 -> "UI_HIDDEN"
        40 -> "BACKGROUND"
        60 -> "MODERATE"
        80 -> "COMPLETE"
        else -> "level $level"
    }

    fun thermal(status: Int) = pick(status, "NONE", "LIGHT", "MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")

    /** What a request asks for. [zoom] is left out for the repeating request: it changes with every pinch step. */
    fun request(r: CaptureRequest, zoom: Boolean = true): String {
        val sb = StringBuilder()
        fun <T> add(name: String, k: CaptureRequest.Key<T>, f: (T) -> String = { it.toString() }) {
            val v = try {
                r.get(k)
            } catch (_: Throwable) {
                null
            } ?: return
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(name).append('=').append(f(v))
        }
        add("intent", CaptureRequest.CONTROL_CAPTURE_INTENT) { intent(it) }
        if (r.get(CaptureRequest.CONTROL_MODE) == 2) add("scene", CaptureRequest.CONTROL_SCENE_MODE) { if (it == 18) "HDR" else it.toString() }
        add("af", CaptureRequest.CONTROL_AF_MODE) { afMode(it) }
        add("ae", CaptureRequest.CONTROL_AE_MODE) { aeMode(it) }
        add("awb", CaptureRequest.CONTROL_AWB_MODE) { awbMode(it) }
        add("flash", CaptureRequest.FLASH_MODE) { flashMode(it) }
        add("ev", CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
        add("aeLock", CaptureRequest.CONTROL_AE_LOCK)
        add("awbLock", CaptureRequest.CONTROL_AWB_LOCK)
        add("fps", CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)
        if (r.get(CaptureRequest.CONTROL_AE_MODE) == 0) {
            add("exp", CaptureRequest.SENSOR_EXPOSURE_TIME) { exposure(it) }
            add("iso", CaptureRequest.SENSOR_SENSITIVITY)
            add("frame", CaptureRequest.SENSOR_FRAME_DURATION) { "${it / 1_000_000}ms" }
        }
        if (r.get(CaptureRequest.CONTROL_AF_MODE) == 0) add("focus", CaptureRequest.LENS_FOCUS_DISTANCE) { "%.2fdpt".format(it) }
        add("afTrigger", CaptureRequest.CONTROL_AF_TRIGGER) { trigger(it) }
        add("aePrecapture", CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER) { trigger(it) }
        add("afRegions", CaptureRequest.CONTROL_AF_REGIONS) { a -> a.joinToString(prefix = "[", postfix = "]") { it.rect.toShortString() } }
        add("aeRegions", CaptureRequest.CONTROL_AE_REGIONS) { a -> a.joinToString(prefix = "[", postfix = "]") { it.rect.toShortString() } }
        add("eis", CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE) { stab(it) }
        add("ois", CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE) { stab(it) }
        add("antibanding", CaptureRequest.CONTROL_AE_ANTIBANDING_MODE) { antibanding(it) }
        add("nr", CaptureRequest.NOISE_REDUCTION_MODE) { quality(it) }
        add("edge", CaptureRequest.EDGE_MODE) { quality(it) }
        add("zsl", CaptureRequest.CONTROL_ENABLE_ZSL)
        add("faces", CaptureRequest.STATISTICS_FACE_DETECT_MODE) { if (it == 2) "full" else if (it == 1) "simple" else "off" }
        if (r.get(CaptureRequest.TONEMAP_MODE) == 0) add("tonemap", CaptureRequest.TONEMAP_MODE) { "own curve" }
        if (Build.VERSION.SDK_INT >= 35) add("flashLevel", CaptureRequest.FLASH_STRENGTH_LEVEL)
        if (Build.VERSION.SDK_INT >= 34) add("strength", CaptureRequest.EXTENSION_STRENGTH)
        if (Build.VERSION.SDK_INT >= 31) add("pixelMode", CaptureRequest.SENSOR_PIXEL_MODE) { if (it == 1) "MAX_RES" else "DEFAULT" }
        if (r.get(CaptureRequest.CONTROL_CAPTURE_INTENT) == 2) {
            add("jpegRot", CaptureRequest.JPEG_ORIENTATION)
            add("jpegQ", CaptureRequest.JPEG_QUALITY)
        }
        if (zoom) {
            if (Build.VERSION.SDK_INT >= 30) add("zoomRatio", CaptureRequest.CONTROL_ZOOM_RATIO) { "%.2f".format(it) }
            add("crop", CaptureRequest.SCALER_CROP_REGION) { it.toShortString() }
        }
        return sb.toString()
    }

    /** What the camera did for one frame. */
    fun result(r: CaptureResult): String {
        val sb = StringBuilder("frame ").append(r.frameNumber)
        fun <T> add(name: String, k: CaptureResult.Key<T>, f: (T) -> String = { it.toString() }) {
            val v = try {
                r.get(k)
            } catch (_: Throwable) {
                null
            } ?: return
            sb.append(' ').append(name).append('=').append(f(v))
        }
        add("exp", CaptureResult.SENSOR_EXPOSURE_TIME) { exposure(it) }
        add("iso", CaptureResult.SENSOR_SENSITIVITY)
        add("boost", CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) { if (it == 100) "none" else "$it%" }
        add("frame", CaptureResult.SENSOR_FRAME_DURATION) { "%.1fms".format(it / 1e6) }
        add("af", CaptureResult.CONTROL_AF_STATE) { afState(it) }
        add("afMode", CaptureResult.CONTROL_AF_MODE) { afMode(it) }
        add("ae", CaptureResult.CONTROL_AE_STATE) { aeState(it) }
        add("aeMode", CaptureResult.CONTROL_AE_MODE) { aeMode(it) }
        add("awb", CaptureResult.CONTROL_AWB_STATE) { awbState(it) }
        add("focus", CaptureResult.LENS_FOCUS_DISTANCE) { "%.2fdpt".format(it) }
        add("lens", CaptureResult.LENS_STATE) { lensState(it) }
        add("f", CaptureResult.LENS_APERTURE)
        add("focal", CaptureResult.LENS_FOCAL_LENGTH) { "%.2fmm".format(it) }
        add("flash", CaptureResult.FLASH_STATE) { flashState(it) }
        add("fps", CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
        add("eis", CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) { stab(it) }
        add("ois", CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) { stab(it) }
        if (Build.VERSION.SDK_INT >= 30) add("zoomRatio", CaptureResult.CONTROL_ZOOM_RATIO) { "%.2f".format(it) }
        add("crop", CaptureResult.SCALER_CROP_REGION) { it.toShortString() }
        if (Build.VERSION.SDK_INT >= 29) add("physical", CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        if (Build.VERSION.SDK_INT >= 31) add("pixelMode", CaptureResult.SENSOR_PIXEL_MODE) { if (it == 1) "MAX_RES" else "DEFAULT" }
        add("ts", CaptureResult.SENSOR_TIMESTAMP)
        return sb.toString()
    }
}
