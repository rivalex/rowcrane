package dev.rowcrane.engine.postgres.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SequenceReferencesTest {

    @Test
    fun `a qualified sequence`() {
        assertEquals(listOf("b" to "s"), SequenceReferences.referenced("nextval('b.s'::regclass)"))
    }

    @Test
    fun `quoted parts with a dot, a quote and a doubled single quote`() {
        assertEquals(
            listOf("My.Schema" to "it's \"x\""),
            SequenceReferences.referenced("nextval('\"My.Schema\".\"it''s \"\"x\"\"\"'::regclass)"),
        )
    }

    @Test
    fun `several calls and other text in one default`() {
        assertEquals(
            listOf("a" to "x", "b" to "y"),
            SequenceReferences.referenced("(nextval('a.x'::regclass) + nextval('b.y'::regclass))"),
        )
    }

    @Test
    fun `defaults without a sequence and unqualified names give nothing`() {
        assertEquals(emptyList<Pair<String, String>>(), SequenceReferences.referenced("now()"))
        assertEquals(emptyList<Pair<String, String>>(), SequenceReferences.referenced("nextval('s'::regclass)"))
        assertEquals(emptyList<Pair<String, String>>(), SequenceReferences.referenced("'a.b'::text"))
    }
}
