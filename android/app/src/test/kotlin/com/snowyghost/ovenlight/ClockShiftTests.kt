package com.snowyghost.ovenlight

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

/** Android only: java.time's clock runs OVENLIGHT_CLOCK_SHIFT_DAYS ahead of the system's (check.sh full's run a year ahead, with clockshift), and level with it otherwise. */
class ClockShiftTests {
    @Test
    fun testJavaTimeRunsAsFarAheadAsTheRunSays() {
        val days = System.getenv("OVENLIGHT_CLOCK_SHIFT_DAYS")?.toLong() ?: 0
        assertEquals("days java.time runs ahead of System.currentTimeMillis", days, Duration.between(Instant.ofEpochMilli(System.currentTimeMillis()), Instant.now()).toDays())
    }
}
