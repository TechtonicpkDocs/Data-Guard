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
        return try {
            val wifi = ctx.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            val m = WifiManager::class.java.getMethod("isWifiApEnabled")
            (m.invoke(wifi) as? Boolean) ?: false
        } catch (e: Exception) {
            false
        }
    }
}
