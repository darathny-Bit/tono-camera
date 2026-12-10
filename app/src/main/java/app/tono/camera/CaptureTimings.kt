package app.tono.camera

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * Shutter-to-save timing, for performance tests. Each photo gets an id; times are
 * SystemClock.elapsedRealtime() milliseconds. Logged under the "TonoTiming" tag and passed to
 * [listener] if one is set.
 */
object CaptureTimings {
    data class Shot(val id: Long, val shutterMs: Long)

    interface Listener {
        fun onShutter(id: Long, atMs: Long) {}
        fun onCaptured(id: Long, atMs: Long) {}
        fun onSaved(id: Long, atMs: Long, uri: Uri) {}
        /** Once per preview frame; sensor timestamp in ns (SENSOR_TIMESTAMP). */
        fun onPreviewFrame(timestampNs: Long) {}
    }

    @Volatile var listener: Listener? = null
    private val ids = AtomicLong()

    fun shutterPressed(): Shot {
        val shot = Shot(ids.incrementAndGet(), SystemClock.elapsedRealtime())
        Log.i(TAG, "shutter id=${shot.id} t=${shot.shutterMs}")
        listener?.onShutter(shot.id, shot.shutterMs)
        return shot
    }

    fun captured(shot: Shot) {
        val now = SystemClock.elapsedRealtime()
        Log.i(TAG, "captured id=${shot.id} t=$now dt=${now - shot.shutterMs}")
        listener?.onCaptured(shot.id, now)
    }

    fun saved(shot: Shot, uri: Uri) {
        val now = SystemClock.elapsedRealtime()
        Log.i(TAG, "saved id=${shot.id} t=$now dt=${now - shot.shutterMs} uri=$uri")
        val st = synchronized(stages) { stages.remove(shot.id)?.toString() }
        lastSummary = "${now - shot.shutterMs} ms shutter to saved" + (st?.let { " ($it)" } ?: "")
        listener?.onSaved(shot.id, now, uri)
    }

    /** One processing stage of a shot took [ms] (for finding where the time goes). */
    fun stage(shot: Shot, name: String, ms: Long) {
        Log.i(TAG, "stage id=${shot.id} $name=${ms}ms")
        synchronized(stages) {
            val sb = stages.getOrPut(shot.id) { StringBuilder() }
            if (sb.isNotEmpty()) sb.append(", ")
            sb.append("$name ${ms} ms")
        }
    }

    private val stages = HashMap<Long, StringBuilder>()

    /** The last saved shot: shutter to saved, and its stages (info screen). */
    @Volatile var lastSummary = "no photo yet"
        private set

    fun previewFrame(timestampNs: Long) {
        listener?.onPreviewFrame(timestampNs)
    }

    private const val TAG = "TonoTiming"
}
