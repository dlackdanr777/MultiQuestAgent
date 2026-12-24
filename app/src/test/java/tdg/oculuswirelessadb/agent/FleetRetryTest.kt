package tdg.oculuswirelessadb.agent

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetRetryTest {
    @Test
    fun lateLooperCannotSendAfterCancellation() {
        val version = AtomicLong(3)
        val cancelled =
            LaunchDispatchFence(version, 3)
        assertTrue(
            cancelled.cancelBeforeSend()
        )
        assertFalse(cancelled.beginSend())

        val inFlight =
            LaunchDispatchFence(version, 3)
        assertTrue(inFlight.beginSend())
        assertFalse(
            inFlight.cancelBeforeSend()
        )
    }

    @Test
    fun cancellationWaitsForCommittedLaunchSend() {
        val version =
            AtomicLong(3)
        val fence =
            LaunchDispatchFence(
                version,
                3
            )
        assertTrue(
            fence.beginSend()
        )
        val started =
            CountDownLatch(1)
        val finished =
            CountDownLatch(1)
        val thread =
            Thread {
                started.countDown()
                fence.cancelAndAwait()
                finished.countDown()
            }
        thread.start()
        assertTrue(
            started.await(
                1,
                TimeUnit.SECONDS
            )
        )
        assertFalse(
            finished.await(
                100,
                TimeUnit.MILLISECONDS
            )
        )
        fence.finishSend()
        assertTrue(
            finished.await(
                1,
                TimeUnit.SECONDS
            )
        )
        thread.join(1_000)
        assertFalse(
            thread.isAlive
        )
    }

    @Test
    fun receiptIsBoundToTheLastLaunchAndExpires() {
        val version = AtomicLong(3)
        val receipt =
            LaunchDispatchFence.Receipt(
                "op",
                "lesson",
                3,
                100
            )
        assertFalse(
            receipt.claim(
                "other",
                "lesson",
                101,
                version
            )
        )
        assertFalse(
            receipt.claim(
                "op",
                "other",
                101,
                version
            )
        )
        assertFalse(
            receipt.claim(
                "op",
                "lesson",
                99,
                version
            )
        )
        assertFalse(
            receipt.claim(
                "op",
                "lesson",
                60_100,
                version
            )
        )
        assertTrue(
            receipt.claim(
                "op",
                "lesson",
                60_099,
                version
            )
        )
        assertFalse(
            receipt.claim(
                "op",
                "lesson",
                60_099,
                version
            )
        )

        val pending =
            LaunchDispatchFence(
                version,
                4
            )
        version.incrementAndGet()
        assertFalse(pending.beginSend())
        assertFalse(
            pending.cancelBeforeSend()
        )
    }

    @Test
    fun onlyLatestUnsentFailureMayBeRetried() {
        val store = AgentOperationStore

        fun claim(
            operationId: String
        ) =
            store
                .claimLatestUnsentLaunch(
                    operationId,
                    "lesson"
                ) {
                    true
                }

        fun unsent(): String {
            val operationId =
                store.begin(
                    store.TYPE_LAUNCH,
                    "lesson"
                )
            assertFalse(claim(operationId))
            store.fail(
                operationId,
                "launch_not_sent",
                true
            )
            return operationId
        }

        val operationId = unsent()
        assertFalse(
            store.claimLatestUnsentLaunch(
                operationId,
                "other"
            ) {
                true
            }
        )
        assertFalse(
            store.claimLatestUnsentLaunch(
                operationId,
                "lesson"
            ) {
                false
            }
        )
        assertTrue(claim(operationId))
        assertFalse(claim(operationId))

        val late = unsent()
        store.completeLatestLaunchForPackage(
            "lesson",
            "active"
        )
        assertFalse(claim(late))

        val prior = unsent()
        val stop =
            store.begin(
                store.TYPE_STOP_ALL
            )
        assertFalse(claim(prior))
        store.complete(stop)

        val timeout =
            store.begin(
                store.TYPE_LAUNCH,
                "lesson"
            )
        store.fail(
            timeout,
            "app_active_ack_timeout",
            true
        )
        assertFalse(claim(timeout))
    }
}
