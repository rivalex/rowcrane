package dev.rowcrane.engine.postgres

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PostgresUrlsTest {

    @Test
    fun `replaces the existing database`() {
        assertEquals(
            "jdbc:postgresql://localhost:5432/test4",
            PostgresUrls.withDatabase("jdbc:postgresql://localhost:5432/rivalex", "test4"),
        )
    }

    @Test
    fun `adds the database when the path is missing`() {
        assertEquals(
            "jdbc:postgresql://localhost:5432/test4",
            PostgresUrls.withDatabase("jdbc:postgresql://localhost:5432", "test4"),
        )
    }

    @Test
    fun `adds the database when the path is a bare slash`() {
        assertEquals(
            "jdbc:postgresql://localhost:5432/test4",
            PostgresUrls.withDatabase("jdbc:postgresql://localhost:5432/", "test4"),
        )
    }

    @Test
    fun `keeps the query string`() {
        assertEquals(
            "jdbc:postgresql://localhost/test4?sslmode=require&connectTimeout=5",
            PostgresUrls.withDatabase("jdbc:postgresql://localhost/rivalex?sslmode=require&connectTimeout=5", "test4"),
        )
    }

    @Test
    fun `keeps a multi host authority`() {
        assertEquals(
            "jdbc:postgresql://h1:5432,h2:5433/test4",
            PostgresUrls.withDatabase("jdbc:postgresql://h1:5432,h2:5433/rivalex", "test4"),
        )
    }

    @Test
    fun `percent encodes the database`() {
        assertEquals(
            "jdbc:postgresql://localhost:5432/my%20db%3Fx",
            PostgresUrls.withDatabase("jdbc:postgresql://localhost:5432/rivalex", "my db?x"),
        )
    }

    @Test
    fun `rejects a non postgresql url`() {
        assertThrows<IllegalArgumentException> { PostgresUrls.withDatabase("jdbc:mysql://localhost/x", "test4") }
    }

    @Test
    fun `rejects the short form url`() {
        assertThrows<IllegalArgumentException> { PostgresUrls.withDatabase("jdbc:postgresql:rivalex", "test4") }
    }

    @Test
    fun `rejects a blank database`() {
        assertThrows<IllegalArgumentException> {
            PostgresUrls.withDatabase("jdbc:postgresql://localhost:5432/rivalex", " ")
        }
    }
}
