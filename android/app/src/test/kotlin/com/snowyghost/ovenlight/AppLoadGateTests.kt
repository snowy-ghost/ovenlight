package com.snowyghost.ovenlight

import com.snowyghost.ovenlight.AppLoadGate.Event
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppLoadGateTests {
    private fun run(events: List<Event>, from: AppLoadGate = AppLoadGate.Waiting): AppLoadGate =
        events.fold(from) { gate, event -> gate.next(event) }

    /**
     * A loaded page shows only once it has content on screen and WebView has drawn a frame holding
     * it, asked for only after the content is there: a blank white document that a script fills a
     * moment later is drawn too, and must not show. Half a second past the load, by the page's own
     * clock, it is ready anyway, and still drawn before it shows: a busy page's frame is waited for.
     */
    @Test
    fun testThePageShowsOnlyOnceItHasDrawn() = runTest {
        // When awaitDrawn returned and when it asked for a frame, in ms past the load, for content
        // there from [readyAt] (null: never) and a frame [frameTakes] after it is asked for (null: never).
        // The page reads ready at its own cap, as PageLook.readyToShow does from the script.
        suspend fun TestScope.shownAt(readyAt: Long?, frameTakes: Long?): Pair<Long, Long> {
            val start = currentTime
            var shown = -1L
            var asked = -1L
            launch {
                awaitDrawn(
                    ready = { currentTime - start >= (readyAt ?: REVEAL_CAP_MILLIS).coerceAtMost(REVEAL_CAP_MILLIS) },
                    frame = { asked = currentTime - start; if (frameTakes == null) awaitCancellation() else delay(frameTakes) },
                )
                shown = currentTime - start
            }
            advanceTimeBy(REVEAL_BACKSTOP_MILLIS + 1_000)
            runCurrent()
            return shown to asked
        }
        assertEquals("content at load: the next frame", 40L to 0L, shownAt(readyAt = 0, frameTakes = 40))
        assertEquals("a script's content 120 ms in: a frame asked for once it is there", 190L to 150L, shownAt(readyAt = 120, frameTakes = 40))
        assertEquals("never any content: as it is at the cap, once drawn", REVEAL_CAP_MILLIS + 40 to REVEAL_CAP_MILLIS, shownAt(readyAt = null, frameTakes = 40))
        assertEquals("a busy page's frame is waited for past the cap", 1_250L to 400L, shownAt(readyAt = 400, frameTakes = 850))
        assertEquals("no frame: the backstop", REVEAL_BACKSTOP_MILLIS to 0L, shownAt(readyAt = 0, frameTakes = null))
    }

    @Test
    fun testLoadsOnlyAfterTheNodeIsReadyAndTheHostAnswers() {
        assertEquals("a probe can't count before the node is ready", AppLoadGate.Waiting, run(listOf(Event.Reached)))
        assertEquals(AppLoadGate.Probing, run(listOf(Event.NodeReady)))
        assertEquals("a node restart sends it back to waiting", AppLoadGate.Waiting, run(listOf(Event.NodeReady, Event.NodeNotReady, Event.Reached)))
        assertEquals(AppLoadGate.Ready, run(listOf(Event.NodeReady, Event.NodeNotReady, Event.NodeReady, Event.Reached)))
    }

    @Test
    fun testALoadedPageStaysThroughNodeRestarts() {
        assertEquals(AppLoadGate.Ready, run(listOf(Event.NodeNotReady, Event.GaveUp), from = AppLoadGate.Ready))
        assertEquals("a failed first navigation checks the path again", AppLoadGate.Waiting, run(listOf(Event.LoadFailed), from = AppLoadGate.Ready))
        assertEquals("Reload checks the path before reloading", AppLoadGate.Waiting, run(listOf(Event.Retry), from = AppLoadGate.Ready))
    }

    @Test
    fun testACopyStandsInFromAnyStateAndGoesLiveWhenTheComputerAnswers() {
        for (gate in listOf(AppLoadGate.Waiting, AppLoadGate.Probing, AppLoadGate.Offline, AppLoadGate.Unreachable, AppLoadGate.Ready)) {
            assertEquals(gate.name, AppLoadGate.Copy, run(listOf(Event.ShowCopy), from = gate))
        }
        assertEquals(
            "a copy stays through node restarts and the network coming and going", AppLoadGate.Copy,
            run(listOf(Event.NodeReady, Event.NodeNotReady, Event.GaveUp, Event.PhoneOffline, Event.PhoneOnline, Event.LoadFailed), from = AppLoadGate.Copy),
        )
        assertEquals(AppLoadGate.Ready, run(listOf(Event.Reached), from = AppLoadGate.Copy))
        assertEquals("a quiet retry answered", AppLoadGate.Ready, run(listOf(Event.Woke), from = AppLoadGate.Copy))
        assertEquals(AppLoadGate.Waiting, run(listOf(Event.Retry), from = AppLoadGate.Copy))
        assertEquals("copy", AppLoadGate.Copy.logDescription)
    }

    @Test
    fun testGivingUpWaitsForRetry() {
        val gaveUp = run(listOf(Event.NodeReady, Event.GaveUp))
        assertEquals(AppLoadGate.Unreachable, gaveUp)
        assertEquals("only Retry leaves it", gaveUp, run(listOf(Event.NodeReady, Event.Reached), from = gaveUp))
        assertEquals(AppLoadGate.Waiting, run(listOf(Event.Retry), from = gaveUp))
    }

    /** What every released connector, 1.0.0 to 1.0.6, sends for an app that isn't running. */
    @Test
    fun testTheConnectorsAppDownAnswer() {
        assertTrue(AppLoadGate.appIsDown(502, "unavailable"))
        assertTrue(AppLoadGate.appIsDown(502, " unavailable "))
        assertFalse("the app's own 502 is its page", AppLoadGate.appIsDown(502, null))
        assertFalse(AppLoadGate.appIsDown(503, "unavailable"))
        assertFalse(AppLoadGate.appIsDown(403, "not_invited"))
        CopyRules.assertNeutral(ConnectionCopy.notResponding("Coach", owner = null))
    }

    /** Whose computer isn't answering keeps the owner's name as they gave it, as every other line does. */
    @Test
    fun testTheCallsDialogKeepsTheOwnersNameAsGiven() {
        assertTrue(ConnectionCopy.callsDetail("Notes", "riley", offline = false).startsWith("riley’s computer isn’t answering"))
        assertTrue(ConnectionCopy.callsDetail("Notes", null, offline = false).startsWith("Your computer isn’t answering"))
    }

    @Test
    fun testAComputerListedOfflineOpensTheAppWhenItAnswers() {
        val gaveUp = run(listOf(Event.NodeReady, Event.GaveUp))
        assertEquals("a quiet retry answered", AppLoadGate.Ready, run(listOf(Event.Woke), from = gaveUp))
        assertEquals("only after giving up", AppLoadGate.Waiting, run(listOf(Event.Woke)))
        assertEquals(AppLoadGate.Probing, run(listOf(Event.NodeReady, Event.Woke)))
    }

    /** With no network the gate says so at once, and starts over when one comes. */
    @Test
    fun testAPhoneWithNoNetworkGivesUpAtOnceAndOpensOnceItHasOne() {
        assertEquals(AppLoadGate.Offline, run(listOf(Event.PhoneOffline)))
        assertEquals(AppLoadGate.Offline, run(listOf(Event.NodeReady, Event.PhoneOffline)))
        val offline = run(listOf(Event.PhoneOffline))
        assertEquals("nothing else leaves it", offline, run(listOf(Event.NodeReady, Event.Reached, Event.GaveUp, Event.Woke), from = offline))
        assertEquals("a network starts over", AppLoadGate.Waiting, run(listOf(Event.PhoneOnline), from = offline))
        assertEquals(AppLoadGate.Waiting, run(listOf(Event.Retry), from = offline))
        assertEquals("a loaded page stays", AppLoadGate.Ready, run(listOf(Event.PhoneOffline), from = AppLoadGate.Ready))
        assertEquals(AppLoadGate.Unreachable, run(listOf(Event.PhoneOffline, Event.PhoneOnline), from = AppLoadGate.Unreachable))
        assertEquals(AppLoadGate.Waiting, run(listOf(Event.PhoneOnline)))
        CopyRules.assertNeutral(ConnectionCopy.offline)
        CopyRules.assertNeutral(ConnectionCopy.offlineDetail)
    }

    /** The node's 30 seconds count only while it's busy, never while the owner signs in or approves. */
    @Test
    fun testTheNodeDeadlineCountsOnlyBusyTime() {
        val clock = TestTimeSource()
        val deadline = NodeDeadline(clock)
        assertEquals(30.seconds, deadline.left(NodeState.Starting))
        clock += 20.seconds
        assertEquals(10.seconds, deadline.left(NodeState.Connecting))
        // The gate waits on a sign-in for as long as it takes, then sees the node start.
        assertEquals(Duration.INFINITE, deadline.left(NodeState.NeedsLogin(URI("https://login.example.com/a/1"))))
        clock += 5.minutes
        assertEquals("the sign-in's time doesn't count", 30.seconds, deadline.left(NodeState.Starting))
        clock += 25.seconds
        assertEquals(5.seconds, deadline.left(NodeState.Connecting))
        deadline.left(NodeState.AwaitingApproval)
        clock += 2.minutes
        assertEquals("nor an approval's", 30.seconds, deadline.left(NodeState.Starting))
    }

    /** A stuck node's screen covers the page, as sign-in's and approval's do, and no waiting gets past it, so a look for the computer stops there. */
    @Test
    fun testALookForTheComputerStopsUnderTheNodesScreen() {
        assertEquals(LiveLook.Stop, AppLoadGate.liveLook(NodeState.Failed(ConnectionCopy.stuck), online = true))
        assertEquals(LiveLook.Stop, AppLoadGate.liveLook(NodeState.Failed(ConnectionCopy.stuck), online = false))
        assertEquals(LiveLook.Stop, AppLoadGate.liveLook(NodeState.AwaitingApproval, online = true))
        assertEquals("another failure starts again", LiveLook.Wait, AppLoadGate.liveLook(NodeState.Failed("Couldn't connect"), online = true))
        assertEquals(LiveLook.Probe, AppLoadGate.liveLook(NodeState.Ready, online = true))
    }

    @Test
    fun testACallThatMissedSaysSoOnlyOnceALookStillCantReachTheComputer() {
        val clock = TestTimeSource()
        val watch = CallWatch().missed(clock.markNow())
        assertTrue("the first miss starts a look", watch != null)
        clock += 1.seconds
        assertEquals("a look is already under way", null, watch!!.missed(clock.markNow()))
        assertFalse("a look right after the miss", watch.lookMissed().failing)
        clock += CallWatch.confirm - 1.seconds
        val failing = watch.copy(looking = true).lookMissed()
        assertTrue(failing.failing)
        assertFalse("Try again's look has its answer", failing.looking)
    }

    /** A miss within [CallWatch.confirm] of a call or look that reached the computer starts no look. */
    @Test
    fun testAMissRightAfterTheComputerAnsweredStartsNoLook() {
        val clock = TestTimeSource()
        val watch = CallWatch().reached(clock.markNow())
        clock += 1.seconds
        assertEquals("a second after the computer answered", null, watch.missed(clock.markNow()))
        clock += CallWatch.confirm - 1.seconds
        assertTrue(watch.missed(clock.markNow()) != null)
    }
}
