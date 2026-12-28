package com.example.obdmonitor

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/** Readings that do not come from the OBD adapter: the unit's own GPS (altitude, road grade), outside temperature from the internet,
 *  and values pushed by the iPhone (see the Sensors tab).
 *  Privacy: GPS position never goes into the log files. Only altitude, grade and accuracy do. */
object Ext {
    // unit GPS
    @Volatile var gpsOn = false; @Volatile var gpsFixAt = 0L; @Volatile var gpsAcc = Double.NaN; @Volatile var gpsState = "not started"
    @Volatile var altFt = Double.NaN; @Volatile var gradePct = Double.NaN; @Volatile var gpsMph = Double.NaN
    // internet weather
    @Volatile var outF = Double.NaN; @Volatile var pressHpa = Double.NaN; @Volatile var weatherAt = 0L; @Volatile var weatherState = "not fetched yet"
    // iPhone
    @Volatile var phoneAt = 0L; @Volatile var phoneAltFt = Double.NaN; @Volatile var phoneTempF = Double.NaN
    @Volatile var phoneBaro = Double.NaN; @Volatile var phoneBat = Double.NaN; @Volatile var phoneCount = 0
    @Volatile var serverState = "off"

    private var lat = Double.NaN; private var lon = Double.NaN
    private var lm: LocationManager? = null
    private var altSmooth = Double.NaN
    private val track = ArrayList<DoubleArray>()      // distance in metres, smoothed altitude in metres
    private var cumM = 0.0; private var lastLocAt = 0L
    private var srv: ServerSocket? = null
    @Volatile private var weatherBusy = false

    private val gpsL = object : LocationListener {
        override fun onLocationChanged(l: Location) { try { onFix(l) } catch (_: Exception) {} }
        @Deprecated("old API") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) { gpsState = "GPS provider switched off" }
    }

    @SuppressLint("MissingPermission")
    fun startGps(ctx: Context) {
        if (gpsOn) return
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) { gpsState = "no location permission (Settings > Allow location)"; return }
        try {
            val m = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (!m.isProviderEnabled(LocationManager.GPS_PROVIDER)) { gpsState = "GPS is switched off in the unit's settings"; return }
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsL, Looper.getMainLooper())
            lm = m; gpsOn = true; gpsState = "waiting for a fix (needs open sky)"
        } catch (e: Exception) { gpsState = "GPS error: ${e.javaClass.simpleName}" }
    }

    @SuppressLint("MissingPermission")
    fun stopGps() {
        try { lm?.removeUpdates(gpsL) } catch (_: Exception) {}
        gpsOn = false; lm = null
    }

    private fun onFix(l: Location) {
        val now = System.currentTimeMillis()
        gpsFixAt = now; gpsAcc = l.accuracy.toDouble(); lat = l.latitude; lon = l.longitude
        gpsState = "fix, accuracy ${"%.0f".format(gpsAcc)} m"
        gpsMph = if (l.hasSpeed()) l.speed * 2.23694 else Double.NaN
        if (l.hasAltitude() && l.accuracy < 25f) {
            altSmooth = if (altSmooth.isNaN()) l.altitude else altSmooth * 0.85 + l.altitude * 0.15
            altFt = altSmooth * 3.28084
            val dt = if (lastLocAt == 0L) 0.0 else (now - lastLocAt) / 1000.0
            if (l.hasSpeed() && l.speed > 2.0f) cumM += l.speed * dt          // only count distance while really moving
            synchronized(track) {
                track.add(doubleArrayOf(cumM, altSmooth)); while (track.size > 2 && cumM - track[0][0] > 400.0) track.removeAt(0)
                val span = cumM - track[0][0]
                gradePct = if (span >= 100.0) ((altSmooth - track[0][1]) / span * 100.0).coerceIn(-30.0, 30.0) else if (l.speed < 1.0f) Double.NaN else gradePct
            }
        }
        lastLocAt = now
    }

    /** Outside temperature and air pressure from the internet (Open-Meteo, no account). The position is rounded to about 10 km before it is sent. */
    fun weatherAsync(ctx: Context) {
        if (weatherBusy) return
        if (lat.isNaN() || System.currentTimeMillis() - gpsFixAt > 600000) { weatherState = "waiting for a GPS fix"; return }
        if (!Uploader.online(ctx)) { weatherState = "waiting for internet"; return }
        weatherBusy = true
        val la = Math.round(lat * 10) / 10.0; val lo = Math.round(lon * 10) / 10.0
        Thread {
            try {
                val u = URL("https://api.open-meteo.com/v1/forecast?latitude=$la&longitude=$lo&current=temperature_2m,surface_pressure&temperature_unit=fahrenheit")
                val c = u.openConnection() as HttpURLConnection
                c.connectTimeout = 10000; c.readTimeout = 15000
                try {
                    val code = c.responseCode
                    if (code != 200) { weatherState = "weather HTTP $code"; return@Thread }
                    val j = JSONObject(c.inputStream.bufferedReader().readText()).getJSONObject("current")
                    outF = j.getDouble("temperature_2m"); pressHpa = j.optDouble("surface_pressure", Double.NaN); weatherAt = System.currentTimeMillis(); weatherState = "ok"
                } finally { c.disconnect() }
            } catch (e: Exception) { weatherState = "weather error: ${e.javaClass.simpleName}" } finally { weatherBusy = false }
        }.start()
    }

    /* ---------- receiver for values pushed by the iPhone ---------- */
    const val PORT = 8765
    fun pin(p: SharedPreferences): String {
        var k = p.getString("phone_pin", null)
        if (k == null) { k = (100000 + java.security.SecureRandom().nextInt(900000)).toString(); p.edit().putString("phone_pin", k).apply() }
        return k
    }

    fun ip(ctx: Context): String {
        return try {
            val i = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo.ipAddress
            if (i == 0) "(not on Wi-Fi)" else "${i and 255}.${(i shr 8) and 255}.${(i shr 16) and 255}.${(i shr 24) and 255}"
        } catch (_: Exception) { "?" }
    }

    fun startServer(p: SharedPreferences) {
        if (srv != null) return
        val pin = pin(p)
        Thread {
            try {
                val s = ServerSocket(PORT); srv = s; serverState = "listening on port $PORT"
                while (true) { val c = s.accept(); try { handle(c, pin) } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} } }
            } catch (e: Exception) { if (srv != null) serverState = "server stopped: ${e.javaClass.simpleName}" }
        }.start()
    }

    fun stopServer() { try { srv?.close() } catch (_: Exception) {}; srv = null; serverState = "off" }

    private fun num(u: Uri, k: String, lo: Double, hi: Double): Double? = u.getQueryParameter(k)?.toDoubleOrNull()?.takeIf { it in lo..hi }

    /** One GET request per connection, for example  http://UNIT-IP:8765/p?k=123456&alt=312&temp=54&baro=1013&bat=80
     *  Only a few plain numbers are accepted. Nothing else is read, run or stored. */
    private fun handle(c: Socket, pin: String) {
        c.soTimeout = 3000
        val line = c.getInputStream().bufferedReader().readLine() ?: return
        val parts = line.split(" ")
        var ok = false
        if (parts.size >= 2 && parts[0] == "GET" && parts[1].startsWith("/p")) {
            val u = Uri.parse("http://x" + parts[1])
            if (u.getQueryParameter("k") == pin) {
                num(u, "alt", -2000.0, 30000.0)?.let { phoneAltFt = it }
                num(u, "altm", -600.0, 9000.0)?.let { phoneAltFt = it * 3.28084 }
                num(u, "temp", -80.0, 160.0)?.let { phoneTempF = it }
                num(u, "tempc", -60.0, 70.0)?.let { phoneTempF = it * 9.0 / 5.0 + 32.0 }
                num(u, "baro", 300.0, 1100.0)?.let { phoneBaro = it }
                num(u, "bat", 0.0, 100.0)?.let { phoneBat = it }
                phoneAt = System.currentTimeMillis(); phoneCount++; ok = true
            }
        }
        if (!ok) Thread.sleep(1000)           // wrong PIN: answer slowly, so guessing is pointless
        val body = if (ok) "ok" else "no"
        c.getOutputStream().write("HTTP/1.1 ${if (ok) "200 OK" else "403 Forbidden"}\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
    }

    /** Short text for the log: no position, only altitude and the like. */
    fun logText(): String {
        fun f(d: Double, fmt: String) = if (d.isNaN()) "-" else fmt.format(d)
        return "ext gpsAcc=${f(gpsAcc, "%.0f")} alt=${f(altFt, "%.0f")}ft grade=${f(gradePct, "%.1f")}% out=${f(outF, "%.0f")}F press=${f(pressHpa, "%.0f")}hPa phone(alt=${f(phoneAltFt, "%.0f")}ft temp=${f(phoneTempF, "%.0f")}F baro=${f(phoneBaro, "%.0f")} bat=${f(phoneBat, "%.0f")}%, age=${if (phoneAt == 0L) "-" else ((System.currentTimeMillis() - phoneAt) / 1000).toString() + "s"})"
    }
}
