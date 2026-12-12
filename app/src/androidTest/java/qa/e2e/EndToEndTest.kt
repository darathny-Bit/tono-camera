package qa.e2e

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.tono.camera.CaptureTimings
import app.tono.camera.MainActivity
import app.tono.camera.PatternCheck
import app.tono.camera.R
import app.tono.camera.ShotProcessing
import app.tono.camera.Updater
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * End to end on an emulator: every mode and control, with real captures through CameraX, the
 * merges and the save to the gallery. For each scenario it records shutter-to-free and
 * shutter-to-saved times, checks the saved photo (size, not black, not flat), keeps a small copy
 * and a screenshot, and checks Tono is still running. Results go to e2e/report.md in the app's
 * external files folder (the workflow pulls it). Emulator speed is not phone speed: compare
 * scenarios with each other, not with the Pixel.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class EndToEndTest {
    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context get() = inst.targetContext
    private val prefs get() = ctx.getSharedPreferences("tono", Context.MODE_PRIVATE)

    private class ShotTimes(var shutter: Long = 0, var captured: Long = 0, var saved: Long = 0, var uri: Uri? = null)
    private val shots = ConcurrentHashMap<Long, ShotTimes>()
    @Volatile private var previewFrames = 0

    private val listener = object : CaptureTimings.Listener {
        override fun onShutter(id: Long, atMs: Long) { shots.getOrPut(id) { ShotTimes() }.shutter = atMs }
        override fun onCaptured(id: Long, atMs: Long) { shots.getOrPut(id) { ShotTimes() }.captured = atMs }
        override fun onSaved(id: Long, atMs: Long, uri: Uri) { shots.getOrPut(id) { ShotTimes() }.apply { saved = atMs; this.uri = uri } }
        override fun onPreviewFrame(timestampNs: Long) { previewFrames++ }
    }

    @Before fun setUp() {
        CaptureTimings.listener = listener
        MainActivity.fakeFlashUnitForTests = false
        // A clean start for every scenario: defaults, then each test sets what it needs.
        prefs.edit().clear()
            .putLong("e2e", System.currentTimeMillis())
            .apply()
        ctx.getSharedPreferences("tono_update", Context.MODE_PRIVATE).edit()
            .putLong("last_check", System.currentTimeMillis()).apply() // no update check on launch
        outDir.mkdirs()
        // Shots still developing from the last scenario would queue ahead of this one's: wait for them.
        val until = SystemClock.elapsedRealtime() + 480_000
        while (ShotProcessing.count > 0 && SystemClock.elapsedRealtime() < until) Thread.sleep(250)
        if (ShotProcessing.count > 0) record("setup", "WARN", "${ShotProcessing.count} shots from earlier still developing after 8 min")
    }

    // ------------------------------------------------------------------ helpers

    private lateinit var scenario: ActivityScenario<MainActivity>

    private fun launch(setup: (android.content.SharedPreferences.Editor) -> Unit = {}) {
        prefs.edit().also(setup).commit()
        previewFrames = 0
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForPreview("launch")
    }

    private fun waitForPreview(what: String, frames: Int = 15) {
        previewFrames = 0
        val until = SystemClock.elapsedRealtime() + 30_000
        while (previewFrames < frames && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        assertTrue("No viewfinder frames after $what", previewFrames >= frames)
        Thread.sleep(1200) // auto exposure / focus settle, face and motion watch start
    }

    private fun onUi(block: (MainActivity) -> Unit) {
        scenario.onActivity(block)
        inst.waitForIdleSync()
    }

    private fun click(id: Int) = onUi { it.findViewById<View>(id).performClick() }

    private fun alive(where: String) {
        var finishing = true
        try { scenario.onActivity { finishing = it.isFinishing || it.isDestroyed } } catch (t: Throwable) {
            throw AssertionError("Tono is not running ($where): ${t.message}", t)
        }
        assertFalse("Tono closed ($where)", finishing)
    }

    /** The emulator sometimes shows a system "isn't responding" dialog (Pixel Launcher): press Wait so it isn't in the screenshot. */
    private fun dismissSystemDialogs() {
        try {
            val ua = inst.uiAutomation
            val info = ua.serviceInfo
            if (info.flags and android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS == 0) {
                info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                ua.serviceInfo = info
            }
            for (w in ua.windows) {
                val root = w.root ?: continue
                if (root.findAccessibilityNodeInfosByText("isn't responding").isNullOrEmpty()) continue
                var node = root.findAccessibilityNodeInfosByText("Wait").firstOrNull() ?: continue
                while (!node.isClickable) node = node.parent ?: break
                node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(TAG, "pressed Wait on a system dialog")
                Thread.sleep(500)
            }
        } catch (t: Throwable) { Log.w(TAG, "dialog check", t) }
    }

    private fun screenshot(name: String) {
        dismissSystemDialogs()
        try {
            val bmp = inst.uiAutomation.takeScreenshot() ?: return
            File(outDir, "screen-$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        } catch (t: Throwable) { Log.w(TAG, "screenshot $name", t) }
    }

    /** Press the shutter [count] times ([gapMs] apart) and wait until every saved photo is in. */
    private fun shoot(name: String, count: Int = 1, gapMs: Long = 0, timeoutMs: Long = 120_000, expectSaved: Int = count): List<ShotTimes> {
        val before = shots.keys.toSet()
        repeat(count) { i ->
            click(R.id.shutter)
            if (i < count - 1) Thread.sleep(gapMs)
        }
        val until = SystemClock.elapsedRealtime() + timeoutMs
        fun mine() = shots.filterKeys { it !in before }.values.filter { it.shutter > 0 }
        while (SystemClock.elapsedRealtime() < until) {
            val m = mine()
            if (m.count { it.saved > 0 } >= expectSaved && ShotProcessing.count == 0) break
            Thread.sleep(200)
        }
        Thread.sleep(300)
        val m = mine()
        val saved = m.filter { it.saved > 0 }
        alive(name)
        if (saved.size < expectSaved) {
            screenshot("$name-FAILED")
            record(name, "FAIL", "pressed $count, shutter events ${m.size}, saved ${saved.size} (wanted $expectSaved) in ${timeoutMs / 1000} s")
            throw AssertionError("$name: saved ${saved.size} of $expectSaved photos (shutter events ${m.size})")
        }
        return saved.sortedBy { it.shutter }
    }

    /** Opens a saved photo: its size, brightness and spread; keeps a small copy for review. */
    private fun inspect(name: String, uri: Uri): String {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth; val h = bounds.outHeight
        assertTrue("$name: photo did not decode", w > 0 && h > 0)
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= 1200) sample *= 2
        val bmp = cr.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }!!
        val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        var sum = 0.0; var sq = 0.0; var sr = 0.0; var sg = 0.0; var sb = 0.0
        for (c in px) {
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val y = 0.299 * r + 0.587 * g + 0.114 * b
            sum += y; sq += y * y; sr += r; sg += g; sb += b
        }
        val n = px.size.toDouble()
        val mean = sum / n; val sd = sqrt((sq / n - mean * mean).coerceAtLeast(0.0))
        File(outDir, "photo-$name.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        val grid = gridCheck(name, uri, w, h)
        assertTrue("$name: photo is black or white (mean $mean)", mean in 6.0..249.0)
        assertTrue("$name: photo is flat (sd $sd)", sd > 2.0)
        val mp = w.toLong() * h / 1_000_000.0
        return "%dx%d (%.1f MP), mean %.0f, sd %.0f, RGB %.0f/%.0f/%.0f; %s".format(w, h, mp, mean, sd, sr / n, sg / n, sb / n, grid)
    }

    /**
     * Darath, 2026-12-12: "every single feature" must be free of the pixel grid. Every saved photo
     * of every scenario is checked at full resolution (the middle of the frame, up to 2048 px a
     * side, so 50 MP fits in memory) with [PatternCheck]; a 512-px full-resolution crop is kept.
     */
    private fun gridCheck(name: String, uri: Uri, w: Int, h: Int): PatternCheck.Result {
        val cw = minOf(w, 2048); val ch = minOf(h, 2048)
        val rect = Rect((w - cw) / 2, (h - ch) / 2, (w - cw) / 2 + cw, (h - ch) / 2 + ch)
        val crop = ctx.contentResolver.openInputStream(uri)!!.use {
            @Suppress("DEPRECATION")
            android.graphics.BitmapRegionDecoder.newInstance(it, false)!!.decodeRegion(rect, BitmapFactory.Options())
        }
        val px = IntArray(crop.width * crop.height).also { crop.getPixels(it, 0, crop.width, 0, 0, crop.width, crop.height) }
        val r = PatternCheck.measure(px, crop.width, crop.height)
        val s = minOf(512, crop.width, crop.height)
        Bitmap.createBitmap(crop, (crop.width - s) / 2, (crop.height - s) / 2, s, s).let { c ->
            File(outDir, "crop-$name.png").outputStream().use { c.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (c !== crop) c.recycle()
        }
        crop.recycle()
        Log.i("TonoE2E", "$name: $r")
        if (!r.clean) {
            record("$name-grid", "FAIL", r.toString())
            throw AssertionError("$name: pixel grid in the saved photo: $r")
        }
        return r
    }

    private fun pixels(uri: Uri): Long {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
        return o.outWidth.toLong() * o.outHeight
    }

    /** One standard scenario: set it up, screenshot, shoot, check the photo, record times. */
    private fun scenarioShot(name: String, timeoutMs: Long = 300_000, setup: () -> Unit = {}): Pair<ShotTimes, Uri> {
        setup()
        screenshot(name)
        val s = shoot(name, timeoutMs = timeoutMs).first()
        val info = inspect(name, s.uri!!)
        record(name, "ok", "free after ${s.captured - s.shutter} ms, saved after ${s.saved - s.shutter} ms; $info")
        return s to s.uri!!
    }

    /** Touch and hold the viewfinder at ([fx], [fy]) of its size. */
    private fun longPress(fx: Float = 0.5f, fy: Float = 0.45f) {
        var t = 0L
        fun send(action: Int, at: Long) = onUi { a ->
            val p = a.findViewById<View>(R.id.preview)
            val e = android.view.MotionEvent.obtain(t, at, action, p.width * fx, p.height * fy, 0)
            p.dispatchTouchEvent(e); e.recycle()
        }
        t = SystemClock.uptimeMillis()
        send(android.view.MotionEvent.ACTION_DOWN, t)
        Thread.sleep(1000)
        send(android.view.MotionEvent.ACTION_UP, t + 1000)
    }

    /** Waits for the AE/AF lock to take hold (focus and exposure settle first). */
    private fun waitForLock(timeoutMs: Long = 8000): Boolean {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < until) {
            var locked = false
            onUi { a -> locked = a.meterLockForTests() != null }
            if (locked) return true
            Thread.sleep(150)
        }
        return false
    }

    private fun lockState(): Pair<app.tono.camera.ExposureLock?, Boolean> {
        var lock: app.tono.camera.ExposureLock? = null
        var badge = false
        onUi { a ->
            lock = a.meterLockForTests()
            val b = a.findViewById<TextView>(R.id.lockBadge)
            badge = b.isShown && b.text.toString() == a.getString(R.string.locked)
        }
        return lock to badge
    }

    private fun meanLuma(uri: Uri): Double {
        val bmp = ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8 }) }!!
        val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        bmp.recycle()
        return px.sumOf { c -> 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255) } / px.size
    }

    private fun mode(index: Int) {
        onUi { a -> (a.findViewById<ViewGroup>(R.id.modeCarousel)).getChildAt(index).performClick() }
        waitForPreview("mode $index")
    }

    private fun close() {
        try { scenario.close() } catch (_: Throwable) {}
        CaptureTimings.listener = listener
    }

    // ------------------------------------------------------------------ scenarios

    @Test fun a01_photoDefault() {
        launch()
        scenarioShot("photo-default")
        close()
    }

    @Test fun a02_photo12mpAllLooks() {
        for (look in listOf("natural", "classic", "auto", "vivid", "mono")) {
            launch { it.putInt("resLevel", 0).putString("look", look) }
            scenarioShot("look-$look")
            close()
        }
    }

    @Test fun a03_curveStraightAndDefault() {
        launch { it.putInt("resLevel", 0).putString("toneCurve", "0,0;1,1") }
        scenarioShot("curve-straight")
        // The editor opens, takes touches through its buttons and closes.
        click(R.id.btnMore); click(R.id.btnCurve)
        Thread.sleep(600); screenshot("curve-editor"); layoutAudit("curve-editor")
        onUi { a -> findText(a.window.decorView, "Default")?.performClick() }
        onUi { a -> findText(a.window.decorView, "Done")?.performClick() }
        alive("curve editor")
        close()
    }

    @Test fun a04_rich() {
        launch { it.putInt("resLevel", 0).putBoolean("rich", true) }
        scenarioShot("rich")
        close()
    }

    @Test fun a05_resolution25and50() {
        launch { it.putInt("resLevel", 0) }
        val (_, base) = scenarioShot("res-12mp")
        close()
        launch { it.putInt("resLevel", 1) }
        val (_, mid) = scenarioShot("res-25mp", timeoutMs = 300_000)
        close()
        launch { it.putInt("resLevel", 2) }
        val (_, hi) = scenarioShot("res-50mp", timeoutMs = 400_000)
        close()
        val p0 = pixels(base); val p1 = pixels(mid); val p2 = pixels(hi)
        record("res-ratio", if (p1 > p0 * 1.5 && p2 > p0 * 3) "ok" else "FAIL", "25 MP setting gives %.2fx, 50 MP setting %.2fx the 12 MP pixels".format(p1.toDouble() / p0, p2.toDouble() / p0))
        assertTrue("25 MP setting is not bigger (${p1.toDouble() / p0}x)", p1 > p0 * 1.5)
        assertTrue("50 MP setting is not bigger (${p2.toDouble() / p0}x)", p2 > p0 * 3)
    }

    @Test fun a06_night() {
        launch()
        mode(0)
        screenshot("night")
        layoutAudit("night")
        scenarioShot("night", timeoutMs = 400_000)
        // Night HDR
        click(R.id.btnMore)
        onUi { a -> a.findViewById<View>(R.id.btnHdr).let { if (it.visibility == View.VISIBLE) it.performClick() } }
        scenarioShot("night-hdr", timeoutMs = 400_000)
        close()
    }

    @Test fun a07_lensStylesAndAperture() {
        for ((lens, f) in listOf("lumen28" to "1.4", "lumen28" to "8.0", "nocturne50" to "1.2", "nocturne50" to "4.0")) {
            launch { it.putInt("resLevel", 0).putString("lens", lens).putString("aperture_$lens", f) }
            scenarioShot("lens-$lens-f$f", timeoutMs = 400_000)
            close()
        }
        // No lens style, aperture ring set: plain depth blur.
        launch { it.putInt("resLevel", 0).putString("aperture_plain", "2.0") }
        scenarioShot("lens-plain-f2", timeoutMs = 400_000)
        close()
        // Lens style with 50 MP (super-res, then crop to the lens framing).
        launch { it.putInt("resLevel", 2).putString("lens", "nocturne50").putString("aperture_nocturne50", "2.0") }
        // Emulator: the depth model alone takes about 290 s on its 2 CPU cores, after a 150 s super-res merge.
        scenarioShot("lens-nocturne50-50mp", timeoutMs = 600_000)
        close()
    }

    /**
     * Darath, 2026-12-12: the pixel grid came from 25 MP with a lens style (its crop builds the 2x
     * super-res grid). Every lens style and the plain aperture ring at 25 and 50 MP; each saved photo
     * goes through the full-resolution grid check in [inspect].
     */
    @Test fun a21_gridEveryLensAndResolution() {
        val cases = listOf(
            Triple("lumen28", "1.4", 1), Triple("nocturne50", "1.2", 1), Triple("plain", "2.0", 1),
            Triple("lumen28", "1.4", 2), Triple("plain", "2.0", 2),
        )
        for ((lens, f, res) in cases) {
            launch { e ->
                e.putInt("resLevel", res).putString("aperture_$lens", f)
                if (lens == "plain") e.remove("lens") else e.putString("lens", lens)
            }
            scenarioShot("grid-$lens-f$f-${if (res == 1) "25" else "50"}mp", timeoutMs = 700_000)
            close()
        }
    }

    @Test fun a08_lensBarAndRing() {
        launch { it.putInt("resLevel", 0) }
        // Lens picker (top bar chip) choices: Off, Lumen 28, Nocturne 50; each must rebind without a crash.
        for (i in listOf(1, 2, 0, 2)) {
            click(R.id.btnLensStyle)
            onUi { a -> assertTrue("lens picker opens", a.findViewById<View>(R.id.lensBar).visibility == View.VISIBLE) }
            onUi { a -> (a.findViewById<ViewGroup>(R.id.lensBar)).getChildAt(i)?.performClick() }
            Thread.sleep(1500); alive("lens chip $i")
            onUi { a -> assertTrue("lens picker closes after a choice", a.findViewById<View>(R.id.lensBar).visibility != View.VISIBLE) }
        }
        screenshot("lens-bar-nocturne")
        layoutAudit("photo-lens")
        close()
    }

    @Test fun a09_filmRecipe() {
        launch { it.putInt("resLevel", 0).putString("look", "film") }
        scenarioShot("film-raw")
        close()
        ctx.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE).edit().putBoolean("raw", false).commit()
        launch { it.putInt("resLevel", 0).putString("look", "film") }
        scenarioShot("film-jpeg")
        close()
        ctx.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE).edit().putBoolean("raw", true).commit()
        // Film with 50 MP asked for: must still save (film recipes stay at the standard size).
        launch { it.putInt("resLevel", 2).putString("look", "film") }
        scenarioShot("film-50mp-setting", timeoutMs = 300_000)
        close()
    }

    @Test fun a10_whiteBalance() {
        // CONTROL_AWB_MODE: 1 auto, 2 incandescent, 3 fluorescent, 5 daylight, 6 cloudy, 8 shade.
        for ((wb, label) in listOf(5 to "sun", 2 to "tungsten", 8 to "shade")) {
            launch { it.putInt("resLevel", 0).putInt("wb", wb) }
            scenarioShot("wb-$label")
            close()
        }
        // The picker itself.
        launch()
        click(R.id.btnMore); click(R.id.btnWb)
        Thread.sleep(500); screenshot("wb-picker"); layoutAudit("wb-picker")
        close()
    }

    @Test fun a11_zoom() {
        launch { it.putInt("resLevel", 0) }
        var chips = 0
        onUi { a -> chips = a.findViewById<ViewGroup>(R.id.zoomChips).childCount }
        record("zoom-chips", "info", "$chips zoom chips on this camera")
        for (i in 0 until chips) {
            onUi { a -> a.findViewById<ViewGroup>(R.id.zoomChips).getChildAt(i)?.performClick() }
            Thread.sleep(1500); alive("zoom chip $i")
            scenarioShot("zoom-chip$i")
        }
        // Pinch-free zoom: 2x through CameraX directly is covered by the chip; also check 2x RAW crop sizes.
        close()
    }

    @Test fun a12_flash() {
        MainActivity.fakeFlashUnitForTests = true
        // ImageCapture.FLASH_MODE_ON = 1. The emulator has no real flash: this runs Tono's flash path
        // (no-flash frames + flash frame, fusion, flash tone) with an unlit frame.
        launch { it.putInt("resLevel", 0).putInt("flash", 1) }
        scenarioShot("flash-on", timeoutMs = 400_000)
        close()
        // Flash with RAW off (film recipe on JPEG): single flash frame path.
        ctx.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE).edit().putBoolean("raw", false).commit()
        launch { it.putInt("resLevel", 0).putInt("flash", 1).putString("look", "film") }
        scenarioShot("flash-film-jpeg", timeoutMs = 400_000)
        close()
        ctx.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE).edit().putBoolean("raw", true).commit()
        // The flash button cycles Auto -> On -> Off.
        launch()
        repeat(3) { click(R.id.btnFlash); Thread.sleep(300) }
        alive("flash button")
        MainActivity.fakeFlashUnitForTests = false
        close()
    }

    @Test fun a13_timer() {
        launch { it.putInt("resLevel", 0) }
        click(R.id.btnMore); click(R.id.btnTimer) // 3 s
        click(R.id.btnMore)
        val (s, _) = scenarioShot("timer-3s")
        record("timer-3s-delay", if (s.shutter > 0) "info" else "FAIL", "timer then shot; shutter event after the countdown")
        close()
    }

    @Test fun a14_frontCamera() {
        launch { it.putInt("resLevel", 0) }
        click(R.id.btnSwitch)
        waitForPreview("front camera")
        screenshot("front")
        scenarioShot("front-camera")
        click(R.id.btnSwitch)
        waitForPreview("back camera")
        close()
    }

    @Test fun a15_video() {
        launch()
        mode(2)
        screenshot("video")
        layoutAudit("video")
        val start = System.currentTimeMillis() / 1000
        click(R.id.shutter)
        Thread.sleep(4000)
        screenshot("video-recording")
        click(R.id.shutter)
        Thread.sleep(3000)
        alive("video")
        val found = ctx.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DURATION),
            "${MediaStore.Video.Media.DATE_ADDED} >= ?", arrayOf((start - 2).toString()), null,
        )?.use { c -> if (c.moveToFirst()) c.getLong(1) else null }
        record("video", if (found != null) "ok" else "FAIL", "video saved, duration ${found ?: "none"} ms")
        assertTrue("No video saved", found != null)
        mode(1)
        close()
    }

    @Test fun a16_rapidFire() {
        launch { it.putInt("resLevel", 0) }
        val pressedAt = SystemClock.elapsedRealtime()
        // Six presses 250 ms apart, like trying to catch a moment with people.
        val got = shoot("rapid-fire", count = 6, gapMs = 250, timeoutMs = 400_000, expectSaved = 1)
        val accepted = got.size
        val gaps = got.zipWithNext { a, b -> b.shutter - a.shutter }
        record("rapid-fire", "info", "6 presses 250 ms apart: $accepted shots taken, gaps between accepted shots ${gaps} ms, last saved after ${got.last().saved - pressedAt} ms")
        close()
    }

    @Test fun a17_backgroundSaving() {
        launch { it.putInt("resLevel", 0) }
        val before = shots.keys.toSet()
        click(R.id.shutter)
        // Leave as soon as the frames are in; the merge must still finish and save.
        val until = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < until && shots.filterKeys { it !in before }.values.none { it.captured > 0 && it.shutter > 0 }) Thread.sleep(50)
        scenario.moveToState(Lifecycle.State.CREATED)
        val until2 = SystemClock.elapsedRealtime() + 120_000
        while (SystemClock.elapsedRealtime() < until2 && shots.filterKeys { it !in before }.values.none { it.saved > 0 && it.shutter > 0 }) Thread.sleep(200)
        val s = shots.filterKeys { it !in before }.values.firstOrNull { it.saved > 0 && it.shutter > 0 }
        record("background-save", if (s != null) "ok" else "FAIL", if (s != null) "saved ${s.saved - s.shutter} ms after the press while Tono was in the background" else "not saved within 120 s in the background")
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitForPreview("resume")
        assertTrue("Photo not saved in the background", s != null)
        // Leaving in the middle of a Night capture: no crash, and the next shot works.
        mode(0)
        click(R.id.shutter)
        Thread.sleep(800)
        scenario.moveToState(Lifecycle.State.CREATED)
        Thread.sleep(4000)
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitForPreview("resume after interrupted night")
        Thread.sleep(8000) // let the interrupted shot give up
        alive("interrupted night")
        mode(1)
        scenarioShot("after-interrupt")
        close()
    }

    @Test fun a18_modeSwitchStress() {
        launch()
        for (k in 0 until 12) {
            onUi { a -> (a.findViewById<ViewGroup>(R.id.modeCarousel)).getChildAt(k % 3).performClick() }
            Thread.sleep(350)
        }
        alive("mode switching")
        waitForPreview("after mode switching")
        // Shoot straight after a mode change (no settle time).
        mode(1)
        scenarioShot("after-mode-stress")
        close()
    }

    @Test fun a19_updater() {
        val state = runBlocking { Updater.check(ctx) }
        record("updater", if (state !is Updater.State.Failed) "ok" else "FAIL", "check gave $state")
        assertFalse("Update check failed: $state", state is Updater.State.Failed)
        launch()
        click(R.id.btnSettings)
        Thread.sleep(700)
        screenshot("settings-dialog")
        inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        Thread.sleep(300)
        alive("settings")
        close()
    }

    @Test fun a20_layoutAudit() {
        launch()
        screenshot("photo")
        layoutAudit("photo")
        click(R.id.btnMore)
        Thread.sleep(400)
        screenshot("quick-panel")
        layoutAudit("quick-panel")
        click(R.id.btnMore)
        click(R.id.btnLook)
        Thread.sleep(400)
        screenshot("look-picker")
        layoutAudit("look-picker")
        click(R.id.btnLook)
        // Tap the viewfinder: focus ring and brightness bar.
        onUi { a ->
            val p = a.findViewById<View>(R.id.preview)
            val t = SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, p.width / 2f, p.height / 3f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 50, android.view.MotionEvent.ACTION_UP, p.width / 2f, p.height / 3f, 0)
            p.dispatchTouchEvent(down); p.dispatchTouchEvent(up); down.recycle(); up.recycle()
        }
        Thread.sleep(700)
        screenshot("tap-focus")
        layoutAudit("tap-focus")
        close()
    }

    /**
     * Darath, 2026-12-12: "make the UI and UX impeccable". A tour of every screen state, portrait
     * and landscape, with a screenshot and a layout audit each (no overlaps, no targets under 44 dp,
     * no cut-off labels), plus the dial: aperture on every lens style and the plain ring, brightness
     * after a tap, in Night, Video and on the front camera.
     */
    @Test fun a22_uiTour() {
        val problems = ArrayList<String>()
        fun audit(name: String) { Thread.sleep(500); screenshot("ui-$name"); problems += layoutAudit("ui-$name").map { "$name: $it" } }
        fun tapPreview() = onUi { a ->
            val p = a.findViewById<View>(R.id.preview)
            val t = SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, p.width / 2f, p.height / 3f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 50, android.view.MotionEvent.ACTION_UP, p.width / 2f, p.height / 3f, 0)
            p.dispatchTouchEvent(down); p.dispatchTouchEvent(up); down.recycle(); up.recycle()
        }
        fun wheel(a: MainActivity) = a.findViewById<app.tono.camera.ApertureWheel>(R.id.apertureWheel)

        launch { it.putInt("resLevel", 0).putBoolean("grid", true) }
        audit("photo-grid")
        // Nothing the grid avoids may sit inside the top bar, and the lens chip lives in the top bar.
        onUi { a ->
            val bar = Rect(); a.findViewById<View>(R.id.topBar).getGlobalVisibleRect(bar)
            val chip = Rect(); a.findViewById<View>(R.id.btnLensStyle).getGlobalVisibleRect(chip)
            assertTrue("lens chip sits in the top bar", bar.contains(chip))
            val pv = Rect(); a.findViewById<View>(R.id.preview).getGlobalVisibleRect(pv)
            val dial = Rect(); a.findViewById<View>(R.id.dialRow).getGlobalVisibleRect(dial)
            if (dial.top < pv.bottom - 2) problems += "dial row overlaps the viewfinder by ${pv.bottom - dial.top} px"
        }

        // Lens picker, then each lens style and the dial on each one.
        click(R.id.btnLensStyle); audit("lens-picker")
        // A new lens style starts at the last aperture used, so each one moves to a different stop.
        for ((i, name, f) in listOf(Triple(1, "lumen28", 2.8), Triple(2, "nocturne50", 4.0))) {
            onUi { a -> (a.findViewById<ViewGroup>(R.id.lensBar)).getChildAt(i)?.performClick() }
            Thread.sleep(1500); alive("lens $name")
            onUi { a -> wheel(a).settle(wheel(a).indexOf(f)) }
            Thread.sleep(300)
            assertEquals("dial sets the $name aperture", f, prefs.getString("aperture_$name", null)?.toDouble() ?: 0.0, 0.01)
            audit("lens-$name")
            click(R.id.btnLensStyle)
        }
        onUi { a -> (a.findViewById<ViewGroup>(R.id.lensBar)).getChildAt(0)?.performClick() }
        Thread.sleep(1500)
        // Plain ring (no lens style): f/2, then back to Off.
        onUi { a -> wheel(a).settle(wheel(a).indexOf(2.0)) }
        Thread.sleep(300)
        assertEquals("plain ring", "2.0", prefs.getString("aperture_plain", null))
        audit("plain-ring-f2")
        onUi { a -> wheel(a).settle(wheel(a).indexOf(0.0)) }

        // Tap the viewfinder: the dial switches to brightness; +1 on the dial reaches the camera.
        tapPreview()
        Thread.sleep(600)
        audit("tap-focus-brightness")
        onUi { a -> wheel(a).settle(wheel(a).indexOf(1.0)) }
        Thread.sleep(800)
        var index = 0
        onUi { a -> index = a.cameraForTests()?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0 }
        record("ui-brightness-dial", if (index > 0) "ok" else "WARN", "exposure index after +1 on the dial: $index")
        audit("brightness-plus1")
        click(R.id.btnEvReset)
        Thread.sleep(400)
        // After 4 s untouched it goes back to the aperture.
        Thread.sleep(4500)
        audit("dial-back-to-aperture")
        // The dial button switches by hand.
        click(R.id.btnDialMode); Thread.sleep(400); audit("dial-brightness-by-hand")
        click(R.id.btnDialMode); Thread.sleep(400)

        // Long press: AE/AF lock chip and the gold ring; a tap ends it.
        longPress()
        assertTrue("AE/AF lock after a long press", waitForLock())
        audit("ae-af-lock")
        tapPreview(); Thread.sleep(600)
        var lockedAfterTap = true
        onUi { a -> lockedAfterTap = a.meterLockForTests() != null }
        assertFalse("a tap ends the AE/AF lock", lockedAfterTap)
        Thread.sleep(4500)

        // Metering: Matrix -> Centre-weighted -> Spot -> Matrix, each with its short note.
        click(R.id.btnMore)
        for (name in listOf("centre", "spot")) {
            click(R.id.btnMeter); Thread.sleep(400); audit("metering-$name")
        }
        click(R.id.btnMeter); Thread.sleep(2000)
        click(R.id.btnMore)

        // Drop-downs.
        click(R.id.btnMore); audit("quick-panel")
        click(R.id.btnWb); audit("wb-picker")
        click(R.id.btnWb); click(R.id.btnMore)
        click(R.id.btnLook); audit("look-picker"); click(R.id.btnLook)
        click(R.id.btnMore); click(R.id.btnCurve); audit("curve-editor"); click(R.id.btnCurve)
        click(R.id.btnColour); audit("colour-panel"); click(R.id.btnColour)
        onUi { a -> if (a.findViewById<View>(R.id.quickPanel).visibility == View.VISIBLE) a.findViewById<View>(R.id.btnMore).performClick() }

        // Landscape: icons turn, nothing overlaps.
        onUi { a -> a.simulateRotation(android.view.Surface.ROTATION_90) }
        Thread.sleep(400)
        audit("landscape-photo")
        click(R.id.btnMore); audit("landscape-quick-panel"); click(R.id.btnMore)
        onUi { a -> a.simulateRotation(android.view.Surface.ROTATION_0) }

        // Night, Video and the front camera: brightness on the dial (no aperture there).
        mode(0); audit("night")
        mode(2); audit("video")
        mode(1)
        click(R.id.btnSwitch); waitForPreview("front camera"); audit("front-camera")
        click(R.id.btnSwitch); waitForPreview("back camera")
        alive("ui tour")
        close()
        record("ui-tour", if (problems.isEmpty()) "ok" else "FAIL", if (problems.isEmpty()) "every screen clean" else problems.joinToString("; "))
        assertTrue("UI problems: " + problems.joinToString("; "), problems.isEmpty())
    }

    /**
     * Darath, 2026-12-12: touch and hold locks focus and exposure (AE/AF lock), and Matrix,
     * Centre-weighted and Spot metering. The lock must hold through the shot on every path (12 MP,
     * Rich, 25/50 MP, Night, both lens styles, film RAW and JPEG, zoom, flash), the photo must
     * follow the dial on top of the lock, and a tap, a mode change or a new metering mode ends it.
     */
    @Test fun a23_aeAfLockEveryPath() {
        val problems = ArrayList<String>()
        fun lockedShot(name: String, timeoutMs: Long = 400_000, after: () -> Unit = {}): Uri? {
            longPress()
            if (!waitForLock()) { problems += "$name: no lock after a long press"; record("lock-$name", "FAIL", "no lock"); return null }
            after()
            val before = lockState().first!!
            val (_, uri) = scenarioShot("lock-$name", timeoutMs = timeoutMs)
            Thread.sleep(800)
            val (lock, badge) = lockState()
            val held = lock != null && lock.exposureNs == before.exposureNs && lock.iso == before.iso && lock.focusDioptres == before.focusDioptres
            record("lock-$name-held", if (held && badge) "ok" else "FAIL",
                "before ${before.describe(0.0)}; after ${lock?.describe(0.0) ?: "no lock"}; chip ${if (badge) "shown" else "missing"}")
            if (!held) problems += "$name: the lock did not hold through the shot"
            if (!badge) problems += "$name: no AE/AF LOCK chip after the shot"
            return uri
        }

        // 12 MP, with the dial at 0 and at -1 on top of the same lock: the photo must follow.
        // (-1, not +1: the emulator's scene is bright, and +1 runs into white.)
        launch { it.putInt("resLevel", 0).putString("metering", "matrix") }
        val base = lockedShot("photo-12mp")
        onUi { a -> a.setEvForTests(-1.0) }
        Thread.sleep(1200)
        val (_, minusUri) = scenarioShot("lock-photo-12mp-minus1")
        if (base != null) {
            val a = meanLuma(base); val b = meanLuma(minusUri)
            record("lock-dial", if (b < a * 0.88) "ok" else "FAIL", "mean %.0f at 0, %.0f at -1 on the lock".format(a, b))
            if (b >= a * 0.88) problems += "dial -1 on the lock did not darken the photo (%.0f -> %.0f)".format(a, b)
        }
        onUi { a -> a.setEvForTests(0.0) }
        // A resolution change rebinds the camera but keeps the lock.
        click(R.id.btnMore); click(R.id.btnRes); click(R.id.btnMore)
        waitForPreview("25 MP rebind")
        val (kept, _) = lockState()
        record("lock-kept-on-rebind", if (kept != null) "ok" else "FAIL", "after switching to 25 MP: ${kept?.describe(0.0) ?: "no lock"}")
        if (kept == null) problems += "switching resolution dropped the lock"
        // A mode change ends it.
        mode(2)
        val (afterMode, _) = lockState()
        if (afterMode != null) problems += "a mode change kept the lock"
        close()

        launch { it.putInt("resLevel", 0).putBoolean("rich", true) }; lockedShot("rich"); close()
        prefs.edit().putBoolean("rich", false).commit()
        launch { it.putInt("resLevel", 1) }; lockedShot("25mp"); close()
        launch { it.putInt("resLevel", 2) }; lockedShot("50mp"); close()
        launch { it.putInt("resLevel", 0) }; mode(0)
        lockedShot("night")?.let { uri ->
            // Night follows the lock but must not wash out (the viewfinder lifts a dark scene to mid-grey).
            val m = meanLuma(uri)
            record("lock-night-brightness", if (m < 215) "ok" else "FAIL", "mean %.0f".format(m))
            if (m >= 215) problems += "locked Night washed out (mean %.0f)".format(m)
        }
        close()
        for (lens in listOf("lumen28", "nocturne50")) {
            launch { it.putInt("resLevel", 0).putString("lens", lens).putString("aperture_$lens", "2.0") }
            lockedShot("lens-$lens"); close()
        }
        // The lens style is a saved setting: take it off for the shots after this.
        prefs.edit().remove("lens").commit()
        launch { it.putInt("resLevel", 0).putString("look", "film") }; lockedShot("film-raw"); close()
        ctx.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE).edit().putBoolean("raw", false).commit()
        launch { it.putInt("resLevel", 0).putString("look", "film") }; lockedShot("film-jpeg"); close()
        ctx.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE).edit().putBoolean("raw", true).commit()
        // The look is a saved setting too: back to the default for the zoom, flash and metering shots.
        prefs.edit().remove("look").commit()
        // Zoom: the longest chip on the main camera, then lock.
        launch { it.putInt("resLevel", 0) }
        var chips = 0
        onUi { a -> chips = a.findViewById<ViewGroup>(R.id.zoomChips).childCount }
        if (chips > 1) {
            onUi { a -> a.findViewById<ViewGroup>(R.id.zoomChips).getChildAt(chips - 1)?.performClick() }
            Thread.sleep(1500)
        }
        lockedShot("zoom"); close()
        // Flash: the flash frame meters with the pre-flash, the room frames keep the lock.
        MainActivity.fakeFlashUnitForTests = true
        launch { it.putInt("resLevel", 0).putInt("flash", 1) }; lockedShot("flash"); close()
        MainActivity.fakeFlashUnitForTests = false

        // Metering modes without a lock: each saves a photo, and the button cycles and is kept.
        for (m in listOf("centre", "spot")) {
            launch { it.putInt("resLevel", 0).putString("metering", m) }
            var now = ""
            onUi { a -> now = a.meteringForTests().id }
            if (now != m) problems += "metering $m not restored from settings (got $now)"
            scenarioShot("metering-$m")
            close()
        }
        launch { it.putInt("resLevel", 0).putString("metering", "matrix") }
        longPress(); waitForLock()
        click(R.id.btnMore); click(R.id.btnMeter); click(R.id.btnMore)
        val (afterMeter, _) = lockState()
        if (afterMeter != null) problems += "a new metering mode kept the lock"
        if (prefs.getString("metering", null) != "centre") problems += "the metering button did not save Centre-weighted"
        prefs.edit().putString("metering", "matrix").commit()
        close()

        record("ae-af-lock", if (problems.isEmpty()) "ok" else "FAIL", if (problems.isEmpty()) "lock held on every path" else problems.joinToString("; "))
        assertTrue("AE/AF lock problems: " + problems.joinToString("; "), problems.isEmpty())
    }

    // ------------------------------------------------------------------ layout audit

    private fun findText(v: View, text: String): View? {
        if (v is TextView && v.text?.toString() == text && v.isShown) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), text)?.let { return it }
        return null
    }

    /** Touch targets under 44 dp and controls that overlap each other, on screen right now. */
    private fun layoutAudit(where: String): List<String> {
        val notes = ArrayList<String>()
        onUi { a ->
            val d = a.resources.displayMetrics.density
            val screen = Rect(0, 0, a.window.decorView.width, a.window.decorView.height)
            val targets = ArrayList<Pair<View, Rect>>()
            fun walk(v: View) {
                if (!v.isShown) return
                // Visible rect on screen, with rotations and translations applied (a rotated chevron reports a wrong location otherwise).
                val rect = Rect()
                if (!v.getGlobalVisibleRect(rect)) { if (v.hasOnClickListeners()) notes += "off screen: ${label(a, v)}"; if (v !is ViewGroup) return }
                if (v.hasOnClickListeners() && rect.width() > 0 && rect.height() > 0 && v.alpha > 0.05f) targets += v to rect
                if (v.hasOnClickListeners() && rect.bottom > screen.bottom + 2) notes += "below the screen edge: ${label(a, v)}"
                // Text cut short (ellipsized) or clipped by its own box.
                if (v is TextView && v.layout != null && v.text.isNotEmpty()) {
                    val lay = v.layout
                    if ((0 until lay.lineCount).any { lay.getEllipsisCount(it) > 0 }) notes += "text cut short: ${label(a, v)}"
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(a.window.decorView)
            for ((v, r) in targets) {
                val wdp = r.width() / d; val hdp = r.height() / d
                if (wdp < 44 || hdp < 44) notes += "small target %s: %.0fx%.0f dp".format(label(a, v), wdp, hdp)
            }
            for (i in targets.indices) for (j in i + 1 until targets.size) {
                val (v1, r1) = targets[i]; val (v2, r2) = targets[j]
                if (isAncestor(v1, v2) || isAncestor(v2, v1)) continue
                if (v1.id == R.id.preview || v2.id == R.id.preview) continue
                val x = Rect(r1)
                if (x.intersect(r2) && x.width() > 2 && x.height() > 2) notes += "overlap: ${label(a, v1)} and ${label(a, v2)} (%dx%d px)".format(x.width(), x.height())
            }
        }
        val bad = notes.filter { it.startsWith("overlap") || it.startsWith("off") || it.startsWith("small") || it.startsWith("text cut") }
        record("layout-$where", if (bad.isNotEmpty()) "WARN" else "ok",
            if (notes.isEmpty()) "no small targets, overlaps or cut text" else notes.joinToString("; "))
        return bad
    }

    private fun isAncestor(a: View, b: View): Boolean {
        var p = b.parent
        while (p != null) { if (p === a) return true; p = p.parent }
        return false
    }

    private fun label(a: MainActivity, v: View): String {
        val id = if (v.id != View.NO_ID) try { a.resources.getResourceEntryName(v.id) } catch (_: Throwable) { null } else null
        val text = (v as? TextView)?.text?.toString()?.take(14)
        return listOfNotNull(id, text?.let { "\"$it\"" }, v.contentDescription?.toString()?.take(14)?.let { "[$it]" })
            .joinToString(" ").ifEmpty { v.javaClass.simpleName }
    }

    companion object {
        private const val TAG = "TonoE2E"
        private val results = ArrayList<String>()

        private val outDir: File get() =
            File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "e2e")

        @Synchronized fun record(name: String, status: String, detail: String) {
            val line = "| $name | $status | ${detail.replace("|", "/")} |"
            Log.i(TAG, line)
            results += line
            write()
        }

        @Synchronized private fun write() {
            try {
                outDir.mkdirs()
                File(outDir, "report.md").writeText(
                    "# Tono end-to-end (emulator)\n\n| Scenario | Result | Details |\n|---|---|---|\n" + results.joinToString("\n") + "\n"
                )
            } catch (t: Throwable) { Log.w(TAG, "report", t) }
        }

        @AfterClass @JvmStatic fun done() { write() }
    }
}
