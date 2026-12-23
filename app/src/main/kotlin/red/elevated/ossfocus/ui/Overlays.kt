package red.elevated.ossfocus.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.drawscope.Stroke
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import red.elevated.ossfocus.camera.FaceBox
import red.elevated.ossfocus.camera.FocusMark
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max

@Composable
fun GridOverlay(type: String, modifier: Modifier = Modifier) {
    if (type == "off") return
    val color = Vf.dim
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val sw = 1.dp.toPx()
        fun v(f: Float) = drawLine(color, Offset(w * f, 0f), Offset(w * f, h), sw)
        fun hz(f: Float) = drawLine(color, Offset(0f, h * f), Offset(w, h * f), sw)
        when (type) {
            "thirds" -> { v(1 / 3f); v(2 / 3f); hz(1 / 3f); hz(2 / 3f) }
            "golden" -> { v(0.382f); v(0.618f); hz(0.382f); hz(0.618f) }
            "square" -> { v(0.25f); v(0.5f); v(0.75f); hz(0.25f); hz(0.5f); hz(0.75f) }
            "diagonal" -> {
                drawLine(color, Offset(0f, 0f), Offset(w, h), sw)
                drawLine(color, Offset(w, 0f), Offset(0f, h), sw)
                v(0.5f); hz(0.5f)
            }
        }
    }
}

/**
 * Tilt-shift as the photo will have it: the viewfinder's own picture, small and so already soft, laid over the
 * live one wherever the blur will be. [soft] is null until the first one is read.
 */
@Composable
fun TiltOverlay(soft: ImageBitmap?, circle: Boolean, cx: Float, cy: Float, widthPercent: Int, angleInView: Float) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wPx = constraints.maxWidth.toFloat()
        val hPx = constraints.maxHeight.toFloat()
        val short = minOf(wPx, hPx)
        val inner = widthPercent / 100f * short
        val centre = Offset(cx * wPx, cy * hPx)
        val rad = Math.toRadians(angleInView.toDouble())
        val nx = -kotlin.math.sin(rad).toFloat()
        val ny = kotlin.math.cos(rad).toFloat()
        // The soft copy already has the sharp part cut out of it (TiltShift.fade): a plain picture over the viewfinder.
        if (soft != null) Image(soft, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.Low)
        // The edges of the sharp part, faintly.
        Canvas(Modifier.fillMaxSize()) {
            val line = Color.White.copy(alpha = 0.55f)
            if (circle) {
                drawCircle(line, inner, centre, style = Stroke(1.5.dp.toPx()))
            } else {
                val far = wPx + hPx
                val dx = kotlin.math.cos(rad).toFloat() * far
                val dy = kotlin.math.sin(rad).toFloat() * far
                for (side in listOf(-1f, 1f)) {
                    val m = Offset(centre.x + nx * inner * side, centre.y + ny * inner * side)
                    drawLine(line, Offset(m.x - dx, m.y - dy), Offset(m.x + dx, m.y + dy), 1.5.dp.toPx())
                }
            }
        }
    }
}

@Composable
fun FocusOverlay(mark: FocusMark?, modifier: Modifier = Modifier) {
    mark ?: return
    val c = MaterialTheme.colorScheme
    val color = when (mark.state) {
        FocusMark.OK -> c.primary
        FocusMark.LOCKED -> c.tertiary
        FocusMark.FAILED -> c.error
        else -> Vf.content
    }
    Canvas(modifier.fillMaxSize()) {
        val s = 64.dp.toPx()
        val x = mark.x * size.width - s / 2
        val y = mark.y * size.height - s / 2
        val sw = 2.dp.toPx()
        val k = s / 4
        // corner brackets
        for ((cx, cy, dx, dy) in listOf(
            listOf(x, y, 1f, 1f), listOf(x + s, y, -1f, 1f), listOf(x, y + s, 1f, -1f), listOf(x + s, y + s, -1f, -1f),
        )) {
            drawLine(color, Offset(cx, cy), Offset(cx + dx * k, cy), sw)
            drawLine(color, Offset(cx, cy), Offset(cx, cy + dy * k), sw)
        }
        if (mark.state == FocusMark.LOCKED) drawRect(color, Offset(x + s / 2 - sw * 2, y + s / 2 - sw * 2), Size(sw * 4, sw * 4))
        // Going with the subject: a dot in the middle.
        if (mark.follows) drawCircle(color, sw * 1.6f, Offset(x + s / 2, y + s / 2))
    }
}

/** Thin corner marks around the faces the camera sees, and a dot on each eye it tells. */
@Composable
fun FaceOverlay(faces: List<FaceBox>, modifier: Modifier = Modifier) {
    if (faces.isEmpty()) return
    Canvas(modifier.fillMaxSize()) {
        val sw = 1.5.dp.toPx()
        for (f in faces) {
            val l = f.left * size.width
            val t = f.top * size.height
            val r = f.right * size.width
            val b = f.bottom * size.height
            val k = minOf(r - l, b - t) / 5
            if (k < 2.dp.toPx()) continue
            for ((cx, cy, dx, dy) in listOf(listOf(l, t, 1f, 1f), listOf(r, t, -1f, 1f), listOf(l, b, 1f, -1f), listOf(r, b, -1f, -1f))) {
                drawLine(Vf.content, Offset(cx, cy), Offset(cx + dx * k, cy), sw)
                drawLine(Vf.content, Offset(cx, cy), Offset(cx, cy + dy * k), sw)
            }
            for (e in f.eyes) drawCircle(Vf.content, 2.5.dp.toPx(), Offset(e.first * size.width, e.second * size.height))
        }
    }
}

/** Horizon line from the accelerometer; turns to the accent colour when the phone is level. */
@Composable
fun LevelOverlay(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var roll by remember { mutableFloatStateOf(0f) }
    DisposableEffect(Unit) {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val x = e.values[0]
                val y = e.values[1]
                if (abs(x) + abs(y) < 2f) return // lying flat: the roll is meaningless
                val deg = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
                // relative to the nearest of the four upright orientations
                var r = deg % 90f
                if (r > 45f) r -= 90f
                if (r < -45f) r += 90f
                roll = roll * 0.8f + r * 0.2f
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        if (sensor != null) sm.registerListener(l, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm.unregisterListener(l) }
    }
    val c = MaterialTheme.colorScheme
    Canvas(modifier.fillMaxSize()) {
        val level = abs(roll) < 0.7f
        val color = if (level) c.primary else Vf.content
        val cx = size.width / 2
        val cy = size.height / 2
        val half = size.width * 0.22f
        val sw = 2.dp.toPx()
        drawLine(color, Offset(cx - half * 1.5f, cy), Offset(cx - half * 1.1f, cy), sw)
        drawLine(color, Offset(cx + half * 1.1f, cy), Offset(cx + half * 1.5f, cy), sw)
        rotate(-roll, Offset(cx, cy)) {
            drawLine(color, Offset(cx - half, cy), Offset(cx + half, cy), sw)
        }
    }
}

@Composable
fun HistogramView(hist: IntArray?, modifier: Modifier = Modifier) {
    hist ?: return
    val c = MaterialTheme.colorScheme
    Canvas(modifier.size(112.dp, 56.dp).clip(RoundedCornerShape(8.dp)).background(Vf.chip)) {
        var peak = 1
        for (i in 2 until 254) peak = max(peak, hist[i])
        val bw = size.width / 64f
        for (b in 0 until 64) {
            var sum = 0
            for (i in 0 until 4) sum += hist[b * 4 + i]
            val hgt = (sum / 4f / peak).coerceAtMost(1f) * size.height
            drawRect(
                if (b == 63 && sum > peak / 2) c.error else Vf.content,
                Offset(b * bw, size.height - hgt), Size(bw, hgt),
            )
        }
    }
}

@Composable
fun InfoBox(text: String, modifier: Modifier = Modifier, mono: Boolean = false) {
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(Vf.chip).padding(horizontal = 8.dp, vertical = 4.dp)) {
        Text(text, color = Vf.content, fontSize = if (mono) 10.sp else 12.sp, fontFamily = if (mono) FontFamily.Monospace else null, lineHeight = if (mono) 13.sp else 16.sp)
    }
}

fun shutterText(ns: Long): String = when {
    ns <= 0 -> "-"
    ns >= 950_000_000L -> "%.1fs".format(ns / 1e9).replace(".0s", "s")
    ns >= 250_000_000L -> "%.1fs".format(ns / 1e9)
    else -> "1/" + Math.round(1e9 / ns)
}

val ClearColor = Color(0x00000000)
