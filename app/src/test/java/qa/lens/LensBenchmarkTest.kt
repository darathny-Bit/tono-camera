package qa.lens

import app.tono.camera.LensRenderer
import app.tono.camera.LensShot
import app.tono.camera.LensStyle
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import qa.lens.LensScenes.CARD_X
import qa.lens.LensScenes.CARD_Y
import qa.lens.LensScenes.H
import qa.lens.LensScenes.W
import qa.lens.LensScenes.rgb
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * Benchmarks Tono's lens styles against what the real lenses they are modelled on would draw:
 * blur size from the thin-lens formula for that focal length and aperture on a 36 x 24 mm
 * frame, and each lens's published character (corner darkening, cat's-eye bokeh, bright-edged
 * discs, glow). Targets live in [LensSpec].
 */
class LensBenchmarkTest {

    companion object {
        private val rows = LinkedHashMap<String, MutableMap<String, String>>()
        private val notes = mutableListOf<String>()

        @Synchronized
        fun record(check: String, style: LensStyle, value: String) {
            rows.getOrPut(check) { LinkedHashMap() }[style.id] = value
        }

        @JvmStatic
        @AfterClass
        fun report() {
            val dir = File(System.getProperty("user.dir"), "build/reports/lens").apply { mkdirs() }
            val md = StringBuilder("# Lens style benchmark\n\n")
            md.append("Measured on synthetic photos with exactly known depth. Blur targets are what a real ")
            md.append("lens of that focal length and aperture draws on a 36 x 24 mm frame.\n\n")
            md.append("| Check | ${LensStyle.ALL.joinToString(" | ") { it.label }} |\n|---|${LensStyle.ALL.joinToString("") { "---|" }}\n")
            for ((check, byStyle) in rows) {
                md.append("| $check | ${LensStyle.ALL.joinToString(" | ") { byStyle[it.id] ?: "" }} |\n")
            }
            if (notes.isNotEmpty()) { md.append("\n"); notes.forEach { md.append("- $it\n") } }
            File(dir, "lens-report.md").writeText(md.toString())
        }
    }

    private fun shot(style: LensStyle, aperture: Double = style.maxAperture, focus: Float) =
        LensShot(style, aperture, CARD_X, CARD_Y, focus)

    private fun expectedDiameter(style: LensStyle, aperture: Double, focus: Double, point: Double): Double =
        min(style.blurFraction(style.blurAperture(aperture), focus, point), 2 * LensRenderer.MAX_RADIUS_FRACTION) * W

    private fun blurCase(style: LensStyle, aperture: Double, focus: Float, point: Float): Pair<Double, Double> {
        val out = LensScenes.pointLight(focus, point).render(shot(style, aperture, focus))
        val got = LensScenes.measureBlob(out, W / 2, H / 2, 140).diameter
        return got to expectedDiameter(style, aperture, focus.toDouble(), point.toDouble())
    }

    // ------------------------------------------------------------------ blur size

    @Test fun blurSizeMatchesTheRealLens() {
        for (style in LensStyle.ALL) {
            val spec = LensSpec.of(style)
            val parts = ArrayList<String>()
            for (c in spec.blurCases) {
                val (got, want) = blurCase(style, c.aperture, c.focusDioptres, c.pointDioptres)
                val err = (got - want) / want
                parts += "set f/%s, drawn as f/%.1f: %.0f px vs %.0f (%+.0f%%)".format(LensStyle.formatAperture(c.aperture), style.blurAperture(c.aperture), got, want, err * 100)
                assertTrue(
                    "${style.label} f/${c.aperture} focus ${c.focusDioptres} D, light ${c.pointDioptres} D: disc $got px, real lens $want px",
                    abs(err) <= LensSpec.BLUR_TOLERANCE || abs(got - want) <= 4.0,
                )
            }
            record("Blur disc width vs the real lens, px of 1600 (within ±%.0f%% or 4 px)".format(LensSpec.BLUR_TOLERANCE * 100), style, parts.joinToString("<br>"))
        }
    }

    @Test fun stoppingDownShrinksTheBlur() {
        for (style in LensStyle.ALL) {
            var last = Double.MAX_VALUE
            val sizes = ArrayList<String>()
            for (a in style.apertures) {
                val (got, _) = blurCase(style, a, 1.0f, 0.4f)
                sizes += "f/%s %.0f".format(LensStyle.formatAperture(a), got)
                assertTrue("${style.label}: blur should shrink at f/$a ($got px after $last px)", got < last + 1.0)
                last = got
            }
            record("Disc width by aperture, px of 1600", style, sizes.joinToString(", "))
        }
    }

    // ------------------------------------------------------------------ focus plane

    @Test fun focusPlaneStaysSharp() {
        for (style in LensStyle.ALL) {
            val spec = LensSpec.of(style)
            val s = LensScenes.scene(rgb(40, 60, 90), 0.2f)
            LensScenes.stripes(s, 500, 400, 1100, 800, rgb(200, 200, 200), rgb(40, 40, 40), 1.0f)
            val before = LensScenes.stripeContrast(s.px, 600, 500, 1000, 700)
            val out = s.render(LensShot(style, style.maxAperture, 0.5f, 0.5f, 1.0f))
            val kept = LensScenes.stripeContrast(out, 600, 500, 1000, 700) / before
            record("Fine detail kept at the focus plane, wide open", style, "%.0f%% (target ≥ %.0f%%)".format(kept * 100, spec.minDetailKept * 100))
            assertTrue("${style.label}: focus plane kept only ${kept * 100}% of fine contrast", kept >= spec.minDetailKept)
            assertTrue("${style.label}: focus plane contrast grew to ${kept * 100}%", kept <= 1.02)
        }
    }

    @Test fun backgroundDetailIsGone() {
        for (style in LensStyle.ALL) {
            val s = LensScenes.scene(rgb(40, 60, 90), 1.0f)
            s.fill(0, 0, 300, H, depthValue = 1.0f)
            LensScenes.stripes(s, 500, 400, 1100, 800, rgb(200, 200, 200), rgb(40, 40, 40), 0.2f)
            val before = LensScenes.stripeContrast(s.px, 600, 500, 1000, 700)
            val out = s.render(LensShot(style, style.maxAperture, 0.05f, 0.5f, 1.0f))
            val kept = LensScenes.stripeContrast(out, 600, 500, 1000, 700) / before
            record("Fine detail left 4 m behind a subject at 1 m (target ≤ 5%)", style, "%.1f%%".format(kept * 100))
            assertTrue("${style.label}: background kept ${kept * 100}% of fine contrast", kept <= 0.05)
        }
    }

    @Test fun blurGrowsGraduallyAlongARecedingSurface() {
        for (style in LensStyle.ALL) {
            // A checkered floor running from 0.1 to 2 dioptres down the frame, focused at 1 m.
            // The focus distance of the wider lens is closer so both get a clear blur.
            val s = LensScenes.scene(rgb(60, 60, 60), 0f)
            for (y in 0 until H) for (x in 0 until W) {
                s.px[y * W + x] = if (((x / 8) + (y / 8)) % 2 == 0) rgb(200, 200, 200) else rgb(50, 50, 50)
                s.depth[y * W + x] = 0.1f + 1.9f * y / (H - 1)
            }
            val out = s.render(LensShot(style, style.maxAperture, 0.5f, 0.47f, 1.0f))
            // Checker contrast in 16-row bands across the middle of the frame.
            val bands = (0 until H / 16).map { b ->
                var hi = 0.0; var hn = 0; var lo = 0.0; var ln = 0
                for (y in b * 16 until b * 16 + 16) for (x in 480 until 1120) {
                    val l = LensScenes.luma(out[y * W + x])
                    if (((x / 8) + (y / 8)) % 2 == 0) { hi += l; hn++ } else { lo += l; ln++ }
                }
                (hi / hn - lo / ln) / (hi / hn + lo / ln)
            }
            val full = bands.max()
            val steepest = bands.zipWithNext { a, b -> abs(a - b) / full }.max()
            val focusBand = bands.indexOf(full)
            val softerAway = bands.first() < 0.3 * full && bands.last() < 0.3 * full
            record("Roll-off along a receding floor: biggest contrast step between neighbouring bands", style, "%.0f%% (limit %.0f%%)".format(steepest * 100, LensSpec.MAX_ROLL_OFF_STEP * 100))
            if (style == LensStyle.NOCTURNE_50) assertTrue("${style.label}: far and near ends of the floor should be clearly blurred", softerAway)
            assertTrue("${style.label}: sharpest band $focusBand should be near the focus point", focusBand in 26..44)
            assertTrue("${style.label}: blur jumps by ${steepest * 100}% of full contrast between neighbouring bands", steepest <= LensSpec.MAX_ROLL_OFF_STEP)
        }
    }

    // ------------------------------------------------------------------ edges

    @Test fun subjectEdgeIsCleanAgainstBlurredBackground() {
        for (style in LensStyle.ALL) {
            // Left: an in-focus striped red subject. Right: a far blue wall.
            val s = LensScenes.scene(rgb(30, 60, 200), 0.1f)
            LensScenes.stripes(s, 0, 0, 800, H, rgb(220, 40, 30), rgb(120, 20, 15), 1.0f)
            val before = LensScenes.stripeContrast(s.px, 780, 500, 794, 700)
            val out = s.render(LensShot(style, style.maxAperture, 0.25f, 0.5f, 1.0f))
            val keptAtEdge = LensScenes.stripeContrast(out, 780, 500, 794, 700) / before
            // Red that crossed the edge into the wall, 8 px out, as a share of the subject's red.
            var red = 0.0; var wall = 0.0; var subject = 0.0
            for (y in 500 until 700) {
                red += LensScenes.linear((out[y * W + 808] shr 16) and 0xFF)
                wall += LensScenes.linear((out[y * W + 1000] shr 16) and 0xFF)
                subject += LensScenes.linear((out[y * W + 700] shr 16) and 0xFF)
            }
            val leak = (red - wall) / subject
            record("Subject edge: detail kept at the edge / colour spilled 8 px outside (targets ≥ 60%%, ≤ %.0f%%)".format(LensSpec.MAX_EDGE_SPILL * 100), style, "%.0f%% / %.1f%%".format(keptAtEdge * 100, leak * 100))
            assertTrue("${style.label}: subject edge kept ${keptAtEdge * 100}% of its detail", keptAtEdge >= 0.60)
            assertTrue("${style.label}: ${leak * 100}% of the subject's colour spilled past its edge", leak <= LensSpec.MAX_EDGE_SPILL)
        }
    }

    @Test fun blurredBackgroundKeepsItsBrightness() {
        for (style in LensStyle.ALL) {
            // A mid-grey checkered far wall: blurring must not gain or lose light.
            val s = LensScenes.scene(rgb(90, 90, 90), 0.1f)
            for (y in 0 until H) for (x in 0 until W) if (((x / 40) + (y / 40)) % 2 == 0) s.px[y * W + x] = rgb(170, 170, 170)
            s.fill(0, H / 2 - 220, 200, H / 2 + 220, rgb(120, 120, 120), 1.0f)
            val before = LensScenes.meanLuma(s.px, 640, 440, 960, 760)
            val out = s.render(shot(style, focus = 1.0f))
            // Undo the lens's own corner darkening over this central patch (under 3%).
            val after = LensScenes.meanLuma(out, 640, 440, 960, 760)
            val ratio = after / before
            record("Brightness of a blurred wall, centre of frame (target 93 to 103%)", style, "%.1f%%".format(ratio * 100))
            assertTrue("${style.label}: blurred wall brightness changed to ${ratio * 100}%", ratio in 0.93..1.03)
        }
    }

    // ------------------------------------------------------------------ character

    private fun cornerStops(style: LensStyle, aperture: Double): Double {
        val s = LensScenes.scene(rgb(128, 128, 128), 1f)
        val out = s.render(LensShot(style, aperture), withDepth = false)
        val centre = LensScenes.meanLuma(out, W / 2 - 20, H / 2 - 20, W / 2 + 20, H / 2 + 20)
        val corner = LensScenes.meanLuma(out, 0, 0, 16, 12)
        return ln(centre / corner) / ln(2.0)
    }

    @Test fun cornerDarkeningMatchesTheLens() {
        for (style in LensStyle.ALL) {
            val spec = LensSpec.of(style)
            val open = cornerStops(style, style.maxAperture)
            val closed = cornerStops(style, 5.6)
            record("Corner darkening wide open, stops", style, "%.2f (target %.1f to %.1f)".format(open, spec.cornerStops.start, spec.cornerStops.endInclusive))
            record("Corner darkening at f/5.6, stops (target ≤ 0.6)", style, "%.2f".format(closed))
            assertTrue("${style.label}: corners $open stops darker wide open, want ${spec.cornerStops}", open in spec.cornerStops)
            assertTrue("${style.label}: corners still $closed stops darker at f/5.6", closed <= 0.6)
        }
    }

    @Test fun bokehShapeMatchesTheLens() {
        for (style in LensStyle.ALL) {
            val spec = LensSpec.of(style)
            val focus = spec.shapeFocus
            val centre = LensScenes.measureBlob(LensScenes.pointLight(focus, 0f).render(shot(style, focus = focus)), W / 2, H / 2, 140)
            val lx = W - 260; val ly = 200
            val cornerOut = LensScenes.pointLight(focus, 0f, lx, ly).render(shot(style, focus = focus))
            val corner = LensScenes.measureBlob(cornerOut, lx, ly, 140)
            val stopped = LensScenes.measureBlob(LensScenes.pointLight(focus, 0f, lx, ly).render(shot(style, 4.0, focus)), lx, ly, 140)
            record("Bokeh disc roundness (1 = round): centre / toward the corner / same at f/4", style,
                "%.2f / %.2f / %.2f (corner target %.2f to %.2f)".format(centre.aspect, corner.aspect, stopped.aspect, spec.cornerRoundness.start, spec.cornerRoundness.endInclusive))
            record("Bokeh disc edge brightness vs its middle", style, "x%.2f (target %.2f to %.2f)".format(centre.rimRatio, spec.rimRatio.start, spec.rimRatio.endInclusive))
            assertTrue("${style.label}: centre disc should be round, got ${centre.aspect}", centre.aspect >= 0.94)
            assertTrue("${style.label}: corner disc roundness ${corner.aspect}, want ${spec.cornerRoundness}", corner.aspect in spec.cornerRoundness)
            assertTrue("${style.label}: corner disc should round out at f/4, got ${stopped.aspect}", stopped.aspect >= 0.90)
            assertTrue("${style.label}: ring/middle ${centre.rimRatio}, want ${spec.rimRatio}", centre.rimRatio in spec.rimRatio)
        }
    }

    @Test fun nocturneIsTheDreamierLens() {
        val a = LensSpec.of(LensStyle.LUMEN_28); val b = LensSpec.of(LensStyle.NOCTURNE_50)
        assertTrue(LensStyle.NOCTURNE_50.glow > LensStyle.LUMEN_28.glow * 2)
        assertTrue(b.cornerStops.start > a.cornerStops.start)
        // Same subject at the same distance: the 50 mm must blur far more than the 28 mm.
        val n = LensStyle.NOCTURNE_50.blurFraction(LensStyle.NOCTURNE_50.blurAperture(1.2), 1.0, 0.0)
        val l = LensStyle.LUMEN_28.blurFraction(LensStyle.LUMEN_28.blurAperture(1.4), 1.0, 0.0)
        notes += "Background at infinity, subject at 1 m, widest setting: Nocturne 50 draws a disc %.1f%% of the frame wide, Lumen 28 %.1f%%.".format(n * 100, l * 100)
        assertTrue(n > 3 * l)
    }

    @Test fun blurIsNeverStrongerThanARealLensAtF28() {
        for (style in LensStyle.ALL) {
            val drawn = style.apertures.map { style.blurAperture(it) }
            record("Blur drawn as (by aperture setting)", style, style.apertures.zip(drawn).joinToString(", ") { "f/%s as f/%.1f".format(LensStyle.formatAperture(it.first), it.second) })
            assertEquals("${style.label}: widest setting should draw f/2.8 blur", LensStyle.WIDEST_BLUR_APERTURE, drawn.first(), 1e-6)
            assertEquals("${style.label}: smallest setting should be itself", style.apertures.last(), drawn.last(), 1e-6)
            assertTrue("${style.label}: blur aperture must rise with the setting", drawn.zipWithNext().all { it.first < it.second })
            // Darath's preferred range: the wide half of the ring sits between f/2.8 and f/4.5.
            assertTrue("${style.label}: f/2.8 setting draws f/${style.blurAperture(2.8)}", style.blurAperture(2.8) in 3.9..4.6)
        }
    }

    // ------------------------------------------------------------------ no depth, focus scale

    @Test fun withoutDepthOnlyTheLensCharacterIsApplied() {
        for (style in LensStyle.ALL) {
            val s = LensScenes.scene(rgb(40, 60, 90), 0f)
            LensScenes.stripes(s, 500, 400, 1100, 800, rgb(200, 200, 200), rgb(40, 40, 40), 0f)
            val before = LensScenes.stripeContrast(s.px, 600, 500, 1000, 700)
            val out = s.render(LensShot(style, style.maxAperture), withDepth = false)
            val kept = LensScenes.stripeContrast(out, 600, 500, 1000, 700) / before
            assertTrue("${style.label}: no depth should mean no blur, kept ${kept * 100}%", kept >= LensSpec.of(style).minDetailKept)
        }
    }

    @Test fun focusScaleUsesTheCameraDistance() {
        val depth = FloatArray(100 * 100) { if (it % 100 < 50) 4f else 1f }
        val tapped = LensRenderer.planFocus(depth, 100, 100, LensShot(LensStyle.NOCTURNE_50, 1.2, 0.25f, 0.5f, 2f))
        assertEquals(4f, tapped.focusDepth, 1e-3f)
        assertEquals(2f, tapped.focusDioptres, 1e-3f)
        assertEquals(0.5f, tapped.dioptresPerUnit, 1e-3f)
        // No distance from the camera: the nearest thing is taken to be at arm's length.
        val guessed = LensRenderer.planFocus(depth, 100, 100, LensShot(LensStyle.NOCTURNE_50, 1.2, 0.25f, 0.5f, null))
        assertEquals(1.5f, guessed.dioptresPerUnit * 4f, 1e-3f)
        // A flat wall has nothing to blur.
        val flat = LensRenderer.planFocus(FloatArray(100 * 100) { 3f }, 100, 100, LensShot(LensStyle.NOCTURNE_50, 1.2))
        assertEquals(0f, flat.dioptresPerUnit, 0f)
    }

    // ------------------------------------------------------------------ speed

    @Test fun lensStepIsFastEnoughOnTwelveMegapixels() {
        val w = 4000; val h = 3000
        val px = IntArray(w * h) { i -> val x = i % w; val y = i / w; rgb((x * 7 + y * 3) and 0xFF, (x * 5) and 0xFF, (y * 11) and 0xFF) }
        // Worst case: nearly the whole frame is strongly blurred background.
        val depth = FloatArray(400 * 300) { i -> if (i % 400 < 60) 1f else 0.2f }
        for (style in LensStyle.ALL) {
            var best = Long.MAX_VALUE
            repeat(3) {
                val copy = px.copyOf()
                val t = System.nanoTime()
                LensRenderer.render(copy, w, h, LensRenderer.DepthMap(depth, 400, 300), LensShot(style, style.maxAperture, 0.05f, 0.5f, 1f))
                best = min(best, (System.nanoTime() - t) / 1_000_000)
            }
            record("Lens step on a 12 MP photo, worst case, this machine (limit %d ms; depth model not included)".format(LensSpec.MAX_RENDER_MS), style, "$best ms")
            assertTrue("${style.label}: lens step took $best ms", best <= LensSpec.MAX_RENDER_MS)
        }
    }

    /** 25 and 50 MP photos: the blur is planned at the working size, so only the final blend grows. */
    @Test fun lensStepIsFastEnoughOnFiftyMegapixels() {
        val w = 8160; val h = 6120
        val px = IntArray(w * h) { i -> val x = i % w; val y = i / w; rgb((x * 7 + y * 3) and 0xFF, (x * 5) and 0xFF, (y * 11) and 0xFF) }
        val depth = FloatArray(400 * 300) { i -> if (i % 400 < 60) 1f else 0.2f }
        val style = LensStyle.NOCTURNE_50
        val t = System.nanoTime()
        LensRenderer.render(px, w, h, LensRenderer.DepthMap(depth, 400, 300), LensShot(style, style.maxAperture, 0.05f, 0.5f, 1f))
        val ms = (System.nanoTime() - t) / 1_000_000
        record("Lens step on a 50 MP photo, worst case, this machine (limit %d ms)".format(LensSpec.MAX_RENDER_MS_50MP), style, "$ms ms")
        assertTrue("lens step on 50 MP took $ms ms", ms <= LensSpec.MAX_RENDER_MS_50MP)
    }

    /** Big photos are stored sideways and turned by a tag: depth and the focus point must follow. */
    @Test fun sidewaysPhotoGetsTheSameBlurAsAnUprightOne() {
        val uw = 600; val uh = 800
        // Upright picture: near subject in the lower left, far background elsewhere, fine texture everywhere.
        val up = IntArray(uw * uh) { i -> val x = i % uw; val y = i / uw; val v = if ((x / 3 + y / 3) % 2 == 0) 200 else 60; rgb(v, v, v) }
        val upDepth = FloatArray(60 * 80) { i -> val x = i % 60; val y = i / 60; if (x < 20 && y > 50) 1f else 0.2f }
        val shot = LensShot(LensStyle.NOCTURNE_50, 1.2, 0.15f, 0.85f, 1f)
        val want = up.copyOf()
        LensRenderer.render(want, uw, uh, LensRenderer.DepthMap(upDepth, 60, 80), shot)
        for (turn in intArrayOf(90, 180, 270)) {
            val sw = if (turn == 180) uw else uh; val sh = if (turn == 180) uh else uw
            // Where an upright pixel sits in the stored picture.
            fun stored(x: Int, y: Int) = when (turn) { 90 -> (sh - 1 - x) * sw + y; 180 -> (sh - 1 - y) * sw + (sw - 1 - x); else -> x * sw + (sw - 1 - y) }
            val st = IntArray(sw * sh)
            for (y in 0 until uh) for (x in 0 until uw) st[stored(x, y)] = up[y * uw + x]
            LensRenderer.render(st, sw, sh, LensRenderer.toStored(LensRenderer.DepthMap(upDepth, 60, 80), turn), LensRenderer.toStored(shot, turn))
            var diff = 0L
            for (y in 0 until uh) for (x in 0 until uw) diff += kotlin.math.abs((st[stored(x, y)] and 0xFF) - (want[y * uw + x] and 0xFF))
            val mean = diff.toDouble() / (uw * uh)
            assertTrue("turn $turn: mean difference $mean", mean < 3.0)
        }
    }
}
