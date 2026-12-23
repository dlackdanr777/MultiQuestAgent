package tdg.oculuswirelessadb.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRtspKeyframeRequestsTest {
    @Test
    fun `disconnect cancels only that clients pending requests`() {
        val pending =
            PendingRtspKeyframeRequests<String>()
        pending.add(1L, "client-1-first")
        pending.add(1L, "client-1-second")
        pending.add(2L, "client-2-first")

        assertEquals(
            setOf(
                "client-1-first",
                "client-1-second"
            ),
            pending.cancelClient(1L).toSet()
        )
        assertFalse(
            pending.consume(1L, "client-1-first")
        )
        assertTrue(
            pending.consume(2L, "client-2-first")
        )
        assertEquals(0, pending.count())
    }

    @Test
    fun `cleanup cancels every delayed request`() {
        val pending =
            PendingRtspKeyframeRequests<String>()
        pending.add(1L, "first")
        pending.add(2L, "second")

        assertEquals(
            setOf("first", "second"),
            pending.cancelAll().toSet()
        )
        assertEquals(0, pending.count())
    }
}
