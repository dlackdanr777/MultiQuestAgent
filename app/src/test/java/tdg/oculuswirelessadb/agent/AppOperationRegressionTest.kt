package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch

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
    fun stopCancelsOnlyTargetedPendingContent() {
        val store = AgentOperationStore
        val lesson =
            store.begin(
                AgentOperationStore.TYPE_APP_COMMAND,
                "lesson"
            )
        val other =
            store.begin(
                AgentOperationStore.TYPE_APP_COMMAND,
                "other"
            )

        assertEquals(
            listOf(lesson),
            store.cancelPendingAppCommandsForTarget(
                "LESSON",
                "stop_target"
            )
        )
        assertEquals(
            AgentOperationStore.STATE_CANCELLED,
            store.stateOf(lesson)
        )
        assertTrue(store.isPending(other))

        assertEquals(
            listOf(other),
            store.cancelPendingAppCommands(
                "stop_all"
            )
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
}
