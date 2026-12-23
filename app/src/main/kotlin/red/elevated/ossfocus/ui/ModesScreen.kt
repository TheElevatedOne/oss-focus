package red.elevated.ossfocus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.Mode
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import red.elevated.ossfocus.settings.StrPref

/** Which modes sit in the mode bar, in which order, and which wait behind "More". */
@Composable
fun ModesScreen(cam: CameraController, prefs: Prefs, onBack: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val st by cam.state.collectAsState()
    fun parse(p: StrPref) = prefs[p].split(',').mapNotNull { n -> Mode.entries.firstOrNull { it.name == n.trim() } }
    val strip = parse(P.modeStrip).distinct().ifEmpty { listOf(Mode.PHOTO) }
    val more = (parse(P.modeMore) + Mode.entries).distinct().filter { it !in strip }
    fun save(s: List<Mode>, m: List<Mode>) {
        prefs[P.modeStrip] = s.joinToString(",") { it.name }
        prefs[P.modeMore] = m.joinToString(",") { it.name }
    }
    fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

    @Composable
    fun row(m: Mode, up: (() -> Unit)?, down: (() -> Unit)?, inBar: Boolean, toggle: (() -> Unit)?) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(modeIcon(m), null, Modifier.size(24.dp), tint = c.onSurfaceVariant)
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text(m.label, color = c.onSurface, fontSize = 16.sp)
                if (m !in st.modes) Text("Not available on this camera", color = c.outline, fontSize = 13.sp)
            }
            IconButton(onClick = { up?.invoke() }, enabled = up != null) { Icon(Icons.Filled.ArrowUpward, "Move up") }
            IconButton(onClick = { down?.invoke() }, enabled = down != null) { Icon(Icons.Filled.ArrowDownward, "Move down") }
            IconButton(onClick = { toggle?.invoke() }, enabled = toggle != null) {
                Icon(if (inBar) Icons.Filled.Remove else Icons.Filled.Add, if (inBar) "Move behind More" else "Put in the mode bar")
            }
        }
    }
    Column(Modifier.fillMaxSize().background(c.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenHeader("Camera modes", onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Section("In the mode bar")
            strip.forEachIndexed { i, m ->
                row(
                    m,
                    up = if (i > 0) ({ save(strip.moved(i, i - 1), more) }) else null,
                    down = if (i < strip.size - 1) ({ save(strip.moved(i, i + 1), more) }) else null,
                    inBar = true,
                    toggle = if (strip.size > 1) ({ save(strip - m, listOf(m) + more) }) else null,
                )
            }
            Section("Behind “More”")
            more.forEachIndexed { i, m ->
                row(
                    m,
                    up = if (i > 0) ({ save(strip, more.moved(i, i - 1)) }) else null,
                    down = if (i < more.size - 1) ({ save(strip, more.moved(i, i + 1)) }) else null,
                    inBar = false,
                    toggle = { save(strip + m, more - m) },
                )
            }
            Item("Back to the default order") {
                prefs[P.modeStrip] = P.modeStrip.def
                prefs[P.modeMore] = P.modeMore.def
            }
        }
    }
}
