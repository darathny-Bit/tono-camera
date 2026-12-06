package app.tono.camera

/**
 * Tono's own film bases: original approximations of the colour styles that film recipes are
 * built on, tuned from public descriptions and comparisons of how each style renders
 * (saturation, contrast, hue tendencies, shadow and highlight tints). No camera-maker LUTs,
 * profiles or names are used; [recipeNames] only lets Tono read recipes written for those cameras.
 *
 * Colour work happens in OKLab (hue angles below are OKLab hues: red ~29°, skin ~60°,
 * yellow ~110°, green ~145°, cyan ~195°, sky ~245°, blue ~264°, magenta ~330°).
 */
data class FilmBase(
    val id: String,
    val label: String,
    val description: String,
    /** Names recipe sites use for the matching camera setting, lower case. Parsing only. */
    val recipeNames: List<String>,
    // Tone (OKLab lightness)
    /** Power of the toe below mid grey: 1 = straight, more = deeper shadows. */
    val shadowContrast: Double = 1.0,
    /** Power of the shoulder above mid grey: 1 = straight, more = brighter, harder highlights. */
    val highlightContrast: Double = 1.0,
    val black: Double = 0.0,
    val white: Double = 1.0,
    /** Mid grey moves by this much (OKLab L); negative = a darker overall rendering. */
    val midShift: Double = 0.0,
    // Colour
    val saturation: Double = 1.0,
    val chromaKnee: Double = 0.32,
    val bands: List<HueBand> = emptyList(),
    /** OKLab a/b added in the shadows and highlights (split toning). */
    val shadowTint: Pair<Double, Double> = 0.0 to 0.0,
    val highlightTint: Pair<Double, Double> = 0.0 to 0.0,
    /** How much shadows gain (+) or lose (-) saturation relative to highlights. */
    val shadowSat: Double = 0.0,
    // Black and white
    val mono: MonoFilter? = null,
    val monoTint: Pair<Double, Double> = 0.0 to 0.0,
) {
    val isMono get() = mono != null

    /** Channel weights (linear RGB) used to make the grey image; a colour filter changes them. */
    enum class MonoFilter(val r: Double, val g: Double, val b: Double) {
        NONE(0.2126, 0.7152, 0.0722),
        YELLOW(0.30, 0.64, 0.06),
        RED(0.62, 0.37, 0.01),
        GREEN(0.16, 0.76, 0.08),
    }

    companion object {
        /** Neutral, general purpose slide film: a touch of extra red and yellow, calmer green and blue. */
        val EVERYDAY = FilmBase(
            "everyday", "Everyday Slide", "Neutral all-rounder with firm blacks and lively reds and yellows.",
            listOf("provia", "standard", "provia/standard", "std"),
            shadowContrast = 1.2, highlightContrast = 1.1, black = 0.03, white = 1.0, midShift = -0.02,
            saturation = 1.09,
            bands = listOf(
                HueBand(29.0, 28.0, 1.08, 0.0, 1.0),
                HueBand(95.0, 30.0, 1.10, -3.0, 1.0),
                HueBand(145.0, 32.0, 0.94, 0.0, 1.0),
                HueBand(255.0, 30.0, 0.98, 2.0, 0.99),
            ),
        )

        /** Very saturated, contrasty landscape slide film: deep greens and reds, bluer skies. */
        val BOLD = FilmBase(
            "bold", "Bold Slide", "Very rich colour and strong contrast for landscapes.",
            listOf("velvia", "vivid", "velvia/vivid"),
            shadowContrast = 1.4, highlightContrast = 1.2, black = 0.07, white = 1.0, midShift = -0.06,
            saturation = 1.34, chromaKnee = 0.34,
            bands = listOf(
                HueBand(29.0, 28.0, 1.06, 0.0, 0.98),
                HueBand(60.0, 22.0, 0.90, 0.0, 1.0),
                HueBand(145.0, 32.0, 1.08, 3.0, 0.95),
                HueBand(245.0, 28.0, 1.06, 2.0, 0.95),
            ),
        )

        /** Soft slide film: gentle contrast, flattering skin, slightly stronger blues and greens. */
        val SOFT = FilmBase(
            "soft", "Soft Slide", "Gentle contrast and flattering skin with clean blues and greens.",
            listOf("astia", "soft", "astia/soft"),
            shadowContrast = 1.3, highlightContrast = 1.1, black = 0.07, white = 0.99, midShift = -0.03,
            saturation = 1.06,
            bands = listOf(
                HueBand(60.0, 25.0, 0.95, 0.0, 1.01),
                HueBand(145.0, 32.0, 1.06, 0.0, 1.0),
                HueBand(255.0, 30.0, 1.06, 0.0, 1.0),
            ),
        )

        /** Documentary-style muted chrome: low saturation, dense shadows, cool shadows, cyan-leaning sky. */
        val MUTED_CHROME = FilmBase(
            "muted_chrome", "Muted Chrome", "Muted colour with deep, slightly cool shadows; calm and documentary.",
            listOf("classic chrome", "cc"),
            shadowContrast = 1.4, highlightContrast = 1.1, black = 0.07, white = 0.97, midShift = -0.04,
            saturation = 0.97, chromaKnee = 0.32,
            bands = listOf(
                HueBand(29.0, 28.0, 0.92, 4.0, 0.98),
                HueBand(60.0, 25.0, 1.06, 0.0, 1.0),
                HueBand(110.0, 30.0, 0.90, -6.0, 1.0),
                HueBand(145.0, 32.0, 0.82, -8.0, 0.98),
                HueBand(245.0, 30.0, 0.96, -10.0, 0.96),
                HueBand(330.0, 35.0, 0.80, 0.0, 1.0),
            ),
            shadowTint = -0.006 to -0.010,
            highlightTint = 0.003 to 0.006,
        )

        /** Faithful modern film: accurate colour, firm tone, deep blacks, calmer greens, clear blues. */
        val TRUE_COLOUR = FilmBase(
            "true_colour", "True Colour", "Faithful colour with firm tone and deep blacks.",
            listOf("reala ace", "reala", "reala ace/reala"),
            shadowContrast = 1.4, highlightContrast = 1.1, black = 0.07, white = 1.0, midShift = -0.04,
            saturation = 1.08,
            bands = listOf(
                HueBand(95.0, 28.0, 1.04, -3.0, 1.0),
                HueBand(145.0, 32.0, 0.94, 0.0, 1.0),
                HueBand(255.0, 30.0, 1.06, 0.0, 0.99),
            ),
        )

        /** Rich chrome: strong colour with weight in reds and blues and medium-high contrast. */
        val RICH_CHROME = FilmBase(
            "rich_chrome", "Rich Chrome", "Strong, emotional colour with weight in reds and blues.",
            listOf("forte chrome", "forte"),
            shadowContrast = 1.4, highlightContrast = 1.2, black = 0.07, white = 0.99, midShift = -0.05,
            saturation = 1.20, chromaKnee = 0.32,
            bands = listOf(
                HueBand(29.0, 28.0, 1.08, 2.0, 0.97),
                HueBand(60.0, 22.0, 0.92, 0.0, 1.0),
                HueBand(145.0, 32.0, 0.94, -4.0, 0.97),
                HueBand(255.0, 30.0, 1.08, 0.0, 0.96),
            ),
        )

        /** Portrait negative with a bit more snap: restrained colour, warm skin, tighter blacks. */
        val PORTRAIT_HI = FilmBase(
            "portrait_hi", "Portrait Contrast", "Restrained colour and warm skin with tighter blacks.",
            listOf("pro neg. hi", "pro neg hi", "pro negative hi", "proneg hi"),
            shadowContrast = 1.3, highlightContrast = 1.1, black = 0.07, white = 0.99, midShift = -0.03,
            saturation = 0.99,
            bands = listOf(
                HueBand(60.0, 25.0, 0.97, 2.0, 1.01),
                HueBand(145.0, 32.0, 0.92, 0.0, 1.0),
            ),
            highlightTint = 0.002 to 0.004,
        )

        /** Soft portrait negative: the flattest tone, gentle highlight roll-off, low saturation. */
        val PORTRAIT_SOFT = FilmBase(
            "portrait_soft", "Portrait Soft", "The flattest tone with gentle highlights and quiet colour.",
            listOf("pro neg. std", "pro neg std", "pro negative std", "proneg std"),
            shadowContrast = 1.0, highlightContrast = 1.0, black = 0.01, white = 0.99, midShift = 0.0,
            saturation = 0.95,
            bands = listOf(
                HueBand(60.0, 25.0, 0.96, 0.0, 1.01),
                HueBand(145.0, 32.0, 0.90, -2.0, 1.0),
            ),
        )

        /**
         * Consumer colour negative look: hard contrast, darker rendering, teal-green shadows and
         * warm-magenta highlights, olive greens, skies pushed toward magenta, reds toward orange.
         */
        val STREET_NEG = FilmBase(
            "street_neg", "Street Negative", "Hard contrast, teal shadows, warm highlights and olive greens.",
            listOf("classic neg.", "classic neg", "classic negative", "cn"),
            shadowContrast = 1.5, highlightContrast = 1.1, black = 0.07, white = 0.98, midShift = -0.06,
            saturation = 1.0, chromaKnee = 0.32,
            bands = listOf(
                HueBand(25.0, 16.0, 1.04, 5.0, 0.95),
                HueBand(110.0, 30.0, 1.06, -8.0, 1.0),
                HueBand(145.0, 32.0, 0.82, -12.0, 0.93),
                HueBand(195.0, 30.0, 0.90, 8.0, 0.95),
                HueBand(250.0, 30.0, 0.95, 10.0, 0.94),
            ),
            shadowTint = -0.016 to -0.008,
            highlightTint = 0.007 to 0.004,
        )

        /** Printed-photo look: amber highlights, richer shadows, warm, quieter greens and sky. */
        val AMBER_PRINT = FilmBase(
            "amber_print", "Amber Print", "Amber highlights and rich, opened-up shadows like an old print.",
            listOf("nostalgic neg.", "nostalgic neg", "nostalgic negative", "nn"),
            shadowContrast = 1.1, highlightContrast = 1.0, black = 0.02, white = 0.99, midShift = 0.0,
            saturation = 1.13, chromaKnee = 0.32,
            bands = listOf(
                HueBand(29.0, 28.0, 1.06, 4.0, 1.0),
                HueBand(70.0, 28.0, 1.06, 0.0, 1.0),
                HueBand(145.0, 32.0, 0.84, -6.0, 1.0),
                HueBand(245.0, 30.0, 0.86, 0.0, 1.0),
            ),
            shadowTint = 0.0 to 0.0,
            highlightTint = 0.004 to 0.018,
            shadowSat = 0.12,
        )

        /** Motion picture look: low saturation and very low contrast, soft shadows. */
        val CINEMA = FilmBase(
            "cinema", "Cinema", "Quiet colour and low contrast for a filmic, graded look.",
            listOf("eterna", "eterna/cinema", "cinema"),
            shadowContrast = 1.0, highlightContrast = 1.0, black = 0.02, white = 0.97, midShift = 0.0,
            saturation = 0.78, chromaKnee = 0.24,
            bands = listOf(
                HueBand(145.0, 32.0, 0.95, -4.0, 1.0),
                HueBand(195.0, 30.0, 1.05, 0.0, 1.0),
            ),
            shadowTint = -0.004 to -0.004,
        )

        /** Skipped-bleach look: nearly no colour, hard contrast, a little cool. */
        val SILVER_BLEACH = FilmBase(
            "silver_bleach", "Silver Bleach", "Hard, gritty contrast with almost no colour.",
            listOf("eterna bleach bypass", "bleach bypass", "eterna bb", "bb"),
            shadowContrast = 1.6, highlightContrast = 1.3, black = 0.07, white = 0.99, midShift = -0.04,
            saturation = 0.51, chromaKnee = 0.18,
            bands = listOf(HueBand(29.0, 30.0, 0.85, 0.0, 1.0), HueBand(60.0, 25.0, 0.80, 0.0, 1.0)),
            shadowTint = -0.003 to -0.006,
            highlightTint = 0.0 to -0.002,
        )

        private fun fineMono(id: String, label: String, names: List<String>, f: MonoFilter) = FilmBase(
            id, label, "Fine-grained black and white with rich tonality and deep shadows.", names,
            black = 0.01, white = 0.99, mono = f,
        )

        private fun plainMono(id: String, label: String, names: List<String>, f: MonoFilter) = FilmBase(
            id, label, "Plain, flatter black and white for shaping with highlight and shadow.", names,
            black = 0.03, white = 0.985, mono = f,
        )

        val FINE_MONO = fineMono("fine_mono", "Fine Mono", listOf("acros", "across"), MonoFilter.NONE)
        val FINE_MONO_YE = fineMono("fine_mono_ye", "Fine Mono + Yellow", listOf("acros+ye", "acros + ye", "acros ye", "acros yellow"), MonoFilter.YELLOW)
        val FINE_MONO_R = fineMono("fine_mono_r", "Fine Mono + Red", listOf("acros+r", "acros + r", "acros r", "acros red"), MonoFilter.RED)
        val FINE_MONO_G = fineMono("fine_mono_g", "Fine Mono + Green", listOf("acros+g", "acros + g", "acros g", "acros green"), MonoFilter.GREEN)
        val PLAIN_MONO = plainMono("plain_mono", "Plain Mono", listOf("monochrome", "mono", "b&w"), MonoFilter.NONE)
        val PLAIN_MONO_YE = plainMono("plain_mono_ye", "Plain Mono + Yellow", listOf("monochrome+ye", "monochrome + ye", "monochrome ye"), MonoFilter.YELLOW)
        val PLAIN_MONO_R = plainMono("plain_mono_r", "Plain Mono + Red", listOf("monochrome+r", "monochrome + r", "monochrome r"), MonoFilter.RED)
        val PLAIN_MONO_G = plainMono("plain_mono_g", "Plain Mono + Green", listOf("monochrome+g", "monochrome + g", "monochrome g"), MonoFilter.GREEN)
        val SEPIA = FilmBase(
            "sepia", "Sepia", "Warm brown-toned black and white.", listOf("sepia"),
            black = 0.03, white = 0.97, mono = MonoFilter.NONE, monoTint = 0.012 to 0.040,
        )

        val COLOUR = listOf(
            EVERYDAY, BOLD, SOFT, MUTED_CHROME, TRUE_COLOUR, RICH_CHROME, PORTRAIT_HI, PORTRAIT_SOFT,
            STREET_NEG, AMBER_PRINT, CINEMA, SILVER_BLEACH,
        )
        val MONO = listOf(
            FINE_MONO, FINE_MONO_YE, FINE_MONO_R, FINE_MONO_G,
            PLAIN_MONO, PLAIN_MONO_YE, PLAIN_MONO_R, PLAIN_MONO_G, SEPIA,
        )
        val ALL = COLOUR + MONO

        fun byId(id: String?): FilmBase = ALL.firstOrNull { it.id == id } ?: EVERYDAY

        /** Finds the base for a film name as written in a recipe, or one of Tono's own labels. */
        fun fromRecipeName(text: String): FilmBase? {
            val t = text.lowercase().replace('’', '\'').trim()
                .replace(Regex("""\s*\(.*\)$"""), "").trim()
            ALL.firstOrNull { it.label.lowercase() == t || it.id == t }?.let { return it }
            // Longest alias first, so "acros+r" wins over "acros" and "eterna bleach bypass" over "eterna".
            val all = ALL.flatMap { b -> b.recipeNames.map { it to b } }.sortedByDescending { it.first.length }
            all.firstOrNull { (n, _) -> t == n }?.let { return it.second }
            val compact = t.replace(" ", "")
            all.firstOrNull { (n, _) -> compact == n.replace(" ", "") }?.let { return it.second }
            return all.firstOrNull { (n, _) -> n.length >= 4 && t.contains(n) }?.second
        }
    }
}
