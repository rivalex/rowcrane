package dev.rowcrane.engine.core.dump

import dev.rowcrane.engine.core.TableRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DumpDefaultsTest {
    @Test
    fun `the Laravel tables are the six known ones`() {
        assertEquals(
            setOf("sessions", "cache", "cache_locks", "jobs", "job_batches", "failed_jobs"),
            DumpDefaults.DEFAULT_DATA_EXCLUDED,
        )
    }

    @Test
    fun `the Laravel tables that exist are found in two schemas`() {
        val tables = listOf(
            TableRef("public", "users"),
            TableRef("public", "sessions"),
            TableRef("public", "jobs"),
            TableRef("app", "cache"),
            TableRef("app", "failed_jobs"),
            TableRef("app", "orders"),
            TableRef(null, "job_batches"),
        )
        assertEquals(
            setOf(
                TableRef("public", "sessions"),
                TableRef("public", "jobs"),
                TableRef("app", "cache"),
                TableRef("app", "failed_jobs"),
                TableRef(null, "job_batches"),
            ),
            DumpDefaults.dataExcludedFirstTime(tables),
        )
    }

    @Test
    fun `nothing is offered when no Laravel table exists`() {
        assertEquals(emptySet<TableRef>(), DumpDefaults.dataExcludedFirstTime(listOf(TableRef("public", "users"))))
        assertEquals(emptySet<TableRef>(), DumpDefaults.dataExcludedFirstTime(emptyList()))
    }

    @Test
    fun `parseNames of null is the six default names`() {
        assertEquals(DumpDefaults.DEFAULT_DATA_EXCLUDED, DumpDefaults.parseNames(null))
    }

    @Test
    fun `parseNames trims the lines and drops the blank ones`() {
        assertEquals(setOf("a", "b"), DumpDefaults.parseNames("  a \n\n b "))
    }

    @Test
    fun `parseNames of an empty or blank text is the empty set`() {
        assertEquals(emptySet<String>(), DumpDefaults.parseNames(""))
        assertEquals(emptySet<String>(), DumpDefaults.parseNames("  \n "))
    }

    @Test
    fun `encodeNames sorts and round-trips through parseNames`() {
        val names = setOf("jobs", "cache", "audit")
        assertEquals("audit\ncache\njobs", DumpDefaults.encodeNames(names))
        assertEquals(names, DumpDefaults.parseNames(DumpDefaults.encodeNames(names)))
        assertEquals(emptySet<String>(), DumpDefaults.parseNames(DumpDefaults.encodeNames(emptySet())))
    }

    @Test
    fun `dataExcludedFirstTime with custom names matches only those`() {
        val tables = listOf(TableRef("public", "sessions"), TableRef("public", "audit"), TableRef("app", "audit"))
        assertEquals(
            setOf(TableRef("public", "audit"), TableRef("app", "audit")),
            DumpDefaults.dataExcludedFirstTime(tables, setOf("audit")),
        )
    }
}
