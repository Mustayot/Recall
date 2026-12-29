package com.mustayot.recall.core.recall

/**
 * 提问提示的安全与消歧判定（R1 整改 R06）。
 *
 * 整改前的问题：
 *  1. 示例词库把答案直接写进提示（英译中提示里带中文答案、中译英提示里带英文答案），学生不用回忆；
 *  2. 多义词卡片没有消歧语境也照样进队列，翻面后看到的是一个「猜不到是哪个词义」的卡片。
 *
 * 这里只做纯函数判定，导入校验（拒绝/标记待修正）与队列准入（阻止出卡）共用同一套规则，
 * 避免两边各写一套阈值。
 */
enum class PromptSafetyVerdict {
    /** 提示可以进入正式队列。 */
    OK,

    /** 有歧义但完全没给提示：不许进入正式队列，必须补上消歧语境。 */
    MISSING_CONTEXT_FOR_AMBIGUOUS,

    /** 英译中提示里出现了中文目标答案：泄露答案。 */
    LEAKS_ZH_ANSWER,

    /** 中译英提示里出现了目标英文答案：泄露答案。 */
    LEAKS_EN_ANSWER,

    /** 提示非空但内容过于笼统（例如只重复「根据语境选择」之类），判为无效语境。 */
    CONTEXT_TOO_GENERIC,
}

data class PromptSafetyResult(
    val verdict: PromptSafetyVerdict,
    /** 面向用户的中文说明；OK 时为 null。 */
    val reason: String?,
) {
    val blocksCard: Boolean get() = verdict != PromptSafetyVerdict.OK
}

object PromptPolicy {
    private val allowed = PromptSafetyResult(PromptSafetyVerdict.OK, null)

    /** 视为「没给语境」的占位提示。比较时去空白、小写。 */
    private val GENERIC_PROMPTS = setOf(
        "根据语境选择",
        "请看语境",
        "同上",
        "提示",
        "无",
        "-",
        "n/a",
        "context",
        "hint",
        "hints",
        "see above",
    )

    /**
     * 英译中提示：**不能包含中文目标答案**。
     *
     * @param targetMeaningZh 该词义的中文释义（答案本身）
     * @param prompt 提示文本（可为 null）
     * @param lexemeSenseCount 该词形下未删除的词义数量；>1 表示多义，必须给语境
     */
    fun checkEnToZh(targetMeaningZh: String, prompt: String?, lexemeSenseCount: Int): PromptSafetyResult {
        val normalizedPrompt = prompt?.trim().orEmpty()
        if (normalizedPrompt.isEmpty()) {
            return if (lexemeSenseCount > 1) {
                PromptSafetyResult(
                    PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS,
                    "该词形有多个词义，但英译中提示为空，无法消歧",
                )
            } else {
                allowed
            }
        }
        if (isGeneric(normalizedPrompt)) {
            return PromptSafetyResult(PromptSafetyVerdict.CONTEXT_TOO_GENERIC, "提示内容过于笼统，无法消歧")
        }
        val leak = zhAnswerFragmentLeaked(normalizedPrompt, targetMeaningZh)
        if (leak != null) {
            return PromptSafetyResult(
                PromptSafetyVerdict.LEAKS_ZH_ANSWER,
                "英译中提示里出现了中文目标答案「$leak」",
            )
        }
        return allowed
    }

    /**
     * 中译英提示：**不能包含目标英文答案**（大小写不敏感、词边界匹配）。
     */
    fun checkZhToEn(word: String, prompt: String?, lexemeSenseCount: Int): PromptSafetyResult {
        val normalizedPrompt = prompt?.trim().orEmpty()
        if (normalizedPrompt.isEmpty()) {
            return if (lexemeSenseCount > 1) {
                PromptSafetyResult(
                    PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS,
                    "该词形有多个词义，但中译英提示为空，无法消歧",
                )
            } else {
                allowed
            }
        }
        if (isGeneric(normalizedPrompt)) {
            return PromptSafetyResult(PromptSafetyVerdict.CONTEXT_TOO_GENERIC, "提示内容过于笼统，无法消歧")
        }
        if (containsEnglishWord(normalizedPrompt, word)) {
            return PromptSafetyResult(
                PromptSafetyVerdict.LEAKS_EN_ANSWER,
                "中译英提示里出现了目标英文答案「$word」",
            )
        }
        return allowed
    }

    private fun isGeneric(prompt: String): Boolean = GENERIC_PROMPTS.contains(prompt.lowercase())

    /**
     * 中文答案泄露判定：把释义按常见分隔符拆成片段，任一片段（长度 ≥2）原样出现在提示里即算泄露。
     * 括号里的补充说明也参与判定，避免「（尤指…）」这种把答案拆开写的方式绕过。
     */
    private fun zhAnswerFragmentLeaked(prompt: String, meaningZh: String): String? {
        // Most meanings are a single fragment. Check each in order without
        // allocating split, trimmed and filtered lists for every candidate.
        var start = 0
        for (i in meaningZh.indices) {
            when (meaningZh[i]) {
                '、', '；', ';', '，', ',', '/', '|', '（', '）', '(', ')' -> {
                    val fragment = meaningZh.substring(start, i).trim()
                    if (fragment.length >= 2 && prompt.contains(fragment)) return fragment
                    start = i + 1
                }
            }
        }
        if (start != 0) {
            val last = meaningZh.substring(start).trim()
            if (last.length >= 2 && prompt.contains(last)) return last
        }
        val whole = meaningZh.trim()
        if (whole.length >= 2 && prompt.contains(whole)) return whole
        return null
    }

    /** 英文单词命中判定：要求前后不是英文字母（避免 `read` 命中 `reader` 之外又被 `already` 误伤）。 */
    private fun containsEnglishWord(prompt: String, word: String): Boolean {
        val target = word.trim()
        if (target.isEmpty()) return false
        val lowerPrompt = prompt.lowercase()
        val lowerTarget = target.lowercase()
        var from = 0
        while (true) {
            val idx = lowerPrompt.indexOf(lowerTarget, from)
            if (idx < 0) return false
            val before = lowerPrompt.getOrNull(idx - 1)
            val after = lowerPrompt.getOrNull(idx + lowerTarget.length)
            val beforeOk = before == null || !before.isLetter()
            val afterOk = after == null || !after.isLetter()
            if (beforeOk && afterOk) return true
            from = idx + 1
        }
    }
}
