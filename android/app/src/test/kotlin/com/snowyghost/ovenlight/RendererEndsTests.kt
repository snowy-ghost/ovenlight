package com.snowyghost.ovenlight

import java.util.UUID
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RendererEndsTests {
    /**
     * A page whose renderer ends on every load starts over twice, then stops at an error whose
     * Try Again starts over, rather than loading for as long as it is on screen. A load that
     * finishes in between starts the count again.
     */
    @Test
    fun testAPageWhoseProcessKeepsEndingStopsLoading() {
        val ends = RendererEnds()
        val id = UUID.randomUUID()
        repeat(RendererEnds.MAX) {
            ends.ended(id)
            assertFalse(ends.exhausted(id))
        }
        ends.ended(id)
        assertTrue("the third end", ends.exhausted(id))
        ends.reset(id)
        assertFalse("Try Again starts over", ends.exhausted(id))
        ends.ended(id)
        repeat(RendererEnds.MAX - 1) { ends.ended(id) }
        ends.reset(id)
        ends.ended(id)
        assertFalse("a finished load starts the count again", ends.exhausted(id))
        assertFalse("another app's count is its own", ends.exhausted(UUID.randomUUID()))
    }

    /**
     * The replacement page the third end makes is composed and reopened at once: it stays at its
     * error rather than reloading, which would reset the count. Try Again is the only way back.
     */
    @Test
    fun testAPageWhoseRendererKeepsEndingStaysStoppedUntilTryAgain() {
        assertFalse(
            "stopped at its error",
            AppPage.retriesOnReopen(loaded = false, unreachable = false, error = "Page failed", rendererStopped = true),
        )
        assertFalse(
            "stopped, though it also couldn't reach the computer",
            AppPage.retriesOnReopen(loaded = false, unreachable = true, error = null, rendererStopped = true),
        )
        assertTrue("an error", AppPage.retriesOnReopen(loaded = false, unreachable = false, error = "Can't open", rendererStopped = false))
        assertTrue("can't reach", AppPage.retriesOnReopen(loaded = false, unreachable = true, error = null, rendererStopped = false))
        assertFalse("loaded", AppPage.retriesOnReopen(loaded = true, unreachable = false, error = "x", rendererStopped = false))
        assertFalse("nothing wrong", AppPage.retriesOnReopen(loaded = false, unreachable = false, error = null, rendererStopped = false))
    }
}
