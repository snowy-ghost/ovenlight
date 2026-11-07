package com.snowyghost.ovenlight

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Android only: iOS suspends Ovenlight itself.
@OptIn(ExperimentalCoroutinesApi::class)
class AppLifecycleTests {
    private class Recorder {
        var paused = false
        var captureStops = 0
        var closes = 0
        var closed = 0
        var fronts = 0
    }

    /** [clock] stands in for elapsedRealtime, which keeps counting while a frozen process's timers don't. */
    private fun TestScope.lifecycle(recorder: Recorder, clock: () -> Long = { testScheduler.currentTime }) = AppLifecycle(
        backgroundScope, clock, setAway = { recorder.paused = it }, stopCapture = { recorder.captureStops += 1 }, closeNodes = {
            recorder.closes += 1
            delay(1_000) // the nodes' stops take a moment
            recorder.closed += 1
        }, cameToFront = { recorder.fronts += 1 },
    )

    @Test
    fun testLeavingPausesAndClosesTheNodesAfterAMinute() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.activityStarted()
        runCurrent()
        assertEquals(1, r.fronts)
        life.activityStopped()
        assertTrue(r.paused)
        assertTrue(life.isAway)
        assertEquals("a stream doesn't run on while the person is elsewhere", 1, r.captureStops)
        advanceTimeBy(59_000)
        assertEquals(0, r.closes)
        advanceTimeBy(2_000)
        assertEquals(1, r.closes)

        life.activityStarted()
        runCurrent()
        assertFalse(r.paused)
        assertFalse(life.isAway)
        assertEquals("closed once, then started again", 1, r.closes)
        assertEquals(2, r.fronts)
    }

    /** A locked return does its work once: the screen lock's own screen stops Ovenlight without the person leaving it. */
    @Test
    fun testOnlyTheFirstActivationAndTheFirstAfterTheBackgroundAreReturns() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.activityStarted()
        runCurrent()
        assertEquals("the first start", 1, r.fronts)
        life.beginExcursion(forScreenLock = true)
        life.activityStopped()
        advanceTimeBy(30_000)
        life.activityStarted()
        runCurrent()
        assertEquals("back from the screen lock's screen", 1, r.fronts)
        life.activityStopped()
        advanceTimeBy(30_000)
        life.activityStarted()
        runCurrent()
        assertEquals("back from the background", 2, r.fronts)
        life.beginExcursion(forScreenLock = true)
        life.activityStopped()
        advanceTimeBy(6 * 60_000 + 1_000)
        life.activityStarted()
        runCurrent()
        assertEquals("the nodes closed while the screen lock's screen was up", 1, r.closes)
        assertEquals("so they start again", 3, r.fronts)
    }

    @Test
    fun testComingBackWithinTheMinuteKeepsTheNodes() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.activityStopped()
        advanceTimeBy(30_000)
        life.activityStarted()
        advanceTimeBy(120_000)
        assertEquals(0, r.closes)
        assertFalse(r.paused)
    }

    @Test
    fun testAnExcursionKeepsEverythingRunningForFiveMinutes() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.beginExcursion()
        life.activityStopped()
        advanceTimeBy(4 * 60_000)
        assertFalse("polling goes on", r.paused)
        assertFalse("an excursion isn't away", life.isAway)
        assertEquals("a recording made while choosing a file goes on", 0, r.captureStops)
        assertEquals(0, r.closes)
        life.activityStarted()
        advanceTimeBy(10 * 60_000)
        assertEquals("the excursion ended when Ovenlight came back", 0, r.closes)
    }

    @Test
    fun testAnExcursionPastFiveMinutesLeaves() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.beginExcursion()
        life.activityStopped()
        advanceTimeBy(5 * 60_000 + 1_000)
        assertTrue(r.paused)
        assertEquals(1, r.captureStops)
        assertEquals(0, r.closes)
        advanceTimeBy(60_000)
        assertEquals(1, r.closes)
    }

    @Test
    fun testACloseThatCameDueWhileFrozenRunsOnReturn() = runTest {
        val r = Recorder()
        var now = 0L
        val life = lifecycle(r) { now }
        life.activityStopped()
        // Frozen: two minutes pass on the clock while no timer fires.
        now = 120_000
        life.activityStarted()
        runCurrent()
        assertEquals(1, r.closes)
        assertEquals("the nodes start again once closed", 0, r.fronts)
        advanceTimeBy(2_000)
        assertEquals(1, r.fronts)
    }

    @Test
    fun testAnExcursionFrozenPastFiveMinutesClosesFromItsFiveMinutes() = runTest {
        val r = Recorder()
        var now = 0L
        val life = lifecycle(r) { now }
        life.beginExcursion()
        life.activityStopped()
        // Frozen with the phone awake: ten minutes pass, and the late timer runs before the return.
        now = 10 * 60_000
        advanceTimeBy(5 * 60_000 + 1)
        runCurrent()
        life.activityStarted()
        advanceTimeBy(5_000)
        assertEquals("the close came due at six minutes", 1, r.closes)
        assertEquals("and finished", 1, r.closed)
        assertEquals(1, r.fronts)
    }

    @Test
    fun testAReturnDuringTheCloseLetsItFinish() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.activityStopped()
        advanceTimeBy(60_500)
        assertEquals("closing", 1, r.closes)
        life.activityStarted()
        advanceTimeBy(5_000)
        assertEquals("the close finished before the nodes started again", 1, r.closed)
        assertEquals(1, r.fronts)
    }

    @Test
    fun testATimerThatFiresEarlyAfterAThawDoesNotClose() = runTest {
        val r = Recorder()
        var now = 0L
        val life = lifecycle(r) { now }
        life.activityStopped()
        // The timer fires, but the clock says only 10 seconds have passed.
        now = 10_000
        advanceTimeBy(61_000)
        assertEquals(0, r.closes)
        now = 70_000
        advanceTimeBy(61_000)
        assertEquals("it waits out the rest", 1, r.closes)
    }

    /** A picker drawn over Ovenlight never stops it, so its excursion ends with its result, not a return. */
    @Test
    fun testAnExcursionThatNeverStoppedTheActivityEndsWithItsResult() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.activityStarted()
        runCurrent()
        life.beginExcursion()
        life.excursionEnded()
        advanceTimeBy(10 * 60_000)
        life.activityStopped()
        advanceTimeBy(59_000)
        assertEquals("leaving later waits its minute, as any leaving does", 0, r.closes)
        advanceTimeBy(2_000)
        assertEquals(1, r.closes)
    }

    @Test
    fun testAResultWhileStoppedLeavesTheExcursionToTheReturn() = runTest {
        val r = Recorder()
        val life = lifecycle(r)
        life.beginExcursion()
        life.activityStopped()
        advanceTimeBy(60_000)
        life.excursionEnded()
        advanceTimeBy(3 * 60_000)
        assertEquals("still inside its five minutes", 0, r.closes)
        assertFalse(r.paused)
    }

    /** A close from an earlier time away says nothing about the next one. */
    @Test
    fun testAnExcursionFrozenPastSixMinutesClosesAfterAnEarlierClose() = runTest {
        val r = Recorder()
        var now = 0L
        val life = lifecycle(r) { now }
        life.activityStopped()
        now = 61_000
        advanceTimeBy(61_000)
        assertEquals(1, r.closes)
        life.activityStarted()
        advanceTimeBy(2_000)
        life.beginExcursion()
        life.activityStopped()
        // Frozen: seven minutes pass on the clock while no timer fires.
        now += 7 * 60_000
        life.activityStarted()
        advanceTimeBy(2_000)
        assertEquals("the close came due at six minutes", 2, r.closes)
        assertEquals(2, r.closed)
    }
}
