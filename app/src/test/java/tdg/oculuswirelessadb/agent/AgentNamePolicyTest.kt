package tdg.oculuswirelessadb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNamePolicyTest {
    @Test
    fun `explicit clear tombstone survives stale custom layer`() {
        val staleCustom = record(
            name = "Manager-07",
            custom = true,
            revision = 0L,
            updatedAtMs = Long.MAX_VALUE
        )
        val clear = record(
            name = "",
            custom = false,
            cleared = true,
            revision = 1L,
            updatedAtMs = 1L,
            reason = "pc_registry_remove"
        )

        val selected = AgentNamePolicy.select(
            listOf(staleCustom, clear)
        )

        assertTrue(selected.explicitlyCleared)
        assertFalse(selected.isCustom)
        assertEquals("", selected.name)
        assertEquals(1L, selected.revision)
        assertEquals("pc_registry_remove", selected.changeReason)
    }

    @Test
    fun `equal revision tombstone wins without depending on timestamp`() {
        val custom = record(
            name = "Manager-08",
            custom = true,
            revision = 4L,
            updatedAtMs = Long.MAX_VALUE
        )
        val tombstone = record(
            name = "",
            custom = false,
            cleared = true,
            revision = 4L,
            updatedAtMs = 1L
        )

        assertTrue(
            AgentNamePolicy.select(listOf(custom, tombstone))
                .explicitlyCleared
        )
    }

    @Test
    fun `generated blank records do not overwrite custom value`() {
        val custom = record(
            name = "Manager-09",
            custom = true,
            revision = 2L,
            updatedAtMs = 20L
        )
        val generated = record(
            name = "",
            custom = false,
            revision = 99L,
            updatedAtMs = 999L
        )

        val selected = AgentNamePolicy.select(listOf(generated, custom))

        assertTrue(selected.isCustom)
        assertEquals("Manager-09", selected.name)
    }

    @Test
    fun `next revision is monotonic across surviving records`() {
        val records = listOf(
            record(name = "A", custom = true, revision = 2L),
            record(
                name = "",
                custom = false,
                cleared = true,
                revision = 7L
            ),
            record(name = "", custom = false, revision = 20L)
        )

        assertEquals(21L, AgentNamePolicy.nextRevision(records))
    }

    private fun record(
        name: String,
        custom: Boolean,
        cleared: Boolean = false,
        revision: Long = 0L,
        updatedAtMs: Long = 0L,
        reason: String = "test"
    ) = AgentNameRecord(
        name = name,
        isCustom = custom,
        explicitlyCleared = cleared,
        source = "credential_prefs",
        updatedAtMs = updatedAtMs,
        revision = revision,
        changeReason = reason
    )
}
