package com.snowyghost.ovenlight

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pull down on the launcher: one look at a time. */
@OptIn(ExperimentalCoroutinesApi::class)
class LauncherRefreshTests {
    @Test
    fun testAPullStartsOneLookAndAPullDuringItStartsNone() = runTest {
        var looks = 0
        var gate = CompletableDeferred<Unit>()
        val refresh = LauncherRefresh(backgroundScope) {
            looks++
            gate.await()
        }
        refresh.pull()
        runCurrent()
        assertEquals(1, refresh.started)
        assertTrue(refresh.refreshing.value)
        refresh.pull()
        val front = backgroundScope.launch { refresh.cameToFront() }
        runCurrent()
        assertEquals("a pull and a return to the front during the look start none", 1, refresh.started)
        gate.complete(Unit)
        runCurrent()
        assertFalse(refresh.refreshing.value)
        assertTrue("coming to the front waited for the look", front.isCompleted)
        assertEquals(1, looks)

        gate = CompletableDeferred()
        backgroundScope.launch { refresh.cameToFront() }
        runCurrent()
        refresh.pull()
        runCurrent()
        assertEquals("a pull while Ovenlight looks on coming to the front waits for that look", 2, refresh.started)
        assertTrue(refresh.refreshing.value)
        gate.complete(Unit)
        runCurrent()
        assertFalse(refresh.refreshing.value)

        refresh.pull()
        runCurrent()
        assertEquals("the next pull after it ends looks again", 3, refresh.started)
        assertEquals(3, looks)
    }

    @Test
    fun testAPullsSpinnerStopsAtItsLimit() = runTest {
        val gate = CompletableDeferred<Unit>()
        var done = false
        val refresh = LauncherRefresh(backgroundScope) {
            gate.await()
            done = true
        }
        refresh.pull()
        advanceTimeBy(LauncherRefresh.LIMIT_MILLIS - 1)
        assertTrue(refresh.refreshing.value)
        advanceTimeBy(2)
        assertFalse(refresh.refreshing.value)
        assertEquals(10_000L, LauncherRefresh.LIMIT_MILLIS)
        gate.complete(Unit)
        runCurrent()
        assertTrue("the look goes on past the indicator", done)
    }
}
