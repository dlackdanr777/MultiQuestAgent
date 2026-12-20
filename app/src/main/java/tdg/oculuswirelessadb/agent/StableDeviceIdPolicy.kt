package tdg.oculuswirelessadb.agent

import java.security.MessageDigest

internal data class StableDeviceIdRead(
    val succeeded: Boolean,
    val androidId: String? = null
)

internal data class StableDeviceIdCache(
    val deviceId: String = "",
    val pendingDeviceId: String = "",
    val pendingCount: Int = 0,
    val pendingLastSeenAtMs: Long = 0L
)

internal data class StableDeviceIdDecision(
    val deviceId: String,
    val available: Boolean,
    val state: String,
    val reason: String,
    val cache: StableDeviceIdCache = StableDeviceIdCache(),
    val cacheChanged: Boolean = false
)

internal object StableDeviceIdPolicy {
    const val STATE_STABLE = "stable"
    const val STATE_CACHED = "cached"
    const val STATE_UNAVAILABLE = "unavailable"
    const val STATE_MISMATCH = "mismatch"

    private const val MISMATCH_CONFIRMATIONS = 3
    private const val MISMATCH_CONFIRMATION_INTERVAL_MS = 30_000L
    private val deviceIdPattern = Regex("[0-9A-F]{16}")
    private val unavailableAndroidIds = setOf(
        "unknown",
        "invalid",
        "null",
        "unavailable"
    )
    private val invalidLegacyHashes = setOf(
        "B2097CDCF576C50C", // The old null fallback: SHA-256("mq:unknown")
        "107C9F8686AB735C", // SHA-256("mq:")
        "70967A79E42C6C28"  // SHA-256("mq:null")
    )

    fun deriveDeviceId(androidId: String?): String? {
        if (!isUsableAndroidId(androidId)) {
            return null
        }

        return hash("mq:$androidId")
            .take(16)
            .uppercase()
    }

    fun isValidDeviceId(deviceId: String): Boolean {
        return deviceIdPattern.matches(deviceId) &&
                deviceId !in invalidLegacyHashes
    }

    fun decide(
        read: StableDeviceIdRead,
        cache: StableDeviceIdCache,
        nowEpochMs: Long = 0L
    ): StableDeviceIdDecision {
        val cachedId = cache.deviceId.takeIf(::isValidDeviceId)
        val currentId = if (read.succeeded) {
            deriveDeviceId(read.androidId)
        } else {
            null
        }

        if (!read.succeeded) {
            return cachedDecision(
                cachedId = cachedId,
                cache = cache,
                reason = if (cachedId == null) {
                    "android_id_read_failed"
                } else {
                    "android_id_read_failed_cached"
                }
            )
        }

        if (currentId == null) {
            return cachedDecision(
                cachedId = cachedId,
                cache = cache,
                reason = androidIdUnavailableReason(read.androidId)
            )
        }

        if (cachedId == null) {
            return StableDeviceIdDecision(
                deviceId = currentId,
                available = true,
                state = STATE_STABLE,
                reason = "android_id_current",
                cache = StableDeviceIdCache(deviceId = currentId),
                cacheChanged = cache != StableDeviceIdCache(deviceId = currentId)
            )
        }

        if (cachedId == currentId) {
            val stableCache = StableDeviceIdCache(deviceId = cachedId)
            return StableDeviceIdDecision(
                deviceId = cachedId,
                available = true,
                state = STATE_STABLE,
                reason = "android_id_matches_cache",
                cache = stableCache,
                cacheChanged = cache != stableCache
            )
        }

        val sameCandidate = cache.pendingDeviceId == currentId
        val enoughTimeElapsed =
            nowEpochMs - cache.pendingLastSeenAtMs >=
                    MISMATCH_CONFIRMATION_INTERVAL_MS ||
                    cache.pendingLastSeenAtMs <= 0L
        val pendingCount = if (sameCandidate && enoughTimeElapsed) {
            cache.pendingCount.coerceAtLeast(0) + 1
        } else if (sameCandidate) {
            cache.pendingCount.coerceAtLeast(1)
        } else {
            1
        }
        val updatedCache = if (pendingCount >= MISMATCH_CONFIRMATIONS) {
            StableDeviceIdCache(deviceId = currentId)
        } else {
            StableDeviceIdCache(
                deviceId = cachedId,
                pendingDeviceId = currentId,
                pendingCount = pendingCount,
                pendingLastSeenAtMs = if (
                    !sameCandidate || enoughTimeElapsed
                ) {
                    nowEpochMs
                } else {
                    cache.pendingLastSeenAtMs
                }
            )
        }

        return StableDeviceIdDecision(
            deviceId = if (pendingCount >= MISMATCH_CONFIRMATIONS) {
                currentId
            } else {
                cachedId
            },
            available = true,
            state = if (pendingCount >= MISMATCH_CONFIRMATIONS) {
                STATE_STABLE
            } else {
                STATE_MISMATCH
            },
            reason = if (pendingCount >= MISMATCH_CONFIRMATIONS) {
                "android_id_mismatch_confirmed"
            } else {
                "android_id_mismatch_cached"
            },
            cache = updatedCache,
            cacheChanged = cache != updatedCache
        )
    }

    private fun cachedDecision(
        cachedId: String?,
        cache: StableDeviceIdCache,
        reason: String
    ): StableDeviceIdDecision {
        if (cachedId == null) {
            val cleanedCache = StableDeviceIdCache()
            return StableDeviceIdDecision(
                deviceId = "",
                available = false,
                state = STATE_UNAVAILABLE,
                reason = reason,
                cache = cleanedCache,
                cacheChanged = cache != cleanedCache
            )
        }

        val cleanedCache = StableDeviceIdCache(deviceId = cachedId)
        return StableDeviceIdDecision(
            deviceId = cachedId,
            available = true,
            state = STATE_CACHED,
            reason = reason,
            cache = cleanedCache,
            cacheChanged = cache != cleanedCache
        )
    }

    private fun isUsableAndroidId(androidId: String?): Boolean {
        if (androidId.isNullOrBlank()) {
            return false
        }
        if (androidId != androidId.trim()) {
            return false
        }
        if (androidId.any(Char::isISOControl)) {
            return false
        }
        return androidId.lowercase() !in unavailableAndroidIds
    }

    private fun androidIdUnavailableReason(androidId: String?): String {
        return when {
            androidId == null -> "android_id_null"
            androidId.isBlank() -> "android_id_blank"
            androidId.any(Char::isISOControl) ||
                    androidId != androidId.trim() -> "android_id_invalid"
            androidId.lowercase() in unavailableAndroidIds ->
                "android_id_unavailable_value"
            else -> "android_id_invalid"
        }
    }

    private fun hash(value: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
