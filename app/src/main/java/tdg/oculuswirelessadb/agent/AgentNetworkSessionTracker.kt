package tdg.oculuswirelessadb.agent

internal enum class AgentNetworkLossDisposition {
    USABLE_FALLBACK,
    PENDING_FALLBACK,
    CONFIRMED_DISCONNECT
}

internal object AgentNetworkLossPolicy {
    fun afterActiveNetworkLost(
        hasRemainingNetwork: Boolean,
        usableFallbackPromoted: Boolean
    ): AgentNetworkLossDisposition {
        if (usableFallbackPromoted) {
            return AgentNetworkLossDisposition.USABLE_FALLBACK
        }
        if (hasRemainingNetwork) {
            return AgentNetworkLossDisposition.PENDING_FALLBACK
        }
        return AgentNetworkLossDisposition.CONFIRMED_DISCONNECT
    }
}

internal class AgentNetworkSessionTracker<T : Any> {
    private val lock = Any()
    private val availableNetworks = LinkedHashSet<T>()
    private var activeNetwork: T? = null
    private var generation = 0L

    fun onAvailable(network: T): Boolean {
        synchronized(lock) {
            availableNetworks.add(network)
            if (activeNetwork == network) {
                return false
            }
            activeNetwork = network
            generation++
            return true
        }
    }

    fun isCurrent(network: T): Boolean {
        synchronized(lock) {
            return activeNetwork == network
        }
    }

    fun onLost(network: T): Boolean {
        synchronized(lock) {
            val changedAvailability =
                availableNetworks.remove(network)
            if (!changedAvailability) {
                return false
            }
            if (activeNetwork != network) {
                return false
            }
            activeNetwork = availableNetworks.lastOrNull()
            generation++
            return true
        }
    }

    fun onUnavailable(): Boolean {
        synchronized(lock) {
            if (availableNetworks.isEmpty()) {
                return false
            }
            availableNetworks.clear()
            activeNetwork = null
            generation++
            return true
        }
    }

    fun currentGeneration(): Long {
        synchronized(lock) {
            return generation
        }
    }

    fun currentNetwork(): T? {
        synchronized(lock) {
            return activeNetwork
        }
    }

    fun availableNetworks(): List<T> {
        synchronized(lock) {
            return availableNetworks.toList()
        }
    }

    fun promote(network: T): Boolean {
        synchronized(lock) {
            if (
                !availableNetworks.contains(network) ||
                activeNetwork == network
            ) {
                return false
            }
            activeNetwork = network
            generation++
            return true
        }
    }

    fun hasCurrentNetwork(): Boolean {
        synchronized(lock) {
            return activeNetwork != null
        }
    }
}
