package tdg.oculuswirelessadb.rtsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtspH264KeyframeCacheTest {
    @Test
    fun `cached keyframe is isolated from mutable encoder buffers`() {
        val cache = RtspH264KeyframeCache()
        val idr = byteArrayOf(0x65, 1, 2, 3)

        cache.replace(listOf(idr))
        idr[1] = 9

        val first =
            cache.snapshot()
                ?.firstOrNull()
        assertArrayEquals(
            byteArrayOf(0x65, 1, 2, 3),
            first
        )

        first?.set(2, 8)
        assertArrayEquals(
            byteArrayOf(0x65, 1, 2, 3),
            cache.snapshot()
                ?.firstOrNull()
        )
    }

    @Test
    fun `clearing server session removes old keyframe`() {
        val cache = RtspH264KeyframeCache()
        cache.replace(
            listOf(byteArrayOf(0x65, 1))
        )

        cache.clear()

        assertNull(cache.snapshot())
    }
}
