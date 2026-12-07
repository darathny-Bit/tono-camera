package qa.perf

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Debug
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.tono.camera.MainActivity
import app.tono.camera.R
import app.tono.camera.Tuning
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Standard Photo shots are a short RAW burst merged in the background (12 MP, no lens style,
 * no Film look, flash not forced). These tests measure how that feels when shooting quickly
 * and whether it actually looks better than one plain JPEG.
 *
 * Phone: lean it on something steady, pointed at an ordinary indoor scene with some texture.
 * On an emulator without RAW the speed test still runs (on the plain JPEG path) and the
 * quality test is skipped.
 */
@RunWith(AndroidJUnit4::class)
class PhotoBurstTest {

    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context get() = instr.targetContext
    private val rec = TimingRecorder()
    private lateinit var scenario: ActivityScenario<MainActivity>
    private val savedNight = Tuning.night
    private val onEmulator = android.os.Build.HARDWARE.let { it.contains("ranchu") || it.contains("goldfish") }

    @Before fun open() {
        // Fresh settings, 12 MP: the setting the RAW burst applies to.
        ctx.getSharedPreferences("tono", Context.MODE_PRIVATE).edit().clear().putInt("resLevel", 0).commit()
        rec.install()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        assertTrue("Viewfinder never showed a frame", rec.waitFor(8000) { rec.frames.size >= 5 })
        Thread.sleep(1500) // exposure and focus settle
    }

    @After fun close() {
        rec.waitFor(30000) { rec.saved.size >= rec.shutter.size }
        Tuning.night = savedNight
        scenario.close()
        rec.uninstall()
        rec.savedUris.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
    }

    private fun tapShutter() = scenario.onActivity { it.findViewById<View>(R.id.shutter).performClick() }

    private fun <T> field(name: String): T {
        var out: Any? = null
        scenario.onActivity { a ->
            val f = MainActivity::class.java.getDeclaredField(name); f.isAccessible = true; out = f.get(a)
        }
        @Suppress("UNCHECKED_CAST") return out as T
    }

    private fun setField(name: String, value: Any) = scenario.onActivity { a ->
        val f = MainActivity::class.java.getDeclaredField(name); f.isAccessible = true; f.set(a, value)
    }

    private fun rawBurstOn(): Boolean = runCatching { field<Boolean>("rawStackBound") }.getOrDefault(false)

    /** Takes one photo, waits for it to be saved, returns its uri. */
    private fun shootOne(timeoutMs: Long = 20000): Uri {
        val before = rec.savedUris.size
        tapShutter()
        assertTrue("Photo never saved", rec.waitFor(timeoutMs) { rec.savedUris.size > before })
        return rec.savedUris[before]
    }

    @Test fun fiveQuickShots() {
        val r = QaReport("photo-burst-speed")
        val raw = rawBurstOn()
        r.info(if (raw) "Photo path: RAW burst of ${Tuning.night.photoFrames} frames, merged in the background"
               else "Photo path: single JPEG (this camera offers no RAW, so the burst is off)")

        // Memory sampler: whole-app PSS (Java + native + graphics), every 100 ms.
        val base = Debug.getPss() / 1024.0
        var peak = base
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (sampling.get()) { peak = maxOf(peak, Debug.getPss() / 1024.0); Thread.sleep(100) }
        }.apply { start() }

        // Shoot 5 as fast as the shutter allows: tap again the moment the last burst is captured.
        val start = android.os.SystemClock.elapsedRealtime()
        // The app holds at most 4 multi-frame shots in its queue (memory), then asks for a moment:
        // wait for room like a user would, and report how long the shutter was held back.
        var heldMs = 0L
        repeat(5) { i ->
            val t0 = android.os.SystemClock.elapsedRealtime()
            rec.waitFor(if (onEmulator) 120000 else 20000) { runCatching { field<Int>("processingCount") < 4 }.getOrDefault(true) }
            heldMs += android.os.SystemClock.elapsedRealtime() - t0
            val before = rec.captured.size
            tapShutter()
            assertTrue("Shot ${i + 1}: the burst was never captured", rec.waitFor(15000) { rec.captured.size > before })
            Thread.sleep(30) // let busy=false land on the UI thread
        }
        val allSaved = rec.waitFor(if (onEmulator) 240000 else 30000) { rec.saved.size >= 5 }
        val total = android.os.SystemClock.elapsedRealtime() - start
        sampling.set(false); sampler.join()

        val ids = rec.shutter.keys.sorted()
        val ready = ids.mapNotNull { id -> rec.captured[id]?.let { (it - rec.shutter[id]!!).toDouble() } }
        val toSaved = ids.mapNotNull { id -> rec.saved[id]?.let { (it - rec.shutter[id]!!).toDouble() } }
        r.info("press to ready per shot (ms): ${ready.joinToString { "%.0f".format(it) }}")
        r.info("press to saved per shot (ms): ${toSaved.joinToString { "%.0f".format(it) }}")
        r.info("status: ${runCatching { field<String>("stackStatus") }.getOrDefault("?")}")
        // What the app logged, with times, so slow steps can be found
        runCatching {
            val pfd = instr.uiAutomation.executeShellCommand("logcat -d -v time -t 400 -s TonoRawMerge:I TonoNight:I TonoTiming:I TonoMain:I Tono:I")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readLines()
                .filter { it.isNotBlank() && !it.startsWith("-") }.takeLast(60).forEach { r.info("log: $it") }
        }
        r.info("idle %.0f MB, peak %.0f MB, all 5 done in %.1f s, shutter held back %.1f s by the full queue".format(base, peak, total / 1000.0, heldMs / 1000.0))
        if (onEmulator) {
            // The emulator's camera and CPU are far slower than a Pixel; its times are for spotting regressions only.
            r.info("emulator: ${rec.saved.size} of 5 saved, worst ready %.0f ms".format(ready.max()))
            return
        }
        val emu = 1.0
        var ok = r.check("all 5 photos saved", allSaved, "${rec.saved.size} of 5 after $total ms")
        ok = r.metric("press to ready, worst", ready.max(), "ms", Budgets.BURST_PRESS_TO_READY * emu) && ok
        ok = r.metric("press to saved, first shot", toSaved.firstOrNull() ?: 1e9, "ms", Budgets.BURST_FIRST_SAVED * emu) && ok
        ok = r.metric("press to saved, fifth shot", toSaved.getOrNull(4) ?: 1e9, "ms", Budgets.BURST_FIFTH_SAVED * emu) && ok
        ok = r.metric("peak memory above idle", peak - base, "MB", Budgets.BURST_PEAK_MEMORY_MB) && ok
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    @Test fun mergedPhotoBeatsOneJpeg() {
        assumeTrue("Quality comparison needs a real scene: phone only", !onEmulator)
        assumeTrue("This camera offers no RAW, so standard photos are single JPEGs", rawBurstOn())
        val r = QaReport("photo-burst-quality")
        // A: what ships (RAW burst). B: same pipeline with one RAW frame. C: one plain JPEG.
        val merged = shootOne()
        Thread.sleep(800)
        Tuning.night = savedNight.copy(photoFrames = 1)
        val oneRaw = shootOne()
        Tuning.night = savedNight
        Thread.sleep(800)
        setField("rawStackBound", false)
        val jpeg = try { shootOne() } finally { setField("rawStackBound", true) }
        r.info("status after merged shot: ${runCatching { field<String>("stackStatus") }.getOrDefault("?")}")

        val a = Stats.of(load(merged)); val b = Stats.of(load(oneRaw)); val c = Stats.of(load(jpeg))
        for ((n, s) in listOf("RAW burst" to a, "one RAW frame" to b, "one JPEG" to c))
            r.info("$n: noise %.2f, detail %.1f, micro-contrast %.2f".format(s.noise, s.detail, s.micro))
        var ok = r.metric("noise vs one JPEG", a.noise / c.noise, "x", 0.85)
        ok = r.metric("detail vs one JPEG", a.detail / c.detail, "x", 0.95, higherIsBetter = true) && ok
        ok = r.metric("micro-contrast vs one JPEG", a.micro / c.micro, "x", 0.95, higherIsBetter = true) && ok
        ok = r.metric("noise vs one RAW frame (the merge itself)", a.noise / b.noise, "x", 0.85) && ok
        assertTrue(r.failures.joinToString("\n"), ok)
    }

    private fun load(uri: Uri): Bitmap = ctx.contentResolver.openInputStream(uri)!!.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })!!
    }

    /** Scene-independent measures on the centre of a photo (same scene, phone still). */
    data class Stats(val noise: Double, val detail: Double, val micro: Double) {
        companion object {
            fun of(bmp: Bitmap): Stats {
                // Centre crop, 1600x1200 of the full-size photo
                val cw = minOf(1600, bmp.width); val ch = minOf(1200, bmp.height)
                val crop = Rect((bmp.width - cw) / 2, (bmp.height - ch) / 2, (bmp.width + cw) / 2, (bmp.height + ch) / 2)
                val px = IntArray(cw * ch); bmp.getPixels(px, 0, cw, crop.left, crop.top, cw, ch)
                val y = DoubleArray(px.size) { val c = px[it]; 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF) }
                fun at(x: Int, yy: Int) = y[yy * cw + x]
                val grad = ArrayList<Double>(); val lap = ArrayList<Pair<Double, Double>>()
                for (yy in 1 until ch - 1) for (x in 1 until cw - 1) {
                    val gx = at(x + 1, yy) - at(x - 1, yy); val gy = at(x, yy + 1) - at(x, yy - 1)
                    val g = sqrt(gx * gx + gy * gy)
                    // Immerkaer noise operator: cancels smooth gradients, keeps pixel noise
                    val l = at(x - 1, yy - 1) - 2 * at(x, yy - 1) + at(x + 1, yy - 1) -
                        2 * at(x - 1, yy) + 4 * at(x, yy) - 2 * at(x + 1, yy) +
                        at(x - 1, yy + 1) - 2 * at(x, yy + 1) + at(x + 1, yy + 1)
                    grad += g; lap += g to abs(l)
                }
                val gs = grad.sorted()
                val flatLimit = gs[(gs.size * 0.3).toInt()]
                // Noise from the flattest 30% of the picture (sqrt(pi/2)/6 scales mean |L| to sigma)
                val noise = lap.filter { it.first <= flatLimit }.map { it.second }.average() * sqrt(Math.PI / 2) / 6
                // Detail: strength of the strongest 5% of edges
                val detail = gs[(gs.size * 0.95).toInt()]
                // Micro-contrast: mid-tone luma against a radius-8 box blur
                val r = 8; val integral = DoubleArray((cw + 1) * (ch + 1))
                for (yy in 0 until ch) { var row = 0.0; for (x in 0 until cw) { row += at(x, yy); integral[(yy + 1) * (cw + 1) + x + 1] = integral[yy * (cw + 1) + x + 1] + row } }
                var sum = 0.0; var n = 0
                for (yy in r until ch - r step 2) for (x in r until cw - r step 2) {
                    val v = at(x, yy); if (v < 50 || v > 200) continue
                    val x0 = x - r; val y0 = yy - r; val x1 = x + r + 1; val y1 = yy + r + 1
                    val box = (integral[y1 * (cw + 1) + x1] - integral[y0 * (cw + 1) + x1] - integral[y1 * (cw + 1) + x0] + integral[y0 * (cw + 1) + x0]) / ((2 * r + 1) * (2 * r + 1))
                    sum += abs(v - box); n++
                }
                return Stats(noise, detail, if (n > 0) sum / n else 0.0)
            }
        }
    }
}
