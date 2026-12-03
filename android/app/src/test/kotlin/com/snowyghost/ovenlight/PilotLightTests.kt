package com.snowyghost.ovenlight

import android.app.Activity
import java.io.File
import java.net.URI
import java.time.Duration
import java.time.Instant
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Google Play as a test sets it: never contacted. [owned] is what a restore finds (null when
 * Play can't say, for [purchasesProblem]), and [acknowledged] each token acknowledged, with
 * whether it had been saved for handing on first.
 */
internal class FakeBilling(
    private val preferences: KeyValueStore,
    private val owned: () -> List<PlayPurchase>?,
    val updated: (PurchaseUpdate) -> Unit,
    /** Why Play can't give its plans, when it can't. */
    private val plansProblem: () -> BillingProblem? = { null },
) : Billing {
    var plans = listOf(PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial"))
    var problem: BillingProblem? = null
    val bought = mutableListOf<PilotLightPlan>()
    val acknowledged = mutableListOf<Pair<String, Boolean>>()
    var acknowledges = true

    /** Holds each acknowledgment until it completes. */
    var acknowledgeGate: CompletableDeferred<Unit>? = null
    var restores = 0

    /** Holds each answer to the plans until it completes. */
    var plansGate: CompletableDeferred<Unit>? = null

    /** Holds each answer to the purchases until it completes. */
    var purchasesGate: CompletableDeferred<Unit>? = null

    /** Why Play can't say what this account has, while [owned] gives null. */
    var purchasesProblem = BillingProblem.Offline

    override suspend fun plans(): PlayPlans {
        plansGate?.await()
        return plansProblem()?.let { PlayPlans.Failed(it) } ?: PlayPlans.Found(plans)
    }

    override suspend fun purchases(): PlayPurchases {
        restores++
        purchasesGate?.await()
        return owned()?.let(PlayPurchases::Found) ?: PlayPurchases.Failed(purchasesProblem)
    }

    override fun buy(plan: PilotLightPlan, activity: Activity?) = problem.also { if (it == null) bought += plan }

    override suspend fun acknowledge(token: String): Boolean {
        acknowledged += token to (preferences.getString(PilotLightStore.TOKEN_KEY) == token)
        acknowledgeGate?.await()
        return acknowledges
    }
}

/**
 * The owner's computers as a test sets them: each answers `GET` with its status, after [gate]
 * when there is one, and takes a `PUT` by storing the purchase as active, unless the computer
 * is [tooOld] or [unreachable]. A connector answers a `PUT` only 200, 400 or 500, never 402.
 */
internal class FakeComputers(vararg computers: Pair<String, PilotLightStatus>) : PilotLightComputers {
    val statuses = mutableMapOf(*computers)
    val tooOld = mutableSetOf<String>()
    val unreachable = mutableSetOf<String>()

    /** Purchases the relay turns down, as a lapsed one. */
    val refusedProofs = mutableSetOf<String>()
    var gate: CompletableDeferred<Unit>? = null
    val puts = mutableListOf<Pair<String, String>>()

    /** How many `GET`s a computer with a status answered. */
    var reads = 0

    /** Holds each purchase handed on, once in [puts], until it completes. */
    var putGate: CompletableDeferred<Unit>? = null

    /** Holds a purchase handed to one computer, once in [puts], until it completes. */
    val hostGates = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Computers whose every hand-off goes unanswered, once in [puts]. */
    val failingPuts = mutableSetOf<String>()

    /** The owner's computers the tailnet lists, asleep ones too: null while not known. */
    var owned: Set<String>? = null

    /** The owner's computers online now: every one with a status unless set. */
    var onlineHosts: Set<String>? = null

    /** The owner is connected: else [hosts] has none to give. */
    var connected = true

    override suspend fun hosts(apps: List<WebApp>) = if (connected) (statuses.keys + tooOld).sorted() else null

    /** Sharing's listing, each host to its computer's admin host: null while every host is its own computer. */
    var listing: Map<String, String>? = null

    override fun admin(host: String) = listing.let { if (it == null) host else it[host] }

    override fun owned() = owned

    override fun online() = onlineHosts ?: statuses.keys

    override suspend fun pilotLight(host: String, proof: String?): PilotLightAnswer {
        if (host in tooOld) return PilotLightAnswer.TooOld(updatesItself = false)
        if (host in unreachable) return PilotLightAnswer.Failed
        val status = statuses[host] ?: return PilotLightAnswer.Failed
        if (proof == null) {
            reads += 1
            gate?.await()
            return PilotLightAnswer.Status(status)
        }
        puts += host to proof
        putGate?.await()
        hostGates[host]?.await()
        if (host in failingPuts) return PilotLightAnswer.Failed
        val taken = proof !in refusedProofs
        return PilotLightAnswer.Status(status.copy(active = taken, refused = !taken, proof = proof)).also { statuses[host] = it.status }
    }

    /** Each change to a sleep alert, by host. */
    val alertChanges = mutableListOf<Pair<String, SleepAlertChange>>()

    /** The connector's words for a change it refuses, by host. */
    val alertRefusals = mutableMapOf<String, String>()

    /** Holds each change to a computer until its gate completes. */
    val alertGates = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** Changes sent and not yet answered. */
    var alertsInFlight = 0

    override suspend fun alerts(host: String, change: SleepAlertChange): PilotLightAnswer {
        alertsInFlight += 1
        try {
            alertGates[host]?.await()
        } finally {
            alertsInFlight -= 1
        }
        if (host in unreachable) return PilotLightAnswer.Failed
        alertRefusals[host]?.let { return PilotLightAnswer.Refused(it) }
        val status = statuses[host] ?: return PilotLightAnswer.Failed
        alertChanges += host to change
        return PilotLightAnswer.Status(status.copy(sleepAlert = (status.sleepAlert ?: SleepAlert(on = true)).taking(change))).also { statuses[host] = it.status }
    }
}

/** As a connector takes [change]: the fields its body names, and an `on` it names is the owner's own. */
internal fun SleepAlert.taking(change: SleepAlertChange): SleepAlert {
    val body = change.body ?: return this
    return copy(
        on = (body["on"] as? JsonPrimitive)?.content?.toBooleanStrict() ?: on,
        byDefault = byDefault && "on" !in body,
        quiet = if ("quiet" in body) change.to.quiet else quiet,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class PilotLightTests {
    @get:Rule
    val temp = TemporaryFolder()

    private val preferences = MemoryStore()
    private val sealing = FakeSealing()
    private var billing: FakeBilling? = null
    /** Holds the purchases answers of each Play connection from its start. */
    private var purchasesHeld: CompletableDeferred<Unit>? = null
    private var owned: List<PlayPurchase>? = emptyList()
    private var billingsMade = 0
    private val tests = mutableListOf<String>()
    /** Whether a computer had taken a purchase as each of [tests] went. */
    private val testsOn = mutableListOf<Boolean>()
    private var clock = 1_000_000L
    private var allowed = true
    private var testsGo = true
    /** Holds each test notification until it completes. */
    private var testHeld: CompletableDeferred<Unit>? = null
    private var registeredAgain = 0
    private var wall = Instant.ofEpochSecond(1_800_000_000)
    private var managesOpened = 0
    private var plansProblem: BillingProblem? = null
    private var settlesScheduled = 0
    /** This phone is signed in to the owner's computers: off, as on a guest's phone, unless a test says. */
    private var signedIn = false
    /** What the relay answers a refund request, and each request's purchase and order. */
    private var refundAnswer: String? = "refunded"
    private val refundRequests = mutableListOf<Pair<String, String>>()
    /** The free month's reminders armed, by slot, until both are taken back, how many times they were, each shown, its title and body, and how many times one shown was taken back. */
    private val reminders = mutableMapOf<Int, Instant>()
    private var remindersTakenBack = 0
    private val reminded = mutableListOf<Pair<String, String>>()
    private var shownTakenBack = 0

    private fun TestScope.store(
        computers: FakeComputers,
        preferences: KeyValueStore = this@PilotLightTests.preferences,
        keys: PushKeys? = null,
        turnedOn: () -> Unit = { registeredAgain++ },
        zone: java.time.ZoneId = java.time.ZoneOffset.UTC,
    ) = PilotLightStore(
        preferences, computers,
        makeBilling = { updated ->
            billingsMade++
            FakeBilling(preferences, { owned }, updated, { plansProblem }).also { it.purchasesGate = purchasesHeld; billing = it }
        },
        scope = this, sendTest = { proof, on ->
            // As sendIfDue: once the relay takes it, it doesn't go again.
            preferences.getString(PilotLightTest.SENT_KEY) == proof ||
                run { tests += proof; testsOn += on; testHeld?.await(); testsGo }.also { if (it) preferences.putString(PilotLightTest.SENT_KEY, proof) }
        }, forgetTestKey = { keys?.delete(PushKeys.SELF_HOST) }, notificationsAllowed = { allowed }, turnedOn = turnedOn, openManage = { managesOpened++ }, settleLater = { settlesScheduled++ }, now = { clock }, clock = { wall },
        requestRefund = { proof, order -> refundAnswer.also { refundRequests += proof to order } },
        signedIn = { signedIn },
        remindAt = { slot, at -> reminders[slot] = at }, remindNone = { reminders.clear(); remindersTakenBack++ }, postReminder = { title, body -> reminded += title to body },
        takeBackReminder = { shownTakenBack++ },
        zone = { zone },
    )

    private fun purchase(token: String, state: PlayPurchase.State = PlayPurchase.State.Purchased, acknowledged: Boolean = false) =
        PlayPurchase(token, listOf(PilotLightStore.PRODUCT), state, acknowledged, autoRenewing = true)

    private val off = PilotLightStatus()

    /**
     * A computer asleep isn't among the hosts read: it keeps its last answer while it's on, and
     * one no longer the owner's goes. An app node is read through its computer's admin host while
     * that's online, else itself.
     */
    @Test
    fun testAnAsleepComputerIsntAsked() = runTest {
        val suffix = "tailabc123.ts.net"
        val clients = FakeClients().apply { respond = { FetchResponse(404) } }
        clients.status[Membership.ownerID] = status(
            "Running", suffix = suffix,
            self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.$suffix.","OS":"android","Online":true,"UserID":1},""",
            peers = listOf("a" to true, "b" to false, "c" to true, "c-notes" to true, "d" to true).joinToString(",") { (name, online) ->
                """"$name":{"HostName":"$name","DNSName":"$name.$suffix.","OS":"linux","Online":$online,"Tags":["tag:ovenlight-app-$name"]}"""
            },
        )
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerIsConnected)
        val sharing = OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {})
        sharing.useFixture(listOf("c" to "c-notes", "b" to "d").map { (admin, app) ->
            OwnerSharing.Machine("$admin.$suffix", listOf(AdminApp(app, app, "https://$app.$suffix/")))
        })
        assertEquals(listOf("a", "c", "d").map { "$it.$suffix" }, OwnerComputers(nodes, sharing).hosts(emptyList()))

        val on = PilotLightStatus(active = true)
        val computers = FakeComputers("b.ts.net" to on, "gone.ts.net" to on).apply { tooOld += "a.ts.net" }
        val store = store(computers)
        store.look(emptyList())
        computers.statuses.clear()
        computers.statuses += listOf("a.ts.net" to off, "c.ts.net" to off)
        computers.tooOld.clear()
        computers.owned = setOf("a.ts.net", "b.ts.net", "c.ts.net")
        store.look(emptyList())
        assertEquals(
            "the asleep computer counts as it last said, one no longer listed doesn't",
            mapOf("a.ts.net" to PilotLightComputer.Status(off), "b.ts.net" to PilotLightComputer.Status(on), "c.ts.net" to PilotLightComputer.Status(off)),
            store.computerStates.value,
        )
    }

    /** The purchase goes to the computers online: one asleep isn't tried, so a hand-off never waits on it. */
    @Test
    fun testAnAsleepComputerIsntHandedThePurchase() = runTest {
        owned = listOf(purchase("t1", acknowledged = true))
        val computers = FakeComputers("a.ts.net" to off, "b.ts.net" to off).apply { onlineHosts = setOf("a.ts.net") }
        val store = store(computers)
        store.opened(emptyList())
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
    }

    /** With no computer online, the purchase goes to none: an empty online set never stands for every computer. */
    @Test
    fun testNoComputerOnlineIsHandedNothing() = runTest {
        owned = listOf(purchase("t1", acknowledged = true))
        val computers = FakeComputers("a.ts.net" to off).apply { onlineHosts = emptySet() }
        val store = store(computers)
        store.opened(emptyList())
        assertEquals(emptyList<Pair<String, String>>(), computers.puts)
    }

    /** The owner's awake computers are online once the owner is connected, and none are before. */
    @Test
    fun testTheAwakeComputersAreOnlineOnlyWhileTheOwnerIsConnected() = runTest {
        val suffix = "tailabc123.ts.net"
        val clients = FakeClients().apply { respond = { FetchResponse(404) } }
        fun peers(backend: String) = status(
            backend, suffix = suffix,
            self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.$suffix.","OS":"android","Online":true,"UserID":1},""",
            peers = listOf("a" to true, "b" to false).joinToString(",") { (name, online) ->
                """"$name":{"HostName":"$name","DNSName":"$name.$suffix.","OS":"linux","Online":$online,"Tags":["tag:ovenlight-app-$name"]}"""
            },
        )
        clients.status[Membership.ownerID] = peers("Starting")
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val computers = OwnerComputers(nodes, OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {}))
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertFalse(nodes.ownerIsConnected)
        assertEquals("the node lists the peers", setOf("a.$suffix"), nodes.ownersOnlineHosts)
        assertEquals("not connected", emptySet<String>(), computers.online())
        clients.status[Membership.ownerID] = peers("Running")
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerIsConnected)
        assertEquals("connected, the asleep one left out", setOf("a.$suffix"), computers.online())
    }

    /** The owner's only computer asleep, or the owner not connected: no host is online, and the purchase goes to none. */
    @Test
    fun testNoHostIsOnlineWhileTheOnlyComputerSleeps() = runTest {
        val suffix = "tailabc123.ts.net"
        val clients = FakeClients().apply { respond = { FetchResponse(404) } }
        clients.status[Membership.ownerID] = status(
            "Running", suffix = suffix,
            self = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.$suffix.","OS":"android","Online":true,"UserID":1},""",
            peers = """"a":{"HostName":"a","DNSName":"a.$suffix.","OS":"linux","Online":false,"Tags":["tag:ovenlight-app-a"]}""",
        )
        val nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(temp.root, "Ovenlight").apply { mkdirs() }), File(temp.root, "tailscale"),
            backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, {},
        )
        val computers = OwnerComputers(nodes, OwnerSharing(nodes, MemoryStore(), backgroundScope, { testScheduler.currentTime }, {}))
        assertEquals("not connected", emptySet<String>(), computers.online())
        nodes.enableOwner()
        advanceTimeBy(2_500)
        assertTrue(nodes.ownerIsConnected)
        assertEquals("connected, the one computer asleep", emptySet<String>(), computers.online())
    }

    /** A computer read before Sharing's listing named it gets this phone's purchase as the listing arrives, not at a later look. */
    @Test
    fun testAComputerReadBeforeTheListingGetsThePurchaseAsItIsListed() = runTest {
        owned = listOf(purchase("t1", acknowledged = true))
        val computers = FakeComputers("a.ts.net" to off).apply { listing = emptyMap() }
        val store = store(computers)
        store.opened(emptyList())
        assertEquals("unlisted: no row to hand it to", emptyList<Pair<String, String>>(), computers.puts)
        computers.listing = mapOf("a.ts.net" to "a.ts.net")
        store.listed()
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
    }

    /** A listing that cancels the one before it keeps what that one did: a computer it turned on still registers this phone again. */
    @Test
    fun testAComputerTurnedOnIsRegisteredAgainWhenAnotherListingCancelsTheListing() = runTest {
        owned = listOf(purchase("t1", acknowledged = true))
        val computers = FakeComputers("a.ts.net" to off, "b.ts.net" to off).apply { listing = emptyMap() }
        val store = store(computers)
        store.opened(emptyList())
        computers.listing = mapOf("a.ts.net" to "a.ts.net", "b.ts.net" to "b.ts.net")
        computers.hostGates["b.ts.net"] = CompletableDeferred()
        val listing = launch { store.listed() }
        runCurrent()
        assertEquals("a took the purchase, b's put is under way", listOf("a.ts.net" to "play:t1", "b.ts.net" to "play:t1"), computers.puts)
        listing.cancelAndJoin()
        assertEquals("a's turning on isn't lost", 1, registeredAgain)
    }

    /**
     * The owner unpublishes the app on a computer's admin host: its node stays in the tailnet,
     * asleep, and the listing names the computer by its other app. The computer shows once, by
     * that app's host, and its last answer from the old host only counts for coverage.
     */
    @Test
    fun testAnUnpublishedAdminHostLeavesOneComputer() = runTest {
        val counts = listOf(PilotLightStatus.AppCounts("notes", missing = 2))
        val on = PilotLightStatus(active = true, proof = "apple:jws", expires = wall.plus(Duration.ofDays(30)), apps = counts, sleepAlert = SleepAlert(on = true, byDefault = true), computer = "Studio")
        val computers = FakeComputers("a.ts.net" to on).apply { listing = mapOf("a.ts.net" to "a.ts.net", "notes.ts.net" to "a.ts.net") }
        val store = store(computers)
        store.look(emptyList())
        computers.statuses.clear()
        computers.statuses["notes.ts.net"] = on
        computers.listing = mapOf("notes.ts.net" to "notes.ts.net")
        computers.owned = setOf("a.ts.net", "notes.ts.net")
        store.listed()
        clock += 61_000
        store.look(emptyList())
        val rows = store.computerStates.value.filterValues { computer ->
            (computer as? PilotLightComputer.Status)?.status?.let { it.sleepAlert != null || it.apps.isNotEmpty() } == true
        }
        assertEquals(setOf("notes.ts.net"), rows.keys)
        assertEquals(emptySet<String>(), store.away.value)
        assertEquals(Coverage.Elsewhere, PilotLightStore.coverage(null, store.computerStates.value, wall, held = emptySet()))
    }

    /** Bought on Play: `play:<token>` goes to each of the owner's computers, then Play hears it was taken, once it's saved for handing on. */
    @Test
    fun testAPurchaseGoesToEveryOwnerComputerAndIsAcknowledged() = runTest {
        val computers = FakeComputers("a.ts.net" to off, "b.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        assertEquals(listOf(PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial")), store.plans.value)
        store.buy(store.plans.value!!.first(), activity = null)
        assertEquals(1, billing!!.bought.size)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals(listOf("a.ts.net" to "play:t1", "b.ts.net" to "play:t1"), computers.puts)
        assertEquals("acknowledged once, after it was saved", listOf("t1" to true), billing!!.acknowledged)
        assertEquals(listOf("play:t1"), tests)
        assertTrue(store.isActive)
        assertEquals(setOf(true), store.computerStates.value.values.map { (it as PilotLightComputer.Status).status.active }.toSet())
        // Each computer has it now, so the next look sends nothing.
        clock += 61_000
        store.computersAnswered(emptyList())
        assertEquals(2, computers.puts.size)
    }

    /** The test notification is titled as it goes: on, once a computer awake took the purchase, which a purchase's hand-off finishes before the test. */
    @Test
    fun testTheTestSaysPilotLightIsOnOnceAComputerHasThePurchase() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals(listOf("play:t1") to listOf(true), tests to testsOn)
    }

    /**
     * A purchase that comes through Play's updates (approved by a parent, or bought on another
     * phone) shows the line under "You’re Subscribed" only once its hand-off to the computers has
     * ended, through any read of Play meanwhile. A hand-off of an older purchase that ends after
     * the newer one's leaves the line.
     */
    @Test
    fun testAPurchaseFromTheStoresUpdatesShowsTheLineOnlyOnceHandedOn() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        computers.putGate = CompletableDeferred()
        val update = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1")))) }
        runCurrent()
        assertTrue(store.isActive)
        assertFalse("while the purchase is handed on", store.looked.value)
        owned = listOf(purchase("t1", acknowledged = true))
        val read = launch { store.restore(asking = false) }
        runCurrent()
        assertFalse("while a read of Play finds it, before the hand-off ended", store.looked.value)
        computers.putGate!!.complete(Unit)
        update.join()
        read.join()
        runCurrent()
        assertTrue("handed on", store.looked.value)

        computers.statuses["b.ts.net"] = off
        val older = CompletableDeferred<Unit>().also { computers.putGate = it }
        clock += 61_000
        val looking = launch { store.look(emptyList()) }
        runCurrent()
        assertEquals("b.ts.net" to "play:t1", computers.puts.last())
        val newer = CompletableDeferred<Unit>().also { computers.putGate = it }
        val bought = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t2")))) }
        runCurrent()
        assertEquals("b.ts.net" to "play:t2", computers.puts.last())
        assertFalse("a newer purchase, before its hand-off", store.looked.value)
        newer.complete(Unit)
        bought.join()
        runCurrent()
        assertTrue("the newer purchase handed on", store.looked.value)
        older.complete(Unit)
        looking.join()
        runCurrent()
        assertTrue("the older purchase's hand-off ending after it", store.looked.value)
    }

    /** A hand-off a newer listing cancelled partway, whose put lands anyway, leaves the line hidden until one that ends does. */
    @Test
    fun testALookClosedBeforeItsHandOffLeavesTheLineHidden() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        computers.putGate = CompletableDeferred()
        val update = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1")))) }
        runCurrent()
        val listing = launch { store.listed() }
        runCurrent()
        assertEquals(listOf("a.ts.net" to "play:t1", "a.ts.net" to "play:t1"), computers.puts)
        listing.cancelAndJoin()
        assertFalse("the cancelled hand-off", store.looked.value)
        computers.putGate!!.complete(Unit)
        update.join()
        runCurrent()
        assertTrue("the update's own hand-off", store.looked.value)
    }

    /** A look this phone can't make, with no connection to the owner's computers, has nothing to hand on: the line shows once it ends. */
    @Test
    fun testALookThatReachesNoComputerShowsTheLine() = runTest {
        val computers = FakeComputers("a.ts.net" to off).apply { connected = false }
        val store = store(computers)
        store.restore(asking = false)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertFalse("before any look", store.looked.value)
        store.look(emptyList())
        assertTrue(store.looked.value)
        assertEquals(emptyList<Pair<String, String>>(), computers.puts)
    }

    /**
     * Once a hand-off has ended, a later look (each minute while Pilot Light is on, or as a
     * computer comes online) never hides the line under "You’re Subscribed" while it reads, nor
     * does reopening the page, so nothing under it jumps.
     */
    @Test
    fun testALaterLookKeepsTheLineUnderYoureSubscribed() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        assertFalse("not before the screen opened", store.looked.value)
        computers.gate = CompletableDeferred()
        val opening = launch { store.opened(emptyList()) }
        runCurrent()
        assertFalse("while the look is out", store.looked.value)
        computers.gate!!.complete(Unit)
        opening.join()
        assertTrue(store.looked.value)
        computers.gate = CompletableDeferred()
        val later = launch { store.look(emptyList()) }
        runCurrent()
        assertTrue("through a later look", store.looked.value)
        computers.gate!!.complete(Unit)
        later.join()
        assertTrue(store.looked.value)
        computers.gate = CompletableDeferred()
        val reopening = launch { store.opened(emptyList()) }
        runCurrent()
        assertTrue("reopening keeps it", store.looked.value)
        computers.gate!!.complete(Unit)
        reopening.join()
        assertTrue(store.looked.value)
    }

    /** A computer whose every hand-off fails is handed the purchase again at each look: the line shows once the first has ended, and stays through the rest. */
    @Test
    fun testAHandOffThatFailsAtEachLookKeepsTheLine() = runTest {
        val computers = FakeComputers("a.ts.net" to off).apply { failingPuts += "a.ts.net" }
        val store = store(computers)
        // Play is asked, with nothing yet, before any look.
        store.restore(asking = false)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertFalse("before the computers were read", store.looked.value)
        for (look in 1..3) {
            computers.putGate = CompletableDeferred()
            val looking = launch { store.look(emptyList()) }
            runCurrent()
            assertEquals("look $look, its hand-off under way", look > 1, store.looked.value)
            computers.putGate!!.complete(Unit)
            looking.join()
            assertTrue("look $look, its hand-off failed", store.looked.value)
        }
        assertEquals("one at each look", 3, computers.puts.size)
    }

    /**
     * A look the last owner started, still reading at Sign Out, and a hand-off still out then,
     * never show the line for the next owner, nor hide it once shown; nor does a hand-off before
     * the next owner's computers were read. The next owner's own look shows it once its hand-off
     * ends, and Sign Out hides it again.
     */
    @Test
    fun testALookAcrossASignOutLeavesTheNextOwnersLineHidden() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        computers.gate = CompletableDeferred()
        val look = launch { store.look(emptyList()) }
        runCurrent()
        store.ownerForgotten()
        computers.gate!!.complete(Unit)
        look.join()
        runCurrent()
        assertFalse("the last owner's look showed the next owner's line", store.looked.value)
        computers.gate = null

        // The next owner's computers read, and their own hand-off ended, while the last owner's is still out.
        store.restore(asking = false)
        store.look(emptyList())
        assertTrue(store.looked.value)
        computers.hostGates["a.ts.net"] = CompletableDeferred()
        val bought = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1")))) }
        runCurrent()
        store.ownerForgotten()
        store.listed()
        assertFalse("a hand-off before the next owner's computers were read", store.looked.value)
        computers.statuses.remove("a.ts.net")
        computers.statuses["b.ts.net"] = off
        computers.hostGates["b.ts.net"] = CompletableDeferred()
        val next = launch { store.look(emptyList()) }
        runCurrent()
        assertEquals(listOf("a.ts.net" to "play:t1", "b.ts.net" to "play:t1"), computers.puts.takeLast(2))
        assertFalse("read, with both hand-offs out", store.looked.value)
        computers.hostGates["b.ts.net"]!!.complete(Unit)
        next.join()
        runCurrent()
        assertTrue("the next owner's own hand-off", store.looked.value)
        computers.hostGates["a.ts.net"]!!.complete(Unit)
        bought.join()
        runCurrent()
        assertTrue("a hand-off that outlives Sign Out, ending after the next owner's", store.looked.value)

        store.ownerForgotten()
        assertFalse("Sign Out hides it", store.looked.value)
    }

    /**
     * A subscription renewed keeps its token, and the line under "You’re Subscribed", through a
     * hand-off still out. One that lapses (on hold, or paused) and comes back keeps its token too,
     * and waits for its own hand-off, even back before the one begun while it lapsed has ended.
     */
    @Test
    fun testAPurchaseThatLapsesAndComesBackIsHandedOnAgainBeforeTheLine() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertTrue(store.looked.value)
        computers.statuses["b.ts.net"] = off
        computers.failingPuts += "b.ts.net"
        computers.hostGates["b.ts.net"] = CompletableDeferred()
        clock += 61_000
        val looking = launch { store.look(emptyList()) }
        runCurrent()
        assertEquals("b.ts.net" to "play:t1", computers.puts.last())
        owned = listOf(purchase("t1", acknowledged = true))
        val renewal = launch { store.restore(asking = false) }
        runCurrent()
        assertEquals("t1", store.purchase.value?.token)
        assertTrue("a renewal, under the same token, while a hand-off is out", store.looked.value)
        computers.hostGates.remove("b.ts.net")!!.complete(Unit)
        looking.join()
        renewal.join()
        assertTrue(store.looked.value)
        computers.onlineHosts = setOf("a.ts.net")

        // Held, the computer refuses it; back under the same token, it's handed on afresh.
        computers.statuses["a.ts.net"] = PilotLightStatus(refused = true, proof = "play:t1")
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))))
        runCurrent()
        clock += 61_000
        store.look(emptyList())
        assertTrue(store.looked.value)
        computers.putGate = CompletableDeferred()
        val resumed = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", acknowledged = true)))) }
        runCurrent()
        assertEquals("a.ts.net" to "play:t1", computers.puts.last())
        assertFalse("back under the same token, before its hand-off", store.looked.value)
        computers.putGate!!.complete(Unit)
        resumed.join()
        runCurrent()
        assertTrue(store.looked.value)

        // Held again while the computer's copy is handed to one that wakes, and back before that ends.
        computers.putGate = null
        computers.onlineHosts = null
        computers.hostGates["b.ts.net"] = CompletableDeferred()
        val heldAgain = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true)))) }
        runCurrent()
        assertEquals("b.ts.net" to "play:t1", computers.puts.last())
        assertFalse("held, its hand-off out", store.looked.value)
        val puts = computers.puts.size
        computers.putGate = CompletableDeferred()
        val backAgain = launch { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", acknowledged = true)))) }
        runCurrent()
        assertEquals(listOf("b.ts.net" to "play:t1"), computers.puts.drop(puts))
        assertFalse("back while the held one's hand-off is out", store.looked.value)
        computers.hostGates["b.ts.net"]!!.complete(Unit)
        heldAgain.join()
        runCurrent()
        assertFalse("the held one's hand-off ending", store.looked.value)
        computers.putGate!!.complete(Unit)
        backAgain.join()
        runCurrent()
        assertTrue(store.looked.value)
    }

    /** While the one computer is asleep, the test notification says only that the owner is subscribed. */
    @Test
    fun testTheTestSaysYoureSubscribedWhileNoComputerHasThePurchase() = runTest {
        val asleep = FakeComputers("b.ts.net" to off).apply { onlineHosts = emptySet() }
        val other = store(asleep)
        other.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t2"))))
        runCurrent()
        assertTrue(other.looked.value)
        assertEquals(listOf("play:t2") to listOf(false), tests to testsOn)
    }

    /**
     * The phone that buys registers again once its purchase turns a computer's Pilot Light on,
     * so push starts in this launch. A test that waits for an address waits across launches.
     */
    @Test
    fun testABuyRegistersAgainAndTheTestWaitsAcrossLaunches() = runTest {
        val computers = FakeComputers("a.ts.net" to off, "b.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        assertEquals("nothing on yet", 0, registeredAgain)
        testsGo = false
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("once, for both computers", 1, registeredAgain)
        assertEquals(listOf("play:t1"), tests)
        clock += 61_000
        store.computersAnswered(emptyList())
        assertEquals("each has it: nothing turned on", 1, registeredAgain)
        // Ovenlight closed before push gave an address: the next launch sends the test once it has one.
        testsGo = true
        store(computers).addressArrived()
        assertEquals(listOf("play:t1", "play:t1"), tests)
        store(computers).addressArrived()
        assertEquals("sent", 2, tests.size)
    }

    /**
     * Once this phone's own purchase turns a computer's Pilot Light on, every app registers again,
     * a guest's too, as the app wires the store to PushRegistration.registerAgain.
     */
    @Test
    fun testAPurchaseOnThisPhoneRegistersEveryAppAgain() = runTest {
        val nodes = NodeManager(
            FakeClients(), MemoryStore(), MembershipStore(File(temp.root, "Ovenlight")), File(temp.root, "tailscale"),
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { 0L }, {},
        )
        val push = PushRegistration(PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing), MemoryStore(), nodes, backgroundScope, FakeNotices(), FakeAddress(), { emptyList() }, io = StandardTestDispatcher(testScheduler))
        val apps = listOf(
            WebApp("Chores", URI("https://chores.example.ts.net/"), discovered = true),
            WebApp("House Guide", URI("https://guide.other.ts.net/"), membershipID = "m1", sharedBy = "Riley"),
        )
        val posted = Channel<String>(Channel.UNLIMITED)
        val send: Send = { request -> posted.send(request.url.host); FetchResponse(200, "{}".toByteArray()) }
        for (app in apps) {
            push.registerIfDue(app) { send }
            assertEquals(app.host, posted.receive())
        }
        assertEquals("each sent", listOf(null, null), apps.map(push::due))
        val store = store(FakeComputers("a.ts.net" to off), turnedOn = push::registerAgain)
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("each due again", listOf(true, true), apps.map { push.due(it) != null })
    }

    /**
     * A computer that doesn't answer at a launch, asleep say, still covers the owner if its Pilot
     * Light was on when it last answered: only that bit and its purchase's SHA-256 are kept, never its proof. A fresh answer
     * replaces it, and a computer no longer the owner's drops it.
     */
    @Test
    fun testCoverageRemembersAComputerThatDoesntAnswer() = runTest {
        val expires = wall.plusSeconds(30 * 86_400)
        store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws", expires = expires))).computersAnswered(emptyList())
        assertEquals("the host, its expiry and its purchase's SHA-256, never the proof", "a.ts.net=${expires.epochSecond}=${PilotLightStore.sum("apple:jws")}", preferences.getString(PilotLightStore.ACTIVE_KEY))

        val asleep = FakeComputers()
        val launch = store(asleep)
        assertEquals("from the start of the launch", Coverage.Elsewhere, launch.coverage())
        launch.opened(emptyList())
        assertEquals("not listed at all", Coverage.Elsewhere, launch.coverage())
        val unreachable = FakeComputers("a.ts.net" to off).apply { this.unreachable += "a.ts.net" }
        store(unreachable).apply { opened(emptyList()) }.let { assertEquals("listed, but no answer", Coverage.Elsewhere, it.coverage()) }
        assertTrue("nothing handed on from a remembered bit", unreachable.puts.isEmpty() && asleep.puts.isEmpty())

        asleep.owned = setOf("b.ts.net")
        store(asleep).apply { opened(emptyList()) }.let { assertEquals("no longer the owner's", Coverage.None, it.coverage()) }
        assertNull(preferences.getString(PilotLightStore.ACTIVE_KEY))

        preferences.putString(PilotLightStore.ACTIVE_KEY, "a.ts.net")
        store(FakeComputers("a.ts.net" to off)).apply { opened(emptyList()) }.let { assertEquals("a fresh answer", Coverage.None, it.coverage()) }
        assertNull(preferences.getString(PilotLightStore.ACTIVE_KEY))

        // Counted until its expiry and the relay's 3 days of grace, however long it sleeps.
        preferences.putString(PilotLightStore.ACTIVE_KEY, "a.ts.net=${expires.epochSecond}")
        wall = expires.plusSeconds(3 * 86_400 - 60)
        assertEquals("in the grace", Coverage.Elsewhere, store(FakeComputers()).coverage())
        wall = expires.plusSeconds(3 * 86_400 + 60)
        assertEquals("past it", Coverage.None, store(FakeComputers()).coverage())
        store(FakeComputers()).opened(emptyList())
        assertNull(preferences.getString(PilotLightStore.ACTIVE_KEY))

        // One the relay gave no expiry counts from when it was last heard.
        preferences.putString(PilotLightStore.ACTIVE_KEY, "a.ts.net")
        store(FakeComputers()).opened(emptyList())
        assertEquals("a.ts.net=${wall.epochSecond}", preferences.getString(PilotLightStore.ACTIVE_KEY))
        wall = wall.plusSeconds(4 * 86_400)
        assertEquals(Coverage.None, store(FakeComputers()).coverage())

        // Signing out of their own computers forgets them all.
        preferences.putString(PilotLightStore.ACTIVE_KEY, "a.ts.net")
        val signedIn = store(FakeComputers())
        assertEquals(Coverage.Elsewhere, signedIn.coverage())
        signedIn.ownerForgotten()
        assertEquals(Coverage.None, signedIn.coverage())
        assertNull(preferences.getString(PilotLightStore.ACTIVE_KEY))
    }

    /**
     * A refund request goes to the relay's `/v1/refund` with the purchase and its order, and a 200
     * naming one of its five results is its answer. A refusal no retry changes, in the relay's
     * own words (400 `bad_request`, or 403 `not_yours` for an order that isn't the purchase's), is
     * `support`; the same statuses without them, from a proxy in front say, a relay with no such
     * route, its limits, Google unavailable and no network are failures.
     */
    @Test
    fun testARefundRequestReadsOnlyTheRelaysResults() = runTest {
        var sent: Request? = null
        suspend fun post(status: Int, body: String) =
            PilotLightRefund.post("https://relay.example/", { sent = it; FetchResponse(status, body.toByteArray()) }, "play:t1", "GPA.1")
        for (result in listOf("refunded", "trial", "grace", "ended", "support")) assertEquals(result, post(200, """{"result":"$result"}"""))
        val request = sent!!
        assertEquals("https://relay.example/v1/refund", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("""{"order":"GPA.1","proof":"play:t1"}""", okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        assertNull(post(200, """{"result":"sent"}"""))
        assertNull(post(200, "{}"))
        assertEquals("support", post(400, """{"error":"order is the purchase's order ID.","code":"bad_request"}"""))
        assertEquals("support", post(403, """{"error":"This isn't the purchase's order.","code":"not_yours"}"""))
        for (status in listOf(404, 429, 503)) assertNull("$status", post(status, """{"result":"refunded"}"""))
        assertNull("a 403 page from a proxy", post(403, "<html>Forbidden</html>"))
        assertNull("a 400 with no code", post(400, "{}"))
        assertNull("another code", post(403, """{"error":"Forbidden.","code":"forbidden"}"""))
        assertNull("the codes swapped", post(400, """{"error":"This isn't the purchase's order.","code":"not_yours"}"""))
        assertNull("no network", PilotLightRefund.post("https://relay.example/", { null }, "play:t1", "GPA.1"))
    }

    /**
     * The relay answers 200 whatever FCM said, so the test counts as sent only when its result
     * is `sent`. Until then it stays owed and goes again once each return, or once an address
     * comes, while the purchase is still this phone's.
     */
    @Test
    fun testTheTestIsSentOnlyWhenItReachesThePhone() = runTest {
        suspend fun post(status: Int, body: String) =
            PilotLightTest.post("https://relay.example/", { FetchResponse(status, body.toByteArray()) }, "{}")
        assertTrue(post(200, """{"result":{"status":"sent"}}"""))
        assertFalse("FCM failed", post(200, """{"result":{"status":"failed","reason":"UNAVAILABLE"}}"""))
        assertFalse("the address is gone", post(200, """{"result":{"status":"gone"}}"""))
        assertFalse(post(200, "{}"))
        assertFalse(post(429, """{"result":{"status":"sent"}}"""))

        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        testsGo = false
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals(listOf("play:t1"), tests)
        owned = listOf(purchase("t1", acknowledged = true))
        store.cameToFront()
        runCurrent()
        assertEquals("once a return", listOf("play:t1", "play:t1"), tests)
        testsGo = true
        store.cameToFront()
        runCurrent()
        store.cameToFront()
        runCurrent()
        assertEquals("sent: not again", 3, tests.size)
        // Owed for a purchase that's no longer this phone's: it isn't sent, once an address comes
        // or at a return, and it's owed no longer.
        preferences.putString(PilotLightStore.TEST_OWED_KEY, "play:t0")
        store.addressArrived()
        assertEquals("once an address comes", 3, tests.size)
        assertNull(preferences.getString(PilotLightStore.TEST_OWED_KEY))
        preferences.putString(PilotLightStore.TEST_OWED_KEY, "play:t0")
        store.cameToFront()
        runCurrent()
        assertEquals("at a return", 3, tests.size)
        assertNull(preferences.getString(PilotLightStore.TEST_OWED_KEY))
    }

    /**
     * Play is asked at each return while this phone holds a purchase, so a new one is acknowledged
     * before it's refunded: a payment that cleared while Ovenlight was closed, and a purchase whose
     * sheet outlived Ovenlight's process. Once Play says there's none, and 3 days have passed
     * since a sheet showed, a return asks nothing.
     */
    @Test
    fun testAPurchaseIsAcknowledgedThoughOvenlightClosedMeanwhile() = runTest {
        store(FakeComputers("a.ts.net" to off)).apply {
            opened(emptyList())
            billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.Pending))))
            runCurrent()
        }
        owned = listOf(purchase("t1"))
        val computers = FakeComputers("a.ts.net" to off)
        store(computers).cameToFront()
        assertEquals("the payment cleared", listOf("t1" to true), billing!!.acknowledged)

        preferences.remove(PilotLightStore.TOKEN_KEY)
        preferences.remove(PilotLightStore.BOUGHT_KEY)
        owned = emptyList()
        store(computers).apply {
            opened(emptyList())
            buy(plans.value!!.first(), activity = null)
        }
        // The process ended with Play's sheet up, and the purchase went through.
        owned = listOf(purchase("t2"))
        store(computers).cameToFront()
        assertEquals(listOf("t2" to true), billing!!.acknowledged)

        // On a phone not signed in, the process ended with the sheet up and nothing bought yet:
        // each return asks Play, since the person may still be paying, until 3 days after the
        // sheet showed, when Play would refund a purchase from it anyway.
        preferences.remove(PilotLightStore.TOKEN_KEY)
        preferences.remove(PilotLightStore.BOUGHT_KEY)
        owned = emptyList()
        store(computers).apply {
            opened(emptyList())
            buy(plans.value!!.first(), activity = null)
        }
        store(computers).cameToFront()
        billingsMade = 0
        store(computers).cameToFront()
        assertEquals("still asked", 1, billingsMade)
        wall = wall.plus(Duration.ofDays(3))
        billingsMade = 0
        store(computers).cameToFront()
        assertEquals(0, billingsMade)
    }

    /**
     * On account hold, Play returns the subscription as suspended: Pilot Light reads as off, and
     * the screen asks to fix the payment in Google Play. Buying again finds it owned, and an
     * owned answer with no purchase that counts opens Play's page, where the payment is fixed. One
     * whose restore Play doesn't answer shows why.
     */
    @Test
    fun testAHeldSubscriptionCanBeFixedFromTheApp() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        assertFalse(store.boughtOnPlayHere)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertFalse(store.onHold.value)
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        store.restore(asking = true)
        assertTrue(store.onHold.value)
        assertEquals(Coverage.None, PilotLightStore.coverage(store.purchase.value, emptyMap(), wall, held = emptySet()))
        assertTrue("Manage still shows", store.boughtOnPlayHere)
        assertTrue(store(FakeComputers()).boughtOnPlayHere)

        store.buy(store.plans.value!!.first(), activity = null)
        billing!!.updated(PurchaseUpdate.Owned)
        runCurrent()
        assertEquals("Play's page opens", 1, managesOpened)
        owned = null
        billing!!.updated(PurchaseUpdate.Owned)
        runCurrent()
        assertEquals("not while Play can't be asked", 1, managesOpened)
        assertEquals("the restore's problem shows", BillingProblem.Offline.message, store.problem.value)
        owned = listOf(purchase("t1", acknowledged = true))
        billing!!.updated(PurchaseUpdate.Owned)
        runCurrent()
        assertEquals("not once Play shows it again", 1, managesOpened)
        assertFalse(store.onHold.value)
        assertEquals(Coverage.Own, PilotLightStore.coverage(store.purchase.value, emptyMap(), wall, held = emptySet()))
    }

    /** A held or paused subscription a computer still answers for with its `play:` proof reads as off everywhere the store's coverage is read: Settings, the launcher's card and the offer. */
    @Test
    fun testAHeldSubscriptionAComputerStillCountsReadsAsOff() = runTest {
        val store = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1", expires = wall.plus(Duration.ofDays(30)))))
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        store.opened(emptyList())
        store.restore(asking = true)
        assertTrue(store.onHold.value)
        assertFalse(store.isActive)
        assertEquals(Coverage.None, store.coverage())
    }

    /** Held here, an App Store purchase on a computer that doesn't answer this launch still covers. */
    @Test
    fun testAHeldSubscriptionCountsARememberedAppStorePurchase() = runTest {
        val expires = wall.plus(Duration.ofDays(30))
        store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws", expires = expires))).computersAnswered(emptyList())
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        val store = store(FakeComputers())
        store.opened(emptyList())
        store.restore(asking = true)
        assertTrue(store.onHold.value)
        assertEquals(Coverage.Elsewhere, store.coverage())
    }

    /**
     * Held here, another Google account's Play purchase on a computer that doesn't answer this
     * launch still covers. One of this phone's own, the held one, doesn't, though the computer
     * answered with it before Play first showed it as this phone's.
     */
    @Test
    fun testAHeldSubscriptionCountsARememberedPurchaseOfAnotherGoogleAccount() = runTest {
        val expires = wall.plus(Duration.ofDays(30))
        store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1", expires = expires))).computersAnswered(emptyList())
        assertEquals("before Play is asked", "a.ts.net=${expires.epochSecond}=${PilotLightStore.sum("play:t1")}", preferences.getString(PilotLightStore.ACTIVE_KEY))
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        val held = store(FakeComputers())
        held.opened(emptyList())
        assertTrue(held.onHold.value)
        assertEquals("this phone's own, held", Coverage.None, held.coverage())

        store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t9", expires = expires))).computersAnswered(emptyList())
        val other = store(FakeComputers())
        other.opened(emptyList())
        assertTrue(other.onHold.value)
        assertEquals("another Google account's", Coverage.Elsewhere, other.coverage())
    }

    /**
     * Play showing none of ours is no sign of a refund: the phone may be on another Play account,
     * and the purchase still counts, on a computer remembered from an earlier launch or one that
     * answers in this one. A refund shows through the computer: once the relay refuses the
     * purchase, its answer reads refused, it covers nothing, and it isn't remembered. One from
     * another store still counts.
     */
    @Test
    fun testARefundedOwnPurchaseRememberedOnAnAsleepComputerNoLongerCovers() = runTest {
        val expires = wall.plus(Duration.ofDays(365))
        owned = listOf(purchase("t1", acknowledged = true))
        val bought = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1", expires = expires)))
        bought.restore(asking = false)
        bought.computersAnswered(emptyList())

        owned = emptyList()
        val missing = store(FakeComputers())
        assertEquals("before Play is asked", Coverage.Elsewhere, missing.coverage())
        missing.opened(emptyList())
        assertEquals("Play shows none of ours", Coverage.Elsewhere, missing.coverage())
        assertEquals("at the next launch too", Coverage.Elsewhere, store(FakeComputers()).coverage())
        val awake = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1", expires = expires)))
        awake.opened(emptyList())
        assertEquals("answered this launch", Coverage.Elsewhere, awake.coverage())

        val refused = store(FakeComputers("a.ts.net" to PilotLightStatus(active = false, refused = true)))
        refused.opened(emptyList())
        assertEquals("the relay refused it", Coverage.None, refused.coverage())
        assertEquals("asleep at the next launch", Coverage.None, store(FakeComputers()).coverage())

        store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws", expires = expires))).computersAnswered(emptyList())
        val apple = store(FakeComputers())
        apple.opened(emptyList())
        assertEquals("another store's", Coverage.Elsewhere, apple.coverage())
    }

    /** A hold or pause lifted in Google Play while Ovenlight was away is found on the next return, so Settings and the launcher read Pilot Light as on. */
    @Test
    fun testAHoldLiftedOutsideOvenlightIsFoundOnReturn() = runTest {
        val store = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1", expires = wall.plus(Duration.ofDays(30)))))
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        store.opened(emptyList())
        store.restore(asking = true)
        assertTrue(store.onHold.value)
        owned = listOf(purchase("t1", acknowledged = true))
        store.cameToFront()
        runCurrent()
        assertFalse(store.onHold.value)
        assertEquals(Coverage.Own, store.coverage())
    }

    /** A Play subscription in its grace period, which Billing still returns as purchased, covers the owner whatever the computers say. */
    @Test
    fun testAPurchaseInGraceIsStillOwn() = runTest {
        owned = listOf(purchase("t1", acknowledged = true))
        val refused = FakeComputers("a.ts.net" to PilotLightStatus(refused = true, proof = "play:t1"))
        val store = store(refused)
        store.opened(emptyList())
        assertEquals(Coverage.Own, store.coverage())
        assertTrue(store.isActive)
        assertEquals(Coverage.Own, PilotLightStore.coverage(purchase("t1"), mapOf("a.ts.net" to PilotLightComputer.Status(PilotLightStatus(refused = true))), wall, held = emptySet()))
    }

    /** A purchase that waits for approval, as a family's purchase approval holds one, says so over the plans, with no problem to show. */
    @Test
    fun testAPurchaseWaitingForApprovalSaysSo() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        store.buy(store.plans.value!!.first(), activity = null)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.Pending))))
        runCurrent()
        assertNull(store.problem.value)
        assertTrue(store.pending.value)
    }

    /** A purchase waiting for Google Play to confirm it shows as pending and hands nothing over, until Play does. */
    @Test
    fun testAPendingPurchaseHandsNothingOver() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.Pending))))
        runCurrent()
        assertTrue(store.pending.value)
        assertFalse(store.isActive)
        assertEquals(emptyList<Pair<String, String>>(), computers.puts)
        assertEquals(emptyList<Pair<String, Boolean>>(), billing!!.acknowledged)
        assertEquals(emptyList<String>(), tests)
        assertNull(preferences.getString(PilotLightStore.TOKEN_KEY))
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertFalse(store.pending.value)
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
    }

    /** A payment that comes through while Ovenlight is closed is found at the next launch, handed on and acknowledged. */
    @Test
    fun testAPendingPurchaseIsFoundAtTheNextLaunch() = runTest {
        store(FakeComputers("a.ts.net" to off)).apply {
            opened(emptyList())
            billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.Pending))))
            runCurrent()
        }
        owned = listOf(purchase("t1"))
        val computers = FakeComputers("a.ts.net" to off)
        store(computers).computersAnswered(emptyList())
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
    }

    /**
     * A purchase this phone made that isn't settled, its payment waiting or its acknowledgment
     * not taken, is settled by a background job without Ovenlight being opened: Play refunds
     * one not acknowledged in 3 days.
     */
    @Test
    fun testAnUnsettledPurchaseIsSettledInTheBackground() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        assertEquals("nothing bought, nothing to settle", 0, settlesScheduled)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.Pending))))
        runCurrent()
        assertEquals(1, settlesScheduled)
        owned = listOf(purchase("t1", PlayPurchase.State.Pending))
        assertFalse("the payment still waits: the job goes again", store.settle())
        // The payment came through while Ovenlight was closed, and Play didn't take the acknowledgment.
        billing!!.acknowledges = false
        owned = listOf(purchase("t1"))
        assertFalse(store.settle())
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        billing!!.acknowledges = true
        assertTrue(store.settle())
        assertEquals(listOf("t1" to true, "t1" to true), billing!!.acknowledged)
        val restores = billing!!.restores
        assertTrue("settled: Play isn't asked", store.settle())
        assertEquals(restores, billing!!.restores)
        // The next launch has nothing to settle.
        assertFalse(store(computers).unsettled)
    }

    /** Play's answer and its purchase listener's can overlap while an acknowledgment is on its way: it is sent once. */
    @Test
    fun testAnAcknowledgmentInFlightIsntSentAgain() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val gate = CompletableDeferred<Unit>()
        billing!!.acknowledgeGate = gate
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        owned = listOf(purchase("t1"))
        val restore = async { store.restore(asking = true) }
        runCurrent()
        gate.complete(Unit)
        restore.await()
        runCurrent()
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
        assertFalse(store.unsettled)
    }

    /** Play's purchase listener is newer than a restore's question still out: the purchase it brings outlasts that restore's older answer. */
    @Test
    fun testAPurchaseHeardWhileARestoreWaitsOutlastsItsOlderAnswer() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        // What Play had when the restore asked.
        owned = emptyList()
        val gate = CompletableDeferred<Unit>()
        billing!!.purchasesGate = gate
        val restore = async { store.restore(asking = false) }
        runCurrent()
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        gate.complete(Unit)
        restore.await()
        runCurrent()
        assertEquals("play:t1", store.ownProof)
        assertTrue("the plans aren't offered again", store.isActive)
    }

    /** Restores that overlap share one answer from Play, so the one empty answer an unacknowledged purchase survives isn't counted twice. */
    @Test
    fun testOverlappingRestoresShareOnePlayAnswer() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.acknowledges = false
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        owned = emptyList()
        val asked = billing!!.restores
        val gate = CompletableDeferred<Unit>()
        billing!!.purchasesGate = gate
        val restores = List(3) { async { store.restore(asking = false) } }
        runCurrent()
        gate.complete(Unit)
        restores.awaitAll()
        runCurrent()
        assertEquals("one answer for the three", asked + 1, billing!!.restores)
        assertEquals("one empty answer doesn't end it", "play:t1", store.ownProof)
        assertTrue(store.unsettled)
        billing!!.purchasesGate = null
        store.restore(asking = false)
        assertEquals("the next one is a second empty answer", asked + 2, billing!!.restores)
        assertNull(store.ownProof)
    }

    /** A restore that finished while the screen was still asking for its plans is the answer it opens with, not one more. */
    @Test
    fun testOpeningTheScreenSharesTheRestoreThatFinishedMeanwhile() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.acknowledges = false
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        owned = emptyList()
        val asked = billing!!.restores
        val gate = CompletableDeferred<Unit>()
        billing!!.plansGate = gate
        val opening = async { store.opened(emptyList()) }
        runCurrent()
        store.restore(asking = false)
        gate.complete(Unit)
        opening.await()
        runCurrent()
        assertEquals("one answer for both", asked + 1, billing!!.restores)
        assertEquals("one empty answer doesn't end it", "play:t1", store.ownProof)
    }

    /**
     * An acknowledgment Play didn't take is asked again each time Ovenlight comes to the front,
     * in the same process too, though every computer has the purchase: Play refunds one not
     * acknowledged in 3 days. Once taken, a return still asks Play, once, and acknowledges nothing again.
     */
    @Test
    fun testAFailedAcknowledgmentIsAskedAgainEachReturn() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        billing!!.acknowledges = false
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        owned = listOf(purchase("t1"))
        store.cameToFront()
        store.cameToFront()
        assertEquals("asked at each return", listOf("t1" to true, "t1" to true, "t1" to true), billing!!.acknowledged)
        billing!!.acknowledges = true
        store.cameToFront()
        store.cameToFront()
        assertEquals("taken: no more", 4, billing!!.acknowledged.size)
        billingsMade = 0
        store(computers).cameToFront()
        assertEquals("the next launch asks Play once", 1, billingsMade)
        assertEquals("and acknowledges nothing again", 0, billing!!.acknowledged.size)
        // One Play says was acknowledged elsewhere is saved as acknowledged.
        preferences.remove(PilotLightStore.ACKNOWLEDGED_KEY)
        owned = listOf(purchase("t1", acknowledged = true))
        store(computers).cameToFront()
        assertEquals("t1", preferences.getString(PilotLightStore.ACKNOWLEDGED_KEY))
        assertEquals(0, billing!!.acknowledged.size)
    }

    /**
     * Android only: the phone learns its purchase from Play's billing, which a launch's first
     * return asks once with no page open: a saved, acknowledged purchase that every computer holds
     * reads as this phone's own, renewing here, before any page asks.
     */
    @Test
    fun testALaunchsFirstReturnFindsThePurchaseWithNoPageOpen() = runTest {
        preferences.putString(PilotLightStore.TOKEN_KEY, "t1")
        preferences.putString(PilotLightStore.ACKNOWLEDGED_KEY, "t1")
        preferences.putBoolean(PilotLightStore.BOUGHT_KEY, true)
        preferences.putBoolean(PilotLightStore.BOUGHT_HERE_KEY, true)
        owned = listOf(purchase("t1", acknowledged = true))
        val store = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1")))
        store.cameToFront()
        runCurrent()
        assertEquals(Coverage.Own, store.coverage())
        assertTrue(store.renewsHere)
        assertEquals("one ask", 1, billing!!.restores)
        assertEquals(0, billing!!.acknowledged.size)
    }

    /**
     * Android only: nothing saved decides the return's ask. A reinstalled buyer's phone, signed in
     * to the owner's computers with nothing saved, finds the purchase Play still holds at its first
     * return with no page open: it reads as this phone's own, renewing here, and one not yet
     * acknowledged is acknowledged.
     */
    @Test
    fun testAReinstalledBuyersFirstReturnFindsThePurchase() = runTest {
        signedIn = true
        owned = listOf(purchase("t1"))
        val store = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1")))
        store.cameToFront()
        runCurrent()
        assertEquals(Coverage.Own, store.coverage())
        assertTrue(store.renewsHere)
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
    }

    /**
     * Android only: a settled phone's return still asks Play, so a new purchase Play holds
     * unacknowledged, a resubscribe in the Play Store say, is acknowledged then, though no
     * computer answers.
     */
    @Test
    fun testANewPurchaseFoundAtASettledReturnIsAcknowledged() = runTest {
        val store = store(FakeComputers())
        owned = listOf(purchase("t1"))
        store.restore(asking = false)
        assertFalse(store.unsettled)
        owned = listOf(purchase("t2"))
        store.cameToFront()
        assertEquals("play:t2", store.ownProof)
        assertEquals(listOf("t1" to true, "t2" to true), billing!!.acknowledged)
        assertFalse(store.unsettled)
    }

    /**
     * Android only: once Play's sheet shows, the background job is due, so a payment the sheet
     * took is acknowledged though the process ended before its listener answered and Ovenlight
     * isn't opened again. While the sheet is up in this process, the job leaves Play alone. A
     * free month bought so keeps its record, and both its reminders are armed.
     */
    @Test
    fun testAPurchaseWhoseProcessEndedWithTheSheetUpSettlesInTheBackground() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        val plan = store.plans.value!!.first()
        assertEquals("P1M", plan.trial)
        store.buy(plan, activity = null)
        assertEquals(1, settlesScheduled)
        assertTrue(store.unsettled)
        val restores = billing!!.restores
        assertFalse("the sheet is up: the job goes again later", store.settle())
        assertEquals(restores, billing!!.restores)
        // The process ended with the sheet up, and the purchase went through.
        owned = listOf(purchase("t1").copy(time = wall.toEpochMilli()))
        val later = store(computers)
        assertTrue(later.unsettled)
        assertTrue(later.settle())
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
        assertFalse(later.unsettled)
        val record = PilotLightReminder.Record(wall.toEpochMilli(), plan.basePlan)
        assertEquals(record.encoded, preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertEquals(record.due(java.time.ZoneOffset.UTC).withIndex().associate { it.index to it.value }, reminders)
        assertEquals(2, reminders.size)
        assertNull("gone with the purchase", preferences.getString(PilotLightStore.BUYING_FREE_MONTH_KEY))
        assertTrue("in the free month", later.freeMonthRenews)
        wall = record.ends(java.time.ZoneOffset.UTC).toInstant()
        assertFalse("once it's over", later.freeMonthRenews)
    }

    /**
     * Android only: a purchase from over an hour before the free month's sheet showed, as when
     * the Play Store is switched to another Google account that holds Pilot Light while the sheet
     * waits, isn't the free month: it gets no record and no reminder. One within the hour is,
     * since the phone's clock that timed the sheet may run ahead of Play's.
     */
    @Test
    fun testAPurchaseFromBeforeTheSheetGetsNoFreeMonth() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        for ((minutes, free) in listOf(59L to true, 61L to false)) {
            val saved = MemoryStore()
            reminders.clear()
            val store = store(computers, saved)
            store.opened(emptyList())
            store.buy(store.plans.value!!.first(), activity = null)
            // The process ended with the sheet up, and Play shows a purchase from before it showed.
            owned = listOf(purchase("paid").copy(time = (wall - Duration.ofMinutes(minutes)).toEpochMilli()))
            assertTrue(store(computers, saved).settle())
            assertEquals("$minutes minutes before", free, saved.getString(PilotLightStore.FREE_MONTH_KEY) != null)
            assertEquals("$minutes minutes before", if (free) 2 else 0, reminders.size)
            assertNull(saved.getString(PilotLightStore.BUYING_FREE_MONTH_KEY))
        }
    }

    /**
     * Android only: a free month that starts pending, waiting on a family member's approval say,
     * keeps what its sheet saved, so the purchase Play shows once it's approved gets its record
     * and both reminders. A canceled sheet keeps nothing.
     */
    @Test
    fun testAFreeMonthThatStartsPendingGetsItsReminders() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.plans = listOf(monthlyTrial, yearlyTrial)
        store.buy(monthlyTrial, activity = null)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("free", PlayPurchase.State.Pending))))
        runCurrent()
        assertTrue(store.pending.value)
        assertNull(preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        wall = Instant.parse("2027-01-16T08:00:00Z")
        owned = listOf(purchase("free").copy(time = wall.toEpochMilli()))
        store.restore(asking = false)
        assertEquals("${wall.toEpochMilli()} monthly", preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertEquals(2, reminders.size)
        assertNull("gone with the purchase", preferences.getString(PilotLightStore.BUYING_FREE_MONTH_KEY))
        store.buy(monthlyTrial, activity = null)
        assertNotNull(preferences.getString(PilotLightStore.BUYING_FREE_MONTH_KEY))
        billing!!.updated(PurchaseUpdate.Canceled)
        runCurrent()
        assertNull(preferences.getString(PilotLightStore.BUYING_FREE_MONTH_KEY))
    }

    /**
     * Android only: once the process ended with Play's sheet up, an answer from Play with no
     * purchase keeps the background job asking, since the person may still be paying, and a
     * purchase Play shows after is acknowledged.
     */
    @Test
    fun testAnEmptyAnswerWhileTheSheetMayBeUpKeepsTheJobAsking() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        store(computers).apply {
            opened(emptyList())
            buy(plans.value!!.first(), activity = null)
        }
        // The process ended with the sheet up, and Play has no purchase yet.
        val later = store(computers)
        assertFalse("the job goes again", later.settle())
        assertTrue(later.unsettled)
        assertFalse(store(computers).settle())
        owned = listOf(purchase("t1"))
        assertTrue(store(computers).settle())
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
        assertFalse(store(computers).unsettled)
    }

    /**
     * Android only: the wait for a sheet that outlived its process ends 3 days after the sheet
     * showed, when Play would refund a purchase from it anyway: the job ends, and Play isn't
     * asked for it again.
     */
    @Test
    fun testTheSheetsWaitEndsThreeDaysAfterItShowed() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        store(computers).apply {
            opened(emptyList())
            buy(plans.value!!.first(), activity = null)
        }
        wall = wall.plus(Duration.ofDays(3)).minusSeconds(1)
        assertFalse("still waiting", store(computers).settle())
        wall = wall.plusSeconds(1)
        billingsMade = 0
        val later = store(computers)
        assertFalse(later.unsettled)
        assertTrue("the job ends", later.settle())
        later.cameToFront()
        assertEquals("Play isn't asked", 0, billingsMade)
    }

    /**
     * Android only: an answer from Play asked before the sheet showed, as the purchase screen's
     * opening asks, can land after a plan is tapped. With no purchase in it, the sheet's wait
     * goes on, so a process that ends with the sheet up still has its purchase looked for.
     */
    @Test
    fun testAnOlderEmptyAnswerDoesntEndTheSheetsWait() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        purchasesHeld = CompletableDeferred()
        val store = store(computers)
        val opening = async { store.opened(emptyList()) }
        runCurrent()
        assertEquals("Play was asked before the tap", 1, billing!!.restores)
        store.buy(store.plans.value!!.first(), activity = null)
        purchasesHeld!!.complete(Unit)
        opening.await()
        runCurrent()
        // The process ends with the sheet up.
        assertTrue(store(computers).unsettled)
    }

    /**
     * Android only: a second tap while Play's sheet is up opens no second sheet. Once the sheet
     * answers, a cancel included, a tap opens it again, and a cancel leaves nothing to settle.
     * A sheet that didn't open holds nothing back.
     */
    @Test
    fun testASecondTapOpensNoSecondSheet() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val plan = store.plans.value!!.first()
        store.buy(plan, activity = null)
        store.buy(plan, activity = null)
        assertEquals(1, billing!!.bought.size)
        billing!!.updated(PurchaseUpdate.Canceled)
        runCurrent()
        assertFalse("canceled: nothing to settle", store.unsettled)
        store.buy(plan, activity = null)
        assertEquals(2, billing!!.bought.size)
        billing!!.updated(PurchaseUpdate.Canceled)
        runCurrent()
        billing!!.problem = BillingProblem.Offline
        store.buy(plan, activity = null)
        billing!!.problem = null
        store.buy(plan, activity = null)
        assertEquals(3, billing!!.bought.size)
    }

    /**
     * A purchase whose acknowledgment Play didn't take stays owed through one answer with no
     * purchase, so the background job goes on to acknowledge it before Play refunds it; a second
     * such answer in a row means it is gone.
     */
    @Test
    fun testAnEmptyAnswerDoesntEndAnUnacknowledgedPurchase() = runTest {
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.acknowledges = false
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertTrue(store.unsettled)
        owned = emptyList()
        assertFalse("the job goes again", store.settle())
        assertTrue(store.unsettled)
        assertEquals("play:t1", store.ownProof)
        owned = listOf(purchase("t1"))
        billing!!.acknowledges = true
        assertTrue("Play has it again: acknowledged", store.settle())
        assertEquals(listOf("t1" to true, "t1" to true), billing!!.acknowledged)
        assertFalse(store.unsettled)

        billing!!.acknowledges = false
        owned = listOf(purchase("t2"))
        store.restore(asking = true)
        owned = emptyList()
        assertFalse(store.settle())
        assertTrue(store.settle())
        assertNull("two in a row: gone", store.ownProof)
        assertFalse(store.unsettled)
    }

    /**
     * Restore says what Play found once Play answers, as the screen's opening does: a computer
     * owed the purchase hears of it after, however long it takes, and the screen's read of the
     * computers doesn't wait for Play.
     */
    @Test
    fun testRestoreDoesNotWaitForHandOffs() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.computersAnswered(emptyList())
        owned = listOf(purchase("t1", acknowledged = true))
        val handOff = CompletableDeferred<Unit>().also { computers.putGate = it }
        val found = async { store.restoreStarted() }
        runCurrent()
        assertTrue("answered with the hand-off out", found.isCompleted)
        assertNull("the screen says it's on", found.await())
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        handOff.complete(Unit)
        runCurrent()
        assertTrue("the hand-off still lands", (store.computerStates.value["a.ts.net"] as PilotLightComputer.Status).status.active)

        val reads = computers.reads
        val plans = CompletableDeferred<Unit>()
        billing!!.plansGate = plans
        val opening = launch { store.opened(emptyList()) }
        runCurrent()
        assertEquals("read while Play is asked", reads + 1, computers.reads)
        plans.complete(Unit)
        opening.join()
    }

    /**
     * The screen opens while Play's purchases answer is out and a computer's covering answer
     * lands first: Play has answered nothing yet, so the purchase the computer holds may be this
     * phone's. Play then holding none is its answer.
     */
    @Test
    fun testACoveringComputerLandsBeforePlaysFirstPurchasesAnswer() = runTest {
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t1", expires = wall.plusSeconds(86_400)))
        val store = store(computers)
        purchasesHeld = CompletableDeferred()
        val opening = launch { store.opened(emptyList()) }
        runCurrent()
        assertEquals(Coverage.Elsewhere, store.coverage())
        assertEquals("no answer from Play yet", 0, store.restoreAnswers.value)
        owned = emptyList()
        purchasesHeld!!.complete(Unit)
        opening.join()
        assertEquals("Play holds none", 1, store.restoreAnswers.value)
    }

    /** Restore subscription finds the account's subscription and hands it on; one acknowledged already isn't again. */
    @Test
    fun testRestoreHandsOnTheAccountsPurchase() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.computersAnswered(emptyList())
        owned = listOf(purchase("t1", acknowledged = true))
        store.restore(asking = true)
        runCurrent()
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        assertEquals(emptyList<Pair<String, Boolean>>(), billing!!.acknowledged)
        // The test goes once a purchase, however it was found (testTheTestOpensOnlyWithTheSelfKey).
        runCurrent()
        assertEquals("a restore asks for the test", listOf("play:t1"), tests)
        // Play has none any more: the saved token goes, and nothing is handed on.
        owned = emptyList()
        store.restore(asking = true)
        assertNull(store.ownProof)
        // Play couldn't be reached: what was saved stays.
        owned = listOf(purchase("t2", acknowledged = true))
        store.restore(asking = true)
        owned = null
        store.restore(asking = true)
        assertEquals("play:t2", store.ownProof)
        // Already owned: the sheet's answer restores.
        owned = listOf(purchase("t3", acknowledged = true))
        billing!!.updated(PurchaseUpdate.Owned)
        runCurrent()
        assertEquals("play:t3", store.ownProof)
    }

    /**
     * A phone with no purchase of its own hands what one of the owner's computers holds,
     * whatever store sold it, to each that has none the relay takes, and never starts Play's
     * billing to do it.
     */
    @Test
    fun testAProofOnOneComputerGoesToTheOthers() = runTest {
        val computers = FakeComputers(
            "a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws"), "b.ts.net" to off, "c.ts.net" to PilotLightStatus(refused = true),
        )
        val store = store(computers)
        store.computersAnswered(emptyList())
        assertEquals(listOf("b.ts.net" to "apple:jws", "c.ts.net" to "apple:jws"), computers.puts)
        assertFalse(store.billingStarted)
        // A computer that doesn't show its purchase has none to hand on.
        val hidden = FakeComputers("a.ts.net" to PilotLightStatus(active = true), "b.ts.net" to off)
        store(hidden).computersAnswered(emptyList())
        assertEquals(emptyList<Pair<String, String>>(), hidden.puts)
        // One whose purchase the relay takes keeps it, so two phones don't take turns replacing it.
        preferences.putString(PilotLightStore.TOKEN_KEY, "t1")
        val both = FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws"), "b.ts.net" to off)
        store(both).computersAnswered(emptyList())
        assertEquals(listOf("b.ts.net" to "play:t1"), both.puts)
    }

    /** Play may still say a purchase isn't acknowledged after it was: it's acknowledged once, across launches too. */
    @Test
    fun testAnAcknowledgmentIsNotRepeated() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        repeat(2) { billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1")))) }
        runCurrent()
        owned = listOf(purchase("t1"))
        store.restore(asking = true)
        assertEquals(listOf("t1" to true), billing!!.acknowledged)
        // Each update and restore asks for the test, which goes once a purchase (testTheTestOpensOnlyWithTheSelfKey).
        runCurrent()
        assertEquals(listOf("play:t1"), tests)
        val again = store(FakeComputers("a.ts.net" to off))
        again.restore(asking = true)
        assertEquals(emptyList<Pair<String, Boolean>>(), billing!!.acknowledged)
        // A new purchase, a resubscribe say, is acknowledged too.
        owned = listOf(purchase("t2"))
        again.restore(asking = true)
        assertEquals(listOf("t2" to true), billing!!.acknowledged)
    }

    /**
     * A purchase the relay turned down shows as the computer's `refused`, and a lapsed one as
     * not active: each gets this phone's purchase, at most hourly, as any computer without one.
     */
    @Test
    fun testARefusedProofShows() = runTest {
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(refused = true), "b.ts.net" to PilotLightStatus(proof = "apple:lapsed"))
        val store = store(computers)
        store.opened(emptyList())
        assertEquals(mapOf("a.ts.net" to true, "b.ts.net" to false), store.computerStates.value.mapValues { (it.value as PilotLightComputer.Status).status.refused })
        assertEquals("a lapsed purchase isn't handed on", emptyList<Pair<String, String>>(), computers.puts)
        assertEquals(Coverage.None, store.coverage())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals(listOf("a.ts.net" to "play:t1", "b.ts.net" to "play:t1"), computers.puts)
        computers.statuses["a.ts.net"] = PilotLightStatus(refused = true, proof = "play:t1")
        clock += 61_000
        store.computersAnswered(emptyList())
        assertEquals("not again within the hour", 2, computers.puts.size)
        assertEquals("Pilot Light is off for the computer with Chores.", PilotLightCopy.stopped(listOf("Chores"), only = false))
        // A problem Play's sheet reports shows as the purchase screen's alert.
        billing!!.problem = BillingProblem.Offline
        store.buy(store.plans.value!!.first(), activity = null)
        assertEquals(BillingProblem.Offline.message, store.problem.value)
        store.problemShown()
        billing!!.updated(PurchaseUpdate.Failed(BillingProblem.Unavailable))
        runCurrent()
        assertEquals(BillingProblem.Unavailable.message, store.problem.value)
    }

    /**
     * A purchase that counts again under the proof a computer refused, as a Play subscription
     * back from account hold or a pause keeps its token, reaches that computer in the same
     * launch: at once when a restore finds it, else at the first look an hour after it was
     * last handed there. Within the hour it isn't sent again.
     */
    @Test
    fun testAPurchaseThatCountsAgainReachesTheComputerThatRefusedIt() = runTest {
        // Bought on an iPhone, which another computer holds: the relay refused it a moment ago.
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(refused = true, proof = "apple:jws"), "b.ts.net" to PilotLightStatus(active = true, proof = "apple:jws"))
        computers.refusedProofs += "apple:jws"
        val store = store(computers)
        store.computersAnswered(emptyList())
        assertEquals(listOf("a.ts.net" to "apple:jws"), computers.puts)
        computers.refusedProofs -= "apple:jws"
        clock += 61_000
        store.computersAnswered(emptyList())
        assertEquals("not again within the hour", 1, computers.puts.size)
        clock += 3_600_000
        store.computersAnswered(emptyList())
        assertEquals("an hour on, to the computer that still refuses it", listOf("a.ts.net" to "apple:jws", "a.ts.net" to "apple:jws"), computers.puts)
        assertTrue((store.computerStates.value.getValue("a.ts.net") as PilotLightComputer.Status).status.active)
        assertEquals("a phone that never bought on Play asks Play nothing", 0, billingsMade)

        // Another phone's launch during an account hold: Play shows the purchase suspended, and
        // the computer the relay refused it to keeps its refusal, so nothing is handed meanwhile.
        val phone = MemoryStore()
        phone.putString(PilotLightStore.TOKEN_KEY, "t1")
        phone.putString(PilotLightStore.ACKNOWLEDGED_KEY, "t1")
        phone.putBoolean(PilotLightStore.BOUGHT_KEY, true)
        phone.putBoolean(PilotLightStore.BOUGHT_HERE_KEY, true)
        val held = FakeComputers("a.ts.net" to PilotLightStatus(refused = true, proof = "play:t1"))
        held.refusedProofs += "play:t1"
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        val launch = store(held, phone)
        launch.cameToFront()
        launch.computersAnswered(emptyList())
        assertEquals(emptyList<Pair<String, String>>(), held.puts)
        assertEquals(Coverage.None, launch.coverage())
        // The payment fixed in the Play Store, a restore finds the same token.
        owned = listOf(purchase("t1", acknowledged = true))
        held.refusedProofs -= "play:t1"
        clock += 600_000
        launch.restore(asking = true)
        runCurrent()
        assertEquals("handed at once", listOf("a.ts.net" to "play:t1"), held.puts)
        assertTrue((launch.computerStates.value.getValue("a.ts.net") as PilotLightComputer.Status).status.active)
    }

    /**
     * Rule 6: Play's billing starts when the person opens Pilot Light or restores, or at a
     * launch only when this phone ever bought on Play and one of the owner's computers lacks a
     * purchase the relay takes, and then at most every four hours. A phone that never bought on Play never
     * starts it.
     */
    @Test
    fun testBillingStartsOnlyWhenItsNeeded() = runTest {
        val covered = FakeComputers("a.ts.net" to PilotLightStatus(active = true))
        store(covered).computersAnswered(emptyList())
        val lacking = FakeComputers("a.ts.net" to off)
        val neverBought = store(lacking)
        neverBought.computersAnswered(emptyList())
        neverBought.cameToFront()
        assertEquals("never bought here", 0, billingsMade)
        preferences.putBoolean(PilotLightStore.BOUGHT_HERE_KEY, true)
        store(covered).computersAnswered(emptyList())
        assertEquals("every computer covered", 0, billingsMade)
        val launch = store(lacking)
        launch.computersAnswered(emptyList())
        assertEquals(1, billingsMade)
        assertEquals(1, billing!!.restores)
        clock += 61_000
        launch.computersAnswered(emptyList())
        assertEquals("not again within hours", 1, billing!!.restores)
        clock += 10_000
        launch.computersAnswered(emptyList())
        assertEquals("a look waits a minute", 1, billing!!.restores)
        launch.opened(emptyList())
        assertEquals("opening Pilot Light asks Play", 2, billing!!.restores)
        assertEquals("one billing client a launch", 1, billingsMade)
        // Play found none of ours: the subscription ended, say. A later launch still asks once
        // while a computer lacks one, for a resubscribe made in the Play Store, and not when
        // every computer is covered.
        assertFalse(preferences.getBoolean(PilotLightStore.BOUGHT_KEY))
        billingsMade = 0
        store(covered).computersAnswered(emptyList())
        assertEquals(0, billingsMade)
        store(lacking).computersAnswered(emptyList())
        assertEquals(1, billingsMade)
        assertEquals(1, billing!!.restores)
    }

    /**
     * After a lapse, the owner resubscribes in the Play Store, which makes a new token: the next
     * launch finds it while a computer's purchase is refused, hands it on and acknowledges it,
     * so Play doesn't refund it.
     */
    @Test
    fun testAResubscribeOutsideTheAppIsAcknowledged() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        store(computers).apply {
            opened(emptyList())
            billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
            runCurrent()
        }
        // It lapsed: the relay refuses the old purchase, and Play has none.
        computers.statuses["a.ts.net"] = PilotLightStatus(refused = true, proof = "play:t1")
        computers.refusedProofs += "play:t1"
        owned = emptyList()
        store(computers).computersAnswered(emptyList())
        assertFalse(preferences.getBoolean(PilotLightStore.BOUGHT_KEY))
        assertNull(preferences.getString(PilotLightStore.TOKEN_KEY))

        owned = listOf(purchase("t2"))
        store(computers).computersAnswered(emptyList())
        assertEquals(listOf("t2" to true), billing!!.acknowledged)
        assertEquals("a.ts.net" to "play:t2", computers.puts.last())
    }

    /**
     * A phone that never bought Pilot Light, a new one say, finds a resubscribe made in the Play
     * Store once a computer's purchase is refused, and acknowledges it.
     */
    @Test
    fun testAResubscribeIsFoundOnAPhoneThatNeverBought() = runTest {
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(refused = true, proof = "play:t1"))
        computers.refusedProofs += "play:t1"
        owned = listOf(purchase("t2"))
        store(computers).computersAnswered(emptyList())
        assertEquals(listOf("t2" to true), billing!!.acknowledged)
        assertEquals("a.ts.net" to "play:t2", computers.puts.last())
    }

    /**
     * A resubscribe made in the Play Store hours after the lapse, with Ovenlight's process
     * running all along, is found at a look within four hours, handed on and acknowledged, so
     * Play doesn't refund it after 3 days.
     */
    @Test
    fun testAResubscribeLaterInTheSameProcessIsAcknowledged() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        // It lapses: the relay refuses the purchase, and Play has none.
        computers.statuses["a.ts.net"] = PilotLightStatus(refused = true, proof = "play:t1")
        computers.refusedProofs += "play:t1"
        owned = emptyList()
        clock += 61_000
        store.computersAnswered(emptyList())
        val restores = billing!!.restores
        // Hours later, a new token Play waits to hear was taken.
        owned = listOf(purchase("t2"))
        clock += 3 * 3_600_000
        store.computersAnswered(emptyList())
        assertEquals("not within four hours", restores, billing!!.restores)
        clock += 3_600_000
        store.computersAnswered(emptyList())
        assertEquals(listOf("t1" to true, "t2" to true), billing!!.acknowledged)
        assertEquals("a.ts.net" to "play:t2", computers.puts.last())
    }

    /**
     * Android only: one opening of Pilot Light asks Play once and hands a computer the proof it
     * refused once, and so does a launch's look and each four-hourly ask at one, since each hand
     * makes its connector ask the relay.
     */
    @Test
    fun testAnOpeningAsksPlayOnceAndHandsARefusedProofOnce() = runTest {
        preferences.putString(PilotLightStore.TOKEN_KEY, "t1")
        preferences.putString(PilotLightStore.ACKNOWLEDGED_KEY, "t1")
        preferences.putBoolean(PilotLightStore.BOUGHT_KEY, true)
        preferences.putBoolean(PilotLightStore.BOUGHT_HERE_KEY, true)
        owned = listOf(purchase("t1", acknowledged = true))
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(refused = true, proof = "play:t1"))
        computers.refusedProofs += "play:t1"
        val store = store(computers)
        store.opened(emptyList())
        assertEquals("Play asked once", 1, billing!!.restores)
        assertEquals("handed once", listOf("a.ts.net" to "play:t1"), computers.puts)
        clock += 4 * 3_600_000
        store.computersAnswered(emptyList())
        assertEquals(2, billing!!.restores)
        assertEquals("once at the next ask", 2, computers.puts.size)

        store(computers).computersAnswered(emptyList())
        assertEquals("a launch's look", 1, billing!!.restores)
        assertEquals(3, computers.puts.size)
    }

    /**
     * This phone's purchase, refunded or lapsed while Pilot Light is open, which Play last
     * returned: a computer refusing it asks Play at once, not at the four-hourly ask, and the
     * screen follows Play. Once per refusal: one Play doesn't share isn't asked about at every look.
     */
    @Test
    fun testARefusalOfThisPhonesPurchaseAsksTheStoreOnce() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        owned = listOf(purchase("t1"))
        store.opened(emptyList())
        runCurrent()
        assertEquals(Coverage.Own, store.coverage())
        suspend fun look() {
            clock += 61_000
            store.computersAnswered(emptyList())
            runCurrent()
        }
        fun refuse(refused: Boolean) {
            computers.statuses["a.ts.net"] = PilotLightStatus(active = !refused, refused = refused, proof = "play:t1")
            if (refused) computers.refusedProofs += "play:t1" else computers.refusedProofs -= "play:t1"
        }
        val restores = billing!!.restores
        // The relay refuses it while Play still returns it.
        refuse(true)
        look()
        assertEquals("asked at the refusal", restores + 1, billing!!.restores)
        look()
        assertEquals("not again for the same refusal", restores + 1, billing!!.restores)
        assertEquals(Coverage.Own, store.coverage())
        // The relay takes it again, then it's refunded: Play has none, and the screen follows.
        refuse(false)
        look()
        assertEquals(restores + 1, billing!!.restores)
        // Play out of reach at that refusal: asked again at the next look, until it answers.
        refuse(true)
        owned = null
        look()
        assertEquals(restores + 2, billing!!.restores)
        assertEquals(Coverage.Own, store.coverage())
        owned = emptyList()
        look()
        assertEquals("asked again once Play was out of reach", restores + 3, billing!!.restores)
        assertEquals(Coverage.None, store.coverage())
    }

    /**
     * Android only: a restore Play didn't answer, its billing out of reach say, isn't an answer
     * without the purchase, so Play's next answer having it doesn't hand a refused proof again
     * within the hour.
     */
    @Test
    fun testARestoreThatGotNoAnswerHandsARefusedProofOnce() = runTest {
        preferences.putString(PilotLightStore.TOKEN_KEY, "t1")
        preferences.putString(PilotLightStore.ACKNOWLEDGED_KEY, "t1")
        preferences.putBoolean(PilotLightStore.BOUGHT_KEY, true)
        preferences.putBoolean(PilotLightStore.BOUGHT_HERE_KEY, true)
        owned = null
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(refused = true, proof = "play:t1"))
        computers.refusedProofs += "play:t1"
        val store = store(computers)
        store.computersAnswered(emptyList())
        assertEquals("Play asked, no answer", 1, billing!!.restores)
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)
        owned = listOf(purchase("t1", acknowledged = true))
        clock += 61_000
        store.opened(emptyList())
        assertEquals(2, billing!!.restores)
        assertEquals("not handed again within the hour", 1, computers.puts.size)
    }

    /** Play out of reach isn't Play missing: the screen hears why there are no plans, and the next try finds them. */
    @Test
    fun testPlansPlayCouldNotGiveSayWhy() = runTest {
        val store = store(FakeComputers())
        plansProblem = BillingProblem.Offline
        store.opened(emptyList())
        assertNull(store.plans.value)
        assertEquals(BillingProblem.Offline, store.plansProblem.value)
        plansProblem = null
        store.opened(emptyList())
        assertNotNull(store.plans.value)
        assertNull(store.plansProblem.value)
    }

    /** Callers asking Play at once share one connection attempt, and the next caller after it ends starts another. */
    @Test
    fun testCallersShareOneConnectionToPlay() = runTest {
        val attempts = mutableListOf<(Int) -> Unit>()
        val connection = SharedConnection { attempts += it }
        val first = async { connection.await() }
        val second = async { connection.await() }
        runCurrent()
        assertEquals(1, attempts.size)
        attempts[0](0)
        // Play reports a later disconnect on the same attempt.
        attempts[0](-1)
        assertEquals(listOf(0, 0), listOf(first.await(), second.await()))
        val third = async { connection.await() }
        runCurrent()
        assertEquals(2, attempts.size)
        attempts[1](2)
        assertEquals(2, third.await())
    }

    /**
     * Android only: an answer from Play that never comes ends as a failure after
     * [PlayBilling.ANSWER_WAIT], a connection attempt's too, so nothing that waits on Play (a
     * restore's lock, say) holds on for ever, and the next caller starts a new attempt.
     */
    @Test
    fun testAnAnswerPlayNeverGivesEndsAsAFailure() = runTest {
        val attempts = mutableListOf<(Int) -> Unit>()
        val connection = SharedConnection { attempts += it }
        val first = async { connection.await() }
        advanceTimeBy(PlayBilling.ANSWER_WAIT.inWholeMilliseconds - 1)
        assertFalse("not before the bound", first.isCompleted)
        advanceTimeBy(2)
        assertEquals(com.android.billingclient.api.BillingClient.BillingResponseCode.ERROR, first.await())
        assertEquals(BillingProblem.Failed, PlayBilling.problem(first.await()))
        val second = async { connection.await() }
        runCurrent()
        assertEquals("a new attempt", 2, attempts.size)
        attempts[1](0)
        assertEquals(0, second.await())
        assertNull("a query's answer too", PlayBilling.answered { CompletableDeferred<PlayPurchases>().await() })
    }

    private val monthlyTrial = PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial")
    private val yearlyTrial = PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial")

    /** The free month's purchase, made with this phone's sheet for [plan] and bought at [wall], as Play's listener brings it. */
    private fun TestScope.boughtWithFreeMonth(store: PilotLightStore, plan: PilotLightPlan = monthlyTrial, token: String = "free"): PlayPurchase {
        billing!!.plans = listOf(monthlyTrial, yearlyTrial)
        store.buy(plan, activity = null)
        val made = purchase(token).copy(order = "GPA.$token", time = wall.toEpochMilli())
        owned = listOf(made)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(made)))
        runCurrent()
        return made
    }

    /**
     * Android only: the free month's reminders come at 10:00 on the days 17 and 3 days before it ends, each with the day it ends,
     * the price it renews at with its term, and the day to cancel by, read when it comes. The
     * phone keeps only when the purchase was made and its plan.
     */
    @Test
    fun testTheTrialRemindersComeSeventeenAndThreeDaysBefore() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        boughtWithFreeMonth(store)
        assertEquals("${wall.toEpochMilli()} monthly", preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertEquals(listOf(17L, 3L), PilotLightReminder.DAYS_BEFORE)
        assertEquals(mapOf(0 to Instant.parse("2027-01-29T10:00:00Z"), 1 to Instant.parse("2027-02-12T10:00:00Z")), reminders)
        val words = "Pilot Light: free till Feb 15" to
            "Then it renews automatically at $4.99 a month until you cancel. To avoid being charged, cancel in Google Play by Feb 14: tap here, then Manage subscription. Questions: ovenlight.app/support"
        for (slot in listOf(0, 1)) {
            wall = reminders.getValue(slot)
            assertTrue(store.remind())
        }
        assertEquals(listOf(words, words), reminded)
        assertFalse("an email address in the reminder", reminded.any { '@' in it.second })
        // The yearly plan's says its own price.
        val yearly = store(FakeComputers("a.ts.net" to off), preferences = MemoryStore())
        yearly.opened(emptyList())
        wall = Instant.parse("2027-01-15T08:00:00Z")
        boughtWithFreeMonth(yearly, yearlyTrial, token = "year")
        wall = reminders.getValue(0)
        assertTrue(yearly.remind())
        assertTrue(reminded.last().second.startsWith("Then it renews automatically at $39.99 a year until you cancel."))
    }

    /**
     * 14 hours east of UTC, the free month's days and its reminders are Kiritimati's:
     * bought at 09:00 on Jan 21 there, still Jan 20 in UTC, it ends on Feb 21 there.
     */
    @Test
    fun testTheTrialRemindersEastOfUTC() = runTest {
        wall = Instant.parse("2027-01-20T19:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off), zone = java.time.ZoneId.of("Pacific/Kiritimati"))
        store.opened(emptyList())
        boughtWithFreeMonth(store)
        assertEquals(mapOf(0 to Instant.parse("2027-02-03T20:00:00Z"), 1 to Instant.parse("2027-02-17T20:00:00Z")), reminders)
        wall = reminders.getValue(0)
        assertTrue(store.remind())
        assertEquals(
            "Pilot Light: free till Feb 21" to
                "Then it renews automatically at $4.99 a month until you cancel. To avoid being charged, cancel in Google Play by Feb 20: tap here, then Manage subscription. Questions: ovenlight.app/support",
            reminded.single(),
        )
    }

    /**
     * Android only: bought Jan 30, 2027 at 20:00 in Honolulu, the reminders and their words go by
     * UTC's month, which ends Feb 27 there, but the free month is over only once Honolulu's own
     * month is, at 20:00 on Feb 28: until then its record, the way How it works says to avoid a
     * charge, and a reminder shown all stay.
     */
    @Test
    fun testTheFreeMonthIsOverOnlyOnceThePhonesMonthIs() = runTest {
        val honolulu = java.time.ZoneId.of("Pacific/Honolulu")
        wall = Instant.parse("2027-01-31T06:00:00Z")
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers, zone = honolulu)
        store.opened(emptyList())
        boughtWithFreeMonth(store)
        assertEquals(mapOf(0 to Instant.parse("2027-02-10T20:00:00Z"), 1 to Instant.parse("2027-02-24T20:00:00Z")), reminders)
        wall = reminders.getValue(1)
        assertTrue(store.remind())
        assertEquals("Pilot Light: free till Feb 27", reminded.single().first)
        assertTrue(reminded.single().second.contains(" by Feb 26: "))
        val takenBack = shownTakenBack
        val forgotten = remindersTakenBack
        // Noon on Feb 28 there: past UTC's month, inside Honolulu's.
        wall = Instant.parse("2027-02-28T22:00:00Z")
        val later = store(computers, zone = honolulu)
        later.restore(asking = false)
        assertNotNull("kept", preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertTrue("still renews", later.freeMonthRenews)
        assertEquals("none taken back", takenBack, shownTakenBack)
        assertEquals(forgotten, remindersTakenBack)
        wall = Instant.parse("2027-03-01T06:00:00Z")
        later.restore(asking = false)
        assertNull("over", preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertFalse(later.freeMonthRenews)
        assertEquals(takenBack + 1, shownTakenBack)
    }

    /**
     * Android only: whatever hour the free month starts, on every day of a year and a leap year,
     * both reminders come at 10:00 local, and the first lands at least 16 days and under 21 before the free month ends,
     * and 15 to 21 days before the month counted in the phone's zone ends.
     */
    @Test
    fun testTheFirstReminderLandsSixteenToTwentyOneDaysBeforeTheEnd() {
        val zone = java.time.ZoneId.of("America/New_York")
        var day = java.time.LocalDate.of(2027, 1, 1)
        while (day.year < 2029) {
            for (hour in 0..23) {
                val start = day.atTime(hour, 30).atZone(zone)
                val record = PilotLightReminder.Record(start.toInstant().toEpochMilli(), "monthly")
                val due = record.due(zone)
                val ahead = Duration.between(due.first(), record.ends(zone).toInstant())
                assertTrue("bought $start: $ahead ahead", ahead >= Duration.ofDays(16) && ahead < Duration.ofDays(21))
                val aheadOfOver = Duration.between(due.first(), record.over(zone))
                assertTrue("bought $start: $aheadOfOver ahead of the phone's month", aheadOfOver >= Duration.ofDays(15) && aheadOfOver < Duration.ofDays(21))
                for (at in due) assertEquals("bought $start", PilotLightReminder.AT, at.atZone(zone).toLocalTime())
            }
            day = day.plusDays(1)
        }
    }

    /** Android only: armed again at a later answer from Play, with ten days left only the 3-day reminder is ahead, and with two neither is. */
    @Test
    fun testOnlyTheRemindersStillAheadAreArmed() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        boughtWithFreeMonth(store)
        val ends = Instant.parse("2027-02-15T08:00:00Z")
        reminders.clear()
        wall = ends - Duration.ofDays(10)
        store.restore(asking = false)
        assertEquals(mapOf(1 to Instant.parse("2027-02-12T10:00:00Z")), reminders)
        reminders.clear()
        wall = ends - Duration.ofDays(2)
        store.restore(asking = false)
        assertEquals(emptyMap<Int, Instant>(), reminders)
        assertNotNull("the free month isn't over", preferences.getString(PilotLightStore.FREE_MONTH_KEY))
    }

    /**
     * Android only: a free month over by its own dates goes, with its jobs, when Ovenlight next
     * starts, though Play is never asked.
     */
    @Test
    fun testAFreeMonthOverGoesAtStart() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        boughtWithFreeMonth(store)
        val takenBack = remindersTakenBack
        val made = billingsMade
        wall = Instant.parse("2027-02-15T07:59:59Z")
        store(computers)
        assertNotNull("not over yet", preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertEquals(2, reminders.size)
        wall = Instant.parse("2027-02-15T08:00:00Z")
        store(computers)
        assertNull(preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertEquals(emptyMap<Int, Instant>(), reminders)
        assertEquals(takenBack + 1, remindersTakenBack)
        assertEquals("Play isn't asked", made, billingsMade)
    }

    /**
     * Android only: a reminder that comes shows nothing once Play says the purchase is canceled
     * (in Google Play, with Ovenlight never opened) or is another purchase, and takes back only
     * one already shown, keeping both jobs and their record. Where Play can't say, it shows
     * nothing and goes again, until the day to cancel by is over; without the notifications
     * permission it shows nothing.
     */
    @Test
    fun testAReminderShowsNothingOnceCanceledOrUnknown() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val made = boughtWithFreeMonth(store)
        wall = reminders.getValue(0)
        owned = null
        assertFalse("Play can't say: it goes again", store.remind())
        allowed = false
        owned = listOf(made)
        assertTrue(store.remind())
        allowed = true
        owned = null
        wall = Instant.parse("2027-02-15T00:00:00Z")
        assertTrue("the day to cancel by is over", store.remind())
        assertEquals(emptyList<Pair<String, String>>(), reminded)
        for (canceled in listOf(true, false)) {
            wall = Instant.parse("2027-01-20T08:00:00Z")
            val again = boughtWithFreeMonth(store)
            val armed = reminders.toMap()
            wall = armed.getValue(0)
            val takenBack = remindersTakenBack
            val shown = shownTakenBack
            owned = listOf(if (canceled) again.copy(autoRenewing = false) else purchase("other").copy(time = again.time!! + 1))
            assertTrue(store.remind())
            assertNotNull(preferences.getString(PilotLightStore.FREE_MONTH_KEY))
            assertEquals(takenBack, remindersTakenBack)
            assertEquals(armed, reminders)
            assertEquals("one shown goes", shown + 1, shownTakenBack)
        }
        assertEquals(emptyList<Pair<String, String>>(), reminded)
    }

    /**
     * Android only: whichever way the free month ends here, no reminder shows: a cancel, a refund,
     * a different purchase, and the free month over. Play's answer takes back only one already
     * shown, and the jobs stay till they come, each asking Play then and showing nothing. Only
     * the free month over takes the jobs and their record. A purchase this phone didn't make
     * with the free month gets no reminder.
     */
    @Test
    fun testEachWayAFreeMonthEndsShowsNoReminder() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val ways = listOf("a cancel", "a refund", "a different purchase", "the free month over")
        for ((index, way) in ways.withIndex()) {
            wall = Instant.parse("2027-01-15T08:00:00Z")
            val made = boughtWithFreeMonth(store, token = "free$index")
            val armed = reminders.toMap()
            assertEquals(way, 2, armed.size)
            val takenBack = remindersTakenBack
            val shown = shownTakenBack
            when (way) {
                "a cancel" -> owned = listOf(made.copy(autoRenewing = false))
                "a refund" -> assertNotNull(store.refund())
                "a different purchase" -> owned = listOf(purchase("other").copy(time = made.time!! - 1))
                "the free month over" -> wall = Instant.parse("2027-02-15T08:00:00Z")
            }
            if (way != "a refund") store.restore(asking = false)
            runCurrent()
            assertEquals(way, shown + 1, shownTakenBack)
            assertEquals(way, way == "the free month over", preferences.getString(PilotLightStore.FREE_MONTH_KEY) == null)
            if (way == "the free month over") {
                assertEquals(way, emptyMap<Int, Instant>(), reminders)
                assertEquals(way, takenBack + 1, remindersTakenBack)
            } else {
                assertEquals(way, armed, reminders)
                assertEquals(way, takenBack, remindersTakenBack)
            }
            for (at in armed.values) {
                wall = at
                assertTrue(way, store.remind())
            }
            assertEquals(way, emptyList<Pair<String, String>>(), reminded)
        }
        // Found by a restore, or bought without the free month: no record, so nothing is armed.
        wall = Instant.parse("2027-01-15T08:00:00Z")
        owned = listOf(purchase("found").copy(time = wall.toEpochMilli()))
        store.restore(asking = false)
        store.buy(monthlyTrial.copy(trial = null, offerToken = "month"), activity = null)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("paid").copy(time = wall.toEpochMilli()))))
        runCurrent()
        assertNull(preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        assertEquals(emptyMap<Int, Instant>(), reminders)
    }

    /**
     * Android only: renewal turned off in Google Play leaves both reminders armed, and the first
     * shows nothing when it comes. A resubscribe in Google Play after it, with no answer from
     * Play to Ovenlight, still gets the second at its time.
     */
    @Test
    fun testACancelThenAResubscribeInGooglePlayStillGetsTheReminder() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val made = boughtWithFreeMonth(store)
        val armed = reminders.toMap()
        owned = listOf(made.copy(autoRenewing = false))
        store.restore(asking = false)
        assertEquals(armed, reminders)
        wall = armed.getValue(0)
        assertTrue(store.remind())
        assertEquals(emptyList<Pair<String, String>>(), reminded)
        assertEquals(armed, reminders)
        // Resubscribed in Google Play: the next Ovenlight hears of it is the second reminder's own question.
        owned = listOf(made)
        wall = armed.getValue(1)
        assertTrue(store.remind())
        assertEquals(listOf("Pilot Light: free till Feb 15"), reminded.map { it.first })
    }

    /**
     * How it works tells a subscriber how to avoid a charge, and that Ovenlight reminds them, only
     * while the free month this phone bought still renews: not once it's canceled in Google Play,
     * nor while the purchase Play shows is another. A resubscribe brings it back.
     */
    @Test
    fun testHowItWorksSaysHowToAvoidAChargeOnlyWhileTheFreeMonthRenews() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val made = boughtWithFreeMonth(store)
        assertTrue("set to renew", store.freeMonthRenews)
        owned = listOf(made.copy(autoRenewing = false))
        store.restore(asking = false)
        assertFalse("canceled in Google Play", store.freeMonthRenews)
        owned = listOf(purchase("other").copy(time = made.time!! - 1))
        store.restore(asking = false)
        assertFalse("another purchase", store.freeMonthRenews)
        owned = listOf(made)
        store.restore(asking = false)
        assertTrue("resubscribed", store.freeMonthRenews)
    }

    /**
     * Android only: a sign-out leaves the free month's reminders and their record, since Play's
     * subscription and its charge go on, so one still comes signed out, and a sign-in after
     * changes nothing.
     */
    @Test
    fun testASignOutKeepsTheFreeMonthsReminders() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        signedIn = true
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        boughtWithFreeMonth(store)
        val armed = reminders.toMap()
        val record = preferences.getString(PilotLightStore.FREE_MONTH_KEY)
        val takenBack = remindersTakenBack
        signedIn = false
        store.ownerForgotten()
        assertEquals(armed, reminders)
        assertEquals(takenBack, remindersTakenBack)
        assertEquals(record, preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        wall = armed.getValue(0)
        assertTrue(store.remind())
        assertEquals(1, reminded.size)
        signedIn = true
        store.cameToFront()
        assertEquals(armed, reminders)
        assertEquals(record, preferences.getString(PilotLightStore.FREE_MONTH_KEY))
    }

    /**
     * An answer from Play with no purchase in it, the listener's empty update or a query while
     * the Play Store is on another Google account, leaves both reminders and their record. A
     * reminder that comes asks Play, and shows only once Play has the purchase again.
     */
    @Test
    fun testARefreshThatReadsNoSubscriptionLeavesTheTrialReminder() = runTest {
        wall = Instant.parse("2027-01-15T08:00:00Z")
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        val made = boughtWithFreeMonth(store)
        val armed = reminders.toMap()
        val record = preferences.getString(PilotLightStore.FREE_MONTH_KEY)
        val takenBack = remindersTakenBack
        billing!!.updated(PurchaseUpdate.Purchases(emptyList()))
        runCurrent()
        owned = emptyList()
        store.restore(asking = false)
        assertEquals(armed, reminders)
        assertEquals(takenBack, remindersTakenBack)
        assertEquals(record, preferences.getString(PilotLightStore.FREE_MONTH_KEY))
        wall = armed.getValue(0)
        assertTrue(store.remind())
        assertEquals(emptyList<Pair<String, String>>(), reminded)
        owned = listOf(made)
        wall = armed.getValue(1)
        assertTrue(store.remind())
        assertEquals(1, reminded.size)
    }

    /**
     * Opening Pilot Light shows the plans at once, looking for the computer while this opening's
     * reads are out, and a covering answer replaces them. A look the launcher started before the
     * opening is joined, not this opening's.
     */
    @Test
    fun testThePlansShowWhileTheComputersAreRead() = runTest {
        val computers = FakeComputers("a.ts.net" to off, "b.ts.net" to PilotLightStatus(active = true, proof = "apple:jws"))
        val gate = CompletableDeferred<Unit>().also { computers.gate = it }
        val store = store(computers)
        launch { store.opened(emptyList()) }
        runCurrent()
        assertNotNull("the plans are in", store.plans.value)
        assertTrue(store.looking.value)
        assertEquals(Coverage.None, store.coverage())
        gate.complete(Unit)
        runCurrent()
        assertFalse(store.looking.value)
        assertEquals(Coverage.Elsewhere, store.coverage())

        clock += 60_000
        computers.gate = CompletableDeferred()
        launch { store.computersAnswered(emptyList()) }
        runCurrent()
        clock += 1
        launch { store.opened(emptyList()) }
        runCurrent()
        assertFalse("the launcher's look", store.looking.value)
        computers.gate!!.complete(Unit)
    }

    /** The plans say it's looking while the look's read is out, not through the hand-off after it. */
    @Test
    fun testLookingEndsWithTheReadNotTheHandOff() = runTest {
        val computers = FakeComputers("mac.ts.net" to PilotLightStatus(active = true, proof = "play:tokenA"), "pi.ts.net" to off)
        val handOff = CompletableDeferred<Unit>().also { computers.putGate = it }
        val store = store(computers)
        val opening = launch { store.opened(emptyList()) }
        runCurrent()
        assertEquals("the Pi's hand-off is out", listOf("pi.ts.net" to "play:tokenA"), computers.puts)
        assertFalse(store.looking.value)
        handOff.complete(Unit)
        opening.join()
    }

    /**
     * With the owner's node on its way up, nothing is read and the plans show. Once it's up, a
     * look reads the computers and a covering answer replaces them, and a later launch remembers it.
     */
    @Test
    fun testACoveringReadReplacesThePlans() = runTest {
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws")).apply { connected = false }
        val store = store(computers)
        store.opened(emptyList())
        assertNotNull("the plans are in", store.plans.value)
        assertFalse("nothing to read yet", store.looking.value)
        assertEquals(Coverage.None, store.coverage())
        assertNull("a look that read nothing doesn't count", store.lastLook)
        computers.connected = true
        store.computersAnswered(emptyList())
        assertEquals(Coverage.Elsewhere, store.coverage())
        assertEquals(clock, store.lastLook)

        val later = store(FakeComputers().apply { connected = false })
        assertEquals("remembered", Coverage.Elsewhere, later.coverage())
    }

    /** This phone's own purchase covers the owner, so the screen decides without waiting on a computer that's slow to answer. */
    @Test
    fun testOwnPurchaseShowsWithoutWaiting() = runTest {
        owned = listOf(purchase("t1", acknowledged = true))
        val computers = FakeComputers("a.ts.net" to off)
        val gate = CompletableDeferred<Unit>().also { computers.gate = it }
        val store = store(computers)
        launch { store.opened(emptyList()) }
        runCurrent()
        assertEquals(Coverage.Own, store.coverage())
        gate.complete(Unit)
        runCurrent()
        assertEquals("handed on once the computer answers", listOf("a.ts.net" to "play:t1"), computers.puts)
    }

    /**
     * The offer follows its rule whatever happens in between, over the real node, discovery and
     * sharing: this phone's pending or own purchase, else the covered status once any covering
     * answer is in, fresh or remembered, else the plans, with "Looking for your computer…" while
     * a read this opening started is out. Each seed scripts every shape's opening, then 200 steps
     * at random: computers sleep, wake, change their answers and miss probes, the node signs in,
     * out and fails, the phone goes offline, and Play's answer changes. Each computer has one
     * read out at a time, nothing shows after Sign Out, `lastLook` moves only with a read, and a
     * covering computer is read within half a minute of the open screen having cause to look.
     */
    @Test
    fun testTheOfferKeepsItsRuleThroughAnyOrderOfEvents() {
        val report = mutableListOf<String>()
        for (shape in OfferShape.entries) {
            val found = linkedMapOf<String, Pair<String, Int>>()
            for (seed in listOf(3, 11, 64, 1999)) {
                runTest {
                    OfferRun(seed, shape, File(temp.root, "$shape-$seed")).run(this).forEach { (kind, seen) ->
                        val (first, count) = found[kind] ?: (seen.first to 0)
                        found[kind] = first to count + seen.second
                    }
                }
            }
            found.forEach { (kind, seen) -> report += "$shape: $kind, ${seen.second} times, first at ${seen.first}" }
        }
        assertTrue(report.joinToString("\n", "\n"), report.isEmpty())
    }

    /**
     * As the iPhone asks before its test: after a purchase, Android 13 and later ask for
     * notifications first, and the test goes only if they're allowed, once there's an address.
     * A refusal isn't asked again for that purchase.
     */
    @Test
    fun testTheTestAsksForNotificationsAndWaitsForAnAddress() = runTest {
        allowed = false
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("play:t1", store.notificationQuestion.value)
        assertEquals(emptyList<String>(), tests)
        store.notificationsAnswered(false)
        runCurrent()
        assertNull(store.notificationQuestion.value)
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertNull("not asked again", store.notificationQuestion.value)
        assertEquals(emptyList<String>(), tests)
        // Allowed, but no address yet: the test goes once Firebase gives one.
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t2"))))
        runCurrent()
        testsGo = false
        store.notificationsAnswered(true)
        runCurrent()
        assertEquals(listOf("play:t2"), tests)
        testsGo = true
        store.addressArrived()
        assertEquals(listOf("play:t2", "play:t2"), tests)
        store.addressArrived()
        assertEquals("sent", 2, tests.size)
        // Notifications already allowed: no question.
        allowed = true
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t3"))))
        runCurrent()
        assertNull(store.notificationQuestion.value)
        assertEquals("play:t3", tests.last())
        // A later launch, notifications turned off since: the test went, so a restore that finds
        // the purchase asks nothing, and the restore doesn't wait for a test that goes.
        allowed = false
        preferences.putString(PilotLightTest.SENT_KEY, "play:t3")
        owned = listOf(purchase("t3", acknowledged = true))
        val relaunched = store(FakeComputers("a.ts.net" to off))
        relaunched.restore(asking = true)
        runCurrent()
        assertNull("the test went", relaunched.notificationQuestion.value)
        allowed = true
        testHeld = CompletableDeferred()
        owned = listOf(purchase("t4", acknowledged = true))
        val restoring = async { relaunched.restore(asking = true) }
        runCurrent()
        assertTrue("the restore didn't wait for the test", restoring.isCompleted)
        assertEquals("play:t4", tests.last())
        testHeld?.complete(Unit)
    }

    /** A process that ended while Android's notification question showed leaves the test owed: it goes at a later return, once notifications are allowed. */
    @Test
    fun testTheTestOutlivesTheProcessDuringTheNotificationQuestion() = runTest {
        allowed = false
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("play:t1", store.notificationQuestion.value)
        owned = listOf(purchase("t1", acknowledged = true))
        val relaunched = store(FakeComputers("a.ts.net" to off))
        allowed = true
        relaunched.cameToFront()
        runCurrent()
        assertEquals(listOf("play:t1"), tests)
    }

    /**
     * A subscription that ended and came back outside Ovenlight, with a resubscribe in the Play
     * Store, is found and acknowledged at a return to the app while no computer answers, as Play
     * refunds one not acknowledged in 3 days. A phone signed in to the owner's computers asks Play
     * at each return, with no purchase too; one that isn't, holding none, asks nothing.
     */
    @Test
    fun testAResubscribeInThePlayStoreIsAcknowledgedAtAReturn() = runTest {
        signedIn = true
        val store = store(FakeComputers())
        owned = listOf(purchase("t1"))
        store.restore(asking = false)
        owned = emptyList()
        store.restore(asking = false)
        store.restore(asking = false)
        assertNull("ended", store.ownProof)
        owned = listOf(purchase("t2"))
        store.cameToFront()
        assertEquals("play:t2", store.ownProof)
        assertEquals(listOf("t1", "t2"), billing!!.acknowledged.map { it.first })

        owned = emptyList()
        store.restore(asking = false)
        store.restore(asking = false)
        assertNull(store.ownProof)
        val asked = billing!!.restores
        store.cameToFront()
        store.cameToFront()
        assertEquals("each return asks", asked + 2, billing!!.restores)
        signedIn = false
        val made = billingsMade
        store(FakeComputers()).cameToFront()
        assertEquals("not signed in, holding none", made, billingsMade)
    }

    /**
     * A restore the person started says when Google Play has no subscription for the account,
     * can't be reached, or can't take payments, even while a computer's Pilot Light covers:
     * nothing else on the screen changes then.
     */
    @Test
    fun testARestoreThatFindsNothingSaysSo() = runTest {
        val store = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws", expires = wall.plusSeconds(30 * 86_400))))
        store.computersAnswered(emptyList())
        assertEquals(Coverage.Elsewhere, store.coverage())
        owned = null
        assertEquals(BillingProblem.Offline.message, store.restoreStarted())
        // A connection won't help where Play can't take payments.
        billing!!.purchasesProblem = BillingProblem.Unavailable
        assertEquals(PilotLightCopy.RESTORE_UNAVAILABLE, store.restoreStarted())
        // Any other failure says so, and doesn't blame the connection.
        billing!!.purchasesProblem = BillingProblem.Failed
        assertEquals("Google Play couldn’t check your purchases. Try again in a moment.", store.restoreStarted())
        billing!!.purchasesProblem = BillingProblem.Offline
        assertEquals("Couldn’t reach Google Play. Check your connection and try again.", store.restoreStarted())
        owned = emptyList()
        assertEquals(PilotLightCopy.RESTORE_NONE, store.restoreStarted())
        owned = listOf(purchase("t1"))
        assertNull("the screen says it's on", store.restoreStarted())
    }

    /**
     * Request a refund carries this account's purchase and its order, which no computer is
     * handed. The free month, a payment in its grace period, a refund that needs us and a failure
     * each have their line and change nothing else. A refund, or a purchase the relay finds
     * ended, covers nothing at once, though Play goes on returning it and a computer still holds
     * it: the plans show, the row goes, Play isn't asked and no computer is handed it, for the
     * rest of the launch, as is one refunded before a resubscribe's.
     */
    @Test
    fun testARefundRequestCarriesTheOrderAndEndsThePurchaseHere() = runTest {
        // a takes the purchase; b is out of reach until after the refund, so it lacks one then.
        val computers = FakeComputers("a.ts.net" to off, "b.ts.net" to off).apply { unreachable += "b.ts.net" }
        val store = store(computers)
        owned = listOf(purchase("t1").copy(order = "GPA.1"))
        store.opened(emptyList())
        runCurrent()
        assertEquals(Coverage.Own, store.coverage())
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)

        val noes = listOf(
            "trial" to PilotLightCopy.REFUND_TRIAL, "grace" to PilotLightCopy.REFUND_GRACE,
            "support" to PilotLightCopy.REFUND_SUPPORT, null to PilotLightCopy.REFUND_FAILED,
        )
        for ((answer, line) in noes) {
            refundAnswer = answer
            val restores = billing!!.restores
            assertEquals(line, store.refund())
            assertEquals("held for the screen", line, store.refundSaid.value)
            assertFalse("no request out", store.refunding.value)
            store.refundShown()
            assertNull(store.refundSaid.value)
            assertEquals("Play isn't asked again", restores, billing!!.restores)
            assertEquals(Coverage.Own, store.coverage())
            assertNotNull("the row stays", store.purchase.value)
            assertEquals("nothing is marked", emptySet<String>(), store.ended)
        }

        refundAnswer = "refunded"
        val restores = billing!!.restores
        assertEquals("Play still returns it", PilotLightCopy.REFUND_DONE, store.refund())
        assertEquals("Play isn't asked again", restores, billing!!.restores)
        assertEquals("nor does the computer still holding it cover", Coverage.None, store.coverage())
        assertNull("no row", store.purchase.value)
        assertEquals(setOf("play:t1"), store.ended)
        computers.unreachable.clear()
        clock += 2 * 3_600_000L
        store.look(emptyList())
        runCurrent()
        assertEquals("no computer is handed it", listOf("a.ts.net" to "play:t1"), computers.puts)
        store.restoreStarted()
        runCurrent()
        assertEquals("a later answer still carrying it", Coverage.None, store.coverage())
        assertNull(store.purchase.value)
        assertEquals(listOf("a.ts.net" to "play:t1"), computers.puts)

        // The relay told a of the refund. A resubscribe, with a new token, counts and is handed on.
        computers.refusedProofs += "play:t1"
        computers.statuses["a.ts.net"] = PilotLightStatus(refused = true, proof = "play:t1")
        store.look(emptyList())
        owned = listOf(purchase("t2").copy(order = "GPA.2"))
        store.restoreStarted()
        runCurrent()
        assertEquals(Coverage.Own, store.coverage())
        assertEquals(setOf("a.ts.net" to "play:t2", "b.ts.net" to "play:t2"), computers.puts.drop(1).toSet())

        refundAnswer = "ended"
        assertEquals(PilotLightCopy.REFUND_ENDED, store.refund())
        assertNull(store.purchase.value)
        assertEquals("the computers holding it don't cover", Coverage.None, store.coverage())
        assertNull("nothing left to refund", store.refund())

        // An answer without it doesn't end the mark: an ended purchase never counts again this launch.
        owned = emptyList()
        store.restoreStarted()
        owned = listOf(purchase("t2").copy(order = "GPA.2"))
        store.restoreStarted()
        assertEquals(Coverage.None, store.coverage())
        assertEquals(setOf("play:t1", "play:t2"), store.ended)

        // Play still returning the first refund's purchase beside the second's: neither counts.
        owned = listOf(purchase("t1").copy(order = "GPA.1"), purchase("t2").copy(order = "GPA.2"))
        store.restoreStarted()
        runCurrent()
        assertNull(store.purchase.value)
        assertEquals(Coverage.None, store.coverage())
        assertNull(store.ownProof)

        assertEquals(List(5) { "play:t1" to "GPA.1" } + ("play:t2" to "GPA.2"), refundRequests)
        assertTrue("no computer is handed the order", computers.puts.none { "GPA." in it.second })
    }

    /**
     * A refund of this phone's purchase while another store's purchase on a computer covers the
     * owner: before it, the store says another purchase covers, which the question reads, and its
     * answer says Pilot Light stays on. With no other purchase, Pilot Light is off.
     */
    @Test
    fun testARefundBesideAnotherSubscriptionSaysPilotLightStaysOn() = runTest {
        for (beside in listOf(true, false)) {
            val other = if (beside) PilotLightStatus(active = true, proof = "apple:jws", expires = wall.plus(Duration.ofDays(30))) else off
            // A launch of its own, with nothing remembered from the other.
            val store = store(FakeComputers("a.ts.net" to off, "b.ts.net" to other), preferences = MemoryStore())
            owned = listOf(purchase("t1").copy(order = "GPA.1"))
            store.opened(emptyList())
            runCurrent()
            assertEquals(Coverage.Own, store.coverage())
            assertEquals("another purchase covers, at the question", beside, store.coveredBesideThisPhone)
            refundAnswer = "refunded"
            assertEquals(if (beside) PilotLightCopy.REFUND_DONE_BESIDE else PilotLightCopy.REFUND_DONE, store.refund())
            assertEquals(if (beside) Coverage.Elsewhere else Coverage.None, store.coverage())
        }
    }

    /** A refusal at purchase isn't asked again by a later launch that restores the same purchase. */
    @Test
    fun testARefusedNotificationQuestionIsntAskedInALaterLaunch() = runTest {
        allowed = false
        val first = store(FakeComputers("a.ts.net" to off))
        first.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("play:t1", first.notificationQuestion.value)
        first.notificationsAnswered(false)
        owned = listOf(purchase("t1", acknowledged = true))
        val relaunched = store(FakeComputers("a.ts.net" to off))
        relaunched.opened(emptyList())
        runCurrent()
        assertNull("asked once per purchase, ever", relaunched.notificationQuestion.value)
        assertEquals(emptyList<String>(), tests)
    }

    /** Android's question comes only from a purchase or a restore the person started: a return to the app that finds the purchase leaves the test owed. */
    @Test
    fun testOnlyAPurchaseOrARestoreTheyStartedRaisesTheNotificationQuestion() = runTest {
        allowed = false
        // The payment cleared while Ovenlight was closed.
        store(FakeComputers("a.ts.net" to off)).apply {
            opened(emptyList())
            billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1", PlayPurchase.State.Pending))))
            runCurrent()
        }
        owned = listOf(purchase("t1"))
        val store = store(FakeComputers("a.ts.net" to off))
        store.cameToFront()
        runCurrent()
        assertNull("the app found it on its own", store.notificationQuestion.value)
        assertEquals(emptyList<String>(), tests)
        allowed = true
        store.cameToFront()
        runCurrent()
        assertEquals("the owed test goes once allowed", listOf("play:t1"), tests)
        allowed = false
        val restoring = store(FakeComputers("a.ts.net" to off))
        preferences.remove(PilotLightTest.SENT_KEY)
        restoring.restore(asking = true)
        runCurrent()
        assertEquals("a restore they started asks", "play:t1", restoring.notificationQuestion.value)
    }

    /** While the screen is open it looks again as the owner's computers change, with no minute to wait since its last read, and stops as it closes. */
    @Test
    fun testTheScreenLooksAgainWhileOpenAsTheComputersChange() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.opened(emptyList())
        val changes = MutableStateFlow<Set<String>?>(setOf("a.ts.net"))
        val open = launch { store.lookAgainWhileOpen(changes) { emptyList() } }
        runCurrent()
        computers.statuses["b.ts.net"] = off
        changes.value = setOf("a.ts.net", "b.ts.net")
        runCurrent()
        assertEquals(setOf("a.ts.net", "b.ts.net"), store.computerStates.value.keys)
        open.cancel()
        computers.statuses["c.ts.net"] = off
        changes.value = setOf("a.ts.net", "b.ts.net", "c.ts.net")
        runCurrent()
        assertEquals("closed: no look of its own", setOf("a.ts.net", "b.ts.net"), store.computerStates.value.keys)
    }

    /**
     * While the screen is open, a computer whose sleep alert is on but not watched yet is looked
     * at again 15 s on, since it checks in within seconds of taking a purchase, and then each
     * minute. One asleep gets no look that soon, and the looks end with the screen.
     */
    @Test
    fun testAnUnwatchedComputerIsLookedAtAgainWhileTheScreenIsOpen() = runTest {
        val unwatched = PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true))
        val computers = FakeComputers("a.ts.net" to unwatched)
        val store = store(computers)
        store.look(emptyList())
        val changes = MutableStateFlow<Any?>(null)
        var open = launch { store.lookAgainWhileOpen(changes) { emptyList() } }
        val read = computers.reads
        advanceTimeBy(14_000)
        assertEquals("not before 15 s", read, computers.reads)
        advanceTimeBy(1_001)
        assertEquals("looked at 15 s on", read + 1, computers.reads)
        advanceTimeBy(60_000)
        assertEquals("and again a minute later", read + 2, computers.reads)
        computers.statuses["a.ts.net"] = unwatched.copy(checkedIn = wall)
        advanceTimeBy(60_000)
        assertEquals(read + 3, computers.reads)
        assertEquals(PilotLightComputer.Status(unwatched.copy(checkedIn = wall)), store.computerStates.value["a.ts.net"])
        advanceTimeBy(180_000)
        assertEquals("watched now, and still each minute while Pilot Light is on", read + 6, computers.reads)
        open.cancel()

        computers.statuses["a.ts.net"] = unwatched
        store.look(emptyList())
        computers.onlineHosts = emptySet()
        open = launch { store.lookAgainWhileOpen(changes) { emptyList() } }
        advanceTimeBy(59_000)
        assertEquals("one asleep gets no look that soon", read + 7, computers.reads)
        open.cancel()

        computers.onlineHosts = null
        open = launch { store.lookAgainWhileOpen(changes) { emptyList() } }
        runCurrent()
        open.cancel()
        advanceTimeBy(180_000)
        assertEquals("the screen closed, and its looks with it", read + 7, computers.reads)
    }

    /**
     * A computer with no place under its subscription doesn't cover: a phone with no purchase of
     * its own shows the plans, Settings' row says nothing and no Offline Alert row shows. On a
     * phone whose own purchase covers, no row shows either, since the relay won't watch it, and
     * its line says why (PilotLightScreenTests' testTheSleepAlertRowSaysWhenTheRelayIsntWatching).
     * A code this version doesn't know reads as an ended subscription.
     */
    @Test
    fun testAComputerWithNoPlaceDoesntCover() = runTest {
        fun status(code: String) = PilotLightStatus.decode("""{"active":false,"refused":true,"refusedFor":"$code","proof":"apple:jws","alerts":true,"apps":[]}""".toByteArray())
        val full = status("too_many_connectors")
        assertEquals(PilotLightStatus.RefusedFor.TooManyConnectors, full.refusedFor)
        assertEquals(PilotLightStatus.RefusedFor.Closed, status("closed").refusedFor)
        assertNull(status("a_new_code").refusedFor)
        val store = store(FakeComputers("a.ts.net" to full))
        store.look(emptyList())
        // Settings' row and the page's alert rows both follow coverage.
        assertEquals(Coverage.None, store.coverage())
        assertFalse(store.isActive)

        assertEquals(
            "Pilot Light is off for the computer with Budget. Its subscription already covers 10 other computers. A place frees up 30 days after one of them stops using it.",
            PilotLightCopy.warning(full, listOf("Budget"), false, Instant.EPOCH, 0, false),
        )
    }

    /**
     * While the screen is open and Pilot Light is on, it looks each minute, none sooner with
     * every row watched, so a refund or a lapse the computer learns of shows. A look that fails
     * leaves it on, and once a look finds it off the plans show and the looks go on.
     */
    @Test
    fun testAnOpenScreenLooksEachMinuteWhileCoveredAndOnceOff() = runTest {
        val computers = FakeComputers("a.ts.net" to PilotLightStatus(active = true))
        val store = store(computers)
        store.look(emptyList())
        assertTrue(store.isActive)
        val open = launch { store.lookAgainWhileOpen(MutableStateFlow(null)) { emptyList() } }
        val read = computers.reads
        advanceTimeBy(59_000)
        assertEquals("not before a minute", read, computers.reads)
        advanceTimeBy(1_001)
        assertEquals("looked at a minute on", read + 1, computers.reads)
        computers.unreachable += "a.ts.net"
        advanceTimeBy(60_000)
        assertEquals("the look at two minutes failed", setOf("a.ts.net"), store.away.value)
        assertTrue("a look that fails leaves it on", store.isActive)
        computers.unreachable -= "a.ts.net"
        computers.statuses["a.ts.net"] = PilotLightStatus(refused = true)
        advanceTimeBy(60_000)
        assertEquals(read + 2, computers.reads)
        assertFalse("refused, so the plans show", store.isActive)
        advanceTimeBy(180_000)
        assertEquals("off now, and still each minute", read + 5, computers.reads)
        open.cancel()
    }

    /**
     * While the screen is open and Pilot Light is off, it looks each minute too, so a purchase
     * another phone handed a computer shows with no other change, and the owner isn't offered a
     * second.
     */
    @Test
    fun testTheOpenPageSeesAPurchaseFromAnotherPhone() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val store = store(computers)
        store.look(emptyList())
        assertFalse(store.isActive)
        val open = launch { store.lookAgainWhileOpen(MutableStateFlow(null)) { emptyList() } }
        val read = computers.reads
        advanceTimeBy(60_001)
        assertEquals("looked at a minute on", read + 1, computers.reads)
        assertFalse("still off", store.isActive)
        computers.statuses["a.ts.net"] = PilotLightStatus(active = true)
        advanceTimeBy(59_000)
        assertFalse("not before the next minute", store.isActive)
        advanceTimeBy(1_000)
        assertEquals(read + 2, computers.reads)
        assertTrue("the next look sees the other phone's purchase", store.isActive)
        open.cancel()
    }

    /** A change that lands while a look is under way is read once it ends, as that look chose its computers when it began. */
    @Test
    fun testAChangeDuringALookIsReadOnceItEnds() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val gate = CompletableDeferred<Unit>()
        computers.gate = gate
        val store = store(computers)
        launch { store.look(emptyList()) }
        runCurrent()
        computers.statuses["b.ts.net"] = off
        launch { store.look(emptyList()) }
        runCurrent()
        assertEquals("the look under way is still waiting", emptySet<String>(), store.computerStates.value.keys)
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf("a.ts.net", "b.ts.net"), store.computerStates.value.keys)
    }

    /** The screen's wait for a look, ended by the next change, leaves the change to the look under way: it reads once that ends. */
    @Test
    fun testAChangeWhileTheScreenIsLookingIsReadWhenThatLookEnds() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val gate = CompletableDeferred<Unit>()
        computers.gate = gate
        val store = store(computers)
        val changes = MutableStateFlow<Set<String>?>(setOf("a.ts.net"))
        backgroundScope.launch { store.lookAgainWhileOpen(changes) { emptyList() } }
        launch { store.look(emptyList()) }
        runCurrent()
        computers.statuses["b.ts.net"] = off
        changes.value = setOf("a.ts.net", "b.ts.net")
        runCurrent()
        changes.value = setOf("a.ts.net", "b.ts.net", "c.ts.net")
        runCurrent()
        assertEquals("the look under way is still waiting", emptySet<String>(), store.computerStates.value.keys)
        gate.complete(Unit)
        runCurrent()
        assertEquals(setOf("a.ts.net", "b.ts.net"), store.computerStates.value.keys)
    }

    /** Opening Pilot Light reads Play on its own, so a purchase it finds leaves the test owed, as a return to the app does. */
    @Test
    fun testOpeningPilotLightDoesntRaiseTheNotificationQuestion() = runTest {
        allowed = false
        owned = listOf(purchase("t1", acknowledged = true))
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        runCurrent()
        assertNull(store.notificationQuestion.value)
        allowed = true
        store.cameToFront()
        runCurrent()
        assertEquals("the owed test goes once allowed", listOf("play:t1"), tests)
    }

    /** A question Ovenlight ended before it was answered comes again at the next purchase or restore they start. */
    @Test
    fun testAnUnansweredNotificationQuestionIsAskedAgain() = runTest {
        allowed = false
        val first = store(FakeComputers("a.ts.net" to off))
        first.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("play:t1", first.notificationQuestion.value)
        owned = listOf(purchase("t1", acknowledged = true))
        val relaunched = store(FakeComputers("a.ts.net" to off))
        relaunched.restore(asking = true)
        runCurrent()
        assertEquals("play:t1", relaunched.notificationQuestion.value)
    }

    /** The question counts as asked once it was answered, so one Ovenlight ended under comes again. */
    @Test
    fun testTheQuestionIsMarkedAskedOnlyOnceItReturns() = runTest {
        allowed = false
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("play:t1", store.notificationQuestion.value)
        assertNull("asked, not yet marked", preferences.getString(PilotLightStore.ASKED_KEY))
        store.notificationsAnswered(false)
        assertEquals("play:t1", preferences.getString(PilotLightStore.ASKED_KEY))
    }

    /** Two things asking for the same owed test at once send it once: the second finds it sent. */
    @Test
    fun testTwoAsksForTheSameTestSendItOnce() = runTest {
        testsGo = false
        val store = store(FakeComputers("a.ts.net" to off))
        store.opened(emptyList())
        billing!!.updated(PurchaseUpdate.Purchases(listOf(purchase("t1"))))
        runCurrent()
        assertEquals("owed, no address yet", listOf("play:t1"), tests)
        testsGo = true
        testHeld = CompletableDeferred()
        val arrived = async { store.addressArrived() }
        val front = async { store.cameToFront() }
        runCurrent()
        testHeld?.complete(Unit)
        runCurrent()
        arrived.await()
        front.await()
        assertEquals(listOf("play:t1", "play:t1"), tests)
    }

    /** The launcher's card shows in one launch only, as the iPhone's tip shows once, and goes when closed. */
    @Test
    fun testTheCardShowsInOneLaunchOnly() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        val launch = store(computers)
        assertTrue(launch.cardDue.value)
        launch.cardShown()
        assertTrue("still this launch", launch.cardDue.value)
        launch.cardClosed()
        assertFalse(launch.cardDue.value)
        assertFalse("the next launch", store(computers).cardDue.value)
        assertTrue("a phone where it never showed", store(computers, MemoryStore()).cardDue.value)
    }

    /**
     * Android only: while Play offers no plan here, the card goes for the launch. One that hasn't
     * shown isn't spent, so it shows in a later launch, and one that has shown, or was spent
     * before, stays spent.
     */
    @Test
    fun testTheCardIsntSpentWhilePlayOffersNoPlan() = runTest {
        val computers = FakeComputers("a.ts.net" to off)
        plansProblem = BillingProblem.NotSold
        val launch = store(computers)
        launch.opened(emptyList())
        assertFalse("gone for this launch", launch.cardDue.value)
        val next = store(computers)
        assertTrue("due at the next", next.cardDue.value)
        next.cardShown()
        next.opened(emptyList())
        assertFalse(next.cardDue.value)
        assertFalse("shown, it stays spent", store(computers).cardDue.value)
        val spent = MemoryStore().apply { putBoolean(PilotLightStore.CARD_KEY, true) }
        store(computers, spent).opened(emptyList())
        assertTrue(spent.getBoolean(PilotLightStore.CARD_KEY))
        plansProblem = BillingProblem.Offline
        val fresh = MemoryStore()
        val offline = store(computers, fresh)
        offline.cardShown()
        offline.opened(emptyList())
        assertTrue("only no plan takes it from this launch", offline.cardDue.value)
        assertFalse(store(computers, fresh).cardDue.value)
    }

    /**
     * What the screen offers follows what covers the owner: a purchase on this phone's Play
     * account gets Manage subscription, and one a computer holds from another store shows
     * Pilot Light on, with no offer and no Manage.
     */
    @Test
    fun testWhatThePilotLightScreenOffers() {
        fun status(active: Boolean) = PilotLightComputer.Status(PilotLightStatus.decode("""{"active":$active,"apps":[]}""".toByteArray()))
        assertEquals(Coverage.Own, PilotLightStore.coverage(purchase("t1"), mapOf("a" to status(active = true)), wall, held = emptySet()))
        assertEquals(Coverage.Elsewhere, PilotLightStore.coverage(null, mapOf("a" to status(active = false), "b" to status(active = true)), wall, held = emptySet()))
        assertEquals(
            "a purchase still pending",
            Coverage.None, PilotLightStore.coverage(purchase("t1", PlayPurchase.State.Pending), mapOf("a" to status(active = false), "b" to PilotLightComputer.TooOld(updatesItself = true)), wall, held = emptySet()),
        )
        val lapsed = PilotLightComputer.Status(PilotLightStatus(active = true, expires = wall.minus(Duration.ofDays(4))))
        assertEquals("past its expiry and the relay's grace", Coverage.None, PilotLightStore.coverage(null, mapOf("a" to lapsed), wall, held = emptySet()))
        // Shown on both phones, it names neither store.
        CopyRules.assertNeutral(PilotLightCopy.TWO_SUBSCRIPTIONS)
        for (store in listOf("Google", "Play", "Android", "Apple", "App Store")) assertFalse(PilotLightCopy.TWO_SUBSCRIPTIONS.contains(store))
    }

    /** With this phone's own purchase held, a computer showing it doesn't cover, nor does one remembered with it: another purchase does, from another Google account too. */
    @Test
    fun testAHeldSubscriptionCountsOnlyAnotherPurchase() = runTest {
        fun on(proof: String?, purchase: String? = null) = mapOf("a.ts.net" to PilotLightComputer.Status(PilotLightStatus(active = true, proof = proof, expires = wall.plus(Duration.ofDays(30)), purchase = purchase)))
        val held = setOf(PilotLightStore.sum("play:t1"))
        assertEquals(Coverage.Elsewhere, PilotLightStore.coverage(null, on("apple:jws"), wall, held))
        assertEquals("another Google account's", Coverage.Elsewhere, PilotLightStore.coverage(null, on("play:other"), wall, held))
        assertEquals("the held one", Coverage.None, PilotLightStore.coverage(null, on("play:t1"), wall, held))
        assertEquals("remembered", Coverage.None, PilotLightStore.coverage(null, on(null, PilotLightStore.sum("play:t1")), wall, held))
        assertEquals("remembered, another's", Coverage.Elsewhere, PilotLightStore.coverage(null, on(null, PilotLightStore.sum("play:other")), wall, held))
        assertEquals("not held", Coverage.Elsewhere, PilotLightStore.coverage(null, on("play:t1"), wall, held = emptySet()))
    }

    /** Held here, with a computer holding another Google account's purchase: Pilot Light reads as on. */
    @Test
    fun testAHeldSubscriptionCountsAnotherAccountsPlayPurchase() = runTest {
        val store = store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "play:t9", expires = wall.plus(Duration.ofDays(30)))))
        owned = listOf(purchase("t1", PlayPurchase.State.OnHold, acknowledged = true))
        store.opened(emptyList())
        store.restore(asking = true)
        assertTrue(store.onHold.value)
        assertEquals(Coverage.Elsewhere, store.coverage())
    }

    /**
     * The two-subscriptions line shows only while this phone's purchase renews and a computer
     * read this launch holds another store's subscription that hasn't expired. Two Play tokens
     * can be one subscription after a plan switch, so they never show it, nor does a computer
     * only remembered, which carries no proof.
     */
    @Test
    fun testTheTwoSubscriptionsLineShowsOnlyForAnotherSubscription() = runTest {
        val later = wall.plus(Duration.ofDays(30))
        fun on(proof: String, expires: Instant? = later, active: Boolean = true) =
            mapOf("a.ts.net" to PilotLightComputer.Status(PilotLightStatus(active = active, proof = proof, expires = expires)))
        val renews = purchase("t2")
        assertTrue(PilotLightStore.twoSubscriptions(renews, on("apple:jws"), wall))
        assertFalse("set not to renew", PilotLightStore.twoSubscriptions(renews.copy(autoRenewing = false), on("apple:jws"), wall))
        assertFalse("pending", PilotLightStore.twoSubscriptions(purchase("t2", PlayPurchase.State.Pending), on("apple:jws"), wall))
        assertFalse("none here", PilotLightStore.twoSubscriptions(null, on("apple:jws"), wall))
        assertFalse("past its expiry, in the relay's grace", PilotLightStore.twoSubscriptions(renews, on("apple:jws", wall.minus(Duration.ofDays(1))), wall))
        assertFalse("no expiry", PilotLightStore.twoSubscriptions(renews, on("apple:jws", expires = null), wall))
        assertFalse("the relay turned it down", PilotLightStore.twoSubscriptions(renews, on("apple:jws", active = false), wall))
        assertFalse("a plan switch on one Google account", PilotLightStore.twoSubscriptions(renews, on("play:t1"), wall))

        store(FakeComputers("a.ts.net" to PilotLightStatus(active = true, proof = "apple:jws", expires = later))).look(emptyList())
        val remembered = store(FakeComputers().apply { connected = false }).computerStates.value
        assertEquals(Coverage.Elsewhere, PilotLightStore.coverage(null, remembered, wall, held = emptySet()))
        assertFalse("remembered", PilotLightStore.twoSubscriptions(renews, remembered, wall))
    }

    /**
     * Past the ten computers one subscription covers, both subscriptions are in use, so the line
     * naming another says nothing: it shows with ten of the owner's computers read, not eleven,
     * nor ten read and an eleventh their apps list that didn't answer.
     */
    @Test
    fun testTheTwoSubscriptionsLineHidesPastTenComputers() {
        val on = PilotLightComputer.Status(PilotLightStatus(active = true, proof = "apple:jws", expires = wall.plus(Duration.ofDays(30))))
        val full = PilotLightComputer.Status(PilotLightStatus(refused = true, refusedFor = PilotLightStatus.RefusedFor.TooManyConnectors, proof = "play:t2"))
        val computers = (1..9).associate { "c$it.ts.net" to on } + ("full.ts.net" to full)
        assertTrue("ten computers, which one subscription covers", PilotLightStore.twoSubscriptions(purchase("t2"), computers, wall))
        assertFalse("ten read, and an eleventh listed that didn't answer", PilotLightStore.twoSubscriptions(purchase("t2"), computers, wall, computers.keys + "asleep.ts.net"))
        assertFalse("eleven, past one subscription's ten", PilotLightStore.twoSubscriptions(purchase("t2"), computers + ("c10.ts.net" to on), wall))
    }

    /** Play's offers: monthly first, so it opens picked, a trial this account can have from its free phase, and the price it renews at. */
    @Test
    fun testThePlansComeFromPlaysOffers() {
        val yearly = PilotLightPlans.Offer("yearly", null, "year", listOf(PilotLightPlans.Phase("$39.99", 39_990_000, "P1Y")))
        val yearlyTrial = PilotLightPlans.Offer("yearly", "free-month", "year-trial", listOf(PilotLightPlans.Phase("Free", 0, "P1M"), PilotLightPlans.Phase("$39.99", 39_990_000, "P1Y")))
        val monthly = PilotLightPlans.Offer("monthly", null, "month", listOf(PilotLightPlans.Phase("$4.99", 4_990_000, "P1M")))
        assertEquals(
            listOf(PilotLightPlan("monthly", "$4.99", "P1M", null, "month"), PilotLightPlan("yearly", "$39.99", "P1Y", "P1M", "year-trial")),
            PilotLightPlans.from(listOf(yearly, yearlyTrial, monthly)),
        )
        val plans = PilotLightPlans.from(listOf(yearly, monthly))
        assertEquals("no trial for an account that had one", listOf("month" to null, "year" to null), plans.map { it.offerToken to it.trial })
        assertEquals("Free for 1 month, then $39.99 a year.", PilotLightCopy.terms(PilotLightPlans.from(listOf(yearlyTrial)).first()))
        assertEquals("$4.99 a month.", PilotLightCopy.terms(plans[0]))
        assertEquals("https://play.google.com/store/account/subscriptions?sku=pilotlight&package=com.snowyghost.ovenlight", PilotLightStore.manageURL("com.snowyghost.ovenlight"))
        for (text in PilotLightCopy.pitch.flatMap { it.toList() } + PilotLightCopy.HOW_IT_WORKS + PilotLightCopy.howItWorks(freeMonth = true, cancelInPlay = true).flatMap { it.toList() } + PilotLightCopy.AGENT_LINE + PilotLightCopy.OPEN_SOURCE + PilotLightCopy.FOOTNOTE + PilotLightCopy.PHONES + PilotLightCopy.YOU_PAY + PilotLightCopy.freeMonth(java.time.LocalDate.of(2026, 12, 26), java.time.LocalDate.of(2026, 12, 25)) + PilotLightCopy.MISSED_OPENING + PilotLightCopy.stoppedRest(many = false, boughtHere = false) + PilotLightCopy.MANAGE_DETAIL + PilotLightCopy.HEADLINE + PilotLightCopy.RENEWS + PilotLightCopy.REFUND_TERMS + PilotLightCopy.PENDING + PilotLightCopy.UNAVAILABLE + BillingProblem.entries.map { it.message }) {
            CopyRules.assertNeutral(text)
        }
    }

    /** The monthly plan's free month, from Play's free-month offer, reads as free first, then the monthly price. */
    @Test
    fun testAMonthlyPlanWithTheFreeMonthOfferSaysSo() {
        val monthly = PilotLightPlans.Offer("monthly", null, "month", listOf(PilotLightPlans.Phase("$4.99", 4_990_000, "P1M")))
        val monthlyTrial = PilotLightPlans.Offer("monthly", "free-month", "month-trial", listOf(PilotLightPlans.Phase("Free", 0, "P1M"), PilotLightPlans.Phase("$4.99", 4_990_000, "P1M")))
        val plan = PilotLightPlans.from(listOf(monthly, monthlyTrial)).single()
        assertEquals(PilotLightPlan("monthly", "$4.99", "P1M", "P1M", "month-trial"), plan)
        assertEquals("Free for 1 month, then $4.99 a month.", PilotLightCopy.terms(plan))
    }

    /** The pitch's words, as the iPhone's. */
    /** The phone line's warning names the computer mid-sentence, as the small print counts phones. */
    @Test
    fun testTheLimitWarningNamesTheComputerMidSentence() {
        val full = PilotLightStatus.decode("""{"active": true, "apps": [{"slug": "chores", "phoneLimit": 1}]}""".toByteArray())
        assertEquals(
            "Notifications from the computer with Budget, Chores, and Recipes reach up to 15 different phones in any 30 days. " +
                "It was at 15 this week, so notifications to any more phones weren’t delivered. " +
                "A phone counts for 30 days after its last notification. To make room, remove guests who no longer use your apps.",
            PilotLightCopy.warning(full, listOf("Budget", "Chores", "Recipes"), false, Instant.EPOCH, 0, false),
        )
    }

    @Test
    fun testThePitchSaysWhatPilotLightDoes() {
        assertEquals(
            listOf(
                "Your apps open with the latest" to "Even while your computer sleeps, your phone shows what changed.",
                "Invites open right away" to "Invite someone and they see a copy, even while your computer sleeps.",
                "Our servers deliver notifications" to "When an app sends one, it reaches you and the people you share with.",
                "Know when your computer is offline" to "Get an alert when a computer you leave on can’t be reached.",
            ),
            PilotLightCopy.pitch,
        )
        assertEquals("One subscription covers up to 10 computers. Each computer’s notifications reach up to 15 different phones in any 30 days.", PilotLightCopy.PHONES)
    }

    /** Two lines at most at the row's size: a title of 34 characters at most, a sentence of 75, with no aside. */
    @Test
    fun testThePitchRowsFitTheirBudget() {
        for ((title, sentence) in PilotLightCopy.pitch) {
            assertTrue(title, title.length <= 34)
            assertTrue(sentence, sentence.length <= 75 && '(' !in sentence)
        }
    }

    /** Play answering the product with no offer this account can have is no plan to show: the screen says it isn't sold to the account. */
    @Test
    fun testAProductWithNoOfferIsNotSoldNotBlank() {
        assertEquals(PlayPlans.Failed(BillingProblem.NotSold), PilotLightPlans.answer(emptyList()))
        assertEquals(
            "an offer with no phases is no plan",
            PlayPlans.Failed(BillingProblem.NotSold), PilotLightPlans.answer(listOf(PilotLightPlans.Offer("yearly", null, "year", emptyList()))),
        )
        val monthly = PilotLightPlans.Offer("monthly", null, "month", listOf(PilotLightPlans.Phase("$4.99", 4_990_000, "P1M")))
        assertEquals(PlayPlans.Found(listOf(PilotLightPlan("monthly", "$4.99", "P1M", null, "month"))), PilotLightPlans.answer(listOf(monthly)))
    }

    /** The sleep alert's times sit in English words, so a phone set to Arabic or Hindi digits still shows Western ones. */
    @Test
    fun testQuietHoursTimesStayInWesternDigits() {
        val before = java.util.Locale.getDefault()
        try {
            for (tag in listOf("ar-EG-u-nu-arab", "hi-IN-u-nu-deva", "fa-IR")) {
                java.util.Locale.setDefault(java.util.Locale.forLanguageTag(tag))
                assertEquals(tag, "6:30\u00A0AM", PilotLightCopy.time(java.time.LocalTime.of(6, 30), is24Hour = false))
                assertEquals(tag, "23:05", PilotLightCopy.time(java.time.LocalTime.of(23, 5), is24Hour = true))
                assertEquals(tag, "In the computer’s own time (UTC+5:30)", PilotLightCopy.computersTime(330))
            }
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    /** A test sent where nothing shows (notifications off, or no Pilot Light channel yet) would use up the one a purchase gets. */
    @Test
    fun testTheTestWaitsForAChannelThatShowsIt() = runTest {
        val keys = PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing)
        val posted = mutableListOf<String>()
        var shows = false
        suspend fun send() = PilotLightTest.sendIfDue("play:t1", on = true, FakeAddress.fid(1), keys, sealing, preferences, shows = { shows }, confirmed = ::bound) { posted += it; true }
        assertFalse("nothing shows it", send())
        assertTrue(posted.isEmpty())
        shows = true
        assertTrue("it goes once a channel does", send())
        assertEquals(1, posted.size)
    }

    /**
     * With notifications denied, in Android's settings or for Pilot Light's channel, the test
     * would only be dropped, so the one a purchase owes stays owed until Android lets it show.
     */
    @Test
    fun testTheTestNotificationWaitsWhileNotificationsAreDenied() = runTest {
        val keys = PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing)
        val notices = FakeNotices()
        val posted = mutableListOf<String>()
        // As the app wires it: what OvenlightApp passes as `shows`.
        suspend fun send() = PilotLightTest.sendIfDue(
            "play:t1", on = true, FakeAddress.fid(1), keys, sealing, preferences,
            shows = { notices.enabled && notices.allows(PushChannels.PILOT_LIGHT) }, confirmed = ::bound,
        ) { posted += it; true }
        notices.enabled = false
        assertFalse("denied for the app: kept for later", send())
        notices.enabled = true
        notices.blocked += PushChannels.PILOT_LIGHT
        assertFalse("denied for Pilot Light's channel: kept for later", send())
        assertTrue(posted.isEmpty())
        assertNull("still owed, not counted", preferences.getString(PilotLightTest.SENT_KEY))
        notices.blocked.clear()
        assertTrue("allowed since", send())
        assertEquals(1, posted.size)
        assertTrue("counted once it reached the phone", send())
        assertEquals(1, posted.size)
        assertEquals("another purchase's own", false, PilotLightTest.sendIfDue(
            "play:t2", on = true, FakeAddress.fid(1), keys, sealing, preferences, shows = { false }, confirmed = ::bound,
        ) { posted += it; true })
    }

    /** The test after a purchase opens only with this phone's own key: no connector holds it. */
    @Test
    fun testTheTestOpensOnlyWithTheSelfKey() = runTest {
        val keys = PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing)
        val own = keys.key(PushKeys.SELF_HOST, owner = false, create = true)!!
        val now = Instant.ofEpochSecond(1_800_000_000)
        val sealed = sealing.sealPush(sealing.publicKey(own), PilotLightTest.message(on = true, "AAECAwQFBgcICQoLDA0ODw", now))
        val message = PushRendering.open(sealed, keys.all(), sealing)!!
        assertEquals("test", message.kind)
        val shown = PushPresentation.of(message, now, seenBefore = false)!!
        assertEquals(PilotLightCopy.TEST_TITLE, shown.title)
        assertEquals(PilotLightCopy.TEST_BODY, shown.body)
        assertFalse(shown.quiet)
        // Sent before any computer has taken the purchase: only that the owner subscribed, with the same body.
        val early = PushPresentation.of(PushRendering.open(sealing.sealPush(sealing.publicKey(own), PilotLightTest.message(on = false, now = now)), keys.all(), sealing)!!, now, seenBefore = false)!!
        assertEquals(PilotLightCopy.TEST_TITLE_SUBSCRIBED to PilotLightCopy.TEST_BODY, early.title to early.body)
        val app = keys.key("chores.example.ts.net", owner = true, create = true)!!
        val byApp = sealing.sealPush(sealing.publicKey(app), PilotLightTest.message(on = true, now = now))
        assertNull("a test sealed to an app's key", PushRendering.open(byApp, keys.all(), sealing))
        val body = Json.parseToJsonElement(PilotLightTest.body("play:t1", FakeAddress.fid(1) to "g", sealed)).jsonObject
        assertEquals(
            JsonObject(
                mapOf("to" to PushRegistration.to(FakeAddress.fid(1)), "grant" to JsonPrimitive("g"), "sealed" to JsonPrimitive(sealed), "proof" to JsonPrimitive("play:t1")),
            ),
            body,
        )
        // It shows on Pilot Light's own channel, and goes once a purchase.
        val notices = FakeNotices()
        PushDelivery({ keys.all() }, sealing, notices, PushSeen(MemoryStore()), { true }) {}.receive(mapOf("s" to sealed), now)
        assertEquals(listOf(PushChannels.PILOT_LIGHT), notices.posted.map { it.channel })
        val posted = mutableListOf<String>()
        suspend fun send(address: String?, confirmed: suspend (ByteArray) -> Pair<String, String>? = ::bound) =
            PilotLightTest.sendIfDue("play:t1", on = true, address, keys, sealing, preferences, shows = { true }, confirmed = confirmed) { posted += it; true }
        assertFalse("no address yet", send(null))
        assertFalse("the relay doesn't hold its grant yet", send(FakeAddress.fid(1)) { null })
        assertTrue(posted.isEmpty())
        assertTrue(send(FakeAddress.fid(1)))
        assertTrue("sent before", send(FakeAddress.fid(1)))
        assertEquals(1, posted.size)
        val sent = Json.parseToJsonElement(posted[0]).jsonObject
        assertEquals("test", PushRendering.open((sent["sealed"] as JsonPrimitive).content, keys.all(), sealing)?.kind)
        assertEquals("the self key's grant", JsonPrimitive(PushRegistration.grant(own)), sent["grant"])
    }

    /** The relay as one that holds the grant: this phone's address and the key's grant. */
    private fun bound(key: ByteArray): Pair<String, String> = FakeAddress.fid(1) to PushRegistration.grant(key)

    /**
     * The test's key goes once Ovenlight comes to the front with no Pilot Light purchase on this
     * phone, as Play last said, and every app's key stays.
     */
    @Test
    fun testTheTestsKeyGoesWithoutAPurchase() = runTest {
        val keys = PushKeys(File(temp.root, "push-keys.json"), KeySeal.random(), sealing)
        for ((host, owner) in listOf(PushKeys.SELF_HOST to false, "chores.example.ts.net" to true)) {
            assertNotNull(keys.key(host, owner, create = true))
        }
        preferences.putString(PilotLightStore.TOKEN_KEY, "t1")
        preferences.putString(PilotLightStore.ACKNOWLEDGED_KEY, "t1")
        preferences.putBoolean(PilotLightStore.BOUGHT_KEY, true)
        owned = listOf(purchase("t1", acknowledged = true))
        val store = store(FakeComputers(), keys = keys)
        store.cameToFront()
        assertEquals("while it holds one", listOf("chores.example.ts.net", PushKeys.SELF_HOST), keys.all().map { it.host }.sorted())
        // It lapsed, and a restore found none.
        owned = emptyList()
        store.restore(asking = true)
        store.cameToFront()
        assertEquals(listOf("chores.example.ts.net"), keys.all().map { it.host })
    }

    /** Every released connector before Pilot Light answers its route with a 404 `not_found`, of the kind its version header says. */
    @Test
    fun testAConnectorWithoutPilotLightIsTooOld() = runTest {
        val notFound = """{"error":"404 page not found","code":"not_found"}""".toByteArray()
        var answer = FetchResponse(404, notFound, mapOf("Ovenlight-Error" to "not_found"))
        val requests = mutableListOf<Request>()
        val client = AdminClient("chores.example.ts.net") { requests += it; answer }
        assertEquals("no version", PilotLightAnswer.TooOld(updatesItself = false), client.pilotLight())
        answer = FetchResponse(404, notFound, mapOf("Ovenlight-Error" to "not_found", "Ovenlight-Connector-Version" to "1.1.0"))
        assertEquals(PilotLightAnswer.TooOld(updatesItself = true), client.pilotLight())
        answer = FetchResponse(404, notFound, mapOf("Ovenlight-Error" to "not_found", "Ovenlight-Connector-Version" to "1.0.9"))
        assertEquals(PilotLightAnswer.TooOld(updatesItself = false), client.pilotLight())
        answer = FetchResponse(404, "Not Found".toByteArray())
        assertEquals(
            "a 404 that isn't the connector's",
            PilotLightAnswer.Refused("The Ovenlight connector on this computer returned an error (404). Run ovenlight doctor there."), client.pilotLight(),
        )
        answer = FetchResponse(200, """{"active":true,"proof":"apple:jws","apps":[]}""".toByteArray())
        val put = (client.pilotLight("play:t1") as PilotLightAnswer.Status).status
        assertEquals(PilotLightStatus(active = true, proof = "apple:jws"), put.copy(answered = null))
        assertNotNull("stamped as it arrives", put.answered)
        assertEquals(listOf("GET", "GET", "GET", "GET", "PUT"), requests.map { it.method })
        assertEquals("/v1/pilot-light", requests.last().url.encodedPath)
        assertEquals("""{"proof":"play:t1"}""", okio.Buffer().also { requests.last().body!!.writeTo(it) }.readUtf8())
    }

    /**
     * A plain release number from 1.1.0 on usually updates itself; below it, a pre-release, a
     * build from source or no version at all needs the latest installed.
     */
    @Test
    fun testTheTooOldKindComesFromTheConnectorsVersion() {
        for (version in listOf("1.1.0", "1.2.3", "1.10.0", "2.0.0")) assertTrue(version, PilotLightComputer.TooOld.updatesItself(version))
        for (version in listOf("1.0.9", "1.0.0", "0.9.9", "1.1.0-rc.1", "1.2.0-beta", "devel-9cd108a0f732-modified", "unknown", "", "1.1", "1.1.0.1", "01.1.0", "+1.1.0", "v1.1.0", null)) {
            assertFalse("$version", PilotLightComputer.TooOld.updatesItself(version))
        }
    }

    private fun status(apps: String) = PilotLightComputer.Status(PilotLightStatus.decode("""{"active":false,"apps":$apps}""".toByteArray()))

    /** Android only: the launcher's card shows once due to an owner nothing covers, never while this account's subscription is on hold or paused, as the iPhone's hides while its payment fails. */
    @Test
    fun testTheCardHidesWhileTheSubscriptionIsOnHold() {
        assertTrue(PilotLightCard.shows(ownerEnabled = true, due = true, Coverage.None, onHold = false))
        assertFalse("on hold", PilotLightCard.shows(ownerEnabled = true, due = true, Coverage.None, onHold = true))
        assertFalse("not due", PilotLightCard.shows(ownerEnabled = true, due = false, Coverage.None, onHold = false))
        assertFalse("not an owner", PilotLightCard.shows(ownerEnabled = false, due = true, Coverage.None, onHold = false))
        for (covered in listOf(Coverage.Own, Coverage.Elsewhere)) assertFalse("$covered", PilotLightCard.shows(ownerEnabled = true, due = true, covered, onHold = false))
    }

    /** The card speaks of the first thing Pilot Light would have helped with: a wait, as the Missed row says it, then a refused notification, then missing copies. */
    @Test
    fun testTheCardSaysWhatWasMissed() {
        val quiet = """{"slug":"chores","refused":0,"waits":[],"missing":0,"old":0,"copiesOff":3}"""
        val name: (String, String) -> String = { slug, _ -> if (slug == "chores") "Chores" else "Recipe Box" }
        assertNull("copies off for guests is no offer", PilotLightCard.line(mapOf("a" to status("[$quiet]")), name))
        val refused = """{"slug":"chores","refused":3}"""
        val waited = """{"slug":"recipes","waits":[{"name":"Sam","seconds":600,"at":"2026-10-23T18:30:00Z"}]}"""
        assertEquals(PilotLightCopy.cardRefused("Chores", 3), PilotLightCard.line(mapOf("a" to status("[$refused]")), name))
        assertEquals(
            "Sam waited 10 minutes to join Recipe Box. With Pilot Light, they’d have seen a copy right away.",
            PilotLightCard.line(mapOf("a" to status("[$refused]"), "b" to status("[$waited]")), name),
        )
        assertEquals("Sam waited 2 hours to join Chores. With Pilot Light, they’d have seen a copy right away.", PilotLightCopy.cardWaited("Sam", 7200, "Chores"))
        assertEquals(
            PilotLightCopy.cardMissed("Chores", 2),
            PilotLightCard.line(mapOf("a" to PilotLightComputer.TooOld(updatesItself = false), "b" to status("""[{"slug":"chores","missing":2,"old":1}]""")), name),
        )
        assertEquals(listOf("Sam waited 10 minutes to join."), PilotLightCopy.counts(status("[$waited]").status.apps[0], subscriber = true))
        assertEquals(
            "Someone opened Chores once this week while your computer couldn’t be reached, and found no saved copy. With Pilot Light, they’d have seen the latest.",
            PilotLightCopy.cardMissed("Chores", 1),
        )
        assertEquals(
            "People opened Chores 3 times this week while your computer couldn’t be reached, and found no saved copy. With Pilot Light, they’d have seen the latest.",
            PilotLightCopy.cardMissed("Chores", 3),
        )
    }

    /** A subscriber's week with an open of an old copy and a refused notification shows the old copy, as on the iPhone; the plans show the refusal. */
    @Test
    fun testASubscribersOldCopyComesBeforeARefusal() {
        val week = listOf("Budget" to PilotLightStatus.AppCounts("budget", old = 2), "Notes" to PilotLightStatus.AppCounts("notes", refused = 5))
        assertEquals("Budget opened 2 times with a copy over a day old.", PilotLightCopy.missedFact(week, subscriber = true))
        assertEquals("Notes had 5 notifications with no server to deliver them.", PilotLightCopy.missedFact(week, subscriber = false))
    }

    /** An old copy may already have been the latest, so a week whose only misses are old copies shows no card, and the card's app is one with an open that found no copy. */
    @Test
    fun testAWeekOfOnlyOldCopiesShowsNoCard() {
        val name: (String, String) -> String = { slug, _ -> if (slug == "chores") "Chores" else "Recipe Box" }
        assertNull(PilotLightCard.line(mapOf("a" to status("""[{"slug":"chores","old":4}]""")), name))
        assertEquals(
            PilotLightCopy.cardMissed("Recipe Box", 1),
            PilotLightCard.line(mapOf("a" to status("""[{"slug":"chores","old":4}]"""), "b" to status("""[{"slug":"recipes","missing":1}]""")), name),
        )
    }

    /** A wait under a minute reads as such, not as "0 minutes". */
    @Test
    fun testAShortWaitIsLessThanAMinute() {
        val decoded = status("""[{"slug":"recipes","waits":[{"name":"Sam","seconds":25,"at":"2026-10-23T18:30:00Z"}]}]""")
        assertEquals(listOf("Sam waited less than a minute to join."), PilotLightCopy.counts(decoded.status.apps[0], subscriber = true))
    }

    /** A wait counts from 0 up to the connector's longest, 8 days, as the connector counts one, so no computer can send one the line can't say. */
    @Test
    fun testAWaitPastTheLongestCountedReadsAsTheLongest() {
        for ((seconds, line) in listOf("9223372036854775807" to "Sam waited 8 days to join.", "-9223372036854775808" to "Sam waited less than a minute to join.")) {
            val decoded = status("""[{"slug":"recipes","waits":[{"name":"Sam","seconds":$seconds,"at":"2026-10-23T18:30:00Z"}]}]""")
            assertEquals(seconds, listOf(line), PilotLightCopy.counts(decoded.status.apps[0], subscriber = true))
        }
    }

    /** A notification the relay's phone line held back is counted, so the line never says nothing was missed, and it isn't one Pilot Light would have helped with. */
    @Test
    fun testAHeldBackNotificationIsCountedNotMissed() {
        fun held(count: Int) = PilotLightStatus.decode(
            """{"active":true,"apps":[{"slug":"chores","refused":0,"phoneLimit":$count,"waits":[],"missing":0,"old":0,"copiesOff":0}]}""".toByteArray(),
        ).apps[0]
        assertEquals(listOf("3 notifications weren’t delivered."), PilotLightCopy.counts(held(3), subscriber = true))
        assertFalse("the card is the offer, and buying doesn't lift the line", held(3).missed)
        assertEquals(listOf("1 notification wasn’t delivered."), PilotLightCopy.counts(held(1), subscriber = true))
    }

    /** Each count of what an app missed is its own sentence, once or a number of times, and an app that missed nothing has none. */
    @Test
    fun testEachMissedCountIsItsOwnSentence() {
        val waits = listOf(PilotLightStatus.AppCounts.Wait("Sam", 7200))
        assertEquals(
            listOf(
                "Opened once with no saved copy.",
                "Opened once with a copy over a day old.",
                "1 notification had no server to deliver it.",
                "Sam waited 2 hours to join.",
                "Opened once by someone it keeps no copy for.",
                "Its copies are too large to send through Pilot Light.",
            ),
            PilotLightCopy.counts(PilotLightStatus.AppCounts("chores", refused = 1, waits = waits, missing = 1, old = 1, copiesOff = 1, tooLarge = true), subscriber = true),
        )
        assertEquals(
            listOf("Opened 3 times with no saved copy.", "Opened 3 times with a copy over a day old.", "4 notifications had no server to deliver them.", "Opened 2 times by people it keeps no copy for."),
            PilotLightCopy.counts(PilotLightStatus.AppCounts("chores", refused = 4, missing = 3, old = 3, copiesOff = 2), subscriber = true),
        )
        assertEquals(emptyList<String>(), PilotLightCopy.counts(PilotLightStatus.AppCounts("chores"), subscriber = true))
    }

    /** Old copies are on a subscriber's Missed this week only: on the plans, the sheet leaves them out as its row does, and an app that missed nothing else has no lines there. */
    @Test
    fun testOnlyASubscribersMissedThisWeekListsOldCopies() {
        val budget = PilotLightStatus.AppCounts("budget", old = 3)
        val chores = PilotLightStatus.AppCounts("chores", old = 1, missing = 2)
        assertEquals(listOf("Opened 3 times with a copy over a day old."), PilotLightCopy.counts(budget, subscriber = true))
        assertEquals(listOf("Opened 2 times with no saved copy.", "Opened once with a copy over a day old."), PilotLightCopy.counts(chores, subscriber = true))
        assertEquals(emptyList<String>(), PilotLightCopy.counts(budget, subscriber = false))
        assertEquals(listOf("Opened 2 times with no saved copy."), PilotLightCopy.counts(chores, subscriber = false))
    }

    /**
     * The Missed this week row's one fact, by the app's name: the longest wait, then the most opens
     * with no saved copy, then for a subscriber with a copy over a day old, then notifications with
     * no server, and for a subscriber then those past the phone line, opens kept no copy, and copies
     * too large. A subscriber's row has a fact for every kind the Missed sheet lists, and none when
     * it lists nothing.
     */
    @Test
    fun testTheMissedRowsFactTakesTheFirstKindAndTheLargestCount() {
        fun counts(slug: String, refused: Int = 0, phoneLimit: Int = 0, waits: List<Int> = emptyList(), missing: Int = 0, old: Int = 0, copiesOff: Int = 0, tooLarge: Boolean = false) =
            PilotLightStatus.AppCounts(slug, refused = refused, phoneLimit = phoneLimit, waits = waits.map { PilotLightStatus.AppCounts.Wait("Sam", it) }, missing = missing, old = old, copiesOff = copiesOff, tooLarge = tooLarge)
        fun fact(subscriber: Boolean, vararg apps: Pair<String, PilotLightStatus.AppCounts>) = PilotLightCopy.missedFact(apps.toList(), subscriber)
        val everything = arrayOf("Budget" to counts("budget", refused = 9, missing = 1, old = 4), "Chores" to counts("chores", waits = listOf(90, 720)))
        for (subscriber in listOf(false, true)) {
            assertEquals("Sam waited 12 minutes to join Chores.", fact(subscriber, *everything))
            assertEquals("Budget opened once with no saved copy.", fact(subscriber, "Budget" to counts("budget", missing = 1, old = 4)))
            assertEquals("Recipes opened 3 times with no saved copy.", fact(subscriber, "Budget" to counts("budget", missing = 2), "Recipes" to counts("recipes", missing = 3)))
            assertEquals(if (subscriber) "Budget opened 4 times with a copy over a day old." else null, fact(subscriber, "Budget" to counts("budget", old = 4, phoneLimit = 9)))
            assertEquals(if (subscriber) "Budget opened once with a copy over a day old." else null, fact(subscriber, "Budget" to counts("budget", old = 1)))
        }
        val held = arrayOf("Recipes" to counts("recipes", refused = 3, phoneLimit = 2), "Budget" to counts("budget", copiesOff = 2, tooLarge = true))
        assertEquals("Recipes had 3 notifications with no server to deliver them.", fact(false, *held))
        assertEquals("Recipes had 1 notification with no server to deliver it.", fact(false, "Recipes" to counts("recipes", refused = 1)))
        assertNull("what a subscription doesn't fix sells nothing", fact(false, "Budget" to counts("budget", phoneLimit = 2, copiesOff = 2, tooLarge = true)))
        assertEquals("subscribed during the week", "Recipes had 3 notifications with no server to deliver them.", fact(true, *held))
        assertEquals("Recipes had 2 notifications that weren’t delivered.", fact(true, "Recipes" to counts("recipes", phoneLimit = 2), "Budget" to counts("budget", copiesOff = 2, tooLarge = true)))
        assertEquals("Recipes had 1 notification that wasn’t delivered.", fact(true, "Recipes" to counts("recipes", phoneLimit = 1)))
        assertEquals("Budget opened 2 times by people it keeps no copy for.", fact(true, "Budget" to counts("budget", copiesOff = 2, tooLarge = true)))
        assertEquals("Budget opened once by someone it keeps no copy for.", fact(true, "Budget" to counts("budget", copiesOff = 1)))
        assertEquals("Budget’s copies are too large to send through Pilot Light.", fact(true, "Budget" to counts("budget", tooLarge = true)))
        assertNull(fact(false))

        // Each kind alone: the subscriber's row has a fact exactly when the sheet has a line.
        val kinds = listOf(
            counts("budget", waits = listOf(30)), counts("budget", missing = 1), counts("budget", old = 1), counts("budget", refused = 1),
            counts("budget", phoneLimit = 1), counts("budget", copiesOff = 1), counts("budget", tooLarge = true), counts("budget"),
        )
        for (kind in kinds) assertEquals(kind.toString(), PilotLightCopy.counts(kind, subscriber = true).isEmpty(), fact(true, "Budget" to kind) == null)
    }

    /**
     * A computer that refused the purchase is "your computer" when it is the owner's only one, else
     * named by its apps; the rest gives the reason, for one computer or several, and what to do.
     */
    @Test
    fun testTheStoppedLineNamesYourComputerOnlyWhenThereIsOne() {
        assertEquals("Pilot Light is off for your computer.", PilotLightCopy.stopped(listOf("Budget"), only = true))
        assertEquals("Pilot Light is off for the computer with Budget, Chores, and Recipes.", PilotLightCopy.stopped(listOf("Budget", "Chores", "Recipes"), only = false))
        assertEquals("Pilot Light is off for one of your computers.", PilotLightCopy.stopped(emptyList(), only = false))
        assertEquals(
            "Its subscription isn’t active. Subscribed on another phone? Open Ovenlight there.",
            PilotLightCopy.stoppedRest(many = false, boughtHere = false),
        )
        assertEquals(
            "Their subscription isn’t active. Subscribed on another phone? Open Ovenlight there.",
            PilotLightCopy.stoppedRest(many = true, boughtHere = false),
        )
    }

    /** The stopped line asks about another phone only on one that never bought Pilot Light: one that did is the phone that subscribed. */
    @Test
    fun testTheStoppedLineAsksAboutAnotherPhoneOnlyIfThisOneNeverBought() {
        assertEquals("Its subscription isn’t active.", PilotLightCopy.stoppedRest(many = false, boughtHere = true))
        assertEquals("Their subscription isn’t active.", PilotLightCopy.stoppedRest(many = true, boughtHere = true))
        for (many in listOf(false, true)) assertTrue(PilotLightCopy.stoppedRest(many, boughtHere = false).endsWith(" Subscribed on another phone? Open Ovenlight there."))
    }

    /**
     * The free month's end and the day to cancel by, as the plans page says them, and How it works's way to avoid a charge
     * only while one is offered, and where to cancel unless another store's purchase covers.
     */
    @Test
    fun testTheFreeMonthEndsOnItsDateAndHowItWorksSaysHowToAvoidACharge() {
        val (ends, cancelBy) = PilotLightCopy.freeMonthDates(java.time.ZonedDateTime.of(2026, 11, 26, 15, 0, 0, 0, java.time.ZoneId.of("America/New_York")), java.time.Period.parse("P1M"))
        assertEquals(
            "First payment on Dec 26, then renews until you cancel in Google Play. Cancel by Dec 25 to pay nothing.",
            PilotLightCopy.freeMonth(ends.toLocalDate(), cancelBy),
        )
        val charged = "When your free month ends, or right away if you’ve had one before. After that, your plan renews each month or year until you cancel."
        val avoid = " To avoid a charge, cancel at least a day before the free month ends. If notifications are on, Ovenlight reminds you in time to cancel."
        val cancel = " You can cancel any time in Google Play."
        fun answer(freeMonth: Boolean, cancelInPlay: Boolean) = PilotLightCopy.howItWorks(freeMonth, cancelInPlay).toMap()["When am I charged?"]
        assertEquals(charged, answer(freeMonth = false, cancelInPlay = false))
        assertEquals("$charged$cancel", answer(freeMonth = false, cancelInPlay = true))
        assertEquals("$charged$avoid", answer(freeMonth = true, cancelInPlay = false))
        assertEquals("$charged$avoid$cancel", answer(freeMonth = true, cancelInPlay = true))
        assertEquals(
            listOf(
                "What if I don’t subscribe?", "Can people change things while my computer sleeps?", "When am I charged?", "How do my apps send notifications?", "When do I get an offline alert?", "Do two computers cost twice?",
                "What do invites show?", "Do guests keep a copy?", "What’s kept on our servers?",
            ),
            PilotLightCopy.howItWorks(freeMonth = false, cancelInPlay = true).map { it.first },
        )
    }

    /**
     * Android only: the day to cancel by is the calendar day before the free month's end, in the
     * phone's time zone, and cancelling at any hour of it is before the end, since Play takes a
     * cancel any time before then: for an end at midnight, one just after, and one across a
     * change of daylight saving time.
     */
    @Test
    fun testCancellingAtAnyHourOfTheCancelByDayIsBeforeTheFreeMonthEnds() {
        val zone = java.time.ZoneId.of("America/New_York")
        fun at(month: Int, day: Int, hour: Int, minute: Int, year: Int = 2026) = java.time.ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone)
        val hours = listOf(
            // At midnight, as UTC's month ends there, the cancel-by day 25 hours long: daylight saving time ends Nov 1, 2026.
            at(10, 2, 1, 0) to java.time.LocalDate.of(2026, 11, 2),
            // Just after midnight.
            at(11, 26, 0, 1) to java.time.LocalDate.of(2026, 12, 26),
            // Across the start of daylight saving time, Mar 14, 2027, the cancel-by day 23 hours long.
            at(2, 15, 0, 30, year = 2027) to java.time.LocalDate.of(2027, 3, 15),
        ).map { (start, endDay) ->
            val (end, cancelBy) = PilotLightCopy.freeMonthDates(start, java.time.Period.ofMonths(1))
            assertEquals(endDay, end.toLocalDate())
            assertEquals(endDay.minusDays(1), cancelBy)
            var hour = cancelBy.atStartOfDay(zone)
            var count = 0
            while (hour.toLocalDate() == cancelBy) {
                assertTrue("$hour is before $end", hour.toInstant() < end.toInstant())
                hour = hour.plusHours(1)
                count++
            }
            assertTrue("its last moment too", endDay.atStartOfDay(zone).minusNanos(1).toInstant() < end.toInstant())
            count
        }
        assertEquals(listOf(25, 24, 23), hours)
    }

    private fun zoned(zone: String, year: Int, month: Int, day: Int, hour: Int, minute: Int) =
        java.time.ZonedDateTime.of(year, month, day, hour, minute, 0, 0, java.time.ZoneId.of(zone))

    /** Bought 00:30 in Kiritimati, 14 hours east of UTC, and 23:30 in Honolulu, 10 hours west: the days are theirs. */
    @Test
    fun testTheFreeMonthsDaysAreThePhones() {
        for ((start, ends, cancelBy) in listOf(
            Triple(zoned("Pacific/Kiritimati", 2027, 1, 15, 0, 30), zoned("Pacific/Kiritimati", 2027, 2, 15, 0, 30), java.time.LocalDate.of(2027, 2, 14)),
            Triple(zoned("Pacific/Honolulu", 2027, 1, 15, 23, 30), zoned("Pacific/Honolulu", 2027, 2, 15, 23, 30), java.time.LocalDate.of(2027, 2, 14)),
        )) assertEquals("bought $start", ends to cancelBy, PilotLightCopy.freeMonthDates(start, java.time.Period.ofMonths(1)))
    }

    /** Bought Jan 30, 2027 at 20:00 in Honolulu: the month counted in UTC ends Feb 27 there, a day before Honolulu's, so Feb 27 shows. */
    @Test
    fun testTheFreeMonthEndsNoLaterThanUTCsMonth() {
        val (ends, cancelBy) = PilotLightCopy.freeMonthDates(zoned("Pacific/Honolulu", 2027, 1, 30, 20, 0), java.time.Period.ofMonths(1))
        assertEquals(Instant.parse("2027-02-28T06:00:00Z"), ends.toInstant())
        assertEquals(java.time.LocalDate.of(2027, 2, 27), ends.toLocalDate())
        assertEquals(java.time.LocalDate.of(2027, 2, 26), cancelBy)
        assertEquals(
            "First payment on Feb 27, then renews until you cancel in Google Play. Cancel by Feb 26 to pay nothing.",
            PilotLightCopy.freeMonth(ends.toLocalDate(), cancelBy),
        )
    }

    /** Bought early on Mar 1, 2027 east of US Pacific time, where it's still Feb 28: the month counted in Los Angeles ends Mar 28 there, so Mar 29 shows in Tokyo and New York, not Apr 1. */
    @Test
    fun testTheFreeMonthEndsNoLaterThanPacificTimesMonth() {
        for ((start, ends) in listOf(
            zoned("Asia/Tokyo", 2027, 3, 1, 1, 0) to Instant.parse("2027-03-28T15:00:00Z"),
            zoned("America/New_York", 2027, 3, 1, 1, 0) to Instant.parse("2027-03-29T05:00:00Z"),
        )) {
            val (end, cancelBy) = PilotLightCopy.freeMonthDates(start, java.time.Period.ofMonths(1))
            assertEquals("bought $start", ends, end.toInstant())
            assertEquals("bought $start", java.time.LocalDate.of(2027, 3, 29), end.toLocalDate())
            assertEquals("bought $start", java.time.LocalDate.of(2027, 3, 28), cancelBy)
        }
    }

    /**
     * Adelaide's clocks go back an hour at 3:00 on Apr 4, 2027. A free month begun at
     * 00:30 on Mar 10 ends at 00:30 on Apr 10 by Adelaide's month, an hour after UTC's and two
     * after Los Angeles', which ends it at 22:30 on Apr 9: that day shows, and the reminders come
     * at 10:00 on Mar 23 and Apr 6, the free month over only once Adelaide's own month is. One begun
     * at 2:30 on Mar 5 ends at 00:30 on Apr 5 by Los Angeles' month, and cancelling at any of the
     * 25 hours of Apr 4 is before it.
     */
    @Test
    fun testTheFreeMonthAcrossAdelaidesClockChange() {
        val adelaide = java.time.ZoneId.of("Australia/Adelaide")
        val (ends, cancelBy) = PilotLightCopy.freeMonthDates(zoned("Australia/Adelaide", 2027, 3, 10, 0, 30), java.time.Period.ofMonths(1))
        assertEquals(zoned("Australia/Adelaide", 2027, 4, 9, 22, 30), ends)
        assertEquals(java.time.LocalDate.of(2027, 4, 8), cancelBy)
        val record = PilotLightReminder.Record(Instant.parse("2027-03-09T14:00:00Z").toEpochMilli(), "monthly")
        assertEquals(Instant.parse("2027-04-09T13:00:00Z"), record.ends(adelaide).toInstant())
        assertEquals(listOf(Instant.parse("2027-03-22T23:30:00Z"), Instant.parse("2027-04-06T00:30:00Z")), record.due(adelaide))
        assertEquals(Instant.parse("2027-04-09T15:00:00Z"), record.over(adelaide))

        val (end, day) = PilotLightCopy.freeMonthDates(zoned("Australia/Adelaide", 2027, 3, 5, 2, 30), java.time.Period.ofMonths(1))
        assertEquals(zoned("Australia/Adelaide", 2027, 4, 5, 0, 30), end)
        assertEquals(java.time.LocalDate.of(2027, 4, 4), day)
        var hour = day.atStartOfDay(adelaide)
        var hours = 0
        while (hour.toLocalDate() == day) {
            assertTrue("$hour is before $end", hour.toInstant() < end.toInstant())
            hour = hour.plusHours(1)
            hours++
        }
        assertEquals(25, hours)
        assertTrue("its last moment too", Instant.parse("2027-04-04T14:29:59Z") < end.toInstant())
    }

    /** How it works's answers that aren't stated elsewhere, as the iPhone's. */
    @Test
    fun testHowItWorksAnswers() {
        val answers = PilotLightCopy.howItWorks(freeMonth = false, cancelInPlay = true).toMap()
        assertEquals(
            "Your apps still open whenever your computer is awake. While it sleeps, they can show what you last saw, and invites wait for it to wake. " +
                "Either way, there’s no server to deliver your apps’ notifications or offline alerts.",
            answers["What if I don’t subscribe?"],
        )
        assertEquals(
            "Usually not, even with Pilot\u00A0Light. A copy is for looking, so a change made there isn’t saved unless the app says it will send it later.",
            answers["Can people change things while my computer sleeps?"],
        )
        assertEquals(
            "Usually about 11 minutes after a computer you leave on can’t be reached, with an all-clear once it’s back. On a laptop that sleeps when closed, the alert is off unless you turn it on.",
            answers["When do I get an offline alert?"],
        )
        assertEquals(
            "With Pilot\u00A0Light, someone you invite by name sees a copy until they can join. Someone using a group link waits for your computer to wake.",
            answers["What do invites show?"],
        )
        assertEquals(
            "Copies of your apps for when your computer sleeps. Your computer encrypts them, along with the notifications and alerts we pass on, so no one in between can read them, us included. " +
                "Copies are deleted about 30 days after the last one your computer sends. The Privacy Policy lists the rest.",
            answers["What’s kept on our servers?"],
        )
    }

    /** Section 7's lines, word for word: Missed this week's opening, the subscriber's title and its line once the look is over, the test notification's titles, and where the install command's link opens. */
    @Test
    fun testTheRoundTwoLines() {
        assertEquals("The last 7 days. An open counts only when a phone couldn’t reach your computer.", PilotLightCopy.MISSED_OPENING)
        assertEquals("You’re subscribed", PilotLightCopy.SUBSCRIBED)
        assertEquals("You’re subscribed to Pilot Light", PilotLightCopy.TEST_TITLE_SUBSCRIBED)
        assertEquals(
            "Pilot Light starts once this phone reaches your computer, which happens while Ovenlight is open and your computer is awake.",
            PilotLightCopy.startsOnceReached(only = true),
        )
        assertEquals(
            "Pilot Light starts on each computer once this phone reaches it, which happens while Ovenlight is open and that computer is awake.",
            PilotLightCopy.startsOnceReached(only = false),
        )
        assertEquals(
            "Pilot Light starts on your computer after you install the latest Ovenlight there. The install command is at ovenlight.app/docs/connector.",
            PilotLightCopy.updateLine(false, 1, only = true, all = true, freeMonth = false),
        )
        assertEquals("https://ovenlight.app/docs/connector#install", AppLinks.connectorDocs.toString())
    }

    /** A refused purchase warns ahead of a full phone line, and a pause warns only for a rate limit that ends more than 5 minutes from now. */
    @Test
    fun testARefusalWarnsFirstAndOnlyALongerRateLimitPauseWarns() {
        val now = Instant.parse("2026-11-02T20:00:00Z")
        val apps = listOf("Chores")
        fun warning(status: PilotLightStatus) = PilotLightCopy.warning(status, apps, false, now, 0, false)
        fun paused(until: Instant, code: String = "rate_limited") = PilotLightStatus(active = true, mailboxHeldUntil = until, mailboxHeldFor = code)
        assertNull("a pause ending exactly 5 minutes from now", warning(paused(now.plusSeconds(5 * 60))))
        assertNotNull("one ending a second later", warning(paused(now.plusSeconds(5 * 60 + 1))))
        assertNull("a hold for another code", warning(paused(now.plusSeconds(3600), "not_yours")))
        assertNull("a pause already past", warning(paused(now.minusSeconds(60))))
        val full = listOf(PilotLightStatus.AppCounts("chores", phoneLimit = 2))
        assertEquals(PilotLightCopy.stopped(apps, only = false), warning(PilotLightStatus(refused = true, apps = full)))
    }

    /** The connector reads HH:MM in ASCII digits only, whatever the phone's language writes. */
    @Test
    fun testQuietHoursGoOutInASCIIDigitsInEveryLocale() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            val body = SleepAlertChange(SleepAlert(on = true), SleepAlert(on = true, quiet = QuietHours.NIGHT)).body
            assertEquals("""{"quiet":{"from":"23:00","to":"07:00"}}""", body.toString())
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }

    /**
     * Changes from the sheet go one after another, each sending only what differs from the
     * computer's last answer by then, while the settings wanted show at once. A look sent before
     * a change's answer doesn't put the older settings back.
     */
    @Test
    fun testSleepAlertChangesGoOneAfterAnother() = runTest {
        val mac = "mac.t.ts.net"
        val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true, byDefault = true)))
        val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
        store.look(emptyList())
        val gate = CompletableDeferred<Unit>()
        computers.alertGates[mac] = gate
        // As the sheet makes them: quiet hours leave the default switch as it is, and the switch pins it.
        val night = SleepAlert(on = true, byDefault = true, quiet = QuietHours.NIGHT)
        launch { store.changeAlert(mac, night) }
        runCurrent()
        val off = night.copy(on = false, byDefault = false)
        launch { store.changeAlert(mac, off) }
        runCurrent()
        assertEquals("one at a time", 1, computers.alertsInFlight)
        assertEquals("the latest shows at once", off, store.alertsWanted.value[mac])
        // A look sent now is answered with the settings from before.
        computers.gate = CompletableDeferred()
        val looking = launch { store.look(emptyList()) }
        runCurrent()
        computers.alertGates.clear()
        gate.complete(Unit)
        runCurrent()
        computers.gate!!.complete(Unit)
        looking.join()
        assertEquals(
            listOf("""{"quiet":{"from":"23:00","to":"07:00"}}""", """{"on":false}"""),
            computers.alertChanges.map { (_, change) -> change.body.toString() },
        )
        assertEquals(SleepAlert(on = false, quiet = QuietHours.NIGHT), (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)
        assertEquals(emptyMap<String, SleepAlert>(), store.alertsWanted.value)
        assertEquals(emptySet<String>(), store.away.value)
    }

    /** Turning the sleep alert on registers this phone again, for a computer that has no address for it yet; any other change doesn't. */
    @Test
    fun testTurningTheSleepAlertOnRegistersAgain() = runTest {
        val mac = "mac.t.ts.net"
        val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = SleepAlert(on = false)))
        var registered = 0
        val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this, turnedOn = { registered++ })
        store.look(emptyList())
        store.changeAlert(mac, SleepAlert(on = false, quiet = QuietHours.NIGHT))
        assertEquals("quiet hours alone", 0, registered)
        store.changeAlert(mac, SleepAlert(on = true, quiet = QuietHours.NIGHT))
        assertEquals("turned on", 1, registered)
        store.changeAlert(mac, SleepAlert(on = true))
        assertEquals("already on", 1, registered)
        store.changeAlert(mac, SleepAlert(on = false))
        assertEquals("turned off", 1, registered)
    }

    /**
     * An edit made from a default status goes nowhere once another phone pins the switch, and
     * the computer's answer shows again rather than the edit.
     */
    @Test
    fun testAnEditThatNoLongerSendsAnythingSettles() = runTest {
        val mac = "mac.t.ts.net"
        val pinned = SleepAlert(on = false)
        val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = pinned))
        val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
        store.look(emptyList())
        store.changeAlert(mac, SleepAlert(on = true, byDefault = true))
        assertEquals("a default switch is never sent", emptyList<Pair<String, SleepAlertChange>>(), computers.alertChanges)
        assertEquals(emptyMap<String, SleepAlert>(), store.alertsWanted.value)
        assertEquals(pinned, (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)
    }

    /**
     * A change the computer doesn't answer says so, shows its last answer, and leaves the sheet
     * editable: the next change goes without reopening the page. A change made meanwhile goes next.
     */
    @Test
    fun testASaveWithNoAnswerLeavesTheSleepAlertEditable() = runTest {
        val mac = "mac.t.ts.net"
        val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = SleepAlert(on = true, byDefault = true)))
        val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
        store.look(emptyList())
        computers.unreachable += mac
        store.changeAlert(mac, SleepAlert(on = false))
        assertEquals("not read-only", emptySet<String>(), store.away.value)
        assertEquals(AlertProblem.Unanswered, store.alertProblems.value[mac])
        assertEquals(emptyMap<String, SleepAlert>(), store.alertsWanted.value)
        assertEquals(SleepAlert(on = true, byDefault = true), (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)

        computers.unreachable.clear()
        store.changeAlert(mac, SleepAlert(on = false))
        assertEquals(emptyMap<String, String>(), store.alertProblems.value)
        assertEquals(SleepAlert(on = false), (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)

        val gate = CompletableDeferred<Unit>()
        computers.unreachable += mac
        computers.alertGates[mac] = gate
        launch { store.changeAlert(mac, SleepAlert(on = true)) }
        runCurrent()
        launch { store.changeAlert(mac, SleepAlert(on = true, quiet = QuietHours.NIGHT)) }
        runCurrent()
        val next = CompletableDeferred<Unit>()
        computers.alertGates[mac] = next
        gate.complete(Unit)
        runCurrent()
        assertEquals("the first got no answer and the edit made meanwhile is on its way", 1, computers.alertsInFlight)
        computers.unreachable.clear()
        next.complete(Unit)
        runCurrent()
        assertEquals("the edit made meanwhile still went", SleepAlert(on = true, quiet = QuietHours.NIGHT), (store.computerStates.value[mac] as PilotLightComputer.Status).status.sleepAlert)
        assertEquals(emptySet<String>(), store.away.value)
        assertEquals("and the first one's words go", emptyMap<String, String>(), store.alertProblems.value)
    }

    /** A computer that doesn't answer a change holds up only its own changes: another computer's go at once. */
    @Test
    fun testOneComputersChangeWaitsOnlyForItsOwn() = runTest {
        val mac = "mac.t.ts.net"
        val pc = "pc.t.ts.net"
        val alert = SleepAlert(on = true, byDefault = true)
        val computers = FakeComputers(mac to PilotLightStatus(active = true, sleepAlert = alert), pc to PilotLightStatus(active = true, sleepAlert = alert))
        val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
        store.look(emptyList())
        val gate = CompletableDeferred<Unit>()
        computers.alertGates[mac] = gate
        launch { store.changeAlert(mac, SleepAlert(on = false)) }
        runCurrent()
        val changing = launch { store.changeAlert(pc, SleepAlert(on = false)) }
        runCurrent()
        assertTrue("the PC's went", changing.isCompleted)
        assertEquals(SleepAlert(on = false), (store.computerStates.value[pc] as PilotLightComputer.Status).status.sleepAlert)
        gate.complete(Unit)
    }

    /**
     * Forgetting the owner forgets their computers' sleep alerts too: changes still wanted,
     * refusals and which were away. An answer that comes after doesn't bring any back.
     */
    @Test
    fun testForgettingTheOwnerForgetsTheirSleepAlerts() = runTest {
        val mac = "mac.t.ts.net"
        val pc = "pc.t.ts.net"
        val mini = "mini.t.ts.net"
        val alert = SleepAlert(on = true, byDefault = true)
        val computers = FakeComputers(*listOf(mac, pc, mini).map { it to PilotLightStatus(active = true, sleepAlert = alert) }.toTypedArray())
        val store = PilotLightStore(MemoryStore(), computers, makeBilling = { error("no billing") }, scope = this)
        store.look(emptyList())
        computers.alertRefusals[mac] = "Quiet hours can't be longer than 23 hours"
        store.changeAlert(mac, SleepAlert(on = false))
        computers.unreachable += pc
        store.look(emptyList())
        val gate = CompletableDeferred<Unit>()
        computers.alertGates[mini] = gate
        launch { store.changeAlert(mini, SleepAlert(on = false)) }
        runCurrent()
        assertEquals(setOf(mac), store.alertProblems.value.keys)
        assertEquals(setOf(pc), store.away.value)
        assertEquals(setOf(mini), store.alertsWanted.value.keys)

        store.ownerForgotten()
        assertEquals(emptyMap<String, String>(), store.alertProblems.value)
        assertEquals(emptySet<String>(), store.away.value)
        assertEquals(emptyMap<String, SleepAlert>(), store.alertsWanted.value)
        gate.complete(Unit)
        runCurrent()
        assertEquals("the late answer", emptyMap<String, PilotLightComputer>(), store.computerStates.value)
    }
}

/** What the Pilot Light screen shows, as the offer's rule names it. */
private sealed interface OfferShown {
    data object Pending : OfferShown
    data class Own(val twoSubscriptions: Boolean) : OfferShown
    data object Status : OfferShown
    data class Plans(val looking: Boolean) : OfferShown
}

/** How a computer's connector answers `/v1/pilot-light`, and its listing too, in the offer's invariant test. */
private enum class OfferSays { Covered, NotCovered, TooOld, OwnerOnly, TwoOwners, Unavailable, Hang, Fail }

/** One of the owner's computers in the offer's invariant test: its app nodes share one connector, which answers alike on each. */
private class OfferComputer(val name: String, hosts: List<String>, val tagged: Boolean, val connector: Boolean = true) {
    val hosts = hosts.toMutableList()
    var online = true
    var says = OfferSays.NotCovered
    var proof = "apple:jws"
    var expires: Instant = Instant.EPOCH
    var delay = 0L
    var probeDelay = 0L
    val missesProbe = mutableSetOf<String>()

    /** Hosts whose app the owner unpublished: their nodes stay in the tailnet, offline, and the listing drops them. */
    val unpublished = mutableListOf<String>()

    /** `ovenlight unpublish` on the host Sharing lists the computer by, the first of its candidates. */
    fun unpublishAdminHost() {
        val admin = hosts.minBy { "$it.${OfferRun.SUFFIX}" }
        hosts -= admin
        unpublished += admin
    }
}

/** The opening each seed scripts before its random steps. */
private enum class OfferShape(val setup: OfferRun.() -> Unit, val script: suspend OfferRun.() -> Unit) {
    /** Signed in again, the first probe answer makes the node ready, and the screen opens before discovery ends (ios#1). */
    SignedInAgain({ covered("c2"); computer("c1").probeDelay = 3_000 }, {
        step("connects", 3_000)
        step("sign out", 500) { signOut() }
        step("sign in") { signIn() }
        step("first answer", 400)
        step("open") { open() }
        step("time", 2_000)
        step("time", 4_000)
    }),

    /** Every online computer refuses this phone or hangs. */
    EveryHostRefuses({ computer("c0").says = OfferSays.OwnerOnly; computer("c1").says = OfferSays.TwoOwners; computer("c2").says = OfferSays.Hang }, {
        step("connects", 3_000)
        step("open") { open() }
        listOf(2_000L, 10_000, 20_000).forEach { step("time", it) }
    }),

    /** Offline: the node's retries run out and no connector answers. */
    Offline({ network = false; covered("c0") }, {
        step("starts", 1_000)
        step("open") { open() }
        repeat(6) { step("time", 5_000) }
    }),

    /** The phone waits for approval, the screen opens, then the node comes up (V2). */
    ApprovalThenReady({ backend = "NeedsMachineAuth"; covered("c0") }, {
        step("starts", 2_000)
        step("open") { open() }
        step("time", 1_000)
        step("approved", 1_000) { backend = "Running" }
        step("time", 3_000)
        step("launcher") { launcher() }
        step("time", 3_000)
    }),

    /** A look that reads nothing, with one remembered computer live and one lapsed (ios#4). */
    ReadsNothing({
        computers.filter { it.connector }.forEach { it.says = OfferSays.Fail }
        remember("c0", wall.plus(Duration.ofDays(10)))
        remember("c1", wall.minus(Duration.ofDays(5)))
    }, {
        step("connects", 3_000)
        step("open") { open() }
        step("time", 1_000)
        step("launcher") { launcher() }
        step("time", 2_000)
    }),

    /** Two computers, and the slower one covers. */
    SlowerCovers({ covered("c2").delay = 6_000 }, {
        step("connects", 3_000)
        step("open") { open() }
        step("time", 2_000)
        step("time", 5_000)
    }),

    /** The covering connector misses the probe while another answers (B3). */
    MissedProbe({ covered("c2").missesProbe += "c2" }, {
        step("connects", 3_000)
        step("open") { open() }
        step("time", 2_000)
    }),

    /** One computer with two app nodes (B1). */
    TwoAppNodes({ computers[0] = OfferComputer("c0", listOf("c0", "c0-notes"), tagged = true); covered("c0") }, {
        step("connects", 3_000)
        step("launcher") { launcher() }
        step("time", 2_000)
        step("open") { open() }
        step("time", 2_000)
    }),

    /** One computer with two app nodes, the screen opened before Sharing's first listing: each node's read is one computer's (V1). */
    TwoAppNodesOpenFirst({ computers[0] = OfferComputer("c0", listOf("c0", "c0-notes"), tagged = true); covered("c0") }, {
        step("starts", 1_000)
        step("open") { open() }
        step("time", 2_000)
        step("launcher") { launcher() }
        step("time", 2_000)
    }),

    /** The owner unpublishes the app on the admin host of a computer with two app nodes: it stays in the tailnet, asleep (V2). */
    UnpublishedAdminHost({ computers[0] = OfferComputer("c0", listOf("c0", "c0-notes"), tagged = true); covered("c0") }, {
        step("connects", 3_000)
        step("open") { open() }
        step("time", 2_000)
        step("c0's admin host unpublished", 2_000) { computer("c0").unpublishAdminHost() }
        step("time", 60_000)
        step("launcher") { launcher() }
        step("time", 2_000)
    }),

    /** A plan switch on one Google account: the computer still holds the old token, so no line. */
    PlaySwitch({ covered("c0").proof = "play:t1"; owned = listOf(OfferRun.bought("t2", renews = true)) }, {
        step("connects", 3_000)
        step("open") { open() }
        step("time", 2_000)
    }),

    /** A store switch whose old subscription is already cancelled: the line shows while it runs out. */
    StoreSwitch({ covered("c0"); owned = listOf(OfferRun.bought("t1", renews = true)) }, {
        step("connects", 3_000)
        step("open") { open() }
        step("time", 2_000)
    }),
}

/**
 * One seed of the offer's invariant test: the world (each computer, the node's backend, the
 * network, Play's purchases) and what the rule says the screen shows, against the real node,
 * discovery, sharing and store, wired as OvenlightApp wires them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class OfferRun(private val seed: Int, private val shape: OfferShape, private val dir: File) {
    val wall: Instant = Instant.ofEpochSecond(1_800_000_000)
    val computers = mutableListOf(
        OfferComputer("c0", listOf("c0"), tagged = true),
        OfferComputer("c1", listOf("c1"), tagged = false),
        OfferComputer("c2", listOf("c2"), tagged = true),
        OfferComputer("laptop", listOf("laptop"), tagged = false, connector = false),
    )
    var backend = "Running"
    var network = true
    var owned: List<PlayPurchase> = emptyList()
    private val remembered = mutableMapOf<String, Instant>()
    private val random = Random(seed * 101 + shape.ordinal)

    fun computer(name: String) = computers.first { it.name == name }

    fun covered(name: String) = computer(name).apply {
        says = OfferSays.Covered
        expires = wall.plus(Duration.ofDays(30))
    }

    fun remember(name: String, expires: Instant) {
        remembered[name] = expires
    }

    /** A read of a computer: what the rule counts is one started signed in, with no Sign Out since. */
    private class Read(val host: String, val get: Boolean, val started: Long, val signedIn: Boolean, val epoch: Int)

    private data class Heard(val active: Boolean, val proof: String?, val expires: Instant?)

    /** The truth: each computer's latest answer since the last Sign Out, the remembered ones no answer replaced, and the reads out. */
    private val heard = mutableMapOf<String, Heard>()
    private val live = mutableSetOf<String>()
    private val out = mutableListOf<Read>()
    private var epoch = 0
    private var signedIn = true
    private var forgotten = false
    private var playSaid: List<PlayPurchase> = emptyList()
    private var open = false
    private var openedAt = 0L
    private var read = false

    /**
     * For each computer, what the phone can see of it (the opening, the node, its wake and its
     * probes) and everything else, each with when it last changed, and when a read of it last
     * ended: a read that never happens shows as a covering computer the open screen never reads.
     */
    private val seen = mutableMapOf<String, Pair<List<Any?>, Long>>()
    private val steady = mutableMapOf<String, Pair<List<Any?>, Long>>()
    private val readEnded = mutableMapOf<String, Long>()

    /** Each kind of violation: where it first showed, and how often. */
    private val violations = linkedMapOf<String, Pair<String, Int>>()
    private var steps = 0

    private lateinit var scope: TestScope
    private lateinit var clients: FakeClients
    private lateinit var nodes: NodeManager
    private lateinit var sharing: OwnerSharing
    private lateinit var store: PilotLightStore
    private var billing: FakeBilling? = null
    private val tiles = MutableStateFlow<List<WebApp>>(emptyList())
    private val now: Long get() = scope.testScheduler.currentTime

    suspend fun run(scope: TestScope): Map<String, Pair<String, Int>> {
        this.scope = scope
        shape.setup(this)
        clients = FakeClients().apply { answering = ::answer }
        publish()
        val background = scope.backgroundScope
        nodes = NodeManager(
            clients, MemoryStore(), MembershipStore(File(dir, "Ovenlight").apply { mkdirs() }), File(dir, "tailscale"),
            background, StandardTestDispatcher(scope.testScheduler), { now }, {},
        )
        sharing = OwnerSharing(nodes, MemoryStore(), background, { now }, {})
        val preferences = MemoryStore()
        if (remembered.isNotEmpty()) {
            preferences.putString(PilotLightStore.ACTIVE_KEY, remembered.entries.joinToString(" ") { (name, expires) -> "$name.$SUFFIX=${expires.epochSecond}" })
        }
        live += remembered.filterValues { !wall.isAfter(it.plus(Duration.ofDays(3))) }.keys
        store = PilotLightStore(
            preferences, OwnerComputers(nodes, sharing),
            makeBilling = { updated ->
                FakeBilling(preferences, { owned.also { playSaid = it } }, updated, { if (network) null else BillingProblem.Offline }).also { billing = it }
            },
            scope = background, now = { now }, clock = { wall },
        )
        nodes.onOwnerForgotten = {
            tiles.value = emptyList()
            sharing.forget()
            store.ownerForgotten()
            epoch++
            heard.clear()
            live.clear()
            forgotten = true
        }
        background.launch {
            nodes.owner.discovered.collect { found ->
                tiles.value += found.filter { app -> tiles.value.none { it.host == app.host } }.map { WebApp(it.manifest.name, it.startURL, discovered = true) }
            }
        }
        background.launch {
            combine(nodes.ownerEnabled, nodes.owner.state, nodes.owner.status) { _, _, _ -> if (nodes.ownerIsConnected) nodes.ownersOnlineHosts else null }
                .distinctUntilChanged().collectLatest { if (it != null) refreshSharing(force = true) }
        }
        background.launch { tiles.map { apps -> apps.map { it.host }.toSet() }.distinctUntilChanged().drop(1).collectLatest { refreshSharing(force = true) } }
        background.launch { sharing.machines.collectLatest { store.listed() } }
        nodes.enableOwner()
        shape.script(this)
        repeat(200) { randomStep() }
        return violations
    }

    /** OvenlightApp's refreshSharing, the launcher's read. */
    private suspend fun refreshSharing(force: Boolean = false) {
        if (!nodes.ownerIsConnected || tiles.value.isEmpty()) return
        if (force) sharing.refresh(tiles.value) else sharing.refreshIfStale(tiles.value)
        store.computersAnswered(tiles.value)
    }

    /** PilotLightScreen's opening effect, which closing the screen cancels. */
    fun open() {
        if (open) return
        open = true
        openedAt = now
        screen = scope.backgroundScope.launch {
            store.opened(tiles.value)
            store.lookAgainWhileOpen(
                combine(nodes.ownerEnabled, nodes.owner.state, nodes.owner.status, nodes.owner.discovered) { _, _, _, discovered ->
                    (if (nodes.ownerIsConnected) nodes.ownersOnlineHosts else null) to discovered.map { it.host }.toSet()
                },
            ) { tiles.value }
        }
    }

    private var screen: Job? = null

    fun close() {
        open = false
        screen?.cancel()
    }

    fun launcher() {
        scope.backgroundScope.launch { refreshSharing() }
    }

    fun signOut() {
        signedIn = false
        scope.backgroundScope.launch { nodes.disableOwner() }
    }

    fun signIn() {
        signedIn = true
        forgotten = false
        backend = "Running"
        publish()
        nodes.enableOwner()
    }

    private fun play(purchases: List<PlayPurchase>) {
        owned = purchases
        billing?.let {
            playSaid = purchases
            it.updated(PurchaseUpdate.Purchases(purchases))
        }
    }

    /** The tailnet as the owner's node lists it. */
    private fun publish() {
        val peers = computers.flatMap { computer ->
            (computer.hosts.map { it to computer.online } + computer.unpublished.map { it to false }).map { (host, online) ->
                val tags = if (computer.tagged) ""","Tags":["tag:ovenlight-app-$host"]""" else ""
                """"$host":{"HostName":"$host","DNSName":"$host.$SUFFIX.","OS":"linux","Online":$online,"UserID":${if (computer.tagged) 99 else 1}$tags}"""
            }
        }.joinToString(",")
        clients.status[Membership.ownerID] = status(backend, authURL = if (backend == "NeedsLogin") "https://login.tailscale.com/a/1" else "", self = SELF, peers = peers)
    }

    /** Each computer as the network and its connector answer: probes, listings and Pilot Light, each in its own time. */
    private suspend fun answer(request: Request): FetchResponse? {
        val host = request.url.host.removeSuffix(".$SUFFIX")
        val computer = computers.firstOrNull { host in it.hosts } ?: return null
        val path = request.url.encodedPath
        val read = Read(host, request.method == "GET", now, signedIn, epoch).takeIf { request.url.port == AdminAPI.port && path == "/v1/pilot-light" }
        read?.let { out += it }
        try {
            if (request.url.port != AdminAPI.port) {
                delay(computer.probeDelay)
                if (network && computer.online && computer.connector && host !in computer.missesProbe) return FetchResponse(200, """{"name":"${computer.name}","version":1}""".toByteArray())
                delay(4_000)
                return null
            }
            delay(if (network) computer.delay else 2_000)
            if (!network || !computer.online || !computer.connector) return null
            fun error(status: Int, code: String, message: String) = FetchResponse(status, """{"error":"$message","code":"$code"}""".toByteArray())
            val response = when (computer.says) {
                OfferSays.OwnerOnly -> error(403, "owner_only", "the admin API is for the owner of all this computer's apps")
                OfferSays.TwoOwners -> error(403, "two_owners", "This computer's apps are signed in to two Tailscale accounts, so no one owns it.")
                OfferSays.Unavailable -> error(503, "unavailable", "the connector is starting")
                OfferSays.Fail -> null
                OfferSays.Hang -> {
                    delay(25_000)
                    null
                }
                OfferSays.TooOld -> if (read != null) error(404, "not_found", "not found") else null
                OfferSays.Covered -> if (read != null) FetchResponse(200, """{"active":true,"proof":"${computer.proof}","expires":"${computer.expires}",$ALERT}""".toByteArray()) else null
                OfferSays.NotCovered -> if (read != null) FetchResponse(200, """{"active":false,$ALERT}""".toByteArray()) else null
            } ?: when {
                read != null || computer.says in setOf(OfferSays.Fail, OfferSays.Hang) -> null
                path == "/v1/apps" -> FetchResponse(200, computer.hosts.joinToString(",", "[", "]") { """{"slug":"$it","name":"$it","url":"https://$it.$SUFFIX/"}""" }.toByteArray())
                path == "/v1/guests" -> FetchResponse(200, """{"guests":[]}""".toByteArray())
                else -> FetchResponse(200, "[]".toByteArray())
            }
            if (read != null && read.signedIn && read.epoch == epoch && response != null && response.status in setOf(200, 404)) {
                heard[computer.name] = if (response.status == 200) Heard(computer.says == OfferSays.Covered, computer.proof, computer.expires) else Heard(false, null, null)
                live -= computer.name
                if (read.get) this.read = true
            }
            return response
        } finally {
            read?.let {
                out -= it
                if (it.get && it.signedIn && it.epoch == epoch) readEnded[computer.name] = now
            }
        }
    }

    /** What the screen shows, as PilotLightScreen decides it. */
    private fun shown(): OfferShown = when {
        store.pending.value -> OfferShown.Pending
        else -> when (store.coverage()) {
            Coverage.Own -> OfferShown.Own(PilotLightStore.twoSubscriptions(store.purchase.value, store.computerStates.value, wall))
            Coverage.Elsewhere -> OfferShown.Status
            Coverage.None -> OfferShown.Plans(store.looking.value)
        }
    }

    /** What the rule says it shows, from the world alone. */
    private fun expected(): OfferShown {
        val ours = playSaid.filter { PilotLightStore.PRODUCT in it.products }
        val bought = ours.firstOrNull { it.state == PlayPurchase.State.Purchased }
        return when {
            bought == null && ours.any { it.state == PlayPurchase.State.Pending } -> OfferShown.Pending
            bought != null -> OfferShown.Own(
                bought.autoRenewing && heard.values.any { it.active && it.expires?.isAfter(wall) == true && it.proof?.startsWith("apple:") == true },
            )
            heard.values.any { it.active && it.expires?.plus(Duration.ofDays(3))?.isBefore(wall) != true } || live.isNotEmpty() -> OfferShown.Status
            else -> OfferShown.Plans(out.any { it.get && it.signedIn && it.epoch == epoch && it.started >= openedAt })
        }
    }

    suspend fun step(name: String, wait: Long = 0, action: () -> Unit = {}) {
        steps++
        read = false
        val looked = store.lastLook
        action()
        publish()
        for (computer in computers) {
            val visible = listOf(open, openedAt, signedIn, backend, computer.online, computer.missesProbe.toSet(), computer.hosts.toList())
            val all = visible + listOf(network, computer.says, computer.proof, computer.expires, computer.delay)
            if (seen[computer.name]?.first != visible) seen[computer.name] = visible to now
            if (steady[computer.name]?.first != all) steady[computer.name] = all to now
        }
        scope.advanceTimeBy(wait)
        scope.runCurrent()
        fun violation(kind: String, detail: String) {
            val (first, count) = violations[kind] ?: ("seed $seed step $steps ($name): $detail" to 0)
            violations[kind] = first to count + 1
        }
        if (open) {
            val seen = shown()
            val want = expected()
            if (seen != want) violation("shows $seen where the rule says $want", "computers ${store.computerStates.value}, Play $playSaid")
        }
        out.filter { it.get }.groupBy { it.host }.filterValues { it.size > 1 }.keys.takeIf { it.isNotEmpty() }?.let {
            violation("two reads of one computer out at once", "$it")
        }
        // A row is what the screen draws: a computer too old, or one with a refusal, a sleep alert or counts.
        val keys = store.computerStates.value.filterValues { computer ->
            computer is PilotLightComputer.TooOld || (computer as? PilotLightComputer.Status)?.status?.let { it.refused || it.sleepAlert != null || it.apps.isNotEmpty() } == true
        }.keys.map { it.removeSuffix(".$SUFFIX") }
        computers.filter { computer -> sharing.machines.value.any { machine -> computer.hosts.any { "$it.$SUFFIX" in machine.hosts } } }
            .filter { computer -> keys.count { it in computer.hosts || it in computer.unpublished } > 1 }.takeIf { it.isNotEmpty() }?.let { copies ->
                violation("one computer shows more than once after its listing", "${copies.map { it.name }} in ${store.computerStates.value.keys}")
            }
        if (!signedIn && forgotten && store.computerStates.value.isNotEmpty()) violation("computers show after Sign Out", "${store.computerStates.value}")
        // Half a minute of the same world after the phone had cause to look is time enough for any read.
        if (open && signedIn && backend == "Running" && network) {
            computers.filter { it.connector && it.online && it.missesProbe.isEmpty() && it.says == OfferSays.Covered && it.expires.isAfter(wall) }
                .filter { now - steady.getValue(it.name).second >= 30_000 && (readEnded[it.name] ?: -1) < seen.getValue(it.name).second && heard[it.name]?.active != true }
                .takeIf { it.isNotEmpty() }?.let { unread -> violation("a covering computer the open screen never reads", unread.joinToString { it.name }) }
        }
        // Sign Out clears it, so a sign-in straight after reads at once.
        if (store.lastLook != looked && !(store.lastLook == null && forgotten) && !read) violation("lastLook moved on a step that read nothing", "from $looked to ${store.lastLook}")
    }

    private suspend fun randomStep() {
        val short = random.nextLong(800)
        val connectors = computers.filter { it.connector }
        when (random.nextInt(100)) {
            in 0..34 -> step("time", 1_000 + random.nextLong(14_000))
            in 35..44 -> step("open", short) { open() }
            in 45..49 -> step("close", short) { close() }
            in 50..57 -> step("launcher", short) { launcher() }
            in 58..63 -> {
                val next = listOf("Running", "Running", "Running", "NeedsLogin", "NeedsMachineAuth", "Stopped", "Starting").random(random)
                step("backend $next", short) { backend = next }
            }
            in 64..71 -> {
                val computer = computers.random(random)
                step("${computer.name} ${if (computer.online) "sleeps" else "wakes"}", short) { computer.online = !computer.online }
            }
            in 72..79 -> {
                val computer = connectors.random(random)
                val says = OfferSays.entries.random(random)
                val proof = listOf("apple:jws", "play:t1").random(random)
                val expires = wall.plus(Duration.ofDays(listOf(30L, -1L).random(random)))
                val delay = listOf(0L, 300, 2_000, 6_000).random(random)
                step("${computer.name} says $says $proof $expires after $delay", short) {
                    computer.says = says
                    computer.proof = proof
                    computer.expires = expires
                    computer.delay = delay
                }
            }
            82 -> connectors.filter { it.hosts.size > 1 }.randomOrNull(random)?.let { computer ->
                step("${computer.name}'s admin host unpublished", short) { computer.unpublishAdminHost() }
            } ?: step("time", 1_000)
            in 80..81 -> {
                val computer = connectors.random(random)
                val host = computer.hosts.random(random)
                step("$host ${if (host in computer.missesProbe) "answers" else "misses"} probes", short) { if (!computer.missesProbe.remove(host)) computer.missesProbe += host }
            }
            in 83..85 -> step(if (network) "offline" else "online", short) { network = !network }
            in 86..89 -> when {
                signedIn -> step("sign out", short) { signOut() }
                forgotten -> step("sign in", short) { signIn() }
                else -> step("time", 1_000)
            }
            else -> {
                val token = "t${random.nextInt(1, 4)}"
                val purchases = listOf(emptyList(), listOf(bought(token, renews = true)), listOf(bought(token, renews = false)), listOf(bought(token, renews = true, PlayPurchase.State.Pending)))
                    .random(random)
                step("Play says $purchases", short) { play(purchases) }
            }
        }
    }

    companion object {
        const val SUFFIX = "tailabc123.ts.net"

        /** Each answer's sleep alert, which gives the computer its row on the screen. */
        const val ALERT = """"alerts":true,"alertsDefault":true"""
        const val SELF = """"Self":{"HostName":"phone","DNSName":"pixel-ab12.$SUFFIX.","OS":"android","Online":true,"UserID":1},"""

        fun bought(token: String, renews: Boolean, state: PlayPurchase.State = PlayPurchase.State.Purchased) =
            PlayPurchase(token, listOf(PilotLightStore.PRODUCT), state, acknowledged = false, autoRenewing = renews)
    }
}
