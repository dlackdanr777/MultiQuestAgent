package tdg.oculuswirelessadb.agent

import android.content.Context
import android.provider.Settings
import android.util.Log

object StableDeviceId {
    data class Snapshot(
        val deviceId: String,
        val available: Boolean,
        val state: String,
        val reason: String
    )

    private const val TAG = "MQ-DeviceId"
    private const val PREF_NAME = "multiquest_agent_stable_device_id_v1"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_PENDING_DEVICE_ID = "pending_device_id"
    private const val KEY_PENDING_COUNT = "pending_count"
    private const val KEY_PENDING_LAST_SEEN_AT = "pending_last_seen_at_ms"

    private val lock = Any()

    /**
     * 기존 호출부와 호환되는 ID 조회입니다.
     *
     * Android ID를 사용할 수 없고 검증된 로컬 캐시도 없으면 빈 문자열을 반환합니다.
     */
    fun get(context: Context): String = snapshot(context).deviceId

    fun snapshot(context: Context): Snapshot {
        synchronized(lock) {
            val appContext = context.applicationContext
            val cache = readCache(appContext)
            val read = try {
                StableDeviceIdRead(
                    succeeded = true,
                    androidId = Settings.Secure.getString(
                        appContext.contentResolver,
                        Settings.Secure.ANDROID_ID
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "ANDROID_ID read failed", e)
                StableDeviceIdRead(succeeded = false)
            }

            val decision = StableDeviceIdPolicy.decide(
                read = read,
                cache = cache,
                nowEpochMs = System.currentTimeMillis()
            )
            if (decision.cacheChanged) {
                if (!writeCache(appContext, decision.cache)) {
                    return Snapshot(
                        deviceId = decision.deviceId,
                        available = decision.available,
                        state = decision.state,
                        reason = "stable_id_cache_write_failed"
                    )
                }
            }

            return Snapshot(
                deviceId = decision.deviceId,
                available = decision.available,
                state = decision.state,
                reason = decision.reason
            )
        }
    }

    private fun readCache(context: Context): StableDeviceIdCache {
        return try {
            val preferences = context.getSharedPreferences(
                PREF_NAME,
                Context.MODE_PRIVATE
            )
            StableDeviceIdCache(
                deviceId = preferences.getString(KEY_DEVICE_ID, "").orEmpty(),
                pendingDeviceId = preferences.getString(
                    KEY_PENDING_DEVICE_ID,
                    ""
                ).orEmpty(),
                pendingCount = preferences.getInt(KEY_PENDING_COUNT, 0),
                pendingLastSeenAtMs = preferences.getLong(
                    KEY_PENDING_LAST_SEEN_AT,
                    0L
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "stable ID cache read failed", e)
            StableDeviceIdCache()
        }
    }

    private fun writeCache(
        context: Context,
        cache: StableDeviceIdCache
    ): Boolean {
        return try {
            context.getSharedPreferences(
                PREF_NAME,
                Context.MODE_PRIVATE
            ).edit()
                .putString(KEY_DEVICE_ID, cache.deviceId)
                .putString(KEY_PENDING_DEVICE_ID, cache.pendingDeviceId)
                .putInt(KEY_PENDING_COUNT, cache.pendingCount)
                .putLong(
                    KEY_PENDING_LAST_SEEN_AT,
                    cache.pendingLastSeenAtMs
                )
                .commit()
        } catch (e: Exception) {
            Log.w(TAG, "stable ID cache write failed", e)
            false
        }
    }
}
