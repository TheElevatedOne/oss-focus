package red.elevated.ossfocus.ui

import red.elevated.ossfocus.settings.Prefs
import red.elevated.ossfocus.settings.P
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.Icons
import android.hardware.camera2.CameraMetadata
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import red.elevated.ossfocus.camera.CamState
import red.elevated.ossfocus.camera.Live
import red.elevated.ossfocus.camera.ProValues
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private fun awbName(m: Int) = when (m) {
    CameraMetadata.CONTROL_AWB_MODE_AUTO -> "Auto"
    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "Tungsten"
    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "Fluor."
    CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "Warm fl."
    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "Daylight"
    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "Cloudy"
    CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "Twilight"
    CameraMetadata.CONTROL_AWB_MODE_SHADE -> "Shade"
    else -> "WB $m"
}

/** Slider position 0..1 <-> value on a logarithmic scale. */
private fun logPos(v: Double, lo: Double, hi: Double) = if (hi <= lo) 0f else (ln(v / lo) / ln(hi / lo)).toFloat().coerceIn(0f, 1f)
private fun logVal(p: Float, lo: Double, hi: Double) = lo * (hi / lo).pow(p.toDouble())

/**
 * Pro mode controls: ISO, shutter, exposure compensation, white balance and focus. Touching ISO or shutter
 * switches exposure to manual, starting from what auto exposure was using so the picture does not jump.
 */
@Composable
fun ProPanel(st: CamState, live: Live, onPro: (ProValues) -> Unit, onEv: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    var sel by rememberSaveable { mutableStateOf("") }
    val pro = st.pro
    val manualExp = pro.iso != null && pro.shutterNs != null
    val hasIso = st.isoMax > st.isoMin
    val hasShutter = st.shutterMax > st.shutterMin
    val hasEv = st.evMax > st.evMin && st.evStep > 0f
    val hasFocus = st.minFocus > 0f
    val wbPresets = st.awbModes.filter { it != CameraMetadata.CONTROL_AWB_MODE_OFF }
    // A control that the current lens does not have must not stay open after a lens change.
    val usable = when (sel) {
        "iso" -> hasIso
        "shutter" -> hasShutter
        "ev" -> hasEv
        "wb" -> wbPresets.size > 1 || st.manualWb
        "focus" -> hasFocus
        else -> false
    }

    Column(Modifier.fillMaxWidth()) {
        if (usable) {
            Row(
                Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                @Composable
                fun auto(on: Boolean, label: String = "AUTO", click: () -> Unit) {
                    Box(
                        Modifier.width(64.dp).fillMaxHeight().padding(vertical = 6.dp).clip(CircleShape)
                            .background(if (on) c.primaryContainer else Vf.button).clickable(onClick = click),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (on) c.onPrimaryContainer else Vf.content, maxLines = 1)
                    }
                }
                when (sel) {
                    "iso" -> {
                        auto(!manualExp) { onPro(pro.copy(iso = null, shutterNs = null)) }
                        val lo = st.isoMin.toDouble().coerceAtLeast(1.0)
                        val hi = st.isoMax.toDouble()
                        val cur = (pro.iso ?: live.iso).coerceIn(st.isoMin, st.isoMax)
                        Slider(
                            value = logPos(cur.toDouble(), lo, hi),
                            onValueChange = { p ->
                                val iso = logVal(p, lo, hi).roundToInt().coerceIn(st.isoMin, st.isoMax)
                                // Entering manual: keep the brightness by moving the shutter the other way.
                                val t = pro.shutterNs ?: live.exposureNs.coerceIn(st.shutterMin, st.shutterMax)
                                onPro(pro.copy(iso = iso, shutterNs = t))
                            },
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                    }
                    "shutter" -> {
                        auto(!manualExp) { onPro(pro.copy(iso = null, shutterNs = null)) }
                        val lo = st.shutterMin.toDouble().coerceAtLeast(1000.0)
                        val hi = st.shutterMax.toDouble().coerceAtMost(30e9)
                        val cur = (pro.shutterNs ?: live.exposureNs).toDouble().coerceIn(lo, hi)
                        Slider(
                            value = logPos(cur, lo, hi),
                            onValueChange = { p ->
                                val t = logVal(p, lo, hi).toLong().coerceIn(st.shutterMin, st.shutterMax)
                                val iso = pro.iso ?: live.iso.coerceIn(st.isoMin, st.isoMax)
                                onPro(pro.copy(iso = iso, shutterNs = t))
                            },
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                    }
                    "ev" -> {
                        auto(st.ev == 0, "0") { onEv(0) }
                        Slider(
                            value = st.ev.toFloat(),
                            onValueChange = { onEv(it.roundToInt()) },
                            valueRange = st.evMin.toFloat()..st.evMax.toFloat(),
                            enabled = !manualExp,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                    }
                    "wb" -> {
                        auto(pro.kelvin == null, if (pro.kelvin == null) awbName(pro.awbMode).uppercase() else "PRESET") {
                            if (pro.kelvin != null) {
                                onPro(pro.copy(kelvin = null))
                            } else if (wbPresets.isNotEmpty()) {
                                val i = wbPresets.indexOf(pro.awbMode)
                                onPro(pro.copy(awbMode = wbPresets[(i + 1) % wbPresets.size]))
                            }
                        }
                        if (st.manualWb) {
                            Slider(
                                value = (pro.kelvin ?: 5500).toFloat(),
                                onValueChange = { onPro(pro.copy(kelvin = (it / 50f).roundToInt() * 50)) },
                                valueRange = 2000f..10000f,
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                            )
                        } else {
                            Text("Tap to change the preset", color = Vf.dim, fontSize = 12.sp, modifier = Modifier.padding(start = 12.dp))
                        }
                    }
                    "focus" -> {
                        auto(pro.focus == null, "AF") { onPro(pro.copy(focus = null)) }
                        // left = infinity, right = closest
                        Slider(
                            value = pro.focus ?: live.focusDiopters.coerceIn(0f, st.minFocus),
                            onValueChange = { onPro(pro.copy(focus = it)) },
                            valueRange = 0f..st.minFocus,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val changed = pro != ProValues() || st.ev != 0
            Box(
                Modifier.width(36.dp).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(Vf.chip)
                    .clickable(enabled = changed) {
                        sel = ""
                        onPro(ProValues())
                        onEv(0)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Refresh, "Everything back to automatic", Modifier.size(18.dp), tint = if (changed) Vf.content else Vf.disabled)
            }
            @Composable
            fun cell(id: String, title: String, value: String, enabled: Boolean, manual: Boolean) {
                val on = sel == id && usable
                Column(
                    Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(12.dp))
                        .background(if (on) Vf.button else Vf.chip)
                        .clickable(enabled = enabled) { sel = if (on) "" else id },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(title, fontSize = 10.sp, color = if (enabled) Vf.dim else Vf.disabled)
                    Text(
                        value, fontSize = 13.sp, maxLines = 1,
                        fontWeight = if (manual) FontWeight.Bold else FontWeight.Normal,
                        color = when {
                            !enabled -> Vf.disabled
                            manual -> c.primary
                            else -> Vf.content
                        },
                    )
                }
            }
            cell("iso", "ISO", (pro.iso ?: live.iso).let { if (it > 0) it.toString() else "-" }, hasIso, manualExp)
            cell("shutter", "S", shutterText(pro.shutterNs ?: live.exposureNs), hasShutter, manualExp)
            cell("ev", "EV", if (hasEv) "%+.1f".format(st.ev * st.evStep) else "-", hasEv && !manualExp, st.ev != 0)
            cell("wb", "WB", pro.kelvin?.let { "${it}K" } ?: awbName(pro.awbMode), wbPresets.size > 1 || st.manualWb, pro.kelvin != null || pro.awbMode != CameraMetadata.CONTROL_AWB_MODE_AUTO)
            cell(
                "focus", "FOCUS",
                pro.focus?.let { if (it < 0.01f) "∞" else "%.2fm".format(1f / it) } ?: "AF",
                hasFocus, pro.focus != null,
            )
        }
    }
}

private fun encodePreset(p: ProValues, ev: Int) =
    listOf<Any?>(p.iso, p.shutterNs, p.focus, p.kelvin, p.awbMode, ev).joinToString(";") { it?.toString() ?: "" }

private fun decodePreset(s: String): Pair<ProValues, Int>? {
    val f = s.split(';')
    if (f.size != 6) return null
    val iso = f[0].toIntOrNull()
    val shutter = f[1].toLongOrNull()
    val manual = iso != null && shutter != null
    return ProValues(
        if (manual) iso else null, if (manual) shutter else null, f[2].toFloatOrNull(), f[3].toIntOrNull(), f[4].toIntOrNull() ?: 1,
    ) to (f[5].toIntOrNull() ?: 0)
}

private fun presetText(p: ProValues, ev: Int): String {
    val parts = ArrayList<String>()
    if (p.iso != null && p.shutterNs != null) {
        parts += "ISO ${p.iso}"
        parts += shutterText(p.shutterNs)
    } else if (ev != 0) {
        parts += "EV %+d".format(ev)
    }
    p.kelvin?.let { parts += "${it}K" }
    p.focus?.let { parts += "MF" }
    return if (parts.isEmpty()) "all auto" else parts.take(2).joinToString(" ")
}

/** Three stored sets of Pro values: the name loads a set, the disk stores the current values in it. */
@Composable
fun PresetRow(st: CamState, prefs: Prefs, onPro: (ProValues) -> Unit, onEv: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (slot in 1..3) {
            val pref = P.proPreset(slot)
            val saved = decodePreset(prefs[pref])
            Row(
                Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(14.dp)).background(Vf.chip),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().clickable(enabled = saved != null) {
                        saved?.let { (p, ev) ->
                            // Values from another lens may not fit this one.
                            val manual = p.iso != null && p.shutterNs != null && st.isoMax > st.isoMin && st.shutterMax > st.shutterMin
                            onPro(
                                p.copy(
                                    iso = if (manual) p.iso!!.coerceIn(st.isoMin, st.isoMax) else null,
                                    shutterNs = if (manual) p.shutterNs!!.coerceIn(st.shutterMin, st.shutterMax) else null,
                                    focus = p.focus?.takeIf { st.minFocus > 0f }?.coerceIn(0f, st.minFocus),
                                    kelvin = p.kelvin?.takeIf { st.manualWb },
                                    awbMode = if (p.awbMode in st.awbModes) p.awbMode else 1,
                                ),
                            )
                            onEv(if (manual) 0 else ev.coerceIn(st.evMin, st.evMax))
                        }
                    }.padding(start = 10.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("C$slot", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (saved != null) c.primary else Vf.dim)
                    Text(saved?.let { presetText(it.first, it.second) } ?: "empty", fontSize = 10.sp, color = Vf.dim, maxLines = 1)
                }
                Box(
                    Modifier.width(40.dp).fillMaxHeight().clickable { prefs[pref] = encodePreset(st.pro, st.ev) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Save, "Store the current values in C$slot", Modifier.size(18.dp), tint = Vf.content)
                }
            }
        }
    }
}
