package red.elevated.ossfocus.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import red.elevated.ossfocus.MainActivity
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.probe.ActiveProbe
import red.elevated.ossfocus.probe.FeatureHunt
import red.elevated.ossfocus.probe.ReportExporter
import red.elevated.ossfocus.profile.DeviceProfile
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import java.io.File

/**
 * Fine-tune mode: everything needed to add proper support for one phone. Probe the cameras, export the report,
 * write a profile from it on a computer, import the profile here and try it without rebuilding the app.
 */
@Composable
fun FineTuneScreen(activity: MainActivity, cam: CameraController, prefs: Prefs, onBack: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var active by remember { mutableStateOf<JSONObject?>(null) }
    var report by remember { mutableStateOf<File?>(null) }
    var showLog by remember { mutableStateOf(false) }
    var probe by remember { mutableStateOf<ActiveProbe?>(null) }
    var hunt by remember { mutableStateOf<JSONObject?>(null) }
    var hunter by remember { mutableStateOf<FeatureHunt?>(null) }
    val compat = prefs[P.compatMode]
    val profile = cam.catalog.profile

    DisposableEffect(Unit) {
        onDispose {
            probe?.cancelled = true
            hunter?.cancelled = true
        }
    }

    val app = activity.applicationContext
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val f = report
        if (uri != null && f != null) {
            // On the app's own thread: it goes on when this page, or the app's screen, is left.
            ReportExporter.worker.execute {
                val ok = ReportExporter.saveTo(app, f, uri)
                main.post { Toast.makeText(app, if (ok) "Report saved" else "Could not save the report", Toast.LENGTH_SHORT).show() }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching { activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            val err = if (text == null) "Cannot read the file" else DeviceProfile.import(activity, text)
            Toast.makeText(activity, err ?: "Profile imported", Toast.LENGTH_LONG).show()
            if (err == null) cam.reload()
        }
    }

    fun buildReport(then: (File) -> Unit) {
        if (busy != null) return
        busy = "Collecting"
        cam.logState("report export")
        val a = active
        val hn = hunt
        // Built on the app's own thread, so that it is finished even when this page is left meanwhile.
        ReportExporter.worker.execute {
            val f = runCatching { ReportExporter.build(app, cam.catalog, prefs, a, hn) { s -> main.post { if (busy != null) busy = s } } }
                .onFailure { FLog.e("finetune", "Report failed", it) }.getOrNull()
            main.post {
                busy = null
                if (f == null) Toast.makeText(app, "Could not build the report", Toast.LENGTH_LONG).show()
                else {
                    report = f
                    then(f)
                }
            }
        }
    }

    /** Built and written in one go, with nothing in between that needs this screen. */
    fun saveReport() {
        if (busy != null) return
        busy = "Collecting"
        cam.logState("report export")
        val a = active
        val hn = hunt
        ReportExporter.worker.execute {
            val f = runCatching { ReportExporter.build(app, cam.catalog, prefs, a, hn) { s -> main.post { if (busy != null) busy = s } } }
                .onFailure { FLog.e("finetune", "Report failed", it) }.getOrNull()
            val where = f?.let { ReportExporter.saveToDownloads(app, it) }
            main.post {
                busy = null
                if (f != null) report = f
                Toast.makeText(app, if (where != null) "Saved to $where" else "Could not save the report", Toast.LENGTH_LONG).show()
            }
        }
    }

    PageFrame(
        "Device support", onBack,
        top = {
            busy?.let {
                Text(it, color = c.onSurface, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
    ) {
        Column {
            Section("This phone")
            Item(
                "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                "Device ${android.os.Build.DEVICE}, Android ${android.os.Build.VERSION.RELEASE}\n" +
                    "${cam.catalog.all.size} cameras in use: " + cam.catalog.all.joinToString { it.id + if (it.hidden) "*" else "" } +
                    (if (cam.catalog.all.any { it.hidden }) "  (* hidden id)" else "") + "\n" +
                    "Profile: " + (profile?.let { "${it.name} (${it.source})" } ?: if (compat) "not used in compatibility mode" else "none"),
            )
            Toggle(
                prefs, P.compatMode, "Compatibility mode",
                "On: the plain settings every phone has to support (binned photos, 1080p at 30 fps in H.264, no HDR formats, no " +
                    "hidden lenses, profiles or vendor tags). Off: everything the phone offers is used.",
            )

            Section("Fine-tune switches")
            Toggle(prefs, P.hiddenCameras, "Use hidden camera ids", "Lenses the phone does not list but still answers for", enabled = !compat)
            Toggle(prefs, P.useProfile, "Use the device profile", enabled = !compat)
            Toggle(prefs, P.vendorTags, "Send the profile's vendor tags", enabled = !compat)
            Toggle(
                prefs, P.dualTry, "Try front and back together",
                "Dual view offers both sides only where the phone says they run together. On: it is tried anyway; if they do not, the app says so.",
                enabled = !compat,
            )
            Toggle(
                prefs, P.keepOpen, "Keep the camera open between modes",
                "Changing the mode or a setting then only swaps the streams, which is quicker. Off: the camera is closed and opened each time.",
                enabled = !compat,
            )
            Toggle(
                prefs, P.supportCheck, "Ask the camera before trying a layout",
                "Skips stream layouts the camera says it cannot do, without trying them. Off: every layout is tried and timed out.",
                enabled = !compat,
            )
            Choice(
                prefs, P.forcedCamera, "Open a specific camera",
                listOf("" to "Automatic (lens buttons)") + cam.catalog.all.map {
                    it.id to "${it.id}  ${if (it.isFront) "front" else "back"}  ${"%.0f".format(it.megapixels)} MP  ${"%.0f".format(it.eqFocal)} mm" + if (it.hidden) "  hidden" else ""
                },
                enabled = !compat,
            )
            Toggle(prefs, P.debugOverlay, "Live numbers in the viewfinder", "Camera id, active lens, ISO, shutter, focus, fps, 3A states", enabled = !compat)
            Toggle(prefs, P.verboseLog, "Verbose log", "Adds every capture result with its vendor tags and four viewfinder results a second")
            Toggle(prefs, P.pretendSlow, "Slow motion from any video", "Slow-mo is offered on every camera and plays what it records at half its pace: for trying out how a recording is slowed down")
            Toggle(prefs, P.pretendDark, "Pretend it is dark", "Photo behaves as in a dark room (Night comes on by itself), for trying that out in daylight. Switch it off again afterwards")

            Section("Report")
            Item(
                "Run the active test",
                if (active != null) "Done: ${active!!.length()} cameras tested. It will be included in the report."
                else "Opens every camera, tries the stream layouts and times a capture. Takes a minute; nothing is saved to the gallery.",
                enabled = busy == null && activity.hasCameraPermission(),
            ) {
                busy = "Starting"
                scope.launch {
                    delay(700) // the viewfinder is gone with this screen; give the camera time to close
                    val p = ActiveProbe(cam.catalog)
                    probe = p
                    cam.probing = true
                    val result = withContext(Dispatchers.IO) {
                        runCatching { p.run { busy = it } }.onFailure { FLog.e("finetune", "Active test failed", it) }.getOrNull()
                    }
                    cam.probing = false
                    probe = null
                    active = result
                    busy = null
                    Toast.makeText(activity, if (result != null) "Active test finished" else "Active test failed", Toast.LENGTH_SHORT).show()
                }
            }
            val known = cam.catalog.recipes.size
            Item(
                "Run the feature hunt",
                "Tries the phone makers' own ways ($known known) to more than the camera lists: full sensor photos, higher frame rates. " +
                    "Point the phone at something detailed and well lit, and hold it still. Takes up to a few minutes; nothing is saved to the gallery. " +
                    "What works is used from then on.",
                enabled = busy == null && activity.hasCameraPermission(),
            ) {
                busy = "Starting"
                scope.launch {
                    delay(700)
                    val f = FeatureHunt(cam.catalog)
                    hunter = f
                    cam.probing = true
                    val result = withContext(Dispatchers.IO) {
                        runCatching { f.run { busy = it } }.onFailure { FLog.e("finetune", "Feature hunt failed", it) }.getOrNull()
                    }
                    cam.probing = false
                    hunter = null
                    hunt = result
                    busy = null
                    cam.winsChanged()
                    Toast.makeText(activity, if (result != null) "Feature hunt finished" else "Feature hunt failed", Toast.LENGTH_SHORT).show()
                }
            }
            hunt?.let { h ->
                val lines = remember(h) { FeatureHunt.summary(h) }
                Text(
                    if (lines.isEmpty()) "Nothing to try: no camera of this phone lists the keys a known way needs." else lines.joinToString("\n"),
                    color = c.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceVariant).padding(12.dp),
                )
            }
            Toggle(
                prefs, P.huntUnsure, "Use what could not be confirmed",
                "A size that arrived in the hunt, but in a scene too plain to tell real detail from a scaled-up picture",
                enabled = !compat,
            ) { cam.winsChanged() }
            Item("Share the report", "A zip with the probe, the test results, settings and logs. No photos, no location.", enabled = busy == null) {
                buildReport { f -> runCatching { activity.startActivity(ReportExporter.shareIntent(activity, f)) } }
            }
            Item("Save the report", "Into Download/${ReportExporter.FOLDER}, at once", enabled = busy == null) { saveReport() }
            Item("Save the report as…", "Choose the place; the file is written when you are back here", enabled = busy == null) {
                buildReport { f -> runCatching { saveLauncher.launch(f.name) } }
            }

            Section("Device profile")
            Item("Import a profile", "A JSON file written from a report (format: docs/PROFILES.md)", enabled = busy == null) {
                runCatching { importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) }
            }
            Item("Remove the imported profile", enabled = DeviceProfile.importedFile(activity).isFile) {
                DeviceProfile.clearImported(activity)
                cam.reload()
                Toast.makeText(activity, "Imported profile removed", Toast.LENGTH_SHORT).show()
            }
            if (profile != null && profile.notes.isNotEmpty()) Item("Profile notes", profile.notes)

            Section("Log")
            Item(if (showLog) "Hide the log" else "Show the log", "The last lines of this session") { showLog = !showLog }
            if (showLog) {
                val lines = remember(busy) { FLog.snapshot().takeLast(300).joinToString("\n") }
                Text(
                    lines, color = c.onSurfaceVariant, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceVariant).horizontalScroll(rememberScrollState()).padding(10.dp),
                )
            }
        }
    }
}
