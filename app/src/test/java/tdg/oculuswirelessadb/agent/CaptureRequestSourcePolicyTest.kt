package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class CaptureRequestSourcePolicyTest {
    @Test
    fun `unknown or reason-like source fails closed`() {
        listOf(
            null,
            "",
            "WATCHDOG",
            "APP_LAUNCH_GUARD_WATCHDOG",
            "APP_LAUNCH_GUARD_NETWORK_AVAILABLE",
            "APP_LAUNCH_GUARD_HTTP_RESTART",
            "APP_LAUNCH_GUARD_APP_LAUNCH_GUARD_WATCHDOG",
            "UNKNOWN_RECOVERY",
            "MANUAL_START_UI"
        ).forEach { value ->
            assertEquals(
                value,
                CaptureRequestOrigin.UNKNOWN,
                CaptureRequestOrigin.decode(value)
            )
        }
    }

    @Test
    fun `structured local and manager sources are distinct`() {
        assertEquals(
            CaptureRequestOrigin.LOCAL_UI,
            CaptureRequestOrigin.decode("local_ui")
        )
        assertEquals(
            CaptureRequestOrigin.MANAGER_COMMAND,
            CaptureRequestOrigin.decode("MANAGER_COMMAND")
        )
    }

    @Test
    fun `fresh explicit request may resume its current stop generation`() {
        assertTrue(
            CaptureRequestSourcePolicy.canProcessServiceRequest(
                origin = CaptureRequestOrigin.LOCAL_UI,
                operationPending = true,
                expectedPauseGeneration = 7L,
                currentPauseGeneration = 7L
            )
        )
        assertTrue(
            CaptureRequestSourcePolicy.canProcessServiceRequest(
                origin = CaptureRequestOrigin.MANAGER_COMMAND,
                operationPending = true,
                expectedPauseGeneration = 7L,
                currentPauseGeneration = 7L
            )
        )
    }

    @Test
    fun `start created before stop cannot resume later`() {
        assertFalse(
            CaptureRequestSourcePolicy.canProcessServiceRequest(
                origin = CaptureRequestOrigin.MANAGER_COMMAND,
                operationPending = true,
                expectedPauseGeneration = 6L,
                currentPauseGeneration = 7L
            )
        )
    }

    @Test
    fun `automatic or terminal request cannot be processed as explicit`() {
        assertFalse(
            CaptureRequestSourcePolicy.canProcessServiceRequest(
                origin = CaptureRequestOrigin.AUTOMATIC,
                operationPending = true,
                expectedPauseGeneration = 7L,
                currentPauseGeneration = 7L
            )
        )
        assertFalse(
            CaptureRequestSourcePolicy.canProcessServiceRequest(
                origin = CaptureRequestOrigin.LOCAL_UI,
                operationPending = false,
                expectedPauseGeneration = 7L,
                currentPauseGeneration = 7L
            )
        )
    }

    @Test
    fun `delayed permission launch requires every current token`() {
        assertTrue(
            canLaunch(
                origin = CaptureRequestOrigin.AUTOMATIC,
                retryTicketCurrent = true,
                operationPending = true,
                recoveryCurrent = true,
                explicitlyStopped = false,
                expectedGeneration = 4L,
                currentGeneration = 4L
            )
        )

        listOf(
            canLaunch(CaptureRequestOrigin.UNKNOWN, true, true, true, false, 4L, 4L),
            canLaunch(CaptureRequestOrigin.AUTOMATIC, false, true, true, false, 4L, 4L),
            canLaunch(CaptureRequestOrigin.AUTOMATIC, true, false, true, false, 4L, 4L),
            canLaunch(CaptureRequestOrigin.AUTOMATIC, true, true, false, false, 4L, 4L),
            canLaunch(CaptureRequestOrigin.AUTOMATIC, true, true, true, true, 4L, 4L),
            canLaunch(CaptureRequestOrigin.AUTOMATIC, true, true, true, false, 4L, 5L)
        ).forEach(::assertFalse)
    }

    @Test
    fun `only a current local UI failure may show Agent UI`() {
        assertTrue(
            CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = CaptureRequestOrigin.LOCAL_UI,
                explicitlyStopped = false,
                expectedPauseGeneration = 3L,
                currentPauseGeneration = 3L
            )
        )
        assertFalse(
            CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = CaptureRequestOrigin.MANAGER_COMMAND,
                explicitlyStopped = false,
                expectedPauseGeneration = 3L,
                currentPauseGeneration = 3L
            )
        )
        assertFalse(
            CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = CaptureRequestOrigin.AUTOMATIC,
                explicitlyStopped = false,
                expectedPauseGeneration = 3L,
                currentPauseGeneration = 3L
            )
        )
        assertFalse(
            CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = CaptureRequestOrigin.LOCAL_UI,
                explicitlyStopped = true,
                expectedPauseGeneration = 3L,
                currentPauseGeneration = 3L
            )
        )
        assertFalse(
            CaptureRequestSourcePolicy.shouldShowAgentUi(
                origin = CaptureRequestOrigin.LOCAL_UI,
                explicitlyStopped = false,
                expectedPauseGeneration = 3L,
                currentPauseGeneration = 4L
            )
        )
    }

    @Test
    fun `stopped capture does not enqueue redundant cleanup before restart`() {
        assertFalse(
            CaptureRequestSourcePolicy
                .shouldStopCaptureBeforeStart(
                    serviceAlive = false,
                    cleanupInProgress = false,
                    captureState = "STOPPED"
                )
        )
        assertFalse(
            CaptureRequestSourcePolicy
                .shouldStopCaptureBeforeStart(
                    serviceAlive = false,
                    cleanupInProgress = false,
                    captureState = "IDLE"
                )
        )
        assertTrue(
            CaptureRequestSourcePolicy
                .shouldStopCaptureBeforeStart(
                    serviceAlive = true,
                    cleanupInProgress = false,
                    captureState = "RUNNING"
                )
        )
        assertTrue(
            CaptureRequestSourcePolicy
                .shouldStopCaptureBeforeStart(
                    serviceAlive = false,
                    cleanupInProgress = true,
                    captureState = "STOPPED"
                )
        )
    }

    @Test
    fun `fresh explicit start supersedes older explicit request`() {
        assertFalse(
            CaptureRequestSourcePolicy.shouldKeepPendingRecovery(
                pendingPriority = 100,
                incomingPriority = 100,
                pendingDueAtElapsedMs = 1_000L,
                incomingDueAtElapsedMs = 1_100L,
                pendingOperationId = "start-before-stop",
                incomingOperationId = "start-after-stop",
                incomingExplicit = true
            )
        )
    }

    @Test
    fun `automatic earlier recovery and higher priority remain serialized`() {
        assertTrue(
            CaptureRequestSourcePolicy.shouldKeepPendingRecovery(
                pendingPriority = 20,
                incomingPriority = 20,
                pendingDueAtElapsedMs = 1_000L,
                incomingDueAtElapsedMs = 1_100L,
                pendingOperationId = "",
                incomingOperationId = "",
                incomingExplicit = false
            )
        )
        assertTrue(
            CaptureRequestSourcePolicy.shouldKeepPendingRecovery(
                pendingPriority = 100,
                incomingPriority = 20,
                pendingDueAtElapsedMs = 2_000L,
                incomingDueAtElapsedMs = 1_000L,
                pendingOperationId = "",
                incomingOperationId = "",
                incomingExplicit = false
            )
        )
    }

    @Test
    fun `late stop cancellation cannot cancel a newer explicit start`() {
        assertTrue(
            CaptureRequestSourcePolicy
                .isStopCancellationCurrent(
                    expectedStopGeneration = 8L,
                    currentPauseGeneration = 8L
                )
        )
        assertFalse(
            CaptureRequestSourcePolicy
                .isStopCancellationCurrent(
                    expectedStopGeneration = 8L,
                    currentPauseGeneration = 9L
                )
        )
    }

    @Test
    fun `manager command cannot resume manual stop without explicit intent`() {
        assertFalse(
            CaptureRequestSourcePolicy
                .canProcessManagerCaptureCommand(
                    manuallyStopped = true,
                    explicitlyAllowedByManager = false
                )
        )
        assertTrue(
            CaptureRequestSourcePolicy
                .canProcessManagerCaptureCommand(
                    manuallyStopped = true,
                    explicitlyAllowedByManager = true
                )
        )
        assertTrue(
            CaptureRequestSourcePolicy
                .canProcessManagerCaptureCommand(
                    manuallyStopped = false,
                    explicitlyAllowedByManager = false
                )
        )
    }

    @Test
    fun `capture stop before enqueue keeps original generation`() {
        val snapshot = CaptureRequestPauseSnapshot(
            pauseGeneration = 6L,
            captureIntentSessionId = "session-1",
            explicitlyStopped = false
        )
        val acceptedGeneration =
            CaptureRequestSourcePolicy
                .acceptedManagerRequestGeneration(
                    snapshot = snapshot,
                    explicitlyAllowedByManager = false
                )

        assertEquals(6L, acceptedGeneration)
        assertFalse(
            CaptureRequestSourcePolicy
                .canProcessServiceRequest(
                    origin =
                        CaptureRequestOrigin.MANAGER_COMMAND,
                    operationPending = true,
                    expectedPauseGeneration =
                        acceptedGeneration!!,
                    currentPauseGeneration = 7L
                )
        )
    }

    @Test
    fun `dispatch cannot replace accepted generation with newer stop generation`() {
        assertEquals(
            6L,
            CaptureRequestSourcePolicy
                .pauseGenerationForDispatch(
                    acceptedPauseGeneration = 6L,
                    currentPauseGeneration = 7L
                )
        )
    }

    @Test
    fun `explicit manager start after stop preserves stopped generation`() {
        val snapshot = CaptureRequestPauseSnapshot(
            pauseGeneration = 7L,
            captureIntentSessionId = "session-1",
            explicitlyStopped = true
        )
        val acceptedGeneration =
            CaptureRequestSourcePolicy
                .acceptedManagerRequestGeneration(
                    snapshot = snapshot,
                    explicitlyAllowedByManager = true,
                    expectedCaptureIntentSessionId =
                        "session-1",
                    expectedCaptureIntentRevision = 7L
                )

        assertEquals(7L, acceptedGeneration)
        assertTrue(
            CaptureRequestSourcePolicy
                .canProcessServiceRequest(
                    origin =
                        CaptureRequestOrigin.MANAGER_COMMAND,
                    operationPending = true,
                    expectedPauseGeneration =
                        acceptedGeneration!!,
                    currentPauseGeneration = 7L
                )
        )
    }

    @Test
    fun `unmarked manager command at stop has no accepted generation`() {
        assertEquals(
            null,
            CaptureRequestSourcePolicy
                .acceptedManagerRequestGeneration(
                    snapshot =
                        CaptureRequestPauseSnapshot(
                            pauseGeneration = 7L,
                            captureIntentSessionId =
                                "session-1",
                            explicitlyStopped = true
                        ),
                    explicitlyAllowedByManager = false
                )
        )
    }

    @Test
    fun `delayed manager request with stale capture session is rejected`() {
        val snapshot = CaptureRequestPauseSnapshot(
            pauseGeneration = 8L,
            captureIntentSessionId = "session-2",
            explicitlyStopped = true
        )

        assertEquals(
            null,
            CaptureRequestSourcePolicy
                .acceptedManagerRequestGeneration(
                    snapshot = snapshot,
                    explicitlyAllowedByManager = true,
                    expectedCaptureIntentSessionId =
                        "session-1",
                    expectedCaptureIntentRevision = 7L
                )
        )
        assertEquals(
            null,
            CaptureRequestSourcePolicy
                .acceptedManagerRequestGeneration(
                    snapshot = snapshot,
                    explicitlyAllowedByManager = true,
                    expectedCaptureIntentSessionId =
                        "session-2",
                    expectedCaptureIntentRevision = 7L
                )
        )
    }

    @Test
    fun `old manager without session cannot resume current stop`() {
        assertEquals(
            null,
            CaptureRequestSourcePolicy
                .acceptedManagerRequestGeneration(
                    snapshot =
                        CaptureRequestPauseSnapshot(
                            pauseGeneration = 8L,
                            captureIntentSessionId =
                                "session-2",
                            explicitlyStopped = true
                        ),
                    explicitlyAllowedByManager = true
                )
        )
    }

    @Test
    fun `manager intent parser accepts only complete nonnegative integer contract`() {
        val valid =
            buildManagerCaptureCommandIntent(
                bodyValid = true,
                allowManualStopResume = true,
                hasExpectedCaptureIntentSessionId = true,
                expectedCaptureIntentSessionId =
                    " session-7 ",
                hasExpectedCaptureIntentRevision = true,
                expectedCaptureIntentRevision = 12L
            )
        assertTrue(valid.captureIntentContractValid)
        assertEquals(
            "session-7",
            valid.expectedCaptureIntentSessionId
        )
        assertEquals(
            12L,
            valid.expectedCaptureIntentRevision
        )

        listOf(
            "12",
            null,
            -1L,
            12.0,
            true,
            BigInteger("9223372036854775808")
        ).forEach { revision ->
            assertFalse(
                buildManagerCaptureCommandIntent(
                    bodyValid = true,
                    allowManualStopResume = true,
                    hasExpectedCaptureIntentSessionId =
                        true,
                    expectedCaptureIntentSessionId =
                        "session-7",
                    hasExpectedCaptureIntentRevision =
                        true,
                    expectedCaptureIntentRevision =
                        revision
                ).captureIntentContractValid
            )
        }
    }

    @Test
    fun `partial or malformed intent cannot authorize explicit resume`() {
        listOf(
            buildManagerCaptureCommandIntent(
                bodyValid = true,
                allowManualStopResume = true,
                hasExpectedCaptureIntentSessionId =
                    true,
                expectedCaptureIntentSessionId =
                    "session-7",
                hasExpectedCaptureIntentRevision =
                    false,
                expectedCaptureIntentRevision = null
            ),
            buildManagerCaptureCommandIntent(
                bodyValid = true,
                allowManualStopResume = true,
                hasExpectedCaptureIntentSessionId =
                    false,
                expectedCaptureIntentSessionId = null,
                hasExpectedCaptureIntentRevision =
                    true,
                expectedCaptureIntentRevision = 12L
            ),
            buildManagerCaptureCommandIntent(
                bodyValid = false,
                allowManualStopResume = true,
                hasExpectedCaptureIntentSessionId =
                    false,
                expectedCaptureIntentSessionId = null,
                hasExpectedCaptureIntentRevision =
                    false,
                expectedCaptureIntentRevision = null
            )
        ).forEach { intent ->
            assertEquals(
                null,
                CaptureRequestSourcePolicy
                    .acceptedManagerRequestGeneration(
                        snapshot =
                            CaptureRequestPauseSnapshot(
                                pauseGeneration = 12L,
                                captureIntentSessionId =
                                    "session-7",
                                explicitlyStopped = true
                            ),
                        explicitlyAllowedByManager =
                            intent
                                .allowManualStopResume,
                        expectedCaptureIntentSessionId =
                            intent
                                .expectedCaptureIntentSessionId,
                        expectedCaptureIntentRevision =
                            intent
                                .expectedCaptureIntentRevision,
                        captureIntentContractValid =
                            intent
                                .captureIntentContractValid
                    )
            )
        }
    }

    @Test
    fun `auto pause status snapshot keeps one revision observation`() {
        val snapshot =
            AutoCapturePausePolicy
                .createStatusSnapshot(
                    pauseUntilMs =
                        Long.MAX_VALUE,
                    reason = "MANUAL_STOP",
                    captureIntentSessionId =
                        "session-7",
                    captureIntentRevision = 12L,
                    nowMs = 5_000L
                )

        assertTrue(snapshot.paused)
        assertTrue(snapshot.indefinite)
        assertEquals("MANUAL_STOP", snapshot.reason)
        assertEquals("session-7", snapshot.captureIntentSessionId)
        assertEquals(12L, snapshot.captureIntentRevision)
        assertEquals(Long.MAX_VALUE, snapshot.pauseUntilMs)
        assertEquals(Long.MAX_VALUE, snapshot.remainingMs)
    }

    private fun canLaunch(
        origin: CaptureRequestOrigin,
        retryTicketCurrent: Boolean,
        operationPending: Boolean,
        recoveryCurrent: Boolean,
        explicitlyStopped: Boolean,
        expectedGeneration: Long,
        currentGeneration: Long
    ): Boolean {
        return CaptureRequestSourcePolicy.canLaunchPermissionActivity(
            origin = origin,
            retryTicketCurrent = retryTicketCurrent,
            operationPending = operationPending,
            recoveryCurrent = recoveryCurrent,
            explicitlyStopped = explicitlyStopped,
            expectedPauseGeneration = expectedGeneration,
            currentPauseGeneration = currentGeneration
        )
    }
}
