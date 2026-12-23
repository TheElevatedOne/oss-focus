package red.elevated.ossfocus.media

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import red.elevated.ossfocus.log.FLog
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Slow motion by what really arrived. The camera is recorded in real time; afterwards the file's timestamps are
 * rewritten so that every frame the encoder got plays for a thirtieth of a second. Nothing is encoded again.
 *
 * A recorder told "240 in, 30 out" stretches time eight times whatever comes in, and a phone in a dim room
 * delivers 120, 60 or 30 frames a second under the name of 240: the result is a slide show at 4 fps.
 */
object Retime {
    private const val TAG = "retime"

    /** Slow motion plays at this rate. */
    const val PLAY_FPS = 30f

    /** Below this many frames a second there is nothing to slow down. */
    const val MIN_FPS = 45f

    /** A file with fewer frames than this is no video. */
    const val MIN_FRAMES = 10

    /**
     * [scale]: what the file's timestamps are multiplied by. [realFps]: what arrived. [playFps]: what the file
     * plays at afterwards. [slowed]: it is slow motion (and not the recording brought back to its real pace).
     */
    class Timing(val scale: Double, val realFps: Float, val playFps: Float, val slowed: Boolean) {
        /** How many times slower than life. */
        val factor: Float get() = realFps / playFps
    }

    /**
     * [frames] the file holds over [fileSpanUs] (first to last timestamp in it), taken over [realSpanUs] of the
     * sensor's time (0 if unknown: the file's own time is believed then). [slow]: slow motion is wanted.
     * [half]: test, play at half of what arrived whatever that is. Null when there is too little to go by.
     */
    fun timing(frames: Int, fileSpanUs: Long, realSpanUs: Long, slow: Boolean, half: Boolean = false): Timing? {
        if (frames < MIN_FRAMES || fileSpanUs <= 0) return null
        val span = if (realSpanUs > 0) realSpanUs else fileSpanUs
        val real = (frames - 1) * 1e6f / span
        val play = when {
            half -> real / 2
            slow && real >= MIN_FPS -> PLAY_FPS
            else -> real
        }
        val target = (frames - 1) * 1e6 / play
        return Timing(target / fileSpanUs, real, play, half || (slow && real >= MIN_FPS))
    }

    /** The video track's frames: how many, the first and last timestamp (us), and all of them in the order they are shown. */
    class Count(val frames: Int, val firstUs: Long, val lastUs: Long, val shown: LongArray)

    /**
     * The new time of the frame that was at [ptsUs]. With [evenUs] the frames are spaced evenly by that much, in
     * the order they are shown ([shown], sorted): slow motion then runs smoothly whatever the camera's own pace
     * did. Without, time is only multiplied by [scale].
     */
    fun newTime(ptsUs: Long, shown: LongArray, scale: Double, evenUs: Long): Long {
        if (evenUs > 0) {
            val at = java.util.Arrays.binarySearch(shown, ptsUs)
            return (if (at >= 0) at else -at - 1).toLong() * evenUs
        }
        return ((ptsUs - (shown.firstOrNull() ?: 0L)).coerceAtLeast(0) * scale).toLong()
    }

    private fun videoTrack(x: MediaExtractor): Int {
        for (i in 0 until x.trackCount) if (x.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) return i
        return -1
    }

    fun count(ctx: Context, src: Uri): Count? {
        val x = MediaExtractor()
        return try {
            x.setDataSource(ctx, src, null)
            val t = videoTrack(x)
            if (t < 0) return null
            x.selectTrack(t)
            var n = 0
            var all = LongArray(4096)
            while (true) {
                val ts = x.sampleTime
                if (ts < 0) break
                if (n == all.size) all = all.copyOf(n * 2)
                all[n++] = ts
                if (!x.advance()) break
            }
            all = all.copyOf(n)
            all.sort()
            if (n == 0) Count(0, 0, 0, all) else Count(n, all[0], all[n - 1], all)
        } catch (t: Throwable) {
            FLog.w(TAG, "The recording could not be read back: $t")
            null
        } finally {
            runCatching { x.release() }
        }
    }

    /**
     * Copies the picture of [src] into [dst] with new times for its frames ([newTime]). Sound is left out: it
     * cannot be stretched this way. [captureFps] is written into the file as the rate it was taken at, which is
     * what galleries go by to call it slow motion. Frames written, or -1.
     */
    fun copy(ctx: Context, src: Uri, dst: FileDescriptor, shown: LongArray, scale: Double, evenUs: Long, playFps: Float, captureFps: Float?): Int {
        val x = MediaExtractor()
        var mux: MediaMuxer? = null
        var started = false
        val t0 = SystemClock.elapsedRealtime()
        return try {
            x.setDataSource(ctx, src, null)
            val t = videoTrack(x)
            if (t < 0) return -1
            x.selectTrack(t)
            val format = x.getTrackFormat(t)
            val turn = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else rotationOf(ctx, src)
            runCatching { format.setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(playFps).coerceAtLeast(1)) }
            if (captureFps != null) runCatching { format.setFloat(MediaFormat.KEY_CAPTURE_RATE, captureFps) }
            val m = MediaMuxer(dst, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = m
            m.setOrientationHint(((turn % 360) + 360) % 360)
            locationOf(ctx, src)?.let { (lat, lon) -> runCatching { m.setLocation(lat, lon) } }
            val out = m.addTrack(format)
            m.start()
            started = true
            val room = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            // Before Android 9 a frame's size is not told in advance: room for the largest a 4K frame can be.
            var buf = ByteBuffer.allocateDirect(room.coerceIn(if (Build.VERSION.SDK_INT >= 28) 1 shl 20 else 12 shl 20, 32 shl 20))
            val info = MediaCodec.BufferInfo()
            var n = 0
            while (true) {
                if (Build.VERSION.SDK_INT >= 28 && x.sampleSize > buf.capacity()) buf = ByteBuffer.allocateDirect((x.sampleSize * 3 / 2).toInt())
                buf.clear()
                val size = x.readSampleData(buf, 0)
                if (size < 0) break
                info.set(0, size, newTime(x.sampleTime, shown, scale, evenUs), if (x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(out, buf, info)
                n++
                if (!x.advance()) break
            }
            m.stop()
            started = false
            FLog.i(TAG, "$n frames written " + (if (evenUs > 0) "$evenUs us apart" else "with their time multiplied by ${"%.3f".format(scale)}") + " in ${SystemClock.elapsedRealtime() - t0} ms")
            n
        } catch (t: Throwable) {
            FLog.e(TAG, "The recording could not be written again", t)
            if (started) runCatching { mux?.stop() }
            -1
        } finally {
            runCatching { mux?.release() }
            runCatching { x.release() }
        }
    }

    private fun rotationOf(ctx: Context, src: Uri): Int = meta(ctx, src, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

    /** "+48.1486+017.1077/" as the recorder writes it. */
    private fun locationOf(ctx: Context, src: Uri): Pair<Float, Float>? = parseLocation(meta(ctx, src, MediaMetadataRetriever.METADATA_KEY_LOCATION))

    fun parseLocation(s: String?): Pair<Float, Float>? {
        val m = Regex("^([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)").find(s ?: return null) ?: return null
        val lat = m.groupValues[1].toFloatOrNull() ?: return null
        val lon = m.groupValues[2].toFloatOrNull() ?: return null
        return if (lat in -90f..90f && lon in -180f..180f) lat to lon else null
    }

    private fun meta(ctx: Context, src: Uri, key: Int): String? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, src)
            r.extractMetadata(key)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { r.release() }
        }
    }
}
