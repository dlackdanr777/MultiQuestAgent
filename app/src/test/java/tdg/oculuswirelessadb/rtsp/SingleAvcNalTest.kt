package tdg.oculuswirelessadb.rtsp

import org.junit.Test

class SingleAvcNalTest {
    @Test fun fallbacks() = PowerWireChecks.boundary()
    @Test fun suffixWireParity() = PowerWireChecks.parity()
}
