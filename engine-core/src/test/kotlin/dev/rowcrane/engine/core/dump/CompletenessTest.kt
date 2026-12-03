package dev.rowcrane.engine.core.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CompletenessTest {

    @Test
    fun `no unsupported object passes`() {
        Completeness.check(emptyList())
    }

    @Test
    fun `every unsupported object is listed by name`() {
        val ex = assertThrows<DumpUnsupportedException> {
            Completeness.check(listOf("function public.f", "trigger t on public.a", "type public.mood"))
        }
        assertEquals(listOf("function public.f", "trigger t on public.a", "type public.mood"), ex.found)
        listOf("function public.f", "trigger t on public.a", "type public.mood").forEach {
            assertEquals(true, ex.message!!.contains(it))
        }
    }
}
