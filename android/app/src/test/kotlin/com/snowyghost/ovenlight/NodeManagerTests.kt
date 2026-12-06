package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val ownerSelf = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.tailabc123.ts.net.","OS":"android","Online":true,"UserID":1},"""
/** A node state with a login in it, which [NodeManager.hasNoLogin] reads. */
private const val savedLogin = """{"_machinekey":"bWs=","_profiles":"e30="}"""
private const val laptop = """"k1":{"HostName":"laptop","DNSName":"laptop.tailabc123.ts.net.","OS":"macOS","Online":true,"UserID":1}"""

/** An io dispatcher that, [holding], runs nothing: the core's next call never returns, until [release]. */
class WedgingDispatcher(private val running: CoroutineDispatcher) : CoroutineDispatcher() {
    var holding = false
    private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (holding) held += context to block else running.dispatch(context, block)
    }

    fun release() {
        holding = false
        held.forEach { (context, block) -> running.dispatch(context, block) }
        held.clear()
    }
}

// Android only: iOS doesn't unit test its managers, and the plan asks for these.
@OptIn(ExperimentalCoroutinesApi::class)
class NodeManagerTests {
    @get:Rule
    val temp = TemporaryFolder()
    private val folder: File get() = temp.root

    private fun TestScope.manager(
        clients: FakeClients,
        preferences: KeyValueStore = MemoryStore(),
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): NodeManager = NodeManager(
        clients, preferences, MembershipStore(File(folder, "Ovenlight").apply { mkdirs() }), File(folder, "tailscale"),
        backgroundScope, io, { testScheduler.currentTime }, {},
    )

    /**
     * An owner node at NeedsLogin with no sign-in page asks for one at the tenth poll, then at
     * twice the count each time: one ask that fails would otherwise leave it with no page until a
     * restart, and one whose page is slow to come isn't asked over.
     */
    @Test
    fun testAnOwnerNodeWithNoSignInPageAsksAgainEveryTenPolls() {
        assertEquals(listOf(10, 20, 40, 80), (0..100).filter { MembershipNode.asksForSignInPage(atPoll = it) })
    }

    /** A close that never returns holds up no caller and says so. No second node opens; the start asked meanwhile runs if the close ever ends. */
    @Test
    fun testAWedgedCloseBlocksNoCallerAndOpensNoSecondNode() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()
        val first = clients.nodes.single()

        // In the background scope, which a test doesn't wait for: these are NonCancellable, so on a
        // wedge they'd outlive the test's own timeout and hang the run instead of failing it.
        io.holding = true
        val stopping = backgroundScope.launch { nodes.owner.stop() }
        advanceTimeBy(20_100)
        assertTrue("the stop holds up its caller only so long", stopping.isCompleted)
        assertEquals(NodeState.Failed(ConnectionCopy.stuck), nodes.owner.state.value)
        assertFalse("Settings offers no Reconnect", nodes.owner.state.value.isOff)
        assertFalse(nodes.owner.isRunning)
        val restarting = backgroundScope.launch { nodes.owner.restart() }
        runCurrent()
        assertTrue("Try Again queues nothing", restarting.isCompleted)
        val starting = backgroundScope.launch { nodes.owner.start() }
        advanceTimeBy(20_100)
        assertTrue("the start holds up its caller only so long", starting.isCompleted)
        assertFalse(first.closed)
        assertEquals("no second node over the directory", 1, clients.nodes.size)

        io.release()
        advanceTimeBy(100)
        assertTrue(first.closed)
        assertEquals("the start waited for the close, then ran", 2, clients.nodes.size)
        assertTrue(nodes.owner.isRunning)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
    }

    /**
     * Try again's restart of a node no computer has answered, over a close that never returns: the
     * node says it's stuck after the step limit, as Reconnect's restart does, and a tap after queues
     * nothing over it. The restart's start runs if the close ever ends.
     */
    @Test
    fun testTryAgainOverAWedgedCloseSaysStuckAndQueuesNothing() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()
        advanceTimeBy(1_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)

        io.holding = true
        val host = "recipes.e2e.ts.net"
        nodes.owner.restartIfUnheard(host)
        nodes.owner.restartIfUnheard(host)
        advanceTimeBy(20_100)
        assertEquals(NodeState.Failed(ConnectionCopy.stuck), nodes.owner.state.value)
        nodes.owner.restartIfUnheard(host)
        advanceTimeBy(1_000)
        assertFalse(clients.nodes.single().closed)

        io.release()
        advanceTimeBy(100)
        assertTrue(clients.nodes.first().closed)
        assertEquals("one restart, and nothing queued over it", 2, clients.nodes.size)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
    }

    /** A stop forgets which computers answered: Try again restarts the node after it, though its app's computer answered the one before. */
    @Test
    fun testAStopForgetsWhichComputersAnswered() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()
        advanceTimeBy(1_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val host = "recipes.e2e.ts.net"
        nodes.owner.answered(host)
        assertFalse("Try again restarted a node its app's computer had answered", nodes.owner.restartIfUnheard(host))
        nodes.owner.stop()
        nodes.owner.start()
        advanceTimeBy(1_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertTrue("the node after a stop kept the computers that answered the one before", nodes.owner.restartIfUnheard(host))
        advanceTimeBy(1_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
    }

    /** A start past the usual limit keeps its caller as long as that caller said, as a join does, and leaves no word that it was stuck once it ends. */
    @Test
    fun testACallerWithItsOwnLimitWaitsOutASlowStep() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)

        io.holding = true
        val starting = backgroundScope.launch { nodes.owner.start(withinMillis = 45_000) }
        advanceTimeBy(30_000)
        assertFalse("the caller goes on waiting", starting.isCompleted)
        assertTrue(nodes.owner.state.value.isStuck)

        io.release()
        advanceTimeBy(100)
        assertTrue(starting.isCompleted)
        assertTrue(nodes.owner.isRunning)
        assertFalse(nodes.owner.state.value.isStuck)

        io.holding = true
        backgroundScope.launch { nodes.owner.stop() }
        advanceTimeBy(20_100)
        assertTrue(nodes.owner.state.value.isStuck)
        io.release()
        advanceTimeBy(100)
        assertEquals("no word of it outlives the step", NodeState.Idle, nodes.owner.state.value)
    }

    /**
     * A Sign Out over a close that never returns keeps the state and its mark, which make the next
     * launch log out and delete. It never deletes under a node still open, and finishes if the close ends.
     */
    @Test
    fun testASignOutWaitsForAWedgedCloseToDeleteTheState() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, preferences, io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        val state = nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }
        File(state, "tailscaled.state").writeText(savedLogin)
        nodes.enableOwner()
        advanceTimeBy(100)

        io.holding = true
        backgroundScope.launch { nodes.owner.stop() }
        runCurrent()
        val signOut = backgroundScope.launch { nodes.disableOwner() }
        advanceTimeBy(60_000)
        assertFalse("the Sign Out goes on till the close ends", signOut.isCompleted)
        assertTrue(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        assertTrue(state.exists())

        io.release()
        signOut.join()
        assertTrue("logged out by the node made for it", clients.nodes.last().loggedOut)
        assertFalse(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        assertFalse(state.exists())
    }

    /** A logout whose own close never returns keeps the state until the close ends: it never deletes under a node still open. */
    @Test
    fun testALogoutWaitsForAWedgedCloseToDeleteTheState() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()
        val state = nodes.stateDirectory(Membership.ownerID)
        assertTrue(state.exists())

        clients.onLogout = { io.holding = true }
        val forgetting = backgroundScope.launch { nodes.owner.logOutAndForget() }
        advanceTimeBy(60_000)
        assertFalse(forgetting.isCompleted)
        assertTrue("logged out, and the close goes on", clients.nodes.single().loggedOut && !clients.nodes.single().closed)
        assertTrue("deleted under a node still open", state.exists())

        io.release()
        forgetting.join()
        assertTrue(clients.nodes.single().closed)
        assertFalse("no word of it outlives the step", nodes.owner.state.value.isStuck)
        assertFalse("its state goes once the close ends", state.exists())
    }

    /** As on the iPhone: a logout's one step can start the node, log it out and close it, so a close that takes a step's time doesn't say it's stuck. */
    @Test
    fun testALogoutWhoseCloseTakesAStepIsntStuck() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()
        val state = nodes.stateDirectory(Membership.ownerID)

        clients.onLogout = { io.holding = true }
        val forgetting = backgroundScope.launch { nodes.owner.logOutAndForget() }
        advanceTimeBy(30_000)
        assertFalse("the logout said it was stuck", nodes.owner.state.value.isStuck)
        io.release()
        forgetting.join()
        assertFalse(nodes.owner.state.value.isStuck)
        assertFalse(state.exists())
    }

    /**
     * As on the iPhone: a logout's wait for it to be stuck runs on its step's own clock, which
     * starts once the step ahead of it ends. One that ends within its limit, though past it from
     * the call, isn't stuck.
     */
    @Test
    fun testALogoutBehindASlowStepIsStuckOnlyByItsOwnClock() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)

        // A start that takes 15 of its 20 seconds, and a logout behind it that takes 35 of its 45.
        io.holding = true
        backgroundScope.launch { nodes.owner.start() }
        runCurrent()
        backgroundScope.launch {
            delay(15_000)
            clients.onLogout = { io.holding = true }
            io.release()
            delay(35_000)
            io.release()
        }
        val ended = backgroundScope.async { nodes.owner.logOutAndForget(untilStuck = true) }
        advanceTimeBy(46_000)
        assertFalse("stuck by a clock that began before its step", ended.isCompleted)
        assertFalse(nodes.owner.state.value.isStuck)
        advanceTimeBy(5_000)
        assertTrue("the logout said it was stuck", ended.isCompleted && ended.await())
        assertFalse(nodes.owner.state.value.isStuck)
    }

    /** Closing a node ends the wait for it, in whatever words, which isn't the invite's failure: a join goes on to the next node. */
    @Test
    fun testAStopEndsAWaitForUpAsCanceled() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()

        io.holding = true
        clients.upError = "tsnet.Up: context canceled"
        val waiting = backgroundScope.async { nodes.owner.waitUntilUp(20_000) }
        runCurrent()
        backgroundScope.launch { nodes.owner.stop() }
        runCurrent()
        io.release()
        assertEquals(JoinError.Canceled, JoinError(upMessage = waiting.await()!!))
    }

    /** A second tap of Reconnect, with a restart still closing the node, adds nothing to it and waits for nothing. */
    @Test
    fun testAReconnectTappedTwiceRestartsOnce() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()

        io.holding = true
        val first = backgroundScope.launch { nodes.restart() }
        runCurrent()
        nodes.restart()
        io.release()
        first.join()
        assertEquals("the node replaced once", 2, clients.nodes.size)
        assertTrue(clients.nodes.first().closed)
        assertFalse(clients.nodes.last().closed)
    }

    /**
     * A wait begun between a stop's call and its step, on the node about to close, is still a
     * replacement. The step runs at the call unless another holds its turn, here a logout.
     */
    @Test
    fun testAWaitBegunAsAStopRunsIsCanceledToo() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.owner.start()

        io.holding = true
        backgroundScope.launch { nodes.owner.logOutAndForget() }
        runCurrent()
        backgroundScope.launch { nodes.owner.stop() }
        runCurrent()
        assertTrue("the stop waits its turn, on the node still open", nodes.owner.isRunning)
        clients.upError = "node closed"
        val waiting = backgroundScope.async { nodes.owner.waitUntilUp(2_000) }
        runCurrent()
        io.release()
        assertEquals(JoinError.Canceled, JoinError(upMessage = waiting.await()!!))
    }

    @Test
    fun testTheOwnerSignsInThenFindsTheAppsOnTheirComputers() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/abc")
        nodes.enableOwner()
        advanceTimeBy(1_500)
        assertEquals(NodeState.NeedsLogin(URI("https://login.tailscale.com/a/abc")), nodes.owner.state.value)
        assertTrue(nodes.ownerHasNoAccount)

        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] =
            FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals(listOf("laptop.tailabc123.ts.net"), nodes.owner.discovered.value.map { it.host })
        assertEquals("pixel-ab12", nodes.deviceName)
        assertFalse(nodes.ownerHasNoAccount)
        assertTrue("its own requests go on the owner's node key", clients.fetched.all { it.first == "node-owner" })
    }

    @Test
    fun testSigningOutRemovesTheAppsFoundOnYourComputers() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val deleted = mutableListOf<UUID>()
        val webData = object : AppRegistry.WebData {
            override fun discard(app: UUID) {}
            override suspend fun clear(store: UUID) {}
            override suspend fun delete(store: UUID) {
                deleted += store
            }
            override suspend fun stores() = emptyList<UUID>()
        }
        val registry = AppRegistry(File(folder, "apps"), session = { null }, webData = webData, iconPNG = { null }, scope = backgroundScope)
        // As the app model wires them.
        backgroundScope.launch { nodes.owner.discovered.collect { registry.mergeDiscovered(it) } }
        nodes.onOwnerForgotten = registry::removeDiscovered
        val handAdded = registry.add(URI("https://notes.tailabc123.ts.net/"))
        val shared = registry.addShared("Echo Board", "echo-board.taildef456.ts.net", "echo-board", "m1", "Riley")!!
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] =
            FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        val found = registry.apps.single { it.discovered }
        assertEquals("Recipe Box", found.name)

        // A look for new apps is under way as the owner signs out.
        val held = CompletableDeferred<Unit>()
        clients.beforeAnswer = { held.await() }
        val late = launch { nodes.owner.rediscover() }
        runCurrent()
        preferences.putString(NodeManager.HOST_NAME_KEY, "old-device-name")
        nodes.disableOwner()
        assertNull("the next sign-in picks a new device name", preferences.getString(NodeManager.HOST_NAME_KEY))
        held.complete(Unit)
        late.join()
        runCurrent()
        assertEquals("what it found doesn't bring the app back", listOf(handAdded.id, shared.id), registry.apps.map { it.id })
        assertEquals(listOf(found.dataStoreID), deleted)

        clients.beforeAnswer = {}
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals("signing in again finds it", listOf("Recipe Box"), registry.apps.filter { it.discovered }.map { it.name })
    }

    /**
     * As on the iPhone: Use My Own Computers tapped while a Sign Out tells the computers to forget
     * this phone waits for the Sign Out's end, a force quit then still finishes it, and the launch
     * that does turns the tap on. Android reads the mark as it launches, before anything can be
     * tapped (OvenlightApp), so the iPhone's tap ahead of that launch's Sign Out has no twin here.
     */
    @Test
    fun testATapWhileASignOutTellsTheComputersWaitsForItsEnd() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        val keys = listOf(NodeManager.OWNER_ENABLED_KEY, NodeManager.SIGN_OUT_PENDING_KEY, NodeManager.ENABLE_AFTER_SIGN_OUT_KEY)
        var atTap: List<Boolean>? = null
        nodes.onOwnerSigningOut = {
            nodes.enableOwner()
            atTap = keys.map(preferences::getBoolean)
        }
        nodes.disableOwner()
        assertEquals("a force quit now would bring back the old login, lose the Sign Out or lose the tap", listOf(false, true, true), atTap)
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerEnabled.value)
        assertTrue("the end of the Sign Out saves the tap", preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        assertTrue("the node the tap asked for runs", nodes.owner.isRunning)
        nodes.onOwnerSigningOut = {}
        nodes.disableOwner()

        // The force quit, and the launch after it.
        keys.zip(atTap!!).forEach { (key, value) -> if (value) preferences.putBoolean(key, true) else preferences.remove(key) }
        var forgotten = 0
        nodes.onOwnerForgotten = { forgotten += 1 }
        nodes.finishSignOut()
        advanceTimeBy(2_500)
        assertEquals("the launch didn't finish the Sign Out", 1, forgotten)
        assertTrue("the tap was lost", nodes.ownerEnabled.value)
        assertTrue(preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        nodes.onOwnerForgotten = {}
        nodes.disableOwner()
        assertFalse(nodes.ownerEnabled.value)
    }

    /**
     * Use My Own Computers tapped while a Sign Out waits on the owner's computers saves its
     * wish and starts nothing: the Sign Out's end starts the node afresh, as the iPhone's does.
     */
    @Test
    fun testATapDuringASignOutEndsWithTheOwnersNodeStarted() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)

        nodes.onOwnerSigningOut = { nodes.enableOwner() }
        nodes.disableOwner()
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerEnabled.value)
        assertEquals("the node that logged out, and a new one", 2, clients.nodes.size)
        assertTrue(clients.nodes.first().loggedOut)
        assertFalse(clients.nodes.last().closed)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
    }

    /**
     * Use a different account, from the approval wait: a Sign Out with owner mode kept on through
     * it, so the Connect card comes back, not the welcome screen, and the owner's node starts
     * afresh for the new sign-in.
     */
    @Test
    fun testUsingADifferentAccountSignsOutAndKeepsYourComputersOn() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)

        var during: Triple<Boolean, Boolean, Boolean>? = null
        nodes.onOwnerForgotten = {
            during = Triple(nodes.ownerEnabled.value, preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY), nodes.ownerSignOutPending)
        }
        nodes.useDifferentAccount()
        advanceTimeBy(2_500)
        assertEquals("the welcome screen showed during the Sign Out", true, during?.first)
        assertEquals("a force quit now would bring back the old login", false, during?.second)
        assertEquals(true, during?.third)
        assertTrue(nodes.ownerEnabled.value)
        assertTrue("the end of the Sign Out saves owner mode", preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(nodes.ownerSignOutPending)
        assertEquals("the node that logged out, and a new one", 2, clients.nodes.size)
        assertTrue(clients.nodes.first().loggedOut)
        assertFalse(clients.nodes.last().closed)
    }

    /**
     * As on the iPhone: a Sign Out marks itself pending until its end, and the next launch
     * finishes one the process died during, logging out the saved login first so the device
     * doesn't stay listed on the owner's tailnet. Without the mark or a saved login, a launch leaves everything.
     */
    @Test
    fun testASignOutCutShortFinishesAtLaunch() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val registry = offlineRegistry(File(folder, "apps"))
        nodes.onOwnerForgotten = registry::removeDiscovered
        // What the process left dying during a Sign Out: owner mode off, the mark, the node's
        // saved login and the apps found still there, and one removed by hand still dismissed.
        val found = listOf(
            DiscoveredApp("recipe-box.tailabc123.ts.net", OvenlightManifest(name = "Recipe Box", version = 1)),
            DiscoveredApp("notes.tailabc123.ts.net", OvenlightManifest(name = "Notes", version = 1)),
        )
        registry.mergeDiscovered(found)
        registry.remove(registry.apps.single { it.name == "Notes" }.id)
        nodes.finishSignOut()
        assertEquals("without the mark or a saved login, nothing goes", 1, registry.apps.size)
        assertTrue(clients.nodes.isEmpty())

        val state = nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }
        File(state, "tailscaled.state").writeText(savedLogin)
        clients.status[Membership.ownerID] = status("Running")
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        nodes.finishSignOut()
        val made = clients.nodes.single()
        assertTrue("the saved login logs out", made.loggedOut)
        assertTrue(made.closed)
        assertFalse("its login doesn't come back", state.exists())
        assertFalse("the Sign Out is over", preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        assertEquals(emptyList<WebApp>(), registry.apps)
        registry.mergeDiscovered(found)
        assertEquals("signing in again finds them all", listOf("Recipe Box", "Notes"), registry.apps.map { it.name })

        // Owner mode on without the mark is no Sign Out, though the node's state is there.
        nodes.enableOwner()
        state.mkdirs()
        nodes.finishSignOut()
        assertEquals("with owner mode on and no mark, nothing goes", 2, registry.apps.size)
        assertTrue(state.exists())
    }

    /**
     * Android only: owner mode and the mark on disk together, with no tap saved, come of nothing
     * the person did: the launch finishes the Sign Out and leaves owner mode off.
     */
    @Test
    fun testASignOutMarkedWithOwnerModeOnFinishesWithOwnerModeOff() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        preferences.putBoolean(NodeManager.OWNER_ENABLED_KEY, true)
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        val nodes = manager(clients, preferences)
        assertTrue(nodes.ownerEnabled.value)
        val state = nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }
        File(state, "tailscaled.state").writeText(savedLogin)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        var forgotten = 0
        nodes.onOwnerForgotten = { forgotten += 1 }

        nodes.finishSignOut()
        advanceTimeBy(2_500)
        assertEquals("the Sign Out wasn't finished", 1, forgotten)
        assertTrue("the saved login logs out", clients.nodes.first().loggedOut)
        assertFalse("no node starts for a tap nobody made", nodes.owner.isRunning)
        assertFalse(nodes.ownerEnabled.value)
        assertFalse(preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
    }

    /** Android only: Use My Own Computers tapped while the node logs out starts nothing then: the node starts at the Sign Out's end, under a name made after the old one went. */
    @Test
    fun testATapDuringTheLogoutStartsTheNodeAfterTheOldNameGoes() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        val old = preferences.getString(NodeManager.HOST_NAME_KEY)
        assertNotNull(old)
        clients.onLogout = { nodes.enableOwner() }
        nodes.disableOwner()
        advanceTimeBy(2_500)
        val new = preferences.getString(NodeManager.HOST_NAME_KEY)
        assertNotNull("the node didn't start afresh", new)
        assertNotEquals("the node started under the old name", old, new)
        assertTrue(nodes.ownerEnabled.value)
    }

    /**
     * Android only: a return to the front while the node logs out, after Use My Own Computers
     * was tapped, starts nothing then: the node starts at the Sign Out's end, under a name made
     * after the old one went.
     */
    @Test
    fun testAReturnToTheFrontDuringASignOutWaitsForIt() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        val old = preferences.getString(NodeManager.HOST_NAME_KEY)
        assertNotNull(old)
        clients.onLogout = {
            nodes.enableOwner()
            // As didBecomeActive starts it, with owner mode on.
            launch { nodes.owner.start() }
        }
        nodes.disableOwner()
        advanceTimeBy(2_500)
        assertTrue(nodes.owner.isRunning)
        assertNotEquals("the node started under the old name", old, clients.hostNames.last())
        assertEquals("the node's name isn't kept for its next start", preferences.getString(NodeManager.HOST_NAME_KEY), clients.hostNames.last())
    }

    /**
     * Android only: a second Sign Out, made while the first runs after a tap on Use My Own
     * Computers, joins it, so its mark stays until the one pass ends and a tap after leaves
     * owner mode and the node agreeing.
     */
    @Test
    fun testASecondSignOutDuringOneJoinsIt() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        var second: Job? = null
        clients.onLogout = {
            if (second == null) {
                nodes.enableOwner()
                second = launch { nodes.disableOwner() }
            }
        }
        val marks = mutableListOf<Boolean>()
        var tap: Job? = null
        nodes.onOwnerForgotten = {
            marks += nodes.ownerSignOutPending
            // Use My Own Computers tapped once the first pass ends.
            if (tap == null) tap = launch { nodes.enableOwner() }
        }
        nodes.disableOwner()
        second!!.join()
        tap!!.join()
        advanceTimeBy(2_500)
        assertEquals("the second Sign Out ran a pass of its own", listOf(true), marks)
        assertFalse(nodes.ownerSignOutPending)
        assertTrue(nodes.ownerEnabled.value)
        assertTrue(preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertTrue("owner mode is on with no node", nodes.owner.isRunning)
    }

    /**
     * Android only: 1.0.0 never wrote the mark, so owner mode off with the node's saved login
     * still on disk is a Sign Out it died during, which the update finishes as 1.0.0's next launch would have.
     */
    @Test
    fun testASignOutCutShortUnder100FinishesAfterTheUpgrade() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val registry = offlineRegistry(File(folder, "apps"))
        nodes.onOwnerForgotten = registry::removeDiscovered
        registry.mergeDiscovered(listOf(DiscoveredApp("recipe-box.tailabc123.ts.net", OvenlightManifest(name = "Recipe Box", version = 1))))
        preferences.putString(NodeManager.OWNER_SUFFIX_KEY, "tailabc123.ts.net")
        val state = nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }
        File(state, "tailscaled.state").writeText(savedLogin)
        clients.status[Membership.ownerID] = status("Running")
        var marked = false
        clients.onLogout = { marked = preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY) }

        nodes.finishSignOut()
        assertTrue("the saved login logs out", clients.nodes.single().loggedOut)
        assertTrue("marked while it runs, so a force quit finishes it at the next launch", marked)
        assertFalse("the Sign Out is over", preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        assertFalse("its login doesn't come back", state.exists())
        assertEquals(emptyList<WebApp>(), registry.apps)
        assertNull("the owner's tailnet is forgotten", preferences.getString(NodeManager.OWNER_SUFFIX_KEY))
    }

    /**
     * As on the iPhone: a Sign Out before 1.1.0 left the owner's name behind with no node state,
     * which the launch has nothing to finish for. Use My Own Computers then starts the owner's
     * node under a new name, so the next sign-in doesn't show up as the device it was before.
     */
    @Test
    fun testATapAfterAnOldSignOutStartsTheOwnersNodeUnderANewName() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        preferences.putString(NodeManager.HOST_NAME_KEY, "old-device-name")

        nodes.finishSignOut()
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertTrue(nodes.owner.isRunning)
        assertNotEquals("the node started under the old name", "old-device-name", clients.hostNames.single())
        assertEquals("the new name is kept for its next start", preferences.getString(NodeManager.HOST_NAME_KEY), clients.hostNames.single())
    }

    /**
     * A node started only to log out takes no traffic: it doesn't poll, so no look or hook runs
     * for a device that is leaving.
     */
    @Test
    fun testTheNodeStartedOnlyToLogOutDoesntPoll() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        val state = nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }
        File(state, "tailscaled.state").writeText(savedLogin)
        assertFalse(nodes.owner.isRunning)

        nodes.owner.logOutAndForget()
        advanceTimeBy(5_000)
        assertTrue("the logout was sent by a node that was started", clients.nodes.single().loggedOut)
        assertEquals("from its saved state, without polling", 0, clients.statusReads)
        assertFalse(nodes.owner.isRunning)
        assertFalse("its state goes", state.exists())
    }

    /** A stop that lands while the node is being made only to log out still gets it logged out: the stop closes it afterwards. */
    @Test
    fun testAStopDuringALogOutsStartStillLogsOut() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        val state = nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }
        File(state, "tailscaled.state").writeText(savedLogin)
        clients.onStart = { launch { nodes.owner.stop() } }

        nodes.owner.logOutAndForget()
        advanceTimeBy(5_000)
        val made = clients.nodes.single()
        assertTrue("logged out before its state went", made.loggedOut)
        assertTrue(made.closed)
        assertFalse(nodes.owner.isRunning)
        assertFalse("its state goes", state.exists())
    }

    /**
     * Use My Own Computers tapped while launch finishes a Sign Out, as its saved login logs out or
     * as what it found goes: the owner's node starts once the forget is done, as after a Sign Out.
     */
    @Test
    fun testTurningOnYourComputersDuringALaunchSignOutStartsTheOwnersNode() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)

        // The tap as the node made from the saved login starts, to log it out.
        File(nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }, "tailscaled.state").writeText(savedLogin)
        clients.onStart = {
            clients.onStart = {}
            nodes.enableOwner()
        }
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        nodes.finishSignOut()
        advanceTimeBy(2_500)
        assertTrue(clients.nodes.first().loggedOut)
        assertTrue("the node the tap asked for runs", nodes.owner.isRunning)
        assertFalse(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        nodes.disableOwner()

        // The tap as the apps found go, with no saved login left.
        nodes.onOwnerForgotten = {
            nodes.enableOwner()
            assertFalse("a force quit now would bring back the old login", preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
            assertTrue(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
            delay(1_000)
        }
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        nodes.finishSignOut()
        advanceTimeBy(2_500)
        assertTrue("the node the tap asked for runs", nodes.owner.isRunning)
        assertTrue("the end of the Sign Out saves the tap", preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
    }

    /**
     * Use My Own Computers tapped during a Sign Out that a force quit cut short: the launch
     * that finishes the Sign Out turns it on, so the tap isn't lost.
     */
    @Test
    fun testATapDuringASignOutAForceQuitCutShortIsKept() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        var tapped: Boolean? = null
        nodes.onOwnerForgotten = {
            nodes.enableOwner()
            tapped = preferences.getBoolean(NodeManager.ENABLE_AFTER_SIGN_OUT_KEY)
        }
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        nodes.finishSignOut()
        assertEquals("the tap is saved for the launch that finishes the Sign Out", true, tapped)
        advanceTimeBy(2_500)
        nodes.onOwnerForgotten = {}
        nodes.disableOwner()

        // A force quit then, and the launch after it.
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        preferences.putBoolean(NodeManager.ENABLE_AFTER_SIGN_OUT_KEY, true)
        nodes.finishSignOut()
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerEnabled.value)
        assertTrue("the tap is kept", preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.getBoolean(NodeManager.ENABLE_AFTER_SIGN_OUT_KEY))
        assertTrue("its node runs", nodes.owner.isRunning)
        nodes.disableOwner()
        assertFalse(nodes.ownerEnabled.value)
    }

    /**
     * A tap during a Sign Out, then a force quit between the end's last two writes: the mark goes
     * first, so the launch after finds the switch on and no Sign Out to finish, and with no
     * sign-in saved since, owner mode off and the switch with it, as at any launch.
     */
    @Test
    fun testATapDuringASignOutThenAForceQuitAtItsEndLeavesTheWelcome() = runTest {
        val clients = FakeClients()
        val preferences = DyingStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        nodes.onOwnerSigningOut = {
            nodes.enableOwner()
            preferences.dying = true
        }
        assertTrue("cut short", runCatching { nodes.disableOwner() }.exceptionOrNull() is ForceQuit)

        // The launch after it.
        val relaunched = FakeClients().apply { status[Membership.ownerID] = status("Running", self = ownerSelf) }
        val after = manager(relaunched, preferences.saved)
        after.finishSignOut()
        assertFalse("nothing signed in", after.ownerEnabled.value)
        assertFalse(preferences.saved.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.saved.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
    }

    /** Settings a force quit cuts short: once [dying], the second of a Sign Out end's last two writes never lands. */
    private class DyingStore(val saved: MemoryStore = MemoryStore()) : KeyValueStore by saved {
        var dying = false
        private var landed = 0

        override fun remove(key: String) {
            if (dying && key in setOf(NodeManager.SIGN_OUT_PENDING_KEY, NodeManager.ENABLE_AFTER_SIGN_OUT_KEY) && landed++ == 1) throw ForceQuit()
            saved.remove(key)
        }
    }

    private class ForceQuit : RuntimeException()

    /**
     * A Sign Out's mark is on disk before its cleanup goes on: a process that dies before the
     * store's background writes land still finishes it at the next launch.
     */
    @Test
    fun testASignOutSurvivesADeathBeforeTheStoreWrites() = runTest {
        val clients = FakeClients()
        val preferences = QueuedStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        preferences.flush()
        nodes.onOwnerSigningOut = { throw ForceQuit() }
        assertTrue("cut short", runCatching { nodes.disableOwner() }.exceptionOrNull() is ForceQuit)

        // The launch after it, with only what reached the disk.
        val relaunched = FakeClients().apply { status[Membership.ownerID] = status("Running", self = ownerSelf) }
        val after = manager(relaunched, preferences.saved)
        after.finishSignOut()
        assertFalse("the old login doesn't come back", after.ownerEnabled.value)
        assertFalse(preferences.saved.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse(preferences.saved.getBoolean(NodeManager.SIGN_OUT_PENDING_KEY))
        assertFalse(after.stateDirectory(Membership.ownerID).exists())
    }

    /** Settings written as SharedPreferences' apply does: read back at once, [saved] only at a [flush]. */
    private class QueuedStore(val saved: MemoryStore = MemoryStore()) : KeyValueStore {
        private val memory = MemoryStore()
        private val queued = mutableListOf<(KeyValueStore) -> Unit>()

        private fun write(change: (KeyValueStore) -> Unit) {
            change(memory)
            queued += change
        }

        override fun getInt(key: String, default: Int) = memory.getInt(key, default)
        override fun getString(key: String) = memory.getString(key)
        override fun getBoolean(key: String) = memory.getBoolean(key)
        override fun putInt(key: String, value: Int) = write { it.putInt(key, value) }
        override fun putString(key: String, value: String) = write { it.putString(key, value) }
        override fun putBoolean(key: String, value: Boolean) = write { it.putBoolean(key, value) }
        override fun remove(key: String) = write { it.remove(key) }
        override fun flush() {
            queued.forEach { it(saved) }
            queued.clear()
        }
    }

    /** A Sign Out after the owner's node closed, as a minute after Ovenlight leaves, logs out its saved login, and offline still forgets it. */
    @Test
    fun testSigningOutWithTheNodeClosedLogsOutItsSavedLogin() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.enableOwner()
        advanceTimeBy(1_500)
        File(nodes.stateDirectory(Membership.ownerID), "tailscaled.state").writeText(savedLogin)
        nodes.closeAll()
        assertFalse(nodes.owner.isRunning)

        nodes.disableOwner()
        assertEquals(2, clients.nodes.size)
        assertTrue("the node made from its saved state logs out", clients.nodes[1].loggedOut)
        assertTrue(clients.nodes[1].closed)
        assertFalse(nodes.stateDirectory(Membership.ownerID).exists())

        // Offline, the logout fails once its 5 s are up, and the state goes all the same.
        nodes.enableOwner()
        advanceTimeBy(1_500)
        File(nodes.stateDirectory(Membership.ownerID), "tailscaled.state").writeText(savedLogin)
        nodes.closeAll()
        clients.logoutError = "context deadline exceeded"
        nodes.disableOwner()
        assertEquals(4, clients.nodes.size)
        assertTrue(clients.nodes[3].closed)
        assertFalse(nodes.stateDirectory(Membership.ownerID).exists())
    }

    /** A Leave while the guest's node isn't running logs out its saved login, so the phone doesn't stay listed on the inviter's tailnet. */
    @Test
    fun testLeavingWithTheNodeClosedLogsOutItsSavedLogin() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        nodes.memberships.upsert(membership)
        clients.status[membership.id] = status("Running")
        val directory = nodes.stateDirectory(membership.id).apply { mkdirs() }
        File(directory, "tailscaled.state").writeText(savedLogin)

        nodes.removeGuest(membership.id)
        val made = clients.nodes.single { it.id == membership.id }
        assertTrue("logged out from its saved state", made.loggedOut)
        assertTrue(made.closed)
        assertFalse(directory.exists())
        assertNull(nodes.memberships[membership.id])
    }

    @Test
    fun testAClosedNodeIsNeverStartedAgain() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("NeedsLogin")
        nodes.enableOwner()
        advanceTimeBy(100)
        nodes.restart()
        runCurrent()
        assertEquals(2, clients.nodes.size)
        assertTrue(clients.nodes[0].closed)
        assertFalse(clients.nodes[1].closed)
        nodes.closeAll()
        assertTrue(clients.nodes[1].closed)
        assertFalse(nodes.owner.isRunning)
    }

    @Test
    fun testANodeThatFailsToStartIsClosedSoTheNextStartWorks() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("NeedsLogin")
        clients.startError = "tsnet: listen failed"
        nodes.owner.start()
        assertTrue("the core lets go of it", clients.nodes.single().closed)
        assertFalse(nodes.owner.isRunning)
        assertTrue(nodes.owner.state.value is NodeState.Failed)

        clients.startError = null
        nodes.restart()
        assertEquals(2, clients.nodes.size)
        assertTrue(nodes.owner.isRunning)
    }

    @Test
    fun testACanceledCallerStillFinishesTheStart() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("NeedsLogin")
        lateinit var caller: Job
        // The screen that asked goes away while the core is starting the node.
        clients.onStart = { caller.cancel() }
        caller = launch { nodes.owner.start() }
        caller.join()
        assertTrue(caller.isCancelled)
        assertTrue("the started node is kept, not left open in the core", nodes.owner.isRunning)

        clients.onStart = {}
        // Under way (waiting on the core to close the node) when its caller goes.
        caller = launch(start = CoroutineStart.UNDISPATCHED) { nodes.owner.stop() }
        caller.cancel()
        caller.join()
        nodes.owner.start()
        assertEquals("a stop that was asked for still closes, and the next start makes a node", 2, clients.nodes.size)
    }

    /** Android only: the polls themselves, which [testAnOwnerNodeWithNoSignInPageAsksAgainEveryTenPolls] counts. */
    @Test
    fun testAnOwnerWithNoPageAsksForOneEveryTenPolls() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        // A saved key that expired, and no page ever comes, as when an ask fails.
        clients.onStatus = { clients.status[Membership.ownerID] = """{"BackendState":"NeedsLogin","AuthURL":"","HaveNodeKey":true}""" }
        nodes.enableOwner()
        // Polls come every second, from the first at 0: the tenth is at 9 s, the twentieth at 19 s.
        advanceTimeBy(8_500)
        assertEquals(0, clients.loginRequests)
        advanceTimeBy(1_000)
        assertEquals(1, clients.loginRequests)
        advanceTimeBy(9_000)
        assertEquals("not before the twentieth", 1, clients.loginRequests)
        advanceTimeBy(1_000)
        assertEquals("and again at it", 2, clients.loginRequests)
        advanceTimeBy(19_000)
        assertEquals("then not before the fortieth", 2, clients.loginRequests)
        advanceTimeBy(1_000)
        assertEquals(3, clients.loginRequests)
    }

    /**
     * Only an owner node with a saved key and no page since NeedsLogin began asks for a sign-in
     * page: once one showed, its URL gone is control's yes before the netmap. The fake's ask
     * logs in afresh there, as ipnlocal does, which would drop that yes.
     */
    @Test
    fun testOnlyANodeWithAKeyAsksForASignInPage() = runTest {
        for ((key, pageFirst, asks) in listOf(Triple(true, false, 1), Triple(false, false, 0), Triple(true, true, 0), Triple(false, true, 0))) {
            val clients = FakeClients()
            val nodes = manager(clients)
            val name = "key: $key, page first: $pageFirst"
            if (pageFirst) {
                clients.status[Membership.ownerID] = """{"BackendState":"NeedsLogin","AuthURL":"$signInPage","HaveNodeKey":$key}"""
                nodes.enableOwner()
                advanceTimeBy(2_500)
            } else {
                nodes.enableOwner()
            }
            clients.status[Membership.ownerID] = """{"BackendState":"NeedsLogin","AuthURL":"","HaveNodeKey":$key}"""
            advanceTimeBy(12_000)
            assertEquals(name, asks, clients.loginRequests)
        }
        val fake = FakeClients()
        fake.status[Membership.ownerID] = """{"BackendState":"NeedsLogin","AuthURL":"","HaveNodeKey":false}"""
        fake.newNode(Membership.ownerID, folder, "phone", "", "").loginInteractive()
        assertEquals("https://login.tailscale.com/a/afresh", TailnetStatus.decode(fake.status.getValue(Membership.ownerID))?.authURL)
    }

    /** A page never opens any network's control server this phone registers with, nor Tailscale's pages. */
    @Test
    fun testPagesAreRefusedEveryNetworksControlServer() = runTest {
        val preferences = MemoryStore().apply { putString(NodeManager.CONTROL_URL_KEY, "http://127.0.0.1:8080") }
        val nodes = NodeManager(
            FakeClients(), preferences, MembershipStore(File(folder, "Ovenlight").apply { mkdirs() }), File(folder, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {}, debugBuild = true,
        )
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2FHeadscale.Example.org.%3A8443&host=echo-board.home.example.org" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        nodes.memberships.upsert(Membership(invite))
        assertEquals(
            setOf("controlplane.tailscale.com", "login.tailscale.com", "console.tailscale.com", "127.0.0.1", "headscale.example.org"),
            nodes.controlHosts,
        )
    }

    /** A Leave while the node is starting, as when Ovenlight comes to the front, logs out the node that start makes. */
    @Test
    fun testRemovingAGuestAsItStartsLogsItOut() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        nodes.memberships.upsert(membership)
        val guest = nodes.guestNode(membership.id)!!
        clients.status[membership.id] = status("Running")
        listOf(launch { guest.start() }, launch { nodes.removeGuest(membership.id) }).joinAll()
        val made = clients.nodes.single { it.id == membership.id }
        assertTrue("the node is closed", made.closed)
        assertTrue("and logged out before its state goes", made.loggedOut)
        assertFalse(nodes.stateDirectory(membership.id).exists())
    }

    /** A start that comes while a guest is removed, as Ovenlight comes to the front, brings back no node for it. */
    @Test
    fun testAStartDuringARemovalBringsBackNoNode() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        nodes.memberships.upsert(membership)
        val guest = nodes.guestNode(membership.id)!!
        clients.status[membership.id] = status("Running")
        guest.start()
        var start: Job? = null
        clients.onLogout = { start = launch { guest.start() } }
        nodes.removeGuest(membership.id)
        start!!.join()
        assertEquals("only the removed node was made", 1, clients.nodes.count { it.id == membership.id })
        assertFalse(guest.isRunning)
        assertFalse("its state stays gone", nodes.stateDirectory(membership.id).exists())
    }

    /** A start that comes as a node is forgotten finds its state gone and a folder of its own, never deleted from under the node it makes. */
    @Test
    fun testAStartCantSlipInBetweenALogOutsStopAndItsDelete() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        nodes.memberships.upsert(membership)
        val guest = nodes.guestNode(membership.id)!!
        clients.status[membership.id] = status("Running")
        val directory = nodes.stateDirectory(membership.id).apply { mkdirs() }
        File(directory, "tailscaled.state").writeText("{}")

        listOf(launch { guest.logOutAndForget() }, launch { guest.start() }).joinAll()
        assertTrue("the node the start made is running", guest.isRunning)
        assertTrue("on a folder that wasn't deleted from under it", directory.exists())
        assertFalse("with nothing left of the old login", File(directory, "tailscaled.state").exists())
    }

    /**
     * A restart that comes during a logout and forget, as a foreground check's on a dead
     * loopback, waits its turn behind the logout: its node starts only once the old login is
     * gone, never over the state the logout deletes. Android holds no forget across the logout,
     * as the iPhone does, so the restart's node does start then.
     */
    @Test
    fun testARestartDuringTheLogoutStartsItsNodeOnlyOnceTheOldLoginIsGone() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        nodes.memberships.upsert(membership)
        val guest = nodes.guestNode(membership.id)!!
        clients.status[membership.id] = status("Running")
        val state = File(nodes.stateDirectory(membership.id).apply { mkdirs() }, "tailscaled.state").apply { writeText("{}") }
        guest.start()
        val startedOverState = mutableListOf<Boolean>()
        clients.onStart = { startedOverState += state.exists() }
        var restart: Job? = null
        clients.onLogout = { restart = launch { guest.restart() } }
        guest.logOutAndForget()
        restart!!.join()
        assertTrue("the first node logged out", clients.nodes.first().loggedOut)
        assertEquals("the restart's node starts only once the old login is gone", listOf(false), startedOverState)
    }

    /** Two logouts of one node that overlap, Sign Out's and a removal's say, log it out once and start no node over its state while either runs. */
    @Test
    fun testOverlappingLogoutsOfOneNodeLogItOutOnce() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        val state = File(nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }, "tailscaled.state").apply { writeText(savedLogin) }
        nodes.owner.start()
        val startedOverState = mutableListOf<Boolean>()
        clients.onStart = { startedOverState += state.exists() }
        var restart: Job? = null
        clients.onLogout = { if (restart == null) restart = launch { nodes.owner.restart() } }
        listOf(launch { nodes.owner.logOutAndForget() }, launch { nodes.owner.logOutAndForget() }).joinAll()
        restart!!.join()
        assertTrue("the node logged out", clients.nodes.first().loggedOut)
        assertEquals("the restart's node starts only once both logouts are done", listOf(false), startedOverState)
        assertEquals("the second logout found nothing left to log out", 1, clients.nodes.count { it.loggedOut })
        assertFalse(state.exists())
    }

    /** A restart that comes while the logout's own node starts from the saved login waits for the logout: that node logs out, and the restart's starts only once the old login is gone. */
    @Test
    fun testARestartDuringTheLogoutsOwnStartStillLogsOut() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        val state = File(nodes.stateDirectory(Membership.ownerID).apply { mkdirs() }, "tailscaled.state").apply { writeText(savedLogin) }
        val startedOverState = mutableListOf<Boolean>()
        var restart: Job? = null
        clients.onStart = {
            startedOverState += state.exists()
            if (restart == null) restart = launch { nodes.owner.restart() }
        }
        nodes.owner.logOutAndForget()
        restart!!.join()
        assertTrue("the logout's own node logged out", clients.nodes.first().loggedOut)
        assertEquals("the logout's node from the saved login, then the restart's once it's gone", listOf(true, false), startedOverState)
    }

    @Test
    fun testRemovingAGuestLogsOutAndForgetsItsRoute() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        nodes.memberships.upsert(membership)
        val guest = nodes.guestNode(membership.id)!!
        clients.status[membership.id] = status("Running")
        guest.start()
        val directory = nodes.stateDirectory(membership.id)
        assertTrue(directory.exists())

        // Twice at once, as Leave and the orphan sweep can: one removal.
        listOf(async { nodes.removeGuest(membership.id) }, async { nodes.removeGuest(membership.id) }).awaitAll()
        assertTrue(clients.nodes.single { it.id == membership.id }.loggedOut)
        assertFalse(directory.exists())
        assertEquals(listOf(membership.id), clients.forgotten)
        assertNull(nodes.guestNode(membership.id))
        assertNull(nodes.memberships[membership.id])
    }

    @Test
    fun testTheWaitReportsTheControlServersAnswer() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("NeedsLogin")
        nodes.owner.start()
        assertNull(nodes.owner.waitUntilUp(1_000))
        clients.upError = "tsnet.Up: backend: invalid key: unable to validate API key"
        assertEquals("tsnet.Up: backend: invalid key: unable to validate API key", nodes.owner.waitUntilUp(1_000))
    }

    /** A node coming up is asked four times a second, so an app opened on it loads soon after; a wait for a login stays at once a second. */
    @Test
    fun testANodeComingUpIsPolledQuickly() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Starting")
        nodes.owner.start()
        advanceTimeBy(1_100)
        assertEquals(NodeState.Starting, nodes.owner.state.value)
        assertEquals("at 0, 250, 500, 750 and 1000 ms", 5, clients.statusReads)

        clients.status[Membership.ownerID] = status("NeedsLogin")
        advanceTimeBy(100)
        var reads = clients.statusReads
        advanceTimeBy(3_000)
        assertEquals(NodeState.Starting, nodes.owner.state.value)
        assertEquals(reads + 3, clients.statusReads)

        // Offline, as in a subway: no quicker than once a second.
        nodes.canHear = { false }
        clients.status[Membership.ownerID] = status("Starting")
        advanceTimeBy(1_100)
        reads = clients.statusReads
        advanceTimeBy(3_000)
        assertEquals(reads + 3, clients.statusReads)
    }

    /**
     * Through the poll: an app node that missed is asked each minute, and once every one answered
     * nothing is asked again. A private app's node has no tag: new to a look, or once found, its
     * miss counts too; a TV's counts only for its sooner looks (testWatchesAppHostsAndNewOnes).
     */
    @Test
    fun testOnlyAMissedHostIsProbedAgain() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val manifest = { host: String -> "https://$host.tailabc123.ts.net/.well-known/ovenlight.json" }
        val desktop = """"k2":{"HostName":"desktop","DNSName":"desktop.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-pantry"]}"""
        clients.pages[manifest("laptop")] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desktop")
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val probes = { clients.fetched.count { it.second == manifest("desktop") } }
        val missed = probes()
        advanceTimeBy(150_000)
        assertTrue("a host that missed is asked again each minute", probes() >= missed + 2)

        clients.pages[manifest("desktop")] = FetchResponse(200, """{"name":"Pantry","version":1}""".toByteArray())
        advanceTimeBy(80_000)
        assertEquals(mapOf("desktop.tailabc123.ts.net" to true, "laptop.tailabc123.ts.net" to true), nodes.owner.answers.value)
        val asked = clients.fetched.size
        advanceTimeBy(300_000)
        assertEquals("every host answered, so nothing is asked again", asked, clients.fetched.size)

        val asks = { host: String -> clients.fetched.count { it.second == manifest(host) } }
        val notes = """"k3":{"HostName":"notes","DNSName":"notes.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        val tv = """"k4":{"HostName":"tv","DNSName":"tv.tailabc123.ts.net.","OS":"tvOS","Online":true,"UserID":1}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desktop,$notes,$tv")
        advanceTimeBy(15_000)
        assertEquals(listOf(1, 1), listOf(asks("notes"), asks("tv")))
        clients.pages[manifest("notes")] = FetchResponse(200, """{"name":"Notes","version":1}""".toByteArray())
        advanceTimeBy(70_000)
        assertTrue("a new private app that missed is asked again soon", asks("notes") >= 2)
        assertTrue(nodes.owner.discovered.value.any { it.host == "notes.tailabc123.ts.net" })
        advanceTimeBy(300_000)
        assertEquals("a TV without a connector gets its sooner looks, then no timer", 1 + Discovery.EARLY_LOOKS, asks("tv"))

        // The launcher keeps the app it found, as the app model tells the node.
        nodes.owner.launcherApps = { listOf(WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"), discovered = true)) }
        clients.pages.remove(manifest("notes"))
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desktop,$notes")
        advanceTimeBy(15_000)
        val stopped = asks("notes")
        advanceTimeBy(70_000)
        assertEquals("a found private app that stops answering is asked again a minute later", stopped + 1, asks("notes"))
        advanceTimeBy(70_000)
        assertEquals("and each minute after, while its tile is on the launcher", stopped + 2, asks("notes"))
    }

    /**
     * With nothing answering, as with the connector's Mac asleep and only a PC online, the owner's
     * node looks once a minute, not at every poll, once the PC, newly seen, has had its two early looks.
     */
    @Test
    fun testALookThatFindsNothingWaitsAMinute() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val looks = mutableListOf<Long>()
        clients.respond = { request -> if (request.url.host == "laptop.tailabc123.ts.net") looks += testScheduler.currentTime; null }
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(60_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val ready = looks.size
        advanceTimeBy(180_000)
        val gaps = looks.drop(ready - 1).zipWithNext { a, b -> b - a }
        assertTrue("a look each minute while Ready: $gaps", gaps.size in 2..3 && gaps.all { it >= 60_000 })
    }

    /** An app's node that comes online and misses its first look, as one just published can, is looked at again 10 seconds on, then 20, then each minute. */
    @Test
    fun testAnAppJustOnlineIsLookedAtSoonerAtFirst() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val looks = mutableListOf<Long>()
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.respond = { request -> if (request.url.host == "desk.tailabc123.ts.net") looks += testScheduler.currentTime; null }
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(30_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-desk"]}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        advanceTimeBy(150_000)
        assertEquals(listOf(10_000L, 20_000L, 60_000L), looks.distinct().zipWithNext { a, b -> b - a }.take(3))
    }

    /** A computer of the owner's, untagged as a private app's node is, gets the same early looks when it comes online and misses its first. */
    @Test
    fun testAnUntaggedHostJustOnlineIsLookedAtSoonerToo() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val looks = mutableListOf<Long>()
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.respond = { request -> if (request.url.host == "desk.tailabc123.ts.net") looks += testScheduler.currentTime; null }
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(30_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        advanceTimeBy(150_000)
        assertEquals(listOf(10_000L, 20_000L), looks.distinct().zipWithNext { a, b -> b - a }.take(2))
    }

    /** A pull asks a connected owner's node for its status at once, so Tailnet Lock letting it in shows without the 10 second wait. */
    @Test
    fun testAPullReadsTheOwnersStatusAtOnce() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val locked = """"Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"],"""
        clients.status[Membership.ownerID] = status("Running", self = locked + ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(30_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertTrue(nodes.owner.isLockedOut)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.rediscover(pulled = true)
        advanceTimeBy(500)
        assertFalse("read at the pull", nodes.owner.isLockedOut)
    }

    /** A pull just after a new host's first miss spends none of its early looks: Ovenlight's own still come 10 seconds on, then 20. */
    @Test
    fun testAPullSpendsNoEarlyLook() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val looks = mutableListOf<Long>()
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.respond = { request -> if (request.url.host == "desk.tailabc123.ts.net") looks += testScheduler.currentTime; null }
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(30_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-desk"]}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        repeat(50) { if (looks.isEmpty()) advanceTimeBy(100) }
        advanceTimeBy(3_000)
        val pulledAt = testScheduler.currentTime
        nodes.owner.rediscover(pulled = true)
        advanceTimeBy(60_000)
        val own = looks.distinct().filter { it != pulledAt }
        assertTrue("the pull looked: $looks", pulledAt in looks)
        assertEquals("$looks", listOf(10_000L, 20_000L), own.zipWithNext { a, b -> b - a }.take(2))
    }

    /**
     * With Tailscale but no connector, every look fails, and the node's quick retries as it comes
     * up leave an app's host its two early looks once it's ready: 10 seconds on, then 20.
     */
    @Test
    fun testEachNewHostGetsItsSoonerLooksThoughNothingAnswers() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val looks = mutableListOf<Long>()
        clients.respond = { request -> if (request.url.host == "desk.tailabc123.ts.net") looks += testScheduler.currentTime; null }
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-desk"]}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        nodes.enableOwner()
        advanceTimeBy(150_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val gaps = looks.distinct().zipWithNext { a, b -> b - a }
        assertEquals("$gaps", listOf(10_000L, 20_000L, 60_000L), gaps.filter { it >= 10_000 }.take(3))
    }

    /**
     * After a cold start whose first two looks fail outright, as before WireGuard's handshakes
     * finish, a computer that missed the third, which made the node ready on another's answer, is
     * looked at again 10 seconds on, so its tiles are back within 15 s once it answers
     * (OvenlightTests.swift's testTheStartUpRetriesSpendNoSoonerLook).
     */
    @Test
    fun testAComputerThatMissedTheStartUpLooksIsBackWithinFifteenSeconds() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-desk"]}"""
        var laptopLooks = 0
        var deskAnswers = false
        clients.respond = { request ->
            when {
                request.url.encodedPath != "/.well-known/ovenlight.json" -> null
                request.url.host == "laptop.tailabc123.ts.net" ->
                    if (++laptopLooks > 2) FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray()) else null
                request.url.host == "desk.tailabc123.ts.net" && deskAnswers -> FetchResponse(200, """{"name":"Pantry","version":1}""".toByteArray())
                else -> null
            }
        }
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        nodes.enableOwner()
        repeat(300) { if (nodes.owner.state.value != NodeState.Ready) advanceTimeBy(100) }
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals("the third look made the node ready", 3, laptopLooks)
        assertEquals(mapOf("desk.tailabc123.ts.net" to false, "laptop.tailabc123.ts.net" to true), nodes.owner.answers.value)
        val ready = testScheduler.currentTime
        deskAnswers = true
        repeat(300) { if (nodes.owner.answers.value?.get("desk.tailabc123.ts.net") != true) advanceTimeBy(100) }
        val back = testScheduler.currentTime - ready
        assertTrue("the desk's tiles are back $back ms after the node was ready, not a minute", back <= 15_000)
    }

    /**
     * A node that comes up to find none of its computers answering, through all its retries,
     * marks every one as not answering, so each tile says so, until a look hears from one.
     */
    @Test
    fun testALookNobodyAnsweredMarksEveryComputerAway() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-desk"]}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        clients.respond = { null }
        nodes.enableOwner()
        advanceTimeBy(2_000)
        assertTrue(nodes.owner.state.value is NodeState.Retrying)
        assertNull("nothing said while it retries", nodes.owner.answers.value)
        advanceTimeBy(15_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals(mapOf("laptop.tailabc123.ts.net" to false, "desk.tailabc123.ts.net" to false), nodes.owner.answers.value)
        for (host in listOf("laptop.tailabc123.ts.net", "desk.tailabc123.ts.net")) {
            assertTrue(NodeManager.isOffline(host, hasConnector = true, nodes.owner.state.value, nodes.owner.answers.value, listedOffline = false))
            assertTrue(nodes.owner.missedLately(host))
        }

        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.respond = null
        nodes.owner.rediscover()
        assertEquals(mapOf("laptop.tailabc123.ts.net" to true, "desk.tailabc123.ts.net" to false), nodes.owner.answers.value)
    }

    /**
     * The owner's look nobody answered marks every computer away, which dims a found app's tile
     * but not one added by address: a look asks the connector's port, which such an app's
     * computer may never answer. Its computer's miss still counts as fresh, and a stop forgets it.
     */
    @Test
    fun testALookNobodyAnsweredLeavesAnAppAddedByAddressAlone() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        clients.respond = { null }
        nodes.enableOwner()
        advanceTimeBy(20_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals(mapOf("laptop.tailabc123.ts.net" to false, "desk.tailabc123.ts.net" to false), nodes.owner.answers.value)
        val byAddress = WebApp(name = "Notes", startURL = URI("https://laptop.tailabc123.ts.net:8443/"))
        val board = WebApp(name = "Board", startURL = URI("https://desk.tailabc123.ts.net/"), discovered = true)
        assertFalse("the look's silence dimmed an app added by address", nodes.isOffline(byAddress))
        assertTrue(nodes.isOffline(board))
        assertTrue(nodes.owner.missedLately(byAddress.host))
        nodes.owner.stop()
        assertFalse("a stop forgets it", nodes.owner.missedLately(byAddress.host))
    }

    /**
     * The owner's look where another computer's connector answers and the computer of an app
     * added by address doesn't, on the connector's port: that app's tile stays bright.
     */
    @Test
    fun testAnAppAddedByAddressStaysBrightWhenAnotherComputerAnswers() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        clients.pages["https://desk.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Board","version":1}""".toByteArray())
        nodes.enableOwner()
        advanceTimeBy(5_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals(mapOf("laptop.tailabc123.ts.net" to false, "desk.tailabc123.ts.net" to true), nodes.owner.answers.value)
        val byAddress = WebApp(name = "Notes", startURL = URI("https://laptop.tailabc123.ts.net:8443/"))
        val board = WebApp(name = "Board", startURL = URI("https://desk.tailabc123.ts.net/"), discovered = true)
        assertFalse("another computer's answer dimmed an app added by address", nodes.isOffline(byAddress))
        assertFalse(nodes.isOffline(board))
    }

    /** A pulled look, which someone can repeat at will, leaves Ovenlight's own minute between looks where it was. */
    @Test
    fun testAPullLeavesTheAutomaticClocksRunning() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val looks = mutableListOf<Long>()
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.respond = { request -> if (request.url.host == "desk.tailabc123.ts.net") looks += testScheduler.currentTime; null }
        val desk = """"k2":{"HostName":"desk","DNSName":"desk.tailabc123.ts.net.","OS":"linux","Online":true,"Tags":["tag:ovenlight-app-desk"]}"""
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = "$laptop,$desk")
        nodes.enableOwner()
        advanceTimeBy(180_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val last = looks.last()
        advanceTimeBy(last + 30_000 - testScheduler.currentTime)
        nodes.owner.rediscover(pulled = true)
        advanceTimeBy(45_000)
        assertTrue("a look about a minute after Ovenlight's last: ${looks.filter { it > last }.map { it - last }}", looks.any { it - last in 55_000..75_000 })
    }

    /** A probe canceled under way, as when its app's screen closes, says nothing about the host. */
    @Test
    fun testACanceledProbeLeavesTheHostsAnswer() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] =
            FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals(mapOf("laptop.tailabc123.ts.net" to true), nodes.owner.answers.value)

        val held = CompletableDeferred<Unit>()
        clients.beforeAnswer = { held.await() }
        val probe = launch { nodes.owner.canReach(WebApp(name = "Recipe Box", startURL = URI("https://laptop.tailabc123.ts.net/"))) }
        runCurrent()
        probe.cancel()
        runCurrent()
        assertEquals(mapOf("laptop.tailabc123.ts.net" to true), nodes.owner.answers.value)
    }

    /** A check that ends after its node stopped and started again writes nothing the next node shows, and still returns what it found. */
    @Test
    fun testACheckThatOutlivesItsNodeWritesNothing() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.pages["https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.pages["https://desk.tailabc123.ts.net/.well-known/ovenlight.json"] = FetchResponse(200, """{"name":"Board","version":1}""".toByteArray())
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)

        val held = CompletableDeferred<Unit>()
        clients.beforeAnswer = { if (clients.requests.last().url.host != "laptop.tailabc123.ts.net") held.await() }
        val reached = async { nodes.owner.canReach(WebApp(name = "Board", startURL = URI("https://desk.tailabc123.ts.net/"))) }
        val missed = async { nodes.owner.canReach(WebApp(name = "Notes", startURL = URI("https://pi.tailabc123.ts.net/"))) }
        runCurrent()
        nodes.owner.stop()
        nodes.owner.start()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        held.complete(Unit)
        assertEquals(Reach.Reached, reached.await())
        assertEquals(Reach.Unreachable, missed.await())
        assertEquals(mapOf("laptop.tailabc123.ts.net" to true), nodes.owner.answers.value)
        assertFalse(nodes.owner.missedLately("pi.tailabc123.ts.net"))
    }

    /** A host's last miss, from an app's check or a look, counts as fresh for 90 seconds, an answer ends it, and a sign-out forgets it. */
    @Test
    fun testAMissCountsAsFreshForNinetySeconds() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val manifest = "https://laptop.tailabc123.ts.net/.well-known/ovenlight.json"
        val answer = FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray())
        clients.pages[manifest] = answer
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        val app = WebApp(name = "Recipe Box", startURL = URI("https://laptop.tailabc123.ts.net/"))
        assertFalse("it answered", nodes.owner.missedLately(app.host))

        clients.pages.remove(manifest)
        assertEquals(Reach.Unreachable, nodes.owner.canReach(app))
        assertTrue(nodes.owner.missedLately(app.host))
        advanceTimeBy(MembershipNode.MISSED_LATELY_MILLIS - 1_000)
        assertTrue("still fresh", nodes.owner.missedLately(app.host))
        advanceTimeBy(1_000)
        assertFalse("too old to count", nodes.owner.missedLately(app.host))

        assertEquals(Reach.Unreachable, nodes.owner.canReach(app))
        clients.pages[manifest] = answer
        assertEquals(Reach.Reached, nodes.owner.canReach(app))
        assertFalse("an answer since", nodes.owner.missedLately(app.host))

        clients.pages.remove(manifest)
        assertEquals(Reach.Unreachable, nodes.owner.canReach(app))
        backgroundScope.launch { nodes.owner.logOutAndForget() }
        advanceTimeBy(1_000)
        assertFalse("signed out", nodes.owner.missedLately(app.host))
    }

    private val recipesApp = WebApp(name = "Recipe Box", startURL = URI("https://recipes.tailabc123.ts.net/"))

    /**
     * The owner's node and a guest's, each ready, in front, in their map poll, with the recipes
     * computer listed online, and nothing answering from then on.
     */
    private suspend fun TestScope.readyNodes(clients: FakeClients, nodes: NodeManager, preferences: KeyValueStore): List<MembershipNode> {
        val recipes = """"k1":{"HostName":"recipes","DNSName":"recipes.tailabc123.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        val invite = InviteLink.parse(
            URI(
                "ovenlight://join?app=recipes&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=recipes.tailabc123.ts.net" +
                    "&invite=3f9a1c2b7e&key=k&name=Recipe+Box&owner=Riley&to=Sam+Lee&v=1",
            ),
            allowLocalHTTP = false,
        )
        val membership = Membership(invite)
        // A guest's network that has listed a peer online is believed when it lists one offline.
        preferences.putBoolean("onlineReported.${membership.id}", true)
        nodes.memberships.upsert(membership)
        for (id in listOf(Membership.ownerID, membership.id)) clients.status[id] = status("Running", self = ownerSelf, peers = recipes)
        clients.respond = { FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray()) }
        nodes.enableOwner()
        val guest = nodes.guestNode(membership.id)!!
        guest.start()
        advanceTimeBy(2_500)
        assertEquals(listOf(NodeState.Ready, NodeState.Ready), listOf(nodes.owner.state.value, guest.state.value))
        clients.respond = { null }
        return listOf(nodes.owner, guest)
    }

    /**
     * A computer that doesn't answer, asleep while a live map poll still lists it online, as Keep
     * Warm's openings meet it, restarts no node for ten minutes of misses, the owner's or a guest's.
     */
    @Test
    fun testAReadyNodeLeavesAnAsleepComputerAlone() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        for (node in readyNodes(clients, nodes, preferences)) {
            repeat(121) {
                assertEquals(Reach.Unreachable, node.canReach(recipesApp))
                advanceTimeBy(5_000)
            }
            assertEquals("${node.id}: restarted for an asleep computer", NodeState.Ready, node.state.value)
            assertEquals(1, clients.nodes.count { it.id == node.id })
        }
    }

    /** [nodes] out of their map poll from now on, as [readyNodes] made them. */
    private fun FakeClients.outOfMapPoll(nodes: List<MembershipNode>) {
        for (node in nodes) status[node.id] = status.getValue(node.id).replace(""""OS":"android","Online":true""", """"OS":"android","Online":false""")
    }

    /**
     * A node out of its map poll whose computers still answer, as in an outage of Tailscale's
     * coordination servers, keeps working on the map it holds: no restart, the owner's or a guest's.
     */
    @Test
    fun testAStaleNodeWhoseComputersAnswerIsLeftAlone() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val ready = readyNodes(clients, nodes, preferences)
        // The guest's look asks its app's computer, as its apps name it.
        ready[1].guestHosts = { listOf(recipesApp.host) }
        clients.respond = { FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray()) }
        clients.outOfMapPoll(ready)
        advanceTimeBy(20 * 60_000)
        for (node in ready) assertEquals("${node.id}: restarted while its computers answer", 1, clients.nodes.count { it.id == node.id })
    }

    /**
     * A node out of its map poll whose computers stopped answering, the stuck node a restart
     * cures, restarts at its sixth poll out of it, a minute, though no look had heard them since
     * it left: the owner's and a guest's.
     */
    @Test
    fun testAStaleNodeWhoseComputersDontAnswerRestartsAfterAMinute() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val ready = readyNodes(clients, nodes, preferences)
        clients.outOfMapPoll(ready)
        advanceTimeBy(49_000)
        for (node in ready) assertEquals("${node.id}: restarted before a minute", 1, clients.nodes.count { it.id == node.id })
        advanceTimeBy(13_000)
        for (node in ready) assertEquals("${node.id}: not restarted at its sixth poll", 2, clients.nodes.count { it.id == node.id })
    }

    /**
     * A restart refused, as during a Sign Out, takes no turn: the next poll out of the map poll
     * restarts the node.
     */
    @Test
    fun testARefusedStaleRestartKeepsItsSlot() = runTest {
        val stale = StaleNode()
        fun poll(at: Long) = stale.polled(outOfMapPoll = true, canHear = true, now = at).also { if (stale.needsLook) stale.looked(answered = false) }
        for (second in 10..50 step 10) assertFalse(poll(second * 1_000L))
        assertTrue(poll(60_000))
        assertTrue("a refused restart took a turn", poll(70_000))

        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        clients.respond = { FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray()) }
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf.replace("\"Online\":true", "\"Online\":false"))
        clients.respond = { null }
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, true)
        advanceTimeBy(70_000)
        assertEquals("restarted during a Sign Out", NodeState.Ready, nodes.owner.state.value)
        assertEquals(1, clients.nodes.size)
        preferences.putBoolean(NodeManager.SIGN_OUT_PENDING_KEY, false)
        advanceTimeBy(10_000)
        assertEquals("the refused restart kept its turn", 2, clients.nodes.size)
    }

    /**
     * Away from the front or with no network, a node out of its map poll says nothing: the count
     * starts over, as it does when Ovenlight comes back to the front. A ready node kept out of its
     * map poll with no network (or on an excursion, which canHear covers) isn't restarted.
     */
    @Test
    fun testTheCountStartsOverWhenTheAppLeavesTheFrontOrLosesItsNetwork() = runTest {
        val stale = StaleNode()
        var n = 0L
        fun poll(canHear: Boolean = true): Boolean {
            n += 1
            return stale.polled(outOfMapPoll = true, canHear = canHear, now = n * 10_000).also { if (stale.needsLook) stale.looked(answered = false) }
        }
        repeat(60) { assertFalse("away or offline", poll(canHear = false)) }
        repeat(5) { assertFalse(poll()) }
        assertFalse(poll(canHear = false))
        repeat(5) { assertFalse(poll()) }
        stale.reset()
        repeat(5) { assertFalse(poll()) }
        assertTrue(poll())

        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        clients.respond = { FetchResponse(200, """{"name":"Recipe Box","version":1}""".toByteArray()) }
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        nodes.canHear = { false }
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf.replace("\"Online\":true", "\"Online\":false"))
        advanceTimeBy(120_000)
        assertEquals("restarted with no network", NodeState.Ready, nodes.owner.state.value)
        assertEquals(1, clients.nodes.size)
    }

    // The next two are the iPhone's NodeMachineTests and GuestCopyTests twins, here for the
    // manager that drives a node from its status.
    private val lockedOutHealth =
        """"Health":["this node is locked out; it will not have connectivity until it is signed. For more info, see https://tailscale.com/s/locked-out"],"""

    /**
     * A locked-out node runs and reaches nothing, so neither Settings nor a problem report calls it
     * connected; once it is signed, the next status the node reads says Connected again.
     */
    @Test
    fun testALockedOutNodeIsNeverCalledConnected() = runTest {
        assertEquals("Locked out by Tailnet Lock", NodeState.Ready.summary(lockedOut = true))
        assertEquals("Connected", NodeState.Ready.summary(lockedOut = false))
        assertEquals("until it is ready, as any node", "Connecting", NodeState.Retrying(attempt = 2).summary(lockedOut = true))
        assertEquals("Locked out by Tailnet Lock (ready)", MailDraft.connection(NodeState.Ready, lockedOut = true, listedOffline = false))
        val clients = FakeClients()
        val nodes = manager(clients)
        val node = nodes.owner
        fun settings() = OwnerSettings.of(node.state.value, node.status.value)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf + lockedOutHealth)
        node.start()
        advanceTimeBy(2_500)
        assertEquals("no state of its own", NodeState.Ready, node.state.value)
        assertTrue(node.isLockedOut)
        assertEquals("Locked out by Tailnet Lock", settings().summary)
        assertEquals("not connected as anyone", null, settings().connectedAs)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(10_100)
        assertFalse(node.isLockedOut)
        assertEquals("signed", "Connected", settings().summary)
        assertEquals("Riley", settings().connectedAs)
    }

    /** The owner's own app on a node Tailnet Lock keeps out says to sign this phone; an app someone shared says who must sign it, in the join's words. */
    @Test
    fun testTheOwnersCantReachOnALockedOutNodeSaysToSignIt() = runTest {
        val signIt = "Your Tailscale network uses Tailnet Lock, so this phone can’t reach your apps until you sign it. Find it marked Locked out on the Machines page and sign it from one of your signing devices, then try again."
        val rileySignsIt = "Riley’s Tailscale network uses Tailnet Lock, which keeps a new phone out until Riley signs it from one of their signing devices. Ask Riley to sign it, then try again."
        val asleep = "Your computer may be asleep or offline. Wake it, or run ovenlight doctor on it, then try again."
        val rileysAsleep = "Riley’s computer may be asleep or offline. Try again in a moment, or let Riley know."
        val own = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"))
        val shared = own.copy(membershipID = "m1", sharedBy = "Riley")
        val clients = FakeClients()
        val node = manager(clients).owner
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf + lockedOutHealth)
        node.start()
        advanceTimeBy(2_500)
        assertEquals(signIt, AppPage.cantReachDetail(own, node))
        assertEquals(rileySignsIt, AppPage.cantReachDetail(shared, node))
        assertEquals("as the join says it", rileySignsIt, JoinError.LockedOut.message(owner = "Riley", app = "Notes"))
        assertEquals(asleep, AppPage.cantReachDetail(own, null))
        // Android only: AppHostView's route check, which signing can't help.
        assertEquals(ConnectionCopy.cantReachDetail(own, refused = true), ConnectionCopy.cantReachDetail(own, refused = true, lockedOut = true))
        node.stop()
        assertEquals("signed, or stopped", asleep, AppPage.cantReachDetail(own, node))
        assertEquals("signed, or stopped", rileysAsleep, AppPage.cantReachDetail(shared, node))
    }

    /** An app someone shared, stored with no name for them, names no one: asleep or locked out, and never in the owner's words. */
    @Test
    fun testASharedAppWithNoOwnersNameSaysItsComputer() = runTest {
        val itsAsleep = "Its computer may be asleep or offline. Try again in a moment."
        val shared = WebApp(name = "Notes", startURL = URI("https://notes.tailabc123.ts.net/"), membershipID = "m1")
        val clients = FakeClients()
        val node = manager(clients).owner
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf + lockedOutHealth)
        node.start()
        advanceTimeBy(2_500)
        assertEquals("locked out", itsAsleep, AppPage.cantReachDetail(shared, node))
        assertEquals(itsAsleep, AppPage.cantReachDetail(shared, null))
        node.stop()
        assertEquals("signed, or stopped", itsAsleep, AppPage.cantReachDetail(shared, node))
    }

    // Connect my computer (NodeManager.signIn)

    private val signInPage = "https://login.tailscale.com/a/1a2b3c"

    /**
     * Settings' switch opens no page by itself. The one tap turns owner mode on and opens the
     * first sign-in page the node reports, once, and signing in ends the wait.
     */
    @Test
    fun testItOpensTheFirstPageOnceAndNotForTheSettingsSwitch() = runTest {
        val opened = mutableListOf<URI>()
        val switched = FakeClients()
        val settings = manager(switched)
        settings.onSignInPage = { opened += it; true }
        switched.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        settings.enableOwner()
        advanceTimeBy(5_000)
        assertEquals(NodeState.NeedsLogin(URI(signInPage)), settings.owner.state.value)
        assertTrue("the switch alone opens nothing", opened.isEmpty())
        assertFalse(settings.signInPending)

        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        assertTrue(nodes.ownerEnabled.value)
        assertFalse(nodes.ownerWasEnabled)
        assertTrue(nodes.signInPending)
        advanceTimeBy(1_500)
        assertEquals(listOf(URI(signInPage)), opened)
        nodes.signInPageOpened(keptAlive = true)
        assertEquals(NodeManager.SignInStage.PageOpen, nodes.signInStage.value)
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/4d5e6f")
        advanceTimeBy(2_500)
        assertEquals("a later page opens nothing more", 1, opened.size)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(2_500)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertFalse(nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
    }

    /** Owner mode on and the node already at its sign-in: the tap opens that page at once, and the launcher was already showing. */
    @Test
    fun testANodeAlreadyAskingOpensAtOnce() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.enableOwner()
        advanceTimeBy(1_500)
        nodes.signIn()
        runCurrent()
        assertEquals(listOf(URI(signInPage)), opened)
        assertTrue(nodes.ownerWasEnabled)
        assertFalse("the welcome isn't held", LauncherState(ownerEnabled = true, signInStage = nodes.signInStage.value, ownerWasEnabled = nodes.ownerWasEnabled).showsWelcome)
    }

    /** Backs out of a sign-in begun with owner mode on or off, by Cancel or by closing its page, and returns the manager and what opened. */
    private suspend fun TestScope.backOut(wasOn: Boolean, closedPage: Boolean): Pair<NodeManager, List<URI>> {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = if (closedPage) signInPage else "")
        if (wasOn) {
            nodes.enableOwner()
            advanceTimeBy(1_500)
        }
        nodes.signIn()
        advanceTimeBy(1_500)
        if (closedPage) {
            nodes.signInPageOpened(keptAlive = true)
            nodes.signInPageClosed()
        } else {
            assertTrue(opened.isEmpty())
            nodes.cancelSignIn()
        }
        advanceTimeBy(1_500)
        // And nothing opens once it's over.
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/later")
        advanceTimeBy(5_000)
        return nodes to opened
    }

    /** Cancel undoes only what the tap turned on: owner mode off again when it was off, left on when it was on. */
    @Test
    fun testCancelUndoesOnlyWhatTheTapTurnedOn() = runTest {
        for (wasOn in listOf(false, true)) {
            val (nodes, opened) = backOut(wasOn, closedPage = false)
            assertFalse("on before: $wasOn", nodes.signInPending)
            assertEquals("on before: $wasOn", wasOn, nodes.ownerEnabled.value)
            assertTrue(opened.isEmpty())
        }
        val idle = manager(FakeClients())
        idle.cancelSignIn()
        runCurrent()
        assertFalse("nothing under way: nothing to undo", idle.ownerEnabled.value || idle.signInPending)
    }

    /**
     * Closing the sign-in page with the node still at its sign-in backs out as Cancel does, once
     * the page went with Ovenlight's keep-alive, so that state is current; signed in, it undoes
     * nothing.
     */
    @Test
    fun testClosingThePageBacksOutUnlessSignedIn() = runTest {
        for (wasOn in listOf(false, true)) {
            val (nodes, opened) = backOut(wasOn, closedPage = true)
            assertFalse("on before: $wasOn", nodes.signInPending)
            assertEquals("on before: $wasOn", wasOn, nodes.ownerEnabled.value)
            assertEquals(1, opened.size)
        }
        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(2_500)
        nodes.signInPageClosed()
        runCurrent()
        assertTrue("signed in", nodes.ownerEnabled.value)
        assertFalse(nodes.signInPending)
    }

    /**
     * A computer with Tailscale and no connector never answers: the first look at ready still
     * counts, so the launcher stops looking. A node started again, by Reconnect or a stop and a
     * start, looks again before it counts.
     */
    @Test
    fun testAComputerWithNoConnectorYetStillBringsTheSignedInCard() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.enableOwner()
        advanceTimeBy(500)
        assertFalse(nodes.owner.looked.value)
        advanceTimeBy(30_000)
        assertEquals(NodeState.Ready, nodes.owner.state.value)
        assertEquals("no computer answered", mapOf("laptop.tailabc123.ts.net" to false), nodes.owner.answers.value)
        assertTrue(nodes.owner.looked.value)

        launch { nodes.restart() }
        advanceTimeBy(500)
        assertFalse("Reconnect looks again", nodes.owner.looked.value)
        advanceTimeBy(30_000)
        assertTrue(nodes.owner.looked.value)
        nodes.owner.stop()
        assertFalse("a stop forgets the look", nodes.owner.looked.value)
        launch { nodes.owner.start() }
        advanceTimeBy(500)
        assertFalse(nodes.owner.looked.value)
        advanceTimeBy(30_000)
        assertTrue(nodes.owner.looked.value)
    }

    /** No page by 8 seconds says it's slow, and none by 30 offers Try again, which starts over and still undoes the first tap's owner mode. */
    @Test
    fun testItSaysSlowAtEightSecondsAndGivesUpAtThirty() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        // A node that never gets its page.
        clients.status[Membership.ownerID] = status("NeedsLogin")
        nodes.signIn()
        advanceTimeBy(SIGN_IN_SLOW_MILLIS - 100)
        assertEquals(NodeManager.SignInStage.Starting, nodes.signInStage.value)
        advanceTimeBy(200)
        assertEquals(NodeManager.SignInStage.Slow, nodes.signInStage.value)
        advanceTimeBy(SIGN_IN_LIMIT_MILLIS - SIGN_IN_SLOW_MILLIS - 200)
        assertEquals(NodeManager.SignInStage.Slow, nodes.signInStage.value)
        advanceTimeBy(200)
        assertEquals(NodeManager.SignInStage.Failed, nodes.signInStage.value)
        assertEquals(SignInButton.Failed, SignInButton.of(nodes.signInStage.value, phoneOffline = false))
        assertTrue("it waits on, with Cancel", nodes.signInPending)

        nodes.signIn()
        assertEquals(NodeManager.SignInStage.Starting, nodes.signInStage.value)
        assertFalse("Try again keeps what the first tap found", nodes.ownerWasEnabled)
        nodes.cancelSignIn()
        advanceTimeBy(1_500)
        assertFalse(nodes.ownerEnabled.value)
    }

    /** A node that fails to start gives up at once; Try again starts the node over. */
    @Test
    fun testAFailedNodeOrNoNetworkGivesUpAtOnce() = runTest {
        val opened = mutableListOf<URI>()
        val failing = FakeClients()
        val failed = manager(failing)
        failed.onSignInPage = { opened += it; true }
        failing.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        failing.startError = "tsnet: listen failed"
        failed.signIn()
        advanceTimeBy(100)
        assertEquals(NodeManager.SignInStage.Failed, failed.signInStage.value)
        failing.startError = null
        failed.signIn()
        advanceTimeBy(1_500)
        assertTrue("Try again started the node", failed.owner.isRunning)
        assertEquals(listOf(URI(signInPage)), opened)
    }

    /**
     * Offline while the sign-in starts, the button keeps working with the failure's line under
     * it, since a tap would start nothing. Try again comes once the attempt fails, offline or not.
     */
    @Test
    fun testOfflineWhileStartingKeepsTheButtonWorking() {
        for (stage in listOf(NodeManager.SignInStage.Starting, NodeManager.SignInStage.Slow, NodeManager.SignInStage.PageOpen)) {
            val starting = SignInButton.of(stage, phoneOffline = true)
            assertTrue("Try again while a tap would start nothing: $stage", starting.busy)
            assertEquals(LauncherWelcome.failed, starting.line)
            assertTrue(starting.problem)
        }
        assertNull("online, no line", SignInButton.of(NodeManager.SignInStage.Starting, phoneOffline = false).line)
        for (offline in listOf(true, false)) {
            val failed = SignInButton.of(NodeManager.SignInStage.Failed, offline)
            assertEquals("offline: $offline", SignInButton.Failed, failed)
            assertFalse("Try again takes the tap, offline: $offline", failed.busy)
            assertEquals(LauncherWelcome.failed, failed.line)
        }
    }

    /**
     * The node's first page reaches the screen once, through [NodeManager.onSignInPage]. One with
     * no screen to open over (another opened meanwhile) ends the wait, owner mode left on for the
     * Connect card, and isn't offered again.
     */
    @Test
    fun testTheNodesFirstPageReachesTheScreenOnce() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        var offered = 0
        nodes.onSignInPage = { offered++; false }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        assertEquals(1, offered)
        assertFalse(nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/later")
        advanceTimeBy(5_000)
        assertEquals(1, offered)
    }

    /** Join with invite cancels the sign-in through the same call as Cancel, which turns off what the tap turned on. */
    @Test
    fun testJoinCancelsTheSignInFirst() = runTest {
        val nodes = manager(FakeClients())
        val order = mutableListOf<String>()
        nodes.signIn()
        assertTrue(nodes.signInPending)
        LauncherState(cancelSignIn = { order += "cancel"; nodes.cancelSignIn() }, present = { order += "present" }).join()
        runCurrent()
        assertEquals(listOf("cancel", "present"), order)
        assertFalse(nodes.signInPending)
        assertFalse(nodes.ownerEnabled.value)
    }

    /**
     * The page the node reports is on its way until it is on the screen: Opening Tailscale goes
     * on, counted as no page yet. One that never gets there (no browser, or another screen in its
     * place) ends the wait with owner mode left on for the Connect card, and isn't offered again.
     */
    @Test
    fun testTheWaitGoesOnUntilThePageIsOnTheScreen() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        assertEquals(1, opened.size)
        assertEquals(NodeManager.SignInStage.Starting, nodes.signInStage.value)
        nodes.signInPageGone()
        runCurrent()
        assertFalse(nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/later")
        advanceTimeBy(5_000)
        assertEquals(1, opened.size)
    }

    /**
     * Owner mode goes off again only when the page went with Ovenlight's keep-alive: without it
     * Android may have frozen Ovenlight behind the page, so a node still at its sign-in may be one
     * that hasn't heard yet, and the wait ends at once with owner mode on for the Connect card.
     * Kept alive, the wait goes on through the node's next polls, the welcome up with its button
     * idle and no card under it, and owner mode goes off once they still read the sign-in.
     */
    @Test
    fun testAClosedPageUndoesOwnerModeOnlyWhenKeptAlive() = runTest {
        for (keptAlive in listOf(true, false)) {
            val clients = FakeClients()
            val nodes = manager(clients)
            nodes.onSignInPage = { true }
            clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
            nodes.signIn()
            advanceTimeBy(1_500)
            nodes.signInPageOpened(keptAlive)
            nodes.signInPageClosed()
            assertEquals("$keptAlive", keptAlive, nodes.signInPending)
            val launcher = LauncherState(
                ownerEnabled = nodes.ownerEnabled.value, ownerState = nodes.owner.state.value, signInStage = nodes.signInStage.value, ownerWasEnabled = nodes.ownerWasEnabled,
            )
            assertEquals("$keptAlive", keptAlive, launcher.showsWelcome)
            if (keptAlive) {
                assertNull("no Connect card while it waits", launcher.ownerCard)
                assertEquals(SignInButton.Idle, SignInButton.of(nodes.signInStage.value, phoneOffline = false))
            }
            advanceTimeBy(5_000)
            assertFalse("$keptAlive", nodes.signInPending)
            assertEquals("$keptAlive", !keptAlive, nodes.ownerEnabled.value)
        }
    }

    /**
     * Back from a kept-alive page, a new tap before the polls decide starts a new attempt in
     * place of the back-out, keeping what the first tap found was on before it.
     */
    @Test
    fun testAnOlderPageClosingCantUndoANewerTap() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        nodes.signInPageClosed()
        advanceTimeBy(500)
        nodes.signIn()
        runCurrent()
        assertEquals("the page again", 2, opened.size)
        assertFalse("owner mode was off before the first tap", nodes.ownerWasEnabled)
        advanceTimeBy(5_000)
        assertTrue(nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
        nodes.cancelSignIn()
        advanceTimeBy(1_500)
        assertFalse("Cancel undoes the first tap's owner mode", nodes.ownerEnabled.value)
    }

    /**
     * A sign-in begun from an app's Connect cover shows no progress and offers no Cancel, so it
     * ends by itself, owner mode off again: when the node fails, at the 30 second mark, and once
     * the app closes. No page opens after.
     */
    @Test
    fun testASignInFromTheCoverEndsByItself() = runTest {
        for (end in listOf("failed", "limit", "closed")) {
            val clients = FakeClients()
            val nodes = manager(clients)
            val opened = mutableListOf<URI>()
            nodes.onSignInPage = { opened += it; true }
            clients.status[Membership.ownerID] = status("NeedsLogin")
            if (end == "failed") clients.startError = "tsnet: listen failed"
            nodes.signIn(onCover = true)
            when (end) {
                "failed" -> advanceTimeBy(100)
                "limit" -> advanceTimeBy(SIGN_IN_LIMIT_MILLIS + 100)
                else -> {
                    advanceTimeBy(1_500)
                    nodes.signInSurfaceGone()
                }
            }
            assertFalse(end, nodes.signInPending)
            advanceTimeBy(1_500)
            assertFalse(end, nodes.ownerEnabled.value)
            clients.startError = null
            clients.status[Membership.ownerID] = status("NeedsLogin", authURL = "https://login.tailscale.com/a/later")
            advanceTimeBy(5_000)
            assertTrue(end, opened.isEmpty())
        }
    }

    /** Its sheet replaced while the page is open in its tab (an invite arriving, say), the wait ends, owner mode left on for the Connect card. */
    @Test
    fun testAPageReplacedWhileOpenEndsTheWait() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        nodes.signInPageGone()
        runCurrent()
        assertFalse(nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
    }

    /** Signs in to a kept-alive page and returns from it, the node at its sign-in until [after] says otherwise. */
    private suspend fun TestScope.closedPage(clients: FakeClients, nodes: NodeManager, after: String? = null) {
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        after?.let { clients.status[Membership.ownerID] = it }
        nodes.signInPageClosed()
    }

    private fun assertSignedInStill(clients: FakeClients, nodes: NodeManager, what: String) {
        assertTrue("$what: owner mode on", nodes.ownerEnabled.value)
        assertTrue("$what: nothing logged out", clients.nodes.none { it.loggedOut })
    }

    /**
     * Signed in and the page closed by hand while the node still connects, its probes unanswered:
     * the attempt is over, so Join with invite's cancel afterwards leaves the login alone.
     */
    @Test
    fun testASignInEndsOnceTheNodeHoldsALogin() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        closedPage(clients, nodes, after = status("Running", self = ownerSelf, peers = laptop))
        fun connecting() = nodes.owner.state.value.let { it == NodeState.Connecting || it is NodeState.Retrying }
        repeat(30) { if (!connecting()) advanceTimeBy(100) }
        assertTrue("still connecting", connecting())
        assertFalse(nodes.signInPending)
        nodes.cancelSignIn()
        advanceTimeBy(1_500)
        assertSignedInStill(clients, nodes, "cancel after")
    }

    /** A node already past its sign-in ends the attempt as it starts connecting, before its probes answer, so a Cancel then logs nothing out. */
    @Test
    fun testANodeConnectingEndsTheAttempt() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf, peers = laptop)
        nodes.signIn()
        fun connecting() = nodes.owner.state.value.let { it == NodeState.Connecting || it is NodeState.Retrying }
        repeat(30) { if (!connecting()) advanceTimeBy(100) }
        assertTrue("still connecting", connecting())
        assertFalse(nodes.signInPending)
        nodes.cancelSignIn()
        advanceTimeBy(1_500)
        assertSignedInStill(clients, nodes, "cancel while connecting")
    }

    /**
     * Back from the page to a node whose poll fails as Stopped, which a node only reaches once it
     * holds a login: the poll ends the attempt before its failure could back out.
     */
    @Test
    fun testAFailureAfterTheCloseKeepsALogin() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        closedPage(clients, nodes, after = """{"BackendState":"Stopped","HaveNodeKey":true}""")
        advanceTimeBy(1_100)
        assertTrue(nodes.owner.state.value is NodeState.Failed)
        assertFalse(nodes.signInPending)
        advanceTimeBy(1_500)
        assertSignedInStill(clients, nodes, "stopped")
    }

    /** A back-out reads the node first: Cancel the moment after a sign-in reached it logs nothing out. */
    @Test
    fun testCancelReadsTheNodeBeforeLoggingOut() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = false)
        // No poll has read it yet.
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        nodes.cancelSignIn()
        advanceTimeBy(1_500)
        assertFalse(nodes.signInPending)
        assertSignedInStill(clients, nodes, "cancel")
    }

    /**
     * What the Go core reports from control's yes to a fresh login until its first netmap: still
     * NeedsLogin, its sign-in URL reset, no node key saved yet, no user.
     */
    private val loginAccepted = """{"BackendState":"NeedsLogin","AuthURL":"","HaveNodeKey":false}"""

    /** Nothing closed or logged out the owner's node: the one the tap started runs on. */
    private fun assertNodeKept(clients: FakeClients, what: String) {
        assertEquals("$what: one node", 1, clients.nodes.count { it.id == Membership.ownerID })
        assertTrue("$what: never closed", clients.nodes.none { it.closed })
        assertTrue("$what: never logged out", clients.nodes.none { it.loggedOut })
    }

    /**
     * Signed in, and the kept-alive page closed before the node heard: the polls back out, owner
     * mode off for now, and the node runs on, so owner mode is on once it hears, however late.
     */
    @Test
    fun testASignInHeardAfterThePageClosedTurnsOwnerModeOn() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        closedPage(clients, nodes)
        advanceTimeBy(5_000)
        assertFalse(nodes.signInPending)
        assertFalse("backed out", nodes.ownerEnabled.value)
        advanceTimeBy(60_000)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(1_500)
        assertSignedInStill(clients, nodes, "heard late")
        assertNodeKept(clients, "heard late")
    }

    /**
     * A back-out with no sign-in closes nothing, logs nothing out and saves nothing: owner mode is
     * off for this run only. A second tap opens the same page from the same node.
     */
    @Test
    fun testABackOutWithNoSignInClosesNothingAndASecondTapReusesThePage() = runTest {
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = false)
        nodes.cancelSignIn()
        advanceTimeBy(5_000)
        assertFalse(nodes.ownerEnabled.value)
        assertNodeKept(clients, "cancel")
        assertTrue("the switch stays as the tap left it", preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY))
        assertFalse("no mark", nodes.ownerSignOutPending)

        nodes.signIn()
        runCurrent()
        assertEquals("the same page again", listOf(URI(signInPage), URI(signInPage)), opened)
        assertTrue(nodes.ownerEnabled.value)
        assertFalse("owner mode was off for the run", nodes.ownerWasEnabled)
        assertNodeKept(clients, "second tap")
    }

    /**
     * A status read before the node's close and answered after it turns nothing on: a backed-out
     * run's owner mode stays off. The back-out comes before the page arrives, at NeedsLogin with no
     * URL yet, which reads as Starting: the one keyless state the time-away close takes. The close
     * cancelling the poll and the poll's generation check each drop the read alone.
     */
    @Test
    fun testAClosingNodesLastStatusTurnsNothingOn() = runTest {
        val clients = FakeClients()
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val nodes = manager(clients, io = io)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = """{"BackendState":"NeedsLogin","AuthURL":"","HaveNodeKey":false}"""
        nodes.signIn()
        advanceTimeBy(1_500)
        assertEquals(NodeState.Starting, nodes.owner.state.value)
        nodes.cancelSignIn()
        runCurrent()
        assertFalse(nodes.ownerEnabled.value)
        io.holding = true
        // The next poll's read goes to the core and is held there.
        advanceTimeBy(1_000)
        backgroundScope.launch { nodes.closeAll() }
        runCurrent()
        clients.status[Membership.ownerID] = """{"BackendState":"Stopped"}"""
        io.release()
        advanceTimeBy(3_000)
        assertFalse(nodes.ownerEnabled.value)
        assertTrue(clients.nodes.single().closed)
    }

    /**
     * Cancel (which Join with invite goes through) and an app's cover closing, before the landed
     * wait and during it, leave the node alone, and a sign-in that lands then turns owner mode on.
     * A cover's attempt is quiet only until its page opens, so no landed wait is a cover's: the
     * cover closing during one leaves the wait running.
     */
    @Test
    fun testEveryBackOutKeepsTheNodeAndALoginThatLandsTurnsOwnerModeOn() = runTest {
        for (case in listOf("cancel before", "surface before", "cancel during", "surface during")) {
            val clients = FakeClients()
            val nodes = manager(clients)
            nodes.onSignInPage = { true }
            clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
            nodes.signIn(onCover = case == "surface before")
            advanceTimeBy(1_500)
            when (case) {
                "cancel before" -> {
                    nodes.signInPageOpened(keptAlive = false)
                    clients.status[Membership.ownerID] = loginAccepted
                    nodes.cancelSignIn()
                }
                "surface before" -> {
                    clients.status[Membership.ownerID] = loginAccepted
                    nodes.signInSurfaceGone()
                }
                else -> {
                    nodes.signInPageOpened(keptAlive = true)
                    clients.status[Membership.ownerID] = loginAccepted
                    nodes.signInPageClosed()
                    advanceTimeBy(1_500)
                    assertEquals("the landed wait", NodeManager.SignInStage.Starting, nodes.signInStage.value)
                    if (case == "cancel during") nodes.cancelSignIn() else nodes.signInSurfaceGone()
                }
            }
            advanceTimeBy(5_000)
            val waits = case == "surface during"
            assertEquals(case, waits, nodes.signInPending)
            assertEquals(case, waits, nodes.ownerEnabled.value)
            assertNodeKept(clients, case)
            clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
            advanceTimeBy(1_500)
            assertSignedInStill(clients, nodes, case)
        }
    }

    /**
     * The time-away close never takes the owner's node at its sign-in, by the node's own state:
     * its page open, the landed wait, past the wait's mark with no netmap yet, backed out, a page
     * opened outside any attempt, and a close overdue on the return, whose attempt has just ended
     * on a status from before. Polls are paused while away, so the close reads the last one. A
     * signed-in node closes.
     */
    @Test
    fun testAForegroundLeavesANodeAloneWhileItsSignInIsInFlight() = runTest {
        for (case in listOf("page open", "landed wait", "after the mark", "backed out", "outside an attempt", "overdue on the return", "signed in")) {
            val clients = FakeClients()
            val nodes = manager(clients)
            nodes.onSignInPage = { true }
            clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
            if (case == "outside an attempt") {
                nodes.enableOwner()
                advanceTimeBy(2_500)
            } else {
                nodes.signIn()
                advanceTimeBy(1_500)
                nodes.signInPageOpened(keptAlive = case != "overdue on the return")
            }
            when (case) {
                "landed wait", "after the mark" -> {
                    clients.status[Membership.ownerID] = loginAccepted
                    nodes.signInPageClosed()
                    advanceTimeBy(if (case == "landed wait") 1_500 else SIGN_IN_LIMIT_MILLIS + 1_500)
                    assertEquals(case, case == "landed wait", nodes.signInPending)
                }
                "backed out" -> {
                    nodes.signInPageClosed()
                    advanceTimeBy(5_000)
                    assertFalse(nodes.ownerEnabled.value)
                }
                "overdue on the return" -> {
                    nodes.pollingPaused = true
                    // As MainActivity.returnedFromTab: the page went with no keep-alive, so the attempt ends at once.
                    nodes.signInPageClosed()
                    runCurrent()
                    assertFalse(nodes.signInPending)
                }
                "signed in" -> {
                    clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
                    advanceTimeBy(2_500)
                }
            }
            nodes.pollingPaused = true
            // Control says yes while away, and no poll reads it: the close sees the state from before.
            val before = nodes.owner.state.value
            if (case != "signed in") clients.status[Membership.ownerID] = loginAccepted
            advanceTimeBy(5_000)
            assertEquals("$case: stale", before, nodes.owner.state.value)
            nodes.closeAll()
            assertEquals(case, case == "signed in", clients.nodes.single().closed)
            if (case != "signed in") assertNodeKept(clients, case)
        }
    }

    /**
     * At launch the saved switch and the saved state decide together: on with a sign-in on disk,
     * owner mode is on and its node starts; on with none, the folder goes and the switch goes off,
     * with nothing logged out. A sign-in lives in memory till its netmap and a back-out writes
     * nothing, so a death at any point of an attempt leaves one of the two.
     */
    @Test
    fun testALaunchReadsTheSwitchAndTheSavedLoginTogether() = runTest {
        // What the disk holds at each point: after the tap, its page open, a back-out, the landed wait (no key yet), and the netmap.
        val clients = FakeClients()
        val preferences = MemoryStore()
        val nodes = manager(clients, preferences)
        val points = mutableListOf<Pair<Boolean, Boolean>>()
        fun point() {
            points += preferences.getBoolean(NodeManager.OWNER_ENABLED_KEY) to !NodeManager.hasNoLogin(nodes.stateDirectory(Membership.ownerID))
        }
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        point()
        nodes.signInPageOpened(keptAlive = true)
        point()
        nodes.signInPageClosed()
        advanceTimeBy(5_000)
        point()
        clients.status[Membership.ownerID] = loginAccepted
        advanceTimeBy(1_500)
        point()
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        File(nodes.stateDirectory(Membership.ownerID), "tailscaled.state").writeText(savedLogin)
        advanceTimeBy(1_500)
        point()
        assertEquals("the switch is on from the tap, and only the netmap saves a sign-in", listOf(true to false, true to false, true to false, true to false, true to true), points)

        for (saved in listOf(true, false)) {
            val directory = File(folder, "launch-$saved")
            File(directory, Membership.ownerID).mkdirs()
            File(directory, "${Membership.ownerID}/tailscaled.state").writeText(if (saved) savedLogin else """{"_machinekey":"bWs="}""")
            val switch = MemoryStore().apply { putBoolean(NodeManager.OWNER_ENABLED_KEY, true) }
            val relaunched = FakeClients().apply { status[Membership.ownerID] = status("Running", self = ownerSelf) }
            val after = NodeManager(
                relaunched, switch, MembershipStore(File(directory, "Ovenlight").apply { mkdirs() }), directory,
                backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
            )
            assertEquals("saved: $saved", saved, after.ownerEnabled.value)
            assertEquals("saved: $saved", saved, switch.getBoolean(NodeManager.OWNER_ENABLED_KEY))
            assertEquals("saved: $saved", saved, File(directory, Membership.ownerID).exists())
            after.finishSignOut()
            advanceTimeBy(1_500)
            assertTrue("saved: $saved, no logout", relaunched.nodes.none { it.loggedOut })
            assertEquals(saved, after.ownerEnabled.value)
        }
    }

    /** A state folder lost on its own leaves the switch and the tailnet's name: both go, so the phone doesn't read as signed in before. */
    @Test
    fun testALaunchWithNoSavedLoginForgetsTheSavedTailnet() = runTest {
        val directory = File(folder, "lost").apply { mkdirs() }
        val saved = MemoryStore().apply {
            putBoolean(NodeManager.OWNER_ENABLED_KEY, true)
            putString(NodeManager.OWNER_SUFFIX_KEY, "tail1234.ts.net")
        }
        val after = NodeManager(
            FakeClients(), saved, MembershipStore(File(directory, "Ovenlight").apply { mkdirs() }), directory,
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        assertFalse(after.ownerEnabled.value)
        assertNull("the lost tailnet stayed", saved.getString(NodeManager.OWNER_SUFFIX_KEY))
    }

    /**
     * The person's own Sign Out, during an attempt, after one, and after a back-out: it signs out,
     * and the login the node held, heard during the Sign Out too, never turns owner mode back on.
     */
    @Test
    fun testYourOwnSignOutStaysSignedOut() = runTest {
        for (case in listOf("during", "after", "backed out")) {
            val clients = FakeClients()
            val nodes = manager(clients)
            nodes.onSignInPage = { true }
            clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
            nodes.signIn()
            advanceTimeBy(1_500)
            nodes.signInPageOpened(keptAlive = false)
            var onInside: Boolean? = null
            if (case == "backed out") {
                nodes.cancelSignIn()
                advanceTimeBy(1_500)
                assertFalse(nodes.ownerEnabled.value)
                nodes.onOwnerSigningOut = {
                    clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
                    delay(3_000)
                    onInside = nodes.ownerEnabled.value
                }
            } else {
                clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
            }
            if (case == "after") {
                advanceTimeBy(1_500)
                assertFalse(nodes.signInPending)
            }
            nodes.disableOwner()
            advanceTimeBy(5_000)
            if (case == "backed out") assertEquals("within the Sign Out", false, onInside)
            assertFalse(case, nodes.signInPending)
            assertFalse(case, nodes.ownerEnabled.value)
            assertTrue(case, clients.nodes.single().loggedOut)
        }
    }

    /**
     * A landed sign-in whose netmap never comes: busy, slow at 8 seconds, and at 30 owner mode is
     * on with Couldn't connect and Try again, the used page never offered. Try again there waits
     * again and never restarts the node, and the netmap, however late, clears the card.
     */
    @Test
    fun testALandedLoginWaitsAgainAndNeverOffersTheUsedPage() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        clients.status[Membership.ownerID] = loginAccepted
        nodes.signInPageClosed()
        advanceTimeBy(1_500)
        assertEquals(NodeManager.SignInStage.Starting, nodes.signInStage.value)
        assertTrue(SignInButton.of(nodes.signInStage.value, phoneOffline = false).busy)
        advanceTimeBy(SIGN_IN_SLOW_MILLIS)
        assertEquals(NodeManager.SignInStage.Slow, nodes.signInStage.value)
        advanceTimeBy(SIGN_IN_LIMIT_MILLIS - SIGN_IN_SLOW_MILLIS)
        assertFalse("it ends at the 30 second mark", nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
        fun card() = LauncherState(
            ownerEnabled = nodes.ownerEnabled.value, ownerState = nodes.owner.state.value, signInStage = nodes.signInStage.value, ownerWasEnabled = nodes.ownerWasEnabled,
        ).ownerCard
        assertNull("the used page is gone", (nodes.owner.state.value as NodeState.NeedsLogin).url)
        assertEquals(OwnerEmptyState.Failed(tryAgain = true), card())

        nodes.signIn()
        runCurrent()
        assertEquals("Try again waits again", NodeManager.SignInStage.Starting, nodes.signInStage.value)
        advanceTimeBy(SIGN_IN_LIMIT_MILLIS + 100)
        assertFalse(nodes.signInPending)
        assertEquals(OwnerEmptyState.Failed(tryAgain = true), card())
        assertNodeKept(clients, "Try again")
        assertEquals(0, clients.loginRequests)

        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(1_500)
        assertNotEquals(OwnerEmptyState.Failed(tryAgain = true), card())
        assertEquals("the used page never offered again", 1, opened.size)
        assertSignedInStill(clients, nodes, "the netmap")
        assertNodeKept(clients, "the netmap")
    }

    /**
     * A sign-in on a page opened with no attempt under way, as the Connect card, Settings and Set
     * up open the node's page: once its URL goes, the wait is busy with no Couldn't connect before
     * the netmap, and Couldn't connect comes at 30 seconds without one, the node never closed.
     */
    @Test
    fun testALandedLoginIsBusyEverywhereThenCouldntConnect() = runTest {
        for (netmap in listOf(true, false)) {
            val clients = FakeClients()
            val nodes = manager(clients)
            val opened = mutableListOf<URI>()
            nodes.onSignInPage = { opened += it; true }
            clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
            nodes.enableOwner()
            advanceTimeBy(2_500)
            assertFalse(nodes.signInPending)
            fun card() = LauncherState(
                apps = listOf(WebApp(name = "Recipes", startURL = URI("https://recipes.tail0000.ts.net/"), discovered = true)),
                ownerEnabled = nodes.ownerEnabled.value, ownerState = nodes.owner.state.value, signInStage = nodes.signInStage.value, ownerWasEnabled = nodes.ownerWasEnabled,
            ).ownerCard
            assertEquals(OwnerEmptyState.Connect(URI(signInPage)), card())
            clients.status[Membership.ownerID] = loginAccepted
            val name = "netmap: $netmap"
            val recipes = WebApp(name = "Recipes", startURL = URI("https://recipes.tail0000.ts.net/"), discovered = true)
            for (second in 2..if (netmap) 5 else 29) {
                advanceTimeBy(if (second == 2) 2_000 else 1_000)
                val at = "$name, at $second s"
                val state = nodes.owner.state.value
                assertEquals(at, OwnerEmptyState.Connect(null), card())
                assertTrue(at, SignInButton.of(nodes.signInStage.value, phoneOffline = false).busy)
                assertEquals(SetUpStatus.Connecting, SetUpStatus.of(nodes.ownerEnabled.value, state, emptyList()))
                assertEquals(at, "Connecting", state.summary(lockedOut = false, nodes.signInPending))
                assertFalse(at, state.offersReconnect(signedIn = true, nodes.signInPending))
                assertEquals(at, NotConnectedStep.Busy, NotConnectedStep.of(nodes.ownerEnabled.value, state, nodes.signInPending))
                assertNull("$at: an app connects, with no card", NodeActionOverlay.action(state, recipes, nodes.ownerEnabled.value, signInPending = nodes.signInPending))
            }
            if (netmap) clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
            advanceTimeBy(2_000)
            if (netmap) {
                assertFalse(name, nodes.signInPending)
                assertSignedInStill(clients, nodes, name)
            } else {
                val state = nodes.owner.state.value
                assertFalse(name, nodes.signInPending)
                assertEquals(name, OwnerEmptyState.Failed(tryAgain = true), card())
                assertEquals(ConnectionCopy.couldNotConnect, state.summary(lockedOut = false, nodes.signInPending))
                assertTrue("Reconnect, which waits again", state.offersReconnect(signedIn = true, nodes.signInPending))
                assertEquals(NotConnectedStep.TryAgain, NotConnectedStep.of(nodes.ownerEnabled.value, state, nodes.signInPending))
                assertEquals(NodeActionOverlay.Action.Failed(ConnectionCopy.couldNotConnect), NodeActionOverlay.action(state, recipes, nodes.ownerEnabled.value))
                nodes.restart()
                runCurrent()
                assertTrue("Try again and Reconnect wait again", nodes.signInPending)
                assertEquals("Connecting", nodes.owner.state.value.summary(lockedOut = false, nodes.signInPending))
            }
            assertNodeKept(clients, name)
            assertEquals(name, 0, clients.loginRequests)
            assertEquals("$name: no page offered", emptyList<URI>(), opened)
        }
    }

    /**
     * Android only: a renewal, a node with its account and node key that needs a sign-in again
     * (its key expired). Its page and then none is a sign-in control took like any other: the
     * landed wait runs to its 30 second mark, the time-away close leaves the node, nothing asks for
     * a new page, a restart refuses, and only a backend state past NeedsLogin ends it.
     */
    @Test
    fun testARenewalThatLandsWaitsAsAFirstSignInDoes() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        fun renewal(url: String) = status("NeedsLogin", authURL = url, self = ownerSelf).replaceFirst("{", """{"HaveNodeKey":true,""")
        assertTrue(TailnetStatus.decode(renewal(""))!!.let { it.haveNodeKey && it.account != null })
        clients.status[Membership.ownerID] = renewal(signInPage)
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals(NodeState.NeedsLogin(URI(signInPage)), nodes.owner.state.value)
        clients.status[Membership.ownerID] = renewal("")
        advanceTimeBy(1_500)
        assertTrue("the landed wait", nodes.signInPending)
        assertEquals(NodeState.NeedsLogin(null), nodes.owner.state.value)

        nodes.pollingPaused = true
        nodes.closeAll()
        nodes.pollingPaused = false
        assertNodeKept(clients, "the time-away close")
        assertFalse("a restart refuses", nodes.owner.restart())

        advanceTimeBy(SIGN_IN_LIMIT_MILLIS - 4_000)
        assertTrue("still waiting before the mark", nodes.signInPending)
        advanceTimeBy(4_000)
        assertFalse("it ends at the 30 second mark", nodes.signInPending)
        assertTrue(nodes.ownerEnabled.value)
        advanceTimeBy(30_000)
        assertEquals("still landed", NodeState.NeedsLogin(null), nodes.owner.state.value)
        assertEquals("nothing asks for a page", 0, clients.loginRequests)
        assertEquals(emptyList<URI>(), opened)
        assertNodeKept(clients, "past the mark")

        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(1_500)
        assertFalse(nodes.signInPending)
        assertSignedInStill(clients, nodes, "the netmap")
        assertNodeKept(clients, "the netmap")
    }

    /**
     * The page closed while the sign-in lands: the attempt waits past the polls a page closing
     * gets, busy with owner mode on and the node kept, until the node holds the login.
     */
    @Test
    fun testAClosedPageWaitsOutALoginThatLanded() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        clients.status[Membership.ownerID] = loginAccepted
        nodes.signInPageClosed()
        advanceTimeBy((SIGN_IN_CLOSE_POLLS + 2) * 1_000L)
        assertTrue("owner mode on", nodes.ownerEnabled.value)
        assertEquals("the landed wait", NodeManager.SignInStage.Starting, nodes.signInStage.value)
        assertNodeKept(clients, "landed")
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(1_500)
        assertFalse(nodes.signInPending)
        assertSignedInStill(clients, nodes, "the netmap")
        assertNodeKept(clients, "the netmap")
    }

    /**
     * A sign-in lands, on the owner's node, only as it drops a page it offered: the same status
     * from a node just started, before any page, runs no landed wait, and neither does one after
     * the node held its login.
     */
    @Test
    fun testALoginLandsOnlyAfterThePage() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = loginAccepted
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertEquals("a node just started, before any page", NodeState.Starting, nodes.owner.state.value)
        assertFalse("a node just started", nodes.signInPending)
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        advanceTimeBy(1_500)
        assertFalse(nodes.signInPending)
        clients.status[Membership.ownerID] = loginAccepted
        advanceTimeBy(1_500)
        assertTrue("the page went", nodes.signInPending)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(1_500)
        assertFalse("the login is held", nodes.signInPending)
        clients.status[Membership.ownerID] = loginAccepted
        advanceTimeBy(1_500)
        assertFalse("after the login", nodes.signInPending)
    }

    /** A backed-out node whose sign-in landed after the back-out: a tap waits on it, busy, with no new page and no restart, and the netmap ends the wait. */
    @Test
    fun testATapOnABackedOutNodeWhoseSignInLandedWaits() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        val opened = mutableListOf<URI>()
        nodes.onSignInPage = { opened += it; true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = false)
        nodes.cancelSignIn()
        clients.status[Membership.ownerID] = loginAccepted
        advanceTimeBy(1_500)
        assertFalse(nodes.ownerEnabled.value)

        nodes.signIn()
        advanceTimeBy(5_000)
        assertEquals(NodeManager.SignInStage.Starting, nodes.signInStage.value)
        assertEquals("no new page", 1, opened.size)
        assertNodeKept(clients, "tap")
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(1_500)
        assertFalse(nodes.signInPending)
        assertSignedInStill(clients, nodes, "the netmap")
    }

    /**
     * A kept-alive close waits for the node's polls, not a clock: a sign-in that reaches the node
     * two polls after the close, on a slow network, still backs nothing out.
     */
    @Test
    fun testAClosedPageWaitsForASignInAMomentAway() = runTest {
        val clients = FakeClients()
        val nodes = manager(clients)
        nodes.onSignInPage = { true }
        clients.status[Membership.ownerID] = status("NeedsLogin", authURL = signInPage)
        nodes.signIn()
        advanceTimeBy(1_500)
        nodes.signInPageOpened(keptAlive = true)
        nodes.signInPageClosed()
        advanceTimeBy(2_200)
        assertTrue("two polls still at the sign-in", nodes.signInPending)
        clients.status[Membership.ownerID] = status("Running", self = ownerSelf)
        advanceTimeBy(5_000)
        assertFalse(nodes.signInPending)
        assertTrue("signed in after the close", nodes.ownerEnabled.value)
    }
}
