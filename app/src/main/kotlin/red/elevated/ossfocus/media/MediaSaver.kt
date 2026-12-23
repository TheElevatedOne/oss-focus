package red.elevated.ossfocus.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** A MediaStore row that is still being written. */
class PendingMedia(val uri: Uri, val name: String, val video: Boolean)

/** Writes photos and videos into DCIM/<folder> through MediaStore. */
class MediaSaver(private val ctx: Context, private val prefs: Prefs) {
    private val resolver = ctx.contentResolver
    private val seq = AtomicInteger(0)
    private var lastStamp = ""

    /** IMG_20261220_184501 style name; a counter is appended when two shots share a second. */
    @Synchronized
    fun name(prefix: String, suffix: String = ""): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val n = if (stamp == lastStamp) seq.incrementAndGet() else {
            lastStamp = stamp
            seq.set(0)
            0
        }
        return prefix + "_" + stamp + (if (n > 0) "_$n" else "") + suffix
    }

    private fun relativeDir() = Environment.DIRECTORY_DCIM + "/" + prefs[P.folder].ifBlank { "OSSFocus" }

    fun create(displayName: String, mime: String, video: Boolean): PendingMedia? {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.DATE_ADDED, now / 1000)
            put(MediaStore.MediaColumns.DATE_MODIFIED, now / 1000)
            put(if (video) MediaStore.Video.Media.DATE_TAKEN else MediaStore.Images.Media.DATE_TAKEN, now)
        }
        val collection: Uri
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir())
            values.put(MediaStore.MediaColumns.IS_PENDING, 1)
            collection = if (video) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), prefs[P.folder].ifBlank { "OSSFocus" })
            dir.mkdirs()
            @Suppress("DEPRECATION")
            values.put(MediaStore.MediaColumns.DATA, File(dir, displayName).absolutePath)
            collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return try {
            val uri = resolver.insert(collection, values)
            if (uri == null) {
                FLog.e(TAG, "MediaStore gave no entry for $displayName ($mime) in ${relativeDir()}")
                return null
            }
            FLog.d(TAG, "MediaStore entry $uri for ${relativeDir()}/$displayName ($mime)")
            PendingMedia(uri, displayName, video)
        } catch (e: Exception) {
            FLog.e(TAG, "MediaStore insert failed for $displayName ($mime) in ${relativeDir()}", e)
            null
        }
    }

    fun output(p: PendingMedia): OutputStream? = try {
        resolver.openOutputStream(p.uri, "w")
    } catch (e: Exception) {
        FLog.e(TAG, "Cannot open ${p.uri}", e)
        null
    }

    fun descriptor(p: PendingMedia): ParcelFileDescriptor? = try {
        resolver.openFileDescriptor(p.uri, "rw")
    } catch (e: Exception) {
        FLog.e(TAG, "Cannot open ${p.uri}", e)
        null
    }

    /** Takes a finished entry away again (a recording that was written anew under another entry). */
    fun delete(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }.onFailure { FLog.w(TAG, "Could not remove $uri: $it") }
    }

    fun publish(p: PendingMedia) {
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                resolver.update(p.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }.onFailure { FLog.w(TAG, "publish failed", it) }
        }
    }

    fun discard(p: PendingMedia) {
        FLog.w(TAG, "Removing the unfinished entry ${p.name} (${p.uri})")
        runCatching { resolver.delete(p.uri, null, null) }.onFailure { FLog.w(TAG, "Could not remove ${p.uri}: $it") }
    }

    /** Stores encoded image bytes as they are. */
    fun saveBytes(bytes: ByteArray, displayName: String, mime: String): Uri? {
        val p = create(displayName, mime, false) ?: return null
        val os = output(p) ?: run {
            discard(p)
            return null
        }
        val t0 = SystemClock.elapsedRealtime()
        return try {
            os.use { it.write(bytes) }
            publish(p)
            FLog.i(TAG, "Saved $displayName: ${bytes.size / 1024} kB in ${SystemClock.elapsedRealtime() - t0} ms -> ${p.uri}")
            p.uri
        } catch (e: Exception) {
            FLog.e(TAG, "Write failed for $displayName (${bytes.size / 1024} kB) after ${SystemClock.elapsedRealtime() - t0} ms", e)
            discard(p)
            null
        }
    }

    /** Stores whatever [writer] produces; used for DNG. */
    /** [attempt]: a first way of writing that has another one behind it; its failure is a warning, not an error. */
    fun saveStream(displayName: String, mime: String, attempt: Boolean = false, writer: (OutputStream) -> Unit): Uri? {
        val p = create(displayName, mime, false) ?: return null
        val os = output(p) ?: run {
            discard(p)
            return null
        }
        val t0 = SystemClock.elapsedRealtime()
        return try {
            os.buffered(1 shl 16).use(writer)
            publish(p)
            FLog.i(TAG, "Saved $displayName in ${SystemClock.elapsedRealtime() - t0} ms -> ${p.uri}")
            p.uri
        } catch (e: Throwable) {
            if (attempt) FLog.w(TAG, "$displayName could not be written this way (${SystemClock.elapsedRealtime() - t0} ms): $e")
            else FLog.e(TAG, "Write failed for $displayName after ${SystemClock.elapsedRealtime() - t0} ms", e)
            discard(p)
            null
        }
    }

    class ExifData(
        val rotation: Int,
        val mirror: Boolean = false,
        val exposureNs: Long? = null,
        val iso: Int? = null,
        val aperture: Float? = null,
        val focalMm: Float? = null,
        val flash: Boolean = false,
        val location: Location? = null,
        val software: String = "OSS Focus",
        val comment: String? = null,
        /** An XMP packet to carry along (what makes a viewer show a sphere as one), without the wrapper around it. */
        val xmp: String? = null,
    )

    /** The shooting data the camera would have written into a file of its own. */
    private fun fill(e: ExifInterface, exif: ExifData) {
        e.setAttribute(ExifInterface.TAG_ORIENTATION, orientationTag(exif.rotation, exif.mirror).toString())
        e.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        e.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        e.setAttribute(ExifInterface.TAG_SOFTWARE, exif.software)
        val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        e.setAttribute(ExifInterface.TAG_DATETIME, stamp)
        e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, stamp)
        exif.exposureNs?.let { e.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        exif.iso?.let { e.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        exif.aperture?.let { e.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
        exif.focalMm?.let { e.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).toInt()}/1000") }
        e.setAttribute(ExifInterface.TAG_FLASH, if (exif.flash) "1" else "0")
        exif.comment?.let { e.setAttribute(ExifInterface.TAG_USER_COMMENT, it) }
        exif.location?.let { e.setGpsInfo(it) }
    }

    /**
     * A picture kept pixel for pixel, as PNG, with its shooting data. [bmp] is upright already and stays the
     * caller's. Written beside the gallery first: a PNG of a whole photo takes a moment, and the shooting data
     * goes into the finished file.
     */
    fun savePng(bmp: Bitmap, displayName: String, exif: ExifData): Uri? {
        val tmp = File(ctx.cacheDir, "png-${System.nanoTime()}.png")
        val t0 = SystemClock.elapsedRealtime()
        fun encode() = tmp.outputStream().buffered(1 shl 16).use {
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) throw java.io.IOException("the PNG encoder gave up")
        }
        return try {
            encode()
            val plain = tmp.length()
            val tPng = SystemClock.elapsedRealtime()
            try {
                val e = ExifInterface(tmp)
                fill(e, exif)
                e.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, bmp.width.toString())
                e.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, bmp.height.toString())
                e.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, bmp.width.toString())
                e.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, bmp.height.toString())
                e.saveAttributes()
                if (tmp.length() < plain) throw java.io.IOException("the file shrank from $plain to ${tmp.length()} bytes")
            } catch (t: Throwable) {
                // The picture counts for more than the notes in it: once more, without them.
                FLog.w(TAG, "Shooting data could not be written into $displayName, saving without", t)
                encode()
            }
            FLog.d(TAG, "$displayName: PNG ${bmp.width}x${bmp.height}, ${tmp.length() / 1024} kB, encoded in ${tPng - t0} ms, shooting data in ${SystemClock.elapsedRealtime() - tPng} ms")
            saveStream(displayName, "image/png") { out -> tmp.inputStream().use { it.copyTo(out, 1 shl 16) } }
        } catch (t: Throwable) {
            FLog.e(TAG, "PNG could not be written for $displayName after ${SystemClock.elapsedRealtime() - t0} ms", t)
            null
        } finally {
            tmp.delete()
        }
    }

    /** JPEG encoded by the app (stacks, HDR): add the metadata the camera HAL would have written. */
    fun saveJpegWithExif(jpeg: ByteArray, displayName: String, exif: ExifData): Uri? {
        val tmp = File(ctx.cacheDir, "exif-${System.nanoTime()}.jpg")
        return try {
            tmp.writeBytes(jpeg)
            val e = ExifInterface(tmp)
            fill(e, exif)
            e.saveAttributes()
            val done = tmp.readBytes()
            saveBytes(exif.xmp?.let { withXmp(done, it) } ?: done, displayName, "image/jpeg")
        } catch (t: Throwable) {
            FLog.w(TAG, "EXIF write failed, saving without", t)
            saveBytes(jpeg, displayName, "image/jpeg")
        } finally {
            tmp.delete()
        }
    }

    /** Saves a re-encoded, already upright JPEG with the shooting data of the camera's [original] file. */
    fun saveJpegCopyExif(jpeg: ByteArray, original: ByteArray, displayName: String): Uri? = saveBytes(copyExif(jpeg, original), displayName, "image/jpeg")

    /** A re-encoded, already upright JPEG with the shooting data of the camera's [original] file put into it. */
    fun copyExif(jpeg: ByteArray, original: ByteArray): ByteArray {
        val tmp = File(ctx.cacheDir, "exif-${System.nanoTime()}.jpg")
        return try {
            tmp.writeBytes(jpeg)
            val from = ExifInterface(java.io.ByteArrayInputStream(original))
            val e = ExifInterface(tmp)
            for (tag in Finish.COPY_TAGS) from.getAttribute(tag)?.let { e.setAttribute(tag, it) }
            e.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            e.setAttribute(ExifInterface.TAG_SOFTWARE, "OSS Focus")
            e.saveAttributes()
            tmp.readBytes()
        } catch (t: Throwable) {
            FLog.w(TAG, "EXIF copy failed, saving without", t)
            jpeg
        } finally {
            tmp.delete()
        }
    }

    /** Losslessly mirrors a saved JPEG by changing its EXIF orientation (front camera "as previewed"). */
    fun mirrorInPlace(jpeg: ByteArray): ByteArray {
        val tmp = File(ctx.cacheDir, "mirror-${System.nanoTime()}.jpg")
        return try {
            tmp.writeBytes(jpeg)
            val e = ExifInterface(tmp)
            // The sensor image is mirrored along its own horizontal axis, which is the vertical one after rotation.
            val o = e.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val flipped = when (o) {
                ExifInterface.ORIENTATION_ROTATE_90 -> ExifInterface.ORIENTATION_TRANSPOSE
                ExifInterface.ORIENTATION_ROTATE_270 -> ExifInterface.ORIENTATION_TRANSVERSE
                ExifInterface.ORIENTATION_ROTATE_180 -> ExifInterface.ORIENTATION_FLIP_VERTICAL
                else -> ExifInterface.ORIENTATION_FLIP_HORIZONTAL
            }
            e.setAttribute(ExifInterface.TAG_ORIENTATION, flipped.toString())
            e.saveAttributes()
            tmp.readBytes()
        } catch (t: Throwable) {
            FLog.w(TAG, "mirror failed", t)
            jpeg
        } finally {
            tmp.delete()
        }
    }

    fun thumbnail(uri: Uri): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 29) {
            resolver.loadThumbnail(uri, Size(256, 256), null)
        } else {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 16 }) }
        }
    } catch (e: Throwable) {
        FLog.v(TAG, "No thumbnail for $uri: $e")
        null
    }

    /** Newest item in our folder, for the gallery button after a restart. */
    fun latest(): Pair<Uri, Boolean>? {
        if (Build.VERSION.SDK_INT < 29) return null
        var best: Triple<Uri, Boolean, Long>? = null
        for (video in booleanArrayOf(false, true)) {
            val col = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            runCatching {
                resolver.query(
                    col, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf(relativeDir() + "%"),
                    MediaStore.MediaColumns.DATE_ADDED + " DESC",
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val added = c.getLong(1)
                        if (best == null || added > best!!.third) {
                            best = Triple(Uri.withAppendedPath(col, c.getLong(0).toString()), video, added)
                        }
                    }
                }
            }
        }
        return best?.let { it.first to it.second }
    }

    companion object {
        private const val TAG = "saver"

        /**
         * [jpeg] with an XMP packet in a segment of its own, after the EXIF one where there is one: that is where
         * viewers look for it. Returned unchanged when the packet is too long for a segment or the file is no JPEG.
         */
        fun withXmp(jpeg: ByteArray, xmp: String): ByteArray {
            val head = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
            val body = ("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>$xmp<?xpacket end=\"w\"?>").toByteArray(Charsets.UTF_8)
            val length = 2 + head.size + body.size
            if (length > 0xFFFF || jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return jpeg
            // After the start marker, and after the first segment when that is the EXIF one (or the JFIF header).
            var at = 2
            while (at + 4 <= jpeg.size && jpeg[at] == 0xFF.toByte() && (jpeg[at + 1] == 0xE0.toByte() || jpeg[at + 1] == 0xE1.toByte())) {
                val exifOrJfif = at + 10 <= jpeg.size && (
                    String(jpeg, at + 4, 4, Charsets.US_ASCII) == "Exif" || String(jpeg, at + 4, 4, Charsets.US_ASCII) == "JFIF"
                    )
                if (!exifOrJfif) break
                at += 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
            }
            if (at > jpeg.size) return jpeg
            val out = ByteArray(jpeg.size + 2 + length)
            System.arraycopy(jpeg, 0, out, 0, at)
            out[at] = 0xFF.toByte()
            out[at + 1] = 0xE1.toByte()
            out[at + 2] = (length shr 8).toByte()
            out[at + 3] = (length and 0xFF).toByte()
            System.arraycopy(head, 0, out, at + 4, head.size)
            System.arraycopy(body, 0, out, at + 4 + head.size, body.size)
            System.arraycopy(jpeg, at, out, at + 2 + length, jpeg.size - at)
            return out
        }

        /**
         * A motion photo: [jpeg] with the clip [mp4] behind it, and the note in the picture's data that tells a
         * gallery where the clip is and at which moment of it ([presentUs]) the photo was taken. Written the way
         * Google's format asks, with the older "micro video" names beside it for galleries that only know those.
         */
        fun motionPhoto(jpeg: ByteArray, mp4: ByteArray, presentUs: Long): ByteArray {
            val xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                "<rdf:Description rdf:about=\"\" xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" " +
                "xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" " +
                "GCamera:MotionPhoto=\"1\" GCamera:MotionPhotoVersion=\"1\" GCamera:MotionPhotoPresentationTimestampUs=\"$presentUs\" " +
                "GCamera:MicroVideo=\"1\" GCamera:MicroVideoVersion=\"1\" GCamera:MicroVideoOffset=\"${mp4.size}\" " +
                "GCamera:MicroVideoPresentationTimestampUs=\"$presentUs\">" +
                "<Container:Directory><rdf:Seq>" +
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/></rdf:li>" +
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"${mp4.size}\" Item:Padding=\"0\"/></rdf:li>" +
                "</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"
            val still = withXmp(jpeg, xmp)
            // Without the note nothing would find the clip: the photo then stays a plain one.
            if (still === jpeg) return jpeg
            val out = ByteArray(still.size + mp4.size)
            System.arraycopy(still, 0, out, 0, still.size)
            System.arraycopy(mp4, 0, out, still.size, mp4.size)
            return out
        }

        fun orientationTag(rotation: Int, mirror: Boolean): Int = if (!mirror) {
            when (rotation) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
        } else {
            when (rotation) {
                90 -> ExifInterface.ORIENTATION_TRANSPOSE
                180 -> ExifInterface.ORIENTATION_FLIP_VERTICAL
                270 -> ExifInterface.ORIENTATION_TRANSVERSE
                else -> ExifInterface.ORIENTATION_FLIP_HORIZONTAL
            }
        }

        /** Small upright preview of a JPEG that is still in memory. */
        /** A small copy of a picture the app holds, for the corner of the screen. */
        fun thumbOf(bmp: Bitmap, target: Int = 256): Bitmap? = try {
            val k = target.toFloat() / maxOf(bmp.width, bmp.height, 1)
            if (k >= 1f) bmp.copy(Bitmap.Config.ARGB_8888, false)
            else Bitmap.createScaledBitmap(bmp, maxOf(1, Math.round(bmp.width * k)), maxOf(1, Math.round(bmp.height * k)), true)
        } catch (t: Throwable) {
            null
        }

        fun thumbFromJpeg(bytes: ByteArray, target: Int = 256): Bitmap? = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            val m = Matrix()
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            }
            if (bmp == null || m.isIdentity) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        } catch (t: Throwable) {
            null
        }
    }
}
