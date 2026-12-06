package app.tono.camera

import kotlin.math.pow

/**
 * A simulated fast prime lens: framing, depth of field and rendering character. Pure Kotlin
 * (no Android imports) so the benchmark tests can run it on the JVM.
 *
 * The numbers are Tono's own, set from public measurements and reviews of fast rangefinder
 * primes of each type. Blur size follows the thin-lens formula for the stated focal length
 * and aperture on a 36 x 24 mm frame, so it is what such a lens would really draw.
 */
data class LensStyle(
    val id: String,
    val label: String,
    /** Focal length on a 36 x 24 mm frame; the main camera is cropped to this framing. */
    val focalMm: Double,
    /** Apertures offered, widest first. */
    val apertures: List<Double>,
    /** Corner darkening wide open, in stops, at the very corner of the frame. */
    val vignetteStops: Double,
    /** How far bokeh discs are clipped into "cat's eyes" at the corner, wide open (0 = round). */
    val catEye: Double,
    /** Brightness of the outer ring of a background bokeh disc relative to its middle, minus 1. */
    val rim: Double,
    /** Veiling glow around bright areas wide open (spherical aberration), as a mix fraction. */
    val glow: Double,
    /** Extra softness toward the corners wide open, as a blur radius fraction of the long side. */
    val cornerSoftness: Double,
    /** Warm (+) or cool (-) cast of the glass. */
    val warmth: Double,
    /** How much brighter than paper white a clipped highlight is assumed to be, for bokeh balls. */
    val highlightGain: Double,
) {
    val maxAperture: Double get() = apertures.first()

    fun label(aperture: Double): String = "${focalMm.toInt()} · f/${formatAperture(aperture)}"

    /** 1 wide open, falling toward 0 as the lens is stopped down. */
    fun openness(aperture: Double, power: Double = 2.0): Double =
        (maxAperture / aperture).coerceIn(0.0, 1.0).pow(power)

    /**
     * Blur circle diameter as a fraction of the frame's long side, for a point at
     * [pointDiopters] (1 / metres) when focused at [focusDiopters].
     */
    fun blurFraction(aperture: Double, focusDiopters: Double, pointDiopters: Double): Double =
        focalMm * focalMm / (aperture * FRAME_LONG_MM * 1000.0) * kotlin.math.abs(focusDiopters - pointDiopters)

    companion object {
        const val FRAME_LONG_MM = 36.0

        /**
         * Wide, fast and modern: a 28 mm f/1.4 aspherical. Crisp and contrasty from wide open,
         * smooth even bokeh discs, moderate corner darkening, neutral colour.
         */
        val LUMEN_28 = LensStyle(
            id = "lumen28", label = "Lumen 28",
            focalMm = 28.0, apertures = listOf(1.4, 2.0, 2.8, 4.0, 5.6, 8.0),
            vignetteStops = 1.5, catEye = 0.5, rim = 0.05, glow = 0.025,
            cornerSoftness = 0.0006, warmth = 0.0, highlightGain = 2.0,
        )

        /**
         * A 50 mm f/1.2 of the classic kind: paper-thin focus, a soft glow over a sharp core wide
         * open, bright-edged bokeh that swirls into cat's eyes toward the corners, heavy corner
         * darkening and a slightly warm cast. Cleans up as it is stopped down.
         */
        val NOCTURNE_50 = LensStyle(
            id = "nocturne50", label = "Nocturne 50",
            focalMm = 50.0, apertures = listOf(1.2, 1.4, 2.0, 2.8, 4.0, 5.6, 8.0),
            vignetteStops = 2.2, catEye = 0.85, rim = 0.6, glow = 0.10,
            cornerSoftness = 0.0018, warmth = 0.02, highlightGain = 3.0,
        )

        val ALL = listOf(LUMEN_28, NOCTURNE_50)

        fun byId(id: String?): LensStyle? = ALL.firstOrNull { it.id == id }

        fun formatAperture(a: Double): String =
            if (a == a.toInt().toDouble()) a.toInt().toString() else a.toString()
    }
}

/** Everything the renderer needs to know about one photo taken through a [LensStyle]. */
data class LensShot(
    val style: LensStyle,
    val aperture: Double,
    /** Where the photographer focused, 0..1 across and down the upright photo; null = let Tono pick. */
    val focusX: Float? = null,
    val focusY: Float? = null,
    /** The camera's focus distance in dioptres (1 / metres), if it reported one. */
    val focusDiopters: Float? = null,
)
