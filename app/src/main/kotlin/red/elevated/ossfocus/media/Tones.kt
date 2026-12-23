package red.elevated.ossfocus.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import red.elevated.ossfocus.log.FLog
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Shutter sounds made by the app from arithmetic: nothing is copied from another camera. */
object Tones {
    private const val RATE = 44100
    private val tracks = HashMap<String, AudioTrack>()

    /** value to name, for the settings. "system" is the phone's own camera sound. */
    val kinds = listOf("system" to "The phone's own", "soft" to "Soft tick", "click" to "Mechanical click", "tone" to "Two short tones")

    /** The sound as samples; the same every time. */
    fun samples(kind: String): ShortArray {
        // Noise that is the same on every phone and every run.
        var seed = 0x2545F491
        fun noise(): Float {
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            return (seed and 0xFFFF) / 32768f - 1f
        }
        val ms = when (kind) {
            "click" -> 120
            "tone" -> 110
            else -> 40
        }
        val n = RATE * ms / 1000
        val out = ShortArray(n)
        var low = 0f
        for (i in 0 until n) {
            val t = i / RATE.toFloat()
            fun burst(at: Float, decay: Float, hz: Float, noisy: Float): Float {
                val d = t - at
                if (d < 0f) return 0f
                val env = exp(-d / decay)
                return env * ((1f - noisy) * sin(2 * PI.toFloat() * hz * d) + noisy * noise())
            }
            val v = when (kind) {
                "click" -> 0.55f * burst(0f, 0.0025f, 3200f, 0.6f) + 0.5f * burst(0.062f, 0.008f, 1400f, 0.45f)
                "tone" -> 0.32f * burst(0f, 0.014f, 1175f, 0f) + 0.32f * burst(0.055f, 0.016f, 1568f, 0f)
                else -> 0.4f * burst(0f, 0.005f, 1800f, 0.55f)
            }
            // A little of the harshness taken off.
            low += (v - low) * 0.55f
            // The first and last milliseconds fade, so that nothing clicks that is not meant to.
            val edge = minOf(1f, i / 40f, (n - 1 - i) / 200f)
            out[i] = (low * edge * 32767f).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    fun play(kind: String) {
        try {
            val track = synchronized(tracks) {
                tracks.getOrPut(kind) {
                    val s = samples(kind)
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                        )
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .setBufferSizeInBytes(s.size * 2)
                        .build().apply { write(s, 0, s.size) }
                }
            }
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            track.reloadStaticData()
            track.play()
        } catch (e: Exception) {
            FLog.w("tones", "Shutter sound '$kind' could not be played", e)
        }
    }

    fun release() = synchronized(tracks) {
        tracks.values.forEach { runCatching { it.release() } }
        tracks.clear()
    }
}
