package tdg.oculuswirelessadb.agent

internal data class AgentNameRecord(
    val name: String,
    val isCustom: Boolean,
    val explicitlyCleared: Boolean,
    val source: String,
    val updatedAtMs: Long,
    val revision: Long,
    val changeReason: String
)

internal object AgentNamePolicy {
    private const val MAX_NAME_LENGTH = 64

    fun normalizeName(value: String?): String? {
        if (value.isNullOrBlank()) {
            return null
        }

        val normalized = buildString {
            value.trim().forEach { ch ->
                if (!ch.isISOControl() && length < MAX_NAME_LENGTH) {
                    append(ch)
                }
            }
        }.trim()

        return normalized.ifBlank { null }
    }

    fun select(records: List<AgentNameRecord>): AgentNameRecord {
        return records
            .filter {
                (it.explicitlyCleared && !it.isCustom) ||
                        (it.isCustom && normalizeName(it.name) != null)
            }
            .maxWithOrNull(
                compareBy<AgentNameRecord> { it.revision }
                    .thenBy { if (it.explicitlyCleared) 1 else 0 }
                    .thenBy { it.updatedAtMs }
                    .thenBy { sourcePriority(it.source) }
            )
            ?: AgentNameRecord(
                name = "",
                isCustom = false,
                explicitlyCleared = false,
                source = "generated",
                updatedAtMs = 0L,
                revision = 0L,
                changeReason = "generated"
            )
    }

    fun nextRevision(records: List<AgentNameRecord>): Long {
        val current = records.maxOfOrNull { it.revision } ?: 0L
        return if (current >= Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            current.coerceAtLeast(0L) + 1L
        }
    }

    private fun sourcePriority(source: String): Int {
        return when (source) {
            "credential_prefs" -> 5
            "device_protected_prefs" -> 4
            "no_backup_dir" -> 3
            "files_dir" -> 2
            "legacy_prefs" -> 1
            else -> 0
        }
    }
}
