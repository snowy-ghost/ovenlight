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
        repeat(RendererEnds.MAX) { assertTrue(ends.ended(id)) }
        assertFalse("the third end", ends.ended(id))
        assertTrue(ends.exhausted(id))
        ends.reset(id)
        assertFalse("Try Again starts over", ends.exhausted(id))
        assertTrue(ends.ended(id))
        repeat(RendererEnds.MAX - 1) { ends.ended(id) }
        ends.reset(id)
        assertTrue("a finished load starts the count again", ends.ended(id))
        assertFalse("another app's count is its own", ends.exhausted(UUID.randomUUID()))
    }
}
