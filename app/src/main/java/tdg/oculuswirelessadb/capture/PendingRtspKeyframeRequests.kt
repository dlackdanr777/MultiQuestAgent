package tdg.oculuswirelessadb.capture

internal class PendingRtspKeyframeRequests<T> {
    private val lock = Any()
    private val requestsByClient =
        mutableMapOf<Long, MutableSet<T>>()

    fun add(clientId: Long, request: T) = synchronized(lock) {
        requestsByClient
            .getOrPut(clientId) { mutableSetOf() }
            .add(request)
    }

    fun consume(clientId: Long, request: T): Boolean =
        synchronized(lock) {
            val requests =
                requestsByClient[clientId] ?: return@synchronized false
            val removed = requests.remove(request)
            if (requests.isEmpty()) {
                requestsByClient.remove(clientId)
            }
            removed
        }

    fun cancelClient(clientId: Long): List<T> =
        synchronized(lock) {
            requestsByClient
                .remove(clientId)
                ?.toList()
                .orEmpty()
        }

    fun cancelAll(): List<T> = synchronized(lock) {
        val pending = requestsByClient
            .values
            .flatten()
        requestsByClient.clear()
        pending
    }

    fun count(): Int = synchronized(lock) {
        requestsByClient.values.sumOf { it.size }
    }
}
