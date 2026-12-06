package app.tono.camera

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import kotlin.math.roundToInt

/**
 * The film recipe screens: pick a recipe, make or edit one setting by setting, or paste one
 * copied from a recipe site.
 */
class RecipeSheet(
    private val context: Context,
    private val store: RecipeStore,
    /** Whether this camera can shoot RAW, and why not if it can't (shown under the switch). */
    private val rawNote: String?,
    private val onRawChanged: () -> Unit,
    private val onUse: (FilmRecipe) -> Unit,
) {

    private val fg = 0xFFFFFFFF.toInt()
    private val dim = 0xB3FFFFFF.toInt()
    private val accent = 0xFFF2C879.toInt()

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).roundToInt()

    // ------------------------------------------------------------------ picker

    fun showPicker() {
        val current = store.current().id
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(8)) }
        val dialog = AlertDialog.Builder(context)
            .setTitle("Film recipes")
            .setView(ScrollView(context).apply { addView(list) })
            .setPositiveButton("New") { _, _ -> showEditor(FilmRecipe(store.newId(), "My recipe"), isNew = true) }
            .setNeutralButton("Paste recipe") { _, _ -> showPaste() }
            .setNegativeButton("Close", null)
            .create()

        fun section(title: String, recipes: List<FilmRecipe>) {
            if (recipes.isEmpty()) return
            list.addView(TextView(context).apply {
                text = title.uppercase(); textSize = 12f; setTextColor(accent); letterSpacing = 0.08f
                setPadding(dp(12), dp(14), dp(12), dp(4))
            })
            for (r in recipes) list.addView(row(r, r.id == current) {
                store.setCurrent(r); onUse(r); dialog.dismiss()
            }.apply {
                setOnLongClickListener { dialog.dismiss(); showActions(r); true }
            })
        }
        fun toggle(label: String, note: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            list.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(4), dp(2))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply { text = label; textSize = 15f; setTextColor(fg) })
                    addView(TextView(context).apply { text = note; textSize = 12f; setTextColor(dim) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(androidx.appcompat.widget.SwitchCompat(context).apply {
                    isChecked = get()
                    setOnCheckedChangeListener { _, on -> set(on); onRawChanged() }
                })
            })
        }
        toggle(
            "Develop from RAW",
            rawNote ?: "Real white balance and highlight recovery, like a film camera. Saving takes a little longer.",
            { store.rawEnabled }, { store.rawEnabled = it },
        )
        toggle("Keep RAW files", "Also save the DNG to your gallery", { store.keepDng }, { store.keepDng = it })
        section("Your recipes", store.userRecipes())
        section("Popular recipes", RecipeLibrary.popular)
        section("Film bases", RecipeLibrary.starters)
        list.addView(TextView(context).apply {
            text = "Tap to use. Press and hold to edit, copy or delete."
            textSize = 12f; setTextColor(dim); setPadding(dp(12), dp(12), dp(12), 0)
        })
        dialog.show()
    }

    private fun row(r: FilmRecipe, selected: Boolean, onClick: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            addView(TextView(context).apply {
                text = if (selected) "● ${r.name}" else r.name
                textSize = 16f; setTextColor(if (selected) accent else fg)
            })
            addView(TextView(context).apply { text = r.summary(); textSize = 12f; setTextColor(dim) })
            setOnClickListener { onClick() }
        }

    private fun showActions(r: FilmRecipe) {
        val items = mutableListOf("Edit" + if (r.builtIn) " a copy" else "", "Copy recipe text")
        if (!r.builtIn) items += "Delete"
        AlertDialog.Builder(context)
            .setTitle(r.name)
            .setItems(items.toTypedArray()) { _, i ->
                when (items[i]) {
                    "Copy recipe text" -> {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText(r.name, r.toText()))
                        Toast.makeText(context, "Recipe copied", Toast.LENGTH_SHORT).show()
                    }
                    "Delete" -> { store.delete(r); showPicker() }
                    else -> if (r.builtIn) showEditor(r.copy(id = store.newId(), name = r.name + " (mine)", builtIn = false), isNew = true)
                    else showEditor(r, isNew = false)
                }
            }
            .show()
    }

    // ------------------------------------------------------------------ paste

    private fun showPaste() {
        val input = EditText(context).apply {
            hint = "Paste a recipe, one setting per line:\nFilm Simulation: Classic Chrome\nWhite Balance: 5200K, +1 Red & -6 Blue\nHighlight: -1 …"
            minLines = 8; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(fg); setHintTextColor(0x66FFFFFF)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.let { if (it.contains(':')) setText(it) }
        }
        AlertDialog.Builder(context)
            .setTitle("Paste recipe")
            .setView(LinearLayout(context).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("Read") { _, _ ->
                val res = FilmRecipe.parse(input.text.toString(), store.newId())
                if (!res.foundBase) Toast.makeText(context, "No film simulation line found: starting from ${res.recipe.base.label}", Toast.LENGTH_LONG).show()
                else if (res.skippedLines.isNotEmpty()) Toast.makeText(context, "Skipped: " + res.skippedLines.joinToString("; ") { it.substringBefore(':') }, Toast.LENGTH_LONG).show()
                showEditor(res.recipe, isNew = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ editor

    private fun showEditor(start: FilmRecipe, isNew: Boolean) {
        var r = start
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(8)) }
        val name = EditText(context).apply {
            setText(r.name); setTextColor(fg); textSize = 18f; setSingleLine()
        }
        body.addView(name)

        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        body.addView(rows)

        fun rebuild() {
            rows.removeAllViews()
            fun stepper(label: String, value: String, minus: () -> Unit, plus: () -> Unit) {
                rows.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(2))
                    addView(TextView(context).apply { text = label; textSize = 14f; setTextColor(dim) }, LinearLayout.LayoutParams(0, -2, 1f))
                    fun btn(t: String, f: () -> Unit) = TextView(context).apply {
                        text = t; textSize = 20f; setTextColor(accent); gravity = Gravity.CENTER
                        setPadding(dp(14), dp(4), dp(14), dp(4)); isClickable = true
                        setOnClickListener { f(); r = r.normalised(); rebuild() }
                    }
                    addView(btn("‹", minus))
                    addView(TextView(context).apply {
                        text = value; textSize = 14f; setTextColor(fg); gravity = Gravity.CENTER
                        typeface = Typeface.DEFAULT_BOLD
                    }, LinearLayout.LayoutParams(dp(132), -2))
                    addView(btn("›", plus))
                })
            }
            fun <T> cycle(values: List<T>, cur: T, d: Int): T = values[(values.indexOf(cur) + d + values.size) % values.size]
            val s = FilmRecipe.Companion::signed

            stepper("Film base", r.base.label, { r = r.copy(baseId = cycle(FilmBase.ALL, r.base, -1).id) }, { r = r.copy(baseId = cycle(FilmBase.ALL, r.base, 1).id) })
            val grains = listOf("Off") + listOf(FilmRecipe.Grain.WEAK, FilmRecipe.Grain.STRONG).flatMap { g -> FilmRecipe.GrainSize.entries.map { "${g.label}, ${it.label}" } }
            val gNow = if (r.grain == FilmRecipe.Grain.OFF) "Off" else "${r.grain.label}, ${r.grainSize.label}"
            fun setGrain(t: String) {
                r = if (t == "Off") r.copy(grain = FilmRecipe.Grain.OFF) else r.copy(
                    grain = FilmRecipe.Grain.entries.first { t.startsWith(it.label) },
                    grainSize = FilmRecipe.GrainSize.entries.first { t.endsWith(it.label) },
                )
            }
            stepper("Grain", gNow, { setGrain(cycle(grains, gNow, -1)) }, { setGrain(cycle(grains, gNow, 1)) })
            if (!r.base.isMono) {
                stepper("Colour chrome", r.colourChrome.label, { r = r.copy(colourChrome = cycle(FilmRecipe.Strength.entries, r.colourChrome, -1)) }, { r = r.copy(colourChrome = cycle(FilmRecipe.Strength.entries, r.colourChrome, 1)) })
                stepper("Colour chrome blue", r.chromeBlue.label, { r = r.copy(chromeBlue = cycle(FilmRecipe.Strength.entries, r.chromeBlue, -1)) }, { r = r.copy(chromeBlue = cycle(FilmRecipe.Strength.entries, r.chromeBlue, 1)) })
            }
            stepper("White balance", r.whiteBalance.label, { r = r.copy(whiteBalance = cycle(FilmRecipe.WhiteBalance.entries, r.whiteBalance, -1)) }, { r = r.copy(whiteBalance = cycle(FilmRecipe.WhiteBalance.entries, r.whiteBalance, 1)) })
            if (r.whiteBalance == FilmRecipe.WhiteBalance.KELVIN)
                stepper("Kelvin", "${r.kelvin}K", { r = r.copy(kelvin = r.kelvin - 100) }, { r = r.copy(kelvin = r.kelvin + 100) })
            stepper("WB shift red", s(r.wbRed.toDouble()), { r = r.copy(wbRed = r.wbRed - 1) }, { r = r.copy(wbRed = r.wbRed + 1) })
            stepper("WB shift blue", s(r.wbBlue.toDouble()), { r = r.copy(wbBlue = r.wbBlue - 1) }, { r = r.copy(wbBlue = r.wbBlue + 1) })
            stepper("Dynamic range", r.dynamicRange.label, { r = r.copy(dynamicRange = cycle(FilmRecipe.DynamicRange.entries, r.dynamicRange, -1)) }, { r = r.copy(dynamicRange = cycle(FilmRecipe.DynamicRange.entries, r.dynamicRange, 1)) })
            stepper("Highlight", s(r.highlight), { r = r.copy(highlight = r.highlight - 0.5) }, { r = r.copy(highlight = r.highlight + 0.5) })
            stepper("Shadow", s(r.shadow), { r = r.copy(shadow = r.shadow - 0.5) }, { r = r.copy(shadow = r.shadow + 0.5) })
            if (r.base.isMono) {
                stepper("Toning warm/cool", s(r.monoWarm.toDouble()), { r = r.copy(monoWarm = r.monoWarm - 1) }, { r = r.copy(monoWarm = r.monoWarm + 1) })
                stepper("Toning magenta/green", s(r.monoMagenta.toDouble()), { r = r.copy(monoMagenta = r.monoMagenta - 1) }, { r = r.copy(monoMagenta = r.monoMagenta + 1) })
            } else {
                stepper("Colour", s(r.colour.toDouble()), { r = r.copy(colour = r.colour - 1) }, { r = r.copy(colour = r.colour + 1) })
            }
            stepper("Sharpness", s(r.sharpness.toDouble()), { r = r.copy(sharpness = r.sharpness - 1) }, { r = r.copy(sharpness = r.sharpness + 1) })
            stepper("Clarity", s(r.clarity.toDouble()), { r = r.copy(clarity = r.clarity - 1) }, { r = r.copy(clarity = r.clarity + 1) })
            rows.addView(TextView(context).apply {
                text = r.base.description + "\nGrain, sharpness and clarity show on saved photos; the viewfinder shows colour and tone." +
                    (if (store.rawEnabled) " With Develop from RAW on, white balance and dynamic range work on the sensor data, so saved photos can look warmer or cooler than the viewfinder." else "") +
                    if (r.credit.isNotBlank()) "\n${r.credit}" else ""
                textSize = 12f; setTextColor(dim); setPadding(0, dp(10), 0, 0)
            })
        }
        rebuild()

        AlertDialog.Builder(context)
            .setTitle(if (isNew) "New recipe" else "Edit recipe")
            .setView(ScrollView(context).apply { addView(body) })
            .setPositiveButton("Save and use") { _, _ ->
                val done = r.copy(name = name.text.toString().ifBlank { "My recipe" }, builtIn = false).normalised()
                store.save(done); store.setCurrent(done); onUse(done)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
