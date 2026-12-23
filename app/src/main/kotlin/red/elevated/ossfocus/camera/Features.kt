package red.elevated.ossfocus.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraMetadata
import red.elevated.ossfocus.profile.Recipe
import red.elevated.ossfocus.settings.P

enum class FeatureState(val label: String) {
    USED("In use"),
    LIMITED("Limited by you"),
    OFF("Switched off"),
    LATER("Not used yet"),
    MAKER("Maker's app only"),
    MISSING("Not on this phone"),
}

class Feature(val name: String, val state: FeatureState, val detail: String = "")

class FeatureGroup(val title: String, val items: List<Feature>)

/**
 * What one camera offers and what the app does with it, in words: the "This phone" page of the settings.
 * Everything here is read from the same answers the planner uses, so the page cannot promise more than is asked for.
 */
object Features {
    /** Every camera of the phone with what it is and how the app gets to it. */
    fun lenses(catalog: CameraCatalog): List<Feature> = listOfNotNull(catalog.back, catalog.front).flatMap { g ->
        g.lenses.map { l ->
            val side = if (g.front) "Front" else "Back"
            val how = when {
                l.reach == Reach.ZOOM && l.behind != null -> "A lens of camera ${l.behind}: zooming reaches it, holding its button down stays on it"
                l.reach == Reach.ZOOM && l.cam.physicalIds.isNotEmpty() -> "Switches between its lenses (cameras ${l.cam.physicalIds.sorted().joinToString()}) as you zoom"
                l.reach == Reach.ZOOM && g.devices.size == 1 -> "The camera of this side"
                l.reach == Reach.ZOOM -> "Reached by zooming"
                l.reach == Reach.MACRO -> "The Macro switch in the menu"
                l.reach == Reach.PICK -> "\"Other cameras\" in the menu"
                l.role == Role.DEPTH -> "Helps the other cameras; gives no pictures of its own"
                l.behind != null -> "A lens of camera ${l.behind} that it uses by itself"
                else -> "Gives no pictures to apps"
            }
            Feature("$side · ${l.title}", if (l.reach == Reach.NONE) FeatureState.MISSING else FeatureState.USED, how)
        }
    }

    private fun mp(area: Long): String = (area / 1e6).let { if (it >= 9.95) "%.0f MP".format(it) else "%.1f MP".format(it) }

    /** What the feature hunt found for this camera, and what it could still try ([known]: every recipe there is). */
    fun hunt(ctx: PlanCtx, c: CamCaps, known: List<Recipe>, ran: Boolean): List<Feature> {
        val out = ArrayList<Feature>()
        for (w in c.wins) {
            val what = if (w.still) "${mp(w.size.area())} photos (${w.size.width}x${w.size.height})" else "${w.size.width}x${w.size.height} at ${w.fps} fps"
            val state = when {
                ctx.safe -> FeatureState.OFF
                w.still && Sizes.stillWin(ctx, c, Mode.PHOTO, any = true)?.size != w.size -> FeatureState.LIMITED
                else -> FeatureState.USED
            }
            out += Feature("Found: $what", state, "The ${w.recipe.maker} way '${w.recipe.id}'" + (if (w.unsure) ", not confirmed" else ", confirmed by the feature hunt"))
        }
        // Effects are switched on by hand, not hunted for: what the phone does with their keys only the eye can tell.
        val fx = known.filter { it.kind == Recipe.EFFECT && it.applies(c) }
        if (fx.isNotEmpty()) {
            out += if (ctx.safe || !ctx.prefs[P.vendorTags]) {
                Feature("Maker's video blur and skin smoothing", FeatureState.OFF, "Needs the makers' own keys: Settings → Device support")
            } else {
                Feature(
                    "Maker's video blur and skin smoothing", FeatureState.USED,
                    fx.map { it.maker + ": " + if (it.slot == "blur") "background blur in video" else "skin smoothing" }.distinct().joinToString("; ") +
                        ". Switched on from the menu; the keys are sent, what the phone does with them is its own",
                )
            }
        }
        val open = known.filter { r -> r.kind != Recipe.EFFECT && r.applies(c) && c.wins.none { it.recipe.id == r.id } }
        if (open.isNotEmpty()) {
            out += if (ran) Feature("Tried without success", FeatureState.MAKER, open.joinToString { it.title })
            else Feature("Not tried yet", FeatureState.LATER, open.joinToString { it.title } + ". Run the feature hunt in Fine-tune.")
        }
        return out
    }

    fun camera(ctx: PlanCtx, c: CamCaps): List<Feature> {
        val out = ArrayList<Feature>()
        val prefs = ctx.prefs

        // ---- Photo
        val used = Sizes.still(ctx, c, ImageFormat.JPEG, false, Mode.PHOTO)
        val normal = c.sizes(ImageFormat.JPEG)
        val full = if (ctx.sdk >= 31) c.maxResSizes(ImageFormat.JPEG) else emptyList()
        val largest = (normal + full).maxByOrNull { it.area() }
        if (used != null && largest != null) {
            val text = "${mp(used.size.area())} (${used.size.width}x${used.size.height})"
            when {
                used.size.area() >= largest.area() * 95 / 100 ->
                    out += Feature("Photo size", FeatureState.USED, text + if (used.maxRes) ", the full sensor read-out" else ", the largest this camera gives")
                ctx.safe -> out += Feature("Photo size", FeatureState.LIMITED, "$text of ${mp(largest.area())}: compatibility mode keeps to the binned size")
                prefs[P.photoSize(c.id)] != "auto" -> out += Feature("Photo size", FeatureState.LIMITED, "$text of ${mp(largest.area())}: the size you picked")
                prefs[P.limitPhotoMp] > 0 && used.size.area() < largest.area() && prefs[P.photoPriority] != "processing" ->
                    out += Feature("Photo size", FeatureState.LIMITED, "$text of ${mp(largest.area())}: your limit of ${prefs[P.limitPhotoMp]} MP")
                prefs[P.photoPriority] == "processing" ->
                    out += Feature("Photo size", FeatureState.LIMITED, "$text of ${mp(largest.area())}: processing comes first, the full sensor has its own mode")
                else -> out += Feature("Photo size", FeatureState.USED, "$text, the largest with this aspect ratio (${mp(largest.area())} in another shape)")
            }
        }
        Sizes.superFor(ctx, c)?.let { input ->
            val n = prefs[P.superFrames].coerceIn(2, 12)
            val big = "${mp(input.area() * 4)} (${input.width * 2}x${input.height * 2})"
            val why = if (Sizes.superIsSensor(ctx, c, input)) "the sensor's real pixel count, which the camera does not hand out" else "twice the camera's largest size"
            out += Feature("Hi-Res", FeatureState.USED, "$big, $why: built by the app from $n hand-held frames")
        }
        val rawSizes = c.sizes(ImageFormat.RAW_SENSOR) + full.let { if (ctx.sdk >= 31) c.maxResSizes(ImageFormat.RAW_SENSOR) else emptyList() }
        out += when {
            !c.rawCapable || rawSizes.isEmpty() -> Feature("RAW (DNG)", FeatureState.MISSING)
            prefs[P.raw] == "off" -> Feature("RAW (DNG)", FeatureState.OFF, "Up to ${mp(rawSizes.maxOf { it.area() })}; switch it on with the RAW button")
            else -> Feature("RAW (DNG)", FeatureState.USED, "Up to ${mp(rawSizes.maxOf { it.area() })}")
        }
        out += when {
            !Sizes.ultraHdrListed(ctx, c) -> Feature("Ultra HDR photos", if (ctx.safe && c.sizes(Sizes.JPEG_R).isNotEmpty()) FeatureState.LIMITED else FeatureState.MISSING, if (ctx.safe) "Not in compatibility mode" else "")
            !prefs[P.ultraHdr] -> Feature("Ultra HDR photos", FeatureState.OFF)
            prefs[P.photoFormat] == "heic" -> Feature("Ultra HDR photos", FeatureState.OFF, "Photos are saved as HEIC")
            prefs[P.look] != "none" || prefs[P.watermark] != "off" -> Feature("Ultra HDR photos", FeatureState.OFF, "Not together with a look or a watermark")
            else -> Feature("Ultra HDR photos", FeatureState.USED, "JPEG with the HDR part added, shown brighter on HDR screens")
        }
        if (ctx.sdk >= 29 && c.sizes(ImageFormat.HEIC).isNotEmpty()) {
            out += Feature("HEIC photos", if (prefs[P.photoFormat] == "heic") FeatureState.USED else FeatureState.OFF, if (prefs[P.photoFormat] == "heic") "" else "JPEG is the format; HEIC is in Settings, Photo")
        }
        out += when {
            !ctx.nativeProc || c.sizes(ImageFormat.YUV_420_888).isEmpty() -> Feature("PNG photos (lossless)", FeatureState.MISSING, "This camera hands out no uncompressed picture")
            ctx.lossless -> Feature("PNG photos (lossless)", FeatureState.USED, "The picture before anything is compressed, at the largest ordinary size; what the phone only gives as a JPEG stays one")
            else -> Feature("PNG photos (lossless)", FeatureState.OFF, "JPEG is the format; PNG is in Settings, Photo")
        }
        val own = Sizes.sceneHdr(ctx, c)
        val bracket = Sizes.hdrPossible(ctx, c)
        out += when {
            !own && !bracket -> Feature("HDR photos", FeatureState.MISSING)
            prefs[P.hdrMode] == "off" -> Feature("HDR photos", FeatureState.OFF)
            prefs[P.hdrMode] == "on" && bracket -> Feature("HDR photos", FeatureState.USED, "Three exposures merged by OSS Focus")
            own && prefs[P.hdrMode] == "auto" -> Feature("HDR photos", FeatureState.USED, "The phone's own HDR" + if (bracket) "; the app's three exposures can be picked instead" else "")
            else -> Feature("HDR photos", FeatureState.OFF, "The camera has no HDR of its own; three exposures merged by the app can be switched on")
        }

        // ---- The maker's processing
        val listed = if (ctx.sdk >= 31) c.extensions() else emptySet()
        val ext = Sizes.extensionsOf(ctx, c)
        fun extension(id: Int, name: String, usedBy: String?) {
            out += when {
                id !in listed -> Feature(name, FeatureState.MISSING)
                id !in ext -> Feature(name, FeatureState.OFF, "The phone maker's processing is switched off")
                usedBy != null -> Feature(name, FeatureState.USED, usedBy)
                else -> Feature(name, FeatureState.LATER, "The phone offers it; OSS Focus does not use it yet")
            }
        }
        extension(CameraExtensionCharacteristics.EXTENSION_NIGHT, "Maker's night mode", if (prefs[P.nightEngine] == "stack") null else "Night mode")
        extension(CameraExtensionCharacteristics.EXTENSION_BOKEH, "Maker's background blur", "Portrait mode")
        // Photo goes through these when "Processing" says so; "Automatic" only where nothing is lost by it.
        val now = Sizes.photoExtension(ctx, c, Mode.PHOTO)
        fun inPhoto(id: Int, key: String) = when {
            now == id -> "Photo mode"
            prefs[P.photoEngine] == key -> "Photo mode, where the zoom allows it and RAW is off"
            else -> null
        }
        fun offered(id: Int, name: String, key: String) {
            val used = inPhoto(id, key)
            if (id in ext && used == null) out += Feature(name, FeatureState.OFF, "Photo → Processing switches it on; without RAW, burst and Ultra HDR, and on most phones only on the main lens")
            else extension(id, name, used)
        }
        offered(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC, "Maker's automatic scene processing", "phone")
        offered(CameraExtensionCharacteristics.EXTENSION_HDR, "Maker's HDR", "phone-hdr")
        offered(CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH, "Maker's face retouch", "phone-retouch")

        // ---- Video
        val sizes = c.recorderSizes()
        val v = Sizes.video(ctx, c)
        if (v != null) {
            val top = sizes.maxBy { it.area() }
            val fps = Sizes.videoRate(ctx, c, v)
            val text = "${v.width}x${v.height} at $fps fps"
            val best = sizes.maxOf { s -> Sizes.RATES.lastOrNull { Sizes.fpsOk(c, s, it) } ?: 30 }
            val fastest = sizes.first { s -> (Sizes.RATES.lastOrNull { Sizes.fpsOk(c, s, it) } ?: 30) == best }
            val rates = if (best > fps) "; $best fps up to ${fastest.width}x${fastest.height}" else ""
            val limited = ctx.safe || prefs[P.limitVideoWidth] in 1 until top.width || prefs[P.limitFps] in 1 until best ||
                prefs[P.videoSize(c.id)] != "auto" || prefs[P.videoFps] != 0
            out += Feature(
                "Video size and frame rate", if (limited && (v.area() < top.area() * 6 / 10 || fps < Sizes.topRate(ctx, c, v))) FeatureState.LIMITED else FeatureState.USED,
                text + rates + if (top.area() > v.area() * 11 / 10) "; largest listed ${top.width}x${top.height}" else "",
            )
            val hevc = ctx.encoders.hevc(v, fps)
            out += when {
                !hevc -> Feature("HEVC video", FeatureState.MISSING, "No hardware encoder for this size: H.264 is used")
                prefs[P.videoCodec] == "h264" || ctx.safe -> Feature("HEVC video", FeatureState.OFF, "H.264 is used")
                else -> Feature("HEVC video", FeatureState.USED, "Smaller files at the same quality")
            }
            val formats = Sizes.hdrFormats(ctx, c, v, fps)
            val now = Sizes.hdrFor(ctx, c, v, fps)
            val names = formats.joinToString(", ") { Hdr.name(it) }
            out += when {
                formats.isEmpty() -> Feature("10-bit HDR video", FeatureState.MISSING, if (c.tenBit) "No 10-bit encoder for this size" else "")
                now == null -> Feature("10-bit HDR video", FeatureState.OFF, "To be had: $names")
                else -> Feature("10-bit HDR video", FeatureState.USED, Hdr.name(now) + if (formats.size > 1) "; to be had: $names" else "")
            }
            val lost = c.dynamicRanges.map { Hdr.name(it) }.filter { it.isNotEmpty() }.distinct() - formats.map { Hdr.name(it) }.toSet()
            if (lost.isNotEmpty() && c.tenBit) out += Feature(lost.joinToString(", ") + " video", FeatureState.MISSING, "The camera lists it; the phone has no encoder for it at this size")
        } else {
            out += Feature("Video", FeatureState.MISSING)
        }
        val preview = c.eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) && ctx.sdk >= 33
        val eis = c.eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        val ois = c.oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val kinds = listOfNotNull("optical".takeIf { ois }, "electronic".takeIf { eis }, "with a steady viewfinder up to 1920x1440".takeIf { preview })
        out += when {
            kinds.isEmpty() -> Feature("Video stabilisation", FeatureState.MISSING)
            prefs[P.videoStab] == "off" -> Feature("Video stabilisation", FeatureState.OFF, kinds.joinToString(", "))
            else -> Feature("Video stabilisation", FeatureState.USED, kinds.joinToString(", "))
        }
        val hs = Sizes.highSpeedOptions(c).filter { it.third }
        out += if (c.highSpeedCapable && hs.isNotEmpty()) {
            Feature("Slow motion", FeatureState.USED, hs.map { "${it.first.height}p at ${it.second}" }.distinct().joinToString(", ") + " fps")
        } else {
            Feature("Slow motion", FeatureState.MISSING)
        }
        out += when {
            c.faceModes.none { it != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF } -> Feature("Face detection", FeatureState.MISSING)
            !prefs[P.faces] || ctx.safe -> Feature("Face detection", FeatureState.OFF)
            else -> Feature(
                "Face detection", FeatureState.USED,
                if (c.faceModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL)) "Faces and eyes are marked" else "Faces are marked; this camera does not tell the eyes",
            )
        }
        // What only the phone itself can say (not in a report read on a PC).
        (c as? CamInfo)?.let { info ->
            out += when {
                ImageFormat.JPEG !in info.p3Formats || ImageFormat.PRIVATE !in info.p3Formats -> Feature("Wide colour photos (Display P3)", FeatureState.MISSING)
                !prefs[P.wideColor] || ctx.safe -> Feature("Wide colour photos (Display P3)", FeatureState.OFF)
                else -> Feature("Wide colour photos (Display P3)", FeatureState.USED, "Where the camera's own file is saved; not for photos the app merges from several frames")
            }
            out += when {
                ctx.safe -> Feature("Horizon lock and auto framing", FeatureState.OFF, "Off in compatibility mode")
                prefs[P.horizonLock] == "off" && !prefs[P.autoFrame] -> Feature(
                    "Horizon lock and auto framing", FeatureState.OFF,
                    "The app cuts a level, or followed, picture from a larger stream" + (if (info.faceModes.any { it != 0 }) "" else "; this camera reports no faces to follow") +
                        ". Settings → Video",
                )
                else -> Feature(
                    "Horizon lock and auto framing", FeatureState.USED,
                    listOfNotNull("horizon held level".takeIf { prefs[P.horizonLock] != "off" }, "faces followed".takeIf { prefs[P.autoFrame] }).joinToString(", ") +
                        "; standard range, recorded at half the stream's size",
                )
            }
            out += when {
                !ctx.nativeProc -> Feature("Motion photos", FeatureState.MISSING, "The app's own picture code is not loaded")
                ctx.safe -> Feature("Motion photos", FeatureState.OFF, "Off in compatibility mode")
                !prefs[P.motionPhoto] -> Feature("Motion photos", FeatureState.OFF, "The clip round a photo, from the small picture stream every camera has; Settings → Photo")
                else -> Feature("Motion photos", FeatureState.USED, "A silent clip of up to three seconds behind the JPEG")
            }
            out += when {
                info.maxAfRegions <= 0 && info.maxAeRegions <= 0 -> Feature("Focus that follows what you tap", FeatureState.MISSING, "The camera takes no focus or exposure spot")
                ctx.safe || !prefs[P.trackFocus] -> Feature("Focus that follows what you tap", FeatureState.OFF, "Settings → Viewfinder")
                else -> Feature("Focus that follows what you tap", FeatureState.USED, "The tapped thing is followed in the viewfinder's picture; press and hold locks the spot instead")
            }
            out += when {
                !info.manualPost -> Feature("Shadows and warmth sliders", FeatureState.MISSING, "The camera takes no tone curve or colour gains from an app")
                ctx.safe -> Feature("Shadows and warmth sliders", FeatureState.OFF, "Off in compatibility mode")
                else -> Feature(
                    "Shadows and warmth sliders", FeatureState.USED,
                    listOfNotNull("shadows".takeIf { info.curvePoints >= 8 }, "warmth".takeIf { CameraMetadata.CONTROL_AWB_MODE_OFF in info.awbModes }).joinToString(" and ") +
                        ", beside brightness; not with the phone maker's processing",
                )
            }
            out += when {
                !ctx.nativeProc || !c.manualSensor || c.maxExposureNs < Astro.SECOND ->
                    Feature("Stars (minutes of light)", FeatureState.MISSING, "Needs exposures of a second or more, set by the app")
                ctx.safe -> Feature("Stars (minutes of light)", FeatureState.OFF, "Off in compatibility mode")
                prefs[P.astro] -> Feature(
                    "Stars (minutes of light)", FeatureState.USED,
                    "Night: ${Astro.name(prefs[P.astroSeconds])} of exposures up to ${"%.0f".format(Astro.longest(0f, c.maxExposureNs) / 1e9)} s each, laid on each other",
                )
                else -> Feature("Stars (minutes of light)", FeatureState.OFF, "Night → Stars in the menu; the phone has to stand still")
            }
            out += when {
                !ctx.nativeProc -> Feature("Photo Sphere, wide angle, fisheye", FeatureState.MISSING, "Needs the app's own processing")
                !ctx.panoSensor -> Feature("Photo Sphere, wide angle, fisheye", FeatureState.MISSING, "No gyroscope: Panorama is a sweep to one side, put together from the picture alone")
                ctx.safe -> Feature("Photo Sphere, wide angle, fisheye", FeatureState.OFF, "Off in compatibility mode, which keeps to the plain sweep")
                else -> Feature("Photo Sphere, wide angle, fisheye", FeatureState.USED, "In Panorama; sweeps go to any side. Frames are placed by the rotation sensor")
            }
            out += when {
                !info.hasFlash -> Feature("Torch in steps", FeatureState.MISSING, "No flash on this camera")
                info.torchMax > 1 -> Feature("Torch in steps", if (prefs[P.torchLevel] > 0) FeatureState.USED else FeatureState.OFF, "${info.torchMax} steps; set while the torch is on")
                else -> Feature("Torch in steps", FeatureState.MISSING, "This phone's torch is only on or off for other apps")
            }
            out += when {
                !info.lowLightBoost -> Feature("Low light boost", FeatureState.MISSING)
                prefs[P.lowLight] -> Feature("Low light boost", FeatureState.USED, "Brightens a dark viewfinder and video; the frame rate may drop")
                else -> Feature("Low light boost", FeatureState.OFF, "In the menu of Photo and Video")
            }
            out += when {
                info.curvePoints < 8 || !info.manualPost -> Feature("Flat picture for grading", FeatureState.MISSING, "The camera takes no tone curve from an app")
                prefs[P.videoProfile] == "flat" -> Feature("Flat picture for grading", FeatureState.USED, "Pro video, 8-bit")
                else -> Feature("Flat picture for grading", FeatureState.OFF, "Pro video → Picture profile")
            }
        }
        return out
    }
}
