package org.eegrecorder

/**
 * Turns full log lines into short lines for the screen: a bold title and a few words of detail.
 * Routine lines (each request, serial rewrites, 10-second data counts) are hidden on screen;
 * the log files still contain everything.
 */
object ScreenLog {
    enum class Kind { NORMAL, GOOD, BAD }

    class Line(val title: String, val detail: String, val kind: Kind = Kind.NORMAL)

    private val modeLine = Regex("""^mode (\w+) -> (\w+) \(.*?rate=([\d.]+)Hz channels=(\d+).*?\)( \[recording (R\d+)])?""")
    private val impLasted = Regex("""^impedance lasted (\d+) ms: (.*)""")
    private val recStarted = Regex("""^(R\d+): recording started \(start (.+?), impedance""")
    private val recEnded = Regex("""^(R\d+): recording ended \((.+?)\): (\d+) samples(?: = ([\d.]+) s)?, \d+ frames, possible gaps (\d+)""")
    private val eegFile = Regex("""^(R\d+): EEG file .*_(R\d+_eeg_\d+\.pb)""")
    private val gap = Regex("""^(R\d+): POSSIBLE GAP of ([-\d.]+) ms \((-?\d+) samples\)""")
    private val callError = Regex("""^\S+ <- (\S+) ERROR (\w+) "(.*)" after""")
    private val vendorError = Regex("""^collector: vendor GetFrame ERROR (\w+) "(.*)"""")
    private val createDevice = Regex("""^/?([\d.]+):\d+ -> Controller_CreateDevice""")

    /** Null = not shown on screen. */
    fun summarize(msg: String): Line? {
        modeLine.find(msg)?.let { m ->
            val (_, to, rate, ch) = m.destructured
            val detail = if (to == "Eeg" || to == "Impedance") "${rate.toDouble().toInt()} Hz, $ch channels" else ""
            val rec = m.groupValues[6].let { if (it.isNotEmpty()) "  (recording $it)" else "" }
            return Line("Mode: ${modeName(to)}", detail + rec)
        }
        impLasted.find(msg)?.let { m ->
            val secs = "%.2f s impedance".format(m.groupValues[1].toLong() / 1000.0)
            val what = m.groupValues[2]
            return when {
                what.startsWith("START") -> Line("Start marker", secs + if (what.contains("uncertain")) " (uncertain)" else "", Kind.GOOD)
                what.startsWith("END") -> Line("End marker", secs + if (what.contains("uncertain")) " (uncertain)" else "", Kind.GOOD)
                what.contains("not Eeg") -> Line("Marker ignored", "$secs, but not followed by EEG")
                else -> Line("Impedance check", "%.1f s, not a marker".format(m.groupValues[1].toLong() / 1000.0))
            }
        }
        recStarted.find(msg)?.let { m ->
            val uncertain = m.groupValues[2] != "marker"
            return Line("Recording ${m.groupValues[1]}", if (uncertain) "started (uncertain marker)" else "started", Kind.GOOD)
        }
        recEnded.find(msg)?.let { m ->
            val (r, reason, samples, secs, gaps) = m.destructured
            val length = if (secs.isNotEmpty()) "$secs s" else "$samples samples"
            val gapText = if (gaps == "0") "no gaps" else "$gaps possible gaps"
            val ok = reason == "end marker" || reason == "end uncertain marker" || reason == Recorder.PHONE_END
            val why = if (reason == Recorder.PHONE_END) "\n$reason" else if (ok) "" else "\n" + reason.removePrefix("ended without end marker: ").let { "no end marker: $it" }
            return Line("$r saved", "$length, $gapText$why", if (ok && gaps == "0") Kind.GOOD else Kind.BAD)
        }
        eegFile.find(msg)?.let { return Line("New file", it.groupValues[2]) }
        gap.find(msg)?.let { m -> return Line("Possible gap", "${m.groupValues[1]}: ${m.groupValues[3]} samples (${m.groupValues[2]} ms)", Kind.BAD) }
        vendorError.find(msg)?.let { m ->
            if (m.groupValues[2].contains("shutdownNow")) return null // the recorder stopping itself
            return Line("Remoter error", m.groupValues[2].ifEmpty { m.groupValues[1] }, Kind.BAD)
        }
        callError.find(msg)?.let { m ->
            // When the phone stops, the desktop's open connections end with this; it's expected.
            if (m.groupValues[3].contains("shutdownNow")) return null
            if (m.groupValues[1] == "Amplifier_GetFrame") return null // already shown as "Remoter error"
            // The desktop's NotifyEvent ends this way when the amplifier is released or the phone stops: expected.
            if (m.groupValues[1] == "Amplifier_NotifyEvent" && m.groupValues[2] == "CANCELLED") return null
            if (m.groupValues[3].startsWith("Amplifier in use")) return null // shown as "Desktop can't reconnect"
            return Line("Error", "${m.groupValues[1].substringAfter('_')}: ${m.groupValues[3].ifEmpty { m.groupValues[2] }}", Kind.BAD)
        }
        createDevice.find(msg)?.let { return Line("Desktop connected", it.groupValues[1], Kind.GOOD) }

        return when {
            msg.startsWith("session ") && msg.contains(" opened in ") -> Line("Session", msg.substringAfter("session ").substringBefore(" "))
            msg.startsWith("session ") && msg.endsWith(" closed") -> Line("Session closed", "")
            msg.startsWith("relay started") -> Line("Relaying", "port ${Edi.LISTEN_PORT}", Kind.GOOD)
            msg.startsWith("relay stopped") -> Line("Stopped", "")
            msg.startsWith("relay FAILED") -> Line("Could not start", msg.substringAfter(": "), Kind.BAD)
            msg.startsWith("mDNS announced") -> Line("Visible to desktop", "")
            msg.startsWith("desktop has not asked") -> Line("Desktop away", "phone keeps saving", Kind.BAD)
            // Desktop lost / reconnect attempts: shown in the banner only (with what to do).
            msg.startsWith("desktop tried to reconnect") || msg.startsWith("desktop connection lost") -> null
            msg.startsWith("amplifier unplugged") -> null // banner
            msg.startsWith("stop: end impedance check by the phone") -> Line("End impedance check", "3 s, saved with the recording")
            msg.contains("end impedance check by the phone:") -> null // the "saved" line follows
            msg.startsWith("desktop is asking for data again") -> Line("Desktop back", "", Kind.GOOD)
            msg.startsWith("found leftover") -> Line("Recovered file", msg.substringAfter("found leftover ").substringBefore(" "), Kind.BAD)
            msg.startsWith("CRASH") -> Line("App crashed", msg.lineSequence().first().substringAfter(": "), Kind.BAD)
            msg.startsWith("WARNING") -> Line("Warning", msg.removePrefix("WARNING: "), Kind.BAD)
            msg.startsWith("ERROR") || msg.contains("unexpected error") -> Line("Error", msg.removePrefix("ERROR "), Kind.BAD)
            msg.startsWith("UNKNOWN RPC") -> Line("Warning", msg, Kind.BAD)
            else -> null
        }
    }

    private fun modeName(m: String) = when (m) {
        "Eeg" -> "EEG"
        else -> m
    }
}
