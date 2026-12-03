package dev.rowcrane.engine.core

import dev.rowcrane.engine.core.EnvironmentColours.Change
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EnvironmentColoursTest {
    @Test
    fun `every dot maps to a name of the IDE palette`() {
        val palette = setOf("gray", "violet", "blue", "teal", "green", "yellow", "orange", "red", "rose")
        EnvironmentDot.entries.forEach { assertEquals(true, EnvironmentColours.ideColour(it) in palette, it.name) }
        assertEquals("red", EnvironmentColours.ideColour(EnvironmentDot.RED))
        assertEquals("violet", EnvironmentColours.ideColour(EnvironmentDot.PURPLE))
        assertEquals("gray", EnvironmentColours.ideColour(EnvironmentDot.GRAY))
        assertEquals("teal", EnvironmentColours.ideColour(EnvironmentDot.TEAL))
    }

    @Test
    fun `a data source without colour gets the colour of its tag`() {
        assertEquals(Change.Set("red"), EnvironmentColours.change(true, null, null, "red"))
    }

    @Test
    fun `a colour chosen by hand is never replaced or removed`() {
        assertEquals(Change.Keep, EnvironmentColours.change(true, "blue", null, "red"))
        assertEquals(Change.Keep, EnvironmentColours.change(false, "blue", null, "red"))
        assertEquals(Change.Keep, EnvironmentColours.change(true, "blue", "red", "red"))
        assertEquals(Change.Keep, EnvironmentColours.change(true, "blue", "red", null))
    }

    @Test
    fun `a colour set by Rowcrane follows the tag`() {
        assertEquals(Change.Set("green"), EnvironmentColours.change(true, "red", "red", "green"))
        assertEquals(Change.Keep, EnvironmentColours.change(true, "red", "red", "red"))
    }

    @Test
    fun `a colour set by Rowcrane is removed when the tag goes or the setting is off`() {
        assertEquals(Change.Clear, EnvironmentColours.change(true, "red", "red", null))
        assertEquals(Change.Clear, EnvironmentColours.change(false, "red", "red", "red"))
    }

    @Test
    fun `nothing changes without a tag or with the setting off when Rowcrane set nothing`() {
        assertEquals(Change.Keep, EnvironmentColours.change(true, null, null, null))
        assertEquals(Change.Keep, EnvironmentColours.change(false, null, null, "red"))
    }

    @Test
    fun `the same colour chosen by hand is kept and not claimed`() {
        assertEquals(Change.Keep, EnvironmentColours.change(true, "red", null, "red"))
    }

    @Test
    fun `a colour Rowcrane set and the user removed is set again`() {
        assertEquals(Change.Set("red"), EnvironmentColours.change(true, null, "red", "red"))
    }

    @Test
    fun `an empty id and the "No Color" marker both mean no colour`() {
        assertEquals(Change.Set("red"), EnvironmentColours.change(true, "", null, "red"))
        assertEquals(Change.Set("red"), EnvironmentColours.change(true, "-", null, "red"))
        assertEquals(Change.Keep, EnvironmentColours.change(true, "", null, null))
        assertEquals(Change.Keep, EnvironmentColours.change(true, "-", null, null))
        assertEquals(Change.Keep, EnvironmentColours.change(false, "-", null, "red"))
    }
}
