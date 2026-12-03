package com.mustayot.recall.core.fsrs

/**
 * FSRS-6 algorithm parameters.
 *
 * Source of truth: Py-FSRS 6.3.3 (`fsrs.scheduler.DEFAULT_PARAMETERS`, MIT licence). The weights below
 * are the reference defaults and are never re-tuned by the app.
 */
object FsrsParameters {
    val DEFAULT: DoubleArray = doubleArrayOf(
        0.212,
        1.2931,
        2.3065,
        8.2956,
        6.4133,
        0.8334,
        3.0194,
        0.001,
        1.8722,
        0.1666,
        0.796,
        1.4835,
        0.0614,
        0.2629,
        1.6483,
        0.6014,
        1.8729,
        0.5425,
        0.0912,
        0.0658,
        0.1542,
    )

    val LOWER_BOUNDS: DoubleArray = doubleArrayOf(
        0.001, 0.001, 0.001, 0.001, 1.0, 0.001, 0.001, 0.001, 0.0, 0.0,
        0.001, 0.001, 0.001, 0.001, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.1,
    )

    val UPPER_BOUNDS: DoubleArray = doubleArrayOf(
        100.0, 100.0, 100.0, 100.0, 10.0, 4.0, 4.0, 0.75, 4.5, 0.8,
        3.5, 5.0, 0.25, 0.9, 4.0, 1.0, 6.0, 2.0, 2.0, 0.8, 0.8,
    )

    const val PARAMETER_COUNT: Int = 21
    const val MIN_DIFFICULTY: Double = 1.0
    const val MAX_DIFFICULTY: Double = 10.0
    const val STABILITY_MIN: Double = 0.001
}
