package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.util.Size
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import red.elevated.ossfocus.profile.DeviceProfile
import red.elevated.ossfocus.settings.P
import java.io.File

/**
 * What the app asks the camera for, checked against what phones really list. "Automatic" has to be the most
 * the phone gives, limits have to lower it, and nothing may be asked for that the camera does not list.
 */
class PlannerTest {
    private val klimt = ProbeCaps.load("xiaomi_klimt")
    private val back = klimt.getValue("0")
    private val front = klimt.getValue("1")

    private fun klimtProfile(): DeviceProfile {
        val f = listOf("src/main/assets/profiles/xiaomi_klimt.json", "app/src/main/assets/profiles/xiaomi_klimt.json").map(::File).first { it.isFile }
        return DeviceProfile("xiaomi_klimt.json", JSONObject(f.readText()))
    }

    /** A 108 MP phone: binned 12 MP in the ordinary list, the full sensor behind the maximum resolution map, 8K video. */
    private val big = FakeCaps(
        rawCapable = true, highSpeedCapable = true, tenBit = true, megapixels = 108f,
        fps = listOf(15 to 30, 24 to 24, 30 to 30, 60 to 60, 120 to 120),
        eisModes = intArrayOf(0, 1, 2), oisModes = intArrayOf(0, 1), sceneModes = intArrayOf(0, 1, 18),
        dynamicRanges = setOf(1L, 2L),
        out = mapOf(
            ImageFormat.JPEG to listOf("4000x3000", "4000x2250", "3000x3000", "1920x1080", "1280x720"),
            Sizes.JPEG_R to listOf("4000x3000", "4000x2250", "1920x1080"),
            ImageFormat.HEIC to listOf("4000x3000", "4000x2250"),
            ImageFormat.YUV_420_888 to listOf("4000x3000", "4000x2250", "1920x1440", "1920x1080", "1280x720", "640x480"),
            ImageFormat.RAW_SENSOR to listOf("4000x3000"),
        ),
        maxRes = mapOf(
            ImageFormat.JPEG to listOf("12000x9000"), ImageFormat.YUV_420_888 to listOf("12000x9000"), ImageFormat.RAW_SENSOR to listOf("12000x9000"),
        ),
        recorder = listOf("7680x4320" to 41.6, "3840x2160" to 16.6, "1920x1080" to 8.3, "1280x720" to 8.3, "1920x1440" to 33.3),
        highSpeed = mapOf("1920x1080" to listOf(30 to 240, 240 to 240, 30 to 120, 120 to 120)),
    )

    /** A cheap phone: one 13 MP camera, Android 8, nothing extra. */
    private val small = FakeCaps(
        manualSensor = false, megapixels = 13f,
        out = mapOf(
            ImageFormat.JPEG to listOf("4160x3120", "4160x2340", "1920x1080", "1280x720", "640x480"),
            ImageFormat.YUV_420_888 to listOf("1920x1080", "1280x720", "640x480"),
        ),
        recorder = listOf("1920x1080" to 33.3, "1280x720" to 33.3, "640x480" to 33.3),
    )

    /** A LEGACY level front camera. */
    private val legacy = FakeCaps(
        id = "1", isFront = true, isLegacy = true, manualSensor = false, megapixels = 5f, eisModes = intArrayOf(0),
        out = mapOf(ImageFormat.JPEG to listOf("2592x1944", "1280x720", "640x480"), ImageFormat.YUV_420_888 to listOf("1280x720", "640x480")),
        preview = listOf("1280x720", "640x480"),
        recorder = listOf("1280x720" to 33.3, "640x480" to 33.3),
    )

    /** A 50 MP phone that lists the full sensor as an ordinary, slow JPEG size. */
    private val listed = FakeCaps(
        megapixels = 50f, tenBit = false,
        out = mapOf(
            ImageFormat.JPEG to listOf("8160x6120", "4080x3060", "4080x2296", "1920x1080"),
            ImageFormat.YUV_420_888 to listOf("4080x3060", "1920x1080", "640x480"),
        ),
        recorder = listOf("3840x2160" to 33.3, "1920x1080" to 16.6),
        fps = listOf(15 to 30, 30 to 30, 60 to 60),
    )

    private fun plans(c: CamCaps, ctx: FakeCtx, mode: Mode): List<Plan> {
        ctx.mode = mode
        return Sizes.plans(ctx, c, mode)
    }

    /** Nothing the camera does not list, and a last plan that any camera has to accept. */
    private fun check(c: CamCaps, ctx: FakeCtx, list: List<Plan>, what: String) {
        assertTrue("$what: no plan", list.isNotEmpty())
        for (p in list) {
            val at = "$what, plan ${p.label}"
            p.stillSize?.let { s ->
                val ok = if (p.stillMaxRes) s in c.maxResSizes(p.stillFormat) else s in c.sizes(p.stillFormat)
                assertTrue("$at: still $s is not listed for format ${p.stillFormat}", ok || p.label.startsWith("hires-hidden"))
            }
            p.rawSize?.let { s ->
                assertTrue("$at: RAW $s is not listed", s in (if (p.rawMaxRes) c.maxResSizes(ImageFormat.RAW_SENSOR) else c.sizes(ImageFormat.RAW_SENSOR)))
            }
            p.stackSize?.let { s -> assertTrue("$at: YUV $s is not listed", s in c.sizes(ImageFormat.YUV_420_888) || p.label.startsWith("hires-hidden")) }
            p.analysis?.let { s -> assertTrue("$at: analysis $s is not listed", s in c.sizes(ImageFormat.YUV_420_888)) }
            p.video?.let { v ->
                if (p.highSpeed) {
                    assertTrue("$at: ${v.size} is not a high speed size", v.size in c.highSpeedSizes())
                    assertTrue("$at: ${v.captureFps} is not a high speed rate", c.highSpeedRanges(v.size).any { it.upper == v.captureFps?.toInt() })
                } else {
                    assertTrue("$at: video ${v.size} is not listed", v.size in c.recorderSizes())
                    // A rate on trial is the one thing asked for that the camera does not list: only by the user's
                    // own choice, never in compatibility mode, and with a listed rate behind it to fall back on.
                    if (p.trial) {
                        assertTrue("$at: a trial without the user asking for ${v.fps} fps", !ctx.safe && ctx.prefs[P.videoFps] == v.fps)
                        assertTrue("$at: a trial with no way back", list.any { it.video != null && !it.trial && !it.highSpeed })
                    } else if (v.captureFps == null) {
                        assertTrue("$at: ${v.fps} fps is not possible at ${v.size}", v.fps == 30 || Sizes.fpsOk(c, v.size, v.fps))
                    }
                    if (v.tenBit) assertTrue("$at: 10-bit without HEVC", v.hevc)
                    assertTrue("$at: bitrate ${v.bitrate}", v.bitrate in 1_000_000..ctx.encoders.maxBitrate(v.hevc))
                }
            }
            if (p.extension < 0 && p.video == null) assertTrue("$at: viewfinder ${p.preview} is not listed", p.preview in c.previewSizes())
        }
        val last = list.last()
        assertFalse("$what: the last plan must not need the full sensor read-out", last.stillMaxRes)
        assertFalse("$what: the last plan must not be Ultra HDR", last.stillFormat == Sizes.JPEG_R && last.stillSize != null)
        assertFalse("$what: the last plan must not be 10-bit", last.video?.tenBit == true)
    }

    // ---------------------------------------------------------------------------------------- klimt, as tested

    @Test
    fun klimtPhotoIsTheLargestAsUltraHdr() {
        val l = plans(back, FakeCtx(profile = klimtProfile()), Mode.PHOTO)
        assertEquals(Size(4096, 3072), l.first().stillSize)
        assertEquals(Sizes.JPEG_R, l.first().stillFormat)
        assertTrue("plain JPEG stays as the way back", l.any { it.stillFormat == ImageFormat.JPEG && it.stillSize == Size(4096, 3072) })
        assertEquals(ImageFormat.JPEG, l.last().stillFormat)
    }

    @Test
    fun klimtLookOrWatermarkTakesPlainJpeg() {
        assertEquals(ImageFormat.JPEG, plans(back, FakeCtx(MapPrefs(P.look to "mono")), Mode.PHOTO).first().stillFormat)
        assertEquals(ImageFormat.JPEG, plans(back, FakeCtx(MapPrefs(P.watermark to "frame")), Mode.PHOTO).first().stillFormat)
        assertEquals(ImageFormat.JPEG, plans(back, FakeCtx(MapPrefs(P.ultraHdr to false)), Mode.PHOTO).first().stillFormat)
        assertEquals(ImageFormat.HEIC, plans(back, FakeCtx(MapPrefs(P.photoFormat to "heic")), Mode.PHOTO).first().stillFormat)
    }

    @Test
    fun klimtPhotoShapeAndLimit() {
        assertEquals(Size(4096, 2304), plans(back, FakeCtx(MapPrefs(P.aspect to "16:9")), Mode.PHOTO).first().stillSize)
        assertEquals(Size(3072, 3072), plans(back, FakeCtx(MapPrefs(P.aspect to "1:1")), Mode.PHOTO).first().stillSize)
        val capped = plans(back, FakeCtx(MapPrefs(P.limitPhotoMp to 8)), Mode.PHOTO).first().stillSize!!
        assertTrue("8 MP limit gave $capped", capped.width.toLong() * capped.height <= 8_480_000 && Math.abs(capped.width * 3f / (capped.height * 4f) - 1f) < 0.02f)
        assertTrue("the limit must not shrink more than needed: $capped", capped.width.toLong() * capped.height > 6_000_000)
        // A size picked for 4:3 stands for its megapixels once another shape is asked for.
        val moved = FakeCtx(MapPrefs(P.photoSize("0") to "3280x2464", P.aspect to "16:9"))
        val s = plans(back, moved, Mode.PHOTO).first().stillSize!!
        assertTrue("16:9 at about 8 MP, got $s", s.width * 9 == s.height * 16 && s.width.toLong() * s.height <= 8_480_000)
    }

    @Test
    fun klimtRawKeepsRawThroughTheFallbacks() {
        val l = plans(back, FakeCtx(MapPrefs(P.raw to "both")), Mode.PHOTO)
        assertEquals(Size(4096, 3072), l.first().rawSize)
        assertTrue("a JPEG + RAW layout has to follow the Ultra HDR one", l.any { it.rawSize != null && it.stillFormat == ImageFormat.JPEG })
        assertNull(l.last().rawSize)
    }

    @Test
    fun klimtVideoDefaultIs4kHdrHevc() {
        val l = plans(back, FakeCtx(), Mode.VIDEO)
        val v = l.first().video!!
        assertEquals(Size(3840, 2160), v.size)
        assertEquals(30, v.fps) // the phone only lists 60 fps up to 1080p
        assertTrue(v.hlg && v.hevc)
        assertEquals("video-hlg", l.first().label)
        val safe = l.last().video!!
        assertEquals(Size(1920, 1080), safe.size)
        assertFalse(safe.hevc || safe.hlg)
        assertEquals(30, safe.fps)
    }

    @Test
    fun klimtVideoChoices() {
        fun first(vararg set: Pair<red.elevated.ossfocus.settings.Pref<*>, Any>) = plans(back, FakeCtx(MapPrefs(*set)), Mode.VIDEO).first().video!!
        first(P.videoPriority to "rate").let {
            assertEquals(Size(1920, 1080), it.size)
            assertEquals(60, it.fps)
        }
        first(P.limitVideoWidth to 1920).let {
            assertEquals(Size(1920, 1080), it.size)
            assertEquals(60, it.fps)
        }
        first(P.limitVideoWidth to 1920, P.limitFps to 30).let { assertEquals(30, it.fps) }
        first(P.videoAspect to "4:3").let {
            assertEquals(Size(4096, 3072), it.size)
            assertEquals(30, it.fps)
        }
        // 60 fps is not listed at 4K: asked for by hand it is tried, and watched (aRateTheCameraDoesNotListIsOfferedOnTrial).
        first(P.videoFps to 60).let { assertEquals(60, it.fps) }
        first(P.videoFps to 24).let { assertEquals(24, it.fps) }
        first(P.videoCodec to "h264", P.videoHdr to false).let { assertFalse(it.hevc || it.hlg) }
        first(P.videoSize("0") to "1920x1080").let { assertEquals(60, it.fps) }
        // A size above the limit does not count any more.
        first(P.videoSize("0") to "3840x2160", P.limitVideoWidth to 1920).let { assertEquals(Size(1920, 1080), it.size) }
    }

    @Test
    fun klimtPhotoGoesThroughThePhonesProcessingOnlyWhereItCostsNothing() {
        fun first(ctx: FakeCtx) = plans(back, ctx, Mode.PHOTO).first()
        // The phone has Ultra HDR and its extension is not known to reach every lens: the app's own way.
        assertEquals(-1, first(FakeCtx()).extension)
        assertEquals(-1, first(FakeCtx(extEverywhere = true)).extension)
        // Nothing to lose once Ultra HDR is off and the extension reaches every lens.
        first(FakeCtx(MapPrefs(P.ultraHdr to false), extEverywhere = true)).let {
            assertEquals(0, it.extension)
            assertEquals(Size(4096, 3072), it.stillSize)
        }
        assertEquals(-1, first(FakeCtx(MapPrefs(P.ultraHdr to false))).extension)
        // Asked for by name: used where the zoom allows it, never with RAW, and within the size limit.
        assertEquals(0, first(FakeCtx(MapPrefs(P.photoEngine to "phone"))).extension)
        assertEquals(-1, first(FakeCtx(MapPrefs(P.photoEngine to "phone"), extHere = false)).extension)
        assertEquals(-1, first(FakeCtx(MapPrefs(P.photoEngine to "phone", P.raw to "both"))).extension)
        assertEquals(-1, first(FakeCtx(MapPrefs(P.photoEngine to "phone", P.vendorProcessing to false))).extension)
        assertEquals(-1, first(FakeCtx(MapPrefs(P.photoEngine to "phone-hdr"))).extension) // the phone lists no HDR extension
        assertEquals(-1, first(FakeCtx(MapPrefs(P.photoEngine to "app"), extEverywhere = true)).extension)
        first(FakeCtx(MapPrefs(P.photoEngine to "phone", P.limitPhotoMp to 3))).let {
            assertEquals(0, it.extension)
            assertTrue("${it.stillSize}", it.stillSize!!.width * it.stillSize!!.height <= 3_100_000)
        }
        // A plain plan always follows the extension.
        assertTrue(plans(back, FakeCtx(MapPrefs(P.photoEngine to "phone")), Mode.PHOTO).drop(1).any { it.extension < 0 && it.stillSize != null })
        assertEquals(listOf("auto", "app", "phone"), Sizes.engines(FakeCtx(), back).map { it.first })
        assertTrue(Sizes.engines(FakeCtx(MapPrefs(P.vendorProcessing to false)), back).isEmpty())
    }

    @Test
    fun klimtRecordsDolbyVisionWhereThePhoneEncodesIt() {
        val dolby = FakeEncoders(formats = setOf(64L, Hdr.HDR10, Hdr.HDR10_PLUS))
        val l = plans(back, FakeCtx(encoders = dolby), Mode.VIDEO)
        assertEquals(listOf("video-dolby", "video-hlg"), l.take(2).map { it.label })
        assertEquals(64L, l.first().video!!.hdr)
        assertTrue(l.first().video!!.hevc)
        // The user's format first and HLG as the way back; no format twice.
        val ten = plans(back, FakeCtx(MapPrefs(P.videoHdrFormat to "hdr10"), encoders = dolby), Mode.VIDEO)
        assertEquals(listOf("video-hdr10", "video-hlg"), ten.take(2).map { it.label })
        val hlg = plans(back, FakeCtx(MapPrefs(P.videoHdrFormat to "hlg"), encoders = dolby), Mode.VIDEO)
        assertEquals("video-hlg", hlg.first().label)
        assertEquals(1, hlg.count { it.video?.tenBit == true })
        // A format the phone has no encoder for: the first there is.
        assertEquals("video-hlg", plans(back, FakeCtx(MapPrefs(P.videoHdrFormat to "dolby")), Mode.VIDEO).first().label)
        assertTrue(plans(back, FakeCtx(MapPrefs(P.videoHdr to false), encoders = dolby), Mode.VIDEO).none { it.video?.tenBit == true })
        assertEquals(listOf(64L, Hdr.HLG, Hdr.HDR10_PLUS, Hdr.HDR10), Sizes.hdrFormats(FakeCtx(encoders = dolby), back, Size(3840, 2160), 30))
    }

    @Test
    fun klimtWithoutA10BitEncoderRecordsPlainHevc() {
        val l = plans(back, FakeCtx(encoders = FakeEncoders(tenBit = false)), Mode.VIDEO)
        assertTrue(l.none { it.video?.hlg == true })
        assertTrue(l.first().video!!.hevc)
        val none = plans(back, FakeCtx(encoders = FakeEncoders(hevcWidth = 0)), Mode.VIDEO)
        assertTrue(none.none { it.video?.hevc == true })
    }

    @Test
    fun klimtCompatibilityModeIsPlain() {
        val ctx = FakeCtx(safe = true)
        val photo = plans(back, ctx, Mode.PHOTO)
        assertEquals(ImageFormat.JPEG, photo.first().stillFormat)
        val v = plans(back, ctx, Mode.VIDEO).first().video!!
        assertEquals(Size(1920, 1080), v.size)
        assertEquals(30, v.fps)
        assertFalse(v.hevc || v.hlg)
        assertFalse(Sizes.sceneHdr(ctx, back))
    }

    @Test
    fun klimtSlowMotionFollowsTheProfile() {
        val ctx = FakeCtx(profile = klimtProfile(), hsRecord = true)
        val l = plans(back, ctx, Mode.SLOWMO)
        assertEquals("slowmo-1080p240", l.first().label)
        assertTrue(l.size > 2)
        ctx.hsRecord = false
        assertEquals(Sizes.SLOWMO_VIEW, plans(back, ctx, Mode.SLOWMO).single().label)
    }

    @Test
    fun klimtHdrChoices() {
        assertTrue(Sizes.sceneHdr(FakeCtx(), back))
        assertTrue(Sizes.hdrPossible(FakeCtx(), back))
        assertNull("the phone's own HDR needs no other streams", plans(back, FakeCtx(), Mode.PHOTO).first().stackSize)
        assertNotNull("the app's bracket needs full size YUV", plans(back, FakeCtx(MapPrefs(P.hdrMode to "on")), Mode.PHOTO).first().stackSize)
    }

    @Test
    fun klimtNightAndPortraitUseThePhonesOwnProcessing() {
        assertEquals(4, plans(back, FakeCtx(), Mode.NIGHT).first().extension)
        assertEquals(2, plans(back, FakeCtx(), Mode.PORTRAIT).first().extension)
        val off = FakeCtx(MapPrefs(P.vendorProcessing to false))
        assertTrue(plans(back, off, Mode.NIGHT).none { it.extension >= 0 })
        assertNotNull(plans(back, off, Mode.NIGHT).first().stackSize)
    }

    @Test
    fun klimtEveryCameraEveryModeAsksOnlyForListedThings() {
        val sets = listOf(
            MapPrefs(),
            MapPrefs(P.raw to "both"),
            MapPrefs(P.aspect to "16:9", P.hdrMode to "on"),
            MapPrefs(P.photoFormat to "heic", P.videoPriority to "rate"),
            MapPrefs(P.limitPhotoMp to 8, P.limitVideoWidth to 1920, P.limitFps to 30),
            MapPrefs(P.videoAspect to "4:3", P.videoFps to 60, P.videoBitrate to "low"),
            MapPrefs(P.photoPriority to "processing", P.videoCodec to "hevc", P.vendorProcessing to false),
        )
        var n = 0
        for ((id, c) in klimt) for (mode in Mode.entries) for ((i, prefs) in sets.withIndex()) for (safe in listOf(false, true)) for (an in listOf(false, true)) {
            if (mode == Mode.SLOWMO && c.highSpeedSizes().isEmpty()) continue
            val ctx = FakeCtx(prefs, safe = safe, analysisActive = an, hsRecord = true, profile = klimtProfile())
            check(c, ctx, plans(c, ctx, mode), "klimt camera $id, $mode, settings #$i, compat=$safe, analysis=$an")
            n++
        }
        assertTrue(n > 800)
    }

    @Test
    fun klimtFrontCamera() {
        val l = plans(front, FakeCtx(), Mode.PHOTO)
        assertEquals(Size(3280, 2464), l.first().stillSize)
        val v = plans(front, FakeCtx(), Mode.VIDEO).first().video!!
        assertTrue("front video ${v.size}", v.size.width * 9 == v.size.height * 16)
        assertEquals(30, v.fps)
    }

    // ---------------------------------------------------------------------------------------- other phones

    @Test
    fun fullSensorIsThePhotoDefaultWhereThePhoneGivesIt() {
        val l = plans(big, FakeCtx(), Mode.PHOTO)
        assertEquals(Size(12000, 9000), l.first().stillSize)
        assertTrue(l.first().stillMaxRes)
        assertTrue("the binned size stays as the way back", l.any { it.stillSize == Size(4000, 3000) && !it.stillMaxRes })
        check(big, FakeCtx(), l, "108 MP photo")
        // Full sensor RAW goes with the full sensor JPEG.
        val raw = plans(big, FakeCtx(MapPrefs(P.raw to "both")), Mode.PHOTO).first()
        assertEquals(Size(12000, 9000), raw.rawSize)
        assertTrue(raw.rawMaxRes)
    }

    @Test
    fun motionPhotosTakePlainJpegAndTheSmallStreamAtClipSize() {
        val on = FakeCtx(MapPrefs(P.motionPhoto to true), profile = klimtProfile())
        val l = plans(back, on, Mode.PHOTO)
        assertEquals(ImageFormat.JPEG, l.first().stillFormat)
        assertEquals(Size(4096, 3072), l.first().stillSize)
        val an = l.first().analysis
        assertTrue("the small stream is there and no larger than a clip may be: $an", an != null && MotionRing.fits(an) && an.width * 3 == an.height * 4)
        assertTrue("and larger than the aids alone would make it", an!!.width > 800)
        assertTrue("the photo without the small stream stays as the way back", l.any { it.analysis == null && it.stillFormat == ImageFormat.JPEG })
        check(back, on, l, "motion photo")
        // Where the full sensor is the default, a motion photo is the largest ordinary size.
        val big = plans(this.big, FakeCtx(MapPrefs(P.motionPhoto to true)), Mode.PHOTO)
        assertEquals(Size(4000, 3000), big.first().stillSize)
        assertTrue(big.none { it.stillMaxRes })
        assertTrue(big.first().analysis != null)
        // Not in compatibility mode, not in other modes, and off by default.
        assertTrue(plans(back, FakeCtx(MapPrefs(P.motionPhoto to true), safe = true), Mode.PHOTO).none { it.analysis != null })
        assertTrue(plans(back, FakeCtx(MapPrefs(P.motionPhoto to true)), Mode.PRO).none { (it.analysis?.width ?: 0) > 800 })
        assertTrue(plans(back, FakeCtx(), Mode.PHOTO).none { it.analysis != null })
    }

    @Test
    fun pngTakesThePictureBeforeItIsCompressed() {
        val png = FakeCtx(MapPrefs(P.photoFormat to "png"), profile = klimtProfile())
        val l = plans(back, png, Mode.PHOTO)
        val first = l.first()
        // Plain pixels at the largest ordinary size the camera lists them in, never more than the photo would have.
        assertEquals(ImageFormat.YUV_420_888, first.stillFormat)
        val listed = back.sizes(ImageFormat.YUV_420_888).filter { it.width * 3 == it.height * 4 }
        assertEquals(listed.maxByOrNull { it.width.toLong() * it.height }, first.stillSize)
        assertTrue(first.stillSize!!.width.toLong() * first.stillSize!!.height <= Sizes.PNG_MAX_AREA)
        assertTrue("no RAW, no full sensor, no stack beside it", first.rawSize == null && !first.stillMaxRes && first.stackSize == null)
        assertTrue("the camera's own JPEG stays as the way back", l.any { it.stillFormat == ImageFormat.JPEG && it.stackSize == null })
        assertTrue(l.indexOfFirst { it.stillFormat == ImageFormat.JPEG } > l.indexOfLast { it.label.startsWith(Sizes.LOSSLESS) })
        check(back, png, l, "png")
        // With the aids that read the small stream, that stream comes along.
        val aided = plans(back, FakeCtx(MapPrefs(P.photoFormat to "png"), profile = klimtProfile(), analysisActive = true), Mode.PHOTO)
        assertTrue(aided.first().label == Sizes.LOSSLESS + "+analysis" && aided.first().analysis != null)
        assertEquals(Sizes.LOSSLESS, aided[1].label)
        // A motion photo is a JPEG with a clip behind it: the format that was chosen wins.
        val moving = plans(back, FakeCtx(MapPrefs(P.photoFormat to "png", P.motionPhoto to true), profile = klimtProfile()), Mode.PHOTO)
        assertEquals(ImageFormat.YUV_420_888, moving.first().stillFormat)
        assertTrue(moving.none { (it.analysis?.width ?: 0) > 800 })
        // Pro, Street and Documents take it too; Hi-Res is about the full sensor, which only comes as a JPEG.
        for (m in listOf(Mode.PRO, Mode.STREET, Mode.DOCUMENT)) {
            assertEquals("$m", ImageFormat.YUV_420_888, plans(back, FakeCtx(MapPrefs(P.photoFormat to "png"), profile = klimtProfile()), m).first().stillFormat)
        }
        assertTrue(plans(back, FakeCtx(MapPrefs(P.photoFormat to "png"), profile = klimtProfile()), Mode.HIRES).none { it.stillFormat == ImageFormat.YUV_420_888 })
        // RAW is the uncompressed picture already: the photo beside it stays a JPEG.
        assertTrue(plans(back, FakeCtx(MapPrefs(P.photoFormat to "png", P.raw to "both"), profile = klimtProfile()), Mode.PHOTO).none { it.stillFormat == ImageFormat.YUV_420_888 })
        // The app's own merges hold plain pixels anyway (they are saved as PNG then), and video is not touched.
        assertTrue(plans(back, FakeCtx(MapPrefs(P.photoFormat to "png", P.hdrMode to "on"), profile = klimtProfile()), Mode.PHOTO).first().stackSize != null)
        assertTrue(plans(back, FakeCtx(MapPrefs(P.photoFormat to "png"), profile = klimtProfile()), Mode.VIDEO).none { it.stillFormat == ImageFormat.YUV_420_888 })
        // Where the full sensor is the default photo size, PNG is the largest ordinary size.
        val large = plans(big, FakeCtx(MapPrefs(P.photoFormat to "png")), Mode.PHOTO)
        assertEquals(ImageFormat.YUV_420_888, large.first().stillFormat)
        assertTrue(!large.first().stillMaxRes && large.first().stillSize!!.width <= 4000)
        // And without the format, or without the native code, nothing changes.
        assertTrue(plans(back, FakeCtx(profile = klimtProfile()), Mode.PHOTO).none { it.stillFormat == ImageFormat.YUV_420_888 })
        assertTrue(plans(back, FakeCtx(MapPrefs(P.photoFormat to "png"), nativeProc = false), Mode.PHOTO).none { it.stillFormat == ImageFormat.YUV_420_888 })
    }

    @Test
    fun horizonLockAndAutoFramingCutTheVideoFromALargerStream() {
        val on = FakeCtx(MapPrefs(P.horizonLock to "45"), profile = klimtProfile())
        val l = plans(back, on, Mode.VIDEO)
        val first = l.first()
        assertTrue(first.framed)
        assertEquals(Size(3840, 2160), first.preview)
        assertEquals(Size(1920, 1080), first.video!!.size)
        assertEquals("standard range: the drawing is 8-bit", 0L, first.video!!.hdr)
        assertTrue(first.video!!.fps <= 60)
        assertTrue("the plain video stays as the way back", l.drop(1).none { it.framed } && l.size > 1)
        assertTrue(plans(back, FakeCtx(MapPrefs(P.autoFrame to true)), Mode.VIDEO).first().framed)
        // Not in compatibility mode, not in the other video modes, and off by default.
        assertTrue(plans(back, FakeCtx(MapPrefs(P.horizonLock to "45"), safe = true), Mode.VIDEO).none { it.framed })
        assertTrue(plans(back, FakeCtx(MapPrefs(P.horizonLock to "45")), Mode.TIMELAPSE).none { it.framed })
        assertTrue(plans(back, FakeCtx(), Mode.VIDEO).none { it.framed })
        assertEquals(Size(1920, 1080), Sizes.framedOut(Size(3840, 2160)))
        assertEquals(Size(1280, 720), Sizes.framedOut(Size(1920, 1080)))
        assertEquals(Size(1280, 720), Sizes.framedOut(Size(2560, 1440)))
        assertEquals(Size(1280, 720), Sizes.framedOut(Size(1280, 720)))
        assertEquals(Size(1920, 1440), Sizes.framedOut(Size(3840, 2880)))
    }

    @Test
    fun fullSensorCanBeLimited() {
        assertEquals(Size(4000, 3000), plans(big, FakeCtx(MapPrefs(P.limitPhotoMp to 50)), Mode.PHOTO).first().stillSize)
        assertEquals(Size(4000, 3000), plans(big, FakeCtx(MapPrefs(P.photoPriority to "processing")), Mode.PHOTO).first().stillSize)
        assertEquals(Size(4000, 3000), plans(big, FakeCtx(safe = true), Mode.PHOTO).first().stillSize)
        assertEquals(Size(4000, 3000), plans(big, FakeCtx(MapPrefs(P.photoSize("0") to "4000x3000")), Mode.PHOTO).first().stillSize)
        // With processing first, Photo is Ultra HDR at the binned size and the full sensor has its own mode.
        val ctx = FakeCtx(MapPrefs(P.photoPriority to "processing"))
        assertEquals(Sizes.JPEG_R, plans(big, ctx, Mode.PHOTO).first().stillFormat)
        assertEquals(Size(12000, 9000), plans(big, ctx, Mode.HIRES).first().stillSize)
    }

    @Test
    fun modesThatWorkOnThePictureKeepTheBinnedSize() {
        for (mode in listOf(Mode.DOCUMENT, Mode.NIGHT, Mode.LONGEXP, Mode.PANORAMA)) {
            val l = plans(big, FakeCtx(nightByExtension = false), mode)
            assertTrue("$mode must not use the full sensor: ${l.map { it.label }}", l.none { it.stillMaxRes })
        }
        assertTrue(plans(big, FakeCtx(), Mode.PRO).first().stillMaxRes)
    }

    @Test
    fun fullSensorListedAsAnOrdinarySize() {
        val l = plans(listed, FakeCtx(), Mode.PHOTO)
        assertEquals(Size(8160, 6120), l.first().stillSize)
        assertFalse(l.first().stillMaxRes)
        assertEquals(Size(4080, 3060), plans(listed, FakeCtx(MapPrefs(P.limitPhotoMp to 12)), Mode.PHOTO).first().stillSize)
        assertEquals(listOf(Size(8160, 6120), Size(4080, 3060), Size(1920, 1080)).take(2), Sizes.stillChoices(FakeCtx(), listed).take(2))
    }

    @Test
    fun eightKIsTheVideoDefaultWhereListed() {
        val l = plans(big, FakeCtx(), Mode.VIDEO)
        val v = l.first().video!!
        assertEquals(Size(7680, 4320), v.size)
        assertEquals("8K frames take 41.6 ms here", 24, v.fps)
        assertTrue(v.hlg)
        check(big, FakeCtx(), l, "108 MP video")
        val rate = plans(big, FakeCtx(MapPrefs(P.videoPriority to "rate")), Mode.VIDEO).first().video!!
        assertEquals(Size(1920, 1080), rate.size)
        assertEquals(120, rate.fps)
        val k4 = plans(big, FakeCtx(MapPrefs(P.limitVideoWidth to 4096)), Mode.VIDEO).first().video!!
        assertEquals(Size(3840, 2160), k4.size)
        assertEquals(60, k4.fps)
        // No HEVC encoder that large: H.264, and no HLG.
        val old = plans(big, FakeCtx(encoders = FakeEncoders(hevcWidth = 3840)), Mode.VIDEO).first().video!!
        assertEquals(Size(7680, 4320), old.size)
        assertFalse(old.hevc || old.hlg)
    }

    @Test
    fun cheapPhoneOnAndroid8() {
        val ctx = FakeCtx(sdk = 26, encoders = FakeEncoders(hevcWidth = 0, tenBit = false, top = 20_000_000), nativeProc = true)
        val photo = plans(small, ctx, Mode.PHOTO)
        assertEquals(Size(4160, 3120), photo.first().stillSize)
        assertEquals(ImageFormat.JPEG, photo.first().stillFormat)
        val v = plans(small, ctx, Mode.VIDEO).first().video!!
        assertEquals(Size(1920, 1080), v.size)
        assertEquals(30, v.fps)
        assertFalse(v.hevc)
        for (mode in Mode.entries) if (mode != Mode.SLOWMO) check(small, ctx, plans(small, ctx, mode), "13 MP phone, $mode")
        assertFalse(Sizes.hdrPossible(ctx, small))
        assertFalse(Sizes.ultraHdrListed(ctx, small))
    }

    @Test
    fun legacyFrontCamera() {
        val ctx = FakeCtx(sdk = 28, encoders = FakeEncoders(hevcWidth = 0, tenBit = false, top = 12_000_000))
        assertEquals(Size(2592, 1944), plans(legacy, ctx, Mode.PHOTO).first().stillSize)
        assertEquals(Size(1280, 720), plans(legacy, ctx, Mode.VIDEO).first().video!!.size)
        for (mode in Mode.entries) if (mode != Mode.SLOWMO) check(legacy, ctx, plans(legacy, ctx, mode), "LEGACY front camera, $mode")
    }

    @Test
    fun frameRateRules() {
        assertTrue(Sizes.fpsOk(big, Size(1920, 1080), 120))
        assertFalse(Sizes.fpsOk(big, Size(3840, 2160), 120))
        assertFalse("30 fps is not claimed where a frame takes 41.6 ms", Sizes.fpsOk(big, Size(7680, 4320), 30))
        // In compatibility mode only what the camera lists.
        val plain = FakeCtx(safe = true)
        assertEquals(listOf(24, 30, 60), Sizes.videoRates(plain, back, Size(1920, 1080)))
        assertEquals(listOf(24, 30), Sizes.videoRates(plain, back, Size(3840, 2160)))
    }

    @Test
    fun rawGoesWithTheLensOfTheZoom() {
        // klimt's back cameras as the zoom strip has them: ultra wide .6, main 1, a 2x crop of the main lens, tele 5.
        val stops = listOf(
            LensStop(0.6f, LensKind.ULTRAWIDE, null, "4", 0.59f), LensStop(1f, LensKind.MAIN, null, "2", 1f),
            LensStop(2f, LensKind.PRESET, null, "2", 1f), LensStop(5f, LensKind.TELE, null, "3", 5f),
        )
        assertEquals("4", lensAt(stops, 0.6f)?.camId)
        assertEquals("the ultra wide lens until the main one starts", "4", lensAt(stops, 0.95f)?.camId)
        // The main lens, and its crops, need nothing special: there RAW comes off the main sensor anyway.
        assertNull(lensAt(stops, 1f))
        assertNull(lensAt(stops, 2f))
        assertNull(lensAt(stops, 4.9f))
        assertEquals("3", lensAt(stops, 5f)?.camId)
        assertEquals("3", lensAt(stops, 30f)?.camId)
        // Below the first lens there is nothing to choose, and a button with no lens behind it is none.
        assertNull(lensAt(stops, 0.3f))
        assertNull(lensAt(listOf(LensStop(0.6f, LensKind.ULTRAWIDE), LensStop(1f, LensKind.MAIN, null, "0", 1f)), 0.7f))
        // Street's focal length buttons are no lenses.
        assertNull(lensAt(listOf(LensStop(1f, LensKind.MAIN, null, "0", 1f), LensStop(3f, LensKind.TELE, "75", "3", 3f)), 3f))
    }

    @Test
    fun aRateTheCameraDoesNotListIsOfferedOnTrial() {
        val uhd = Size(3840, 2160)
        val ctx = FakeCtx(mode = Mode.VIDEO)
        ctx.prefs[P.videoSize("0")] = "3840x2160"
        // The camera lists 24 and 30 at 4K. 60 and 120 are what its maker's own app records at: offered, marked.
        assertEquals(listOf(24, 30, 60, 120), Sizes.videoRates(ctx, back, uhd))
        assertEquals(listOf(60, 120), Sizes.videoTrials(ctx, back, uhd))
        assertEquals(listOf(120), Sizes.videoTrials(ctx, back, Size(1920, 1080)))
        // Nothing changes until one is chosen: "highest" is the highest that is known.
        val auto = Sizes.plans(ctx, back, Mode.VIDEO)
        assertEquals(30, auto.first().video!!.fps)
        assertTrue(auto.none { it.trial })
        // Chosen by hand: the session asks for it and is watched; 30 fps stays as the way back.
        ctx.prefs[P.videoFps] = 60
        val tried = Sizes.plans(ctx, back, Mode.VIDEO)
        assertEquals(60, tried.first().video!!.fps)
        assertTrue(tried.first().trial && tried.first().recipe == null)
        assertTrue(tried.any { it.video?.fps == 30 && !it.trial })
        // It arrived: from then on it is a rate like any other, also for "highest". 120 stays a matter of choice.
        val came = FakeCtx(mode = Mode.VIDEO, trials = mapOf(Sizes.rateKey(back, uhd, 60) to 1, Sizes.rateKey(back, uhd, 120) to 1))
        came.prefs[P.videoSize("0")] = "3840x2160"
        assertEquals(60, Sizes.plans(came, back, Mode.VIDEO).first().video!!.fps)
        assertTrue(Sizes.plans(came, back, Mode.VIDEO).none { it.trial })
        assertEquals(emptyList<Int>(), Sizes.videoTrials(came, back, uhd))
        came.prefs[P.videoFps] = 120
        assertEquals(120, Sizes.plans(came, back, Mode.VIDEO).first().video!!.fps)
        // It did not arrive: not offered again, and the choice falls back to what there is.
        val gone = FakeCtx(mode = Mode.VIDEO, trials = mapOf(Sizes.rateKey(back, uhd, 60) to -1))
        gone.prefs[P.videoSize("0")] = "3840x2160"
        gone.prefs[P.videoFps] = 60
        assertEquals(listOf(24, 30, 120), Sizes.videoRates(gone, back, uhd))
        assertEquals(30, Sizes.plans(gone, back, Mode.VIDEO).first().video!!.fps)
        // A phone without an encoder for it is not sent trying: 60 at 1080p at most (H.264 does that).
        val weak = FakeCtx(mode = Mode.VIDEO, encoders = FakeEncoders(hevcWidth = 0))
        assertEquals(emptyList<Int>(), Sizes.videoTrials(weak, back, uhd))
        // 120 fps beyond 4K is nobody's camera.
        assertFalse(Sizes.onTrial(ctx, big, Size(7680, 4320), 120))
        // The 4:3 sizes, which no maker's app records at all, are tried the same way.
        val open = FakeCtx(MapPrefs(P.videoAspect to "4:3", P.videoFps to 60), mode = Mode.VIDEO)
        val p43 = Sizes.plans(open, back, Mode.VIDEO).first()
        assertTrue("${p43.video}", p43.video!!.fps == 60 && p43.trial && p43.video!!.size.width * 3 == p43.video!!.size.height * 4)
    }

    @Test
    fun sensorWithItsOwnShapeIsUsedWhole() {
        val wide = FakeCaps(
            megapixels = 24f,
            out = mapOf(
                ImageFormat.JPEG to listOf("6048x4032", "4032x3024", "3840x2160", "1920x1080", "1440x1080"),
                ImageFormat.YUV_420_888 to listOf("1920x1080", "1440x1080", "640x480"),
            ),
            preview = listOf("1920x1080", "1620x1080", "1440x1080", "1280x720"),
            recorder = listOf("3840x2160" to 33.3, "1920x1080" to 33.3),
        )
        assertEquals(listOf("full", "4:3", "16:9"), Sizes.aspects(FakeCtx(), wide))
        assertEquals("3:2", Sizes.fullName(FakeCtx(), wide))
        assertEquals(Size(6048, 4032), plans(wide, FakeCtx(), Mode.PHOTO).first().stillSize)
        assertEquals(Size(1620, 1080), plans(wide, FakeCtx(), Mode.PHOTO).first().preview)
        assertEquals(Size(4032, 3024), plans(wide, FakeCtx(MapPrefs(P.aspect to "4:3")), Mode.PHOTO).first().stillSize)
        assertEquals(Size(3840, 2160), plans(wide, FakeCtx(MapPrefs(P.aspect to "16:9")), Mode.PHOTO).first().stillSize)
        // On a 4:3 sensor "full" is simply 4:3 and is not offered as a choice of its own.
        assertEquals(listOf("4:3", "16:9", "1:1"), Sizes.aspects(FakeCtx(), back))
        assertEquals("4:3", Sizes.aspectShown(FakeCtx(), back))
        // 1:1 does not exist on this camera: the pick does not count.
        assertEquals(Size(6048, 4032), plans(wide, FakeCtx(MapPrefs(P.aspect to "1:1")), Mode.PHOTO).first().stillSize)
    }

    @Test
    fun fullSensorOfAnotherShapeThanTheBinnedSizes() {
        // As the emulator's front camera: 4:3 in the ordinary list, 3:2 for the full sensor.
        val odd = FakeCaps(
            rawCapable = true, megapixels = 24f,
            out = mapOf(
                ImageFormat.JPEG to listOf("1920x1440", "1920x1080", "1280x720"),
                ImageFormat.YUV_420_888 to listOf("1920x1440", "1920x1080", "640x480"),
                ImageFormat.RAW_SENSOR to listOf("1920x1440"),
            ),
            maxRes = mapOf(ImageFormat.JPEG to listOf("6048x4024"), ImageFormat.RAW_SENSOR to listOf("6048x4024")),
            preview = listOf("1920x1080", "1440x1080", "720x480"),
            recorder = listOf("1920x1080" to 33.3),
        )
        val l = plans(odd, FakeCtx(), Mode.PHOTO)
        assertEquals(Size(6048, 4024), l.first().stillSize)
        assertTrue(l.first().stillMaxRes)
        assertTrue(l.any { it.stillSize == Size(1920, 1440) && !it.stillMaxRes })
        check(odd, FakeCtx(), l, "odd shape photo")
        assertEquals(listOf("full", "4:3", "16:9"), Sizes.aspects(FakeCtx(), odd))
        assertEquals(Size(1920, 1440), plans(odd, FakeCtx(MapPrefs(P.aspect to "4:3")), Mode.PHOTO).first().stillSize)
        // Night works on the binned frames: there the sensor's shape is 4:3 again.
        assertEquals(listOf("4:3", "16:9"), Sizes.aspects(FakeCtx(), odd, Mode.NIGHT))
        assertEquals(Size(1920, 1440), plans(odd, FakeCtx(nightByExtension = false), Mode.NIGHT).first().stackSize)
    }

    @Test
    fun planSignaturesTellSizesApart() {
        val a = plans(back, FakeCtx(), Mode.VIDEO).first()
        val b = plans(back, FakeCtx(MapPrefs(P.limitVideoWidth to 1920)), Mode.VIDEO).first()
        assertEquals(a.label, b.label)
        assertFalse(a.signature() == b.signature())
    }
}
