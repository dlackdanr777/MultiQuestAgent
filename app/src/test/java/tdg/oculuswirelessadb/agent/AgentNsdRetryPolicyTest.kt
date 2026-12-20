package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentNsdRetryPolicyTest {
    @Test
    fun `retry grows exponentially and is capped`() {
        var delay = AgentNsdRetryPolicy.INITIAL_RETRY_MS
        delay = AgentNsdRetryPolicy.nextDelayMs(delay)
        assertEquals(2_000L, delay)

        repeat(10) {
            delay = AgentNsdRetryPolicy.nextDelayMs(delay)
        }

        assertEquals(AgentNsdRetryPolicy.MAX_RETRY_MS, delay)
    }

    @Test
    fun `invalid delay restarts from initial retry`() {
        assertEquals(
            AgentNsdRetryPolicy.INITIAL_RETRY_MS,
            AgentNsdRetryPolicy.nextDelayMs(0L)
        )
    }
}
