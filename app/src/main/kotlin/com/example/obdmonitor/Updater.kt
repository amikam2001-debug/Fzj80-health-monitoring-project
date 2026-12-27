package com.example.obdmonitor

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Looks for a newer APK in the GitHub Releases of the code repo, downloads it, and offers a one-tap install.
 *  Android always asks the person to confirm an install; this app cannot update itself silently. */
object Updater {
    const val REPO = "amikam2001-debug/Fzj80-health-monitoring-project"
    @Volatile var status = "Update check not run yet"
    @Volatile var readyFile: File? = null
    @Volatile var readyName = ""
    @Volatile private var busy = false

    private fun installedCode(ctx: Context): Long {
        val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    }

    private fun open(url: String, token: String?, accept: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 60000; c.instanceFollowRedirects = true
        c.setRequestProperty("Accept", accept)
        if (!token.isNullOrBlank()) c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }

    fun checkAsync(ctx: Context, prefs: SharedPreferences, manual: Boolean = false) {
        if (busy) return
        if (!Uploader.online(ctx)) { if (manual) status = "No internet for the update check"; return }
        busy = true
        Thread { try { check(ctx, prefs) } catch (e: Exception) { status = "Update check error: ${e.javaClass.simpleName}" } finally { busy = false } }.start()
    }

    private fun check(ctx: Context, prefs: SharedPreferences) {
        val token = prefs.getString("up_token", null)
        var c = open("https://api.github.com/repos/$REPO/releases/latest", token, "application/vnd.github+json")
        if (c.responseCode == 401 || c.responseCode == 403 || c.responseCode == 404) {        // a token for another repo cannot read this one: retry without it
            if (!token.isNullOrBlank()) { c.disconnect(); c = open("https://api.github.com/repos/$REPO/releases/latest", null, "application/vnd.github+json") }
        }
        if (c.responseCode != 200) { status = "Update check failed (HTTP ${c.responseCode}). The code repo may be private."; c.disconnect(); return }
        val j = JSONObject(c.inputStream.bufferedReader().readText()); c.disconnect()
        val tag = j.optString("tag_name")                       // build-<number>
        val code = (tag.removePrefix("build-").toLongOrNull() ?: 0L) + 100
        if (code <= installedCode(ctx)) { status = "App is up to date (build ${installedCode(ctx) - 100})"; return }
        val assets = j.optJSONArray("assets") ?: return
        var apkUrl = ""
        for (i in 0 until assets.length()) { val a = assets.getJSONObject(i); if (a.optString("name").endsWith(".apk")) apkUrl = a.optString("browser_download_url") }
        if (apkUrl.isBlank()) { status = "Newer build found but it has no APK"; return }
        status = "Downloading $tag..."
        val dir = File(ctx.getExternalFilesDir(null), "updates").also { it.mkdirs() }
        val out = File(dir, "update.apk")
        val d = open(apkUrl, null, "application/octet-stream")
        if (d.responseCode != 200) { status = "Download failed (HTTP ${d.responseCode})"; d.disconnect(); return }
        d.inputStream.use { i -> out.outputStream().use { o -> i.copyTo(o) } }; d.disconnect()
        readyFile = out; readyName = tag; status = "Update $tag downloaded. Ready to install."
    }

    /** Returns false if Android first needs the person to allow installs from this app. */
    fun install(ctx: Context): Boolean {
        val f = readyFile ?: return true
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
