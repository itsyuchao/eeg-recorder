package org.eegrecorder

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * One session = from "Start" to "Stop" on the phone. Folder `<root>/<session ID>/` with:
 *   <session ID>_R01_imp-start.pb, <session ID>_R01_eeg_001.pb, …, <session ID>_R01_imp-end.pb, R02…,
 *   <session ID>_session.json, <session ID>_events.log
 *
 * .pb files hold raw AmplifierFrame messages exactly as the vendor app sent them, length-delimited
 * (same format as protobuf's writeDelimitedTo). All file work happens on one writer thread.
 */
class Session(
    root: File,
    val subId: String,
    private val meta: JSONObject,
    private val chunkMs: Long = 5 * 60_000L,
    private val onFileClosed: (File) -> Unit = {},
    private val clock: () -> Long = ::monotonicMs,
    val startedAt: Long = System.currentTimeMillis(),
) {
    val id: String = "${subId}_" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startedAt))
    val dir = File(root, id)

    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(10_000),
        { r -> Thread(r, "eegrec-writer") },
        RejectedExecutionHandler { r, _ ->
            EventLog.log("WARNING: writer queue full, writing on the calling thread (no data dropped)")
            r.run()
        },
    )

    private val recordings = JSONArray() // only touched on the writer thread
    private var stoppedAt: Long? = null
    var recordingCount = 0
        private set

    /** Creates the folder; throws if it can't be written (the caller then falls back to another folder). */
    fun open() {
        dir.mkdirs()
        val probe = File(dir, ".write-test")
        try {
            probe.writeText("ok"); probe.delete()
        } catch (e: Exception) {
            throw IOException("cannot write to ${dir.absolutePath}: $e")
        }
        EventLog.attachSession(File(dir, "${id}_events.log"))
        EventLog.log("session $id opened in ${dir.absolutePath}")
        writeJson()
    }

    fun close() {
        stoppedAt = System.currentTimeMillis()
        writeJson()
        EventLog.log("session $id closed")
        EventLog.flush()
        writer.shutdown()
        writer.awaitTermination(10, TimeUnit.SECONDS)
        EventLog.attachSession(null)
        onFileClosed(File(dir, "${id}_events.log"))
        onFileClosed(File(dir, "${id}_session.json"))
    }

    fun startRecording(settings: Edi.ModeInfo, markerMs: Long, markerKind: String): Recording {
        recordingCount++
        return Recording(recordingCount, settings, markerMs, markerKind)
    }

    private fun post(task: () -> Unit) {
        writer.execute {
            try {
                task()
            } catch (e: Exception) {
                EventLog.log("ERROR while writing files: $e")
            }
        }
    }

    private fun writeJson() = post {
        val o = JSONObject(meta.toString())
        o.put("sessionId", id)
        o.put("subId", subId)
        o.put("start", iso(startedAt))
        o.put("stop", stoppedAt?.let { iso(it) } ?: JSONObject.NULL)
        o.put("fileFormat", "length-delimited raw EdigRPC.gen.AmplifierFrame messages (protobuf writeDelimitedTo)")
        o.put("recordings", recordings)
        val tmp = File(dir, "${id}_session.json.tmp")
        tmp.writeText(o.toString(2))
        if (!tmp.renameTo(File(dir, "${id}_session.json"))) EventLog.log("WARNING: could not update session.json")
    }

    /** One recording: from a start marker to an end marker (or another reason to stop). */
    inner class Recording(val n: Int, val settings: Edi.ModeInfo, startMarkerMs: Long, startMarkerKind: String) {
        val prefix = "%s_R%02d".format(id, n)
        val startedAt = System.currentTimeMillis()
        val uncertainStart = startMarkerKind != "marker"
        private val startedMono = clock()

        // Updated on the caller's thread (the recorder holds its lock), read by the screen.
        @Volatile var frames = 0L
            private set
        @Volatile var samples = 0L
            private set
        @Volatile var gaps = 0L
            private set
        @Volatile var gapSamples = 0L
            private set
        @Volatile var currentFile = ""
            private set
        private var chunk = 0
        private var chunkStartedMono = 0L
        private var expectedNextNanos: Long? = null
        private var warnedNoTimestamps = false

        private val json = JSONObject()
        private val files = JSONArray()
        private var sink: FileSink? = null // writer thread only

        init {
            json.put("n", n)
            json.put("start", iso(startedAt))
            json.put("startMarker", marker(startMarkerMs, startMarkerKind))
            json.put("uncertain", startMarkerKind != "marker")
            json.put("settings", JSONObject().apply {
                put("rate", settings.rate); put("channels", settings.channels)
                put("bufferSize", settings.bufferSize); put("dataReadyPercent", settings.dataReadyPercent)
                put("activeChannels", JSONArray(settings.activeChannels))
            })
            json.put("files", files)
            val snapshot = JSONObject(json.toString())
            post { recordings.put(snapshot) }
            writeJson()
            EventLog.log("R%02d".format(n) + ": recording started (start $startMarkerKind, impedance $startMarkerMs ms), $settings")
        }

        fun elapsedMs() = clock() - startedMono

        fun writeMarker(kind: String, markerFrames: List<ByteArray>) {
            val f = File(dir, "${prefix}_$kind.pb")
            post {
                val s = FileSink(f)
                markerFrames.forEach { s.write(it) }
                fileDone(f, s.close())
            }
            EventLog.log("R%02d: %s, %d impedance frames -> %s".format(n, kind, markerFrames.size, f.name))
        }

        fun writeEeg(frame: ByteArray, info: Edi.FrameInfo) {
            val now = clock()
            if (chunk == 0 || now - chunkStartedMono >= chunkMs) rotate(now)
            checkGap(info)
            frames++
            samples += info.rows
            post { sink?.write(frame) }
        }

        private fun rotate(now: Long) {
            chunk++
            chunkStartedMono = now
            val f = File(dir, "%s_eeg_%03d.pb".format(prefix, chunk))
            currentFile = f.name
            post {
                sink?.let { old -> fileDone(old.file, old.close()) }
                sink = FileSink(f)
            }
            EventLog.log("R%02d: EEG file %s".format(n, f.name))
            val freeMb = dir.usableSpace / 1_000_000
            if (freeMb < 2_000) EventLog.log("WARNING: storage low, $freeMb MB free")
        }

        private fun checkGap(info: Edi.FrameInfo) {
            val start = info.startNanos
            if (start == null || settings.rate <= 0) {
                if (!warnedNoTimestamps) {
                    warnedNoTimestamps = true
                    EventLog.log("R%02d: frames carry no amplifier timestamp; gap check off".format(n))
                }
                return
            }
            val period = 1e9 / settings.rate
            expectedNextNanos?.let { expected ->
                val diff = start - expected
                if (abs(diff) > 1.5 * period) {
                    val missing = (diff / period).roundToLong()
                    gaps++
                    if (missing > 0) gapSamples += missing
                    EventLog.log(
                        "R%02d: POSSIBLE GAP of %.1f ms (%d samples) after sample %d".format(n, diff / 1e6, missing, samples)
                    )
                }
            }
            expectedNextNanos = start + (info.rows * period).toLong()
        }

        /** Ends the recording. Marker arguments are null when it ended without an end marker. */
        fun close(reason: String, endMarkerMs: Long?, endMarkerKind: String?) {
            val endedAt = System.currentTimeMillis()
            val summary = JSONObject().apply {
                put("end", iso(endedAt))
                put("endReason", reason)
                put("endMarker", if (endMarkerMs != null && endMarkerKind != null) marker(endMarkerMs, endMarkerKind) else JSONObject.NULL)
                put("endedWithoutEndMarker", endMarkerKind == null)
                put("frames", frames); put("samples", samples)
                put("durationSeconds", if (settings.rate > 0) samples / settings.rate else JSONObject.NULL)
                put("possibleGaps", gaps); put("possibleGapSamples", gapSamples)
            }
            val uncertainEnd = endMarkerKind != null && endMarkerKind != "marker"
            post {
                sink?.let { old -> fileDone(old.file, old.close()) }
                sink = null
                val entry = (0 until recordings.length()).map { recordings.getJSONObject(it) }.first { it.getInt("n") == n }
                summary.keys().forEach { k -> entry.put(k, summary.get(k)) }
                if (uncertainEnd) entry.put("uncertain", true)
            }
            writeJson()
            EventLog.log(
                "R%02d: recording ended (%s): %d samples%s, %d frames, possible gaps %d".format(
                    n, reason, samples,
                    if (settings.rate > 0) " = %.1f s".format(samples / settings.rate) else "", frames, gaps,
                )
            )
        }

        /** Writer thread. */
        private fun fileDone(file: File, stats: FileSink.Stats) {
            val entry = (0 until recordings.length()).map { recordings.getJSONObject(it) }.firstOrNull { it.getInt("n") == n }
            entry?.getJSONArray("files")?.put(JSONObject().apply {
                put("name", file.name); put("frames", stats.records); put("bytes", stats.bytes)
            })
            onFileClosed(file)
        }

        private fun marker(ms: Long, kind: String) = JSONObject().apply { put("impedanceMs", ms); put("kind", kind) }
    }

    companion object {
        fun monotonicMs(): Long = System.nanoTime() / 1_000_000

        private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        fun iso(ms: Long): String = synchronized(isoFormat) { isoFormat.format(Date(ms)) }

        /** Allowed sub-ID characters: letters, digits, '-'. Empty -> "S". */
        fun cleanSubId(raw: String): String =
            raw.filter { it.isLetterOrDigit() || it == '-' }.take(32).ifEmpty { "S" }

        /** After a crash: rename leftover `.part` files so nothing is lost (the last message may be cut off). */
        fun sealLeftovers(root: File) {
            root.listFiles()?.filter { it.isDirectory }?.forEach { d ->
                d.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { part ->
                    var target = File(part.path.removeSuffix(".part"))
                    if (target.exists()) target = File(target.path + ".recovered")
                    val ok = part.renameTo(target)
                    EventLog.log("found leftover ${part.name} from an earlier crash: " + if (ok) "saved as ${target.name}" else "COULD NOT RENAME")
                }
            }
        }
    }
}

/**
 * One output file. Written as `<name>.part`, flushed and synced to storage at least every 5 s,
 * and renamed to its final name when closed. Writer thread only.
 */
class FileSink(val file: File) {
    data class Stats(val records: Long, val bytes: Long)

    private val part = File(file.path + ".part")
    private val fos = FileOutputStream(part)
    private val out = BufferedOutputStream(fos, 1 shl 16)
    private var lastSync = System.nanoTime()
    private var records = 0L
    private var bytes = 0L

    fun write(message: ByteArray) {
        Pb.writeDelimited(out, message)
        records++
        bytes += message.size
        if (System.nanoTime() - lastSync > 5_000_000_000L) sync()
    }

    private fun sync() {
        out.flush()
        fos.fd.sync()
        lastSync = System.nanoTime()
    }

    fun close(): Stats {
        sync()
        out.close()
        if (!part.renameTo(file)) EventLog.log("WARNING: could not rename ${part.name} to ${file.name}")
        return Stats(records, bytes)
    }
}
