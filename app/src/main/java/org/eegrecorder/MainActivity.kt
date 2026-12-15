package org.eegrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Status screen: sub-ID, Start/Stop, session ID (top right), live numbers, and the latest log lines. */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var sessionLabel: TextView
    private lateinit var subId: EditText
    private lateinit var banner: TextView
    private lateinit var status: TextView
    private lateinit var log: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventLog.init(this)
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        // Android 15+ draws apps under the status bar; keep our content below it.
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }

        // Header: app name on the left, session ID on the top right.
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(TextView(this).apply { text = "EEG Recorder"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sessionLabel = TextView(this).apply { textSize = 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.END }
        header.addView(sessionLabel)
        root.addView(header)

        val idRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        idRow.addView(TextView(this).apply { text = "Sub-ID: " })
        subId = EditText(this).apply {
            hint = "e.g. P012 (empty = S)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine()
            setText(RelayService.lastSubId(this@MainActivity))
        }
        idRow.addView(subId, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(idRow)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(Button(this).apply {
            text = "Start"
            setOnClickListener {
                val id = Session.cleanSubId(subId.text.toString())
                RelayService.saveSubId(this@MainActivity, subId.text.toString())
                startForegroundService(
                    Intent(this@MainActivity, RelayService::class.java).putExtra(RelayService.EXTRA_SUB_ID, id)
                )
            }
        })
        buttons.addView(Button(this).apply {
            text = "Stop"
            setOnClickListener {
                startService(Intent(this@MainActivity, RelayService::class.java).setAction(RelayService.ACTION_STOP))
            }
        })
        buttons.addView(Button(this).apply {
            text = "Battery"
            // Lets the user exempt this app and the vendor app ("eego remote") from battery optimisation.
            setOnClickListener { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        })
        root.addView(buttons)

        // Big status line: green "Relaying" / "Recording R01", grey "Stopped".
        banner = TextView(this).apply {
            textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, pad / 2, 0, pad / 2)
        }
        root.addView(banner)

        status = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 12f }
        root.addView(status)
        root.addView(TextView(this).apply {
            text = "Events"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, pad, 0, pad / 3)
        })
        log = TextView(this).apply { textSize = 13f; setLineSpacing(0f, 1.1f) }
        root.addView(ScrollView(this).apply { addView(log) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }

    private var lastVendorCheck = 0L

    private val refresh = object : Runnable {
        override fun run() {
            // The screen runs in the same process as the recording: a screen error must not crash it.
            try {
                update()
            } catch (e: Exception) {
                EventLog.log("ERROR updating the screen (recording continues): $e")
            }
            ui.postDelayed(this, 1000)
        }

        private fun update() {
            val now = Session.monotonicMs()
            if (now - lastVendorCheck > 5000) {
                lastVendorCheck = now
                Thread { RelayState.vendorReachable = canConnect("127.0.0.1", Edi.VENDOR_PORT) }.start()
            }
            val running = RelayState.running
            sessionLabel.text = if (running) RelayState.sessionId else "no session"
            subId.isEnabled = !running

            val rec = RelayState.recorder?.current
            val vendorOk = RelayState.vendorReachable
            when {
                !running -> setBanner("Stopped", GREY)
                rec != null -> {
                    val secs = rec.elapsedMs() / 1000
                    val text = "● Recording R%02d   %d:%02d:%02d".format(rec.n, secs / 3600, secs / 60 % 60, secs % 60)
                    if (RelayState.stopping) setBanner("Stopping: end impedance check (3 s) ...", AMBER)
                    else if (RelayState.desktopLost) setBanner("$text\n$DESKTOP_LOST", AMBER)
                    else setBanner(text, GREEN)
                }
                RelayState.ampUnplugged -> setBanner("Relaying\n$AMP_UNPLUGGED", AMBER)
                RelayState.desktopLost -> setBanner("Relaying\n$DESKTOP_LOST", AMBER)
                vendorOk == false -> setBanner("Relaying, but remoter not reachable", RED)
                else -> setBanner("Relaying", GREEN)
            }

            val peers = RelayState.peers.entries.joinToString(", ") { (ip, t) ->
                val n = RelayState.peerPorts[ip]?.size ?: 1
                ip + " (last request ${(now - t) / 1000} s ago" + (if (n > 1) ", connected $n times" else "") + ")"
            }.ifEmpty { "none yet" }
            val c = RelayState.collector
            status.text = buildString {
                if (rec != null) {
                    appendLine("File:       ${rec.currentFile.substringAfter(RelayState.sessionId + "_")}")
                    appendLine("Recorded:   ${rec.samples} samples, gaps ${rec.gaps}" + if (rec.uncertainStart) " (uncertain start)" else "")
                } else if (running) {
                    appendLine("Waiting for a start marker (3 s impedance)")
                }
                appendLine("Amp mode:   ${RelayState.lastMode}")
                appendLine("Remoter:    " + when (vendorOk) { true -> "reachable"; false -> "NOT reachable (is eego remote running?)"; null -> "checking..." })
                appendLine("Desktop:    $peers")
                appendLine("Data:       phone ${(c?.bytes?.get() ?: 0) / 1024} KB, desktop ${RelayState.getFrameBytes.get() / 1024} KB, queued ${c?.queuedKb() ?: 0} KB")
                appendLine("Storage:    ${freeStorage()}")
                append("Phone IP:   ${ipAddresses()}:${Edi.LISTEN_PORT}")
            }
            log.text = shortLog()
        }
    }

    private fun setBanner(text: String, color: Int) {
        banner.text = text
        banner.setTextColor(color)
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US) // phone's local time

    /** Newest first: "12:27:16  Start marker  3.02 s impedance", title in bold. */
    private fun shortLog(): CharSequence {
        val out = SpannableStringBuilder()
        val lines = EventLog.recent(300).mapNotNull { e -> ScreenLog.summarize(e.message)?.let { e.timeMs to it } }
        for ((time, line) in lines.takeLast(60).reversed()) {
            if (out.isNotEmpty()) out.append("\n")
            span(out, timeFormat.format(Date(time)) + "  ", ForegroundColorSpan(GREY))
            val color = when (line.kind) {
                ScreenLog.Kind.GOOD -> GREEN; ScreenLog.Kind.BAD -> RED; ScreenLog.Kind.NORMAL -> log.currentTextColor
            }
            span(out, line.title, StyleSpan(Typeface.BOLD), ForegroundColorSpan(color))
            if (line.detail.isNotEmpty()) out.append("  ").append(line.detail.replace("\n", "\n            "))
        }
        return out
    }

    private fun span(out: SpannableStringBuilder, text: String, vararg spans: Any) {
        val start = out.length
        out.append(text)
        for (sp in spans) out.setSpan(sp, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun freeStorage(): String = try {
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        // 70 channels x 8 bytes x 1000 Hz ~ 0.56 MB/s is the worst case we use.
        "%.1f GB free (about %.0f h at 1000 Hz)".format(free / 1e9, free / (70 * 8 * 1000.0) / 3600)
    } catch (e: Exception) {
        "?"
    }

    private fun canConnect(host: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 1000) }
        true
    } catch (e: Exception) {
        false
    }

    private fun ipAddresses(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .joinToString(", ") { it.hostAddress ?: "?" }
            .ifEmpty { "no network" }
    } catch (e: Exception) {
        "?"
    }

    companion object {
        private val GREEN = Color.rgb(0x1B, 0x7F, 0x3A)
        private val RED = Color.rgb(0xC6, 0x28, 0x28)
        private val GREY = Color.rgb(0x75, 0x75, 0x75)
        private val AMBER = Color.rgb(0xB2, 0x5E, 0x00)
        private const val DESKTOP_LOST = "Desktop lost: Stop here and on desktop, then reconnect"
        private const val AMP_UNPLUGGED = "Amplifier unplugged: Stop here and on desktop, then reconnect"
    }
}
