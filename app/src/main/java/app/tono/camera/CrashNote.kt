package app.tono.camera

import android.content.Context
import java.io.File

/**
 * Keeps the last crash (time, build, stack trace) in a small file, so the next launch can show it
 * and Darath can copy it to us. Bugs reported only as "it closes" were hard to pin down without it.
 */
object CrashNote {
    private const val FILE = "last_crash.txt"
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val version = try {
                    app.packageManager.getPackageInfo(app.packageName, 0).versionName
                } catch (_: Throwable) { "?" }
                val sw = java.io.StringWriter()
                error.printStackTrace(java.io.PrintWriter(sw))
                File(app.filesDir, FILE).writeText(
                    "Tono $version, ${java.util.Date()}, thread ${thread.name}\n$sw"
                )
            } catch (_: Throwable) {}
            previous?.uncaughtException(thread, error)
        }
    }

    /** The last crash report, once (it is deleted after reading). */
    fun takeLast(context: Context): String? {
        val f = File(context.filesDir, FILE)
        if (!f.exists()) return null
        return try { f.readText().also { f.delete() } } catch (_: Throwable) { null }
    }
}
