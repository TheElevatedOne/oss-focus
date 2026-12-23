package red.elevated.ossfocus.camera

import android.content.Context
import android.location.Location
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MicrophoneDirection
import android.media.MediaCodecInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.media.MediaSaver
import red.elevated.ossfocus.media.PendingMedia
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import java.io.File

/**
 * MediaRecorder on a persistent input surface: the camera session is configured once with that surface and
 * every recording just attaches a fresh recorder to it, so starting to record never rebuilds the session.
 */
class VideoRecorder(private val ctx: Context, private val saver: MediaSaver, private val prefs: Prefs) {
    var surface: Surface? = null
        private set
    private var recorder: MediaRecorder? = null
    private var pending: PendingMedia? = null
    private var pfd: ParcelFileDescriptor? = null
    private var externalTarget: Uri? = null
    var recording = false
        private set
    private var startedAt = 0L
    private var pausedAt = 0L

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()

    private fun configure(r: MediaRecorder, spec: VideoSpec, audio: Boolean, orientation: Int, location: Location?) {
        if (audio) {
            r.setAudioSource(
                when (prefs[P.audioSource]) {
                    "mic" -> MediaRecorder.AudioSource.MIC
                    "unprocessed" -> MediaRecorder.AudioSource.UNPROCESSED
                    else -> MediaRecorder.AudioSource.CAMCORDER
                },
            )
        }
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setVideoEncodingBitRate(spec.bitrate)
        r.setVideoFrameRate(spec.fps)
        r.setVideoSize(spec.size.width, spec.size.height)
        if (Hdr.isDolby(spec.hdr) && Build.VERSION.SDK_INT >= 33) {
            // Profile 8: a 10-bit HEVC picture with Dolby's data beside it; players without Dolby Vision show the picture alone.
            r.setVideoEncoder(MediaRecorder.VideoEncoder.DOLBY_VISION)
            r.setVideoEncodingProfileLevel(MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt, dolbyLevel(spec.size.width, spec.size.height, spec.fps))
        } else {
            r.setVideoEncoder(if (spec.hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            // The profile also tells the recorder how the file is marked: Main10 as HLG, the HDR10 ones as PQ.
            val profile = when (spec.hdr) {
                Hdr.HLG -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                Hdr.HDR10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                Hdr.HDR10_PLUS -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                else -> 0
            }
            if (profile != 0 && Build.VERSION.SDK_INT >= 33) r.setVideoEncodingProfileLevel(profile, hevcLevel(spec.size.width, spec.size.height, spec.fps))
        }
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(192_000)
            r.setAudioSamplingRate(48_000)
            r.setAudioChannels(2)
        }
        spec.captureFps?.let { r.setCaptureRate(it) }
        r.setOrientationHint(orientation)
        location?.let { r.setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
    }

    /** The lowest Dolby Vision level that holds this picture size and rate. */
    private fun dolbyLevel(w: Int, h: Int, fps: Int): Int {
        val px = w.toLong() * h
        return when {
            px <= 1280L * 720 -> when {
                fps <= 24 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelHd24
                fps <= 30 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelHd30
                else -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelFhd60
            }
            px <= 1920L * 1088 -> when {
                fps <= 24 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelFhd24
                fps <= 30 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelFhd30
                fps <= 60 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelFhd60
                else -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd30
            }
            px <= 4096L * 2304 -> when {
                fps <= 24 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd24
                fps <= 30 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd30
                fps <= 48 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd48
                fps <= 60 -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd60
                else -> MediaCodecInfo.CodecProfileLevel.DolbyVisionLevelUhd120
            }
            else -> if (fps <= 30) MediaCodecInfo.CodecProfileLevel.DolbyVisionLevel8k30 else MediaCodecInfo.CodecProfileLevel.DolbyVisionLevel8k60
        }
    }

    /** The lowest HEVC main tier level that holds this picture size and rate (H.265 table A.8). */
    private fun hevcLevel(w: Int, h: Int, fps: Int): Int {
        val luma = w.toLong() * h
        val rate = luma * fps
        return when {
            luma <= 2_228_224 && rate <= 66_846_720 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
            luma <= 2_228_224 && rate <= 133_693_440 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
            luma <= 8_912_896 && rate <= 267_386_880 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
            luma <= 8_912_896 && rate <= 534_773_760 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            luma <= 8_912_896 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52
            rate <= 1_069_547_520 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6
            rate <= 2_139_095_040 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel61
            else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel62
        }
    }

    /** Creates the persistent surface and sizes it by preparing a throw-away recorder once. */
    fun prepareSurface(spec: VideoSpec): Surface {
        releaseSurface()
        val t0 = SystemClock.elapsedRealtime()
        val s = MediaCodec.createPersistentInputSurface()
        val tmp = File(ctx.cacheDir, "warmup.mp4")
        val r = newRecorder()
        try {
            configure(r, spec, audio = false, orientation = 0, location = null)
            r.setOutputFile(tmp.absolutePath)
            r.setInputSurface(s)
            r.prepare()
            FLog.d(TAG, "Encoder surface for ${spec.describe()} ready in ${SystemClock.elapsedRealtime() - t0} ms")
        } catch (e: Throwable) {
            // The session plan that asked for it fails with this; the reason is worth its own line.
            FLog.w(TAG, "The encoder refuses ${spec.describe()} after ${SystemClock.elapsedRealtime() - t0} ms: $e")
            runCatching { s.release() }
            throw e
        } finally {
            runCatching { r.release() }
            tmp.delete()
        }
        surface = s
        return s
    }

    /** [target] is set when another app asked for a video (ACTION_VIDEO_CAPTURE with EXTRA_OUTPUT). */
    fun start(spec: VideoSpec, audio: Boolean, orientation: Int, location: Location?, target: Uri?): Boolean {
        val s = surface
        if (s == null) {
            FLog.w(TAG, "Recorder start without an encoder surface")
            return false
        }
        val t0 = SystemClock.elapsedRealtime()
        val r = newRecorder()
        r.setOnInfoListener { _, what, extra -> FLog.i(TAG, "MediaRecorder info $what (${infoName(what)}) extra $extra") }
        r.setOnErrorListener { _, what, extra -> FLog.e(TAG, "MediaRecorder error $what (${if (what == 100) "media server died" else "unknown"}) extra $extra") }
        try {
            configure(r, spec, audio, orientation, location)
            val fd: ParcelFileDescriptor?
            if (target != null) {
                externalTarget = target
                fd = ctx.contentResolver.openFileDescriptor(target, "rw")
            } else {
                val p = saver.create(saver.name("VID") + ".mp4", "video/mp4", true) ?: throw IllegalStateException("No media entry")
                pending = p
                fd = saver.descriptor(p)
            }
            fd ?: throw IllegalStateException("No file descriptor")
            pfd = fd
            r.setOutputFile(fd.fileDescriptor)
            r.setInputSurface(s)
            val tPrepare = SystemClock.elapsedRealtime()
            r.prepare()
            if (audio) microphone(r)
            val tStart = SystemClock.elapsedRealtime()
            r.start()
            recorder = r
            recording = true
            startedAt = SystemClock.elapsedRealtime()
            pausedAt = 0L
            FLog.i(
                TAG,
                "Recording ${spec.describe()} audio=$audio (source ${if (audio) prefs[P.audioSource] else "-"}) rot=$orientation into " +
                    "${target ?: pending?.name}: set up ${tPrepare - t0} ms, prepare ${tStart - tPrepare} ms, start ${startedAt - tStart} ms",
            )
            return true
        } catch (e: Throwable) {
            FLog.e(TAG, "Recorder start failed after ${SystemClock.elapsedRealtime() - t0} ms for ${spec.describe()} audio=$audio", e)
            runCatching { r.release() }
            cleanup(false)
            return false
        }
    }

    /** Which microphone records and which way it listens, where the phone lets an app say. */
    private fun microphone(r: MediaRecorder) {
        val want = prefs[P.micDevice]
        if (want != "auto" && Build.VERSION.SDK_INT >= 28) {
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val all = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                val outside = listOf(
                    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                )
                val pick = if (want == "phone") all.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC } else outside.firstNotNullOfOrNull { t -> all.firstOrNull { it.type == t } }
                val ok = pick != null && r.setPreferredDevice(pick)
                FLog.i(TAG, "Microphone '$want': ${pick?.let { "${it.productName} (type ${it.type})" } ?: "none such connected"}, taken=$ok; inputs ${all.map { it.type }}")
            }.onFailure { FLog.w(TAG, "The microphone could not be chosen: $it") }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val dir = when (prefs[P.micDirection]) {
                "scene" -> MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER
                "user" -> MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER
                else -> MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED
            }
            if (dir != MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED) {
                val ok = runCatching { r.setPreferredMicrophoneDirection(dir) }.getOrDefault(false)
                FLog.i(TAG, "Microphone direction '${prefs[P.micDirection]}': taken=$ok")
            }
        }
    }

    private var zoomSaid: Boolean? = null

    /** Narrows or widens what the microphones hear, -1..1; phones without such microphones take no notice. */
    fun audioZoom(f: Float) {
        if (Build.VERSION.SDK_INT < 29) return
        val r = recorder ?: return
        val ok = runCatching { r.setPreferredMicrophoneFieldDimension(f) }.getOrDefault(false)
        if (ok != zoomSaid) {
            zoomSaid = ok
            FLog.i(TAG, "Audio zoom ${"%.2f".format(f)}: ${if (ok) "taken" else "the phone has no such microphones"}")
        }
    }

    /** The loudest moment since the last call, 0..1; 0 when no sound is recorded. */
    fun level(): Float = runCatching { (recorder?.maxAmplitude ?: 0) / 32767f }.getOrDefault(0f)

    fun pause(): Boolean = runCatching { recorder?.pause() }
        .onSuccess { pausedAt = SystemClock.elapsedRealtime() }
        .onFailure { FLog.w(TAG, "Recorder pause failed", it) }.isSuccess

    fun resume(): Boolean = runCatching { recorder?.resume() }
        .onSuccess {
            if (pausedAt != 0L) FLog.d(TAG, "Recording was paused for ${SystemClock.elapsedRealtime() - pausedAt} ms")
            pausedAt = 0L
        }
        .onFailure { FLog.w(TAG, "Recorder resume failed", it) }.isSuccess

    private fun infoName(what: Int) = when (what) {
        MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED -> "max duration reached"
        MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> "max file size reached"
        MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> "max file size approaching"
        MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> "next output file started"
        else -> "unknown"
    }

    /** Returns the saved video, or null when nothing usable was recorded. */
    fun stop(): Uri? {
        val r = recorder ?: return null
        recorder = null
        recording = false
        val t0 = SystemClock.elapsedRealtime()
        val ok = try {
            r.stop()
            true
        } catch (e: RuntimeException) {
            FLog.w(TAG, "Recorder stop failed after ${t0 - startedAt} ms of recording (no frame reached the encoder, or too short)", e)
            false
        }
        runCatching { r.release() }
        val size = runCatching { pfd?.statSize ?: -1L }.getOrDefault(-1L)
        FLog.i(
            TAG,
            "Recorder stopped in ${SystemClock.elapsedRealtime() - t0} ms: ${if (ok) "ok" else "FAILED"}, ${t0 - startedAt} ms recorded, " +
                "file ${if (size >= 0) "${size / 1024} kB" else "size unknown"}",
        )
        return cleanup(ok)
    }

    private fun cleanup(ok: Boolean): Uri? {
        runCatching { pfd?.close() }
        pfd = null
        val p = pending
        pending = null
        val ext = externalTarget
        externalTarget = null
        if (ext != null) return if (ok) ext else null
        p ?: return null
        return if (ok) {
            saver.publish(p)
            p.uri
        } else {
            saver.discard(p)
            null
        }
    }

    /** Hands the encoder surface to the caller, who releases it once the camera has let go of it. */
    fun detachSurface(): Surface? {
        if (recording) stop()
        val s = surface
        surface = null
        return s
    }

    fun releaseSurface() {
        if (recording) stop()
        runCatching { surface?.release() }
        surface = null
    }

    companion object {
        private const val TAG = "video"

        /** Bitrate from frame size and rate; roughly what phone makers use for H.264, 35% less for HEVC. */
        fun bitrate(w: Int, h: Int, fps: Int, hevc: Boolean, quality: String): Int {
            val pixels = w.toLong() * h
            var base = when {
                pixels >= 7680L * 4320 -> 160_000_000L
                pixels >= 3840L * 2160 -> 55_000_000L
                pixels >= 2560L * 1440 -> 30_000_000L
                pixels >= 1920L * 1080 -> 20_000_000L
                pixels >= 1280L * 720 -> 12_000_000L
                else -> 5_000_000L
            }
            if (fps > 30) base = base * (30 + (fps - 30) / 2) / 30
            if (hevc) base = base * 65 / 100
            base = when (quality) {
                "low" -> base * 6 / 10
                "high" -> base * 15 / 10
                "max" -> base * 2
                else -> base
            }
            return base.coerceIn(1_000_000L, 300_000_000L).toInt()
        }
    }
}
