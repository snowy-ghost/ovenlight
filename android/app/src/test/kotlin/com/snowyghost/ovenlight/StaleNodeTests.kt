package com.snowyghost.ovenlight

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleNodeTests {
    private val host = "recipes.tailabc123.ts.net"

    /** A probe of [of] that missed, asked at [asked] and ended at [at], in seconds; a restart it asks for runs. */
    private fun StaleNode.missed(of: String = host, at: Long, asked: Long = at, canHear: Boolean = true): Boolean =
        probed(of, answered = false, listedOffline = false, canHear = canHear, asked = asked * 1_000, now = at * 1_000)
            .also { if (it) restarted(of, at * 1_000) }

    /** A poll at [at] seconds; a restart it asks for runs. */
    private fun StaleNode.poll(out: Boolean = true, canHear: Boolean = true, at: Long): Boolean =
        polled(outOfMapPoll = out, canHear = canHear, now = at * 1_000).also { if (it) restarted(null, at * 1_000) }

    /**
     * A host that misses every probe for 8 seconds, counted from when the first was asked,
     * restarts the node, once per stay in front however long it misses, until it answers or
     * Ovenlight comes back to the front.
     */
    @Test
    fun testAHostThatStopsAnsweringRestartsTheNodeOnce() {
        assertTrue("one probe unanswered for 8 seconds", StaleNode().missed(asked = 0, at = 8))

        val stale = StaleNode()
        assertFalse(stale.missed(at = 0))
        assertFalse(stale.missed(at = 7))
        assertTrue(stale.missed(asked = 1, at = 8))
        assertFalse("twice", stale.missed(at = 9))
        assertFalse(stale.missed(at = 3592))
        assertFalse("twice in one stay in front", stale.missed(at = 3600))
        assertFalse(stale.probed(host, answered = true, listedOffline = false, canHear = true, asked = 3_601_000, now = 3_601_000))
        assertFalse(stale.missed(at = 3602))
        assertTrue("once it answered", stale.missed(at = 3610))
        stale.cameToFront(now = 7_199_000)
        assertFalse(stale.missed(at = 7200))
        assertTrue("back in front", stale.missed(at = 7208))
    }

    /** An asleep computer that a live map poll lists offline never restarts the node, for an hour of misses. */
    @Test
    fun testAComputerListedOfflineNeverRestartsALiveNode() {
        val stale = StaleNode()
        for (second in 0L..3600L step 5) {
            assertFalse(stale.poll(out = false, at = second))
            assertFalse(stale.probed(host, answered = false, listedOffline = true, canHear = true, asked = second * 1_000, now = second * 1_000 + 1_000))
        }
    }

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

    /**
     * Away from the front or with no network, a node out of its map poll and a host that misses
     * say nothing: the count starts over, as it does when Ovenlight comes back to the front. Only
     * misses in a row count, and only probes asked in this stay in front.
     */
    @Test
    fun testTheCountStartsOverWhenTheAppLeavesTheFrontOrLosesItsNetwork() {
        val stale = StaleNode()
        var n = 0L
        fun poll(canHear: Boolean = true): Boolean {
            n += 1
            return stale.poll(canHear = canHear, at = n * 10)
        }
        repeat(60) { assertFalse("away or offline", poll(canHear = false)) }
        repeat(5) { assertFalse(poll()) }
        assertFalse(poll(canHear = false))
        repeat(5) { assertFalse(poll()) }
        stale.cameToFront(now = n * 10_000)
        repeat(5) { assertFalse(poll()) }
        assertTrue(poll())

        val probes = StaleNode()
        assertFalse(probes.missed(at = 0, canHear = false))
        assertFalse(probes.missed(at = 1))
        assertFalse("a miss away or offline counted", probes.missed(at = 8))
        assertTrue(probes.missed(at = 9))

        val apart = StaleNode()
        assertFalse(apart.missed(at = 0))
        assertFalse("misses ten minutes apart counted as in a row", apart.missed(at = 600))

        val back = StaleNode()
        back.cameToFront(now = 7_200_000)
        assertFalse("a probe asked an hour before the return counted", back.missed(asked = 3600, at = 7201))
    }

    /**
     * One stale restart per node every ten minutes, whichever host or poll asks. A restart that
     * didn't run, refused during a Sign Out say, takes no turn.
     */
    @Test
    fun testStaleRestartsAreTenMinutesApart() {
        val stale = StaleNode()
        val other = "notes.tailabc123.ts.net"
        assertFalse(stale.missed(at = 0))
        assertTrue(stale.missed(at = 8))
        for (second in 10L..607L) assertFalse("another host", stale.missed(other, at = second))
        for (n in 1L..20L) assertFalse("out of its poll", stale.poll(at = 400 + n * 10))
        assertTrue(stale.missed(other, at = 608))
        assertFalse(stale.poll(at = 1207))
        assertTrue(stale.poll(at = 1208))

        val refused = StaleNode()
        assertFalse(refused.probed(host, answered = false, listedOffline = false, canHear = true, asked = 0, now = 0))
        assertTrue(refused.probed(host, answered = false, listedOffline = false, canHear = true, asked = 1_000, now = 8_000))
        assertTrue("the restart it asked for never ran", refused.probed(host, answered = false, listedOffline = false, canHear = true, asked = 9_000, now = 9_000))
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
