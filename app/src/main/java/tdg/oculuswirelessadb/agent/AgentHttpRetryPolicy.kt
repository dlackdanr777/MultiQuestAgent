package tdg.oculuswirelessadb.agent

import java.net.SocketException

internal object AgentHttpRetryPolicy {
    const val INITIAL_RETRY_MS = 1_000L
    const val MAX_RETRY_MS = 30_000L
    const val MAX_START_ATTEMPTS = 6
    private val retryDelaysMs =
        longArrayOf(
            INITIAL_RETRY_MS,
            2_000L,
            4_000L,
            8_000L,
            15_000L,
            MAX_RETRY_MS
        )

    fun nextDelayMs(failureCount: Int): Long {
        if (failureCount <= 0) {
            return INITIAL_RETRY_MS
        }

        return retryDelaysMs[
            (failureCount - 1).coerceAtMost(
                retryDelaysMs.lastIndex
            )
        ]
    }

    fun isRetryable(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is SecurityException) {
                return false
            }
            if (current is SocketException) {
                return true
            }
            current = current.cause
        }
        return false
    }

    fun isBudgetExhausted(failureCount: Int): Boolean =
        failureCount >= MAX_START_ATTEMPTS
}
