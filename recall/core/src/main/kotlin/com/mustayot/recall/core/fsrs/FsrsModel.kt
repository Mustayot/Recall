package com.mustayot.recall.core.fsrs

/** Card state. Mirrors Py-FSRS `State` (Learning=1, Review=2, Relearning=3). */
enum class FsrsState(val code: Int) {
    LEARNING(1),
    REVIEW(2),
    RELEARNING(3),
    ;

    companion object {
        fun fromCode(code: Int): FsrsState = entries.first { it.code == code }
    }
}

/** Four-point grade. Mirrors Py-FSRS `Rating` (Again=1 .. Easy=4). */
enum class Rating(val value: Int) {
    AGAIN(1),
    HARD(2),
    GOOD(3),
    EASY(4),
    ;

    companion object {
        fun fromValue(value: Int): Rating = entries.first { it.value == value }
    }
}

/** Immutable FSRS card projection. Times are UTC epoch milliseconds. */
data class FsrsCard(
    val state: FsrsState = FsrsState.LEARNING,
    val step: Int? = 0,
    val stability: Double? = null,
    val difficulty: Double? = null,
    val dueUtcMillis: Long = 0L,
    val lastReviewUtcMillis: Long? = null,
) {
    init {
        if (state == FsrsState.LEARNING && step == null) {
            throw IllegalArgumentException("Learning cards must carry a step")
        }
        if (state == FsrsState.REVIEW && step != null) {
            throw IllegalArgumentException("Review cards must not carry a step")
        }
    }

    companion object {
        /** Fresh card, matching `Card()` in Py-FSRS: Learning, step 0, no memory state. */
        fun newCard(nowUtcMillis: Long): FsrsCard = FsrsCard(
            state = FsrsState.LEARNING,
            step = 0,
            stability = null,
            difficulty = null,
            dueUtcMillis = nowUtcMillis,
            lastReviewUtcMillis = null,
        )
    }
}

/** Result of one review: the next card projection plus the interval it schedules. */
data class FsrsReviewResult(
    val card: FsrsCard,
    val intervalMillis: Long,
    val elapsedDays: Int?,
)
