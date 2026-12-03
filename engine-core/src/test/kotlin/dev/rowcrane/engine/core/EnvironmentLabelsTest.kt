package dev.rowcrane.engine.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class EnvironmentLabelsTest {

    @Test
    fun `unknown has no tree label`() {
        assertNull(EnvironmentLabels.treeLabel(Environment.UNKNOWN))
    }

    @ParameterizedTest
    @EnumSource(value = Environment::class, mode = EnumSource.Mode.EXCLUDE, names = ["UNKNOWN"])
    fun `a tagged environment has its bundle key as tree label`(environment: Environment) {
        assertEquals("environment.${environment.name}", EnvironmentLabels.treeLabel(environment))
    }
}
