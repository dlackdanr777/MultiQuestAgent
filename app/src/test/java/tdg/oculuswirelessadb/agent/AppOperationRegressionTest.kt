package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AppOperationRegressionTest {
    @Test
    fun failedAndCancelledLaunchesNeverMaskANewRequest() {
        val store = AgentOperationStore
        val failed = store.begin(store.TYPE_LAUNCH, "lesson")
        assertTrue(store.canMergeLaunch(failed))
        store.fail(failed, "launch failure", retryable = true)
        assertFalse(store.canMergeLaunch(failed))
        val cancelled = store.begin(store.TYPE_LAUNCH, "lesson")
        store.cancel(cancelled)
        assertFalse(store.canMergeLaunch(cancelled))
        val completed = store.begin(store.TYPE_LAUNCH, "lesson")
        store.complete(completed, "active")
        assertTrue(store.canMergeLaunch(completed))
        assertFalse(store.canMergeLaunch("missing"))
        val stop = store.begin(store.TYPE_STOP_ALL)
        store.complete(stop, "sent")
        assertFalse(store.canMergeLaunch(stop))
    }

    @Test
    fun lateStopUsesOriginalReceiptAndDoesNotExtendItsLifetime() {
        val history = StopRequestHistory()
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        history.remember(first, "old", 1L)
        history.remember(second, "new", 2L)
        history.remember(first, "duplicate", 3L)
        assertEquals("old", history.find(first, 120000L))
        assertEquals("new", history.find(second, 120001L))
        assertNull(history.find(first, 120001L))
    }

    @Test
    fun stopIdMustBeLowerCaseHexWithExactLength() {
        assertTrue(StopRequestHistory.valid("0a".repeat(16)))
        listOf(null, 123, true, "", "g".repeat(32), "0".repeat(33)).forEach {
            assertFalse(StopRequestHistory.valid(it))
        }
    }

    @Test
    fun newContentCancelsOlderPendingContentRetries() {
        val store = AgentOperationStore
        val old = store.begin(
            AgentOperationStore.TYPE_APP_COMMAND,
            "lesson"
        )
        val current = store.begin(
            AgentOperationStore.TYPE_APP_COMMAND,
            "lesson"
        )
        val completedLaunch = store.begin(
            AgentOperationStore.TYPE_LAUNCH,
            "lesson"
        )
        store.complete(completedLaunch)

        assertEquals(
            listOf(old),
            store.cancelPendingAppCommandsExcept(
                current
            )
        )
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(old)
        )
        assertTrue(store.isPending(current))
        assertEquals(
            AgentOperationStore.STATE_COMPLETED,
            store.stateOf(completedLaunch)
        )
        store.cancel(current)
    }

    @Test
    fun cancelledContentReplayKeepsTheNewContentCurrent() {
        val store = AgentOperationStore
        val oldRequestId =
            "content-old-${System.nanoTime()}"
        val newRequestId =
            "content-new-${System.nanoTime()}"

        val old =
            store.admitAppCommand(
                oldRequestId,
                "lesson",
                "goStage",
                """{"lesson":1}""",
                1_000L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            old.state
        )

        val current =
            store.admitAppCommand(
                newRequestId,
                "lesson",
                "goStage",
                """{"lesson":2}""",
                1_001L
            )
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(old.operationId)
        )

        val replay =
            store.admitAppCommand(
                oldRequestId,
                "lesson",
                "goStage",
                """{"lesson":1}""",
                1_002L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.STALE,
            replay.state
        )
        assertEquals(
            old.operationId,
            replay.operationId
        )
        assertTrue(
            store.isPending(
                current.operationId
            )
        )
        store.cancel(current.operationId)
    }

    @Test
    fun staleLaunchAndConflictingPayloadCannotReplaceCurrentContent() {
        val store = AgentOperationStore
        val oldRequestId =
            "launch-old-${System.nanoTime()}"
        val newRequestId =
            "launch-new-${System.nanoTime()}"
        store.admitAppCommand(
            oldRequestId,
            "lesson",
            "goStage",
            """{"lesson":1}""",
            2_000L
        )
        val current =
            store.admitAppCommand(
                newRequestId,
                "lesson",
                "goStage",
                """{"lesson":2}""",
                2_001L
            )

        val stale =
            store.admitContentLaunch(
                oldRequestId,
                "lesson",
                """{"lesson":1}""",
                "HTTP_LAUNCH_FAST",
                2_002L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.STALE,
            stale.state
        )

        val conflict =
            store.admitAppCommand(
                newRequestId,
                "lesson",
                "goStage",
                """{"lesson":999}""",
                2_003L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.CONFLICT,
            conflict.state
        )
        assertTrue(
            store.isPending(
                current.operationId
            )
        )

        val currentLaunch =
            store.admitContentLaunch(
                newRequestId,
                "lesson",
                """{"lesson":2}""",
                "HTTP_LAUNCH_FAST",
                2_004L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            currentLaunch.state
        )
        val duplicateLaunch =
            store.admitContentLaunch(
                newRequestId,
                "lesson",
                """{"lesson":2}""",
                "HTTP_LAUNCH_FAST",
                2_005L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.DUPLICATE,
            duplicateLaunch.state
        )
        assertEquals(
            currentLaunch.operationId,
            duplicateLaunch.operationId
        )
        store.cancel(currentLaunch.operationId)
        store.cancel(current.operationId)
    }

    @Test
    fun stopRevokesBothHalvesOfAContentPair() {
        val store = AgentOperationStore
        val appThenLaunchId =
            "stop-pair-app-${System.nanoTime()}"
        val app =
            store.admitAppCommand(
                appThenLaunchId,
                "lesson",
                "goStage",
                """{"lesson":1}""",
                3_000L
            )
        store.complete(app.operationId)
        store.cancelPendingAppCommandsForTarget(
            "lesson",
            "stop_after_app"
        )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.STALE,
            store.admitContentLaunch(
                appThenLaunchId,
                "lesson",
                """{"lesson":1}""",
                "HTTP_LAUNCH_FAST",
                3_001L
            ).state
        )

        val launchThenAppId =
            "stop-pair-launch-${System.nanoTime()}"
        val launch =
            store.admitContentLaunch(
                launchThenAppId,
                "lesson",
                """{"lesson":2}""",
                "HTTP_LAUNCH_FAST",
                3_002L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            launch.state
        )
        store.cancelPendingLaunchForPackage(
            "lesson",
            "stop_after_launch"
        )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.STALE,
            store.admitAppCommand(
                launchThenAppId,
                "lesson",
                "goStage",
                """{"lesson":2}""",
                3_003L
            ).state
        )
    }

    @Test
    fun appDispatchReservationLosesToCancellation() {
        val store = AgentOperationStore
        val operationId =
            store.begin(
                AgentOperationStore.TYPE_APP_COMMAND,
                "lesson"
            )
        assertTrue(
            store.tryBeginAppCommandDispatch(
                operationId
            )
        )
        assertFalse(
            store.tryBeginAppCommandDispatch(
                operationId
            )
        )
        store.cancel(
            operationId,
            "new_content_or_stop"
        )
        assertFalse(
            store.confirmAppCommandDispatch(
                operationId
            )
        )
        store.finishAppCommandDispatch(
            operationId
        )
    }

    @Test
    fun sameLaunchIdWithDifferentPayloadConflicts() {
        val store = AgentOperationStore
        val requestId =
            "launch-fingerprint-${System.nanoTime()}"
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            store.admitContentLaunch(
                requestId,
                "lesson",
                """{"lesson":1}""",
                "HTTP_LAUNCH_FAST",
                4_000L
            ).state
        )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.CONFLICT,
            store.admitContentLaunch(
                requestId,
                "lesson",
                """{"lesson":2}""",
                "HTTP_LAUNCH_FAST",
                4_001L
            ).state
        )
    }

    @Test
    fun launchAndAppCanArriveInEitherOrder() {
        val store = AgentOperationStore
        val launchFirstId =
            "launch-first-${System.nanoTime()}"
        val launch =
            store.admitContentLaunch(
                launchFirstId,
                "lesson",
                """{"lesson":1}""",
                "HTTP_LAUNCH_FAST",
                9_000L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            launch.state
        )
        val launchFirstApp =
            store.admitAppCommand(
                launchFirstId,
                "lesson",
                "select",
                """{"lesson":1}""",
                9_001L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            launchFirstApp.state
        )

        val appFirstId =
            "app-first-${System.nanoTime()}"
        val app =
            store.admitAppCommand(
                appFirstId,
                "lesson",
                "select",
                """{"lesson":2}""",
                9_002L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            app.state
        )
        val appFirstLaunch =
            store.admitContentLaunch(
                appFirstId,
                "lesson",
                """{"lesson":2}""",
                "HTTP_LAUNCH_FAST",
                9_003L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            appFirstLaunch.state
        )
        assertTrue(
            store.isPending(
                app.operationId
            )
        )
        assertTrue(
            store.isPending(
                appFirstLaunch.operationId
            )
        )
        store.cancelPendingAppCommands(
            "stop"
        )
        store.cancelPendingLaunches(
            "stop"
        )
    }

    @Test
    fun receiptExpiryKeepsSixtySecondLimit() {
        val store = AgentOperationStore
        val requestId =
            "receipt-expiry-${System.nanoTime()}"
        val initial =
            store.admitAppCommand(
                requestId,
                "lesson",
                "select",
                """{"lesson":1}""",
                20_000L
            )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            initial.state
        )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.DUPLICATE,
            store.admitAppCommand(
                requestId,
                "lesson",
                "select",
                """{"lesson":1}""",
                79_999L
            ).state
        )
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            store.admitAppCommand(
                requestId,
                "lesson",
                "select",
                """{"lesson":1}""",
                80_000L
            ).state
        )
    }

    @Test
    fun receiptCapacityEvictsOldestWithoutKeepingParallelStore() {
        val store = AgentOperationStore
        val prefix =
            "receipt-capacity-${System.nanoTime()}-"
        val first =
            "$prefix-first"
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            store.admitAppCommand(
                first,
                "lesson",
                "select",
                """{"lesson":0}""",
                30_000L
            ).state
        )
        for (index in 1..100) {
            store.admitAppCommand(
                "$prefix$index",
                "lesson",
                "select",
                """{"lesson":$index}""",
                30_000L + index
            )
        }
        assertEquals(
            AgentOperationStore.ContentAdmissionState.NEW,
            store.admitAppCommand(
                first,
                "lesson",
                "select",
                """{"lesson":0}""",
                30_200L
            ).state
        )
    }

    @Test
    fun receivedLessonAckCanOnlyAdvanceToApplied() {
        val store = AgentOperationStore
        val requestId =
            "lesson-ack-${System.nanoTime()}"
        val admission =
            store.admitAppCommand(
                requestId,
                "lesson",
                "select",
                """{"lesson":3}""",
                10_000L
            )
        store.markDispatched(
            admission.operationId
        )

        assertTrue(
            store.recordLessonAck(
                admission.operationId,
                "lesson",
                "select",
                requestId,
                "received",
                "",
                10_001L
            )
        )
        assertEquals(
            AgentOperationStore.STATE_COMPLETED,
            store.stateOf(
                admission.operationId
            )
        )
        assertTrue(
            store.recordLessonAck(
                admission.operationId,
                "lesson",
                "select",
                requestId,
                "applied",
                "",
                10_002L
            )
        )
        assertEquals(
            "COMMAND_ACK_applied",
            store.messageOf(
                admission.operationId
            )
        )

        assertFalse(
            store.recordLessonAck(
                admission.operationId,
                "lesson",
                "select",
                requestId,
                "rejected",
                "",
                10_003L
            )
        )
        assertFalse(
            store.recordLessonAck(
                admission.operationId,
                "other",
                "select",
                requestId,
                "applied",
                "",
                10_004L
            )
        )
    }

    @Test
    fun rejectedLessonCanBeRetriedOnceOnly() {
        val store = AgentOperationStore
        val requestId =
            "lesson-reject-${System.nanoTime()}"
        val admission =
            store.admitAppCommand(
                requestId,
                "lesson",
                "select",
                """{"lesson":4}""",
                11_000L
            )
        store.markDispatched(
            admission.operationId
        )

        assertTrue(
            store.recordLessonAck(
                admission.operationId,
                "lesson",
                "select",
                requestId,
                "rejected",
                "lesson app rejected",
                11_001L
            )
        )
        val replay =
            store.claimRejectedLesson(
                admission.operationId,
                "lesson",
                "select",
                requestId,
                11_002L
            )
        requireNotNull(replay)
        assertEquals(
            """{"lesson":4}""",
            replay.payload
        )
        assertNull(
            store.claimRejectedLesson(
                admission.operationId,
                "lesson",
                "select",
                requestId,
                11_003L
            )
        )
        assertTrue(
            store.isPending(
                replay.operationId
            )
        )

        store.cancel(
            replay.operationId,
            "stop"
        )
        assertFalse(
            store.recordLessonAck(
                replay.operationId,
                "lesson",
                "select",
                requestId,
                "applied",
                "",
                11_004L
            )
        )
    }

    @Test
    fun unknownAndErrorLessonAckAreUnretryable() {
        val store = AgentOperationStore
        listOf(
            "unknown",
            "error"
        ).forEachIndexed {
                index,
                status ->
            val requestId =
                "lesson-$status-${System.nanoTime()}"
            val admission =
                store.admitAppCommand(
                    requestId,
                    "lesson",
                    "select",
                    """{"lesson":$index}""",
                    12_000L +
                        index
                )
            assertTrue(
                store.recordLessonAck(
                    admission.operationId,
                    "lesson",
                    "select",
                    requestId,
                    status,
                    "",
                    12_100L +
                        index
                )
            )
            val operationState =
                store.stateOf(
                    admission.operationId
                )
            assertEquals(
                AgentOperationStore.STATE_FAILED,
                operationState
            )
            assertNull(
                store.claimRejectedLesson(
                    admission.operationId,
                    "lesson",
                    "select",
                    requestId,
                    12_101L +
                        index
                )
            )
        }
    }

    @Test
    fun stopCancelsOnlyTargetedPendingContent() {
        val store = AgentOperationStore
        val target =
            "stop-target-${System.nanoTime()}"
        val lesson =
            store.begin(
                AgentOperationStore.TYPE_APP_COMMAND,
                target
            )
        val other =
            store.begin(
                AgentOperationStore.TYPE_APP_COMMAND,
                "other-$target"
            )

        assertEquals(
            listOf(lesson),
            store.cancelPendingAppCommandsForTarget(
                target.uppercase(),
                "stop_target"
            )
        )
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(lesson)
        )
        assertTrue(store.isPending(other))

        assertTrue(
            store.cancelPendingAppCommands(
                "stop_all"
            ).contains(other)
        )
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(other)
        )
    }

    @Test
    fun concurrentDuplicateContentHasOneNewAdmission() {
        val store = AgentOperationStore
        val requestId =
            "content-race-${System.nanoTime()}"
        val ready =
            CountDownLatch(1)
        val outcomes =
            Collections.synchronizedList(
                mutableListOf<
                    AgentOperationStore.ContentAdmission
                >()
            )
        val threads =
            (1..16).map {
                Thread {
                    ready.await()
                    outcomes +=
                        store.admitAppCommand(
                            requestId,
                            "lesson",
                            "goStage",
                            """{"lesson":8}""",
                            5_000L
                        )
                }
            }
        threads.forEach(Thread::start)
        ready.countDown()
        threads.forEach {
            it.join(5_000)
            assertFalse(it.isAlive)
        }

        assertEquals(
            1,
            outcomes.count {
                it.state ==
                    AgentOperationStore
                        .ContentAdmissionState.NEW
            }
        )
        assertEquals(
            15,
            outcomes.count {
                it.state ==
                    AgentOperationStore
                        .ContentAdmissionState.DUPLICATE
            }
        )
        assertEquals(
            1,
            outcomes
                .map {
                    it.operationId
                }
                .toSet()
                .size
        )
        store.cancel(outcomes.first().operationId)
    }

    @Test
    fun cancellationWaitsForTerminalInFlightBroadcast() {
        val store = AgentOperationStore
        val requestId =
            "dispatch-wait-${System.nanoTime()}"
        val admission =
            store.admitAppCommand(
                requestId,
                "dispatch-wait",
                "select",
                """{"lesson":9}""",
                5_000L
            )
        assertTrue(
            store.tryBeginAppCommandDispatch(
                admission.operationId
            )
        )
        assertTrue(
            store.confirmAppCommandDispatch(
                admission.operationId
            )
        )
        store.complete(
            admission.operationId,
            "COMMAND_ACK_received"
        )

        val cancellationStarted =
            CountDownLatch(1)
        val cancellationFinished =
            CountDownLatch(1)
        val canceller =
            Thread {
                cancellationStarted.countDown()
                store.cancelPendingAppCommandsForTarget(
                    "DISPATCH-WAIT",
                    "stop_test"
                )
                cancellationFinished.countDown()
            }
        canceller.start()
        assertTrue(
            cancellationStarted.await(
                1,
                java.util.concurrent.TimeUnit.SECONDS
            )
        )
        assertFalse(
            cancellationFinished.await(
                100,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
        )

        store.finishAppCommandDispatch(
            admission.operationId
        )
        assertTrue(
            cancellationFinished.await(
                1,
                java.util.concurrent.TimeUnit.SECONDS
            )
        )
        canceller.join(1_000)
        assertFalse(canceller.isAlive)
        assertEquals(
            AgentOperationStore.STATE_COMPLETED,
            store.stateOf(
                admission.operationId
            )
        )
    }

    @Test
    fun launchCancellationWaitsForPairedAppBroadcast() {
        val store = AgentOperationStore
        val requestId =
            "launch-wait-${System.nanoTime()}"
        val app =
            store.admitAppCommand(
                requestId,
                "launch-wait",
                "select",
                """{"lesson":9}""",
                5_000L
            )
        val launch =
            store.admitContentLaunch(
                requestId,
                "launch-wait",
                """{"lesson":9}""",
                "HTTP_LAUNCH_FAST",
                5_001L
            )
        assertTrue(
            store.tryBeginAppCommandDispatch(
                app.operationId
            )
        )
        assertTrue(
            store.confirmAppCommandDispatch(
                app.operationId
            )
        )

        val finished =
            CountDownLatch(1)
        val canceller =
            Thread {
                store.cancelPendingLaunches(
                    "new_launch"
                )
                finished.countDown()
            }
        canceller.start()
        assertFalse(
            finished.await(
                100,
                TimeUnit.MILLISECONDS
            )
        )
        store.finishAppCommandDispatch(
            app.operationId
        )
        assertTrue(
            finished.await(
                1,
                TimeUnit.SECONDS
            )
        )
        canceller.join(1_000)
        assertFalse(canceller.isAlive)
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(
                launch.operationId
            )
        )
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(
                app.operationId
            )
        )
    }

    @Test
    fun pruningDoesNotReleaseInFlightDispatchLatch() {
        val store = AgentOperationStore
        val operationId =
            store.begin(
                AgentOperationStore.TYPE_APP_COMMAND,
                "prune-dispatch"
            )
        assertTrue(
            store.tryBeginAppCommandDispatch(
                operationId
            )
        )
        assertTrue(
            store.confirmAppCommandDispatch(
                operationId
            )
        )
        store.cancel(
            operationId,
            "stop_before_send"
        )
        repeat(110) {
            store.complete(
                store.begin(
                    AgentOperationStore.TYPE_WAKE
                )
            )
        }
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(
                operationId
            )
        )

        val finished =
            CountDownLatch(1)
        val canceller =
            Thread {
                store.cancelPendingAppCommands(
                    "stop_wait"
                )
                finished.countDown()
            }
        canceller.start()
        assertFalse(
            finished.await(
                100,
                TimeUnit.MILLISECONDS
            )
        )
        store.finishAppCommandDispatch(
            operationId
        )
        assertTrue(
            finished.await(
                1,
                TimeUnit.SECONDS
            )
        )
        canceller.join(1_000)
        assertFalse(canceller.isAlive)
    }

    @Test
    fun correlatedAckCanResolveProvisionalTimeout() {
        val store = AgentOperationStore
        val requestId =
            "timeout-ack-${System.nanoTime()}"
        val admission =
            store.admitAppCommand(
                requestId,
                "timeout-ack",
                "select",
                """{"lesson":10}""",
                10_000L
            )
        store.fail(
            admission.operationId,
            "app_command_ack_timeout",
            true
        )

        assertTrue(
            store.recordLessonAck(
                admission.operationId,
                "timeout-ack",
                "select",
                requestId,
                "received",
                "late receipt",
                10_001L
            )
        )
        assertTrue(
            store.recordLessonAck(
                admission.operationId,
                "timeout-ack",
                "select",
                requestId,
                "applied",
                "late apply",
                10_002L
            )
        )
        assertEquals(
            AgentOperationStore.STATE_COMPLETED,
            store.stateOf(
                admission.operationId
            )
        )
    }

    @Test
    fun correlatedErrorCanResolveProvisionalTimeout() {
        val store = AgentOperationStore
        val requestId =
            "timeout-error-${System.nanoTime()}"
        val admission =
            store.admitAppCommand(
                requestId,
                "timeout-error",
                "select",
                """{"lesson":11}""",
                10_000L
            )
        store.fail(
            admission.operationId,
            "app_command_ack_timeout",
            true
        )

        assertTrue(
            store.recordLessonAck(
                admission.operationId,
                "timeout-error",
                "select",
                requestId,
                "error",
                "late app error",
                10_001L
            )
        )
        assertEquals(
            AgentOperationStore.STATE_FAILED,
            store.stateOf(
                admission.operationId
            )
        )
        assertEquals(
            "COMMAND_ACK_error",
            store.messageOf(
                admission.operationId
            )
        )

        val unknownRequestId =
            "timeout-unknown-${System.nanoTime()}"
        val unknownAdmission =
            store.admitAppCommand(
                unknownRequestId,
                "timeout-unknown",
                "select",
                """{"lesson":12}""",
                10_002L
            )
        store.fail(
            unknownAdmission.operationId,
            "app_command_ack_timeout",
            true
        )
        assertTrue(
            store.recordLessonAck(
                unknownAdmission.operationId,
                "timeout-unknown",
                "select",
                unknownRequestId,
                "mystery",
                "late unknown",
                10_003L
            )
        )
        assertEquals(
            "unknown_command_ack",
            store.messageOf(
                unknownAdmission.operationId
            )
        )
    }
}
