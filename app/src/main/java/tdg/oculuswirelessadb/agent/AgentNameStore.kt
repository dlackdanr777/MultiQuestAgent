package tdg.oculuswirelessadb.agent

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Agent 기기 이름의 단일 진실 공급원입니다.
 *
 * 보존 계층:
 * 1. 일반 SharedPreferences
 * 2. Device Protected Storage SharedPreferences
 * 3. filesDir JSON
 * 4. noBackupFilesDir JSON
 * 5. 기존 v1 SharedPreferences 마이그레이션
 */
object AgentNameStore {
    private const val TAG = "MQ-AgentName"

    private const val PREF_V2 = "multiquest_agent_identity_v2"
    private const val PREF_LEGACY = "multiquest_agent_identity"

    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_IS_CUSTOM = "is_custom"
    private const val KEY_EXPLICITLY_CLEARED = "explicitly_cleared"
    private const val KEY_UPDATED_AT = "updated_at_ms"
    private const val KEY_REVISION = "revision"
    private const val KEY_CHANGE_REASON = "change_reason"

    private const val FILE_NAME = "agent_identity_v2.json"
    private const val MAX_REASON_LENGTH = 64

    data class Identity(
        val name: String,
        val isCustom: Boolean,
        val source: String,
        val updatedAtMs: Long,
        val revision: Long = 0L,
        val explicitlyCleared: Boolean = false,
        val changeReason: String = "generated"
    )

    data class SaveResult(
        val saved: Boolean,
        val identity: Identity,
        val failureCount: Int
    ) {
        val persistenceComplete: Boolean
            get() = saved && failureCount == 0
    }

    private val lock = Any()

    @Volatile
    private var cachedIdentity: Identity? = null

    fun getIdentity(context: Context): Identity {
        cachedIdentity?.let { return it }

        synchronized(lock) {
            cachedIdentity?.let { return it }

            val appContext = context.applicationContext
            val records = readEverywhere(appContext)
            val resolved = AgentNamePolicy.select(records).toIdentity()
            cachedIdentity = resolved

            if (resolved.isCustom || resolved.explicitlyCleared) {
                writeEverywhere(appContext, resolved)
            }

            Log.i(
                TAG,
                "Identity loaded. custom=${resolved.isCustom} " +
                    "cleared=${resolved.explicitlyCleared} " +
                    "revision=${resolved.revision} source=${resolved.source} " +
                    "name='${resolved.name}'"
            )

            return resolved
        }
    }

    fun getDeviceName(context: Context): String = getIdentity(context).name

    fun getDeviceNameSource(context: Context): String {
        return if (getIdentity(context).isCustom) "custom" else "generated"
    }

    fun getUpdatedAtMs(context: Context): Long = getIdentity(context).updatedAtMs

    fun getDeviceNameRevision(context: Context): Long {
        return getIdentity(context).revision
    }

    fun isExplicitlyCleared(context: Context): Boolean {
        return getIdentity(context).explicitlyCleared
    }

    /**
     * 기존 호출부 호환용입니다. 공백 값은 명시적 clear로 취급하지 않습니다.
     */
    fun setDeviceName(
        context: Context,
        name: String
    ): Boolean {
        return setDeviceNameResult(context, name).saved
    }

    fun setDeviceNameResult(
        context: Context,
        name: String,
        reason: String = "manager_set"
    ): SaveResult {
        val normalized = AgentNamePolicy.normalizeName(name)
            ?: return SaveResult(
                saved = false,
                identity = getIdentity(context),
                failureCount = 1
            )

        synchronized(lock) {
            val appContext = context.applicationContext
            val records = currentRecords(appContext)
            val identity = Identity(
                name = normalized,
                isCustom = true,
                source = "custom",
                updatedAtMs = System.currentTimeMillis(),
                revision = AgentNamePolicy.nextRevision(records),
                explicitlyCleared = false,
                changeReason = normalizeReason(reason, "manager_set")
            )
            val result = writeEverywhere(appContext, identity)

            if (result.saved) {
                cachedIdentity = identity
                Log.i(
                    TAG,
                    "Custom device name saved: '$normalized' " +
                        "revision=${identity.revision} failures=${result.failureCount}"
                )
            } else {
                Log.e(
                    TAG,
                    "Custom device name save failed. failures=${result.failureCount}"
                )
            }
            return result
        }
    }

    /** 기존 이름 삭제 API는 명시적 clear intent로 유지됩니다. */
    fun clearDeviceName(context: Context): Boolean {
        return clearDeviceNameResult(context).saved
    }

    fun clearDeviceNameResult(
        context: Context,
        reason: String = "explicit_clear"
    ): SaveResult {
        synchronized(lock) {
            val appContext = context.applicationContext
            val records = currentRecords(appContext)
            val identity = Identity(
                name = "",
                isCustom = false,
                source = "tombstone",
                updatedAtMs = System.currentTimeMillis(),
                revision = AgentNamePolicy.nextRevision(records),
                explicitlyCleared = true,
                changeReason = normalizeReason(reason, "explicit_clear")
            )
            val result = writeEverywhere(appContext, identity)

            if (result.saved) {
                cachedIdentity = identity
                Log.w(
                    TAG,
                    "Custom device name explicitly cleared. " +
                        "revision=${identity.revision} failures=${result.failureCount}"
                )
            } else {
                Log.e(
                    TAG,
                    "Explicit device name clear failed. failures=${result.failureCount}"
                )
            }
            return result
        }
    }

    /** 저장소 중 하나만 남아 있어도 나머지 저장소를 복구합니다. */
    fun repair(context: Context): Identity {
        synchronized(lock) {
            cachedIdentity = null
        }
        return getIdentity(context)
    }

    private fun currentRecords(context: Context): List<AgentNameRecord> {
        val records = readEverywhere(context)
        cachedIdentity?.toRecord()?.let(records::add)
        return records
    }

    private fun readEverywhere(context: Context): MutableList<AgentNameRecord> {
        val records = mutableListOf<AgentNameRecord>()

        readFromPreferences(context, PREF_V2, "credential_prefs")
            ?.let(records::add)

        deviceProtectedContext(context)?.let { deviceContext ->
            readFromPreferences(
                deviceContext,
                PREF_V2,
                "device_protected_prefs"
            )?.let(records::add)
        }

        readFromJsonFile(
            File(context.filesDir, FILE_NAME),
            "files_dir"
        )?.let(records::add)

        readFromJsonFile(
            File(context.noBackupFilesDir, FILE_NAME),
            "no_backup_dir"
        )?.let(records::add)

        readLegacy(context)?.let(records::add)
        return records
    }

    private fun writeEverywhere(
        context: Context,
        identity: Identity
    ): SaveResult {
        var failureCount = 0
        val primarySaved = writePreferences(context, PREF_V2, identity)
        if (!primarySaved) {
            failureCount += 1
        }

        deviceProtectedContext(context)?.let { deviceContext ->
            if (!writePreferences(deviceContext, PREF_V2, identity)) {
                failureCount += 1
            }
        }

        if (!writeJsonFile(File(context.filesDir, FILE_NAME), identity)) {
            failureCount += 1
        }
        if (!writeJsonFile(File(context.noBackupFilesDir, FILE_NAME), identity)) {
            failureCount += 1
        }

        if (identity.explicitlyCleared) {
            if (!clearPreferences(context, PREF_LEGACY)) {
                failureCount += 1
            }
            deviceProtectedContext(context)?.let { deviceContext ->
                if (!clearPreferences(deviceContext, PREF_LEGACY)) {
                    failureCount += 1
                }
            }
        } else if (!writeLegacy(context, identity.name)) {
            failureCount += 1
        }

        return SaveResult(primarySaved, identity, failureCount)
    }

    private fun writePreferences(
        context: Context,
        prefName: String,
        identity: Identity
    ): Boolean {
        return try {
            context.getSharedPreferences(
                prefName,
                Context.MODE_PRIVATE
            ).edit()
                .putString(KEY_DEVICE_NAME, identity.name)
                .putBoolean(KEY_IS_CUSTOM, identity.isCustom)
                .putBoolean(KEY_EXPLICITLY_CLEARED, identity.explicitlyCleared)
                .putLong(KEY_UPDATED_AT, identity.updatedAtMs)
                .putLong(KEY_REVISION, identity.revision)
                .putString(KEY_CHANGE_REASON, identity.changeReason)
                .commit()
        } catch (e: Exception) {
            Log.w(TAG, "writePreferences failed: $prefName", e)
            false
        }
    }

    private fun readFromPreferences(
        context: Context,
        prefName: String,
        source: String
    ): AgentNameRecord? {
        return try {
            val preferences = context.getSharedPreferences(
                prefName,
                Context.MODE_PRIVATE
            )
            val custom = preferences.getBoolean(KEY_IS_CUSTOM, true)
            val explicitlyCleared = preferences.getBoolean(
                KEY_EXPLICITLY_CLEARED,
                false
            )
            val storedName = preferences.getString(KEY_DEVICE_NAME, "").orEmpty()
            if (!custom && !explicitlyCleared) {
                return null
            }

            AgentNameRecord(
                name = AgentNamePolicy.normalizeName(storedName).orEmpty(),
                isCustom = custom,
                explicitlyCleared = explicitlyCleared && !custom,
                source = source,
                updatedAtMs = preferences.getLong(KEY_UPDATED_AT, 0L),
                revision = preferences.getLong(KEY_REVISION, 0L),
                changeReason = normalizeReason(
                    preferences.getString(KEY_CHANGE_REASON, ""),
                    if (explicitlyCleared) "explicit_clear" else "stored"
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "readFromPreferences failed: $prefName", e)
            null
        }
    }

    private fun readLegacy(context: Context): AgentNameRecord? {
        return try {
            val name = AgentNamePolicy.normalizeName(
                context.getSharedPreferences(
                    PREF_LEGACY,
                    Context.MODE_PRIVATE
                ).getString(KEY_DEVICE_NAME, "")
            ) ?: return null

            AgentNameRecord(
                name = name,
                isCustom = true,
                explicitlyCleared = false,
                source = "legacy_prefs",
                updatedAtMs = 1L,
                revision = 0L,
                changeReason = "legacy_migration"
            )
        } catch (e: Exception) {
            Log.w(TAG, "readLegacy failed", e)
            null
        }
    }

    private fun writeJsonFile(
        target: File,
        identity: Identity
    ): Boolean {
        return try {
            target.parentFile?.mkdirs()

            val json = JSONObject()
                .put("deviceName", identity.name)
                .put("isCustom", identity.isCustom)
                .put("explicitlyCleared", identity.explicitlyCleared)
                .put("updatedAtMs", identity.updatedAtMs)
                .put("revision", identity.revision)
                .put("changeReason", identity.changeReason)
            val temp = File(target.parentFile, target.name + ".tmp")

            temp.writeText(json.toString(), Charsets.UTF_8)
            if (target.exists() && !target.delete()) {
                throw IllegalStateException(
                    "Could not replace identity file: ${target.path}"
                )
            }
            if (!temp.renameTo(target)) {
                target.writeText(json.toString(), Charsets.UTF_8)
                if (!temp.delete()) {
                    Log.w(TAG, "Temporary identity file remains: ${temp.path}")
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "writeJsonFile failed: ${target.path}", e)
            false
        }
    }

    private fun readFromJsonFile(
        file: File,
        source: String
    ): AgentNameRecord? {
        if (!file.exists() || !file.isFile) return null

        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val custom = json.optBoolean("isCustom", true)
            val explicitlyCleared = json.optBoolean(
                "explicitlyCleared",
                false
            ) && !custom
            if (!custom && !explicitlyCleared) {
                return null
            }

            AgentNameRecord(
                name = AgentNamePolicy.normalizeName(
                    json.optString("deviceName", "")
                ).orEmpty(),
                isCustom = custom,
                explicitlyCleared = explicitlyCleared,
                source = source,
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                revision = json.optLong("revision", 0L),
                changeReason = normalizeReason(
                    json.optString("changeReason", ""),
                    if (explicitlyCleared) "explicit_clear" else "stored"
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "readJsonFile failed: ${file.path}", e)
            null
        }
    }

    private fun writeLegacy(
        context: Context,
        name: String
    ): Boolean {
        return try {
            context.getSharedPreferences(
                PREF_LEGACY,
                Context.MODE_PRIVATE
            ).edit()
                .putString(KEY_DEVICE_NAME, name)
                .commit()
        } catch (e: Exception) {
            Log.w(TAG, "legacy identity write failed", e)
            false
        }
    }

    private fun clearPreferences(
        context: Context,
        prefName: String
    ): Boolean {
        return try {
            context.getSharedPreferences(
                prefName,
                Context.MODE_PRIVATE
            ).edit().clear().commit()
        } catch (e: Exception) {
            Log.w(TAG, "clearPreferences failed: $prefName", e)
            false
        }
    }

    private fun normalizeReason(
        value: String?,
        fallback: String
    ): String {
        val normalized = buildString {
            value.orEmpty()
                .trim()
                .lowercase()
                .take(MAX_REASON_LENGTH)
                .forEach { ch ->
                    if (
                        ch.isLetterOrDigit() ||
                        ch == '_' ||
                        ch == '-' ||
                        ch == '.'
                    ) {
                        append(ch)
                    }
                }
        }
        return normalized.ifBlank { fallback }
    }

    private fun deviceProtectedContext(context: Context): Context? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null

        return try {
            context.createDeviceProtectedStorageContext()
        } catch (_: Exception) {
            null
        }
    }

    private fun AgentNameRecord.toIdentity(): Identity {
        return Identity(
            name = if (isCustom) {
                AgentNamePolicy.normalizeName(name).orEmpty()
            } else {
                ""
            },
            isCustom = isCustom,
            source = source,
            updatedAtMs = updatedAtMs,
            revision = revision,
            explicitlyCleared = explicitlyCleared,
            changeReason = changeReason
        )
    }

    private fun Identity.toRecord(): AgentNameRecord {
        return AgentNameRecord(
            name = name,
            isCustom = isCustom,
            explicitlyCleared = explicitlyCleared,
            source = source,
            updatedAtMs = updatedAtMs,
            revision = revision,
            changeReason = changeReason
        )
    }
}
