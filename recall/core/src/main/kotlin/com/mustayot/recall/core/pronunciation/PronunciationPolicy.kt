package com.mustayot.recall.core.pronunciation

/**
 * 统一的发音可用性判断（R1 整改 R04 / R1-A）。
 *
 * 整改前的问题：队列、评分事务、UI 各自用 `audioEnabled` / 音频条数之类的近似字段判断「能不能放音」，
 * 于是「有音频文件但格式坏」「有文件但口音不对」「异音同形词音频念的是另一个读音」都会被当成可播放，
 * 听音卡也会被塞进正式队列。R04 要求三处共用同一判断，R1-A 又取消了「普通词必须人工审听」的门槛，
 * 所以判定规则集中在这里，其它模块只能调用 [PronunciationPolicy.evaluate]，不得自行拼条件。
 *
 * 规则（与 R1-A 第 4 节一致）：
 *  1. 真人录音可用 = 文件存在 且 格式/可解码性已实测 且 来源与授权已核验 且 口音明确为美式 且 该音频确实
 *     念的是目标读音。**不要求**人工审听——人工审听只作为独立事实 [PronunciationFacts.recordingHumanAudited]
 *     记录，绝不因为「自动校验通过」就冒充已审听。
 *  2. 听音卡（audio_to_meaning）准入：普通词 = 录音可用，或 TTS 引擎/voice 已实测通过；有歧义的读音
 *     （异音同形词读不准、同音词组）= 必须录音可用且读音已确认。
 *  3. 异音同形词禁止用合成语音替代（R1 验收契约 R04、R08 保留该条）。
 *  4. 口音不是美式时一律不可用，不静默降级到英式或未知口音。
 */
enum class AudioSourceKind {
    /** 真人录音（本地缓存或导入的媒体文件）。 */
    RECORDING,

    /** 语音合成（TTS）。 */
    TTS,

    /** 明确不可用。 */
    NONE,
}

/**
 * 判定发音可用性所需的全部事实。任何一个字段都必须来自实际测量/核验，禁止用条目数、开关之类的近似值填充。
 */
data class PronunciationFacts(
    /** 该读音有歧义（异音同形词读不准、同音词组、整短语无权威转写）。 */
    val isAmbiguousReading: Boolean,
    /** 本地媒体文件确实存在（MediaStore 查得到且文件在磁盘上）。 */
    val recordingPresent: Boolean,
    /** 容器/编码/可解码性已实测通过（不是「扩展名看着像音频」）。 */
    val recordingFormatVerified: Boolean,
    /** 来源页、作者、许可证已核验。 */
    val recordingSourceVerified: Boolean,
    /** 真人听过并确认（只记录事实，不能由自动校验推断）。 */
    val recordingHumanAudited: Boolean = false,
    /** 口音明确为美式英语。 */
    val recordingAccentAmerican: Boolean,
    /** 该音频念的确实是目标读音（异音同形词必须逐读音确认）。 */
    val recordingReadingConfirmed: Boolean,
    /** TTS 引擎已初始化成功且 voice 回读校验通过（不是「系统里大概有 TTS」）。 */
    val ttsEngineVerified: Boolean,
    /** 实际选中的 voice 名，供 UI 明示。 */
    val ttsVoiceName: String? = null,
    /** 属于同音词组：听音卡不可用（无法靠读音区分）。 */
    val homophoneGrouped: Boolean = false,
) {
    /** 录音是否达到「可直接用于正式听音」的门槛。 */
    val recordingUsable: Boolean
        get() = recordingPresent &&
            recordingFormatVerified &&
            recordingSourceVerified &&
            recordingAccentAmerican &&
            recordingReadingConfirmed
}

/**
 * 发音可用性结论。`playable` 决定卡片上的发音按钮，`listeningCardAllowed` 决定该卡能否进入正式听音队列。
 */
data class AudioAvailability(
    val playable: Boolean,
    val listeningCardAllowed: Boolean,
    val kind: AudioSourceKind,
    /** 面向用户的中文原因；可用时为 null。 */
    val reason: String?,
)

object PronunciationPolicy {

    fun evaluate(facts: PronunciationFacts): AudioAvailability {
        if (facts.recordingUsable) {
            // 同音词组：能放音，但听音卡区分不了词，必须禁用听音方向。
            if (facts.homophoneGrouped) {
                return AudioAvailability(
                    playable = true,
                    listeningCardAllowed = false,
                    kind = AudioSourceKind.RECORDING,
                    reason = "同音词无法靠读音区分，听音卡不启用",
                )
            }
            return AudioAvailability(
                playable = true,
                listeningCardAllowed = true,
                kind = AudioSourceKind.RECORDING,
                reason = null,
            )
        }

        // 录音存在但不可用：给出具体原因，绝不静默改用别的来源蒙混。
        val recordingBlocker = when {
            facts.recordingPresent && !facts.recordingAccentAmerican ->
                "音频不是明确的美式发音，已拒绝使用"
            facts.recordingPresent && !facts.recordingFormatVerified ->
                "音频未通过格式与可解码性校验"
            facts.recordingPresent && !facts.recordingSourceVerified ->
                "音频来源或许可未核验"
            facts.recordingPresent && !facts.recordingReadingConfirmed ->
                "无法确认该音频念的是目标读音"
            else -> null
        }

        // 有歧义的读音不许用合成语音顶替。
        if (facts.isAmbiguousReading) {
            val reason = if (recordingBlocker != null) {
                "$recordingBlocker；合成语音不能替代已确认读音的录音"
            } else {
                "该读音有歧义，缺少已确认读音的美式录音，合成语音不能替代"
            }
            return AudioAvailability(
                playable = false,
                listeningCardAllowed = false,
                kind = AudioSourceKind.NONE,
                reason = reason,
            )
        }

        if (facts.ttsEngineVerified) {
            return AudioAvailability(
                playable = true,
                listeningCardAllowed = true,
                kind = AudioSourceKind.TTS,
                reason = recordingBlocker,
            )
        }

        return AudioAvailability(
            playable = false,
            listeningCardAllowed = false,
            kind = AudioSourceKind.NONE,
            reason = recordingBlocker ?: "没有可用录音，也没有验证通过的英语语音引擎",
        )
    }

    /**
     * 仅判断「能不能进入正式听音队列」。UI 用它决定是否展示听音方向，队列用它做最终准入。
     */
    fun listeningCardAllowed(facts: PronunciationFacts): Boolean = evaluate(facts).listeningCardAllowed
}
