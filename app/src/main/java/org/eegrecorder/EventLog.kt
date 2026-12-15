package org.eegrecorder

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.LinkedBlockingQueue

/**
 * Event log: every line goes to logcat, to the app's own log file, to the current session's
 * events file (if a session is open), and to a short in-memory list for the screen.
 *
 * Files are written by a background thread with the files kept open, so logging never delays
 * a request (in milestone 1, writing each line directly cost the relay several ms per request).
 * Times are UTC, like the vendor's log, so the two can be compared line by line.
 */
object EventLog {
    private val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    /** One log entry, for the screen: wall-clock time and the message without its timestamp. */
    class Entry(val timeMs: Long, val message: String)

    private val recent = ArrayDeque<Entry>()
    private val pending = LinkedBlockingQueue<String>()

    @Volatile private var mainFile: File? = null
    @Volatile private var sessionFile: File? = null

    init {
        Thread({ writeLoop() }, "eegrec-log").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun init(ctx: Context) {
        if (mainFile != null) return
        val dir = ctx.getExternalFilesDir("logs") ?: File(ctx.filesDir, "logs")
        dir.mkdirs()
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        mainFile = File(dir, "relay-$name.log")
        // If the app ever crashes, write the reason to the log files before Android ends it.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                log("CRASH in thread ${t.name}: $e\n" + e.stackTrace.take(8).joinToString("\n") { "    at $it" })
                flush(1000)
            } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    fun path(): String = mainFile?.absolutePath ?: "(not started)"

    /** From now on, also write to this session's events file. */
    fun attachSession(file: File?) {
        sessionFile = file
    }

    fun log(message: String) {
        val now = System.currentTimeMillis()
        val line = synchronized(stamp) { stamp.format(Date(now)) } + " " + message
        try {
            Log.i("EEGRecorder", line)
        } catch (e: RuntimeException) {
            // Plain JVM unit tests have no logcat.
        }
        synchronized(recent) {
            recent.addLast(Entry(now, message))
            while (recent.size > 300) recent.removeFirst()
        }
        pending.offer(line)
    }

    private val repeats = HashMap<String, LongArray>() // key -> [times not shown, last shown at]

    /**
     * For lines that can repeat many times a second (a desktop retrying, a vendor error): shows the first,
     * then at most one line per [REPEAT_WINDOW_MS] with how many were left out in between.
     */
    fun logRepeating(key: String, message: String) {
        val now = System.currentTimeMillis()
        val skipped = synchronized(repeats) {
            val r = repeats.getOrPut(key) { longArrayOf(0, 0) }
            if (now - r[1] < REPEAT_WINDOW_MS) { r[0]++; return }
            r[1] = now
            r[0].also { r[0] = 0 }
        }
        log(if (skipped > 0) "$message (repeated $skipped more times since last shown)" else message)
    }

    const val REPEAT_WINDOW_MS = 30_000L

    fun recent(n: Int): List<Entry> = synchronized(recent) { recent.toList().takeLast(n) }

    /** Waits until everything logged so far is written (used when closing a session, and by tests). */
    fun flush(timeoutMs: Long = 2000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while ((pending.isNotEmpty() || writing) && System.nanoTime() < end) Thread.sleep(5)
    }

    @Volatile private var writing = false

    private fun writeLoop() {
        var mainOut: Writer? = null; var mainOpen: File? = null
        var sessOut: Writer? = null; var sessOpen: File? = null
        val batch = ArrayList<String>()
        while (true) {
            try {
                batch.clear()
                batch.add(pending.take())
                writing = true
                pending.drainTo(batch)
                val m = mainFile
                if (m != mainOpen) { mainOut?.close(); mainOut = m?.let { FileWriter(it, true) }; mainOpen = m }
                val s = sessionFile
                if (s != sessOpen) { sessOut?.close(); sessOut = s?.let { FileWriter(it, true) }; sessOpen = s }
                for (line in batch) {
                    mainOut?.write(line); mainOut?.write("\n")
                    sessOut?.write(line); sessOut?.write("\n")
                }
                mainOut?.flush()
                sessOut?.flush()
            } catch (e: Exception) {
                try { Log.e("EEGRecorder", "could not write event log", e) } catch (_: RuntimeException) {}
                mainOut = null; mainOpen = null; sessOut = null; sessOpen = null
            } finally {
                writing = false
            }
        }
    }
}
