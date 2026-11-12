package com.snowyghost.ovenlight

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleNodeTests {
    /** A poll at [at] seconds, then the look the node runs when [StaleNode.needsLook] asks for one, which hears no computer. */
    private fun StaleNode.poll(out: Boolean = true, canHear: Boolean = true, at: Long): Boolean =
        polled(outOfMapPoll = out, canHear = canHear, now = at * 1_000).also { if (needsLook) looked(answered = false) }

    /** Six polls in a row out of its map poll, a minute, restart the node; one back in it starts the count over. */
    @Test
    fun testANodeOutOfItsMapPollRestartsAfterAMinute() {
        val stale = StaleNode()
        var n = 0L
        fun poll(out: Boolean = true): Boolean {
            n += 1
            return stale.poll(out = out, at = n * 10)
        }
        repeat(5) { assertFalse(poll()) }
        assertFalse("back in its poll", poll(out = false))
        repeat(5) { assertFalse(poll()) }
        assertTrue(poll())
    }

    /** One stale restart per node every ten minutes, counted from the one that ran. */
    @Test
    fun testStaleRestartsAreTenMinutesApart() {
        val stale = StaleNode()
        for (second in 10L..50L step 10) assertFalse(stale.poll(at = second))
        assertTrue(stale.poll(at = 60))
        stale.restarted(now = 60_000)
        stale.reset()
        for (second in 70L..650L step 10) assertFalse("out of its poll again at $second s", stale.poll(at = second))
        assertFalse(stale.poll(at = 659))
        assertTrue(stale.poll(at = 660))
    }

    /** A look that answered holds off the restart until a later look hears no computer, as a failed app open brings: the next poll then restarts the node. */
    @Test
    fun testAMissedLookAfterOneThatAnsweredRestartsTheNode() {
        val stale = StaleNode()
        for (second in 10L..50L step 10) assertFalse(stale.polled(outOfMapPoll = true, canHear = true, now = second * 1_000))
        stale.looked(answered = true)
        for (second in 60L..120L step 10) assertFalse("restarted after a look that answered at $second s", stale.poll(at = second))
        stale.looked(answered = false)
        assertTrue("no restart after a missed look", stale.poll(at = 130))
    }

    /** A stale restart's log reads a handshake's age as Go writes its time, and none for Go's zero time. */
    @Test
    fun testAStaleRestartReadsTheHandshakesAge() {
        val now = Instant.parse("2026-11-07T22:00:00Z")
        assertEquals(90L, StaleSigns.age("2026-11-07T21:58:30.123456789Z", now))
        assertEquals(60L, StaleSigns.age("2026-11-07T16:59:00-05:00", now))
        assertNull(StaleSigns.age("0001-01-01T00:00:00Z", now))
        assertNull(StaleSigns.age(null, now))
        assertNull(StaleSigns.age("", now))
    }
}
