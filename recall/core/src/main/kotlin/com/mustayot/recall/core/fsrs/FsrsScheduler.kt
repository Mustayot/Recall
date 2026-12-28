package com.mustayot.recall.core.fsrs

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.random.Random

/**
 * Minimal, auditable port of Py-FSRS 6.3.3 (MIT licence, Copyright (c) 2022 Open Spaced Repetition),
 * `fsrs/scheduler.py::Scheduler`. Only the parts Recall needs are translated; every branch, clamp and
 * rounding rule is preserved so the independent oracle fixtures (evidence/p0/fsrs/fixtures.jsonl)
 * reproduce exactly.
 *
 * Reference semantics that must not be "improved":
 *  - `_DECAY = -parameters[20]`, `_FACTOR = 0.9 ** (1 / _DECAY) - 1`.
 *  - Day differences use Python `timedelta.days`, i.e. floor division of the elapsed milliseconds.
 *  - Intervals use Python `round()`, i.e. half-to-even (banker's rounding), not half-up.
 *  - Learning/relearning steps are fixed {@link java.time.Duration}s; DateTime math is done in millis.
 */
class FsrsScheduler(
    val parameters: DoubleArray = FsrsParameters.DEFAULT,
    val desiredRetention: Double = 0.90,
    val learningStepsMinutes: List<Int> = listOf(1, 10),
    val relearningStepsMinutes: List<Int> = listOf(10),
    val maximumIntervalDays: Int = 36500,
    val enableFuzzing: Boolean = false,
    private val random: Random = Random(0),
) {
    private val decay: Double
    private val factor: Double

    init {
        validateParameters(parameters)
        require(desiredRetention > 0.0 && desiredRetention <= 1.0) {
            "desiredRetention must be in (0,1], was $desiredRetention"
        }
        require(maximumIntervalDays >= 1) { "maximumIntervalDays must be >= 1" }
        require(learningStepsMinutes.all { it > 0 }) { "learning steps must be positive minutes" }
        require(relearningStepsMinutes.all { it > 0 }) { "relearning steps must be positive minutes" }
        decay = -parameters[PARAMETER_DECAY]
        factor = 0.9.pow(1.0 / decay) - 1.0
    }

    /** Identifies this scheduling configuration inside persisted memory state. */
    val configurationVersion: String =
        "fsrs-6|py-fsrs-6.3.3|params=default|retention=$desiredRetention|" +
            "learning=${learningStepsMinutes.joinToString("-")}m|" +
            "relearning=${relearningStepsMinutes.joinToString("-")}m|" +
            "max=$maximumIntervalDays|fuzz=" + if (enableFuzzing) "on" else "off"

    /** Probability of recall of [card] at [atUtcMillis]. 0 when the card has no memory state yet. */
    fun retrievability(card: FsrsCard, atUtcMillis: Long): Double {
        val lastReview = card.lastReviewUtcMillis ?: return 0.0
        val stability = card.stability ?: return 0.0
        val elapsedDays = floorSecondsToDays(atUtcMillis - lastReview).coerceAtLeast(0)
        return (1 + factor * elapsedDays / stability).pow(decay)
    }

    /**
     * Applies [rating] to [card] at [reviewUtcMillis] (UTC epoch millis) and returns the next projection.
     * Throws [IllegalArgumentException] for a non-positive review time or a review time before the card's
     * last review (the app rejects those before ever reaching the scheduler).
     */
    fun review(card: FsrsCard, rating: Rating, reviewUtcMillis: Long): FsrsReviewResult {
        require(reviewUtcMillis > 0) { "reviewUtcMillis must be positive" }
        card.lastReviewUtcMillis?.let {
            require(reviewUtcMillis >= it) { "review time $reviewUtcMillis precedes last review $it" }
        }
        var state = card.state
        var step = card.step
        var stability = card.stability
        var difficulty = card.difficulty
        val lastReview = card.lastReviewUtcMillis
        val daysSinceLastReview = lastReview?.let { floorSecondsToDays(reviewUtcMillis - it) }

        var intervalMillis: Long

        when (state) {
            FsrsState.LEARNING -> {
                val currentStep = step ?: throw IllegalArgumentException("Learning card without step")
                if (stability == null || difficulty == null) {
                    stability = initialStability(rating)
                    difficulty = clampDifficulty(initialDifficulty(rating))
                } else if (daysSinceLastReview != null && daysSinceLastReview < 1) {
                    stability = shortTermStability(stability, rating)
                    difficulty = nextDifficulty(difficulty, rating)
                } else {
                    stability = nextStability(
                        difficulty = difficulty,
                        stability = stability,
                        retrievability = retrievability(
                            card.copy(stability = stability, lastReviewUtcMillis = lastReview),
                            reviewUtcMillis,
                        ),
                        rating = rating,
                    )
                    difficulty = nextDifficulty(difficulty, rating)
                }

                if (learningStepsMinutes.isEmpty() ||
                    (currentStep >= learningStepsMinutes.size && rating != Rating.AGAIN)
                ) {
                    state = FsrsState.REVIEW
                    step = null
                    intervalMillis = daysToMillis(nextInterval(stability))
                } else {
                    when (rating) {
                        Rating.AGAIN -> {
                            step = 0
                            intervalMillis = stepMillis(learningStepsMinutes, step)
                        }

                        Rating.HARD -> {
                            // step stays the same
                            intervalMillis = when {
                                currentStep == 0 && learningStepsMinutes.size == 1 ->
                                    stepMillis(learningStepsMinutes, 0) * 3 / 2

                                currentStep == 0 && learningStepsMinutes.size >= 2 ->
                                    stepMillis(learningStepsMinutes, 0) / 2 + stepMillis(learningStepsMinutes, 1) / 2

                                else -> stepMillis(learningStepsMinutes, currentStep)
                            }
                        }

                        Rating.GOOD -> {
                            if (currentStep + 1 == learningStepsMinutes.size) {
                                state = FsrsState.REVIEW
                                step = null
                                intervalMillis = daysToMillis(nextInterval(stability))
                            } else {
                                step = currentStep + 1
                                intervalMillis = stepMillis(learningStepsMinutes, step)
                            }
                        }

                        Rating.EASY -> {
                            state = FsrsState.REVIEW
                            step = null
                            intervalMillis = daysToMillis(nextInterval(stability))
                        }
                    }
                }
            }

            FsrsState.REVIEW -> {
                val currentStability = stability ?: throw IllegalArgumentException("Review card without stability")
                val currentDifficulty = difficulty ?: throw IllegalArgumentException("Review card without difficulty")
                if (daysSinceLastReview != null && daysSinceLastReview < 1) {
                    stability = shortTermStability(currentStability, rating)
                } else {
                    stability = nextStability(
                        difficulty = currentDifficulty,
                        stability = currentStability,
                        retrievability = retrievability(
                            card.copy(stability = currentStability, lastReviewUtcMillis = lastReview),
                            reviewUtcMillis,
                        ),
                        rating = rating,
                    )
                }
                difficulty = nextDifficulty(currentDifficulty, rating)

                intervalMillis = when (rating) {
                    Rating.AGAIN -> {
                        if (relearningStepsMinutes.isEmpty()) {
                            daysToMillis(nextInterval(stability))
                        } else {
                            state = FsrsState.RELEARNING
                            step = 0
                            stepMillis(relearningStepsMinutes, 0)
                        }
                    }

                    Rating.HARD, Rating.GOOD, Rating.EASY -> daysToMillis(nextInterval(stability))
                }
            }

            FsrsState.RELEARNING -> {
                val currentStability = stability ?: throw IllegalArgumentException("Relearning card without stability")
                val currentDifficulty = difficulty ?: throw IllegalArgumentException("Relearning card without difficulty")
                val currentStep = step ?: throw IllegalArgumentException("Relearning card without step")
                if (daysSinceLastReview != null && daysSinceLastReview < 1) {
                    stability = shortTermStability(currentStability, rating)
                    difficulty = nextDifficulty(currentDifficulty, rating)
                } else {
                    stability = nextStability(
                        difficulty = currentDifficulty,
                        stability = currentStability,
                        retrievability = retrievability(
                            card.copy(stability = currentStability, lastReviewUtcMillis = lastReview),
                            reviewUtcMillis,
                        ),
                        rating = rating,
                    )
                    difficulty = nextDifficulty(currentDifficulty, rating)
                }

                if (relearningStepsMinutes.isEmpty() ||
                    (currentStep >= relearningStepsMinutes.size && rating != Rating.AGAIN)
                ) {
                    state = FsrsState.REVIEW
                    step = null
                    intervalMillis = daysToMillis(nextInterval(stability))
                } else {
                    when (rating) {
                        Rating.AGAIN -> {
                            step = 0
                            intervalMillis = stepMillis(relearningStepsMinutes, 0)
                        }

                        Rating.HARD -> {
                            intervalMillis = when {
                                currentStep == 0 && relearningStepsMinutes.size == 1 ->
                                    stepMillis(relearningStepsMinutes, 0) * 3 / 2

                                currentStep == 0 && relearningStepsMinutes.size >= 2 ->
                                    stepMillis(relearningStepsMinutes, 0) / 2 +
                                        stepMillis(relearningStepsMinutes, 1) / 2

                                else -> stepMillis(relearningStepsMinutes, currentStep)
                            }
                        }

                        Rating.GOOD -> {
                            if (currentStep + 1 == relearningStepsMinutes.size) {
                                state = FsrsState.REVIEW
                                step = null
                                intervalMillis = daysToMillis(nextInterval(stability))
                            } else {
                                step = currentStep + 1
                                intervalMillis = stepMillis(relearningStepsMinutes, step)
                            }
                        }

                        Rating.EASY -> {
                            state = FsrsState.REVIEW
                            step = null
                            intervalMillis = daysToMillis(nextInterval(stability))
                        }
                    }
                }
            }
        }

        if (enableFuzzing && state == FsrsState.REVIEW) {
            intervalMillis = fuzzedInterval(intervalMillis)
        }

        return FsrsReviewResult(
            card = FsrsCard(
                state = state,
                step = step,
                stability = stability,
                difficulty = difficulty,
                dueUtcMillis = reviewUtcMillis + intervalMillis,
                lastReviewUtcMillis = reviewUtcMillis,
            ),
            intervalMillis = intervalMillis,
            elapsedDays = daysSinceLastReview,
        )
    }

    // ---------------------------------------------------------------- math

    private fun initialStability(rating: Rating): Double = clampStability(parameters[rating.value - 1])

    private fun initialDifficulty(rating: Rating): Double =
        parameters[4] - exp(parameters[5] * (rating.value - 1)) + 1

    private fun nextInterval(stability: Double): Long {
        val raw = (stability / factor) * (desiredRetention.pow(1.0 / decay) - 1)
        val rounded = pyRound(raw)
        return rounded.coerceAtLeast(1L).coerceAtMost(maximumIntervalDays.toLong())
    }

    private fun shortTermStability(stability: Double, rating: Rating): Double {
        var increase = exp(parameters[17] * (rating.value - 3 + parameters[18])) *
            stability.pow(-parameters[19])
        if (rating != Rating.AGAIN) {
            increase = increase.coerceAtLeast(1.0)
        }
        return clampStability(stability * increase)
    }

    private fun nextDifficulty(difficulty: Double, rating: Rating): Double {
        val arg1 = initialDifficulty(Rating.EASY)
        val delta = -(parameters[6] * (rating.value - 3))
        val damped = difficulty + linearDamping(delta, difficulty)
        val meanReversion = parameters[7] * arg1 + (1 - parameters[7]) * damped
        return clampDifficulty(meanReversion)
    }

    private fun linearDamping(deltaDifficulty: Double, difficulty: Double): Double =
        (10.0 - difficulty) * deltaDifficulty / 9.0

    private fun nextStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
        rating: Rating,
    ): Double {
        val next = if (rating == Rating.AGAIN) {
            nextForgetStability(difficulty, stability, retrievability)
        } else {
            nextRecallStability(difficulty, stability, retrievability, rating)
        }
        return clampStability(next)
    }

    private fun nextForgetStability(difficulty: Double, stability: Double, retrievability: Double): Double {
        val longTerm = parameters[11] *
            difficulty.pow(-parameters[12]) *
            ((stability + 1).pow(parameters[13]) - 1) *
            exp((1 - retrievability) * parameters[14])
        val shortTerm = stability / exp(parameters[17] * parameters[18])
        return minOf(longTerm, shortTerm)
    }

    private fun nextRecallStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
        rating: Rating,
    ): Double {
        val hardPenalty = if (rating == Rating.HARD) parameters[15] else 1.0
        val easyBonus = if (rating == Rating.EASY) parameters[16] else 1.0
        return stability * (
            1 +
                exp(parameters[8]) *
                (11 - difficulty) *
                stability.pow(-parameters[9]) *
                (exp((1 - retrievability) * parameters[10]) - 1) *
                hardPenalty *
                easyBonus
            )
    }

    private fun clampDifficulty(value: Double): Double =
        value.coerceIn(FsrsParameters.MIN_DIFFICULTY, FsrsParameters.MAX_DIFFICULTY)

    private fun clampStability(value: Double): Double = value.coerceAtLeast(FsrsParameters.STABILITY_MIN)

    /**
     * Python's `round()` on a float: round half to even. Returned as Long because every use site is a
     * whole-day interval. Non-finite input is rejected instead of silently propagating.
     */
    internal fun pyRound(value: Double): Long {
        require(!value.isNaN() && !value.isInfinite()) { "interval is not finite: $value" }
        val floorValue = floor(value)
        val diff = value - floorValue
        val base = floorValue.toLong()
        return when {
            diff < 0.5 -> base
            diff > 0.5 -> base + 1
            // exactly .5 -> choose the even neighbour, like Python's round-half-to-even
            base % 2L == 0L -> base
            else -> base + 1
        }
    }

    private fun floorSecondsToDays(millis: Long): Int = Math.floorDiv(millis, MILLIS_PER_DAY).toInt()

    private fun daysToMillis(days: Long): Long = days * MILLIS_PER_DAY

    private fun stepMillis(steps: List<Int>, step: Int): Long {
        require(step in steps.indices) { "step $step out of range for ${steps.size} steps" }
        return steps[step].toLong() * 60_000L
    }

    private fun fuzzedInterval(intervalMillis: Long): Long {
        val days = floorSecondsToDays(intervalMillis).toDouble()
        if (days < 2.5) return intervalMillis
        var delta = 1.0
        for ((start, end, factorOfRange) in FUZZ_RANGES) {
            delta += factorOfRange * (minOf(days, end) - start).coerceAtLeast(0.0)
        }
        var minIvl = pyRound(days - delta)
        var maxIvl = pyRound(days + delta)
        minIvl = maxOf(2L, minIvl)
        maxIvl = minOf(maxIvl, maximumIntervalDays.toLong())
        minIvl = minOf(minIvl, maxIvl)
        val span = (maxIvl - minIvl + 1).toDouble()
        val picked = floor(random.nextDouble() * span) + minIvl
        return daysToMillis(minOf(picked, maximumIntervalDays.toDouble()).toLong())
    }

    companion object {
        const val MILLIS_PER_DAY: Long = 86_400_000L
        private const val PARAMETER_DECAY = 20

        private val FUZZ_RANGES = listOf(
            Triple(2.5, 7.0, 0.15),
            Triple(7.0, 20.0, 0.10),
            Triple(20.0, Double.MAX_VALUE, 0.05),
        )

        fun validateParameters(parameters: DoubleArray) {
            require(parameters.size == FsrsParameters.PARAMETER_COUNT) {
                "Expected ${FsrsParameters.PARAMETER_COUNT} parameters, got ${parameters.size}."
            }
            val failures = buildList {
                parameters.forEachIndexed { index, value ->
                    val lower = FsrsParameters.LOWER_BOUNDS[index]
                    val upper = FsrsParameters.UPPER_BOUNDS[index]
                    val ok = !value.isNaN() && value >= lower && value <= upper
                    if (!ok) add("parameters[$index] = $value is out of bounds: ($lower, $upper)")
                }
            }
            require(failures.isEmpty()) {
                "One or more parameters are out of bounds:\n" + failures.joinToString("\n")
            }
        }

        /** abs/rel comparison used by the conformance tests; both thresholds are 1e-8. */
        fun nearlyEqual(expected: Double, actual: Double, absTolerance: Double = 1e-8, relTolerance: Double = 1e-8): Boolean {
            if (expected.isNaN() || actual.isNaN()) return false
            if (expected == actual) return true
            val diff = abs(expected - actual)
            if (diff <= absTolerance) return true
            val scale = maxOf(abs(expected), abs(actual))
            return diff <= relTolerance * scale
        }
    }
}
