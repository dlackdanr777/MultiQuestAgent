package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertFalse
import org.junit.Test

class LaunchFaultInjectionTest {
    @Test
    fun faultInjectionIsUnavailable() {
        assertFalse(
            LaunchFaultInjection.armNext(
                "lesson"
            )
        )
        assertFalse(
            LaunchFaultInjection.consume(
                "lesson"
            )
        )
    }
}
