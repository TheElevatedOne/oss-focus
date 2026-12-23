package red.elevated.ossfocus.probe

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import red.elevated.ossfocus.BuildConfig
import red.elevated.ossfocus.camera.CameraCatalog
import red.elevated.ossfocus.log.FLog
import java.lang.reflect.Modifier

/**
 * Passive probe: everything the phone tells us about its cameras without opening them. The result is plain
 * JSON so a device profile can be written from it on a computer.
 */
object DeviceProbe {
    private const val TAG = "probe"

    fun run(ctx: Context, catalog: CameraCatalog, progress: (String) -> Unit = {}): JSONObject {
        val root = JSONObject()
        root.put("reportVersion", 1)
        root.put("app", JSONObject().put("version", BuildConfig.VERSION_NAME).put("code", BuildConfig.VERSION_CODE))
        root.put("time", System.currentTimeMillis())
        progress("Device")
        root.put("build", build())
        root.put("props", props())
        val cm = catalog.manager
        val listed = runCatching { cm.cameraIdList.toList() }.getOrDefault(emptyList())
        root.put("listedCameraIds", JSONArray(listed))
        progress("Hidden cameras")
        val hidden = catalog.probeHiddenIds(listed.toSet(), 256)
        root.put("hiddenCameraIds", JSONArray(hidden))
        if (Build.VERSION.SDK_INT >= 30) {
            root.put(
                "concurrentCameraIds",
                runCatching { JSONArray(cm.concurrentCameraIds.map { JSONArray(it.sorted()) }) }.getOrElse { it.toString() },
            )
        }
        val cams = JSONObject()
        val physicalSeen = LinkedHashSet<String>()
        for (id in listed + hidden) {
            progress("Camera $id")
            cams.put(id, camera(cm, id, id in hidden))
            if (Build.VERSION.SDK_INT >= 28) {
                runCatching { physicalSeen += cm.getCameraCharacteristics(id).physicalCameraIds }
            }
        }
        for (id in physicalSeen) {
            if (cams.has(id)) continue
            progress("Physical camera $id")
            cams.put(id, camera(cm, id, true).put("physicalOnly", true))
        }
        root.put("cameras", cams)
        progress("Codecs")
        root.put("codecs", codecs())
        root.put("display", display(ctx))
        root.put("sensors", sensors(ctx))
        root.put("lensGroups", groups(catalog))
        return root
    }

    private fun build(): JSONObject = JSONObject().apply {
        put("manufacturer", Build.MANUFACTURER)
        put("brand", Build.BRAND)
        put("model", Build.MODEL)
        put("device", Build.DEVICE)
        put("product", Build.PRODUCT)
        put("hardware", Build.HARDWARE)
        put("board", Build.BOARD)
        put("display", Build.DISPLAY)
        put("fingerprint", Build.FINGERPRINT)
        put("sdk", Build.VERSION.SDK_INT)
        put("release", Build.VERSION.RELEASE)
        put("incremental", Build.VERSION.INCREMENTAL)
        put("securityPatch", Build.VERSION.SECURITY_PATCH)
        put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        if (Build.VERSION.SDK_INT >= 31) {
            put("socManufacturer", Build.SOC_MANUFACTURER)
            put("socModel", Build.SOC_MODEL)
        }
    }

    /** System properties that mention the camera stack or the platform. Read with getprop, no hidden API. */
    private fun props(): JSONObject {
        val out = JSONObject()
        val private = Regex("serial|fuseid|\\.sno$|imei|meid", RegexOption.IGNORE_CASE)
        val wanted = Regex("camera|\\.cam\\.|platform|chipname|soc\\.|hardware|product\\.(model|device|name|brand)|miui|oplus|oneui|build\\.version")
        runCatching {
            val p = ProcessBuilder("getprop").redirectErrorStream(true).start()
            p.inputStream.bufferedReader().useLines { lines ->
                for (l in lines) {
                    val m = Regex("^\\[(.+?)]: \\[(.*)]$").find(l) ?: continue
                    val (k, v) = m.destructured
                    // Nothing that names this one phone: no serial numbers of the phone or its camera modules.
                    if (wanted.containsMatchIn(k) && !private.containsMatchIn(k)) out.put(k, v)
                }
            }
            p.waitFor()
        }.onFailure { out.put("error", it.toString()) }
        return out
    }

    fun camera(cm: CameraManager, id: String, hidden: Boolean): JSONObject {
        val o = JSONObject()
        o.put("hidden", hidden)
        val c = try {
            cm.getCameraCharacteristics(id)
        } catch (e: Exception) {
            return o.put("error", e.toString())
        }
        val keys = JSONObject()
        for (k in runCatching { c.keys }.getOrDefault(emptyList())) {
            val v = try {
                c.get(k)
            } catch (e: Throwable) {
                "<error: ${e.javaClass.simpleName}: ${e.message}>"
            }
            if (v is StreamConfigurationMap) continue
            keys.put(k.name, Values.json(k.name, v))
        }
        o.put("characteristics", keys)
        o.put("requestKeys", JSONArray(runCatching { c.availableCaptureRequestKeys.map { it.name }.sorted() }.getOrDefault(emptyList())))
        o.put("resultKeys", JSONArray(runCatching { c.availableCaptureResultKeys.map { it.name }.sorted() }.getOrDefault(emptyList())))
        if (Build.VERSION.SDK_INT >= 28) {
            o.put("sessionKeys", JSONArray(runCatching { c.availableSessionKeys.map { it.name }.sorted() }.getOrDefault(emptyList())))
            o.put(
                "physicalRequestKeys",
                JSONArray(runCatching { c.availablePhysicalCameraRequestKeys?.map { it.name }?.sorted() }.getOrNull().orEmpty()),
            )
            o.put("physicalCameraIds", JSONArray(runCatching { c.physicalCameraIds.sorted() }.getOrDefault(emptyList())))
        }
        c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.let { o.put("streams", streamMap(it)) }
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching { c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) }.getOrNull()
                ?.let { o.put("streamsMaximumResolution", streamMap(it)) }
            o.put("extensions", extensions(cm, id))
        }
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.let { p ->
                    o.put("dynamicRangeProfiles", JSONArray(p.supportedProfiles.sorted()))
                    // Which formats may share a session with each, and which make the viewfinder lag.
                    val more = JSONObject()
                    for (profile in p.supportedProfiles.sorted()) {
                        more.put(
                            profile.toString(),
                            JSONObject().put("with", JSONArray(runCatching { p.getProfileCaptureRequestConstraints(profile).sorted() }.getOrDefault(emptyList())))
                                .put("extraLatency", runCatching { p.isExtraLatencyPresent(profile) }.getOrDefault(false)),
                        )
                    }
                    o.put("dynamicRangeDetails", more)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES)?.let { p ->
                    val spaces = JSONObject()
                    for (cs in p.getSupportedColorSpaces(ImageFormat.UNKNOWN)) {
                        val formats = JSONObject()
                        for (f in p.getSupportedImageFormatsForColorSpace(cs)) {
                            formats.put(formatName(f), JSONArray(p.getSupportedDynamicRangeProfiles(cs, f).sorted()))
                        }
                        spaces.put(cs.name, formats)
                    }
                    o.put("colorSpaces", spaces)
                }
            }
        }
        o.put("camcorderProfiles", camcorder(id))
        return o
    }

    private val formats = linkedMapOf(
        ImageFormat.JPEG to "JPEG",
        ImageFormat.YUV_420_888 to "YUV_420_888",
        ImageFormat.RAW_SENSOR to "RAW_SENSOR",
        ImageFormat.RAW10 to "RAW10",
        ImageFormat.RAW12 to "RAW12",
        ImageFormat.RAW_PRIVATE to "RAW_PRIVATE",
        ImageFormat.PRIVATE to "PRIVATE",
        ImageFormat.HEIC to "HEIC",
        ImageFormat.DEPTH16 to "DEPTH16",
        ImageFormat.DEPTH_JPEG to "DEPTH_JPEG",
        ImageFormat.YCBCR_P010 to "YCBCR_P010",
        ImageFormat.Y8 to "Y8",
        ImageFormat.NV21 to "NV21",
        PixelFormat.RGBA_8888 to "RGBA_8888",
    )

    private fun formatName(f: Int) = formats[f] ?: "0x" + Integer.toHexString(f)

    private fun streamMap(m: StreamConfigurationMap): JSONObject {
        val o = JSONObject()
        val out = JSONObject()
        for (f in runCatching { m.outputFormats }.getOrDefault(IntArray(0))) {
            val fo = JSONObject()
            val sizes = JSONArray()
            for (s in runCatching { m.getOutputSizes(f) }.getOrNull().orEmpty().sortedByDescending { it.width.toLong() * it.height }) {
                val min = runCatching { m.getOutputMinFrameDuration(f, s) }.getOrDefault(0L)
                val stall = runCatching { m.getOutputStallDuration(f, s) }.getOrDefault(0L)
                sizes.put("${s.width}x${s.height} minFrame=${min / 1000}us stall=${stall / 1000}us")
            }
            fo.put("sizes", sizes)
            val hi = runCatching { m.getHighResolutionOutputSizes(f) }.getOrNull().orEmpty()
            if (hi.isNotEmpty()) {
                fo.put(
                    "highResolutionSizes",
                    JSONArray(hi.map { s ->
                        "${s.width}x${s.height} minFrame=${runCatching { m.getOutputMinFrameDuration(f, s) }.getOrDefault(0L) / 1000}us"
                    }),
                )
            }
            out.put(formatName(f), fo)
        }
        o.put("output", out)
        val input = JSONObject()
        for (f in runCatching { m.inputFormats }.getOrDefault(IntArray(0))) {
            input.put(
                formatName(f),
                JSONObject()
                    .put("sizes", JSONArray(runCatching { m.getInputSizes(f) }.getOrNull().orEmpty().map(Size::toString)))
                    .put("validOutputs", JSONArray(runCatching { m.getValidOutputFormatsForInput(f) }.getOrDefault(IntArray(0)).map(::formatName))),
            )
        }
        if (input.length() > 0) o.put("input", input)
        val hs = JSONArray()
        for (s in runCatching { m.highSpeedVideoSizes }.getOrNull().orEmpty()) {
            hs.put("$s fps=" + runCatching { m.getHighSpeedVideoFpsRangesFor(s).joinToString() }.getOrDefault("?"))
        }
        if (hs.length() > 0) o.put("highSpeedVideo", hs)
        o.put("mediaRecorderSizes", JSONArray(runCatching { m.getOutputSizes(MediaRecorder::class.java) }.getOrNull().orEmpty().map(Size::toString)))
        return o
    }

    private fun extensions(cm: CameraManager, id: String): Any {
        if (Build.VERSION.SDK_INT < 31) return JSONObject()
        return try {
            val ec = cm.getCameraExtensionCharacteristics(id)
            val o = JSONObject()
            for (e in ec.supportedExtensions) {
                val eo = JSONObject()
                eo.put("previewSizes", JSONArray(runCatching { ec.getExtensionSupportedSizes(e, android.graphics.SurfaceTexture::class.java) }.getOrDefault(emptyList()).map(Size::toString)))
                for (f in intArrayOf(ImageFormat.JPEG, ImageFormat.YUV_420_888, ImageFormat.JPEG_R, ImageFormat.YCBCR_P010)) {
                    val s = runCatching { ec.getExtensionSupportedSizes(e, f) }.getOrDefault(emptyList())
                    if (s.isNotEmpty()) eo.put("stillSizes_" + (if (f == ImageFormat.JPEG_R) "JPEG_R" else formatName(f)), JSONArray(s.map(Size::toString)))
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    eo.put("requestKeys", JSONArray(runCatching { ec.getAvailableCaptureRequestKeys(e).map { it.name }.sorted() }.getOrDefault(emptyList())))
                    eo.put("resultKeys", JSONArray(runCatching { ec.getAvailableCaptureResultKeys(e).map { it.name }.sorted() }.getOrDefault(emptyList())))
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    eo.put("postviewAvailable", runCatching { ec.isPostviewAvailable(e) }.getOrDefault(false))
                    eo.put("progressAvailable", runCatching { ec.isCaptureProcessProgressAvailable(e) }.getOrDefault(false))
                    // How long a photo of the largest size takes, by the maker's own estimate.
                    runCatching { ec.getExtensionSupportedSizes(e, ImageFormat.JPEG).maxByOrNull { it.width.toLong() * it.height } }.getOrNull()?.let { big ->
                        runCatching { ec.getEstimatedCaptureLatencyRangeMillis(e, big, ImageFormat.JPEG) }.getOrNull()?.let { eo.put("latencyMs", it.toString()) }
                        runCatching { ec.getPostviewSupportedSizes(e, big, ImageFormat.JPEG) }.getOrNull()?.let { eo.put("postviewSizes", JSONArray(it.map(Size::toString))) }
                    }
                }
                if (Build.VERSION.SDK_INT >= 35) {
                    // What the extension says about itself: above all the zoom range it reaches.
                    val own = JSONObject()
                    for (k in runCatching { ec.getKeys(e) }.getOrDefault(emptySet())) {
                        runCatching { own.put(k.name, Values.json(k.name, ec.get(e, k))) }
                    }
                    eo.put("characteristics", own)
                }
                o.put(extensionName(e), eo)
            }
            o
        } catch (e: Throwable) {
            e.toString()
        }
    }

    fun extensionName(e: Int) = when (e) {
        0 -> "AUTO"
        1 -> "FACE_RETOUCH"
        2 -> "BOKEH"
        3 -> "HDR"
        4 -> "NIGHT"
        else -> "EXT_$e"
    }

    private fun camcorder(id: String): JSONObject {
        val o = JSONObject()
        val numeric = id.toIntOrNull() ?: return o
        val q = mapOf(
            CamcorderProfile.QUALITY_LOW to "LOW", CamcorderProfile.QUALITY_HIGH to "HIGH",
            CamcorderProfile.QUALITY_480P to "480P", CamcorderProfile.QUALITY_720P to "720P",
            CamcorderProfile.QUALITY_1080P to "1080P", CamcorderProfile.QUALITY_2160P to "2160P",
            CamcorderProfile.QUALITY_QHD to "QHD", CamcorderProfile.QUALITY_2K to "2K",
            CamcorderProfile.QUALITY_8KUHD to "8KUHD",
            CamcorderProfile.QUALITY_HIGH_SPEED_720P to "HS_720P", CamcorderProfile.QUALITY_HIGH_SPEED_1080P to "HS_1080P",
            CamcorderProfile.QUALITY_HIGH_SPEED_2160P to "HS_2160P",
        )
        for ((quality, name) in q) {
            runCatching {
                if (!CamcorderProfile.hasProfile(numeric, quality)) return@runCatching
                @Suppress("DEPRECATION")
                val p = CamcorderProfile.get(numeric, quality)
                o.put(
                    name,
                    "${p.videoFrameWidth}x${p.videoFrameHeight}@${p.videoFrameRate} v=${p.videoBitRate} codec=${p.videoCodec}" +
                        " a=${p.audioBitRate}/${p.audioSampleRate}Hz/${p.audioChannels}ch codec=${p.audioCodec} fmt=${p.fileFormat}",
                )
            }
        }
        return o
    }

    private fun codecs(): JSONArray {
        val arr = JSONArray()
        runCatching {
            for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!info.isEncoder) continue
                for (type in info.supportedTypes) {
                    if (!type.startsWith("video/") && !type.startsWith("image/")) continue
                    val o = JSONObject().put("name", info.name).put("type", type)
                    if (Build.VERSION.SDK_INT >= 29) o.put("hardware", info.isHardwareAccelerated)
                    runCatching {
                        val caps = info.getCapabilitiesForType(type)
                        caps.videoCapabilities?.let { v ->
                            o.put("widths", v.supportedWidths.toString())
                            o.put("heights", v.supportedHeights.toString())
                            o.put("frameRates", v.supportedFrameRates.toString())
                            o.put("bitrate", v.bitrateRange.toString())
                        }
                        o.put("profiles", JSONArray(caps.profileLevels.map { "${it.profile}/${it.level}" }.distinct()))
                        o.put("colorFormats", JSONArray(caps.colorFormats.toList()))
                        o.put("hdrEditing", caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing))
                    }
                    arr.put(o)
                }
            }
        }.onFailure { FLog.w(TAG, "codec list failed", it) }
        return arr
    }

    private fun display(ctx: Context): JSONObject {
        val o = JSONObject()
        runCatching {
            val dm = ctx.resources.displayMetrics
            o.put("size", "${dm.widthPixels}x${dm.heightPixels}")
            o.put("density", dm.density.toDouble())
            val cfg = ctx.resources.configuration
            o.put("wideColorGamut", cfg.isScreenWideColorGamut)
            o.put("hdr", cfg.isScreenHdr)
        }
        return o
    }

    private fun sensors(ctx: Context): JSONArray {
        val arr = JSONArray()
        runCatching {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            for (s in sm.getSensorList(Sensor.TYPE_ALL)) {
                if (s.type in intArrayOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GRAVITY, Sensor.TYPE_LIGHT, Sensor.TYPE_MAGNETIC_FIELD)) {
                    arr.put("${s.stringType}: ${s.name} (${s.vendor})")
                }
            }
        }
        return arr
    }

    private fun groups(catalog: CameraCatalog): JSONObject {
        val o = JSONObject()
        for (g in listOfNotNull(catalog.back, catalog.front)) {
            o.put(
                if (g.front) "front" else "back",
                JSONObject()
                    .put("devices", JSONArray(g.devices.map { "${it.cam.id} base=${it.base} range=${it.minDisplay}..${it.maxDisplay}" }))
                    .put("stops", JSONArray(g.stops.map { "${it.label} (${it.kind})" }))
                    .put("macro", g.macro?.id ?: JSONObject.NULL),
            )
        }
        return o
    }

    /** Dumps every key of a capture result, vendor tags included. Used by the active probe and the debug log. */
    fun resultJson(r: CaptureResult): JSONObject {
        val o = JSONObject()
        for (k in runCatching { r.keys }.getOrDefault(emptyList())) {
            // Where the photo was taken stays out of logs and reports.
            if (k.name.contains("gps", ignoreCase = true)) continue
            val v = try {
                r.get(k)
            } catch (e: Throwable) {
                "<error: ${e.javaClass.simpleName}>"
            }
            o.put(k.name, Values.json(k.name, v))
        }
        return o
    }
}

/** Turns camera metadata values into JSON, with the names of well-known enum values where that helps. */
object Values {
    private val enumCache = HashMap<String, Map<Int, String>>()

    /** e.g. "android.control.aeMode" -> CONTROL_AE_MODE_ -> {0: OFF, 1: ON, ...}; built by reflection. */
    private fun enumNames(keyName: String): Map<Int, String> = synchronized(enumCache) {
        enumCache.getOrPut(keyName) {
            if (!keyName.startsWith("android.")) return@getOrPut emptyMap()
            val parts = keyName.removePrefix("android.").split('.')
            if (parts.size < 2) return@getOrPut emptyMap()
            val prefix = (parts.joinToString("_") { camelToUpper(it) } + "_")
                .replace("AVAILABLE_", "").removeSuffix("S_").let { if (it.endsWith("_")) it else it + "_" }
            val out = HashMap<Int, String>()
            for (f in CameraMetadata::class.java.fields) {
                if (!Modifier.isStatic(f.modifiers) || f.type != Int::class.javaPrimitiveType) continue
                if (f.name.startsWith(prefix)) runCatching { out[f.getInt(null)] = f.name.removePrefix(prefix) }
            }
            out
        }
    }

    private fun camelToUpper(s: String) = s.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").uppercase()

    fun json(keyName: String, v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Boolean, is String -> v
        is Int -> enumNames(keyName)[v]?.let { "$v ($it)" } ?: v
        is Byte -> v.toInt()
        is Long -> v
        is Double -> if (v.isNaN() || v.isInfinite()) v.toString() else v
        is Float -> if (v.isNaN() || v.isInfinite()) v.toString() else v.toDouble()
        is IntArray -> if (v.size > 512) "int[${v.size}]" else {
            val names = enumNames(keyName)
            JSONArray(v.map { x -> names[x]?.let { "$x ($it)" } ?: x })
        }
        is ByteArray -> if (v.size > 512) "byte[${v.size}]" else JSONArray(v.map { it.toInt() })
        is LongArray -> if (v.size > 512) "long[${v.size}]" else JSONArray(v.toList())
        is FloatArray -> if (v.size > 512) "float[${v.size}]" else JSONArray(v.map { if (it.isNaN() || it.isInfinite()) it.toString() else it.toDouble() })
        is DoubleArray -> if (v.size > 512) "double[${v.size}]" else JSONArray(v.map { if (it.isNaN() || it.isInfinite()) it.toString() else it })
        is BooleanArray -> JSONArray(v.toList())
        is Array<*> -> if (v.size > 512) "${v.javaClass.componentType?.simpleName}[${v.size}]" else JSONArray(v.map { json("", it) })
        is Collection<*> -> JSONArray(v.map { json("", it) })
        else -> v.toString()
    }
}
