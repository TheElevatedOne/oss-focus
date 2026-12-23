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
        val t0 = android.os.SystemClock.elapsedRealtime()
        FLog.i("export", "Building a report")
        val probe = probe(ctx, catalog, progress)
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
        FLog.i("export", "Report written: ${out.name} (${out.length() / 1024} kB) in ${android.os.SystemClock.elapsedRealtime() - t0} ms")
        return out
    }

    /**
     * What the phone says about its cameras changes only with the system or the app: asked once (it takes seconds
     * on a phone with slow extensions) and kept, so the next report is packed at once.
     */
    private fun probe(ctx: Context, catalog: CameraCatalog, progress: (String) -> Unit): JSONObject {
        val listed = runCatching { catalog.manager.cameraIdList.joinToString(",") }.getOrDefault("?")
        val key = Build.FINGERPRINT + "|" + BuildConfig.VERSION_CODE + "|" + listed
        val kept = File(ctx.filesDir, "probe-kept.json")
        runCatching {
            if (kept.isFile) {
                val o = JSONObject(kept.readText())
                if (o.optString("key") == key) {
                    FLog.i("export", "Camera probe: the one kept from an earlier report (same system, same app)")
                    return o.getJSONObject("probe").put("time", System.currentTimeMillis()).put("keptFrom", o.optLong("at"))
                }
            }
        }
        val p = DeviceProbe.run(ctx, catalog, progress)
        runCatching { kept.writeText(JSONObject().put("key", key).put("at", System.currentTimeMillis()).put("probe", p).toString()) }
        return p
    }

    /** One thread for building and writing reports. It belongs to the app, not to a screen: leaving the page does not stop it. */
    val worker: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "report") }

    const val FOLDER = "OSS Focus"

    /**
     * The report into Download/OSS Focus, complete before it shows up there. The place as text, or null when it
     * could not be written (nothing is left behind then).
     */
    fun saveToDownloads(ctx: Context, f: File): String? {
        val shown = "Download/$FOLDER/${f.name}"
        if (Build.VERSION.SDK_INT >= 29) {
            val r = ctx.contentResolver
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = runCatching { r.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
                .onFailure { FLog.e("export", "No entry in Downloads for ${f.name}", it) }.getOrNull() ?: return null
            return try {
                (r.openOutputStream(uri) ?: throw java.io.IOException("no stream for $uri")).use { out -> f.inputStream().use { it.copyTo(out, 1 shl 16) } }
                r.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                FLog.i("export", "Report saved: $shown (${f.length() / 1024} kB) -> $uri")
                shown
            } catch (t: Throwable) {
                FLog.e("export", "Report could not be written to $shown", t)
                runCatching { r.delete(uri, null, null) }
                null
            }
        }
        // Before Android 10: the folder itself, which needs the storage permission the camera asks for anyway.
        return try {
            @Suppress("DEPRECATION")
            val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), FOLDER).apply { mkdirs() }
            val part = File(dir, f.name + ".part")
            f.inputStream().use { i -> part.outputStream().use { i.copyTo(it, 1 shl 16) } }
            if (!part.renameTo(File(dir, f.name))) throw java.io.IOException("could not give ${part.name} its name")
            FLog.i("export", "Report saved: $shown (${f.length() / 1024} kB)")
            shown
        } catch (t: Throwable) {
            FLog.e("export", "Report could not be written to $shown", t)
            null
        }
    }

    /** The report into a file the user chose in the system's picker. An empty file is not left behind. */
    fun saveTo(ctx: Context, f: File, uri: Uri): Boolean = try {
        (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("no stream for $uri")).use { out -> f.inputStream().use { it.copyTo(out, 1 shl 16) } }
        FLog.i("export", "Report saved to the chosen place: $uri (${f.length() / 1024} kB)")
        true
    } catch (t: Throwable) {
        FLog.e("export", "Report could not be written to $uri", t)
        runCatching { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri) }
        false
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
