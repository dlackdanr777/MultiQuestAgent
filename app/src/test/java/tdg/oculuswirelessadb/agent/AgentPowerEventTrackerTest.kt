package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentPowerEventTrackerTest {
    @Test
    fun `power event observations include elapsed age`() {
        val tracker = AgentPowerEventTracker()

        tracker.recordScreen("SCREEN_OFF", 1_000L)
        tracker.recordDeviceIdle(
            "DEVICE_IDLE_ENTER",
            2_000L
        )
        tracker.recordPower("POWER_CONNECTED", 3_000L)

        val snapshot = tracker.snapshot(5_000L)

        assertEquals(
            "SCREEN_OFF",
            snapshot.lastScreenEvent.event
        )
        assertEquals(
            4_000L,
            snapshot.lastScreenEvent.ageMs
        )
        assertEquals(
            "DEVICE_IDLE_ENTER",
            snapshot.lastDeviceIdleEvent.event
        )
        assertEquals(
            3_000L,
            snapshot.lastDeviceIdleEvent.ageMs
        )
        assertEquals(
            "POWER_CONNECTED",
            snapshot.lastPowerEvent.event
        )
        assertEquals(
            "POWER_CONNECTED",
            snapshot.lastScreenPowerEvent.event
        )
        assertEquals(
            2_000L,
            snapshot.lastScreenPowerEvent.ageMs
        )
    }

    @Test
    fun `missing event is explicit and age is unknown`() {
        val snapshot =
            AgentPowerEventTracker().snapshot(10_000L)

        assertEquals("", snapshot.lastScreenEvent.event)
        assertEquals(
            -1L,
            snapshot.lastScreenEvent.atElapsedMs
        )
        assertEquals(-1L, snapshot.lastScreenEvent.ageMs)
        assertEquals(
            -1L,
            snapshot.lastScreenPowerEvent.ageMs
        )
    }

    @Test
    fun `newest event updates combined observation`() {
        val tracker = AgentPowerEventTracker()

        tracker.recordPower("POWER_CONNECTED", 1_000L)
        tracker.recordScreen("SCREEN_ON", 2_000L)

        assertEquals(
            "SCREEN_ON",
            tracker.snapshot(2_500L)
                .lastScreenPowerEvent
                .event
        )
    }
}
