package dev.rowcrane.engine.core.compare

import dev.rowcrane.engine.core.model.TableDef
import dev.rowcrane.engine.core.sync.Change
import dev.rowcrane.engine.core.sync.Delete
import dev.rowcrane.engine.core.sync.Insert
import dev.rowcrane.engine.core.sync.MaskMatch
import dev.rowcrane.engine.core.sync.MaskRule
import dev.rowcrane.engine.core.sync.MaskRules
import dev.rowcrane.engine.core.sync.RowComparison
import dev.rowcrane.engine.core.sync.Update
import dev.rowcrane.engine.core.sync.layoutOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class QuickCompareCsvTest {

    private val header = "table,where,key,differing columns" + ",column,A value,B value".repeat(3) + "\r\n"

    private val def = TableDef(
        "public", "t", null, null, false, emptyList(), null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
    )

    private fun comparison(vararg changes: Change) = TableComparison(
        TablePair(def, def, CompareMode.ROWS, null, listOf("id", "name", "password"), emptyList()),
        3, 3,
        RowComparison(1, 1, 1, 0, 0, 0, changes.toList()),
        layoutOf("t", "id", "name", "password"),
        CompareOutcome.DIFFERENT,
    )

    private val insert = Insert(listOf(1), listOf(1, "n", "pw"))
    private val delete = Delete(listOf(2), listOf(2, "gone", "pw0"))
    private val update = Update(listOf(3), listOf(3, "old", "pw1"), listOf(3, "new", "pw2"), listOf("name", "password"))

    private val none = MaskRules(emptyList())

    @Test
    fun `the header names the fixed columns and one triple per column of the widest row`() {
        assertEquals(header, QuickCompareCsv.csv(listOf(comparison(insert)), none).substringBefore("t,"))
    }

    @Test
    fun `a row only in A, only in B and a different row are one line each`() {
        val text = QuickCompareCsv.csv(listOf(comparison(insert, delete, update)), none)
        assertEquals(
            header +
                "t,only in A,1,,id,1,,name,n,,password,pw,\r\n" +
                "t,only in B,2,,id,,2,name,,gone,password,,pw0\r\n" +
                "t,different,3,\"name, password\",id,3,3,name,new,old,password,pw2,pw1\r\n",
            text,
        )
    }

    @Test
    fun `a default rule masks the values of its column and a null stays empty`() {
        val withNull = Insert(listOf(4), listOf(4, null, null))
        val text = QuickCompareCsv.csv(listOf(comparison(insert, update, withNull)), MaskRules.DEFAULTS)
        assertEquals(
            header +
                "t,only in A,1,,id,1,,name,n,,password,[masked],\r\n" +
                "t,different,3,\"name, password\",id,3,3,name,new,old,password,[masked],[masked]\r\n" +
                "t,only in A,4,,id,4,,name,,,password,,\r\n",
            text,
        )
    }

    @Test
    fun `a custom rule masks the column it names and the others stay in clear`() {
        val text = QuickCompareCsv.csv(listOf(comparison(update)), MaskRules(listOf(MaskRule(null, MaskMatch.EXACT, "name"))))
        assertEquals(
            header + "t,different,3,\"name, password\",id,3,3,name,[masked],[masked],password,pw2,pw1\r\n",
            text,
        )
    }

    @Test
    fun `a rule on a key column masks the key field too`() {
        val text = QuickCompareCsv.csv(listOf(comparison(update)), MaskRules(listOf(MaskRule("t", MaskMatch.EXACT, "ID"))))
        assertEquals(
            header + "t,different,[masked],\"name, password\",id,[masked],[masked],name,new,old,password,pw2,pw1\r\n",
            text,
        )
    }

    @Test
    fun `a table masked as a whole hides its keys and every value`() {
        val withNull = Insert(listOf(4), listOf(4, null, "x"))
        val text = QuickCompareCsv.csv(
            listOf(comparison(delete, update, withNull)),
            MaskRules(listOf(MaskRule("t", MaskMatch.WHOLE_ROW, ""))),
        )
        assertEquals(
            header +
                "t,only in B,[masked],,id,,[masked],name,,[masked],password,,[masked]\r\n" +
                "t,different,[masked],\"name, password\",id,[masked],[masked],name,[masked],[masked],password,[masked],[masked]\r\n" +
                "t,only in A,[masked],,id,[masked],,name,,,password,[masked],\r\n",
            text,
        )
    }

    @Test
    fun `a table compared by counts has no line and an empty result is the header alone`() {
        val counts = TableComparison(
            TablePair(def, def, CompareMode.COUNTS, CountsReason.NO_PRIMARY_KEY, emptyList(), emptyList()),
            5, 6, null, null, CompareOutcome.COUNT_DIFFERS,
        )
        assertEquals("table,where,key,differing columns\r\n", QuickCompareCsv.csv(listOf(counts), none))
    }
}
