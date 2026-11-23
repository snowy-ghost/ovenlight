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
    /**
     * One look at a time. A pull, or coming to the front, during a pull's look starts none. A pull
     * while Ovenlight looks on coming to the front waits for that look, then does a pull's own,
     * which coming to the front again meanwhile joins.
     */
    @Test
    fun testAPullStartsOneLookAndAPullDuringItStartsNone() = runTest {
        val looks = mutableListOf<Boolean>()
        var gate = CompletableDeferred<Unit>()
        val refresh = LauncherRefresh(backgroundScope) { pulled ->
            looks += pulled
            gate.await()
        }
        refresh.pull()
        runCurrent()
        assertEquals(listOf(true), looks)
        assertTrue(refresh.refreshing.value)
        refresh.pull()
        val front = backgroundScope.launch { refresh.cameToFront() }
        runCurrent()
        assertEquals("a pull and a return to the front during the look start none", listOf(true), looks)
        gate.complete(Unit)
        runCurrent()
        assertFalse(refresh.refreshing.value)
        assertTrue("coming to the front waited for the look", front.isCompleted)

        looks.clear()
        gate = CompletableDeferred()
        backgroundScope.launch { refresh.cameToFront() }
        runCurrent()
        refresh.pull()
        val again = backgroundScope.launch { refresh.cameToFront() }
        runCurrent()
        assertEquals("the pull waits for the look under way", listOf(false), looks)
        assertTrue(refresh.refreshing.value)
        val first = gate
        gate = CompletableDeferred()
        first.complete(Unit)
        runCurrent()
        assertEquals("then does a pull's", listOf(false, true), looks)
        assertTrue(refresh.refreshing.value)
        assertFalse("coming to the front meanwhile waits for the pull's", again.isCompleted)
        gate.complete(Unit)
        runCurrent()
        assertFalse(refresh.refreshing.value)
        assertTrue(again.isCompleted)
        assertEquals(listOf(false, true), looks)

        refresh.pull()
        runCurrent()
        assertEquals("the next pull after it ends looks again", listOf(false, true, true), looks)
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
