package red.elevated.ossfocus.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.geometry.CornerRadius
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.asin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import red.elevated.ossfocus.camera.RecordButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.withTimeoutOrNull
import red.elevated.ossfocus.camera.CamState
import red.elevated.ossfocus.camera.LensStop
import red.elevated.ossfocus.camera.Mode
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** A button of the top bar: an icon, a short text, or both. */
@Composable
fun BarButton(
    icon: ImageVector? = null,
    text: String? = null,
    active: Boolean = false,
    enabled: Boolean = true,
    rot: Float = 0f,
    description: String = "",
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val fg = when {
        !enabled -> Vf.disabled
        active -> MaterialTheme.colorScheme.primary
        else -> Vf.content
    }
    Row(
        Modifier
            .padding(horizontal = 2.dp)
            .height(44.dp)
            .widthIn(min = 44.dp)
            .clip(CircleShape)
            .then(
                if (onLongClick != null) Modifier.combinedClickable(onClickLabel = description, onLongClick = onLongClick, onClick = { if (enabled) onClick() })
                else Modifier.clickable(enabled = enabled, onClickLabel = description, onClick = onClick),
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) Icon(icon, description, Modifier.size(24.dp).rotate(rot), tint = fg)
        if (text != null) {
            Text(
                text, color = fg, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                modifier = Modifier.padding(start = if (icon != null) 4.dp else 0.dp).rotate(if (icon == null) rot else 0f),
            )
        }
    }
}

/** The modes in a row; the chosen one slides to the middle. */
@Composable
fun ModeStrip(st: CamState, onMode: (Mode) -> Unit, onMore: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val widths = remember { mutableStateMapOf<Mode, Int>() }
    val gap = 2.dp
    val gapPx = with(LocalDensity.current) { gap.roundToPx() }
    val strip = st.modes.take(st.stripCount)
    val hasMore = st.modes.size > st.stripCount
    // Pro video is the Pro mode's other half, although the camera runs as Video.
    // Night that came on by itself is Photo with something added: the bar stays on Photo.
    val current = if (st.proVideo) Mode.PRO else st.tab
    if (current !in strip) {
        // A mode from the "More" sheet: its name with a way back, like a tab that can be closed.
        val idle = !st.recording && !st.longRunning
        Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.clip(CircleShape).background(Vf.button).clickable(enabled = idle) { strip.firstOrNull()?.let(onMode) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(current.label, color = c.primary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Text("  ✕", color = if (idle) Vf.content else Vf.disabled, fontSize = 13.sp)
            }
            Box(Modifier.padding(start = 8.dp).clip(CircleShape).clickable(enabled = idle, onClick = onMore).padding(horizontal = 14.dp, vertical = 7.dp)) {
                Text("More", color = if (idle) Vf.content else Vf.disabled, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(44.dp)) {
        // Half a screen of padding on both sides: scroll position x puts content position x in the middle.
        val half = maxWidth / 2
        var target = -1
        var x = 0
        for (m in strip) {
            val w = widths[m] ?: break
            if (m == current) {
                target = x + w / 2
                break
            }
            x += w + gapPx
        }
        LaunchedEffect(current, target) {
            if (target >= 0) scroll.animateScrollTo(target)
        }
        Row(
            Modifier.fillMaxHeight().horizontalScroll(scroll).padding(horizontal = half),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (m in strip) {
                val selected = m == current
                Box(
                    Modifier
                        .onSizeChanged { widths[m] = it.width }
                        .clip(CircleShape)
                        .background(if (selected) Vf.button else Color.Transparent)
                        .clickable(enabled = !st.recording) { onMode(m) }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        m.label,
                        color = when {
                            selected -> c.primary
                            st.recording -> Vf.disabled
                            else -> Vf.content
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
            if (hasMore) {
                Box(
                    Modifier.clip(CircleShape).clickable(enabled = !st.recording, onClick = onMore).padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("More", color = if (st.recording) Vf.disabled else Vf.dim, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
        }
    }
}

fun zoomText(z: Float): String = when {
    z < 1f -> "%.1f".format(z).trimStart('0')
    z < 10f && abs(z - Math.round(z)) >= 0.05f -> "%.1f".format(z)
    else -> Math.round(z).toString()
}

/**
 * Lens buttons; a swipe along them zooms. The zoom always starts from where the camera is and changes by as far
 * as the finger travels: it never jumps to a value under the finger. What the swipe brings up is a setting:
 *  - slider: a track that stays put, the smallest zoom at its left end and the largest at its right; the finger
 *    moves the head along it, so right zooms in,
 *  - wheel: a dial that turns with the finger under a head that stays in the middle - the reverse motion, so
 *    turning it left brings the larger values to the head (the phone makers' zoom dial).
 * Either stays for a moment after the finger lifts, so several short swipes add up.
 */
@Composable
fun ZoomStrip(
    st: CamState, rot: Float, wheel: Boolean, onStop: (Float) -> Unit, onZoom: (Float) -> Unit, onActive: (Boolean) -> Unit = {},
    onLock: (LensStop) -> Unit = {},
) {
    val current by rememberUpdatedState(st.zoom)
    val enabled = !st.zoomLocked && st.zoomMax > st.zoomMin + 0.01f
    val lo by rememberUpdatedState(st.zoomMin.coerceAtLeast(0.05f))
    val hi by rememberUpdatedState(st.zoomMax)
    val stops by rememberUpdatedState(st.stops)
    val asWheel by rememberUpdatedState(wheel)
    val active by rememberUpdatedState(onActive)
    val view = LocalView.current
    var dragging by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    // The zoom the swipe has reached: drawn at once, the camera follows a frame or two later.
    var target by remember { mutableStateOf(1f) }
    LaunchedEffect(dragging, enabled) {
        if (dragging && enabled) {
            shown = true
            active(true)
        } else {
            if (enabled && shown) delay(1100)
            shown = false
            active(false)
        }
    }
    DisposableEffect(Unit) { onDispose { active(false) } }
    // The wheel rises above the strip and can be turned there too; the strip itself keeps its height.
    val tall = shown && enabled && wheel
    Box(
        Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val h = 52.dp.roundToPx()
                val extra = if (tall) WHEEL_RISE.dp.roundToPx() else 0
                val p = measurable.measure(constraints.copy(minHeight = h + extra, maxHeight = h + extra))
                layout(p.width, h) { p.place(0, -extra) }
            }
            .pointerInput(enabled) {
                // A swipe that a restart of this block cut short never reports its end.
                dragging = false
                if (!enabled) return@pointerInput
                var z = 1f
                detectHorizontalDragGestures(
                    onDragStart = {
                        z = current
                        target = z
                        dragging = true
                    },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, dx ->
                    change.consume()
                    val before = z
                    val travel = if (asWheel) {
                        // The wheel's rim goes with the finger; its head does not move.
                        -dx / (size.width * WHEEL_SLIDE)
                    } else {
                        // The head goes with the finger, exactly as far, along the track that holds the whole range.
                        dx / (size.width - 2f * SLIDER_EDGE.dp.toPx()).coerceAtLeast(1f) * ln((hi / lo).coerceAtLeast(1.02f))
                    }
                    z = (z * exp(travel)).coerceIn(lo, hi)
                    if (z != before) {
                        // A tick in the finger when a lens or an end of the range is passed.
                        val passed = stops.any { (before - it.zoom) * (z - it.zoom) < 0f } || z == lo || z == hi
                        if (passed) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        target = z
                        onZoom(z)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val z = if (dragging) target else st.zoom
        when {
            !shown || !enabled -> ZoomButtons(st, rot, enabled, onStop, onLock)
            wheel -> ZoomWheel(st, z, rot)
            else -> ZoomSlider(st, z, rot)
        }
    }
}

/** Finger travel on the wheel for a factor of e (2.7) in zoom, as a share of the strip's width: half the width is about 5x. */
private const val WHEEL_SLIDE = 0.30f

/** How far the wheel rises above the strip, dp. */
private const val WHEEL_RISE = 50

/** From the strip's sides to the ends of the slider's track, dp. */
private const val SLIDER_EDGE = 30

/** A named mark of the zoom scale. [rank] 0: a lens or an end of the range; 1: a round value, named where there is room. */
private class ZoomMark(val zoom: Float, val label: String, val rank: Int)

private fun zoomMarks(stops: List<LensStop>, lo: Float, hi: Float): List<ZoomMark> {
    val all = ArrayList<ZoomMark>()
    for (s in stops) if (s.zoom >= lo * 0.995f && s.zoom <= hi * 1.005f) all += ZoomMark(s.zoom.coerceIn(lo, hi), s.label, 0)
    all += ZoomMark(lo, zoomValue(lo), 0)
    all += ZoomMark(hi, zoomValue(hi), 0)
    for (v in floatArrayOf(1f, 2f, 5f, 10f, 20f, 50f, 100f, 200f)) if (v > lo && v < hi) all += ZoomMark(v, zoomValue(v), 1)
    // The same value twice: the first one stays (a lens before an end before a round value).
    val out = ArrayList<ZoomMark>()
    for (m in all) if (out.none { abs(ln(m.zoom / it.zoom)) < 0.01f }) out += m
    return out
}

/** [zoomText] with its leading zero: there is room for it on the scale. */
private fun zoomValue(z: Float): String = zoomText(z).let { if (it.firstOrNull()?.isDigit() == false) "0$it" else it }

/** The marks whose names fit, [perE] px apart for a factor of e: lenses and ends first, round values where room is left. */
private fun placeMarks(all: List<ZoomMark>, perE: Float, gap: Float, paint: android.graphics.Paint): List<ZoomMark> {
    val kept = ArrayList<ZoomMark>()
    for (m in all.sortedBy { it.rank }) {
        val w = paint.measureText(m.label)
        if (kept.none { abs(ln(m.zoom / it.zoom)) * perE < (w + paint.measureText(it.label)) / 2f + gap }) kept += m
    }
    kept.sortBy { it.zoom }
    return kept
}

/** Unnamed marks: every stretch between two named ones, cut into equal steps of about [step] px. */
private fun fineMarks(marks: List<ZoomMark>, lo: Float, hi: Float, perE: Float, step: Float): List<Float> {
    val at = ArrayList<Float>()
    at += lo
    for (m in marks) if (m.zoom > at.last() * 1.001f && m.zoom < hi / 1.001f) at += m.zoom
    at += hi
    val out = ArrayList<Float>()
    for (i in 0 until at.size - 1) {
        val span = ln(at[i + 1] / at[i])
        val n = (span * perE / step).roundToInt().coerceIn(1, 80)
        for (k in 1 until n) out += at[i] * exp(span * k / n)
    }
    return out
}

private fun labelPaint() = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textAlign = android.graphics.Paint.Align.CENTER }

/** Text centred on a point, turned by [degrees] around it (the labels follow the way the phone is held). */
private fun android.graphics.Canvas.label(text: String, x: Float, y: Float, degrees: Float, paint: android.graphics.Paint) {
    save()
    rotate(degrees, x, y)
    drawText(text, x, y - (paint.ascent() + paint.descent()) / 2f, paint)
    restore()
}

/**
 * Slider: a bar that does not move, the smallest zoom at its left end and the largest at its right, and a head
 * that the finger moves along it. The head's value stands above the bar, clear of the finger.
 */
@Composable
private fun ZoomSlider(st: CamState, zoom: Float, rot: Float) {
    val c = MaterialTheme.colorScheme
    val lo = st.zoomMin.coerceAtLeast(0.05f)
    val hi = st.zoomMax.coerceAtLeast(lo * 1.02f)
    val z = zoom.coerceIn(lo, hi)
    val paint = remember { labelPaint() }
    val named = remember(st.stops, lo, hi) { zoomMarks(st.stops, lo, hi) }
    Canvas(Modifier.fillMaxSize()) {
        val edge = SLIDER_EDGE.dp.toPx()
        val perE = (size.width - 2f * edge).coerceAtLeast(1f) / ln(hi / lo)
        fun x(v: Float) = edge + ln(v / lo) * perE
        val y = 20.dp.toPx()
        val canvas = drawContext.canvas.nativeCanvas
        drawRoundRect(
            Vf.wheel, Offset(6.dp.toPx(), 3.dp.toPx()), Size(size.width - 12.dp.toPx(), size.height - 6.dp.toPx()),
            CornerRadius(size.height / 2f),
        )
        paint.isFakeBoldText = false
        paint.textSize = 11.sp.toPx()
        paint.color = Vf.content.toArgb()
        val marks = placeMarks(named, perE, 5.dp.toPx(), paint)
        // The track, filled up to the head.
        drawLine(Vf.disabled, Offset(x(lo), y), Offset(x(hi), y), 3.dp.toPx(), cap = StrokeCap.Round)
        drawLine(c.primary, Offset(x(lo), y), Offset(x(z), y), 3.dp.toPx(), cap = StrokeCap.Round)
        for (v in fineMarks(marks, lo, hi, perE, 7.dp.toPx())) {
            drawLine(Vf.disabled, Offset(x(v), y + 6.dp.toPx()), Offset(x(v), y + 10.dp.toPx()), 1.dp.toPx())
        }
        for (m in marks) {
            val px = x(m.zoom)
            drawLine(Vf.content, Offset(px, y + 5.dp.toPx()), Offset(px, y + 12.dp.toPx()), 1.5.dp.toPx())
            canvas.label(m.label, px, y + 20.dp.toPx(), rot, paint)
        }
        // The head: what the finger moves. Its value stands above the bar, where no finger covers it.
        val hx = x(z)
        val foot = -6.dp.toPx()
        drawLine(c.primary, Offset(hx, y), Offset(hx, foot), 2.dp.toPx())
        drawCircle(c.primary, 8.dp.toPx(), Offset(hx, y))
        paint.isFakeBoldText = true
        paint.textSize = 14.sp.toPx()
        paint.color = c.onPrimary.toArgb()
        val text = zoomValue(z) + "×"
        val bw = paint.measureText(text) + 20.dp.toPx()
        // Held sideways the value stands upright, so its bubble grows as tall as it is wide.
        val bh = 26.dp.toPx() + (bw - 26.dp.toPx()).coerceAtLeast(0f) * abs(sin(Math.toRadians(rot.toDouble()))).toFloat()
        val bx = hx.coerceIn(bw / 2f + 4.dp.toPx(), (size.width - bw / 2f - 4.dp.toPx()).coerceAtLeast(bw / 2f + 4.dp.toPx()))
        drawRoundRect(c.primary, Offset(bx - bw / 2f, foot - bh), Size(bw, bh), CornerRadius(13.dp.toPx()))
        canvas.label(text, bx, foot - bh / 2f, rot, paint)
    }
}

/**
 * Wheel: the top of a large dial. Its marks turn with the finger; the head at the top does not move and shows
 * the current zoom. A mark travels along the rim as far as the finger does.
 */
@Composable
private fun ZoomWheel(st: CamState, zoom: Float, rot: Float) {
    val c = MaterialTheme.colorScheme
    val lo = st.zoomMin.coerceAtLeast(0.05f)
    val hi = st.zoomMax.coerceAtLeast(lo * 1.02f)
    val z = zoom.coerceIn(lo, hi)
    val paint = remember { labelPaint() }
    val named = remember(st.stops, lo, hi) { zoomMarks(st.stops, lo, hi) }
    val body = remember { Path() }
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val top = 5.dp.toPx()
        // A circle through the top point that has dropped by `drop` at the screen's edges.
        val drop = (size.height - top) * 0.62f
        val r = ((w / 2f) * (w / 2f) + drop * drop) / (2f * drop)
        val cx = w / 2f
        val cy = top + r
        val perE = w * WHEEL_SLIDE // along the rim
        val half = asin((w / 2f / r).coerceAtMost(1f))
        fun angle(v: Float) = ln(v / z) * perE / r
        val halfDeg = Math.toDegrees(half.toDouble()).toFloat()
        val canvas = drawContext.canvas.nativeCanvas

        body.rewind()
        body.arcTo(Rect(cx - r, cy - r, cx + r, cy + r), -90f - halfDeg, 2f * halfDeg, true)
        body.lineTo(w, size.height)
        body.lineTo(0f, size.height)
        body.close()
        drawPath(body, Vf.wheel)
        drawArc(
            Vf.dim, -90f - halfDeg, 2f * halfDeg, false,
            topLeft = Offset(cx - r, cy - r), size = Size(2f * r, 2f * r), style = Stroke(1.5.dp.toPx()),
        )

        fun mark(a: Float, length: Float, color: Color, width: Float) {
            val s = sin(a)
            val co = cos(a)
            drawLine(color, Offset(cx + r * s, cy - r * co), Offset(cx + (r - length) * s, cy - (r - length) * co), width)
        }
        paint.isFakeBoldText = false
        paint.textSize = 11.sp.toPx()
        paint.color = Vf.content.toArgb()
        val marks = placeMarks(named, perE, 6.dp.toPx(), paint)
        for (v in fineMarks(marks, lo, hi, perE, 7.dp.toPx())) {
            val a = angle(v)
            if (abs(a) <= half) mark(a, 6.dp.toPx(), Vf.disabled, 1.dp.toPx())
        }
        val labelR = r - 24.dp.toPx()
        for (m in marks) {
            val a = angle(m.zoom)
            if (abs(a) > half + 0.05f) continue
            mark(a, 12.dp.toPx(), Vf.content, 2.dp.toPx())
            // Not where the head's own number stands.
            if (abs(a) * r > 30.dp.toPx()) {
                canvas.label(m.label, cx + labelR * sin(a), cy - labelR * cos(a), Math.toDegrees(a.toDouble()).toFloat() + rot, paint)
            }
        }
        // The head: fixed at the top, the wheel turns under it.
        drawLine(c.primary, Offset(cx, top - 4.dp.toPx()), Offset(cx, top + 17.dp.toPx()), 3.dp.toPx(), cap = StrokeCap.Round)
        paint.isFakeBoldText = true
        paint.textSize = 14.sp.toPx()
        paint.color = c.primary.toArgb()
        canvas.label(zoomValue(z) + "×", cx, top + 31.dp.toPx(), rot, paint)
    }
}

@Composable
private fun ZoomButtons(st: CamState, rot: Float, enabled: Boolean, onStop: (Float) -> Unit, onLock: (LensStop) -> Unit) {
    val c = MaterialTheme.colorScheme
    val view = LocalView.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        val stops: List<LensStop> = st.stops
        if (stops.isEmpty() || !enabled) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(Vf.chip), contentAlignment = Alignment.Center) {
                Text(zoomText(st.zoom) + "×", color = if (enabled) c.primary else Vf.dim, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.rotate(rot))
            }
            return@Row
        }
        val active = stops.lastOrNull { st.zoom >= it.zoom - 0.005f } ?: stops.first()
        Row(
            Modifier.clip(CircleShape).background(Vf.chip).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (s in stops) {
                val on = s === active
                // Held down, a button pins its lens: zooming then stays on it.
                val held = st.lensLock?.let { kotlin.math.abs(it - s.zoom) < 0.01f } == true
                Box(
                    Modifier
                        .size(if (on) 42.dp else 34.dp)
                        .clip(CircleShape)
                        .background(if (on) Vf.button else Color.Transparent)
                        .then(if (held) Modifier.border(1.5.dp, c.primary, CircleShape) else Modifier)
                        .combinedClickable(
                            onClickLabel = "${s.label} times",
                            onLongClickLabel = if (held) "Let go of this lens" else "Stay on this lens",
                            onLongClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                onLock(s)
                            },
                            onClick = { onStop(s.zoom) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (held) {
                        Icon(Icons.Filled.Lock, "Lens held", tint = c.primary, modifier = Modifier.align(Alignment.TopCenter).padding(top = 2.dp).size(9.dp))
                    }
                    Text(
                        if (s.fixedText) s.label else if (on) zoomText(st.zoom) + "×" else s.label,
                        color = if (on) c.primary else Vf.content,
                        fontSize = if (on) 13.sp else 12.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        modifier = Modifier.rotate(rot),
                    )
                }
            }
        }
    }
}

@Composable
fun ShutterRow(
    st: CamState,
    rot: Float,
    locked: Boolean,
    onShutter: () -> Unit,
    onHold: (Boolean) -> Unit,
    onRecord: (down: Boolean, held: Boolean) -> Unit,
    onSlideZoom: (Float) -> Unit,
    onGallery: () -> Unit,
    onFlip: () -> Unit,
    onPause: () -> Unit,
    onSnapshot: () -> Unit,
    left: (@Composable () -> Unit)? = null,
    right: (@Composable () -> Unit)? = null,
) {
    val video = st.mode.video
    val busy = st.processing > 0 && !video
    Row(
        Modifier.fillMaxWidth().height(112.dp).padding(horizontal = 30.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Last shot, or pause while recording
        Box(Modifier.size(54.dp), contentAlignment = Alignment.Center) {
            if (st.recording) {
                Box(
                    Modifier.fillMaxSize().clip(CircleShape).background(Vf.button).clickable(onClick = onPause),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (st.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, "Pause", Modifier.rotate(rot), tint = Vf.content)
                }
            } else {
                val thumb = st.thumb
                Box(
                    Modifier.fillMaxSize().clip(CircleShape).background(Vf.button).border(1.5.dp, Vf.dim, CircleShape)
                        .clickable(enabled = st.lastUri != null && !locked, onClick = onGallery),
                ) {
                    if (thumb != null) {
                        Image(thumb.asImageBitmap(), "Last shot", Modifier.fillMaxSize().rotate(rot), contentScale = ContentScale.Crop)
                    }
                }
            }
        }

        Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) { if (!st.recording) left?.invoke() }

        // Shutter: tap to shoot, hold for a burst. Filming: tap to start and stop, or hold it to film until it is let go.
        val pressHandler by rememberUpdatedState(onShutter)
        val holdHandler by rememberUpdatedState(onHold)
        val recordHandler by rememberUpdatedState(onRecord)
        val zoomHandler by rememberUpdatedState(onSlideZoom)
        val now by rememberUpdatedState(st)
        var heldDown by remember { mutableStateOf(false) }
        val heldFilming = heldDown && video && st.recording
        val grow by animateFloatAsState(if (heldFilming) 1.16f else 1f, label = "held")
        Box(
            Modifier
                .size(80.dp)
                .then(
                    if (video) {
                        Modifier.pointerInput("film") {
                            val tapMs = viewConfiguration.longPressTimeoutMillis
                            val dead = 30.dp.toPx()
                            val octave = 96.dp.toPx()
                            awaitEachGesture {
                                val first = awaitFirstDown(requireUnconsumed = false)
                                first.consume()
                                val t0 = first.uptimeMillis
                                var last = t0
                                var long = false
                                var letGo = false
                                var anchor = first.position.y
                                var sliding = false
                                var zoom0 = 1f
                                // The recording begins with the press, not with letting go.
                                recordHandler(true, false)
                                try {
                                    while (true) {
                                        val ev = if (long) awaitPointerEvent() else this.withTimeoutOrNull((tapMs - (last - t0)).coerceAtLeast(1L)) { awaitPointerEvent() }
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
                                        }
                                        if (!long && (ev == null || last - t0 >= tapMs)) {
                                            // Down for longer than a tap: it is held from here on, and where the finger is now is where sliding starts from.
                                            long = true
                                            heldDown = true
                                            if (ch != null) anchor = ch.position.y
                                        }
                                        if (ch != null) {
                                            if (long && now.recording) {
                                                // Sliding off the button towards the picture zooms in, back again zooms out.
                                                val up = anchor - ch.position.y
                                                if (abs(up) > dead) {
                                                    if (!sliding) {
                                                        sliding = true
                                                        zoom0 = now.zoom
                                                    }
                                                    zoomHandler(RecordButton.slideZoom(zoom0, up, dead, octave, now.zoomMin, now.zoomMax))
                                                } else if (sliding) {
                                                    sliding = false
                                                    zoomHandler(zoom0)
                                                }
                                            }
                                            ch.consume()
                                        }
                                    }
                                } finally {
                                    heldDown = false
                                    // A press that was torn away (the button left the screen) ends like one that was held.
                                    recordHandler(false, long || !letGo)
                                }
                            }
                        }
                    } else {
                        Modifier.pointerInput("photo") {
                            detectTapGestures(
                                onPress = {
                                    val quick = withTimeoutOrNull(380) { tryAwaitRelease() }
                                    if (quick == null) {
                                        holdHandler(true)
                                        tryAwaitRelease()
                                        holdHandler(false)
                                    } else if (quick) {
                                        pressHandler()
                                    }
                                },
                            )
                        }
                    },
                )
                .graphicsLayer {
                    scaleX = grow
                    scaleY = grow
                }
                .border(
                    4.dp,
                    when {
                        busy -> Vf.disabled
                        heldFilming -> Vf.record
                        else -> Vf.content
                    },
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (video && st.recording) {
                Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(Vf.record))
            } else if (st.longRunning) {
                Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(Vf.content))
            } else {
                Box(
                    Modifier.size(62.dp).clip(CircleShape).background(
                        when {
                            video -> Vf.record
                            busy -> Vf.disabled
                            else -> Vf.content
                        },
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    val n = if (st.countdown > 0) st.countdown else st.burst
                    if (n > 0) Text(n.toString(), color = Vf.background, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.rotate(rot))
                }
            }
        }

        Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) { if (!st.recording) right?.invoke() }

        // Flip, or a photo while recording
        Box(Modifier.size(54.dp), contentAlignment = Alignment.Center) {
            if (st.recording) {
                Box(
                    Modifier.fillMaxSize().clip(CircleShape).background(Vf.button).clickable(onClick = onSnapshot),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.PhotoCamera, "Photo", Modifier.rotate(rot), tint = Vf.content)
                }
            } else if (st.canFlip) {
                Box(
                    Modifier.fillMaxSize().clip(CircleShape).background(Vf.button).clickable(onClick = onFlip),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Cameraswitch, "Switch camera", Modifier.rotate(rot), tint = Vf.content)
                }
            } else {
                Spacer(Modifier.size(54.dp))
            }
        }
    }
}
