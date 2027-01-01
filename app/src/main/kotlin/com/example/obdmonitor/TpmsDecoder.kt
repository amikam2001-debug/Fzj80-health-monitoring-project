package com.example.obdmonitor

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One radio message from a tire sensor: the 7 data bytes and the frequency it was heard on. */
class TpmsMsg(val data: IntArray, val freqHz: Int, val quality: Double,
              val levelDb: Double = Double.NaN, val snrDb: Double = Double.NaN) {   // strength, and how far above the noise
    fun hex() = data.joinToString("") { "%02x".format(it) }
}

/**
 * Finds CAREUD U912 sensor messages in a stream of 8-bit I/Q samples (FSK, Manchester, 52.45 us chips,
 * sync word 0x669996a6, 7 data bytes and a CRC-16 with polynomial 0x1021). Worked out from recordings of this truck.
 */
class TpmsDecoder(private val tunedHz: Int, private val onMessage: (TpmsMsg) -> Unit) {
    /** Called with the channel frequency when a clear sensor message could not be read, in neither of its two copies. */
    var onUnreadable: (Int) -> Unit = {}
    /** How many times something that looked like the start of a message was heard. */
    var candidates = 0; private set
    private var okAt = -10L * RATE; private var badAt = -1L; private var badHz = 0
    companion object {
        const val RATE = 250000
        private const val CHIP = RATE * 52.45e-6             // samples per chip, about 13.11
        private const val TONE = 19250                       // the two FSK tones are this far from the carrier
        private const val WIN = 13                           // tone filter length, one chip
        private const val STEP = 3                           // the sync search looks at every third sample
        private const val TAPS = 140                         // 32 sync chips at that spacing
        private const val RING = 1 shl 18                    // about one second of samples
        private const val SYNC = 0x669996a6L
        private val CENTRES = intArrayOf(433_903_000, 433_938_000)   // three sensors sit near the first, the front right one near the second
        private val SY = DoubleArray(32) { if ((SYNC shr (31 - it)) and 1L == 1L) 1.0 else -1.0 }
        fun crc16(b: IntArray, n: Int): Int {
            var c = 0
            for (i in 0 until n) { c = c xor (b[i] shl 8); repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x1021) and 0xFFFF else (c shl 1) and 0xFFFF } }
            return c
        }
    }

    private val ringI = FloatArray(RING); private val ringQ = FloatArray(RING)
    private var count = 0L
    private var held = -1
    private val template = DoubleArray(TAPS).also { t ->
        for (i in 0 until TAPS) t[i] = SY[minOf((i * STEP / CHIP).toInt(), 31)]
        val m = t.average(); for (i in 0 until TAPS) t[i] -= m
    }
    private val templateNorm = sqrt(template.sumOf { it * it })
    // The sync pattern is flat for stretches, so matching it only needs the running total at the ends of each stretch.
    // This gives the same result as multiplying all 140 points, for a sixth of the work.
    private val runSign: DoubleArray; private val runFrom: IntArray; private val runTo: IntArray
    private val signMean: Double
    init {
        val raw = DoubleArray(TAPS) { SY[minOf((it * STEP / CHIP).toInt(), 31)] }
        signMean = raw.average()
        val starts = (0 until TAPS).filter { it == 0 || raw[it] != raw[it - 1] }
        runFrom = starts.toIntArray()
        runTo = IntArray(starts.size) { if (it + 1 < starts.size) starts[it + 1] else TAPS }
        runSign = DoubleArray(starts.size) { raw[starts[it]] }
    }

    /** A tone filter: mixes the tone down to zero and adds up one chip's worth of samples. */
    private class Tone(hz: Double) {
        private val dr = cos(-2 * Math.PI * hz / RATE); private val di = sin(-2 * Math.PI * hz / RATE)
        private var cr = 1.0; private var ci = 0.0; private var k = 0; private var n = 0
        private val br = DoubleArray(WIN); private val bi = DoubleArray(WIN)
        var sr = 0.0; var si = 0.0
        fun push(i: Double, q: Double) {
            val xr = i * cr - q * ci; val xi = i * ci + q * cr
            sr += xr - br[k]; si += xi - bi[k]; br[k] = xr; bi[k] = xi; if (++k == WIN) k = 0
            val t = cr * dr - ci * di; ci = cr * di + ci * dr; cr = t
            if (++n == 4096) { n = 0; val m = sqrt(cr * cr + ci * ci); cr /= m; ci /= m }
        }
        fun level() = sqrt(sr * sr + si * si)
    }

    private inner class Channel(val centreHz: Int) {
        val lo = Tone((centreHz - tunedHz - TONE).toDouble()); val hi = Tone((centreHz - tunedHz + TONE).toDouble())
        val win = DoubleArray(TAPS); var pos = 0; var sum = 0.0; var sumSq = 0.0
        val total = DoubleArray(256); var n = 0                  // running total of the last 256 values
        var floor = 0.0                                          // the usual level when nothing is sending
        var best = 0.0; var bestAt = -1L
        fun sample(i: Double, q: Double, search: Boolean) {
            lo.push(i, q); hi.push(i, q)
            if (!search) return
            val h = hi.level(); val l = lo.level()
            val s = h - l
            floor += if (floor == 0.0) h + l else (minOf(h + l, 3 * floor) - floor) / 65536
            val old = win[pos]; sum += s - old; sumSq += s * s - old * old
            win[pos] = s; if (++pos == TAPS) pos = 0
            n++; total[n and 255] = total[(n - 1) and 255] + s
            val mean = sum / TAPS; val spread = sumSq - mean * sum
            var r = 0.0
            if (spread > 1e-9) {
                val from = n - TAPS
                var d = -signMean * (total[n and 255] - total[from and 255])
                for (k in runSign.indices) d += runSign[k] * (total[(from + runTo[k]) and 255] - total[(from + runFrom[k]) and 255])
                if (d > 0) r = d / (sqrt(spread) * templateNorm)
            }
            if (r > 0.68 && r > best) { best = r; bestAt = count - (TAPS - 1L) * STEP - WIN + 1 }
            if (best > 0 && count - (bestAt + TAPS * STEP) > 600) { candidates++; pending.add(Cand(bestAt, centreHz, floor)); best = 0.0 }
        }
    }

    private class Cand(val start: Long, val centreHz: Int, val floor: Double)
    private val pending = ArrayList<Cand>()
    private val channels = Array(CENTRES.size) { Channel(CENTRES[it]) }
    private var lastHex = ""; private var lastAt = -10L * RATE

    /** Feed raw samples as they come from the receiver: I, Q, I, Q, unsigned bytes. */
    fun feed(b: ByteArray, len: Int) {
        var p = 0
        while (p < len) {
            val byte = b[p++].toInt() and 255
            if (held < 0) { held = byte; continue }                // a network read can end between I and Q
            val i = held - 127.4f; val q = byte - 127.4f
            held = -1
            val at = (count and (RING - 1L)).toInt(); ringI[at] = i; ringQ[at] = q
            val search = count % STEP == 0L
            for (k in channels.indices) channels[k].sample(i.toDouble(), q.toDouble(), search)
            count++
            if (pending.isNotEmpty() && count - pending[0].start > 2900) decode(pending.removeAt(0))
            if (badAt >= 0 && count - badAt > 2 * RATE) { badAt = -1; onUnreadable(badHz) }
        }
    }

    /** Tone level difference (or sum) for every sample of a stretch of the ring buffer. */
    private fun soft(from: Long, n: Int, centreHz: Int, sumInstead: Boolean): DoubleArray {
        val lo = Tone((centreHz - tunedHz - TONE).toDouble()); val hi = Tone((centreHz - tunedHz + TONE).toDouble())
        val out = DoubleArray(n)
        for (k in 0 until n + WIN - 1) {
            val at = ((from + k) and (RING - 1L)).toInt()
            lo.push(ringI[at].toDouble(), ringQ[at].toDouble()); hi.push(ringI[at].toDouble(), ringQ[at].toDouble())
            if (k >= WIN - 1) out[k - WIN + 1] = if (sumInstead) hi.level() + lo.level() else hi.level() - lo.level()
        }
        return out
    }

    private fun decode(c: Cand) {
        val lead = 40; val n = 2500
        val from = c.start - lead
        if (from < 0 || count - from >= RING) return
        var clear = false
        for (df in intArrayOf(0, -3000, 3000, -6000, 6000)) {
            val s = soft(from, n, c.centreHz + df, false)
            var bestScore = -1.0; var bestOff = 0; var bestCh = CHIP; var bestSync = 0.0; var bestQ = 0.0
            var ch = 12.90
            val v = DoubleArray(176)
            while (ch <= 13.301) {
                for (d in -10..10) {
                    var norm = 0.0; var dot = 0.0; var diff = 0.0; var total = 1e-9
                    for (k in 0 until 176) {
                        val idx = (lead + d + k * ch).roundToInt()
                        v[k] = if (idx in 0 until n) s[idx] else 0.0
                    }
                    for (k in 0 until 32) { dot += v[k] * SY[k]; norm += v[k] * v[k] }
                    for (k in 32 until 176 step 2) { diff += abs(v[k] - v[k + 1]); total += abs(v[k]) + abs(v[k + 1]) }
                    val sync = dot / (sqrt(norm) * sqrt(32.0) + 1e-9); val q = diff / total
                    if (sync + q > bestScore) { bestScore = sync + q; bestOff = lead + d; bestCh = ch; bestSync = sync; bestQ = q }
                }
                ch += 0.0125
            }
            if (bestSync > 0.85 && bestQ > 0.7) clear = true
            if (bestSync < 0.6 || bestQ < 0.55) continue
            val llr = DoubleArray(72) { b ->
                val a = (bestOff + (32 + 2 * b) * bestCh).roundToInt(); val z = (bestOff + (33 + 2 * b) * bestCh).roundToInt()
                if (a in 0 until n && z in 0 until n) s[a] - s[z] else 0.0
            }
            val bytes = IntArray(9)
            for (b in 0 until 72) if (llr[b] > 0) bytes[b / 8] = bytes[b / 8] or (0x80 shr (b % 8))
            val weak = (0 until 72).sortedBy { abs(llr[it]) }.take(4)
            for (flip in -1 until weak.size) {                    // as received first, then with one doubtful bit turned
                val t = bytes.copyOf()
                if (flip >= 0) { if (bestQ < 0.65) break; val b = weak[flip]; t[b / 8] = t[b / 8] xor (0x80 shr (b % 8)) }
                if (((t[7] shl 8) or t[8]) != crc16(t, 7) || ((t[0] - t[4]) and 15) != 10) continue
                deliver(t.copyOf(7), c, df, from + bestOff, (176 * bestCh).toInt(), bestQ)
                return
            }
        }
        if (clear && badAt < 0 && c.start - okAt > 2 * RATE) { badAt = c.start; badHz = c.centreHz }
    }

    private fun deliver(data: IntArray, c: Cand, df: Int, start: Long, length: Int, q: Double) {
        okAt = start; badAt = -1
        val hex = data.joinToString("") { "%02x".format(it) }
        if (hex == lastHex && start - lastAt < 2 * RATE) { lastAt = start; return }      // the second copy of the same message
        lastHex = hex; lastAt = start
        var freq = c.centreHz + df; var top = -1.0
        for (e in -8000..8000 step 1000) {
            val level = soft(start, length, c.centreHz + e, true).sum()
            if (level > top) { top = level; freq = c.centreHz + e }
        }
        val amplitude = soft(start, length, freq, true).average() / WIN          // in the receiver's 8-bit steps
        val db = 20 * log10(amplitude / 127.4 + 1e-9)
        val snr = if (c.floor > 0) 20 * log10(amplitude * WIN / c.floor + 1e-9) else Double.NaN
        onMessage(TpmsMsg(data, freq, q, db, snr))
    }
}
