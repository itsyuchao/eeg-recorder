package org.eegrecorder

/**
 * Decides what the phone saves, from the mode changes the desktop sends and the frames the collector receives.
 *
 * The desktop's "Record" is invisible to the phone, but it always shows up as a short impedance check:
 *   EEG -> Impedance (~3 s) -> EEG   at the start and again at the end of a recording.
 * The phone saves only from a start marker to the end marker (user decision 2026-12-07):
 *   - impedance 2.5–3.5 s           -> marker
 *   - impedance 3.5–4 s             -> marker, flagged "uncertain marker" (never miss a recording)
 *   - shorter than 2.5 s / over 4 s -> not a marker (e.g. a normal impedance check)
 * Impedance frames are kept in memory until we know whether they were a marker.
 */
class Recorder(
    private val session: Session,
    private val cfg: Config = Config(),
    private val clock: () -> Long = Session::monotonicMs,
) {
    data class Config(
        val minMs: Long = 2_500,
        val maxMs: Long = 3_500,
        val uncertainMaxMs: Long = 4_000, // was 8 s; 4 s since 2026-12-08 (Wi-Fi delay is small, avoid false starts)
        val maxImpedanceBufferBytes: Long = 256L shl 20,
    )

    private var mode = "Idle"
    private var impStart: Long? = null
    private val impFrames = ArrayList<ByteArray>()
    private var impBytes = 0L
    private var impGaveUp = false
    private var phoneCheck = false // the phone's own end check: no marker time limit

    @Volatile var current: Session.Recording? = null
        private set

    val sessionId get() = session.id

    /** Called with every SetMode the desktop sends, *before* it is forwarded to the vendor app. */
    @Synchronized
    fun onSetMode(info: Edi.ModeInfo) {
        val now = clock()
        EventLog.log("mode $mode -> ${info.mode} ($info)" + (current?.let { " [recording R%02d]".format(it.n) } ?: ""))

        val started = impStart
        if (started != null && info.mode != "Impedance") {
            impStart = null
            val duration = now - started
            val frames = ArrayList(impFrames)
            impFrames.clear(); impBytes = 0
            val kind = classify(duration)
            val rec = current
            when {
                kind == null -> EventLog.log(
                    "impedance lasted $duration ms: not a marker (" +
                        (if (duration < cfg.minMs) "shorter than ${cfg.minMs} ms" else "longer than ${cfg.uncertainMaxMs} ms, a normal impedance check") +
                        ")" + (rec?.let { "; recording R%02d continues, these impedance frames are not saved".format(it.n) } ?: "")
                )
                rec == null && info.mode == "Eeg" -> {
                    EventLog.log("impedance lasted $duration ms: START $kind")
                    val r = session.startRecording(info, duration, kind)
                    r.writeMarker("imp-start", frames)
                    current = r
                }
                rec == null -> EventLog.log("impedance lasted $duration ms ($kind), but the next mode is ${info.mode}, not Eeg: no recording started")
                else -> {
                    EventLog.log("impedance lasted $duration ms: END $kind")
                    rec.writeMarker("imp-end", frames)
                    end("end $kind", duration, kind)
                }
            }
        }

        if (info.mode == "Impedance") {
            impStart = now; impFrames.clear(); impBytes = 0; impGaveUp = false
        }

        val rec = current
        if (rec != null && info.mode != "Impedance") {
            if (info.mode != "Eeg") {
                end("ended without end marker: mode changed to ${info.mode}", null, null)
            } else if (info.rate != rec.settings.rate || info.channels != rec.settings.channels) {
                end("ended without end marker: settings changed (${info.rate} Hz, ${info.channels} channels)", null, null)
            }
        }
        mode = info.mode
    }

    /** Called for every frame the collector receives from the vendor app. */
    @Synchronized
    fun onFrame(frame: ByteArray, info: Edi.FrameInfo) {
        when (info.type) {
            Edi.FRAME_IMPEDANCE -> {
                val s = impStart ?: return
                if (impGaveUp) return
                if ((!phoneCheck && clock() - s > cfg.uncertainMaxMs) || impBytes + frame.size > cfg.maxImpedanceBufferBytes) {
                    impGaveUp = true
                    impFrames.clear(); impBytes = 0
                    EventLog.log("impedance is longer than ${cfg.uncertainMaxMs} ms: not a marker, its frames are not kept")
                    return
                }
                impFrames.add(frame); impBytes += frame.size
            }
            Edi.FRAME_EEG -> current?.writeEeg(frame, info)
            else -> {} // other frame types are not saved
        }
    }

    /** Stop on the phone: impedance frames from now on are kept for the end check. */
    @Synchronized
    fun beginPhoneImpedance() {
        impStart = clock(); impFrames.clear(); impBytes = 0; impGaveUp = false
        phoneCheck = true
        mode = "Impedance"
    }

    /** Stop on the phone: saves the end check's impedance frames as imp-end and closes the recording. */
    @Synchronized
    fun endWithPhoneImpedance() {
        val rec = current ?: return
        val started = impStart ?: return
        val duration = clock() - started
        val frames = ArrayList(impFrames)
        impStart = null; impFrames.clear(); impBytes = 0; phoneCheck = false
        EventLog.log(
            "R%02d: end impedance check by the phone: %d impedance frames in %d ms -> imp-end".format(rec.n, frames.size, duration) +
                if (frames.isEmpty()) " (WARNING: no impedance frames arrived)" else ""
        )
        rec.writeMarker("imp-end", frames)
        end(PHONE_END, duration, "phone check")
    }

    /** The amplifier went away, or the phone stopped the session: close any open recording. */
    @Synchronized
    fun stop(reason: String) {
        if (current != null) end("ended without end marker: $reason", null, null)
        impStart = null; impFrames.clear(); impBytes = 0
    }

    private fun end(reason: String, markerMs: Long?, markerKind: String?) {
        current?.close(reason, markerMs, markerKind)
        current = null
    }

    companion object {
        const val PHONE_END = "stopped on the phone, end impedance saved"
    }

    private fun classify(ms: Long): String? = when {
        ms < cfg.minMs -> null
        ms <= cfg.maxMs -> "marker"
        ms <= cfg.uncertainMaxMs -> "uncertain marker"
        else -> null
    }
}
