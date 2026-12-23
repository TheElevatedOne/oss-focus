package red.elevated.ossfocus.camera

import android.content.Context
import android.os.Build
import org.json.JSONObject
import red.elevated.ossfocus.log.FLog
import java.io.File

/**
 * What this phone turned out not to deliver although it lists it: session layouts that gave no frames or were
 * refused, features whose captures failed. Kept across starts, so the same dead end is not tried every time;
 * forgotten when the system or the app is updated, or when the user asks for a new check.
 */
class Learned(ctx: Context) {
    private val file = File(ctx.filesDir, "learned.json")
    private val stamp: String = Build.FINGERPRINT + "/" +
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime }.getOrDefault(0L)
    private val fails = HashMap<String, Int>()

    /** Measured on this phone, such as how far a lens' focal length is off what the camera reports. */
    private val values = HashMap<String, Double>()

    init {
        runCatching {
            if (file.isFile) {
                val o = JSONObject(file.readText())
                if (o.optString("stamp") == stamp) {
                    val f = o.optJSONObject("fails")
                    if (f != null) for (k in f.keys()) fails[k] = f.optInt(k)
                    val v = o.optJSONObject("values")
                    if (v != null) for (k in v.keys()) values[k] = v.optDouble(k)
                } else {
                    FLog.i(TAG, "System or app changed: what was learned about this phone is checked again")
                }
            }
        }.onFailure { FLog.w(TAG, "learned.json cannot be read: $it") }
        if (fails.isNotEmpty()) FLog.i(TAG, "Known not to work on this phone: $fails")
    }

    /** Skipped from the second failure on: one failure can be chance (camera taken away, heat). */
    @Synchronized
    fun skip(key: String): Boolean = (fails[key] ?: 0) >= 2

    @Synchronized
    fun failed(key: String) {
        fails[key] = (fails[key] ?: 0) + 1
        save()
    }

    @Synchronized
    fun all(): Map<String, Int> = HashMap(fails)

    @Synchronized
    fun value(key: String): Float? = values[key]?.toFloat()?.takeIf { it.isFinite() }

    @Synchronized
    fun measured(key: String, value: Float) {
        values[key] = value.toDouble()
        save()
    }

    @Synchronized
    fun measures(): Map<String, Double> = HashMap(values)

    @Synchronized
    fun clear() {
        fails.clear()
        values.clear()
        save()
        FLog.i(TAG, "Forgotten: everything is tried again")
    }

    private fun save() {
        runCatching {
            val f = JSONObject()
            for ((k, v) in fails) f.put(k, v)
            val m = JSONObject()
            for ((k, v) in values) m.put(k, v)
            file.writeText(JSONObject().put("stamp", stamp).put("fails", f).put("values", m).toString())
        }.onFailure { FLog.w(TAG, "learned.json cannot be written: $it") }
    }

    private companion object {
        const val TAG = "learned"
    }
}
