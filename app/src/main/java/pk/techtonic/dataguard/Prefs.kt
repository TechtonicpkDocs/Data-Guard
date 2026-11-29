package pk.techtonic.dataguard

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings

/**
 * App settings + trial/license state (SharedPreferences).
 * Fleet note: the guard PIN is separate from the TPK1 license.
 * Default guard PIN is 1234 — change it from Settings after install.
 */
object Prefs {
    private const val NAME = "dataguard"
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        }
    }

    var quotaGb: Double
        get() = sp.getString("quota_gb", "40")?.toDoubleOrNull() ?: 40.0
        set(v) = sp.edit().putString("quota_gb", v.toString()).apply()

    /** Cycle start, epoch millis (start of day). 0 = not set yet. */
    var cycleStartMs: Long
        get() = sp.getLong("cycle_start_ms", 0L)
        set(v) = sp.edit().putLong("cycle_start_ms", v).apply()

    var guardEnabled: Boolean
        get() = sp.getBoolean("guard_enabled", false)
        set(v) = sp.edit().putBoolean("guard_enabled", v).apply()

    var pin: String
        get() = sp.getString("pin", "1234") ?: "1234"
        set(v) = sp.edit().putString("pin", v).apply()

    var firstRunMs: Long
        get() = sp.getLong("first_run_ms", 0L)
        set(v) = sp.edit().putLong("first_run_ms", v).apply()

    var licenseKey: String
        get() = sp.getString("license_key", "") ?: ""
        set(v) = sp.edit().putString("license_key", v).apply()

    var licenseExpiresAt: Long
        get() = sp.getLong("license_expires_at", 0L)
        set(v) = sp.edit().putLong("license_expires_at", v).apply()

    var licenseType: String
        get() = sp.getString("license_type", "") ?: ""
        set(v) = sp.edit().putString("license_type", v).apply()

    /** TrafficStats fallback baseline (rx+tx bytes at cycle start). */
    var trafficBaseline: Long
        get() = sp.getLong("traffic_baseline", -1L)
        set(v) = sp.edit().putLong("traffic_baseline", v).apply()

    /** Daily limit on/off. Default ON: the monthly quota is split per day. */
    var dailyMode: Boolean
        get() = sp.getBoolean("daily_mode", true)
        set(v) = sp.edit().putBoolean("daily_mode", v).apply()

    /**
     * Daily limit in GB, set by the phone owner himself.
     * Never set yet = monthly quota / 30 (e.g. 40 GB -> 1.33 GB/day).
     */
    var dailyLimitGb: Double
        get() = sp.getString("daily_limit_gb", null)?.toDoubleOrNull() ?: (quotaGb / 30.0)
        set(v) = sp.edit().putString("daily_limit_gb", v.toString()).apply()

    /** TrafficStats fallback baseline for TODAY (rx+tx bytes at midnight). */
    var dailyTrafficBaseline: Long
        get() = sp.getLong("daily_traffic_baseline", -1L)
        set(v) = sp.edit().putLong("daily_traffic_baseline", v).apply()

    /** The day (yyyy-MM-dd) the daily fallback baseline belongs to. */
    var dailyBaselineDay: String
        get() = sp.getString("daily_baseline_day", "") ?: ""
        set(v) = sp.edit().putString("daily_baseline_day", v).apply()

    /** 80% warning already sent for this day/cycle (key "D:yyyy-MM-dd" or "M:<cycleStart>"). */
    var warn80Key: String
        get() = sp.getString("warn80_key", "") ?: ""
        set(v) = sp.edit().putString("warn80_key", v).apply()

    /** 95% warning already sent for this day/cycle. */
    var warn95Key: String
        get() = sp.getString("warn95_key", "") ?: ""
        set(v) = sp.edit().putString("warn95_key", v).apply()
}

/** Fleet device id: raw ANDROID_ID (same derivation as every TECHTONICPK app). */
object DeviceId {
    fun id(ctx: Context): String {
        return try {
            Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ANDROID_ID
            ) ?: ""
        } catch (e: Exception) {
            ""
        }
    }
}

/** Trial (7 days from first run) + TPK1 license gate. */
object LicenseGate {
    const val TRIAL_DAYS = 7L
    private const val DAY_MS = 24L * 3600 * 1000

    fun trialEndsAt(): Long = Prefs.firstRunMs + TRIAL_DAYS * DAY_MS

    fun isTrialActive(): Boolean {
        if (Prefs.firstRunMs == 0L) return true
        return System.currentTimeMillis() < trialEndsAt()
    }

    fun trialDaysLeft(): Int {
        val left = trialEndsAt() - System.currentTimeMillis()
        if (left <= 0) return 0
        return ((left + DAY_MS - 1) / DAY_MS).toInt()
    }

    /** Re-verifies the stored key every time (cheap RSA check, no network). */
    fun isLicensed(ctx: Context): Boolean {
        val key = Prefs.licenseKey
        if (key.isBlank()) return false
        val r = LicenseVerifier.verify(key, DeviceId.id(ctx))
        if (!r.valid) return false
        if (r.expiresAt <= System.currentTimeMillis()) return false
        return true
    }

    fun isAllowed(ctx: Context): Boolean = isTrialActive() || isLicensed(ctx)
}
