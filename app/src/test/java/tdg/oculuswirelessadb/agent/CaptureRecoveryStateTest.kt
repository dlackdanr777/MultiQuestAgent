package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRecoveryStateTest {

    @Test
    fun `automatic recovery is serialized until current session ends`() {
        val state = CaptureRecoveryState(
            maxAutomaticFailures = 3,
            initialBackoffMs = 20_000L,
            maxBackoffMs = 120_000L
        )

        val first = state.begin(
            operationId = "operation-1",
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = 1_000L
        ).session
        val second = state.begin(
            operationId = "operation-2",
            trigger = "NETWORK_AVAILABLE",
            explicit = false,
            nowElapsedMs = 1_100L
        )

        assertTrue(first != null)
        assertNull(second.session)
        assertTrue(state.isCurrent("operation-1", first!!.recoveryGeneration))
    }

    @Test
    fun `explicit recovery supersedes stale session generation`() {
        val state = CaptureRecoveryState()
        val automatic = state.begin(
            operationId = "automatic",
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = 1_000L
        ).session!!
        val explicitResult = state.begin(
            operationId = "explicit",
            trigger = "HTTP_RESTART_CAPTURE",
            explicit = true,
            nowElapsedMs = 2_000L
        )
        val explicit = explicitResult.session!!

        assertEquals(
            automatic.recoveryGeneration,
            explicitResult.supersededSession?.recoveryGeneration
        )
        assertNull(
            state.fail(
                automatic.operationId,
                automatic.recoveryGeneration,
                3_000L
            )
        )
        assertTrue(
            state.isCurrent(
                explicit.operationId,
                explicit.recoveryGeneration
            )
        )
    }

    @Test
    fun `automatic failure budget applies backoff and exhausts`() {
        val state = CaptureRecoveryState(
            maxAutomaticFailures = 3,
            initialBackoffMs = 20_000L,
            maxBackoffMs = 120_000L
        )

        failAutomatic(state, "one", 1_000L, 20_000L)
        assertFalse(state.automaticDecision(10_000L).allowed)
        assertTrue(state.automaticDecision(21_000L).allowed)

        failAutomatic(state, "two", 22_000L, 40_000L)
        assertFalse(state.automaticDecision(61_999L).allowed)
        assertTrue(state.automaticDecision(62_000L).allowed)

        failAutomatic(state, "three", 63_000L, Long.MAX_VALUE)
        val exhausted = state.automaticDecision(1_000_000L)
        assertFalse(exhausted.allowed)
        assertTrue(exhausted.exhausted)
    }

    @Test
    fun `first healthy frame resets automatic budget`() {
        val state = CaptureRecoveryState()
        val automatic = state.begin(
            operationId = "automatic",
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = 1_000L
        ).session!!
        state.fail(
            automatic.operationId,
            automatic.recoveryGeneration,
            2_000L
        )

        state.completeFirstFrame()

        val decision = state.automaticDecision(2_100L)
        assertTrue(decision.allowed)
        assertFalse(decision.exhausted)
        assertEquals(0L, decision.retryAfterMs)
    }

    @Test
    fun `transport repair budget reset is bounded to changed state`() {
        val state = CaptureRecoveryState(
            maxAutomaticFailures = 3,
            initialBackoffMs = 20_000L
        )
        failAutomatic(state, "one", 1_000L, 20_000L)

        assertTrue(state.resetAutomaticBudget())
        assertFalse(state.resetAutomaticBudget())
        assertEquals(
            0,
            state.snapshot(2_000L).automaticFailureCount
        )
        assertEquals(
            0L,
            state.snapshot(2_000L).retryAfterMs
        )
    }

    @Test
    fun `stale first frame does not reset newer recovery budget`() {
        val state = CaptureRecoveryState(
            maxAutomaticFailures = 2,
            initialBackoffMs = 20_000L
        )
        failAutomatic(state, "first", 1_000L, 20_000L)
        val current = state.begin(
            operationId = "second",
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = 30_000L
        ).session!!

        assertNull(
            state.completeFirstFrame(
                "stale",
                current.recoveryGeneration
            )
        )
        assertEquals(
            1,
            state.snapshot(30_000L).automaticFailureCount
        )
        assertTrue(
            state.isCurrent(
                current.operationId,
                current.recoveryGeneration
            )
        )
    }

    @Test
    fun `old session frame cannot complete newer explicit session`() {
        val state = CaptureRecoveryState()
        val first = state.begin(
            operationId = "old-operation",
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = 1_000L
        ).session!!
        val second = state.begin(
            operationId = "new-operation",
            trigger = "HTTP_START_CAPTURE_UI",
            explicit = true,
            nowElapsedMs = 2_000L
        ).session!!

        assertNull(
            state.completeFirstFrame(
                first.operationId,
                first.recoveryGeneration
            )
        )
        assertTrue(
            state.isCurrent(
                second.operationId,
                second.recoveryGeneration
            )
        )
        assertEquals(
            second.operationId,
            state.snapshot(2_000L).activeSession?.operationId
        )
    }

    @Test
    fun `superseded managed frame leaves replacement completion pending`() {
        val state = CaptureRecoveryState()
        val stale = state.begin(
            operationId = "stale-operation",
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = 1_000L
        ).session!!
        val replacement = state.begin(
            operationId = "replacement-operation",
            trigger = "HTTP_RESTART_CAPTURE",
            explicit = true,
            nowElapsedMs = 2_000L
        ).session!!

        assertNull(
            state.completeFirstFrame(
                stale.operationId,
                stale.recoveryGeneration
            )
        )
        assertTrue(state.isCurrent("replacement-operation", replacement.recoveryGeneration))

        val completion = state.completeFirstFrame(
            replacement.operationId,
            replacement.recoveryGeneration
        )
        assertEquals(
            replacement.operationId,
            completion?.session?.operationId
        )
        assertFalse(state.isCurrent("replacement-operation", replacement.recoveryGeneration))
    }

    @Test
    fun `explicit start supersedes pending explicit transition`() {
        val state = CaptureRecoveryState()
        val pending = state.begin(
            operationId = "waiting-permission",
            trigger = "HTTP_START_CAPTURE_UI",
            explicit = true,
            nowElapsedMs = 1_000L
        ).session!!
        val replacement = state.begin(
            operationId = "replacement-start",
            trigger = "HTTP_START_CAPTURE_UI",
            explicit = true,
            nowElapsedMs = 2_000L
        )

        assertEquals(
            pending.operationId,
            replacement.supersededSession?.operationId
        )
        assertEquals(
            "replacement-start",
            replacement.session?.operationId
        )
    }

    @Test
    fun `manual stop cancels active explicit recovery`() {
        val state = CaptureRecoveryState()
        val pending = state.begin(
            operationId = "explicit-before-stop",
            trigger = "HTTP_RESTART_CAPTURE",
            explicit = true,
            nowElapsedMs = 1_000L
        ).session!!

        val cancelled = state.cancelActive()

        assertEquals(
            pending.operationId,
            cancelled?.session?.operationId
        )
        assertNull(state.snapshot(1_001L).activeSession)
    }

    @Test
    fun `recovery session preserves structured request origin`() {
        val state = CaptureRecoveryState()

        val session = state.begin(
            operationId = "manager-restart",
            trigger = "APP_LAUNCH_GUARD_HTTP_RESTART_CAPTURE",
            explicit = true,
            nowElapsedMs = 1_000L,
            requestOrigin = CaptureRequestOrigin.MANAGER_COMMAND
        ).session

        assertEquals(
            CaptureRequestOrigin.MANAGER_COMMAND,
            session?.requestOrigin
        )
        assertEquals(
            "APP_LAUNCH_GUARD_HTTP_RESTART_CAPTURE",
            session?.trigger
        )
    }

    private fun failAutomatic(
        state: CaptureRecoveryState,
        operationId: String,
        nowElapsedMs: Long,
        expectedRetryAfterMs: Long
    ) {
        val session = state.begin(
            operationId = operationId,
            trigger = "WATCHDOG",
            explicit = false,
            nowElapsedMs = nowElapsedMs
        ).session!!
        val failure = state.fail(
            operationId = session.operationId,
            recoveryGeneration = session.recoveryGeneration,
            nowElapsedMs = nowElapsedMs
        )!!

        assertEquals(expectedRetryAfterMs, failure.retryAfterMs)
    }
}
