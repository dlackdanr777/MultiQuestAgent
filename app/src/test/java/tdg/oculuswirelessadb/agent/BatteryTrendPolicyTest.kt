package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryTrendPolicyTest {
    @Test
    fun `single sample has no battery estimate`() {
        val trend = BatteryTrendPolicy.evaluate(
            listOf(
                BatterySample(
                    sampledAtElapsedMs = 1_000L,
                    level = 70,
                    charging = false,
                    chargingStatus = "Discharging"
                )
            )
        )

        assertEquals(
            BatteryTrendState.INSUFFICIENT_DATA,
            trend.state
        )
        assertNull(trend.levelChangePerHour)
        assertNull(trend.estimatedTimeToBoundaryMs)
    }

    @Test
    fun `charging samples estimate time to full`() {
        val trend = BatteryTrendPolicy.evaluate(
            listOf(
                sample(0L, 40, true, "Charging"),
                sample(60_000L, 42, true, "Charging"),
                sample(120_000L, 44, true, "Charging")
            )
        )

        assertEquals(BatteryTrendState.CHARGING, trend.state)
        assertEquals(
            120.0,
            trend.levelChangePerHour!!,
            0.001
        )
        assertEquals(
            1_680_000L,
            trend.estimatedTimeToBoundaryMs
        )
    }

    @Test
    fun `uncharging samples estimate time to empty`() {
        val trend = BatteryTrendPolicy.evaluate(
            listOf(
                sample(0L, 80, false, "Discharging"),
                sample(60_000L, 78, false, "Discharging")
            )
        )

        assertEquals(
            BatteryTrendState.UNCHARGING,
            trend.state
        )
        assertEquals(
            -120.0,
            trend.levelChangePerHour!!,
            0.001
        )
        assertEquals(
            2_340_000L,
            trend.estimatedTimeToBoundaryMs
        )
    }

    @Test
    fun `charging state change invalidates estimate`() {
        val trend = BatteryTrendPolicy.evaluate(
            listOf(
                sample(0L, 70, false, "Discharging"),
                sample(60_000L, 72, true, "Charging")
            )
        )

        assertEquals(
            BatteryTrendState.STATE_CHANGED,
            trend.state
        )
        assertNull(trend.levelChangePerHour)
        assertNull(trend.estimatedTimeToBoundaryMs)
    }

    @Test
    fun `history retains only newest bounded samples`() {
        val history = BatterySampleHistory(capacity = 3)

        history.add(sample(1_000L, 81, false, "Discharging"))
        history.add(sample(2_000L, 80, false, "Discharging"))
        history.add(sample(3_000L, 79, false, "Discharging"))
        history.add(sample(4_000L, 78, false, "Discharging"))

        assertEquals(
            listOf(2_000L, 3_000L, 4_000L),
            history.snapshot().map {
                it.sampledAtElapsedMs
            }
        )
    }

    @Test
    fun `default history retains over ten minutes at normal cadence`() {
        val history = BatterySampleHistory()
        val sampleIntervalMs = 3_000L
        val sampleTimes =
            (0L..660_000L step sampleIntervalMs).toList()

        sampleTimes.forEach { sampledAtElapsedMs ->
            history.add(
                sample(
                    sampledAtElapsedMs,
                    80,
                    false,
                    "Discharging"
                )
            )
        }

        val retained = history.snapshot()
        assertEquals(
            sampleTimes,
            retained.map {
                it.sampledAtElapsedMs
            }
        )
        val trend = BatteryTrendPolicy.evaluate(retained)
        assertEquals(
            sampleTimes.last() - sampleTimes.first(),
            trend.durationMs
        )
        assertTrue(
            trend.durationMs >=
                600_000L
        )
        assertEquals(
            BatterySampleHistory.DEFAULT_CAPACITY,
            history.capacity
        )
    }

    @Test
    fun `default history remains bounded after long collection`() {
        val history = BatterySampleHistory()
        val sampleIntervalMs = 3_000L

        (0L..1_800_000L step sampleIntervalMs).forEach { sampledAtElapsedMs ->
            history.add(
                sample(
                    sampledAtElapsedMs,
                    75,
                    false,
                    "Discharging"
                )
            )
        }

        val retained = history.snapshot()
        assertEquals(history.capacity, retained.size)
        assertEquals(
            1_800_000L -
                (history.capacity - 1) * sampleIntervalMs,
            retained.first().sampledAtElapsedMs
        )
        assertEquals(
            1_800_000L,
            retained.last().sampledAtElapsedMs
        )
    }

    @Test
    fun `same-level samples do not produce a boundary estimate`() {
        val trend = BatteryTrendPolicy.evaluate(
            listOf(
                sample(0L, 50, false, "Discharging"),
                sample(60_000L, 50, false, "Discharging")
            )
        )

        assertEquals(
            BatteryTrendState.UNCHARGING,
            trend.state
        )
        assertNull(trend.levelChangePerHour)
        assertNull(trend.estimatedTimeToBoundaryMs)
    }

    @Test
    fun `unknown charging state is insufficient data`() {
        val trend = BatteryTrendPolicy.evaluate(
            listOf(
                sample(0L, 60, false, "Unknown"),
                sample(60_000L, 59, false, "Unknown")
            )
        )

        assertEquals(
            BatteryTrendState.INSUFFICIENT_DATA,
            trend.state
        )
        assertNull(trend.levelChangePerHour)
        assertNull(trend.estimatedTimeToBoundaryMs)
    }

    private fun sample(
        atElapsedMs: Long,
        level: Int,
        charging: Boolean,
        status: String
    ) = BatterySample(
        sampledAtElapsedMs = atElapsedMs,
        level = level,
        charging = charging,
        chargingStatus = status
    )
}
