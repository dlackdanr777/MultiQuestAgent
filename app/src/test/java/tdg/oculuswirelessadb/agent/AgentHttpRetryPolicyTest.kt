package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.BindException

class AgentHttpRetryPolicyTest {
    @Test
    fun `bind failures retry with capped backoff`() {
        assertEquals(1_000L, AgentHttpRetryPolicy.nextDelayMs(1))
        assertEquals(8_000L, AgentHttpRetryPolicy.nextDelayMs(4))
        assertEquals(15_000L, AgentHttpRetryPolicy.nextDelayMs(5))
        assertEquals(30_000L, AgentHttpRetryPolicy.nextDelayMs(20))
        assertTrue(
            AgentHttpRetryPolicy.isBudgetExhausted(
                AgentHttpRetryPolicy.MAX_START_ATTEMPTS
            )
        )
        assertTrue(
            AgentHttpRetryPolicy.isRetryable(
                IllegalStateException("bind failed", BindException("busy"))
            )
        )
    }

    @Test
    fun `security failures require manual repair`() {
        assertFalse(
            AgentHttpRetryPolicy.isRetryable(
                SecurityException("permission denied")
            )
        )
    }
}
