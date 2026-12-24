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
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)

        assertTrue(
            AgentManagementState.isManagerConnectedAt(
                10_000L +
                    AgentManagementState.MANAGER_CONNECTION_TIMEOUT_MS -
                    1L
            )
        )
        assertTrue(
            AgentManagementState.isManagerConnectedAt(
                10_000L +
                    AgentManagementState.MANAGER_CONNECTION_TIMEOUT_MS
            )
        )
        assertFalse(
            AgentManagementState.isManagerConnectedAt(
                10_000L +
                    AgentManagementState.MANAGER_CONNECTION_TIMEOUT_MS +
                    1L
            )
        )
    }

    @Test
    fun `confirmed disconnect is distinguished from uncertain network state`() {
        AgentManagementState.markNetworkUnavailable()
        assertFalse(
            AgentManagementState.snapshot(1_000L)
                .wifiDisconnectConfirmed
        )

        AgentManagementState.markNetworkUnavailable(
            disconnectConfirmed = true
        )
        assertTrue(
            AgentManagementState.snapshot(1_001L)
                .wifiDisconnectConfirmed
        )

        AgentManagementState.markNetworkAvailable("10.0.2.15")
        assertFalse(
            AgentManagementState.snapshot(1_002L)
                .wifiDisconnectConfirmed
        )
    }

    @Test
    fun `http readiness alone is not manager connection`() {
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)

        assertFalse(AgentManagementState.isManagerConnectedAt(20_000L))
    }

    @Test
    fun `network or server invalidation clears manager evidence`() {
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)
        AgentManagementState.markNetworkUnavailable()

        assertFalse(AgentManagementState.isManagerConnectedAt(10_001L))

        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpStopped()
        assertFalse(AgentManagementState.isManagerConnectedAt(10_001L))
    }

    @Test
    fun `pending IPv4 loss stays neutral and recovers on the same Wi-Fi`() {
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)
        AgentManagementState.markNetworkUnavailable(
            disconnectConfirmed = false
        )

        val pending = AgentManagementState.snapshot(10_001L)
        assertFalse(pending.managerConnected)
        assertFalse(pending.wifiDisconnectConfirmed)
        assertTrue(
            AgentUiStatusPolicy.management(
                managerConnected = pending.managerConnected,
                wifiDisconnectConfirmed =
                    pending.wifiDisconnectConfirmed,
                httpState = pending.httpState
            ).tone == AgentStatusTone.NEUTRAL
        )

        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markManagerRequest(10_002L)
        assertTrue(
            AgentManagementState.isManagerConnectedAt(10_003L)
        )
    }

    @Test
    fun `network session transition invalidates manager evidence`() {
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)
        AgentManagementState.markNetworkAvailable("10.0.2.16")

        assertFalse(AgentManagementState.isManagerConnectedAt(10_001L))
    }

    @Test
    fun `request from old network revision cannot mark current network connected`() {
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)
        val oldRevision =
            AgentManagementState.currentNetworkRevision()
        AgentManagementState.markNetworkSessionChanged("10.0.2.16")

        assertFalse(
            AgentManagementState.markManagerRequest(
                expectedNetworkRevision = oldRevision,
                elapsedRealtimeMs = 10_000L
            )
        )
        assertFalse(
            AgentManagementState.isManagerConnectedAt(10_001L)
        )
    }

    @Test
    fun `duplicate callback for same IPv4 preserves manager evidence`() {
        AgentManagementState.markNetworkAvailable("10.0.2.15")
        AgentManagementState.markHttpReady(18080)
        AgentManagementState.markManagerRequest(10_000L)
        AgentManagementState.markNetworkAvailable("10.0.2.15")

        assertTrue(AgentManagementState.isManagerConnectedAt(20_000L))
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

    @Test
    fun `command target mismatch is rejected before state change`() {
        assertTrue(
            AgentCommandTargetPolicy.shouldReject(
                "AAAAAAAAAAAAAAAA",
                "BBBBBBBBBBBBBBBB"
            )
        )
        assertFalse(
            AgentCommandTargetPolicy.shouldReject(
                "AAAAAAAAAAAAAAAA",
                "AAAAAAAAAAAAAAAA"
            )
        )
        assertFalse(
            AgentCommandTargetPolicy.shouldReject(
                null,
                "AAAAAAAAAAAAAAAA"
            )
        )
    }

    @Test
    fun `bound command route isolates replacement legacy agent`() {
        val route =
            AgentCommandTargetPolicy.resolveBoundCommand(
                "/command/target/AAAAAAAAAAAAAAAA/restartCapture"
            )

        assertTrue(route != null)
        assertTrue(
            route?.expectedDeviceId ==
                "AAAAAAAAAAAAAAAA"
        )
        assertTrue(
            route?.commandPath ==
                "/command/restartCapture"
        )
        assertTrue(
            AgentCommandTargetPolicy.isBoundPath(
                "/command/target/AAAAAAAAAAAAAAAA/restartCapture"
            )
        )
        assertTrue(
            AgentCommandTargetPolicy.resolveBoundCommand(
                "/command/target/invalid/restartCapture"
            ) == null
        )
    }

    @Test
    fun `RTSP URL follows current IPv4 without restarting capture`() {
        assertTrue(
            AgentRtspEndpointPolicy.currentUrl(
                ipv4 = "10.0.2.16",
                rtspPort = 8554,
                streamGeneration = 7
            ) ==
                "rtsp://10.0.2.16:8554/live/7"
        )
        assertTrue(
            AgentRtspEndpointPolicy.currentUrl(
                ipv4 = "0.0.0.0",
                rtspPort = 8554,
                streamGeneration = 7
            ).isBlank()
        )
    }
}
