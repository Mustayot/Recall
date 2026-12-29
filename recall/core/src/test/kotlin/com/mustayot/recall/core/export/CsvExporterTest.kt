package com.mustayot.recall.core.export

import com.mustayot.recall.core.fsrs.Rating
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖契约：§1（CSV 历史导出）、§14 P2-03（CSV 正确转义并防表格公式注入）。
 *
 * 验证方式：直接断言 [CsvExporter.escape] / [CsvExporter.historyCsv] 的字节级输出（RFC 4180 引号规则、
 * CRLF 行尾、表头完整性、危险前缀加 `'`）。表格公式注入用 Excel/LibreOffice 会求值的四种前缀
 * （`=` `+` `-` `@`）加 TAB/CR 逐一验证。
 *
 * 已知局限：不驱动任何电子表格软件，只验证文本层面的防护；"不被求值"依赖 Excel/Sheets 对前导 `'`
 * 的既定行为，本测试无法证明真实客户端行为。
 */
class CsvExporterTest {

    // ------------------------------------------------------------------ RFC 4180 转义

    @Test
    fun `普通字段不加引号`() {
        assertEquals("apple", CsvExporter.escape("apple"))
        assertEquals("", CsvExporter.escape(""))
    }

    @Test
    fun `逗号字段被引号包裹`() {
        assertEquals("\"a,b\"", CsvExporter.escape("a,b"))
    }

    @Test
    fun `引号字段被包裹且内部引号翻倍`() {
        assertEquals("\"he said \"\"hi\"\"\"", CsvExporter.escape("he said \"hi\""))
    }

    @Test
    fun `换行字段被引号包裹`() {
        assertEquals("\"line1\nline2\"", CsvExporter.escape("line1\nline2"))
        assertEquals("\"line1\r\nline2\"", CsvExporter.escape("line1\r\nline2"))
    }

    // ------------------------------------------------------------------ 公式注入

    @Test
    fun `以等号开头加单引号前缀`() {
        assertEquals("'=cmd|' /C calc'!A0", CsvExporter.escape("=cmd|' /C calc'!A0"))
    }

    @Test
    fun `以加号减号at号tab开头都加单引号前缀`() {
        assertEquals("'+1", CsvExporter.escape("+1"))
        assertEquals("'-1", CsvExporter.escape("-1"))
        assertEquals("'@x", CsvExporter.escape("@x"))
        assertEquals("'\tvalue", CsvExporter.escape("\tvalue"))
        // CR 既触发公式中和前缀，也触发 RFC 4180 引号包裹，两者必须同时生效。
        assertEquals("\"'\rvalue\"", CsvExporter.escape("\rvalue"))
    }

    @Test
    fun `危险前缀加引号同时发生时两者都生效`() {
        assertEquals("\"'=SUM(A1,A2)\"", CsvExporter.escape("=SUM(A1,A2)"))
    }

    @Test
    fun `中间位置的危险字符不加前缀`() {
        assertEquals("a=b", CsvExporter.escape("a=b"))
    }

    // ------------------------------------------------------------------ 整表输出

    private fun row(
        word: String = "apple",
        meaningZh: String = "苹果",
        undone: Boolean = false,
    ): ReviewHistoryRow = ReviewHistoryRow(
        reviewedAtUtcMillis = 1_700_000_000_000L,
        learningDay = "2026-11-24",
        word = word,
        pos = "noun",
        meaningZh = meaningZh,
        direction = "en_to_zh",
        rating = Rating.GOOD,
        stateBefore = "1",
        stateAfter = "1",
        stabilityBefore = null,
        stabilityAfter = 1.5,
        dueAfterUtcMillis = 1_700_000_600_000L,
        undone = undone,
        sessionId = "session-1",
    )

    @Test
    fun historyEscapesEveryUntrustedColumnIncludingCustomTimesAndNegativeNumbers() {
        val event = row().copy(
            reviewedAtUtcMillis = -7, learningDay = "+day", pos = "@pos", direction = "x,y",
            stateBefore = "-before", stateAfter = "=after", stabilityBefore = -1.5,
            dueAfterUtcMillis = -1, sessionId = "\tformula",
        )
        val output = CsvExporter.historyCsv(listOf(event)) { "=a,b" }.substringAfter("\r\n")
        assertEquals(
            "'-7,\"'=a,b\",'+day,apple,'@pos,苹果,\"x,y\",GOOD,'-before,'=after,'-1.5,1.5,'-1,0,'\tformula\r\n",
            output,
        )
    }

    @Test
    fun `表头字段完整且顺序固定`() {
        val csv = CsvExporter.historyCsv(emptyList())
        val header = csv.substringBefore("\r\n")
        assertEquals(
            "reviewed_at_utc_ms,reviewed_at_local,learning_day,word,pos,meaning_zh,direction,rating," +
                "state_before,state_after,stability_before,stability_after,due_after_utc_ms,undone,session_id",
            header,
        )
    }

    @Test
    fun `行尾使用CRLF且每条记录一行`() {
        val csv = CsvExporter.historyCsv(listOf(row(), row(word = "banana")))
        assertTrue("表头必须以 CRLF 结束", csv.startsWith("reviewed_at_utc_ms,"))
        val lines = csv.split("\r\n").filter { it.isNotEmpty() }
        assertEquals("表头 + 2 行数据", 3, lines.size)
        assertTrue("不得出现裸 LF 行尾", csv.replace("\r\n", "").contains("\n").not())
        assertTrue("整个文件以 CRLF 结尾", csv.endsWith("\r\n"))
    }

    @Test
    fun `字段内容中的逗号引号换行在整表中仍被正确转义`() {
        val csv = CsvExporter.historyCsv(
            listOf(row(word = "a,b", meaningZh = "他说\"你好\"\n再见")),
        )
        val dataLine = csv.split("\r\n")[1]
        assertTrue("含逗号的词形应被引号包裹: $dataLine", dataLine.contains("\"a,b\""))
        assertTrue("含引号与换行的释义应被引号包裹并翻倍: $dataLine", dataLine.contains("\"他说\"\"你好\"\"\n再见\""))
    }

    @Test
    fun `词形以等号开头时整表输出被中和`() {
        val csv = CsvExporter.historyCsv(listOf(row(word = "=1+1")))
        val dataLine = csv.split("\r\n")[1]
        assertTrue("公式前缀必须被中和: $dataLine", dataLine.contains("'=1+1"))
        assertTrue("不得出现未中和的 ,=1+1 字段", dataLine.contains(",=1+1").not())
    }

    @Test
    fun `撤销标记与空值列`() {
        val csv = CsvExporter.historyCsv(listOf(row(undone = true)))
        val fields = csv.split("\r\n")[1].split(",")
        assertEquals("stability_before 为空值列", "", fields[10])
        assertEquals("1.5", fields[11])
        assertEquals("撤销记录标记为 1", "1", fields[13])
        assertEquals("session-1", fields[14])
    }
}
