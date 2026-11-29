package pk.techtonic.dataguard

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Hotspot guard (AccessibilityService).
 *
 * Why this exists: a VPN only blocks THIS phone's own internet. A client
 * connected to the hotspot never passes through the host's VPN — its
 * traffic goes straight from the hotspot to mobile data — so the old
 * "block the host when the hotspot is on" design punished the owner and
 * let the clients keep using the data. The only thing a normal app can
 * do about the sharing itself is switch the hotspot OFF.
 *
 * Flow: GuardMonitorService detects the hotspot on -> sets pendingOff
 * and opens the tethering settings -> this service finds the hotspot
 * switch on that screen and taps it off. The owner's own internet is
 * never touched and keeps working until the data limit is reached.
 *
 * Android only lets the USER enable an accessibility service
 * (Settings -> Accessibility -> Data Guard). Until it is enabled the
 * monitor only warns and cannot switch the hotspot off.
 */
class HotspotGuardService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val clearRunnable = Runnable { pendingOff = false }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!pendingOff || event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != SETTINGS_PACKAGE) return
        val root = rootInActiveWindow ?: return
        if (trySwitchHotspotOff(root)) {
            pendingOff = false
            handler.removeCallbacks(clearRunnable)
            Toast.makeText(applicationContext, "ہاٹ اسپاٹ بند کر دیا گیا", Toast.LENGTH_LONG).show()
        }
    }

    override fun onInterrupt() {}

    /** Find the hotspot switch on the tethering screen and tap it off. */
    private fun trySwitchHotspotOff(root: AccessibilityNodeInfo): Boolean {
        val labels = arrayOf("hotspot", "ہاٹ اسپاٹ")
        for (label in labels) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText(label)
            } catch (e: Exception) {
                emptyList<AccessibilityNodeInfo>()
            }
            for (node in nodes) {
                if (clickHotspotSwitch(node)) return true
            }
        }
        return false
    }

    /** Walk up from a label node to its switch; tap it only if it is ON. */
    private fun clickHotspotSwitch(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            val cls = cur.className?.toString() ?: ""
            if (cls == "android.widget.Switch") {
                if (!cur.isChecked) return true // already off — job done
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        // No switch above the label: tap the label row itself.
        var row: AccessibilityNodeInfo? = node
        var d = 0
        while (row != null && d < 6) {
            if (row.isClickable) return row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            row = row.parent
            d++
        }
        return false
    }

    companion object {
        const val SETTINGS_PACKAGE = "com.android.settings"

        @Volatile
        var pendingOff: Boolean = false
            private set

        private val staticHandler = Handler(Looper.getMainLooper())
        private val staticClear = Runnable { pendingOff = false }

        /** Arm the guard: the next Settings window will get its hotspot switched off. */
        fun requestOff() {
            pendingOff = true
            staticHandler.removeCallbacks(staticClear)
            staticHandler.postDelayed(staticClear, 45_000)
        }

        /** True when the user has enabled Data Guard in Accessibility settings. */
        fun isEnabled(ctx: Context): Boolean {
            return try {
                val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
                val list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC)
                list.any { it.id.contains(ctx.packageName) && it.id.contains("HotspotGuardService") }
            } catch (e: Exception) {
                false
            }
        }
    }
}
