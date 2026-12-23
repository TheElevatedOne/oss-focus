package red.elevated.ossfocus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.FilterChip
import red.elevated.ossfocus.camera.DeviceEncoders
import red.elevated.ossfocus.camera.FeatureState
import red.elevated.ossfocus.camera.Features
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.RawOn
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import red.elevated.ossfocus.BuildConfig
import red.elevated.ossfocus.MainActivity
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.Sizes
import red.elevated.ossfocus.settings.BoolPref
import red.elevated.ossfocus.settings.IntPref
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import red.elevated.ossfocus.settings.SettingsSearch
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import red.elevated.ossfocus.settings.StrPref

/**
 * Set while the settings are searched: the pages are composed as they are, and [Section] and [Item] show only what
 * matches. One per page, so that [section] is the page's own.
 */
class SettingsFilter(val query: String, val page: String, val found: androidx.compose.runtime.MutableIntState, val open: () -> Unit) {
    /** The section the rows now being composed stand under: set by [Section], read by the [Item]s after it. */
    var section: String = ""
}

val LocalSettingsFilter = androidx.compose.runtime.compositionLocalOf<SettingsFilter?> { null }

/** What is typed into the search field; kept while a page found through it is open, dropped on the way back to the camera. */
private val searchText = mutableStateOf("")

/**
 * The frame of a settings page: title, back arrow, and its rows in a scrolling column. While the settings are
 * searched only the rows, to stand in the list of what was found.
 */
@Composable
fun PageFrame(title: String, onBack: () -> Unit, top: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    if (LocalSettingsFilter.current != null) {
        content()
        return
    }
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(c.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenHeader(title, onBack)
        top?.invoke()
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { content() }
    }
}

@Composable
fun ScreenHeader(title: String, onBack: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = c.onSurface) }
        Text(title, color = c.onSurface, fontSize = 22.sp, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
fun Section(title: String) {
    val filter = LocalSettingsFilter.current
    if (filter != null) {
        // Not drawn in what was found; every row names it.
        filter.section = title
        return
    }
    val c = MaterialTheme.colorScheme
    Text(
        title, color = c.primary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 6.dp),
    )
}

@Composable
fun Item(title: String, summary: String? = null, enabled: Boolean = true, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    val filter = LocalSettingsFilter.current
    if (filter != null) {
        // Taken when this row is first composed, in its place after its section: it stays right when the row alone is drawn again.
        val section = remember(filter, title) { filter.section }
        if (!SettingsSearch.matches(filter.query, title, summary, section)) return
        androidx.compose.runtime.DisposableEffect(filter) {
            filter.found.intValue++
            onDispose { filter.found.intValue-- }
        }
        // Where it lives; a tap goes there.
        Text(
            filter.page + if (section.isNotEmpty()) "  ›  $section" else "", color = c.primary, fontSize = 12.sp, maxLines = 1,
            modifier = Modifier.fillMaxWidth().clickable { filter.open() }.padding(start = 20.dp, end = 20.dp, top = 12.dp),
        )
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .clickable(enabled = enabled && onClick != null) { onClick?.invoke() }
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) c.onSurface else c.outline, fontSize = 16.sp)
            if (!summary.isNullOrEmpty()) Text(summary, color = if (enabled) c.onSurfaceVariant else c.outline, fontSize = 13.sp, lineHeight = 17.sp)
        }
        trailing?.invoke()
    }
}

@Composable
fun Toggle(prefs: Prefs, p: BoolPref, title: String, summary: String? = null, enabled: Boolean = true, onChange: ((Boolean) -> Unit)? = null) {
    val on = prefs[p]
    fun set(v: Boolean) {
        prefs[p] = v
        onChange?.invoke(v)
    }
    Item(title, summary, enabled, trailing = { Switch(checked = on, onCheckedChange = { set(it) }, enabled = enabled) }) { set(!on) }
}

@Composable
fun <T> ChoiceDialog(title: String, options: List<Pair<T, String>>, current: T, onPick: (T) -> Unit, onDismiss: () -> Unit) {
    val c = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((value, label) in options) {
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            onPick(value)
                            onDismiss()
                        }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == current, onClick = {
                            onPick(value)
                            onDismiss()
                        })
                        Text(label, color = c.onSurface)
                    }
                }
            }
        },
    )
}

@Composable
fun Choice(
    prefs: Prefs, p: StrPref, title: String, options: List<Pair<String, String>>, enabled: Boolean = true, note: String? = null,
    onChange: ((String) -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    val cur = prefs[p]
    val label = options.firstOrNull { it.first == cur }?.second ?: options.firstOrNull()?.second ?: cur
    Item(title, if (note != null) "$label\n$note" else label, enabled) { open = true }
    if (open) {
        ChoiceDialog(title, options, cur, {
            prefs[p] = it
            onChange?.invoke(it)
        }) { open = false }
    }
}

@Composable
fun IntChoice(prefs: Prefs, p: IntPref, title: String, options: List<Pair<Int, String>>, enabled: Boolean = true, note: String? = null) {
    var open by remember { mutableStateOf(false) }
    val cur = prefs[p]
    val label = options.firstOrNull { it.first == cur }?.second ?: cur.toString()
    Item(title, if (note != null) "$label\n$note" else label, enabled) { open = true }
    if (open) ChoiceDialog(title, options, cur, { prefs[p] = it }) { open = false }
}

/** One row of the category list. */
@Composable
private fun Category(icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(40.dp).clip(CircleShape).background(c.secondaryContainer).padding(9.dp), tint = c.onSecondaryContainer)
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(title, color = c.onSurface, fontSize = 17.sp)
            Text(summary, color = c.onSurfaceVariant, fontSize = 13.sp, lineHeight = 17.sp)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
    }
}

/** The field the settings are searched with. */
@Composable
private fun SearchField(text: String, onText: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    androidx.compose.material3.TextField(
        value = text, onValueChange = onText, singleLine = true,
        placeholder = { Text("Search settings") },
        leadingIcon = { Icon(Icons.Filled.Search, null) },
        trailingIcon = { if (text.isNotEmpty()) IconButton(onClick = { onText("") }) { Icon(Icons.Filled.Close, "Clear") } },
        shape = CircleShape,
        colors = androidx.compose.material3.TextFieldDefaults.colors(
            focusedContainerColor = c.surfaceContainerHigh, unfocusedContainerColor = c.surfaceContainerHigh,
            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent, unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
        ),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
}

/** The categories: icon, name, what is in them, where they lead. */
private class Cat(val icon: ImageVector, val title: String, val summary: String, val route: String)

/** The pages whose rows the search goes through. "This phone" tells what the cameras have and is no setting; the two editors are found as categories. */
private val searched = listOf("photo" to "Photo", "raw" to "RAW", "video" to "Video", "viewfinder" to "Viewfinder", "general" to "General", "limits" to "Limits")

/** Settings start page: the categories, or what a search found in all of them. */
@Composable
fun SettingsScreen(activity: MainActivity, cam: CameraController, prefs: Prefs, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    var query by searchText
    val cats = listOf(
        Cat(Icons.Filled.PhotoCamera, "Photo", "Size, format, HDR, night mode, burst", "settings/photo"),
        Cat(Icons.Filled.RawOn, "RAW", "DNG capture, zoomed RAW, frame stacking", "settings/raw"),
        Cat(Icons.Filled.Videocam, "Video", "Size, frame rate, codec, stabilisation, sound", "settings/video"),
        Cat(Icons.Filled.GridOn, "Viewfinder", "Grid, level, histogram, focus peaking, touch", "settings/viewfinder"),
        Cat(Icons.Filled.Tune, "General", "Volume keys, sounds, location, storage", "settings/general"),
        Cat(Icons.Filled.Apps, "Camera modes", "Order of the mode bar and what sits behind More", "settings/modes"),
        Cat(Icons.Filled.Dashboard, "Top bar and menu", "What sits on the top bar and what waits in the menu behind its arrow", "settings/quick"),
        Cat(Icons.Filled.Speed, "Limits", "Everything runs at the most the phone gives; cap sizes, frame rates and processing here", "settings/limits"),
        Cat(Icons.Filled.Smartphone, "This phone", "What the cameras offer and what OSS Focus does with it", "settings/phone"),
        Cat(
            Icons.Filled.BugReport, "Device support",
            if (prefs[P.compatMode]) "Compatibility mode is on" else "Fine-tune mode" + (cam.catalog.profile?.let { ": ${it.name}" } ?: ""), "finetune",
        ),
    )
    val searching = SettingsSearch.active(query)
    // Back first empties the field, then leaves.
    androidx.activity.compose.BackHandler(enabled = query.isNotEmpty()) { query = "" }
    Column(Modifier.fillMaxSize().background(c.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenHeader("Settings") {
            query = ""
            onBack()
        }
        SearchField(query) { query = it }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (!searching) {
                for (k in cats) Category(k.icon, k.title, k.summary) { onOpen(k.route) }
                Item("OSS Focus ${BuildConfig.VERSION_NAME}", "Open source camera. No network access, no analytics.")
            } else {
                val q = query.trim()
                val found = remember(q) { androidx.compose.runtime.mutableIntStateOf(0) }
                val pages = cats.filter { SettingsSearch.matches(q, it.title, it.summary) }
                for (k in pages) Category(k.icon, k.title, k.summary) { onOpen(k.route) }
                // The pages themselves, with only the rows that match: what is found works here as it does there.
                for ((page, title) in searched) {
                    androidx.compose.runtime.key(page, q) {
                        val filter = remember { SettingsFilter(q, title, found) { onOpen("settings/$page") } }
                        androidx.compose.runtime.CompositionLocalProvider(LocalSettingsFilter provides filter) {
                            SettingsPage(page, activity, cam, prefs, onBack = {})
                        }
                    }
                }
                androidx.compose.runtime.key("finetune", q) {
                    val filter = remember { SettingsFilter(q, "Device support", found) { onOpen("finetune") } }
                    androidx.compose.runtime.CompositionLocalProvider(LocalSettingsFilter provides filter) {
                        FineTuneScreen(activity, cam, prefs, onBack = {})
                    }
                }
                if (found.intValue == 0 && pages.isEmpty()) {
                    Text(
                        "No setting found for \u201c$q\u201d", color = c.onSurfaceVariant, fontSize = 14.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
                    )
                }
            }
        }
    }
}

/** Codec, bitrate, stabilisation and HDR of video: on the Video page and under Limits. */
@Composable
private fun VideoChoices(prefs: Prefs, tenBit: Boolean) {
    IntChoice(
        prefs, P.videoFps, "Frame rate",
        listOf(0 to "The highest the size allows", 24 to "24 fps", 25 to "25 fps", 30 to "30 fps", 50 to "50 fps", 60 to "60 fps", 120 to "120 fps"),
        note = "A rate the size cannot do falls to the next lower one",
    )
    Choice(
        prefs, P.videoCodec, "Codec",
        listOf("auto" to "Automatic: HEVC where the phone encodes it in hardware", "h264" to "H.264 (plays everywhere)", "hevc" to "HEVC / H.265 (smaller files)"),
    )
    Choice(prefs, P.videoBitrate, "Bitrate", listOf("max" to "Maximum", "high" to "High", "auto" to "Standard", "low" to "Low"))
    Choice(
        prefs, P.videoStab, "Stabilisation",
        listOf("auto" to "Automatic: the strongest the camera has for the size", "on" to "On", "preview" to "On, viewfinder stabilised too", "off" to "Off"),
    )
    Toggle(prefs, P.videoHdr, "10-bit HDR video", "Used where the camera has 10-bit output and the phone an encoder for it", enabled = tenBit || prefs[P.videoHdr])
    Choice(
        prefs, P.videoHdrFormat, "HDR format",
        listOf(
            "auto" to "Automatic: Dolby Vision where the phone records it, else HLG",
            "dolby" to "Dolby Vision (plays as HLG elsewhere)", "hlg" to "HLG (plays everywhere)",
            "hdr10plus" to "HDR10+ (HDR screens only)", "hdr10" to "HDR10 (HDR screens only)",
        ),
        enabled = tenBit && prefs[P.videoHdr], note = "A format the phone does not record falls back to the next one",
    )
}

@Composable
private fun StateLabel(state: FeatureState) {
    val c = MaterialTheme.colorScheme
    val (bg, fg) = when (state) {
        FeatureState.USED -> c.primaryContainer to c.onPrimaryContainer
        FeatureState.LIMITED, FeatureState.OFF -> c.tertiaryContainer to c.onTertiaryContainer
        FeatureState.MISSING -> c.surfaceVariant to c.outline
        else -> c.secondaryContainer to c.onSecondaryContainer
    }
    Text(
        state.label, color = fg, fontSize = 12.sp, maxLines = 1,
        modifier = Modifier.padding(start = 10.dp).clip(CircleShape).background(bg).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** One settings category. */
@Composable
fun SettingsPage(page: String, activity: MainActivity, cam: CameraController, prefs: Prefs, onBack: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val st by cam.state.collectAsState()
    val info = remember(st.camId) { cam.catalog.info(st.camId) }
    var confirmReset by remember { mutableStateOf(false) }
    val title = when (page) {
        "photo" -> "Photo"
        "raw" -> "RAW"
        "video" -> "Video"
        "viewfinder" -> "Viewfinder"
        "quick" -> "Top bar and menu"
        "limits" -> "Limits"
        "phone" -> "This phone"
        else -> "General"
    }
    PageFrame(title, onBack) {
        Column {
            when (page) {
                "photo" -> {
                    Section("Picture")
                    if (info != null) {
                        Choice(
                            prefs, P.photoSize(info.id), "Photo size (camera ${info.id})", Sizes.stillOptions(info),
                            note = "Automatic is the largest of the aspect ratio. A size of another shape switches the aspect ratio to it.",
                        ) { v ->
                            // The shape follows the size that was picked.
                            Sizes.parse(v)?.let { s ->
                                prefs[P.aspect] = listOf("4:3", "16:9", "1:1")
                                    .firstOrNull { Math.abs(s.width.toFloat() / s.height - Sizes.ratioOf(it)) / Sizes.ratioOf(it) < 0.02f } ?: "full"
                            }
                        }
                    }
                    Choice(
                        prefs, P.photoFormat, "Photo format",
                        listOfNotNull(
                            "jpeg" to "JPEG",
                            ("heic" to "HEIC (smaller files)").takeIf { st.heicAvailable || prefs[P.photoFormat] == "heic" },
                            "png" to "PNG (lossless, very large files)",
                        ),
                        note = "PNG keeps the picture as the camera's processing hands it over, with nothing compressed away: around ten times the size of a JPEG, " +
                            "and a few seconds to write. At the largest ordinary size, in standard colours, without motion photo, burst or sharpest of three. " +
                            "Where the phone only gives a finished JPEG (its own night and portrait processing, the full sensor, next to RAW) that JPEG is kept",
                    )
                    Toggle(
                        prefs, P.ultraHdr, "Ultra HDR",
                        "JPEG with the HDR part added: brighter highlights on HDR screens, a normal JPEG everywhere else. " +
                            "Where the camera offers it; not together with a look or a watermark.",
                    )
                    IntChoice(prefs, P.jpegQuality, "JPEG quality", listOf(100 to "100 (largest)", 97 to "97", 95 to "95", 90 to "90", 85 to "85", 75 to "75"))
                    Choice(prefs, P.noiseReduction, "Noise reduction", listOf("auto" to "High quality", "fast" to "Fast", "minimal" to "Minimal", "off" to "Off"))
                    Choice(prefs, P.edge, "Sharpening", listOf("auto" to "High quality", "fast" to "Fast", "off" to "Off"))
                    Choice(
                        prefs, P.watermark, "Watermark", listOf("off" to "Off", "corner" to "Text on the picture", "frame" to "White frame below the picture"),
                        note = "Phone name, date and exposure; JPEG only",
                    )
                    Toggle(prefs, P.distortion, "Correct lens distortion", "Straightens the ultra-wide lens on phones whose camera can switch this")
                    Toggle(prefs, P.mirrorFront, "Save selfies as previewed", "Mirrored, without re-compressing")
                    Toggle(prefs, P.screenFlash, "Screen flash for the front camera")

                    Section("Shooting")
                    Choice(
                        prefs, P.metering, "Exposure metering",
                        listOf("center" to "Centre-weighted (the phone's own)", "average" to "Whole frame", "spot" to "Spot in the middle"),
                    )
                    Choice(
                        prefs, P.defaultZoom, "Default focal length",
                        listOf("1" to "1× (the whole lens, about 23 mm)", "1.2" to "1.2× (about 28 mm)", "1.5" to "1.5× (about 35 mm)", "2" to "2× (about 46 mm)"),
                        note = "The back camera starts here and the 1× button goes here; press the button again for the whole lens",
                    )
                    Toggle(prefs, P.zsl, "Zero shutter lag", "Take the frame from just before the press when the phone supports it")
                    Toggle(
                        prefs, P.motionPhoto, "Motion photos",
                        "A photo takes the second and a half before and after it along as a silent clip, in the form Google Photos and other galleries play. " +
                            "Plain JPEG at the ordinary size; not with RAW-only, HEIC, PNG or Ultra HDR",
                        enabled = prefs[P.photoFormat] != "png",
                    )
                    Toggle(
                        prefs, P.bestOf, "Sharpest of three",
                        "A press takes three photos back to back and keeps the one with the least shake",
                        enabled = prefs[P.photoFormat] != "png",
                    )
                    Toggle(prefs, P.focusBeforeCapture, "Focus before every shot", "Slower, but never fires while still hunting")
                    Choice(prefs, P.longPress, "Hold shutter", listOf("burst" to "Burst", "none" to "Nothing"))
                    IntChoice(prefs, P.burstLimit, "Burst limit", listOf(10 to "10", 20 to "20", 30 to "30", 50 to "50", 100 to "100"))

                    Section("Timed burst")
                    Toggle(prefs, P.timedBurst, "Timed burst", "The shutter starts a series of photos; press it again to stop")
                    IntChoice(prefs, P.timedCount, "Number of photos", listOf(5 to "5", 10 to "10", 20 to "20", 50 to "50", 100 to "100", 200 to "200", 0 to "Until stopped"))
                    IntChoice(prefs, P.timedInterval, "Interval", listOf(1 to "1 s", 2 to "2 s", 3 to "3 s", 5 to "5 s", 10 to "10 s", 15 to "15 s", 30 to "30 s", 60 to "60 s"))

                    Section("Intervalometer")
                    Toggle(prefs, P.intervalometer, "Intervalometer", "One exposure after the other, for long exposures and RAW series (night sky)")
                    IntChoice(prefs, P.ivCount, "Number of photos", listOf(3 to "3", 5 to "5", 10 to "10", 20 to "20", 30 to "30", 50 to "50", 100 to "100", 200 to "200", 500 to "500", 0 to "Until stopped"))
                    IntChoice(prefs, P.ivGap, "Pause after each exposure", listOf(0 to "None", 1 to "1 s", 2 to "2 s", 3 to "3 s", 5 to "5 s", 10 to "10 s", 15 to "15 s", 30 to "30 s", 60 to "60 s"))
                    Section("HDR and night")
                    Choice(
                        prefs, P.hdrMode, "HDR",
                        listOf("auto" to "The phone's own HDR, where its camera has one", "on" to "Three exposures merged by OSS Focus", "off" to "Off"),
                        note = "Photo mode; also the HDR button of the camera screen",
                    )
                    Toggle(
                        prefs, P.vendorProcessing, "The phone maker's processing",
                        "Night, portrait and other modes run through the processing the phone maker built in, where the phone offers it",
                    )
                    Toggle(
                        prefs, P.wideColor, "Wide colour (Display P3)",
                        "Photos keep the stronger colours today's screens can show, where the camera offers them. Off: sRGB, which every old screen and program expects",
                    )
                    Choice(
                        prefs, P.photoEngine, "Processing in Photo",
                        listOf(
                            "auto" to "Automatic: the phone's own where nothing is lost by it", "app" to "The app's own",
                            "phone" to "The phone's automatic processing", "phone-hdr" to "The phone's HDR", "phone-retouch" to "The phone's face retouch",
                        ),
                        enabled = prefs[P.vendorProcessing],
                        note = "The phone's own takes longer and has no RAW, burst or Ultra HDR; on most phones it knows the main lens only, so the app takes over on the others",
                    )
                    IntChoice(
                        prefs, P.hdrStops, "HDR bracket width", listOf(1 to "±1 EV", 2 to "±2 EV", 3 to "±3 EV"),
                        note = "Three exposures fused on the phone. In dim light HDR merges four equal frames instead.",
                    )
                    Choice(
                        prefs, P.nightEngine, "Night mode engine",
                        listOf("auto" to "The phone's own night mode, if it has one", "stack" to "OSS Focus frame stacking"),
                    )
                    IntChoice(prefs, P.nightFrames, "Night stack frames", listOf(4 to "4", 6 to "6", 8 to "8", 10 to "10", 12 to "12"))
                    Choice(
                        prefs, P.autoNight, "In the dark",
                        listOf(
                            "auto" to "Photo takes Night on by itself and drops it when it is light again; the mode bar stays on Photo",
                            "offer" to "Photo offers Night with a moon to tap", "off" to "Nothing",
                        ),
                    )
                    IntChoice(
                        prefs, P.astroSeconds, "Stars: collect light for",
                        listOf(30 to "30 seconds", 60 to "1 minute", 120 to "2 minutes", 240 to "4 minutes"),
                        note = "Night → Stars, with the phone standing still: many long exposures laid on each other. Stopping early keeps what was collected",
                    )
                    IntChoice(
                        prefs, P.superFrames, "Hi-Res frames", listOf(4 to "4", 6 to "6", 8 to "8", 10 to "10", 12 to "12"),
                        note = "Where the camera gives no larger size itself, Hi-Res builds a photo of twice the width and height from this many frames. " +
                            "It lives from the small shake of your hands: on a tripod the photo is only cleaner, not finer.",
                    )
                }
                "raw" -> {
                    Choice(prefs, P.raw, "RAW capture", listOf("off" to "Off", "both" to "DNG + JPEG", "only" to "DNG only"), enabled = st.rawAvailable || prefs[P.raw] != "off")
                    Choice(
                        prefs, P.rawZoom, "Zoomed RAW",
                        listOf(
                            "full" to "Whole sensor (zoom ignored)",
                            "tag" to "Whole sensor, crop marked in the file",
                            "crop" to "Only the zoomed area",
                        ),
                        note = "Experimental. A marked crop can be undone in a raw editor; a real crop makes smaller files",
                    )
                    IntChoice(
                        prefs, P.rawStack, "RAW frame stacking",
                        listOf(0 to "Off", 4 to "4 frames", 6 to "6 frames", 8 to "8 frames", 12 to "12 frames"),
                        note = "Experimental. Merges several sensor frames into one cleaner DNG",
                    )
                    Choice(
                        prefs, P.dngWriter, "DNG writer",
                        listOf("auto" to "Automatic", "system" to "Android (DngCreator)", "own" to "OSS Focus"),
                        note = "Crops and stacks always use the OSS Focus writer",
                    )
                }
                "video" -> {
                    Section("Picture")
                    if (info != null) Choice(prefs, P.videoSize(info.id), "Video size (camera ${info.id})", Sizes.videoOptions(info))
                    Choice(prefs, P.videoAspect, "Shape", listOf("16:9" to "16:9", "4:3" to "4:3 (the whole sensor)"), note = "Automatic size is the largest of this shape")
                    VideoChoices(prefs, info?.tenBit == true)
                    Choice(
                        prefs, P.horizonLock, "Horizon lock",
                        listOf(
                            "off" to "Off", "15" to "Up to 15° to either side (cut 1.4×)", "45" to "Up to 45° (cut 2×)",
                            "360" to "All the way round (cut 2×)",
                        ),
                        note = "The picture stays level while the phone tilts. It is cut from a larger stream: 4K in, 1080p recorded, where the camera has 4K. Standard range only",
                    )
                    Toggle(
                        prefs, P.autoFrame, "Auto framing",
                        "The picture goes with the faces the camera finds, up to 2× closer, slowly. The same cut from a larger stream as horizon lock",
                    )
                    ViewLutSetting(prefs, activity)

                    Toggle(prefs, P.videoAutoFps, "Auto frame rate", "Lets the frame rate drop in dim light for a brighter, cleaner picture")
                    Section("Record button")
                    Toggle(
                        prefs, P.holdRecord, "Hold to record",
                        "Hold the record button and it films for as long as you hold it; let go and it stops. A tap still starts, and the next tap stops. " +
                            "While holding, slide your finger towards the picture to zoom in and back to zoom out. In Video and Dual view; the volume keys and the movable shutter do the same",
                    )
                    Section("Sound")
                    Toggle(prefs, P.videoAudio, "Record sound")
                    Choice(prefs, P.audioSource, "Sound tuning", listOf("camcorder" to "Camcorder (tuned for video)", "mic" to "Default", "unprocessed" to "Unprocessed"))
                    Choice(
                        prefs, P.micDevice, "Microphone",
                        listOf("auto" to "Automatic", "phone" to "The phone's own", "external" to "Plugged in or wireless (USB, headset, Bluetooth)"),
                        note = "Where none of the kind is connected, the phone decides",
                    )
                    Choice(
                        prefs, P.micDirection, "Listens",
                        listOf("auto" to "As the phone has it", "scene" to "To the scene in front of the camera", "user" to "To the person holding the phone"),
                        note = "Only phones with several microphones follow this",
                    )
                    Toggle(prefs, P.audioZoom, "Sound follows the zoom", "Narrows what the microphones hear as you zoom in, on phones that can")

                    Section("Slow motion and time-lapse")
                    Toggle(prefs, P.slowmoPlayback, "Slow motion plays slowed down", "Off: the file keeps the high frame rate")
                    IntChoice(prefs, P.timelapseSpeed, "Time-lapse speed", listOf(5 to "5×", 10 to "10×", 30 to "30×", 60 to "60×", 120 to "120×", 300 to "300×"))
                }
                "viewfinder" -> {
                    Section("Guides")
                    Choice(prefs, P.grid, "Grid", listOf("off" to "Off", "thirds" to "Thirds", "golden" to "Golden ratio", "square" to "4 × 4", "diagonal" to "Diagonals"))
                    Toggle(prefs, P.level, "Level")
                    Toggle(prefs, P.faces, "Mark faces", "Thin corners around the faces the camera sees, and a dot on each eye where it tells them")
                    Toggle(prefs, P.histogram, "Histogram")
                    Toggle(prefs, P.waveform, "Waveform", "Brightness across the picture from left to right, dark at the bottom. In Pro and while filming")
                    Toggle(prefs, P.peaking, "Focus peaking")
                    Toggle(prefs, P.zebra, "Zebra stripes on clipped highlights")
                    Toggle(prefs, P.qrScan, "QR code scanner")

                    Section("Touch and exposure")
                    Toggle(prefs, P.touchShutter, "Tap the picture to shoot")
                    Toggle(
                        prefs, P.trackFocus, "Follow what you tapped",
                        "Focus and brightness go with the thing you tapped as it moves, until it leaves the picture. Press and hold instead to lock the spot",
                    )
                    IntChoice(prefs, P.focusHold, "Touch focus hold", listOf(2 to "2 s", 4 to "4 s", 8 to "8 s", 15 to "15 s"))
                    Choice(prefs, P.antibanding, "Flicker reduction", listOf("auto" to "Automatic", "50" to "50 Hz", "60" to "60 Hz", "off" to "Off"))
                    Toggle(prefs, P.maxBrightness, "Full screen brightness") { activity.applyBrightness() }
                }
                "quick" -> {
                    var family by remember { mutableStateOf(QuickActions.family(st.mode)) }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        for (f in listOf('p', 'v', 'r')) {
                            FilterChip(
                                selected = family == f, onClick = { family = f }, label = { Text(QuickActions.familyName(f) + " modes") },
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
                    Column(Modifier.padding(horizontal = 16.dp)) { QuickEdit(prefs, family, null, c.onSurface, c.onSurfaceVariant) }
                    Item("In the camera", "A long press on anything on the top bar or in the menu opens this list for the mode you are in.")
                }
                "limits" -> {
                    val top = info?.let { i -> (i.sizes(android.graphics.ImageFormat.JPEG) + i.maxResSizes(android.graphics.ImageFormat.JPEG)).maxOfOrNull { it.width.toLong() * it.height } }
                    Item(
                        "Everything at its maximum",
                        "Without a limit OSS Focus takes the largest photo and video the camera gives, the highest frame rate and the " +
                            "phone's own processing. What the phone lists but does not deliver is skipped by itself.",
                    )
                    Section("Photo")
                    IntChoice(
                        prefs, P.limitPhotoMp, "Largest photo",
                        listOf(0 to "No limit", 108 to "108 MP", 64 to "64 MP", 50 to "50 MP", 48 to "48 MP", 24 to "24 MP", 16 to "16 MP", 12 to "12 MP", 8 to "8 MP"),
                        note = top?.let { "This camera: up to ${QuickActions.megapixels("${it}x1")}" },
                    )
                    IntChoice(
                        prefs, P.limitPano, "Largest panorama",
                        listOf(0 to "No limit", 4800 to "4800 pixels for a full turn", 3600 to "3600 pixels", 2400 to "2400 pixels"),
                        note = "A whole sphere is as wide as a full turn and half as high. A phone short of memory sets a limit of its own",
                    )
                    Choice(
                        prefs, P.photoPriority, "Full sensor or processing",
                        listOf(
                            "pixels" to "Full sensor first: the most pixels, slower from shot to shot",
                            "processing" to "Processing first: the binned size; the full sensor gets its own mode",
                        ),
                        note = "Matters on phones whose sensor has more pixels than its normal photo size",
                    )
                    Section("Video")
                    IntChoice(
                        prefs, P.limitVideoWidth, "Largest video",
                        listOf(0 to "No limit", 7680 to "8K", 4096 to "4K", 1920 to "1080p", 1280 to "720p"),
                        note = info?.let { i -> Sizes.videoSizes(i).firstOrNull()?.let { "This camera: up to ${it.width}x${it.height}" } },
                    )
                    IntChoice(prefs, P.limitFps, "Highest frame rate", listOf(0 to "No limit", 120 to "120 fps", 60 to "60 fps", 30 to "30 fps", 24 to "24 fps"))
                    Choice(
                        prefs, P.videoPriority, "Size or frame rate",
                        listOf("size" to "Size first: the largest picture at the rate it allows", "rate" to "Frame rate first: the largest size that reaches the top rate"),
                    )
                    VideoChoices(prefs, info?.tenBit == true)
                    Section("Processing")
                    Choice(
                        prefs, P.hdrMode, "HDR photos",
                        listOf("auto" to "The phone's own HDR, where its camera has one", "on" to "Three exposures merged by OSS Focus", "off" to "Off"),
                    )
                    Toggle(prefs, P.ultraHdr, "Ultra HDR photos")
                    Toggle(prefs, P.vendorProcessing, "The phone maker's processing", "Night, portrait and other modes through the camera's own extensions")
                    Choice(prefs, P.noiseReduction, "Noise reduction", listOf("auto" to "High quality", "fast" to "Fast", "minimal" to "Minimal", "off" to "Off"))
                    Choice(prefs, P.edge, "Sharpening", listOf("auto" to "High quality", "fast" to "Fast", "off" to "Off"))
                    Section("What did not work")
                    val known = cam.learned.all().filter { it.value >= 2 }
                    val measured = cam.learned.measures()
                    Item(
                        "Check everything again",
                        (
                            if (known.isEmpty()) "Nothing has been skipped on this phone so far"
                            else "${known.size} thing(s) the phone lists but did not deliver are skipped: " + known.keys.joinToString { it.substringBeforeLast(':') }
                            ) + if (measured.isEmpty()) "" else ". Measured by panoramas: " + measured.entries.joinToString {
                            "lens of camera ${it.key.substringAfter(':').substringBefore(':')} at ${(it.key.substringAfterLast(':').toIntOrNull() ?: 10) / 10f}× is ${"%.3f".format(it.value)} of its reported focal length"
                        },
                        enabled = known.isNotEmpty() || measured.isNotEmpty(),
                    ) { cam.checkAgain() }
                }
                "phone" -> {
                    val rev by prefs.rev.collectAsState()
                    Item(
                        "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                        "Android ${android.os.Build.VERSION.RELEASE}. " + (cam.catalog.profile?.let { "Device profile: ${it.name}" + (if (it.tested) "." else " (not confirmed on a phone of this model yet: a report from Fine-tune would do that).") } ?: "No device profile: only what Android reports is used.") +
                            (if (prefs[P.compatMode]) " Compatibility mode is on, so much of this is not used." else ""),
                    )
                    val maker = cam.catalog.profile?.makerOnly.orEmpty()
                    if (maker.isNotEmpty()) {
                        Section("Only the maker's own camera app")
                        for (m in maker) Item(m.substringBefore(':'), m.substringAfter(':', "").trim().ifEmpty { null }, trailing = { StateLabel(FeatureState.MAKER) })
                    }
                    Section("Cameras")
                    for (f in remember(cam.catalog.all) { Features.lenses(cam.catalog) }) {
                        Item(f.name, f.detail, enabled = f.state != FeatureState.MISSING, trailing = { StateLabel(f.state) })
                    }
                    for (ci in cam.catalog.all) {
                        Section(
                            "${if (ci.isFront) "Front" else "Back"} camera ${ci.id}" + (if (ci.physicalIds.isNotEmpty()) "  ·  lenses ${ci.physicalIds.sorted().joinToString()}" else "") +
                                (if (ci.eqFocal > 0f) "  ·  %.0f mm".format(ci.eqFocal) else "") + if (ci.hidden) "  ·  hidden id" else "",
                        )
                        val list = remember(ci.id, rev, ci.wins) {
                            Features.camera(cam, ci) + Features.hunt(cam, ci, cam.catalog.recipes, cam.catalog.won.ranAt > 0)
                        }
                        for (f in list) Item(f.name, f.detail.ifEmpty { null }, enabled = f.state != FeatureState.MISSING, trailing = { StateLabel(f.state) })
                    }
                    Section("Video encoders")
                    Item("Hardware encoders", remember { DeviceEncoders.describe() })
                }
                else -> {
                    Choice(prefs, P.volumeKeys, "Volume keys", listOf("shutter" to "Shutter", "zoom" to "Zoom", "ev" to "Exposure", "none" to "Volume"))
                    Choice(
                        prefs, P.zoomSlide, "Zoom control",
                        listOf("slider" to "Slider", "dial" to "Wheel"),
                        note = "Comes up when you swipe along the lens buttons. Slider: the bar stays and you move its head, " +
                            "right zooms in. Wheel: the head stays in the middle and you turn the wheel, left zooms in.",
                    )
                    Choice(
                        prefs, P.zoomReach, "Zoom reach",
                        listOf(
                            "camera" to "As far as the camera zooms by itself", "lens" to "As far as the longest lens goes on its own",
                            "100" to "100×", "200" to "200×",
                        ),
                        note = "Past the camera's own zoom the longest lens runs alone. Past that the app enlarges the picture, which makes it soft; " +
                            "videos, RAW and HEIC files are not enlarged.",
                    )
                    Toggle(prefs, P.shutterSound, "Shutter sound")
                    Choice(prefs, P.shutterTone, "Which sound", red.elevated.ossfocus.media.Tones.kinds, enabled = prefs[P.shutterSound]) {
                        if (it != "system") red.elevated.ossfocus.media.Tones.play(it)
                    }
                    Toggle(
                        prefs, P.soundShutter, "Sound shutter",
                        "A clap or a loud word takes the photo. The microphone only measures how loud it is; nothing is recognised or kept",
                    ) { if (it) activity.requestPermissions(force = true) }
                    Toggle(prefs, P.floatShutter, "Movable shutter button", "A second shutter button that you can drag to where your thumb is")
                    Toggle(
                        prefs, P.pocketMode, "Pocket mode",
                        "Opened with the top of the phone covered, the screen takes no touches until it is uncovered",
                    )
                    Toggle(prefs, P.haptics, "Vibrate on shutter")
                    Toggle(prefs, P.location, "Save location", "Adds GPS coordinates to photos and videos") { if (it) activity.requestPermissions(force = true) }
                    Toggle(prefs, P.keepMode, "Remember the last mode")
                    Item("Storage folder", "DCIM/${prefs[P.folder]}")
                    Item("Reset all settings") { confirmReset = true }
                }
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset all settings?") },
            confirmButton = {
                TextButton(onClick = {
                    prefs.reset()
                    confirmReset = false
                }) { Text("Reset") }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
        )
    }
}

/** The viewing table for the Video viewfinder: which one, and loading a .cube file for it. */
@Composable
private fun ViewLutSetting(prefs: Prefs, activity: MainActivity) {
    var problem by remember { mutableStateOf<String?>(null) }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        problem = try {
            val text = activity.contentResolver.openInputStream(uri)?.use { s ->
                // A table of 65 steps is about ten megabytes of text; anything far beyond that is no table.
                val bytes = s.readNBytesCompat(24 * 1024 * 1024)
                String(bytes, Charsets.UTF_8)
            }.orEmpty()
            val name = (uri.lastPathSegment ?: "table").substringAfterLast('/').substringAfterLast(':')
            val lut = red.elevated.ossfocus.media.ViewLut.parseCube(text, name)
            if (lut == null) {
                "That file is not a .cube table this app can read (3D or 1D, input range 0 to 1, up to 65 steps)"
            } else {
                java.io.File(activity.filesDir, red.elevated.ossfocus.media.ViewLut.FILE).writeText(text)
                prefs[P.viewLutName] = name + " · " + lut.n + " steps · " + System.currentTimeMillis() % 100000
                prefs[P.viewLut] = "file"
                null
            }
        } catch (t: Throwable) {
            "The file could not be read: $t"
        }
    }
    Choice(
        prefs, P.viewLut, "Viewing table (LUT)",
        listOf(
            "flat" to "Automatic: ordinary contrast while the flat profile records", "file" to "A .cube file of yours, in every video mode",
            "off" to "Off: the viewfinder shows what is recorded",
        ),
        note = "Only the viewfinder is changed, never the recording" + if (android.os.Build.VERSION.SDK_INT < 33) ". On this Android version the nearest plain colour change stands in for the table" else "",
    )
    val name = prefs[P.viewLutName].substringBefore(" · ")
    Item("Load a .cube file", problem ?: if (name.isNotEmpty()) "Loaded: $name" else "From a grading program or a camera maker; 3D or 1D") {
        pick.launch(arrayOf("*/*"))
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (out.size() < limit) {
        val n = read(buf, 0, minOf(buf.size, limit - out.size()))
        if (n <= 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}
