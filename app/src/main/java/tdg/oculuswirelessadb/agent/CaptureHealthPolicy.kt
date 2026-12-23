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
    fun isEncoderHealthy(
        evidence: CaptureHealthEvidence,
        maxFrameAgeMs: Long
    ): Boolean {
        // Client presence and static replay are transport evidence,
        // not proof that the encoder is producing new frames.
        return evidence.serviceAlive &&
            evidence.streamRunning &&
            evidence.encodedFrameCount > 0L &&
            evidence.frameAgeMs in 0..maxFrameAgeMs
    }
}
