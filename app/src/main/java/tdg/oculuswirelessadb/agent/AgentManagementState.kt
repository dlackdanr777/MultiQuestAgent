package tdg.oculuswirelessadb.agent

import android.os.SystemClock

internal object AgentManagementState {
    const val MANAGER_REQUEST_HEADER = "X-MultiQuest-Manager"
    const val MANAGER_REQUEST_VALUE = "MultiQuest-1"
    const val MANAGER_CONNECTION_TIMEOUT_MS = 30_000L

    const val HTTP_STOPPED = "STOPPED"
    const val HTTP_STARTING = "STARTING"
    const val HTTP_READY = "READY"
    const val HTTP_RETRYING = "RETRYING"
    const val HTTP_FAILED = "FAILED"

    data class Snapshot(
        val httpState: String,
        val statusPort: Int,
        val retryCount: Int,
        val lastError: String,
        val networkAvailable: Boolean,
        val currentIpv4: String,
        val managerConnected: Boolean,
        val lastManagerRequestAtElapsedMs: Long
    )

    @Volatile
    private var httpState = HTTP_STOPPED

    @Volatile
    private var statusPort = 0

    @Volatile
    private var retryCount = 0

    @Volatile
    private var lastError = ""

    @Volatile
    private var networkAvailable = false
    @Volatile
    private var currentIpv4 = ""
    @Volatile
    private var networkRevision = 0L

    @Volatile
    private var lastManagerRequestAtElapsedMs = 0L

    fun markHttpStarting() {
        httpState = HTTP_STARTING
        lastError = ""
        lastManagerRequestAtElapsedMs = 0L
    }

    fun markHttpReady(port: Int) {
        httpState = HTTP_READY
        statusPort = port
        retryCount = 0
        lastError = ""
    }

    fun markHttpRetrying(
        failure: Throwable,
        failureCount: Int
    ) {
        httpState = HTTP_RETRYING
        statusPort = 0
        retryCount = failureCount
        lastError = failure.message ?: failure.javaClass.simpleName
        lastManagerRequestAtElapsedMs = 0L
    }

    fun markHttpFailed(failure: Throwable) {
        httpState = HTTP_FAILED
        statusPort = 0
        lastError = failure.message ?: failure.javaClass.simpleName
        lastManagerRequestAtElapsedMs = 0L
    }

    fun markHttpStopped() {
        httpState = HTTP_STOPPED
        statusPort = 0
        lastError = ""
        lastManagerRequestAtElapsedMs = 0L
    }

    @Synchronized
    fun markNetworkAvailable(ipv4: String): Boolean {
        val normalized = ipv4.trim()
        if (normalized.isBlank()) {
            markNetworkUnavailable()
            return true
        }
        val changed =
            !networkAvailable ||
                currentIpv4 != normalized
        val activeIpv4Changed = currentIpv4 != normalized
        networkAvailable = true
        currentIpv4 = normalized
        if (activeIpv4Changed || changed) {
            networkRevision++
            lastManagerRequestAtElapsedMs = 0L
        }
        return changed
    }

    @Synchronized
    fun markNetworkSessionChanged(ipv4: String): Boolean {
        val normalized = ipv4.trim()
        if (normalized.isBlank()) {
            markNetworkUnavailable()
            return true
        }
        networkAvailable = true
        currentIpv4 = normalized
        networkRevision++
        lastManagerRequestAtElapsedMs = 0L
        return true
    }

    @Synchronized
    fun markNetworkUnavailable() {
        if (networkAvailable || currentIpv4.isNotBlank()) {
            networkRevision++
        }
        networkAvailable = false
        currentIpv4 = ""
        lastManagerRequestAtElapsedMs = 0L
    }

    fun currentIpv4OrNull(): String? =
        currentIpv4.takeIf { it.isNotBlank() }

    @Synchronized
    fun currentNetworkRevision(): Long = networkRevision

    @Synchronized
    fun markManagerRequest(
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime()
    ) {
        lastManagerRequestAtElapsedMs = elapsedRealtimeMs
    }

    @Synchronized
    fun markManagerRequest(
        expectedNetworkRevision: Long,
        elapsedRealtimeMs: Long
    ): Boolean {
        if (networkRevision != expectedNetworkRevision) {
            return false
        }
        markManagerRequest(elapsedRealtimeMs)
        return true
    }

    fun isManagerConnectedAt(elapsedRealtimeMs: Long): Boolean {
        val last = lastManagerRequestAtElapsedMs
        return httpState == HTTP_READY &&
            networkAvailable &&
            last > 0L &&
            elapsedRealtimeMs >= last &&
            elapsedRealtimeMs - last <= MANAGER_CONNECTION_TIMEOUT_MS
    }

    fun snapshot(
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime()
    ): Snapshot {
        return Snapshot(
            httpState = httpState,
            statusPort = statusPort,
            retryCount = retryCount,
            lastError = lastError,
            networkAvailable = networkAvailable,
            currentIpv4 = currentIpv4,
            managerConnected = isManagerConnectedAt(elapsedRealtimeMs),
            lastManagerRequestAtElapsedMs = lastManagerRequestAtElapsedMs
        )
    }

    fun resetForTests() {
        httpState = HTTP_STOPPED
        statusPort = 0
        retryCount = 0
        lastError = ""
        networkAvailable = false
        currentIpv4 = ""
        networkRevision = 0L
        lastManagerRequestAtElapsedMs = 0L
    }
}

internal object AgentManagerRequestPolicy {
    fun isManagerStatusRequest(
        method: String,
        path: String,
        managerHeader: String?
    ): Boolean {
        return method == "GET" &&
            (path == "/" || path == "/status") &&
            managerHeader ==
            AgentManagementState.MANAGER_REQUEST_VALUE
    }
}
