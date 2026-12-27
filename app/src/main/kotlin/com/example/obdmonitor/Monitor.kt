package com.example.obdmonitor

import android.content.SharedPreferences

class Ev(val t: Long, val level: String, val text: String)

/** Turns raw sensor readings into numbers for the screen: fuel economy, fuel estimate, status and alerts. */
object Monitor {
    @Volatile var coolantF = Double.NaN; @Volatile var rpm = Double.NaN; @Volatile var mph = Double.NaN
    @Volatile var load = Double.NaN; @Volatile var iatF = Double.NaN; @Volatile var stft = Double.NaN
    @Volatile var ltft = Double.NaN; @Volatile var maf = Double.NaN; @Volatile var volts = Double.NaN
    @Volatile var instMpg = Double.NaN
    @Volatile var tripMiles = 0.0; @Volatile var tripGal = 0.0
    @Volatile var cityMiles = 0.0; @Volatile var cityGal = 0.0; @Volatile var hwyMiles = 0.0; @Volatile var hwyGal = 0.0
    @Volatile var fuelUsed = 0.0
    const val TANK = 25.0
    val events = java.util.concurrent.CopyOnWriteArrayList<Ev>()
    var logger: ((String) -> Unit)? = null

    private val hist = ArrayList<Pair<Long, Double>>()
    private val ltftWin = ArrayList<Double>()
    private val active = LinkedHashMap<String, String>()
    private val since = HashMap<String, Long>()
    private val clearSince = HashMap<String, Long>()
    private var prefs: SharedPreferences? = null
    private var wasOn = false; private var lastRun = 0L; private var warmDone = false; private var startAt = 0L; private var startF = 0.0
    private var winMiles = 0.0; private var winGal = 0.0; private var winSec = 0; private var lastSave = 0L

    fun init(p: SharedPreferences) { prefs = p; fuelUsed = p.getFloat("fuelUsed", 0f).toDouble() }
    fun history(): List<Pair<Long, Double>> = synchronized(hist) { ArrayList(hist) }
    fun tripMpg() = if (tripGal > 0.02) tripMiles / tripGal else Double.NaN
    fun cityMpg() = if (cityGal > 0.02) cityMiles / cityGal else Double.NaN
    fun hwyMpg() = if (hwyGal > 0.02) hwyMiles / hwyGal else Double.NaN
    fun fuelLeft() = (TANK - fuelUsed).coerceIn(0.0, TANK)
    fun rangeMiles(): Double { val m = tripMpg(); return fuelLeft() * (if (m.isNaN()) 12.0 else m) }
    @Synchronized fun ltftLoaded(): Double = if (ltftWin.size >= 10) ltftWin.average() else Double.NaN
    @Synchronized fun activeCount() = active.size
    @Synchronized fun worst(): String = when {
        active.containsValue("Critical") -> "Critical"; active.containsValue("Warn") -> "Warn"
        active.containsValue("Watch") -> "Watch"; else -> "" }
    fun filled() { fuelUsed = 0.0; prefs?.edit()?.putFloat("fuelUsed", 0f)?.apply(); addEvent("Info", "Tank filled, fuel estimate reset to 25 gal") }

    fun addEvent(level: String, text: String) {
        val now = System.currentTimeMillis(); events.add(Ev(now, level, text)); while (events.size > 100) events.removeAt(0)
        logger?.invoke("""{"t":$now,"ev":"alert","level":"$level","text":"${text.replace('"', ' ')}"}""")
    }

    fun update(pid: String, b: IntArray, now: Long) {
        when (pid) {
            "05" -> { coolantF = (b[0] - 40) * 9 / 5.0 + 32; synchronized(hist) { hist.add(now to coolantF); while (hist.isNotEmpty() && hist[0].first < now - 600000) hist.removeAt(0) } }
            "0C" -> rpm = ((b[0] * 256 + b[1]) / 4).toDouble()
            "0D" -> mph = b[0] * 0.621371
            "04" -> load = b[0] * 100 / 255.0
            "0F" -> iatF = (b[0] - 40) * 9 / 5.0 + 32
            "06" -> stft = b[0] * 100 / 128.0 - 100
            "07" -> ltft = b[0] * 100 / 128.0 - 100
            "10" -> maf = (b[0] * 256 + b[1]) / 100.0
        }
    }
    fun voltage(s: String) { Regex("[0-9]+(\\.[0-9]+)?").find(s)?.value?.toDoubleOrNull()?.let { volts = it } }

    private fun check(key: String, cond: Boolean, holdMs: Long, level: String, text: String, now: Long) {
        if (cond) {
            clearSince.remove(key); val s = since.getOrPut(key) { now }
            if (!active.containsKey(key) && now - s >= holdMs) { active[key] = level; addEvent(level, text) }
        } else {
            since.remove(key)
            if (active.containsKey(key)) {
                val c = clearSince.getOrPut(key) { now }
                if (now - c >= 20000) { active.remove(key); clearSince.remove(key); addEvent("Info", "Back to normal: $text") }
            }
        }
    }

    /** Called once per second. */
    @Synchronized fun tick(now: Long) {
        val on = rpm > 300
        if (on) {
            lastRun = now
            if (!wasOn) { wasOn = true; startAt = now; startF = coolantF; warmDone = false; tripMiles = 0.0; tripGal = 0.0; cityMiles = 0.0; cityGal = 0.0; hwyMiles = 0.0; hwyGal = 0.0 }
        } else if (wasOn && now - lastRun > 30000) wasOn = false
        if (!on) return
        if (!warmDone && !coolantF.isNaN() && coolantF >= 170) {
            warmDone = true
            if (startF < 150) { val s = (now - startAt) / 1000; addEvent("Info", "Warm-up done in ${s / 60} min ${s % 60} s") }
        }
        val trims = (if (stft.isNaN()) 0.0 else stft) + (if (ltft.isNaN()) 0.0 else ltft)
        val gph = if (maf.isNaN()) 0.0 else maf * 0.0875 * (1 + trims / 100)     // 14.7:1 air-fuel ratio, 2,800 g per gallon
        val speed = if (mph.isNaN()) 0.0 else mph
        val dt = 1.0 / 3600
        tripGal += gph * dt; tripMiles += speed * dt; fuelUsed += gph * dt
        winGal += gph * dt; winMiles += speed * dt; winSec++
        if (winSec >= 60) {
            if (winMiles * 60 >= 50) { hwyMiles += winMiles; hwyGal += winGal } else { cityMiles += winMiles; cityGal += winGal }
            winMiles = 0.0; winGal = 0.0; winSec = 0
        }
        val inst = if (speed >= 3 && gph > 0.2) speed / gph else Double.NaN
        instMpg = if (inst.isNaN()) Double.NaN else if (instMpg.isNaN()) inst else instMpg * 0.7 + inst * 0.3
        if (now - lastSave > 30000) { lastSave = now; prefs?.edit()?.putFloat("fuelUsed", fuelUsed.toFloat())?.apply() }
        if (load >= 25 && speed >= 3 && !ltft.isNaN()) { ltftWin.add(ltft); if (ltftWin.size > 60) ltftWin.removeAt(0) }
        val lm = if (ltftWin.size >= 20) ltftWin.average() else 0.0
        check("cool_crit", !coolantF.isNaN() && coolantF >= 220, 30000, "Critical", "Coolant reached 220 °F. Stop safely and check", now)
        check("cool_warn", !coolantF.isNaN() && coolantF >= 210, 60000, "Warn", "Coolant above 210 °F", now)
        check("ltft", lm >= if (active.containsKey("ltft")) 7.0 else 10.0, 0, "Watch", "Long-term fuel trim above +10 % under load", now)
        check("volt_low", rpm > 500 && !volts.isNaN() && volts < 13.2, 120000, "Warn", "Charging voltage below 13.2 V", now)
        check("volt_high", !volts.isNaN() && volts > 15.0, 30000, "Warn", "Charging voltage above 15 V", now)
    }
}
