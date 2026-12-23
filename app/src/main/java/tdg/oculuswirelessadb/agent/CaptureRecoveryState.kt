package tdg.oculuswirelessadb.agent

internal data class RecoveryAutomaticDecision(
    val allowed: Boolean,
    val exhausted: Boolean,
    val retryAfterMs: Long
)

internal data class RecoverySession(
    val recoveryGeneration: Long,
    val operationId: String,
    val trigger: String,
    val explicit: Boolean,
    val requestOrigin: CaptureRequestOrigin,
    val startedAtElapsedMs: Long
)

internal data class RecoveryBeginResult(
    val session: RecoverySession?,
    val supersededSession: RecoverySession?,
    val automaticDecision: RecoveryAutomaticDecision
)

internal data class RecoveryEndResult(
    val session: RecoverySession,
    val automaticFailureCount: Int,
    val retryAfterMs: Long,
    val exhausted: Boolean
)

internal data class RecoverySnapshot(
    val activeSession: RecoverySession?,
    val automaticFailureCount: Int,
    val automaticExhausted: Boolean,
    val retryAfterMs: Long
)

/**
 * 캡처 복구 직렬화와 자동 실패 예산을 관리하는 Android 독립 상태 머신입니다.
 */
internal class CaptureRecoveryState(
    private val maxAutomaticFailures: Int = DEFAULT_MAX_AUTOMATIC_FAILURES,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS
) {
    companion object {
        private const val DEFAULT_MAX_AUTOMATIC_FAILURES = 3
        private const val DEFAULT_INITIAL_BACKOFF_MS = 20_000L
        private const val DEFAULT_MAX_BACKOFF_MS = 120_000L
    }

    private var nextGeneration = 0L
    private var activeSession: RecoverySession? = null
    private var automaticFailureCount = 0
    private var automaticBlockedUntilElapsedMs = 0L
    private var automaticExhausted = false

    @Synchronized
    fun begin(
        operationId: String,
        trigger: String,
        explicit: Boolean,
        nowElapsedMs: Long,
        requestOrigin: CaptureRequestOrigin =
            CaptureRequestOrigin.AUTOMATIC
    ): RecoveryBeginResult {
        val automaticDecision = automaticDecision(nowElapsedMs)
        if (!explicit && (!automaticDecision.allowed || activeSession != null)) {
            return RecoveryBeginResult(
                session = null,
                supersededSession = null,
                automaticDecision = automaticDecision
            )
        }

        val superseded = activeSession
        val session = RecoverySession(
            recoveryGeneration = ++nextGeneration,
            operationId = operationId,
            trigger = trigger.take(80),
            explicit = explicit,
            requestOrigin = requestOrigin,
            startedAtElapsedMs = nowElapsedMs
        )
        activeSession = session

        return RecoveryBeginResult(
            session = session,
            supersededSession = superseded,
            automaticDecision = RecoveryAutomaticDecision(
                allowed = true,
                exhausted = automaticExhausted,
                retryAfterMs = 0L
            )
        )
    }

    @Synchronized
    fun isCurrent(
        operationId: String,
        recoveryGeneration: Long
    ): Boolean {
        val session = activeSession ?: return false
        return session.operationId == operationId &&
                session.recoveryGeneration == recoveryGeneration
    }

    @Synchronized
    fun cancel(
        operationId: String,
        recoveryGeneration: Long
    ): RecoveryEndResult? {
        return releaseCurrent(operationId, recoveryGeneration)
    }

    @Synchronized
    fun cancelActive(): RecoveryEndResult? {
        val session = activeSession ?: return null
        return releaseCurrent(
            session.operationId,
            session.recoveryGeneration
        )
    }

    @Synchronized
    fun completeFirstFrame(
        operationId: String = "",
        recoveryGeneration: Long = 0L
    ): RecoveryEndResult? {
        val result = if (recoveryGeneration > 0L) {
            releaseCurrent(operationId, recoveryGeneration) ?: return null
        } else {
            null
        }

        automaticFailureCount = 0
        automaticBlockedUntilElapsedMs = 0L
        automaticExhausted = false
        return result?.copy(
            automaticFailureCount = 0,
            retryAfterMs = 0L,
            exhausted = false
        )
    }

    @Synchronized
    fun resetAutomaticBudget(): Boolean {
        val changed =
            automaticFailureCount > 0 ||
                    automaticBlockedUntilElapsedMs > 0L ||
                    automaticExhausted
        automaticFailureCount = 0
        automaticBlockedUntilElapsedMs = 0L
        automaticExhausted = false
        return changed
    }

    @Synchronized
    fun fail(
        operationId: String,
        recoveryGeneration: Long,
        nowElapsedMs: Long
    ): RecoveryEndResult? {
        val released = releaseCurrent(operationId, recoveryGeneration) ?: return null
        var retryAfterMs = 0L

        if (!released.session.explicit) {
            automaticFailureCount += 1
            if (automaticFailureCount >= maxAutomaticFailures) {
                automaticExhausted = true
                automaticBlockedUntilElapsedMs = Long.MAX_VALUE
                retryAfterMs = Long.MAX_VALUE
            } else {
                retryAfterMs = backoffMs(automaticFailureCount)
                automaticBlockedUntilElapsedMs = nowElapsedMs + retryAfterMs
            }
        }

        return RecoveryEndResult(
            session = released.session,
            automaticFailureCount = automaticFailureCount,
            retryAfterMs = retryAfterMs,
            exhausted = automaticExhausted
        )
    }

    @Synchronized
    fun snapshot(nowElapsedMs: Long): RecoverySnapshot {
        val decision = automaticDecision(nowElapsedMs)
        return RecoverySnapshot(
            activeSession = activeSession,
            automaticFailureCount = automaticFailureCount,
            automaticExhausted = decision.exhausted,
            retryAfterMs = decision.retryAfterMs
        )
    }

    @Synchronized
    fun automaticDecision(nowElapsedMs: Long): RecoveryAutomaticDecision {
        if (automaticExhausted) {
            return RecoveryAutomaticDecision(
                allowed = false,
                exhausted = true,
                retryAfterMs = Long.MAX_VALUE
            )
        }

        val remaining = (
                automaticBlockedUntilElapsedMs - nowElapsedMs
                ).coerceAtLeast(0L)

        return RecoveryAutomaticDecision(
            allowed = remaining == 0L,
            exhausted = false,
            retryAfterMs = remaining
        )
    }

    private fun releaseCurrent(
        operationId: String,
        recoveryGeneration: Long
    ): RecoveryEndResult? {
        val session = activeSession ?: return null
        if (
            session.operationId != operationId ||
            session.recoveryGeneration != recoveryGeneration
        ) {
            return null
        }

        activeSession = null
        return RecoveryEndResult(
            session = session,
            automaticFailureCount = automaticFailureCount,
            retryAfterMs = 0L,
            exhausted = automaticExhausted
        )
    }

    private fun backoffMs(failureCount: Int): Long {
        var value = initialBackoffMs.coerceAtLeast(1L)
        repeat((failureCount - 1).coerceAtLeast(0)) {
            value = if (value > maxBackoffMs / 2L) {
                maxBackoffMs
            } else {
                (value * 2L).coerceAtMost(maxBackoffMs)
            }
        }
        return value.coerceAtMost(maxBackoffMs)
    }
}
