package ai.muse.gadgeteverywhere

import android.content.Context

internal data class DeskProfile(
    val robot: String = "Eddy",
    val owner: String = "bạn",
    val focusMinutes: Int = 25,
    val breakMinutes: Int = 5,
    val showTasks: Boolean = true,
) {
    fun save(context: Context) {
        AppSettings.write(context, AppSettings.read(context)
            .put("robot_name", robot)
            .put("owner_name", owner)
            .put("focus_minutes", focusMinutes)
            .put("break_minutes", breakMinutes)
            .put("show_tasks", showTasks))
    }

    companion object {
        fun read(context: Context): DeskProfile {
            val settings = AppSettings.read(context)
            return fromFields(
                settings.optString("robot_name"), settings.optString("owner_name"),
                settings.optString("focus_minutes"), settings.optString("break_minutes"),
                settings.optBoolean("show_tasks", true),
            )
        }

        private fun name(value: String, fallback: String) =
            value.filterNot { it.isISOControl() }.trim().take(32).trimEnd { it.isHighSurrogate() }.ifBlank { fallback }

        fun fromFields(robot: String, owner: String, focus: String, pause: String, showTasks: Boolean) =
            DeskProfile(
                name(robot, "Eddy"), name(owner, "bạn"),
                focus.trim().toIntOrNull()?.coerceIn(1, 180) ?: 25,
                pause.trim().toIntOrNull()?.coerceIn(1, 60) ?: 5,
                showTasks,
            )
    }
}
