package com.example.obdmonitor

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.SystemClock
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/**
 * Gets raw radio samples for the tire decoder from the free "Rtl-sdr driver" app, which runs the USB dongle and
 * serves the samples on a local port (the rtl_tcp protocol). Nothing leaves the head unit.
 */
object TpmsRadio {
    private const val PORT = 14423
    private const val TUNE_HZ = 433_860_000
    @Volatile var receiving = false; private set
    @Volatile var state = "Tire receiver not started"; private set
    @Volatile var messages = 0; private set
    /** How the radio kept up during the last minute, for the diagnostics screen. */
    @Volatile var health = ""; private set
    var logger: ((String) -> Unit)? = null
    @Volatile private var want = false
    @Volatile private var running = false
    @Volatile private var sock: Socket? = null
    @Volatile private var failures = 0
    private var lastLaunch = 0L; private var launches = 0

    fun driverIntent(): Intent = Intent(Intent.ACTION_VIEW, Uri.parse("iqsrc://-a 127.0.0.1 -p $PORT -s ${TpmsDecoder.RATE} -f $TUNE_HZ"))

    fun donglePresent(c: Context): Boolean {
        val usb = c.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return usb.deviceList.values.any { it.vendorId == 0x0bda && (it.productId == 0x2838 || it.productId == 0x2832) }
    }

    /** True when the driver app should be asked to start the dongle. From the background it gives up after three tries. */
    @Synchronized fun shouldLaunch(c: Context, now: Long, fromScreen: Boolean): Boolean {
        if (!want || receiving || failures == 0) return false
        if (!donglePresent(c)) { state = "No radio dongle found"; return false }
        if (now - lastLaunch < (if (fromScreen) 60000L else 300000L)) return false
        if (!fromScreen && launches >= 3) return false
        lastLaunch = now; launches++
        note("Starting the radio driver")
        return true
    }

    fun note(text: String) {
        state = text
        logger?.invoke("""{"t":${System.currentTimeMillis()},"ev":"tpms_radio","state":"${text.replace('"', ' ')}"}""")
    }

    fun start() {
        if (running) return
        running = true; failures = 0; launches = 0; lastLaunch = 0L
        Thread({ loop() }, "tpms").start()
    }

    fun stop() { running = false; want = false; close(); state = "Tire receiver not started" }

    /** The receiver is only held open while it is needed, so the dongle does not keep drawing power. */
    fun setWanted(on: Boolean, whyOff: String = "") {
        if (on == want) { if (!on && whyOff.isNotEmpty()) state = whyOff; return }
        want = on
        if (on) { failures = 0; launches = 0; state = "Looking for the tire receiver" } else { close(); note(whyOff) }
    }

    /**
     * Compares the radio data that arrived with the time that passed. "got" is the share of it that arrived,
     * "behind_s" how far the app has slipped behind live radio, and "busy" the share of time spent decoding.
     */
    private class Meter {
        private val start = SystemClock.elapsedRealtimeNanos()
        private var bytes = 0L; private var at = start; private var atBytes = 0L
        private var busy = 0L; private var heard = 0; private var least = Double.MAX_VALUE
        fun add(n: Int, spent: Long, candidates: Int) {
            bytes += n; busy += spent
            val now = SystemClock.elapsedRealtimeNanos()
            val behind = (now - start) / 1e9 - bytes / (2.0 * TpmsDecoder.RATE)
            if (behind < least) least = behind
            val secs = (now - at) / 1e9
            if (secs < 60) return
            val got = Math.round(100 * (bytes - atBytes) / (2.0 * TpmsDecoder.RATE) / secs)
            val load = Math.round(100 * busy / 1e9 / secs)
            val late = String.format(Locale.US, "%.1f", behind - least)
            health = "last minute: $got% of radio data, $late s behind, decoder $load% busy"
            logger?.invoke("""{"t":${System.currentTimeMillis()},"ev":"tpms_health","got":$got,"behind_s":$late,"busy":$load,"heard":${candidates - heard},"messages":$messages}""")
            at = now; atBytes = bytes; busy = 0; heard = candidates
        }
    }

    private fun close() { try { sock?.close() } catch (e: Exception) {} }

    private fun loop() {
        val buf = ByteArray(16384)
        while (running) {
            if (!want) { Thread.sleep(1000); continue }
            try {
                Socket().use { s ->
                    sock = s
                    s.connect(InetSocketAddress("127.0.0.1", PORT), 2000); s.soTimeout = 5000
                    val input = DataInputStream(s.getInputStream())
                    val hello = ByteArray(12); input.readFully(hello)
                    if (String(hello, 0, 4) != "RTL0") throw IOException("unexpected reply from the driver")
                    val out = s.getOutputStream()
                    fun command(c: Int, v: Int) = out.write(byteArrayOf(c.toByte(), (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
                    command(2, TpmsDecoder.RATE); command(1, TUNE_HZ); command(3, 0)        // sample rate, frequency, automatic gain
                    val decoder = TpmsDecoder(TUNE_HZ) { m ->
                        messages++
                        val outC = if (Ext.outF.isNaN()) Double.NaN else (Ext.outF - 32) * 5 / 9
                        Tpms.message(m.data, m.freqHz, System.currentTimeMillis(), outC, m.levelDb, m.snrDb)
                    }
                    decoder.onUnreadable = { hz -> Tpms.undecoded(hz, System.currentTimeMillis()) }
                    val meter = Meter()
                    while (running && want) {
                        val n = input.read(buf)
                        if (n < 0) break
                        val before = System.nanoTime()
                        decoder.feed(buf, n)
                        meter.add(n, System.nanoTime() - before, decoder.candidates)
                        if (!receiving) { receiving = true; launches = 0; note("Tire receiver connected") }
                    }
                }
            } catch (e: Exception) {
                if (want) { failures++; if (receiving) logger?.invoke("""{"t":${System.currentTimeMillis()},"ev":"tpms_radio","error":"${e.javaClass.simpleName}"}""") }
            }
            sock = null
            if (receiving) { receiving = false; if (want) note("Tire receiver lost") }
            else if (want && failures == 1) state = "Waiting for the radio driver"
            Thread.sleep(3000)
        }
    }
}
