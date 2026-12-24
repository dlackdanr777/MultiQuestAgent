package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentUiStatusPolicyTest {
    @Test
    fun `manager evidence has priority over unavailable frame data`() {
        assertEquals(
            AgentStatusPresentation(
                "선생님 PC 연결됨",
                AgentStatusTone.POSITIVE
            ),
            AgentUiStatusPolicy.management(
                managerConnected = true,
                wifiDisconnectConfirmed = false,
                httpState = AgentManagementState.HTTP_READY
            )
        )
    }

    @Test
    fun `only confirmed Wi-Fi loss is an error`() {
        assertEquals(
            AgentStatusPresentation(
                "Wi-Fi에 연결해 주세요",
                AgentStatusTone.NEGATIVE
            ),
            AgentUiStatusPolicy.management(
                managerConnected = false,
                wifiDisconnectConfirmed = true,
                httpState = AgentManagementState.HTTP_STOPPED
            )
        )
        assertEquals(
            AgentStatusTone.NEUTRAL,
            AgentUiStatusPolicy.management(
                managerConnected = false,
                wifiDisconnectConfirmed = false,
                httpState = AgentManagementState.HTTP_STOPPED
            ).tone
        )
    }

    @Test
    fun `HTTP failures retries and expired evidence stay distinct`() {
        assertEquals(
            AgentStatusTone.NEGATIVE,
            AgentUiStatusPolicy.management(
                managerConnected = false,
                wifiDisconnectConfirmed = false,
                httpState = AgentManagementState.HTTP_FAILED
            ).tone
        )
        assertEquals(
            AgentStatusTone.WARNING,
            AgentUiStatusPolicy.management(
                managerConnected = false,
                wifiDisconnectConfirmed = false,
                httpState = AgentManagementState.HTTP_RETRYING
            ).tone
        )
        assertEquals(
            AgentStatusPresentation(
                "PC 연결 확인 중",
                AgentStatusTone.NEUTRAL
            ),
            AgentUiStatusPolicy.management(
                managerConnected = false,
                wifiDisconnectConfirmed = false,
                httpState = AgentManagementState.HTTP_READY
            )
        )
    }

    @Test
    fun `manual stop overrides stale permission and capture states`() {
        assertEquals(
            AgentStatusPresentation(
                "송출 중지됨",
                AgentStatusTone.NEUTRAL
            ),
            AgentUiStatusPolicy.capture(
                explicitlyStopped = true,
                permissionWaiting = true,
                permissionRequestPreparing = true,
                state = CaptureStatePolicy.ERROR,
                serviceAlive = true,
                rtspClientCount = 1,
                frameAgeMs = 100L
            )
        )
    }

    @Test
    fun `permission preparation error and frozen are distinct`() {
        assertPresentation(
            "화면 공유를 허용해 주세요",
            AgentStatusTone.WARNING,
            permissionWaiting = true
        )
        assertPresentation(
            "화면 공유 준비 중",
            AgentStatusTone.NEUTRAL,
            permissionRequestPreparing = true
        )
        assertPresentation(
            "화면 공유를 다시 시작해 주세요",
            AgentStatusTone.NEGATIVE,
            state = CaptureStatePolicy.ERROR
        )
        assertPresentation(
            "화면 공유 복구 중",
            AgentStatusTone.WARNING,
            state = CaptureStatePolicy.FROZEN
        )
    }

    @Test
    fun `zero clients mean waiting even with a stale frame`() {
        assertPresentation(
            "화면 공유 대기 중",
            AgentStatusTone.NEUTRAL,
            state = CaptureStatePolicy.RUNNING,
            serviceAlive = true,
            rtspClientCount = 0,
            frameAgeMs = 60_000L
        )
    }

    @Test
    fun `running frame age uses inclusive healthy boundary`() {
        assertPresentation(
            "화면 송출 중",
            AgentStatusTone.POSITIVE,
            state = CaptureStatePolicy.RUNNING,
            serviceAlive = true,
            rtspClientCount = 1,
            frameAgeMs = 3_000L
        )
        assertPresentation(
            "화면 송출 확인 중",
            AgentStatusTone.WARNING,
            state = CaptureStatePolicy.RUNNING,
            serviceAlive = true,
            rtspClientCount = 1,
            frameAgeMs = 3_001L
        )
        assertPresentation(
            "화면 공유 준비 중",
            AgentStatusTone.NEUTRAL,
            state = CaptureStatePolicy.RUNNING,
            serviceAlive = true,
            rtspClientCount = 1,
            frameAgeMs = -1L
        )
    }

    @Test
    fun `button grid switches by available width and font scale`() {
        assertEquals(
            1,
            AgentButtonLayoutPolicy.resolve(
                availableWidthPx = 367,
                density = 1f,
                fontScale = 1f
            ).columns
        )
        assertEquals(
            2,
            AgentButtonLayoutPolicy.resolve(
                availableWidthPx = 368,
                density = 1f,
                fontScale = 1f
            ).columns
        )
        assertEquals(
            1,
            AgentButtonLayoutPolicy.resolve(
                availableWidthPx = 500,
                density = 1f,
                fontScale = 1.5f
            ).columns
        )
    }

    private fun assertPresentation(
        text: String,
        tone: AgentStatusTone,
        explicitlyStopped: Boolean = false,
        permissionWaiting: Boolean = false,
        permissionRequestPreparing: Boolean = false,
        state: String = CaptureStatePolicy.IDLE,
        serviceAlive: Boolean = false,
        rtspClientCount: Int = 0,
        frameAgeMs: Long = -1L
    ) {
        assertEquals(
            AgentStatusPresentation(text, tone),
            AgentUiStatusPolicy.capture(
                explicitlyStopped = explicitlyStopped,
                permissionWaiting = permissionWaiting,
                permissionRequestPreparing =
                    permissionRequestPreparing,
                state = state,
                serviceAlive = serviceAlive,
                rtspClientCount = rtspClientCount,
                frameAgeMs = frameAgeMs
            )
        )
    }
}
