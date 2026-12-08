package qa.flashfusion

import app.tono.camera.FlashFusion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sin

/**
 * Flash / no-flash fusion (Darath 2026-12-08: flash shots grainy and flat next to the Pixel's).
 * A textured scene lit warmly by the room (noisy, dark) and flatly by a cool flash (clean, shifted
 * by hand shake): the fusion must keep the room's light and colour, take the flash's clean detail,
 * and find the shift.
 */
class FlashFusionTest {
    private val w = 480; private val h = 360
    private val shift = 16

    private fun albedo(x: Int, y: Int): Float =
        0.55f + 0.3f * sin(x * 0.21f).toFloat() * sin(y * 0.17f).toFloat() + if ((x / 40 + y / 40) % 2 == 0) 0.1f else -0.1f

    /** Room light: warm, brighter on the left. */
    private fun room(x: Int) = 0.35f + 0.5f * x / w

    private fun pack(r: Float, g: Float, b: Float) =
        (0xFF shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)

    private fun scenes(): Triple<IntArray, IntArray, IntArray> {
        val rnd = Random(7)
        val ambient = IntArray(w * h); val flash = IntArray(w * h); val truth = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            // Truth: the scene under room light (warm).
            val t = albedo(x, y) * room(x) * 200f
            truth[y * w + x] = pack(t * 1.15f, t, t * 0.8f)
            // Ambient frame: the same, very noisy. Taken a hand-shake earlier: the scene sits
            // [shift] pixels to the right in it.
            val ax = (x - shift).coerceIn(0, w - 1)
            val ta = albedo(ax, y) * room(ax) * 200f
            val n = { rnd.nextGaussian().toFloat() * 22f }
            ambient[y * w + x] = pack(ta * 1.15f + n(), ta + n(), ta * 0.8f + n())
            // Flash frame: flat cool light, clean.
            val tf = albedo(x, y) * 180f
            val m = { rnd.nextGaussian().toFloat() * 2f }
            flash[y * w + x] = pack(tf * 0.95f + m(), tf + m(), tf * 1.08f + m())
        }
        return Triple(ambient, flash, truth)
    }

    private fun err(a: IntArray, b: IntArray): Double {
        var e = 0.0; var n = 0
        for (y in 30 until h - 30) for (x in 40 until w - 40) {
            val p = a[y * w + x]; val q = b[y * w + x]
            e += abs(((p shr 16) and 255) - ((q shr 16) and 255)) + abs(((p shr 8) and 255) - ((q shr 8) and 255)) + abs((p and 255) - (q and 255))
            n++
        }
        return e / n / 3
    }

    @Test fun keepsRoomLightTakesFlashDetail() {
        val (ambient, flash, truth) = scenes()
        val r = FlashFusion.fuse(ambient, flash, w, h)
        assertEquals("shift found", shift, r.shiftX)
        assertEquals(0, r.shiftY)
        // Shift the noisy ambient back for a fair comparison.
        val ambientAligned = IntArray(w * h) { i -> val x = i % w; val y = i / w; ambient[y * w + (x + shift).coerceAtMost(w - 1)] }
        val eAmb = err(ambientAligned, truth); val eFlash = err(flash, truth); val eOut = err(r.argb, truth)
        println("error: ambient $eAmb, flash $eFlash, fused $eOut, room share ${r.ambientShare}")
        assertTrue("cleaner than the room frame", eOut < eAmb * 0.6)
        assertTrue("closer to the room's light and colour than the flash frame", eOut < eFlash * 0.6)
        // Warm room colour kept: red above blue on average.
        var rs = 0L; var bs = 0L
        for (c in r.argb) { rs += (c shr 16) and 255; bs += c and 255 }
        assertTrue(rs > bs * 1.2)
    }

    @Test fun darkRoomFallsBackToFlash() {
        val rnd = Random(3)
        val ambient = IntArray(w * h) { pack(rnd.nextGaussian().toFloat() * 6f + 3f, rnd.nextGaussian().toFloat() * 6f + 3f, rnd.nextGaussian().toFloat() * 6f + 3f) }
        val flash = IntArray(w * h) { i -> val t = albedo(i % w, i / w) * 180f; pack(t, t, t) }
        val r = FlashFusion.fuse(ambient, flash, w, h)
        assertTrue("room barely used: ${r.ambientShare}", r.ambientShare < 0.3f)
        // The detail of the flash frame survives (not mush).
        var dev = 0.0
        for (i in r.argb.indices) dev += abs(((r.argb[i] shr 8) and 255) - 60)
        assertTrue(dev / r.argb.size > 5)
    }
}
