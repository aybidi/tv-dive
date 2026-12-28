package dev.tvdive

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Version numbers like "0.1.12". Pure, so it can be unit tested. */
object Versions {
    /** True when [latest] is a higher version than [current]. Unreadable versions never count as newer. */
    fun isNewer(latest: String, current: String): Boolean {
        val a = parts(latest) ?: return false
        val b = parts(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parts(version: String): List<Int>? {
        val cleaned = version.trim().removePrefix("v")
        if (cleaned.isEmpty()) return null
        val out = ArrayList<Int>()
        for (piece in cleaned.split(".")) out.add(piece.toIntOrNull() ?: return null)
        return out
    }
}

/**
 * Updates the app from the newest GitHub release, so a new build does not need the Downloader app again.
 * Android checks that the new build is signed with the same key before it replaces the old one.
 */
object Updater {
    private const val REPO = "aybidi/tv-dive"
    private val ASSET = if (BuildConfig.DEBUG) "tv-dive-debug.apk" else "tv-dive.apk"
    private val APK_URL = "https://github.com/$REPO/releases/latest/download/$ASSET"
    private const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val CACHE_MS = 10 * 60 * 1000L

    @Volatile
    private var busy = false
    private var cachedVersion: String? = null
    private var cachedAt = 0L

    /** The newest released version, like "0.1.12", or null when it cannot be looked up right now. */
    @Synchronized
    fun latestVersion(http: OkHttpClient): String? {
        val now = System.currentTimeMillis()
        if (cachedVersion != null && now - cachedAt < CACHE_MS) return cachedVersion
        return try {
            val request = Request.Builder()
                .url(LATEST_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "tv-dive")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP " + response.code)
                val tag = JSONObject(response.body?.string() ?: "").optString("tag_name", "")
                if (tag.isEmpty()) throw IOException("no version in the reply")
                cachedVersion = tag.removePrefix("v")
                cachedAt = now
                cachedVersion
            }
        } catch (e: Exception) {
            AppLog.add("update", "could not look up the newest version: " + e.message)
            null
        }
    }

    /** Downloads the newest build and hands it to Android to install. Blocking. Returns a short message. */
    fun downloadAndInstall(ctx: Context, http: OkHttpClient): String {
        if (busy) return "An update is already under way."
        busy = true
        try {
            val file = File(ctx.cacheDir, "update.apk")
            val request = Request.Builder().url(APK_URL).header("User-Agent", "tv-dive").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("the download answered HTTP " + response.code)
                val body = response.body ?: throw IOException("the download was empty")
                file.outputStream().use { out -> body.byteStream().copyTo(out) }
            }
            if (file.length() < 100_000) throw IOException("the download is too small to be the app")
            AppLog.add("update", "downloaded " + file.length() + " bytes from " + APK_URL)

            val installer = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                // An app may update itself without another question once the user has allowed it to install apps.
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("tv-dive", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(ctx, UpdateReceiver::class.java)
                var flags = PendingIntent.FLAG_UPDATE_CURRENT
                if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
                session.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
            }
            file.delete()
            return "The update is downloaded. If the TV asks, confirm it there. TV Dive closes while it updates."
        } catch (e: Exception) {
            AppLog.add("update", "failed: " + e.javaClass.simpleName + ": " + e.message)
            return "The update did not work: " + (e.message ?: e.javaClass.simpleName)
        } finally {
            busy = false
        }
    }
}

/** Hears back from Android's installer about an update that TV Dive started. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants a yes on screen. Only a screen that is showing may open that question.
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                val listener = Hub.listener
                if (confirm == null || listener == null) {
                    AppLog.add("update", "Android wants the update confirmed, but TV Dive is not on screen")
                } else {
                    AppLog.add("update", "asking on the TV to confirm the update")
                    listener.onConfirmUpdate(confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> AppLog.add("update", "installed")
            else -> AppLog.add("update", "Android refused the update (status $status): $message")
        }
    }
}
