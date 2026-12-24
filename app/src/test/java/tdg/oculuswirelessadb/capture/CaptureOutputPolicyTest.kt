package tdg.oculuswirelessadb.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureOutputPolicyTest {
    @Test
    fun `immediate disconnect cannot detach before a video frame`() {
        assertTrue(CaptureOutputPolicy.shouldAttach(false, 0))
        assertTrue(CaptureOutputPolicy.shouldAttach(true, 0))
        assertTrue(CaptureOutputPolicy.shouldAttach(false, 0))
    }

    @Test
    fun `idle after first frame detaches until next client`() {
        assertFalse(CaptureOutputPolicy.shouldAttach(false, 1))
        assertTrue(CaptureOutputPolicy.shouldAttach(true, 1))
        assertFalse(CaptureOutputPolicy.shouldAttach(false, 100))
    }

    @Test
    fun `late drain and projection callbacks cannot act on replacement`() {
        val owner = Any()
        assertTrue(CaptureOutputPolicy.ownsOutput(owner, owner, 1, 1, 7, 7, false))
        assertFalse(CaptureOutputPolicy.ownsOutput(Any(), owner, 1, 1, 7, 7, false))
        assertFalse(CaptureOutputPolicy.ownsOutput(owner, owner, 1, 1, 8, 7, false))
        assertFalse(CaptureOutputPolicy.ownsOutput(owner, owner, 2, 1, 7, 7, false))
    }

    @Test
    fun `stop invalidates a frame even before cleanup clears the owner`() {
        val owner = Any()
        assertFalse(CaptureOutputPolicy.ownsOutput(owner, owner, 1, 1, 7, 7, true))
        assertFalse(CaptureOutputPolicy.ownsOutput(null, owner, 1, 1, 7, 7, false))
    }
}
