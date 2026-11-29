package pk.techtonic.dataguard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat

/**
 * Foreground monitor: every 60 seconds (and on every network change)
 * it checks the quota, the hotspot state and the license, and raises or
 * lowers the kill-switch VPN accordingly.
 *
 * States: GUARD_OFF / OK / BLOCKED_QUOTA / BLOCKED_HOTSPOT / NO_LICENSE.
 */
class GuardMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var apReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val checkRunnable = object : Runnable {
        override fun run() {
            evaluate()
            handler.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    /** Last time the hotspot-off was fired (ms). Re-fired every 20s while
     * the hotspot stays on — one shot is not enough: on some phones the
     * settings screen opens slowly or the switch is not found the first
     * time, and the old once-per-episode flag then never retried. */
    private var lastHotspotOffFireMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        createChannel()
        startForegroundCompat(buildNotification(currentStateText()))
        registerApReceiver()
        registerNetworkCallback()
        handler.post(checkRunnable)
        evaluate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        evaluate()
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(checkRunnable)
        // The VPN must never outlive the monitor: if the guard stops,
        // the kill-switch goes with it, so the VPN can never stay on
        // after the app/guard is closed.
        stopVpn()
        try {
            apReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
        }
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun evaluate() {
        ensureCurrentCycle(this)
        if (!Prefs.guardEnabled) {
            stopVpn()
            updateNotification(getString(R.string.state_guard_off))
            lastState = STATE_GUARD_OFF
            return
        }
        val now = System.currentTimeMillis()
        // Daily mode (default): the phone owner's own daily limit, renewed
        // at midnight. Monthly mode: the whole 30-day cycle quota.
        val used = if (Prefs.dailyMode) DataUsageHelper.usedBytesToday(this)
            else DataUsageHelper.usedBytes(this, Prefs.cycleStartMs, now)
        val limitGb = if (Prefs.dailyMode) Prefs.dailyLimitGb else Prefs.quotaGb
        val quotaBytes = (limitGb * 1024.0 * 1024.0 * 1024.0).toLong()
        val hotspot = HotspotWatcher.isApOn(this)
        if (!hotspot) lastHotspotOffFireMs = 0L
        when {
            hotspot -> {
                // No VPN for the hotspot anymore: a VPN only blocks THIS
                // phone's own internet, while hotspot clients bypass it
                // entirely (their traffic never enters the VPN). So the
                // hotspot itself is switched off instead, and the
                // owner's internet keeps working until the data limit.
                stopVpn()
                if (HotspotGuardService.isEnabled(this)) {
                    triggerHotspotOff()
                    updateNotification(getString(R.string.state_blocked_hotspot))
                    lastState = STATE_BLOCKED_HOTSPOT
                } else {
                    updateNotification(getString(R.string.state_hotspot_noaccess))
                    lastState = STATE_HOTSPOT_NOACCESS
                }
            }
            used >= 0 && used >= quotaBytes -> {
                startVpn()
                updateNotification(getString(R.string.state_blocked_quota))
                lastState = STATE_BLOCKED_QUOTA
            }
            else -> {
                stopVpn()
                updateNotification(getString(R.string.state_ok))
                lastState = STATE_OK
                maybeWarn(used, quotaBytes)
            }
        }
    }

    /** One warning per day/cycle at 80% and at 95% of the active limit. */
    private fun maybeWarn(used: Long, quotaBytes: Long) {
        if (used < 0 || quotaBytes <= 0) return
        val pct = used.toDouble() / quotaBytes.toDouble()
        val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val key = if (Prefs.dailyMode) "D:" + df.format(java.util.Date(System.currentTimeMillis()))
            else "M:" + Prefs.cycleStartMs
        val remainingText = formatBytesShort(quotaBytes - used)
        if (pct >= 0.95 && Prefs.warn95Key != key) {
            Prefs.warn95Key = key
            warn("حد کا 95% ختم ہو گیا — صرف $remainingText باقی ہے")
        } else if (pct >= 0.80 && Prefs.warn80Key != key) {
            Prefs.warn80Key = key
            warn("حد کا 80% ختم ہو گیا — $remainingText باقی ہے")
        }
    }

    private fun warn(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
            nm.notify(WARN_NOTIF_ID, n)
        } catch (e: Exception) {
        }
    }

    private fun startVpn() {
        if (GuardVpnService.isRunning) return
        try {
            startService(Intent(this, GuardVpnService::class.java))
        } catch (e: Exception) {
        }
    }

    /**
     * Switch the hotspot itself off. Re-fired every 20s while the hotspot
     * stays on: arm the accessibility guard, then open the tethering
     * settings so the guard can tap the hotspot switch off.
     */
    private fun triggerHotspotOff() {
        val now = System.currentTimeMillis()
        if (now - lastHotspotOffFireMs < 20_000L) return
        lastHotspotOffFireMs = now
        HotspotGuardService.requestOff()
        try {
            // NOTE: Settings.ACTION_TETHER_SETTINGS does not exist in the
            // public SDK (hidden constant) — use the raw action string.
            val i = Intent("android.settings.TETHER_SETTINGS")
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) {
            try {
                val i = Intent(Settings.ACTION_WIRELESS_SETTINGS)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } catch (e2: Exception) {
            }
        }
    }

    private fun stopVpn() {
        if (!GuardVpnService.isRunning) return
        try {
            stopService(Intent(this, GuardVpnService::class.java))
        } catch (e: Exception) {
        }
    }

    private fun registerApReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                if (HotspotWatcher.apStateFromIntent(intent) == HotspotWatcher.AP_STATE_ENABLED) {
                    evaluate()
                } else {
                    evaluate()
                }
            }
        }
        apReceiver = r
        try {
            registerReceiver(r, IntentFilter(HotspotWatcher.ACTION_AP_STATE_CHANGED))
        } catch (e: Exception) {
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = evaluate()
                override fun onLost(network: Network) = evaluate()
            }
            networkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun startForegroundCompat(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (e: Exception) {
        }
    }

    private fun currentStateText(): String = getString(R.string.notif_guard_on)

    companion object {
        const val CHANNEL_ID = "dataguard"
        const val NOTIF_ID = 1001
        const val WARN_NOTIF_ID = 1002
        const val CHECK_INTERVAL_MS = 60_000L

        const val STATE_GUARD_OFF = 0
        const val STATE_OK = 1
        const val STATE_BLOCKED_QUOTA = 2
        const val STATE_BLOCKED_HOTSPOT = 3
        const val STATE_NO_LICENSE = 4
        const val STATE_HOTSPOT_NOACCESS = 5

        @Volatile
        var lastState: Int = STATE_GUARD_OFF
    }
}
