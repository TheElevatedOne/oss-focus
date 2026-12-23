package red.elevated.ossfocus.probe

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import red.elevated.ossfocus.BuildConfig
import red.elevated.ossfocus.camera.CameraCatalog
import red.elevated.ossfocus.log.FLog
import red.elevated.ossfocus.profile.DeviceProfile
import red.elevated.ossfocus.settings.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds the fine-tune report: one zip with everything needed to write a profile for this phone. */
object ReportExporter {
    fun build(
        ctx: Context, catalog: CameraCatalog, prefs: Prefs, active: JSONObject?, hunt: JSONObject?, progress: (String) -> Unit,
    ): File {
        val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val model = (Build.MANUFACTURER + "-" + Build.MODEL).replace(Regex("[^A-Za-z0-9._-]+"), "_")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val out = File(dir, "ossfocus-report-$model-$stamp.zip")
        FLog.i("export", "Building a report")
        val probe = DeviceProbe.run(ctx, catalog, progress)
        progress("Packing")
        FLog.flush()
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            fun text(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
            text(
                "README.txt",
                "OSS Focus ${BuildConfig.VERSION_NAME} fine-tune report\n" +
                    "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE}\n\n" +
                    "probe.json     what the phone reports about its cameras (no camera was opened)\n" +
                    "active.json    result of the active test (each camera opened, streams and captures timed)\n" +
                    "hunt.json      result of the feature hunt (makers' ways to more than the camera lists)\n" +
                    "settings.json  app settings at export time\n" +
                    "profile.json   the device profile in use, if any\n" +
                    "learned.json   what the app found out on this phone by itself: what failed, and lenses measured by panoramas\n" +
                    "logs/          app logs of the last sessions, newest last. A line is: time, ms since the app started,\n" +
                    "               level/tag, [thread]. Levels: E W problems, I what the app did, D detail, V per-frame (verbose)\n" +
                    "logcat.txt     system log lines of this app\n\n" +
                    "The report holds no photos, no location and no account data.\n",
            )
            text("probe.json", probe.toString(1))
            if (active != null) text("active.json", active.toString(1))
            if (hunt != null) text("hunt.json", hunt.toString(1))
            text("settings.json", prefs.dump().toString(1))
            catalog.profile?.let { text("profile.json", it.json.toString(1)) }
                ?: DeviceProfile.importedFile(ctx).takeIf { it.isFile }?.let { text("profile.json", it.readText()) }
            File(ctx.filesDir, "learned.json").takeIf { it.isFile }?.let { f -> runCatching { text("learned.json", f.readText()) } }
            for (f in FLog.files()) {
                zip.putNextEntry(ZipEntry("logs/" + f.name))
                runCatching { f.inputStream().use { it.copyTo(zip) } }
                zip.closeEntry()
            }
            text("logcat.txt", logcat())
        }
        FLog.i("export", "Report written: ${out.name} (${out.length() / 1024} kB)")
        return out
    }

    private fun logcat(): String = try {
        val p = ProcessBuilder("logcat", "-d", "-t", "12000", "-v", "threadtime", "--pid=" + android.os.Process.myPid())
            .redirectErrorStream(true).start()
        val s = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        s
    } catch (t: Throwable) {
        "logcat failed: $t"
    }

    fun uri(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)

    fun shareIntent(ctx: Context, f: File): Intent =
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri(ctx, f))
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            "Share report",
        )
}
