package pk.techtonic.dataguard

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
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
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Data Guard Pro v1.1.1 — single screen, no scroll.
 *
 * The guard enforces the monthly mobile-data quota and the no-hotspot
 * rule on THIS phone. Turning the guard off or changing settings needs
 * the guard PIN (default 1234). No license: the app runs without a key.
 * The functions (Permissions, Settings, Hide, How It Works) live in the
 * top three-line menu, in that order — the main screen fits without
 * scrolling.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvState: TextView
    private lateinit var meterView: MeterView
    private lateinit var tvSpeed: TextView
    private lateinit var tvUsed: TextView
    private lateinit var tvRemaining: TextView
    private lateinit var tvDaysLeft: TextView
    private lateinit var tvQuota: TextView
    private lateinit var tvDeviceId: TextView
    private lateinit var btnGuard: Button
    private lateinit var btnMenu: ImageButton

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
        Toast.makeText(this, "VPN permission checked", Toast.LENGTH_SHORT).show()
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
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
        tvDeviceId = findViewById(R.id.tvDeviceId)
        btnGuard = findViewById(R.id.btnGuard)
        btnMenu = findViewById(R.id.btnMenu)

        btnMenu.setOnClickListener { showMainMenu() }
        btnGuard.setOnClickListener { onGuardButton() }
        findViewById<ImageView>(R.id.ivCopy).setOnClickListener { tvDeviceId.performClick() }

        tvDeviceId.setOnClickListener {
            val id = DeviceId.id(this)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("device id", id))
            Toast.makeText(this, "Device ID copied", Toast.LENGTH_SHORT).show()
        }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("Close the app? The guard will keep running.")
                    .setPositiveButton(R.string.yes) { _, _ -> finish() }
                    .setNegativeButton(R.string.no, null)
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
        // AUDIT FIX (W3): Vivo kills the monitor service when the app is
        // swiped away. If the guard was on, restart the monitor every
        // time the app opens, so the hotspot watch is never silently dead.
        if (Prefs.guardEnabled) ensureMonitorRunning()
        // Device Owner mode (v1.0.6): if the protection is on, the
        // tethering restriction survives reboots — re-applying it here
        // costs nothing and repairs it if it was ever cleared.
        if (DeviceOwnerHelper.isDeviceOwner(this) && DeviceOwnerHelper.isProtectionOn(this)) DeviceOwnerHelper.applyRestriction(this)
        refresh()
    }

    /** Start the monitor service (silently) if the guard is on. */
    private fun ensureMonitorRunning() {
        try {
            val svc = Intent(this, GuardMonitorService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc)
            else startService(svc)
        } catch (e: Exception) {
        }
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
            GuardMonitorService.lastState == GuardMonitorService.STATE_BLOCKED_QUOTA ->
                getString(R.string.state_blocked_quota)
            GuardMonitorService.lastState == GuardMonitorService.STATE_BLOCKED_HOTSPOT ->
                getString(R.string.state_blocked_hotspot)
            GuardMonitorService.lastState == GuardMonitorService.STATE_HOTSPOT_NOACCESS ->
                getString(R.string.state_hotspot_noaccess)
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

        tvUsed.text = formatBytesShort(used)
        tvRemaining.text = formatBytesShort(remaining)
        tvDaysLeft.text = daysLeft.toString()
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        tvQuota.text = if (daily) "Daily limit: " + formatGbShort(Prefs.dailyLimitGb) + " — renews at midnight"
            else "Monthly limit: " + formatGbShort(Prefs.quotaGb) + " — cycle: " + df.format(java.util.Date(Prefs.cycleStartMs))

        tvDeviceId.text = DeviceId.id(this)

        btnGuard.text = if (Prefs.guardEnabled) getString(R.string.guard_off) else getString(R.string.guard_on)
        // Premium UI (v1.1.0): the guard button is green when the guard
        // is off (tap to turn it on) and red while the guard is on (tap
        // to turn it off) — the state is unmistakable at a glance.
        btnGuard.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (Prefs.guardEnabled) R.color.red else R.color.green)
        )
    }

    /** Permission row status (v1.1.0): green check when granted, amber "Action needed" when not. */
    private fun setPermStatus(tv: TextView, granted: Boolean) {
        tv.text = if (granted) getString(R.string.perm_done) else getString(R.string.perm_needed)
        tv.setTextColor(getColor(if (granted) R.color.green_dark else R.color.amber_dark))
    }

    // ------------------------------------------------------------------
    // Top menu (v1.1.1): the functions live in the three-line menu, in
    // this order — Permissions, Settings, Hide App Icon, How It Works.
    // The main screen shows only status + guard, so it never scrolls.
    // ------------------------------------------------------------------

    private fun showMainMenu() {
        val menu = PopupMenu(this, btnMenu)
        menu.menu.add(0, 1, 1, R.string.permissions_title)
        menu.menu.add(0, 2, 2, R.string.menu_settings)
        menu.menu.add(0, 3, 3, R.string.hide_icon)
        menu.menu.add(0, 4, 4, R.string.how_title)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showPermissionsDialog()
                2 -> askPinThen { showSettingsDialog() }
                3 -> askPinThen { confirmHideIcon() }
                4 -> showHowDialog()
            }
            true
        }
        menu.show()
    }

    /** The 4 permission rows, as a dialog (tap a row to grant it). */
    private fun showPermissionsDialog() {
        val density = resources.displayMetrics.density
        val iconSize = (24 * density).toInt()
        val rowPad = (10 * density).toInt()
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)

        fun addPermRow(iconRes: Int, labelRes: Int, granted: Boolean, onTap: () -> Unit) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.setPadding(0, rowPad, 0, rowPad)
            val icon = ImageView(this)
            icon.setImageResource(iconRes)
            row.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))
            val label = TextView(this)
            label.text = getString(labelRes)
            label.textSize = 16f
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.marginStart = (14 * density).toInt()
            row.addView(label, lp)
            val status = TextView(this)
            status.textSize = 13f
            status.setTypeface(null, android.graphics.Typeface.BOLD)
            setPermStatus(status, granted)
            row.addView(status)
            row.setOnClickListener { onTap() }
            layout.addView(row)
        }

        addPermRow(R.drawable.ic_usage, R.string.grant_usage, DataUsageHelper.hasUsageAccess(this)) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            Toast.makeText(this, "Turn on Usage access for Data Guard Pro", Toast.LENGTH_LONG).show()
        }
        addPermRow(R.drawable.ic_vpn, R.string.grant_vpn, VpnService.prepare(this) == null) {
            requestVpnPermission()
        }
        addPermRow(R.drawable.ic_battery, R.string.grant_battery, isIgnoringBatteryOpt()) {
            requestBatteryOpt()
        }
        addPermRow(R.drawable.ic_hotspot, R.string.hotspot_guard, HotspotGuardService.isEnabled(this)) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, getString(R.string.hotspot_guard_toast), Toast.LENGTH_LONG).show()
        }

        val scroll = android.widget.ScrollView(this)
        scroll.addView(layout)
        AlertDialog.Builder(this)
            .setTitle(R.string.permissions_title)
            .setView(scroll)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    /** The 5 How-It-Works steps, as a dialog. */
    private fun showHowDialog() {
        val text = TextView(this)
        text.textSize = 15f
        text.setLineSpacing(0f, 1.35f)
        text.setPadding(48, 24, 48, 24)
        text.text = "1. " + getString(R.string.how_step_1) +
            "\n\n2. " + getString(R.string.how_step_2) +
            "\n\n3. " + getString(R.string.how_step_3) +
            "\n\n4. " + getString(R.string.how_step_4) +
            "\n\n5. " + getString(R.string.how_step_5)
        val scroll = android.widget.ScrollView(this)
        scroll.addView(text)
        AlertDialog.Builder(this)
            .setTitle(R.string.how_title)
            .setView(scroll)
            .setPositiveButton(R.string.ok, null)
            .show()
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
        if (total < 0) return "Speed: ?"
        if (lastSpeedBytes < 0 || lastSpeedTime == 0L || now <= lastSpeedTime) {
            lastSpeedBytes = total
            lastSpeedTime = now
            return "Speed: 0 KB/s"
        }
        val dt = (now - lastSpeedTime) / 1000.0
        val db = total - lastSpeedBytes
        lastSpeedBytes = total
        lastSpeedTime = now
        if (db < 0) return "Speed: 0 KB/s"
        val kbps = db / dt / 1024.0
        return if (kbps >= 1024) "Speed: " + String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
        else "Speed: " + kbps.toInt() + " KB/s"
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
        if (!DataUsageHelper.hasUsageAccess(this)) {
            Toast.makeText(this, "Allow Usage access first", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            return
        }
        // AUDIT FIX (W8): the VPN permission is only needed for the
        // quota block — it must not stop the guard (and with it the
        // hotspot block) from turning on. The quota block will prompt
        // for it when it is actually needed.
        setGuard(true)
    }

    private fun setGuard(on: Boolean) {
        Prefs.guardEnabled = on
        val svc = Intent(this, GuardMonitorService::class.java)
        try {
            if (on) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc)
                else startService(svc)
                Toast.makeText(this, "Guard turned ON", Toast.LENGTH_SHORT).show()
            } else {
                stopService(svc)
                stopService(Intent(this, GuardVpnService::class.java))
                Toast.makeText(this, "Guard turned OFF", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Service could not start", Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    private fun requestVpnPermission() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnLauncher.launch(intent)
        } else {
            Toast.makeText(this, "VPN permission already granted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestBatteryOpt() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Settings could not be opened", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------
    // PIN
    // ------------------------------------------------------------------

    private fun askPinThen(action: () -> Unit) {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        input.hint = "PIN"
        AlertDialog.Builder(this)
            .setTitle(R.string.pin_title)
            .setMessage(R.string.pin_default_hint)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                if (input.text.toString() == Prefs.pin) action()
                else Toast.makeText(this, R.string.pin_wrong, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Have a reset code") { _, _ -> showPinResetDialog() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showPinResetDialog() {
        val input = EditText(this)
        input.hint = getString(R.string.pin_reset_hint)
        AlertDialog.Builder(this)
            .setTitle(R.string.pin_reset_title)
            .setMessage(R.string.pin_reset_msg)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val code = input.text.toString().trim()
                val used = getSharedPreferences("dataguard_pinreset", Context.MODE_PRIVATE)
                val r = LicenseVerifier.verifyPinReset(code, DeviceId.id(this))
                if (!r.valid) {
                    Toast.makeText(this, getString(R.string.pin_reset_wrong) + ": " + r.reason, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (used.getBoolean(r.nonce, false)) {
                    Toast.makeText(this, R.string.pin_reset_used, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                used.edit().putBoolean(r.nonce, true).apply()
                Prefs.pin = "1234"
                Toast.makeText(this, R.string.pin_reset_done, Toast.LENGTH_LONG).show()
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
        // The dialog is tall (limits + date + PIN + Device Owner button): wrap it
        // in a ScrollView so the bottom button stays reachable on small screens.
        val scroll = android.widget.ScrollView(this)
        scroll.addView(layout)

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

        val (quotaInput, quotaUnitBtn) = addLimitRow("Monthly limit", Prefs.quotaGb, false)

        val dailyCheck = android.widget.CheckBox(this)
        dailyCheck.text = "Apply a daily limit (renews at midnight)"
        dailyCheck.isChecked = Prefs.dailyMode
        layout.addView(dailyCheck)

        val (dailyInput, dailyUnitBtn) = addLimitRow("Daily limit — set it yourself", Prefs.dailyLimitGb, true)

        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dateInput = EditText(this)
        dateInput.setText(df.format(java.util.Date(Prefs.cycleStartMs)))
        dateInput.hint = "Cycle start date (yyyy-MM-dd)"
        layout.addView(dateInput)

        val pinInput = EditText(this)
        pinInput.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        pinInput.hint = "New PIN (leave empty to keep the current one)"
        layout.addView(pinInput)

        // Device Owner protection (v1.0.6, PIN-protected): the permanent
        // fix — hotspot can never be switched on, icon hidden by the
        // system, app cannot be uninstalled. Needs the laptop setup.
        val doBtn = Button(this)
        doBtn.text = when {
            !DeviceOwnerHelper.isDeviceOwner(this) -> getString(R.string.device_owner_setup)
            DeviceOwnerHelper.isProtectionOn(this) -> getString(R.string.device_owner_on)
            else -> getString(R.string.device_owner_off)
        }
        layout.addView(doBtn)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.settings)
            .setView(scroll)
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
                    Toast.makeText(this, R.string.pin_changed, Toast.LENGTH_SHORT).show()
                }
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        doBtn.setOnClickListener {
            dialog.dismiss()
            onDeviceOwnerButton()
        }
        dialog.show()
    }

    /** Hide the launcher icon (PIN-protected: only reachable from the main screen). */
    private fun confirmHideIcon() {
        AlertDialog.Builder(this)
            .setTitle("Hide App Icon?")
            .setMessage("The app icon will disappear from the launcher, but the guard will keep running.\n\nTo bring it back, dial this code in the dialer:\n*#*#786#*#*\n\nIf the icon is still visible, restart the phone once.")
            .setPositiveButton("Hide") { _, _ -> hideAppIcon() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Device Owner button (PIN-protected, from Settings). */
    private fun onDeviceOwnerButton() {
        if (!DeviceOwnerHelper.isDeviceOwner(this)) {
            AlertDialog.Builder(this)
                .setTitle("Device Owner Protection")
                .setMessage("This phone is not set up as Device Owner yet. One-time laptop setup (USB):\n\n1. Remove Google accounts from this phone.\n2. Install Data Guard Pro.\n3. On the laptop run:\nadb shell dpm set-device-owner pk.techtonic.dataguard/.DeviceOwnerReceiver\n4. Re-add the Google accounts.\n\nAfter that, this button applies the protection: the hotspot can never be switched on, the icon is hidden by the system, and the app cannot be uninstalled. A factory reset removes the Device Owner.")
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        if (DeviceOwnerHelper.isProtectionOn(this)) {
            AlertDialog.Builder(this)
                .setTitle("Remove Device Owner Protection?")
                .setMessage("The hotspot restriction will be removed and the icon will come back. The guard will keep running, but the hotspot auto-off (Accessibility) will be the only protection again.")
                .setPositiveButton("Remove") { _, _ ->
                    DeviceOwnerHelper.removeRestriction(this)
                    DeviceOwnerHelper.unhideApp(this)
                    Toast.makeText(this, "Device Owner Protection removed", Toast.LENGTH_LONG).show()
                    refresh()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Apply Device Owner Protection?")
                .setMessage("The hotspot will be blocked entirely — it can never be switched on from this phone. The app icon will be hidden by the system. The app cannot be uninstalled from Settings.\n\nTo bring the icon back, dial *#*#786#*#*.")
                .setPositiveButton("Apply") { _, _ ->
                    if (DeviceOwnerHelper.applyRestriction(this)) {
                        DeviceOwnerHelper.hideApp(this)
                        Toast.makeText(this, "Device Owner Protection applied — hotspot blocked, icon hidden", Toast.LENGTH_LONG).show()
                        finish()
                    } else {
                        Toast.makeText(this, "Protection could not be applied", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /**
     * Hide the launcher icon (PIN-protected).
     *
     * Without Device Owner: the icon is hidden by disabling BOTH
     * the LAUNCHER ALIAS and the activity itself (v1.0.7): disabling
     * only one left the icon cached in Vivo's app drawer (v1.0.4
     * activity-only, v1.0.5 alias-only — both stayed visible). With
     * both disabled the launcher has no enabled icon left to show.
     * The guard keeps running; the secret code re-enables both.
     * With Device Owner (v1.0.6): the app is hidden at system level
     * instead — the launcher cache cannot keep it visible.
     */
    private fun hideAppIcon() {
        // v1.1.1: remember the hidden state — BootReceiver re-applies
        // the hide after a restart, so the icon stays gone.
        Prefs.isHidden = true
        if (DeviceOwnerHelper.isDeviceOwner(this)) {
            if (DeviceOwnerHelper.hideApp(this)) {
                Toast.makeText(this, "Icon hidden — dial *#*#786#*#* to bring it back", Toast.LENGTH_LONG).show()
                finish()
            } else {
                Toast.makeText(this, "Icon could not be hidden", Toast.LENGTH_LONG).show()
            }
            return
        }
        try {
            val pm = packageManager
            // Stronger hide (v1.0.7): disable BOTH the launcher alias
            // and the activity, so the launcher has no enabled icon
            // left to show at all. The guard keeps running; the
            // secret code re-enables both.
            val alias = ComponentName(packageName, "$packageName.LauncherAlias")
            pm.setComponentEnabledSetting(
                alias,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            val activity = ComponentName(this, MainActivity::class.java)
            pm.setComponentEnabledSetting(
                activity,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            Toast.makeText(this, "Icon hidden — dial *#*#786#*#* to bring it back", Toast.LENGTH_LONG).show()
            finish()
        } catch (e: Exception) {
            Toast.makeText(this, "Icon could not be hidden", Toast.LENGTH_LONG).show()
        }
    }
}
