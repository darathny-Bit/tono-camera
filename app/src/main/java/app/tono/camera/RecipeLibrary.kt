package app.tono.camera

import app.tono.camera.FilmRecipe.DynamicRange.DR100
import app.tono.camera.FilmRecipe.DynamicRange.DR200
import app.tono.camera.FilmRecipe.DynamicRange.DR400
import app.tono.camera.FilmRecipe.Grain
import app.tono.camera.FilmRecipe.GrainSize
import app.tono.camera.FilmRecipe.Strength
import app.tono.camera.FilmRecipe.WhiteBalance

/**
 * A few popular public recipes, entered from their published settings, plus one plain starter
 * recipe per base. Tono's renaming of each is ours; the credit line names the original.
 * Settings Tono does not use (ISO, noise reduction, exposure) are left out.
 */
object RecipeLibrary {
    private const val FXW = "fujixweekly.com"

    val popular: List<FilmRecipe> = listOf(
        FilmRecipe(
            "pop_portrait160", "Warm Portrait 160", FilmBase.MUTED_CHROME.id,
            grain = Grain.WEAK, grainSize = GrainSize.SMALL,
            colourChrome = Strength.STRONG, chromeBlue = Strength.STRONG,
            whiteBalance = WhiteBalance.KELVIN, kelvin = 4900, wbRed = 4, wbBlue = -6,
            dynamicRange = DR400, highlight = -1.0, shadow = -2.0, colour = 0, sharpness = -2, clarity = -3,
            credit = "After the \"Kodak Portra 160\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_portrait400", "Warm Portrait 400", FilmBase.MUTED_CHROME.id,
            grain = Grain.STRONG, grainSize = GrainSize.SMALL,
            colourChrome = Strength.STRONG, chromeBlue = Strength.OFF,
            whiteBalance = WhiteBalance.KELVIN, kelvin = 5200, wbRed = 1, wbBlue = -6,
            dynamicRange = DR400, highlight = 0.0, shadow = -2.0, colour = 2, sharpness = -2, clarity = -2,
            credit = "After the \"Kodak Portra 400 v2\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_slide64", "Golden Slide 64", FilmBase.MUTED_CHROME.id,
            grain = Grain.WEAK, grainSize = GrainSize.SMALL,
            colourChrome = Strength.STRONG, chromeBlue = Strength.OFF,
            whiteBalance = WhiteBalance.DAYLIGHT, wbRed = 2, wbBlue = -5,
            dynamicRange = DR200, highlight = 0.0, shadow = 0.5, colour = 2, sharpness = 1, clarity = 3,
            credit = "After the \"Kodachrome 64\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_consumer400", "Everyday Print 400", FilmBase.MUTED_CHROME.id,
            grain = Grain.STRONG, grainSize = GrainSize.LARGE,
            colourChrome = Strength.WEAK, chromeBlue = Strength.OFF,
            whiteBalance = WhiteBalance.AUTO, wbRed = 1, wbBlue = -5,
            dynamicRange = DR100, highlight = 1.0, shadow = 1.0, colour = 4, sharpness = 0, clarity = 3,
            credit = "After the \"Kodak Ultramax 400\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_urban", "Urban Dreams", FilmBase.MUTED_CHROME.id,
            grain = Grain.STRONG, grainSize = GrainSize.LARGE,
            whiteBalance = WhiteBalance.AUTO, wbRed = 0, wbBlue = 2,
            dynamicRange = DR400, highlight = -1.0, shadow = 1.0, colour = 2, sharpness = -1, clarity = 2,
            credit = "After the \"Urban Dreams\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_reala", "Clean Negative 100", FilmBase.STREET_NEG.id,
            grain = Grain.WEAK, grainSize = GrainSize.SMALL,
            colourChrome = Strength.STRONG, chromeBlue = Strength.WEAK,
            whiteBalance = WhiteBalance.DAYLIGHT,
            dynamicRange = DR400, highlight = -1.0, shadow = -1.0, colour = 0, sharpness = -2, clarity = -3,
            credit = "After the \"Fujicolor Reala 100\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_magenta", "Magenta Negative", FilmBase.STREET_NEG.id,
            grain = Grain.STRONG, grainSize = GrainSize.LARGE,
            colourChrome = Strength.STRONG, chromeBlue = Strength.WEAK,
            whiteBalance = WhiteBalance.KELVIN, kelvin = 5100, wbRed = 4, wbBlue = 2,
            dynamicRange = DR400, highlight = -2.0, shadow = -1.0, colour = 0, sharpness = -2, clarity = -4,
            credit = "After the \"Magenta Negative\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_sunrise", "Atlantic Sunrise", FilmBase.EVERYDAY.id,
            colourChrome = Strength.STRONG, chromeBlue = Strength.WEAK,
            whiteBalance = WhiteBalance.DAYLIGHT, wbRed = 4, wbBlue = -2,
            dynamicRange = DR400, highlight = -1.0, shadow = -1.0, colour = 2, sharpness = 1, clarity = 0,
            credit = "After the \"Atlantic Sunrise\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_azure", "Azure Soft", FilmBase.SOFT.id,
            grain = Grain.WEAK, grainSize = GrainSize.SMALL,
            colourChrome = Strength.STRONG, chromeBlue = Strength.STRONG,
            whiteBalance = WhiteBalance.SHADE, wbRed = -2, wbBlue = -2,
            dynamicRange = DR400, highlight = -1.5, shadow = -1.0, colour = -2, sharpness = -2, clarity = 2,
            credit = "After the \"Astia Azure\" recipe, $FXW", builtIn = true,
        ),
        FilmRecipe(
            "pop_push3200", "Pushed Mono 3200", FilmBase.FINE_MONO.id,
            grain = Grain.STRONG, grainSize = GrainSize.LARGE,
            whiteBalance = WhiteBalance.KELVIN, kelvin = 5500, wbRed = 4, wbBlue = 7,
            dynamicRange = DR400, highlight = 1.0, shadow = 3.0, sharpness = 2, clarity = 1,
            monoWarm = -1, monoMagenta = -1,
            credit = "After the \"Kodak T-Max P3200\" recipe, $FXW", builtIn = true,
        ),
    )

    /** One plain recipe per base, so every base can be tried straight away. */
    val starters: List<FilmRecipe> = FilmBase.ALL.map { b ->
        FilmRecipe("base_${b.id}", b.label, b.id, builtIn = true, credit = "Tono base, default settings")
    }

    val all: List<FilmRecipe> get() = popular + starters
}
