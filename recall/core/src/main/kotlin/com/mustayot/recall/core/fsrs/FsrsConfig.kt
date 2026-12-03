package com.mustayot.recall.core.fsrs

/**
 * FSRS-6 parameters and scheduler configuration, frozen by the Recall V1 contract:
 * target retention 0.90, learning steps 1m/10m, relearning step 10m, fuzzing off,
 * reference maximum interval (36500 days).
 */
object FsrsConfig {
    const val DESIRED_RETENTION: Double = 0.90
    const val MAXIMUM_INTERVAL_DAYS: Int = 36500
    val LEARNING_STEPS_MINUTES: List<Int> = listOf(1, 10)
    val RELEARNING_STEPS_MINUTES: List<Int> = listOf(10)
    const val ENABLE_FUZZING: Boolean = false
}
