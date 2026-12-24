package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchFaultInjectionTest {
    @Test
    fun nextFailureIsPackageBoundAndSingleUse() {
        assertTrue(
            LaunchFaultInjection.armNext(
                "lesson"
            )
        )
        assertFalse(
            LaunchFaultInjection.consume(
                "other"
            )
        )
        assertTrue(
            LaunchFaultInjection.consume(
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
