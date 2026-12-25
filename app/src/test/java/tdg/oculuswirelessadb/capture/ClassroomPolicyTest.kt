package tdg.oculuswirelessadb.capture

import org.junit.Test

class ClassroomPolicyTest {
    @Test fun supportedProfiles() = ClassroomChecks.presets()
    @Test fun managerAndVideoRequired() = ClassroomChecks.matrix()
    @Test fun stopExpiryAndRejoin() = ClassroomChecks.transitions()
    @Test fun syntheticTwoHours() = ClassroomChecks.fleet()
}
