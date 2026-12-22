package tdg.oculuswirelessadb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootEventPolicyTest {
    @Test
    fun `same boot duplicate is ignored`() {
        assertFalse(
            BootEventPolicy.shouldHandle(
                100_000L,
                100_001L,
                60_000L
            )
        )
    }

    @Test
    fun `new boot is accepted`() {
        assertTrue(
            BootEventPolicy.shouldHandle(
                100_000L,
                200_000L,
                60_000L
            )
        )
    }

    @Test
    fun `restored snapshot epoch does not hide a new boot count`() {
        assertTrue(
            BootEventPolicy.shouldHandle(
                lastBootEpoch = 100_000L,
                bootEpoch = 100_001L,
                toleranceMs = 60_000L,
                lastBootCount = 3,
                bootCount = 4
            )
        )
        assertFalse(
            BootEventPolicy.shouldHandle(
                lastBootEpoch = 100_000L,
                bootEpoch = 100_001L,
                toleranceMs = 60_000L,
                lastBootCount = 4,
                bootCount = 4
            )
        )
    }
}
