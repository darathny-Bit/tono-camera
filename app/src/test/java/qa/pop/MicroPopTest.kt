package qa.pop

import app.tono.camera.MicroPop
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Leica-style pop must lift texture, keep outlines free of halos, never lift shadows,
 * leave grain and paper white alone, and do nothing at strength 0.
 */
class MicroPopTest {
    private val w = 800
    private val h = 600

    private fun run(y: FloatArray, strength: Float = 1f, sigma: Float = 0.6f): FloatArray {
        val out = y.copyOf()
        val cb = FloatArray(y.size); val cr = FloatArray(y.size)
        runBlocking { MicroPop.apply(out, cb, cr, w, h, strength, sigma, MicroPop.cpuGuided) }
        return out
    }

    private fun std(a: FloatArray, idx: IntRange, row: Int): Double {
        val v = idx.map { a[row * w + it].toDouble() }
        val m = v.average()
        return sqrt(v.sumOf { (it - m) * (it - m) } / v.size)
    }

    @Test fun textureGetsMorePop() {
        // Mid-grey with fine texture (amplitude 6 levels, 10 px period).
        val y = FloatArray(w * h) { i -> 120f + 6f * sin(2 * PI * (i % w) / 10.0).toFloat() }
        val out = run(y)
        val before = std(y, 100..700, h / 2)
        val after = std(out, 100..700, h / 2)
        println("texture contrast ${"%.2f".format(before)} -> ${"%.2f".format(after)} (x${"%.2f".format(after / before)})")
        assertTrue("texture should rise at least 20%", after > before * 1.2)
        assertTrue("but not explode", after < before * 2.2)
    }

    @Test fun outlinesDontHalo() {
        // A hard step from 70 to 190: values near the edge must match values far from it.
        val y = FloatArray(w * h) { i -> if (i % w < w / 2) 70f else 190f }
        val out = run(y)
        val row = h / 2
        val farDark = out[row * w + 100]; val farBright = out[row * w + 700]
        var worst = 0f
        for (x in w / 2 - 40 until w / 2 - 1) worst = maxOf(worst, abs(out[row * w + x] - farDark))
        for (x in w / 2 + 1 until w / 2 + 40) worst = maxOf(worst, abs(out[row * w + x] - farBright))
        println("halo beside a 120-level edge: ${"%.2f".format(worst)} levels")
        assertTrue("halo $worst levels", worst <= 3f)
    }

    @Test fun shadowsStayDeepNeverLifted() {
        for (v in listOf(15f, 30f, 50f, 80f)) {
            val out = run(FloatArray(w * h) { v })
            val o = out[(h / 2) * w + w / 2]
            println("flat $v -> ${"%.2f".format(o)}")
            assertTrue("shadow $v lifted to $o", o <= v + 0.01f)
            assertTrue("shadow $v crushed to $o", o >= v * 0.9f)
        }
    }

    @Test fun grainIsNotAmplifiedMuch() {
        val rnd = Random(7)
        val sigma = 2f
        val y = FloatArray(w * h) { 128f + sigma * rnd.nextGaussian().toFloat() }
        val out = run(y, sigma = sigma)
        val before = std(y, 0 until w, h / 2)
        val after = std(out, 0 until w, h / 2)
        println("noise ${"%.2f".format(before)} -> ${"%.2f".format(after)}")
        assertTrue("noise grew x${after / before}", after < before * 1.2)
    }

    @Test fun paperWhiteAndInkBlackHold() {
        for (v in listOf(2f, 252f)) {
            val o = run(FloatArray(w * h) { v })[(h / 2) * w + w / 2]
            assertEquals("flat $v", v.toDouble(), o.toDouble(), 1.0)
        }
    }

    @Test fun strengthZeroIsOff() {
        val y = FloatArray(w * h) { i -> 100f + 10f * sin(i * 0.3).toFloat() }
        val out = run(y, strength = 0f)
        assertTrue(y.contentEquals(out))
    }

    @Test fun stripsMatchWholePicture() {
        // 25/50 MP pictures are popped a strip of rows at a time; seams must not show.
        val rnd = Random(7)
        val y = FloatArray(w * h) { i ->
            val x = i % w; val yy = i / w
            (110f + 50f * sin(x / 37.0).toFloat() * sin(yy / 23.0).toFloat() + 8f * sin(2 * PI * x / 9.0).toFloat() +
                (if (x > 400) 40f else 0f) + rnd.nextGaussian().toFloat()).coerceIn(0f, 255f)
        }
        val whole = run(y)
        val strips = y.copyOf()
        runBlocking {
            MicroPop.applyLarge(w, h, 1f, 0.6f, MicroPop.cpuGuided, stripRows = 96,
                read = { y0, rows, dst -> System.arraycopy(y, y0 * w, dst, 0, rows * w) },
                write = { y0, rows, _, after -> System.arraycopy(after, 0, strips, y0 * w, rows * w) })
        }
        var worst = 0f
        for (i in y.indices) worst = maxOf(worst, abs(whole[i] - strips[i]))
        println("strips vs whole: worst ${"%.3f".format(worst)} levels")
        assertTrue("strip seams $worst levels", worst < 0.5f)
    }
}
