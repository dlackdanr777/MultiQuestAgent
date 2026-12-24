package tdg.oculuswirelessadb.agent

internal data class CaptureHealthEvidence(
    val serviceAlive: Boolean,
    val streamRunning: Boolean,
    val encodedFrameCount: Long,
    val frameAgeMs: Long,
    val rtspClientCount: Int,
    val staticFrameReplayAgeMs: Long
)

internal object CaptureHealthPolicy {
    private const val BACKGROUND_ACTIVITY_START_BLOCKED =
        "background_activity_start_blocked"

    fun requiresUserAction(lastCaptureError: String): Boolean {
        return lastCaptureError == BACKGROUND_ACTIVITY_START_BLOCKED
    }

    fun isEncoderHealthy(
        evidence: CaptureHealthEvidence,
        maxFrameAgeMs: Long
    ): Boolean {
        if (
            !evidence.serviceAlive ||
            !evidence.streamRunning ||
            evidence.encodedFrameCount <= 0L ||
            evidence.frameAgeMs < 0L
        ) {
            return false
        }

        if (evidence.rtspClientCount <= 0) {
            return true
        }

        return evidence.frameAgeMs <=
            maxFrameAgeMs
    }
}
