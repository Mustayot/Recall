package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.pronunciation.PronunciationFacts

/**
 * 统一的发音事实来源（R1 整改 R04）。
 *
 * 队列、评分事务和 UI 都必须通过这个接口拿到 [PronunciationFacts]，再用
 * [com.mustayot.recall.core.pronunciation.PronunciationPolicy] 得出「能不能放音 / 能不能进听音队列」。
 * 任何地方都不许再用 `audioEnabled`、`audioAssetCount`、`media != null` 之类的近似值代替判定。
 *
 * 实现方（发音单元）负责：批量查询必须一次查完（禁止按卡 N+1）、文件存在性要落到磁盘实测、
 * `recordingFormatVerified` 只认实际校验结果、`ttsEngineVerified` 只认引擎/voice 回读通过的结论。
 */
interface PronunciationFactsProvider {

    /**
     * 批量取「卡片 → 发音事实」。返回的 Map 只包含找到卡片的条目；找不到的卡片视为不可用，
     * 调用方必须自己去 check 缺失（不许默认当作可用）。
     */
    suspend fun factsForCards(cardIds: List<String>): Map<String, PronunciationFacts>

    /** 单个读音的事实（编辑器、手动播放用）。 */
    suspend fun factsForPronunciation(pronunciationId: String): PronunciationFacts?
}
