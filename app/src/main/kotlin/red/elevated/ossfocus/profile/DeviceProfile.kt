package red.elevated.ossfocus.profile

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import red.elevated.ossfocus.log.FLog
import java.io.File

/** One vendor tag (or any metadata key addressed by name) to put into requests. */
class TagSetting(val key: String, val type: String, val value: Any)

/**
 * Per-device tuning, written from an exported fine-tune report. Only applied when compatibility mode is off.
 * Format is documented in docs/PROFILES.md; unknown fields are ignored so old builds read new profiles.
 */
class DeviceProfile(val source: String, val json: JSONObject) {
    val name: String = json.optString("name", source)
    val notes: String = json.optString("notes", "")
    val extraCameraIds: List<String> = json.optJSONArray("extraCameraIds").strings()
    val hideCameraIds: Set<String> = json.optJSONArray("hideCameraIds").strings().toSet()
    val primaryBack: String? = json.optString("primaryBack", "").ifEmpty { null }
    val primaryFront: String? = json.optString("primaryFront", "").ifEmpty { null }
    val disabled: Set<String> = json.optJSONArray("disable").strings().toSet()

    /** The slow motion size and rate to try first, as "WxH@fps" (what the phone maker's own camera uses). */
    val slowMotion: String? = json.optString("slowMotion", "").ifEmpty { null }

    /** What only the maker's own camera app gets on this phone, in words, for the "This phone" page. */
    val makerOnly: List<String> = json.optJSONArray("makerOnly").strings()

    /** The real pixel count of the sensor behind a camera id ("8192x6144"), where the camera itself reports the binned one. */
    val sensor: Map<String, String> = json.optJSONObject("sensor").let { o ->
        if (o == null) emptyMap() else o.keys().asSequence().associateWith { o.optString(it) }
    }

    /** False for a profile written from the maker's app alone, before a phone of this model confirmed it. */
    val tested: Boolean = json.optBoolean("tested", true)

    /** Ways to more than the camera lists that belong to this model; the feature hunt tries them like the shipped ones. */
    val recipes: List<Recipe> = runCatching { Recipe.parseFile(json.toString(), name) }.getOrDefault(emptyList())

    /** camera id -> display zoom where that camera starts (overrides the focal length maths). */
    val lensBase: Map<String, Float> = json.optJSONObject("lensBase").let { o ->
        o?.keys()?.asSequence()?.associateWith { o.optDouble(it, 1.0).toFloat() }.orEmpty()
    }

    /** camera id -> forced still size for the Hi-Res mode, e.g. "9248x6936". */
    val highRes: Map<String, String> = json.optJSONObject("highRes").let { o ->
        o?.keys()?.asSequence()?.associateWith { o.optString(it) }.orEmpty()
    }
    private val requestTags: Map<String, List<TagSetting>> = tagMap(json.optJSONObject("requestTags"))
    private val sessionTags: Map<String, List<TagSetting>> = tagMap(json.optJSONObject("sessionTags"))

    /** [scope] is "all" plus one of photo, video, night, hires, raw, pro, portrait, slowmo, timelapse. */
    fun requestTags(scope: String): List<TagSetting> = requestTags["all"].orEmpty() + requestTags[scope].orEmpty()
    /** Tags that go on photo requests only (scope "<mode>.still"), e.g. the switch to the full sensor read-out. */
    fun stillTags(scope: String): List<TagSetting> = requestTags["$scope.still"].orEmpty()
    fun sessionTags(scope: String): List<TagSetting> = sessionTags["all"].orEmpty() + sessionTags[scope].orEmpty()

    fun isDisabled(feature: String) = feature in disabled

    /**
     * What a feature hunt on a phone of this model found for a camera ("found" in the profile, written from that
     * phone's report): used until this phone has run the hunt itself.
     */
    fun found(cameraId: String, recipes: List<Recipe>): List<Win> {
        val arr = json.optJSONObject("found")?.optJSONArray(cameraId) ?: return emptyList()
        val out = ArrayList<Win>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val r = recipes.firstOrNull { it.id == o.optString("recipe") && it.kind != Recipe.EFFECT } ?: continue
            val size = Recipe.parse(o.optString("size")) ?: continue
            out += Win(r, size, o.optInt("fps", 0))
        }
        return out
    }

    fun matches(): Boolean {
        val m = json.optJSONObject("match") ?: return false
        fun ok(field: String, actual: String): Boolean {
            val pattern = m.optString(field, "")
            if (pattern.isEmpty()) return true
            return runCatching { Regex(pattern, RegexOption.IGNORE_CASE).matches(actual) }.getOrDefault(false)
        }
        if (m.length() == 0) return false
        return ok("manufacturer", Build.MANUFACTURER) && ok("brand", Build.BRAND) && ok("model", Build.MODEL) &&
            ok("device", Build.DEVICE) && ok("product", Build.PRODUCT) && ok("hardware", Build.HARDWARE)
    }

    private fun tagMap(o: JSONObject?): Map<String, List<TagSetting>> {
        o ?: return emptyMap()
        val out = HashMap<String, List<TagSetting>>()
        for (scope in o.keys()) {
            val arr = o.optJSONArray(scope) ?: continue
            val list = ArrayList<TagSetting>()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val key = t.optString("key")
                val value = t.opt("value") ?: continue
                if (key.isNotEmpty()) list += TagSetting(key, t.optString("type", "int"), value)
            }
            out[scope] = list
        }
        return out
    }

    companion object {
        private const val TAG = "profile"
        private const val IMPORTED = "profile.json"

        fun importedFile(ctx: Context) = File(ctx.filesDir, IMPORTED)

        /** The imported profile wins (it is what the user is tuning); otherwise the first bundled match. */
        fun load(ctx: Context): DeviceProfile? {
            val imported = importedFile(ctx)
            if (imported.isFile) {
                runCatching { DeviceProfile("imported", JSONObject(imported.readText())) }
                    .onSuccess {
                        FLog.i(TAG, "Using imported profile '${it.name}'")
                        return it
                    }
                    .onFailure { FLog.e(TAG, "Imported profile is not valid JSON", it) }
            }
            val names = runCatching { ctx.assets.list("profiles") }.getOrNull().orEmpty()
            for (n in names.sorted()) {
                if (!n.endsWith(".json")) continue
                val p = runCatching {
                    DeviceProfile("assets/$n", JSONObject(ctx.assets.open("profiles/$n").bufferedReader().use { it.readText() }))
                }.onFailure { FLog.e(TAG, "Bundled profile $n is broken", it) }.getOrNull() ?: continue
                if (p.matches()) {
                    FLog.i(TAG, "Using bundled profile '${p.name}' ($n)")
                    return p
                }
            }
            FLog.i(TAG, "No device profile for ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            return null
        }

        /** Validates and stores a profile picked by the user. Returns an error text or null. */
        fun import(ctx: Context, text: String): String? = try {
            val p = DeviceProfile("imported", JSONObject(text))
            importedFile(ctx).writeText(p.json.toString(2))
            null
        } catch (e: Exception) {
            e.message ?: "Invalid profile"
        }

        fun clearImported(ctx: Context) {
            importedFile(ctx).delete()
        }
    }
}

private fun JSONArray?.strings(): List<String> {
    this ?: return emptyList()
    return (0 until length()).map { optString(it) }.filter { it.isNotEmpty() }
}
