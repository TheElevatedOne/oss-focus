package red.elevated.ossfocus.camera

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Size
import red.elevated.ossfocus.log.FLog

/** The phone's hardware video encoders, read once from the codec list. */
object DeviceEncoders : Encoders {
    private class Enc(val name: String, val caps: MediaCodecInfo.CodecCapabilities)

    private val avc = ArrayList<Enc>()
    private val hevc = ArrayList<Enc>()
    private val dolby = ArrayList<Enc>()

    init {
        runCatching {
            for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!info.isEncoder) continue
                // Software encoders cannot keep up with a camera stream at these sizes.
                if (Build.VERSION.SDK_INT >= 29 && !info.isHardwareAccelerated) continue
                if (Build.VERSION.SDK_INT < 29 && (info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android."))) continue
                for (type in info.supportedTypes) {
                    val list = when (type.lowercase()) {
                        MediaFormat.MIMETYPE_VIDEO_AVC -> avc
                        MediaFormat.MIMETYPE_VIDEO_HEVC -> hevc
                        MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> dolby
                        else -> continue
                    }
                    runCatching { list += Enc(info.name, info.getCapabilitiesForType(type)) }
                }
            }
        }.onFailure { FLog.w("encoders", "The codec list cannot be read: $it") }
        FLog.i("encoders", "Hardware encoders: H.264 ${avc.map { it.name }}, HEVC ${hevc.map { it.name }}, Dolby Vision ${dolby.map { it.name }}")
    }

    private fun can(e: Enc, size: Size, fps: Int): Boolean = runCatching {
        val v = e.caps.videoCapabilities ?: return false
        // Encoders describe themselves in landscape; a size they cannot place either way is out.
        v.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) ||
            (v.isSizeSupported(size.width, size.height) && v.getSupportedFrameRatesFor(size.width, size.height).upper >= fps - 0.5)
    }.getOrDefault(false)

    override fun hevc(size: Size, fps: Int): Boolean = hevc.any { can(it, size, fps) }

    override fun hevc10(size: Size, fps: Int): Boolean = hevc.any { e ->
        can(e, size, fps) && e.caps.profileLevels.any {
            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        }
    }

    private fun has(list: List<Enc>, profile: Int, size: Size, fps: Int) =
        list.any { e -> can(e, size, fps) && e.caps.profileLevels.any { it.profile == profile } }

    override fun hdr(format: Long, size: Size, fps: Int): Boolean = when {
        format == Hdr.HLG -> hevc10(size, fps)
        format == Hdr.HDR10 -> has(hevc, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10, size, fps)
        format == Hdr.HDR10_PLUS -> has(hevc, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus, size, fps)
        Hdr.isDolby(format) -> has(dolby, MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt, size, fps)
        else -> false
    }

    override fun maxBitrate(hevc: Boolean): Int =
        (if (hevc) this.hevc else avc).maxOfOrNull { runCatching { it.caps.videoCapabilities?.bitrateRange?.upper }.getOrNull() ?: 0 } ?: 0

    /** For the "This phone" page. */
    fun describe(): String = buildString {
        fun top(list: List<Enc>): String {
            var best = ""
            var area = 0L
            for (e in list) {
                val v = runCatching { e.caps.videoCapabilities }.getOrNull() ?: continue
                val w = v.supportedWidths.upper
                val h = runCatching { v.getSupportedHeightsFor(w).upper }.getOrDefault(v.supportedHeights.upper)
                if (w.toLong() * h > area) {
                    area = w.toLong() * h
                    best = "up to ${w}x$h, ${v.bitrateRange.upper / 1_000_000} Mbps"
                }
            }
            return best.ifEmpty { "none" }
        }
        append("H.264: ").append(top(avc)).append("\nHEVC: ").append(top(hevc))
        fun profile(p: Int) = hevc.any { e -> e.caps.profileLevels.any { it.profile == p } }
        if (profile(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)) append(", 10-bit")
        if (profile(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)) append(", HDR10")
        if (profile(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)) append(", HDR10+")
        if (dolby.isNotEmpty()) append("\nDolby Vision: ").append(top(dolby))
    }
}
