package com.example.obdmonitor

/** Corrects the truck's speed for bigger tires. It starts at 1.05 (LT285/75R16 against the stock 275/70R16) and follows GPS slowly.
 *  A second counts only when GPS speed is above 50 mph, both speeds changed less than 2 mph over the last 20 s and GPS accuracy is better than 15 m.
 *  After 5 minutes of such seconds the factor moves toward the measured value by at most 0.01. No Android code here, so it can be tested on its own. */
object Tire {
    const val START = 1.05
    const val MIN_MPH = 50.0
    const val MAX_SPREAD = 2.0
    const val MAX_ACC_M = 15.0
    const val WINDOW = 20
    const val NEEDED = 300
    const val STEP = 0.01
    const val LOW = 0.95
    const val HIGH = 1.15
    const val FLAG = 0.02

    @Volatile var factor = START
    @Volatile var sumObd = 0.0
    @Volatile var sumGps = 0.0
    @Volatile var seconds = 0
    @Volatile var lastMeasured = Double.NaN
    private val obdWin = ArrayDeque<Double>()
    private val gpsWin = ArrayDeque<Double>()

    /** Call once per second. obd = the truck's uncorrected speed in mph, gps = GPS speed in mph; NaN when not fresh.
     *  Returns true when the factor was just updated. */
    @Synchronized fun sample(obd: Double, gps: Double, accM: Double): Boolean {
        if (obd.isNaN() || gps.isNaN() || accM.isNaN() || accM >= MAX_ACC_M || gps <= MIN_MPH || obd <= 0.0) { obdWin.clear(); gpsWin.clear(); return false }
        obdWin.addLast(obd); gpsWin.addLast(gps)
        if (obdWin.size > WINDOW) { obdWin.removeFirst(); gpsWin.removeFirst() }
        if (obdWin.size < WINDOW) return false
        if (obdWin.maxOf { it } - obdWin.minOf { it } >= MAX_SPREAD || gpsWin.maxOf { it } - gpsWin.minOf { it } >= MAX_SPREAD) return false
        sumObd += obd; sumGps += gps; seconds++
        if (seconds < NEEDED) return false
        lastMeasured = sumGps / sumObd
        factor = (factor + (lastMeasured - factor).coerceIn(-STEP, STEP)).coerceIn(LOW, HIGH)
        sumObd = 0.0; sumGps = 0.0; seconds = 0
        return true
    }

    /** True when the factor is more than 2 % away from the starting value. */
    fun flagged() = Math.abs(factor / START - 1.0) > FLAG

    @Synchronized fun restore(f: Double, obd: Double, gps: Double, n: Int) {
        factor = (Math.round(f * 10000) / 10000.0).coerceIn(LOW, HIGH); sumObd = obd; sumGps = gps; seconds = n; obdWin.clear(); gpsWin.clear()
    }
    @Synchronized fun reset() { restore(START, 0.0, 0.0, 0); lastMeasured = Double.NaN }
}
