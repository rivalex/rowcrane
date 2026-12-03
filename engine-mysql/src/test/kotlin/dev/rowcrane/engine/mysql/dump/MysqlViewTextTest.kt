package dev.rowcrane.engine.mysql.dump

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MysqlViewTextTest {

    @Test
    fun `the qualifier is removed and the case of the rest is kept`() {
        val result = MysqlViewText.stripDatabase(
            "select `u`.`id` AS `id` from `diveraid`.`users` `u`", "diveraid", emptySet(), ignoreCase = false,
        )
        assertEquals("select `u`.`id` AS `id` from `users` `u`", result.text)
        assertEquals(emptySet<String>(), result.foreign)
    }

    @Test
    fun `a lower case qualifier matches a mixed case database with ignoreCase`() {
        val text = "select `m`.`x` from `isolagallinara_wp`.`ig_usermeta` `m`"
        val result = MysqlViewText.stripDatabase(text, "isolagallinara_WP", emptySet(), ignoreCase = true)
        assertEquals("select `m`.`x` from `ig_usermeta` `m`", result.text)
        assertEquals(text, MysqlViewText.stripDatabase(text, "isolagallinara_WP", emptySet(), ignoreCase = false).text)
    }

    @Test
    fun `a string containing the qualifier is left unchanged`() {
        val text = "select 'from `diveraid`.`users`' AS `s`, \"`diveraid`.\" AS `t` from `diveraid`.`users`"
        val result = MysqlViewText.stripDatabase(text, "diveraid", emptySet(), ignoreCase = false)
        assertEquals("select 'from `diveraid`.`users`' AS `s`, \"`diveraid`.\" AS `t` from `users`", result.text)
    }

    @Test
    fun `a string with an escaped quote does not end early`() {
        val text = "select 'it\\'s `diveraid`.' from `diveraid`.`t` where a = 'x''`diveraid`.'"
        val result = MysqlViewText.stripDatabase(text, "diveraid", emptySet(), ignoreCase = false)
        assertEquals("select 'it\\'s `diveraid`.' from `t` where a = 'x''`diveraid`.'", result.text)
    }

    @Test
    fun `comments are left unchanged`() {
        val text = "select 1 /* `diveraid`.`a` */ -- `diveraid`.`b`\n, 2 # `diveraid`.`c`\nfrom `diveraid`.`t`"
        val result = MysqlViewText.stripDatabase(text, "diveraid", setOf("other"), ignoreCase = false)
        assertEquals("select 1 /* `diveraid`.`a` */ -- `diveraid`.`b`\n, 2 # `diveraid`.`c`\nfrom `t`", result.text)
        assertEquals(emptySet<String>(), result.foreign)
    }

    @Test
    fun `a reference to another database of the set is reported`() {
        val result = MysqlViewText.stripDatabase(
            "select 1 from `diveraid`.`a` join `Other`.`b`", "diveraid", setOf("other", "third"), ignoreCase = true,
        )
        assertEquals("select 1 from `a` join `Other`.`b`", result.text)
        assertEquals(setOf("other"), result.foreign)
        val exact = MysqlViewText.stripDatabase(
            "select 1 from `diveraid`.`a` join `other`.`b`", "diveraid", setOf("other"), ignoreCase = false,
        )
        assertEquals(setOf("other"), exact.foreign)
    }

    @Test
    fun `a backticked identifier with a doubled backtick is one identifier`() {
        val result = MysqlViewText.stripDatabase(
            "select 1 from `we``ird`.`t` join `we``ird`.`u`, `x`.`diveraid`.`y`", "we`ird", emptySet(), false,
        )
        assertEquals("select 1 from `t` join `u`, `x`.`diveraid`.`y`", result.text)
        val unchanged = MysqlViewText.stripDatabase("select 1 from `we``ird`.`t`", "we", emptySet(), false)
        assertEquals("select 1 from `we``ird`.`t`", unchanged.text)
    }

    @Test
    fun `an identifier not followed by a dot is kept`() {
        val result = MysqlViewText.stripDatabase("select `diveraid` from `diveraid`.`t`", "diveraid", emptySet(), false)
        assertEquals("select `diveraid` from `t`", result.text)
    }

    @Test
    fun `references lists the dumped views a text uses`() {
        val text = "select 1 from `v_a` join `d`.`V_B` where x = '`v_c`' -- `v_d`"
        assertEquals(setOf("v_a"), MysqlViewText.references(text, setOf("v_a", "v_b", "v_c", "v_d"), false))
        assertEquals(setOf("v_a", "v_b"), MysqlViewText.references(text, setOf("v_a", "v_b", "v_c", "v_d"), true))
    }
}
