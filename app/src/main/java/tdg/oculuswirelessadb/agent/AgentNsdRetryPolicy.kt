package tdg.oculuswirelessadb.agent

internal object AgentNsdRetryPolicy {
    const val INITIAL_RETRY_MS = 1_000L
    const val MAX_RETRY_MS = 30_000L
    const val MAX_RETRY_ATTEMPTS = 5

    fun nextDelayMs(currentDelayMs: Long): Long {
        if (currentDelayMs <= 0L) {
            return INITIAL_RETRY_MS
        }

        return (currentDelayMs * 2L).coerceAtMost(MAX_RETRY_MS)
    }

    fun canRetry(attempt: Int): Boolean =
        attempt < MAX_RETRY_ATTEMPTS
}
