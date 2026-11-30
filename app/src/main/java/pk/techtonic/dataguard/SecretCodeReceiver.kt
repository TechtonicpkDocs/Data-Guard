package pk.techtonic.dataguard

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Secret re-open code: dial *#*#786#*#* in the phone dialer.
 *
 * When the owner hides the app icon ("Hide App Icon" button),
 * the launcher alias is disabled so the icon disappears, but the
 * guard keeps running in the background. This receiver brings the
 * icon back: it re-enables the alias and the activity (and, in
 * Device Owner mode, unhides the app at system level first) and
 * posts a notification — tapping it opens the app.
 * (Starting an activity straight from a background receiver is blocked
 * on Android 10+, so the notification tap is the reliable way in.)
 *
 * The icon hide stops the casual "long-press icon -> uninstall" path.
 * It does NOT stop uninstall from Settings -> Apps — that needs the
 * laptop (Device Owner) step, which is the next escalation if a member
 * tries to bypass the guard.
 */
class SecretCodeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // Device Owner mode (v1.0.6): unhide at system level first.
        try {
            if (DeviceOwnerHelper.isDeviceOwner(context)) DeviceOwnerHelper.unhideApp(context)
        } catch (e: Exception) {
        }
        // Bring the launcher icon back: re-enable BOTH the alias and
        // the activity (v1.0.7 hides both). Each attempt is independent
        // — even if one fails, the other still runs and the
        // notification is still posted.
        try {
            val pm = context.packageManager
            val alias = ComponentName(context.packageName, context.packageName + ".LauncherAlias")
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        } catch (e: Exception) {
        }
        try {
            val pm = context.packageManager
            val activity = ComponentName(context.packageName, context.packageName + ".MainActivity")
            pm.setComponentEnabledSetting(
                activity,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        } catch (e: Exception) {
        }
        // v1.1.1: the icon is back — clear the hidden flag so a reboot
        // does not hide it again.
        try {
            Prefs.init(context)
            Prefs.isHidden = false
        } catch (e: Exception) {
        }
        // Notify the owner: tap to open the app.
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Data Guard",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val open = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(
                context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Data Guard Pro")
                .setContentText("Icon restored — tap to open the app")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) {
        }
    }

    companion object {
        const val CHANNEL_ID = "dataguard_reopen"
        const val NOTIF_ID = 1003
    }
}
