package dev.rowcrane.engine.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TargetTest {

    @ParameterizedTest
    @EnumSource(value = Environment::class, names = ["PRODUCTION", "UNKNOWN"])
    fun `production and unknown require safeguards`(environment: Environment) {
        assertTrue(environment.requiresProductionSafeguards)
    }

    @ParameterizedTest
    @EnumSource(value = Environment::class, names = ["LOCAL", "DEV", "STAGING"])
    fun `non production environments do not require safeguards`(environment: Environment) {
        assertFalse(environment.requiresProductionSafeguards)
    }

    @Test
    fun `environment defaults to unknown`() {
        assertEquals(Environment.UNKNOWN, SafetyMetadata(readOnly = false).environment)
    }

    @Test
    fun `read only target is not writable`() {
        assertFalse(SafetyMetadata(readOnly = true).writable)
        assertTrue(SafetyMetadata(readOnly = false).writable)
    }

    @Test
    fun `target requires id and display name`() {
        val safety = SafetyMetadata(readOnly = false)
        assertThrows<IllegalArgumentException> { Target(" ", "local", Engine.POSTGRESQL, safety) }
        assertThrows<IllegalArgumentException> { Target("ds-1", "", Engine.POSTGRESQL, safety) }
    }

    @Test
    fun `target database defaults to null`() {
        assertEquals(null, Target("ds-1", "local", Engine.POSTGRESQL, SafetyMetadata(readOnly = false)).database)
    }

    @Test
    fun `target rejects a blank database`() {
        val safety = SafetyMetadata(readOnly = false)
        assertThrows<IllegalArgumentException> { Target("ds-1", "local", Engine.POSTGRESQL, safety, " ") }
    }

    @Test
    fun `target accepts a non blank database`() {
        val safety = SafetyMetadata(readOnly = false)
        assertEquals("test4", Target("ds-1", "local", Engine.POSTGRESQL, safety, "test4").database)
    }
}
