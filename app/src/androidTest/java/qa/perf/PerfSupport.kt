package qa.perf

import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.CaptureTimings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pass/fail limits for "it snaps like a Pixel". Times in milliseconds.
 * Change them here; every on-phone test reads from this one place.
 */
object Budgets {
    /** Tap to frame grabbed from the sensor. Zero-shutter-lag capture is well under this. */
    const val SHUTTER_TO_CAPTURE_P90 = 250.0
    /** Tap to photo in the gallery, look applied. */
    const val SHUTTER_TO_SAVED_P90 = 1500.0
    /** Rapid taps (one every 200 ms) that must turn into photos, out of 5. */
    const val RAPID_TAPS_KEPT = 5
    /** App open to first viewfinder frame. */
    const val LAUNCH_TO_FIRST_FRAME = 1200.0
    /** Viewfinder smoothness. */
    const val PREVIEW_FPS_MIN = 28.0
    const val PREVIEW_LONGEST_GAP = 100.0
    /** Colour step on a 12 MP photo, on the phone (all cores). */
    const val COLOUR_STEP_12MP = 350.0
    /** Standard Photo RAW burst, shooting 5 as fast as possible: tap until the shutter is free again. */
    const val BURST_PRESS_TO_READY = 700.0
    /** Tap to saved for the first of the 5, and for the fifth (it waits for the four merges before it). */
    const val BURST_FIRST_SAVED = 3000.0
    const val BURST_FIFTH_SAVED = 10000.0
    /** Extra app memory (PSS) at the busiest moment of the 5-shot burst. */
    const val BURST_PEAK_MEMORY_MB = 900.0
}

/** Collects CaptureTimings events while a test runs. */
class TimingRecorder : CaptureTimings.Listener {
    val shutter = ConcurrentHashMap<Long, Long>()
    val captured = ConcurrentHashMap<Long, Long>()
    val saved = ConcurrentHashMap<Long, Long>()
    val savedUris = CopyOnWriteArrayList<Uri>()
    /** Sensor timestamps of viewfinder frames (for frame rate and stalls). */
    val frames = CopyOnWriteArrayList<Long>()
    /** When each frame reached the app, SystemClock.elapsedRealtimeNanos() (for launch time). */
    val frameArrivals = CopyOnWriteArrayList<Long>()

    override fun onShutter(id: Long, atMs: Long) { shutter[id] = atMs }
    override fun onCaptured(id: Long, atMs: Long) { captured[id] = atMs }
    override fun onSaved(id: Long, atMs: Long, uri: Uri) { saved[id] = atMs; savedUris += uri }
    override fun onPreviewFrame(timestampNs: Long) {
        frames += timestampNs
        frameArrivals += android.os.SystemClock.elapsedRealtimeNanos()
    }

    fun install() { CaptureTimings.listener = this }
    fun uninstall() { if (CaptureTimings.listener === this) CaptureTimings.listener = null }

    fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return true; Thread.sleep(10) }
        return condition()
    }
}

fun percentile(values: List<Double>, p: Double): Double {
    require(values.isNotEmpty())
    val s = values.sorted()
    val idx = ((p / 100.0) * (s.size - 1)).coerceIn(0.0, (s.size - 1).toDouble())
    val lo = s[idx.toInt()]; val hi = s[minOf(idx.toInt() + 1, s.size - 1)]
    return lo + (hi - lo) * (idx - idx.toInt())
}

/** Prints a result line and sends it to the test runner, so it shows in Android Studio and the CLI. */
fun report(name: String, value: Double, unit: String, budget: Double, lowerIsBetter: Boolean = true) {
    val ok = if (lowerIsBetter) value <= budget else value >= budget
    val line = "%s: %.1f %s (budget %s %.0f) %s".format(name, value, unit, if (lowerIsBetter) "≤" else "≥", budget, if (ok) "PASS" else "FAIL")
    Log.i("TonoPerf", line)
    InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "\n$line") })
}
