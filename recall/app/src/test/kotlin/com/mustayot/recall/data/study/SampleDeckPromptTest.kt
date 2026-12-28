package com.mustayot.recall.data.study

import com.mustayot.recall.core.importing.ImportDocument
import com.mustayot.recall.core.importing.ImportProtocol
import com.mustayot.recall.core.importing.ImportValidator
import com.mustayot.recall.core.recall.PromptPolicy
import com.mustayot.recall.core.recall.PromptSafetyVerdict
import com.mustayot.recall.core.text.TextNormalization
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * R06-1：示例词库自检。
 *
 * 整改前 `docs/samples/sample_deck.json` 的英译中提示直接写着中文答案（「动词：放弃、抛弃」），
 * 多义词（read / bank）完全没有消歧语境。这里逐条把示例词库过一遍 [PromptPolicy]，
 * 要求**全部 OK**；同时校验示例包 `.flashdeck` 内嵌的 deck.json 与 json 完全一致（两份示例不许漂移）。
 *
 * 这是纯 JVM 测试，不需要 Robolectric：只读仓库里的示例文件 + core 的纯函数策略。
 */
class SampleDeckPromptTest {

    @Test
    fun `示例词库每条提示都通过PromptPolicy自检`() {
        val raw = sampleDeckFile().readText(Charsets.UTF_8)
        val document = ImportProtocol.json.decodeFromString(ImportDocument.serializer(), raw)

        val errors = ImportValidator.validate(document)
        assertTrue("示例词库必须是合法导入文档，实际错误：$errors", errors.isEmpty())

        // 与队列侧同一口径：该词形下（本条所在文件里）有几个未删除词义。
        val senseCounts = document.entries.groupingBy { TextNormalization.normalizedKey(it.word) }.eachCount()
        assertTrue("示例词库应当覆盖多义词", senseCounts.values.any { it > 1 })

        document.entries.forEachIndexed { index, entry ->
            val senseCount = senseCounts.getValue(TextNormalization.normalizedKey(entry.word))
            val enToZh = PromptPolicy.checkEnToZh(entry.meaningZh, entry.promptEnToZh, senseCount)
            assertEquals(
                "第 ${index + 1} 条「${entry.word}」英译中提示不合格：${enToZh.reason}",
                PromptSafetyVerdict.OK,
                enToZh.verdict,
            )
            val zhToEn = PromptPolicy.checkZhToEn(entry.word, entry.promptZhToEn, senseCount)
            assertEquals(
                "第 ${index + 1} 条「${entry.word}」中译英提示不合格：${zhToEn.reason}",
                PromptSafetyVerdict.OK,
                zhToEn.verdict,
            )
        }
    }

    @Test
    fun `flashdeck内嵌的deck文档必须与json完全一致`() {
        val jsonFile = sampleDeckFile()
        val raw = jsonFile.readText(Charsets.UTF_8)
        val packageFile = File(jsonFile.parentFile, "sample.flashdeck")
        assertTrue("示例包必须存在：$packageFile", packageFile.isFile)

        val embedded = ZipFile(packageFile).use { zip ->
            val entry = zip.getEntry("deck.json")
            assertTrue("示例包里缺少 deck.json", entry != null)
            zip.getInputStream(entry!!).use { it.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals("两份示例不许漂移：sample.flashdeck 内嵌文档 != sample_deck.json", raw, embedded)
    }

    /** 从测试工作目录往上找仓库根（`:app` 单测的 user.dir 可能是模块目录，也可能是仓库根）。 */
    private fun sampleDeckFile(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val direct = File(dir, "docs/samples/sample_deck.json")
            if (direct.isFile) return direct
            val nested = File(dir, "recall/docs/samples/sample_deck.json")
            if (nested.isFile) return nested
            dir = dir.parentFile
        }
        throw AssertionError("找不到 docs/samples/sample_deck.json（user.dir=${System.getProperty("user.dir")}）")
    }
}
