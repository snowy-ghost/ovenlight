package com.snowyghost.ovenlight

import java.util.Random
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RendererEndsTests {
    private var clock = 0L
    private val ends = RendererEnds { clock }
    private val id = UUID.randomUUID()

    private fun pass(seconds: Long) {
        clock += seconds * 1_000
    }

    /**
     * A page whose renderer ends on every load starts over twice, then stops at an error whose
     * Try Again starts over, rather than loading for as long as it is on screen. A load that
     * finishes in between tells the rule nothing.
     */
    @Test
    fun testAPageWhoseProcessKeepsEndingStopsLoading() {
        repeat(RendererEnds.MAX) {
            ends.ended(id, onScreen = true)
            assertFalse(ends.exhausted(id))
        }
        ends.ended(id, onScreen = true)
        assertTrue("the third end", ends.exhausted(id))
        ends.startOver(id)
        assertFalse("Try Again starts over", ends.exhausted(id))
        repeat(RendererEnds.MAX) { ends.ended(id, onScreen = true) }
        ends.ended(id, onScreen = false)
        assertFalse("an end off screen doesn't count", ends.exhausted(id))
        // A load finished here, which AppPage doesn't report.
        ends.ended(id, onScreen = true)
        assertTrue("a finished load doesn't start the count again", ends.exhausted(id))
        assertFalse("another app's count is its own", ends.exhausted(UUID.randomUUID()))
    }

    /**
     * Ends more than a minute apart start the count over each time, however many come, and
     * finished loads between them change nothing: three within a minute of each other stop it.
     */
    @Test
    fun testRendererEndsStopAPageOnlyWhenThreeComeWithinAMinute() {
        // End, load fine, wait 61 s, and so on: AppPage reports no load to the rule.
        ends.ended(id, onScreen = true)
        pass(61)
        ends.ended(id, onScreen = true)
        pass(61)
        ends.ended(id, onScreen = true)
        assertFalse("a minute and more apart", ends.exhausted(id))
        pass(61)
        ends.ended(id, onScreen = true)
        pass(30)
        ends.ended(id, onScreen = true)
        pass(30)
        ends.ended(id, onScreen = true)
        assertTrue("three within a minute, loads finishing between them", ends.exhausted(id))
        pass(86_400)
        assertTrue("stopped until Try Again", ends.exhausted(id))
        ends.startOver(id)
        assertFalse(ends.exhausted(id))
    }

    /**
     * Random runs of every event the rule meets, from fixed seeds. After each event: the page is
     * stopped exactly when three on-screen ends came, each within a minute of the one before,
     * since the last Try Again or Reload; ends days apart never stop it; and dialogs the person
     * stopped stay stopped through any replacement until Try Again or Reload.
     */
    @Test
    fun testRendererEndsKeepTheirRuleThroughAnyOrderOfEvents() {
        val waits = longArrayOf(1, 30, 59, 60, 61, 3_600, 2 * 86_400)
        // Ends and waits come most often, so runs of ends, close and far apart, build up.
        val events = intArrayOf(0, 0, 0, 1, 2, 3, 4, 4, 4, 4, 5, 6, 7)
        var stoppedSteps = 0
        var spreadSteps = 0
        for (seed in listOf(1L, 7L, 42L, 1_009L, 2_026L)) {
            val random = Random(seed)
            val ends = RendererEnds { clock }
            val id = UUID.randomUUID()
            // The on-screen ends since the last Try Again or Reload, and the person's stop.
            val counted = mutableListOf<Long>()
            var dialogsStopped = false
            repeat(400) { step ->
                val event = events[random.nextInt(events.size)]
                val at = "seed $seed, step $step, event $event"
                when (event) {
                    0 -> {
                        ends.ended(id, onScreen = true)
                        counted += clock
                    }
                    1 -> ends.ended(id, onScreen = false)
                    // A load finished: AppPage tells the rule nothing.
                    2 -> Unit
                    // A replacement made mid-window: page() hands it what the pool holds for the app.
                    3 -> assertEquals("the replacement's stop ($at)", dialogsStopped, ends.of(id).dialogsStopped)
                    4 -> clock += waits[random.nextInt(waits.size)] * 1_000 + random.nextInt(1_000)
                    // Try Again and Reload.
                    5, 6 -> {
                        ends.startOver(id)
                        counted.clear()
                        dialogsStopped = false
                    }
                    7 -> {
                        ends.of(id).dialogsStopped = true
                        dialogsStopped = true
                    }
                }
                val gaps = counted.zipWithNext { a, b -> b - a }
                val stopped = gaps.windowed(2).any { pair -> pair.all { it <= RendererEnds.WINDOW_MILLIS } }
                assertEquals("stopped exactly after three ends within a minute of each other ($at)", stopped, ends.exhausted(id))
                if (gaps.isNotEmpty() && gaps.all { it > RendererEnds.WINDOW_MILLIS }) {
                    assertFalse("ends a minute and more apart never stop it ($at)", ends.exhausted(id))
                    if (counted.size > RendererEnds.MAX) spreadSteps += 1
                }
                assertEquals("the person's stop ($at)", dialogsStopped, ends.of(id).dialogsStopped)
                if (stopped) stoppedSteps += 1
            }
        }
        assertTrue("the runs stop the page", stoppedSteps > 0)
        assertTrue("the runs have more than the limit of ends spread out", spreadSteps > 0)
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
