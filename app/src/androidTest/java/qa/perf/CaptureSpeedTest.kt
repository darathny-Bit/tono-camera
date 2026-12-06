package qa.perf

import android.Manifest
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.tono.camera.MainActivity
import app.tono.camera.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-phone speed tests for the real app: point the phone at something ordinary (a room, not a
 * black table), keep it on the default Photo mode with the timer off, and run:
 *   ./gradlew :app:connectedReleaseAndroidTest -Pandroid.testInstrumentationRunnerArguments.package=qa.perf
 * Photos these tests take are deleted afterwards.
 */
@RunWith(AndroidJUnit4::class)
class CaptureSpeedTest {

    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val rec = TimingRecorder()
    private lateinit var scenario: ActivityScenario<MainActivity>
    private var launchedAtNs = 0L

    @Before fun open() {
        rec.install()
        launchedAtNs = android.os.SystemClock.elapsedRealtimeNanos()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        assertTrue("Viewfinder never showed a frame (is the onPreviewFrame hook wired up?)",
            rec.waitFor(5000) { rec.frames.size >= 5 })
    }

    @After fun close() {
        // Let any save still running finish, then remove the test photos.
        rec.waitFor(5000) { rec.saved.size >= rec.shutter.size }
        scenario.close()
        rec.uninstall()
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        rec.savedUris.forEach { runCatching { resolver.delete(it, null, null) } }
    }

    private fun tapShutter() = scenario.onActivity { it.findViewById<View>(R.id.shutter).performClick() }

    @Test fun launchToFirstFrame() {
        val ms = (rec.frameArrivals.first() - launchedAtNs) / 1e6
        report("Open app to first viewfinder frame", ms, "ms", Budgets.LAUNCH_TO_FIRST_FRAME)
        assertTrue("App took %.0f ms to show the viewfinder".format(ms), ms <= Budgets.LAUNCH_TO_FIRST_FRAME)
    }

    @Test fun shutterToCaptureAndSave() {
        Thread.sleep(1000) // let exposure and focus settle, like a person raising the phone
        repeat(10) { i ->
            val before = rec.saved.size
            tapShutter()
            assertTrue("Shot ${i + 1} never saved", rec.waitFor(8000) { rec.saved.size > before })
            Thread.sleep(400)
        }
        val ids = rec.saved.keys
        val toCapture = ids.mapNotNull { id -> rec.captured[id]?.let { (it - rec.shutter[id]!!).toDouble() } }
        val toSaved = ids.map { id -> (rec.saved[id]!! - rec.shutter[id]!!).toDouble() }
        val cap90 = percentile(toCapture, 90.0); val save90 = percentile(toSaved, 90.0)
        report("Shutter to capture, median", percentile(toCapture, 50.0), "ms", Budgets.SHUTTER_TO_CAPTURE_P90)
        report("Shutter to capture, p90", cap90, "ms", Budgets.SHUTTER_TO_CAPTURE_P90)
        report("Shutter to saved photo, median", percentile(toSaved, 50.0), "ms", Budgets.SHUTTER_TO_SAVED_P90)
        report("Shutter to saved photo, p90", save90, "ms", Budgets.SHUTTER_TO_SAVED_P90)
        assertTrue("Shutter lag p90 %.0f ms > %.0f ms: not instant like a Pixel".format(cap90, Budgets.SHUTTER_TO_CAPTURE_P90),
            cap90 <= Budgets.SHUTTER_TO_CAPTURE_P90)
        assertTrue("Save time p90 %.0f ms > %.0f ms".format(save90, Budgets.SHUTTER_TO_SAVED_P90),
            save90 <= Budgets.SHUTTER_TO_SAVED_P90)
    }

    @Test fun rapidTapsAreNotDropped() {
        Thread.sleep(1000)
        repeat(5) { tapShutter(); Thread.sleep(200) }
        rec.waitFor(15000) { rec.saved.size >= 5 }
        val kept = rec.shutter.size.toDouble()
        report("Rapid taps that became photos (of 5)", kept, "shots", Budgets.RAPID_TAPS_KEPT.toDouble(), lowerIsBetter = false)
        assertTrue("Only ${kept.toInt()} of 5 quick taps took a photo: the shutter blocks until saving ends",
            kept >= Budgets.RAPID_TAPS_KEPT)
        assertTrue("Not every photo was saved", rec.saved.size >= rec.shutter.size)
    }

    @Test fun viewfinderIsSmooth() {
        Thread.sleep(500)
        rec.frames.clear()
        Thread.sleep(5000)
        val f = rec.frames.toList()
        assertTrue("Too few viewfinder frames to measure (${f.size})", f.size > 10)
        val fps = (f.size - 1) / ((f.last() - f.first()) / 1e9)
        val gap = f.zipWithNext { a, b -> (b - a) / 1e6 }.max()
        report("Viewfinder frame rate", fps, "fps", Budgets.PREVIEW_FPS_MIN, lowerIsBetter = false)
        report("Longest viewfinder stall", gap, "ms", Budgets.PREVIEW_LONGEST_GAP)
        assertTrue("Viewfinder runs at %.1f fps".format(fps), fps >= Budgets.PREVIEW_FPS_MIN)
        assertTrue("Viewfinder stalled for %.0f ms".format(gap), gap <= Budgets.PREVIEW_LONGEST_GAP)
    }
}
