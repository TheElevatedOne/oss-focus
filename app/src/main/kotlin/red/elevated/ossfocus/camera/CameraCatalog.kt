package red.elevated.ossfocus.camera

import android.content.Context
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import red.elevated.ossfocus.profile.Recipe
import red.elevated.ossfocus.profile.RecipeStore
import red.elevated.ossfocus.profile.Win
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.profile.DeviceProfile
import kotlin.math.abs
import kotlin.math.roundToInt

enum class LensKind { ULTRAWIDE, MAIN, TELE, PRESET }

/** What a camera is to the app. */
enum class Role(val label: String) {
    MAIN("Main"), ULTRAWIDE("Ultra-wide"), TELE("Telephoto"), MACRO("Macro"), MONO("Black and white"),
    DEPTH("Depth or helper sensor"), VIEW("Another view of the same lenses"), EXTERNAL("External"), OTHER("Extra"),
}

/** How the app gets to a camera: by zooming, with the Macro switch, from the camera list, or not at all. */
enum class Reach { ZOOM, MACRO, PICK, NONE }

/**
 * One camera with what it is and how it is reached. [ratio] is its view against the main lens (0 = not known),
 * [behind] the camera it is a lens of.
 */
class Lens(val cam: CamInfo, val role: Role, val ratio: Float, val reach: Reach, val behind: String? = null) {
    /** A few characters for a button. */
    val short: String
        get() = when (role) {
            Role.MONO -> "B&W"
            Role.VIEW -> "View"
            Role.DEPTH -> "Depth"
            else -> role.label
        } + " " + cam.id

    val title: String
        get() = buildString {
            append(role.label)
            if (ratio > 0f && (role == Role.TELE || role == Role.ULTRAWIDE)) append(" ").append(LensStop(ratio, LensKind.MAIN).label).append("×")
            append(" · camera ").append(cam.id)
            if (cam.megapixels >= 0.5f) append(" · ").append(if (cam.megapixels >= 9.95f) "%.0f".format(cam.megapixels) else "%.1f".format(cam.megapixels)).append(" MP")
        }
}

/** A camera device and the display zoom that corresponds to its own zoom ratio 1.0. */
class ZoomDevice(val cam: CamInfo, val base: Float) {
    val minDisplay get() = base * cam.zoomMin
    val maxDisplay get() = base * cam.zoomMax
}

/**
 * A button in the zoom strip. [camId] is the camera whose lens gives this view and [base] the zoom at which
 * that lens shows all it sees: what holding the button down pins the app to.
 */
class LensStop(val zoom: Float, val kind: LensKind, text: String? = null, val camId: String? = null, val base: Float = zoom) {
    /** A focal length button (Street mode) keeps its own text instead of showing the zoom factor. */
    val fixedText: Boolean = text != null
    val label: String = text ?: when {
        zoom < 1f -> "%.1f".format(zoom).trimStart('0')
        abs(zoom - zoom.roundToInt()) < 0.08f -> zoom.roundToInt().toString()
        else -> "%.1f".format(zoom)
    }
}

/**
 * The lens whose own view the zoom [z] lies in: the last real lens starting at or below it. Null on the main lens
 * and its crops (the 2x button), and where no lens is known for that stretch of the range.
 */
fun lensAt(stops: List<LensStop>, z: Float): LensStop? {
    val s = stops.filter { it.camId != null && !it.fixedText && it.kind != LensKind.PRESET && it.base <= z + 0.001f }.maxByOrNull { it.base }
    return s?.takeIf { it.kind != LensKind.MAIN }
}

/** All cameras looking the same way, stitched into one continuous zoom range. */
class FacingGroup(
    val front: Boolean,
    val devices: List<ZoomDevice>,
    val stops: List<LensStop>,
    val macro: CamInfo?,
    /** Every camera looking this way, also those the zoom range does not reach. */
    val lenses: List<Lens> = emptyList(),
) {
    /** Cameras that only the camera list reaches. */
    val extras: List<Lens> get() = lenses.filter { it.reach == Reach.PICK }

    val minZoom: Float = devices.minOf { it.minDisplay }
    val maxZoom: Float = devices.maxOf { it.maxDisplay }
    val primary: ZoomDevice = devices.firstOrNull { abs(it.base - 1f) < 0.001f } ?: devices.first()

    /** The device that should serve display zoom [z]: the longest lens that still covers it. */
    fun resolve(z: Float): ZoomDevice {
        val candidates = devices.filter { z >= it.minDisplay - 0.005f }
        return candidates.maxByOrNull { it.base } ?: devices.minBy { it.minDisplay }
    }
}

/**
 * Enumerates cameras and works out which lens covers which zoom. With compatibility mode on only the
 * cameras Android lists are used; in fine-tune mode hidden ids are probed and the device profile is applied.
 */
class CameraCatalog(private val ctx: Context) {
    val manager: CameraManager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /** Makers' ways to more than the camera lists, and which of them the feature hunt proved on this phone. */
    private val shipped: List<Recipe> by lazy { Recipe.load(ctx) }
    val recipes: List<Recipe> get() = (profile?.recipes.orEmpty() + shipped).distinctBy { it.id }
    val won by lazy { RecipeStore(ctx) }

    /** Also use what the feature hunt saw arrive but could not confirm. */
    @Volatile var unsureToo = false

    /** This phone's own finds; before it has hunted itself, those its profile brings from a phone of the same model. */
    private fun winsFor(id: String): List<Win> {
        val own = won.wins(id, recipes, unsureToo)
        return if (own.isNotEmpty() || won.ranAt != 0L) own else profile?.found(id, recipes).orEmpty()
    }

    /** Hands every camera what the feature hunt found for it. */
    fun applyWins() {
        val all = synchronized(cache) { cache.values.filterNotNull() }
        for (c in all) {
            c.wins = winsFor(c.id)
            if (c.wins.isNotEmpty()) FLog.i(TAG, "Camera ${c.id}: found by the feature hunt: " + c.wins.joinToString { "${it.recipe.id} ${it.size}" + if (it.fps > 0) "@${it.fps}" else "" })
        }
    }

    fun dropWin(c: CamInfo, w: Win) {
        won.drop(c.id, w)
        c.wins = c.wins - w
    }
    private val cache = HashMap<String, CamInfo?>()

    var profile: DeviceProfile? = null
        private set
    var all: List<CamInfo> = emptyList()
        private set
    var back: FacingGroup? = null
        private set
    var front: FacingGroup? = null
        private set

    fun info(id: String): CamInfo? = synchronized(cache) {
        cache.getOrPut(id) {
            runCatching { CamInfo(id, manager.getCameraCharacteristics(id), hidden = false, manager = manager) }.getOrNull()
                ?.also { it.wins = winsFor(id) }
        }
    }

    /** Ids Android does not list but the HAL still answers for (aux lenses on many phones). */
    fun probeHiddenIds(listed: Set<String>, limit: Int = 160): List<String> {
        val found = ArrayList<String>()
        for (i in 0 until limit) {
            val id = i.toString()
            if (id in listed) continue
            if (runCatching { manager.getCameraCharacteristics(id) }.isSuccess) found += id
        }
        return found
    }

    fun load(compat: Boolean, useProfile: Boolean, hiddenCams: Boolean) {
        synchronized(cache) { cache.clear() }
        profile = if (!compat && useProfile) DeviceProfile.load(ctx) else null
        val listed = runCatching { manager.cameraIdList.toList() }.getOrElse {
            FLog.e(TAG, "cameraIdList failed", it)
            emptyList()
        }
        FLog.i(TAG, "Camera ids listed by Android: $listed")
        val cams = ArrayList<CamInfo>()
        for (id in listed) {
            runCatching { CamInfo(id, manager.getCameraCharacteristics(id), false, manager) }
                .onSuccess { cams += it }
                .onFailure { FLog.w(TAG, "No characteristics for listed camera $id", it) }
        }
        if (!compat) {
            val extra = LinkedHashSet<String>(profile?.extraCameraIds.orEmpty())
            if (hiddenCams) extra += probeHiddenIds(listed.toSet())
            if (extra.isNotEmpty()) FLog.i(TAG, "Unlisted camera ids to try (profile + probe): $extra")
            for (id in extra) {
                if (cams.any { it.id == id }) continue
                runCatching { CamInfo(id, manager.getCameraCharacteristics(id), true, manager) }.onSuccess { cams += it }
                    .onFailure { FLog.d(TAG, "Unlisted camera $id has no characteristics: $it") }
            }
        }
        val hide = profile?.hideCameraIds.orEmpty()
        if (hide.isNotEmpty()) FLog.i(TAG, "Camera ids hidden by the profile: $hide")
        cams.removeAll { it.id in hide }
        synchronized(cache) { cams.forEach { cache[it.id] = it } }
        applyWins()
        all = cams
        cams.forEach { FLog.i(TAG, it.describe()) }
        val outside = cams.filter { it.facing != CameraMetadata.LENS_FACING_BACK && it.facing != CameraMetadata.LENS_FACING_FRONT }
        back = buildGroup(cams.filter { it.facing == CameraMetadata.LENS_FACING_BACK }, false, outside)
        front = buildGroup(cams.filter { it.facing == CameraMetadata.LENS_FACING_FRONT }, true)
        if (back == null && front == null) {
            // External (USB) cameras only: treat them as the back group so the app is still usable.
            FLog.w(TAG, "No usable back or front camera among ${cams.size}: using all of them as one group")
            back = buildGroup(cams, false)
        }
        cams.filter { !it.backwardCompatible || it.map == null }.forEach {
            FLog.d(TAG, "Camera ${it.id} is left out of the lens map (backward compatible=${it.backwardCompatible}, stream map=${it.map != null})")
        }
        listOfNotNull(back, front).forEach { g ->
            FLog.i(
                TAG,
                "${if (g.front) "front" else "back"} group: devices=" +
                    g.devices.joinToString { "${it.cam.id}@${it.base}x[${it.minDisplay}..${it.maxDisplay}]" } +
                    " stops=" + g.stops.joinToString { it.label + (it.camId?.let { id -> "(cam $id)" } ?: "") } + " macro=${g.macro?.id}",
            )
            g.lenses.forEach { FLog.d(TAG, "  ${it.title}: reached by ${it.reach}" + (it.behind?.let { b -> ", a lens of camera $b" } ?: "")) }
        }
    }

    private fun buildGroup(cams: List<CamInfo>, front: Boolean, outside: List<CamInfo> = emptyList()): FacingGroup? {
        val usable = cams.filter { it.backwardCompatible && it.map != null }
        if (usable.isEmpty()) return null
        val forced = if (front) profile?.primaryFront else profile?.primaryBack
        // Android lists the default camera of each facing first.
        val primaryCam = usable.firstOrNull { it.id == forced } ?: (usable.firstOrNull { !it.hidden } ?: usable.first()).let { first ->
            if (first.isMono) usable.firstOrNull { !it.isMono && !it.hidden } ?: first else first
        }
        val devices = arrayListOf(ZoomDevice(primaryCam, 1f))
        val stops = ArrayList<LensStop>()
        val lenses = ArrayList<Lens>()
        fun addStop(z: Float, kind: LensKind, lens: CamInfo? = null, base: Float = z): Boolean {
            if (stops.any { abs(it.zoom - z) / z < 0.08f }) return false
            stops += LensStop(z, kind, null, lens?.id, base)
            return true
        }
        fun roleOf(ratio: Float) = when (kindOf(ratio)) {
            LensKind.ULTRAWIDE -> Role.ULTRAWIDE
            LensKind.TELE -> Role.TELE
            else -> Role.MAIN
        }

        // Lenses behind the primary logical camera: the HAL switches between them as the zoom ratio moves.
        val physical = primaryCam.physicalIds.mapNotNull { info(it) }
        val mainEq = mainEqFocal(primaryCam, physical)
        val ratios = physical.associateWith { p ->
            if (p.eqFocal <= 0f || mainEq <= 0f) 0f else profile?.lensBase?.get(p.id) ?: nice(p.eqFocal / mainEq)
        }
        // The 1x button belongs to the lens the logical camera shows there, or to the camera itself.
        val mainLens = physical.filter { !it.isMono && it.backwardCompatible && abs(ratios.getValue(it) - 1f) < 0.08f }.minByOrNull { abs(ratios.getValue(it) - 1f) }
            ?: primaryCam.takeIf { physical.isEmpty() }
        addStop(1f, LensKind.MAIN, mainLens, 1f)
        lenses += Lens(primaryCam, Role.MAIN, 1f, Reach.ZOOM)
        for (p in physical) {
            val ratio = ratios.getValue(p)
            val role = when {
                !p.backwardCompatible -> Role.DEPTH
                p.isMono -> Role.MONO
                ratio <= 0f -> Role.OTHER
                else -> roleOf(ratio)
            }
            val inRange = ratio > 0f && !p.isMono && p.backwardCompatible && ratio >= primaryCam.zoomMin - 0.05f && ratio <= primaryCam.zoomMax
            if (inRange) addStop(ratio.coerceAtLeast(primaryCam.zoomMin), kindOf(ratio), p, ratio)
            lenses += Lens(p, role, ratio, if (inRange) Reach.ZOOM else Reach.NONE, primaryCam.id)
        }
        if (primaryCam.zoomMin < 0.95f) addStop(primaryCam.zoomMin, LensKind.ULTRAWIDE)

        // Stand-alone cameras that the logical camera does not already contain.
        var macro: CamInfo? = null
        for (c in usable) {
            if (c === primaryCam || c.id in primaryCam.physicalIds) continue
            val override = profile?.lensBase?.get(c.id)
            val known = override != null || (c.eqFocal > 0f && mainEq > 0f)
            val ratio = override ?: if (known) nice(c.eqFocal / mainEq) else 0f
            if (c.isMono) {
                lenses += Lens(c, Role.MONO, ratio, Reach.PICK)
                continue
            }
            if (c.isLogical && c.physicalIds.isNotEmpty() &&
                (c.physicalIds.all { it in primaryCam.physicalIds || it == primaryCam.id })
            ) {
                lenses += Lens(c, Role.VIEW, 0f, Reach.PICK) // another logical view of the same lenses (bokeh pairs etc.)
                continue
            }
            if (!known) {
                lenses += Lens(c, Role.OTHER, 0f, Reach.PICK)
                continue
            }
            if (override == null && c.megapixels <= 5.5f && ratio in 0.75f..1.6f) {
                lenses += Lens(c, Role.MACRO, ratio, if (macro == null) Reach.MACRO else Reach.PICK)
                if (macro == null) macro = c
                continue
            }
            // A second main-like camera, or one more of a lens that is there already: from the camera list.
            if (ratio in 0.92f..1.08f || stops.any { abs(it.zoom - ratio) / ratio < 0.08f } ||
                (primaryCam.isLogical && physical.any { ratios.getValue(it) > 0f && abs(ratios.getValue(it) - ratio) / ratio < 0.08f })
            ) {
                lenses += Lens(c, if (ratio in 0.92f..1.08f) Role.OTHER else roleOf(ratio), ratio, Reach.PICK)
                continue
            }
            devices += ZoomDevice(c, ratio)
            addStop(ratio, kindOf(ratio), c, ratio)
            lenses += Lens(c, roleOf(ratio), ratio, Reach.ZOOM)
        }
        // Depth and other helper sensors, and what is plugged in.
        for (c in cams) if (c !in usable) lenses += Lens(c, Role.DEPTH, 0f, Reach.NONE)
        for (c in outside) lenses += Lens(c, Role.EXTERNAL, 0f, if (c.backwardCompatible && c.map != null) Reach.PICK else Reach.NONE)

        val group0 = FacingGroup(front, devices, emptyList(), macro)
        // A crop of the main lens: held down, it pins that lens.
        if (group0.maxZoom >= 2f && stops.none { it.zoom in 1.6f..2.6f } && !front) addStop(2f, LensKind.PRESET, mainLens, 1f)
        return FacingGroup(front, devices, stops.sortedBy { it.zoom }, macro, lenses)
    }

    /** The lens the logical camera shows at zoom ratio 1.0. */
    private fun mainEqFocal(primary: CamInfo, physical: List<CamInfo>): Float {
        if (physical.isEmpty()) return primary.eqFocal
        physical.firstOrNull { abs(it.focal - primary.focal) < 0.02f && it.eqFocal > 0f }?.let { return it.eqFocal }
        if (primary.eqFocal > 0f) return primary.eqFocal
        return physical.filter { it.eqFocal > 0f }.minByOrNull { abs(it.eqFocal - 26f) }?.eqFocal ?: 0f
    }

    private fun kindOf(ratio: Float) = when {
        ratio < 0.92f -> LensKind.ULTRAWIDE
        ratio > 1.3f -> LensKind.TELE
        else -> LensKind.MAIN
    }

    /** Snap to the numbers phone makers print on the buttons (0.5, 0.6, 2, 3, 3.2, 5, 10 ...). */
    private fun nice(r: Float): Float = when {
        r < 1f -> (r * 10f).roundToInt() / 10f
        abs(r - r.roundToInt()) < 0.12f -> r.roundToInt().toFloat()
        else -> (r * 10f).roundToInt() / 10f
    }

    companion object {
        private const val TAG = "catalog"
    }
}
