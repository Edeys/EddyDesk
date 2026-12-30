package ai.muse.gadgeteverywhere

import org.junit.Assert.*
import org.junit.Test

class DeskSettingsTest {
    @Test fun generalFormDoesNotResetThePcOrAnyDeskToggles() {
        val saved = mapOf("push_token" to "local-test", "proactive_auto_call" to false,
            "eddy_proactive_voice" to false, "wake_word" to true, "last_evening_brief_date" to "day",
            "future_setting" to 42, "mqtt_port" to "8000", "call_full_duplex" to false)
        val changed = AppSettings.applyForm(saved, mapOf("mqtt_port" to " 8883 "), mapOf("call_full_duplex" to true))
        assertEquals(saved + mapOf("mqtt_port" to "8883", "call_full_duplex" to true), changed)
        assertEquals("8000", saved["mqtt_port"])
    }

    @Test fun emptyFieldsClearOnlyTheValueTheOwnerErased() {
        val saved = mapOf("mqtt_host" to "old", "automatic" to false, "push_token" to "synthetic")
        val changed = AppSettings.applyForm(saved, mapOf("mqtt_host" to "   "), emptyMap())
        assertEquals(mapOf("automatic" to false, "push_token" to "synthetic"), changed)
    }
}
