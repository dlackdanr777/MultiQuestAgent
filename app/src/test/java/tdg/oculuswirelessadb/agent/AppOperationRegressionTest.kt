package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
