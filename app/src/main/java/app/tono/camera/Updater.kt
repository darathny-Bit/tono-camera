package app.tono.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps Tono up to date from the GitHub releases that CI publishes (tags "build-N", where N is
 * the versionCode). The repo is private, so it reads with a read-only token that you paste in
 * once; the token stays on the phone.
 *
 * Flow: on launch (at most every few hours) check the latest release; if it is newer, download
 * the APK in the background. When you leave the app, install it: silently once Android lets
 * Tono update itself, otherwise with one confirmation tap.
 */
object Updater {
    private const val TAG = "TonoUpdate"
    private const val REPO = "darathny-Bit/tono-camera"
    private const val CHECK_EVERY_MS = 3 * 60 * 60 * 1000L
    const val TOKEN_HELP_URL = "https://github.com/settings/personal-access-tokens/new"

    data class Release(val number: Long, val tag: String, val apkApiUrl: String, val notes: String)

    sealed class State {
        data object Idle : State()
        data object NoToken : State()
        data object UpToDate : State()
        data class Ready(val release: Release, val apk: File) : State()
        data class Failed(val message: String) : State()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("tono_update", Context.MODE_PRIVATE)

    fun token(c: Context): String? = prefs(c).getString("token", null)?.takeIf { it.isNotBlank() }

    fun setToken(c: Context, token: String?) {
        prefs(c).edit().putString("token", token?.trim()).putLong("last_check", 0).apply()
    }

    fun currentVersion(c: Context): Long =
        c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode

    fun currentVersionName(c: Context): String =
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?"

    fun isDue(c: Context): Boolean =
        System.currentTimeMillis() - prefs(c).getLong("last_check", 0) > CHECK_EVERY_MS

    /** Checks GitHub and downloads a newer APK if there is one. Safe to call from any thread. */
    suspend fun checkAndDownload(c: Context): State = withContext(Dispatchers.IO) {
        val token = token(c) ?: return@withContext State.NoToken
        try {
            val release = latestRelease(token) ?: return@withContext State.Failed("No APK in the latest build")
            prefs(c).edit().putLong("last_check", System.currentTimeMillis()).apply()
            if (release.number <= currentVersion(c)) return@withContext State.UpToDate
            val apk = File(c.cacheDir, "updates/Tono-${release.number}.apk")
            if (!apk.exists() || apk.length() == 0L) {
                apk.parentFile?.listFiles()?.forEach { it.delete() }
                apk.parentFile?.mkdirs()
                download(release.apkApiUrl, token, apk)
            }
            State.Ready(release, apk)
        } catch (t: Throwable) {
            Log.w(TAG, "Update check failed", t)
            State.Failed(t.message ?: "Update check failed")
        }
    }

    private fun latestRelease(token: String): Release? {
        val conn = (URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection)
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        try {
            when (conn.responseCode) {
                200 -> {}
                401, 403 -> error("GitHub key was refused. Check it can read tono-camera.")
                404 -> error("GitHub can't see tono-camera with this key.")
                else -> error("GitHub answered ${conn.responseCode}")
            }
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val tag = json.getString("tag_name")
            val number = tag.substringAfterLast('-').toLongOrNull() ?: return null
            val assets = json.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) {
                    return Release(number, tag, a.getString("url"), json.optString("body"))
                }
            }
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun download(apiUrl: String, token: String, dest: File) {
        // GitHub answers with a redirect to signed storage; follow it without the key.
        var conn = URL(apiUrl).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/octet-stream")
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        var hops = 0
        while (conn.responseCode in 300..399 && hops++ < 5) {
            val next = conn.getHeaderField("Location") ?: error("Download redirect without location")
            conn.disconnect()
            conn = URL(next).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
        }
        if (conn.responseCode != 200) error("Download failed (${conn.responseCode})")
        val tmp = File(dest.path + ".part")
        conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        conn.disconnect()
        if (!tmp.renameTo(dest)) error("Could not store the update")
    }

    /** True when Android will let Tono install its own update without asking. */
    fun canUpdateSilently(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        // Android asked for a tap last time; don't try silently again on this version.
        if (prefs(c).getLong("needs_tap_version", -1) == currentVersion(c)) return false
        return try {
            c.packageManager.getInstallSourceInfo(c.packageName).installingPackageName == c.packageName
        } catch (_: Exception) { false }
    }

    fun markNeedsTap(c: Context) {
        prefs(c).edit().putLong("needs_tap_version", currentVersion(c)).apply()
    }

    /** Hands the APK to Android's installer. Tono restarts on the new version afterwards. */
    fun install(c: Context, apk: File) {
        val installer = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("tono.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(c, InstallResultReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(c, id, intent, flags)
            session.commit(pending.intentSender)
        }
    }
}

/** Receives the installer's answer; shows Android's confirmation screen when it is needed. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.markNeedsTap(context)
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                confirm?.let { context.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> Log.i("TonoUpdate", "Updated")
            else -> Log.w(
                "TonoUpdate",
                "Install status $status: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"
            )
        }
    }
}
