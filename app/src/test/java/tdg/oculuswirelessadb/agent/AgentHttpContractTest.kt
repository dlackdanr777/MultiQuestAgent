package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentHttpContractTest {
    @Test
    fun `API version stays synchronized with management contract`() {
        assertEquals(7, AgentHttpContract.API_VERSION)
    }

    @Test
    fun `status identity and stream fields remain required`() {
        assertTrue(AgentHttpContract.requiredStatusFields.containsAll(
            setOf(
                "deviceId",
                "deviceIdAvailable",
                "streamState",
                "streamGeneration",
                "encodedFrameCount",
                "frameAgeMs",
                "activeCaptureOperationId"
            )
        ))
    }

    @Test
    fun `contract rejects JSON null and wrong primitive types`() {
        assertFalse(
            AgentHttpContract.hasExpectedType(
                null,
                AgentHttpContract.ValueType.STRING
            )
        )
        assertFalse(
            AgentHttpContract.hasExpectedType(
                "7",
                AgentHttpContract.ValueType.NUMBER
            )
        )
        assertTrue(
            AgentHttpContract.hasExpectedType(
                7L,
                AgentHttpContract.ValueType.NUMBER
            )
        )
    }

    @Test
    fun `observation evidence remains optional`() {
        setOf(
            "powerSampleValid",
            "powerSampleAgeMs",
            "lastScreenPowerEvent",
            "keepAliveSampleAgeMs",
            "batterySampleValid",
            "batteryTrend"
        ).forEach { field ->
            assertFalse(
                "$field must remain optional",
                AgentHttpContract
                    .requiredStatusFields
                    .contains(field)
            )
        }
    }
}
