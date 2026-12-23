package red.elevated.ossfocus.ui

import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Bookmarks
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.SystemClock
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Exposure
import androidx.compose.material.icons.filled.FilterVintage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HdrOff
import androidx.compose.material.icons.filled.HdrOn
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.LocalFlorist
import androidx.compose.material.icons.filled.RawOff
import androidx.compose.material.icons.filled.RawOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import red.elevated.ossfocus.MainActivity
import red.elevated.ossfocus.camera.CamEvent
import red.elevated.ossfocus.camera.CamState
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.Live
import red.elevated.ossfocus.camera.Mode
import red.elevated.ossfocus.camera.Switching
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.settings.BoolPref
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import red.elevated.ossfocus.camera.PanoType
import red.elevated.ossfocus.camera.PanoMath

@Composable
fun CameraScreen(activity: MainActivity, cam: CameraController, prefs: Prefs, onSettings: () -> Unit, onModes: () -> Unit) {
    val st by cam.state.collectAsState()
    val live by cam.live.collectAsState()
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val c = MaterialTheme.colorScheme

    // Icons follow the way the phone is held; take the short way round.
    val orientation = activity.deviceOrientation.intValue
    var rotTarget by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(orientation) {
        val want = -orientation.toFloat()
        var d = (want - rotTarget) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        rotTarget += d
    }
    val rot by animateFloatAsState(rotTarget, label = "icons")

    var blink by remember { mutableStateOf(false) }
    // The open sheet: null, "quick" (optionally "quick/<page>") or "more". The open tool row: null, "ev" or "look".
    var panel by remember { mutableStateOf<String?>(null) }
    var tool by remember { mutableStateOf<String?>(null) }
    // The zoom slider or wheel is on screen: the buttons beside the lens buttons make room.
    var zooming by remember { mutableStateOf(false) }
    LaunchedEffect(st.mode, st.front) {
        panel = null
        if ((st.mode.video || st.mode == Mode.PRO) && tool != "preset") tool = null
    }
    val lookMatrix = if (st.mode.video || st.mode == Mode.PANORAMA || st.mode == Mode.DOCUMENT) null else red.elevated.ossfocus.media.Looks.matrixFor(prefs[P.look], prefs[P.lookStrength])
    var screenFlash by remember { mutableStateOf(false) }
    var qr by remember { mutableStateOf<String?>(null) }
    var hasPermission by remember { mutableStateOf(activity.hasCameraPermission()) }
    LaunchedEffect(st.error, st.ready) { hasPermission = activity.hasCameraPermission() }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) hasPermission = activity.hasCameraPermission()
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val grid = prefs[P.grid]
    val showLevel = prefs[P.level]
    val showHistogram = prefs[P.histogram]
    val showOverlay = prefs[P.peaking] || prefs[P.zebra]
    val showDebug = !prefs[P.compatMode] && prefs[P.debugOverlay]
    // What only needs to look at the picture reads the viewfinder itself, small: no stream of the camera's is used.
    var viewRef by remember { mutableStateOf<PreviewTextureView?>(null) }
    val tap = remember { ViewTap() }
    DisposableEffect(Unit) { onDispose { tap.release() } }
    var tapHist by remember { mutableStateOf<IntArray?>(null) }
    var wave by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    val tiltKind = if (st.mode == Mode.PHOTO) prefs[P.tiltShift] else "off"
    // What stays sharp, in the upright view: the rule the finished photo is made by.
    val tiltSpec by rememberUpdatedState(
        if (tiltKind == "off") {
            null
        } else {
            red.elevated.ossfocus.media.TiltShift.Spec(
                tiltKind == "circle", st.focus?.x ?: 0.5f, st.focus?.y ?: 0.5f, prefs[P.tiltWidth].coerceIn(4, 60) / 100f, (prefs[P.tiltAngle] - orientation).toFloat(),
            )
        },
    )
    var soft by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(viewRef, tiltKind != "off", st.ready) {
        val v = viewRef
        if (v == null || tiltKind == "off" || !st.ready) {
            soft = null
            return@LaunchedEffect
        }
        // Its own small copy of the viewfinder: shown large it is as soft as the blur will be. What stays sharp is cut
        // out of the copy itself, so the screen only has a plain picture to draw.
        val sw = 96
        val sh = (96L * v.height / v.width.coerceAtLeast(1)).toInt().coerceIn(48, 320)
        val bmp = android.graphics.Bitmap.createBitmap(sw, sh, android.graphics.Bitmap.Config.ARGB_8888)
        val px = IntArray(sw * sh)
        try {
            while (true) {
                val spec = tiltSpec
                if (v.isAvailable && spec != null) {
                    runCatching { v.getBitmap(bmp) }
                    // Softened here, not by a blur layer over the whole screen: the same on every Android, and next to no work.
                    bmp.getPixels(px, 0, sw, 0, 0, sw, sh)
                    red.elevated.ossfocus.media.TiltShift.blur(px, sw, sh, 1)
                    red.elevated.ossfocus.media.TiltShift.fade(px, sw, sh, spec)
                    soft = android.graphics.Bitmap.createBitmap(px, sw, sh, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                delay(70)
            }
        } finally {
            bmp.recycle()
        }
    }
    // A viewing table for the viewfinder alone: the flat profile seen with ordinary contrast, or a table of the user's.
    val lutChoice = prefs[P.viewLut]
    val flatNow = st.mode == Mode.VIDEO && st.proVideo && st.flatAvailable && prefs[P.videoProfile] == "flat"
    val lutKey = if (!st.mode.video || prefs[P.compatMode]) "off" else if (lutChoice == "file") "file:" + prefs[P.viewLutName] else if (lutChoice == "flat" && flatNow) "flat" else "off"
    val viewLut = remember(lutKey) {
        when {
            lutKey == "flat" -> red.elevated.ossfocus.media.ViewLut.forFlat()
            lutKey.startsWith("file:") -> runCatching {
                val f = java.io.File(activity.filesDir, red.elevated.ossfocus.media.ViewLut.FILE)
                if (f.exists()) red.elevated.ossfocus.media.ViewLut.parseCube(f.readText(), prefs[P.viewLutName]) else null
            }.getOrNull()
            else -> null
        }
    }
    val showWave = prefs[P.waveform] && (st.mode == Mode.PRO || st.mode.video)
    val filming = st.mode.video
    val needScope = st.ready && (showWave || (showHistogram && filming))
    LaunchedEffect(viewRef, needScope, showWave, showHistogram, filming) {
        val v = viewRef
        if (v == null || !needScope) {
            tapHist = null
            wave = null
            return@LaunchedEffect
        }
        while (true) {
            if (tap.grab(v)) {
                tapHist = if (showHistogram && filming) tap.histogram() else null
                wave = if (showWave) tap.waveform().asImageBitmap() else null
            }
            delay(110)
        }
    }
    // Focus and exposure go with the thing that was tapped: its picture is searched for in each small frame.
    val focusNow by rememberUpdatedState(st.focus)
    val focusId = st.focus?.id
    val follow = prefs[P.trackFocus] && !prefs[P.compatMode]
    LaunchedEffect(viewRef, focusId, follow) {
        val v = viewRef ?: return@LaunchedEffect
        val mark = focusNow ?: return@LaunchedEffect
        if (!follow || mark.state == red.elevated.ossfocus.camera.FocusMark.LOCKED || !tap.grab(v)) return@LaunchedEffect
        val tracker = red.elevated.ossfocus.camera.PatchTracker(tap.w, tap.h)
        if (!tracker.start(tap.luma, mark.x, mark.y)) {
            FLog.d("ui", "Tapped spot is too plain to be followed")
            return@LaunchedEffect
        }
        var sentX = mark.x
        var sentY = mark.y
        while (true) {
            delay(80)
            val now = focusNow ?: break
            if (now.id != focusId || now.state == red.elevated.ossfocus.camera.FocusMark.LOCKED || now.state == red.elevated.ossfocus.camera.FocusMark.FAILED) break
            if (!tap.grab(v)) continue
            val at = tracker.track(tap.luma)
            if (!tracker.active) {
                cam.followLost()
                break
            }
            if (at != null && now.state == red.elevated.ossfocus.camera.FocusMark.OK && (abs(at.first - sentX) > 0.012f || abs(at.second - sentY) > 0.012f)) {
                sentX = at.first
                sentY = at.second
                cam.followFocus(at.first, at.second)
            }
        }
    }
    val pocket = rememberPocket(activity, prefs[P.pocketMode])
    val inPocket by rememberUpdatedState(pocket)
    val dark by cam.screenDark.collectAsState()
    LaunchedEffect(dark) { activity.dimScreen(dark) }

    LaunchedEffect(Unit) {
        cam.events.collect { e ->
            when (e) {
                is CamEvent.Toast -> Toast.makeText(activity, e.text, Toast.LENGTH_SHORT).show()
                is CamEvent.Shutter -> {
                    if (prefs[P.haptics]) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    scope.launch {
                        blink = true
                        delay(70)
                        blink = false
                    }
                }
                is CamEvent.Tick -> if (prefs[P.haptics]) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                is CamEvent.Qr -> qr = e.text
                is CamEvent.ScreenFlash -> {
                    screenFlash = e.on
                    activity.applyBrightness(forceMax = e.on)
                }
                is CamEvent.IntentResult -> activity.finishWithResult(e.uri, e.ok)
            }
        }
    }

    // Hardware keys
    val state by rememberUpdatedState(st)
    DisposableEffect(Unit) {
        var held = false
        var filmKey = false
        var filmKeyAt = 0L
        activity.keyHandler = handler@{ key, down, repeat ->
            // In a pocket nothing reacts, keys included.
            if (inPocket) return@handler true
            val action = when (key) {
                KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_HEADSETHOOK -> "shutter"
                KeyEvent.KEYCODE_FOCUS -> return@handler true
                else -> prefs[P.volumeKeys]
            }
            val up = key == KeyEvent.KEYCODE_VOLUME_UP
            when (action) {
                "shutter" -> {
                    if (down && repeat == 0 && state.mode.video) {
                        // Filming, the key is the record button: a short press starts and stops, held it films until it is let go.
                        filmKey = true
                        filmKeyAt = android.os.SystemClock.uptimeMillis()
                        cam.recordDown()
                    } else if (filmKey) {
                        if (!down) {
                            filmKey = false
                            cam.recordUp(android.os.SystemClock.uptimeMillis() - filmKeyAt >= android.view.ViewConfiguration.getLongPressTimeout())
                        }
                    } else if (down && repeat == 5 && !held) {
                        held = true
                        cam.shutterHold(true)
                    } else if (!down) {
                        if (held) cam.shutterHold(false) else cam.shutter()
                        held = false
                    }
                    true
                }
                "zoom" -> {
                    if (down) cam.setZoom(state.zoom * (if (up) 1.07f else 1f / 1.07f), gesture = false)
                    true
                }
                "ev" -> {
                    if (down) cam.setEv(state.ev + (if (up) 1 else -1))
                    true
                }
                else -> false
            }
        }
        onDispose { activity.keyHandler = null }
    }

    BackHandler(enabled = st.countdown > 0) { cam.cancelCountdown() }
    BackHandler(enabled = dark) { cam.setScreenDark(false) }
    BackHandler(enabled = panel != null || tool != null) {
        val open = panel
        if (open != null) panel = if (open.contains('/')) "quick" else null else tool = null
    }

    Box(Modifier.fillMaxSize().background(Vf.background)) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val density = LocalDensity.current
            val barHeight = 52.dp
            var controlsHeight by remember { mutableStateOf(232.dp) }
            val upright = st.sensorOrientation % 180 != 0
            val ratio = if (upright) st.previewSize.height.toFloat() / st.previewSize.width else st.previewSize.width.toFloat() / st.previewSize.height
            val w = min(maxWidth.value, maxHeight.value * ratio).dp
            val h = w / ratio
            // 4:3 and 1:1 sit between the top bar and the controls; taller pictures run underneath them.
            val free = maxHeight - barHeight - controlsHeight - h
            val top = when {
                free > 0.dp -> barHeight + free / 2
                barHeight + h <= maxHeight -> barHeight
                else -> 0.dp
            }
            // How much of the picture's lower edge the controls cover; bottom overlays stay above that.
            val covered = (top + h - (maxHeight - controlsHeight)).coerceAtLeast(0.dp)

            Box(Modifier.align(Alignment.TopCenter).offset(y = top).size(w, h).clip(RoundedCornerShape(20.dp))) {
                // Zoom past what the camera reaches: the app enlarges the middle of what it gets, here as in the photo.
                // Panoramas taken frame by frame: the live picture small in the middle of a dark space the frames hang in.
                val space = st.mode == Mode.PANORAMA && st.panoType != PanoType.SWEEP
                val viewScale = if (space) PanoMath.SPACE_VIEW else st.enlarge
                if (space) {
                    Box(Modifier.fillMaxSize().background(Color.Black))
                    PanoShots(cam)
                }
                Box(Modifier.fillMaxSize().graphicsLayer { scaleX = viewScale; scaleY = viewScale }) {
                    if (hasPermission) Preview(cam, st.previewSize, activity, lookMatrix, viewLut) { viewRef = it }
                    if (showOverlay) {
                        val an by cam.analyzer.out.collectAsState()
                        an.overlay?.let {
                            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.None)
                        }
                    }
                }
                PreviewGestures(cam, st, prefs)
                if (!space) GridOverlay(grid)
                if (st.mode == Mode.DOCUMENT) {
                    val an by cam.analyzer.out.collectAsState()
                    DocOutline(an.quad)
                }
                if (tiltKind != "off" && st.ready) {
                    TiltOverlay(soft, tiltKind == "circle", st.focus?.x ?: 0.5f, st.focus?.y ?: 0.5f, prefs[P.tiltWidth], (prefs[P.tiltAngle] - orientation).toFloat())
                }
                if (st.mode == Mode.PANORAMA && st.ready) PanoOverlay(st, cam)
                if (showLevel) LevelOverlay()
                if (st.ready && st.focus == null && viewScale <= 1.01f) FaceOverlay(live.faces)
                FocusOverlay(st.focus)

                if (st.switching == Switching.MODE || !st.ready && st.switching != Switching.LENS) {
                    Box(Modifier.fillMaxSize().background(Vf.background))
                }
                if (blink) Box(Modifier.fillMaxSize().background(Vf.background))

                // Inside the picture, top: recording clock or capture info, histogram
                Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        if (st.recording) RecordingClock(st, if (st.recordAudio) cam.audioLevel.collectAsState().value else -1f)
                        else if (st.longRunning) LongClock(st)
                        else if (st.infoLine.isNotEmpty()) InfoBox(st.infoLine + if (st.engine.isNotEmpty()) "  ·  ${st.engine}" else "")
                        if (showDebug) {
                            Spacer(Modifier.height(4.dp))
                            InfoBox(debugText(st, live), mono = true)
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        if (showHistogram) {
                            val an by cam.analyzer.out.collectAsState()
                            HistogramView(an.histogram ?: tapHist)
                        }
                        wave?.let {
                            if (showHistogram) Spacer(Modifier.height(4.dp))
                            Image(
                                it, "Waveform", Modifier.size(128.dp, 64.dp).clip(RoundedCornerShape(6.dp)),
                                contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.None,
                            )
                        }
                    }
                }

                if (st.countdown > 0) {
                    Text(
                        st.countdown.toString(), fontSize = 96.sp, fontWeight = FontWeight.Light, color = Vf.content,
                        modifier = Modifier.align(Alignment.Center).rotate(rot),
                    )
                }
                if (st.mode == Mode.DOCUMENT) DocFilters(prefs, Modifier.align(Alignment.TopCenter).padding(top = 46.dp))
                if (st.mode == Mode.PANORAMA && st.panoTypes.size > 1 && !st.longRunning) {
                    PanoTypes(st, Modifier.align(Alignment.TopCenter).padding(top = 46.dp)) { cam.setPanoType(it) }
                }
                if (prefs[P.teleprompter] && st.mode == Mode.VIDEO) {
                    Teleprompter(prefs, rot, Modifier.align(Alignment.TopCenter).padding(top = 34.dp))
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = covered).padding(10.dp)) {
                    // A dark scene in Photo: one tap away from the night mode.
                    if (prefs[P.autoNight] == "offer" && st.mode == Mode.PHOTO && Mode.NIGHT in st.modes && st.capturing == 0 && live.iso >= 1600 && live.exposureNs >= 30_000_000L) {
                        Row(
                            Modifier.clip(CircleShape).background(Vf.chip).clickable { cam.nightHere() }.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Nightlight, null, Modifier.size(14.dp), tint = c.primary)
                            Text("  Dark scene: use Night", color = Vf.content, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    if (st.nightAuto && !st.longRunning && st.capturing == 0) {
                        // Night that came on by itself, on the Photo tab: one tap takes it off, and off it stays until it was light once.
                        Row(
                            Modifier.clip(CircleShape).background(Vf.chip).clickable { cam.setMode(Mode.PHOTO) }.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Nightlight, null, Modifier.size(14.dp), tint = c.primary)
                            Text("  Night  ", color = Vf.content, fontSize = 12.sp)
                            Icon(Icons.Filled.Close, "Night off for this scene", Modifier.size(14.dp), tint = Vf.content)
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    if (st.astro) {
                        Row(Modifier.clip(CircleShape).background(Vf.chip).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (st.longRunning) "Collecting light: leave the phone standing still. The shutter stops early and keeps what there is"
                                else "Stars: stand the phone somewhere steady, then press the shutter",
                                color = Vf.content, fontSize = 12.sp,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    if (st.mode == Mode.PANORAMA) {
                        PanoHint(st, cam)
                        Spacer(Modifier.height(6.dp))
                    }
                    if (st.processing > 0) {
                        Row(
                            Modifier.clip(CircleShape).background(Vf.chip).padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Vf.content)
                            Text(if (st.progress in 0..100) "  Processing ${st.progress}%" else "  Processing", color = Vf.content, fontSize = 12.sp)
                        }
                    }
                    // Exposure compensation next to a touch-focus mark
                    if (st.focus != null && st.evMax > st.evMin && st.mode != Mode.PRO) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            Modifier.fillMaxWidth().clip(CircleShape).background(Vf.chip).padding(start = 14.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("EV %+.1f".format(st.ev * st.evStep), color = Vf.content, fontSize = 12.sp)
                            Slider(
                                value = st.ev.toFloat(), onValueChange = { cam.setEv(Math.round(it)) },
                                valueRange = st.evMin.toFloat()..st.evMax.toFloat(),
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).height(40.dp),
                            )
                            TextButton(onClick = { cam.clearFocus() }) { Text(if (st.aeLocked) "Unlock" else "Reset") }
                        }
                    }
                }
                qr?.let { text -> QrBar(text, activity, Modifier.align(Alignment.TopCenter)) { qr = null } }

                (st.error ?: if (!hasPermission) "OSS Focus needs the camera permission" else null)?.let { err ->
                    Column(
                        Modifier.fillMaxSize().background(Vf.background).padding(24.dp),
                        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(err, color = Vf.content)
                        if (!hasPermission) {
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { activity.requestPermissions(force = true) }) { Text("Grant permission") }
                        }
                    }
                }
            }

            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(if (top < barHeight) Vf.scrim else Color.Transparent)) {
                TopBar(
                    st, prefs, rot, cam, panelOpen = panel?.startsWith("quick") == true,
                    onPanel = { panel = if (panel?.startsWith("quick") == true) null else "quick" },
                    onPage = { panel = "quick/$it" },
                )
            }

            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                val proOn = st.mode == Mode.PRO || st.proVideo
                val evPossible = !proOn && st.evMax > st.evMin && st.evStep > 0f
                val tunePossible = evPossible || (!proOn && st.vendor < 0 && (st.tuneShadows || st.tuneWarmth))
                val lookPossible = !st.mode.video && st.mode != Mode.PANORAMA && st.mode != Mode.DOCUMENT
                // Tool rows lie over the picture's lower edge; they do not push the picture around.
                if (tool == "ev" && tunePossible) TuneRow(st, evPossible, onEv = { cam.setEv(it) }, onTune = { s, w -> cam.setTune(s, w) })
                if (tool == "look" && lookPossible) LookStrip(prefs)
                if (tool == "preset" && proOn) PresetRow(st, prefs, onPro = { cam.setPro(it) }, onEv = { cam.setEv(it) })
                Column(
                    Modifier.fillMaxWidth()
                        .background(if (covered > 0.dp) Vf.scrim else Color.Transparent)
                        .onSizeChanged { controlsHeight = with(density) { it.height.toDp() } },
                ) {
                Box(Modifier.fillMaxWidth()) {
                    ZoomStrip(
                        st, rot, wheel = prefs[P.zoomSlide] == "dial", onStop = { cam.lensButton(it) }, onZoom = { cam.setZoom(it) }, onLock = { cam.lockLens(it) },
                        onActive = { zooming = it },
                    )
                    if (tunePossible && !zooming) {
                        SideButton(
                            Icons.Filled.Exposure, "Brightness, shadows, warmth", tool == "ev" || st.ev != 0 || st.shadows != 0 || st.warmth != 0, rot,
                            Modifier.align(Alignment.CenterStart).padding(start = 16.dp),
                        ) { tool = if (tool == "ev") null else "ev" }
                    }
                    if (lookPossible && !zooming) {
                        SideButton(
                            Icons.Filled.FilterVintage, "Looks", tool == "look" || lookMatrix != null, rot,
                            Modifier.align(Alignment.CenterEnd).padding(end = 16.dp),
                        ) { tool = if (tool == "look") null else "look" }
                    }
                }
                if (proOn) ProPanel(st, live, onPro = { cam.setPro(it) }, onEv = { cam.setEv(it) })
                if (tiltKind != "off" && tool == null) TiltRow(prefs)
                if (st.mode == Mode.LONGEXP) LongRow(st, prefs)
                if (st.strengthName != null && st.vendor >= 0) StrengthRow(st) { cam.setStrength(it) }
                ModeStrip(st, onMode = { cam.setMode(it) }, onMore = { panel = if (panel == "more") null else "more" })
                ShutterRow(
                    st, rot, locked = activity.isLocked,
                    onShutter = { cam.shutter() },
                    onHold = { cam.shutterHold(it) },
                    onRecord = { down, held -> if (down) cam.recordDown() else cam.recordUp(held) },
                    onSlideZoom = { cam.setZoom(it) },
                    onGallery = { st.lastUri?.let { openMedia(activity, it, st.lastIsVideo) } },
                    onFlip = { cam.flip() },
                    onPause = { cam.pauseResume() },
                    onSnapshot = { cam.snapshot() },
                    // Pro: stored value sets on the left, photo / video on the right. Dual view: a photo of both pictures.
                    left = if (proOn) {
                        { SideButton(Icons.Filled.Bookmarks, "Stored settings", tool == "preset", rot) { tool = if (tool == "preset") null else "preset" } }
                    } else if (st.mode == Mode.DUAL && !st.recording) {
                        { SideButton(Icons.Filled.PhotoCamera, "Photo of both pictures", false, rot) { cam.dualPhoto() } }
                    } else {
                        null
                    },
                    right = if (proOn && Mode.VIDEO in st.modes && Mode.PRO in st.modes) {
                        {
                            SideButton(
                                if (st.proVideo) Icons.Filled.PhotoCamera else Icons.Filled.Videocam,
                                if (st.proVideo) "Pro photo" else "Pro video", st.proVideo, rot,
                            ) { cam.setProVideo(!st.proVideo) }
                        }
                    } else {
                        null
                    },
                )
                }
            }
            // Sheets: over the lower part of the picture, closed by a tap anywhere else.
            panel?.let { open ->
                Box(
                    Modifier.fillMaxSize()
                        .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) { panel = null },
                ) {
                    val place = Modifier.align(Alignment.BottomCenter).padding(bottom = (controlsHeight - 8.dp).coerceAtLeast(0.dp))
                    if (open == "more") {
                        MoreSheet(st, onMode = {
                            panel = null
                            cam.setMode(it)
                        }, onEdit = {
                            panel = null
                            onModes()
                        }, modifier = place)
                    } else {
                        QuickPanel(
                            st, prefs, cam, page = open.substringAfter('/', ""),
                            onPage = { panel = if (it.isEmpty()) "quick" else "quick/$it" },
                            onSettings = {
                                panel = null
                                onSettings()
                            },
                            modifier = place,
                        )
                    }
                }
            }
        }
        if (prefs[P.floatShutter] && st.ready && !dark && !pocket) {
            FloatingShutter(prefs, st.recording, st.mode.video, onShutter = { cam.shutter() }) { down -> if (down) cam.recordDown() else cam.recordUp(true) }
        }
        if (screenFlash) Box(Modifier.fillMaxSize().background(Color.White))
        if (dark) {
            // Filming with the screen dark: black, as dim as it goes, and deaf to everything but two taps.
            Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures(onDoubleTap = { cam.setScreenDark(false) }) })
        }
        if (pocket) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.92f)).pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                    Text("Pocket mode", color = Vf.content, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text("The top of the phone is covered. Nothing reacts until it is uncovered.", color = Vf.dim, fontSize = 14.sp)
                }
            }
        }
    }
}

/**
 * A second shutter button that stays where it is dragged to. Filming, it can be held like the main one: it films
 * until it is let go. As a drag moves it, the hold only counts once the finger has rested on it for longer than a tap.
 */
@Composable
private fun FloatingShutter(prefs: Prefs, recording: Boolean, filming: Boolean, onShutter: () -> Unit, onHold: (Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val size = 60.dp
        val sPx = with(LocalDensity.current) { size.toPx() }
        val roomX = (constraints.maxWidth - sPx).coerceAtLeast(1f)
        val roomY = (constraints.maxHeight - sPx).coerceAtLeast(1f)
        var x by remember(roomX) { mutableFloatStateOf(prefs[P.floatX].coerceIn(0, 1000) / 1000f * roomX) }
        var y by remember(roomY) { mutableFloatStateOf(prefs[P.floatY].coerceIn(0, 1000) / 1000f * roomY) }
        val tapHandler by rememberUpdatedState(onShutter)
        val holdHandler by rememberUpdatedState(onHold)
        val film by rememberUpdatedState(filming)
        Box(
            Modifier
                .offset { androidx.compose.ui.unit.IntOffset(Math.round(x), Math.round(y)) }
                .size(size).clip(CircleShape).background(Vf.chip)
                // Its own gestures below, so what a button tells the screen reader is said here.
                .semantics {
                    contentDescription = "Shutter"
                    role = Role.Button
                    onClick(label = "Shutter") {
                        tapHandler()
                        true
                    }
                }
                .pointerInput(roomX, roomY) {
                    val slop = viewConfiguration.touchSlop
                    val tapMs = viewConfiguration.longPressTimeoutMillis
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        first.consume()
                        val t0 = first.uptimeMillis
                        var last = t0
                        var gone = androidx.compose.ui.geometry.Offset.Zero
                        // 0: not decided yet, 1: the button is being moved, 2: it is held to film
                        var what = 0
                        var letGo = false
                        try {
                            while (true) {
                                val wait = what == 0 && film
                                val ev = if (wait) this.withTimeoutOrNull((tapMs - (last - t0)).coerceAtLeast(1L)) { awaitPointerEvent() } else awaitPointerEvent()
                                val ch = ev?.changes?.firstOrNull { it.id == first.id }
                                if (ev != null && ch == null) {
                                    letGo = true
                                    break
                                }
                                if (ch != null) {
                                    last = ch.uptimeMillis
                                    if (!ch.pressed) {
                                        ch.consume()
                                        letGo = true
                                        break
                                    }
                                    val d = ch.positionChange()
                                    gone += d
                                    ch.consume()
                                    if (what == 0 && gone.getDistance() > slop) what = 1
                                    if (what == 1) {
                                        x = (x + d.x).coerceIn(0f, roomX)
                                        y = (y + d.y).coerceIn(0f, roomY)
                                    }
                                }
                                if (what == 0 && film && (ev == null || last - t0 >= tapMs)) {
                                    what = 2
                                    holdHandler(true)
                                }
                            }
                        } finally {
                            when (what) {
                                0 -> if (letGo) tapHandler()
                                1 -> {
                                    prefs[P.floatX] = Math.round(x / roomX * 1000f)
                                    prefs[P.floatY] = Math.round(y / roomY * 1000f)
                                }
                                else -> holdHandler(false)
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(42.dp).clip(if (recording) RoundedCornerShape(8.dp) else CircleShape).background(if (recording) Vf.record else Vf.content))
        }
    }
}

/**
 * Pocket mode: true while the top of the phone is covered, if it was already covered when the app came to the
 * front. A hand over the sensor later on (holding the phone sideways) does not count.
 */
@Composable
private fun rememberPocket(activity: MainActivity, enabled: Boolean): Boolean {
    var pocket by remember { mutableStateOf(false) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, enabled) {
        val sm = activity.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
        val prox = if (enabled) sm.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY) else null
        var resumedAt = 0L
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        // Uncovered has to last a moment: cloth moving over the sensor is not the phone coming out.
        val over = Runnable {
            if (pocket) FLog.i("ui", "Pocket mode over: the top of the phone is uncovered")
            pocket = false
        }
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(e: android.hardware.SensorEvent) {
                val near = e.values[0] < min(prox?.maximumRange ?: 5f, 3f)
                main.removeCallbacks(over)
                if (!near) {
                    if (pocket) main.postDelayed(over, 400)
                } else if (!pocket && SystemClock.elapsedRealtime() - resumedAt < 1500) {
                    FLog.i("ui", "Pocket mode: the app came up with the top of the phone covered")
                    pocket = true
                }
            }

            override fun onAccuracyChanged(s: android.hardware.Sensor?, accuracy: Int) {}
        }
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                resumedAt = SystemClock.elapsedRealtime()
                prox?.let { sm.registerListener(listener, it, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) }
            } else if (e == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                sm.unregisterListener(listener)
                main.removeCallbacks(over)
                pocket = false
            }
        }
        lifecycle.addObserver(obs)
        onDispose {
            lifecycle.removeObserver(obs)
            sm.unregisterListener(listener)
            main.removeCallbacks(over)
            pocket = false
        }
    }
    return pocket
}

private fun openMedia(ctx: Context, uri: Uri, video: Boolean) {
    try {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, if (video) "video/*" else "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    } catch (e: Exception) {
        FLog.w("ui", "No viewer for $uri", e)
        Toast.makeText(ctx, "No gallery app found", Toast.LENGTH_SHORT).show()
    }
}

private fun debugText(st: CamState, l: Live): String =
    "cam ${st.camId}" + (l.physicalId?.let { " → $it" } ?: "") + "  zoom ${"%.2f".format(st.zoom)}\n" +
        "ISO ${l.iso}  ${shutterText(l.exposureNs)}  f/${"%.1f".format(l.aperture)}\n" +
        "focus ${"%.2f".format(l.focusDiopters)} dpt  ${"%.1f".format(l.fps)} fps\n" +
        "AF ${l.afState}  AE ${l.aeState}  AWB ${l.awbState}\n" +
        "${st.previewSize}  cap ${st.capturing}  proc ${st.processing}"

@Composable
private fun RecordingClock(st: CamState, level: Float) {
    val c = MaterialTheme.colorScheme
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(st.recordStart, st.paused) {
        while (!st.paused) {
            now = SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    val s = ((now - st.recordStart) / 1000).coerceAtLeast(0)
    Row(Modifier.clip(CircleShape).background(Vf.chip).padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(if (st.paused) Vf.dim else Vf.record))
        Text(
            // Slow motion: with the frames a second that really arrive, which is what it will be slowed by.
            "  %02d:%02d".format(s / 60, s % 60) + (if (st.paused) "  PAUSED" else "") + (if (st.slowFps > 0f) "  ·  %.0f fps".format(st.slowFps) else ""),
            color = Vf.content, fontSize = 13.sp, fontWeight = FontWeight.Bold,
        )
        if (level >= 0f) {
            // Sound level, by loudness as the ear takes it: full at the loudest, empty 48 dB below.
            val part = if (level <= 0.004f) 0f else (1f + 20f * kotlin.math.log10(level) / 48f).coerceIn(0f, 1f)
            Box(Modifier.padding(start = 8.dp).size(34.dp, 4.dp).clip(CircleShape).background(Vf.disabled)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(part).background(if (part > 0.96f) c.error else Vf.content))
            }
        }
    }
}

@Composable
private fun QrBar(text: String, ctx: Context, modifier: Modifier, onClose: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val isLink = text.startsWith("http://") || text.startsWith("https://")
    Row(
        modifier.fillMaxWidth().padding(8.dp).clip(RoundedCornerShape(16.dp)).background(c.surfaceContainerHigh).padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = c.onSurface, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (isLink) {
            TextButton(onClick = {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text))) }
                onClose()
            }) { Text("Open") }
        }
        TextButton(onClick = {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("QR", text))
            onClose()
        }) { Text("Copy") }
        TextButton(onClick = onClose) { Text("✕") }
    }
}

/** The viewfinder. The TextureView keeps showing its last frame while a lens switch is in progress. */
@Composable
private fun Preview(
    cam: CameraController, previewSize: Size, activity: MainActivity, look: FloatArray?, lut: red.elevated.ossfocus.media.ViewLut?,
    onView: (PreviewTextureView?) -> Unit,
) {
    DisposableEffect(Unit) { onDispose { onView(null) } }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            PreviewTextureView(ctx, cam).also(onView).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                        FLog.i("ui", "Viewfinder view ready, ${w}x$h px")
                        cam.setTexture(t)
                    }

                    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {
                        FLog.d("ui", "Viewfinder view resized to ${w}x$h px (camera buffer ${cam.bufferSize})")
                    }

                    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                        FLog.i("ui", "Viewfinder view destroyed")
                        cam.setTexture(null) // the controller releases it after closing the camera
                        return false
                    }

                    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
                }
            }
        },
        update = { v ->
            v.setLook(look)
            v.setViewLut(lut)
            v.post { applyTransform(v, previewSize, activity) }
        },
    )
}

/** Only needed when the display is not in its natural rotation (tablets locked to portrait). */
private fun applyTransform(v: TextureView, preview: Size, activity: MainActivity) {
    @Suppress("DEPRECATION")
    val rotation = activity.windowManager.defaultDisplay.rotation
    val vw = v.width.toFloat()
    val vh = v.height.toFloat()
    if (vw == 0f || vh == 0f) return
    val m = Matrix()
    val cx = vw / 2
    val cy = vh / 2
    if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
        val viewRect = RectF(0f, 0f, vw, vh)
        val bufferRect = RectF(0f, 0f, preview.height.toFloat(), preview.width.toFloat())
        bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
        m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = max(vh / preview.height, vw / preview.width)
        m.postScale(scale, scale, cx, cy)
        m.postRotate(90f * (rotation - 2), cx, cy)
    } else if (rotation == Surface.ROTATION_180) {
        m.postRotate(180f, cx, cy)
    }
    v.setTransform(m)
}

/** Tap to focus, long press to lock, pinch to zoom, sideways swipe to change mode. */
@Composable
private fun PreviewGestures(cam: CameraController, st: CamState, prefs: Prefs) {
    val state by rememberUpdatedState(st)
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { o ->
                        if (prefs[P.touchShutter] && !state.mode.video) cam.shutter()
                        else cam.focusAt(o.x / size.width, o.y / size.height, false)
                    },
                    onLongPress = { o -> cam.focusAt(o.x / size.width, o.y / size.height, true) },
                )
            }
            .pointerInput(Unit) {
                var swipe = 0f
                var lastSwitch = 0L
                var z = 1f
                var lastEvent = 0L
                detectTransformGestures { _, pan, zoomChange, _ ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastEvent > 300) {
                        swipe = 0f
                        z = state.zoom
                    }
                    lastEvent = now
                    if (abs(zoomChange - 1f) > 0.0005f) {
                        swipe = 0f
                        z = (z * zoomChange).coerceIn(state.zoomMin, state.zoomMax)
                        cam.setZoom(z)
                    } else if (abs(pan.x) > abs(pan.y) * 1.5f) {
                        swipe += pan.x
                        if (abs(swipe) > size.width * 0.22f && now - lastSwitch > 600 && !state.recording) {
                            // Swiping walks along the mode bar; a mode from "More" is left with its own ✕.
                            val bar = state.modes.take(state.stripCount)
                            val i = bar.indexOf(state.mode) + if (swipe < 0) 1 else -1
                            if (state.mode in bar && i in bar.indices && !state.longRunning) cam.setMode(bar[i])
                            lastSwitch = now
                            swipe = 0f
                        }
                    }
                }
            },
    )
}
