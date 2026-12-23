package tdg.oculuswirelessadb.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspClientLifecyclePolicyTest {
    @Test
    fun `close between play and connect notification suppresses late callback`() {
        val play =
            RtspClientLifecyclePolicy.beginPlay(
                RtspClientLifecycleState()
            )

        assertTrue(play.accepted)
        assertTrue(play.state.isPlaying)

        val close =
            RtspClientLifecyclePolicy.close(
                play.state
            )
        val lateConnect =
            RtspClientLifecyclePolicy.notifyConnected(
                close.state
            )

        assertTrue(close.state.isClosed)
        assertFalse(close.state.isPlaying)
        assertNull(close.callback)
        assertFalse(lateConnect.accepted)
        assertNull(lateConnect.callback)
    }

    @Test
    fun `notified play then close serializes connect before disconnect`() {
        val playing =
            RtspClientLifecyclePolicy.beginPlay(
                RtspClientLifecycleState()
            ).state
        val connected =
            RtspClientLifecyclePolicy.notifyConnected(
                playing
            )
        val closed =
            RtspClientLifecyclePolicy.close(
                connected.state
            )

        assertEquals(
            RtspClientLifecycleCallback.CONNECTED,
            connected.callback
        )
        assertEquals(
            RtspClientLifecycleCallback.DISCONNECTED,
            closed.callback
        )
        assertFalse(closed.state.isConnectNotified)
    }
}
