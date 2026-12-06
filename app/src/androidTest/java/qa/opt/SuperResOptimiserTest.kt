package qa.opt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tono.camera.SuperRes
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import qa.QaReport
import qa.iq.ImageMetrics
import qa.iq.TestScene
import kotlin.random.Random

/** Sweeps SuperRes sharpening for the most real detail without extra noise or halos. Run like NightOptimiserTest. */
@RunWith(AndroidJUnit4::class)
class SuperResOptimiserTest {
    @Test fun optimiseSuperResSharpening() = runBlocking<Unit> {
        val report = QaReport("superres-optimiser")
        val w = 800; val h = 600
        val scene = TestScene(w, h); val rnd = Random(3)
        val burst = TestScene.handShake(Tuning.superRes.frames, rnd, 2.5f).map { (sx, sy) -> scene.frame(sx, sy, 1f, 0.01f, 0.004f, rnd) }
        val single = BitmapFactory.decodeByteArray(burst[0], 0, burst[0].size)
        val original = Tuning.superRes
        try {
            val results = listOf(0f, 0.3f, 0.6f, 0.9f, 1.2f).map { amt ->
                Tuning.superRes = original.copy(sharpenAmount = amt)
                val out = SuperRes.merge(burst, original.scale.toFloat())
                val s = out.width.toDouble() / w
                val up = Bitmap.createScaledBitmap(single, out.width, out.height, true)
                val detail = ImageMetrics.starDetail(out, scene, 0.22, s, s) / ImageMetrics.starDetail(up, scene, 0.22, s, s)
                val noise = ImageMetrics.noise(out, scene.greyBoxes[2], s, s) / ImageMetrics.noise(up, scene.greyBoxes[2], s, s).coerceAtLeast(0.05)
                val score = detail - 0.6 * (noise - 1).coerceAtLeast(0.0)
                report.info("sharpen %.1f: detail x%.2f, noise x%.2f, score %.3f".format(amt, detail, noise, score))
                out.recycle(); up.recycle()
                amt to score
            }
            val best = results.maxBy { it.second }
            report.info("best sharpenAmount = %.1f (shipped %.1f)".format(best.first, original.sharpenAmount))
            report.check("Optimiser finished", true)
        } finally { Tuning.superRes = original }
    }
}
