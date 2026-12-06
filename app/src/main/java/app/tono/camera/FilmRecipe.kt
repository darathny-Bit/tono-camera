package app.tono.camera

import kotlin.math.roundToInt

/**
 * A film recipe: the same settings the community recipes for Fuji-style cameras list
 * (base, grain, colour chrome, white balance and shift, dynamic range, highlight, shadow,
 * colour, sharpness, clarity), applied with Tono's own original film bases ([FilmBase]).
 *
 * Pure Kotlin (no Android imports) so it can be parsed and tested on the JVM.
 */
data class FilmRecipe(
    val id: String,
    val name: String,
    val baseId: String = FilmBase.EVERYDAY.id,
    val grain: Grain = Grain.OFF,
    val grainSize: GrainSize = GrainSize.SMALL,
    val colourChrome: Strength = Strength.OFF,
    val chromeBlue: Strength = Strength.OFF,
    val whiteBalance: WhiteBalance = WhiteBalance.AUTO,
    /** Only used when [whiteBalance] is [WhiteBalance.KELVIN]. */
    val kelvin: Int = 5500,
    /** White balance shift, -9..+9 each. */
    val wbRed: Int = 0,
    val wbBlue: Int = 0,
    val dynamicRange: DynamicRange = DynamicRange.DR100,
    /** -2..+4 in half steps. */
    val highlight: Double = 0.0,
    /** -2..+4 in half steps. */
    val shadow: Double = 0.0,
    /** -4..+4. Ignored by mono bases. */
    val colour: Int = 0,
    /** -4..+4. */
    val sharpness: Int = 0,
    /** -5..+5. */
    val clarity: Int = 0,
    /** Mono toning, -9..+9: warm (+) / cool (-), and magenta (+) / green (-). */
    val monoWarm: Int = 0,
    val monoMagenta: Int = 0,
    /** Free text, e.g. who made the recipe. */
    val credit: String = "",
    val builtIn: Boolean = false,
) {
    enum class Grain(val label: String) { OFF("Off"), WEAK("Weak"), STRONG("Strong") }
    enum class GrainSize(val label: String) { SMALL("Small"), LARGE("Large") }
    enum class Strength(val label: String) { OFF("Off"), WEAK("Weak"), STRONG("Strong") }
    enum class DynamicRange(val label: String) { DR100("DR100"), DR200("DR200"), DR400("DR400") }

    enum class WhiteBalance(val label: String, val kelvin: Int?) {
        AUTO("Auto", null),
        AUTO_WHITE("Auto (white priority)", null),
        AUTO_AMBIENCE("Auto (ambience priority)", null),
        DAYLIGHT("Daylight", 5500),
        SHADE("Shade", 7500),
        FLUORESCENT_1("Fluorescent 1", 6300),
        FLUORESCENT_2("Fluorescent 2", 4500),
        FLUORESCENT_3("Fluorescent 3", 4000),
        INCANDESCENT("Incandescent", 3000),
        UNDERWATER("Underwater", 9000),
        KELVIN("Kelvin", null),
    }

    val base: FilmBase get() = FilmBase.byId(baseId)

    /** A short one-line summary for lists. */
    fun summary(): String = buildString {
        append(base.label)
        if (grain != Grain.OFF) append(" · grain ${grain.label.lowercase()}")
        append(" · ").append(wbLabel())
        if (!base.isMono && colour != 0) append(" · colour ${signed(colour.toDouble())}")
    }

    fun wbLabel(): String {
        val wb = if (whiteBalance == WhiteBalance.KELVIN) "${kelvin}K" else whiteBalance.label
        return if (wbRed == 0 && wbBlue == 0) wb else "$wb ${signed(wbRed.toDouble())}R ${signed(wbBlue.toDouble())}B"
    }

    /** Clamps every setting into the range the recipe format allows. */
    fun normalised(): FilmRecipe = copy(
        kelvin = kelvin.coerceIn(2500, 10000),
        wbRed = wbRed.coerceIn(-9, 9), wbBlue = wbBlue.coerceIn(-9, 9),
        highlight = halfStep(highlight).coerceIn(-2.0, 4.0),
        shadow = halfStep(shadow).coerceIn(-2.0, 4.0),
        colour = colour.coerceIn(-4, 4), sharpness = sharpness.coerceIn(-4, 4),
        clarity = clarity.coerceIn(-5, 5),
        monoWarm = monoWarm.coerceIn(-9, 9), monoMagenta = monoMagenta.coerceIn(-9, 9),
    )

    /** The recipe as plain text, in the same layout recipe sites use. [parse] reads it back. */
    fun toText(): String = buildString {
        appendLine("Name: $name")
        appendLine("Film base: ${base.label}")
        appendLine("Grain: ${if (grain == Grain.OFF) "Off" else "${grain.label}, ${grainSize.label}"}")
        appendLine("Colour chrome effect: ${colourChrome.label}")
        appendLine("Colour chrome blue: ${chromeBlue.label}")
        appendLine("White balance: ${wbLabel()}")
        appendLine("Dynamic range: ${dynamicRange.label}")
        appendLine("Highlight: ${signed(highlight)}")
        appendLine("Shadow: ${signed(shadow)}")
        if (base.isMono) appendLine("Toning: ${signed(monoWarm.toDouble())} warm, ${signed(monoMagenta.toDouble())} magenta")
        else appendLine("Colour: ${signed(colour.toDouble())}")
        appendLine("Sharpness: ${signed(sharpness.toDouble())}")
        appendLine("Clarity: ${signed(clarity.toDouble())}")
        if (credit.isNotBlank()) appendLine("Credit: $credit")
    }.trimEnd()

    companion object {
        fun signed(v: Double): String {
            val s = if (v == v.roundToInt().toDouble()) v.roundToInt().toString() else v.toString()
            return if (v > 0) "+$s" else s
        }

        private fun halfStep(v: Double) = (v * 2).roundToInt() / 2.0

        /**
         * Reads a recipe pasted from a recipe site or typed by hand, one "Setting: value" per line.
         * Names that recipe sites use for the camera's film simulations are read as the matching
         * Tono base ([FilmBase.fromRecipeName]). Settings it does not know (ISO, noise reduction,
         * exposure) are skipped. Returns the recipe and the lines it could not use.
         */
        fun parse(text: String, id: String, fallbackName: String = "Pasted recipe"): ParseResult {
            var r = FilmRecipe(id = id, name = fallbackName)
            val skipped = mutableListOf<String>()
            var sawBase = false
            for (raw in text.lines()) {
                val line = raw.trim().trimStart('-', '•', '*', ' ').trim()
                if (line.isEmpty()) continue
                val colon = line.indexOf(':')
                if (colon <= 0) {
                    if (r.name == fallbackName && line.length < 60 && !sawBase) r = r.copy(name = line)
                    continue
                }
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                val v = value.lowercase()
                when {
                    key == "name" || key == "title" || key == "recipe" -> r = r.copy(name = value)
                    key.startsWith("film") || key == "base" || key == "simulation" -> {
                        val base = FilmBase.fromRecipeName(value)
                        if (base != null) { r = r.copy(baseId = base.id); sawBase = true } else skipped += line
                    }
                    key.startsWith("grain") -> r = parseGrain(r, v)
                    key.contains("chrome") && (key.contains("blue") || key.contains("fx")) -> r = r.copy(chromeBlue = strength(v))
                    key.contains("chrome") -> r = r.copy(colourChrome = strength(v))
                    key.startsWith("white balance") || key == "wb" -> r = parseWb(r, value)
                    key.startsWith("dynamic range") || key == "dr" || key.startsWith("d range") -> r = r.copy(
                        dynamicRange = when {
                            "400" in v -> DynamicRange.DR400
                            "200" in v -> DynamicRange.DR200
                            else -> DynamicRange.DR100
                        }
                    )
                    key.startsWith("highlight") -> number(value)?.let { r = r.copy(highlight = it) } ?: run { skipped += line }
                    key.startsWith("shadow") -> number(value)?.let { r = r.copy(shadow = it) } ?: run { skipped += line }
                    key == "color" || key == "colour" || key == "saturation" ->
                        number(value)?.let { r = r.copy(colour = it.roundToInt()) } ?: run { skipped += line }
                    key.startsWith("sharp") -> number(value)?.let { r = r.copy(sharpness = it.roundToInt()) } ?: run { skipped += line }
                    key.startsWith("clarity") -> number(value)?.let { r = r.copy(clarity = it.roundToInt()) } ?: run { skipped += line }
                    key.startsWith("toning") || key.startsWith("monochromatic") -> r = parseToning(r, v)
                    key == "credit" || key == "by" || key == "author" -> r = r.copy(credit = value)
                    else -> skipped += line
                }
            }
            return ParseResult(r.normalised(), sawBase, skipped)
        }

        private fun strength(v: String) = when {
            "strong" in v -> Strength.STRONG
            "weak" in v -> Strength.WEAK
            else -> Strength.OFF
        }

        private fun parseGrain(r: FilmRecipe, v: String): FilmRecipe {
            val g = when {
                "strong" in v -> Grain.STRONG
                "weak" in v -> Grain.WEAK
                else -> Grain.OFF
            }
            val size = if ("large" in v) GrainSize.LARGE else GrainSize.SMALL
            return r.copy(grain = g, grainSize = size)
        }

        private val numberRe = Regex("""[+\-−–]?\s*\d+(?:\.\d+)?(?:\s*/\s*\d+)?""")

        /** First number in the text: "+2", "-1.5", "−0.5", "+1 (Medium-Hard)". */
        fun number(text: String): Double? {
            val m = numberRe.find(text) ?: return null
            val s = m.value.replace(" ", "").replace('−', '-').replace('–', '-')
            return s.toDoubleOrNull()
        }

        private val shiftRe = Regex("""([+\-−–]?\d+)\s*(red|r\b|blue|b\b)""", RegexOption.IGNORE_CASE)

        private fun parseWb(r: FilmRecipe, value: String): FilmRecipe {
            val v = value.lowercase()
            var out = r
            val k = Regex("""(\d{4,5})\s*k""").find(v)
            val wb = when {
                k != null -> WhiteBalance.KELVIN
                "white priority" in v -> WhiteBalance.AUTO_WHITE
                "ambience" in v || "ambiance" in v -> WhiteBalance.AUTO_AMBIENCE
                "auto" in v -> WhiteBalance.AUTO
                "daylight" in v || "fine" in v || "sunny" in v -> WhiteBalance.DAYLIGHT
                "shade" in v || "cloud" in v -> WhiteBalance.SHADE
                "fluorescent 1" in v || "fluorescent1" in v || "fl1" in v -> WhiteBalance.FLUORESCENT_1
                "fluorescent 2" in v || "fluorescent2" in v || "fl2" in v -> WhiteBalance.FLUORESCENT_2
                "fluorescent" in v -> WhiteBalance.FLUORESCENT_3
                "incandescent" in v || "tungsten" in v -> WhiteBalance.INCANDESCENT
                "underwater" in v -> WhiteBalance.UNDERWATER
                else -> WhiteBalance.AUTO
            }
            out = out.copy(whiteBalance = wb)
            if (k != null) out = out.copy(kelvin = k.groupValues[1].toInt())
            for (m in shiftRe.findAll(value)) {
                val n = m.groupValues[1].replace('−', '-').replace('–', '-').toInt()
                if (m.groupValues[2].lowercase().startsWith("r")) out = out.copy(wbRed = n) else out = out.copy(wbBlue = n)
            }
            return out
        }

        private fun parseToning(r: FilmRecipe, v: String): FilmRecipe {
            var out = r
            Regex("""(wc|warm)\s*([+\-−]?\d+)""").find(v)?.let { out = out.copy(monoWarm = number(it.groupValues[2])!!.roundToInt()) }
            Regex("""(mg|magenta)\s*([+\-−]?\d+)""").find(v)?.let { out = out.copy(monoMagenta = number(it.groupValues[2])!!.roundToInt()) }
            Regex("""([+\-−]?\d+)\s*(warm|wc)""").find(v)?.let { out = out.copy(monoWarm = number(it.groupValues[1])!!.roundToInt()) }
            Regex("""([+\-−]?\d+)\s*(magenta|mg)""").find(v)?.let { out = out.copy(monoMagenta = number(it.groupValues[1])!!.roundToInt()) }
            return out
        }
    }

    data class ParseResult(val recipe: FilmRecipe, val foundBase: Boolean, val skippedLines: List<String>)
}
