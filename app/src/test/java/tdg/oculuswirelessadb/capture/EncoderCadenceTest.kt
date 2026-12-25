package tdg.oculuswirelessadb.capture

import org.junit.Test

class EncoderCadenceTest {
    @Test fun outputWindows() = EncoderCadenceChecks.windows()
    @Test fun staleOrMissingSync() = EncoderCadenceChecks.recovery()
    @Test fun longStream() = EncoderCadenceChecks.classroom()
}
