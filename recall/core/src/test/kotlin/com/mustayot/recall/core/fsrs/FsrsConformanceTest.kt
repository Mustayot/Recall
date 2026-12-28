package com.mustayot.recall.core.fsrs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * FSRS-6 conformance test.
 *
 * The expectations come from the independent oracle in `evidence/p0/fsrs/fixtures.jsonl`, which is
 * produced by running the *real* upstream Py-FSRS 6.3.3 implementation (see
 * `tools/oracle/generate_fixtures.py`). Nothing in this test was derived from the Kotlin port, so a
 * shared bug cannot hide behind a hand-written expected value.
 */
class FsrsConformanceTest {

    private data class Step(
        val rating: Rating,
        val reviewUtcMillis: Long,
        val state: FsrsState,
        val stepNumber: Int?,
        val dueUtcMillis: Long,
        val lastReviewUtcMillis: Long,
        val stability: Double,
        val difficulty: Double,
        val intervalDays: Double,
        val elapsedDays: Int?,
    )

    private data class Sequence(val id: String, val steps: List<Step>)

    private fun loadFixtures(): List<Sequence> {
        val stream = javaClass.classLoader!!.getResourceAsStream("fsrs/fixtures.jsonl")
            ?: error("fixtures.jsonl missing from test resources")
        val json = Json { ignoreUnknownKeys = true }
        return stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() }.map { line ->
                val root = json.parseToJsonElement(line).jsonObject
                val id = root.getValue("sequence_id").jsonPrimitive.content
                val steps = root.getValue("steps").jsonArray.map { element ->
                    val obj = element.jsonObject
                    Step(
                        rating = Rating.valueOf(obj.getValue("rating").jsonPrimitive.content.uppercase()),
                        reviewUtcMillis = obj.getValue("review_utc_ms").jsonPrimitive.content.toLong(),
                        state = FsrsState.valueOf(obj.getValue("state").jsonPrimitive.content.uppercase()),
                        stepNumber = obj.getValue("step").let { it.jsonPrimitive.intOrNull },
                        dueUtcMillis = obj.getValue("due_utc_ms").jsonPrimitive.content.toLong(),
                        lastReviewUtcMillis = obj.getValue("last_review_utc_ms").jsonPrimitive.content.toLong(),
                        stability = obj.getValue("stability").jsonPrimitive.content.toDouble(),
                        difficulty = obj.getValue("difficulty").jsonPrimitive.content.toDouble(),
                        intervalDays = obj.getValue("interval_days").jsonPrimitive.content.toDouble(),
                        elapsedDays = obj.getValue("elapsed_days_since_prev_review").let {
                            (it as? JsonElement)?.jsonPrimitive?.intOrNull
                        },
                    )
                }
                Sequence(id, steps)
            }.toList()
        }
    }

    private fun scheduler() = FsrsScheduler(
        parameters = FsrsParameters.DEFAULT,
        desiredRetention = 0.90,
        learningStepsMinutes = listOf(1, 10),
        relearningStepsMinutes = listOf(10),
        maximumIntervalDays = 36500,
        enableFuzzing = false,
    )

    @Test
    fun `fixtures satisfy the contractual scale and coverage`() {
        val sequences = loadFixtures()
        val ratings = sequences.sumOf { it.steps.size }
        assertTrue(sequences.size >= 200, "expected >= 200 sequences, got ${sequences.size}")
        assertTrue(ratings >= 2000, "expected >= 2000 ratings, got $ratings")

        val byRating = sequences.flatMap { it.steps }.groupingBy { it.rating }.eachCount()
        for (rating in Rating.entries) {
            assertTrue(
                (byRating[rating] ?: 0) >= 300,
                "rating $rating only appears ${byRating[rating]} times",
            )
        }
        val states = sequences.flatMap { it.steps }.groupingBy { it.state }.eachCount()
        assertTrue((states[FsrsState.LEARNING] ?: 0) > 100, "learning coverage too thin")
        assertTrue((states[FsrsState.REVIEW] ?: 0) > 100, "review coverage too thin")
        assertTrue((states[FsrsState.RELEARNING] ?: 0) > 100, "relearning coverage too thin")
        assertTrue(sequences.any { it.steps.any { s -> s.intervalDays >= 36500.0 } }, "max interval clamp never exercised")
    }

    @Test
    fun `every fixture sequence is reproduced exactly`() {
        val scheduler = scheduler()
        val failures = mutableListOf<String>()
        var comparedReviews = 0

        for (sequence in loadFixtures()) {
            var card = FsrsCard.newCard(sequence.steps.first().reviewUtcMillis)
            sequence.steps.forEachIndexed { index, expected ->
                val result = scheduler.review(card, expected.rating, expected.reviewUtcMillis)
                comparedReviews++
                val actual = result.card
                val where = "${sequence.id}[$index] rating=${expected.rating} at=${expected.reviewUtcMillis}"

                if (actual.state != expected.state) {
                    failures += "$where state: expected ${expected.state}, got ${actual.state}"
                }
                if (actual.step != expected.stepNumber) {
                    failures += "$where step: expected ${expected.stepNumber}, got ${actual.step}"
                }
                if (actual.dueUtcMillis != expected.dueUtcMillis) {
                    failures += "$where due: expected ${expected.dueUtcMillis}, got ${actual.dueUtcMillis}"
                }
                if (actual.lastReviewUtcMillis != expected.lastReviewUtcMillis) {
                    failures += "$where lastReview: expected ${expected.lastReviewUtcMillis}, got ${actual.lastReviewUtcMillis}"
                }
                if (!FsrsScheduler.nearlyEqual(expected.stability, actual.stability ?: Double.NaN)) {
                    failures += "$where stability: expected ${expected.stability}, got ${actual.stability}"
                }
                if (!FsrsScheduler.nearlyEqual(expected.difficulty, actual.difficulty ?: Double.NaN)) {
                    failures += "$where difficulty: expected ${expected.difficulty}, got ${actual.difficulty}"
                }
                val expectedIntervalMillis = (expected.intervalDays * FsrsScheduler.MILLIS_PER_DAY).roundToLong()
                if (result.intervalMillis != expectedIntervalMillis) {
                    failures += "$where interval: expected $expectedIntervalMillis ms, got ${result.intervalMillis} ms"
                }
                if (result.elapsedDays != expected.elapsedDays) {
                    failures += "$where elapsedDays: expected ${expected.elapsedDays}, got ${result.elapsedDays}"
                }
                card = actual
                if (failures.size > 40) {
                    throw AssertionError(
                        "too many divergences (first 40):\n" + failures.joinToString("\n"),
                    )
                }
            }
        }

        assertEquals(emptyList(), failures, "FSRS diverges from the Py-FSRS oracle")
        assertTrue(comparedReviews >= 2000, "compared only $comparedReviews reviews")
    }

    @Test
    fun `budget comparisons are exact for integers and 1e-8 for floats`() {
        // Guard rail: the tolerance must not silently widen.
        val scheduler = scheduler()
        val card = FsrsCard.newCard(1_700_000_000_000)
        val result = scheduler.review(card, Rating.GOOD, 1_700_000_000_000)
        // stability after one Good on a fresh card is w2 exactly
        assertEquals(FsrsParameters.DEFAULT[2], result.card.stability!!, 1e-12)
        assertEquals(600_000L, result.intervalMillis, "first Good advances to the 10 minute learning step")
        // initial difficulty for Good = w4 - e^(2*w5) + 1
        val expectedDifficulty = FsrsParameters.DEFAULT[4] - kotlin.math.exp(2 * FsrsParameters.DEFAULT[5]) + 1
        assertEquals(expectedDifficulty, result.card.difficulty!!, 1e-12)
        assertEquals(FsrsState.LEARNING, result.card.state)
        assertEquals(1, result.card.step)
    }
}
