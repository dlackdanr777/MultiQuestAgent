package tdg.oculuswirelessadb.agent

import android.os.SystemClock
import org.json.JSONObject

internal object CaptureRecoveryManager {
    private val state = CaptureRecoveryState()

    fun begin(
        operationId: String,
        trigger: String,
        explicit: Boolean,
        requestOrigin: CaptureRequestOrigin
    ): RecoveryBeginResult {
        return state.begin(
            operationId = operationId,
            trigger = trigger,
            explicit = explicit,
            requestOrigin = requestOrigin,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    fun automaticDecision(): RecoveryAutomaticDecision {
        return state.automaticDecision(SystemClock.elapsedRealtime())
    }

    fun isActive(): Boolean {
        return state.snapshot(SystemClock.elapsedRealtime()).activeSession != null
    }

    fun isCurrent(
        operationId: String,
        recoveryGeneration: Long
    ): Boolean {
        return state.isCurrent(operationId, recoveryGeneration)
    }

    fun cancel(
        operationId: String,
        recoveryGeneration: Long
    ): RecoveryEndResult? {
        return state.cancel(operationId, recoveryGeneration)
    }

    fun cancelActive(): RecoveryEndResult? {
        return state.cancelActive()
    }

    fun fail(
        operationId: String,
        recoveryGeneration: Long
    ): RecoveryEndResult? {
        return state.fail(
            operationId = operationId,
            recoveryGeneration = recoveryGeneration,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    fun completeFirstFrame(
        operationId: String = "",
        recoveryGeneration: Long = 0L
    ): RecoveryEndResult? {
        return state.completeFirstFrame(operationId, recoveryGeneration)
    }

    fun resetAutomaticBudget(): Boolean {
        return state.resetAutomaticBudget()
    }

    fun statusJson(): JSONObject {
        val snapshot = state.snapshot(SystemClock.elapsedRealtime())
        val active = snapshot.activeSession
        val now = SystemClock.elapsedRealtime()

        return JSONObject()
            .put("active", active != null)
            .put("operationId", active?.operationId.orEmpty())
            .put("recoveryGeneration", active?.recoveryGeneration ?: 0L)
            .put("trigger", active?.trigger.orEmpty())
            .put("explicit", active?.explicit ?: false)
            .put(
                "requestOrigin",
                active
                    ?.requestOrigin
                    ?.wireValue
                    .orEmpty()
            )
            .put(
                "elapsedMs",
                active?.let {
                    (now - it.startedAtElapsedMs).coerceAtLeast(0L)
                } ?: 0L
            )
            .put("automaticFailureCount", snapshot.automaticFailureCount)
            .put("automaticExhausted", snapshot.automaticExhausted)
            .put("retryAfterMs", snapshot.retryAfterMs)
    }
}
