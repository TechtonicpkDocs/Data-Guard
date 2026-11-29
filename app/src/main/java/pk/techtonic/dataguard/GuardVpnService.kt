package pk.techtonic.dataguard

import android.content.Intent
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor

/**
 * Kill-switch VPN.
 *
 * When started it establishes a TUN interface routing ALL traffic into
 * itself — and then deliberately forwards NOTHING. The kernel queues a
 * few packets and drops the rest, so the whole device goes offline.
 * No packet parsing, no forwarding code, no servers: the VPN is only
 * ever a local "off switch". Stopping the service closes the TUN fd
 * and the internet comes back at once.
 *
 * Started only by GuardMonitorService, and only when:
 *   - the monthly quota is used up, or
 *   - the Wi-Fi hotspot is turned on.
 */
class GuardVpnService : VpnService() {

    private var tunFd: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Prefs.init(this)
        // Anti-resurrection: if the guard is off, never establish the
        // VPN — a system restart of this START_STICKY service must not
        // bring the kill-switch back after the user closed the guard.
        if (!Prefs.guardEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (tunFd == null) {
            try {
                val builder = Builder()
                builder.setSession("Data Guard")
                builder.addAddress("10.9.0.2", 32)
                builder.addRoute("0.0.0.0", 0)
                builder.addDnsServer("8.8.8.8")
                tunFd = builder.establish()
                if (tunFd == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isRunning = true
            } catch (e: Exception) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            tunFd?.close()
        } catch (e: Exception) {
        }
        tunFd = null
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
