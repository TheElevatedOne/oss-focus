package red.elevated.ossfocus.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import red.elevated.ossfocus.camera.CamState
import red.elevated.ossfocus.camera.CameraController
import red.elevated.ossfocus.camera.PanoGuide
import red.elevated.ossfocus.camera.PanoType
import kotlin.math.sqrt
import androidx.compose.runtime.remember
import red.elevated.ossfocus.camera.PanoMath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import red.elevated.ossfocus.camera.PanoDot

/** What lies over the viewfinder in Panorama: the growing strip of a sweep, or the dots to point at for the other kinds. */
@Composable
fun PanoOverlay(st: CamState, cam: CameraController, modifier: Modifier = Modifier) {
    // Changes with every frame while a panorama is taken: read here, so only this overlay is drawn again.
    val guide by cam.panoGuide.collectAsState()
    val type = guide?.type ?: st.panoType
    if (type == PanoType.SWEEP) PanoBand(st, guide, modifier) else PanoDots(guide, modifier)
}

/**
 * The frames of a panorama taken frame by frame, hanging in the dark where they were shot. Drawn under the live
 * picture, which sits in the middle at [PanoMath.SPACE_VIEW] of the size.
 */
@Composable
fun PanoShots(cam: CameraController, modifier: Modifier = Modifier) {
    val guide by cam.panoGuide.collectAsState()
    val shots = guide?.shots.orEmpty()
    val matrix = remember { android.graphics.Matrix() }
    val paint = remember { android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG) }
    val src = remember { FloatArray(8) }
    val dst = remember { FloatArray(8) }
    Canvas(modifier.fillMaxSize()) {
        val s = PanoMath.SPACE_VIEW
        drawIntoCanvas { canvas ->
            for (shot in shots) {
                val b = shot.picture
                if (b.isRecycled) continue
                val bw = b.width.toFloat()
                val bh = b.height.toFloat()
                src[0] = 0f; src[1] = 0f; src[2] = bw; src[3] = 0f; src[4] = bw; src[5] = bh; src[6] = 0f; src[7] = bh
                for (i in 0 until 4) {
                    dst[i * 2] = (0.5f + (shot.corners[i * 2] - 0.5f) * s) * size.width
                    dst[i * 2 + 1] = (0.5f + (shot.corners[i * 2 + 1] - 0.5f) * s) * size.height
                }
                if (matrix.setPolyToPoly(src, 0, dst, 0, 4)) canvas.nativeCanvas.drawBitmap(b, matrix, paint)
            }
        }
    }
}

/** The line under the viewfinder that says what to do next. */
@Composable
fun PanoHint(st: CamState, cam: CameraController) {
    val guide by cam.panoGuide.collectAsState()
    val g = guide
    val type = g?.type ?: st.panoType
    InfoBox(
        when {
            !st.longRunning && type == PanoType.SWEEP ->
                if (st.panoTypes.size > 1) "Press the shutter, then turn slowly to any side" else "Press the shutter, then turn slowly to one side"
            !st.longRunning -> "Press the shutter, then point at each dot and hold still"
            g?.note != null -> g.note
            type == PanoType.SWEEP -> if (g == null || g.grow < 0) "Turn slowly to any side" else "Keep the arrow on the line, press the shutter to finish"
            g != null && g.total > 0 -> "${g.done} of ${g.total} taken, press the shutter to finish early"
            else -> "Hold still"
        },
    )
}

/** Which kind of panorama: a row of choices, as in the Documents mode. */
@Composable
fun PanoTypes(st: CamState, modifier: Modifier = Modifier, onPick: (PanoType) -> Unit) {
    Row(modifier.clip(CircleShape).background(Vf.chip).padding(3.dp)) {
        for (t in st.panoTypes) {
            val on = t == st.panoType
            Box(
                Modifier.clip(CircleShape).background(if (on) Vf.content else Color.Transparent)
                    .clickable(onClickLabel = t.label) { onPick(t) }.padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(t.short, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (on) Vf.background else Vf.content)
            }
        }
    }
}

/**
 * A sweep: a band across the picture that fills with what is put together so far, from the side the sweep started
 * on. Its arrow leaves the middle line when the camera strays from its path. Before the sweep the band only shows
 * that any side will do.
 */
@Composable
private fun PanoBand(st: CamState, guide: PanoGuide?, modifier: Modifier = Modifier) {
    val v = guide?.takeIf { it.grow >= 0 }
    val vertical = v != null && (v.grow == 0 || v.grow == 2)
    val anySide = st.panoTypes.size > 1
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val length = if (vertical) maxHeight * 0.7f else maxWidth - 24.dp
        val thick = (length / (v?.ratio ?: 3.75f)).coerceIn(44.dp, 96.dp)
        if (v == null && anySide) {
            // Up and down are sides too.
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(thick + 8.dp)) {
                Icon(Icons.Filled.PlayArrow, null, Modifier.size(20.dp).rotate(270f), tint = Vf.content)
                Icon(Icons.Filled.PlayArrow, null, Modifier.size(20.dp).rotate(90f), tint = Vf.content)
            }
        }
        Box(
            (if (vertical) Modifier.size(thick, length) else Modifier.size(length, thick))
                .clip(RoundedCornerShape(10.dp)).background(Vf.chip),
        ) {
            if (v == null) {
                Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(20.dp).rotate(180f), tint = Vf.content)
                    Text(
                        when {
                            !st.longRunning && anySide -> "  any side  "
                            !st.longRunning -> "  either direction  "
                            anySide -> "  turn slowly to any side  "
                            else -> "  turn slowly to one side  "
                        },
                        color = Vf.content, fontSize = 12.sp,
                    )
                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(20.dp), tint = Vf.content)
                }
            } else {
                // The line to keep to.
                Box(
                    Modifier.align(Alignment.Center)
                        .then(if (vertical) Modifier.size(1.dp, length) else Modifier.size(length, 1.dp))
                        .background(Vf.content.copy(alpha = 0.45f)),
                )
                val along = (length * v.fill).coerceIn(thick * 0.4f, length)
                val from = when (v.grow) {
                    1 -> Alignment.CenterStart
                    3 -> Alignment.CenterEnd
                    2 -> Alignment.TopCenter
                    else -> Alignment.BottomCenter
                }
                v.strip?.let {
                    Image(
                        it.asImageBitmap(), null,
                        Modifier.align(from).then(if (vertical) Modifier.size(thick, along) else Modifier.size(along, thick)),
                        contentScale = ContentScale.FillBounds,
                    )
                }
                // How far off the line, towards the side of the viewfinder the camera has strayed to.
                val off: Dp = thick * 0.5f * v.drift * when (v.driftSide) {
                    0, 3 -> -1f
                    else -> 1f
                }
                val sideways = (v.driftSide % 2 == 1) == vertical
                val lead = (along - 4.dp).coerceAtMost(length - 24.dp)
                val arrow = when (v.grow) {
                    1 -> Modifier.offset(x = lead, y = if (sideways) off else 0.dp)
                    3 -> Modifier.offset(x = -lead, y = if (sideways) off else 0.dp).rotate(180f)
                    2 -> Modifier.offset(y = lead, x = if (sideways) off else 0.dp).rotate(90f)
                    else -> Modifier.offset(y = -lead, x = if (sideways) off else 0.dp).rotate(270f)
                }
                Icon(
                    Icons.Filled.PlayArrow, null, Modifier.align(from).then(arrow).size(24.dp),
                    tint = if (v.fast) MaterialTheme.colorScheme.error else Vf.content,
                )
            }
        }
    }
}

/**
 * A sphere, a wide-angle picture or a fisheye: a ring in the middle and dots fixed to the scene. Bring a dot into
 * the ring and hold still, and its frame is taken; the ring fills while the phone rests. Dots outside the view
 * wait at its edge, and an arrow by the ring points to the nearest.
 */
@Composable
private fun PanoDots(guide: PanoGuide?, modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2, size.height / 2)
            // The live picture takes the middle; everything said in its terms is drawn that much smaller.
            val s = PanoMath.SPACE_VIEW
            val ring = (guide?.ring ?: 0.06f) * size.width * s
            val live = Size(size.width * s, size.height * s)
            drawRoundRect(
                Vf.content.copy(alpha = 0.8f), topLeft = Offset(c.x - live.width / 2, c.y - live.height / 2), size = live,
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()), style = Stroke(1.5.dp.toPx()),
            )
            drawCircle(Color.Black.copy(alpha = 0.35f), ring, c, style = Stroke(4.dp.toPx()))
            drawCircle(Vf.content, ring, c, style = Stroke(2.dp.toPx()))
            if (guide == null) return@Canvas
            if (guide.hold > 0f) {
                drawArc(
                    accent, -90f, 360f * guide.hold, false, topLeft = Offset(c.x - ring, c.y - ring), size = Size(ring * 2, ring * 2),
                    style = Stroke(4.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            val r = (ring * 0.6f).coerceAtLeast(5.dp.toPx())
            for (d0 in guide.dots) {
                val d = PanoDot(0.5f + (d0.x - 0.5f) * s, 0.5f + (d0.y - 0.5f) * s, d0.x.isFinite() && kotlin.math.abs(d0.x) < 20f && (0.5f + (d0.x - 0.5f) * s) in 0f..1f && (0.5f + (d0.y - 0.5f) * s) in 0f..1f, d0.next)
                if (d.inView) {
                    val p = Offset(d.x * size.width, d.y * size.height)
                    val rr = if (d.next) r else r * 0.7f
                    drawCircle(if (d.next) accent else Vf.content.copy(alpha = 0.9f), rr, p)
                    drawCircle(Color.Black.copy(alpha = 0.4f), rr, p, style = Stroke(1.dp.toPx()))
                    continue
                }
                // Out of view: it waits at the edge on the side it lies.
                val vx = (d.x - 0.5f) * size.width
                val vy = (d.y - 0.5f) * size.height
                val len = sqrt(vx * vx + vy * vy).coerceAtLeast(1f)
                val m = 10.dp.toPx()
                val k = minOf((size.width / 2 - m) / kotlin.math.abs(vx).coerceAtLeast(1f), (size.height / 2 - m) / kotlin.math.abs(vy).coerceAtLeast(1f))
                drawCircle(if (d.next) accent else Vf.content.copy(alpha = 0.6f), if (d.next) 5.dp.toPx() else 3.dp.toPx(), Offset(c.x + vx * k, c.y + vy * k))
                if (d.next) {
                    // The way to turn, right by the ring.
                    val nx = vx / len
                    val ny = vy / len
                    val tip = Offset(c.x + nx * (ring + 30.dp.toPx()), c.y + ny * (ring + 30.dp.toPx()))
                    val base = Offset(c.x + nx * (ring + 14.dp.toPx()), c.y + ny * (ring + 14.dp.toPx()))
                    val half = 8.dp.toPx()
                    val path = Path().apply {
                        moveTo(tip.x, tip.y)
                        lineTo(base.x - ny * half, base.y + nx * half)
                        lineTo(base.x + ny * half, base.y - nx * half)
                        close()
                    }
                    drawPath(path, accent)
                }
            }
        }
        // What has been put together so far, small, with the count.
        val g = guide
        if (g != null && g.running) {
            // The frames themselves hang in the space around: only the count is said here.
            Column(Modifier.align(Alignment.TopCenter).padding(top = 46.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (g.total > 0) {
                    Text(
                        "${g.done} / ${g.total}", color = Vf.content, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(top = 4.dp).clip(CircleShape).background(Vf.chip).padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}
