package red.elevated.ossfocus.profile

import android.content.Context
import android.os.Build
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import red.elevated.ossfocus.camera.CamCaps
import red.elevated.ossfocus.log.FLog
import java.io.File

/**
 * A recipe: one maker-specific way to get something the camera does not list for other apps (the full sensor
 * as a photo size, a frame rate above the listed ones). It names the keys the camera has to know, so it is
 * tried on any phone of that maker or chipset; the feature hunt decides on the phone whether it works.
 * Format: docs/PROFILES.md.
 */
class Recipe(val json: JSONObject, val maker: String) {
    val id: String = json.getString("id")

    /** "still-size" or "video-rate". */
    val kind: String = json.getString("kind")
    val title: String = json.optString("title", id)
    val sessionType: Int = json.optInt("sessionType", 0)
    val sessionTags: List<TagSetting> = tags(json.optJSONArray("sessionTags"))
    val requestTags: List<TagSetting> = tags(json.optJSONArray("requestTags"))
    val stillTags: List<TagSetting> = tags(json.optJSONArray("stillTags"))
    private val needs: JSONObject? = json.optJSONObject("needs")

    /** An effect: the place it takes among the controls ("blur", "beauty"), and the modes it is offered in. */
    val slot: String = json.optString("slot", "")
    val modes: List<String> = json.optJSONArray("modes").strings()

    /** "back", "front" or "" for both. */
    val facing: String = json.optString("facing", "")
    private val level: JSONObject? = json.optJSONObject("level")

    /**
     * The tags of an effect at [strength] (0..100): what switches it on, and its own strength key scaled into
     * the range the maker uses.
     */
    fun effectTags(strength: Int): List<TagSetting> {
        val l = level ?: return requestTags
        val key = l.optString("key", "")
        if (key.isEmpty()) return requestTags
        val lo = l.optDouble("min", 0.0)
        val hi = l.optDouble("max", 100.0)
        val v = lo + (hi - lo) * strength.coerceIn(0, 100) / 100.0
        val type = l.optString("type", "int")
        val value: Any = if (type.startsWith("float") || type == "double") v else Math.round(v)
        return requestTags + TagSetting(key, type, value)
    }
    private val still: JSONObject? = json.optJSONObject("still")
    private val video: JSONObject? = json.optJSONObject("video")

    /** The camera lists every key this recipe is built on. */
    fun applies(c: CamCaps): Boolean {
        val n = needs ?: return false
        var any = false
        for (kind in KINDS) {
            val want = n.optJSONArray(kind).strings()
            if (want.isEmpty()) continue
            any = true
            val have = c.keyNames(kind)
            if (!want.all { it in have }) return false
        }
        return any
    }

    /**
     * Photo sizes to ask for, largest first: "array" is the reported pixel array, "array*2" twice that per side
     * (quad sensors report the binned array), "WxH" a fixed size. Only sizes clearly above [above] are kept.
     */
    fun stillTargets(c: CamCaps, above: Long): List<Size> {
        if (kind != STILL) return emptyList()
        val arr = c.pixelArray
        val out = ArrayList<Size>()
        for (s in still?.optJSONArray("sizes").strings()) {
            val size = when {
                s == "array" -> arr
                s.startsWith("array*") -> s.substring(6).toIntOrNull()?.let { f -> arr?.let { Size(it.width * f, it.height * f) } }
                else -> parse(s)
            } ?: continue
            if (size.width <= MAX_SIDE && size.height <= MAX_SIDE && size.width.toLong() * size.height > above * 13 / 10 && size !in out) out += size
        }
        return out.sortedByDescending { it.width.toLong() * it.height }
    }

    /**
     * Video size and frame rate pairs to ask for: fixed "WxH@fps" entries, and a table the camera carries
     * itself (an int[] characteristic of width, height, rate triples).
     */
    fun videoTargets(c: CamCaps): List<Pair<Size, Int>> {
        if (kind != VIDEO) return emptyList()
        val v = video ?: return emptyList()
        val out = ArrayList<Pair<Size, Int>>()
        fun add(s: Size, fps: Int) {
            if (fps in 24..480 && s.width in 320..MAX_SIDE && s.height in 240..MAX_SIDE && (s to fps) !in out) out += s to fps
        }
        val table = v.optString("table", "")
        if (table.isNotEmpty()) {
            val t = c.ints(table)
            if (t != null) for (i in 0..t.size - 3 step 3) add(Size(t[i], t[i + 1]), t[i + 2])
        }
        for (e in v.optJSONArray("entries").strings()) {
            val at = e.split('@')
            val s = parse(at[0]) ?: continue
            add(s, at.getOrNull(1)?.toIntOrNull() ?: continue)
        }
        return out
    }

    companion object {
        const val STILL = "still-size"
        const val VIDEO = "video-rate"

        /** A maker's own processing switched on by request keys: background blur in video, face retouch. */
        const val EFFECT = "effect"
        private val KINDS = listOf("request", "session", "characteristics")
        private const val MAX_SIDE = 20000

        fun parse(s: String): Size? = runCatching {
            val p = s.trim().lowercase().split('x')
            Size(p[0].toInt(), p[1].toInt())
        }.getOrNull()

        private fun tags(a: JSONArray?): List<TagSetting> {
            if (a == null) return emptyList()
            val out = ArrayList<TagSetting>()
            for (i in 0 until a.length()) {
                val t = a.optJSONObject(i) ?: continue
                val key = t.optString("key", "")
                val value = t.opt("value") ?: continue
                if (key.isNotEmpty()) out += TagSetting(key, t.optString("type", "int"), value)
            }
            return out
        }

        /** Every recipe of one file. A broken entry is skipped, the others stay. */
        fun parseFile(text: String, name: String): List<Recipe> {
            val root = JSONObject(text)
            val maker = root.optString("maker", name)
            val arr = root.optJSONArray("recipes") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                runCatching { Recipe(arr.getJSONObject(i), maker) }.getOrNull()?.takeIf { it.kind == STILL || it.kind == VIDEO || (it.kind == EFFECT && it.slot.isNotEmpty()) }
            }
        }

        fun load(ctx: Context): List<Recipe> {
            val out = ArrayList<Recipe>()
            val files = runCatching { ctx.assets.list("recipes") }.getOrNull().orEmpty().filter { it.endsWith(".json") && !it.startsWith("_") }
            for (f in files.sorted()) {
                runCatching { out += parseFile(ctx.assets.open("recipes/$f").bufferedReader().use { it.readText() }, f.removeSuffix(".json")) }
                    .onFailure { FLog.w("recipes", "Recipe file $f was not read", it) }
            }
            return out.distinctBy { it.id }
        }
    }
}

/** Something the feature hunt proved on this phone: [recipe] gives [size] as a photo, or as video at [fps]. */
class Win(val recipe: Recipe, val size: Size, val fps: Int = 0, /** It arrived, but could not be confirmed as real. */ val unsure: Boolean = false) {
    val still get() = recipe.kind == Recipe.STILL
}

/** What the feature hunt found, kept per camera until the system is updated or the hunt runs again. */
class RecipeStore(ctx: Context) {
    private val file = File(ctx.filesDir, "recipes-won.json")
    private val stamp = Build.FINGERPRINT
    private var root = JSONObject()

    init {
        runCatching {
            if (file.isFile) {
                val o = JSONObject(file.readText())
                if (o.optString("stamp") == stamp) root = o
            }
        }
    }

    /** When the hunt last ran on this system build (wall clock, ms), 0 if never. */
    val ranAt: Long get() = root.optLong("ranAt", 0)

    @Synchronized
    fun wins(cameraId: String, recipes: List<Recipe>, unsureToo: Boolean): List<Win> {
        val arr = root.optJSONObject("cameras")?.optJSONArray(cameraId) ?: return emptyList()
        val out = ArrayList<Win>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val r = recipes.firstOrNull { it.id == o.optString("recipe") } ?: continue
            val s = Recipe.parse(o.optString("size")) ?: continue
            val unsure = o.optBoolean("unsure", false)
            if (!unsure || unsureToo) out += Win(r, s, o.optInt("fps", 0), unsure)
        }
        return out
    }

    @Synchronized
    fun put(found: Map<String, List<Win>>) {
        val cams = JSONObject()
        for ((id, list) in found) {
            val arr = JSONArray()
            for (w in list) arr.put(JSONObject().put("recipe", w.recipe.id).put("size", "${w.size.width}x${w.size.height}").put("fps", w.fps).put("unsure", w.unsure))
            cams.put(id, arr)
        }
        root = JSONObject().put("stamp", stamp).put("ranAt", System.currentTimeMillis()).put("cameras", cams)
        save()
    }

    /** A win that did not hold in real use. */
    @Synchronized
    fun drop(cameraId: String, w: Win) {
        val arr = root.optJSONObject("cameras")?.optJSONArray(cameraId) ?: return
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val same = o.optString("recipe") == w.recipe.id && o.optString("size") == "${w.size.width}x${w.size.height}" && o.optInt("fps", 0) == w.fps
            if (!same) keep.put(o)
        }
        root.optJSONObject("cameras")?.put(cameraId, keep)
        save()
    }

    @Synchronized
    fun clear() {
        root = JSONObject()
        runCatching { file.delete() }
    }

    private fun save() {
        runCatching { file.writeText(root.toString()) }.onFailure { FLog.w("recipes", "Hunt results were not stored", it) }
    }
}

private fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).map { get(it).toString() }
}
