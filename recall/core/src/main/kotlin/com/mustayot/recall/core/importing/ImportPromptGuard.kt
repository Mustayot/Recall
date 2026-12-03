package com.mustayot.recall.core.importing

import com.mustayot.recall.core.recall.PromptPolicy
import com.mustayot.recall.core.recall.PromptSafetyVerdict
import com.mustayot.recall.core.text.TextNormalization

/** 提示问题落在哪个字段上。 */
enum class PromptIssueField {
    /** 英译中提示（`promptEnToZh`）。 */
    EN_TO_ZH_PROMPT,

    /** 中译英提示（`promptZhToEn`）。 */
    ZH_TO_EN_PROMPT,

    /** 多义词但两个方向都没有消歧语境。 */
    AMBIGUOUS_WITHOUT_CONTEXT,
}

/** 导入侧对提示问题的处置方式（R06 要求「明确动作」，不允许默默放过）。 */
enum class PromptIssueAction {
    /** 默认：整份导入被拒绝，reason 写进预览报告。 */
    REJECT,

    /** 允许导入，但该词义进「待修正清单」，卡片**暂停**、不进正式队列。 */
    MARK_NEEDS_FIX,
}

/** 一条提示问题（导入侧判定结果，可直接序列化进导入报告）。 */
data class PromptIssue(
    val entryIndex: Int,
    val word: String,
    val field: PromptIssueField,
    val verdict: PromptSafetyVerdict,
    val reason: String,
    val action: PromptIssueAction,
) {
    /** 对应的导入错误码，便于在预览/报告里统一呈现。 */
    val errorCode: ImportErrorCode
        get() = when (verdict) {
            PromptSafetyVerdict.LEAKS_ZH_ANSWER,
            PromptSafetyVerdict.LEAKS_EN_ANSWER,
            -> ImportErrorCode.PROMPT_LEAKS_ANSWER

            else -> ImportErrorCode.PROMPT_MISSING_CONTEXT
        }

    fun toError(): ImportError = ImportError(
        code = errorCode,
        message = "$word（第 ${entryIndex + 1} 条）：$reason",
        path = "entries[$entryIndex]",
    )
}

/**
 * 导入侧的提示安全判定（R06 的导入半边，R1_CONTRACT §0 允许导入单元实现）。
 *
 * 规则与队列准入共用 [PromptPolicy]，不另起阈值：
 *  1. 英译中提示里出现中文目标答案 → `LEAKS_ZH_ANSWER`；
 *  2. 中译英提示里出现目标英文答案 → `LEAKS_EN_ANSWER`；
 *  3. 多义词（同一词形在导入文件或词库里有多条词义）却没有有效语境 → `MISSING_CONTEXT_FOR_AMBIGUOUS`；
 *  4. 提示是「根据语境选择」这类占位文本 → `CONTEXT_TOO_GENERIC`。
 *
 * 处置由 [PromptIssueAction] 决定：默认 [PromptIssueAction.REJECT]（整份导入拒绝），
 * 也可以 [PromptIssueAction.MARK_NEEDS_FIX]（导入但进待修正清单，卡片暂停）。
 */
object ImportPromptGuard {

    fun inspect(
        document: ImportDocument,
        existingSenses: List<ExistingSense> = emptyList(),
        action: PromptIssueAction = PromptIssueAction.REJECT,
    ): List<PromptIssue> {
        val documentCounts = document.entries.groupingBy { TextNormalization.normalizedKey(it.word) }.eachCount()
        val existingCounts = existingSenses.groupingBy { it.normalizedWord }.eachCount()
        val issues = mutableListOf<PromptIssue>()

        document.entries.forEachIndexed { index, entry ->
            val key = TextNormalization.normalizedKey(entry.word)
            val inDocument = documentCounts[key] ?: 1
            val inLibrary = existingCounts[key] ?: 0
            val senseCount = maxOf(inDocument, inLibrary + 1)

            val enToZh = PromptPolicy.checkEnToZh(entry.meaningZh, entry.promptEnToZh, senseCount)
            val zhToEn = PromptPolicy.checkZhToEn(entry.word, entry.promptZhToEn, senseCount)

            val leaks = buildList {
                if (enToZh.verdict == PromptSafetyVerdict.LEAKS_ZH_ANSWER) {
                    add(
                        PromptIssue(
                            index, entry.word, PromptIssueField.EN_TO_ZH_PROMPT,
                            enToZh.verdict, enToZh.reason ?: "英译中提示泄露答案", action,
                        ),
                    )
                }
                if (zhToEn.verdict == PromptSafetyVerdict.LEAKS_EN_ANSWER) {
                    add(
                        PromptIssue(
                            index, entry.word, PromptIssueField.ZH_TO_EN_PROMPT,
                            zhToEn.verdict, zhToEn.reason ?: "中译英提示泄露答案", action,
                        ),
                    )
                }
            }
            if (leaks.isNotEmpty()) {
                issues += leaks
                return@forEachIndexed
            }

            val contextVerdict = when {
                enToZh.verdict == PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS ||
                    zhToEn.verdict == PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS ->
                    PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS

                enToZh.verdict == PromptSafetyVerdict.CONTEXT_TOO_GENERIC ||
                    zhToEn.verdict == PromptSafetyVerdict.CONTEXT_TOO_GENERIC ->
                    PromptSafetyVerdict.CONTEXT_TOO_GENERIC

                else -> null
            }
            if (contextVerdict != null) {
                val reason = (enToZh.reason ?: zhToEn.reason)
                    ?: if (contextVerdict == PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS) {
                        "该词形有多个词义但提示为空，无法消歧"
                    } else {
                        "提示内容过于笼统，无法消歧"
                    }
                issues += PromptIssue(
                    index, entry.word, PromptIssueField.AMBIGUOUS_WITHOUT_CONTEXT,
                    contextVerdict, reason, action,
                )
            }
        }
        return issues
    }
}
