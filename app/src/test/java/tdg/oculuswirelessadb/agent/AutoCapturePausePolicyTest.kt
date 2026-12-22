package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoCapturePausePolicyTest {
    @Test
    fun `finite boot pause does not replace indefinite manual stop`() {
        assertEquals(
            Long.MAX_VALUE,
            AutoCapturePausePolicy.mergePauseUntil(
                currentPauseUntilMs = Long.MAX_VALUE,
                requestedPauseUntilMs = 200_000L
            )
        )
    }

    @Test
    fun `shorter update pause does not shorten existing protection`() {
        assertEquals(
            200_000L,
            AutoCapturePausePolicy.mergePauseUntil(
                currentPauseUntilMs = 200_000L,
                requestedPauseUntilMs = 100_000L
            )
        )
    }

    @Test
    fun `lifecycle entry does not resume capture without explicit intent`() {
        assertEquals(
            false,
            AutoCapturePausePolicy.shouldResumeForLifecycle(
                hasExplicitCaptureRequest = false
            )
        )
        assertEquals(
            true,
            AutoCapturePausePolicy.shouldResumeForLifecycle(
                hasExplicitCaptureRequest = true
            )
        )
    }
}
