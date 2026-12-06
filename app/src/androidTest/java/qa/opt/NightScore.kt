package qa.opt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.tono.camera.NightMerge
import qa.iq.ImageMetrics
import qa.iq.TestScene
import kotlin.random.Random

/**
 * Scores one Night merge on fixed synthetic bursts (a still scene and one with a moving subject).
 * Higher score is better. The bursts are built once so every parameter set sees the same frames.
 */
class NightScore(w: Int = 800, h: Int = 600, frames: Int = 12) {
    private val scene = TestScene(w, h)
    private val W = w.toDouble(); private val H = h.toDouble()
    private val exposure = 0.18f
    private val still: List<ByteArray>
    private val moving: List<ByteArray>
    private val single: Bitmap
    private val objSize = (w * 0.06).toInt()
    private val objY = (h * 0.80).toInt()

    init {
        val rnd = Random(42)
        still = TestScene.handShake(frames, rnd).map { (sx, sy) -> scene.frame(sx, sy, exposure, 0.06f, 0.012f, rnd) }
        moving = (0 until frames).map { i ->
            val x0 = (w * 0.30).toInt() + i * objSize / 2
            scene.frame(rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f, exposure, 0.06f, 0.012f, rnd,
                moving = TestScene.Box(x0, objY, x0 + objSize, objY + objSize))
        }
        single = BitmapFactory.decodeByteArray(still[0], 0, still[0].size)
    }

    data class Result(val score: Double, val metrics: Map<String, Double>, val ms: Double)

    private fun snr(b: Bitmap, sx: Double, sy: Double) = scene.greyBoxes.drop(1).map { bx ->
        ImageMetrics.meanRgb(b, bx, sx, sy).average() / ImageMetrics.noise(b, bx, sx, sy).coerceAtLeast(0.05)
    }.average()

    private fun hueError(b: Bitmap, sx: Double, sy: Double) = scene.colourBoxes.indices.map { k ->
        val m = ImageMetrics.meanRgb(b, scene.colourBoxes[k], sx, sy); val c = scene.colours[k]
        val e = { v: Float -> TestScene.encode(v * exposure) }
        val gr = e(c[0]) / e(c[1]); val gb = e(c[2]) / e(c[1])
        (kotlin.math.abs(m[0] / m[1].coerceAtLeast(1.0) - gr) / gr + kotlin.math.abs(m[2] / m[1].coerceAtLeast(1.0) - gb) / gb) / 2
    }.average()

    suspend fun measure(): Result {
        val t0 = System.nanoTime()
        val out = NightMerge.merge(still)
        val ms = (System.nanoTime() - t0) / 1e6
        val sx = out.width / W; val sy = out.height / H
        val snrGain = snr(out, sx, sy) / snr(single, 1.0, 1.0)
        val edge = (ImageMetrics.edgeRise(out, scene.edgeBox, sx, sy) / sx) / ImageMetrics.edgeRise(single, scene.edgeBox, 1.0, 1.0)
        val detail = ImageMetrics.starDetail(out, scene, 0.35, sx, sy) / ImageMetrics.starDetail(single, scene, 0.35, 1.0, 1.0)
        val hue = hueError(out, sx, sy)
        out.recycle()

        val mov = NightMerge.merge(moving)
        val msx = mov.width / W; val msy = mov.height / H
        val x0 = (W * 0.30).toInt(); val x1 = x0 + objSize * 8
        var solid = 0; var faint = 0
        for (y in (objY * msy).toInt() until ((objY + objSize) * msy).toInt()) for (x in (x0 * msx).toInt() until (x1 * msx).toInt().coerceAtMost(mov.width)) {
            val c = mov.getPixel(x, y); val yel = (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF)) / 2 - (c and 0xFF)
            if (yel > 60) solid++ else if (yel > 15) faint++
        }
        mov.recycle()
        val area = objSize * objSize * msx * msy
        val ghost = faint / area + kotlin.math.max(0.0, solid / area - 1.0)

        // Each term is about 1 for a good result. Noise and detail pull against each other, which is the trade-off to tune.
        val score = 1.0 * kotlin.math.ln(snrGain) / kotlin.math.ln(3.0) +
            1.0 * detail.coerceAtMost(1.1) -
            1.5 * (edge - 1.0).coerceAtLeast(0.0) -
            1.0 * ghost -
            3.0 * hue
        return Result(score, linkedMapOf("snrGain" to snrGain, "edgeWidth" to edge, "detail" to detail, "ghost" to ghost, "hueError" to hue), ms)
    }
}
