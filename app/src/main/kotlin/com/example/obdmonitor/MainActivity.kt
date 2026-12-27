package com.example.obdmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var tv: TextView
    private val prefs by lazy { getSharedPreferences("obd", MODE_PRIVATE) }
    private val tick = object : Runnable { override fun run() { tv.text = report(); h.postDelayed(this, 1000) } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        fun btn(t: String, f: () -> Unit) { box.addView(Button(this).apply { text = t; setOnClickListener { f() } }) }
        btn("1. Choose adapter") { choose() }
        btn("2. Start monitoring") { if (perms()) startForegroundService(Intent(this, ObdService::class.java)) }
        btn("Stop") { stopService(Intent(this, ObdService::class.java)) }
        btn("Allow background running") { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        btn("Floating status on/off") { overlayToggle() }
        btn("Fast mode on/off (next connect)") { val v = !prefs.getBoolean("fast", true); prefs.edit().putBoolean("fast", v).apply(); toast("Fast mode " + if (v) "on" else "off") }
        btn("Auto re-enable Bluetooth on/off") { val v = !prefs.getBoolean("autoBt", true); prefs.edit().putBoolean("autoBt", v).apply(); toast("Auto re-enable Bluetooth " + if (v) "on" else "off") }
        btn("Save logs to Downloads") { exportLogs() }
        tv = TextView(this).apply { textSize = 16f; typeface = Typeface.MONOSPACE }
        box.addView(tv)
        setContentView(ScrollView(this).apply { addView(box) })
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun perms(): Boolean {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) { need += Manifest.permission.BLUETOOTH_CONNECT; need += Manifest.permission.BLUETOOTH_SCAN } else need += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); toast("Allow the permissions, then tap again"); return false }
        return true
    }

    private fun overlayToggle() {
        if (!Settings.canDrawOverlays(this)) { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); return }
        val v = !prefs.getBoolean("overlay", false); prefs.edit().putBoolean("overlay", v).apply(); toast("Floating status " + if (v) "on" else "off")
    }

    private fun choose() {
        if (!perms()) return
        val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (!ad.isEnabled) { toast("Turn Bluetooth on"); return }
        val bonded = ad.bondedDevices.toList()
        val items = bonded.map { "Paired: ${it.name ?: "(no name)"}  ${it.address}" } + "Scan for unpaired BLE adapters"
        AlertDialog.Builder(this).setTitle("Pick the OBD adapter").setItems(items.toTypedArray()) { _, i ->
            if (i < bonded.size) {
                prefs.edit().putString("addr", bonded[i].address).putString("name", bonded[i].name ?: "").putString("mode", "classic").apply()
                toast("Saved: classic Bluetooth, like Torque")
            } else scanBle(ad)
        }.show()
    }

    private fun scanBle(ad: android.bluetooth.BluetoothAdapter) {
        val found = LinkedHashMap<String, String>(); val sc = ad.bluetoothLeScanner
        val cb = object : ScanCallback() { override fun onScanResult(type: Int, r: ScanResult) { found[r.device.address] = r.device.name ?: "(no name)" } }
        sc.startScan(cb); toast("Scanning for 6 seconds")
        h.postDelayed({
            sc.stopScan(cb)
            val addrs = found.keys.toList()
            AlertDialog.Builder(this).setTitle("BLE adapters found").setItems(addrs.map { "${found[it]}  $it" }.toTypedArray()) { _, i ->
                prefs.edit().putString("addr", addrs[i]).putString("name", found[addrs[i]]).putString("mode", "ble").apply()
            }.show()
        }, 6000)
    }

    private fun exportLogs() {
        if (Build.VERSION.SDK_INT < 29) { toast("Needs Android 10 or newer"); return }
        var n = 0
        java.io.File(getExternalFilesDir(null), "logs").listFiles()?.filter { it.length() > 0 }?.forEach { f ->
            val v = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/obd-monitor")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
            if (uri != null) { contentResolver.openOutputStream(uri)?.use { o -> f.inputStream().use { it.copyTo(o) } }; n++ }
        }
        toast("Copied $n log file(s) to Download/obd-monitor")
    }

    private fun report(): String {
        val s = Stat; val now = System.currentTimeMillis()
        val up = if (s.startedAt > 0 && s.state != "Stopped") (now - s.startedAt) / 1000 else 0
        val age = if (s.lastOkAt > 0) (now - s.lastOkAt) / 1000.0 else -1.0
        return buildString {
            append("OBD Monitor v0.7\nState: ${s.state}\nAdapter: ${prefs.getString("name", "none chosen")} (${prefs.getString("mode", "ble")})  ${s.adapter}\nProtocol: ${s.protocol}   PIDs: ${s.pids}   Auto BT: ${if (prefs.getBoolean("autoBt", true)) "on" else "off"}\n")
            append("Service up: ${up / 60} min ${up % 60} s   unexpected restarts: ${s.restarts}\n")
            append("Reads per second: ${"%.1f".format(s.rate)}   avg reply: ${s.avgMs} ms\n")
            append("Requests: ${s.req}   failed: ${s.fail}\nLink drops: ${s.drops}   longest gap: ${"%.1f".format(s.maxGap / 1000.0)} s   last outage: ${"%.1f".format(s.lastOutage)} s\n")
            append("Last good reply: ${if (age < 0) "never" else "%.0f s ago".format(age)}\nLast error: ${s.lastError}\n\n")
            s.values.toSortedMap().forEach { (k, v) -> append("$k: $v\n") }
            append("\nLog: ${s.logPath}")
        }
    }
}
