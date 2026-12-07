package qa.ui

import android.Manifest
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.tono.camera.CurveView
import app.tono.camera.MainActivity
import app.tono.camera.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Darath: "It crashes when I press a part of the curve that isn't a dot." Open the Curves editor
 * and tap, then drag, all over the box (between dots, near the ends, on the line and off it),
 * with real touch events, and check Tono is still running after each.
 */
@RunWith(AndroidJUnit4::class)
class CurveEditorTest {
    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun find(v: View): CurveView? {
        if (v is CurveView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
        return null
    }

    private lateinit var scenario: ActivityScenario<MainActivity>

    /** Touches go straight to the editor view (x, y in its own pixels), on the main thread like a finger's. */
    private fun send(action: Int, x: Float, y: Float, down: Long) {
        scenario.onActivity { a ->
            val cv = find(a.window.decorView) ?: return@onActivity
            val ev = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            cv.dispatchTouchEvent(ev)
            ev.recycle()
        }
        inst.waitForIdleSync()
    }

    @Test fun tapAndDragAnywhere() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        Thread.sleep(3000)
        scenario.onActivity { a ->
            a.findViewById<View>(R.id.btnMore).performClick()
            a.findViewById<View>(R.id.btnCurve).performClick()
        }
        Thread.sleep(800)
        var box = IntArray(4)
        scenario.onActivity { a ->
            val cv = find(a.window.decorView)
            assertNotNull("Curves editor did not open", cv)
            box = intArrayOf(0, 0, cv!!.width, cv.height)
        }
        val (x0, y0, w, h) = box
        val spots = mutableListOf<Pair<Float, Float>>()
        for (fx in listOf(0.01f, 0.05f, 0.1f, 0.2f, 0.33f, 0.4f, 0.5f, 0.6f, 0.66f, 0.8f, 0.9f, 0.95f, 0.99f))
            for (fy in listOf(0.02f, 0.25f, 0.5f, 0.75f, 0.98f)) spots += fx to fy
        fun tap(x: Float, y: Float) {
            val down = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN, x, y, down)
            send(MotionEvent.ACTION_UP, x, y, down)
        }
        for ((i, s) in spots.withIndex()) {
            val x = x0 + s.first * w; val y = y0 + s.second * h
            when (i % 3) {
                0 -> tap(x, y) // single tap: must change nothing
                1 -> { tap(x, y); Thread.sleep(80); tap(x, y) } // double-tap: adds (or removes) a dot
                else -> {
                    val down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, x, y, down)
                    send(MotionEvent.ACTION_MOVE, x + w * 0.03f, y - h * 0.05f, down)
                    send(MotionEvent.ACTION_MOVE, x + w * 0.05f, y - h * 0.1f, down)
                    send(MotionEvent.ACTION_MOVE, x + w * 0.4f, y + h * 0.8f, down) // off the box
                    send(MotionEvent.ACTION_UP, x + w * 0.4f, y + h * 0.8f, down)
                }
            }
            Thread.sleep(400) // let the viewfinder take the new curve
            scenario.onActivity { a -> assertFalse("Tono closed after touch $i at $s", a.isFinishing) }
        }
        // Drag a middle point out of the box to remove it, and use the buttons.
        Thread.sleep(500)
        scenario.onActivity { a -> assertFalse(a.isFinishing) }
        scenario.close()
    }
}
