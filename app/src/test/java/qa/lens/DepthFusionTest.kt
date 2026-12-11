package qa.lens

import app.tono.camera.DepthFusion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Sharper depth outlines from close-ups (Darath, 2026-12-11: phone portrait blur looks cut out).
 * The "model" here is a stand-in that knows the true depth of what it is shown but, like the real
 * one, only resolves it to a few of its 518 input pixels: the close-ups must bring back a thin
 * subject the whole-frame view smears, without moving the broad near/far layout.
 */
class DepthFusionTest {
    private val w = 2048; private val h = 1536

    /** A thin near pole (60 px wide) in front of a far wall, a floor getting nearer toward the bottom. */
    private fun trueDepth(x: Float, y: Float): Float = when {
        abs(x - 0.55f * w) < 30f && y > 0.2f * h -> 1.0f
        y > 0.6f * h -> 0.2f + 0.5f * (y - 0.6f * h) / (0.4f * h)
        else -> 0.15f
    }

    /** Colour encodes depth, so the stand-in model can read it back from any crop it is given. */
    private val photo = IntArray(w * h) { i ->
        val v = (trueDepth((i % w).toFloat(), (i / w).toFloat()) * 255).toInt()
        (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }

    /** Reads depth from the picture, then blurs it by 6 of its own pixels, as a small model would. */
    private val model: (IntArray) -> FloatArray = { argb ->
        val s = DepthFusion.SIZE
        val d = FloatArray(s * s) { ((argb[it] shr 16) and 0xFF) / 255f }
        // Scale and offset differ per call, as the real model's relative depth does.
        // (Here it depends on what the crop shows, so the same picture always gets the same answer.)
        val k = 2f + d.average().toFloat()
        val b = DepthFusion.gaussian(d, s, s, 6)
        FloatArray(s * s) { k * b[it] + 0.3f }
    }

    private fun poleContrast(m: app.tono.camera.LensRenderer.DepthMap): Float {
        val y = (0.45f * m.height).toInt()
        val c = m.data[y * m.width + (0.55f * m.width).toInt()]
        val bg = m.data[y * m.width + (0.35f * m.width).toInt()]
        // Normalise by the far-wall to floor range so the model's scale doesn't matter.
        val floor = m.data[(m.height - 3) * m.width + (0.2f * m.width).toInt()]
        return (c - bg) / (floor - bg)
    }

    @Test fun closeUpsBringBackAThinSubject() {
        val whole = DepthFusion.estimate(photo, w, h, grid = 0, model = model)
        val fused = DepthFusion.estimate(photo, w, h, grid = 2, model = model)
        val a = poleContrast(whole); val b = poleContrast(fused)
        println("thin pole depth contrast: whole frame ${"%.2f".format(a)}, with close-ups ${"%.2f".format(b)} (true 1.69)")
        assertTrue("close-ups sharpen the pole", b > a * 1.1f)
    }

    @Test fun keepsThePhotosShapeAndBroadLayout() {
        val whole = DepthFusion.estimate(photo, w, h, grid = 0, model = model)
        val fused = DepthFusion.estimate(photo, w, h, grid = 2, model = model)
        assertEquals(1024, fused.width); assertEquals(768, fused.height)
        // Away from the pole, the broad layout (coarser than 4% of the frame) is the whole frame's, within 3% of the range.
        val r = 41
        val lw = DepthFusion.gaussian(whole.data, whole.width, whole.height, r)
        val lf = DepthFusion.gaussian(fused.data, fused.width, fused.height, r)
        val range = whole.data.maxOrNull()!! - whole.data.minOrNull()!!
        var worst = 0f
        val poleX = (0.55f * whole.width).toInt()
        for (i in lw.indices) if (abs(i % whole.width - poleX) > 3 * r) worst = maxOf(worst, abs(lf[i] - lw[i]))
        println("largest broad-layout change: ${"%.1f".format(100 * worst / range)}% of the depth range")
        assertTrue(worst < 0.03f * range)
        assertTrue("depth never negative", fused.data.all { it >= 0f })
    }

    @Test fun fiveModelRunsWithCloseUpsOneWithout() {
        var n = 0
        DepthFusion.estimate(photo, w, h, grid = 2) { n++; model(it) }
        assertEquals(5, n)
        n = 0
        DepthFusion.estimate(photo, w, h, grid = 0) { n++; model(it) }
        assertEquals(1, n)
    }

    /**
     * Every lens path (both lens styles, the plain aperture ring, any zoom, 12/25/50 MP, upright or
     * sideways) goes through DepthEstimator.estimate, which hands DepthFusion an upright copy of
     * whatever shape the shot has. Each shape must come back the right way round and drive the blur.
     */
    @Test fun everyPhotoShapeAndTurnWorks() {
        val shapes = listOf(2048 to 1536, 1536 to 2048, 2048 to 1152, 1152 to 2048, 2048 to 2048, 600 to 450)
        for ((sw, sh) in shapes) {
            val px = IntArray(sw * sh) { i ->
                // Near disc in the middle of a far wall.
                val x = i % sw - sw / 2f; val y = i / sw - sh / 2f
                val v = if (x * x + y * y < (0.15f * minOf(sw, sh)).let { it * it }) 220 else 40
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            val m = DepthFusion.estimate(px, sw, sh, grid = 2, model = model)
            val expectW = if (sw >= sh) minOf(sw, 1024) else (sw * minOf(1.0, 1024.0 / sh)).let { Math.round(it).toInt() }
            assertEquals("width for ${sw}x$sh", expectW, m.width)
            assertEquals("shape kept for ${sw}x$sh", sw.toDouble() / sh, m.width.toDouble() / m.height, 0.01)
            val centre = m.data[m.height / 2 * m.width + m.width / 2]
            val corner = m.data[3 * m.width + 3]
            assertTrue("subject nearer than the wall for ${sw}x$sh", centre > corner)
            // Sideways shots: the lens step turns the depth map back to the stored orientation.
            for (turn in listOf(90, 180, 270)) {
                val t = app.tono.camera.LensRenderer.toStored(m, turn)
                if (turn == 180) { assertEquals(m.width, t.width); assertEquals(m.height, t.height) }
                else { assertEquals(m.height, t.width); assertEquals(m.width, t.height) }
            }
            // The fused map drives the real lens step on a full-size photo of the same shape.
            val fw = sw * 2; val fh = sh * 2
            val photo = IntArray(fw * fh) { px[(it / fw / 2) * sw + (it % fw) / 2] }
            for (style in listOf(app.tono.camera.LensStyle.NOCTURNE_50, app.tono.camera.LensStyle.LUMEN_28, app.tono.camera.LensStyle.plain(24.0))) {
                val shot = app.tono.camera.LensShot(style, style.maxAperture, 0.5f, 0.5f, 1.0f)
                val field = app.tono.camera.LensRenderer.render(photo.copyOf(), fw, fh, m, shot)
                assertTrue("${style.label} blurs with the fused map at ${sw}x$sh", field.hasBlur)
            }
        }
    }
}
