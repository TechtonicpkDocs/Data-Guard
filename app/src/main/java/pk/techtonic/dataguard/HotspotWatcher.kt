package pk.techtonic.dataguard

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager

/**
 * Hotspot (Wi-Fi AP) detection.
 *
 * Honest limit, stated in the UI too: no ordinary app can switch another
 * app's hotspot toggle off directly — Android reserves that for system
 * apps / device owners. What this app CAN do is detect the hotspot the
 * moment it turns on and immediately cut this phone's own internet
 * (via the kill-switch VPN), so sharing the connection becomes useless.
 *
 * Detection: (1) WIFI_AP_STATE_CHANGED broadcast (extra "wifi_state",
 * 13 = enabled), (2) WifiManager.isWifiApEnabled() via reflection,
 * (3) re-checked every minute by the monitor service.
 */
object HotspotWatcher {

    const val ACTION_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    const val EXTRA_AP_STATE = "wifi_state"

    /** android.net.wifi.WifiManager.WIFI_AP_STATE_ENABLED = 13 */
    const val AP_STATE_ENABLED = 13

    fun apStateFromIntent(intent: Intent): Int {
        return try {
            intent.getIntExtra(EXTRA_AP_STATE, -1)
        } catch (e: Exception) {
            -1
        }
    }

    fun isApOn(ctx: Context): Boolean {
        // (1) Hidden WifiManager.isWifiApEnabled() via reflection.
        try {
            val wifi = ctx.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            val m = WifiManager::class.java.getMethod("isWifiApEnabled")
            if ((m.invoke(wifi) as? Boolean) == true) return true
        } catch (e: Exception) {
        }
        // (2) Fallback — no hidden API, no permission: when the hotspot
        // is on, Android brings up a soft-AP interface on a tether
        // subnet (usually 192.168.43.x). The hidden method above is
        // missing or blocked on some phones (Vivo), so this scan is
        // the detector that keeps working there.
        return hasTetherInterface()
    }

    /** True when an interface is up on a known Android tether subnet. */
    private fun hasTetherInterface(): Boolean {
        return try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp) continue
                // A dedicated soft-AP interface is proof by itself.
                val name = ni.name ?: ""
                if (name == "ap0" || name.startsWith("softap")) return true
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address) {
                        val ip = a.hostAddress ?: continue
                        if (ip.startsWith("192.168.42.") ||
                            ip.startsWith("192.168.43.") ||
                            ip.startsWith("192.168.44.") ||
                            ip.startsWith("192.168.137.") ||
                            ip.startsWith("192.168.49.")) return true
                    }
                }
            }
            false
        } catch (e: Exception) {
            false
        }
    }
}
