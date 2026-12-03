package com.mustayot.recall.core.fsrs

import kotlin.test.Test
import kotlin.test.assertEquals

class SmokeTest {
    @Test
    fun retentionIsFrozen() {
        assertEquals(0.90, FsrsConfig.DESIRED_RETENTION)
    }
}
