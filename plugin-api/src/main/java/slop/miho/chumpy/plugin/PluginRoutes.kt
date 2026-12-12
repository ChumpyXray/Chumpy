package slop.miho.chumpy.plugin

import android.content.Context
import org.json.JSONArray

/** the plugin's own route list, one entry per line, kept in its private storage */
class PluginRoutes(context: Context, private val defaults: List<String> = emptyList()) {
    private val prefs = context.getSharedPreferences("chumpy_routes", Context.MODE_PRIVATE)

    var text: String
        get() = prefs.getString(KEY, null) ?: defaults.joinToString("\n")
        set(value) = prefs.edit().putString(KEY, value).apply()

    fun toJson(): JSONArray = JSONArray(text.lines().map(String::trim).filter(String::isNotEmpty))

    private companion object {
        const val KEY = "routes"
    }
}
