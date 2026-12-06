package app.tono.camera

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tells you when a newer Tono build is on GitHub (tags "build-N", where N is the versionCode).
 * The repo is private, so it reads with a read-only token you paste in once; the token stays on
 * the phone. Tono deliberately does not install APKs itself: an app that can install apps gets
 * flagged by Play Protect. Tapping the banner opens the release so you can download it, or use an
 * updater app such as Obtainium for fully automatic installs.
 */
object Updater {
    private const val TAG = "TonoUpdate"
    private const val REPO = "darathny-Bit/tono-camera"
    private const val CHECK_EVERY_MS = 3 * 60 * 60 * 1000L
    const val TOKEN_HELP_URL = "https://github.com/settings/personal-access-tokens/new"

    data class Release(val number: Long, val tag: String, val pageUrl: String)

    sealed class State {
        data object NoToken : State()
        data object UpToDate : State()
        data class Available(val release: Release) : State()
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

    suspend fun check(c: Context): State = withContext(Dispatchers.IO) {
        val token = token(c) ?: return@withContext State.NoToken
        try {
            val release = latestRelease(token) ?: return@withContext State.Failed("No build found")
            prefs(c).edit().putLong("last_check", System.currentTimeMillis()).apply()
            if (release.number <= currentVersion(c)) State.UpToDate else State.Available(release)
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
            return Release(number, tag, json.getString("html_url"))
        } finally {
            conn.disconnect()
        }
    }
}
