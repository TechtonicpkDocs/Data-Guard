package pk.techtonic.dataguard

import android.app.AppOpsManager
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Process

/**
 * Mobile-data usage for the current 30-day cycle.
 *
 * Primary: NetworkStatsManager (needs PACKAGE_USAGE_STATS / "Usage access").
 * Fallback: TrafficStats since boot minus a baseline stored at cycle start
 * (under-counts across reboots — the UI tells the user to grant Usage access).
 */
object DataUsageHelper {

    fun hasUsageAccess(ctx: Context): Boolean {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                ctx.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    /** Bytes used on mobile between startMs and endMs, or -1 if unavailable. */
    fun usedBytesMobile(ctx: Context, startMs: Long, endMs: Long): Long {
        if (!hasUsageAccess(ctx)) return -1L
        return try {
            val nsm = ctx.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val bucket = nsm.querySummaryForDevice(
                ConnectivityManager.TYPE_MOBILE,
                null,
                startMs,
                endMs
            )
            val rx = bucket.rxBytes
            val tx = bucket.txBytes
            if (rx < 0 || tx < 0) -1L else rx + tx
        } catch (e: Exception) {
            -1L
        }
    }

    /** TrafficStats fallback: total mobile rx+tx since boot minus baseline. */
    fun usedBytesFallback(ctx: Context): Long {
        val now = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes()
        if (now < 0) return -1L
        var base = Prefs.trafficBaseline
        if (base < 0 || now < base) {
            // First run of the cycle, or the counter reset on reboot: re-baseline.
            Prefs.trafficBaseline = now
            return 0L
        }
        return now - base
    }

    /** Best available reading: NetworkStatsManager first, TrafficStats fallback. */
    fun usedBytes(ctx: Context, startMs: Long, endMs: Long): Long {
        val v = usedBytesMobile(ctx, startMs, endMs)
        if (v >= 0) return v
        return usedBytesFallback(ctx)
    }

    /** Mobile bytes used since midnight today (auto-renews at 00:00). */
    fun usedBytesToday(ctx: Context): Long {
        val now = System.currentTimeMillis()
        val v = usedBytesMobile(ctx, startOfToday(now), now)
        if (v >= 0) return v
        return usedBytesTodayFallback(ctx)
    }

    /** TrafficStats fallback for today: re-baselines itself at midnight. */
    fun usedBytesTodayFallback(ctx: Context): Long {
        val now = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes()
        if (now < 0) return -1L
        val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val today = df.format(java.util.Date(System.currentTimeMillis()))
        val base = Prefs.dailyTrafficBaseline
        if (Prefs.dailyBaselineDay != today || base < 0 || now < base) {
            Prefs.dailyTrafficBaseline = now
            Prefs.dailyBaselineDay = today
            return 0L
        }
        return now - base
    }
}

/** Rolls the 30-day cycle forward when it has ended. Call before any reading. */
fun ensureCurrentCycle(ctx: Context) {
    val now = System.currentTimeMillis()
    var start = Prefs.cycleStartMs
    if (start == 0L) {
        Prefs.cycleStartMs = startOfToday(now)
        Prefs.trafficBaseline = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes()
        return
    }
    val cycleMs = 30L * 24 * 3600 * 1000
    var advanced = false
    while (start + cycleMs <= now) {
        start += cycleMs
        advanced = true
    }
    if (advanced) {
        Prefs.cycleStartMs = start
        val total = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes()
        if (total >= 0) Prefs.trafficBaseline = total
    }
}

fun startOfToday(nowMs: Long): Long {
    val cal = java.util.Calendar.getInstance()
    cal.timeInMillis = nowMs
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

fun formatGb(bytes: Long): String {
    if (bytes < 0) return "?"
    val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    return String.format(java.util.Locale.US, "%.2f", gb)
}

/** Bytes as "X.XX GB" when >= 1 GB, else "Y MB" (daily limits are small). */
fun formatBytesShort(bytes: Long): String {
    if (bytes < 0) return "?"
    val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) String.format(java.util.Locale.US, "%.2f GB", gb)
    else "${(bytes / (1024.0 * 1024.0)).toInt()} MB"
}

/** A GB value as "X.XX GB" when >= 1 GB, else "Y MB". */
fun formatGbShort(gb: Double): String {
    return if (gb >= 1.0) String.format(java.util.Locale.US, "%.2f GB", gb)
    else "${(gb * 1024).toInt()} MB"
}
