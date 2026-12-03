package dev.rowcrane.engine.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class EnvironmentDotsTest {

    @Test
    fun `every tag has its default dot and unknown has none`() {
        assertEquals(EnvironmentDot.RED, EnvironmentDots.default(Environment.PRODUCTION))
        assertEquals(EnvironmentDot.ORANGE, EnvironmentDots.default(Environment.STAGING))
        assertEquals(EnvironmentDot.BLUE, EnvironmentDots.default(Environment.DEV))
        assertEquals(EnvironmentDot.GREEN, EnvironmentDots.default(Environment.LOCAL))
        assertNull(EnvironmentDots.default(Environment.UNKNOWN))
    }

    @ParameterizedTest
    @EnumSource(value = Environment::class, mode = EnumSource.Mode.EXCLUDE, names = ["UNKNOWN"])
    fun `a missing, empty or unknown stored value gives the default`(environment: Environment) {
        val default = EnvironmentDots.default(environment)
        assertEquals(default, EnvironmentDots.decode(null, environment))
        assertEquals(default, EnvironmentDots.decode("", environment))
        assertEquals(default, EnvironmentDots.decode("PINK", environment))
    }

    @ParameterizedTest
    @EnumSource(value = Environment::class, mode = EnumSource.Mode.EXCLUDE, names = ["UNKNOWN"])
    fun `a stored dot name is decoded whatever the default`(environment: Environment) {
        assertEquals(EnvironmentDot.BLUE, EnvironmentDots.decode("BLUE", environment))
    }

    @Test
    fun `unknown has no dot whatever is stored`() {
        assertNull(EnvironmentDots.decode("RED", Environment.UNKNOWN))
        assertNull(EnvironmentDots.decode(null, Environment.UNKNOWN))
    }

    @Test
    fun `the particle ends with an en space and keeps a label with spaces`() {
        val particle = EnvironmentDots.particle("Very Production")
        assertTrue(particle.endsWith(" "))
        assertEquals("Very Production ", particle)
    }
}
