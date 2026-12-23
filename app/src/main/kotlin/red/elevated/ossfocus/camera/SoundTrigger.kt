package red.elevated.ossfocus.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import red.elevated.ossfocus.log.FLog
import kotlin.math.abs
import kotlin.math.max

/**
 * Takes a photo on a clap or a loud word. Loudness only: nothing is recognised, kept or sent anywhere; the
 * samples are looked at for their peak and thrown away.
 */
class SoundTrigger(private val onLoud: () -> Unit) {
    @Volatile private var thread: Thread? = null

    /** Nothing counts before this time (elapsedRealtime): the camera's own shutter sound must not take the next photo. */
    @Volatile var quietUntil = 0L

    val running: Boolean get() = thread != null

    /**
     * Tells a sudden loud sound from a loud place: the level must jump to several times what the tenth of a
     * second before it was, and well above a normal voice at arm's length. Fed with the peak (0..1) of every
     * 20 ms of sound.
     */
    class Detector {
        private val before = FloatArray(5)
        private var fed = 0
        private var lastAt = -10_000L

        fun feed(peak: Float, nowMs: Long): Boolean {
            var quiet = 0f
            for (v in before) quiet = max(quiet, v)
            val warm = fed >= 25 // half a second after the start
            for (i in 0 until before.size - 1) before[i] = before[i + 1]
            before[before.size - 1] = peak
            fed++
            if (!warm || nowMs - lastAt < 1500) return false
            if (peak >= LOUD && peak >= quiet * 4f) {
                lastAt = nowMs
                return true
            }
            return false
        }

        companion object {
            const val LOUD = 0.3f
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (thread != null) return true
        val rate = 16000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            FLog.w(TAG, "No microphone format for the sound shutter")
            return false
        }
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, rate / 5 * 2))
        } catch (e: Exception) {
            FLog.w(TAG, "The microphone could not be opened for the sound shutter", e)
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            FLog.w(TAG, "The microphone did not start for the sound shutter")
            return false
        }
        val t = Thread({
            val block = ShortArray(rate / 50)
            val det = Detector()
            try {
                rec.startRecording()
                FLog.i(TAG, "Sound shutter listening")
                while (thread === Thread.currentThread()) {
                    val n = rec.read(block, 0, block.size)
                    if (n <= 0) break
                    var peak = 0
                    for (i in 0 until n) peak = max(peak, abs(block[i].toInt()))
                    val now = SystemClock.elapsedRealtime()
                    if (det.feed(peak / 32768f, now) && now >= quietUntil) {
                        FLog.i(TAG, "Loud sound (peak ${"%.2f".format(peak / 32768f)})")
                        onLoud()
                    }
                }
            } catch (e: Exception) {
                FLog.w(TAG, "Sound shutter stopped", e)
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                FLog.i(TAG, "Sound shutter no longer listening")
            }
        }, "sound-shutter")
        thread = t
        t.start()
        return true
    }

    fun stop() {
        thread = null
    }

    private companion object {
        const val TAG = "sound"
    }
}
