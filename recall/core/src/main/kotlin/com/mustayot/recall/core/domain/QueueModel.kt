package com.mustayot.recall.core.domain

import com.mustayot.recall.core.fsrs.FsrsState
import com.mustayot.recall.core.fsrs.Rating

/**
 * Snapshot of one card as the queue planner sees it.
 *
 * [introducedSense] is true when the parent sense already consumed its daily-new slot on an earlier
 * learning day (or is currently in a learning state); [senseEverRated] is true when the sense has at
 * least one formal rating.
 */
data class QueueCard(
    val cardId: String,
    val senseId: String,
    val lexemeId: String,
    val direction: CardDirection,
    val state: FsrsState,
    val step: Int?,
    val dueUtcMillis: Long,
    val stability: Double?,
    val difficulty: Double?,
    val lastReviewUtcMillis: Long?,
    val senseEverRated: Boolean,
    val senseIntroducedToday: Boolean,
    val senseIntroducedAnyDay: Boolean,
    val hasPlayableAudio: Boolean,
    val paused: Boolean,
    val senseDeleted: Boolean = false,
    val deckId: String = "",
) {
    val isLearningState: Boolean get() = state == FsrsState.LEARNING || state == FsrsState.RELEARNING
    val isNewCard: Boolean get() = state == FsrsState.LEARNING && lastReviewUtcMillis == null && step == 0
    val isReviewState: Boolean get() = state == FsrsState.REVIEW
}

/** Which bucket a queued card came from. Ordering is frozen by the contract (§13.3). */
enum class QueueBucket(val order: Int) {
    SHORT_TERM_DUE(1),
    INTERVAL_DUE(2),
    INTRODUCED_SENSE_NEW_DIRECTION(3),
    NEW_SENSE(4),
    ;

    companion object {
        fun ordered(): List<QueueBucket> = entries.sortedBy { it.order }
    }
}

/** Why a card is not in the queue. */
enum class ExclusionReason(val code: String) {
    SIBLING_ISOLATION("sibling_isolation"),
    NEW_QUOTA_EXHAUSTED("new_quota_exhausted"),
    NOT_DUE("not_due"),
    PAUSED("paused"),
    SENSE_DELETED("sense_deleted"),
    AUDIO_UNAVAILABLE("audio_unavailable"),

    /**
     * R1 整改 R06：提问提示泄露答案、多义词缺消歧语境或提示过于笼统，卡片被拦在正式队列外，
     * 需要人工修正提示后才放行（待修正清单见 `StudyRepository.pendingPromptFixes()`）。
     */
    PROMPT_UNSAFE("prompt_unsafe"),
    ;

    companion object {
        fun fromCode(code: String): ExclusionReason = entries.first { it.code == code }
    }
}

data class QueuedItem(
    val card: QueueCard,
    val bucket: QueueBucket,
    val ordinal: Int,
    /** Set when the card is scheduled in a learning state but isolated by a sibling rating. */
    val siblingException: Boolean = false,
)

data class ExcludedCard(
    val cardId: String,
    val senseId: String,
    val reason: ExclusionReason,
)

/** Result of planning the formal study queue for one session. */
data class QueuePlan(
    val items: List<QueuedItem>,
    val excluded: List<ExcludedCard>,
    val newSenseQuotaRemaining: Int,
    val nextAvailableUtcMillis: Long?,
    /** Cards that are visible in the plan only through the sibling exception rule. */
    val siblingExceptions: List<String>,
)

/** Selection of decks for a study session; empty means "all decks". */
data class DeckSelection(val deckIds: Set<String>) {
    val all: Boolean get() = deckIds.isEmpty()
}

/** Session mode. Practice modes never touch formal memory state. */
enum class StudyMode(val code: String) {
    FORMAL("formal"),
    FREE_PRACTICE("free_practice"),
    WEAK_PRACTICE("weak_practice"),
    ;

    companion object {
        fun fromCode(code: String): StudyMode = entries.first { it.code == code }
    }
}

/** A committed formal rating as reported back to the session layer. */
data class RatingOutcome(
    val presentationId: String,
    val cardId: String,
    val senseId: String,
    val rating: Rating,
    val nextDueUtcMillis: Long,
    val intervalMillis: Long,
    val consumedNewQuota: Boolean,
    val isolatedLexemeIds: List<String>,
    val revision: Long,
)
