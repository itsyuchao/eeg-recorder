package org.eegrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Foreground service: runs the relay, the collector and the session (saving) with the screen off.
 * Holds a partial wake lock (CPU stays on), a Wi-Fi lock (Wi-Fi doesn't doze) and a multicast lock
 * (the phone stays discoverable).
 */
class RelayService : Service() {
    private var relay: RelayServer? = null
    private var mdns: Mdns? = null
    private var session: Session? = null
    private var recorder: Recorder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (RelayState.stopping) return START_NOT_STICKY
            RelayState.stopping = true
            // The end impedance check takes about 5 s: not on the main thread (the screen stays responsive).
            Thread({
                try { relay?.endImpedanceCheck() } catch (e: Exception) { EventLog.log("stop: end impedance check failed: $e") }
                android.os.Handler(mainLooper).post { stopSelf() }
            }, "eegrec-stop").start()
            return START_NOT_STICKY
        }
        if (relay != null) return START_STICKY

        EventLog.init(this)
        startInForeground()
        try {
            val guid = guid(this)
            RelayState.reset()
            RelayState.guid = guid

            val subId = Session.cleanSubId(intent?.getStringExtra(EXTRA_SUB_ID) ?: lastSubId(this))
            val s = openSession(subId, guid)
            session = s
            val rec = Recorder(s)
            recorder = rec
            RelayState.sessionId = s.id
            RelayState.sessionDir = s.dir.absolutePath
            RelayState.recorder = rec

            relay = RelayServer(Edi.LISTEN_PORT, "127.0.0.1", Edi.VENDOR_PORT, guid, rec).start()
            RelayState.collector = relay?.collector
            mdns = Mdns(this).also { it.register(guid, Edi.LISTEN_PORT) }

            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "eegrec:relay")
                .apply { setReferenceCounted(false); acquire() }
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "eegrec:relay")
                .apply { setReferenceCounted(false); acquire() }
            // Keeps the phone hearing multicast/broadcast (mDNS discovery queries, address lookups) for the whole
            // session. Android's NsdService holds such a lock only while the recorder is on screen; without any lock
            // the phone stays on Wi-Fi but cannot be discovered (2026-12-08: it worked only while Wireless debugging,
            // which holds its own lock, was on).
            multicastLock = applicationContext.getSystemService(WifiManager::class.java)
                .createMulticastLock("eegrec:mdns")
                .apply { setReferenceCounted(false); acquire() }

            RelayState.running = true
            EventLog.log(
                "relay started: session ${s.id}, listening on port ${Edi.LISTEN_PORT}, forwarding to " +
                    "127.0.0.1:${Edi.VENDOR_PORT}, id $guid, app ${BuildInfo.version(this)}"
            )
            EventLog.log("app log file: ${EventLog.path()}")
        } catch (e: Exception) {
            EventLog.log("relay FAILED to start: $e")
            stopSelf()
        }
        return START_STICKY
    }

    /** Documents/eeg-recorder/<session ID>/; if that can't be written, the app's own folder (logged loudly). */
    private fun openSession(subId: String, guid: String): Session {
        val meta = JSONObject().apply {
            put("app", "EEG Recorder ${BuildInfo.version(this@RelayService)}")
            put("relayId", guid)
            put("phone", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            put("vendorApp", "127.0.0.1:${Edi.VENDOR_PORT}")
            put("relayPort", Edi.LISTEN_PORT)
            put("markerRule", "start/end = impedance 2.5-3.5 s; 3.5-4 s = uncertain marker")
        }
        val scan: (File) -> Unit = { f ->
            MediaScannerConnection.scanFile(applicationContext, arrayOf(f.absolutePath), null, null)
        }
        val documents = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "eeg-recorder"
        )
        return try {
            Session(documents, subId, meta, onFileClosed = scan).also {
                it.open()
                Session.sealLeftovers(documents) // after open, so the recovery is logged in the new session too
            }
        } catch (e: Exception) {
            val fallback = File(getExternalFilesDir(null), "eeg-recorder")
            EventLog.log("WARNING: cannot write to Documents ($e); saving to ${fallback.absolutePath} instead")
            Session(fallback, subId, meta, onFileClosed = scan).also {
                it.open()
                Session.sealLeftovers(fallback)
            }
        }
    }

    override fun onDestroy() {
        mdns?.unregister()
        relay?.stop()
        recorder?.stop("session stopped on the phone")
        session?.close()
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        multicastLock?.let { if (it.isHeld) it.release() }
        relay = null; mdns = null; session = null; recorder = null; wakeLock = null; wifiLock = null; multicastLock = null
        RelayState.running = false
        RelayState.recorder = null
        RelayState.collector = null
        EventLog.log("relay stopped")
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Relay", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("EEG Recorder")
            .setContentText("Relay running on port ${Edi.LISTEN_PORT}")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val ACTION_STOP = "org.eegrecorder.STOP"
        const val EXTRA_SUB_ID = "subId"
        private const val CHANNEL = "relay"
        private const val NOTIFICATION_ID = 1

        private fun prefs(context: Context) = context.getSharedPreferences("relay", Context.MODE_PRIVATE)

        /** Our own ID, created once and kept, used as mDNS name and GetState answer. */
        fun guid(context: Context): String =
            prefs(context).getString("guid", null) ?: UUID.randomUUID().toString().also {
                prefs(context).edit().putString("guid", it).apply()
            }

        fun lastSubId(context: Context): String = prefs(context).getString("subId", "") ?: ""

        fun saveSubId(context: Context, subId: String) = prefs(context).edit().putString("subId", subId).apply()
    }
}

object BuildInfo {
    fun version(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
}
