package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import red.elevated.ossfocus.profile.Recipe
import red.elevated.ossfocus.profile.Win
import red.elevated.ossfocus.settings.P
import java.io.File

class RecipeTest {
    private fun shipped(): List<Recipe> {
        val dir = sequenceOf("src/main/assets/recipes", "app/src/main/assets/recipes").map(::File).first { it.isDirectory }
        return dir.listFiles()!!.filter { it.name.endsWith(".json") }.sortedBy { it.name }.flatMap { Recipe.parseFile(it.readText(), it.nameWithoutExtension) }
    }

    private val klimt = ProbeCaps.load("xiaomi_klimt")

    @Test
    fun shippedRecipesParse() {
        val all = shipped()
        assertTrue(all.size >= 4)
        assertEquals(all.size, all.map { it.id }.distinct().size)
        for (r in all) {
            assertTrue(r.id, r.kind == Recipe.STILL || r.kind == Recipe.VIDEO || r.kind == Recipe.EFFECT)
            if (r.kind == Recipe.EFFECT) {
                assertTrue(r.id, r.slot in setOf("blur", "beauty") && r.modes.isNotEmpty() && r.modes.all { it in setOf("photo", "portrait", "video") })
                assertTrue(r.id, r.facing in setOf("", "back", "front"))
            }
            // A recipe without a key to look for would be tried on every phone.
            assertFalse(r.id, r.applies(FakeCaps()))
            for (t in r.sessionTags + r.requestTags + r.stillTags) {
                assertTrue("${r.id} ${t.key}", t.type in setOf("byte", "bool", "int", "long", "float", "double", "string", "byte[]", "int[]", "long[]", "float[]", "auto"))
            }
        }
    }

    @Test
    fun shippedProfilesAreSoundAndDraftsChangeNothing() {
        val dir = java.io.File("src/main/assets/profiles").let { if (it.isDirectory) it else java.io.File("app/src/main/assets/profiles") }
        val files = dir.listFiles()!!.filter { it.name.endsWith(".json") && !it.name.startsWith("_") }
        assertTrue(files.size >= 10)
        val seen = HashSet<String>()
        for (f in files) {
            val o = org.json.JSONObject(f.readText())
            assertTrue(f.name, o.optString("name").isNotEmpty())
            val m = o.getJSONObject("match")
            assertTrue(f.name, m.length() >= 2 && m.optString("manufacturer").isNotEmpty())
            for (k in m.keys()) {
                assertTrue("${f.name} $k", k in setOf("manufacturer", "brand", "model", "device", "product", "hardware"))
                Regex(m.getString(k), RegexOption.IGNORE_CASE)
            }
            // No two profiles for one phone.
            val key = m.optString("manufacturer") + "/" + m.optString("device") + "/" + m.optString("model")
            assertTrue("${f.name} doubles another profile", seen.add(key))
            if (!o.optBoolean("tested", true)) {
                // A draft written without the phone says who it is and nothing that would change a camera.
                for (k in listOf("extraCameraIds", "hideCameraIds", "lensBase", "highRes", "sensor", "disable", "sessionTags", "requestTags", "recipes", "found", "slowMotion")) {
                    assertFalse("${f.name} sets $k without a report", o.has(k))
                }
                assertTrue(f.name, o.optString("notes").contains("report"))
            }
        }
    }

    @Test
    fun anEffectSendsItsKeysAtTheStrengthAsked() {
        val blur = shipped().first { it.id == "xiaomi-video-blur" }
        assertEquals("blur", blur.slot)
        assertEquals(listOf("video"), blur.modes)
        val tags = blur.effectTags(50)
        assertEquals(listOf("xiaomi.bokeh.enabled", "xiaomi.videoBokehParam.back"), tags.map { it.key })
        assertEquals(true, tags[0].value)
        assertEquals(50L, tags[1].value)
        assertEquals("int", tags[1].type)
        // The front camera's key is a float, and the strength is kept inside what the maker takes.
        val front = shipped().first { it.id == "xiaomi-video-blur-front" }.effectTags(250)
        assertEquals("float", front.last().type)
        assertEquals(100.0, front.last().value)
        val beauty = shipped().first { it.id == "xiaomi-beauty" }
        assertEquals(listOf("xiaomi.beauty.skinSmoothRatio"), beauty.effectTags(25).map { it.key })
        assertEquals(25L, beauty.effectTags(25).single().value)
    }

    @Test
    fun klimtGetsTheMediatekAndXiaomiWays() {
        val back = klimt.getValue("0")
        val ids = shipped().filter { it.applies(back) }.map { it.id }.toSet()
        assertEquals(setOf("mtk-hfps", "mtk-remosaic", "xiaomi-ultrapixel", "xiaomi-remosaic", "xiaomi-algo-video-blur", "xiaomi-algo-video-blur-front", "xiaomi-beauty"), ids)
        // The effects it has keys for: blur for the camera's own side only, and skin smoothing.
        val fx = shipped().filter { it.kind == Recipe.EFFECT && it.applies(back) && it.facing != "front" }
        assertEquals(setOf("blur", "beauty"), fx.map { it.slot }.toSet())
        assertEquals("xiaomi-algo-video-blur", fx.first { it.slot == "blur" }.id)
    }

    @Test
    fun klimtTargets() {
        val back = klimt.getValue("0")
        val all = shipped().associateBy { it.id }
        // The camera's own table: 1080p60 is listed anyway, 4K at 60 and 120 are what the hunt has to try.
        val video = all.getValue("mtk-hfps").videoTargets(back)
        assertEquals(listOf(Size(1920, 1080) to 60, Size(3840, 2160) to 60, Size(3840, 2160) to 120), video)
        val open = video.filter { (s, fps) -> !Sizes.listedFps(back, s, fps) }
        assertEquals(listOf(Size(3840, 2160) to 60, Size(3840, 2160) to 120), open)
        // The reported array is the binned one: twice that per side is the 50 MP sensor.
        val top = back.sizes(ImageFormat.JPEG).first().let { it.width.toLong() * it.height }
        assertEquals(listOf(Size(8192, 6144)), all.getValue("xiaomi-ultrapixel").stillTargets(back, top))
        assertEquals(33011, all.getValue("xiaomi-ultrapixel").sessionType)
    }

    @Test
    fun aWonPhotoSizeBecomesTheDefault() {
        val back = klimt.getValue("0")
        val r = shipped().first { it.id == "xiaomi-ultrapixel" }
        val ctx = FakeCtx()
        assertNull(Sizes.plans(ctx, back, Mode.PHOTO).first().recipe)
        back.wins = listOf(Win(r, Size(8192, 6144)))
        try {
            val first = Sizes.plans(ctx, back, Mode.PHOTO).first()
            assertEquals(Size(8192, 6144), first.stillSize)
            assertEquals(r, first.recipe)
            assertEquals(Size(8192, 6144), Sizes.stillChoices(ctx, back, Mode.PHOTO).first())
            // The listed sizes stay as the way back.
            assertTrue(Sizes.plans(ctx, back, Mode.PHOTO).any { it.recipe == null && it.stillSize == Size(4096, 3072) })
            // Not in modes that work on the picture, not when a smaller size is picked, not above the user's limit, not with RAW.
            assertTrue(Sizes.plans(ctx, back, Mode.NIGHT).none { it.recipe != null })
            ctx.prefs[P.photoSize("0")] = "4096x3072"
            assertTrue(Sizes.plans(ctx, back, Mode.PHOTO).none { it.recipe != null })
            ctx.prefs[P.photoSize("0")] = "8192x6144"
            assertNotNull(Sizes.plans(ctx, back, Mode.PHOTO).first().recipe)
            ctx.prefs[P.photoSize("0")] = "auto"
            ctx.prefs[P.limitPhotoMp] = 16
            assertTrue(Sizes.plans(ctx, back, Mode.PHOTO).none { it.recipe != null })
            ctx.prefs[P.limitPhotoMp] = 0
            ctx.prefs[P.raw] = "both"
            assertTrue(Sizes.plans(ctx, back, Mode.PHOTO).none { it.recipe != null })
            ctx.prefs[P.raw] = "off"
            ctx.safe = true
            assertTrue(Sizes.plans(ctx, back, Mode.PHOTO).none { it.recipe != null })
        } finally {
            back.wins = emptyList()
        }
    }

    @Test
    fun hiResBuildsTheSizeItselfWhereTheCameraGivesNoLargerOne() {
        val back = klimt.getValue("0")
        val ctx = FakeCtx(mode = Mode.HIRES)
        // klimt lists 12.6 MP at most: Hi-Res works from full size frames, the photo is twice that per side.
        assertEquals(Size(4096, 3072), Sizes.superFor(ctx, back))
        val plans = Sizes.plans(ctx, back, Mode.HIRES)
        assertEquals(Sizes.SUPER, plans.first().label)
        assertEquals(Size(4096, 3072), plans.first().stackSize)
        assertTrue(plans.last().stillSize == Size(4096, 3072))
        // A real full sensor size, once the feature hunt found one, is better than a built one.
        val r = shipped().first { it.id == "xiaomi-ultrapixel" }
        back.wins = listOf(Win(r, Size(8192, 6144)))
        try {
            assertNull(Sizes.superFor(ctx, back))
            assertEquals(r, Sizes.plans(ctx, back, Mode.HIRES).first().recipe)
        } finally {
            back.wins = emptyList()
        }
        // Not without the native code, not in compatibility mode, not where the camera has the size anyway.
        assertNull(Sizes.superFor(FakeCtx(nativeProc = false), back))
        assertNull(Sizes.superFor(FakeCtx(safe = true), back))
        val full = FakeCaps(
            out = mapOf(ImageFormat.JPEG to listOf("8000x6000", "4000x3000"), ImageFormat.YUV_420_888 to listOf("4000x3000", "1920x1440")),
        )
        assertNull(Sizes.superFor(ctx, full))
        val small = FakeCaps(out = mapOf(ImageFormat.JPEG to listOf("4000x3000"), ImageFormat.YUV_420_888 to listOf("4000x3000", "1920x1440")))
        assertEquals(Size(4000, 3000), Sizes.superFor(ctx, small))
    }

    @Test
    fun aWonFrameRateIsUsedForVideo() {
        val back = klimt.getValue("0")
        val r = shipped().first { it.id == "mtk-hfps" }
        val ctx = FakeCtx(mode = Mode.VIDEO)
        ctx.prefs[P.videoSize("0")] = "3840x2160"
        assertEquals(30, Sizes.plans(ctx, back, Mode.VIDEO).first().video!!.fps)
        back.wins = listOf(Win(r, Size(3840, 2160), 60))
        try {
            val plans = Sizes.plans(ctx, back, Mode.VIDEO)
            assertEquals(60, plans.first().video!!.fps)
            assertEquals(r, plans.first().recipe)
            assertTrue(60 in Sizes.videoRates(ctx, back, Size(3840, 2160)))
            assertTrue("what was found is no trial", 60 !in Sizes.videoTrials(ctx, back, Size(3840, 2160)) && !plans.first().trial)
            // The way back at 30 fps goes without the recipe.
            assertTrue(plans.any { it.video?.fps == 30 && it.recipe == null })
            // 1080p at 60 is listed: no recipe needed there.
            ctx.prefs[P.videoSize("0")] = "1920x1080"
            assertTrue(Sizes.plans(ctx, back, Mode.VIDEO).none { it.recipe != null })
        } finally {
            back.wins = emptyList()
        }
    }
}
