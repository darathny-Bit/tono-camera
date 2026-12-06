package app.tono.camera

import android.content.Context

/** Saves the user's own film recipes (as recipe text) and which recipe is in use. */
class RecipeStore(context: Context) {
    private val prefs = context.getSharedPreferences("tono_recipes", Context.MODE_PRIVATE)

    fun userRecipes(): List<FilmRecipe> =
        ids().mapNotNull { id ->
            prefs.getString("r_$id", null)?.let { FilmRecipe.parse(it, id).recipe }
        }

    fun all(): List<FilmRecipe> = userRecipes() + RecipeLibrary.all

    fun find(id: String?): FilmRecipe? = all().firstOrNull { it.id == id }

    fun current(): FilmRecipe = find(prefs.getString("current", null)) ?: RecipeLibrary.popular.first()

    fun setCurrent(r: FilmRecipe) = prefs.edit().putString("current", r.id).apply()

    fun save(r: FilmRecipe) {
        val list = ids().toMutableList()
        if (r.id !in list) list.add(0, r.id)
        prefs.edit()
            .putString("r_${r.id}", r.copy(builtIn = false).normalised().toText())
            .putString("ids", list.joinToString(","))
            .apply()
    }

    fun delete(r: FilmRecipe) {
        prefs.edit()
            .remove("r_${r.id}")
            .putString("ids", ids().filter { it != r.id }.joinToString(","))
            .apply()
    }

    /** Shoot RAW+JPEG in Film mode and develop the raw with the recipe. */
    var rawEnabled: Boolean
        get() = prefs.getBoolean("raw", true)
        set(v) = prefs.edit().putBoolean("raw", v).apply()

    /** Also save the DNG next to the developed photo. */
    var keepDng: Boolean
        get() = prefs.getBoolean("keep_dng", false)
        set(v) = prefs.edit().putBoolean("keep_dng", v).apply()

    fun newId() = "user_" + System.currentTimeMillis().toString(36)

    private fun ids() = prefs.getString("ids", "")!!.split(',').filter { it.isNotBlank() }
}
