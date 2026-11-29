package pk.techtonic.dataguard

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager

/**
 * Device Owner mode (v1.0.6) — the permanent solution.
 *
 * A normal app cannot switch the hotspot off reliably (Vivo's Settings
 * UI differs per phone) and cannot hide its icon reliably (launchers
 * cache it) or stop its own uninstall. A Device Owner can do all three
 * at system level:
 *  - UserManager.DISALLOW_CONFIG_TETHERING: the hotspot can never be
 *    switched on at all — no screen, no tap, no OEM differences.
 *  - DevicePolicyManager.setApplicationHidden: the icon is hidden by
 *    the system, not by the launcher cache.
 *  - A Device Owner app cannot be uninstalled from Settings.
 *
 * Setup is one-time per phone from a laptop over USB:
 *   adb shell dpm set-device-owner pk.techtonic.dataguard/.DeviceOwnerReceiver
 * (remove Google accounts first, re-add them after; a factory reset
 * removes the Device Owner). The app itself cannot set itself as
 * Device Owner — it only detects it and applies the policies.
 */
object DeviceOwnerHelper {

    fun adminComponent(context: Context): ComponentName =
        ComponentName(context, DeviceOwnerReceiver::class.java)

    fun isDeviceOwner(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.isDeviceOwnerApp(context.packageName)
        } catch (e: Exception) {
            false
        }
    }

    /** True when the tethering restriction is currently set. */
    fun isProtectionOn(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val b = dpm.getUserRestrictions(adminComponent(context))
            b.getBoolean(UserManager.DISALLOW_CONFIG_TETHERING, false)
        } catch (e: Exception) {
            false
        }
    }

    /** Apply the tethering restriction (idempotent). False when not device owner. */
    fun applyRestriction(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.addUserRestriction(adminComponent(context), UserManager.DISALLOW_CONFIG_TETHERING)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun removeRestriction(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.clearUserRestriction(adminComponent(context), UserManager.DISALLOW_CONFIG_TETHERING)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Hide the whole app from the launcher (system-level). False when not device owner. */
    fun hideApp(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.setApplicationHidden(adminComponent(context), context.packageName, true)
        } catch (e: Exception) {
            false
        }
    }

    /** Bring the hidden app back. False when not device owner. */
    fun unhideApp(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.setApplicationHidden(adminComponent(context), context.packageName, false)
        } catch (e: Exception) {
            false
        }
    }
}
