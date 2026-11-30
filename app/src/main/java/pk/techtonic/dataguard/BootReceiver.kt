package pk.techtonic.dataguard

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** Restarts the guard monitor after a reboot (only if the guard was on). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        Prefs.init(context)
        // v1.1.1: if the owner hid the icon, re-apply the hide on boot
        // so the icon stays gone from the launcher after a restart.
        // This runs even when the guard is off — hiding is separate.
        if (Prefs.isHidden) {
            try {
                if (DeviceOwnerHelper.isDeviceOwner(context)) {
                    DeviceOwnerHelper.hideApp(context)
                } else {
                    val pm = context.packageManager
                    val alias = ComponentName(context.packageName, context.packageName + ".LauncherAlias")
                    pm.setComponentEnabledSetting(
                        alias,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                    val activity = ComponentName(context.packageName, context.packageName + ".MainActivity")
                    pm.setComponentEnabledSetting(
                        activity,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                }
            } catch (e: Exception) {
            }
        }
        if (!Prefs.guardEnabled) return
        try {
            val svc = Intent(context, GuardMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (e: Exception) {
        }
    }
}
