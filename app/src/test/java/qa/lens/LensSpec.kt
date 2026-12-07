package qa.lens

import app.tono.camera.LensStyle

/**
 * What each lens style is measured against. Blur size has an exact target (the thin-lens
 * formula for the real focal length and aperture). The character targets are Tono's own
 * numbers, set from published measurements and reviews of fast rangefinder primes of each
 * type and of how the Leica LUX app draws its 28 mm f/1.4 and 50 mm f/1.2 styles.
 */
class LensSpec(
    val blurCases: List<BlurCase>,
    /** Corner darkening wide open, in stops at the very corner. */
    val cornerStops: ClosedFloatingPointRange<Double>,
    /** Short side / long side of a bokeh disc three quarters of the way to the corner, wide open (1 = round). */
    val cornerRoundness: ClosedFloatingPointRange<Double>,
    /** Brightness of a disc's outer ring relative to its middle: under 1 is a soft, quiet edge. */
    val rimRatio: ClosedFloatingPointRange<Double>,
    /** Share of 2-pixel detail contrast kept at the focus plane, wide open. */
    val minDetailKept: Double,
    /** Focus distance (dioptres) used for the bokeh shape checks, so the disc is big enough to measure. */
    val shapeFocus: Float,
) {
    class BlurCase(val aperture: Double, val focusDioptres: Float, val pointDioptres: Float)

    companion object {
        const val BLUR_TOLERANCE = 0.10
        const val MAX_EDGE_SPILL = 0.08
        /** Largest share of full contrast lost between two neighbouring 16-row bands of a receding floor. */
        const val MAX_ROLL_OFF_STEP = 0.36
        const val MAX_RENDER_MS = 6000L
        const val MAX_RENDER_MS_50MP = 15000L

        private val specs = mapOf(
            // Modern aspherical 28 mm f/1.4: crisp wide open, calm soft-edged discs.
            LensStyle.LUMEN_28.id to LensSpec(
                blurCases = listOf(
                    BlurCase(1.4, 2.0f, 0.5f),   // subject at 0.5 m, lights at 2 m
                    BlurCase(1.4, 3.0f, 0.0f),   // close-up at 0.33 m, lights far away
                    BlurCase(2.8, 3.0f, 0.0f),
                    BlurCase(5.6, 3.0f, 0.0f),
                ),
                cornerStops = 1.2..1.8, cornerRoundness = 0.88..1.0, rimRatio = 0.65..0.95, minDetailKept = 0.88, shapeFocus = 6.0f,
            ),
            // Classic 50 mm f/1.2: glow over a sharp core, heavy corner darkening; bokeh kept calm
            // and soft-edged at Darath's request (no bright rings, round discs).
            LensStyle.NOCTURNE_50.id to LensSpec(
                blurCases = listOf(
                    BlurCase(1.2, 1.0f, 0.5f),   // subject at 1 m, lights at 2 m
                    BlurCase(1.2, 0.5f, 0.0f),   // subject at 2 m, lights far away
                    BlurCase(2.8, 1.0f, 0.0f),
                    BlurCase(8.0, 1.0f, 0.0f),
                ),
                cornerStops = 1.9..2.5, cornerRoundness = 0.86..1.0, rimRatio = 0.65..0.95, minDetailKept = 0.70, shapeFocus = 2.0f,
            ),
        )

        fun of(style: LensStyle): LensSpec = specs.getValue(style.id)
    }
}
