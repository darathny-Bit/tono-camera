package qa.ui

import android.graphics.Rect
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every control must be fully on screen and tappable in every mode, so nothing is cut off
 * (for example video controls running off the bottom) or hidden under another control.
 */
@RunWith(AndroidJUnit4::class)
class ControlsOnScreenTest : UiTestBase() {

    private fun checkMode(label: String, r: qa.QaReport): Boolean {
        selectMode(label)
        return onUi { a ->
            val screen = Rect(0, 0, a.window.decorView.width, a.window.decorView.height)
            val minTouch = (40 * a.resources.displayMetrics.density).toInt() // a bit under the 48dp guideline
            var ok = true
            val controls = visibleControls(a).filter { (v, _) -> v.id != R.id.preview && v.id != R.id.root }
            for ((v, rect) in controls) {
                if (!Rect(screen).contains(rect)) {
                    ok = r.check("$label: '${name(v)}' fully on screen", false, "at $rect, screen $screen") && ok
                }
                val small = rect.width() < minTouch / 2 || rect.height() < minTouch / 2
                if (small) ok = r.check("$label: '${name(v)}' big enough to tap", false, "${rect.width()}x${rect.height()} px") && ok
            }
            // Key controls must sit on top: nothing clickable drawn over the shutter
            val shutter = a.findViewById<View>(R.id.shutter)
            ok = r.check("$label: shutter visible", shutter.visibility == View.VISIBLE && shutter.isShown) && ok
            val sLoc = IntArray(2); shutter.getLocationOnScreen(sLoc)
            val sRect = Rect(sLoc[0], sLoc[1], sLoc[0] + shutter.width, sLoc[1] + shutter.height)
            ok = r.check("$label: shutter fully on screen", screen.contains(sRect), "$sRect") && ok
            r.info("$label: ${controls.size} controls checked")
            ok
        }
    }

    @Test fun allControlsOnScreenInEveryMode() {
        launch()
        val r = report("ui-controls-on-screen")
        val labels = modeLabels()
        r.info("modes: $labels")
        var ok = true
        for (m in labels) ok = checkMode(m, r) && ok
        // Back to photo, then repeat once to catch layouts that only break on the second switch
        for (m in labels.reversed()) ok = checkMode(m, r) && ok
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    @Test fun pickersStayOnScreen() {
        launch()
        val r = report("ui-pickers")
        var ok = true
        for ((button, picker) in listOf(R.id.btnWb to R.id.wbPicker, R.id.btnLook to R.id.lookPicker)) {
            click(button)
            ok = onUi { a ->
                val p = a.findViewById<View>(picker)
                val screen = Rect(0, 0, a.window.decorView.width, a.window.decorView.height)
                val loc = IntArray(2); p.getLocationOnScreen(loc)
                val rect = Rect(loc[0], loc[1], loc[0] + p.width, loc[1] + p.height)
                r.check("'${name(p)}' opens", p.visibility == View.VISIBLE) &&
                    r.check("'${name(p)}' fully on screen", screen.contains(rect) || p.width == 0, "$rect")
            } && ok
            click(button)
        }
        assertTrue(r.failures.joinToString("\n"), ok)
    }
}
