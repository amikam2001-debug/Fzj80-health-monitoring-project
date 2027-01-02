package com.example.obdmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import java.io.File
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val BG = 0xFF0E1A22.toInt()
private const val CARD = 0xFF15252F.toInt()
private const val LINE = 0xFF2B4452.toInt()
private const val INK = 0xFFE9F1F3.toInt()
private const val DIM = 0xFF9AB3BE.toInt()
private const val AMBER = 0xFFF2B84B.toInt()
private const val GREEN = 0xFF6FDCAE.toInt()
private const val GREY = 0xFF6B8794.toInt()
private const val AMBER_LINE = 0xFFA87A1C.toInt()
private const val TILE = 0xFF1E3440.toInt()
private const val VERSION = "2.7"
private val CORNERS = arrayOf("Top right", "Bottom right", "Bottom left", "Top left")      // same order as the overlay in ObdService
private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("obd", MODE_PRIVATE) }
    private var u = 1f
    private var tab = 0
    private var compact = false                    // narrow window, for example one half of the unit's split screen
    private lateinit var tabKeys: List<String>
    private var dExt: TextView? = null
    private lateinit var dSens: TextView
    private lateinit var content: FrameLayout
    private lateinit var navItems: List<TextView>
    private lateinit var hdrChip: TextView; private lateinit var hdrAdapter: TextView; private lateinit var hdrDot: View
    private lateinit var views: List<View>
    private lateinit var dCoolNum: TextView; private lateinit var dCoolChip: TextView; private lateinit var zone: ZoneBar; private lateinit var spark: Spark
    private lateinit var dLoad: TextView; private lateinit var dLoadNote: TextView; private lateinit var dIat: TextView; private lateinit var dIatNote: TextView
    private lateinit var dMpg: TextView; private lateinit var dTrip: TextView; private lateinit var dCity: TextView; private lateinit var dHwy: TextView
    private lateinit var dFuel: TextView; private lateinit var dFuelFill: View; private lateinit var dFuelRest: View; private lateinit var dRange: TextView
    private lateinit var dBatt: TextView; private lateinit var dBattNote: TextView
    private lateinit var dGear: TextView; private lateinit var dLock: TextView; private lateinit var dEgr: TextView
    private lateinit var dStft: TextView; private lateinit var dLtft: TextView; private lateinit var dTrimNote: TextView
    private lateinit var dEvents: LinearLayout; private lateinit var alertsList: LinearLayout; private lateinit var diag: TextView
    private var shownEvents = -1

    private fun px(x: Float) = (x * u).toInt()
    private fun tv(s: String, size: Float, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, size * u); setTextColor(color); includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun box(color: Int, stroke: Int, radius: Float) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius * u; if (stroke != 0) setStroke(maxOf(1, px(1f)), stroke)
    }
    private fun card() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = box(CARD, LINE, 16f); setPadding(px(22f), px(22f), px(22f), px(22f)) }
    private fun wl(weight: Float, left: Int = 0) = LinearLayout.LayoutParams(0, MATCH, weight).apply { setMargins(left, 0, 0, 0) }
    private fun vl(h: Int, top: Int = 0, weight: Float = 0f) = LinearLayout.LayoutParams(MATCH, h, weight).apply { setMargins(0, top, 0, 0) }
    private fun fmt(d: Double, dec: Int = 0, plus: Boolean = false) = if (d.isNaN()) "--" else String.format(Locale.US, if (plus) "%+.${dec}f" else "%.${dec}f", d)
    private fun ago(t: Long): String { val s = (System.currentTimeMillis() - t) / 1000; return if (s < 60) "just now" else if (s < 3600) "${s / 60} min ago" else "${s / 3600} h ago" }

    private fun setChip(c: TextView, label: String, level: String) {
        val (bg, fg, st) = when (level.lowercase()) {
            "ok" -> Triple(0xFF12302A.toInt(), 0xFF6FDCAE.toInt(), 0xFF2F8A69.toInt())
            "watch" -> Triple(0xFF2D2610.toInt(), 0xFFF2B84B.toInt(), 0xFFA87A1C.toInt())
            "warn" -> Triple(0xFF3A2212.toInt(), 0xFFFF9A5B.toInt(), 0xFFB5602B.toInt())
            "critical" -> Triple(0xFF3B1512.toInt(), 0xFFFF7A6B.toInt(), 0xFFC9473A.toInt())
            else -> Triple(0xFF122B3D.toInt(), 0xFF8FCAF5.toInt(), 0xFF2F6F9F.toInt())
        }
        c.text = label; c.setTextColor(fg); c.background = box(bg, st, 999f)
        c.setPadding(px(14f), px(5f), px(14f), px(5f)); c.gravity = Gravity.CENTER
    }
    private fun chip(label: String, level: String) = tv(label, 15f, INK, true).also { setChip(it, label, level) }

    /** Coolant range bar: blue, green, amber, red over 100 to 260 F, with a marker. */
    inner class ZoneBar(c: Context) : View(c) {
        var tF = Double.NaN
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(cv: Canvas) {
            val w = width.toFloat(); val top = 14f * u; val bar = 12f * u
            val clip = Path().apply { addRoundRect(RectF(0f, top, w, top + bar), bar / 2, bar / 2, Path.Direction.CW) }
            cv.save(); cv.clipPath(clip)
            var x0 = 0f
            for ((frac, col) in listOf(0.4375f to 0xFF2F6F9F.toInt(), 0.625f to 0xFF3FAE86.toInt(), 0.75f to 0xFFD9A032.toInt(), 1f to 0xFFC9473A.toInt())) {
                p.color = col; cv.drawRect(x0, top, w * frac, top + bar, p); x0 = w * frac
            }
            cv.restore()
            if (!tF.isNaN()) {
                val x = w * ((tF - 100) / 160).coerceIn(0.0, 1.0).toFloat()
                p.color = INK; cv.drawPath(Path().apply { moveTo(x - 7 * u, 0f); lineTo(x + 7 * u, 0f); lineTo(x, 12 * u); close() }, p)
            }
            p.color = DIM; p.textSize = 14f * u
            val y = top + bar + 20f * u
            p.textAlign = Paint.Align.LEFT; cv.drawText("100", 0f, y, p)
            p.textAlign = Paint.Align.CENTER
            cv.drawText("170", w * 0.4375f, y, p); cv.drawText("200", w * 0.625f, y, p); cv.drawText("220", w * 0.75f, y, p)
            p.textAlign = Paint.Align.RIGHT; cv.drawText("260", w, y, p)
        }
    }

    /** Coolant over the last 10 minutes. */
    inner class Spark(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(cv: Canvas) {
            val w = width.toFloat(); val hh = height.toFloat()
            fun y(t: Double) = (hh - (t - 120) / 100.0 * hh).toFloat().coerceIn(3f, hh - 3f)
            p.style = Paint.Style.FILL; p.color = 0x245FD0A0; cv.drawRect(0f, y(200.0), w, y(170.0), p)
            val all = Monitor.history(); if (all.size < 2) return
            val t0 = all.last().first - 600000; val data = all.filter { it.first >= t0 }; if (data.size < 2) return
            val path = Path()
            data.forEachIndexed { i, pt -> val x = ((pt.first - t0) / 600000.0 * w).toFloat(); if (i == 0) path.moveTo(x, y(pt.second)) else path.lineTo(x, y(pt.second)) }
            p.style = Paint.Style.STROKE; p.strokeWidth = 4f * u; p.strokeJoin = Paint.Join.ROUND
            p.shader = LinearGradient(0f, 0f, w, 0f, 0xFF5AA9E6.toInt(), 0xFF5FD0A0.toInt(), Shader.TileMode.CLAMP)
            cv.drawPath(path, p); p.shader = null
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val dm = resources.displayMetrics
        val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val sb = if (sbId > 0) resources.getDimensionPixelSize(sbId) else 0
        // Window width, not screen width: in split screen the window is only half as wide.
        var ww = dm.widthPixels
        if (Build.VERSION.SDK_INT >= 30) ww = minOf(ww, windowManager.currentWindowMetrics.bounds.width())
        ww = minOf(ww, (resources.configuration.screenWidthDp * dm.density).toInt().coerceAtLeast(300))
        compact = ww < 960
        u = if (compact) ww / 640f else minOf(dm.widthPixels / 1280f, (dm.heightPixels - sb) / 768f)
        tabKeys = if (compact) listOf("drive", "tires", "sensors", "alerts", "settings") else listOf("drive", "trends", "alerts", "trips", "tires", "sensors", "settings")
        if (Stat.state == "Stopped") Tpms.load(prefs.getString("tpms", null))
        Tpms.onSave = { prefs.edit().putString("tpms", it).apply() }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        root.addView(headerBar(), vl(px(if (compact) 60f else 68f)))
        content = FrameLayout(this)
        root.addView(content, vl(0, 0, 1f))
        root.addView(navBar(), vl(px(if (compact) 64f else 76f)))
        views = tabKeys.map { when (it) { "drive" -> driveView(); "trends" -> trendsView(); "alerts" -> alertsView(); "trips" -> tripsView(); "tires" -> tiresView(); "sensors" -> sensorsView(); else -> settingsView() } }
        setContentView(root)
        show(tabKeys.indexOf(b?.getString("tabKey")).coerceAtLeast(0))
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putString("tabKey", tabKeys[tab]) }

    private fun headerBar(): View {
        val hb = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(28f), 0, px(28f), 0); setBackgroundColor(BG) }
        hb.addView(tv(if (compact) "FZJ80" else "FZJ80 Health", 22f, INK, true), LinearLayout.LayoutParams(0, WRAP, 1f))
        hdrChip = tv("", if (compact) 16f else 18f, INK, true); hb.addView(hdrChip, LinearLayout.LayoutParams(WRAP, WRAP))
        val right = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL or Gravity.END }
        hdrDot = View(this); right.addView(hdrDot, LinearLayout.LayoutParams(px(10f), px(10f)).apply { setMargins(0, 0, px(10f), 0) })
        hdrAdapter = tv("", if (compact) 14f else 16f, DIM); right.addView(hdrAdapter)
        hb.addView(right, LinearLayout.LayoutParams(0, WRAP, 1f))
        return hb
    }

    private fun navBar(): View {
        val n = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(BG) }
        navItems = tabKeys.mapIndexed { i, k ->
            tv(mapOf("drive" to "Drive", "trends" to "Trends", "alerts" to "Alerts", "trips" to "Trips", "tires" to "Tires", "sensors" to "Sensors", "settings" to "Settings")[k]!!, if (compact) 17f else 19f, DIM, true).apply { gravity = Gravity.CENTER; setOnClickListener { show(i) } }
        }
        navItems.forEach { n.addView(it, LinearLayout.LayoutParams(0, MATCH, 1f)) }
        return n
    }

    private fun show(i: Int) {
        tab = i; content.removeAllViews(); content.addView(views[i], FrameLayout.LayoutParams(MATCH, MATCH))
        navItems.forEachIndexed { k, t -> t.setTextColor(if (k == i) AMBER else DIM); t.setBackgroundColor(if (k == i) 0xFF142631.toInt() else BG) }
        shownEvents = -1; lastSlow = 0; refresh()
    }

    private fun placeholder(msg: String): View = FrameLayout(this).apply { addView(tv(msg, 22f, DIM).apply { gravity = Gravity.CENTER; setPadding(px(60f), 0, px(60f), 0) }, FrameLayout.LayoutParams(MATCH, MATCH)) }

    private fun driveView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(28f), px(20f), px(28f), px(20f)) }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(row1, vl(0, 0, 360f)); root.addView(row2, vl(0, px(20f), 204f))
        val g = px(20f)
        // coolant
        val c1 = card()
        c1.addView(tv("Coolant temperature", 18f, DIM)); dCoolChip = chip("--", "info")
        c1.addView(dCoolChip, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(0, px(8f), 0, 0) })
        val nr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        dCoolNum = tv("--", 88f, INK, true); nr.addView(dCoolNum); nr.addView(tv("°F", 24f, DIM).apply { setPadding(px(8f), 0, 0, px(8f)) })
        c1.addView(nr, vl(WRAP, px(14f)))
        zone = ZoneBar(this); c1.addView(zone, vl(px(46f), px(12f)))
        spark = Spark(this); c1.addView(spark, vl(0, px(10f), 1f))
        val cap = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cap.addView(tv("10 min ago", 14f, DIM)); cap.addView(tv("170–200 °F shaded", 14f, DIM).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP, 1f)); cap.addView(tv("Now", 14f, DIM))
        c1.addView(cap, vl(WRAP, px(8f)))
        row1.addView(c1, wl(290f))
        val tp = tirePanel(); row1.addView(tp, wl(300f, g))
        // load and intake temperature
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun small(label: String, unit: String): Triple<TextView, TextView, LinearLayout> {
            val c = card(); c.setPadding(px(14f), px(14f), px(14f), px(14f)); c.addView(tv(label, 18f, DIM))
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
            val n = tv("--", 60f, INK, true); r.addView(n); r.addView(tv(unit, 24f, DIM).apply { setPadding(px(8f), 0, 0, px(6f)) })
            c.addView(r, vl(WRAP, px(10f))); val note = tv("", 17f, GREEN); c.addView(note, vl(WRAP, px(8f)))
            return Triple(n, note, c)
        }
        val a = small("Engine load", "%"); dLoad = a.first; dLoadNote = a.second
        val b2 = small("Intake air temperature", "°F"); dIat = b2.first; dIatNote = b2.second
        col.addView(a.third, vl(0, 0, 1f)); col.addView(b2.third, vl(0, g, 1f))
        row1.addView(col, wl(190f, g))
        // fuel economy
        val c3 = card(); c3.addView(tv("Fuel economy", 18f, DIM))
        val mr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        dMpg = tv("--", 76f, INK, true); mr.addView(dMpg); mr.addView(tv("mpg now", 24f, DIM).apply { setPadding(px(8f), 0, 0, px(8f)) })
        c3.addView(mr, vl(WRAP, px(12f)))
        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun stat(label: String): TextView { val s = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; val n = tv("--", 40f, INK, true); s.addView(n); s.addView(tv(label, 17f, DIM), vl(WRAP, px(6f))); stats.addView(s, LinearLayout.LayoutParams(0, WRAP, 1f)); return n }
        dTrip = stat("Trip"); dCity = stat("City"); dHwy = stat("Highway")
        c3.addView(stats, vl(WRAP, px(14f)))
        val fr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fr.addView(tv("Fuel left (estimate)", 17f, INK), LinearLayout.LayoutParams(0, WRAP, 1f)); dFuel = tv("--", 17f, INK, true); fr.addView(dFuel)
        c3.addView(fr, vl(WRAP, px(14f)))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = box(BG, 0, 6f) }
        dFuelFill = View(this).apply { background = box(AMBER, 0, 6f) }; dFuelRest = View(this)
        bar.addView(dFuelFill, LinearLayout.LayoutParams(0, MATCH, 0.7f)); bar.addView(dFuelRest, LinearLayout.LayoutParams(0, MATCH, 0.3f))
        c3.addView(bar, vl(px(12f), px(10f)))
        dRange = tv("", 15f, DIM); c3.addView(dRange, vl(WRAP, px(8f)))
        row1.addView(c3, wl(384f, g))
        // battery
        val c4 = card(); c4.addView(tv("Battery and charging", 18f, DIM))
        val br = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        dBatt = tv("--", 60f, INK, true); br.addView(dBatt); br.addView(tv("V", 24f, DIM).apply { setPadding(px(8f), 0, 0, px(6f)) })
        c4.addView(br, vl(WRAP, px(12f))); dBattNote = tv("", 17f, GREEN); c4.addView(dBattNote, vl(WRAP, px(12f)))
        row2.addView(c4, wl(2.6f))
        // fuel trim
        val c5 = card(); c5.addView(tv("Fuel trim", 18f, DIM))
        fun trimRow(label: String): TextView { val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }; r.addView(tv(label, 18f, INK), LinearLayout.LayoutParams(0, WRAP, 1f)); val n = tv("--", 36f, INK, true); r.addView(n); c5.addView(r, vl(WRAP, px(12f))); return n }
        dStft = trimRow("Short-term"); dLtft = trimRow("Long-term")
        dTrimNote = tv("", 18f, AMBER); c5.addView(dTrimNote, vl(WRAP, px(12f)))
        row2.addView(c5, wl(2.8f, g))
        // gear, lock-up and EGR gas temperature
        val cGear = card(); cGear.addView(tv("Gear and EGR", 18f, DIM))
        val gr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        dGear = tv("--", 60f, INK, true); gr.addView(dGear); dLock = tv("", 22f, GREEN, true); gr.addView(dLock.apply { setPadding(px(10f), 0, 0, px(8f)) })
        cGear.addView(gr, vl(WRAP, px(8f))); dEgr = tv("EGR --", 22f, INK, true); cGear.addView(dEgr, vl(WRAP, px(8f)))
        row2.addView(cGear, wl(2.6f, g))
        // events
        val c6 = card(); c6.addView(tv("Latest events", 18f, DIM)); dEvents = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c6.addView(dEvents, vl(WRAP, px(10f)))
        c6.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL
            addView(Button(this@MainActivity).apply { text = "Mark sound glitch"; textSize = 20f; minHeight = px(70f); setOnClickListener { cmd(ObdService.ACT_MARK); Toast.makeText(this@MainActivity, "Marked", Toast.LENGTH_SHORT).show() } })
            addView(Button(this@MainActivity).apply { text = "Pause / resume polling"; textSize = 20f; minHeight = px(70f); setOnClickListener { cmd(ObdService.ACT_PAUSE) } })
        }, vl(WRAP, px(10f)))
        row2.addView(c6, wl(5f, g))
        val cExt = card(); cExt.addView(tv("Outside, altitude, road grade", 18f, DIM)); dExt = tv("--", 24f, INK, true); cExt.addView(dExt, vl(WRAP, px(10f)))
        if (compact) {
            // narrow window (half of the split screen): one column that scrolls, same cards
            row1.removeAllViews(); row2.removeAllViews(); col.removeAllViews()
            val sv = ScrollView(this); val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14f), px(6f), px(14f), px(14f)) }
            fun add(v: View, hh: Float) = c.addView(v, vl(px(hh), px(12f)))
            fun pair(l: View, r: View, hh: Float) { val rr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; rr.addView(l, wl(1f)); rr.addView(r, wl(1f, px(12f))); c.addView(rr, vl(px(hh), px(12f))) }
            add(c1, 340f); add(tp, 340f); pair(a.third, b2.third, 170f); add(c3, 320f); pair(c4, c5, 190f); pair(cGear, cExt, 170f); add(c6, 360f)
            sv.addView(c); return sv
        }
        return root
    }

    private lateinit var trendRows: LinearLayout; private lateinit var trendChart: TrendChart; private lateinit var trimBars: TrimBars
    private lateinit var tripVerdict: TextView; private lateinit var tripChip: TextView; private lateinit var tripChecks: LinearLayout; private lateinit var tripTable: LinearLayout
    private lateinit var tMonthMiles: TextView; private lateinit var tMonthMpg: TextView; private lateinit var tMonthGal: TextView
    private var lastSlow = 0L

    /** Coolant over the last 30 minutes, with the 170 to 200 F band. */
    inner class TrendChart(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(cv: Canvas) {
            val w = width.toFloat(); val hh = height.toFloat(); val l = 52f * u; val top = 6f * u; val ph = hh - 30f * u - top; val pw = w - l
            fun y(t: Double) = (top + ph - (t - 100) / 120.0 * ph).toFloat().coerceIn(top, top + ph)
            p.textSize = 14f * u
            for (v in listOf(120, 160, 200)) {
                p.style = Paint.Style.STROKE; p.strokeWidth = 1f; p.color = LINE; cv.drawLine(l, y(v.toDouble()), w, y(v.toDouble()), p)
                p.style = Paint.Style.FILL; p.color = DIM; p.textAlign = Paint.Align.RIGHT; cv.drawText("$v", l - 8f * u, y(v.toDouble()) + 5f * u, p)
            }
            p.style = Paint.Style.FILL; p.color = 0x245FD0A0; cv.drawRect(l, y(200.0), w, y(170.0), p)
            p.color = DIM; p.textAlign = Paint.Align.LEFT; cv.drawText("30 min ago", l, hh - 4f * u, p)
            p.textAlign = Paint.Align.RIGHT; cv.drawText("Now", w, hh - 4f * u, p)
            val all = Monitor.history(); if (all.size < 2) return
            val t0 = all.last().first - 1800000; val path = Path()
            all.forEachIndexed { i, pt -> val x = (l + (pt.first - t0) / 1800000.0 * pw).toFloat(); if (i == 0) path.moveTo(x, y(pt.second)) else path.lineTo(x, y(pt.second)) }
            p.style = Paint.Style.STROKE; p.strokeWidth = 4f * u; p.strokeJoin = Paint.Join.ROUND; p.color = AMBER; cv.drawPath(path, p)
        }
    }

    /** Net fuel trim (short plus long term) by engine load, with the +10 % watch line. */
    inner class TrimBars(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(cv: Canvas) {
            val w = width.toFloat(); val hh = height.toFloat(); val labW = 150f * u; val pw = w - labW - 90f * u
            fun x(v: Double) = (labW + (v + 10) / 30.0 * pw).toFloat()
            val names = listOf("Load under 20 %", "Load 20 to 40 %", "Load 40 to 60 %", "Load 60 % and up")
            val rowH = hh / 4
            p.style = Paint.Style.STROKE; p.strokeWidth = 2f; p.color = LINE; cv.drawLine(x(0.0), 0f, x(0.0), hh, p)
            p.color = AMBER; p.pathEffect = DashPathEffect(floatArrayOf(8f * u, 6f * u), 0f); cv.drawLine(x(10.0), 0f, x(10.0), hh, p); p.pathEffect = null
            for (i in 0..3) {
                val n = Monitor.bucketN[i]; val v = if (n >= 10) Monitor.bucketSum[i] / n else Double.NaN
                val cy = rowH * i + rowH / 2
                p.style = Paint.Style.FILL; p.textAlign = Paint.Align.LEFT; p.textSize = 16f * u; p.color = DIM; cv.drawText(names[i], 0f, cy + 6f * u, p)
                if (v.isNaN()) { cv.drawText("collecting data", x(0.0) + 10f * u, cy + 6f * u, p); continue }
                p.color = if (Math.abs(v) >= 10) AMBER else 0xFF3FAE86.toInt()
                cv.drawRoundRect(RectF(minOf(x(0.0), x(v)), cy - 11f * u, maxOf(x(0.0), x(v)), cy + 11f * u), 4f * u, 4f * u, p)
                p.color = INK; p.textSize = 18f * u; cv.drawText(String.format(Locale.US, "%+.1f %%", v), maxOf(x(0.0), x(v)) + 10f * u, cy + 6f * u, p)
            }
        }
    }

    /* ---------- Tires ---------- */
    private class TireCard(val root: LinearLayout, val chip: TextView?, val psi: TextView, val temp: TextView, val line1: TextView?, val line2: TextView?)
    private val driveTires = ArrayList<TireCard>(); private val tireCards = ArrayList<TireCard>()
    private lateinit var tireNote: TextView; private lateinit var tireButton: Button
    private var swapFirst = -2              // -2 not swapping, -1 waiting for the first wheel, else the first wheel
    private var wasFinding = false

    /** A line of figures with the font's empty space above and below trimmed off. */
    private fun bigRow(size: Float, unit: String, unitSize: Float): Pair<LinearLayout, TextView> {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = true }
        val n = tv("--", size, INK, true); r.addView(n); r.addView(tv(unit, unitSize, DIM).apply { setPadding(px(4f), 0, 0, 0) })
        return r to n
    }
    private fun trimmed(size: Float) = LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(0, px(-size * 0.13f), 0, px(-size * 0.12f)) }

    /** The four wheels on the Drive screen. */
    private fun tirePanel(): View {
        driveTires.clear()
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = box(CARD, LINE, 16f); setPadding(px(8f), px(10f), px(8f), px(10f)) }
        for (pair in listOf(Tpms.FL to Tpms.FR, Tpms.RL to Tpms.RR)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (w in listOf(pair.first, pair.second)) {
                val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
                cell.addView(tv(Tpms.NAMES[w], 14f, DIM))
                val (pr, psi) = bigRow(75f, "psi", 13f); cell.addView(pr, trimmed(75f))
                val (tr, temp) = bigRow(53f, "°C", 20f); cell.addView(tr, trimmed(53f))
                row.addView(cell, wl(1f))
                driveTires += TireCard(cell, null, psi, temp, null, null)
            }
            panel.addView(row, vl(0, 0, 1f))
        }
        panel.setOnClickListener { show(tabKeys.indexOf("tires")) }
        return panel
    }

    private fun tireCard(w: Int, big: Float): TireCard {
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = box(CARD, LINE, 16f); setPadding(px(if (compact) 14f else 22f), px(12f), px(if (compact) 14f else 22f), px(12f)) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(tv(Tpms.NAMES[w], if (compact) 17f else 22f, DIM), LinearLayout.LayoutParams(0, WRAP, 1f)); val ch = chip("Waiting", "info"); top.addView(ch); c.addView(top)
        val (pr, psi) = bigRow(big, "psi", if (compact) 20f else 30f); c.addView(pr, trimmed(big))
        c.addView(View(this), vl(0, 0, 1f))
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        val temp = tv("", if (compact) 30f else 42f, INK, true); bottom.addView(temp)
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        val l1 = tv("", if (compact) 14f else 16f, INK, true); val l2 = tv("", if (compact) 14f else 18f, DIM)
        words.addView(l1); words.addView(l2, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(0, px(4f), 0, 0) })
        bottom.addView(words, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(px(10f), 0, 0, 0) })
        c.addView(bottom)
        c.setOnClickListener { tapWheel(w) }
        return TireCard(c, ch, psi, temp, l1, l2)
    }

    /** Truck seen from above, front at the top. */
    inner class TruckView(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(cv: Canvas) {
            val k = minOf(width / 240f, height / 440f)
            cv.save(); cv.translate((width - 240 * k) / 2, (height - 440 * k) / 2); cv.scale(k, k)
            fun rr(x: Float, y: Float, w: Float, h: Float, r: Float, color: Int, line: Float = 0f) {
                p.color = color; p.style = if (line > 0) Paint.Style.STROKE else Paint.Style.FILL; p.strokeWidth = line; cv.drawRoundRect(RectF(x, y, x + w, y + h), r, r, p)
            }
            for (x in listOf(14f, 192f)) for (y in listOf(70f, 286f)) rr(x, y, 34f, 92f, 10f, LINE)
            rr(44f, 16f, 152f, 408f, 34f, CARD); rr(44f, 16f, 152f, 408f, 34f, DIM, 3f)
            p.color = DIM; p.style = Paint.Style.STROKE; p.strokeWidth = 3f
            cv.drawPath(Path().apply { moveTo(62f, 128f); quadTo(120f, 106f, 178f, 128f); lineTo(170f, 172f); quadTo(120f, 160f, 70f, 172f); close() }, p)
            rr(66f, 190f, 108f, 164f, 12f, LINE, 3f)
            p.color = DIM; cv.drawLine(70f, 392f, 170f, 392f, p)
            p.style = Paint.Style.FILL; p.textSize = 18f; p.textAlign = Paint.Align.CENTER; cv.drawText("FRONT", 120f, 70f, p)
            cv.restore()
        }
    }

    private fun tiresView(): View {
        tireCards.clear()
        val big = if (compact) 96f else 177f
        for (w in 0..3) tireCards += tireCard(w, big)
        tireNote = tv("", if (compact) 15f else 17f, DIM).apply { gravity = Gravity.CENTER; setPadding(px(10f), px(10f), px(10f), px(10f)) }
        tireButton = Button(this).apply { text = "Tire rotation"; textSize = 18f; setOnClickListener { rotationTapped() } }
        val g = px(12f)
        if (compact) {
            val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14f), px(6f), px(14f), px(14f)) }
            for (row in listOf(Tpms.FL to Tpms.FR, Tpms.RL to Tpms.RR)) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                r.addView(tireCards[row.first].root, wl(1f)); r.addView(tireCards[row.second].root, wl(1f, g)); c.addView(r, vl(px(250f), g))
            }
            c.addView(tireNote, vl(WRAP, g)); c.addView(tireButton, vl(WRAP, g))
            return ScrollView(this).apply { addView(c) }
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(px(28f), g, px(28f), g) }
        fun column(front: Int, rear: Int) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(tireCards[front].root, vl(0, 0, 1f)); addView(tireCards[rear].root, vl(0, g, 1f)) }
        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        mid.addView(TruckView(this), vl(0, 0, 1f)); mid.addView(tireNote, vl(WRAP, px(10f))); mid.addView(tireButton, vl(WRAP, px(10f)))
        root.addView(column(Tpms.FL, Tpms.RL), wl(1f))
        root.addView(mid, LinearLayout.LayoutParams(px(240f), MATCH).apply { setMargins(g, 0, g, 0) })
        root.addView(column(Tpms.FR, Tpms.RR), wl(1f))
        return root
    }

    private fun rotationTapped() {
        if (Tpms.findStep >= 0 || swapFirst >= -1) { Tpms.cancelFind(); wasFinding = false; swapFirst = -2; refresh(); return }
        AlertDialog.Builder(this).setTitle("After moving the wheels").setItems(arrayOf("Find wheels: let a little air out of each tire in turn", "Swap two wheels: tap them")) { _, i ->
            if (i == 1) swapFirst = -1
            else if (!Monitor.mph.isNaN() && Monitor.mph >= 1) toast("Park first")
            else if (!TpmsRadio.receiving) toast("The tire receiver is not connected: ${TpmsRadio.state}")
            else { Tpms.startFind(); wasFinding = true }
            refresh()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun tapWheel(w: Int) {
        if (swapFirst == -1) swapFirst = w
        else if (swapFirst >= 0) {
            val a = swapFirst
            if (a != w) { Tpms.swap(a, w); toast("Swapped ${Tpms.NAMES[a].lowercase()} and ${Tpms.NAMES[w].lowercase()}. The CAREUD needs its own update.") }
            swapFirst = -2
        }
        refresh()
    }

    private fun refreshTires() {
        val now = System.currentTimeMillis()
        val step = Tpms.findStep
        if (wasFinding && step < 0) { wasFinding = false; toast("All four wheels found. The CAREUD needs its own update.") }
        for (w in 0..3) {
            val v = Tpms.view(w, now); val c = tireCards[w]
            val problem = v.state == TireState.UNCONFIRMED || v.state == TireState.UNREADABLE
            setChip(c.chip!!, v.state.name.lowercase().replaceFirstChar { it.uppercase() }, if (problem) "watch" else if (v.state == TireState.UPDATED) "ok" else "info")
            c.root.background = box(CARD, if (problem || step == w || swapFirst == w) AMBER_LINE else LINE, 16f)
            val noValue = v.psi.isNaN() || v.state == TireState.UNREADABLE
            c.psi.text = if (noValue) "--" else fmt(v.psi, 1)
            c.psi.setTextColor(if (noValue || v.state == TireState.OLD) GREY else INK)
            val temp = if (v.state == TireState.UNREADABLE || v.state == TireState.WAITING || v.tempC == null) "" else "${v.tempC} °C"
            c.temp.text = temp; c.temp.visibility = if (temp.isEmpty()) View.GONE else View.VISIBLE
            val (a, b) = when (v.state) {
                TireState.UPDATED -> "" to ago(v.at)
                TireState.UNCONFIRMED -> v.why to "Check the CAREUD · ${ago(v.at)}"
                TireState.UNREADABLE -> "Message could not be decoded" to "Check the CAREUD · ${ago(v.at)}"
                TireState.OLD -> "" to "Last heard ${ago(v.at)}"
                TireState.WAITING -> "No message yet" to "Sensors send about every 3 min when driving"
            }
            c.line1!!.text = a; c.line1.visibility = if (a.isEmpty()) View.GONE else View.VISIBLE; c.line2!!.text = b
            (c.line1.parent as LinearLayout).gravity = if (temp.isEmpty()) Gravity.START else Gravity.END
        }
        val unknown = now - Tpms.unknownAt < Tpms.OLD_MS
        val (note, warn) = when {
            step >= 0 -> "Let about 2 psi out of the ${Tpms.NAMES[step].lowercase()} tire and wait here. Wheel ${step + 1} of 4." to true
            swapFirst == -1 -> "Tap the first wheel" to true
            swapFirst >= 0 -> "Now tap the wheel it changed places with" to true
            unknown -> "Unreadable message, wheel unknown. Check the CAREUD." to true
            else -> "CAREUD remains your low-pressure alarm" to false
        }
        tireNote.text = note; tireNote.setTextColor(if (warn) AMBER else DIM)
        tireNote.background = if (warn) box(0xFF2D2610.toInt(), AMBER_LINE, 12f) else null
        tireButton.text = if (step >= 0 || swapFirst >= -1) "Cancel" else "Tire rotation"
    }

    private fun refreshDriveTires() {
        val now = System.currentTimeMillis()
        driveTires.forEachIndexed { i, c ->
            val w = i                                     // cells were added in the order FL, FR, RL, RR
            val v = Tpms.view(w, now)
            val noValue = v.psi.isNaN() || v.state == TireState.UNREADABLE
            c.psi.text = if (noValue) "--" else fmt(v.psi)
            val color = when { v.state == TireState.UNCONFIRMED || v.state == TireState.UNREADABLE -> AMBER; noValue || v.state == TireState.OLD -> GREY; else -> INK }
            c.psi.setTextColor(color)
            c.temp.text = if (noValue || v.tempC == null) "--" else "${v.tempC}"
            c.temp.setTextColor(if (v.state == TireState.OLD || noValue) GREY else INK)
        }
    }

    private fun startDriver() {
        try { startActivityForResult(TpmsRadio.driverIntent(), 4712) }
        catch (e: ActivityNotFoundException) { TpmsRadio.note("The radio driver app is not installed") }
    }

    private fun trackRow(c: Chk): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(View(this).apply { setBackgroundColor(LINE) }, vl(maxOf(1, px(1f))))
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(10f), 0, px(10f)) }
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(tv(c.name, 19f, INK, true)); t.addView(tv(c.detail, 16f, DIM), vl(WRAP, px(4f)))
        r.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(0, 0, px(10f), 0) })
        r.addView(chip(when (c.level) { "ok" -> "Normal"; "watch" -> "Watch"; "warn" -> "Warn"; else -> "Info" }, c.level))
        col.addView(r); return col
    }

    private fun trendsView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(px(28f), px(20f), px(28f), px(20f)) }
        val left = card(); left.addView(tv("What the monitor is tracking", 18f, DIM))
        trendRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; left.addView(trendRows, vl(WRAP, px(8f)))
        root.addView(left, wl(4f))
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c1 = card(); c1.addView(tv("Coolant over the last 30 minutes", 18f, DIM)); trendChart = TrendChart(this); c1.addView(trendChart, vl(0, px(8f), 1f))
        val c2 = card(); val t2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        t2.addView(tv("Fuel trim by engine load (short plus long term)", 18f, DIM), LinearLayout.LayoutParams(0, WRAP, 1f)); t2.addView(tv("Watch at +10 %", 15f, AMBER))
        c2.addView(t2); trimBars = TrimBars(this); c2.addView(trimBars, vl(0, px(10f), 1f))
        right.addView(c1, vl(0, 0, 330f)); right.addView(c2, vl(0, px(20f), 234f))
        root.addView(right, wl(8f, px(20f)))
        return root
    }

    private fun refreshTrends() {
        trendChart.invalidate(); trimBars.invalidate()
        val now = System.currentTimeMillis(); if (now - lastSlow < 2000) return; lastSlow = now
        trendRows.removeAllViews(); for (c in Monitor.trackedSignals()) trendRows.addView(trackRow(c))
    }

    private fun tripsView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(px(28f), px(20f), px(28f), px(20f)) }
        val left = card(); val hd = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val hl = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; hl.addView(tv("Before a long trip", 18f, DIM))
        tripVerdict = tv("--", 34f, INK, true); hl.addView(tripVerdict, vl(WRAP, px(10f)))
        hd.addView(hl, LinearLayout.LayoutParams(0, WRAP, 1f)); tripChip = chip("", "info"); hd.addView(tripChip)
        left.addView(hd); tripChecks = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; left.addView(tripChecks, vl(WRAP, px(12f)))
        root.addView(left, wl(5f))
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c = card(); c.addView(tv("Recent trips", 18f, DIM)); tripTable = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; c.addView(tripTable, vl(WRAP, px(8f)))
        right.addView(c, vl(0, 0, 1f))
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tile(label: String): TextView {
            val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = box(BG, LINE, 12f); setPadding(px(16f), px(14f), px(16f), px(14f)) }
            val n = tv("--", 30f, INK, true); t.addView(n); t.addView(tv(label, 15f, DIM), vl(WRAP, px(8f)))
            tiles.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(if (tiles.childCount > 0) px(14f) else 0, 0, 0, 0) }); return n
        }
        tMonthMiles = tile("Driven this month"); tMonthMpg = tile("Average, estimated"); tMonthGal = tile("Fuel used, estimated")
        right.addView(tiles, vl(WRAP, px(20f)))
        root.addView(right, wl(7f, px(20f)))
        return root
    }

    private fun tripRow(cols: List<String>, header: Boolean): View {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(if (header) 6f else 11f), 0, px(if (header) 6f else 11f)) }
        val wts = listOf(2.3f, 1.1f, 2.0f, 1.3f, 1.9f, 0.8f)
        cols.forEachIndexed { i, s -> r.addView(tv(s, if (header) 15f else 17f, if (header) DIM else INK, !header && i == 0), LinearLayout.LayoutParams(0, WRAP, wts[i])) }
        return r
    }

    private fun refreshTrips() {
        val now = System.currentTimeMillis(); if (now - lastSlow < 2000) return; lastSlow = now
        val checks = Monitor.preTrip(); val bad = checks.count { it.level == "watch" || it.level == "warn" }
        tripVerdict.text = if (bad == 0) "Ready" else "Caution"
        setChip(tripChip, if (bad == 0) "All clear" else if (bad == 1) "1 item to look at" else "$bad items to look at", if (bad == 0) "ok" else "watch")
        tripChecks.removeAllViews(); for (c in checks) tripChecks.addView(trackRow(c))
        tripTable.removeAllViews(); tripTable.addView(tripRow(listOf("Date", "Distance", "City / highway mpg", "Peak coolant", "Tire psi", "Alerts"), true))
        fun mp(mi: Double, ga: Double) = if (ga > 0.02) String.format(Locale.US, "%.1f", mi / ga) else "--"
        val df = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        if (Monitor.tripOn) tripTable.addView(tripRow(listOf("Now, in progress", fmt(Monitor.tripMiles, 1) + " mi", mp(Monitor.cityMiles, Monitor.cityGal) + " / " + mp(Monitor.hwyMiles, Monitor.hwyGal), fmt(Monitor.peakF) + " °F", Monitor.tirePsiText(Monitor.tirePsi()), "--"), false))
        for (o in Monitor.trips().reversed().take(6)) {
            val a = o.getInt("alerts")
            tripTable.addView(tripRow(listOf(df.format(Date(o.getLong("start"))), String.format(Locale.US, "%.1f mi", o.getDouble("miles")),
                mp(o.getDouble("cityMiles"), o.getDouble("cityGal")) + " / " + mp(o.getDouble("hwyMiles"), o.getDouble("hwyGal")), String.format(Locale.US, "%.0f °F", o.getDouble("peakF")),
                o.optJSONArray("tp")?.let { t -> Monitor.tirePsiText((0..3).map { t.optDouble(it, -1.0) }) } ?: "--", if (a == 0) "None" else "$a"), false))
        }
        if (!Monitor.tripOn && Monitor.trips().isEmpty()) tripTable.addView(tv("No trips yet. A trip is saved when the engine stops.", 17f, DIM), vl(WRAP, px(12f)))
        val mt = Monitor.monthTotals(); tMonthMiles.text = fmt(mt.first, 0) + " mi"; tMonthMpg.text = fmt(mt.third, 1) + " mpg"; tMonthGal.text = fmt(mt.second, 1) + " gal"
    }

    private fun showEvent(e: Ev) {
        val t = e.text.lowercase()
        val hint = when {
            "fuel trim" in t -> "Check the mass air flow sensor and the air hoses after it, the fuel filter and pressure under load, and any exhaust leak before the front O2 sensor."
            "coolant" in t -> "When it is safe, stop and let the engine cool. Check the coolant level, the fan and the belts. Do not open the cap while hot."
            "voltage" in t -> "Check the battery terminals, the drive belt and the alternator."
            "trouble code" in t -> "Look up the code. Clear it only after the cause is fixed."
            "tire speed" in t -> "Check the tire pressures and that the tire size has not changed. Check that the GPS antenna has a clear view of the sky. You can reset the factor on the Sensors tab."
            else -> ""
        }
        AlertDialog.Builder(this).setTitle("${e.level}: ${e.text}").setMessage(SimpleDateFormat("MMM d, h:mm:ss a", Locale.US).format(Date(e.t)) + (if (hint.isEmpty()) "" else "\n\nWhat to check: $hint")).setPositiveButton("Close", null).show()
    }

    private fun eventRow(e: Ev): View {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val c = chip(e.level, e.level); r.addView(c, LinearLayout.LayoutParams(px(84f), WRAP))
        r.addView(tv(e.text, 16f, INK), LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(px(12f), 0, px(12f), 0) })
        r.addView(tv(ago(e.t), 16f, DIM)); r.setOnClickListener { showEvent(e) }; return r
    }

    private fun alertsView(): View {
        val sv = ScrollView(this); alertsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(28f), px(20f), px(28f), px(20f)) }
        sv.addView(alertsList); return sv
    }

    /* ---------- Sensors tab: unit GPS, weather, tire speed factor ---------- */
    private fun sensorsView(): View {
        val sv = ScrollView(this); val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(if (compact) 14f else 28f), px(16f), px(if (compact) 14f else 28f), px(16f)) }
        val c = card(); c.addView(tv("Position, weather and tire factor", 18f, DIM))
        dSens = tv("", if (compact) 16f else 19f, INK).apply { typeface = Typeface.MONOSPACE }; c.addView(dSens, vl(WRAP, px(10f)))
        col.addView(c, vl(WRAP))
        fun btn(t: String, f: () -> Unit) { col.addView(Button(this).apply { text = t; setOnClickListener { f() } }) }
        btn("Transmission temperature test (start / stop)") { transmissionTest() }
        btn("Guided switch test (3 minutes, parked)") { guidedTest() }
        btn("Record hidden readings (start / stop)") { recordToggle() }
        btn("Allow location (unit GPS)") { askLocation(true) }
        btn("Update weather now") { Ext.weatherAsync(this); toast("Asking the internet... see this page") }
        btn("Reset tire factor to 1.05") { AlertDialog.Builder(this).setTitle("Reset the tire factor?").setMessage("It goes back to 1.05 and the GPS samples collected so far are cleared.").setPositiveButton("Yes") { _, _ -> Monitor.resetTire() }.setNegativeButton("Cancel", null).show() }
        sv.addView(col); return sv
    }

    private fun transmissionTest() {
        if (TransProbe.running) { TransProbe.stop = true; toast("Stopping the test"); return }
        if (Stat.state != "Monitoring") { toast("Connect first: the adapter must be reading the truck"); return }
        if (Stat.paused) { toast("Resume polling first"); return }
        if (Monitor.mph.isNaN() || Monitor.mph > 0.0) { toast("Park the truck first"); return }
        AlertDialog.Builder(this).setTitle("Test transmission temperature?")
            .setMessage("Stay parked with the switch on (the engine may be off). About 2 minutes, at most 4. The app only reads from the truck.")
            .setPositiveButton("Start") { _, _ -> TransProbe.status = "Starting"; TransProbe.wanted = true }.setNegativeButton("Cancel", null).show()
    }

    private fun canRecord(): Boolean {
        if (Stat.state != "Monitoring") { toast("Connect first: the adapter must be reading the truck"); return false }
        if (Stat.paused) { toast("Resume polling first"); return false }
        if (Monitor.mph.isNaN() || Monitor.mph > 0.0) { toast("Park the truck first"); return false }
        return true
    }
    private fun recordToggle() {
        if (Recorder.on) { Recorder.on = false; toast("Recording stopped"); return }
        if (!canRecord()) return
        Recorder.start(false, System.currentTimeMillis()); toast("Recording. Stop it here, or it ends by itself after 60 minutes")
    }

    private var stepDialog: AlertDialog? = null
    private var stepShown = -1
    private fun guidedTest() {
        if (Recorder.on) { toast("Stop the recording first"); return }
        if (!canRecord()) return
        AlertDialog.Builder(this).setTitle("Before you start")
            .setMessage("Level ground. PARKING BRAKE ON. Switch on, engine off. Shifter in P, A/C off.\n\nThen do what the screen says. It beeps at each new step.")
            .setPositiveButton("Start") { _, _ ->
                Recorder.start(true, System.currentTimeMillis()); stepShown = -1
                stepDialog = AlertDialog.Builder(this).setTitle("Switch test").setMessage("...").setCancelable(false)
                    .setNegativeButton("Stop") { _, _ -> Recorder.on = false; stepDialog = null }.show()
                stepDialog?.findViewById<TextView>(android.R.id.message)?.textSize = 30f
            }.setNegativeButton("Cancel", null).show()
    }
    private fun refreshSteps() {
        val d = stepDialog ?: return
        val passed = System.currentTimeMillis() - Recorder.startedAt
        val step = Recorder.stepAt(passed)
        if (!Recorder.on || step < 0) { d.dismiss(); stepDialog = null; toast("Switch test finished"); return }
        if (step != stepShown) { stepShown = step; beep() }
        d.setMessage("${step + 1} of ${Recorder.STEPS.size}:  ${Recorder.STEPS[step]}\n\n${Recorder.secondsLeft(passed)} s")
    }
    private var tone: android.media.ToneGenerator? = null
    private fun beep() {
        try {
            val t = tone ?: android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90).also { tone = it }
            t.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 250)
        } catch (e: Exception) {}
    }

    private fun sensText(): String {
        val e = Ext; val now = System.currentTimeMillis()
        fun d(x: Double, dec: Int = 0, unit: String = "") = if (x.isNaN()) "--" else String.format(Locale.US, "%.${dec}f", x) + unit
        fun age(t: Long) = if (t == 0L) "never" else "${(now - t) / 1000} s ago"
        return buildString {
            append("TRANSMISSION TEMPERATURE TEST\n  ${TransProbe.status}\n\n")
            append("HIDDEN READINGS\n  ${Recorder.status}\n\n")
            append("UNIT GPS\n  ${e.gpsState}\n  altitude ${d(e.altFt, 0, " ft")}   grade ${d(e.gradePct, 1, " %")}\n  GPS speed ${d(e.gpsMph, 0, " mph")}   last fix ${age(e.gpsFixAt)}\n\n")
            append("WEATHER (internet)\n  outside ${d(e.outF, 0, " F")}   pressure ${d(e.pressHpa, 0, " hPa")}\n  ${e.weatherState}   updated ${age(e.weatherAt)}\n\n")
            append("TIRE SPEED FACTOR\n  ${String.format(Locale.US, "%.3f", Tire.factor)}${if (Tire.flagged()) "   (more than 2 % from 1.05)" else ""}\n  speed: truck ${d(Monitor.rawMph, 0, " mph")}, corrected ${d(Monitor.mph, 0, " mph")}\n")
            append("  steady GPS samples ${Tire.seconds} of ${Tire.NEEDED} s for the next step\n  last measured ${d(Tire.lastMeasured, 3)}")
        }
    }

    private fun askLocation(manual: Boolean) {
        val need = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) { if (manual) toast("Location is already allowed"); return }
        requestPermissions(need.toTypedArray(), 2)
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        // The service only gets location while running in the background if it was started after the permission was granted: restart it.
        if (code == 2 && r.any { it == PackageManager.PERMISSION_GRANTED } && Stat.state != "Stopped") {
            stopService(Intent(this, ObdService::class.java))
            h.postDelayed({ if (!prefs.getBoolean("userStopped", false)) startForegroundService(Intent(this, ObdService::class.java)) }, 1500)
        }
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 4712 && res != RESULT_OK) {
            val why = data?.extras?.let { e -> e.keySet().joinToString { "$it=${e.get(it)}" } } ?: ""
            TpmsRadio.note("The radio driver did not start. $why".take(200))
        }
        if (req != 4711 || res != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            val lines = contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val repo = lines.getOrNull(0) ?: ""; val tok = lines.getOrNull(1) ?: ""
            if (!repo.contains("/") || tok.length < 20) { Toast.makeText(this, "File must have 2 lines: owner/repo, then the token", Toast.LENGTH_LONG).show(); return }
            prefs.edit().putString("up_repo", repo).putString("up_token", tok).apply()
            Uploader.status = "Saved from file. Waiting for internet"
            Toast.makeText(this, "Upload setup saved for $repo. You can delete the file from the stick.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) { Toast.makeText(this, "Could not read that file", Toast.LENGTH_LONG).show() }
    }

    private fun cmd(a: String) = sendBroadcast(Intent(a).setPackage(packageName))

    private fun uploadSetup() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20f), px(10f), px(20f), 0) }
        val repo = EditText(this).apply { hint = "owner/private-repo-name"; setText(prefs.getString("up_repo", "")); setSingleLine() }
        val tok = EditText(this).apply { hint = "token (github_pat_...)"; setSingleLine(); if (!prefs.getString("up_token", "").isNullOrBlank()) setText(prefs.getString("up_token", "")) }
        box.addView(repo); box.addView(tok)
        AlertDialog.Builder(this).setTitle("Log upload (use a PRIVATE repo)").setView(box)
            .setPositiveButton("Save") { _, _ -> prefs.edit().putString("up_repo", repo.text.toString().trim()).putString("up_token", tok.text.toString().trim()).apply(); Uploader.status = "Saved. Waiting for internet" }
            .setNeutralButton("From a USB file") { _, _ -> uploadFromFile() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun uploadFromFile() {
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 4711) } catch (e: Exception) { toast("No file picker on this unit") }
    }

    /** One rectangular button on the Settings tab: what it does, and under it how things stand now. */
    private inner class Tile(title: String, f: () -> Unit) {
        val head = tv(title, 23f, INK, true)
        val note = tv("", 18f, DIM)
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(18f), px(16f), px(18f), px(16f)); minimumHeight = px(88f); gravity = Gravity.CENTER_VERTICAL
            background = RippleDrawable(ColorStateList.valueOf(GREY), box(TILE, LINE, 10f), null)
            isClickable = true; isFocusable = true; setOnClickListener { f(); refreshSettings() }
            addView(head); addView(note, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, px(6f), 0, 0) })
        }
        fun set(title: String, text: String) { if (head.text.toString() != title) head.text = title; if (note.text.toString() != text) note.text = text }
    }

    private fun group(title: String, vararg tiles: Tile) = card().apply {
        setPadding(px(16f), px(16f), px(16f), px(16f))
        addView(tv(title, 20f, AMBER, true))
        for (t in tiles) addView(t.view, vl(WRAP, px(12f)))
    }

    private lateinit var sMonitor: Tile; private lateinit var sAdapter: Tile; private lateinit var sTank: Tile; private lateinit var sTires: Tile
    private lateinit var sFloat: Tile; private lateinit var sBackground: Tile
    private lateinit var sUpdate: Tile; private lateinit var sUpload: Tile; private lateinit var sSave: Tile; private lateinit var sSetup: Tile; private lateinit var sDiag: Tile

    private fun settingsView(): View {
        sMonitor = Tile("Monitoring") { monitorToggle() }
        sAdapter = Tile("Adapter") { choose() }
        sTank = Tile("I filled the tank") { AlertDialog.Builder(this).setTitle("Tank filled to the pump click?").setMessage("This resets the fuel estimate to a full 25 gallons.").setPositiveButton("Yes") { _, _ -> Monitor.filled() }.setNegativeButton("Cancel", null).show() }
        sTires = Tile("Tire receiver") { val v = !prefs.getBoolean("tires", true); prefs.edit().putBoolean("tires", v).apply(); toast("Tire receiver " + if (v) "on" else "off") }
        sFloat = Tile("Floating status") { floatingChoice() }
        sBackground = Tile("Allow background running") { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        sUpdate = Tile("Check for update") { if (Updater.readyFile != null) { if (!Updater.install(this)) toast("Allow installs from this app, then tap again") } else { Updater.checkAsync(this, prefs, true); toast("Checking...") } }
        sUpload = Tile("Upload logs now") { toast("Uploading..."); Uploader.runAsync(this, prefs, File(getExternalFilesDir(null), "logs")) { r -> runOnUiThread { toast(r) } } }
        sSave = Tile("Save logs to Downloads") { exportLogs() }
        sSetup = Tile("Upload setup") { uploadSetup() }
        diag = tv("", 18f, DIM).apply { typeface = Typeface.MONOSPACE; visibility = View.GONE }
        sDiag = Tile("Show diagnostics") { diag.visibility = if (diag.visibility == View.GONE) View.VISIBLE else View.GONE }

        val left = listOf(group("Truck connection", sMonitor, sAdapter), group("Screen", sFloat, sBackground))
        val right = listOf(group("Fuel and tires", sTank, sTires), group("App and logs", sUpdate, sUpload, sSave, sSetup))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(28f), px(20f), px(28f), px(20f)) }
        fun column(groups: List<View>) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; groups.forEachIndexed { i, g -> addView(g, vl(WRAP, if (i == 0) 0 else px(20f))) } }
        if (compact) col.addView(column(listOf(left[0], right[0], left[1], right[1])), vl(WRAP))
        else {
            val two = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
            two.addView(column(left), LinearLayout.LayoutParams(0, WRAP, 1f))
            two.addView(column(right), LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(px(20f), 0, 0, 0) })
            col.addView(two, vl(WRAP))
        }
        col.addView(sDiag.view, vl(WRAP, px(20f)))
        col.addView(diag, vl(WRAP, px(16f)))
        return ScrollView(this).apply { addView(col) }
    }

    private fun refreshSettings() {
        val on = Stat.state != "Stopped"
        sMonitor.set(if (on) "Monitoring: on" else "Monitoring: off", if (on) "${Stat.state}. Tap to stop" else "Tap to start")
        sAdapter.set("Adapter", prefs.getString("name", null)?.takeIf { it.isNotBlank() } ?: if (prefs.getString("addr", null) != null) "Chosen" else "None chosen. Tap to choose")
        sTank.set("I filled the tank", "Reset fuel estimate to 25 gal")
        val tires = prefs.getBoolean("tires", true)
        sTires.set(if (tires) "Tire receiver: on" else "Tire receiver: off", if (tires) TpmsRadio.state else "Tap to switch on")
        val floating = prefs.getBoolean("overlay", false)
        sFloat.set("Floating status", if (!floating) "Off. Shows over CarPlay" else if (!Settings.canDrawOverlays(this)) "Needs permission. Tap" else CORNERS[prefs.getInt("overlayPos", 0) % 4])
        val allowed = (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        sBackground.view.visibility = if (allowed) View.GONE else View.VISIBLE
        sBackground.set("Allow background running", "Needed to keep monitoring")
        val ready = Updater.readyFile != null
        sUpdate.set(if (ready) "Install update" else "Check for update", if (ready) "${Updater.readyName} is ready" else "Version $VERSION. ${Updater.status}")
        sUpload.set("Upload logs now", Uploader.status)
        sSave.set("Save logs to Downloads", "For a USB stick, no internet")
        sSetup.set("Upload setup", if (Uploader.configured(prefs)) "Set up" else "Not set up")
        val shown = diag.visibility == View.VISIBLE
        sDiag.set(if (shown) "Hide diagnostics" else "Show diagnostics", "Details for finding problems")
        if (shown) diag.text = report()
    }

    private fun monitorToggle() {
        if (Stat.state != "Stopped") {
            AlertDialog.Builder(this).setTitle("Stop monitoring?").setMessage("No warnings and no recording until you start it again.")
                .setPositiveButton("Stop") { _, _ -> prefs.edit().putBoolean("userStopped", true).apply(); stopService(Intent(this, ObdService::class.java)) }
                .setNegativeButton("Cancel", null).show()
            return
        }
        if (prefs.getString("addr", null) == null) { toast("Choose the adapter first"); choose(); return }
        prefs.edit().putBoolean("userStopped", false).apply()
        if (perms()) startForegroundService(Intent(this, ObdService::class.java))
    }

    private fun floatingChoice() {
        val items = arrayOf("Off") + CORNERS
        val now = if (prefs.getBoolean("overlay", false)) prefs.getInt("overlayPos", 0) % 4 + 1 else 0
        AlertDialog.Builder(this).setTitle("Floating status over CarPlay").setSingleChoiceItems(items, now) { d, i ->
            d.dismiss()
            if (i == 0) prefs.edit().putBoolean("overlay", false).apply()
            else {
                prefs.edit().putBoolean("overlay", true).putInt("overlayPos", i - 1).apply()
                if (!Settings.canDrawOverlays(this)) startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }.setNegativeButton("Cancel", null).show()
    }

    private var updatePrompted = false
    private val tick = object : Runnable { override fun run() {
        refresh()
        refreshSteps()
        if (TpmsRadio.shouldLaunch(this@MainActivity, System.currentTimeMillis(), true)) startDriver()
        h.postDelayed(this, 500) } }

    override fun onResume() {
        super.onResume(); h.post(tick)
        if (Updater.readyFile != null && !updatePrompted && (Monitor.mph.isNaN() || Monitor.mph < 1.0) && !(Ext.gpsMph > 3.0 && System.currentTimeMillis() - Ext.gpsFixAt < 10000)) {      // only when parked
            updatePrompted = true
            AlertDialog.Builder(this).setTitle("App update ready").setMessage("${Updater.readyName} is downloaded. Install now? Android will ask you to confirm.")
                .setPositiveButton("Install") { _, _ -> if (!Updater.install(this)) Toast.makeText(this, "Allow installs from this app, then tap Install again in Settings", Toast.LENGTH_LONG).show() }
                .setNegativeButton("Later", null).show()
        }
        if (hasPerms() && !prefs.getBoolean("askedLoc", false)) { prefs.edit().putBoolean("askedLoc", true).apply(); askLocation(false) }
        // start monitoring on its own once an adapter is chosen, unless it was stopped on purpose
        if (prefs.getString("addr", null) != null && Stat.state == "Stopped" && !prefs.getBoolean("userStopped", false) && hasPerms())
            startForegroundService(Intent(this, ObdService::class.java))
    }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }

    private fun hasPerms(): Boolean {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) { need += Manifest.permission.BLUETOOTH_CONNECT; need += Manifest.permission.BLUETOOTH_SCAN } else need += Manifest.permission.ACCESS_FINE_LOCATION
        return need.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun refresh() {
        val m = Monitor
        // header
        val w = m.worst(); val n = m.activeCount()
        if (w == "") setChip(hdrChip, "All normal", "ok") else setChip(hdrChip, "$w: $n item" + if (n > 1) "s" else "", w)
        val good = Stat.state == "Monitoring"
        hdrDot.background = box(if (good) 0xFF5FD0A0.toInt() else if (Stat.state == "Stopped") 0xFF6B8794.toInt() else AMBER, 0, 99f)
        hdrAdapter.text = if (compact) (if (good) "${fmt(Stat.rate, 1)}/s" else Stat.state.take(16)) else (if (good) "Adapter connected, ${fmt(Stat.rate, 1)} reads per second" else Stat.state) + "   " + SimpleDateFormat("h:mm a", Locale.US).format(Date())
        navItems[tabKeys.indexOf("alerts")].text = if (n > 0) "Alerts ($n)" else "Alerts"
        if (tabKeys[tab] == "tires") {
            val views = (0..3).map { Tpms.view(it) }
            if (w == "") {
                val check = System.currentTimeMillis() - Tpms.unknownAt < Tpms.OLD_MS || views.any { it.state == TireState.UNCONFIRMED || it.state == TireState.UNREADABLE }
                val heard = views.count { it.state == TireState.UPDATED }
                if (check) setChip(hdrChip, "Check tires on CAREUD", "watch") else setChip(hdrChip, if (heard == 4) "All 4 reporting" else "$heard of 4 reporting", if (heard == 4) "ok" else "info")
            }
            hdrDot.background = box(if (TpmsRadio.receiving) 0xFF5FD0A0.toInt() else AMBER, 0, 99f)
            hdrAdapter.text = if (compact) (if (TpmsRadio.receiving) "Radio ok" else "No radio") else TpmsRadio.state
        }
        when (tabKeys[tab]) {
            "tires" -> refreshTires()
            "drive" -> refreshDrive()
            "trends" -> refreshTrends()
            "trips" -> refreshTrips()
            "sensors" -> dSens.text = sensText()
            "alerts" -> if (shownEvents != m.events.size) { shownEvents = m.events.size; alertsList.removeAllViews(); if (m.events.isEmpty()) alertsList.addView(tv("No events yet.", 20f, DIM)); for (e in m.events.reversed()) alertsList.addView(eventRow(e), vl(WRAP, px(16f))) }
            "settings" -> refreshSettings()
        }
    }

    private fun refreshDrive() {
        refreshDriveTires()
        val m = Monitor; val t = m.coolantF
        dCoolNum.text = fmt(t); zone.tF = t; zone.invalidate(); spark.invalidate()
        when { t.isNaN() -> setChip(dCoolChip, "Waiting", "info"); t < 160 -> setChip(dCoolChip, "Warming up", "info"); t < 205 -> setChip(dCoolChip, "Normal range", "ok")
            t < 220 -> setChip(dCoolChip, "Running warm", "watch"); else -> setChip(dCoolChip, "Too hot", "critical") }
        dLoad.text = fmt(m.load); dLoadNote.text = if (m.load.isNaN()) "" else if (m.load < 30) "Light load" else if (m.load < 60) "Moderate load" else "Heavy load"
        dIat.text = fmt(m.iatF); dIatNote.text = if (m.iatF.isNaN()) "" else if (m.iatF < 90) "Cool" else if (m.iatF < 130) "Warm, normal" else "Hot"
        dMpg.text = fmt(m.instMpg, 1); dTrip.text = fmt(m.tripMpg(), 1); dCity.text = fmt(m.cityMpg(), 1); dHwy.text = fmt(m.hwyMpg(), 1)
        val left = m.fuelLeft(); dFuel.text = "${fmt(left, 1)} of 25 gal"
        (dFuelFill.layoutParams as LinearLayout.LayoutParams).weight = (left / Monitor.TANK).toFloat().coerceIn(0.01f, 1f)
        (dFuelRest.layoutParams as LinearLayout.LayoutParams).weight = (1f - (left / Monitor.TANK).toFloat()).coerceIn(0.001f, 1f); dFuelFill.requestLayout()
        dRange.text = "About ${fmt(m.rangeMiles())} miles at recent mpg, plus or minus 10 %"
        dBatt.text = fmt(m.volts, 1)
        dBattNote.text = if (m.volts.isNaN()) "" else if (m.volts >= 13.2 && m.volts <= 15.0) "Charging normal" else if (m.rpm > 500) "Check charging" else "Engine off"
        dBattNote.setTextColor(if (!m.volts.isNaN() && m.rpm > 500 && (m.volts < 13.2 || m.volts > 15.0)) AMBER else GREEN)
        dStft.text = fmt(m.stft, 1, true) + " %"; dLtft.text = fmt(m.ltft, 1, true) + " %"
        val lm = m.ltftLoaded(); dTrimNote.text = if (lm.isNaN()) "Under load: collecting data" else "Under load: ${fmt(lm, 0, true)} %"
        dTrimNote.setTextColor(if (!lm.isNaN() && lm >= 10) AMBER else DIM)
        dEvents.removeAllViews(); for (e in m.events.reversed().take(3)) dEvents.addView(eventRow(e), vl(WRAP, px(10f)))
        if (m.events.isEmpty()) dEvents.addView(tv("No events yet.", 17f, DIM))
        dGear.text = Drivetrain.gearName(if (m.mph.isNaN() || m.mph < 2) 0 else m.gear)        // standing still the truck reports 1st even in P
        dLock.text = if (m.lockup) "locked" else ""
        dEgr.text = "EGR ${fmt(m.egrF)} °F"
        dExt?.text = extLine()
    }

    private fun extLine(): String {
        val e = Ext
        return "Out ${fmt(e.outF)}°F   Alt ${fmt(e.altFt)} ft   Grade ${fmt(e.gradePct, 1, true)} %"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun perms(): Boolean {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) { need += Manifest.permission.BLUETOOTH_CONNECT; need += Manifest.permission.BLUETOOTH_SCAN } else need += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); toast("Allow the permissions, then tap again"); return false }
        return true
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
            append("OBD Monitor v$VERSION   window: ${if (compact) "narrow (split screen)" else "full"}\nSensors: GPS ${Ext.gpsState}; weather ${Ext.weatherState}\nMarks: ${Stat.marks}   Polling paused: ${if (Stat.paused) "yes" else "no"}\nUpload: ${Uploader.status}\nUpdate: ${Updater.status}\nState: ${s.state}\nAdapter: ${prefs.getString("name", "none chosen")} (${prefs.getString("mode", "ble")})  ${s.adapter}\nTires: ${TpmsRadio.state}, ${TpmsRadio.messages} messages${if (TpmsRadio.health.isEmpty()) "" else "\n" + TpmsRadio.health}\nProtocol: ${s.protocol}   PIDs: ${s.pids}\n")
            append("Service up: ${up / 60} min ${up % 60} s   unexpected restarts: ${s.restarts}\n")
            append("Reads per second: ${"%.1f".format(s.rate)}   avg reply: ${s.avgMs} ms\n")
            append("Requests: ${s.req}   failed: ${s.fail}\nLink drops: ${s.drops}   longest gap: ${"%.1f".format(s.maxGap / 1000.0)} s   last outage: ${"%.1f".format(s.lastOutage)} s\n")
            append("Last good reply: ${if (age < 0) "never" else "%.0f s ago".format(age)}\nLast error: ${s.lastError}\n\n")
            s.values.toSortedMap().forEach { (k, v) -> append("$k: $v\n") }
            append("\nLog: ${s.logPath}")
        }
    }
}
