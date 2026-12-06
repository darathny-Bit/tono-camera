package qa.raw

import app.tono.camera.RawImage
import app.tono.camera.RawMerge
import app.tono.camera.Tuning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.film.TestDng
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Wind: leaves that move 1-3 px between frames on an otherwise still (or hand-held) scene.
 * The merge should keep leaves as sharp as one frame (no blur or double edges), and the per-pixel
 * motion check must not cost noise or detail on still parts, including edges that are a pixel
 * off after block alignment.
 */
class RawWindTest {
    companion object {
        /** Daylight-ish exposure (about 10% noise per frame): wind matters in Photo mode, and Night caps exposure when it sees motion. */
        const val EXPO = 2.0
        const val W = 512; const val H = 384; const val FRAMES = 8
        val greyBox = intArrayOf(32, 32, 128, 128)
        val edgeBox = intArrayOf(160, 160, 336, 352)
        val leafBox = intArrayOf(360, 128, 496, 352)
        // Leaf texture: random blobs 2-6 px, reflectance 0.04..0.45 (green-ish), on a 600x500 field.
        val LW = 600; val LH = 500
        val leaf: Array<DoubleArray> by lazy {
            val r = Random(3); val f = Array(LH) { DoubleArray(LW) { 0.12 } }
            repeat(9000) {
                val cx = r.nextInt(LW); val cy = r.nextInt(LH); val rad = 1.0 + r.nextDouble() * 2.5; val v = 0.04 + r.nextDouble() * 0.41
                for (y in (cy - 4).coerceAtLeast(0) until (cy + 5).coerceAtMost(LH)) for (x in (cx - 4).coerceAtLeast(0) until (cx + 5).coerceAtMost(LW)) {
                    val d = sqrt(((x - cx) * (x - cx) + (y - cy) * (y - cy)).toDouble())
                    if (d < rad) f[y][x] = v
                }
            }
            f
        }
        fun scene(x: Int, y: Int, lx: Int, ly: Int): DoubleArray {
            if (x in greyBox[0] until greyBox[2] && y in greyBox[1] until greyBox[3]) return doubleArrayOf(0.18, 0.18, 0.18)
            if (x in edgeBox[0] until edgeBox[2] && y in edgeBox[1] until edgeBox[3]) {
                val side = x - (edgeBox[0] + edgeBox[2]) / 2 - (y - edgeBox[1]) * 0.08
                return if (side > 0) doubleArrayOf(0.7, 0.7, 0.7) else doubleArrayOf(0.04, 0.04, 0.04)
            }
            if (x in leafBox[0] until leafBox[2] && y in leafBox[1] until leafBox[3]) {
                val v = leaf[(y + ly + 50).coerceIn(0, LH - 1)][(x + lx + 50 - 300).coerceIn(0, LW - 1)]
                return doubleArrayOf(v * 0.6, v, v * 0.4)
            }
            return doubleArrayOf(0.25, 0.25, 0.25)
        }
    }

    private val dng = TestDng(width = W, height = H)
    private val tmp = kotlin.io.path.createTempDirectory("wind").toFile()

    private fun gauss(rnd: Random): Double { val u1 = rnd.nextDouble().coerceAtLeast(1e-12); val u2 = rnd.nextDouble(); return sqrt(-2 * kotlin.math.ln(u1)) * kotlin.math.cos(2 * Math.PI * u2) }

    private fun frame(name: String, sx: Int, sy: Int, lx: Int, ly: Int, rnd: Random, exposure: Double = EXPO, noisy: Boolean = true): File {
        val bytes = dng.build(exposure) { x, y ->
            val xs = (x + sx).coerceIn(0, W - 1); val ys = (y + sy).coerceIn(0, H - 1)
            val c = scene(xs, ys, lx, ly)
            if (!noisy) c else DoubleArray(3) { k -> val v = c[k] * exposure; val s = sqrt(0.004 * v + 0.00004); (v + s * gauss(rnd)) / exposure }
        }
        return File(tmp, "$name.dng").apply { writeBytes(bytes) }
    }

    private fun greens(r: RawImage, box: IntArray, inset: Int = 6): DoubleArray {
        val out = ArrayList<Double>()
        for (y in box[1] + inset until box[3] - inset) for (x in box[0] + inset until box[2] - inset) {
            val p = ((y and 1) shl 1) or (x and 1)
            if (r.cfa[p] == 1) out += (r.data[y * r.width + x].toInt() and 0xFFFF) - r.black[p].toDouble()
        }
        return out.toDoubleArray()
    }

    /** Detail kept (regression slope on the clean leaves) and remaining error (RMS vs clean, relative to clean contrast). */
    private fun leafScore(m: RawImage, clean: RawImage): Pair<Double, Double> {
        val a = greens(clean, leafBox); val b0 = greens(m, leafBox)
        val ma = a.average(); val k0 = ma / b0.average(); val b = DoubleArray(b0.size) { b0[it] * k0 }; val mb = b.average()
        var ab = 0.0; var aa = 0.0; var e = 0.0
        for (i in a.indices) { val da = a[i] - ma; val db = b[i] - mb; ab += da * db; aa += da * da; e += (db - da) * (db - da) }
        return ab / aa to sqrt(e / aa)
    }
    private fun snr(r: RawImage): Double { val v = greens(r, greyBox); val m = v.average(); return m / sqrt(v.sumOf { (it - m) * (it - m) } / v.size) }
    private fun rise(r: RawImage): Double {
        val rows = mutableListOf<Double>()
        for (y in edgeBox[1] + 8 until edgeBox[3] - 8 step 2) {
            val row = (edgeBox[0] + 8 until edgeBox[2] - 8).map { x ->
                val yy = y and 1.inv(); val xx = x and 1.inv()
                (0..3).filter { r.cfa[it] == 1 }.map { p -> (r.data[(yy + (p shr 1)) * r.width + xx + (p and 1)].toInt() and 0xFFFF) - r.black[p] }.average()
            }
            val lo = row.take(20).average(); val hi = row.takeLast(20).average()
            val t10 = lo + 0.1 * (hi - lo); val t90 = lo + 0.9 * (hi - lo)
            val i10 = row.indexOfFirst { it > t10 }; val i90 = row.indexOfFirst { it > t90 }
            if (i10 >= 0 && i90 > i10) rows += (i90 - i10).toDouble()
        }
        return rows.sorted()[rows.size / 2]
    }

    data class Case(val name: String, val files: List<File>, val clean: RawImage, val single: RawImage)

    private fun cases(): List<Case> {
        val rnd = Random(21)
        fun leafMove(i: Int) = if (i < 3) 0 to 0 else (rnd.nextInt(1, 4) * (if (rnd.nextBoolean()) 1 else -1)) to (rnd.nextInt(0, 3) * (if (rnd.nextBoolean()) 1 else -1))
        val out = mutableListOf<Case>()
        // A: tripod, still scene, leaves move 1-3 px
        run {
            val lm = (0 until FRAMES).map { leafMove(it) }
            val f = (0 until FRAMES).map { i -> frame("a$i", 0, 0, lm[i].first, lm[i].second, rnd) }
            out += Case("tripod + wind", f, RawMerge.read(frame("ac", 0, 0, 0, 0, rnd, noisy = false)), RawMerge.read(f[0]))
        }
        // B: hand-held with odd (sub-block) shifts, leaves move
        run {
            val lm = (0 until FRAMES).map { leafMove(it) }
            val sh = (0 until FRAMES).map { i -> if (i < 3) 0 to 0 else (rnd.nextInt(-5, 6)) to (rnd.nextInt(-5, 6)) }
            val f = (0 until FRAMES).map { i -> frame("b$i", sh[i].first, sh[i].second, lm[i].first, lm[i].second, rnd) }
            out += Case("hand-held 1px + wind", f, RawMerge.read(frame("bc", 0, 0, 0, 0, rnd, noisy = false)), RawMerge.read(f[0]))
        }
        // C: hand-held with odd shifts, no wind (static-scene cost of the motion check)
        run {
            val sh = (0 until FRAMES).map { i -> if (i < 3) 0 to 0 else (rnd.nextInt(-5, 6)) to (rnd.nextInt(-5, 6)) }
            val f = (0 until FRAMES).map { i -> frame("c$i", sh[i].first, sh[i].second, 0, 0, rnd) }
            out += Case("hand-held 1px, still", f, RawMerge.read(frame("cc", 0, 0, 0, 0, rnd, noisy = false)), RawMerge.read(f[0]))
        }
        // D: hand-held whole-block shifts, no wind (ideal alignment)
        run {
            val sh = (0 until FRAMES).map { i -> if (i < 3) 0 to 0 else (2 * rnd.nextInt(-3, 4)) to (2 * rnd.nextInt(-3, 4)) }
            val f = (0 until FRAMES).map { i -> frame("d$i", sh[i].first, sh[i].second, 0, 0, rnd) }
            out += Case("hand-held 2px, still", f, RawMerge.read(frame("dc", 0, 0, 0, 0, rnd, noisy = false)), RawMerge.read(f[0]))
        }
        return out
    }

    data class Res(val snrGain: Double, val eff: Double, val edge: Double, val leafKept: Double, val leafErr: Double, val singleLeafErr: Double)

    private fun eval(c: Case): Res = runBlocking {
        val (m, eff) = RawMerge.merge(c.files)
        val (k, e) = leafScore(m, c.clean); val (_, e1) = leafScore(c.single, c.clean)
        Res(snr(m) / snr(c.single), eff.toDouble(), rise(m) / rise(c.clean), k, e, e1)
    }

    private fun fmt(r: Res) = "SNR gain %.2fx, effective %.1f, edge %.2fx, leaves kept %.2f, leaf error %.2f (one frame %.2f)".format(r.snrGain, r.eff, r.edge, r.leafKept, r.leafErr, r.singleLeafErr)

    @Test fun windAndStillScenes() {
        val saved = Tuning.night
        val cs = cases()
        val problems = mutableListOf<String>()
        try {
            for (c in cs) {
                Tuning.night = saved.copy(pixelRobust = false); val off = eval(c)
                Tuning.night = saved; val on = eval(c)
                println("[wind] ${c.name}: OFF ${fmt(off)}")
                println("[wind] ${c.name}: ON  ${fmt(on)}")
                if (c.name.contains("wind") && on.leafKept < 0.97) problems += "${c.name}: leaves kept %.2f (limit 0.97, blur/ghost)".format(on.leafKept)
                if (c.name.contains("wind") && on.leafErr > off.leafErr + 0.005) problems += "${c.name}: leaf error %.2f with the motion check vs %.2f without".format(on.leafErr, off.leafErr)
                if (c.name.contains("still") && on.snrGain < off.snrGain * 0.9) problems += "${c.name}: SNR gain %.2f vs %.2f without the check".format(on.snrGain, off.snrGain)
                if (on.edge > 1.3) problems += "${c.name}: edges %.2fx".format(on.edge)
            }
        } finally { Tuning.night = saved }
        if (System.getProperty("tono.sweep") != null) try {
            for (lo in listOf(1.2f, 1.6f, 2.0f, 2.5f)) for (hi in listOf(2.2f, 3.0f, 4.0f, 5.0f)) {
                if (hi <= lo + 0.3f) continue
                Tuning.night = saved.copy(pixelLo = lo, pixelHi = hi)
                val rs = cs.map { eval(it) }
                println("[sweep] lo $lo hi $hi | " + cs.indices.joinToString(" | ") { i -> "%s: snr %.2f leafErr %.2f edge %.2f".format(cs[i].name, rs[i].snrGain, rs[i].leafErr, rs[i].edge) })
            }
        } finally { Tuning.night = saved }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
