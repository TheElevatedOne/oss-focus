package red.elevated.ossfocus.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import red.elevated.ossfocus.log.FLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A colour look: one 4x5 colour matrix, shown live on the viewfinder and baked into the saved photo. */
class Look(val id: String, val label: String, private val build: () -> ColorMatrix) {
    /** The matrix at [strength] 0..100; 0 is the unchanged picture. */
    fun matrix(strength: Int): FloatArray {
        val m = build().array
        val s = strength.coerceIn(0, 100) / 100f
        val out = FloatArray(20)
        for (i in 0 until 20) {
            val identity = if (i % 6 == 0) 1f else 0f
            out[i] = identity + (m[i] - identity) * s
        }
        return out
    }
}

object Looks {
    private fun sat(v: Float) = ColorMatrix().apply { setSaturation(v) }

    /** Contrast around mid grey, plus a lift of the black point (0..255 units). */
    private fun contrast(c: Float, lift: Float = 0f) = ColorMatrix(
        floatArrayOf(
            c, 0f, 0f, 0f, 127.5f * (1 - c) + lift,
            0f, c, 0f, 0f, 127.5f * (1 - c) + lift,
            0f, 0f, c, 0f, 127.5f * (1 - c) + lift,
            0f, 0f, 0f, 1f, 0f,
        ),
    )

    private fun gain(r: Float, g: Float, b: Float) = ColorMatrix().apply { setScale(r, g, b, 1f) }

    private fun chain(vararg m: ColorMatrix): ColorMatrix {
        val out = ColorMatrix()
        for (x in m) out.postConcat(x)
        return out
    }

    val all: List<Look> = listOf(
        Look("none", "Original") { ColorMatrix() },
        Look("vivid", "Vivid") { chain(sat(1.35f), contrast(1.08f)) },
        Look("soft", "Soft") { chain(sat(0.9f), contrast(0.9f, 6f)) },
        Look("warm", "Warm") { chain(gain(1.08f, 1.01f, 0.9f), sat(1.05f)) },
        Look("cool", "Cool") { chain(gain(0.92f, 1f, 1.1f), sat(1.05f)) },
        Look("film", "Film") { chain(sat(0.82f), contrast(0.9f, 10f), gain(1.04f, 1f, 0.94f)) },
        Look("teal", "Teal") { chain(sat(1.15f), gain(0.94f, 1.03f, 1.06f), contrast(1.05f)) },
        Look("gold", "Gold") { chain(sat(1.1f), gain(1.1f, 1.03f, 0.84f), contrast(1.04f)) },
        Look("fade", "Fade") { chain(sat(0.7f), contrast(0.82f, 18f)) },
        Look("mono", "Mono") { sat(0f) },
        Look("noir", "Noir") { chain(sat(0f), contrast(1.4f, -6f)) },
        Look("sepia", "Sepia") { chain(sat(0f), gain(1.1f, 0.95f, 0.75f)) },
        Look("blue", "Blue") { chain(sat(0f), gain(0.85f, 0.97f, 1.18f), contrast(1.1f)) },
    )

    fun byId(id: String): Look = all.firstOrNull { it.id == id } ?: all.first()

    /** Null when the look changes nothing. */
    fun matrixFor(id: String, strength: Int): FloatArray? =
        if (id == "none" || strength <= 0) null else byId(id).matrix(strength)
}

/** The last step of a photo: upright pixels, the chosen look, the watermark. */
object Finish {
    private const val TAG = "finish"

    class Info(val exposureNs: Long? = null, val iso: Int? = null, val aperture: Float? = null, val focal35: Int? = null)

    fun deviceName(): String {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        return if (Build.MODEL.startsWith(maker, ignoreCase = true)) Build.MODEL else "$maker ${Build.MODEL}"
    }

    private fun describe(i: Info): String {
        val parts = ArrayList<String>()
        i.focal35?.takeIf { it > 0 }?.let { parts += "$it mm" }
        i.aperture?.takeIf { it > 0f }?.let { parts += "f/%.1f".format(Locale.US, it) }
        i.exposureNs?.takeIf { it > 0 }?.let {
            parts += if (it >= 400_000_000L) "%.1f s".format(Locale.US, it / 1e9) else "1/${(1e9 / it).roundToInt()} s"
        }
        i.iso?.takeIf { it > 0 }?.let { parts += "ISO $it" }
        return parts.joinToString("   ")
    }

    private fun infoFromExif(e: ExifInterface): Info {
        val t = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        return Info(
            exposureNs = if (t > 0) (t * 1e9).toLong() else null,
            iso = e.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0).takeIf { it > 0 },
            aperture = e.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).toFloat().takeIf { it > 0f },
            focal35 = e.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).takeIf { it > 0 },
        )
    }

    /**
     * Returns an upright JPEG with the look and watermark applied, or null when nothing could be done
     * (the caller keeps the original then).
     *
     * @param rotation clockwise degrees the pixels need to be upright; null reads it from the JPEG's EXIF
     * @param watermark "off", "corner" (text over the picture) or "frame" (white band under it)
     */
    fun apply(
        jpeg: ByteArray, rotation: Int?, mirror: Boolean, look: FloatArray?, watermark: String, info: Info?, quality: Int,
        document: String? = null, tilt: TiltShift.Spec? = null, enlarge: Float = 1f,
    ): ByteArray? {
        val t0 = System.nanoTime()
        var out: Bitmap? = null
        return try {
            var rot = rotation ?: 0
            var flip = mirror
            var meta = info
            if (rotation == null || info == null) {
                val e = ExifInterface(ByteArrayInputStream(jpeg))
                if (rotation == null) {
                    rot = e.rotationDegrees
                    flip = flip != e.isFlipped
                }
                if (info == null) meta = infoFromExif(e)
            }
            val src = enlarged(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null, enlarge, true)
            val done = draw(src, true, rot, flip, look, watermark, meta, document, tilt)
            out = done
            val bos = ByteArrayOutputStream(jpeg.size)
            done.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 100), bos)
            FLog.d(TAG, "Finished ${done.width}x${done.height} (rotation $rot, mirror $flip, look ${look != null}, watermark $watermark, tilt-shift ${tilt != null}) in ${(System.nanoTime() - t0) / 1_000_000} ms")
            bos.toByteArray()
        } catch (t: Throwable) {
            FLog.w(TAG, "Look / watermark could not be applied, keeping the camera's picture: $t")
            null
        } finally {
            out?.recycle()
        }
    }

    /**
     * The same on pixels the app holds itself, upright already (a photo that is kept without compression): the
     * finished picture, or null when it could not be drawn. [src] stays the caller's either way.
     */
    fun onPixels(
        src: Bitmap, look: FloatArray?, watermark: String, info: Info?, document: String? = null, tilt: TiltShift.Spec? = null, enlarge: Float = 1f,
    ): Bitmap? = try {
        val t0 = System.nanoTime()
        val from = enlarged(src, enlarge, false)
        draw(from, from !== src, 0, false, look, watermark, info, document, tilt).also {
            FLog.d(TAG, "Finished ${it.width}x${it.height} on the pixels themselves (look ${look != null}, watermark $watermark, tilt-shift ${tilt != null}, page ${document != null}) in ${(System.nanoTime() - t0) / 1_000_000} ms")
        }
    } catch (t: Throwable) {
        FLog.w(TAG, "Look / watermark could not be applied, keeping the picture as it is: $t")
        null
    }

    /**
     * Zoom past what the camera reaches: the middle of the picture, one [by]th of its width and height, brought
     * back to the picture's size. [own]: [src] is this function's to recycle once it has been replaced.
     */
    fun enlarged(src: Bitmap, by: Float, own: Boolean): Bitmap {
        if (by <= 1.01f) return src
        val w = (src.width / by).toInt().coerceAtLeast(8)
        val h = (src.height / by).toInt().coerceAtLeast(8)
        val t0 = System.nanoTime()
        val m = Matrix().apply { setScale(src.width.toFloat() / w, src.height.toFloat() / h) }
        val out = Bitmap.createBitmap(src, (src.width - w) / 2, (src.height - h) / 2, w, h, m, true)
        FLog.d(TAG, "Enlarged ${"%.2f".format(by)} times: the middle ${w}x$h of ${src.width}x${src.height} in ${(System.nanoTime() - t0) / 1_000_000} ms")
        if (own && out !== src) src.recycle()
        return out
    }

    /** The drawing itself; the result is the caller's. [own]: the source is this function's to recycle, as early as it can. */
    private fun draw(
        source: Bitmap, own: Boolean, rot0: Int, flip0: Boolean, look: FloatArray?, watermark: String, meta: Info?, document: String?,
        tilt: TiltShift.Spec?,
    ): Bitmap {
        var src: Bitmap? = source
        var out: Bitmap? = null
        var rot = rot0
        var flip = flip0
        fun drop(b: Bitmap?) {
            if (b != null && (own || b !== source) && !b.isRecycled) b.recycle()
        }
        try {
            if (document != null) {
                // Documents mode: upright first, then the sheet is cut out, laid flat and cleaned.
                var up = source
                if (rot != 0 || flip) {
                    val tm = Matrix().apply { postRotate(rot.toFloat()); if (flip) postScale(-1f, 1f) }
                    val turned = Bitmap.createBitmap(up, 0, 0, up.width, up.height, tm, true)
                    if (turned !== up) drop(up)
                    up = turned
                }
                src = up
                val quad = DocScan.find(up)
                FLog.i(TAG, "Document: outline ${quad?.joinToString(" ") { "%.3f".format(Locale.US, it) } ?: "not found, whole picture kept"}")
                val page = DocScan.flatten(up, quad, document)
                if (page !== up) drop(up)
                src = page
                rot = 0
                flip = false
            }
            val from = src!!
            val turned = rot % 180 != 0
            val w = if (turned) from.height else from.width
            val h = if (turned) from.width else from.height
            val short = min(w, h)
            val band = if (watermark == "frame") (short * 0.11f).roundToInt() else 0
            // In the colours the camera wrote (Display P3 where it has them), so nothing is narrowed on the way.
            val done = Bitmap.createBitmap(w, h + band, Bitmap.Config.ARGB_8888, true, from.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
            out = done
            val canvas = Canvas(done)
            if (band > 0) canvas.drawColor(Color.WHITE)
            val m = Matrix()
            m.postTranslate(-from.width / 2f, -from.height / 2f)
            m.postRotate(rot.toFloat())
            if (flip) m.postScale(-1f, 1f)
            m.postTranslate(w / 2f, h / 2f)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            if (look != null) paint.colorFilter = ColorMatrixColorFilter(look)
            canvas.drawBitmap(from, m, paint)
            drop(from)
            src = null
            if (tilt != null) {
                // Only the picture, not the white band under it.
                val ok = if (band == 0) {
                    TiltShift.apply(done, tilt)
                } else {
                    val pic = Bitmap.createBitmap(done, 0, 0, w, h)
                    val did = TiltShift.apply(pic, tilt)
                    if (did) canvas.drawBitmap(pic, 0f, 0f, null)
                    pic.recycle()
                    did
                }
                if (!ok) FLog.w(TAG, "Tilt-shift could not be put on: the picture stays sharp all over")
            }
            if (watermark != "off") drawWatermark(canvas, w, h, band, short, meta)
            out = null
            return done
        } finally {
            drop(src)
            out?.recycle()
        }
    }

    private fun drawWatermark(canvas: Canvas, w: Int, h: Int, band: Int, short: Int, info: Info?) {
        val name = deviceName()
        val details = info?.let { describe(it) }.orEmpty()
        val date = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US).format(Date())
        val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        val plain = Paint(Paint.ANTI_ALIAS_FLAG)
        if (band > 0) {
            val pad = band * 0.42f
            bold.color = Color.BLACK
            bold.textSize = band * 0.3f
            plain.color = Color.DKGRAY
            plain.textSize = band * 0.21f
            canvas.drawText(name, pad, h + band * 0.47f, bold)
            canvas.drawText(date, pad, h + band * 0.78f, plain)
            if (details.isNotEmpty()) {
                plain.textAlign = Paint.Align.RIGHT
                plain.textSize = min(band * 0.24f, max(band * 0.14f, (w * 0.5f) / max(1, details.length) * 1.9f))
                canvas.drawText(details, w - pad, h + band * 0.62f, plain)
            }
        } else {
            val size = short * 0.026f
            val pad = short * 0.035f
            for (p in listOf(bold, plain)) {
                p.color = Color.WHITE
                p.setShadowLayer(size * 0.35f, 0f, size * 0.06f, 0xB0000000.toInt())
            }
            bold.textSize = size
            plain.textSize = size * 0.78f
            val second = listOf(details, date).filter { it.isNotEmpty() }.joinToString("   ·   ")
            canvas.drawText(name, pad, h - pad - size * 1.15f, bold)
            canvas.drawText(second, pad, h - pad, plain)
        }
    }

    /** EXIF tags worth carrying over when a camera JPEG is re-encoded. */
    val COPY_TAGS = arrayOf(
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_DIGITAL_ZOOM_RATIO, ExifInterface.TAG_SCENE_CAPTURE_TYPE, ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
    )
}
