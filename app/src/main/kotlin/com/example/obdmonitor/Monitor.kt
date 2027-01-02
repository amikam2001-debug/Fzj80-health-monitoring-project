package com.example.obdmonitor

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

class Ev(val t: Long, val level: String, val text: String)
class Chk(val name: String, val detail: String, val level: String)    // level: ok, watch, warn, info

/** Turns raw sensor readings into numbers for the screens: fuel economy, fuel estimate, trips, status and alerts. */
object Monitor {
    @Volatile var coolantF = Double.NaN; @Volatile var rpm = Double.NaN; @Volatile var mph = Double.NaN
    @Volatile var load = Double.NaN; @Volatile var iatF = Double.NaN; @Volatile var stft = Double.NaN
    @Volatile var ltft = Double.NaN; @Volatile var maf = Double.NaN; @Volatile var volts = Double.NaN
    @Volatile var instMpg = Double.NaN
    @Volatile var gear = 0; @Volatile var lockup = false; @Volatile var egrF = Double.NaN
    @Volatile var rawMph = Double.NaN          // as the truck reports it, before the tire factor
    private val seen = HashMap<String, Long>()  // when each value last arrived
    private var lastTick = 0L; private var winT = 0.0; private var winMin = 999.0; private var lastTireSave = 0L
    @Volatile var tripMiles = 0.0; @Volatile var tripGal = 0.0
    @Volatile var cityMiles = 0.0; @Volatile var cityGal = 0.0; @Volatile var hwyMiles = 0.0; @Volatile var hwyGal = 0.0
    @Volatile var fuelUsed = 0.0
    @Volatile var peakF = 0.0; @Volatile var warmSecs = -1L; @Volatile var warmFromF = Double.NaN
    @Volatile var restVolts = Double.NaN; @Volatile var tripOn = false; @Volatile var tripStartAt = 0L
    @Volatile var storedCodes: List<String>? = null; @Volatile var pendingCodes: List<String> = emptyList()
    const val TANK = 25.0
    val events = java.util.concurrent.CopyOnWriteArrayList<Ev>()
    val bucketSum = DoubleArray(4); val bucketN = IntArray(4)        // net fuel trim by engine load: under 20, 20-40, 40-60, 60 and up
    var logger: ((String) -> Unit)? = null

    private val tireSum = DoubleArray(4); private val tireN = IntArray(4)    // tire pressures heard during this trip
    private val hist = ArrayList<Pair<Long, Double>>()
    private val netWin = ArrayList<Double>()
    private val offWin = ArrayList<Double>()
    private val active = LinkedHashMap<String, String>()
    private val since = HashMap<String, Long>()
    private val clearSince = HashMap<String, Long>()
    private var prefs: SharedPreferences? = null
    private var wasOn = false; private var lastRun = 0L; private var warmDone = false; private var startAt = 0L
    private var winMiles = 0.0; private var winGal = 0.0; private var lastSave = 0L; private var lastTripSave = 0L
    private const val TRIP_GAP = 300000L        // 5 minutes without the engine running always means a new trip
    private var loadedSum = 0.0; private var loadedN = 0; private var voltSum = 0.0; private var voltN = 0; private var tripAlerts = 0

    fun init(p: SharedPreferences) {
        prefs = p; fuelUsed = p.getFloat("fuelUsed", 0f).toDouble()
        Tire.restore(p.getFloat("tireF", Tire.START.toFloat()).toDouble(), p.getFloat("tireObd", 0f).toDouble(), p.getFloat("tireGps", 0f).toDouble(), p.getInt("tireN", 0))
        restoreTrip()
    }
    @Synchronized fun tireReading(wheel: Int, psi: Double) { if (tripOn && wheel in 0..3) { tireSum[wheel] += psi; tireN[wheel]++ } }
    /** The running trip is kept in storage, so it is not lost when the app or the head unit restarts before the trip has ended. */
    private fun saveTrip(now: Long) {
        lastTripSave = now
        val o = JSONObject().put("startAt", startAt).put("lastRun", lastRun).put("miles", tripMiles).put("gal", tripGal)
            .put("cityMiles", cityMiles).put("cityGal", cityGal).put("hwyMiles", hwyMiles).put("hwyGal", hwyGal)
            .put("winMiles", winMiles).put("winGal", winGal).put("winT", winT).put("winMin", winMin)
            .put("peakF", peakF).put("warmS", warmSecs).put("warmFrom", nz(warmFromF)).put("warmDone", if (warmDone) 1 else 0)
            .put("voltSum", voltSum).put("voltN", voltN).put("loadedSum", loadedSum).put("loadedN", loadedN).put("alerts", tripAlerts)
        o.put("tireSum", JSONArray(tireSum.toList())).put("tireN", JSONArray(tireN.toList()))
        prefs?.edit()?.putString("curTrip", o.toString())?.putFloat("fuelUsed", fuelUsed.toFloat())?.apply()
    }
    private fun restoreTrip() {
        if (wasOn) return                                   // still in memory, which is newer than the stored copy
        val s = prefs?.getString("curTrip", null) ?: return
        try {
            val o = JSONObject(s)
            startAt = o.getLong("startAt"); lastRun = o.getLong("lastRun"); tripMiles = o.getDouble("miles"); tripGal = o.getDouble("gal")
            cityMiles = o.getDouble("cityMiles"); cityGal = o.getDouble("cityGal"); hwyMiles = o.getDouble("hwyMiles"); hwyGal = o.getDouble("hwyGal")
            winMiles = o.getDouble("winMiles"); winGal = o.getDouble("winGal"); winT = o.getDouble("winT"); winMin = o.getDouble("winMin")
            peakF = o.getDouble("peakF"); warmSecs = o.getLong("warmS"); warmFromF = o.getDouble("warmFrom").let { if (it < -900) Double.NaN else it }
            warmDone = o.getInt("warmDone") == 1; voltSum = o.getDouble("voltSum"); voltN = o.getInt("voltN")
            loadedSum = o.getDouble("loadedSum"); loadedN = o.getInt("loadedN"); tripAlerts = o.getInt("alerts")
            val ts = o.optJSONArray("tireSum"); val tn = o.optJSONArray("tireN")
            for (i in 0..3) { tireSum[i] = ts?.optDouble(i, 0.0) ?: 0.0; tireN[i] = tn?.optInt(i, 0) ?: 0 }
            tripStartAt = startAt; wasOn = true; tripOn = true
        } catch (e: Exception) { prefs?.edit()?.remove("curTrip")?.apply() }
    }
    private fun saveTire() { prefs?.edit()?.putFloat("tireF", Tire.factor.toFloat())?.putFloat("tireObd", Tire.sumObd.toFloat())?.putFloat("tireGps", Tire.sumGps.toFloat())?.putInt("tireN", Tire.seconds)?.apply() }
    fun resetTire() { Tire.reset(); saveTire(); addEvent("Info", "Tire speed factor reset to 1.05") }
    fun history(): List<Pair<Long, Double>> = synchronized(hist) { ArrayList(hist) }
    fun tripMpg() = if (tripGal > 0.02) tripMiles / tripGal else Double.NaN
    fun cityMpg() = if (cityGal > 0.02) cityMiles / cityGal else Double.NaN
    fun hwyMpg() = if (hwyGal > 0.02) hwyMiles / hwyGal else Double.NaN
    fun fuelLeft() = (TANK - fuelUsed).coerceIn(0.0, TANK)
    fun rangeMiles(): Double { val m = tripMpg(); return fuelLeft() * (if (m.isNaN()) 12.0 else m) }
    @Synchronized fun netLoaded(): Double = if (loadedN >= 20) loadedSum / loadedN else Double.NaN
    @Synchronized fun ltftLoaded(): Double = netLoaded()
    @Synchronized fun activeCount() = active.size
    @Synchronized fun worst(): String = when {
        active.containsValue("Critical") -> "Critical"; active.containsValue("Warn") -> "Warn"
        active.containsValue("Watch") -> "Watch"; else -> "" }
    fun filled() { fuelUsed = 0.0; prefs?.edit()?.putFloat("fuelUsed", 0f)?.apply(); addEvent("Info", "Tank filled, fuel estimate reset to 25 gal") }

    fun addEvent(level: String, text: String) {
        val now = System.currentTimeMillis(); events.add(Ev(now, level, text)); while (events.size > 100) events.removeAt(0)
        if (level != "Info" && tripOn) tripAlerts++
        logger?.invoke("""{"t":$now,"ev":"alert","level":"$level","text":"${text.replace('"', ' ')}"}""")
    }

    @Synchronized fun update(pid: String, b: IntArray, now: Long) {
        seen[pid] = now
        when (pid) {
            "05" -> { coolantF = (b[0] - 40) * 9 / 5.0 + 32; synchronized(hist) { hist.add(now to coolantF); while (hist.isNotEmpty() && hist[0].first < now - 1800000) hist.removeAt(0) } }
            "0C" -> rpm = ((b[0] * 256 + b[1]) / 4).toDouble()
            "0D" -> { rawMph = b[0] * 0.621371; mph = rawMph * Tire.factor }
            "04" -> load = b[0] * 100 / 255.0
            "0F" -> iatF = (b[0] - 40) * 9 / 5.0 + 32
            "06" -> stft = b[0] * 100 / 128.0 - 100
            "07" -> ltft = b[0] * 100 / 128.0 - 100
            "10" -> maf = (b[0] * 256 + b[1]) / 100.0
            "F8" -> { gear = Drivetrain.gear(b[0]); lockup = Drivetrain.locked(b[0]) }
            "ED" -> egrF = Drivetrain.egrF(b[0])
        }
    }
    @Synchronized fun voltage(s: String, now: Long = System.currentTimeMillis()) { Regex("[0-9]+(\\.[0-9]+)?").find(s)?.value?.toDoubleOrNull()?.let { volts = it; seen["V"] = now } }

    /** Values that have not been refreshed are cleared, so the screens show "--" and nothing is counted from old readings. */
    @Synchronized fun expire(now: Long) {
        fun old(key: String, maxMs: Long) = seen[key]?.let { now - it > maxMs } ?: false
        if (old("0D", 5000)) { rawMph = Double.NaN; mph = Double.NaN; instMpg = Double.NaN }
        if (old("10", 5000)) { maf = Double.NaN; instMpg = Double.NaN }
        if (old("0C", 5000)) rpm = Double.NaN
        if (old("06", 5000)) stft = Double.NaN
        if (old("04", 10000)) load = Double.NaN
        if (old("F8", 5000)) { gear = 0; lockup = false }
        if (old("ED", 10000)) egrF = Double.NaN
        if (old("05", 30000)) coolantF = Double.NaN
        if (old("0F", 30000)) iatF = Double.NaN
        if (old("07", 30000)) ltft = Double.NaN
        if (old("V", 90000)) volts = Double.NaN
    }

    @Synchronized fun setCodes(stored: List<String>, pending: List<String>) {
        val old = (storedCodes ?: emptyList()) + pendingCodes
        for (c in stored) if (c !in old) addEvent("Critical", "New trouble code $c")
        for (c in pending) if (c !in old && c !in stored) addEvent("Warn", "Pending trouble code $c")
        storedCodes = stored; pendingCodes = pending
        if (stored.isNotEmpty()) active["dtc"] = "Critical" else active.remove("dtc")
        if (pending.isNotEmpty() && stored.isEmpty()) active["dtcp"] = "Warn" else active.remove("dtcp")
    }

    private fun check(key: String, cond: Boolean, holdMs: Long, level: String, text: String, now: Long, known: Boolean = true) {
        if (!known) { since.remove(key); clearSince.remove(key); return }      // no reading is not the same as back to normal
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

    private fun nz(d: Double) = if (d.isNaN()) -999.0 else d
    private fun finishTrip() {
        tripOn = false
        val dur = (lastRun - startAt) / 1000
        if (dur < 120 && tripMiles < 0.2) { prefs?.edit()?.remove("curTrip")?.apply(); return }
        val o = JSONObject().put("start", startAt).put("dur", dur).put("miles", tripMiles).put("gal", tripGal)
            .put("cityMiles", cityMiles).put("cityGal", cityGal).put("hwyMiles", hwyMiles).put("hwyGal", hwyGal)
            .put("peakF", peakF).put("warmS", warmSecs).put("warmFrom", nz(warmFromF))
            .put("avgV", if (voltN > 0) voltSum / voltN else -999.0).put("net", nz(netLoaded())).put("alerts", tripAlerts)
        val tp = tirePsi()
        o.put("tp", JSONArray(tp.map { if (it.isNaN()) -1.0 else Math.round(it * 10) / 10.0 }))
        val arr = JSONArray(prefs?.getString("trips", "[]") ?: "[]"); arr.put(o)
        val keep = JSONArray(); for (i in maxOf(0, arr.length() - 50) until arr.length()) keep.put(arr.get(i))
        prefs?.edit()?.putString("trips", keep.toString())?.remove("curTrip")?.apply()
        logger?.invoke("""{"t":${System.currentTimeMillis()},"ev":"trip_end","miles":$tripMiles,"gal":$tripGal,"tire_psi":"${tirePsiText(tp)}"}""")
    }
    /** Average pressure per wheel (FL, FR, RL, RR) over the running trip. */
    @Synchronized fun tirePsi(): List<Double> = (0..3).map { if (tireN[it] > 0) tireSum[it] / tireN[it] else Double.NaN }
    fun tirePsiText(v: List<Double>) = v.joinToString(" ") { if (it.isNaN() || it < 0) "--" else String.format(Locale.US, "%.0f", it) }
    fun trips(): List<JSONObject> { val a = JSONArray(prefs?.getString("trips", "[]") ?: "[]"); return (0 until a.length()).map { a.getJSONObject(it) } }
    fun monthTotals(): Triple<Double, Double, Double> {
        val cal = Calendar.getInstance(); val y = cal.get(Calendar.YEAR); val m = cal.get(Calendar.MONTH)
        var mi = 0.0; var ga = 0.0
        for (o in trips()) { cal.timeInMillis = o.getLong("start"); if (cal.get(Calendar.YEAR) == y && cal.get(Calendar.MONTH) == m) { mi += o.getDouble("miles"); ga += o.getDouble("gal") } }
        if (tripOn) { mi += tripMiles; ga += tripGal }
        return Triple(mi, ga, if (ga > 0.05) mi / ga else Double.NaN)
    }

    private fun fmtT(s: Long) = "${s / 60} min ${s % 60} s"
    private fun warmCheck(): Chk {
        val past = trips().filter { it.getDouble("warmFrom") in 0.0..150.0 && it.getLong("warmS") > 0 }.map { it.getLong("warmS") }.sorted()
        val cur = if (warmSecs > 0) warmSecs else if (past.isNotEmpty()) past.last() else -1L
        if (cur < 0) return Chk("Warm-up", "Not measured yet", "info")
        val from = if (warmSecs > 0 && !warmFromF.isNaN()) ", from ${warmFromF.toInt()} °F" else ""
        if (past.size < 3) return Chk("Warm-up", "${fmtT(cur)}$from. Learning: ${past.size} of 3 cold starts", "info")
        val med = past[past.size / 2]
        return Chk("Warm-up", "${fmtT(cur)}$from, usual ${fmtT(med)}", if (cur in (med * 6 / 10)..(med * 15 / 10)) "ok" else "watch")
    }
    private fun trimCheck(): Chk {
        val v = netLoaded()
        val last = trips().lastOrNull()?.getDouble("net") ?: -999.0
        val x = if (!v.isNaN()) v else if (last > -900) last else Double.NaN
        if (x.isNaN()) return Chk("Fuel trim under load", "Collecting data", "info")
        return Chk("Fuel trim under load", String.format(Locale.US, "%+.1f %%, short plus long term", x), if (Math.abs(x) < 10) "ok" else "watch")
    }
    private fun chargeCheck(): Chk {
        val v = if (voltN > 0) voltSum / voltN else trips().lastOrNull()?.getDouble("avgV") ?: -999.0
        if (v < 0) return Chk("Charging", "Not measured yet", "info")
        return Chk("Charging", String.format(Locale.US, "%.1f V while running", v), if (v in 13.2..15.0) "ok" else "watch")
    }
    fun trackedSignals(): List<Chk> {
        val out = ArrayList<Chk>(); out += warmCheck()
        val t = coolantF
        out += if (t.isNaN()) Chk("Coolant", "Not read yet", "info") else Chk("Coolant", "${t.toInt()} °F now, peak ${peakF.toInt()} °F this trip", if (t < 160) "info" else if (t < 205) "ok" else "watch")
        out += trimCheck(); out += chargeCheck()
        out += Chk("Fuel economy", String.format(Locale.US, "City %s, highway %s mpg, estimate", fmtM(cityMpg()), fmtM(hwyMpg())), "info")
        out += Chk("Adapter link", "${Stat.drops} reconnects, longest gap ${String.format(Locale.US, "%.0f", Stat.maxGap / 1000.0)} s", "info")
        return out
    }
    private fun fmtM(d: Double) = if (d.isNaN()) "--" else String.format(Locale.US, "%.1f", d)
    fun preTrip(): List<Chk> {
        val out = ArrayList<Chk>(); val st = storedCodes
        out += if (st == null) Chk("Trouble codes", "Not checked yet", "info")
            else if (st.isEmpty() && pendingCodes.isEmpty()) Chk("Trouble codes", "None stored or pending", "ok")
            else Chk("Trouble codes", (st + pendingCodes).joinToString(", "), "warn")
        val rv = if (!restVolts.isNaN()) restVolts else if (rpm < 300 && !volts.isNaN()) volts else Double.NaN
        out += if (rv.isNaN()) Chk("Battery at rest", "Not measured yet", "info")
            else Chk("Battery at rest", String.format(Locale.US, "%.1f V", rv), if (rv >= 12.4) "ok" else if (rv >= 12.0) "watch" else "warn")
        out += warmCheck(); out += trimCheck(); out += chargeCheck()
        val left = fuelLeft()
        out += Chk("Fuel", String.format(Locale.US, "About %.1f gal, %.0f miles (estimate)", left, rangeMiles()), if (left >= 8) "ok" else if (left >= 4) "watch" else "warn")
        val tires = (0..3).map { Tpms.view(it) }
        val detail = if (tires.all { it.state == TireState.WAITING }) "No readings yet" else
            tires.mapIndexed { i, v -> Tpms.SHORT[i] + " " + (if (v.psi.isNaN()) "--" else String.format(Locale.US, "%.0f", v.psi)) }.joinToString(", ") + " psi" + (if (tires.any { it.state == TireState.OLD }) ", last heard" else "")
        out += Chk("Tire pressures", detail, when {
            tires.any { it.state == TireState.UNCONFIRMED || it.state == TireState.UNREADABLE } -> "watch"
            tires.all { it.state == TireState.UPDATED } -> "ok"
            else -> "info" })
        return out
    }

    /** Called once per second. */
    @Synchronized fun tick(now: Long, gpsMph: Double = Double.NaN, gpsAccM: Double = Double.NaN) {
        // real time since the last tick; a clock jump or a long freeze never adds more than 3 s
        val dtSec = if (lastTick == 0L) 1.0 else ((now - lastTick) / 1000.0).coerceIn(0.0, 3.0)
        lastTick = now
        expire(now)
        if (Tire.sample(rawMph, gpsMph, gpsAccM)) {
            saveTire()
            logger?.invoke("""{"t":$now,"ev":"tire","factor":${"%.3f".format(Locale.US, Tire.factor)},"measured":${"%.3f".format(Locale.US, Tire.lastMeasured)}}""")
        } else if (now - lastTireSave > 30000) { lastTireSave = now; saveTire() }
        val tf = Tire.flagged()
        if (tf && !active.containsKey("tire")) { active["tire"] = "Watch"; addEvent("Watch", "Tire speed factor is ${"%.3f".format(Locale.US, Tire.factor)}, more than 2 % from 1.05") }
        if (!tf && active.containsKey("tire")) { active.remove("tire"); addEvent("Info", "Tire speed factor back within 2 % of 1.05") }
        val on = rpm > 300
        // time since the engine was last seen running (negative if the clock was set back)
        val idle = now - lastRun
        val longGap = idle > TRIP_GAP || idle < -TRIP_GAP
        if (on) {
            if (wasOn && longGap) { wasOn = false; finishTrip() }     // the unit slept or restarted: close the old trip first
            lastRun = now
            if (!wasOn) {
                wasOn = true; tripOn = true; startAt = now; tripStartAt = now; warmDone = false; warmSecs = -1; warmFromF = coolantF; peakF = 0.0
                tripMiles = 0.0; tripGal = 0.0; tireSum.fill(0.0); tireN.fill(0); cityMiles = 0.0; cityGal = 0.0; hwyMiles = 0.0; hwyGal = 0.0
                loadedSum = 0.0; loadedN = 0; voltSum = 0.0; voltN = 0; tripAlerts = 0; netWin.clear()
                winMiles = 0.0; winGal = 0.0; winT = 0.0; winMin = 999.0
                for (i in 0..3) { bucketSum[i] = 0.0; bucketN[i] = 0 }
                if (offWin.isNotEmpty()) restVolts = offWin.sorted()[offWin.size / 2]
            }
        } else {
            // engine known to be off: end the trip after 30 s. No data at all (adapter dropped): wait 5 minutes.
            if (wasOn && lastTripSave < lastRun) saveTrip(now)        // engine just stopped: the unit may lose power next
            if (wasOn && (longGap || (!rpm.isNaN() && idle > 30000))) { wasOn = false; finishTrip() }
            if (!volts.isNaN() && !(wasOn && rpm.isNaN())) { offWin.add(volts); if (offWin.size > 20) offWin.removeAt(0) }
            return
        }
        if (!coolantF.isNaN() && coolantF > peakF) peakF = coolantF
        if (!warmDone && !coolantF.isNaN() && coolantF >= 170) {
            warmDone = true
            if (!warmFromF.isNaN() && warmFromF < 150) { warmSecs = (now - startAt) / 1000; addEvent("Info", "Warm-up done in ${fmtT(warmSecs)}, from ${warmFromF.toInt()} °F") }
        }
        val trims = (if (stft.isNaN()) 0.0 else stft) + (if (ltft.isNaN()) 0.0 else ltft)
        val fresh = !mph.isNaN() && !maf.isNaN()          // count miles and fuel only while both are current
        val gph = if (maf.isNaN()) 0.0 else maf * 0.0875 * (1 + trims / 100)     // 14.7:1 air-fuel ratio, 2,800 g per gallon
        val speed = if (mph.isNaN()) 0.0 else mph
        if (fresh) {
            val dt = dtSec / 3600
            tripGal += gph * dt; tripMiles += speed * dt; fuelUsed += gph * dt
            winGal += gph * dt; winMiles += speed * dt; winT += dtSec; winMin = minOf(winMin, speed)
        }
        if (winT >= 60) {
            // highway: the 60 s average is 50 mph or more and speed never fell below 40 mph
            if (winMiles * 3600 / winT >= 50 && winMin >= 40) { hwyMiles += winMiles; hwyGal += winGal } else { cityMiles += winMiles; cityGal += winGal }
            winMiles = 0.0; winGal = 0.0; winT = 0.0; winMin = 999.0
        }
        val inst = if (speed >= 3 && gph > 0.2) speed / gph else Double.NaN
        instMpg = if (inst.isNaN()) Double.NaN else if (instMpg.isNaN()) inst else instMpg * 0.7 + inst * 0.3
        if (now - lastSave > 30000) { lastSave = now; prefs?.edit()?.putFloat("fuelUsed", fuelUsed.toFloat())?.apply() }
        if (!volts.isNaN() && rpm > 500) { voltSum += volts; voltN++ }
        if (!stft.isNaN() && !ltft.isNaN() && !load.isNaN()) {
            val k = if (load < 20) 0 else if (load < 40) 1 else if (load < 60) 2 else 3
            bucketSum[k] += stft + ltft; bucketN[k]++
            if (load >= 25 && speed >= 3) { loadedSum += stft + ltft; loadedN++; netWin.add(stft + ltft); if (netWin.size > 60) netWin.removeAt(0) }
        }
        val nm = if (netWin.size >= 20) netWin.average() else 0.0
        check("cool_crit", !coolantF.isNaN() && coolantF >= 220, 30000, "Critical", "Coolant reached 220 °F. Stop safely and check", now, !coolantF.isNaN())
        check("cool_warn", !coolantF.isNaN() && coolantF >= 210, 60000, "Warn", "Coolant above 210 °F", now, !coolantF.isNaN())
        check("trim", nm >= if (active.containsKey("trim")) 7.0 else 10.0, 0, "Watch", "Net fuel trim above +10 % under load", now, !stft.isNaN() && !ltft.isNaN())
        check("volt_low", rpm > 500 && !volts.isNaN() && volts < 13.2, 120000, "Warn", "Charging voltage below 13.2 V", now, !volts.isNaN())
        check("volt_high", !volts.isNaN() && volts > 15.0, 30000, "Warn", "Charging voltage above 15 V", now, !volts.isNaN())
        if (now - lastTripSave >= 5000) saveTrip(now)
    }
}
