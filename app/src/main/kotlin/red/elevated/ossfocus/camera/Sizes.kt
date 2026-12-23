package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.util.Range
import android.util.Size
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.profile.Win
import red.elevated.ossfocus.settings.P
import kotlin.math.abs

/**
 * Stream size choices and the ordered list of session layouts to try for a mode.
 *
 * "Automatic" means the most the phone gives: the largest photo (the full sensor included), the largest video,
 * its highest frame rate, HEVC and 10-bit HDR where the phone has them. The user's limits (Settings, Limits)
 * cap what automatic may pick; every plan list still ends in layouts any camera has to support.
 */
internal object Sizes {
    /** [hidden]: a size from the device profile that the camera does not list (maker-only full sensor modes). */
    class Still(val size: Size, val maxRes: Boolean, val hidden: Boolean = false)

    /** Phones with a 48/50/64/108 MP sensor use it binned below this; "processing first" stays under it. */
    private const val STANDARD_MAX_AREA = 16_700_000L
    private const val STACK_MAX_AREA = 13_500_000L

    const val FRAMED = "video-framed"

    /** ImageFormat.JPEG_R (Ultra HDR), Android 14+. */
    const val JPEG_R = 0x1005

    /** Plan label: the app's own super resolution. */
    const val SUPER = "super"

    /** Frame rates a video can be asked for, lowest first. */
    val RATES = listOf(24, 25, 30, 48, 50, 60, 90, 120)

    fun ratioOf(pref: String): Float = when (pref) {
        "16:9" -> 16f / 9f
        "1:1" -> 1f
        else -> 4f / 3f
    }

    private val USUAL = listOf("4:3", "16:9", "1:1")

    /** The usual name of a shape, null for one that has none. */
    private fun shapeName(r: Float): String? = USUAL.firstOrNull { abs(r - ratioOf(it)) / ratioOf(it) < 0.02f }

    private fun List<Size>.withRatio(r: Float) = filter { abs(it.ratio() - r) / r < 0.02f }

    private fun List<Size>.closestRatio(r: Float): List<Size> {
        if (isEmpty()) return this
        val best = minOf { abs(it.ratio() - r) }
        return filter { abs(it.ratio() - r) <= best + 0.01f }
    }

    fun parse(s: String): Size? = runCatching {
        val (w, h) = s.removeSuffix("@max").split('x')
        Size(w.trim().toInt(), h.trim().toInt())
    }.getOrNull()

    /**
     * The sizes the mode chooses from: the full sensor read-out included where the mode takes it, only the
     * binned ones where it does not. The user's megapixel limit is not applied here, so that it cannot
     * change which shape counts as the sensor's own.
     */
    private fun family(ctx: PlanCtx, c: CamCaps, format: Int, mode: Mode): List<Size> {
        val normal = c.sizes(format)
        val all = normal + maxResOf(ctx, c, format).filter { it !in normal }
        return if (binned(ctx, mode)) all.filter { it.area() <= STANDARD_MAX_AREA }.ifEmpty { normal.sortedBy { it.area() }.take(1) } else all
    }

    /** The shape of the largest picture the mode may take: the sensor's own. */
    private fun nativeRatio(ctx: PlanCtx, c: CamCaps, mode: Mode): Float =
        family(ctx, c, ImageFormat.JPEG, mode).maxByOrNull { it.area() }?.ratio() ?: (4f / 3f)

    /** The shapes to offer: the sensor's own first ("full") when it is none of the usual ones. */
    fun aspects(ctx: PlanCtx, c: CamCaps, mode: Mode = ctx.mode): List<String> {
        val sizes = family(ctx, c, ImageFormat.JPEG, mode)
        val usual = USUAL.filter { sizes.withRatio(ratioOf(it)).isNotEmpty() }
        val own = sizes.isNotEmpty() && shapeName(nativeRatio(ctx, c, mode)) == null
        return ((if (own) listOf("full") else emptyList()) + usual).ifEmpty { listOf("4:3") }
    }

    /**
     * The shape photos are taken in. Until one is picked it is the sensor's own ("full"), which on most
     * phones is 4:3; a pick the camera has no sizes for counts as not picked.
     */
    fun photoRatio(ctx: PlanCtx, c: CamCaps, mode: Mode = ctx.mode): Float {
        val a = ctx.prefs[P.aspect]
        return if (a in USUAL && a in aspects(ctx, c, mode)) ratioOf(a) else nativeRatio(ctx, c, mode)
    }

    /** What the aspect choice shows as picked. */
    fun aspectShown(ctx: PlanCtx, c: CamCaps, mode: Mode = ctx.mode): String {
        val list = aspects(ctx, c, mode)
        val a = ctx.prefs[P.aspect]
        return if (a in list) a else shapeName(nativeRatio(ctx, c, mode))?.takeIf { it in list } ?: list.first()
    }

    /** "3:2" and the like for the sensor's own shape where it is none of the usual ones. */
    fun fullName(ctx: PlanCtx, c: CamCaps, mode: Mode = ctx.mode): String {
        val r = nativeRatio(ctx, c, mode)
        for ((w, h) in listOf(3 to 2, 5 to 4, 2 to 1, 18 to 9, 19 to 9, 20 to 9, 21 to 9, 5 to 3)) if (abs(r - w.toFloat() / h) / r < 0.02f) return "$w:$h"
        return "Full"
    }

    /** All still sizes for the settings picker: value, label. */
    fun stillOptions(c: CamCaps): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        out += "auto" to "Automatic (the largest)"
        fun label(s: Size) = "%.1f MP  %dx%d".format(s.area() / 1e6f, s.width, s.height)
        for (s in c.sizes(ImageFormat.JPEG)) out += "${s.width}x${s.height}" to label(s)
        val normal = c.sizes(ImageFormat.JPEG).toSet()
        for (s in c.maxResSizes(ImageFormat.JPEG)) if (s !in normal) out += "${s.width}x${s.height}@max" to label(s) + "  (full sensor)"
        return out
    }

    /** The vendor extensions that may be used: none when the user or the profile switched them off. */
    fun extensionsOf(ctx: PlanCtx, c: CamCaps): Set<Int> =
        if (ctx.sdk < 31 || !ctx.prefs[P.vendorProcessing] || ctx.profile?.isDisabled("extensions") == true) emptySet() else c.extensions()

    /** The app's own exposure bracket. */
    fun hdrPossible(ctx: PlanCtx, c: CamCaps) = ctx.nativeProc && c.manualSensor && !c.isLegacy &&
        c.sizes(ImageFormat.YUV_420_888).isNotEmpty() && ctx.profile?.isDisabled("hdr") != true

    /** The camera has an HDR scene mode of its own. */
    fun sceneHdr(ctx: PlanCtx, c: CamCaps) =
        !ctx.safe && c.sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) && ctx.profile?.isDisabled("scenehdr") != true

    /** Modes that save the camera's own file; the others work on the picture and keep to the binned size. */
    private fun fullSensorMode(mode: Mode) =
        mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.HIRES || mode == Mode.STREET || mode == Mode.MOON

    /** The mode keeps to the binned sizes: it works on the picture, or pixels do not come first. */
    private fun binned(ctx: PlanCtx, mode: Mode): Boolean = ctx.safe || ctx.prefs[P.photoPriority] == "processing" || !fullSensorMode(mode)

    /** The largest area a photo may have in this mode: the user's limit, and the binned size where pixels do not come first. */
    private fun photoCap(ctx: PlanCtx, mode: Mode): Long {
        val mp = ctx.prefs[P.limitPhotoMp]
        // "12 MP" lets a 12.6 MP sensor through.
        val user = if (mp > 0) mp * 1_060_000L else Long.MAX_VALUE
        return minOf(user, if (binned(ctx, mode)) STANDARD_MAX_AREA else Long.MAX_VALUE)
    }

    private fun maxResOf(ctx: PlanCtx, c: CamCaps, format: Int): List<Size> =
        if (ctx.sdk < 31 || ctx.safe || ctx.profile?.isDisabled("maxres") == true) emptyList() else c.maxResSizes(format)

    /** Every size of the wanted shape that the mode may use, largest first. */
    private fun shaped(ctx: PlanCtx, c: CamCaps, format: Int, mode: Mode): List<Size> {
        val all = family(ctx, c, format, mode)
        val r = photoRatio(ctx, c, mode)
        val list = all.withRatio(r).ifEmpty { all.closestRatio(r) }.sortedByDescending { it.area() }
        val cap = photoCap(ctx, mode)
        return list.filter { it.area() <= cap }.ifEmpty { list.takeLast(1) }
    }

    /** The photo sizes worth offering next to "the largest": clear steps of the current shape, largest first. */
    fun stillChoices(ctx: PlanCtx, c: CamCaps, mode: Mode = ctx.mode): List<Size> {
        val out = ArrayList<Size>()
        stillWin(ctx, c, mode, any = true)?.let { out += it.size }
        for (s in shaped(ctx, c, ImageFormat.JPEG, mode)) {
            if (out.isEmpty() || s.area() <= out.last().area() * 7 / 10) out += s
            if (out.size == 4) break
        }
        return out
    }

    /**
     * A photo size above everything the camera lists, proven by the feature hunt: used for "the largest" and
     * when it was picked by hand ([any]: whatever is picked now), in the modes that go for pixels.
     */
    fun stillWin(ctx: PlanCtx, c: CamCaps, mode: Mode = ctx.mode, any: Boolean = false): Win? {
        if (binned(ctx, mode)) return null
        val r = photoRatio(ctx, c, mode)
        val cap = photoCap(ctx, mode)
        val top = maxOf(c.sizes(ImageFormat.JPEG).firstOrNull()?.area() ?: 0L, maxResOf(ctx, c, ImageFormat.JPEG).firstOrNull()?.area() ?: 0L)
        val chosen = ctx.prefs[P.photoSize(c.id)]
        return c.wins.filter { it.still && it.size.area() > top && it.size.area() <= cap && abs(it.size.ratio() - r) / r < 0.02f }
            .sortedByDescending { it.size.area() }
            .firstOrNull { any || chosen == "auto" || parse(chosen) == it.size }
    }

    /**
     * The frame size the app's own super resolution starts from (the photo is twice that per side), or null
     * when the camera gives a size that large anyway, or cannot feed the merge.
     */
    fun superFor(ctx: PlanCtx, c: CamCaps): Size? {
        if (!ctx.nativeProc || ctx.safe || c.isLegacy) return null
        val jpeg = c.sizes(ImageFormat.JPEG).firstOrNull() ?: return null
        val real = maxOf(jpeg.area(), maxResOf(ctx, c, ImageFormat.JPEG).firstOrNull()?.area() ?: 0L, c.wins.filter { it.still }.maxOfOrNull { it.size.area() } ?: 0L)
        val yuv = c.sizes(ImageFormat.YUV_420_888).filter { it.width % 2 == 0 && it.height % 2 == 0 && it.width >= 1024 && it.height >= 720 && it.area() <= STACK_MAX_AREA }
        val input = yuv.withRatio(jpeg.ratio()).ifEmpty { yuv.closestRatio(jpeg.ratio()) }.firstOrNull() ?: return null
        return if (input.area() * 4 > real * 14 / 10) input else null
    }

    /** Hi-Res goes the app's own way here: no size the camera or a maker's recipe gives is larger. */
    fun superActive(ctx: PlanCtx, c: CamCaps, mode: Mode): Boolean = mode == Mode.HIRES && stillWin(ctx, c, mode) == null && superFor(ctx, c) != null

    /** The photo of [superFor] is the sensor's real pixel count (known from the profile), not more. */
    fun superIsSensor(ctx: PlanCtx, c: CamCaps, input: Size): Boolean {
        val s = ctx.profile?.sensor?.get(c.id)?.let { parse(it) } ?: return false
        return s.area() >= input.area() * 4 * 95 / 100
    }

    fun still(ctx: PlanCtx, c: CamCaps, format: Int, hiRes: Boolean, mode: Mode = ctx.mode): Still? {
        val normal = c.sizes(format)
        val maxRes = maxResOf(ctx, c, format)
        if (normal.isEmpty() && maxRes.isEmpty()) return null
        if (hiRes) {
            ctx.profile?.highRes?.get(c.id)?.let { forced ->
                parse(forced)?.let { s ->
                    if (s in normal) return Still(s, false)
                    if (s in maxRes) return Still(s, true)
                    return Still(s, false, hidden = true)
                }
            }
            val n = normal.firstOrNull()
            val m = maxRes.firstOrNull()
            return when {
                m != null && (n == null || m.area() > n.area()) -> Still(m, true)
                n != null -> Still(n, false)
                else -> null
            }
        }
        val list = shaped(ctx, c, format, mode)
        if (list.isEmpty()) return null
        var pick = list.first()
        val chosen = ctx.prefs[P.photoSize(c.id)]
        if (chosen != "auto") {
            parse(chosen)?.let { s ->
                val known = s in normal || s in maxRes
                val own = nativeRatio(ctx, c, mode)
                val usual = shapeName(s.ratio()) != null || abs(s.ratio() - own) / own < 0.02f
                pick = when {
                    // The size as it was picked: it has the wanted shape, or a shape of its own.
                    s in list -> s
                    known && !usual && s.area() <= photoCap(ctx, mode) -> s
                    // Another shape is wanted now: the size stands for "about this many pixels".
                    known -> list.firstOrNull { it.area() <= s.area() * 106 / 100 } ?: list.last()
                    else -> pick
                }
            }
        }
        return Still(pick, pick !in normal)
    }

    fun preview(c: CamCaps, ratio: Float, candidates: List<Size> = c.previewSizes()): Size {
        val ok = candidates.filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty { candidates }
        if (ok.isEmpty()) return Size(640, 480)
        return ok.withRatio(ratio).firstOrNull() ?: ok.closestRatio(ratio).first()
    }

    /** Horizon lock or auto framing is wanted: Video goes through the app's own drawing. */
    fun framedOn(ctx: PlanCtx, mode: Mode): Boolean = mode == Mode.VIDEO && !ctx.safe && (ctx.prefs[P.horizonLock] != "off" || ctx.prefs[P.autoFrame])

    /** How far the horizon lock holds, in degrees to either side; 0 = off. */
    fun lockRange(prefs: red.elevated.ossfocus.settings.PrefSource): Float = when (prefs[P.horizonLock]) {
        "15" -> 15f
        "45" -> 45f
        "360" -> 180f
        else -> 0f
    }

    /**
     * What is recorded from a camera stream of [input] when a cut of it is taken: half the size each way from 2.5K
     * up (the cut of a levelled picture is about half the stream), 720p from 1080p, and the stream's own size below.
     */
    fun framedOut(input: Size): Size = when {
        input.width >= 2560 -> Size(input.width / 4 * 2, input.height / 4 * 2)
        input.width >= 1920 -> Size(input.width * 2 / 3 / 2 * 2, input.height * 2 / 3 / 2 * 2)
        else -> input
    }

    /** Motion photos: only in Photo, with the app's own code there, and not in compatibility mode. */
    fun motionOn(ctx: PlanCtx, mode: Mode): Boolean = mode == Mode.PHOTO && !ctx.safe && ctx.nativeProc && ctx.prefs[P.motionPhoto] && !ctx.lossless

    /** A photo as plain pixels, which the app saves as PNG. */
    const val LOSSLESS = "lossless"

    /** The largest picture that is kept as PNG: its pixels lie in memory uncompressed on the way, four bytes each. */
    const val PNG_MAX_AREA = 26_000_000L

    /** PNG is the photo format. */
    fun png(prefs: red.elevated.ossfocus.settings.PrefSource): Boolean = prefs[P.photoFormat] == "png"

    /** The small stream as large as a clip may be: the photo's shape, at most 1440 wide and 1080 tall. */
    private fun motionSize(c: CamCaps, ratio: Float): Size? {
        val yuv = c.sizes(ImageFormat.YUV_420_888)
        val list = yuv.withRatio(ratio).ifEmpty { yuv.closestRatio(ratio) }
        return list.filter { MotionRing.fits(it) }.maxByOrNull { it.area() }
    }

    private fun analysis(c: CamCaps, ratio: Float): Size? {
        val yuv = c.sizes(ImageFormat.YUV_420_888)
        val list = yuv.withRatio(ratio).ifEmpty { yuv.closestRatio(ratio) }
        return list.filter { it.width in 480..800 }.minByOrNull { it.area() } ?: list.filter { it.width <= 1280 }.minByOrNull { it.area() }
    }

    fun videoSizes(c: CamCaps): List<Size> = c.recorderSizes()

    fun is43(s: Size) = s.width * 3 == s.height * 4

    private fun is169(s: Size) = s.width * 9 == s.height * 16

    /** The usual 16:9 sizes, smallest first. */
    fun video169(c: CamCaps): List<Size> =
        videoSizes(c).filter { is169(it) && it.height in setOf(720, 1080, 2160, 4320) }.distinct().sortedBy { it.area() }

    /** The sensor's own 4:3 shape ("open gate"): about 1080p, 1440p, 3K and the largest the camera records. */
    fun video43(c: CamCaps): List<Size> {
        val all = videoSizes(c).filter { is43(it) }.distinct().sortedBy { it.area() }
        if (all.isEmpty()) return all
        val pick = all.filter { it.width in setOf(1440, 1920, 2880) }.toMutableList()
        val top = all.last()
        if (top !in pick) pick += top
        return pick
    }

    fun videoOptions(c: CamCaps): List<Pair<String, String>> {
        val out = arrayListOf("auto" to "Automatic (the largest)")
        for (s in videoSizes(c)) {
            val name = when {
                s.width == 7680 -> "8K"
                s.width == 3840 && s.height == 2160 -> "4K"
                s.width == 2560 && s.height == 1440 -> "1440p"
                s.width == 1920 && s.height == 1080 -> "1080p"
                s.width == 1280 && s.height == 720 -> "720p"
                is43(s) && s.width >= 3840 -> "4K 4:3"
                is43(s) -> "4:3"
                else -> ""
            }
            out += "${s.width}x${s.height}" to (if (name.isEmpty()) "" else "$name  ") + "${s.width}x${s.height}"
        }
        return out
    }

    /**
     * The size a video is recorded at. Automatic takes the largest picture of the chosen shape (16:9, or the
     * sensor's 4:3) under the user's cap; with "frame rate first" the largest one that reaches the top rate.
     */
    fun video(ctx: PlanCtx, c: CamCaps): Size? {
        val all = videoSizes(c)
        if (all.isEmpty()) return null
        val cap = if (ctx.safe) 0 else ctx.prefs[P.limitVideoWidth]
        parse(ctx.prefs[P.videoSize(c.id)])?.let { if (it in all && (cap <= 0 || it.width <= cap)) return it }
        if (ctx.safe) {
            return all.firstOrNull { it.width == 1920 && it.height == 1080 } ?: all.firstOrNull { it.width <= 1920 && it.height <= 1080 } ?: all.last()
        }
        val wide = ctx.prefs[P.videoAspect] != "4:3"
        // The usual sizes (8K, 4K, 1080p, 720p; the sensor's own 4:3 steps): an odd one in between is only picked by hand.
        val shaped = (if (wide) video169(c) else video43(c)).sortedByDescending { it.area() }
            .ifEmpty { all.filter { is169(it) || is43(it) } }.ifEmpty { all }
        val allowed = shaped.filter { cap <= 0 || it.width <= cap }.ifEmpty { listOf(shaped.minBy { it.area() }) }
        if (ctx.prefs[P.videoPriority] == "rate") {
            val top = allowed.maxOf { topRate(ctx, c, it) }
            return allowed.first { topRate(ctx, c, it) == top }
        }
        return allowed.first()
    }

    /** The highest frame rate a video of this size runs at, under the user's cap. */
    fun topRate(ctx: PlanCtx, c: CamCaps, size: Size): Int {
        val cap = ctx.prefs[P.limitFps]
        // A rate the camera does not list itself (found by the feature hunt, or by a trial) is taken by itself up
        // to 60: beyond that the phone gives up its stabilisation and the files grow fast, which is for a hand to choose.
        return RATES.lastOrNull {
            (cap <= 0 || it <= cap) && (listedFps(c, size, it) || (it <= 60 && (rateWin(c, size, it) != null || ctx.rateTrial(c, size, it) > 0)))
        } ?: 30
    }

    /** The frame rate for a video of this size: the user's when the size can do it, else the highest below it. */
    fun videoRate(ctx: PlanCtx, c: CamCaps, size: Size): Int {
        val want = ctx.prefs[P.videoFps]
        if (want <= 0) return if (ctx.safe) 30 else topRate(ctx, c, size)
        if (fpsOk(c, size, want) || ctx.rateTrial(c, size, want) > 0 || onTrial(ctx, c, size, want)) return want
        val fps = RATES.lastOrNull { it <= want && (fpsOk(c, size, it) || ctx.rateTrial(c, size, it) > 0) } ?: 30
        FLog.i("sizes", "$size cannot do $want fps on camera ${c.id}, using $fps")
        return fps
    }

    /** Frame rates to offer for this size: what the camera lists, what was found, and what is worth a try. */
    fun videoRates(ctx: PlanCtx, c: CamCaps, size: Size): List<Int> =
        RATES.filter { fpsOk(c, size, it) || ctx.rateTrial(c, size, it) > 0 || onTrial(ctx, c, size, it) }

    /** Those of [videoRates] that nobody has seen arrive on this phone yet. */
    fun videoTrials(ctx: PlanCtx, c: CamCaps, size: Size): List<Int> = RATES.filter { onTrial(ctx, c, size, it) }

    /** The rates many cameras deliver without listing them (their maker's own app records at them). */
    val TRY_RATES = listOf(60, 120)

    /**
     * A rate worth trying by hand: not listed, not found, not failed before, and the phone can encode it. 120 only
     * up to 4K. The session is watched then (CameraController.checkWonRate): what does not arrive is left and remembered.
     */
    fun onTrial(ctx: PlanCtx, c: CamCaps, size: Size, fps: Int): Boolean =
        fps in TRY_RATES && !ctx.safe && !fpsOk(c, size, fps) && ctx.rateTrial(c, size, fps) == 0 &&
            (fps <= 60 || size.area() <= 3840L * 2160) && (ctx.encoders.hevc(size, fps) || (fps <= 60 && size.area() <= 1920L * 1080))

    /**
     * The exposure's frame rate range for [fps]. [fixed]: no room below it. [unlisted]: the rate may be one the
     * camera does not list (found by the feature hunt, or on trial): then it is asked for exactly, as the hunt
     * does. Picking the nearest listed range instead would quietly make 120 fps into 60.
     */
    fun aeRange(ranges: List<Range<Int>>, fps: Int, fixed: Boolean, unlisted: Boolean): Range<Int>? {
        if (ranges.isEmpty()) return null
        val scale = if (ranges.any { it.upper > 1000 }) 1000 else 1 // some legacy HALs report fps * 1000
        val want = fps * scale
        val exact = ranges.filter { it.upper == want }
        if (exact.isNotEmpty()) return if (fixed) exact.maxBy { it.lower } else exact.minBy { it.lower }
        if (unlisted && fps > 30) return Range(want, want)
        return ranges.filter { it.upper <= want }.maxByOrNull { it.upper * 1000 + it.lower }
    }

    fun rateKey(c: CamCaps, size: Size, fps: Int): String = "rate:${c.id}:${size.width}x${size.height}@$fps"

    private fun hevc(ctx: PlanCtx, size: Size, fps: Int): Boolean = when (ctx.prefs[P.videoCodec]) {
        "hevc" -> true
        "h264" -> false
        else -> !ctx.safe && ctx.encoders.hevc(size, fps)
    }

    private fun bitrate(ctx: PlanCtx, size: Size, fps: Int, hevc: Boolean): Int {
        val want = VideoRecorder.bitrate(size.width, size.height, fps, hevc, ctx.prefs[P.videoBitrate])
        val top = ctx.encoders.maxBitrate(hevc)
        return if (top > 0) minOf(want, top) else want
    }

    /** Best constrained high speed mode: 1080p if there is one, then 720p; the highest rate it offers. */
    fun highSpeed(c: CamCaps): Pair<Size, Int>? {
        val sizes = c.highSpeedSizes()
        if (sizes.isEmpty()) return null
        val s = sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: sizes.firstOrNull { it.width == 1280 && it.height == 720 } ?: sizes.maxBy { it.area() }
        val fps = c.highSpeedRanges(s).maxOfOrNull { it.upper } ?: return null
        return s to fps
    }

    /** Fixed rate while recording; a variable one for the idle viewfinder when the camera offers it. */
    fun highSpeedRange(c: CamCaps, size: Size, fps: Int, fixed: Boolean): Range<Int>? {
        val ranges = c.highSpeedRanges(size).filter { it.upper == fps }
        if (ranges.isEmpty()) return null
        return if (fixed) ranges.maxBy { it.lower } else ranges.minBy { it.lower }
    }

    /**
     * What to try for slow motion, best first: the highest rate, then 120 fps, each with a variable and then a
     * fixed viewfinder rate. Vendors differ in which of these actually deliver frames.
     */
    fun highSpeedOptions(c: CamCaps): List<Triple<Size, Int, Boolean>> {
        val best = highSpeed(c) ?: return emptyList()
        val rates = ArrayList<Pair<Size, Int>>()
        rates += best
        val sizes = c.highSpeedSizes()
        // Then every other 1080p / 720p rate, fastest first: phone makers' own apps often use 720p at 120.
        for (s in listOf(best.first, Size(1920, 1080), Size(1280, 720)).distinct()) {
            if (s !in sizes) continue
            val tops = c.highSpeedRanges(s).map { it.upper }.distinct().sortedDescending()
            for (f in tops) if (rates.none { it.first == s && it.second == f }) rates += s to f
        }
        val out = ArrayList<Triple<Size, Int, Boolean>>()
        for ((size, fps) in rates) {
            val ranges = c.highSpeedRanges(size).filter { it.upper == fps }
            if (ranges.any { it.lower < fps }) out += Triple(size, fps, false)
            if (ranges.any { it.lower == fps }) out += Triple(size, fps, true)
        }
        return out
    }

    /** The camera lists this rate, and frames of this size come that fast. */
    fun fpsOk(c: CamCaps, size: Size, fps: Int): Boolean = listedFps(c, size, fps) || rateWin(c, size, fps) != null

    /** The feature hunt got this size at this rate through a maker's way. */
    fun rateWin(c: CamCaps, size: Size, fps: Int): Win? = c.wins.firstOrNull { !it.still && it.size == size && it.fps == fps }

    /** The camera itself lists this rate for this size. */
    fun listedFps(c: CamCaps, size: Size, fps: Int): Boolean {
        if (fps != 30 && c.fpsRanges.none { it.upper == fps || it.upper == fps * 1000 }) return false
        val min = c.recorderFrameNs(size)
        return min <= 0 || min <= 1_000_000_000L / fps + 1_000_000
    }

    /**
     * The 10-bit HDR formats ([Hdr]) to be had at this size and rate: the camera lists the format and the phone has
     * the encoder for it. Dolby Vision first (its files also play as HLG), then HLG, then the two that only HDR
     * screens show right.
     */
    fun hdrFormats(ctx: PlanCtx, c: CamCaps, size: Size, fps: Int): List<Long> {
        if (ctx.sdk < 33 || ctx.safe || !c.tenBit) return emptyList()
        val wanted = listOfNotNull(Hdr.dolby(c.dynamicRanges), Hdr.HLG, Hdr.HDR10_PLUS, Hdr.HDR10)
        return wanted.filter { it in c.dynamicRanges && ctx.encoders.hdr(it, size, fps) }
    }

    /** The format a recording gets: the user's pick where it is to be had, else the first there is; null = standard range. */
    fun hdrFor(ctx: PlanCtx, c: CamCaps, size: Size, fps: Int): Long? {
        if (!ctx.prefs[P.videoHdr]) return null
        val all = hdrFormats(ctx, c, size, fps)
        val want = ctx.prefs[P.videoHdrFormat]
        return all.firstOrNull { Hdr.key(it) == want } ?: all.firstOrNull()
    }

    /** An extension that can take a photo: it lists a JPEG size and a viewfinder size. */
    private fun usableExtension(ctx: PlanCtx, c: CamCaps, e: Int) =
        e in extensionsOf(ctx, c) && c.extensionSizes(e, ImageFormat.JPEG).isNotEmpty() && c.extensionSizes(e, 0).isNotEmpty()

    private fun engineExtension(key: String) = when (key) {
        "phone" -> CameraExtensionCharacteristics.EXTENSION_AUTOMATIC
        "phone-hdr" -> CameraExtensionCharacteristics.EXTENSION_HDR
        "phone-retouch" -> CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH
        else -> -1
    }

    /** Photo: the ways of processing this camera has, as setting to name; empty when there is only the app's own. */
    fun engines(ctx: PlanCtx, c: CamCaps): List<Pair<String, String>> {
        if (ctx.safe) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for ((key, name) in listOf("phone" to "Phone: automatic", "phone-hdr" to "Phone: HDR", "phone-retouch" to "Phone: face retouch")) {
            if (usableExtension(ctx, c, engineExtension(key))) out += key to name
        }
        return if (out.isEmpty()) out else listOf("auto" to "Automatic", "app" to "App") + out
    }

    /**
     * The maker's extension Photo goes through; -1 = the app's own way. RAW needs the plain session. "Automatic"
     * takes the maker's processing where it costs nothing: the same size, every zoom step, and Ultra HDR kept.
     */
    private fun photoEngine(ctx: PlanCtx, c: CamCaps): Int {
        val prefs = ctx.prefs
        val key = prefs[P.photoEngine]
        if (key == "app" || ctx.safe || (prefs[P.raw] != "off" && c.rawCapable)) return -1
        if (key != "auto") {
            val e = engineExtension(key)
            return if (e >= 0 && usableExtension(ctx, c, e) && ctx.extensionHere(c, e)) e else -1
        }
        val e = CameraExtensionCharacteristics.EXTENSION_AUTOMATIC
        if (!usableExtension(ctx, c, e) || !ctx.extensionEverywhere(c, e) || !ctx.extensionHere(c, e)) return -1
        if (prefs[P.hdrMode] == "on" || ultraHdr(ctx, c, Mode.PHOTO)) return -1
        val own = still(ctx, c, ImageFormat.JPEG, false, Mode.PHOTO)?.size ?: return -1
        val best = c.extensionSizes(e, ImageFormat.JPEG).maxByOrNull { it.area() } ?: return -1
        return if (best.area() >= own.area() * 98 / 100) e else -1
    }

    /** The maker's extension the photos of [mode] go through now; -1 = none. */
    fun photoExtension(ctx: PlanCtx, c: CamCaps, mode: Mode): Int {
        val e = when (mode) {
            Mode.PORTRAIT -> CameraExtensionCharacteristics.EXTENSION_BOKEH
            Mode.NIGHT -> if (ctx.nightExtension(c)) CameraExtensionCharacteristics.EXTENSION_NIGHT else -1
            Mode.PHOTO -> photoEngine(ctx, c)
            else -> -1
        }
        return if (e >= 0 && e in extensionsOf(ctx, c)) e else -1
    }

    /** The modes in which the photo size is the user's to pick. */
    fun sizeChoiceMode(mode: Mode) = fullSensorMode(mode) && mode != Mode.HIRES || mode == Mode.DOCUMENT

    const val SLOWMO_VIEW = "slowmo-view"

    /** High speed recording sessions, best first: the highest rate, then 120 fps. */
    fun highSpeedPlans(ctx: PlanCtx, c: CamCaps): List<Plan> {
        val prefs = ctx.prefs
        // H.264 unless HEVC was asked for by name: every phone encodes it at these rates.
        val hevc = prefs[P.videoCodec] == "hevc"
        val choice = prefs[P.slowmoChoice].let { if (it == "auto") ctx.profile?.slowMotion ?: it else it }
        val all = highSpeedOptions(c).filter { it.third }
        // The user's pick first; the others stay as fallbacks.
        val ordered = all.filter { "${it.first.width}x${it.first.height}@${it.second}" == choice } +
            all.filterNot { "${it.first.width}x${it.first.height}@${it.second}" == choice }
        return ordered.map { (size, rate, _) ->
            // The recorder stretches time by the rate asked for, whatever arrives: 60 frames a second under the
            // name of 240 would play at 7. The file is put right afterwards by what really arrived (media/Retime).
            val playback = if (prefs[P.slowmoPlayback]) 30 else rate
            Plan(
                "slowmo-${size.height}p$rate", size, highSpeed = true, hsFixed = true,
                video = VideoSpec(
                    size, playback, captureFps = rate.toDouble(), hevc = hevc,
                    bitrate = VideoRecorder.bitrate(size.width, size.height, playback, hevc, "auto"),
                    audio = false,
                ),
            )
        }
    }

    fun plans(ctx: PlanCtx, c: CamCaps, mode: Mode): List<Plan> {
        val out = ArrayList<Plan>()
        val prefs = ctx.prefs
        when (mode) {
            Mode.VIDEO, Mode.TIMELAPSE -> {
                val size = video(ctx, c) ?: Size(1280, 720)
                val fps = if (mode == Mode.TIMELAPSE) 30 else videoRate(ctx, c, size)
                val hdr = if (mode == Mode.VIDEO) hdrFor(ctx, c, size, fps) else null
                val hevc = hevc(ctx, size, fps)
                val pv = preview(c, size.ratio())
                val snap = c.sizes(ImageFormat.JPEG).withRatio(size.ratio()).firstOrNull { it.area() <= size.area() }
                val unlisted = mode == Mode.VIDEO && !listedFps(c, size, fps)
                val win = if (unlisted) rateWin(c, size, fps) else null
                // A rate chosen by hand that nobody has seen arrive here: the session is watched.
                val trial = unlisted && win == null && onTrial(ctx, c, size, fps)
                val way = win?.recipe ?: if (unlisted && (trial || ctx.rateTrial(c, size, fps) > 0)) ctx.rateRecipe(c, size, fps) else null
                fun spec(h: Long, rate: Int = fps, s: Size = size, codec: Boolean = h != 0L || hevc) = VideoSpec(
                    s, rate,
                    captureFps = if (mode == Mode.TIMELAPSE) 30.0 / prefs[P.timelapseSpeed].coerceIn(2, 600) else null,
                    hevc = codec, bitrate = bitrate(ctx, s, rate, codec),
                    audio = mode == Mode.VIDEO, hdr = h,
                )
                if (framedOn(ctx, mode)) {
                    // One stream, as large as the camera records up to 4K, into the app's drawing; a cut of it is
                    // shown and recorded. Standard range and at most 60 a second: the drawing is 8-bit.
                    val all = videoSizes(c).filter { it.width <= 3840 && it.height <= 2160 }
                    val same = all.withRatio(size.ratio()).ifEmpty { all.closestRatio(size.ratio()) }
                    val input = same.maxByOrNull { it.area() }
                    if (input != null) {
                        val o = framedOut(input)
                        val rate = (if (listedFps(c, input, fps)) fps else 30).coerceAtMost(60)
                        val codec = hevc(ctx, o, rate)
                        out += Plan(
                            FRAMED, input,
                            video = VideoSpec(o, rate, hevc = codec, bitrate = bitrate(ctx, o, rate, codec), audio = true), framed = true,
                        )
                    }
                }
                if (hdr != null) {
                    out += Plan("video-" + Hdr.key(hdr), pv, video = spec(hdr), recipe = way, trial = trial)
                    // HLG is the format every 10-bit phone records: the way back from the rarer ones.
                    if (hdr != Hdr.HLG && Hdr.HLG in hdrFormats(ctx, c, size, fps)) out += Plan("video-hlg", pv, video = spec(Hdr.HLG), recipe = way, trial = trial)
                }
                if (snap != null) out += Plan("video+snapshot", pv, ImageFormat.JPEG, snap, video = spec(0L), recipe = way, trial = trial)
                out += Plan("video", pv, video = spec(0L), recipe = way, trial = trial)
                // The ways back when the phone does not deliver what it lists: 30 fps, then plain 1080p H.264.
                if (fps > 30) out += Plan("video-30", pv, video = spec(0L, 30))
                val safe = videoSizes(c).firstOrNull { it.width == 1920 && it.height == 1080 }
                if (safe != null && (safe != size || hevc)) {
                    out += Plan("video-1080p", preview(c, safe.ratio()), video = spec(0L, 30, safe, false))
                }
            }
            Mode.SLOWMO -> {
                val hs = highSpeedPlans(ctx, c)
                if (ctx.hsRecord) {
                    out += hs
                } else if (hs.isNotEmpty()) {
                    // Plain viewfinder; the high speed session is only built for the recording itself, with the
                    // encoder running and both outputs in every request. That is the one arrangement every
                    // certified phone has to support; an idle high speed viewfinder stalls some HALs (MT6991).
                    out += Plan(SLOWMO_VIEW, preview(c, hs.first().preview.ratio()))
                } else {
                    val size = video(ctx, c) ?: Size(1280, 720)
                    out += Plan("video", preview(c, size.ratio()), video = VideoSpec(size, 30, bitrate = VideoRecorder.bitrate(size.width, size.height, 30, false, "auto")))
                }
            }
            else -> photoPlans(ctx, c, mode, out)
        }
        return out
    }

    /** The camera can make Ultra HDR photos. */
    fun ultraHdrListed(ctx: PlanCtx, c: CamCaps): Boolean =
        ctx.sdk >= 34 && !ctx.safe && ctx.profile?.isDisabled("ultrahdr") != true && c.sizes(JPEG_R).isNotEmpty()

    /**
     * Ultra HDR instead of plain JPEG: where the mode keeps the camera's own file. A look or a watermark is
     * drawn by the app, which would drop the HDR part again, so the plain JPEG is taken for those.
     */
    private fun ultraHdr(ctx: PlanCtx, c: CamCaps, mode: Mode): Boolean = ultraHdrListed(ctx, c) && ctx.prefs[P.ultraHdr] &&
        ctx.prefs[P.photoFormat] != "heic" && fullSensorMode(mode) && ctx.prefs[P.look] == "none" && ctx.prefs[P.watermark] == "off"

    private fun photoPlans(ctx: PlanCtx, c: CamCaps, mode: Mode, out: ArrayList<Plan>) {
        val prefs = ctx.prefs
        val start = out.size
        val wantRatio = photoRatio(ctx, c, mode)

        // Vendor processing through the Camera Extensions API.
        val extension = photoExtension(ctx, c, mode)
        if (extension >= 0) {
            val stills = c.extensionSizes(extension, ImageFormat.JPEG)
            val previews = c.extensionSizes(extension, 0)
            if (stills.isNotEmpty() && previews.isNotEmpty()) {
                val shaped = stills.withRatio(wantRatio).ifEmpty { stills }
                // Photo: the size the user set, or a limit, counts here as well.
                val top = if (mode == Mode.PHOTO) still(ctx, c, ImageFormat.JPEG, false, mode)?.size?.area() else null
                val st = (if (top != null) shaped.firstOrNull { it.area() <= top * 102 / 100 } else null) ?: shaped.first()
                out += Plan("extension-$extension", preview(c, st.ratio(), previews), ImageFormat.JPEG, st, extension = extension)
            }
        }

        val hi = mode == Mode.HIRES
        val motion = motionOn(ctx, mode)
        val jpeg = still(ctx, c, ImageFormat.JPEG, hi, mode)
        // The user's format, or Ultra HDR where the camera has it.
        val other = when {
            // A motion photo is a plain JPEG with the clip behind it.
            motion -> null
            prefs[P.photoFormat] == "heic" && ctx.sdk >= 29 -> still(ctx, c, ImageFormat.HEIC, hi, mode)?.let { ImageFormat.HEIC to it }
            // Ultra HDR at the very size the JPEG would have.
            ultraHdr(ctx, c, mode) && jpeg != null && !jpeg.hidden &&
                jpeg.size in (if (jpeg.maxRes) maxResOf(ctx, c, JPEG_R) else c.sizes(JPEG_R)) -> JPEG_R to jpeg
            else -> null
        }
        val st = other?.second ?: jpeg
        if (st == null) {
            out += Plan("preview-only", preview(c, wantRatio))
            return
        }
        val stFormat = other?.first ?: ImageFormat.JPEG
        val ratio = st.size.ratio()
        val pv = preview(c, ratio)
        if (hi && st.hidden) {
            // Experimental: ask for the full sensor although the camera does not offer it to other apps.
            // As JPEG first, then as YUV that the app encodes; the ordinary largest size stays as the way back.
            out += Plan("hires-hidden", pv, ImageFormat.JPEG, st.size)
            if (ctx.nativeProc) out += Plan("hires-hidden-yuv", pv, stackSize = st.size)
            c.sizes(ImageFormat.JPEG).firstOrNull()?.let { out += Plan("still-largest", preview(c, it.ratio()), ImageFormat.JPEG, it) }
            return
        }
        // Hi-Res where the camera gives nothing larger: twice the size from several frames, by the app.
        if (superActive(ctx, c, mode)) superFor(ctx, c)?.let { input ->
            out += Plan(SUPER, preview(c, input.ratio()), stackSize = input)
            c.sizes(ImageFormat.JPEG).firstOrNull()?.let { out += Plan("still-largest", preview(c, it.ratio()), ImageFormat.JPEG, it) }
            return
        }
        val an = (if (motion) motionSize(c, ratio) else null) ?: if (ctx.analysisActive) analysis(c, ratio) else null
        val rawWanted = prefs[P.raw] != "off" && c.rawCapable && (mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.HIRES)

        // The full sensor through a maker's way the feature hunt found. A plain JPEG: RAW and the app's own
        // multi-frame modes stay with the listed sizes.
        val ownHdr = mode == Mode.PHOTO && prefs[P.hdrMode] == "on" && hdrPossible(ctx, c)
        if (!rawWanted && !ownHdr) stillWin(ctx, c, mode)?.let { w ->
            val wpv = preview(c, w.size.ratio())
            if (an != null) out += Plan("recipe-${w.recipe.id}+analysis", wpv, ImageFormat.JPEG, w.size, analysis = an, recipe = w.recipe)
            out += Plan("recipe-${w.recipe.id}", wpv, ImageFormat.JPEG, w.size, recipe = w.recipe)
        }

        // The app's own multi-frame modes need full size YUV instead of JPEG.
        val stack = (mode == Mode.PHOTO && prefs[P.hdrMode] == "on" && hdrPossible(ctx, c)) || mode == Mode.NIGHT || mode == Mode.LONGEXP || mode == Mode.PANORAMA
        if (stack && ctx.nativeProc) {
            val yuv = c.sizes(ImageFormat.YUV_420_888).filter { it.width % 2 == 0 && it.height % 2 == 0 }
            val list = yuv.withRatio(ratio).ifEmpty { yuv.closestRatio(ratio) }
            // A panorama is stitched from many frames: moderate size ones, so it keeps up with the sweep.
            val ys = if (mode == Mode.PANORAMA) {
                val most = ctx.panoFrame
                list.firstOrNull { it.width <= most.width && it.height <= most.height } ?: list.lastOrNull()
            } else {
                list.firstOrNull { it.area() <= minOf(STACK_MAX_AREA, st.size.area()) } ?: list.lastOrNull()
            }
            if (ys != null) {
                val spv = preview(c, ys.ratio())
                if (an != null) out += Plan("stack+analysis", spv, stackSize = ys, analysis = an)
                out += Plan("stack", spv, stackSize = ys)
                // Devices below FULL only promise YUV at preview size next to a preview stream.
                list.firstOrNull { it.width <= 1920 && it.height <= 1440 }?.let { if (it != ys) out += Plan("stack-small", spv, stackSize = it) }
            }
        }

        // PNG: the frame as plain pixels, before anything is compressed, at the largest ordinary size; the app
        // writes the file. First in line where that format was chosen (the full sensor and the phone's own
        // processing only come as finished JPEGs), with the camera's JPEG layouts behind it as the way back.
        // Not next to RAW, which is the uncompressed picture already.
        if (ctx.lossless && ctx.nativeProc && !stack && !rawWanted && !hi && !st.hidden &&
            (mode == Mode.PHOTO || mode == Mode.PRO || mode == Mode.STREET || mode == Mode.MOON || mode == Mode.DOCUMENT || mode == Mode.PORTRAIT)
        ) {
            val yuv = c.sizes(ImageFormat.YUV_420_888).filter { it.width % 2 == 0 && it.height % 2 == 0 }
            val list = yuv.withRatio(ratio).ifEmpty { yuv.closestRatio(ratio) }
            val top = minOf(PNG_MAX_AREA, st.size.area() * 102 / 100)
            val plain = list.firstOrNull { it.area() <= top } ?: list.lastOrNull()
            if (plain != null) {
                val ppv = preview(c, plain.ratio())
                val mine = ArrayList<Plan>()
                if (an != null) mine += Plan("$LOSSLESS+analysis", ppv, ImageFormat.YUV_420_888, plain, analysis = an)
                mine += Plan(LOSSLESS, ppv, ImageFormat.YUV_420_888, plain)
                // Portrait's blur is the phone's own work and comes as a JPEG: that stays first there.
                out.addAll(if (mode == Mode.PORTRAIT) out.size else start, mine)
            }
        }

        // The still layouts for one size, RAW kept as long as any format goes with it: the chosen format
        // first, plain JPEG as the way back.
        fun chain(first: Still, firstFormat: Int, second: Still?, word: String) {
            val formats = ArrayList<Triple<String, Int, Still>>()
            formats += Triple(word, firstFormat, first)
            if (firstFormat != ImageFormat.JPEG && second != null) formats += Triple(if (word == "still") "jpeg" else "$word-jpeg", ImageFormat.JPEG, second)
            if (rawWanted) {
                for ((name, f, s) in formats) {
                    val raw = (if (s.maxRes) c.maxResSizes(ImageFormat.RAW_SENSOR) else c.sizes(ImageFormat.RAW_SENSOR)).firstOrNull() ?: continue
                    val p = preview(c, s.size.ratio())
                    if (an != null && !s.maxRes) out += Plan("$name+raw+analysis", p, f, s.size, rawSize = raw, analysis = an)
                    out += Plan("$name+raw", p, f, s.size, s.maxRes, raw, s.maxRes)
                }
            }
            for ((name, f, s) in formats) {
                val p = preview(c, s.size.ratio())
                if (an != null && !s.maxRes) out += Plan("$name+analysis", p, f, s.size, analysis = an)
                out += Plan(name, p, f, s.size, s.maxRes)
            }
        }
        if (st.maxRes && !motion) {
            // The full sensor first; the largest ordinary size, with everything that goes with it, is the way back.
            chain(st, stFormat, jpeg?.takeIf { it.maxRes }, "maxres")
            val normal = c.sizes(ImageFormat.JPEG)
            val list = normal.withRatio(ratio).ifEmpty { normal.closestRatio(ratio) }
            val cap = photoCap(ctx, mode)
            (list.firstOrNull { it.area() <= cap } ?: list.lastOrNull())?.let { chain(Still(it, false), ImageFormat.JPEG, null, "still") }
            return
        }
        if (st.maxRes) {
            // Motion photos need the small stream, which the full sensor does not run beside: the largest ordinary size.
            val normal = c.sizes(ImageFormat.JPEG)
            val list = normal.withRatio(ratio).ifEmpty { normal.closestRatio(ratio) }
            val cap = photoCap(ctx, mode)
            (list.firstOrNull { it.area() <= cap } ?: list.lastOrNull())?.let { chain(Still(it, false), ImageFormat.JPEG, null, "still") }
            return
        }
        chain(st, stFormat, jpeg, "still")
    }

    fun infoLine(ctl: CameraController, c: CamInfo, p: Plan): String {
        if (p.label == SLOWMO_VIEW) return ctl.hsPlans(c).firstOrNull()?.let { infoLine(ctl, c, it) } ?: "Slow motion unavailable"
        val v = p.video
        if (v != null) {
            val res = when {
                v.size.height == 2160 -> "4K"
                v.size.height == 4320 -> "8K"
                else -> "${v.size.height}p"
            }
            val rate = if (p.highSpeed) "${v.captureFps?.toInt()} fps" else if (v.captureFps != null) "${ctl.prefs[P.timelapseSpeed]}x" else "${v.fps}"
            val cut = if (p.framed) " · " + listOfNotNull("level".takeIf { ctl.prefs[P.horizonLock] != "off" }, "framed".takeIf { ctl.prefs[P.autoFrame] }).joinToString(" + ") else ""
            return "$res $rate$cut · " + if (Hdr.isDolby(v.hdr)) "Dolby Vision" else "${if (v.hevc) "HEVC" else "H.264"}${if (v.tenBit) " " + Hdr.name(v.hdr) else ""}"
        }
        val png = png(ctl.prefs) && !ctl.intentMode
        if (p.label == SUPER) {
            val area = (p.stackSize?.area() ?: 0L) * 4
            return "%.0f MP · %s".format(area / 1e6f, if (png && area <= PNG_MAX_AREA) "PNG" else "JPEG")
        }
        val s = p.stillSize ?: p.stackSize ?: return ""
        val fmt = when {
            p.stillSize != null && p.stillFormat == ImageFormat.YUV_420_888 -> "PNG"
            // What the app puts together itself is saved in the chosen format; a sphere needs what only a JPEG carries.
            p.stackSize != null && ctl.mode == Mode.PANORAMA -> if (png && ctl.panoType() != PanoType.SPHERE) "PNG" else "JPEG"
            p.stackSize != null -> if (png && s.area() <= PNG_MAX_AREA) "PNG" else "JPEG"
            p.stillFormat == ImageFormat.HEIC -> "HEIC"
            p.stillFormat == JPEG_R -> "Ultra HDR"
            else -> "JPEG"
        }
        return "%.1f MP · %s%s".format(s.area() / 1e6f, fmt, if (p.rawSize != null) " + RAW" else "")
    }

    fun engine(ctl: CameraController, p: Plan): String = when {
        p.label == SUPER -> ctl.cam.let { c ->
            val n = ctl.prefs[P.superFrames].coerceIn(2, 12)
            if (c != null && p.stackSize != null && superIsSensor(ctl, c, p.stackSize)) "Full sensor from $n frames" else "Twice the size from $n frames"
        }
        p.label.startsWith("hires-hidden") -> "Full sensor, experimental"
        p.recipe != null && p.video == null -> "Full sensor, ${p.recipe.maker} way"
        p.extension == CameraExtensionCharacteristics.EXTENSION_NIGHT -> "Vendor night"
        p.extension == CameraExtensionCharacteristics.EXTENSION_BOKEH -> "Vendor bokeh"
        p.extension == CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "Phone's processing"
        p.extension == CameraExtensionCharacteristics.EXTENSION_HDR -> "Phone's HDR"
        p.extension == CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "Phone's face retouch"
        p.stackSize != null && ctl.mode == Mode.NIGHT && ctl.cam?.let { ctl.astroOn(it) } == true -> "Stars · ${Astro.short(ctl.prefs[P.astroSeconds])}"
        p.stackSize != null && ctl.mode == Mode.NIGHT -> "Night ×${ctl.prefs[P.nightFrames].coerceIn(2, 12)}"
        p.stackSize != null && ctl.mode == Mode.PANORAMA -> ctl.panoType().label
        p.stackSize != null && ctl.mode == Mode.LONGEXP -> if (ctl.prefs[P.longType] == "smooth") "Frame average" else "Brightest pixel"
        p.stackSize != null -> "HDR bracket"
        p.stillMaxRes -> "Full sensor"
        p.rawSize != null && ctl.prefs[P.rawStack] >= 2 -> "RAW stack ×${ctl.prefs[P.rawStack]}"
        else -> ""
    }
}
