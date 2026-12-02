package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.coroutines.CoroutineContext
import kotlin.time.toJavaDuration
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private val echoInvite = InviteLink.parse(
    URI(
        "ovenlight://join?app=echo-board&control=https%3A%2F%2Fcontrolplane.tailscale.com&host=echo-board.taildef456.ts.net" +
            "&invite=3f9a1c2b7e&key=" + "tskey-auth-" + "kGuest1-NotReal" + "&name=Echo+Board&owner=Riley&to=Sam+Lee&v=1",
    ),
    allowLocalHTTP = false,
)
private const val claimURL = "https://echo-board.taildef456.ts.net/__ovenlight/claim"
private const val echoPushURL = "https://echo-board.taildef456.ts.net/__ovenlight/push"
private const val echoPeer = """"k2":{"HostName":"echo-board","DNSName":"echo-board.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1}"""
private val guestRunning = status("Running", peers = echoPeer, suffix = "taildef456.ts.net")
private val guideInvite = echoInvite.copy(
    app = "house-guide", invite = "5c7e9a1b3d", host = "house-guide.taildef456.ts.net", name = "House Guide",
    key = "tskey-auth-" + "kGuest0-NotReal", to = "Sam",
)
/** A group link to Echo Board: `v=2`, no `to`. */
private val groupInvite = echoInvite.copy(invite = "7a8b9c0d1e", key = "tskey-auth-" + "kGroup1-NotReal", to = "", group = true)
private const val guideClaimURL = "https://house-guide.taildef456.ts.net/__ovenlight/claim"
private const val guidePeer = """"k1":{"HostName":"house-guide","DNSName":"house-guide.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1}"""

/** An invite whose link carries the connector's signing key, so it may open a starter copy. */
private val signedInvite = echoInvite.copy(sign = "tvnueX3C7jpU8KK3qvBfQ666-HH8gQTTXRYK_-rs_jE")

/** Starter copies as a test sets them: [starter] opens for any claim. */
private class FakeStarters : Starters {
    var starter: Mailbox.Starter? = null
    val opened = mutableListOf<PendingClaim>()
    val removed = mutableListOf<UUID>()

    override suspend fun open(claim: PendingClaim): Mailbox.Starter? = starter.also { opened += claim }

    override suspend fun removeCopy(storeID: UUID, unlessShowing: Boolean) {
        removed += storeID
    }
}

/**
 * The phase of the one join with this invite ID, for KeepWarmTests, whose session can move its
 * read to [GuestManager.phase] and drop this.
 */
internal operator fun Map<JoinKey, JoinPhase>.get(inviteID: String): JoinPhase? = entries.singleOrNull { it.key.invite == inviteID }?.value

private fun answer(status: Int, json: String, code: String? = null) =
    FetchResponse(status, json.toByteArray(), if (code == null) emptyMap() else mapOf(ConnectorError.header to code))

private fun bodyOf(request: Request) = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject

/**
 * An admitted guest's answer to each look, null for any other request. A guest node whose look
 * goes unanswered isn't Ready, so it sends no removal, and restarts after a few (GuestSilence).
 */
private fun admitted(request: Request) = if (request.url.encodedPath == "/__ovenlight/whoami") answer(200, "{}") else null

// Android only: iOS doesn't unit test its managers, and the plan asks for the join and claim flow.
/**
 * A main dispatcher that, [frozen], runs nothing, as the cached-app freezer stops Ovenlight with
 * the phone awake: the delays that come due meanwhile all run at [thaw].
 */
@OptIn(InternalCoroutinesApi::class)
private class FreezingDispatcher(private val running: TestDispatcher) : CoroutineDispatcher(), Delay {
    var frozen = false
    private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (frozen) held += context to block else running.dispatch(context, block)
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
        running.scheduleResumeAfterDelay(timeMillis, continuation)

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
        running.invokeOnTimeout(timeMillis, block, context)

    fun thaw() {
        frozen = false
        held.forEach { (context, block) -> running.dispatch(context, block) }
        held.clear()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class GuestManagerTests {
    @get:Rule
    val temp = TemporaryFolder()
    private val folder: File get() = temp.root

    private class Setup(val clients: FakeClients, val nodes: NodeManager, val registry: AppRegistry, val router: Router, val guests: GuestManager)

    private fun TestScope.setup(
        clients: FakeClients = FakeClients(), online: () -> Boolean = { true }, wallClock: () -> Instant = ::savedNow,
        renewPushKey: suspend (WebApp) -> Unit = {}, forgetPush: suspend (WebApp) -> Unit = {}, owesRemoval: (String) -> Boolean = { false },
        deviceRemoved: (String) -> Unit = {}, preferences: KeyValueStore = MemoryStore(), io: CoroutineDispatcher? = null,
        main: CoroutineDispatcher? = null, wiping: (String) -> Unit = {},
    ): Setup {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ovenlight = File(folder, "Ovenlight").apply { mkdirs() }
        val scope = main?.let { CoroutineScope(backgroundScope.coroutineContext + it) } ?: backgroundScope
        val nodes = NodeManager(
            clients, preferences, MembershipStore(ovenlight), File(folder, "tailscale"),
            scope, io ?: dispatcher, { testScheduler.currentTime }, {},
        )
        val registry = offlineRegistry(ovenlight, forgetPush, wiping = wiping)
        val router = Router()
        val guests = GuestManager(
            nodes, registry, router, scope, { testScheduler.currentTime }, {}, isOnline = online, wallClock = wallClock, renewPushKey = renewPushKey,
            owesRemoval = owesRemoval, deviceRemoved = deviceRemoved,
        )
        return Setup(clients, nodes, registry, router, guests)
    }

    /**
     * A setup with Pilot Light's registrations, wired to the guests as the app model wires them.
     * [forgotten] runs once each removed app's registration is forgotten. The keys are read on
     * the test's scheduler, as the nodes' work is: a wait on a thread of their own would let
     * virtual time run on through the nodes' looks, or not, as the threads happened to go.
     */
    private fun TestScope.withPush(keys: PushKeys, now: () -> Instant = Instant::now, forgotten: suspend (WebApp) -> Unit = {}): Pair<Setup, PushRegistration> {
        lateinit var push: PushRegistration
        lateinit var s: Setup
        s = setup(
            forgetPush = {
                push.forget(it, s.registry.apps)
                forgotten(it)
            },
            owesRemoval = { push.owes(it) }, deviceRemoved = { push.deviceRemoved(it) },
        )
        push = PushRegistration(keys, MemoryStore(), s.nodes, backgroundScope, FakeNotices(), FakeAddress(), { s.registry.apps }, now = now, io = StandardTestDispatcher(testScheduler))
        push.onRemovalSettled = { backgroundScope.launch { s.guests.collectOrphans() } }
        backgroundScope.launch { s.registry.appsFlow.drop(1).collect { launch { s.guests.collectOrphans() } } }
        return s to push
    }

    @Test
    fun testAnInviteJoinsClaimsAndAddsTheApp() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request ->
            if (request.url.toString() == claimURL) answer(200, """{"app":"echo-board","appName":"Echo","owner":"Riley Chen"}""") else null
        }
        s.guests.accept(echoInvite)

        val app = s.registry.apps.single()
        assertEquals("Echo", app.name)
        assertEquals("Riley Chen", app.sharedBy)
        assertEquals("echo-board.taildef456.ts.net", app.host)
        val membership = s.nodes.memberships.memberships.single()
        assertEquals(membership.id, app.membershipID)
        assertTrue(membership.joined)
        assertEquals("the invite stops waiting", emptyList<PendingClaim>(), membership.pendingClaims)
        assertEquals("Riley Chen", membership.ownerName)
        assertEquals("an invite's `to` names no one, and the claim answered no name", "", membership.guestName)
        assertEquals(JoinPhase.Joined(app.id), s.guests.phase(echoInvite))

        val claim = s.clients.requests.first { it.url.toString() == claimURL }
        assertEquals("POST", claim.method)
        assertEquals("""{"key":"${echoInvite.key}"}""", Buffer().also { claim.body!!.writeTo(it) }.readUtf8())
        assertTrue("on the membership's own route", s.clients.fetched.filter { it.second == claimURL }.all { it.first == "node-${membership.id}" })
    }

    @Test
    fun testAConnectorThatDoesntKnowTheDeviceYetIsAskedAgain() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        var claims = 0
        s.clients.respond = { request ->
            if (request.url.toString() != claimURL) {
                null
            } else if (++claims < 3) {
                answer(403, """{"error":"unknown caller","code":"unknown_caller"}""")
            } else {
                answer(200, """{}""")
            }
        }
        s.guests.accept(echoInvite)
        assertEquals(3, claims)
        assertEquals("the invite's names stand in for the answer's", listOf("Echo Board"), s.registry.apps.map { it.name })
    }

    @Test
    fun testAUsedKeyFailsAndLeavesNothingBehind() = runTest {
        val s = setup()
        s.clients.anyStatus = status("NeedsLogin", suffix = "")
        s.clients.upError = "tsnet.Up: backend: authkey already used"
        s.guests.accept(echoInvite)

        assertEquals(JoinPhase.Failed(JoinError.KeyUsed), s.guests.phase(echoInvite))
        assertEquals("the membership leaves with its last invite", emptyList<Membership>(), s.nodes.memberships.memberships)
        assertTrue(s.registry.apps.isEmpty())
        assertTrue(s.clients.nodes.all { it.closed })
        assertFalse("its state is deleted", File(folder, "tailscale").listFiles().orEmpty().any())
        assertTrue("nothing was claimed", s.clients.requests.none { it.url.toString() == claimURL })
    }

    /**
     * A join whose membership goes while the join waits leaves no phase, so the link opened
     * again isn't stuck on "Joining…" until a relaunch. Stop Joining can land after a join reads
     * its claim, which then writes a phase with the membership still saved, before the removal
     * Stop Joining started deletes it.
     */
    @Test
    fun testAJoinWhoseMembershipGoesWhileItWaitsLeavesNoPhase() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        val membership = Membership(echoInvite).copy(pendingClaims = listOf(PendingClaim(echoInvite)))
        s.nodes.memberships.upsert(membership)
        var waiting: JoinPhase? = null
        s.clients.onStart = {
            waiting = s.guests.phase(echoInvite)
            s.nodes.memberships.delete(membership.id) // as the removal ends
        }
        s.guests.retry(echoInvite)
        assertEquals("waiting for its node", JoinPhase.Joining, waiting)
        assertNull(s.guests.phase(echoInvite))
    }

    /** Stop Joining while the claim's status read is out sends no claim, so a one-use invite the person declined isn't used. */
    @Test
    fun testStopJoiningDuringTheStatusReadSendsNoClaim() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.clients.onStatus = {
            // The first read once the node has joined is the claim's.
            s.guests.membershipID(echoInvite)?.takeIf { s.nodes.memberships[it]?.joined == true }?.let { id ->
                s.nodes.memberships.update(id) { it.copy(pendingClaims = emptyList()) } // as Stop Joining lands
            }
        }
        s.guests.accept(echoInvite)
        assertEquals("no claim", 0, s.clients.requests.count { it.url.toString() == claimURL })
        assertTrue(s.registry.apps.isEmpty())
        assertNull(s.guests.phase(echoInvite))
    }

    /**
     * Android only: a starter app's owner is only its link's word, and a share being left is
     * going, so neither lends a name the join screen warns about; an app joined does, under its
     * membership's owner name.
     */
    @Test
    fun testAStarterAppOrAShareBeingLeftLendsNoName() = runTest {
        val s = setup()
        val riley = Membership(echoInvite)
        s.nodes.memberships.upsert(riley)
        val borrowed = guideInvite.copy(host = "house-guide.tailevil99.ts.net")
        s.registry.addShared("Echo Board", echoInvite.host, "echo-board", riley.id, "Riley", starterExpires = Instant.now().plusSeconds(3600), starterInvite = echoInvite.invite)!!
        assertFalse("a starter app's owner", s.guests.borrowsAName(borrowed))
        s.registry.addShared("House Guide", guideInvite.host, "house-guide", riley.id, "Riley")!!
        assertTrue("an app joined", s.guests.borrowsAName(borrowed))
        s.nodes.memberships.upsert(riley.copy(leaving = true))
        assertFalse("a share being left", s.guests.borrowsAName(borrowed))
    }

    @Test
    fun testANetworkFailureKeepsTheInviteForTryAgain() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        var claims = 0
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy").also { claims++ } else null }
        val started = testScheduler.currentTime
        s.guests.accept(echoInvite)

        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        assertTrue("it kept trying for the claim's budget", testScheduler.currentTime - started >= Claim.budget.inWholeMilliseconds)
        assertTrue(claims > 3)
        val membership = s.nodes.memberships.memberships.single()
        assertEquals("kept for Try Again", listOf(echoInvite.invite), membership.pendingClaims.map { it.invite.invite })
        assertEquals(echoInvite.invite, s.guests.membershipID(echoInvite)?.let { s.nodes.memberships[it]?.pendingClaims?.single()?.invite?.invite })

        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"appName":"Echo"}""") else null }
        s.guests.retry(echoInvite)
        assertEquals(listOf("Echo"), s.registry.apps.map { it.name })
        assertTrue(s.guests.phase(echoInvite) is JoinPhase.Joined)
    }

    /** The last claim's body, as sent. */
    private fun Setup.lastClaim(): String = Buffer().also { clients.requests.last { it.url.toString() == claimURL }.body!!.writeTo(it) }.readUtf8()

    /** A join held up only by the phone's own network says it waited for nothing: a starter copy wouldn't have shortened it. */
    @Test
    fun testAJoinHeldUpOnlyByThePhonesNetworkSendsNoWait() = runTest {
        var wall = Instant.parse("2026-10-25T09:00:00Z")
        var online = false
        val s = setup(online = { online }, wallClock = { wall })
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"appName":"Echo"}""") else null }
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        wall = wall.plusSeconds(600)
        online = true
        s.guests.retry(echoInvite)
        assertEquals("""{"key":"${echoInvite.key}"}""", s.lastClaim())
    }

    /** Nor does a claim that finds its computer out of reach after the phone lost its network partway through. */
    @Test
    fun testAClaimThatLosesThePhonesNetworkSendsNoWait() = runTest {
        var wall = Instant.parse("2026-10-25T09:00:00Z")
        var online = true
        val s = setup(online = { online }, wallClock = { wall })
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy").also { online = false } else null }
        s.guests.accept(echoInvite) // a pass that ends in retry, offline
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        wall = wall.plusSeconds(600)
        online = true
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"appName":"Echo"}""") else null }
        s.guests.retry(echoInvite)
        assertEquals("""{"key":"${echoInvite.key}"}""", s.lastClaim())
    }

    /**
     * A claim tried again says how long it has waited since it first found its computer out of
     * reach, by the date: not since the invite was accepted, nor since the try.
     */
    @Test
    fun testAClaimTriedAgainSaysHowLongItWaited() = runTest {
        var wall = Instant.parse("2026-10-25T09:00:00Z")
        var online = false
        val s = setup(online = { online }, wallClock = { wall })
        s.clients.anyStatus = guestRunning
        s.guests.accept(echoInvite)
        wall = wall.plusSeconds(300)
        online = true
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        s.guests.retry(echoInvite) // a pass that ends in retry, at 9:05
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        assertEquals("""{"key":"${echoInvite.key}"}""", s.lastClaim())
        wall = wall.plusSeconds(60)
        s.guests.retry(echoInvite)
        wall = wall.plusSeconds(540)
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"appName":"Echo"}""") else null }
        s.guests.retry(echoInvite)
        assertEquals("""{"key":"${echoInvite.key}","waited":600}""", s.lastClaim())
    }

    /** The moment a claim found its computer out of reach goes with its invite: the same link accepted again after Stop Joining waits afresh. */
    @Test
    fun testTheOutOfReachMomentGoesWithItsInvite() = runTest {
        var wall = Instant.parse("2026-10-25T09:00:00Z")
        var online = true
        val s = setup(online = { online }, wallClock = { wall })
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        s.guests.cancel(echoInvite)
        online = false
        s.guests.accept(echoInvite)
        wall = wall.plusSeconds(600)
        online = true
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"appName":"Echo"}""") else null }
        s.guests.retry(echoInvite)
        assertEquals("""{"key":"${echoInvite.key}"}""", s.lastClaim())
    }

    @Test
    fun testAKeyFromAnotherNetworkLogsOutWithoutClaiming() = runTest {
        val s = setup()
        s.clients.anyStatus = status("Running", suffix = "tail0000.ts.net")
        s.guests.accept(echoInvite)

        assertEquals(JoinPhase.Failed(JoinError.WrongNetwork), s.guests.phase(echoInvite))
        assertTrue("this join registered the node, so it logs out", s.clients.nodes.single().loggedOut)
        assertTrue(s.clients.requests.none { it.url.toString() == claimURL })
        assertTrue(s.nodes.memberships.memberships.isEmpty())
    }

    @Test
    fun testTheConnectorsRefusalIsFinal() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request ->
            if (request.url.toString() == claimURL) answer(403, """{"error":"used","code":"used_elsewhere"}""") else null
        }
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.UsedOnAnotherDevice), s.guests.phase(echoInvite))
        assertEquals("asked once", 1, s.clients.requests.count { it.url.toString() == claimURL })
        assertTrue(s.nodes.memberships.memberships.isEmpty())
    }

    @Test
    fun testCancelingWhileClaimingAddsNothing() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        val accepting = backgroundScope.launch { s.guests.accept(echoInvite) }
        advanceTimeBy(3_000)
        assertEquals(JoinPhase.Claiming, s.guests.phase(echoInvite))
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.guests.cancel(echoInvite)
        advanceTimeBy(30_000)
        assertTrue(accepting.isCompleted)
        assertTrue(s.registry.apps.isEmpty())
        assertNull(s.guests.phase(echoInvite))
        assertTrue("left with nothing, the membership goes", s.nodes.memberships.memberships.isEmpty())
    }

    @Test
    fun testAnInviteForTheOwnersOwnTailnetIsTheirOwnApp() = runTest {
        val s = setup()
        s.clients.status[Membership.ownerID] = status(
            "Running",
            self = """"Self":{"HostName":"phone","DNSName":"pixel.taildef456.ts.net.","OS":"android","Online":true,"UserID":1},""",
            suffix = "taildef456.ts.net",
        )
        s.nodes.enableOwner()
        advanceTimeBy(1_500)
        assertEquals(Preflight.Refused(JoinError.OwnApp), s.guests.preflight(echoInvite))
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.OwnApp), s.guests.phase(echoInvite))
        assertTrue(s.nodes.memberships.memberships.isEmpty())
    }

    /** Before the owner's node reports, as at a cold start, the tailnet it last reported is still the owner's own. */
    @Test
    fun testTheOwnersOwnTailnetIsKnownBeforeTheNodeReports() = runTest {
        val preferences = MemoryStore().apply {
            putBoolean(NodeManager.OWNER_ENABLED_KEY, true)
            putString(NodeManager.OWNER_SUFFIX_KEY, "taildef456.ts.net")
        }
        // Signed in at an earlier launch.
        File(folder, "tailscale/${Membership.ownerID}").mkdirs()
        File(folder, "tailscale/${Membership.ownerID}/tailscaled.state").writeText("""{"_machinekey":"bWs=","_profiles":"e30="}""")
        val s = setup(preferences = preferences)
        assertNull(s.nodes.owner.status.value)
        assertEquals(Preflight.Refused(JoinError.OwnApp), s.guests.preflight(echoInvite))
    }

    /** A link naming the address of another owner's app on this phone is refused before joining: one host belongs to one membership. */
    @Test
    fun testAnInviteForAnotherOwnersAddressIsRefused() = runTest {
        val s = setup()
        val held = s.registry.addShared("Echo Board", echoInvite.host, "echo-board", UUID.randomUUID().toString(), "Kim")!!
        assertEquals(Preflight.Refused(JoinError.WrongNetwork), s.guests.preflight(echoInvite))
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.WrongNetwork), s.guests.phase(echoInvite))
        assertNull("no membership waits on it", s.guests.membershipID(echoInvite))
        assertTrue(s.clients.requests.isEmpty())
        assertEquals(
            "It didn’t lead to Riley’s Echo Board, so Ovenlight added nothing. Ask Riley for a new one.",
            JoinError.WrongNetwork.message("Riley", "Echo Board"),
        )
        s.guests.cancel(echoInvite)
        s.registry.remove(held.id)
        assertEquals(Preflight.Ready, s.guests.preflight(echoInvite))
    }

    @Test
    fun testTheOwnerStoppingSharingTakesTheAppAway() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.guests.accept(echoInvite)
        val app = s.registry.apps.single()
        s.router.open(app)
        s.router.appAppeared()

        // The connector now says this device isn't invited, which the node's next look finds.
        s.clients.respond = { request ->
            if (request.url.encodedPath == "/__ovenlight/whoami") answer(403, """{"error":"not invited","code":"not_invited"}""") else null
        }
        advanceTimeBy(5_000)
        assertNull("the app closes", s.router.openApp.value)
        assertTrue(s.registry.apps.isEmpty())
        assertTrue("its membership leaves with it", s.nodes.memberships.memberships.isEmpty())
        assertTrue(s.clients.nodes.single().loggedOut)
        assertNull("the notice waits for the app to go", s.guests.notice.value)
        s.router.appDismissed()
        assertEquals(ConnectionCopy.noLongerShared(listOf("Echo Board"), "Riley"), s.guests.notice.value?.message)
    }

    /** A tile added by its address after the pass that found it unpublished began stays: the list as it is now decides. */
    @Test
    fun testATileAddedByItsAddressDuringThePassIsKept() = runTest {
        val s = setup()
        s.registry.mergeDiscovered(listOf(DiscoveredApp("notes.tailabc123.ts.net", OvenlightManifest(name = "Notes", version = 1))))
        val taken = s.registry.apps.single()
        s.registry.add(URI("https://notes.tailabc123.ts.net/"))
        s.guests.unpublished(listOf(taken))
        runCurrent()
        assertEquals(listOf(true), s.registry.apps.map { it.addedByAddress })
        assertNull(s.guests.notice.value)
    }

    /**
     * An app its computer no longer publishes leaves the owner's phone as a guest's does when
     * sharing ends: it closes, its data goes, and the person is told once. Its host isn't
     * dismissed, so publishing it again brings the tile back.
     */
    @Test
    fun testAnUnpublishedAppGoesAndComesBackWhenPublishedAgain() = runTest {
        val wiped = mutableListOf<String>()
        val s = setup(wiping = { wiped += it })
        val found = DiscoveredApp("notes.tailabc123.ts.net", OvenlightManifest(name = "Notes", version = 1))
        s.registry.mergeDiscovered(listOf(found))
        val app = s.registry.apps.single()
        s.router.open(app)
        s.router.appAppeared()
        s.guests.unpublished(listOf(app))
        s.guests.unpublished(listOf(app))
        runCurrent()
        assertNull("the app closes", s.router.openApp.value)
        assertTrue(s.registry.apps.isEmpty())
        assertEquals(listOf("clear ${app.dataStoreID}", "delete ${app.dataStoreID}"), wiped)
        assertNull("the notice waits for the app to go", s.guests.notice.value)
        s.router.appDismissed()
        assertEquals(Notice.unpublished(listOf("Notes")).message, s.guests.notice.value?.message)
        s.guests.notice.value = null
        s.guests.showWaitingNotice()
        assertNull("said once", s.guests.notice.value)

        s.registry.mergeDiscovered(listOf(found))
        assertEquals(listOf("Notes"), s.registry.apps.map { it.name })
    }

    @Test
    fun testTheUnpublishedNoticesWords() {
        val one = Notice.unpublished(listOf("Notes"))
        assertEquals("Notes is no longer published", one.title)
        assertEquals("Your computer no longer publishes Notes, so Ovenlight removed it and everything it stored on this phone. Publish it again to bring it back here.", one.message)
        val two = Notice.unpublished(listOf("Notes", "Coach"))
        assertEquals("Apps no longer published", two.title)
        assertEquals("Your computer no longer publishes Notes and Coach, so Ovenlight removed them and everything they stored on this phone. Publish one again to bring it back here.", two.message)
    }

    /** Stopping sharing deletes the app's data store, and the copy kept with it, at once (KeepWarmTests has the copy). */
    @Test
    fun testRemovingASharedAppDeletesItsDataStore() = runTest {
        val wiped = mutableListOf<String>()
        val s = setup(wiping = { wiped += it })
        val app = s.registry.addShared("Echo Board", "echo-board.tailabc123.ts.net", "echo-board", UUID.randomUUID().toString(), "Riley")!!
        s.guests.accessEnded(listOf(app))
        runCurrent()
        assertTrue(s.registry.apps.isEmpty())
        assertEquals(listOf("clear ${app.dataStoreID}", "delete ${app.dataStoreID}"), wiped)
    }

    /** Android only: shares ending together all leave the list before the first one's data store clears, and the stores clear in turn. */
    @Test
    fun testSharesEndingTogetherAllLeaveTheListFirst() = runTest {
        lateinit var registry: AppRegistry
        val wiped = mutableListOf<String>()
        val listed = mutableListOf<String>()
        val s = setup(wiping = { wiped += it; listed += registry.apps.map { app -> app.name } })
        registry = s.registry
        val riley = s.registry.addShared("Echo Board", "echo-board.tailabc123.ts.net", "echo-board", UUID.randomUUID().toString(), "Riley")!!
        val kim = s.registry.addShared("Notes", "notes.tail0000.ts.net", "notes", UUID.randomUUID().toString(), "Kim")!!
        s.guests.accessEnded(listOf(riley, kim))
        runCurrent()
        assertEquals(emptyList<String>(), listed)
        val stores = listOf(riley.dataStoreID, kim.dataStoreID)
        assertEquals(stores.flatMap { listOf("clear $it", "delete $it") }, wiped)
    }

    /** Two shares ending together are each said: the second waits for the first to be answered. */
    @Test
    fun testTwoSharesEndingTogetherAreEachSaid() = runTest {
        val s = setup()
        // Under a sheet, so both notices wait for it to close, as with an app open.
        s.router.present(RootSheet.Settings())
        s.router.sheetAppeared()
        val riley = s.registry.addShared("Echo Board", "echo-board.tailabc123.ts.net", "echo-board", UUID.randomUUID().toString(), "Riley")!!
        val kim = s.registry.addShared("Notes", "notes.tail0000.ts.net", "notes", UUID.randomUUID().toString(), "Kim")!!
        s.guests.accessEnded(listOf(riley))
        s.guests.accessEnded(listOf(kim))
        runCurrent()
        s.router.sheet.value = null
        s.router.sheetDismissed()
        assertEquals("the second replaced the first", ConnectionCopy.noLongerShared(listOf("Echo Board"), "Riley"), s.guests.notice.value?.message)
        s.guests.notice.value = null
        s.guests.showWaitingNotice()
        assertEquals(ConnectionCopy.noLongerShared(listOf("Notes"), "Kim"), s.guests.notice.value?.message)
        s.guests.notice.value = null
        s.guests.showWaitingNotice()
        assertNull(s.guests.notice.value)
    }

    /** A join that fails for good with its screen closed says why once the screens have closed; with its screen open, the screen does. */
    @Test
    fun testAJoinThatFailsWithItsScreenClosedSaysWhy() = runTest {
        val s = setup()
        s.clients.anyStatus = status("NeedsLogin", suffix = "")
        s.clients.upError = "tsnet.Up: backend: authkey already used"
        s.router.present(RootSheet.Join(JoinRequest(Result.success(echoInvite))))
        s.router.sheetAppeared()
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.KeyUsed), s.guests.phase(echoInvite))
        assertNull("its screen says so itself", s.guests.notice.value)

        s.router.sheet.value = null
        s.router.sheetDismissed()
        s.guests.accept(echoInvite)
        assertEquals("This invite was already used", s.guests.notice.value?.title)
        assertEquals("Each invite works once. Ask Riley for a new one.", s.guests.notice.value?.message)
    }

    /**
     * A taken name sends the person back to the name field, and the join waits for another, sent
     * from the same phone; the phone is then called what the connector answered.
     */
    @Test
    fun testATakenNameAsksAgainAndKeepsTheJoinWaiting() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        val sent = mutableListOf<String?>()
        s.clients.respond = { request ->
            if (request.url.toString() != claimURL) {
                null
            } else {
                val name = (ovenlightJSON.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()) as JsonObject)["name"]
                    ?.let { (it as JsonPrimitive).content }
                sent += name
                if (name == "Annie") {
                    answer(409, """{"error":"someone here is already called \"annie\"; join under another name","code":"name_taken"}""")
                } else {
                    answer(200, """{"name":"$name","app":"echo-board","appName":"Echo Board","owner":"Riley"}""")
                }
            }
        }
        s.guests.accept(groupInvite, name = "Annie")
        assertEquals(JoinPhase.NameTaken("Annie"), s.guests.phase(groupInvite))
        val membership = s.nodes.memberships.memberships.single()
        assertEquals("still waiting", "Annie", membership.pendingClaims.single().name)
        assertTrue(s.registry.apps.isEmpty())
        val notice = s.guests.notice.value!!
        assertEquals(ConnectionCopy.nameTakenTitle, notice.title)
        assertEquals("Someone already joined as Annie. Try another name, like adding a last initial.", notice.message)
        assertEquals("it brings back the name field", groupInvite, notice.invite)
        assertNull("its screen asks itself", Notice.nameTaken("Annie", groupInvite, screenShown = true))

        s.guests.resumePending()
        advanceTimeBy(5_000)
        assertEquals("a taken name isn't sent again by itself", listOf<String?>("Annie"), sent)

        s.guests.rename(groupInvite, "Annie B")
        assertEquals(listOf<String?>("Annie", "Annie B"), sent)
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(groupInvite))
        assertEquals("from the same phone", listOf(membership.id), s.nodes.memberships.memberships.map { it.id })
        assertEquals("Annie B", s.nodes.memberships.memberships.single().guestName)
        assertEquals("Annie B", s.guests.knownName(groupInvite))
    }

    /**
     * A taken name is saved with its claim, so after a relaunch the join still waits for
     * another name and says why, rather than sending the taken one again.
     */
    @Test
    fun testATakenNameStillWaitsForAnotherAfterARelaunch() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        val sent = mutableListOf<String?>()
        s.clients.respond = { request ->
            if (request.url.toString() != claimURL) {
                null
            } else {
                val name = (ovenlightJSON.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()) as JsonObject)["name"]
                    ?.let { (it as JsonPrimitive).content }
                sent += name
                if (name == "Annie") {
                    answer(409, """{"error":"someone here is already called \"annie\"; join under another name","code":"name_taken"}""")
                } else {
                    answer(200, """{"name":"$name","app":"echo-board","appName":"Echo Board","owner":"Riley"}""")
                }
            }
        }
        s.guests.accept(groupInvite, name = "Annie")

        // A new process: what was saved, and nothing else.
        val again = setup(FakeClients().apply { anyStatus = guestRunning; respond = s.clients.respond })
        again.guests.resumePending()
        advanceTimeBy(5_000)
        assertEquals("the taken name went again", listOf<String?>("Annie"), sent)
        assertEquals(JoinPhase.NameTaken("Annie"), again.guests.phase(groupInvite))

        again.guests.rename(groupInvite, "Annie B")
        advanceTimeBy(5_000)
        assertEquals(listOf<String?>("Annie", "Annie B"), sent)
        assertEquals(JoinPhase.Joined(again.registry.apps.single().id), again.guests.phase(groupInvite))
    }

    /** The name goes with the pending join, saved, so a join resumed after Ovenlight was closed still sends it. */
    @Test
    fun testATypedNameRidesWithAJoinThatResumes() = runTest {
        var online = false
        val s = setup(online = { online })
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"name":"Annie"}""") else null }
        s.guests.accept(groupInvite, name = "Annie")
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(groupInvite))
        val saved = MembershipStore(File(folder, "Ovenlight")).memberships.single().pendingClaims.single()
        assertEquals("kept for Try again", "Annie", saved.name)
        assertTrue(saved.invite.isGroup)

        online = true
        s.guests.resumePending()
        advanceTimeBy(5_000)
        val claim = s.clients.requests.last { it.url.toString() == claimURL }
        assertEquals("""{"key":"${groupInvite.key}","name":"Annie"}""", Buffer().also { claim.body!!.writeTo(it) }.readUtf8())
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(groupInvite))
    }

    /**
     * Kim waits on Riley's invite for her when she opens his group link: her claim stays first,
     * and the group's waits behind it rather than registering the phone again. The name field
     * starts empty: an invite's `to` names no one until its claim lands. Withdrawing hers lets
     * the group's go on, registering the phone with the group's key as a node with no app.
     */
    @Test
    fun testAGroupLinkWaitsBehindAClaimThatWaits() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        val notesClaimURL = "https://notes.taildef456.ts.net/__ovenlight/claim"
        s.clients.respond = { request -> if (request.url.toString() == notesClaimURL) answer(200, """{"name":"Kim"}""") else null }
        val personal = echoInvite.copy(to = "Kim")
        val group = groupInvite.copy(app = "notes", host = "notes.taildef456.ts.net", name = "Notes")
        s.guests.accept(personal)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(personal))
        assertNull("the name field starts empty", s.guests.knownName(group))
        val first = s.clients.nodes.last()

        s.guests.accept(group, name = "Kim")
        advanceTimeBy(60_000)
        assertEquals("it waits, kept for later", JoinPhase.Failed(JoinError.Network), s.guests.phase(group))
        assertEquals("hers went first", JoinPhase.Failed(JoinError.Network), s.guests.phase(personal))
        val membershipID = s.guests.membershipID(personal)!!
        assertEquals(listOf(personal.invite, group.invite), s.nodes.memberships[membershipID]?.pendingClaims?.map { it.invite.invite })
        assertFalse("the phone isn't registered again", first.loggedOut)
        assertTrue(s.clients.requests.none { it.url.toString() == notesClaimURL })

        s.guests.cancel(personal)
        advanceTimeBy(60_000)
        assertTrue("now the only claim, it registers the phone with the group's key", first.loggedOut)
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(group))
        assertEquals(membershipID, s.registry.apps.single().membershipID)
        assertEquals("Kim", s.guests.knownName(group))
    }

    /**
     * A group claim behind one whose name was taken waits for that one's rename, which carries
     * it on, rather than failing as if the network were down.
     */
    @Test
    fun testAClaimBehindATakenNameWaitsForTheRename() = runTest {
        val s = setup()
        val notesPeer = """"k3":{"HostName":"notes","DNSName":"notes.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        s.clients.anyStatus = status("Running", peers = "$echoPeer,$notesPeer", suffix = "taildef456.ts.net")
        val notesClaimURL = "https://notes.taildef456.ts.net/__ovenlight/claim"
        s.clients.respond = { request ->
            val url = request.url.toString()
            val name = if (url == claimURL || url == notesClaimURL) bodyOf(request)["name"]?.jsonPrimitive?.content else null
            when {
                url == notesClaimURL -> answer(200, """{"name":"$name"}""")
                url != claimURL -> null
                name == "Annie" -> answer(409, """{"error":"someone here is already called \"annie\"; join under another name","code":"name_taken"}""")
                else -> answer(200, """{"name":"$name","app":"echo-board","appName":"Echo Board","owner":"Riley"}""")
            }
        }
        val notes = groupInvite.copy(invite = "8b9c0d1e2f", app = "notes", host = "notes.taildef456.ts.net", name = "Notes")
        s.guests.accept(groupInvite, name = "Annie")
        assertEquals(JoinPhase.NameTaken("Annie"), s.guests.phase(groupInvite))

        s.guests.accept(notes, name = "Annie")
        advanceTimeBy(60_000)
        assertEquals("one network, one membership", s.guests.membershipID(groupInvite), s.guests.membershipID(notes))
        assertEquals(JoinPhase.NameTaken("Annie"), s.guests.phase(groupInvite))
        assertEquals("it waits for the rename", JoinPhase.Joining, s.guests.phase(notes))
        assertTrue(s.clients.requests.none { it.url.toString() == notesClaimURL })

        s.guests.rename(groupInvite, "Annie B")
        advanceTimeBy(60_000)
        val added = s.registry.apps.single { Discovery.normalizedHost(it.host) == notes.host }
        assertEquals("the rename carried it on", JoinPhase.Joined(added.id), s.guests.phase(notes))
    }

    /**
     * A group claim accepted while the one before it is under way, which then ends with its
     * name taken, waits for that one's rename too, rather than failing as if the network were down.
     */
    @Test
    fun testAClaimBehindAnInFlightClaimThatEndsNameTakenWaits() = runTest {
        val s = setup()
        val notesPeer = """"k3":{"HostName":"notes","DNSName":"notes.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        s.clients.anyStatus = status("Running", peers = "$echoPeer,$notesPeer", suffix = "taildef456.ts.net")
        val notesClaimURL = "https://notes.taildef456.ts.net/__ovenlight/claim"
        s.clients.respond = { request ->
            val url = request.url.toString()
            val name = if (url == claimURL || url == notesClaimURL) bodyOf(request)["name"]?.jsonPrimitive?.content else null
            when {
                url == notesClaimURL -> answer(200, """{"name":"$name"}""")
                url != claimURL -> null
                name == "Annie" -> answer(409, """{"error":"someone here is already called \"annie\"; join under another name","code":"name_taken"}""")
                else -> answer(200, """{"name":"$name","app":"echo-board","appName":"Echo Board","owner":"Riley"}""")
            }
        }
        val held = CompletableDeferred<Unit>()
        s.clients.beforeAnswer = { if (s.clients.requests.last().url.toString() == claimURL && !held.isCompleted) held.await() }
        val notes = groupInvite.copy(invite = "8b9c0d1e2f", app = "notes", host = "notes.taildef456.ts.net", name = "Notes")
        val first = backgroundScope.launch { s.guests.accept(groupInvite, name = "Annie") }
        advanceTimeBy(5_000)
        assertTrue("the first claim is under way", s.clients.requests.any { it.url.toString() == claimURL })

        s.guests.accept(notes, name = "Annie")
        assertEquals(JoinPhase.Joining, s.guests.phase(notes))
        held.complete(Unit)
        first.join()
        advanceTimeBy(60_000)
        assertEquals(JoinPhase.NameTaken("Annie"), s.guests.phase(groupInvite))
        assertEquals("it waits for the rename", JoinPhase.Joining, s.guests.phase(notes))
        assertTrue(s.clients.requests.none { it.url.toString() == notesClaimURL })

        s.guests.rename(groupInvite, "Annie B")
        advanceTimeBy(60_000)
        val added = s.registry.apps.single { Discovery.normalizedHost(it.host) == notes.host }
        assertEquals("the rename carried it on", JoinPhase.Joined(added.id), s.guests.phase(notes))
    }

    /**
     * A group join whose logout to register again won't end says Ovenlight is stuck, rather
     * than joining for good, and keeps the invite for the relaunch that ends it.
     */
    @Test
    fun testAGroupJoinWhoseLogoutIsStuckSaysSo() = runTest {
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val s = setup(io = io)
        s.clients.anyStatus = guestRunning
        val membership = Membership(groupInvite).copy(joined = true)
        s.nodes.memberships.upsert(membership)
        s.nodes.guestNode(membership.id)!!.start()
        s.clients.onLogout = { io.holding = true }

        val accepting = backgroundScope.launch { s.guests.accept(groupInvite, name = "Annie") }
        advanceTimeBy(46_000)
        assertTrue("the join waited on the logout for good", accepting.isCompleted)
        assertEquals(JoinPhase.Failed(JoinError.Stuck), s.guests.phase(groupInvite))
        assertEquals("Can’t finish joining Riley’s Echo Board", JoinError.Stuck.title("Riley", "Echo Board"))
        assertEquals(ConnectionCopy.stuck, JoinError.Stuck.message("Riley", "Echo Board"))
        assertEquals("the invite waits for the relaunch", membership.id, s.guests.membershipID(groupInvite))
        io.release()
        advanceTimeBy(1_000)
    }

    /**
     * A group join's logout that ends after Ovenlight was frozen past its limit, with the phone
     * awake, isn't stuck: the time frozen counts once, as one tick.
     */
    @Test
    fun testAJoinAwayPastTheLogoutLimitIsntStuck() = runTest {
        val io = WedgingDispatcher(StandardTestDispatcher(testScheduler))
        val main = FreezingDispatcher(StandardTestDispatcher(testScheduler))
        val s = setup(io = io, main = main)
        s.clients.anyStatus = guestRunning
        val membership = Membership(groupInvite).copy(joined = true)
        s.nodes.memberships.upsert(membership)
        s.nodes.guestNode(membership.id)!!.start()
        s.clients.onLogout = { io.holding = true }

        backgroundScope.launch(main) { s.guests.accept(groupInvite, name = "Annie") }
        advanceTimeBy(1_000)
        // Frozen past the logout's 45 s, as the cached-app freezer holds Ovenlight away, and the logout ends just after.
        main.frozen = true
        advanceTimeBy(46_000)
        main.thaw()
        io.release()
        advanceTimeBy(1_000)
        assertNotEquals("the time frozen made it stuck", JoinPhase.Failed(JoinError.Stuck), s.guests.phase(groupInvite))
        assertTrue("the logout didn't end", s.clients.nodes.first().loggedOut)
    }

    /**
     * A claim whose app couldn't be saved stays, as one the network stopped, rather than ending
     * as joined with nothing on disk: the connector answers this device's claim again.
     */
    @Test
    fun testAJoinWhoseSaveFailsKeepsItsClaim() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        val ovenlight = File(folder, "Ovenlight")
        s.clients.respond = { request ->
            if (request.url.toString() == claimURL) {
                ovenlight.setWritable(false)
                answer(200, "{}")
            } else {
                null
            }
        }
        try {
            s.guests.accept(echoInvite)
            assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
            assertEquals("kept", listOf(echoInvite.invite), s.nodes.memberships.memberships.single().pendingClaims.map { it.invite.invite })
            assertTrue(s.registry.apps.isEmpty())
        } finally {
            ovenlight.setWritable(true)
        }
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.guests.resumePending()
        advanceTimeBy(5_000)
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(echoInvite))
        assertEquals(listOf("Echo Board"), offlineRegistry(ovenlight).apps.map { it.name })
    }

    /** A look takes the name whoami gives this phone's person, so a move's rename reaches "You joined as" and the next group link's name field. */
    @Test
    fun testALookTakesThePersonsNameNow() = runTest {
        val s = setup(online = { false })
        s.guests.accept(echoInvite)
        val membershipID = s.guests.membershipID(echoInvite)!!
        assertNull(s.guests.knownName(echoInvite))
        s.nodes.guestNode(membershipID)!!.onGuestName("Annie")
        assertEquals("Annie", s.guests.knownName(echoInvite))
        assertEquals("Annie", MembershipStore(File(folder, "Ovenlight"))[membershipID]?.guestName)
    }

    /** With no network, a join says so at once rather than after the wait, keeps the invite, and goes on once there is one. */
    @Test
    fun testJoiningOfflineFailsAtOnce() = runTest {
        var online = false
        val s = setup(online = { online })
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        val started = testScheduler.currentTime
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        assertTrue("at once", testScheduler.currentTime - started < 1_000)
        assertEquals("kept for Try again", listOf(echoInvite.invite), s.nodes.memberships.memberships.single().pendingClaims.map { it.invite.invite })
        assertTrue(s.registry.apps.isEmpty())

        online = true
        s.guests.resumePending()
        advanceTimeBy(5_000)
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(echoInvite))
    }

    /**
     * An invite for an app already here that can't be claimed yet, as with its computer
     * asleep, waits for it, rather than going as an old link's does.
     */
    @Test
    fun testAnInviteForAnAppHereWaitsForItsComputer() = runTest {
        val s = setup(online = { false })
        val first = echoInvite
        s.guests.accept(first)
        val membershipID = s.guests.membershipID(first)!!
        val app = s.registry.addShared("Echo Board", first.host, "echo-board", membershipID, "Riley")!!
        val again = echoInvite.copy(invite = "4b8d2e6f1a", key = "tskey-auth-" + "kGuest2-NotReal")
        s.guests.accept(again)
        assertEquals(JoinPhase.Joined(app.id), s.guests.phase(again))
        assertEquals(
            "kept for when its computer wakes", listOf(first.invite, again.invite),
            s.nodes.memberships[membershipID]?.pendingClaims?.map { it.invite.invite },
        )
    }

    /** The same invite accepted while a leave logs the node out joins again: the leave's end takes only the membership it left. */
    @Test
    fun testAnInviteAcceptedWhileALeaveEndsKeepsItsMembership() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.guests.accept(echoInvite)
        runCurrent()
        val left = s.nodes.memberships.memberships.single().id
        var again: Job? = null
        s.clients.onLogout = { if (again == null) again = backgroundScope.launch { s.guests.accept(echoInvite) } }
        s.guests.leave(left)
        again!!.join()
        runCurrent()
        val joined = s.nodes.memberships.all.single()
        assertNotEquals(left, joined.id)
        assertEquals(listOf(joined.id), s.registry.apps.map { it.membershipID })
    }

    /**
     * Leaving, or removing the last app held from an owner, tells each app's connector to forget
     * this phone through the membership's node, which stays, out of every screen, until it has:
     * a computer asleep takes the removal at a later look, and only then does the node log out.
     * One never taken is given up on after 30 days, and the node goes then.
     */
    @Test
    fun testALeaveStillTellsTheConnector() = runTest {
        var clock = Instant.parse("2026-10-27T08:00:00Z")
        val keys = PushKeys(File(folder, "push-keys.json"), KeySeal.random(), FakeSealing())
        val (s, push) = withPush(keys, now = { clock })
        s.clients.anyStatus = guestRunning
        var asleep = true
        val removals = mutableListOf<JsonObject>()
        s.clients.respond = { request ->
            when (request.url.toString()) {
                claimURL -> answer(200, "{}")
                echoPushURL -> {
                    removals += bodyOf(request)
                    if (asleep) null else answer(200, "{}")
                }
                else -> admitted(request)
            }
        }
        s.guests.accept(echoInvite)
        val app = s.registry.apps.single()
        keys.key(app.host, owner = false, create = true)
        val left = s.nodes.memberships.memberships.single().id
        s.guests.leave(left)
        runCurrent()
        assertEquals("out of every screen", emptyList<Membership>(), s.nodes.memberships.memberships)
        assertNotNull("its node is kept for the removal", s.nodes.guestNode(left))
        assertFalse(s.clients.nodes.single().loggedOut)

        // A later look, with the computer awake.
        asleep = false
        push.registerAll()
        runCurrent()
        assertEquals(JsonPrimitive(true), removals.last()["remove"])
        assertNull("then it logs out", s.nodes.guestNode(left))
        assertTrue(s.clients.nodes.single().loggedOut)
        assertEquals(emptyList<Membership>(), s.nodes.memberships.all)

        // Its last app removed, with the computer asleep for good.
        asleep = true
        s.guests.accept(echoInvite.copy(invite = "4b8d2e6f1a", key = "tskey-auth-" + "kGuest2-NotReal"))
        val again = s.registry.apps.single()
        keys.key(again.host, owner = false, create = true)
        val emptied = s.nodes.memberships.memberships.single().id
        s.registry.remove(again.id)
        runCurrent()
        assertEquals(emptyList<Membership>(), s.nodes.memberships.memberships)
        assertNotNull(s.nodes.guestNode(emptied))
        clock += 30.days.toJavaDuration()
        push.registerAll()
        runCurrent()
        assertNull("given up on after 30 days", s.nodes.guestNode(emptied))
        assertTrue(s.clients.nodes.last().loggedOut)
    }

    /**
     * Invited again after leaving, while the removal is still owed: the phone joins as a new one,
     * never through the membership kept to send the removal, which finishes it from its own node.
     * Nothing of the old one names the new join (PushRegistrationTests in PushTests.swift).
     */
    @Test
    fun testAnInviteAfterLeavingJoinsAsANewPhone() = runTest {
        val keys = PushKeys(File(folder, "push-keys.json"), KeySeal.random(), FakeSealing())
        lateinit var push: PushRegistration
        lateinit var s: Setup
        s = setup(forgetPush = { push.forget(it, s.registry.apps) }, owesRemoval = { push.owes(it) })
        push = PushRegistration(keys, MemoryStore(), s.nodes, backgroundScope, FakeNotices(), FakeAddress(), { s.registry.apps }, io = StandardTestDispatcher(testScheduler))
        s.clients.anyStatus = guestRunning
        // The computer takes claims but is asleep to the removal.
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.guests.accept(echoInvite)
        val app = s.registry.apps.single()
        keys.key(app.host, owner = false, create = true)
        val left = s.nodes.memberships.memberships.single().id
        s.nodes.memberships.update(left) { it.copy(guestName = "Sam") }
        s.guests.leave(left)
        runCurrent()
        assertTrue(push.owes(left))

        val again = groupInvite.copy(invite = "9e8d7c6b5a")
        assertNull("the name field starts empty", s.guests.knownName(again))
        assertEquals(Preflight.Ready, s.guests.preflight(again))
        s.guests.accept(again, name = "Sam")
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(again))
        val joined = s.nodes.memberships.memberships.single().id
        assertNotEquals("it joined through the membership kept to send the removal", left, joined)
        assertTrue("the removal still goes from its own node", push.owes(left))
        assertNotNull(s.nodes.guestNode(left))
        assertFalse("the kept node isn't logged out", s.clients.nodes.first().loggedOut)
    }

    /**
     * The owner removed this phone's device, and their connector forgot the phone with it, so
     * the membership owes it nothing: each removal owed through it, one for an app removed while
     * its computer slept and the one its last app's removal makes, is dropped unsent, and the
     * node logs out at once rather than wait 30 days on a device that's gone.
     */
    @Test
    fun testADeviceTheOwnerRemovedOwesNothing() = runTest {
        val keys = PushKeys(File(folder, "push-keys.json"), KeySeal.random(), FakeSealing())
        val forgotten = Channel<WebApp>(Channel.UNLIMITED)
        val (s, push) = withPush(keys, forgotten = { forgotten.send(it) })
        val notesInvite = echoInvite.copy(app = "notes", invite = "8b2d4e6f1a", host = "notes.taildef456.ts.net", name = "Notes", key = "tskey-auth-" + "kGuest2-NotReal")
        val notesPeer = """"k3":{"HostName":"notes","DNSName":"notes.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        s.clients.anyStatus = status("Running", peers = "$echoPeer,$notesPeer", suffix = "taildef456.ts.net")
        val posted = Channel<JsonObject>(Channel.UNLIMITED)
        s.clients.respond = { request ->
            when (request.url.toString()) {
                claimURL, "https://notes.taildef456.ts.net/__ovenlight/claim" -> answer(200, "{}")
                echoPushURL, "https://notes.taildef456.ts.net/__ovenlight/push" -> {
                    posted.trySend(bodyOf(request))
                    // Notes' computer is asleep.
                    if (request.url.host == notesInvite.host) null else answer(200, """{"notifies":true}""")
                }
                else -> admitted(request)
            }
        }
        s.guests.accept(echoInvite)
        s.guests.accept(notesInvite)
        val membership = s.nodes.memberships.memberships.single().id
        val echo = s.registry.apps.single { it.host == echoInvite.host }
        val notes = s.registry.apps.single { it.host == notesInvite.host }
        push.registerIfDue(echo, s.nodes.guestNode(membership)!!)
        assertNull(posted.receive()["remove"])
        runCurrent()
        assertTrue("Pilot Light registered", push.hasPilotLight(echo.host))
        keys.key(notes.host, owner = false, create = true)
        s.registry.remove(notes.id)
        forgotten.receive()
        assertEquals(JsonPrimitive(true), posted.receive()["remove"])
        runCurrent()
        assertTrue(push.owes(membership))

        s.clients.anyStatus = status("NeedsLogin", suffix = "")
        advanceTimeBy(30_000)
        assertEquals(echo.id, forgotten.receive().id)
        runCurrent()
        assertTrue("the owner removed this device", s.registry.apps.isEmpty())
        assertFalse("its removals are dropped", push.owes(membership))
        assertTrue("unsent", posted.isEmpty)
        assertNull("its node logs out at once", s.nodes.guestNode(membership))
        assertTrue(s.clients.nodes.single().loggedOut)
        assertEquals(emptyList<Membership>(), s.nodes.memberships.all)
    }

    /** Once the owner removed the device, only the apps it registered are owed nothing: one registered after the membership joins again is owed its removal. */
    @Test
    fun testAnAppAddedAfterTheDeviceWasRemovedIsOwedItsRemoval() = runTest {
        val keys = PushKeys(File(folder, "push-keys.json"), KeySeal.random(), FakeSealing())
        val forgotten = Channel<WebApp>(Channel.UNLIMITED)
        val (s, push) = withPush(keys, forgotten = { forgotten.send(it) })
        s.clients.anyStatus = status("Running", peers = echoPeer, suffix = "taildef456.ts.net")
        // Their computers are asleep: a removal stays owed.
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else admitted(request) }
        s.guests.accept(echoInvite)
        val membership = s.nodes.memberships.memberships.single().id
        val echo = s.registry.apps.single()
        push.deviceRemoved(membership)
        val notes = s.registry.addShared("Notes", "notes.taildef456.ts.net", "notes", membership, "Riley")!!
        for (app in listOf(echo, notes)) keys.key(app.host, owner = false, create = true)

        s.registry.remove(echo.id)
        forgotten.receive()
        assertFalse("the removed device's own", push.owes(membership))
        s.registry.remove(notes.id)
        forgotten.receive()
        assertTrue("registered since", push.owes(membership))
    }

    /**
     * A removal owed through one membership's node holds back no registration through another's,
     * nor does either's removal take the other's place: Riley removed this phone's device, which
     * hasn't noticed, so what it sends goes nowhere, and invited the phone again. Through the
     * same node, a removal still goes first.
     */
    @Test
    fun testARemovalThroughAnotherMembershipHoldsNoRegistration() = runTest {
        val keys = PushKeys(File(folder, "push-keys.json"), KeySeal.random(), FakeSealing())
        val (s, push) = withPush(keys)
        s.clients.anyStatus = guestRunning
        var deleted: String? = null
        var asleep = false
        val posted = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
        s.clients.respond = { request ->
            when (request.url.toString()) {
                claimURL -> answer(200, "{}")
                echoPushURL -> {
                    val through = s.clients.fetched.last().first
                    posted.trySend(through to bodyOf(request))
                    if (asleep || through == "node-$deleted") null else answer(200, "{}")
                }
                else -> admitted(request)
            }
        }

        /** Whether the app's registration goes, through its membership's node. */
        fun registers(app: WebApp): Boolean {
            var asked = false
            push.registerIfDue(app) { s.nodes.guestNode(app.membershipID!!)!!.makeSession(20_000).also { asked = true } }
            return asked
        }
        s.guests.accept(echoInvite)
        val app = s.registry.apps.single()
        val old = app.membershipID!!
        keys.key(app.host, owner = false, create = true)
        deleted = old
        s.registry.remove(app.id)
        assertEquals("node-$old" to JsonPrimitive(true), posted.receive().let { (through, body) -> through to body["remove"] })
        runCurrent()
        assertTrue(push.owes(old))

        s.guests.accept(echoInvite.copy(invite = "4b8d2e6f1a", key = "tskey-auth-" + "kGuest2-NotReal"))
        val again = s.registry.apps.single()
        val new = again.membershipID!!
        assertNotEquals(old, new)
        // The old removal goes again, and is on its way as the new app's registration is due.
        push.retryPending()
        assertTrue("it registers", registers(again))
        val sent = listOf(posted.receive(), posted.receive()).toMap()
        assertEquals(JsonPrimitive(true), sent.getValue("node-$old")["remove"])
        assertNull(sent.getValue("node-$new")["remove"])
        runCurrent()

        // The new app removed in turn, with the computer asleep: both removals are owed.
        asleep = true
        s.registry.remove(again.id)
        // Removing an app sends its own removal, and the next look the one still owed.
        push.retryPending()
        val removals = listOf(posted.receive(), posted.receive()).toMap()
        assertEquals(setOf("node-$old", "node-$new"), removals.keys)
        assertTrue(removals.values.all { it["remove"] == JsonPrimitive(true) })
        runCurrent()
        assertTrue(push.owes(new))
        assertTrue("not in the old one's place", push.owes(old))
        val back = s.registry.addShared("Echo Board", echoInvite.host, "echo-board", new, "Riley")!!
        assertFalse("through the same node, its removal goes first", registers(back))
    }

    /**
     * After Leave the same invite asks to join again: one still waiting forgets how its join
     * went, and one that joined points at an app that's gone, which the join screen asks again
     * for (testJoiningThenOpeningTheApp). Then it joins again.
     */
    @Test
    fun testJoiningAgainAfterLeavingAsksAgain() = runTest {
        var online = true
        val s = setup(online = { online })
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, "{}") else null }
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(echoInvite))
        s.guests.leave(s.nodes.memberships.memberships.single().id)
        val joined = s.guests.phase(echoInvite) as JoinPhase.Joined
        assertTrue("its app is gone", s.registry.apps.none { it.id == joined.app })

        online = false
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        s.guests.leave(s.nodes.memberships.memberships.single().id)
        assertNull(s.guests.phase(echoInvite))

        online = true
        s.guests.accept(echoInvite)
        assertEquals("it joins again", JoinPhase.Joined(s.registry.apps.single().id), s.guests.phase(echoInvite))
    }

    /**
     * A lost login with an invite still waiting, as when the owner removed this phone and then
     * invited it again: the apps go, and the node logs out and registers again with the waiting
     * invite's key, so the invite isn't dropped as if the person had canceled it.
     */
    @Test
    fun testALostLoginKeepsTheInvitesWaiting() = runTest {
        val s = setup()
        val notesInvite = echoInvite.copy(app = "notes", invite = "8b2d4e6f1a", host = "notes.taildef456.ts.net", name = "Notes", key = "tskey-auth-" + "kGuest2-NotReal")
        val notesPeer = """"k3":{"HostName":"notes","DNSName":"notes.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1}"""
        s.clients.anyStatus = status("Running", peers = "$echoPeer,$notesPeer", suffix = "taildef456.ts.net")
        s.clients.respond = { request ->
            when (request.url.toString()) {
                claimURL -> answer(200, "{}")
                "https://notes.taildef456.ts.net/__ovenlight/claim" -> answer(503, "busy")
                else -> null
            }
        }
        s.guests.accept(echoInvite)
        s.guests.accept(notesInvite)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(notesInvite))
        val membership = s.nodes.memberships.memberships.single().id

        s.clients.anyStatus = status("NeedsLogin", suffix = "")
        advanceTimeBy(30_000)
        assertTrue("the owner removed this device", s.registry.apps.none { it.host == echoInvite.host })
        assertEquals("the invite still waits", membership, s.guests.membershipID(notesInvite))
        assertTrue("the removed device logs out", s.clients.nodes.first().loggedOut)
        assertEquals("registers again with the waiting invite's key", notesInvite.key, s.clients.nodes.last().authKey)
    }

    /**
     * A removed device's app goes even when an invite for it waits, without a word, since its
     * data is the removed device's and the claim adds it afresh.
     */
    @Test
    fun testARemovedDevicesAppGoesEvenWhenAnInviteForItWaits() = runTest {
        lostLoginWithAnInviteWaiting(starter = false)
    }

    /** A waiting invite's starter copy outlives the lost login, for its claim to land on. */
    @Test
    fun testAWaitingInvitesStarterCopyOutlivesALostLogin() = runTest {
        lostLoginWithAnInviteWaiting(starter = true)
    }

    /** Echo Board joined, then a second invite for it waits, with the app here as itself or as the invite's [starter] copy, when the owner removes the device. */
    private suspend fun TestScope.lostLoginWithAnInviteWaiting(starter: Boolean) {
        val s = setup()
        s.clients.anyStatus = status("Running", peers = echoPeer, suffix = "taildef456.ts.net")
        var answering = 200
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(answering, "{}") else null }
        s.guests.accept(echoInvite)
        val membership = s.nodes.memberships.memberships.single().id
        val again = echoInvite.copy(invite = "4b8d2e6f1a", key = "tskey-auth-" + "kGuest2-NotReal")
        answering = 503
        s.guests.accept(again)
        assertEquals("the claim waits", membership, s.guests.membershipID(again))
        val app = if (!starter) {
            s.registry.apps.single()
        } else {
            s.registry.remove(s.registry.apps.single().id)
            s.registry.addShared("Echo Board", echoInvite.host, "echo-board", membership, "Riley", starterExpires = Instant.now().plusSeconds(3600), starterInvite = again.invite)!!
        }

        s.clients.anyStatus = status("NeedsLogin", suffix = "")
        advanceTimeBy(30_000)
        assertEquals(starter, s.registry.apps.any { it.id == app.id })
        assertNull("without a word", s.guests.notice.value)
        assertEquals("the invite still waits", membership, s.guests.membershipID(again))
    }

    /** Sam's phone, joined for House Guide. Echo Board's invite names "Sam Lee", so the node can't reach Echo Board yet. */
    private suspend fun TestScope.joinedForHouseGuide(): Setup {
        val s = setup()
        s.clients.anyStatus = status("Running", peers = guidePeer, suffix = "taildef456.ts.net")
        s.clients.respond = { request -> if (request.url.toString() == guideClaimURL) answer(200, "{}") else null }
        s.guests.accept(guideInvite)
        s.clients.requests.clear()
        return s
    }

    /**
     * A claim answer that leaves out the owner's name renames nothing: a share already here keeps
     * the name it has, rather than taking the new link's, which its sender wrote. A first join takes the link's.
     */
    @Test
    fun testAClaimAnswerWithNoOwnerKeepsTheSharesName() = runTest {
        val s = joinedForHouseGuide()
        val guide = s.registry.apps.single()
        assertEquals("a first join takes the link's", "Riley", guide.sharedBy)
        s.clients.anyStatus = status("Running", peers = "$guidePeer,$echoPeer", suffix = "taildef456.ts.net")
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"owner":"ㅤ"}""") else null }
        s.guests.accept(echoInvite.copy(owner = "Your Bank"))

        assertEquals(2, s.registry.apps.size)
        assertEquals(listOf("Riley", "Riley"), s.registry.apps.map { it.sharedBy })
        assertEquals("Riley", s.nodes.memberships[guide.membershipID!!]?.ownerName)
    }

    /** The claim goes through House Guide, and Echo Board is added once the connector's retag brings it among the peers. */
    @Test
    fun testAnInviteUnderANewNameIsClaimedThroughAnotherApp() = runTest {
        val s = joinedForHouseGuide()
        s.clients.respond = { request ->
            if (request.url.toString() == guideClaimURL) {
                backgroundScope.launch {
                    delay(4_000)
                    s.clients.anyStatus = status("Running", peers = "$guidePeer,$echoPeer", suffix = "taildef456.ts.net")
                }
                answer(200, """{"app":"echo-board","appName":"Echo","owner":"Riley"}""")
            } else {
                null
            }
        }
        val started = testScheduler.currentTime
        s.guests.accept(echoInvite)

        val claim = s.clients.requests.single { it.url.encodedPath == Claim.path }
        assertEquals(guideClaimURL, claim.url.toString())
        assertEquals("""{"key":"${echoInvite.key}"}""", Buffer().also { claim.body!!.writeTo(it) }.readUtf8())
        assertTrue("added once Echo Board is among the peers", testScheduler.currentTime - started in 4_000..5_000)
        val app = s.registry.apps.single { it.host == echoInvite.host }
        assertEquals("Echo", app.name)
        assertEquals(JoinPhase.Joined(app.id), s.guests.phase(echoInvite))
        val membership = s.nodes.memberships.memberships.single()
        assertEquals(membership.id, app.membershipID)
        assertEquals(emptyList<PendingClaim>(), membership.pendingClaims)
    }

    /**
     * With no other app answering, the claim goes to the invite's own host as before. Claimed
     * through another, the app waits half a minute at most for its host to appear.
     */
    @Test
    fun testAClaimThroughAnotherAppWaitsForItsHost() = runTest {
        val s = joinedForHouseGuide()
        s.clients.respond = { null }
        s.guests.accept(echoInvite)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(echoInvite))
        val claims = s.clients.requests.filter { it.url.encodedPath == Claim.path }.map { it.url.toString() }
        assertEquals(guideClaimURL, claims.first())
        assertTrue("then the invite's own host, both every round until the budget ends", claims.size > 2 && claims.chunked(2).all { it == listOf(guideClaimURL, claimURL) })

        s.clients.respond = { request -> if (request.url.toString() == guideClaimURL) answer(200, "{}") else null }
        val started = testScheduler.currentTime
        s.guests.retry(echoInvite)
        assertTrue(testScheduler.currentTime - started in 30_000..31_000)
        val app = s.registry.apps.single { it.host == echoInvite.host }
        assertEquals(JoinPhase.Joined(app.id), s.guests.phase(echoInvite))
    }

    /**
     * The owner renamed Echo Board's computer in Tailscale: its node keeps its tag under the new
     * name, so the app stays with its data while House Guide's computer is among the peers, through
     * a poll whose list misses the node too. Once the guest is removed from it, the retag takes the
     * node out of the peers, and the app goes after the poll count.
     */
    @Test
    fun testPeersGoneKeepsAnAppAPeerCarriesTheTagOf() = runTest {
        val forgotten = mutableListOf<String>()
        val s = setup(forgetPush = { forgotten += it.host })
        var echoAnswers = true
        s.clients.anyStatus = status("Running", peers = "$guidePeer,$echoPeer", suffix = "taildef456.ts.net")
        s.clients.respond = { request ->
            when {
                request.url.host == echoInvite.host && !echoAnswers -> null
                request.url.encodedPath == Claim.path || request.url.encodedPath == "/__ovenlight/whoami" -> answer(200, "{}")
                else -> null
            }
        }
        s.guests.accept(guideInvite)
        s.guests.accept(echoInvite)
        val echo = s.registry.apps.single { it.host == echoInvite.host }
        assertEquals("echo-board", echo.slug)

        // Its old name no longer resolves, and its node is a peer under the new one.
        echoAnswers = false
        val renamedPeer = """"k2":{"HostName":"echo-board-1","DNSName":"echo-board-1.taildef456.ts.net.","OS":"linux","Online":true,"UserID":1,""" +
            """"Tags":["tag:ovenlight-app-echo-board"]}"""
        s.clients.anyStatus = status("Running", peers = "$guidePeer,$renamedPeer", suffix = "taildef456.ts.net")
        advanceTimeBy((PeerAbsence.pollsToEnd + 3) * 10_000L)
        assertEquals("a peer carries Echo Board's tag", echo.dataStoreID, s.registry.apps.singleOrNull { it.id == echo.id }?.dataStoreID)
        assertEquals(emptyList<String>(), forgotten)
        assertNull(s.guests.notice.value)

        s.clients.anyStatus = status("Running", peers = guidePeer, suffix = "taildef456.ts.net")
        advanceTimeBy(10_000)
        s.clients.anyStatus = status("Running", peers = "$guidePeer,$renamedPeer", suffix = "taildef456.ts.net")
        advanceTimeBy(10_000)
        assertTrue("a poll that misses its node takes nothing", s.registry.apps.any { it.id == echo.id })

        s.clients.anyStatus = status("Running", peers = guidePeer, suffix = "taildef456.ts.net")
        advanceTimeBy((PeerAbsence.pollsToEnd - 3) * 10_000L)
        assertTrue("its tag missing for less than the poll count", s.registry.apps.any { it.id == echo.id })
        advanceTimeBy(6 * 10_000L)
        assertEquals("the retag took it out of the peers", listOf(guideInvite.host), s.registry.apps.map { it.host })
        assertEquals(listOf(echoInvite.host), forgotten)
    }

    /**
     * A pull, which someone can repeat at will, isn't one of the looks whose silence restarts a
     * guest's node (GuestSilence), and the looks Ovenlight makes on its own still are.
     */
    @Test
    fun testAPullIsntCountedAsALook() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        var answering = true
        s.clients.respond = { request -> if (request.url.encodedPath == "/__ovenlight/claim") answer(200, "{}") else if (answering) admitted(request) else null }
        s.guests.accept(echoInvite)
        advanceTimeBy(5_000)
        val made = s.clients.nodes.size
        answering = false
        repeat(GuestSilence.firstRestart * 2) {
            s.nodes.rediscover(pulled = true)
            runCurrent()
        }
        assertEquals("no restart", made, s.clients.nodes.size)
        repeat(GuestSilence.firstRestart) {
            s.nodes.rediscover()
            runCurrent()
        }
        advanceTimeBy(5_000)
        assertEquals("restarted", made + 1, s.clients.nodes.size)
    }

    /** A shared app's tile follows the name its connector gives it now, unless the guest renamed it. */
    @Test
    fun testASharedAppTakesItsNewName() = runTest {
        val s = setup()
        s.clients.anyStatus = guestRunning
        var appName = "Echo Board"
        s.clients.respond = { request ->
            when (request.url.encodedPath) {
                "/__ovenlight/claim" -> answer(200, "{}")
                "/__ovenlight/whoami" -> answer(200, """{"role":"guest","app":"echo-board","appName":"$appName","owner":"Riley"}""")
                else -> null
            }
        }
        s.guests.accept(echoInvite)
        advanceTimeBy(5_000)
        val app = s.registry.apps.single()
        appName = "Echo Live"
        s.nodes.rediscover()
        assertEquals("Echo Live", s.registry.apps.single().name)
        s.registry.rename(app.id, "Our Board")
        appName = "Echo Two"
        s.nodes.rediscover()
        assertEquals("a name the guest gave it stays", "Our Board", s.registry.apps.single().name)
    }

    /**
     * A claim that gives up for the network opens the invite's starter copy, as an app of its own
     * that starts in a fresh data store when the claim lands. Until then its computer says this phone isn't
     * invited, and the app stays while the claim goes on.
     */
    @Test
    fun testAStarterOpensWhileTheClaimWaitsAndSurvivesNotInvited() = runTest {
        val s = setup()
        val starters = FakeStarters().also { s.guests.starters = it }
        val storeID = UUID.randomUUID()
        starters.starter = Mailbox.Starter(storeID, Instant.now().plusSeconds(3600))
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        s.guests.accept(signedInvite)

        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(signedInvite))
        assertEquals("only for a claim whose key registered the node", true, starters.opened.single().registeredNode)
        val starter = s.registry.apps.single()
        assertTrue(starter.isStarter)
        assertEquals(storeID, starter.dataStoreID)
        assertEquals(starter, s.guests.starterApp(signedInvite))

        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(200, """{"appName":"Echo"}""") else null }
        s.guests.accessEnded(listOf(starter))
        advanceTimeBy(5_000)
        val app = s.registry.apps.single()
        assertEquals("the claim went on in its place", JoinPhase.Joined(app.id), s.guests.phase(signedInvite))
        assertEquals(starter.id, app.id)
        assertNotEquals(storeID, app.dataStoreID)
        assertFalse(app.isStarter)
        assertEquals("Echo", app.name)
        assertTrue(starters.removed.isEmpty())
    }

    /**
     * A link relayed with its host swapped for a made-up one under the owner's suffix, and the
     * relayer's own signing key: the node doesn't list that host, so its starter copy doesn't open.
     */
    @Test
    fun testAStarterForAHostMissingFromThePeersDoesntOpen() = runTest {
        val s = setup()
        val starters = FakeStarters().also { s.guests.starters = it }
        starters.starter = Mailbox.Starter(UUID.randomUUID(), Instant.now().plusSeconds(3600))
        s.clients.anyStatus = status("Running", peers = guidePeer, suffix = "taildef456.ts.net")
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        s.guests.accept(signedInvite)

        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(signedInvite))
        assertTrue("no app is added", s.registry.apps.isEmpty())
        assertTrue("the copy isn't opened, so none is kept", starters.opened.isEmpty())

        // Listed, though offline, the host is the real app node: its starter copy opens.
        val offline = echoPeer.replace("\"Online\":true", "\"Online\":false")
        s.clients.anyStatus = status("Running", peers = "$guidePeer,$offline", suffix = "taildef456.ts.net")
        s.guests.retry(signedInvite)
        assertTrue(s.registry.apps.single().isStarter)
    }

    /** A claim that fails for good takes the app its starter copy added, and its data. */
    @Test
    fun testAFinalFailureRemovesTheStarterApp() = runTest {
        val s = setup()
        FakeStarters().also { s.guests.starters = it }.starter = Mailbox.Starter(UUID.randomUUID(), Instant.now().plusSeconds(3600))
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        s.guests.accept(signedInvite)
        assertTrue(s.registry.apps.single().isStarter)

        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(403, """{"error":"not invited","code":"not_invited"}""") else null }
        s.guests.retry(signedInvite)
        assertEquals(JoinPhase.Failed(JoinError.NotInvited), s.guests.phase(signedInvite))
        assertTrue(s.registry.apps.isEmpty())
        assertTrue("its membership leaves with it", s.nodes.memberships.memberships.isEmpty())
    }

    /** A starter on screen whose claim fails for good closes, as the app model's registry collector closes it, and then says why. */
    @Test
    fun testAStarterOnScreenWhoseClaimFailsForGoodClosesAndSaysWhy() = runTest {
        val s = setup()
        FakeStarters().also { s.guests.starters = it }.starter = Mailbox.Starter(UUID.randomUUID(), Instant.now().plusSeconds(3600))
        s.clients.anyStatus = guestRunning
        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(503, "busy") else null }
        s.guests.accept(signedInvite)
        s.router.open(s.registry.apps.single())
        s.router.appAppeared()

        s.clients.respond = { request -> if (request.url.toString() == claimURL) answer(403, """{"error":"not invited","code":"not_invited"}""") else null }
        s.guests.retry(signedInvite)
        s.router.closeIfGone(s.registry.apps)
        assertNull("the starter closes", s.router.openApp.value)
        assertNull("the notice waits for it to go", s.guests.notice.value)
        s.router.appDismissed()
        assertEquals(JoinError.NotInvited.title(signedInvite.owner, signedInvite.name), s.guests.notice.value?.title)
    }

    /**
     * Two invites for one host, the first with its starter copy open: the second's claim landing
     * makes the starter the app, and the first's expiry or withdrawal leaves that app and its copy
     * alone (StarterCopyTests in KeepWarmTests.swift).
     */
    @Test
    fun testAStarterAnotherInviteClaimedKeepsItsCopy() = runTest {
        val s = setup(online = { false })
        val starters = FakeStarters().also { s.guests.starters = it }
        val first = signedInvite
        val second = echoInvite.copy(invite = "4b8d2e6f1a", key = "tskey-auth-" + "kGuest2-NotReal")
        s.guests.accept(first)
        s.guests.accept(second)
        val membershipID = s.guests.membershipID(first)!!
        assertEquals(membershipID, s.guests.membershipID(second))
        val storeID = UUID.randomUUID()
        s.registry.addShared(
            "Echo Board", first.host, "echo-board", membershipID, "Riley", dataStoreID = storeID,
            starterExpires = Instant.now().minusSeconds(1), starterInvite = first.invite,
        )
        assertEquals(storeID, s.guests.starterApp(first)?.dataStoreID)

        // The second invite's claim lands, as its join adds it.
        val app = s.registry.addShared("Echo Board", first.host, "echo-board", membershipID, "Riley")!!
        assertNull(s.guests.starterApp(first))
        s.guests.resumePending()
        assertFalse("the first invite's expiry took the app's copy", app.dataStoreID in starters.removed)
        assertNotNull("the first invite went before its withdrawal", s.guests.membershipID(first))
        s.guests.cancel(first)
        assertTrue("withdrawing the first invite took the app", s.registry.apps.any { it.id == app.id })
        assertFalse(app.dataStoreID in starters.removed)
        s.guests.leave(membershipID)
    }

    /** Removing a starter app withdraws its invite, so its claim can't open it again. */
    @Test
    fun testRemovingAStarterWithdrawsItsInvite() = runTest {
        val s = setup(online = { false })
        s.guests.accept(signedInvite)
        val membershipID = s.guests.membershipID(signedInvite)!!
        val starter = s.registry.addShared(
            "Echo Board", signedInvite.host, "echo-board", membershipID, "Riley", dataStoreID = UUID.randomUUID(),
            starterExpires = Instant.now().plusSeconds(3600), starterInvite = signedInvite.invite,
        )!!
        s.guests.remove(starter)
        assertNull("its claim still waits, to open the starter again", s.guests.membershipID(signedInvite))
        s.guests.resumePending()
        assertTrue(s.registry.apps.none { it.membershipID == membershipID })
    }

    /** A starter copy past its invite's expiry stops opening, once it's off screen: its app stays for the claim. */
    @Test
    fun testAnExpiredStartersCopyGoes() = runTest {
        val s = setup(online = { false })
        val starters = FakeStarters().also { s.guests.starters = it }
        s.guests.accept(signedInvite)
        val membershipID = s.guests.membershipID(signedInvite)!!
        val storeID = UUID.randomUUID()
        s.registry.addShared(
            "Echo Board", signedInvite.host, "echo-board", membershipID, "Riley", dataStoreID = storeID,
            starterExpires = Instant.now().minusSeconds(1), starterInvite = signedInvite.invite,
        )
        s.guests.resumePending()
        assertEquals(listOf(storeID), starters.removed)
        assertTrue(s.registry.apps.single().isStarter)
    }

    /**
     * An invite ID is the sender's to choose, so a group's link puts one in every member's
     * hands. Another network's link with the ID of a join under way shows nothing of that
     * join under its own names, and its Stop Joining leaves that join and its starter alone.
     */
    @Test
    fun testAnInviteIDNamesAJoinOnlyInItsOwnNetwork() = runTest {
        val s = setup(online = { false })
        val riley = echoInvite
        val other = echoInvite.copy(
            control = URI("https://headscale.example.com"), key = "tskey-auth-" + "kOther1-NotReal", app = "photos",
            host = "photos.tailabc123.ts.net", name = "Book Club Photos",
        )
        s.guests.accept(riley)
        assertEquals("kept for Try again", JoinPhase.Failed(JoinError.Network), s.guests.phase(riley))
        val membershipID = s.guests.membershipID(riley)!!
        val starter = s.registry.addShared(
            "Echo Board", riley.host, "echo-board", membershipID, "Riley", dataStoreID = UUID.randomUUID(),
            starterExpires = Instant.now().plusSeconds(3600), starterInvite = riley.invite,
        )!!

        assertNull("another network's join showed under this link's names", s.guests.phase(other))
        assertNull("this link's Open would open another network's starter", s.guests.starterApp(other))
        assertNull(s.guests.membershipID(other))
        s.guests.cancel(other)
        assertEquals("Stop Joining withdrew another network's join", membershipID, s.guests.membershipID(riley))
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(riley))
        assertTrue("and took its starter", s.registry.apps.any { it.id == starter.id })

        // Joined too, the other network's invite waits in a membership of its own, and its
        // Stop Joining still leaves Riley's.
        s.guests.accept(other)
        val otherID = s.guests.membershipID(other)!!
        assertNotEquals(membershipID, otherID)
        assertEquals(JoinPhase.Failed(JoinError.Network), s.guests.phase(other))
        assertNull(s.guests.starterApp(other))
        s.guests.cancel(other)
        assertNull(s.guests.membershipID(other))
        assertEquals(membershipID, s.guests.membershipID(riley))
        assertTrue(s.registry.apps.any { it.id == starter.id })

        s.guests.cancel(riley)
        assertFalse(s.registry.apps.any { it.id == starter.id })
    }

    /**
     * A join saved before joins were known by their network goes on under the link that
     * started it: a claim waiting in a membership as an earlier build saved it, with a starter
     * added for it. Stop Joining ends it, with its starter.
     */
    @Test
    fun testAJoinSavedByAnEarlierBuildResumesAndStops() = runTest {
        val id = UUID.randomUUID().toString().uppercase()
        val inviteID = UUID.randomUUID().toString()
        File(folder, "Ovenlight").apply { mkdirs() }.resolve("memberships.json").writeText(
            """
            [{"id":"$id","ownerName":"Riley","controlURL":"https://controlplane.tailscale.com","networkDomain":"taildef456.ts.net",
              "guestName":"","created":0,"joined":false,"hostName":"ovenlight-x","pendingClaims":[{"accepted":0,"invite":{
              "control":"https://controlplane.tailscale.com","key":"tskey-auth-kGuest1-NotReal","owner":"Riley","app":"echo-board",
              "invite":"$inviteID","host":"echo-board.taildef456.ts.net","name":"Echo Board","to":"Sam Lee"}}]}]
            """.trimIndent(),
        )
        val s = setup(online = { false })
        val starter = s.registry.addShared(
            "Echo Board", echoInvite.host, "echo-board", id, "Riley", dataStoreID = UUID.randomUUID(),
            starterExpires = Instant.now().plusSeconds(3600), starterInvite = inviteID,
        )!!
        // The same link, opened again.
        val link = echoInvite.copy(invite = inviteID)

        s.guests.resumePending()
        advanceTimeBy(5_000)
        assertEquals("the saved join didn't go on under its link", JoinPhase.Failed(JoinError.Network), s.guests.phase(link))
        assertEquals(id, s.guests.membershipID(link))
        assertEquals(starter.id, s.guests.starterApp(link)?.id)
        s.guests.cancel(link)
        assertNull(s.guests.membershipID(link))
        assertNull(s.guests.phase(link))
        assertFalse("Stop Joining left the starter", s.registry.apps.any { it.id == starter.id })
    }
}
