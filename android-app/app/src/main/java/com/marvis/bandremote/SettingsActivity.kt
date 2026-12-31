package com.marvis.bandremote

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.marvis.bandremote.databinding.ActivitySettingsBinding
import com.marvis.bandremote.service.RemoteAccessibilityService
import com.marvis.bandremote.ui.FloatingStatusWindow
import com.marvis.bandremote.util.Prefs

class SettingsActivity : AppCompatActivity() {

    companion object {
        private const val REQ_BT_PERMISSION = 1001
    }

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: Prefs

    private var suppressTransportCallback = false
    private var suppressSwitchCallback = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = App.instance.prefs

        setupAccessibilitySection()
        setupTransportSection()
        setupSwitchSection()
        setupShortcutSection()

        requestBluetoothPermissionIfNeeded()
    }

    private fun requestBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val needed = listOf(
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_BT_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT_PERMISSION) {
            App.instance.ensureTransportStarted()
            refreshStates()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStates()
    }

    private fun setupAccessibilitySection() {
        binding.btnOpenA11y.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "Unable to open Accessibility settings", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnOverlayPermission.setOnClickListener {
            if (FloatingStatusWindow.canDraw(this)) {
                Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
    }

    private fun setupTransportSection() {
        binding.rgTransport.setOnCheckedChangeListener { _, checkedId ->
            if (suppressTransportCallback) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.rb_ble -> Prefs.TRANSPORT_BLE
                R.id.rb_interconnect -> Prefs.TRANSPORT_INTERCONNECT
                else -> Prefs.TRANSPORT_MOCK
            }
            App.instance.switchTransport(mode)
            refreshStates()
            val label = when (mode) {
                Prefs.TRANSPORT_BLE -> "Direct BLE"
                Prefs.TRANSPORT_INTERCONNECT -> "Xiaomi Interconnect"
                else -> "Mock Mode"
            }
            Toast.makeText(this, "Switched channel: $label", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupSwitchSection() {
        binding.swMouseMode.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            prefs.mouseMode = checked
            val svc = RemoteAccessibilityService.instance
            if (svc == null) {
                Toast.makeText(this, "Saved; takes effect once Accessibility is enabled", Toast.LENGTH_SHORT).show()
            } else {
                val ok = svc.setMouseMode(checked)
                if (checked && !ok) {
                    Toast.makeText(
                        this,
                        "Cursor failed: grant \"Display over other apps\" permission first",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        binding.swAutoStart.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            prefs.autoStart = checked
        }
        binding.swFloatWindow.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            prefs.floatingWindow = checked
            if (checked) {
                FloatingStatusWindow.show(this)
            } else {
                FloatingStatusWindow.hide()
            }
        }
        binding.swDragMode.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            prefs.dragMode = if (checked) Prefs.DRAG_MODE_TRUE_DRAG else Prefs.DRAG_MODE_LEGACY
            if (checked && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                Toast.makeText(this, "Android < 8.0 detected; falling back to 600ms linear drag", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setupShortcutSection() {
        binding.btnPickApp.setOnClickListener { showAppPicker() }
        binding.btnClearApp.setOnClickListener {
            prefs.shortcutPackage = ""
            refreshStates()
        }
    }

    private fun showAppPicker() {
        val pm = packageManager
        val apps = try {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .sortedBy { pm.getApplicationLabel(it).toString() }
        } catch (e: Exception) {
            emptyList()
        }
        if (apps.isEmpty()) {
            Toast.makeText(this, "No launchable apps found", Toast.LENGTH_LONG).show()
            return
        }
        val labels = apps.map {
            pm.getApplicationLabel(it).toString() + "\n" + it.packageName
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.label_pick_app)
            .setItems(labels) { _, which ->
                val pkg = apps[which].packageName
                prefs.shortcutPackage = pkg
                refreshStates()
                Toast.makeText(this, "Shortcut app set: $pkg", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshStates() {
        val a11yOn = RemoteAccessibilityService.isRunning()
        binding.tvA11ySummary.text = if (a11yOn) "Accessibility: Enabled" else "Accessibility: Disabled (Required)"
        binding.tvOverlaySummary.text =
            if (FloatingStatusWindow.canDraw(this)) "Overlay Permission: Granted" else "Overlay Permission: Not Granted (Optional)"

        suppressTransportCallback = true
        try {
            when (prefs.transportMode) {
                Prefs.TRANSPORT_BLE -> binding.rgTransport.check(R.id.rb_ble)
                Prefs.TRANSPORT_INTERCONNECT -> binding.rgTransport.check(R.id.rb_interconnect)
                else -> binding.rgTransport.check(R.id.rb_mock)
            }
        } finally {
            suppressTransportCallback = false
        }

        suppressSwitchCallback = true
        try {
            binding.swMouseMode.isChecked = prefs.mouseMode
            binding.swAutoStart.isChecked = prefs.autoStart
            binding.swFloatWindow.isChecked = prefs.floatingWindow
            binding.swDragMode.isChecked = prefs.dragMode == Prefs.DRAG_MODE_TRUE_DRAG
        } finally {
            suppressSwitchCallback = false
        }

        binding.tvShortcutPkg.text = if (prefs.shortcutPackage.isEmpty()) {
            "Not Set"
        } else {
            prefs.shortcutPackage
        }
    }
}
