package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StableDeviceIdPolicyTest {
    @Test
    fun `valid Android ID keeps legacy mq hash algorithm`() {
        assertEquals(
            "AD5DEB22ECE4097A",
            StableDeviceIdPolicy.deriveDeviceId("0123456789abcdef")
        )
    }

    @Test
    fun `null blank and sentinel Android IDs are unavailable`() {
        val unavailableValues = listOf(
            null,
            "",
            " ",
            "unknown",
            "UNKNOWN",
            "invalid",
            "null"
        )

        unavailableValues.forEach { value ->
            val decision = StableDeviceIdPolicy.decide(
                read = StableDeviceIdRead(true, value),
                cache = StableDeviceIdCache()
            )

            assertFalse(value, decision.available)
            assertEquals(value, StableDeviceIdPolicy.STATE_UNAVAILABLE, decision.state)
            assertEquals(value, "", decision.deviceId)
        }
    }

    @Test
    fun `transient read failure preserves valid cached identity`() {
        val cachedId = "AD5DEB22ECE4097A"
        val decision = StableDeviceIdPolicy.decide(
            read = StableDeviceIdRead(succeeded = false),
            cache = StableDeviceIdCache(deviceId = cachedId)
        )

        assertTrue(decision.available)
        assertEquals(cachedId, decision.deviceId)
        assertEquals(StableDeviceIdPolicy.STATE_CACHED, decision.state)
        assertEquals("android_id_read_failed_cached", decision.reason)
    }

    @Test
    fun `mismatch keeps cache until current ID is confirmed three times`() {
        val cachedId = "AD5DEB22ECE4097A"
        val currentId = StableDeviceIdPolicy.deriveDeviceId(
            "fedcba9876543210"
        )!!
        var cache = StableDeviceIdCache(deviceId = cachedId)

        val first = StableDeviceIdPolicy.decide(
            StableDeviceIdRead(true, "fedcba9876543210"),
            cache,
            nowEpochMs = 100_000L
        )
        assertEquals(StableDeviceIdPolicy.STATE_MISMATCH, first.state)
        assertEquals(cachedId, first.deviceId)
        cache = first.cache

        val second = StableDeviceIdPolicy.decide(
            StableDeviceIdRead(true, "fedcba9876543210"),
            cache,
            nowEpochMs = 110_000L
        )
        assertEquals(StableDeviceIdPolicy.STATE_MISMATCH, second.state)
        assertEquals(cachedId, second.deviceId)
        cache = second.cache

        val confirmed = StableDeviceIdPolicy.decide(
            StableDeviceIdRead(true, "fedcba9876543210"),
            cache,
            nowEpochMs = 160_000L
        )
        assertEquals(StableDeviceIdPolicy.STATE_MISMATCH, confirmed.state)
        assertEquals(cachedId, confirmed.deviceId)
        cache = confirmed.cache

        val finalConfirmation = StableDeviceIdPolicy.decide(
            StableDeviceIdRead(true, "fedcba9876543210"),
            cache,
            nowEpochMs = 190_000L
        )
        assertEquals(StableDeviceIdPolicy.STATE_STABLE, finalConfirmation.state)
        assertEquals(currentId, finalConfirmation.deviceId)
        assertEquals(
            "android_id_mismatch_confirmed",
            finalConfirmation.reason
        )
    }

    @Test
    fun `legacy unknown fallback hash is never accepted as cache`() {
        assertFalse(
            StableDeviceIdPolicy.isValidDeviceId(
                "B2097CDCF576C50C"
            )
        )

        val decision = StableDeviceIdPolicy.decide(
            read = StableDeviceIdRead(true, null),
            cache = StableDeviceIdCache(
                deviceId = "B2097CDCF576C50C"
            )
        )
        assertFalse(decision.available)
        assertEquals(StableDeviceIdPolicy.STATE_UNAVAILABLE, decision.state)
    }

    @Test
    fun `valid Android ID becomes available after deferred registration`() {
        val unavailable = StableDeviceIdPolicy.decide(
            StableDeviceIdRead(true, null),
            StableDeviceIdCache()
        )
        val recovered = StableDeviceIdPolicy.decide(
            StableDeviceIdRead(true, "0123456789abcdef"),
            unavailable.cache
        )

        assertFalse(unavailable.available)
        assertTrue(recovered.available)
        assertEquals(
            "AD5DEB22ECE4097A",
            recovered.deviceId
        )
        assertEquals(
            StableDeviceIdPolicy.STATE_STABLE,
            recovered.state
        )
    }
}
