package com.marvis.bandremote

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.marvis.bandremote.command.CommandDispatcher
import com.marvis.bandremote.databinding.ActivityMainBinding
import com.marvis.bandremote.service.KeepAliveService
import com.marvis.bandremote.service.RemoteAccessibilityService
import com.marvis.bandremote.transport.LinkState
import com.marvis.bandremote.transport.MockTransport
import com.marvis.bandremote.ui.FloatingStatusWindow
import com.marvis.bandremote.util.Prefs

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_BT_PERMISSION = 1001
    }

    private lateinit var binding: ActivityMainBinding
    private val main = Handler(Looper.getMainLooper())

    private val statusCallback = object : CommandDispatcher.StatusCallback {
        override fun onLinkState(state: LinkState, detail: String) = refresh()

        override fun onCommand(cmdText: String, ok: Boolean) = refresh()
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnA11y.setOnClickListener { openAccessibilitySettings() }
        binding.btnReconnect.setOnClickListener { reconnectLink() }
        binding.btnTrace.setOnClickListener { showLinkTrace() }
        binding.btnToggleService.setOnClickListener { toggleKeepAlive() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnMock.setOnClickListener { injectMockCommand() }
        binding.btnOverlay.setOnClickListener { requestOverlayPermission() }

        requestBluetoothPermissionIfNeeded()
    }

    private fun reconnectLink() {
        val mode = Prefs(this).transportMode
        Toast.makeText(this, "Reconnecting ($mode)...", Toast.LENGTH_SHORT).show()
        try {
            App.instance.switchTransport(mode)
        } catch (e: Exception) {
            Toast.makeText(this, "Reconnect failed: " + e.message, Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    private fun showLinkTrace() {
        val trace = Prefs(this).linkTrace.takeIf { it.isNotBlank() } ?: "(No logs yet)"
        val tv = android.widget.TextView(this).apply {
            text = trace
            setTextIsSelectable(true)
            textSize = 12f
            setPadding(48, 32, 48, 32)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Link Trace (Last 60 Events)")
            .setView(scroll)
            .setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("link_trace", trace))
                Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun requestBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val needed = listOf(
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN
        ).filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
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
            refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        App.instance.dispatcher.addStatusCallback(statusCallback)
        main.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(ticker)
        App.instance.dispatcher.removeStatusCallback(statusCallback)
    }

    private fun refresh() {
        val app = App.instance
        val link = app.transport.state()
        val a11y = RemoteAccessibilityService.isRunning()

        binding.tvLinkState.text = getString(R.string.label_link_state) + ": " +
            link.label + " (" + app.transport.name + ")"

        binding.tvA11yState.text = getString(R.string.label_a11y_state) + ": " +
            (if (a11y) "Enabled" else "Disabled") + " [" + RemoteAccessibilityService.instanceTag() + "]"

        binding.tvLinkDetail.text = Prefs(this).linkDetail

        binding.tvLastCmd.text = getString(R.string.label_last_cmd) + ": " +
            app.dispatcher.lastCommandText

        binding.btnToggleService.text =
            if (KeepAliveService.running) getString(R.string.btn_stop_service)
            else getString(R.string.btn_start_service)
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, R.string.toast_enable_a11y, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot open Accessibility settings: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun requestOverlayPermission() {
        if (FloatingStatusWindow.canDraw(this)) {
            Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    private fun toggleKeepAlive() {
        if (KeepAliveService.running) {
            KeepAliveService.stop(this)
            Toast.makeText(this, "Keep-Alive service stopped", Toast.LENGTH_SHORT).show()
        } else {
            KeepAliveService.start(this)
            Toast.makeText(this, "Keep-Alive service started", Toast.LENGTH_SHORT).show()
        }
        main.postDelayed({ refresh() }, 300L)
    }

    private fun injectMockCommand() {
        if (App.instance.transport.name != "MOCK") {
            Toast.makeText(this, "Switch transport to Mock Mode in Settings first", Toast.LENGTH_LONG).show()
            return
        }
        MockTransport.inject("SWIPE_UP")
        Toast.makeText(this, "Injected mock command: Swipe Up", Toast.LENGTH_SHORT).show()
    }
}
