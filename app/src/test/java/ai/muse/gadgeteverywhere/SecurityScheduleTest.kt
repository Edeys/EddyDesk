package ai.muse.gadgeteverywhere

import org.junit.Assert.*
import org.junit.Test

class SecurityScheduleTest {
    private val today = "2026-12-28"
    private val idle = SecuritySchedule.OWNER_ACTIVE_SKIP_MS + 60_000L

    @Test
    fun runsAtMostThreeChecksAcrossMorningAfternoonEveningWithGap() {
        var state = SecuritySchedule.DailyState(today, 0, emptySet(), 0L, "")
        val morningMs = 1_700_000_000_000L
        val slot1 = SecuritySchedule.chooseDueSlot(state, today, 9 * 60, morningMs, idle)
        assertEquals("morning", slot1?.id)

        // Same morning slot cannot fire twice.
        state = state.copy(count = 1, slotsDone = setOf("morning"), lastCheckMs = morningMs)
        assertNull(SecuritySchedule.chooseDueSlot(state, today, 10 * 60, morningMs + 3600_000L, idle))

        // Afternoon slot waits for the 3-hour minimum gap even after 12:00.
        assertNull(SecuritySchedule.chooseDueSlot(state, today, 12 * 60 + 30, morningMs + 2 * 3600_000L, idle))
        val afternoonMs = morningMs + SecuritySchedule.MIN_CHECK_GAP_MS
        val slot2 = SecuritySchedule.chooseDueSlot(state, today, 13 * 60, afternoonMs, idle)
        assertEquals("afternoon", slot2?.id)

        state = state.copy(count = 2, slotsDone = setOf("morning", "afternoon"), lastCheckMs = afternoonMs)
        val eveningMs = afternoonMs + SecuritySchedule.MIN_CHECK_GAP_MS
        val slot3 = SecuritySchedule.chooseDueSlot(state, today, 19 * 60, eveningMs, idle)
        assertEquals("evening", slot3?.id)

        // Hard cap: after 3 checks today, no fourth check can run.
        state = state.copy(count = 3, slotsDone = setOf("morning", "afternoon", "evening"), lastCheckMs = eveningMs)
        assertNull(SecuritySchedule.chooseDueSlot(state, today, 21 * 60, eveningMs + 4 * 3600_000L, idle))
        assertTrue(SecuritySchedule.nextWindowLabel(state, today, 21 * 60).contains("3/3"))
    }

    @Test
    fun defersWhileOwnerActiveAndNeverRunsAtNight() {
        val empty = SecuritySchedule.DailyState(today, 0, emptySet(), 0L, "")
        // Night hours (02:00 and 23:00) return null.
        assertNull(SecuritySchedule.chooseDueSlot(empty, today, 2 * 60, 10_000_000L, idle))
        assertNull(SecuritySchedule.chooseDueSlot(empty, today, 23 * 60, 10_000_000L, idle))
        // Recent user tap/call defers check so quota isn't wasted while owner actively uses Pixel.
        assertNull(SecuritySchedule.chooseDueSlot(empty, today, 10 * 60, 10_000_000L, 5 * 60_000L))
    }

    @Test
    fun resetsCleanlyOnNewCalendarDay() {
        val yesterday = SecuritySchedule.DailyState(
            "2026-12-27", 3, setOf("morning", "afternoon", "evening"), 1_000_000L, "owner",
        )
        val slot = SecuritySchedule.chooseDueSlot(yesterday, today, 8 * 60, 1_000_000L + 10 * 3600_000L, idle)
        assertEquals("morning", slot?.id)
    }

    @Test
    fun faceQualityGateBlocksSideProfileDarkBlurryOrUnalignedStrangerVerdicts() {
        val sharpFrontal = FaceIdEngine.FaceQuality(
            hasFiveLandmarks = true,
            faceSizePx = 110,
            absYaw = 8f,
            absPitch = 6f,
            meanLuma = 128f,
            lumaStd = 42f,
            sharpness = 45f,
        )
        assertTrue(sharpFrontal.goodForStrangerVerdict)
        assertEquals("rõ nét", sharpFrontal.reasonVi)

        assertFalse(sharpFrontal.copy(absYaw = 38f).goodForStrangerVerdict)
        assertEquals("quay nghiêng", sharpFrontal.copy(absYaw = 38f).reasonVi)

        assertFalse(sharpFrontal.copy(absPitch = 30f).goodForStrangerVerdict)
        assertFalse(sharpFrontal.copy(meanLuma = 20f).goodForStrangerVerdict)
        assertEquals("quá tối", sharpFrontal.copy(meanLuma = 20f).reasonVi)

        assertFalse(sharpFrontal.copy(sharpness = 10f).goodForStrangerVerdict)
        assertEquals("ảnh hơi nhòe", sharpFrontal.copy(sharpness = 10f).reasonVi)

        assertFalse(sharpFrontal.copy(hasFiveLandmarks = false).goodForStrangerVerdict)
        assertFalse(sharpFrontal.copy(faceSizePx = 50).goodForStrangerVerdict)
    }
}
