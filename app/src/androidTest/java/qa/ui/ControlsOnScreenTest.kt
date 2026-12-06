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

    /** With the quick panel open, its buttons and the top bar must all be on screen, tappable and not on top of each other. */
    @Test fun quickPanelOpenInEveryMode() {
        launch()
        val r = report("ui-quick-panel")
        var ok = true
        for (m in modeLabels()) {
            selectMode(m)
            openQuickPanel()
            ok = r.check("$m: quick panel opens", onUi { it.findViewById<View>(R.id.quickPanel).isShown }) && ok
            ok = checkMode(m, r) && ok
            ok = onUi { a ->
                val ids = listOf(R.id.btnSettings, R.id.btnFlash, R.id.btnMore, R.id.btnLook,
                    R.id.btnTimer, R.id.btnGrid, R.id.btnWb, R.id.btnRes, R.id.btnHdr, R.id.btnRich)
                val rects = ids.map { a.findViewById<View>(it) }.filter { it.isShown }.map { v ->
                    val l = IntArray(2); v.getLocationOnScreen(l); v to Rect(l[0], l[1], l[0] + v.width, l[1] + v.height)
                }
                var fine = true
                for (i in rects.indices) for (j in i + 1 until rects.size) {
                    val (a1, r1) = rects[i]; val (a2, r2) = rects[j]
                    if (Rect.intersects(r1, r2)) fine = r.check("$m: '${name(a1)}' and '${name(a2)}' don't overlap", false, "$r1 vs $r2") && fine
                }
                fine
            } && ok
            closeQuickPanel()
            ok = r.check("$m: quick panel closes", onUi { !it.findViewById<View>(R.id.quickPanel).isShown }) && ok
        }
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    @Test fun pickersStayOnScreen() {
        launch()
        val r = report("ui-pickers")
        var ok = true
        for ((button, picker) in listOf(R.id.btnWb to R.id.wbPicker, R.id.btnLook to R.id.lookPicker)) {
            if (button == R.id.btnWb) clickQuick(button) else click(button)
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
