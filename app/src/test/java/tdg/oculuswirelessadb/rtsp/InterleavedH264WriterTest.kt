package tdg.oculuswirelessadb.rtsp

import org.junit.Test

class InterleavedH264WriterTest {
    @Test fun wireParityAndIsolation() = InterleavedH264Checks.parity()
    @Test fun failedWriteAndFlush() = InterleavedH264Checks.failure()
    @Test fun steadyStreamCost() = InterleavedH264Checks.steady()
}
