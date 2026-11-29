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
        val root = rootInActiveWindow ?: return
        // No package filter on purpose: on some phones (Vivo) the
        // tethering screen lives outside com.android.settings, and the
        // arm only lasts 120s right after we opened settings ourselves.
        if (trySwitchHotspotOff(root)) {
            pendingOff = false
            handler.removeCallbacks(clearRunnable)
            Toast.makeText(applicationContext, "ہاٹ اسپاٹ بند کر دیا گیا", Toast.LENGTH_LONG).show()
        }
    }

    override fun onInterrupt() {}

    /** Find the hotspot switch on the tethering screen and tap it off. */
    private fun trySwitchHotspotOff(root: AccessibilityNodeInfo): Boolean {
        val labels = arrayOf(
            "hotspot", "ہاٹ اسپاٹ", "tether", "portable",
            "personal", "ٹیچر", "شیئر"
        )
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
        // (1) Walk up: the switch is usually an ancestor of the label.
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (isSwitchLike(cur)) {
                if (!cur.isChecked) return true // already off — job done
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        // (2) Walk down: on some UIs the switch is a sibling/descendant
        // of the label (same row, next child) rather than an ancestor.
        if (clickSwitchInSubtree(node, 0)) return true
        var parent: AccessibilityNodeInfo? = node.parent
        var pd = 0
        while (parent != null && pd < 3) {
            if (clickSwitchInSubtree(parent, 0)) return true
            parent = parent.parent
            pd++
        }
        // (3) No switch found: tap the label row itself.
        var row: AccessibilityNodeInfo? = node
        var d = 0
        while (row != null && d < 6) {
            if (row.isClickable) return row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            row = row.parent
            d++
        }
        return false
    }

    /** A switch-like widget: Switch, SwitchBar, CheckBox and OEM variants. */
    private fun isSwitchLike(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString() ?: ""
        return cls.contains("Switch") || cls.contains("CheckBox")
    }

    /** Find a checked switch anywhere under this node (depth-limited). */
    private fun clickSwitchInSubtree(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 3) return false
        if (isSwitchLike(node)) {
            if (!node.isChecked) return true // already off — job done
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (clickSwitchInSubtree(child, depth + 1)) return true
        }
        return false
    }

    companion object {
        @Volatile
        var pendingOff: Boolean = false
            private set

        private val staticHandler = Handler(Looper.getMainLooper())
        private val staticClear = Runnable { pendingOff = false }

        /** Arm the guard: the next Settings window will get its hotspot switched off. */
        fun requestOff() {
            pendingOff = true
            staticHandler.removeCallbacks(staticClear)
            staticHandler.postDelayed(staticClear, 120_000)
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
