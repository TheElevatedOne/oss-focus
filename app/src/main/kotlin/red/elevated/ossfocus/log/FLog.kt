package red.elevated.ossfocus.log

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * App log: goes to logcat, to an in-memory ring (shown in the fine-tune screen) and to a session file
 * (bundled into the exported report). Nothing leaves the phone unless the user exports it.
 *
 * A line reads `12:01:02.345 +   8123 I/cam [cam]: text`: wall clock, milliseconds since the app started, level,
 * tag and the thread that wrote it. Levels: E and W are problems, I is what the app decided or did, D is the detail
 * needed to follow it (every camera call, request and result), V is per-frame data and only written when the
 * verbose switch of the fine-tune screen is on.
 */
object FLog {
    private const val RING = 8000
    private const val KEEP_FILES = 8
    private const val MAX_FILE = 6L * 1024 * 1024
    private val ring = ArrayDeque<String>(RING)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val writerThread = Executors.newSingleThreadExecutor { r -> Thread(r, "flog").apply { isDaemon = true } }
    private val t0 = SystemClock.elapsedRealtime()
    private var writer: FileWriter? = null
    private var dir: File? = null
    private var base = ""
    private var part = 1
    private var written = 0L

    @Volatile
    var verbose = false

    /** Milliseconds since the process started logging. */
    fun uptime(): Long = SystemClock.elapsedRealtime() - t0

    fun init(ctx: Context) {
        val d = File(ctx.filesDir, "logs").apply { mkdirs() }
        dir = d
        d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP_FILES - 1)?.forEach { it.delete() }
        base = "session-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        writer = runCatching { FileWriter(File(d, "$base.log"), true) }.getOrNull()
    }

    fun files(): List<File> = dir?.listFiles()?.sortedBy { it.name }.orEmpty()

    fun snapshot(): List<String> = synchronized(ring) { ring.toList() }

    /** Waits until everything logged so far is in the session file (before a report is packed, or a crash). */
    fun flush(timeoutMs: Long = 1500) {
        runCatching { writerThread.submit { runCatching { writer?.flush() } }.get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    fun v(tag: String, msg: String) {
        if (verbose) put('V', tag, msg, null)
    }

    /** Verbose line whose text is only built when it is wanted. */
    inline fun v(tag: String, msg: () -> String) {
        if (verbose) v(tag, msg())
    }

    fun d(tag: String, msg: String) = put('D', tag, msg, null)
    fun i(tag: String, msg: String) = put('I', tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = put('W', tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = put('E', tag, msg, t)

    /**
     * Runs [block] and logs how long it took: a camera or codec call that normally returns at once and now and then
     * blocks for seconds. Slower than [warnMs] is a warning. An exception is logged with the time and thrown on.
     */
    inline fun <T> timed(tag: String, what: String, warnMs: Long = 250, block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        try {
            val r = block()
            val ms = SystemClock.elapsedRealtime() - start
            if (ms >= warnMs) w(tag, "$what took $ms ms") else d(tag, "$what: $ms ms")
            return r
        } catch (t: Throwable) {
            w(tag, "$what failed after ${SystemClock.elapsedRealtime() - start} ms: $t")
            throw t
        }
    }

    private fun put(level: Char, tag: String, msg: String, t: Throwable?) {
        val full = if (t == null) msg else msg + "\n" + stack(t)
        when (level) {
            'V' -> Log.v(tag, full)
            'D' -> Log.d(tag, full)
            'I' -> Log.i(tag, full)
            'W' -> Log.w(tag, full)
            else -> Log.e(tag, full)
        }
        val now = Date()
        val up = uptime()
        val thread = Thread.currentThread().name
        val line = synchronized(fmt) { fmt.format(now) } + " +" + up.toString().padStart(7) + " $level/$tag [$thread]: $full"
        synchronized(ring) {
            if (ring.size >= RING) ring.removeFirst()
            ring.addLast(line)
        }
        writerThread.execute {
            runCatching {
                if (written > MAX_FILE) roll()
                writer?.apply {
                    write(line)
                    write("\n")
                    // Every line reaches the disk at once: the lines just before the process dies are the ones needed.
                    flush()
                }
                written += line.length + 1
            }
        }
    }

    /** A long session continues in a second file, so that no single file grows without limit. */
    private fun roll() {
        runCatching { writer?.close() }
        part++
        written = 0
        writer = runCatching { FileWriter(File(dir, "$base-$part.log"), true) }.getOrNull()
    }

    private fun stack(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString().trimEnd()
    }
}
