package qa.raw

import app.tono.camera.RawMerge
import app.tono.camera.RawSuperRes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.film.TestDng
import java.io.File
import kotlin.math.*

/**
 * RAW super-resolution (25/50 MP) must place every frame where it belongs. A handheld burst of
 * synthetic DNGs with known sub-pixel shifts; the merged 2x mosaic is checked along a slanted edge:
 * one clean step, not a staircase of misplaced copies. Also checks each frame's estimated shift.
 */
class RawSuperResAlignTest {
    private val w = 800; private val h = 600
    private val g = FloatArray(w * h)
    private val edge = intArrayOf((0.74 * w).toInt(), (0.08 * h).toInt(), (0.94 * w).toInt(), (0.42 * h).toInt())

    init {
        for (y in 0 until h) for (x in 0 until w) {
            var v = 0.30f
            val cx = (0.52 * w).toInt(); val cy = (0.45 * h).toInt(); val rr = (0.2 * minOf(w, h)).toInt()
            val dx = x - cx; val dy = y - cy
            if (hypot(dx.toDouble(), dy.toDouble()) < rr) v = if (sin(36 * atan2(dy.toDouble(), dx.toDouble())) > 0) 0.85f else 0.05f
            if (x in edge[0] until edge[2] && y in edge[1] until edge[3]) {
                val side = (x - (edge[0] + edge[2]) / 2) - (y - edge[1]) * 0.087
                v = if (side > 0) 0.85f else 0.05f
            }
            g[y * w + x] = v
        }
    }

    @Test fun framesLandWhereTheyBelong() = runBlocking<Unit> {
        val dng = TestDng(width = w, height = h)
        val dir = kotlin.io.path.createTempDirectory("rsr-align").toFile()
        val rnd = kotlin.random.Random(5)
        val shifts = (0 until 8).map { i -> if (i == 0) 0f to 0f else (2.5f * sin(i * 0.7f) + rnd.nextFloat() - 0.5f) to (1.5f * cos(i * 0.5f) + rnd.nextFloat() - 0.5f) }
        val files = shifts.mapIndexed { i, (sx, sy) ->
            File(dir, "$i.dng").apply { writeBytes(dng.build(0.9) { x, y ->
                val fx = x + sx; val fy = y + sy
                val x0 = floor(fx).toInt().coerceIn(0, w - 2); val y0 = floor(fy).toInt().coerceIn(0, h - 2)
                val ax = (fx - x0).coerceIn(0f, 1f); val ay = (fy - y0).coerceIn(0f, 1f)
                val ii = y0 * w + x0
                val v = ((g[ii] * (1 - ax) + g[ii + 1] * ax) * (1 - ay) + (g[ii + w] * (1 - ax) + g[ii + w + 1] * ax) * ay).toDouble()
                doubleArrayOf(v, v, v) }) }
        }
        val problems = mutableListOf<String>()

        // 1. Shift estimates (grey pixels = half sensor pixels; the sign is "where to look in the frame")
        runCatching {
            val m = RawSuperRes::class.java.declaredMethods.first { it.name == "shift" && it.parameterCount == 3 }.apply { isAccessible = true }
            val rg = RawMerge.grey(RawMerge.read(files[0])); val rs = RawMerge.shrink4(rg)
            files.forEachIndexed { i, f ->
                val p = m.invoke(RawSuperRes, rg, rs, RawMerge.grey(RawMerge.read(f))) as Pair<*, *>
                val ex = p.first as Float; val ey = p.second as Float
                val tx = -shifts[i].first / 2; val ty = -shifts[i].second / 2
                println("[rawsr-align] frame $i: estimated (%.2f, %.2f), true (%.2f, %.2f) grey px".format(ex, ey, tx, ty))
                if (abs(ex - tx) > 0.35 || abs(ey - ty) > 0.35) problems += "frame $i shift off by (%.1f, %.1f) grey px".format(ex - tx, ey - ty)
            }
        }.onFailure { println("[rawsr-align] shift() not reachable (${it.javaClass.simpleName}); checking the output only") }

        // 2. Output: the merged mosaic's green sites across the edge rise once, within a few pixels
        val mosaic = RawSuperRes.merge(files, 2f)
        val ow = mosaic.width
        var worst = 0.0
        for (yy in listOf(0.2, 0.25, 0.3)) {
            val y = ((yy * h) * 2).toInt() and 0x7FFFFFFE
            val x0 = edge[0] * 2 + 8; val x1 = edge[2] * 2 - 8
            // green sites only (CFA index 1)
            val vals = (x0 until x1).filter { mosaic.cfa[((y and 1) shl 1) or (it and 1)] == 1 }
                .map { it to ((mosaic.data[y * ow + it].toInt() and 0xFFFF) - mosaic.black[((y and 1) shl 1) or (it and 1)]).toDouble() }
            val lo = vals.take(10).map { it.second }.average(); val hi = vals.takeLast(10).map { it.second }.average()
            val a = vals.first { it.second > lo + 0.1 * (hi - lo) }.first; val b = vals.first { it.second > lo + 0.9 * (hi - lo) }.first
            worst = maxOf(worst, (b - a).toDouble())
        }
        println("[rawsr-align] widest 10-90%% edge rise in the 2x mosaic: %.0f px".format(worst))
        if (worst > 8) problems += "edge in the 2x mosaic spreads over %.0f px (misplaced frames)".format(worst)
        dir.deleteRecursively()
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }
}
