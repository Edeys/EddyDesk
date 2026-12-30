// Modified for EddyDesk by Edeys, 2026. See NOTICE for upstream credits.
package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONObject

/** Private local settings. Only the settings screen can enable trusted actions. */
object AppSettings {
    fun read(context: Context): JSONObject = JSONObject(
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("json", "{}") ?: "{}",
    )
    /** Whether both mean the same: a switch that is off and a field that is empty are often not there at all. */
    fun same(a: JSONObject, b: JSONObject): Boolean = given(a) == given(b)

    private fun given(value: JSONObject) = values(value).filterValues { it != false && it != "" }

    internal fun values(value: JSONObject): Map<String, Any> =
        value.keys().asSequence().associateWith { value.get(it) }

    /** Only the controls actually present on this screen can change stored settings. */
    internal fun applyForm(stored: Map<String, Any>, text: Map<String, String>, toggles: Map<String, Boolean>) =
        stored.toMutableMap().apply {
            text.forEach { (key, raw) ->
                val value = raw.trim()
                if (value.isEmpty()) remove(key) else put(key, value)
            }
            putAll(toggles)
        }

    fun write(context: Context, value: JSONObject) {
        check(context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putString("json", value.toString()).commit()) { "Could not save settings" }
    }
}
