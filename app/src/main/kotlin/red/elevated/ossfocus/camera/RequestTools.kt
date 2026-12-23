package red.elevated.ossfocus.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.os.Build
import org.json.JSONArray
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.profile.TagSetting
import kotlin.math.pow

/** Writes vendor tags (or any key addressed by name) from a device profile into a request. */
object VendorTags {
    fun apply(b: CaptureRequest.Builder, tags: List<TagSetting>) {
        if (Build.VERSION.SDK_INT < 29) return
        for (t in tags) {
            try {
                set(b, t)
            } catch (e: Throwable) {
                FLog.v("tags", "Cannot set ${t.key} (${t.type}) = ${t.value}: $e")
            }
        }
    }

    /** The same, and what became of each key: "key = value" or "key refused (why)". For the log of things that are being tried out. */
    fun applyTold(b: CaptureRequest.Builder, tags: List<TagSetting>): List<String> {
        if (Build.VERSION.SDK_INT < 29) return listOf("needs Android 10")
        return tags.map { t ->
            try {
                set(b, t)
                "${t.key} = ${t.value}"
            } catch (e: Throwable) {
                "${t.key} refused (${e.javaClass.simpleName})"
            }
        }
    }

    private fun num(v: Any): Number = v as? Number ?: v.toString().toDouble()

    private fun list(v: Any): List<Number> = when (v) {
        is JSONArray -> (0 until v.length()).map { num(v.get(it)) }
        else -> listOf(num(v))
    }

    @Suppress("NewApi")
    private fun set(b: CaptureRequest.Builder, t: TagSetting) {
        when (t.type.lowercase()) {
            "byte", "bool", "boolean" -> {
                val v = if (t.value is Boolean) (if (t.value) 1 else 0) else num(t.value).toInt()
                b.set(CaptureRequest.Key(t.key, Byte::class.javaObjectType), v.toByte())
            }
            "int", "int32" -> b.set(CaptureRequest.Key(t.key, Int::class.javaObjectType), num(t.value).toInt())
            "long", "int64" -> b.set(CaptureRequest.Key(t.key, Long::class.javaObjectType), num(t.value).toLong())
            "float" -> b.set(CaptureRequest.Key(t.key, Float::class.javaObjectType), num(t.value).toFloat())
            "double" -> b.set(CaptureRequest.Key(t.key, Double::class.javaObjectType), num(t.value).toDouble())
            "string" -> b.set(CaptureRequest.Key(t.key, ByteArray::class.java), t.value.toString().toByteArray(Charsets.US_ASCII) + 0)
            "byte[]" -> b.set(CaptureRequest.Key(t.key, ByteArray::class.java), list(t.value).map { it.toByte() }.toByteArray())
            "int[]" -> b.set(CaptureRequest.Key(t.key, IntArray::class.java), list(t.value).map { it.toInt() }.toIntArray())
            "long[]" -> b.set(CaptureRequest.Key(t.key, LongArray::class.java), list(t.value).map { it.toLong() }.toLongArray())
            "float[]" -> b.set(CaptureRequest.Key(t.key, FloatArray::class.java), list(t.value).map { it.toFloat() }.toFloatArray())
            "auto" -> {
                // A key whose type nobody wrote down: the camera refuses every type but its own, so they are tried in turn.
                val n: Number = if (t.value is Boolean) (if (t.value) 1 else 0) else num(t.value)
                var last: Throwable? = null
                val tries = listOf<() -> Unit>(
                    { b.set(CaptureRequest.Key(t.key, Byte::class.javaObjectType), n.toInt().toByte()) },
                    { b.set(CaptureRequest.Key(t.key, Int::class.javaObjectType), n.toInt()) },
                    { b.set(CaptureRequest.Key(t.key, Float::class.javaObjectType), n.toFloat()) },
                    { b.set(CaptureRequest.Key(t.key, IntArray::class.java), intArrayOf(n.toInt())) },
                )
                for (f in tries) {
                    try {
                        f()
                        return
                    } catch (e: Throwable) {
                        last = e
                    }
                }
                throw last ?: IllegalStateException("no type fits")
            }
            else -> FLog.w("tags", "Unknown tag type '${t.type}' for ${t.key}")
        }
    }
}

/** Manual white balance: colour temperature -> sensor channel gains, using the sensor's own calibration. */
object WhiteBalance {
    private fun illuminantKelvin(i: Int?): Double = when (i) {
        1 -> 5500.0 // daylight
        2 -> 4230.0 // fluorescent
        3 -> 2850.0 // tungsten
        4 -> 5500.0 // flash
        9 -> 5500.0 // fine weather
        10 -> 6500.0 // cloudy
        11 -> 7500.0 // shade
        12 -> 6430.0 // daylight fluorescent
        13 -> 5000.0
        14 -> 4150.0
        15 -> 3450.0
        17 -> 2856.0 // standard A
        18 -> 4874.0 // B
        19 -> 6774.0 // C
        20 -> 5503.0 // D55
        21 -> 6504.0 // D65
        22 -> 7504.0 // D75
        23 -> 5003.0 // D50
        24 -> 3200.0 // ISO studio tungsten
        else -> 6504.0
    }

    /** CIE xy of a black body, Kim et al. approximation (1667 K .. 25000 K). */
    private fun xy(tIn: Double): Pair<Double, Double> {
        val t = tIn.coerceIn(1667.0, 25000.0)
        val x = if (t <= 4000) {
            -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
        } else {
            -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        }
        val y = when {
            t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return x to y
    }

    private fun matrix(t: ColorSpaceTransform?): DoubleArray? {
        t ?: return null
        return DoubleArray(9) { t.getElement(it % 3, it / 3).toDouble() }
    }

    fun gains(kelvin: Int, c: CameraCharacteristics): RggbChannelVector {
        val m1 = matrix(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        val m2 = matrix(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)) ?: m1
        val t = kelvin.toDouble()
        if (m1 != null && m2 != null) {
            val t1 = illuminantKelvin(c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
            val t2 = illuminantKelvin(c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())
            // Interpolate the two calibrations in mired, as DNG readers do.
            val g = if (t1 == t2) 0.0 else ((1 / t - 1 / t2) / (1 / t1 - 1 / t2)).coerceIn(0.0, 1.0)
            val m = DoubleArray(9) { g * m1[it] + (1 - g) * m2[it] }
            val (x, y) = xy(t)
            val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
            val r = m[0] * xyz[0] + m[1] * xyz[1] + m[2] * xyz[2]
            val gr = m[3] * xyz[0] + m[4] * xyz[1] + m[5] * xyz[2]
            val bl = m[6] * xyz[0] + m[7] * xyz[1] + m[8] * xyz[2]
            if (r > 0.01 && gr > 0.01 && bl > 0.01) {
                return RggbChannelVector(
                    (gr / r).toFloat().coerceIn(0.3f, 8f), 1f, 1f, (gr / bl).toFloat().coerceIn(0.3f, 8f),
                )
            }
        }
        // No calibration: a typical phone sensor.
        val r = (1.9 * (t / 5500).pow(0.6)).toFloat().coerceIn(0.5f, 5f)
        val b = (1.7 * (5500 / t).pow(0.9)).toFloat().coerceIn(0.5f, 5f)
        return RggbChannelVector(r, 1f, 1f, b)
    }
}
