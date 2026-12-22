package tdg.oculuswirelessadb.agent

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentManagementStateTest {
    @After
    fun tearDown() {
        AgentManagementState.resetForTests()
    }

    @Test
    fun `manager request expires without periodic evidence`() {
        AgentManagementState.markNetworkAvailable()
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)

        assertTrue(AgentManagementState.isManagerConnectedAt(20_000L))
        assertFalse(
            AgentManagementState.isManagerConnectedAt(
                10_000L +
                    AgentManagementState.MANAGER_CONNECTION_TIMEOUT_MS +
                    1L
            )
        )
    }

    @Test
    fun `http readiness alone is not manager connection`() {
        AgentManagementState.markNetworkAvailable()
        AgentManagementState.markHttpReady(18080)

        assertFalse(AgentManagementState.isManagerConnectedAt(20_000L))
    }

    @Test
    fun `network or server invalidation clears manager evidence`() {
        AgentManagementState.markNetworkAvailable()
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)
        AgentManagementState.markNetworkUnavailable()

        assertFalse(AgentManagementState.isManagerConnectedAt(10_001L))

        AgentManagementState.markNetworkAvailable()
        AgentManagementState.markHttpStopped()
        assertFalse(AgentManagementState.isManagerConnectedAt(10_001L))
    }

    @Test
    fun `network session transition invalidates manager evidence`() {
        AgentManagementState.markNetworkAvailable()
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)
        AgentManagementState.markNetworkAvailable()

        assertFalse(AgentManagementState.isManagerConnectedAt(10_001L))
    }

    @Test
    fun `ordinary status and health requests are not manager evidence`() {
        assertFalse(
            AgentManagerRequestPolicy.isManagerStatusRequest(
                "GET",
                "/status",
                null
            )
        )
        assertFalse(
            AgentManagerRequestPolicy.isManagerStatusRequest(
                "GET",
                "/health",
                AgentManagementState.MANAGER_REQUEST_VALUE
            )
        )
        assertTrue(
            AgentManagerRequestPolicy.isManagerStatusRequest(
                "GET",
                "/status",
                AgentManagementState.MANAGER_REQUEST_VALUE
            )
        )
    }
}
