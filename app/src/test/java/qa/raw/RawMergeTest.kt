package qa.raw

import app.tono.camera.RawImage
import app.tono.camera.RawMerge
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.film.TestDng
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * RAW burst merging (Night and Rich) on synthetic Bayer bursts with a known clean answer:
 * noise reduction, colour kept (Bayer phase intact), edges not blurred by misalignment,
 * and no ghost trail from a moving subject. Report: app/build/reports/raw/raw-merge-report.md
 */
class RawMergeTest {

    companion object {
        const val W = 512; const val H = 384
        const val FRAMES = 8
        private val lines = mutableListOf<String>()
        fun line(s: String) { lines += s; println(s) }

        @JvmStatic @AfterClass fun writeReport() {
            val dir = File(System.getProperty("user.dir"), "build/reports/raw").apply { mkdirs() }
            File(dir, "raw-merge-report.md").writeText("# RAW merge\n\n" + lines.joinToString("\n") { "- $it" } + "\n")
        }

        // Scene layout (pixels), all even so patches align with Bayer blocks
        val greyBox = intArrayOf(32, 32, 128, 128)                 // x0, y0, x1, y1, reflectance 0.18
        val colourBoxes = listOf(
            intArrayOf(160, 32, 224, 96) to doubleArrayOf(0.40, 0.10, 0.08),
            intArrayOf(240, 32, 304, 96) to doubleArrayOf(0.08, 0.30, 0.10),
            intArrayOf(320, 32, 384, 96) to doubleArrayOf(0.06, 0.10, 0.40),
            intArrayOf(400, 32, 464, 96) to doubleArrayOf(0.45, 0.35, 0.08),
        )
        val edgeBox = intArrayOf(160, 160, 352, 352)               // vertical edge, tilted slightly

        fun scene(x: Int, y: Int): DoubleArray {
            if (x in greyBox[0] until greyBox[2] && y in greyBox[1] until greyBox[3]) return doubleArrayOf(0.18, 0.18, 0.18)
            for ((b, c) in colourBoxes) if (x in b[0] until b[2] && y in b[1] until b[3]) return c
            if (x in edgeBox[0] until edgeBox[2] && y in edgeBox[1] until edgeBox[3]) {
                val side = x - (edgeBox[0] + edgeBox[2]) / 2 - (y - edgeBox[1]) * 0.08
                return if (side > 0) doubleArrayOf(0.7, 0.7, 0.7) else doubleArrayOf(0.04, 0.04, 0.04)
            }
            return doubleArrayOf(0.25, 0.25, 0.25)
        }
    }

    private val dng = TestDng(width = W, height = H)
    private val tmp = kotlin.io.path.createTempDirectory("rawmerge").toFile()

    /** A dim, noisy frame of the scene shifted by (sx, sy) pixels, optionally with a moving bright square. */
    private fun frame(i: Int, sx: Int, sy: Int, rnd: Random, exposure: Double = 0.25, noisy: Boolean = true,
                      moving: IntArray? = null): File {
        val bytes = dng.build(exposure) { x, y ->
            val xs = (x + sx).coerceIn(0, W - 1); val ys = (y + sy).coerceIn(0, H - 1)
            var c = scene(xs, ys)
            if (moving != null && x in moving[0] until moving[2] && y in moving[1] until moving[3]) c = doubleArrayOf(0.9, 0.85, 0.1)
            if (!noisy) c else DoubleArray(3) { k ->
                val v = c[k] * exposure
                // Shot noise plus read noise, in reflectance units scaled back by exposure
                val sigma = sqrt(0.004 * v + 0.00004)
                (v + sigma * gauss(rnd)) / exposure
            }
        }
        return File(tmp, "f$i.dng").apply { writeBytes(bytes) }
    }

    private fun gauss(rnd: Random): Double {
        val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble()
        return sqrt(-2 * kotlin.math.ln(u1)) * kotlin.math.cos(2 * Math.PI * u2)
    }

    /** Values of one colour (0 R, 1 G, 2 B) inside a box, black removed. */
    private fun sites(r: RawImage, box: IntArray, colour: Int, inset: Int = 6): List<Double> {
        val out = mutableListOf<Double>()
        for (y in box[1] + inset until box[3] - inset) for (x in box[0] + inset until box[2] - inset) {
            val p = ((y and 1) shl 1) or (x and 1)
            if (r.cfa[p] == colour) out += (r.data[y * r.width + x].toInt() and 0xFFFF) - r.black[p].toDouble()
        }
        return out
    }

    private fun stats(v: List<Double>): Pair<Double, Double> { val m = v.average(); return m to sqrt(v.sumOf { (it - m) * (it - m) } / v.size) }

    private fun handheld(rnd: Random) = (0 until FRAMES).map { i ->
        // First three still (one of them becomes the reference), the rest drift by whole Bayer blocks
        if (i < 3) 0 to 0 else (2 * (rnd.nextInt(7) - 3)) to (2 * (rnd.nextInt(7) - 3))
    }

    @Test fun mergeCutsNoiseKeepsColourAndEdges() = runBlocking<Unit> {
        val rnd = Random(11)
        val shifts = handheld(rnd)
        val files = shifts.mapIndexed { i, (sx, sy) -> frame(i, sx, sy, rnd) }
        val single = RawMerge.read(files[0])
        val clean = RawMerge.read(frame(99, 0, 0, rnd, noisy = false))
        val (merged, effective) = RawMerge.merge(files)
        line("shifts $shifts, effective frames %.1f".format(effective))

        // Noise: SNR of green sites in the flat grey patch
        val (m1, s1) = stats(sites(single, greyBox, 1))
        val (mm, sm) = stats(sites(merged, greyBox, 1))
        val snrGain = (mm / sm) / (m1 / s1)
        line("SNR gain %.2fx (ideal %.2fx for $FRAMES frames)".format(snrGain, sqrt(FRAMES.toDouble())))

        // Colour: R/G and B/G per patch against the clean frame. A Bayer phase slip swaps colours.
        val colourErr = colourBoxes.maxOf { (b, _) ->
            fun ratio(r: RawImage, c: Int) = sites(r, b, c).average() / sites(r, b, 1).average()
            maxOf(abs(ratio(merged, 0) / ratio(clean, 0) - 1), abs(ratio(merged, 2) / ratio(clean, 2) - 1))
        }
        val singleErr = colourBoxes.maxOf { (b, _) ->
            fun ratio(r: RawImage, c: Int) = sites(r, b, c).average() / sites(r, b, 1).average()
            maxOf(abs(ratio(single, 0) / ratio(clean, 0) - 1), abs(ratio(single, 2) / ratio(clean, 2) - 1))
        }
        line("worst colour ratio error %.1f%% (one frame: %.1f%%)".format(colourErr * 100, singleErr * 100))

        // Edges: green 10-90% rise across the edge vs the clean frame
        fun rise(r: RawImage): Double {
            val rows = mutableListOf<Double>()
            val scale = r.white
            for (y in edgeBox[1] + 8 until edgeBox[3] - 8 step 2) {
                val row = (edgeBox[0] + 8 until edgeBox[2] - 8).map { x ->
                    // green sites only: average the two greens of the block
                    val yy = y and 1.inv(); val xx = x and 1.inv()
                    val g = (0..3).filter { r.cfa[it] == 1 }.map { p -> (r.data[(yy + (p shr 1)) * r.width + xx + (p and 1)].toInt() and 0xFFFF) - r.black[p] }
                    g.average() / scale
                }
                val lo = row.take(20).average(); val hi = row.takeLast(20).average()
                val t10 = lo + 0.1 * (hi - lo); val t90 = lo + 0.9 * (hi - lo)
                val i10 = row.indexOfFirst { it > t10 }; val i90 = row.indexOfFirst { it > t90 }
                if (i10 >= 0 && i90 > i10) rows += (i90 - i10).toDouble()
            }
            return rows.sorted()[rows.size / 2]
        }
        val edge = rise(merged) / rise(clean)
        line("edge width %.2fx the clean frame".format(edge))

        val problems = mutableListOf<String>()
        if (snrGain < 2.0) problems += "noise only %.2fx better (needs 2.0x of an ideal %.2fx)".format(snrGain, sqrt(FRAMES.toDouble()))
        // Dim channels clip at zero in a single noisy frame, so the merge inherits a few % bias that is not
        // the merge's fault. A Bayer phase slip or WB error shows up as 15%+, so allow single-frame error + 2%.
        if (colourErr > maxOf(0.03, singleErr + 0.02)) problems += "colour shifted %.1f%% vs %.1f%% for one frame (Bayer phase or white balance off)".format(colourErr * 100, singleErr * 100)
        if (edge > 1.3) problems += "edges %.2fx wider than a clean frame (misalignment blur)".format(edge)
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    @Test fun mergeDoesNotGhostAMovingSubject() = runBlocking<Unit> {
        val rnd = Random(5)
        val files = (0 until FRAMES).map { i ->
            val x0 = 140 + i * 20
            frame(i, 0, 0, rnd, moving = intArrayOf(x0, 132, x0 + 24, 156))
        }
        val (merged, _) = RawMerge.merge(files)
        // Blue sites are dark on the yellow square and mid-grey on the background: a ghost lowers blue along the path.
        // The path (y 132-156, x 140-304) crosses only plain grey background; sample that background just above it.
        val bgBlue = sites(merged, intArrayOf(140, 102, 304, 126), 2).average()
        val pathCols = (140 until 140 + (FRAMES - 1) * 20 + 24 step 8).map { x ->
            val b = sites(merged, intArrayOf(x, 134, x + 8, 154), 2, inset = 0).average()
            ((bgBlue - b) / bgBlue).coerceAtLeast(0.0)
        }
        // One real copy covers 3 of these 8-px columns; the rest of the path should be clean.
        val sorted = pathCols.sortedDescending()
        val ghost = sorted.drop(3).sum() / sorted.take(3).sum().coerceAtLeast(1e-6)
        line("ghost trail %.2fx the subject".format(ghost))
        assertTrue("moving subject leaves a ghost trail %.2fx its strength (limit 0.25)".format(ghost), ghost <= 0.25)
    }
}
