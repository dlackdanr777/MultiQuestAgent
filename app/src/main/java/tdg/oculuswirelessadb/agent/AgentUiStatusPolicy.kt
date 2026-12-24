package tdg.oculuswirelessadb.agent

internal enum class AgentStatusTone {
    NEUTRAL,
    POSITIVE,
    WARNING,
    NEGATIVE
}

internal data class AgentStatusPresentation(
    val text: String,
    val tone: AgentStatusTone
)

internal data class AgentButtonLayoutPolicy(
    val columns: Int
) {
    companion object {
        fun resolve(
            availableWidthPx: Int,
            density: Float,
            fontScale: Float
        ): AgentButtonLayoutPolicy {
            if (availableWidthPx <= 0 || density <= 0f) {
                return AgentButtonLayoutPolicy(columns = 1)
            }

            val availableWidthDp = availableWidthPx / density
            val requiredWidthDp =
                (MIN_TWO_COLUMN_WIDTH_DP *
                    fontScale.coerceIn(1f, 2f))
            return AgentButtonLayoutPolicy(
                columns =
                    if (availableWidthDp >= requiredWidthDp) 2 else 1
            )
        }

        private const val MIN_TWO_COLUMN_WIDTH_DP = 368
    }
}

internal object AgentUiStatusPolicy {
    fun management(
        managerConnected: Boolean,
        wifiDisconnectConfirmed: Boolean,
        httpState: String
    ): AgentStatusPresentation {
        return when {
            managerConnected ->
                presentation(
                    "선생님 PC 연결됨",
                    AgentStatusTone.POSITIVE
                )

            wifiDisconnectConfirmed ->
                presentation(
                    "Wi-Fi에 연결해 주세요",
                    AgentStatusTone.NEGATIVE
                )

            httpState == AgentManagementState.HTTP_FAILED ->
                presentation(
                    "연결 재시도가 필요합니다",
                    AgentStatusTone.NEGATIVE
                )

            httpState == AgentManagementState.HTTP_STARTING ||
                httpState == AgentManagementState.HTTP_RETRYING ->
                presentation(
                    "연결을 준비하고 있습니다",
                    AgentStatusTone.WARNING
                )

            httpState == AgentManagementState.HTTP_READY ->
                presentation(
                    "PC 연결 확인 중",
                    AgentStatusTone.NEUTRAL
                )

            else ->
                presentation(
                    "연결 확인 중",
                    AgentStatusTone.NEUTRAL
                )
        }
    }

    fun capture(
        explicitlyStopped: Boolean,
        permissionWaiting: Boolean,
        permissionRequestPreparing: Boolean,
        state: String,
        serviceAlive: Boolean,
        rtspClientCount: Int,
        frameAgeMs: Long
    ): AgentStatusPresentation {
        return when {
            explicitlyStopped ->
                presentation(
                    "송출 중지됨",
                    AgentStatusTone.NEUTRAL
                )

            permissionWaiting ||
                state == CaptureStatePolicy.WAITING_PERMISSION ->
                presentation(
                    "화면 공유를 허용해 주세요",
                    AgentStatusTone.WARNING
                )

            permissionRequestPreparing ||
                state == CaptureStatePolicy.STARTING ->
                presentation(
                    "화면 공유 준비 중",
                    AgentStatusTone.NEUTRAL
                )

            state == CaptureStatePolicy.ERROR ->
                presentation(
                    "화면 공유를 다시 시작해 주세요",
                    AgentStatusTone.NEGATIVE
                )

            state == CaptureStatePolicy.FROZEN ->
                presentation(
                    "화면 공유 복구 중",
                    AgentStatusTone.WARNING
                )

            state == CaptureStatePolicy.RUNNING &&
                serviceAlive &&
                rtspClientCount <= 0 ->
                presentation(
                    "화면 공유 대기 중",
                    AgentStatusTone.NEUTRAL
                )

            state == CaptureStatePolicy.RUNNING &&
                serviceAlive &&
                rtspClientCount > 0 &&
                frameAgeMs in 0..MAX_HEALTHY_FRAME_AGE_MS ->
                presentation(
                    "화면 송출 중",
                    AgentStatusTone.POSITIVE
                )

            state == CaptureStatePolicy.RUNNING &&
                serviceAlive &&
                rtspClientCount > 0 &&
                frameAgeMs < 0L ->
                presentation(
                    "화면 공유 준비 중",
                    AgentStatusTone.NEUTRAL
                )

            state == CaptureStatePolicy.RUNNING &&
                serviceAlive &&
                rtspClientCount > 0 &&
                frameAgeMs > MAX_HEALTHY_FRAME_AGE_MS ->
                presentation(
                    "화면 송출 확인 중",
                    AgentStatusTone.WARNING
                )

            state == CaptureStatePolicy.STOPPED ->
                presentation(
                    "송출 중지됨",
                    AgentStatusTone.NEUTRAL
                )

            else ->
                presentation(
                    "화면 공유 대기 중",
                    AgentStatusTone.NEUTRAL
                )
        }
    }

    private fun presentation(
        text: String,
        tone: AgentStatusTone
    ) = AgentStatusPresentation(
        text = text,
        tone = tone
    )

    private const val MAX_HEALTHY_FRAME_AGE_MS = 3_000L
}

internal object CaptureStatePolicy {
    const val IDLE = "IDLE"
    const val STOPPED = "STOPPED"
    const val WAITING_PERMISSION = "WAITING_PERMISSION"
    const val STARTING = "STARTING"
    const val RUNNING = "RUNNING"
    const val ERROR = "ERROR"
    const val FROZEN = "FROZEN"
}
