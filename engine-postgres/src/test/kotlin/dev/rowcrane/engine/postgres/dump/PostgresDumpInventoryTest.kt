package dev.rowcrane.engine.postgres.dump

import dev.rowcrane.engine.core.Engine
import dev.rowcrane.engine.core.TableRef
import dev.rowcrane.engine.core.dump.DumpContent
import dev.rowcrane.engine.core.dump.DumpHeader
import dev.rowcrane.engine.core.dump.FileStamp
import dev.rowcrane.engine.core.dump.RestoreInventory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.time.Instant

class PostgresDumpInventoryTest {
    @Test
    fun `a PostgreSQL inventory is a restore inventory with the shared fields`() {
        val header = DumpHeader(
            "test", Engine.POSTGRESQL, "18.0", "d", Instant.parse("2026-11-04T10:00:00Z"),
            DumpContent.STRUCTURE_AND_DATA, false, false, emptyMap(),
        )
        val stamp = FileStamp(10, 20)
        val table = TableRef("public", "t")
        val view = TableRef("public", "v")
        val inventory = PostgresDumpInventory(
            header, stamp, emptyList(), emptyList(), emptyList(), listOf(table), listOf(view),
            emptyList(), emptyList(), emptyList(), emptyList(), 7, emptyList(), emptyList(), emptyList(),
        )
        val shared: RestoreInventory = inventory
        assertSame(header, shared.header)
        assertSame(stamp, shared.stamp)
        assertEquals(listOf(table), shared.tables)
        assertEquals(listOf(view), shared.views)
        assertEquals(7, shared.statements)
    }
}
