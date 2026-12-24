package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNetworkSessionTrackerTest {
    @Test
    fun `remaining fallback without IPv4 is pending not disconnected`() {
        assertEquals(
            AgentNetworkLossDisposition.PENDING_FALLBACK,
            AgentNetworkLossPolicy.afterActiveNetworkLost(
                hasRemainingNetwork = true,
                usableFallbackPromoted = false
            )
        )
    }

    @Test
    fun `network loss policy preserves usable fallback and confirms last loss`() {
        assertEquals(
            AgentNetworkLossDisposition.USABLE_FALLBACK,
            AgentNetworkLossPolicy.afterActiveNetworkLost(
                hasRemainingNetwork = true,
                usableFallbackPromoted = true
            )
        )
        assertEquals(
            AgentNetworkLossDisposition.CONFIRMED_DISCONNECT,
            AgentNetworkLossPolicy.afterActiveNetworkLost(
                hasRemainingNetwork = false,
                usableFallbackPromoted = false
            )
        )
    }

    @Test
    fun `late lost callback cannot clear newer network`() {
        val tracker = AgentNetworkSessionTracker<String>()

        assertTrue(tracker.onAvailable("wifi-a"))
        assertTrue(tracker.onAvailable("wifi-b"))
        assertFalse(tracker.onLost("wifi-a"))
        assertTrue(tracker.isCurrent("wifi-b"))
        assertEquals(2L, tracker.currentGeneration())
    }

    @Test
    fun `repeated unavailable event is idempotent`() {
        val tracker = AgentNetworkSessionTracker<String>()
        tracker.onAvailable("wifi-a")

        assertTrue(tracker.onUnavailable())
        assertFalse(tracker.onUnavailable())
        assertFalse(tracker.hasCurrentNetwork())
    }

    @Test
    fun `losing active network falls back to another available network`() {
        val tracker = AgentNetworkSessionTracker<String>()
        tracker.onAvailable("wifi-a")
        tracker.onAvailable("wifi-b")

        assertTrue(tracker.onLost("wifi-b"))
        assertTrue(tracker.isCurrent("wifi-a"))
    }

    @Test
    fun `duplicate lost callback is idempotent`() {
        val tracker = AgentNetworkSessionTracker<String>()
        tracker.onAvailable("wifi-a")

        assertTrue(tracker.onLost("wifi-a"))
        assertFalse(tracker.onLost("wifi-a"))
        assertFalse(tracker.hasCurrentNetwork())
        assertEquals(2L, tracker.currentGeneration())
    }

    @Test
    fun `network without IPv4 can be demoted to usable fallback`() {
        val tracker = AgentNetworkSessionTracker<String>()
        tracker.onAvailable("wifi-a")
        tracker.onAvailable("wifi-b")

        assertTrue(tracker.promote("wifi-a"))
        assertTrue(tracker.isCurrent("wifi-a"))
        assertEquals(
            listOf("wifi-a", "wifi-b"),
            tracker.availableNetworks()
        )
    }
}
