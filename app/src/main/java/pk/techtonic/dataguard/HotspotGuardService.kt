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
 * switch on that screen and taps it off. On Vivo the "Wi-Fi hotspot"
 * row is a sub-menu, not a switch: the service taps the row to open
 * its screen, then taps the switch there (still armed, so the next
 * window event finishes the job). The owner's own internet is never
 * touched and keeps working until the data limit is reached.
 *
 * Android only lets the USER enable an accessibility service
 * (Settings -> Accessibility -> Data Guard). Until it is enabled the
 * monitor only warns and cannot switch the hotspot off.
 *
 * v1.1.1 OR-chain: the guard no longer waits for window events only.
 * A retry loop re-checks every 3s while armed. On the tether list it
 * taps the "Wi-Fi hotspot" row (step A); on the Wi-Fi sub-screen it
 * taps the top switch itself (step B). After every tap it verifies
 * the REAL hotspot state after 2s — still on means keep trying.
 */
class HotspotGuardService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val clearRunnable = Runnable {
        pendingOff = false
        stopRetryLoop()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        stopRetryLoop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!pendingOff || event == null) return
        val pkg = event.packageName?.toString() ?: return
        // AUDIT FIX (W1 — the v1.0.1 self-click bug): never act on our OWN
        // windows. Our MainActivity has a "Turn On Hotspot Guard" button
        // and our service entry's description contains "ہاٹ اسپاٹ", so an
        // unfiltered service could tap our own button and then toggle
        // OUR OWN accessibility switch off — disabling the guard itself.
        if (pkg == packageName) return
        // Only act on a settings screen: the known settings packages,
        // or any activity whose class mentions Settings/Tether.
        val cls = event.className?.toString() ?: ""
        val isSettings = pkg in SETTINGS_PACKAGES ||
            cls.contains("Settings") || cls.contains("Tether")
        if (!isSettings) return
        attemptNow()
    }

    /**
     * One attempt on the current settings window (v1.1.1 OR-chain).
     * Called from window events AND from the 3s retry loop, so a static
     * screen (no new events) still gets acted on. Step A: on the tether
     * list, tap the "Wi-Fi hotspot" row to open its screen. Step B: on
     * the Wi-Fi sub-screen, tap the top switch itself. After any tap,
     * verify the REAL hotspot state after 2s.
     */
    private fun attemptNow() {
        if (!pendingOff) return
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg == packageName) return
        if (pkg !in SETTINGS_PACKAGES) return
        val acted = if (isWifiSubScreen(root)) trySubScreenSwitch(root)
            else trySwitchHotspotOff(root)
        if (acted) {
            // AUDIT FIX (W-C): a tap is NOT proof the hotspot is off.
            // Wait 2s, then check the REAL hotspot state: only clear
            // the arm and toast when it is truly off. Still on: stay
            // armed — the retry loop keeps trying.
            handler.removeCallbacks(verifyRunnable)
            handler.postDelayed(verifyRunnable, 2000)
        }
    }

    /** True when this window is the Wi-Fi hotspot sub-screen (has its own switch). */
    private fun isWifiSubScreen(root: AccessibilityNodeInfo): Boolean {
        return findNodes(root, "Hotspot name").isNotEmpty() ||
            findNodes(root, "AP Band").isNotEmpty() ||
            findNodes(root, "Hotspot password").isNotEmpty()
    }

    /**
     * On the Wi-Fi sub-screen: tap the top switch off. The switch is
     * the only Switch widget here — if it is already unchecked, the
     * hotspot is off on this screen and the verify step will clear.
     */
    private fun trySubScreenSwitch(root: AccessibilityNodeInfo): Boolean {
        val sw = findFirstSwitch(root, 0) ?: return false
        if (!sw.isChecked) return true
        return sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** First switch-like node under this node (depth-limited). */
    private fun findFirstSwitch(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 4) return null
        if (isSwitchLike(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstSwitch(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private val verifyRunnable = Runnable {
        if (!HotspotWatcher.isApOn(this)) {
            pendingOff = false
            handler.removeCallbacks(clearRunnable)
            stopRetryLoop()
            Toast.makeText(applicationContext, "Hotspot turned off", Toast.LENGTH_LONG).show()
        }
    }

    override fun onInterrupt() {}

    /** Find the hotspot switch on the tethering screen and tap it off. */
    private fun trySwitchHotspotOff(root: AccessibilityNodeInfo): Boolean {
        // Pass 1 — strict labels only: hotspot / tether.
        val strict = arrayOf("hotspot", "ہاٹ اسپاٹ", "tether", "ٹیچر")
        for (label in strict) {
            val nodes = findNodes(root, label)
            for (node in nodes) {
                if (clickHotspotSwitch(node)) return true
            }
        }
        // Pass 2 — broad labels, but only when the row ALSO mentions
        // hotspot/tether, so we never tap an unrelated "Share" row.
        val broad = arrayOf("portable", "personal", "شیئر")
        for (label in broad) {
            val nodes = findNodes(root, label)
            for (node in nodes) {
                if (!rowHasStrictKeyword(node)) continue
                if (clickHotspotSwitch(node)) return true
            }
        }
        return false
    }

    private fun findNodes(root: AccessibilityNodeInfo, label: String): List<AccessibilityNodeInfo> {
        return try {
            root.findAccessibilityNodeInfosByText(label)
        } catch (e: Exception) {
            emptyList<AccessibilityNodeInfo>()
        }
    }

    /** True when this node or an ancestor up to 6 levels mentions hotspot/tether. */
    private fun rowHasStrictKeyword(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            val text = (cur.text?.toString() ?: "") + " " + (cur.contentDescription?.toString() ?: "")
            if (text.contains("hotspot", ignoreCase = true) ||
                text.contains("tether", ignoreCase = true) ||
                text.contains("ٹیچر") || text.contains("ہاٹ اسپاٹ")) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    /** Walk up from a label node to its switch; tap it only if it is ON. */
    private fun clickHotspotSwitch(node: AccessibilityNodeInfo): Boolean {
        // AUDIT FIX (W1): never touch a row that belongs to our own
        // service (e.g. the Data Guard entry on the Accessibility
        // screen) — toggling it would switch the guard itself off.
        if (rowMentionsDataGuard(node)) return false
        // (1) Walk up: the switch is usually an ancestor of the label.
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (isSwitchLike(cur)) {
                // An OFF switch only means "job done" when it belongs to
                // the HOTSPOT row itself. The USB / Bluetooth / Ethernet
                // tethering switches are also OFF on this screen — on
                // Vivo they made the guard stop searching before it
                // ever reached the Wi-Fi hotspot row (v1.0.4 bug).
                if (!cur.isChecked) return rowMentionsHotspot(node)
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        // (2) Walk down: on some UIs the switch is a sibling/descendant
        // of the label (same row, next child) rather than an ancestor.
        val hotspotRow = rowMentionsHotspot(node)
        if (clickSwitchInSubtree(node, 0, hotspotRow)) return true
        var parent: AccessibilityNodeInfo? = node.parent
        var pd = 0
        while (parent != null && pd < 3) {
            if (clickSwitchInSubtree(parent, 0, hotspotRow)) return true
            parent = parent.parent
            pd++
        }
        // (3) No switch on this screen: on Vivo the "Wi-Fi hotspot"
        // row is a sub-menu (>) — the real switch lives one screen
        // deeper. Tap the row to open it; the guard is still armed,
        // so the next window event will find the switch there.
        // Try the row itself, then any clickable ancestor, then any
        // clickable node under the row (e.g. the > arrow).
        if (node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        var row: AccessibilityNodeInfo? = node
        var d = 0
        while (row != null && d < 6) {
            if (row.isClickable) return row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            row = row.parent
            d++
        }
        var anc: AccessibilityNodeInfo? = node.parent
        var ad = 0
        while (anc != null && ad < 3) {
            if (clickAnyClickable(anc, 0)) return true
            anc = anc.parent
            ad++
        }
        return false
    }

    /** True when this node or any ancestor up to 6 levels mentions our own app. */
    private fun rowMentionsDataGuard(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            val text = cur.text?.toString() ?: ""
            val desc = cur.contentDescription?.toString() ?: ""
            if (text.contains("Data Guard") || desc.contains("Data Guard")) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    /** A switch-like widget: Switch, SwitchBar, CheckBox and OEM variants. */
    private fun isSwitchLike(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString() ?: ""
        return cls.contains("Switch") || cls.contains("CheckBox")
    }

    /** True when this node or an ancestor up to 6 levels mentions "hotspot". */
    private fun rowMentionsHotspot(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            val text = (cur.text?.toString() ?: "") + " " + (cur.contentDescription?.toString() ?: "")
            if (text.contains("hotspot", ignoreCase = true) || text.contains("ہاٹ اسپاٹ")) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    /** Click the first clickable node under this node (depth-limited). */
    private fun clickAnyClickable(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 3) return false
        if (node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (clickAnyClickable(child, depth + 1)) return true
        }
        return false
    }

    /** Find a checked switch anywhere under this node (depth-limited).
     * An OFF switch counts as done only on a hotspot row — see (1). */
    private fun clickSwitchInSubtree(node: AccessibilityNodeInfo, depth: Int, hotspotRow: Boolean): Boolean {
        if (depth > 3) return false
        if (isSwitchLike(node)) {
            if (!node.isChecked) return hotspotRow
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (clickSwitchInSubtree(child, depth + 1, hotspotRow)) return true
        }
        return false
    }

    companion object {
        /** Settings apps whose tethering screen the guard may act on. */
        private val SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.vivo.settings",
            "com.iqoo.settings",
            "com.coloros.settings",
            "com.oplus.settings",
            "com.miui.settings",
            "com.samsung.android.settings",
            "com.huawei.android.settings"
        )

        @Volatile
        var pendingOff: Boolean = false
            private set

        private val staticHandler = Handler(Looper.getMainLooper())
        private val staticClear = Runnable {
            pendingOff = false
            stopRetryLoop()
        }

        @Volatile
        private var instance: HotspotGuardService? = null

        // v1.1.1 retry loop: while armed, re-attempt every 3s — a static
        // settings screen fires no new window events, so events alone
        // could leave the guard waiting forever after one failed try.
        // The loop body lives in retryTick(), NOT in the lambda: a
        // Runnable that refers to itself breaks Kotlin's checks.
        private val retryRunnable = Runnable { retryTick() }

        private fun retryTick() {
            val svc = instance
            if (svc != null && pendingOff) {
                svc.attemptNow()
                staticHandler.postDelayed(retryRunnable, 3000)
            }
        }

        private fun startRetryLoop() {
            staticHandler.removeCallbacks(retryRunnable)
            staticHandler.postDelayed(retryRunnable, 3000)
        }

        private fun stopRetryLoop() {
            staticHandler.removeCallbacks(retryRunnable)
        }

        /** Arm the guard: the next Settings window will get its hotspot switched off. */
        fun requestOff() {
            pendingOff = true
            staticHandler.removeCallbacks(staticClear)
            staticHandler.postDelayed(staticClear, 120_000)
            startRetryLoop()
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
