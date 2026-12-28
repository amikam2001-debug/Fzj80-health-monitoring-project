package com.example.obdmonitor

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

/** Sends new log lines to a PRIVATE GitHub repository, in gzip chunks, whenever the unit has working internet (for example your phone hotspot).
 *  Repo and token are typed in Settings and kept in this app's private storage only. They are never part of the APK. */
object Uploader {
    @Volatile var status = "Upload not set up"
    @Volatile private var busy = false
    private const val CHUNK = 1_500_000

    fun configured(p: SharedPreferences) = !p.getString("up_repo", "").isNullOrBlank() && !p.getString("up_token", "").isNullOrBlank()

    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun now() = java.text.SimpleDateFormat("h:mm:ss a", java.util.Locale.US).format(java.util.Date())

    /** done(result) is called on a background thread when this attempt is finished, so the screen can show the real result. */
    fun runAsync(ctx: Context, prefs: SharedPreferences, dir: File, done: ((String) -> Unit)? = null) {
        if (!configured(prefs)) { status = "Upload not set up (Settings > Upload setup) [${now()}]"; done?.invoke(status); return }
        if (busy) { done?.invoke("Upload already running: $status"); return }
        if (!online(ctx)) { status = "Waiting for internet (hotspot) [${now()}]"; done?.invoke(status); return }
        busy = true
        Thread {
            try { run(prefs, dir) } catch (e: Exception) { status = "Upload error: ${e.javaClass.simpleName} ${e.message} [${now()}]" } finally { busy = false }
            done?.invoke(status)
        }.start()
    }

    private fun run(prefs: SharedPreferences, dir: File) {
        val repo = prefs.getString("up_repo", "")!!.trim()
        val token = prefs.getString("up_token", "")!!.trim()
        var sent = 0
        val files = dir.listFiles { f -> f.name.endsWith(".jsonl") }?.sortedBy { it.name } ?: emptyList()
        for (f in files) {
            val len = f.length()          // fixed for this run, so a log that is still growing is not chased with tiny uploads
            while (true) {
                val key = "up_" + f.name
                val off = prefs.getLong(key, 0L)
                if (len <= off) break
                val take = minOf(CHUNK.toLong(), len - off).toInt()
                val buf = ByteArray(take)
                RandomAccessFile(f, "r").use { it.seek(off); it.readFully(buf) }
                var end = take
                while (end > 0 && buf[end - 1] != '\n'.code.toByte()) end--       // only whole lines
                if (end == 0) break
                val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(buf, 0, end) } }.toByteArray()
                val b64 = Base64.encodeToString(gz, Base64.NO_WRAP)
                val path = "logs/${f.name}.p${off}.gz"
                val code = put(repo, token, path, "log ${f.name} from $off", b64)
                if (code == 200 || code == 201 || code == 422) {      // 422 = this chunk is already there
                    prefs.edit().putLong(key, off + end).apply(); sent++
                } else {
                    status = when (code) { 401, 403 -> "Upload refused (HTTP $code): check the token"; 404 -> "Upload failed (HTTP 404): check repo name and token access"; else -> "Upload failed (HTTP $code)" } + " [${now()}]"
                    return
                }
            }
        }
        val t = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date())
        status = if (sent > 0) "Uploaded $sent part(s) at $t" else "Up to date at $t"
    }

    private fun put(repo: String, token: String, path: String, msg: String, b64: String): Int {
        val c = URL("https://api.github.com/repos/$repo/contents/$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "PUT"; c.connectTimeout = 15000; c.readTimeout = 60000; c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("Content-Type", "application/json")
            val body = """{"message":"$msg","content":"$b64"}"""
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            try { (if (code < 400) c.inputStream else c.errorStream)?.close() } catch (_: Exception) {}
            return code
        } finally { c.disconnect() }
    }
}
