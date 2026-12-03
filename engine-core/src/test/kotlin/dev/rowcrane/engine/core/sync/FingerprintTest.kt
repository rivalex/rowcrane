package dev.rowcrane.engine.core.sync

import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class FingerprintTest {

    private val t = table("users")

    private fun request(
        tables: List<SyncTable> = listOf(t),
        sourceId: String = "s",
        sourceDatabase: String = "sdb",
        sourceSchema: String = "public",
        targetId: String = "t",
        targetDatabase: String = "tdb",
        operations: Set<Operation> = setOf(Operation.INSERT, Operation.UPDATE),
        excluded: Map<String, Set<List<Any?>>> = emptyMap(),
        targetSchema: String = "public",
    ) = SyncRequest(sourceId, sourceDatabase, sourceSchema, targetId, targetDatabase, targetSchema, operations, tables, excluded)

    private fun changes(vararg c: Change) = mapOf("users" to c.toList())

    private val insert = Insert(listOf(1), listOf(1, "a", "x"))

    private fun hash(r: SyncRequest = request(), c: Map<String, List<Change>> = changes(insert)) = Fingerprint.compute(r, c)

    @Test
    fun `same input gives the same hash`() {
        assertEquals(hash(), hash())
        assertEquals(64, hash().length)
    }

    @Test
    fun `a changed request field changes the hash`() {
        assertNotEquals(hash(), hash(request(targetSchema = "other")))
        assertNotEquals(hash(), hash(request(operations = setOf(Operation.INSERT))))
        assertNotEquals(hash(), hash(request(sourceId = "s2")))
        assertNotEquals(hash(), hash(request(sourceDatabase = "sdb2")))
        assertNotEquals(hash(), hash(request(sourceSchema = "other")))
        assertNotEquals(hash(), hash(request(targetId = "t2")))
        assertNotEquals(hash(), hash(request(targetDatabase = "tdb2")))
        assertNotEquals(hash(), hash(request(tables = listOf(t.copy(name = "other"))), mapOf("other" to listOf(insert))))
        assertNotEquals(hash(), hash(request(tables = listOf(t.copy(key = listOf("name"))))))
        assertNotEquals(hash(), hash(request(tables = listOf(t.copy(compare = listOf("name"))))))
    }

    @Test
    fun `a kept column changes the hash`() {
        val kept = t.copy(keepTarget = listOf("code"))
        assertNotEquals(hash(), hash(request(tables = listOf(kept))))
        assertNotEquals(
            hash(request(tables = listOf(kept))),
            hash(request(tables = listOf(t.copy(keepTarget = listOf("name"))))),
        )
        assertEquals(hash(request(tables = listOf(kept))), hash(request(tables = listOf(kept))))
    }

    @Test
    fun `a changed value or key changes the hash`() {
        assertNotEquals(hash(), hash(c = changes(Insert(listOf(1), listOf(1, "b", "x")))))
        assertNotEquals(hash(), hash(c = changes(Insert(listOf(2), listOf(1, "a", "x")))))
    }

    @Test
    fun `a changed operation changes the hash`() {
        val update = Update(listOf(1), listOf(1, "a", "x"), listOf(1, "a", "x"), listOf("name"))
        val delete = Delete(listOf(1), listOf(1, "a", "x"))
        assertNotEquals(hash(), hash(c = changes(update)))
        assertNotEquals(hash(c = changes(update)), hash(c = changes(delete)))
    }

    @Test
    fun `an excluded key removes its change and changes the hash`() {
        val excluded = hash(request(excluded = mapOf("users" to setOf(listOf<Any?>(1)))))
        assertNotEquals(hash(), excluded)
        assertNotEquals(excluded, hash(request(excluded = mapOf("users" to setOf(listOf<Any?>(9))))))
        // The excluded change itself no longer matters.
        val other = Insert(listOf(1), listOf(1, "zzz", "x"))
        assertEquals(excluded, hash(request(excluded = mapOf("users" to setOf(listOf<Any?>(1)))), changes(other)))
    }

    @Test
    fun `string one and number one differ`() {
        assertNotEquals(
            hash(c = changes(Insert(listOf("1"), listOf("1", "a", "x")))),
            hash(c = changes(Insert(listOf(1), listOf(1, "a", "x")))),
        )
    }

    @Test
    fun `decimal one point zero and integer one are equal`() {
        assertEquals(
            hash(c = changes(Insert(listOf(BigDecimal("1.0")), listOf(BigDecimal("1.0"), "a", "x")))),
            hash(c = changes(Insert(listOf(1L), listOf(1, "a", "x")))),
        )
    }

    @Test
    fun `null and empty string differ and values do not run together`() {
        assertNotEquals(
            hash(c = changes(Insert(listOf(1), listOf(1, null, "x")))),
            hash(c = changes(Insert(listOf(1), listOf(1, "", "x")))),
        )
        assertNotEquals(
            hash(c = changes(Insert(listOf(1), listOf(1, "ab", "c")))),
            hash(c = changes(Insert(listOf(1), listOf(1, "a", "bc")))),
        )
    }
}
