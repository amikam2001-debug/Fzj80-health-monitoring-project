package com.example.obdmonitor

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** What a tire card shows. */
enum class TireState { WAITING, UPDATED, UNCONFIRMED, UNREADABLE, OLD }

class TireView(val psi: Double, val tempC: Int?, val at: Long, val state: TireState, val why: String)

/**
 * Turns radio messages into pressure and temperature per wheel. No Android code here.
 * A "sensor" is named after the wheel it sat on when it was recorded; the map says which wheel it is on now.
 */
object Tpms {
    const val FL = 0; const val FR = 1; const val RL = 2; const val RR = 3
    val NAMES = arrayOf("Front left", "Front right", "Rear left", "Rear right")
    val SHORT = arrayOf("FL", "FR", "RL", "RR")
    // two numbers per sensor, worked out from recordings; they belong to the sensor, not to the wheel
    private val C = intArrayOf(149, 219, 38, 22)
    private val K = intArrayOf(14, 11, 1, 15)
    private val LOW = intArrayOf(14, 11, 1, 15)          // the same for the second way of working out the pressure
    private val HIGH = intArrayOf(6, 3, 5, 5)
    private const val SECOND_BELOW = 41.5                // above this the second way has been wrong in the recordings
    private const val ONE_STEP = 6.0                     // on a good message the two ways are equal or 5.6 psi apart
    private const val RECENT_MS = 30 * 60000L            // how old a reading may be and still settle a doubt
    const val LOW_PSI = 6; const val HIGH_PSI = 48
    const val OLD_MS = 10 * 60000L
    private const val JUMP = 3.0             // a change bigger than this waits for a second message
    private const val AGREE = 2.0

    private class Sensor {
        var psi = Double.NaN; var tempC: Int? = null; var at = 0L
        var good = Double.NaN; var goodAt = 0L // last accepted pressure
        var pending = Double.NaN
        var why = ""; var unreadable = false
    }
    private val sensors = Array(4) { Sensor() }
    private var map = intArrayOf(0, 1, 2, 3)            // map[wheel] = sensor
    @Volatile var unknownAt = 0L
    var logger: ((String) -> Unit)? = null
    var onSave: ((String) -> Unit)? = null
    var onReading: ((Int, Double) -> Unit)? = null      // wheel, accepted pressure

    /* ---------- find wheels ---------- */
    @Volatile var findStep = -1; private set            // wheel being asked for, -1 when not searching
    private val found = IntArray(4) { -1 }
    private val heard = IntArray(4); private val first = DoubleArray(4); private val before = DoubleArray(4)

    @Synchronized fun startFind() { found.fill(-1); findStep = 0; resetStep() }
    @Synchronized fun cancelFind() { findStep = -1 }
    private fun resetStep() { heard.fill(0); for (i in 0..3) before[i] = sensors[i].good }

    private fun findMessage(s: Int, psi: Double) {
        if (findStep < 0 || s in found) return
        if (heard[s]++ == 0) first[s] = psi
        val dropped = before[s].isNaN() || psi <= before[s] - 0.4 || psi <= first[s] - 0.3
        if (heard[s] < 2 || !dropped) return
        found[findStep] = s
        logger?.invoke("""{"t":${System.currentTimeMillis()},"ev":"tpms_find","wheel":"${SHORT[findStep]}","sensor":"${SHORT[s]}"}""")
        if (findStep == 3) { map = found.copyOf(); findStep = -1; save() } else { findStep++; resetStep() }
    }

    @Synchronized fun swap(a: Int, b: Int) {
        if (a == b) return
        val t = map[a]; map[a] = map[b]; map[b] = t; save()
        logger?.invoke("""{"t":${System.currentTimeMillis()},"ev":"tpms_swap","a":"${SHORT[a]}","b":"${SHORT[b]}"}""")
    }

    /* ---------- messages ---------- */

    /** Which of the four sensors sent this, or -1 when it cannot be told. */
    fun identify(b: IntArray, freqHz: Int): Int {
        val m = (((b[0] - b[4]) and 255) shr 4) and 7
        val even = b[6] and 1 == 0
        if (freqHz > 433_920_000) return if (even) FR else -1
        if (even) return if (m in 1..4) FL else -1
        // The two rear sensors share a channel. The two ways of working out pressure agree only with the
        // right sensor's numbers, so that tells them apart. If it does not, the value m has to.
        val left = fits(b, RL); val right = fits(b, RR)
        if (left != right) return if (left) RL else RR
        return if (m in 5..6) RR else if (m in 2..4) RL else -1
    }

    private fun fits(b: IntArray, sensor: Int): Boolean {
        val p = psi(b, sensor)
        return p >= 0 && p <= 70 && abs(p - psiSecond(b, sensor)) < 0.1
    }

    fun psi(b: IntArray, sensor: Int): Double {
        val m = (((b[0] - b[4]) and 255) shr 4) and 7
        val f = ((b[0] shr 4) + (b[2] and 15) + K[sensor]) and 15
        val e = (b[0] - C[sensor] - 8 * m) and 255
        val d = (f - e + 7) and 15
        val code = (e + d - 7) and 255
        return 0.3472 * code - 19.45
    }

    /**
     * A second, independent way to the same number, worked out from more recordings. The two agree on nearly
     * every message. Each is sometimes 5.6 psi off, but on different messages. Only used below SECOND_BELOW.
     */
    fun psiSecond(b: IntArray, sensor: Int): Double {
        val carry = if ((b[2] and 15) + (b[5] and 15) >= 16) 1 else 0
        val code = (16 * (HIGH[sensor] - (b[2] shr 4) - carry) + (((b[0] shr 4) + LOW[sensor]) and 15) + (b[2] and 15)) and 255
        return 0.3472 * code - 19.45
    }

    /**
     * Temperature in C. The same byte sum also carries the sensor's mode (normal, letting air out, filling),
     * so three readings are possible and the one nearest the last known temperature is taken.
     */
    fun temp(b: IntArray, expect: Int): Int {
        val s = (b[2] + b[5]) and 255
        return intArrayOf(s - 50, s - 66, s - 98).minByOrNull { abs(it - expect) }!!
    }

    @Synchronized fun message(data: IntArray, freqHz: Int, now: Long, outsideC: Double = Double.NaN,
                              levelDb: Double = Double.NaN, snrDb: Double = Double.NaN) {
        val hex = data.joinToString("") { "%02x".format(it) }
        val radio = (if (levelDb.isNaN()) "" else ",\"db\":${levelDb.roundToInt()}") + (if (snrDb.isNaN()) "" else ",\"snr\":${snrDb.roundToInt()}")
        val s = identify(data, freqHz)
        if (s < 0) { unknownAt = now; log(now, -1, Double.NaN, null, hex, freqHz, "unknown", radio); return }
        val x = sensors[s]
        val first = psi(data, s); val second = psiSecond(data, s)
        // Further apart than one step: a kind of message this decoder cannot read yet (seen on all four wheels for the
        // first minutes of a drive on January 1). It is logged for later work and changes nothing on the screen.
        if (abs(first - second) > ONE_STEP) {
            log(now, s, Double.NaN, null, hex, freqHz, "unsure", radio + String.format(Locale.US, ",\"p1\":%.1f,\"p2\":%.1f", first, second)); return
        }
        val agree = abs(first - second) < 0.1 || (first >= SECOND_BELOW && first <= 70)
        val recent = !x.good.isNaN() && now - x.goodAt < RECENT_MS
        val both = if (agree) radio else radio + String.format(Locale.US, ",\"p1\":%.1f,\"p2\":%.1f", first, second)
        // an impossible value means the wheel may be wrong too, unless the second way lands next to this wheel's last reading
        if ((first < 0 || first > 70) && !(recent && abs(second - x.good) <= JUMP)) {
            unknownAt = now; log(now, s, first, null, hex, freqHz, "unreadable", both); return
        }
        // when the two differ, the one nearer the reading before (or the one waiting to be confirmed) is taken
        var near = Double.NaN
        if (!x.pending.isNaN()) near = x.pending
        val p = if (agree) first else {
            val options = listOf(first, second).filter { it >= 0 && it <= 70 }
            val confirms = options.firstOrNull { !near.isNaN() && abs(it - near) <= AGREE }
            confirms ?: options.minByOrNull { abs(it - (if (x.good.isNaN()) first else x.good)) } ?: second
        }
        val expect = x.tempC?.takeIf { now - x.at < 30 * 60000L }
            ?: sensors.filter { it.tempC != null && now - it.at < 30 * 60000L }.maxByOrNull { it.at }?.tempC
            ?: if (outsideC.isNaN()) 15 else outsideC.roundToInt()
        val t = temp(data, expect)
        x.at = now; x.tempC = t
        x.unreadable = false; x.psi = p
        val confirmed = !x.pending.isNaN() && abs(p - x.pending) <= AGREE
        val jumped = !x.good.isNaN() && abs(p - x.good) > JUMP && !confirmed
        val unsettled = !agree && !confirmed && !(recent && abs(p - x.good) <= JUMP)
        val outside = p < LOW_PSI - 0.25 || p > HIGH_PSI + 0.25
        if (jumped || unsettled) { x.pending = p; x.why = if (jumped) "Changed suddenly" else "Two possible values" }
        else { x.pending = Double.NaN; x.good = p; x.goodAt = now; x.why = if (outside) "Outside the tested range" else "" }
        log(now, s, p, t, hex, freqHz, if (jumped) "jump" else if (unsettled) "unsure" else if (outside) "range" else "ok", both)
        if (!jumped && !unsettled) {
            findMessage(s, p)
            if (!outside) onReading?.invoke(map.indexOf(s), p)
        }
        save()
    }

    /** A message was on the air but could not be decoded. Only the front right sensor can be told apart by frequency. */
    @Synchronized fun undecoded(channelHz: Int, now: Long) {
        if (channelHz > 433_920_000) { val x = sensors[FR]; x.unreadable = true; x.psi = Double.NaN; x.at = now } else unknownAt = now
        logger?.invoke("""{"t":$now,"ev":"tpms","state":"undecoded","hz":$channelHz}""")
    }

    private fun log(now: Long, s: Int, p: Double, t: Int?, hex: String, hz: Int, state: String, more: String = "") {
        val wheel = if (s < 0) "?" else SHORT[map.indexOf(s)]
        val sensor = if (s < 0) "?" else SHORT[s]
        val ps = if (p.isNaN()) "null" else String.format(Locale.US, "%.1f", p)
        logger?.invoke("""{"t":$now,"ev":"tpms","wheel":"$wheel","sensor":"$sensor","psi":$ps,"c":${t ?: "null"},"hex":"$hex","hz":$hz,"state":"$state"$more}""")
    }

    @Synchronized fun view(wheel: Int, now: Long = System.currentTimeMillis()): TireView {
        val x = sensors[map[wheel]]
        val st = when {
            x.at == 0L -> TireState.WAITING
            now - x.at > OLD_MS -> TireState.OLD
            x.unreadable -> TireState.UNREADABLE
            x.why.isNotEmpty() -> TireState.UNCONFIRMED
            else -> TireState.UPDATED
        }
        return TireView(x.psi, x.tempC, x.at, st, x.why)
    }

    /* ---------- kept between starts ---------- */
    private fun num(d: Double) = if (d.isNaN()) "-" else String.format(Locale.US, "%.2f", d)
    private fun dbl(s: String) = s.toDoubleOrNull() ?: Double.NaN
    private fun save() {
        val text = map.joinToString(",") + sensors.joinToString("") { ";${num(it.psi)},${it.tempC ?: "-"},${it.at},${num(it.good)},${it.why}" }
        onSave?.invoke(text)
    }

    @Synchronized fun load(text: String?) {
        val parts = text?.split(";") ?: return
        if (parts.size != 5) return
        val m = parts[0].split(",").mapNotNull { it.toIntOrNull() }
        if (m.sorted() == listOf(0, 1, 2, 3)) map = m.toIntArray()
        for (i in 0..3) {
            val f = parts[i + 1].split(",")
            if (f.size < 5) continue
            val x = sensors[i]; x.psi = dbl(f[0]); x.tempC = f[1].toIntOrNull(); x.at = f[2].toLongOrNull() ?: 0L; x.good = dbl(f[3]); x.why = f[4]; if (x.why.isEmpty()) x.goodAt = x.at
        }
    }
}
