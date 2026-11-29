package pk.techtonic.dataguard

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Data Guard Pro v1.0.0 — single screen.
 *
 * The guard enforces the monthly mobile-data quota and the no-hotspot
 * rule on THIS phone. Turning the guard off or changing settings needs
 * the guard PIN (default 1234). The business license is TPK1
 * (7-day trial, then a key from TECHTONICPK).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvState: TextView
    private lateinit var meterView: MeterView
    private lateinit var tvSpeed: TextView
    private lateinit var tvUsed: TextView
    private lateinit var tvRemaining: TextView
    private lateinit var tvDaysLeft: TextView
    private lateinit var tvQuota: TextView
    private lateinit var tvLicenseStatus: TextView
    private lateinit var tvDeviceId: TextView
    private lateinit var btnGuard: Button
    private lateinit var btnUsageAccess: Button
    private lateinit var btnVpnPermission: Button
    private lateinit var btnBatteryOpt: Button

    private var lastSpeedBytes = -1L
    private var lastSpeedTime = 0L

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            refreshHandler.postDelayed(this, 5000)
        }
    }

    private val vpnLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refresh()
        Toast.makeText(this, "وی پی این اجازت چیک ہو گئی", Toast.LENGTH_SHORT).show()
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        LicenseVerifier.init(this)
        setContentView(R.layout.activity_main)

        if (Prefs.firstRunMs == 0L) Prefs.firstRunMs = System.currentTimeMillis()
        if (Prefs.cycleStartMs == 0L) Prefs.cycleStartMs = startOfToday(System.currentTimeMillis())

        tvState = findViewById(R.id.tvState)
        meterView = findViewById(R.id.meterView)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvUsed = findViewById(R.id.tvUsed)
        tvRemaining = findViewById(R.id.tvRemaining)
        tvDaysLeft = findViewById(R.id.tvDaysLeft)
        tvQuota = findViewById(R.id.tvQuota)
        tvLicenseStatus = findViewById(R.id.tvLicenseStatus)
        tvDeviceId = findViewById(R.id.tvDeviceId)
        btnGuard = findViewById(R.id.btnGuard)
        btnUsageAccess = findViewById(R.id.btnUsageAccess)
        btnVpnPermission = findViewById(R.id.btnVpnPermission)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)

        findViewById<Button>(R.id.btnLicense).setOnClickListener { showLicenseDialog() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { askPinThen { showSettingsDialog() } }
        btnGuard.setOnClickListener { onGuardButton() }
        btnUsageAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            Toast.makeText(this, "Data Guard Pro کو Usage access آن کریں", Toast.LENGTH_LONG).show()
        }
        btnVpnPermission.setOnClickListener { requestVpnPermission() }
        btnBatteryOpt.setOnClickListener { requestBatteryOpt() }

        tvDeviceId.setOnClickListener {
            val id = DeviceId.id(this)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("device id", id))
            Toast.makeText(this, "ڈیوائس آئی ڈی کاپی ہو گئی", Toast.LENGTH_SHORT).show()
        }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("ایپ بند کر دیں؟ گارڈ چلتا رہے گا۔")
                    .setPositiveButton("ہاں") { _, _ -> finish() }
                    .setNegativeButton("نہیں", null)
                    .show()
            }
        })

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refreshHandler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        refreshHandler.removeCallbacks(refreshRunnable)
    }

    // ------------------------------------------------------------------
    // Refresh
    // ------------------------------------------------------------------

    private fun refresh() {
        ensureCurrentCycle(this)
        val now = System.currentTimeMillis()
        val daily = Prefs.dailyMode
        val used = if (daily) DataUsageHelper.usedBytesToday(this)
            else DataUsageHelper.usedBytes(this, Prefs.cycleStartMs, now)
        val limitGb = if (daily) Prefs.dailyLimitGb else Prefs.quotaGb
        val quotaBytes = (limitGb * 1024.0 * 1024.0 * 1024.0).toLong()
        val remaining = if (used >= 0) (quotaBytes - used).coerceAtLeast(0) else -1L
        val elapsedDays = ((now - Prefs.cycleStartMs) / (24L * 3600 * 1000)).toInt().coerceIn(0, 30)
        val daysLeft = (30 - elapsedDays).coerceAtLeast(0)

        val stateText = when {
            !Prefs.guardEnabled -> getString(R.string.state_guard_off)
            !LicenseGate.isAllowed(this) -> getString(R.string.state_no_trial)
            GuardMonitorService.lastState == GuardMonitorService.STATE_BLOCKED_QUOTA ->
                getString(R.string.state_blocked_quota)
            GuardMonitorService.lastState == GuardMonitorService.STATE_BLOCKED_HOTSPOT ->
                getString(R.string.state_blocked_hotspot)
            else -> getString(R.string.state_ok)
        }
        tvState.text = stateText
        tvState.setTextColor(
            if (stateText == getString(R.string.state_ok)) getColor(R.color.green_dark)
            else getColor(R.color.red)
        )

        val blocked = GuardMonitorService.lastState == GuardMonitorService.STATE_BLOCKED_QUOTA ||
            GuardMonitorService.lastState == GuardMonitorService.STATE_BLOCKED_HOTSPOT
        val frac = if (used >= 0 && quotaBytes > 0) (used.toFloat() / quotaBytes.toFloat()).coerceIn(0f, 1f) else 0f
        meterView.setProgress(frac, blocked)
        tvSpeed.text = currentSpeedText()

        tvUsed.text = (if (daily) "آج استعمال شدہ: " else "استعمال شدہ: ") + formatBytesShort(used)
        tvRemaining.text = (if (daily) "آج باقی: " else "باقی: ") + formatBytesShort(remaining)
        tvDaysLeft.text = "دن باقی: " + daysLeft
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        tvQuota.text = if (daily) "روزانہ لِمٹ: " + formatGbShort(Prefs.dailyLimitGb) + " — رات 12 بجے نئی حد"
            else "ماہانہ لِمٹ: " + formatGbShort(Prefs.quotaGb) + " — سائیکل: " + df.format(java.util.Date(Prefs.cycleStartMs))

        val licText = when {
            LicenseGate.isLicensed(this) ->
                "لائسنس درست ہے (" + Prefs.licenseType + ") — " +
                    df.format(java.util.Date(Prefs.licenseExpiresAt)) + " تک"
            LicenseGate.isTrialActive() ->
                "ٹرائل جاری ہے — " + LicenseGate.trialDaysLeft() + " دن باقی"
            else -> "ٹرائل ختم — لائسنس درکار ہے"
        }
        tvLicenseStatus.text = licText
        tvDeviceId.text = getString(R.string.device_id) + ": " + DeviceId.id(this) + "  (چھونے سے کاپی ہو جائے گی)"

        btnGuard.text = if (Prefs.guardEnabled) getString(R.string.guard_off) else getString(R.string.guard_on)
        btnUsageAccess.text = (if (DataUsageHelper.hasUsageAccess(this)) "✓ " else "") + getString(R.string.grant_usage)
        btnVpnPermission.text = (if (VpnService.prepare(this) == null) "✓ " else "") + getString(R.string.grant_vpn)
        btnBatteryOpt.text = (if (isIgnoringBatteryOpt()) "✓ " else "") + getString(R.string.grant_battery)
    }

    /** "40.00" -> "40", "1.30" -> "1.3" (for the GB/MB toggle display). */
    private fun trimGb(v: Double): String {
        val s = String.format(Locale.US, "%.2f", v)
        return s.trimEnd('0').trimEnd('.')
    }

    /** Live mobile-data speed (KB/s or MB/s) from TrafficStats deltas. */
    private fun currentSpeedText(): String {
        val now = System.currentTimeMillis()
        val total = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes()
        if (total < 0) return "رفتار: ؟"
        if (lastSpeedBytes < 0 || lastSpeedTime == 0L || now <= lastSpeedTime) {
            lastSpeedBytes = total
            lastSpeedTime = now
            return "رفتار: 0 KB/s"
        }
        val dt = (now - lastSpeedTime) / 1000.0
        val db = total - lastSpeedBytes
        lastSpeedBytes = total
        lastSpeedTime = now
        if (db < 0) return "رفتار: 0 KB/s"
        val kbps = db / dt / 1024.0
        return if (kbps >= 1024) "رفتار: " + String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
        else "رفتار: " + kbps.toInt() + " KB/s"
    }

    private fun isIgnoringBatteryOpt(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // Guard on / off
    // ------------------------------------------------------------------

    private fun onGuardButton() {
        if (Prefs.guardEnabled) {
            askPinThen { setGuard(false) }
            return
        }
        if (!LicenseGate.isAllowed(this)) {
            Toast.makeText(this, "پہلے ٹرائل یا لائسنس درکار ہے", Toast.LENGTH_LONG).show()
            showLicenseDialog()
            return
        }
        if (!DataUsageHelper.hasUsageAccess(this)) {
            Toast.makeText(this, "پہلے Usage access کی اجازت دیں", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            return
        }
        if (VpnService.prepare(this) != null) {
            Toast.makeText(this, "پہلے وی پی این کی اجازت دیں", Toast.LENGTH_LONG).show()
            requestVpnPermission()
            return
        }
        setGuard(true)
    }

    private fun setGuard(on: Boolean) {
        Prefs.guardEnabled = on
        val svc = Intent(this, GuardMonitorService::class.java)
        try {
            if (on) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc)
                else startService(svc)
                Toast.makeText(this, "گارڈ آن ہو گیا", Toast.LENGTH_SHORT).show()
            } else {
                stopService(svc)
                stopService(Intent(this, GuardVpnService::class.java))
                Toast.makeText(this, "گارڈ بند ہو گیا", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "سروس شروع نہیں ہو سکی", Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    private fun requestVpnPermission() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnLauncher.launch(intent)
        } else {
            Toast.makeText(this, "وی پی این کی اجازت پہلے سے ملی ہوئی ہے", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestBatteryOpt() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "سیٹنگ نہیں کھل سکی", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------
    // PIN
    // ------------------------------------------------------------------

    private fun askPinThen(action: () -> Unit) {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        input.hint = "پن"
        AlertDialog.Builder(this)
            .setTitle(R.string.pin_title)
            .setMessage(R.string.pin_default_hint)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                if (input.text.toString() == Prefs.pin) action()
                else Toast.makeText(this, R.string.pin_wrong, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("ری سیٹ کوڈ ہے") { _, _ -> showPinResetDialog() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showPinResetDialog() {
        val input = EditText(this)
        input.hint = "TPK1 ری سیٹ کوڈ"
        AlertDialog.Builder(this)
            .setTitle("پن ری سیٹ")
            .setMessage("مالک سے ملا ہوا ایک بار کا ری سیٹ کوڈ لکھیں (48 گھنٹے کے لیے کارآمد)۔")
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val code = input.text.toString().trim()
                val used = getSharedPreferences("dataguard_pinreset", Context.MODE_PRIVATE)
                val r = LicenseVerifier.verifyPinReset(code, DeviceId.id(this))
                if (!r.valid) {
                    Toast.makeText(this, "غلط کوڈ: " + r.reason, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (used.getBoolean(r.nonce, false)) {
                    Toast.makeText(this, "یہ کوڈ پہلے استعمال ہو چکا ہے", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                used.edit().putBoolean(r.nonce, true).apply()
                Prefs.pin = "1234"
                Toast.makeText(this, "پن ری سیٹ ہو گیا — نیا پن 1234 ہے", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // Settings (PIN protected)
    // ------------------------------------------------------------------

    private fun showSettingsDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)

        // One row: a number field + a GB/MB toggle button beside it.
        fun addLimitRow(hintText: String, initialGb: Double, startInMb: Boolean): Pair<EditText, Button> {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            val input = EditText(this)
            input.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            input.hint = hintText
            input.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val unitBtn = Button(this)
            var unit = if (startInMb) "MB" else "GB"
            input.setText(if (startInMb) (initialGb * 1024).toInt().toString() else trimGb(initialGb))
            unitBtn.text = unit
            unitBtn.setOnClickListener {
                val v = input.text.toString().toDoubleOrNull() ?: 0.0
                if (unit == "GB") {
                    unit = "MB"
                    input.setText((v * 1024).toInt().toString())
                } else {
                    unit = "GB"
                    input.setText(trimGb(v / 1024.0))
                }
                unitBtn.text = unit
            }
            row.addView(input)
            row.addView(unitBtn)
            layout.addView(row)
            return Pair(input, unitBtn)
        }

        val (quotaInput, quotaUnitBtn) = addLimitRow("ماہانہ لِمٹ", Prefs.quotaGb, false)

        val dailyCheck = android.widget.CheckBox(this)
        dailyCheck.text = "روزانہ حد لگائیں (رات 12 بجے نئی حد)"
        dailyCheck.isChecked = Prefs.dailyMode
        layout.addView(dailyCheck)

        val (dailyInput, dailyUnitBtn) = addLimitRow("روزانہ لِمٹ — خود سیٹ کریں", Prefs.dailyLimitGb, true)

        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dateInput = EditText(this)
        dateInput.setText(df.format(java.util.Date(Prefs.cycleStartMs)))
        dateInput.hint = "سائیکل شروع ہونے کی تاریخ (yyyy-MM-dd)"
        layout.addView(dateInput)

        val pinInput = EditText(this)
        pinInput.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        pinInput.hint = "نیا پن (خالی چھوڑیں تو وہی رہے گا)"
        layout.addView(pinInput)

        AlertDialog.Builder(this)
            .setTitle(R.string.settings)
            .setView(layout)
            .setPositiveButton(R.string.save) { _, _ ->
                val q = quotaInput.text.toString().toDoubleOrNull()
                if (q != null && q > 0) Prefs.quotaGb =
                    if (quotaUnitBtn.text == "MB") q / 1024.0 else q
                Prefs.dailyMode = dailyCheck.isChecked
                val dq = dailyInput.text.toString().toDoubleOrNull()
                if (dq != null && dq > 0) Prefs.dailyLimitGb =
                    if (dailyUnitBtn.text == "MB") dq / 1024.0 else dq
                try {
                    val d = df.parse(dateInput.text.toString().trim())
                    if (d != null) {
                        Prefs.cycleStartMs = startOfToday(d.time)
                        Prefs.trafficBaseline = -1L
                    }
                } catch (e: Exception) {
                }
                val np = pinInput.text.toString().trim()
                if (np.length >= 4) {
                    Prefs.pin = np
                    Toast.makeText(this, "پن بدل گیا", Toast.LENGTH_SHORT).show()
                }
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // License (TPK1)
    // ------------------------------------------------------------------

    private fun showLicenseDialog() {
        val input = EditText(this)
        input.hint = "TPK1....."
        AlertDialog.Builder(this)
            .setTitle(R.string.license_enter)
            .setMessage("لائسنس کی مالک سے لیں — ڈیوائس آئی ڈی اوپر لکھی ہے۔")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val key = input.text.toString().trim()
                if (key.isEmpty()) return@setPositiveButton
                val r = LicenseVerifier.verify(key, DeviceId.id(this))
                if (!r.valid) {
                    Toast.makeText(this, "لائسنس درست نہیں: " + licenseReasonUrdu(r.reason), Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                Prefs.licenseKey = key
                Prefs.licenseExpiresAt = r.expiresAt
                Prefs.licenseType = r.type
                Toast.makeText(this, R.string.license_saved, Toast.LENGTH_LONG).show()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun licenseReasonUrdu(reason: String): String {
        return when (reason) {
            "bad_format" -> "غلط فارمیٹ"
            "bad_payload" -> "لائسنس پڑھا نہیں جا سکا"
            "bad_signature" -> "جعلی یا غلط لائسنس"
            "expired" -> "لائسنس ختم ہو گیا"
            "device_mismatch" -> "یہ لائسنس اس ڈیوائس کا نہیں"
            "wrong_product" -> "یہ لائسنس کسی اور ایپ کا ہے"
            "clock_rollback" -> "فون کی تاریخ پیچھے ہے"
            else -> reason
        }
    }
}
