package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureHealthPolicyTest {
    @Test
    fun `background activity policy block requires direct Agent UI action`() {
        assertTrue(
            CaptureHealthPolicy.requiresUserAction(
                "background_activity_start_blocked"
            )
        )
        assertFalse(
            CaptureHealthPolicy.requiresUserAction(
                "capture_first_frame_timeout"
            )
        )
    }

    @Test
    fun `zero clients do not make healthy encoder unhealthy`() {
        val healthy = CaptureHealthPolicy.isEncoderHealthy(
            evidence = evidence(
                frameAgeMs = 1_000L,
                rtspClientCount = 0
            ),
            maxFrameAgeMs = 20_000L
        )

        assertTrue(healthy)
    }

    @Test
    fun `stale encoder frames are healthy while no RTSP client consumes output`() {
        val healthy = CaptureHealthPolicy.isEncoderHealthy(
            evidence = evidence(
                frameAgeMs = 30_000L,
                rtspClientCount = 0
            ),
            maxFrameAgeMs = 20_000L
        )

        assertTrue(healthy)
    }

    @Test
    fun `static replay remains transport evidence only`() {
        val healthy = CaptureHealthPolicy.isEncoderHealthy(
            evidence = evidence(
                frameAgeMs = 30_000L,
                staticFrameReplayAgeMs = 10L
            ),
            maxFrameAgeMs = 20_000L
        )

        assertFalse(healthy)
    }

    private fun evidence(
        frameAgeMs: Long,
        rtspClientCount: Int = 1,
        staticFrameReplayAgeMs: Long = 10L
    ) = CaptureHealthEvidence(
        serviceAlive = true,
        streamRunning = true,
        encodedFrameCount = 10L,
        frameAgeMs = frameAgeMs,
        rtspClientCount = rtspClientCount,
        staticFrameReplayAgeMs = staticFrameReplayAgeMs
    )
}
