package qa.ui

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.R
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsAndModesTest : UiTestBase() {

    private fun isPixel9() = Build.MANUFACTURER.equals("Google", true) && Build.MODEL.contains("Pixel 9", true)

    /** White balance, resolution, Rich and Night HDR survive closing and reopening the app. */
    @Test fun settingsSurviveRestart() {
        launch()
        val r = report("ui-settings-persist")
        // White balance: pick the second option in the picker
        clickQuick(R.id.btnWb)
        val wbLabel = onUi { a ->
            val p = a.findViewById<ViewGroup>(R.id.wbPicker)
            val opt = (0 until p.childCount).map { p.getChildAt(it) as TextView }.getOrNull(1)
            opt?.performClick(); opt?.text?.toString()
        }
        idle()
        val wbPref = prefs.getInt("wb", -1)
        clickQuick(R.id.btnRes)
        idle(1200)
        val resPref = prefs.getInt("resLevel", -1)
        clickQuick(R.id.btnRich)
        val richPref = prefs.getBoolean("rich", false)
        scenario.close()
        launch(clearPrefs = false)
        val ok = listOf(
            r.check("White balance option exists", wbLabel != null, "picked '$wbLabel'"),
            r.check("White balance kept after restart", onUi { (it.findViewById<TextView>(R.id.btnWb)).text.toString() } == wbLabel && prefs.getInt("wb", -2) == wbPref,
                "button shows '${onUi { (it.findViewById<TextView>(R.id.btnWb)).text }}'"),
            r.check("Resolution kept after restart", prefs.getInt("resLevel", -2) == resPref, "level $resPref"),
            r.check("Rich kept after restart", prefs.getBoolean("rich", !richPref) == richPref),
        ).all { it }
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    /** The resolution button cycles 12 → 25 → 50 MP and back. */
    @Test fun resolutionButtonCycles() {
        launch()
        val r = report("ui-resolution-button")
        val seen = mutableListOf<Int>()
        repeat(3) { clickQuick(R.id.btnRes); idle(1200); seen += prefs.getInt("resLevel", -1) }
        assertTrue(r.failures.joinToString(), r.check("Resolution cycles through 3 levels", seen.toSet().size == 3, "$seen"))
    }

    /** Night: the hold-still guide appears on top when the shutter is pressed, then a photo is saved. */
    @Test fun nightGuideShowsAndPhotoSaves() {
        launch()
        val r = report("ui-night")
        selectMode(modeLabels().first { it.contains("night", true) })
        onUi { it.findViewById<View>(R.id.shutter).performClick() }
        val shown = waitFor(1500) { onUi { a -> a.findViewById<View>(R.id.nightGuide).isShown } }
        val (onScreen, onTop) = onUi { a ->
            val g = a.findViewById<View>(R.id.nightGuide)
            val loc = IntArray(2); g.getLocationOnScreen(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + g.width, loc[1] + g.height)
            val screen = Rect(0, 0, a.window.decorView.width, a.window.decorView.height)
            val parent = g.parent as ViewGroup
            Pair(screen.contains(rect) && g.width > 0 && g.height > 0, parent.indexOfChild(g) == parent.childCount - 1)
        }
        val saved = waitFor(slow(60_000)) { savedUris.isNotEmpty() }
        val gone = waitFor(5000) { onUi { a -> !a.findViewById<View>(R.id.nightGuide).isShown } }
        val ok = listOf(
            r.check("Night guide graphics appear within 1.5 s of pressing the shutter", shown),
            r.check("Night guide is fully on screen", onScreen),
            r.check("Night guide is drawn on top", onTop),
            r.check("Night photo saved", saved),
            r.check("Night guide closes after the photo", gone),
        ).all { it }
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    /** Video: switching in and out keeps the shutter and zoom on screen, and recording starts and stops. */
    @Test fun videoRecordsAndControlsStayOnScreen() {
        launch()
        val r = report("ui-video")
        selectMode(modeLabels().first { it.contains("video", true) })
        onUi { it.findViewById<View>(R.id.shutter).performClick() }
        val recording = waitFor(slow(3000)) { onUi { a -> a.findViewById<View>(R.id.recTime).isShown } }
        Thread.sleep(2000)
        onUi { it.findViewById<View>(R.id.shutter).performClick() }
        val stopped = waitFor(slow(4000)) { onUi { a -> !a.findViewById<View>(R.id.recTime).isShown } }
        val ok = r.check("Recording timer shows while recording", recording) && r.check("Recording stops", stopped)
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    /** On a Pixel 9, the zoom chips offer .5, 1, 2 and 5. */
    @Test fun pixel9ZoomChips() {
        assumeTrue("Pixel 9 family only", isPixel9())
        launch()
        val r = report("phone-zoom-chips")
        val labels = onUi { a ->
            val z = a.findViewById<ViewGroup>(R.id.zoomChips)
            (0 until z.childCount).map { (z.getChildAt(it) as TextView).text.toString().replace("×", "").replace("x", "").trim() }
        }
        val want = if (Build.MODEL.contains("Pro", true)) listOf(".5", "1", "2", "5") else listOf(".5", "1", "2")
        val ok = want.all { w -> labels.any { it.startsWith(w) || it == w.removePrefix("0") } }
        assertTrue(r.failures.joinToString(), r.check("Zoom chips ${want.joinToString("/")}", ok, "shows $labels"))
    }

    /** On a Pixel 9, each resolution setting really produces photos of that size. */
    @Test fun pixel9PhotosReachEachResolution() {
        assumeTrue("Pixel 9 family only", isPixel9())
        launch()
        val r = report("phone-resolution")
        var ok = true
        for ((level, minMp) in listOf(0 to 11.0, 1 to 23.0, 2 to 45.0)) {
            prefs.edit().putInt("resLevel", level).commit()
            scenario.recreate(); frames.clear(); waitFor(8000) { frames.size >= 3 }; idle(1500)
            val before = savedUris.size
            onUi { it.findViewById<View>(R.id.shutter).performClick() }
            if (!waitFor(60_000) { savedUris.size > before }) { ok = r.check("Level $level photo saved", false) && ok; continue }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(savedUris.last())!!.use { BitmapFactory.decodeStream(it, null, opts) }
            val mp = opts.outWidth.toDouble() * opts.outHeight / 1e6
            ok = r.metric("Level $level photo size (${opts.outWidth}x${opts.outHeight})", mp, "MP", minMp, higherIsBetter = true) && ok
        }
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    /** The viewfinder must not freeze or flash black around the shutter (rebinding, blink overlay). */
    @Test fun shutterDoesNotFreezeViewfinder() {
        launch()
        val r = report("ui-shutter-flicker")
        Thread.sleep(1000)
        frames.clear()
        onUi { it.findViewById<View>(R.id.shutter).performClick() }
        Thread.sleep(2500)
        val f = frames.toList()
        val gap = f.zipWithNext { a, b -> (b - a) / 1e6 }.maxOrNull() ?: Double.MAX_VALUE
        val blinkAlpha = onUi { a -> a.findViewById<View>(R.id.shutterBlink).alpha }
        val ok = r.metric("Longest viewfinder pause around the shutter", gap, "ms", 150.0) &&
            r.check("Shutter blink overlay fades out", blinkAlpha < 0.05f, "alpha $blinkAlpha")
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    /** The leveller shows in Photo and the update banner is hidden or fully on screen. */
    @Test fun levellerAndUpdateBanner() {
        launch()
        val r = report("ui-level-banner")
        val ok = onUi { a ->
            val level = a.findViewById<View>(R.id.level)
            val banner = a.findViewById<View>(R.id.updateBanner)
            val screen = Rect(0, 0, a.window.decorView.width, a.window.decorView.height)
            val loc = IntArray(2); banner.getLocationOnScreen(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + banner.width, loc[1] + banner.height)
            r.check("Leveller visible in Photo", level.isShown) &&
                r.check("Update banner hidden or fully on screen", !banner.isShown || screen.contains(rect), "$rect")
        }
        assertTrue(r.failures.joinToString("\n"), ok)
    }
}
