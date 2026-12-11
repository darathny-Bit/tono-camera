package qa.pattern

import app.tono.camera.FilmRecipe
import app.tono.camera.FlashTone
import app.tono.camera.LensRenderer
import app.tono.camera.LensShot
import app.tono.camera.LensStyle
import app.tono.camera.PatternCheck
import app.tono.camera.RawDeveloper
import app.tono.camera.RawImage
import app.tono.camera.RawMerge
import app.tono.camera.RawStackDeveloper
import app.tono.camera.RawSuperRes
import app.tono.camera.RecipeLibrary
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.film.TestDng
import java.io.File
import kotlin.random.Random

/**
 * Darath, 2026-12-12: "We need every single feature to be fixed, not just the main one." Every
 * processing path that builds or reshapes pixels runs a flat, slightly noisy wall through it, and
 * [PatternCheck] must find no 2, 4 or 8 pixel grid in the result:
 *
 *  - RAW stack (12 MP Photo, Rich, Night, Night HDR, highlight hold) through RawMerge + the stack developer
 *  - RAW super-res at 25 MP (1.41x) and 50 MP / lens crops (2x), hand still, moved by whole blocks,
 *    moved by fractions; colour clean-up on and off (the 50 MP memory fallback); highlight hold
 *  - every film recipe's single-RAW develop
 *  - every lens style and the plain aperture ring at every stop
 *  - the flash tone curve
 *
 * Android-only steps (denoise, pop, sharpen, crop/enlarge, JPEG) are checked on the emulator by
 * the end-to-end test, which runs the same check on every saved photo (qa.e2e.EndToEndTest).
 */
class PatternMatrixTest {
    companion object {
        private val rows = ArrayList<String>()
        @JvmStatic @AfterClass fun report() {
            val f = File("build/reports/pattern/pattern-matrix.md")
            f.parentFile.mkdirs()
            f.writeText("| Path | Result |\n|---|---|\n" + rows.joinToString("\n") + "\n")
            println(f.readText())
        }
    }

    private val w = 384
    private val h = 256

    /** A dim wall (left) and a lighter one (right), linear sRGB, with sensor noise added by [frame]. */
    private fun wall(x: Int, y: Int): DoubleArray =
        if (x < w / 2) doubleArrayOf(0.10, 0.11, 0.12) else doubleArrayOf(0.30, 0.29, 0.27)

    private fun frame(dx: Double = 0.0, dy: Double = 0.0, noise: Double = 0.004, seed: Int = 0, exposure: Double = 1.0): RawImage {
        val rnd = Random(seed)
        val dng = TestDng(width = w, height = h, black = 64, white = 4095)
        val bytes = dng.build(exposure) { x, y ->
            val s = wall((x + dx).toInt().coerceIn(0, w - 1), (y + dy).toInt().coerceIn(0, h - 1))
            DoubleArray(3) { c -> (s[c] + rnd.nextDouble(-noise, noise)).coerceAtLeast(0.0) }
        }
        return app.tono.camera.DngReader.read(java.nio.ByteBuffer.wrap(bytes))
    }

    private fun render(dev: RawDeveloper): Triple<IntArray, Int, Int> {
        dev.prepare()
        val out = IntArray(dev.outWidth * dev.outHeight)
        val row = IntArray(dev.outWidth)
        for (y in 0 until dev.outHeight) { dev.renderRow(y, row); System.arraycopy(row, 0, out, y * dev.outWidth, dev.outWidth) }
        return Triple(out, dev.outWidth, dev.outHeight)
    }

    private fun check(path: String, img: Triple<IntArray, Int, Int>) = check(path, img.first, img.second, img.third)

    private fun check(path: String, px: IntArray, pw: Int, ph: Int) {
        val r = PatternCheck.measure(px, pw, ph)
        rows += "| $path | $r ${if (r.clean) "ok" else "**GRID**"} |"
        println("$path: $r")
        assertTrue("$path: too little smooth area to judge ($r)", r.smoothShare > 0.3)
        assertTrue("$path: pixel grid: $r", r.clean)
    }

    /** [n] DNG files of the wall, each moved by whole pixels as given, with its own noise. */
    private fun stackFiles(tag: String, n: Int, shifts: List<Pair<Int, Int>>): List<File> {
        val dng = TestDng(width = w, height = h, black = 64, white = 4095)
        return (0 until n).map { i ->
            val rnd = Random(100 + i)
            val (dx, dy) = shifts[i % shifts.size]
            val bytes = dng.build { x, y ->
                val s = wall((x + dx).coerceIn(0, w - 1), (y + dy).coerceIn(0, h - 1))
                DoubleArray(3) { c -> (s[c] + rnd.nextDouble(-0.004, 0.004)).coerceAtLeast(0.0) }
            }
            File.createTempFile("tono-$tag-$i", ".dng").also { it.writeBytes(bytes) }
        }
    }

    @Test fun rawStackEveryMode() = runBlocking {
        val still = listOf(0 to 0)
        val hand = listOf(0 to 0, 2 to 0, 0 to 2, -2 to 2, 4 to -2)
        // name, frames, soft highlights (Night), hold
        val modes = listOf(
            Triple("12 MP Photo", 3, false), Triple("12 MP Photo, lens crop (+2 frames)", 5, false),
            Triple("Rich", 4, false), Triple("Night", 8, true), Triple("Night HDR", 8, true),
        )
        for ((name, n, soft) in modes) for ((how, sh) in listOf("still" to still, "handheld" to hand)) {
            val fs = stackFiles("$name-$how".replace(' ', '_'), n, sh)
            val (merged, _) = RawMerge.merge(fs)
            fs.forEach { it.delete() }
            check("RAW stack: $name, $how", render(RawStackDeveloper.developer(merged, softHighlights = soft)))
            if (name == "12 MP Photo") check("RAW stack: $name, $how, highlight hold", render(RawStackDeveloper.developer(merged, softHighlights = false, holdHighlights = true)))
        }
    }

    @Test fun superResEveryScaleAndHand() = runBlocking {
        val rnd = Random(7)
        val hands = mapOf(
            "hand still" to List(8) { 0.0 to 0.0 },
            "moved by whole blocks" to List(8) { i -> if (i == 0) 0.0 to 0.0 else (2.0 * (i % 3 - 1)) to (2.0 * (i % 2)) },
            "moved by fractions" to List(8) { i -> if (i == 0) 0.0 to 0.0 else rnd.nextDouble(-3.0, 3.0) to rnd.nextDouble(-3.0, 3.0) },
        )
        for ((label, scale) in listOf("25 MP (1.41x)" to 1.4142f, "50 MP / lens crop (2x)" to 2f)) for ((hand, shifts) in hands) {
            val frames = shifts.mapIndexed { i, (dx, dy) -> frame(dx, dy, seed = 200 + i) }
            val mosaic = RawSuperRes.mergeFrames(frames.size, { frames[it] }, scale)
            val big = scale > 1.9f
            check("Super-res $label, $hand", render(RawStackDeveloper.developer(mosaic, softHighlights = false, chroma = true, chromaRadius = if (big) 4 else 2)))
            if (big) check("Super-res $label, $hand, no colour clean-up (memory fallback)", render(RawStackDeveloper.developer(mosaic, softHighlights = false, chroma = false)))
            if (hand == "hand still") check("Super-res $label, $hand, highlight hold", render(RawStackDeveloper.developer(mosaic, softHighlights = false, holdHighlights = true, chromaRadius = if (big) 4 else 2)))
        }
    }

    @Test fun everyFilmRecipe() {
        for (recipe in RecipeLibrary.all) {
            // A fresh frame each time: the developer works in place.
            check("Film recipe: ${recipe.name}", render(RawDeveloper(frame(seed = 300), recipe, 1.0, null)))
        }
    }

    @Test fun everyLensStyleAndStop() {
        // A developed wall with a little noise, and a depth ramp so the blur varies across it.
        val pw = 512; val ph = 384
        val rnd = Random(400)
        val base = IntArray(pw * ph) { i ->
            val x = i % pw
            val v = (if (x < pw / 2) 96 else 170) + rnd.nextInt(-2, 3)
            (0xFF shl 24) or (v shl 16) or ((v - 3) shl 8) or (v - 6)
        }
        val depth = LensRenderer.DepthMap(FloatArray(64 * 48) { i -> 0.2f + 0.6f * (i / 64) / 47f }, 64, 48)
        val styles = LensStyle.ALL + LensStyle.plain(24.0)
        for (st in styles) for (f in st.apertures) {
            val px = base.copyOf()
            LensRenderer.render(px, pw, ph, depth, LensShot(st, f))
            check("Lens ${if (st.isPlain) "plain ring" else st.label} f/$f", px, pw, ph)
        }
    }

    @Test fun flashTone() {
        val pw = 512; val ph = 384
        val rnd = Random(500)
        val px = IntArray(pw * ph) { i -> val v = (if (i % pw < pw / 2) 70 else 150) + rnd.nextInt(-2, 3); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        FlashTone.apply(px)
        check("Flash tone", px, pw, ph)
    }
}
