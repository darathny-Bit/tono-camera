package qa.raw

import app.tono.camera.DngReader
import app.tono.camera.FilmRecipe
import app.tono.camera.RawDeveloper
import app.tono.camera.Tuning
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.film.TestDng
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Demosaic quality on a clean, neutral (grey) synthetic DNG, for both demosaic settings
 * (Tuning.directionalDemosaic true = edge-directed colour difference, false = Malvar-He-Cutler):
 *  - zipper: pixel-to-pixel ripple along straight edges (vertical, horizontal, 45°)
 *  - false colour: any colour in the output (the scene is grey, so all colour is an error)
 *  - resolution: contrast kept on fine stripes, relative to coarse stripes (a simple MTF)
 * The edge-directed method should be no worse than Malvar on any of them.
 */
class DemosaicTest {
    companion object {
        const val S = 512
        private val lines = mutableListOf<String>()
        fun line(s: String) { println("[demosaic] $s"); lines += s }
        fun write() = runCatching {
            val dir = File("build/qa-report").apply { mkdirs() }
            File(dir, "demosaic-report.md").writeText("# Demosaic\n\n" + lines.joinToString("\n") { "- $it" } + "\n")
        }
        val freqs: DoubleArray = doubleArrayOf(0.05, 0.2, 0.3, 0.4)

        /** Lens blur: Gaussian sigma in pixels (a phone lens is not perfectly sharp; a hard pixel step would alias with any demosaic). */
        const val BLUR = 0.6
        private val taps = (-2..2).flatMap { j -> (-2..2).map { i -> Triple(i * 0.5, j * 0.5, kotlin.math.exp(-(i * i + j * j) * 0.25 / (2 * BLUR * BLUR))) } }
        private val tapSum = taps.sumOf { it.third }
        fun chart(x: Int, y: Int): Double = taps.sumOf { (dx, dy, wt) -> wt * sharp(x + 0.5 + dx, y + 0.5 + dy) } / tapSum

        /** Linear grey reflectance of the chart at a point. */
        fun sharp(xd: Double, yd: Double): Double { val x = xd; val y = yd; return when {
            y < 128 && x < 256 -> if (x < 128.0) 0.08 else 0.6                    // vertical edge
            y < 256 && x < 256 -> if (y < 192.0) 0.08 else 0.6                    // horizontal edge
            y < 256 -> if (x - 256 > y) 0.6 else 0.08                           // 45° edge
            else -> {                                                           // vertical stripes, 4 frequencies
                val f = freqs[((y - 256) / 64).toInt().coerceIn(0, 3)]
                0.25 * (1 + 0.8 * sin(2 * PI * f * x))
            }
        } }
    }

    data class Result(val zipper: Double, val falseColourEdges: Double, val falseColourStripes: DoubleArray, val mtf: DoubleArray)

    private fun develop(directional: Boolean, nr: Boolean): Pair<IntArray, Int> {
        val saved = Tuning.directionalDemosaic
        Tuning.directionalDemosaic = directional
        try {
            val dng = TestDng(width = S, height = S).build(1.0) { x, y -> chart(x, y).let { doubleArrayOf(it, it, it) } }
            val dev = RawDeveloper(DngReader.read(ByteBuffer.wrap(dng)), FilmRecipe("t", "t"), chromaNoiseReduction = nr)
            dev.prepare()
            val out = IntArray(dev.outWidth * dev.outHeight); val row = IntArray(dev.outWidth)
            for (y in 0 until dev.outHeight) { dev.renderRow(y, row); row.copyInto(out, y * dev.outWidth) }
            return out to dev.outWidth
        } finally { Tuning.directionalDemosaic = saved }
    }

    private fun measure(px: IntArray, w: Int): Result {
        fun r(x: Int, y: Int) = (px[y * w + x] shr 16) and 0xFF
        fun g(x: Int, y: Int) = (px[y * w + x] shr 8) and 0xFF
        fun b(x: Int, y: Int) = px[y * w + x] and 0xFF
        fun l(x: Int, y: Int) = 0.2126 * r(x, y) + 0.7152 * g(x, y) + 0.0722 * b(x, y)
        fun chroma(x: Int, y: Int) = maxOf(abs(r(x, y) - g(x, y)), abs(b(x, y) - g(x, y))).toDouble()

        // Zipper: ripple along each edge, within 3 px of it
        val z = mutableListOf<Double>(); val fcE = mutableListOf<Double>()
        for (y in 8 until 120) for (x in 125..131) { z += abs(l(x, y + 1) - l(x, y)); fcE += chroma(x, y) }
        for (y in 189..195) for (x in 8 until 248) { z += abs(l(x + 1, y) - l(x, y)); fcE += chroma(x, y) }
        for (y in 8 until 240) for (d in -3..3) { val x = 256 + y + d; if (x + 1 < S - 8) { z += abs(l(x + 1, y + 1) - l(x, y)); fcE += chroma(x, y) } }

        val fcS = DoubleArray(4); val amp = DoubleArray(4)
        for (k in 0 until 4) {
            val v = mutableListOf<Double>(); val c = mutableListOf<Double>()
            for (y in 256 + k * 64 + 8 until 256 + k * 64 + 56) for (x in 16 until S - 16) { v += l(x, y); c += chroma(x, y) }
            val m = v.average()
            amp[k] = sqrt(2 * v.sumOf { (it - m) * (it - m) } / v.size)
            fcS[k] = c.average()
        }
        return Result(z.average(), fcE.average(), fcS, DoubleArray(4) { amp[it] / amp[0] })
    }

    @Test fun edgeDirectedIsNoWorseThanMalvar() {
        // Without colour noise reduction: the demosaic on its own
        for (nr in listOf(false, true)) {
            val d = measure(develop(true, nr).first, S); val m = measure(develop(false, nr).first, S)
            for ((n, res) in listOf("edge-directed" to d, "Malvar" to m)) {
                line("$n, colour NR ${if (nr) "on (as shipped)" else "off"}: zipper %.2f, false colour at edges %.2f, false colour on stripes %s, MTF %s".format(
                    res.zipper, res.falseColourEdges,
                    res.falseColourStripes.joinToString { "%.1f".format(it) },
                    freqs.indices.joinToString { "%.2f@%.2f".format(res.mtf[it], freqs[it]) }))
            }
        }
        // Judged as shipped: colour NR on
        val dir = measure(develop(true, true).first, S)
        val mal = measure(develop(false, true).first, S)
        val problems = mutableListOf<String>()
        if (dir.zipper > mal.zipper * 1.1 + 0.05) problems += "more zipper than Malvar (%.2f vs %.2f)".format(dir.zipper, mal.zipper)
        if (dir.falseColourEdges > mal.falseColourEdges * 1.1 + 0.2) problems += "more false colour at edges than Malvar (%.2f vs %.2f)".format(dir.falseColourEdges, mal.falseColourEdges)
        for (k in 1 until 3) if (dir.falseColourStripes[k] > mal.falseColourStripes[k] * 1.1 + 0.2)
            problems += "more false colour on %.2f c/px stripes (%.1f vs %.1f)".format(freqs[k], dir.falseColourStripes[k], mal.falseColourStripes[k])
        for (k in 1 until 3) if (dir.mtf[k] < mal.mtf[k] * 0.95)
            problems += "less resolution at %.2f c/px (%.2f vs %.2f)".format(freqs[k], dir.mtf[k], mal.mtf[k])
        // Absolute sanity: on a grey chart, colour well below the Nyquist limit should be faint.
        if (dir.falseColourStripes[1] > 6.0) problems += "visible false colour on 0.2 c/px stripes (%.1f levels)".format(dir.falseColourStripes[1])
        line(if (problems.isEmpty()) "ok" else "FAIL " + problems.joinToString("; "))
        write()
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }
}
