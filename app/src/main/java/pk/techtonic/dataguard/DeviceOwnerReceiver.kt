package pk.techtonic.dataguard

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

/**
 * Device Admin receiver for the Device Owner setup (v1.0.6).
 *
 * The owner sets this app as the Device Owner once from a laptop
 * over USB:
 *   adb shell dpm set-device-owner pk.techtonic.dataguard/.DeviceOwnerReceiver
 * Remove Google accounts first, re-add them after. A factory reset
 * removes the Device Owner.
 *
 * As Device Owner the app can: block the hotspot entirely
 * (DISALLOW_CONFIG_TETHERING), hide its own icon at system level
 * (setApplicationHidden), and it cannot be uninstalled from Settings.
 * See DeviceOwnerHelper.
 */
class DeviceOwnerReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        // Re-apply the tethering restriction as soon as we become owner.
        DeviceOwnerHelper.applyRestriction(context)
    }
}
