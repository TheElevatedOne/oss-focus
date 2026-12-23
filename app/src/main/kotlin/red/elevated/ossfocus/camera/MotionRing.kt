package red.elevated.ossfocus.camera

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.proc.NativeProc
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Motion photos: the viewfinder's last second and a half is kept as compressed video, and a photo takes that and
 * the second and a half after it along as a short clip. The frames come from the small picture stream every
 * camera has next to the photo one, so no phone needs anything special for it. No sound: the microphone stays off
 * in Photo.
 */
class MotionRing(val size: Size, private val cacheDir: File) {
    private class Sample(val data: ByteArray, val ptsUs: Long, val key: Boolean)

    /** One photo's wait for its clip. */
    class Ticket internal constructor(internal val markUs: Long, internal val rotation: Int) {
        private var done = false
        private var mp4: ByteArray? = null
        private var presentUs = 0L
        private var cb: ((ByteArray?, Long) -> Unit)? = null

        /** [then] is called once: with the clip and where in it the photo was taken, or with null when there is none. */
        fun await(then: (ByteArray?, Long) -> Unit) {
            val now = synchronized(this) {
                if (!done) {
                    cb = then
                    false
                } else {
                    true
                }
            }
            if (now) then(mp4, presentUs)
        }

        internal fun finish(clip: ByteArray?, at: Long) {
            val then = synchronized(this) {
                if (done) return
                done = true
                mp4 = clip
                presentUs = at
                cb.also { cb = null }
            }
            then?.invoke(clip, at)
        }
    }

    private val thread = HandlerThread("motion").apply { start() }
    private val mh = Handler(thread.looper)
    @Volatile private var codec: MediaCodec? = null
    private var format: MediaFormat? = null
    private val free = ArrayDeque<Int>()
    private val ring = ArrayDeque<Sample>()
    private val waiting = ArrayList<Ticket>()
    @Volatile private var lastFedUs = 0L
    @Volatile private var closed = false
    private var fed = 0
    private var dropped = 0
    private var copyFailed = false

    /** False where no encoder takes this size: the photo is then saved without a clip. */
    fun start(): Boolean {
        return try {
            val f = MediaFormat.createVideoFormat(MIME, size.width, size.height)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            f.setInteger(MediaFormat.KEY_BIT_RATE, (size.width.toLong() * size.height * 30 * 12 / 100).toInt().coerceIn(1_500_000, 12_000_000))
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            f.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 0.5f)
            val c = MediaCodec.createEncoderByType(MIME)
            c.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                    synchronized(free) { free.addLast(index) }
                }

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val buf = codec.getOutputBuffer(index)
                            if (buf != null) {
                                val data = ByteArray(info.size)
                                buf.position(info.offset)
                                buf.get(data)
                                add(Sample(data, info.presentationTimeUs, (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0))
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                    } catch (e: IllegalStateException) {
                        if (!closed) FLog.w(TAG, "Motion clip: a compressed frame could not be read: $e")
                    }
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    FLog.w(TAG, "Motion clip: the encoder failed: ${e.diagnosticInfo}")
                    for (t in waiting) t.finish(null, 0)
                    waiting.clear()
                }

                override fun onOutputFormatChanged(codec: MediaCodec, f: MediaFormat) {
                    format = f
                }
            }, mh)
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            codec = c
            FLog.i(TAG, "Motion clip: keeping the last ${PRE_US / 1000} ms at ${size.width}x${size.height} with ${c.name}")
            true
        } catch (e: Exception) {
            FLog.w(TAG, "Motion clip: no encoder for ${size.width}x${size.height}: $e")
            close()
            false
        }
    }

    /** A frame of the small picture stream, on its own thread. Frames the encoder has no room for are left out. */
    fun feed(img: Image) {
        val c = codec ?: return
        if (closed || copyFailed || img.width != size.width || img.height != size.height) return
        val index = synchronized(free) { free.removeFirstOrNull() }
        if (index == null) {
            dropped++
            return
        }
        try {
            val dst = c.getInputImage(index)
            var ok = dst != null
            if (dst != null) {
                for (i in 0..2) {
                    val sp = img.planes[i]
                    val dp = dst.planes[i]
                    val pw = if (i == 0) size.width else size.width / 2
                    val ph = if (i == 0) size.height else size.height / 2
                    val r = NativeProc.copyPlane(sp.buffer, sp.rowStride, sp.pixelStride, dp.buffer, dp.rowStride, dp.pixelStride, pw, ph)
                    if (r != 0) {
                        ok = false
                        if (!copyFailed) FLog.w(TAG, "Motion clip: plane $i could not be copied ($r): rows ${sp.rowStride}/${dp.rowStride}, steps ${sp.pixelStride}/${dp.pixelStride}")
                        copyFailed = true
                        break
                    }
                }
            }
            val us = img.timestamp / 1000
            // A frame that could not be filled goes back empty: the buffer has to be returned.
            c.queueInputBuffer(index, 0, if (ok) size.width * size.height * 3 / 2 else 0, us, 0)
            if (ok) {
                lastFedUs = us
                fed++
            }
        } catch (e: IllegalStateException) {
            if (!closed) FLog.w(TAG, "Motion clip: a frame could not be given to the encoder: $e")
        }
    }

    /**
     * A photo was taken at [sensorNs] on the camera's clock: its clip is ready a second and a half later. Null when
     * nothing is being kept.
     */
    fun mark(sensorNs: Long, rotation: Int): Ticket? {
        if (closed || codec == null || copyFailed || lastFedUs == 0L) return null
        var us = sensorNs / 1000
        // A time that does not fit the frames' (another clock, or none): the newest frame's stands in.
        if (us <= 0 || abs(us - lastFedUs) > 3_000_000) us = lastFedUs
        val t = Ticket(us, rotation)
        mh.post {
            if (closed) {
                t.finish(null, 0)
                return@post
            }
            waiting += t
            mh.postDelayed({ if (waiting.remove(t)) make(t, "time is up") }, (POST_US / 1000) + 1500)
        }
        return t
    }

    private fun add(s: Sample) {
        ring.addLast(s)
        // Whole groups of frames go once nothing waits for them: a clip can only begin with a full picture.
        if (s.key) {
            val keep = (waiting.minOfOrNull { it.markUs } ?: s.ptsUs) - PRE_US
            var cut = -1
            for ((i, x) in ring.withIndex()) {
                if (x.key && x.ptsUs <= keep) cut = i
            }
            repeat(cut) { ring.removeFirst() }
        }
        if (waiting.isNotEmpty()) {
            val ready = waiting.filter { s.ptsUs >= it.markUs + POST_US }
            for (t in ready) {
                waiting.remove(t)
                make(t, "all of it is there")
            }
        }
    }

    private fun make(t: Ticket, why: String) {
        val f = format
        val list = ring.toList()
        var first = -1
        for ((i, x) in list.withIndex()) {
            if (x.key && (first < 0 || x.ptsUs <= t.markUs - PRE_US)) first = i
        }
        val clip = if (first < 0) emptyList() else list.subList(first, list.size).filter { it.ptsUs <= t.markUs + POST_US }
        if (f == null || clip.size < 5) {
            FLog.w(TAG, "Motion clip: only ${clip.size} frame(s) to make it from ($why): the photo is saved alone")
            t.finish(null, 0)
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        val tmp = File(cacheDir, "motion-${System.nanoTime()}.mp4")
        var out: ByteArray? = null
        try {
            val mux = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                mux.setOrientationHint(t.rotation)
                val track = mux.addTrack(f)
                mux.start()
                val info = MediaCodec.BufferInfo()
                val base = clip.first().ptsUs
                for (x in clip) {
                    info.set(0, x.data.size, x.ptsUs - base, if (x.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    mux.writeSampleData(track, ByteBuffer.wrap(x.data), info)
                }
                mux.stop()
            } finally {
                mux.release()
            }
            out = tmp.readBytes()
        } catch (e: Exception) {
            FLog.w(TAG, "Motion clip: could not be written: $e")
        } finally {
            tmp.delete()
        }
        val span = clip.last().ptsUs - clip.first().ptsUs
        val at = (t.markUs - clip.first().ptsUs).coerceIn(0, span)
        if (out != null) {
            FLog.i(
                TAG,
                "Motion clip: ${clip.size} frames over ${span / 1000} ms, the photo ${at / 1000} ms in, ${out.size / 1024} kB, made in " +
                    "${SystemClock.elapsedRealtime() - t0} ms ($why; $fed frames taken in, $dropped left out)",
            )
        }
        t.finish(out, at)
    }

    /** Photos still waiting get what there is. */
    fun close() {
        if (closed) return
        closed = true
        mh.post {
            for (t in waiting.toList()) make(t, "the camera is closing")
            waiting.clear()
            val c = codec
            codec = null
            runCatching { c?.stop() }
            runCatching { c?.release() }
            ring.clear()
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "motion"
        private const val MIME = "video/avc"
        const val PRE_US = 1_500_000L
        const val POST_US = 1_500_000L

        /** The largest size the small stream may have for it: no wider than 1440, no taller than 1080. */
        fun fits(s: Size) = s.width <= 1440 && s.height <= 1080 && s.width % 2 == 0 && s.height % 2 == 0 && s.width >= 480
    }
}
