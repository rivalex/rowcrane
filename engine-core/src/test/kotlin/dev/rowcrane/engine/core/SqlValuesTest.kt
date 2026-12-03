package dev.rowcrane.engine.core

import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class SqlValuesTest {

    /** A test double of [java.sql.Array] whose `getArray` returns [elements]. */
    private fun fakeSqlArray(elements: Any): java.sql.Array =
        Proxy.newProxyInstance(
            SqlValuesTest::class.java.classLoader,
            arrayOf(java.sql.Array::class.java),
        ) { _, method, _ ->
            check(method.name == "getArray") { "Unexpected call: ${method.name}" }
            elements
        } as java.sql.Array

    @Test
    fun `an object array becomes a list`() {
        assertEquals(listOf("a", "b"), SqlValues.normalize(arrayOf<Any?>("a", "b")))
    }

    @Test
    fun `nested object arrays become nested lists`() {
        val value = arrayOf<Any?>(arrayOf<Any?>("a", "b"), arrayOf<Any?>("c"))
        assertEquals(listOf(listOf("a", "b"), listOf("c")), SqlValues.normalize(value))
    }

    @Test
    fun `a sql array becomes a list of its elements`() {
        assertEquals(listOf("x", "y"), SqlValues.normalize(fakeSqlArray(arrayOf<Any?>("x", "y"))))
    }

    @Test
    fun `a sql array of sql arrays is normalized recursively`() {
        val inner = fakeSqlArray(arrayOf<Any?>("x"))
        assertEquals(listOf(listOf("x")), SqlValues.normalize(fakeSqlArray(arrayOf<Any?>(inner))))
    }

    @Test
    fun `null stays null`() {
        assertNull(SqlValues.normalize(null))
    }

    @Test
    fun `a plain value is returned unchanged`() {
        val value = "plain"
        assertSame(value, SqlValues.normalize(value))
        assertEquals(42, SqlValues.normalize(42))
    }
}
