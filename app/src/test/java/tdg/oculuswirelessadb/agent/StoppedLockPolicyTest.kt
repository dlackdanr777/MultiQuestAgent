package tdg.oculuswirelessadb.agent

import org.junit.Test

class StoppedLockPolicyTest {
    @Test fun eligibilityMatrix() = StoppedLockChecks.matrix()
    @Test fun stopAndWakeTransitions() = StoppedLockChecks.transitions()
}
