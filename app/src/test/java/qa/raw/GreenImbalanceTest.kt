package qa.raw

import app.tono.camera.DngReader
import app.tono.camera.FilmRecipe
import app.tono.camera.RawDeveloper
import app.tono.camera.Tuning
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.film.TestDng
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Gr/Gb imbalance: one of the two green kinds reads 2% brighter (common on phone sensors).
 * Through the demosaic that shows as a fine 2-px grid on smooth areas. Tuning.greenMatch should
 * remove it without flattening fine low-contrast texture or losing resolution on stripes.
 */
class GreenImbalanceTest {
    companion object {
        const val S = 512
        /** Fine texture: random 3 px blobs, +-3% around 0.25 (fabric, foliage at a distance). */
        val tex: Array<DoubleArray> by lazy {
            val r = Random(9); val t = Array(S) { DoubleArray(S) }
            val bs = 3
            for (y in 0 until S - bs + 1 step bs) for (x in 0 until S - bs + 1 step bs) { val v = (r.nextDouble() - 0.5) * 0.06; for (j in 0 until bs) for (i in 0 until bs) t[y + j][x + i] = v }
            t
        }
        fun chart(x: Int, y: Int): Double = when {
            y < 256 && x < 256 -> 0.25                                          // smooth (sky, wall, fabric)
            y < 256 -> 0.25 * (1 + tex[y][x])                                   // fine low-contrast texture
            else -> { val f = DemosaicTest.freqs[((y - 256) / 64).coerceIn(0, 3)]; 0.25 * (1 + 0.8 * sin(2 * PI * f * x)) }
        }
    }

    private fun develop(imbalance: Double, match: Boolean): Pair<IntArray, Int> {
        val saved = Tuning.greenMatch
        Tuning.greenMatch = match
        try {
            val dng = TestDng(width = S, height = S).build(1.0) { x, y ->
                val v = chart(x, y)
                // Only green is read at green sites, so scaling green on even rows changes one green kind only.
                doubleArrayOf(v, if (y % 2 == 0) v * (1 + imbalance) else v, v)
            }
            val dev = RawDeveloper(DngReader.read(ByteBuffer.wrap(dng)), FilmRecipe("t", "t"), chromaNoiseReduction = true)
            dev.prepare()
            val out = IntArray(dev.outWidth * dev.outHeight); val row = IntArray(dev.outWidth)
            for (y in 0 until dev.outHeight) { dev.renderRow(y, row); row.copyInto(out, y * dev.outWidth) }
            return out to dev.outWidth
        } finally { Tuning.greenMatch = saved }
    }

    private fun luma(px: IntArray, w: Int, x: Int, y: Int): Double {
        val c = px[y * w + x]; return 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF)
    }

    /** Amplitude (8-bit levels) of the strongest 2-px pattern (checker, rows or columns) on the smooth patch. */
    private fun grid(px: IntArray, w: Int): Double {
        var c = 0.0; var r = 0.0; var k = 0.0; var n = 0
        for (y in 16 until 240) for (x in 16 until 240) {
            val l = luma(px, w, x, y); val sy = if (y % 2 == 0) 1 else -1; val sx = if (x % 2 == 0) 1 else -1
            c += l * sx * sy; r += l * sy; k += l * sx; n++
        }
        return maxOf(abs(c), abs(r), abs(k)) / n * 2
    }

    /** Texture kept vs a reference rendering (regression slope on the texture patch). */
    private fun kept(px: IntArray, ref: IntArray, w: Int): Double {
        val a = ArrayList<Double>(); val b = ArrayList<Double>()
        for (y in 16 until 240) for (x in 272 until 496) { a += luma(ref, w, x, y); b += luma(px, w, x, y) }
        val ma = a.average(); val mb = b.average(); var ab = 0.0; var aa = 0.0
        for (i in a.indices) { ab += (a[i] - ma) * (b[i] - mb); aa += (a[i] - ma) * (a[i] - ma) }
        return ab / aa
    }

    private fun mtf(px: IntArray, w: Int): DoubleArray {
        val amp = DoubleArray(4)
        for (k in 0 until 4) {
            val v = ArrayList<Double>()
            for (y in 256 + k * 64 + 8 until 256 + k * 64 + 56) for (x in 16 until S - 16) v += luma(px, w, x, y)
            val m = v.average(); amp[k] = sqrt(2 * v.sumOf { (it - m) * (it - m) } / v.size)
        }
        return DoubleArray(4) { amp[it] / amp[0] }
    }

    @Test fun greenMatchRemovesTheGridKeepsTexture() {
        val (ref, w) = develop(0.0, false)
        val (offI, _) = develop(0.02, false)
        val (onI, _) = develop(0.02, true)
        val (on0, _) = develop(0.0, true)
        val gOff = grid(offI, w); val gOn = grid(onI, w); val gRef = grid(ref, w)
        val kOn = kept(on0, ref, w); val kOnI = kept(onI, ref, w)
        val mRef = mtf(ref, w); val mOn = mtf(on0, w)
        println("[green-match] 2-px grid on smooth area, 2%% Gr/Gb imbalance: %.2f levels without the fix, %.2f with (balanced sensor %.2f)".format(gOff, gOn, gRef))
        println("[green-match] fine texture kept: %.2f (balanced), %.2f (imbalanced)".format(kOn, kOnI))
        println("[green-match] stripe contrast %s with, %s without".format(mOn.joinToString { "%.2f".format(it) }, mRef.joinToString { "%.2f".format(it) }))
        val problems = mutableListOf<String>()
        if (gOn > maxOf(0.5, gRef + 0.3)) problems += "2-px grid still %.2f levels (without the fix %.2f)".format(gOn, gOff)
        if (kOn < 0.9) problems += "fine texture flattened to %.2f".format(kOn)
        for (k in 1 until 4) if (mOn[k] < mRef[k] * 0.95) problems += "stripe contrast at %.2f c/px %.2f vs %.2f".format(DemosaicTest.freqs[k], mOn[k], mRef[k])
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }
}
