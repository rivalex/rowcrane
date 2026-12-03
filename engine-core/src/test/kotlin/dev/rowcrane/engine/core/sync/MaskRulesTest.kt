package dev.rowcrane.engine.core.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MaskRulesTest {

    private val defaults = MaskRules.DEFAULTS

    @Test
    fun `the defaults mask by name part, ignoring case, and ordinary names are not masked`() {
        listOf(
            "password", "remember_token", "two_factor_secret", "two_factor_recovery_codes", "credential",
            "credential_id", "payload", "tokens_count", "API_KEY", "apiKey", "apikey", "private_key",
        ).forEach { assertEquals(true, defaults.column("users", it), it) }
        listOf("name", "email", "expire_date", "price_cents", "parent_id", "text").forEach {
            assertEquals(false, defaults.column("users", it), it)
        }
    }

    @Test
    fun `the defaults mask the cache value and the job batch options, not the other columns of those tables`() {
        assertEquals(true, defaults.column("cache", "value"))
        assertEquals(true, defaults.column("job_batches", "options"))
        assertEquals(false, defaults.column("cache", "key"))
        assertEquals(false, defaults.column("settings", "value"))
        assertEquals(true, defaults.column("users", "remember_token"))
    }

    @Test
    fun `the defaults mask every column of sessions and the sessions rows as a whole`() {
        assertEquals(true, defaults.wholeRow("sessions"))
        assertEquals(true, defaults.wholeRow("SESSIONS"))
        assertEquals(true, defaults.column("sessions", "id"))
        assertEquals(true, defaults.column("sessions", "ip_address"))
        assertEquals(false, defaults.wholeRow("users"))
        assertEquals(false, defaults.column("users", "id"))
        assertEquals(false, defaults.column("name", "name"))
    }

    @Test
    fun `a rule for one table does not mask the same column of another table`() {
        val rules = MaskRules(listOf(MaskRule("customers", MaskMatch.EXACT, "iban")))
        assertEquals(true, rules.column("customers", "iban"))
        assertEquals(false, rules.column("orders", "iban"))
        assertEquals(false, rules.column("customers", "iban_prefix"))
    }

    @Test
    fun `a rule with no table applies to every table and contains matches a part of the name`() {
        val rules = MaskRules(listOf(MaskRule("", MaskMatch.CONTAINS, "fiscal")))
        assertEquals(true, rules.column("customers", "fiscal_code"))
        assertEquals(true, rules.column("orders", "customer_fiscal"))
        assertEquals(false, rules.column("orders", "total"))
    }

    @Test
    fun `matching ignores case for the table, the column and the rule`() {
        val rules = MaskRules(listOf(MaskRule("Customers", MaskMatch.EXACT, "IBAN"), MaskRule(null, MaskMatch.CONTAINS, "SeCrEt")))
        assertEquals(true, rules.column("CUSTOMERS", "iban"))
        assertEquals(true, rules.column("customers", "Iban"))
        assertEquals(true, rules.column("any", "my_SECRET_x"))
    }

    @Test
    fun `a rule with a blank column and a whole row rule without a table mask nothing`() {
        val rules = MaskRules(listOf(MaskRule(null, MaskMatch.CONTAINS, ""), MaskRule(null, MaskMatch.WHOLE_ROW, ""), MaskRule("t", MaskMatch.EXACT, " ")))
        assertEquals(false, rules.column("t", "id"))
        assertEquals(false, rules.wholeRow("t"))
    }

    @Test
    fun `encode then parse returns the same rules, the defaults included`() {
        val rules = listOf(
            MaskRule(null, MaskMatch.CONTAINS, "secret"),
            MaskRule("customers", MaskMatch.EXACT, "iban"),
            MaskRule("sessions", MaskMatch.WHOLE_ROW, ""),
        )
        assertEquals(rules, MaskRules.parse(MaskRules.encode(rules)).rules)
        assertEquals(defaults.rules, MaskRules.parse(MaskRules.encode(defaults.rules)).rules)
        assertEquals("\tCONTAINS\tsecret\ncustomers\tEXACT\tiban\nsessions\tWHOLE_ROW\t", MaskRules.encode(rules))
    }

    @Test
    fun `null gives the defaults and an empty text gives no rules`() {
        assertEquals(defaults.rules, MaskRules.parse(null).rules)
        assertEquals(emptyList<MaskRule>(), MaskRules.parse("").rules)
        assertEquals("", MaskRules.encode(emptyList()))
    }

    @Test
    fun `a malformed line or an unknown match is skipped and the fields are trimmed`() {
        val text = "only one field\n" +
            "a\tCONTAINS\n" +
            "a\tCONTAINS\tb\tc\n" +
            "a\tSTARTS\tb\n" +
            "\n" +
            " users \t EXACT \t email \n" +
            "sessions\tWHOLE_ROW\t\n" +
            "\tWHOLE_ROW\t"
        assertEquals(
            listOf(
                MaskRule("users", MaskMatch.EXACT, "email"),
                MaskRule("sessions", MaskMatch.WHOLE_ROW, ""),
                MaskRule(null, MaskMatch.WHOLE_ROW, ""),
            ),
            MaskRules.parse(text).rules,
        )
    }

    @Test
    fun `every problem of a rule is reported with its index`() {
        val rules = listOf(
            MaskRule(null, MaskMatch.CONTAINS, "ok"),
            MaskRule(null, MaskMatch.CONTAINS, " "),
            MaskRule("t", MaskMatch.EXACT, ""),
            MaskRule("t", MaskMatch.WHOLE_ROW, ""),
            MaskRule(null, MaskMatch.WHOLE_ROW, ""),
            MaskRule(" ", MaskMatch.WHOLE_ROW, "x"),
        )
        assertEquals(
            listOf(
                1 to MaskRuleProblem.BLANK_COLUMN,
                2 to MaskRuleProblem.BLANK_COLUMN,
                4 to MaskRuleProblem.WHOLE_ROW_WITHOUT_TABLE,
                5 to MaskRuleProblem.WHOLE_ROW_WITHOUT_TABLE,
            ),
            MaskRules.problems(rules),
        )
        assertEquals(emptyList<Pair<Int, MaskRuleProblem>>(), MaskRules.problems(defaults.rules))
    }

    @Test
    fun `a tab or a line break in the table or the column is a problem, even in a whole row rule`() {
        val rules = listOf(
            MaskRule("cu\tstomers", MaskMatch.EXACT, "iban"),
            MaskRule(null, MaskMatch.CONTAINS, "ib\nan"),
            MaskRule("t", MaskMatch.WHOLE_ROW, "\r"),
            MaskRule("customers", MaskMatch.EXACT, "iban"),
        )
        assertEquals(
            listOf(
                0 to MaskRuleProblem.CONTROL_CHARACTER,
                1 to MaskRuleProblem.CONTROL_CHARACTER,
                2 to MaskRuleProblem.CONTROL_CHARACTER,
            ),
            MaskRules.problems(rules),
        )
    }

    @Test
    fun `the key is masked when the table is masked whole or any key column matches a rule`() {
        val rules = MaskRules(listOf(MaskRule("customers", MaskMatch.EXACT, "iban")))
        assertEquals(true, rules.key("Customers", listOf("country", "IBAN")))
        assertEquals(false, rules.key("customers", listOf("id")))
        assertEquals(false, rules.key("orders", listOf("iban")))
        assertEquals(true, defaults.key("sessions", listOf("id")))
        assertEquals(true, defaults.key("personal_access_tokens", listOf("token")))
        assertEquals(false, defaults.key("users", listOf("id")))
    }
}
