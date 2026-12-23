package red.elevated.ossfocus.ui

import androidx.compose.material.icons.filled.Repeat
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material.icons.filled.Brightness2
import androidx.compose.material.icons.filled.Description
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.AlignHorizontalLeft
import androidx.compose.material.icons.filled.AlignHorizontalRight
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.BrandingWatermark
import androidx.compose.material.icons.filled.BurstMode
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FilterCenterFocus
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HdrOff
import androidx.compose.material.icons.filled.HdrOn
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LocalFlorist
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material.icons.filled.Panorama
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShutterSpeed
import androidx.compose.material.icons.filled.SlowMotionVideo
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Texture
import androidx.compose.material.icons.filled.Timelapse
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideoStable
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import red.elevated.ossfocus.camera.CamState
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.Mode
import red.elevated.ossfocus.media.Look
import red.elevated.ossfocus.media.Looks
import red.elevated.ossfocus.settings.BoolPref
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs

private val Sheet = Color(0xF21B1B1F)

fun modeIcon(m: Mode): ImageVector = when (m) {
    Mode.PRO -> Icons.Filled.Tune
    Mode.NIGHT -> Icons.Filled.Nightlight
    Mode.PORTRAIT -> Icons.Filled.Person
    Mode.PHOTO -> Icons.Filled.PhotoCamera
    Mode.VIDEO -> Icons.Filled.Videocam
    Mode.HIRES -> Icons.Filled.HighQuality
    Mode.DUAL -> Icons.Filled.PictureInPicture
    Mode.SLOWMO -> Icons.Filled.SlowMotionVideo
    Mode.TIMELAPSE -> Icons.Filled.Timelapse
    Mode.LONGEXP -> Icons.Filled.ShutterSpeed
    Mode.STREET -> Icons.AutoMirrored.Filled.DirectionsWalk
    Mode.PANORAMA -> Icons.Filled.Panorama
    Mode.DOCUMENT -> Icons.Filled.Description
    Mode.MOON -> Icons.Filled.Brightness2
}

internal fun is43(wxh: String): Boolean {
    val w = wxh.substringBefore('x').toIntOrNull() ?: return false
    val h = wxh.substringAfter('x').substringBefore('@').toIntOrNull() ?: return false
    return w * 3 == h * 4
}

fun sizeLabel(wxh: String): String {
    val h = wxh.substringAfter('x').substringBefore('@').toIntOrNull() ?: return "Auto"
    if (is43(wxh)) {
        // 4:3 is named by its width, like the 16:9 sizes of the same width: 4096x3072 is "4K"
        val w = wxh.substringBefore('x').toIntOrNull() ?: 0
        return when {
            w >= 3840 -> "4K"
            w >= 2800 -> "3K"
            else -> h.toString()
        }
    }
    return when (h) {
        4320 -> "8K"
        2160 -> "4K"
        else -> h.toString()
    }
}

internal fun slowLabel(v: String): String =
    if (v == "auto" || !v.contains('@')) "Auto" else sizeLabel(v) + "p " + v.substringAfter('@')

/** A round button with a caption, the building block of the quick panel and the mode sheet. */
@Composable
private fun Tile(
    icon: ImageVector, label: String, active: Boolean = false, enabled: Boolean = true, onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val fg = when {
        !enabled -> Vf.disabled
        active -> c.primary
        else -> Vf.content
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .then(
                if (onLongClick != null) Modifier.combinedClickable(onLongClick = onLongClick, onClick = { if (enabled) onClick() })
                else Modifier.clickable(enabled = enabled, onClick = onClick),
            )
            .padding(horizontal = 2.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(54.dp).clip(CircleShape).background(if (active) c.primary.copy(alpha = 0.22f) else Vf.button), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(24.dp), tint = fg)
        }
        // The system font can be far wider than Roboto: a name gets the whole tile, and shrinks before a word is cut in two.
        var size by remember(label) { mutableStateOf(12f) }
        Text(
            label, color = fg, fontSize = size.sp, maxLines = 2, textAlign = TextAlign.Center, lineHeight = (size + 2f).sp,
            modifier = Modifier.padding(top = 6.dp).fillMaxWidth(),
            onTextLayout = { r ->
                val cut = (0 until r.lineCount - 1).any { line ->
                    val end = r.getLineEnd(line)
                    end in 1 until label.length && label[end - 1].isLetterOrDigit() && label[end].isLetterOrDigit()
                }
                if ((cut || r.hasVisualOverflow) && size > 9f) size -= 0.5f
            },
        )
    }
}

@Composable
private fun TileGrid(tiles: List<@Composable () -> Unit>) {
    for (row in tiles.chunked(3)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            for (t in row) Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) { t() }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** A pill to pick one of a few values. */
@Composable
fun Opt(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.clip(CircleShape).background(if (selected) c.primary.copy(alpha = 0.24f) else Vf.button)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (!enabled) Vf.disabled else if (selected) c.primary else Vf.content, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun SheetBox(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.padding(horizontal = 10.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Sheet)
            // Touches inside the sheet must not reach the "tap outside to close" layer.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(14.dp),
    ) { content() }
}

@Composable
private fun SheetTitle(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Vf.content)
        }
        Text(title, color = Vf.content, fontSize = 17.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun OptRow(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

private val GRIDS = listOf("off" to "Off", "thirds" to "Thirds", "golden" to "Golden ratio", "square" to "4 × 4", "diagonal" to "Diagonals")

/**
 * The drop-down behind the arrow of the top bar: the switches of the current mode. [page] is "" for the
 * grid of buttons or the name of a sub-page.
 */
@Composable
fun QuickPanel(
    st: CamState, prefs: Prefs, cam: CameraController, page: String, onPage: (String) -> Unit, onSettings: () -> Unit, modifier: Modifier = Modifier,
) {
    val family = QuickActions.family(st.mode)
    val all = QuickActions.build(st, prefs, cam)
    SheetBox(modifier) {
        when (page) {
            "aspect" -> {
                SheetTitle("Aspect ratio") { onPage("") }
                OptRow { for (o in st.aspects) Opt(if (o == "full") st.aspectFull else o, o == st.aspect) { prefs[P.aspect] = o } }
            }
            "timed" -> {
                SheetTitle("Timed burst") { onPage("") }
                val on = prefs[P.timedBurst]
                OptRow {
                    Opt("Off", !on) { prefs[P.timedBurst] = false }
                    Opt("On", on) {
                        prefs[P.timedBurst] = true
                        prefs[P.intervalometer] = false
                    }
                }
                Text("Number of photos", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                val n = prefs[P.timedCount]
                OptRow { for (v in listOf(5, 10, 20, 50, 100, 200, 0)) Opt(if (v == 0) "Until stopped" else v.toString(), n == v) { prefs[P.timedCount] = v } }
                val iv = prefs[P.timedInterval]
                Text("One photo every", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                OptRow { for (v in listOf(1, 2, 3, 5, 10, 15, 30, 60)) Opt("$v s", iv == v) { prefs[P.timedInterval] = v } }
                Text("Press the shutter to start, press it again to stop.", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
            }
            "interval" -> {
                SheetTitle("Intervalometer") { onPage("") }
                val on = prefs[P.intervalometer]
                OptRow {
                    Opt("Off", !on) { prefs[P.intervalometer] = false }
                    Opt("On", on) {
                        prefs[P.intervalometer] = true
                        prefs[P.timedBurst] = false
                    }
                }
                Text("Number of photos", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                val n = prefs[P.ivCount]
                OptRow { for (v in listOf(3, 5, 10, 20, 30, 50, 100, 200, 500, 0)) Opt(if (v == 0) "Until stopped" else v.toString(), n == v) { prefs[P.ivCount] = v } }
                Text("Pause after each exposure", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                val g = prefs[P.ivGap]
                OptRow { for (v in listOf(0, 1, 2, 3, 5, 10, 15, 30, 60)) Opt("$v s", g == v) { prefs[P.ivGap] = v } }
                Text(
                    "One exposure after the other: the next starts when the previous has ended, the pause has passed and the " +
                        "picture is stored. Set the exposure in Pro (for example 15 s, RAW). Shutter starts and stops.",
                    color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp),
                )
            }
            "metering" -> {
                SheetTitle("Exposure metering") { onPage("") }
                val m = prefs[P.metering]
                OptRow {
                    Opt("Centre-weighted", m == "center") { prefs[P.metering] = "center" }
                    Opt("Whole frame", m == "average") { prefs[P.metering] = "average" }
                    Opt("Spot", m == "spot") { prefs[P.metering] = "spot" }
                }
            }
            "watermark" -> {
                SheetTitle("Watermark") { onPage("") }
                val w = prefs[P.watermark]
                OptRow {
                    Opt("Off", w == "off") { prefs[P.watermark] = "off" }
                    Opt("On the picture", w == "corner") { prefs[P.watermark] = "corner" }
                    Opt("Frame below", w == "frame") { prefs[P.watermark] = "frame" }
                }
                Text("Phone name, date and exposure. JPEG only.", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp))
            }
            "grid" -> {
                SheetTitle("Grid") { onPage("") }
                val g = prefs[P.grid]
                OptRow { for ((v, l) in GRIDS) Opt(l, g == v) { prefs[P.grid] = v } }
            }
            "edit" -> {
                SheetTitle("Top bar and menu") { onPage("") }
                QuickEdit(prefs, family, all.map { it.def.id }.toSet(), Vf.content, Vf.dim)
            }
            else -> {
                val picked = if (page.startsWith("opt:")) all.firstOrNull { it.def.id == page.removePrefix("opt:") && it.options != null } else null
                if (picked != null) {
                    SheetTitle(picked.def.name) { onPage("") }
                    OptRow { for ((v, l) in picked.options.orEmpty()) Opt(l, v == picked.current, picked.enabled) { picked.onPick?.invoke(v) } }
                } else {
                    val bar = QuickActions.bar(prefs, family)
                    val tiles = ArrayList<@Composable () -> Unit>()
                    for (a in all) {
                        if (a.def.id in bar) continue
                        tiles += {
                            Tile(
                                a.icon, a.def.name + (a.value?.let { "\n$it" } ?: ""), active = a.active, enabled = a.enabled,
                                onLongClick = { onPage("edit") },
                            ) {
                                when {
                                    a.page != null -> onPage(a.page)
                                    a.options != null -> onPage("opt:" + a.def.id)
                                    else -> a.onTap?.invoke()
                                }
                            }
                        }
                    }
                    tiles += { Tile(Icons.Filled.Edit, "Edit", enabled = !st.recording) { onPage("edit") } }
                    tiles += { Tile(Icons.Filled.Settings, "Settings", enabled = !st.recording, onClick = onSettings) }
                    TileGrid(tiles)
                }
            }
        }
    }
}

/**
 * The list that moves things between the two sides of the top bar and the menu, and orders each side.
 * [available]: what the current mode offers, null when the list is shown outside the camera.
 */
@Composable
fun QuickEdit(prefs: Prefs, family: Char, available: Set<String>?, content: Color, dim: Color) {
    val (left, right) = QuickActions.sides(prefs, family)
    val defs = QuickActions.defs.filter { family in it.families }
    val colors = IconButtonDefaults.iconButtonColors(contentColor = content, disabledContentColor = dim.copy(alpha = 0.35f))
    fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

    @Composable
    fun button(icon: ImageVector, what: String, enabled: Boolean = true, onClick: () -> Unit) {
        IconButton(onClick = onClick, enabled = enabled, colors = colors, modifier = Modifier.size(42.dp)) { Icon(icon, what, Modifier.size(22.dp)) }
    }

    @Composable
    fun row(d: QuickDef, buttons: @Composable () -> Unit) {
        Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 1.dp, bottom = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(d.icon, null, Modifier.size(22.dp), tint = dim)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(d.name, color = content, fontSize = 15.sp)
                if (available != null && d.id !in available) Text("Not available here", color = dim, fontSize = 12.sp)
            }
            buttons()
        }
    }

    @Composable
    fun side(title: String, list: List<String>, isLeft: Boolean) {
        Text(title, color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
        fun save(l: List<String>) = if (isLeft) QuickActions.setSides(prefs, family, l, right) else QuickActions.setSides(prefs, family, left, l)
        list.forEachIndexed { i, id ->
            val d = defs.firstOrNull { it.id == id } ?: return@forEachIndexed
            row(d) {
                button(Icons.Filled.ArrowUpward, "Move left", i > 0) { save(list.moved(i, i - 1)) }
                button(Icons.Filled.ArrowDownward, "Move right", i < list.size - 1) { save(list.moved(i, i + 1)) }
                if (isLeft) {
                    button(Icons.Filled.AlignHorizontalRight, "Move to the right side") { QuickActions.setSides(prefs, family, left - id, right + id) }
                } else {
                    button(Icons.Filled.AlignHorizontalLeft, "Move to the left side") { QuickActions.setSides(prefs, family, left + id, right - id) }
                }
                button(Icons.Filled.Remove, "Move to the menu") { save(list - id) }
            }
        }
        if (list.isEmpty()) Text("Nothing", color = content, fontSize = 14.sp, modifier = Modifier.padding(start = 6.dp, top = 4.dp, bottom = 4.dp))
    }
    Text(QuickActions.familyName(family) + " modes", color = content, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 2.dp))
    side("Top bar, left side", left, true)
    side("Top bar, right side", right, false)
    Text("In the menu", color = dim, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
    for (d in defs) {
        if (d.id in left || d.id in right) continue
        row(d) {
            button(Icons.Filled.AlignHorizontalLeft, "Put on the left side of the top bar") { QuickActions.setSides(prefs, family, left + d.id, right) }
            button(Icons.Filled.AlignHorizontalRight, "Put on the right side of the top bar") { QuickActions.setSides(prefs, family, left, right + d.id) }
        }
    }
    Box(Modifier.padding(top = 8.dp).clip(CircleShape).clickable { QuickActions.resetBar(prefs, family) }.padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text("Back to the default", color = content, fontSize = 14.sp)
    }
}

/** The modes that are not in the mode bar, and the way to rearrange them. */
@Composable
fun MoreSheet(st: CamState, onMode: (Mode) -> Unit, onEdit: () -> Unit, modifier: Modifier = Modifier) {
    SheetBox(modifier) {
        val tiles = ArrayList<@Composable () -> Unit>()
        for (m in st.modes.drop(st.stripCount)) {
            tiles += { Tile(modeIcon(m), m.label, active = m == st.mode, enabled = !st.recording) { onMode(m) } }
        }
        tiles += { Tile(Icons.Filled.Edit, "Edit", enabled = !st.recording, onClick = onEdit) }
        TileGrid(tiles)
    }
}

/**
 * The user's pick of switches and values on a left and a right side, around the arrow that opens the menu.
 * A press on a value with several choices turns the bar into the row of those choices; a long press on
 * anything opens the list that moves things between the two sides and the menu.
 */
@Composable
fun TopBar(
    st: CamState, prefs: Prefs, rot: Float, cam: CameraController, panelOpen: Boolean, onPanel: () -> Unit, onPage: (String) -> Unit,
) {
    var selector by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(st.mode, st.recording) { selector = null }
    val family = QuickActions.family(st.mode)
    val all = QuickActions.build(st, prefs, cam)
    val (leftIds, rightIds) = QuickActions.sides(prefs, family)
    val onLeft = leftIds.mapNotNull { id -> all.firstOrNull { it.def.id == id } }
    val onRight = rightIds.mapNotNull { id -> all.firstOrNull { it.def.id == id } }
    val onBar = onLeft + onRight
    // What is switched on from the menu and changes the next shot stays in sight.
    val reminders = all.filter { it.remind && it.active && it.def.id !in leftIds && it.def.id !in rightIds }
    // A reminder is picked from like a button of the bar.
    val sel = selector?.let { id -> (onBar + reminders).firstOrNull { it.def.id == id && it.options != null } }
    if (sel != null) {
        Row(
            Modifier.fillMaxWidth().height(52.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
        ) {
            for ((value, label) in sel.options.orEmpty()) {
                BarButton(text = label, active = value == sel.current, rot = 0f, description = label) {
                    sel.onPick?.invoke(value)
                    selector = null
                }
            }
            BarButton(Icons.Filled.Close, rot = 0f, description = "Close") { selector = null }
        }
        return
    }

    @Composable
    fun item(a: QuickAction, reminder: Boolean = false) {
        BarButton(
            icon = if (a.def.end && a.text != null) null else a.icon, text = a.text, active = a.active, enabled = a.enabled, rot = rot,
            description = a.def.name, onLongClick = { onPage("edit") },
        ) {
            when {
                reminder && a.def.id == "timer" -> prefs[P.timer] = 0
                a.onTap != null -> a.onTap.invoke()
                a.options != null -> selector = a.def.id
                a.page != null -> onPage(a.page)
            }
        }
    }
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                for (a in onLeft) item(a)
                for (a in reminders) item(a, reminder = true)
            }
        }
        BarButton(
            if (panelOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, active = panelOpen, rot = 0f,
            description = "More options", onLongClick = { onPage("edit") }, onClick = onPanel,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                for (a in onRight) item(a)
            }
        }
    }
}

/** Exposure compensation, opened by the button next to the zoom strip. */
/** Brightness, shadows and warmth: one slider, and chips to pick which of them it moves. */
@Composable
fun TuneRow(st: CamState, evPossible: Boolean, onEv: (Int) -> Unit, onTune: (Int, Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    var which by remember { mutableStateOf("ev") }
    val plain = st.vendor < 0
    val options = buildList {
        if (evPossible) add("ev" to "Brightness")
        if (st.tuneShadows && plain) add("shadows" to "Shadows")
        if (st.tuneWarmth && plain) add("warmth" to "Warmth")
    }
    if (options.isEmpty()) return
    val cur = if (options.any { it.first == which }) which else options.first().first
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(22.dp)).background(Vf.chip).padding(start = 12.dp, end = 4.dp),
    ) {
        if (options.size > 1) {
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((id, name) in options) {
                    val on = id == cur
                    val set = when (id) {
                        "ev" -> st.ev != 0
                        "shadows" -> st.shadows != 0
                        else -> st.warmth != 0
                    }
                    Text(
                        name + if (set && !on) " •" else "", fontSize = 12.sp, color = if (on) c.onPrimary else Vf.content,
                        modifier = Modifier.clip(CircleShape).background(if (on) c.primary else Vf.button).clickable { which = id }.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val steps = red.elevated.ossfocus.camera.Tune.STEPS.toFloat()
            when (cur) {
                "ev" -> {
                    Text("EV %+.1f".format(st.ev * st.evStep), color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(54.dp))
                    Slider(
                        value = st.ev.toFloat(), onValueChange = { onEv(Math.round(it)) }, valueRange = st.evMin.toFloat()..st.evMax.toFloat(),
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp).height(40.dp),
                    )
                    TextButton(onClick = { onEv(0) }, enabled = st.ev != 0) { Text("Reset") }
                }
                "shadows" -> {
                    Text(if (st.shadows == 0) "As is" else "%+d".format(st.shadows), color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(54.dp))
                    Slider(
                        value = st.shadows.toFloat(), onValueChange = { onTune(Math.round(it), st.warmth) }, valueRange = -steps..steps,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp).height(40.dp),
                    )
                    TextButton(onClick = { onTune(0, st.warmth) }, enabled = st.shadows != 0) { Text("Reset") }
                }
                else -> {
                    Text(if (st.warmth == 0) "As is" else if (st.warmth > 0) "Warmer" else "Cooler", color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(54.dp))
                    Slider(
                        value = st.warmth.toFloat(), onValueChange = { onTune(st.shadows, Math.round(it)) }, valueRange = -steps..steps,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp).height(40.dp),
                    )
                    TextButton(onClick = { onTune(st.shadows, 0) }, enabled = st.warmth != 0) { Text("Reset") }
                }
            }
        }
    }
}

@Composable
fun EvRow(st: CamState, onEv: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(CircleShape).background(Vf.chip).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("EV %+.1f".format(st.ev * st.evStep), color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(54.dp))
        Slider(
            value = st.ev.toFloat(), onValueChange = { onEv(Math.round(it)) }, valueRange = st.evMin.toFloat()..st.evMax.toFloat(),
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp).height(40.dp),
        )
        TextButton(onClick = { onEv(0) }, enabled = st.ev != 0) { Text("Reset") }
    }
}

private val SWATCH = listOf(Color(0xFFD9534F), Color(0xFFE8B04A), Color(0xFF5AA469), Color(0xFF4A86C7), Color(0xFFB9B4AE))

private fun tint(c: Color, m: FloatArray): Color {
    val r = c.red * 255f
    val g = c.green * 255f
    val b = c.blue * 255f
    fun ch(o: Int) = ((m[o] * r + m[o + 1] * g + m[o + 2] * b + m[o + 4]) / 255f).coerceIn(0f, 1f)
    return Color(ch(0), ch(5), ch(10))
}

/** The colour looks with a strength slider. Photos only: the look is shown live and saved into the JPEG. */
@Composable
fun LookStrip(prefs: Prefs) {
    val c = MaterialTheme.colorScheme
    val current = prefs[P.look]
    val strength = prefs[P.lookStrength]
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clip(RoundedCornerShape(20.dp)).background(Vf.chip).padding(vertical = 6.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (look: Look in Looks.all) {
                val on = look.id == current
                val m = remember(look.id) { look.matrix(100) }
                Column(
                    Modifier.clip(RoundedCornerShape(14.dp)).clickable { prefs[P.look] = look.id }.padding(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        Modifier.size(52.dp).clip(RoundedCornerShape(12.dp))
                            .border(2.dp, if (on) c.primary else Color.Transparent, RoundedCornerShape(12.dp)),
                    ) {
                        for (s in SWATCH) Box(Modifier.weight(1f).height(52.dp).background(tint(s, m)))
                    }
                    Text(look.label, color = if (on) c.primary else Vf.content, fontSize = 11.sp, modifier = Modifier.padding(top = 3.dp))
                }
            }
        }
        if (current != "none") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("$strength", color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(34.dp))
                Slider(
                    value = strength.toFloat(), onValueChange = { prefs[P.lookStrength] = Math.round(it) }, valueRange = 0f..100f,
                    modifier = Modifier.weight(1f).height(36.dp),
                )
            }
        }
    }
}

/** Kind and length of a long exposure. */
@Composable
fun LongRow(st: CamState, prefs: Prefs) {
    val type = prefs[P.longType]
    val secs = prefs[P.longSeconds]
    val idle = !st.longRunning
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Opt("Light trails", type == "trails", idle) { prefs[P.longType] = "trails" }
        Opt("Light painting", type == "paint", idle) {
            prefs[P.longType] = "paint"
            prefs[P.longSeconds] = 0
        }
        Opt("Smooth water", type == "smooth", idle) { prefs[P.longType] = "smooth" }
        Box(Modifier.padding(horizontal = 4.dp).size(1.dp, 22.dp).background(Vf.disabled))
        for (v in listOf(2, 4, 8, 15, 30, 60, 0)) Opt(if (v == 0) "Until stopped" else "$v s", secs == v, idle) { prefs[P.longSeconds] = v }
    }
}

/** How strong the maker's effect is: the background blur of Portrait, the face retouch. */
@Composable
fun StrengthRow(st: CamState, onPick: (Int) -> Unit) {
    val name = st.strengthName ?: return
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, Modifier.padding(horizontal = 6.dp), color = Vf.content, fontSize = 13.sp)
        for ((v, label) in listOf(-1 to "Phone's own", 0 to "Off", 25 to "Low", 50 to "Medium", 75 to "High", 100 to "Full")) {
            Opt(label, st.strength == v) { onPick(v) }
        }
    }
}

/** Tilt-shift: how wide the sharp part is, and for a band how it is turned. */
@Composable
fun TiltRow(prefs: Prefs) {
    val circle = prefs[P.tiltShift] == "circle"
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(22.dp)).background(Vf.chip).padding(start = 12.dp, end = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (circle) "Size" else "Width", color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(54.dp))
            Slider(
                value = prefs[P.tiltWidth].toFloat(), onValueChange = { prefs[P.tiltWidth] = Math.round(it) }, valueRange = 4f..45f,
                modifier = Modifier.weight(1f).padding(horizontal = 6.dp).height(38.dp),
            )
        }
        if (!circle) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Turn %d°".format(prefs[P.tiltAngle]), color = Vf.content, fontSize = 12.sp, modifier = Modifier.width(54.dp))
                Slider(
                    value = prefs[P.tiltAngle].toFloat(), onValueChange = { prefs[P.tiltAngle] = Math.round(it / 5f) * 5 }, valueRange = -90f..90f,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp).height(38.dp),
                )
            }
        }
    }
}

/** Elapsed time and frame count of a running long exposure. */
@Composable
fun LongClock(st: CamState) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(st.longStart) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(200)
        }
    }
    val s = ((now - st.longStart) / 100).coerceAtLeast(0) / 10f
    Row(Modifier.clip(CircleShape).background(Vf.chip).padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(Vf.record))
        val text = if (st.longTotal > 0) {
            val all = st.longTotal / 1000
            val at = s.toLong().coerceAtMost(all)
            "  %d:%02d / %d:%02d  ·  %d exposures".format(at / 60, at % 60, all / 60, all % 60, st.longFrames)
        } else {
            "  %.1f s  ·  %d frames".format(s, st.longFrames)
        }
        Text(text, color = Vf.content, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

/** A script that scrolls by itself over the top of the viewfinder while filming. */
@Composable
fun Teleprompter(prefs: Prefs, rot: Float, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var playing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val text = prefs[P.teleText]
    val speed = prefs[P.teleSpeed].coerceIn(1, 10)
    val size = prefs[P.teleSize].coerceIn(14, 44)
    LaunchedEffect(playing, speed) {
        var carry = 0f
        while (playing) {
            carry += speed * 0.55f
            val step = carry.toInt()
            if (step > 0) {
                carry -= step
                if (scroll.value >= scroll.maxValue) playing = false else scroll.scrollTo(scroll.value + step)
            }
            delay(16)
        }
    }
    Column(modifier.padding(10.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xB8000000)).padding(12.dp)) {
        Box(Modifier.fillMaxWidth().height(150.dp).verticalScroll(scroll)) {
            Text(
                text.ifBlank { "Tap the pencil and type what you want to read while recording." },
                color = if (text.isBlank()) Vf.dim else Vf.content, fontSize = size.sp, lineHeight = (size * 1.35f).sp,
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BarButton(Icons.Filled.Edit, rot = rot, description = "Edit text") { editing = true }
                BarButton(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, active = playing, rot = rot, description = "Scroll") {
                    if (!playing && scroll.maxValue > 0 && scroll.value >= scroll.maxValue) {
                        scope.launch {
                            scroll.scrollTo(0)
                            playing = true
                        }
                    } else {
                        playing = !playing
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                BarButton(Icons.Filled.Remove, rot = 0f, description = "Slower") { prefs[P.teleSpeed] = (speed - 1).coerceAtLeast(1) }
                Text("speed $speed", color = Vf.dim, fontSize = 12.sp)
                BarButton(Icons.Filled.Add, rot = 0f, description = "Faster") { prefs[P.teleSpeed] = (speed + 1).coerceAtMost(10) }
                BarButton(text = "A−", rot = 0f, description = "Smaller text") { prefs[P.teleSize] = (size - 2).coerceAtLeast(14) }
                BarButton(text = "A+", rot = 0f, description = "Larger text") { prefs[P.teleSize] = (size + 2).coerceAtMost(44) }
                BarButton(Icons.Filled.Close, rot = 0f, description = "Close") { prefs[P.teleprompter] = false }
            }
        }
    }
    LaunchedEffect(text) { scroll.scrollTo(0) }
    if (editing) {
        var draft by remember { mutableStateOf(text) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("Teleprompter text") },
            text = { OutlinedTextField(value = draft, onValueChange = { draft = it }, modifier = Modifier.fillMaxWidth().height(260.dp)) },
            confirmButton = {
                TextButton(onClick = {
                    prefs[P.teleText] = draft
                    editing = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
        )
    }
}

/** A small round button on the viewfinder's lower edge, left and right of the zoom strip. */
@Composable
fun SideButton(icon: ImageVector, description: String, active: Boolean, rot: Float, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(42.dp).clip(CircleShape).background(Vf.chip).clickable(onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(22.dp).rotate(rot), tint = if (active) MaterialTheme.colorScheme.primary else Vf.content)
    }
}

/** Documents: how the sheet is saved. */
@Composable
fun DocFilters(prefs: Prefs, modifier: Modifier = Modifier) {
    val current = prefs[P.docFilter]
    Row(modifier.clip(CircleShape).background(Vf.chip).padding(3.dp)) {
        for ((id, label) in listOf("orig" to "Original", "bw" to "B&W", "enhance" to "Enhance")) {
            val on = id == current
            Box(
                Modifier.clip(CircleShape).background(if (on) Vf.content else Color.Transparent)
                    .clickable { prefs[P.docFilter] = id }.padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (on) Vf.background else Vf.content)
            }
        }
    }
}

/** Documents: the outline of the sheet that would be cut out. */
@Composable
fun DocOutline(quad: FloatArray?) {
    if (quad == null || quad.size < 8) return
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxSize()) {
        val path = Path()
        path.moveTo(quad[0] * size.width, quad[1] * size.height)
        for (i in 1 until 4) path.lineTo(quad[i * 2] * size.width, quad[i * 2 + 1] * size.height)
        path.close()
        drawPath(path, color.copy(alpha = 0.14f))
        drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
    }
}
