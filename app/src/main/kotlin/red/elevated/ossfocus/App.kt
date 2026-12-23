package red.elevated.ossfocus

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import red.elevated.ossfocus.camera.Dbg
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.proc.NativeProc
import red.elevated.ossfocus.settings.P
import red.elevated.ossfocus.settings.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class App : Application() {
    lateinit var prefs: Prefs
        private set

    /** Press and hold the app's icon: straight into Video or to the front camera. */
    private fun shortcuts() {
        try {
            val sm = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
            fun one(id: String, label: String) = android.content.pm.ShortcutInfo.Builder(this, id)
                .setShortLabel(label)
                .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile))
                .setIntent(android.content.Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN).putExtra(MainActivity.EXTRA_OPEN, id))
                .build()
            sm.dynamicShortcuts = listOf(one("video", "Video"), one("selfie", "Selfie"))
        } catch (e: Exception) {
            FLog.w("app", "Launcher shortcuts could not be set", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        FLog.init(this)
        prefs = Prefs(this)
        FLog.verbose = prefs[P.verboseLog]
        shortcuts()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            FLog.e("crash", "Uncaught exception on ${t.name}", e)
            FLog.flush() // let the log writer finish
            previous?.uncaughtException(t, e)
        }
        FLog.i(
            "app",
            "OSS Focus ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE}) on ${Build.MANUFACTURER} ${Build.MODEL} " +
                "(${Build.DEVICE}), Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}",
        )
        runCatching { logDevice() }.onFailure { FLog.w("app", "Device summary failed: $it") }
        runCatching { logPreviousExits() }.onFailure { FLog.w("app", "Previous exits not readable: $it") }
        FLog.i("app", "Stored settings (everything else is at its default): ${prefs.dump()}")
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                FLog.i("app", "Thermal status: ${Dbg.thermal(pm.currentThermalStatus)}")
                pm.addThermalStatusListener(mainExecutor) { FLog.w("app", "Thermal status is now ${Dbg.thermal(it)}") }
            }
        }
    }

    /** What the phone is, as far as it matters for a camera: chip, memory, storage, build. */
    private fun logDevice() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
        FLog.i(
            "app",
            "Chip $soc (hardware ${Build.HARDWARE}, board ${Build.BOARD}), ABIs ${Build.SUPPORTED_ABIS.joinToString()}, build ${Build.DISPLAY}, " +
                "security patch ${Build.VERSION.SECURITY_PATCH}",
        )
        FLog.i(
            "app",
            "Memory ${mem.totalMem shr 20} MB total, ${mem.availMem shr 20} MB free, low=${mem.lowMemory}; app heap limit ${am.memoryClass} MB " +
                "(large ${am.largeMemoryClass} MB); native library loaded=${NativeProc.available}",
        )
        val fs = StatFs(Environment.getExternalStorageDirectory().path)
        FLog.i("app", "Storage for photos: ${fs.availableBytes shr 20} MB free of ${fs.totalBytes shr 20} MB")
        val dm = resources.displayMetrics
        FLog.i("app", "Display ${dm.widthPixels}x${dm.heightPixels} px, density ${dm.density}")
    }

    /** Why the app went away the last few times (crash, ANR, killed for memory, by the user...). */
    private fun logPreviousExits() {
        if (Build.VERSION.SDK_INT < 30) return
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        for (x in am.getHistoricalProcessExitReasons(packageName, 0, 4)) {
            FLog.i(
                "app",
                "Earlier exit ${fmt.format(Date(x.timestamp))}: ${exitReason(x.reason)}, status ${x.status}, importance ${x.importance}, " +
                    "memory ${x.rss / 1024} MB: ${x.description ?: "-"}",
            )
            // A crash in native code or an ANR comes with a trace; its head says where.
            val crashed = x.reason == 5 || x.reason == 6
            if (crashed) {
                runCatching {
                    x.traceInputStream?.bufferedReader()?.use { r -> r.lineSequence().take(60).joinToString("\n") }
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let { FLog.i("app", "Trace of that exit (first lines):\n$it") }
            }
        }
    }

    private fun exitReason(r: Int) = when (r) {
        1 -> "exited by itself"
        2 -> "killed by a signal"
        3 -> "killed by the system: low memory"
        4 -> "crash (Java)"
        5 -> "crash (native)"
        6 -> "ANR (not responding)"
        7 -> "initialization failure"
        8 -> "permission change"
        9 -> "excessive resource usage"
        10 -> "closed by the user"
        11 -> "killed for another user"
        12 -> "dependency died"
        13 -> "other"
        14 -> "frozen too long"
        else -> "reason $r"
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        FLog.w("app", "System asks to free memory: ${Dbg.trim(level)}")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        FLog.w("app", "System is out of memory")
    }
}
