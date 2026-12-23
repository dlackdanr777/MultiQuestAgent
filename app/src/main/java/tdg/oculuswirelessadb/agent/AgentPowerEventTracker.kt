package tdg.oculuswirelessadb.agent

internal data class AgentPowerEventObservation(
    val event: String,
    val atElapsedMs: Long,
    val ageMs: Long
)

internal data class AgentPowerEventSnapshot(
    val lastScreenEvent: AgentPowerEventObservation,
    val lastDeviceIdleEvent: AgentPowerEventObservation,
    val lastPowerEvent: AgentPowerEventObservation,
    val lastScreenPowerEvent: AgentPowerEventObservation
)

internal class AgentPowerEventTracker {
    private val lock = Any()

    private var screenEvent = Event.NONE
    private var deviceIdleEvent = Event.NONE
    private var powerEvent = Event.NONE
    private var latestEvent = Event.NONE

    fun recordScreen(event: String, atElapsedMs: Long) {
        record(event, atElapsedMs) {
            screenEvent = it
        }
    }

    fun recordDeviceIdle(event: String, atElapsedMs: Long) {
        record(event, atElapsedMs) {
            deviceIdleEvent = it
        }
    }

    fun recordPower(event: String, atElapsedMs: Long) {
        record(event, atElapsedMs) {
            powerEvent = it
        }
    }

    fun snapshot(
        nowElapsedMs: Long
    ): AgentPowerEventSnapshot = synchronized(lock) {
        AgentPowerEventSnapshot(
            lastScreenEvent =
                screenEvent.observation(nowElapsedMs),
            lastDeviceIdleEvent =
                deviceIdleEvent.observation(nowElapsedMs),
            lastPowerEvent =
                powerEvent.observation(nowElapsedMs),
            lastScreenPowerEvent =
                latestEvent.observation(nowElapsedMs)
        )
    }

    private fun record(
        event: String,
        atElapsedMs: Long,
        assign: (Event) -> Unit
    ) {
        val normalized = event.trim()
        if (normalized.isBlank() || atElapsedMs < 0L) {
            return
        }

        val recorded = Event(normalized, atElapsedMs)
        synchronized(lock) {
            assign(recorded)
            latestEvent = recorded
        }
    }

    private data class Event(
        val name: String,
        val atElapsedMs: Long
    ) {
        fun observation(
            nowElapsedMs: Long
        ): AgentPowerEventObservation {
            if (atElapsedMs < 0L) {
                return AgentPowerEventObservation(
                    event = "",
                    atElapsedMs = -1L,
                    ageMs = -1L
                )
            }

            return AgentPowerEventObservation(
                event = name,
                atElapsedMs = atElapsedMs,
                ageMs =
                    (nowElapsedMs - atElapsedMs)
                        .coerceAtLeast(0L)
            )
        }

        companion object {
            val NONE = Event("", -1L)
        }
    }
}

internal object AgentPowerEventStore {
    private val tracker = AgentPowerEventTracker()

    fun recordScreen(event: String, atElapsedMs: Long) {
        tracker.recordScreen(event, atElapsedMs)
    }

    fun recordDeviceIdle(event: String, atElapsedMs: Long) {
        tracker.recordDeviceIdle(event, atElapsedMs)
    }

    fun recordPower(event: String, atElapsedMs: Long) {
        tracker.recordPower(event, atElapsedMs)
    }

    fun snapshot(
        nowElapsedMs: Long
    ): AgentPowerEventSnapshot {
        return tracker.snapshot(nowElapsedMs)
    }
}
