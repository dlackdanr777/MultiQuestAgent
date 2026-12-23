package tdg.oculuswirelessadb.agent

internal data class BatterySample(
    val sampledAtElapsedMs: Long,
    val level: Int,
    val charging: Boolean,
    val chargingStatus: String
)

internal enum class BatteryTrendState {
    INSUFFICIENT_DATA,
    CHARGING,
    UNCHARGING,
    STATE_CHANGED
}

internal data class BatteryTrendObservation(
    val state: BatteryTrendState,
    val sampleCount: Int,
    val oldestSampleAtElapsedMs: Long,
    val newestSampleAtElapsedMs: Long,
    val durationMs: Long,
    val levelChange: Int,
    val levelChangePerHour: Double?,
    val estimatedTimeToBoundaryMs: Long?
)

internal class BatterySampleHistory(
    val capacity: Int = DEFAULT_CAPACITY
) {
    companion object {
        private const val NORMAL_COLLECTION_INTERVAL_SECONDS = 3
        private const val RETAINED_TREND_DURATION_MINUTES = 15
        const val DEFAULT_CAPACITY =
            RETAINED_TREND_DURATION_MINUTES * 60 /
                NORMAL_COLLECTION_INTERVAL_SECONDS + 1
    }

    private val samples = ArrayList<BatterySample>(capacity)

    @Synchronized
    fun add(sample: BatterySample): Boolean {
        if (
            sample.sampledAtElapsedMs < 0L ||
            sample.level !in 0..100
        ) {
            return false
        }

        val last = samples.lastOrNull()
        if (last != null) {
            if (sample.sampledAtElapsedMs < last.sampledAtElapsedMs) {
                return false
            }
            if (sample.sampledAtElapsedMs == last.sampledAtElapsedMs) {
                samples[samples.lastIndex] = sample
                return true
            }
        }

        samples.add(sample)
        while (samples.size > capacity) {
            samples.removeAt(0)
        }
        return true
    }

    @Synchronized
    fun snapshot(): List<BatterySample> = samples.toList()

    init {
        require(capacity > 0) {
            "capacity must be positive"
        }
    }
}

internal object BatteryTrendPolicy {
    fun evaluate(
        samples: List<BatterySample>
    ): BatteryTrendObservation {
        if (samples.size < 2) {
            return insufficient(samples)
        }

        if (
            samples.any {
                it.sampledAtElapsedMs < 0L ||
                    it.level !in 0..100
            } ||
            samples.zipWithNext().any { (previous, next) ->
                next.sampledAtElapsedMs <= previous.sampledAtElapsedMs
            }
        ) {
            return insufficient(samples)
        }

        val first = samples.first()
        val last = samples.last()
        val durationMs =
            last.sampledAtElapsedMs - first.sampledAtElapsedMs
        val levelChange = last.level - first.level

        val stateChanged = samples.drop(1).any { sample ->
            sample.charging != first.charging ||
                !sample.chargingStatus.equals(
                    first.chargingStatus,
                    ignoreCase = true
                )
        }
        if (stateChanged) {
            return BatteryTrendObservation(
                state = BatteryTrendState.STATE_CHANGED,
                sampleCount = samples.size,
                oldestSampleAtElapsedMs = first.sampledAtElapsedMs,
                newestSampleAtElapsedMs = last.sampledAtElapsedMs,
                durationMs = durationMs,
                levelChange = levelChange,
                levelChangePerHour = null,
                estimatedTimeToBoundaryMs = null
            )
        }

        val state = if (first.charging) {
            BatteryTrendState.CHARGING
        } else {
            BatteryTrendState.UNCHARGING
        }
        val statusKnown = first.chargingStatus in setOf(
            "Charging",
            "Full",
            "Discharging",
            "Not charging"
        )
        if (!statusKnown) {
            return insufficient(samples)
        }

        val changeIsInExpectedDirection =
            if (first.charging) {
                levelChange > 0
            } else {
                levelChange < 0
            }
        if (!changeIsInExpectedDirection) {
            return BatteryTrendObservation(
                state = state,
                sampleCount = samples.size,
                oldestSampleAtElapsedMs = first.sampledAtElapsedMs,
                newestSampleAtElapsedMs = last.sampledAtElapsedMs,
                durationMs = durationMs,
                levelChange = levelChange,
                levelChangePerHour = null,
                estimatedTimeToBoundaryMs = null
            )
        }

        val hourMs = 3_600_000.0
        val levelChangePerHour =
            levelChange.toDouble() * hourMs / durationMs
        val remainingLevel = if (first.charging) {
            100 - last.level
        } else {
            last.level
        }
        val estimatedTimeToBoundary =
            (
                remainingLevel.toDouble() *
                    durationMs /
                    kotlin.math.abs(levelChange)
            ).toLong()

        return BatteryTrendObservation(
            state = state,
            sampleCount = samples.size,
            oldestSampleAtElapsedMs = first.sampledAtElapsedMs,
            newestSampleAtElapsedMs = last.sampledAtElapsedMs,
            durationMs = durationMs,
            levelChange = levelChange,
            levelChangePerHour = levelChangePerHour,
            estimatedTimeToBoundaryMs =
                estimatedTimeToBoundary.coerceAtLeast(0L)
        )
    }

    private fun insufficient(
        samples: List<BatterySample>
    ): BatteryTrendObservation {
        val first = samples.firstOrNull()
        val last = samples.lastOrNull()
        return BatteryTrendObservation(
            state = BatteryTrendState.INSUFFICIENT_DATA,
            sampleCount = samples.size,
            oldestSampleAtElapsedMs =
                first?.sampledAtElapsedMs ?: -1L,
            newestSampleAtElapsedMs =
                last?.sampledAtElapsedMs ?: -1L,
            durationMs =
                if (
                    first != null &&
                    last != null &&
                    last.sampledAtElapsedMs >=
                        first.sampledAtElapsedMs
                ) {
                    last.sampledAtElapsedMs -
                        first.sampledAtElapsedMs
                } else {
                    0L
                },
            levelChange =
                if (first != null && last != null) {
                    last.level - first.level
                } else {
                    0
                },
            levelChangePerHour = null,
            estimatedTimeToBoundaryMs = null
        )
    }
}
