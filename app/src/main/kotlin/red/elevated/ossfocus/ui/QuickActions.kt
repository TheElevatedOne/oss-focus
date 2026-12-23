package red.elevated.ossfocus.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.BrandingWatermark
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Crop169
import androidx.compose.material.icons.filled.FilterCenterFocus
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HdrAuto
import androidx.compose.material.icons.filled.HdrOff
import androidx.compose.material.icons.filled.HdrOn
import androidx.compose.material.icons.filled.HdrPlus
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material.icons.filled.Tonality
import androidx.compose.material.icons.filled.LocalFlorist
import androidx.compose.material.icons.filled.PhotoSizeSelectLarge
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.RawOff
import androidx.compose.material.icons.filled.RawOn
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.ShutterSpeed
import androidx.compose.material.icons.filled.SlowMotionVideo
import androidx.compose.material.icons.filled.BlurLinear
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.BurstMode
import androidx.compose.material.icons.filled.CenterFocusWeak
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MotionPhotosOn
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Texture
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VideoStable
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.ui.graphics.vector.ImageVector
import red.elevated.ossfocus.camera.CamState
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.Mode
import red.elevated.ossfocus.settings.BoolPref
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import red.elevated.ossfocus.settings.StrPref

/**
 * One switch or value the user reaches from the camera screen. Each one lives on the left or the right side of
 * the top bar or in the menu behind the bar's arrow; the user decides which (long press, or the menu's Edit).
 *
 * @param end on the bar it shows its value as text and starts out on the right side; the others are icons
 * @param families the kinds of mode it belongs to: p photo, r pro, v video
 */
class QuickDef(val id: String, val name: String, val icon: ImageVector, val end: Boolean, val families: String)

/** A [QuickDef] as it stands right now. */
class QuickAction(
    val def: QuickDef,
    val icon: ImageVector = def.icon,
    /** The value in words, for the second line of the menu tile. */
    val value: String? = null,
    /** The value as a few characters for the bar. */
    val text: String? = null,
    val active: Boolean = false,
    val enabled: Boolean = true,
    /** Opens this page of the menu. */
    val page: String? = null,
    /** Choices as value to label, with [current] picked; [onPick] takes the new value. */
    val options: List<Pair<String, String>>? = null,
    val current: String? = null,
    val onPick: ((String) -> Unit)? = null,
    /** A plain press: switch, or step to the next value. On the bar it comes before [page]. */
    val onTap: (() -> Unit)? = null,
    /** Shown on the bar while it is on even when it lives in the menu, so that it cannot be forgotten. */
    val remind: Boolean = false,
)

object QuickActions {
    val defs: List<QuickDef> = listOf(
        QuickDef("flash", "Flash", Icons.Filled.FlashOn, false, "prv"),
        QuickDef("hdr", "HDR", Icons.Filled.HdrOn, false, "p"),
        QuickDef("engine", "Processing", Icons.Filled.AutoAwesome, true, "p"),
        QuickDef("timer", "Timer", Icons.Filled.Timer, false, "pr"),
        QuickDef("size", "Photo size", Icons.Filled.PhotoSizeSelectLarge, true, "pr"),
        QuickDef("aspect", "Aspect ratio", Icons.Filled.AspectRatio, true, "pr"),
        QuickDef("raw", "RAW", Icons.Filled.RawOn, true, "pr"),
        QuickDef("ultrahdr", "Ultra HDR", Icons.Filled.HdrPlus, false, "pr"),
        QuickDef("snap", "Zone focus", Icons.Filled.FilterCenterFocus, true, "p"),
        QuickDef("stab", "Steady video", Icons.Filled.VideoStable, false, "v"),
        QuickDef("vhdr", "HDR video", Icons.Filled.HdrOn, false, "v"),
        QuickDef("torchlevel", "Light strength", Icons.Filled.Highlight, true, "prv"),
        QuickDef("lowlight", "Low light", Icons.Filled.Nightlight, false, "pv"),
        QuickDef("astro", "Stars", Icons.Filled.Star, false, "p"),
        QuickDef("motion", "Motion photo", Icons.Filled.MotionPhotosOn, false, "p"),
        QuickDef("tilt", "Tilt-shift", Icons.Filled.BlurLinear, false, "p"),
        QuickDef("bestof", "Sharpest of 3", Icons.Filled.BurstMode, false, "p"),
        QuickDef("profile", "Picture profile", Icons.Filled.Tonality, true, "v"),
        QuickDef("shape", "Video shape", Icons.Filled.Crop169, true, "v"),
        QuickDef("vsize", "Video size", Icons.Filled.Videocam, true, "v"),
        QuickDef("fps", "Frame rate", Icons.Filled.Speed, true, "v"),
        QuickDef("speed", "Time-lapse speed", Icons.Filled.ShutterSpeed, true, "v"),
        QuickDef("slow", "Slow motion rate", Icons.Filled.SlowMotionVideo, true, "v"),
        QuickDef("metering", "Metering", Icons.Filled.CenterFocusStrong, false, "pr"),
        QuickDef("zebra", "Zebra stripes", Icons.Filled.Texture, false, "r"),
        QuickDef("peaking", "Focus peaking", Icons.Filled.FilterCenterFocus, false, "r"),
        QuickDef("histogram", "Histogram", Icons.Filled.BarChart, false, "rv"),
        QuickDef("waveform", "Waveform", Icons.Filled.GraphicEq, false, "rv"),
        QuickDef("clap", "Sound shutter", Icons.Filled.Hearing, false, "p"),
        QuickDef("screenoff", "Screen off", Icons.Filled.VisibilityOff, false, "v"),
        QuickDef("horizon", "Horizon lock", Icons.Filled.ScreenRotation, false, "v"),
        QuickDef("fxblur", "Background blur", Icons.Filled.BlurOn, false, "v"),
        QuickDef("fxbeauty", "Beautify", Icons.Filled.Face, false, "pv"),
        QuickDef("autoframe", "Auto framing", Icons.Filled.CenterFocusWeak, false, "v"),
        QuickDef("floatshutter", "Movable shutter", Icons.Filled.RadioButtonChecked, false, "prv"),
        QuickDef("timed", "Timed burst", Icons.Filled.BurstMode, false, "pr"),
        QuickDef("interval", "Intervalometer", Icons.Filled.Repeat, false, "pr"),
        QuickDef("watermark", "Watermark", Icons.Filled.BrandingWatermark, false, "pr"),
        QuickDef("macro", "Macro", Icons.Filled.LocalFlorist, false, "pr"),
        QuickDef("cameras", "Other cameras", Icons.Filled.Camera, true, "prv"),
        QuickDef("dualsource", "Second picture", Icons.Filled.Cameraswitch, true, "v"),
        QuickDef("duallayout", "Dual layout", Icons.Filled.PictureInPicture, true, "v"),
        QuickDef("dualswap", "Swap pictures", Icons.Filled.SwapVert, false, "v"),
        QuickDef("dualcorner", "Move small picture", Icons.Filled.OpenWith, false, "v"),
        QuickDef("alllenses", "All lenses", Icons.Filled.Collections, false, "p"),
        QuickDef("teleprompter", "Teleprompter", Icons.Filled.Subtitles, false, "v"),
        QuickDef("grid", "Grid", Icons.Filled.GridOn, false, "prv"),
        QuickDef("level", "Level", Icons.Filled.Straighten, false, "prv"),
        QuickDef("qr", "QR scanner", Icons.Filled.QrCodeScanner, false, "pr"),
    )
    private val byId = defs.associateBy { it.id }

    /** p photo, r pro, v video: the three sets of placements. */
    fun family(mode: Mode): Char = when {
        mode == Mode.PRO -> 'r'
        mode.video -> 'v'
        else -> 'p'
    }

    fun familyName(f: Char) = when (f) {
        'r' -> "Pro"
        'v' -> "Video"
        else -> "Photo"
    }

    private fun pref(f: Char): StrPref = when (f) {
        'r' -> P.quickBarPro
        'v' -> P.quickBarVideo
        else -> P.quickBarPhoto
    }

    /** The ids on the left and on the right side of the top bar of this kind of mode, in the user's order. */
    fun sides(prefs: Prefs, f: Char): Pair<List<String>, List<String>> {
        val raw = prefs[pref(f)]
        fun ids(s: String) = s.split(',').map { it.trim() }.filter { id -> byId[id]?.families?.contains(f) == true }.distinct()
        if ('|' !in raw) {
            // One list: every item on the side of its kind.
            val all = ids(raw)
            return all.filter { !byId.getValue(it).end } to all.filter { byId.getValue(it).end }
        }
        val left = ids(raw.substringBefore('|'))
        return left to ids(raw.substringAfter('|')).filter { it !in left }
    }

    /** Everything on the top bar, both sides. */
    fun bar(prefs: Prefs, f: Char): List<String> = sides(prefs, f).let { it.first + it.second }

    fun setSides(prefs: Prefs, f: Char, left: List<String>, right: List<String>) {
        prefs[pref(f)] = left.joinToString(",") + "|" + right.joinToString(",")
    }

    fun resetBar(prefs: Prefs, f: Char) {
        prefs[pref(f)] = pref(f).def
    }

    fun megapixels(wxh: String): String {
        val w = wxh.substringBefore('x').toLongOrNull() ?: return wxh
        val h = wxh.substringAfter('x').substringBefore('@').toLongOrNull() ?: return wxh
        val mp = w * h / 1e6
        return if (mp >= 9.95) "%.0f MP".format(mp) else "%.1f MP".format(mp)
    }

    private const val TIMED = "timed"
    private const val INTERVAL = "interval"

    /** Everything the current mode and camera offer, in the order of the menu. */
    /**
     * What the top bar and the menu hold. While Night is on by itself the list is Photo's, so that nothing jumps
     * about when it gets dark; what Night cannot do stays where it is, greyed.
     */
    fun build(st: CamState, prefs: Prefs, cam: CameraController): List<QuickAction> {
        if (st.tab == st.mode) {
            return list(st, prefs, cam).also {
                if (st.mode == Mode.PHOTO && st.ready) {
                    photoKept = it
                    photoCam = st.camId
                }
            }
        }
        val now = list(st, prefs, cam).associateBy { it.def.id }
        // What Photo showed on this camera a moment ago; before it has been seen, what it would show as far as that can be told now.
        val photo = photoKept.takeIf { photoCam == st.camId && it.isNotEmpty() } ?: list(st.copy(mode = st.tab, nightAuto = false), prefs, cam)
        return photo.map { a ->
            now[a.def.id] ?: QuickAction(a.def, a.icon, a.value, a.text, active = false, enabled = false, remind = false)
        }
    }

    /** Photo's own list as last shown, and the camera it was for: the layout Night keeps while it is on by itself. */
    private var photoKept: List<QuickAction> = emptyList()
    private var photoCam = ""

    private fun list(st: CamState, prefs: Prefs, cam: CameraController): List<QuickAction> {
        val out = ArrayList<QuickAction>()
        val photo = !st.mode.video
        val idle = !st.recording
        val single = st.mode != Mode.LONGEXP && st.mode != Mode.PANORAMA
        fun def(id: String) = byId.getValue(id)
        fun toggle(id: String, p: BoolPref, enabled: Boolean = true) {
            val on = prefs[p]
            out += QuickAction(def(id), active = on, enabled = enabled, value = if (on) "On" else null, onTap = { prefs[p] = !on })
        }

        // Flash: off, automatic, on, torch. The front camera lights the screen instead.
        run {
            val flash = prefs[P.flash]
            val available = st.hasFlash || (st.front && photo)
            val order = when {
                !st.hasFlash -> listOf("off", "on")
                photo -> listOf("off", "auto", "on", "torch")
                else -> listOf("off", "torch")
            }
            out += QuickAction(
                def("flash"),
                icon = when (flash) {
                    "auto" -> Icons.Filled.FlashAuto
                    "on" -> Icons.Filled.FlashOn
                    "torch" -> Icons.Filled.Highlight
                    else -> Icons.Filled.FlashOff
                },
                value = when (flash) {
                    "auto" -> "Auto"
                    "on" -> "On"
                    "torch" -> "Torch"
                    else -> null
                },
                active = flash != "off" && available, enabled = available,
                onTap = { prefs[P.flash] = order[(order.indexOf(flash) + 1).mod(order.size)] },
            )
        }
        // The phone's own processing or the app's: what Photo goes through.
        if (st.mode == Mode.PHOTO && st.engines.isNotEmpty()) {
            val phone = st.vendor >= 0
            out += QuickAction(
                def("engine"), value = if (phone) "The phone's own" else "The app's own", text = if (phone) "Phone" else "App", active = phone,
                options = st.engines, current = prefs[P.photoEngine].let { k -> if (st.engines.any { it.first == k }) k else "auto" },
                onPick = { prefs[P.photoEngine] = it },
            )
        }
        // HDR and Ultra HDR are the app's; the maker's processing decides about its own.
        if (st.hdrAvailable && st.vendor < 0) {
            // auto: the phone's own HDR. on: three exposures merged by the app.
            val order = listOfNotNull("auto".takeIf { st.hdrOwn }, "on".takeIf { st.hdrBracket }, "off")
            val cur = prefs[P.hdrMode].let { if (it in order) it else "off" }
            out += QuickAction(
                def("hdr"),
                icon = when (cur) {
                    "auto" -> Icons.Filled.HdrAuto
                    "on" -> Icons.Filled.HdrOn
                    else -> Icons.Filled.HdrOff
                },
                value = when (cur) {
                    "auto" -> "Phone's own"
                    "on" -> "3 exposures"
                    else -> null
                },
                active = cur != "off", onTap = { prefs[P.hdrMode] = order[(order.indexOf(cur) + 1).mod(order.size)] },
            )
        }
        if (photo) {
            val t = prefs[P.timer]
            out += QuickAction(
                def("timer"), value = if (t > 0) "$t s" else null, text = if (t > 0) "${t}s" else null, active = t > 0, remind = true,
                onTap = {
                    prefs[P.timer] = when (t) {
                        0 -> 3
                        3 -> 5
                        5 -> 10
                        else -> 0
                    }
                },
            )
        }
        if (photo && st.photoSizes.size > 1) {
            val key = P.photoSize(st.camId)
            val picked = prefs[key].removeSuffix("@max")
            out += QuickAction(
                def("size"), value = megapixels(st.photoSize), text = megapixels(st.photoSize).removeSuffix(" MP") + "MP",
                active = picked != "auto" && picked in st.photoSizes && picked != st.photoSizes.first(),
                options = listOf("auto" to "Largest") + st.photoSizes.map { it to megapixels(it) },
                current = if (picked in st.photoSizes) picked else "auto", onPick = { prefs[key] = it },
            )
        }
        if (photo && st.aspects.size > 1 && st.mode != Mode.HIRES && st.mode != Mode.PANORAMA) {
            val name = if (st.aspect == "full") st.aspectFull else st.aspect
            out += QuickAction(
                def("aspect"), value = name, text = name, page = "aspect",
                onTap = { prefs[P.aspect] = st.aspects[(st.aspects.indexOf(st.aspect) + 1).mod(st.aspects.size)] },
            )
        }
        if (st.rawAvailable) {
            val raw = prefs[P.raw]
            out += QuickAction(
                def("raw"), icon = if (raw == "off") Icons.Filled.RawOff else Icons.Filled.RawOn,
                value = when (raw) {
                    "both" -> "RAW + JPEG"
                    "only" -> "RAW only"
                    else -> null
                },
                text = when (raw) {
                    "both" -> "RAW+JPG"
                    "only" -> "RAW"
                    else -> when (prefs[P.photoFormat]) {
                        "png" -> "PNG"
                        "heic" -> "HEIC"
                        else -> "JPG"
                    }
                },
                active = raw != "off",
                onTap = {
                    prefs[P.raw] = when (raw) {
                        "off" -> "both"
                        "both" -> "only"
                        else -> "off"
                    }
                },
            )
        }
        if (st.ultraHdrAvailable && st.vendor < 0) toggle("ultrahdr", P.ultraHdr)
        if (st.mode == Mode.STREET && st.minFocus > 0f) {
            val snap = prefs[P.streetSnap]
            out += QuickAction(def("snap"), value = if (snap) "Snap" else "Autofocus", text = if (snap) "SNAP" else "AF", active = snap, onTap = { prefs[P.streetSnap] = !snap })
        }
        if ((st.mode == Mode.VIDEO || st.mode == Mode.TIMELAPSE) && st.stabAvailable) {
            val on = prefs[P.videoStab] != "off"
            out += QuickAction(def("stab"), active = on, value = if (on) "On" else null, onTap = { prefs[P.videoStab] = if (on) "off" else P.videoStab.def })
        }
        if (st.mode == Mode.VIDEO) {
            if (st.videoHdrAvailable && st.videoHdrFormats.size < 2) toggle("vhdr", P.videoHdr, idle)
            if (st.videoHdrAvailable && st.videoHdrFormats.size >= 2) {
                val on = prefs[P.videoHdr]
                val name = st.videoHdrFormats.firstOrNull { it.first == st.videoHdrFormat }?.second
                out += QuickAction(
                    def("vhdr"), active = on, enabled = idle, value = if (on) name else "Off",
                    options = listOf("off" to "Off") + st.videoHdrFormats, current = if (on) st.videoHdrFormat else "off",
                    onPick = { k ->
                        if (k == "off") {
                            prefs[P.videoHdr] = false
                        } else {
                            // The format first: while HDR is off it changes nothing yet.
                            if (prefs[P.videoHdrFormat] != k) prefs[P.videoHdrFormat] = k
                            if (!prefs[P.videoHdr]) prefs[P.videoHdr] = true
                        }
                    },
                )
            }
            out += QuickAction(
                def("shape"), value = if (is43(st.videoSize)) "4:3" else "16:9", text = if (is43(st.videoSize)) "4:3" else "16:9", enabled = idle,
                onTap = { cam.toggleVideoAspect() },
            )
        }
        if ((st.mode == Mode.VIDEO || st.mode == Mode.TIMELAPSE) && st.videoSizes.size > 1) {
            val key = P.videoSize(st.camId)
            out += QuickAction(
                def("vsize"), value = sizeLabel(st.videoSize), text = sizeLabel(st.videoSize), enabled = idle,
                options = listOf("auto" to "Largest") + st.videoSizes.map { it to sizeLabel(it) },
                current = prefs[key].let { if (it in st.videoSizes) it else "auto" }, onPick = { prefs[key] = it },
            )
        }
        if (st.mode == Mode.VIDEO && st.videoRates.size > 1) {
            out += QuickAction(
                def("fps"), value = "${st.videoRate} fps", text = st.videoRate.toString(), enabled = idle,
                // A rate the camera does not list and this phone has not shown yet: picking it tries it out.
                options = listOf("0" to "Highest") + st.videoRates.map { it.toString() to if (it in st.videoTrials) "$it (try)" else it.toString() },
                current = prefs[P.videoFps].let { if (it in st.videoRates) it.toString() else "0" }, onPick = { prefs[P.videoFps] = it.toInt() },
            )
        }
        if (st.mode == Mode.TIMELAPSE) {
            val sp = prefs[P.timelapseSpeed]
            out += QuickAction(
                def("speed"), value = "$sp×", text = "$sp×", enabled = idle,
                options = listOf(5, 10, 30, 60, 120, 300).map { it.toString() to "$it×" }, current = sp.toString(),
                onPick = { prefs[P.timelapseSpeed] = it.toInt() },
            )
        }
        if (st.mode == Mode.SLOWMO && st.slowOptions.isNotEmpty()) {
            out += QuickAction(
                def("slow"), value = slowLabel(st.slowCurrent), text = slowLabel(st.slowCurrent), enabled = idle,
                options = (listOf("auto") + st.slowOptions).map { it to slowLabel(it) }, current = prefs[P.slowmoChoice],
                onPick = { prefs[P.slowmoChoice] = it },
            )
        }
        // Night → Stars: minutes of long exposures from a phone that stands still.
        if (st.astroAvailable) {
            val secs = prefs[P.astroSeconds]
            out += QuickAction(
                def("astro"), active = st.astro, enabled = !st.longRunning, remind = true,
                value = if (st.astro) red.elevated.ossfocus.camera.Astro.name(secs) else null,
                text = if (st.astro) red.elevated.ossfocus.camera.Astro.short(secs) else null,
                options = listOf("off" to "Off") + listOf(30, 60, 120, 240).map { it.toString() to red.elevated.ossfocus.camera.Astro.name(it) },
                current = if (st.astro) secs.toString() else "off",
                onPick = {
                    if (it == "off") {
                        prefs[P.astro] = false
                    } else {
                        prefs[P.astroSeconds] = it.toInt()
                        prefs[P.astro] = true
                    }
                },
            )
        }
        if (photo) out += QuickAction(def("metering"), active = prefs[P.metering] != "center", page = "metering")
        if (st.mode == Mode.PRO) {
            toggle("zebra", P.zebra)
            toggle("peaking", P.peaking)
        }
        if (st.mode == Mode.PRO || st.mode == Mode.VIDEO) toggle("histogram", P.histogram)
        if (st.mode == Mode.PRO || st.mode.video) toggle("waveform", P.waveform)
        if (st.mode == Mode.PHOTO) {
            val kind = prefs[P.tiltShift]
            out += QuickAction(
                def("tilt"), active = kind != "off", remind = true,
                value = when (kind) {
                    "line" -> "Band"
                    "circle" -> "Circle"
                    else -> null
                },
                options = listOf("off" to "Off", "line" to "Band", "circle" to "Circle"), current = kind, onPick = { prefs[P.tiltShift] = it },
            )
        }
        if (st.mode == Mode.PHOTO && single && !prefs[P.compatMode] && st.vendor < 0) {
            // Both are about the camera's own JPEG; a PNG is one plain frame.
            val jpegs = prefs[P.photoFormat] != "png"
            toggle("motion", P.motionPhoto, enabled = jpegs)
            toggle("bestof", P.bestOf, enabled = jpegs)
        }
        // A clap or a loud word takes the photo.
        if (photo && single && st.mode != Mode.DUAL) {
            val on = prefs[P.soundShutter]
            out += QuickAction(def("clap"), active = on, remind = true, value = if (on) (if (st.listening) "Listening" else "On") else null, onTap = { prefs[P.soundShutter] = !on })
        }
        // A maker's own effects, where the camera lists the keys for them: its processing, not the app's.
        for ((slot, id) in listOf("blur" to "fxblur", "beauty" to "fxbeauty")) {
            val maker = st.effects[slot] ?: continue
            val pref = P.effect(slot)
            val now = prefs[pref]
            out += QuickAction(
                def(id), active = now > 0, remind = true,
                value = when {
                    now <= 0 -> null
                    now <= 30 -> "Low · $maker's"
                    now <= 60 -> "Medium · $maker's"
                    else -> "High · $maker's"
                },
                options = listOf("0" to "Off", "25" to "Low", "50" to "Medium", "85" to "High"),
                current = if (now <= 0) "0" else if (now <= 30) "25" else if (now <= 60) "50" else "85",
                onPick = { prefs[pref] = it.toInt() },
            )
        }
        // The picture kept level, or kept on the people in it: a cut of a larger stream, by the app.
        if (st.mode == Mode.VIDEO && !prefs[P.compatMode]) {
            val lock = prefs[P.horizonLock]
            out += QuickAction(
                def("horizon"), active = lock != "off", enabled = !st.recording, remind = true,
                value = when (lock) {
                    "15" -> "Up to 15°"
                    "45" -> "Up to 45°"
                    "360" -> "All the way round"
                    else -> null
                },
                text = when (lock) {
                    "15" -> "15°"
                    "45" -> "45°"
                    "360" -> "360°"
                    else -> null
                },
                options = listOf("off" to "Off", "15" to "Up to 15°", "45" to "Up to 45°", "360" to "All the way round"),
                current = lock, onPick = { prefs[P.horizonLock] = it },
            )
            toggle("autoframe", P.autoFrame, enabled = !st.recording)
        }
        // Filming with the screen dark: tap twice to bring it back.
        if (st.mode.video) out += QuickAction(def("screenoff"), onTap = { cam.setScreenDark(true) })
        toggle("floatshutter", P.floatShutter)
        if (photo && single) {
            val timed = prefs[P.timedBurst]
            out += QuickAction(def(TIMED), active = timed, page = TIMED, remind = true, onTap = if (timed) ({ prefs[P.timedBurst] = false }) else null)
            val iv = prefs[P.intervalometer]
            out += QuickAction(def(INTERVAL), active = iv, page = INTERVAL, remind = true, onTap = if (iv) ({ prefs[P.intervalometer] = false }) else null)
        }
        if (photo && st.mode != Mode.PANORAMA) out += QuickAction(def("watermark"), active = prefs[P.watermark] != "off", page = "watermark")
        if (photo && st.macroAvailable) out += QuickAction(def("macro"), active = st.macro, onTap = { cam.setMacro(!st.macro) })
        // Cameras the zoom does not reach: black and white, a second macro, one that is plugged in.
        if (st.cameras.isNotEmpty() && !st.recording) {
            out += QuickAction(
                def("cameras"), active = st.picked.isNotEmpty(), value = st.cameras.firstOrNull { it.first == st.picked }?.second,
                text = st.cameras.firstOrNull { it.first == st.picked }?.second, remind = true,
                options = listOf("" to "By zoom") + st.cameras, current = st.picked, onPick = { cam.pickCamera(it) },
            )
        }
        // One press, one photo from each lens.
        if (st.mode == Mode.PHOTO && (st.lensCount >= 2 || prefs[P.allLenses])) {
            val on = prefs[P.allLenses]
            out += QuickAction(
                def("alllenses"), active = on && st.lensCount >= 2, enabled = st.lensCount >= 2, remind = true,
                value = if (on) "${st.lensCount} photos" else null, onTap = { prefs[P.allLenses] = !on },
            )
        }
        if (st.mode == Mode.VIDEO) toggle("teleprompter", P.teleprompter)
        // The torch in steps: shown while it can burn (torch, or the light of a video).
        if (st.torchSteps && (prefs[P.flash] == "torch" || (st.mode.video && prefs[P.flash] != "off"))) {
            val lv = prefs[P.torchLevel]
            out += QuickAction(
                def("torchlevel"), value = if (lv > 0) "$lv %" else "The phone's own", text = if (lv > 0) "$lv%" else "Light",
                options = listOf("0" to "The phone's own", "25" to "25 %", "50" to "50 %", "75" to "75 %", "100" to "100 %"),
                current = lv.toString(), onPick = { prefs[P.torchLevel] = it.toInt() },
            )
        }
        if (st.lowLightAvailable && (st.mode == Mode.VIDEO || st.mode == Mode.PHOTO) && st.vendor < 0) toggle("lowlight", P.lowLight)
        if (st.mode == Mode.VIDEO && st.proVideo && st.flatAvailable) {
            val flat = prefs[P.videoProfile] == "flat"
            out += QuickAction(
                def("profile"), value = if (flat) "Flat, for grading" else "Standard", text = if (flat) "Flat" else "Std", active = flat, enabled = idle,
                options = listOf("standard" to "Standard", "flat" to "Flat, for grading (not with HDR video)"),
                current = prefs[P.videoProfile], onPick = { prefs[P.videoProfile] = it },
            )
        }
        if (st.mode == Mode.DUAL) {
            val split = st.dualLayout == "split"
            if (st.dualSources.size > 1) {
                val name = st.dualSources.firstOrNull { it.first == st.dualSource }?.second
                out += QuickAction(
                    def("dualsource"), value = name, text = name, enabled = idle,
                    options = st.dualSources, current = st.dualSource, onPick = { prefs[P.dualSource] = it },
                )
            }
            out += QuickAction(
                def("duallayout"), icon = if (split) Icons.Filled.ViewAgenda else Icons.Filled.PictureInPicture,
                value = if (split) "One above the other" else "Small picture in a corner", enabled = idle,
                onTap = { prefs[P.dualLayout] = if (split) "pip" else "split" },
            )
            out += QuickAction(def("dualswap"), onTap = { cam.dualSwap() })
            if (!split) out += QuickAction(def("dualcorner"), onTap = { cam.dualNextCorner() })
        }
        out += QuickAction(def("grid"), active = prefs[P.grid] != "off", page = "grid")
        toggle("level", P.level)
        if (photo) toggle("qr", P.qrScan)
        return out
    }
}
