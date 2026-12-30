package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Test

class RobotFacePacingTest {
    @Test
    fun pluggedDeskModeStaysFullVsyncEvenAfterLongIdle() {
        assertEquals(
            RobotFaceView.INTERVAL_FULL_VSYNC_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = false,
                liveCall = false,
                approvalPending = false,
                readingLink = false,
                thermalCoolDown = false,
                lowBattery = false,
                sleeping = false,
                charging = true,
                idleMs = 600_000L,
            ),
        )
    }

    @Test
    fun interactiveAndCallStatesAlwaysUseFullVsync() {
        assertEquals(
            RobotFaceView.INTERVAL_FULL_VSYNC_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = false,
                liveCall = true,
                approvalPending = false,
                readingLink = false,
                thermalCoolDown = true,
                lowBattery = true,
                sleeping = false,
                charging = false,
                idleMs = 999_000L,
            ),
        )
        assertEquals(
            RobotFaceView.INTERVAL_FULL_VSYNC_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = true,
                liveCall = false,
                approvalPending = false,
                readingLink = false,
                thermalCoolDown = false,
                lowBattery = false,
                sleeping = true,
                charging = false,
                idleMs = 999_000L,
            ),
        )
        assertEquals(
            RobotFaceView.INTERVAL_FULL_VSYNC_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = false,
                liveCall = false,
                approvalPending = false,
                readingLink = true,
                thermalCoolDown = false,
                lowBattery = false,
                sleeping = false,
                charging = false,
                idleMs = 300_000L,
            ),
        )
    }

    @Test
    fun sleepAndIdleBatteryStepDownSmoothlyTo30FpsNot1Or4Fps() {
        assertEquals(
            RobotFaceView.INTERVAL_30FPS_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = false,
                liveCall = false,
                approvalPending = false,
                readingLink = false,
                thermalCoolDown = false,
                lowBattery = false,
                sleeping = true,
                charging = true,
                idleMs = 600_000L,
            ),
        )
        assertEquals(
            RobotFaceView.INTERVAL_30FPS_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = false,
                liveCall = false,
                approvalPending = false,
                readingLink = false,
                thermalCoolDown = false,
                lowBattery = false,
                sleeping = false,
                charging = false,
                idleMs = 240_000L,
            ),
        )
        assertEquals(
            RobotFaceView.INTERVAL_THERMAL_NS,
            RobotFaceView.frameIntervalNsFor(
                transitioning = false,
                liveCall = false,
                approvalPending = false,
                readingLink = false,
                thermalCoolDown = true,
                lowBattery = false,
                sleeping = false,
                charging = true,
                idleMs = 5_000L,
            ),
        )
    }
}
