package com.example.obdmonitor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Live numbers shared with the screen. */
object Stat {
    @Volatile var state = "Stopped"; @Volatile var adapter = "--"; @Volatile var protocol = "--"; @Volatile var pids = 0
    @Volatile var req = 0L; @Volatile var ok = 0L; @Volatile var fail = 0L; @Volatile var drops = 0; @Volatile var restarts = 0
    @Volatile var rate = 0.0; @Volatile var avgMs = 0L; @Volatile var maxGap = 0L; @Volatile var lastOkAt = 0L
    @Volatile var startedAt = 0L; @Volatile var lastError = ""; @Volatile var logPath = ""; @Volatile var lastOutage = 0.0
    @Volatile var marks = 0; @Volatile var paused = false
    val values = ConcurrentHashMap<String, String>()
}

class D(val name: String, val f: (IntArray) -> String)
class Task(val pid: String, val every: Long, var next: Long = 0)

@SuppressLint("MissingPermission")
class ObdService : Service() {
    @Volatile private var running = false
    @Volatile private var linkUp = false
    @Volatile private var lastMs = 0L
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var ready = CountDownLatch(1)
    private var sock: BluetoothSocket? = null
    @Volatile private var sockOut: java.io.OutputStream? = null
    private val SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val wake = java.util.concurrent.Semaphore(0)
    private var knownPids: Set<String> = emptySet()
    private var downAt = 0L
    @Volatile private var wasConnected = false
    @Volatile private var btOn = true
    private var lastEnable = 0L
    private var sessionStart = 0L
    private var flap = 0
    private var badConnects = 0
    private var failStreak = 0
    // Logs every Bluetooth connect/disconnect (adapter, iPhone, ...) so a drop can be matched with what caused it.
    private val btEvents = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d: BluetoothDevice? = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            event("bt ${i.action?.substringAfter("android.")} ${d?.name ?: ""} ${d?.address ?: ""} state=${i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)} p=${i.getIntExtra("android.bluetooth.profile.extra.STATE", -1)} ws=${i.getIntExtra("wifi_state", -1)}")
            val st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
            if (st == BluetoothAdapter.STATE_OFF) { btOn = false; if (running && prefs.getBoolean("autoBt", true)) ui.postDelayed({ tryEnable() }, 1500) }   // switch the radio back on, as Torque seems to
            if (st == BluetoothAdapter.STATE_ON) btOn = true
            if (st == BluetoothAdapter.STATE_ON || (i.action == BluetoothDevice.ACTION_ACL_CONNECTED && d?.address == prefs.getString("addr", null))) wake.release()   // reconnect right away
        }
    }
    companion object { const val ACT_MARK = "com.example.obdmonitor.MARK"; const val ACT_PAUSE = "com.example.obdmonitor.PAUSE" }
    private val cmdRx = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { if (i.action == ACT_MARK) mark() else if (i.action == ACT_PAUSE) togglePause() } }
    private fun mark() { Stat.marks++; event("MARK sound glitch #${Stat.marks}"); snap() }
    private fun togglePause() { Stat.paused = !Stat.paused; event(if (Stat.paused) "polling PAUSED (test)" else "polling RESUMED") }
    private var lastCpu = 0L; private var lastCpuAt = 0L
    /** One line of system state: what else could be disturbing the sound (CPU, memory, heat, Wi-Fi link, audio state). */
    private fun snap() {
        try {
            val now = android.os.SystemClock.elapsedRealtime(); val cpu = android.os.Process.getElapsedCpuTime()
            val pct = if (lastCpuAt == 0L) 0.0 else (cpu - lastCpu) * 100.0 / (now - lastCpuAt).coerceAtLeast(1)
            lastCpu = cpu; lastCpuAt = now
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            val wi = (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo
            val wifi = if (wi == null || wi.networkId == -1) "off" else "${wi.rssi}dBm/${wi.frequency}MHz/${wi.linkSpeed}Mbps"
            val thermal = if (android.os.Build.VERSION.SDK_INT >= 29) (getSystemService(POWER_SERVICE) as PowerManager).currentThermalStatus else -1
            val mi = android.app.ActivityManager.MemoryInfo().also { (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it) }
            val load = try { File("/proc/loadavg").readText().split(" ").take(3).joinToString("/") } catch (e: Exception) { "n/a" }
            event("snap appcpu=${"%.1f".format(pct)}% audiomode=${am.mode} music=${am.isMusicActive} wifi=$wifi thermal=$thermal freemem=${mi.availMem / 1048576}MB low=${mi.lowMemory} load=$load paused=${Stat.paused}")
        } catch (e: Exception) { event("snap error ${e.javaClass.simpleName}") }
    }
    private val replies = LinkedBlockingQueue<String>()
    private val buf = StringBuilder()
    private val okTimes = ConcurrentLinkedQueue<Long>()
    private var log: BufferedWriter? = null
    private var wl: PowerManager.WakeLock? = null
    private var overlay: TextView? = null
    private var overlayPos = -1
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("obd", MODE_PRIVATE) }

    private val dec = mapOf(
        "03" to D("Fuel loop") { when (it[0]) { 1 -> "open (cold)"; 2 -> "closed"; 4 -> "open (load)"; else -> "other" } },
        "04" to D("Load") { "%.0f %%".format(it[0] * 100 / 255.0) },
        "05" to D("Coolant") { "${it[0] - 40} C" },
        "06" to D("STFT") { "%.1f %%".format(it[0] * 100 / 128.0 - 100) },
        "07" to D("LTFT") { "%.1f %%".format(it[0] * 100 / 128.0 - 100) },
        "0C" to D("RPM") { "${(it[0] * 256 + it[1]) / 4}" },
        "0D" to D("Speed") { "${it[0]} km/h (${(it[0] * 0.621).toInt()} mph)" },
        "0E" to D("Timing") { "%.1f deg".format(it[0] / 2.0 - 64) },
        "0F" to D("IAT") { "${it[0] - 40} C" },
        "10" to D("MAF") { "%.2f g/s".format((it[0] * 256 + it[1]) / 100.0) },
        "11" to D("Throttle") { "%.0f %%".format(it[0] * 100 / 255.0) },
        "14" to D("O2 B1S1") { "%.3f V".format(it[0] / 200.0) },
        "15" to D("O2 B1S2") { "%.3f V".format(it[0] / 200.0) },
        "F8" to D("Gear") { Drivetrain.gearName(Drivetrain.gear(it[0])) + if (Drivetrain.locked(it[0])) " locked" else "" },
        "ED" to D("EGR temp") { "%.0f F".format(Drivetrain.egrF(it[0])) },
        "E4" to D("Extra E4") { "%02X".format(it[0]) },
        "E5" to D("Extra E5") { "%02X".format(it[0]) },
        "E8" to D("Extra E8") { "%02X".format(it[0]) },
        "F9" to D("Extra F9") { "%02X".format(it[0]) })

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (!running) start()
        return START_STICKY            // if the system kills the service, it restarts it
    }

    private fun start() {
        running = true
        if (!prefs.getBoolean("clean", true)) prefs.edit().putInt("restarts", prefs.getInt("restarts", 0) + 1).apply()
        prefs.edit().putBoolean("clean", false).apply()      // cleared only by a normal stop; if still false next start, we were killed
        Stat.restarts = prefs.getInt("restarts", 0); Stat.startedAt = System.currentTimeMillis(); Stat.state = "Starting"
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("obd", "OBD monitor", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, note("Starting"))
        wl = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obd:svc").also { it.acquire() }
        val dir = File(getExternalFilesDir(null), "logs").also { it.mkdirs() }
        val f = File(dir, "obd_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jsonl")
        log = f.bufferedWriter(); Stat.logPath = f.absolutePath
        event("service_start restarts=${Stat.restarts} mode=${prefs.getString("mode", "ble")}")
        btOn = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter.isEnabled
        Stat.paused = false; Stat.marks = 0
        Monitor.init(prefs); Monitor.logger = { logLine(it) }
        Tpms.load(prefs.getString("tpms", null))
        Tpms.logger = { logLine(it) }; Tpms.onSave = { prefs.edit().putString("tpms", it).apply() }; Tpms.onReading = { w, p -> Monitor.tireReading(w, p) }
        TpmsRadio.logger = { logLine(it) }; TpmsRadio.start()
        registerReceiver(btEvents, IntentFilter().apply { addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED); addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            for (a in listOf("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED", "android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED", "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED", "android.bluetooth.headset.profile.action.AUDIO_STATE_CHANGED", "android.net.wifi.WIFI_STATE_CHANGED", "android.net.wifi.STATE_CHANGE", "android.media.AUDIO_BECOMING_NOISY")) addAction(a) })
        registerReceiver(cmdRx, IntentFilter().apply { addAction(ACT_MARK); addAction(ACT_PAUSE) })
        ui.post { Ext.startGps(this) }
        Thread { loop() }.start()
        Thread { heartbeat() }.start()
    }

    private fun note(t: String): Notification = Notification.Builder(this, "obd").setContentTitle("OBD monitor").setContentText(t)
        .setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true)
        .addAction(android.R.drawable.ic_menu_mylocation, "Mark glitch", PendingIntent.getBroadcast(this, 1, Intent(ACT_MARK).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
        .addAction(android.R.drawable.ic_media_pause, if (Stat.paused) "Resume polling" else "Pause polling", PendingIntent.getBroadcast(this, 2, Intent(ACT_PAUSE).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()

    private fun logLine(s: String) { synchronized(this) { try { log?.write(s); log?.newLine() } catch (e: Exception) {} } }
    private fun event(n: String) = logLine("""{"t":${System.currentTimeMillis()},"ev":"${n.replace('"', ' ')}"}""")
    private fun clean(s: String?) = (s ?: "").replace(Regex("[\\r\\n>]+"), " ").trim()

    /* ---------- Bluetooth LE link ---------- */
    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); g.discoverServices() }
            else { linkUp = false; ready.countDown(); event("link_down status=$status") }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            var rx: BluetoothGattCharacteristic? = null; var wr: BluetoothGattCharacteristic? = null
            for (s in g.services) {
                var r: BluetoothGattCharacteristic? = null; var w: BluetoothGattCharacteristic? = null
                for (c in s.characteristics) {
                    val p = c.properties
                    if (r == null && (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) r = c
                    if (w == null && (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) w = c
                }
                if (r != null && w != null) { rx = r; wr = w; break }
            }
            if (rx == null || wr == null) { ready.countDown(); return }
            tx = wr
            g.setCharacteristicNotification(rx, true)
            val d = rx.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            d.value = if ((rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            g.writeDescriptor(d)
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { if (status == BluetoothGatt.GATT_SUCCESS) linkUp = true; ready.countDown() }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { feed(c.value) }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray) { feed(v) }
    }

    private fun feed(b: ByteArray) {
        synchronized(buf) {
            buf.append(String(b, Charsets.ISO_8859_1))
            val body = buf.toString().trimStart('>', ' ', '\r', '\n')       // ignore a stale prompt from the previous command
            if (body.isNotBlank() && body.trimEnd().endsWith('>')) { buf.setLength(0); replies.offer(body) }
        }
    }

    private fun send(cmd: String, ms: Long = 3000): String? {
        replies.clear(); synchronized(buf) { buf.setLength(0) }
        val so = sockOut
        if (so != null) {                                           // classic Bluetooth (SPP) link
            try { so.write((cmd + "\r").toByteArray()); so.flush() } catch (e: Exception) { linkUp = false; return null }
        } else {                                                    // BLE link
            val t = tx ?: return null; val g = gatt ?: return null
            t.writeType = if ((t.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            t.value = (cmd + "\r").toByteArray(); g.writeCharacteristic(t)
        }
        val t0 = System.nanoTime()
        val r = replies.poll(ms, TimeUnit.MILLISECONDS)
        lastMs = (System.nanoTime() - t0) / 1_000_000
        return r
    }

    private fun bytes(r: String?, pid: String): IntArray? {
        r ?: return null
        for (line in r.split('\r', '\n')) {
            val s = line.filter { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' }.uppercase()
            if (s.startsWith("41$pid")) return s.drop(4).chunked(2).filter { it.length == 2 }.map { it.toInt(16) }.toIntArray()
        }
        return null
    }

    /* ---------- connection and polling ---------- */
    private fun loop() {
        var wait = 1000L
        while (running) {
            val addr = prefs.getString("addr", null)
            if (addr == null) { Stat.state = "Choose an adapter first"; Thread.sleep(2000); continue }
            if (!btOn) { Stat.state = "Waiting: the unit's Bluetooth is off"; if (prefs.getBoolean("autoBt", true)) tryEnable(); wake.tryAcquire(2000, TimeUnit.MILLISECONDS); wake.drainPermits(); continue }
            try { connectOnce(addr); wait = 1000L } catch (e: Exception) { Stat.lastError = e.message ?: "error"; if (failStreak < 3 || failStreak % 10 == 0) event("error ${e.message} (try ${failStreak + 1})"); badConnects++; failStreak++ }
            if (wasConnected) {
                failStreak = 0
                downAt = System.currentTimeMillis(); wasConnected = false; wait = 1000L
                flap = if (downAt - sessionStart < 15000) flap + 1 else 0
                if (flap >= 3) { Stat.state = "Adapter busy or unstable (another app using it?)"; event("flapping"); Thread.sleep(8000); flap = 0 }   // do not fight another app for the adapter
            }
            linkUp = false; try { gatt?.close() } catch (e: Exception) {}; gatt = null
            try { sock?.close() } catch (e: Exception) {}; sock = null; sockOut = null
            if (running) {
                Stat.drops++; Stat.state = "Reconnecting"
                wake.tryAcquire(wait, TimeUnit.MILLISECONDS); wake.drainPermits()      // wakes early when Bluetooth or the adapter comes back
                wait = when { failStreak < 4 -> minOf(wait * 2, 5000L); failStreak < 12 -> 15000L; else -> 30000L }      // adapter unplugged or car off: retry slowly
            }
        }
    }

    private fun connectOnce(addr: String) {
        Stat.state = "Connecting"; ready = CountDownLatch(1); linkUp = false; tx = null; sockOut = null
        TransProbe.wanted = false      // a test asked for before a drop is not started by surprise later
        val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val dev = ad.getRemoteDevice(addr)
        if (prefs.getString("mode", "ble") == "classic") openClassic(ad, dev) else {
            gatt = dev.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE)
            if (!ready.await(20, TimeUnit.SECONDS) || !linkUp || tx == null) throw RuntimeException("no BLE serial service")
        }
        if (badConnects >= 1) { event("atz -> ${clean(send("ATZ", 3000))}"); Thread.sleep(700) }      // adapter may be hung after repeated failures: full reset
        Stat.adapter = clean(send("ATI", 2000))
        for (c in listOf("ATD", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP2")) event("init $c -> ${clean(send(c, 2000))}")      // 2 = J1850 VPW
        if (knownPids.isNotEmpty() && bytes(send("0100", 6000), "00") == null) knownPids = emptySet()      // wake the bus first; if the car is silent, do a full scan
        var sup = if (knownPids.isNotEmpty()) knownPids else scanPids()      // after a drop, reuse the known list so reading resumes quickly
        if (sup.isEmpty()) { send("ATSP0", 2000); send("0100", 15000); sup = scanPids() }
        if (sup.isEmpty()) throw RuntimeException("car did not answer (key on?)")
        knownPids = sup
        val fast = prefs.getBoolean("fast", true)
        if (fast) send("ATAT2", 2000)
        Stat.protocol = clean(send("ATDP", 2000)); Stat.pids = sup.size
        event("connected pids=${sup.size} fast=$fast")
        wasConnected = true; badConnects = 0; sessionStart = System.currentTimeMillis()
        if (downAt > 0) { Stat.lastOutage = (System.currentTimeMillis() - downAt) / 1000.0; event("outage_s=${Stat.lastOutage}"); if (Stat.lastOutage >= 2.0) Monitor.addEvent("Info", "Adapter reconnected after a ${Stat.lastOutage.toInt()} s gap"); downAt = 0 }
        pollLoop(sup, fast)
        if (linkUp) knownPids = emptySet()      // stopped for a reason other than a link drop: re-scan next time
    }

    // The unit turns Bluetooth off after the iPhone connects. Switch it back on (needs targetSdk 32 or lower).
    private fun tryEnable() {
        // Keep the radio on so the iPhone can always reconnect, but quietly: at most one try per 20 s, and one per minute once there has been no data for 3 min.
        val now = System.currentTimeMillis()
        val ref = if (Stat.lastOkAt > 0) Stat.lastOkAt else Stat.startedAt
        val gap = if (now - ref > 180000) 60000L else 20000L
        if (now - lastEnable < gap) return; lastEnable = now
        try { val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter; if (!ad.isEnabled) event("bt_enable result=${ad.enable()}") }
        catch (e: Exception) { event("bt_enable failed ${e.message}") }
    }

    private fun openClassic(ad: BluetoothAdapter, dev: BluetoothDevice) {
        ad.cancelDiscovery()
        var s: BluetoothSocket? = null; var err = ""
        for (m in 0..2) {
            try {
                val c = when (m) {
                    0 -> dev.createRfcommSocketToServiceRecord(SPP)
                    1 -> dev.createInsecureRfcommSocketToServiceRecord(SPP)
                    else -> dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket
                }
                c.connect(); s = c; break
            } catch (e: Exception) { err = e.message ?: "connect failed" }
        }
        if (s == null) throw RuntimeException("classic connect failed: $err (is the adapter paired in Bluetooth settings?)")
        sock = s; sockOut = s.outputStream; linkUp = true
        Thread {
            val inp = s.inputStream; val b = ByteArray(512)
            try { while (true) { val n = inp.read(b); if (n < 0) break; feed(b.copyOf(n)) } } catch (e: Exception) {}
            linkUp = false; event("classic_link_down")
        }.start()
    }

    private fun readCodes() {
        fun grab(mode: String, head: String): List<String>? {
            val r = send(mode, 4000) ?: return null
            val out = ArrayList<String>()
            for (line in r.split('\r', '\n')) {
                val s = line.filter { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' }.uppercase()
                if (!s.startsWith(head)) continue
                val d = s.drop(2); var i = 0
                while (i + 3 < d.length) {
                    val v = d.substring(i, i + 4).toInt(16)
                    if (v != 0) out.add("PCBU"[v shr 14].toString() + ((v shr 12) and 3) + (v and 0xFFF).toString(16).uppercase().padStart(3, '0'))
                    i += 4
                }
            }
            return out
        }
        val st = grab("03", "43"); val pe = grab("07", "47")
        if (st != null && pe != null) { event("codes stored=$st pending=$pe"); Monitor.setCodes(st, pe) }
    }

    private var recWas = false
    private var recStep = -2
    private var recNext = 0
    private val recValues = arrayOfNulls<String>(Recorder.PIDS.size)
    /** Notes in the log when a recording starts, moves to the next step and ends. */
    private fun recordState(now: Long) {
        if (Recorder.on && !recWas) { recWas = true; recStep = -2; recNext = 0; recValues.fill(null); event("rec_start guided=${Recorder.guided}") }
        if (Recorder.on) {
            val step = if (Recorder.guided) Recorder.stepAt(now - Recorder.startedAt) else -1
            if (Recorder.guided && step != recStep) { recStep = step; if (step >= 0) event("rec_step $step ${Recorder.STEPS[step]}") }
            if ((Recorder.guided && step < 0) || now - Recorder.startedAt > Recorder.MAX_MS) Recorder.on = false
        }
        if (!Recorder.on && recWas) {
            recWas = false; event("rec_end rounds=${Recorder.rounds}")
            Recorder.status = "Stopped at ${SimpleDateFormat("h:mm a", Locale.US).format(Date())} after ${Recorder.rounds} rounds. The log uploads by itself."
        }
    }
    /** One extra reading; after the last one, the whole set goes into the log as one line. */
    private fun recordOne(fast: Boolean) {
        val pid = Recorder.PIDS[recNext]
        val b = bytes(send("01" + pid + if (fast) "1" else "", 1500), pid)
        recValues[recNext] = b?.joinToString("") { "%02X".format(it) } ?: "-"
        recNext = (recNext + 1) % Recorder.PIDS.size
        if (recNext != 0) return
        Recorder.rounds++
        fun n(x: Double) = if (x.isNaN()) "-1" else "${x.toInt()}"
        val all = Recorder.PIDS.indices.joinToString(" ") { "${Recorder.PIDS[it]}=${recValues[it]}" }
        logLine("""{"t":${System.currentTimeMillis()},"ev":"rec","step":${if (Recorder.guided) recStep else -1},"coolF":${n(Monitor.coolantF)},"rpm":${n(Monitor.rpm)},"mph":${n(Monitor.mph)},"load":${n(Monitor.load)},"v":"$all"}""")
        if (!Recorder.guided) Recorder.status = "Recording: ${Recorder.rounds} rounds"
    }

    /** The transmission temperature test (see TransProbe). Runs in place of normal polling, parked only. */
    private fun probeTransmission(fast: Boolean) {
        var answers = 0; var refused = 0; var other = 0; var silent = 0; var done = 0; var lost = 0; var total = 256
        var why = ""; var b4: Int? = null; var direct = "not tried"
        var header = "686AF1"
        TransProbe.stop = false; TransProbe.running = true; TransProbe.status = "Starting"; Stat.state = "Transmission test"
        fun raw(r: String?) = clean(r).replace('"', ' ').replace('\\', ' ').take(200)
        // Normal readings between the test requests: keeps coolant warnings alive and stops the test if the truck moves.
        fun parked(): Boolean {
            send("ATSH686AF1", 2000); send("ATH0", 2000)
            var moving = true
            for (pid in listOf("0D", "0C", "05")) {
                val b = bytes(send("01$pid", 3000), pid) ?: continue
                Monitor.update(pid, b, System.currentTimeMillis())
                if (pid == "0D") moving = b[0] > 0
            }
            send("ATH1", 2000); send("ATSH$header", 2000)
            if (Monitor.coolantF.isNaN()) event("probe check moving=$moving") else event("probe check moving=$moving coolant=${Monitor.coolantF.toInt()}F rpm=${Monitor.rpm.toInt()}")
            return !moving
        }
        fun useHeader(h: String): Boolean {
            header = h
            val set = send("ATSH$h", 2000)
            if (set != null && set.contains("OK")) return true
            event("probe header $h -> ${raw(set)}"); why = "the adapter cannot address the computer"; return false
        }
        /** Asks numbers 00 to FF of one service. False if the test has to stop. */
        fun scan(service: String): Boolean {
            for (i in 0..255) {
                if (!running || !linkUp) { why = "the adapter disconnected"; return false }
                if (TransProbe.stop) { why = "stopped by you"; return false }
                if (i % 32 == 31 && !parked()) { why = "the truck moved"; return false }
                val pid = "%02X".format(i)
                val r = send("$service$pid", 3000)
                lost = if (r == null) lost + 1 else 0
                if (lost >= 3) { why = "the adapter stopped answering"; return false }
                when (TransProbe.kind(r, service, pid)) {
                    TransProbe.Kind.ANSWER -> { answers++; event("probe answer h=$header req=$service$pid ${raw(r)}"); if (service == "01" && pid == "B4") b4 = TransProbe.firstByte(r, pid) }
                    TransProbe.Kind.REFUSED -> { refused++; event("probe refused h=$header req=$service$pid ${raw(r)}") }
                    TransProbe.Kind.OTHER -> { other++; if (other <= 40) event("probe other h=$header req=$service$pid ${raw(r)}") }
                    TransProbe.Kind.NONE -> silent++
                }
                done++
                TransProbe.status = "Running, ${done * 100 / total} %: $answers answers so far"
            }
            return true
        }
        try {
            event("probe2 start")
            send("ATAT0", 2000); send("ATST32", 2000)
            if (!parked()) { why = "the truck is not standing still"; return }
            val hello = send("0100", 6000); val source = TransProbe.sourceOf(hello) ?: "10"
            val normal = send("0105", 3000)
            event("probe hello ${raw(hello)} coolant normal: ${raw(normal)}")
            if (!scan("01")) return
            // control: the same coolant question, addressed to the computer directly
            if (!useHeader("6C${source}F1")) return
            var r = send("0105", 3000)
            event("probe control h=$header ${raw(r)}")
            if (TransProbe.kind(r, "01", "05") == TransProbe.Kind.ANSWER) direct = "works"
            else {
                // the answer may come back addressed to everyone, which the adapter was filtering out
                val set = send("ATRA6B", 2000)
                r = send("0105", 3000)
                event("probe control h=$header ra=6B (${raw(set)}) ${raw(r)}")
                if (TransProbe.kind(r, "01", "05") == TransProbe.Kind.ANSWER) {
                    direct = "works with another filter"; total += 256
                    if (!scan("21")) return
                } else direct = "does not work"
            }
        } finally {
            if (linkUp) { send("ATAR", 2000); send("ATSH686AF1", 2000); send("ATH0", 2000); send(if (fast) "ATAT2" else "ATAT1", 2000) }      // back to normal; a reconnect resets it anyway
            val temp = b4?.let { "${TransProbe.fahrenheit(it)} F" }
            event("probe end $answers answers, $refused refused other=$other silent=$silent direct=$direct b4=${b4 ?: "none"} ${if (why.isEmpty()) "complete" else why}")
            val at = SimpleDateFormat("h:mm a", Locale.US).format(Date())
            val found = if (temp == null) "no answer to 01 B4" else "01 B4 answered, $temp if it is a temperature (coolant ${if (Monitor.coolantF.isNaN()) "--" else Monitor.coolantF.toInt().toString()} F)"
            TransProbe.status = if (why.isEmpty()) "Done at $at: $found. The log uploads by itself." else "Not finished at $at: $why. So far: $found."
            TransProbe.running = false
        }
    }

    private fun scanPids(): Set<String> {
        val out = mutableSetOf<String>(); var base = 0
        while (base <= 0xC0) {
            val b = bytes(send("01%02X".format(base), 8000), "%02X".format(base)) ?: break
            if (b.size < 4) break
            for (i in 0 until 32) if ((b[i / 8] and (0x80 shr (i % 8))) != 0) out.add("%02X".format(base + i + 1))
            if ((b[3] and 1) == 0) break
            base += 0x20
        }
        return out
    }

    /** Drops values the engine cannot really have: O2 sensor stuck at 1.245 V, wild timing, garbage speed frames. */
    private fun plausible(pid: String, b: IntArray): Boolean = when (pid) {
        "14", "15" -> b[0] < 240                       // 1.2 V or more is the sensor clamp, not a voltage
        "0E" -> b[0] / 2.0 - 64 in -15.0..60.0
        "0D" -> b[0] <= 220
        "04", "11" -> b[0] <= 255
        else -> true
    }

    private fun pollLoop(sup: Set<String>, fast: Boolean) {
        val speedUp = if (prefs.getString("mode", "ble") == "classic") 2L else 1L      // classic Bluetooth answers in about 50 ms, so poll twice as often
        val tasks = listOf("0D" to 2000L, "10" to 2000L, "06" to 2000L, "0C" to 2000L, "04" to 4000L, "11" to 4000L, "0E" to 4000L,
            "05" to 10000L, "0F" to 10000L, "07" to 10000L, "03" to 10000L, "14" to 10000L, "15" to 10000L,
            "F8" to 2000L, "F9" to 2000L, "ED" to 4000L, "E4" to 10000L, "E5" to 10000L, "E8" to 10000L)
            .filter { it.first in sup || it.first in Drivetrain.EXTRA }      // the extra ones are not in the truck's list of supported readings
            .map { Task(it.first, it.second / speedUp) }
        var nextCodes = System.currentTimeMillis() + 5000; var nextV = 0L; var fails = 0; var lastOk = System.currentTimeMillis()
        Stat.state = "Monitoring"
        while (running && linkUp && fails < 5 && System.currentTimeMillis() - lastOk < 10000) {
            if (Stat.paused) { lastOk = System.currentTimeMillis(); Stat.state = "Paused (test)"; Thread.sleep(200); continue }
            if (TransProbe.wanted) {
                TransProbe.wanted = false; probeTransmission(fast)
                lastOk = System.currentTimeMillis(); Stat.state = "Monitoring"; continue
            }
            if (Stat.state != "Monitoring") Stat.state = "Monitoring"
            val now = System.currentTimeMillis()
            if (now >= nextV) { val v = clean(send("ATRV", 2000)); Stat.values["Battery"] = v; Monitor.voltage(v); event("volt $v"); nextV = now + 30000; continue }
            if (now >= nextCodes) { readCodes(); nextCodes = now + 60000; continue }
            recordState(now)
            val t = tasks.minByOrNull { it.next } ?: break
            if (t.next > now) { if (Recorder.on) recordOne(fast) else Thread.sleep(minOf(t.next - now, 50L)); continue }
            t.next = now + t.every
            val raw = send("01" + t.pid + if (fast) "1" else "", 3000); val b = bytes(raw, t.pid); Stat.req++
            val d = dec[t.pid]!!
            val txt = try { if (b != null && b.isNotEmpty()) d.f(b) else null } catch (e: Exception) { null }
            val n = System.currentTimeMillis()
            if (txt != null) {
                fails = 0; Stat.ok++; Stat.maxGap = maxOf(Stat.maxGap, n - lastOk); lastOk = n; Stat.lastOkAt = n; okTimes.add(n)
                Stat.avgMs = if (Stat.avgMs == 0L) lastMs else (Stat.avgMs * 9 + lastMs) / 10
                if (plausible(t.pid, b!!)) { Stat.values[d.name] = txt; Monitor.update(t.pid, b, n); logLine("""{"t":$n,"pid":"${t.pid}","ms":$lastMs,"v":"$txt"${if (t.pid in Drivetrain.EXTRA) ",\"raw\":\"%02X\"".format(b[0]) else ""}}""") }
                else logLine("""{"t":$n,"ev":"reject","pid":"${t.pid}","v":"$txt"}""")
            } else if (t.pid !in Drivetrain.EXTRA) { fails++; Stat.fail++; logLine("""{"t":$n,"ev":"fail","pid":"${t.pid}","raw":"${clean(raw).replace('"', ' ').take(40)}"}""") }
        }
    }

    /* ---------- heartbeat, notification, floating status ---------- */
    private fun heartbeat() {
        var n = 0
        while (running) {
            Thread.sleep(1000)
            val now = System.currentTimeMillis()
            while (okTimes.peek()?.let { it < now - 10000 } == true) okTimes.poll()
            Stat.rate = okTimes.size / 10.0
            val gpsFresh = Ext.gpsOn && now - Ext.gpsFixAt < 2500
            try { Monitor.tick(now, if (gpsFresh) Ext.gpsMph else Double.NaN, if (gpsFresh) Ext.gpsAcc else Double.NaN) } catch (e: Exception) { event("monitor error ${e.message}") }
            try { tireReceiver(now) } catch (e: Exception) { event("tire receiver error ${e.javaClass.simpleName}") }
            if (n % 2 == 0) getSystemService(NotificationManager::class.java).notify(1, note(overlayText()))
            ui.post { syncOverlay() }
            if (n % 7200 == 120) Updater.checkAsync(this, prefs)
            if (n % 5 == 0) snap()
            if (n % 30 == 2 && !Ext.gpsOn) ui.post { Ext.startGps(this) }
            if (n % 600 == 20) Ext.weatherAsync(this)
            if (n % 10 == 3 && (Ext.gpsOn || !Ext.outF.isNaN())) event(Ext.logText())
            if (n % 120 == 60) Uploader.runAsync(this, prefs, File(getExternalFilesDir(null), "logs"))
            if (++n % 10 == 0) event("hb")      // heartbeat gaps in the log reveal a frozen or killed app
            synchronized(this) { try { log?.flush() } catch (e: Exception) {} }
        }
    }

    private var engineSeen = 0L
    /**
     * The tire receiver runs whenever the ignition switch is on, engine running or not. The head unit is on only
     * then, so its screen being on is the sign; a running engine also counts, in case the screen is turned off.
     */
    private fun tireReceiver(now: Long) {
        if (Monitor.rpm > 300) engineSeen = now
        val switchOn = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive || now - engineSeen < 60000L
        val on = prefs.getBoolean("tires", true) && (switchOn || Tpms.findStep >= 0)
        TpmsRadio.setWanted(on, if (prefs.getBoolean("tires", true)) "Tire receiver resting, switch off" else "Tire receiver switched off")
        // From the background Android only lets the driver be started if this app may show over other apps.
        if (Settings.canDrawOverlays(this) && TpmsRadio.shouldLaunch(this, now, false))
            ui.post { try { startActivity(TpmsRadio.driverIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { TpmsRadio.note("The radio driver app is not installed") } }
    }

    private fun overlayText(): String {
        val m = Monitor
        return "OBD ${Stat.state}  ${"%.1f".format(Stat.rate)}/s  err ${Stat.fail}  ${if (m.mph.isNaN()) "" else "%.0f mph".format(m.mph)}  ${if (m.coolantF.isNaN()) "" else "%.0f \u00B0F".format(m.coolantF)}"
    }

    /** Floating status over CarPlay: three short lines of the most useful numbers. */
    private fun overlayBig(): String {
        val m = Monitor
        fun f(d: Double, dec: Int = 0) = if (d.isNaN()) "--" else String.format(Locale.US, "%.${dec}f", d)
        val w = m.worst(); val n = m.activeCount()
        val l1 = if (Stat.state == "Monitoring") "Coolant ${f(m.coolantF)}\u00B0F   Batt ${f(m.volts, 1)} V" else "OBD: ${Stat.state}"
        val l2 = "MPG ${f(m.instMpg, 1)}   Trip ${f(m.tripMpg(), 1)}   Load ${f(m.load)}%"
        val l3 = (if (w == "") "All normal" else "${w.uppercase()}: $n item" + (if (n > 1) "s" else "")) + (if (!Ext.outF.isNaN()) "   Out ${f(Ext.outF)}\u00B0F" else "") + (if (!Ext.gradePct.isNaN()) "   Grade ${String.format(Locale.US, "%+.1f", Ext.gradePct)}%" else "")
        return "$l1\n$l2\n$l3"
    }

    private fun syncOverlay() {
        val want = prefs.getBoolean("overlay", false) && Settings.canDrawOverlays(this)
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (!want) { overlay?.let { wm.removeView(it) }; overlay = null; return }
        val pos = prefs.getInt("overlayPos", 0)
        if (overlayPos != pos) { overlay?.let { wm.removeView(it) }; overlay = null }
        overlay?.let { it.text = overlayBig(); return }
        overlayPos = pos
        val v = TextView(this).apply { setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0xBB000000.toInt()); setPadding(18, 10, 18, 10); textSize = 18f; text = overlayBig() }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = listOf(Gravity.TOP or Gravity.END, Gravity.BOTTOM or Gravity.END, Gravity.BOTTOM or Gravity.START, Gravity.TOP or Gravity.START)[pos % 4]; x = 16; y = 16 }
        wm.addView(v, lp); overlay = v
    }

    override fun onDestroy() {
        running = false; linkUp = false
        try { unregisterReceiver(btEvents) } catch (e: Exception) {}
        try { unregisterReceiver(cmdRx) } catch (e: Exception) {}
        try { sock?.close() } catch (e: Exception) {}
        prefs.edit().putBoolean("clean", true).apply()         // a normal stop
        Ext.stopGps()
        TpmsRadio.stop(); TpmsRadio.logger = null; Tpms.logger = null
        event("service_stop"); try { log?.close() } catch (e: Exception) {}
        try { gatt?.close() } catch (e: Exception) {}
        overlay?.let { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) }; overlay = null
        wl?.let { if (it.isHeld) it.release() }
        Stat.state = "Stopped"
        super.onDestroy()
    }
}
